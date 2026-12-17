"""
自然语言查询路由 - 基于 Agent 架构的本体知识问答
Agent 流程：意图识别 -> 任务规划 -> SPARQL 执行 -> 回答生成
新增 knowledge_update 意图：提取结构化事实 -> TBox 校验 -> 写入 TDB2
支持流式输出（SSE）
# BUILD_MARKER: 2026-06-05 19:25
"""
import asyncio
import json
import re
import time
import uuid
from typing import Optional

import openai

from src.ontomind_agent.llm.compat import litellm
from fastapi import APIRouter, Depends, HTTPException
from fastapi.responses import StreamingResponse

from src.ontomind_agent.config import get_settings
from src.ontomind_agent.llm.gateway import stream_with_heartbeat
from src.ontomind_agent.llm.prompts import (
    KBQA_ANSWER_GENERATION_PROMPT,
    KBQA_ANSWER_GENERATION_PROMPT_V2,
    KBQA_INTENT_PLAN_PROMPT,
    KBQA_INTENT_RECOGNITION_PROMPT,
    KBQA_KNOWLEDGE_UPDATE_PROMPT,
    KBQA_SPARQL_GENERATION_PROMPT,
    KBQA_SPARQL_PLANNING_PROMPT,
    ONTOLOGY_KBQA_SYSTEM_PROMPT,
    ONTOLOGY_KBQA_SYSTEM_PROMPT_V2,
)
from src.ontomind_agent.models.schemas import NLQueryRequest, NLQueryResponse
from src.ontomind_agent.models.trace import TraceEvent, TraceEventType, create_trace_event
from src.ontomind_agent.services.schema_graph import SchemaGraphExplorer
from src.ontomind_agent.services.server_client import ServerApiClient
from src.ontomind_agent.security import require_auth
from src.ontomind_agent.utils.logger import logger

router = APIRouter()

# Schema 缓存（TTL 60 秒），连续对话无需重复加载 Schema
_schema_cache: dict[str, tuple[float, dict]] = {}
_SCHEMA_CACHE_TTL = 600.0

# 图谱扩展配置缓存（TTL 60 秒），读取失败回退硬编码默认 5
_graph_expand_config_cache: dict[str, tuple[float, dict]] = {}
_GRAPH_EXPAND_CONFIG_CACHE_TTL = 60.0
_GRAPH_MAX_HOPS_DEFAULT = 5
_GRAPH_MAX_HOPS_MAX = 10
_GRAPH_CLASS_EXPAND_DEPTH_DEFAULT = 5
_GRAPH_CLASS_EXPAND_DEPTH_MAX = 10

# 平台默认本体命名空间（类/属性 TDB2 数据的标准命名空间）。该命名空间的前缀固定用 ont，
# 与后端 ReasoningService.STANDARD_SPARQL_PREFIXES 的 ont 兜底对齐，避免 LLM 用动态前缀名导致服务端无法兜底。
_PLATFORM_ONTOLOGY_NS = "http://ontomind.org/ontology"


async def _resolve_graph_expand_config(client: ServerApiClient) -> dict:
    """一次读取本体智能体图谱扩展的两项参数：多跳最大跳数 + 类展开深度（均默认 5、钳制 1~10）。

    走 /system-configs/agent/chat/memory 的 graphMaxHops / graphClassExpandDepth 字段，
    结果缓存 60s，读取失败回退硬编码默认值，不阻断查询。
    """
    now = time.time()
    cached = _graph_expand_config_cache.get("cfg")
    if cached is not None and (now - cached[0]) < _GRAPH_EXPAND_CONFIG_CACHE_TTL:
        return cached[1]
    cfg = {
        "max_hops": _GRAPH_MAX_HOPS_DEFAULT,
        "class_expand_depth": _GRAPH_CLASS_EXPAND_DEPTH_DEFAULT,
    }
    try:
        raw = await client.get_agent_chat_memory_config() or {}
        for local, remote in (("max_hops", "graphMaxHops"),
                              ("class_expand_depth", "graphClassExpandDepth")):
            v = raw.get(remote)
            if v is not None:
                cfg[local] = int(v)
    except Exception as e:
        logger.warning(f"[Agent] 读取图谱扩展配置失败，回退默认值: {e}")
    cfg["max_hops"] = max(1, min(_GRAPH_MAX_HOPS_MAX, cfg["max_hops"]))
    cfg["class_expand_depth"] = max(1, min(_GRAPH_CLASS_EXPAND_DEPTH_MAX, cfg["class_expand_depth"]))
    _graph_expand_config_cache["cfg"] = (now, cfg)
    return cfg


async def _resolve_graph_max_hops(client: ServerApiClient) -> int:
    """读取图谱多跳扩展最大跳数（agent.chat.graph-max-hops）。"""
    return (await _resolve_graph_expand_config(client))["max_hops"]


async def _resolve_graph_class_expand_depth(client: ServerApiClient) -> int:
    """读取图谱类展开深度（agent.chat.graph-class-expand-depth）。"""
    return (await _resolve_graph_expand_config(client))["class_expand_depth"]


def _use_v2_prompt() -> bool:
    """检查是否使用 V2 版三层递进提示词（通过环境变量 KBQA_PROMPT_VERSION=v2 控制）"""
    return get_settings().kbqa_prompt_version == "v2"


def _resolve_answer_prompts():
    """根据配置返回 (system_prompt, answer_generation_prompt) 元组"""
    if _use_v2_prompt():
        return ONTOLOGY_KBQA_SYSTEM_PROMPT_V2, KBQA_ANSWER_GENERATION_PROMPT_V2
    return ONTOLOGY_KBQA_SYSTEM_PROMPT, KBQA_ANSWER_GENERATION_PROMPT


def _get_cached_schema(cache_key: str) -> dict | None:
    entry = _schema_cache.get(cache_key)
    if entry and time.time() - entry[0] < _SCHEMA_CACHE_TTL:
        return entry[1]
    return None


def _set_cached_schema(cache_key: str, schema: dict):
    _schema_cache[cache_key] = (time.time(), schema)
    # 清理过期条目防止内存泄漏
    now = time.time()
    expired = [k for k, v in _schema_cache.items() if now - v[0] > _SCHEMA_CACHE_TTL * 5]
    for k in expired:
        del _schema_cache[k]


# Schema Graph 缓存（与 Schema 共享 TTL）
_schema_graph_cache: dict[str, tuple[float, dict]] = {}


def _get_cached_graph(cache_key: str) -> dict | None:
    entry = _schema_graph_cache.get(cache_key)
    if entry and time.time() - entry[0] < _SCHEMA_CACHE_TTL:
        return entry[1]
    return None


def _set_cached_graph(cache_key: str, graph: dict):
    _schema_graph_cache[cache_key] = (time.time(), graph)


async def _enrich_graph_with_tdb2_domains(
    client: ServerApiClient, instance_id: str, graph_data: dict, schema: dict = None
) -> dict:
    """绕过 Java probeSchema 的 putIfAbsent 缺陷，直接查 TDB2 获取完整 domain 映射。

    Java 端 predicateDomains.putIfAbsent() 对同一属性只保留第一条 rdfs:domain，
    导致 station_name → StationDaily 的第二条声明被丢弃。
    此函数直接向 TDB2 查询完整映射，用于补全 identityOverlaps。
    """
    if graph_data.get("identityOverlaps"):
        return graph_data  # 已有重叠，无需补充

    nodes = graph_data.get("nodes", [])
    if not nodes:
        return graph_data

    # 收集所有可能为标识属性的谓词 IRI
    id_pred_iris = set()
    for n in nodes:
        for p in n.get("identityProps", []):
            id_pred_iris.add(p)
        for p in n.get("dataProps", []):
            p_local = p.rsplit("#", 1)[-1] if "#" in p else p.rsplit("/", 1)[-1]
            if any(kw in p_local.lower() for kw in ("name", "code", "id", "名称", "编号", "代码")):
                id_pred_iris.add(p)

    # ★ 如果 schema 端没有检测到标识属性，使用更激进的策略：
    # 直接查询 TDB2 中所有业务谓词的 domain 类分布，找出被多个类共享的谓词
    if not id_pred_iris:
        # 从 graph nodes 收集所有 TDB2 业务谓词 IRI（从 dataProps 或 tdb2 列表推断）
        all_biz_preds = set()
        for n in nodes:
            for p in n.get("dataProps", []):
                all_biz_preds.add(p)
        # 如果 dataProps 也为空（schema domain 匹配失败），从 schema 的 tdb2 数据获取
        if not all_biz_preds:
            # 从 tdb2_preds 获取所有业务谓词（过滤掉标准命名空间）
            tdb2_preds_raw = set(schema.get("tdb2_actual_predicates", []))
            all_biz_preds = {
                p for p in tdb2_preds_raw
                if not any(p.startswith(ns) for ns in (
                    "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
                    "http://www.w3.org/2000/01/rdf-schema#",
                    "http://www.w3.org/2002/07/owl#",
                ))
            }
            logger.info(f"[GraphEnrich] dataProps 全空，改用 tdb2_actual_predicates: {len(all_biz_preds)} 个业务谓词")
        id_pred_iris = all_biz_preds

    if not id_pred_iris:
        logger.info("[GraphEnrich] 未发现任何业务谓词，跳过 TDB2 domain 查询")
        return graph_data

    # 解析命名空间，用于展开短格式 IRI（:LocalName → http://.../ontology#LocalName）
    _default_ns = ""
    for n in nodes:
        for p in n.get("dataProps", []) + n.get("identityProps", []):
            if p and not p.startswith(":") and ("#" in p or "/" in p):
                if "#" in p:
                    _default_ns = p.rsplit("#", 1)[0] + "#"
                else:
                    _default_ns = p.rsplit("/", 1)[0] + "/"
                break
        if _default_ns:
            break
    if not _default_ns and schema:
        for cls in schema.get("classes", []):
            iri = cls.get("iri", "")
            if iri and ("#" in iri or "/" in iri):
                if "#" in iri:
                    _default_ns = iri.rsplit("#", 1)[0] + "#"
                else:
                    _default_ns = iri.rsplit("/", 1)[0] + "/"
                break

    def _expand_short_iri(iri: str) -> str:
        """将 :LocalName 短格式展开为完整 IRI"""
        if iri.startswith(":") and _default_ns:
            return _default_ns + iri[1:]
        return iri

    # 并发查询每个谓词的实际 domain 类分布（限 30 个避免查询过多）
    import asyncio

    async def query_one_pred(pred_iri: str) -> tuple[str, set]:
        full_iri = _expand_short_iri(pred_iri)
        sparql = (
            f"SELECT DISTINCT ?class WHERE {{\n"
            f"  ?s a ?class .\n"
            f"  ?s <{full_iri}> ?val .\n"
            f"  FILTER(isLiteral(?val))\n"
            f"}} LIMIT 30"
        )
        try:
            result = await client.execute_sparql(sparql, instance_id=instance_id)
            data = result.get("data", result) if isinstance(result, dict) else result
            if isinstance(data, dict) and "data" in data:
                data = data["data"]
            bindings = data.get("bindings", data.get("results", [])) if isinstance(data, dict) else []
            classes = set()
            for b in bindings:
                cls = b.get("class", "")
                if isinstance(cls, dict):
                    cls = cls.get("value", "")
                if cls and "owl" not in cls.lower() and "rdfs" not in cls.lower():
                    classes.add(cls)
            return pred_iri, classes
        except Exception as e:
            logger.debug(f"[GraphEnrich] 查询 {pred_iri} domain 失败: {e}")
            return pred_iri, set()

    tasks = [query_one_pred(p) for p in list(id_pred_iris)[:30]]
    results = await asyncio.gather(*tasks, return_exceptions=True)

    # 检测标识属性重叠
    new_overlaps = []
    for item in results:
        if isinstance(item, Exception):
            continue
        pred_iri, classes = item
        if len(classes) >= 2:
            prop_local = pred_iri.rsplit("#", 1)[-1] if "#" in pred_iri else pred_iri.rsplit("/", 1)[-1]
            new_overlaps.append({
                "propIri": pred_iri,
                "propLocal": prop_local,
                "classes": sorted(classes),
            })

    if new_overlaps:
        graph_data["identityOverlaps"] = new_overlaps
        logger.info(
            f"[GraphEnrich] TDB2直查发现 {len(new_overlaps)} 组标识重叠: "
            f"{[(o['propLocal'], [c.rsplit('#',1)[-1] for c in o['classes']]) for o in new_overlaps]}"
        )
    else:
        logger.info(f"[GraphEnrich] TDB2直查也未发现标识重叠 (查询了 {len(id_pred_iris)} 个属性)")
        # 即便没有重叠，也记录节点信息便于调试
        id_nodes = [(n['localName'], [p.rsplit('#',1)[-1] for p in (n.get('identityProps') or [])]) for n in nodes if n.get('identityProps')]
        if id_nodes:
            logger.info(f"[GraphEnrich] 含identityProps的节点: {id_nodes[:5]}")

    return graph_data


def _build_graph_from_schema(schema: dict) -> dict:
    """从现有 schema + probe 数据构建对象属性拓扑图，不依赖额外的 Java 端点。

    利用 get_ontology_schema() 的 classes/objectProperties/datatypeProperties
    和 probe_schema() 的 tdb2_actual_classes/tdb2_actual_predicates 等数据，
    构建 {nodes, edges, identityOverlaps} 结构供 SchemaGraphExplorer 使用。
    """
    classes = schema.get("classes", [])
    obj_props = schema.get("objectProperties", [])
    data_props = schema.get("datatypeProperties", [])
    tdb2_classes = set(schema.get("tdb2_actual_classes", []))
    tdb2_preds = set(schema.get("tdb2_actual_predicates", []))
    obj_props_with_data = set(schema.get("tdb2_obj_props_with_data", []))
    predicate_domains = schema.get("tdb2_predicate_domains", {}) or {}

    # --- 构建 nodes ---
    nodes = []
    id_prop_candidates = {}  # prop_iri → set of class_iri
    for c in classes:
        iri = c.get("iri", "")
        label = c.get("label", "")
        if not iri:
            continue
        local = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
        local = local.lstrip(":")

        # 该类的数据属性 IRI
        cls_data_props = []
        cls_id_props = []
        for dp in data_props:
            dp_iri = dp.get("iri", "")
            dp_domain = dp.get("domain", "")
            if not dp_iri:
                continue
            # domain 匹配（可能是短格式 :Name 或完整 IRI）
            dp_domain_local = dp_domain.lstrip(":")
            if dp_domain == iri or dp_domain_local == iri or dp_domain_local == local:
                cls_data_props.append(dp_iri)
                # 判断是否为标识属性
                dp_local = dp_iri.rsplit("#", 1)[-1] if "#" in dp_iri else dp_iri.rsplit("/", 1)[-1]
                dp_lower = dp_local.lower()
                if any(kw in dp_lower for kw in ("name", "code", "id", "名称", "编号", "代码", "label", "title")):
                    cls_id_props.append(dp_iri)
                    id_prop_candidates.setdefault(dp_iri, set()).add(iri)

        # 也从 tdb2_preds 中补充该类的数据属性（domain 从 predicate_domains 获取）
        for pred in tdb2_preds:
            pred_domain = predicate_domains.get(pred, "")
            if not pred_domain:
                continue
            # 匹配多种格式：完整IRI、短格式、owl:unionOf
            matched = False
            pred_domain_local = pred_domain.rsplit("#", 1)[-1] if "#" in pred_domain else pred_domain.rsplit("/", 1)[-1]
            pred_domain_local = pred_domain_local.lstrip(":")
            if pred_domain == iri or pred_domain_local == iri or pred_domain_local == local:
                matched = True
            else:
                # 处理 owl:unionOf 格式：domain 可能是 ":StationMonthly :StationDaily"
                union_parts = [p.strip().lstrip(":") for p in pred_domain.replace("owl:unionOf", "").replace("[", "").replace("]", "").replace("(", "").replace(")", "").split() if p.strip()]
                if local in union_parts or iri in union_parts:
                    matched = True
            if matched and pred not in cls_data_props:
                cls_data_props.append(pred)
                pred_local = pred.rsplit("#", 1)[-1] if "#" in pred else pred.rsplit("/", 1)[-1]
                pred_lower = pred_local.lower()
                if any(kw in pred_lower for kw in ("name", "code", "id", "名称", "编号", "代码", "label", "title")):
                    cls_id_props.append(pred)
                    id_prop_candidates.setdefault(pred, set()).add(iri)

    # --- 补充 TDB2 中有实例但 DB schema 中未包含的类 ---
    covered_locals = {n["localName"].lower() for n in nodes}
    covered_iris = {n["iri"] for n in nodes}
    for tdb2_cls in tdb2_classes:
        tdb2_local = tdb2_cls.rsplit("#", 1)[-1] if "#" in tdb2_cls else tdb2_cls.rsplit("/", 1)[-1]
        if tdb2_local.lower() in covered_locals or tdb2_cls in covered_iris:
            continue  # 已在 DB schema 中覆盖
        # TDB2 中有实例但 DB schema 中没有 → 从 predicate_domains 推断属性
        tdb2_cls_data = []
        tdb2_cls_id = []
        for pred in tdb2_preds:
            pred_domain = predicate_domains.get(pred, "")
            if not pred_domain:
                continue
            pd_local = pred_domain.rsplit("#", 1)[-1] if "#" in pred_domain else pred_domain.rsplit("/", 1)[-1]
            pd_local = pd_local.lstrip(":")
            if pred_domain == tdb2_cls or pd_local == tdb2_local or pd_local == tdb2_local:
                tdb2_cls_data.append(pred)
                pred_local = pred.rsplit("#", 1)[-1] if "#" in pred else pred.rsplit("/", 1)[-1]
                if any(kw in pred_local.lower() for kw in ("name", "code", "id", "名称", "编号", "代码", "label", "title")):
                    tdb2_cls_id.append(pred)
                    id_prop_candidates.setdefault(pred, set()).add(tdb2_cls)
        nodes.append({
            "iri": tdb2_cls,
            "localName": tdb2_local,
            "_label": tdb2_local,  # 无中文标签，用 localName 代替
            "identityProps": tdb2_cls_id,
            "dataProps": tdb2_cls_data,
        })
        logger.info(f"[GraphBuild] 从 TDB2 补充类节点: {tdb2_local} (dataProps={len(tdb2_cls_data)}, idProps={len(tdb2_cls_id)})")

        nodes.append({
            "iri": iri,
            "localName": local,
            "_label": label,
            "identityProps": cls_id_props,
            "dataProps": cls_data_props,
        })

    # --- 构建 edges（仅包含有实例数据的对象属性） ---
    # 对象属性有效 IRI 集合（兼容 :ShortForm、完整 IRI、纯 localName）
    _obj_with_data_local = set()
    for p in obj_props_with_data:
        p_clean = p.lstrip(":")
        if "#" in p_clean:
            _obj_with_data_local.add(p_clean.rsplit("#", 1)[-1].lower())
        elif "/" in p_clean:
            _obj_with_data_local.add(p_clean.rsplit("/", 1)[-1].lower())
        else:
            _obj_with_data_local.add(p_clean.lower())
    logger.info(f"[GraphBuild] obj_props_with_data 归一化: raw={list(obj_props_with_data)[:5]} → local={list(_obj_with_data_local)[:5]}")

    edges = []
    for op in obj_props:
        op_iri = op.get("iri", "")
        if not op_iri:
            continue
        # 按 localName 匹配，兼容 :ShortForm 和完整 IRI
        op_local = op_iri.lstrip(":")
        if "#" in op_local:
            op_local = op_local.rsplit("#", 1)[-1]
        elif "/" in op_local:
            op_local = op_local.rsplit("/", 1)[-1]
        if op_local.lower() not in _obj_with_data_local:
            if len(edges) == 0 and len(obj_props) <= 20:
                logger.debug(f"[GraphBuild] edge skip: op_iri={op_iri} → op_local={op_local.lower()}, not in {list(_obj_with_data_local)[:3]}")
            continue
        domain_raw = op.get("domain", "")
        range_raw = op.get("range", "")
        if not domain_raw or not range_raw:
            continue
        domain_local = domain_raw.lstrip(":")
        range_local = range_raw.lstrip(":")
        # 找到完整 IRI 用于 edge 的 domainClass/rangeClass
        domain_iri = domain_raw if not domain_raw.startswith(":") else None
        range_iri = range_raw if not range_raw.startswith(":") else None
        if not domain_iri:
            for c in classes:
                c_local = (c.get("iri", "").rsplit("#", 1)[-1] if "#" in c.get("iri", "") else c.get("iri", "").rsplit("/", 1)[-1]).lstrip(":")
                if c_local == domain_local:
                    domain_iri = c.get("iri", "")
                    break
        if not range_iri:
            for c in classes:
                c_local = (c.get("iri", "").rsplit("#", 1)[-1] if "#" in c.get("iri", "") else c.get("iri", "").rsplit("/", 1)[-1]).lstrip(":")
                if c_local == range_local:
                    range_iri = c.get("iri", "")
                    break
        if domain_iri and range_iri:
            edges.append({
                "propIri": op_iri,
                "domainClass": domain_iri,
                "rangeClass": range_iri,
                "tripleCount": 1,
            })

    if edges:
        logger.info(f"[GraphBuild] 构建了 {len(edges)} 条图边: {[(e['propIri'].rsplit('#',1)[-1] if '#' in e['propIri'] else e['propIri'], e['domainClass'].rsplit('#',1)[-1] if '#' in e['domainClass'] else e['domainClass'], e['rangeClass'].rsplit('#',1)[-1] if '#' in e['rangeClass'] else e['rangeClass']) for e in edges[:5]]}")
    else:
        logger.warning(f"[GraphBuild] 构建了 0 条图边! obj_props={len(obj_props)}个, obj_props_with_data={len(obj_props_with_data)}个, local_set={list(_obj_with_data_local)[:10]}")

    # --- 构建 identityOverlaps ---
    identity_overlaps = []
    for prop_iri, class_set in id_prop_candidates.items():
        if len(class_set) >= 2:
            prop_local = prop_iri.rsplit("#", 1)[-1] if "#" in prop_iri else prop_iri.rsplit("/", 1)[-1]
            identity_overlaps.append({
                "propIri": prop_iri,
                "propLocal": prop_local,
                "classes": list(class_set),
            })

    # ★ 兜底：基于 TDB2 predicate_domains 反向索引检测标识属性重叠
    # 即使 DB schema 的 datatypeProperties domain 无法匹配，TDB2 的 rdfs:domain 数据仍然可靠
    if not identity_overlaps:
        # 构建 class → [predicates with name/code/id characteristics]
        cls_to_id_preds: dict[str, set] = {}
        for pred, domain_iri in predicate_domains.items():
            pred_local = pred.rsplit("#", 1)[-1] if "#" in pred else pred.rsplit("/", 1)[-1]
            if not any(kw in pred_local.lower() for kw in ("name", "code", "id", "名称", "编号", "代码", "label", "title")):
                continue
            # 将 domain 解析为类 IRI 列表（支持 owl:unionOf）
            domain_iris = []
            if " " in domain_iri or "unionOf" in domain_iri:
                domain_iris = [d.strip().lstrip(":(") for d in domain_iri.replace("owl:unionOf", "").replace("[", "").replace("]", "").replace("(", "").replace(")", "").split() if d.strip()]
            else:
                domain_iris = [domain_iri]
            for d_iri in domain_iris:
                d_iri = d_iri.strip()
                if d_iri:
                    cls_to_id_preds.setdefault(d_iri, set()).add(pred)
        # 找出共享标识属性的类组
        pred_to_classes: dict[str, set] = {}
        for cls_iri, preds in cls_to_id_preds.items():
            for p in preds:
                pred_to_classes.setdefault(p, set()).add(cls_iri)
        for prop_iri, class_set in pred_to_classes.items():
            if len(class_set) >= 2:
                prop_local = prop_iri.rsplit("#", 1)[-1] if "#" in prop_iri else prop_iri.rsplit("/", 1)[-1]
                identity_overlaps.append({
                    "propIri": prop_iri,
                    "propLocal": prop_local,
                    "classes": list(class_set),
                })
        if identity_overlaps:
            logger.info(f"[GraphBuild] TDB2兜底检测到 {len(identity_overlaps)} 组标识重叠: "
                        f"{[(o['propLocal'], [c.rsplit('#',1)[-1] for c in o['classes']]) for o in identity_overlaps]}")

    # ★★ 最终兜底: 不依赖任何 domain 数据，直接比较 node 的 dataProps 列表
    # 如果两个类共享同一个标识类属性 IRI，就是 identity peers
    if not identity_overlaps:
        # 尝试直接从节点的 identityProps 构建（如果 domain 匹配部分成功）
        prop_to_classes: dict[str, set] = {}
        for n in nodes:
            for prop_iri in n.get("identityProps", []):
                prop_to_classes.setdefault(prop_iri, set()).add(n["iri"])
        for prop_iri, class_set in prop_to_classes.items():
            if len(class_set) >= 2:
                prop_local = prop_iri.rsplit("#", 1)[-1] if "#" in prop_iri else prop_iri.rsplit("/", 1)[-1]
                identity_overlaps.append({
                    "propIri": prop_iri,
                    "propLocal": prop_local,
                    "classes": list(class_set),
                })
        if identity_overlaps:
            logger.info(f"[GraphBuild] dataProps兜底检测到 {len(identity_overlaps)} 组标识重叠")

    if not identity_overlaps:
        # 诊断日志
        id_props_total = sum(len(n.get("identityProps", [])) for n in nodes)
        data_props_total = sum(len(n.get("dataProps", [])) for n in nodes)
        logger.info(f"[GraphBuild] 所有兜底均未检测到标识重叠: "
                    f"idProps总数={id_props_total}, dataProps总数={data_props_total}, "
                    f"predicate_domains={len(predicate_domains)}条目, nodes={len(nodes)}")
        if nodes:
            sample = [(n['localName'], n.get('_label',''),
                       [p.rsplit('#',1)[-1] for p in (n.get('identityProps') or [])[:3]],
                       [p.rsplit('#',1)[-1] for p in (n.get('dataProps') or [])[:3]])
                      for n in nodes[:5]]
            logger.info(f"[GraphBuild] 节点采样(前5): {sample}")

    graph_data = {
        "nodes": nodes,
        "edges": edges,
        "identityOverlaps": identity_overlaps,
    }
    return graph_data


async def _load_schema_with_graph(
    client: ServerApiClient,
    schema_onto_id: str,
    instance_id: str,
    cache_key: str,
) -> tuple[dict, "SchemaGraphExplorer | None"]:
    """并行加载 Schema + probe 数据，然后从现有数据构建对象属性拓扑图。

    不依赖额外的 Java 端点 — 拓扑图完全从 get_ontology_schema + probe_schema
    返回的数据构建。命中缓存时直接复用缓存的 _graph_data。

    Returns:
        (merged_schema, SchemaGraphExplorer | None)
    """
    # 先检查合并缓存
    cached_schema = _get_cached_schema(cache_key)
    if cached_schema is not None:
        graph_data = cached_schema.get("_graph_data")
        if graph_data:
            return cached_schema, SchemaGraphExplorer(graph_data)
        # 旧缓存无 _graph_data → 从现有 schema 数据构建
        graph_data = _build_graph_from_schema(cached_schema)
        cached_schema["_graph_data"] = graph_data
        _set_cached_schema(cache_key, cached_schema)
        return cached_schema, SchemaGraphExplorer(graph_data)

    # 并行加载
    schema_future = client.get_ontology_schema(schema_onto_id)
    probe_future = client.probe_schema(instance_id=instance_id)

    schema_raw, probe_data = await asyncio.gather(
        schema_future, probe_future, return_exceptions=True
    )

    if isinstance(schema_raw, Exception):
        raise schema_raw

    schema = schema_raw

    # 合并 probe 数据
    if isinstance(probe_data, dict):
        probe = probe_data.get("data", probe_data) if isinstance(probe_data, dict) else probe_data
        if isinstance(probe, dict) and "data" in probe:
            probe = probe["data"]
        if isinstance(probe, dict):
            schema["tdb2_actual_classes"] = probe.get("classes", [])
            schema["tdb2_actual_predicates"] = probe.get("businessPredicates", [])
            schema["tdb2_predicate_domains"] = probe.get("predicateDomains", {})
            schema["tdb2_model"] = probe.get("model", "")
            schema["tdb2_obj_props_with_data"] = probe.get("objectPropertiesWithData", [])
            schema["tdb2_obj_props_without_data"] = probe.get("objectPropertiesWithoutData", [])
            schema["tdb2_data_props_with_data"] = probe.get("dataPropertiesWithData", [])
            schema["tdb2_data_props_without_data"] = probe.get("dataPropertiesWithoutData", [])
            schema["tdb2_data_prop_samples"] = probe.get("dataPropertySamples", {})

    # 从现有 schema + probe 数据构建拓扑图
    graph_data = _build_graph_from_schema(schema)
    if not graph_data.get("identityOverlaps"):
        graph_data = await _enrich_graph_with_tdb2_domains(client, instance_id, graph_data, schema)
    schema["_graph_data"] = graph_data

    _set_cached_schema(cache_key, schema)

    return schema, SchemaGraphExplorer(graph_data)


