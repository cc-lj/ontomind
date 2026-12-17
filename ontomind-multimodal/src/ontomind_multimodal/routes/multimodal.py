"""多模知识服务 API 路由 — SSE 流式对话 + KB列表"""
import asyncio
import json
import time
import uuid

from fastapi import APIRouter, HTTPException
from fastapi.responses import StreamingResponse
from langchain_core.messages import HumanMessage

from ..models.schemas import QueryRequest, ChatResponse, KbInfo
from ..services.query_service import QueryService
from ..graph.builder import build_graph, ALL_NODES, PUBLIC_NODE, NODE_INTENT
from ..config import get_settings
from ..utils.logger import get_logger

logger = get_logger(__name__)
router = APIRouter(prefix="/agent/multimodal", tags=["多模知识服务"])

_graph = None


def get_graph():
    global _graph
    if _graph is None:
        _graph = build_graph()
    return _graph


def _merge_kb_ids(request: QueryRequest) -> list[str]:
    """合并三种知识库ID，向后兼容 kb_ids。优先使用 instance_ids"""
    vector_ids = request.vector_kb_ids or []
    graph_ids = request.graph_kb_ids or []
    ontology_ids = request.ontology_kb_ids or []
    instance_ids = request.instance_ids or []
    ontology_source = instance_ids if instance_ids else ontology_ids
    if request.kb_ids and not ontology_source:
        ontology_source = request.kb_ids
    return list(set(vector_ids + graph_ids + ontology_source))


def _separate_kb_ids(request: QueryRequest) -> dict[str, list[str]]:
    """分离三种知识库ID，按类型归类。"""
    vector_ids = request.vector_kb_ids or []
    graph_ids = request.graph_kb_ids or []
    ontology_ids = request.ontology_kb_ids or []
    instance_ids = request.instance_ids or []
    ontology_source = instance_ids if instance_ids else ontology_ids
    if request.kb_ids and not ontology_source:
        ontology_source = request.kb_ids
    return {
        "ontology": list(set(ontology_source)),
        "graph": list(set(graph_ids)),
        "vector": list(set(vector_ids)),
    }


def _report_decision(instance_ids: list[str], query: str, answer: str, duration_ms: int,
                     update_result: dict | None = None):
    """决策埋点：记录多模知识服务中命中本体实例库的决策。

    - QUERY：知识问答（默认）
    - UPDATE：知识更新（knowledge_update 意图，update 节点写入后）

    fire-and-forget，失败静默吞掉，绝不阻塞 SSE 主链路。
    作用域与「决策审计」一致：仅记录选中了本体实例库的决策（向量库/图库不记）。
    """
    if not instance_ids:
        return

    is_update = bool(update_result)
    decision_type = "UPDATE" if is_update else "QUERY"

    def _truncate(s, limit=500):
        if not s:
            return s
        return s if len(s) <= limit else s[:limit] + "…"

    async def _do():
        from ..services.jena_client import get_jena_client
        try:
            jena = get_jena_client()
            instance_id = instance_ids[0]
            instance_graph_uri = None
            tenant_id = None
            try:
                inst = await jena.get_instance(instance_id)
                instance_graph_uri = inst.get("graphUri") or inst.get("instanceGraphUri")
                tenant_id = inst.get("tenantId")
            except Exception as e:
                logger.debug(f"[Decision] 解析实例元数据失败（忽略）: {e}")

            entities = []
            if instance_graph_uri:
                entities.append({
                    "provEntityUri": instance_graph_uri,
                    "entityType": "INSTANCE",
                    "label": instance_id,
                    "iri": instance_graph_uri,
                })

            if is_update:
                scenario = {
                    "instruction": _truncate(query),
                    "factCount": update_result.get("factCount", 0),
                }
                outcome = {
                    "applied": bool(update_result.get("applied", False)),
                    "tripleCount": update_result.get("tripleCount", 0),
                    "answer": _truncate(answer or ""),
                }
                confidence = 1.0 if update_result.get("applied") else 0.5
            else:
                scenario = {"question": _truncate(query)}
                outcome = {
                    "status": "success" if answer else "empty",
                    "answer": _truncate(answer or ""),
                }
                confidence = 1.0 if answer else 0.5

            payload = {
                "instanceId": instance_id,
                "type": decision_type,
                "scenario": scenario,
                "reasoning": {"executor": "multimodal-agent", "ontologyIds": instance_ids[:3]},
                "outcome": outcome,
                "confidence": confidence,
                "actorType": "agent",
                "actorId": "multimodal",
                "durationMs": duration_ms,
                "entities": entities,
            }
            if instance_graph_uri:
                payload["instanceGraphUri"] = instance_graph_uri
            if tenant_id:
                payload["tenantId"] = tenant_id
            await jena.post_decision(payload)
        except Exception as e:
            logger.debug(f"[Decision] 决策上报失败（忽略）: {e}")

    try:
        asyncio.create_task(_do())
    except Exception as e:
        logger.debug(f"[Decision] 决策上报任务创建失败（忽略）: {e}")


