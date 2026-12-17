"""结果综合节点 — 综合查询执行结果生成回答，或大模型直接对话"""
import re as _re

from langchain_core.messages import AIMessage
from langgraph.config import get_stream_writer

from ..state import AgentState
from ...utils.logger import get_logger

logger = get_logger(__name__)


def _strip_answer_thinking(text: str) -> str:
    """去除 LLM 答案中泄露的内部推理过程。"""
    if not text or len(text) < 20:
        return text
    original = text

    h2_match = _re.search(r'##\s', text)
    if h2_match:
        prefix = text[:h2_match.start()].strip()
        if len(prefix) >= 30 and not any(kw in prefix.lower() for kw in ('当前知识库', '根据以上', '查询结果')):
            text = text[h2_match.start():]

    glm_section_start = _re.search(
        r'(?:^|\n)\s*(?:\d+\.\s*)(?:\*\*)?(?:分析请求|分析查询结果|构建回答|精简|检查约束|约束检查|'
        r'起草|完善与格式化|最终润色|最终复核|输出规则检查|'
        r'Analyze the Request|Analyze the Query Results|Draft the Response|'
        r'Refine and Format|Final Polish|Checking Constraints|Constraint Check|'
        r'Review and Refine)',
        text
    )
    if glm_section_start:
        answer_matches = list(_re.finditer(
            r'(?:当前知识库|当前知识图谱中|知识图谱中|根据以上查询|综上所知|很抱歉|抱歉，|截至目前|虽然本体中|根据查询结果)',
            text
        ))
        if len(answer_matches) >= 1:
            text = text[answer_matches[-1].start():]
        else:
            lines = text.split('\n')
            clean_lines = []
            skip = False
            for line in lines:
                if _re.match(
                    r'\d+\.\s*(?:\*\*)?(?:分析|构建|精简|检查|约束|格式|起草|完善|润色|复核|输出规则|Analyze|Draft|Refine|Final|Review)',
                    line.strip()
                ):
                    skip = True; continue
                if skip and line.strip().startswith(('*', '-', '总计', '综上')): continue
                skip = False
                clean_lines.append(line)
            text = '\n'.join(clean_lines)

    ds_thinking_start = _re.match(
        r'^(?:我们被要求|我们需要根据|好的，用户|好的，你)[^。！？\n]*[。！？\n]', text
    )
    if ds_thinking_start:
        answer_matches = list(_re.finditer(
            r'(?:当前知识库|当前知识图谱中|知识图谱中|根据以上|很抱歉|抱歉，|虽然本体|根据查询结果)',
            text
        ))
        if answer_matches and len(answer_matches) >= 1:
            text = text[answer_matches[-1].start():]
        else:
            text = text[ds_thinking_start.end():]

    text = _re.sub(r'[*\s]*(?:总计|共)\s*\d+\s*句[话]?\s*[，,]\s*符合\s*\d+\s*[~-]\s*\d+\s*句[^。！？\n]*[。]?', '', text)
    text = _re.sub(r'\s*(?:整体回答|回答整体)\s*(?:要|需要)\s*(?:控制|保持|在)[^。！？\n]*?(?:句话|语气|不能有|格式说明)[^。！？]*[。！？]', '', text)
    text = _re.sub(r'\n{3,}', '\n\n', text).strip()

    if text != original:
        logger.info(f"[synthesize] 答案推理链已过滤: {len(original)} -> {len(text)} 字符")
    return text or original