# ============================================================
# 模块级正则（预编译避免每次调用重复编译）
# ============================================================

# 匹配 FILTER EXISTS { ... } 块（支持嵌套花括号）
_FILTER_EXISTS_PATTERN = re.compile(
    r'FILTER\s+EXISTS\s*\{([^{}]*(?:\{[^{}]*\}[^{}]*)*)\}',
    re.DOTALL | re.IGNORECASE
)

# 匹配 OPTIONAL { ... } 块（支持嵌套花括号）
_OPTIONAL_PATTERN = re.compile(
    r'OPTIONAL\s*\{([^{}]*(?:\{[^{}]*\}[^{}]*)*)\}',
    re.DOTALL | re.IGNORECASE
)

# 匹配 SPARQL WHERE 子句
_WHERE_PATTERN = re.compile(
    r'\bWHERE\s*\{(.*)\}\s*(?:LIMIT|OFFSET|ORDER|GROUP|$)',
    re.DOTALL | re.IGNORECASE
)
_WHERE_FALLBACK_PATTERN = re.compile(
    r'\bWHERE\s*\{(.*)\}\s*$',
    re.DOTALL | re.IGNORECASE
)

# ============================================================
# 辅助函数
# ============================================================

def _prefix_name_for(base: str, local: str) -> str:
    """为命名空间分配前缀名：平台默认命名空间固定 ont，其它命名空间用 local 名前 6 位派生（避免多命名空间前缀冲突）。"""
    return "ont" if base == _PLATFORM_ONTOLOGY_NS else local[:6].lower()


def _extract_ontology_prefixes(schema: dict) -> str:
    """从 Schema 的 IRI 中自动提取本体前缀，生成 SPARQL PREFIX 声明"""
    prefixes = {}  # base -> (prefix_name, separator)
    all_items = list(schema.get("classes", [])) + list(schema.get("objectProperties", [])) + list(schema.get("datatypeProperties", []))
    for item in all_items:
        iri = item.get("iri", "")
        if "#" in iri:
            base, local = iri.rsplit("#", 1)
            if base not in prefixes:
                prefixes[base] = (_prefix_name_for(base, local), "#")
        elif "/" in iri:
            base, local = iri.rsplit("/", 1)
            if base not in prefixes:
                prefixes[base] = (_prefix_name_for(base, local), "/")

    # 同时从 TDB2 实际 IRI 中提取前缀（与 schema 定义同源命名空间统一前缀名，避免 ont 被指向非平台命名空间）
    for iri_str in list(schema.get("tdb2_actual_classes", [])) + list(schema.get("tdb2_actual_predicates", [])):
        if "#" in iri_str:
            base, local = iri_str.rsplit("#", 1)
            if base not in prefixes and local:
                prefixes[base] = (_prefix_name_for(base, local), "#")
        elif "/" in iri_str:
            base, local = iri_str.rsplit("/", 1)
            if base not in prefixes and local:
                prefixes[base] = (_prefix_name_for(base, local), "/")

    lines = []
    for base, (prefix_name, sep) in prefixes.items():
        lines.append(f"PREFIX {prefix_name}: <{base}{sep}>")
    return "\n".join(lines) if lines else ""


def _fix_sparql_with_schema(sparql: str, schema: dict) -> str:
    """后处理修正 SPARQL：将 LLM 错误使用的中文label/缩写name/IRI本地名替换为正确的完整 IRI。

    LLM 经常会把中文名（如 '产品名称'）或缩写英文名（如 'productName'）当作 SPARQL 本地名，
    但实际 IRI 是 http://example.org/ontology#hasProductName。
    此函数自动检测并替换，确保查询能命中数据。
    """
    import re as _re

    if not schema:
        return sparql

    # Step 1: 从 schema 构建 label/name/localName → IRI 映射
    ref_to_iri = {}
    for item in list(schema.get("classes", [])) + list(schema.get("objectProperties", [])) + list(schema.get("datatypeProperties", [])):
        iri = item.get("iri", "")
        if not iri:
            continue
        label = (item.get("label") or "").strip()
        name = (item.get("name") or "").strip()
        if label:
            ref_to_iri[label] = iri
            # 支持 "产品·产品名称" → 也添加 "产品名称" 作为别名（LLM 常省略前缀）
            if "·" in label or "." in label:
                short_label = label.split("·")[-1].split(".")[-1].strip()
                if short_label and short_label != label:
                    ref_to_iri[short_label] = iri
        if name and name != label:
            ref_to_iri[name] = iri
        # 也添加 IRI 本地名的映射（如 FinancialProduct），防止 LLM 大小写错误
        local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
        if local_name:
            ref_to_iri[local_name] = iri

    # Step 1.5: 从 TDB2 实际 IRI 构建映射（优先级高于数据库 schema）
    # 将 TDB2 中实际存在的本地名 → 完整 IRI，覆盖数据库 schema 中的映射
    tdb2_all_iris = list(schema.get("tdb2_actual_classes", [])) + list(schema.get("tdb2_actual_predicates", []))
    for iri_str in tdb2_all_iris:
        local_name = iri_str.rsplit("#", 1)[-1] if "#" in iri_str else iri_str.rsplit("/", 1)[-1]
        if local_name:
            ref_to_iri[local_name] = iri_str

    if not ref_to_iri:
        return sparql

    # Step 2: 按名称长度降序排列，优先匹配更长的名称（避免子串误替换）
    sorted_refs = sorted(ref_to_iri.items(), key=lambda x: -len(x[0]))

    # Step 3: 按字符串引号切分 SPARQL，只替换非字符串部分（保护 FILTER 中的字面量值）
    parts = _re.split(r'("(?:[^"\\]|\\.)*")', sparql)
    fixed = False
    fix_details = []

    for i in range(len(parts)):
        if i % 2 == 0:  # 非字符串部分才做替换
            original = parts[i]
            for ref, iri in sorted_refs:
                # 匹配 :ref 形式的前缀引用
                # 冒号前: 不能是字母/数字/下划线（排除 URI scheme 如 http:）
                # 冒号后: ref 本身，ref 后面不能紧跟字母/数字/下划线
                # 例如匹配 :产品名称, :productName, :现金管理产品, :起购/起办金额
                new_text = _re.sub(
                    r'(?<![a-zA-Z0-9_]):' + _re.escape(ref) + r'(?![a-zA-Z0-9_])',
                    f'<{iri}>',
                    parts[i],
                )
                if new_text != parts[i]:
                    fix_details.append(f":{ref} → <{iri}>")
                parts[i] = new_text
            if parts[i] != original:
                fixed = True

    if fixed:
        logger.info(f"[Agent] SPARQL 自动修正: {', '.join(fix_details)}")

    sparql = ''.join(parts)

    # Step 4: 剥离包含中文占位符 IRI 的三元组模式（LLM 可能把 prompt 中的示例占位符原样输出）
    sparql = _strip_chinese_placeholder_triples(sparql)

    # Step 5: 剥离使用无实例数据对象属性的三元组模式
    sparql = _strip_forbidden_object_properties(sparql, schema)

    # Step 6: 确保 SELECT 使用 DISTINCT，消除因数据冗余/多图合并导致的重复行
    sparql = _ensure_select_distinct(sparql)

    return sparql


def _strip_chinese_placeholder_triples(sparql: str) -> str:
    """剥离 SPARQL 中包含占位符 IRI 的三元组模式。

    LLM 有时会把 prompt 中的示例占位符原样输出到 SPARQL 中（如 <DATA_PROP_IRI>、
    <实际的数据属性IRI> 等），导致 Jena 解析失败。此函数检测并移除这些无效模式。

    检测规则：尖括号内的内容如果包含中文、或者是全大写_下划线格式、或者是已知的
    camelCase 占位符名（ClassA/nameProp/dataProp/objectProp），则视为占位符。
    """
    import re as _re

    # 已知的占位符名称（camelCase 格式）
    _KNOWN_PLACEHOLDER_NAMES = {
        "ClassA", "nameProp", "dataProp", "objectProp",
        "CLASS_IRI", "NAME_PROP_IRI", "DATA_PROP_IRI",
        "OBJ_PROP_IRI", "RELATED_CLASS_IRI",
    }

    def _is_placeholder_iri(angle_bracket_content: str) -> bool:
        """判断尖括号内的内容是否为占位符（而非真实 IRI）"""
        inner = angle_bracket_content[1:-1]  # 去掉 < >
        # 包含中文字符
        if _re.search(r'[一-鿿]', inner):
            return True
        # 全大写_下划线格式（如 DATA_PROP_IRI）
        if _re.match(r'^[A-Z][A-Z_]+$', inner):
            return True
        # 已知的 camelCase 占位符名
        if inner in _KNOWN_PLACEHOLDER_NAMES:
            return True
        return False

    # 提取所有尖括号内容并判断哪些是占位符
    all_brackets = _re.findall(r'<[^>]*>', sparql)
    placeholder_iris = {b for b in all_brackets if _is_placeholder_iri(b)}

    if not placeholder_iris:
        return sparql

    logger.warning(f"[Agent] 检测到 SPARQL 包含占位符 IRI，开始剥离: {placeholder_iris}")

    modified = sparql

    # 移除包含占位符 IRI 的 OPTIONAL { ... } 块
    for m in _OPTIONAL_PATTERN.finditer(modified):
        block = m.group(0)
        if any(ci in block for ci in placeholder_iris):
            modified = modified.replace(m.group(0), "", 1)
            logger.info(f"[Agent] 移除含占位符的 OPTIONAL 块")

    # 移除直接包含占位符 IRI 的三元组行
    lines = modified.split("\n")
    cleaned_lines = []
    for line in lines:
        if any(ci in line for ci in placeholder_iris):
            stripped = line.strip()
            if stripped.endswith("."):
                logger.info(f"[Agent] 移除含占位符的三元组: {stripped[:120]}")
                continue
        cleaned_lines.append(line)
    modified = "\n".join(cleaned_lines)

    if modified != sparql:
        logger.info(f"[Agent] 占位符剥离完成")

    return modified


def _strip_forbidden_object_properties(sparql: str, schema: dict) -> str:
    """剥离 SPARQL 中使用无实例数据对象属性的三元组模式。

    当对象属性在 TDB2 中没有实例三元组时，任何使用该属性的 SPARQL 模式
    永远无法匹配，导致整个查询返回 0 结果。此函数自动检测并移除这些模式。

    采用"检测-移除"策略：
    1. 检测 SPARQL 中是否使用了禁止属性
    2. 移除所有包含禁止属性的花括号块（FILTER EXISTS、OPTIONAL、子查询等）
    3. 移除直接使用禁止属性的三元组行
    4. 移除孤立的 FILTER 条件
    5. 清理 SELECT 中只由禁止属性引入的变量
    """
    import re as _re

    obj_without_data = schema.get("tdb2_obj_props_without_data", [])

    # Fallback: 如果后端未返回 tdb2_obj_props_without_data，从 schema 对象属性和 TDB2 实际谓词推导
    if not obj_without_data:
        obj_props_from_schema = set()
        for p in schema.get("objectProperties", []):
            iri = p.get("iri", "")
            if iri:
                obj_props_from_schema.add(iri)

        tdb2_preds = set(schema.get("tdb2_actual_predicates", []))
        # Schema中有定义但TDB2中不存在的对象属性 = 无实例数据
        obj_without_data = list(obj_props_from_schema - tdb2_preds)

    if not obj_without_data:
        return sparql

    # 构建禁止属性的匹配模式集合
    forbidden_iris = set()
    forbidden_local_names = set()
    for iri in obj_without_data:
        forbidden_iris.add(f"<{iri}>")
        local = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
        forbidden_local_names.add(local)
        # 也记录前缀:localName 形式
        prefix_match = _re.search(rf'PREFIX\s+(\w+):\s*<{_re.escape(iri.rsplit("#", 1)[0] + "#")}>', sparql, _re.IGNORECASE)
        if prefix_match:
            forbidden_iris.add(f"{prefix_match.group(1)}:{local}")

    if not forbidden_iris and not forbidden_local_names:
        return sparql

    # 快速检查 SPARQL 中是否确实使用了禁止属性
    has_forbidden = any(fp in sparql for fp in forbidden_iris)
    if not has_forbidden:
        has_forbidden = any(f":{ln}" in sparql for ln in forbidden_local_names)
    if not has_forbidden:
        return sparql

    logger.info(f"[Agent] 检测到 SPARQL 使用了无实例数据的对象属性，开始剥离: "
                f"{[iri.rsplit('#', 1)[-1] if '#' in iri else iri for iri in obj_without_data]}")

    # === 策略：直接在 SPARQL 文本层面做替换 ===

    modified = sparql
    removal_count = 0

    # 1. 移除包含禁止属性的 FILTER EXISTS { ... } 块（支持嵌套花括号）
    for m in _FILTER_EXISTS_PATTERN.finditer(modified):
        block_content = m.group(0)
        if any(fp in block_content for fp in forbidden_iris) or any(f":{ln}" in block_content for ln in forbidden_local_names):
            modified = modified.replace(m.group(0), f"# [自动移除: FILTER EXISTS 使用了无实例数据的对象属性]", 1)
            removal_count += 1
            logger.info(f"[Agent] 移除 FILTER EXISTS 块: {m.group(0)[:120]}...")

    # 2. 移除包含禁止属性的 OPTIONAL { ... } 块
    for m in _OPTIONAL_PATTERN.finditer(modified):
        block_content = m.group(0)
        if any(fp in block_content for fp in forbidden_iris) or any(f":{ln}" in block_content for ln in forbidden_local_names):
            modified = modified.replace(m.group(0), f"# [自动移除: OPTIONAL 使用了无实例数据的对象属性]", 1)
            removal_count += 1
            logger.info(f"[Agent] 移除 OPTIONAL 块: {m.group(0)[:120]}...")

    # 3. 移除直接使用禁止属性的三元组行（?s <forbidden> ?o . 或 ?s prefix:localName ?o .）
    #    以及由此引入的连锁行（?o 作为主语的后续三元组）
    #    先找出所有禁止属性引入的"孤立变量"
    orphaned_vars = set()

    # 在修改后的 SPARQL 的 WHERE 内容中查找
    where_match = _WHERE_PATTERN.search(modified)
    if not where_match:
        where_match = _WHERE_FALLBACK_PATTERN.search(modified)

    if where_match:
        where_content = where_match.group(1)

        # 3a. 找出禁止属性直接引入的变量
        for fp in forbidden_iris:
            for m in _re.finditer(rf'\?(\w+)\s+{_re.escape(fp)}\s+\?(\w+)', where_content):
                orphaned_vars.add(m.group(2))
        for ln in forbidden_local_names:
            for m in _re.finditer(rf'\?(\w+)\s+(?:\w+:)?{_re.escape(ln)}\s+\?(\w+)', where_content):
                orphaned_vars.add(m.group(2))

        # 3b. 传递性扩展
        changed = True
        iteration = 0
        while changed and iteration < 10:
            changed = False
            iteration += 1
            for m in _re.finditer(r'\?(\w+)\s+[\w:<>/#\.]+\s+\?(\w+)', where_content):
                if m.group(1) in orphaned_vars and m.group(2) not in orphaned_vars:
                    orphaned_vars.add(m.group(2))
                    changed = True

        # 3c. 逐行移除
        if orphaned_vars:
            lines = where_content.split('\n')
            kept_lines = []
            for line in lines:
                stripped = line.strip()

                # 跳过注释行和空行
                if not stripped or stripped.startswith('#'):
                    kept_lines.append(line)
                    continue

                # 检查是否直接使用禁止属性
                uses_forbidden = any(fp in stripped for fp in forbidden_iris)
                if not uses_forbidden:
                    uses_forbidden = any(f":{ln}" in stripped for ln in forbidden_local_names)

                if uses_forbidden:
                    removal_count += 1
                    logger.info(f"[Agent] 移除禁止属性行: {stripped[:100]}")
                    continue

                # 检查主语是否是孤立变量
                subj_match = _re.match(r'\s*\?(\w+)', stripped)
                if subj_match and subj_match.group(1) in orphaned_vars:
                    removal_count += 1
                    logger.info(f"[Agent] 移除孤立变量行: {stripped[:100]}")
                    continue

                # 检查 FILTER 是否引用了孤立变量
                if stripped.upper().startswith('FILTER') and not stripped.upper().startswith('FILTER EXISTS'):
                    filter_vars = set(_re.findall(r'\?(\w+)', stripped))
                    if filter_vars & orphaned_vars:
                        removal_count += 1
                        logger.info(f"[Agent] 移除引用孤立变量的 FILTER: {stripped[:100]}")
                        continue

                kept_lines.append(line)

            # 重新组装
            new_where_content = '\n'.join(kept_lines)
            new_where_content = _re.sub(r'\n{3,}', '\n\n', new_where_content)

            # 从 SELECT 中移除孤立变量
            select_match = _re.search(r'(SELECT\s+.*?)\s*WHERE', modified, _re.DOTALL | _re.IGNORECASE)
            if select_match:
                select_clause = select_match.group(1)
                select_prefix = modified[:select_match.start()]
                for var in orphaned_vars:
                    select_clause = _re.sub(rf'\s*\?{var}\b', '', select_clause)

                remaining_match = _re.search(r'\}\s*(LIMIT\s+\d+.*|OFFSET\s+\d+.*|ORDER\s+BY.*|$)', modified[where_match.start():], _re.DOTALL | _re.IGNORECASE)
                tail = ""
                if remaining_match:
                    tail_part = remaining_match.group(1).strip()
                    if tail_part:
                        tail = f"\n{tail_part}"

                modified = f"{select_prefix}{select_clause}\nWHERE {{\n{new_where_content}\n}}{tail}"

    if removal_count > 0:
        logger.info(f"[Agent] SPARQL 禁止对象属性剥离完成: 移除 {removal_count} 个模式, "
                    f"孤立变量: {orphaned_vars}")
    else:
        logger.info("[Agent] 检测到禁止属性但未能移除任何模式")

    return modified


def _ensure_select_distinct(sparql: str) -> str:
    """确保 SPARQL SELECT 查询使用 DISTINCT，消除因数据冗余或 TDB2 多图合并导致的重复行。

    LLM 生成的 SPARQL 经常遗漏 DISTINCT，当数据中存在多个命名图（symUnionDefaultGraph=true）
    或 SWRL 推理产生冗余推断时，会出现重复结果行。此函数自动在 SELECT 后注入 DISTINCT。
    """
    import re as _re

    # 匹配 SELECT 关键字（不区分大小写），确保不在字符串字面量中
    # 支持 SELECT、SELECT DISTINCT、SELECT REDUCED
    pattern = _re.compile(r'\bSELECT\s+(?!(?:DISTINCT|REDUCED)\b)', _re.IGNORECASE)
    if pattern.search(sparql):
        sparql = pattern.sub('SELECT DISTINCT ', sparql, count=1)
        logger.info("[Agent] SPARQL SELECT 已注入 DISTINCT（消除数据冗余导致的重复行）")
    return sparql


def _generate_fallback_sparql(schema: dict) -> str:
    """生成兜底 SPARQL 查询：查询本体中业务类的所有实例概览"""
    # 优先使用 TDB2 实际 IRI
    tdb2_classes = schema.get("tdb2_actual_classes", [])
    tdb2_preds = schema.get("tdb2_actual_predicates", [])

    classes = schema.get("classes", [])
    # 确定 IRI 列表：优先用 TDB2 实际类 IRI（排除 owl/rdfs 等）
    target_iris = []
    if tdb2_classes:
        business_cls = [c for c in tdb2_classes
                        if "owl" not in c.lower() and "rdfs" not in c.lower() and "Resource" not in c]
        target_iris = business_cls[:5]  # 最多查5个类

    if not target_iris:
        if not classes:
            return ""
        for cls in classes:
            t_iri = cls.get("iri", "")
            name = cls.get("name", cls.get("localName", ""))
            if t_iri and not any(kw in name.lower() for kw in ("抽象", "abstract", "base")):
                target_iris.append(t_iri)
            if len(target_iris) >= 5:
                break
        if not target_iris and classes:
            target_iris = [classes[0].get("iri", "")]

    if not target_iris:
        return ""

    # 提取数据属性用于展示：优先用 TDB2 实际属性
    display_props = []

    if tdb2_preds:
        for p in tdb2_preds:
            p_lower = p.lower()
            if any(kw in p_lower for kw in ("name", "label", "productname", "methodname", "stagename")):
                display_props.append(p)
        if not display_props:
            display_props = tdb2_preds[:3]
    else:
        datatype_props = schema.get("datatypeProperties", [])
        for p in datatype_props:
            piri = p.get("iri", "")
            pname = p.get("name", p.get("localName", ""))
            if any(kw in pname.lower() for kw in ("名称", "name", "label", "标题", "备注")):
                display_props.append(piri)
        if not display_props and datatype_props:
            display_props = [p.get("iri", "") for p in datatype_props[:3]]

    # 提取前缀
    prefixes = _extract_ontology_prefixes(schema)

    # 构建属性绑定
    prop_bindings = ""
    prop_vars = ""
    for piri in display_props[:5]:
        local = piri.split("#")[-1] if "#" in piri else piri.split("/")[-1]
        # 变量名去除特殊字符
        safe_local = ''.join(c if c.isalnum() else '_' for c in local)
        prop_bindings += f"\n    OPTIONAL {{ ?instance <{piri}> ?{safe_local} . }}"
        prop_vars += f" ?{safe_local}"

    # 构建 VALUES 子句（支持多个类）
    values_clause = " ".join(f"<{iri}>" for iri in target_iris)

    # 注意：不使用 a/rdfs:subClassOf* 因为 TDB2 无推理支持
    # 使用 rdf:type 直接匹配实例类型
    sparql = f"""PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
{prefixes}
SELECT DISTINCT ?instance ?class{prop_vars}
WHERE {{
    ?instance a ?class .
    VALUES ?class {{ {values_clause} }}
    FILTER(!isBlank(?instance))
    OPTIONAL {{ ?class rdfs:label ?className . }}
{prop_bindings}
}}
LIMIT 20"""
    return sparql


def _check_intent_relevance(question: str, schema: dict) -> str:
    """检查用户问题是否与本体领域相关，当LLM误判为general_chat时用于二次校验。
    返回匹配到的关键词描述字符串，如果不相关返回空字符串。
    """
    if not schema or not question:
        return ""
    
    # 收集本体中所有类和属性的中文名/标签/本地名作为领域关键词
    domain_keywords = set()
    for cls in schema.get("classes", []):
        label = (cls.get("label") or "").strip()
        name = (cls.get("name") or "").strip()
        local_name = ""
        iri = cls.get("iri", "")
        if iri:
            local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
        for kw in [label, name, local_name]:
            if kw and len(kw) >= 2:
                domain_keywords.add(kw.lower())
    
    for prop in list(schema.get("objectProperties", [])) + list(schema.get("datatypeProperties", [])):
        label = (prop.get("label") or "").strip()
        name = (prop.get("name") or "").strip()
        # 对 label 按 "·" 或 "." 拆分，取最后部分
        for kw in [label, name]:
            if kw:
                if "·" in kw or "." in kw:
                    short = kw.split("·")[-1].split(".")[-1].strip()
                    if short and len(short) >= 2:
                        domain_keywords.add(short.lower())
                if len(kw) >= 2:
                    domain_keywords.add(kw.lower())
    
    # 从TDB2实际IRI中补充本地名
    for iri_str in list(schema.get("tdb2_actual_classes", [])) + list(schema.get("tdb2_actual_predicates", [])):
        local = iri_str.rsplit("#", 1)[-1] if "#" in iri_str else iri_str.rsplit("/", 1)[-1]
        if local and len(local) >= 2:
            domain_keywords.add(local.lower())
    
    # 通用的业务领域关键词（贸易金融本体常见术语）
    general_business_keywords = {
        "融资", "贷款", "信用证", "出口", "进口", "贸易", "结算", "应收账款",
        "付款", "承兑", "贴现", "买断", "福费廷", "押汇", "保函", "担保",
        "客户", "产品", "金额", "利率", "期限", "阶段", "方式", "追索",
        "银行", "开证", "议付", "托收", "汇款", "风险", "抵押", "质押",
    }
    domain_keywords.update(general_business_keywords)
    
    # 在用户问题中匹配关键词
    question_lower = question.lower()
    matched = []
    for kw in domain_keywords:
        if kw in question_lower:
            matched.append(kw)
    
    if matched:
        return f"匹配关键词: {', '.join(matched[:5])}"
    return ""


def _trim_schema_by_relevance(schema: dict, question: str) -> dict:
    """根据问题关键词对 Schema 进行相关性裁剪，减少 prompt token 数"""
    if not schema or not question:
        return schema

    import re as _re

    keywords = set()
    eng_words = _re.findall(r'[a-zA-Z_][a-zA-Z0-9_]*', question)
    keywords.update(w.lower() for w in eng_words if len(w) >= 2)

    chinese_chars = _re.findall(r'[一-鿿]+', question)
    stop_chars = {'的', '了', '是', '在', '和', '与', '或', '有', '不', '也', '都', '要', '会',
                  '什么', '哪些', '哪个', '怎么', '如何', '为什么', '请问', '帮我', '这个', '那个', '吗', '呢'}
    for segment in chinese_chars:
        for n in (3, 2, 4):
            for i in range(len(segment) - n + 1):
                gram = segment[i:i+n]
                if gram not in stop_chars:
                    keywords.add(gram)
        if len(segment) >= 2 and segment not in stop_chars:
            keywords.add(segment)

    if not keywords:
        return schema

    def relevance_score(item: dict) -> int:
        score = 0
        label = (item.get("label") or "").lower()
        name = (item.get("name") or "").lower()
        iri = (item.get("iri") or "").lower()
        desc = (item.get("description") or "").lower()
        local_name = iri.rsplit("#", 1)[-1] if "#" in iri else (iri.rsplit("/", 1)[-1] if "/" in iri else "")
        for kw in keywords:
            kw_lower = kw.lower()
            if kw_lower in label or kw_lower in name or kw_lower in local_name or kw_lower in desc or kw_lower in iri:
                score += 1
        return score

    def filter_list(items: list) -> list:
        if not items:
            return items
        return [it for it in items if relevance_score(it) >= 1]

    filtered_classes = filter_list(schema.get("classes", []))
    filtered_obj = filter_list(schema.get("objectProperties", []))
    filtered_data = filter_list(schema.get("datatypeProperties", []))

    if not filtered_classes and schema.get("classes"):
        logger.info(f"[Agent] Schema裁剪后类为空，降级使用完整 Schema")
        return schema

    # 如果某类属性被完全过滤掉（但原始 Schema 中有），降级恢复该类属性
    # 避免 LLM 在知识更新等场景下看不到任何可用属性
    if not filtered_obj and schema.get("objectProperties"):
        logger.info(f"[Agent] Schema裁剪后对象属性为空，降级恢复全部 {len(schema['objectProperties'])} 个对象属性")
        filtered_obj = schema["objectProperties"]
    if not filtered_data and schema.get("datatypeProperties"):
        logger.info(f"[Agent] Schema裁剪后数据属性为空，降级恢复全部 {len(schema['datatypeProperties'])} 个数据属性")
        filtered_data = schema["datatypeProperties"]

    trimmed = schema.copy()
    trimmed["classes"] = filtered_classes
    trimmed["objectProperties"] = filtered_obj
    trimmed["datatypeProperties"] = filtered_data

    logger.info(f"[Agent] Schema裁剪: 类 {len(schema.get('classes', []))}->{len(filtered_classes)}, "
                f"对象属性 {len(schema.get('objectProperties', []))}->{len(filtered_obj)}, "
                f"数据属性 {len(schema.get('datatypeProperties', []))}->{len(filtered_data)}")
    return trimmed


