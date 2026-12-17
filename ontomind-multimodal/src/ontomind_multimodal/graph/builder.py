"""LangGraph StateGraph 构建"""
from langgraph.graph import StateGraph, START, END
from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
from langgraph.checkpoint.memory import MemorySaver

from .state import AgentState
from .nodes.intent import intent_node
from .nodes.plan import plan_node
from .nodes.execute import execute_node
from .nodes.update import update_node
from .nodes.synthesize import synthesize_node

# ---- 节点名称常量（路由层通过 NODE_* 引用，避免硬编码字符串） ----
NODE_INTENT = "intent"
NODE_PLAN = "plan"
NODE_EXECUTE = "execute"
NODE_UPDATE = "update"
NODE_SYNTHESIZE = "synthesize"

# 所有节点名称集合
ALL_NODES = (NODE_INTENT, NODE_PLAN, NODE_EXECUTE, NODE_UPDATE, NODE_SYNTHESIZE)

# 内部节点（其流式事件不应暴露给前端）
INTERNAL_NODES = (NODE_INTENT, NODE_PLAN, NODE_EXECUTE, NODE_UPDATE)

# 前端可见节点（只有该节点的流式事件会推送给前端）
PUBLIC_NODE = NODE_SYNTHESIZE


def build_graph(checkpointer=None):
    """构建多模知识服务 LangGraph agent。

    Agent 工作流: START -> intent -> plan -> execute -> synthesize -> END
    """
    builder = StateGraph(AgentState)

    builder.add_node(NODE_INTENT, intent_node)
    builder.add_node(NODE_PLAN, plan_node)
    builder.add_node(NODE_EXECUTE, execute_node)
    builder.add_node(NODE_UPDATE, update_node)
    builder.add_node(NODE_SYNTHESIZE, synthesize_node)

    builder.add_edge(START, NODE_INTENT)
    builder.add_conditional_edges(
        NODE_INTENT,
        lambda s: (
            "error" if s.get("error")
            else NODE_UPDATE if s.get("intent") == "knowledge_update"
            else NODE_PLAN
        ),
        {NODE_PLAN: NODE_PLAN, NODE_UPDATE: NODE_UPDATE, "error": END},
    )
    # 更新节点自行产出最终回答（无需 synthesize 综合），直接结束
    builder.add_edge(NODE_UPDATE, END)
    builder.add_conditional_edges(
        NODE_PLAN,
        lambda s: (
            "error" if s.get("error")
            else NODE_SYNTHESIZE if not s.get("plan_steps")
            else NODE_EXECUTE
        ),
        {NODE_EXECUTE: NODE_EXECUTE, NODE_SYNTHESIZE: NODE_SYNTHESIZE, "error": END},
    )
    builder.add_edge(NODE_EXECUTE, NODE_SYNTHESIZE)
    builder.add_edge(NODE_SYNTHESIZE, END)

    if checkpointer:
        return builder.compile(checkpointer=checkpointer)
    return builder.compile(checkpointer=MemorySaver())