async def _generate_chat_answer(state: AgentState) -> str:
    """对查询/对话意图，使用 LLM 结合知识库 Schema 和查询结果生成自然语言回答"""
    model_key = state.get("model", "")
    user_query = state.get("user_query", "")
    sparql_results = state.get("sparql_results", [])
    cypher_results = state.get("cypher_results", [])
    vector_search_results = state.get("vector_search_results", [])
    query_results = state.get("query_results", {})

    if not model_key:
        return "未配置大模型，无法进行对话。请在页面中选择一个大模型。"

    try:
        from ...services.llm_resolver import resolve_llm
        from ...config import get_settings

        settings = get_settings()
        llm = await resolve_llm(model_key, settings.server_api_url)

        schema_context = query_results.get("schema_context", {})
        schema_text = ""
        if schema_context:
            classes = schema_context.get("classes", [])
            props = schema_context.get("objectProperties", [])
            if classes:
                schema_text += "### 知识库中的类\n"
                for c in classes[:20]:
                    schema_text += f"- {c.get('iri', '?')} (标签: {c.get('label', '无')})\n"
            if props:
                schema_text += "### 知识库中的属性\n"
                for p in props[:15]:
                    schema_text += f"- {p.get('iri', '?')}\n"

        sparql_text = ""
        prop_labels: dict[str, str] = {}
        if schema_context:
            for p in schema_context.get("objectProperties", []):
                iri = p.get("iri", "")
                label = p.get("label", "")
                if iri and label:
                    prop_labels[iri] = label
            for p in schema_context.get("datatypeProperties", []):
                iri = p.get("iri", "")
                label = p.get("label", "")
                if iri and label:
                    prop_labels[iri] = label

        for r in sparql_results:
            if r.get("error"):
                continue
            data = r.get("data", {})
            results_list = data.get("results", [])
            if results_list:
                desc = r.get("description", "")
                is_expansion = "属性展开" in desc
                row_limit = 50 if is_expansion else 10
                sparql_text += f"\n查询「{desc}」返回 {len(results_list)} 条：\n"
                for row in results_list[:row_limit]:
                    p_iri = row.get("p", "")
                    if p_iri in prop_labels:
                        row_display = dict(row)
                        row_display["p_label"] = prop_labels[p_iri]
                        sparql_text += f"  {row_display}\n"
                    else:
                        sparql_text += f"  {row}\n"
                if len(results_list) > row_limit:
                    sparql_text += f"  ... 还有 {len(results_list) - row_limit} 条\n"

        # Cypher 查询结果格式化
        cypher_text = ""
        for r in cypher_results:
            if r.get("error"):
                cypher_text += f"\n图库查询「{r.get('description', '')}」失败: {r['error']}\n"
                continue
            data = r.get("data", {})
            rows = data.get("results", [])
            if rows:
                cypher_text += f"\n图库查询「{r.get('description', '')}」返回 {len(rows)} 条：\n"
                for row in rows[:30]:
                    cypher_text += f"  {row}\n"
                if len(rows) > 30:
                    cypher_text += f"  ... 还有 {len(rows) - 30} 条\n"

        # 向量检索结果格式化
        vector_text = ""
        for r in vector_search_results:
            if r.get("error"):
                vector_text += f"\n向量搜索「{r.get('description', '')}」失败: {r['error']}\n"
                continue
            data = r.get("data", {})
            vs_rows = data.get("results", [])
            if vs_rows:
                vector_text += f"\n向量语义搜索返回 {len(vs_rows)} 条相关文档片段：\n"
                for row in vs_rows[:10]:
                    # 提取核心字段：content/text + score
                    content = row.get("content", row.get("text", row.get("page_content", "")))
                    score = row.get("score", row.get("distance", row.get("_distance", "")))
                    meta = {k: v for k, v in row.items() if k not in ("content", "text", "page_content", "score", "distance", "_distance", "embedding")}
                    vector_text += f"  - [相似度={score}] {str(content)[:300]}"
                    if meta:
                        vector_text += f" | 元数据: {meta}"
                    vector_text += "\n"
                if len(vs_rows) > 10:
                    vector_text += f"  ... 还有 {len(vs_rows) - 10} 条\n"

        system_prompt = (
            "你是知识图谱助手，负责回答用户关于知识库的问题。"
            "根据提供的知识库 Schema 和查询结果，用中文回答用户。\n"
            "重要规则：\n"
            "1. 用自然、友好的语气回答，像一位知识渊博的助手在为用户解答问题，不要生硬地抛出一句话结论\n"
            "2. 将查询结果以清晰、易读的方式呈现，适当使用表格或列表组织关键信息\n"
            "3. 对查询结果进行简要解读，帮助用户理解数据的含义，可以补充数据所涉及的实体、属性等背景信息\n"
            "4. 如果结果包含数值，应明确标注单位或含义，让用户一目了然\n"
            "5. 回答必须基于实际查询结果，不要编造数据或虚构不存在的内容\n"
            "6. 如果知识库信息不足以回答问题，诚实说明并建议用户提供更多信息\n"
            "7. 回答结构清晰，先给出核心结论，再展示详细数据，最后可适当总结\n"
            "8. ★ 查询结果中的 '属性展开查询' 包含了实体所有属性的完整数据，p_label 是属性的中文名，"
            "务必仔细阅读并利用这些数据来丰富回答，不要只说'结果不够详细'就直接跳过"
        )

        context_parts = []
        if schema_text:
            context_parts.append(f"## 知识库 Schema\n{schema_text}")
        if sparql_text:
            context_parts.append(f"## SPARQL 查询结果\n{sparql_text}")
        if cypher_text:
            context_parts.append(f"## 图库查询结果\n{cypher_text}")
        if vector_text:
            context_parts.append(f"## 向量语义检索结果（相关文档片段）\n{vector_text}")
        context = "\n".join(context_parts) if context_parts else "（知识库中暂无数据）"

        full_prompt = f"{system_prompt}\n\n{context}\n\n用户问题: {user_query}\n请回答:"

        import asyncio as _asyncio
        last_error = None
        for attempt in range(2):
            try:
                response = await llm.ainvoke(full_prompt)
                answer = response.content.strip() if hasattr(response, "content") else str(response).strip()
                answer = _strip_answer_thinking(answer)
                return answer if answer else "大模型未返回内容，请重试。"
            except Exception as e:
                last_error = e
                if attempt < 1:
                    logger.warning(f"LLM 回答生成失败 (attempt {attempt+1}), 1.5s后重试: {e}")
                    await _asyncio.sleep(1.5)
        logger.error(f"LLM 回答生成全部重试失败: {last_error}")
        return f"对话生成失败: {str(last_error)}"

    except Exception as e:
        logger.error(f"LLM 回答生成失败: {e}", exc_info=True)
        return f"对话生成失败: {str(e)}"


