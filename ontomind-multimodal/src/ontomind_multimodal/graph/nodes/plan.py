"""查询规划节点 — LLM 根据意图和知识库生成执行计划"""
import json
import re

from langchain_core.messages import HumanMessage, AIMessage
from langgraph.config import get_stream_writer

from ..state import AgentState
from ...utils.logger import get_logger

logger = get_logger(__name__)

PLAN_PROMPT = """你是知识图谱查询规划器。根据用户意图和选中的知识库，生成执行计划。

可用的执行步骤 (step) 类型：
- sparql_query: 跨知识库 SPARQL 查询（本体实例，底层通过 Jena Union Model）
- graph_query: 图知识库 Cypher 查询（Neo4j/FalkorDB 等图数据库）

意图: {intent}
用户查询: {user_query}
本体知识库数量: {ontology_count}
图知识库数量: {graph_count}
知识库 ID: {kb_ids}

请返回 JSON 数组格式的步骤列表，每个步骤含 step 和 description 字段：
[{{"step": "sparql_query", "description": "查询各类别实例数"}}, ...]

规则：
- sparql_query 意图 + 有本体KB：执行 sparql_query
- graph_query 意图 + 有图KB：执行 graph_query
- general_chat 意图 + 有知识库：对应类型执行
- general_chat 意图 + 无知识库：返回空数组 []，由大模型直接对话

只返回 JSON 数组，不要包含其他内容。"""


async def plan_node(state: AgentState) -> dict:
    writer = get_stream_writer()
    writer({"type": "node_start", "node": "plan"})

    try:
        intent = state.get("intent", "general_chat")
        kb_ids = state.get("selected_kb_ids", [])
        ontology_ids = state.get("ontology_kb_ids", [])
        graph_ids = state.get("graph_kb_ids", [])
        has_kb = len(kb_ids) > 0
        query = state.get("user_query", "")
        model_key = state.get("model", "")

        if not has_kb:
            steps = []
            logger.info(f"[plan] 无知识库，跳过计划生成 (intent={intent})")
        elif model_key:
            from ...services.llm_resolver import resolve_llm
            from ...config import get_settings

            settings = get_settings()
            llm = await resolve_llm(model_key, settings.server_api_url)

            prompt = PLAN_PROMPT.format(
                intent=intent,
                user_query=query,
                ontology_count=len(ontology_ids),
                graph_count=len(graph_ids),
                kb_count=len(kb_ids),
                kb_ids=", ".join(kb_ids[:5]),
            )
            response = await llm.ainvoke([HumanMessage(content=prompt)])

            content = response.content.strip()
            json_match = re.search(r"\[.*\]", content, re.DOTALL)
            if json_match:
                steps = json.loads(json_match.group(0))
            else:
                steps = []
        else:
            steps = _fallback_plan(intent, kb_ids, query, ontology_ids=ontology_ids, graph_ids=graph_ids)

        # 确保只要有知识库，就包含对应类型的查询步骤
        if has_kb and steps:
            has_sparql = any(
                s.get("step") in ("sparql_query", "multi_kb_sparql")
                for s in steps
            )
            has_graph = any(
                s.get("step") in ("graph_query", "cypher_query")
                for s in steps
            )
            if not has_sparql and ontology_ids:
                logger.info(f"[plan] LLM 生成的 plan 缺少 SPARQL 步骤，自动追加 (intent={intent})")
                steps.insert(0, {"step": "sparql_query", "description": "跨知识库 SPARQL 查询（自动补全）", "kb_ids": ontology_ids})
            if not has_graph and graph_ids:
                logger.info(f"[plan] LLM 生成的 plan 缺少 Graph 步骤，自动追加 (intent={intent})")
                steps.append({"step": "graph_query", "description": "图库 Cypher 查询（自动补全）", "kb_ids": graph_ids})
        elif has_kb and not steps:
            steps = _fallback_plan(intent, kb_ids, query, ontology_ids=ontology_ids, graph_ids=graph_ids)

        writer({
            "type": "node_complete",
            "node": "plan",
            "summary": {"steps_count": len(steps), "steps": steps},
        })

        return {
            "plan_steps": steps,
            "error": None,  # 清除旧 session checkpoint 残留的 error
            "messages": [AIMessage(content=f"执行计划已生成，共 {len(steps)} 步")],
        }

    except Exception as e:
        return {"error": str(e), "status": "failed"}


def _fallback_plan(intent: str, kb_ids: list[str], query: str,
                   ontology_ids: list[str] | None = None,
                   graph_ids: list[str] | None = None) -> list[dict]:
    """硬编码执行计划（LLM 不可用时降级）"""
    steps = []
    if ontology_ids:
        steps.append({"step": "sparql_query", "description": "跨知识库 SPARQL 查询", "kb_ids": ontology_ids})
    if graph_ids:
        steps.append({"step": "graph_query", "description": "图库 Cypher 查询", "kb_ids": graph_ids})
    if kb_ids and not steps:
        steps.append({"step": "sparql_query", "description": "跨知识库 SPARQL 查询", "kb_ids": kb_ids})
    return steps
