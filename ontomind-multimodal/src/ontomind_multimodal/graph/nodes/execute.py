"""执行节点 — 按计划调用 QueryService（所有 Jena 访问均通过 QueryService 封装）"""
import asyncio

from langchain_core.messages import AIMessage
from langgraph.config import get_stream_writer

from ..state import AgentState
from ...utils.logger import get_logger

logger = get_logger(__name__)


async def execute_node(state: AgentState) -> dict:
    writer = get_stream_writer()
    writer({"type": "node_start", "node": "execute"})

    try:
        from ...services.query_service import QueryService
        from ...config import get_settings

        settings = get_settings()
        query_svc = QueryService(settings)

        plan_steps = state.get("plan_steps", [])
        kb_ids = state.get("selected_kb_ids", [])
        ontology_ids = state.get("ontology_kb_ids", [])
        graph_ids = state.get("graph_kb_ids", [])
        vector_ids = state.get("vector_kb_ids", [])
        query = state.get("user_query", "")
        model_key = state.get("model", "")

        sparql_results = []
        cypher_results = []
        vector_search_results = []
        query_results = {}

        for i, step in enumerate(plan_steps):
            step_type = step.get("step", "")
            writer({
                "type": "progress",
                "step": i + 1,
                "total": len(plan_steps),
                "description": step.get("description", ""),
            })

            if step_type in ("sparql_query", "multi_kb_sparql"):
                step_kb_ids = step.get("kb_ids", kb_ids)
                model_key = state.get("model", "")
                logger.info(f"[execute] step_kb_ids={step_kb_ids} (共{len(step_kb_ids)}个), query={query[:100]}")

                # 0. 探测 Schema（供后续 synthesize 和 generate_sparql 复用）
                schema_context = None
                try:
                    schema_result = await query_svc.probe_schema(step_kb_ids)
                    schema_context = schema_result.get("data", schema_result)
                    query_results["schema_context"] = schema_context
                except Exception as e:
                    logger.warning(f"Schema 探测失败: {e}")

                # 0a. Graph 展开：从问题关键词匹配类 → 标识属性重叠展开
                expansion_context = ""
                if schema_context:
                    classes = schema_context.get("classes", []) or []
                    obj_props = schema_context.get("objectProperties", []) or []
                    expansion_context = query_svc._build_graph_expansion_context(
                        query, classes, obj_props
                    )
                    if expansion_context:
                        logger.info(f"[execute] Graph 展开: 已生成展开上下文")

                # 1. 使用 LLM 将用户自然语言问题翻译为 SPARQL 查询
                user_sparql = None
                if model_key and query:
                    try:
                        user_sparql = await query_svc.generate_sparql(
                            query=query,
                            kb_ids=step_kb_ids,
                            model_key=model_key,
                            intent=state.get("intent", "sparql_query"),
                            schema_context=schema_context,
                            expansion_context=expansion_context,
                        )
                    except Exception as e:
                        logger.warning(f"LLM SPARQL 生成失败: {e}")

                # 2. 执行 LLM 生成的 SPARQL
                llm_sparql_has_results = False
                if user_sparql:
                    try:
                        result = await query_svc.jena.multi_kb_sparql(step_kb_ids, user_sparql)
                        data = result.get("data", {})
                        bindings = data.get("bindings", data.get("results", []))
                        llm_sparql_has_results = isinstance(bindings, list) and len(bindings) > 0
                        logger.info(f"[execute] LLM SPARQL 结果: has_results={llm_sparql_has_results}, count={len(bindings) if isinstance(bindings, list) else 'N/A'}, data_keys={list(data.keys()) if isinstance(data, dict) else 'N/A'}")
                        sparql_results.append({
                            "step": step_type,
                            "description": step.get("description"),
                            "query": user_sparql,
                            "success": data.get("success", False),
                            "data": data,
                        })
                    except Exception as e:
                        sparql_results.append({
                            "step": step_type,
                            "description": step.get("description"),
                            "success": False,
                            "error": str(e),
                        })

                # 3. 兜底查询（仅在 LLM SPARQL 无结果时执行）
                if not llm_sparql_has_results:
                    import re as _re_fb
                    entity_keywords = []
                    if user_sparql:
                        kw_matches = _re_fb.findall(r'CONTAINS\([^,]+,\s*"([^"]+)"', user_sparql, _re_fb.IGNORECASE)
                        entity_keywords.extend(kw_matches)
                        kw_matches2 = _re_fb.findall(r'REGEX\([^,]+,\s*"([^"]+)"', user_sparql, _re_fb.IGNORECASE)
                        entity_keywords.extend(kw_matches2)

                    cn_name_matches = _re_fb.findall(r'[一-鿿]{2,4}', query)
                    skip_words = {"查询", "搜索", "查找", "请问", "帮助", "帮我", "我要", "我想",
                                  "有没有", "是否有", "多少", "什么", "怎么", "如何", "哪个",
                                  "本月", "上月", "今天", "昨天", "电费", "账单", "金额", "数据",
                                  "用户", "客户", "统计", "列出", "分析", "知识库"}
                    for name in cn_name_matches:
                        if name not in skip_words and name not in entity_keywords:
                            entity_keywords.append(name)

                    classes = schema_context.get("classes", []) if schema_context else []
                    obj_props = schema_context.get("objectProperties", []) if schema_context else []

                    fallback_sparql = query_svc._generate_fallback_sparql(
                        classes, obj_props, entity_keywords if entity_keywords else None
                    )

                    fallback_has_results = False
                    if fallback_sparql:
                        try:
                            fb_result = await query_svc.jena.multi_kb_sparql(step_kb_ids, fallback_sparql)
                            fb_data = fb_result.get("data", fb_result) if isinstance(fb_result, dict) else {}
                            if isinstance(fb_data, dict) and "data" in fb_data:
                                fb_data = fb_data["data"]
                            fb_bindings = fb_data.get("results", fb_data.get("bindings", [])) if isinstance(fb_data, dict) else []
                            fb_count = len(fb_bindings) if isinstance(fb_bindings, list) else 0
                            fallback_has_results = fb_count > 0
                            sparql_results.append({
                                "step": step_type,
                                "description": f"兜底浏览查询（关键词: {', '.join(entity_keywords[:3]) if entity_keywords else '无'}）",
                                "query": fallback_sparql,
                                "success": True,
                                "data": fb_data if isinstance(fb_data, dict) else {},
                            })
                            logger.info(f"兜底查询完成: {fb_count} 条结果 (关键词: {entity_keywords[:3]})")
                        except Exception as fb_err:
                            logger.warning(f"兜底查询失败: {fb_err}")

                    if not fallback_has_results and entity_keywords:
                        for kw in entity_keywords[:3]:
                            try:
                                direct_sparql = (
                                    f"SELECT DISTINCT ?s ?p ?o WHERE {{"
                                    f"  ?s ?p ?o ."
                                    f"  FILTER(isLiteral(?o) && CONTAINS(LCASE(STR(?o)), \"{kw.lower()}\"))"
                                    f"}} LIMIT 30"
                                )
                                direct_result = await query_svc.jena.multi_kb_sparql(step_kb_ids, direct_sparql)
                                direct_data = direct_result.get("data", direct_result) if isinstance(direct_result, dict) else {}
                                if isinstance(direct_data, dict) and "data" in direct_data:
                                    direct_data = direct_data["data"]
                                direct_bindings = direct_data.get("results", direct_data.get("bindings", [])) if isinstance(direct_data, dict) else []
                                direct_count = len(direct_bindings) if isinstance(direct_bindings, list) else 0
                                if direct_count > 0:
                                    fallback_has_results = True
                                    sparql_results.append({
                                        "step": step_type,
                                        "description": f"直接字面量搜索（关键词: {kw}）",
                                        "query": direct_sparql,
                                        "success": True,
                                        "data": direct_data if isinstance(direct_data, dict) else {},
                                    })
                                    logger.info(f"直接字面量搜索找到 {direct_count} 条结果 (关键词: {kw})")
                                    break
                            except Exception as direct_err:
                                logger.warning(f"直接字面量搜索失败 (关键词: {kw}): {direct_err}")
                        if not fallback_has_results:
                            logger.info(f"直接字面量搜索也未找到结果 (关键词: {entity_keywords[:3]})")

                    if not fallback_has_results:
                        try:
                            schema_sparql = (
                                "SELECT DISTINCT ?class (COUNT(?s) AS ?cnt) "
                                "WHERE { ?s a ?class } GROUP BY ?class ORDER BY DESC(?cnt) LIMIT 20"
                            )
                            overview = await query_svc.jena.multi_kb_sparql(step_kb_ids, schema_sparql)
                            sparql_results.append({
                                "step": step_type,
                                "description": "Schema 概览（各类实例数统计）",
                                "success": overview.get("data", {}).get("success", False),
                                "data": overview.get("data", {}),
                            })
                        except Exception as e:
                            sparql_results.append({
                                "step": step_type,
                                "description": "Schema 概览",
                                "success": False,
                                "error": str(e),
                            })

                # 实体属性展开（始终执行）
                if step_type in ("sparql_query", "multi_kb_sparql"):
                    try:
                        import re as _re_expand
                        entity_keywords = []
                        for r in sparql_results:
                            q_text = r.get("query", "")
                            kw_matches = _re_expand.findall(r'CONTAINS\([^,]+,\s*"([^"]+)"', q_text, _re_expand.IGNORECASE)
                            entity_keywords.extend(kw_matches)
                            kw_matches2 = _re_expand.findall(r'REGEX\([^,]+,\s*"([^"]+)"', q_text, _re_expand.IGNORECASE)
                            entity_keywords.extend(kw_matches2)
                        cn_matches = _re_expand.findall(r'[一-鿿]{2,4}', query)
                        skip_words = {"查询", "搜索", "查找", "请问", "帮助", "帮我", "我要", "我想",
                                      "有没有", "是否有", "多少", "什么", "怎么", "如何", "哪个",
                                      "本月", "上月", "今天", "昨天", "电费", "账单", "金额", "数据",
                                      "用户", "客户", "统计", "列出", "分析", "知识库", "介绍一下", "有啥"}
                        for name in cn_matches:
                            if name not in skip_words and name not in entity_keywords:
                                entity_keywords.append(name)

                        all_entity_uris: set = set()
                        for r in sparql_results:
                            rdata = r.get("data", {})
                            rlist = rdata.get("results", rdata.get("bindings", [])) if isinstance(rdata, dict) else []
                            var_names = rdata.get("variables", []) if isinstance(rdata, dict) else []
                            first_var = var_names[0] if var_names else "s"
                            for row in (rlist if isinstance(rlist, list) else []):
                                for key in (first_var, "s", "instance", "subject", "student", "corp", "project"):
                                    s_val = row.get(key, "")
                                    if s_val and isinstance(s_val, str) and s_val.startswith("http"):
                                        all_entity_uris.add(s_val)
                                        break

                        if entity_keywords:
                            for kw in entity_keywords[:3]:
                                try:
                                    direct_sparql = (
                                        f"SELECT DISTINCT ?s ?p ?o WHERE {{"
                                        f"  ?s ?p ?o ."
                                        f"  FILTER(isLiteral(?o) && CONTAINS(LCASE(STR(?o)), \"{kw.lower()}\"))"
                                        f"}} LIMIT 30"
                                    )
                                    dresult = await query_svc.jena.multi_kb_sparql(step_kb_ids, direct_sparql)
                                    ddata = dresult.get("data", dresult) if isinstance(dresult, dict) else {}
                                    if isinstance(ddata, dict) and "data" in ddata:
                                        ddata = ddata["data"]
                                    dbindings = ddata.get("results", ddata.get("bindings", [])) if isinstance(ddata, dict) else []
                                    for b in (dbindings if isinstance(dbindings, list) else []):
                                        s_val = b.get("s", "")
                                        if s_val and isinstance(s_val, str) and s_val.startswith("http"):
                                            all_entity_uris.add(s_val)
                                    if isinstance(dbindings, list) and len(dbindings) > 0:
                                        logger.info(f"[execute] 实体定位搜索: kw='{kw}' → {len(dbindings)} 条匹配")
                                except Exception:
                                    pass

                        if all_entity_uris:
                            uris_list = list(all_entity_uris)[:20]
                            values_clause = " ".join(f"<{u}>" for u in uris_list)
                            expand_sparql = (
                                f"SELECT DISTINCT ?s ?p ?o WHERE {{"
                                f"  VALUES ?s {{ {values_clause} }}"
                                f"  ?s ?p ?o ."
                                f"}} LIMIT 300"
                            )
                            expand_result = await query_svc.jena.multi_kb_sparql(step_kb_ids, expand_sparql)
                            expand_data = expand_result.get("data", expand_result) if isinstance(expand_result, dict) else {}
                            if isinstance(expand_data, dict) and "data" in expand_data:
                                expand_data = expand_data["data"]
                            expand_bindings = expand_data.get("results", expand_data.get("bindings", [])) if isinstance(expand_data, dict) else []
                            expand_count = len(expand_bindings) if isinstance(expand_bindings, list) else 0
                            if expand_count > 0:
                                sparql_results.append({
                                    "step": step_type,
                                    "description": f"★ 属性展开查询（{len(uris_list)} 个实体，{expand_count} 条属性）",
                                    "query": expand_sparql,
                                    "success": True,
                                    "data": expand_data if isinstance(expand_data, dict) else {},
                                })
                                logger.info(f"[execute] 属性展开完成: {len(uris_list)} 个实体 → {expand_count} 条属性")

                            if expand_count > 0 and schema_context:
                                try:
                                    obj_prop_uris = set()
                                    if isinstance(schema_context, dict):
                                        obj_props_schema = schema_context.get("objectProperties", []) or []
                                        obj_prop_uris = {p.get("iri", "") for p in obj_props_schema if p.get("iri")}
                                    neighbor_uris: set = set()
                                    for b in expand_bindings:
                                        o_val = b.get("o", "")
                                        p_val = b.get("p", "")
                                        if o_val and isinstance(o_val, str) and o_val.startswith("http"):
                                            if p_val in obj_prop_uris or not obj_prop_uris:
                                                neighbor_uris.add(o_val)
                                    new_neighbors = neighbor_uris - all_entity_uris
                                    if new_neighbors:
                                        neighbor_list = list(new_neighbors)[:15]
                                        neighbor_values = " ".join(f"<{u}>" for u in neighbor_list)
                                        neighbor_sparql = (
                                            f"SELECT DISTINCT ?s ?p ?o WHERE {{"
                                            f"  VALUES ?s {{ {neighbor_values} }}"
                                            f"  ?s ?p ?o ."
                                            f"}} LIMIT 200"
                                        )
                                        nbr_result = await query_svc.jena.multi_kb_sparql(step_kb_ids, neighbor_sparql)
                                        nbr_data = nbr_result.get("data", nbr_result) if isinstance(nbr_result, dict) else {}
                                        if isinstance(nbr_data, dict) and "data" in nbr_data:
                                            nbr_data = nbr_data["data"]
                                        nbr_bindings = nbr_data.get("results", nbr_data.get("bindings", [])) if isinstance(nbr_data, dict) else []
                                        nbr_count = len(nbr_bindings) if isinstance(nbr_bindings, list) else 0
                                        if nbr_count > 0:
                                            sparql_results.append({
                                                "step": step_type,
                                                "description": f"★ 实体图遍历（1跳，{len(new_neighbors)} 个关联实体，{nbr_count} 条属性）",
                                                "query": neighbor_sparql,
                                                "success": True,
                                                "data": nbr_data if isinstance(nbr_data, dict) else {},
                                            })
                                            logger.info(f"[execute] 实体图遍历完成: {len(new_neighbors)} 个关联实体 → {nbr_count} 条属性")
                                except Exception as graph_err:
                                    logger.warning(f"[execute] 实体图遍历失败: {graph_err}")
                    except Exception as expand_err:
                        logger.warning(f"[execute] 属性展开失败: {expand_err}")

        # ================================================================
        # Graph KB: Cypher 查询管线
        # ================================================================
        if graph_ids:
            logger.info(f"[execute] 开始 Graph KB Cypher 管线: {len(graph_ids)} 个 KB, ids={[g[:12]+'...' for g in graph_ids]}")
            for gid in graph_ids:
                writer({
                    "type": "progress",
                    "step": len(sparql_results) + len(cypher_results) + 1,
                    "total": len(plan_steps) + len(graph_ids),
                    "description": f"查询图知识库 ({gid[:12]}...)",
                })

                # 1. 探测图 Schema
                graph_schema_context = None
                try:
                    gs_result = await query_svc.probe_graph_schema([gid])
                    graph_schema_context = gs_result
                    query_results["graph_schema_context"] = graph_schema_context
                except Exception as e:
                    logger.warning(f"[execute] 图 Schema 探测失败 kb={gid}: {e}")

                # 2. 【优先】兜底浏览查询 — 轻量本地查询，确保 LLM 超时前已有结果
                #    查询1: 标签+计数 / 查询2: 实体属性样本（让 synthesize 有实际数据可用）
                if graph_schema_context:
                    labels = graph_schema_context.get("labels", []) or []
                    if labels:
                        # 查询1: 各类实体数量统计
                        try:
                            count_cypher = (
                                "MATCH (n) RETURN DISTINCT labels(n) AS label, COUNT(n) AS count"
                            )
                            fb_result = await query_svc.jena.execute_graph_query(gid, count_cypher)
                            fb_data = fb_result.get("data", fb_result) if isinstance(fb_result, dict) else {}
                            if isinstance(fb_data, dict) and "data" in fb_data:
                                fb_data = fb_data["data"]
                            fb_cols = fb_data.get("columns", [])
                            fb_rows = fb_data.get("rows", [])
                            fb_total = fb_data.get("total", len(fb_rows) if isinstance(fb_rows, list) else 0)
                            cypher_results.append({
                                "step": "cypher_query",
                                "kb_id": gid,
                                "description": "兜底统计（标签+计数）",
                                "query": count_cypher,
                                "success": True,
                                "data": {"columns": fb_cols, "results": fb_rows, "total": fb_total},
                            })
                            logger.info(f"[execute] 兜底统计: kb={gid[:12]}... → {fb_total} 条")
                        except Exception as fb_err:
                            logger.warning(f"[execute] 兜底统计失败 kb={gid}: {fb_err}")

                        # 查询2: 各标签实体属性样本（最多30条，让LLM有实际数据可展示）
                        try:
                            sample_cypher = (
                                "MATCH (n) RETURN labels(n) AS label, properties(n) AS props LIMIT 30"
                            )
                            sm_result = await query_svc.jena.execute_graph_query(gid, sample_cypher)
                            sm_data = sm_result.get("data", sm_result) if isinstance(sm_result, dict) else {}
                            if isinstance(sm_data, dict) and "data" in sm_data:
                                sm_data = sm_data["data"]
                            sm_cols = sm_data.get("columns", [])
                            sm_rows = sm_data.get("rows", [])
                            sm_total = sm_data.get("total", len(sm_rows) if isinstance(sm_rows, list) else 0)
                            cypher_results.append({
                                "step": "cypher_query",
                                "kb_id": gid,
                                "description": "兜底样本（实体属性）",
                                "query": sample_cypher,
                                "success": True,
                                "data": {"columns": sm_cols, "results": sm_rows, "total": sm_total},
                            })
                            logger.info(f"[execute] 兜底样本: kb={gid[:12]}... → {sm_total} 条")
                        except Exception as sm_err:
                            logger.warning(f"[execute] 兜底样本失败 kb={gid}: {sm_err}")

                # 3. LLM 生成 Cypher（异步，可能被 stream 结束取消，不影响已有兜底结果）
                cypher = None
                if model_key and query:
                    try:
                        cypher = await asyncio.wait_for(
                            query_svc.generate_cypher(
                                query=query,
                                kb_ids=[gid],
                                model_key=model_key,
                                graph_schema_context=graph_schema_context,
                            ),
                            timeout=8.0,
                        )
                        logger.info(f"[execute] generate_cypher 返回: cypher={'有' if cypher else '无'} ({len(cypher) if cypher else 0} 字符)")
                    except asyncio.TimeoutError:
                        logger.warning(f"[execute] Cypher 生成超时 kb={gid[:12]}...，使用兜底结果")
                    except asyncio.CancelledError:
                        logger.warning(f"[execute] Cypher 生成被取消 kb={gid[:12]}...，使用兜底结果")
                    except Exception as e:
                        logger.warning(f"[execute] Cypher 生成异常 kb={gid}: {e}")

                # 4. 执行 LLM 生成的 Cypher（增强结果，仅当 LLM 成功返回时）
                if cypher:
                    try:
                        result = await query_svc.jena.execute_graph_query(gid, cypher)
                        data = result.get("data", result) if isinstance(result, dict) else {}
                        if isinstance(data, dict) and "data" in data:
                            data = data["data"]
                        cols = data.get("columns", [])
                        rows = data.get("rows", [])
                        total = data.get("total", len(rows) if isinstance(rows, list) else 0)
                        logger.info(f"[execute] Cypher 结果: kb={gid[:12]}..., has_results={total > 0}, rows={total}")
                        cypher_results.append({
                            "step": "cypher_query",
                            "kb_id": gid,
                            "description": f"图库查询 ({gid[:12]}...)",
                            "query": cypher,
                            "success": True,
                            "data": {"columns": cols, "results": rows, "total": total},
                        })
                    except Exception as e:
                        logger.warning(f"[execute] Cypher 执行异常 kb={gid}: {e}")
                        cypher_results.append({
                            "step": "cypher_query",
                            "kb_id": gid,
                            "description": f"图库查询 ({gid[:12]}...)",
                            "query": cypher,
                            "success": False,
                            "error": str(e),
                        })

        # ================================================================
        # Vector KB: 语义搜索管线
        # ================================================================
        if vector_ids:
            for vid in vector_ids:
                writer({
                    "type": "progress",
                    "step": len(sparql_results) + len(cypher_results) + len(vector_search_results) + 1,
                    "total": len(plan_steps) + len(graph_ids) + len(vector_ids),
                    "description": f"向量语义搜索 ({vid[:12]}...)",
                })

                try:
                    vs_result = await query_svc.jena.search_vector_kb(vid, query, top_k=5)
                    vs_data = vs_result.get("data", vs_result) if isinstance(vs_result, dict) else {}
                    if isinstance(vs_data, dict) and "data" in vs_data:
                        vs_data = vs_data["data"]
                    vs_results_list = vs_data.get("results", []) if isinstance(vs_data, dict) else []
                    vs_total = vs_data.get("total", len(vs_results_list)) if isinstance(vs_data, dict) else 0
                    logger.info(f"[execute] 向量搜索: kb={vid[:12]}... → {vs_total} 条结果")
                    vector_search_results.append({
                        "step": "vector_search",
                        "kb_id": vid,
                        "description": f"向量语义搜索 ({vid[:12]}...)",
                        "success": True,
                        "data": {"results": vs_results_list, "total": vs_total},
                    })
                except Exception as e:
                    logger.warning(f"[execute] 向量搜索失败 kb={vid}: {e}")
                    vector_search_results.append({
                        "step": "vector_search",
                        "kb_id": vid,
                        "description": f"向量语义搜索 ({vid[:12]}...)",
                        "success": False,
                        "error": str(e),
                    })

        writer({
            "type": "node_complete",
            "node": "execute",
            "summary": {
                "sparql_queries": len(sparql_results),
                "cypher_queries": len(cypher_results),
                "vector_searches": len(vector_search_results),
            },
        })

        return {
            "sparql_results": sparql_results,
            "cypher_results": cypher_results,
            "vector_search_results": vector_search_results,
            "query_results": query_results,
            "error": None,  # 清除旧 session checkpoint 残留的 error
            "messages": [
                AIMessage(
                    content=f"执行完成: {len(sparql_results)} SPARQL + {len(cypher_results)} Cypher + {len(vector_search_results)} 向量搜索"
                )
            ],
        }

    except BaseException as e:
        if not isinstance(e, (KeyboardInterrupt, SystemExit)):
            logger.warning(f"[execute] 节点异常退出: {type(e).__name__}: {e}")
        # 即使被取消，也返回已积累的结果
        return {
            "sparql_results": sparql_results,
            "cypher_results": cypher_results,
            "vector_search_results": vector_search_results,
            "query_results": query_results,
            "error": str(e),
            "status": "partial" if not isinstance(e, KeyboardInterrupt) else "failed",
            "messages": [
                AIMessage(
                    content=f"执行部分完成: {len(sparql_results)} SPARQL + {len(cypher_results)} Cypher + {len(vector_search_results)} 向量搜索"
                )
            ],
        }
