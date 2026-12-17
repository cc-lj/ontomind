"""执行节点 — 调用 QueryService.unified_query 统一处理知识查询

P0-1: 将 LLM 配置缓存到 state.llm_config，避免 synthesize 重复解析
"""
from langchain_core.messages import AIMessage
from langgraph.config import get_stream_writer

from ..state import AgentState
from ...utils.logger import get_logger

logger = get_logger(__name__)


async def execute_node(state: AgentState) -> dict:
    """执行查询：收集 KB 配置后统一委托给 QueryService。

    同时解析 LLM 配置并缓存到 state，避免 synthesize 节点重复调用 resolve_llm。
    """
    writer = get_stream_writer()
    writer({"type": "node_start", "node": "execute"})

    try:
        from ...services.jena_client import get_jena_client
        from ...services.query_service import QueryService
        from ...services.llm_resolver import resolve_llm_config
        from ...config import get_settings

        jena = get_jena_client()
        settings = get_settings()
        query_svc = QueryService(jena, settings)

        query = state.get("user_query", "")
        intent = state.get("intent", "general_chat")
        ontology_kb_ids = state.get("ontology_kb_ids", [])
        model_key = state.get("model", "")

        # P0-1: 解析 LLM 配置并缓存到 state，供 synthesize 复用
        llm_config = None
        if model_key:
            try:
                llm_config = await resolve_llm_config(model_key, settings.server_api_url)
                logger.info(f"[execute] LLM 配置已缓存: model={llm_config.get('model')}")
            except Exception as e:
                logger.warning(f"[execute] LLM 配置解析失败（非致命）: {e}")

        writer({
            "type": "progress",
            "step": 1,
            "total": 1,
            "description": f"知识查询调度 (意图: {intent})",
        })

        results = await query_svc.unified_query(
            query=query,
            ontology_kb_ids=ontology_kb_ids,
            model=state.get("model"),
            intent=intent,
        )

        writer({
            "type": "node_complete",
            "node": "execute",
            "summary": {
                "summary": results.get("summary", ""),
                "sparql_count": len(results.get("sparql_results", [])),
            },
        })

        return {
            "llm_config": llm_config,
            "query_results": results,
            "sparql_results": results.get("sparql_results", []),
            "messages": [
                AIMessage(content=f"执行完成: {results.get('summary', '')}")
            ],
        }

    except Exception as e:
        logger.error(f"execute_node 执行失败: {e}", exc_info=True)
        return {"error": str(e), "status": "failed"}
