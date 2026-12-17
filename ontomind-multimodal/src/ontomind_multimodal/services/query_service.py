"""知识查询服务 — Jena SPARQL + LLM 辅助生成 SPARQL

所有对 Jena TDB2 的访问均通过本服务封装的 JenaClient 完成，
LangGraph 执行节点只调用 QueryService，不直接访问 Jena。
"""
import asyncio
from typing import Any

from ..utils.logger import get_logger

logger = get_logger(__name__)

# Schema probe 缓存（TTL 600s），避免每次请求重复探测
_probe_schema_cache: dict[str, tuple[float, dict]] = {}
_PROBE_SCHEMA_TTL = 600.0


class QueryService:
    """知识查询服务。

    对外暴露所有查询能力的统一入口，内部通过 JenaClient 访问 Jena TDB2。
    Jena TDB2 → Schema 探测 → LLM 生成 SPARQL → Jena 执行 → 结果返回
    """

    def __init__(self, config):
        from ..config import Settings

        self.config: Settings = config
        self._jena = None

    @property
    def jena(self):
        """延迟初始化 JenaClient"""
        if self._jena is None:
            from .jena_client import JenaClient

            self._jena = JenaClient(self.config.server_api_url)
        return self._jena

    # ================================================================
    # SPARQL 查询 (通过 JenaClient)
    # ================================================================

    async def sparql_query(self, kb_ids: list[str], sparql: str | None = None) -> dict:
        """跨知识库 SPARQL 查询（底层通过 Jena Union Model）。"""
        if sparql is None:
            sparql = (
                "SELECT DISTINCT ?class (COUNT(?s) AS ?cnt) "
                "WHERE { ?s a ?class } GROUP BY ?class ORDER BY DESC(?cnt) LIMIT 20"
            )
        return await self.jena.multi_kb_sparql(kb_ids, sparql)

    async def probe_schema(self, kb_ids: list[str]) -> dict:
        """探测指定 KB 的本体 Schema（类、属性等）。"""
        return await self.jena.multi_kb_probe_schema(kb_ids)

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

        return result

    @staticmethod
    def _generate_fallback_sparql(classes: list, properties: list, entity_keywords: list[str] | None = None) -> str | None:
        """生成兜底 SPARQL 查询：浏览主要业务类的实例及关键属性。"""
        if not classes:
            return None

        business_classes = []
        for c in classes:
            iri = c.get("iri", "")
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

    @staticmethod
    def _strip_system_prefixes(sparql: str) -> str:
        """剥离 SPARQL 中的系统 namespace PREFIX 声明（SWRL/OWL/RDF/XMLSchema）。"""
        import re as _re
        _SYS_NS = {
            "http://www.w3.org/2003/11/swrl#",
            "http://www.w3.org/2002/07/owl#",
            "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
            "http://www.w3.org/2000/01/rdf-schema#",
            "http://www.w3.org/2001/XMLSchema#",
        }
        modified = sparql
        for ns in _SYS_NS:
            modified = _re.sub(
                rf'PREFIX\s+\w+:\s+<{_re.escape(ns)}>\s*\n?',
                '', modified, flags=_re.IGNORECASE
            )
        modified = _re.sub(r'\n{3,}', '\n\n', modified).strip()
        if modified != sparql:
            logger.info("[QueryService] 已剥离系统 namespace PREFIX 声明")
        return modified

    @staticmethod
    def _ensure_select_distinct(sparql: str) -> str:
        """确保 SPARQL SELECT 查询使用 DISTINCT，消除数据冗余导致的重复行。"""
        import re as _re
        pattern = _re.compile(r'\bSELECT\s+(?!(?:DISTINCT|REDUCED)\b)', _re.IGNORECASE)
        if pattern.search(sparql):
            sparql = pattern.sub('SELECT DISTINCT ', sparql, count=1)
            logger.info("[QueryService] SPARQL SELECT 已注入 DISTINCT")
        return sparql

    @staticmethod
    def _strip_forbidden_properties(sparql: str, schema_context: dict) -> str:
        """剥离 SPARQL 中使用无实例数据属性的三元组模式。"""
        import re as _re
        obj_without = schema_context.get("objectPropertiesWithoutData", [])
        data_without = schema_context.get("dataPropertiesWithoutData", [])
        forbidden_iris = set(obj_without) | set(data_without)
        logger.debug(
            f"[QueryService] 禁止属性检查: obj_without={len(obj_without)}, "
            f"data_without={len(data_without)}, total_forbidden={len(forbidden_iris)}"
        )
        if not forbidden_iris:
            return sparql
        modified = sparql
        removed = 0
        for iri in forbidden_iris:
            escaped = _re.escape(f"<{iri}>")
            if _re.search(escaped, modified):
                lines = modified.split('\n')
                kept = []
                for line in lines:
                    if _re.search(escaped, line) and not line.strip().upper().startswith(
                        ('PREFIX', 'SELECT', 'WHERE', 'LIMIT', 'FILTER')
                    ):
                        removed += 1
                        continue
                    kept.append(line)
                modified = '\n'.join(kept)
        if removed > 0:
            logger.info(f"[QueryService] 剥离 {removed} 行使用无实例数据属性的三元组")
        return modified

    def _post_process_sparql(self, sparql: str, schema_context: dict) -> str:
        """SPARQL 后处理管线：系统前缀剥离 → 禁止属性剥离 → label修正 → DISTINCT注入"""
        sparql = self._strip_system_prefixes(sparql)
        sparql = self._strip_forbidden_properties(sparql, schema_context)
        classes = schema_context.get("classes", []) or []
        obj_props = schema_context.get("objectProperties", []) or []
        sparql = self._fix_sparql_with_schema(sparql, classes, obj_props)
        sparql = self._ensure_select_distinct(sparql)
        return sparql

    # ================================================================
    # Graph 拓扑展开
    # ================================================================

    @staticmethod
    def _match_classes_from_question(
        question: str, classes: list, properties: list
    ) -> list[str]:
        """从用户问题中匹配初始类 IRI，利用全部可用语义元数据分层评分。"""
        import re as _re

        if not question or not classes:
            return []

        tokens = set()
        chinese = _re.findall(r'[一-鿿]+', question)
        for seg in chinese:
            for n in range(2, min(5, len(seg) + 1)):
                for i in range(len(seg) - n + 1):
                    t = seg[i:i + n]
                    if len(t) >= 2:
                        tokens.add(t.lower())
        eng = _re.findall(r'[a-zA-Z_][a-zA-Z0-9_]*', question)
        tokens.update(w.lower() for w in eng if len(w) >= 2)

        if not tokens:
            return []

        cls_labels: dict[str, str] = {}
        for c in classes:
            iri = c.get("iri", "")
            if iri:
                cls_labels[iri] = (c.get("label") or "").lower()

        def _find_class_by_domain(domain_str: str) -> list[str]:
            result = []
            dm = (domain_str or "").lstrip(":").lower()
            if not dm:
                return result
            for c_iri, label in cls_labels.items():
                local = (c_iri.rsplit("#", 1)[-1] if "#" in c_iri else c_iri.rsplit("/", 1)[-1]).lower()
                if local == dm or label == dm or dm in local or local in dm:
                    result.append(c_iri)
            return result

        cls_score: dict[str, float] = {}

        def _add_score(iri: str, s: float):
            cls_score[iri] = cls_score.get(iri, 0) + s

        for p in properties:
            p_label = (p.get("label") or "").strip().lower()
            p_desc = (p.get("description") or "").strip().lower()
            p_text = f"{p_label} {p_desc}".strip()
            if not p_text:
                continue
            for token in tokens:
                if token in p_text:
                    s = len(token) * 5
                    for c_iri in _find_class_by_domain(p.get("domain", "")):
                        _add_score(c_iri, s)
                    for c_iri in _find_class_by_domain(p.get("range", "")):
                        _add_score(c_iri, s)
                    if not p.get("range"):
                        for c_iri in _find_class_by_domain(p.get("domain", "")):
                            _add_score(c_iri, len(token) * 4)

        for c_iri, label in cls_labels.items():
            for token in tokens:
                if token in label:
                    _add_score(c_iri, len(token) * 3)

        for c_iri, label in cls_labels.items():
            local = (c_iri.rsplit("#", 1)[-1] if "#" in c_iri else c_iri.rsplit("/", 1)[-1]).lower()

            for token in tokens:
                if token in local:
                    _add_score(c_iri, len(token) * 2)

            camel_parts = _re.findall(
                r'[A-Z][a-z]*|[a-z]+',
                c_iri.rsplit("#", 1)[-1] if "#" in c_iri else c_iri.rsplit("/", 1)[-1]
            )
            for part in camel_parts:
                part_lower = part.lower()
                if len(part_lower) >= 2 and part_lower in tokens:
                    _add_score(c_iri, 1.5)
                    break

            if label:
                short_parts = []
                for sep in ("·", ".", "-"):
                    short_parts.extend(label.split(sep))
                for sp in short_parts:
                    sp = sp.strip()
                    if sp and len(sp) >= 2:
                        for token in tokens:
                            if token in sp and token not in label:
                                _add_score(c_iri, len(token) * 3)

        ranked = sorted(cls_score.items(), key=lambda x: -x[1])
        return [iri for iri, score in ranked if score > 0][:8]

    @staticmethod
    def _detect_identity_overlaps(classes: list) -> list[dict]:
        """检测共享标识属性（name/code/id/名称/编号）的类组。"""
        prefix_groups: dict[str, list[str]] = {}
        for c in classes:
            iri = c.get("iri", "")
            if not iri:
                continue
            local = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
            import re as _re
            prefix = _re.sub(r'(Daily|Monthly|日|月|Data|Info|Detail|Summary)$', '', local, flags=_re.IGNORECASE)
            if prefix and prefix != local and len(prefix) >= 3:
                if prefix not in prefix_groups:
                    prefix_groups[prefix] = []
                prefix_groups[prefix].append(iri)

        overlaps = []
        for prefix, cls_list in prefix_groups.items():
            if len(cls_list) >= 2:
                overlaps.append({
                    "propLocal": prefix,
                    "classes": cls_list,
                })
        return overlaps

    @staticmethod
    def _build_adjacency(properties: list) -> dict[str, list[tuple[str, str, str]]]:
        """从对象属性构建双向邻接表。"""
        adj: dict[str, list[tuple[str, str, str]]] = {}
        for p in properties:
            iri = p.get("iri", "")
            domain = p.get("domain", "")
            range_cls = p.get("range", "")
            if not iri or not domain or not range_cls:
                continue
            local = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
            adj.setdefault(domain, []).append((range_cls, iri, local))
            adj.setdefault(range_cls, []).append((domain, iri, local))
        return adj

    def _bfs_expand(
        self, seeds: set[str], adj: dict[str, list[tuple[str, str, str]]],
        max_depth: int = 5
    ) -> dict[str, tuple[int, str, str]]:
        """BFS 沿关系链展开。"""
        from collections import deque
        visited: dict[str, tuple[int, str, str]] = {}
        queue = deque()
        for seed in seeds:
            visited[seed] = (0, "", "初始匹配")
            queue.append(seed)

        while queue:
            current = queue.popleft()
            depth, _, _ = visited[current]
            if depth >= max_depth:
                continue
            for target, prop_iri, prop_local in adj.get(current, []):
                if target in visited:
                    continue
                visited[target] = (depth + 1, current, prop_local)
                queue.append(target)

        return visited

    def _build_graph_expansion_context(
        self, question: str, classes: list, properties: list
    ) -> str:
        """构建 Graph 展开上下文：关键词匹配 → 标识重叠 → BFS 双向遍历 → 上下文生成。"""
        matched = self._match_classes_from_question(question, classes, properties)
        if not matched:
            return ""

        overlaps = self._detect_identity_overlaps(classes)

        seeds = set(matched)
        for cls_iri in list(seeds):
            for overlap in overlaps:
                if cls_iri in overlap.get("classes", []):
                    for peer in overlap["classes"]:
                        seeds.add(peer)

        adj = self._build_adjacency(properties)
        bfs_result = self._bfs_expand(seeds, adj, max_depth=5)

        if len(bfs_result) <= 1:
            return ""

        local_of = {}
        for c in classes:
            iri = c.get("iri", "")
            if iri:
                local_of[iri] = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]

        lines = [
            "\n## ★ Graph 拓扑展开（引擎已自动扩展查询范围）",
            f"用户问题初始匹配 {len(matched)} 个类，经标识重叠 + BFS(最大{5}层)双向遍历后扩展为 {len(bfs_result)} 个查询目标：",
            "",
            "| # | 类名 | 深度 | 展开路径 |",
            "|---|------|------|---------|",
        ]
        i = 0
        for cls_iri, (depth, parent, prop) in sorted(bfs_result.items(), key=lambda x: x[1][0]):
            local = local_of.get(cls_iri, cls_iri.rsplit("#", 1)[-1] if "#" in cls_iri else cls_iri.rsplit("/", 1)[-1])
            if depth == 0:
                path = "用户问题匹配"
            else:
                parent_local = local_of.get(parent, parent.rsplit("#", 1)[-1] if "#" in parent else parent.rsplit("/", 1)[-1])
                path = f"← {parent_local}.{prop} (深度{depth})"
            i += 1
            lines.append(f"| {i} | `{local}` | {depth} | {path} |")

        for overlap in overlaps:
            expanded_in_group = [c for c in overlap["classes"] if c in bfs_result]
            if len(expanded_in_group) >= 2:
                names = [local_of.get(c, c.rsplit("#", 1)[-1]) for c in expanded_in_group]
                lines.append(f"\n  ⚠️ 类 {', '.join(names)} 共享标识属性 `{overlap['propLocal']}`，必须全部查询")

        lines.append(f"\n**你必须为上述 {len(bfs_result)} 个类生成 UNION 查询，每个类一条 SELECT，确保不漏查任何一个。**")
        return "\n".join(lines)

    # ================================================================
    # LLM 辅助：用户问题 → SPARQL
    # ================================================================

    async def generate_sparql(
        self, query: str, kb_ids: list[str], model_key: str, intent: str = "sparql_query",
        schema_context: dict | None = None, expansion_context: str = ""
    ) -> str | None:
        """使用 LLM 将自然语言问题翻译为 SPARQL 查询。"""
        if schema_context is not None:
            logger.debug("generate_sparql 使用预探测的 Schema，跳过重复请求")
        else:
            cache_key = ",".join(sorted(kb_ids))
            now = __import__("time").time()
            entry = _probe_schema_cache.get(cache_key)
            if entry and now - entry[0] < _PROBE_SCHEMA_TTL:
                schema_context = entry[1]
                logger.info(f"命中 Schema 缓存 (kb_ids={cache_key[:50]}...)")
            else:
                try:
                    schema_result = await self.jena.multi_kb_probe_schema(kb_ids)
                    schema_context = schema_result.get("data", schema_result)
                    _probe_schema_cache[cache_key] = (now, schema_context)
                except Exception as e:
                    logger.warning(f"Schema 探测失败: {e}")
                    schema_context = {}

        classes = schema_context.get("classes", []) or []
        obj_props = schema_context.get("objectProperties", []) or []

        if not classes and not obj_props:
            logger.info(f"Schema 探测无结果，跳过大模型 SPARQL 生成 (kb_ids={kb_ids})")
            return None

        prefixes = self._extract_prefixes_from_schema(classes, obj_props)
        prefix_decl = self._format_prefix_declarations(prefixes) if prefixes else ""

        data_samples = schema_context.get("dataPropertySamples", None)
        if not data_samples:
            data_samples = await self._sample_data_property_values(
                kb_ids, classes, obj_props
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

        prop_lines = []
        domain_to_props: dict[str, list[dict]] = {}
        for p in display_props:
            iri = p.get("iri", "")
            domain_iri = p.get("domain", "")
            if iri:
                local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
                line = f"  - `<{iri}>` (本地名: {local_name})"
                if domain_iri:
                    domain_local = domain_iri.rsplit("#", 1)[-1] if "#" in domain_iri else domain_iri.rsplit("/", 1)[-1]
                    line += f" — 只属于类: {domain_local}"
                    if domain_local not in domain_to_props:
                        domain_to_props[domain_local] = []
                    domain_to_props[domain_local].append(p)
                else:
                    if "__no_domain__" not in domain_to_props:
                        domain_to_props["__no_domain__"] = []
                    domain_to_props["__no_domain__"].append(p)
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

        tdb2_lines = []
        props_with_data = set(
            schema_context.get("objectPropertiesWithData", [])
            + schema_context.get("dataPropertiesWithData", [])
        )
        props_without_data = set(
            schema_context.get("objectPropertiesWithoutData", [])
            + schema_context.get("dataPropertiesWithoutData", [])
        )
        logger.info(
            f"[QueryService] TDB2 数据标注: with_data={len(props_with_data)} 属性, "
            f"without_data={len(props_without_data)} 属性"
        )
        if props_with_data or props_without_data:
            tdb2_lines.append("## ★ TDB2 知识图谱实际数据标注")
            tdb2_lines.append("")
            tdb2_lines.append("**只有标注 ✅ 的 IRI 在 WHERE 中可用！标注 ⚠️ 的绝对禁止用于 WHERE 强制匹配！**")
            tdb2_lines.append("")
            for domain_local, props in domain_to_props.items():
                if domain_local == "__no_domain__":
                    continue
                prop_descs = []
                for p in props:
                    iri = p.get("iri", "")
                    local = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1] if "/" in iri else iri
                    if iri in props_without_data:
                        prop_descs.append(f"{local}(⚠️无数据)")
                    elif iri in props_with_data:
                        prop_descs.append(f"{local}✅")
                    else:
                        prop_descs.append(f"{local}")
                tdb2_lines.append(f"  **{domain_local}** → {', '.join(prop_descs)}")
        tdb2_section = "\n".join(tdb2_lines)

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
{tdb2_section}
{expansion_context}