def _format_ontology_schema(schema: dict) -> str:
    """格式化本体 Schema 为可读文本（含完整 IRI，确保 LLM 能生成正确的 SPARQL）"""
    # 提取前缀声明（_extract_ontology_prefixes 已综合 schema 类/属性与 TDB2 实际 IRI，统一收敛平台命名空间为 ont）
    prefix_decl = _extract_ontology_prefixes(schema)

    parts = []

    if prefix_decl:
        parts.append("## SPARQL 前缀声明（生成 SPARQL 时请直接复制使用）\n" + prefix_decl)

    # ★★★ 核心规则（必须放在最前面，强制优先阅读） ★★★
    parts.append("## ★★★ 生成 SPARQL 的核心规则（违反将导致 0 结果）★★★\n"
                  "- WHERE 子句中**只能使用**「TDB2 实际数据结构」章节中列为 ✅ 的属性 IRI\n"
                  "- Schema 中定义但不在 TDB2 实际列表中的属性**绝对不能用于 WHERE 强制匹配**\n"
                  "- FILTER 的值必须参考「数据属性实际存储值采样」中的真实值")

    # ★★★ TDB2 实际数据前置（最高优先级，放在 Schema 定义之前） ★★★
    tdb2_classes = schema.get("tdb2_actual_classes", [])
    tdb2_preds = schema.get("tdb2_actual_predicates", [])
    if tdb2_classes or tdb2_preds:
        tdb2_lines = []
        tdb2_lines.append("## ★ TDB2 知识图谱实际数据（最高优先级 — 只有这些 IRI 有真实数据！）")
        tdb2_lines.append("")
        if tdb2_classes:
            tdb2_lines.append("### 实际存在的类")
            for c in tdb2_classes[:50]:
                local = c.rsplit("#", 1)[-1] if "#" in c else c.rsplit("/", 1)[-1]
                tdb2_lines.append(f"  - `<{c}>` ({local})")
            if len(tdb2_classes) > 50:
                tdb2_lines.append(f"  ... (共 {len(tdb2_classes)} 个)")
            tdb2_lines.append("")

        predicate_domains = schema.get("tdb2_predicate_domains", {}) or {}
        data_with_data_set = set(schema.get("tdb2_data_props_with_data", []))
        data_without_data_set = set(schema.get("tdb2_data_props_without_data", []))
        obj_without_data_set = set(schema.get("tdb2_obj_props_without_data", []))

        if tdb2_preds:
            tdb2_lines.append("### 实际存在的数据属性（按 domain 类分组，标注数据状态）")
            tdb2_lines.append("")
            domain_to_props: dict = {}
            props_no_domain = []
            for p in tdb2_preds:
                domain_iri = predicate_domains.get(p, "")
                if domain_iri:
                    domain_local = domain_iri.rsplit("#", 1)[-1] if "#" in domain_iri else domain_iri.rsplit("/", 1)[-1]
                    if domain_local not in domain_to_props:
                        domain_to_props[domain_local] = []
                    domain_to_props[domain_local].append(p)
                else:
                    props_no_domain.append(p)
            for domain_local, props in domain_to_props.items():
                prop_descs = []
                for p in props:
                    local = p.rsplit("#", 1)[-1] if "#" in p else p.rsplit("/", 1)[-1]
                    if p in data_without_data_set:
                        prop_descs.append(f"{local}(⚠️无数据)")
                    elif p in obj_without_data_set:
                        prop_descs.append(f"{local}(⚠️无数据)")
                    else:
                        prop_descs.append(f"{local}✅")
                tdb2_lines.append(f"  **{domain_local}** → {', '.join(prop_descs)}")
            if props_no_domain:
                no_domain_descs = [p.rsplit("#", 1)[-1] if "#" in p else p.rsplit("/", 1)[-1] for p in props_no_domain[:20]]
                tdb2_lines.append(f"  未声明domain → {', '.join(no_domain_descs)}")
            tdb2_lines.append("")

        # 数据属性采样值
        data_prop_samples = schema.get("tdb2_data_prop_samples", {})
        if data_prop_samples:
            tdb2_lines.append("### 📋 数据属性实际值采样（FILTER 条件必须参考这些真实值！）")
            for prop_iri, values in data_prop_samples.items():
                local = prop_iri.rsplit("#", 1)[-1] if "#" in prop_iri else prop_iri.rsplit("/", 1)[-1]
                vals_str = ", ".join(f'"{v}"' for v in values[:5])
                tdb2_lines.append(f"  - `{local}`: [{vals_str}]")
            tdb2_lines.append("")

        # 对象属性有/无数据
        obj_with_data = schema.get("tdb2_obj_props_with_data", [])
        obj_without_data = schema.get("tdb2_obj_props_without_data", [])
        if obj_without_data:
            tdb2_lines.append("### 🚫 无实例数据的对象属性（禁止在 WHERE 中使用）")
            for p in obj_without_data[:15]:
                local = p.rsplit("#", 1)[-1] if "#" in p else p.rsplit("/", 1)[-1]
                tdb2_lines.append(f"  - ❌ `{local}`")
            tdb2_lines.append("")
        if obj_with_data:
            tdb2_lines.append("### ✅ 有实例数据的对象属性（可安全遍历）")
            for p in obj_with_data:
                local = p.rsplit("#", 1)[-1] if "#" in p else p.rsplit("/", 1)[-1]
                tdb2_lines.append(f"  - ✅ `{local}`")
            tdb2_lines.append("")

        parts.append("\n".join(tdb2_lines))

    # Schema 定义（仅供参考，实际可用属性以上方 TDB2 列表为准。TDB2 列出的属性才是真实可用的）
    classes = schema.get("classes", [])
    if classes:
        class_lines = ["## Schema 类定义（参考 — 实际实例以上方 TDB2 类为准）"]
        for c in classes[:30]:
            iri = c.get("iri", "")
            label = c.get("label", "")
            if iri:
                local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
                class_lines.append(f"  - `<{iri}>` ({label})")
            else:
                class_lines.append(f"  - {c.get('name', '')} ({label})")
        if len(classes) > 30:
            class_lines.append(f"  ... (共 {len(classes)} 个)")
        parts.append("\n".join(class_lines))

    obj_props = schema.get("objectProperties", [])
    if obj_props:
        prop_lines = ["## Schema 对象属性（参考 — 是否有数据见上方 TDB2 标注）"]
        for p in obj_props[:20]:
            iri = p.get("iri", "")
            label = p.get("label", "")
            if iri:
                local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
                prop_lines.append(f"  - `<{iri}>` ({label}): {p.get('domain', '')} → {p.get('range', '')}")
        parts.append("\n".join(prop_lines))

    data_props = schema.get("datatypeProperties", [])
    if data_props:
        prop_lines = ["## Schema 数据属性（参考 — 是否有数据见上方 TDB2 标注）"]
        for p in data_props[:20]:
            iri = p.get("iri", "")
            label = p.get("label", "")
            if iri:
                local_name = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
                prop_lines.append(f"  - `<{iri}>` ({label}): {p.get('domain', '')} [{p.get('range', '')}]")
        parts.append("\n".join(prop_lines))

    return "\n\n".join(parts) if parts else json.dumps(schema, ensure_ascii=False, indent=2)


def _format_ontology_summary(schema: dict) -> str:
    """生成本体简要摘要（用于意图识别），包含类和属性的详细标签帮助 LLM 判断相关性"""
    classes = schema.get("classes", [])
    obj_props = schema.get("objectProperties", [])
    data_props = schema.get("datatypeProperties", [])
    tdb2_classes = schema.get("tdb2_actual_classes", [])
    tdb2_preds = schema.get("tdb2_actual_predicates", [])
    summary = f"本体包含 {len(classes)} 个类、{len(obj_props)} 个对象属性、{len(data_props)} 个数据属性"
    if tdb2_classes:
        summary += f"，TDB2 实际存在 {len(tdb2_classes)} 个类"
    summary += "。\n"
    if classes:
        class_descs = []
        for c in classes[:20]:
            label = c.get("label", c.get("name", ""))
            comment = c.get("comment", "") or c.get("description", "")
            if comment and len(comment) > 80:
                comment = comment[:80] + "..."
            if comment:
                class_descs.append(f"{label}({comment})")
            else:
                class_descs.append(label)
        summary += f"主要类: {', '.join(class_descs)}"
    if tdb2_classes:
        # 补充 TDB2 实际类名
        tdb2_local_names = []
        for c in tdb2_classes[:20]:
            local = c.rsplit("#", 1)[-1] if "#" in c else c.rsplit("/", 1)[-1]
            if "owl" not in c.lower() and "rdfs" not in c.lower() and "Resource" not in c:
                tdb2_local_names.append(local)
        if tdb2_local_names:
            summary += f"\nTDB2 实际类: {', '.join(tdb2_local_names)}"
    if data_props:
        prop_labels = [p.get("label", p.get("name", "")) for p in data_props[:15]]
        summary += f"\n数据属性: {', '.join(prop_labels)}"
    if tdb2_preds:
        tdb2_pred_names = []
        for p in tdb2_preds[:15]:
            local = p.rsplit("#", 1)[-1] if "#" in p else p.rsplit("/", 1)[-1]
            tdb2_pred_names.append(local)
        summary += f"\nTDB2 实际属性: {', '.join(tdb2_pred_names)}"
    return summary


def _format_chat_history(messages: list) -> str:
    """格式化对话历史"""
    if not messages:
        return "（无历史对话）"
    lines = []
    for msg in messages[-6:]:  # 保留最近6条
        role = "用户" if msg.get("role") == "user" else "助手"
        content = msg.get("content", "")
        if len(content) > 200:
            content = content[:200] + "..."
        lines.append(f"{role}: {content}")
    return "\n".join(lines)


def _sse_event(data: dict) -> str:
    """构造 SSE 事件"""
    return f"data: {json.dumps(data, ensure_ascii=False)}\n\n"


def _strip_answer_thinking(text: str) -> str:
    """去除 LLM 答案中泄露的内部推理过程。

    处理两种格式：
    - GLM: 1. **分析请求... 2. **分析查询结果... （编号章节，可能缺少闭合**）
    - DeepSeek: 我们被要求... 查询结果只显示了... 直接回答/洞察/建议草图, 然后才是最终回答
    """
    import re as _re

    if not text or len(text) < 20:
        return text

    original = text

    # ----- 结构性剥离：首个 ## 标题前的纯文本视为 think -----
    h2_match = _re.search(r'##\s', text)
    if h2_match:
        prefix = text[:h2_match.start()].strip()
        if len(prefix) >= 30:
            text = text[h2_match.start():]
            logger.info(f"[Agent] 结构性剥离 think 前缀: {len(prefix)} -> 保留 {len(text)} 字符")

    # ----- 三明治模式处理：草稿 + 自检 + 正式版（GLM 特有）-----
    # 如果 ## 📊 核心结论 出现多次，只保留最后一次（正式版）
    core_matches = list(_re.finditer(r'##\s*📊\s*核心结论', text))
    if len(core_matches) >= 2:
        last_start = core_matches[-1].start()
        text = text[last_start:]
        logger.info(f"[Agent] 三明治剥离: 发现 {len(core_matches)} 个核心结论块，保留最后一个")

    # ----- GLM 结构化推理过滤 -----
    # 检测编号章节标记（兼容中英文：1. **分析请求、1. **Analyze the Request 等）
    # 检测 GLM 结构化输出标记（含章节标题、系统 prompt 泄露的格式说明）
    glm_section_start = _re.search(
        r'(?:^|\n)\s*(?:\d+\.\s*)(?:\*\*)?(?:分析请求|分析查询结果|构建回答|精简|检查约束|约束检查|'
        r'起草第|完善与格式化|最终润色|最终复核|输出规则检查|'
        r'Analyze the Request|Analyze the Query Results|Draft the Response|'
        r'Refine and Format|Refining and Formatting|Refining and Checking|Refining and Checking Constraints|'
        r'Final Polish|Final Polishing|'
        r'Checking Constraints|Constraint Check|'
        r'Formulate the Direct Answer|Formulate the Brief Insight|Formulate the Suggestion|'
        r'Formulating the Direct Answer|Formulating the Brief Insight|Formulating the Suggestion|'
        r'Review and Refine|Reviewing and Refining|'
        r'Direct Answer|Brief Insight|Suggestion \(optional)',
        text
    )
    # 补充检测：系统 prompt 格式说明被 LLM 照抄输出
    prompt_leak = _re.search(
        r'(?:^|\n)\s*\*\s*(?:First sentence MUST|NO internal reasoning|NO forbidden|'
        r'NO repetition|Natural, professional|Constraint Check|约束检查|格式检查|'
        r'Refining and Checking)',
        text
    )
    if prompt_leak and not glm_section_start:
        glm_section_start = prompt_leak
    if glm_section_start:
        # GLM 输出中，实际回答通常在最末尾，前面是编号章节
        # 策略：找到最后一个由"当前知识库|根据以上|虽然本体"等开头的连续段落，作为实际回答
        answer_matches = list(_re.finditer(
            r'(?:当前知识库|当前知识图谱中|知识图谱中|根据以上查询|综上所知|很抱歉|抱歉，|截至目前|虽然本体中)',
            text
        ))
        if len(answer_matches) >= 1:
            # 取最后一段（通常是最完整的回答）
            text = text[answer_matches[-1].start():]
        else:
            # GLM 新格式：Sentence N (Label): actual content 或 Sentence N: content
            sentence_lines = _re.findall(
                r'\*\s*Sentence\s*\d+(?:\s*\([^)]*\))?\s*[：:]\s*(.+?)(?:\s*\.\s*$|$)',
                text, _re.MULTILINE
            )
            if sentence_lines:
                text = '\n'.join(s.strip() for s in sentence_lines if s.strip())
            else:
                # 去掉所有编号章节行，保留非列表内容
                lines = text.split('\n')
                clean_lines = []
                skip = False
                for line in lines:
                    if _re.match(r'\d+\.\s*(?:\*\*)?(?:分析|构建|精简|检查|约束|格式|起草|完善|润色|复核|输出规则|Analyze|Draft|Refine|Refining|Final|Formulate|Review|Direct|Brief|Suggestion|Constraint|Checking)', line.strip()):
                        skip = True
                        continue
                    # 系统 prompt 泄露的格式说明行
                    if _re.match(r'\*\s*(?:First sentence MUST|NO internal|NO forbidden|NO repetition|Natural, professional|Constraint Check|约束检查|格式检查|起草第|完善与|最终润色|最终复核|输出规则)', line.strip()):
                        skip = True
                        continue
                    if skip and line.strip().startswith(('*', '-', '总计', '综上')):
                        continue
                    skip = False
                    clean_lines.append(line)
                text = '\n'.join(clean_lines)

    # ----- DeepSeek 推理过滤 -----
    # 检测自我指涉开头（"我们被要求根据查询结果回答"等）
    ds_thinking_start = _re.match(
        r'^(?:我们被要求|我们需要根据|我需要根据)[^。！？\n]*[。！？\n]',
        text
    )
    if ds_thinking_start:
        # DeepSeek 典型的输出结构：
        # [思考] 我们被要求... 查询结果只显示了... 无法给出... 回答要简短...
        # [草图] 直接回答：xxx。洞察：xxx。建议：xxx。
        # [正式] 当前知识库中未查询到... 虽然本体中... 建议补充...
        #
        # 策略：找到最后一段以"当前知识库|很抱歉|虽然本体"等开头的长句子（≥50字符），作为正式回答
        answer_matches = list(_re.finditer(
            r'(?:当前知识库|当前知识图谱中|知识图谱中|根据以上|很抱歉|抱歉，|虽然本体)',
            text
        ))
        if len(answer_matches) >= 2:
            # 多个匹配，取最后一个（正式回答通常在最末尾）
            text = text[answer_matches[-1].start():]
        elif len(answer_matches) == 1:
            # 一个匹配，检查长度（草图形通常很短）
            candidate = text[answer_matches[0].start():]
            if len(candidate) >= 50:
                text = candidate
            # 否则保留原文
        else:
            # 没有"当前知识库"等标记，尝试去掉开头的自我指涉句
            text = text[ds_thinking_start.end():]

    # ----- DeepSeek V4 Flash 口语化推理过滤 -----
    # V4 Flash 特有的输出风格：以"好的，用户..."开头 → 第一人称推理 → 可能附加自我指令 → 最终回答
    ds_flash_start = _re.match(
        r'^(?:好的，用户|好的，你)[^。！？\n]*[。！？\n]',
        text
    )
    ds_flash_reasoning = _re.search(
        r'(?:我需要按照系统指令|我得先|我需要按照.*要求.*组织|'
        r'先说.*再.*最后|按照系统指令.*组织回答)',
        text
    )
    if ds_flash_start and ds_flash_reasoning:
        paragraphs = _re.split(r'\n\s*\n', text)
        answer_paras = []
        # 开头推理关键词（口语化思考的段落开头）
        reasoning_starts = (
            '好的，', '嗯，', '我需要', '我得先', '我先', '按照系统',
            '整体回答', '不能有', '语气要', '控制', '系统指令',
            '先说', '再给', '最后看', '最后，', '可以跟用户', '可以作',
            '既然', '还有，', '为什么', '这样的话', '那么',
        )
        # 段落内元推理信号（关于"如何组织回答"的思考，而非回答本身）
        meta_reasoning_patterns = (
            r'跟用户提', r'作为.*部分', r'洞察部分', r'建议部分',
            r'这个发现可以', r'可以给.*方向', r'可以作为',
            r'这点可以', r'跟.*说一下', r'得先.*说明白',
            r'需要.*组织', r'按照.*要求',
        )
        for para in paragraphs:
            stripped = para.strip()
            if not stripped:
                continue
            is_reasoning = any(stripped.startswith(kw) for kw in reasoning_starts)
            has_self_instruction = _re.search(
                r'(?:整体回答要|不能有.*分析|语气要自然|控制.*句话|格式说明)',
                stripped
            )
            has_meta = False
            if not is_reasoning and not has_self_instruction:
                for mp in meta_reasoning_patterns:
                    if _re.search(mp, stripped):
                        has_meta = True
                        break
            if not is_reasoning and not has_self_instruction and not has_meta and len(stripped) >= 20:
                answer_paras.append(stripped)
        if answer_paras:
            text = '\n\n'.join(answer_paras)
            logger.info(f"[Agent] V4 Flash 口语化推理已过滤，保留 {len(answer_paras)} 个段落")
        elif ds_flash_start:
            # 兜底：去掉开头口语化句子，取剩余内容
            rest = text[ds_flash_start.end():].strip()
            # 再去掉可能的自我指令行
            rest = _re.sub(
                r'[^。！？\n]*?(?:整体回答|不能有.*分析|语气要自然|控制.*句话)[^。！？]*[。！？]',
                '', rest
            ).strip()
            if len(rest) >= 20:
                text = rest

    # ----- DeepSeek V4 Pro prompt 泄露过滤 -----
    # V4 Pro 特有风格：复述 system prompt 指令 → 自我指导 → 草稿 → 最终回答
    # 典型结构："查询结果显示...我需要遵循回答结构...禁止输出...因此，直接说：[draft]。注意字数。 [final]"
    ds_pro_start = _re.match(
        r'^(?:\s*查询结果(?:中)?显示)',
        text
    )
    ds_pro_leak = _re.search(
        r'(?:我需要遵循|禁止输出|第一句话必须是|'
        r'遵循回答结构.*直接回答|注意字数控制)',
        text
    )
    if ds_pro_start and ds_pro_leak:
        # 定义需要移除的元推理/泄露句子模式（顺序重要：先宽后窄）
        meta_sentence_patterns = (
            # 宽匹配：按/按照/需要...指令/结构 整句
            r'(?:需要|按|按照).{0,15}(?:指令|结构)[^。！？]*[。！？]',
            # 查询结果开头整句
            r'查询结果(?:中)?显示[^。！？]*[。！？]',
            # 自我指令整句（"直接给出最终回答。" 等）
            r'直接.{0,10}(?:给|输出|根据).{0,5}(?:回答|答案)[：:。！？]?\s*',
            # 约束回声（"注意不要输出任何分析步骤。" "禁止..."）
            r'注意.{0,5}(?:不要|字数|总长|长度|句数)[^。！？]*[。！？]',
            r'(?:禁止|不要).{0,10}(?:分析|步骤|输出|推理)[^。！？]*[。！？]',
            # 其他约束/结构回声
            r'第一句话必须是[^。！？]*[。！？]',
            r'字数控制[^。！？]*[。！？]',
            r'因此，直接说[：:]\s*',
            r'然后给.{0,3}(?:简要)?洞察[：:]?\s*',
            r'然后简要洞察[：:]\s*',
            r'建议方面[：:]\s*',
            r'直接说[：:]\s*',
            r'我们被要求[^。！？]*[。！？]',
            r'输出最终答案[^。！？]*[。！？]',
            r'最终回答[。！？]?\s*',
            # 残留清理
            r'回答结构[^。！？]*[。！？]',
            r'(?:按|需).{0,5}照结构[^。！？]*[。！？]',
            r'系统指令[^。！？]*[。！？]',
            r'我需要遵循[^。！？]*[。！？]',
        )
        cleaned_text = text
        for pat in meta_sentence_patterns:
            cleaned_text = _re.sub(pat, '', cleaned_text)
        cleaned_text = _re.sub(r'\s{2,}', ' ', cleaned_text).strip()
        # 去重：检测到草稿+正式版两次出现，保留后半段（正式版）
        if len(cleaned_text) > 100:
            half = len(cleaned_text) // 2
            for sp in range(half - 40, half + 40):
                if sp < 40 or sp > len(cleaned_text) - 40:
                    continue
                if cleaned_text[:40] == cleaned_text[sp:sp + 40]:
                    cleaned_text = cleaned_text[sp:].strip()
                    break
        if len(cleaned_text) >= 15:
            text = cleaned_text
            logger.info(f"[Agent] V4 Pro prompt 泄露已过滤: {len(original)} -> {len(text)} 字符")

    # ----- 通用清理 -----
    # 去掉草图形标记行（直接回答：/洞察：/建议：后跟短内容）
    sketch_lines = _re.findall(r'(?:直接回答|洞察|建议)[：:]\s*[^。！？\n]{1,30}[。！？]', text)
    if len(sketch_lines) >= 2:
        for sl in sketch_lines:
            text = text.replace(sl, '')

    # 去掉"总计X句话"、"符合X~X句的约束"等自检语句
    text = _re.sub(r'[*\s]*(?:总计|共)\s*\d+\s*句[话]?\s*[，,]\s*符合\s*\d+\s*[~-]\s*\d+\s*句[^。！？\n]*[。]?', '', text)
    text = _re.sub(r'[*\s]*(?:总计|共)\s*\d+\s*句[话]?[。]?', '', text)

    # 去掉 V4 Flash 自我指令泄露（"整体回答要控制在N句话，语气要自然..."）
    text = _re.sub(
        r'\s*(?:整体回答|回答整体)\s*(?:要|需要)\s*(?:控制|保持|在)[^。！？\n]*?(?:句话|语气|不能有|格式说明)[^。！？]*[。！？]',
        '', text
    )

    # 去掉自我指令前缀（"直接给出回答。" "直接根据查询结果回答：" "我们根据查询结果回答：" 等变体）
    text = _re.sub(
        r'^\s*(?:我们根据查询结果回答|直接.{0,15}(?:给|输出|根据).{0,5}(?:回答|答案)|直接输出答案|直接给出答案)[：:。！？]?\s*',
        '', text
    )

    # 去掉嵌入文本中的 prompt 回声片段
    # "然后给简要洞察和建议。" → 结构回声
    text = _re.sub(
        r'\s*(?:然后给.{0,3}(?:简要)?洞察[和与、]?建议?)[。！？]?',
        '', text
    )
    # "注意总长度N句。" "注意不要输出任何分析步骤。" → 约束回声
    text = _re.sub(
        r'\s*注意.{0,5}(?:字数|总长|长度|句数|不要)[^。！？]*[。！？]',
        '', text
    )
    # "[按需]照结构：直接回答、简要洞察、建议。" → 结构回声
    text = _re.sub(
        r'\s*(?:按|需).{0,5}照结构[：:]\s*(?:直接回答|简要洞察|建议)[、，,\s]*(?:简要洞察|建议)?[、，,\s]*(?:建议)?[。！？]?',
        '', text
    )

    # 回答末尾重复检测：LLM 有时会照抄一遍相同内容
    # 先 strip 避免前导空白导致匹配失败
    dup_text = text.strip()
    if len(dup_text) > 100:
        half = len(dup_text) // 2
        for split_point in range(half - 30, half + 30):
            if split_point < 50 or split_point > len(dup_text) - 50:
                continue
            if dup_text[:50] == dup_text[split_point:split_point + 50]:
                dup_text = dup_text[:split_point].rstrip()
                logger.info(f"[Agent] 答案末尾重复已裁剪: {len(dup_text)} 字符")
                break
        text = dup_text

    # 清理多余空白
    text = _re.sub(r'\n{3,}', '\n\n', text).strip()

    if text != original:
        logger.info(f"[Agent] 答案推理链已过滤: 原{len(original)}字符 -> {len(text)}字符")

    return text or original


def _parse_model_key(model_key: str) -> tuple:
    """解析 providerId::modelId 格式，返回 (provider_id, model_id)"""
    if "::" in model_key:
        parts = model_key.split("::", 1)
        return parts[0].strip(), parts[1].strip()
    return None, model_key


def _provider_type_to_litellm_prefix(provider_type: str) -> str:
    """将 Java ProviderType 映射为 litellm 模型前缀

    注意：所有 OpenAI 兼容 API（DEEPSEEK、ZHIPU、CUSTOM）都使用 openai/ 前缀，
    通过 api_base 参数指定实际的 API 地址，确保用户配置的 URL 被正确使用。
    """
    mapping = {
        "DEEPSEEK": "openai/",  # DeepSeek API 是 OpenAI 兼容的，使用 openai/ 前缀确保 api_base 生效
        "QWEN": "openai/",      # 通义千问 API 也是 OpenAI 兼容的
        "OPENAI": "openai/",
        "ZHIPU": "openai/",     # 智谱 API 是 OpenAI 兼容的
        "CUSTOM": "openai/",
    }
    return mapping.get(provider_type.upper(), "openai/")


def _build_thinking_kwargs(provider_type: Optional[str], thinking_enabled: Optional[bool],
                           reasoning_effort: Optional[str]) -> dict:
    """按供应商最新能力构建思考开关/强度透传参数。

    DeepSeek：thinking:{type:disabled/enabled} + reasoning_effort；
    Qwen：enable_thinking:false + reasoning_effort；
    GLM/Kimi：思考常开无法关闭，仅 reasoning_effort；
    OPENAI：仅 reasoning_effort；
    CUSTOM/其他：OpenAI 兼容透传（thinking + reasoning_effort）。
    compat 层会把未识别参数并入 extra_body 平铺到请求体顶层。
    """
    ptype = (provider_type or "CUSTOM").upper()
    enabled = thinking_enabled is not False
    has_effort = bool(reasoning_effort and reasoning_effort.strip())
    kwargs = {}
    if ptype == "DEEPSEEK":
        if not enabled:
            kwargs["thinking"] = {"type": "disabled"}
        elif has_effort:
            kwargs["thinking"] = {"type": "enabled"}
            kwargs["reasoning_effort"] = reasoning_effort.strip()
    elif ptype == "QWEN":
        if not enabled:
            kwargs["enable_thinking"] = False
        elif has_effort:
            kwargs["reasoning_effort"] = reasoning_effort.strip()
    elif ptype in ("ZHIPU", "KIMI"):
        if has_effort:
            kwargs["reasoning_effort"] = reasoning_effort.strip()
    elif ptype == "OPENAI":
        if has_effort:
            kwargs["reasoning_effort"] = reasoning_effort.strip()
    else:  # CUSTOM / OLLAMA / 未识别
        if not enabled:
            kwargs["thinking"] = {"type": "disabled"}
        elif has_effort:
            kwargs["thinking"] = {"type": "enabled"}
            kwargs["reasoning_effort"] = reasoning_effort.strip()
    return kwargs


# LLM 参数解析缓存（TTL 5 分钟）
_llm_params_cache: dict[str, tuple[float, dict]] = {}
_LLM_PARAMS_CACHE_TTL = 300.0