@router.post("/stream")
async def multimodal_stream(request: QueryRequest):
    """LangGraph agent SSE 流式端点"""
    session_id = request.session_id or str(uuid.uuid4())
    selected_kb_ids = _merge_kb_ids(request)

    async def event_generator():
        start_time = time.time()
        current_node = None

        yield f"data: {json.dumps({'type': 'start', 'model': request.model, 'timestamp': int(start_time * 1000)}, ensure_ascii=False)}\n\n"

        try:
            separated = _separate_kb_ids(request)
            initial_state = {
                "user_query": request.query,
                "selected_kb_ids": selected_kb_ids,
                "ontology_kb_ids": separated["ontology"],
                "graph_kb_ids": separated["graph"],
                "vector_kb_ids": separated["vector"],
                "model": request.model,
                "messages": [HumanMessage(content=request.query)],
                "error": None,  # 每轮请求清除旧 session 的 error
                "status": "running",
            }
            config = {"configurable": {"thread_id": session_id}}

            graph = get_graph()
            async for event in graph.astream_events(
                initial_state, config=config, version="v2"
            ):
                kind = event["event"]

                if kind == "on_chain_start" and event["name"] in ALL_NODES:
                    current_node = event["name"]
                    if event["name"] == PUBLIC_NODE:
                        yield f"data: {json.dumps({'type': 'node_start', 'node': event['name']}, ensure_ascii=False)}\n\n"

                elif kind == "on_chain_end" and event["name"] in ALL_NODES:
                    if event["name"] == PUBLIC_NODE:
                        yield f"data: {json.dumps({'type': 'node_complete', 'node': event['name']}, ensure_ascii=False)}\n\n"
                    current_node = None

                elif kind == "on_chat_model_stream":
                    if current_node == PUBLIC_NODE:
                        chunk = event["data"]["chunk"]
                        if chunk.content:
                            yield f"data: {json.dumps({'type': 'token', 'content': chunk.content}, ensure_ascii=False)}\n\n"

                elif kind == "on_custom_event":
                    custom_data = event["data"]
                    if current_node == PUBLIC_NODE:
                        yield f"data: {json.dumps({'type': 'progress', 'payload': custom_data}, ensure_ascii=False)}\n\n"

            final_state = await graph.aget_state(config)
            final_answer = ""
            update_result = None
            if final_state and final_state.values:
                final_answer = final_state.values.get("final_answer", "")
                update_result = final_state.values.get("knowledge_update")
                if final_answer:
                    yield f"data: {json.dumps({'type': 'answer', 'content': final_answer}, ensure_ascii=False)}\n\n"

            duration_ms = int((time.time() - start_time) * 1000)
            yield f"data: {json.dumps({'type': 'done', 'session_id': session_id, 'durationMs': duration_ms}, ensure_ascii=False)}\n\n"

            # 决策埋点（QUERY / UPDATE）：仅命中本体实例库时记录
            _report_decision(separated["ontology"], request.query, final_answer, duration_ms, update_result)

        except Exception as e:
            logger.error(f"SSE stream error: {e}")
            yield f"data: {json.dumps({'type': 'error', 'message': str(e)}, ensure_ascii=False)}\n\n"

    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )


