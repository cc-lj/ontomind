"""知识查询服务 — Jena SPARQL + LLM 辅助生成 SPARQL

核心路径:
- Jena TDB2 → Schema 探测 → LLM 生成 SPARQL → Jena 执行 → 返回结果
- 不依赖任何外部语义层库，仅通过 HTTP 调用 Java 后端的 Jena 服务。
"""
import asyncio
from typing import Any

from ..utils.logger import get_logger

logger = get_logger(__name__)


class QueryService:
    """知识查询服务。

    Jena TDB2 → Schema 探测 → LLM 生成 SPARQL * 兜底浏览 → Jena 执行 → 结果聚合

    所有对 Jena TDB2 的访问均通过注入的 JenaClient 完成，
    LangGraph 执行节点只调用 QueryService，不直接访问 Jena。
    """

    def __init__(self, jena_client, config):
        self.jena = jena_client
        self.config = config

    # ================================================================
    # SWRL 规则提取（纯 Python 正则解析）
    # ================================================================

    def extract_swrl_rules_from_jena(self, turtle_data: str) -> list[str]:
        """从 Jena Turtle RDF 数据中提取 SWRL 规则。

        SWRL 规则在 Jena TDB2 中存储为 RDF swrl:Imp 实例，
        包含 swrl:body / swrl:head 及各类 Atom。
        这里解析 Turtle 字符串，提取规则的文本表示。
        """
        rules: list[str] = []
        try:
            import re
            imp_pattern = re.compile(
                r'(<[^>]+>)\s+rdf:type\s+swrl:Imp\s*[.;]',
                re.IGNORECASE,
            )
            for match in imp_pattern.finditer(turtle_data):
                rule_iri = match.group(1)
                rules.append(rule_iri)
            logger.info(f"从 Turtle 数据提取到 {len(rules)} 条 SWRL 规则 (swrl:Imp)")
        except Exception as e:
            logger.warning(f"SWRL 规则提取失败: {e}")
        return rules

    # ================================================================
    # Schema 辅助方法
    # ================================================================

    @staticmethod
    def _extract_prefixes_from_schema(classes: list, properties: list) -> dict[str, str]:
        """从 Schema 中的类/属性 IRI 提取 PREFIX 映射。"""
        import re

        prefixes: dict[str, str] = {}
        seen_namespaces: dict[str, int] = {}

        all_iris = [c.get("iri", "") for c in (classes or [])]
        all_iris += [p.get("iri", "") for p in (properties or [])]

        for iri in all_iris:
            if not iri:
                continue
            m = re.match(r"^(.+[#/])([^#/]+)$", iri)
            if m:
                ns = m.group(1)
                seen_namespaces[ns] = seen_namespaces.get(ns, 0) + 1

        if not seen_namespaces:
            return prefixes

        default_ns = max(seen_namespaces, key=seen_namespaces.get)
        prefixes[""] = default_ns

        prefix_chars = "abcdefghijklmnopqrstuvwxyz"
        idx = 0
        for ns in seen_namespaces:
            if ns == default_ns:
                continue
            if idx < len(prefix_chars):
                prefixes[prefix_chars[idx]] = ns
                idx += 1

        return prefixes

    @staticmethod
    def _format_prefix_declarations(prefixes: dict[str, str]) -> str:
        """格式化 PREFIX 声明文本。"""
        lines = []
        for prefix, ns in prefixes.items():
            if prefix:
                lines.append(f"PREFIX {prefix}: <{ns}>")
            else:
                lines.append(f"PREFIX : <{ns}>")
        return "\n".join(lines)

    @staticmethod
    def _format_class_short(iri: str, prefixes: dict[str, str]) -> str:
        """将完整 IRI 转换为前缀简写形式。"""
        for prefix, ns in prefixes.items():
            if iri.startswith(ns):
                local = iri[len(ns):]
                if prefix:
                    return f"{prefix}:{local}"
                else:
                    return f":{local}"
        return iri

    # ================================================================
    # SPARQL 生成辅助
    # ================================================================

    async def _sample_data_property_values(
        self, ontology_kb_ids: list[str], classes: list, properties: list
    ) -> dict[str, list[str]]:
        """对主要类采样数据属性的实际存储值（并行化类级 SPARQL）。"""
        samples: dict[str, list[str]] = {}
        if not classes or not ontology_kb_ids:
            return samples

        all_prop_iris = [p.get("iri", "") for p in (properties or []) if p.get("iri")]
        if not all_prop_iris:
            return samples

        business_classes = [
            c for c in classes
            if "owl" not in c.get("iri", "").lower()
            and "rdfs" not in c.get("iri", "").lower()
        ][:3]

        async def _sample_one_class(cls: dict) -> dict[str, list[str]]:
            cls_samples: dict[str, list[str]] = {}
            cls_iri = cls.get("iri", "")
            if not cls_iri:
                return cls_samples

            prop_optionals = ""
            prop_var_map: dict[str, str] = {}
            for idx, piri in enumerate(all_prop_iris[:10]):
                var_name = f"v{idx}"
                prop_optionals += f"\n    OPTIONAL {{ ?s <{piri}> ?{var_name} }}"
                prop_var_map[var_name] = piri

            sample_sparql = (
                f"SELECT * WHERE {{\n"
                f"  ?s a <{cls_iri}> .\n"
                f"  FILTER(!isBlank(?s))\n"
                f"{prop_optionals}\n"
                f"}} LIMIT 5"
            )

            try:
                result = await self.jena.multi_kb_sparql(ontology_kb_ids, sample_sparql)
                data = result.get("data", result) if isinstance(result, dict) else result
                if isinstance(data, dict) and "data" in data:
                    data = data["data"]
                bindings = data.get("results", data.get("bindings", []))
                if isinstance(bindings, list):
                    for binding in bindings:
                        for var_name, prop_iri in prop_var_map.items():
                            val = binding.get(var_name)
                            if val and isinstance(val, str) and len(val) < 200:
                                if prop_iri not in cls_samples:
                                    cls_samples[prop_iri] = []
                                if val not in cls_samples[prop_iri] and len(cls_samples[prop_iri]) < 5:
                                    cls_samples[prop_iri].append(val)
            except Exception as e:
                logger.debug(f"数据属性采样失败 (class={cls_iri}): {e}")
            return cls_samples

        if business_classes:
            per_class_results = await asyncio.gather(
                *[_sample_one_class(c) for c in business_classes],
                return_exceptions=True,
            )
            for result in per_class_results:
                if isinstance(result, dict):
                    for prop_iri, vals in result.items():
                        if prop_iri not in samples:
                            samples[prop_iri] = []
                        for v in vals:
                            if v not in samples[prop_iri] and len(samples[prop_iri]) < 5:
                                samples[prop_iri].append(v)

        if samples:
            logger.info(f"数据属性采样完成: {len(samples)} 个属性有样本值 (并行)")
        return samples

    @staticmethod
    def _fix_chinese_date_in_sparql(sparql: str) -> str:
        """修正 SPARQL FILTER 中的中文日期引用，转换为存储格式匹配模式。"""
        import re as _re

        original = sparql

        fixed = _re.sub(
            r'"\d{4}年(\d{1,2})月(\d{1,2})日"',
            lambda m: f'"-{int(m.group(1)):02d}-{int(m.group(2)):02d}"',
            sparql,
        )

        fixed = _re.sub(
            r'"(\d{1,2})月(\d{1,2})日"',
            lambda m: f'"-{int(m.group(1)):02d}-{int(m.group(2)):02d}"',
            fixed,
        )

        fixed = _re.sub(
            r'"(\d{1,2})月(?:份)?"',
            lambda m: f'"-{int(m.group(1)):02d}"',
            fixed,
        )

        fixed = _re.sub(
            r'"(\d{1,2})日"',
            lambda m: f'"-{int(m.group(1)):02d}"',
            fixed,
        )

        if fixed != original:
            fixed = _re.sub(
                r'(\?\w+)\s*=\s*"(-\d{2}(?:-\d{2})?)"',
                r'CONTAINS(STR(\1), "\2")',
                fixed,
            )
            logger.info("[QueryService] 中文日期自动转换已执行")

        return fixed

    @staticmethod
    def _fix_sparql_with_schema(sparql: str, classes: list, properties: list) -> str:
        """后处理修正 SPARQL：将 LLM 错误使用的中文label/缩写name 替换为正确的完整 IRI。"""
        import re as _re

        if not sparql or (not classes and not properties):
            return sparql

        ref_to_iri: dict[str, str] = {}
        lower_to_iri: dict[str, str] = {}
        all_items = list(classes or []) + list(properties or [])

        for item in all_items:
            iri = item.get("iri", "")
            if not iri:
                continue
            label = (item.get("label") or "").strip()
            name = (item.get("name") or "").strip()
            if label:
                ref_to_iri[label] = iri
                lower_to_iri[label.lower()] = iri
                if "·" in label or "." in label:
                    short_label = label.split("·")[-1].split(".")[-1].strip()
                    if short_label and short_label != label:
                        ref_to_iri[short_label] = iri
                        lower_to_iri[short_label.lower()] = iri
            if name and name != label:
                ref_to_iri[name] = iri
                lower_to_iri[name.lower()] = iri
            local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
            if local_name:
                ref_to_iri[local_name] = iri
                lower_to_iri[local_name.lower()] = iri

        if not ref_to_iri:
            logger.info("[QueryService] SPARQL 修正跳过：无 Schema 映射")
            return sparql

        sorted_refs = sorted(ref_to_iri.items(), key=lambda x: -len(x[0]))

        parts = _re.split(r'("(?:[^"\\]|\\.)*")', sparql)
        fixed = False
        fix_details = []

        all_refs_before = _re.findall(r'(?<![a-zA-Z0-9_<>]):([a-zA-Z_][a-zA-Z0-9_]*)', sparql)
        logger.info(f"[QueryService] SPARQL 修正前 :refs={all_refs_before}, schema_keys={list(ref_to_iri.keys())[:20]}")

        for i in range(len(parts)):
            if i % 2 == 0:
                original = parts[i]

                for ref, iri in sorted_refs:
                    new_text = _re.sub(
                        r'(?<![a-zA-Z0-9_]):' + _re.escape(ref) + r'(?![a-zA-Z0-9_])',
                        f'<{iri}>',
                        parts[i],
                    )
                    if new_text != parts[i]:
                        fix_details.append(f":{ref} → <{iri}> (精确)")
                    parts[i] = new_text

                remaining_refs = _re.findall(r'(?<![a-zA-Z0-9_]):([a-zA-Z_][a-zA-Z0-9_]*)', parts[i])
                for ref in remaining_refs:
                    ref_lower = ref.lower()
                    if ref_lower.startswith("http"):
                        continue
                    matched_iri = lower_to_iri.get(ref_lower)
                    match_method = "大小写"
                    if not matched_iri:
                        candidates = []
                        for schema_local_lower, iri in lower_to_iri.items():
                            if len(ref_lower) >= 3 and ref_lower in schema_local_lower:
                                candidates.append((len(schema_local_lower), iri, schema_local_lower))
                        if candidates:
                            candidates.sort()
                            best = candidates[0]
                            matched_iri = best[1]
                            match_method = f"子串({best[2]})"
                        else:
                            logger.warning(f"[QueryService] SPARQL 未匹配 :{ref} (候选项=0)")
                    if matched_iri:
                        fix_details.append(f":{ref} → <{matched_iri}> ({match_method})")
                        parts[i] = _re.sub(
                            r'(?<![a-zA-Z0-9_]):' + _re.escape(ref) + r'(?![a-zA-Z0-9_])',
                            f'<{matched_iri}>',
                            parts[i],
                        )

                if parts[i] != original:
                    fixed = True

        result = ''.join(parts)
        if fixed:
            logger.info(f"[QueryService] SPARQL 自动修正: {', '.join(fix_details)}")
            logger.info(f"[QueryService] SPARQL 修正后: {result[:300]}")

        result = QueryService._ensure_select_distinct(result)
        return result

    @staticmethod
    def _ensure_select_distinct(sparql: str) -> str:
        """确保 SPARQL SELECT 查询使用 DISTINCT。"""
        import re as _re
        pattern = _re.compile(r'\bSELECT\s+(?!(?:DISTINCT|REDUCED)\b)', _re.IGNORECASE)
        if pattern.search(sparql):
            sparql = pattern.sub('SELECT DISTINCT ', sparql, count=1)
            logger.info("[QueryService] SPARQL SELECT 已注入 DISTINCT")
        return sparql

    @staticmethod
    def _generate_fallback_sparql(classes: list, properties: list, entity_keywords: list[str] | None = None) -> str | None:
        """生成兜底 SPARQL 查询：浏览主要业务类的实例及关键属性。"""
        if not classes:
            return None

        business_classes = []
        for c in classes:
            iri = c.get("iri", "")
            label = c.get("label", "")
            if iri and "owl" not in iri.lower() and "rdfs" not in iri.lower():
                business_classes.append(c)

        if not business_classes:
            business_classes = classes

        target_classes = business_classes[:5]

        name_props = []
        other_props = []
        for p in (properties or []):
            iri = p.get("iri", "")
            label = (p.get("label") or "").lower()
            local = iri.rsplit("#", 1)[-1].lower() if "#" in iri else iri.rsplit("/", 1)[-1].lower() if "/" in iri else iri.lower()
            if any(kw in local or kw in label for kw in ("name", "label", "名称")):
                name_props.append(iri)
            else:
                other_props.append(iri)

        display_props = (name_props + other_props)[:6]

        prefixes = QueryService._extract_prefixes_from_schema(classes, properties or [])
        prefix_decl = QueryService._format_prefix_declarations(prefixes) if prefixes else ""

        prop_optionals = ""
        prop_vars = ""
        for idx, piri in enumerate(display_props):
            safe_name = f"prop{idx}"
            prop_optionals += f"\n    OPTIONAL {{ ?instance <{piri}> ?{safe_name} }}"
            prop_vars += f" ?{safe_name}"

        name_filter = ""
        if entity_keywords:
            escaped = " ".join(entity_keywords[:3]).replace('\\', '\\\\').replace('"', '\\"')
            name_filter = (
                f'\n  FILTER('
                + ' || '.join(
                    f'EXISTS {{ ?instance ?nameProp ?nameVal . FILTER(CONTAINS(LCASE(STR(?nameVal)), "{kw.lower()}")) }}'
                    for kw in entity_keywords[:3]
                )
                + ')'
            )

        values_clause = " ".join(f"<{c.get('iri', '')}>" for c in target_classes if c.get("iri"))

        if not values_clause:
            return None

        sparql = f"""{prefix_decl}
SELECT DISTINCT ?instance ?class{prop_vars}
WHERE {{
    ?instance a ?class .
    VALUES ?class {{ {values_clause} }}
    FILTER(!isBlank(?instance))
{prop_optionals}{name_filter}
}}
LIMIT 30"""
        return sparql.strip()

    # ================================================================
    # LLM 辅助：用户问题 → SPARQL
    # ================================================================

    async def _generate_sparql_from_query(
        self,
        query: str,
        schema_context: dict,
        ontology_kb_ids: list[str],
        model: str,
        intent: str,
    ) -> str | None:
        """使用 LLM 将用户自然语言问题翻译为 SPARQL 查询。"""
        from .llm_resolver import resolve_llm

        llm = await resolve_llm(model, self.config.server_api_url)

        classes = schema_context.get("classes", []) or []
        obj_props = schema_context.get("objectProperties", []) or []

        if not classes and not obj_props:
            logger.info("Schema 探测无结果，跳过大模型 SPARQL 生成")
            return None

        prefixes = self._extract_prefixes_from_schema(classes, obj_props)
        prefix_decl = self._format_prefix_declarations(prefixes) if prefixes else ""

        data_samples = schema_context.get("dataPropertySamples", None)
        if not data_samples:
            data_samples = await self._sample_data_property_values(
                ontology_kb_ids, classes, obj_props
            )
        else:
            logger.info(f"使用 Java 后端预采样的数据属性值: {len(data_samples)} 个属性")

        _SYS_NS = ("http://www.w3.org/1999/02/22-rdf-syntax-ns#",
                   "http://www.w3.org/2000/01/rdf-schema#",
                   "http://www.w3.org/2002/07/owl#",
                   "http://www.w3.org/2001/XMLSchema#")
        def _is_sys(iri: str) -> bool:
            return any(iri.startswith(ns) for ns in _SYS_NS)

        business_classes = [c for c in classes if c.get("iri") and not _is_sys(c["iri"])]
        system_classes = [c for c in classes if c.get("iri") and _is_sys(c["iri"])]
        display_classes = (business_classes + system_classes)[:30]

        class_lines = []
        for c in display_classes:
            iri = c.get("iri", "")
            label = c.get("label", "")
            if iri:
                local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
                line = f"  - `<{iri}>` (本地名: {local_name}, 中文名: {label})"
            else:
                line = f"  - {label}"
            class_lines.append(line)
        class_list = "\n".join(class_lines)

        business_props = [p for p in obj_props if p.get("iri") and not _is_sys(p["iri"])]
        system_props = [p for p in obj_props if p.get("iri") and _is_sys(p["iri"])]
        display_props = (business_props + system_props)[:40]

        class_iri_to_label: dict[str, str] = {}
        for c in classes:
            iri = c.get("iri", "")
            if iri:
                label = c.get("label", "")
                local = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
                class_iri_to_label[iri] = label or local

        prop_lines = []
        domain_to_props: dict[str, list[dict]] = {}
        for p in display_props:
            iri = p.get("iri", "")
            if iri:
                local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
                domain_iri = p.get("domain", "")
                domain_label = ""
                if domain_iri and domain_iri in class_iri_to_label:
                    domain_label = f", 属于类: {class_iri_to_label[domain_iri]}"
                    domain_key = class_iri_to_label[domain_iri]
                elif domain_iri:
                    domain_local = domain_iri.rsplit("#", 1)[-1] if "#" in domain_iri else domain_iri.rsplit("/", 1)[-1]
                    domain_label = f", 属于类: {domain_local}"
                    domain_key = domain_local
                else:
                    domain_key = "__no_domain__"
                if domain_key not in domain_to_props:
                    domain_to_props[domain_key] = []
                domain_to_props[domain_key].append(p)
                line = f"  - `<{iri}>` (本地名: {local_name}{domain_label})"
            else:
                line = f"  - {p.get('label', p.get('name', ''))}"
            prop_lines.append(line)
        prop_list = "\n".join(prop_lines)

        domain_group_lines = []
        if domain_to_props:
            domain_group_lines.append("### ⚠️ 属性按领域类分组（优先使用 domain 类对应的变量）")
            domain_group_lines.append("")
            domain_group_lines.append("**数据属性（如 address, userName）应挂在 domain 类对应的变量上。**")
            domain_group_lines.append("**对象属性连接两个类时，两个方向都可以尝试：如 `?customer ownsBill ?bill` 和 `?bill belongsToCustomer ?customer` 任选一个即可。**")
            domain_group_lines.append("**例如：`address` 的 domain 是 `Customer`，应写成 `?customer <...address> ?address`，不要挂在 `?bill` 上。**")
            domain_group_lines.append("")
            for domain_local, props in domain_to_props.items():
                if domain_local == "__no_domain__":
                    continue
                prop_names = []
                for p in props:
                    iri = p.get("iri", "")
                    local = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1] if "/" in iri else iri
                    prop_names.append(local)
                domain_group_lines.append(f"  - **{domain_local}** 拥有的属性: {', '.join(prop_names)}")
            no_domain_props = domain_to_props.get("__no_domain__", [])
            if no_domain_props:
                no_domain_names = []
                for p in no_domain_props[:20]:
                    iri = p.get("iri", "")
                    no_domain_names.append(iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1] if "/" in iri else iri)
                domain_group_lines.append(f"  - 未声明 domain 的属性: {', '.join(no_domain_names)}")
        domain_group_section = "\n".join(domain_group_lines)

        sample_lines = []
        if data_samples:
            sample_lines.append("## 数据属性实际存储值采样（生成 FILTER 时参考这些真实值）")
            for prop_iri, values in data_samples.items():
                local = prop_iri.rsplit("#", 1)[-1] if "#" in prop_iri else prop_iri.rsplit("/", 1)[-1]
                vals_str = ", ".join(f'"{v}"' for v in values[:5])
                sample_lines.append(f"  - `{local}` 实际值示例: [{vals_str}]")
        sample_section = "\n".join(sample_lines)

        prompt = f"""你是 SPARQL 查询生成器。你的任务是**严格复制**下面 Schema 中的 IRI 来构建查询。

## 命名空间声明（生成 SPARQL 时直接复制使用）
{prefix_decl if prefix_decl else '（无命名空间信息）'}

## ★ 知识图谱中实际存在的类和属性（只能使用这些 IRI，严禁编造）
### 类:
{class_list}

### 属性:
{prop_list}
{domain_group_section}
{sample_section}

## 用户问题
{query}

## ⚠️ 关键规则（违反任何一条都会导致查询返回 0 结果）
1. **只能使用上面「属性」列表中列出的 IRI**，不能自己编造或猜测属性名
   - 例如上面列出了 `<http://...#hasUserName>`，你就只能写 `<http://...#hasUserName>`
   - **绝不能**写成 `:userName`、`<http://...#userName>` 或任何上面没出现的 IRI
2. **完整复制 IRI**：把上面列出的 `<http://...>` 原样复制到 SPARQL 中
3. **禁止前缀缩写**：不要用 `:xxx` 缩写，全部写 `<http://...>` 完整格式
4. **★★★ 属性必须用在正确的类上 ★★★**
   - 上面属性列表中标注了每个属性「属于类: XXX」，这是 rdfs:domain 约束
   - 查询时变量必须先声明类型：`?var a <DomainClassIRI> .` 再使用该类的属性
   - **错误示例**：`?bill <.../userName> "张三" .`  ← userName 属于 Customer 类，不能直接用在 ElectricityBill 上
   - **正确写法**：`?customer a <.../Customer> . ?customer <.../userName> "张三" .`
   - 如果问题涉及跨类查询（如"某用户的账单"），需要通过对象属性导航：
     `?bill a <.../ElectricityBill> . ?bill <.../belongsToCustomer> ?customer . ?customer <.../userName> "张三" .`
   - **连接两个类的对象属性（如 ownsBill、belongsToCustomer）两个方向都可以尝试**：`{{ ?customer <...ownsBill> ?bill . }}` 和 `{{ ?bill <...belongsToCustomer> ?customer . }}` 任选一个。TDB2 不同实例可能只有单一方向的连接，如果用错方向会导致 0 结果，如果一种方向无结果请尝试另一种
5. **★★★ 日期/月份/编号等结构化字段不要直接抄用户输入 ★★★**
   - 用户说"2月"不代表数据存的就是"2月"，必须参考「数据属性实际存储值采样」中的真实格式
   - 用户说"6月26日"不代表数据存的就是"6月26日"，如果采样值格式为 "2026-06-26"，必须拆解为 "-06-26" 再用 CONTAINS
   - **日期转换速查表（用户输入 → FILTER 匹配模式）**：
     | 用户输入 | 采样格式 "YYYY-MM-DD" 时 | 无采样值时推断 |
     | "6月" | `CONTAINS(STR(?d), "-06")` | `CONTAINS(STR(?d), "-06")` |
     | "26日" | `CONTAINS(STR(?d), "-26")` | `CONTAINS(STR(?d), "-26")` |
     | "6月26日" | `CONTAINS(STR(?d), "-06-26")` | `CONTAINS(STR(?d), "-06-26")` |
     | "2026年6月26日" | `CONTAINS(STR(?d), "2026-06-26")` | `CONTAINS(STR(?d), "2026-06-26")` |
   - 核心原则：**永远不要**在 FILTER 中保留中文"年/月/日"字样，必须转换为短横线数字格式
6. 从用户问题提取人名/实体名等文本字段用 FILTER(CONTAINS(LCASE(STR(?var)), "关键词"))
7. 如果有「数据属性实际存储值采样」，必须严格参考这些真实值来确定 FILTER 条件中的匹配字符串格式
8. LIMIT 不超过 50
9. **只返回 SPARQL 查询文本**，不要包含解释或 markdown 代码块
"""

        try:
            response = await llm.ainvoke(prompt)
            sparql = response.content.strip()

            import re as _re_extract

            code_fence = _re_extract.search(
                r'```(?:sparql|SPARQL)?\s*\n(.*?)\n```', sparql, _re_extract.DOTALL
            )
            if code_fence:
                sparql = code_fence.group(1).strip()
            else:
                sparql_start = _re_extract.search(
                    r'(?:^|\n|```)\s*(PREFIX\s|SELECT\s|ASK\s|CONSTRUCT\s|DESCRIBE\s|BASE\s)',
                    sparql, _re_extract.IGNORECASE
                )
                if not sparql_start:
                    sparql_start = _re_extract.search(
                        r'(PREFIX\s|SELECT\s|ASK\s|CONSTRUCT\s|DESCRIBE\s|BASE\s)',
                        sparql, _re_extract.IGNORECASE
                    )
                if sparql_start:
                    sparql = sparql[sparql_start.start(1):].strip()
                    if sparql.endswith("```"):
                        sparql = sparql[:-3].strip()

            sparql_upper = sparql.upper().strip()
            if sparql_upper.startswith(("SELECT", "ASK", "CONSTRUCT", "DESCRIBE", "PREFIX")):
                sparql = self._fix_sparql_with_schema(sparql, classes, obj_props)
                sparql = self._fix_chinese_date_in_sparql(sparql)
                logger.info(f"LLM 生成 SPARQL ({len(sparql)} 字符): {sparql[:200]}...")
                return sparql
            else:
                logger.warning(f"LLM 生成的 SPARQL 格式异常: {sparql[:200]}")
                return None
        except Exception as e:
            logger.warning(f"LLM SPARQL 生成调用失败: {e}")
            return None

    # ================================================================
    # 单实体快速通道：绕过 LLM SPARQL 规划，直接暴力穷举
    # ================================================================

    @staticmethod
    def _classify_query_type(query: str) -> str:
        """快速分类查询类型（纯规则，<1ms）：single_entity | complex_query"""
        import re as _re
        complex_patterns = [
            r'(哪些|什么|哪个|什么).{0,5}(企业|公司|产品|项目|客户)',
            r'(对比|比较|区别|diff|vs\.?\s)',
            r'(最多|最少|最高|最低|排名|top\s*\d|前\d)',
            r'(平均|统计|汇总|总共|多少|数量|计|count)',
            r'(大于|小于|超过|不低于|高于|低于|以上)',
            r'(预测|分析|推荐|评估|建议|判断)',
            r'(一下|情况|说明|介绍|怎么|如何|为什么)',
            r'是.{0,10}(吗|[?？])',
            r'.{0,5}(吗|呢)[?？]?$',
        ]
        for pattern in complex_patterns:
            if _re.search(pattern, query):
                logger.info(f"[QueryService] 复杂查询: pattern={pattern}")
                return "complex_query"
        # 检测日期/时间过滤条件 → complex（暴力穷举无法处理时间条件）
        if _re.search(r'\d{1,4}\s*[年月]\s*\d{0,2}\s*[日号]?', query):
            logger.info(f"[QueryService] 检测到日期模式，走复杂查询通道")
            return "complex_query"
        _ENTITY_SUFFIX = r'(?:有限公司|股份有限公司|有限责任公司|集团|科技|银行|证券|保险|基金|实业|控股|建设|工程|医药|光电|数据|技术|智能)'
        entities = _re.findall(rf'[一-鿿\w]{{2,}}{_ENTITY_SUFFIX}', query)
        if not entities:
            entities = _re.findall(r'[一-鿿]{4,}', query)
        question_words = {'哪些', '什么', '哪个', '怎么', '如何', '为什么', '多少', '怎样',
                          '有没有', '是不是', '请问', '帮我', '查询', '我想', '介绍一下',
                          '是什么', '怎么样', '怎么办', '什么时候'}
        if [e for e in entities if e not in question_words]:
            return "single_entity"
        return "complex_query"

    @staticmethod
    def _extract_entity_name(query: str) -> str | None:
        """从问题中提取实体名（纯规则）"""
        import re as _re
        cleaned = _re.sub(
            r'^(请(?:你|您)?|帮我|查询|查一下|查|查看|获取|了解|'
            r'介绍一下|说说|讲讲|告诉我|想知道)',
            '', query
        ).strip()
        # 剥离日期/时间前缀，防止数字日期中的"月""日"与后续中文实体名合并
        cleaned = _re.sub(r'\d{1,4}\s*年\s*\d{1,2}\s*月\s*\d{1,2}\s*[日号]?', '', cleaned)
        cleaned = _re.sub(r'\d{1,2}\s*月\s*\d{1,2}\s*[日号]?', '', cleaned)
        cleaned = _re.sub(r'\d{1,2}\s*[月日号]', '', cleaned)
        cleaned = cleaned.strip()
        quoted = _re.findall(r'[""]([^""]{2,})[""]', cleaned)
        if not quoted:
            quoted = _re.findall(r'[《]([^《》]{2,})[》]', cleaned)
        if quoted:
            return quoted[0]
        full_entity = _re.findall(
            r'[一-鿿\w]{2,}(?:有限公司|股份有限公司|有限责任公司|'
            r'集团|科技|银行|证券|保险|基金|实业|控股|建设|工程)',
            cleaned
        )
        if full_entity:
            return max(full_entity, key=len)
        stop_words = {'哪些', '什么', '哪个', '怎么', '如何', '为什么', '多少', '怎样',
                      '有没有', '是不是', '请问', '帮我', '查询', '我想', '介绍一下',
                      '的情况', '的信息', '的详情', '的资料', '有哪些', '是什么', '怎么样'}
        segments = _re.findall(r'[一-鿿]{3,}', cleaned)
        for seg in segments:
            seg_stripped = seg
            for sw in stop_words:
                seg_stripped = seg_stripped.replace(sw, '')
            if len(seg_stripped) >= 3:
                return seg_stripped
        return None

    async def _execute_entity_bruteforce(
        self, entity_name: str, ontology_kb_ids: list[str], schema_context: dict
    ) -> list[dict]:
        """单实体暴力穷举：搜索实体 → 获取所有属性 → 递归展开关联（深度2）"""
        import time as _time
        start_time = _time.time()
        safe_name = entity_name.replace('\\', '\\\\').replace('"', '\\"')
        sparql_results = []
        visited_iris = set()

        _META_NS = (
            "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
            "http://www.w3.org/2000/01/rdf-schema#",
            "http://www.w3.org/2002/07/owl#",
        )

        # Step 1: 搜索匹配的实体 IRI
        find_sparql = (
            "SELECT DISTINCT ?entity ?class ?label WHERE {\n"
            "  ?entity ?anyProp ?label .\n"
            "  FILTER(isLiteral(?label))\n"
            f"  FILTER(CONTAINS(?label, \"{safe_name}\"))\n"
            "  OPTIONAL { ?entity a ?class }\n"
            "} LIMIT 10"
        )
        logger.info(f"[QueryService] Bruteforce Step 1: search entity '{entity_name}'")
        try:
            result = await self.jena.multi_kb_sparql(ontology_kb_ids, find_sparql)
            data = result.get("data", result) if isinstance(result, dict) else result
            if isinstance(data, dict) and "data" in data:
                data = data["data"]
            bindings = data.get("results", data.get("bindings", [])) if isinstance(data, dict) else []
        except Exception as e:
            logger.warning(f"[QueryService] Bruteforce Step 1 failed: {e}")
            return []

        if not bindings:
            logger.info(f"[QueryService] Bruteforce: no entity found for '{entity_name}'")
            return []

        logger.info(f"[QueryService] Bruteforce Step 1: found {len(bindings)} entities")

        # Step 2: 对每个实体获取所有属性
        for b in bindings[:5]:  # 最多5个匹配实体
            if isinstance(b, dict):
                iri = b.get("entity", {}).get("value", "") if isinstance(b.get("entity"), dict) else str(b.get("entity", ""))
                label = b.get("label", {})
                if isinstance(label, dict):
                    label = label.get("value", entity_name)
                else:
                    label = str(label) if label else entity_name
                class_iri = b.get("class", {})
                class_iri = class_iri.get("value", "") if isinstance(class_iri, dict) else str(class_iri) if class_iri else ""
            else:
                continue

            if not iri or iri in visited_iris:
                continue
            if any(iri.startswith(ns) for ns in _META_NS):
                continue
            visited_iris.add(iri)

            props_sparql = (
                "SELECT ?prop ?value ?valueLabel WHERE {\n"
                f"  <{iri}> ?prop ?value .\n"
                "  OPTIONAL { ?value <http://www.w3.org/2000/01/rdf-schema#label> ?valueLabel }\n"
                "  FILTER(?prop NOT IN ("
                "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>, "
                "<http://www.w3.org/2000/01/rdf-schema#label>))\n"
                "} LIMIT 200"
            )
            try:
                r = await self.jena.multi_kb_sparql(ontology_kb_ids, props_sparql)
                d = r.get("data", r) if isinstance(r, dict) else r
                if isinstance(d, dict) and "data" in d:
                    d = d["data"]
                prop_bindings = d.get("results", d.get("bindings", [])) if isinstance(d, dict) else []
            except Exception as e:
                logger.warning(f"[QueryService] Bruteforce props failed for {iri}: {e}")
                continue

            # 格式化结果
            formatted_rows = []
            datatype_props = {}  # propLabel → [values]
            object_props = []    # (propIri, targetIri, targetLabel)

            for pb in prop_bindings:
                if not isinstance(pb, dict):
                    continue
                prop_iri = pb.get("prop", {}).get("value", "") if isinstance(pb.get("prop"), dict) else str(pb.get("prop", ""))
                val = pb.get("value", {})
                val_type = val.get("type", "") if isinstance(val, dict) else ""
                val_value = val.get("value", "") if isinstance(val, dict) else str(val)
                val_label = pb.get("valueLabel", {})
                if isinstance(val_label, dict):
                    val_label = val_label.get("value", "")

                prop_local = prop_iri.rsplit("#", 1)[-1] if "#" in prop_iri else prop_iri.rsplit("/", 1)[-1]

                if val_type == "uri" and val_value:
                    target_label = val_label or val_value.rsplit("#", 1)[-1] if "#" in val_value else val_value.rsplit("/", 1)[-1]
                    object_props.append((prop_local, val_value, target_label))
                    formatted_rows.append({"属性": prop_local, "值": target_label, "类型": "关联实体"})
                elif val_value:
                    if prop_local not in datatype_props:
                        datatype_props[prop_local] = []
                    if val_value not in datatype_props[prop_local]:
                        datatype_props[prop_local].append(val_value)
                    formatted_rows.append({"属性": prop_local, "值": val_value, "类型": "属性值"})

            sparql_results.append({
                "query": f"实体: {label}",
                "sparql": props_sparql,
                "description": f"实体属性展开: {label} (class={class_iri})",
                "success": True,
                "data": {
                    "results": formatted_rows,
                    "entity_iri": iri,
                    "entity_label": label,
                    "entity_class": class_iri,
                    "datatype_props": datatype_props,
                    "object_props": object_props,
                },
                "result_count": len(formatted_rows),
            })

            # Step 3: 递归展开关联实体（对齐 entity_full_profile: 深度5, visited去重, 总量≤100）
            MAX_DEPTH = 5
            MAX_TOTAL = 100
            expand_queue = [(iri, 0)]  # (iri, depth)

            while expand_queue and len(visited_iris) < MAX_TOTAL:
                current_iri, current_depth = expand_queue.pop(0)
                if current_depth >= MAX_DEPTH:
                    continue

                obj_sparql = (
                    "SELECT ?prop ?target ?targetLabel ?targetClass WHERE {\n"
                    f"  <{current_iri}> ?prop ?target .\n"
                    "  FILTER(isIRI(?target))\n"
                    "  FILTER(?prop NOT IN ("
                    "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>, "
                    "<http://www.w3.org/2000/01/rdf-schema#label>))\n"
                    "  OPTIONAL { ?target <http://www.w3.org/2000/01/rdf-schema#label> ?targetLabel }\n"
                    "  OPTIONAL { ?target a ?targetClass }\n"
                    "} LIMIT 30"
                )
                try:
                    r_edges = await self.jena.multi_kb_sparql(ontology_kb_ids, obj_sparql)
                    d_edges = r_edges.get("data", r_edges) if isinstance(r_edges, dict) else {}
                    if isinstance(d_edges, dict) and "data" in d_edges:
                        d_edges = d_edges["data"]
                    edge_bindings = d_edges.get("results", d_edges.get("bindings", [])) if isinstance(d_edges, dict) else []
                except Exception:
                    continue

                for eb in edge_bindings:
                    if len(visited_iris) >= MAX_TOTAL:
                        break
                    prop_iri = eb.get("prop", {}).get("value", "") if isinstance(eb.get("prop"), dict) else str(eb.get("prop", ""))
                    target_iri = eb.get("target", {}).get("value", "") if isinstance(eb.get("target"), dict) else str(eb.get("target", ""))
                    target_label = eb.get("targetLabel", {})
                    target_label = target_label.get("value", "") if isinstance(target_label, dict) else str(target_label) if target_label else ""
                    if not target_label:
                        target_label = target_iri.rsplit("#", 1)[-1] if "#" in target_iri else target_iri.rsplit("/", 1)[-1]
                    target_class = eb.get("targetClass", {})
                    target_class = target_class.get("value", "") if isinstance(target_class, dict) else str(target_class) if target_class else ""
                    prop_local = prop_iri.rsplit("#", 1)[-1] if "#" in prop_iri else prop_iri.rsplit("/", 1)[-1]

                    if not target_iri or target_iri in visited_iris:
                        continue
                    if any(target_iri.startswith(ns) for ns in _META_NS):
                        continue
                    visited_iris.add(target_iri)

                    rel_sparql = (
                        "SELECT ?prop ?value WHERE {\n"
                        f"  <{target_iri}> ?prop ?value .\n"
                        "  FILTER(isLiteral(?value))\n"
                        "  FILTER(?prop NOT IN ("
                        "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>, "
                        "<http://www.w3.org/2000/01/rdf-schema#label>))\n"
                        "} LIMIT 200"
                    )
                    try:
                        rr = await self.jena.multi_kb_sparql(ontology_kb_ids, rel_sparql)
                        dd = rr.get("data", rr) if isinstance(rr, dict) else rr
                        if isinstance(dd, dict) and "data" in dd:
                            dd = dd["data"]
                        rel_bindings = dd.get("results", dd.get("bindings", [])) if isinstance(dd, dict) else []
                    except Exception:
                        continue

                    rel_datatype = {}
                    for rb in rel_bindings:
                        if not isinstance(rb, dict):
                            continue
                        rp = rb.get("prop", {}).get("value", "") if isinstance(rb.get("prop"), dict) else str(rb.get("prop", ""))
                        rv = rb.get("value", {})
                        rvv = rv.get("value", "") if isinstance(rv, dict) else str(rv)
                        rp_local = rp.rsplit("#", 1)[-1] if "#" in rp else rp.rsplit("/", 1)[-1]
                        if rvv:
                            rel_datatype.setdefault(rp_local, []).append(rvv)

                    cls_local = target_class.rsplit("#", 1)[-1] if "#" in target_class else target_class.rsplit("/", 1)[-1]
                    depth_tag = f"深度{current_depth+1}" if current_depth > 0 else "直接关联"
                    sparql_results.append({
                        "query": f"关联: {target_label}",
                        "description": f"关联实体({depth_tag}): {target_label} (via {prop_local}, type={cls_local})",
                        "success": True,
                        "data": {
                            "entity_label": target_label,
                            "entity_class": target_class,
                            "datatype_props": rel_datatype,
                        },
                        "result_count": sum(len(v) for v in rel_datatype.values()),
                    })

                    if current_depth + 1 < MAX_DEPTH:
                        expand_queue.append((target_iri, current_depth + 1))

        duration_ms = int((_time.time() - start_time) * 1000)
        total_rows = sum(r.get("result_count", 0) for r in sparql_results)
        logger.info(f"[QueryService] Bruteforce done: {len(sparql_results)} queries, {total_rows} rows, {duration_ms}ms")
        return sparql_results

    # ================================================================
    # 统一查询入口
    # ================================================================

    async def unified_query(
        self,
        query: str,
        ontology_kb_ids: list[str] | None = None,
        model: str | None = None,
        intent: str = "general_chat",
    ) -> dict[str, Any]:
        """统一知识查询入口。

        - 本体库 → Schema 探测 + LLM 生成 SPARQL + Jena 执行

        Returns:
            {
                "sparql_results": [...],        # SPARQL 查询结果
                "schema_context": {...},        # 本体 Schema 上下文
                "summary": "..."                # 聚合摘要
            }
        """
        ontology_kb_ids = ontology_kb_ids or []

        results: dict[str, Any] = {
            "sparql_results": [],
            "schema_context": None,
            "summary": "",
        }

        has_ontology = len(ontology_kb_ids) > 0

        if has_ontology:
            # 1. 探测 Schema（类、属性），供 LLM 生成 SPARQL 和对话回答
            schema_context = None
            try:
                schema_result = await self.jena.multi_kb_probe_schema(ontology_kb_ids)
                schema_context = schema_result.get("data", schema_result)
                results["schema_context"] = schema_context
                logger.info(
                    f"Schema 探测完成: {schema_context.get('totalClasses', 0)} 类, "
                    f"{schema_context.get('totalProperties', 0)} 属性"
                )
            except Exception as e:
                logger.warning(f"Schema 探测失败: {e}")

            # ★ 单实体快速通道：正则检测 + 暴力穷举，跳过 LLM SPARQL 生成
            if model and query and schema_context:
                query_type = self._classify_query_type(query)
                if query_type == "single_entity":
                    entity_name = self._extract_entity_name(query)
                    if entity_name:
                        logger.info(f"[QueryService] 单实体快速通道: '{entity_name}' → 暴力穷举")
                        brute_results = await self._execute_entity_bruteforce(
                            entity_name, ontology_kb_ids, schema_context
                        )
                        if brute_results:
                            results["sparql_results"] = brute_results
                            total = sum(r.get("result_count", 0) for r in brute_results)
                            results["summary"] = f"单实体暴力穷举: {entity_name}（{len(brute_results)} 次查询, {total} 条数据）"
                            results["fast_path"] = True
                            logger.info(f"[QueryService] 快速通道完成: {results['summary']}")
                            return results
                        logger.info(f"[QueryService] 暴力穷举无结果，回退 LLM SPARQL...")

            # 2. 根据用户 query + Schema 上下文，用 LLM 生成有意义的 SPARQL
            user_sparql = None
            if model and query and schema_context:
                try:
                    user_sparql = await self._generate_sparql_from_query(
                        query=query,
                        schema_context=schema_context,
                        ontology_kb_ids=ontology_kb_ids,
                        model=model,
                        intent=intent,
                    )
                except Exception as e:
                    logger.warning(f"LLM SPARQL 生成失败: {e}")

            # 3. 执行 SPARQL 查询（user SPARQL + schema overview 并行）
            user_sparql_result_count = 0

            try:
                schema_sparql = (
                    "SELECT DISTINCT ?class (COUNT(?s) AS ?cnt) "
                    "WHERE { ?s a ?class } GROUP BY ?class ORDER BY DESC(?cnt) LIMIT 20"
                )

                async def _run_user_sparql():
                    if not user_sparql:
                        return None
                    try:
                        sr = await self.jena.multi_kb_sparql(ontology_kb_ids, user_sparql)
                        d = sr.get("data", sr) if isinstance(sr, dict) else {}
                        if isinstance(d, dict) and "data" in d:
                            d = d["data"]
                        bindings = d.get("results", d.get("bindings", []))
                        return {
                            "data": d if isinstance(d, dict) else {},
                            "result_count": len(bindings) if isinstance(bindings, list) else 0,
                            "success": d.get("success", False) if isinstance(d, dict) else False,
                        }
                    except Exception as e:
                        logger.warning(f"用户 SPARQL 执行异常: {e}")
                        return None

                async def _run_overview():
                    try:
                        sr = await self.jena.multi_kb_sparql(ontology_kb_ids, schema_sparql)
                        return sr
                    except Exception as e:
                        logger.warning(f"概览查询异常: {e}")
                        return None

                user_result, overview_result = await asyncio.gather(
                    _run_user_sparql(), _run_overview()
                )

                if user_result is not None:
                    user_sparql_success = user_result["success"]
                    user_sparql_result_count = user_result["result_count"]
                    results["sparql_results"].append({
                        "query": query,
                        "sparql": user_sparql,
                        "description": "语义理解查询",
                        "success": user_sparql_success,
                        "data": user_result["data"],
                        "result_count": user_sparql_result_count,
                    })

                if overview_result is not None:
                    results["sparql_results"].append({
                        "query": "Schema 概览",
                        "description": "Schema 概览（各类实例数统计）",
                        "success": overview_result.get("data", {}).get("success", False),
                        "data": overview_result.get("data", {}),
                    })

                # 当 LLM 生成的 SPARQL 返回 0 结果时，自动尝试兜底查询
                if user_sparql and user_sparql_result_count == 0:
                    logger.info("[QueryService] 用户 SPARQL 返回 0 结果，尝试兜底查询...")

                    import re as _re_fb

                    entity_keywords = []
                    kw_matches = _re_fb.findall(r'CONTAINS\([^,]+,\s*"([^"]+)"', user_sparql, _re_fb.IGNORECASE)
                    entity_keywords.extend(kw_matches)
                    kw_matches2 = _re_fb.findall(r'REGEX\([^,]+,\s*"([^"]+)"', user_sparql, _re_fb.IGNORECASE)
                    entity_keywords.extend(kw_matches2)

                    cn_name_matches = _re_fb.findall(r'[一-鿿]{2,4}', query)
                    for name in cn_name_matches:
                        skip_words = {"查询", "搜索", "查找", "请问", "帮助", "帮我", "我要", "我想",
                                      "有没有", "是否有", "多少", "什么", "怎么", "如何", "哪个",
                                      "本月", "上月", "今天", "昨天", "电费", "账单", "金额", "数据",
                                      "用户", "客户", "统计", "列出", "分析", "知识库"}
                        if name not in skip_words and name not in entity_keywords:
                            entity_keywords.append(name)

                    classes = schema_context.get("classes", []) if schema_context else []
                    obj_props = schema_context.get("objectProperties", []) if schema_context else []

                    fallback_sparql = self._generate_fallback_sparql(
                        classes, obj_props, entity_keywords if entity_keywords else None
                    )
                    if fallback_sparql:
                        try:
                            fb_result = await self.jena.multi_kb_sparql(
                                ontology_kb_ids, fallback_sparql
                            )
                            fb_data = fb_result.get("data", fb_result) if isinstance(fb_result, dict) else {}
                            if isinstance(fb_data, dict) and "data" in fb_data:
                                fb_data = fb_data["data"]
                            fb_bindings = fb_data.get("results", fb_data.get("bindings", [])) if isinstance(fb_data, dict) else []
                            fb_count = len(fb_bindings) if isinstance(fb_bindings, list) else 0

                            results["sparql_results"].append({
                                "query": "兜底浏览查询",
                                "sparql": fallback_sparql,
                                "description": "兜底浏览查询（LLM 查询无结果时自动触发）",
                                "success": True,
                                "data": fb_data if isinstance(fb_data, dict) else {},
                                "result_count": fb_count,
                            })
                            if fb_count > 0:
                                user_sparql_result_count = fb_count
                            logger.info(f"[QueryService] 兜底查询完成: {fb_count} 条结果")
                        except Exception as fb_err:
                            logger.warning(f"[QueryService] 兜底查询失败: {fb_err}")
            except Exception as e:
                results["sparql_results"].append({"error": str(e)})
                logger.warning(f"SPARQL 查询失败: {e}")

        # ---- 聚合摘要 ----
        parts: list[str] = []
        if results["sparql_results"]:
            parts.append(f"SPARQL 查询 {len(results['sparql_results'])} 条")

        results["summary"] = "；".join(parts) if parts else "未执行任何操作（未选择知识库）"
        return results
