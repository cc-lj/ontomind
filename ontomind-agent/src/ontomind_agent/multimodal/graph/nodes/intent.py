"""意图识别节点 — 关键词匹配 + 领域词汇辅助 + 合并 plan 逻辑（P1-1 + P2-1）"""
from langchain_core.messages import AIMessage
from langgraph.config import get_stream_writer

from ..state import AgentState


# 基础关键词库
SPARQL_KEYWORDS = [
    "查询", "查", "sparql", "select", "construct", "ask", "describe",
    "列出", "统计", "数量", "有哪些", "找", "搜索", "多少钱", "多少",
    "什么", "哪个", "是谁", "在哪", "什么时候",
]
SEMANTIC_KEYWORDS = ["语义", "相似", "相关", "包含", "查找概念", "搜索知识"]
ANALYTICS_KEYWORDS = ["分析", "pagerank", "中心度", "社区", "关键节点", "路径", "拓扑", "betweenness"]
FUSION_KEYWORDS = ["融合", "合并", "对齐", "跨库", "联合", "关联对比"]
CHITCHAT_KEYWORDS = ["你好", "嗨", "hello", "hi", "谢谢", "再见", "bye", "你是谁", "你能做什么", "帮助", "help"]


def _extract_domain_keywords_from_schema(schema_context: dict) -> set[str]:
    """从 Schema 中提取领域关键词用于意图增强（P2-1）。

    schema_context 在 execute 阶段才可用，所以在初始 intent 阶段 domain_kw 为空。
    如果后续需要二次校验意图，可以在 execute 拿到 schema 后重新评估。
    """
    keywords = set()
    for cls in (schema_context.get("classes") or []):
        label = (cls.get("label") or "").strip()
        iri = cls.get("iri", "")
        if iri:
            local = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
            if local and len(local) >= 2:
                keywords.add(local.lower())
        if label and len(label) >= 2:
            keywords.add(label.lower())
    for prop in (schema_context.get("objectProperties") or []):
        iri = prop.get("iri", "")
        label = (prop.get("label") or "").strip()
        if iri:
            local = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
            if local and len(local) >= 2:
                keywords.add(local.lower())
        if label and len(label) >= 2:
            keywords.add(label.lower())
            if "·" in label or "." in label:
                short = label.split("·")[-1].split(".")[-1].strip()
                if short and len(short) >= 2:
                    keywords.add(short.lower())
    return keywords


def detect_intent(query_lower: str, kb_count: int, has_kb: bool, domain_keywords: set[str] | None = None) -> tuple[str, float]:
    """检测用户意图，返回 (intent, confidence)。

    优先级：sparql > fusion > analytics > semantic > default(sparql/general_chat)
    领域关键词（P2-1）作为增强：如果命中了领域词汇，sparql_query 置信度提高。
    """
    # 闲聊检查
    if any(kw in query_lower for kw in CHITCHAT_KEYWORDS) and not has_kb:
        return "general_chat", 0.5

    # 融合意图（多 KB 才可能）
    if any(kw in query_lower for kw in FUSION_KEYWORDS) and kb_count > 1:
        return "knowledge_fusion", 0.85

    # 图分析意图
    if any(kw in query_lower for kw in ANALYTICS_KEYWORDS):
        return "graph_analytics", 0.85

    # SPARQL 查询意图
    if any(kw in query_lower for kw in SPARQL_KEYWORDS):
        return "sparql_query", 0.90

    # 语义搜索意图
    if any(kw in query_lower for kw in SEMANTIC_KEYWORDS):
        return "semantic_search", 0.80

    # P2-1: 领域关键词增强 — 如果命中 Schema 中的词，倾向 sparql_query
    if domain_keywords and has_kb:
        matched_domain = [kw for kw in domain_keywords if kw in query_lower]
        if matched_domain:
            return "sparql_query", 0.75

    # 有 KB 但无匹配关键字 → 默认 sparql_query
    if has_kb:
        return "sparql_query", 0.70

    return "general_chat", 0.5


async def intent_node(state: AgentState) -> dict:
    """识别用户查询意图 + 执行计划路由（P1-1: 合并原 plan_node 逻辑）。

    输出：
    - intent, intent_confidence
    - has_kb, has_kb_types（供后续 conditional edge 判断路由）
    - plan_steps（向后兼容）
    """
    writer = get_stream_writer()
    writer({"type": "node_start", "node": "intent"})

    try:
        query = state.get("user_query", "")
        query_lower = query.lower()

        vector_kb_ids = state.get("vector_kb_ids", [])
        graph_kb_ids = state.get("graph_kb_ids", [])
        ontology_kb_ids = state.get("ontology_kb_ids", [])

        has_kb = bool(vector_kb_ids or graph_kb_ids or ontology_kb_ids)
        kb_count = len(vector_kb_ids) + len(graph_kb_ids) + len(ontology_kb_ids)

        # P1-1: 记录 KB 类型描述（原 plan_node 逻辑）
        has_kb_types = []
        if vector_kb_ids:
            has_kb_types.append(f"向量库({len(vector_kb_ids)})")
        if graph_kb_ids:
            has_kb_types.append(f"图库({len(graph_kb_ids)})")
        if ontology_kb_ids:
            has_kb_types.append(f"本体库({len(ontology_kb_ids)})")

        # 意图检测（P2-1: 初始阶段无 schema context，domain_keywords 为空）
        intent, confidence = detect_intent(query_lower, kb_count, has_kb)

        # P1-1: 生成 plan_steps（原 plan_node 逻辑）
        if has_kb:
            plan_steps = [
                {
                    "step": "knowledge_query",
                    "description": "知识统一查询",
                    "vector_kb_ids": vector_kb_ids,
                    "graph_kb_ids": graph_kb_ids,
                    "ontology_kb_ids": ontology_kb_ids,
                }
            ]
        else:
            plan_steps = [
                {
                    "step": "llm_direct_chat",
                    "description": "大模型直接对话（未配置知识库）",
                }
            ]

        writer({
            "type": "node_complete",
            "node": "intent",
            "summary": {
                "intent": intent,
                "confidence": confidence,
                "has_kb": has_kb,
                "kb_types": has_kb_types,
                "steps_count": len(plan_steps),
            },
        })

        plan_msg = (
            f"执行计划: 知识统一调度 ({', '.join(has_kb_types)})"
            if has_kb else "路由至大模型直接对话"
        )

        return {
            "intent": intent,
            "intent_confidence": confidence,
            "has_kb": has_kb,
            "has_kb_types": has_kb_types,
            "plan_steps": plan_steps,
            "messages": [AIMessage(content=f"意图: {intent} (置信度: {confidence}). {plan_msg}")],
        }

    except Exception as e:
        return {"error": str(e), "status": "failed"}