@router.post("/chat", response_model=ChatResponse)
async def multimodal_chat(request: QueryRequest):
    """非流式对话端点（同步返回全量结果）"""
    try:
        session_id = request.session_id or str(uuid.uuid4())
        selected_kb_ids = _merge_kb_ids(request)
        separated = _separate_kb_ids(request)
        initial_state = {
            "user_query": request.query,
            "selected_kb_ids": selected_kb_ids,
            "ontology_kb_ids": separated["ontology"],
            "graph_kb_ids": separated["graph"],
            "vector_kb_ids": separated["vector"],
            "model": request.model,
            "messages": [HumanMessage(content=request.query)],
            "status": "running",
        }
        config = {"configurable": {"thread_id": session_id}}
        graph = get_graph()
        start_time = time.time()
        result = await graph.ainvoke(initial_state, config=config)
        final_answer = result.get("final_answer", "")
        update_result = result.get("knowledge_update")
        duration_ms = int((time.time() - start_time) * 1000)

        # 决策埋点（QUERY / UPDATE）：仅命中本体实例库时记录
        _report_decision(separated["ontology"], request.query, final_answer, duration_ms, update_result)

        return ChatResponse(
            answer=final_answer,
            status=result.get("status", "completed"),
        )
    except Exception as e:
        logger.error(f"Chat error: {e}")
        raise HTTPException(status_code=500, detail=str(e))


@router.get("/kb-list")
async def list_available_kbs():
    """获取所有可用的本体实例列表（租户+实例版本）"""
    try:
        settings = get_settings()
        query_svc = QueryService(settings)
        kbs = await query_svc.list_instantiated_kbs()
        return [
            {
                "id": kb.get("id"),
                "name": kb.get("name", "未命名"),
                "tenantId": kb.get("tenantId"),
                "graphUri": kb.get("graphUri"),
                "ontologyId": kb.get("ontologyId"),
                "description": kb.get("description"),
            }
            for kb in kbs
        ]
    except Exception as e:
        logger.error(f"KB list error: {e}")
        return []


@router.get("/kb-list/vector")
async def list_vector_kbs():
    """获取可用的向量知识库列表（RAG KB）"""
    try:
        from ..services.jena_client import get_jena_client
        jena = get_jena_client()
        kbs = await jena.list_vector_kbs()
        return [
            {
                "id": kb.get("id"),
                "name": kb.get("name", "未命名"),
                "category": kb.get("category"),
                "backend": kb.get("backend"),
                "status": kb.get("status"),
            }
            for kb in kbs
        ]
    except Exception as e:
        logger.error(f"Vector KB list error: {e}")
        return []


@router.get("/kb-list/graph")
async def list_graph_kbs():
    """获取可用的图知识库列表（Graph KB）"""
    try:
        from ..services.jena_client import get_jena_client
        jena = get_jena_client()
        kbs = await jena.list_graph_kbs()
        return [
            {
                "id": kb.get("id"),
                "name": kb.get("name", "未命名"),
                "category": kb.get("category"),
                "backend": kb.get("backend"),
                "status": kb.get("status"),
            }
            for kb in kbs
        ]
    except Exception as e:
        logger.error(f"Graph KB list error: {e}")
        return []


@router.get("/kb-list/ontology")
async def list_ontology_kbs():
    """获取本体知识库列表（按租户+实例版本）"""
    try:
        from ..services.jena_client import get_jena_client
        jena = get_jena_client()
        kbs = await jena.list_ontology_kbs()
        return [
            {
                "id": kb.get("id"),
                "name": kb.get("name", "未命名"),
                "tenantId": kb.get("tenantId"),
                "graphUri": kb.get("graphUri"),
                "ontologyId": kb.get("ontologyId"),
                "description": kb.get("description"),
            }
            for kb in kbs
        ]
    except Exception as e:
        logger.error(f"Ontology KB list error: {e}")
        return []