async def _resolve_llm_params(model_key: str, client: ServerApiClient) -> dict:
    """根据 model_key 解析 LLM 调用参数 (model, api_key, api_base, max_tokens)，带 TTL 缓存"""
    config = get_settings()
    provider_id, model_id = _parse_model_key(model_key)

    # 检查缓存
    cache_key = model_key
    entry = _llm_params_cache.get(cache_key)
    if entry and time.time() - entry[0] < _LLM_PARAMS_CACHE_TTL:
        logger.debug(f"[Agent] 命中 LLM 参数缓存: {model_key}")
        return entry[1]

    if provider_id:
        # 从 Java 后端获取 provider 配置
        try:
            provider = await client.get_model_provider(provider_id)
            provider_type = provider.get("type", "CUSTOM")
            api_url = provider.get("apiUrl", "").rstrip("/")
            api_key = provider.get("apiKey", "")

            # 智能处理 api_url：去掉末尾的 /chat/completions 或 /responses，保留用户配置的版本号
            api_url_cleaned = api_url.rstrip("/")
            for _suffix in ("/chat/completions", "/responses"):
                if api_url_cleaned.endswith(_suffix):
                    api_url_cleaned = api_url_cleaned[:-len(_suffix)]
                    break
            api_base = api_url_cleaned if api_url_cleaned else None

            litellm_model = _provider_type_to_litellm_prefix(provider_type) + model_id

            # 从模型配置中读取 max_tokens / temperature / 思考开关 / 思考强度（始终以模型管理页面配置为准）
            max_tokens = None
            temperature = None
            thinking_enabled = None
            reasoning_effort = None
            model_config = await client.get_model_config(provider_id, model_id)
            if model_config:
                if model_config.get("maxTokens"):
                    max_tokens = int(model_config["maxTokens"])
                    logger.info(f"从模型配置读取 max_tokens={max_tokens}: model={model_id}")
                if model_config.get("temperature") is not None:
                    temperature = float(model_config["temperature"])
                    logger.info(f"从模型配置读取 temperature={temperature}: model={model_id}")
                if model_config.get("thinkingEnabled") is not None:
                    thinking_enabled = bool(model_config["thinkingEnabled"])
                if model_config.get("reasoningEffort"):
                    reasoning_effort = str(model_config["reasoningEffort"]).strip()
                    logger.info(f"从模型配置读取 reasoning_effort={reasoning_effort}: model={model_id}")

            logger.info(f"解析模型: provider={provider.get('name')}, type={provider_type}, model={litellm_model}, base={api_base}, max_tokens={max_tokens}, temperature={temperature}, thinking={thinking_enabled}, effort={reasoning_effort}")
            result = {"model": litellm_model, "model_id": model_id, "api_key": api_key, "api_base": api_base, "max_tokens": max_tokens, "temperature": temperature,
                      "thinking_enabled": thinking_enabled, "reasoning_effort": reasoning_effort,
                      "provider_type": provider_type,
                      "provider": provider.get("name") or provider_type,
                      "provider_id": provider_id,
                      "auth_scheme": provider.get("authScheme", "BEARER"),
                      "ssl_verify": not bool(provider.get("ignoreSslErrors", False))}
            _llm_params_cache[cache_key] = (time.time(), result)
            return result
        except Exception as e:
            logger.warning(f"获取 provider 配置失败: {e}, 回退到默认模型")

    # 回退到默认配置（DEEPSEEK_API_KEY 环境变量）
    # 正常情况下 model 会通过 MCP X-Ontomind-Model 头从 chat 页面传递，
    # 到达这里说明既没有 provider_id 也没有通过 MCP 传递模型
    result = {"model": config.deepseek_model, "model_id": config.deepseek_model, "api_key": config.deepseek_api_key, "api_base": None, "max_tokens": None, "temperature": None,
              "thinking_enabled": None, "reasoning_effort": None,
              "provider_type": "DEEPSEEK",
              "provider": "DEEPSEEK",
              "provider_id": None,
              "auth_scheme": "BEARER", "ssl_verify": True}
    _llm_params_cache[cache_key] = (time.time(), result)
    return result


# ============================================================
# Agent 核心流程
# ============================================================

async def _agent_intent_recognition(
    question: str, schema: dict, chat_history: list, llm_params: dict
) -> dict:
    """Step 1: 意图识别"""
    start_time = time.time()

    ontology_summary = _format_ontology_summary(schema)
    history_text = _format_chat_history(chat_history)
    prompt = KBQA_INTENT_RECOGNITION_PROMPT.format(
        ontology_summary=ontology_summary,
        chat_history=history_text,
        user_input=question,
    )
    result = await _call_llm_json(llm_params, prompt=prompt)
    intent = result.get("intent", "general_chat")
    confidence = result.get("confidence", 0.5)
    reasoning = result.get("reasoning", "")
    rewritten = result.get("rewritten_question", question)

    # ★ 意图二次校验：当LLM误判为 general_chat 但问题涉及本体领域时，修正为 sparql_query
    if intent == "general_chat":
        corrected = _check_intent_relevance(question, schema)
        if corrected:
            intent = "sparql_query"
            confidence = max(confidence, 0.7)
            reasoning = f"[自动修正] LLM判断为general_chat，但问题涉及本体领域({corrected})，修正为sparql_query"
            logger.info(f"[Agent] 意图自动修正: general_chat -> sparql_query (匹配: {corrected})")

    duration_ms = int((time.time() - start_time) * 1000)
    logger.info(f"[Agent] 意图识别: intent={intent}, confidence={confidence}, rewritten={rewritten}, 耗时={duration_ms}ms")
    return {
        "intent": intent,
        "confidence": confidence,
        "reasoning": reasoning,
        "rewritten_question": rewritten or question,
    }


async def _agent_task_planning(
    question: str, schema: dict, intent_result: dict, llm_params: dict
) -> dict:
    """Step 2: 任务规划 - 根据意图生成查询计划"""
    start_time = time.time()
    intent = intent_result["intent"]
    question_to_use = intent_result["rewritten_question"]

    # 非查询类意图，直接返回概念解释或结构分析的 prompt 信息
    trimmed = _trim_schema_by_relevance(schema, question_to_use)
    if intent == "concept_explain":
        schema_text = _format_ontology_schema(trimmed)
        return {
            "plan": "concept_explain",
            "steps": [],
            "explanation": "基于本体 Schema 进行概念解释",
            "ontology_schema": schema_text,
        }
    elif intent == "structure_analysis":
        schema_text = _format_ontology_schema(trimmed)
        return {
            "plan": "structure_analysis",
            "steps": [],
            "explanation": "基于本体 Schema 进行结构分析",
            "ontology_schema": schema_text,
        }
    elif intent == "general_chat":
        return {
            "plan": "general_chat",
            "steps": [],
            "explanation": "一般性对话，不涉及 SPARQL 查询",
        }

    # SPARQL 查询意图：生成查询计划
    schema_text = _format_ontology_schema(trimmed)
    intent_analysis = f"意图: {intent}, 置信度: {intent_result['confidence']}, 理由: {intent_result['reasoning']}"

    prompt = KBQA_SPARQL_PLANNING_PROMPT.format(
        ontology_schema=schema_text,
        question=question_to_use,
        intent_analysis=intent_analysis,
    )
    result = await _call_llm_json(llm_params, prompt=prompt)
    plan = result.get("plan", "single_step")
    steps = result.get("steps", [])
    explanation = result.get("explanation", "")

    duration_ms = int((time.time() - start_time) * 1000)
    logger.info(f"[Agent] 任务规划: plan={plan}, steps={len(steps)}, 耗时={duration_ms}ms")
    return {"plan": plan, "steps": steps, "explanation": explanation}


def _expand_classes_via_graph(
    seed_iris: list, graph_explorer, schema: dict,
    max_depth: int = 5, max_classes: int = 10,
) -> list:
    """通过 identity_overlaps + 对象属性链 BFS 展开类列表。

    将种子类列表扩展为包含标识重叠对等类和对象属性关联类的完整集合。
    max_depth 控制 BFS 最大层数，max_classes 限制展开后的类总数上限。
    """
    if not seed_iris or graph_explorer is None:
        return list(seed_iris)

    expanded = list(seed_iris)

    # IdentityOverlaps 展开
    if graph_explorer.identity_overlaps:
        for seed in seed_iris:
            for overlap in graph_explorer.identity_overlaps:
                if seed in overlap.get("classes", []):
                    for peer in overlap["classes"]:
                        if peer not in expanded and peer in graph_explorer.nodes:
                            expanded.append(peer)
                            if len(expanded) >= max_classes:
                                break
                    if len(expanded) >= max_classes:
                        break
            if len(expanded) >= max_classes:
                break

    if len(expanded) >= max_classes:
        return expanded[:max_classes]

    # 沿 schema 对象属性关系链 BFS 展开（双向，最多 max_depth 层）
    name_to_iri: dict[str, str] = {}
    for iri, node in graph_explorer.nodes.items():
        name_to_iri[node.get("localName", "").lower()] = iri
    adj: dict[str, list[str]] = {}
    for op in schema.get("objectProperties", []):
        d = (op.get("domain", "") or "").lstrip(":").lower()
        r = (op.get("range", "") or "").lstrip(":").lower()
        if d and r:
            adj.setdefault(d, []).append(r)
            adj.setdefault(r, []).append(d)

    frontier = [graph_explorer.nodes[iri].get("localName", "").lower()
                for iri in expanded if iri in graph_explorer.nodes]
    visited_lower = set(frontier)
    for _ in range(max_depth):
        next_frontier = []
        for name in frontier:
            for neighbor in adj.get(name, []):
                if neighbor not in visited_lower and neighbor in name_to_iri:
                    visited_lower.add(neighbor)
                    next_frontier.append(neighbor)
                    n_iri = name_to_iri[neighbor]
                    if n_iri not in expanded:
                        expanded.append(n_iri)
                        if len(expanded) >= max_classes:
                            return expanded[:max_classes]
        if not next_frontier:
            break
        frontier = next_frontier

    return expanded[:max_classes]


def _build_expanded_context(
    expanded_iris: list, graph_explorer, title: str = "引擎已确定的查询范围"
) -> str:
    """构建展开类的 markdown 上下文表，供 LLM prompt 使用。"""
    lines = [f"## {title}\n"]
    lines.append("| # | 类名 | 数据属性 |")
    lines.append("|---|------|---------|")
    for i, iri in enumerate(expanded_iris, 1):
        node = graph_explorer.nodes.get(iri, {}) if graph_explorer else {}
        name = node.get("localName", iri.rsplit("#", 1)[-1]) if node else iri.rsplit("#", 1)[-1]
        dps = ", ".join(
            p.rsplit("#", 1)[-1] for p in (node.get("dataProps", []) or [])[:6]
        ) or "（从标识重叠推断）"
        lines.append(f"| {i} | `{name}` | {dps} |")
    return "\n".join(lines)


# ============================================================
# 单实体快速通道：绕过 LLM SPARQL 规划，直接暴力穷举查询
# ============================================================

def _classify_query_type(question: str) -> str:
    """快速分类查询类型（纯规则，无LLM调用，<1ms）

    识别单实体查询（"查XX公司"）vs 复杂查询（条件/比较/聚合/排序），
    让简单查询走暴力穷举通道，跳过昂贵的 LLM SPARQL 规划。

    Returns: "single_entity" | "complex_query"
    """
    # 规则1: 检测条件/比较/聚合/排序/分析关键词 → complex
    complex_patterns = [
        r'(哪些|什么|哪个|什么).{0,5}(企业|公司|产品|项目|客户)',  # "哪些企业..."
        r'(对比|比较|区别|diff|vs\.?\s)',                       # 对比
        r'(最多|最少|最高|最低|排名|top\s*\d|前\d)',           # 排序
        r'(平均|统计|汇总|总共|多少|数量|计|count)',           # 聚合
        r'(大于|小于|超过|不低于|高于|低于|以上)',              # 条件过滤
        r'(预测|分析|推荐|评估|建议|判断)',                    # 非实体查询
        r'(一下|情况|说明|介绍|怎么|如何|为什么)',              # 提问句式
        r'是.{0,10}(吗|[?？])',                                # "X是Y吗/?"
        r'.{0,5}(吗|呢)[?？]?$',                               # 末尾疑问词
    ]
    for pattern in complex_patterns:
        if re.search(pattern, question):
            logger.info(f"[FastPath] 检测到复杂查询模式: pattern={pattern}")
            return "complex_query"

    # 规则1.5: 检测日期/时间过滤条件 → complex
    # 包含"X月X日"、"X年X月"等日期模式的查询本质上是带时间过滤的复杂查询，
    # 不是简单实体查找。暴力穷举无法处理时间条件，必须走 LLM SPARQL 规划。
    # 例如: "6月27日比赛结果" → 应生成带日期 FILTER 的 SPARQL
    if re.search(r'\d{1,4}\s*[年月]\s*\d{0,2}\s*[日号]?', question):
        logger.info(f"[FastPath] 检测到日期/时间过滤模式，走复杂查询通道")
        return "complex_query"

    # 规则2: 检测是否包含具体中文专有名词 → single_entity
    # 必须带已知实体后缀（有限公司/科技/集团等）或长度≥4的连续中文
    _ENTITY_SUFFIX = r'(?:有限公司|股份有限公司|有限责任公司|集团|科技|银行|证券|保险|基金|实业|控股|建设|工程|医药|光电|数据|技术|智能)'
    potential_entities = re.findall(
        rf'[一-鿿\w]{{2,}}{_ENTITY_SUFFIX}',
        question
    )
    if not potential_entities:
        # 无明确后缀时，只有≥4字的连续中文片段才算候选实体
        potential_entities = re.findall(r'[一-鿿]{4,}', question)
    if potential_entities:
        # 过滤纯疑问词和非实体短语
        question_words = {'哪些', '什么', '哪个', '怎么', '如何', '为什么', '多少', '怎样',
                          '有没有', '是不是', '请问', '帮我', '查询', '我想', '介绍一下',
                          '是什么', '怎么样', '怎么办', '什么时候', '情况', '说明', '一下'}
        entities = [e for e in potential_entities if e not in question_words]
        if entities:
            logger.info(f"[FastPath] 检测到潜在实体名: {entities[:3]}")
            return "single_entity"

    # 规则3: 兜底 → complex_query
    logger.info("[FastPath] 未匹配到明确模式，走复杂查询通道")
    return "complex_query"


def _extract_entity_name(question: str) -> Optional[str]:
    """从问题中提取实体名（纯规则，无LLM调用）

    支持格式：
    - "查XX公司的情况" → "XX公司"
    - "云创科技股份有限公司有哪些营销机会" → "云创科技股份有限公司"
    - "帮我了解一下XX" → "XX"
    """
    # 去掉常见动词/疑问前缀
    cleaned = re.sub(
        r'^(请(?:你|您)?|帮我|查询|查一下|查|查看|获取|了解|'
        r'介绍一下|说说|讲讲|告诉我|想知道)',
        '', question
    ).strip()

    # 剥离日期/时间前缀，防止数字日期中的"月""日"与后续中文实体名合并
    # 例如: "6月27日比赛结果" → "比赛结果"（而非 "日比赛结果"）
    # 注意: 在 _classify_query_type 中已检测日期模式并路由到复杂查询，
    # 此处作为防御性兜底，避免日期被误当作实体名的一部分
    cleaned = re.sub(r'\d{1,4}\s*年\s*\d{1,2}\s*月\s*\d{1,2}\s*[日号]?', '', cleaned)
    cleaned = re.sub(r'\d{1,2}\s*月\s*\d{1,2}\s*[日号]?', '', cleaned)
    cleaned = re.sub(r'\d{1,2}\s*[月日号]', '', cleaned)
    cleaned = cleaned.strip()

    # 提取双引号/书名号内容
    quoted = re.findall(r'[""]([^""]{2,})[""]', cleaned)
    if not quoted:
        quoted = re.findall(r'[《]([^《》]{2,})[》]', cleaned)
    if quoted:
        logger.info(f"[FastPath] 从引号提取实体名: '{quoted[0]}'")
        return quoted[0]

    # 提取包含公司/集团等后缀的完整实体名
    full_entity = re.findall(
        r'[一-鿿\w]{2,}(?:有限公司|股份有限公司|有限责任公司|'
        r'集团|科技|银行|证券|保险|基金|实业|控股|建设|工程)',
        cleaned
    )
    if full_entity:
        # 取最长匹配
        best = max(full_entity, key=len)
        logger.info(f"[FastPath] 提取完整实体名: '{best}'")
        return best

    # 提取不含后缀但长度>=3的中文连续片段（排除疑问词和停用词）
    stop_words = {'哪些', '什么', '哪个', '怎么', '如何', '为什么', '多少', '怎样',
                  '有没有', '是不是', '请问', '帮我', '查询', '我想', '介绍一下',
                  '的情况', '的信息', '的详情', '的资料', '有哪些', '是什么', '怎么样'}
    segments = re.findall(r'[一-鿿]{3,}', cleaned)
    for seg in segments:
        seg_stripped = seg
        for sw in stop_words:
            seg_stripped = seg_stripped.replace(sw, '')
        if len(seg_stripped) >= 3:
            logger.info(f"[FastPath] 提取短实体名: '{seg_stripped}'")
            return seg_stripped

    return None


async def _execute_single_entity_bruteforce(
    client: ServerApiClient, instance_id: str,
    entity_name: str, schema: dict, max_depth: int = 5
) -> dict:
    """单实体暴力穷举策略：模拟 entity_full_profile 的行为

    1. 在所有字面量中搜索实体名 → 找到实体 IRI 列表
    2. 对每个匹配的实体，查询所有数据属性
    3. 沿有数据的对象属性递归展开（默认深度3，visited去重）

    返回格式与现有 query_results 兼容:
    {"query_results": [...], "total_bindings": N, "root_entities": [...]}
    """
    start_time = time.time()
    safe_name = entity_name.replace('\\', '\\\\').replace('"', '\\"')
    url_encoded = entity_name  # 兜底

    query_results = []
    visited_iris = set()
    total_bindings = 0
    root_entities = []

    # 过滤命名空间
    _META_NS = {
        "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
        "http://www.w3.org/2000/01/rdf-schema#",
        "http://www.w3.org/2002/07/owl#",
        "http://www.w3.org/2003/11/swrl#",
    }

    # Step 1: 搜索匹配的实体 IRI（支持 IRI 中原生中文 + URL 编码中文）
    find_iri_sparql = (
        "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n"
        "SELECT DISTINCT ?entity ?class ?label WHERE {\n"
        "  ?entity ?anyProp ?label .\n"
        "  FILTER(isLiteral(?label))\n"
        f"  FILTER(CONTAINS(?label, \"{safe_name}\"))\n"
        "  OPTIONAL { ?entity a ?class }\n"
        "  OPTIONAL { ?entity rdfs:label ?label }\n"
        "} LIMIT 10"
    )

    logger.info(f"[FastPath] Step 1: 搜索实体 IRI, entity='{entity_name}'")
    try:
        result = await client.execute_sparql(find_iri_sparql, instance_id=instance_id)
        data = result.get("data", result) if isinstance(result, dict) else result
        if isinstance(data, dict) and "data" in data:
            data = data["data"]
        bindings = data.get("bindings", data.get("results", [])) if isinstance(data, dict) else []
    except Exception as e:
        logger.warning(f"[FastPath] Step 1 失败: {e}")
        return {"query_results": [], "total_bindings": 0, "root_entities": []}

    if not bindings:
        # 尝试 URL 编码兜底
        try:
            from urllib.parse import quote
            url_encoded = quote(entity_name, safe='')
        except Exception:
            pass
        if url_encoded != safe_name:
            find_iri_sparql2 = (
                "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n"
                "SELECT DISTINCT ?entity ?class ?label WHERE {\n"
                "  ?entity ?anyProp ?label .\n"
                "  FILTER(isLiteral(?label))\n"
                f"  FILTER(CONTAINS(STR(?entity), \"{url_encoded}\") || "
                f"CONTAINS(?label, \"{safe_name}\"))\n"
                "  OPTIONAL { ?entity a ?class }\n"
                "  OPTIONAL { ?entity rdfs:label ?label }\n"
                "} LIMIT 10"
            )
            try:
                result = await client.execute_sparql(find_iri_sparql2, instance_id=instance_id)
                data = result.get("data", result) if isinstance(result, dict) else result
                if isinstance(data, dict) and "data" in data:
                    data = data["data"]
                bindings = data.get("bindings", data.get("results", [])) if isinstance(data, dict) else []
            except Exception:
                pass

    if not bindings:
        logger.info(f"[FastPath] 未找到匹配实体 '{entity_name}'")
        duration_ms = int((time.time() - start_time) * 1000)
        return {"query_results": [], "total_bindings": 0, "root_entities": [], "duration_ms": duration_ms}

    logger.info(f"[FastPath] Step 1 完成: 找到 {len(bindings)} 个匹配实体")

    # 获取有数据的对象属性列表（用于递归展开）
    obj_props_with_data = schema.get("tdb2_obj_props_with_data", [])
    if not obj_props_with_data:
        obj_props_with_data = list(schema.get("tdb2_actual_predicates", []))
    obj_props_set = set(obj_props_with_data)

    # 过滤元数据属性
    _META_PROPS = {
        "http://www.w3.org/1999/02/22-rdf-syntax-ns#type",
        "http://www.w3.org/2000/01/rdf-schema#label",
        "http://www.w3.org/2000/01/rdf-schema#comment",
    }

    async def expand_entity(iri: str, label: str, class_iri: str, depth: int) -> dict:
        """递归展开单个实体"""
        nonlocal total_bindings
        if depth > max_depth or iri in visited_iris:
            return {"iri": iri, "label": label, "depth": depth, "skipped": True}
        visited_iris.add(iri)

        # Step 2: 获取该实体的所有属性
        props_sparql = (
            "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n"
            "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n"
            f"SELECT ?prop ?propLabel ?value ?valueLabel WHERE {{\n"
            f"  <{iri}> ?prop ?value .\n"
            f"  OPTIONAL {{ ?prop rdfs:label ?propLabel }}\n"
            f"  OPTIONAL {{ ?value rdfs:label ?valueLabel }}\n"
            f"}} LIMIT 200"
        )

        try:
            result = await client.execute_sparql(props_sparql, instance_id=instance_id)
            data = result.get("data", result) if isinstance(result, dict) else result
            if isinstance(data, dict) and "data" in data:
                data = data["data"]
            prop_bindings = data.get("bindings", data.get("results", [])) if isinstance(data, dict) else []
        except Exception as e:
            logger.warning(f"[FastPath] 获取属性失败 iri={iri}: {e}")
            return {"iri": iri, "label": label, "depth": depth, "error": str(e)}

        # 分类属性：数据属性 vs 对象属性
        datatype_props = {}  # propLabel → [values]
        object_props = []    # [(propIri, propLabel, targetIri, targetLabel)]

        for b in prop_bindings:
            if not isinstance(b, dict):
                continue
            prop_iri = b.get("prop", {}).get("value", "") if isinstance(b.get("prop"), dict) else str(b.get("prop", ""))
            val = b.get("value", {})
            val_type = val.get("type", "") if isinstance(val, dict) else ""
            val_value = val.get("value", "") if isinstance(val, dict) else str(val)
            val_is_iri = (val_type == "uri"
                          or (isinstance(val, dict) and val.get("type") == "uri")
                          or (isinstance(val_value, str) and val_value.startswith("http://"))
                          or (isinstance(val_value, str) and val_value.startswith("https://")))

            prop_local = prop_iri.rsplit("#", 1)[-1] if "#" in prop_iri else prop_iri.rsplit("/", 1)[-1]
            prop_label = b.get("propLabel", {})
            if isinstance(prop_label, dict):
                prop_label = prop_label.get("value", prop_local)
            else:
                prop_label = prop_local

            if prop_iri in _META_PROPS:
                continue
            if prop_iri.startswith("http://www.w3.org/"):
                continue

            if val_is_iri and val_value:
                # 对象属性
                target_label = b.get("valueLabel", {})
                if isinstance(target_label, dict):
                    target_label = target_label.get("value", "")
                else:
                    target_label = ""
                if not target_label:
                    target_label = val_value.rsplit("#", 1)[-1] if "#" in val_value else val_value.rsplit("/", 1)[-1]
                object_props.append((prop_iri, prop_label, val_value, target_label))
            elif val_value:
                # 数据属性
                if prop_label not in datatype_props:
                    datatype_props[prop_label] = []
                if val_value not in datatype_props[prop_label]:
                    datatype_props[prop_label].append(val_value)

        entity_info = {
            "iri": iri,
            "label": label,
            "class": class_iri,
            "depth": depth,
            "datatype_props": datatype_props,
            "object_props": object_props,
        }

        # 将数据属性格式化为 bindings 风格（与现有 query_results 兼容）
        step_bindings = []
        for prop_label, values in datatype_props.items():
            for v in values[:3]:  # 每个属性最多3个值
                step_bindings.append({
                    "property": {"type": "literal", "value": prop_label},
                    "value": {"type": "literal", "value": v},
                })
        if step_bindings:
            total_bindings += 1  # 每个实体算1条
            query_results.append({
                "step": len(query_results) + 1,
                "description": f"实体: {label} (depth={depth})",
                "sparql": props_sparql,
                "purpose": "complementary_query",
                "success": True,
                "result_count": len(step_bindings),
                "results": step_bindings,
                "_entity_info": entity_info,
                "_depth": depth,
            })

        # Step 3: 递归展开对象属性（仅展开有 TDB2 数据的属性）
        children = []
        if depth < max_depth:
            for prop_iri, prop_label, target_iri, target_label in object_props:
                if prop_iri not in obj_props_set:
                    continue  # 跳过无实例数据的对象属性
                if target_iri in visited_iris:
                    continue
                if any(target_iri.startswith(ns) for ns in _META_NS):
                    continue

                # 获取目标实体的类型
                target_class = ""
                try:
                    type_sparql = (
                        f"SELECT ?class WHERE {{ <{target_iri}> a ?class }} LIMIT 1"
                    )
                    type_result = await client.execute_sparql(type_sparql, instance_id=instance_id)
                    tdata = type_result.get("data", type_result) if isinstance(type_result, dict) else {}
                    if isinstance(tdata, dict) and "data" in tdata:
                        tdata = tdata["data"]
                    tbindings = tdata.get("bindings", tdata.get("results", [])) if isinstance(tdata, dict) else []
                    if tbindings:
                        target_class = tbindings[0].get("class", {}).get("value", "") if isinstance(tbindings[0].get("class"), dict) else str(tbindings[0].get("class", ""))
                except Exception:
                    pass

                child = await expand_entity(target_iri, target_label, target_class, depth + 1)
                if not child.get("skipped"):
                    children.append({
                        "prop_iri": prop_iri,
                        "prop_label": prop_label,
                        "target": child,
                    })

        entity_info["children"] = children
        return entity_info

    # 对每个找到的根实体执行展开
    for b in bindings:
        if not isinstance(b, dict):
            continue
        iri = b.get("entity", {}).get("value", "") if isinstance(b.get("entity"), dict) else str(b.get("entity", ""))
        label = b.get("label", {})
        if isinstance(label, dict):
            label = label.get("value", "")
        else:
            label = str(label) if label else ""
        if not label:
            label = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
        class_iri = b.get("class", {})
        if isinstance(class_iri, dict):
            class_iri = class_iri.get("value", "")
        else:
            class_iri = str(class_iri) if class_iri else ""

        if iri in visited_iris:
            continue
        if any(iri.startswith(ns) for ns in _META_NS):
            continue

        root = await expand_entity(iri, label, class_iri, 0)
        root_entities.append(root)

    duration_ms = int((time.time() - start_time) * 1000)
    logger.info(
        f"[FastPath] 暴力穷举完成: {len(root_entities)} 个根实体, "
        f"{len(query_results)} 个步骤, {total_bindings} 条结果, {duration_ms}ms"
    )
    return {
        "query_results": query_results,
        "total_bindings": total_bindings,
        "root_entities": root_entities,
        "duration_ms": duration_ms,
    }