## 用户问题
{query}

## ⚠️ 关键规则（违反任何一条都会导致查询返回 0 结果）
1. **只能使用上面「属性」列表中列出的 IRI**，不能自己编造或猜测属性名
   - 例如上面列出了 `<http://...#hasUserName>`，你就只能写 `<http://...#hasUserName>`
   - **绝不能**写成 `:userName`、`<http://...#userName>` 或任何上面没出现的 IRI
2. **完整复制 IRI**：把上面列出的 `<http://...>` 原样复制到 SPARQL 中
3. **禁止前缀缩写**：不要用 `:xxx` 缩写，全部写 `<http://...>` 完整格式
4. **属性 domain 参考**：每个数据属性有明确的归属类（见「属性按领域类分组」），数据属性应挂在 domain 类变量上
   - 例如 `address` 的 domain 是 `Customer`，应写成 `?customer <...address> ?address`
   - **连接两个类的对象属性（如 ownsBill、belongsToCustomer）必须使用 UNION 同时尝试两个方向**：`{{ ?customer <...ownsBill> ?bill . }} UNION {{ ?bill <...belongsToCustomer> ?customer . }}`。TDB2 不同实例可能只有单一方向的连接，只用强制匹配一个方向会导致 0 结果
5. 从用户问题提取实体名用 FILTER(CONTAINS(LCASE(STR(?var)), "关键词"))
6. 如果有「数据属性实际存储值采样」，参考这些真实值来写 FILTER 条件
7. LIMIT 不超过 50
8. **只返回 SPARQL 查询文本**，不要包含解释或 markdown 代码块
"""

        last_error = None
        for attempt in range(3):
            try:
                from .llm_resolver import resolve_llm
                llm = await resolve_llm(model_key, self.config.server_api_url)
                response = await llm.ainvoke(prompt)
                sparql = response.content.strip()
                if sparql.startswith("```"):
                    lines = sparql.split("\n")
                    if lines[0].startswith("```"):
                        lines = lines[1:]
                    if lines and lines[-1].startswith("```"):
                        lines = lines[:-1]
                    sparql = "\n".join(lines).strip()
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
                    sparql = self._post_process_sparql(sparql, schema_context)
                    logger.info(f"LLM 生成 SPARQL ({len(sparql)} 字符): {sparql[:200]}...")
                    return sparql
                else:
                    logger.warning(f"LLM 生成的 SPARQL 格式异常 (attempt {attempt+1}): {sparql[:200]}")
                    last_error = ValueError(f"SPARQL 格式异常: {sparql[:100]}")
            except Exception as e:
                logger.warning(f"LLM SPARQL 生成失败 (attempt {attempt+1}): {e}")
                last_error = e
                if attempt < 2:
                    await asyncio.sleep(1.5)
        logger.error(f"LLM SPARQL 生成全部重试失败: {last_error}")
        return None

    # ================================================================
    # Graph KB: Schema 探测 + Cypher 生成
    # ================================================================

    async def probe_graph_schema(self, kb_ids: list[str]) -> dict:
        """探测图知识库的 Schema。返回合并后的标签、属性、关系、样本数据。"""
        all_labels = []
        all_relationships = []
        for kb_id in kb_ids:
            try:
                result = await self.jena.probe_graph_schema(kb_id)
                data = result.get("data", result) if isinstance(result, dict) else {}
                labels = data.get("labels", [])
                relationships = data.get("relationships", [])
                all_labels.extend(labels)
                all_relationships.extend(relationships)
                logger.info(f"[GraphSchema] kb={kb_id[:12]}... → {len(labels)} labels, {len(relationships)} rels")
            except Exception as e:
                logger.warning(f"图 Schema 探测失败 (kb={kb_id}): {e}")
        return {"labels": all_labels, "relationships": all_relationships}

    @staticmethod
    def _format_graph_schema_for_prompt(schema_context: dict) -> str:
        """将图 Schema 格式化为 LLM prompt 文本。"""
        labels = schema_context.get("labels", []) or []
        relationships = schema_context.get("relationships", []) or []

        if not labels and not relationships:
            return "（图数据库中无 Schema 信息）"

        lines = []

        if labels:
            lines.append("## 节点标签（Label）及属性")
            for lbl in labels:
                name = lbl.get("name", "?")
                props = lbl.get("properties", [])
                prop_names = [p.get("name", "?") for p in (props or [])]
                prop_str = ", ".join(prop_names) if prop_names else "无属性"
                lines.append(f"  - **`{name}`**: {prop_str}")

                samples = lbl.get("sampleData", [])
                if samples:
                    lines.append(f"    样本数据 ({len(samples)} 条):")
                    for s in samples[:3]:
                        lines.append(f"      {s}")

        if relationships:
            lines.append("\n## 关系类型（Relationship）")
            for rel in relationships:
                rel_type = rel.get("type", "?")
                start = rel.get("startLabels", [])
                end = rel.get("endLabels", [])
                start_str = ", ".join(start) if start else "?"
                end_str = ", ".join(end) if end else "?"
                lines.append(f"  - **`{rel_type}`**: ({start_str}) → ({end_str})")

        return "\n".join(lines)

    async def generate_cypher(
        self, query: str, kb_ids: list[str], model_key: str,
        graph_schema_context: dict | None = None
    ) -> str | None:
        """使用 LLM 将自然语言问题翻译为 Cypher 查询。"""
        if graph_schema_context is None:
            graph_schema_context = await self.probe_graph_schema(kb_ids)

        labels = graph_schema_context.get("labels", []) or []
        if not labels:
            logger.info(f"[Cypher] Schema 探测无结果，跳过大模型 Cypher 生成 (kb_ids={kb_ids})")
            return None

        schema_text = self._format_graph_schema_for_prompt(graph_schema_context)

        prompt = f"""你是 Neo4j Cypher 查询生成器。根据下面的图数据库 Schema，将用户问题翻译为 Cypher 查询。

