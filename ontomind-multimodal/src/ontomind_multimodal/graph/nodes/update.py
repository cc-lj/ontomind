"""知识更新节点 — LLM 提取结构化事实 → TBox 校验 → 写入 TDB2

与 KBQA 的 /apply-update 共用后端 KnowledgeUpdateService，保证写入行为一致。
"""
import json
import re

from langchain_core.messages import HumanMessage, AIMessage
from langgraph.config import get_stream_writer

from ..state import AgentState
from ...utils.logger import get_logger

logger = get_logger(__name__)

FACT_EXTRACTION_PROMPT = """你是一个知识图谱更新专家。根据用户输入和本体 Schema，提取需要写入知识图谱的结构化事实（新增/纠正/删除）。

## 本体 Schema（含完整 IRI）
{schema_text}

## 用户输入
{user_query}

## 输出要求
请以 JSON 数组输出事实列表，每个元素字段如下：
- subjectIri: 主语实体 IRI（若用户/上下文已给出实例 IRI 则直接复制；否则用本体 namespace 前缀 + 有意义的局部名构造）
- subjectLabel: 主语的中文名（可选）
- subjectClassIri: 主语所属类的完整 IRI（必须从 Schema 的类中选取）
- predicateIri: 属性完整 IRI（必须从 Schema 的属性中选取）
- objectValue: 宾语值（字面量直接写字符串；指向另一实例时写其 IRI）
- objectType: "literal" 或 "iri"
- operation: "add"（默认）或 "delete"（仅当用户明确要求删除某事实）

## 关键规则
1. 只能使用 Schema 中列出的类和属性 IRI，严禁编造
2. predicateIri 必须使用 Schema 的 PREFIX 声明中的标准命名空间 + 属性本地名
3. 纠正（"应该是""改成"）时：只需输出新的正确事实（operation=add），系统会自动覆盖旧值；若用户明确要删除，才用 operation=delete
4. 更新已有实例时，尽可能提供能唯一识别该实例的身份属性
5. 只返回 JSON 数组，不要包含 markdown 代码块或其他文字

只输出 JSON 数组。"""


def _format_schema_text(schema_context: dict) -> str:
    """将 Schema 上下文格式化为 LLM 可读文本（类 + 属性 + PREFIX 声明）。"""
    if not schema_context:
        return "（无 Schema 信息）"

    from ...services.query_service import QueryService

    classes = schema_context.get("classes", []) or []
    obj_props = schema_context.get("objectProperties", []) or []
    data_props = schema_context.get("datatypeProperties", []) or []
    all_props = list(obj_props) + list(data_props)

    lines = []

    prefixes = QueryService._extract_prefixes_from_schema(classes, all_props)
    if prefixes:
        lines.append("### 命名空间声明（PREFIX）")
        lines.append(QueryService._format_prefix_declarations(prefixes))
        lines.append("")

    def _local(iri: str) -> str:
        return iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1] if "/" in iri else iri

    if classes:
        lines.append("### 类")
        for c in classes:
            iri = c.get("iri", "")
            label = c.get("label", "")
            if not iri:
                continue
            lines.append(f"- `<{iri}>` (本地名: {_local(iri)}, 中文名: {label})")
        lines.append("")

    if all_props:
        lines.append("### 属性")
        for p in all_props:
            iri = p.get("iri", "")
            if not iri:
                continue
            parts = [f"`<{iri}>`", f"本地名: {_local(iri)}"]
            label = p.get("label", "")
            if label:
                parts.append(f"中文名: {label}")
            domain = p.get("domain", "")
            if domain:
                parts.append(f"属于类: {_local(domain)}")
            lines.append("- " + "，".join(parts))
        lines.append("")

    return "\n".join(lines) if lines else "（无 Schema 信息）"


def _parse_facts(content: str) -> list[dict]:
    """从 LLM 输出中解析结构化事实列表（JSON 数组）。"""
    if not content:
        return []
    content = content.strip()
    # 剥离 markdown 代码块
    fence = re.search(r"```(?:json)?\s*\n?(.*?)\n?```", content, re.DOTALL)
    if fence:
        content = fence.group(1).strip()
    try:
        parsed = json.loads(content)
        if isinstance(parsed, list):
            return [f for f in parsed if isinstance(f, dict)]
    except json.JSONDecodeError:
        pass
    # 兜底：提取最外层 JSON 数组
    m = re.search(r"\[.*\]", content, re.DOTALL)
    if m:
        try:
            parsed = json.loads(m.group(0))
            if isinstance(parsed, list):
                return [f for f in parsed if isinstance(f, dict)]
        except json.JSONDecodeError:
            pass
    return []