async def _agent_intent_and_plan(
    question: str, schema: dict, chat_history: list, llm_params: dict,
    expanded_classes_context: str = None,
) -> tuple:
    """意图识别+任务规划合并为单次 LLM 调用，使用 KBQA_INTENT_PLAN_PROMPT 一步完成。

    相比拆分两次调用，合并后可减少一次网络往返和模型推理，大幅缩短响应时间。
    意图识别/概念解释等非 SPARQL 意图无需完整 schema 规划，但合并调用避免了串行等待。
    """
    start_time = time.time()

    # 裁剪 Schema 并格式化
    trimmed_schema = _trim_schema_by_relevance(schema, question)
    ontology_summary = _format_ontology_summary(trimmed_schema)
    schema_text = _format_ontology_schema(trimmed_schema)
    history_text = _format_chat_history(chat_history)

    logger.info(
        f"[Agent] Schema规模: 类={len(trimmed_schema.get('classes', []))}, "
        f"对象属性={len(trimmed_schema.get('objectProperties', []))}, "
        f"数据属性={len(trimmed_schema.get('datatypeProperties', []))}, "
        f"TDB2类={len(trimmed_schema.get('tdb2_actual_classes', []))}, "
        f"TDB2属性={len(trimmed_schema.get('tdb2_actual_predicates', []))}"
    )

    # 单次 LLM 调用：意图识别 + SPARQL 规划一步完成
    combined_prompt = KBQA_INTENT_PLAN_PROMPT.format(
        ontology_summary=ontology_summary,
        ontology_schema=schema_text,
        chat_history=history_text,
        user_input=question,
        expanded_classes=expanded_classes_context or "",
    )
    if expanded_classes_context:
        logger.info(f"[Agent] 意图+规划合并 prompt (含预计算图展开) 大小: {len(combined_prompt)} 字符")
    else:
        logger.info(f"[Agent] 意图+规划合并 prompt 大小: {len(combined_prompt)} 字符")

    try:
        combined_result = await _call_llm_json(
            llm_params, prompt=combined_prompt, timeout=180
        )
    except Exception as e:
        logger.warning(f"[Agent] 意图+规划LLM调用超时或失败: {e}，降级为关键词匹配")
        combined_result = {}

    intent = combined_result.get("intent", "general_chat")
    confidence = combined_result.get("confidence", 0.3)
    reasoning = combined_result.get("reasoning", "LLM调用失败，使用关键词匹配降级")
    rewritten = combined_result.get("rewritten_question", question)

    # 意图二次校验：当LLM误判为 general_chat 但问题涉及本体领域时，修正为 sparql_query
    if intent == "general_chat":
        corrected = _check_intent_relevance(question, schema)
        if corrected:
            intent = "sparql_query"
            confidence = max(confidence, 0.7)
            reasoning = f"[自动修正] LLM判断为general_chat，但问题涉及本体领域({corrected})，修正为sparql_query"
            rewritten = rewritten or question
            logger.info(f"[Agent] 意图自动修正: general_chat -> sparql_query (匹配: {corrected})")

    intent_result = {
        "intent": intent,
        "confidence": confidence,
        "rewritten_question": rewritten or question,
    }

    # 提取规划结果（合并调用中已包含）
    if intent in ("concept_explain", "structure_analysis", "general_chat", "knowledge_update"):
        plan = {
            "plan": intent,
            "steps": [],
            "explanation": combined_result.get("explanation", ""),
            "ontology_schema": schema_text,
        }
    else:
        steps = combined_result.get("steps", [])
        plan_explanation = combined_result.get("explanation", "")

        # 若 steps 为空，检查 TDB2 数据匹配情况以生成有意义的兜底说明
        if not steps:
            tdb2_classes = trimmed_schema.get("tdb2_actual_classes", [])
            tdb2_biz_classes = [c for c in tdb2_classes
                               if "owl" not in c.lower() and "rdfs" not in c.lower()
                               and "Resource" not in c and "swrl" not in c.lower()]
            tdb2_biz_locals = set()
            for c in tdb2_biz_classes:
                local = c.rsplit("#", 1)[-1] if "#" in c else c.rsplit("/", 1)[-1]
                tdb2_biz_locals.add(local.lower())
            if tdb2_biz_locals and not plan_explanation:
                plan_explanation = f"知识图谱中仅有{', '.join(sorted(tdb2_biz_locals))}实例，将通过兜底浏览查询"

        plan = {
            "plan": combined_result.get("plan", "multi_step"),
            "strategy": combined_result.get("strategy", "progressive"),
            "steps": steps,
            "explanation": plan_explanation,
        }

    duration_ms = int((time.time() - start_time) * 1000)
    logger.info(
        f"[Agent] 意图+规划(合并): intent={intent}, plan={plan.get('plan')}, "
        f"steps={len(plan.get('steps', []))}, 耗时={duration_ms}ms"
    )
    return intent_result, plan


async def _run_graph_expansion(
    client, instance_id, schema, actual_preds, seed_bindings, plan_step_count,
    max_hops: int = 5
):
    """图谱 BFS 扩展：从种子实体沿有数据的关系边逐跳遍历，发现关联实体。

    4 层防爆：边过滤(VALUES限定) → 出边计数(非叶节点) → visited去重 → 硬顶 max_hops 跳
    （默认 5，可经系统配置 agent.chat.graph-max-hops 调至最多 10）
    返回 (expansion_bindings, total_count, query_results_entry, sse_events)
    """
    TOP_K_PER_HOP = 5
    _META_NS = {
        "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
        "http://www.w3.org/2000/01/rdf-schema#",
        "http://www.w3.org/2002/07/owl#",
        "http://www.w3.org/2003/11/swrl#",
    }

    obj_props_with_data = schema.get("tdb2_obj_props_with_data", [])
    if not obj_props_with_data:
        obj_props_with_data = list(actual_preds)
    edge_props = obj_props_with_data[:60] if len(obj_props_with_data) > 60 else obj_props_with_data
    edge_values = " ".join(f"<{p}>" for p in edge_props)

    seed_uris = []
    visited_uris = set()
    for b in seed_bindings:
        if not isinstance(b, dict):
            continue
        inst = b.get("instance", {})
        if isinstance(inst, dict):
            uri = inst.get("value", "")
        else:
            uri = str(inst) if inst else ""
        if uri and uri not in visited_uris and not any(uri.startswith(ns) for ns in _META_NS):
            seed_uris.append(uri)
            visited_uris.add(uri)
            if len(seed_uris) >= TOP_K_PER_HOP:
                break

    if not seed_uris:
        return [], 0, None, []

    total_expand_count = 0
    all_expansion_bindings = []
    current_seeds = seed_uris
    hop = 0
    sse_events = []

    async def _expand_one_hop(source_uris, max_results):
        if not source_uris:
            return [], 0, []
        seed_vals = " ".join(f"<{u}>" for u in source_uris)
        sparql = (
            f"PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n"
            f"SELECT DISTINCT ?seed ?linkProp ?neighbor "
            f"?neighborClass ?neighborLabel WHERE {{\n"
            f"  VALUES ?seed {{ {seed_vals} }}\n"
            f"  VALUES ?linkProp {{ {edge_values} }}\n"
            f"  ?seed ?linkProp ?neighbor .\n"
            f"  FILTER(isIRI(?neighbor))\n"
            f"  FILTER(?neighbor != ?seed)\n"
            f"  OPTIONAL {{ ?neighbor a ?neighborClass }}\n"
            f"  OPTIONAL {{ ?neighbor ?np ?neighborLabel . FILTER(isLiteral(?neighborLabel)) }}\n"
            f"}} LIMIT {max_results}"
        )
        r = await client.execute_sparql(sparql, instance_id=instance_id)
        d = r.get("data", r) if isinstance(r, dict) else {}
        if isinstance(d, dict) and "data" in d:
            d = d["data"]
        bindings = d.get("bindings", d.get("results", [])) if isinstance(d, dict) else []
        cnt = len(bindings) if isinstance(bindings, list) else 0
        new_uris = []
        for b in bindings:
            if not isinstance(b, dict):
                continue
            nbr = b.get("neighbor", {})
            if isinstance(nbr, dict):
                nb = nbr.get("value", "")
            else:
                nb = str(nbr) if nbr else ""
            if nb and nb not in visited_uris and not any(nb.startswith(ns) for ns in _META_NS):
                if nb not in new_uris:
                    new_uris.append(nb)
        return bindings, cnt, new_uris

    async def _check_outgoing_edges(uris):
        if not uris:
            return {}
        uri_vals = " ".join(f"<{u}>" for u in uris[:20])
        check_sparql = (
            f"SELECT ?uri (COUNT(DISTINCT ?target) AS ?outCount) WHERE {{\n"
            f"  VALUES ?uri {{ {uri_vals} }}\n"
            f"  VALUES ?linkProp {{ {edge_values} }}\n"
            f"  ?uri ?linkProp ?target .\n"
            f"  FILTER(isIRI(?target))\n"
            f"  FILTER(?target != ?uri)\n"
            f"}} GROUP BY ?uri LIMIT 100"
        )
        try:
            cr = await client.execute_sparql(check_sparql, instance_id=instance_id)
            cd = cr.get("data", cr) if isinstance(cr, dict) else {}
            if isinstance(cd, dict) and "data" in cd:
                cd = cd["data"]
            cb = cd.get("bindings", cd.get("results", [])) if isinstance(cd, dict) else []
            scores = {}
            for row in cb:
                if not isinstance(row, dict):
                    continue
                u_val = row.get("uri", {})
                u = u_val.get("value", "") if isinstance(u_val, dict) else str(u_val) if u_val else ""
                oc_val = row.get("outCount", {})
                c = int(oc_val.get("value", 0)) if isinstance(oc_val, dict) else int(oc_val) if oc_val else 0
                if u:
                    scores[u] = c
            return scores
        except Exception:
            return {}

    while current_seeds and hop < max_hops:
        hop += 1
        hop_limits = {1: 80, 2: 50, 3: 30, 4: 20, 5: 10}
        limit = hop_limits.get(hop, 10)  # 第 6~10 跳统一收敛到 10，防深层扩散爆结果
        sse_events.append({
            "type": "step", "step": "graph_expand",
            "message": f"正在沿本体关系链扩展（{hop}跳）{len(current_seeds)} 个种子..."
        })
        hop_bindings, hop_count, new_uris = await _expand_one_hop(current_seeds, max_results=limit)
        if hop_bindings:
            all_expansion_bindings.extend(hop_bindings)
        total_expand_count += hop_count
        logger.info(
            f"[Agent] 图谱扩展第{hop}跳: {len(current_seeds)}种子 → "
            f"{hop_count}条边, {len(new_uris)}个新实体"
        )
        if new_uris:
            visited_uris.update(new_uris)
            out_scores = await _check_outgoing_edges(new_uris)
            non_leaf = [(u, out_scores.get(u, 0)) for u in new_uris if out_scores.get(u, 0) > 0]
            non_leaf.sort(key=lambda x: x[1], reverse=True)
            current_seeds = [u for u, _ in non_leaf[:TOP_K_PER_HOP]]
            if not current_seeds:
                logger.info(f"[Agent] 图谱扩展终止: 第{hop}跳后所有新实体为叶节点")
                break
            logger.info(f"[Agent] 第{hop}跳: {len(new_uris)}新实体 → {len(non_leaf)}非叶节点, 取top{len(current_seeds)}继续")
        else:
            break

    entry = None
    if total_expand_count > 0:
        entry = {
            "step": plan_step_count + 2,
            "description": f"图谱关系扩展查询（{hop}跳, 共{total_expand_count}条）",
            "sparql": f"(graph expansion, {hop}-hop)",
            "purpose": "graph_expansion",
            "success": True, "result_count": total_expand_count,
            "results": all_expansion_bindings,
            "seed_uris": seed_uris,
        }
        logger.info(f"[Agent] 图谱扩展完成: {hop}跳共 {total_expand_count} 条关联结果")
    else:
        logger.info(f"[Agent] 图谱扩展: 种子实体无关联关系")

    return all_expansion_bindings, total_expand_count, entry, sse_events


def _build_class_labels_from_schema(schema: dict) -> dict[str, str]:
    """从 DB schema 构建 IRI 归一化 → 中文标签映射。

    DB schema 的 iri 可能是短格式（:StationMonthly）或完整 IRI，
    但 graph 的 nodes 使用完整 IRI。因此用 localName 作为桥接键，
    同时返回 (localName → label) 映射供 graph 节点匹配使用。
    """
    labels_by_localname: dict[str, str] = {}
    labels_by_iri: dict[str, str] = {}
    for c in schema.get("classes", []):
        iri = (c.get("iri") or "").strip()
        label = (c.get("label") or "").strip()
        if not iri or not label:
            continue
        labels_by_iri[iri] = label
        # 提取 localName（兼容 :ShortForm 和完整 IRI）
        if "#" in iri:
            local = iri.rsplit("#", 1)[-1]
        elif "/" in iri:
            local = iri.rsplit("/", 1)[-1]
        else:
            # 短格式如 :StationMonthly，去掉冒号
            local = iri.lstrip(":")
        if local:
            labels_by_localname[local.lower()] = label
    # 返回 dict 同时支持两种查询方式
    return {"_by_iri": labels_by_iri, "_by_localname": labels_by_localname}


def _inject_labels_into_graph_nodes(graph_data: dict, schema: dict) -> dict[str, str]:
    """将 DB schema 的中文标签注入 graph 节点的 _label 字段，
    并返回 (iri → label) 映射供 match_classes_from_question 使用。

    通过 localName 匹配（不依赖 IRI 格式一致性）。
    """
    labels_info = _build_class_labels_from_schema(schema)
    labels_by_localname = labels_info["_by_localname"]
    labels_by_iri = labels_info["_by_iri"]

    for node in graph_data.get("nodes", []):
        iri = node.get("iri", "")
        local = (node.get("localName") or "").lower()

        # 优先通过 IRI 直接匹配
        label = labels_by_iri.get(iri, "")
        # fallback: 通过 localName 匹配
        if not label and local:
            label = labels_by_localname.get(local, "")
        if label:
            node["_label"] = label

    return labels_by_iri


def _extract_rdf_type_from_sparql(sparql: str) -> set:
    """从 SPARQL 中提取所有 rdf:type / a 指定的目标类 IRI（返回完整 IRI）。
    用于在执行引擎中基于客观事实（是否查询同一类）而非 LLM 的 purpose 标记来决定 skip，
    以及在图展开后检查 LLM #1 的覆盖度。

    匹配模式（按优先级）：
    1. ?x a <IRI> .              — 完整 IRI 形式
    2. ?x rdf:type <IRI> .       — 完整 IRI 形式
    3. ?x a prefix:LocalName .   — 前缀形式（需解析 PREFIX 声明）
    4. VALUES ?class { <IRI1> <IRI2> }
    """
    import re as _re
    types = set()

    # 先提取 PREFIX 声明，构建前缀→命名空间映射
    prefix_map = {}
    for m in _re.finditer(r'PREFIX\s+(\w+):\s*<([^>]+)>', sparql, _re.IGNORECASE):
        prefix_map[m.group(1)] = m.group(2)

    # 模式1+2: 匹配 a/rdf:type 后面的完整 IRI <...>
    for m in _re.finditer(r'(?:a|rdf:type)\s+<([^>]+)>', sparql, _re.IGNORECASE):
        types.add(m.group(1))

    # 模式3: 匹配 a prefix:LocalName 前缀形式，解析为完整 IRI
    for m in _re.finditer(r'(?:a|rdf:type)\s+(\w+):(\w+)', sparql, _re.IGNORECASE):
        pfx = m.group(1)
        local = m.group(2)
        ns = prefix_map.get(pfx, "")
        if ns:
            # 处理命名空间末尾的 # 或 /
            if ns.endswith("#") or ns.endswith("/"):
                types.add(f"{ns}{local}")
            else:
                types.add(f"{ns}#{local}")

    # 模式4: 匹配 VALUES ?class { <IRI1> <IRI2> ... }
    for m in _re.finditer(r'VALUES\s+\?\w+\s*\{([^}]+)\}', sparql, _re.IGNORECASE):
        for iri_m in _re.finditer(r'<([^>]+)>', m.group(1)):
            types.add(iri_m.group(1))

    return types


async def _agent_execute_queries(
    client: ServerApiClient, instance_id: str, plan: dict, schema: dict = None
) -> list:
    """Step 3: 执行 SPARQL 查询

    Skip 逻辑（已增强）：
    1. purpose 为 relaxed_match/fallback_browse 且前面已有结果 → 检查是否同类查询
    2. ★ 新增防御：如果当前步骤的 rdf:type 目标类与之前完全不同 → 即使 purpose 是 relaxed 也执行
    3. complementary_query 始终执行
    """
    results = []
    steps = plan.get("steps", [])
    total_bindings = 0
    prev_target_classes = set()

    for i, step in enumerate(steps):
        sparql = step.get("sparql", "")
        description = step.get("description", f"步骤{i+1}")
        if not sparql:
            continue

        # 确定是否跳过
        purpose = step.get("purpose", "")
        _SKIPPABLE_PURPOSES = {"relaxed_match", "fallback_browse"}
        if total_bindings > 0 and purpose in _SKIPPABLE_PURPOSES:
            # ★ 防御检查：如果当前查询的目标类与之前完全不同，说明是互补查询而非渐进放宽
            current_classes = _extract_rdf_type_from_sparql(sparql)
            if current_classes and not current_classes.issubset(prev_target_classes):
                logger.info(
                    f"[Agent] 防御执行 step {i+1}: 查询了新类 {current_classes}，"
                    f"之前查过 {prev_target_classes}，不跳过（LLM 可能误标为 {purpose}）"
                )
            else:
                logger.info(
                    f"[Agent] 跳过查询 {i+1}（渐进放宽: 已有 {total_bindings} 条结果，"
                    f"同类查询 {current_classes or '无类型信息'}）: {description}"
                )
                continue

        logger.info(f"[Agent] 执行查询 {i+1}/{len(steps)}: {description}")
        try:
            # 自动修正 SPARQL 中的中文label/缩写name → 正确IRI
            sparql = _fix_sparql_with_schema(sparql, schema)
            sparql = _strip_forbidden_object_properties(sparql, schema)
            # NeSyS 快速验证 (best effort)
            try:
                verify_resp = await client.verify_sparql(sparql, instance_id=instance_id)
                verify_data = verify_resp.get("data", verify_resp) if isinstance(verify_resp, dict) else {}
                if isinstance(verify_data, dict) and verify_data.get("errors"):
                    logger.warning(f"[NeSyS] SPARQL有{len(verify_data['errors'])}个语义错误，继续执行")
            except Exception:
                pass
            query_result = await client.execute_sparql(sparql, instance_id=instance_id)
            data = query_result.get("data", query_result) if isinstance(query_result, dict) else query_result
            # 兼容 Result<T> 包装
            if isinstance(data, dict) and "data" in data:
                data = data["data"]
            bindings = data.get("bindings", data.get("results", [])) if isinstance(data, dict) else []
            count = len(bindings) if isinstance(bindings, list) else 0
            total_bindings += count

            step_result = {
                "step": i + 1,
                "description": description,
                "sparql": sparql,
                "purpose": step.get("purpose", ""),
                "success": True,
                "result_count": count,
                "results": bindings if isinstance(bindings, list) else [],
            }
        except Exception as e:
            logger.warning(f"[Agent] 查询失败: {description}, error={e}")
            step_result = {
                "step": i + 1,
                "description": description,
                "sparql": sparql,
                "purpose": step.get("purpose", ""),
                "success": False,
                "error": str(e),
                "results": [],
            }
        # 记录本步骤查询的目标类（用于后续 skip 防御）
        executed_classes = _extract_rdf_type_from_sparql(sparql)
        prev_target_classes.update(executed_classes)

        results.append(step_result)

    logger.info(f"[Agent] 查询执行完成: 共 {total_bindings} 条结果, 执行了 {len(results)} 步")
    return results


async def _call_llm_json(llm_params: dict, prompt: str = None, messages: list = None, temperature: float = None, timeout: int = 21600) -> dict:
    """调用 LLM 并解析 JSON 返回"""
    start_time = time.time()
    model = llm_params.get("model", "unknown")

    import re as _re
    text = await _call_llm_chat(llm_params, prompt=prompt, messages=messages, temperature=temperature, timeout=timeout)
    if not text:
        logger.warning(f"[Agent] LLM返回空内容, model={llm_params.get('model')}")
        return {}
    # 处理 deepseek-reasoner 等推理模型的 <think/> 标签输出
    # 推理模型可能输出 <think reasoning_content>...</think\n>实际JSON
    think_pattern = _re.compile(r'<think[^>]*>[\s\S]*?</think\s*>', _re.IGNORECASE)
    text_cleaned = think_pattern.sub('', text).strip()
    if text_cleaned:
        text = text_cleaned
    # 尝试直接解析
    try:
        result = json.loads(text)
        duration_ms = int((time.time() - start_time) * 1000)
        logger.info(f"[Agent] LLM JSON解析成功, model={model}, 耗时={duration_ms}ms")
        return result
    except (json.JSONDecodeError, ValueError):
        pass
    # 尝试提取 markdown 代码块中的 JSON
    m = _re.search(r'```(?:json)?\s*([\s\S]*?)```', text)
    if m:
        try:
            result = json.loads(m.group(1).strip())
            duration_ms = int((time.time() - start_time) * 1000)
            logger.info(f"[Agent] LLM JSON解析成功(从代码块), model={model}, 耗时={duration_ms}ms")
            return result
        except (json.JSONDecodeError, ValueError):
            pass
    # 尝试提取文本中最后一个完整的 JSON 对象 {...}
    brace_count = 0
    last_start = -1
    for i, ch in enumerate(text):
        if ch == '{':
            if brace_count == 0:
                last_start = i
            brace_count += 1
        elif ch == '}':
            brace_count -= 1
            if brace_count == 0 and last_start >= 0:
                candidate = text[last_start:i+1]
                try:
                    result = json.loads(candidate)
                    duration_ms = int((time.time() - start_time) * 1000)
                    logger.info(f"[Agent] LLM JSON解析成功(提取对象), model={model}, 耗时={duration_ms}ms")
                    return result
                except (json.JSONDecodeError, ValueError):
                    last_start = -1
    duration_ms = int((time.time() - start_time) * 1000)
    logger.warning(f"[Agent] LLM JSON解析失败, model={llm_params.get('model')}, text[:200]={text[:200]}, 耗时={duration_ms}ms")
    return {}


async def _call_llm_chat(llm_params: dict, prompt: str = None, messages: list = None, temperature: float = None, max_tokens: int = None, timeout: int = 21600) -> str:
    """调用 LLM 非流式接口，temperature 和 max_tokens 优先使用 llm_params 中的值（即模型管理页面配置的值）"""
    start_time = time.time()
    model = llm_params.get("model", "unknown")

    # temperature 优先级：调用方显式传入 > llm_params 中的值（模型管理页面配置） > 默认 0.7
    effective_temperature = temperature if temperature is not None else llm_params.get("temperature") or 0.7
    # max_tokens 优先级：调用方显式传入 > llm_params 中的值（模型管理页面配置） > 不传（由模型自行决定）
    effective_max_tokens = max_tokens or llm_params.get("max_tokens")
    if messages is None:
        messages = [{"role": "user", "content": prompt or ""}]
    kwargs = {
        "model": llm_params["model"],
        "messages": messages,
        "temperature": effective_temperature,
        "timeout": timeout,
    }
    if effective_max_tokens:
        kwargs["max_tokens"] = effective_max_tokens
    if llm_params.get("api_key"):
        kwargs["api_key"] = llm_params["api_key"]
    if llm_params.get("api_base"):
        kwargs["api_base"] = llm_params["api_base"]
    if llm_params.get("auth_scheme"):
        kwargs["auth_scheme"] = llm_params["auth_scheme"]
    kwargs["ssl_verify"] = llm_params.get("ssl_verify", True)
    # 思考开关/强度：按供应商最新能力分流（compat 层自动平铺进请求体）
    kwargs.update(_build_thinking_kwargs(llm_params.get("provider_type"),
                                         llm_params.get("thinking_enabled"),
                                         llm_params.get("reasoning_effort")))
    max_retries = 2
    last_error = None
    for attempt in range(max_retries + 1):
        try:
            response = await litellm.acompletion(**kwargs)
            content = response.choices[0].message.content or ""
            duration_ms = int((time.time() - start_time) * 1000)
            logger.info(f"[Agent] LLM调用成功, model={model}, 返回{len(content)}字符, 耗时={duration_ms}ms")
            return content
        except litellm.BadRequestError as e:
            # 如果 litellm 不认识 provider 前缀（如 zhipu/），自动改用 openai/ 前缀重试
            if "NOT provided" in str(e) and llm_params.get("api_base"):
                model_id = kwargs["model"].split("/", 1)[-1] if "/" in kwargs["model"] else kwargs["model"]
                fallback_model = f"openai/{model_id}"
                logger.warning(f"[Agent] litellm 不支持 {kwargs['model']}，自动降级为 {fallback_model} (api_base={llm_params.get('api_base')})")
                kwargs["model"] = fallback_model
                response = await litellm.acompletion(**kwargs)
                content = response.choices[0].message.content or ""
                duration_ms = int((time.time() - start_time) * 1000)
                logger.info(f"[Agent] LLM调用成功(fallback), model={fallback_model}, 返回{len(content)}字符, 耗时={duration_ms}ms")
                return content
            duration_ms = int((time.time() - start_time) * 1000)
            logger.error(f"[Agent] LLM调用失败, model={model}, error={e}, 耗时={duration_ms}ms")
            raise
        except openai.APIConnectionError as e:
            last_error = e
            if attempt < max_retries:
                wait_s = 1.5 * (attempt + 1)
                logger.warning(f"[Agent] LLM连接错误(尝试{attempt+1}/{max_retries+1})，{wait_s:.1f}s后重试: {e}")
                await asyncio.sleep(wait_s)
            else:
                duration_ms = int((time.time() - start_time) * 1000)
                logger.error(f"[Agent] LLM连接错误，已重试{max_retries}次仍失败, model={model}, 耗时={duration_ms}ms")
                raise
        except Exception as e:
            error_msg = str(e).lower()
            if any(kw in error_msg for kw in ("network", "connection", "timeout", "connect", "eof", "reset", "remote disconnect")):
                last_error = e
                if attempt < max_retries:
                    wait_s = 1.5 * (attempt + 1)
                    logger.warning(f"[Agent] LLM网络错误(尝试{attempt+1}/{max_retries+1})，{wait_s:.1f}s后重试: {e}")
                    await asyncio.sleep(wait_s)
                else:
                    duration_ms = int((time.time() - start_time) * 1000)
                    logger.error(f"[Agent] LLM网络错误，已重试{max_retries}次仍失败, model={model}, 耗时={duration_ms}ms")
                    raise
            else:
                raise


async def _call_llm_stream(llm_params: dict, messages: list = None, prompt: str = None,
                            temperature: float = None, max_tokens: int = None):
    """调用 LLM 流式接口，temperature 和 max_tokens 优先使用 llm_params 中的值（即模型管理页面配置的值）"""
    # temperature 优先级：调用方显式传入 > llm_params 中的值（模型管理页面配置） > 默认 0.7
    effective_temperature = temperature if temperature is not None else llm_params.get("temperature") or 0.7
    # max_tokens 优先级：调用方显式传入 > llm_params 中的值（模型管理页面配置） > 不传（由模型自行决定）
    effective_max_tokens = max_tokens or llm_params.get("max_tokens")
    if messages is None:
        messages = [{"role": "user", "content": prompt or ""}]
    kwargs = {
        "model": llm_params["model"],
        "messages": messages,
        "temperature": effective_temperature,
        "timeout": 21600,
        "stream": True,
    }
    if effective_max_tokens:
        kwargs["max_tokens"] = effective_max_tokens
    if llm_params.get("api_key"):
        kwargs["api_key"] = llm_params["api_key"]
    if llm_params.get("api_base"):
        kwargs["api_base"] = llm_params["api_base"]
    if llm_params.get("auth_scheme"):
        kwargs["auth_scheme"] = llm_params["auth_scheme"]
    kwargs["ssl_verify"] = llm_params.get("ssl_verify", True)
    # 思考开关/强度：按供应商最新能力分流（compat 层自动平铺进请求体）
    kwargs.update(_build_thinking_kwargs(llm_params.get("provider_type"),
                                         llm_params.get("thinking_enabled"),
                                         llm_params.get("reasoning_effort")))

    # 如果 litellm 不认识 provider 前缀（如 zhipu/），自动改用 openai/ 前缀
    model_to_use = kwargs["model"]
    need_fallback = False
    max_retries = 2
    last_error = None
    for attempt in range(max_retries + 1):
        try:
            response = await litellm.acompletion(**kwargs)
            break
        except litellm.BadRequestError as e:
            if "NOT provided" in str(e) and llm_params.get("api_base"):
                model_id = kwargs["model"].split("/", 1)[-1] if "/" in kwargs["model"] else kwargs["model"]
                fallback_model = f"openai/{model_id}"
                logger.warning(f"[Agent] litellm 不支持 {kwargs['model']}，自动降级为 {fallback_model} (api_base={llm_params.get('api_base')})")
                kwargs["model"] = fallback_model
                model_to_use = fallback_model
                need_fallback = True
                response = await litellm.acompletion(**kwargs)
                break
            else:
                raise
        except openai.APIConnectionError as e:
            last_error = e
            if attempt < max_retries:
                wait_s = 1.5 * (attempt + 1)
                logger.warning(f"[Agent] 流式LLM连接错误(尝试{attempt+1}/{max_retries+1})，{wait_s:.1f}s后重试: {e}")
                await asyncio.sleep(wait_s)
            else:
                logger.error(f"[Agent] 流式LLM连接错误，已重试{max_retries}次仍失败: {e}")
                raise
        except Exception as e:
            error_msg = str(e).lower()
            if any(kw in error_msg for kw in ("network", "connection", "timeout", "connect", "eof", "reset", "remote disconnect")):
                last_error = e
                if attempt < max_retries:
                    wait_s = 1.5 * (attempt + 1)
                    logger.warning(f"[Agent] 流式LLM网络错误(尝试{attempt+1}/{max_retries+1})，{wait_s:.1f}s后重试: {e}")
                    await asyncio.sleep(wait_s)
                else:
                    logger.error(f"[Agent] 流式LLM网络错误，已重试{max_retries}次仍失败: {e}")
                    raise
            else:
                raise

    finish_reason = None
    async for chunk in response:
        if not chunk.choices:
            continue
        delta = chunk.choices[0].delta
        if chunk.choices[0].finish_reason:
            finish_reason = chunk.choices[0].finish_reason
        has_content = bool(delta.content)
        has_reasoning = hasattr(delta, 'reasoning_content') and delta.reasoning_content
        if has_content:
            yield delta.content
        elif has_reasoning:
            yield delta.reasoning_content
    if finish_reason == "length":
        logger.warning(f"LLM 流式输出被截断(max_tokens={max_tokens}): model={model_to_use}")


