"""LangGraph StateGraph 构建

P1-1: 合并 intent+plan 节点，减少 LangGraph 调度开销
工作流: START -> intent -> execute -> synthesize -> END
"""
from langgraph.graph import StateGraph, START, END
from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
from langgraph.checkpoint.memory import MemorySaver

from .state import AgentState
from .nodes.intent import intent_node
from .nodes.execute import execute_node
from .nodes.synthesize import synthesize_node

# ---- 节点名称常量（路由层通过 NODE_* 引用，避免硬编码字符串） ----
NODE_INTENT = "intent"
NODE_EXECUTE = "execute"
NODE_SYNTHESIZE = "synthesize"

# 所有节点名称集合
ALL_NODES = (NODE_INTENT, NODE_EXECUTE, NODE_SYNTHESIZE)

# 内部节点（其流式事件不应暴露给前端）
INTERNAL_NODES = (NODE_INTENT, NODE_EXECUTE)

# 前端可见节点（只有该节点的流式事件会推送给前端）
PUBLIC_NODE = NODE_SYNTHESIZE


def build_graph(checkpointer=None):
    """构建多模知识服务 LangGraph agent。

    工作流: START -> intent -> execute -> synthesize -> END
    intent 节点合并了原 plan 的 KB 路由判断。
    """
    builder = StateGraph(AgentState)

    builder.add_node(NODE_INTENT, intent_node)
    builder.add_node(NODE_EXECUTE, execute_node)
    builder.add_node(NODE_SYNTHESIZE, synthesize_node)

    builder.add_edge(START, NODE_INTENT)

    # intent 之后根据是否配置知识库决定路由
    builder.add_conditional_edges(
        NODE_INTENT,
        lambda s: (
            "error" if s.get("error")
            else NODE_EXECUTE if s.get("has_kb")
            else NODE_SYNTHESIZE
        ),
        {NODE_EXECUTE: NODE_EXECUTE, NODE_SYNTHESIZE: NODE_SYNTHESIZE, "error": END},
    )
    builder.add_edge(NODE_EXECUTE, NODE_SYNTHESIZE)
    builder.add_edge(NODE_SYNTHESIZE, END)

    if checkpointer:
        return builder.compile(checkpointer=checkpointer)
    return builder.compile(checkpointer=MemorySaver())
