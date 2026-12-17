"""多模知识服务 API 路由 — SSE 流式对话 + KB列表"""
import asyncio
import json
import time
import uuid

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import StreamingResponse
from langchain_core.messages import HumanMessage

from ..models.schemas import QueryRequest, ChatResponse, KbInfo
from ..services.jena_client import get_jena_client
from ..graph.builder import build_graph, ALL_NODES, PUBLIC_NODE, NODE_INTENT
from ..utils.logger import get_logger
from ...utils.time_utils import now_cn

logger = get_logger(__name__)
router = APIRouter(prefix="/agent/multimodal", tags=["多模知识服务"])

_graph = None


def _new_session_id() -> str:
    """生成带日期前缀的会话 ID。"""
    return f"{now_cn().strftime('%Y-%m-%d')}-{uuid.uuid4().hex[:12]}"


def get_graph():
    global _graph
    if _graph is None:
        _graph = build_graph()
    return _graph


def _build_initial_state(request: QueryRequest):
    """从请求构建 LangGraph initial_state"""
    vector_kb_ids = request.vector_kb_ids or []
    graph_kb_ids = request.graph_kb_ids or []
    ontology_kb_ids = request.ontology_kb_ids or []
    instance_ids = request.instance_ids or []
    # 向后兼容：kb_ids 视为 ontology_kb_ids
    if request.kb_ids and not ontology_kb_ids:
        ontology_kb_ids = request.kb_ids

    # 合并所有ID：向量/图库ID + 本体实例ID（优先使用 instance_ids，降级到 ontology_kb_ids）
    ontology_source_ids = instance_ids if instance_ids else ontology_kb_ids
    all_kb_ids = list(set(vector_kb_ids + graph_kb_ids + ontology_source_ids))

    return {
        "user_query": request.query,
        "vector_kb_ids": vector_kb_ids,
        "graph_kb_ids": graph_kb_ids,
        "ontology_kb_ids": ontology_source_ids,
        "instance_ids": instance_ids,
        "selected_kb_ids": all_kb_ids,
        "model": request.model,
        "llm_config": None,
        "has_kb": False,
        "has_kb_types": [],
        "messages": [HumanMessage(content=request.query)],
        "status": "running",
    }


