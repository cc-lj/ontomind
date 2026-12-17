"""LangGraph Agent State 定义"""
from typing import Any, Optional, TypedDict, Annotated
from langgraph.graph.message import add_messages
from langchain_core.messages import BaseMessage


class AgentState(TypedDict):
    """全局 Agent 状态，流经所有 LangGraph 节点"""

    # 用户输入
    messages: Annotated[list[BaseMessage], add_messages]
    user_query: str

    # 模型选择
    model: Optional[str]

    # 知识库选择
    selected_kb_ids: list[str]

    # 意图识别
    intent: Optional[str]
    intent_confidence: Optional[float]

    # 查询规划
    plan_steps: Optional[list[dict]]

    # 执行结果
    sparql_results: Optional[list[dict]]
    cypher_results: Optional[list[dict]]
    vector_search_results: Optional[list[dict]]
    query_results: Optional[dict]

    # 知识库类型分离
    ontology_kb_ids: Optional[list[str]]
    graph_kb_ids: Optional[list[str]]
    vector_kb_ids: Optional[list[str]]

    # 图知识库 Schema 上下文（标签、属性、关系、样本数据）
    graph_schema_context: Optional[dict]

    # 知识更新结果（knowledge_update 意图时由 update 节点写入）
    knowledge_update: Optional[dict]

    # 最终回答
    final_answer: Optional[str]

    # 控制
    error: Optional[str]
    status: str
