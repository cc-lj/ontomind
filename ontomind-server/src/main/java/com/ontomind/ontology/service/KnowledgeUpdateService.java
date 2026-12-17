package com.ontomind.ontology.service;

import com.ontomind.common.response.Result;
import com.ontomind.common.util.XsdDatatypeSupport;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;

/**
 * 知识更新服务 — 将 LLM 提取的结构化事实写入 TDB2 命名图。
 * <p>
 * 抽取自 {@code OntologyController.applyUpdate}，供 Controller（KBQA 的 /apply-update）
 * 与 MCP 写工具（Hermes 的 knowledge_update）共用，保证两条写入入口行为一致。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeUpdateService {

    private final OntologyService ontologyService;
    private final ReasoningService reasoningService;
    private final InstantiationTaskRepository instantiationTaskRepository;
    private final OntologyInstanceRepository instanceRepository;
    /** 直写实例命名图后刷新「实例数据浏览」的持久化概览统计（类实例数 / 实例总数等） */
    private final OverviewStatsService overviewStatsService;

    /**
     * 按命名图（graphUri）的写锁。knowledge_update 是「读旧值 → 算 delta → 写」的读改写，
     * 若不按图串行化，两个并发更新会基于同一份旧值各算各的 delta，后写覆盖先写，set 语义退化成追加（丢更新）。
     * graphUri 在方法内才解析出来，故懒建锁；单节点部署下进程内锁即可（TDB2 单写队列只串行写事务，不串行读改写）。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock> graphWriteLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 应用知识更新。
     *
     * @param id         本体实例 ID（优先）或本体 ID
     * @param ttlSnippet TTL 片段（与 facts 二选一）
     * @param facts      结构化事实列表 [{"subjectIri", "predicateIri", "objectValue", "objectType", "subjectClassIri"}]
     * @param mode       "validate"（仅校验）或 "apply"（校验+写入）
     */
    public Result<Map<String, Object>> applyUpdate(String id, String ttlSnippet,
                                                   List<Map<String, String>> facts, String mode) {
        if (mode == null || mode.isBlank()) {
            mode = "validate";
        }
        if ((ttlSnippet == null || ttlSnippet.isBlank()) && (facts == null || facts.isEmpty())) {
            return Result.error("ttlSnippet 或 facts 不能为空");
        }

        // Resolve target graph URI
        String graphUri = null;
        Optional<OntologyInstance> instanceOpt = instanceRepository.findById(id);
        if (instanceOpt.isPresent()) {
            graphUri = instanceOpt.get().getGraphUri();
            if (graphUri == null || graphUri.isBlank()) {
                graphUri = "inst_" + instanceOpt.get().getId();
            }
        } else {
            // Try as ontology id
            List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(id);
            Optional<InstantiationTask> completedTask = tasks.stream()
                    .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                    .max(Comparator.comparing(InstantiationTask::getVersion,
                            Comparator.nullsLast(Comparator.reverseOrder())));
            if (completedTask.isPresent()) {
                graphUri = completedTask.get().getJenaModelName();
                if (graphUri == null || graphUri.isBlank()) {
                    graphUri = "inst_" + completedTask.get().getId();
                }
            } else {
                graphUri = id;
            }
        }
        log.info("知识更新: mode={}, graphUri={}, input type={}",
                mode, graphUri, ttlSnippet != null ? "ttl" : "facts");

        String tenantId = resolveTenantId(instanceOpt, graphUri);

        // Step 1: Validate against TBox
        Map<String, Object> validationResult = new HashMap<>();
        boolean passed = true;
        // TBox property localName → fullIRI mapping, built during validation, used in apply phase
        Map<String, String> tboxPropertyMap = new HashMap<>();
        try {
            // Load ontology for validation
            String ontologyIdForValidation = id;
            if (instanceOpt.isPresent()) {
                ontologyIdForValidation = instanceOpt.get().getOntologyId();
            }
            Ontology ont = ontologyService.findById(ontologyIdForValidation);
            if (ont != null && ont.getTtlPath() != null && Files.exists(Paths.get(ont.getTtlPath()))) {
                String ttl = Files.readString(Paths.get(ont.getTtlPath()), StandardCharsets.UTF_8);
                com.ontomind.oxirs.NeuroSymbolicVerifier verifier =
                        new com.ontomind.oxirs.NeuroSymbolicVerifier();
                org.semanticweb.owlapi.model.OWLOntologyManager owlManager =
                        org.semanticweb.owlapi.apibinding.OWLManager.createOWLOntologyManager();
                org.semanticweb.owlapi.model.OWLOntology owlOntology =
                        owlManager.loadOntologyFromOntologyDocument(
                                new java.io.ByteArrayInputStream(ttl.getBytes(StandardCharsets.UTF_8)));

                // Build TBox property name → IRI mapping for namespace normalization
                for (org.semanticweb.owlapi.model.OWLDataProperty dp : owlOntology.getDataPropertiesInSignature()) {
                    String iri = dp.getIRI().toString();
                    String localName = iri.contains("#") ? iri.substring(iri.lastIndexOf('#') + 1)
                            : iri.substring(iri.lastIndexOf('/') + 1);
                    tboxPropertyMap.putIfAbsent(localName, iri);
                }
                for (org.semanticweb.owlapi.model.OWLObjectProperty op : owlOntology.getObjectPropertiesInSignature()) {
                    String iri = op.getIRI().toString();
                    String localName = iri.contains("#") ? iri.substring(iri.lastIndexOf('#') + 1)
                            : iri.substring(iri.lastIndexOf('/') + 1);
                    tboxPropertyMap.putIfAbsent(localName, iri);
                }

                // Convert facts to TripleFact list for validation
                if (facts != null && !facts.isEmpty()) {
                    List<com.ontomind.oxirs.NeuroSymbolicVerifier.TripleFact> tripleFacts = new ArrayList<>();
                    for (Map<String, String> f : facts) {
                        // 删除类事实（operation=delete）是移除错误三元组，无需做 TBox 语义校验
                        if ("delete".equals(f.get("operation"))) continue;
                        tripleFacts.add(new com.ontomind.oxirs.NeuroSymbolicVerifier.TripleFact(
                                f.get("subjectIri"),
                                f.get("predicateIri"),
                                f.get("objectValue"),
                                f.get("objectType"),
                                f.get("subjectClassIri")));
                    }
                    com.ontomind.oxirs.VerificationResult vResult =
                            verifier.validateTripleFacts(tripleFacts, owlOntology);

                    passed = vResult.passed();
                    validationResult.put("passed", passed);
                    validationResult.put("errors", vResult.getErrors().stream()
                            .map(e -> Map.of("severity", e.getSeverity().name(),
                                    "type", e.getType(), "message", e.getMessage(),
                                    "location", e.getLocation()))
                            .collect(java.util.stream.Collectors.toList()));
                    validationResult.put("warnings", vResult.getWarnings().stream()
                            .map(w -> Map.of("severity", w.getSeverity().name(),
                                    "type", w.getType(), "message", w.getMessage(),
                                    "location", w.getLocation()))
                            .collect(java.util.stream.Collectors.toList()));
                } else {
                    validationResult.put("passed", true);
                    validationResult.put("errors", List.of());
                    validationResult.put("warnings", List.of());
                }

            } else {
                log.warn("知识更新: 无法加载 TBox 进行验证，跳过校验");
                validationResult.put("passed", true);
                validationResult.put("errors", List.of());
                validationResult.put("warnings",
                        List.of(Map.of("severity", "WARNING", "type", "no_tbox",
                                "message", "无法加载 TBox，跳过语义校验")));
            }
        } catch (Exception e) {
            log.warn("知识更新 TBox 验证异常: {}", e.getMessage());
            validationResult.put("passed", true); // Don't block on validation failure
            validationResult.put("errors", List.of());
            validationResult.put("warnings",
                    List.of(Map.of("severity", "WARNING", "type", "validation_error",
                            "message", "TBox 验证异常: " + e.getMessage())));
        }

        // datatype 校验（独立于 TBox）：字面量事实若带 datatype，校验词法是否符合，非法则拒绝写入。
        // 放在 TBox 校验之后、apply 之前，保证「无 TBox」或「TBox 校验异常」时也照常做词法校验。
        List<Map<String, Object>> datatypeErrors = validateDatatypes(facts);
        if (!datatypeErrors.isEmpty()) {
            List<Object> mergedErrors = new ArrayList<>();
            Object existingErrors = validationResult.get("errors");
            if (existingErrors instanceof List<?> existing) {
                mergedErrors.addAll(existing);
            }
            mergedErrors.addAll(datatypeErrors);
            validationResult.put("errors", mergedErrors);
            validationResult.put("passed", false);
            passed = false;
        }

        if ("validate".equals(mode)) {
            return Result.success(Map.of(
                    "mode", "validate",
                    "validation", validationResult,
                    "applied", false));
        }

        // Step 2: Apply update (mode=apply, only if validation passed or has no errors)
        boolean hasErrors = !validationResult.getOrDefault("passed", true).equals(true);
        if (hasErrors) {
            return Result.success(Map.of(
                    "mode", "apply",
                    "validation", validationResult,
                    "applied", false,
                    "reason", "TBox 验证未通过，拒绝写入。请修正错误后重试，或使用 mode=validate 先检查。"));
        }

        // 同图写串行化：锁内完成「读旧值 + 算 delta + 写 + 推理」，并发更新排队而非互相覆盖（丢更新）
        java.util.concurrent.locks.ReentrantLock graphLock =
                graphWriteLocks.computeIfAbsent(graphUri, k -> new java.util.concurrent.locks.ReentrantLock());
        graphLock.lock();
        try {
            String ttlToApply = ttlSnippet;
            int deletedTotal = 0;
            int triples = 0;
            boolean appliedViaDelta = false;
            if (ttlToApply == null && facts != null && !facts.isEmpty()) {
                // 分离 delete 和 add 事实：LLM 可能在单个 fact 上标记 "operation": "delete"
                List<Map<String, String>> deleteFacts = new ArrayList<>();
                List<Map<String, String>> addFacts = new ArrayList<>();
                for (Map<String, String> f : facts) {
                    if ("delete".equals(f.get("operation"))) {
                        deleteFacts.add(f);
                    } else {
                        addFacts.add(f);
                    }
                }
                if (!deleteFacts.isEmpty()) {
                    for (Map<String, String> f : deleteFacts) {
                        String s = f.get("subjectIri");
                        if (s == null || s.isBlank()) continue;
                        String p = f.get("predicateIri");
                        String o = f.get("objectValue");
                        boolean oIsIri = "iri".equals(f.get("objectType"));
                        // 删除语义：o 非空=删精确三元组；o 空但 p 非空=删该属性全部值；p 也空=删整个实例（含 rdf:type）
                        deletedTotal += reasoningService.deleteTriplesByPattern(tenantId, graphUri, s, p, o, oIsIri);
                    }
                    log.info("知识更新: 显式删除 {} 条三元组", deletedTotal);
                }
                facts = addFacts; // 后续只处理 add 事实
                if (facts.isEmpty()) {
                    // 纯删除也改变了实例数据，需让概览统计缓存失效并重算
                    refreshOverviewStats(graphUri, tenantId, deletedTotal);
                    return Result.success(Map.of("mode", "apply", "validation", validationResult,
                            "applied", true, "tripleCount", 0, "deletedCount", deletedTotal, "graphUri", graphUri));
                }

                // Entity resolution: 基于 facts 已有属性动态查找已有实例 IRI，复用而非新增
                // 完全通用：不硬编码任何属性名，根据 LLM 提供的任意属性值组合进行匹配
                Map<String, Map<String, String>> subjToIdProps = new HashMap<>();
                Map<String, String> subjToClassIri = new HashMap<>();
                for (Map<String, String> f : facts) {
                    String subj = f.get("subjectIri");
                    if (subj == null) continue;
                    subjToIdProps.computeIfAbsent(subj, k -> new HashMap<>())
                            .put(f.get("predicateIri"), f.get("objectValue"));
                    String cls = f.get("subjectClassIri");
                    if (cls != null) subjToClassIri.putIfAbsent(subj, cls);
                }
                for (Map.Entry<String, Map<String, String>> entry : subjToIdProps.entrySet()) {
                    Map<String, String> idProps = entry.getValue();
                    String clsIri = subjToClassIri.get(entry.getKey());
                    String subjIri = entry.getKey();

                    // 先直接检查该 subject IRI 是否已在 TDB2 中存在
                    String existCheckQuery = String.format(
                            "SELECT (COUNT(?p) AS ?c) WHERE { GRAPH <%s> { <%s> ?p ?o } }",
                            graphUri, subjIri);
                    try {
                        ReasoningService.SparqlQueryResult existCheck =
                                reasoningService.executeSparqlQuery(tenantId, graphUri, existCheckQuery);
                        if (existCheck.isSuccess() && existCheck.getResults() != null && !existCheck.getResults().isEmpty()) {
                            String cnt = existCheck.getResults().get(0).get("c");
                            if (cnt != null && Integer.parseInt(cnt) > 0) {
                                log.info("知识更新: subject IRI 已存在 TDB2，直接复用: {}", subjIri);
                                continue; // 已存在，跳过属性查找
                            }
                        }
                    } catch (Exception e) {
                        log.warn("知识更新: 存在性检查失败 s={}: {}", subjIri, e.getMessage());
                    }

                    // 至少要有 2 个属性值才尝试属性匹配
                    if (idProps.size() < 2 || clsIri == null) continue;

                    // 动态构建 SPARQL：用所有提供的属性值查找已有实例
                    StringBuilder triplePatterns = new StringBuilder();
                    StringBuilder filterClauses = new StringBuilder();
                    int idx = 0;
                    for (Map.Entry<String, String> pv : idProps.entrySet()) {
                        String pIri = pv.getKey(), val = pv.getValue();
                        if (pIri == null || val == null) continue;
                        triplePatterns.append(String.format("?existing <%s> ?v%d . ", pIri, idx));
                        filterClauses.append(String.format("FILTER(CONTAINS(STR(?v%d), \"%s\")) ", idx,
                                val.replace("\\", "\\\\").replace("\"", "\\\"")));
                        idx++;
                    }
                    String lookupQuery = String.format(
                            "SELECT ?existing WHERE { GRAPH <%s> { ?existing a <%s> . %s %s } } LIMIT 1",
                            graphUri, clsIri, triplePatterns.toString(), filterClauses.toString());
                    try {
                        ReasoningService.SparqlQueryResult found =
                                reasoningService.executeSparqlQuery(tenantId, graphUri, lookupQuery);
                        if (found.isSuccess() && found.getResults() != null && !found.getResults().isEmpty()) {
                            String existingIri = found.getResults().get(0).get("existing");
                            if (existingIri != null && !existingIri.equals(entry.getKey())) {
                                log.info("知识更新: 实体解析 {} -> {} (已有实例, 匹配属性数={})",
                                        entry.getKey(), existingIri, idProps.size());
                                for (Map<String, String> f : facts) {
                                    if (entry.getKey().equals(f.get("subjectIri"))) {
                                        f.put("subjectIri", existingIri);
                                    }
                                }
                            }
                        }
                    } catch (Exception e) {
                        log.warn("知识更新: 实体解析查询失败 s={}: {}", entry.getKey(), e.getMessage());
                    }
                }

                // Normalize predicate IRIs to TBox namespace before TTL conversion
                // LLM may use instance namespace (e.g. ontomind.com/ontology/{id}#prop)
                // but the canonical definition is in the ontology namespace (e.g. ontomind.org/ontology#prop)
                int normalizedCount = 0;
                for (Map<String, String> f : facts) {
                    String predicateIri = f.get("predicateIri");
                    if (predicateIri != null) {
                        String localName = predicateIri.contains("#")
                                ? predicateIri.substring(predicateIri.lastIndexOf('#') + 1)
                                : predicateIri.substring(predicateIri.lastIndexOf('/') + 1);
                        String tboxIri = tboxPropertyMap.get(localName);
                        if (tboxIri != null && !tboxIri.equals(predicateIri)) {
                            log.info("知识更新: 标准化属性IRI {} -> {}", predicateIri, tboxIri);
                            f.put("predicateIri", tboxIri);
                            normalizedCount++;
                        }
                    }
                }
                if (normalizedCount > 0) {
                    log.info("知识更新: 共标准化 {} 个属性IRI到TBox命名空间", normalizedCount);
                }

                // 自动覆盖旧值：对每个 fact，查询 TDB2 中同一 (subjectIri, predicateIri) 的已有三元组，
                // 收集进 removals Model，与新值 additions 在单事务里一起 applyDelta（原子覆盖）。
                // 无需依赖 LLM 提供 oldValue，系统内部自动处理。
                org.apache.jena.rdf.model.Model removals = org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
                for (Map<String, String> f : facts) {
                    String subj = f.get("subjectIri");
                    String pred = f.get("predicateIri");
                    if (subj == null || pred == null) continue;

                    // 查询已有的 (s, p, ?o) 三元组
                    String probeQuery = String.format(
                            "SELECT ?o WHERE { GRAPH <%s> { <%s> <%s> ?o } }",
                            graphUri, subj, pred);
                    try {
                        ReasoningService.SparqlQueryResult probeResult =
                                reasoningService.executeSparqlQuery(tenantId, graphUri, probeQuery);
                        if (probeResult.isSuccess() && probeResult.getResults() != null) {
                            String objType = f.get("objectType");
                            org.apache.jena.rdf.model.Resource rs = removals.createResource(subj);
                            org.apache.jena.rdf.model.Property rp = removals.createProperty(pred);
                            for (Map<String, String> row : probeResult.getResults()) {
                                String oldVal = row.get("o");
                                if (oldVal == null) continue;
                                if ("iri".equals(objType)) {
                                    removals.add(rs, rp, removals.createResource(oldVal));
                                } else {
                                    removals.add(rs, rp, removals.createLiteral(oldVal));
                                }
                            }
                        }
                    } catch (Exception e) {
                        log.warn("知识更新: 查询已有值失败 s={} p={}: {}", subj, pred, e.getMessage());
                    }
                }
                if (!removals.isEmpty()) {
                    log.info("知识更新: 覆盖删除 {} 条已有三元组（并入单事务 delta）", removals.size());
                }

                // Convert facts to additions Model（含 rdf:type 声明，IRI/字面量区分）
                Set<String> typedSubjects = new HashSet<>();
                org.apache.jena.rdf.model.Model additions = org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
                org.apache.jena.rdf.model.Property rdfType = additions.createProperty("http://www.w3.org/1999/02/22-rdf-syntax-ns#type");
                for (Map<String, String> f : facts) {
                    String subj = f.get("subjectIri");
                    String pred = f.get("predicateIri");
                    String objVal = f.get("objectValue");
                    String objType = f.get("objectType");
                    String clsIri = f.get("subjectClassIri");
                    if (subj == null || pred == null || objVal == null) continue;
                    org.apache.jena.rdf.model.Resource rs = additions.createResource(subj);
                    // 为每个新 subject 追加 rdf:type 声明（确保 SPARQL 能查到该实例）
                    if (clsIri != null && !clsIri.isBlank() && typedSubjects.add(subj)) {
                        additions.add(rs, rdfType, additions.createResource(clsIri));
                    }
                    org.apache.jena.rdf.model.Property rp = additions.createProperty(pred);
                    if ("iri".equals(objType)) {
                        additions.add(rs, rp, additions.createResource(objVal));
                    } else {
                        String dtIri = XsdDatatypeSupport.normalizeToIri(f.get("datatype"));
                        if (dtIri != null) {
                            additions.add(rs, rp, additions.createTypedLiteral(objVal, dtIri));
                        } else {
                            additions.add(rs, rp, additions.createLiteral(objVal));
                        }
                    }
                }

                // 单事务原子应用 removals+additions，并做增量推理（add 增量 FC / 覆盖删撤回重推）
                ReasoningService.DeltaApplyResult delta = reasoningService.applyDelta(tenantId, graphUri, additions, removals);
                triples = delta.getAddedCount();
                deletedTotal += delta.getRemovedCount();
                appliedViaDelta = true;
            }

            if (!appliedViaDelta) {
                // 原始 TTL 片段路径（facts 为空时）：直接加载（loadTtlSnippet 内部做增量 add 推理）
                triples = reasoningService.loadTtlSnippet(tenantId, ttlToApply, graphUri);
            }
            log.info("知识更新完成: graphUri={}, 新增 {} 条三元组", graphUri, triples);
            // 直写 TDB2 绕过了实例化流水线，持久化的实例数/按类统计不会自动更新。
            // 这里标记陈旧并后台重算，否则「实例数据浏览」的按类统计永远停留在写入前的值。
            refreshOverviewStats(graphUri, tenantId, triples + deletedTotal);
            return Result.success(Map.of(
                    "mode", "apply",
                    "validation", validationResult,
                    "applied", true,
                    "tripleCount", triples,
                    "deletedCount", deletedTotal,
                    "graphUri", graphUri));
        } catch (Exception e) {
            log.error("知识更新写入失败: {}", e.getMessage(), e);
            return Result.error("知识更新写入失败: " + e.getMessage());
        } finally {
            graphLock.unlock();
        }
    }

    /**
     * 校验 facts 中带 datatype 的字面量词法合法性。返回错误列表（空 = 全部合法）。
     * <p>独立于 TBox：即使无 TBox 也要拒绝「xsd:integer + "abc"」这类非法字面量。</p>
     */
    private List<Map<String, Object>> validateDatatypes(List<Map<String, String>> facts) {
        List<Map<String, Object>> errors = new ArrayList<>();
        if (facts == null || facts.isEmpty()) {
            return errors;
        }
        for (Map<String, String> f : facts) {
            if ("delete".equals(f.get("operation"))) continue; // 删除不写新字面量，无需校验
            if (!"literal".equals(f.get("objectType"))) continue; // datatype 只对字面量有意义
            String dt = f.get("datatype");
            if (dt == null || dt.isBlank()) continue;
            String value = f.get("objectValue");
            String dtIri = XsdDatatypeSupport.normalizeToIri(dt);
            if (dtIri == null) continue; // 无法识别的 datatype 不阻塞（按 plain literal 处理）
            if (!XsdDatatypeSupport.isValid(dtIri, value)) {
                Map<String, Object> err = new java.util.LinkedHashMap<>();
                err.put("severity", "ERROR");
                err.put("type", "INVALID_LITERAL");
                err.put("message", "字面量 \"" + value + "\" 不符合 datatype " + dt);
                err.put("location", f.get("predicateIri"));
                errors.add(err);
            }
        }
        return errors;
    }

    /**
     * 实例图写入成功后刷新概览统计。best-effort：统计刷新失败只告警，绝不影响知识写入主链路。
     *
     * @param changedTriples 本次实际变更的三元组数，为 0 时无需刷新
     */
    private void refreshOverviewStats(String graphUri, String tenantId, int changedTriples) {
        if (changedTriples <= 0 || graphUri == null || graphUri.isBlank()) {
            return;
        }
        try {
            overviewStatsService.onGraphMutated(graphUri, tenantId);
        } catch (Exception e) {
            log.warn("概览统计刷新触发失败（忽略）: graph={}, error={}", graphUri, e.getMessage());
        }
    }

    /**
     * 解析 graphUri 对应的租户 ID。优先取已解析的实例对象的 tenantId，
     * 否则按 graphUri 查实例、再按 graphUri 查本体，全部失败回退默认租户。
     */
    private String resolveTenantId(Optional<OntologyInstance> instanceOpt, String graphUri) {
        if (instanceOpt != null && instanceOpt.isPresent()) {
            String tid = instanceOpt.get().getTenantId();
            if (tid != null && !tid.isBlank()) return tid;
        }
        if (graphUri == null || graphUri.isBlank()) return "default";
        try {
            Optional<OntologyInstance> inst = instanceRepository.findByGraphUri(graphUri);
            if (inst.isPresent() && inst.get().getTenantId() != null && !inst.get().getTenantId().isBlank()) {
                return inst.get().getTenantId();
            }
        } catch (Exception ignored) {}
        try {
            Ontology ont = ontologyService.findById(graphUri);
            if (ont != null && ont.getTenantId() != null && !ont.getTenantId().isBlank()) {
                return ont.getTenantId();
            }
        } catch (Exception ignored) {}
        return "default";
    }
}
