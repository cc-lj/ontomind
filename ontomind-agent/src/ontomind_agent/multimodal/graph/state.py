"""LangGraph Agent State 定义"""
from typing import Any, Optional, TypedDict, Annotated
from langgraph.graph.message import add_messages
from langchain_core.messages import BaseMessage


class AgentState(TypedDict):
    """全局 Agent State，流经所有 LangGraph 节点"""

    # 用户输入
    messages: Annotated[list[BaseMessage], add_messages]
    user_query: str

    # 模型选择
    model: Optional[str]
    llm_config: Optional[dict]  # P0-1: 缓存的 LLM 配置（避免 execute 和 synthesize 各解析一次）

    # 知识库选择（三种类型 + 实例列表）
    vector_kb_ids: list[str]
    graph_kb_ids: list[str]
    ontology_kb_ids: list[str]
    instance_ids: list[str]
    selected_kb_ids: list[str]
    has_kb: bool
    has_kb_types: list[str]  # P1-1: 活跃 KB 类型描述

    # 意图识别
    intent: Optional[str]
    intent_confidence: Optional[float]

    # 查询规划（P1-1: plan 逻辑合并到 intent，此字段保留向后兼容）
    plan_steps: Optional[list[dict]]

    # 执行结果
    sparql_results: Optional[list[dict]]
    query_results: Optional[dict]

    # 最终回答
    final_answer: Optional[str]

    # 控制
    error: Optional[str]
    status: str