async def _agent_generate_answer(
    question: str, intent_result: dict, plan: dict,
    query_results: list, llm_params: dict,
    graph_expansion_results: list = None,
    schema: dict = None,
) -> str:
    """Step 4: 生成最终回答（支持 V1/V2 两版 Prompt）"""
    use_v2 = _use_v2_prompt()
    system_prompt, answer_prompt_template = _resolve_answer_prompts()

    results_text = json.dumps(query_results, ensure_ascii=False, indent=2) if query_results else "无查询结果"

    if use_v2:
        graph_text = json.dumps(graph_expansion_results, ensure_ascii=False, indent=2) if graph_expansion_results else "（无图谱关联扩展结果）"
        schema_summary = _format_ontology_summary(schema) if schema else "（无Schema摘要）"
        intent_analysis = json.dumps(intent_result, ensure_ascii=False)
        query_process = json.dumps({"plan": plan.get("plan"), "steps": len(plan.get("steps", [])), "explanation": plan.get("explanation", "")}, ensure_ascii=False)
        prompt = answer_prompt_template.format(
            question=question,
            results=results_text,
            graph_expansion_results=graph_text,
            intent=intent_analysis,
            query_process=query_process,
            schema_summary=schema_summary,
        )
        messages = [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": prompt},
        ]
        answer = await _call_llm_chat(llm_params, messages=messages)
    else:
        intent_analysis = json.dumps(intent_result, ensure_ascii=False)
        query_process = json.dumps({"plan": plan.get("plan"), "steps": len(plan.get("steps", [])), "explanation": plan.get("explanation", "")}, ensure_ascii=False)
        prompt = answer_prompt_template.format(
            question=question,
            results=results_text,
            intent=intent_analysis,
            query_process=query_process,
        )
        answer = await _call_llm_chat(llm_params, prompt=prompt)

    return answer.strip()


async def _agent_knowledge_update(
    question: str,
    schema: dict,
    chat_history: list,
    client: ServerApiClient,
    instance_id: str,
    llm_params: dict,
) -> dict:
    """知识更新：从用户指令中提取结构化事实，校验并写入知识图谱。

    流程：
    1. LLM 从用户指令 + 对话上下文中提取结构化事实
    2. 调用 Java 后端 validate 模式校验 TBox 语义
    3. 校验通过则调用 apply 模式写入 TDB2
    4. 返回更新结果和确认消息

    Returns:
        {"applied": bool, "operation": str, "facts": list, "validation": dict,
         "confirmationMessage": str, "ttlSnippet": str}
    """
    trimmed_schema = _trim_schema_by_relevance(schema, question)
    schema_text = _format_ontology_schema(trimmed_schema)
    history_text = _format_chat_history(chat_history)

    prompt = KBQA_KNOWLEDGE_UPDATE_PROMPT.format(
        ontology_schema=schema_text,
        chat_history=history_text,
        update_instruction=question,
    )
    logger.info(f"[Agent] 知识更新 prompt 大小: {len(prompt)} 字符")

    try:
        update_result = await _call_llm_json(llm_params, prompt=prompt, timeout=120)
    except Exception as e:
        logger.error(f"[Agent] 知识更新 LLM 提取失败: {e}")
        return {
            "applied": False,
            "operation": "error",
            "facts": [],
            "validation": {"passed": False, "errors": [{"message": f"事实提取失败: {e}"}]},
            "confirmationMessage": f"无法从指令中提取结构化事实: {e}",
        }

    facts = update_result.get("facts", [])
    operation = update_result.get("operation", "add")
    # 后端按「每条 fact 的 operation」区分 add/delete（顶层 operation 不参与写入），
    # 因此把 LLM 输出的顶层 operation 下沉到每条 fact，否则 delete 会退化成新增写入。
    if operation in ("add", "correct", "delete"):
        for f in facts:
            if isinstance(f, dict):
                f.setdefault("operation", operation)

    if not facts:
        return {
            "applied": False,
            "operation": update_result.get("operation", "add"),
            "facts": [],
            "validation": {"passed": False, "errors": [{"message": "未能提取到有效事实"}]},
            "confirmationMessage": update_result.get("confirmationMessage", "未能提取到可写入的事实，请提供更具体的信息。"),
        }

    # Step 1: Validate
    logger.info(f"[Agent] 知识更新 validate 模式: {len(facts)} 条事实")
    try:
        validate_resp = await client.apply_ttl_snippet(
            facts=facts, mode="validate",
            instance_id=instance_id,
        )
    except Exception as e:
        logger.warning(f"[Agent] 知识更新校验请求失败: {e}")
        return {
            "applied": False,
            "operation": update_result.get("operation", "add"),
            "facts": facts,
            "validation": {"passed": False, "errors": [{"message": f"校验请求失败: {e}"}]},
            "confirmationMessage": f"校验请求失败: {e}",
        }

    validation = validate_resp.get("data", validate_resp)
    if isinstance(validation, dict) and "data" in validation:
        validation = validation["data"]
    validation_wrapped = validation.get("validation", validation) if isinstance(validation, dict) else {}

    # If validation failed, return without applying
    passed = validation_wrapped.get("passed", False) if isinstance(validation_wrapped, dict) else False
    if not passed:
        errors = validation_wrapped.get("errors", []) if isinstance(validation_wrapped, dict) else []
        error_msgs = [e.get("message", str(e)) for e in errors]
        return {
            "applied": False,
            "operation": update_result.get("operation", "add"),
            "facts": facts,
            "validation": validation_wrapped,
            "confirmationMessage": f"校验未通过: {'; '.join(error_msgs[:3])}",
        }

    # Step 2: Apply
    logger.info(f"[Agent] 知识更新 apply 模式: {len(facts)} 条事实")
    try:
        apply_resp = await client.apply_ttl_snippet(
            facts=facts, mode="apply",
            instance_id=instance_id,
        )
    except Exception as e:
        logger.error(f"[Agent] 知识更新写入失败: {e}")
        return {
            "applied": False,
            "operation": update_result.get("operation", "add"),
            "facts": facts,
            "validation": validation_wrapped,
            "confirmationMessage": f"写入失败: {e}",
        }

    apply_data = apply_resp.get("data", apply_resp)
    if isinstance(apply_data, dict) and "data" in apply_data:
        apply_data = apply_data["data"]
    applied = apply_data.get("applied", False) if isinstance(apply_data, dict) else False
    triple_count = apply_data.get("tripleCount", 0) if isinstance(apply_data, dict) else 0
    deleted_count = apply_data.get("deletedCount", 0) if isinstance(apply_data, dict) else 0

    # Build TTL snippet for display（仅展示新增/修正事实；删除事实可能缺 predicate/object，不适合拼 TTL）
    ttl_lines = []
    for f in facts:
        if f.get("operation") == "delete":
            continue
        subj = f.get("subjectIri", "")
        pred = f.get("predicateIri", "")
        obj_val = f.get("objectValue", "")
        obj_type = f.get("objectType", "literal")
        subj_label = f.get("subjectLabel", subj)
        pred_label = f.get("predicateLabel", pred)
        if obj_type == "iri":
            ttl_lines.append(f"<{subj}> <{pred}> <{obj_val}> .")
        else:
            escaped = obj_val.replace("\\", "\\\\").replace('"', '\\"')
            ttl_lines.append(f"<{subj}> <{pred}> \"{escaped}\" .")
        logger.info(f"[Agent] 知识更新事实: {subj_label}({subj}) {pred_label}({pred}) {obj_val}")

    ttl_snippet = "\n".join(ttl_lines)

    msg = update_result.get("confirmationMessage", "")
    if applied:
        if operation == "delete":
            msg = f"已从知识图谱删除 {deleted_count} 条三元组"
        else:
            msg = f"已更新知识图谱: 新增 {triple_count} 条三元组"
    elif not msg:
        msg = "知识更新未应用"

    return {
        "applied": applied,
        "operation": update_result.get("operation", "add"),
        "explanation": update_result.get("explanation", ""),
        "facts": facts,
        "validation": validation_wrapped,
        "confirmationMessage": msg,
        "ttlSnippet": ttl_snippet,
        "tripleCount": triple_count,
        "deletedCount": deleted_count,
    }


async def _agent_direct_answer(
    question: str, intent_result: dict, plan: dict, llm_params: dict
) -> str:
    """对于非 SPARQL 查询意图，直接由 LLM 基于本体 Schema 回答"""
    schema_text = plan.get("ontology_schema", "")
    intent = intent_result["intent"]
    question_to_use = intent_result["rewritten_question"]

    if intent == "concept_explain":
        prompt = f"请基于以下本体 Schema，解释用户的问题。\n\n## 本体 Schema\n{schema_text}\n\n## 用户问题\n{question_to_use}\n\n请给出详细的概念解释。"
    elif intent == "structure_analysis":
        prompt = f"请基于以下本体 Schema，分析回答用户的问题。\n\n## 本体 Schema\n{schema_text}\n\n## 用户问题\n{question_to_use}\n\n请给出本体结构分析。"
    else:
        # general_chat 等其他意图：如果有本体 Schema，也带上以提供领域知识
        if schema_text:
            prompt = f"""你是一个专业助手，请回答用户的问题。以下是当前本体知识库的 Schema 信息，如果问题与本体领域相关，请结合本体知识回答。

## 本体 Schema
{schema_text}

## 用户问题
{question_to_use}"""
        else:
            prompt = question_to_use

    answer = await _call_llm_chat(llm_params, prompt=prompt)
    return answer.strip()


def _build_decision_entities(knowledge_update: dict | None) -> list:
    """从知识更新事实构造 PROV-O 实体列表（wasDerivedFrom 目标）。"""
    entities = []
    if not knowledge_update:
        return entities
    for f in knowledge_update.get("facts", []):
        subj = f.get("subjectIri")
        if not subj:
            continue
        entities.append({
            "provEntityUri": subj,
            "entityType": f.get("subjectClassIri", f.get("subjectType", "")),
            "label": f.get("subjectLabel", subj),
            "iri": subj,
        })
    return entities


def _iri_local_name(iri: str) -> str:
    """取 IRI 的 localName，用于兜底 label。"""
    if not iri:
        return ""
    return iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]


# 决策审计实体/关系遍历的最大递归深度：本体个体间可能存在环（A→B→A），
# 除 visited 集合外再设深度上限，双保险防无限递归。
_MAX_WALK_DEPTH = 8


def _build_query_entities(root_entities: list | None = None, query_results: list | None = None, limit: int = 50) -> list:
    """从暴力穷举 root_entities / 查询结果构造决策审计实体（个体）列表。

    个体即本次查询实际访问的本体实例（含递归展开的子实体），还原"访问了哪些个体"。
    """
    entities = []
    seen = set()
    visited = set()

    def _add(iri, label, class_iri):
        if not iri or iri in seen or len(entities) >= limit:
            return
        seen.add(iri)
        entities.append({
            "provEntityUri": iri,
            "entityType": class_iri or "",
            "label": label or _iri_local_name(iri),
            "iri": iri,
        })

    def _walk(e, depth: int = 0):
        if not isinstance(e, dict) or depth > _MAX_WALK_DEPTH:
            return
        iri = e.get("iri")
        if iri and iri in visited:
            return
        if iri:
            visited.add(iri)
        _add(iri, e.get("label"), e.get("class"))
        for child in e.get("children", []) or []:
            if isinstance(child, dict) and isinstance(child.get("target"), dict):
                _walk(child["target"], depth + 1)

    for r in root_entities or []:
        _walk(r)
    for qr in query_results or []:
        if isinstance(qr, dict) and isinstance(qr.get("_entity_info"), dict):
            _walk(qr["_entity_info"])
    return entities


def _build_query_relationships(root_entities: list | None = None, query_results: list | None = None, limit: int = 100) -> list:
    """从 root_entities / 查询结果构造个体间对象属性关系边列表，还原"访问了哪些关系"。"""
    rels = []
    seen = set()
    visited = set()

    def _add_edge(s, sl, p, pl, t, tl):
        if not s or not t or len(rels) >= limit:
            return
        key = (s, p, t)
        if key in seen:
            return
        seen.add(key)
        rels.append({
            "sourceIri": s,
            "sourceLabel": sl or "",
            "predicate": p or "",
            "predicateLabel": pl or "",
            "targetIri": t,
            "targetLabel": tl or "",
        })

    def _walk(e, depth: int = 0):
        if not isinstance(e, dict) or depth > _MAX_WALK_DEPTH:
            return
        src = e.get("iri")
        if src and src in visited:
            return
        if src:
            visited.add(src)
        sl = e.get("label")
        for op in e.get("object_props", []) or []:
            if isinstance(op, (list, tuple)) and len(op) >= 4:
                _add_edge(src, sl, op[0], op[1], op[2], op[3])
            elif isinstance(op, dict):
                _add_edge(src, sl, op.get("prop_iri"), op.get("prop_label"),
                          op.get("target_iri"), op.get("target_label"))
        for child in e.get("children", []) or []:
            if isinstance(child, dict) and isinstance(child.get("target"), dict):
                _add_edge(src, sl, child.get("prop_iri"), child.get("prop_label"),
                          child["target"].get("iri"), child["target"].get("label"))
                _walk(child["target"], depth + 1)

    for r in root_entities or []:
        _walk(r)
    for qr in query_results or []:
        if isinstance(qr, dict) and isinstance(qr.get("_entity_info"), dict):
            _walk(qr["_entity_info"])
    return rels


def _report_decision(
    instance_id: str,
    decision_type: str,
    scenario: dict,
    reasoning: dict,
    outcome: dict,
    confidence: float,
    duration_ms: int,
    entities: list = None,
    tenant_id: str = None,
    actor_id: Optional[str] = None,
    relationships: list = None,
    rules: list = None,
    model: Optional[str] = None,
    provider: Optional[str] = None,
):
    """决策审计埋点：fire-and-forget 上报 QUERY/UPDATE 决策，失败静默吞掉，绝不阻塞主链路。

    每次直查 = 一个 task（生成独立 taskId，toolName 为空，即根决策、无步骤），
    与本体智能体（Hermes）的「一次运行 = 一个 task」语义对齐，使决策列表/任务流程统一。

    注意：这里必须新建独立的 ServerApiClient，不能复用主链路的 client——
    主链路 client 的 httpx 连接池在流式响应结束后可能处于不稳定状态，
    复用会导致决策上报静默失败（与 hermes.py 决策埋点保持一致的做法）。
    """

    async def _do():
        client = ServerApiClient(get_settings())
        try:
            try:
                payload = {
                    "instanceId": instance_id,
                    "type": decision_type,
                    "taskId": str(uuid.uuid4()),
                    "scenario": scenario,
                    "reasoning": reasoning,
                    "outcome": outcome,
                    "confidence": confidence,
                    "actorType": "user" if actor_id else "agent",
                    "actorId": actor_id or "kbqa",
                    "durationMs": duration_ms,
                    "entities": entities or [],
                }
                if model:
                    payload["model"] = model
                if provider:
                    payload["provider"] = provider
                if relationships:
                    payload["relationships"] = relationships
                if rules:
                    payload["rules"] = rules
                # best-effort 补全实例 graphUri / tenantId（供 PROV-O 溯源命名图）
                # 注意：不能在 _do 里直接给外层参数 tenant_id 赋值，否则它变成 _do 的局部变量，
                # 读它时会抛 UnboundLocalError；这里用独立局部变量 resolved_tenant_id 承接。
                resolved_tenant_id = tenant_id
                if instance_id:
                    try:
                        inst = await client.get_instance(instance_id)
                        payload["instanceGraphUri"] = inst.get("graphUri") or inst.get("instanceGraphUri")
                        if not resolved_tenant_id:
                            resolved_tenant_id = inst.get("tenantId")
                    except Exception as e:
                        logger.warning(f"[Decision] 解析实例元数据失败（忽略）: {e}")
                if resolved_tenant_id:
                    payload["tenantId"] = resolved_tenant_id
                await client.post_decision(payload)
                logger.info(f"[Decision] 决策上报成功: type={decision_type}, instance={instance_id}")
            finally:
                await client.close()
        except Exception as e:
            logger.warning(f"[Decision] 决策上报失败（忽略）: {e}", exc_info=True)

    try:
        asyncio.create_task(_do())
    except Exception as e:
        logger.warning(f"[Decision] 决策上报任务创建失败（忽略）: {e}")


# ============================================================
# API 端点
# ============================================================

async def _resolve_query_target(client: ServerApiClient, request) -> tuple:
    """解析查询目标：返回 (schema_ontology_id, instance_id_for_sparql)
    - 优先使用 instanceId：从实例获取 ontologyId 用于 TBox schema，instanceId 用于 ABox SPARQL
    - 降级使用 ontologyId：用于 TBox schema + ABox SPARQL（OntologyController 会解析）
    """
    instance_id = getattr(request, 'instanceId', None) or (request.get('instanceId') if isinstance(request, dict) else None)
    ontology_id = getattr(request, 'ontologyId', None) or (request.get('ontologyId') if isinstance(request, dict) else None)

    if instance_id:
        try:
            inst = await client.get_instance(instance_id)
            resolved_onto_id = inst.get("ontologyId") or ontology_id
            logger.info(f"[Agent] 通过 instanceId={instance_id} 解析到 ontologyId={resolved_onto_id}")
            return resolved_onto_id, instance_id
        except Exception as e:
            logger.warning(f"[Agent] 获取实例信息失败 (instanceId={instance_id}): {e}, 降级使用 ontologyId")

    return ontology_id, ontology_id


@router.post("/query/preload-schema")
async def preload_schema(request: dict):
    """Schema 预热：用户选择本体时提前加载并缓存 Schema"""
    try:
        instance_id = request.get("instanceId", "")
        ontology_id = request.get("ontologyId", "")
        if not instance_id and not ontology_id:
            return {"success": False, "message": "instanceId 或 ontologyId 不能为空"}
        config = get_settings()
        client = ServerApiClient(config)
        schema_onto_id, resolved_instance_id = await _resolve_query_target(client, request)
        if not schema_onto_id:
            return {"success": False, "message": "无法解析本体 ID"}
        cache_key = f"{schema_onto_id}:{resolved_instance_id}"
        if _get_cached_schema(cache_key):
            return {"success": True, "message": "Schema 已在缓存中", "cached": True}
        schema_future = client.get_ontology_schema(schema_onto_id)
        probe_future = client.probe_schema(instance_id=resolved_instance_id)
        schema_raw, probe_data = await asyncio.gather(schema_future, probe_future, return_exceptions=True)
        if isinstance(schema_raw, Exception):
            return {"success": False, "message": f"Schema failed: {schema_raw}"}
        schema = schema_raw
        if not isinstance(probe_data, Exception):
            probe = probe_data.get("data", probe_data) if isinstance(probe_data, dict) else probe_data
            if isinstance(probe, dict) and "data" in probe:
                probe = probe["data"]
            if isinstance(probe, dict):
                schema["tdb2_actual_classes"] = probe.get("classes", [])
                schema["tdb2_actual_predicates"] = probe.get("businessPredicates", [])
                schema["tdb2_model"] = probe.get("model", "")
                schema["tdb2_obj_props_with_data"] = probe.get("objectPropertiesWithData", [])
                schema["tdb2_obj_props_without_data"] = probe.get("objectPropertiesWithoutData", [])
                schema["tdb2_data_props_with_data"] = probe.get("dataPropertiesWithData", [])
                schema["tdb2_data_props_without_data"] = probe.get("dataPropertiesWithoutData", [])
                schema["tdb2_data_prop_samples"] = probe.get("dataPropertySamples", {})
        # ★ 预热时也构建拓扑图，避免后续查询命中无 graph 的旧缓存
        graph_data = _build_graph_from_schema(schema)
        schema["_graph_data"] = graph_data
        _set_cached_schema(cache_key, schema)
        return {"success": True, "message": f"预热完成: {len(schema.get('classes', []))} 个类", "cached": False}
    except Exception as e:
        logger.warning(f"Schema 预热失败: {e}")
        return {"success": False, "message": str(e)}


@router.post("/query/nl", response_model=NLQueryResponse)
async def natural_language_query(request: NLQueryRequest):
    """
    自然语言查询（非流式，兼容旧接口）
    """
    try:
        config = get_settings()
        client = ServerApiClient(config)
        model_key = request.model if hasattr(request, 'model') and request.model else "qwen"
        chat_history = request.messages if hasattr(request, 'messages') and request.messages else []

        # 解析模型参数
        llm_params = await _resolve_llm_params(model_key, client)

        # 解析查询目标（instanceId 优先）
        schema_onto_id, instance_id = await _resolve_query_target(client, request)

        # 获取本体 Schema + TDB2 实际数据结构
        schema = {}
        try:
            schema = await client.get_ontology_schema(schema_onto_id)
            # 同时探测 TDB2 中的实际类和属性 IRI
            try:
                probe_data = await client.probe_schema(instance_id=instance_id, ontology_id=schema_onto_id)
                probe = probe_data.get("data", probe_data) if isinstance(probe_data, dict) else probe_data
                if isinstance(probe, dict) and "data" in probe:
                    probe = probe["data"]
                if isinstance(probe, dict):
                    schema["tdb2_actual_classes"] = probe.get("classes", [])
                    schema["tdb2_actual_predicates"] = probe.get("businessPredicates", [])
                    schema["tdb2_model"] = probe.get("model", "")
            except Exception as probe_err:
                logger.warning(f"[Agent] TDB2 探测失败（非致命）: {probe_err}")
        except Exception as e:
            logger.warning(f"获取本体 Schema 失败: {e}")

        # Agent 流程（合并意图识别+任务规划为单次 LLM 调用）
        intent_result, plan = await _agent_intent_and_plan(request.question, schema, chat_history, llm_params)

        sparql_query = ""
        query_results = []

        if intent_result["intent"] == "sparql_query" and plan.get("steps"):
            query_results = await _agent_execute_queries(client, instance_id, plan, schema)
            if query_results:
                # 取第一个有结果的查询的 SPARQL 语句
                first_with_result = next((r for r in query_results if r.get("result_count", 0) > 0), query_results[0])
                sparql_query = first_with_result.get("sparql", "")
            # 保留完整的 query_results（含空结果），让 LLM 基于所有查询做推理

        knowledge_update = None
        if intent_result["intent"] == "knowledge_update":
            knowledge_update = await _agent_knowledge_update(
                request.question, schema, chat_history, client, instance_id, llm_params
            )
            answer = knowledge_update.get("confirmationMessage", "知识更新完成")
        elif intent_result["intent"] == "sparql_query":
            answer = await _agent_generate_answer(request.question, intent_result, plan, query_results, llm_params, schema=schema)
        else:
            answer = await _agent_direct_answer(request.question, intent_result, plan, llm_params)

        has_results = any(r.get("result_count", 0) > 0 for r in query_results) if query_results else False
        confidence = 0.8 if has_results else 0.5
        if knowledge_update and knowledge_update.get("applied"):
            confidence = 0.9

        return NLQueryResponse(
            answer=answer,
            sparqlQuery=sparql_query or None,
            results=query_results[0].get("results", []) if query_results and query_results[0].get("result_count", 0) > 0 else None,
            confidence=confidence,
            knowledgeUpdate=knowledge_update,
        )

    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"自然语言查询失败: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=f"自然语言查询失败: {str(e)}")


