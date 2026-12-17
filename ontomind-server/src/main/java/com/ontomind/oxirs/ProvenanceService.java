package com.ontomind.oxirs;

import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.ontology.service.reasoning.Tdb2TenantManager;
import com.ontomind.oxirs.grpc.ForwardChainResponse;
import com.ontomind.oxirs.grpc.RuleInferredTriples;
import com.ontomind.oxirs.grpc.Triple;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.ReadWrite;
import org.apache.jena.rdf.model.*;
import org.apache.jena.reasoner.rulesys.GenericRuleReasoner;
import org.apache.jena.reasoner.rulesys.Rule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;

/**
 * SWRL rule provenance tracking service.
 * <p>
 * Captures per-rule inferred triples into dedicated named graphs
 * ({@code {ontologyId}:prov:rule:{ruleName}}) independently of the
 * main data model. All operations are best-effort: failures log a warning
 * but never propagate to the caller, ensuring zero impact on the main
 * reasoning/instantiation flow.
 * </p>
 *
 * <h3>Naming graph convention</h3>
 * <ul>
 *   <li>Main data: {@code {ontologyId}}</li>
 *   <li>Per-rule provenance: {@code {ontologyId}:prov:rule:{ruleName}}</li>
 * </ul>
 *
 * <h3>Coverage</h3>
 * <table>
 *   <tr><th>Path</th><th>Method</th><th>Trigger</th></tr>
 *   <tr><td>OxiRS round 1+2</td><td>{@link #captureOxiRS}</td><td>full rematerialization</td></tr>
 *   <tr><td>Jena 兜底</td><td>{@link #captureJena}</td><td>OxiRS unavailable</td></tr>
 *   <tr><td>Incremental add</td><td>{@link #captureIncremental}</td><td>data import / chat correction</td></tr>
 * </table>
 *
 * <p>多租户：所有读操作直接打开租户 Dataset 的 READ 事务；所有写操作统一提交到
 * {@link Tdb2TenantManager} 的租户单写线程串行执行，避免跨线程 begin/end 造成
 * TDB2 事务错乱。</p>
 */
public class ProvenanceService {

    private static final Logger log = LoggerFactory.getLogger(ProvenanceService.class);

    /** Named graph suffix for per-rule provenance data. */
    static final String PROV_RULE_PREFIX = ":prov:rule:";

    /** Named graph suffix for Pellet-inferred triples (single graph, not per-rule). */
    static final String PROV_PELLET_SUFFIX = ":prov:pellet";

    /** Named graph suffix for rules that executed but matched 0 data (marker only, no inferred triples). */
    static final String PROV_ZERO_HIT_SUFFIX = ":prov:zero-hit";

    /** 0 命中标记图的资源命名空间。 */
    private static final String ZERO_HIT_NS = "http://ontomind.org/ontology#";

    private final Tdb2TenantManager tenantManager;

    /**
     * @param tenantManager 租户 TDB2 数据集管理器（读用 getDataset，写走 inWrite 单写队列）
     */
    public ProvenanceService(Tdb2TenantManager tenantManager) {
        this.tenantManager = tenantManager;
    }

    // ============================================================
    //  Public capture API
    // ============================================================

    /**
     * Capture provenance from an OxiRS {@link ForwardChainResponse}.
     * <p>
     * Called after each OxiRS forward-chain round inside
     * {@code ReasoningService.materializeSwrlRules()}.
     *
     * @param tenantId   the tenant ID
     * @param ontologyId the ontology / named-graph ID
     * @param resp       the gRPC response (must contain per_rule_inferred)
     * @param replace    {@code true} = replace existing rule graphs (full remat);
     *                   {@code false} = append (incremental)
     */
    public void captureOxiRS(String tenantId, String ontologyId, ForwardChainResponse resp, boolean replace) {
        captureOxiRS(tenantId, ontologyId, resp, replace, null);
    }

    /**
     * Capture provenance from OxiRS with ontology schema-based validation guard.
     */
    public void captureOxiRS(String tenantId, String ontologyId, ForwardChainResponse resp, boolean replace, Model schemaModel) {
        if (resp.getPerRuleInferredCount() == 0) return;
        try {
            List<Map.Entry<String, Model>> entries = new ArrayList<>();
            for (RuleInferredTriples rit : resp.getPerRuleInferredList()) {
                // ★ 只记「新推断」：already-known（命中但结论已存在）不算推断，不再并入溯源图，
                //   使规则浏览「FC 命中」与测试规则弹窗的逐规则命中数口径一致（都只计新推断）。
                if (rit.getInferredTriplesCount() == 0) continue;
                String ruleName = sanitizeRuleName(rit.getRuleName());
                String graphUri = ontologyId + PROV_RULE_PREFIX + ruleName;
                Model m = convertGrpcTriples(rit.getInferredTriplesList());
                if (schemaModel != null) {
                    ReasoningService.filterInvalidInferredTriples(m, schemaModel, null, null);
                }
                if (m.isEmpty()) continue;
                entries.add(Map.entry(graphUri, m));
                log.info("[Prov] OxiRS rule '{}': {} triples → {}",
                        ruleName, m.size(), graphUri);
            }
            if (entries.isEmpty()) return;
            tenantManager.inWrite(tenantId, ds -> {
                for (Map.Entry<String, Model> e : entries) {
                    writeToNamedGraph(ds, e.getKey(), e.getValue(), replace);
                }
                return null;
            });
        } catch (Exception e) {
            log.warn("[Prov] OxiRS capture failed (main flow unaffected): {}", e.getMessage());
        }
    }

