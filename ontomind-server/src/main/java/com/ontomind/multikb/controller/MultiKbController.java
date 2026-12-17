package com.ontomind.multikb.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.response.Result;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.knowledgebase.model.KnowledgeBase;
import com.ontomind.knowledgebase.repository.KnowledgeBaseRepository;
import com.ontomind.multikb.model.MultiKbRequest;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.ontology.service.reasoning.ReasoningService.SparqlQueryResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Slf4j
@RestController
@RequestMapping("/api/v1/multi-kb")
@RequiredArgsConstructor
@Tag(name = "多模知识服务", description = "跨多知识库的 SPARQL 联合查询与 RDF 数据访问")
public class MultiKbController {

    private final ReasoningService reasoningService;
    private final OntologyInstanceRepository instanceRepository;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final ObjectMapper objectMapper;

    /**
     * 将 instanceId/graphKbId 列表解析为 graphUri 列表。
     * 若 id 已经是 graphUri 格式（含 ://），则直接使用。
     * 优先查 OntologyInstance，若未找到则尝试 KnowledgeBase (graph KB)。
     */
    private List<String> resolveGraphUris(List<String> instanceIds) {
        List<String> graphUris = new ArrayList<>();
        for (String id : instanceIds) {
            if (id.contains("://")) {
                log.info("[resolveGraphUris] 直接使用 graphUri: {}", id);
                graphUris.add(id);
            } else {
                var optInst = instanceRepository.findById(id);
                if (optInst.isPresent()) {
                    String gUri = optInst.get().getGraphUri();
                    log.info("[resolveGraphUris] instanceId={} → graphUri={} (name={})",
                            id, gUri, optInst.get().getName());
                    graphUris.add(gUri);
                } else {
                    // 尝试作为 KnowledgeBase (graph KB) 查找
                    var optKb = knowledgeBaseRepository.findById(id);
                    if (optKb.isPresent()) {
                        KnowledgeBase kb = optKb.get();
                        if (kb.getCategory() == KnowledgeBase.Category.graph) {
                            String resolvedUri = resolveGraphKbToUri(kb);
                            if (resolvedUri != null) {
                                graphUris.add(resolvedUri);
                                log.info("[resolveGraphUris] graphKbId={} → graphUri={} (name={})",
                                        id, resolvedUri, kb.getName());
                            } else {
                                log.warn("[resolveGraphUris] graphKbId={} (name={}) configJson 中未配置 ontologyInstanceId 或 graphUri，无法解析为 Jena TDB2 图",
                                        id, kb.getName());
                            }
                        } else {
                            log.warn("[resolveGraphUris] kbId={} 类型为 {}，不支持 SPARQL 查询", id, kb.getCategory());
                        }
                    } else {
                        log.warn("[resolveGraphUris] instanceId={} 在数据库（OntologyInstance + KnowledgeBase）中均不存在，已跳过", id);
                    }
                }
            }
        }
        log.info("[resolveGraphUris] 输入 {} 个 instanceId，解析出 {} 个 graphUri: {}",
                instanceIds.size(), graphUris.size(), graphUris);
        return graphUris;
    }

    /**
     * 从 graph KB 的 configJson 中提取关联的 ontology instance graphUri。
     * 支持两种配置方式：
     * 1. ontologyInstanceId: 关联的本体实例 ID
     * 2. graphUri: 直接指定的图 URI
     */
    private String resolveGraphKbToUri(KnowledgeBase kb) {
        try {
            JsonNode config = objectMapper.readTree(kb.getConfigJson());

            // 方式1: 通过 ontologyInstanceId 关联本体实例
            if (config.has("ontologyInstanceId")) {
                String ontInstanceId = config.get("ontologyInstanceId").asText();
                if (ontInstanceId != null && !ontInstanceId.isEmpty()) {
                    var optInst = instanceRepository.findById(ontInstanceId);
                    if (optInst.isPresent()) {
                        log.info("[resolveGraphKbToUri] graphKb={} → ontologyInstanceId={} → graphUri={}",
                                kb.getId(), ontInstanceId, optInst.get().getGraphUri());
                        return optInst.get().getGraphUri();
                    }
                    log.warn("[resolveGraphKbToUri] graphKb={} 引用的 ontologyInstanceId={} 不存在",
                            kb.getId(), ontInstanceId);
                }
            }

            // 方式2: 直接指定 graphUri
            if (config.has("graphUri")) {
                String graphUri = config.get("graphUri").asText();
                if (graphUri != null && !graphUri.isEmpty()) {
                    log.info("[resolveGraphKbToUri] graphKb={} → 直接使用 configJson 中的 graphUri={}",
                            kb.getId(), graphUri);
                    return graphUri;
                }
            }
        } catch (Exception e) {
            log.warn("[resolveGraphKbToUri] 解析 graph KB configJson 失败: kbId={}, error={}",
                    kb.getId(), e.getMessage());
        }
        return null;
    }