@router.post("/query/nl-stream")
async def natural_language_query_stream(request: dict, auth: dict = Depends(require_auth)):
    """
    Agent 流式本体知识问答（SSE）
    请求体:
    - question: 用户问题
    - instanceId: 本体实例 ID（推荐，对应租户+实例版本）
    - ontologyId: 本体 ID（兼容旧接口）
    - tenantId: 租户 ID（可选）
    - model: LLM 模型 key（格式: providerId::modelId）
    - messages: 对话历史 [{"role": "user|assistant", "content": "..."}]
    """
    try:
        # 登录用户身份（JWT sub = username）；内部直连旁路时为 None，回落 agent 兜底
        username = (auth or {}).get("sub")
        question = request.get("question", "").strip()
        instance_id = request.get("instanceId", "")
        ontology_id = request.get("ontologyId", "")
        model_key = request.get("model", "qwen")
        chat_history = request.get("messages", [])

        if not question:
            raise HTTPException(status_code=400, detail="问题不能为空")
        if not instance_id and not ontology_id:
            raise HTTPException(status_code=400, detail="instanceId 或 ontologyId 不能为空")

        config = get_settings()
        client = ServerApiClient(config)

        # 解析查询目标（instanceId 优先）
        schema_onto_id, instance_id = await _resolve_query_target(client, request)
        if not schema_onto_id:
            raise HTTPException(status_code=400, detail="无法解析本体 ID，请提供有效的 instanceId 或 ontologyId")

        async def generate():
            start_time = time.time()
            try:
                # 0. 解析模型参数并发送开始信号
                llm_params = await _resolve_llm_params(model_key, client)
                yield _sse_event({"type": "start", "model": llm_params["model"]})

                # trace事件收集列表
                collected_trace_events: list[TraceEvent] = []

                def trace_emitter(event: TraceEvent):
                    """收集trace事件并发送SSE"""
                    collected_trace_events.append(event)
                    # 通过 _sse_event 发送trace事件
                    return _sse_event({"type": "trace", "event": event.model_dump()})

                # 1. 获取本体 Schema + TDB2 探测 + 对象属性拓扑图（并行 + TTL 缓存）
                cache_key = f"{schema_onto_id}:{instance_id}"
                schema = _get_cached_schema(cache_key)
                graph_explorer = None  # SchemaGraphExplorer，由引擎确定查询范围
                if schema is not None:
                    logger.info(f"[Agent] 命中 Schema 缓存: {cache_key}")
                    graph_data = schema.get("_graph_data")
                    if graph_data:
                        # ★ 有 graph 但标识重叠为空 → enrichment 补全
                        if not graph_data.get("identityOverlaps"):
                            logger.info("[Agent] 缓存 graph 无标识重叠，触发 TDB2 直查补全...")
                            graph_data = await _enrich_graph_with_tdb2_domains(
                                client, instance_id, graph_data, schema
                            )
                            schema["_graph_data"] = graph_data
                            _set_cached_schema(cache_key, schema)
                        graph_explorer = SchemaGraphExplorer(graph_data)
                    else:
                        # ★ 缓存命中但无 graph 数据（旧缓存），从现有 schema 构建
                        logger.info("[Agent] 缓存命中但无拓扑图数据，从现有 schema 构建...")
                        graph_data = _build_graph_from_schema(schema)
                        if not graph_data.get("identityOverlaps"):
                            graph_data = await _enrich_graph_with_tdb2_domains(
                                client, instance_id, graph_data, schema
                            )
                        schema["_graph_data"] = graph_data
                        _set_cached_schema(cache_key, schema)
                        graph_explorer = SchemaGraphExplorer(graph_data)
                    graph_msg = f"Schema 缓存命中: {len(schema.get('classes', []))} 个类"
                    if graph_explorer and graph_explorer.nodes:
                        graph_msg += f", 拓扑图 {len(graph_explorer.nodes)} 个节点 / {len(graph_explorer.identity_overlaps)} 组标识重叠"
                    yield _sse_event({"type": "step_done", "step": "schema_loading", "success": True,
                                       "message": graph_msg})

                    # ★ 输出 Schema 元数据摘要，方便排查对象属性链路
                    obj_all = schema.get("objectProperties", [])
                    obj_with = set(schema.get("tdb2_obj_props_with_data", []))
                    obj_without = set(schema.get("tdb2_obj_props_without_data", []))
                    logger.info(
                        f"[SchemaDump] 对象属性: 定义{len(obj_all)}个, "
                        f"有TDB2数据{len(obj_with)}个, 无数据{len(obj_without)}个"
                    )
                    for op in obj_all[:20]:
                        iri = op.get("iri", "")
                        local = iri.rsplit("#", 1)[-1] if "#" in iri else iri.rsplit("/", 1)[-1]
                        has_data = "✅" if iri in obj_with else ("❌" if iri in obj_without else "?")
                        logger.info(
                            f"[SchemaDump]   {has_data} {local} "
                            f"({op.get('domain','?').rsplit('#',1)[-1] if '#' in op.get('domain','') else op.get('domain','?')} "
                            f"→ {op.get('range','?').rsplit('#',1)[-1] if '#' in op.get('range','') else op.get('range','?')})"
                        )
                    if graph_explorer and graph_explorer.adjacency:
                        logger.info(f"[SchemaDump] Graph边: {sum(len(v) for v in graph_explorer.adjacency.values())} 条")
                    else:
                        logger.info("[SchemaDump] Graph边: 0 条 (无对象属性实例数据)")
                else:
                    yield _sse_event({"type": "step", "step": "schema_loading",
                                       "message": "正在加载本体 Schema + 对象属性拓扑图..."})
                    try:
                        schema, graph_explorer = await _load_schema_with_graph(
                            client, schema_onto_id, instance_id, cache_key
                        )
                        msg = f"Schema 加载完成: {len(schema.get('classes', []))} 个类"
                        if schema.get("tdb2_actual_classes"):
                            msg += f", TDB2 实际 {len(schema['tdb2_actual_classes'])} 个类"
                        if graph_explorer and graph_explorer.nodes:
                            msg += f", 拓扑图 {len(graph_explorer.nodes)} 个节点 / {len(graph_explorer.identity_overlaps)} 组标识重叠"
                        yield _sse_event({"type": "step_done", "step": "schema_loading", "success": True,
                                           "message": msg})
                    except Exception as e:
                        logger.warning(f"获取本体 Schema 失败: {e}")
                        yield _sse_event({"type": "step_done", "step": "schema_loading", "success": False,
                                           "message": f"Schema 加载失败: {e}"})

                # 2. 意图识别（快速分类 → 单实体快速通道 或 LLM 规划）
                query_type = _classify_query_type(question)
                entity_name = _extract_entity_name(question) if query_type == "single_entity" else None
                is_fast_path = False

                if query_type == "single_entity" and entity_name:
                    # ★ 单实体快速通道：绕过 LLM SPARQL 规划，直接暴力穷举
                    is_fast_path = True
                    logger.info(f"[Agent] 单实体快速通道: entity='{entity_name}'")

                    yield _sse_event({"type": "step", "step": "intent_plan",
                                      "message": f"单实体查询「{entity_name}」→ 暴力穷举策略（跳过 LLM 规划）..."})

                    yield _sse_event({
                        "type": "trace",
                        "event": create_trace_event(
                            TraceEventType.INTENT_START, "意图识别与规划",
                            category="intent", status="running",
                            message=f"检测到单实体查询，使用暴力穷举策略..."
                        ).model_dump()
                    })

                    brute_result = await _execute_single_entity_bruteforce(
                        client, instance_id, entity_name, schema
                    )
                    total_bindings = brute_result["total_bindings"]
                    root_entities = brute_result.get("root_entities", [])

                    if total_bindings > 0:
                        # ★ 快速通道有结果：直接生成回答并返回
                        intent_result = {
                            "intent": "sparql_query",
                            "confidence": 0.95,
                            "rewritten_question": question,
                        }
                        plan = {
                            "plan": "single_entity_bruteforce",
                            "strategy": "complementary",
                            "steps": [],
                            "explanation": f"单实体暴力穷举: {entity_name}（{brute_result['duration_ms']}ms，{total_bindings} 条结果）",
                        }
                        query_results = brute_result["query_results"]
                        sparql_query = ""
                        graph_expansion_results = []

                        # 发送意图和规划结果 trace
                        yield _sse_event({
                            "type": "trace",
                            "event": create_trace_event(
                                TraceEventType.INTENT_RESULT, "意图识别结果",
                                category="intent", status="success",
                                message=f"意图: sparql_query（单实体快速通道）, 置信度: 0.95",
                                data={"intent": "sparql_query", "confidence": 0.95, "fast_path": True}
                            ).model_dump()
                        })
                        yield _sse_event({
                            "type": "trace",
                            "event": create_trace_event(
                                TraceEventType.PLAN_RESULT, "任务规划结果",
                                category="plan", status="success",
                                message=f"规划类型: single_entity_bruteforce, 步骤数: 0（暴力穷举已直接执行 {len(query_results)} 次查询）",
                                data={"plan": "single_entity_bruteforce", "steps_count": 0, "query_count": len(query_results)}
                            ).model_dump()
                        })
                        yield _sse_event({
                            "type": "step_done", "step": "intent_plan", "success": True,
                            "data": {"intent": intent_result, "plan": plan.get("plan"),
                                     "explanation": plan["explanation"]},
                            "message": f"单实体快速通道完成: {entity_name}（{brute_result['duration_ms']}ms）",
                        })

                        # 输出每个暴力穷举步骤的结果
                        for r in query_results:
                            s = r.get("step", 0)
                            yield _sse_event({
                                "type": "step_done", "step": f"query_{s}", "success": True,
                                "data": {"result_count": r.get("result_count", 0),
                                         "description": r.get("description", "")},
                                "message": f"暴力穷举: {r.get('description', '')} ({r.get('result_count', 0)} 条)",
                            })

                        # ★ 快速通道：直接生成回答并返回，跳过所有中间流程
                        yield _sse_event({"type": "step", "step": "answer_generation",
                                          "message": "正在生成回答..."})

                        try:
                            answer = await _agent_generate_answer(
                                question, intent_result, plan, query_results, llm_params,
                                graph_expansion_results=graph_expansion_results, schema=schema
                            )
                            answer = _strip_answer_thinking(answer)
                        except Exception as e:
                            logger.warning(f"[FastPath] 答案生成失败: {e}")
                            answer = f"查询到 {entity_name} 的 {total_bindings} 条相关数据，但答案生成失败: {e}"

                        yield _sse_event({"type": "content", "content": answer,
                                          "status": "response_complete"})
                        yield _sse_event({"type": "step_done", "step": "answer_generation",
                                          "success": True})

                        # 发送 done 事件
                        duration_ms = int((time.time() - start_time) * 1000)
                        yield _sse_event({
                            "type": "done",
                            "data": {
                                "intent": intent_result["intent"],
                                "sparqlQuery": None,
                                "confidence": 0.95,
                                "durationMs": duration_ms,
                                "fastPath": True,
                            },
                        })

                        # 决策审计埋点：单实体快速通道 QUERY 决策
                        _report_decision(
                            instance_id,
                            decision_type="QUERY",
                            scenario={"question": question},
                            reasoning={"intent": "sparql_query", "confidence": 0.95,
                                       "plan": "single_entity_bruteforce"},
                            outcome={"answer": answer,
                                     "resultCount": total_bindings},
                            confidence=0.95,
                            duration_ms=duration_ms,
                            entities=_build_query_entities(root_entities=root_entities),
                            relationships=_build_query_relationships(root_entities=root_entities),
                            tenant_id=request.get("tenantId"),
                            actor_id=username,
                            model=llm_params.get("model_id") or llm_params.get("model"),
                            provider=llm_params.get("provider") or llm_params.get("provider_type"),
                        )
                        return  # ← 快速通道完成，退出生成器

                    # ★ 暴力穷举无结果 → 回退到 LLM 规划通道
                    logger.info(f"[FastPath] 暴力穷举未找到匹配实体 '{entity_name}'，回退到 LLM 规划通道")
                    is_fast_path = False
                    yield _sse_event({
                        "type": "trace",
                        "event": create_trace_event(
                            TraceEventType.INTENT_RESULT, "意图识别结果",
                            category="intent", status="success",
                            message=f"暴力穷举未找到匹配实体 '{entity_name}'，回退到 LLM 规划",
                            data={"intent": "sparql_query", "confidence": 0.5, "fast_path_failed": True, "entity": entity_name}
                        ).model_dump()
                    })

                # LLM 意图识别 + SPARQL 规划
                # 触发条件: (1) _classify_query_type 判定为 complex_query
                #           (2) single_entity 但未提取到实体名
                #           (3) 暴力穷举无结果回退 ← 新增
                if not is_fast_path:
                    yield _sse_event({"type": "step", "step": "intent_plan",
                                      "message": "正在分析意图并规划查询策略..."})

                    yield _sse_event({
                        "type": "trace",
                        "event": create_trace_event(
                            TraceEventType.INTENT_START, "意图识别与规划",
                            category="intent", status="running",
                            message="正在分析用户意图并规划查询策略..."
                        ).model_dump()
                    })

                    intent_result, plan = await _agent_intent_and_plan(
                        question, schema, chat_history, llm_params
                    )

                # ★ Graph 驱动的查询范围展开 ★（单实体快速通道跳过）
                # 如果加载了对象属性拓扑图且意图是 sparql_query，使用图遍历确定查询范围
                # 优化：仅在 LLM #1 未覆盖的类上触发补充 SPARQL 生成，而非全量重新生成
                # 触发条件：有拓扑图且有节点（不强制要求 identity_overlaps，BFS 也可发现关联类）
                if (graph_explorer is not None
                        and intent_result["intent"] == "sparql_query"
                        and graph_explorer.nodes):

                    # ★ 策略1: 从 LLM SPARQL 提取目标类（LLM 已经知道查哪些类，最可靠）
                    seed_classes = []
                    for step in plan.get("steps", []):
                        for rt in _extract_rdf_type_from_sparql(step.get("sparql", "")):
                            if rt in graph_explorer.nodes:
                                seed_classes.append(rt)
                    seed_classes = list(dict.fromkeys(seed_classes))  # 去重保序

                    # 策略2: 属性标签语义匹配补充
                    labels_info = _build_class_labels_from_schema(schema)
                    class_labels = {}
                    for node in graph_explorer.nodes.values():
                        if node.get("_label"):
                            class_labels[node["iri"]] = node["_label"]
                    if not class_labels:
                        class_labels = labels_info["_by_iri"]
                    attr_matched = SchemaGraphExplorer.match_classes_from_question(
                        question, graph_explorer.nodes,
                        class_labels=class_labels,
                        datatype_props=schema.get("datatypeProperties", []),
                        object_props=schema.get("objectProperties", []),
                    )
                    for c in attr_matched:
                        if c not in seed_classes:
                            seed_classes.append(c)

                    # 使用共享的图展开逻辑（identity_overlaps + BFS，深度可配/上限10）
                    graph_class_expand_depth = await _resolve_graph_class_expand_depth(client)
                    expanded_iris = _expand_classes_via_graph(
                        seed_classes, graph_explorer, schema,
                        max_depth=graph_class_expand_depth, max_classes=10
                    )

                    logger.info(
                        f"[Agent] Graph 展开: LLM={len(seed_classes)}类 + "
                        f"属性={len(attr_matched)}类 "
                        f"→ 展开为 {len(expanded_iris)} 个目标"
                    )

                    if len(expanded_iris) > 1:
                        # ★ 优化：检查 LLM #1 的覆盖度，仅补充未覆盖的类 ★
                        # 注意：SPARQL 提取的是完整 IRI（如 http://.../ontology#ClassName），
                        # graph 节点键可能是短格式（:ClassName 或 ClassName），需统一按 localName 比较
                        def _iri_to_localname(iri: str) -> str:
                            """将 IRI 转换为 localName 用于跨格式比较"""
                            iri = iri.lstrip(":")
                            if "#" in iri:
                                return iri.rsplit("#", 1)[-1].lower()
                            if "/" in iri:
                                return iri.rsplit("/", 1)[-1].lower()
                            return iri.lower()

                        covered_localnames = set()
                        for step in plan.get("steps", []):
                            for rt in _extract_rdf_type_from_sparql(step.get("sparql", "")):
                                covered_localnames.add(_iri_to_localname(rt))
                        # expanded_iris 中也统一用 localName 比较
                        expanded_local_map = {_iri_to_localname(iri): iri for iri in expanded_iris}
                        uncovered = [iri for ln, iri in expanded_local_map.items()
                                     if ln not in covered_localnames]

                        if uncovered:
                            # 有未覆盖的类 → 仅对未覆盖类触发补充 SPARQL 生成
                            logger.info(
                                f"[Agent] LLM #1 未覆盖 {len(uncovered)}/{len(expanded_iris)} 类，"
                                f"触发补充 SPARQL 生成: {[_iri_to_localname(iri) for iri in uncovered]}"
                            )
                            uncovered_context = _build_expanded_context(
                                uncovered, graph_explorer,
                                title="引擎已确定的查询范围（补充未覆盖的类）"
                            )
                            trimmed = _trim_schema_by_relevance(schema, question)
                            schema_text = _format_ontology_schema(trimmed)
                            gen_prompt = KBQA_SPARQL_GENERATION_PROMPT.format(
                                ontology_schema=schema_text,
                                expanded_classes=uncovered_context,
                                question=question,
                            )
                            try:
                                gen_result = await _call_llm_json(llm_params, prompt=gen_prompt, timeout=180)
                                if gen_result and gen_result.get("steps"):
                                    # 合并：保留 LLM #1 的步骤 + 补充步骤
                                    existing_steps = list(plan.get("steps", []))
                                    existing_steps.extend(gen_result["steps"])
                                    plan["steps"] = existing_steps
                                    plan["explanation"] = (
                                        f"拓扑图展开 {len(expanded_iris)} 目标类，"
                                        f"全部 complementary_query（LLM首次覆盖{len(covered_localnames)}类 + 补充{len(gen_result['steps'])}步）"
                                    )
                                    logger.info(
                                        f"[Agent] 补充生成: {len(gen_result['steps'])} 步 → "
                                        f"合并后共 {len(plan['steps'])} 步"
                                    )
                            except Exception as gen_err:
                                logger.warning(f"[Agent] 补充 SPARQL 生成失败: {gen_err}")
                        else:
                            logger.info(
                                f"[Agent] LLM #1 已覆盖全部 {len(expanded_iris)} 展开类，"
                                f"跳过二次 LLM 调用 ✓"
                            )
                            plan["explanation"] = (
                                f"拓扑图展开 {len(expanded_iris)} 目标类，"
                                f"全部 complementary_query（单次LLM覆盖，无额外调用）"
                            )

                    # 强制 complementary
                    plan["strategy"] = "complementary"
                    for step in plan.get("steps", []):
                        step["purpose"] = "complementary_query"

                elif intent_result["intent"] == "sparql_query":
                    logger.info("[Agent] Graph 展开跳过: 无拓扑图或无标识重叠")
                    plan["strategy"] = "complementary"
                    for step in plan.get("steps", []):
                        step["purpose"] = "complementary_query"

                # 发送意图识别结果trace事件
                yield _sse_event({
                    "type": "trace",
                    "event": create_trace_event(
                        TraceEventType.INTENT_RESULT, "意图识别结果",
                        category="intent", status="success",
                        message=f"意图: {intent_result['intent']}, 置信度: {intent_result['confidence']:.2f}",
                        data={"intent": intent_result['intent'], "confidence": intent_result['confidence']}
                    ).model_dump()
                })

                # 发送任务规划结果trace事件
                yield _sse_event({
                    "type": "trace",
                    "event": create_trace_event(
                        TraceEventType.PLAN_RESULT, "任务规划结果",
                        category="plan", status="success",
                        message=f"规划类型: {plan.get('plan')}, 步骤数: {len(plan.get('steps', []))}",
                        data={"plan": plan.get('plan'), "steps_count": len(plan.get('steps', []))}
                    ).model_dump()
                })

                intent_msg = f"意图: {intent_result['intent']}"
                if plan.get("explanation"):
                    intent_msg += f" — {plan['explanation']}"
                yield _sse_event({
                    "type": "step_done", "step": "intent_plan", "success": True,
                    "data": {"intent": intent_result, "plan": plan.get("plan"), "explanation": plan.get("explanation")},
                    "message": intent_msg,
                })

                # 2b. 知识更新路径：如果意图为 knowledge_update，提取事实并写入
                knowledge_update = None
                if intent_result["intent"] == "knowledge_update":
                    yield _sse_event({"type": "step", "step": "knowledge_update",
                                      "message": "正在分析更新意图并提取结构化事实..."})
                    yield _sse_event({
                        "type": "trace",
                        "event": create_trace_event(
                            TraceEventType.INTENT_START, "知识更新",
                            category="knowledge_update", status="running",
                            message="正在从用户指令中提取结构化事实..."
                        ).model_dump()
                    })

                    knowledge_update = await _agent_knowledge_update(
                        question, schema, chat_history, client, instance_id, llm_params
                    )

                    if knowledge_update.get("applied"):
                        yield _sse_event({
                            "type": "trace",
                            "event": create_trace_event(
                                TraceEventType.INTENT_RESULT, "知识更新结果",
                                category="knowledge_update", status="success",
                                message=f"成功写入 {knowledge_update.get('tripleCount', 0)} 条三元组",
                                data=knowledge_update
                            ).model_dump()
                        })
                        yield _sse_event({
                            "type": "step_done", "step": "knowledge_update", "success": True,
                            "data": knowledge_update,
                            "message": knowledge_update.get("confirmationMessage", "知识更新完成"),
                        })
                    else:
                        yield _sse_event({
                            "type": "trace",
                            "event": create_trace_event(
                                TraceEventType.INTENT_RESULT, "知识更新结果",
                                category="knowledge_update", status="error",
                                message=knowledge_update.get("confirmationMessage", "知识更新未应用"),
                                data=knowledge_update
                            ).model_dump()
                        })
                        yield _sse_event({
                            "type": "step_done", "step": "knowledge_update", "success": False,
                            "data": knowledge_update,
                            "message": knowledge_update.get("confirmationMessage", "知识更新未应用"),
                        })

                # 3. 并行执行查询（所有步骤同时发出，任一有结果即用）
                query_results = []
                sparql_query = ""
                total_bindings = 0
                graph_expansion_results = []
                # ★ 只要意图是 sparql_query 就走 SPARQL 路径（即使 LLM 规划失败 steps 为空，也会触发 schema_probe 兜底）
                is_sparql_intent = intent_result["intent"] == "sparql_query"
                is_low_confidence_fallback = (
                    not is_sparql_intent
                    and intent_result["confidence"] < 0.7
                )
                if is_sparql_intent:
                    # ★ 执行查询：根据 strategy 字段决定 skip 行为
                    # complementary: 所有步骤都执行；progressive: fallback 步骤有结果后跳过
                    valid_steps = [(i, step) for i, step in enumerate(plan["steps"]) if step.get("sparql", "")]
                    if valid_steps:
                        strategy = plan.get("strategy", "progressive")
                        strategy_msg = "关联查询：互补步骤均执行" if strategy == "complementary" else "渐进式：精确匹配优先，fallback 有结果后跳过"
                        yield _sse_event({"type": "step", "step": "query", "message": f"正在执行查询（{strategy_msg}）..."})

                        async def execute_one_step(i: int, step: dict) -> dict:
                            """执行单个 SPARQL 步骤（本地修正 + 快速验证，无 LLM 修正循环）"""
                            sparql = _fix_sparql_with_schema(step.get("sparql", ""), schema)
                            sparql = _strip_forbidden_object_properties(sparql, schema)

                            # NeSyS 验证（best effort，仅记录警告，不触发 LLM 修正以节省时间）
                            try:
                                verify_resp = await client.verify_sparql(
                                    sparql, instance_id=instance_id)
                                verify_data = verify_resp.get("data", verify_resp) if isinstance(verify_resp, dict) else {}
                                if isinstance(verify_data, dict):
                                    errors = verify_data.get("errors", [])
                                    if errors and isinstance(errors, list) and len(errors) > 0:
                                        logger.warning(f"[NeSyS] SPARQL有{len(errors)}个语义错误，继续执行（已跳过LLM修正）")
                            except Exception:
                                pass
                            try:
                                query_result = await client.execute_sparql(sparql, instance_id=instance_id)
                                data = query_result.get("data", query_result) if isinstance(query_result, dict) else query_result
                                if isinstance(data, dict) and "data" in data:
                                    data = data["data"]
                                bindings = data.get("bindings", data.get("results", [])) if isinstance(data, dict) else []
                                count = len(bindings) if isinstance(bindings, list) else 0
                                return {
                                    "step": i + 1,
                                    "description": step.get("description", f"查询 {i+1}"),
                                    "sparql": sparql,
                                    "purpose": step.get("purpose", ""),
                                    "success": True, "result_count": count,
                                    "results": bindings if isinstance(bindings, list) else [],
                                }
                            except Exception as e:
                                return {
                                    "step": i + 1,
                                    "description": step.get("description", f"查询 {i+1}"),
                                    "sparql": sparql,
                                    "purpose": step.get("purpose", ""),
                                    "success": False, "error": str(e), "results": [],
                                }

                        # ★ 查询执行（含 rdf:type 防御）
                        # complementary_query: 始终执行（可并行）
                        # primary_match/relaxed_match/fallback_browse: 有结果后检查是否同类查询（串行）
                        _SKIPPABLE_PURPOSES = {"relaxed_match", "fallback_browse"}

                        # 检查是否所有步骤都是 complementary_query（可安全并行）
                        all_complementary = all(
                            step.get("purpose", "") == "complementary_query"
                            for _, step in valid_steps
                        )

                        if all_complementary and len(valid_steps) > 1:
                            # ★ 并行执行所有 complementary_query 步骤
                            logger.info(f"[Agent] 并行执行 {len(valid_steps)} 个 complementary_query 步骤")
                            parallel_results = await asyncio.gather(
                                *[execute_one_step(i, step) for i, step in valid_steps]
                            )
                            for result in parallel_results:
                                query_results.append(result)
                                if result.get("success") and result.get("result_count", 0) > 0:
                                    total_bindings += result["result_count"]
                                    if not sparql_query:
                                        sparql_query = result.get("sparql", "")
                        else:
                            # ★ 串行执行（渐进式策略需要根据前一步结果决定是否跳过）
                            _prev_target_classes = set()
                            for i, step in valid_steps:
                                purpose = step.get("purpose", "")
                                if total_bindings > 0 and purpose in _SKIPPABLE_PURPOSES:
                                    # ★ 防御检查：目标类不同 → 即使 purpose 是 relaxed 也执行
                                    current_classes = _extract_rdf_type_from_sparql(step.get("sparql", ""))
                                    if current_classes and not current_classes.issubset(_prev_target_classes):
                                        logger.info(
                                            f"[Agent] 防御执行 step {i+1}: 查询了新类 {current_classes}，"
                                            f"之前 {_prev_target_classes}，不跳过"
                                        )
                                    else:
                                        logger.info(f"[Agent] 跳过查询 {i+1}（渐进放宽: 已有 {total_bindings} 条结果，跳过同类 fallback）: {step.get('description', '')}")
                                        continue

                                result = await execute_one_step(i, step)
                                query_results.append(result)
                                _prev_target_classes.update(_extract_rdf_type_from_sparql(step.get("sparql", "")))
                                if result.get("success") and result.get("result_count", 0) > 0:
                                    total_bindings += result["result_count"]
                                    if not sparql_query:
                                        sparql_query = result.get("sparql", "")

                        # 按步骤号排序结果（并行执行后顺序可能乱）
                        query_results.sort(key=lambda r: r.get("step", 0))

                        for r in query_results:
                            s = r.get("step", 0)
                            if r.get("success"):
                                yield _sse_event({"type": "step_done", "step": f"query_{s}", "success": True,
                                                   "data": {"sparql": r.get("sparql", ""), "result_count": r.get("result_count", 0)},
                                                   "message": f"查询完成: {r.get('result_count', 0)} 条结果"})
                            else:
                                yield _sse_event({"type": "step_done", "step": f"query_{s}", "success": False,
                                                   "message": f"查询失败: {r.get('error', '')}"})

                        logger.info(f"[Agent] 渐进式查询完成: {len(query_results)} 个查询, 总结果数={total_bindings}")

                        # ★ 主查询成功后图谱扩展：从结果实体沿关系链遍历，找根因
                        if total_bindings > 0 and is_sparql_intent:
                            entity_name = None
                            name_vars = []
                            other_vars = []

                            # 策略 1a: 从查询结果 bindings 中提取（name/label 类变量优先）
                            for qr in query_results:
                                if qr.get("result_count", 0) <= 0:
                                    continue
                                results = qr.get("results", [])
                                if not results:
                                    continue
                                for binding in results:
                                    if not isinstance(binding, dict):
                                        continue
                                    for var, val in binding.items():
                                        # SPARQL 结果中的值可能是 dict({"type":"literal","value":"xxx"}) 或纯字符串
                                        if isinstance(val, dict):
                                            val = val.get("value", "")
                                        if not val or not isinstance(val, str) or len(val) < 2:
                                            continue
                                        if not any('一' <= c <= '鿿' for c in val):
                                            continue
                                        var_lower = var.lower()
                                        if any(kw in var_lower for kw in ('name', '名称', 'code', '编号', 'label', 'station', 'id')):
                                            name_vars.append(val)
                                        else:
                                            other_vars.append(val)
                                # 策略 1b 先跑: 从 SPARQL 文本中提取（LLM 常把实体名写死为字面量）
                                # 如 `?user ont:user_name "张三"` — "张三"不在 SELECT 变量中，只能从文本找
                                sparql_names = []
                                for qr in query_results:
                                    sparql = qr.get("sparql", "")
                                    m = re.findall(r'[\"]([一-鿿]{2,})[\"]', sparql)
                                    if not m:
                                        m = re.findall(r'(?:FILTER|CONTAINS).*?[\"]([一-鿿]{2,})[\"]', sparql)
                                    if m:
                                        sparql_names.extend(m)
                                # 合并 name_vars + sparql_names，选最佳匹配
                                candidates = list(name_vars) + list(sparql_names)
                                if candidates:
                                    # 优先级: 连续子串匹配 > 单字重叠度高 > 第一个
                                    best_n, best_score = None, -1
                                    for n in candidates:
                                        if n in question:
                                            score = 1000 + len(n)
                                        else:
                                            score = sum(1 for c in n if c in question)
                                        if score > best_score:
                                            best_n, best_score = n, score
                                    entity_name = best_n or candidates[0]
                                    break
                            if entity_name:
                                logger.info(f"[Agent] 从查询结果提取实体名: '{entity_name}'")

                            # 策略 1c: 从 other_vars 中选与问题重合度最高的（最后兜底）
                            if not entity_name and other_vars:
                                best, best_overlap = None, 0
                                for v in other_vars:
                                    overlap = sum(1 for c in v if c in question)
                                    if overlap > best_overlap or (overlap == best_overlap and best and len(v) < len(best)):
                                        best, best_overlap = v, overlap
                                if best:
                                    entity_name = best

                            # 策略 1d: 从用户问题中提取（最终兜底）
                            if not entity_name:
                                # 提取问题中被引号包围的文本、或第一个不含疑问词的中文短语
                                import re as _re_ent
                                q_ent = _re_ent.findall(r'["“]([^"”]{2,})["”]', question)
                                if q_ent:
                                    entity_name = q_ent[0]
                                else:
                                    # 去掉疑问词后取最长中文片段
                                    cleaned = _re_ent.sub(
                                        r'(?:什么是|请问|查询|帮我查|帮我|我想知道|怎么回事|如何|怎么|为什么|'
                                        r'是否|是不是|有没有|是吗|呢|吗|？|\?)',
                                        '', question
                                    ).strip()
                                    chinese_segments = _re_ent.findall(r'[一-鿿]{3,}', cleaned)
                                    if chinese_segments:
                                        entity_name = max(chinese_segments, key=len)

                            if entity_name:
                                logger.info(f"[Agent] 图谱扩展: 实体名='{entity_name}'")
                                try:
                                    escaped = entity_name.replace('\\', '\\\\').replace('"', '\\"')

                                    # ★ 从计划第一步 SPARQL 提取锚点类（主实体类），限制 wildcard 种子范围
                                    # 避免 CONTAINS 匹配到关联实体（如 LandAuction 的 bid_winner 也含实体名）
                                    # 导致 visited_uris 初始包含所有关联实体 → BFS neighbor 全部命中 visited → 0 新实体
                                    anchor_class_iris = set()
                                    for step in plan.get("steps", [])[:1]:
                                        anchor_class_iris.update(
                                            _extract_rdf_type_from_sparql(step.get("sparql", ""))
                                        )
                                    if anchor_class_iris:
                                        class_conditions = " UNION ".join(
                                            f"{{ ?instance a <{c}> }}" for c in anchor_class_iris
                                        )
                                        class_filter_block = f"  {{ {class_conditions} }}\n"
                                        logger.info(
                                            f"[Agent] 图谱扩展种子锚定: "
                                            f"{len(anchor_class_iris)} 个锚点类"
                                        )
                                    else:
                                        class_filter_block = ""

                                    wildcard_sparql = (
                                        f"SELECT DISTINCT ?instance ?class WHERE {{\n"
                                        f"{class_filter_block}"
                                        f"  ?instance ?p ?name .\n"
                                        f"  FILTER(isLiteral(?name) && CONTAINS(?name, \"{escaped}\"))\n"
                                        f"  OPTIONAL {{ ?instance a ?class }}\n"
                                        f"}} LIMIT 20"
                                    )
                                    wc_result = await client.execute_sparql(wildcard_sparql, instance_id=instance_id)
                                    wc_data = wc_result.get("data", wc_result) if isinstance(wc_result, dict) else {}
                                    if isinstance(wc_data, dict) and "data" in wc_data:
                                        wc_data = wc_data["data"]
                                    wc_bindings = wc_data.get("bindings", wc_data.get("results", [])) if isinstance(wc_data, dict) else []

                                    if not wc_bindings:
                                        # 模糊匹配兜底：渐进去掉末尾中文字符逐一尝试
                                        # 如 "光明小区台区" → 先试 CONTAINS "光明小区台区"（已有）
                                        # 逐一缩短：→ "光明小区台" → "光明小区" → "光明小"
                                        for trim_n in range(1, 4):
                                            candidate = entity_name.rstrip()
                                            for _ in range(trim_n):
                                                if candidate and len(candidate) >= 3 and '一' <= candidate[-1] <= '鿿':
                                                    candidate = candidate[:-1]
                                            if not candidate or len(candidate) < 2 or candidate == entity_name:
                                                continue
                                            logger.info(f"[Agent] 模糊兜底 try-{trim_n}: '{candidate}'")
                                            fz_esc = candidate.replace('\\', '\\\\').replace('"', '\\"')
                                            fz_sparql = (
                                                f"SELECT DISTINCT ?instance ?class WHERE {{\n"
                                                f"{class_filter_block}"
                                                f"  ?instance ?p ?name .\n"
                                                f"  FILTER(isLiteral(?name) && CONTAINS(?name, \"{fz_esc}\"))\n"
                                                f"  OPTIONAL {{ ?instance a ?class }}\n"
                                                f"}} LIMIT 20"
                                            )
                                            fz_result = await client.execute_sparql(fz_sparql, instance_id=instance_id)
                                            fz_data = fz_result.get("data", fz_result) if isinstance(fz_result, dict) else {}
                                            if isinstance(fz_data, dict) and "data" in fz_data:
                                                fz_data = fz_data["data"]
                                            wc_bindings = fz_data.get("bindings", fz_data.get("results", [])) if isinstance(fz_data, dict) else []
                                            if wc_bindings:
                                                logger.info(f"[Agent] 模糊匹配兜底成功: '{candidate}' → {len(wc_bindings)} 条")
                                                break

                                    if wc_bindings:
                                        graph_max_hops = await _resolve_graph_max_hops(client)
                                        exp_bindings, exp_count, exp_entry, exp_events = await _run_graph_expansion(
                                            client, instance_id, schema,
                                            schema.get("tdb2_actual_predicates", []),
                                            wc_bindings, len(plan.get("steps", [])), graph_max_hops
                                        )
                                        for ev in exp_events:
                                            yield _sse_event(ev)
                                        if exp_entry:
                                            total_bindings += exp_count
                                            graph_expansion_results = exp_bindings
                                            query_results.append(exp_entry)
                                        elif exp_count == 0:
                                            logger.info(f"[Agent] 图谱扩展: 种子实体无关联关系（对象属性边为空），跳过拓展分析")
                                    else:
                                        logger.info(f"[Agent] 图谱扩展: 全文搜索未找到 '{entity_name}'，跳过")
                                except Exception as expand_ex:
                                    import traceback as _tb
                                    logger.warning(f"[Agent] 主查询后图谱扩展失败: {expand_ex}\n{_tb.format_exc()}")
                            else:
                                logger.info("[Agent] 图谱扩展: 无法提取实体名，跳过")

                    # 3c. 兜底查询触发条件：
                    # 仅当所有 SPARQL 步骤均返回 0 结果时才触发
                    # 渐进式策略保证后续步骤是同一目标的放宽查询，任一步骤有结果即说明找到了相关数据
                    if total_bindings == 0 and is_sparql_intent:
                        actual_classes = schema.get("tdb2_actual_classes", [])
                        actual_preds = schema.get("tdb2_actual_predicates", [])

                        # 从失败的主查询或用户问题中提取实体名称，用于兜底查询的精准过滤
                        entity_search_name = None
                        import re as _re_fb

                        # 方式1：从失败的 SPARQL 查询中提取
                        primary_failed = len(query_results) > 0
                        if primary_failed:
                            for qr in query_results:
                                failed_sparql = qr.get("sparql", "")
                                # 匹配 CONTAINS/REGEX 模式
                                m = _re_fb.search(r'(?:CONTAINS|REGEX)\s*\(\s*\?\w+\s*,\s*"([^"]+)"', failed_sparql)
                                if m:
                                    entity_search_name = m.group(1)
                                    break
                                # 匹配 = 精确匹配模式
                                m = _re_fb.search(r'FILTER\s*\(\s*\?\w+\s*=\s*"([^"]+)"', failed_sparql)
                                if m:
                                    entity_search_name = m.group(1)
                                    break
                                m = _re_fb.search(r'FILTER\s*\(\s*"([^"]+)"\s*=\s*\?\w+', failed_sparql)
                                if m:
                                    entity_search_name = m.group(1)
                                    break
                                # 匹配 STR(?var) = "value"
                                m = _re_fb.search(r'STR\s*\(\s*\?\w+\s*\)\s*=\s*"([^"]+)"', failed_sparql)
                                if m:
                                    entity_search_name = m.group(1)
                                    break
                                # 匹配直接三元组值中的中文实体名（排除 BIND 内的赋值）
                                raw_triple_matches = list(_re_fb.finditer(
                                    r'\w+:\w+\s+"([^"]*[一-鿿][^"]*)"',
                                    failed_sparql
                                ))
                                triple_vals = []
                                for rm in raw_triple_matches:
                                    before = failed_sparql[max(0, rm.start() - 20):rm.start()]
                                    if not _re_fb.search(r'BIND\s*\(\s*$', before):
                                        triple_vals.append(rm.group(1))
                                if triple_vals:
                                    triple_vals.sort(key=len, reverse=True)
                                    entity_search_name = triple_vals[0]
                                    break
                            if entity_search_name:
                                logger.info(f"[Agent] 从 SPARQL 中提取到搜索名称: '{entity_search_name}'")
                            else:
                                logger.info(f"[Agent] 未能从 SPARQL 中提取搜索名称")

                        # 方式2：从用户问题中提取（LLM 未生成 SPARQL 或 SPARQL 中无中文名称时兜底）
                        if not entity_search_name:
                            # 匹配中文公司/组织名：XX有限(责任)公司、XX股份有限公司、XX集团、XX银行等
                            m = _re_fb.search(
                                r'([一-鿿]{2,}'
                                r'(?:有限(?:责任)?公司|股份有限公司|集团(?:有限)?公司|'
                                r'有限责任公司|（?:集团）?有限公司|有限公司|公司|银行|保险|基金|证券|信托|'
                                r'医院|大学|学院|研究院|研究所|中心|平台|系统|项目)'
                                r')',
                                question
                            )
                            if m:
                                entity_search_name = m.group(1)
                                logger.info(f"[Agent] 从用户问题中提取到搜索名称: '{entity_search_name}'")
                            else:
                                logger.info(f"[Agent] 未能从用户问题中提取搜索名称，兜底查询将不添加名称过滤")

                        if actual_classes and actual_preds:
                            yield _sse_event({"type": "step", "step": "schema_probe",
                                               "message": "主查询未找到目标实体，正在用 TDB2 实际数据结构构建兜底查询..."})
                            try:
                                # 找到业务类（排除 owl/rdfs/Resource 等）
                                business_classes = [c for c in actual_classes
                                                    if "owl" not in c.lower()
                                                    and "rdfs" not in c.lower()
                                                    and "Resource" not in c]
                                if business_classes:
                                    # ★ 策略0（优先）：如果提取到实体名称，直接全文搜索所有字面量（绕过属性名不匹配问题）
                                    probe_sparql = None
                                    pcount = 0
                                    pbindings = []

                                    if entity_search_name:
                                        escaped_name = entity_search_name.replace('\\', '\\\\').replace('"', '\\"')
                                        # 模糊匹配：去掉公司后缀以提高命中率
                                        fuzzy_name = entity_search_name.replace("有限公司", "").replace("股份有限公司", "")
                                        escaped_fuzzy = fuzzy_name.replace('\\', '\\\\').replace('"', '\\"')
                                        text_search_sparql = (
                                            f"SELECT DISTINCT ?instance ?class ?name WHERE {{\n"
                                            f"  ?instance ?p ?name .\n"
                                            f"  FILTER(isLiteral(?name) && (CONTAINS(?name, \"{escaped_name}\") || CONTAINS(?name, \"{escaped_fuzzy}\")))\n"
                                            f"  OPTIONAL {{ ?instance a ?class }}\n"
                                            f"}} LIMIT 30"
                                        )
                                        try:
                                            probe_query_result = await client.execute_sparql(text_search_sparql, instance_id=instance_id)
                                            pdata = probe_query_result.get("data", probe_query_result) if isinstance(probe_query_result, dict) else probe_query_result
                                            if isinstance(pdata, dict) and "data" in pdata:
                                                pdata = pdata["data"]
                                            pbindings = pdata.get("bindings", pdata.get("results", [])) if isinstance(pdata, dict) else []
                                            pcount = len(pbindings) if isinstance(pbindings, list) else 0
                                            if pcount > 0:
                                                probe_sparql = text_search_sparql
                                                logger.info(f"[Agent] 全文搜索兜底成功: '{entity_search_name}' 匹配 {pcount} 条结果")
                                            else:
                                                logger.info(f"[Agent] 全文搜索未找到 '{entity_search_name}'，尝试类级别兜底...")
                                        except Exception as probe_ex:
                                            logger.warning(f"[Agent] 全文搜索失败: {probe_ex}")

                                    # ★ 策略1（降级）：类级别兜底查询（全文搜索未找到或未执行时降级）
                                    if pcount == 0:
                                        # 收集描述性属性（用于辅助展示）
                                        desc_preds = []
                                        for p in actual_preds:
                                            p_lower = p.lower()
                                            if any(kw in p_lower for kw in ("category", "分类", "remark", "备注", "client", "客户", "phase", "阶段", "settlement", "结算", "description", "描述", "special", "特殊", "applicable", "适用")):
                                                desc_preds.append(p)

                                        prop_optionals = ""
                                        prop_vars = ""
                                        for idx, dp in enumerate(desc_preds[:6]):
                                            local_name = dp.split("#")[-1] if "#" in dp else dp.split("/")[-1]
                                            prop_optionals += f"\n    OPTIONAL {{ ?instance <{dp}> ?{local_name} }}"
                                            prop_vars += f" ?{local_name}"

                                        escaped_name = entity_search_name.replace('\\', '\\\\').replace('"', '\\"') if entity_search_name else ""

                                        if entity_search_name:
                                            # 有实体名：通配属性匹配 ?instance ?nameProp ?name，
                                            # 避免不同类用不同属性存名称（SID_CORP_NAME / IPO_CORP_NAME / fd_company 等）
                                            values_clause = " ".join(f"<{c}>" for c in business_classes)
                                            probe_sparql = (
                                                f"SELECT DISTINCT ?instance ?class ?name{prop_vars} WHERE {{\n"
                                                f"  ?instance a ?class .\n"
                                                f"  VALUES ?class {{ {values_clause} }}\n"
                                                f"  ?instance ?nameProp ?name .\n"
                                                f"  FILTER(isLiteral(?name) && CONTAINS(?name, \"{escaped_name}\"))\n"
                                                f"{prop_optionals}\n"
                                                f"}} LIMIT 30"
                                            )
                                        elif len(business_classes) <= 5:
                                            values_clause = " ".join(f"<{c}>" for c in business_classes)
                                            probe_sparql = (
                                                f"SELECT DISTINCT ?instance ?class ?name{prop_vars} WHERE {{\n"
                                                f"  ?instance a ?class .\n"
                                                f"  VALUES ?class {{ {values_clause} }}\n"
                                                f"  FILTER(!isBlank(?instance))\n"
                                                f"  OPTIONAL {{ ?instance rdfs:label ?name }}\n"
                                                f"{prop_optionals}\n"
                                                f"}} LIMIT 30"
                                            )
                                        else:
                                            probe_sparql = (
                                                f"SELECT DISTINCT ?instance ?class ?name{prop_vars} WHERE {{\n"
                                                f"  ?instance a <{business_classes[0]}> .\n"
                                                f"  FILTER(!isBlank(?instance))\n"
                                                f"  OPTIONAL {{ ?instance rdfs:label ?name }}\n"
                                                f"{prop_optionals}\n"
                                                f"}} LIMIT 30"
                                            )

                                        try:
                                            probe_query_result = await client.execute_sparql(probe_sparql, instance_id=instance_id)
                                            pdata = probe_query_result.get("data", probe_query_result) if isinstance(probe_query_result, dict) else probe_query_result
                                            if isinstance(pdata, dict) and "data" in pdata:
                                                pdata = pdata["data"]
                                            pbindings = pdata.get("bindings", pdata.get("results", [])) if isinstance(pdata, dict) else []
                                            pcount = len(pbindings) if isinstance(pbindings, list) else 0
                                        except Exception as probe_ex:
                                            logger.warning(f"[Agent] 类级别兜底查询失败: {probe_ex}")
                                            pcount = 0
                                            pbindings = []

                                    if pcount > 0:
                                        total_bindings = pcount
                                        query_results.append({
                                            "step": len(plan.get("steps", [])) + 1,
                                            "description": "TDB2 Schema 兜底查询",
                                            "sparql": probe_sparql,
                                            "purpose": "probe_fallback",
                                            "success": True, "result_count": pcount,
                                            "results": pbindings,
                                            "probe_info": {
                                                "actual_classes": business_classes[:10],
                                                "actual_predicates": actual_preds[:20],
                                            },
                                        })
                                        sparql_query = probe_sparql
                                        logger.info(f"[Agent] 兜底查询成功: {pcount} 条结果")

                                    # ★ 兜底路径图谱扩展
                                    if pcount > 0 and pbindings:
                                        try:
                                            graph_max_hops = await _resolve_graph_max_hops(client)
                                            exp_bindings, exp_count, exp_entry, exp_events = await _run_graph_expansion(
                                                client, instance_id, schema, actual_preds,
                                                pbindings, len(plan.get("steps", [])), graph_max_hops
                                            )
                                            for ev in exp_events:
                                                yield _sse_event(ev)
                                            if exp_entry:
                                                total_bindings += exp_count
                                                graph_expansion_results = exp_bindings
                                                query_results.append(exp_entry)
                                        except Exception as expand_ex:
                                            logger.warning(f"[Agent] 图谱扩展失败: {expand_ex}")

                                    # 统一输出兜底结果（无论策略0或策略1）
                                    expand_info = f"+ {len(graph_expansion_results)} 条关联" if graph_expansion_results else ""
                                    yield _sse_event({
                                            "type": "step_done", "step": "schema_probe", "success": True,
                                            "data": {"actual_classes": business_classes[:10],
                                                    "actual_predicates": actual_preds[:20],
                                                    "probe_result_count": pcount,
                                                    "graph_expand_count": len(graph_expansion_results)},
                                            "message": f"探测到 {len(business_classes)} 个业务类、{len(actual_preds)} 个业务属性，兜底查询: {pcount} 条结果{expand_info}"
                                        })
                                else:
                                    yield _sse_event({"type": "step_done", "step": "schema_probe", "success": True,
                                                       "message": "本体实例中无业务类（可能仅含 TBox 定义）"})
                            except Exception as probe_err:
                                logger.warning(f"[Agent] Schema Probe 失败: {probe_err}")
                                yield _sse_event({"type": "step_done", "step": "schema_probe", "success": False,
                                                   "message": f"Schema 探测失败: {probe_err}"})
                        else:
                            # TDB2 探测数据在首次 Schema 加载时已获取，此处无额外数据，跳过重试
                            yield _sse_event({"type": "step_done", "step": "schema_probe", "success": True,
                                               "message": "TDB2 探测数据不可用（首次 Schema 加载已尝试），跳过兜底查询"})

                # 3b. 低置信度兜底：意图非 sparql_query 时，自动尝试查询本体中核心类的实例
                elif is_low_confidence_fallback:
                    logger.info(f"[Agent] 低置信度兜底: intent={intent_result['intent']}, confidence={intent_result['confidence']}，尝试兜底查询")
                    yield _sse_event({"type": "step", "step": "query_fallback", "message": "正在尝试查询本体知识库..."})
                    try:
                        # 生成兜底 SPARQL：查询本体中所有类的实例概览
                        fallback_sparql = _generate_fallback_sparql(schema)
                        if fallback_sparql:
                            fallback_sparql = _fix_sparql_with_schema(fallback_sparql, schema)
                            query_result = await client.execute_sparql(fallback_sparql, instance_id=instance_id)
                            data = query_result.get("data", query_result) if isinstance(query_result, dict) else query_result
                            if isinstance(data, dict) and "data" in data:
                                data = data["data"]
                            bindings = data.get("bindings", data.get("results", [])) if isinstance(data, dict) else []
                            count = len(bindings) if isinstance(bindings, list) else 0
                            if count > 0:
                                total_bindings = count
                                query_results.append({
                                    "step": 0, "description": "兜底查询",
                                    "sparql": fallback_sparql, "purpose": "fallback_browse",
                                    "success": True, "result_count": count, "results": bindings,
                                })
                                sparql_query = fallback_sparql
                            yield _sse_event({"type": "step_done", "step": "query_fallback", "success": True,
                                               "data": {"sparql": fallback_sparql, "result_count": count},
                                               "message": f"兜底查询完成: {count} 条结果"})
                        else:
                            yield _sse_event({"type": "step_done", "step": "query_fallback", "success": True,
                                               "message": "无可用兜底查询"})
                    except Exception as e:
                        logger.warning(f"[Agent] 兜底查询失败: {e}")
                        yield _sse_event({"type": "step_done", "step": "query_fallback", "success": False,
                                           "message": f"兜底查询失败: {e}"})

                # 5. 生成回答（流式）
                yield _sse_event({"type": "step", "step": "answer_generation", "message": "正在生成回答..."})

                if intent_result["intent"] == "knowledge_update":
                    # 知识更新意图：直接返回更新确认消息
                    confirm_msg = knowledge_update.get("confirmationMessage", "知识更新完成") if knowledge_update else "知识更新处理完成"
                    # 生成简要的更新确认回答
                    if knowledge_update and knowledge_update.get("applied"):
                        facts = knowledge_update.get("facts", [])
                        fact_details = []
                        for f in facts:
                            subj_label = f.get("subjectLabel", f.get("subjectIri", "?"))
                            pred_label = f.get("predicateLabel", f.get("predicateIri", "?"))
                            obj_val = f.get("objectValue", "?")
                            fact_details.append(f"  - {subj_label} {pred_label} {obj_val}")
                        details_text = "\n".join(fact_details)
                        answer = f"✅ {confirm_msg}\n\n更新内容:\n{details_text}"
                    else:
                        answer = f"⚠️ {confirm_msg}"
                    yield _sse_event({"type": "content", "content": answer})
                elif intent_result["intent"] == "sparql_query" or (query_results and any(r.get("result_count", 0) > 0 for r in query_results)):
                    # SPARQL 查询意图，或有兜底查询结果时：用完整的推理回答生成
                    intent_analysis = json.dumps(intent_result, ensure_ascii=False)
                    query_process = json.dumps({"plan": plan.get("plan"), "steps": len(plan.get("steps", [])), "explanation": plan.get("explanation", "")}, ensure_ascii=False)
                    results_text = json.dumps(query_results, ensure_ascii=False, indent=2) if query_results else "无查询结果"

                    system_prompt, answer_prompt_template = _resolve_answer_prompts()
                    use_v2 = _use_v2_prompt()

                    if use_v2:
                        graph_text = json.dumps(graph_expansion_results, ensure_ascii=False, indent=2) if graph_expansion_results else "（无图谱关联扩展结果）"
                        schema_summary = _format_ontology_summary(schema)
                        prompt = answer_prompt_template.format(
                            question=question, intent=intent_analysis,
                            query_process=query_process, results=results_text,
                            graph_expansion_results=graph_text,
                            schema_summary=schema_summary,
                        )
                    else:
                        prompt = answer_prompt_template.format(
                            question=question, intent=intent_analysis,
                            query_process=query_process, results=results_text,
                        )
                    messages = [
                        {"role": "system", "content": system_prompt},
                        {"role": "user", "content": prompt},
                    ]
                    if chat_history:
                        history_msgs = []
                        for msg in chat_history[-6:]:
                            if msg.get("role") in ("user", "assistant"):
                                history_msgs.append({"role": msg["role"], "content": msg["content"][:500]})
                        messages = history_msgs + messages

                    # ★ 缓冲检测推理链：先缓冲做检测，确认无推理后才开始流式输出
                    # 检测策略（优先级从高到低）：
                    #   1. 结构性检测 — 首个 ## 标题前有大量纯文本 → think
                    #   2. GLM/DS 模式匹配 — 命中已知 think 关键词 → think
                    detect_buffer = ""
                    full_answer = ""
                    stream_buffer = ""  # 流式输出缓冲：攒够长度/遇到断句再发送 SSE
                    thinking_detected = None  # None=检测中, True=有推理, False=无推理
                    BUFFER_THRESHOLD = 400
                    # 流式缓冲阈值：达到此长度或遇到断句标点才发送一次 SSE
                    STREAM_CHUNK_MIN = 100
                    # 自然断句标点：遇到这些字符后立即 flush buffer
                    SENTENCE_BREAK_RE = re.compile(r"[。！？\n]")
                    _THINK_PATTERNS = (
                        # GLM 编号章节 / 起草阶段 / 三明治自检
                        "分析请求", "分析查询结果", "构建回答", "精简和调整",
                        "起草第一层", "起草第二层", "起草第三层", "起草第",
                        "完善与格式化", "最终润色", "最终复核", "复核约束",
                        "约束检查", "输出规则检查",
                        "第二层：跳过", "第三层：",  # GLM 草稿中的 think 注释
                        # DeepSeek 开场白 / 任务自述 / 规则回顾 / 结构规划
                        "我们被要求", "我们被问到", "我们需要根据", "我需要根据",
                        "好的，用户", "好的，你", "按照系统指令", "我得先", "我先",
                        "查询结果中显示", "查询结果显示", "查询结果给出了",
                        "我们根据查询结果", "因此回答应该", "查询成功，返回",
                        "需要基于查询结果", "回答结构", "答案可以简洁",
                        "根据要求，我们", "所以结论应该是", "输出结构：",
                        "由于没有图谱扩展", "跳过拓展分析",
                        # prompt 泄露 / 格式检查
                        "系统指令", "第一句话必须是", "不能有.*分析",
                        "整体回答要", "语气要自然", "因此，直接说",
                    )
                    _THINK_PATTERN_RE = re.compile('|'.join(_THINK_PATTERNS))

                    _STRUCT_PREFIX_MIN = 30  # ## 前超过此长度的纯文本视为 think

                    streaming_failed = False
                    try:
                        async for content in stream_with_heartbeat(
                            _call_llm_stream(llm_params, messages=messages)
                        ):
                            if content.startswith(": "):
                                yield content
                                continue

                            full_answer += content

                            if thinking_detected is None:
                                detect_buffer += content

                                # ---- 策略1: 结构性检测（首个 ## 标题前的文本长度） ----
                                h2_match = re.search(r'##\s', detect_buffer)
                                if h2_match:
                                    prefix = detect_buffer[:h2_match.start()].strip()
                                    if len(prefix) >= _STRUCT_PREFIX_MIN:
                                        thinking_detected = True
                                        logger.info(f"[Agent] 结构性检测到推理链: ##前缀 {len(prefix)} 字符"
                                                    f"（\"{prefix[:60]}...\"）")
                                    else:
                                        thinking_detected = False
                                        logger.debug("[Agent] 结构性检测通过，开始流式输出")
                                        yield _sse_event({"type": "content", "content": detect_buffer})

                                # ---- 策略2: 关键词模式匹配（兜底，针对无 ## 标题的 think） ----
                                elif not thinking_detected:
                                    if _THINK_PATTERN_RE.search(detect_buffer[:250]):
                                        thinking_detected = True
                                        matched = _THINK_PATTERN_RE.search(detect_buffer[:250]).group()
                                        logger.info(f"[Agent] 模式匹配检测到推理链: \"{matched}\"")

                                # ---- 缓冲区满仍未判定 → 视为干净 ----
                                if thinking_detected is None and len(detect_buffer) >= BUFFER_THRESHOLD:
                                    thinking_detected = False
                                    logger.debug("[Agent] 缓冲检测通过，无推理链，开始流式输出")
                                    yield _sse_event({"type": "content", "content": detect_buffer})

                            elif thinking_detected is False:
                                stream_buffer += content
                                # flush 条件：达到最小长度 或 遇到断句标点
                                should_flush = len(stream_buffer) >= STREAM_CHUNK_MIN or bool(SENTENCE_BREAK_RE.search(stream_buffer))
                                if should_flush:
                                    yield _sse_event({"type": "content", "content": stream_buffer})
                                    stream_buffer = ""
                            # thinking_detected is True: suppress, accumulate in full_answer only
                        # flush 流结束后残留的 stream_buffer（仅在正常流式模式下）
                        if thinking_detected is False and stream_buffer:
                            yield _sse_event({"type": "content", "content": stream_buffer})

                        # 若检测到推理链，流结束后输出清洗文本
                        if thinking_detected and full_answer:
                            cleaned = _strip_answer_thinking(full_answer)
                            if cleaned and cleaned != full_answer:
                                yield _sse_event({"type": "content", "content": cleaned})
                                logger.info(f"[Agent] 答案推理链过滤完成: {len(full_answer)} -> {len(cleaned)} 字符")
                            elif cleaned:
                                yield _sse_event({"type": "content", "content": cleaned})
                        elif thinking_detected is None and full_answer:
                            # 输出太短未触发检测阈值（无推理链），直接输出
                            yield _sse_event({"type": "content", "content": full_answer})
                            logger.debug("[Agent] 答案未达检测阈值，直接输出")

                        # 决策审计用：记录流式生成完成的完整答案
                        answer = full_answer
                    except openai.APIConnectionError as e:
                        logger.warning(f"[Agent] 流式答案生成网络错误({type(e).__name__})，降级为非流式: {e}")
                        streaming_failed = True
                    except Exception as e:
                        error_msg = str(e).lower()
                        if any(kw in error_msg for kw in ("network", "connection", "timeout", "connect", "eof", "reset")):
                            logger.warning(f"[Agent] 流式答案生成网络错误({type(e).__name__})，降级为非流式: {e}")
                            streaming_failed = True
                        else:
                            raise

                    if streaming_failed:
                        answer = await _agent_direct_answer(question, intent_result, plan, llm_params)
                        answer = _strip_answer_thinking(answer)
                        yield _sse_event({"type": "content", "content": answer})
                else:
                    answer = await _agent_direct_answer(question, intent_result, plan, llm_params)
                    answer = _strip_answer_thinking(answer)
                    yield _sse_event({"type": "content", "content": answer})

                yield _sse_event({"type": "step_done", "step": "answer_generation", "success": True})

                # 6. 完成
                duration_ms = int((time.time() - start_time) * 1000)
                done_data = {
                    "intent": intent_result["intent"],
                    "sparqlQuery": sparql_query or None,
                    "confidence": 0.8 if query_results else 0.5,
                    "durationMs": duration_ms,
                }
                if knowledge_update:
                    done_data["knowledgeUpdate"] = knowledge_update
                    done_data["confidence"] = 0.9 if knowledge_update.get("applied") else 0.5
                yield _sse_event({
                    "type": "done",
                    "data": done_data,
                })

                # 决策审计埋点：QUERY（问答）/ INSERT（新增）/ UPDATE（修正）/ DELETE（删除）
                if intent_result["intent"] == "knowledge_update":
                    op = knowledge_update.get("operation") if knowledge_update else None
                    if op == "delete":
                        decision_type = "DELETE"
                    elif op == "add":
                        decision_type = "INSERT"
                    else:
                        decision_type = "UPDATE"  # correct 或未知
                else:
                    decision_type = "QUERY"
                _report_decision(
                    instance_id,
                    decision_type=decision_type,
                    scenario={"question": question},
                    reasoning={
                        "intent": intent_result.get("intent"),
                        "confidence": intent_result.get("confidence"),
                        "plan": plan.get("plan"),
                        "steps": len(plan.get("steps", [])),
                        "operation": knowledge_update.get("operation") if knowledge_update else None,
                    },
                    outcome={
                        "answer": answer or "",
                        "sparql": sparql_query or None,
                        "resultCount": total_bindings,
                        "applied": knowledge_update.get("applied") if knowledge_update else None,
                        "tripleCount": knowledge_update.get("tripleCount", 0) if knowledge_update else None,
                        "deletedCount": knowledge_update.get("deletedCount", 0) if knowledge_update else None,
                    },
                    confidence=done_data["confidence"],
                    duration_ms=duration_ms,
                    entities=_build_decision_entities(knowledge_update)
                        + _build_query_entities(query_results=query_results),
                    relationships=_build_query_relationships(query_results=query_results),
                    tenant_id=request.get("tenantId"),
                    actor_id=username,
                    model=llm_params.get("model_id") or llm_params.get("model"),
                    provider=llm_params.get("provider") or llm_params.get("provider_type"),
                )

            except Exception as e:
                logger.error(f"Agent 流式查询异常: {e}", exc_info=True)
                yield _sse_event({"type": "error", "message": f"查询失败: {str(e)}"})

        return StreamingResponse(generate(), media_type="text/event-stream")

    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"自然语言查询失败: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=f"自然语言查询失败: {str(e)}")