async def update_node(state: AgentState) -> dict:
    writer = get_stream_writer()
    writer({"type": "node_start", "node": "update"})

    try:
        from ...services.query_service import QueryService
        from ...config import get_settings

        settings = get_settings()
        query_svc = QueryService(settings)

        query = state.get("user_query", "")
        ontology_ids = state.get("ontology_kb_ids", [])
        model_key = state.get("model", "")

        # 目标实例：知识更新只对本体实例库有意义（图库/向量库不可写）
        target_ids = ontology_ids or []
        if not target_ids:
            writer({"type": "node_complete", "node": "update", "summary": {"applied": False}})
            return {
                "final_answer": "知识更新需要选中本体实例库（图库/向量库不支持写入）。请在左侧选择本体知识库后再试。",
                "error": None,
                "messages": [AIMessage(content="未选择本体实例库，无法执行知识更新")],
                "status": "completed",
            }
        instance_id = target_ids[0]

        # 1. 探测 Schema
        schema_context = None
        try:
            schema_result = await query_svc.probe_schema(target_ids)
            schema_context = schema_result.get("data", schema_result)
        except Exception as e:
            logger.warning(f"[update] Schema 探测失败: {e}")
        schema_text = _format_schema_text(schema_context)

        # 2. LLM 提取事实
        if not model_key:
            return {"error": "未配置大模型，无法进行知识更新", "status": "failed"}

        from ...services.llm_resolver import resolve_llm
        llm = await resolve_llm(model_key, settings.server_api_url)
        prompt = FACT_EXTRACTION_PROMPT.format(schema_text=schema_text, user_query=query)
        response = await llm.ainvoke([HumanMessage(content=prompt)])
        facts = _parse_facts(response.content.strip())
        logger.info(f"[update] LLM 提取到 {len(facts)} 条事实")

        if not facts:
            writer({"type": "node_complete", "node": "update", "summary": {"applied": False}})
            return {
                "final_answer": "未能从输入中识别出需要更新的知识，请用更明确的表述（如“把 X 的 Y 改成 Z”、“补充 X 的 Y 为 Z”）。",
                "error": None,
                "messages": [AIMessage(content="未能提取到可更新的知识")],
                "status": "completed",
            }

        # 3. 校验 + 写入（后端 KnowledgeUpdateService 复用 KBQA 逻辑）
        apply_result = await query_svc.jena.apply_update(instance_id, facts=facts, mode="apply")
        if not isinstance(apply_result, dict):
            apply_result = {}
        # Result.success → {"code":200, "data":{...}}；Result.error → {"code":500, "message":"...", 无 data}
        data = apply_result.get("data") if isinstance(apply_result.get("data"), dict) else {}
        applied = bool(data.get("applied", False))
        triple_count = int(data.get("tripleCount", 0) or 0)
        graph_uri = data.get("graphUri", "") or ""

        validation = data.get("validation", {}) or {}
        errors = validation.get("errors", []) or []
        warnings = validation.get("warnings", []) or []

        if applied:
            final_answer = f"已成功写入知识图谱：共 {triple_count} 条三元组。"
            if warnings:
                final_answer += f"\n校验警告：{len(warnings)} 条"
        else:
            reason = data.get("reason", "")
            err_text = "；".join(
                e.get("message", "") for e in errors if isinstance(e, dict)
            )
            if not data and apply_result.get("message"):
                # 后端业务错误（Result.error，data 为空）
                final_answer = f"知识更新写入失败：{apply_result.get('message')}"
            else:
                final_answer = "知识更新未通过校验，未写入。"
                if reason:
                    final_answer += f" {reason}"
                if err_text:
                    final_answer += f"\n错误详情：{err_text}"

        update_result = {
            "applied": applied,
            "tripleCount": triple_count,
            "factCount": len(facts),
            "graphUri": graph_uri,
        }

        writer({
            "type": "node_complete",
            "node": "update",
            "summary": update_result,
        })

        return {
            "final_answer": final_answer,
            "knowledge_update": update_result,
            "error": None,
            "messages": [AIMessage(content=final_answer)],
            "status": "completed",
        }

    except Exception as e:
        logger.error(f"[update] 节点异常: {e}", exc_info=True)
        return {"error": str(e), "status": "failed"}
