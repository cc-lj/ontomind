"""查询规划节点 — 根据知识库配置决定路由：知识查询 或 大模型直接对话"""
from langchain_core.messages import AIMessage
from langgraph.config import get_stream_writer

from ..state import AgentState


async def plan_node(state: AgentState) -> dict:
    """生成执行计划。

    - 配置了知识库 → 知识统一查询
    - 未配置知识库 → 大模型直接对话
    """
    writer = get_stream_writer()
    writer({"type": "node_start", "node": "plan"})

    try:
        vector_kb_ids = state.get("vector_kb_ids", [])
        graph_kb_ids = state.get("graph_kb_ids", [])
        ontology_kb_ids = state.get("ontology_kb_ids", [])

        has_kb = bool(vector_kb_ids or graph_kb_ids or ontology_kb_ids)

        active_types = []
        if vector_kb_ids:
            active_types.append(f"向量库({len(vector_kb_ids)})")
        if graph_kb_ids:
            active_types.append(f"图库({len(graph_kb_ids)})")
        if ontology_kb_ids:
            active_types.append(f"本体库({len(ontology_kb_ids)})")

        if has_kb:
            steps = [
                {
                    "step": "knowledge_query",
                    "description": "知识统一查询",
                    "vector_kb_ids": vector_kb_ids,
                    "graph_kb_ids": graph_kb_ids,
                    "ontology_kb_ids": ontology_kb_ids,
                }
            ]
            plan_msg = f"执行计划已生成，知识统一调度 ({', '.join(active_types)})"
        else:
            steps = [
                {
                    "step": "llm_direct_chat",
                    "description": "大模型直接对话（未配置知识库）",
                }
            ]
            plan_msg = "未配置知识库，路由至大模型直接对话"

        writer({
            "type": "node_complete",
            "node": "plan",
            "summary": {
                "steps_count": len(steps),
                "has_kb": has_kb,
                "active_kb_types": active_types,
                "steps": steps,
            },
        })

        return {
            "has_kb": has_kb,
            "plan_steps": steps,
            "messages": [AIMessage(content=plan_msg)],
        }

    except Exception as e:
        return {"error": str(e), "status": "failed"}
