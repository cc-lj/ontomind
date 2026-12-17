"""
Schema 对象属性拓扑图 — 用于自动展开 KBQA 查询范围，避免遗漏关联类。
核心思想：用确定性的图遍历替代 LLM 主观判断。
# BUILD_MARKER: 2026-06-05 17:40
- 标识属性重叠的类（如 StationMonthly/StationDaily 共享 station_name）→ 互补查询
- 对象属性 1-hop 可达的类 → 关联查询
- 所有展开结果标记为 complementary_query，引擎不 skip
"""

from dataclasses import dataclass, field
from typing import Optional


@dataclass
class ExpandedQueryTarget:
    """展开后的查询目标"""
    class_iri: str
    local_name: str
    identity_props: list[str]       # 标识属性 IRI 列表（用于过滤目标实体）
    data_props: list[str]           # 数据属性 IRI 列表（用于 OPTIONAL 绑定）
    expand_reason: str              # 展开原因（直接匹配/标识重叠/1-hop可达）
    purpose: str = "complementary_query"


class SchemaGraphExplorer:
    """基于对象属性拓扑图展开查询范围"""

    def __init__(self, graph_data: dict):
        """
        Args:
            graph_data: GET /{id}/object-property-graph 返回的数据
                {
                  "nodes": [{iri, localName, identityProps, dataProps}, ...],
                  "edges": [{propIri, domainClass, rangeClass, tripleCount}, ...],
                  "identityOverlaps": [{propIri, propLocal, classes: [...]}, ...]
                }
        """
        self.nodes: dict[str, dict] = {}
        self.adjacency: dict[str, list[tuple[str, str, str]]] = {}  # cls → [(target_cls, prop_iri, prop_local)]
        self.identity_overlaps: list[dict] = graph_data.get("identityOverlaps", [])

        # 构建节点索引
        for n in graph_data.get("nodes", []):
            iri = n.get("iri", "")
            if iri:
                self.nodes[iri] = n

        # 构建 IRI → localName 索引，用于跨格式匹配
        _iri_to_local = {}
        for iri in self.nodes:
            l = iri.lstrip(":")
            if "#" in l:
                l = l.rsplit("#", 1)[-1]
            elif "/" in l:
                l = l.rsplit("/", 1)[-1]
            _iri_to_local[iri] = l.lower()

        # 构建邻接表：class → [(target_class, prop_iri, prop_local)]
        for e in graph_data.get("edges", []):
            domain = e.get("domainClass", "")
            range_cls = e.get("rangeClass", "")
            prop_iri = e.get("propIri", "")
            if not domain or not range_cls or not prop_iri:
                continue
            # 归一化 domain/range 匹配 node key
            domain_key = domain
            if domain not in self.nodes:
                d_local = domain.lstrip(":").rsplit("#", 1)[-1] if "#" in domain else domain.lstrip(":").rsplit("/", 1)[-1] if "/" in domain else domain.lstrip(":")
                d_local = d_local.lower()
                for n_iri, n_local in _iri_to_local.items():
                    if n_local == d_local:
                        domain_key = n_iri
                        break
            if domain_key not in self.nodes:
                continue
            prop_local = prop_iri.rsplit("#", 1)[-1] if "#" in prop_iri else prop_iri.rsplit("/", 1)[-1]
            if domain_key not in self.adjacency:
                self.adjacency[domain_key] = []
            self.adjacency[domain_key].append((range_cls, prop_iri, prop_local))

    def expand_classes_for_entity(
        self,
        matched_classes: list[str],
        max_hops: int = 1,
    ) -> list[ExpandedQueryTarget]:
        """
        从匹配到的初始类出发，沿对象属性图和标识属性重叠展开。

        展开策略：
        1. 直接匹配类 → 加入 targets
        2. 标识属性重叠类 → 加入 targets（同一实体的不同粒度/维度视图）
        3. 1-hop 对象属性可达类 → 加入 targets（关联实体）

        Args:
            matched_classes: 从用户问题中匹配到的初始类 IRI 列表
            max_hops: 最大对象属性展开跳数，默认 1

        Returns:
            按展开顺序排列的查询目标列表，全部标记为 complementary_query
        """
        targets: list[ExpandedQueryTarget] = []
        visited: set[str] = set()

        def _add_target(cls_iri: str, reason: str):
            if cls_iri in visited:
                return
            node = self.nodes.get(cls_iri)
            # 兜底：按 localName 匹配
            if not node:
                cls_lower = cls_iri.rsplit("#", 1)[-1].rsplit("/", 1)[-1].lower().lstrip(":")
                for n_iri, n in self.nodes.items():
                    if n.get("localName", "").lower() == cls_lower:
                        node = n
                        cls_iri = n_iri
                        break
            if not node:
                return
            visited.add(cls_iri)
            targets.append(ExpandedQueryTarget(
                class_iri=cls_iri,
                local_name=node.get("localName", ""),
                identity_props=list(node.get("identityProps", [])),
                data_props=list(node.get("dataProps", [])),
                expand_reason=reason,
            ))

        if not matched_classes:
            return targets

        # ★ 诊断：检查匹配到的 IRI 是否在 nodes 中
        missing = [c for c in matched_classes if c not in self.nodes]
        if missing:
            import logging
            _log = logging.getLogger("src.ontomind_agent.services.schema_graph")
            _log.warning(
                f"[GraphExpand] {len(missing)}/{len(matched_classes)} 个匹配IRI不在nodes中: "
                f"{missing[:3]}..."
            )
            # 尝试 fuzzy match：通过 localName 查找
            for cls_iri in missing:
                for node_iri, node in self.nodes.items():
                    if node.get("localName", "").lower() == cls_iri.lower():
                        _log.info(f"[GraphExpand] fuzzy fix: {cls_iri} → {node_iri}")
                        matched_classes.append(node_iri)
                        break

        # Level 1: 直接匹配的类
        for cls_iri in matched_classes:
            if cls_iri in self.nodes:
                _add_target(cls_iri, "直接匹配")

        # Level 2: 标识属性重叠 — 同名实体的不同粒度/维度视图
        # 直接扫描所有 identityOverlaps，不依赖 node.identityProps（TDB2 类该字段为空）
        for t in list(targets):
            for overlap in self.identity_overlaps:
                if t.class_iri in overlap.get("classes", []):
                    for peer_cls in overlap.get("classes", []):
                        if peer_cls not in visited:
                            _add_target(
                                peer_cls,
                                f"标识属性重叠: 与 {t.local_name} 共享 {overlap.get('propLocal', '?')}"
                            )

        # Level 3: 对象属性 1-hop 遍历
        if max_hops >= 1:
            for t in list(targets):
                for target_cls, prop_iri, prop_local in self.adjacency.get(t.class_iri, []):
                    if target_cls not in visited:
                        _add_target(
                            target_cls,
                            f"1-hop 可达: {t.local_name} →({prop_local})→ ..."
                        )

        return targets

    def get_expanded_context_for_llm(self, targets: list[ExpandedQueryTarget]) -> str:
        """为 LLM 生成展开后的类上下文文本，用于 SPARQL 生成 prompt"""
        if not targets:
            return "（未展开到任何类）"

        lines = ["## 引擎已确定的查询范围（你必须为每个类生成查询步骤）\n"]
        lines.append("以下类已通过 Schema 拓扑分析自动展开，**全部标记为 complementary_query，引擎会逐一执行**：\n")
        lines.append("| # | 类名 | 展开原因 | 标识属性 | 可用数据属性 |")
        lines.append("|---|------|---------|---------|------------|")
        for i, t in enumerate(targets, 1):
            id_names = ", ".join(
                p.rsplit("#", 1)[-1] if "#" in p else p.rsplit("/", 1)[-1]
                for p in t.identity_props
            ) or "（无）"
            data_names = ", ".join(
                p.rsplit("#", 1)[-1] if "#" in p else p.rsplit("/", 1)[-1]
                for p in t.data_props[:10]
            ) or "（无）"
            if len(t.data_props) > 10:
                data_names += f" ...（共{len(t.data_props)}个）"
            lines.append(f"| {i} | `{t.local_name}` | {t.expand_reason} | {id_names} | {data_names} |")

        return "\n".join(lines)

    @staticmethod
    @staticmethod
    def match_classes_from_question(
        question: str,
        nodes: dict[str, dict],
        class_labels: dict[str, str] | None = None,
        datatype_props: list[dict] | None = None,
        object_props: list[dict] | None = None,
    ) -> list[str]:
        """
        从用户问题中匹配初始类 IRI。利用全部可用语义元数据。

        Args:
            question: 用户自然语言问题
            nodes: graph 节点字典 {iri: {localName, identityProps, dataProps, ...}}
            class_labels: IRI → 中文标签映射
            datatype_props: [{iri, label, domain, description}, ...]
            object_props: [{iri, label, domain, range, description}, ...]

        匹配策略（按权重排序）：
        1. 对象属性 label → domain/range 类（如"所属馈线"→StationMonthly+Feeder）
        2. 数据属性 label → domain 类（如"台区名称"→StationMonthly）
        3. 数据属性 description → domain 类
        4. 类 label 直接匹配
        5. localName 驼峰分词匹配
        6. dataProps 英文名匹配
        """
        import re

        if not question or not nodes:
            return []

        matched: list[tuple[str, float]] = []
        labels = class_labels or {}

        # 分词
        chinese_chars = re.findall(r'[一-鿿]+', question)
        eng_words = re.findall(r'[a-zA-Z_][a-zA-Z0-9_]*', question)
        all_tokens = set()
        for segment in chinese_chars:
            for n in range(2, min(5, len(segment) + 1)):
                for i in range(len(segment) - n + 1):
                    token = segment[i:i + n]
                    if len(token) >= 2:
                        all_tokens.add(token.lower())
        all_tokens.update(w.lower() for w in eng_words if len(w) >= 2)

        # 辅助函数：根据 domain 字符串找到 graph 中的类 IRI
        def _find_class_by_domain(domain_str: str) -> list[str]:
            result = []
            dm = domain_str.lstrip(":").lower()
            if not dm:
                return result
            for c_iri, nd in nodes.items():
                nl = (nd.get("localName") or "").lower()
                if (nl == dm or c_iri.lower().endswith(dm)
                        or dm.endswith(nl) or nl in dm or dm in nl):
                    result.append(c_iri)
            return result

        # 每个类的累积得分
        cls_score: dict[str, float] = {}

        def _add_score(cls_iri: str, s: float):
            cls_score[cls_iri] = cls_score.get(cls_iri, 0) + s

        # ---- Layer 1: 对象属性 label/description → domain + range (权重 5) ----
        if object_props:
            for op in object_props:
                op_label = (op.get("label") or "").strip()
                op_desc = (op.get("description") or "").strip()
                op_text = f"{op_label} {op_desc}".lower()
                if not op_text.strip():
                    continue
                for token in all_tokens:
                    if token in op_text:
                        s = len(token) * 5
                        for c_iri in _find_class_by_domain(op.get("domain", "")):
                            _add_score(c_iri, s)
                        for c_iri in _find_class_by_domain(op.get("range", "")):
                            _add_score(c_iri, s)

        # ---- Layer 2: 数据属性 label + description → domain (权重 4) ----
        if datatype_props:
            for dp in datatype_props:
                dp_label = (dp.get("label") or "").strip()
                dp_desc = (dp.get("description") or "").strip()
                dp_text = f"{dp_label} {dp_desc}".lower()
                if not dp_text.strip():
                    continue
                for token in all_tokens:
                    if token in dp_text:
                        s = len(token) * 4
                        for c_iri in _find_class_by_domain(dp.get("domain", "")):
                            _add_score(c_iri, s)

        # ---- Layer 3: 类 label 直接匹配 (权重 3) ----
        for cls_iri, node in nodes.items():
            label_cn = (labels.get(cls_iri) or "").lower()
            for token in all_tokens:
                if label_cn and token in label_cn:
                    _add_score(cls_iri, len(token) * 3)

        # ---- Layer 4-6: 每个节点独立评分 ----
        for cls_iri, node in nodes.items():
            local = (node.get("localName") or "").lower()

            # Layer 4: 驼峰分词
            if local:
                for token in all_tokens:
                    if token in local:
                        _add_score(cls_iri, len(token) * 2)
                camel_parts = re.findall(r'[A-Z][a-z]*|[a-z]+', node.get("localName", ""))
                for part in camel_parts:
                    part_lower = part.lower()
                    if len(part_lower) >= 2:
                        for token in all_tokens:
                            if part_lower == token:
                                _add_score(cls_iri, len(token) * 1.5)
                                break

            # Layer 5: 类 _label 包含 token（从 DB schema 注入的中文标签）
            node_label = (node.get("_label") or "").lower()
            if node_label and node_label != local:
                for token in all_tokens:
                    if token in node_label:
                        _add_score(cls_iri, len(token) * 3)

            # Layer 6: dataProps 英文名
            for dp in node.get("dataProps", []):
                dp_local = (dp.rsplit("#", 1)[-1] if "#" in dp else dp.rsplit("/", 1)[-1]).lower()
                for token in all_tokens:
                    if token in dp_local:
                        _add_score(cls_iri, len(token))
                        break

        # 按分数降序排列，取 top 8
        for cls_iri, score in cls_score.items():
            if score > 0:
                matched.append((cls_iri, score))
        matched.sort(key=lambda x: -x[1])
        top = [iri for iri, _ in matched[:8]]
        return top