@router.post("/stream")
async def multimodal_stream(http_request: Request, request: QueryRequest):
    """LangGraph agent SSE 流式端点（支持客户端断开时自动取消）"""
    session_id = request.session_id or _new_session_id()

    async def event_generator():
        start_time = time.time()
        final_intent = None
        queue: asyncio.Queue = asyncio.Queue()
        cancel_event = asyncio.Event()

        async def run_graph():
            try:
                initial_state = _build_initial_state(request)
                config = {"configurable": {"thread_id": session_id}}
                graph = get_graph()
                async for event in graph.astream_events(
                    initial_state, config=config, version="v2"
                ):
                    if cancel_event.is_set():
                        break
                    await queue.put(event)
                await queue.put(None)  # sentinel: graph finished
            except asyncio.CancelledError:
                await queue.put(None)
            except Exception as e:
                logger.error(f"Graph execution error: {e}")
                await queue.put({"error": str(e)})

        graph_task = asyncio.create_task(run_graph())

        current_node = None  # 跟踪当前执行的节点，用于过滤中间节点的流式输出

        try:
            while True:
                # 周期性检查客户端是否断开连接
                if await http_request.is_disconnected():
                    cancel_event.set()
                    if not graph_task.done():
                        graph_task.cancel()
                    logger.info(f"客户端断开连接，取消 session={session_id} 的执行")
                    return

                try:
                    event = await asyncio.wait_for(queue.get(), timeout=0.1)
                except asyncio.TimeoutError:
                    continue

                if event is None:
                    break  # graph 正常结束 (sentinel)

                if isinstance(event, dict) and "error" in event:
                    yield f"data: {json.dumps({'type': 'error', 'message': event['error']}, ensure_ascii=False)}\n\n"
                    break

                kind = event["event"]
                # DEBUG: log all events to trace source of leaked tokens
                if kind in ("on_chain_start", "on_chain_end", "on_chat_model_stream", "on_custom_event"):
                    name = event.get("name", "")
                    token_preview = ""
                    if kind == "on_chat_model_stream":
                        chunk = event["data"]["chunk"]
                        token_preview = f" token={chunk.content[:30]!r}" if chunk.content else ""
                    elif kind == "on_custom_event":
                        cd = event["data"]
                        token_preview = f" custom_type={cd.get('type','?')} custom_node={cd.get('node','?')}"
                    logger.info(
                        f"[SSE] kind={kind} name={name} current_node={current_node}{token_preview}"
                    )

                if kind == "on_chain_start" and event["name"] in ALL_NODES:
                    current_node = event["name"]
                    # 仅发送 PUBLIC_NODE 的开始事件给前端，隐藏内部节点过程
                    if event["name"] == PUBLIC_NODE:
                        yield f"data: {json.dumps({'type': 'node_start', 'node': event['name']}, ensure_ascii=False)}\n\n"

                elif kind == "on_chain_end" and event["name"] in ALL_NODES:
                    # 仅发送 PUBLIC_NODE 的完成事件给前端，隐藏内部节点过程
                    if event["name"] == PUBLIC_NODE:
                        yield f"data: {json.dumps({'type': 'node_complete', 'node': event['name']}, ensure_ascii=False)}\n\n"
                    current_node = None

                elif kind == "on_chat_model_stream":
                    chunk = event["data"]["chunk"]
                    # ★ 只转发 PUBLIC_NODE 的 LLM token，屏蔽内部节点的 LLM 调用流式输出
                    if current_node == PUBLIC_NODE:
                        if chunk.content:
                            yield f"data: {json.dumps({'type': 'token', 'content': chunk.content}, ensure_ascii=False)}\n\n"
                    elif current_node is None:
                        token_preview = chunk.content[:40] if chunk.content else ''
                        logger.warning(
                            f"[SSE] chat_model_stream with current_node=None, "
                            f"name={event.get('name', '?')}, tags={event.get('tags', [])}, "
                            f"token={token_preview!r}"
                        )

                elif kind == "on_custom_event":
                    custom_data = event["data"]
                    # 捕获 intent 信息用于 done 事件（不受 current_node 限制）
                    if (custom_data.get("type") == "node_complete"
                            and custom_data.get("node") == NODE_INTENT):
                        if custom_data.get("summary", {}).get("intent"):
                            final_intent = custom_data["summary"]["intent"]
                    # ★ 只转发 PUBLIC_NODE 的非 token custom event
                    #   跳过 type=token 防止与 on_chat_model_stream 推送重复
                    if (current_node == PUBLIC_NODE
                            and custom_data.get("type") != "token"):
                        yield f"data: {json.dumps(custom_data, ensure_ascii=False)}\n\n"

            # 获取最终状态以返回 final_answer（仅在正常完成时）
            if not cancel_event.is_set():
                try:
                    graph = get_graph()
                    config = {"configurable": {"thread_id": session_id}}
                    final_state = await graph.aget_state(config)
                    if final_state and final_state.values:
                        final_answer = final_state.values.get("final_answer", "")
                        if final_answer:
                            yield f"data: {json.dumps({'type': 'answer', 'content': final_answer}, ensure_ascii=False)}\n\n"
                except Exception:
                    pass

            duration_ms = int((time.time() - start_time) * 1000)
            done_payload = {"type": "done", "session_id": session_id, "durationMs": duration_ms}
            if final_intent:
                done_payload["intent"] = final_intent
            yield f"data: {json.dumps(done_payload, ensure_ascii=False)}\n\n"

        except asyncio.CancelledError:
            logger.info(f"SSE 流被取消, session={session_id}")
            cancel_event.set()
            if graph_task and not graph_task.done():
                graph_task.cancel()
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
        session_id = request.session_id or _new_session_id()
        initial_state = _build_initial_state(request)
        config = {"configurable": {"thread_id": session_id}}
        graph = get_graph()
        result = await graph.ainvoke(initial_state, config=config)
        return ChatResponse(
            answer=result.get("final_answer", ""),
            status=result.get("status", "completed"),
        )
    except Exception as e:
        logger.error(f"Chat error: {e}")
        raise HTTPException(status_code=500, detail=str(e))


# ================================================================
# KB 列表端点
# ================================================================


@router.get("/kb-list")
async def list_available_kbs():
    """获取所有可用的已实例化知识库列表（兼容旧接口，返回本体实例列表）"""
    try:
        jena = get_jena_client()
        kbs = await jena.list_instantiated_kbs()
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
    """获取向量库列表（RAG 知识库，category=rag）"""
    try:
        jena = get_jena_client()
        kbs = await jena.list_vector_kbs()
        return [
            {
                "id": kb.get("id"),
                "name": kb.get("name", "未命名向量库"),
                "description": kb.get("description"),
                "category": kb.get("category", "rag"),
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
    """获取图库列表（知识图谱库，category=graph）"""
    try:
        jena = get_jena_client()
        kbs = await jena.list_graph_kbs()
        return [
            {
                "id": kb.get("id"),
                "name": kb.get("name", "未命名图库"),
                "description": kb.get("description"),
                "category": kb.get("category", "graph"),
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
    """获取本体库列表"""
    try:
        jena = get_jena_client()
        kbs = await jena.list_ontology_kbs()
        return [
            {
                "id": kb.get("id"),
                "name": kb.get("name", "未命名本体库"),
                "description": kb.get("description"),
            }
            for kb in kbs
        ]
    except Exception as e:
        logger.error(f"Ontology KB list error: {e}")
        return []
