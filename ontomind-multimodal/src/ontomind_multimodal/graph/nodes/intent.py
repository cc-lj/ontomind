"""意图识别节点 — LLM 分析用户查询意图"""
import json
import re

from langchain_core.messages import HumanMessage, AIMessage
from langgraph.config import get_stream_writer

from ..state import AgentState
from ...utils.logger import get_logger

logger = get_logger(__name__)

INTENT_PROMPT = """你是一个查询意图分析器。根据用户的输入和选中的知识库，判断用户意图类型。

意图类型定义：
- sparql_query: 用户想对知识图谱执行 SPARQL 查询，获取结构化数据（如列出、统计、查询、有哪些）
- semantic_search: 用户想进行语义搜索，查找概念、实体或相关知识（如搜索、查找、语义、相关）
- graph_analytics: 用户想分析知识图谱的拓扑结构（如中心节点、关键路径、社区发现等）
- knowledge_fusion: 用户想融合多个知识库的信息，发现跨库关联（如融合、合并、对齐、跨库、联合）
- knowledge_update: 用户想纠正、补充、新增或删除知识图谱中的事实（如"把这个也加上""这条不对""应该是""补充一下""记录下来""更新到知识库"等纠正/追加语义）
- general_chat: 一般性问题，不涉及具体知识库操作

用户输入: {user_query}
选中的知识库数量: {kb_count}

请返回 JSON 格式: {{"intent": "意图类型", "confidence": 0.0-1.0, "reason": "简短判断理由"}}
只返回 JSON，不要包含其他内容。"""


async def intent_node(state: AgentState) -> dict:
    writer = get_stream_writer()
    writer({"type": "node_start", "node": "intent"})

    try:
        query = state.get("user_query", "")
        kb_ids = state.get("selected_kb_ids", [])
        kb_count = len(kb_ids)
        has_kb = kb_count > 0
        model_key = state.get("model", "")

        # 无知识库时，无需进行意图分类，直接视为一般对话
        if not has_kb:
            intent, confidence = "general_chat", 1.0
            logger.info(f"[intent] 无知识库，直接使用 general_chat 意图")

        elif model_key:
            from ...services.llm_resolver import resolve_llm
            from ...config import get_settings

            settings = get_settings()
            llm = await resolve_llm(model_key, settings.server_api_url)

            prompt = INTENT_PROMPT.format(user_query=query, kb_count=kb_count)
            response = await llm.ainvoke([HumanMessage(content=prompt)])

            content = response.content.strip()
            json_match = re.search(r"\{[^{}]*\"intent\"[^{}]*\}", content, re.DOTALL)
            if json_match:
                parsed = json.loads(json_match.group(0))
                intent = parsed.get("intent", "general_chat")
                confidence = parsed.get("confidence", 0.5)
            else:
                intent, confidence = "general_chat", 0.5
        else:
            # Fallback: 关键词匹配
            q = query.lower()
            if any(kw in q for kw in ["融合", "合并", "对齐", "跨库", "联合", "关联"]) and kb_count > 1:
                intent, confidence = "knowledge_fusion", 0.85
            elif any(kw in q for kw in ["sparql", "查询", "列出", "统计", "数量", "有哪些"]):
                intent, confidence = "sparql_query", 0.85
            elif any(kw in q for kw in ["分析", "pagerank", "中心度", "社区", "关键节点", "路径", "拓扑"]):
                intent, confidence = "graph_analytics", 0.85
            elif any(kw in q for kw in ["更新", "纠正", "补充", "新增", "删除", "改成", "应该是", "加上", "记录", "修改"]):
                intent, confidence = "knowledge_update", 0.85
            elif any(kw in q for kw in ["搜索", "查找", "语义", "相似", "相关", "包含"]):
                intent, confidence = "semantic_search", 0.80
            else:
                intent, confidence = "general_chat", 0.5

        writer({
            "type": "node_complete",
            "node": "intent",
            "summary": {"intent": intent, "confidence": confidence},
        })

        return {
            "intent": intent,
            "intent_confidence": confidence,
            "error": None,  # 清除旧 session checkpoint 残留的 error
            "messages": [AIMessage(content=f"意图识别: {intent}")],
        }

    except Exception as e:
        return {"error": str(e), "status": "failed"}