async def synthesize_node(state: AgentState) -> dict:
    """综合结果生成最终回答。

    - general_chat 且无 KB → 大模型直接对话
    - 有 SPARQL 结果 → LLM 结合结果生成自然语言回答
    - 无结果 → 提示用户
    """
    writer = get_stream_writer()
    writer({"type": "node_start", "node": "synthesize"})

    try:
        intent = state.get("intent", "general_chat")
        kb_ids = state.get("selected_kb_ids", [])
        sparql_results = state.get("sparql_results", [])
        has_kb = len(kb_ids) > 0
        model_key = state.get("model", "")
        user_query = state.get("user_query", "")

        # ---- general_chat 且无 KB → 大模型直接对话 ----
        if intent == "general_chat" and not has_kb:
            messages = state.get("messages", [])

            if not model_key:
                final_answer = "未配置大模型，无法进行对话。请在页面中选择一个大模型。"
            else:
                try:
                    from ...services.llm_resolver import resolve_llm
                    from ...config import get_settings

                    settings = get_settings()
                    llm = await resolve_llm(model_key, settings.server_api_url)

                    history = []
                    for msg in messages[-10:]:
                        role = msg.__class__.__name__.replace("Message", "").lower()
                        content = getattr(msg, "content", str(msg))
                        if role in ("human", "user"):
                            history.append({"role": "user", "content": content})
                        elif role in ("ai", "assistant"):
                            history.append({"role": "assistant", "content": content})

                    history.append({"role": "user", "content": user_query})

                    full_response = ""
                    async for chunk in llm.astream(history):
                        token = chunk.content if hasattr(chunk, "content") else str(chunk)
                        if token:
                            full_response += token
                            writer({"type": "token", "content": token})

                    final_answer = _strip_answer_thinking(full_response) if full_response else "大模型未返回内容，请重试。"
                except Exception as e:
                    logger.error(f"LLM 调用失败: {e}", exc_info=True)
                    final_answer = f"大模型调用失败: {str(e)}"

            writer({"type": "node_complete", "node": "synthesize"})
            return {
                "final_answer": final_answer,
                "error": None,
                "messages": [AIMessage(content=final_answer)],
                "status": "completed",
            }

        # ---- 有 KB + 查询/对话意图：LLM 结合 Schema + 查询结果生成自然语言回答 ----
        if has_kb and intent in ("general_chat", "sparql_query", "graph_query", "semantic_search") and model_key:
            final_answer = await _generate_chat_answer(state)
            writer({"type": "node_complete", "node": "synthesize"})
            return {
                "final_answer": final_answer,
                "error": None,
                "messages": [AIMessage(content=final_answer)],
                "status": "completed",
            }

        # ---- 格式化结果（无模型时的降级方案） ----
        parts = []

        if sparql_results:
            parts.append("## SPARQL 查询结果\n")
            for r in sparql_results:
                status = "成功" if r.get("success") else "失败"
                parts.append(f"- {r.get('description', '查询')}: {status}")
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

        if vector_search_results:
            parts.append("## 向量语义搜索结果\n")
            for r in vector_search_results:
                status = "成功" if r.get("success") else "失败"
                parts.append(f"- {r.get('description', '搜索')}: {status}")
                data = r.get("data", {})
                vs_list = data.get("results", [])
                if vs_list:
                    parts.append(f"  返回 {len(vs_list)} 条相关文档:")
                    for row in vs_list[:10]:
                        parts.append(f"  {row}")
                    if len(vs_list) > 10:
                        parts.append(f"  ... 还有 {len(vs_list) - 10} 条")
                if r.get("error"):
                    parts.append(f"  错误: {r['error']}")

        if not parts:
            parts.append("未找到相关结果，请尝试换个问题或选择更多知识库。")

        final_answer = "\n".join(parts)

        writer({"type": "node_complete", "node": "synthesize"})

        return {
            "final_answer": final_answer,
            "error": None,  # 清除旧 session checkpoint 残留的 error
            "messages": [AIMessage(content=final_answer)],
            "status": "completed",
        }

    except Exception as e:
        return {"error": str(e), "status": "failed"}