    /**
     * Capture provenance from the Jena 兜底 path via iterative per-rule attribution.
     * <p>
     * Because Jena's {@link GenericRuleReasoner} runs all rules together, we re-run
     * each rule in isolation against the base snapshot to determine which rule produced
     * which triple. This is a pure read-then-write operation on provenance graphs
     * and does not touch the main data model.
     *
     * @param tenantId     the tenant ID
     * @param ontologyId   the ontology / named-graph ID
     * @param baseSnapshot a copy of the TDB2 model BEFORE any SWRL inference ran
     * @param fcJenaRules  the FC Jena rules (same list passed to the combined reasoner)
     * @param replace      see {@link #captureOxiRS}
     * @param maxRounds    max fixpoint rounds (typical: 5–10)
     */
    public void captureJena(String tenantId, String ontologyId, Model baseSnapshot, List<Rule> fcJenaRules,
                            boolean replace, int maxRounds) {
        if (fcJenaRules == null || fcJenaRules.isEmpty()) return;
        try {
            Map<String, Model> perRuleModels = runIterativeAttributionBounded(baseSnapshot, fcJenaRules, maxRounds);
            List<Map.Entry<String, Model>> entries = new ArrayList<>();
            for (var entry : perRuleModels.entrySet()) {
                if (entry.getValue().isEmpty()) continue;
                String graphUri = ontologyId + PROV_RULE_PREFIX + entry.getKey();
                entries.add(Map.entry(graphUri, entry.getValue()));
                log.info("[Prov] Jena rule '{}': {} triples → {}",
                        entry.getKey(), entry.getValue().size(), graphUri, replace);
            }
            if (entries.isEmpty()) return;
            tenantManager.inWrite(tenantId, ds -> {
                for (Map.Entry<String, Model> e : entries) {
                    writeToNamedGraph(ds, e.getKey(), e.getValue(), replace);
                }
                return null;
            });
        } catch (Exception e) {
            log.warn("[Prov] Jena capture failed (main flow unaffected): {}", e.getMessage());
        }
    }

    /**
     * Capture provenance from the incremental-add path.
     * <p>
     * Called from {@code IncrementalUpdateService.onTriplesAdded()} and
     * {@code loadTtlSnippet()}.  The caller has already run FC and has per-rule results.
     *
     * @param tenantId        the tenant ID
     * @param ontologyId      the ontology / named-graph ID
     * @param perRuleInferred rule name → inferred triples (Jena Model)
     * @param replace         {@code false} for incremental (append); {@code true} for full re-load
     */
    public void captureIncremental(String tenantId, String ontologyId, Map<String, Model> perRuleInferred,
                                   boolean replace) {
        if (perRuleInferred == null || perRuleInferred.isEmpty()) return;
        try {
            List<Map.Entry<String, Model>> entries = new ArrayList<>();
            for (var entry : perRuleInferred.entrySet()) {
                if (entry.getValue().isEmpty()) continue;
                String ruleName = sanitizeRuleName(entry.getKey());
                String graphUri = ontologyId + PROV_RULE_PREFIX + ruleName;
                entries.add(Map.entry(graphUri, entry.getValue()));
                log.info("[Prov] Incremental rule '{}': {} triples → {}",
                        ruleName, entry.getValue().size(), graphUri, replace);
            }
            if (entries.isEmpty()) return;
            tenantManager.inWrite(tenantId, ds -> {
                for (Map.Entry<String, Model> e : entries) {
                    writeToNamedGraph(ds, e.getKey(), e.getValue(), replace);
                }
                return null;
            });
        } catch (Exception e) {
            log.warn("[Prov] Incremental capture failed (main flow unaffected): {}", e.getMessage());
        }
    }

    /**
     * Record Pellet-inferred triples into a dedicated provenance graph
     * ({@code {ontologyId}:prov:pellet}).
     * <p>
     * 与 SWRL 的 per-rule provenance 不同，Pellet 只产出一个整体推断集合，故用单个图记录。
     * 重物化前 {@link #clearAllProvenance} 会把这些三元组从主图回放删除，保证 Pellet 推理幂等
     * （增量重灌时不残留旧推断）。best-effort：失败仅告警，不影响主推理流程。
     */
    public void recordPelletInferred(String tenantId, String ontologyId, Model inferred) {
        if (inferred == null || inferred.isEmpty()) return;
        try {
            String graphUri = ontologyId + PROV_PELLET_SUFFIX;
            tenantManager.inWrite(tenantId, ds -> {
                writeToNamedGraph(ds, graphUri, inferred, true);
                return null;
            });
            log.info("[Prov] Pellet inferred: {} triples → {}", inferred.size(), graphUri);
        } catch (Exception e) {
            log.warn("[Prov] Pellet capture failed (main flow unaffected): {}", e.getMessage());
        }
    }

