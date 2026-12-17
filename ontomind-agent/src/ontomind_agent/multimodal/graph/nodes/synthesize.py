"""结果综合节点 — 综合查询执行结果生成回答，或直接与大模型对话

P0-1: 优先从 state.llm_config 恢复 LLM，避免重复解析
P1-3: 缩减 Schema 上下文大小（每类最多 10 个）
"""
from langchain_core.messages import AIMessage
from langgraph.config import get_stream_writer

from ..state import AgentState
from ...utils.logger import get_logger

logger = get_logger(__name__)


def _format_query_results(state: AgentState) -> str:
    """格式化查询执行结果"""
    sparql_results = state.get("sparql_results", [])

    parts = []

    if sparql_results:
        parts.append("## SPARQL 查询结果\n")
        for r in sparql_results:
            status = "成功" if r.get("success") else "失败"
            desc = r.get("description", r.get("query", "查询"))
            parts.append(f"- {desc}: {status}")
            data = r.get("data", {})
            results_list = data.get("results", [])
            if results_list:
                parts.append(f"  返回 {len(results_list)} 条记录:")
                for row in results_list[:20]:
                    parts.append(f"  {row}")
                if len(results_list) > 20:
                    parts.append(f"  ... 还有 {len(results_list) - 20} 条")
            if r.get("error"):
                parts.append(f"  错误: {r['error']}")

    if not parts:
        parts.append("未找到相关结果，请尝试换个问题或选择更多知识库。")

    return "\n".join(parts)


async def _resolve_llm_for_synthesize(state: AgentState):
    """P0-1: 优先从 state.llm_config 恢复 LLM，避免重复 HTTP 解析。"""
    from ...services.llm_resolver import build_llm_from_config, resolve_llm
    from ...config import get_settings

    llm_config = state.get("llm_config")
    if llm_config and llm_config.get("model"):
        logger.info("[synthesize] 从缓存恢复 LLM，跳过重复解析")
        return build_llm_from_config(llm_config)

    model_key = state.get("model", "")
    if not model_key:
        return None
    settings = get_settings()
    return await resolve_llm(model_key, settings.server_api_url)


def _build_schema_context_text(schema_context: dict) -> str:
    """P1-3: 构建精简的 Schema 上下文文本（最多 10 类 + 10 属性）。"""
    if not schema_context:
        return ""

    parts = []
    classes = schema_context.get("classes", [])[:10]
    props = schema_context.get("objectProperties", [])[:10]

    if classes:
        lines = []
        for c in classes:
            iri = c.get("iri", "")
            label = c.get("label", "")
            if iri:
                local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
                lines.append(f"- `<{iri}>` (本地名: {local_name}, 中文名: {label})")
            else:
                lines.append(f"- {label}")
        parts.append("### 知识库中的类\n" + "\n".join(lines))

    if props:
        lines = []
        for p in props:
            iri = p.get("iri", "")
            if iri:
                local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
                lines.append(f"- `<{iri}>` (本地名: {local_name})")
            else:
                lines.append(f"- {p}")
        parts.append("### 知识库中的属性\n" + "\n".join(lines))

    return "\n".join(parts)