    @PostMapping("/sparql")
    @Operation(summary = "多知识库联合 SPARQL 查询")
    public Result<Map<String, Object>> multiKbSparqlQuery(@Valid @RequestBody MultiKbRequest.SparqlQueryRequest request) {
        List<String> graphUris = resolveGraphUris(request.getInstanceIds());
        log.info("多KB SPARQL 查询: instanceIds={}, resolvedGraphUris={}", request.getInstanceIds().size(), graphUris.size());
        if (graphUris.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("success", false);
            empty.put("errorMessage", "未找到有效的本体实例");
            empty.put("results", List.of());
            return Result.success(empty);
        }
        String tenantId = instanceRepository.findByGraphUri(graphUris.get(0))
                .map(OntologyInstance::getTenantId).orElse("default");
        SparqlQueryResult result = reasoningService.executeMultiGraphSparqlQuery(tenantId, graphUris, request.getQuery());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("success", result.isSuccess());
        response.put("variables", result.getVariables());
        response.put("results", result.getResults());
        response.put("resultCount", result.getResultCount());
        if (!result.isSuccess()) {
            response.put("errorMessage", result.getErrorMessage());
        }
        return Result.success(response);
    }

    @PostMapping("/probe-schema")
    @Operation(summary = "多知识库 Schema 探测（P3-1: 合并查询 + 一次扫描所有图谱）")
    public Result<Map<String, Object>> multiKbProbeSchema(@Valid @RequestBody MultiKbRequest.ProbeSchemaRequest request) {
        List<String> graphUris = resolveGraphUris(request.getInstanceIds());
        log.info("多KB Schema 探测: instanceIds={}, resolvedGraphUris={}", request.getInstanceIds().size(), graphUris.size());

        Map<String, Object> merged = new LinkedHashMap<>();
        List<Map<String, String>> allClasses = new ArrayList<>();
        List<Map<String, String>> allObjProps = new ArrayList<>();
        List<Map<String, String>> allDataProps = new ArrayList<>();
        Set<String> seenClassIris = new HashSet<>();
        Set<String> seenObjPropIris = new HashSet<>();

        if (graphUris.isEmpty()) {
            merged.put("classes", allClasses);
            merged.put("objectProperties", allObjProps);
            merged.put("datatypeProperties", allDataProps);
            merged.put("totalClasses", 0);
            merged.put("totalProperties", 0);
            return Result.success(merged);
        }

        // 多图查询跨图需同租户（均为实例 ABox 图），取首个 graphUri 解析 tenantId
        final String tenantId = instanceRepository.findByGraphUri(graphUris.get(0))
                .map(OntologyInstance::getTenantId).orElse("default");

        // P3-1: 一次性扫描所有图谱（不再逐个 graphUri 循环）
        // 并行执行类查询、属性查询、domain 查询和属性类型查询
        String classQuery = "SELECT DISTINCT ?class ?classLabel WHERE { ?s a ?class . OPTIONAL { ?class rdfs:label ?classLabel } } LIMIT 500";
        String propQuery = "SELECT DISTINCT ?prop WHERE { ?s ?prop ?o } LIMIT 500";
        String domainQuery = "SELECT DISTINCT ?prop ?domain WHERE { ?prop rdfs:domain ?domain } LIMIT 500";
        String rangeQuery = "SELECT DISTINCT ?prop ?range WHERE { ?prop rdfs:range ?range } LIMIT 500";
        // 区分数据属性（值为 literal）和对象属性（值为 URI）
        String literalPropQuery = "SELECT DISTINCT ?prop WHERE { ?s ?prop ?o . FILTER(isLiteral(?o)) } LIMIT 500";
        String nonLiteralPropQuery = "SELECT DISTINCT ?prop WHERE { ?s ?prop ?o . FILTER(!isLiteral(?o)) } LIMIT 500";

        java.util.concurrent.CompletableFuture<SparqlQueryResult> classFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeMultiGraphSparqlQuery(tenantId, graphUris, classQuery));
        java.util.concurrent.CompletableFuture<SparqlQueryResult> propFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeMultiGraphSparqlQuery(tenantId, graphUris, propQuery));
        java.util.concurrent.CompletableFuture<SparqlQueryResult> domainFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeMultiGraphSparqlQuery(tenantId, graphUris, domainQuery));
        java.util.concurrent.CompletableFuture<SparqlQueryResult> rangeFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeMultiGraphSparqlQuery(tenantId, graphUris, rangeQuery));
        java.util.concurrent.CompletableFuture<SparqlQueryResult> literalPropFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeMultiGraphSparqlQuery(tenantId, graphUris, literalPropQuery));
        java.util.concurrent.CompletableFuture<SparqlQueryResult> nonLiteralPropFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeMultiGraphSparqlQuery(tenantId, graphUris, nonLiteralPropQuery));

        SparqlQueryResult classResult = classFuture.join();
        if (classResult.isSuccess() && classResult.getResults() != null) {
            for (var row : classResult.getResults()) {
                String iri = row.get("class");
                if (iri != null && seenClassIris.add(iri)) {
                    Map<String, String> entry = new LinkedHashMap<>();
                    entry.put("iri", iri);
                    entry.put("label", row.getOrDefault("classLabel", iri));
                    allClasses.add(entry);
                }
            }
        }

        SparqlQueryResult propResult = propFuture.join();
        if (propResult.isSuccess() && propResult.getResults() != null) {
            for (var row : propResult.getResults()) {
                String iri = row.get("prop");
                if (iri != null && seenObjPropIris.add(iri)) {
                    Map<String, String> entry = new LinkedHashMap<>();
                    entry.put("iri", iri);
                    allObjProps.add(entry);
                }
            }
        }

        // 查询各属性的 rdfs:domain，合并到属性条目中
        SparqlQueryResult domainResult = domainFuture.join();
        Map<String, String> propDomainMap = new LinkedHashMap<>();
        if (domainResult.isSuccess() && domainResult.getResults() != null) {
            for (var row : domainResult.getResults()) {
                String propIri = row.get("prop");
                String domainIri = row.get("domain");
                if (propIri != null && domainIri != null) {
                    // 取第一个 domain（多数属性只有一个 domain）
                    propDomainMap.putIfAbsent(propIri, domainIri);
                }
            }
        }
        for (var p : allObjProps) {
            String iri = p.get("iri");
            if (iri != null && propDomainMap.containsKey(iri)) {
                p.put("domain", propDomainMap.get(iri));
            }
        }
        log.info("Schema domain 信息: {}/{} 属性有 rdfs:domain", propDomainMap.size(), allObjProps.size());

        // 查询各属性的 rdfs:range，合并到属性条目中
        SparqlQueryResult rangeResult = rangeFuture.join();
        Map<String, String> propRangeMap = new LinkedHashMap<>();
        if (rangeResult.isSuccess() && rangeResult.getResults() != null) {
            for (var row : rangeResult.getResults()) {
                String propIri = row.get("prop");
                String rangeIri = row.get("range");
                if (propIri != null && rangeIri != null) {
                    propRangeMap.putIfAbsent(propIri, rangeIri);
                }
            }
        }
        for (var p : allObjProps) {
            String iri = p.get("iri");
            if (iri != null && propRangeMap.containsKey(iri)) {
                p.put("range", propRangeMap.get(iri));
            }
        }
        log.info("Schema range 信息: {}/{} 属性有 rdfs:range", propRangeMap.size(), allObjProps.size());

        // P3-1: 数据属性值采样 — 对常见属性采样 5 个真实值，帮助 LLM 了解实际存储格式
        // 优先采样：名称类 > 日期类 > 数值类 > 分类类
        Map<String, List<String>> dataPropSamples = new LinkedHashMap<>();
        List<String> nameLikeProps = new ArrayList<>();
        List<String> dateLikeProps = new ArrayList<>();
        List<String> otherProps = new ArrayList<>();
        for (var p : allObjProps) {
            String iri = p.get("iri");
            if (iri != null) {
                String lower = iri.toLowerCase();
                if (lower.contains("name") || lower.contains("label") || lower.contains("title")) {
                    nameLikeProps.add(iri);
                } else if (lower.contains("date") || lower.contains("time")
                    || lower.contains("day") || lower.contains("month") || lower.contains("year")) {
                    dateLikeProps.add(iri);
                } else if (lower.contains("amount") || lower.contains("price") || lower.contains("value")
                    || lower.contains("level") || lower.contains("status") || lower.contains("type")
                    || lower.contains("category") || lower.contains("code") || lower.contains("id")) {
                    otherProps.add(iri);
                }
            }
        }
        // 按优先级合并：名称 → 日期 → 其他，最多 15 个
        List<String> sampleProps = new ArrayList<>();
        sampleProps.addAll(nameLikeProps);
        sampleProps.addAll(dateLikeProps);
        sampleProps.addAll(otherProps);
        if (sampleProps.size() > 15) {
            sampleProps = sampleProps.subList(0, 15);
        }
        // 并行执行数据属性采样查询
        if (!sampleProps.isEmpty()) {
            List<java.util.concurrent.CompletableFuture<Void>> sampleFutures = new ArrayList<>();
            java.util.concurrent.ConcurrentHashMap<String, List<String>> concurrentSamples = new java.util.concurrent.ConcurrentHashMap<>();
            for (String propIri : sampleProps) {
                sampleFutures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {
                        String sampleQuery = String.format(
                            "SELECT DISTINCT ?val WHERE { ?s <%s> ?val } LIMIT 5", propIri);
                        SparqlQueryResult sampleResult = reasoningService.executeMultiGraphSparqlQuery(tenantId, graphUris, sampleQuery);
                        if (sampleResult.isSuccess() && sampleResult.getResults() != null) {
                            List<String> values = new ArrayList<>();
                            for (var row : sampleResult.getResults()) {
                                String val = row.get("val");
                                if (val != null && val.length() < 200) {
                                    values.add(val);
                                }
                            }
                            if (!values.isEmpty()) {
                                concurrentSamples.put(propIri, values);
                            }
                        }
                    } catch (Exception e) {
                        log.debug("数据采样跳过 {}: {}", propIri, e.getMessage());
                    }
                }));
            }
            java.util.concurrent.CompletableFuture.allOf(
                sampleFutures.toArray(new java.util.concurrent.CompletableFuture[0])).join();
            dataPropSamples.putAll(concurrentSamples);
        }

        // 区分数据属性（值为 literal）和对象属性（值为 URI）
        Set<String> dataPropsWithData = new LinkedHashSet<>();
        SparqlQueryResult literalResult = literalPropFuture.join();
        if (literalResult.isSuccess() && literalResult.getResults() != null) {
            for (var row : literalResult.getResults()) {
                String iri = row.get("prop");
                if (iri != null) dataPropsWithData.add(iri);
            }
        }
        Set<String> objPropsWithData = new LinkedHashSet<>();
        SparqlQueryResult nonLiteralResult = nonLiteralPropFuture.join();
        if (nonLiteralResult.isSuccess() && nonLiteralResult.getResults() != null) {
            for (var row : nonLiteralResult.getResults()) {
                String iri = row.get("prop");
                if (iri != null) objPropsWithData.add(iri);
            }
        }
        // 构建没有数据的属性列表（DB schema 中定义但 TDB2 中无实例的）
        // 由于 probe 只扫描 TDB2 实际数据，这里返回空列表
        // 完整实现需要对比 DB schema 定义 vs TDB2 实际数据
        List<String> objPropsWithoutData = new ArrayList<>();
        List<String> dataPropsWithoutData = new ArrayList<>();

        merged.put("classes", allClasses);
        merged.put("objectProperties", allObjProps);
        merged.put("datatypeProperties", allDataProps);
        merged.put("dataPropertySamples", dataPropSamples);
        merged.put("objectPropertiesWithData", new ArrayList<>(objPropsWithData));
        merged.put("objectPropertiesWithoutData", objPropsWithoutData);
        merged.put("dataPropertiesWithData", new ArrayList<>(dataPropsWithData));
        merged.put("dataPropertiesWithoutData", dataPropsWithoutData);
        merged.put("totalClasses", allClasses.size());
        merged.put("totalProperties", allObjProps.size() + allDataProps.size());
        log.info("多KB Schema 探测完成: {} 类, {} 属性 (objWithData={}, dataWithData={}, 无数据=0), {} 个属性有采样值",
                allClasses.size(), allObjProps.size(), objPropsWithData.size(), dataPropsWithData.size(), dataPropSamples.size());
        return Result.success(merged);
    }

    @GetMapping(value = "/rdf-data", produces = "text/turtle")
    @Operation(summary = "获取知识库的 RDF 数据（Turtle 格式）")
    public void getKbRdfData(
            @RequestParam String instanceId,
            @RequestParam(defaultValue = "turtle") String format,
            jakarta.servlet.http.HttpServletResponse response) throws IOException {
        log.info("导出 RDF 数据: instanceId={}, format={}", instanceId, format);
        String graphUri = instanceId.contains("://") ? instanceId
                : instanceRepository.findById(instanceId).map(OntologyInstance::getGraphUri).orElse(instanceId);
        String tenantId = instanceRepository.findByGraphUri(graphUri)
                .map(OntologyInstance::getTenantId).orElse("default");
        String ttl = reasoningService.exportModelAsTurtle(tenantId, graphUri, 10000);
        byte[] bytes = ttl.getBytes(StandardCharsets.UTF_8);
        String filename = "kb_rdf_data.ttl";
        response.setContentType("text/turtle");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8));
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
        response.getOutputStream().flush();
    }

    @GetMapping("/kb-list/vector")
    @Operation(summary = "获取向量库列表")
    public Result<List<Map<String, Object>>> listVectorKbs() {
        log.info("获取向量库列表");
        List<KnowledgeBase> kbs = knowledgeBaseRepository.findByTenantIdAndCategory("default", KnowledgeBase.Category.rag);
        List<Map<String, Object>> result = new ArrayList<>();
        for (KnowledgeBase kb : kbs) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", kb.getId());
            entry.put("name", kb.getName());
            entry.put("category", kb.getCategory().name());
            entry.put("backend", kb.getBackend().name());
            entry.put("status", kb.getStatus() != null ? kb.getStatus().name() : "disconnected");
            result.add(entry);
        }
        return Result.success(result);
    }

    @GetMapping("/kb-list/graph")
    @Operation(summary = "获取图库列表")
    public Result<List<Map<String, Object>>> listGraphKbs() {
        log.info("获取图库列表");
        List<KnowledgeBase> kbs = knowledgeBaseRepository.findByTenantIdAndCategory("default", KnowledgeBase.Category.graph);
        List<Map<String, Object>> result = new ArrayList<>();
        for (KnowledgeBase kb : kbs) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", kb.getId());
            entry.put("name", kb.getName());
            entry.put("category", kb.getCategory().name());
            entry.put("backend", kb.getBackend().name());
            entry.put("status", kb.getStatus() != null ? kb.getStatus().name() : "disconnected");
            result.add(entry);
        }
        return Result.success(result);
    }

    @GetMapping("/kb-list/ontology")
    @Operation(summary = "获取本体库列表（按租户+实例）")
    public Result<List<Map<String, Object>>> listOntologyKbs() {
        log.info("获取本体库列表");
        List<OntologyInstance> instances = instanceRepository.findByTenantIdOrderByCreatedAtDesc("default");
        List<Map<String, Object>> result = new ArrayList<>();
        for (OntologyInstance inst : instances) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", inst.getId());
            entry.put("name", inst.getName());
            entry.put("tenantId", inst.getTenantId());
            entry.put("graphUri", inst.getGraphUri());
            entry.put("ontologyId", inst.getOntologyId());
            entry.put("description", inst.getDescription());
            result.add(entry);
        }
        return Result.success(result);
    }
}