{schema_text}

## 用户问题
{query}

## ⚠️ 关键规则
1. **只能使用上面列出的标签名和属性名**，不能编造
2. **标签名用反引号包裹**：`MATCH (n:\`Label Name\`)` ，因为标签可能含空格
3. **关系类型用反引号包裹**：`-[r:\`REL_TYPE\`]->`
4. **属性名直接使用**，无需反引号：`n.propertyName`
5. **使用 OPTIONAL MATCH 进行可选遍历**，避免 MATCH 强制匹配导致无结果
6. **字符串匹配**：用 `CONTAINS(n.name, "关键词")` 或 `n.name =~ "(?i).*关键词.*"`
7. **LIMIT 不超过 50**
8. **只返回 Cypher 查询文本**，不要包含解释或 markdown 代码块
9. 如果用户想"检查/查看有哪些数据"，生成浏览查询：`MATCH (n) RETURN DISTINCT labels(n) AS label, COUNT(n) AS count`
"""

        last_error = None
        for attempt in range(3):
            try:
                from .llm_resolver import resolve_llm
                llm = await resolve_llm(model_key, self.config.server_api_url)
                response = await llm.ainvoke(prompt)
                cypher = response.content.strip()

                # 剥离 markdown 代码块
                import re as _re_cypher
                code_fence = _re_cypher.search(
                    r'```(?:cypher|CYPHER|Cypher)?\s*\n(.*?)\n```', cypher, _re_cypher.DOTALL
                )
                if code_fence:
                    cypher = code_fence.group(1).strip()
                elif cypher.startswith("```"):
                    lines = cypher.split("\n")
                    lines = [l for l in lines if not l.startswith("```")]
                    cypher = "\n".join(lines).strip()

                cypher_upper = cypher.upper().strip()
                if cypher_upper.startswith(("MATCH", "CALL", "RETURN", "CREATE", "MERGE",
                                               "UNWIND", "WITH", "OPTIONAL")):
                    logger.info(f"Cypher 生成成功 ({len(cypher)} 字符): {cypher[:200]}...")
                    return cypher
                else:
                    logger.warning(f"Cypher 格式异常 (attempt {attempt+1}): {cypher[:200]}")
                    last_error = ValueError(f"Cypher 格式异常: {cypher[:100]}")
            except Exception as e:
                logger.warning(f"Cypher 生成失败 (attempt {attempt+1}): {e}")
                last_error = e
                if attempt < 2:
                    await asyncio.sleep(1.5)

        logger.error(f"Cypher 生成全部重试失败: {last_error}")
        return None

    # ================================================================
    # KB 数据获取
    # ================================================================

    async def get_kb_rdf_data(self, kb_id: str, format: str = "turtle") -> str:
        """获取单个 KB 的 RDF 原始数据。"""
        return await self.jena.get_kb_rdf_data(kb_id, format)

    async def list_instantiated_kbs(self) -> list[dict]:
        """获取所有已实例化的知识库列表。"""
        return await self.jena.list_instantiated_kbs()

    # ================================================================
    # SWRL 规则提取（纯 Python 正则解析）
    # ================================================================

    def extract_swrl_rules_from_jena(self, turtle_data: str) -> list[str]:
        """从 Jena Turtle RDF 数据中提取 SWRL 规则。"""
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