def _build_sparql_results_text(sparql_results: list) -> str:
    """构建 SPARQL 结果摘要文本。

    对暴力穷举的结构化实体数据，按语义分组渲染为清晰表格。
    根实体显示全部关键属性，关联实体仅显示摘要行。
    """
    text = ""
    has_user_results = False
    total_entities = sum(1 for r in sparql_results if r.get("data", {}).get("datatype_props") is not None)
    shown_associated = 0  # 关联实体计数器，防止 BFS 深度5 产生过多实体淹没 LLM
    MAX_ASSOCIATED = 20

    for r in sparql_results:
        if r.get("error"):
            continue
        desc = r.get("description", r.get("query", ""))
        data = r.get("data", {})
        results_list = data.get("results", [])
        result_count = r.get("result_count", len(results_list) if isinstance(results_list, list) else 0)

        if result_count > 0:
            if "概览" not in desc and "兜底" not in desc:
                has_user_results = True

            datatype_props = data.get("datatype_props")
            object_props = data.get("object_props")
            entity_label = data.get("entity_label", "")
            entity_class = data.get("entity_class", "")
            is_root = ("depth=0" in desc or "实体属性展开" in desc)

            if datatype_props is not None:
                props = dict(datatype_props)
                is_main = is_root or total_entities <= 1

                if is_main:
                    # ★ 根实体：显示全部关键属性（最多50条）
                    text += f"\n### {desc}\n\n"
                    text += "| 属性 | 值 |\n|------|----|\n"
                    shown = 0
                    for prop_label, values in list(props.items())[:50]:
                        val_str = ", ".join(str(v)[:60] for v in values[:3])
                        text += f"| {prop_label} | {val_str} |\n"
                        shown += 1
                    if len(props) > 50:
                        text += f"| ... | (共 {len(props)} 个属性，仅展示前 50) |\n"
                    text += "\n"
                else:
                    # ★ 关联实体：限流防 LLM 在巨量数据中迷失
                    if shown_associated >= MAX_ASSOCIATED:
                        continue
                    shown_associated += 1

                    # ★ 关联实体：显示更多关键属性
                    key_vals = []
                    for prop_label, values in list(props.items()):
                        prop_upper = prop_label.upper()
                        if any(kw in prop_upper for kw in (
                            "NAME", "名称", "CODE", "AMT", "金额", "PRICE", "价格",
                            "SCORE", "评分", "DATE", "STATUS", "状态", "ORG", "机构",
                            "TOTAL", "总分", "INVEST", "投资", "CAP", "资本", "募资",
                            "SPONSOR", "保荐", "STK", "IPO", "上市", "LIST", "辅导",
                            "PROJ", "项目", "BID", "中标", "HIT", "LAND", "土地",
                            "PARK", "园区", "CROSS", "跨境", "BORDER", "结算",
                            "REACH", "触达", "DEP", "ASSET", "资产", "REVENUE", "营收",
                            "PROFIT", "利润", "AREA", "面积", "QLFY", "LICENSE", "资质",
                        )):
                            key_vals.append(f"{prop_label}={', '.join(str(v)[:40] for v in values[:2])}")
                    if not key_vals:
                        for prop_label, values in list(props.items())[:6]:
                            key_vals.append(f"{prop_label}={', '.join(str(v)[:40] for v in values[:1])}")
                    text += f"\n- **{entity_label or desc}**"
                    if entity_class:
                        cls_local = entity_class.rsplit("#", 1)[-1] if "#" in entity_class else entity_class.rsplit("/", 1)[-1]
                        text += f" [{cls_local}]"
                    text += ": " + ("; ".join(key_vals[:10]) if key_vals else f"{len(props)} 个属性")

                if object_props and is_main:
                    text += "**关联实体**: "
                    text += ", ".join(f"{pl}→{tl}" for pl, ti, tl in object_props[:15])
                    text += "\n\n"
            else:
                text += f"\n查询「{desc}」返回 {result_count} 条：\n"
                for row in (results_list if isinstance(results_list, list) else [])[:15]:
                    if isinstance(row, dict):
                        text += "  " + " | ".join(f"{k}: {v}" for k, v in row.items()) + "\n"
                    else:
                        text += f"  {row}\n"
        else:
            text += f"\n查询「{desc}」: 无结果\n"

    if shown_associated >= MAX_ASSOCIATED:
        total_assoc = total_entities - (1 if total_entities > 0 else 0)
        text += f"\n*(关联实体共 {total_assoc} 个，仅展示前 {MAX_ASSOCIATED} 个)*\n"

    if not has_user_results and sparql_results:
        text += "\n⚠️ 未找到精确匹配数据，以上为知识库可用数据概览。"
    return text


def _build_chat_history(messages: list, max_count: int = 6) -> list:
    """从 LangGraph messages 构建 chat history dict 列表。"""
    history = []
    for msg in messages[-max_count:]:
        role = msg.__class__.__name__.replace("Message", "").lower()
        content = getattr(msg, "content", str(msg))
        if role in ("human", "user"):
            history.append({"role": "user", "content": content})
        elif role in ("ai", "assistant"):
            history.append({"role": "assistant", "content": content})
    return history