    /**
     * 记录 BC（反向链）规则命中摘要到持久化溯源图，供后续结果跟踪参考。
     * <p>BC 是查询驱动、不物化三元组，故只记「规则名 → 命中」摘要，落到 {@code {ontologyId}:prov:bc-hits}
     * 单图，append 累加，不随查询结束丢失。best-effort：失败仅告警。</p>
     */
    public void recordBcRuleHits(String tenantId, String ontologyId, List<String> ruleNames) {
        if (ruleNames == null || ruleNames.isEmpty()) return;
        try {
            String graphUri = ontologyId + ":prov:bc-hits";
            java.util.List<String> sanitized = ruleNames.stream()
                    .map(ProvenanceService::sanitizeRuleName)
                    .filter(n -> !n.isBlank())
                    .distinct()
                    .collect(Collectors.toList());
            if (sanitized.isEmpty()) return;
            // 异步写：调用方（SPARQL 查询）处于 READ 事务内，同步拿写锁会死锁（READ 等写、写等 READ）。
            // 后台线程排队写，READ 释放后再写，互不阻塞。写事务内读旧值 +1，累加命中次数。
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    tenantManager.inWrite(tenantId, ds -> {
                        // 读旧值（若命名图已存在）到新模型累计 +1；最后 replaceNamedModel 显式写回，
                        // 避免 getNamedModel 在命名图不存在时返回「不挂 dataset 的空模型」导致 add 不持久化。
                        Model acc = ModelFactory.createDefaultModel();
                        if (ds.containsNamedModel(graphUri)) {
                            acc.add(ds.getNamedModel(graphUri));
                        }
                        Property hitProp = acc.createProperty("http://ontomind.org/ontology#bcHitCount");
                        for (String name : sanitized) {
                            Resource r = acc.createResource("http://ontomind.org/ontology#BcRule_" + name);
                            int cur = 0;
                            Statement old = acc.getProperty(r, hitProp);
                            if (old != null && old.getObject().isLiteral()) {
                                try { cur = old.getObject().asLiteral().getInt(); } catch (Exception ignored) {}
                            }
                            acc.removeAll(r, hitProp, null);
                            acc.add(r, hitProp, acc.createTypedLiteral(cur + 1));
                        }
                        ds.replaceNamedModel(graphUri, acc);
                        return null;
                    });
                    log.info("[Prov] BC rule hits recorded: {} → {}", sanitized, graphUri);
                } catch (Exception e) {
                    log.warn("[Prov] BC rule hits record failed (main flow unaffected): {}", e.getMessage());
                }
            });
        } catch (Exception e) {
            log.warn("[Prov] BC rule hits record failed (main flow unaffected): {}", e.getMessage());
        }
    }

    /** 读取 BC 命中统计：规则名（sanitize 后可读名 → 命中次数）。 */
    public Map<String, Integer> getBcRuleHits(String tenantId, String ontologyId) {
        Map<String, Integer> hits = new LinkedHashMap<>();
        Dataset ds = tenantManager.getDataset(tenantId);
        ds.begin(ReadWrite.READ);
        try {
            String graphUri = ontologyId + ":prov:bc-hits";
            if (!ds.containsNamedModel(graphUri)) return hits;
            Model m = ds.getNamedModel(graphUri);
            Property hitProp = m.createProperty("http://ontomind.org/ontology#bcHitCount");
            ResIterator it = m.listSubjectsWithProperty(hitProp);
            while (it.hasNext()) {
                Resource r = it.nextResource();
                Statement s = r.getProperty(hitProp);
                if (s == null || !s.getObject().isLiteral()) continue;
                String uri = r.getURI() != null ? r.getURI() : "";
                String name = uri.contains("BcRule_") ? uri.substring(uri.indexOf("BcRule_") + "BcRule_".length()) : uri;
                int cnt = 0;
                try { cnt = s.getObject().asLiteral().getInt(); } catch (Exception ignored) {}
                hits.put(name, cnt);
            }
            it.close();
        } catch (Exception e) {
            log.warn("[Prov] BC rule hits read failed: {}", e.getMessage());
        } finally {
            ds.end();
        }
        return hits;
    }

    /**
     * 记录「执行了但 0 命中」的 FC 规则清单到 {@code {ontologyId}:prov:zero-hit} 单图。
     * <p>与 per-rule provenance 不同：0 命中的规则不产三元组，无法用「有图/无图」区分「未执行」，
     * 故显式落一个标记图。{@code ruleNames} 为人类可读规则名，内部 sanitize 后落库。
     * 传空集合表示清空该图（本次物化无 0 命中规则，避免残留上次的标记）。best-effort：失败仅告警。</p>
     */
    public void recordZeroHitRules(String tenantId, String ontologyId, java.util.Set<String> ruleNames) {
        try {
            String graphUri = ontologyId + PROV_ZERO_HIT_SUFFIX;
            tenantManager.inWrite(tenantId, ds -> {
                if (ruleNames == null || ruleNames.isEmpty()) {
                    ds.removeNamedModel(graphUri);
                    return null;
                }
                java.util.List<String> sanitized = ruleNames.stream()
                        .map(ProvenanceService::sanitizeRuleName)
                        .filter(n -> !n.isBlank())
                        .distinct()
                        .collect(Collectors.toList());
                if (sanitized.isEmpty()) {
                    ds.removeNamedModel(graphUri);
                    return null;
                }
                Model m = ModelFactory.createDefaultModel();
                Property flagProp = m.createProperty(ZERO_HIT_NS + "zeroHitFlag");
                for (String name : sanitized) {
                    m.add(m.createResource(ZERO_HIT_NS + "ZeroHitRule_" + name),
                            flagProp, m.createTypedLiteral(true));
                }
                ds.replaceNamedModel(graphUri, m);
                return null;
            });
            log.info("[Prov] Recorded {} zero-hit rules → {}", ruleNames == null ? 0 : ruleNames.size(), graphUri);
        } catch (Exception e) {
            log.warn("[Prov] Zero-hit record failed (main flow unaffected): {}", e.getMessage());
        }
    }

    /** 读取「执行了但 0 命中」的规则名清单（sanitize 后可读名）。 */
    public java.util.List<String> getZeroHitRules(String tenantId, String ontologyId) {
        java.util.List<String> rules = new java.util.ArrayList<>();
        Dataset ds = tenantManager.getDataset(tenantId);
        ds.begin(ReadWrite.READ);
        try {
            String graphUri = ontologyId + PROV_ZERO_HIT_SUFFIX;
            if (!ds.containsNamedModel(graphUri)) return rules;
            Model m = ds.getNamedModel(graphUri);
            Property flagProp = m.createProperty(ZERO_HIT_NS + "zeroHitFlag");
            ResIterator it = m.listSubjectsWithProperty(flagProp);
            while (it.hasNext()) {
                Resource r = it.nextResource();
                String uri = r.getURI() != null ? r.getURI() : "";
                String name = uri.contains("ZeroHitRule_")
                        ? uri.substring(uri.indexOf("ZeroHitRule_") + "ZeroHitRule_".length()) : uri;
                if (!name.isBlank()) rules.add(name);
            }
            it.close();
        } catch (Exception e) {
            log.warn("[Prov] Zero-hit read failed: {}", e.getMessage());
        } finally {
            ds.end();
        }
        return rules;
    }

    /**
     * 给定全集 FC 规则展示名，返回其中「执行了但 0 命中」的（当前 FC 溯源图无记录）。
     * <p>供物化结束后一次性计算 zero-hit：读回本次物化写入的 per-rule 溯源，全集 − 有溯源（含
     * 命中但已存在、聚合产出）= 0 命中。统一覆盖单批/分批/流式/Jena/聚合各路径，避免各路径各自拼命中集。</p>
     */
    public java.util.List<String> computeZeroHitRules(String tenantId, String ontologyId,
                                                      java.util.Collection<String> allRuleDisplayNames) {
        java.util.Set<String> hit = new java.util.HashSet<>();
        for (Map.Entry<String, Integer> e : getRuleInferenceStats(tenantId, ontologyId).entrySet()) {
            if (e.getValue() != null && e.getValue() > 0) hit.add(e.getKey());
        }
        java.util.List<String> zero = new java.util.ArrayList<>();
        if (allRuleDisplayNames == null) return zero;
        for (String name : allRuleDisplayNames) {
            if (name == null || name.isBlank()) continue;
            if (!hit.contains(sanitizeRuleName(name))) zero.add(name);
        }
        return zero;
    }

    // ============================================================
    //  Public query API
    // ============================================================

    /**
     * Query which SWRL rules produced a specific triple.
     *
     * @param tenantId   the tenant ID
     * @param ontologyId the ontology ID
     * @param subject    subject URI (full IRI, e.g. "http://ex.org/John")
     * @param predicate  predicate URI
     * @param object     object value (literal string form or URI)
     * @return list of rule names, empty if not derived by any SWRL rule
     */
    public List<String> queryRuleProvenance(String tenantId, String ontologyId,
                                             String subject, String predicate, String object) {
        List<String> rules = new ArrayList<>();
        Dataset ds = tenantManager.getDataset(tenantId);

        ds.begin(ReadWrite.READ);
        try {
            String prefix = ontologyId + ":prov:rule:";
            Iterator<String> names = ds.listNames();
            while (names.hasNext()) {
                String graphUri = names.next();
                if (!graphUri.startsWith(prefix)) continue;
                Model m = ds.getNamedModel(graphUri);
                if (m == null) continue;

                Resource s = m.getResource(subject);
                Property p = m.getProperty(predicate);

                boolean match;
                if (object != null && !object.isBlank()) {
                    RDFNode o = tryParseNode(m, object);
                    match = o != null && m.contains(s, p, o);
                } else {
                    // Object not specified → match any triple with given (s, p)
                    match = m.contains(s, p);
                }

                if (match) {
                    rules.add(graphUri.substring(prefix.length()));
                }
            }
        } catch (Exception e) {
            log.warn("[Prov] Query failed: {}", e.getMessage());
        } finally {
            ds.end();
        }
        return rules;
    }

    /**
     * Batch trace: for a list of triples, return which rules produced each one.
     *
     * @param tenantId   the tenant ID
     * @param ontologyId the ontology graph URI
     * @param triples    list of triples to trace: [{subject, predicate, object}, ...]
     * @return map of "subject|predicate|object" → list of rule names, empty if not derived
     */
    public Map<String, List<String>> batchTrace(String tenantId, String ontologyId,
                                                 List<Map<String, String>> triples) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (triples == null || triples.isEmpty()) return result;

        Dataset ds = tenantManager.getDataset(tenantId);

        ds.begin(ReadWrite.READ);
        try {
            String prefix = ontologyId + ":prov:rule:";
            Iterator<String> names = ds.listNames();

            // Build a map of "s|p|o" → initial empty list
            for (Map<String, String> t : triples) {
                String key = t.get("subject") + "|" + t.get("predicate") + "|" + t.get("object");
                result.put(key, new ArrayList<>());
            }

            // For each provenance graph, check which input triples it contains
            while (names.hasNext()) {
                String graphUri = names.next();
                if (!graphUri.startsWith(prefix)) continue;
                String ruleName = graphUri.substring(prefix.length());
                Model m = ds.getNamedModel(graphUri);
                if (m == null) continue;

                for (Map<String, String> t : triples) {
                    String key = t.get("subject") + "|" + t.get("predicate") + "|" + t.get("object");
                    Resource s = m.getResource(t.get("subject"));
                    Property p = m.getProperty(t.get("predicate"));
                    if (m.contains(s, p)) {
                        String obj = t.get("object");
                        if (obj == null) {
                            result.computeIfAbsent(key, k -> new ArrayList<>()).add(ruleName);
                        } else {
                            for (Statement stmt : m.listStatements(s, p, (RDFNode) null).toList()) {
                                if (obj.equals(stmt.getObject().toString())) {
                                    result.computeIfAbsent(key, k -> new ArrayList<>()).add(ruleName);
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[Prov] Batch trace failed: {}", e.getMessage());
        } finally {
            ds.end();
        }
        return result;
    }

    /**
     * Get per-rule inference statistics: rule name → number of inferred triples.
     */
    public Map<String, Integer> getRuleInferenceStats(String tenantId, String ontologyId) {
        Map<String, Integer> stats = new LinkedHashMap<>();
        Dataset ds = tenantManager.getDataset(tenantId);

        ds.begin(ReadWrite.READ);
        try {
            String prefix = ontologyId + ":prov:rule:";
            Iterator<String> names = ds.listNames();
            while (names.hasNext()) {
                String g = names.next();
                if (!g.startsWith(prefix)) continue;
                String ruleName = g.substring(prefix.length());
                Model m = ds.getNamedModel(g);
                if (m != null) {
                    stats.put(ruleName, (int) m.size());
                }
            }
        } finally {
            ds.end();
        }
        return stats;
    }

    /**
     * Get all inferred triples for a specific rule.
     */
    public List<Map<String, String>> getRuleInferredTriples(String tenantId, String ontologyId, String ruleName) {
        List<Map<String, String>> triples = new ArrayList<>();
        Dataset ds = tenantManager.getDataset(tenantId);

        ds.begin(ReadWrite.READ);
        try {
            String graphUri = findProvRuleGraph(ds, ontologyId, ruleName);
            if (graphUri == null) return triples;

            Model m = ds.getNamedModel(graphUri);
            int maxRows = 500;
            StmtIterator it = m.listStatements();
            try {
                while (it.hasNext() && triples.size() < maxRows) {
                    Statement stmt = it.nextStatement();
                    Map<String, String> row = new LinkedHashMap<>();
                    row.put("subject", stmt.getSubject().getURI() != null
                            ? stmt.getSubject().getURI() : stmt.getSubject().toString());
                    row.put("predicate", stmt.getPredicate().getURI());
                    row.put("object", stmt.getObject().toString());
                    triples.add(row);
                }
            } finally {
                it.close();
            }
        } finally {
            ds.end();
        }
        return triples;
    }

    /**
     * List all rules that have provenance data for the given ontology.
     */
    public List<String> listTrackedRules(String tenantId, String ontologyId) {
        List<String> rules = new ArrayList<>();
        Dataset ds = tenantManager.getDataset(tenantId);

        ds.begin(ReadWrite.READ);
        try {
            String prefix = ontologyId + ":prov:rule:";
            Iterator<String> names = ds.listNames();
            while (names.hasNext()) {
                String g = names.next();
                if (g.startsWith(prefix)) {
                    rules.add(g.substring(prefix.length()));
                }
            }
        } finally {
            ds.end();
        }
        return rules;
    }

    /**
     * Remove all provenance data for an ontology (e.g. on TTL replace).
     * <p>
     * 同时把 provenance 图里记录的上一轮推断三元组从主图回放删除（覆盖 SWRL per-rule 图
     * {@code :prov:rule:*} 与 Pellet 图 {@code :prov:pellet}）：provenance 图按规则/来源记录了
     * 物化写入主图的每条 (s,p,o) 推断，重物化前若不删除，step 0 的默认值推导会读到旧推断值，
     * 与真实规则结论碰撞，导致增量重灌少推甚至写错 head 属性。
     */
    public void clearAllProvenance(String tenantId, String ontologyId) {
        clearProvenanceGraphs(tenantId, ontologyId, true);
    }

    /**
     * 仅清除 SWRL per-rule 推断（保留 Pellet 推断）并回放删除主图对应三元组。
     * <p>
     * 供内联增量路径（{@code loadTtlIntoTdb2} 的 {@code skipReasoning=false} + OxiRS 分支）在
     * 重跑 {@code materializeSwrlRules} 全量 SWRL 物化前调用：该分支只重推 SWRL、不重跑 Pellet，
     * 因此只清 SWRL、保留 Pellet 推断，避免清掉未被重新推导的 Pellet 结果。
     */
    public void clearSwrlProvenance(String tenantId, String ontologyId) {
        clearProvenanceGraphs(tenantId, ontologyId, false);
    }

    /**
     * 仅清除指定规则的 SWRL 溯源图（用于「单条规则执行」），回放删除主图对应推断三元组，其它规则推断原样保留。
     * <p>{@code ruleNameFragments} 是溯源图名的候选片段（未 sanitize），内部统一走 {@link #sanitizeRuleName}
     * 归一化后按名精确删除；同一条规则可能因走 OxiRS/Jena 不同路径而落到不同图名，故允许一次传入多个候选。</p>
     */
    public void clearSwrlProvenanceForRules(String tenantId, String ontologyId, java.util.Set<String> ruleNameFragments) {
        if (ruleNameFragments == null || ruleNameFragments.isEmpty()) return;
        try {
            tenantManager.inWrite(tenantId, ds -> {
                String rulePrefix = ontologyId + PROV_RULE_PREFIX;
                Model mainModel = ds.getNamedModel(ontologyId);

                // 选中规则的溯源图名集合（sanitize 后）
                java.util.Set<String> selectedGraphs = new java.util.HashSet<>();
                for (String frag : ruleNameFragments) {
                    if (frag == null || frag.isBlank()) continue;
                    selectedGraphs.add(rulePrefix + sanitizeRuleName(frag));
                }

                // 1) 选中规则的推断三元组
                Model selectedProv = ModelFactory.createDefaultModel();
                for (String g : selectedGraphs) {
                    Model provModel = ds.getNamedModel(g);
                    if (provModel != null && !provModel.isEmpty()) selectedProv.add(provModel);
                }

                // 2) 其它（未选中）规则的推断三元组，用于识别「跨规则共享的同一三元组」
                Model otherProv = ModelFactory.createDefaultModel();
                java.util.Iterator<String> names = ds.listNames();
                while (names.hasNext()) {
                    String g = names.next();
                    if (!g.startsWith(rulePrefix) || selectedGraphs.contains(g)) continue;
                    Model provModel = ds.getNamedModel(g);
                    if (provModel != null && !provModel.isEmpty()) otherProv.add(provModel);
                }

                // 3) 只删除「非共享」的三元组：被其它规则也推断的保留，避免误删其它规则的贡献
                Model toRemove = selectedProv.difference(otherProv);
                if (!toRemove.isEmpty()) {
                    mainModel.remove(toRemove);
                }

                // 4) 删除选中规则的溯源图
                for (String g : selectedGraphs) {
                    ds.removeNamedModel(g);
                }
                log.info("[Prov] Cleared {} single-rule provenance graph(s) for {} (shared triples preserved)",
                        selectedGraphs.size(), ontologyId);
                return null;
            });
        } catch (Exception e) {
            log.warn("[Prov] Single-rule clear failed for {}: {}", ontologyId, e.getMessage());
        }
    }

    private void clearProvenanceGraphs(String tenantId, String ontologyId, boolean includePellet) {
        try {
            tenantManager.inWrite(tenantId, ds -> {
                String rulePrefix = ontologyId + PROV_RULE_PREFIX;
                String pelletGraph = ontologyId + PROV_PELLET_SUFFIX;
                String zeroHitGraph = ontologyId + PROV_ZERO_HIT_SUFFIX;
                Model mainModel = ds.getNamedModel(ontologyId);
                Iterator<String> names = ds.listNames();
                List<String> toRemove = new ArrayList<>();
                while (names.hasNext()) {
                    String g = names.next();
                    boolean isProv = g.startsWith(rulePrefix) || g.equals(zeroHitGraph) || (includePellet && g.equals(pelletGraph));
                    if (!isProv) continue;
                    Model provModel = ds.getNamedModel(g);
                    if (provModel != null && !provModel.isEmpty()) {
                        // 批量回放删除：Model.remove(Model) 语义 = 从主图删除 prov 图中出现的所有三元组，
                        // 与逐条 remove 完全等价，但省去快照装箱与逐条调用开销（基准：百万级 113s → 59s）。
                        // provModel 与 mainModel 是不同命名图，遍历源模型时删主图不会产生迭代器干扰。
                        mainModel.remove(provModel);
                    }
                    toRemove.add(g);
                }
                for (String g : toRemove) {
                    ds.removeNamedModel(g);
                }
                log.info("[Prov] Cleared {} provenance graphs for {} (replayed inferred-triple removal from main graph)",
                        includePellet ? "all" : "SWRL", ontologyId);
                return null;
            });
        } catch (Exception e) {
            log.warn("[Prov] Clear failed for {}: {}", ontologyId, e.getMessage());
        }
    }

    // ============================================================
    //  Internal helpers
    // ============================================================

    /** Jena 前向链归因超时（秒）。自引用/自连接规则在 Jena 朴素前向链下会组合爆炸
     *  （FRuleEngine.matchClauseList 无限递归烧 CPU），归因是纯审计用途，超时即放弃，
     *  绝不影响主物化流程。 */
    private static final int JENA_ATTRIBUTION_TIMEOUT_SEC = 30;

    /**
     * Run {@link #runIterativeAttribution} under a hard timeout.
     * <p>Jena's {@code GenericRuleReasoner.prepare()} forward chaining is not
     * interruptible — a self-join / recursive rule can spin indefinitely in
     * {@code FRuleEngine.matchClauseList}. We execute attribution on a daemon
     * thread and abandon it on timeout, so the caller (materialization) never
     * hangs and the Pellet lock is always released.</p>
     */
    private Map<String, Model> runIterativeAttributionBounded(Model base, List<Rule> rules, int maxRounds) {
        java.util.concurrent.ExecutorService exec = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "prov-jena-attribution");
            t.setDaemon(true);
            return t;
        });
        java.util.concurrent.Future<Map<String, Model>> future = exec.submit(
                () -> runIterativeAttribution(base, rules, maxRounds));
        try {
            return future.get(JENA_ATTRIBUTION_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            log.warn("[Prov] Jena 归因超时（{}s），放弃本轮归因（不影响主流程）", JENA_ATTRIBUTION_TIMEOUT_SEC);
            return Collections.emptyMap();
        } catch (Exception e) {
            log.warn("[Prov] Jena 归因执行异常: {}", e.getMessage());
            return Collections.emptyMap();
        } finally {
            exec.shutdownNow();
        }
    }

    /** Iterative per-rule attribution for the Jena 兜底 path. */
    private Map<String, Model> runIterativeAttribution(Model base, List<Rule> rules, int maxRounds) {
        Map<String, Model> perRuleModels = new LinkedHashMap<>();
        Model accum = ModelFactory.createDefaultModel().add(base);
        int round = 0;
        boolean changed = true;

        while (changed && round < maxRounds) {
            changed = false;
            round++;
            for (Rule rule : rules) {
                GenericRuleReasoner reasoner = new GenericRuleReasoner(List.of(rule));
                reasoner.setMode(GenericRuleReasoner.FORWARD);
                InfModel infModel = ModelFactory.createInfModel(reasoner, accum);
                infModel.prepare();
                Model derived = infModel.difference(accum);
                if (!derived.isEmpty()) {
                    String name = sanitizeRuleName(rule.getName());
                    perRuleModels.computeIfAbsent(name, k -> ModelFactory.createDefaultModel())
                            .add(derived);
                    accum.add(derived);
                    changed = true;
                }
            }
        }
        return perRuleModels;
    }

    /**
     * Write a Jena Model into a TDB2 named graph.
     * <p>不管理事务：调用方必须已处于该租户 Dataset 的 WRITE 事务内
     * （即 {@link Tdb2TenantManager#inWrite} 的单写线程回调中）。</p>
     */
    private void writeToNamedGraph(Dataset ds, String graphUri, Model data, boolean replace) {
        if (replace) {
            ds.replaceNamedModel(graphUri, data);
        } else {
            ds.addNamedModel(graphUri, data);
        }
    }

    /**
     * Sanitize a rule name for use in a URI fragment.
     *
     * <p>与 {@code ReasoningService.sanitizeRuleName} 刻意不同：那边用于 Jena 规则文本、
     * 必须 ASCII；这里是溯源命名图 URI 片段，允许 UTF-8，故<b>保留中文等 Unicode 字母/数字</b>，
     * 仅把空白/标点/URI 保留字符压成下划线。否则中文规则名会被压成 {@code ______}，不同规则
     * 的溯源图相互覆盖（同名碰撞），前端溯源也看不到可读规则名。</p>
     */
    static String sanitizeRuleName(String raw) {
        if (raw == null || raw.isBlank()) return "unnamed";
        if (raw.startsWith("Var_")) raw = raw.substring(4);
        return raw.replaceAll("[^\\p{L}\\p{N}_]", "_")
                .replaceAll("_+", "_")
                .replaceAll("(^_|_$)", "");
    }

    /** ASCII 兜底 sanitize（去中文/特殊字符），用于溯源图名模糊匹配：OxiRS 侧可能把规则名压成 ASCII 短名。 */
    static String asciiSanitizeName(String raw) {
        if (raw == null || raw.isBlank()) return "unnamed";
        return raw.replaceAll("[^a-zA-Z0-9_]", "_")
                .replaceAll("_+", "_")
                .replaceAll("(^_|_$)", "");
    }

    /** 按规则名模糊匹配溯源图：图名后缀与传入规则名在 exact / unicode / ascii 三种口径下任一相同即命中。 */
    private String findProvRuleGraph(Dataset ds, String ontologyId, String ruleName) {
        String prefix = ontologyId + ":prov:rule:";
        Iterator<String> names = ds.listNames();
        while (names.hasNext()) {
            String g = names.next();
            if (!g.startsWith(prefix)) continue;
            String suffix = g.substring(prefix.length());
            if (suffix.equals(ruleName)
                    || sanitizeRuleName(suffix).equals(sanitizeRuleName(ruleName))) {
                return g;
            }
            // ASCII 兜底仅在两侧都非空时参与匹配：纯中文/纯 Unicode 规则名会被 asciiSanitizeName
            // 洗成 ""，若空串也参与 equal 比较，任意两条中文规则名都互相「相等」，导致查任意中文规则
            // 都命中第一条 {graph}:prov:rule:* 图（通常是不及格图），打开结果恒为同一条规则的三元组。
            String asciiSuffix = asciiSanitizeName(suffix);
            String asciiTarget = asciiSanitizeName(ruleName);
            if (!asciiSuffix.isEmpty() && !asciiTarget.isEmpty() && asciiSuffix.equals(asciiTarget)) {
                return g;
            }
        }
        return null;
    }

    /** Convert gRPC Triple list to a Jena Model. */
    private Model convertGrpcTriples(List<Triple> triples) {
        Model m = ModelFactory.createDefaultModel();
        for (Triple t : triples) {
            Resource s = m.createResource(t.getSubject());
            Property p = m.createProperty(t.getPredicate());
            RDFNode o;
            if (t.getIsLiteral()) {
                if (!t.getLanguage().isEmpty()) {
                    o = m.createLiteral(t.getObject(), t.getLanguage());
                } else if (!t.getDatatype().isEmpty()) {
                    o = m.createTypedLiteral(t.getObject(), t.getDatatype());
                } else {
                    o = m.createLiteral(t.getObject());
                }
            } else {
                o = m.createResource(t.getObject());
            }
            m.add(s, p, o);
        }
        return m;
    }

    /** Try to parse the object string as a URI resource or literal (plain/typed/language-tagged). */
    private RDFNode tryParseNode(Model m, String obj) {
        if (obj == null) return null;
        String trimmed = obj.trim();
        // URI: <http://...> or bare http://...
        if (trimmed.startsWith("<") && trimmed.endsWith(">")) {
            return m.createResource(trimmed.substring(1, trimmed.length() - 1));
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return m.createResource(trimmed);
        }
        // Typed literal: "value"^^<type> or "value"^^type
        int dcaret = trimmed.lastIndexOf("^^");
        if (dcaret > 0) {
            String val = trimmed.substring(0, dcaret);
            String dt = trimmed.substring(dcaret + 2).trim();
            if (val.startsWith("\"") && val.endsWith("\"")) {
                val = val.substring(1, val.length() - 1);
            }
            if (dt.startsWith("<") && dt.endsWith(">")) {
                dt = dt.substring(1, dt.length() - 1);
            }
            return m.createTypedLiteral(val, dt);
        }
        // Language-tagged literal: "value"@lang
        int atIdx = trimmed.lastIndexOf("@");
        if (atIdx > 0 && trimmed.charAt(atIdx - 1) == '"') {
            String val = trimmed.substring(1, atIdx - 1);  // strip surrounding quotes
            String lang = trimmed.substring(atIdx + 1);
            return m.createLiteral(val, lang);
        }
        // Plain literal: strip surrounding quotes if present
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return m.createLiteral(trimmed.substring(1, trimmed.length() - 1));
        }
        return m.createLiteral(trimmed);
    }
}