async def _generate_chat_answer(state: AgentState, writer=None) -> str:
    """使用 LLM 结合知识库 Schema 上下文 + 查询结果生成对话式回答。

    P0-1: 优先从 state.llm_config 恢复 LLM
    P1-3: 使用精简的 Schema 上下文
    """
    model_key = state.get("model", "")
    user_query = state.get("user_query", "")
    messages = state.get("messages", [])
    query_results = state.get("query_results", {})
    sparql_results = state.get("sparql_results", [])

    if not model_key:
        return "未配置大模型，无法进行对话。请在页面中选择一个大模型。"

    try:
        llm = await _resolve_llm_for_synthesize(state)
        if llm is None:
            return "未配置大模型，无法进行对话。请在页面中选择一个大模型。"

        schema_context = query_results.get("schema_context", {})
        schema_text = _build_schema_context_text(schema_context)
        sparql_text = _build_sparql_results_text(sparql_results)
        history = _build_chat_history(messages)

        # ★ 有实体数据时使用 KBQA 专用 answer prompt，对齐 KBQA/Hermes 的质量
        has_entity_data = any(
            r.get("data", {}).get("datatype_props") is not None
            for r in sparql_results
        )
        if has_entity_data:
            from ....llm.prompts import ONTOLOGY_KBQA_SYSTEM_PROMPT_V2, KBQA_ANSWER_GENERATION_PROMPT_V2
            system_prompt = ONTOLOGY_KBQA_SYSTEM_PROMPT_V2
        else:
            system_prompt = (
            "你是知识图谱助手，用中文回答用户关于知识库的问题。\n"
            "规则：\n"
            "1. 结构化实体数据（属性表格+关联实体）是核心来源，按维度分组展示，不要遗漏\n"
            "2. 数值原样引用，不要自行换算或修改\n"
            "3. 用表格或列表组织信息，先核心结论再详细数据，最后总结\n"
            "4. 回答只基于查询结果，无数据时诚实说明\n"
            "5. 禁止输出任何推理步骤、分析计划、格式自检\n"
            "6. 回答末尾用一句话主动引导用户继续提问，建议 1~2 个还能追问的方向（如\"想查看某类实体的具体数据，可以继续问我\"）"
        )

        context_parts = []
        if schema_text and not has_entity_data:
            context_parts.append(f"## 知识库 Schema\n{schema_text}")
        if sparql_text:
            context_parts.append(f"## 查询结果\n{sparql_text}")
        context = "\n".join(context_parts) if context_parts else "（知识库中暂无数据）"

        if has_entity_data:
            # ★ 实体数据：使用 KBQA 专用 answer prompt，对齐 KBQA/Hermes 质量
            user_content = KBQA_ANSWER_GENERATION_PROMPT_V2.format(
                question=user_query,
                results=sparql_text,
                graph_expansion_results="（无图谱关联扩展结果）",
                intent='{"intent": "sparql_query", "confidence": 0.95}',
                query_process='{"plan": "single_entity_bruteforce", "steps": 0}',
                schema_summary="（见查询结果中的实体数据）",
            )
        else:
            user_content = f"{context}\n\n用户问题: {user_query}\n请回答:"

        stream_messages = [{"role": "system", "content": system_prompt}]
        stream_messages.extend(history)
        stream_messages.append({"role": "user", "content": user_content})

        full_response = ""
        async for chunk in llm.astream(stream_messages):
            token = chunk.content if hasattr(chunk, "content") else str(chunk)
            if token:
                full_response += token
                if writer:
                    writer({"type": "token", "content": token})

        return full_response.strip() if full_response else "大模型未返回内容，请重试。"

    except Exception as e:
        logger.error(f"general_chat LLM 回答生成失败: {e}", exc_info=True)
        return f"对话生成失败: {str(e)}"


async def synthesize_node(state: AgentState) -> dict:
    """综合结果生成最终回答。

    - general_chat/sparql_query/semantic_search + 有知识库 → LLM 结合 Schema + 查询结果回答
    - 其他意图 + 有知识库 → 格式化查询结果
    - 无知识库 → 大模型直接对话
    """
    writer = get_stream_writer()
    writer({"type": "node_start", "node": "synthesize"})

    try:
        has_kb = state.get("has_kb", False)
        intent = state.get("intent", "general_chat")

        if has_kb and intent in ("general_chat", "sparql_query", "semantic_search"):
            final_answer = await _generate_chat_answer(state, writer)

        elif has_kb:
            final_answer = _format_query_results(state)

        else:
            # 无知识库：大模型直接对话
            model_key = state.get("model", "")
            user_query = state.get("user_query", "")
            if not model_key:
                final_answer = "未配置大模型，无法进行对话。请在页面中选择一个大模型。"
            else:
                try:
                    llm = await _resolve_llm_for_synthesize(state)
                    if llm is None:
                        final_answer = "未配置大模型，无法进行对话。请在页面中选择一个大模型。"
                    else:
                        history = _build_chat_history(state.get("messages", []), max_count=10)
                        history.append({"role": "user", "content": user_query})
                        full_response = ""
                        async for chunk in llm.astream(history):
                            token = chunk.content if hasattr(chunk, "content") else str(chunk)
                            if token:
                                full_response += token
                                writer({"type": "token", "content": token})
                        final_answer = full_response if full_response else "大模型未返回内容，请重试。"
                except Exception as e:
                    logger.error(f"LLM 调用失败: {e}", exc_info=True)
                    final_answer = f"大模型调用失败: {str(e)}"

        writer({"type": "node_complete", "node": "synthesize"})

        return {
            "final_answer": final_answer,
            "messages": [AIMessage(content=final_answer)],
            "status": "completed",
        }

    except Exception as e:
        logger.error(f"synthesize_node 执行失败: {e}", exc_info=True)
        return {"error": str(e), "status": "failed"}
