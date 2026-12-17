package com.ontomind.ontology.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.mdp.MdpCatalogNotifier;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.mdp.MdpCatalogNotifier;
import com.ontomind.common.response.Result;
import com.ontomind.mdp.MdpCatalogNotifier;
import com.ontomind.common.util.LlmHttpClientFactory;
import com.ontomind.common.util.OntologyNamespaces;
import com.ontomind.common.util.TtlSyntaxFixer;
import com.ontomind.iam.SparqlGuard;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.rule.model.BusinessRule;
import com.ontomind.rule.service.RuleService;
import com.ontomind.rule.service.SwrlBuiltinCatalog;
import com.ontomind.rule.util.SwrlAggregateSplitter;
import com.ontomind.rule.validation.SwrlSyntaxValidator;
import com.ontomind.shacl.engine.ShaclShapeGenerator;
import com.ontomind.shacl.service.ShaclShapeService;
import com.ontomind.systemconfig.service.SystemConfigService;
import com.ontomind.ontology.model.LinkType;
import com.ontomind.ontology.model.ObjectType;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.service.KnowledgeUpdateService;
import com.ontomind.ontology.service.OntologyService;
import com.ontomind.ontology.service.OntologyTtlArchiveService;
import com.ontomind.ontology.service.OverviewStatsService;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.connector.model.FileUpload;
import com.ontomind.connector.service.DataSourceService;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.service.FileUploadService;
import com.ontomind.connector.storage.StorageException;
import com.ontomind.connector.storage.StorageStrategy;
import com.ontomind.connector.storage.StorageStrategyFactory;
import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.model.ReasoningConfigUtil;
import com.ontomind.tablerelationship.service.DomainService;
import com.ontomind.tablerelationship.service.RelationshipService;
import com.ontomind.tablerelationship.model.BusinessDomain;
import com.ontomind.tablerelationship.model.DomainTable;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.update.UpdateFactory;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.web.bind.annotation.*;


import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/v1/ontologies")
@RequiredArgsConstructor
@Tag(name = "本体管理", description = "本体增删改查、Markdown导入提取、TTL管理、实例化及SPARQL查询")
public class OntologyController {

    private final OntologyService ontologyService;
    private final MdpCatalogNotifier mdpCatalogNotifier;
    private final RuleService ruleService;
    private final ReasoningService reasoningService;
    private final KnowledgeUpdateService knowledgeUpdateService;
    private final OverviewStatsService overviewStatsService;
    private final InstantiationTaskRepository instantiationTaskRepository;
    private final OntologyInstanceRepository instanceRepository;
    private final FileUploadService fileUploadService;
    private final StorageStrategyFactory storageStrategyFactory;
    private final DataSourceService dataSourceService;
    private final DomainService domainService;
    private final RelationshipService relationshipService;
    private final ObjectMapper objectMapper;
    private final ShaclShapeService shaclShapeService;
    private final SystemConfigService systemConfigService;
    private final SparqlGuard sparqlGuard;
    private final OntologyTtlArchiveService ttlArchiveService;

    private final ExecutorService sseExecutor = new DelegatingSecurityContextExecutorService(
            new ThreadPoolExecutor(
                4, 32, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(256),
                r -> { Thread t = new Thread(r); t.setName("sse-onto-" + Thread.currentThread().getId()); t.setDaemon(true); return t; },
                new ThreadPoolExecutor.CallerRunsPolicy()
            )
    );

    /** 测试规则并结果写入TDB2 后台任务: jobId → 执行进度/结果（前端轮询展示物化执行过程） */
    private final java.util.concurrent.ConcurrentHashMap<String, Map<String, Object>> ruleApplyJobs =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 同一本体在途的规则写入任务: ontologyId → jobId（防止重复点击/并发执行） */
    private final java.util.concurrent.ConcurrentHashMap<String, String> ruleApplyRunning =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 仅测试规则（dry-run）后台任务: jobId → 进度/日志/结果（前端轮询展示流式日志） */
    private final java.util.concurrent.ConcurrentHashMap<String, Map<String, Object>> dryRunJobs =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 陈旧统计标记的最大展示时长（毫秒）：超过此值仍未能重算成功则回退展示旧值，避免前端永久空表 */
    private static final long OVERVIEW_STALE_HIDE_MAX_MS = 10 * 60_000L;

    /** 无 COMPLETED 任务存量库在线兜底的硬超时（毫秒）：此类库通常很小，同步请求快速失败，避免大图拖死 HTTP 连接 */
    private static final long OVERVIEW_INLINE_TIMEOUT_MS = 30_000L;

    @PreDestroy
    public void destroy() {
        sseExecutor.shutdown();
        try { sseExecutor.awaitTermination(10, TimeUnit.SECONDS); }
        catch (InterruptedException e) { sseExecutor.shutdownNow(); }
    }

    @Value("${file.storage.local.base-dir:./storage}")
    private String storageBaseDir;

    // ★ 废弃：Agent 服务地址，保留配置仅用于回退兼容
    @Value("${agent.base-url:http://localhost:8000}")
    private String agentServiceUrl;

    private final com.ontomind.modelconfig.repository.ModelProviderRepository modelProviderRepository;
    private final com.ontomind.modelconfig.repository.ModelConfigRepository modelConfigRepository;

    /**
     * 判断模型是否 embedding：capabilities 含 embedding，或 name/modelId 含 embed。
     * 用于 SWRL 补全等自动选模型场景，避免把 embedding 模型误当对话模型。
     */
    private static boolean isEmbeddingModel(com.ontomind.modelconfig.model.ModelConfig c) {
        String caps = c.getCapabilities() != null ? c.getCapabilities().toLowerCase() : "";
        if (caps.contains("embedding")) return true;
        String name = ((c.getName() != null ? c.getName() : "") + " " + (c.getModelId() != null ? c.getModelId() : "")).toLowerCase();
        return name.contains("embed");
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    @Operation(summary = "创建本体")
    public Result<Ontology> create(@RequestBody Ontology ontology) {
        Ontology result = ontologyService.create(ontology);
        mdpCatalogNotifier.notifyRefresh("OntologyController.create");
        return Result.success(result);
    }

    @GetMapping
    @Operation(summary = "查询所有本体（分页）")
    public Result<Map<String, Object>> findAll(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "100") int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<Ontology> result = ontologyService.findAll(pageable);
        return Result.success(buildPageResult(result, OntologyController::toSummaryMap));
    }

    @GetMapping("/stats")
    @Operation(summary = "获取本体统计（本体模型总数、版本总数）")
    public Result<Map<String, Long>> stats() {
        long ontologyCount = ontologyService.countDistinctNames();
        long totalVersions = ontologyService.findAll().size();
        return Result.success(Map.of("ontologyCount", ontologyCount, "totalVersions", totalVersions));
    }

    private static Map<String, Object> buildPageResult(Page<Ontology> p,
            java.util.function.Function<Ontology, Map<String, Object>> mapper) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("content", p.getContent().stream().map(mapper).collect(Collectors.toList()));
        r.put("totalElements", p.getTotalElements());
        r.put("totalPages", p.getTotalPages());
        r.put("number", p.getNumber());
        r.put("size", p.getSize());
        return r;
    }

    /** 列表排除 description TEXT 字段，保留统计数字（非 TEXT，无性能影响） */
    private static Map<String, Object> toSummaryMap(Ontology o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.getId());
        m.put("name", o.getName());
        m.put("version", o.getVersion());
        m.put("versionName", o.getVersionName());
        m.put("status", o.getStatus());
        m.put("classCount", o.getClassCount());
        m.put("propertyCount", o.getPropertyCount());
        m.put("ttlPath", o.getTtlPath());
        m.put("instantiated", o.getInstantiated());
        m.put("createdAt", o.getCreatedAt());
        m.put("updatedAt", o.getUpdatedAt());
        return m;
    }

    @GetMapping("/swrl-count")
    @Operation(summary = "统计已实例化的SWRL规则数量")
    public Result<Long> getSwrlRuleCount() {
        return Result.success(reasoningService.countSwrlRules());
    }

    @GetMapping("/extraction-default-prompt")
    @Operation(summary = "获取默认本体提取系统提示词", description = "Markdown 自动提取本体使用的默认 systemPrompt（由后端统一维护，不依赖 Agent 服务）")
    public Result<Map<String, String>> getDefaultExtractionPrompt() {
        return Result.success(Map.of("prompt", DEFAULT_EXTRACTION_SYSTEM_PROMPT));
    }

    // 已知静态端点名称列表（用于排除 /{id} 的误匹配）
    private static final Set<String> KNOWN_ENDPOINTS = Set.of(
            "batch", "import-markdown-stream", "import", "import-ttl", "save-version", "swrl-count"
    );

    @GetMapping("/{id}")
    @Operation(summary = "查询本体详情")
    public Result<Ontology> findById(@PathVariable String id) {
        // 防止静态端点名被当作 ID 处理（当 GET 请求误到达此端点时）
        if (KNOWN_ENDPOINTS.contains(id)) {
            throw new com.ontomind.common.exception.NotFoundException(
                    "请使用 POST 方法访问此端点: /" + id);
        }
        return Result.success(ontologyService.findById(id));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    @Operation(summary = "更新本体")
    public Result<Ontology> update(@PathVariable String id, @RequestBody Ontology ontology) {
        Ontology result = ontologyService.update(id, ontology);
        // ★ 若本次更新改了本体名称，同步 TTL 头部的 rdfs:label（versionInfo 由 rename 路径负责）
        if (ontology.getName() != null && !ontology.getName().isBlank()) {
            syncTtlHeaderAfterRename(result, ontology.getName(), null);
        }
        mdpCatalogNotifier.notifyRefresh("OntologyController.update");
        return Result.success(result);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    @Operation(summary = "删除本体")
    public Result<Void> delete(@PathVariable String id) {
        Ontology ontology = null;
        try {
            ontology = ontologyService.findById(id);
        } catch (Exception ignored) {
            // 记录不存在时按原逻辑交给 delete 处理
        }
        ontologyService.delete(id);
        if (ontology != null) {
            ttlArchiveService.delete(ontology);
        }
        mdpCatalogNotifier.notifyRefresh("OntologyController.delete");
        return Result.success();
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/batch")
    @Operation(summary = "批量删除本体")
    public Result<Map<String, Object>> batchDelete(@RequestBody List<String> ids) {
        // 先取待删除版本信息，删除成功后清理 MinIO 归档
        List<Ontology> toArchive = new ArrayList<>();
        if (ids != null) {
            for (String id : ids) {
                try {
                    Ontology o = ontologyService.findById(id);
                    if (o != null) {
                        toArchive.add(o);
                    }
                } catch (Exception ignored) {
                    // 单条不存在不影响批量删除
                }
            }
        }
        Map<String, Object> result = ontologyService.batchDelete(ids);
        // 仅清理删除成功的版本归档，删除失败的行仍保留在库中
        java.util.Set<String> failedIds = new java.util.HashSet<>();
        Object errorsObj = result != null ? result.get("errors") : null;
        if (errorsObj instanceof List<?> errorList) {
            for (Object err : errorList) {
                if (err instanceof Map<?, ?> errMap && errMap.get("id") != null) {
                    failedIds.add(errMap.get("id").toString());
                }
            }
        }
        for (Ontology o : toArchive) {
            if (!failedIds.contains(o.getId())) {
                ttlArchiveService.delete(o);
            }
        }
        mdpCatalogNotifier.notifyRefresh("OntologyController.batchDelete");
        return Result.success(result);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/rename")
    @Operation(summary = "重命名本体版本")
    public Result<Ontology> rename(@PathVariable String id, @RequestBody Map<String, String> body) {
        Ontology ontology = ontologyService.findById(id);
        String oldName = ontology.getName();
        String oldVersionName = ontology.getVersionName();
        String oldVersion = ontology.getVersion();
        String newName = body.get("name");
        String newVersionName = body.get("versionName");
        boolean changed = false;
        if (newName != null && !newName.isBlank()) {
            ontology.setName(newName);
            changed = true;
        }
        if (newVersionName != null && !newVersionName.isBlank()) {
            ontology.setVersionName(newVersionName);
            changed = true;
        }
        if (changed) {
            ontologyService.update(id, ontology);
            // ★ 重命名后同步 TTL 文件头部的 rdfs:label / owl:versionInfo，
            //    否则下载/导出的 TTL 本体声明仍显示旧名称与旧版本号。
            syncTtlHeaderAfterRename(ontology, newName, newVersionName);
            // ★ MinIO 归档随重命名迁移到新的 本体模型/<名称>/<版本>.ttl
            String oldLabel = (oldVersionName != null && !oldVersionName.isBlank()) ? oldVersionName : oldVersion;
            ttlArchiveService.moveArchive(oldName, oldLabel, ontology);
        }
        return Result.success(ontology);
    }

    /**
     * 重命名后同步 TTL 文件头部的 rdfs:label / owl:versionInfo。
     * 限定在 owl:Ontology 声明块内替换，保留其余内容与格式；失败仅告警，不阻断重命名本身。
     */
    private void syncTtlHeaderAfterRename(Ontology ontology, String newName, String newVersionName) {
        if (ontology.getTtlPath() == null || ontology.getTtlPath().isBlank()) {
            return;
        }
        Path ttlPath = Paths.get(ontology.getTtlPath());
        if (!Files.exists(ttlPath)) {
            return;
        }
        try {
            String ttl = Files.readString(ttlPath, StandardCharsets.UTF_8);
            // ★ 用限定在 owl:Ontology 声明块内的替换（而非全文 replaceFirst），避免误改
            //    类/属性的 rdfs:label；头部缺失 rdfs:label/owl:versionInfo 时能自动补入。
            String updated = updateTtlLabelAndVersion(ttl, newName, newVersionName);
            if (updated != null && !updated.equals(ttl)) {
                Files.writeString(ttlPath, updated, StandardCharsets.UTF_8);
                log.info("重命名后已同步 TTL 头部: id={}, name={}, versionName={}",
                        ontology.getId(), newName, newVersionName);
            }
        } catch (IOException e) {
            log.warn("重命名后同步 TTL 头部失败（不影响重命名）: id={}, error={}",
                    ontology.getId(), e.getMessage());
        }
    }

    /**
     * 解析路径参数中的本体 ID。
     * 1. jenaModelName（inst_{ontologyId}_v{version}）→ 提取真正的 ontologyId；
     * 2. 实例 ID（instanceId UUID）→ 反查关联的 ontologyId（Agent 常把实例 ID 当 ontology_id 传入）；
     * 3. 否则原样返回。
     *
     * 防御性校验：若传入「租户/实例」这类人类可读名（含 `/`），说明调用方（前端/Agent）
     * 未把实例名解析成实例 ID，直接抛 NotFoundException 返回 404，而不是静默返回空列表，
     * 避免掩盖「名字未解析」这类上游 bug。
     */
    private String resolveOntologyId(String id) {
        if (id != null && id.contains("/")) {
            throw new NotFoundException("本体不存在或实例名未解析: " + id
                    + "（请使用本体 ID，或先把「租户/实例」名解析为实例 ID）");
        }
        if (id != null && id.startsWith("inst_")) {
            // 格式: inst_{ontologyId}_v{version}，去掉 inst_ 前缀
            String rest = id.substring(5);
            // 去掉 _v{version} 后缀（找最后一个 _v）
            int vIndex = rest.lastIndexOf("_v");
            if (vIndex > 0) {
                return rest.substring(0, vIndex);
            }
        }
        // instanceId（UUID）→ 反查关联的本体 ID：Agent 侧常把「实例 ID」当 ontology_id 传给
        // object-types/link-types，若不解反查会按本体 ID 查到空，导致 TBox schema 丢失
        if (id != null && !id.isBlank()) {
            try {
                Optional<OntologyInstance> inst = instanceRepository.findById(id);
                if (inst.isPresent() && inst.get().getOntologyId() != null && !inst.get().getOntologyId().isBlank()) {
                    return inst.get().getOntologyId();
                }
            } catch (Exception ignored) {
                // 非实例 ID 时忽略，按原样返回
            }
        }
        return id;
    }

    /**
     * 解析 TDB2 模型（命名图 / 本体 ID）所属租户 ID，供 per-tenant TDB2 数据集路由使用。
     * 优先按实例 graphUri 查找，其次按本体 ID 查找；均未命中时回退到 default。
     */
    private String resolveTenantId(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return "default";
        }
        try {
            Optional<OntologyInstance> inst = instanceRepository.findByGraphUri(modelId);
            if (inst.isPresent() && inst.get().getTenantId() != null && !inst.get().getTenantId().isBlank()) {
                return inst.get().getTenantId();
            }
            if (inst.isEmpty()) {
                // 按 graphUri 未命中属常态（调用方常传本体模型 ID 而非实例 graphUri），下方还会按本体 ID 反查；
                // 这里不再告警，仅当两条路都失败时才在末尾 warn，避免刷误导性的「回退 default」日志。
                log.debug("resolveTenantId: 按 graphUri 未找到本体实例，继续按本体 ID 反查: {}", modelId);
            }
        } catch (Exception e) {
            // findByGraphUri 非唯一（同名实例撞图）等会抛 IncorrectResultSizeDataAccessException，
            // 这里不能静默吞掉：读错租户目录会导致命名图为空（「未加载到tdb2」），须留痕可定位。
            log.warn("resolveTenantId: 按 graphUri 反查实例失败（疑似 graphUri 非唯一），将回退 default: modelId={}, error={}",
                    modelId, e.getMessage());
        }
        try {
            Ontology ont = ontologyService.findById(modelId);
            if (ont != null && ont.getTenantId() != null && !ont.getTenantId().isBlank()) {
                return ont.getTenantId();
            }
        } catch (Exception e) {
            log.warn("resolveTenantId: 按本体 ID 反查失败: modelId={}, error={}", modelId, e.getMessage());
        }
        log.warn("resolveTenantId: 无法解析租户，回退 default: {}", modelId);
        return "default";
    }

    @GetMapping("/{id}/object-types")
    @Operation(summary = "查询对象类型")
    public Result<List<ObjectType>> findObjectTypes(@PathVariable String id) {
        return Result.success(ontologyService.findObjectTypes(resolveOntologyId(id)));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/object-types")
    @Operation(summary = "创建对象类型")
    public Result<ObjectType> createObjectType(@PathVariable String id, @RequestBody ObjectType objectType) {
        ObjectType result = ontologyService.createObjectType(id, objectType);
        // ★ 新增类后立即落盘 TTL 文件，保证 DB 与 TTL 一致（与更新/删除保持一致）
        syncTtlFromDb(resolveOntologyId(id));
        mdpCatalogNotifier.notifyRefresh("OntologyController.createObjectType");
        return Result.success(result);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/object-types/{objectTypeId}")
    @Operation(summary = "更新对象类型")
    public Result<ObjectType> updateObjectType(@PathVariable String id, @PathVariable String objectTypeId,
            @RequestBody ObjectType objectType) {
        ObjectType result = ontologyService.updateObjectType(objectTypeId, objectType);
        // ★ 改类后立即落盘 TTL 文件，避免「在线查看 TTL」读到旧内容、与导出结果不一致
        syncTtlFromDb(resolveOntologyId(id));
        mdpCatalogNotifier.notifyRefresh("OntologyController.updateObjectType");
        return Result.success(result);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/object-types/{objectTypeId}")
    @Operation(summary = "删除对象类型")
    public Result<Void> deleteObjectType(@PathVariable String id, @PathVariable String objectTypeId) {
        ontologyService.deleteObjectType(objectTypeId);
        // ★ 删除类后立即落盘 TTL 文件，保证 DB 与 TTL 一致（与更新/新增保持一致）
        syncTtlFromDb(resolveOntologyId(id));
        mdpCatalogNotifier.notifyRefresh("OntologyController.deleteObjectType");
        return Result.success();
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/object-types/{objectTypeId}/position")
    @Operation(summary = "更新对象类型位置")
    public Result<ObjectType> updateObjectPosition(
            @PathVariable String id,
            @PathVariable String objectTypeId,
            @RequestBody Map<String, Double> position) {
        return Result.success(ontologyService.updateObjectPosition(objectTypeId, position));
    }

    @GetMapping("/{id}/link-types")
    @Operation(summary = "查询关联类型")
    public Result<List<LinkType>> findLinkTypes(@PathVariable String id) {
        return Result.success(ontologyService.findLinkTypes(resolveOntologyId(id)));
    }

    @GetMapping("/{id}/property-stats")
    @Operation(summary = "获取对象属性与数据属性统计", description = "口径与版本列表一致：对象属性=LinkType 行数，数据属性=range 为 XSD 的 LinkType + 各 ObjectType.propertiesJson 条目（按 iri+domain 去重）")
    public Result<Map<String, Object>> getPropertyStats(@PathVariable String id) {
        String ontologyId = resolveOntologyId(id);
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("objectPropertyCount", countObjectPropertyLinks(ontologyId));
        stats.put("dataPropertyCount", countDataPropertiesFromDb(ontologyId));
        return Result.success(stats);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/link-types")
    @Operation(summary = "创建关联类型")
    public Result<LinkType> createLinkType(@PathVariable String id, @RequestBody LinkType linkType) {
        LinkType result = ontologyService.createLinkType(id, linkType);
        // ★ 新增属性后立即落盘 TTL 文件，保证 DB 与 TTL 一致（与更新/删除保持一致）
        syncTtlFromDb(resolveOntologyId(id));
        mdpCatalogNotifier.notifyRefresh("OntologyController.createLinkType");
        return Result.success(result);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/link-types/{linkTypeId}")
    @Operation(summary = "更新关联类型")
    public Result<LinkType> updateLinkType(@PathVariable String id, @PathVariable String linkTypeId,
            @RequestBody LinkType linkType) {
        LinkType result = ontologyService.updateLinkType(linkTypeId, linkType);
        // ★ 改属性后立即落盘 TTL 文件，避免「在线查看 TTL」读到旧内容、与导出结果不一致
        syncTtlFromDb(resolveOntologyId(id));
        mdpCatalogNotifier.notifyRefresh("OntologyController.updateLinkType");
        return Result.success(result);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/link-types/{linkTypeId}")
    @Operation(summary = "删除关联类型")
    public Result<Void> deleteLinkType(@PathVariable String id, @PathVariable String linkTypeId) {
        ontologyService.deleteLinkType(linkTypeId);
        // ★ 删除属性后立即落盘 TTL 文件，保证 DB 与 TTL 一致（与更新/新增保持一致）
        syncTtlFromDb(resolveOntologyId(id));
        mdpCatalogNotifier.notifyRefresh("OntologyController.deleteLinkType");
        return Result.success();
    }

    @GetMapping("/{id}/swrl-vocabulary")
    @Operation(summary = "获取 SWRL 规则构建词汇表",
               description = "聚合 DB 中的 ObjectType(类)、LinkType(对象属性)、ObjectType.propertiesJson(数据属性)，以及 SWRL builtins 目录，返回统一词汇表供前端 SWRL 规则构建器使用")
    public Result<Map<String, Object>> getSwrlVocabulary(@PathVariable String id) {
        String ontologyId = resolveOntologyId(id);

        // 1. 从 DB 获取 ObjectType（类）
        List<ObjectType> objectTypes = ontologyService.findObjectTypes(ontologyId);

        // 2. 从 DB 获取 LinkType（对象属性 + 部分数据属性）
        List<LinkType> linkTypes = ontologyService.findLinkTypes(ontologyId);

        // 3. 构建 classes 列表
        List<Map<String, String>> classes = new java.util.ArrayList<>();
        for (ObjectType ot : objectTypes) {
            Map<String, String> cls = new java.util.LinkedHashMap<>();
            cls.put("id", ot.getId());
            cls.put("iri", ot.getIri());
            cls.put("label", ot.getLabel());
            cls.put("shortName", swrlAtomName(ot.getIri(), ot.getLabel()));
            if (ot.getDescription() != null && !ot.getDescription().isBlank()) {
                cls.put("description", ot.getDescription());
            }
            classes.add(cls);
        }

        // 4. 构建 objectProperties 和 dataProperties 列表
        List<Map<String, String>> objectProperties = new java.util.ArrayList<>();
        List<Map<String, String>> dataProperties = new java.util.ArrayList<>();

        // 预先构建 classIri → ObjectType 和 namespace → ObjectType 的映射（用于 fallback domain 匹配）
        java.util.Map<String, ObjectType> classByIri = new java.util.LinkedHashMap<>();
        java.util.Map<String, ObjectType> classByNs = new java.util.LinkedHashMap<>();
        for (ObjectType ot : objectTypes) {
            if (ot.getIri() != null) {
                classByIri.put(ot.getIri(), ot);
                String ns = extractNamespace(ot.getIri());
                if (ns != null && !ns.isEmpty()) {
                    classByNs.putIfAbsent(ns, ot);
                }
            }
        }

        for (LinkType lt : linkTypes) {
            Map<String, String> prop = new java.util.LinkedHashMap<>();
            prop.put("id", lt.getId());
            prop.put("iri", lt.getIri());
            prop.put("label", lt.getLabel());
            prop.put("shortName", swrlAtomName(lt.getIri(), lt.getLabel()));

            // domain 处理：优先使用 sourceType，为空时尝试 namespace 推断
            String domain = lt.getSourceType();
            if (domain == null || domain.isBlank()) {
                // 尝试通过属性 IRI 的命名空间匹配类
                if (lt.getIri() != null) {
                    String propNs = extractNamespace(lt.getIri());
                    if (propNs != null && !propNs.isEmpty()) {
                        ObjectType matched = classByNs.get(propNs);
                        if (matched != null) {
                            domain = matched.getIri();
                            log.debug("LinkType '{}' 通过命名空间推断 domain: {}", lt.getIri(), domain);
                        }
                    }
                }
                // namespace 匹配失败，尝试通过 range 在同一命名空间找类
                if ((domain == null || domain.isBlank()) && lt.getTargetType() != null) {
                    String rangeNs = extractNamespace(lt.getTargetType());
                    if (rangeNs != null && !rangeNs.isEmpty()) {
                        ObjectType matched = classByNs.get(rangeNs);
                        if (matched != null) {
                            domain = matched.getIri();
                            log.debug("LinkType '{}' 通过 range 命名空间推断 domain: {}", lt.getIri(), domain);
                        }
                    }
                }
            }
            prop.put("domain", domain);
            prop.put("range", lt.getTargetType());
            if (lt.getDescription() != null && !lt.getDescription().isBlank()) {
                prop.put("description", lt.getDescription());
            }

            // 根据 range 判断是 object property 还是 data property
            String range = lt.getTargetType();
            if (range != null && (range.startsWith("http://www.w3.org/2001/XMLSchema#")
                    || range.startsWith("xsd:"))) {
                prop.put("datatype", range);
                dataProperties.add(prop);
            } else {
                objectProperties.add(prop);
            }
        }

        // 5. 同时从 ObjectType.propertiesJson 中提取数据属性（补充）
        for (ObjectType ot : objectTypes) {
            if (ot.getPropertiesJson() != null && !ot.getPropertiesJson().isBlank()) {
                try {
                    @SuppressWarnings("unchecked")
                    java.util.List<Map<String, Object>> props =
                            objectMapper.readValue(ot.getPropertiesJson(), java.util.List.class);
                    if (props != null) {
                        for (Map<String, Object> p : props) {
                            String propIri = safeString(p.get("iri"));
                            // 避免重复：按 IRI + domain 组合去重（同一IRI可属于不同类）
                            boolean exists = dataProperties.stream()
                                    .anyMatch(dp -> propIri != null && propIri.equals(dp.get("iri"))
                                            && ot.getIri() != null && ot.getIri().equals(dp.get("domain")));
                            if (!exists && propIri != null) {
                                Map<String, String> dp = new java.util.LinkedHashMap<>();
                                dp.put("iri", propIri);
                                dp.put("label", safeString(p.getOrDefault("label", swrlAtomName(propIri, null))));
                                dp.put("shortName", swrlAtomName(propIri, safeString(p.get("label"))));
                                dp.put("domain", ot.getIri());
                                dp.put("datatype", safeString(p.getOrDefault("range",
                                        p.getOrDefault("dataType", "xsd:string"))));
                                if (p.containsKey("description") && p.get("description") != null
                                        && !p.get("description").toString().isBlank()) {
                                    dp.put("description", p.get("description").toString());
                                }
                                // 多值属性标记（isMultiValued=true）随词汇表下发，供 SWRL 生成感知多值
                                if ("true".equalsIgnoreCase(safeString(p.get("isMultiValued")))) {
                                    dp.put("isMultiValued", "true");
                                }
                                dataProperties.add(dp);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.debug("解析 ObjectType.propertiesJson 失败: {}", ot.getId(), e);
                }
            }
        }

        // 6. 构建响应
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("classes", classes);
        result.put("objectProperties", objectProperties);
        result.put("dataProperties", dataProperties);
        result.put("builtins", SwrlBuiltinCatalog.toCategoryList());

        log.info("SWRL 词汇表构建完成: ontologyId={}, classes={}, objProps={}, dataProps={}",
                ontologyId, classes.size(), objectProperties.size(), dataProperties.size());
        return Result.success(result);
    }

    /** 从 IRI 或名称中提取短名称 */
    private String getShortName(String iri, String fallback) {
        if (iri != null && iri.contains("#")) {
            return iri.substring(iri.lastIndexOf('#') + 1);
        }
        if (iri != null && iri.contains("/")) {
            return iri.substring(iri.lastIndexOf('/') + 1);
        }
        return fallback != null ? fallback : (iri != null ? iri : "");
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/import")
    @Operation(summary = "导入本体")
    public Result<Ontology> importOntology(@RequestBody Map<String, Object> importData) {
        Ontology imported = ontologyService.importOntology(importData);
        // 导入会直接写 TTL 文件，同步归档到 MinIO
        ttlArchiveService.archiveFromFile(imported);
        return Result.success(imported);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/import-ttl")
    @Operation(summary = "直接导入TTL本体模型文件")
    public Result<Ontology> importTtl(
            @RequestParam("fileId") String fileId,
            @RequestParam("name") String name,
            @RequestParam(value = "versionName", required = false) String versionName) throws Exception {
        if (name == null || name.isBlank()) {
            return Result.badRequest("本体模型名称不能为空");
        }

        // ★ 检查版本号是否重复：同一本体名称下，versionName 必须唯一
        if (versionName != null && !versionName.isBlank()) {
            boolean versionExists = ontologyService.findAll().stream()
                    .anyMatch(o -> name.equals(o.getName()) && versionName.equals(o.getVersionName()));
            if (versionExists) {
                return Result.error(409, "版本号 '" + versionName + "' 已存在，请修改版本号后重新导入");
            }
        }

        // 从存储中读取文件内容
        FileUpload fileUpload = fileUploadService.getFileUpload(fileId);
        StorageStrategy storageStrategy;
        if (fileUpload.getStorageType() != null) {
            storageStrategy = storageStrategyFactory.getStrategy(
                    StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        } else {
            storageStrategy = storageStrategyFactory.getDefaultStrategy();
        }
        String originalFilename = fileUpload.getOriginalFilename();
        if (originalFilename != null && !originalFilename.toLowerCase().endsWith(".ttl")) {
            return Result.badRequest("请上传 .ttl 格式的本体文件");
        }

        // 读取 TTL 内容
        String ttlContent;
        try (InputStream is = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
            ttlContent = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        log.info("导入 TTL 文件: {}, 原始内容长度: {} 字符", originalFilename, ttlContent.length());

        ttlContent = cleanTtlContent(ttlContent);
        log.info("cleanTtlContent 后长度: {} 字符", ttlContent.length());
        // 打印前 500 字符用于排查
        String preview = ttlContent.length() > 500 ? ttlContent.substring(0, 500) + "..." : ttlContent;
        log.info("cleanTtlContent 后内容预览:\n{}", preview);

        // ★ 补充 TTL 中缺失但实际使用的前缀声明（如 prop:），防止 Jena 解析报
        //   "Undefined prefix" 错误而整体失败回退到有 bug 的文本解析器
        ttlContent = ensurePrefixDeclared(ttlContent, "prop", ":");
        // ★ 修复 TTL 语法问题（必须在 Jena 解析之前执行）
        String fixedForParsing = TtlSyntaxFixer.fixAll(ttlContent);
        if (!fixedForParsing.equals(ttlContent)) {
            log.info("TTL内容在解析前已修复（缺失前缀、SWRL语法等）, 原始长度={}, 修复后长度={}",
                    ttlContent.length(), fixedForParsing.length());
            ttlContent = fixedForParsing;
        }

        // ===== 解析 TTL 提取类和属性 =====
        int classCount = 0;
        int propertyCount = 0;
        Model jenaModel = null;
        List<ObjectType> parsedObjectTypes = new ArrayList<>();
        List<LinkType> parsedLinkTypes = new ArrayList<>();
        Set<org.apache.jena.rdf.model.Resource> propResources = new LinkedHashSet<>();

        try {
            // 方式一：先用 Jena 解析
            jenaModel = ModelFactory.createDefaultModel();
            jenaModel.read(new java.io.ByteArrayInputStream(ttlContent.getBytes(StandardCharsets.UTF_8)), null, "TURTLE");
            log.info("Jena 解析成功，Model size: {}", jenaModel.size());

            // 提取前缀映射（用于 IRI 展开/缩写）
            java.util.Map<String, String> prefixMap = extractPrefixesFromModel(jenaModel);

            // 收集所有 OWL Class 和 rdfs:Class（显式声明）
            String owlClassUri = "http://www.w3.org/2002/07/owl#Class";
            String rdfsClassUri = "http://www.w3.org/2000/01/rdf-schema#Class";
            Set<org.apache.jena.rdf.model.Resource> classResources = new LinkedHashSet<>();
            jenaModel.listStatements(null, org.apache.jena.vocabulary.RDF.type, (org.apache.jena.rdf.model.RDFNode) null)
                    .filterKeep(s -> s.getObject().isURIResource()
                            && (s.getObject().asResource().getURI().equals(owlClassUri)
                                || s.getObject().asResource().getURI().equals(rdfsClassUri)))
                    .mapWith(org.apache.jena.rdf.model.Statement::getSubject)
                    .filterKeep(org.apache.jena.rdf.model.RDFNode::isURIResource)
                    .forEachRemaining(r -> classResources.add(r));

            // 也收集通过 rdfs:subClassOf 隐式声明的类（LLM 紧凑格式如 :X rdfs:subClassOf :Y .）
            jenaModel.listStatements(null,
                    jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#subClassOf"),
                    (org.apache.jena.rdf.model.RDFNode) null)
                    .mapWith(org.apache.jena.rdf.model.Statement::getSubject)
                    .filterKeep(org.apache.jena.rdf.model.RDFNode::isURIResource)
                    .forEachRemaining(r -> classResources.add(r));

            // 收集所有 ObjectProperty / DatatypeProperty / AnnotationProperty
            String objPropUri = "http://www.w3.org/2002/07/owl#ObjectProperty";
            String dtPropUri = "http://www.w3.org/2002/07/owl#DatatypeProperty";
            String annPropUri = "http://www.w3.org/2002/07/owl#AnnotationProperty";
            jenaModel.listStatements(null, org.apache.jena.vocabulary.RDF.type, (org.apache.jena.rdf.model.RDFNode) null)
                    .filterKeep(s -> s.getObject().isURIResource()
                            && (s.getObject().asResource().getURI().equals(objPropUri)
                                || s.getObject().asResource().getURI().equals(dtPropUri)
                                || s.getObject().asResource().getURI().equals(annPropUri)))
                    .mapWith(org.apache.jena.rdf.model.Statement::getSubject)
                    .filterKeep(org.apache.jena.rdf.model.RDFNode::isURIResource)
                    .forEachRemaining(r -> propResources.add(r));

            classCount = classResources.size();
            propertyCount = propResources.size();
            log.info("Jena 提取完成: {} 个类, {} 个属性", classCount, propertyCount);

            // 构建 ObjectType 列表
            for (org.apache.jena.rdf.model.Resource classRes : classResources) {
                String iri = classRes.getURI();
                String localName = extractLocalName(iri);
                String label = getStringValue(jenaModel, classRes,
                        "http://www.w3.org/2000/01/rdf-schema#label");
                if (label == null || label.isBlank()) label = localName;

                String description = getStringValue(jenaModel, classRes,
                        "http://www.w3.org/2000/01/rdf-schema#comment");

                // 收集所有 rdfs:subClassOf，DB模型仅支持单父类，保留第一个
                java.util.List<String> parentIris = new java.util.ArrayList<>();
                org.apache.jena.rdf.model.StmtIterator subIter = jenaModel.listStatements(
                        classRes, jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#subClassOf"),
                        (org.apache.jena.rdf.model.RDFNode) null);
                while (subIter.hasNext()) {
                    org.apache.jena.rdf.model.Statement subStmt = subIter.next();
                    if (subStmt.getObject().isURIResource()) {
                        parentIris.add(subStmt.getObject().asResource().getURI());
                    }
                }
                String parentIri = null;
                if (!parentIris.isEmpty()) {
                    parentIri = parentIris.get(0);
                    if (parentIris.size() > 1) {
                        log.warn("类 {} 有 {} 个父类 (rdfs:subClassOf)，DB模型仅支持单父类，保留第一个: {}，丢弃: {}",
                                iri, parentIris.size(), parentIri,
                                parentIris.subList(1, parentIris.size()));
                    }
                }

                parsedObjectTypes.add(ObjectType.builder()
                        .iri(iri)
                        .label(label)
                        .parentIri(parentIri)
                        .description(description)
                        .build());
                log.info("  类: IRI={}, label={}", iri, label);
            }

            // ★ 收集被 rdfs:subPropertyOf 指向的父属性 IRI（纯分组，不落库）
            java.util.Set<String> subPropParentIris = new java.util.HashSet<>();
            jenaModel.listStatements(null,
                    jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#subPropertyOf"),
                    (org.apache.jena.rdf.model.RDFNode) null)
                    .forEachRemaining(st -> {
                        if (st.getObject().isURIResource()) subPropParentIris.add(st.getObject().asResource().getURI());
                    });

            // 构建 LinkType 列表（仅 ObjectProperty/AnnotationProperty，DatatypeProperty 走 propertiesJson）
            for (org.apache.jena.rdf.model.Resource propRes : propResources) {
                // 跳过 DatatypeProperty，它们后续会写入 propertiesJson
                if (jenaModel.contains(propRes, org.apache.jena.vocabulary.RDF.type,
                        jenaModel.getResource(dtPropUri))) {
                    continue;
                }
                String iri = propRes.getURI();
                String localName = extractLocalName(iri);
                String label = getStringValue(jenaModel, propRes,
                        "http://www.w3.org/2000/01/rdf-schema#label");
                if (label == null || label.isBlank()) label = localName;

                String description = getStringValue(jenaModel, propRes,
                        "http://www.w3.org/2000/01/rdf-schema#comment");

                // 子属性（rdfs:subPropertyOf 父属性）：映射回父属性 IRI，保留配对
                String subPropertyOf = null;
                org.apache.jena.rdf.model.Statement subPropStmt = propRes.getProperty(
                        jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#subPropertyOf"));
                if (subPropStmt != null && subPropStmt.getObject().isURIResource()) {
                    subPropertyOf = subPropStmt.getObject().asResource().getURI();
                }

                // ★ 展开 owl:unionOf 匿名类表达式 domain/range，为每个 domain×range 组合各建一条 LinkType
                //（与 JSON 导入路径一致），避免 unionOf 对象属性丢失边。
                java.util.List<String> objDomains = new java.util.ArrayList<>();
                org.apache.jena.rdf.model.Statement domStmt = propRes.getProperty(
                        jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#domain"));
                if (domStmt != null) {
                    objDomains = extractJenaDomainIris(jenaModel, domStmt.getObject());
                }
                java.util.List<String> objRanges = new java.util.ArrayList<>();
                org.apache.jena.rdf.model.Statement rangeStmt = propRes.getProperty(
                        jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#range"));
                if (rangeStmt != null) {
                    objRanges = extractJenaDomainIris(jenaModel, rangeStmt.getObject());
                }

                // 纯分组父属性（无 domain/range 且被子属性引用）：跳过，不落库
                if (subPropertyOf == null && domStmt == null && rangeStmt == null
                        && subPropParentIris.contains(iri)) {
                    continue;
                }

                if (objDomains.isEmpty()) objDomains.add(null);
                if (objRanges.isEmpty()) objRanges.add(null);
                String targetIri = subPropertyOf != null ? subPropertyOf : iri;
                for (String d : objDomains) {
                    for (String r : objRanges) {
                        parsedLinkTypes.add(LinkType.builder()
                                .iri(targetIri)
                                .label(label)
                                .sourceType(d)
                                .targetType(r)
                                .description(description)
                                .build());
                    }
                }
                log.info("  属性: IRI={}, label={}", iri, label);
            }

            // 将 DatatypeProperty 按 domain 分组，写入对应 ObjectType 的 propertiesJson
            Map<String, java.util.List<Map<String, String>>> propsByDomain = new LinkedHashMap<>();
            String dtPropUriJena = "http://www.w3.org/2002/07/owl#DatatypeProperty";
            for (org.apache.jena.rdf.model.Resource propRes : propResources) {
                if (!jenaModel.contains(propRes, org.apache.jena.vocabulary.RDF.type,
                        jenaModel.getResource(dtPropUriJena))) {
                    continue;
                }
                String propIri = propRes.getURI();
                String propLabel = getStringValue(jenaModel, propRes,
                        "http://www.w3.org/2000/01/rdf-schema#label");
                if (propLabel == null || propLabel.isBlank()) propLabel = extractLocalName(propIri);

                // ★ 展开 owl:unionOf / owl:intersectionOf 匿名类表达式 domain（Jena 中为空白节点），
                //    避免 unionOf 多 domain 数据属性被分组到空键后整体丢失。
                java.util.List<String> propDomains = new java.util.ArrayList<>();
                org.apache.jena.rdf.model.Statement domStmt2 = propRes.getProperty(
                        jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#domain"));
                if (domStmt2 != null) {
                    propDomains = extractJenaDomainIris(jenaModel, domStmt2.getObject());
                }

                String propRange = null;
                org.apache.jena.rdf.model.Statement rangeStmt2 = propRes.getProperty(
                        jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#range"));
                if (rangeStmt2 != null) {
                    if (rangeStmt2.getObject().isURIResource()) {
                        propRange = rangeStmt2.getObject().asResource().getURI();
                    } else if (rangeStmt2.getObject().isLiteral()) {
                        propRange = rangeStmt2.getObject().asLiteral().getString();
                    }
                }
                if (propRange == null || propRange.isBlank()) propRange = "xsd:string";

                String propComment = getStringValue(jenaModel, propRes,
                        "http://www.w3.org/2000/01/rdf-schema#comment");

                if (propDomains.isEmpty()) {
                    propDomains.add("");
                }
                for (String dm : propDomains) {
                    Map<String, String> propEntry = new LinkedHashMap<>();
                    propEntry.put("iri", propIri);
                    propEntry.put("label", propLabel);
                    propEntry.put("range", propRange);
                    if (propComment != null && !propComment.isBlank()) {
                        propEntry.put("description", propComment);
                    }
                    if (dm != null && !dm.isBlank()) {
                        propEntry.put("domain", dm);
                    }
                    propsByDomain.computeIfAbsent(dm, k -> new java.util.ArrayList<>()).add(propEntry);
                }
            }

            if (!propsByDomain.isEmpty()) {
                // 精确匹配：domain 与 ObjectType.iri 一致
                java.util.Set<String> matchedKeys = new java.util.HashSet<>();
                for (ObjectType objType : parsedObjectTypes) {
                    java.util.List<Map<String, String>> attachedProps = propsByDomain.get(objType.getIri());
                    if (attachedProps != null && !attachedProps.isEmpty()) {
                        try {
                            objType.setPropertiesJson(objectMapper.writeValueAsString(attachedProps));
                            matchedKeys.add(objType.getIri());
                        } catch (Exception e) {
                            log.error("序列化 propertiesJson 失败: iri={}", objType.getIri(), e);
                        }
                    }
                }

                // 处理未匹配的属性（domain 为空或 domain 不匹配任何已知类）
                java.util.List<String> unmatchedKeys = new java.util.ArrayList<>();
                for (Map.Entry<String, java.util.List<Map<String, String>>> entry : propsByDomain.entrySet()) {
                    if (!matchedKeys.contains(entry.getKey()) && !entry.getValue().isEmpty()) {
                        unmatchedKeys.add(entry.getKey());
                    }
                }

                if (!unmatchedKeys.isEmpty() && !parsedObjectTypes.isEmpty()) {
                    // 构建 namespace → ObjectType 映射（提取 # 或最后一个 / 之前的 IRI 作为命名空间）
                    java.util.Map<String, ObjectType> nsToClass = new java.util.LinkedHashMap<>();
                    for (ObjectType objType : parsedObjectTypes) {
                        if (objType.getIri() != null) {
                            String ns = extractNamespace(objType.getIri());
                            if (ns != null && !ns.isEmpty()) {
                                nsToClass.putIfAbsent(ns, objType);
                            }
                        }
                    }

                    for (String unmatchedKey : unmatchedKeys) {
                        java.util.List<Map<String, String>> orphanProps = propsByDomain.get(unmatchedKey);
                        ObjectType targetClass = null;

                        // 策略1: 通过 namespace 匹配
                        if (unmatchedKey != null && !unmatchedKey.isEmpty()) {
                            String propNs = extractNamespace(unmatchedKey);
                            if (propNs != null) {
                                targetClass = nsToClass.get(propNs);
                                if (targetClass != null) {
                                    log.info("DatatypeProperty domain '{}' 通过命名空间匹配到类 '{}'",
                                            unmatchedKey, targetClass.getIri());
                                }
                            }
                        }

                        // 策略2: 如果 domain 为空或命名空间匹配失败，逐个比较属性 IRI 命名空间与类命名空间
                        if (targetClass == null && !orphanProps.isEmpty()) {
                            String propIri = orphanProps.get(0).get("iri");
                            if (propIri != null) {
                                String propNs = extractNamespace(propIri);
                                if (propNs != null) {
                                    targetClass = nsToClass.get(propNs);
                                    if (targetClass != null) {
                                        log.info("DatatypeProperty '{}' 通过属性IRI命名空间匹配到类 '{}'",
                                                propIri, targetClass.getIri());
                                    }
                                }
                            }
                        }

                        // 策略3: fallback — 附加到第一个类
                        if (targetClass == null) {
                            targetClass = parsedObjectTypes.get(0);
                            log.warn("DatatypeProperty domain '{}' 无法匹配任何已知类，回退到第一个类 '{}'，共 {} 条属性",
                                    unmatchedKey, targetClass.getIri(), orphanProps.size());
                        }

                        // 合并到目标类的 propertiesJson
                        try {
                            java.util.List<Map<String, String>> existingProps = null;
                            String existingJson = targetClass.getPropertiesJson();
                            if (existingJson != null && !existingJson.isBlank()) {
                                existingProps = objectMapper.readValue(existingJson, java.util.List.class);
                            }
                            java.util.List<Map<String, String>> merged = new java.util.ArrayList<>();
                            if (existingProps != null) {
                                merged.addAll(existingProps);
                            }
                            merged.addAll(orphanProps);
                            targetClass.setPropertiesJson(objectMapper.writeValueAsString(merged));
                            matchedKeys.add(unmatchedKey);
                        } catch (Exception e) {
                            log.error("合并未匹配的 DatatypeProperty 失败: domain={}", unmatchedKey, e);
                        }
                    }
                }
                log.info("已将 DatatypeProperty 关联到对应类: {} 个domain分组, {} 个已匹配",
                        propsByDomain.size(), matchedKeys.size());
            }

        } catch (Exception e) {
            log.error("Jena 解析 TTL 失败: {}", e.getMessage(), e);
            // Jena 解析失败，尝试用文本方式解析
            log.info("尝试文本方式解析 TTL...");
            try {
                String[] lines = ttlContent.split("\n");
                java.util.Map<String, String> textPrefixMap = extractPrefixesManually(Arrays.asList(lines));
                // 已知的 well-known 命名空间 IRI 前缀（用于过滤被误识别为类/属性的谓词行）
                java.util.Set<String> knownNsIris = new java.util.HashSet<>(java.util.Arrays.asList(
                    "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
                    "http://www.w3.org/2000/01/rdf-schema#",
                    "http://www.w3.org/2002/07/owl#",
                    "http://www.w3.org/2001/XMLSchema#",
                    "http://www.w3.org/2003/11/swrl#",
                    "http://www.w3.org/2003/11/swrlb#"
                ));

                for (int i = 0; i < lines.length; i++) {
                    String trimmed = lines[i].trim();
                    // 跳过空行和注释行
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;

                    // 检测是否为类声明行：
                    // 1) 显式 owl:Class/rdfs:Class 声明
                    // 2) LLM 紧凑格式：:X rdfs:subClassOf :Y . （第一个 token 是主语，不可是已知命名空间中的谓词）
                    boolean isExplicitClass = trimmed.contains("a owl:Class") || trimmed.contains("a rdfs:Class");
                    boolean isCompactClass = !isExplicitClass
                            && (trimmed.contains("rdfs:subClassOf") || trimmed.contains("rdf:subClassOf"))
                            && !isStartsWithKnownPredicate(trimmed, textPrefixMap, knownNsIris);

                    if (isExplicitClass || isCompactClass) {
                        String subject = extractSubject(trimmed);
                        if (subject == null || subject.isBlank()) continue;
                        // 跳过 Ontology 本身
                        String fullIri = expandPrefix(subject, textPrefixMap);
                        if (fullIri == null) fullIri = subject;
                        if (fullIri.contains("Ontology") && !fullIri.endsWith("#Ontology") && !fullIri.endsWith("/Ontology")) continue;

                        // 跳过已知命名空间中定义的术语（如 rdfs:subClassOf 被误当作主语的情况）
                        if (isKnownNsTerm(fullIri, knownNsIris)) continue;

                        String label = extractTextProperty(lines, i, "rdfs:label", textPrefixMap);
                        if (label == null || label.isBlank()) label = extractLocalName(fullIri);
                        String description = extractTextProperty(lines, i, "rdfs:comment", textPrefixMap);
                        String parentIri = extractTextProperty(lines, i, "rdfs:subClassOf", textPrefixMap);
                        parsedObjectTypes.add(ObjectType.builder()
                                .iri(fullIri)
                                .label(label)
                                .parentIri(parentIri)
                                .description(description)
                                .build());
                        classCount++;
                        log.info("  [文本解析] 类: IRI={}", fullIri);
                    } else if (trimmed.contains("a owl:ObjectProperty") || trimmed.contains("a owl:DatatypeProperty")
                            || trimmed.contains("a owl:AnnotationProperty")) {
                        String subject = extractSubject(trimmed);
                        if (subject == null || subject.isBlank()) continue;

                        String fullIri = expandPrefix(subject, textPrefixMap);
                        if (fullIri == null) fullIri = subject;

                        // 跳过已知命名空间的术语
                        if (isKnownNsTerm(fullIri, knownNsIris)) continue;

                        String label = extractTextProperty(lines, i, "rdfs:label", textPrefixMap);
                        if (label == null || label.isBlank()) label = extractLocalName(fullIri);
                        String propComment = extractTextProperty(lines, i, "rdfs:comment", textPrefixMap);
                        String sourceType = extractTextProperty(lines, i, "rdfs:domain", textPrefixMap);
                        String targetType = extractTextProperty(lines, i, "rdfs:range", textPrefixMap);
                        parsedLinkTypes.add(LinkType.builder()
                                .iri(fullIri)
                                .label(label)
                                .sourceType(sourceType)
                                .targetType(targetType)
                                .description(propComment)
                                .build());
                        propertyCount++;
                        log.info("  [文本解析] 属性: IRI={}", fullIri);
                    }
                }
            } catch (Exception e2) {
                log.error("文本方式解析也失败: {}", e2.getMessage(), e2);
            }
        }

        log.info("最终解析结果: {} 个类, {} 个属性", classCount, propertyCount);

        // ---- 查找同名本体的最新版本号 ----
        String nextVersion = "1.0.0";
        List<Ontology> existing = ontologyService.findAll().stream()
                .filter(o -> name.equals(o.getName()))
                .sorted((a, b) -> compareVersions(b.getVersion(), a.getVersion()))
                .toList();
        if (!existing.isEmpty()) {
            nextVersion = incrementVersion(existing.get(0).getVersion());
        }

        // ---- 修复TTL语法（中文IRI、SWRL语法等），确保Protégé/OWL API可正确识别 ----
        String fixedTtlContent = TtlSyntaxFixer.fixAll(ttlContent);
        if (!fixedTtlContent.equals(ttlContent)) {
            log.info("TTL内容已修复（中文IRI、SWRL语法等）, 原始长度={}, 修复后长度={}", ttlContent.length(), fixedTtlContent.length());
            ttlContent = fixedTtlContent;
        }

        // ---- 保存 TTL 文件 ----
        String ttlDir = storageBaseDir + "/ttl";
        Files.createDirectories(Paths.get(ttlDir));
        String ontologyId = java.util.UUID.randomUUID().toString();

        // 保留原始 TTL 命名空间，不做替换

        String ttlPath = ttlDir + "/" + ontologyId + ".ttl";
        Files.writeString(Paths.get(ttlPath), ttlContent, StandardCharsets.UTF_8);

        // ---- 创建本体记录 ----
        Ontology ontology = Ontology.builder()
                .name(name)
                .versionName(versionName)
                .version(nextVersion)
                .classCount(classCount)
                .propertyCount(propertyCount)
                .ttlPath(ttlPath)
                .sourceMdFileName(originalFilename)
                .sourceMdFileId(fileId)
                .status(Ontology.Status.draft)
                .ttlGeneratedAt(LocalDateTime.now())
                .build();
        Ontology saved = ontologyService.create(ontology);
        // ★ 归档到 MinIO：本体模型/<模型名>/<版本>.ttl
        ttlArchiveService.archive(saved, ttlContent);
        // ★ 导入的源 TTL 也归入模型目录：本体模型/<模型名>/source/<版本>-<原文件名>；
        //   成功后把租户目录下的临时上传对象「搬」过去（文件记录同步改指，避免根目录残留）
        try {
            // 归档源 TTL 并把文件记录从租户目录迁移到 本体模型/<模型名>/source/
            ttlArchiveService.relocateSourceUpload(saved, fileUpload);
        } catch (Exception e) {
            log.warn("[TTL归档] 归档导入源 TTL 失败（不影响导入）: error={}", e.getMessage());
        }

        // 自动加载 TTL 到 TDB2 三元组存储，使其立即可查询
        try {
            reasoningService.loadTtlContent(resolveTenantId(saved.getId()), ttlContent, saved.getId());
            saved.setInstantiated(true);
            ontologyService.update(saved.getId(), saved);
            log.info("本体保存并自动加载到TDB2: id={}, name={}", saved.getId(), name);
        } catch (Exception e) {
            log.warn("本体已保存但自动加载TDB2失败（不影响本体保存）: id={}, error={}", saved.getId(), e.getMessage());
        }

        // ---- 将解析出的类和属性写入数据库 ----
        for (ObjectType objectType : parsedObjectTypes) {
            objectType.setOntologyId(saved.getId());
            ontologyService.createObjectType(saved.getId(), objectType);
        }
        for (LinkType linkType : parsedLinkTypes) {
            linkType.setOntologyId(saved.getId());
            ontologyService.createLinkType(saved.getId(), linkType);
        }

        // 提取并持久化 SWRL 规则为 BusinessRule 实体
        int swrlRuleCount = 0;
        if (jenaModel != null && !jenaModel.isEmpty()) {
            try {
                swrlRuleCount = extractAndPersistSwrlRules(jenaModel, saved.getId());
            } catch (Exception e) {
                log.warn("从TTL提取SWRL规则失败（不影响本体导入）: ontologyId={}, error={}",
                        saved.getId(), e.getMessage(), e);
            }
        }

        // ★ 派生 SHACL 形状（TTL 导入同样闭合「本体→实例化→校验」链路，与 Markdown 提取路径一致）
        try {
            Map<String, Object> extractionData = new LinkedHashMap<>();
            List<Map<String, Object>> classes = new ArrayList<>();
            for (ObjectType ot : parsedObjectTypes) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("iri", ot.getIri());
                classes.add(c);
            }
            extractionData.put("classes", classes);

            List<Map<String, Object>> objectProps = new ArrayList<>();
            for (LinkType lt : parsedLinkTypes) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("iri", lt.getIri());
                p.put("domain", lt.getSourceType());
                p.put("range", lt.getTargetType());
                objectProps.add(p);
            }
            extractionData.put("objectProperties", objectProps);

            List<Map<String, Object>> dataProps = new ArrayList<>();
            if (jenaModel != null) {
                String dtPropUriJena2 = "http://www.w3.org/2002/07/owl#DatatypeProperty";
                for (org.apache.jena.rdf.model.Resource propRes : propResources) {
                    if (!jenaModel.contains(propRes, org.apache.jena.vocabulary.RDF.type,
                            jenaModel.getResource(dtPropUriJena2))) {
                        continue;
                    }
                    String propRange3 = null;
                    org.apache.jena.rdf.model.Statement rangeStmt3 = propRes.getProperty(
                            jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#range"));
                    if (rangeStmt3 != null) {
                        if (rangeStmt3.getObject().isURIResource()) {
                            propRange3 = rangeStmt3.getObject().asResource().getURI();
                        } else if (rangeStmt3.getObject().isLiteral()) {
                            propRange3 = rangeStmt3.getObject().asLiteral().getString();
                        }
                    }
                    // ★ 展开 owl:unionOf domain，为每个 domain 各生成一条（避免 unionOf 数据属性丢失 domain）
                    java.util.List<String> doms3 = new java.util.ArrayList<>();
                    org.apache.jena.rdf.model.Statement domStmt3 = propRes.getProperty(
                            jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#domain"));
                    if (domStmt3 != null) {
                        doms3 = extractJenaDomainIris(jenaModel, domStmt3.getObject());
                    }
                    if (doms3.isEmpty()) doms3.add(null);
                    for (String dm : doms3) {
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("iri", propRes.getURI());
                        if (dm != null) {
                            p.put("domain", dm);
                        }
                        if (propRange3 != null) {
                            p.put("range", propRange3);
                        }
                        dataProps.add(p);
                    }
                }
            }
            extractionData.put("dataProperties", dataProps);

            persistDerivedShaclShape(saved.getId(), saved.getName(), extractionData);
        } catch (Exception e) {
            log.warn("TTL 导入派生 SHACL 形状失败（不影响导入）: ontologyId={}, error={}", saved.getId(), e.getMessage());
        }

        log.info("TTL 导入完成: 本体={}, 类={}, 属性={}, SWRL规则={}",
                saved.getId(), classCount, propertyCount, swrlRuleCount);
        return Result.success(saved);
    }

    @PostMapping("/{id}/validate")
    @Operation(summary = "验证本体")
    public Result<Map<String, Object>> validate(@PathVariable String id) {
        return Result.success(ontologyService.validate(id));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/auto-fix")
    @Operation(summary = "自动修复本体错误和警告", description = "根据校验结果中用户选择的错误项和警告项自动修复数据库记录和TTL文件")
    public Result<Map<String, Object>> autoFix(@PathVariable String id, @RequestBody Map<String, Object> body) {
        try {
            // 解析错误索引
            @SuppressWarnings("unchecked")
            List<Number> selectedErrorIndices = (List<Number>) body.get("selectedErrorIndices");
            List<Integer> errorIndices = new ArrayList<>();
            if (selectedErrorIndices != null) {
                for (Number n : selectedErrorIndices) {
                    errorIndices.add(n.intValue());
                }
            }

            // 解析警告索引（可选）
            @SuppressWarnings("unchecked")
            List<Number> selectedWarningIndices = (List<Number>) body.get("selectedWarningIndices");
            List<Integer> warningIndices = new ArrayList<>();
            if (selectedWarningIndices != null) {
                for (Number n : selectedWarningIndices) {
                    warningIndices.add(n.intValue());
                }
            }

            // 如果提供了警告索引，使用新的重载方法
            Map<String, Object> result;
            if (!warningIndices.isEmpty()) {
                result = ontologyService.autoFix(id, errorIndices, warningIndices);
            } else {
                result = ontologyService.autoFix(id, errorIndices);
            }
            // 自动修复会重写 TTL，同步更新 MinIO 归档
            ttlArchiveService.archiveFromFile(ontologyService.findById(id));
            return Result.success(result);
        } catch (Exception e) {
            log.error("自动修复失败: id={}", id, e);
            return Result.error("自动修复失败: " + e.getMessage());
        }
    }

    @GetMapping("/{id}/export")
    @Operation(summary = "导出本体(TTL)")
    public void exportTtl(@PathVariable String id, HttpServletResponse response) throws IOException {
        Ontology ontology = ontologyService.findById(id);
        if (ontology.getTtlPath() == null) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":404,\"message\":\"TTL 文件不存在，请先完成本体提取\"}");
            return;
        }
        Path filePath = Paths.get(ontology.getTtlPath());
        if (!Files.exists(filePath)) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":404,\"message\":\"TTL 文件不存在，请先完成本体提取\"}");
            return;
        }
        // ★ 导出时以 DB 为权威来源重建 SWRL 段（仅内存，不落盘），避免实例化拿到磁盘上
        //    残留的「截断 SWRL」导致推理判为 BC、实例化命中显示 "-"。
        String ttlContent = new String(Files.readAllBytes(filePath), StandardCharsets.UTF_8);
        // ★ axioms 段不存 DB，导出前先留存，重建类/属性段后补回
        String originalAxiomsSection = extractAxiomsSection(ttlContent);
        // ★ Protege 精修只写 DB（tm_object_type / tm_link_type），不会实时落盘 TTL 文件；
        //    因此导出前先以 DB 精修数据在内存中增量合并类/属性/数据属性的修改，否则下载的
        //    TTL 仍是精修前的旧内容。合并逻辑与 regenerate-ttl 保持一致（丢失声明时回退全量重建）。
        try {
            List<ObjectType> objectTypes = ontologyService.findObjectTypes(id);
            List<LinkType> linkTypes = ontologyService.findLinkTypes(id);
            String originalTtlForFallback = ttlContent;
            ttlContent = mergeTtlIncremental(ttlContent, ontology, objectTypes, linkTypes);

            int ttlObjPropCount = countPatternInTtl(ttlContent, "owl:ObjectProperty")
                    + countPatternInTtl(ttlContent, "owl#ObjectProperty");
            long dbObjPropCount = linkTypes.stream()
                    .filter(lt -> lt.getIri() != null && !lt.getIri().isBlank()
                            && !isXsdDatatypeRange(lt.getTargetType()))
                    .count();
            int ttlClassCount = countPatternInTtl(ttlContent, "owl:Class")
                    + countPatternInTtl(ttlContent, "owl#Class");
            long dbClassCount = objectTypes.stream()
                    .filter(ot -> ot.getIri() != null && !ot.getIri().isBlank())
                    .count();
            if ((dbObjPropCount > 0 && ttlObjPropCount == 0) || (dbClassCount > 0 && ttlClassCount == 0)) {
                log.warn("exportTtl: mergeTtlIncremental 合并后 TTL 丢失声明，保留原始 TTL 无损回退（不再全量重建）");
                ttlContent = originalTtlForFallback;
            }
            // ★ 属性链回填：从 DB LinkType.propertyChain 重建 owl:propertyChainAxiom，避免 merge/重建丢失
            ttlContent = ensurePropertyChainsFromDb(ttlContent, linkTypes);
        } catch (Exception e) {
            // 合并失败时回退到磁盘原始内容，保证导出不因精修数据解析异常而中断
            log.warn("exportTtl: 合并 DB 精修数据失败，回退到磁盘原始内容: id={}, error={}", id, e.getMessage());
        }
        try {
            ttlContent = regenerateSwrlSection(ttlContent, id);
        } catch (Exception e) {
            // 重建失败时回退到磁盘原始内容，保证导出不因 SWRL 解析异常而中断
            log.warn("exportTtl: 重建 SWRL 段失败，回退到磁盘原始内容: id={}, error={}", id, e.getMessage());
        }
        // ★ axioms 段补回（merge/重建可能已丢失）
        ttlContent = restoreAxiomsSection(ttlContent, originalAxiomsSection);
        // ★ 导出时同步 TTL 头部的 owl:versionInfo 为用户配置的版本号名称（versionName），
        //   避免下载文件名为 v17 而内容仍写 v16。versionName 为空时不覆盖原值。
        if (ontology.getVersionName() != null && !ontology.getVersionName().isBlank()) {
            ttlContent = updateTtlLabelAndVersion(ttlContent, null, ontology.getVersionName());
        }
        byte[] ttlBytes = ttlContent.getBytes(StandardCharsets.UTF_8);
        // ★ 导出文件名使用用户配置的 versionName（如 v1/test），回退到自动生成的 version（如 1.0.0）
        String fileVersion = (ontology.getVersionName() != null && !ontology.getVersionName().isBlank())
                ? ontology.getVersionName()
                : ontology.getVersion();
        String encodedName = URLEncoder.encode(ontology.getName() + "_" + fileVersion + ".ttl", StandardCharsets.UTF_8);
        response.setContentType("text/turtle");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encodedName);
        response.setContentLengthLong(ttlBytes.length);

        try (OutputStream out = response.getOutputStream()) {
            out.write(ttlBytes);
            out.flush();
        } catch (IOException e) {
            if (!response.isCommitted()) {
                response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"code\":500,\"message\":\"文件导出失败: " + e.getMessage() + "\"}");
            }
        }
    }

    @GetMapping("/{id}/export-markdown")
    @Operation(summary = "导出本体 Markdown 文档")
    public void exportMarkdown(@PathVariable String id, HttpServletResponse response) throws IOException {
        Ontology ontology = ontologyService.findById(id);
        List<ObjectType> objectTypes = ontologyService.findObjectTypes(id);
        List<LinkType> linkTypes = ontologyService.findLinkTypes(id);
        List<BusinessRule> rules = ruleService.findByOntologyId(id);

        StringBuilder md = new StringBuilder();
        md.append("# ").append(ontology.getName() != null ? ontology.getName() : "未命名本体").append("\n\n");

        // 版本信息
        md.append("- **版本号**: v").append(ontology.getVersion() != null ? ontology.getVersion() : "1.0.0").append("\n");
        if (ontology.getVersionName() != null && !ontology.getVersionName().isBlank()) {
            md.append("- **版本名称**: ").append(ontology.getVersionName()).append("\n");
        }
        md.append("- **创建时间**: ").append(ontology.getCreatedAt() != null ? ontology.getCreatedAt().toString() : "").append("\n");
        md.append("- **更新时间**: ").append(ontology.getUpdatedAt() != null ? ontology.getUpdatedAt().toString() : "").append("\n\n");

        // 本体描述
        md.append("## 本体描述\n\n");
        if (ontology.getDescription() != null && !ontology.getDescription().isBlank()) {
            md.append(ontology.getDescription()).append("\n\n");
        } else {
            md.append("暂无描述\n\n");
        }

        // 类层次
        md.append("## 类层次\n\n");
        if (objectTypes != null && !objectTypes.isEmpty()) {
            md.append("| IRI | 标签 | 父类 | 描述 |\n");
            md.append("|-----|------|------|------|\n");
            for (ObjectType cls : objectTypes) {
                String iri = cls.getIri() != null ? cls.getIri() : "";
                String label = cls.getLabel() != null ? cls.getLabel() : "";
                String parent = cls.getParentIri() != null ? cls.getParentIri() : "-";
                String desc = cls.getDescription() != null ? cls.getDescription() : "";
                md.append("| `").append(iri).append("` | ").append(label)
                  .append(" | ").append(parent).append(" | ").append(desc).append(" |\n");
            }
        } else {
            md.append("暂无类定义\n");
        }
        md.append("\n");

        // 对象属性
        md.append("## 对象属性\n\n");
        if (linkTypes != null && !linkTypes.isEmpty()) {
            md.append("| IRI | 标签 | Domain | Range | 描述 |\n");
            md.append("|-----|------|--------|-------|------|\n");
            for (LinkType lt : linkTypes) {
                String iri = lt.getIri() != null ? lt.getIri() : "";
                String label = lt.getLabel() != null ? lt.getLabel() : "";
                String domain = lt.getSourceType() != null ? lt.getSourceType() : "";
                String range = lt.getTargetType() != null ? lt.getTargetType() : "";
                String desc = lt.getDescription() != null ? lt.getDescription() : "";
                md.append("| `").append(iri).append("` | ").append(label)
                  .append(" | ").append(domain).append(" | ").append(range)
                  .append(" | ").append(desc).append(" |\n");
            }
        } else {
            md.append("暂无对象属性\n");
        }
        md.append("\n");

        // SWRL 规则
        md.append("## SWRL 规则\n\n");
        if (rules != null && !rules.isEmpty()) {
            for (BusinessRule rule : rules) {
                md.append("### ").append(rule.getName() != null ? rule.getName() : "未命名规则").append("\n\n");
                if (rule.getDescription() != null && !rule.getDescription().isBlank()) {
                    md.append("- **描述**: ").append(rule.getDescription()).append("\n");
                }
                if (rule.getType() != null) {
                    md.append("- **类型**: ").append(rule.getType().name()).append("\n");
                }
                if (rule.getPriority() != null) {
                    md.append("- **优先级**: ").append(rule.getPriority().name()).append("\n");
                }
                if (rule.getConditionJson() != null && !rule.getConditionJson().isBlank()) {
                    md.append("- **条件**: ").append(rule.getConditionJson()).append("\n");
                }
                if (rule.getActionJson() != null && !rule.getActionJson().isBlank()) {
                    md.append("- **动作**: ").append(rule.getActionJson()).append("\n");
                }
                if (rule.getSwrlRule() != null && !rule.getSwrlRule().isBlank()) {
                    md.append("- **SWRL**: `").append(rule.getSwrlRule()).append("`\n");
                }
                md.append("\n");
            }
        } else {
            md.append("暂无业务规则\n\n");
        }

        byte[] bytes = md.toString().getBytes(StandardCharsets.UTF_8);
        String encodedName = URLEncoder.encode(ontology.getName() + "_v" + ontology.getVersion() + ".md", StandardCharsets.UTF_8);
        response.setContentType("text/markdown; charset=UTF-8");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encodedName);
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
        response.getOutputStream().flush();
    }

    @GetMapping("/{id}/individuals")
    @Operation(summary = "获取本体个体列表")
    public Result<List<Map<String, Object>>> getIndividuals(@PathVariable String id) {
        String ontologyId = resolveOntologyId(id);
        // IAM 租户级读授权：该端点直接读本体 TTL 文件（含 owl:NamedIndividual 个体声明），
        // 与 /sparql、/overview-stats 同口径鉴权，堵住未授权主体绕过数据浏览直接读个体。
        sparqlGuard.checkRead(resolveTenantId(ontologyId));
        Ontology ontology = ontologyService.findById(ontologyId);
        List<Map<String, Object>> individuals = new ArrayList<>();
        if (ontology == null || ontology.getTtlPath() == null) {
            return Result.success(individuals);
        }
        try {
            Path ttlPath = Paths.get(ontology.getTtlPath());
            if (!Files.exists(ttlPath)) {
                return Result.success(individuals);
            }
            String content = Files.readString(ttlPath, StandardCharsets.UTF_8);

            // 解析个体：匹配 IRI a owl:NamedIndividual 的模式
            // 格式如: :IndividualName a owl:NamedIndividual , :ClassName ;
            java.util.regex.Pattern indivPattern = java.util.regex.Pattern.compile(
                "(\\S+)\\s+a\\s+owl:NamedIndividual\\s*,\\s*(\\S+)\\s*;");
            java.util.regex.Matcher m = indivPattern.matcher(content);

            while (m.find()) {
                String iri = m.group(1);
                String classIri = m.group(2).replaceAll("[,;]\\s*$", "");
                Map<String, Object> indiv = new HashMap<>();
                indiv.put("iri", iri);
                indiv.put("classIri", classIri);

                // 提取 rdfs:label
                java.util.regex.Pattern labelPattern = java.util.regex.Pattern.compile(
                    java.util.regex.Pattern.quote(iri) + "\\s+[^.]*?rdfs:label\\s+\"([^\"]*)\"");
                java.util.regex.Matcher labelMatcher = labelPattern.matcher(content);
                if (labelMatcher.find()) {
                    indiv.put("label", labelMatcher.group(1));
                } else {
                    indiv.put("label", iri);
                }

                // 提取数据属性值 (在同一个个体声明块内)
                List<Map<String, String>> dataProps = new ArrayList<>();
                int startPos = m.start();
                int endPos = content.indexOf(".", m.end());
                if (endPos < 0) endPos = content.length();
                String indivBlock = content.substring(startPos, endPos);

                java.util.regex.Pattern dpPattern = java.util.regex.Pattern.compile(
                    ":(\\w+)\\s+\"([^\"]*)\"");
                java.util.regex.Matcher dpMatcher = dpPattern.matcher(indivBlock);
                while (dpMatcher.find()) {
                    String propName = dpMatcher.group(1);
                    String value = dpMatcher.group(2);
                    if (!"rdfs:label".contains(propName) && !propName.equals("type")) {
                        Map<String, String> dp = new HashMap<>();
                        dp.put("property", ":" + propName);
                        dp.put("value", value);
                        dataProps.add(dp);
                    }
                }

                indiv.put("dataPropertyValues", dataProps);
                individuals.add(indiv);
            }

            // 如果没有通过 NamedIndividual 格式找到个体，尝试匹配 rdf:type 格式
            if (individuals.isEmpty()) {
                java.util.regex.Pattern fallbackPattern = java.util.regex.Pattern.compile(
                    "(\\S+)\\s+rdf:type\\s+owl:NamedIndividual\\s*,\\s*(\\S+)\\s*;");
                java.util.regex.Matcher fm = fallbackPattern.matcher(content);
                while (fm.find()) {
                    Map<String, Object> indiv = new HashMap<>();
                    indiv.put("iri", fm.group(1));
                    indiv.put("classIri", fm.group(2));
                    indiv.put("label", fm.group(1));
                    indiv.put("dataPropertyValues", new ArrayList<>());
                    individuals.add(indiv);
                }
            }
        } catch (Exception e) {
            log.warn("解析个体失败: id={}, error={}", id, e.getMessage());
        }
        return Result.success(individuals);
    }

    /**
     * 直接调用 LLM API 的流式 chat/completions 接口（去 Agent 服务化）。
     * 从 DB 读取 ModelProvider 的 apiUrl/apiKey 和 ModelConfig 的 maxTokens，
     * 构建 messages 直接发送到 LLM 的 OpenAI 兼容 API。
     *
     * @return 累积的完整响应文本
     */
    private String callLlmDirectStream(String providerId, String modelId, String systemPrompt,
                                        String markdownContent, String domainId, SseEmitter emitter) throws Exception {
        // 1. 查找模型配置
        com.ontomind.modelconfig.model.ModelProvider provider = modelProviderRepository.findById(providerId)
                .orElseThrow(() -> new RuntimeException("模型提供商不存在: " + providerId));
        com.ontomind.modelconfig.model.ModelConfig config = modelConfigRepository
                .findByProviderIdAndModelId(providerId, modelId)
                .orElse(null);
        int maxTokens = (config != null && config.getMaxTokens() != null) ? config.getMaxTokens() : 65536;

        String apiUrl = provider.getApiUrl().trim().replaceAll("^(https?://)+", "$1").replaceAll("/$", "").replaceAll("/responses$", "");
        if (!apiUrl.endsWith("/chat/completions")) {
            apiUrl = apiUrl + "/chat/completions";
        }
        String apiKey = provider.getApiKey() != null ? provider.getApiKey() : "";

        log.info("直接调用LLM: url={}, model={}, maxTokens={}", apiUrl, modelId, maxTokens);

        // 2. 构建 messages
        String effectiveSystemPrompt = (systemPrompt != null && !systemPrompt.isBlank())
                ? systemPrompt
                : DEFAULT_EXTRACTION_SYSTEM_PROMPT;

        java.util.List<java.util.Map<String, String>> messages = new java.util.ArrayList<>();
        messages.add(java.util.Map.of("role", "system", "content", effectiveSystemPrompt));
        // ★ 允许 MD 为空：无 Markdown 时按系统提示词注入的「表结构定义 + 表关系规范」构建
        String userPrompt;
        if (markdownContent == null || markdownContent.isBlank()) {
            userPrompt = "请根据系统提示词中注入的「表结构定义」与「表关系规范」（多表语义关系），构建 OWL2 本体模型。"
                    + "本次无 Markdown 文档输入，请严格依据表结构生成类与数据属性、依据表关系生成对象属性，不编造表结构之外的概念。";
        } else {
            userPrompt = "请从以下Markdown文档中提取OWL2本体模型：\n\n```markdown\n" + markdownContent + "\n```";
        }
        messages.add(java.util.Map.of("role", "user", "content", userPrompt));

        // 3. 构建请求体
        java.util.Map<String, Object> reqBody = new java.util.LinkedHashMap<>();
        reqBody.put("model", modelId);
        reqBody.put("messages", messages);
        reqBody.put("max_tokens", maxTokens);
        // ★ 本体提取要求结果可复现：数据属性/对象属性的 IRI 必须逐字复用 MD/表结构/表关系里的权威来源，
        //   温度必须为 0 关闭采样（推理类模型内部会忽略，非推理类模型据此退化为贪心解码，消除每次翻译/命名漂移）。
        reqBody.put("temperature", 0.0);
        reqBody.put("stream", true);
        // ★ 思考开关 + 强度：按供应商最新能力分流（DeepSeek/Qwen 可关，GLM/Kimi 常开）
        ReasoningConfigUtil.apply(reqBody, provider.getType(),
                config == null ? null : config.getThinkingEnabled(),
                config == null ? null : config.getReasoningEffort());
        if (config != null && config.getReasoningEffort() != null && !config.getReasoningEffort().isBlank()) {
            log.info("LLM思考强度: model={}, type={}, reasoning_effort={}", modelId, provider.getType(), config.getReasoningEffort());
        }

        String jsonBody = objectMapper.writeValueAsString(reqBody);
        log.info("LLM直接请求: model={}, maxTokens={}, messagesCount={}, bodyLen={}",
                modelId, maxTokens, messages.size(), jsonBody.length());

        // 4. 发送流式请求
        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(apiUrl))
                .header("Content-Type", "application/json")
                .header("Authorization", ModelProvider.authHeaderValue(apiKey, provider.getAuthScheme()))
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(jsonBody))
                .timeout(java.time.Duration.ofSeconds(21600))
                .build();

        java.net.http.HttpResponse<java.io.InputStream> response = LlmHttpClientFactory.clientFor(provider.getIgnoreSslErrors())
                .send(request, java.net.http.HttpResponse.BodyHandlers.ofInputStream());

        int statusCode = response.statusCode();
        if (statusCode != 200) {
            String errorBody = new String(response.body().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            log.error("LLM API返回错误: status={}, body={}", statusCode,
                    errorBody.length() > 500 ? errorBody.substring(0, 500) : errorBody);
            throw new RuntimeException("LLM API错误(" + statusCode + "): " +
                    (errorBody.length() > 200 ? errorBody.substring(0, 200) + "..." : errorBody));
        }

        // 5. 解析 SSE 流（兼容多种格式：data: / data: / [DONE]）
        // ★ 启动进度定时器：在正文 content 开始输出前，持续向前端发送阶段化进度（含思考进度），
        //   避免推理模型长思考阶段前端无任何反馈（像卡死）。
        java.util.concurrent.atomic.AtomicBoolean contentStarted = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicLong startNanos = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());

        StringBuilder fullText = new StringBuilder();
        // ★ 推理模型（deepseek 思考模式等）正文可能全在 reasoning_content 字段中，单独累积用于 content 解析不到时的回退
        StringBuilder reasoningContent = new StringBuilder();
        // ★ 思维链字符数用 AtomicInteger 承载，供进度定时器线程安全读取
        java.util.concurrent.atomic.AtomicInteger reasoningChars = new java.util.concurrent.atomic.AtomicInteger(0);

        java.util.concurrent.ScheduledExecutorService waitScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        java.util.concurrent.ScheduledFuture<?> waitFuture = waitScheduler.scheduleAtFixedRate(() -> {
            if (contentStarted.get()) return; // 正文已开始流式输出，无需进度提示
            try {
                long elapsed = (System.nanoTime() - startNanos.get()) / 1_000_000_000L;
                java.util.Map<String, String> statusEvent = new java.util.LinkedHashMap<>();
                statusEvent.put("status", "thinking");
                int rc = reasoningChars.get();
                String message = (rc == 0)
                        ? "AI模型正在连接并分析文档结构（已等待 " + elapsed + " 秒）..."
                        : "AI模型正在深度思考中（思维链已生成 " + rc + " 字符，已用时 " + elapsed + " 秒）...";
                statusEvent.put("message", message);
                emitter.send(SseEmitter.event().data(objectMapper.writeValueAsString(statusEvent)));
            } catch (Exception ignored) {}
        }, 2, 2, java.util.concurrent.TimeUnit.SECONDS);

        boolean firstChunk = true;
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(response.body(), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                // 跳过空行和注释行
                if (line.isEmpty() || line.startsWith(":")) continue;
                // 兼容 data: 和 data: 两种格式
                String data;
                if (line.startsWith("data:")) {
                    data = line.substring(5).trim();
                } else if (line.startsWith("data: ")) {
                    data = line.substring(6).trim();
                } else {
                    // 非 data 行，可能是其他 SSE 字段
                    if (firstChunk) log.info("LLM SSE非data行: {}", line.length() > 80 ? line.substring(0, 80) + "..." : line);
                    continue;
                }
                if (data.isEmpty()) continue;
                if (data.equals("[DONE]")) {
                    log.info("LLM流式响应完成，累积{}字符", fullText.length());
                    break;
                }
                if (firstChunk) {
                    log.info("LLM首chunk到达: {}", data.length() > 120 ? data.substring(0, 120) + "..." : data);
                    firstChunk = false;
                }
                try {
                    com.fasterxml.jackson.databind.JsonNode chunk = objectMapper.readTree(data);
                    com.fasterxml.jackson.databind.JsonNode choices = chunk.get("choices");
                    if (choices != null && choices.size() > 0) {
                        com.fasterxml.jackson.databind.JsonNode delta = choices.get(0).get("delta");
                        if (delta != null) {
                            // ★ DeepSeek reasoning 模式下有 reasoning_content，正常模式下 content 可能为 null
                            com.fasterxml.jackson.databind.JsonNode reasoning = delta.get("reasoning_content");
                            if (reasoning != null && !reasoning.isNull() && !reasoning.asText().isEmpty()) {
                                // ★ 思维链作为独立 reasoning 事件流式输出到前端（单独「思考过程」面板展示，不混入正文 JSON）；
                                // 同时累积到 reasoningContent，用于 content 解析不到本体 JSON 时回退解析；
                                // 并累计字符数，供进度定时器展示思考进度。
                                String rText = reasoning.asText();
                                reasoningContent.append(rText);
                                reasoningChars.addAndGet(rText.length());
                                try {
                                    java.util.Map<String, String> rEvent = new java.util.LinkedHashMap<>();
                                    rEvent.put("reasoning", rText);
                                    emitter.send(SseEmitter.event().data(objectMapper.writeValueAsString(rEvent)));
                                } catch (Exception sendEx) {
                                    log.warn("SSE发送reasoning失败(客户端可能断开): {}", sendEx.getMessage());
                                }
                            }
                            com.fasterxml.jackson.databind.JsonNode content = delta.get("content");
                            if (content != null && !content.isNull() && !content.asText().isEmpty()) {
                                String text = content.asText();
                                fullText.append(text);
                                // ★ 正文开始输出，停止思考进度定时器
                                contentStarted.set(true);
                                // ★ 包装为前端期望的 JSON 格式: {"content":"..."}
                                try {
                                    java.util.Map<String, String> event = new java.util.LinkedHashMap<>();
                                    event.put("content", text);
                                    emitter.send(SseEmitter.event().data(objectMapper.writeValueAsString(event)));
                                } catch (Exception sendEx) {
                                    log.warn("SSE发送content失败(客户端可能断开): {}", sendEx.getMessage());
                                    break;
                                }
                            }
                        }
                    }
                } catch (Exception parseEx) {
                    log.warn("解析LLM SSE chunk失败: {}",
                            data.length() > 100 ? data.substring(0, 100) + "..." : data);
                }
            }
        }

        // ★ 清理等待定时器
        waitFuture.cancel(false);
        waitScheduler.shutdown();

        // ★ 发送 done 事件给前端（含解析后的 JSON 结果）
        String rawText = fullText.toString();
        java.util.Map<String, Object> doneEvent = new java.util.LinkedHashMap<>();
        doneEvent.put("done", true);
        doneEvent.put("raw_text", rawText);

        // 从全文提取 JSON（跳过 LLM 思考/分析前缀，逐候选配平截取定位顶层 JSON 起点）
        Map<String, Object> result = parseOntologyJson(rawText);
        // ★ 推理模型正文可能全在 reasoning_content 字段中：content 解析不到时回退到 reasoning_content
        if (result == null && reasoningContent.length() > 0) {
            log.info("content未解析出本体JSON，回退到reasoning_content提取({}字符)", reasoningContent.length());
            rawText = reasoningContent.toString();
            doneEvent.put("raw_text", rawText);
            result = parseOntologyJson(rawText);
        }

        if (result != null) {
            // ★ 如果指定了 domainId，对 LLM 返回的属性 IRI 与数据库列名做后处理纠偏
            if (domainId != null && !domainId.isBlank()) {
                try {
                    result = reconcilePropertiesWithDomain(result, domainId);
                    log.info("属性IRI领域纠偏完成: domainId={}", domainId);
                } catch (Exception recErr) {
                    log.warn("属性IRI领域纠偏失败(使用原始结果): {}", recErr.getMessage());
                }
            }
            // ★ MD 概念层 ↔ 表结构列层同 label 数据属性合并（幂等）。
            //   未选业务领域（纯 MD / MD 自带表结构）时没有列补全，也要合并 LLM 自己产出的重复项；
            //   reconcile 内部已调用过一次，这里覆盖「纠偏抛异常」等未走到的情况。
            mergeDuplicateDataPropertyLabels(result);
            // ★ 禁止对象属性 IRI 出现中文：无 domainId 的纯 Markdown 提取不经过领域纠偏，在此统一清洗，
            //    确保前端展示与后续保存的对象属性 IRI 均为 ASCII（中文语义已保留到 label）。
            int sanitizedObjProps = sanitizeObjectPropertyIris(result);
            if (sanitizedObjProps > 0) {
                log.info("[对象属性IRI去中文] 流式提取阶段共修正 {} 个含中文的对象属性 IRI", sanitizedObjProps);
            }
            // ★ ttlContent 由后端生成（LLM 输出空字符串）：在提取阶段就生成好，
            //   让前端预览与保存落库使用同一份 TTL，也避免「LLM 手写 TTL 缺属性」的老问题。
            String llmTtl = safeString(result.get("ttlContent"));
            if (llmTtl == null || llmTtl.isBlank()) {
                try {
                    String generatedTtl = generateTtlFromExtraction(result);
                    result.put("ttlContent", generatedTtl);
                    log.info("[TTL生成] ttlContent 为空，已从 JSON 生成 {} 字符", generatedTtl.length());
                } catch (Exception genErr) {
                    log.warn("[TTL生成] 从 JSON 生成 ttlContent 失败（保存时会重试）: {}", genErr.getMessage());
                }
            }
            doneEvent.put("result", result);
            log.info("LLM响应JSON解析成功: classes={}, rules={}",
                    result.containsKey("classes") ? ((java.util.List<?>) result.get("classes")).size() : 0,
                    result.containsKey("rules") ? ((java.util.List<?>) result.get("rules")).size() : 0);
        } else {
            log.warn("LLM响应JSON解析失败（content与reasoning_content均未解析出本体JSON），仅保留raw_text: {}字符", rawText.length());
        }
        String doneJson = objectMapper.writeValueAsString(doneEvent);
        // ★ 同步发送 done 事件，确保前端接收到后才关闭连接
        emitter.send(SseEmitter.event().data(doneJson));
        log.info("LLM done事件已发送, rawText长度={}, doneJson长度={}", rawText.length(), doneJson.length());
        return rawText;
    }

    /**
     * 从 LLM 原始输出中提取本体 JSON（跳过 LLM 思考/分析前缀）。
     * 返回解析出的 Map；若解析不到含本体字段（classes/rules/ttlContent）的 JSON 则返回 null。
     */
    private Map<String, Object> parseOntologyJson(String rawText) {
        if (rawText == null || rawText.isBlank()) return null;
        try {
            // 收集所有候选 JSON 起始位置：跳过 LLM 思考/分析前缀的同时，避免把嵌套对象内的
            // 同名 key（如 individuals[].dataProperties 里的 "name"、"description"）误判成顶层 JSON 起点。
            java.util.regex.Pattern jsonStartPat = java.util.regex.Pattern.compile(
                    "\\{\\s*\"(?:name|description|classes|objectProperties|dataProperties|rules|ttlContent|individuals|alignments)\"");
            java.util.List<Integer> candidates = new java.util.ArrayList<>();
            java.util.regex.Matcher m = jsonStartPat.matcher(rawText);
            while (m.find()) { candidates.add(m.start()); }
            int fallback = rawText.indexOf('{');
            if (fallback >= 0) candidates.add(fallback);

            // 从最后一个候选往前逐个尝试：最后一个候选通常是真正的顶层 JSON 起点；
            // 若它其实是嵌套对象内的同名 key，则按花括号配平截取后解析会失败（或解析出无本体关键字段的对象），
            // 继续往前直到命中真正的顶层 JSON 对象。
            for (int i = candidates.size() - 1; i >= 0; i--) {
                int jsonStart = candidates.get(i);
                int jsonEnd = findMatchingJsonBrace(rawText, jsonStart);
                if (jsonEnd < 0) continue;
                try {
                    Map<String, Object> result = objectMapper.readValue(rawText.substring(jsonStart, jsonEnd + 1), Map.class);
                    // 必须包含本体关键字段才算有效解析（避免把无关 JSON 当作结果）
                    if (result != null && (result.containsKey("classes") || result.containsKey("rules") || result.containsKey("ttlContent"))) {
                        return result;
                    }
                } catch (Exception ignored) {
                    // 该候选不是完整/有效的 JSON，尝试更靠前的候选
                }
            }
            log.warn("LLM响应JSON解析失败: 从 {} 个候选位置均未解析出含本体关键字段的JSON", candidates.size());
            return null;
        } catch (Exception e) {
            log.warn("LLM响应JSON解析失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 从 start 处的 '{' 找到与之配对的 '}' 的位置（跳过字符串字面量内的花括号与转义引号）。
     * 未找到配对时返回 -1。
     */
    private int findMatchingJsonBrace(String text, int start) {
        if (start < 0 || start >= text.length() || text.charAt(start) != '{') return -1;
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    /**
     * 由 DB 外键列构建「列名匹配: left_col = right_col」关联键描述。
     * 供 chat 侧跨表 join 使用（agent 通过正则从对象属性 rdfs:comment 提取）。
     * 多列时用 & 连接（不能用逗号，agent 提取正则会截断到第一个逗号）。
     */
    private String buildMatchKeyString(java.util.List<String> fromColumns, java.util.List<String> toColumns) {
        if (fromColumns == null || toColumns == null || fromColumns.isEmpty() || toColumns.isEmpty()) {
            return null;
        }
        int n = Math.min(fromColumns.size(), toColumns.size());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(" & ");
            sb.append(fromColumns.get(i)).append(" = ").append(toColumns.get(i));
        }
        return sb.toString();
    }

    /**
     * 对 LLM 提取结果中的属性 IRI 与领域数据库列名进行后处理纠偏。
     * 确保所有属性的 IRI 局部名优先使用数据库英文列名（snake_case → camelCase）。
     *
     * 纠偏逻辑：
     * 1. 加载领域下所有表的列名集合
     * 2. 遍历 dataProperties：检查 IRI 局部名是否匹配某个列名
     *    - 如果 label 为中文且 IRI 局部名也不是英文列名 → 尝试用 label 语义查找匹配列
     *    - 如果 IRI 局部名已是 camelCase 且匹配列名 → 保留
     *    - 如果 IRI 局部名无法匹配任何列 → 记录日志并设低 confidence
     * 3. 遍历 objectProperties：检查是否与领域表关系的 semanticLabel 一致
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> reconcilePropertiesWithDomain(Map<String, Object> result, String domainId) {
        // 1. 加载领域表列名
        java.util.Set<String> allColumnNames = new java.util.LinkedHashSet<>();
        java.util.Map<String, String> columnNameToType = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> tableNameToClassIri = new java.util.LinkedHashMap<>(); // 表名→类IRI 用于对象属性纠偏

        java.util.List<DomainTable> tables = null;
        try {
            tables = domainService.getDomainTables(domainId);
            for (DomainTable dt : tables) {
                try {
                    TableSchema ts = dataSourceService.getTableSchema(
                            dt.getDatasourceId(), dt.getSchemaName(), dt.getTableName());
                    if (ts != null && ts.getColumns() != null) {
                        for (var col : ts.getColumns()) {
                            String colName = col.getName();
                            if (colName != null && !colName.isBlank()) {
                                allColumnNames.add(colName);
                                columnNameToType.putIfAbsent(colName, col.getType() != null ? col.getType() : "varchar");
                            }
                        }
                    }
                } catch (Exception e) {
                    log.debug("无法获取表Schema用于IRI纠偏: table={}, error={}", dt.getTableName(), e.getMessage());
                }
            }
            // ★ 表名 → 实际本体类 IRI 映射（normKey 匹配）。
            //    仅映射能匹配到真实本体类的表；imported_data 等暂存表不映射，后续跳过补全/纠偏。
            java.util.List<Map<String, Object>> classesForIriMap =
                    (java.util.List<Map<String, Object>>) result.get("classes");
            if (classesForIriMap == null) {
                classesForIriMap = new java.util.ArrayList<>();
                result.put("classes", classesForIriMap);
            }
            // 已有类 IRI 局部名集合（normKey），兜底生成表类时避免命名冲突
            java.util.Set<String> existingClassNormKeys = new java.util.HashSet<>();
            for (Map<String, Object> cls : classesForIriMap) {
                String clsLocal = extractLocalName(safeString(cls.get("iri")));
                if (clsLocal != null && !clsLocal.isBlank()) {
                    existingClassNormKeys.add(normKey(clsLocal));
                }
            }
            // ★ 第0层：解析类的 description 里的「参考来源：表结构定义'xxx'」，直接建立 表名→类IRI 映射
            //    （这是 LLM 显式给出的表类归属，比下面四层字符串匹配更可靠）。
            //    否则语义类名(:CustomerMeterReading) vs 物理表名(dwd_cust_accumulator_dfi) 四层全挂，
            //    会连锁导致：①兜底重复建表类 ②列名纠偏(isTableDomain)整体跳过 ③数据属性按兜底类重复补全。
            for (Map<String, Object> cls : classesForIriMap) {
                String clsLocal = extractLocalName(safeString(cls.get("iri")));
                if (clsLocal == null || clsLocal.isBlank()) continue;
                String clsDesc = safeString(cls.get("description"));
                if (clsDesc == null || clsDesc.isBlank()) continue;
                java.util.regex.Matcher dm = TABLE_REF_PATTERN.matcher(clsDesc);
                while (dm.find()) {
                    String refTable = dm.group(1);
                    if (refTable != null && !refTable.isBlank()) {
                        tableNameToClassIri.putIfAbsent(refTable.trim().toLowerCase(), clsLocal);
                    }
                }
            }
            for (Map<String, Object> cls : classesForIriMap) {
                String clsIri = safeString(cls.get("iri"));
                String clsLocal = extractLocalName(clsIri);
                if (clsLocal == null || clsLocal.isBlank()) continue;
                String clsLabel = safeString(cls.get("label"));
                for (DomainTable dt : tables) {
                    String tName = dt.getTableName();
                    if (tName == null || tName.isBlank()) continue;
                    // 精确匹配（t_current ↔ TCurrent）或「表数据类」匹配（模式B：t_current ↔ CurrentData），
                    // 避免 LLM 已生成中文表数据类时兜底再生成一份英文表类（TCurrent）造成两张重复图。
                    boolean matched = normKey(tName).equals(normKey(clsLocal))
                            || isTableDataClass(tName, clsLocal);
                    // 兜底①：表名去前缀后转 PascalCase 与类名比对（day_line_loss → DayLineLoss）
                    if (!matched) {
                        String stem = stripTablePrefix(tName);
                        String stemPascal = stem != null ? snakeToPascalCase(stem) : null;
                        if (stemPascal != null && normKey(stemPascal).equals(normKey(clsLocal))) {
                            matched = true;
                        }
                    }
                    // 兜底②：中文表名 ↔ 类的中文 label（表名「日线损」↔ :DayLineLoss 的 label「日线损」）
                    if (!matched && clsLabel != null && !clsLabel.isBlank()
                            && clsLabel.equalsIgnoreCase(tName)) {
                        matched = true;
                    }
                    // 兜底③：概念类名是表名的「后缀」——LLM 剥掉仓库前缀命名语义类
                    //        （:CustAccumulatorDfi ↔ dwd_cust_accumulator_dfi、
                    //          :FaultEquip ↔ un130_02_psrmg_fault_equip）。
                    //        用「表名 normKey 以 类名 normKey 结尾」判定，天然避免
                    //        repair_work_task vs repair_work_task_rel 的前缀歧义。
                    if (!matched) {
                        String tKey = normKey(tName);
                        String cKey = normKey(clsLocal);
                        if (cKey.length() >= 4 && tKey.length() > cKey.length() && tKey.endsWith(cKey)) {
                            matched = true;
                        }
                    }
                    if (matched) {
                        tableNameToClassIri.put(tName.toLowerCase(), clsLocal);
                        break;
                    }
                }
            }
            // ★ 第0.5层：解析 LLM 输出的 alignments（概念类 IRI ↔ 表名），显式建立 表名→概念类 映射。
            //    语义概念类（:CustomerMeterReading）在 description 里不一定写「参考来源：表结构定义'xxx'」，
            //    但 alignments 是 LLM 的显式对齐声明（模式A 有 MD 时输出），比四层字符串匹配更可靠，
            //    用于阻止兜底为同一张表重复建表类（否则一张表既有语义类又有兜底表类，出现 30↔60 类波动）。
            Object alignmentsRaw = result.get("alignments");
            if (alignmentsRaw instanceof java.util.List) {
                for (Object ai : (java.util.List<?>) alignmentsRaw) {
                    if (!(ai instanceof java.util.Map)) continue;
                    java.util.Map<?, ?> a = (java.util.Map<?, ?>) ai;
                    String aTable = safeString(a.get("tableName"));
                    String aClassIri = safeString(a.get("classIri"));
                    if (aTable.isBlank() || aClassIri.isBlank()) continue;
                    String aLocal = extractLocalName(aClassIri);
                    if (aLocal != null && !aLocal.isBlank()) {
                        tableNameToClassIri.putIfAbsent(aTable.trim().toLowerCase(), aLocal);
                    }
                }
            }
            // ★ 兜底生成「数据库表类」：LLM 若只生成概念类、未生成表类，则 tableNameToClassIri 为空，
            //    导致数据属性补全(2b)/hasKey(2c)/对象属性融合(Phase B/C/D) 全部 no-op，多表关系无法融入 TTL。
            //    此处为每个未匹配到本体类的领域表确定性生成一个「表名 PascalCase」类，
            //    使下游融合链路真正生效（如 t_current → TCurrent，与 run#1 中 LLM 生成的表类命名一致）。
            int tableClassesAdded = 0;
            for (DomainTable dt : tables) {
                String tName = dt.getTableName();
                if (tName == null || tName.isBlank()) continue;
                if (tableNameToClassIri.containsKey(tName.toLowerCase())) continue; // 已映射，跳过
                String clsLocal = snakeToPascalCase(tName);
                if (clsLocal == null || clsLocal.isBlank()) continue; // 表名异常，跳过
                if (existingClassNormKeys.contains(normKey(clsLocal))) {
                    clsLocal = clsLocal + "Table"; // 与已有类 normKey 冲突时加后缀，避免覆盖
                }
                Map<String, Object> newCls = new java.util.LinkedHashMap<>();
                newCls.put("iri", ":" + clsLocal);
                newCls.put("label", tName);
                newCls.put("description", "数据库表 " + tName + " 对应的本体类");
                newCls.put("confidence", "0.9");
                classesForIriMap.add(newCls);
                existingClassNormKeys.add(normKey(clsLocal));
                tableNameToClassIri.put(tName.toLowerCase(), clsLocal);
                tableClassesAdded++;
            }
            if (tableClassesAdded > 0) {
                log.info("兜底生成数据库表类: {} 个 (LLM未生成表类时自动补全)", tableClassesAdded);
            }
            // ★ 对象类层级融合（统一入口）：无论表类是 LLM 生成的（:TCurrent/:TEvent…）还是兜底生成的，
            //    满足任一触发条件即把表类并入概念类（真合并：删除表类 + 表列/外键/hasKey 直接挂到概念类）：
            //    ① 表名主干命中「量测/事件」映射（TABLE_STEM_TO_REFINED_CONCEPT）；
            //    ② LLM 在 alignments 中声明 equivalentClass（概念类与表类同义）——档位2 IRI 归一化真合并。
            //    仅 subClassOf（表是概念子类型）保留独立表类，交由 rdfs:subClassOf 桥接。
            int fusedCount = 0;
            // ★ 档位2：预解析 LLM alignments 的 equivalentClass 声明（概念类 IRI ↔ 表名），
            //    用于把「同义等价」的表类真合并到概念类，而非保留两张类再加 owl:equivalentClass 桥接。
            java.util.Map<String, String> equivalentTableToConcept = new java.util.LinkedHashMap<>();
            Object alignmentsRawForMerge = result.get("alignments");
            if (alignmentsRawForMerge instanceof java.util.List) {
                for (Object ai : (java.util.List<?>) alignmentsRawForMerge) {
                    if (!(ai instanceof java.util.Map)) continue;
                    java.util.Map<?, ?> a = (java.util.Map<?, ?>) ai;
                    if (!"equivalentClass".equalsIgnoreCase(safeString(a.get("relation")))) continue;
                    String aTable = safeString(a.get("tableName"));
                    String aLocal = extractLocalName(safeString(a.get("classIri")));
                    if (aTable.isBlank() || aLocal == null || aLocal.isBlank()) continue;
                    equivalentTableToConcept.putIfAbsent(aTable.trim().toLowerCase(), aLocal);
                }
            }
            for (DomainTable dt : tables) {
                String tName = dt.getTableName();
                if (tName == null || tName.isBlank()) continue;
                String curLocal = tableNameToClassIri.get(tName.toLowerCase());
                if (curLocal == null) continue; // 未映射，跳过
                String stem = stripTablePrefix(tName);
                String[] refined = (stem != null) ? TABLE_STEM_TO_REFINED_CONCEPT.get(stem) : null;
                String targetLocal = null;
                String targetLabel = null;
                if (refined != null) {
                    targetLocal = refined[0];
                    targetLabel = refined[1];
                } else {
                    // 档位2：LLM 声明 equivalentClass 的真合并（概念类应已在 classes 中声明）
                    String eqConcept = equivalentTableToConcept.get(tName.toLowerCase());
                    if (eqConcept != null && !normKey(eqConcept).equals(normKey(curLocal))) {
                        targetLocal = eqConcept;
                        targetLabel = null; // 概念类应已存在，无需新建
                    }
                }
                if (targetLocal == null) continue; // 非融合目标（subClassOf 或无对齐），保留独立表类（交由桥接）
                if (normKey(curLocal).equals(normKey(targetLocal))) continue; // 已映射到目标概念类，跳过

                // ★ 安全护栏（仅档位2 equivalentClass 路径）：只真合并「表类」，绝不删除概念类。
                //    兜底①/③ 会把表名匹配到同名概念类（t_customer → :Customer）；若此时 alignment 又声明
                //    equivalentClass 指向另一概念（:Client），curLocal=:Customer 是概念而非表类，删除会误删概念。
                if (refined == null && !isTableClassFor(tName, curLocal, classesForIriMap)) continue;

                // 确保目标概念类已声明：量测子类缺失时新建（⊑ Measurement）；既有概念/equivalenceClass 概念缺失则跳过
                boolean needSubclass = (targetLabel != null);
                if (!existingClassNormKeys.contains(normKey(targetLocal))) {
                    if (!needSubclass) continue; // 非量测子类且概念不存在 → 不臆造
                    if (!existingClassNormKeys.contains(normKey("Measurement"))) continue; // 父类缺失 → 不臆造
                    Map<String, Object> nc = new java.util.LinkedHashMap<>();
                    nc.put("iri", ":" + targetLocal);
                    nc.put("label", targetLabel);
                    nc.put("description", "量测细化概念类（对象类层级融合，源自物理表 " + tName + "）");
                    nc.put("parentIri", ":Measurement");
                    nc.put("confidence", "0.9");
                    classesForIriMap.add(nc);
                    existingClassNormKeys.add(normKey(targetLocal));
                    log.info("对象类层级融合(细化): 新建概念子类 :{} ⊑ :Measurement", targetLocal);
                }

                // 删除原表类（LLM/兜底生成的 :TCurrent/:TEvent…），把该表重定向到目标概念类
                java.util.Iterator<Map<String, Object>> cit = classesForIriMap.iterator();
                while (cit.hasNext()) {
                    Map<String, Object> cls = cit.next();
                    String cl = extractLocalName(safeString(cls.get("iri")));
                    if (cl != null && normKey(cl).equals(normKey(curLocal))) {
                        cit.remove();
                        log.info("对象类层级融合(合并): 删除表类 :{} → 并入 :{} (表={})", curLocal, targetLocal, tName);
                    }
                }
                tableNameToClassIri.put(tName.toLowerCase(), targetLocal);
                // 重定向该表类的数据属性 domain、对象属性 domain/range 到目标概念类（表类已删除，避免悬空引用）
                java.util.List<Map<String, Object>> dps =
                        (java.util.List<Map<String, Object>>) result.get("dataProperties");
                if (dps != null) {
                    for (Map<String, Object> dp : dps) {
                        String domLocal = extractLocalName(safeString(dp.get("domain")));
                        if (domLocal != null && normKey(domLocal).equals(normKey(curLocal))) {
                            dp.put("domain", ":" + targetLocal);
                        }
                    }
                }
                java.util.List<Map<String, Object>> ops =
                        (java.util.List<Map<String, Object>>) result.get("objectProperties");
                if (ops != null) {
                    for (Map<String, Object> op : ops) {
                        String domLocal = extractLocalName(safeString(op.get("domain")));
                        if (domLocal != null && normKey(domLocal).equals(normKey(curLocal))) {
                            op.put("domain", ":" + targetLocal);
                        }
                        String rngLocal = extractLocalName(safeString(op.get("range")));
                        if (rngLocal != null && normKey(rngLocal).equals(normKey(curLocal))) {
                            op.put("range", ":" + targetLocal);
                        }
                    }
                }
                fusedCount++;
            }
            if (fusedCount > 0) {
                log.info("对象类层级融合(含equivalentClass真合并): {} 张表已并入概念类", fusedCount);
            }
            log.info("领域列名纠偏索引: domainId={}, 列名数={}, 表名数={}",
                    domainId, allColumnNames.size(), tableNameToClassIri.size());
        } catch (Exception e) {
            log.warn("加载领域列名失败，跳过IRI纠偏: domainId={}, error={}", domainId, e.getMessage());
            // 拿不到列名时仍要合并 LLM 自己产出的同 label 属性，避免前端预览重复
            mergeDuplicateDataPropertyLabels(result);
            return result;
        }

        if (allColumnNames.isEmpty()) {
            log.info("领域无列名数据，跳过IRI纠偏: domainId={}", domainId);
            mergeDuplicateDataPropertyLabels(result);
            return result;
        }

        int fixedCount = 0;
        int warnCount = 0;

        // 2. 纠偏 dataProperties
        java.util.List<Map<String, Object>> dataProperties =
                (java.util.List<Map<String, Object>>) result.get("dataProperties");
        if (dataProperties != null) {
            for (Map<String, Object> dp : dataProperties) {
                String iri = safeString(dp.get("iri"));
                String label = safeString(dp.get("label"));
                String currentLocalName = extractLocalName(iri);

                if (currentLocalName == null || currentLocalName.isBlank()) continue;

                // ★ 概念层属性（domain 非表类）不参与列名纠偏：
                //   概念层属性（如 :correlationCoefficient、:magneticInterference）本就无对应物理列，
                //   若被当成"猜错"降置信度(0.3)或误纠到列名，会污染概念层模型。
                //   只有 domain 落在「表名→类IRI」映射值里的表类属性才需要与 DB 列对齐。
                String domLocal = extractLocalName(safeString(dp.get("domain")));
                boolean isTableDomain = domLocal != null && !domLocal.isBlank()
                        && tableNameToClassIri.containsValue(domLocal);
                if (!isTableDomain) {
                    continue;
                }

                // 检查当前IRI局部名是否已经是某个列名的camelCase形式
                boolean matchesColumn = false;
                String matchedColumn = null;
                for (String colName : allColumnNames) {
                    if (currentLocalName.equals(snakeToCamelCase(colName))) {
                        matchesColumn = true;
                        matchedColumn = colName;
                        break;
                    }
                    // 也检查 snake_case 原始形式（LLM可能直接用了snake_case）
                    if (currentLocalName.equals(colName)) {
                        matchesColumn = true;
                        matchedColumn = colName;
                        break;
                    }
                }
                // 表限定 IRI（如 :currentSeq / :t_xxx_seq）已含列名后缀 → 视为已对齐，
                // 保持 IRI 不改写（否则会被改写为裸列名 :seq，跨表同名列造成 IRI 冲突）
                if (!matchesColumn) {
                    matchedColumn = findColumnBySuffix(currentLocalName, allColumnNames);
                    if (matchedColumn != null) {
                        matchesColumn = true;
                    }
                }

                if (!matchesColumn) {
                    // 1) 优先按 IRI 局部名后缀提取真实列名（「表名_列名」形式，
                    //    如 t_psr_ds_transformer_device_owner_id → device_owner_id），
                    //    避免 label 模糊匹配把「设备主人ID」错配到 psr_id。
                    String bestMatch = findColumnBySuffix(currentLocalName, allColumnNames);
                    if (bestMatch == null) {
                        // 2) 回退：通过 label（中文名）查找匹配列（通用启发式）
                        bestMatch = findBestColumnMatch(label, allColumnNames, columnNameToType);
                    }
                    if (bestMatch != null) {
                        String correctedIri = ":" + snakeToCamelCase(bestMatch);
                        log.info("属性IRI纠偏: label='{}' IRI {} → {} (匹配列: {})",
                                label, iri, correctedIri, bestMatch);
                        dp.put("iri", correctedIri);
                        // 如果列有注释，追加到description
                        String existingDesc = safeString(dp.get("description"));
                        String colType = columnNameToType.getOrDefault(bestMatch, "varchar");
                        String newDesc = (existingDesc != null && !existingDesc.isBlank() ? existingDesc + " " : "")
                                + "[DB列: " + bestMatch + "(" + colType + ")]";
                        dp.put("description", newDesc);
                        fixedCount++;
                    } else {
                        // 无法匹配，标低置信度
                        String existingConfStr = safeString(dp.get("confidence"));
                        if (existingConfStr == null || existingConfStr.isBlank()) {
                            dp.put("confidence", "0.3"); // 未匹配到列名，低置信度
                        }
                        log.debug("属性IRI未匹配列名: iri={}, label={}", iri, label);
                        warnCount++;
                    }
                } else {
                    // 已匹配列名，确保类型信息在 description 中标注
                    String existingDesc = safeString(dp.get("description"));
                    if (existingDesc == null || !existingDesc.contains("[DB列:")) {
                        String colType = columnNameToType.getOrDefault(matchedColumn, "varchar");
                        String newDesc = (existingDesc != null && !existingDesc.isBlank() ? existingDesc + " " : "")
                                + "[DB列: " + matchedColumn + "(" + colType + ")]";
                        dp.put("description", newDesc);
                    }
                }
            }
        }

        // 2b. 补全缺失的数据属性：DB 的列如果没有对应 dataProperty → 自动生成
        int dataPropsAdded = 0;
        java.util.List<Map<String, Object>> dataPropertiesList =
                (java.util.List<Map<String, Object>>) result.get("dataProperties");
        if (dataPropertiesList == null) {
            dataPropertiesList = new java.util.ArrayList<>();
            result.put("dataProperties", dataPropertiesList);
        }
        // 收集已有数据属性的 (类, IRI局部名) 集合，按类维度判断列是否缺失。
        // 不能只看全局 IRI 名：同一列名可能被 LLM 分配到错误的类（如 ast/psr 互换，
        // 导致 :t_psr_ds_circuitbreaker 缺 psr_id 却把 psr_id 挂在 :t_ast_ds_circuitbreaker 上）。
        java.util.Set<String> existingDpByClass = new java.util.HashSet<>();
        // ★ 额外按「类 + 真实列名」收集已有数据属性：把 IRI 解析回 DB 列（后缀/精确匹配），
        //    使模式B下 LLM 以「类主干+列名」命名（如 :currentSeq 对应 t_current.seq）也能被识别，
        //    避免后端再按「表名+列名」（:tCurrentSeq）重复补全出第二份同列数据属性。
        java.util.Set<String> existingDpByClassColumn = new java.util.HashSet<>();
        // ★ 按「类 + 中文 label」收集 LLM 概念层属性（description 不含 [DB列:]）。
        //    LLM 用 MD 的英文技术标识命名（:mainAuxiliaryMeterFlag），而 DB 列名是 main_aux_flag，
        //    后缀匹配不上 → 后端会再补一条 :meterArchiveMainAuxFlag，同一类里出现两个「主副表标志」。
        //    同中文标签 = 同一业务字段，直接跳过，避免概念层与列层的同义重复。
        java.util.Map<String, java.util.Set<String>> conceptLabelsByClass = new java.util.LinkedHashMap<>();
        for (Map<String, Object> dp : dataPropertiesList) {
            String iri = safeString(dp.get("iri"));
            String local = extractLocalName(iri);
            if (local == null || local.isBlank()) continue;
            String domLocal = extractLocalName(safeString(dp.get("domain")));
            if (domLocal == null || domLocal.isBlank()) continue;
            existingDpByClass.add(normKey(domLocal) + "::" + normKey(local));
            String col = findColumnBySuffix(local, allColumnNames);
            if (col != null) {
                existingDpByClassColumn.add(normKey(domLocal) + "::" + normKey(col));
            }
            String desc = safeString(dp.get("description"));
            if (desc == null || !desc.contains("DB列:")) {
                String lbl = safeString(dp.get("label"));
                if (lbl != null && !lbl.isBlank()) {
                    conceptLabelsByClass.computeIfAbsent(normKey(domLocal), k -> new java.util.HashSet<>())
                            .add(lbl.trim());
                }
            }
        }

        // 遍历所有表的所有列，检查是否有对应 dataProperty
        for (DomainTable dt : tables) {
            String tableName = dt.getTableName();
            String classIri = tableNameToClassIri.get(tableName != null ? tableName.toLowerCase() : "");
            if (classIri == null) continue;

            try {
                TableSchema ts = dataSourceService.getTableSchema(
                        dt.getDatasourceId(), dt.getSchemaName(), tableName);
                if (ts == null || ts.getColumns() == null) continue;

                for (var col : ts.getColumns()) {
                    String colName = col.getName();
                    if (colName == null || colName.isBlank()) continue;
                    // 表限定 IRI：同一列名（如各表都有 seq/id）用「表名_列名」区分，避免跨表 IRI 冲突
                    String expectedIri = snakeToCamelCase(tableName + "_" + colName);

                    // 按类维度检查：仅当该列名在“此类”的数据属性中缺失时才补全。
                    // 双重去重：既按表限定 IRI（:tCurrentSeq），也按解析回的真实列名（:currentSeq→seq）。
                    String colKey = normKey(classIri) + "::" + normKey(expectedIri);
                    String colKeyByCol = normKey(classIri) + "::" + normKey(colName);
                    if (existingDpByClass.contains(colKey) || existingDpByClassColumn.contains(colKeyByCol)) {
                        continue; // 该类已有此列，跳过
                    }
                    // ★ 同类已有同中文标签的概念属性 → 同一业务字段（MD 英文标识 vs DB 列名不同），跳过。
                    //   仅对 >=4 字的标签生效，避免「名称/编号/状态」这类通用短标签把不同列误判为同一字段。
                    String colComment = col.getComment();
                    if (colComment != null && colComment.trim().length() >= 4) {
                        java.util.Set<String> conceptLabels = conceptLabelsByClass.get(normKey(classIri));
                        if (conceptLabels != null && conceptLabels.contains(colComment.trim())) {
                            continue;
                        }
                    }

                    // 生成缺失的数据属性
                    Map<String, Object> newDp = new java.util.LinkedHashMap<>();
                    newDp.put("iri", ":" + expectedIri);
                    String label = (col.getComment() != null && !col.getComment().isBlank())
                            ? col.getComment() : expectedIri;
                    newDp.put("label", label);
                    newDp.put("domain", ":" + classIri);
                    String xsdType = mapDbTypeToXsdStatic(col.getType());
                    newDp.put("range", "xsd:" + xsdType);
                    String desc = "[自动补全|DB列: " + tableName + "." + colName
                            + "(" + (col.getType() != null ? col.getType() : "varchar") + ")";
                    if (col.getComment() != null && !col.getComment().isBlank()
                            && !col.getComment().equals(label)) {
                        desc += " | 注释: " + col.getComment();
                    }
                    desc += "]";
                    newDp.put("description", desc);
                    newDp.put("confidence", "0.9"); // DB列自动补全，高置信度

                    dataPropertiesList.add(newDp);
                    existingDpByClass.add(colKey);
                    // ★ 同时登记「真实列名」维度：同一个概念类可能对齐多张表
                    //   （如 master_meter_96pt_data + load_query_master_96pt_* 都 → :TransformerArea15MinMeterReading），
                    //   这些表都有 data_time / forward_active_total 等同名列。只登记表限定 IRI 时，
                    //   第二张表会再补一条 :loadQueryMaster96ptPowerDataTime，同类出现多个「数据时间」——
                    //   这就是「数据属性重复」的直接来源。
                    existingDpByClassColumn.add(colKeyByCol);
                    dataPropsAdded++;
                }
            } catch (Exception e) {
                log.debug("自动补全数据属性失败: table={}, error={}", tableName, e.getMessage());
            }
        }
        if (dataPropsAdded > 0) {
            log.info("数据属性自动补全: {} 个 (来自DB列)", dataPropsAdded);
        }

        // 2b-2. MD 概念层与表结构列层并存时，同一业务字段会被两个来源各生成一条
        //       （:transformerAreaCode/台区编号 vs :stationCode/台区编码、:dataTime vs :masterMeter96ptDataDataTime）。
        //       按 label 合并，概念层为 canonical，其余并入 domain 集合并删除。
        mergeDuplicateDataPropertyLabels(result);

        // 2c. 生成 owl:hasKey：后端从 DB 主键映射到数据属性 IRI（不依赖 LLM 推断）
        int hasKeyCount = 0;
        java.util.List<Map<String, Object>> classesList =
                (java.util.List<Map<String, Object>>) result.get("classes");
        if (classesList != null) {
            for (Map<String, Object> cls : classesList) {
                String clsIri = safeString(cls.get("iri"));
                String clsLocal = extractLocalName(clsIri);
                if (clsLocal == null || clsLocal.isBlank()) continue;

                // 通过「表名→类IRI」映射反查类对应的表（对象类层级融合后，表类已并入概念类，
                //    类名不再与表名匹配，须靠映射反查）；回退到规范化表名匹配
                //    （snake_case / PascalCase / camelCase 统一，覆盖模式B表数据类）。
                DomainTable matchedTable = null;
                String reverseTableName = null;
                for (java.util.Map.Entry<String, String> me : tableNameToClassIri.entrySet()) {
                    if (clsLocal.equals(me.getValue())) {
                        reverseTableName = me.getKey();
                        break;
                    }
                }
                if (reverseTableName != null) {
                    for (DomainTable dt : tables) {
                        if (dt.getTableName() != null && dt.getTableName().equalsIgnoreCase(reverseTableName)) {
                            matchedTable = dt;
                            break;
                        }
                    }
                }
                if (matchedTable == null) {
                    for (DomainTable dt : tables) {
                        if (dt.getTableName() != null
                                && (normKey(dt.getTableName()).equals(normKey(clsLocal))
                                    || isTableDataClass(dt.getTableName(), clsLocal))) {
                            matchedTable = dt;
                            break;
                        }
                    }
                }
                if (matchedTable == null) continue;

                try {
                    TableSchema ts = dataSourceService.getTableSchema(
                            matchedTable.getDatasourceId(), matchedTable.getSchemaName(), matchedTable.getTableName());
                    if (ts == null || ts.getPrimaryKey() == null || ts.getPrimaryKey().isEmpty()) {
                        log.info("hasKey诊断: table={} 无主键，跳过", matchedTable.getTableName());
                        continue;
                    }
                    log.info("hasKey诊断: table={} 主键列={}", matchedTable.getTableName(), ts.getPrimaryKey());

                    java.util.List<String> pkIris = new java.util.ArrayList<>();
                    for (String pkCol : ts.getPrimaryKey()) {
                        if (pkCol == null || pkCol.isBlank()) continue;
                        String pkNorm = normKey(pkCol);
                        String foundIri = null;
                        // 第一遍：精确匹配（规范化后完全相等，如 astId ↔ ast_id）
                        for (Map<String, Object> dp : dataPropertiesList) {
                            String dpIri = safeString(dp.get("iri"));
                            String dpLocal = extractLocalName(dpIri);
                            if (dpLocal == null || dpLocal.isBlank()) continue;
                            String dpDomLocal = extractLocalName(safeString(dp.get("domain")));
                            if (normKey(dpDomLocal).equals(normKey(clsLocal))
                                    && normKey(dpLocal).equals(pkNorm)) {
                                foundIri = dpIri;
                                break;
                            }
                        }
                        // 第二遍：后缀匹配（兼容带表前缀的 IRI，如 tAstDsTransformerAstId）
                        if (foundIri == null) {
                            for (Map<String, Object> dp : dataPropertiesList) {
                                String dpIri = safeString(dp.get("iri"));
                                String dpLocal = extractLocalName(dpIri);
                                if (dpLocal == null || dpLocal.isBlank()) continue;
                                String dpDomLocal = extractLocalName(safeString(dp.get("domain")));
                                if (normKey(dpDomLocal).equals(normKey(clsLocal))
                                        && normKey(dpLocal).endsWith(pkNorm)) {
                                    foundIri = dpIri;
                                    break;
                                }
                            }
                        }
                        // 第三遍：前缀匹配（兼容 <列名><表后缀> 命名，如 relationIdUserAccessPoint）
                        if (foundIri == null) {
                            for (Map<String, Object> dp : dataPropertiesList) {
                                String dpIri = safeString(dp.get("iri"));
                                String dpLocal = extractLocalName(dpIri);
                                if (dpLocal == null || dpLocal.isBlank()) continue;
                                String dpDomLocal = extractLocalName(safeString(dp.get("domain")));
                                if (normKey(dpDomLocal).equals(normKey(clsLocal))
                                        && normKey(dpLocal).startsWith(pkNorm)) {
                                    foundIri = dpIri;
                                    break;
                                }
                            }
                        }
                        if (foundIri != null) pkIris.add(foundIri);
                    }
                    if (!pkIris.isEmpty()) {
                        cls.put("primaryKeyIris", pkIris);
                        hasKeyCount++;
                    }
                } catch (Exception e) {
                    log.debug("生成hasKey失败: table={}, error={}", matchedTable.getTableName(), e.getMessage());
                }
            }
        }
        if (hasKeyCount > 0) {
            log.info("owl:hasKey 生成: {} 个类 (来自DB主键)", hasKeyCount);
        }

        // 3. 对象属性多维匹配合并引擎（Phase A-E）
        java.util.List<Map<String, Object>> objectProperties =
                (java.util.List<Map<String, Object>>) result.get("objectProperties");
        if (objectProperties == null) {
            objectProperties = new java.util.ArrayList<>();
            result.put("objectProperties", objectProperties);
        }
        int objPropMerged = 0, objPropAdded = 0, objPropDegraded = 0;
        try {
            java.util.List<TableRelationship> relationships = relationshipService.listAllRelationships(domainId);

            // === Phase A: 构建 DB 关系索引 ===
            // 表ID→表名、表名→表ID、表名→classIri 映射
            java.util.Map<String, String> tableIdToName = new java.util.LinkedHashMap<>();
            java.util.Map<String, String> tableNameToId = new java.util.LinkedHashMap<>();
            tables = domainService.getDomainTables(domainId);
            for (DomainTable dt : tables) {
                String tName = dt.getTableName();
                tableIdToName.put(dt.getId(), tName);
                tableNameToId.put(tName.toLowerCase(), dt.getId());
                // 不再用 PascalCase 兜底填充 tableNameToClassIri；
                // 该映射已在前面根据实际本体类构建，缺失的（暂存表等）保持为空。
            }

            // 为每条 DB 关系预计算匹配特征
            class DbRelFeatures {
                String relId;
                String fromTable, toTable;
                String fromClassIri, toClassIri;
                String semanticLabel;        // 人工标注的关系名
                java.util.Set<String> fkDerivedNames; // FK列名推导的关系名集合
                java.util.List<String> fromColumns;
                java.util.List<String> toColumns;
                TableRelationship rel;
            }
            java.util.List<DbRelFeatures> dbRelFeatures = new java.util.ArrayList<>();
            for (TableRelationship rel : relationships) {
                DbRelFeatures f = new DbRelFeatures();
                f.rel = rel;
                f.relId = rel.getId();
                f.fromTable = tableIdToName.getOrDefault(rel.getSourceTableId(), rel.getSourceTableId());
                f.toTable = tableIdToName.getOrDefault(rel.getTargetTableId(), rel.getTargetTableId());
                f.fromClassIri = tableNameToClassIri.get(f.fromTable != null ? f.fromTable.toLowerCase() : "");
                f.toClassIri = tableNameToClassIri.get(f.toTable != null ? f.toTable.toLowerCase() : "");
                f.semanticLabel = rel.getSemanticLabel();
                // 解析 FK 列名
                f.fromColumns = parseJsonArray(rel.getSourceColumns());
                f.toColumns = parseJsonArray(rel.getTargetColumns());
                // 从 FK 列名推导关系名（如 department_id → hasDepartment, belongsToDepartment）
                f.fkDerivedNames = new java.util.LinkedHashSet<>();
                for (String col : f.fromColumns) {
                    String derived = deriveRelNameFromFkColumn(col);
                    if (derived != null) {
                        f.fkDerivedNames.add(derived);
                        // 也添加 hasXxx 变体
                        f.fkDerivedNames.add("has" + Character.toUpperCase(derived.charAt(0)) + derived.substring(1));
                    }
                }
                dbRelFeatures.add(f);
            }

            // 诊断日志：DB 关系总数与方法分布（定位「对象属性新增=0」的关键）
            long dbFkCnt = dbRelFeatures.stream().filter(x -> x.rel.getDiscoveryMethod() == DiscoveryMethod.FOREIGN_KEY).count();
            long dbColCnt = dbRelFeatures.stream().filter(x -> x.rel.getDiscoveryMethod() == DiscoveryMethod.COLUMN_MATCH).count();
            long dbLlmCnt = dbRelFeatures.stream().filter(x -> x.rel.getDiscoveryMethod() == DiscoveryMethod.LLM_SEMANTIC).count();
            long dbManualCnt = dbRelFeatures.stream().filter(x -> x.rel.getDiscoveryMethod() == DiscoveryMethod.MANUAL).count();
            log.info("DB关系索引构建: 关系总数={}, FOREIGN_KEY={}, COLUMN_MATCH={}, LLM_SEMANTIC={}, MANUAL={}",
                    dbRelFeatures.size(), dbFkCnt, dbColCnt, dbLlmCnt, dbManualCnt);

            // === Phase B: 多维匹配 MD 属性 ⇔ DB 关系 ===
            java.util.Set<String> matchedDbRelIds = new java.util.HashSet<>();
            java.util.Set<Integer> matchedMdIndices = new java.util.HashSet<>();
            // 匹配结果: Map<MD索引, DB特征索引>
            java.util.Map<Integer, Integer> matchPairs = new java.util.LinkedHashMap<>();
            // 记录每个MD属性的最佳匹配分数，供Phase E降级使用
            java.util.Map<Integer, Integer> mdBestScores = new java.util.LinkedHashMap<>();

            for (int i = 0; i < objectProperties.size(); i++) {
                Map<String, Object> op = objectProperties.get(i);
                String opIriLocal = extractLocalName(safeString(op.get("iri")));
                String opLabel = safeString(op.get("label"));
                String opDomainIri = extractLocalName(safeString(op.get("domain")));
                String opRangeIri = extractLocalName(safeString(op.get("range")));

                int bestScore = 0;
                int bestJ = -1;
                // 是否为「权威匹配」：全端点(domain+range)匹配，或语义名精确匹配。
                // 只有权威匹配才允许在 Phase C 改写 domain/range；部分匹配(单向端点/列名巧合)视为不同关系。
                boolean bestAuthoritative = false;
                for (int j = 0; j < dbRelFeatures.size(); j++) {
                    if (matchedDbRelIds.contains(dbRelFeatures.get(j).relId)) continue;
                    DbRelFeatures dbF = dbRelFeatures.get(j);
                    // COLUMN_MATCH（列名匹配）关系同样参与匹配，但只有达到全端点(domain+range)
                    // 精确匹配时才会被下方 bestAuthoritative 门控放行为权威合并。其 semanticLabel
                    // 是 "COL_MATCH_<列>" 占位符，永远无法触发语义精确匹配，因此这是它唯一能成为
                    // 权威的路径，避免了仅靠列名巧合的单向/模糊匹配污染 domain/range。
                    int score = 0;
                    boolean semanticExact = false;
                    boolean domainRangeFull = false;

                    // 维度1: semanticLabel 精确匹配 (权重100)
                    if (dbF.semanticLabel != null && !dbF.semanticLabel.isBlank()) {
                        if (dbF.semanticLabel.equals(opIriLocal) ||
                                (opLabel != null && opLabel.equalsIgnoreCase(dbF.semanticLabel))) {
                            score += 100;
                            semanticExact = true;
                        }
                    }

                    // 维度2: domain+range 表名匹配 (权重80)
                    if (dbF.fromClassIri != null && dbF.toClassIri != null
                            && opDomainIri != null && opRangeIri != null) {
                        boolean domainMatch = opDomainIri.equals(dbF.fromClassIri)
                                || opDomainIri.equalsIgnoreCase(dbF.fromClassIri);
                        boolean rangeMatch = opRangeIri.equals(dbF.toClassIri)
                                || opRangeIri.equalsIgnoreCase(dbF.toClassIri);
                        if (domainMatch && rangeMatch) {
                            score += 80;
                            domainRangeFull = true;
                        } else if (domainMatch || rangeMatch) {
                            score += 40; // 单向匹配
                        }
                    }

                    // 维度3: FK 列名推导匹配 (权重60)
                    if (opIriLocal != null && dbF.fkDerivedNames != null) {
                        for (String fkName : dbF.fkDerivedNames) {
                            if (opIriLocal.equalsIgnoreCase(fkName)) {
                                score += 60;
                                break;
                            }
                            // 部分匹配: opIri中包含fkName的关键词
                            if (fkName.length() > 4 && opIriLocal.toLowerCase().contains(fkName.toLowerCase())) {
                                score += 40;
                                break;
                            }
                        }
                    }

                    // 维度4: label 关键词匹配 (权重30)
                    if (opLabel != null && !opLabel.isBlank()) {
                        String lowerLabel = opLabel.toLowerCase();
                        if (dbF.fromTable != null && lowerLabel.contains(dbF.fromTable.toLowerCase())) {
                            score += 15;
                        }
                        if (dbF.toTable != null && lowerLabel.contains(dbF.toTable.toLowerCase())) {
                            score += 15;
                        }
                    }

                    // 维度5: 单词级模糊匹配 — MD类名 vs DB表名中的共同关键词 (权重50)
                    // 解决 MD类名(DistributionTransformerResource) 与 DB表名(t_psr_ds_transformer)
                    // 因命名约定不同而完全无法匹配的问题
                    String fkColsStr = (dbF.fromColumns != null ? String.join("_", dbF.fromColumns) : "")
                            + "_" + (dbF.toColumns != null ? String.join("_", dbF.toColumns) : "");
                    java.util.Set<String> mdWords = extractMeaningfulWords(opDomainIri, opRangeIri, opLabel);
                    java.util.Set<String> dbTableWords = extractMeaningfulWords(
                            dbF.fromTable, dbF.toTable, dbF.semanticLabel, fkColsStr);
                    if (!mdWords.isEmpty() && !dbTableWords.isEmpty()) {
                        int commonWords = 0;
                        for (String mw : mdWords) {
                            if (dbTableWords.contains(mw)) {
                                commonWords++;
                            }
                        }
                        if (commonWords >= 2) {
                            score += 50; // 两个以上共同单词 → 强信号
                        } else if (commonWords == 1) {
                            score += 30; // 单个共同单词 → 中等信号
                        }
                    }

                    if (score > bestScore) {
                        bestScore = score;
                        bestJ = j;
                        bestAuthoritative = semanticExact || domainRangeFull;
                    }
                }

                // 记录最佳分数供Phase E使用
                mdBestScores.put(i, bestScore);

                // 仅权威匹配（全端点或语义名精确）才进入 Phase C 合并仲裁改写 domain/range。
                // 部分匹配(即使分数≥60)不合并：保留 MD 原始 domain/range，
                // 交由 Phase D 补全真实外键、Phase E 降级处理，避免 IRI/domain 失配与假外键污染。
                if (bestAuthoritative && bestScore >= 60 && bestJ >= 0) {
                    matchPairs.put(i, bestJ);
                    matchedMdIndices.add(i);
                    matchedDbRelIds.add(dbRelFeatures.get(bestJ).relId);
                }
            }

            // === Phase C: 执行合并仲裁 ===
            for (var entry : matchPairs.entrySet()) {
                int mdIdx = entry.getKey();
                DbRelFeatures dbF = dbRelFeatures.get(entry.getValue());
                Map<String, Object> op = objectProperties.get(mdIdx);

                // IRI: MD语义名优先，DB semanticLabel 作为 altLabel
                String mdIriLocal = extractLocalName(safeString(op.get("iri")));
                if (mdIriLocal == null || mdIriLocal.isBlank()) {
                    // MD无IRI → 用DB semanticLabel或FK推导(has*优先)；跳过 "FK_<列名>" 占位符
                    String newIri = (dbF.semanticLabel != null && !dbF.semanticLabel.startsWith("FK_")
                            && !dbF.semanticLabel.startsWith("COL_MATCH_"))
                            ? dbF.semanticLabel : null;
                    if (newIri == null || newIri.isBlank()) {
                        if (!dbF.fkDerivedNames.isEmpty()) {
                            String preferred = null;
                            for (String name : dbF.fkDerivedNames) {
                                if (name.startsWith("has") && name.length() > 3) {
                                    preferred = name;
                                    break;
                                }
                            }
                            newIri = preferred != null ? preferred : dbF.fkDerivedNames.iterator().next();
                        }
                    }
                    if (newIri != null && !newIri.isBlank()) {
                        op.put("iri", ":" + newIri);
                    }
                }
                // DB semanticLabel 追加为 altLabel（跳过 "FK_<列名>" 占位符）
                if (dbF.semanticLabel != null && !dbF.semanticLabel.isBlank()
                        && !dbF.semanticLabel.startsWith("FK_")
                        && !dbF.semanticLabel.startsWith("COL_MATCH_")
                        && !dbF.semanticLabel.equals(mdIriLocal)) {
                    String existingAlt = safeString(op.get("altLabel"));
                    if (existingAlt == null || !existingAlt.contains(dbF.semanticLabel)) {
                        op.put("altLabel", (existingAlt != null && !existingAlt.isBlank() ? existingAlt + ", " : "")
                                + dbF.semanticLabel);
                    }
                }

                // domain/range: DB为权威来源（外键是结构性铁证）
                if (dbF.fromClassIri != null) {
                    op.put("domain", ":" + dbF.fromClassIri);
                }
                if (dbF.toClassIri != null) {
                    op.put("range", ":" + dbF.toClassIri);
                }

                // cardinality: DB relationshipType
                if (dbF.rel.getRelationshipType() != null) {
                    op.put("cardinality", dbF.rel.getRelationshipType().name());
                }

                // FK溯源描述合并
                String existingDesc = safeString(op.get("description"));
                String fkTrace = "[DB外键: " + dbF.fromTable + "." + dbF.fromColumns
                        + " → " + dbF.toTable + "." + dbF.toColumns
                        + " | " + (dbF.rel.getDiscoveryMethod() != null ? dbF.rel.getDiscoveryMethod().name() : "MANUAL")
                        + " | 置信度" + String.format("%.2f", dbF.rel.getConfidence() != null ? dbF.rel.getConfidence() : 0.0) + "]";
                if (existingDesc == null || !existingDesc.contains("[DB外键:")) {
                    op.put("description", (existingDesc != null && !existingDesc.isBlank() ? existingDesc + " " : "") + fkTrace);
                }
                // ★ 追加「列名匹配: left_col = right_col」关联键（代码从 DB 外键列生成，不依赖 LLM 推断）
                String matchKeys = buildMatchKeyString(dbF.fromColumns, dbF.toColumns);
                if (matchKeys != null) {
                    String curDesc = safeString(op.get("description"));
                    if (curDesc == null || !curDesc.contains("列名匹配")) {
                        op.put("description", (curDesc != null && !curDesc.isBlank() ? curDesc + " " : "") + "列名匹配: " + matchKeys);
                    }
                }

                // confidence: DB发现方法决定
                if (dbF.rel.getDiscoveryMethod() != null) {
                    switch (dbF.rel.getDiscoveryMethod()) {
                        case FOREIGN_KEY -> op.put("confidence", "0.95");
                        case LLM_SEMANTIC -> op.put("confidence", "0.85");
                        case COLUMN_MATCH -> op.put("confidence", "0.65");
                        default -> op.put("confidence", String.valueOf(dbF.rel.getConfidence()));
                    }
                }

                objPropMerged++;
            }

            // === Phase D: 补全缺失的 DB 关系 ===
            for (DbRelFeatures dbF : dbRelFeatures) {
                if (matchedDbRelIds.contains(dbF.relId)) continue;

                boolean shouldGenerate = false;
                if (dbF.rel.getDiscoveryMethod() == DiscoveryMethod.FOREIGN_KEY) {
                    shouldGenerate = true; // FOREIGN_KEY 强制生成
                } else if (dbF.rel.getDiscoveryMethod() == DiscoveryMethod.LLM_SEMANTIC
                        && dbF.rel.getConfidence() != null && dbF.rel.getConfidence() >= 0.8) {
                    shouldGenerate = true;
                } else if (dbF.rel.getDiscoveryMethod() == DiscoveryMethod.COLUMN_MATCH
                        && dbF.rel.getConfidence() != null && dbF.rel.getConfidence() >= 0.7) {
                    // 列名匹配关系同样生成（多表关系融合的核心来源）；
                    // 用户已通过发现/确认流程采纳，置信度由列名匹配器钳位在 [0.7, 0.85]。
                    shouldGenerate = true;
                } else if (dbF.rel.getDiscoveryMethod() == DiscoveryMethod.MANUAL) {
                    // 手动创建/确认的关系同样生成：用户显式指定的表间关系本就是融合目标，
                    // 且 discovery_method 的默认值即 MANUAL（YAML 无字段/非法值也会落在这里），
                    // 不能因为非自动发现就把显式关系排除掉。
                    shouldGenerate = true;
                }

                if (!shouldGenerate) continue;

                Map<String, Object> newOp = new java.util.LinkedHashMap<>();
                // IRI: semanticLabel(非占位符) > FK推导(has*优先) > 语义化命名(主干Has主干)
                // 外键发现器的 semanticLabel 是 "FK_<列名>" 占位符，非语义名，跳过改用列名推导
                String semanticLabel = (dbF.semanticLabel != null && !dbF.semanticLabel.startsWith("FK_")
                        && !dbF.semanticLabel.startsWith("COL_MATCH_"))
                        ? dbF.semanticLabel : null;
                String iriName = semanticLabel;
                if (iriName == null || iriName.isBlank()) {
                    // 仅 FOREIGN_KEY 有真实外键列，可用「列名推导」命名（department_id → hasDepartment）。
                    // COLUMN_MATCH / MANUAL 无真实外键，列名只是巧合相同，用它推导会撞名
                    // （如所有关系都命中 zone_no → 全部 hasZone），必须回退「主干Has主干」语义命名保证 IRI 唯一。
                    boolean isFk = dbF.rel.getDiscoveryMethod() == DiscoveryMethod.FOREIGN_KEY;
                    if (isFk && !dbF.fkDerivedNames.isEmpty()) {
                        // 优先选择 has* 模式（如 hasAst 优于裸列名 ast）
                        String preferred = null;
                        for (String name : dbF.fkDerivedNames) {
                            if (name.startsWith("has") && name.length() > 3) {
                                preferred = name;
                                break;
                            }
                        }
                        iriName = preferred != null ? preferred : dbF.fkDerivedNames.iterator().next();
                    } else {
                        // 语义化命名：表名主干 + Has + 目标主干（t_current→t_energy ⇒ currentHasEnergy）。
                        // 融合后这些关系连接的是概念子类而非表类，沿用表名拼接（TCurrentToTEnergy）会丢失语义。
                        String fromStem = stripTablePrefix(dbF.fromTable);
                        String toStem = stripTablePrefix(dbF.toTable);
                        if (fromStem == null || toStem == null) {
                            iriName = snakeToPascalCase(dbF.fromTable) + "To" + snakeToPascalCase(dbF.toTable);
                        } else {
                            iriName = fromStem + "Has" + snakeToPascalCase(toStem);
                        }
                    }
                }
                newOp.put("iri", ":" + iriName);
                newOp.put("label", semanticLabel != null ? semanticLabel : iriName);
                if (dbF.fromClassIri != null) {
                    newOp.put("domain", ":" + dbF.fromClassIri);
                } else {
                    log.warn("[对象属性补全] 关系 {}→{} 的 from_table 无法映射到类IRI，对象属性 :{} 缺 domain",
                            dbF.fromTable, dbF.toTable, iriName);
                }
                if (dbF.toClassIri != null) {
                    newOp.put("range", ":" + dbF.toClassIri);
                } else {
                    log.warn("[对象属性补全] 关系 {}→{} 的 to_table 无法映射到类IRI，对象属性 :{} 缺 range",
                            dbF.fromTable, dbF.toTable, iriName);
                }
                if (dbF.rel.getRelationshipType() != null) newOp.put("cardinality", dbF.rel.getRelationshipType().name());
                String matchKeys = buildMatchKeyString(dbF.fromColumns, dbF.toColumns);
                newOp.put("description", "[自动补全|DB外键: " + dbF.fromTable + "." + dbF.fromColumns
                        + " → " + dbF.toTable + "." + dbF.toColumns
                        + " | " + (dbF.rel.getDiscoveryMethod() != null ? dbF.rel.getDiscoveryMethod().name() : "MANUAL")
                        + " | 置信度" + String.format("%.2f", dbF.rel.getConfidence() != null ? dbF.rel.getConfidence() : 0.0) + "]"
                        + (matchKeys != null ? " 列名匹配: " + matchKeys : ""));
                if (dbF.rel.getDiscoveryMethod() != null) {
                    switch (dbF.rel.getDiscoveryMethod()) {
                        case FOREIGN_KEY -> newOp.put("confidence", "0.95");
                        case LLM_SEMANTIC -> newOp.put("confidence", "0.85");
                        default -> newOp.put("confidence", String.valueOf(dbF.rel.getConfidence()));
                    }
                }
                objectProperties.add(newOp);
                objPropAdded++;
                log.info("对象属性自动补全: {} → {} (关系: {}→{}, 方法: {})",
                        iriName, newOp.get("description"),
                        dbF.fromTable, dbF.toTable, dbF.rel.getDiscoveryMethod());
            }

            // === Phase E: 降级未匹配的 MD 属性（基于最佳匹配分数细粒度处理）===
            for (int i = 0; i < objectProperties.size(); i++) {
                if (matchedMdIndices.contains(i)) continue;
                Map<String, Object> op = objectProperties.get(i);
                // 检查是否是我们刚自动生成的
                String desc = safeString(op.get("description"));
                if (desc != null && desc.contains("[DB外键:")) continue;
                if (desc != null && desc.contains("[自动补全|DB外键:")) continue;

                int bestScore = mdBestScores.getOrDefault(i, 0);
                String existingConf = safeString(op.get("confidence"));

                if (bestScore >= 40) {
                    // 有部分匹配证据但不够确定 → 低置信度
                    if (existingConf == null || existingConf.isBlank()) {
                        op.put("confidence", "0.45");
                    }
                    if (desc == null || !desc.contains("[部分匹配DB关系")) {
                        op.put("description", (desc != null && !desc.isBlank() ? desc + " " : "")
                                + "[部分匹配DB关系|分数=" + bestScore + "]");
                    }
                    objPropDegraded++;
                } else if (bestScore >= 20) {
                    // 弱信号 → 中等置信度，标注 DB 证据弱
                    if (existingConf == null || existingConf.isBlank()) {
                        op.put("confidence", "0.55");
                    }
                    if (desc == null || !desc.contains("[MD语义关系|DB证据弱")) {
                        op.put("description", (desc != null && !desc.isBlank() ? desc + " " : "")
                                + "[MD语义关系|DB证据弱|分数=" + bestScore + "]");
                    }
                    objPropDegraded++;
                } else {
                    // 无匹配（bestScore < 20 或 =0）：MD类名与DB表名完全不同 →
                    // 保留MD原始置信度，仅标注为未匹配
                    if (desc == null || !desc.contains("[MD语义关系|DB表名不匹配")) {
                        op.put("description", (desc != null && !desc.isBlank() ? desc + " " : "")
                                + "[MD语义关系|DB表名不匹配]");
                    }
                    // 不修改 confidence，保持 MD 原始值（或默认 0.65）
                    if (existingConf == null || existingConf.isBlank()) {
                        op.put("confidence", "0.65");
                    }
                    objPropDegraded++;
                }
            }

            // === Phase F: 对象属性 domain/range 完整性兜底 ===
            // 无论对象属性来自 LLM 还是 Phase D 自动补全，最终都必须有 domain 和 range；
            // 否则 TTL 会生成裸声明 `:prop a owl:ObjectProperty ;`，实例化 Step2 自动映射
            // 会漏掉这些对象属性（实例化只对 domain/range 齐全的对象属性生成映射关系）。
            int endpointFixed = 0;
            for (Map<String, Object> op : objectProperties) {
                String opIri = safeString(op.get("iri"));
                String opIriLocal = extractLocalName(opIri);
                String curDomain = safeString(op.get("domain"));
                String curRange = safeString(op.get("range"));
                boolean domainBlank = curDomain == null || curDomain.isBlank();
                boolean rangeBlank = curRange == null || curRange.isBlank();
                if (!domainBlank && !rangeBlank) continue;

                // 尝试按 semanticLabel / label 从 DB 关系回填缺失的端点
                DbRelFeatures hit = null;
                String opLabel = safeString(op.get("label"));
                for (DbRelFeatures dbF : dbRelFeatures) {
                    if (dbF.semanticLabel != null && !dbF.semanticLabel.isBlank()
                            && ((opIriLocal != null && dbF.semanticLabel.equalsIgnoreCase(opIriLocal))
                                || (opLabel != null && dbF.semanticLabel.equalsIgnoreCase(opLabel)))) {
                        hit = dbF;
                        break;
                    }
                }
                if (hit != null) {
                    if (domainBlank && hit.fromClassIri != null) {
                        op.put("domain", ":" + hit.fromClassIri);
                        domainBlank = false;
                        endpointFixed++;
                    }
                    if (rangeBlank && hit.toClassIri != null) {
                        op.put("range", ":" + hit.toClassIri);
                        rangeBlank = false;
                        endpointFixed++;
                    }
                }
                if (domainBlank || rangeBlank) {
                    log.warn("[对象属性端点兜底] 对象属性 :{} 缺 {}，无法从DB关系回填，Step2自动映射可能遗漏",
                            opIriLocal,
                            domainBlank && rangeBlank ? "domain与range" : (domainBlank ? "domain" : "range"));
                }
            }
            if (endpointFixed > 0) {
                log.info("[对象属性端点兜底] 回填 {} 处缺失的 domain/range", endpointFixed);
            }
        } catch (Exception e) {
            log.warn("对象属性领域合并纠偏失败: {}", e.getMessage());
        }

        log.info("领域IRI纠偏完成: domainId={}, 数据属性修正={}, 未匹配={}, 数据属性补全={}, 对象属性合并={}, 新增={}, 降级={}",
                domainId, fixedCount, warnCount, dataPropsAdded, objPropMerged, objPropAdded, objPropDegraded);

        // 6. 类对齐（LLM对齐）：解析 LLM 输出的 alignments，落表为 classAlignments
        //    （概念类 IRI ↔ 表类 IRI），供 TTL 生成 owl:equivalentClass/rdfs:subClassOf 桥接，
        //    把 MD 概念层与 DB 表结构层连通为一个图，消除两张割裂的孤岛。
        resolveClassAlignments(result, tableNameToClassIri);
        // 7. 确定性兜底：LLM 未输出 alignments（或未覆盖全部表类）时，
        //    在「对象类层级」补齐融合——量测类表等价于 Measurement 的语义子类（电流量测/电压量测/…），
        //    事件表等价于既有 AnomalyEvent，消除 MD 概念层与 DB 表结构层的割裂（不再用 subClassOf 松散桥接）。
        applyDeterministicClassAlignments(result);
        // 8. 属性对齐（档位1）：类真合并后，把「MD 概念数据属性」与「DB 列数据属性」用 owl:equivalentProperty 桥接，
        //    消除概念层与表结构层之间残留的属性孤岛（同一业务属性、两个 IRI）。对象属性（关系层）已由 Phase B/C/D 真合并。
        alignPropertiesToConcept(result);

        // ★ 禁止对象属性 IRI 出现中文：LLM 可能给对象属性起中文局部名（如 :供应商），
        //    统一替换为确定性英文 IRI，中文语义保留到 label。
        int sanitizedObjProps = sanitizeObjectPropertyIris(result);
        if (sanitizedObjProps > 0) {
            log.info("[对象属性IRI去中文] 领域纠偏阶段共修正 {} 个含中文的对象属性 IRI", sanitizedObjProps);
        }

        return result;
    }

    /**
     * 禁止对象属性 IRI 出现中文：将含中文（Han 脚本）的 IRI 局部名替换为确定性英文名，
     * 中文语义保留到 rdfs:label。对象属性 IRI 必须是 ASCII 标识符，否则 TTL 解析、
     * 实例化 Step2 自动映射、SWRL 规则匹配都会因中文 IRI 而失效。
     *
     * <p>命名优先级：has+Range（对象属性语义=指向 range 类）＞ domainHasRange（两端齐全时）
     * ＞ ObjectProperty_N（兜底，保证唯一）。label 为空时回填中文原名。</p>
     */
    @SuppressWarnings("unchecked")
    private int sanitizeObjectPropertyIris(Map<String, Object> result) {
        Object raw = result.get("objectProperties");
        if (!(raw instanceof java.util.List)) return 0;
        java.util.List<Map<String, Object>> objProps = (java.util.List<Map<String, Object>>) raw;
        if (objProps.isEmpty()) return 0;

        // 现有局部名集合（normKey），用于避免替换后重名
        java.util.Set<String> usedLocals = new java.util.LinkedHashSet<>();
        for (Map<String, Object> op : objProps) {
            String local = extractLocalName(safeString(op.get("iri")));
            if (local != null && !local.isBlank()) usedLocals.add(normKey(local));
        }

        // 中文局部名 → 英文局部名。同一中文 IRI 的多条声明（跨 domain/range 复用）必须映射到同一个英文名，
        // 否则会把「同一对象属性」拆成多个 IRI，破坏 generateTtlFromExtraction 的按 IRI 合并（unionOf）语义。
        java.util.Map<String, String> renames = new java.util.LinkedHashMap<>();
        int fixed = 0;
        int counter = 1;
        for (Map<String, Object> op : objProps) {
            String iri = safeString(op.get("iri"));
            if (iri == null || iri.isBlank()) continue;
            String local = extractLocalName(iri);
            if (local == null || local.isBlank() || !containsChinese(local)) continue;

            String replacement = renames.get(local);
            if (replacement == null) {
                String domainPascal = pascalizeToken(extractLocalName(safeString(op.get("domain"))));
                String rangePascal = pascalizeToken(extractLocalName(safeString(op.get("range"))));

                // 1) has + Range（对象属性语义：指向 range 类）
                if (rangePascal != null && !rangePascal.isBlank()) {
                    String cand = "has" + rangePascal;
                    if (!usedLocals.contains(normKey(cand))) replacement = cand;
                }
                // 2) domainHasRange（两端齐全时）
                if (replacement == null && domainPascal != null && !domainPascal.isBlank()
                        && rangePascal != null && !rangePascal.isBlank()) {
                    String cand = domainPascal + "Has" + rangePascal;
                    if (!usedLocals.contains(normKey(cand))) replacement = cand;
                }
                // 3) 兜底 ObjectProperty_N（保证唯一）
                if (replacement == null) {
                    while (usedLocals.contains(normKey("ObjectProperty_" + counter))) counter++;
                    replacement = "ObjectProperty_" + counter;
                    counter++;
                }
                usedLocals.add(normKey(replacement));
                renames.put(local, replacement);
            }

            op.put("iri", ":" + replacement);
            String label = safeString(op.get("label"));
            if (label == null || label.isBlank()) {
                op.put("label", local);
            }
            log.info("[对象属性IRI去中文] :{} → :{}", local, replacement);
            fixed++;
        }

        // ★ 同步重命名个体中的对象属性引用，避免声明改名后个体引用悬空（且残留中文）
        if (!renames.isEmpty()) {
            Object indRaw = result.get("individuals");
            if (indRaw instanceof java.util.List) {
                for (Object indObj : (java.util.List<?>) indRaw) {
                    if (!(indObj instanceof java.util.Map)) continue;
                    java.util.Map<?, ?> ind = (java.util.Map<?, ?>) indObj;
                    Object objPropsRaw = ind.get("objectProperties");
                    if (!(objPropsRaw instanceof java.util.Map)) continue;
                    java.util.Map<Object, Object> newObjProps = new java.util.LinkedHashMap<>();
                    boolean changed = false;
                    for (java.util.Map.Entry<?, ?> e : ((java.util.Map<?, ?>) objPropsRaw).entrySet()) {
                        String keyLocal = extractLocalName(safeString(e.getKey()));
                        String renamed = keyLocal != null ? renames.get(keyLocal) : null;
                        if (renamed != null) {
                            newObjProps.put(":" + renamed, e.getValue());
                            changed = true;
                        } else {
                            newObjProps.put(e.getKey(), e.getValue());
                        }
                    }
                    if (changed) {
                        ((java.util.Map) ind).put("objectProperties", newObjProps);
                    }
                }
            }
            // ★ rules / shacl / axioms 中对该对象属性的引用同步改写，避免声明改名后引用悬空
            Object rulesRaw = result.get("rules");
            if (rulesRaw instanceof java.util.List) {
                for (Object rObj : (java.util.List<?>) rulesRaw) {
                    if (!(rObj instanceof java.util.Map)) continue;
                    java.util.Map<?, ?> r = (java.util.Map<?, ?>) rObj;
                    Object swrl = r.get("swrlRule");
                    if (swrl != null) {
                        ((java.util.Map) r).put("swrlRule", rewriteIriRefs(swrl.toString(), renames));
                    }
                }
            }
            Object shaclRaw = result.get("shaclConstraints");
            if (shaclRaw instanceof java.util.List) {
                for (Object cObj : (java.util.List<?>) shaclRaw) {
                    if (!(cObj instanceof java.util.Map)) continue;
                    java.util.Map<?, ?> c = (java.util.Map<?, ?>) cObj;
                    Object path = c.get("path");
                    if (path != null) {
                        ((java.util.Map) c).put("path", rewriteIriRefs(path.toString(), renames));
                    }
                }
            }
            Object axiomsRaw = result.get("axioms");
            if (axiomsRaw instanceof java.util.List) {
                java.util.List<Object> rewritten = new java.util.ArrayList<>();
                for (Object a : (java.util.List<?>) axiomsRaw) {
                    String ax = safeString(a);
                    rewritten.add(ax == null ? a : rewriteIriRefs(ax, renames));
                }
                result.put("axioms", rewritten);
            }
        }

        return fixed;
    }

    /** 判断字符串是否含中文（Han 脚本）字符 */
    private boolean containsChinese(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) return true;
        }
        return false;
    }

    /** 提取 token 的 ASCII 字母数字并转 PascalCase（去下划线/空格，丢弃中文等非 ASCII 字符） */
    private String pascalizeToken(String s) {
        if (s == null || s.isBlank()) return null;
        StringBuilder sb = new StringBuilder();
        boolean upperNext = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '_' || c == '-' || Character.isWhitespace(c)) {
                upperNext = true;
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                if (upperNext) { sb.append(Character.toUpperCase(c)); upperNext = false; }
                else sb.append(c);
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /**
     * 类对齐（LLM对齐）：解析 LLM 输出的 alignments（概念类 IRI ↔ 表名），
     * 落表为 classAlignments（概念类 IRI ↔ 表类 IRI），供 TTL 生成 owl:equivalentClass/rdfs:subClassOf 桥接。
     * relation: equivalentClass → 概念类 ≡ 表类；subClassOf → 表类 ⊑ 概念类（表是概念的子类型/物理存储）。
     */
    private int resolveClassAlignments(Map<String, Object> result, java.util.Map<String, String> tableNameToClassIri) {
        Object raw = result.get("alignments");
        if (!(raw instanceof java.util.List)) return 0;
        // ★ 收集「表类」局部名集合（label 形如 t_xxx 或 description 含「数据库表」）。
        //    对象类层级融合后，量测/事件表已并入概念类（:CurrentMeasurement / :AnomalyEvent 等），
        //    不再存在独立的表类；此处用于跳过「概念类 ↔ 概念类」的伪对齐（表已融合，无独立表类可桥接）。
        java.util.Set<String> tableClassLocals = new java.util.HashSet<>();
        Object classesObj = result.get("classes");
        if (classesObj instanceof java.util.List) {
            for (Object co : (java.util.List<?>) classesObj) {
                if (!(co instanceof java.util.Map)) continue;
                java.util.Map<?, ?> c = (java.util.Map<?, ?>) co;
                String cl = extractLocalName(safeString(c.get("iri")));
                if (cl == null || cl.isBlank()) continue;
                String lbl = safeString(c.get("label"));
                String dsc = safeString(c.get("description"));
                if (lbl.matches("(?i)^(t|tbl|table)_\\w+$") || dsc.contains("数据库表")) {
                    tableClassLocals.add(cl);
                }
            }
        }
        java.util.List<Map<String, Object>> resolved = new java.util.ArrayList<>();
        for (Object item : (java.util.List<?>) raw) {
            if (!(item instanceof java.util.Map)) continue;
            java.util.Map<?, ?> a = (java.util.Map<?, ?>) item;
            String classIri = safeString(a.get("classIri"));
            String tableName = safeString(a.get("tableName"));
            String relation = safeString(a.get("relation"));
            if (classIri.isBlank() || tableName.isBlank()) continue;
            // 概念类 IRI 归一化为 :Name
            String conceptLocal = extractLocalName(classIri);
            if (conceptLocal == null || conceptLocal.isBlank()) continue;
            String conceptIri = ":" + conceptLocal;
            // 表名 → 表类 IRI（优先用已构建的映射，兜底 PascalCase）
            String tableClass = tableNameToClassIri.get(tableName.toLowerCase());
            if (tableClass == null || tableClass.isBlank()) {
                tableClass = snakeToPascalCase(tableName);
            }
            if (tableClass == null || tableClass.isBlank()) continue;
            // ★ 跳过非表类对齐：表已融合为概念类（映射到 :CurrentMeasurement/:AnomalyEvent 等），
            //    无需（且不应）再产出 owl:equivalentClass/subClassOf 桥接，避免概念类之间被错误等价/归并。
            if (!tableClassLocals.contains(tableClass)) continue;
            String tableClassIri = ":" + tableClass;
            // 跳过自对齐（模式B下概念类即表类本身，无桥接意义）
            if (conceptIri.equals(tableClassIri)) continue;
            String rel = "subClassOf".equalsIgnoreCase(relation) ? "subClassOf" : "equivalentClass";
            // 去重（同一 概念类↔表类 对 + relation 只保留一次）
            boolean dup = resolved.stream().anyMatch(r ->
                    conceptIri.equals(r.get("conceptIri"))
                            && tableClassIri.equals(r.get("tableClassIri"))
                            && rel.equals(r.get("relation")));
            if (dup) continue;
            Map<String, Object> r = new java.util.LinkedHashMap<>();
            r.put("conceptIri", conceptIri);
            r.put("tableClassIri", tableClassIri);
            r.put("relation", rel);
            resolved.add(r);
        }
        result.put("classAlignments", resolved);
        if (!resolved.isEmpty()) {
            log.info("类对齐解析完成: {} 条 (LLM alignments → owl:equivalentClass/rdfs:subClassOf 桥接)", resolved.size());
        }
        return resolved.size();
    }

    /**
     * 由 classAlignments 生成 TTL 桥接三元组（概念类 ↔ 表类）。
     * equivalentClass → :概念类 owl:equivalentClass :表类 .
     * subClassOf       → :表类 rdfs:subClassOf :概念类 .
     */
    private String buildClassAlignmentTriples(Map<String, Object> data) {
        @SuppressWarnings("unchecked")
        List<Map<String, String>> classAlignments = (List<Map<String, String>>) data.get("classAlignments");
        if (classAlignments == null || classAlignments.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map<String, String> al : classAlignments) {
            String conceptIri = safeString(((java.util.Map<?, ?>) al).get("conceptIri"));
            String tableClassIri = safeString(((java.util.Map<?, ?>) al).get("tableClassIri"));
            String relation = safeString(((java.util.Map<?, ?>) al).get("relation"));
            if (conceptIri.isBlank() || tableClassIri.isBlank()) continue;
            if ("subClassOf".equals(relation)) {
                sb.append(tableClassIri).append(" rdfs:subClassOf ").append(conceptIri).append(" .\n");
            } else {
                sb.append(conceptIri).append(" owl:equivalentClass ").append(tableClassIri).append(" .\n");
            }
        }
        return sb.toString();
    }

    /**
     * 档位1（属性对齐）：类真合并（档位2）之后，把「MD 概念数据属性」与「DB 列数据属性」用
     * owl:equivalentProperty 桥接，消除概念层与表结构层之间残留的属性孤岛（同一业务属性、两个 IRI）。
     *
     * <p>匹配保守：仅当概念属性 IRI 局部名（规范化后）等于 DB 列名、且两者 IRI 不同时才桥接，
     * 避免把语义无关的属性误判为等价。对象属性（关系层）已由 Phase B/C/D 在 domain/range 层面真合并，此处不重复桥接。</p>
     */
    @SuppressWarnings("unchecked")
    private int alignPropertiesToConcept(Map<String, Object> result) {
        List<Map<String, Object>> dataProps =
                (List<Map<String, Object>>) result.get("dataProperties");
        if (dataProps == null || dataProps.isEmpty()) return 0;

        // 按 domain 分组：概念数据属性（无 DB 列标记） vs DB 列数据属性（description 含 [DB列:/[自动补全|DB列:）
        java.util.Map<String, List<Map<String, Object>>> conceptByDomain = new java.util.LinkedHashMap<>();
        java.util.Map<String, List<Map<String, Object>>> columnByDomain = new java.util.LinkedHashMap<>();
        for (Map<String, Object> dp : dataProps) {
            String domLocal = extractLocalName(safeString(dp.get("domain")));
            if (domLocal == null || domLocal.isBlank()) continue;
            String colName = extractDbColumnName(safeString(dp.get("description")));
            if (colName != null) {
                columnByDomain.computeIfAbsent(domLocal, k -> new java.util.ArrayList<>()).add(dp);
            } else {
                conceptByDomain.computeIfAbsent(domLocal, k -> new java.util.ArrayList<>()).add(dp);
            }
        }
        if (columnByDomain.isEmpty()) return 0;

        java.util.List<Map<String, String>> alignments = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, List<Map<String, Object>>> e : columnByDomain.entrySet()) {
            String domLocal = e.getKey();
            List<Map<String, Object>> concepts = conceptByDomain.get(domLocal);
            if (concepts == null || concepts.isEmpty()) continue;
            // 概念属性 IRI 局部名（规范化）索引，用于按 DB 列名精确匹配
            java.util.Map<String, String> conceptKeyToIri = new java.util.HashMap<>();
            for (Map<String, Object> cp : concepts) {
                String cpLocal = extractLocalName(safeString(cp.get("iri")));
                if (cpLocal == null || cpLocal.isBlank()) continue;
                conceptKeyToIri.putIfAbsent(normKey(cpLocal), cpLocal);
            }
            for (Map<String, Object> tp : e.getValue()) {
                String tpLocal = extractLocalName(safeString(tp.get("iri")));
                if (tpLocal == null || tpLocal.isBlank()) continue;
                String colName = extractDbColumnName(safeString(tp.get("description")));
                if (colName == null) continue;
                String conceptLocal = conceptKeyToIri.get(normKey(colName));
                if (conceptLocal == null) continue;
                String conceptIri = ":" + conceptLocal;
                String tableIri = ":" + tpLocal;
                if (conceptIri.equals(tableIri)) continue; // 同一 IRI，已合并，无需桥接
                final String cIri = conceptIri;
                final String tIri = tableIri;
                boolean dup = alignments.stream().anyMatch(a ->
                        cIri.equals(a.get("conceptIri")) && tIri.equals(a.get("tableIri")));
                if (dup) continue;
                Map<String, String> al = new java.util.LinkedHashMap<>();
                al.put("conceptIri", conceptIri);
                al.put("tableIri", tableIri);
                al.put("relation", "equivalentProperty");
                alignments.add(al);
            }
        }
        result.put("propertyAlignments", alignments);
        if (!alignments.isEmpty()) {
            log.info("属性对齐(档位1): {} 条 owl:equivalentProperty 桥接（概念数据属性 ↔ DB列数据属性）", alignments.size());
        }
        return alignments.size();
    }

    /** 从数据属性 description 提取真实 DB 列名（[DB列: col(...) 或 [自动补全|DB列: table.col(...)）。 */
    private String extractDbColumnName(String desc) {
        if (desc == null || desc.isBlank()) return null;
        int idx = desc.indexOf("DB列:");
        if (idx < 0) return null;
        String rest = desc.substring(idx + "DB列:".length()).trim();
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '(' || c == ')' || c == ']' || c == '[' || c == ' ' || c == '|' || c == ',' || c == ';') {
                end = i;
                break;
            }
        }
        String col = rest.substring(0, end).trim();
        int dot = col.lastIndexOf('.');
        if (dot >= 0 && dot < col.length() - 1) {
            col = col.substring(dot + 1);
        }
        col = col.replaceAll("[()\\[\\]]", "").trim();
        return col.isBlank() ? null : col;
    }

    /**
     * 由 propertyAlignments 生成 TTL 桥接三元组（概念属性 ↔ DB列属性）。
     * equivalentProperty → :概念属性 owl:equivalentProperty :表属性 .
     */
    @SuppressWarnings("unchecked")
    private String buildPropertyAlignmentTriples(Map<String, Object> data) {
        List<Map<String, String>> propertyAlignments =
                (List<Map<String, String>>) data.get("propertyAlignments");
        if (propertyAlignments == null || propertyAlignments.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map<String, String> al : propertyAlignments) {
            String conceptIri = safeString(((java.util.Map<?, ?>) al).get("conceptIri"));
            String tableIri = safeString(((java.util.Map<?, ?>) al).get("tableIri"));
            if (conceptIri.isBlank() || tableIri.isBlank()) continue;
            sb.append(conceptIri).append(" owl:equivalentProperty ").append(tableIri).append(" .\n");
        }
        return sb.toString();
    }

    /**
     * 类对齐确定性兜底：LLM 未输出 alignments（或未覆盖全部表类）时，
     * 从 classes 中识别表类（label 形如 t_xxx，或 description 含「数据库表」）与概念类，
     * 在「对象类层级」完成融合（不再用 rdfs:subClassOf 松散桥接）：
     *   1) 量测类表（电流/电压/电量/相位/线损/示数）不再 ⊑ 泛化的 Measurement，
     *      而是由后端自动新建 Measurement 的语义子类（电流量测/电压量测/…，⊑ Measurement）；
     *   2) 每张表类 owl:equivalentClass 其具体概念（量测子类或既有概念，如事件表 ≡ 异常事件）。
     * 从而让概念层与表结构层在对象类层级等价融合，消除仅靠 TBox subClassOf 造成的割裂。
     *
     * 仅当目标概念类在 classes 中确实存在（或可确定为量测子类且父类 Measurement 已存在）时才生效，
     * 避免臆造错误断言；已有（LLM 解析出的）classAlignments 中对应表类的旧桥接会被替换为细化等价。
     */
    @SuppressWarnings("unchecked")
    private void applyDeterministicClassAlignments(Map<String, Object> data) {
        java.util.List<Map<String, Object>> classes =
                (java.util.List<Map<String, Object>>) data.get("classes");
        if (classes == null || classes.isEmpty()) return;

        // 1) 识别表类与概念类
        java.util.Map<String, String> tableNameToLocal = new java.util.LinkedHashMap<>();
        java.util.Set<String> conceptLocals = new java.util.LinkedHashSet<>();
        for (Map<String, Object> cls : classes) {
            String local = extractLocalName(safeString(cls.get("iri")));
            if (local == null || local.isBlank()) continue;
            String label = safeString(cls.get("label"));
            String desc = safeString(cls.get("description"));
            boolean isTable = (label != null && label.matches("(?i)^(t|tbl|table)_\\w+$"))
                    || (desc != null && desc.contains("数据库表"));
            if (isTable) {
                String tableName = (label != null && !label.isBlank()) ? label : local;
                tableNameToLocal.put(tableName.toLowerCase(), local);
            } else {
                conceptLocals.add(local);
            }
        }
        // 无表类（纯 MD 概念层，或模式B表数据类即全图）→ 无需桥接，直接返回
        if (tableNameToLocal.isEmpty()) return;

        // 2) 读取已有 classAlignments（LLM alignments 可能已解析）
        java.util.List<Map<String, Object>> resolved = new java.util.ArrayList<>();
        Object existing = data.get("classAlignments");
        if (existing instanceof java.util.List) {
            for (Object o : (java.util.List<?>) existing) {
                if (o instanceof java.util.Map) {
                    resolved.add((Map<String, Object>) o);
                }
            }
        }

        // 3) 对象类层级融合：每张表类等价于其具体概念（量测子类或既有概念）
        boolean changed = false;
        for (java.util.Map.Entry<String, String> e : tableNameToLocal.entrySet()) {
            String tableLocal = e.getValue();
            String tableIri = ":" + tableLocal;
            String stem = stripTablePrefix(e.getKey());
            if (stem == null) continue;

            // 3a) 确定具体概念类（细化量测子类 / 既有概念 / 词元匹配兜底）
            String conceptLocal;
            String conceptLabel = null;
            boolean needSubclass = false;
            String[] refined = TABLE_STEM_TO_REFINED_CONCEPT.get(stem);
            if (refined != null) {
                conceptLocal = refined[0];
                conceptLabel = refined[1];
                needSubclass = (conceptLabel != null); // label 非空 → 需新建量测子类；空 → 既有概念
            } else {
                conceptLocal = matchConceptByToken(stem, conceptLocals);
            }
            if (conceptLocal == null || conceptLocal.equals(tableLocal)) continue;

            // 3b) 确保具体概念类已声明：量测子类缺失时新建（⊑ Measurement），既有概念缺失则跳过
            if (!conceptLocals.contains(conceptLocal)) {
                if (!needSubclass) continue; // 非量测子类且概念不存在 → 不臆造断言
                // 细化子类的父类 :Measurement 必须已存在，否则不臆造（避免引用悬空类）
                if (!conceptLocals.contains("Measurement")) continue;
                java.util.Map<String, Object> nc = new java.util.LinkedHashMap<>();
                nc.put("iri", ":" + conceptLocal);
                nc.put("label", conceptLabel);
                nc.put("description", "量测细化概念类（对象类层级融合，等价于对应数据表类）");
                nc.put("parentIri", ":Measurement");
                classes.add(nc);
                conceptLocals.add(conceptLocal);
                log.info("类对齐兜底(细化): 新建概念子类 :{} ⊑ :Measurement", conceptLocal);
            }

            // 3c) 移除该表类旧的 subClassOf/通用等价桥接，替换为细化等价
            java.util.Iterator<Map<String, Object>> it = resolved.iterator();
            while (it.hasNext()) {
                Map<String, Object> r = it.next();
                if (tableIri.equals(safeString(r.get("tableClassIri")))) {
                    it.remove();
                    changed = true;
                }
            }

            // 3d) 追加 equivalentClass 桥接（对象类层级融合）
            if (addAlignment(resolved, ":" + conceptLocal, tableIri, "equivalentClass")) {
                changed = true;
                log.info("类对齐兜底(对象类融合): :{} ≡ :{} (表名主干={})", tableLocal, conceptLocal, stem);
            }
        }
        if (changed) {
            data.put("classAlignments", resolved);
        }
    }

    /** 去重后追加一条类对齐（概念类↔表类 + relation），返回是否新增。 */
    private boolean addAlignment(java.util.List<Map<String, Object>> resolved,
                                 String conceptIri, String tableClassIri, String relation) {
        boolean dup = resolved.stream().anyMatch(r ->
                conceptIri.equals(safeString(r.get("conceptIri")))
                        && tableClassIri.equals(safeString(r.get("tableClassIri")))
                        && relation.equals(safeString(r.get("relation"))));
        if (dup) return false;
        java.util.Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("conceptIri", conceptIri);
        r.put("tableClassIri", tableClassIri);
        r.put("relation", relation);
        resolved.add(r);
        return true;
    }

    /** 去掉表名前缀（t_ / tbl_ / table_），返回小写主干用于概念映射。 */
    private String stripTablePrefix(String tableName) {
        if (tableName == null) return null;
        String s = tableName.trim().toLowerCase();
        s = s.replaceFirst("^(t|tbl|table)_", "");
        return s.isBlank() ? null : s;
    }

    /** 模式B下 LLM 以「表名主干 + 数据后缀」命名表数据类（如 t_current → :CurrentData）时的后缀集合。 */
    private static final java.util.Set<String> TABLE_DATA_SUFFIXES = new java.util.HashSet<>(
            java.util.Arrays.asList("data", "info", "record", "table", "entity", "detail", "doc", "meta"));

    /**
     * 解析类 description 里「参考来源：表结构定义'xxx'」的表名。
     * LLM 生成语义类名（:CustomerMeterReading）+ 中文描述 label，物理表名只写在 description 里，
     * 因此「表名→类IRI」的映射只能从这里读出，而非靠 iri/label 的字符串匹配（对语义名 vs 物理名必然全挂）。
     */
    private static final java.util.regex.Pattern TABLE_REF_PATTERN =
            java.util.regex.Pattern.compile("表结构定义\\s*['\"]([^'\"]+)['\"]");

    /**
     * 判断某本体类是否为指定表的「表数据类」（模式B：t_current ↔ :CurrentData 等）。
     * 仅当类局部名 = 表名主干 + 数据后缀（如 current + data = currentdata）时命中；
     * 刻意排除「主干等同」情形（如 t_substation ↔ :Substation），避免把模式A概念类误当表类合并、丢失桥接。
     */
    private boolean isTableDataClass(String tableName, String classLocal) {
        if (tableName == null || classLocal == null || classLocal.isBlank()) return false;
        String stem = stripTablePrefix(tableName);
        if (stem == null) return false;
        String stemKey = stem.replace("_", "").toLowerCase();
        if (stemKey.length() < 2) return false;
        String localKey = classLocal.replace("_", "").toLowerCase();
        if (!localKey.startsWith(stemKey)) return false;
        return TABLE_DATA_SUFFIXES.contains(localKey.substring(stemKey.length()));
    }

    /**
     * 判断 classLocal 是否为指定表的「表类」（可安全删除/真合并），而非概念类。
     * 表类判定信号（任一命中即视为表类）：
     *   1) 局部名 == PascalCase(表名)（兜底生成的 :TCurrent 等，保留 t_ 前缀）；
     *   2) 局部名 == 表名主干 + 数据后缀（LLM 模式B 的 :CurrentData 等）；
     *   3) label 形如 t_/tbl_/table_xxx，或 description 含「数据库表」。
     * 全部不命中（如 :Customer 这类同名概念类）→ 返回 false，调用方跳过真合并、交由桥接兜底。
     */
    private boolean isTableClassFor(String tableName, String classLocal,
                                    java.util.List<Map<String, Object>> classes) {
        if (classLocal == null || classLocal.isBlank()) return false;
        String pascal = snakeToPascalCase(tableName);
        if (pascal != null && normKey(classLocal).equals(normKey(pascal))) return true;
        if (isTableDataClass(tableName, classLocal)) return true;
        for (Map<String, Object> cls : classes) {
            String cl = extractLocalName(safeString(cls.get("iri")));
            if (cl == null || !normKey(cl).equals(normKey(classLocal))) continue;
            String lbl = safeString(cls.get("label"));
            String dsc = safeString(cls.get("description"));
            return (lbl != null && lbl.matches("(?i)^(t|tbl|table)_\\w+$"))
                    || (dsc != null && dsc.contains("数据库表"));
        }
        return false; // 未找到该类（可能已被前序迭代删除）→ 保守视为非表类，跳过
    }

    /** 词元包含匹配：表名主干是某概念类 IRI 局部名的子串（或反之）时返回该概念类局部名。 */
    private String matchConceptByToken(String stem, java.util.Set<String> conceptLocals) {
        if (stem == null || conceptLocals == null || conceptLocals.isEmpty()) return null;
        String stemKey = stem.replace("_", "").toLowerCase();
        if (stemKey.length() < 3) return null; // 过短主干不做模糊匹配，避免误配
        String best = null;
        for (String c : conceptLocals) {
            String cKey = c.replace("_", "").toLowerCase();
            if (cKey.contains(stemKey) || stemKey.contains(cKey)) {
                if (best == null || cKey.length() < best.length()) {
                    best = c; // 优先最短概念名（更精确），如 event → VoltageEvent 优于 AbnormalVoltageEvent
                }
            }
        }
        return best;
    }

    /**
     * 表名主干 → {细化概念类局部名, 中文标签}（对象类层级融合映射）。
     * 量测类表等价于 Measurement 的语义子类（label 非空 → 后端自动新建该子类并声明 ⊑ Measurement）；
     * 事件表直接等价于既有概念 AnomalyEvent（label 为空 → 不新建子类，仅当该概念已存在时生效）。
     */
    private static final java.util.Map<String, String[]> TABLE_STEM_TO_REFINED_CONCEPT =
            new java.util.LinkedHashMap<>();
    static {
        TABLE_STEM_TO_REFINED_CONCEPT.put("current",  new String[]{"CurrentMeasurement",  "电流量测"});
        TABLE_STEM_TO_REFINED_CONCEPT.put("voltage",  new String[]{"VoltageMeasurement",  "电压量测"});
        TABLE_STEM_TO_REFINED_CONCEPT.put("energy",   new String[]{"EnergyMeasurement",   "电能量测"});
        TABLE_STEM_TO_REFINED_CONCEPT.put("quantity", new String[]{"QuantityMeasurement", "电量量测"});
        TABLE_STEM_TO_REFINED_CONCEPT.put("xiangwei", new String[]{"XiangweiMeasurement", "相位量测"});
        TABLE_STEM_TO_REFINED_CONCEPT.put("lineloss", new String[]{"LineLossMeasurement", "线损量测"});
        TABLE_STEM_TO_REFINED_CONCEPT.put("event",    new String[]{"AnomalyEvent", null}); // 既有概念，无需新建子类
    }

    /** 从 IRI 中提取局部名（去掉命名空间前缀和尖括号） */
    private String extractLocalName(String iri) {
        if (iri == null || iri.isBlank()) return null;
        String cleaned = iri.replaceAll("^<\\s*|\\s*>$", "").trim();
        cleaned = cleaned.replaceAll("^[^:]*:", "");
        int hashIdx = cleaned.lastIndexOf('#');
        int slashIdx = cleaned.lastIndexOf('/');
        int startIdx = Math.max(hashIdx, slashIdx);
        return startIdx >= 0 ? cleaned.substring(startIdx + 1) : cleaned;
    }

    /**
     * 从父属性 IRI + domain/range 派生确定性的子属性 IRI（对象属性保留配对用）。
     * 子属性用默认命名空间（:）输出，与父属性的 prop:/: 指向同一 namespace（http://ontomind.org/ontology#）。
     */
    private String deriveSubPropertyIri(String parentIri, String domainIri, String rangeIri) {
        String p = extractLocalName(parentIri);
        String d = extractLocalName(domainIri);
        String r = extractLocalName(rangeIri);
        if (p == null || p.isBlank()) p = "prop";
        StringBuilder sb = new StringBuilder(":").append(p);
        if (d != null && !d.isBlank()) sb.append("_").append(d);
        if (r != null && !r.isBlank()) sb.append("_").append(r);
        return sb.toString();
    }

    /** snake_case → camelCase */
    private String snakeToCamelCase(String snake) {
        if (snake == null || snake.isBlank()) return snake;
        StringBuilder camel = new StringBuilder();
        boolean nextUpper = false;
        for (int i = 0; i < snake.length(); i++) {
            char c = snake.charAt(i);
            if (c == '_') {
                nextUpper = true;
            } else if (nextUpper) {
                camel.append(Character.toUpperCase(c));
                nextUpper = false;
            } else {
                camel.append(Character.toLowerCase(c));
            }
        }
        return camel.toString();
    }

    /** snake_case → PascalCase (用于表名→类名) */
    private String snakeToPascalCase(String snake) {
        String camel = snakeToCamelCase(snake);
        if (camel == null || camel.isEmpty()) return camel;
        return Character.toUpperCase(camel.charAt(0)) + camel.substring(1);
    }

    /** 规范化字符串用于表名/列名匹配：去下划线 + 转小写（统一 snake_case / camelCase / PascalCase） */
    private String normKey(String s) {
        if (s == null) return "";
        return s.replace("_", "").toLowerCase();
    }

    /**
     * 将数据属性 IRI 归一化为 TTL 中的前缀形式。
     * 只把与 TTL 声明的 prop:/: 命名空间（http://ontomind.org/ontology#）一致的 IRI 归一化为 prop:；
     * 其它完整 URI（如 data2ontology.local）保留为 <绝对IRI>，避免被错映射到错误的命名空间。
     */
    private String normalizeHasKeyIri(String iri) {
        if (iri == null) return "";
        String trimmed = iri.trim();
        // 已是相对前缀形式（:foo / prop:foo）直接返回
        if (trimmed.matches("^(:|prop:)[A-Za-z_][\\w\\-]*$")) {
            return trimmed;
        }
        trimmed = trimmed.replaceAll("^<|>$", "");
        if (trimmed.startsWith("http://ontomind.org/ontology#")) {
            return "prop:" + trimmed.substring("http://ontomind.org/ontology#".length());
        }
        // 其它完整 URI 保留为绝对 IRI（Turtle 的 <...> 形式始终有效，不依赖前缀声明）
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return "<" + trimmed + ">";
        }
        return iri;
    }

    /** 归一化个体所属类 IRI：完整 URI / <:X> / 裸名 统一为 :X（用于 owl:NamedIndividual 的 rdf:type 宾语） */
    private String normalizeIndividualType(String raw) {
        if (raw == null) return "";
        String s = raw.trim()
                .replace("http://data2ontology.local/ontology/", ":")
                .replace("http://ontomind.org/ontology#", ":")
                .replaceAll("<\\s*(:[A-Za-z_][\\w\\-]*)\\s*>", ":$1")
                .trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith(":")) s = ":" + s;
        return s;
    }

    /** 归一化 hasKey 主语（类）IRI：ontomind.org 命名空间归一为 :localName，其它完整 URI 保留 <绝对IRI> */
    private String normalizeHasKeySubjectIri(String iri) {
        if (iri == null) return "";
        String trimmed = iri.trim();
        if (trimmed.matches("^(:|prop:)[A-Za-z_][\\w\\-]*$")) {
            return trimmed;
        }
        trimmed = trimmed.replaceAll("^<|>$", "");
        if (trimmed.startsWith("http://ontomind.org/ontology#")) {
            return ":" + trimmed.substring("http://ontomind.org/ontology#".length());
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return "<" + trimmed + ">";
        }
        return iri;
    }

    /** 生成独立的 owl:hasKey 三元组（用于追加到 LLM 原始 TTL，确保主键约束不丢失） */
    @SuppressWarnings("unchecked")
    private String buildHasKeyTriples(Map<String, Object> data) {
        StringBuilder sb = new StringBuilder();
        List<Map<String, Object>> classes = (List<Map<String, Object>>) data.get("classes");
        if (classes == null) return "";
        for (Map<String, Object> cls : classes) {
            Object iriRaw = cls.get("iri");
            Object pkIrisRaw = cls.get("primaryKeyIris");
            if (!(pkIrisRaw instanceof java.util.List) || ((java.util.List<?>) pkIrisRaw).isEmpty()) continue;
            String iri = normalizeHasKeySubjectIri(iriRaw != null ? safeString(iriRaw) : "");
            if (iri.isBlank()) continue;
            sb.append(iri).append(" owl:hasKey (");
            for (Object pkIri : (java.util.List<?>) pkIrisRaw) {
                sb.append(" ").append(normalizeHasKeyIri(safeString(pkIri)));
            }
            sb.append(" ) .\n");
        }
        return sb.toString();
    }

    /** 通过中文label查找最匹配的数据库列名（启发式匹配） */
    /**
     * 从 IRI 局部名中按后缀提取真实列名（「表名_列名」形式）。
     * 例如 t_psr_ds_transformer_device_owner_id → device_owner_id。
     * 支持 snake_case 与 camelCase/PascalCase 局部名（先归一化为 snake_case），
     * 取最长匹配，避免 device_owner_id 被截成 owner_id/id 等更短列名。
     */
    private String findColumnBySuffix(String localName, java.util.Set<String> columnNames) {
        if (localName == null || localName.isBlank()) return null;
        // 归一化为 snake_case（camelCase/PascalCase → snake_case；已是 snake 则不变）
        String localSnake = localName.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase();
        String best = null;
        int bestLen = 0;
        for (String colName : columnNames) {
            if (colName == null || colName.isBlank()) continue;
            // 词边界后缀匹配：localSnake 以 "_" + colName 结尾，或完全相等
            if (localSnake.equals(colName) || localSnake.endsWith("_" + colName)) {
                if (colName.length() > bestLen) {
                    best = colName;
                    bestLen = colName.length();
                }
            }
        }
        if (best != null) return best;
        // 兜底：去下划线后缀匹配。LLM 可能把带数字后缀的列压缩掉下划线
        // （如 time_00 → Time00 → :currentTime00），此时上面的词边界匹配失效。
        String localNorm = normKey(localName);
        for (String colName : columnNames) {
            if (colName == null || colName.isBlank()) continue;
            String colNorm = normKey(colName);
            if (colNorm.length() < 3) continue; // 过滤过短后缀（id/no/ct/pt 等），避免误配
            if (localNorm.endsWith(colNorm) && colNorm.length() > bestLen) {
                best = colName;
                bestLen = colNorm.length();
            }
        }
        return best;
    }

    private String findBestColumnMatch(String label, java.util.Set<String> columnNames,
                                         java.util.Map<String, String> columnNameToType) {
        if (label == null || label.isBlank()) return null;

        // 策略1：label包含常见的中文→英文映射关键词
        // e.g. "账户号" → account_no, "客户名" → customer_name
        java.util.Map<String, String> chineseToEnglishHints = new java.util.LinkedHashMap<>();
        chineseToEnglishHints.put("账户", "account");
        chineseToEnglishHints.put("帐号", "account");
        chineseToEnglishHints.put("账号", "account");
        chineseToEnglishHints.put("客户", "customer");
        chineseToEnglishHints.put("用户", "user");
        chineseToEnglishHints.put("名称", "name");
        chineseToEnglishHints.put("姓名", "name");
        chineseToEnglishHints.put("部门", "department");
        chineseToEnglishHints.put("公司", "company");
        chineseToEnglishHints.put("员工", "employee");
        chineseToEnglishHints.put("金额", "amount");
        chineseToEnglishHints.put("日期", "date");
        chineseToEnglishHints.put("时间", "time");
        chineseToEnglishHints.put("状态", "status");
        chineseToEnglishHints.put("类型", "type");
        chineseToEnglishHints.put("编号", "no");
        chineseToEnglishHints.put("描述", "description");
        chineseToEnglishHints.put("备注", "remark");
        chineseToEnglishHints.put("地址", "address");
        chineseToEnglishHints.put("电话", "phone");
        chineseToEnglishHints.put("邮箱", "email");
        chineseToEnglishHints.put("代码", "code");
        chineseToEnglishHints.put("编码", "code");
        chineseToEnglishHints.put("标识", "id");

        // 从label中提取英文提示词
        java.util.Set<String> hints = new java.util.LinkedHashSet<>();
        for (var entry : chineseToEnglishHints.entrySet()) {
            if (label.contains(entry.getKey())) {
                hints.add(entry.getValue());
            }
        }

        if (!hints.isEmpty()) {
            // 查找包含所有提示词的列名
            int bestScore = 0;
            String bestMatch = null;
            for (String colName : columnNames) {
                String lowerCol = colName.toLowerCase();
                int score = 0;
                for (String hint : hints) {
                    if (lowerCol.contains(hint)) {
                        score++;
                    }
                }
                if (score > bestScore && score == hints.size()) {
                    bestScore = score;
                    bestMatch = colName;
                }
            }
            if (bestMatch != null) return bestMatch;
            // 部分匹配
            for (String colName : columnNames) {
                String lowerCol = colName.toLowerCase();
                int score = 0;
                for (String hint : hints) {
                    if (lowerCol.contains(hint)) {
                        score++;
                    }
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestMatch = colName;
                }
            }
            if (bestMatch != null) return bestMatch;
        }

        // 策略2：label纯中文时，尝试列comment匹配（已通过columnNameToType无法获取comment）
        // 回退：检查label是否直接包含列名的英文字母部分
        for (String colName : columnNames) {
            // 去掉下划线，检查label是否包含
            String noUnderscore = colName.replace("_", "").toLowerCase();
            String labelLower = label.toLowerCase().replaceAll("[\\u4e00-\\u9fa5]", "").trim();
            if (!labelLower.isEmpty() && noUnderscore.contains(labelLower)) {
                return colName;
            }
        }

        return null; // 无法匹配
    }

    /** 数据库类型 → XSD 类型映射（静态版本，供 reconcile 使用） */
    private static String mapDbTypeToXsdStatic(String dbType) {
        if (dbType == null) return "string";
        String lower = dbType.toLowerCase();
        if (lower.contains("int") || lower.contains("bigint") || lower.contains("smallint") || lower.contains("tinyint")) {
            return "integer";
        }
        if (lower.contains("decimal") || lower.contains("numeric") || lower.contains("number")
                || lower.contains("double") || lower.contains("float") || lower.contains("real")) {
            return "decimal";
        }
        if (lower.contains("timestamp") || lower.contains("datetime")) {
            return "dateTime";
        }
        if (lower.contains("date")) {
            return "date";
        }
        if (lower.contains("bool") || lower.contains("bit")) {
            return "boolean";
        }
        return "string";
    }

    /** 解析 JSON 数组字符串（如 "[\"dept_id\",\"org_id\"]"）为字符串列表 */
    private java.util.List<String> parseJsonArray(String json) {
        if (json == null || json.isBlank()) return java.util.List.of();
        try {
            return objectMapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<java.util.List<String>>() {});
        } catch (Exception e) {
            // 可能是单列字符串（非JSON格式），尝试作为纯字符串处理
            String trimmed = json.replaceAll("^\\[|\"|\\]$", "").trim();
            if (!trimmed.isBlank()) return java.util.List.of(trimmed);
            return java.util.List.of();
        }
    }

    /**
     * 从 FK 列名推导关系名。
     * 规则：去掉表名前缀和 _id/_no/_code 等后缀，转为 camelCase。
     * 例：department_id → department（基础名），调用方可加 has/belongsTo 前缀
     */
    private String deriveRelNameFromFkColumn(String columnName) {
        if (columnName == null || columnName.isBlank()) return null;
        // 去掉常见后缀
        String base = columnName.replaceAll("(?i)(_id|_no|_code|_key)$", "");
        if (base.equals(columnName)) return null; // 没有后缀，可能不是FK列
        // 分割出最后一段（去掉表名前缀，如 order_customer_id → customer）
        String[] parts = base.split("_");
        if (parts.length >= 2) {
            // 排除第一段（可能是表名前缀），取后续段
            StringBuilder sb = new StringBuilder(snakeToPascalCase(String.join("_",
                    java.util.Arrays.copyOfRange(parts, 1, parts.length))));
            if (sb.length() > 0) {
                sb.setCharAt(0, Character.toLowerCase(sb.charAt(0)));
            }
            return sb.toString();
        }
        // 单段：如 customer_id → customer
        return snakeToCamelCase(base);
    }

    /** 从DB表名/MD类名中提取有意义的单词用于模糊匹配 */
    private java.util.Set<String> extractMeaningfulWords(String... inputs) {
        java.util.Set<String> words = new java.util.LinkedHashSet<>();
        java.util.Set<String> stopWords = java.util.Set.of(
                "t", "tb", "tbl", "table", "ds", "dm", "dw", "dim", "fact", "ref",
                "the", "a", "an", "is", "are", "of", "to", "for", "in", "on", "at",
                "and", "or", "not", "with", "by", "from");
        for (String input : inputs) {
            if (input == null || input.isBlank()) continue;
            String cleaned = input.toLowerCase().trim();
            // 按 snake_case、camelCase、PascalCase 分割
            // 先去除非字母数字，再按大小写边界和_拆分
            String[] tokens = cleaned.split("[_\\s]+");
            for (String token : tokens) {
                if (token.isBlank()) continue;
                // 对每个token再做驼峰拆分
                String[] subTokens = token.split("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");
                for (String sub : subTokens) {
                    String w = sub.toLowerCase().replaceAll("[^a-z0-9]", "");
                    if (w.length() >= 3 && !stopWords.contains(w)) {
                        words.add(w);
                    }
                }
            }
        }
        return words;
    }

    // ★ 默认本体提取提示词：从 resources/prompts/ontology-extraction-system-prompt.txt 运行时加载，
    //   避免超大字符串字面量触发 JVM 常量池 65535 字节上限（该提示词 UTF-8 约 60KB）。
    //   该资源文件是提示词的唯一源头（agent 侧 prompts.py 的原 ONTOLOGY_EXTRACTION_SYSTEM_PROMPT 已移除）。
    private static final String DEFAULT_EXTRACTION_SYSTEM_PROMPT = loadDefaultExtractionSystemPrompt();

    /**
     * SWRL 内置函数中「第 1 个参数是输出（由 builtin 绑定）」的集合。
     * 用于 DL-safe 校验时排除误报：swrlb:subtract(?loss, ?i, ?o) 的 ?loss 是 builtin 写入的结果变量，
     * 不是未绑定变量。旧逻辑把它归入「仅出现在 builtin 中」，导致所有算术规则被误报。
     */
    private static final java.util.Set<String> SWRL_BUILTIN_OUTPUT_ARG0 = java.util.Set.of(
            "swrlb:add", "swrlb:subtract", "swrlb:multiply", "swrlb:divide", "swrlb:mod", "swrlb:pow",
            "swrlb:integerDivide", "swrlb:abs", "swrlb:sqrt", "swrlb:sin", "swrlb:cos", "swrlb:tan",
            "swrlb:exp", "swrlb:length", "swrlb:upperCase", "swrlb:lowerCase",
            "swrlb:stringConcat", "swrlb:substring", "swrlb:substringBefore", "swrlb:substringAfter",
            "swrlb:normalizeSpace", "swrlb:replace", "swrlb:round", "swrlb:floor", "swrlb:ceiling",
            // 聚合函数：结果变量是第 1 个参数（count/sum/avg/mean/min/max），DL-safe 校验须排除误报
            "swrlb:count", "swrlb:sum", "swrlb:avg", "swrlb:mean", "swrlb:min", "swrlb:max");

    private static String loadDefaultExtractionSystemPrompt() {
        try (InputStream in = OntologyController.class.getClassLoader()
                .getResourceAsStream("prompts/ontology-extraction-system-prompt.txt")) {
            if (in == null) {
                throw new IllegalStateException(
                        "缺少本体提取提示词资源文件: prompts/ontology-extraction-system-prompt.txt");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取本体提取提示词资源文件失败", e);
        }
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping(value = "/import-markdown-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "流式导入 Markdown 并提取本体", description = "根据文件ID读取Markdown内容，SSE 实时返回 LLM 生成内容")
    public SseEmitter importFromMarkdownStream(
            @RequestParam(value = "fileId", required = false) String fileId,
            @RequestParam(value = "providerId", required = false) String providerId,
            @RequestParam(value = "modelId", required = false) String modelId,
            @RequestParam(value = "systemPrompt", required = false) String systemPrompt,
            @RequestParam(value = "domainId", required = false) String domainId,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        // 优先从 POST body 的 JSON 中读取 systemPrompt（避免 URL 过长导致 431 错误）
        if ((systemPrompt == null || systemPrompt.isBlank())) {
            try {
                String contentType = httpRequest.getContentType();
                if (contentType != null && contentType.contains("application/json")) {
                    String body = new String(httpRequest.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    if (!body.isBlank()) {
                        com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
                        if (node.has("systemPrompt")) {
                            systemPrompt = node.get("systemPrompt").asText();
                        }
                    }
                }
            } catch (Exception e) {
                // 忽略 JSON 解析错误，使用 null systemPrompt
            }
        }
        // 使用 final 变量供 lambda 引用
        final String finalSystemPrompt = systemPrompt;
        SseEmitter emitter = new SseEmitter(21_600_000L); // 2 小时超时
        sseExecutor.execute(() -> {
            java.util.concurrent.ScheduledExecutorService heartbeatScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            java.util.concurrent.ScheduledFuture<?> heartbeatFuture = null;
            try {
                heartbeatFuture = heartbeatScheduler.scheduleAtFixedRate(() -> {
                    try {
                        emitter.send(SseEmitter.event().comment("heartbeat"));
                    } catch (Exception ignored) {}
                }, 15, 15, java.util.concurrent.TimeUnit.SECONDS);

                // ★ 允许 MD 为空：此时仅按多表语义关系（domainId 对应的表结构+表关系）构建本体
                String filename = "";
                String markdownContent = "";
                if (fileId != null && !fileId.isBlank()) {
                    // 从存储中读取文件内容（与 FileUploadController 相同的方式）
                    FileUpload fileUpload = fileUploadService.getFileUpload(fileId);
                    StorageStrategy storageStrategy;
                    if (fileUpload.getStorageType() != null) {
                        storageStrategy = storageStrategyFactory.getStrategy(
                                StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
                    } else {
                        storageStrategy = storageStrategyFactory.getDefaultStrategy();
                    }
                    filename = fileUpload.getOriginalFilename() != null ? fileUpload.getOriginalFilename() : "";
                    try (InputStream is = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
                        markdownContent = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                    }
                }

                // 无 MD 且未指定领域 → 无法构建，报错
                if (markdownContent.isBlank() && (domainId == null || domainId.isBlank())) {
                    Map<String, Object> errorData = new HashMap<>();
                    errorData.put("error", true);
                    errorData.put("message", "未提供 Markdown 文件，也未选择业务领域（多表语义关系）。请至少提供其一。");
                    emitter.send(SseEmitter.event().data(errorData, MediaType.APPLICATION_JSON));
                    emitter.complete();
                    return;
                }

                log.info("Markdown提取本体: fileId={}, filename={}, contentLen={}, domainId={}", fileId, filename, markdownContent.length(), domainId);

                // ★ 直接调用 LLM API（去 Agent 服务化）
                String fullResponse = callLlmDirectStream(
                        providerId, modelId, finalSystemPrompt, markdownContent, domainId, emitter);
                log.info("LLM直接调用完成: 响应 {} 字符", fullResponse.length());

                // ★ 等待 500ms 确保 done 事件已刷新到前端
                try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                log.info("SSE emitter complete");
                emitter.complete();
            } catch (java.io.IOException e) {
                String msg = e.getMessage() != null ? e.getMessage() : "";
                log.error("SSE 流式提取 IOException: {}", msg, e);
                try {
                    String errorMsg;
                    if (e instanceof java.net.ConnectException) {
                        errorMsg = "无法连接LLM API服务，请检查模型配置";
                    } else if ("closed".equalsIgnoreCase(msg) || msg.toLowerCase().contains("connection")) {
                        errorMsg = "AI模型服务连接中断，请检查模型配置（API地址、密钥）或稍后重试";
                    } else {
                        errorMsg = "AI服务通信异常: " + msg;
                    }
                    Map<String, Object> errorData = new HashMap<>();
                    errorData.put("error", true);
                    errorData.put("message", errorMsg);
                    emitter.send(SseEmitter.event().data(errorData, MediaType.APPLICATION_JSON));
                } catch (Exception ignored) {}
                emitter.completeWithError(e);
            } catch (Exception e) {
                log.error("SSE 流式提取失败", e);
                try {
                    String errorMsg;
                    if (e instanceof java.net.ConnectException) {
                        errorMsg = "无法连接LLM API服务，请检查模型配置";
                    } else {
                        errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    }
                    Map<String, Object> errorData = new HashMap<>();
                    errorData.put("error", true);
                    errorData.put("message", errorMsg);
                    emitter.send(SseEmitter.event().data(errorData, MediaType.APPLICATION_JSON));
                } catch (Exception ignored) {}
                emitter.completeWithError(e);
            } finally {
                if (heartbeatFuture != null) heartbeatFuture.cancel(false);
                heartbeatScheduler.shutdown();
            }
        });
        return emitter;
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/save-extraction")
    @Operation(summary = "保存提取结果为本体")
    public Result<Ontology> saveExtraction(@PathVariable String id, @RequestBody Map<String, Object> extractionData) {
        try {
            return doSaveExtraction(id, extractionData);
        } catch (Exception e) {
            log.error("保存提取结果失败", e);
            String msg = e.getMessage();
            if (msg != null && msg.contains("tm_business_rule_type_check")) {
                return Result.error(500, "保存失败：业务规则类型不支持（数据库约束未包含SWRL类型），请联系管理员执行SQL修复");
            }
            return Result.error(500, "保存提取结果失败: " + (msg != null ? msg : e.getClass().getSimpleName()));
        }
    }

    /**
     * 安全地将 Object 转换为 String。
     * 处理 Jackson 反序列化时 LinkedHashMap 等非 String 类型的兼容转换。
     */
    private String safeString(Object obj) {
        if (obj == null) return null;
        if (obj instanceof String s) return s;
        if (obj instanceof Map) {
            try {
                return objectMapper.writeValueAsString(obj);
            } catch (Exception e) {
                return obj.toString();
            }
        }
        return obj.toString();
    }

    /**
     * 从 Map 中获取值，优先取 primaryKey，为空时回退到 fallbackKey。
     * 使用原始 Map 访问避免泛型 CHECKCAST 导致 LinkedHashMap→String 转换失败。
     */
    private String getWithFallback(Map<String, String> map, String primaryKey, String fallbackKey) {
        java.util.Map<?, ?> rawMap = (java.util.Map<?, ?>) map;
        String value = safeString(rawMap.get(primaryKey));
        if (value == null || value.isEmpty()) {
            value = safeString(rawMap.get(fallbackKey));
        }
        return value != null ? value : "";
    }

    /**
     * 获取父类 IRI，优先取 parentIri，为空时尝试从 subClassOf 数组取第一个元素。
     * 使用原始 Map 访问以避免 subClassOf 为 List 类型时的 ClassCastException。
     */
    private String getParentIri(Map<String, String> cls) {
        Object parentIriRaw = ((java.util.Map<?, ?>) cls).get("parentIri");
        String parentIri = safeString(parentIriRaw);
        if (parentIri != null && !parentIri.isEmpty()) {
            return parentIri;
        }
        // subClassOf 在 JSON 中可能是数组 ["ClassName"]，反序列化到 Map<String,String> 时类型不确定
        // 使用原始 Map 访问避免泛型 CHECKCAST
        try {
            Object value = ((java.util.Map<?, ?>) cls).get("subClassOf");
            if (value instanceof String) {
                String s = (String) value;
                if (!s.isEmpty() && !s.equals("[]")) {
                    // 可能已经是纯字符串，也可能包裹了 JSON 数组格式
                    try {
                        java.util.List<String> list = objectMapper.readValue(s, new com.fasterxml.jackson.core.type.TypeReference<java.util.List<String>>() {});
                        if (!list.isEmpty()) return list.get(0);
                    } catch (Exception e) {
                        return s.replaceAll("^\\[?\"|\"\\]?$", "").trim();
                    }
                }
            } else if (value instanceof java.util.List) {
                java.util.List<?> list = (java.util.List<?>) value;
                if (!list.isEmpty()) {
                    return String.valueOf(list.get(0));
                }
            }
        } catch (Exception e) {
            // 类型不匹配时忽略
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Result<Ontology> doSaveExtraction(String id, Map<String, Object> extractionData) throws Exception {
        Ontology ontology = ontologyService.findById(id);

        // ★ 类对齐确定性兜底（须在 generateTtlFromExtraction 之前，否则桥接三元组不进 TTL）
        applyDeterministicClassAlignments(extractionData);
        // ★ MD 概念层 ↔ 表结构列层同 label 数据属性合并（须在 equivalentProperty 对齐之前，
        //   否则桥接三元组会引用被合并删除的 IRI）。
        mergeDuplicateDataPropertyLabels(extractionData);
        // ★ 属性对齐（档位1）：类真合并后，概念数据属性 ↔ DB列数据属性 的 owl:equivalentProperty 桥接
        alignPropertiesToConcept(extractionData);
        // ★ SWRL 原子名对齐本体 IRI（须在 generateTtlFromExtraction 之前）：
        //   提取 LLM 看不到后端最终生成的 TTL，规则里常出现中文类名/属性名、大小写漂移、编造名，
        //   直接展开会在 TTL 里留下悬空类/属性引用（中文谓词还会被 ASCII 正则吞掉）。此处按 label + 归一化名确定性对齐。
        List<String> swrlClassAlignWarnings = new ArrayList<>();
        int alignedRuleCount = alignSwrlAtomsToOntology(extractionData, swrlClassAlignWarnings);
        if (alignedRuleCount > 0) {
            log.info("[SWRL类对齐] doSaveExtraction 修正 {} 条规则的类引用", alignedRuleCount);
        }
        // ★ 逐类属性完整性告警：类没有任何数据属性通常是 LLM 跨类合并/省略字段导致
        //   （如台区小时线损/日线损只沿用 15 分钟线损的属性声明），会造成实例化 Step2 无列可映射。
        warnClassesWithoutProperties(extractionData);

        // ★ 落库前清理恒假/恒真自比较死规则（须在 generateTtlFromExtraction 之前，否则 TTL 已生成）
        int removedRules = sanitizeSwrlDeadRules(extractionData);
        if (removedRules > 0) {
            log.info("[SWRL清理] doSaveExtraction 共删除 {} 条恒假/恒真死规则", removedRules);
        }

        // ★ 禁止对象属性 IRI 出现中文（无 domainId 的纯 Markdown 提取路径不经过领域纠偏，须在此兜底）
        int sanitizedObjProps = sanitizeObjectPropertyIris(extractionData);
        if (sanitizedObjProps > 0) {
            log.info("[对象属性IRI去中文] doSaveExtraction 共修正 {} 个含中文的对象属性 IRI", sanitizedObjProps);
        }

        // 生成 TTL 文件
        String ttlContent = safeString(extractionData.get("ttlContent"));
        if (ttlContent == null || ttlContent.isBlank()) {
            ttlContent = generateTtlFromExtraction(extractionData);
        }
        ttlContent = cleanTtlContent(ttlContent);

        // 修复TTL语法（中文IRI、SWRL语法等），确保Protégé/OWL API可正确识别
        String fixedTtlContent = TtlSyntaxFixer.fixAll(ttlContent);
        if (!fixedTtlContent.equals(ttlContent)) {
            log.info("TTL内容已修复（中文IRI、SWRL语法等）");
            ttlContent = fixedTtlContent;
        }

        // ★ 捕获 LLM 原始 TTL（clean+fix 后），用于后续 JSON 重建时回填 owl:propertyChainAxiom 属性链
        String llmTtlWithChains = ttlContent;

        // ★ 后端兜底①：head 结论若写成未绑定变量（如 suspectedOf(?c, ?lf)，?lf 不在 body）→
        //   违反 DL-safe，规则永远 0 推断。转成「规则名」字面量结论（与 doSaveVersion 一致）。
        int normalizedRules = normalizeSwrlHeadConclusions(extractionData);
        // ★ 后端兜底②：对象属性被 SWRL 规则当数据属性用（argument2=字面量）→ 降级为 DatatypeProperty。
        //   必须在 normalizeSwrlHeadConclusions 之后，否则 argument2 仍是变量、识别不到误用。
        boolean demotedProps = reconcileObjectPropertyMisuse(extractionData);
        // ★ P1+P2：SWRL 规则结构校验 + 降级强制执行（否定/head-builtin/无箭头/对象属性自环 → 置空 swrlRule；多规则 → 拆分）。
        //   放在 normalize/reconcile 之后、重建之前；若发生降级则一并触发 TTL 重建。
        List<String> swrlStructWarnings = sanitizeSwrlRuleStructure(extractionData);
        if (normalizedRules > 0 || demotedProps || (swrlStructWarnings != null && !swrlStructWarnings.isEmpty())) {
            if (normalizedRules > 0) {
                log.info("检测到 {} 条 SWRL 规则 head 未绑定结论变量，已归一化并重建 TTL", normalizedRules);
            }
            if (demotedProps) {
                log.info("检测到对象属性被规则当数据属性使用，已降级并重建属性段");
            }
            if (swrlStructWarnings != null && !swrlStructWarnings.isEmpty()) {
                log.info("[SWRL降级] doSaveExtraction 共降级 {} 条不可表达/结构损坏规则", swrlStructWarnings.size());
            }
            // 归一化/降级后 SWRL 规则与属性声明均以 JSON 为权威；若再拼回 LLM 原始 SWRL 段，
            // 会把未绑定结论变量 / 对象属性错配 / 结构损坏规则原样带回来，导致推理继续 0 推断。
            ttlContent = generateTtlFromExtraction(extractionData);
        }

        // ★ TTL 完整性校验（与 doSaveVersion 相同逻辑，按唯一IRI集合对比）
        @SuppressWarnings("unchecked")
        List<Map<String, String>> objPropsCheck = (List<Map<String, String>>) extractionData.get("objectProperties");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> dataPropsCheck = (List<Map<String, String>>) extractionData.get("dataProperties");
        java.util.Set<String> ttlObjPropIris = extractUniqueIris(ttlContent, "owl:ObjectProperty");
        java.util.Set<String> ttlDataPropIris = extractUniqueIris(ttlContent, "owl:DatatypeProperty");
        java.util.Set<String> jsonObjPropIris = extractUniqueIrisFromJsonProps(objPropsCheck);
        java.util.Set<String> jsonDataPropIris = extractUniqueIrisFromJsonProps(dataPropsCheck);
        // ★ 严格完整性：JSON 才是权威来源（已含后端列名补全/domain 展开/hasKey），
        //    TTL 缺任何一个属性 IRI 都必须重建。旧逻辑用 80% 阈值，
        //    导致 LLM 手写 ttlContent 时整段丢弃的对象属性（如 :hasBranch / :hasMeterArchive）
        //    被判定为「数量够用」而静默丢失；同一 IRI 的多个 domain 也会被折叠成单 domain。
        java.util.Set<String> missingObjPropIris = new java.util.LinkedHashSet<>(jsonObjPropIris);
        missingObjPropIris.removeAll(ttlObjPropIris);
        java.util.Set<String> missingDataPropIris = new java.util.LinkedHashSet<>(jsonDataPropIris);
        missingDataPropIris.removeAll(ttlDataPropIris);
        boolean objPropsIncomplete = !missingObjPropIris.isEmpty();
        boolean dataPropsIncomplete = !missingDataPropIris.isEmpty();
        // ★ 裸对象属性检测：TTL 中存在缺 domain/range 的对象属性声明时同样触发重建。
        //    仅比对 IRI 数量无法发现「数量够但 domain/range 缺失」的裸声明
        //    （如 LLM 写成 `:hasX a owl:ObjectProperty ;`，reconcile 修的是 JSON 数组、ttlContent 仍是旧的）。
        boolean hasBareObjProp = hasBareObjectProperty(ttlContent);
        if (hasBareObjProp) {
            log.warn("TTL存在裸对象属性(缺domain/range)(doSaveExtraction): 改用generateTtlFromExtraction重建类+属性段.");
        }
        if (objPropsIncomplete || dataPropsIncomplete || hasBareObjProp) {
            log.warn("TTL属性声明不完整(doSaveExtraction): JSON有{}个唯一对象属性IRI/{}个唯一数据属性IRI, TTL仅匹配到{}个/{}个. 缺失对象属性={}, 缺失数据属性={}. 改用generateTtlFromExtraction重建TTL.",
                    jsonObjPropIris.size(), jsonDataPropIris.size(), ttlObjPropIris.size(), ttlDataPropIris.size(),
                    missingObjPropIris, missingDataPropIris);
            // 重建类+属性段，但保留 LLM TTL 中已有的 SWRL 规则段
            String rebuiltTtl = generateTtlFromExtraction(extractionData);
            String llmSwrlSection = extractSwrlSection(ttlContent); // ttlContent 已 clean+fix
            if (llmSwrlSection != null && !llmSwrlSection.isBlank()) {
                ttlContent = stripSwrlSection(rebuiltTtl) + llmSwrlSection;
                log.info("TTL属性重建(doSaveExtraction): 类+属性从JSON, SWRL段保留LLM TTL({}字)",
                        llmSwrlSection.length());
            } else {
                ttlContent = rebuiltTtl;
            }
        }

        // ★ SWRL 完整性校验：检测 LLM TTL 中 SWRL 规则是否被截断（大规则集常见问题）
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rulesCheck = (List<Map<String, Object>>) extractionData.get("rules");
        if (rulesCheck != null && !rulesCheck.isEmpty()) {
            int jsonRulesTotal = rulesCheck.size();
            // 统计 JSON rules 中有 swrlRule 表达式的数量
            long jsonHasSwrlExpr = rulesCheck.stream()
                    .filter(r -> r.get("swrlRule") != null && !r.get("swrlRule").toString().isBlank())
                    .count();
            // 统计 TTL 中实际的 swrl:Imp 数量
            int ttlImpCount = countPatternInTtl(ttlContent, "swrl:Imp");
            // ★ 严重截断检测：JSON有规则但TTL swrl:Imp不足50%
            boolean swrlSeverelyTruncated = ttlImpCount < jsonRulesTotal * 0.5;
            if (swrlSeverelyTruncated && jsonHasSwrlExpr > 0) {
                // JSON 中有 swrlRule 表达式 → 从 JSON 重建完整 SWRL TTL
                log.warn("SWRL规则严重截断(doSaveExtraction): JSON rules={}条, TTL swrl:Imp={}个, JSON有swrlExpr={}条. 将从JSON重建完整TTL.",
                        jsonRulesTotal, ttlImpCount, jsonHasSwrlExpr);
                String rebuiltTtl = generateTtlFromExtraction(extractionData);
                // 保留 LLM TTL 中已有的类+属性段（LLM生成质量通常更好），只替换 SWRL 段
                String rebuiltSwrlSection = extractSwrlSection(rebuiltTtl);
                if (rebuiltSwrlSection != null && !rebuiltSwrlSection.isBlank()) {
                    ttlContent = stripSwrlSection(ttlContent) + rebuiltSwrlSection;
                    log.info("TTL SWRL段重建(doSaveExtraction): 保留LLM类+属性, SWRL段从JSON生成({}字)",
                            rebuiltSwrlSection.length());
                } else {
                    ttlContent = rebuiltTtl;
                }
                // 重新 fix 合并后的 TTL
                ttlContent = TtlSyntaxFixer.fixAll(ttlContent);
            } else if (swrlSeverelyTruncated) {
                // JSON 中没有 swrlRule 表达式，无法自动修复，发出严重告警
                log.error("SWRL规则严重截断且无法自动修复(doSaveExtraction): JSON rules={}条, TTL swrl:Imp={}个(仅{}%). " +
                        "JSON中无swrlRule表达式可回退。建议重新提取或手动补充TTL。",
                        jsonRulesTotal, ttlImpCount, ttlImpCount * 100 / jsonRulesTotal);
            }
        }

        // ★ owl:hasKey 兜底：若 TTL 尚未包含 hasKey（LLM 原始 TTL 未生成），追加后端主键约束
        if (!ttlContent.contains("owl:hasKey")) {
            String hasKeyTriples = buildHasKeyTriples(extractionData);
            if (!hasKeyTriples.isBlank()) {
                ttlContent = ttlContent.trim() + "\n\n# owl:hasKey (后端从DB主键生成)\n" + hasKeyTriples;
            }
        }

        // ★ 类对齐兜底：确保 owl:equivalentClass / rdfs:subClassOf 桥接三元组已存在于 TTL
        //    （当 LLM 原始 ttlContent 被原样采用、未触发重建时，补上概念类↔表类桥接，逐条去重）
        String alignmentTriples = buildClassAlignmentTriples(extractionData);
        if (!alignmentTriples.isBlank()) {
            StringBuilder missingAlignments = new StringBuilder();
            for (String line : alignmentTriples.split("\n")) {
                String triple = line.trim();
                if (triple.isEmpty()) continue;
                if (!ttlContent.contains(triple)) {
                    missingAlignments.append(triple).append("\n");
                }
            }
            if (missingAlignments.length() > 0) {
                ttlContent = ttlContent.trim() + "\n\n# 类对齐桥接 (LLM对齐: 概念类 ↔ 表类)\n" + missingAlignments;
            }
        }

        // ★ 属性对齐兜底（档位1）：确保 owl:equivalentProperty 桥接三元组已存在于 TTL
        String propAlignmentTriples = buildPropertyAlignmentTriples(extractionData);
        if (!propAlignmentTriples.isBlank()) {
            StringBuilder missingPropAlignments = new StringBuilder();
            for (String line : propAlignmentTriples.split("\n")) {
                String triple = line.trim();
                if (triple.isEmpty()) continue;
                if (!ttlContent.contains(triple)) {
                    missingPropAlignments.append(triple).append("\n");
                }
            }
            if (missingPropAlignments.length() > 0) {
                ttlContent = ttlContent.trim() + "\n\n# 属性对齐桥接 (档位1: 概念属性 ↔ DB列属性)\n" + missingPropAlignments;
            }
        }

        // ★ SWRL domain 一致性校验兜底：告警但不阻断保存
        List<String> swrlWarnings = new ArrayList<>(swrlClassAlignWarnings);
        if (swrlStructWarnings != null) swrlWarnings.addAll(swrlStructWarnings);
        try {
            List<String> domainWarnings = validateSwrlDomainConsistency(extractionData);
            if (domainWarnings != null) swrlWarnings.addAll(domainWarnings);
            ttlContent = surfaceSwrlDomainWarnings(ttlContent, swrlWarnings);
        } catch (Exception e) {
            log.warn("[SWRL domain校验] 校验执行失败(忽略): {}", e.getMessage());
        }

        // ★ TTL 层兜底：删除含恒假自比较的 swrl:Imp 死规则（覆盖 JSON rules 清理不到的存量/LLM TTL）
        ttlContent = sanitizeSwrlDeadRulesInTtl(ttlContent);

        // ★ 兜底声明规则中被当数据属性用却未声明的属性（如 :suspicionType），否则推理 0 推断
        ttlContent = declareMissingSwrlDataProperties(ttlContent);

        // ★ 回填 LLM TTL 中的 owl:propertyChainAxiom 属性链公理（JSON 重建会丢失，见 extractPropertyChainAxiomSection）
        ttlContent = ensurePropertyChainAxioms(ttlContent, llmTtlWithChains);

        // ★ 额外 OWL 公理（JSON axioms）兜底：LLM 返回了非空 ttlContent、跳过重建时也要补上
        ttlContent = ensureAxiomsInTtl(ttlContent, extractionData);
        // axioms 是 LLM 原文，落地前统一过一遍语法修复
        ttlContent = TtlSyntaxFixer.fixAll(ttlContent);

        // ★ 落库前 Jena 语法自检：fixAll 兜底不完整时（如 axioms 悬空续符/缺 . 结尾），
        //   拦住坏 TTL、回退全量重建，避免存进库后到 mergeTtlIncremental 才报 "Triples not terminated by DOT"。
        String firstTtlError = ttlParseError(ttlContent);
        if (firstTtlError != null) {
            log.warn("[本体构建] 落库前 TTL 解析失败，回退全量重建（JSON 权威）: ontologyId={}, error={}", id, firstTtlError);
            ttlContent = TtlSyntaxFixer.fixAll(generateTtlFromExtraction(extractionData));
            String finalTtlError = ttlParseError(ttlContent);
            if (finalTtlError != null) {
                // ★ 合法性兜底：若仅「额外公理段」非法，丢弃该段后保存（类/属性/规则仍完整）
                String withoutAxioms = stripAxiomsSection(ttlContent);
                if (withoutAxioms != null && !withoutAxioms.equals(ttlContent) && ttlParses(withoutAxioms)) {
                    log.warn("[本体构建] TTL 合法性兜底：丢弃额外公理段后解析通过。原错误: {}", finalTtlError);
                    ttlContent = withoutAxioms;
                } else {
                    String dumpPath = dumpInvalidTtl(ttlContent, "saveExtraction");
                    throw new IllegalStateException("生成的本体 TTL 未通过 Jena 解析: " + finalTtlError + "；TTL 已转储: " + dumpPath);
                }
            }
        }

        // 保存 TTL 文件
        String ttlDir = storageBaseDir + "/ttl";
        String ttlPath = ttlDir + "/" + id + ".ttl";
        try {
            Files.createDirectories(Paths.get(ttlDir));
            Files.writeString(Paths.get(ttlPath), ttlContent, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("TTL 文件写入失败: path={}, error={}", ttlPath, e.getMessage(), e);
            throw new RuntimeException("TTL 文件保存失败: " + e.getMessage(), e);
        }

        // 更新本体元数据
        @SuppressWarnings("unchecked")
        List<Map<String, String>> classes = (List<Map<String, String>>) extractionData.get("classes");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> objProps = (List<Map<String, String>>) extractionData.get("objectProperties");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> dataProps = (List<Map<String, String>>) extractionData.get("dataProperties");

        // ★ 保存领域关联（用于后续 TTL 重建时加载列名信息）
        String savedDomainId = safeString(extractionData.get("domainId"));
        if (savedDomainId != null && !savedDomainId.isBlank()) {
            ontology.setDomainId(savedDomainId);
            log.info("本体关联业务领域: ontologyId={}, domainId={}", id, savedDomainId);
        }

        ontology.setTtlPath(ttlPath);
        ontology.setClassCount(classes != null ? classes.size() : 0);
        ontology.setPropertyCount(((objProps != null ? objProps.size() : 0) + (dataProps != null ? dataProps.size() : 0)));

        Ontology saved = ontologyService.update(id, ontology);

        // 自动加载 TTL 到 TDB2 三元组存储，使其立即可查询
        try {
            reasoningService.loadTtlContent(resolveTenantId(id), ttlContent, id);
            saved.setInstantiated(true);
            ontologyService.update(id, saved);
            log.info("本体提取结果已自动加载到TDB2: id={}", id);
        } catch (Exception e) {
            log.warn("本体已保存但自动加载TDB2失败（不影响本体保存）: id={}, error={}", id, e.getMessage());
        }

        // 同时创建对象类型和链接类型记录
        if (classes != null) {
            for (Map<String, String> cls : classes) {
                ObjectType objType = new ObjectType();
                objType.setOntologyId(id);
                objType.setIri(cleanIri(getWithFallback(cls, "iri", "id")));
                objType.setLabel(getWithFallback(cls, "label", "name"));
                objType.setParentIri(cleanIri(getParentIri(cls)));
                objType.setDescription(safeString(((java.util.Map<?, ?>) cls).get("description")));
                ontologyService.createObjectType(id, objType);
            }
        }
        if (objProps != null) {
            for (Map<String, String> prop : objProps) {
                // ★ 展开 owl:unionOf / owl:intersectionOf 等 OWL class expression，
                //    为每个 domain×range 组合创建独立的 LinkType，避免前端图谱显示
                //    "[ owl:unionOf (:A :B) ]" 而非实际类名。
                Object domainRaw = ((java.util.Map<?, ?>) prop).get("domain");
                Object rangeRaw = ((java.util.Map<?, ?>) prop).get("range");
                java.util.List<String> domains = extractIrisFromDomainExpr(domainRaw);
                java.util.List<String> ranges = extractIrisFromDomainExpr(rangeRaw);

                // 如果 unionOf 展开失败（不是 owl:unionOf 格式），回退到原始值
                if (domains.isEmpty()) {
                    String fallback = cleanIri(safeString(domainRaw));
                    if (fallback != null && !fallback.isBlank()) domains.add(fallback);
                }
                if (ranges.isEmpty()) {
                    String fallback = cleanIri(safeString(rangeRaw));
                    if (ranges != null && fallback != null && !fallback.isBlank()) ranges.add(fallback);
                }

                // 如果 domain/range 仍为空，至少创建一个 LinkType（保留原始值以便诊断）
                if (domains.isEmpty()) domains.add("");
                if (ranges.isEmpty()) ranges.add("");

                for (String domain : domains) {
                    for (String range : ranges) {
                        LinkType linkType = new LinkType();
                        linkType.setOntologyId(id);
                        linkType.setIri(cleanIri(getWithFallback(prop, "iri", "id")));
                        linkType.setLabel(getWithFallback(prop, "label", "name"));
                        linkType.setSourceType(domain);
                        linkType.setTargetType(range);
                        linkType.setDescription(safeString(((java.util.Map<?, ?>) prop).get("description")));
                        ontologyService.createLinkType(id, linkType);
                    }
                }
            }
        }
        // ★ 属性链落库：从最终 TTL 解析 owl:propertyChainAxiom 写入 LinkType.propertyChain（含补建）
        persistPropertyChains(id, ttlContent);
        // 保存数据属性：按 domain 分组后写入对应 ObjectType 的 propertiesJson
        if (dataProps != null && !dataProps.isEmpty()) {
            Map<String, List<Map<String, String>>> propsByDomain = new LinkedHashMap<>();
            for (Map<String, String> prop : dataProps) {
                Object domainRaw = ((java.util.Map<?, ?>) prop).get("domain");
                java.util.List<String> domains = extractIrisFromDomainExpr(domainRaw);
                for (String domain : domains) {
                    propsByDomain.computeIfAbsent(domain, k -> new ArrayList<>()).add(prop);
                }
            }
            List<ObjectType> objectTypes = ontologyService.findObjectTypes(id);
            // 精确匹配 + 三层 fallback（与 /import 端点逻辑一致，防止属性因 domain 不匹配被丢弃）
            attachDataPropsToClasses(propsByDomain, objectTypes);
            for (ObjectType objType : objectTypes) {
                if (objType.getPropertiesJson() != null) {
                    ontologyService.updateObjectType(objType.getId(), objType);
                }
            }
        }
        // ★ 保存业务规则 — 先从 TTL 解析 SWRL 规则，避免 JSON 中的空壳 metadata 被误存为 CONDITION
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) extractionData.get("rules");

        // 1. 用 Jena 解析 TTL，收集其中 swrl:Imp 的 label 和 IRI，用于判断 JSON rule 是否为 SWRL metadata stub
        java.util.Map<String, String> swrlImpLabelByIri = new java.util.LinkedHashMap<>();   // localName → label
        java.util.Set<String> swrlImpLabels = new java.util.HashSet<>();                     // all labels
        try {
            Model ttlModel = ModelFactory.createDefaultModel();
            ttlModel.read(new java.io.ByteArrayInputStream(ttlContent.getBytes(StandardCharsets.UTF_8)), null, "TURTLE");
            String swrlNs = "http://www.w3.org/2003/11/swrl#";
            java.util.List<org.apache.jena.rdf.model.Resource> imps = ttlModel
                    .listResourcesWithProperty(org.apache.jena.vocabulary.RDF.type, ttlModel.getResource(swrlNs + "Imp"))
                    .toList();
            for (org.apache.jena.rdf.model.Resource imp : imps) {
                String localName = extractLocalName(imp.getURI());
                String label = getStringValue(ttlModel, imp, "http://www.w3.org/2000/01/rdf-schema#label");
                if (label != null && !label.isBlank()) {
                    swrlImpLabelByIri.put(localName, label);
                    swrlImpLabels.add(label);
                }
            }
        } catch (Exception e) {
            log.warn("TTL 预解析 SWRL 规则失败（不影响保存）: {}", e.getMessage());
        }

        // 2. 从 TTL 中直接提取 SWRL 规则到 DB（先于 JSON rules 处理，确保 SWRL 规则被正确创建）
        int ttlSwrlCount = 0;
        try {
            Model ttlModelForSwrl = ModelFactory.createDefaultModel();
            ttlModelForSwrl.read(new java.io.ByteArrayInputStream(ttlContent.getBytes(StandardCharsets.UTF_8)), null, "TURTLE");
            ttlSwrlCount = extractAndPersistSwrlRules(ttlModelForSwrl, id);
            if (ttlSwrlCount > 0) {
                log.info("从 TTL 提取了 {} 条 SWRL 规则到 DB", ttlSwrlCount);
            }
        } catch (Exception e) {
            log.warn("从 TTL 提取 SWRL 规则失败（不影响保存）: {}", e.getMessage());
        }

        // ★ SWRL 数量一致性校验：JSON rules 数组长度 vs TTL swrl:Imp 实际提取数
        int jsonRulesCount = rules != null ? rules.size() : 0;
        if (jsonRulesCount > 0 && ttlSwrlCount != jsonRulesCount) {
            log.warn("SWRL规则数量不一致(doSaveExtraction): JSON rules={}条, TTL swrl:Imp提取={}个, 差异={}. " +
                    "可能原因: LLM遗漏规则、TTL语法错误导致Jena解析丢失、或JSON中存在空壳规则。",
                    jsonRulesCount, ttlSwrlCount, jsonRulesCount - ttlSwrlCount);
        } else if (jsonRulesCount > 0) {
            log.info("SWRL规则数量一致(doSaveExtraction): JSON rules={}条, TTL swrl:Imp={}个 ✓",
                    jsonRulesCount, ttlSwrlCount);
        }

        // 3. 处理 JSON rules：跳过 metadata-only stub，只保存有实际 condition/action/swrlRule 的规则
        if (rules != null) {
            java.util.Set<String> usedRuleNames = new java.util.HashSet<>();
            // 将已从 TTL 提取的 SWRL 规则名称加入去重集合
            try {
                java.util.List<BusinessRule> existingSwrlRules = ruleService.findByOntologyId(id).stream()
                        .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                        .collect(java.util.stream.Collectors.toList());
                for (BusinessRule r : existingSwrlRules) {
                    if (r.getName() != null) usedRuleNames.add(r.getName());
                }
            } catch (Exception ignored) {}

            for (Map<String, Object> rule : rules) {
                String ruleName = resolveRuleName(rule);
                String ruleIri = rule.get("iri") != null ? rule.get("iri").toString().replaceFirst("^:", "") : "";
                String swrlRuleField = rule.get("swrlRule") != null ? rule.get("swrlRule").toString() : null;
                String jsonDescription = rule.get("description") != null ? rule.get("description").toString() : null;
                Object conditionObj = rule.get("condition");
                Object actionObj = rule.get("action");
                boolean hasSwrlExpr = swrlRuleField != null && !swrlRuleField.isBlank();
                boolean hasCondition = conditionObj != null && !conditionObj.toString().isBlank();
                boolean hasAction = actionObj != null && !actionObj.toString().isBlank();

                // ★ 如果 JSON rule 没有任何实质内容（无 swrlRule、无 condition、无 action），
                //    仅当它与已从 TTL 提取的规则同名/同 IRI（即 metadata stub 重复）时才跳过；
                //    否则它是「降级纪律」产生的非 SWRL 规则（唯一性/聚合/映射等），必须保留
                //    （后续用 description 回退为 swrlRule 展示）。
                if (!hasSwrlExpr && !hasCondition && !hasAction) {
                    boolean matchedInTtl = false;
                    if (ttlSwrlCount > 0 && (ruleName != null || !ruleIri.isEmpty())) {
                        if (usedRuleNames.contains(ruleName) || usedRuleNames.contains(ruleIri)) {
                            matchedInTtl = true;
                        } else if (!ruleIri.isEmpty() && swrlImpLabelByIri.containsKey(ruleIri)) {
                            matchedInTtl = true;
                        }
                    }
                    if (matchedInTtl) {
                        log.debug("跳过 SWRL metadata stub: name={}, iri={}", ruleName, ruleIri);
                        continue;
                    }
                    log.info("保存空白 SWRL 规则(降级纪律/描述回退): name={}, iri={}", ruleName, ruleIri);
                }

                // 以下为原有逻辑：保存有实际内容的非 stub 规则
                String uniqueName = ruleName;
                int counter = 2;
                while (usedRuleNames.contains(uniqueName)) {
                    uniqueName = ruleName + "-" + counter;
                    counter++;
                }
                usedRuleNames.add(uniqueName);
                String ruleType = rule.getOrDefault("type", "CONDITION").toString();
                if (hasSwrlExpr) {
                    ruleType = "SWRL";
                }
                // 本体提取的规则元数据（无swrlExpr也无condition/action）必然是SWRL规则
                if (!hasSwrlExpr && !hasCondition && !hasAction && (ruleName != null || !ruleIri.isEmpty())) {
                    ruleType = "SWRL";
                }

                // ★ SWRL 规则表达式回退策略：
                //   当 JSON 未提供 swrlRule 且 TTL 解析失败时，使用自然语言描述作为 SWRL 表达式，
                //   避免 SWRL 列在前端显示为空。
                String effectiveSwrlRule = swrlRuleField;
                if ((effectiveSwrlRule == null || effectiveSwrlRule.isBlank())
                        && "SWRL".equalsIgnoreCase(ruleType)
                        && jsonDescription != null && !jsonDescription.isBlank()) {
                    effectiveSwrlRule = jsonDescription;
                    log.info("SWRL规则使用描述作为表达式回退: name={}, desc前80字={}",
                            uniqueName, jsonDescription.substring(0, Math.min(80, jsonDescription.length())));
                }

                String involvedClasses = null;
                Object involvedClassesObj = rule.get("involvedClasses");
                if (involvedClassesObj != null) {
                    involvedClasses = involvedClassesObj instanceof String ? involvedClassesObj.toString() : objectMapper.writeValueAsString(involvedClassesObj);
                }
                // ★ 降级规则（swrlRule 置空）LLM 不输出 involvedClasses 字段，从 name/description 反查涉及的类，
                //    使其能在对象类型的「关联规则」中可见（与 extractAndPersistSwrlRules 的桩规则反查对齐）。
                if ((involvedClasses == null || involvedClasses.isBlank() || "[]".equals(involvedClasses))
                        && (ruleName != null || jsonDescription != null)) {
                    java.util.List<String> derivedClasses = deriveInvolvedClassesFromJson(
                            ((ruleName != null ? ruleName : "") + " "
                                    + (jsonDescription != null ? jsonDescription : "")).trim(),
                            classes);
                    if (!derivedClasses.isEmpty()) {
                        try {
                            involvedClasses = objectMapper.writeValueAsString(derivedClasses);
                            log.info("降级规则反查涉及类: name={}, classes={}", ruleName, derivedClasses);
                        } catch (Exception ignored) {}
                    }
                }
                String involvedDataProperties = null;
                Object involvedDataPropertiesObj = rule.get("involvedDataProperties");
                if (involvedDataPropertiesObj != null) {
                    involvedDataProperties = involvedDataPropertiesObj instanceof String ? involvedDataPropertiesObj.toString() : objectMapper.writeValueAsString(involvedDataPropertiesObj);
                }
                BusinessRule businessRule = BusinessRule.builder()
                        .ontologyId(id)
                        .name(uniqueName)
                        .description(jsonDescription)
                        .type(BusinessRule.RuleType.valueOf(ruleType.toUpperCase()))
                        .conditionJson(rule.get("condition") != null ? rule.get("condition").toString() : null)
                        .actionJson(rule.get("action") != null ? rule.get("action").toString() : null)
                        .swrlRule(effectiveSwrlRule)
                        .involvedClasses(involvedClasses)
                        .involvedDataProperties(involvedDataProperties)
                        .source("自动提取")
                        .confidence(1.0)
                        .status(BusinessRule.RuleStatus.DRAFT)
                        .build();
                try {
                    ruleService.create(businessRule);
                } catch (com.ontomind.common.exception.BusinessException ex) {
                    if (ex.getMessage() != null && ex.getMessage().contains("相同的 SWRL 规则表达式已存在")) {
                        log.warn("跳过重复 SWRL 规则 (TTL导入): name={}, iri={}, reason={}",
                                uniqueName, ruleIri, ex.getMessage());
                        continue;
                    } else {
                        throw ex;
                    }
                }
            }
        }

        // 4. ★ 用 JSON rules 中的 label/description 丰富已从 TTL 提取的 SWRL 规则
        if (rules != null && ttlSwrlCount > 0) {
            try {
                java.util.List<BusinessRule> swrlRules = ruleService.findByOntologyId(id).stream()
                        .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                        .collect(java.util.stream.Collectors.toList());
                for (BusinessRule swrlRule : swrlRules) {
                    for (Map<String, Object> jsonRule : rules) {
                        String jsonLabel = resolveRuleName(jsonRule);
                        String jsonIri = jsonRule.get("iri") != null ? jsonRule.get("iri").toString().replaceFirst("^:", "") : "";
                        // 通过 IRI 或 label 匹配
                        boolean matched = false;
                        if (!jsonIri.isEmpty() && swrlRule.getName() != null) {
                            String swrlName = swrlRule.getName();
                            // 精确匹配 JSON iri
                            if (swrlName.equals(jsonIri) || swrlName.equals(jsonLabel)) {
                                matched = true;
                            }
                            // 匹配 TTL 中的 rdfs:label
                            String ttlLabel = swrlImpLabelByIri.get(jsonIri);
                            if (ttlLabel != null && swrlName.equals(ttlLabel)) {
                                matched = true;
                            }
                        }
                        if (!matched && jsonLabel != null && jsonLabel.equals(swrlRule.getName())) {
                            matched = true;
                        }
                        if (matched) {
                            // 补充描述：JSON description 有完整业务逻辑+参考来源，始终覆盖 TTL rdfs:comment 的短名
                            Object jsonDesc = jsonRule.get("description");
                            if (jsonDesc != null && !jsonDesc.toString().isBlank()) {
                                String newDesc = jsonDesc.toString();
                                log.info("规则描述覆盖: name={}, TTL原描述={}, JSON新描述前80字={}",
                                        swrlRule.getName(),
                                        swrlRule.getDescription() != null ? swrlRule.getDescription().substring(0, Math.min(60, swrlRule.getDescription().length())) : "null",
                                        newDesc.substring(0, Math.min(80, newDesc.length())));
                                swrlRule.setDescription(newDesc);
                            } else {
                                log.warn("规则描述未覆盖: name={}, JSON description 为空或缺失", swrlRule.getName());
                            }
                            // 用 JSON 中的中文 label 作为名称
                            if (jsonLabel != null && !jsonLabel.isBlank() && !jsonLabel.equals(swrlRule.getName())) {
                                swrlRule.setName(jsonLabel);
                            }
                            ruleService.update(swrlRule.getId(), swrlRule);
                            break;
                        }
                    }
                }
                log.info("已用 JSON metadata 丰富 {} 条 SWRL 规则", swrlRules.size());
            } catch (Exception e) {
                log.warn("丰富 SWRL 规则 metadata 失败（不影响保存）: {}", e.getMessage());
            }
        }

        // 从数据库数据重新生成 TTL，确保 TTL 文件与数据库一致（LLM 生成的 TTL 可能遗漏 rdfs:subClassOf 等）
        syncTtlFromDb(id);

        // ★ 回传 SWRL domain 校验告警给前端展示
        saved.setWarnings(swrlWarnings);

        // ★ 派生 SHACL 形状（结构性约束 + LLM 业务约束），绑定 ontologyId，闭合「Markdown→本体→实例化→校验」链路
        persistDerivedShaclShape(id, saved.getName(), extractionData);

        return Result.success(saved);
    }

    /**
     * 从 Markdown 提取结果派生 SHACL 形状并绑定到 ontologyId，闭合「Markdown→本体→实例化→校验」端到端链路。
     * 结构性约束（datatype/class/minCount）确定性派生；LLM 业务约束（shaclConstraints）合并。
     * 失败仅记日志，绝不阻断本体保存。
     */
    private void persistDerivedShaclShape(String ontologyId, String name, Map<String, Object> extractionData) {
        if (ontologyId == null || ontologyId.isBlank()) {
            return;
        }
        try {
            String shapesTtl = ShaclShapeGenerator.generate(extractionData);
            if (shapesTtl == null || shapesTtl.isBlank()) {
                log.info("提取结果无类/属性，跳过 SHACL 形状派生: ontologyId={}", ontologyId);
                return;
            }
            String shapeName = (name == null || name.isBlank() ? "自动派生" : name) + " SHACL 形状";
            shaclShapeService.upsertForOntology(ontologyId, shapeName, shapesTtl);
            log.info("已派生 SHACL 形状并绑定 ontologyId={}: {} 字符", ontologyId, shapesTtl.length());
        } catch (Exception e) {
            log.warn("派生 SHACL 形状失败（不影响本体保存）: ontologyId={}, error={}", ontologyId, e.getMessage());
        }
    }

    @GetMapping("/{id}/ttl")
    @Operation(summary = "获取本体 TTL 内容")
    public Result<String> getTtlContent(@PathVariable String id) throws IOException {
        Ontology ontology = ontologyService.findById(id);
        if (ontology.getTtlPath() == null || !Files.exists(Paths.get(ontology.getTtlPath()))) {
            return Result.success("");
        }
        return Result.success(Files.readString(Paths.get(ontology.getTtlPath()), StandardCharsets.UTF_8));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/ttl")
    @Operation(summary = "更新本体 TTL 内容")
    public Result<Void> updateTtlContent(@PathVariable String id, @RequestBody Map<String, String> body) {
        Ontology ontology = ontologyService.findById(id);
        String content = body.get("content");
        if (content == null || content.trim().isEmpty()) {
            return Result.error("content 字段不能为空");
        }
        // ★ 合法性校验：非法 TTL 不落盘、不同步（避免编辑内容被后续重建静默覆盖）
        String ttlParseErr = ttlParseError(content);
        if (ttlParseErr != null) {
            return Result.error("TTL 语法/结构非法，未保存: " + ttlParseErr);
        }
        // 确定 TTL 文件存储路径
        Path ttlPath;
        if (ontology.getTtlPath() != null && !ontology.getTtlPath().isBlank()) {
            ttlPath = Paths.get(ontology.getTtlPath());
        } else {
            ttlPath = Paths.get(storageBaseDir, "ttl", id + ".ttl");
            ontology.setTtlPath(ttlPath.toString());
            ontologyService.update(id, ontology);
        }
        try {
            Files.createDirectories(ttlPath.getParent());
            Files.writeString(ttlPath, content, StandardCharsets.UTF_8);
            // 先按编辑后的内容归档；随后 syncTtlFromDb 的规范化结果会再次覆盖归档
            ttlArchiveService.archive(ontology, content);
            log.info("TTL 文件已更新: {} ({} bytes)", id, content.length());
            // 同步更新 TDB2 中的三元组数据
            try {
                reasoningService.loadTtlContent(resolveTenantId(id), content, id);
                ontology.setInstantiated(true);
                ontologyService.update(id, ontology);
                log.info("TTL 更新后已重新加载到TDB2: id={}", id);
            } catch (Exception tdb2Ex) {
                log.warn("TTL 已更新但重新加载TDB2失败: id={}, error={}", id, tdb2Ex.getMessage());
            }
            // 从 TTL 文件同步数据库记录（ObjectType / LinkType / propertiesJson）
            syncDbFromTtl(id);
            // 从 DB 重新生成 TTL 文件，消除重复声明并确保关系完整
            syncTtlFromDb(id);
            return Result.success();
        } catch (IOException e) {
            log.error("TTL 文件写入失败: path={}, error={}", ttlPath, e.getMessage(), e);
            return Result.error("TTL 文件保存失败: " + e.getMessage());
        }
    }

    @GetMapping("/{id}/swrl-collision")
    @Operation(summary = "检测 SWRL 原子撞车", description = "检测 TTL 中同一 BuiltinAtom 是否有多份 swrl:builtin（旧 SWRL 段未清干净导致）")
    public Result<Map<String, Object>> detectSwrlCollision(@PathVariable String id) {
        Ontology ontology = ontologyService.findById(id);
        if (ontology.getTtlPath() == null || !Files.exists(Paths.get(ontology.getTtlPath()))) {
            return Result.success(Map.of("hasCollision", false, "atoms", java.util.List.of()));
        }
        try {
            String ttl = Files.readString(Paths.get(ontology.getTtlPath()), StandardCharsets.UTF_8);
            java.util.List<String> atoms = detectSwrlAtomCollision(ttl);
            return Result.success(Map.of("hasCollision", !atoms.isEmpty(), "atoms", atoms));
        } catch (IOException e) {
            return Result.error("读取 TTL 失败: " + e.getMessage());
        }
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/rebuild-swrl")
    @Operation(summary = "重建 SWRL 段", description = "以 DB 中的 BusinessRule 为权威源重建 TTL 的 SWRL 段，清除撞车的旧原子")
    public Result<Map<String, Object>> rebuildSwrlSection(@PathVariable String id) {
        try {
            Ontology ontology = ontologyService.findById(id);
            if (ontology.getTtlPath() == null || !Files.exists(Paths.get(ontology.getTtlPath()))) {
                return Result.error("本体无 TTL 文件");
            }
            Path ttlPath = Paths.get(ontology.getTtlPath());
            String ttl = Files.readString(ttlPath, StandardCharsets.UTF_8);
            String rebuilt = regenerateSwrlSection(ttl, id);
            // DB 无 SWRL 规则时 regenerateSwrlSection 原样返回，无需重建、也无需重载 TDB2。
            // 用 success + rebuilt=false 而非 error：前端拦截器只对 HTTP 4xx/5xx 抛错，Result.error 会被静默吞掉。
            if (rebuilt == null || rebuilt.equals(ttl)) {
                return Result.success(Map.of("rebuilt", false, "remainingCollision", 0,
                        "message", "当前无 SWRL 规则可重建（DB 中无 SWRL 类型规则）"));
            }
            Files.writeString(ttlPath, rebuilt, StandardCharsets.UTF_8);
            ttlArchiveService.archiveFromFile(ontology);
            log.info("SWRL 段已重建: id={}, 长度 {} -> {}", id, ttl.length(), rebuilt.length());
            // 同步 TDB2（重建后的干净 SWRL 段）
            try {
                reasoningService.loadTtlContent(resolveTenantId(id), rebuilt, id);
                ontology.setInstantiated(true);
                ontologyService.update(id, ontology);
            } catch (Exception tdb2Ex) {
                log.warn("SWRL 重建后重载 TDB2 失败: id={}, error={}", id, tdb2Ex.getMessage());
            }
            // 同步 DB 记录（ObjectType / LinkType / propertiesJson）
            syncDbFromTtl(id);
            // 重建后再次检测，确认撞车已清除
            java.util.List<String> after = detectSwrlAtomCollision(rebuilt);
            return Result.success(Map.of("rebuilt", true, "remainingCollision", after.size()));
        } catch (IOException e) {
            log.error("重建 SWRL 段失败: {}", e.getMessage(), e);
            return Result.error("重建 SWRL 段失败: " + e.getMessage());
        }
    }

    @PostMapping("/{id}/hermit-reason")
    @Operation(summary = "Pellet OWL 2 DL 推理验证", description = "使用 Pellet 推理器执行完整语义推理：一致性检查、分类、发现隐含关系（兼容旧路径，内部已统一为 Pellet）")
    public Result<Map<String, Object>> hermitReason(@PathVariable String id) {
        // HermiT 已移除，统一使用 Pellet（功能完全覆盖且多出数据类型诊断）
        return pelletReason(id);
    }

    @PostMapping("/{id}/pellet-reason")
    @Operation(summary = "Pellet OWL 2 DL 推理验证", description = "使用 Pellet 推理器执行完整语义推理：一致性检查、分类、发现隐含关系")
    public Result<Map<String, Object>> pelletReason(@PathVariable String id) {
        try {
            Ontology ontology = ontologyService.findById(id);
            var objectTypes = ontologyService.findObjectTypes(id);
            var linkTypes = ontologyService.findLinkTypes(id);

            ReasoningService.HermiTCheckResult result =
                    reasoningService.checkConsistencyWithPellet(ontology, objectTypes, linkTypes);

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("consistent", result.isConsistent());
            response.put("inconsistencies", result.getInconsistencies());
            response.put("unsatisfiableClasses", result.getUnsatisfiableClasses());
            response.put("inferredHierarchy", result.getInferredHierarchy());
            response.put("inferredPropertyHierarchy", result.getInferredPropertyHierarchy());
            response.put("equivalentClasses", result.getEquivalentClasses());
            response.put("disjointClasses", result.getDisjointClasses());
            response.put("inferredSuperClasses", result.getInferredSuperClasses());
            response.put("totalIndividuals", result.getTotalIndividuals());
            response.put("inferredIndividualTypes", result.getInferredIndividualTypes());
            response.put("classInstances", result.getClassInstances());
            response.put("propertyCharacteristics", result.getPropertyCharacteristics());
            response.put("inverseProperties", result.getInverseProperties());
            response.put("equivalentProperties", result.getEquivalentProperties());
            response.put("inferredDataPropertyHierarchy", result.getInferredDataPropertyHierarchy());
            response.put("dataPropertyDomains", result.getDataPropertyDomains());
            response.put("swrlRuleResults", result.getSwrlRuleResults());
            response.put("totalClasses", result.getTotalClasses());
            response.put("totalObjectProperties", result.getTotalObjectProperties());
            response.put("totalDatatypeProperties", result.getTotalDatatypeProperties());
            response.put("totalAxioms", result.getTotalAxioms());
            response.put("reasonerName", result.getReasonerName());
            response.put("reasonerVersion", result.getReasonerVersion());
            response.put("preparationTimeMs", result.getPreparationTimeMs());
            return Result.success(response);
        } catch (Exception e) {
            log.error("Pellet 推理失败", e);
            return Result.error("Pellet 推理失败: " + e.getMessage());
        }
    }

    @PostMapping("/{id}/sparql")
    @Operation(summary = "执行 SPARQL 查询/更新",
            description = "对已实例化的本体执行 SPARQL 查询，或执行 SPARQL 1.1 Update（INSERT DATA / DELETE DATA / DELETE WHERE / DELETE-INSERT WHERE）——"
                    + "更新语句自动限定在当前命名图内，走 TDB2 写事务并刷新概览统计")
    public Result<Map<String, Object>> executeSparql(@PathVariable String id, @RequestBody Map<String, String> body) {
        String query = body.get("query");
        if (query == null || query.isBlank()) {
            return Result.success(Map.of("variables", List.of(), "bindings", List.of()));
        }

        ResolvedModel rm = resolveModelName(id);
        String effectiveModelName = rm.modelName();
        Optional<InstantiationTask> completedTask = rm.task();
        Optional<OntologyInstance> instanceOpt = rm.instance();

        // 租户优先取已解析实例/任务的 tenantId（前端传的是 instanceId，resolveModelName 已按 ID 定位到
        // 权威实例；jenaModelName/ontologyId 路径则定位到 COMPLETED 实例化任务，两者 tenantId 一致——
        // 任务创建时校验过 task.tenantId == instance.tenantId）。不要经 resolveTenantId 再按 graphUri
        // 反查 findByGraphUri：graphUri 含中文或同名实例撞图（非唯一）时 findByGraphUri 会抛
        // IncorrectResultSize 被静默吞掉回退 "default"，导致读错租户的 TDB2 目录、命名图为空
        // （「查询失败，未加载到tdb2」）。
        String effectiveTenantId;
        if (instanceOpt.isPresent()
                && instanceOpt.get().getTenantId() != null
                && !instanceOpt.get().getTenantId().isBlank()) {
            effectiveTenantId = instanceOpt.get().getTenantId();
        } else if (completedTask.isPresent()
                && completedTask.get().getTenantId() != null
                && !completedTask.get().getTenantId().isBlank()) {
            effectiveTenantId = completedTask.get().getTenantId();
        } else {
            effectiveTenantId = resolveTenantId(effectiveModelName);
        }

        // SPARQL 1.1 Update（INSERT DATA / DELETE DATA / DELETE WHERE / DELETE{...}INSERT{...}WHERE 等）
        // 必须走 Update 通道：QueryFactory 只认查询语法，更新语句会被当成语法错误拒掉（这正是面板里
        // 手写增删改一律报错的根因）。UpdateFactory 解析成功即判定为更新语句。
        boolean isUpdate;
        try {
            UpdateFactory.create(query);
            isUpdate = true;
        } catch (Exception notAnUpdate) {
            isUpdate = false;
        }
        if (isUpdate) {
            ReasoningService.SparqlQueryResult updateResult =
                    reasoningService.executeSparqlUpdate(effectiveTenantId, effectiveModelName, query);
            Map<String, Object> updateBody = new HashMap<>();
            updateBody.put("update", true);
            updateBody.put("variables", List.of());
            updateBody.put("bindings", List.of());
            updateBody.put("success", updateResult.isSuccess());
            if (updateResult.isSuccess()) {
                updateBody.put("message", "SPARQL 更新执行成功（已写入命名图 " + effectiveModelName + "）");
                // 直写绕过实例化流水线，概览统计缓存（result_info）必须标记陈旧并后台重算
                overviewStatsService.onGraphMutated(effectiveModelName, effectiveTenantId);
            } else {
                updateBody.put("error", updateResult.getErrorMessage());
                updateBody.put("message", updateResult.getErrorMessage());
            }
            return Result.success(updateBody);
        }

        ReasoningService.SparqlQueryResult queryResult = reasoningService.executeSparqlQuery(effectiveTenantId, effectiveModelName, query);

        // 如果查询失败（模型为空），尝试自动加载 TTL 到 TDB2
        // 注意：如果请求是通过 instanceId 进来的，说明已有实例管理其数据生命周期，
        // 不应自动重载（用户可能已显式清空数据，自动重载会破坏清空操作的结果）
        if (!queryResult.isSuccess() && queryResult.getErrorMessage() != null
                && queryResult.getErrorMessage().contains("本体未加载到 TDB2")) {
            if (instanceOpt.isPresent()) {
                log.info("实例 {} (graphUri={}) 的 TDB2 命名图为空（数据可能已被清空），跳过自动加载",
                        instanceOpt.get().getId(), effectiveModelName);
            } else {
                // 解析真正的本体 ID：id 可能是 jenaModelName 或 ontologyId
                String ontologyId = id;
                if (completedTask.isPresent() && completedTask.get().getOntologyId() != null
                        && !completedTask.get().getOntologyId().isBlank()) {
                    ontologyId = completedTask.get().getOntologyId();
                }
                log.warn("本体 {} 在命名图 {} 中未找到，尝试自动加载 TTL 到 TDB2", ontologyId, effectiveModelName);
                try {
                    Ontology ont = ontologyService.findById(ontologyId);
                    if (ont.getTtlPath() != null && Files.exists(Paths.get(ont.getTtlPath()))) {
                        String ttl = Files.readString(Paths.get(ont.getTtlPath()), StandardCharsets.UTF_8);
                        reasoningService.loadTtlContent(effectiveTenantId, ttl, effectiveModelName);
                        ont.setInstantiated(true);
                        ontologyService.update(ontologyId, ont);
                        log.info("本体自动加载到TDB2成功，重新执行查询: ontologyId={}, modelName={}", ontologyId, effectiveModelName);
                        queryResult = reasoningService.executeSparqlQuery(effectiveTenantId, effectiveModelName, query);
                    }
                } catch (NotFoundException e) {
                    log.warn("本体自动加载TDB2失败，本体未找到: ontologyId={}", ontologyId);
                } catch (Exception autoEx) {
                    log.warn("本体自动加载TDB2失败: ontologyId={}, error={}", ontologyId, autoEx.getMessage());
                }
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("variables", queryResult.getVariables());
        result.put("bindings", queryResult.getResults());
        result.put("success", queryResult.isSuccess());
        if (!queryResult.isSuccess()) {
            result.put("error", queryResult.getErrorMessage());
        }
        return Result.success(result);
    }

    /**
     * TDB2 命名图解析结果：instanceId / jenaModelName / ontologyId / taskId 多种入参 → 实际命名图 + 关联的 COMPLETED 实例化任务。
     */
    private record ResolvedModel(String modelName, Optional<InstantiationTask> task, Optional<OntologyInstance> instance) {}

    /**
     * 解析 TDB2 命名图名称：支持 instanceId、jenaModelName、ontologyId、taskId 多种形式。
     * 0. 先按 instanceId 查找（新设计：租户+实例 → graphUri）
     * 1. 再按 jenaModelName 查找（前端 DataBrowser 传入的是 jenaModelName）
     * 2. 再按 ontologyId 查找（API 调用可能传入 ontologyId）
     * 3. 最后直接使用入参作为命名图名称（兼容旧数据和 TBox 查询）
     */
    private ResolvedModel resolveModelName(String id) {
        String effectiveModelName = null;
        Optional<InstantiationTask> completedTask = Optional.empty();

        // 尝试作为 instanceId 查找
        Optional<OntologyInstance> instanceOpt = instanceRepository.findById(id);
        if (instanceOpt.isPresent()) {
            effectiveModelName = instanceOpt.get().getGraphUri();
            log.info("通过 instanceId 找到本体实例 {} (tenant={})，使用 graphUri: {}",
                    instanceOpt.get().getId(), instanceOpt.get().getTenantId(), effectiveModelName);
        }

        // 尝试作为 jenaModelName 查找
        if (effectiveModelName == null) {
            List<InstantiationTask> tasksByJena = instantiationTaskRepository.findByJenaModelName(id);
            completedTask = tasksByJena.stream()
                    .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                    .findFirst();
            if (completedTask.isPresent()) {
                effectiveModelName = completedTask.get().getJenaModelName();
                log.info("通过 jenaModelName 找到实例化任务 {} (v{})，使用 TDB2 模型: {}",
                        completedTask.get().getId(), completedTask.get().getVersion(), effectiveModelName);
            }
        }

        // 尝试作为 ontologyId 查找
        if (effectiveModelName == null) {
            List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(id);
            completedTask = tasks.stream()
                    .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                    .max(Comparator.comparing(InstantiationTask::getVersion,
                            Comparator.nullsLast(Comparator.reverseOrder())));
            if (completedTask.isPresent()) {
                effectiveModelName = completedTask.get().getJenaModelName();
                if (effectiveModelName == null || effectiveModelName.isBlank()) {
                    effectiveModelName = "inst_" + completedTask.get().getId();
                }
                log.info("通过 ontologyId 找到实例化任务 {} (v{})，使用 TDB2 模型: {}",
                        completedTask.get().getId(), completedTask.get().getVersion(), effectiveModelName);
            }
        }

        // 未找到实例化任务时，直接使用入参作为命名图名称
        if (effectiveModelName == null) {
            effectiveModelName = id;
            log.info("未找到实例/任务，直接使用入参作为 TDB2 命名图: {}", id);
        }

        return new ResolvedModel(effectiveModelName, completedTask, instanceOpt);
    }

    @GetMapping("/{id}/overview-stats")
    @Operation(summary = "本体知识库概览统计", description = "优先读 COMPLETED 任务的 result_info 持久化统计；无任务存量库在线同步计算；缺失字段为 null 由前端回退到 SPARQL。" +
            "refresh=true 时强制重算全部统计（含按类统计），先标记陈旧返回 classStats=null，前端据此轮询新值")
    public Result<Map<String, Object>> getOverviewStats(@PathVariable String id,
                                                        @RequestParam(value = "refresh", required = false, defaultValue = "false") boolean refresh) {
        ResolvedModel rm = resolveModelName(id);
        String modelName = rm.modelName();

        // IAM 实例级读授权：概览统计含实例/类计数等数据派生元信息，与 /sparql 同口径鉴权，
        // 否则未授权主体可绕过 /sparql 直接读统计（横向越权读计数）。
        sparqlGuard.checkInstanceRead(resolveTenantId(modelName), modelName);

        // 找到 COMPLETED 实例化任务（instanceId 解析路径不填充 task，这里按命名图补齐）
        Optional<InstantiationTask> taskOpt = rm.task();
        if (taskOpt.isEmpty()) {
            taskOpt = instantiationTaskRepository.findByJenaModelName(modelName).stream()
                    .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                    .max(Comparator.comparing(InstantiationTask::getVersion,
                            Comparator.nullsLast(Comparator.reverseOrder())));
        }
        Long triplesCount = null;
        Long instanceCount = null;
        Integer classCount = null;
        List<Map<String, String>> classStats = null;
        if (taskOpt.isEmpty()) {
            // 找不到 COMPLETED 任务（存量种子实例如「默认实例」从无任务，或任务被回滚/非 COMPLETED）：
            // result_info 无值可读、也无法后台回填，改为在线同步计算返回。此类库通常很小（秒级），
            // 用短超时快速失败；超大无任务库属异常，超时返回 null 交由前端在线兜底。
            log.warn("概览统计: 未找到 COMPLETED 实例化任务（modelName={}），在线兜底计算", modelName);
            String tenantId = resolveTenantId(modelName);
            triplesCount = overviewStatsService.queryCount(tenantId, modelName,
                    "SELECT (COUNT(*) AS ?total) WHERE {\n  ?s ?p ?o .\n}", OVERVIEW_INLINE_TIMEOUT_MS);
            // 无法判定 TTL/DB 模式，实例总数按去重实例计（TTL 可能一实例多业务类型，DB 同样正确；小库代价可忽略）
            instanceCount = overviewStatsService.queryCount(tenantId, modelName,
                    "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n\n"
                            + "SELECT (COUNT(DISTINCT ?instance) AS ?total) WHERE {\n  ?instance a ?type .\n"
                            + "  FILTER(!isBlank(?instance))\n  FILTER(isIRI(?type))\n"
                            + "  FILTER(!STRSTARTS(STR(?type), \"http://www.w3.org/\"))\n"
                            + "  FILTER(!STRSTARTS(STR(?type), \"urn:ontomind:\"))\n}",
                    OVERVIEW_INLINE_TIMEOUT_MS);
            classStats = overviewStatsService.queryClassStats(tenantId, modelName, OVERVIEW_INLINE_TIMEOUT_MS);
            classCount = classStats != null ? classStats.size() : null;
        } else {
            InstantiationTask task = taskOpt.get();
            Map<String, Object> ri = overviewStatsService.parseResultInfo(task);
            triplesCount = OverviewStatsService.toLong(ri.get("triplesCount"));
            instanceCount = OverviewStatsService.toLong(ri.get("instanceCount"));
            classCount = OverviewStatsService.toInt(ri.get("classCount"));
            classStats = overviewStatsService.parseClassStats(ri);
            // 重算/回填的权威租户用任务自身的 tenantId（任务创建时已校验 task.tenantId == instance.tenantId），
            // 不要经 resolveTenantId 按 graphUri 反查：中文图名或同名实例撞图时 findByGraphUri 会失败/非唯一
            // 回退 default，读错租户 TDB2 目录导致重算空结果，「刷新」永远不生效。
            final String taskTenantId = (task.getTenantId() != null && !task.getTenantId().isBlank())
                    ? task.getTenantId() : resolveTenantId(modelName);

            if (refresh) {
                // 手动「刷新」：强制重算全部统计（含按类统计），先标记陈旧隐藏旧按类统计，
                // 前端拿到 classStats=null 走轮询，重算完成后自动填新值；三项计数保留持久化旧值
                // （陈旧数字远好过空白，且大库在线 COUNT 兜底会超时）。
                overviewStatsService.forceRefreshAsync(task.getId(), taskTenantId, modelName);
                classStats = null;
            } else {
                // 实例命名图被 knowledge_update / apply-update 直写后，持久化统计会陈旧（写入入口已置 statsStaleAt）。
                // 陈旧期间不返回旧按类统计——否则用户看到的是写入前的类实例数（48 条实例仍显示 24 的根因）；
                // 但保留 classCount 非空，前端据此走「只轮询、不跑在线 GROUP BY」分支（大库在线聚合会超时/OOM），
                // 后台重算完成后轮询自动拿到新值。超过兜底时长仍未算成功则回退展示旧值，避免前端永久空表。
                Long staleAt = overviewStatsService.staleAt(ri);
                if (staleAt != null) {
                    boolean recent = System.currentTimeMillis() - staleAt <= OVERVIEW_STALE_HIDE_MAX_MS;
                    if (recent) {
                        classStats = null;
                    }
                    // 带冷却的重试：重算失败可自愈，又不会让前端每 3s 轮询都把大库重扫一遍
                    overviewStatsService.requestRefreshIfIdle(
                            task.getId(), taskTenantId, modelName);
                } else if (instanceCount == null || classCount == null) {
                    // 已加载但缺少实例/类统计（老实例 / 数据源构建后追加数据未回写）时，触发一次性后台回填。
                    // 缺失项返回 null 让前端回退在线 COUNT；回填完成后下次刷新即为持久化精确值。
                    // triplesCount 若有持久化值则保留：以前三项一起作废，用户点「刷新」后三元组总数会显示 "-"，
                    // 且大库在线 COUNT(*) 兜底超时后永远是 "-"；陈旧数字远好过空白。
                    overviewStatsService.backfillMissingAsync(
                            task.getId(), taskTenantId, modelName);
                    instanceCount = null;
                    classCount = null;
                    classStats = null;
                } else if (classStats == null) {
                    // 三项计数已有但缺按类统计（历史实例未含新字段 classStats）：仅后台补算按类统计，三项保留不动
                    overviewStatsService.backfillMissingAsync(
                            task.getId(), taskTenantId, modelName);
                }
            }
        }

        // IAM：按类统计读侧过滤（持久化值是无 IAM 上下文的离线值），被 DENY 隐藏/ALLOW 未放行的类及其计数不应出现在侧栏
        String statsTenantId = resolveTenantId(modelName);
        if (classStats != null) {
            classStats = sparqlGuard.filterClassStats(classStats, statsTenantId, modelName);
            classCount = classStats.size();
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("modelName", modelName);
        stats.put("triplesCount", triplesCount);
        stats.put("storageSizeBytes", overviewStatsService.estimateStorageBytes(triplesCount, statsTenantId));
        stats.put("instanceCount", instanceCount);
        stats.put("classCount", classCount);
        stats.put("classStats", classStats);
        return Result.success(stats);
    }


    @PostMapping("/{id}/verify-sparql")
    @Operation(summary = "NeSyS 符号验证 SPARQL", description = "基于 OWL TBox 验证 SPARQL 语义正确性，返回错误列表和 TBox 上下文用于 LLM 修正")
    public Result<Map<String, Object>> verifySparql(@PathVariable String id, @RequestBody Map<String, String> body) {
        String sparql = body.get("sparql");
        if (sparql == null || sparql.isBlank()) {
            return Result.success(Map.of("passed", true, "errors", List.of(), "warnings", List.of(),
                    "schemaContext", "", "issues", List.of()));
        }

        // Resolve ontology TTL
        String ttl = null;
        Optional<OntologyInstance> instanceOpt = instanceRepository.findById(id);
        if (instanceOpt.isPresent()) {
            Ontology ont = ontologyService.findById(instanceOpt.get().getOntologyId());
            try {
                if (ont.getTtlPath() != null && Files.exists(Paths.get(ont.getTtlPath()))) {
                    ttl = Files.readString(Paths.get(ont.getTtlPath()), StandardCharsets.UTF_8);
                }
            } catch (Exception e) {
                log.warn("读取本体 TTL 失败: {}", e.getMessage());
            }
        }

        if (ttl == null) {
            // Try loading from ontology directly
            try {
                Ontology ont = ontologyService.findById(id);
                if (ont.getTtlPath() != null && Files.exists(Paths.get(ont.getTtlPath()))) {
                    ttl = Files.readString(Paths.get(ont.getTtlPath()), StandardCharsets.UTF_8);
                }
            } catch (Exception e) {
                log.warn("读取本体 TTL 失败 (by ontologyId): {}", e.getMessage());
            }
        }

        if (ttl == null) {
            return Result.success(Map.of("passed", false, "errors", List.of(Map.of(
                    "severity", "ERROR", "type", "no_tbox",
                    "message", "无法加载本体 TBox，请确认本体已发布且 TTL 文件存在",
                    "location", "entire query")),
                    "warnings", List.of(),
                    "schemaContext", ""));
        }

        // Run verification
        try {
            com.ontomind.oxirs.NeuroSymbolicVerifier verifier = new com.ontomind.oxirs.NeuroSymbolicVerifier();
            org.semanticweb.owlapi.model.OWLOntologyManager owlManager =
                    org.semanticweb.owlapi.apibinding.OWLManager.createOWLOntologyManager();
            org.semanticweb.owlapi.model.OWLOntology owlOntology = owlManager.loadOntologyFromOntologyDocument(
                    new java.io.ByteArrayInputStream(ttl.getBytes(StandardCharsets.UTF_8)));

            com.ontomind.oxirs.VerificationResult vResult = verifier.verify(sparql, owlOntology, null);

            Map<String, Object> response = new HashMap<>();
            response.put("passed", vResult.passed());
            response.put("errors", vResult.getErrors().stream()
                    .map(e -> Map.of("severity", e.getSeverity().name(),
                            "type", e.getType(),
                            "message", e.getMessage(),
                            "location", e.getLocation()))
                    .collect(java.util.stream.Collectors.toList()));
            response.put("warnings", vResult.getWarnings().stream()
                    .map(w -> Map.of("severity", w.getSeverity().name(),
                            "type", w.getType(),
                            "message", w.getMessage(),
                            "location", w.getLocation()))
                    .collect(java.util.stream.Collectors.toList()));
            response.put("schemaContext", vResult.getSchemaContext() != null
                    ? vResult.getSchemaContext() : "");
            return Result.success(response);
        } catch (Exception e) {
            log.error("SPARQL 验证失败: {}", e.getMessage(), e);
            return Result.success(Map.of("passed", false, "errors", List.of(Map.of(
                    "severity", "ERROR", "type", "verification_error",
                    "message", "验证过程出错: " + e.getMessage(),
                    "location", "entire query")),
                    "warnings", List.of(), "schemaContext", ""));
        }
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/apply-update")
    @Operation(summary = "知识更新：应用 TTL 片段到知识图谱",
               description = "将 LLM 提取的结构化事实以 TTL 片段形式追加到 TDB2，支持 validate 模式（仅校验）和 apply 模式（校验+写入）")
    public Result<Map<String, Object>> applyUpdate(@PathVariable String id, @RequestBody Map<String, Object> body) {
        String ttlSnippet = (String) body.get("ttlSnippet");
        String mode = (String) body.getOrDefault("mode", "validate"); // "validate" | "apply"
        @SuppressWarnings("unchecked")
        List<Map<String, String>> facts = (List<Map<String, String>>) body.get("facts");
        return knowledgeUpdateService.applyUpdate(id, ttlSnippet, facts, mode);
    }

    @GetMapping("/{id}/probe-schema")
    @Operation(summary = "探测 TDB2 命名图中的实际类和属性 IRI",
               description = "当 SPARQL 查询返回 0 结果时，调用此接口探测 TDB2 命名图中实际存在的类（rdf:type）和谓词列表")
    public Result<Map<String, Object>> probeSchema(@PathVariable String id) {
        // 解析 TDB2 命名图：支持 instanceId、jenaModelName、ontologyId
        String effectiveModelName = null;

        // 0. 按 instanceId 查找
        Optional<OntologyInstance> instanceOpt = instanceRepository.findById(id);
        if (instanceOpt.isPresent()) {
            effectiveModelName = instanceOpt.get().getGraphUri();
            log.info("探测: 通过 instanceId 找到本体实例 {}，使用 graphUri: {}", id, effectiveModelName);
        }

        // 1. 按 jenaModelName 查找
        Optional<InstantiationTask> taskByJena = Optional.empty();
        if (effectiveModelName == null) {
            List<InstantiationTask> tasksByJena = instantiationTaskRepository.findByJenaModelName(id);
            taskByJena = tasksByJena.stream()
                    .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                    .findFirst();
            if (taskByJena.isPresent()) {
                effectiveModelName = taskByJena.get().getJenaModelName();
                if (effectiveModelName == null || effectiveModelName.isBlank()) {
                    effectiveModelName = "inst_" + taskByJena.get().getId();
                }
            }
        }

        // 2. 按 ontologyId 查找
        Optional<InstantiationTask> taskByOnto = Optional.empty();
        if (effectiveModelName == null) {
            List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(id);
            taskByOnto = tasks.stream()
                    .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                    .max(Comparator.comparing(InstantiationTask::getVersion,
                            Comparator.nullsLast(Comparator.reverseOrder())));
            if (taskByOnto.isPresent()) {
                effectiveModelName = taskByOnto.get().getJenaModelName();
                if (effectiveModelName == null || effectiveModelName.isBlank()) {
                    effectiveModelName = "inst_" + taskByOnto.get().getId();
                }
            }
        }

        // 3. 直接用作 graphUri
        if (effectiveModelName == null) {
            effectiveModelName = id;
        }

        log.info("探测 TDB2 Schema: ontologyId={}, effectiveModelName={}", id, effectiveModelName);

        final String modelName = effectiveModelName;
        final String tenantId = resolveTenantId(modelName);

        // 如果命名图为空，尝试自动加载 TTL 到 TDB2（与 SPARQL 查询端点相同的 fallback 逻辑）
        if (!reasoningService.isModelLoaded(tenantId, modelName)) {
            // 解析真正的本体 ID：id 可能是 instanceId，需从实例或任务中提取 ontologyId
            String ontologyId = id;
            if (instanceOpt.isPresent() && instanceOpt.get().getOntologyId() != null
                    && !instanceOpt.get().getOntologyId().isBlank()) {
                ontologyId = instanceOpt.get().getOntologyId();
            } else if (taskByJena.isPresent() && taskByJena.get().getOntologyId() != null
                    && !taskByJena.get().getOntologyId().isBlank()) {
                ontologyId = taskByJena.get().getOntologyId();
            } else if (taskByOnto.isPresent() && taskByOnto.get().getOntologyId() != null
                    && !taskByOnto.get().getOntologyId().isBlank()) {
                ontologyId = taskByOnto.get().getOntologyId();
            }
            log.warn("探测: 本体 {} 在命名图 {} 中未找到，尝试自动加载 TTL 到 TDB2", ontologyId, modelName);
            try {
                Ontology ont = ontologyService.findById(ontologyId);
                if (ont.getTtlPath() != null && Files.exists(Paths.get(ont.getTtlPath()))) {
                    String ttl = Files.readString(Paths.get(ont.getTtlPath()), StandardCharsets.UTF_8);
                    reasoningService.loadTtlContent(tenantId, ttl, modelName);
                    log.info("探测: 本体自动加载到TDB2成功: ontologyId={}, modelName={}", ontologyId, modelName);
                }
            } catch (NotFoundException e) {
                log.warn("探测: 本体自动加载TDB2失败，本体未找到: ontologyId={}", ontologyId);
            } catch (Exception autoEx) {
                log.warn("探测: 本体自动加载TDB2失败: ontologyId={}, error={}", ontologyId, autoEx.getMessage());
            }
        }

        // ★ 优化：5个基础 SPARQL 探测查询并行执行（含 domain）
        // 类探测需覆盖「有实例的类」（?s a ?class）与「仅声明未实例化的类」（?class a owl:Class / rdfs:Class）。
        // 否则纯 Schema 本体（无个体，如数据源构建加载的 TTL）探测不到任何业务类，只会返回 owl:Class 等元类。
        String probeClasses = "PREFIX owl: <http://www.w3.org/2002/07/owl#> "
                + "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#> "
                + "SELECT DISTINCT ?class WHERE { "
                + "{ ?class a owl:Class } UNION { ?class a rdfs:Class } UNION { ?s a ?class } "
                + "} ORDER BY ?class";
        String probeObjProps = "PREFIX owl: <http://www.w3.org/2002/07/owl#> SELECT DISTINCT ?prop WHERE { ?prop a owl:ObjectProperty }";
        String probeDataProps = "PREFIX owl: <http://www.w3.org/2002/07/owl#> SELECT DISTINCT ?prop WHERE { ?prop a owl:DatatypeProperty }";
        String probeDomain = "SELECT DISTINCT ?prop ?domain WHERE { ?prop rdfs:domain ?domain }";
        String probeLabels = "SELECT DISTINCT ?iri ?label WHERE { ?iri rdfs:label ?label }";
        String probeRanges = "SELECT DISTINCT ?prop ?range WHERE { ?prop rdfs:range ?range }";
        String probeComments = "SELECT DISTINCT ?iri ?comment WHERE { ?iri rdfs:comment ?comment }";

        java.util.concurrent.CompletableFuture<ReasoningService.SparqlQueryResult> classFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeClasses), sseExecutor);
        java.util.concurrent.CompletableFuture<ReasoningService.SparqlQueryResult> objPropFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeObjProps), sseExecutor);
        java.util.concurrent.CompletableFuture<ReasoningService.SparqlQueryResult> dataPropFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeDataProps), sseExecutor);
        java.util.concurrent.CompletableFuture<ReasoningService.SparqlQueryResult> domainFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeDomain), sseExecutor);
        java.util.concurrent.CompletableFuture<ReasoningService.SparqlQueryResult> labelFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeLabels), sseExecutor);
        java.util.concurrent.CompletableFuture<ReasoningService.SparqlQueryResult> rangeFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeRanges), sseExecutor);
        java.util.concurrent.CompletableFuture<ReasoningService.SparqlQueryResult> commentFuture =
            java.util.concurrent.CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeComments), sseExecutor);

        java.util.concurrent.CompletableFuture.allOf(classFuture, objPropFuture, dataPropFuture, domainFuture, labelFuture, rangeFuture, commentFuture).join();

        java.util.List<String> classes = new java.util.ArrayList<>();
        java.util.List<String> predicates = new java.util.ArrayList<>();
        java.util.List<String> objPropsWithSchema = new java.util.ArrayList<>();
        java.util.List<String> dataPropsWithSchema = new java.util.ArrayList<>();

        try {
            ReasoningService.SparqlQueryResult classResult = classFuture.get();
            if (classResult.isSuccess() && classResult.getResults() != null) {
                for (Map<String, String> binding : classResult.getResults()) {
                    String cls = binding.get("class");
                    // 过滤标准 RDF/OWL/RDFS 命名空间元类（owl:Class、owl:ObjectProperty、owl:DatatypeProperty 等），只保留业务类
                    if (cls != null && !cls.isBlank() && !cls.startsWith("http://www.w3.org/")) {
                        classes.add(cls);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("探测classes失败: {}", e.getMessage());
        }

        // 收集 rdfs:label（IRI → 可读标签），供注入时把原始 IRI 替换成中文标签
        java.util.Map<String, String> iriLabels = new java.util.LinkedHashMap<>();
        try {
            ReasoningService.SparqlQueryResult labelResult = labelFuture.get();
            if (labelResult.isSuccess() && labelResult.getResults() != null) {
                for (Map<String, String> binding : labelResult.getResults()) {
                    String iri = binding.get("iri");
                    String label = binding.get("label");
                    if (iri != null && !iri.isBlank() && label != null && !label.isBlank()) {
                        iriLabels.putIfAbsent(iri, label);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("探测labels失败: {}", e.getMessage());
        }

        // 收集 rdfs:range（对象属性 → 关联目标类），用于结构化展示「表A →(关系) → 表B」
        java.util.Map<String, String> predicateRanges = new java.util.LinkedHashMap<>();
        try {
            ReasoningService.SparqlQueryResult rangeResult = rangeFuture.get();
            if (rangeResult.isSuccess() && rangeResult.getResults() != null) {
                for (Map<String, String> binding : rangeResult.getResults()) {
                    String prop = binding.get("prop");
                    String range = binding.get("range");
                    if (prop != null && !prop.isBlank() && range != null && !range.isBlank()) {
                        predicateRanges.putIfAbsent(prop, range);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("探测ranges失败: {}", e.getMessage());
        }

        // 收集 rdfs:comment（含「列名匹配: xxx」关联键信息）
        java.util.Map<String, String> iriComments = new java.util.LinkedHashMap<>();
        try {
            ReasoningService.SparqlQueryResult commentResult = commentFuture.get();
            if (commentResult.isSuccess() && commentResult.getResults() != null) {
                for (Map<String, String> binding : commentResult.getResults()) {
                    String iri = binding.get("iri");
                    String comment = binding.get("comment");
                    if (iri != null && !iri.isBlank() && comment != null && !comment.isBlank()) {
                        iriComments.putIfAbsent(iri, comment);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("探测comments失败: {}", e.getMessage());
        }

        // 收集 Schema 声明的对象/数据属性（快速查询），作为「业务谓词清单」与定向探测的基础
        java.util.Set<String> schemaPredicates = new java.util.LinkedHashSet<>();
        try {
            ReasoningService.SparqlQueryResult objPropResult = objPropFuture.get();
            if (objPropResult.isSuccess() && objPropResult.getResults() != null) {
                for (Map<String, String> binding : objPropResult.getResults()) {
                    String prop = binding.get("prop");
                    if (prop != null && !prop.isBlank() && !prop.startsWith("http://www.w3.org/")) {
                        schemaPredicates.add(prop);
                        objPropsWithSchema.add(prop);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("探测对象属性失败: {}", e.getMessage());
        }
        try {
            ReasoningService.SparqlQueryResult dataPropResult = dataPropFuture.get();
            if (dataPropResult.isSuccess() && dataPropResult.getResults() != null) {
                for (Map<String, String> binding : dataPropResult.getResults()) {
                    String prop = binding.get("prop");
                    if (prop != null && !prop.isBlank() && !prop.startsWith("http://www.w3.org/")) {
                        schemaPredicates.add(prop);
                        dataPropsWithSchema.add(prop);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("探测数据属性失败: {}", e.getMessage());
        }

        // 定向探测「有实例数据的谓词」：只对 Schema 声明的谓词做 VALUES 限定 + POS 索引探测，
        // 替代旧版 ?s ?predicate ?o 全表扫描（大实例库上会 30s 超时，把所有属性误判为「无数据」）。
        predicates.addAll(probePredicatesWithData(tenantId, modelName, schemaPredicates));
        // 兜底：采样式全扫描捕获「未在 Schema 声明的实例谓词」（大库上全表 DISTINCT 会超时，故用流式 LIMIT 近似）
        predicates.addAll(probeUndeclaredPredicates(tenantId, modelName, schemaPredicates));

        // 过滤掉标准 RDF/OWL 命名空间的谓词，只保留业务属性（此时即「有实例数据的业务谓词」）
        java.util.List<String> businessPredicates = predicates.stream()
                .filter(p -> p != null && !p.isBlank() && !p.startsWith("http://www.w3.org/"))
                .toList();
        schemaPredicates.addAll(businessPredicates);
        java.util.List<String> allBusinessPredicates = new java.util.ArrayList<>(schemaPredicates);

        // 区分有实例数据的属性 vs 只有Schema定义的属性（对象属性 + 数据属性）
        java.util.Set<String> predicatesWithData = new java.util.HashSet<>(businessPredicates);
        java.util.List<String> objPropsWithData = new java.util.ArrayList<>();
        java.util.List<String> objPropsWithoutData = new java.util.ArrayList<>();
        for (String prop : objPropsWithSchema) {
            if (predicatesWithData.contains(prop)) {
                objPropsWithData.add(prop);
            } else {
                objPropsWithoutData.add(prop);
            }
        }

        // ★ 数据属性同样区分有实例数据 vs 只有Schema定义（SWRL规则中声明但无实际三元组）
        java.util.List<String> dataPropsWithData = new java.util.ArrayList<>();
        java.util.List<String> dataPropsWithoutData = new java.util.ArrayList<>();
        for (String prop : dataPropsWithSchema) {
            if (predicatesWithData.contains(prop)) {
                dataPropsWithData.add(prop);
            } else {
                dataPropsWithoutData.add(prop);
            }
        }

        // ★ 优化：数据属性采样查询并行执行（仅对实际有数据的数据属性采样）
        java.util.Map<String, java.util.List<String>> dataPropertySamples = new java.util.concurrent.ConcurrentHashMap<>();
        if (!dataPropsWithData.isEmpty()) {
            java.util.List<java.util.concurrent.CompletableFuture<Void>> sampleFutures = new java.util.ArrayList<>();
            for (String propIri : dataPropsWithData) {
                final String iri = propIri;
                sampleFutures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {
                        String sampleQuery = String.format(
                            "SELECT DISTINCT ?val WHERE { ?s <%s> ?val } LIMIT 5", iri);
                        ReasoningService.SparqlQueryResult sampleResult =
                            reasoningService.executeSparqlQuery(tenantId, modelName, sampleQuery);
                        if (sampleResult.isSuccess() && sampleResult.getResults() != null) {
                            java.util.List<String> values = new java.util.ArrayList<>();
                            for (Map<String, String> binding : sampleResult.getResults()) {
                                String val = binding.get("val");
                                if (val != null && !val.isBlank()) {
                                    values.add(val);
                                }
                            }
                            if (!values.isEmpty()) {
                                dataPropertySamples.put(iri, values);
                            }
                        }
                    } catch (Exception e) {
                        log.debug("采样数据属性值失败: propIri={}, error={}", iri, e.getMessage());
                    }
                }, sseExecutor));
            }
            java.util.concurrent.CompletableFuture.allOf(sampleFutures.toArray(new java.util.concurrent.CompletableFuture[0])).join();
        }

        // 处理 rdfs:domain 查询结果
        Map<String, String> predicateDomains = new java.util.LinkedHashMap<>();
        try {
            ReasoningService.SparqlQueryResult domainResult = domainFuture.get();
            if (domainResult.isSuccess() && domainResult.getResults() != null) {
                for (Map<String, String> binding : domainResult.getResults()) {
                    String propIri = binding.get("prop");
                    String domainIri = binding.get("domain");
                    if (propIri != null && domainIri != null) {
                        predicateDomains.putIfAbsent(propIri, domainIri);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("探测 rdfs:domain 失败: {}", e.getMessage());
        }

        // 标准化 IRI 到 TBox 命名空间: 从 OWL 本体构建 class/property localName -> TBox IRI 映射
        Map<String, String> classMap = new HashMap<>();
        Map<String, String> propMap = new HashMap<>();
        try {
            String ontId = id;
            if (instanceOpt.isPresent()) ontId = instanceOpt.get().getOntologyId();
            Ontology ont = ontologyService.findById(ontId);
            if (ont != null && ont.getTtlPath() != null && Files.exists(Paths.get(ont.getTtlPath()))) {
                String ttl = Files.readString(Paths.get(ont.getTtlPath()), StandardCharsets.UTF_8);
                org.semanticweb.owlapi.model.OWLOntologyManager mgr =
                        org.semanticweb.owlapi.apibinding.OWLManager.createOWLOntologyManager();
                org.semanticweb.owlapi.model.OWLOntology owlOnt = mgr.loadOntologyFromOntologyDocument(
                        new java.io.ByteArrayInputStream(ttl.getBytes(StandardCharsets.UTF_8)));
                for (org.semanticweb.owlapi.model.OWLClass c : owlOnt.getClassesInSignature()) {
                    String iri = c.getIRI().toString();
                    String ln = iri.contains("#") ? iri.substring(iri.lastIndexOf('#') + 1) : iri.substring(iri.lastIndexOf('/') + 1);
                    classMap.putIfAbsent(ln, iri);
                }
                for (org.semanticweb.owlapi.model.OWLDataProperty dp : owlOnt.getDataPropertiesInSignature()) {
                    String iri = dp.getIRI().toString();
                    String ln = iri.contains("#") ? iri.substring(iri.lastIndexOf('#') + 1) : iri.substring(iri.lastIndexOf('/') + 1);
                    propMap.putIfAbsent(ln, iri);
                }
                for (org.semanticweb.owlapi.model.OWLObjectProperty op : owlOnt.getObjectPropertiesInSignature()) {
                    String iri = op.getIRI().toString();
                    String ln = iri.contains("#") ? iri.substring(iri.lastIndexOf('#') + 1) : iri.substring(iri.lastIndexOf('/') + 1);
                    propMap.putIfAbsent(ln, iri);
                }
            }
        } catch (Exception e) {
            log.warn("probeSchema: 加载TBox进行IRI标准化失败: {}", e.getMessage());
        }
        // 标准化函数
        java.util.function.Function<String, String> normalizeIri = iri -> {
            if (iri == null) return null;
            String ln = iri.contains("#") ? iri.substring(iri.lastIndexOf('#') + 1) : iri.substring(iri.lastIndexOf('/') + 1);
            String mapped = propMap.get(ln);
            if (mapped == null) mapped = classMap.get(ln);
            return (mapped != null && !mapped.equals(iri)) ? mapped : iri;
        };
        // 标准化各列表
        classes = classes.stream().map(normalizeIri).distinct().collect(Collectors.toList());
        predicates = predicates.stream().map(normalizeIri).distinct().collect(Collectors.toList());
        allBusinessPredicates = allBusinessPredicates.stream().map(normalizeIri).distinct().collect(Collectors.toList());
        // 标准化 domain 映射的 key 和 value
        Map<String, String> normalizedDomains = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : predicateDomains.entrySet()) {
            normalizedDomains.put(normalizeIri.apply(e.getKey()), normalizeIri.apply(e.getValue()));
        }
        predicateDomains = normalizedDomains;
        // 标准化其他 IRI 列表
        objPropsWithData = objPropsWithData.stream().map(normalizeIri).distinct().collect(Collectors.toList());
        objPropsWithoutData = objPropsWithoutData.stream().map(normalizeIri).distinct().collect(Collectors.toList());
        dataPropsWithData = dataPropsWithData.stream().map(normalizeIri).distinct().collect(Collectors.toList());
        dataPropsWithoutData = dataPropsWithoutData.stream().map(normalizeIri).distinct().collect(Collectors.toList());
        // 标准化采样 key
        Map<String, java.util.List<String>> normalizedSamples = new LinkedHashMap<>();
        for (Map.Entry<String, java.util.List<String>> e : dataPropertySamples.entrySet()) {
            normalizedSamples.put(normalizeIri.apply(e.getKey()), e.getValue());
        }
        dataPropertySamples.clear();
        dataPropertySamples.putAll(normalizedSamples);
        // 标准化 label 映射的 key（与 classes/predicates 同一套 IRI 标准化口径）
        Map<String, String> normalizedLabels = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : iriLabels.entrySet()) {
            String nk = normalizeIri.apply(e.getKey());
            if (nk != null) normalizedLabels.putIfAbsent(nk, e.getValue());
        }
        iriLabels = normalizedLabels;
        // 标准化 range / comment 映射的 key（range 的 value 也是 IRI，一并标准化）
        Map<String, String> normalizedRanges = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : predicateRanges.entrySet()) {
            String nk = normalizeIri.apply(e.getKey());
            String nv = normalizeIri.apply(e.getValue());
            if (nk != null) normalizedRanges.putIfAbsent(nk, nv == null ? e.getValue() : nv);
        }
        predicateRanges = normalizedRanges;

        Map<String, String> normalizedComments = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : iriComments.entrySet()) {
            String nk = normalizeIri.apply(e.getKey());
            if (nk != null) normalizedComments.putIfAbsent(nk, e.getValue());
        }
        iriComments = normalizedComments;
        log.info("probeSchema IRI标准化: classMap={}, propMap={}", classMap.size(), propMap.size());

        Map<String, Object> probeResult = new java.util.LinkedHashMap<>();
        probeResult.put("model", modelName);
        probeResult.put("totalClasses", classes.size());
        probeResult.put("totalPredicates", predicates.size());
        probeResult.put("businessPredicates", allBusinessPredicates);
        probeResult.put("classes", classes);
        probeResult.put("predicates", predicates);
        probeResult.put("predicateDomains", predicateDomains);
        probeResult.put("objectPropertiesWithData", objPropsWithData);
        probeResult.put("objectPropertiesWithoutData", objPropsWithoutData);
        probeResult.put("dataPropertiesWithData", dataPropsWithData);
        probeResult.put("dataPropertiesWithoutData", dataPropsWithoutData);
        probeResult.put("dataPropertySamples", dataPropertySamples);
        probeResult.put("iriLabels", iriLabels);
        probeResult.put("predicateRanges", predicateRanges);
        probeResult.put("iriComments", iriComments);

        log.info("探测结果: model={}, {} 个类, {} 个业务谓词(含Schema声明), {} 个domain映射, 对象属性: {}有数据/{}无数据, 数据属性: {}有数据/{}无数据, 数据属性采样: {}个",
                modelName, classes.size(), allBusinessPredicates.size(), predicateDomains.size(),
                objPropsWithData.size(), objPropsWithoutData.size(),
                dataPropsWithData.size(), dataPropsWithoutData.size(),
                dataPropertySamples.size());
        return Result.success(probeResult);
    }

    @GetMapping("/{id}/object-property-graph")
    @Operation(summary = "获取本体对象属性拓扑图",
               description = "返回类节点、对象属性边、标识属性共享组，供 KBQA 自动展开查询范围，避免遗漏关联类")
    public Result<Map<String, Object>> getObjectPropertyGraph(@PathVariable String id) {
        // 复用 probeSchema 的模型名解析逻辑
        String effectiveModelName = null;

        Optional<OntologyInstance> instanceOpt = instanceRepository.findById(id);
        if (instanceOpt.isPresent()) {
            effectiveModelName = instanceOpt.get().getGraphUri();
        }

        if (effectiveModelName == null) {
            List<InstantiationTask> tasksByJena = instantiationTaskRepository.findByJenaModelName(id);
            Optional<InstantiationTask> taskByJena = tasksByJena.stream()
                    .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                    .findFirst();
            if (taskByJena.isPresent()) {
                effectiveModelName = taskByJena.get().getJenaModelName();
                if (effectiveModelName == null || effectiveModelName.isBlank()) {
                    effectiveModelName = "inst_" + taskByJena.get().getId();
                }
            }
        }

        if (effectiveModelName == null) {
            List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(id);
            Optional<InstantiationTask> taskByOnto = tasks.stream()
                    .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                    .max(Comparator.comparing(InstantiationTask::getVersion,
                            Comparator.nullsLast(Comparator.reverseOrder())));
            if (taskByOnto.isPresent()) {
                effectiveModelName = taskByOnto.get().getJenaModelName();
                if (effectiveModelName == null || effectiveModelName.isBlank()) {
                    effectiveModelName = "inst_" + taskByOnto.get().getId();
                }
            }
        }

        if (effectiveModelName == null) {
            effectiveModelName = id;
        }

        log.info("Schema 拓扑图探测: id={}, effectiveModelName={}", id, effectiveModelName);
        final String modelName = effectiveModelName;
        final String tenantId = resolveTenantId(modelName);

        // 自动加载 TTL（如果未加载）
        if (!reasoningService.isModelLoaded(tenantId, modelName)) {
            String ontologyId = id;
            if (instanceOpt.isPresent() && instanceOpt.get().getOntologyId() != null
                    && !instanceOpt.get().getOntologyId().isBlank()) {
                ontologyId = instanceOpt.get().getOntologyId();
            }
            log.warn("Schema拓扑图: 本体 {} 未加载，尝试自动加载", ontologyId);
            try {
                Ontology ont = ontologyService.findById(ontologyId);
                if (ont.getTtlPath() != null && Files.exists(Paths.get(ont.getTtlPath()))) {
                    String ttl = Files.readString(Paths.get(ont.getTtlPath()), StandardCharsets.UTF_8);
                    reasoningService.loadTtlContent(tenantId, ttl, modelName);
                }
            } catch (Exception autoEx) {
                log.warn("Schema拓扑图: 自动加载失败: {}", autoEx.getMessage());
            }
        }

        // Step 1: 并行探测基础数据（类、属性、domain）
        String probeClasses = "SELECT DISTINCT ?class WHERE { ?s a ?class } ORDER BY ?class";
        String probeObjProps = "PREFIX owl: <http://www.w3.org/2002/07/owl#> SELECT DISTINCT ?prop WHERE { ?prop a owl:ObjectProperty }";
        String probeDataProps = "PREFIX owl: <http://www.w3.org/2002/07/owl#> SELECT DISTINCT ?prop WHERE { ?prop a owl:DatatypeProperty }";
        String probeDomain = "SELECT DISTINCT ?prop ?domain WHERE { ?prop rdfs:domain ?domain }";

        CompletableFuture<ReasoningService.SparqlQueryResult> classFuture =
            CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeClasses), sseExecutor);
        CompletableFuture<ReasoningService.SparqlQueryResult> objPropFuture =
            CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeObjProps), sseExecutor);
        CompletableFuture<ReasoningService.SparqlQueryResult> dataPropFuture =
            CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeDataProps), sseExecutor);
        CompletableFuture<ReasoningService.SparqlQueryResult> domainFuture =
            CompletableFuture.supplyAsync(
                () -> reasoningService.executeSparqlQuery(tenantId, modelName, probeDomain), sseExecutor);

        CompletableFuture.allOf(classFuture, objPropFuture, dataPropFuture, domainFuture).join();

        List<String> classes = new ArrayList<>();
        List<String> objPropsWithSchema = new ArrayList<>();
        List<String> dataPropsWithSchema = new ArrayList<>();
        Map<String, String> predicateDomains = new LinkedHashMap<>();

        try { classFuture.get().getResults().forEach(r -> { String c = r.get("class"); if (c != null) classes.add(c); }); } catch (Exception e) { log.warn("拓扑图探测classes失败: {}", e.getMessage()); }
        try { objPropFuture.get().getResults().forEach(r -> { String p = r.get("prop"); if (p != null && !p.startsWith("http://www.w3.org/")) objPropsWithSchema.add(p); }); } catch (Exception e) { log.warn("拓扑图探测objProps失败: {}", e.getMessage()); }
        try { dataPropFuture.get().getResults().forEach(r -> { String p = r.get("prop"); if (p != null && !p.startsWith("http://www.w3.org/")) dataPropsWithSchema.add(p); }); } catch (Exception e) { log.warn("拓扑图探测dataProps失败: {}", e.getMessage()); }
        try { domainFuture.get().getResults().forEach(r -> { if (r.get("prop") != null && r.get("domain") != null) predicateDomains.putIfAbsent(r.get("prop"), r.get("domain")); }); } catch (Exception e) { log.warn("拓扑图探测domain失败: {}", e.getMessage()); }

        // 定向探测有实例数据的 Schema 谓词（替代 ?s ?predicate ?o 全表扫描，避免大实例库超时）
        java.util.Set<String> schemaPreds = new java.util.LinkedHashSet<>();
        schemaPreds.addAll(objPropsWithSchema);
        schemaPreds.addAll(dataPropsWithSchema);
        List<String> businessPredicates = new ArrayList<>(probePredicatesWithData(tenantId, modelName, schemaPreds));
        // 兜底：采样捕获未声明实例谓词，避免 schema 未声明时漏掉业务谓词
        businessPredicates.addAll(probeUndeclaredPredicates(tenantId, modelName, schemaPreds));

        // 区分有/无实例数据
        Set<String> predsWithData = new HashSet<>(businessPredicates);
        List<String> objPropsWithData = objPropsWithSchema.stream()
                .filter(predsWithData::contains).toList();

        // Step 2: 对象属性实际连接探测（核心新增）
        List<Map<String, Object>> edges = reasoningService.probeObjectPropertyConnections(tenantId, modelName, objPropsWithData);

        // Step 3: 标识属性共享探测（核心新增）
        List<Map<String, Object>> identityOverlaps = reasoningService.probeIdentityOverlaps(tenantId, modelName, businessPredicates);

        // Step 4: 类节点信息（标识属性、数据属性、实例计数）
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (String clsIri : classes) {
            if (clsIri.startsWith("http://www.w3.org/")) continue;
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("iri", clsIri);
            node.put("localName", clsIri.contains("#")
                    ? clsIri.substring(clsIri.lastIndexOf('#') + 1)
                    : clsIri.substring(clsIri.lastIndexOf('/') + 1));

            // 该类的数据属性
            List<String> dataProps = new ArrayList<>();
            for (String dp : dataPropsWithSchema) {
                String domain = predicateDomains.get(dp);
                if (domain != null && domain.equals(clsIri)) dataProps.add(dp);
            }
            node.put("dataProps", dataProps);

            // 标识属性（该类中属于标识属性的数据属性）
            List<String> idProps = new ArrayList<>();
            for (String dp : dataProps) {
                String local = dp.contains("#") ? dp.substring(dp.lastIndexOf('#') + 1) : dp.substring(dp.lastIndexOf('/') + 1);
                String lower = local.toLowerCase();
                if (lower.contains("name") || lower.contains("code") || lower.contains("id")
                        || lower.contains("名称") || lower.contains("编号") || lower.contains("代码")
                        || lower.contains("label") || lower.contains("title")) {
                    idProps.add(dp);
                }
            }
            node.put("identityProps", idProps);
            nodes.add(node);
        }

        // 组装结果
        Map<String, Object> graphResult = new LinkedHashMap<>();
        graphResult.put("model", modelName);
        graphResult.put("nodes", nodes);
        graphResult.put("edges", edges);
        graphResult.put("identityOverlaps", identityOverlaps);

        log.info("Schema 拓扑图: {} 个节点, {} 条边, {} 个标识属性共享组",
                nodes.size(), edges.size(), identityOverlaps.size());
        return Result.success(graphResult);
    }

    /**
     * 定向探测哪些 Schema 谓词存在实例数据（{@code ?s <pred> ?o} 至少一条三元组）。
     * <p>
     * 只对已知的 Schema 谓词集做 VALUES 限定 + POS 索引探测，替代旧版
     * {@code SELECT DISTINCT ?predicate WHERE { ?s ?predicate ?o } ORDER BY ?predicate}
     * 的全表扫描——后者在大实例库（如电网计量/线损分析）上会 30s 超时，
     * 导致 schema 探测把所有属性误判为「无数据」。
     *
     * @return 存在实例数据的谓词 IRI 集合
     */
    private java.util.Set<String> probePredicatesWithData(String tenantId, String modelName,
            java.util.Collection<String> schemaPredicateIris) {
        java.util.Set<String> withData = new java.util.LinkedHashSet<>();
        java.util.List<String> candidates = schemaPredicateIris.stream()
                .filter(p -> p != null && !p.isBlank() && !p.startsWith("http://www.w3.org/"))
                .distinct()
                .collect(java.util.stream.Collectors.toList());
        if (candidates.isEmpty()) {
            return withData;
        }
        // 分批探测，避免单条查询 VALUES 过长
        final int batchSize = 200;
        for (int i = 0; i < candidates.size(); i += batchSize) {
            java.util.List<String> batch = candidates.subList(i, Math.min(i + batchSize, candidates.size()));
            StringBuilder values = new StringBuilder();
            for (String iri : batch) {
                values.append(" <").append(iri).append('>');
            }
            String query = "SELECT DISTINCT ?predicate WHERE { VALUES ?predicate {" + values + " } ?s ?predicate ?o }";
            try {
                ReasoningService.SparqlQueryResult result = reasoningService.executeSparqlQuery(tenantId, modelName, query);
                if (result.isSuccess() && result.getResults() != null) {
                    for (Map<String, String> binding : result.getResults()) {
                        String pred = binding.get("predicate");
                        if (pred != null && !pred.isBlank()) {
                            withData.add(pred);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("探测有实例数据的谓词失败: {}", e.getMessage());
            }
        }
        return withData;
    }

    /**
     * 兜底：采样式全扫描捕获「未在 Schema 中声明的实例谓词」。
     * <p>
     * 旧版 {@code SELECT DISTINCT ?predicate WHERE { ?s ?predicate ?o } ORDER BY ?predicate}
     * 在大实例库上会先全量物化再截断而超时；此处改用不带 DISTINCT/ORDER BY 的流式查询
     * + LIMIT 截断，只取前 N 个三元组的谓词样本，过滤 W3C 命名空间与已知 Schema 谓词后，
     * 作为「未声明谓词」的近似集合。属采样近似（非穷举），用于避免 schema 未声明时业务谓词整体漏掉。
     *
     * @return 未在 Schema 声明、但实例数据中出现过的谓词 IRI 样本集合
     */
    private java.util.Set<String> probeUndeclaredPredicates(String tenantId, String modelName,
            java.util.Collection<String> knownPredicateIris) {
        java.util.Set<String> known = knownPredicateIris == null
                ? java.util.Collections.emptySet()
                : knownPredicateIris.stream()
                        .filter(p -> p != null && !p.isBlank())
                        .collect(java.util.stream.Collectors.toSet());
        java.util.Set<String> undeclared = new java.util.LinkedHashSet<>();
        // 谓词位置必为 IRI，STRSTARTS 过滤 W3C 命名空间（rdf:type 等）后，样本不再被元类三元组占满
        final int sampleLimit = 20000;
        String query = "SELECT ?predicate WHERE { ?s ?predicate ?o "
                + "FILTER(!STRSTARTS(STR(?predicate), \"http://www.w3.org/\")) } LIMIT " + sampleLimit;
        try {
            ReasoningService.SparqlQueryResult result = reasoningService.executeSparqlQuery(tenantId, modelName, query);
            if (result.isSuccess() && result.getResults() != null) {
                for (Map<String, String> binding : result.getResults()) {
                    String pred = binding.get("predicate");
                    if (pred == null || pred.isBlank() || pred.startsWith("http://www.w3.org/")) {
                        continue;
                    }
                    if (known.contains(pred)) {
                        continue;
                    }
                    undeclared.add(pred);
                }
            }
        } catch (Exception e) {
            log.warn("采样探测未声明谓词失败: {}", e.getMessage());
        }
        return undeclared;
    }

    // ===== 版本管理 =====

    /** 解析 domain 表达式，提取单个类 IRI 列表。
     *  支持 ":ClassName"、逗号分隔、"[ owl:unionOf (:A :B ...) ]" 三种格式。 */
    private java.util.List<String> extractIrisFromDomainExpr(Object domainRaw) {
        java.util.List<String> iris = new java.util.ArrayList<>();
        if (domainRaw == null) return iris;
        String domain = safeString(domainRaw).trim();
        if (domain.isEmpty()) return iris;

        // 逗号分隔格式：:A,:B,:C 或 :A, :B, :C
        if (domain.contains(",")) {
            for (String part : domain.split(",")) {
                String iri = part.trim();
                if (iri.startsWith(":") && !iri.isBlank()) {
                    iris.add(iri);
                }
            }
            return iris;
        }

        // 单类 IRI：:ClassName
        if (domain.startsWith(":") && !domain.contains(" ")) {
            iris.add(domain);
            return iris;
        }

        // owl:unionOf 表达式：[ owl:unionOf (:A :B ...) ]
        // 注意：`owl:unionOf` 里的 `:unionOf` 也会被 :Name 正则命中，须用负向后顾排除
        // 「:」前面紧跟单词字符的情况，否则会把 unionOf/oneOf 等 OWL 关键字当成类，
        // 凭空造出 [domain: :unionOf] 假分组（虚增数据属性、污染 propertiesJson）。
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?<![\\w])(:[\\w_\\-]+)").matcher(domain);
        while (m.find()) {
            iris.add(m.group(1));
        }
        return iris;
    }

    /**
     * 将数据属性按 domain 匹配到 ObjectType 的 propertiesJson。
     * 三层 fallback 策略：精确匹配 → 命名空间匹配 → 首个类兜底，确保属性不丢失。
     */
    private void attachDataPropsToClasses(
            java.util.Map<String, java.util.List<java.util.Map<String, String>>> propsByDomain,
            java.util.List<ObjectType> objectTypes) {
        if (propsByDomain.isEmpty() || objectTypes.isEmpty()) return;

        java.util.Set<String> matchedKeys = new java.util.HashSet<>();
        // 精确匹配：domain 与 ObjectType.iri 一致
        for (ObjectType objType : objectTypes) {
            java.util.List<java.util.Map<String, String>> attachedProps = propsByDomain.get(objType.getIri());
            if (attachedProps != null && !attachedProps.isEmpty()) {
                try {
                    objType.setPropertiesJson(objectMapper.writeValueAsString(attachedProps));
                    matchedKeys.add(objType.getIri());
                } catch (Exception e) {
                    log.error("序列化 propertiesJson 失败: iri={}", objType.getIri(), e);
                }
            }
        }

        // 收集未匹配的 domain
        java.util.List<String> unmatchedKeys = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, java.util.List<java.util.Map<String, String>>> entry : propsByDomain.entrySet()) {
            if (!matchedKeys.contains(entry.getKey()) && !entry.getValue().isEmpty()) {
                unmatchedKeys.add(entry.getKey());
            }
        }

        if (!unmatchedKeys.isEmpty()) {
            // 构建 namespace → ObjectType 映射
            java.util.Map<String, ObjectType> nsToClass = new java.util.LinkedHashMap<>();
            for (ObjectType objType : objectTypes) {
                if (objType.getIri() != null) {
                    String ns = extractNamespace(objType.getIri());
                    if (ns != null && !ns.isEmpty()) {
                        nsToClass.putIfAbsent(ns, objType);
                    }
                }
            }

            for (String unmatchedKey : unmatchedKeys) {
                java.util.List<java.util.Map<String, String>> orphanProps = propsByDomain.get(unmatchedKey);
                ObjectType targetClass = null;

                // 策略1: 通过 namespace 匹配
                if (unmatchedKey != null && !unmatchedKey.isEmpty()) {
                    String propNs = extractNamespace(unmatchedKey);
                    if (propNs != null) {
                        targetClass = nsToClass.get(propNs);
                        if (targetClass != null) {
                            log.info("DatatypeProperty domain '{}' 通过命名空间匹配到类 '{}'",
                                    unmatchedKey, targetClass.getIri());
                        }
                    }
                }

                // 策略2: 通过属性 IRI 命名空间匹配
                if (targetClass == null && !orphanProps.isEmpty()) {
                    String propIri = orphanProps.get(0).get("iri");
                    if (propIri != null) {
                        String propNs = extractNamespace(propIri);
                        if (propNs != null) {
                            targetClass = nsToClass.get(propNs);
                            if (targetClass != null) {
                                log.info("DatatypeProperty '{}' 通过属性IRI命名空间匹配到类 '{}'",
                                        propIri, targetClass.getIri());
                            }
                        }
                    }
                }

                // 策略3: fallback — 附加到第一个类
                if (targetClass == null) {
                    targetClass = objectTypes.get(0);
                    log.warn("DatatypeProperty domain '{}' 无法匹配任何已知类，回退到第一个类 '{}'，共 {} 条属性",
                            unmatchedKey, targetClass.getIri(), orphanProps.size());
                }

                // 合并到目标类的 propertiesJson
                try {
                    java.util.List<java.util.Map<String, String>> existingProps = null;
                    String existingJson = targetClass.getPropertiesJson();
                    if (existingJson != null && !existingJson.isBlank()) {
                        existingProps = objectMapper.readValue(existingJson, java.util.List.class);
                    }
                    java.util.List<java.util.Map<String, String>> merged = new java.util.ArrayList<>();
                    if (existingProps != null) {
                        merged.addAll(existingProps);
                    }
                    merged.addAll(orphanProps);
                    targetClass.setPropertiesJson(objectMapper.writeValueAsString(merged));
                    matchedKeys.add(unmatchedKey);
                } catch (Exception e) {
                    log.error("合并未匹配的 DatatypeProperty 失败: domain={}", unmatchedKey, e);
                }
            }
        }
        log.info("已将 DatatypeProperty 关联到对应类: {} 个domain分组, {} 个已匹配",
                propsByDomain.size(), matchedKeys.size());
    }

    private int countPattern(String text, String regex) {
        if (text == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex).matcher(text);
        int count = 0;
        while (m.find()) count++;
        return count;
    }

    /** 从 TTL 文本中提取指定类型的唯一 IRI 集合（如 owl:ObjectProperty / owl:DatatypeProperty） */
    private java.util.Set<String> extractUniqueIris(String ttlContent, String typeKeyword) {
        java.util.Set<String> iris = new java.util.LinkedHashSet<>();
        if (ttlContent == null) return iris;
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
            "(:[\\w_]+)\\s+a\\s+" + typeKeyword + "\\b");
        java.util.regex.Matcher m = p.matcher(ttlContent);
        while (m.find()) {
            iris.add(m.group(1));
        }
        return iris;
    }

    /** 从 JSON 属性列表中提取唯一 IRI 集合 */
    private java.util.Set<String> extractUniqueIrisFromJsonProps(List<Map<String, String>> props) {
        java.util.Set<String> iris = new java.util.LinkedHashSet<>();
        if (props == null) return iris;
        for (Map<String, String> prop : props) {
            Object iriRaw = ((java.util.Map<?, ?>) prop).get("iri");
            if (iriRaw != null) {
                String iri = iriRaw.toString().trim();
                if (!iri.isBlank()) iris.add(iri);
            }
        }
        return iris;
    }

    /**
     * 检测 TTL 中是否存在裸对象属性声明（有 `a owl:ObjectProperty` 但缺 rdfs:domain 或 rdfs:range）。
     * 这类声明（如 LLM 写成的 `:hasX a owl:ObjectProperty ;`）会导致实例化 Step2 自动映射漏掉该对象属性。
     * 声明块终止条件与 extractObjPropDomainRangePairs 保持一致：遇到 `.` 结束，或 `;` 后紧跟新主语（空白+`:`）结束。
     */
    private boolean hasBareObjectProperty(String ttlContent) {
        if (ttlContent == null || ttlContent.isBlank()) return false;
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
            ":[A-Za-z_][\\w\\-]*\\s+a\\s+owl:ObjectProperty[\\s\\S]{0,1500}?(?:\\.|;(?=\\s*:[A-Za-z_]))");
        java.util.regex.Matcher m = p.matcher(ttlContent);
        while (m.find()) {
            String block = m.group();
            if (!block.contains("rdfs:domain") || !block.contains("rdfs:range")) {
                return true;
            }
        }
        return false;
    }

    private int countIndividualsFromTtl(String ttlPath) {
        if (ttlPath == null) return 0;
        try {
            Path path = Paths.get(ttlPath);
            if (!Files.exists(path)) return 0;
            String content = Files.readString(path, StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\ba\\s+owl:NamedIndividual\\b").matcher(content);
            int count = 0;
            while (m.find()) count++;
            return count;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 从 DB 统计数据属性数（与 getSwrlVocabulary 的 dataProperties 口径一致）：
     *  range 为 XSD 数据类型的 LinkType + 各 ObjectType 的 propertiesJson 条目，按 iri+domain 去重。 */
    private int countDataPropertiesFromDb(String ontologyId) {
        try {
            List<ObjectType> objectTypes = ontologyService.findObjectTypes(ontologyId);
            List<LinkType> linkTypes = ontologyService.findLinkTypes(ontologyId);

            // 构建 namespace → ObjectType 映射（用于 LinkType 缺少 domain 时的推断，与 getSwrlVocabulary 一致）
            Map<String, ObjectType> classByNs = new LinkedHashMap<>();
            for (ObjectType ot : objectTypes) {
                if (ot.getIri() != null) {
                    String ns = extractNamespace(ot.getIri());
                    if (ns != null && !ns.isEmpty()) {
                        classByNs.putIfAbsent(ns, ot);
                    }
                }
            }

            // 以 iri+domain 为键去重（与 getSwrlVocabulary 的 dataProperties 列表去重逻辑一致）
            Set<String> keys = new LinkedHashSet<>();

            // 1. LinkType 中 range 为 XSD 数据类型的视为数据属性
            for (LinkType lt : linkTypes) {
                String range = lt.getTargetType();
                if (range == null || !(range.startsWith("http://www.w3.org/2001/XMLSchema#")
                        || range.startsWith("xsd:"))) {
                    continue;
                }
                String domain = lt.getSourceType();
                if (domain == null || domain.isBlank()) {
                    if (lt.getIri() != null) {
                        String propNs = extractNamespace(lt.getIri());
                        if (propNs != null && !propNs.isEmpty()) {
                            ObjectType matched = classByNs.get(propNs);
                            if (matched != null) domain = matched.getIri();
                        }
                    }
                    if ((domain == null || domain.isBlank()) && lt.getTargetType() != null) {
                        String rangeNs = extractNamespace(lt.getTargetType());
                        if (rangeNs != null && !rangeNs.isEmpty()) {
                            ObjectType matched = classByNs.get(rangeNs);
                            if (matched != null) domain = matched.getIri();
                        }
                    }
                }
                keys.add((lt.getIri() == null ? "" : lt.getIri()) + "|" + (domain == null ? "" : domain));
            }

            // 2. ObjectType.propertiesJson 中的数据属性
            for (ObjectType ot : objectTypes) {
                if (ot.getPropertiesJson() == null || ot.getPropertiesJson().isBlank()) continue;
                try {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> props =
                            objectMapper.readValue(ot.getPropertiesJson(), java.util.List.class);
                    if (props == null) continue;
                    for (Map<String, Object> p : props) {
                        String propIri = safeString(p.get("iri"));
                        if (propIri == null || propIri.isBlank()) continue;
                        keys.add(propIri + "|" + (ot.getIri() == null ? "" : ot.getIri()));
                    }
                } catch (Exception e) {
                    log.debug("解析 ObjectType.propertiesJson 失败: {}", ot.getId(), e);
                }
            }

            return keys.size();
        } catch (Exception e) {
            log.warn("从 DB 统计数据属性数失败: ontologyId={}, error={}", ontologyId, e.getMessage());
            return 0;
        }
    }

    /** 从 DB + TTL 构建 SWRL 补全词汇表（fillSwrlExpressions 端点使用） */
    private String buildSwrlVocabularyFromDb(String ontologyId) {
        try {
            Ontology ontology = ontologyService.findById(ontologyId);
            // 从 DB 加载类
            List<ObjectType> objTypes = ontologyService.findObjectTypes(ontologyId);
            // 从 DB 加载对象属性（LinkType）
            List<LinkType> linkTypes = ontologyService.findLinkTypes(ontologyId);

            // 从 TTL 解析 rdfs:label 映射 + 数据属性数据类型（Jena 一次性解析）
            java.util.Map<String, String> iriLabelMap = new java.util.LinkedHashMap<>();
            java.util.Set<String> dtPropIris = new java.util.LinkedHashSet<>();
            java.util.Map<String, String> dtPropRangeMap = new java.util.LinkedHashMap<>();
            // TTL 中声明的类（IRI → label）：DB ObjectType 缺失/不全时补齐，避免词汇表里看不到真实类
            java.util.Map<String, String> ttlClassLabels = new java.util.LinkedHashMap<>();
            String ttlPath = ontology.getTtlPath();
            if (ttlPath != null && Files.exists(Paths.get(ttlPath))) {
                Model vocabModel = ModelFactory.createDefaultModel();
                try (java.io.InputStream ttlIn = Files.newInputStream(Paths.get(ttlPath))) {
                    vocabModel.read(ttlIn, null, "TURTLE");
                }
                String rdfsNs = "http://www.w3.org/2000/01/rdf-schema#";
                String owlNs = "http://www.w3.org/2002/07/owl#";
                // 收集所有有 rdfs:label 的资源
                vocabModel.listResourcesWithProperty(vocabModel.getProperty(rdfsNs + "label"))
                    .forEachRemaining(res -> {
                        String iri = res.getURI();
                        if (iri != null) {
                            String label = getStringValue(vocabModel, res, rdfsNs + "label");
                            if (label != null && !label.isBlank()) iriLabelMap.put(iri, label);
                        }
                    });
                // 收集 TTL 声明的类（作为 DB ObjectType 的补齐来源）
                vocabModel.listResourcesWithProperty(
                    org.apache.jena.vocabulary.RDF.type,
                    vocabModel.getResource(owlNs + "Class"))
                    .forEachRemaining(res -> {
                        String iri = res.getURI();
                        if (iri != null) {
                            String label = iriLabelMap.getOrDefault(iri, "");
                            ttlClassLabels.putIfAbsent(iri, label);
                        }
                    });
                // 收集 DatatypeProperty 及其 rdfs:range 数据类型（供 LLM 判断数字不加引号/字符串加引号）
                vocabModel.listResourcesWithProperty(
                    org.apache.jena.vocabulary.RDF.type,
                    vocabModel.getResource(owlNs + "DatatypeProperty"))
                    .forEachRemaining(res -> {
                        if (res.getURI() != null) {
                            dtPropIris.add(res.getURI());
                            org.apache.jena.rdf.model.Statement rangeStmt = res.getProperty(vocabModel.getProperty(rdfsNs + "range"));
                            if (rangeStmt != null && rangeStmt.getObject().isResource()) {
                                dtPropRangeMap.put(res.getURI(), xsdShortName(rangeStmt.getObject().asResource().getURI()));
                            }
                        }
                    });
            }

            StringBuilder sb = new StringBuilder();
            sb.append("## 可用本体词汇表（swrlRule中必须使用以下标准IRI作为atom名称，禁止使用中文名称）\n\n");

            // 类（DB ObjectType 为主，含父子层级；DB 缺失/不全时用 TTL 声明的类补齐）
            java.util.Map<String, String> classLines = new java.util.LinkedHashMap<>();
            if (objTypes != null) {
                for (ObjectType ot : objTypes) {
                    String iri = ot.getIri();
                    String name = swrlShortName(iri);
                    String label = ot.getLabel();
                    if (!name.isBlank()) {
                        StringBuilder line = new StringBuilder(name);
                        if (label != null && !label.isBlank()) line.append(" → ").append(label);
                        if (ot.getParentIri() != null && !ot.getParentIri().isBlank()) {
                            line.append("  (subClassOf ").append(swrlShortName(ot.getParentIri())).append(")");
                        }
                        classLines.putIfAbsent(name, line.toString());
                    }
                }
            }
            for (java.util.Map.Entry<String, String> e : ttlClassLabels.entrySet()) {
                String name = swrlShortName(e.getKey());
                if (name.isBlank() || classLines.containsKey(name)) continue;
                classLines.put(name, e.getValue() == null || e.getValue().isBlank()
                        ? name : name + " → " + e.getValue());
            }
            if (!classLines.isEmpty()) {
                sb.append("### 类IRI\n");
                for (String line : classLines.values()) sb.append(line).append("\n");
                sb.append("\n");
            }

            // 对象属性（从 DB LinkType，按 IRI 去重；附 domain→range 关系）
            if (linkTypes != null && !linkTypes.isEmpty()) {
                sb.append("### 对象属性IRI（格式: 属性IRI(domain类 → range类)）\n");
                java.util.Set<String> seen = new java.util.LinkedHashSet<>();
                for (LinkType lt : linkTypes) {
                    String iri = lt.getIri();
                    if (iri != null && !iri.isBlank() && seen.add(iri)) {
                        String name = swrlShortName(iri);
                        String label = lt.getLabel();
                        String domain = swrlShortName(lt.getSourceType());
                        String range = swrlShortName(lt.getTargetType());
                        sb.append(name);
                        if (!domain.isEmpty() || !range.isEmpty()) {
                            sb.append("(").append(domain.isEmpty() ? "?" : domain)
                              .append(" → ").append(range.isEmpty() ? "?" : range).append(")");
                        }
                        if (label != null && !label.isBlank()) sb.append(" → ").append(label);
                        sb.append("\n");
                    }
                }
                sb.append("\n");
            }

            // 数据属性（从 TTL 解析，附数据类型）
            if (!dtPropIris.isEmpty()) {
                sb.append("### 数据属性IRI（格式: 属性IRI : 数据类型）\n");
                for (String iri : dtPropIris) {
                    String name = swrlShortName(iri);
                    String label = iriLabelMap.get(iri);
                    String range = dtPropRangeMap.get(iri);
                    sb.append(name);
                    if (range != null && !range.isBlank()) sb.append(" : ").append(range);
                    if (label != null && !label.isBlank()) sb.append(" → ").append(label);
                    sb.append("\n");
                }
                sb.append("\n");
            }

            // ★ 附本体 TTL 结构片段作为生成参考（精确 domain/range/subClassOf/数据类型，去中文 label/comment 噪声）
            String ttlRef = buildSwrlTtlReference(ttlPath);
            if (!ttlRef.isBlank()) {
                sb.append("### 本体 TTL 结构参考（精确的 domain/range/subClassOf/数据类型，据此判断属性属于哪个类）\n\n")
                  .append(ttlRef).append("\n");
            }

            return sb.toString();
        } catch (Exception e) {
            log.warn("构建SWRL词汇表失败: {}", e.getMessage());
            return "";
        }
    }

    /** IRI → SWRL 短名称（去掉命名空间前缀/尖括号/前导冒号），用于原子名；无法确定命名空间时取最后一个 # 或 / 后的本地名。 */
    private String swrlShortName(String iri) {
        if (iri == null || iri.isBlank()) return "";
        String name = iri.trim();
        if (name.startsWith("<") && name.endsWith(">")) {
            name = name.substring(1, name.length() - 1).trim();
        }
        name = name.replace("http://ontomind.org/ontology#", "");
        if (name.contains("#") || name.contains("/")) {
            int idx = Math.max(name.lastIndexOf('#'), name.lastIndexOf('/'));
            name = name.substring(idx + 1);
        }
        if (name.startsWith(":")) name = name.substring(1);
        return name;
    }

    /**
     * SWRL 词汇表展示用短名：{@code :Name} / 完整 IRI 都取英文本地名。
     * <p>不能用 {@link #getShortName(String, String)}——它遇到 {@code :Name}（无 # /）会回退到中文 label，
     * 导致前端把中文当 atom 名喂给 LLM，生成出本体里不存在的“中文类”。</p>
     */
    private String swrlAtomName(String iri, String fallback) {
        String name = swrlShortName(iri);
        if (!name.isBlank()) return name;
        return fallback != null ? fallback : (iri != null ? iri : "");
    }

    /** XSD 数据类型 URI → 短名称（如 http://www.w3.org/2001/XMLSchema#integer → integer）。 */
    private String xsdShortName(String uri) {
        if (uri == null) return null;
        if (uri.contains("#")) return uri.substring(uri.lastIndexOf('#') + 1);
        if (uri.contains("/")) return uri.substring(uri.lastIndexOf('/') + 1);
        return uri;
    }

    /** 从 TTL 文件提取结构片段（类/属性声明 + domain/range/subClassOf），去掉中文 label/comment 噪声并限长。 */
    private String buildSwrlTtlReference(String ttlPath) {
        try {
            if (ttlPath == null || !Files.exists(Paths.get(ttlPath))) return "";
            String ttl = Files.readString(Paths.get(ttlPath), StandardCharsets.UTF_8);
            StringBuilder clean = new StringBuilder();
            for (String line : ttl.split("\n")) {
                String stripped = line.trim();
                if (stripped.matches("(?s).*rdfs:label\\s+\"[^\"]*[一-鿿].*")) continue;
                if (stripped.contains("rdfs:comment")) continue;
                if (stripped.contains("a owl:Class") || stripped.contains("a owl:ObjectProperty")
                        || stripped.contains("a owl:DatatypeProperty") || stripped.contains("rdfs:domain")
                        || stripped.contains("rdfs:range") || stripped.contains("rdfs:subClassOf")) {
                    clean.append(line).append("\n");
                }
            }
            String result = clean.toString();
            // 上限放宽到 48000（约 12k tokens）：原来的 8000 字符硬截会让大本体后半段的类/属性
            // 完全进不了规则生成上下文，LLM 只能凭记忆编类名 → 规则引用 TTL 里不存在的类。
            final int maxRefChars = 48000;
            if (result.length() > maxRefChars) {
                int cut = result.lastIndexOf('\n', maxRefChars);
                result = cut > 0 ? result.substring(0, cut) : result.substring(0, maxRefChars);
            }
            return result;
        } catch (Exception e) {
            return "";
        }
    }

    /** 从 link_type 表统计对象属性关系数（每个 domain-range 对算一条，与 Protégé 显示一致） */
    private int countObjectPropertyLinks(String ontologyId) {
        try {
            return ontologyService.findLinkTypes(ontologyId).size();
        } catch (Exception e) {
            return 0;
        }
    }

    /** 构建 SWRL 补全 prompt 中的词汇表部分（类 + 对象属性 + 数据属性 IRI 映射） */
    private String buildSwrlVocabulary(
            List<Map<String, String>> classes,
            List<Map<String, String>> objectProperties,
            List<Map<String, String>> dataProperties) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 可用本体词汇表（swrlRule中必须使用以下标准IRI作为atom名称，禁止使用中文名称）\n\n");

        // 类（每个类一行）
        if (classes != null && !classes.isEmpty()) {
            sb.append("### 类IRI（每个类仅一个条目）\n");
            for (Map<String, String> cls : classes) {
                String iri = safeString(((java.util.Map<?, ?>) cls).get("iri"));
                String label = safeString(((java.util.Map<?, ?>) cls).get("label"));
                if (iri != null && !iri.isBlank()) {
                    String name = iri.replace("http://ontomind.org/ontology#", "").replace(":", "");
                    sb.append(name);
                    if (label != null && !label.isBlank()) sb.append(" → ").append(label);
                    sb.append("\n");
                }
            }
            sb.append("\n");
        }

        // 对象属性（按IRI去重，每个属性一行）
        if (objectProperties != null && !objectProperties.isEmpty()) {
            sb.append("### 对象属性IRI\n");
            java.util.Set<String> seen = new java.util.LinkedHashSet<>();
            for (Map<String, String> prop : objectProperties) {
                String iri = safeString(((java.util.Map<?, ?>) prop).get("iri"));
                String label = safeString(((java.util.Map<?, ?>) prop).get("label"));
                if (iri != null && !iri.isBlank() && seen.add(iri)) {
                    String name = iri.replace("http://ontomind.org/ontology#", "").replace(":", "");
                    sb.append(name);
                    if (label != null && !label.isBlank()) sb.append(" → ").append(label);
                    sb.append("\n");
                }
            }
            sb.append("\n");
        }

        // 数据属性（按IRI去重，每个属性一行）
        if (dataProperties != null && !dataProperties.isEmpty()) {
            sb.append("### 数据属性IRI\n");
            java.util.Set<String> seen = new java.util.LinkedHashSet<>();
            for (Map<String, String> prop : dataProperties) {
                String iri = safeString(((java.util.Map<?, ?>) prop).get("iri"));
                String label = safeString(((java.util.Map<?, ?>) prop).get("label"));
                if (iri != null && !iri.isBlank() && seen.add(iri)) {
                    String name = iri.replace("http://ontomind.org/ontology#", "").replace(":", "");
                    sb.append(name);
                    if (label != null && !label.isBlank()) sb.append(" → ").append(label);
                    sb.append("\n");
                }
            }
            sb.append("\n");
        }

        return sb.toString();
    }

    @GetMapping("/versions")
    @Operation(summary = "获取所有本体列表（用于版本管理）")
    public Result<Map<String, Object>> getAllOntologyVersions(
            @RequestParam(value = "name", required = false) String ontologyName) {
        // 全量查询 + 内存过滤
        List<Ontology> all = ontologyService.findAll();
        if (ontologyName != null && !ontologyName.isBlank()) {
            String searchLower = ontologyName.toLowerCase().trim();
            all = all.stream()
                .filter(o -> o.getName() != null && o.getName().toLowerCase().contains(searchLower))
                .collect(Collectors.toList());
        }

        Map<String, Ontology> latestMap = new HashMap<>();
        for (Ontology o : all) {
            Ontology existing = latestMap.get(o.getName());
            if (existing == null || compareVersions(o.getVersion(), existing.getVersion()) > 0) {
                latestMap.put(o.getName(), o);
            }
        }

        List<Map<String, Object>> versions = new ArrayList<>();
        for (Ontology o : all) {
            Map<String, Object> v = new HashMap<>();
            v.put("id", o.getId());
            v.put("version", o.getVersion());
            v.put("versionName", o.getVersionName());
            v.put("name", o.getName());
            v.put("description", o.getDescription());
            v.put("status", o.getStatus());
            v.put("classCount", o.getClassCount());
            v.put("propertyCount", o.getPropertyCount());
            v.put("ttlPath", o.getTtlPath());
            v.put("instantiated", o.getInstantiated());
            v.put("createdAt", o.getCreatedAt());
            v.put("updatedAt", o.getUpdatedAt());
            Ontology latest = latestMap.get(o.getName());
            v.put("current", latest != null && latest.getId().equals(o.getId()));
            v.put("sourceMdFileName", o.getSourceMdFileName());
            v.put("sourceMdFileId", o.getSourceMdFileId());
            v.put("sourceModelName", o.getSourceModelName());
            v.put("mergeSource", o.getMergeSource());
            v.put("ttlGeneratedAt", o.getTtlGeneratedAt());
            // 补充多表关系领域信息（仅按多表语义关系构建的本体，无源文件，用领域名填充第4列）
            v.put("domainId", o.getDomainId());
            v.put("domainName", resolveDomainName(o.getDomainId()));
            // 补充统计信息
            v.put("ruleCount", ruleService.findByOntologyId(o.getId()).size());
            v.put("individualCount", countIndividualsFromTtl(o.getTtlPath()));
            v.put("objectPropertyCount", countObjectPropertyLinks(o.getId()));
            v.put("dataPropertyCount", countDataPropertiesFromDb(o.getId()));
            versions.add(v);
        }
        versions.sort((a, b) -> {
            String va = (String) a.get("version");
            String vb = (String) b.get("version");
            return vb != null ? compareVersions(vb, va) : -1;
        });

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", versions);
        result.put("totalElements", versions.size());
        result.put("totalPages", 1);
        result.put("number", 0);
        result.put("size", versions.size());
        return Result.success(result);
    }

    @GetMapping("/{id}/versions")
    @Operation(summary = "获取指定本体的版本列表")
    public Result<List<Map<String, Object>>> getVersions(@PathVariable String id) {
        Ontology current = ontologyService.findById(id);
        String ontologyName = current != null ? current.getName() : "";
        List<Ontology> all = ontologyService.findAll().stream()
                .filter(o -> ontologyName.equals(o.getName()))
                .toList();
        List<Map<String, Object>> versions = new ArrayList<>();
        for (Ontology o : all) {
            Map<String, Object> v = new HashMap<>();
            v.put("id", o.getId());
            v.put("version", o.getVersion());
            v.put("versionName", o.getVersionName());
            v.put("name", o.getName());
            v.put("description", o.getDescription());
            v.put("status", o.getStatus());
            v.put("classCount", o.getClassCount());
            v.put("propertyCount", o.getPropertyCount());
            v.put("ttlPath", o.getTtlPath());
            v.put("instantiated", o.getInstantiated());
            v.put("createdAt", o.getCreatedAt());
            v.put("updatedAt", o.getUpdatedAt());
            v.put("current", o.getId().equals(current != null ? current.getId() : ""));
            v.put("ruleCount", ruleService.findByOntologyId(o.getId()).size());
            v.put("individualCount", countIndividualsFromTtl(o.getTtlPath()));
            v.put("objectPropertyCount", countObjectPropertyLinks(o.getId()));
            v.put("dataPropertyCount", countDataPropertiesFromDb(o.getId()));
            v.put("sourceMdFileName", o.getSourceMdFileName());
            v.put("sourceMdFileId", o.getSourceMdFileId());
            v.put("sourceModelName", o.getSourceModelName());
            v.put("mergeSource", o.getMergeSource());
            v.put("ttlGeneratedAt", o.getTtlGeneratedAt());
            v.put("domainId", o.getDomainId());
            v.put("domainName", resolveDomainName(o.getDomainId()));
            versions.add(v);
        }
        versions.sort((a, b) -> {
            String va = (String) a.get("version");
            String vb = (String) b.get("version");
            return vb != null ? compareVersions(vb, va) : -1;
        });
        return Result.success(versions);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/save-version")
    @Operation(summary = "保存本体提取结果为新版本")
    public Result<Ontology> saveVersion(@RequestBody Map<String, Object> body) {
        try {
            return doSaveVersion(body);
        } catch (Exception e) {
            log.error("保存本体版本失败", e);
            String msg = e.getMessage();
            if (msg != null && msg.contains("tm_business_rule_type_check")) {
                return Result.error(500, "保存失败：业务规则类型不支持（数据库约束未包含SWRL类型），请联系管理员执行SQL修复");
            }
            return Result.error(500, "保存本体版本失败: " + (msg != null ? msg : e.getClass().getSimpleName()));
        }
    }

    @SuppressWarnings("unchecked")
    private Result<Ontology> doSaveVersion(Map<String, Object> body) throws Exception {
        String name = safeString(body.get("name"));
        String versionName = safeString(body.get("versionName"));

        // ★ 检查版本号是否重复：同一本体名称下，versionName 必须唯一
        if (name != null && !name.isBlank() && versionName != null && !versionName.isBlank()) {
            boolean versionExists = ontologyService.findAll().stream()
                    .anyMatch(o -> name.equals(o.getName()) && versionName.equals(o.getVersionName()));
            if (versionExists) {
                throw new IllegalArgumentException("版本号 '" + versionName + "' 已存在，请修改版本号后重新保存");
            }
        }

        // ★ 类对齐确定性兜底（须在 generateTtlFromExtraction 之前，否则桥接三元组不进 TTL）
        applyDeterministicClassAlignments(body);
        // ★ 属性对齐（档位1）：类真合并后，概念数据属性 ↔ DB列数据属性 的 owl:equivalentProperty 桥接
        alignPropertiesToConcept(body);

        // ★ SWRL 原子名对齐本体 IRI（须在 generateTtlFromExtraction 之前）：
        //   提取 LLM 看不到后端最终生成的 TTL，规则里常出现中文类名/属性名、大小写漂移、编造名，
        //   直接展开会在 TTL 里留下悬空类/属性引用（中文谓词还会被 ASCII 正则吞掉）。此处按 label + 归一化名确定性对齐。
        List<String> swrlClassAlignWarnings = new ArrayList<>();
        int alignedRuleCount = alignSwrlAtomsToOntology(body, swrlClassAlignWarnings);
        if (alignedRuleCount > 0) {
            log.info("[SWRL类对齐] doSaveVersion 修正 {} 条规则的类引用", alignedRuleCount);
        }

        // ★ 落库前清理恒假/恒真自比较死规则（须在 generateTtlFromExtraction 之前，否则 TTL 已生成）
        int removedRules = sanitizeSwrlDeadRules(body);
        if (removedRules > 0) {
            log.info("[SWRL清理] doSaveVersion 共删除 {} 条恒假/恒真死规则", removedRules);
        }

        // ★ 禁止对象属性 IRI 出现中文（版本保存路径同样兜底）
        int sanitizedObjProps = sanitizeObjectPropertyIris(body);
        if (sanitizedObjProps > 0) {
            log.info("[对象属性IRI去中文] doSaveVersion 共修正 {} 个含中文的对象属性 IRI", sanitizedObjProps);
        }

        String originalLlmTtl = safeString(body.get("ttlContent")); // ★ LLM原始TTL，后面会被覆盖
        String ttlContent = originalLlmTtl;
        if (ttlContent == null || ttlContent.isBlank()) {
            ttlContent = generateTtlFromExtraction(body);
        }
        // 将大模型生成的TTL中 Ontology 的 rdfs:label 和 owl:versionInfo 替换为对话框填写的本体模型名称和版本号名称
        if (name != null && !name.isBlank()) {
            ttlContent = ttlContent.replaceFirst(
                    "(rdfs:label\\s*\")([^\"]*)(\")",
                    "$1" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "$3");
        }
        if (versionName != null && !versionName.isBlank()) {
            ttlContent = ttlContent.replaceFirst(
                    "(owl:versionInfo\\s*\")([^\"]*)(\")",
                    "$1" + versionName.replace("\\", "\\\\").replace("\"", "\\\"") + "$3");
        }
        ttlContent = cleanTtlContent(ttlContent);

        // ★ 修复 TTL 语法（中文IRI、SWRL简写等），确保 Jena 可正确解析
        String fixedTtlContent = TtlSyntaxFixer.fixAll(ttlContent);
        if (!fixedTtlContent.equals(ttlContent)) {
            log.info("TTL内容已修复（中文IRI、SWRL语法等）");
            ttlContent = fixedTtlContent;
        }

        // ★ 从修复后的 TTL 提取 SWRL 表达式（须用 fix 后的 ttlContent，而非未 fix 的原始 LLM TTL：
        //    否则 LLM 的 SWRL 段若含语法问题，Jena 解析失败 → 回填源为空 → 下方回填失效，
        //    JSON 有规则桩但 swrlRule 全空时 SWRL 就会全部丢失）
        java.util.Map<String, String> llmSwrlByIri = extractSwrlExpressionsFromTtl(ttlContent);
        // ★ 修复「保存时 SWRL 规则为空桩 → 推理 0 推断」：在 JSON 重建 TTL 之前，
        //    用 LLM TTL 的 SWRL 表达式回填 JSON rules 的空 swrlRule 桩，
        //    使 generateTtlFromExtraction 生成完整 SWRL 原子而非 swrl:body rdf:nil 空桩。
        populateRulesFromLlmSwrl(body, llmSwrlByIri);

        // ★ 捕获 LLM 原始 TTL（clean+fix 后），用于后续 JSON 重建时回填 owl:propertyChainAxiom 属性链
        String llmTtlWithChains = ttlContent;

        // ★ TTL 完整性处理：类/属性段始终从 JSON 数组重建（确定性），
        //    确保自动补全/合并后的数据属性（如 owl:hasKey 引用的主键属性）不会悬空。
        //    SWRL 规则段优先级：
        //    1. 如果 JSON rules 中已有 swrlRule 表达式 → 全量从 JSON 生成（类+属性+SWRL），
        //       跳过 LLM TTL 中的 SWRL 段（避免 Protégé 简写兼容问题）。
        //    2. 否则类/属性仍从 JSON 重建，但保留 LLM TTL 中的 SWRL 段（若存在），
        //       避免 Agent 模式下 LLM 生成的规则丢失。
        @SuppressWarnings("unchecked")
        List<Map<String, String>> objPropsCheck = (List<Map<String, String>>) body.get("objectProperties");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> dataPropsCheck = (List<Map<String, String>>) body.get("dataProperties");
        // ★ 后端兜底①：head 结论若写成未绑定变量（如 suspectedOf(?c, ?lf)，?lf 不在 body），
        //   违反 DL-safe → 规则永远 0 推断。将其转成「规则名」字面量结论，再交给下方
        //   reconcileObjectPropertyMisuse 把对象属性降级为数据属性。
        normalizeSwrlHeadConclusions(body);
        // ★ 后端兜底：对象属性被规则当数据属性用 → 降级为 DatatypeProperty（在 JSON 重建前改 body，重建自然生效）
        reconcileObjectPropertyMisuse(body);
        // ★ head 结论属性 domain 自动补全：populate 从 LLM TTL 回填的规则晚于 alignSwrlAtomsToOntology，
        //   这里再对全部规则跑一遍（幂等），确保 JSON 重建 TTL 时 union domain 覆盖规则主语类
        reconcileSwrlHeadPropertyDomains(body);
        // ★ 记录 sanitize 降级之前 JSON 是否有非空 swrlRule（populate 回填 + normalize/reconcile 改写后）。
        //    用于区分「LLM 没写 SWRL + 回填失败（需用 LLM TTL 段兜底）」vs
        //    「sanitize 有意降级（需让降级生效、不保留 LLM TTL 段里的坏规则）」。
        boolean jsonHasSwrlExprsBeforeSanitize = false;
        {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rulesPreSanitize = (List<Map<String, Object>>) body.get("rules");
            if (rulesPreSanitize != null) {
                for (Map<String, Object> r : rulesPreSanitize) {
                    String swrl = r.get("swrlRule") != null ? r.get("swrlRule").toString() : "";
                    if (!swrl.isBlank()) { jsonHasSwrlExprsBeforeSanitize = true; break; }
                }
            }
        }
        // ★ P1+P2：SWRL 规则结构校验 + 降级强制执行。
        //   必须放在 populateRulesFromLlmSwrl 之后（否则 LLM 回填会把刚置空的 swrlRule 重新填回），
        //   且放在下方 generateTtlFromExtraction 重建之前（否则降级不生效）。
        List<String> swrlStructWarnings = sanitizeSwrlRuleStructure(body);
        if (swrlStructWarnings != null && !swrlStructWarnings.isEmpty()) {
            log.info("[SWRL降级] doSaveVersion 共降级 {} 条不可表达/结构损坏规则", swrlStructWarnings.size());
        }
        int jsonObjPropCount = objPropsCheck != null ? objPropsCheck.size() : 0;
        int jsonDataPropCount = dataPropsCheck != null ? dataPropsCheck.size() : 0;
        if (jsonObjPropCount > 0 || jsonDataPropCount > 0) {
            // ★ JSON rules（仅用于日志统计；SWRL 来源判断用 sanitize 之前的 jsonHasSwrlExprsBeforeSanitize）
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rulesCheck = (List<Map<String, Object>>) body.get("rules");

            // ★ 先在 ttlContent 被 JSON 重建覆盖前，提取 LLM TTL 中已修复的 SWRL 段（若存在）
            String llmSwrlSection = extractSwrlSection(ttlContent);

            // ★ 类+属性段始终从 JSON 重建（确定性，含 owl:hasKey 与自动补全属性）
            String rebuiltTtl = generateTtlFromExtraction(body);
            ttlContent = TtlSyntaxFixer.fixAll(rebuiltTtl);

            if (jsonHasSwrlExprsBeforeSanitize) {
                // JSON 已有 swrlRule 表达式（LLM 写或 populate 回填）→ generateTtlFromExtraction 已全量生成 SWRL，
                // 含 sanitize 降级后的空桩；降级规则不保留 LLM TTL 段里的坏规则。
                log.info("TTL从JSON全量生成(含SWRL): JSON规则数={}",
                        rulesCheck != null ? rulesCheck.size() : 0);
            } else {
                // ★ JSON 无 swrlRule 表达式：只要 LLM TTL 有 SWRL 段就保留（无论 JSON 有无规则桩）。
                //    否则「JSON 有规则桩但 swrlRule 全空」时（LLM 只在 ttlContent 写 SWRL、JSON 未写），
                //    generateTtlFromExtraction 生成的 rdf:nil 空桩会覆盖 LLM 真实 SWRL 段 → SWRL 全部丢失。
                if (llmSwrlSection != null && !llmSwrlSection.isBlank()) {
                    // 先剥掉重建 TTL 里的空桩 SWRL 段，再追加 LLM 真实 SWRL 段，避免两段并存。
                    ttlContent = stripSwrlSection(ttlContent) + llmSwrlSection;
                    log.info("TTL类/属性从JSON重建，保留LLM SWRL段(长度={})", llmSwrlSection.length());
                } else {
                    log.info("TTL类/属性从JSON重建(无SWRL规则)");
                }
            }
        }

        // ★ owl:hasKey 兜底：若 TTL 尚未包含 hasKey（LLM 原始 TTL 未生成），追加后端主键约束
        if (!ttlContent.contains("owl:hasKey")) {
            String hasKeyTriples = buildHasKeyTriples(body);
            if (!hasKeyTriples.isBlank()) {
                ttlContent = ttlContent.trim() + "\n\n# owl:hasKey (后端从DB主键生成)\n" + hasKeyTriples;
            }
        }

        // ★ 类对齐兜底：确保 owl:equivalentClass / rdfs:subClassOf 桥接三元组已存在于 TTL
        //    （当 LLM 原始 ttlContent 被原样采用、未触发重建时，补上概念类↔表类桥接，逐条去重）
        String alignmentTriples = buildClassAlignmentTriples(body);
        if (!alignmentTriples.isBlank()) {
            StringBuilder missingAlignments = new StringBuilder();
            for (String line : alignmentTriples.split("\n")) {
                String triple = line.trim();
                if (triple.isEmpty()) continue;
                if (!ttlContent.contains(triple)) {
                    missingAlignments.append(triple).append("\n");
                }
            }
            if (missingAlignments.length() > 0) {
                ttlContent = ttlContent.trim() + "\n\n# 类对齐桥接 (LLM对齐: 概念类 ↔ 表类)\n" + missingAlignments;
            }
        }

        // ★ 属性对齐兜底（档位1）：确保 owl:equivalentProperty 桥接三元组已存在于 TTL
        String propAlignmentTriples = buildPropertyAlignmentTriples(body);
        if (!propAlignmentTriples.isBlank()) {
            StringBuilder missingPropAlignments = new StringBuilder();
            for (String line : propAlignmentTriples.split("\n")) {
                String triple = line.trim();
                if (triple.isEmpty()) continue;
                if (!ttlContent.contains(triple)) {
                    missingPropAlignments.append(triple).append("\n");
                }
            }
            if (missingPropAlignments.length() > 0) {
                ttlContent = ttlContent.trim() + "\n\n# 属性对齐桥接 (档位1: 概念属性 ↔ DB列属性)\n" + missingPropAlignments;
            }
        }

        // ★ SWRL domain 一致性校验兜底：告警但不阻断保存
        List<String> swrlWarnings = new ArrayList<>(swrlClassAlignWarnings);
        if (swrlStructWarnings != null) swrlWarnings.addAll(swrlStructWarnings);
        try {
            List<String> domainWarnings = validateSwrlDomainConsistency(body);
            if (domainWarnings != null) swrlWarnings.addAll(domainWarnings);
            ttlContent = surfaceSwrlDomainWarnings(ttlContent, swrlWarnings);
        } catch (Exception e) {
            log.warn("[SWRL domain校验] 校验执行失败(忽略): {}", e.getMessage());
        }

        // 查找同名本体的最新版本号
        String nextVersion = "1.0.0";
        List<Ontology> existing = ontologyService.findAll().stream()
                .filter(o -> name != null && name.equals(o.getName()))
                .sorted((a, b) -> compareVersions(b.getVersion(), a.getVersion()))
                .toList();
        if (!existing.isEmpty()) {
            nextVersion = incrementVersion(existing.get(0).getVersion());
        }

        // ★ TTL 层兜底：删除含恒假自比较的 swrl:Imp 死规则（覆盖 JSON rules 清理不到的存量/LLM TTL）
        ttlContent = sanitizeSwrlDeadRulesInTtl(ttlContent);

        // ★ 兜底声明规则中被当数据属性用却未声明的属性（如 :suspicionType），否则推理 0 推断
        ttlContent = declareMissingSwrlDataProperties(ttlContent);

        // ★ 回填 LLM TTL 中的 owl:propertyChainAxiom 属性链公理（JSON 重建会丢失，见 extractPropertyChainAxiomSection）
        ttlContent = ensurePropertyChainAxioms(ttlContent, llmTtlWithChains);

        // ★ 额外 OWL 公理（JSON axioms）兜底：LLM 返回了非空 ttlContent、跳过重建时也要补上
        ttlContent = ensureAxiomsInTtl(ttlContent, body);
        // axioms 是 LLM 原文，落地前统一过一遍语法修复
        ttlContent = TtlSyntaxFixer.fixAll(ttlContent);

        // ★ 落库前 Jena 语法自检（与 doSaveExtraction 同口径）：fixAll 兜底不完整时回退全量重建。
        String firstTtlError = ttlParseError(ttlContent);
        if (firstTtlError != null) {
            log.warn("[本体版本] 落库前 TTL 解析失败，回退全量重建（JSON 权威）: error={}", firstTtlError);
            ttlContent = TtlSyntaxFixer.fixAll(generateTtlFromExtraction(body));
            String finalTtlError = ttlParseError(ttlContent);
            if (finalTtlError != null) {
                // ★ 合法性兜底：若仅「额外公理段」非法，丢弃该段后保存（类/属性/规则仍完整）
                String withoutAxioms = stripAxiomsSection(ttlContent);
                if (withoutAxioms != null && !withoutAxioms.equals(ttlContent) && ttlParses(withoutAxioms)) {
                    log.warn("[本体版本] TTL 合法性兜底：丢弃额外公理段后解析通过。原错误: {}", finalTtlError);
                    ttlContent = withoutAxioms;
                } else {
                    String dumpPath = dumpInvalidTtl(ttlContent, "saveVersion");
                    throw new IllegalStateException("生成的本体 TTL 未通过 Jena 解析: " + finalTtlError + "；TTL 已转储: " + dumpPath);
                }
            }
        }

        // 保存 TTL 文件
        String ttlDir = storageBaseDir + "/ttl";
        String ontologyId = java.util.UUID.randomUUID().toString();
        String ttlPath = ttlDir + "/" + ontologyId + ".ttl";
        try {
            Files.createDirectories(Paths.get(ttlDir));
            Files.writeString(Paths.get(ttlPath), ttlContent, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("TTL 文件写入失败: path={}, error={}", ttlPath, e.getMessage(), e);
            throw new RuntimeException("TTL 文件保存失败: " + e.getMessage(), e);
        }

        // 统计
        @SuppressWarnings("unchecked")
        List<Map<String, String>> classes = (List<Map<String, String>>) body.get("classes");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> objProps = (List<Map<String, String>>) body.get("objectProperties");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> dataProps = (List<Map<String, String>>) body.get("dataProperties");

        // ★ 保存领域关联
        String savedDomainId = safeString(body.get("domainId"));

        // 创建本体记录
        Ontology ontology = Ontology.builder()
                .name(name)
                .description(safeString(body.getOrDefault("description", "")))
                .versionName(versionName)
                .version(nextVersion)
                .classCount(classes != null ? classes.size() : 0)
                .propertyCount(((objProps != null ? objProps.size() : 0) + (dataProps != null ? dataProps.size() : 0)))
                .ttlPath(ttlPath)
                .status(Ontology.Status.draft)
                .sourceMdFileName(safeString(body.get("sourceMdFileName")))
                .sourceMdFileId(safeString(body.get("sourceMdFileId")))
                .sourceModelName(safeString(body.get("sourceModelName")))
                .mergeSource(safeString(body.get("mergeSource")))
                .domainId(savedDomainId != null && !savedDomainId.isBlank() ? savedDomainId : null)
                .ttlGeneratedAt(LocalDateTime.now())
                .build();
        Ontology saved = ontologyService.create(ontology);
        // ★ 归档到 MinIO：本体模型/<模型名>/<版本>.ttl（含增量合并生成的新版本）
        ttlArchiveService.archive(saved, ttlContent);

        // ★ 诊断：打印 TTL 末尾内容，便于定位 Jena EOF 解析错误
        try {
            String[] ttlLines = ttlContent.split("\n", -1);
            int totalLines = ttlLines.length;
            int previewStart = Math.max(0, totalLines - 8);
            StringBuilder diag = new StringBuilder();
            for (int i = previewStart; i < totalLines; i++) {
                diag.append(String.format("  [%d] %s\n", i + 1,
                        ttlLines[i].length() > 120 ? ttlLines[i].substring(0, 120) + "..." : ttlLines[i]));
            }
            log.info("TTL末尾诊断(saveVer) 共{}行 最后{}行:\n{}", totalLines, totalLines - previewStart, diag.toString());
        } catch (Exception ignored) {}

        // 自动加载 TTL 到 TDB2 三元组存储，使其立即可查询
        try {
            reasoningService.loadTtlContent(resolveTenantId(saved.getId()), ttlContent, saved.getId());
            saved.setInstantiated(true);
            ontologyService.update(saved.getId(), saved);
            log.info("本体保存并自动加载到TDB2: id={}, name={}", saved.getId(), name);
        } catch (Exception e) {
            log.warn("本体已保存但自动加载TDB2失败（不影响本体保存）: id={}, error={}", saved.getId(), e.getMessage());
        }

        // 创建对象类型
        if (classes != null) {
            for (Map<String, String> cls : classes) {
                ObjectType objType = new ObjectType();
                objType.setOntologyId(saved.getId());
                objType.setIri(getWithFallback(cls, "iri", "id"));
                objType.setLabel(getWithFallback(cls, "label", "name"));
                objType.setParentIri(getParentIri(cls));
                objType.setDescription(safeString(((java.util.Map<?, ?>) cls).get("description")));
                ontologyService.createObjectType(saved.getId(), objType);
            }
        }
        // 创建对象属性（关联类型）
        // ★ 展开 owl:unionOf domain/range 为独立的类 IRI，确保前端图谱不显示
        //    "[ owl:unionOf (:A :B) ]" 而是显示实际类名
        if (objProps != null) {
            for (Map<String, String> prop : objProps) {
                Object domainRaw = ((java.util.Map<?, ?>) prop).get("domain");
                Object rangeRaw = ((java.util.Map<?, ?>) prop).get("range");
                java.util.List<String> domains = extractIrisFromDomainExpr(domainRaw);
                java.util.List<String> ranges = extractIrisFromDomainExpr(rangeRaw);

                if (domains.isEmpty()) {
                    String fallback = safeString(domainRaw);
                    if (fallback != null && !fallback.isBlank()) domains.add(fallback);
                }
                if (ranges.isEmpty()) {
                    String fallback = safeString(rangeRaw);
                    if (ranges != null && fallback != null && !fallback.isBlank()) ranges.add(fallback);
                }

                if (domains.isEmpty()) domains.add("");
                if (ranges.isEmpty()) ranges.add("");

                for (String domain : domains) {
                    for (String range : ranges) {
                        LinkType linkType = new LinkType();
                        linkType.setOntologyId(saved.getId());
                        linkType.setIri(getWithFallback(prop, "iri", "id"));
                        linkType.setLabel(getWithFallback(prop, "label", "name"));
                        linkType.setSourceType(domain);
                        linkType.setTargetType(range);
                        linkType.setDescription(safeString(((java.util.Map<?, ?>) prop).get("description")));
                        ontologyService.createLinkType(saved.getId(), linkType);
                    }
                }
            }
        }
        // ★ 属性链落库：从最终 TTL 解析 owl:propertyChainAxiom 写入 LinkType.propertyChain（含补建）
        persistPropertyChains(saved.getId(), ttlContent);
        // 保存数据属性：按 domain 分组后写入对应 ObjectType 的 propertiesJson
        if (dataProps != null && !dataProps.isEmpty()) {
            Map<String, List<Map<String, String>>> propsByDomain = new LinkedHashMap<>();
            for (Map<String, String> prop : dataProps) {
                Object domainRaw = ((java.util.Map<?, ?>) prop).get("domain");
                // domain 可能是单个 :IRI，也可能是 [ owl:unionOf (:A :B ...) ] 表达式
                java.util.List<String> domains = extractIrisFromDomainExpr(domainRaw);
                for (String domain : domains) {
                    propsByDomain.computeIfAbsent(domain, k -> new ArrayList<>()).add(prop);
                }
            }
            List<ObjectType> objectTypes = ontologyService.findObjectTypes(saved.getId());
            attachDataPropsToClasses(propsByDomain, objectTypes);
            // 更新已修改的 ObjectType
            for (ObjectType objType : objectTypes) {
                ontologyService.updateObjectType(objType.getId(), objType);
            }
        }
        // ★ 保存业务规则 — 先从 TTL 解析 SWRL 规则，避免 JSON 中的空壳 metadata 被误存为 CONDITION
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) body.get("rules");

        // 1. 用 Jena 解析 TTL，收集其中 swrl:Imp 的 label 和 IRI
        java.util.Map<String, String> swrlImpLabelByIri2 = new java.util.LinkedHashMap<>();
        java.util.Set<String> swrlImpLabels2 = new java.util.HashSet<>();
        try {
            Model ttlModel = ModelFactory.createDefaultModel();
            ttlModel.read(new java.io.ByteArrayInputStream(ttlContent.getBytes(StandardCharsets.UTF_8)), null, "TURTLE");
            String swrlNs = "http://www.w3.org/2003/11/swrl#";
            java.util.List<org.apache.jena.rdf.model.Resource> imps = ttlModel
                    .listResourcesWithProperty(org.apache.jena.vocabulary.RDF.type, ttlModel.getResource(swrlNs + "Imp"))
                    .toList();
            for (org.apache.jena.rdf.model.Resource imp : imps) {
                String localName = extractLocalName(imp.getURI());
                String label = getStringValue(ttlModel, imp, "http://www.w3.org/2000/01/rdf-schema#label");
                // ★ 若 rdfs:label 为空，回退到 rdfs:comment（TTL 经常只用 comment 命名规则）
                if (label == null || label.isBlank()) {
                    label = getStringValue(ttlModel, imp, "http://www.w3.org/2000/01/rdf-schema#comment");
                }
                if (label != null && !label.isBlank()) {
                    swrlImpLabelByIri2.put(localName, label);
                    swrlImpLabels2.add(label);
                }
            }
        } catch (Exception e) {
            log.warn("TTL 预解析 SWRL 规则失败（不影响保存）: {}", e.getMessage());
        }

        // 2. 从 TTL 直接提取 SWRL 规则到 DB
        int ttlSwrlCount2 = 0;
        try {
            Model ttlModelForSwrl = ModelFactory.createDefaultModel();
            ttlModelForSwrl.read(new java.io.ByteArrayInputStream(ttlContent.getBytes(StandardCharsets.UTF_8)), null, "TURTLE");
            ttlSwrlCount2 = extractAndPersistSwrlRules(ttlModelForSwrl, saved.getId());
            if (ttlSwrlCount2 > 0) {
                log.info("从 TTL 提取了 {} 条 SWRL 规则到 DB (saveVersion)", ttlSwrlCount2);
            }
        } catch (Exception e) {
            log.warn("从 TTL 提取 SWRL 规则失败（不影响保存）: {}", e.getMessage());
        }

        // ★ SWRL 数量一致性校验：JSON rules 数组长度 vs TTL swrl:Imp 实际提取数
        int jsonRulesCount2 = rules != null ? rules.size() : 0;
        if (jsonRulesCount2 > 0 && ttlSwrlCount2 != jsonRulesCount2) {
            log.warn("SWRL规则数量不一致(saveVersion): JSON rules={}条, TTL swrl:Imp提取={}个, 差异={}. " +
                    "可能原因: LLM遗漏规则、TTL语法错误导致Jena解析丢失、或JSON中存在空壳规则。",
                    jsonRulesCount2, ttlSwrlCount2, jsonRulesCount2 - ttlSwrlCount2);
        } else if (jsonRulesCount2 > 0) {
            log.info("SWRL规则数量一致(saveVersion): JSON rules={}条, TTL swrl:Imp={}个 ✓",
                    jsonRulesCount2, ttlSwrlCount2);
        }

        // 3. 处理 JSON rules：跳过 metadata-only stub
        if (rules != null) {
            java.util.Set<String> usedRuleNames = new java.util.HashSet<>();
            // ★ 将 existingSwrlRules 提升到 try 外部，供后续 metadata stub 匹配使用
            java.util.List<BusinessRule> existingSwrlRules = new java.util.ArrayList<>();
            try {
                existingSwrlRules = ruleService.findByOntologyId(saved.getId()).stream()
                        .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                        .collect(java.util.stream.Collectors.toList());
                for (BusinessRule r : existingSwrlRules) {
                    if (r.getName() != null) usedRuleNames.add(r.getName());
                }
            } catch (Exception ignored) {}

            for (Map<String, Object> rule : rules) {
                String ruleName = resolveRuleName(rule);
                String ruleIri = rule.get("iri") != null ? rule.get("iri").toString().replaceFirst("^:", "") : "";
                String swrlRuleField = rule.get("swrlRule") != null ? rule.get("swrlRule").toString() : null;
                String jsonDescription = rule.get("description") != null ? rule.get("description").toString() : null;
                Object conditionObj = rule.get("condition");
                Object actionObj = rule.get("action");
                boolean hasSwrlExpr = swrlRuleField != null && !swrlRuleField.isBlank();
                boolean hasCondition = conditionObj != null && !conditionObj.toString().isBlank();
                boolean hasAction = actionObj != null && !actionObj.toString().isBlank();

                // ★ 如果 JSON rule 没有任何实质内容，就是 metadata stub
                //    仅跳过那些在 TTL 中已成功解析的对应规则（避免重复），
                //    不在 TTL 中的规则仍需保存（以描述作为 SWRL 表达式回退）
                if (!hasSwrlExpr && !hasCondition && !hasAction) {
                    boolean matchedInTtl = false;
                    if (ttlSwrlCount2 > 0 && (ruleName != null || !ruleIri.isEmpty())) {
                        // ★ 匹配策略：1) TTL规则名 vs JSON名/IRI  2) TTL IRI vs JSON IRI
                        for (BusinessRule existingRule : existingSwrlRules) {
                            String existingName = existingRule.getName();
                            if (existingName != null && (existingName.equals(ruleName)
                                    || existingName.equals(ruleIri))) {
                                matchedInTtl = true; break;
                            }
                        }
                        // 反向匹配：TTL IRI名 vs JSON IRI（处理 rdfs:comment 与 IRI 不一致的情况）
                        if (!matchedInTtl && !ruleIri.isEmpty()) {
                            String ttlLabel = swrlImpLabelByIri2.get(ruleIri);
                            matchedInTtl = (ttlLabel != null);
                        }
                        // ★ 模糊匹配：当精确匹配和IRI反向匹配都失败时，
                        //    用字符重叠率检测JSON与TTL中是否表示了同一条规则
                        //    （LLM可能给同一规则起不同名称，如"100万元以上支付双签" vs "100万元以上支付需联签"）
                        if (!matchedInTtl && ruleName != null && !ruleName.isBlank()) {
                            for (BusinessRule existingRule : existingSwrlRules) {
                                String existingName = existingRule.getName();
                                if (existingName == null || existingName.isBlank()) continue;
                                double sim = computeNameSimilarity(ruleName, existingName);
                                if (sim >= 0.55) {
                                    matchedInTtl = true;
                                    log.info("模糊匹配成功(saveVersion): JSON='{}' ↔ TTL='{}', similarity={}",
                                            ruleName, existingName, String.format("%.2f", sim));
                                    break;
                                }
                            }
                        }
                    }
                    if (matchedInTtl) {
                        log.debug("跳过 SWRL metadata stub (已在TTL中): name={}, iri={}", ruleName, ruleIri);
                        continue;
                    }
                    if (ttlSwrlCount2 > 0) {
                        log.info("JSON规则未在TTL中，保存为SWRL规则(描述回退) (saveVersion): name={}, iri={}",
                                ruleName, ruleIri);
                    } else {
                        log.info("TTL未提取到SWRL规则，从JSON metadata保存规则 (saveVersion): name={}, iri={}",
                                ruleName, ruleIri);
                    }
                }

                // ★ 如果 JSON rule 已有 swrlRule 且在 TTL 中已存在（由 generateTtlFromExtraction 生成），
                //    跳过 JSON 创建，避免重复（TTL 规则已通过 extractAndPersistSwrlRules 入库）
                //    同时按 ruleName 和 ruleIri 匹配（TTL规则名可能是IRI格式如"Rule_2"，JSON规则名可能是中文label）
                //    并对 IRI 做下划线标准化：:Rule_67 ↔ Rule67（消除 generateTtlFromExtraction 序号名差异）
                boolean matchedByIri = !ruleIri.isEmpty() && usedRuleNames.contains(ruleIri);
                if (!matchedByIri && !ruleIri.isEmpty()) {
                    // 下划线标准化：Rule_67 → Rule67 去下划线匹配
                    String iriNoUnderscore = ruleIri.replace("_", "");
                    matchedByIri = usedRuleNames.contains(iriNoUnderscore);
                }
                if (hasSwrlExpr && ttlSwrlCount2 > 0
                        && (usedRuleNames.contains(ruleName) || matchedByIri)) {
                    log.debug("跳过 JSON swrlRule (TTL中已存在): name={}, iri={}", ruleName, ruleIri);
                    continue;
                }

                // 保存有实际内容的非 stub 规则
                String uniqueName = ruleName;
                int counter = 2;
                while (usedRuleNames.contains(uniqueName)) {
                    uniqueName = ruleName + "-" + counter;
                    counter++;
                }
                usedRuleNames.add(uniqueName);
                String ruleType = rule.getOrDefault("type", "CONDITION").toString();
                if (hasSwrlExpr) {
                    ruleType = "SWRL";
                }
                // 本体提取的规则元数据（无swrlExpr也无condition/action）必然是SWRL规则
                if (!hasSwrlExpr && !hasCondition && !hasAction && (ruleName != null || !ruleIri.isEmpty())) {
                    ruleType = "SWRL";
                }

                // ★ SWRL 规则表达式回退策略：
                //   当 JSON 未提供 swrlRule 且 TTL 解析失败时，使用自然语言描述作为 SWRL 表达式，
                //   避免 SWRL 列在前端显示为空。
                String effectiveSwrlRule = swrlRuleField;
                if ((effectiveSwrlRule == null || effectiveSwrlRule.isBlank())
                        && "SWRL".equalsIgnoreCase(ruleType)
                        && jsonDescription != null && !jsonDescription.isBlank()) {
                    effectiveSwrlRule = jsonDescription;
                    log.info("SWRL规则使用描述作为表达式回退: name={}, desc前80字={}",
                            uniqueName, jsonDescription.substring(0, Math.min(80, jsonDescription.length())));
                }

                String involvedClasses = null;
                Object involvedClassesObj = rule.get("involvedClasses");
                if (involvedClassesObj != null) {
                    involvedClasses = involvedClassesObj instanceof String ? involvedClassesObj.toString() : objectMapper.writeValueAsString(involvedClassesObj);
                }
                // ★ 降级规则（swrlRule 置空）LLM 不输出 involvedClasses 字段，从 name/description 反查涉及的类，
                //    使其能在对象类型的「关联规则」中可见（与 extractAndPersistSwrlRules 的桩规则反查对齐）。
                if ((involvedClasses == null || involvedClasses.isBlank() || "[]".equals(involvedClasses))
                        && (ruleName != null || jsonDescription != null)) {
                    java.util.List<String> derivedClasses = deriveInvolvedClassesFromJson(
                            ((ruleName != null ? ruleName : "") + " "
                                    + (jsonDescription != null ? jsonDescription : "")).trim(),
                            classes);
                    if (!derivedClasses.isEmpty()) {
                        try {
                            involvedClasses = objectMapper.writeValueAsString(derivedClasses);
                            log.info("降级规则反查涉及类: name={}, classes={}", ruleName, derivedClasses);
                        } catch (Exception ignored) {}
                    }
                }
                String involvedDataProperties = null;
                Object involvedDataPropertiesObj = rule.get("involvedDataProperties");
                if (involvedDataPropertiesObj != null) {
                    involvedDataProperties = involvedDataPropertiesObj instanceof String ? involvedDataPropertiesObj.toString() : objectMapper.writeValueAsString(involvedDataPropertiesObj);
                }
                BusinessRule businessRule = BusinessRule.builder()
                        .ontologyId(saved.getId())
                        .name(uniqueName)
                        .description(jsonDescription)
                        .type(BusinessRule.RuleType.valueOf(ruleType.toUpperCase()))
                        .conditionJson(rule.get("condition") != null ? rule.get("condition").toString() : null)
                        .actionJson(rule.get("action") != null ? rule.get("action").toString() : null)
                        .swrlRule(effectiveSwrlRule)
                        .involvedClasses(involvedClasses)
                        .involvedDataProperties(involvedDataProperties)
                        .source("自动提取")
                        .confidence(1.0)
                        .status(BusinessRule.RuleStatus.DRAFT)
                        .build();
                try {
                    ruleService.create(businessRule);
                } catch (com.ontomind.common.exception.BusinessException ex) {
                    if (ex.getMessage() != null && ex.getMessage().contains("相同的 SWRL 规则表达式已存在")) {
                        log.warn("跳过重复 SWRL 规则 (saveVersion): name={}, iri={}, reason={}",
                                uniqueName, ruleIri, ex.getMessage());
                        continue;
                    } else {
                        throw ex;
                    }
                }
            }
        }

        // 4. 用 JSON rules 中的 label/description 丰富已提取的 SWRL 规则
        if (rules != null && ttlSwrlCount2 > 0) {
            try {
                java.util.List<BusinessRule> swrlRules = ruleService.findByOntologyId(saved.getId()).stream()
                        .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                        .collect(java.util.stream.Collectors.toList());
                for (BusinessRule swrlRule : swrlRules) {
                    for (Map<String, Object> jsonRule : rules) {
                        String jsonLabel = resolveRuleName(jsonRule);
                        String jsonIri = jsonRule.get("iri") != null ? jsonRule.get("iri").toString().replaceFirst("^:", "") : "";
                        boolean matched = false;
                        if (!jsonIri.isEmpty() && swrlRule.getName() != null) {
                            String swrlName = swrlRule.getName();
                            if (swrlName.equals(jsonIri) || swrlName.equals(jsonLabel)) {
                                matched = true;
                            }
                            String ttlLabel = swrlImpLabelByIri2.get(jsonIri);
                            if (ttlLabel != null && swrlName.equals(ttlLabel)) {
                                matched = true;
                            }
                        }
                        if (!matched && jsonLabel != null && jsonLabel.equals(swrlRule.getName())) {
                            matched = true;
                        }
                        if (matched) {
                            Object jsonDesc = jsonRule.get("description");
                            if (jsonDesc != null && !jsonDesc.toString().isBlank()) {
                                String newDesc = jsonDesc.toString();
                                log.info("规则描述覆盖(saveVer): name={}, TTL原描述={}, JSON新描述前80字={}",
                                        swrlRule.getName(),
                                        swrlRule.getDescription() != null ? swrlRule.getDescription().substring(0, Math.min(60, swrlRule.getDescription().length())) : "null",
                                        newDesc.substring(0, Math.min(80, newDesc.length())));
                                swrlRule.setDescription(newDesc);
                            } else {
                                log.warn("规则描述未覆盖(saveVer): name={}, JSON description 为空或缺失", swrlRule.getName());
                            }
                            if (jsonLabel != null && !jsonLabel.isBlank() && !jsonLabel.equals(swrlRule.getName())) {
                                swrlRule.setName(jsonLabel);
                            }
                            // ★ 优先用 JSON 中已归一化的 swrlRule（normalizeSwrlHeadConclusions 已把
                            //   未绑定结论变量转成字面量），否则回退到 LLM TTL 表达式（支持前缀匹配 Rule_5_001 → Rule_5）
                            String jsonSwrl = jsonRule.get("swrlRule") != null ? jsonRule.get("swrlRule").toString() : "";
                            if (!jsonSwrl.isBlank()) {
                                swrlRule.setSwrlRule(jsonSwrl);
                                log.info("SWRL补全(saveVer): {} <- (JSON归一化) {}", jsonIri, jsonSwrl.substring(0, Math.min(60, jsonSwrl.length())));
                            } else if (!jsonIri.isEmpty()) {
                                String matchedExpr = llmSwrlByIri.get(jsonIri); // 精确匹配
                                if (matchedExpr == null) {
                                    // 前缀匹配：ttlContent中 :Rule_5_001 对应 JSON的 :Rule_5
                                    for (java.util.Map.Entry<String, String> e : llmSwrlByIri.entrySet()) {
                                        if (e.getKey().startsWith(jsonIri + "_")) {
                                            matchedExpr = e.getValue(); break;
                                        }
                                    }
                                }
                                if (matchedExpr != null) {
                                    swrlRule.setSwrlRule(matchedExpr);
                                    log.info("SWRL补全(saveVer): {} <- {}", jsonIri, matchedExpr.substring(0, Math.min(60, matchedExpr.length())));
                                }
                            }
                            ruleService.update(swrlRule.getId(), swrlRule);
                            break;
                        }
                    }
                }
                log.info("已用 JSON metadata 丰富 {} 条 SWRL 规则 (saveVersion)", swrlRules.size());
            } catch (Exception e) {
                log.warn("丰富 SWRL 规则 metadata 失败 (saveVersion): {}", e.getMessage());
            }
        }

        // 新建本体跳过 syncTtlFromDb
        // syncTtlFromDb(saved.getId());

        // ★ 去重：检测并合并 SWRL 表达式高度相似的规则（LLM可能生成名称不同但语义相同的规则）
        try {
            java.util.List<BusinessRule> allSwrlRules = ruleService.findByOntologyId(saved.getId()).stream()
                    .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                    .collect(java.util.stream.Collectors.toList());
            java.util.Set<String> removedIds = new java.util.HashSet<>();
            for (int i = 0; i < allSwrlRules.size(); i++) {
                if (removedIds.contains(allSwrlRules.get(i).getId())) continue;
                for (int j = i + 1; j < allSwrlRules.size(); j++) {
                    if (removedIds.contains(allSwrlRules.get(j).getId())) continue;
                    BusinessRule r1 = allSwrlRules.get(i);
                    BusinessRule r2 = allSwrlRules.get(j);
                    // 检查 SWRL 表达式是否相同（忽略空白差异）
                    String expr1 = r1.getSwrlRule() != null ? r1.getSwrlRule().replaceAll("\\s+", " ") : "";
                    String expr2 = r2.getSwrlRule() != null ? r2.getSwrlRule().replaceAll("\\s+", " ") : "";
                    boolean sameExpr = !expr1.isBlank() && expr1.equals(expr2);
                    // 或者描述相同
                    String desc1 = r1.getDescription() != null ? r1.getDescription().replaceAll("\\s+", " ") : "";
                    String desc2 = r2.getDescription() != null ? r2.getDescription().replaceAll("\\s+", " ") : "";
                    boolean sameDesc = !desc1.isBlank() && desc1.equals(desc2);
                    if (sameExpr || sameDesc) {
                        // 保留描述更丰富的规则，删除另一个
                        BusinessRule keep = (r1.getDescription() != null && r1.getDescription().length() >=
                                (r2.getDescription() != null ? r2.getDescription().length() : 0)) ? r1 : r2;
                        BusinessRule remove = (keep == r1) ? r2 : r1;
                        log.info("去重合并SWRL规则(saveVersion): 保留 '{}' (swrl={}), 删除 '{}' (swrl={})",
                                keep.getName(),
                                keep.getSwrlRule() != null ? keep.getSwrlRule().substring(0, Math.min(60, keep.getSwrlRule().length())) : "null",
                                remove.getName(),
                                remove.getSwrlRule() != null ? remove.getSwrlRule().substring(0, Math.min(60, remove.getSwrlRule().length())) : "null");
                        ruleService.delete(remove.getId());
                        removedIds.add(remove.getId());
                    }
                }
            }
            if (!removedIds.isEmpty()) {
                log.info("去重完成(saveVersion): 删除了 {} 条重复SWRL规则", removedIds.size());
            }
        } catch (Exception e) {
            log.warn("SWRL规则去重失败(saveVersion): {}", e.getMessage());
        }

        // ★ 异步补全空 SWRL 表达式
        final String ontId = saved.getId();
        final RuleService rs = ruleService;
        final List<Map<String, String>> swrlClasses = classes;
        final List<Map<String, String>> swrlObjProps = objProps;
        final List<Map<String, String>> swrlDataProps = dataProps;
        new Thread(() -> {
            try {
                java.util.List<BusinessRule> empty = rs.findByOntologyId(ontId).stream()
                    .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                    .filter(r -> {
                        String swrl = r.getSwrlRule();
                        if (swrl == null || swrl.isBlank()) return true;
                        if (!swrl.contains("(?")) return true;
                        String stripped = swrl.replaceAll("\"[^\"]*\"", "");
                        return stripped.codePoints().anyMatch(cp ->
                            (cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0x3400 && cp <= 0x4DBF));
                    })
                    .collect(java.util.stream.Collectors.toList());
                if (empty.isEmpty()) return;
                com.ontomind.modelconfig.model.ModelProvider provider = modelProviderRepository
                    .findFirstByStatusOrderByCreatedAtDesc(com.ontomind.modelconfig.model.ModelProvider.ProviderStatus.ACTIVE).orElse(null);
                if (provider == null) { log.warn("SWRL补全: 无活跃模型供应商"); return; }
                java.util.List<com.ontomind.modelconfig.model.ModelConfig> configs = modelConfigRepository
                    .findByProviderIdOrderByCreatedAt(provider.getId());
                com.ontomind.modelconfig.model.ModelConfig config = configs == null ? null : configs.stream()
                    .filter(c -> !isEmbeddingModel(c))
                    .findFirst().orElse(null);
                if (config == null) { log.warn("SWRL补全: 无对话模型配置"); return; }
                String apiUrl = provider.getApiUrl().trim().replaceAll("^(https?://)+", "$1").replaceAll("/$", "").replaceAll("/responses$", "");
                if (!apiUrl.endsWith("/chat/completions")) apiUrl += "/chat/completions";
                String apiKey = provider.getApiKey() != null ? provider.getApiKey() : "";
                String model = config.getModelId();
                log.info("SWRL补全启动: ontId={}, model={}, 共{}条, maxTokens={}", ontId, model, empty.size(), config.getMaxTokens());
                int batchSize = 50; // 每批 50 条，避免 LLM 输出过长导致超时/截断
                int totalBatches = (empty.size() + batchSize - 1) / batchSize;
                int totalMatched = 0;
                // ★ 优先用 DB+TTL 构建的富词汇表（含 domain/range/数据类型/TTL 结构参考），
                //   与手工「补全SWRL」同一口径；DB/TTL 尚未就绪时回退到请求体词汇表。
                String vocab = buildSwrlVocabularyFromDb(ontId);
                if (vocab == null || vocab.isBlank()) {
                    vocab = buildSwrlVocabulary(swrlClasses, swrlObjProps, swrlDataProps);
                }
                final java.util.Map<String, Object> saveDomainIndex = loadSwrlDomainIndex(ontId);
                final java.util.Map<String, java.util.Set<String>> savePropDomains =
                        (java.util.Map<String, java.util.Set<String>>) saveDomainIndex.get("propDomains");
                final java.util.Map<String, String> saveClassParents =
                        (java.util.Map<String, String>) saveDomainIndex.get("classParents");
                for (int i = 0; i < empty.size(); i += batchSize) {
                    int end = Math.min(i + batchSize, empty.size());
                    java.util.List<BusinessRule> batch = empty.subList(i, end);
                    int batchNum = (i/batchSize)+1;
                    log.info("SWRL补全(save) 批次{}/{}, {}条", batchNum, totalBatches, batch.size());
                    StringBuilder prompt = new StringBuilder(
                        vocab +
                        "为以下规则生成swrlRule表达式，输出JSON数组[{\"iri\":\"规则名称原文\",\"swrlRule\":\"表达式\"}]。iri必须原样复制下面每条\"IRI:\"后面的规则名称（中文等原样复制），禁止自行编造英文IRI。" +
                        "格式: 类IRI(?v) ^ 属性IRI(?v1,?v2) ^ swrlb:func(?a) -> 属性IRI(?v,\"val\")\n" +
                        "注意: 类IRI和属性IRI必须从上述词汇表中选取，禁止使用中文名称作为atom名；字符串值保留中文。\n" +
                        "注意: 对象属性必须按其(domain → range)用在对应的类实例上，数据属性必须匹配其数据类型（integer/double 等数值不加引号，string 加双引号）。\n" +
                        "注意: 类原子（单参数）只能使用「类IRI」；数据属性IRI/对象属性IRI 只能做双参数属性原子（属性IRI(?x,?值)）。严禁把数据属性IRI 写成单参数类原子（如 数据属性IRI(?x)），否则该原子展开成 rdf:type 数据属性、永远 0 命中。判据：atom 只有一个参数且名称在「数据属性IRI/对象属性IRI」段，就是错的，应改成属性原子并补值变量。\n" +
                        "注意: head 的主语变量必须在 body 里有对应类原子：如 -> inputPower(?loss,?v) 的 ?loss 必须有 TransformerAreaDailyLineLoss(?loss)；只通过对象属性引入（如 hasDailyLineLoss(?area,?loss)）不算。通过对象属性引入的用该属性 range 类补，通过数据属性引入的用该属性 domain 类补。\n" +
                        "注意: 属性 domain 约束（body/head 都查）：body 中属性原子的主语变量，其 ClassAtom 类必须落在该属性声明的 domain 内（词汇表里属性列在哪个类下、对象属性括号里的 domain→range）；不匹配时先通过对象属性关联到 domain 类，禁止对不匹配的类直接用该属性（否则永不命中）。head 结论属性必须已声明；复用跨类结论属性（如 ruleConclusion）时 body 必须用 ClassAtom 显式声明结论主语类（后端会把该主语类并入属性 union domain）。\n" +
                        "注意: 支持集合聚合（写在 body，须带 swrlb: 前缀，结果变量=第一个参数，必须等于 head 的 object，按 head 主语分组）：swrlb:count(?n)/swrlb:sum(?total,?score)/swrlb:avg(?avg,?score)/swrlb:mean(?m,?score)/swrlb:min(?mn,?score)/swrlb:max(?mx,?score)。例: Student(?x) ^ hasScore(?x,?score) ^ swrlb:sum(?total,?score) -> hasTotalScore(?x,?total)。被聚合值（sum/avg/mean/min/max 第二个参数）必须由 body 属性原子绑定，如 avg(?avg,?score) 须配 hasScore(?s,?score)，否则聚合 0 命中。聚合拿不到「零匹配/不存在」的 0：count 只对已存在的绑定计数，某实例零匹配时规则不触发、count 恒 ≥ 1，与 0 比较（如 swrlb:equal(?n,0)）恒 0 命中；要表达「没有记录」请预物化判别属性（如 hasXxxCount 落 0）再判 0，或降级留档。\n" +
                        "注意: 聚合结果变量（count/sum/avg/mean/min/max 的第一个参数）只能在 head 的 object 使用，严禁在 body 的 builtin（greaterThan/lessThan/equal 等）里比较或运算——body 阶段该变量是占位 0，比较恒假、规则恒 0 命中。需要阈值判断时必须拆两条规则：① 聚合规则把结果落到中间属性（如 hasXxxCount）；② 判定规则读该中间属性再比较。不要输出「聚合 + body 比较」的单条规则。\n" +
                        "注意: 支持日期时间运算（写在 body，须带 swrlx: 前缀，结果可绑定到新变量）：swrlx:dateAdd(?date,n,\"unit\",?result)（n 负=向前，unit=seconds/minutes/hours/days/weeks/months/years；下一天=swrlx:dateAdd(?d,1,\"days\",?next)、前一天=swrlx:dateAdd(?d,-1,\"days\",?prev)）、swrlx:dateDiff(?d1,?d2,?sec)、swrlx:now(?now)、swrlx:date(?y,?m,?d,?r)/swrlx:time(?h,?m,?s,?r)、swrlx:year/month/day/hour/minute/second(?date,?v)。兼容 xsd:date 与 xsd:dateTime。\n" +
                        "注意: head 只写规则真正推导/计算的新属性；禁止把 body 中读取的源属性（如 userNo/meterAssetNo/dataTime/areaCode/compMultiplier 等）原样复制到 head。异常/诊断类规则的 head 只写 abnormalType/analysisConclusion/disposalSuggestion/relatesToAbnormalDefinition 等结论属性；需要把源属性带到子类时应在实例化映射里完成，不要写进 SWRL head。\n\n");
                    for (BusinessRule r : batch) {
                        prompt.append("IRI:").append(r.getName()).append("\n");
                        prompt.append("描述:").append(r.getDescription() != null ? r.getDescription() : "").append("\n\n");
                    }
                    log.info("SWRL补全(save) 发送LLM请求, prompt长度={}, 目标={}", prompt.length(), apiUrl);
                    try {
                        String content = callSwrlCompletionLlm(apiUrl, apiKey, provider, config, prompt.toString());
                        log.info("SWRL补全(save) LLM响应: 长度={}", content == null ? 0 : content.length());
                        if (content != null && !content.isBlank()) {
                            int js = content.indexOf("["), je = content.lastIndexOf("]");
                            if (js >= 0 && je > js) {
                                java.util.List<java.util.Map<String, String>> results = objectMapper.readValue(
                                        content.substring(js,je+1), new com.fasterxml.jackson.core.type.TypeReference<java.util.List<java.util.Map<String, String>>>(){});
                                log.info("SWRL补全(save) 解析到{}条结果", results.size());
                                int matched = 0;
                                for (java.util.Map<String, String> item : results) {
                                    String iri = item.get("iri") != null ? (String)item.get("iri") : (String)item.get("name");
                                    String swrl = (String)item.get("swrlRule");
                                    if (iri != null && swrl != null && !swrl.isBlank()) {
                                        // 生成后自检：聚合自引用退化 / 被聚合值未绑定 / count 与 0 比较 → 跳过，避免写入 0 命中规则
                                        String selfRef = SwrlSyntaxValidator.detectSelfReferencingAggregate(swrl);
                                        String unboundAgg = SwrlSyntaxValidator.detectUnboundAggregateValue(swrl);
                                        String countZero = SwrlSyntaxValidator.detectCountZeroMatch(swrl);
                                        String aggCompared = SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl);
                                        if (selfRef != null || unboundAgg != null || countZero != null) {
                                            log.warn("SWRL补全(save) 跳过规则'{}': {}", iri, selfRef != null ? selfRef : (unboundAgg != null ? unboundAgg : countZero));
                                            continue;
                                        }
                                        java.util.List<String> saveDomainBad = swrlBodyDomainViolations(swrl, savePropDomains, saveClassParents);
                                        if (!saveDomainBad.isEmpty()) {
                                            log.warn("SWRL补全(save) 跳过规则'{}'（body 属性 domain 不匹配）: {}", iri, saveDomainBad);
                                            continue;
                                        }
                                        java.util.List<BusinessRule> fresh = rs.findByOntologyId(ontId).stream()
                                            .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                                            .filter(r -> r.getName() != null && r.getName().equals(iri))
                                            .collect(java.util.stream.Collectors.toList());
                                        if (aggCompared != null) {
                                            boolean split = false;
                                            for (BusinessRule r : fresh) {
                                                if (autoSplitAggregateComparisonRule(ontId, r, swrl)) split = true;
                                            }
                                            if (split) {
                                                matched++;
                                                log.info("SWRL补全(save) 规则'{}'已自动拆分为计数规则 + 判定规则", iri);
                                            } else {
                                                log.warn("SWRL补全(save) 规则'{}' 自动拆分失败，跳过: {}", iri, aggCompared);
                                            }
                                            continue;
                                        }
                                        for (BusinessRule r : fresh) {
                                            r.setSwrlRule(swrl);
                                            String[] involved = parseSwrlInvolved(swrl);
                                            r.setInvolvedClasses(involved[0]);
                                            r.setInvolvedDataProperties(involved[1]);
                                            rs.update(r.getId(), r);
                                            matched++;
                                        }
                                    }
                                }
                                totalMatched += matched;
                                log.info("SWRL补全(save) 批次匹配更新{}条 (累计{}条)", matched, totalMatched);
                            } else {
                                log.warn("SWRL补全(save) 响应中未找到JSON数组, 前200字:{}",
                                    content.length()>200?content.substring(0,200):content);
                            }
                        } else {
                            log.warn("SWRL补全(save) LLM无有效正文(choices缺失或content为空)");
                        }
                        Thread.sleep(500);
                    } catch (Exception e) { log.warn("SWRL补全(save) 批次失败: {}", e.getMessage()); }
                }
                // ★ 补全后同步 SWRL 到 TTL 文件
                try { syncRulesToTtl(ontId); log.info("SWRL补全(save) TTL同步完成: ontId={}", ontId); }
                catch (Exception e) { log.warn("SWRL补全(save) TTL同步失败: {}", e.getMessage()); }
                // ★ 再从 TTL 反查同步到 DB（确保 DB 中的 SWRL 表达式与 TTL rdfs:comment 一致）
                try { syncSwrlRules(ontId); log.info("SWRL补全(save) DB同步完成: ontId={}", ontId); }
                catch (Exception e) { log.warn("SWRL补全(save) DB同步失败: {}", e.getMessage()); }
                log.info("SWRL补全(save) 完成: ontId={}, 累计更新{}条", ontId, totalMatched);
            } catch (Exception e) { log.warn("SWRL补全异常: {}", e.getMessage()); }
        }, "swrl-fill-" + ontId.substring(0,8)).start();

        // ★ 回传 SWRL domain 校验告警给前端展示
        saved.setWarnings(swrlWarnings);

        // ★ 派生 SHACL 形状（结构性约束 + LLM 业务约束），绑定新 ontologyId，闭合端到端校验链路
        persistDerivedShaclShape(saved.getId(), saved.getName(), body);

        return Result.success(saved);
    }

    /**
     * 解析规则名称，优先级：name字段 > label字段 > iri字段（去除冒号前缀） > "未命名规则"
     */
    /**
     * 计算两个规则名称的相似度（基于字符bigram重叠率）。
     * 用于处理LLM给同一规则生成不同名称的情况，
     * 如 "100万元以上支付双签" vs "100万元以上支付需联签" → 相似度约0.67
     *
     * @param name1 JSON 规则名称
     * @param name2 TTL 规则名称
     * @return 0.0~1.0 之间的相似度
     */
    private double computeNameSimilarity(String name1, String name2) {
        if (name1 == null || name2 == null || name1.isEmpty() || name2.isEmpty()) return 0.0;
        if (name1.equals(name2)) return 1.0;

        // 生成字符bigram集合
        java.util.Set<String> bigrams1 = new java.util.HashSet<>();
        java.util.Set<String> bigrams2 = new java.util.HashSet<>();
        for (int i = 0; i < name1.length() - 1; i++) {
            bigrams1.add(name1.substring(i, i + 2));
        }
        for (int i = 0; i < name2.length() - 1; i++) {
            bigrams2.add(name2.substring(i, i + 2));
        }
        // 单字符也加入（处理短名称）
        for (int i = 0; i < name1.length(); i++) {
            bigrams1.add(name1.substring(i, i + 1));
        }
        for (int i = 0; i < name2.length(); i++) {
            bigrams2.add(name2.substring(i, i + 1));
        }

        // Jaccard 相似度：交集 / 并集
        java.util.Set<String> intersection = new java.util.HashSet<>(bigrams1);
        intersection.retainAll(bigrams2);
        java.util.Set<String> union = new java.util.HashSet<>(bigrams1);
        union.addAll(bigrams2);

        if (union.isEmpty()) return 0.0;
        return (double) intersection.size() / union.size();
    }

    private String resolveRuleName(Map<String, Object> rule) {
        Object nameObj = rule.get("name");
        if (nameObj != null) {
            String name = nameObj.toString().trim();
            if (!name.isBlank()) return name;
        }
        Object labelObj = rule.get("label");
        if (labelObj != null) {
            String label = labelObj.toString().trim();
            if (!label.isBlank()) return label;
        }
        Object iriObj = rule.get("iri");
        if (iriObj != null) {
            String iri = iriObj.toString().trim();
            if (!iri.isBlank()) {
                // 去除前导冒号，例如 :Rule_MultiClue_Base_c1_True → Rule_MultiClue_Base_c1_True
                return iri.startsWith(":") ? iri.substring(1) : iri;
            }
        }
        return "未命名规则";
    }

    // ===== 内部方法 =====

    /**
     * 从数据库数据重新生成 TTL 文件，确保 TTL 与数据库一致
     * 解决 LLM 生成的 TTL 可能遗漏 rdfs:subClassOf 等问题
     */
    private void syncTtlFromDb(String ontologyId) {
        try {
            Ontology ontology = ontologyService.findById(ontologyId);
            List<ObjectType> objectTypes = ontologyService.findObjectTypes(ontologyId);
            List<LinkType> linkTypes = ontologyService.findLinkTypes(ontologyId);

            Path ttlPath;
            if (ontology.getTtlPath() != null && !ontology.getTtlPath().isBlank()) {
                ttlPath = Paths.get(ontology.getTtlPath());
            } else {
                ttlPath = Paths.get(storageBaseDir, "ttl", ontologyId + ".ttl");
                ontology.setTtlPath(ttlPath.toString());
                ontologyService.update(ontologyId, ontology);
            }

            // ★ 在 merge 之前提取原始 SWRL 段与 axioms 段，重建后保留
            String originalSwrlSection = null;
            String originalAxiomsSection = null;
            if (Files.exists(ttlPath)) {
                String originalTtl = Files.readString(ttlPath, StandardCharsets.UTF_8);
                originalSwrlSection = extractSwrlSection(originalTtl);
                originalAxiomsSection = extractAxiomsSection(originalTtl);
            }

            String ttlContent;
            if (Files.exists(ttlPath)) {
                String originalTtl = Files.readString(ttlPath, StandardCharsets.UTF_8);
                ttlContent = mergeTtlIncremental(originalTtl, ontology, objectTypes, linkTypes);

                // ★ 合并后一致性校验：检查合并后的 TTL 是否保留了对象属性和类声明。
                //    兼容前缀形式 owl:Class / 全 IRI 形式 owl#Class（LLM 或外部工具可能用全 IRI 声明），
                //    否则 countPatternInTtl("owl:Class") 数不到全 IRI 声明而误判为「丢失」。
                int ttlObjPropCount = countPatternInTtl(ttlContent, "owl:ObjectProperty")
                        + countPatternInTtl(ttlContent, "owl#ObjectProperty");
                long dbObjPropCount = linkTypes.stream()
                        .filter(lt -> lt.getIri() != null && !lt.getIri().isBlank()
                                && !isXsdDatatypeRange(lt.getTargetType()))
                        .count();
                int ttlClassCount = countPatternInTtl(ttlContent, "owl:Class")
                        + countPatternInTtl(ttlContent, "owl#Class");
                long dbClassCount = objectTypes.stream()
                        .filter(ot -> ot.getIri() != null && !ot.getIri().isBlank())
                        .count();
                if ((dbObjPropCount > 0 && ttlObjPropCount == 0) || (dbClassCount > 0 && ttlClassCount == 0)) {
                    // ★ 无损回退：不再 buildTtlFromScratch 全量重建（会抹掉注释/自定义公理/手工格式）。
                    //    保留原始 TTL 保证手工编辑内容不丢；缺失的 DB 实体由后续同步补齐。
                    log.warn("syncTtlFromDb: mergeTtlIncremental 合并后 TTL 丢失声明 (TTL类={} DB类={}, TTL对象属性={} DB对象属性={})，" +
                            "保留原始 TTL 无损回退（不再全量重建）", ttlClassCount, dbClassCount, ttlObjPropCount, dbObjPropCount);
                    ttlContent = originalTtl;
                }
            } else {
                ttlContent = buildTtlFromScratch(ontology, objectTypes, linkTypes);
            }

            // ★ SWRL 段以 DB 中的 BusinessRule 为权威来源（规则编辑器/补全/重新提取都改 DB，
            //    TTL 只是 DB 的派生产物）。优先从 DB 重新生成，避免保留 TTL 文件里可能已
            //    截断/过期的旧 SWRL 段（例如旧 prompt 生成的缺少 hasScore/swrlb 内置函数条件的规则，
            //    导致推理时被判为 BC、实例化命中显示为 "-"）。
            List<BusinessRule> allRules = ruleService.findByOntologyId(ontologyId);
            List<BusinessRule> swrlRules = allRules.stream()
                    .filter(r -> r.getType() == BusinessRule.RuleType.SWRL
                            && r.getSwrlRule() != null && !r.getSwrlRule().isBlank())
                    .collect(java.util.stream.Collectors.toList());

            // 先移除合并后 TTL 中残留的 SWRL 段，再按 DB 重新生成
            ttlContent = removeSwrlSection(ttlContent);

            // ★ P0：从 TTL 属性声明收集对象/数据属性裸名，供 SWRL 原子类型权威判定
            java.util.Set<String> objPropBareNames = collectPropBareNamesFromTtl(ttlContent, "owl:ObjectProperty");
            java.util.Set<String> dataPropBareNames = collectPropBareNamesFromTtl(ttlContent, "owl:DatatypeProperty");

            if (!swrlRules.isEmpty()) {
                StringBuilder swrlSection = new StringBuilder();
                swrlSection.append("\n");
                swrlSection.append(buildSwrlVariableDeclarations(
                        swrlRules.stream().map(BusinessRule::getSwrlRule)
                                .collect(Collectors.toList())));
                swrlSection.append("\n# ===== SWRL 规则 =====\n\n");
                int ruleIndex = 1;
                for (BusinessRule rule : swrlRules) {
                    Map<String, Object> ruleData = new LinkedHashMap<>();
                    ruleData.put("name", rule.getName());
                    ruleData.put("ruleId", rule.getId());
                    ruleData.put("involvedClasses", rule.getInvolvedClasses());
                    ruleData.put("involvedDataProperties", rule.getInvolvedDataProperties());
                    swrlSection.append(generateSwrlImp(
                            rule.getName() != null ? rule.getName() : "Rule" + ruleIndex,
                            rule.getSwrlRule(), ruleData, ruleIndex, objPropBareNames, dataPropBareNames));
                    ruleIndex++;
                }
                ttlContent = ttlContent.trim() + "\n" + swrlSection;
            } else if (originalSwrlSection != null && !originalSwrlSection.isBlank()) {
                // DB 无 SWRL 规则时，保留原始 TTL 中的 SWRL 段（可能为手工编辑的 TTL 规则）
                ttlContent = ttlContent.trim() + "\n" + originalSwrlSection;
            }

            // ★ 属性链回填：从 DB LinkType.propertyChain 重建 owl:propertyChainAxiom，避免 merge/重建丢失
            ttlContent = ensurePropertyChainsFromDb(ttlContent, linkTypes);
            // ★ axioms 段继承：DB 不存公理，全量重建时从旧 TTL 取回
            ttlContent = restoreAxiomsSection(ttlContent, originalAxiomsSection);

            // ★ 合法性兜底：DB 重建结果非法时不覆盖原文件（保留用户编辑/上一版可用 TTL）
            String finalTtlContent = ensureSwrlPrefixes(ttlContent);
            String finalParseErr = ttlParseError(finalTtlContent);
            if (finalParseErr != null) {
                log.warn("syncTtlFromDb: 生成的 TTL 非法，保留原文件不覆盖: ontologyId={}, error={}", ontologyId, finalParseErr);
                return;
            }
            Files.createDirectories(ttlPath.getParent());
            // ★ 补齐 var: 前缀声明：SWRL 段用 var: 变量，避免后续严格 Turtle 解析报 Undefined prefix: var
            Files.writeString(ttlPath, finalTtlContent, StandardCharsets.UTF_8);
            // ★ 同步归档到 MinIO（在线编辑 / 类属性变更 / 重建等所有 syncTtlFromDb 路径）
            ttlArchiveService.archiveFromFile(ontology);
            log.info("已从数据库数据同步 TTL 文件: ontologyId={}, {} 个类, {} 个属性, SWRL段={}",
                    ontologyId, objectTypes.size(), linkTypes.size(),
                    originalSwrlSection != null ? "保留原始" : "从DB生成");
        } catch (Exception e) {
            log.error("同步 TTL 文件失败: ontologyId={}, error={}", ontologyId, e.getMessage(), e);
        }
    }

    /**
     * 从 TTL 文件重新解析并更新数据库记录（TTL → DB 方向同步）
     * 用于在线编辑 TTL 后保持 DB 与文件一致
     */
    private void syncDbFromTtl(String ontologyId) {
        try {
            Ontology ontology = ontologyService.findById(ontologyId);
            if (ontology.getTtlPath() == null || ontology.getTtlPath().isBlank()) {
                log.warn("syncDbFromTtl: 本体 {} 无 TTL 文件，跳过", ontologyId);
                return;
            }
            Path ttlPath = Paths.get(ontology.getTtlPath());
            if (!Files.exists(ttlPath)) {
                log.warn("syncDbFromTtl: TTL 文件不存在: {}", ttlPath);
                return;
            }

            String ttlContent = Files.readString(ttlPath, StandardCharsets.UTF_8);
            ttlContent = cleanTtlContent(ttlContent);

            // ★ 修复 TTL 语法问题（必须在 Jena 解析之前）
            ttlContent = TtlSyntaxFixer.fixAll(ttlContent);

            // Jena 解析
            Model jenaModel = ModelFactory.createDefaultModel();
            jenaModel.read(new java.io.ByteArrayInputStream(
                    ttlContent.getBytes(StandardCharsets.UTF_8)), null, "TURTLE");

            java.util.Map<String, String> prefixMap = extractPrefixesFromModel(jenaModel);

            // 收集类（显式声明 owl:Class / rdfs:Class）
            java.util.Set<org.apache.jena.rdf.model.Resource> classResources = new LinkedHashSet<>();
            jenaModel.listStatements(null, org.apache.jena.vocabulary.RDF.type, (org.apache.jena.rdf.model.RDFNode) null)
                    .filterKeep(s -> s.getObject().isURIResource()
                            && (s.getObject().asResource().getURI().equals("http://www.w3.org/2002/07/owl#Class")
                                || s.getObject().asResource().getURI().equals("http://www.w3.org/2000/01/rdf-schema#Class")))
                    .mapWith(org.apache.jena.rdf.model.Statement::getSubject)
                    .filterKeep(org.apache.jena.rdf.model.RDFNode::isURIResource)
                    .forEachRemaining(r -> classResources.add(r));
            // 也收集通过 rdfs:subClassOf 隐式声明的类（LLM 紧凑格式如 :X rdfs:subClassOf :Y .）
            jenaModel.listStatements(null,
                    jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#subClassOf"),
                    (org.apache.jena.rdf.model.RDFNode) null)
                    .mapWith(org.apache.jena.rdf.model.Statement::getSubject)
                    .filterKeep(org.apache.jena.rdf.model.RDFNode::isURIResource)
                    .forEachRemaining(r -> classResources.add(r));

            // 收集属性
            java.util.Set<org.apache.jena.rdf.model.Resource> propResources = new LinkedHashSet<>();
            jenaModel.listStatements(null, org.apache.jena.vocabulary.RDF.type, (org.apache.jena.rdf.model.RDFNode) null)
                    .filterKeep(s -> s.getObject().isURIResource()
                            && (s.getObject().asResource().getURI().equals("http://www.w3.org/2002/07/owl#ObjectProperty")
                                || s.getObject().asResource().getURI().equals("http://www.w3.org/2002/07/owl#DatatypeProperty")
                                || s.getObject().asResource().getURI().equals("http://www.w3.org/2002/07/owl#AnnotationProperty")))
                    .mapWith(org.apache.jena.rdf.model.Statement::getSubject)
                    .filterKeep(org.apache.jena.rdf.model.RDFNode::isURIResource)
                    .forEachRemaining(r -> propResources.add(r));

            // 构建解析出的类 IRI 集合
            java.util.Set<String> parsedClassIris = new LinkedHashSet<>();
            java.util.Map<String, ObjectType> parsedClassMap = new LinkedHashMap<>();
            for (org.apache.jena.rdf.model.Resource classRes : classResources) {
                String iri = classRes.getURI();
                if (iri.contains("Ontology")) continue;
                String label = getStringValue(jenaModel, classRes, "http://www.w3.org/2000/01/rdf-schema#label");
                if (label == null || label.isBlank()) label = extractLocalName(iri);
                String description = getStringValue(jenaModel, classRes, "http://www.w3.org/2000/01/rdf-schema#comment");
                String parentIri = null;
                org.apache.jena.rdf.model.StmtIterator subIter = jenaModel.listStatements(
                        classRes, jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#subClassOf"),
                        (org.apache.jena.rdf.model.RDFNode) null);
                if (subIter.hasNext()) {
                    org.apache.jena.rdf.model.Statement subStmt = subIter.next();
                    if (subStmt.getObject().isURIResource()) {
                        parentIri = subStmt.getObject().asResource().getURI();
                    }
                }
                ObjectType objType = ObjectType.builder()
                        .iri(iri).label(label).parentIri(parentIri).description(description).build();
                parsedClassIris.add(iri);
                parsedClassMap.put(iri, objType);
            }

            // 构建解析出的属性 IRI 集合（分离 ObjectProperty 和 DatatypeProperty）
            java.util.Set<String> parsedObjPropIris = new LinkedHashSet<>();
            // ★ unionOf 展开后同 IRI 可能有多条（domain×range 组合），用 List 收集全部记录
            java.util.Map<String, java.util.List<LinkType>> parsedObjPropMap = new LinkedHashMap<>();
            java.util.Map<String, java.util.List<java.util.Map<String, String>>> parsedDataPropsByDomain = new LinkedHashMap<>();

            String objPropUri = "http://www.w3.org/2002/07/owl#ObjectProperty";
            String dtPropUri = "http://www.w3.org/2002/07/owl#DatatypeProperty";
            // ★ 收集被 rdfs:subPropertyOf 指向的父属性 IRI：这些是纯分组父属性（无 domain/range），不落库
            java.util.Set<String> subPropertyParentIris = new java.util.HashSet<>();
            jenaModel.listStatements(null,
                    jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#subPropertyOf"),
                    (org.apache.jena.rdf.model.RDFNode) null)
                    .forEachRemaining(st -> {
                        if (st.getObject().isURIResource()) {
                            subPropertyParentIris.add(st.getObject().asResource().getURI());
                        }
                    });
            for (org.apache.jena.rdf.model.Resource propRes : propResources) {
                String iri = propRes.getURI();
                String label = getStringValue(jenaModel, propRes, "http://www.w3.org/2000/01/rdf-schema#label");
                if (label == null || label.isBlank()) label = extractLocalName(iri);
                String description = getStringValue(jenaModel, propRes, "http://www.w3.org/2000/01/rdf-schema#comment");

                // ★ 展开 owl:unionOf / owl:intersectionOf 匿名类表达式 domain（Jena 中为空白节点），
                //    否则 unionOf 多 domain 数据属性会被当「无 domain」分组到空键后整体丢弃，
                //    导致对象类型的 propertiesJson 为空、数据属性数恒 0。
                java.util.List<String> domains = new java.util.ArrayList<>();
                org.apache.jena.rdf.model.Statement domStmt = propRes.getProperty(
                        jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#domain"));
                if (domStmt != null) {
                    domains = extractJenaDomainIris(jenaModel, domStmt.getObject());
                }

                String range = null;
                org.apache.jena.rdf.model.Statement rangeStmt = propRes.getProperty(
                        jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#range"));
                if (rangeStmt != null) {
                    if (rangeStmt.getObject().isURIResource()) {
                        range = rangeStmt.getObject().asResource().getURI();
                    } else if (rangeStmt.getObject().isLiteral()) {
                        range = rangeStmt.getObject().asLiteral().getString();
                    }
                }

                boolean isObjProp = jenaModel.contains(propRes, org.apache.jena.vocabulary.RDF.type,
                        jenaModel.getResource(objPropUri));
                if (isObjProp) {
                    // 子属性（rdfs:subPropertyOf 父属性）：映射回父属性 IRI + 自身 domain/range，保留配对
                    String subPropertyOf = null;
                    org.apache.jena.rdf.model.Statement subPropStmt = propRes.getProperty(
                            jenaModel.getProperty("http://www.w3.org/2000/01/rdf-schema#subPropertyOf"));
                    if (subPropStmt != null && subPropStmt.getObject().isURIResource()) {
                        subPropertyOf = subPropStmt.getObject().asResource().getURI();
                    }
                    // 纯分组父属性（无 domain/range 且被子属性引用）：跳过，不落库
                    if (subPropertyOf == null && domains.isEmpty() && rangeStmt == null
                            && subPropertyParentIris.contains(iri)) {
                        // 跳过
                    } else {
                        // 对象属性：domain/range 都可能是 owl:unionOf 空白节点，展开为 domain×range 组合
                        //（与 JSON 导入路径一致），避免 unionOf 对象属性丢失边。
                        java.util.List<String> objRanges = new java.util.ArrayList<>();
                        if (rangeStmt != null) {
                            objRanges = extractJenaDomainIris(jenaModel, rangeStmt.getObject());
                        }
                        if (domains.isEmpty()) domains.add(null);
                        if (objRanges.isEmpty()) objRanges.add(null);
                        String targetIri = subPropertyOf != null ? subPropertyOf : iri;
                        parsedObjPropIris.add(targetIri);
                        for (String d : domains) {
                            for (String r : objRanges) {
                                LinkType linkType = LinkType.builder()
                                        .iri(targetIri).label(label).description(description)
                                        .sourceType(d).targetType(r).build();
                                parsedObjPropMap.computeIfAbsent(targetIri, k -> new java.util.ArrayList<>()).add(linkType);
                            }
                        }
                    }
                } else {
                    // DatatypeProperty → 按 domain 分组（unionOf 展开为每个 domain 各一条）
                    if (domains.isEmpty()) {
                        domains.add("");
                    }
                    for (String dm : domains) {
                        java.util.Map<String, String> propEntry = new LinkedHashMap<>();
                        propEntry.put("iri", iri);
                        propEntry.put("label", label);
                        propEntry.put("range", range != null ? range : "xsd:string");
                        if (description != null && !description.isBlank()) {
                            propEntry.put("description", description);
                        }
                        if (dm != null && !dm.isBlank()) {
                            propEntry.put("domain", dm);
                        }
                        parsedDataPropsByDomain.computeIfAbsent(dm, k -> new java.util.ArrayList<>()).add(propEntry);
                    }
                }
            }

            // ===== 合并到数据库 =====
            java.util.List<ObjectType> existingTypes = ontologyService.findObjectTypes(ontologyId);
            java.util.Map<String, ObjectType> existingTypeByIri = new LinkedHashMap<>();
            for (ObjectType ot : existingTypes) {
                if (ot.getIri() != null) existingTypeByIri.put(ot.getIri(), ot);
            }

            // 更新/创建类
            for (java.util.Map.Entry<String, ObjectType> entry : parsedClassMap.entrySet()) {
                String iri = entry.getKey();
                ObjectType parsed = entry.getValue();
                ObjectType existing = existingTypeByIri.get(iri);
                if (existing != null) {
                    existing.setLabel(parsed.getLabel());
                    existing.setParentIri(parsed.getParentIri());
                    existing.setDescription(parsed.getDescription());
                    ontologyService.updateObjectType(existing.getId(), existing);
                } else {
                    parsed.setOntologyId(ontologyId);
                    ontologyService.createObjectType(ontologyId, parsed);
                }
            }

            // 删除不再存在的类
            // ★ 保护性检查：若 TTL 解析结果为 0 个类但 DB 中已有数据，说明 TTL 解析可能异常，
            //    跳过删除以避免误清空用户数据（常见于 mergeTtlIncremental IRI 格式不一致导致类段丢失）
            if (parsedClassIris.isEmpty() && !existingTypes.isEmpty()) {
                log.warn("syncDbFromTtl: TTL 中未解析到任何类 (owl:Class) 但 DB 中有 {} 条 ObjectType 记录，" +
                        "可能是 TTL 解析异常或 IRI 格式不一致，跳过类删除以保护数据", existingTypes.size());
            } else {
                for (ObjectType existing : existingTypes) {
                    if (existing.getIri() != null && !parsedClassIris.contains(existing.getIri())) {
                        ontologyService.deleteObjectType(existing.getId());
                    }
                }
            }

            // 更新/创建对象属性（unionOf 展开后同 IRI 可能有多条，按 iri+sourceType+targetType 匹配合并）
            java.util.List<LinkType> existingLinks = ontologyService.findLinkTypes(ontologyId);
            java.util.Map<String, java.util.List<LinkType>> existingLinkByIri = new LinkedHashMap<>();
            for (LinkType lt : existingLinks) {
                if (lt.getIri() != null) {
                    existingLinkByIri.computeIfAbsent(lt.getIri(), k -> new java.util.ArrayList<>()).add(lt);
                }
            }

            for (java.util.Map.Entry<String, java.util.List<LinkType>> entry : parsedObjPropMap.entrySet()) {
                String iri = entry.getKey();
                java.util.List<LinkType> existingForIri = existingLinkByIri.get(iri);
                for (LinkType parsed : entry.getValue()) {
                    LinkType existing = null;
                    if (existingForIri != null) {
                        for (LinkType lt : existingForIri) {
                            if (java.util.Objects.equals(lt.getSourceType(), parsed.getSourceType())
                                    && java.util.Objects.equals(lt.getTargetType(), parsed.getTargetType())) {
                                existing = lt;
                                break;
                            }
                        }
                    }
                    if (existing != null) {
                        existing.setLabel(parsed.getLabel());
                        existing.setDescription(parsed.getDescription());
                        ontologyService.updateLinkType(existing.getId(), existing);
                    } else {
                        parsed.setOntologyId(ontologyId);
                        ontologyService.createLinkType(ontologyId, parsed);
                    }
                }
            }

            // 删除不再存在的对象属性
            // ★ 保护性检查：若 TTL 解析结果为 0 个 ObjectProperty 但 DB 中已有 LinkType 数据，
            //    说明 TTL 解析可能异常（mergeTtlIncremental IRI 格式不一致会导致属性段丢失），
            //    跳过删除以避免误清空用户精修后的关系数据
            if (parsedObjPropIris.isEmpty() && !existingLinks.isEmpty()) {
                log.warn("syncDbFromTtl: TTL 中未解析到任何 ObjectProperty 但 DB 中有 {} 条 LinkType 记录，" +
                        "可能是 TTL 解析异常或 IRI 格式不一致导致属性段丢失，跳过对象属性删除以保护数据",
                        existingLinks.size());
            } else {
                for (LinkType existing : existingLinks) {
                    if (existing.getIri() != null && !parsedObjPropIris.contains(existing.getIri())) {
                        ontologyService.deleteLinkType(existing.getId());
                    }
                }
            }

            // 更新 DatatypeProperty → propertiesJson
            java.util.List<ObjectType> refreshedTypes = ontologyService.findObjectTypes(ontologyId);
            java.util.Map<String, ObjectType> refreshedTypeByIri = new LinkedHashMap<>();
            for (ObjectType ot : refreshedTypes) {
                if (ot.getIri() != null) refreshedTypeByIri.put(ot.getIri(), ot);
            }
            // ★ 保护性检查：若 TTL 解析结果为 0 个 DatatypeProperty 但 DB 中已有 propertiesJson 数据，
            //    说明 TTL 解析可能异常（数据属性段丢失），跳过清空以避免误清空用户精修后的数据属性
            boolean dbHasDataProps = refreshedTypes.stream()
                    .anyMatch(ot -> ot.getPropertiesJson() != null && !ot.getPropertiesJson().isBlank());
            if (parsedDataPropsByDomain.isEmpty() && dbHasDataProps) {
                log.warn("syncDbFromTtl: TTL 中未解析到任何 DatatypeProperty 但 DB 中有 propertiesJson 数据，" +
                        "可能是 TTL 解析异常导致数据属性段丢失，跳过清空以保护数据");
            } else {
                // 先清空所有 propertiesJson
                for (ObjectType ot : refreshedTypes) {
                    if (ot.getPropertiesJson() != null && !ot.getPropertiesJson().isBlank()) {
                        ot.setPropertiesJson(null);
                        ontologyService.updateObjectType(ot.getId(), ot);
                    }
                }
            }
            // 写入新的
            if (!parsedDataPropsByDomain.isEmpty()) {
                for (java.util.Map.Entry<String, java.util.List<java.util.Map<String, String>>> entry : parsedDataPropsByDomain.entrySet()) {
                    String domainIri = entry.getKey();
                    ObjectType objType = domainIri.isEmpty() ? null : refreshedTypeByIri.get(domainIri);
                    if (objType != null) {
                        objType.setPropertiesJson(objectMapper.writeValueAsString(entry.getValue()));
                        ontologyService.updateObjectType(objType.getId(), objType);
                    }
                }
            }

            // 更新统计
            ontology.setClassCount(parsedClassIris.size());
            ontology.setPropertyCount(parsedObjPropIris.size() + parsedDataPropsByDomain.values().stream().mapToInt(java.util.List::size).sum());
            ontologyService.update(ontologyId, ontology);

            // ★ 同时从 TTL 中提取 SWRL 规则并持久化到 DB
            try {
                int swrlCount = extractAndPersistSwrlRules(jenaModel, ontologyId);
                if (swrlCount > 0) {
                    log.info("syncDbFromTtl: 从 TTL 提取了 {} 条 SWRL 规则到 DB", swrlCount);
                }
            } catch (Exception swrlEx) {
                log.warn("syncDbFromTtl: SWRL 规则提取失败 (不影响其他同步): ontologyId={}, error={}",
                        ontologyId, swrlEx.getMessage());
            }

            log.info("已从 TTL 文件同步数据库: ontologyId={}, {} 个类, {} 个对象属性, {} 个数据属性",
                    ontologyId, parsedClassIris.size(), parsedObjPropIris.size(),
                    parsedDataPropsByDomain.values().stream().mapToInt(java.util.List::size).sum());
        } catch (Exception e) {
            log.error("从 TTL 同步数据库失败: ontologyId={}, error={}", ontologyId, e.getMessage(), e);
        }
    }

    /**
     * 清洗 TTL 内容：移除 LLM 可能混入的 JSON 结构体和 markdown 代码块标记
     */
    /**
     * 清理 IRI 字符串：移除 LLM 错误添加的 &lt;:Name&gt; 尖括号包装。
     * 例如 &lt;:DistributionTransformerMonthly&gt; → :DistributionTransformerMonthly
     */
    private String cleanIri(String iri) {
        if (iri == null || iri.isBlank()) return iri;
        return iri.replaceAll("<\\s*:([a-zA-Z_][\\w\\-]*)\\s*>", ":$1").trim();
    }

    private String cleanTtlContent(String ttl) {
        if (ttl == null || ttl.isBlank()) return ttl;
        // 移除 markdown 代码块标记
        ttl = ttl.replaceAll("```ttl\\s*", "").replaceAll("```\\s*$", "");
        // 仅在内容疑似 JSON 包裹时执行 JSON 反转义，避免损坏合法 TTL 字符串字面量
        if (ttl.startsWith("{") || (ttl.startsWith("\"") && ttl.contains("\\\\\""))) {
            ttl = ttl.replace("\\\"", "\"").replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\");
        }
        // 如果整个内容被包裹在 JSON 字符串引号内（如前端的 raw_text 降级），尝试提取纯 TTL
        if (ttl.startsWith("\"") && ttl.endsWith("\"") && !ttl.contains("@prefix")) {
            ttl = ttl.substring(1, ttl.length() - 1);
            ttl = ttl.replace("\\\"", "\"").replace("\\n", "\n");
        }
        return ttl.trim();
    }

    /**
     * 确保 TTL 内容中声明了指定前缀。
     * 如果前缀已被声明则原样返回；如果未声明但实际使用了，则从参考前缀
     *（如默认前缀 ":" ）的命名空间推导并插入 @prefix 声明。
     *
     * @param ttl        原始 TTL 内容
     * @param prefixName 需要检查的前缀名（如 "prop"）
     * @param refPrefix  参考前缀（如 ":" 即空字符串，代表默认命名空间），
     *                   未声明前缀的命名空间将从参考前缀推导
     * @return 补充了前缀声明后的 TTL
     */
    private String ensurePrefixDeclared(String ttl, String prefixName, String refPrefix) {
        if (ttl == null || ttl.isBlank()) return ttl;

        // 1. 检查是否已声明
        if (ttl.matches("(?s).*@prefix\\s+" + java.util.regex.Pattern.quote(prefixName) + "\\s*:.*")) {
            return ttl; // 已声明
        }

        // 2. 检查是否实际使用了该前缀（不在 @prefix 声明中的 prop: 使用）
        String usePattern = "(?<!@prefix\\s)" + java.util.regex.Pattern.quote(prefixName) + ":";
        if (!java.util.regex.Pattern.compile(usePattern).matcher(ttl).find()) {
            return ttl; // 未使用，无需添加
        }

        // 3. 从参考前缀推导命名空间
        String baseNs = null;
        // refPrefix 如 ":" 表示默认前缀，prefixMap key 是 ""
        String mapKey = refPrefix.equals(":") ? "" : refPrefix.substring(0, refPrefix.length() - 1);
        java.util.Map<String, String> pm = extractPrefixesManually(
                java.util.Arrays.asList(ttl.split("\\n")));
        baseNs = pm.get(mapKey);
        if (baseNs == null) {
            // 回退：从任何 @prefix 声明中尝试找到默认命名空间
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "@prefix\\s*:\\s*<([^>]+)>").matcher(ttl);
            if (m.find()) {
                baseNs = m.group(1);
            }
        }
        if (baseNs == null) {
            log.warn("ensurePrefixDeclared: 无法找到参考前缀 {} 的命名空间，跳过补充 {}", refPrefix, prefixName);
            return ttl;
        }

        // 4. 在最后一个 @prefix 行后插入新声明
        java.util.regex.Matcher lastPrefix = java.util.regex.Pattern.compile(
                "@prefix\\s+\\S+:\\s*<[^>]+>\\s*\\.").matcher(ttl);
        int insertPos = -1;
        while (lastPrefix.find()) {
            insertPos = lastPrefix.end();
        }

        if (insertPos <= 0) {
            log.warn("ensurePrefixDeclared: 未找到 @prefix 声明行，跳过补充 {}", prefixName);
            return ttl;
        }

        // 跳到该行末尾的换行符之后
        int lineEnd = ttl.indexOf('\n', insertPos);
        if (lineEnd < 0) lineEnd = ttl.length();
        else lineEnd++; // 包含换行符

        String decl = "@prefix " + prefixName + ": <" + baseNs + "> .\n";
        String result = ttl.substring(0, lineEnd) + decl + ttl.substring(lineEnd);
        log.info("ensurePrefixDeclared: 已补充 @prefix {}: 声明 → {}", prefixName, baseNs);
        return result;
    }


    /** 提取 IRI 的命名空间（# 或 / 之前的部分 + 分隔符） */
    private String extractNamespace(String uri) {
        if (uri == null) return "";
        int hashIdx = uri.lastIndexOf('#');
        int slashIdx = uri.lastIndexOf('/');
        int sep = Math.max(hashIdx, slashIdx);
        return sep >= 0 ? uri.substring(0, sep + 1) : uri;
    }

    /** 获取 Jena Model 中某个资源指定属性的字符串值 */
    private String getStringValue(Model model, org.apache.jena.rdf.model.Resource res, String propUri) {
        org.apache.jena.rdf.model.Statement stmt = res.getProperty(model.getProperty(propUri));
        if (stmt != null && stmt.getObject().isLiteral()) {
            return stmt.getObject().asLiteral().getString();
        }
        return null;
    }

    /**
     * 从 Jena 的 rdfs:domain / rdfs:range 节点中提取类 IRI 列表，展开匿名类表达式。
     * <ul>
     *   <li>单个 URI 资源（如 :A）→ [A 的完整 URI]</li>
     *   <li>空白节点 [ owl:unionOf (:A :B) ] → [A, B]（Jena 中为 bnode → owl:unionOf → RDF list）</li>
     *   <li>owl:intersectionOf / owl:oneOf 同理</li>
     * </ul>
     * 无法识别（字面量 / 无 unionOf 等）时返回空列表。
     */
    private java.util.List<String> extractJenaDomainIris(org.apache.jena.rdf.model.Model model,
                                                         org.apache.jena.rdf.model.RDFNode domainNode) {
        java.util.List<String> result = new java.util.ArrayList<>();
        if (domainNode == null) return result;
        if (domainNode.isURIResource()) {
            result.add(domainNode.asResource().getURI());
            return result;
        }
        if (domainNode.isAnon()) {
            org.apache.jena.rdf.model.Resource bnode = domainNode.asResource();
            String owlNs = "http://www.w3.org/2002/07/owl#";
            String rdfNs = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
            for (String prop : new String[]{"unionOf", "intersectionOf", "oneOf"}) {
                org.apache.jena.rdf.model.Statement listStmt = bnode.getProperty(model.getProperty(owlNs + prop));
                if (listStmt == null || !listStmt.getObject().isResource()) continue;
                // 手工遍历 RDF list（rdf:first / rdf:rest），兼容 model.getList 对非 list 资源的异常行为
                org.apache.jena.rdf.model.Resource listNode = listStmt.getObject().asResource();
                while (listNode != null && !listNode.equals(org.apache.jena.vocabulary.RDF.nil)) {
                    org.apache.jena.rdf.model.Statement first = listNode.getProperty(model.getProperty(rdfNs + "first"));
                    if (first != null && first.getObject().isURIResource()) {
                        result.add(first.getObject().asResource().getURI());
                    }
                    org.apache.jena.rdf.model.Statement rest = listNode.getProperty(model.getProperty(rdfNs + "rest"));
                    listNode = (rest != null && rest.getObject().isResource())
                            ? rest.getObject().asResource() : null;
                }
                break;
            }
        }
        return result;
    }

    // ==================== SWRL 规则提取（从 Jena Model 到 BusinessRule 实体） ====================

    /**
     * 从 Jena 模型中提取 swrl:Imp 资源并持久化为 BusinessRule 实体。
     * 只删除旧的 SWRL 类型规则，保留其他类型（条件规则等）。
     */
    private int extractAndPersistSwrlRules(Model model, String ontologyId) {
        // ★ 先按名称索引现有 SWRL 规则，提取时复用其 ID（走 update 保留主键）。
        //   否则每次保存本体都会删光重建、换新 UUID，导致前端/审计等持有的规则 ID 失效 → GET /rules/{id} 404。
        java.util.List<BusinessRule> existingSwrlRules = ruleService.findByOntologyId(ontologyId).stream()
                .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                .collect(java.util.stream.Collectors.toList());
        java.util.Map<String, BusinessRule> existingByName = new java.util.LinkedHashMap<>();
        java.util.Map<String, BusinessRule> existingBySwrl = new java.util.LinkedHashMap<>();
        for (BusinessRule r : existingSwrlRules) {
            if (r.getName() != null && !r.getName().isBlank()) {
                existingByName.putIfAbsent(r.getName(), r);
            }
            if (r.getSwrlRule() != null && !r.getSwrlRule().isBlank()) {
                existingBySwrl.putIfAbsent(r.getSwrlRule(), r);
            }
        }
        java.util.Set<String> reusedIds = new java.util.HashSet<>();

        String swrlNs = "http://www.w3.org/2003/11/swrl#";
        String rdfNs = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";

        org.apache.jena.rdf.model.Resource swrlImpType = model.getResource(swrlNs + "Imp");
        org.apache.jena.rdf.model.Resource classAtomType = model.getResource(swrlNs + "ClassAtom");
        org.apache.jena.rdf.model.Resource dataPropAtomType = model.getResource(swrlNs + "DatavaluedPropertyAtom");
        org.apache.jena.rdf.model.Resource indPropAtomType = model.getResource(swrlNs + "IndividualPropertyAtom");
        org.apache.jena.rdf.model.Resource builtinAtomType = model.getResource(swrlNs + "BuiltinAtom");
        org.apache.jena.rdf.model.Resource variableType = model.getResource(swrlNs + "Variable");

        org.apache.jena.rdf.model.Property swrlBody = model.getProperty(swrlNs + "body");
        org.apache.jena.rdf.model.Property swrlHead = model.getProperty(swrlNs + "head");
        org.apache.jena.rdf.model.Property classPredicate = model.getProperty(swrlNs + "classPredicate");
        org.apache.jena.rdf.model.Property propertyPredicate = model.getProperty(swrlNs + "propertyPredicate");
        org.apache.jena.rdf.model.Property argument1 = model.getProperty(swrlNs + "argument1");
        org.apache.jena.rdf.model.Property argument2 = model.getProperty(swrlNs + "argument2");
        org.apache.jena.rdf.model.Property builtinProp = model.getProperty(swrlNs + "builtin");
        org.apache.jena.rdf.model.Property argumentsProp = model.getProperty(swrlNs + "arguments");

        org.apache.jena.rdf.model.Property rdfFirst = model.getProperty(rdfNs + "first");
        org.apache.jena.rdf.model.Property rdfRest = model.getProperty(rdfNs + "rest");
        org.apache.jena.rdf.model.Resource rdfNil = model.getResource(rdfNs + "nil");

        List<org.apache.jena.rdf.model.Resource> swrlImps = model
                .listResourcesWithProperty(org.apache.jena.vocabulary.RDF.type, swrlImpType)
                .toList();

        int count = 0;
        for (org.apache.jena.rdf.model.Resource swrlImp : swrlImps) {
            try {
                // 提取规则名称：优先 rdfs:label，其次 rdfs:comment（仅当 comment 不像 SWRL 表达式时），最后 IRI local name
                String name = getStringValue(model, swrlImp, "http://www.w3.org/2000/01/rdf-schema#label");
                String commentText = getStringValue(model, swrlImp, "http://www.w3.org/2000/01/rdf-schema#comment");
                // 判断 comment 是否为 SWRL 表达式（包含括号和逻辑连接符，兼容 ^/∧ 与 ->/→/=>）
                boolean commentIsSwrlExpr = commentText != null && commentText.contains("(")
                        && commentText.contains(")")
                        && (commentText.contains("^") || commentText.contains("∧")
                        || commentText.contains("->") || commentText.contains("→") || commentText.contains("=>"));
                if (name == null || name.isBlank()) {
                    // 仅当 comment 不像 SWRL 表达式时才用它作为名称
                    if (commentText != null && !commentText.isBlank() && !commentIsSwrlExpr) {
                        name = commentText;
                    }
                }
                if (name == null || name.isBlank()) {
                    name = extractLocalName(swrlImp.getURI());
                }

                // 遍历 body/head RDF 列表获取原子
                List<org.apache.jena.rdf.model.Resource> bodyAtoms = traverseRdfList(
                        model, swrlImp, swrlBody, rdfFirst, rdfRest, rdfNil);
                List<org.apache.jena.rdf.model.Resource> headAtoms = traverseRdfList(
                        model, swrlImp, swrlHead, rdfFirst, rdfRest, rdfNil);

                // 构建 SWRL 文本表达式
                String bodyText = bodyAtoms.stream()
                        .map(a -> buildAtomText(model, a, classAtomType, dataPropAtomType,
                                indPropAtomType, builtinAtomType, variableType,
                                classPredicate, propertyPredicate, argument1, argument2,
                                builtinProp, argumentsProp, rdfFirst, rdfRest, rdfNil))
                        .filter(t -> !t.isBlank())
                        .collect(java.util.stream.Collectors.joining(" ^ "));

                String headText = headAtoms.stream()
                        .map(a -> buildAtomText(model, a, classAtomType, dataPropAtomType,
                                indPropAtomType, builtinAtomType, variableType,
                                classPredicate, propertyPredicate, argument1, argument2,
                                builtinProp, argumentsProp, rdfFirst, rdfRest, rdfNil))
                        .filter(t -> !t.isBlank())
                        .collect(java.util.stream.Collectors.joining(" ^ "));

                String swrlRuleText;
                // ★ 优先使用 rdfs:comment 作为权威 SWRL 表达式（避免原子重建导致的精度丢失）
                if (commentIsSwrlExpr) {
                    swrlRuleText = commentText;
                } else if (!headText.isBlank() && !bodyText.isBlank()) {
                    swrlRuleText = bodyText + " -> " + headText;
                } else if (!bodyText.isBlank()) {
                    swrlRuleText = bodyText;
                } else if (!headText.isBlank()) {
                    swrlRuleText = headText;
                } else {
                    // ★ 桩规则：SWRL 待编写，IRI 保证唯一性
                    String iriLocal = extractLocalName(swrlImp.getURI());
                    swrlRuleText = "[待编写:" + (iriLocal != null ? iriLocal : name) + "]";
                }

                // 收集涉及的类 IRI（来自 ClassAtom）
                Set<String> classIris = new LinkedHashSet<>();
                for (org.apache.jena.rdf.model.Resource atom : bodyAtoms) {
                    collectAtomClassIri(model, atom, classAtomType, classPredicate, classIris);
                }
                for (org.apache.jena.rdf.model.Resource atom : headAtoms) {
                    collectAtomClassIri(model, atom, classAtomType, classPredicate, classIris);
                }

                // ★ 桩规则（无 SWRL 原子，classIris 为空）反查涉及的类：
                //   「唯一性/聚合/映射」等降级规则 swrlRule 置空、无任何 atom，
                //   无法从 ClassAtom 派生 involvedClasses。此处从规则 name/comment 文本
                //   匹配本体类 label/短名，使其能在对象类型的「关联规则」中可见。
                if (classIris.isEmpty()) {
                    String ruleText = ((name != null ? name : "") + " "
                            + (commentText != null ? commentText : "")).trim();
                    classIris.addAll(deriveClassesFromRuleText(ruleText, model));
                }

                // 收集涉及的数据属性 IRI（来自 DatavaluedPropertyAtom）
                Set<String> dataPropIris = new LinkedHashSet<>();
                for (org.apache.jena.rdf.model.Resource atom : bodyAtoms) {
                    collectAtomDataPropIri(model, atom, dataPropAtomType, propertyPredicate, dataPropIris);
                }
                for (org.apache.jena.rdf.model.Resource atom : headAtoms) {
                    collectAtomDataPropIri(model, atom, dataPropAtomType, propertyPredicate, dataPropIris);
                }

                String involvedClassesJson;
                String involvedDataPropsJson;
                try {
                    involvedClassesJson = objectMapper.writeValueAsString(new ArrayList<>(classIris));
                    involvedDataPropsJson = objectMapper.writeValueAsString(new ArrayList<>(dataPropIris));
                } catch (Exception e) {
                    involvedClassesJson = "[]";
                    involvedDataPropsJson = "[]";
                }

                // 提取规则描述：仅当 comment 不是 SWRL 表达式时才用作描述
                String description = null;
                if (commentText != null && !commentText.isBlank() && !commentIsSwrlExpr) {
                    description = commentText;
                }

                BusinessRule rule = BusinessRule.builder()
                        .ontologyId(ontologyId)
                        .name(name)
                        .description(description)
                        .type(BusinessRule.RuleType.SWRL)
                        .priority(BusinessRule.RulePriority.MEDIUM)
                        .confidence(1.0)
                        .status(BusinessRule.RuleStatus.DRAFT)
                        .source("TTL导入")
                        .swrlRule(swrlRuleText)
                        .involvedClasses(involvedClassesJson)
                        .involvedDataProperties(involvedDataPropsJson)
                        .build();

                // 复用旧规则 ID：优先按名称匹配，其次按 SWRL 表达式匹配（覆盖“改名不改表达式”的场景）。
                // 匹配成功后从两个索引中移除，避免同一条旧规则被两条 TTL 规则重复复用。
                BusinessRule existing = (name != null && !name.isBlank()) ? existingByName.remove(name) : null;
                if (existing != null) {
                    existingBySwrl.remove(existing.getSwrlRule());
                } else if (swrlRuleText != null && !swrlRuleText.isBlank()) {
                    existing = existingBySwrl.remove(swrlRuleText);
                    if (existing != null) {
                        existingByName.remove(existing.getName());
                    }
                }
                if (existing != null) {
                    rule.setId(existing.getId());
                    // 复用旧规则时保留人工维护的字段（状态/优先级/置信度/来源），
                    // 避免保存本体把已激活、已调优先级的规则刷回 DRAFT/MEDIUM/1.0
                    rule.setStatus(existing.getStatus());
                    rule.setPriority(existing.getPriority());
                    rule.setConfidence(existing.getConfidence());
                    if (existing.getSource() != null) {
                        rule.setSource(existing.getSource());
                    }
                    // 先标记复用：即便 update 抛异常（如改名撞名 409），也不让孤儿清理误删旧规则
                    reusedIds.add(existing.getId());
                    ruleService.update(existing.getId(), rule);
                } else {
                    ruleService.create(rule);
                }
                count++;

                log.info("  提取SWRL规则: name={}, body atoms={}, head atoms={}, classes={}, dataProps={}",
                        name, bodyAtoms.size(), headAtoms.size(), classIris.size(), dataPropIris.size());

            } catch (Exception e) {
                log.warn("提取单个SWRL规则失败（继续处理后续规则）: imp={}, error={}",
                        swrlImp.getURI(), e.getMessage());
            }
        }

        // ★ 删除 TTL 中已不存在的旧 SWRL 规则（未被本次提取复用 ID 的）
        for (BusinessRule r : existingSwrlRules) {
            if (!reusedIds.contains(r.getId())) {
                try {
                    ruleService.delete(r.getId());
                } catch (Exception e) {
                    log.warn("删除 TTL 中已不存在的旧 SWRL 规则失败: id={}, error={}", r.getId(), e.getMessage());
                }
            }
        }

        return count;
    }

    /** 遍历 Jena 模型中的 RDF 集合（rdf:first/rdf:rest 链表），返回有序列表 */
    private List<org.apache.jena.rdf.model.Resource> traverseRdfList(
            Model model, org.apache.jena.rdf.model.Resource subject,
            org.apache.jena.rdf.model.Property listProp,
            org.apache.jena.rdf.model.Property rdfFirst,
            org.apache.jena.rdf.model.Property rdfRest,
            org.apache.jena.rdf.model.Resource rdfNil) {

        List<org.apache.jena.rdf.model.Resource> items = new ArrayList<>();
        org.apache.jena.rdf.model.Statement listStmt = subject.getProperty(listProp);
        if (listStmt == null) return items;

        org.apache.jena.rdf.model.Resource current = listStmt.getResource();
        Set<org.apache.jena.rdf.model.Resource> visited = new LinkedHashSet<>();

        while (current != null && !current.equals(rdfNil)) {
            if (!visited.add(current)) break;

            org.apache.jena.rdf.model.Statement firstStmt = current.getProperty(rdfFirst);
            if (firstStmt != null && firstStmt.getObject().isResource()) {
                items.add(firstStmt.getResource());
            }

            org.apache.jena.rdf.model.Statement restStmt = current.getProperty(rdfRest);
            if (restStmt != null && restStmt.getObject().isResource()) {
                current = restStmt.getResource();
            } else {
                break;
            }
        }

        return items;
    }

    /** 将单个 SWRL 原子构建为文本表示 */
    private String buildAtomText(
            Model model, org.apache.jena.rdf.model.Resource atom,
            org.apache.jena.rdf.model.Resource classAtomType,
            org.apache.jena.rdf.model.Resource dataPropAtomType,
            org.apache.jena.rdf.model.Resource indPropAtomType,
            org.apache.jena.rdf.model.Resource builtinAtomType,
            org.apache.jena.rdf.model.Resource variableType,
            org.apache.jena.rdf.model.Property classPredicate,
            org.apache.jena.rdf.model.Property propertyPredicate,
            org.apache.jena.rdf.model.Property argument1,
            org.apache.jena.rdf.model.Property argument2,
            org.apache.jena.rdf.model.Property builtinProp,
            org.apache.jena.rdf.model.Property argumentsProp,
            org.apache.jena.rdf.model.Property rdfFirst,
            org.apache.jena.rdf.model.Property rdfRest,
            org.apache.jena.rdf.model.Resource rdfNil) {

        org.apache.jena.rdf.model.Statement typeStmt = atom.getProperty(
                org.apache.jena.vocabulary.RDF.type);
        if (typeStmt == null || !typeStmt.getObject().isResource()) return "";

        String typeUri = typeStmt.getResource().getURI();

        if (classAtomType.getURI().equals(typeUri)) {
            String cls = getPredicateLocalName(atom, classPredicate);
            String var = getArgAsVarName(model, atom, argument1, variableType);
            return cls + "(?" + var + ")";

        } else if (dataPropAtomType.getURI().equals(typeUri)) {
            String prop = getPredicateLocalName(atom, propertyPredicate);
            String var1 = getArgAsVarName(model, atom, argument1, variableType);
            String arg2Str = getArgAsLiteralOrVar(model, atom, argument2, variableType);
            return prop + "(?" + var1 + ", " + arg2Str + ")";

        } else if (indPropAtomType.getURI().equals(typeUri)) {
            String prop = getPredicateLocalName(atom, propertyPredicate);
            String var1 = getArgAsVarName(model, atom, argument1, variableType);
            String var2 = getArgAsVarName(model, atom, argument2, variableType);
            return prop + "(?" + var1 + ", ?" + var2 + ")";

        } else if (builtinAtomType.getURI().equals(typeUri)) {
            org.apache.jena.rdf.model.Statement bs = atom.getProperty(builtinProp);
            String builtinSurface = builtinSurfaceName(
                    (bs != null && bs.getObject().isResource()) ? bs.getResource().getURI() : null);
            // 遍历 arguments RDF 列表（元素可能为资源或字面量）
            List<String> argStrs = new ArrayList<>();
            org.apache.jena.rdf.model.Statement argsListStmt = atom.getProperty(argumentsProp);
            if (argsListStmt != null) {
                org.apache.jena.rdf.model.Resource current = argsListStmt.getResource();
                Set<org.apache.jena.rdf.model.Resource> visitedList = new LinkedHashSet<>();
                while (current != null && !current.equals(rdfNil)) {
                    if (!visitedList.add(current)) break;
                    org.apache.jena.rdf.model.Statement firstStmt = current.getProperty(rdfFirst);
                    if (firstStmt != null) {
                        if (firstStmt.getObject().isLiteral()) {
                            argStrs.add("\"" + firstStmt.getObject().asLiteral().getString() + "\"");
                        } else if (firstStmt.getObject().isResource()) {
                            org.apache.jena.rdf.model.Resource argRes = firstStmt.getResource();
                            String lit = getLiteralValue(model, argRes);
                            if (lit != null) {
                                argStrs.add(lit);
                            } else {
                                String varName = getVariableName(model, argRes, variableType);
                                if (varName != null) {
                                    argStrs.add("?" + varName);
                                } else {
                                    // Fallback: try URI local name, then blank node id
                                    String localName = extractLocalName(argRes.getURI());
                                    if (localName.isEmpty() && argRes.isAnon()) {
                                        String anonId = argRes.getId().getLabelString();
                                        localName = (anonId != null && !anonId.isBlank()) ? anonId : "v";
                                    }
                                    argStrs.add("?" + (localName.isEmpty() ? "v" : localName));
                                }
                            }
                        }
                    }
                    org.apache.jena.rdf.model.Statement restStmt = current.getProperty(rdfRest);
                    if (restStmt != null && restStmt.getObject().isResource()) {
                        current = restStmt.getResource();
                    } else {
                        break;
                    }
                }
            }
            String argsStr = String.join(", ", argStrs);
            return builtinSurface + "(" + argsStr + ")";
        }

        return "";
    }

    private String getPredicateLocalName(org.apache.jena.rdf.model.Resource atom,
                                         org.apache.jena.rdf.model.Property pred) {
        org.apache.jena.rdf.model.Statement stmt = atom.getProperty(pred);
        if (stmt != null && stmt.getObject().isResource()) {
            return extractLocalName(stmt.getResource().getURI());
        }
        return "unknown";
    }

    /** 由 builtin 资源 IRI 还原表面语法名（swrlb:xxx 或 swrlx:xxx），非标准命名空间回退 swrlb:。 */
    private String builtinSurfaceName(String uri) {
        String swrlxNs = "http://www.w3.org/2003/11/swrlx#";
        String swrlbNs = "http://www.w3.org/2003/11/swrlb#";
        if (uri != null && uri.startsWith(swrlxNs)) return "swrlx:" + uri.substring(swrlxNs.length());
        if (uri != null && uri.startsWith(swrlbNs)) return "swrlb:" + uri.substring(swrlbNs.length());
        return "swrlb:" + (uri != null ? extractLocalName(uri) : "unknown");
    }

    private String getArgAsVarName(Model model, org.apache.jena.rdf.model.Resource subject,
                                   org.apache.jena.rdf.model.Property argProp,
                                   org.apache.jena.rdf.model.Resource variableType) {
        org.apache.jena.rdf.model.Statement stmt = subject.getProperty(argProp);
        if (stmt != null && stmt.getObject().isResource()) {
            org.apache.jena.rdf.model.Resource argRes = stmt.getResource();
            String varName = getVariableName(model, argRes, variableType);
            if (varName != null) return varName;
            return extractLocalName(argRes.getURI());
        }
        return "unknown";
    }

    private String getArgAsLiteralOrVar(Model model, org.apache.jena.rdf.model.Resource subject,
                                        org.apache.jena.rdf.model.Property argProp,
                                        org.apache.jena.rdf.model.Resource variableType) {
        org.apache.jena.rdf.model.Statement stmt = subject.getProperty(argProp);
        if (stmt == null) return "\"\"";
        if (stmt.getObject().isLiteral()) {
            return "\"" + stmt.getObject().asLiteral().getString() + "\"";
        }
        if (stmt.getObject().isResource()) {
            org.apache.jena.rdf.model.Resource argRes = stmt.getResource();
            String varName = getVariableName(model, argRes, variableType);
            if (varName != null) return "?" + varName;
            return extractLocalName(argRes.getURI());
        }
        return "\"\"";
    }

    private String getVariableName(Model model, org.apache.jena.rdf.model.Resource res,
                                   org.apache.jena.rdf.model.Resource variableType) {
        if (res.isAnon()) {
            org.apache.jena.rdf.model.Statement typeStmt = res.getProperty(
                    org.apache.jena.vocabulary.RDF.type);
            if (typeStmt != null && typeStmt.getObject().isResource()
                    && variableType.getURI().equals(typeStmt.getResource().getURI())) {
                // 匿名空白节点变量，尝试从节点ID中提取名称
                String id = res.getId().getLabelString();
                if (id != null && !id.isBlank()) {
                    return id;
                }
            }
            return null;
        }
        boolean isVariable = model.contains(res, org.apache.jena.vocabulary.RDF.type, variableType);
        if (isVariable || res.getURI() != null) {
            String local = extractLocalName(res.getURI() != null ? res.getURI() : res.getId().toString());
            if (local.startsWith("Var_")) local = local.substring(4);
            return local;
        }
        return null;
    }

    private String getLiteralValue(Model model, org.apache.jena.rdf.model.Resource res) {
        // BuiltinAtom 参数的字面量值可能存储为 rdf:value 或直接是 literal
        org.apache.jena.rdf.model.Statement valStmt = res.getProperty(
                model.getProperty("http://www.w3.org/1999/02/22-rdf-syntax-ns#value"));
        if (valStmt != null && valStmt.getObject().isLiteral()) {
            return "\"" + valStmt.getObject().asLiteral().getString() + "\"";
        }
        return null;
    }

    private void collectAtomClassIri(Model model, org.apache.jena.rdf.model.Resource atom,
                                     org.apache.jena.rdf.model.Resource classAtomType,
                                     org.apache.jena.rdf.model.Property classPredicate,
                                     Set<String> classIris) {
        org.apache.jena.rdf.model.Statement typeStmt = atom.getProperty(
                org.apache.jena.vocabulary.RDF.type);
        if (typeStmt == null || !typeStmt.getObject().isResource()) return;
        if (!classAtomType.getURI().equals(typeStmt.getResource().getURI())) return;

        org.apache.jena.rdf.model.Statement predStmt = atom.getProperty(classPredicate);
        if (predStmt != null && predStmt.getObject().isResource()) {
            String iri = predStmt.getResource().getURI();
            if (iri != null) classIris.add(iri);
        }
    }

    private void collectAtomDataPropIri(Model model, org.apache.jena.rdf.model.Resource atom,
                                        org.apache.jena.rdf.model.Resource dataPropAtomType,
                                        org.apache.jena.rdf.model.Property propertyPredicate,
                                        Set<String> dataPropIris) {
        org.apache.jena.rdf.model.Statement typeStmt = atom.getProperty(
                org.apache.jena.vocabulary.RDF.type);
        if (typeStmt == null || !typeStmt.getObject().isResource()) return;
        if (!dataPropAtomType.getURI().equals(typeStmt.getResource().getURI())) return;

        org.apache.jena.rdf.model.Statement predStmt = atom.getProperty(propertyPredicate);
        if (predStmt != null && predStmt.getObject().isResource()) {
            String iri = predStmt.getResource().getURI();
            if (iri != null) dataPropIris.add(iri);
        }
    }

    /**
     * 桩规则（无 SWRL 原子）涉及的类反查：从规则 name/comment 文本中匹配本体类的中文 label 或英文短名。
     *
     * <p>SWRL 无法表达「唯一性/聚合/跨表映射/否定」等规则，LLM 按「降级纪律」把 swrlRule 置空，
     * 只留 description——这类规则没有任何 ClassAtom，无法派生 involvedClasses，导致在
     * 对象类型「关联规则」里不可见。此处用文本匹配把规则挂回它描述的类（优先中文 label，其次英文短名）。</p>
     */
    private java.util.Set<String> deriveClassesFromRuleText(String text, Model model) {
        java.util.Set<String> result = new java.util.LinkedHashSet<>();
        if (text == null || text.isBlank() || model == null) return result;

        // 收集本体中所有 owl:Class / rdfs:Class 及 rdfs:subClassOf 隐式声明的类
        String owlClassUri = "http://www.w3.org/2002/07/owl#Class";
        String rdfsClassUri = "http://www.w3.org/2000/01/rdf-schema#Class";
        java.util.Set<org.apache.jena.rdf.model.Resource> classResources = new java.util.LinkedHashSet<>();
        model.listStatements(null, org.apache.jena.vocabulary.RDF.type, (org.apache.jena.rdf.model.RDFNode) null)
                .filterKeep(s -> s.getObject().isURIResource()
                        && (s.getObject().asResource().getURI().equals(owlClassUri)
                            || s.getObject().asResource().getURI().equals(rdfsClassUri)))
                .mapWith(org.apache.jena.rdf.model.Statement::getSubject)
                .filterKeep(org.apache.jena.rdf.model.RDFNode::isURIResource)
                .forEachRemaining(r -> classResources.add(r));
        model.listStatements(null, model.getProperty("http://www.w3.org/2000/01/rdf-schema#subClassOf"),
                (org.apache.jena.rdf.model.RDFNode) null)
                .mapWith(org.apache.jena.rdf.model.Statement::getSubject)
                .filterKeep(org.apache.jena.rdf.model.RDFNode::isURIResource)
                .forEachRemaining(r -> classResources.add(r));

        // 优先匹配中文 label（更长更精确），其次英文短名（≥3 字符，避免 :A 之类单字母类名误命中）
        for (org.apache.jena.rdf.model.Resource cls : classResources) {
            String iri = cls.getURI();
            if (iri == null) continue;
            String label = getStringValue(model, cls, "http://www.w3.org/2000/01/rdf-schema#label");
            String localName = extractLocalName(iri);
            boolean hit = false;
            if (label != null && !label.isBlank() && text.contains(label)) {
                hit = true;
            } else if (localName != null && localName.length() >= 3 && text.contains(localName)) {
                hit = true;
            }
            if (hit) result.add(iri);
        }
        return result;
    }

    /**
     * 从 JSON classes 数组反查规则涉及的类 IRI：用规则 name/description 文本匹配类的中文 label 或英文短名。
     *
     * <p>用于降级规则（swrlRule 置空）——LLM 的 rules[].json 不含 involvedClasses 字段，
     * 后端只能从规则名称/描述反查它描述的类，使其能在对象类型「关联规则」中可见。</p>
     *
     * @param text    规则 name + description 拼接文本
     * @param classes JSON extractionData 的 classes 数组（元素含 iri/label）
     * @return 命中的类 IRI 列表（保持 JSON 原始 iri 形式，如 :Student）
     */
    private java.util.List<String> deriveInvolvedClassesFromJson(String text, java.util.List<?> classes) {
        java.util.List<String> result = new java.util.ArrayList<>();
        if (text == null || text.isBlank() || classes == null) return result;
        for (Object c : classes) {
            if (!(c instanceof java.util.Map)) continue;
            java.util.Map<?, ?> cm = (java.util.Map<?, ?>) c;
            String iri = cm.get("iri") != null ? cm.get("iri").toString() : null;
            if (iri == null || iri.isBlank()) continue;
            String label = cm.get("label") != null ? cm.get("label").toString() : null;
            boolean hit = false;
            if (label != null && !label.isBlank() && text.contains(label)) {
                hit = true;
            } else {
                String localName = extractLocalName(iri);
                if (localName != null && localName.length() >= 3 && text.contains(localName)) {
                    hit = true;
                }
            }
            if (hit) result.add(iri);
        }
        return result;
    }

    // ==================== SWRL 规则提取 END ====================

    /** TTL 字符串字面量转义 */
    private String escapeTtlString(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    /**
     * 按数据属性 range 类型格式化个体数据属性值为合法 Turtle 字面量。
     * 数值型写裸数字（保证 SWRL 数值比较推理可用），字符串写引号字面量，
     * 日期时间族写带 ^^xsd:xxx 的引号字面量。
     */
    private String formatDataPropertyLiteral(String value, String range) {
        if (value == null) return "\"\"";
        String v = value.trim();
        String r = (range == null ? "xsd:string" : range.trim());
        switch (r) {
            case "xsd:integer": case "xsd:int": case "xsd:long": case "xsd:short":
            case "xsd:byte": case "xsd:nonNegativeInteger": case "xsd:positiveInteger":
            case "xsd:nonPositiveInteger": case "xsd:negativeInteger":
            case "xsd:unsignedInt": case "xsd:unsignedLong": case "xsd:unsignedShort":
            case "xsd:unsignedByte":
                return v.matches("[-+]?\\d+") ? v : ("\"" + escapeTtlString(v) + "\"^^" + r);
            case "xsd:decimal": case "xsd:float": case "xsd:double":
                return v.matches("[-+]?\\d+(\\.\\d+)?") ? v : ("\"" + escapeTtlString(v) + "\"^^" + r);
            case "xsd:boolean":
                return v;
            case "xsd:dateTime": case "xsd:dateTimeStamp": case "xsd:date": case "xsd:time":
            case "xsd:gYear": case "xsd:gYearMonth": case "xsd:gMonth": case "xsd:gMonthDay":
            case "xsd:gDay": case "xsd:duration": case "xsd:yearMonthDuration": case "xsd:dayTimeDuration":
                return "\"" + escapeTtlString(v) + "\"^^" + r;
            default:
                return "\"" + escapeTtlString(v) + "\"";
        }
    }

    /**
     * 将 domain/range 字符串格式化为合法的 Turtle class expression。
     * - 如果是简单的 :ClassName 前缀名，直接返回
     * - 如果包含 owl:unionOf / owl:intersectionOf / owl:oneOf，
     *   将其包装为空白节点形式 [ owl:unionOf (:Class1 :Class2 ...) ]
     * - 同时处理命名空间替换
     */
    private String formatOwlClassExpression(String expr) {
        if (expr == null || expr.isBlank()) return expr;
        // 命名空间替换
        String result = expr
                .replace("http://data2ontology.local/ontology/", ":")
                .replace("http://ontomind.org/ontology#", ":")
                .replaceAll("<\\s*(:[A-Za-z_][\\w\\-]*)\\s*>", ":$1");
        // 检测 owl:unionOf / owl:intersectionOf / owl:oneOf
        java.util.regex.Pattern owlPattern = java.util.regex.Pattern.compile(
            "^(owl:(?:unionOf|intersectionOf|oneOf|complementOf))\\s*\\(([^)]*)\\)$");
        java.util.regex.Matcher m = owlPattern.matcher(result.trim());
        if (m.find()) {
            String construct = m.group(1);
            String members = m.group(2).trim().replaceAll("\\s+", " ");
            return "[ " + construct + " (" + members + ") ]";
        }
        return result;
    }

    /**
     * 更新 TTL 中 owl:Ontology 声明块的 rdfs:label 和 owl:versionInfo。
     * 仅在 Ontology 声明块（a owl:Ontology ... .）范围内操作，其他地方不做任何修改。
     */
    private String updateTtlLabelAndVersion(String ttl, String label, String versionInfo) {
        if (ttl == null || ttl.isBlank()) return ttl;

        String safeLabel = (label != null && !label.isBlank()) ? label.replace("\\", "\\\\").replace("\"", "\\\"") : null;
        String safeVersion = (versionInfo != null && !versionInfo.isBlank()) ? versionInfo.replace("\\", "\\\\").replace("\"", "\\\"") : null;
        if (safeLabel == null && safeVersion == null) return ttl;

        String[] lines = ttl.split("\n", -1);

        // 第一步：找到 owl:Ontology 声明行
        int ontStart = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.matches(".*\\ba\\s+(?:owl:)?Ontology\\b.*") || t.matches(".*rdf:type\\s+(?:owl:)?Ontology\\b.*")) {
                ontStart = i;
                break;
            }
        }
        if (ontStart < 0) return ttl;

        // 第二步：找到 Ontology 块的终止行（第一个以 '.' 结尾的行）
        int ontEnd = -1;
        for (int i = ontStart; i < lines.length; i++) {
            if (lines[i].trim().endsWith(".")) {
                ontEnd = i;
                break;
            }
        }
        if (ontEnd < 0) return ttl;

        // 第三步：在 Ontology 块内部（含终止行），用正则就地替换属性值
        boolean labelReplaced = (safeLabel == null);
        boolean versionReplaced = (safeVersion == null);
        for (int i = ontStart; i <= ontEnd; i++) {
            if (!labelReplaced && lines[i].contains("rdfs:label")) {
                lines[i] = lines[i].replaceFirst("(rdfs:label\\s*\")[^\"]*(\")", "$1" + safeLabel + "$2");
                labelReplaced = true;
            }
            if (!versionReplaced && lines[i].contains("owl:versionInfo")) {
                lines[i] = lines[i].replaceFirst("(owl:versionInfo\\s*\")[^\"]*(\")", "$1" + safeVersion + "$2");
                versionReplaced = true;
            }
        }

        // 第四步：如果原始块中没有找到对应属性，需要插入
        if (!labelReplaced || !versionReplaced) {
            // 构建要插入的属性行
            java.util.List<String> newPropLines = new java.util.ArrayList<>();
            if (!labelReplaced) newPropLines.add("    rdfs:label \"" + safeLabel + "\" ;");
            if (!versionReplaced) newPropLines.add("    owl:versionInfo \"" + safeVersion + "\" ;");

            // 将 Ontology 声明块的最后一行（终止行）的 . 改为 ; 以实现延续
            String lastLine = lines[ontEnd].stripTrailing();
            if (lastLine.endsWith(".")) {
                lines[ontEnd] = lastLine.substring(0, lastLine.length() - 1).stripTrailing() + " ;";
            }

            // 设置最后一个新属性的终止符为 .
            String lastNewProp = newPropLines.get(newPropLines.size() - 1);
            if (lastNewProp.endsWith(" ;")) {
                newPropLines.set(newPropLines.size() - 1, lastNewProp.substring(0, lastNewProp.length() - 2) + " .");
            }

            java.util.List<String> result = new java.util.ArrayList<>();
            for (int i = 0; i < lines.length; i++) {
                result.add(lines[i]);
                if (i == ontEnd) {
                    result.addAll(newPropLines);
                }
            }
            return String.join("\n", result);
        }

        return String.join("\n", lines);
    }

    /**
     * 语义化版本号比较：按 major.minor.patch 逐段数值比较，避免字符串字典序导致的错误
     * （例如 "1.0.9" > "1.0.12" 在字典序中成立，但语义上 1.0.9 < 1.0.12）
     * @return 负数表示 v1 < v2，零表示相等，正数表示 v1 > v2
     */
    /** 解析领域名称（多表关系域名），领域不存在或查询失败时返回 null */
    private String resolveDomainName(String domainId) {
        if (domainId == null || domainId.isBlank()) return null;
        try {
            BusinessDomain domain = domainService.getDomain(domainId);
            return domain != null ? domain.getName() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private int compareVersions(String v1, String v2) {        if (v1 == null && v2 == null) return 0;
        if (v1 == null) return -1;
        if (v2 == null) return 1;
        try {
            String[] p1 = v1.split("\\.");
            String[] p2 = v2.split("\\.");
            int maxLen = Math.max(p1.length, p2.length);
            for (int i = 0; i < maxLen; i++) {
                int n1 = i < p1.length ? Integer.parseInt(p1[i]) : 0;
                int n2 = i < p2.length ? Integer.parseInt(p2[i]) : 0;
                if (n1 != n2) return n1 - n2;
            }
            return 0;
        } catch (NumberFormatException e) {
            // 非标准版本号时回退到字符串比较
            return v1.compareTo(v2);
        }
    }

    private String incrementVersion(String version) {
        try {
            String[] parts = version.split("\\.");
            int major = parts.length > 0 ? Integer.parseInt(parts[0]) : 1;
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            int patch = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
            return major + "." + minor + "." + (patch + 1);
        } catch (Exception e) {
            return version + ".1";
        }
    }

    // ===== 原有内部方法 =====

    /**
     * 把 JSON `axioms` 数组中的原始 Turtle 片段拼成 TTL 段。
     *
     * <p>classes/objectProperties/dataProperties/individuals 的字段表达不了任意 OWL 公理
     * （owl:Restriction/基数约束、owl:disjointWith、复杂类表达式、rdf:langString 标签等），
     * 这些通过 `axioms` 原始三元组通道携带。每项一行完整 Turtle，必须以 `.` 结尾；
     * 缺少结尾标点时自动补 ` .`，避免与下一条语句粘连。</p>
     */
    private String buildAxiomsSection(Map<String, Object> data) {
        if (data == null) return "";
        Object raw = data.get("axioms");
        if (raw == null) return "";
        java.util.List<String> lines = new java.util.ArrayList<>();
        if (raw instanceof java.util.List<?>) {
            for (Object o : (java.util.List<?>) raw) {
                String s = safeString(o);
                if (s != null && !s.isBlank()) lines.add(s.trim());
            }
        } else {
            String s = safeString(raw);
            if (s != null && !s.isBlank()) {
                for (String line : s.split("\\r?\\n")) {
                    if (!line.isBlank()) lines.add(line.trim());
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String line : lines) {
            // 清理 markdown 代码块残留与模型误带的整句引号
            String cleaned = line.replaceAll("^```\\w*", "").replaceAll("```$", "").trim();
            if (cleaned.length() >= 2 && cleaned.startsWith("\"") && cleaned.endsWith("\"")) {
                cleaned = cleaned.substring(1, cleaned.length() - 1).trim();
            }
            if (cleaned.isEmpty() || !seen.add(cleaned)) continue;
            boolean continuation = cleaned.endsWith(";") || cleaned.endsWith(",")
                    || cleaned.endsWith("]") || cleaned.endsWith(")");
            if (!cleaned.endsWith(".") && !continuation) {
                cleaned = cleaned + " .";
            }
            if (sb.length() == 0) {
                sb.append("# ===== 额外 OWL 公理 (JSON axioms) =====\n");
            }
            sb.append(cleaned).append("\n");
        }
        return sb.length() == 0 ? "" : sb.append("\n").toString();
    }

    /**
     * 兜底确保 `axioms` 已写入 TTL（按段头标记判重）。
     * 用于 LLM 仍返回了非空 ttlContent、跳过 JSON 重建的路径。
     */
    private String ensureAxiomsInTtl(String ttlContent, Map<String, Object> data) {
        String section = buildAxiomsSection(data);
        if (section.isBlank()) return ttlContent;
        if (ttlContent != null && ttlContent.contains("# ===== 额外 OWL 公理 (JSON axioms) =====")) {
            return ttlContent;
        }
        return insertSectionBeforeSwrl(ttlContent, section);
    }

    /**
     * 把公理段插到 `# ===== SWRL` 段之前（没有 SWRL 段则追加到末尾）。
     * 必须放在 SWRL 之前：`stripSwrlSection`/`removeSwrlSection` 都从 SWRL 标记处截断到文末，
     * 追加在 SWRL 之后的公理会在下一次重建时被整段丢掉。
     */
    private String insertSectionBeforeSwrl(String ttlContent, String section) {
        if (section == null || section.isBlank()) return ttlContent;
        String base = ttlContent == null ? "" : ttlContent;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^#\\s*={4,}\\s*SWRL.*$", java.util.regex.Pattern.MULTILINE)
                .matcher(base);
        if (m.find()) {
            return base.substring(0, m.start()).trim() + "\n\n" + section.trim()
                    + "\n\n" + base.substring(m.start());
        }
        return base.trim() + "\n\n" + section.trim() + "\n";
    }

    /**
     * 从已有 TTL 中提取「额外 OWL 公理」段（到下一个 `# =====` 分段为止）。
     * DB 不存 axioms，`regenerateTtl` / `syncTtlFromDb` / 导出等从 DB 全量重建 TTL 的路径
     * 必须从旧 TTL 继承这一段，否则基数限制/属性链/不相交等公理会丢失。
     */
    private String extractAxiomsSection(String ttl) {
        if (ttl == null || ttl.isBlank()) return "";
        int idx = ttl.indexOf("# ===== 额外 OWL 公理 (JSON axioms) =====");
        if (idx < 0) return "";
        int end = ttl.length();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^#\\s*={4,}.+$", java.util.regex.Pattern.MULTILINE)
                .matcher(ttl);
        m.region(idx + 1, ttl.length());
        if (m.find()) {
            end = m.start();
        }
        return ttl.substring(idx, end).trim();
    }

    /** 重建 TTL 后把旧 TTL 的 axioms 段补回（新 TTL 已有则跳过；插在 SWRL 段之前）。 */
    private String restoreAxiomsSection(String ttl, String previousAxiomsSection) {
        if (previousAxiomsSection == null || previousAxiomsSection.isBlank()) return ttl;
        if (ttl != null && ttl.contains("# ===== 额外 OWL 公理 (JSON axioms) =====")) return ttl;
        return insertSectionBeforeSwrl(ttl, previousAxiomsSection);
    }

    @SuppressWarnings("unchecked")
    private String generateTtlFromExtraction(Map<String, Object> data) {
        StringBuilder ttl = new StringBuilder();
        ttl.append("@prefix : <http://ontomind.org/ontology#> .\n");
        ttl.append("@prefix prop: <http://ontomind.org/ontology#> .\n");
        ttl.append("@prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .\n");
        ttl.append("@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n");
        ttl.append("@prefix owl: <http://www.w3.org/2002/07/owl#> .\n");
        ttl.append("@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n");
        OntologyNamespaces.appendSwrlPrefixes(ttl);
        ttl.append("\n");
        String ontologyLabel = safeString(data.getOrDefault("name", "OntoMind 提取本体"));
        String ontologyVersion = safeString(data.getOrDefault("versionName", "1.0"));
        ttl.append(":Ontology a owl:Ontology ;\n");
        ttl.append("    rdfs:label \"").append(escapeTtlString(ontologyLabel)).append("\" ;\n");
        ttl.append("    owl:versionInfo \"").append(escapeTtlString(ontologyVersion)).append("\" .\n\n");

        List<Map<String, String>> classes = (List<Map<String, String>>) data.get("classes");
        if (classes != null) {
            for (Map<String, String> cls : classes) {
                Object iriRaw = ((java.util.Map<?, ?>) cls).get("iri");
                String iri = (iriRaw != null ? safeString(iriRaw) : "")
                        .replace("http://data2ontology.local/ontology/", ":")
                        .replace("http://ontomind.org/ontology#", ":")
                        .replaceAll("<\\s*(:[A-Za-z_][\\w\\-]*)\\s*>", ":$1");
                String label = safeString(((java.util.Map<?, ?>) cls).get("label"));
                if (label == null) label = "";
                String description = safeString(((java.util.Map<?, ?>) cls).get("description"));
                String parent = safeString(((java.util.Map<?, ?>) cls).get("parentIri"));
                ttl.append(iri).append(" a owl:Class ;\n");
                ttl.append("    rdfs:label \"").append(escapeTtlString(label)).append("\"");
                if (description != null && !description.isBlank()) {
                    ttl.append(" ;\n    rdfs:comment \"").append(escapeTtlString(description)).append("\"");
                }
                if (parent != null && !parent.isBlank()) {
                    String parentShort = parent
                            .replace("http://data2ontology.local/ontology/", ":")
                            .replace("http://ontomind.org/ontology#", ":")
                            .replaceAll("<\\s*(:[A-Za-z_][\\w\\-]*)\\s*>", ":$1");
                    ttl.append(" ;\n    rdfs:subClassOf ").append(parentShort);
                }
                // ★ owl:hasKey：后端从 DB 主键生成的数据属性 IRI 列表
                Object pkIrisRaw = ((java.util.Map<?, ?>) cls).get("primaryKeyIris");
                if (pkIrisRaw instanceof java.util.List && !((java.util.List<?>) pkIrisRaw).isEmpty()) {
                    ttl.append(" ;\n    owl:hasKey (");
                    for (Object pkIri : (java.util.List<?>) pkIrisRaw) {
                        ttl.append(" ").append(normalizeHasKeyIri(safeString(pkIri)));
                    }
                    ttl.append(" )");
                }
                ttl.append(" .\n\n");
            }
        }

        // ★ 类对齐桥接（LLM对齐）：概念类 ↔ 表类 的 owl:equivalentClass / rdfs:subClassOf，
        //    使 MD 概念层与 DB 表结构层连通为一个图，避免两张割裂的孤岛。
        String classAlignmentTriples = buildClassAlignmentTriples(data);
        if (!classAlignmentTriples.isBlank()) {
            ttl.append(classAlignmentTriples).append("\n");
        }

        List<Map<String, String>> objProps = (List<Map<String, String>>) data.get("objectProperties");
        if (objProps != null) {
            // ★ 按 IRI 分组：同一个对象属性可能跨多个 class pair（如日表/月表），
            //    后端按配对序列化为「父属性 + 子属性（rdfs:subPropertyOf）」，保留配对（不用 unionOf 交叉积）
            java.util.Map<String, java.util.List<Map<String, String>>> objPropsByIri = new java.util.LinkedHashMap<>();
            for (Map<String, String> prop : objProps) {
                Object iriRaw = ((java.util.Map<?, ?>) prop).get("iri");
                String iri = (iriRaw != null ? safeString(iriRaw) : "")
                        .replace("http://data2ontology.local/vocab/", "prop:")
                        .replace("http://ontomind.org/ontology#", "prop:")
                        .replace("http://data2ontology.local/ontology/", "prop:")
                        .replaceAll("<\\s*(:?[A-Za-z_][\\w\\-]*)\\s*>", ":$1");
                objPropsByIri.computeIfAbsent(iri, k -> new java.util.ArrayList<>()).add(prop);
            }
            for (java.util.Map.Entry<String, java.util.List<Map<String, String>>> entry : objPropsByIri.entrySet()) {
                String iri = entry.getKey();
                java.util.List<Map<String, String>> sameIriProps = entry.getValue();
                // 取第一条的 label / description
                Map<String, String> first = sameIriProps.get(0);
                String label = safeString(((java.util.Map<?, ?>) first).get("label"));
                if (label == null) label = "";
                String description = safeString(((java.util.Map<?, ?>) first).get("description"));

                // ★ 收集配对 (domain, range)：按 pair 去重、保留顺序。
                //    替代旧的 domain/ranges 分集合并——分集合并会丢配对，unionOf 语义退化成交叉积。
                java.util.List<String[]> pairs = new java.util.ArrayList<>();
                java.util.Set<String> pairKeys = new java.util.LinkedHashSet<>();
                for (Map<String, String> prop : sameIriProps) {
                    String domain = safeString(((java.util.Map<?, ?>) prop).get("domain"));
                    String range = safeString(((java.util.Map<?, ?>) prop).get("range"));
                    String d = (domain != null && !domain.isBlank()) ? formatOwlClassExpression(domain) : null;
                    String r = (range != null && !range.isBlank()) ? formatOwlClassExpression(range) : null;
                    String key = (d == null ? "" : d) + "\u0000" + (r == null ? "" : r);
                    if (pairKeys.add(key)) {
                        pairs.add(new String[]{d, r});
                    }
                }

                // ★ 属性链：JSON 对象属性带 propertyChain 字段时输出 owl:propertyChainAxiom（只挂父属性）
                Object chainRaw = ((java.util.Map<?, ?>) first).get("propertyChain");
                java.util.List<String> chainItems = new java.util.ArrayList<>();
                if (chainRaw instanceof java.util.List) {
                    for (Object c : (java.util.List<?>) chainRaw) {
                        String norm = normalizeChainIri(safeString(c));
                        if (norm != null) chainItems.add(norm);
                    }
                } else if (chainRaw != null && !safeString(chainRaw).isBlank()) {
                    for (String s : safeString(chainRaw).split("[,，]")) {
                        String norm = normalizeChainIri(s.trim());
                        if (norm != null) chainItems.add(norm);
                    }
                }

                if (pairs.size() <= 1) {
                    // 单配对（或无配对）：保持原有单声明形式
                    String d0 = pairs.isEmpty() ? null : pairs.get(0)[0];
                    String r0 = pairs.isEmpty() ? null : pairs.get(0)[1];
                    ttl.append(iri).append(" a owl:ObjectProperty ;\n");
                    ttl.append("    rdfs:label \"").append(escapeTtlString(label)).append("\"");
                    if (description != null && !description.isBlank()) {
                        ttl.append(" ;\n    rdfs:comment \"").append(escapeTtlString(description)).append("\"");
                    }
                    if (d0 != null) ttl.append(" ;\n    rdfs:domain ").append(d0);
                    if (r0 != null) ttl.append(" ;\n    rdfs:range ").append(r0);
                    if (d0 == null || r0 == null) {
                        log.warn("[TTL生成] 对象属性 {} 缺 {}，将生成裸声明（实例化Step2自动映射会遗漏）",
                                iri,
                                d0 == null && r0 == null ? "domain与range" : (d0 == null ? "domain" : "range"));
                    }
                    if (!chainItems.isEmpty()) {
                        ttl.append(" ;\n    owl:propertyChainAxiom (");
                        for (String it : chainItems) ttl.append(" ").append(it);
                        ttl.append(" )");
                    }
                    ttl.append(" .\n\n");
                } else {
                    // 多配对：父属性（无 domain/range，仅 label/comment/属性链）+ 每配对一条子属性。
                    //    用 rdfs:subPropertyOf 保留配对，避免 unionOf 的交叉积过近似。
                    ttl.append(iri).append(" a owl:ObjectProperty ;\n");
                    ttl.append("    rdfs:label \"").append(escapeTtlString(label)).append("\"");
                    if (description != null && !description.isBlank()) {
                        ttl.append(" ;\n    rdfs:comment \"").append(escapeTtlString(description)).append("\"");
                    }
                    if (!chainItems.isEmpty()) {
                        ttl.append(" ;\n    owl:propertyChainAxiom (");
                        for (String it : chainItems) ttl.append(" ").append(it);
                        ttl.append(" )");
                    }
                    ttl.append(" .\n\n");
                    for (String[] p : pairs) {
                        String subIri = deriveSubPropertyIri(iri, p[0], p[1]);
                        ttl.append(subIri).append(" a owl:ObjectProperty ;\n");
                        ttl.append("    rdfs:subPropertyOf ").append(iri).append(" ;\n");
                        ttl.append("    rdfs:label \"").append(escapeTtlString(label)).append("\"");
                        if (p[0] != null) ttl.append(" ;\n    rdfs:domain ").append(p[0]);
                        if (p[1] != null) ttl.append(" ;\n    rdfs:range ").append(p[1]);
                        ttl.append(" .\n\n");
                    }
                }
            }
        }

        List<Map<String, String>> dataProps = (List<Map<String, String>>) data.get("dataProperties");
        if (dataProps != null) {
            // ★ 按 IRI 分组：不同类可能有同名字段（如日表/月表各有 transformer_code），
            //    后端自动合并为一条 owl:DatatypeProperty，domain 使用 owl:unionOf
            java.util.Map<String, java.util.List<Map<String, String>>> dataPropsByIri = new java.util.LinkedHashMap<>();
            for (Map<String, String> prop : dataProps) {
                Object iriRaw = ((java.util.Map<?, ?>) prop).get("iri");
                String iri = (iriRaw != null ? safeString(iriRaw) : "")
                        .replace("http://data2ontology.local/vocab/", "prop:")
                        .replace("http://ontomind.org/ontology#", "prop:")
                        .replace("http://data2ontology.local/ontology/", "prop:")
                        .replaceAll("<\\s*(:?[A-Za-z_][\\w\\-]*)\\s*>", ":$1");
                dataPropsByIri.computeIfAbsent(iri, k -> new java.util.ArrayList<>()).add(prop);
            }
            for (java.util.Map.Entry<String, java.util.List<Map<String, String>>> entry : dataPropsByIri.entrySet()) {
                String iri = entry.getKey();
                java.util.List<Map<String, String>> sameIriProps = entry.getValue();
                // 取第一条的 label / description / range
                Map<String, String> first = sameIriProps.get(0);
                String label = safeString(((java.util.Map<?, ?>) first).get("label"));
                if (label == null) label = "";
                String description = safeString(((java.util.Map<?, ?>) first).get("description"));
                String range = safeString(((java.util.Map<?, ?>) first).get("range"));
                // 收集所有唯一的 domain
                java.util.Set<String> domains = new java.util.LinkedHashSet<>();
                for (Map<String, String> prop : sameIriProps) {
                    String domain = safeString(((java.util.Map<?, ?>) prop).get("domain"));
                    if (domain != null && !domain.isBlank()) {
                        domains.add(formatOwlClassExpression(domain));
                    }
                }
                ttl.append(iri).append(" a owl:DatatypeProperty ;\n");
                ttl.append("    rdfs:label \"").append(escapeTtlString(label)).append("\"");
                if (description != null && !description.isBlank()) {
                    ttl.append(" ;\n    rdfs:comment \"").append(escapeTtlString(description)).append("\"");
                }
                // 合并 domain：单值直接输出，多值用 owl:unionOf
                if (!domains.isEmpty()) {
                    ttl.append(" ;\n    rdfs:domain ");
                    if (domains.size() == 1) {
                        ttl.append(domains.iterator().next());
                    } else {
                        ttl.append("[ owl:unionOf (");
                        for (String d : domains) {
                            ttl.append(d).append(" ");
                        }
                        ttl.append(") ]");
                    }
                }
                if (range != null && !range.isBlank()) {
                    ttl.append(" ;\n    rdfs:range ").append(range);
                } else {
                    ttl.append(" ;\n    rdfs:range xsd:string");
                }
                if (OntologyNamespaces.isMultiValuedProp(first)) {
                    OntologyNamespaces.appendMultiValuedAnnotation(ttl);
                }
                ttl.append(" .\n\n");
            }
        }

        // ★ 属性对齐桥接（档位1）：概念数据属性 ↔ DB列数据属性 的 owl:equivalentProperty，消除属性层孤岛
        String propertyAlignmentTriples = buildPropertyAlignmentTriples(data);
        if (!propertyAlignmentTriples.isBlank()) {
            ttl.append(propertyAlignmentTriples).append("\n");
        }

        // 生成个体（owl:NamedIndividual）
        List<Map<String, String>> individuals = (List<Map<String, String>>) data.get("individuals");
        if (individuals != null && !individuals.isEmpty()) {
            // 数据属性 IRI → range 查找表，用于按 range 类型格式化个体数据属性值
            java.util.Map<String, String> dataPropRangeByIri = new java.util.LinkedHashMap<>();
            if (dataProps != null) {
                for (Map<String, String> prop : dataProps) {
                    String dpIri = normalizeIndividualType(safeString(((java.util.Map<?, ?>) prop).get("iri")));
                    String dpRange = safeString(((java.util.Map<?, ?>) prop).get("range"));
                    if (!dpIri.isBlank()) {
                        dataPropRangeByIri.putIfAbsent(dpIri, dpRange);
                    }
                }
            }
            for (Map<String, String> ind : individuals) {
                Object indIriRaw = ((java.util.Map<?, ?>) ind).get("iri");
                String indIri = (indIriRaw != null ? safeString(indIriRaw) : "")
                        .replace("http://data2ontology.local/ontology/", ":")
                        .replace("http://ontomind.org/ontology#", ":")
                        .replaceAll("<\\s*(:[A-Za-z_][\\w\\-]*)\\s*>", ":$1");
                String indLabel = safeString(((java.util.Map<?, ?>) ind).get("label"));
                if (indLabel == null) indLabel = "";
                // type 可能是单个类 IRI、逗号分隔字符串、或数组
                java.util.List<String> indTypes = new java.util.ArrayList<>();
                Object indTypeRaw = ((java.util.Map<?, ?>) ind).get("type");
                if (indTypeRaw instanceof java.util.List) {
                    for (Object t : (java.util.List<?>) indTypeRaw) {
                        String tn = normalizeIndividualType(safeString(t));
                        if (!tn.isBlank()) indTypes.add(tn);
                    }
                } else if (indTypeRaw != null) {
                    for (String t : safeString(indTypeRaw).split("[,，]")) {
                        String tn = normalizeIndividualType(t);
                        if (!tn.isBlank()) indTypes.add(tn);
                    }
                }
                ttl.append(indIri).append(" a owl:NamedIndividual");
                for (String tn : indTypes) {
                    ttl.append(" , ").append(tn);
                }
                ttl.append(" ;\n    rdfs:label \"").append(escapeTtlString(indLabel)).append("\"");

                // ★ 数据属性值：dataProperties 键值对，字面量按 range 类型格式化
                Object dataPropsRaw = ((java.util.Map<?, ?>) ind).get("dataProperties");
                if (dataPropsRaw instanceof java.util.Map) {
                    for (java.util.Map.Entry<?, ?> e : ((java.util.Map<?, ?>) dataPropsRaw).entrySet()) {
                        String propIri = normalizeIndividualType(safeString(e.getKey()));
                        String value = e.getValue() != null ? String.valueOf(e.getValue()) : "";
                        if (propIri.isBlank() || value.isBlank()) continue;
                        String range = dataPropRangeByIri.get(propIri);
                        ttl.append(" ;\n    ").append(propIri).append(" ")
                           .append(formatDataPropertyLiteral(value, range));
                    }
                }
                // ★ 对象属性指向：objectProperties 键值对，目标为单个IRI或IRI数组
                Object objPropsRaw = ((java.util.Map<?, ?>) ind).get("objectProperties");
                if (objPropsRaw instanceof java.util.Map) {
                    for (java.util.Map.Entry<?, ?> e : ((java.util.Map<?, ?>) objPropsRaw).entrySet()) {
                        String propIri = normalizeIndividualType(safeString(e.getKey()));
                        Object targets = e.getValue();
                        if (propIri.isBlank()) continue;
                        java.util.List<String> targetIris = new java.util.ArrayList<>();
                        if (targets instanceof java.util.List) {
                            for (Object t : (java.util.List<?>) targets) {
                                String tn = normalizeIndividualType(safeString(t));
                                if (!tn.isBlank()) targetIris.add(tn);
                            }
                        } else if (targets != null && !safeString(targets).isBlank()) {
                            for (String t : safeString(targets).split("[,，]")) {
                                String tn = normalizeIndividualType(t);
                                if (!tn.isBlank()) targetIris.add(tn);
                            }
                        }
                        if (!targetIris.isEmpty()) {
                            ttl.append(" ;\n    ").append(propIri).append(" ");
                            for (int i = 0; i < targetIris.size(); i++) {
                                if (i > 0) ttl.append(" , ");
                                ttl.append(targetIris.get(i));
                            }
                        }
                    }
                }

                ttl.append(" .\n\n");
            }
        }

        // ★ 额外 OWL 公理（JSON axioms）：放在 SWRL 段之前，stripSwrlSection 不会误伤
        ttl.append(buildAxiomsSection(data));

        // ★ P0：收集对象/数据属性裸名集合，供 generateSwrlImp 权威判定 SWRL 原子类型，
        //     避免无 ClassAtom 规则中对象属性被误判为 DatavaluedPropertyAtom 导致规则 0 触发。
        java.util.Set<String> objPropBareNames = collectPropBareNamesFromData(data, "objectProperties");
        java.util.Set<String> dataPropBareNames = collectPropBareNamesFromData(data, "dataProperties");

        // 生成 SWRL 规则（完整的 RDF swrl:Imp 声明）
        List<Map<String, Object>> rules = (List<Map<String, Object>>) data.get("rules");
        if (rules != null && !rules.isEmpty()) {
            // ★ 收集所有 SWRL 规则文本，统一生成变量声明（每个变量只声明一次，避免与 LLM TTL 段冲突）
            List<String> swrlRuleTexts = new ArrayList<>();
            for (Map<String, Object> rule : rules) {
                String swrlRule = rule.get("swrlRule") != null ? rule.get("swrlRule").toString() : "";
                if (!swrlRule.isBlank()) {
                    swrlRuleTexts.add(swrlRule);
                }
            }
            String varDecls = buildSwrlVariableDeclarations(swrlRuleTexts);
            if (!varDecls.isEmpty()) {
                ttl.append(varDecls);
            }
            // ★ 始终生成 SWRL 规则段（有 swrlRule 生成完整表达式，无则生成规则桩）
            ttl.append("\n# ===== SWRL 规则 =====\n\n");
            int ruleNum = 1;
            for (Map<String, Object> rule : rules) {
                String swrlRule = rule.get("swrlRule") != null ? rule.get("swrlRule").toString() : "";
                // ★ 规则名称优先级: name → label → "Rule" + 序号（与 resolveRuleName 对齐，确保 TTL label 和 JSON 规则名可匹配）
                String ruleName = rule.get("name") != null ? rule.get("name").toString()
                        : (rule.get("label") != null ? rule.get("label").toString() : "Rule" + ruleNum);
                if (!swrlRule.isBlank()) {
                    ttl.append(generateSwrlImp(ruleName, swrlRule, rule, ruleNum, objPropBareNames, dataPropBareNames));
                } else {
                    String desc = rule.get("description") != null ? rule.get("description").toString() : "";
                    String iri = rule.get("iri") != null ? rule.get("iri").toString().replaceFirst("^:", "") : "SWRLRule_" + ruleNum;
                    ttl.append("### ").append(ruleName).append("\n");
                    ttl.append(":").append(iri).append(" a swrl:Imp ;\n");
                    ttl.append("    rdfs:label \"").append(escapeTurtle(ruleName)).append("\" ;\n");
                    ttl.append("    rdfs:comment \"").append(escapeTurtle(desc)).append("\" ;\n");
                    ttl.append("    swrl:body rdf:nil ;\n");
                    ttl.append("    swrl:head rdf:nil .\n\n");
                }
                ruleNum++;
            }
        }

        return ttl.toString();
    }

    /**
     * 从一组 SWRL 规则文本中收集所有变量，生成统一的变量声明段（每个变量只声明一次）。
     *
     * <p>变量声明统一在此处生成，generateAtomTriple 不再内联输出，避免变量被重复声明。</p>
     */
    private String buildSwrlVariableDeclarations(List<String> swrlRuleTexts) {
        Set<String> allVars = new LinkedHashSet<>();
        java.util.regex.Pattern varPat = java.util.regex.Pattern.compile("(\\?\\w+|var:\\w+)");
        for (String swrlRule : swrlRuleTexts) {
            if (swrlRule == null || swrlRule.isBlank()) {
                continue;
            }
            java.util.regex.Matcher varMatcher = varPat.matcher(swrlRule);
            while (varMatcher.find()) {
                String varName = varMatcher.group(1);
                // 统一使用 var:xxx 格式（与 Pellet/Jena/OxiRS 兼容）
                if (varName.startsWith("?")) {
                    varName = varName.substring(1);
                }
                if (varName.startsWith("var:")) {
                    varName = varName.substring(4);
                }
                allVars.add(varName);
            }
        }
        if (allVars.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("# ===== SWRL 变量声明 =====\n");
        for (String varName : allVars) {
            sb.append("var:").append(varName).append(" a swrl:Variable .\n");
        }
        return sb.toString();
    }

    /**
     * 将 SWRL 规则文本表达式解析为完整的 RDF swrl:Imp 声明
     *
     * 支持解析格式示例：
     *   Product(?x) ∧ hasCategory(?x, ?y) → RestrictedProduct(?x)
     *   Person(?p) ∧ hasAge(?p, ?age) ∧ swrlb:greaterThan(?age, 18) → Adult(?p)
     *
     * @param ruleName 规则名称
     * @param swrlRule SWRL 规则文本表达式
     * @param ruleData 规则完整数据（含 involvedClasses, involvedDataProperties 等）
     * @param ruleIndex 规则序号
     * @return TTL 格式的 swrl:Imp 声明
     */
    @SuppressWarnings("unchecked")
    private String generateSwrlImp(String ruleName, String swrlRule, Map<String, Object> ruleData, int ruleIndex,
                                   java.util.Set<String> objectPropBareNames,
                                   java.util.Set<String> dataPropBareNames) {
        StringBuilder sb = new StringBuilder();

        // 规则 IRI：优先使用 JSON 中的 iri 字段（确保与前端/LLM JSON 一致），回退到自动编号
        String ruleIri;
        Object iriObj = ruleData.get("iri");
        if (iriObj != null && !iriObj.toString().isBlank()) {
            ruleIri = iriObj.toString().trim();
            if (!ruleIri.startsWith(":")) ruleIri = ":" + ruleIri;
        } else {
            ruleIri = ":SWRLRule_" + ruleIndex;
        }
        sb.append("### ").append(ruleName).append("\n");
        sb.append(ruleIri).append(" a swrl:Imp ;\n");
        sb.append("    rdfs:label \"").append(escapeTurtle(ruleName)).append("\" ;\n");
        // 规则 ID 注解：BusinessRule.id，供「勾选规则执行」按 ID 精确匹配（避免同名规则误替换）
        Object ruleIdObj = ruleData.get("ruleId");
        if (ruleIdObj != null && !ruleIdObj.toString().isBlank()) {
            sb.append("    <").append(ReasoningService.SWRL_RULE_ID_PROP).append("> \"")
              .append(escapeTurtle(ruleIdObj.toString())).append("\" ;\n");
        }

        // 解析规则文本中的 involvedClasses 用于补充 swrl:classPredicate
        Set<String> classIris = new java.util.LinkedHashSet<>();
        Object involvedClassesObj = ruleData.get("involvedClasses");
        if (involvedClassesObj instanceof List) {
            for (Object cls : (List<?>) involvedClassesObj) {
                String clsIri = cls.toString().trim()
                        .replace("http://data2ontology.local/ontology/", ":")
                        .replace("http://ontomind.org/ontology#", ":");
                if (!clsIri.isBlank()) {
                    classIris.add(clsIri);
                }
            }
        } else if (involvedClassesObj instanceof String) {
            try {
                List<String> clsList = objectMapper.readValue((String) involvedClassesObj, List.class);
                for (String cls : clsList) {
                    String clsIri = cls.trim()
                            .replace("http://data2ontology.local/ontology/", ":")
                            .replace("http://ontomind.org/ontology#", ":");
                    if (!clsIri.isBlank()) {
                        classIris.add(clsIri);
                    }
                }
            } catch (Exception ignored) {}
        }

        // 解析 involvedDataProperties
        Set<String> dataPropIris = new java.util.LinkedHashSet<>();
        Object involvedDataPropsObj = ruleData.get("involvedDataProperties");
        if (involvedDataPropsObj instanceof List) {
            for (Object prop : (List<?>) involvedDataPropsObj) {
                String propIri = prop.toString().trim()
                        .replace("http://data2ontology.local/vocab/", "prop:")
                        .replace("http://data2ontology.local/ontology/", "prop:")
                        .replace("http://ontomind.org/ontology#", "prop:");
                if (!propIri.isBlank()) {
                    dataPropIris.add(propIri);
                }
            }
        } else if (involvedDataPropsObj instanceof String) {
            try {
                List<String> propList = objectMapper.readValue((String) involvedDataPropsObj, List.class);
                for (String prop : propList) {
                    String propIri = prop.trim()
                            .replace("http://data2ontology.local/vocab/", "prop:")
                            .replace("http://data2ontology.local/ontology/", "prop:")
                            .replace("http://ontomind.org/ontology#", "prop:");
                    if (!propIri.isBlank()) {
                        dataPropIris.add(propIri);
                    }
                }
            } catch (Exception ignored) {}
        }

        // 从规则文本中提取类和属性（补充 involvedClasses 未覆盖的情况）
        extractClassesAndPropertiesFromRuleText(swrlRule, classIris, dataPropIris);

        // 解析 body 和 head
        String[] parts = swrlRule.split("->|→|=>");
        String bodyText = parts.length > 0 ? parts[0].trim() : "";
        String headText = parts.length > 1 ? parts[1].trim() : "";

        List<String> bodyAtoms = parseSwrlAtoms(bodyText);
        List<String> headAtoms = parseSwrlAtoms(headText);

        // ★ 收集「个体变量」（出现在 ClassAtom 主语位置的变量），用于正确区分
        //    对象属性(argument2=个体变量)与数据属性(argument2=数据值变量/字面量)。
        //    否则 extractClassesAndPropertiesFromRuleText 会把 locatedAt/hasMeasurement
        //    等对象属性误加进 dataPropIris，导致其被渲染成 swrl:DatavaluedPropertyAtom。
        java.util.Set<String> individualVars = new java.util.LinkedHashSet<>();
        individualVars.addAll(collectIndividualVars(bodyAtoms));
        individualVars.addAll(collectIndividualVars(headAtoms));

        // 生成 swrl:body (RDF List)
        if (!bodyAtoms.isEmpty()) {
            sb.append("    swrl:body ").append(buildRdfList(bodyAtoms, ruleIndex, "body")).append(" ;\n");
        }

        // 生成 swrl:head (RDF List)
        if (!headAtoms.isEmpty()) {
            sb.append("    swrl:head ").append(buildRdfList(headAtoms, ruleIndex, "head")).append(" ;\n");
        }

        // 如果有类关联，生成 swrl:classPredicate 声明
        if (!classIris.isEmpty()) {
            sb.append("    # 涉及的类:\n");
            for (String clsIri : classIris) {
                sb.append("    #   ").append(clsIri).append("\n");
            }
        }

        // 保留原始表达式作为注释
        sb.append("    rdfs:comment \"").append(escapeTurtle(swrlRule)).append("\" .\n");

        // 生成具体的原子节点（body 和 head 各自从 0 开始编号）
        int atomCounter = 0;
        for (String atom : bodyAtoms) {
            sb.append(generateAtomTriple(ruleIndex, "body", atomCounter++, atom, classIris, dataPropIris,
                    individualVars, objectPropBareNames, dataPropBareNames));
        }
        atomCounter = 0; // head 索引独立从 0 开始，与 buildRdfList 一致
        for (String atom : headAtoms) {
            sb.append(generateAtomTriple(ruleIndex, "head", atomCounter++, atom, classIris, dataPropIris,
                    individualVars, objectPropBareNames, dataPropBareNames));
        }

        sb.append("\n");
        return sb.toString();
    }

    /**
     * 收集规则原子中的「个体变量」：出现在 ClassAtom 主语位置（大写类名(?var)）的变量。
     * 用于区分对象属性(argument2=个体变量)与数据属性(argument2=数据值变量/字面量)。
     */
    private java.util.Set<String> collectIndividualVars(List<String> atoms) {
        java.util.Set<String> vars = new java.util.LinkedHashSet<>();
        if (atoms == null) return vars;
        for (String atom : atoms) {
            String[] pa = splitPredicateArgs(atom);
            if (pa == null) continue;
            String bareName = bareIriName(pa[0]);
            if (bareName.isEmpty() || !Character.isUpperCase(bareName.codePointAt(0))) continue;
            String var = varNameOf(pa[1].split("\\s*,\\s*")[0]);
            if (var != null) vars.add(var);
        }
        return vars;
    }

    /**
     * 从 SWRL 规则文本中提取涉及的类名和属性名
     */
    private void extractClassesAndPropertiesFromRuleText(String swrlRule, Set<String> classIris, Set<String> dataPropIris) {
        // 匹配模式: :ClassName(?var) 或 ClassName(?var) 或 ClassName(?var1, ?var2)
        java.util.regex.Pattern classPattern = java.util.regex.Pattern.compile("\\b:?([A-Z][a-zA-Z0-9_]*)\\s*\\(");
        java.util.regex.Matcher classMatcher = classPattern.matcher(swrlRule);
        while (classMatcher.find()) {
            String clsName = classMatcher.group(1);
            // 过滤内置 SWRL 内置谓词
            if (!clsName.equals("swrlb") && !clsName.equals("swrl")) {
                classIris.add(":" + clsName);
            }
        }

        // 匹配模式: :lowercaseName(?var, ...) 或 lowercasName(?var, ...) —— 看起来像属性
        // 排除 swrlx:/swrlb: 前缀内置函数（如 swrlx:dateAdd），避免把内置函数误加进数据属性清单
        java.util.regex.Pattern propPattern = java.util.regex.Pattern.compile("\\b(?<!swrlx:)(?<!swrlb:):?([a-z][a-zA-Z0-9_]*)\\s*\\([^)]+\\)");
        java.util.regex.Matcher propMatcher = propPattern.matcher(swrlRule);
        while (propMatcher.find()) {
            String propName = propMatcher.group(1);
            // 过滤掉 swrlb/swrlx 内置函数和单参数调用
            if (propName.equals("swrlb") || propName.equals("swrlx")) continue;
            String args = propMatcher.group().substring(propMatcher.group().indexOf('(') + 1, propMatcher.group().lastIndexOf(')'));
            long argCount = args.chars().filter(c -> c == '?').count();
            if (argCount >= 1) {
                dataPropIris.add(":" + propName);
            }
        }
    }

    /**
     * 解析 SWRL 规则半部（body 或 head）中的原子
     */
    private List<String> parseSwrlAtoms(String part) {
        List<String> atoms = new java.util.ArrayList<>();
        if (part.isBlank()) return atoms;

        // 使用与 SwrlSyntaxValidator.splitAtoms 一致的方式：按 ^ 或 ∧ 分割（处理括号嵌套）
        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if ((c == '^' || c == '∧') && depth == 0) {
                String atom = current.toString().trim();
                if (!atom.isBlank() && atom.contains("(") && atom.contains(")")) {
                    atoms.add(atom);
                }
                current = new StringBuilder();
                continue;
            }
            current.append(c);
        }
        String last = current.toString().trim();
        if (!last.isBlank() && last.contains("(") && last.contains(")")) {
            atoms.add(last);
        }
        return atoms;
    }

    /**
     * 落库前就地清理 rules 中的「恒假/恒真自比较」死规则。
     * 必须在 generateTtlFromExtraction 之前调用，否则清理只影响告警、不影响已生成的 TTL。
     *
     * <ul>
     *   <li>恒假自比较（swrlb:notEqual/lessThan/greaterThan(?x, ?x)）→ 整条规则永不触发，删除整条；</li>
     *   <li>恒真自比较（swrlb:equal/lessThanOrEqual/greaterThanOrEqual(?x, ?x)）→ 该原子恒真，剥离该原子；
     *       剥离后 body 或 head 为空则整条删除。</li>
     * </ul>
     *
     * @param data 提取结果 JSON（就地修改其 rules 列表）
     * @return 删除的规则条数
     */
    @SuppressWarnings("unchecked")
    private int sanitizeSwrlDeadRules(Map<String, Object> data) {
        List<Map<String, Object>> rules = (List<Map<String, Object>>) data.get("rules");
        if (rules == null || rules.isEmpty()) return 0;

        int removed = 0;
        java.util.Iterator<Map<String, Object>> it = rules.iterator();
        int idx = 0;
        while (it.hasNext()) {
            Map<String, Object> rule = it.next();
            idx++;
            String ruleName = ruleNameOf(rule, idx);
            Object swrlObj = rule.get("swrlRule");
            if (swrlObj == null) continue;
            String swrlRule = swrlObj.toString();
            if (swrlRule.isBlank()) continue;

            String[] parts = swrlRule.split("->|→|=>");
            if (parts.length < 2) continue; // 无箭头/无 head，无法判定，跳过

            String bodyText = parts[0].trim();
            String headText = parts[1].trim();

            // 恒假自比较 → 整条删除（body 或 head 任一侧含恒假原子即整条死）
            if (containsAlwaysFalseBuiltin(bodyText) || containsAlwaysFalseBuiltin(headText)) {
                it.remove();
                removed++;
                log.info("[SWRL清理] 删除恒假死规则「{}」", ruleName);
                continue;
            }

            // 恒真自比较 → 剥离该原子
            String cleanedBody = stripAlwaysTrueAtoms(bodyText);
            String cleanedHead = stripAlwaysTrueAtoms(headText);
            if (!cleanedBody.equals(bodyText) || !cleanedHead.equals(headText)) {
                if (cleanedBody.isBlank() || cleanedHead.isBlank()) {
                    it.remove();
                    removed++;
                    log.info("[SWRL清理] 剥离恒真原子后规则「{}」为空，删除", ruleName);
                } else {
                    rule.put("swrlRule", cleanedBody + " -> " + cleanedHead);
                    log.info("[SWRL清理] 剥离恒真自比较原子: 「{}」", ruleName);
                }
            }
        }
        return removed;
    }

    /**
     * ★ P1+P2：SWRL 规则结构校验 + 降级强制执行。
     *
     * <p>检测 LLM 输出的 SWRL 表达式里 SWRL 语义无法表达、或结构损坏的模式，
     * 命中则把该条规则降级（swrlRule 置空、保留中文 description），走「降级规则」通道
     * （业务规则记录仍在、推理不触发），避免生成一个永远 0 触发/解析失败的坏 swrl:Imp。</p>
     *
     * <p>检测项：</p>
     * <ul>
     *   <li>单条 swrlRule 含多条规则（换行 + 多个箭头）—— 无法作为单个 swrl:Imp；</li>
     *   <li>否定（not/¬）—— SWRL 语义不表达否定；</li>
     *   <li>无箭头 / body 或 head 为空 —— 无法生成原子；</li>
     *   <li>head 含 swrlb:/swrl: 内置函数 —— 违反 DL-safe；</li>
     *   <li>对象属性自环 pred(?v,?v) —— 「无环」伪实现。</li>
     * </ul>
     *
     * @return 被降级规则的告警列表（每条描述规则名与降级原因），无降级时为空列表
     */
    @SuppressWarnings("unchecked")
    private List<String> sanitizeSwrlRuleStructure(Map<String, Object> data) {
        List<String> warnings = new java.util.ArrayList<>();
        List<Map<String, Object>> rules = (List<Map<String, Object>>) data.get("rules");
        if (rules == null || rules.isEmpty()) return warnings;

        java.util.Set<String> objPropBareNames = collectPropBareNamesFromData(data, "objectProperties");

        for (int i = 0; i < rules.size(); i++) {
            Map<String, Object> rule = rules.get(i);
            Object swrlObj = rule.get("swrlRule");
            if (swrlObj == null) continue;
            String swrlRule = swrlObj.toString();
            if (swrlRule.isBlank()) continue;
            // 用实际列表位置 i+1 作回退命名，避免拆分插入克隆后 idx 计数与位置错位
            String ruleName = ruleNameOf(rule, i + 1);

            // 多规则（换行多箭头）→ 拆分为多条规则而非降级：if-else 语义本就需多条 SWRL 规则承载，
            // 与前端 LogicRulesView.handleSave 的逐条入库、RuleController 的 needs_split 判定保持一致。
            if (isMultiRuleText(swrlRule)) {
                java.util.List<String> lines = splitSwrlLines(swrlRule);
                if (lines.size() > 1) {
                    // 逐行判定：保留可执行行，降级不可表达行（否定等）
                    java.util.List<String> kept = new java.util.ArrayList<>();
                    for (String line : lines) {
                        String lineReason = swrlDegradeReason(line, objPropBareNames);
                        if (lineReason == null) kept.add(line);
                        else warnings.add("规则「" + ruleName + "」拆出的子规则已降级: " + lineReason);
                    }
                    if (kept.isEmpty()) {
                        rule.put("swrlRule", "");
                        continue;
                    }
                    rule.put("swrlRule", kept.get(0));
                    for (int k = 1; k < kept.size(); k++) {
                        Map<String, Object> clone = new java.util.LinkedHashMap<>(rule);
                        clone.put("swrlRule", kept.get(k));
                        clone.put("name", ruleName + " (" + (k + 1) + ")");
                        clone.remove("iri"); // 拆出的子规则不沿用原 IRI，交由 generateSwrlImp 自动编号
                        rules.add(i + k, clone);
                    }
                    i += kept.size() - 1;
                    warnings.add("规则「" + ruleName + "」已拆分为 " + kept.size() + " 条(if-else 多规则)");
                    log.info("[SWRL拆分] 规则「{}」拆分为 {} 条", ruleName, kept.size());
                    continue;
                }
                // 单行链式箭头(A->B->C)等无法按行拆分的多箭头 → 交给下方 swrlDegradeReason 统一降级
            }

            String reason = swrlDegradeReason(swrlRule, objPropBareNames);
            if (reason != null) {
                rule.put("swrlRule", "");
                String desc = rule.get("description") != null ? rule.get("description").toString() : "";
                warnings.add("规则「" + ruleName + "」已降级(swrlRule 置空,保留说明): " + reason
                        + (desc.isBlank() ? "" : " —— " + (desc.length() <= 60 ? desc : desc.substring(0, 60) + "…")));
                log.info("[SWRL降级] 规则「{}」: {}", ruleName, reason);
            }
        }
        return warnings;
    }

    /** 单条（已按行拆分后）SWRL 表达式的降级原因，合法返回 null；链式箭头/否定/无箭头/head 内置函数/自环均降级 */
    private String swrlDegradeReason(String swrl, java.util.Set<String> objPropBareNames) {
        if (isMultiRuleText(swrl)) return "含链式/多箭头(无法按行拆分)";
        if (containsNegation(swrl)) return "含否定(not/¬)，SWRL 不可表达";
        String[] parts = swrl.split("->|→|=>");
        if (parts.length < 2) return "无规则箭头(->)，无法拆分 body/head";
        String bodyText = parts[0].trim();
        String headText = parts[1].trim();
        if (bodyText.isEmpty() || headText.isEmpty()) return "body 或 head 为空";
        if (containsBuiltinInHead(headText)) return "head 含 swrlb:/swrl: 内置函数(DL-safe 违规)";
        // 只判 head 自环：body 里的 pred(?v,?v) 是「成环检测」的合法写法（配合传递性），
        // 而 head 里的 pred(?v,?v) 才是「无环」伪实现（凭空推断自环，无法真正约束无环）。
        if (containsSelfLoopOnObjectProp(headText, objPropBareNames)) return "对象属性自环(无环伪实现)";
        // 聚合自引用退化（sum/count/avg/... 结果写回被聚合的属性自身 → 恒等/自身值而非真正聚合）
        String selfRef = SwrlSyntaxValidator.detectSelfReferencingAggregate(swrl);
        if (selfRef != null) return selfRef;
        // head 引入 body 未绑定变量（违反 SWRL 安全性条件）→ 恒 0 产出，降级并提示
        String unboundHead = SwrlSyntaxValidator.detectUnboundHeadVariable(swrl);
        if (unboundHead != null) return unboundHead;
        // 聚合内置的被聚合值变量未在 body 绑定（如 avg(?avg, ?score) 漏写 hasScore(?s, ?score)）→ 聚合 0 命中，降级并提示
        String unboundAgg = SwrlSyntaxValidator.detectUnboundAggregateValue(swrl);
        if (unboundAgg != null) return unboundAgg;
        // count 结果与 0 比较（count 恒 ≥ 1，与 0 比较恒 0 命中）→ 降级并提示
        String countZero = SwrlSyntaxValidator.detectCountZeroMatch(swrl);
        if (countZero != null) return countZero;
        // 聚合结果变量在 body 里被比较（聚合结果只在 head 绑定，body 占位恒 0 命中）→ 降级并提示
        String aggCompared = SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl);
        if (aggCompared != null) return aggCompared;
        return null;
    }

    /** 把多行 SWRL 文本按行拆成单条规则（每行须含箭头），与 RuleController.splitSwrlRules / 前端 splitSwrlRules 对齐 */
    private java.util.List<String> splitSwrlLines(String swrl) {
        java.util.List<String> lines = new java.util.ArrayList<>();
        for (String raw : swrl.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("```") || line.startsWith("#")) continue;
            if (line.contains("->") || line.contains("→") || line.contains("=>")) lines.add(line);
        }
        return lines;
    }

    /** 单条 swrlRule 内是否含多条规则（出现多个箭头，无论是否换行，如 A -> B -> C 链式箭头或换行多规则） */
    private boolean isMultiRuleText(String swrlRule) {
        return swrlRule.split("->|→|=>", -1).length - 1 > 1;
    }

    /** 文本中是否含否定（¬ 或独立的 not，排除 swrlb:notEqual 等 builtin 前缀） */
    private boolean containsNegation(String text) {
        if (text.contains("¬")) return true;
        return java.util.regex.Pattern.compile("\\bnot\\b\\s*[?(]", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(text).find();
    }

    /** head 半部是否含 swrlb:/swrl: 内置函数（DL-safe 违规，builtin 只能在 body） */
    private boolean containsBuiltinInHead(String headText) {
        for (String atom : parseSwrlAtoms(headText)) {
            String[] pa = splitPredicateArgs(atom);
            if (pa != null && (pa[0].startsWith("swrlb:") || pa[0].startsWith("swrl:") || pa[0].startsWith("swrlx:"))) return true;
        }
        return false;
    }

    /** 文本中是否含「对象属性自环」pred(?v,?v)（无环约束的伪实现） */
    private boolean containsSelfLoopOnObjectProp(String text, java.util.Set<String> objPropBareNames) {
        if (objPropBareNames == null || objPropBareNames.isEmpty()) return false;
        for (String atom : parseSwrlAtoms(text)) {
            String[] pa = splitPredicateArgs(atom);
            if (pa == null) continue;
            String bare = bareIriName(pa[0]);
            if (bare.isEmpty() || !objPropBareNames.contains(bare)) continue;
            String[] args = pa[1].split("\\s*,\\s*");
            if (args.length >= 2) {
                String a0 = varNameOf(args[0]);
                String a1 = varNameOf(args[1]);
                if (a0 != null && a0.equals(a1)) return true;
            }
        }
        return false;
    }

    /** 规则名（用于日志/告警），与 validateSwrlDomainConsistency 提取逻辑一致 */
    private String ruleNameOf(Map<String, Object> rule, int idx) {
        if (rule.get("name") != null && !rule.get("name").toString().isBlank()) {
            return rule.get("name").toString();
        }
        if (rule.get("label") != null && !rule.get("label").toString().isBlank()) {
            return rule.get("label").toString();
        }
        if (rule.get("iri") != null && !rule.get("iri").toString().isBlank()) {
            return rule.get("iri").toString();
        }
        return "Rule" + idx;
    }

    /** 文本中是否含「恒假自比较」builtin（同变量自比较必然为假） */
    private boolean containsAlwaysFalseBuiltin(String text) {
        for (String atom : parseSwrlAtoms(text)) {
            String[] pa = splitPredicateArgs(atom);
            if (pa != null
                    && java.util.Set.of("swrlb:notEqual", "swrlb:lessThan", "swrlb:greaterThan").contains(pa[0])
                    && isSelfComparison(pa[1])) {
                return true;
            }
        }
        return false;
    }

    /** 剥离文本中的「恒真自比较」builtin 原子（同变量自比较必然为真，可省略） */
    private String stripAlwaysTrueAtoms(String text) {
        java.util.List<String> kept = new java.util.ArrayList<>();
        boolean changed = false;
        for (String atom : parseSwrlAtoms(text)) {
            String[] pa = splitPredicateArgs(atom);
            if (pa != null
                    && java.util.Set.of("swrlb:equal", "swrlb:lessThanOrEqual", "swrlb:greaterThanOrEqual").contains(pa[0])
                    && isSelfComparison(pa[1])) {
                changed = true; // 恒真自比较，丢弃
                continue;
            }
            kept.add(atom);
        }
        if (!changed) return text;
        return String.join(" ^ ", kept);
    }

    /** 判断 builtin 参数串是否为同变量自比较（前两个参数都是变量且同名） */
    private boolean isSelfComparison(String argsStr) {
        String[] args = argsStr.split("\\s*,\\s*");
        if (args.length < 2) return false;
        String a0 = varNameOf(args[0]);
        String a1 = varNameOf(args[1]);
        return a0 != null && a0.equals(a1);
    }

    /**
     * TTL 层兜底：删除「含恒假自比较 builtin」的整条 swrl:Imp 死规则（及其 atom 节点）。
     * 用于「LLM 原始 TTL 直接落库」等 JSON rules 清理不到的存量/外部 TTL 路径。
     *
     * <p>判定：swrl:builtin 为 swrlb:notEqual/lessThan/greaterThan，且 swrl:arguments 的
     * 前两个参数为同一个 var（如 var:x var:x）——同变量自比较必然为假，规则永不触发。</p>
     * <p>恒真自比较（swrlb:equal(?x,?x)）在此不处理：其不致死、只是冗余，源头已由
     * sanitizeSwrlDeadRules 剥离；此处只清理致命的恒假死规则，避免过度复杂。</p>
     *
     * @param ttl TTL 文本
     * @return 清理后的 TTL（无恒假死规则时原样返回）
     */
    private String sanitizeSwrlDeadRulesInTtl(String ttl) {
        if (ttl == null || ttl.isBlank()) return ttl;

        String[] lines = ttl.split("\n", -1);
        java.util.regex.Pattern impStart = java.util.regex.Pattern.compile("^(\\S+)\\s+a\\s+swrl:Imp\\s*[;.]");
        java.util.regex.Pattern atomStart = java.util.regex.Pattern.compile(
                "^(\\S+)\\s+a\\s+swrl:(?:BuiltinAtom|ClassAtom|DatavaluedPropertyAtom|IndividualPropertyAtom)\\s*[;.]");
        java.util.regex.Pattern listPat = java.util.regex.Pattern.compile("swrl:(?:body|head)\\s*\\(([^)]*)\\)");
        java.util.regex.Pattern builtinPat = java.util.regex.Pattern.compile("swrl:builtin\\s+(swrlb:\\w+)");
        java.util.regex.Pattern argsPat = java.util.regex.Pattern.compile("swrl:arguments\\s*\\(([^)]*)\\)");

        // 1. 收集所有 atom 块的 builtin 与 arguments（atomIRI -> [builtin, argsStr]）
        java.util.Map<String, String[]> atomBuiltin = new java.util.LinkedHashMap<>();
        for (int i = 0; i < lines.length; i++) {
            java.util.regex.Matcher am = atomStart.matcher(lines[i].trim());
            if (!am.find()) continue;
            String atomIri = am.group(1);
            String block = readTtlBlockUntilDot(lines, i);
            java.util.regex.Matcher bm = builtinPat.matcher(block);
            String builtin = bm.find() ? bm.group(1) : null;
            java.util.regex.Matcher gm = argsPat.matcher(block);
            String args = gm.find() ? gm.group(1) : null;
            atomBuiltin.put(atomIri, new String[]{ builtin, args });
        }

        // 2. 收集所有 swrl:Imp 块，建立「规则 -> atomIRI 集合」与行范围
        java.util.List<int[]> impSpans = new java.util.ArrayList<>(); // [start, endInclusive]
        java.util.List<java.util.Set<String>> impAtomIris = new java.util.ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            java.util.regex.Matcher im = impStart.matcher(lines[i].trim());
            if (!im.find()) continue;
            String block = readTtlBlockUntilDot(lines, i);
            int endLine = i;
            for (int j = i; j < lines.length; j++) {
                if (lines[j].trim().endsWith(".")) { endLine = j; break; }
            }
            // 连同紧邻前一行 "### 规则名" 注释头一起纳入（删除时不残留孤立注释）
            int startLine = (i > 0 && lines[i - 1].trim().startsWith("###")) ? i - 1 : i;
            java.util.Set<String> atomIris = new java.util.LinkedHashSet<>();
            java.util.regex.Matcher lm = listPat.matcher(block);
            while (lm.find()) {
                for (String tok : lm.group(1).trim().split("\\s+")) {
                    String t = tok.trim();
                    if (!t.isEmpty() && !t.equals("rdf:nil")) atomIris.add(t);
                }
            }
            impSpans.add(new int[]{ startLine, endLine });
            impAtomIris.add(atomIris);
        }

        // 3. 判定恒假死规则
        java.util.Set<Integer> deadRuleIdx = new java.util.LinkedHashSet<>();
        for (int r = 0; r < impSpans.size(); r++) {
            for (String atomIri : impAtomIris.get(r)) {
                String[] info = atomBuiltin.get(atomIri);
                if (info == null || info[0] == null || info[1] == null) continue;
                if (java.util.Set.of("swrlb:notEqual", "swrlb:lessThan", "swrlb:greaterThan").contains(info[0])
                        && isSameVarSelfComparisonTtl(info[1])) {
                    deadRuleIdx.add(r);
                    break;
                }
            }
        }
        if (deadRuleIdx.isEmpty()) return ttl;

        // 4. 收集要删除的行：死规则的 swrl:Imp 块（含 ### 头）+ 其所有 atom 块
        java.util.Set<String> deadAtomIris = new java.util.LinkedHashSet<>();
        for (int r : deadRuleIdx) deadAtomIris.addAll(impAtomIris.get(r));

        java.util.Set<Integer> skip = new java.util.LinkedHashSet<>();
        for (int r : deadRuleIdx) {
            int[] span = impSpans.get(r);
            for (int k = span[0]; k <= span[1]; k++) skip.add(k);
        }
        for (int i = 0; i < lines.length; i++) {
            java.util.regex.Matcher am = atomStart.matcher(lines[i].trim());
            if (am.find() && deadAtomIris.contains(am.group(1))) {
                for (int j = i; j < lines.length; j++) {
                    skip.add(j);
                    if (lines[j].trim().endsWith(".")) break;
                }
            }
        }

        // 5. 重建 TTL（跳过被删行）
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (skip.contains(i)) continue;
            out.append(lines[i]).append("\n");
        }
        log.info("[SWRL清理] TTL层删除 {} 条恒假死规则(swrl:Imp)", deadRuleIdx.size());
        return out.toString();
    }

    /** 读取从 lines[startLine] 起、到第一个以 "." 结尾行的块文本（含换行） */
    private String readTtlBlockUntilDot(String[] lines, int startLine) {
        StringBuilder sb = new StringBuilder();
        for (int j = startLine; j < lines.length; j++) {
            sb.append(lines[j]).append("\n");
            if (lines[j].trim().endsWith(".")) break;
        }
        return sb.toString();
    }

    /** 判断 TTL swrl:arguments（空格分隔，如 "var:x var:x"）前两个参数是否同变量 */
    private boolean isSameVarSelfComparisonTtl(String argsStr) {
        String[] args = argsStr.trim().split("\\s+");
        if (args.length < 2) return false;
        String a0 = args[0].trim();
        String a1 = args[1].trim();
        if (a0.startsWith("var:")) a0 = a0.substring(4);
        if (a1.startsWith("var:")) a1 = a1.substring(4);
        return a0.equals(a1);
    }

    /**
     * ★ 修复「保存时 SWRL 规则为空桩 → 推理 0 推断」：在 JSON 重建 TTL 之前，
     *    用 LLM 原始 TTL 中提取的 SWRL 表达式（llmSwrlByIri）回填 JSON rules 的空 swrlRule 桩。
     *    这样 generateTtlFromExtraction 生成的是完整 SWRL 原子而非 rdf:nil 空桩，
     *    保存时 Jena/Pellet 才能实例化规则并产生推断。
     *
     * <p>匹配规则与下方「SWRL补全(saveVer)」一致：JSON rule.iri（如 Rule_5）精确匹配
     * llmSwrlByIri 键，或前缀匹配（Rule_5_001 → Rule_5）。只回填 swrlRule 为空的规则桩，
     * 不覆盖已有表达式。</p>
     */
    @SuppressWarnings("unchecked")
    private void populateRulesFromLlmSwrl(Map<String, Object> data, java.util.Map<String, String> llmSwrlByIri) {
        if (llmSwrlByIri == null || llmSwrlByIri.isEmpty()) return;
        List<Map<String, Object>> rules = (List<Map<String, Object>>) data.get("rules");
        if (rules == null || rules.isEmpty()) return;
        int filled = 0;
        for (Map<String, Object> rule : rules) {
            String swrl = rule.get("swrlRule") != null ? rule.get("swrlRule").toString() : "";
            if (!swrl.isBlank()) continue; // 已有表达式，跳过
            String iri = rule.get("iri") != null ? rule.get("iri").toString().replaceFirst("^:", "") : "";
            if (iri.isBlank()) continue;
            String matched = llmSwrlByIri.get(iri); // 精确匹配
            if (matched == null) {
                // 前缀匹配：LLM TTL 中 :Rule_5_001 对应 JSON 的 :Rule_5
                for (java.util.Map.Entry<String, String> e : llmSwrlByIri.entrySet()) {
                    if (e.getKey().startsWith(iri + "_")) { matched = e.getValue(); break; }
                }
            }
            if (matched != null && !matched.isBlank()) {
                rule.put("swrlRule", matched);
                filled++;
                log.info("SWRL回填(saveVer): {} <- {}", iri, matched.substring(0, Math.min(60, matched.length())));
            }
        }
        if (filled > 0) {
            log.info("SWRL回填(saveVer): 共回填 {} 条规则的 SWRL 表达式", filled);
        }
    }

    /**
     * ★ 修复「head 结论写成未绑定变量 → 0 推断」：SWRL 规则 head 的 argument2 若是一个
     * 未在 body 中绑定的变量（如 `suspectedOf(?c, ?lf)`，`?lf` 是 LLM 用缩写表示的结论标签
     * 却忘了写成语义字面量），则该变量无法实例化、违反 DL-safe，规则永不触发。
     *
     * <p>此方法把这类「未绑定结论变量」就地替换为「规则中文名」字面量（如 `suspectedOf(?c,
     * "剩余电流异常漏电故障")`），随后交给 reconcileObjectPropertyMisuse 把对象属性降级为
     * 数据属性，从而让 forward-chaining 能物化出具体结论三元组。只处理裸小写属性原子，
     * 跳过 ClassAtom 与 swrlb:* builtin。</p>
     */
    @SuppressWarnings("unchecked")
    private int normalizeSwrlHeadConclusions(Map<String, Object> data) {
        List<Map<String, Object>> rules = (List<Map<String, Object>>) data.get("rules");
        if (rules == null || rules.isEmpty()) return 0;
        int fixed = 0;
        int idx = 0;
        for (Map<String, Object> rule : rules) {
            idx++;
            String swrl = rule.get("swrlRule") != null ? rule.get("swrlRule").toString() : "";
            if (swrl.isBlank()) continue;
            String[] parts = swrl.split("->|→|=>");
            if (parts.length < 2) continue;
            String bodyText = parts[0].trim();
            String headText = parts[1].trim();

            // 收集 body 中出现的所有变量（含 builtin 参数），作为「已绑定」集合
            java.util.Set<String> bodyVars = collectAtomVars(bodyText);

            java.util.List<String> headAtoms = parseSwrlAtoms(headText);
            java.util.List<String> newHead = new java.util.ArrayList<>();
            boolean changed = false;
            for (String atom : headAtoms) {
                String[] pa = splitPredicateArgs(atom);
                if (pa == null) { newHead.add(atom); continue; }
                String pred = pa[0];
                String barePred = bareIriName(pred);
                // 只处理裸属性（小写开头、无冒号前缀），跳过 ClassAtom 与 swrlb:* builtin
                if (barePred.isEmpty() || Character.isUpperCase(barePred.codePointAt(0)) || pred.indexOf(':') > 0) {
                    newHead.add(atom);
                    continue;
                }
                String[] args = pa[1].split("\\s*,\\s*");
                if (args.length < 2) { newHead.add(atom); continue; }
                String a2 = varNameOf(args[1]);
                if (a2 == null || bodyVars.contains(a2)) { newHead.add(atom); continue; }

                // 结论变量未绑定 → 用规则中文名作为字面量结论
                String label = ruleNameOf(rule, idx);
                java.util.List<String> newArgs = new java.util.ArrayList<>();
                newArgs.add(args[0]);
                newArgs.add("\"" + label.replace("\"", "\\\"") + "\"");
                for (int i = 2; i < args.length; i++) newArgs.add(args[i]);
                newHead.add(pred + "(" + String.join(", ", newArgs) + ")");
                changed = true;
            }
            if (changed) {
                rule.put("swrlRule", bodyText + " -> " + String.join(" ^ ", newHead));
                fixed++;
                log.info("[SWRL结论归一] 规则「{}」head 未绑定结论变量已转字面量: {}",
                        ruleNameOf(rule, idx), rule.get("swrlRule"));
            }
        }
        return fixed;
    }

    /**
     * 后端兜底：检测「对象属性被 SWRL 规则当数据属性用（argument2 是字面量）」的语义错配，
     * 自动把该属性的本体声明从 owl:ObjectProperty 降级为 owl:DatatypeProperty。
     *
     * <p>根因：LLM 两个生成阶段对同一属性名理解不一致——本体抽取阶段把它定义成对象属性
     * （如 :suspectedOf domain=:AnomalyEvent range=:AnomalyEvent），规则生成阶段却把它当
     * 「给对象打结论标签」的数据属性用（DatavaluedPropertyAtom + 字符串字面量）。纯 prompt
     * 无法根治（规则结论天然是字符串，与对象属性「连个体」存在结构性矛盾），故后端在此兜底：
     * 凡规则中某对象属性被 DatavaluedPropertyAtom 连字面量使用，即视为误用，把其声明降级为
     * 数据属性（range→xsd:string，domain 放宽覆盖规则主语类）。</p>
     *
     * @param data 提取结果 JSON（含 classes/objectProperties/dataProperties/rules），会被就地修改
     * @return 是否有任何对象属性被降级
     */
    @SuppressWarnings("unchecked")
    private boolean reconcileObjectPropertyMisuse(Map<String, Object> data) {
        List<Map<String, String>> objProps = (List<Map<String, String>>) data.get("objectProperties");
        List<Map<String, String>> dataProps = (List<Map<String, String>>) data.get("dataProperties");
        List<Map<String, Object>> rules = (List<Map<String, Object>>) data.get("rules");
        if (objProps == null || objProps.isEmpty() || rules == null || rules.isEmpty()) return false;
        if (dataProps == null) {
            dataProps = new java.util.ArrayList<>();
            data.put("dataProperties", dataProps);
        }

        // 1. 对象属性 IRI 裸名集合
        java.util.Set<String> objPropIris = new java.util.LinkedHashSet<>();
        for (Map<String, String> op : objProps) {
            String iri = bareIriName(safeString(((java.util.Map<?, ?>) op).get("iri")));
            if (!iri.isBlank()) objPropIris.add(iri);
        }
        if (objPropIris.isEmpty()) return false;

        // 2. 已知类集合（用于绑定 body ClassAtom → 变量类型）
        java.util.Set<String> knownClasses = new java.util.LinkedHashSet<>();
        List<Map<String, String>> classes = (List<Map<String, String>>) data.get("classes");
        if (classes != null) {
            for (Map<String, String> c : classes) {
                String n = bareIriName(safeString(((java.util.Map<?, ?>) c).get("iri")));
                if (!n.isBlank()) knownClasses.add(n);
            }
        }

        // 3. 逐规则收集「对象属性被当数据属性用」的 属性裸名 → 主语变量类型集合
        java.util.Map<String, java.util.Set<String>> misused = new java.util.LinkedHashMap<>();
        for (Map<String, Object> rule : rules) {
            String swrlRule = rule.get("swrlRule") != null ? rule.get("swrlRule").toString() : "";
            if (swrlRule.isBlank()) continue;
            String[] parts = swrlRule.split("->|→|=>");
            String bodyText = parts.length > 0 ? parts[0].trim() : "";

            // body ClassAtom → varTypes（与 validateSwrlDomainConsistency 绑定逻辑一致）
            java.util.Map<String, java.util.Set<String>> varTypes = new java.util.LinkedHashMap<>();
            for (String atom : parseSwrlAtoms(bodyText)) {
                String[] pa = splitPredicateArgs(atom);
                if (pa == null) continue;
                String pred = bareIriName(pa[0]);
                if (knownClasses.contains(pred) && !pa[1].isBlank()) {
                    String var = varNameOf(pa[1].split("\\s*,\\s*")[0]);
                    if (var != null) {
                        varTypes.computeIfAbsent(var, k -> new java.util.LinkedHashSet<>()).add(pred);
                    }
                }
            }

            // 检查 body + head 中每个属性原子
            for (String side : parts) {
                for (String atom : parseSwrlAtoms(side)) {
                    String[] pa = splitPredicateArgs(atom);
                    if (pa == null) continue;
                    String pred = bareIriName(pa[0]);
                    if (!objPropIris.contains(pred)) continue;
                    String[] args = pa[1].split("\\s*,\\s*");
                    if (args.length < 2) continue;
                    if (varNameOf(args[1]) != null) continue; // argument2 是变量 → 正常对象属性用法
                    // argument2 是字面量 → 对象属性被误用为数据属性
                    String var = varNameOf(args[0]);
                    java.util.Set<String> bound = varTypes.get(var);
                    java.util.Set<String> types = misused.computeIfAbsent(pred, k -> new java.util.LinkedHashSet<>());
                    if (bound != null) types.addAll(bound);
                }
            }
        }
        if (misused.isEmpty()) return false;

        // 4. 降级：对象属性 → 数据属性（range→xsd:string，domain 放宽覆盖规则主语类）
        boolean changed = false;
        for (java.util.Map.Entry<String, java.util.Set<String>> e : misused.entrySet()) {
            String pred = e.getKey();
            java.util.Set<String> subjectTypes = e.getValue();

            // 找出该 IRI 的所有对象属性条目
            java.util.List<Map<String, String>> toMove = new java.util.ArrayList<>();
            for (Map<String, String> op : objProps) {
                if (pred.equals(bareIriName(safeString(((java.util.Map<?, ?>) op).get("iri"))))) {
                    toMove.add(op);
                }
            }
            if (toMove.isEmpty()) continue;

            // 收集原 domain 裸类名
            java.util.Set<String> originalDomain = new java.util.LinkedHashSet<>();
            for (Map<String, String> op : toMove) {
                addDomainClasses(originalDomain, safeString(((java.util.Map<?, ?>) op).get("domain")));
            }
            java.util.Set<String> finalDomain = new java.util.LinkedHashSet<>(originalDomain);
            finalDomain.addAll(subjectTypes);

            // 从对象属性列表移除
            objProps.removeAll(toMove);

            // 迁移为数据属性（第一条保留 label/description，range→xsd:string）
            Map<String, String> first = toMove.get(0);
            for (Map<String, String> op : toMove) {
                Map<String, String> dp = new java.util.LinkedHashMap<>(op);
                dp.put("range", "xsd:string");
                dataProps.add(dp);
            }
            // 规则主语类若不在原 domain，追加额外 domain 条目（generateTtlFromExtraction 按 IRI 分组自动 union）
            for (String subjectType : subjectTypes) {
                if (!originalDomain.contains(subjectType)) {
                    Map<String, String> dp = new java.util.LinkedHashMap<>(first);
                    dp.put("domain", ":" + subjectType);
                    dp.put("range", "xsd:string");
                    dataProps.add(dp);
                }
            }
            log.warn("[对象属性降级] 属性 :{} 被 SWRL 规则当数据属性(argument2=字面量)使用，已降级为 DatatypeProperty，domain 放宽为 {}，range→xsd:string",
                    pred, finalDomain);
            changed = true;
        }
        return changed;
    }

    /**
     * 逐类属性完整性告警（落库前，不阻断保存）。
     *
     * <p>LLM 在输出较长时倾向「同类字段只声明一次、domain 只给主类」，这会让其余类
     * 在类详情页显示为「无数据属性」，并让引用这些属性的 SWRL 规则报 domain 不匹配
     * （例如台区小时线损/日线损的 inputEnergy/outputEnergy 只在台区15分钟线损上声明域）。
     * 这里只做可观测性告警，真正修复靠提示词强制逐类输出 + 后端列名补全。</p>
     */
    @SuppressWarnings("unchecked")
    private void warnClassesWithoutProperties(Map<String, Object> data) {
        try {
            List<Map<String, String>> classes = (List<Map<String, String>>) data.get("classes");
            if (classes == null || classes.isEmpty()) return;
            java.util.Set<String> withDataProps = new java.util.HashSet<>();
            java.util.Set<String> withObjProps = new java.util.HashSet<>();
            List<Map<String, String>> dps = (List<Map<String, String>>) data.get("dataProperties");
            if (dps != null) {
                for (Map<String, String> dp : dps) {
                    String d = bareIriName(safeString(((java.util.Map<?, ?>) dp).get("domain")));
                    if (!d.isBlank()) withDataProps.add(d);
                }
            }
            List<Map<String, String>> ops = (List<Map<String, String>>) data.get("objectProperties");
            if (ops != null) {
                for (Map<String, String> op : ops) {
                    String d = bareIriName(safeString(((java.util.Map<?, ?>) op).get("domain")));
                    String r = bareIriName(safeString(((java.util.Map<?, ?>) op).get("range")));
                    if (!d.isBlank()) withObjProps.add(d);
                    if (!r.isBlank()) withObjProps.add(r);
                }
            }
            List<String> noData = new java.util.ArrayList<>();
            List<String> noObj = new java.util.ArrayList<>();
            for (Map<String, String> cls : classes) {
                String n = bareIriName(safeString(((java.util.Map<?, ?>) cls).get("iri")));
                if (n.isBlank()) continue;
                String label = safeString(((java.util.Map<?, ?>) cls).get("label"));
                String tag = ":" + n + "(" + (label == null ? "" : label) + ")";
                if (!withDataProps.contains(n)) noData.add(tag);
                if (!withObjProps.contains(n)) noObj.add(tag);
            }
            if (!noData.isEmpty()) {
                log.warn("[类属性完整性] {} 个类没有任何数据属性（实例化将无列可映射）: {}",
                        noData.size(), noData);
            }
            if (!noObj.isEmpty()) {
                log.warn("[类属性完整性] {} 个类没有任何对象属性（图谱孤立节点）: {}",
                        noObj.size(), noObj);
            }
        } catch (Exception e) {
            log.debug("[类属性完整性] 统计失败: {}", e.getMessage());
        }
    }

    /** 解析「同义后缀组」配置：分号分隔组、组内逗号分隔（如 "编号,编码;名称,名字"）。空/空白返回空列表。 */
    private static java.util.List<java.util.List<String>> parseLabelSynonymGroups(String raw) {
        java.util.List<java.util.List<String>> groups = new java.util.ArrayList<>();
        if (raw == null || raw.isBlank()) return groups;
        for (String g : raw.split(";")) {
            java.util.List<String> tokens = new java.util.ArrayList<>();
            for (String t : g.split(",")) {
                String token = t.trim();
                if (!token.isEmpty()) tokens.add(token);
            }
            if (tokens.size() >= 2) groups.add(tokens);
        }
        return groups;
    }

    /** 解析「冗余限定后缀」配置（逗号分隔，如 "全称"）。空/空白返回空列表。 */
    private static java.util.List<String> parseLabelRedundantSuffixes(String raw) {
        java.util.List<String> suffixes = new java.util.ArrayList<>();
        if (raw == null || raw.isBlank()) return suffixes;
        for (String s : raw.split(",")) {
            String token = s.trim();
            if (!token.isEmpty()) suffixes.add(token);
        }
        return suffixes;
    }

    /**
     * 按 rdfs:label 合并重复的数据属性（MD 概念层 ↔ 表结构列层同字段）。
     *
     * <p>典型场景：MD 写「台区编号（transformer_area_code）」、表结构列是 {@code station_code}，
     * 两个来源各生成一条 dataProperty；列层自动补全还会按「表名+列名」再生成
     * {@code :masterMeter96ptDataDataTime}。这里以**概念层属性为 canonical**，其余条目：
     * ① domain 并入 canonical（追加同 IRI 条目，TTL 生成时合并为 owl:unionOf）；
     * ② range 取更具体的类型；
     * ③ 列名标记 {@code [DB列: ...]} 回填到 canonical 的 description（保留实例化映射能力）；
     * ④ 改写 rules[].swrlRule / shaclConstraints[].path / individuals[].dataProperties / axioms 的 IRI 引用；
     * ⑤ 从数组里删除。</p>
     *
     * <p>仅合并 label 长度 ≥3 的字段：`名称/编号/状态/备注` 这类通用短标签可能属于不同业务字段，
     * 全局合并会把它们错误地并成一个属性。</p>
     *
     * @return 被合并（删除）的条目数
     */
    @SuppressWarnings("unchecked")
    private int mergeDuplicateDataPropertyLabels(Map<String, Object> result) {
        if (result == null) return 0;
        List<Map<String, Object>> dps = (List<Map<String, Object>>) result.get("dataProperties");
        if (dps == null || dps.size() < 2) return 0;

        List<Map<String, Object>> rules = (List<Map<String, Object>>) result.get("rules");
        List<Map<String, Object>> shacl = (List<Map<String, Object>>) result.get("shaclConstraints");
        StringBuilder refs = new StringBuilder();
        if (rules != null) {
            for (Map<String, Object> r : rules) {
                Object s = r.get("swrlRule");
                if (s != null) refs.append(s).append('\n');
            }
        }
        if (shacl != null) {
            for (Map<String, Object> c : shacl) {
                Object p = c.get("path");
                if (p != null) refs.append(p).append('\n');
            }
        }
        Object axiomsForRefs = result.get("axioms");
        if (axiomsForRefs instanceof java.util.List<?>) {
            for (Object a : (java.util.List<?>) axiomsForRefs) {
                if (a != null) refs.append(a).append('\n');
            }
        }

        // 按 label 分组：先剥冗余限定后缀（如「台区名称全称」→「台区名称」），再归一化同义后缀
        //（如「台区编码」→「台区编号」），最后精确匹配。同义后缀组/冗余后缀由「系统配置参数」下发
        //（ontology.merge.*，见 SystemConfigService），代码不硬编码；配置留空时退化为仅精确 label 合并。
        java.util.List<java.util.List<String>> synonymGroups = parseLabelSynonymGroups(
                systemConfigService.getString(SystemConfigService.KEY_ONTOLOGY_MERGE_LABEL_SYNONYM_GROUPS,
                        SystemConfigService.DEFAULT_ONTOLOGY_MERGE_LABEL_SYNONYM_GROUPS));
        java.util.List<String> redundantSuffixes = parseLabelRedundantSuffixes(
                systemConfigService.getString(SystemConfigService.KEY_ONTOLOGY_MERGE_LABEL_REDUNDANT_SUFFIXES,
                        SystemConfigService.DEFAULT_ONTOLOGY_MERGE_LABEL_REDUNDANT_SUFFIXES));
        java.util.function.Function<String, String> normalizeLabel = label -> {
            if (label == null) return null;
            String norm = label.trim();
            for (String suffix : redundantSuffixes) {
                if (!suffix.isEmpty() && norm.endsWith(suffix) && norm.length() > suffix.length()) {
                    norm = norm.substring(0, norm.length() - suffix.length()).trim();
                    break;
                }
            }
            for (java.util.List<String> group : synonymGroups) {
                if (group.size() < 2) continue;
                String canonical = group.get(0);
                for (int i = 1; i < group.size(); i++) {
                    String alias = group.get(i);
                    if (!alias.isEmpty() && norm.endsWith(alias) && norm.length() > alias.length()) {
                        norm = norm.substring(0, norm.length() - alias.length()) + canonical;
                        break;
                    }
                }
            }
            return norm;
        };
        java.util.Map<String, java.util.List<Map<String, Object>>> byLabel = new java.util.LinkedHashMap<>();
        for (Map<String, Object> dp : dps) {
            String label = safeString(dp.get("label"));
            if (label == null) continue;
            label = label.trim();
            if (label.length() < 3) continue; // 通用短标签不合并
            byLabel.computeIfAbsent(normalizeLabel.apply(label), k -> new java.util.ArrayList<>()).add(dp);
        }

        int merged = 0;
        java.util.Map<String, String> iriRewrite = new java.util.LinkedHashMap<>();
        java.util.List<Map<String, Object>> additions = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, java.util.List<Map<String, Object>>> e : byLabel.entrySet()) {
            java.util.List<Map<String, Object>> group = e.getValue();
            if (group.size() < 2) continue;

            // canonical：概念层（无 [DB列:]）优先 → 被规则/约束引用优先 → IRI 局部名短优先
            Map<String, Object> canonical = null;
            int bestScore = Integer.MAX_VALUE;
            for (Map<String, Object> dp : group) {
                String local = extractLocalName(safeString(dp.get("iri")));
                if (local == null || local.isBlank()) continue;
                String desc = safeString(dp.get("description"));
                boolean fromDb = desc != null && desc.contains("DB列:");
                boolean referenced = refs.indexOf(":" + local) >= 0;
                int score = (fromDb ? 100 : 0) + (referenced ? 0 : 10) + Math.min(local.length(), 60);
                if (score < bestScore) {
                    bestScore = score;
                    canonical = dp;
                }
            }
            if (canonical == null) continue;
            String canonIri = safeString(canonical.get("iri"));
            String canonLocal = extractLocalName(canonIri);
            if (canonLocal == null || canonLocal.isBlank()) continue;

            java.util.Set<String> domains = new java.util.LinkedHashSet<>();
            String canonDomain = safeString(canonical.get("domain"));
            if (canonDomain != null && !canonDomain.isBlank()) domains.add(canonDomain.trim());

            java.util.List<Map<String, Object>> toRemove = new java.util.ArrayList<>();
            for (Map<String, Object> dp : group) {
                if (dp == canonical) continue;
                String dupLocal = extractLocalName(safeString(dp.get("iri")));
                if (dupLocal == null || dupLocal.isBlank() || dupLocal.equals(canonLocal)) continue;

                String d = safeString(dp.get("domain"));
                if (d != null && !d.isBlank()) domains.add(d.trim());

                // range：canonical 是 string/空时采用更具体的类型
                String cr = safeString(canonical.get("range"));
                String dr = safeString(dp.get("range"));
                if ((cr == null || cr.isBlank() || "xsd:string".equals(cr))
                        && dr != null && !dr.isBlank() && !"xsd:string".equals(dr)) {
                    canonical.put("range", dr);
                }

                // 把列名标记回填到 canonical，供实例化 Step2 / equivalentProperty 桥接使用。
                // 概念层 canonical（无 DB列）→ 回填列层 marker；同义合并时两属性各带不同 DB列
                //（如 transformer_area_code 与 station_code 同值同义）→ 追加到 canonical，保留两列映射。
                String canonDesc = safeString(canonical.get("description"));
                String dupDesc = safeString(dp.get("description"));
                if (dupDesc != null) {
                    int idx = dupDesc.indexOf("DB列:");
                    if (idx >= 0) {
                        int end = dupDesc.indexOf(']', idx);
                        String marker = end > idx ? dupDesc.substring(idx, end + 1) : dupDesc.substring(idx);
                        if (canonDesc == null || !canonDesc.contains(marker)) {
                            canonical.put("description", (canonDesc == null ? "" : canonDesc + " ") + "[" + marker);
                        }
                    }
                }

                iriRewrite.put(dupLocal, canonLocal);
                toRemove.add(dp);
            }
            if (toRemove.isEmpty()) continue;

            // 按对象身份删除（Map.equals 会把内容相同的不同条目误删）
            for (Map<String, Object> dp : toRemove) {
                for (int i = 0; i < dps.size(); i++) {
                    if (dps.get(i) == dp) {
                        dps.remove(i);
                        break;
                    }
                }
            }
            merged += toRemove.size();

            // 多 domain：同一 IRI 追加条目，generateTtlFromExtraction 会合并为 owl:unionOf
            java.util.Set<String> covered = new java.util.LinkedHashSet<>();
            for (Map<String, Object> dp : dps) {
                if (canonIri.equals(safeString(dp.get("iri")))) {
                    String d = safeString(dp.get("domain"));
                    if (d != null && !d.isBlank()) covered.add(d.trim());
                }
            }
            for (String d : domains) {
                if (covered.contains(d)) continue;
                Map<String, Object> copy = new java.util.LinkedHashMap<>(canonical);
                copy.put("domain", d);
                additions.add(copy);
                covered.add(d);
            }
        }

        if (!iriRewrite.isEmpty()) {
            if (rules != null) {
                for (Map<String, Object> r : rules) {
                    Object s = r.get("swrlRule");
                    if (s != null) r.put("swrlRule", rewriteIriRefs(s.toString(), iriRewrite));
                }
            }
            if (shacl != null) {
                for (Map<String, Object> c : shacl) {
                    Object p = c.get("path");
                    if (p != null) c.put("path", rewriteIriRefs(p.toString(), iriRewrite));
                }
            }
            // ★ axioms 里也可能引用被合并掉的属性 IRI（如 rdfs:subPropertyOf :dataTime）
            Object axiomsRaw = result.get("axioms");
            if (axiomsRaw instanceof java.util.List<?>) {
                java.util.List<Object> rewrittenAxioms = new java.util.ArrayList<>();
                for (Object a : (java.util.List<?>) axiomsRaw) {
                    String ax = safeString(a);
                    rewrittenAxioms.add(ax == null ? a : rewriteIriRefs(ax, iriRewrite));
                }
                result.put("axioms", rewrittenAxioms);
            }
            List<Map<String, Object>> individuals = (List<Map<String, Object>>) result.get("individuals");
            if (individuals != null) {
                for (Map<String, Object> ind : individuals) {
                    Object dpv = ind.get("dataProperties");
                    if (dpv instanceof java.util.Map<?, ?>) {
                        java.util.Map<String, Object> rewritten = new java.util.LinkedHashMap<>();
                        for (java.util.Map.Entry<?, ?> me : ((java.util.Map<?, ?>) dpv).entrySet()) {
                            rewritten.put(rewriteIriRefs(safeString(me.getKey()), iriRewrite), me.getValue());
                        }
                        ind.put("dataProperties", rewritten);
                    }
                }
            }
        }
        if (!additions.isEmpty()) dps.addAll(additions);
        if (merged > 0) {
            log.info("[数据属性合并] 按 label 合并重复数据属性 {} 条，重写 {} 个 IRI 引用",
                    merged, iriRewrite.size());
        }
        return merged;
    }

    /**
     * 把文本中的属性 IRI 引用按映射重写（用于 swrlRule / shacl path / individuals 键）。
     * 用 {@code (?![\\w\\-])} 做右边界，避免 :dataTime 误匹配 :dataTimeZone 这类前缀相近的 IRI。
     */
    private String rewriteIriRefs(String text, java.util.Map<String, String> rewrite) {
        if (text == null || text.isBlank() || rewrite.isEmpty()) return text;
        String out = text;
        for (java.util.Map.Entry<String, String> e : rewrite.entrySet()) {
            // 右边界同时排除 Han 字符：中文 IRI 局部名可能彼此前缀相同（:台区 vs :台区档案）
            out = out.replaceAll(":" + java.util.regex.Pattern.quote(e.getKey()) + "(?![\\w\\-\\p{IsHan}])",
                    java.util.regex.Matcher.quoteReplacement(":" + e.getValue()));
        }
        return out;
    }

    /**
     * 将 SWRL 规则里的类/属性原子对齐到本体已有的 IRI（classes / objectProperties / dataProperties），
     * 修正「规则引用了 TTL 中不存在的类」。
     *
     * <p>自动构建的 {@code rules[].swrlRule} 由提取 LLM 与 classes 一次性产出，LLM 看不到后端事后
     * 生成的 TTL，规则里的原子名常出现三类漂移：用中文名 / rdfs:label 写原子（本体里是英文 IRI）、
     * 大小写/下划线差异、凭空编造的名字。{@link #generateAtomTriple} 只做文本展开、从不校验名字是否存在，
     * 于是 TTL 里出现只有 {@code swrl:classPredicate} 而没有任何 {@code owl:Class} 声明的悬空类
     * （TtlSyntaxFixer 还会把中文名改写成 Resource_N）；中文属性谓词更会因 ASCII 正则解析不到而被展开成
     * 空壳原子，规则与本体彻底脱节、推理永不命中。</p>
     *
     * <p>修复顺序：<b>label 精确匹配</b> → <b>归一化名匹配</b>（去大小写/下划线/连字符/空格）。
     * 类原子仍匹配不上的只告警、不猜也不新建类，避免把幻觉类写进本体。
     * 必须在 {@code generateTtlFromExtraction} 之前调用——TtlSyntaxFixer 之后中文名已被改写，
     * 可对齐信息不可逆丢失。</p>
     *
     * @param data     提取结果 JSON（含 classes / objectProperties / dataProperties / rules）
     * @param warnings 告警出口（可为 null）：规则引用了本体中不存在的类，或使用了非 IRI 的属性名
     * @return 发生原子名改写的规则条数
     */
    @SuppressWarnings("unchecked")
    private int alignSwrlAtomsToOntology(Map<String, Object> data, List<String> warnings) {
        if (data == null) return 0;
        List<Map<String, String>> classes = (List<Map<String, String>>) data.get("classes");
        List<Map<String, Object>> rules = (List<Map<String, Object>>) data.get("rules");
        if (classes == null || classes.isEmpty() || rules == null || rules.isEmpty()) return 0;

        // 1. 本体类索引：裸名 / label 精确映射 / 归一化名映射（label 或归一化名重名的键丢弃，避免错配）
        java.util.Set<String> knownBare = new java.util.LinkedHashSet<>();
        java.util.Map<String, String> labelToBare = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> normToBare = new java.util.LinkedHashMap<>();
        java.util.Set<String> ambiguousNorm = new java.util.LinkedHashSet<>();
        java.util.Set<String> ambiguousLabel = new java.util.LinkedHashSet<>();
        for (Map<String, String> cls : classes) {
            if (cls == null) continue;
            String bare = bareIriName(safeString(((java.util.Map<?, ?>) cls).get("iri")));
            if (bare.isBlank()) continue;
            knownBare.add(bare);
            String label = safeString(((java.util.Map<?, ?>) cls).get("label"));
            if (label != null && !label.isBlank() && !label.equals(bare)) {
                String prev = labelToBare.putIfAbsent(label, bare);
                if (prev != null && !prev.equals(bare)) ambiguousLabel.add(label);
                indexSwrlClassName(normToBare, ambiguousNorm, label, bare);
            }
            indexSwrlClassName(normToBare, ambiguousNorm, bare, bare);
        }
        for (String norm : ambiguousNorm) {
            normToBare.remove(norm);
        }
        for (String label : ambiguousLabel) {
            labelToBare.remove(label);
        }

        // 1b. 属性索引（对象属性 + 数据属性）：规则用中文/漂移名写属性原子时一并对齐，
        //     否则 generateAtomTriple 的 ASCII 正则解析不到中文谓词，原子会被展开成空壳。
        java.util.Set<String> knownPropBare = new java.util.LinkedHashSet<>();
        java.util.Map<String, String> propLabelToBare = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> normPropToBare = new java.util.LinkedHashMap<>();
        java.util.Set<String> ambiguousPropNorm = new java.util.LinkedHashSet<>();
        java.util.Set<String> ambiguousPropLabel = new java.util.LinkedHashSet<>();
        indexSwrlPropertyNames((List<Map<String, String>>) data.get("objectProperties"),
                knownPropBare, propLabelToBare, normPropToBare, ambiguousPropNorm, ambiguousPropLabel);
        indexSwrlPropertyNames((List<Map<String, String>>) data.get("dataProperties"),
                knownPropBare, propLabelToBare, normPropToBare, ambiguousPropNorm, ambiguousPropLabel);
        for (String norm : ambiguousPropNorm) {
            normPropToBare.remove(norm);
        }
        for (String label : ambiguousPropLabel) {
            propLabelToBare.remove(label);
        }

        // 1d. 属性 domain/range 索引：同一属性 IRI 在 JSON 里按类拆多条（后端合并为 owl:unionOf domain），
        //     必须按「集合」累积，不能只保留第一条；否则 domain 校验会把 union 里的其它类全部误报。
        java.util.Map<String, java.util.Set<String>> objPropRanges = new java.util.LinkedHashMap<>();
        java.util.Map<String, java.util.Set<String>> objPropDomains = new java.util.LinkedHashMap<>();
        java.util.Map<String, java.util.Set<String>> dataPropDomains = new java.util.LinkedHashMap<>();
        java.util.Map<String, java.util.List<String[]>> objPropPairs = new java.util.LinkedHashMap<>();
        indexSwrlPropertyDomainRange((List<Map<String, String>>) data.get("objectProperties"),
                objPropDomains, objPropRanges);
        indexSwrlPropertyDomainRange((List<Map<String, String>>) data.get("dataProperties"),
                dataPropDomains, null);
        // 同一对象属性 IRI 可能按（domain, range）拆成多条（如 hasDailyLineLoss 同时用于台区/分支）。
        // 保留 domain→range 配对，硬化时用 body 里主语变量的类消歧，避免多 range 直接放弃。
        indexSwrlPropertyDomainRangePairs((List<Map<String, String>>) data.get("objectProperties"), objPropPairs);
        // 合并对象/数据属性的 domain 集合，供「主语类是否属于该属性 union domain」校验。
        java.util.Map<String, java.util.Set<String>> propDomainsBare = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, java.util.Set<String>> e : objPropDomains.entrySet()) {
            propDomainsBare.computeIfAbsent(e.getKey(), k -> new java.util.LinkedHashSet<>()).addAll(e.getValue());
        }
        for (java.util.Map.Entry<String, java.util.Set<String>> e : dataPropDomains.entrySet()) {
            propDomainsBare.computeIfAbsent(e.getKey(), k -> new java.util.LinkedHashSet<>()).addAll(e.getValue());
        }
        // 类继承闭包（子类实例同样满足父类 domain）与属性声明条目索引（供 head 结论属性 domain 自动并入）
        java.util.Map<String, java.util.Set<String>> classAncestors = buildClassAncestorClosure(data);
        java.util.Map<String, java.util.List<Map<?, ?>>> dataPropEntries =
                indexPropEntries(data.get("dataProperties"));
        java.util.Map<String, java.util.List<Map<?, ?>>> objPropEntries =
                indexPropEntries(data.get("objectProperties"));

        // 2. 逐规则解析原子：单参数 = 类原子；多参数（非内置函数）= 属性原子
        java.util.regex.Pattern atomPattern =
                java.util.regex.Pattern.compile("(:?[\\p{L}_][\\p{L}\\p{N}_:\\-]*)\\s*\\(([^)]*)\\)");
        int repairedRules = 0;
        for (int i = 0; i < rules.size(); i++) {
            Map<String, Object> rule = rules.get(i);
            if (rule == null) continue;
            String swrlRule = safeString(rule.get("swrlRule"));
            if (swrlRule == null || swrlRule.isBlank()) continue;

            java.util.Map<String, String> rewrite = new java.util.LinkedHashMap<>();
            java.util.Set<String> unknownClasses = new java.util.LinkedHashSet<>();
            java.util.Set<String> unknownProps = new java.util.LinkedHashSet<>();
            java.util.Set<String> propAsClass = new java.util.LinkedHashSet<>();
            java.util.regex.Matcher m = atomPattern.matcher(swrlRule);
            while (m.find()) {
                String predicate = m.group(1);
                String args = m.group(2).trim();
                if (predicate.startsWith("swrlb:") || predicate.startsWith("swrl:") || predicate.startsWith("swrlx:")) continue;
                if (args.isEmpty()) continue;
                String bare = bareIriName(predicate);
                if (bare.isBlank()) continue;
                boolean classAtom = args.split("\\s*,\\s*").length == 1;
                if (classAtom) {
                    if (knownBare.contains(bare)) continue;
                    String target = labelToBare.get(bare);
                    if (target == null) target = normToBare.get(normalizeSwrlClassName(bare));
                    if (target != null) {
                        rewrite.put(predicate, target);
                    } else if (knownPropBare.contains(bare)) {
                        // 数据属性被当类用（单参数写成类原子，如 :MkWoInfo_ywlbdm(?w)），
                        // 该原子展开成 ?w rdf:type 数据属性 → 永远 0 命中。无法安全自动纠正（缺值变量），明确告警。
                        propAsClass.add(bare);
                    } else {
                        unknownClasses.add(bare);
                    }
                } else {
                    if (knownPropBare.contains(bare)) continue;
                    String target = propLabelToBare.get(bare);
                    if (target == null) target = normPropToBare.get(normalizeSwrlClassName(bare));
                    if (target != null) {
                        rewrite.put(predicate, target);
                    } else if (containsHan(bare)) {
                        // 英文未知谓词可能是 axioms 里额外声明的属性；中文谓词必然不是合法 IRI，才告警
                        unknownProps.add(bare);
                    }
                }
            }

            if (!rewrite.isEmpty()) {
                String aligned = swrlRule;
                for (java.util.Map.Entry<String, String> e : rewrite.entrySet()) {
                    aligned = rewriteRulePredicate(aligned, e.getKey(), e.getValue());
                }
                rule.put("swrlRule", aligned);
                swrlRule = aligned; // 后续 domain 校验用对齐后的规则（否则中文/漂移谓词名查不到 domain）
                repairedRules++;
                log.info("[SWRL类对齐] 规则「{}」原子名已对齐本体 IRI: {}", ruleNameOf(rule, i + 1), rewrite);
            }

            // 2b. 硬化：head 主语变量在 body 中没有 ClassAtom 时，按对象属性 range / 属性 domain
            //     唯一推断目标类并补 ClassAtom。否则推理写回无法确定目标类，规则命中但结果写不回图
            //     （典型：台区日线损输入电量 ?loss 只由 hasDailyLineLoss 引入）。
            if (hardenSwrlHeadSubjectClassAtoms(ruleNameOf(rule, i + 1), rule,
                    objPropRanges, objPropDomains, dataPropDomains, objPropPairs, knownBare, warnings)) {
                swrlRule = safeString(rule.get("swrlRule")); // 后续 domain 校验用补全后的规则
                repairedRules++;
            }

            // 2c. head 结论属性 domain 自动补全：规则 head 把已有属性（如 :ruleConclusion）当结论写到
            //     其它类上时，属性跨类复用 → 把主语类并入该属性 domain（追加 union 成员），
            //     避免 OWL 把实例强推为原 domain 类，并消除后面的 domain 漂移误报。
            reconcileRuleHeadPropertyDomains(ruleNameOf(rule, i + 1), swrlRule, data,
                    knownBare, classAncestors, knownPropBare, propDomainsBare,
                    dataPropEntries, objPropEntries, atomPattern);

            if (warnings != null && (!unknownClasses.isEmpty() || !unknownProps.isEmpty() || !propAsClass.isEmpty())) {
                String ruleName = ruleNameOf(rule, i + 1);
                for (String u : unknownClasses) {
                    warnings.add("规则「" + ruleName + "」引用了本体中不存在的类 :" + u
                            + "（该条件不会命中任何实例，请确认类名或先补建该类）");
                }
                for (String u : propAsClass) {
                    warnings.add("规则「" + ruleName + "」把数据属性 :" + u
                            + " 当类使用（单参数写成类原子，如 :" + u + "(?x)），该条件不会命中任何实例；"
                            + "应写成属性原子 :" + u + "(?x, ?值) 并补充值变量/约束，请修正规则");
                }
                for (String u : unknownProps) {
                    warnings.add("规则「" + ruleName + "」使用了非 IRI 的属性名 :" + u
                            + "（中文名不是合法 IRI，该原子无法展开，规则不会触发）");
                }
            }

            // 3. 域校验：属性原子主语类与该属性的 domain 集合不符 → 规则漂移
            //    （如 compMultiplier 挂在 User 上，永不命中）。同一属性 IRI 在 JSON 里按类拆多条、
            //    后端合并为 owl:unionOf domain，因此只要主语类命中集合中任一 domain 即合法，
            //    且子类实例满足父类 domain（按继承闭包判断），不能只做精确名比较。
            if (warnings != null && !propDomainsBare.isEmpty()) {
                String[] ruleSides = swrlRule.split("->|→|=>", 2);
                String bodySide = ruleSides[0].trim();
                String headSide = ruleSides.length > 1 ? ruleSides[1].trim() : "";
                // body ClassAtom → 变量绑定类集合（集合而非单值，支撑多类/子类判断）
                java.util.Map<String, java.util.Set<String>> varTypes = new java.util.LinkedHashMap<>();
                java.util.regex.Matcher bm = atomPattern.matcher(bodySide);
                while (bm.find()) {
                    String pred = bm.group(1);
                    String args = bm.group(2).trim();
                    if (args.isEmpty() || pred.startsWith("swrlb:") || pred.startsWith("swrl:") || pred.startsWith("swrlx:")) continue;
                    String bare = bareIriName(pred);
                    if (!knownBare.contains(bare)) continue;
                    String[] parts = args.split("\\s*,\\s*");
                    if (parts.length != 1 || !parts[0].trim().startsWith("?")) continue;
                    String var = varNameOf(parts[0]);
                    if (var != null) varTypes.computeIfAbsent(var, k -> new java.util.LinkedHashSet<>()).add(bare);
                }
                java.util.List<String[]> propChecks = new java.util.ArrayList<>();
                for (String side : new String[]{bodySide, headSide}) {
                    java.util.regex.Matcher dm = atomPattern.matcher(side);
                    while (dm.find()) {
                        String pred = dm.group(1);
                        String args = dm.group(2).trim();
                        if (pred.startsWith("swrlb:") || pred.startsWith("swrl:") || pred.startsWith("swrlx:")) continue;
                        if (args.isEmpty()) continue;
                        String bare = bareIriName(pred);
                        String[] parts = args.split("\\s*,\\s*");
                        if (parts.length >= 2 && knownPropBare.contains(bare) && parts[0].trim().startsWith("?")) {
                            String var = varNameOf(parts[0]);
                            if (var != null) propChecks.add(new String[]{var, bare});
                        }
                    }
                }
                for (String[] pc : propChecks) {
                    java.util.Set<String> types = varTypes.get(pc[0]);
                    if (types == null || types.isEmpty()) continue;
                    java.util.Set<String> doms = propDomainsBare.get(pc[1]);
                    if (doms == null || doms.isEmpty()) continue;
                    boolean matched = false;
                    String unmatched = null;
                    for (String t : types) {
                        if (isClassCoveredByDomains(t, doms, classAncestors)) { matched = true; break; }
                        if (unmatched == null) unmatched = t;
                    }
                    if (matched) continue;
                    warnings.add("规则「" + ruleNameOf(rule, i + 1) + "」的属性 :" + pc[1]
                            + " 的 domain 是 :" + String.join(" / :", doms) + "，但主语变量绑定到 :" + unmatched
                            + "（不在该属性的 domain 集合内，该原子可能永远不命中，请确认属性是否挂错类）");
                }
            }
        }
        return repairedRules;
    }

    /** 收集对象属性/数据属性的裸名与 label 索引，供 SWRL 属性原子按 label/归一化名对齐。 */
    @SuppressWarnings("unchecked")
    private void indexSwrlPropertyNames(List<Map<String, String>> props,
                                        java.util.Set<String> knownBare,
                                        java.util.Map<String, String> labelToBare,
                                        java.util.Map<String, String> normToBare,
                                        java.util.Set<String> ambiguousNorm,
                                        java.util.Set<String> ambiguousLabel) {
        if (props == null) return;
        for (Map<String, String> p : props) {
            if (p == null) continue;
            String bare = bareIriName(safeString(((java.util.Map<?, ?>) p).get("iri")));
            if (bare.isBlank()) continue;
            knownBare.add(bare);
            String label = safeString(((java.util.Map<?, ?>) p).get("label"));
            if (label != null && !label.isBlank() && !label.equals(bare)) {
                String prev = labelToBare.putIfAbsent(label, bare);
                if (prev != null && !prev.equals(bare)) ambiguousLabel.add(label);
                indexSwrlClassName(normToBare, ambiguousNorm, label, bare);
            }
            indexSwrlClassName(normToBare, ambiguousNorm, bare, bare);
        }
    }

    /** 收集属性的 domain 索引（属性裸名 → domain 裸名），供 SWRL 属性原子的主语类-域一致性校验。 */
    /** 收集对象属性的 domain/range 与数据属性的 domain（裸名），供 head 主语 ClassAtom 硬化推断目标类。 */
    private void indexSwrlPropertyDomainRange(List<Map<String, String>> props,
                                              java.util.Map<String, java.util.Set<String>> domains,
                                              java.util.Map<String, java.util.Set<String>> ranges) {
        if (props == null) return;
        for (Map<String, String> p : props) {
            if (p == null) continue;
            String bare = bareIriName(safeString(p.get("iri")));
            if (bare.isBlank()) continue;
            if (domains != null) {
                java.util.Set<String> out = domains.computeIfAbsent(bare, k -> new java.util.LinkedHashSet<>());
                String domExpr = safeString(((java.util.Map<?, ?>) p).get("domain"));
                if (!addDomainClasses(out, domExpr)) {
                    String fallback = bareIriName(domExpr);
                    if (!fallback.isBlank()) out.add(fallback);
                }
            }
            if (ranges != null) {
                java.util.Set<String> out = ranges.computeIfAbsent(bare, k -> new java.util.LinkedHashSet<>());
                String rngExpr = safeString(((java.util.Map<?, ?>) p).get("range"));
                if (!addDomainClasses(out, rngExpr)) {
                    String fallback = bareIriName(rngExpr);
                    if (!fallback.isBlank()) out.add(fallback);
                }
            }
        }
    }

    /**
     * 构建「类裸名 → 自身及全部祖先类」闭包。属性 domain 校验时，子类实例同样满足父类 domain
     * （C ⊑ D 时 C 的实例仍是 D），不能只拿类名与 domain 做精确相等比较。
     */
    @SuppressWarnings("unchecked")
    private java.util.Map<String, java.util.Set<String>> buildClassAncestorClosure(Map<String, Object> data) {
        java.util.Map<String, java.util.Set<String>> closure = new java.util.LinkedHashMap<>();
        if (data == null) return closure;
        List<Map<String, String>> classes = (List<Map<String, String>>) data.get("classes");
        if (classes == null) return closure;
        java.util.Map<String, String> parentOf = new java.util.LinkedHashMap<>();
        for (Map<String, String> c : classes) {
            if (c == null) continue;
            String bare = bareIriName(safeString(((java.util.Map<?, ?>) c).get("iri")));
            if (bare.isBlank()) continue;
            closure.computeIfAbsent(bare, k -> new java.util.LinkedHashSet<>()).add(bare);
            String parent = bareIriName(safeString(getParentIri(c)));
            if (!parent.isBlank() && !parent.equals(bare)) parentOf.put(bare, parent);
        }
        for (String cls : new java.util.ArrayList<>(closure.keySet())) {
            java.util.Set<String> ancestors = closure.get(cls);
            java.util.Set<String> seen = new java.util.HashSet<>();
            seen.add(cls);
            String p = parentOf.get(cls);
            int guard = 0;
            while (p != null && !p.isBlank() && seen.add(p) && guard++ < 64) {
                ancestors.add(p);
                p = parentOf.get(p);
            }
        }
        return closure;
    }

    /** 类（或其任一祖先类）是否命中属性 domain 集合 */
    private boolean isClassCoveredByDomains(String cls,
                                            java.util.Set<String> domains,
                                            java.util.Map<String, java.util.Set<String>> classAncestors) {
        if (cls == null || cls.isBlank() || domains == null || domains.isEmpty()) return false;
        java.util.Set<String> candidates = classAncestors != null
                ? classAncestors.getOrDefault(cls, java.util.Set.of(cls))
                : java.util.Set.of(cls);
        for (String c : candidates) {
            for (String d : domains) {
                if (d != null && d.equalsIgnoreCase(c)) return true;
            }
        }
        return false;
    }

    /** 按属性裸名索引 JSON 属性声明条目（保留原 Map 引用，便于追加 domain 条目） */
    @SuppressWarnings("unchecked")
    private java.util.Map<String, java.util.List<Map<?, ?>>> indexPropEntries(Object propsObj) {
        java.util.Map<String, java.util.List<Map<?, ?>>> index = new java.util.LinkedHashMap<>();
        if (!(propsObj instanceof java.util.List<?>)) return index;
        for (Object o : (java.util.List<?>) propsObj) {
            if (!(o instanceof Map<?, ?>)) continue;
            Map<?, ?> p = (Map<?, ?>) o;
            String bare = bareIriName(safeString(p.get("iri")));
            if (bare.isBlank()) continue;
            index.computeIfAbsent(bare, k -> new java.util.ArrayList<>()).add(p);
        }
        return index;
    }

    /**
     * 为规则 head 侧的结论属性补全 domain：规则 head 把某属性当结论写入（如 :ruleConclusion(?x, "…")），
     * 但主语变量在 body 中绑定的类不在该属性声明的 domain 集合内。属性被多个业务类跨类复用时，
     * 按 prompt 约定应把结论主语类并入属性 domain（追加条目，generateTtlFromExtraction 按 IRI 合并为 owl:unionOf），
     * 否则 OWL 语义会把该实例强制推断为原 domain 类（甚至 inconsistent），domain 校验也会报「可能挂错类」。
     *
     * @return 是否追加了 domain 条目
     */
    @SuppressWarnings("unchecked")
    private boolean reconcileRuleHeadPropertyDomains(String ruleName,
                                                     String swrlRule,
                                                     Map<String, Object> data,
                                                     java.util.Set<String> knownBare,
                                                     java.util.Map<String, java.util.Set<String>> classAncestors,
                                                     java.util.Set<String> knownPropBare,
                                                     java.util.Map<String, java.util.Set<String>> propDomainsBare,
                                                     java.util.Map<String, java.util.List<Map<?, ?>>> dataPropEntries,
                                                     java.util.Map<String, java.util.List<Map<?, ?>>> objPropEntries,
                                                     java.util.regex.Pattern atomPattern) {
        if (swrlRule == null || swrlRule.isBlank()) return false;
        String[] sides = swrlRule.split("->|→|=>", 2);
        if (sides.length < 2) return false;

        // body ClassAtom → 变量绑定类集合
        java.util.Map<String, java.util.Set<String>> varTypes = new java.util.LinkedHashMap<>();
        java.util.regex.Matcher bm = atomPattern.matcher(sides[0]);
        while (bm.find()) {
            String pred = bm.group(1);
            String args = bm.group(2).trim();
            if (args.isEmpty() || pred.startsWith("swrlb:") || pred.startsWith("swrl:") || pred.startsWith("swrlx:")) continue;
            String bare = bareIriName(pred);
            if (!knownBare.contains(bare)) continue;
            String[] parts = args.split("\\s*,\\s*");
            if (parts.length != 1 || !parts[0].trim().startsWith("?")) continue;
            String var = varNameOf(parts[0]);
            if (var != null) varTypes.computeIfAbsent(var, k -> new java.util.LinkedHashSet<>()).add(bare);
        }
        if (varTypes.isEmpty()) return false;

        boolean changed = false;
        java.util.regex.Matcher hm = atomPattern.matcher(sides[1]);
        while (hm.find()) {
            String pred = hm.group(1);
            String args = hm.group(2).trim();
            if (args.isEmpty() || pred.startsWith("swrlb:") || pred.startsWith("swrl:") || pred.startsWith("swrlx:")) continue;
            String bare = bareIriName(pred);
            if (!knownPropBare.contains(bare)) continue;
            String[] parts = args.split("\\s*,\\s*");
            if (parts.length < 2) continue;
            String var = varNameOf(parts[0]);
            if (var == null) continue;
            java.util.Set<String> types = varTypes.get(var);
            if (types == null || types.isEmpty()) continue;
            java.util.Set<String> doms = propDomainsBare.get(bare);
            if (doms == null || doms.isEmpty()) continue;
            for (String cls : types) {
                if (cls.isBlank() || isClassCoveredByDomains(cls, doms, classAncestors)) continue;
                if (appendPropertyDomain(data, bare, cls, dataPropEntries, objPropEntries)) {
                    doms.add(cls);
                    log.info("[SWRL域补全] 规则「{}」head 属性 :{} 的主语类 :{} 不在原 domain 内，已并入属性 domain（unionOf）",
                            ruleName, bare, cls);
                    changed = true;
                }
            }
        }
        return changed;
    }

    /** 向属性声明追加一个新的 domain 条目（同 IRI 由 generateTtlFromExtraction 合并为 owl:unionOf） */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private boolean appendPropertyDomain(Map<String, Object> data,
                                         String bare,
                                         String cls,
                                         java.util.Map<String, java.util.List<Map<?, ?>>> dataPropEntries,
                                         java.util.Map<String, java.util.List<Map<?, ?>>> objPropEntries) {
        java.util.List<Map<?, ?>> entries = dataPropEntries.get(bare);
        String key = "dataProperties";
        if (entries == null || entries.isEmpty()) {
            entries = objPropEntries.get(bare);
            key = "objectProperties";
        }
        if (entries == null || entries.isEmpty()) return false;
        for (Map<?, ?> e : entries) {
            java.util.Set<String> ds = new java.util.LinkedHashSet<>();
            addDomainClasses(ds, safeString(e.get("domain")));
            if (ds.contains(cls)) return false;
        }
        Object listObj = data.get(key);
        if (!(listObj instanceof java.util.List<?>)) return false;
        java.util.List rawList = (java.util.List) listObj;
        Map<?, ?> first = entries.get(0);
        Map<String, Object> copy = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> e : first.entrySet()) copy.put(String.valueOf(e.getKey()), e.getValue());
        copy.put("domain", ":" + cls);
        rawList.add(copy);
        entries.add(copy);
        return true;
    }

    /**
     * 独立入口：对 data 中全部规则做 head 结论属性 domain 自动补全。
     * 供 doSaveVersion 在「LLM TTL 回填 JSON rules」之后调用（该时机晚于 alignSwrlAtomsToOntology）。
     */
    @SuppressWarnings("unchecked")
    private int reconcileSwrlHeadPropertyDomains(Map<String, Object> data) {
        if (data == null) return 0;
        List<Map<String, Object>> rules = (List<Map<String, Object>>) data.get("rules");
        if (rules == null || rules.isEmpty()) return 0;

        List<Map<String, String>> classes = (List<Map<String, String>>) data.get("classes");
        java.util.Set<String> knownBare = new java.util.LinkedHashSet<>();
        if (classes != null) {
            for (Map<String, String> c : classes) {
                if (c == null) continue;
                String bare = bareIriName(safeString(((java.util.Map<?, ?>) c).get("iri")));
                if (!bare.isBlank()) knownBare.add(bare);
            }
        }
        java.util.Map<String, java.util.Set<String>> classAncestors = buildClassAncestorClosure(data);
        java.util.Set<String> knownPropBare = new java.util.LinkedHashSet<>();
        java.util.Map<String, java.util.Set<String>> propDomainsBare = new java.util.LinkedHashMap<>();
        List<Map<String, String>> objProps = (List<Map<String, String>>) data.get("objectProperties");
        List<Map<String, String>> dataProps = (List<Map<String, String>>) data.get("dataProperties");
        if (objProps != null) for (Map<String, String> p : objProps) {
            if (p == null) continue;
            String bare = bareIriName(safeString(((java.util.Map<?, ?>) p).get("iri")));
            if (!bare.isBlank()) knownPropBare.add(bare);
        }
        if (dataProps != null) for (Map<String, String> p : dataProps) {
            if (p == null) continue;
            String bare = bareIriName(safeString(((java.util.Map<?, ?>) p).get("iri")));
            if (!bare.isBlank()) knownPropBare.add(bare);
        }
        collectPropDomains(objProps, propDomainsBare);
        collectPropDomains(dataProps, propDomainsBare);
        java.util.Map<String, java.util.List<Map<?, ?>>> dataPropEntries = indexPropEntries(dataProps);
        java.util.Map<String, java.util.List<Map<?, ?>>> objPropEntries = indexPropEntries(objProps);
        java.util.regex.Pattern atomPattern =
                java.util.regex.Pattern.compile("(:?[\\p{L}_][\\p{L}\\p{N}_:\\-]*)\\s*\\(([^)]*)\\)");

        int changedRules = 0;
        for (int i = 0; i < rules.size(); i++) {
            Map<String, Object> rule = rules.get(i);
            if (rule == null) continue;
            String swrlRule = safeString(rule.get("swrlRule"));
            if (swrlRule == null || swrlRule.isBlank()) continue;
            if (reconcileRuleHeadPropertyDomains(ruleNameOf(rule, i + 1), swrlRule, data,
                    knownBare, classAncestors, knownPropBare, propDomainsBare,
                    dataPropEntries, objPropEntries, atomPattern)) {
                changedRules++;
            }
        }
        if (changedRules > 0) {
            log.info("[SWRL域补全] reconcileSwrlHeadPropertyDomains 共补全 {} 条规则的 head 属性 domain", changedRules);
        }
        return changedRules;
    }

    /** 对象属性 (domain, range) 配对索引：同一 IRI 按多个类拆成多条时保留每对，供硬化按 body 主语类消歧。 */
    private void indexSwrlPropertyDomainRangePairs(List<Map<String, String>> props,
                                                   java.util.Map<String, java.util.List<String[]>> pairs) {
        if (props == null) return;
        for (Map<String, String> p : props) {
            if (p == null) continue;
            String bare = bareIriName(safeString(p.get("iri")));
            if (bare.isBlank()) continue;
            String dom = bareIriName(safeString(p.get("domain")));
            String rng = bareIriName(safeString(p.get("range")));
            if (rng.isBlank()) continue;
            pairs.computeIfAbsent(bare, k -> new java.util.ArrayList<>())
                    .add(new String[]{dom, rng});
        }
    }

    /**
     * SWRL 硬化：head 主语变量在 body 中没有 ClassAtom 时，按「head 类断言 &gt; 对象属性 range &gt;
     * 对象/数据属性 domain」顺序**唯一**推断目标类并补 {@code Class(?var)}。
     * <p>推理写回靠 head 主语的 ClassAtom 确定目标类；缺失时旧逻辑会退到 body 全部类，
     * 把结果写到错误的类上（规则命中了但图里没有）。多候选/无候选时不猜，追加告警由人工确认。</p>
     *
     * @return 是否修改了规则文本（幂等：body 已有 ClassAtom 则不处理）
     */
    @SuppressWarnings("unchecked")
    private boolean hardenSwrlHeadSubjectClassAtoms(String ruleName, Map<String, Object> rule,
                                                    java.util.Map<String, java.util.Set<String>> objPropRanges,
                                                    java.util.Map<String, java.util.Set<String>> objPropDomains,
                                                    java.util.Map<String, java.util.Set<String>> dataPropDomains,
                                                    java.util.Map<String, java.util.List<String[]>> objPropPairs,
                                                    java.util.Set<String> knownBare,
                                                    List<String> warnings) {
        String swrl = safeString(rule.get("swrlRule"));
        if (swrl == null || swrl.isBlank()) return false;
        int arrow = swrlArrowIndex(swrl);
        if (arrow <= 0) return false;
        // 多箭头（未拆分的 if-else / 链式规则）无法可靠定位单条 body/head，跳过硬化
        if (swrlArrowIndex(swrl.substring(arrow + 1)) >= 0) {
            if (warnings != null) {
                warnings.add("规则「" + ruleName + "」包含多个箭头（多条规则未拆分），"
                        + "跳过 head 主语 ClassAtom 自动硬化；请拆分为单条规则");
            }
            return false;
        }
        int arrowLen = (swrl.startsWith("->", arrow) || swrl.startsWith("=>", arrow)) ? 2 : 1;
        String body = swrl.substring(0, arrow);
        String head = swrl.substring(arrow + arrowLen);

        java.util.regex.Pattern atomPattern =
                java.util.regex.Pattern.compile("(:?[\\p{L}_][\\p{L}\\p{N}_:\\-]*)\\s*\\(([^)]*)\\)");

        // body 主语变量 → 类（同一变量多个类原子取第一个；用于对象属性多 range 时消歧）
        java.util.Map<String, String> bodyVarClass = new java.util.LinkedHashMap<>();
        java.util.List<String[]> bodyPropAtoms = new java.util.ArrayList<>();
        java.util.regex.Matcher bm = atomPattern.matcher(body);
        while (bm.find()) {
            String pred = bm.group(1);
            if (isSwrlBuiltinAtom(pred)) continue;
            String bare = bareIriName(pred);
            String[] parts = bm.group(2).trim().split("\\s*,\\s*");
            if (parts.length == 1) {
                String a = parts[0].trim();
                if (a.startsWith("?") && knownBare.contains(bare)) bodyVarClass.putIfAbsent(a, bare);
            } else if (parts.length == 2) {
                String subj = parts[0].trim();
                if (!subj.startsWith("?")) continue;
                String obj = parts[1].trim();
                bodyPropAtoms.add(new String[]{bare, subj, obj.startsWith("?") ? obj : null});
            }
        }

        java.util.Map<String, java.util.Set<String>> headPropByVar = new java.util.LinkedHashMap<>();
        java.util.regex.Matcher hm = atomPattern.matcher(head);
        while (hm.find()) {
            String pred = hm.group(1);
            if (isSwrlBuiltinAtom(pred)) continue;
            String bare = bareIriName(pred);
            if ("type".equals(bare)) continue; // rdf:type(?x, Class) 类断言，自带目标类，不在此硬化
            String[] parts = hm.group(2).trim().split("\\s*,\\s*");
            if (parts.length != 2) continue; // head 类断言（Class(?x)）自带目标类，不在此硬化
            String subj = parts[0].trim();
            if (!subj.startsWith("?")) continue;
            headPropByVar.computeIfAbsent(subj, k -> new java.util.LinkedHashSet<>()).add(bare);
        }

        boolean modified = false;
        for (String var : headPropByVar.keySet()) {
            if (bodyVarClass.containsKey(var)) continue;
            java.util.LinkedHashSet<String> candidates = new java.util.LinkedHashSet<>();
            // ② body 对象属性把该变量作为 object → range。
            //    同一属性按（domain, range）拆多条时，用 body 里 subject 变量的类匹配 domain 消歧；
            //    匹配不到再用全部 range（单条 domain/range 时行为不变）。
            if (candidates.isEmpty()) {
                for (String[] atom : bodyPropAtoms) {
                    if (!var.equals(atom[2]) || !objPropRanges.containsKey(atom[0])) continue;
                    String subjectClass = bodyVarClass.get(atom[1]);
                    java.util.LinkedHashSet<String> matched = new java.util.LinkedHashSet<>();
                    java.util.List<String[]> pairs = objPropPairs.get(atom[0]);
                    if (pairs != null) {
                        for (String[] pr : pairs) {
                            String dom = pr[0];
                            String rng = pr[1];
                            if (rng == null || rng.isBlank()) continue;
                            if (subjectClass != null && dom != null && !dom.isBlank()
                                    && !dom.equalsIgnoreCase(subjectClass)) continue;
                            matched.add(rng);
                        }
                    }
                    candidates.addAll(matched.isEmpty() ? objPropRanges.get(atom[0]) : matched);
                }
            }
            // ③ body 对象属性把该变量作为 subject → domain
            if (candidates.isEmpty()) {
                for (String[] atom : bodyPropAtoms) {
                    if (var.equals(atom[1]) && objPropRanges.containsKey(atom[0])) {
                        candidates.addAll(objPropDomains.getOrDefault(atom[0], java.util.Set.of()));
                    }
                }
            }
            // ④ body 数据属性把该变量作为 subject → domain
            if (candidates.isEmpty()) {
                for (String[] atom : bodyPropAtoms) {
                    if (var.equals(atom[1]) && dataPropDomains.containsKey(atom[0])) {
                        candidates.addAll(dataPropDomains.get(atom[0]));
                    }
                }
            }
            // ⑤ head 属性自身的 domain
            if (candidates.isEmpty()) {
                for (String hp : headPropByVar.getOrDefault(var, java.util.Set.of())) {
                    candidates.addAll(objPropDomains.getOrDefault(hp, java.util.Set.of()));
                    candidates.addAll(dataPropDomains.getOrDefault(hp, java.util.Set.of()));
                }
            }
            candidates.retainAll(knownBare);
            if (candidates.size() == 1) {
                String cls = candidates.iterator().next();
                body = body.trim() + " ^ " + cls + "(" + var + ")";
                modified = true;
                log.info("[SWRL硬化] 规则「{}」head 主语 {} 已补 ClassAtom: {}({})", ruleName, var, cls, var);
            } else if (warnings != null) {
                if (candidates.size() > 1) {
                    warnings.add("规则「" + ruleName + "」head 主语 " + var + " 可推断出多个目标类 "
                            + candidates + "，无法自动确定；请显式补 ClassAtom 指明写回目标类");
                } else {
                    warnings.add("规则「" + ruleName + "」head 主语 " + var
                            + " 在 body 中没有 ClassAtom，且无法从对象属性 range/属性 domain 唯一推断目标类；"
                            + "请显式补 " + var + " 的 ClassAtom（如通过对象属性引入时用该属性的 range 类）");
                }
            }
        }
        if (modified) {
            rule.put("swrlRule", body.trim() + " " + swrl.substring(arrow, arrow + arrowLen) + " " + head.trim());
        }
        return modified;
    }

    /** 是否 SWRL 内置函数原子（swrlb:/swrl:/swrlx:）。 */
    private boolean isSwrlBuiltinAtom(String pred) {
        return pred.startsWith("swrlb:") || pred.startsWith("swrl:") || pred.startsWith("swrlx:");
    }

    /** 规则文本中第一个箭头（-> / → / =>）的位置；无箭头返回 -1。 */
    private int swrlArrowIndex(String s) {
        int best = -1;
        for (String arrow : new String[]{"->", "→", "=>"}) {
            int i = s.indexOf(arrow);
            if (i >= 0 && (best < 0 || i < best)) best = i;
        }
        return best;
    }

    /**
     * 规则页同步入口的 SWRL 硬化：从 TTL 解析类 / 对象属性 range/domain / 数据属性 domain，
     * 对 head 主语缺少 ClassAtom 的规则补 ClassAtom 并回写 DB（否则下次同步会丢）。
     * 覆盖规则页手动/生成/补全/增强/导入等所有走 {@code syncRulesToTtl} 的入口。
     */
    private void hardenRulesFromTtl(String ontologyId, String ttlContent, List<BusinessRule> rules) {
        if (rules == null || rules.isEmpty() || ttlContent == null || ttlContent.isBlank()) return;
        Model m = ModelFactory.createDefaultModel();
        try {
            m.read(new java.io.ByteArrayInputStream(
                    TtlSyntaxFixer.fixAll(ttlContent).getBytes(StandardCharsets.UTF_8)), null, "TURTLE");
        } catch (Exception e) {
            log.warn("[SWRL硬化] TTL 解析失败，跳过规则硬化: ontologyId={}, error={}", ontologyId, e.getMessage());
            m.close();
            return;
        }
        try {
            Resource owlClass = ResourceFactory.createResource("http://www.w3.org/2002/07/owl#Class");
            Resource rdfsClass = ResourceFactory.createResource("http://www.w3.org/2000/01/rdf-schema#Class");
            Resource owlObjProp = ResourceFactory.createResource("http://www.w3.org/2002/07/owl#ObjectProperty");
            Resource owlDataProp = ResourceFactory.createResource("http://www.w3.org/2002/07/owl#DatatypeProperty");
            java.util.Set<String> knownBare = new java.util.LinkedHashSet<>();
            for (Resource c : m.listResourcesWithProperty(RDF.type, owlClass).toList()) addBareName(c, knownBare);
            for (Resource c : m.listResourcesWithProperty(RDF.type, rdfsClass).toList()) addBareName(c, knownBare);

            java.util.Map<String, java.util.Set<String>> objPropRanges = new java.util.LinkedHashMap<>();
            java.util.Map<String, java.util.Set<String>> objPropDomains = new java.util.LinkedHashMap<>();
            java.util.Map<String, java.util.Set<String>> dataPropDomains = new java.util.LinkedHashMap<>();
            java.util.Map<String, java.util.List<String[]>> objPropPairs = new java.util.LinkedHashMap<>();
            for (Resource p : m.listResourcesWithProperty(RDF.type, owlObjProp).toList()) {
                String bare = bareIriName(p.getURI());
                if (bare.isBlank()) continue;
                java.util.List<String> doms = collectTtlDomainRangeBare(p, true);
                java.util.List<String> rngs = collectTtlDomainRangeBare(p, false);
                if (!doms.isEmpty()) {
                    objPropDomains.computeIfAbsent(bare, k -> new java.util.LinkedHashSet<>()).addAll(doms);
                    knownBare.addAll(doms);
                }
                if (!rngs.isEmpty()) {
                    objPropRanges.computeIfAbsent(bare, k -> new java.util.LinkedHashSet<>()).addAll(rngs);
                    knownBare.addAll(rngs);
                }
                for (String d : doms) {
                    for (String r : rngs) {
                        objPropPairs.computeIfAbsent(bare, k -> new java.util.ArrayList<>())
                                .add(new String[]{d, r});
                    }
                }
            }
            for (Resource p : m.listResourcesWithProperty(RDF.type, owlDataProp).toList()) {
                String bare = bareIriName(p.getURI());
                if (bare.isBlank()) continue;
                java.util.List<String> doms = collectTtlDomainRangeBare(p, true);
                if (!doms.isEmpty()) {
                    dataPropDomains.computeIfAbsent(bare, k -> new java.util.LinkedHashSet<>()).addAll(doms);
                    knownBare.addAll(doms);
                }
            }

            java.util.List<String> warnings = new java.util.ArrayList<>();
            int fixed = 0;
            for (BusinessRule r : rules) {
                if (r == null || r.getType() != BusinessRule.RuleType.SWRL
                        || r.getSwrlRule() == null || r.getSwrlRule().isBlank()) continue;
                java.util.Map<String, Object> tmp = new java.util.LinkedHashMap<>();
                tmp.put("swrlRule", r.getSwrlRule());
                if (!hardenSwrlHeadSubjectClassAtoms(r.getName(), tmp, objPropRanges, objPropDomains,
                        dataPropDomains, objPropPairs, knownBare, warnings)) continue;
                String hardened = safeString(tmp.get("swrlRule"));
                if (hardened.isBlank()) continue;
                r.setSwrlRule(hardened);
                try {
                    ruleService.update(r.getId(), r);
                } catch (Exception e) {
                    log.warn("[SWRL硬化] 规则「{}」回写失败（本次 TTL 仍使用硬化后文本）: {}",
                            r.getName(), e.getMessage());
                }
                fixed++;
            }
            if (fixed > 0) {
                log.info("[SWRL硬化] 规则页同步：从 TTL 补全 head 主语 ClassAtom {} 条, ontologyId={}",
                        fixed, ontologyId);
            }
            for (String w : warnings) log.warn("[SWRL硬化] {}", w);
        } finally {
            m.close();
        }
    }

    private void addBareName(Resource r, java.util.Set<String> out) {
        if (r == null) return;
        String uri = r.getURI();
        if (uri == null || uri.isBlank()) return;
        String bare = bareIriName(uri);
        if (!bare.isBlank()) out.add(bare);
    }

    /**
     * 规则页同步入口的 head 结论属性 domain 自动并入。
     *
     * <p>规则页的 AI 生成、SWRL 补全、手动编辑都只更新 BusinessRule，不修改本体属性声明。
     * 若规则 head 复用跨类结论属性（如 :ruleConclusion）而该属性 domain 未覆盖结论主语类，
     * OWL 语义会把实例强制推断为原 domain 类。这里从 TTL 解析类/属性声明构造等价 JSON 视图，
     * 复用 {@link #reconcileSwrlHeadPropertyDomains(Map)} 判定缺口，再把新增 domain 写回
     * TTL schema 段与 DB（ObjectType.propertiesJson / LinkType），使规则页与本体提取路径口径一致。</p>
     */
    @SuppressWarnings("unchecked")
    private String reconcileRuleHeadDomainsInTtl(String ontologyId, String ttlContent, List<BusinessRule> rules) {
        if (rules == null || rules.isEmpty() || ttlContent == null || ttlContent.isBlank()) return ttlContent;
        Model m = ModelFactory.createDefaultModel();
        java.util.List<Map<String, String>> dataProps = new java.util.ArrayList<>();
        java.util.List<Map<String, String>> objProps = new java.util.ArrayList<>();
        try {
            m.read(new java.io.ByteArrayInputStream(
                    TtlSyntaxFixer.fixAll(ttlContent).getBytes(StandardCharsets.UTF_8)), null, "TURTLE");
            String owlNs = "http://www.w3.org/2002/07/owl#";
            String rdfsNs = "http://www.w3.org/2000/01/rdf-schema#";
            Property subClassOf = m.getProperty(rdfsNs + "subClassOf");

            java.util.Map<String, Map<String, String>> classMap = new java.util.LinkedHashMap<>();
            for (Resource c : m.listResourcesWithProperty(RDF.type, m.getResource(owlNs + "Class")).toList()) {
                String bare = ttlBareFromUri(c.getURI());
                if (bare.isBlank()) continue;
                Map<String, String> cm = new java.util.LinkedHashMap<>();
                cm.put("iri", ":" + bare);
                Statement sp = c.getProperty(subClassOf);
                if (sp != null && sp.getObject().isURIResource()) {
                    String parent = ttlBareFromUri(sp.getObject().asResource().getURI());
                    if (!parent.isBlank()) cm.put("parentIri", ":" + parent);
                }
                classMap.putIfAbsent(bare, cm);
            }
            for (Resource c : m.listResourcesWithProperty(RDF.type, m.getResource(rdfsNs + "Class")).toList()) {
                String bare = ttlBareFromUri(c.getURI());
                if (bare.isBlank() || classMap.containsKey(bare)) continue;
                Map<String, String> cm = new java.util.LinkedHashMap<>();
                cm.put("iri", ":" + bare);
                classMap.putIfAbsent(bare, cm);
            }

            // 对象属性：按 domain×range 建伪条目（与 JSON 提取结构一致）
            for (Resource p : m.listResourcesWithProperty(RDF.type, m.getResource(owlNs + "ObjectProperty")).toList()) {
                String bare = ttlBareFromUri(p.getURI());
                if (bare.isBlank()) continue;
                java.util.List<String> doms = normalizeTtlBareList(collectTtlDomainRangeBare(p, true));
                java.util.List<String> rngs = normalizeTtlBareList(collectTtlDomainRangeBare(p, false));
                if (doms.isEmpty()) doms.add("");
                if (rngs.isEmpty()) rngs.add("");
                String label = getStringValue(m, p, rdfsNs + "label");
                String desc = getStringValue(m, p, rdfsNs + "comment");
                for (String d : doms) {
                    if (!d.isBlank() && !classMap.containsKey(d)) {
                        Map<String, String> cm = new java.util.LinkedHashMap<>();
                        cm.put("iri", ":" + d);
                        classMap.putIfAbsent(d, cm);
                    }
                    for (String r : rngs) {
                        Map<String, String> e = new java.util.LinkedHashMap<>();
                        e.put("iri", ":" + bare);
                        e.put("label", label == null ? "" : label);
                        if (desc != null && !desc.isBlank()) e.put("description", desc);
                        e.put("domain", d.isBlank() ? "" : ":" + d);
                        e.put("range", r.isBlank() ? "" : ":" + r);
                        objProps.add(e);
                    }
                }
            }
            // 数据属性：每 domain 一条，range 保留 TTL 原值供 DB 兜底
            for (Resource p : m.listResourcesWithProperty(RDF.type, m.getResource(owlNs + "DatatypeProperty")).toList()) {
                String bare = ttlBareFromUri(p.getURI());
                if (bare.isBlank()) continue;
                java.util.List<String> doms = normalizeTtlBareList(collectTtlDomainRangeBare(p, true));
                if (doms.isEmpty()) doms.add("");
                Statement rangeStmt = p.getProperty(m.getProperty(rdfsNs + "range"));
                String range = null;
                if (rangeStmt != null) {
                    if (rangeStmt.getObject().isURIResource()) {
                        range = rangeStmt.getObject().asResource().getURI();
                    } else if (rangeStmt.getObject().isLiteral()) {
                        range = rangeStmt.getObject().asLiteral().getString();
                    }
                }
                String label = getStringValue(m, p, rdfsNs + "label");
                String desc = getStringValue(m, p, rdfsNs + "comment");
                for (String d : doms) {
                    if (!d.isBlank() && !classMap.containsKey(d)) {
                        Map<String, String> cm = new java.util.LinkedHashMap<>();
                        cm.put("iri", ":" + d);
                        classMap.putIfAbsent(d, cm);
                    }
                    Map<String, String> e = new java.util.LinkedHashMap<>();
                    e.put("iri", ":" + bare);
                    e.put("label", label == null ? "" : label);
                    if (desc != null && !desc.isBlank()) e.put("description", desc);
                    e.put("domain", d.isBlank() ? "" : ":" + d);
                    e.put("range", range == null || range.isBlank() ? "xsd:string" : range);
                    dataProps.add(e);
                }
            }

            java.util.List<Map<String, Object>> ruleRows = new java.util.ArrayList<>();
            for (BusinessRule r : rules) {
                if (r == null || r.getType() != BusinessRule.RuleType.SWRL
                        || r.getSwrlRule() == null || r.getSwrlRule().isBlank()) continue;
                Map<String, Object> rm = new java.util.LinkedHashMap<>();
                rm.put("name", r.getName());
                rm.put("swrlRule", r.getSwrlRule());
                ruleRows.add(rm);
            }
            if (ruleRows.isEmpty()) return ttlContent;

            Map<String, Object> pseudo = new java.util.LinkedHashMap<>();
            pseudo.put("classes", new java.util.ArrayList<>(classMap.values()));
            pseudo.put("objectProperties", objProps);
            pseudo.put("dataProperties", dataProps);
            pseudo.put("rules", ruleRows);
            int dataBefore = dataProps.size();
            int objBefore = objProps.size();
            reconcileSwrlHeadPropertyDomains(pseudo);

            String updated = ttlContent;
            for (int i = dataBefore; i < dataProps.size(); i++) {
                Map<String, String> added = dataProps.get(i);
                String propBare = bareIriName(safeString(added.get("iri")));
                String clsBare = bareIriName(safeString(added.get("domain")));
                String patched = addDomainToTtlProperty(updated, propBare, clsBare);
                if (patched != null && !patched.equals(updated)) updated = patched;
                else log.warn("[SWRL域补全] TTL 中未找到数据属性 :{} 的声明块，无法追加 domain :{}（将落库 DB 供下次重建）",
                        propBare, clsBare);
                persistDataPropDomainToDb(ontologyId, added, clsBare);
            }
            for (int i = objBefore; i < objProps.size(); i++) {
                Map<String, String> added = objProps.get(i);
                String propBare = bareIriName(safeString(added.get("iri")));
                String clsBare = bareIriName(safeString(added.get("domain")));
                String patched = addDomainToTtlProperty(updated, propBare, clsBare);
                if (patched != null && !patched.equals(updated)) updated = patched;
                else log.warn("[SWRL域补全] TTL 中未找到对象属性 :{} 的声明块，无法追加 domain :{}（将落库 DB 供下次重建）",
                        propBare, clsBare);
                persistObjectPropDomainToDb(ontologyId, added, clsBare);
            }
            return updated;
        } catch (Exception e) {
            log.warn("[SWRL域补全] 规则页同步补全 domain 失败（忽略，TTL 保持原样）: ontologyId={}, error={}",
                    ontologyId, e.getMessage());
            return ttlContent;
        } finally {
            m.close();
        }
    }

    /** 把完整 IRI / 前缀名转为 SWRL 裸本地名（兼容任意命名空间） */
    private String ttlBareFromUri(String uri) {
        if (uri == null) return "";
        String bare = bareIriName(uri);
        int h = bare.lastIndexOf('#');
        if (h >= 0 && h < bare.length() - 1) bare = bare.substring(h + 1);
        int s = bare.lastIndexOf('/');
        if (s >= 0 && s < bare.length() - 1) bare = bare.substring(s + 1);
        return bare.trim();
    }

    /** 将 TTL 解析出的 domain/range 裸名列表再按任意命名空间归一化并去重。 */
    private java.util.List<String> normalizeTtlBareList(java.util.List<String> in) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (in == null) return out;
        for (String s : in) {
            String b = ttlBareFromUri(s);
            if (!b.isBlank() && !out.contains(b)) out.add(b);
        }
        return out;
    }

    /** 在 TTL 的属性声明块中把类并入 rdfs:domain（单值转 unionOf，已有 unionOf 追加成员）；未找到声明块返回原文本。 */
    private String addDomainToTtlProperty(String ttl, String propBare, String clsBare) {
        if (ttl == null || propBare == null || propBare.isBlank() || clsBare == null || clsBare.isBlank()) return ttl;
        java.util.regex.Pattern decl = java.util.regex.Pattern.compile(
                "(?m)^[ \\t]*([^\\s#][^\\n]*?)\\s+a\\s+owl[:#](?:DatatypeProperty|ObjectProperty)\\b");
        java.util.regex.Matcher m = decl.matcher(ttl);
        while (m.find()) {
            String head = m.group(1).trim();
            if (!propBare.equals(ttlBareFromUri(head))) continue;
            int start = m.start();
            java.util.regex.Matcher endM = java.util.regex.Pattern.compile("\\.(?:[ \\t]*(?:\\r?\\n|$))").matcher(ttl);
            if (!endM.find(m.end())) return ttl;
            int end = endM.start();
            String block = ttl.substring(start, end);

            if (block.contains("owl:unionOf")) {
                java.util.regex.Pattern up = java.util.regex.Pattern.compile("(owl:unionOf\\s*\\()([^)]*)(\\))");
                java.util.regex.Matcher um = up.matcher(block);
                if (!um.find()) return ttl;
                String members = um.group(2);
                if (java.util.regex.Pattern.compile("(?<![\\w\\-]):?" + java.util.regex.Pattern.quote(clsBare) + "\\b")
                        .matcher(members).find()) return ttl;
                String updatedBlock = block.substring(0, um.start())
                        + um.group(1) + members + " :" + clsBare + " " + um.group(3)
                        + block.substring(um.end());
                return ttl.substring(0, start) + updatedBlock + ttl.substring(end);
            }
            java.util.regex.Pattern dp = java.util.regex.Pattern.compile(
                    "(rdfs:domain\\s+)([^;\\.]+?)(?=\\s*(?:;|$))");
            java.util.regex.Matcher dm = dp.matcher(block);
            if (dm.find()) {
                String existing = dm.group(2).trim();
                if (existing.startsWith("[") || existing.contains("(")) return ttl;
                String union = "[ owl:unionOf (" + existing + " :" + clsBare + ") ]";
                String updatedBlock = block.substring(0, dm.start(2)) + union + block.substring(dm.end(2));
                return ttl.substring(0, start) + updatedBlock + ttl.substring(end);
            }
            // 原声明无 rdfs:domain：在结尾 '.' 前补一项
            String trimmed = block.replaceAll("\\s+$", "");
            String updatedBlock = trimmed + " ;\n    rdfs:domain :" + clsBare + " ";
            return ttl.substring(0, start) + updatedBlock + ttl.substring(end);
        }
        return ttl;
    }

    /** 把新增的数据属性 domain 持久化到目标类的 propertiesJson（TTL 重建/词汇表以 DB 为准）。 */
    @SuppressWarnings("unchecked")
    private void persistDataPropDomainToDb(String ontologyId, Map<String, String> propEntry, String clsBare) {
        if (ontologyId == null || ontologyId.isBlank() || propEntry == null) return;
        try {
            String propBare = ttlBareFromUri(propEntry.get("iri"));
            if (propBare.isBlank()) return;
            List<ObjectType> objectTypes = ontologyService.findObjectTypes(ontologyId);
            ObjectType target = null;
            Map<String, Object> template = null;
            for (ObjectType ot : objectTypes) {
                if (clsBare.equalsIgnoreCase(ttlBareFromUri(ot.getIri()))) target = ot;
                if (ot.getPropertiesJson() == null || ot.getPropertiesJson().isBlank()) continue;
                try {
                    java.util.List<Map<String, Object>> props =
                            objectMapper.readValue(ot.getPropertiesJson(), java.util.List.class);
                    if (props == null) continue;
                    for (Map<String, Object> p : props) {
                        if (propBare.equals(ttlBareFromUri(safeString(p.get("iri"))))) { template = p; break; }
                    }
                } catch (Exception ignored) {}
            }
            if (target == null) {
                log.warn("[SWRL域补全] 未找到类 :{} 的 ObjectType，跳过数据属性 :{} domain 落库", clsBare, propBare);
                return;
            }
            java.util.List<Map<String, Object>> props = new java.util.ArrayList<>();
            if (target.getPropertiesJson() != null && !target.getPropertiesJson().isBlank()) {
                try {
                    java.util.List<Map<String, Object>> parsed =
                            objectMapper.readValue(target.getPropertiesJson(), java.util.List.class);
                    if (parsed != null) props = new java.util.ArrayList<>(parsed);
                } catch (Exception ignored) {}
            }
            for (Map<String, Object> p : props) {
                if (propBare.equals(ttlBareFromUri(safeString(p.get("iri"))))) return; // 已挂在该类上
            }
            Map<String, Object> copy = new java.util.LinkedHashMap<>();
            if (template != null) copy.putAll(template);
            if (safeString(copy.get("iri")).isBlank()) copy.put("iri", ":" + propBare);
            if (safeString(copy.get("label")).isBlank()) copy.put("label", safeString(propEntry.get("label")));
            if (safeString(copy.get("range")).isBlank()) copy.put("range", safeString(propEntry.getOrDefault("range", "xsd:string")));
            if (copy.get("description") == null && propEntry.get("description") != null) {
                copy.put("description", propEntry.get("description"));
            }
            copy.put("domain", target.getIri() != null && !target.getIri().isBlank() ? target.getIri() : ":" + clsBare);
            props.add(copy);
            target.setPropertiesJson(objectMapper.writeValueAsString(props));
            ontologyService.updateObjectType(target.getId(), target);
            log.info("[SWRL域补全] 规则页同步：已把数据属性 :{} 挂到类 :{}（propertiesJson）", propBare, clsBare);
        } catch (Exception e) {
            log.warn("[SWRL域补全] 数据属性 {} domain :{} 落库失败: {}",
                    propEntry.get("iri"), clsBare, e.getMessage());
        }
    }

    /** 把新增的对象属性 domain 持久化到 LinkType（按 iri+sourceType+targetType 去重）。 */
    private void persistObjectPropDomainToDb(String ontologyId, Map<String, String> propEntry, String clsBare) {
        if (ontologyId == null || ontologyId.isBlank() || propEntry == null) return;
        try {
            String propBare = ttlBareFromUri(propEntry.get("iri"));
            if (propBare.isBlank()) return;
            List<LinkType> links = ontologyService.findLinkTypes(ontologyId);
            LinkType template = null;
            for (LinkType lt : links) {
                if (!propBare.equals(ttlBareFromUri(lt.getIri()))) continue;
                if (template == null) template = lt;
                if (clsBare.equalsIgnoreCase(ttlBareFromUri(lt.getSourceType()))) return; // 已有该 domain 行
            }
            if (template == null) return;
            String source = ":" + clsBare;
            for (ObjectType ot : ontologyService.findObjectTypes(ontologyId)) {
                if (clsBare.equalsIgnoreCase(ttlBareFromUri(ot.getIri())) && ot.getIri() != null && !ot.getIri().isBlank()) {
                    source = ot.getIri();
                    break;
                }
            }
            LinkType copy = LinkType.builder()
                    .iri(template.getIri())
                    .label(template.getLabel())
                    .sourceType(source)
                    .targetType(template.getTargetType())
                    .description(template.getDescription())
                    .build();
            ontologyService.createLinkType(ontologyId, copy);
            log.info("[SWRL域补全] 规则页同步：已把对象属性 :{} 挂到类 :{}（LinkType）", propBare, clsBare);
        } catch (Exception e) {
            log.warn("[SWRL域补全] 对象属性 {} domain :{} 落库失败: {}",
                    propEntry.get("iri"), clsBare, e.getMessage());
        }
    }

    /** 读取一个属性的 rdfs:domain/rdfs:range 成员类裸名，展开 owl:unionOf。 */
    private java.util.List<String> collectTtlDomainRangeBare(Resource p, boolean domain) {
        Property prop = ResourceFactory.createProperty(domain
                ? "http://www.w3.org/2000/01/rdf-schema#domain"
                : "http://www.w3.org/2000/01/rdf-schema#range");
        java.util.List<String> out = new java.util.ArrayList<>();
        StmtIterator it = p.listProperties(prop);
        try {
            while (it.hasNext()) {
                RDFNode v = it.next().getObject();
                if (v == null || !v.isResource()) continue;
                Resource res = v.asResource();
                if (v.isURIResource()) {
                    String bare = bareIriName(res.getURI());
                    if (!bare.isBlank() && !out.contains(bare)) out.add(bare);
                    continue;
                }
                Statement union = res.getProperty(
                        ResourceFactory.createProperty("http://www.w3.org/2002/07/owl#unionOf"));
                if (union != null && union.getObject().isResource()) {
                    collectTtlUnionBare(union.getResource(), out);
                }
            }
        } finally {
            it.close();
        }
        return out;
    }

    /** 展开 owl:unionOf RDF 列表，收集成员类裸名（防环/畸形列表）。 */
    private void collectTtlUnionBare(Resource listHead, java.util.List<String> out) {
        java.util.Set<Resource> seen = new java.util.HashSet<>();
        Resource cur = listHead;
        while (cur != null && !RDF.nil.equals(cur) && seen.add(cur)) {
            Statement first = cur.getProperty(RDF.first);
            if (first != null && first.getObject().isResource() && first.getObject().isURIResource()) {
                String bare = bareIriName(first.getResource().getURI());
                if (!bare.isBlank() && !out.contains(bare)) out.add(bare);
            }
            Statement rest = cur.getProperty(RDF.rest);
            cur = (rest != null && rest.getObject().isResource()) ? rest.getResource() : null;
        }
    }

    /**
     * 自动拆分「聚合结果在 body 里被比较」的规则，例如：
     * <pre>
     *   原：... ^ swrlb:count(?cnt) ^ swrlb:greaterThanOrEqual(?cnt, 3) -> abnormalJudgment(?u, "欠压")
     *   计数：... ^ swrlb:count(?cnt) -> :hasCount_xxx(?u, ?cnt)
     *   判定：:hasCount_xxx(?u, ?cnt) ^ swrlb:greaterThanOrEqual(?cnt, 3) -> abnormalJudgment(?u, "欠压")
     * </pre>
     * 同时把 intermediate 数据属性声明写入 TTL（domain=主语类, range=xsd:integer），
     * 更新原规则为判定规则、创建/更新计数规则。聚合结果仍由路线 B 在聚合写回后补跑判定规则。
     *
     * @return true=已拆分并落库；false=无法安全拆分（调用方按原逻辑跳过）
     */
    private boolean autoSplitAggregateComparisonRule(String ontologyId, BusinessRule existing, String badSwrl) {
        if (ontologyId == null || existing == null || badSwrl == null || badSwrl.isBlank()) return false;
        // 补全链路不传后缀：中间属性只用规则名（重复拆分复用同一属性，避免孤儿）
        SwrlAggregateSplitter.Split split = SwrlAggregateSplitter.split(badSwrl, existing.getName(), null);
        if (split == null) return false;
        String propLocal = split.intermediateProp;
        String subjectClass = split.subjectClass;
        String countRule = split.countRule;
        String judgeRule = split.judgeRule;

        if (SwrlSyntaxValidator.detectAggregateResultComparedInBody(countRule) != null
                || SwrlSyntaxValidator.detectAggregateResultComparedInBody(judgeRule) != null
                || SwrlSyntaxValidator.detectSelfReferencingAggregate(countRule) != null
                || SwrlSyntaxValidator.detectUnboundAggregateValue(countRule) != null
                || SwrlSyntaxValidator.detectCountZeroMatch(countRule) != null) {
            log.warn("[SWRL自动拆分] 规则「{}」生成的计数/判定规则未通过自检，放弃拆分", existing.getName());
            return false;
        }
        // 语法 + SWRL 安全性（head 变量必须在 body 绑定）自检：拆错比不拆更糟
        SwrlSyntaxValidator splitValidator = new SwrlSyntaxValidator();
        if (!splitValidator.validate(countRule, null, null).isValid()
                || !splitValidator.validate(judgeRule, null, null).isValid()) {
            log.warn("[SWRL自动拆分] 规则「{}」拆分后未通过语法/安全性校验，放弃拆分", existing.getName());
            return false;
        }

        // 中间属性落地：① TTL schema 段（保证当前推理/同步）；② DB LinkType（保证以后从 DB/MD 重建 TTL 不丢）
        try {
            Ontology ontology = ontologyService.findById(ontologyId);
            String ttlPath = ontology != null ? ontology.getTtlPath() : null;
            if (ttlPath != null && !ttlPath.isBlank()
                    && SwrlAggregateSplitter.declareIntermediateProperty(ttlPath, propLocal,
                            subjectClass, (existing.getName() == null ? propLocal : existing.getName()) + "计数")) {
                log.info("[SWRL自动拆分] 已补中间属性 :{}(domain={}, range=xsd:integer)", propLocal, subjectClass);
            }
        } catch (Exception e) {
            log.warn("[SWRL自动拆分] TTL 补中间属性声明失败（规则仍可推理）: {}", e.getMessage());
        }
        try {
            if (SwrlAggregateSplitter.persistIntermediateProperty(ontologyService, ontologyId, propLocal,
                    subjectClass, (existing.getName() == null ? propLocal : existing.getName()) + "计数")) {
                log.info("[SWRL自动拆分] 已持久化中间属性到 DB LinkType: :{}", propLocal);
            }
        } catch (Exception e) {
            log.warn("[SWRL自动拆分] DB 持久化中间属性失败（TTL 声明仍有效）: {}", e.getMessage());
        }

        try {
            // 原规则（判定）保留原名；拆出来的计数规则在原名后加 _1/_2...。
            // 同名规则若不属于本次拆分（不是这个 countRule、也不带自动拆分描述）则跳过，避免覆盖用户规则。
            String baseName = (existing.getName() == null ? "规则" : existing.getName()) + "_";
            java.util.List<BusinessRule> allRules = ruleService.findByOntologyId(ontologyId);
            String countName = null;
            BusinessRule countRuleEntity = null;
            for (int suffixNo = 1; suffixNo <= 50; suffixNo++) {
                String candidate = baseName + suffixNo;
                if (candidate.length() > 200) candidate = candidate.substring(0, 200);
                BusinessRule found = null;
                for (BusinessRule r : allRules) {
                    if (r.getType() == BusinessRule.RuleType.SWRL && candidate.equals(r.getName())) {
                        found = r;
                        break;
                    }
                }
                if (found == null) {
                    countName = candidate;
                    countRuleEntity = null;
                    break;
                }
                boolean ours = countRule.equals(found.getSwrlRule())
                        || (found.getDescription() != null
                                && found.getDescription().startsWith("自动拆分自「" + existing.getName() + "」"));
                if (ours) {
                    countName = candidate;
                    countRuleEntity = found;
                    break;
                }
            }
            if (countName == null) {
                log.warn("[SWRL自动拆分] 规则「{}」同名计数规则过多（_1~_50 都被占用），放弃拆分",
                        existing.getName());
                return false;
            }
            String[] countInvolved = parseSwrlInvolved(countRule);
            if (countRuleEntity == null) {
                countRuleEntity = new BusinessRule();
                countRuleEntity.setOntologyId(ontologyId);
                countRuleEntity.setName(countName);
                countRuleEntity.setDescription("自动拆分自「" + existing.getName()
                        + "」：聚合计数规则，结果落 :" + propLocal);
                countRuleEntity.setType(BusinessRule.RuleType.SWRL);
                countRuleEntity.setSource(existing.getSource() != null ? existing.getSource() : "AI");
                countRuleEntity.setConfidence(existing.getConfidence() != null ? existing.getConfidence() : 1.0);
                countRuleEntity.setPriority(existing.getPriority());
                countRuleEntity.setStatus(existing.getStatus());
                countRuleEntity.setSwrlRule(countRule);
                countRuleEntity.setInvolvedClasses(countInvolved[0]);
                countRuleEntity.setInvolvedDataProperties(countInvolved[1]);
                ruleService.create(countRuleEntity);
            } else {
                countRuleEntity.setSwrlRule(countRule);
                countRuleEntity.setInvolvedClasses(countInvolved[0]);
                countRuleEntity.setInvolvedDataProperties(countInvolved[1]);
                ruleService.update(countRuleEntity.getId(), countRuleEntity);
            }

            existing.setSwrlRule(judgeRule);
            String[] judgeInvolved = parseSwrlInvolved(judgeRule);
            existing.setInvolvedClasses(judgeInvolved[0]);
            existing.setInvolvedDataProperties(judgeInvolved[1]);
            ruleService.update(existing.getId(), existing);
            log.info("[SWRL自动拆分] 规则「{}」已拆分为计数「{}」+ 判定规则", existing.getName(), countName);
            return true;
        } catch (Exception e) {
            log.warn("[SWRL自动拆分] 规则「{}」拆分落库失败: {}", existing.getName(), e.getMessage());
            return false;
        }
    }

    /**
     * 清理没有被任何 SWRL 规则引用的「自动拆分中间属性」：
     * <ul>
     *   <li>DB：删除 LinkType（只清 description 带自动拆分标记、IRI 以 hasCount_ 开头的）；</li>
     *   <li>TTL：删除 schema 段对应声明。</li>
     * </ul>
     * 规则改名后旧属性仍被 count/judge 规则引用 → 保留，不产生孤儿；只有规则删除/替换后才回收。
     */
    private void cleanupUnreferencedIntermediateProperties(String ontologyId, List<BusinessRule> rules) {
        if (ontologyId == null || ontologyId.isBlank()) return;
        try {
            java.util.Set<String> referenced = new java.util.LinkedHashSet<>();
            if (rules != null) {
                for (BusinessRule r : rules) {
                    if (r == null || r.getType() != BusinessRule.RuleType.SWRL
                            || r.getSwrlRule() == null || r.getSwrlRule().isBlank()) continue;
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("hasCount_[A-Za-z0-9_]+").matcher(r.getSwrlRule());
                    while (m.find()) referenced.add(m.group());
                }
            }
            java.util.List<com.ontomind.ontology.model.LinkType> links = ontologyService.findLinkTypes(ontologyId);
            java.util.List<String> removedLocals = new java.util.ArrayList<>();
            for (com.ontomind.ontology.model.LinkType lt : links) {
                if (lt.getDescription() == null
                        || !lt.getDescription().contains("SWRL 自动拆分生成的中间计数属性")) continue;
                String local = bareIriName(lt.getIri());
                if (local == null || local.isBlank() || !local.startsWith("hasCount_")) continue;
                if (referenced.contains(local)) continue;
                // 宽限期：刚生成的中间属性可能还没被用户保存成规则（生成 SWRL 预览场景），1 小时内不回收
                if (lt.getCreatedAt() != null
                        && lt.getCreatedAt().isAfter(java.time.LocalDateTime.now().minusHours(1))) continue;
                try {
                    ontologyService.deleteLinkType(lt.getId());
                    removedLocals.add(local);
                } catch (Exception e) {
                    log.warn("[SWRL自动拆分清理] 删除 DB 中间属性 :{} 失败: {}", local, e.getMessage());
                }
            }
            if (!removedLocals.isEmpty()) {
                Ontology ontology = ontologyService.findById(ontologyId);
                String ttlPath = ontology != null ? ontology.getTtlPath() : null;
                if (ttlPath != null && !ttlPath.isBlank()) {
                    removeTtlDataPropertyDeclarations(ttlPath, removedLocals);
                }
                log.info("[SWRL自动拆分清理] 已回收未引用的中间属性 {} 个: {}",
                        removedLocals.size(), removedLocals);
            }
        } catch (Exception e) {
            log.warn("[SWRL自动拆分清理] 清理失败（忽略）: {}", e.getMessage());
        }
    }

    /** 从 TTL schema 段删除指定数据属性的声明块（按行扫描，到行尾为 '.' 结束）。 */
    private void removeTtlDataPropertyDeclarations(String ttlPath, List<String> locals) {
        try {
            java.nio.file.Path p = Paths.get(ttlPath);
            if (!Files.exists(p)) return;
            java.util.List<String> lines = new java.util.ArrayList<>(Files.readAllLines(p, StandardCharsets.UTF_8));
            java.util.Set<String> remove = new java.util.HashSet<>(locals);
            java.util.List<String> out = new java.util.ArrayList<>();
            int i = 0;
            while (i < lines.size()) {
                String trimmed = lines.get(i).trim();
                boolean matched = false;
                if (trimmed.contains("owl:DatatypeProperty")) {
                    for (String local : remove) {
                        if (trimmed.startsWith(":" + local + " ") || trimmed.startsWith(":" + local + "\t")
                                || trimmed.equals(":" + local)) {
                            matched = true;
                            break;
                        }
                    }
                }
                if (matched) {
                    while (i < lines.size()) {
                        String l = lines.get(i).trim();
                        i++;
                        if (l.endsWith(".")) break;
                    }
                    continue;
                }
                out.add(lines.get(i));
                i++;
            }
            Files.write(p, out, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("[SWRL自动拆分清理] 移除 TTL 声明失败: {}", e.getMessage());
        }
    }

    /** 文本是否含汉字（用于区分「中文名/非 IRI 名」与合法的英文 IRI 局部名）。 */
    private boolean containsHan(String text) {
        if (text == null || text.isEmpty()) return false;
        return text.codePoints().anyMatch(cp ->
                (cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0x3400 && cp <= 0x4DBF));
    }

    /** 归一化类名：去命名空间/前缀、大小写、下划线/连字符/空格等分隔符，用于跨命名风格匹配。 */
    private String normalizeSwrlClassName(String name) {
        if (name == null) return "";
        String s = name.trim();
        if (s.startsWith(":")) s = s.substring(1);
        int idx = Math.max(s.lastIndexOf('#'), s.lastIndexOf('/'));
        if (idx >= 0 && idx < s.length() - 1) s = s.substring(idx + 1);
        s = s.replace("_", "").replace("-", "").replace(" ", "").replace("·", "").replace(".", "");
        return s.toLowerCase(java.util.Locale.ROOT);
    }

    /** 把归一化名登记到「归一化名 → 类裸名」索引；同一归一化名对应多个类时标记为歧义。 */
    private void indexSwrlClassName(java.util.Map<String, String> normToBare,
                                    java.util.Set<String> ambiguousNorm,
                                    String name, String bare) {
        String norm = normalizeSwrlClassName(name);
        if (norm.isEmpty()) return;
        String prev = normToBare.putIfAbsent(norm, bare);
        if (prev != null && !prev.equals(bare)) {
            ambiguousNorm.add(norm);
        }
    }

    /** 把规则文本中某个类原子的谓词改写为目标类（同时兼容 :Name 与裸名 Name 两种写法）。 */
    private String rewriteRulePredicate(String text, String predicate, String target) {
        if (text == null || text.isBlank() || predicate == null || predicate.isBlank()) return text;
        return text.replaceAll("(?<![\\p{L}\\p{N}_:])" + java.util.regex.Pattern.quote(predicate) + "(\\s*\\()",
                ":" + java.util.regex.Matcher.quoteReplacement(target) + "$1");
    }

    /**
     * SWRL 规则 domain 一致性校验兜底（落库前告警，不阻断保存）。
     *
     * <p>generateSwrlImp/generateAtomTriple 只负责把 swrlRule 文本展开成 swrl:Imp，
     * 从不校验规则里引用的属性 domain 是否与 body 中 ClassAtom 声明的类一致。
     * prompts.py「自检2」仅在 prompt 层要求 LLM 自检，后端此前无任何 enforce，
     * 导致 domain 不匹配的规则被 Jena/Pellet 静默 0 条推断。此方法在保存前用
     * JSON 的 dataProperties/objectProperties 构建「属性→domain 类」映射，逐规则
     * 检查每个属性原子的主语变量类型是否落在该属性的 domain 内。</p>
     *
     * @param data 提取结果 JSON（含 classes/dataProperties/objectProperties/rules）
     * @return 告警信息列表（空表示全部通过）
     */
    @SuppressWarnings("unchecked")
    private List<String> validateSwrlDomainConsistency(Map<String, Object> data) {
        List<String> warnings = new java.util.ArrayList<>();

        // 1. 已知类名集合（裸 IRI）与类继承闭包（子类实例满足父类 domain）
        java.util.Set<String> knownClasses = new java.util.LinkedHashSet<>();
        List<Map<String, String>> classes = (List<Map<String, String>>) data.get("classes");
        if (classes != null) {
            for (Map<String, String> c : classes) {
                String n = bareIriName(safeString(((java.util.Map<?, ?>) c).get("iri")));
                if (!n.isBlank()) knownClasses.add(n);
            }
        }
        java.util.Map<String, java.util.Set<String>> classAncestors = buildClassAncestorClosure(data);

        // 2. 属性 domain 映射（裸 IRI → domain 类集合），数据属性 + 对象属性都算
        java.util.Map<String, java.util.Set<String>> propDomains = new java.util.LinkedHashMap<>();
        collectPropDomains((List<Map<String, String>>) data.get("dataProperties"), propDomains);
        collectPropDomains((List<Map<String, String>>) data.get("objectProperties"), propDomains);

        // 3. 逐规则校验
        List<Map<String, Object>> rules = (List<Map<String, Object>>) data.get("rules");
        if (rules == null || rules.isEmpty()) return warnings;

        int idx = 0;
        for (Map<String, Object> rule : rules) {
            idx++;
            String swrlRule = rule.get("swrlRule") != null ? rule.get("swrlRule").toString() : "";
            if (swrlRule.isBlank()) continue;
            String ruleName = rule.get("name") != null ? rule.get("name").toString()
                    : (rule.get("label") != null ? rule.get("label").toString()
                    : (rule.get("iri") != null ? rule.get("iri").toString() : "Rule" + idx));

            // 3a. 收集 body 侧 ClassAtom → 变量类型绑定（head 的类原子通常表示新建个体，不参与 domain 校验）
            java.util.Map<String, java.util.Set<String>> varTypes = new java.util.LinkedHashMap<>();
            String[] parts = swrlRule.split("->|→|=>");
            String bodyText = parts.length > 0 ? parts[0].trim() : "";
            for (String atom : parseSwrlAtoms(bodyText)) {
                String[] pa = splitPredicateArgs(atom);
                if (pa == null) continue;
                String pred = bareIriName(pa[0]);
                if (knownClasses.contains(pred) && !pa[1].isBlank()) {
                    String var = varNameOf(pa[1].split("\\s*,\\s*")[0]);
                    if (var != null) {
                        varTypes.computeIfAbsent(var, k -> new java.util.LinkedHashSet<>()).add(pred);
                    }
                }
            }

            // 3b. 检查 body + head 中每个属性原子的 domain 匹配
            for (String side : parts) {
                for (String atom : parseSwrlAtoms(side)) {
                    String[] pa = splitPredicateArgs(atom);
                    if (pa == null) continue;
                    String pred = bareIriName(pa[0]);
                    java.util.Set<String> domains = propDomains.get(pred);
                    if (domains == null || domains.isEmpty()) continue; // 非已知属性或属性无 domain，跳过
                    String[] args = pa[1].split("\\s*,\\s*");
                    String var = varNameOf(args[0]);
                    if (var == null) continue; // arg1 为字面量等异常情况，跳过

                    java.util.Set<String> bound = varTypes.get(var);
                    if (bound == null || bound.isEmpty()) {
                        warnings.add(String.format("规则「%s」: 属性 :%s(domain=%s) 的主语变量 ?%s 在 body 中未声明类型(缺少对应 ClassAtom)",
                                ruleName, pred, joinDomains(domains), var));
                        continue;
                    }
                    boolean matched = bound.stream()
                            .anyMatch(t -> isClassCoveredByDomains(t, domains, classAncestors));
                    if (!matched) {
                        warnings.add(String.format("规则「%s」: 属性 :%s(domain=%s) 用于变量 ?%s(类型=%s)，domain 不匹配",
                                ruleName, pred, joinDomains(domains), var, joinDomains(bound)));
                    }
                }
            }

            // 3c. DL-safe 检查：Head 中出现的变量必须都在 Body 中出现（否则规则无法触发/解析失败）
            String headText = parts.length > 1 ? parts[1].trim() : "";
            java.util.Set<String> bodyVars = new java.util.LinkedHashSet<>();
            java.util.Set<String> headVars = new java.util.LinkedHashSet<>();
            for (String atom : parseSwrlAtoms(bodyText)) bodyVars.addAll(collectAtomVars(atom));
            for (String atom : parseSwrlAtoms(headText)) headVars.addAll(collectAtomVars(atom));
            java.util.Set<String> headOnly = new java.util.LinkedHashSet<>(headVars);
            headOnly.removeAll(bodyVars);
            for (String v : headOnly) {
                warnings.add(String.format("规则「%s」: 变量 ?%s 出现在 Head 但未在 Body 中绑定（违反 DL-safe，规则无法执行）", ruleName, v));
            }

            // 3d. 反模式检测：swrlb 比较类 builtin 的同变量自比较（恒假/恒真死规则），如 notEqual(?x, ?x) / equal(?x, ?x)。
            //    仅比较类 builtin 才有「自比较」语义；算术/字符串等 builtin 的 arg0 是输出参数，
            //    与 arg1 同名不代表自比较（如 swrlb:multiply(?x, ?x, 2) 是 ?x = ?x*2，非恒真/恒假）。
            java.util.Set<String> comparisonBuiltins = java.util.Set.of(
                    "swrlb:equal", "swrlb:notEqual", "swrlb:lessThan", "swrlb:greaterThan",
                    "swrlb:lessThanOrEqual", "swrlb:greaterThanOrEqual");
            java.util.Set<String> alwaysFalseBuiltins = java.util.Set.of(
                    "swrlb:notEqual", "swrlb:lessThan", "swrlb:greaterThan");
            for (String side : parts) {
                for (String atom : parseSwrlAtoms(side)) {
                    String[] pa = splitPredicateArgs(atom);
                    if (pa == null || !comparisonBuiltins.contains(pa[0])) continue;
                    String[] args = pa[1].split("\\s*,\\s*");
                    if (args.length < 2) continue;
                    String a0 = varNameOf(args[0]);
                    String a1 = varNameOf(args[1]);
                    if (a0 != null && a0.equals(a1)) {
                        boolean alwaysFalse = alwaysFalseBuiltins.contains(pa[0]);
                        warnings.add(String.format("规则「%s」: builtin %s(%s, %s) 为同一变量自比较（%s），%s",
                                ruleName, pa[0], args[0].trim(), args[1].trim(),
                                alwaysFalse ? "恒假" : "恒真",
                                alwaysFalse ? "规则永不触发" : "条件退化为恒真"));
                    }
                }
            }

            // 3e. DL-safe 检查：Body 中仅出现在 swrlb 内置函数、却从未被类/属性原子绑定的变量
            //   （如 swrlb:greaterThan(?val, ?threshold) 的 ?threshold，或 swrlb:lessThan(?usage, ?previousUsage)
            //    的 ?previousUsage），SWRL builtin 不会绑定变量，导致规则永远无法触发。
            java.util.Set<String> bodyBoundVars = new java.util.LinkedHashSet<>();
            java.util.Set<String> bodyBuiltinVars = new java.util.LinkedHashSet<>();
            // ★ builtin 输出参数（如 swrlb:subtract(?d, ?jx, 1) 的 ?d）由 builtin 绑定，视作已绑定。
            //   否则 ?d 后续被 swrlb:equal(?d, ?jy) 等消费时会被误报为「仅出现在 builtin 中」。
            java.util.Set<String> builtinOutputVars = new java.util.LinkedHashSet<>();
            for (String atom : parseSwrlAtoms(bodyText)) {
                String[] pa = splitPredicateArgs(atom);
                if (pa == null) continue;
                java.util.Set<String> vars = collectAtomVars(atom);
                if (pa[0].startsWith("swrlb:")) {
                    // ★ builtin 的「输出参数」不是未绑定变量：swrlb:add/subtract/multiply/divide
                    //   等第 1 个参数由 builtin 写入（如 swrlb:subtract(?loss, ?i, ?o) 绑定 ?loss），
                    //   旧逻辑把它当「仅出现在 builtin 中」误报 DL-safe 违规（1713 里 6 条即为误报）。
                    if (SWRL_BUILTIN_OUTPUT_ARG0.contains(pa[0])) {
                        String[] args = pa[1].split("\\s*,\\s*");
                        String outVar = args.length > 0 ? varNameOf(args[0]) : null;
                        if (outVar != null) {
                            vars.remove(outVar);
                            builtinOutputVars.add(outVar);
                        }
                    }
                    bodyBuiltinVars.addAll(vars);
                } else {
                    bodyBoundVars.addAll(vars);
                }
            }
            java.util.Set<String> unboundBody = new java.util.LinkedHashSet<>(bodyBuiltinVars);
            unboundBody.removeAll(bodyBoundVars);
            unboundBody.removeAll(builtinOutputVars);
            for (String v : unboundBody) {
                warnings.add(String.format("规则「%s」: 变量 ?%s 仅出现在 body 的 swrlb 内置函数中、未被类/属性原子绑定（违反 DL-safe，规则无法执行）",
                        ruleName, v));
            }
        }
        return warnings;
    }

    /** 收集属性 domain：按属性裸 IRI 分组，累积其所有 domain 类（同名属性跨类合并） */
    private void collectPropDomains(List<Map<String, String>> props,
                                    java.util.Map<String, java.util.Set<String>> propDomains) {
        if (props == null) return;
        for (Map<String, String> p : props) {
            String iri = bareIriName(safeString(((java.util.Map<?, ?>) p).get("iri")));
            if (iri.isBlank()) continue;
            String domain = safeString(((java.util.Map<?, ?>) p).get("domain"));
            java.util.Set<String> domains = propDomains.computeIfAbsent(iri, k -> new java.util.LinkedHashSet<>());
            addDomainClasses(domains, domain);
        }
    }

    /** 从 domain 表达式（单个 :Class 或 [ owl:unionOf (:A :B) ]）中提取类名；返回是否匹配到至少一个类名 */
    private boolean addDomainClasses(java.util.Set<String> out, String domainExpr) {
        if (domainExpr == null || domainExpr.isBlank()) return false;
        boolean matched = false;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(:[A-Za-z_][\\w\\-]*|prop:[A-Za-z_][\\w\\-]*|http://[^\\s)]+#[\\w\\-]+)")
                .matcher(domainExpr);
        while (m.find()) {
            String n = bareIriName(m.group(1));
            if (!n.isBlank()) { out.add(n); matched = true; }
        }
        return matched;
    }

    /** 拆分原子为 [谓词, 参数串]，如 "swrlb:lessThan(?x, 50)" → ["swrlb:lessThan", "?x, 50"] */
    private String[] splitPredicateArgs(String atom) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^([\\w:]+)\\s*\\(([^)]*)\\)").matcher(atom.trim());
        if (!m.find()) return null;
        return new String[]{ m.group(1), m.group(2).trim() };
    }

    /** 取变量名（去掉 ? / var: 前缀），非变量返回 null */
    private String varNameOf(String arg) {
        String s = arg.trim();
        if (s.startsWith("?")) return s.substring(1);
        if (s.startsWith("var:")) return s.substring(4);
        return null;
    }

    /** 提取 atom 字符串中的所有变量名（含 property/builtin 参数），去 ? / var: 前缀 */
    private java.util.Set<String> collectAtomVars(String atom) {
        java.util.Set<String> vars = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\?(\\w[\\w-]*)|var:(\\w[\\w-]*)").matcher(atom);
        while (m.find()) {
            vars.add(m.group(1) != null ? m.group(1) : m.group(2));
        }
        return vars;
    }

    /** IRI → 裸名（去 : / prop: / 完整 URI 前缀），用于与 swrlRule 中的谓词名比对 */
    private String bareIriName(String iri) {
        if (iri == null) return "";
        // 兼容 <IRI> 写法：先剥尖括号，否则命名空间替换后残留 <Student>，与规则裸名 Student 匹配不上
        String cleaned = iri.trim();
        if (cleaned.startsWith("<") && cleaned.endsWith(">")) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).trim();
        }
        return cleaned
                .replace("http://data2ontology.local/vocab/", "")
                .replace("http://data2ontology.local/ontology/", "")
                .replace("http://ontomind.org/ontology#", "")
                .replaceFirst("^prop:", "")
                .replaceFirst("^:", "");
    }

    /** 从 JSON 的 objectProperties/dataProperties 列表收集属性裸名集合（用于 SWRL 原子类型权威判定） */
    @SuppressWarnings("unchecked")
    private java.util.Set<String> collectPropBareNamesFromData(Map<String, Object> data, String key) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        List<Map<String, String>> props = (List<Map<String, String>>) data.get(key);
        if (props == null) return names;
        for (Map<String, String> p : props) {
            Object iriRaw = ((java.util.Map<?, ?>) p).get("iri");
            String iri = safeString(iriRaw);
            if (iri.startsWith("<") && iri.endsWith(">")) iri = iri.substring(1, iri.length() - 1);
            String bare = bareIriName(iri);
            if (!bare.isEmpty()) names.add(bare);
        }
        return names;
    }

    /** 从 TTL 文本中收集某类 owl 属性声明的裸名集合（如 owl:ObjectProperty / owl:DatatypeProperty） */
    private java.util.Set<String> collectPropBareNamesFromTtl(String ttlContent, String owlPropType) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        if (ttlContent == null || ttlContent.isBlank()) return names;
        // 用 (\S+) 而非 ([^\s;.])：完整 IRI（如 data2ontology.local 里的 .）不能被 . 截断；
        // 用 \b 而非 [;.] 结尾：兼容「多谓词续行」格式（a owl:ObjectProperty 后紧跟换行而非 ;）
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                "(\\S+)\\s+a\\s+" + java.util.regex.Pattern.quote(owlPropType) + "\\b");
        java.util.regex.Matcher m = p.matcher(ttlContent);
        while (m.find()) {
            String iri = m.group(1).trim();
            if (iri.startsWith("<") && iri.endsWith(">")) iri = iri.substring(1, iri.length() - 1);
            String bare = bareIriName(iri);
            if (!bare.isEmpty()) names.add(bare);
        }
        return names;
    }

    private String joinDomains(java.util.Set<String> set) {
        return set == null || set.isEmpty() ? "无" : String.join("/", set);
    }

    /** 将 SWRL domain 校验告警写入日志并追加为 TTL 注释块（不阻断保存） */
    private String surfaceSwrlDomainWarnings(String ttlContent, List<String> warnings) {
        if (warnings == null || warnings.isEmpty()) return ttlContent;
        for (String w : warnings) log.warn("[SWRL domain校验] {}", w);
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n# === SWRL domain 一致性校验告警（后端兜底，不阻断保存） ===\n");
        for (String w : warnings) sb.append("# ").append(w.replace("\n", " ")).append("\n");
        return ttlContent.trim() + sb.toString();
    }

    /**
     * 构建 RDF List 的 Turtle 表示
     * 例如: ( :Atom1 :Atom2 :Atom3 )
     */
    private String buildRdfList(List<String> atoms, int ruleIndex, String side) {
        if (atoms.isEmpty()) return "rdf:nil";
        StringBuilder list = new StringBuilder("(");
        for (int i = 0; i < atoms.size(); i++) {
            if (i > 0) list.append(" ");
            list.append(":Atom_").append(ruleIndex).append("_").append(side).append(i);
        }
        list.append(")");
        return list.toString();
    }

    /**
     * 生成单个 SWRL 原子的三元组声明
     */
    private String generateAtomTriple(int ruleIndex, String side, int atomIndex, String atomText,
                                       Set<String> classIris, Set<String> dataPropIris,
                                       Set<String> individualVars,
                                       java.util.Set<String> objectPropBareNames,
                                       java.util.Set<String> dataPropBareNames) {
        StringBuilder sb = new StringBuilder();
        String atomIri = ":Atom_" + ruleIndex + "_" + side + atomIndex;

        // 解析原子: Name(?arg1, ?arg2, ...) 支持冒号前缀如 swrlb:lessThan, :hasScore
        java.util.regex.Pattern atomPattern = java.util.regex.Pattern.compile("^([\\w:]+)\\s*\\(([^)]*)\\)");
        java.util.regex.Matcher matcher = atomPattern.matcher(atomText.trim());
        if (!matcher.find()) {
            return "";
        }

        String predicateName = matcher.group(1);  // 如 "swrlb:lessThan", ":Student", "hasScore"
        String argsStr = matcher.group(2).trim();
        String[] args = argsStr.split("\\s*,\\s*");

        // 去掉前导冒号获取短名（用于 IRI 引用）
        String bareName = predicateName.startsWith(":") ? predicateName.substring(1) : predicateName;
        String iriRef = ":" + bareName;  // 使用默认命名空间前缀 :

        // ★ 内置函数检测：带前缀的冒号表示法（swrlb:xxx, ontomind:xxx 等），
        //    :Name 格式（前缀为空）是类/属性 IRI，不视为内置函数
        int colonIdx = predicateName.indexOf(':');
        boolean isBuiltin = colonIdx > 0;

        if (isBuiltin) {
            // 内置函数: swrlb:lessThan(?score, 50) 或 ontomind:equal(?val, "x")
            String builtinPrefix = predicateName.substring(0, colonIdx);
            String builtinFunc = predicateName.substring(colonIdx + 1);
            sb.append(atomIri).append(" a swrl:BuiltinAtom ;\n");
            sb.append("    swrl:builtin ").append(builtinPrefix).append(":").append(builtinFunc).append(" ;\n");
            sb.append("    swrl:arguments ");
            sb.append(buildRdfListForArgs(args, ruleIndex, side, atomIndex));
            sb.append(" .\n\n");
        } else {
            // 判断是类原子还是属性原子
            // 类名以大写字母开头（Student, :Student），属性名以小写开头（hasScore, :hasScore）
            boolean isClassAtom = Character.isUpperCase(bareName.codePointAt(0))
                    && args.length >= 1;

            if (isClassAtom) {
                // 类原子: ClassName(?x) -> ClassAtom
                sb.append(atomIri).append(" a swrl:ClassAtom ;\n");
                sb.append("    swrl:classPredicate ").append(iriRef).append(" ;\n");
                sb.append("    swrl:argument1 var:").append(safeVarName(args[0])).append(" .\n\n");
            } else {
                // 属性原子: hasX(?x, ?y) 或 :hasX(?x, "literal")
                // 判断是数据属性还是对象属性：
                //   1) argument2 是字面量 → 数据属性；
                //   2) argument2 是变量时，若其为「个体变量」(ClassAtom 主语) → 对象属性；
                //      否则视为数据值变量 → 数据属性。
                boolean isDatavalued = false;
                if (args.length >= 2) {
                    String arg2 = args[1].trim();
                    String arg2var = varNameOf(arg2);
                    // ★ P0：权威属性类型判定优先 —— 查本体真实声明（objectProperties/dataProperties），
                    //   避免无 ClassAtom 规则中对象属性被误判为 DatavaluedPropertyAtom 导致规则 0 触发。
                    if (objectPropBareNames != null && objectPropBareNames.contains(bareName)) {
                        isDatavalued = false; // 对象属性
                    } else if (dataPropBareNames != null && dataPropBareNames.contains(bareName)) {
                        isDatavalued = true; // 数据属性
                    } else if (arg2var == null) {
                        isDatavalued = true; // 字面量参数 → 数据属性
                    } else if (individualVars != null && !individualVars.isEmpty()) {
                        // 个体变量 → 对象属性(IndividualPropertyAtom)，否则数据属性
                        isDatavalued = !individualVars.contains(arg2var);
                    } else if (dataPropIris != null) {
                        // 回退：无个体变量信息时，按已知数据属性列表判断（兼容旧逻辑）
                        for (String dp : dataPropIris) {
                            if (dp.endsWith(":" + bareName) || dp.equalsIgnoreCase(iriRef)) {
                                isDatavalued = true;
                                break;
                            }
                        }
                    }
                }

                String atomType = isDatavalued ? "swrl:DatavaluedPropertyAtom" : "swrl:IndividualPropertyAtom";
                sb.append(atomIri).append(" a ").append(atomType).append(" ;\n");
                sb.append("    swrl:propertyPredicate ").append(iriRef).append(" ;\n");
                if (args.length >= 1) {
                    sb.append("    swrl:argument1 var:").append(safeVarName(args[0])).append(" ;\n");
                }
                if (args.length >= 2) {
                    String arg2 = args[1].trim();
                    if (arg2.startsWith("?")) {
                        sb.append("    swrl:argument2 var:").append(safeVarName(arg2)).append(" .\n\n");
                    } else {
                        // ★ typed literal（"2024-01-01"^^xsd:date 等）须原样保留 datatype，
                        //   不能走 extractLiteralValue（它只认纯字符串，会把 typed literal 二次转义）
                        String typed = emitTypedLiteral(arg2);
                        if (typed != null) {
                            sb.append("    swrl:argument2 ").append(typed).append(" .\n\n");
                        } else {
                            // 字面量值：自动判断类型 → 整数bare / 小数typed / 字符串quoted
                            String val = extractLiteralValue(arg2);
                            if (val.matches("-?\\d+")) {
                                // 整数: 5, 100, -60 → bare (Jena 默认 xsd:integer)
                                sb.append("    swrl:argument2 ").append(val).append(" .\n\n");
                            } else if (val.matches("-?\\d+\\.\\d+")) {
                                // 小数: 0.1, 1.5 → typed xsd:decimal
                                sb.append("    swrl:argument2 \"").append(val).append("\"^^xsd:decimal .\n\n");
                            } else {
                                sb.append("    swrl:argument2 \"").append(escapeTurtle(val)).append("\" .\n\n");
                            }
                        }
                    }
                } else {
                    sb.append("    swrl:argument2 \"\" .\n\n");
                }
            }
        }

        return sb.toString();
    }

    /** 从参数中提取字面量值（去除引号） */
    private String extractLiteralValue(String arg) {
        String trimmed = arg.trim();
        if ((trimmed.startsWith("\"") && trimmed.endsWith("\""))
                || (trimmed.startsWith("'") && trimmed.endsWith("'"))) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * 识别 Turtle typed literal（{@code "lexical"^^datatype}），返回其规范化表示；非 typed literal 返回 null。
     *
     * <p>修复点：{@link #extractLiteralValue} 只认「引号包裹的纯字符串」，会把 {@code "1"^^xsd:long}
     * 整段当字符串，再经 {@link #escapeTurtle} 二次转义成 {@code "\"1\"^^xsd:long"}，导致
     * swrlx:dateAdd 收到 string 而非 long，日期加法失败/算错、规则 0 命中。
     */
    private String emitTypedLiteral(String arg) {
        if (arg == null) return null;
        String t = arg.trim();
        if (t.length() < 4 || !t.startsWith("\"")) return null;
        // 用 lastIndexOf：词法形式内部若含 "^^"（如 "a^^b"）时，真正的类型分隔符是最后一个 "^^"
        int sep = t.lastIndexOf("^^");
        if (sep <= 1) return null;
        String lex = t.substring(0, sep).trim();
        String type = t.substring(sep + 2).trim();
        if (!lex.endsWith("\"")) return null; // 词法形式必须是闭合引号
        if (type.isEmpty() || type.contains(" ") || type.contains("\"")) return null;
        return lex + "^^" + type;
    }

    /**
     * 为 swrl:BuiltinAtom 构建参数 RDF List
     * 变量引用为 var:xxx，字面量值直接内联（纯数字 → bare integer，字符串 → quoted literal）
     */
    private String buildRdfListForArgs(String[] args, int ruleIndex, String side, int atomIndex) {
        StringBuilder list = new StringBuilder("(");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) list.append(" ");
            String arg = args[i].trim();
            if (arg.startsWith("?")) {
                list.append("var:").append(safeVarName(arg));
            } else {
                // ★ typed literal（"1"^^xsd:long / "days" 等）须原样保留 datatype，
                //   不能走 extractLiteralValue（它只认纯字符串，会把 typed literal 二次转义成 "\"1\"^^xsd:long"）
                String typed = emitTypedLiteral(arg);
                if (typed != null) {
                    list.append(typed);
                } else {
                    // 字面量值直接内联，不再生成 :Arg_* IRI 包装
                    // ★ 自动判断数值类型：整数→xsd:integer，小数→xsd:decimal，其他→xsd:string
                    String val = extractLiteralValue(arg);
                    if (val.matches("-?\\d+")) {
                        // 整数: 5, -60, 1000
                        list.append("\"").append(val).append("\"^^xsd:integer");
                    } else if (val.matches("-?\\d+\\.\\d+")) {
                        // 小数: 0.1, 1.5, -3.14
                        list.append("\"").append(val).append("\"^^xsd:decimal");
                    } else {
                        // 字符串: "001", "人工巡视"
                        list.append("\"").append(escapeTurtle(val)).append("\"");
                    }
                }
            }
        }
        list.append(")");
        return list.toString();
    }

    /**
     * 安全的变量名（去掉 ? 前缀）
     */
    private String safeVarName(String var) {
        if (var.startsWith("?")) {
            var = var.substring(1);
        }
        return var;
    }

    /**
     * 转义 Turtle 字符串中的特殊字符
     */
    private String escapeTurtle(String str) {
        if (str == null) return "";
        return str.replace("\\", "\\\\")
                  .replace("\"", "\\\"")
                  .replace("\n", "\\n")
                  .replace("\r", "\\r")
                  .replace("\t", "\\t");
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/regenerate-ttl")
    @Operation(summary = "增量更新 TTL 文件", description = "基于数据库精修数据，在原始 TTL 文件上增量更新，保留原始格式、顺序和注释")
    public Result<Void> regenerateTtl(@PathVariable String id) {
        try {
            Ontology ontology = ontologyService.findById(id);
            List<ObjectType> objectTypes = ontologyService.findObjectTypes(id);
            List<LinkType> linkTypes = ontologyService.findLinkTypes(id);

            // 构建 TTL 文件路径
            Path ttlPath;
            if (ontology.getTtlPath() != null && !ontology.getTtlPath().isBlank()) {
                ttlPath = Paths.get(ontology.getTtlPath());
            } else {
                ttlPath = Paths.get(storageBaseDir, "ttl", id + ".ttl");
                ontology.setTtlPath(ttlPath.toString());
                ontologyService.update(id, ontology);
            }

            String ttlContent;
            String originalAxiomsSection = null;
            if (Files.exists(ttlPath)) {
                // 已有 TTL 文件：读取并在原始内容上增量更新
                ttlContent = new String(Files.readAllBytes(ttlPath), StandardCharsets.UTF_8);
                // ★ axioms 段不存 DB，重建后需从旧文件继承
                originalAxiomsSection = extractAxiomsSection(ttlContent);
                String originalTtlForFallback = ttlContent;
                ttlContent = mergeTtlIncremental(ttlContent, ontology, objectTypes, linkTypes);

                // ★ 合并后一致性校验：若增量合并丢失了属性/类声明，保留原始 TTL 无损回退
                int ttlObjPropCount = countPatternInTtl(ttlContent, "owl:ObjectProperty")
                        + countPatternInTtl(ttlContent, "owl#ObjectProperty");
                long dbObjPropCount = linkTypes.stream()
                        .filter(lt -> lt.getIri() != null && !lt.getIri().isBlank()
                                && !isXsdDatatypeRange(lt.getTargetType()))
                        .count();
                int ttlClassCount = countPatternInTtl(ttlContent, "owl:Class")
                        + countPatternInTtl(ttlContent, "owl#Class");
                long dbClassCount = objectTypes.stream()
                        .filter(ot -> ot.getIri() != null && !ot.getIri().isBlank())
                        .count();
                if ((dbObjPropCount > 0 && ttlObjPropCount == 0) || (dbClassCount > 0 && ttlClassCount == 0)) {
                    log.warn("regenerateTtl: mergeTtlIncremental 合并后 TTL 丢失声明 (TTL类={} DB类={}, TTL对象属性={} DB对象属性={})，" +
                            "保留原始 TTL 无损回退（不再全量重建）", ttlClassCount, dbClassCount, ttlObjPropCount, dbObjPropCount);
                    ttlContent = originalTtlForFallback;
                }
            } else {
                // 无 TTL 文件：从数据库数据全新生成
                ttlContent = buildTtlFromScratch(ontology, objectTypes, linkTypes);
            }

            // ★ SWRL 段以 DB 中的 BusinessRule 为权威来源（规则编辑器/补全/重新提取都改 DB，
            //    TTL 只是派生产物）。避免增量合并保留 TTL 文件里已截断/过期的旧 SWRL 段，
            //    例如旧 prompt 生成的缺少 hasScore/swrlb 内置函数条件的规则，导致推理被判为 BC、
            //    实例化命中显示为 "-"。
            ttlContent = regenerateSwrlSection(ttlContent, id);

            // ★ owl:propertyChainAxiom 以 DB LinkType.propertyChain 为权威来源兜底：
            //   增量合并路径可能保留原始对象属性块（若原始块本就缺属性链），全量重建虽已输出，
            //   但统一在此按 DB 补回，避免属性链在增量更新后再次丢失。
            ttlContent = ensurePropertyChainsFromDb(ttlContent, linkTypes);
            // ★ axioms 段继承
            ttlContent = restoreAxiomsSection(ttlContent, originalAxiomsSection);

            Files.createDirectories(ttlPath.getParent());
            Files.writeString(ttlPath, ttlContent, StandardCharsets.UTF_8);

            ontology.setTtlGeneratedAt(LocalDateTime.now());
            ontologyService.update(id, ontology);
            ttlArchiveService.archiveFromFile(ontology);

            log.info("TTL 文件增量更新成功: {} ({} 个类, {} 个对象属性, {} bytes)",
                    id, objectTypes.size(), linkTypes.size(), ttlContent.length());
            return Result.success();
        } catch (Exception e) {
            log.error("增量更新 TTL 失败: id={}, error={}", id, e.getMessage(), e);
            return Result.error("增量更新 TTL 失败: " + e.getMessage());
        }
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping(value = "/{id}/fill-swrl", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "补全 SWRL 规则表达式", description = "对缺乏结构化 SWRL 表达式的规则，调用 LLM 批量生成补全，SSE 流式返回进度")
    public SseEmitter fillSwrlExpressions(@PathVariable String id,
            @RequestParam(required = false) String providerId,
            @RequestParam(required = false) String modelId) {
        SseEmitter emitter = new SseEmitter(900_000L); // 15 分钟超时（配合 SWRL 补全 600s LLM 超时 + TTL 同步）
        final String fillPid = providerId;
        final String fillMid = modelId;
        new Thread(() -> {
            try {
                java.util.function.Consumer<String> progress = msg -> {
                    log.info(msg);
                    try { emitter.send(SseEmitter.event().name("progress").data(msg)); } catch (IOException ignored) {}
                };
                java.util.List<BusinessRule> empty = ruleService.findByOntologyId(id).stream()
                    .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                    .filter(r -> {
                        String swrl = r.getSwrlRule();
                        // 1) 完全没有表达式 → 需要补全
                        if (swrl == null || swrl.isBlank()) return true;
                        // 2) 没有变量模式 (?  → 不是有效 SWRL → 需要补全
                        if (!swrl.contains("(?")) return true;
                        // 3) 有变量模式但使用了中文作为 atom 名 → 仍需补全
                        //    去除引号内字符串值后，若仍有中文字符，说明中文被用作 atom 名称（非字符串值）
                        String stripped = swrl.replaceAll("\"[^\"]*\"", "");
                        return stripped.codePoints().anyMatch(cp ->
                            (cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0x3400 && cp <= 0x4DBF));
                    })
                    .collect(java.util.stream.Collectors.toList());
                if (empty.isEmpty()) { progress.accept("无待补全规则"); emitter.send(SseEmitter.event().name("complete").data("无待补全规则")); emitter.complete(); return; }
                com.ontomind.modelconfig.model.ModelProvider provider = null;
                if (fillPid != null && !fillPid.isBlank()) {
                    provider = modelProviderRepository.findById(fillPid).orElse(null);
                }
                if (provider == null) {
                    provider = modelProviderRepository.findFirstByStatusOrderByCreatedAtDesc(
                        com.ontomind.modelconfig.model.ModelProvider.ProviderStatus.ACTIVE).orElse(null);
                }
                if (provider == null) { progress.accept("错误: 无活跃模型"); emitter.send(SseEmitter.event().name("error").data("无活跃模型")); emitter.complete(); return; }
                com.ontomind.modelconfig.model.ModelConfig config = null;
                if (fillMid != null && !fillMid.isBlank() && fillPid != null && !fillPid.isBlank()) {
                    config = modelConfigRepository.findByProviderIdAndModelId(fillPid, fillMid).orElse(null);
                }
                if (config == null) {
                    java.util.List<com.ontomind.modelconfig.model.ModelConfig> configs = modelConfigRepository
                        .findByProviderIdOrderByCreatedAt(provider.getId());
                    if (configs != null) {
                        config = configs.stream().filter(c -> !isEmbeddingModel(c)).findFirst().orElse(null);
                    }
                }
                if (config == null) { progress.accept("错误: 无模型配置"); emitter.send(SseEmitter.event().name("error").data("无模型配置")); emitter.complete(); return; }
                String apiUrl = provider.getApiUrl().trim().replaceAll("^(https?://)+", "$1").replaceAll("/$", "").replaceAll("/responses$", "");
                if (!apiUrl.endsWith("/chat/completions")) apiUrl += "/chat/completions";
                String apiKey = provider.getApiKey() != null ? provider.getApiKey() : "";
                progress.accept("SWRL补全启动: 模型=" + config.getModelId() + ", 共" + empty.size() + "条, maxTokens=" + config.getMaxTokens());
                int batchSize = 50;
                int totalBatches = (empty.size() + batchSize - 1) / batchSize;
                int totalMatched = 0;
                final String fillVocab = buildSwrlVocabularyFromDb(id);
                final java.util.Set<String> fillKnownNames = loadSwrlKnownNames(id);
                final java.util.Map<String, Object> fillDomainIndex = loadSwrlDomainIndex(id);
                final java.util.Map<String, java.util.Set<String>> fillPropDomains =
                        (java.util.Map<String, java.util.Set<String>>) fillDomainIndex.get("propDomains");
                final java.util.Map<String, String> fillClassParents =
                        (java.util.Map<String, String>) fillDomainIndex.get("classParents");
                for (int i = 0; i < empty.size(); i += batchSize) {
                    int end = Math.min(i + batchSize, empty.size());
                    java.util.List<BusinessRule> batch = empty.subList(i, end);
                    int batchNum = (i/batchSize)+1;
                    progress.accept("批次" + batchNum + "/" + totalBatches + ": " + batch.size() + "条, 发送LLM请求...");
                    StringBuilder prompt = new StringBuilder(
                        fillVocab +
                        "为以下规则生成swrlRule表达式，输出JSON数组[{\"iri\":\"规则名称原文\",\"swrlRule\":\"表达式\"}]。iri必须原样复制下面每条\"IRI:\"后面的规则名称（中文等原样复制），禁止自行编造英文IRI。" +
                        "格式: 类IRI(?v) ^ 属性IRI(?v1,?v2) ^ swrlb:func(?a) -> 属性IRI(?v,\"val\")\n" +
                        "注意: 类IRI和属性IRI必须从上述词汇表中选取，禁止使用中文名称作为atom名；字符串值保留中文。\n" +
                        "注意: 对象属性必须按其(domain → range)用在对应的类实例上，数据属性必须匹配其数据类型（integer/double 等数值不加引号，string 加双引号）。\n" +
                        "注意: 类原子（单参数）只能使用「类IRI」；数据属性IRI/对象属性IRI 只能做双参数属性原子（属性IRI(?x,?值)）。严禁把数据属性IRI 写成单参数类原子（如 数据属性IRI(?x)），否则该原子展开成 rdf:type 数据属性、永远 0 命中。判据：atom 只有一个参数且名称在「数据属性IRI/对象属性IRI」段，就是错的，应改成属性原子并补值变量。\n" +
                        "注意: head 的主语变量必须在 body 里有对应类原子：如 -> inputPower(?loss,?v) 的 ?loss 必须有 TransformerAreaDailyLineLoss(?loss)；只通过对象属性引入（如 hasDailyLineLoss(?area,?loss)）不算。通过对象属性引入的用该属性 range 类补，通过数据属性引入的用该属性 domain 类补。\n" +
                        "注意: 属性 domain 约束（body/head 都查）：body 中属性原子的主语变量，其 ClassAtom 类必须落在该属性声明的 domain 内（词汇表里属性列在哪个类下、对象属性括号里的 domain→range）；不匹配时先通过对象属性关联到 domain 类，禁止对不匹配的类直接用该属性（否则永不命中）。head 结论属性必须已声明；复用跨类结论属性（如 ruleConclusion）时 body 必须用 ClassAtom 显式声明结论主语类（后端会把该主语类并入属性 union domain）。\n" +
                        "注意: 支持集合聚合（写在 body，须带 swrlb: 前缀，结果变量=第一个参数，必须等于 head 的 object，按 head 主语分组）：swrlb:count(?n)/swrlb:sum(?total,?score)/swrlb:avg(?avg,?score)/swrlb:mean(?m,?score)/swrlb:min(?mn,?score)/swrlb:max(?mx,?score)。例: Student(?x) ^ hasScore(?x,?score) ^ swrlb:sum(?total,?score) -> hasTotalScore(?x,?total)。被聚合值（sum/avg/mean/min/max 第二个参数）必须由 body 属性原子绑定，如 avg(?avg,?score) 须配 hasScore(?s,?score)，否则聚合 0 命中。聚合拿不到「零匹配/不存在」的 0：count 只对已存在的绑定计数，某实例零匹配时规则不触发、count 恒 ≥ 1，与 0 比较（如 swrlb:equal(?n,0)）恒 0 命中；要表达「没有记录」请预物化判别属性（如 hasXxxCount 落 0）再判 0，或降级留档。\n" +
                        "注意: 聚合结果变量（count/sum/avg/mean/min/max 的第一个参数）只能在 head 的 object 使用，严禁在 body 的 builtin（greaterThan/lessThan/equal 等）里比较或运算——body 阶段该变量是占位 0，比较恒假、规则恒 0 命中。需要阈值判断时必须拆两条规则：① 聚合规则把结果落到中间属性（如 hasXxxCount）；② 判定规则读该中间属性再比较。不要输出「聚合 + body 比较」的单条规则。\n" +
                        "注意: 支持日期时间运算（写在 body，须带 swrlx: 前缀，结果可绑定到新变量）：swrlx:dateAdd(?date,n,\"unit\",?result)（n 负=向前，unit=seconds/minutes/hours/days/weeks/months/years；下一天=swrlx:dateAdd(?d,1,\"days\",?next)、前一天=swrlx:dateAdd(?d,-1,\"days\",?prev)）、swrlx:dateDiff(?d1,?d2,?sec)、swrlx:now(?now)、swrlx:date(?y,?m,?d,?r)/swrlx:time(?h,?m,?s,?r)、swrlx:year/month/day/hour/minute/second(?date,?v)。兼容 xsd:date 与 xsd:dateTime。\n" +
                        "注意: head 只写规则真正推导/计算的新属性；禁止把 body 中读取的源属性（如 userNo/meterAssetNo/dataTime/areaCode/compMultiplier 等）原样复制到 head。异常/诊断类规则的 head 只写 abnormalType/analysisConclusion/disposalSuggestion/relatesToAbnormalDefinition 等结论属性；需要把源属性带到子类时应在实例化映射里完成，不要写进 SWRL head。\n\n");
                    for (BusinessRule r : batch)
                        prompt.append("IRI:").append(r.getName()).append("\n描述:").append(r.getDescription()!=null?r.getDescription():"").append("\n\n");
                    try {
                        String content = callSwrlCompletionLlm(apiUrl, apiKey, provider, config, prompt.toString());
                        if (content != null && !content.isBlank()) {
                            int js=content.indexOf("["), je=content.lastIndexOf("]");
                            if (js>=0 && je>js) {
                                java.util.List<java.util.Map<String,String>> results = objectMapper.readValue(content.substring(js,je+1), new com.fasterxml.jackson.core.type.TypeReference<java.util.List<java.util.Map<String,String>>>(){});
                                progress.accept("批次" + batchNum + ": LLM返回" + results.size() + "条结果");
                                int matched = 0;
                                for (java.util.Map<String,String> item : results) {
                                    String iri = item.get("iri") != null ? (String)item.get("iri") : (String)item.get("name");
                                    String swrl = (String)item.get("swrlRule");
                                    if (iri!=null && swrl!=null && !swrl.isBlank()) {
                                        // ★ 生成后自检：引用本体未声明的类/属性（对象属性名漂移等）会导致规则 0 命中，跳过并提示；
                                        //    词汇表加载失败（空集）时不做校验，避免误伤全部规则
                                        java.util.List<String> badAtoms = fillKnownNames.isEmpty() ? java.util.List.of() : swrlUnknownAtomNames(swrl, fillKnownNames);
                                        if (!badAtoms.isEmpty()) {
                                            progress.accept("批次" + batchNum + ": 规则'" + iri + "' 引用了本体不存在的名称 " + badAtoms + "，跳过（请核对对象属性/数据属性/类名）");
                                            continue;
                                        }
                                        java.util.List<String> fillDomainBad = swrlBodyDomainViolations(swrl, fillPropDomains, fillClassParents);
                                        if (!fillDomainBad.isEmpty()) {
                                            progress.accept("批次" + batchNum + ": 规则'" + iri + "' 属性 domain 不匹配 " + fillDomainBad + "，跳过（请改用该类的属性或先关联到 domain 类）");
                                            continue;
                                        }
                                        // 聚合自引用退化（sum/count/avg/... 结果写回被聚合的属性自身）→ 跳过，避免写入退化规则
                                        String selfRef = SwrlSyntaxValidator.detectSelfReferencingAggregate(swrl);
                                        if (selfRef != null) {
                                            progress.accept("批次" + batchNum + ": 规则'" + iri + "' " + selfRef + "，跳过（请修正 head 属性或主语）");
                                            continue;
                                        }
                                        // 聚合内置被聚合值变量未绑定（如 avg(?avg, ?score) 漏写 hasScore(?s, ?score)）→ 跳过，避免写入 0 命中规则
                                        String unboundAgg = SwrlSyntaxValidator.detectUnboundAggregateValue(swrl);
                                        if (unboundAgg != null) {
                                            progress.accept("批次" + batchNum + ": 规则'" + iri + "' " + unboundAgg + "，跳过（请补绑定被聚合值的属性原子）");
                                            continue;
                                        }
                                        // count 结果与 0 比较（count 恒 ≥ 1，与 0 比较恒 0 命中）→ 跳过，避免写入 0 命中规则
                                        String countZero = SwrlSyntaxValidator.detectCountZeroMatch(swrl);
                                        if (countZero != null) {
                                            progress.accept("批次" + batchNum + ": 规则'" + iri + "' " + countZero + "，跳过（请预物化判别属性或降级留档）");
                                            continue;
                                        }
                                        // 聚合结果变量在 body 里被比较（聚合结果只在 head 绑定，body 占位恒 0 命中）：
                                        // 自动拆成「计数规则（落中间属性）+ 判定规则（读中间属性再比较）」，避免直接丢弃。
                                        String aggCompared = SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl);
                                        if (aggCompared != null) {
                                            java.util.List<BusinessRule> fresh = ruleService.findByOntologyId(id).stream()
                                                .filter(r -> r.getType() == BusinessRule.RuleType.SWRL
                                                        && r.getName() != null && r.getName().equals(iri))
                                                .collect(java.util.stream.Collectors.toList());
                                            boolean split = false;
                                            for (BusinessRule r : fresh) {
                                                if (autoSplitAggregateComparisonRule(id, r, swrl)) split = true;
                                            }
                                            if (split) {
                                                matched++;
                                                progress.accept("批次" + batchNum + ": 规则'" + iri
                                                        + "' 已自动拆分为计数规则 + 判定规则");
                                            } else {
                                                progress.accept("批次" + batchNum + ": 规则'" + iri + "' "
                                                        + aggCompared + "，自动拆分失败，跳过");
                                            }
                                            continue;
                                        }
                                        java.util.List<BusinessRule> fresh = ruleService.findByOntologyId(id).stream()
                                            .filter(r->r.getType()==BusinessRule.RuleType.SWRL && r.getName()!=null && r.getName().equals(iri))
                                            .collect(java.util.stream.Collectors.toList());
                                        for (BusinessRule r : fresh) {
                                            r.setSwrlRule(swrl);
                                            // ★ 解析 SWRL 提取涉及的类和数据类型属性
                                            String[] involved = parseSwrlInvolved(swrl);
                                            r.setInvolvedClasses(involved[0]);
                                            r.setInvolvedDataProperties(involved[1]);
                                            ruleService.update(r.getId(),r); matched++;
                                        }
                                    }
                                }
                                totalMatched += matched;
                                progress.accept("批次" + batchNum + ": 匹配更新" + matched + "条 (累计" + totalMatched + "条)");
                            } else {
                                progress.accept("批次" + batchNum + ": 警告-响应中未找到JSON数组");
                            }
                        } else {
                            progress.accept("批次" + batchNum + ": 警告-LLM无有效正文(choices缺失或content为空)");
                        }
                        Thread.sleep(500);
                    } catch (Exception e) { progress.accept("批次" + batchNum + ": 异常-" + e.getMessage()); }
                }
                // ★ 补全后同步 SWRL 到 TTL 文件
                try { syncRulesToTtl(id); progress.accept("TTL文件同步完成"); }
                catch (Exception e) { progress.accept("TTL同步失败: " + e.getMessage()); }
                // ★ 再从 TTL 反查同步到 DB（确保 DB 中的 SWRL 表达式与 TTL rdfs:comment 一致）
                try { syncSwrlRules(id); progress.accept("DB规则同步完成"); }
                catch (Exception e) { progress.accept("DB同步失败: " + e.getMessage()); }
                progress.accept("SWRL补全完成: 累计更新" + totalMatched + "条规则");
                emitter.send(SseEmitter.event().name("complete").data("累计更新" + totalMatched + "条规则"));
                emitter.complete();
            } catch (Exception e) {
                log.warn("SWRL补全异常: {}", e.getMessage());
                try { emitter.send(SseEmitter.event().name("error").data(e.getMessage())); } catch (IOException ignored) {}
                emitter.completeWithError(e);
            }
        }, "swrl-fill-"+id.substring(0,8)).start();
        return emitter;
    }

    /**
     * 非流式调用 LLM /chat/completions 补全 SWRL 表达式（saveVersion 异步补全与 fill-swrl 端点共用）。
     * <p>尊重模型配置的思考开关（默认开启，保留推理思考）；显式 stream:false、content 为空时回退 reasoning_content；
     * 超时放宽到 600s（推理模型长思考会超过原来的 120s），超时不重试，仅对 5xx/连接异常重试 1 次。
     * @return 模型正文内容；200 但无有效正文时返回 null；重试耗尽后抛异常由调用方捕获。
     */
    private String callSwrlCompletionLlm(String apiUrl, String apiKey,
                                         com.ontomind.modelconfig.model.ModelProvider provider,
                                         com.ontomind.modelconfig.model.ModelConfig config,
                                         String prompt) throws Exception {
        java.util.Map<String, Object> req = new java.util.LinkedHashMap<>();
        req.put("model", config.getModelId());
        req.put("messages", java.util.List.of(java.util.Map.of("role", "user", "content", prompt)));
        req.put("max_tokens", config.getMaxTokens() != null ? config.getMaxTokens() : 65536);
        req.put("temperature", 0.1);
        req.put("stream", false);
        // 思考开关 + 强度：按供应商最新能力分流（DeepSeek/Qwen 可关，GLM/Kimi 常开）；超时已放宽以容纳更长思考时间。
        ReasoningConfigUtil.apply(req, provider.getType(),
                config.getThinkingEnabled(), config.getReasoningEffort());
        String jsonBody = objectMapper.writeValueAsString(req);
        Exception lastEx = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                java.net.http.HttpRequest httpReq = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(apiUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", ModelProvider.authHeaderValue(apiKey, provider.getAuthScheme()))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(jsonBody))
                    .timeout(java.time.Duration.ofSeconds(600)).build();
                java.net.http.HttpResponse<String> resp = LlmHttpClientFactory.clientFor(provider.getIgnoreSslErrors())
                        .send(httpReq, java.net.http.HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    java.util.Map<String, Object> rb = objectMapper.readValue(
                        resp.body(), new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {});
                    java.util.List<java.util.Map<String, Object>> choices =
                        (java.util.List<java.util.Map<String, Object>>) rb.get("choices");
                    if (choices != null && !choices.isEmpty()) {
                        java.util.Map<String, Object> msg = (java.util.Map<String, Object>) choices.get(0).get("message");
                        String content = (msg != null && msg.get("content") != null) ? (String) msg.get("content") : null;
                        if (content == null || content.isBlank()) {
                            content = (msg != null && msg.get("reasoning_content") != null) ? (String) msg.get("reasoning_content") : null;
                        }
                        return content;
                    }
                    return null;
                }
                lastEx = new RuntimeException("HTTP " + resp.statusCode() + ": "
                    + (resp.body() != null && resp.body().length() > 200 ? resp.body().substring(0, 200) : resp.body()));
                log.warn("SWRL补全 LLM 调用失败(第{}次): {}", attempt, lastEx.getMessage());
            } catch (java.net.http.HttpTimeoutException e) {
                // 超时不重试：推理模型可能仍在思考，重试不会更快，直接抛给调用方展示
                log.warn("SWRL补全 LLM 调用超时(第{}次): {}", attempt, e.getMessage());
                throw e;
            } catch (Exception e) {
                lastEx = e;
                log.warn("SWRL补全 LLM 调用异常(第{}次): {}", attempt, e.getMessage());
            }
            if (attempt < 2) {
                try { Thread.sleep(1500L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
        }
        throw lastEx != null ? lastEx : new RuntimeException("LLM 调用失败");
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/sync-swrl-rules")
    @Operation(summary = "从 TTL 文件同步 SWRL 规则到业务规则表", description = "解析本体 TTL 文件中的 swrl:Imp 规则，创建或更新 BusinessRule 实体")
    public Result<Map<String, Object>> syncSwrlRules(@PathVariable String id) {
        try {
            Ontology ontology = ontologyService.findById(id);

            Path ttlPath;
            if (ontology.getTtlPath() != null && !ontology.getTtlPath().isBlank()) {
                ttlPath = Paths.get(ontology.getTtlPath());
            } else {
                ttlPath = Paths.get(storageBaseDir, "ttl", id + ".ttl");
            }
            if (!Files.exists(ttlPath)) {
                return Result.error("TTL 文件不存在: " + ttlPath);
            }

            String ttlContent = Files.readString(ttlPath, StandardCharsets.UTF_8);
            ttlContent = TtlSyntaxFixer.fixAll(ttlContent);

            Model jenaModel = ModelFactory.createDefaultModel();
            jenaModel.read(new java.io.ByteArrayInputStream(ttlContent.getBytes(StandardCharsets.UTF_8)), null, "TURTLE");

            if (jenaModel.isEmpty()) {
                return Result.error("无法解析 TTL 文件");
            }

            // ★ 在删除旧规则前，保存现有的描述信息（按规则名称索引）
            java.util.Map<String, String> savedDescriptions = new java.util.LinkedHashMap<>();
            java.util.List<BusinessRule> oldRules = ruleService.findByOntologyId(id).stream()
                    .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                    .collect(java.util.stream.Collectors.toList());
            long swrlCountBefore = oldRules.size();
            for (BusinessRule oldRule : oldRules) {
                if (oldRule.getDescription() != null && !oldRule.getDescription().isBlank()
                        && oldRule.getName() != null && !oldRule.getName().isBlank()) {
                    savedDescriptions.put(oldRule.getName(), oldRule.getDescription());
                }
            }
            log.info("SWRL 同步前保存描述: {} 条有描述的旧规则", savedDescriptions.size());

            // ★ 检查 TTL 中是否真的有 SWRL 规则，避免 TTL 无 SWRL 时误删 JSON 元数据保存的规则
            String swrlNs = "http://www.w3.org/2003/11/swrl#";
            int ttlSwrlImpCount = jenaModel
                    .listResourcesWithProperty(org.apache.jena.vocabulary.RDF.type, jenaModel.getResource(swrlNs + "Imp"))
                    .toList().size();
            if (ttlSwrlImpCount == 0 && swrlCountBefore > 0) {
                log.info("SWRL 同步跳过: TTL 中无 SWRL 规则 (Imp=0)，保留 DB 中已有的 {} 条规则", swrlCountBefore);
                Map<String, Object> skipResult = new LinkedHashMap<>();
                skipResult.put("syncedCount", 0);
                skipResult.put("deletedCount", 0);
                skipResult.put("skipped", true);
                skipResult.put("reason", "TTL 中无 SWRL 规则，保留 DB 中已有规则");
                return Result.success(skipResult);
            }

            // ★ SWRL 数量差异告警：TTL 规则数远少于 DB 已有规则数时，可能是 TTL 丢失了规则
            if (ttlSwrlImpCount > 0 && swrlCountBefore > 0 && ttlSwrlImpCount < swrlCountBefore * 0.5) {
                log.warn("SWRL同步数量骤降: TTL swrl:Imp={}个, DB已有SWRL={}条, 差异={}. " +
                        "TTL可能丢失了部分规则，请检查TTL文件完整性。",
                        ttlSwrlImpCount, swrlCountBefore, swrlCountBefore - ttlSwrlImpCount);
            }

            int syncedCount = extractAndPersistSwrlRules(jenaModel, id);

            // 计算实际删除数：旧 SWRL 规则中 ID 已不存在的（本次同步真正删除的），
            // 复用 ID 的旧规则不计入删除（旧实现按 swrlCountBefore 全量计数，与 upsert 语义不符）
            java.util.Set<String> remainingSwrlIds = ruleService.findByOntologyId(id).stream()
                    .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                    .map(BusinessRule::getId)
                    .collect(java.util.stream.Collectors.toSet());
            int deletedCount = (int) oldRules.stream()
                    .filter(r -> !remainingSwrlIds.contains(r.getId()))
                    .count();

            // ★ 从旧规则恢复描述（按名称匹配）
            if (!savedDescriptions.isEmpty()) {
                int restoredCount = 0;
                java.util.List<BusinessRule> newRules = ruleService.findByOntologyId(id).stream()
                        .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                        .collect(java.util.stream.Collectors.toList());
                for (BusinessRule newRule : newRules) {
                    String oldDesc = savedDescriptions.get(newRule.getName());
                    if (oldDesc != null && !oldDesc.equals(newRule.getDescription())) {
                        log.info("SWRL同步恢复描述: name={}, 旧描述前60字={}",
                                newRule.getName(),
                                oldDesc.substring(0, Math.min(60, oldDesc.length())));
                        newRule.setDescription(oldDesc);
                        ruleService.update(newRule.getId(), newRule);
                        restoredCount++;
                    }
                }
                log.info("SWRL 同步恢复描述完成: 恢复 {} 条", restoredCount);
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("syncedCount", syncedCount);
            result.put("deletedCount", deletedCount);
            result.put("ttlSwrlImpCount", ttlSwrlImpCount);
            log.info("SWRL 规则同步完成: ontologyId={}, TTL Imp={}个, 同步 {} 条, 清除旧规则 {} 条", id, ttlSwrlImpCount, syncedCount, deletedCount);
            return Result.success(result);
        } catch (Exception e) {
            log.error("同步 SWRL 规则失败: id={}, error={}", id, e.getMessage(), e);
            return Result.error("同步 SWRL 规则失败: " + e.getMessage());
        }
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/sync-rules-to-ttl")
    @Operation(summary = "将业务规则同步回 TTL 文件", description = "读取数据库中的 BusinessRule 实体，生成 SWRL 规则写回 TTL 文件")
    public Result<Map<String, Object>> syncRulesToTtl(@PathVariable String id) {
        try {
            Ontology ontology = ontologyService.findById(id);
            List<BusinessRule> rules = ruleService.findByOntologyId(id);

            Path ttlPath;
            if (ontology.getTtlPath() != null && !ontology.getTtlPath().isBlank()) {
                ttlPath = Paths.get(ontology.getTtlPath());
            } else {
                ttlPath = Paths.get(storageBaseDir, "ttl", id + ".ttl");
            }
            if (!Files.exists(ttlPath)) {
                return Result.error("TTL 文件不存在: " + ttlPath);
            }

            String ttlContent = Files.readString(ttlPath, StandardCharsets.UTF_8);

            // 移除旧的 SWRL 规则段和变量声明
            ttlContent = removeSwrlSection(ttlContent);

            // ★ SWRL 硬化：head 主语缺少 ClassAtom 时，按 TTL 里的对象属性 range / 属性 domain 唯一推断
            //   并补全，回写 DB（否则下次同步会丢）。覆盖规则页手动/生成/补全/增强/导入等所有走本同步入口的场景。
            hardenRulesFromTtl(id, ttlContent, rules);
            // ★ head 结论属性 domain 自动并入：规则生成/补全/编辑只写 BusinessRule，不改本体属性声明；
            //   若 head 复用跨类结论属性（如 :ruleConclusion）而 domain 未覆盖结论主语类，同步写回 TTL+DB
            ttlContent = reconcileRuleHeadDomainsInTtl(id, ttlContent, rules);

            // ★ P0：从 TTL 属性声明收集对象/数据属性裸名，供 SWRL 原子类型权威判定
            java.util.Set<String> objPropBareNames = collectPropBareNamesFromTtl(ttlContent, "owl:ObjectProperty");
            java.util.Set<String> dataPropBareNames = collectPropBareNamesFromTtl(ttlContent, "owl:DatatypeProperty");

            // 生成新的 SWRL 规则段（仅 SWRL 类型且带表达式的规则；与 regenerateSwrlSection / syncTtlFromDb 口径一致，
            // 避免把 CONDITION 等其它类型、或未填 swrlRule 的规则写进 SWRL 段，导致导出/后续重建时规则消失）。
            List<BusinessRule> swrlRules = rules == null ? Collections.emptyList()
                    : rules.stream()
                            .filter(r -> r.getType() == BusinessRule.RuleType.SWRL
                                    && r.getSwrlRule() != null && !r.getSwrlRule().isBlank())
                            .collect(Collectors.toList());
            if (!swrlRules.isEmpty()) {
                StringBuilder swrlSection = new StringBuilder();
                swrlSection.append("\n");
                swrlSection.append(buildSwrlVariableDeclarations(
                        swrlRules.stream().map(BusinessRule::getSwrlRule)
                                .collect(Collectors.toList())));
                swrlSection.append("\n# ===== SWRL 规则 =====\n\n");
                int ruleIndex = 1;
                for (BusinessRule rule : swrlRules) {
                    Map<String, Object> ruleData = new LinkedHashMap<>();
                    ruleData.put("name", rule.getName());
                    ruleData.put("ruleId", rule.getId());
                    ruleData.put("involvedClasses", rule.getInvolvedClasses());
                    ruleData.put("involvedDataProperties", rule.getInvolvedDataProperties());
                    swrlSection.append(generateSwrlImp(
                            rule.getName() != null ? rule.getName() : "Rule" + ruleIndex,
                            rule.getSwrlRule(), ruleData, ruleIndex, objPropBareNames, dataPropBareNames));
                    ruleIndex++;
                }
                ttlContent = ttlContent.trim() + "\n" + swrlSection;
            }

            // ★ 补齐 var: 前缀声明：SWRL 段用 var: 变量，避免后续严格 Turtle 解析报 Undefined prefix: var
            Files.writeString(ttlPath, ensureSwrlPrefixes(ttlContent), StandardCharsets.UTF_8);
            ttlArchiveService.archiveFromFile(ontology);
            log.info("业务规则已同步到 TTL 文件: ontologyId={}, ruleCount={}", id, rules != null ? rules.size() : 0);

            // ★ 清理没有被任何 SWRL 规则引用的「自动拆分中间属性」（DB LinkType + TTL 声明）。
            //   规则删除/改名后旧属性不再被引用时回收，避免孤儿；只清理由自动拆分生成、带标记的属性。
            try {
                cleanupUnreferencedIntermediateProperties(id, rules);
            } catch (Exception e) {
                log.warn("[SWRL自动拆分清理] 清理异常（忽略）: {}", e.getMessage());
            }

            // ★ 不在这里自动写 TDB2：
            //   未实例化的本体只有 TTL 模型，无需合入；已实例化的本体，合入会改动实例命名图里的规则
            //   并触发 SWRL 物化（大库耗时/占资源），由用户在界面上显式确认后走 apply-rules-to-tdb2。
            //   这里只回报实例化状态，供前端决定是否展示「测试规则并结果写入TDB2」按钮。
            List<OntologyInstance> targets = resolveInstantiationTargets(id);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("instantiated", !targets.isEmpty());
            data.put("instanceCount", targets.size());
            data.put("graphs", toGraphSummaries(targets));
            return Result.success(data);
        } catch (Exception e) {
            log.error("同步规则到 TTL 失败: id={}, error={}", id, e.getMessage(), e);
            return Result.error("同步规则到 TTL 失败: " + e.getMessage());
        }
    }

    /**
     * 解析本体的实例化目标（已加载实例的命名图）。
     *
     * <p>优先按 {@code OntologyInstance.ontologyId}；兼容老数据（实例未回填 ontologyId）：
     * 从 COMPLETED 任务的 resultInfo.instanceId / jenaModelName 反查对应实例。返回空表示「没做过实例化」。</p>
     */
    private List<OntologyInstance> resolveInstantiationTargets(String ontologyId) {
        Map<String, OntologyInstance> targets = new LinkedHashMap<>();
        try {
            for (OntologyInstance inst : instanceRepository.findByOntologyId(ontologyId)) {
                if (inst.getGraphUri() != null && !inst.getGraphUri().isBlank()) {
                    targets.putIfAbsent(inst.getGraphUri(), inst);
                }
            }
        } catch (Exception e) {
            log.warn("查询本体实例失败(忽略): ontologyId={}, error={}", ontologyId, e.getMessage());
        }

        // 兼容：老数据实例未关联 ontologyId，按流水线任务反查（已命中的按 graphUri 去重）
        try {
            List<InstantiationTask> tasks = new ArrayList<>(instantiationTaskRepository.findByOntologyId(ontologyId));
            tasks.addAll(instantiationTaskRepository.findByJenaModelName(ontologyId));
            for (InstantiationTask task : tasks) {
                if (task.getStatus() != InstantiationTask.TaskStatus.COMPLETED) continue;
                Map<String, Object> ri = overviewStatsService.parseResultInfo(task);
                String instanceId = safeString(ri.get("instanceId"));
                OntologyInstance inst = null;
                if (instanceId != null && !instanceId.isBlank()) {
                    inst = instanceRepository.findById(instanceId).orElse(null);
                }
                if (inst == null && task.getJenaModelName() != null && !task.getJenaModelName().isBlank()) {
                    inst = instanceRepository.findByGraphUri(task.getJenaModelName()).orElse(null);
                }
                if (inst != null && inst.getGraphUri() != null && !inst.getGraphUri().isBlank()) {
                    targets.putIfAbsent(inst.getGraphUri(), inst);
                }
            }
        } catch (Exception e) {
            log.warn("按任务反查实例失败(忽略): ontologyId={}, error={}", ontologyId, e.getMessage());
        }
        // 只保留 TDB2 里确实有数据的命名图：有实例记录但从未加载（空图）不算「做过实例化」
        List<OntologyInstance> resolved = new ArrayList<>(targets.values());
        resolved.removeIf(inst -> {
            try {
                return !reasoningService.hasModel(inst.getTenantId(), inst.getGraphUri());
            } catch (Exception e) {
                log.debug("检查实例图是否存在失败(按未加载处理): graph={}, error={}", inst.getGraphUri(), e.getMessage());
                return true;
            }
        });
        return resolved;
    }

    /** 从请求体解析要合入的实例 ID 集合；空/非法返回空集（表示「全部」）。 */
    private Set<String> parseInstanceIds(Map<String, Object> body) {
        if (body == null) return Collections.emptySet();
        Object v = body.get("instanceIds");
        if (!(v instanceof List<?> list)) return Collections.emptySet();
        Set<String> ids = new LinkedHashSet<>();
        for (Object o : list) {
            if (o == null) continue;
            String s = String.valueOf(o).trim();
            if (!s.isEmpty()) ids.add(s);
        }
        return ids;
    }

    /** 从请求体解析要执行的规则 ID 集合，映射为 ruleId → 规则名（TTL 中 swrl:Imp 的 rdfs:label）；空/非法返回空（表示「全部规则」）。 */
    private java.util.Map<String, String> resolveRuleSelections(Map<String, Object> body) {
        java.util.Map<String, String> idToLabel = new LinkedHashMap<>();
        if (body == null) return idToLabel;
        Object v = body.get("ruleIds");
        if (!(v instanceof List<?> list)) return idToLabel;
        for (Object o : list) {
            if (o == null) continue;
            String ruleId = String.valueOf(o).trim();
            if (ruleId.isEmpty()) continue;
            try {
                BusinessRule rule = ruleService.findById(ruleId);
                if (rule != null && rule.getName() != null && !rule.getName().isBlank()) {
                    idToLabel.put(ruleId, rule.getName());
                }
            } catch (Exception e) {
                log.warn("[规则写入] 按 ruleId 解析规则失败(忽略): ruleId={}, error={}", ruleId, e.getMessage());
            }
        }
        return idToLabel;
    }

    /** 实例化目标 → 前端可展示的图信息。 */
    private List<Map<String, Object>> toGraphSummaries(List<OntologyInstance> targets) {
        return targets.stream().map(t -> {
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("instanceId", t.getId() == null ? "" : t.getId());
            g.put("instanceName", t.getName() == null ? "" : t.getName());
            g.put("tenantId", t.getTenantId() == null ? "" : t.getTenantId());
            g.put("graphUri", t.getGraphUri() == null ? "" : t.getGraphUri());
            return g;
        }).collect(Collectors.toList());
    }

    @GetMapping("/{id}/tdb2-rule-sync-status")
    @Operation(summary = "测试规则并结果写入TDB2 状态",
               description = "返回本体是否已实例化。未实例化的本体只有 TTL 模型，无需写入 TDB2；已实例化的由前端展示「测试规则并结果写入TDB2」按钮")
    public Result<Map<String, Object>> tdb2RuleSyncStatus(@PathVariable String id) {
        List<OntologyInstance> targets = resolveInstantiationTargets(id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("instantiated", !targets.isEmpty());
        data.put("instanceCount", targets.size());
        data.put("graphs", toGraphSummaries(targets));
        return Result.success(data);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/dry-run-swrl")
    @Operation(summary = "Dry-run 选中规则", description = "只跑选中规则（不写 TDB2、不写 provenance），后台执行，前端轮询返回命中/新推导/已存在计数 + 流式日志")
    public Result<Map<String, Object>> dryRunSwrl(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        List<OntologyInstance> resolved = resolveInstantiationTargets(id);
        if (resolved.isEmpty()) {
            return Result.error("该本体尚未做实例化");
        }
        // 可选：指定要 dry-run 的实例库（instanceId 为空 = 默认第一个实例，向后兼容）
        String instanceId = null;
        if (body != null) {
            Object iv = body.get("instanceId");
            if (iv != null) instanceId = String.valueOf(iv).trim();
        }
        OntologyInstance inst = null;
        if (instanceId != null && !instanceId.isBlank()) {
            for (OntologyInstance t : resolved) {
                if (instanceId.equals(t.getId())) { inst = t; break; }
            }
        }
        if (inst == null) {
            inst = resolved.get(0);
        }
        String graphUri = inst.getGraphUri();
        final String instanceName = (inst.getName() != null && !inst.getName().isBlank())
                ? inst.getName() : String.valueOf(graphUri);
        java.util.Map<String, String> ruleIdToLabel = resolveRuleSelections(body);
        if (ruleIdToLabel.isEmpty()) {
            return Result.error("请选择要 dry-run 的规则");
        }
        // 用实例表里的 tenantId（resolveTenantId 对中文图名会回退 default，读错租户导致空图）
        final String tenantId = inst.getTenantId() != null && !inst.getTenantId().isBlank()
                ? inst.getTenantId() : resolveTenantId(graphUri);

        cleanupFinishedDryRunJobs();
        final String jobId = UUID.randomUUID().toString();
        final Map<String, Object> job = new java.util.concurrent.ConcurrentHashMap<>();
        job.put("jobId", jobId);
        job.put("ontologyId", id);
        job.put("graphUri", graphUri);
        job.put("status", "processing");
        job.put("rules", ruleIdToLabel.size());
        job.put("startedAt", System.currentTimeMillis());
        job.put("logs", java.util.Collections.synchronizedList(new java.util.ArrayList<Map<String, String>>()));
        dryRunJobs.put(jobId, job);

        new Thread(() -> {
            @SuppressWarnings("unchecked")
            java.util.List<Map<String, String>> logs = (java.util.List<Map<String, String>>) job.get("logs");
            java.util.function.BiConsumer<String, String> logSink =
                    (level, msg) -> logs.add(Map.of("level", level, "message", msg));
            try {
                logSink.accept("info", "[SWRL] dry-run 目标实例图: " + instanceName);
                Map<String, Object> stats = reasoningService.dryRunSwrlRules(tenantId, graphUri, ruleIdToLabel, logSink);
                job.putAll(stats);
                // 持久化本次「仅测试规则」的逐规则结果（最后一次覆盖），供规则列表列展示
                persistDryRunResults(ruleIdToLabel, stats);
                job.put("status", "completed");
            } catch (Exception e) {
                job.put("status", "failed");
                job.put("message", "dry-run 失败: " + e.getMessage());
                log.error("dry-run 失败: {}", e.getMessage(), e);
            } finally {
                job.put("finishedAt", System.currentTimeMillis());
            }
        }, "dry-run-" + id.substring(0, Math.min(8, id.length()))).start();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jobId", jobId);
        data.put("status", "submitted");
        return Result.success(data);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @GetMapping("/{id}/dry-run-swrl/status/{jobId}")
    @Operation(summary = "查询 dry-run 执行进度", description = "返回命中/新推导/已存在计数 + 流式日志；completed/failed 为终态")
    public Result<Map<String, Object>> getDryRunSwrlStatus(@PathVariable String id, @PathVariable String jobId) {
        Map<String, Object> job = dryRunJobs.get(jobId);
        if (job == null) {
            return Result.error("任务不存在或已过期");
        }
        if (!id.equals(String.valueOf(job.get("ontologyId")))) {
            return Result.error("任务与本体不匹配");
        }
        return Result.success(snapshotDryRunJob(job));
    }

    /** dry-run job 快照：logs 列表实时增长，须同步深拷贝避免 Jackson 序列化 ConcurrentModificationException。 */
    private Map<String, Object> snapshotDryRunJob(Map<String, Object> job) {
        Map<String, Object> snapshot = new LinkedHashMap<>(job);
        Object logs = job.get("logs");
        if (logs instanceof List<?> list) {
            synchronized (list) {
                snapshot.put("logs", copyLogEntries(list));
            }
        }
        return snapshot;
    }

    /** 把 dry-run 的逐规则结果（ruleName → matched/derived）持久化到对应 BusinessRule（最后一次覆盖）。 */
    private void persistDryRunResults(java.util.Map<String, String> ruleIdToLabel, Map<String, Object> stats) {
        Object rr = stats.get("ruleResults");
        if (!(rr instanceof List<?> list)) return;
        java.util.Map<String, int[]> byName = new java.util.HashMap<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Object nameObj = m.get("ruleName");
            if (nameObj == null) continue;
            int matched = toIntOrZero(m.get("matched"));
            int derived = toIntOrZero(m.get("derived"));
            byName.put(nameObj.toString(), new int[]{matched, derived});
        }
        for (java.util.Map.Entry<String, String> e : ruleIdToLabel.entrySet()) {
            int[] v = byName.get(e.getValue());
            if (v == null) continue;
            try {
                ruleService.saveDryRunResult(e.getKey(), v[0], v[1]);
            } catch (Exception ex) {
                log.warn("持久化 dry-run 结果失败: ruleId={}, error={}", e.getKey(), ex.getMessage());
            }
        }
    }

    /** 把 apply 的逐规则推断结果（ruleName → inferred，跨实例累加）持久化到对应 BusinessRule（最后一次覆盖）。 */
    private void persistApplyResults(java.util.Map<String, String> ruleIdToLabel, java.util.Map<String, Integer> ruleHits) {
        for (java.util.Map.Entry<String, String> e : ruleIdToLabel.entrySet()) {
            int inferred = ruleHits.getOrDefault(e.getValue(), 0);
            try {
                ruleService.saveApplyResult(e.getKey(), inferred);
            } catch (Exception ex) {
                log.warn("持久化 apply 结果失败: ruleId={}, error={}", e.getKey(), ex.getMessage());
            }
        }
    }

    /** Number → int（null/非数值 → 0）。 */
    private static int toIntOrZero(Object o) {
        if (o instanceof Number n) return n.intValue();
        if (o != null) {
            try { return Integer.parseInt(o.toString().trim()); } catch (Exception ignored) {}
        }
        return 0;
    }

    @PostMapping("/{id}/apply-rules-to-tdb2")
    @Operation(summary = "合入规则到 TDB2 并触发 SWRL 物化",
               description = "仅对已实例化的本体生效：把最新规则从 TTL 合入实例命名图（不动实例数据），后台只重跑 SWRL 物化（大库走增量投影路径），不重跑 OWL-DL")
    public Result<Map<String, Object>> applyRulesToTdb2(@PathVariable String id,
                                                        @RequestBody(required = false) Map<String, Object> body) {
        List<OntologyInstance> resolved = resolveInstantiationTargets(id);
        if (resolved.isEmpty()) {
            return Result.error("该本体尚未做实例化，无需写入 TDB2");
        }
        // 可选：只合入选中的实例图（instanceIds 为空/缺省 = 全部）。前端默认全选，通常只有多实例库才需要取消勾选。
        Set<String> selectedIds = parseInstanceIds(body);
        final List<OntologyInstance> targets;
        if (selectedIds.isEmpty()) {
            targets = resolved;
        } else {
            targets = resolved.stream()
                    .filter(t -> selectedIds.contains(t.getId()))
                    .collect(Collectors.toList());
            if (targets.isEmpty()) {
                return Result.error("所选实例均未加载数据或不存在");
            }
        }
        // 可选：只执行勾选的规则子集（ruleIds 为空/缺省 = 全部规则）。映射为 ruleId → 规则名（TTL 中 swrl:Imp 的 rdfs:label）。
        final java.util.Map<String, String> ruleIdToLabel = resolveRuleSelections(body);
        final boolean partialRules = !ruleIdToLabel.isEmpty();
        final java.util.Set<String> ruleLabels = new java.util.LinkedHashSet<>(ruleIdToLabel.values());
        if (partialRules) {
            log.info("[规则写入] 勾选规则执行: ontologyId={}, 选中规则={} 条", id, ruleLabels.size());
        }
        Ontology ontology = ontologyService.findById(id);
        Path ttlPath = (ontology.getTtlPath() != null && !ontology.getTtlPath().isBlank())
                ? Paths.get(ontology.getTtlPath())
                : Paths.get(storageBaseDir, "ttl", id + ".ttl");
        if (!Files.exists(ttlPath)) {
            return Result.error("TTL 文件不存在: " + ttlPath);
        }
        final String ttlContent;
        try {
            ttlContent = Files.readString(ttlPath, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return Result.error("读取 TTL 文件失败: " + e.getMessage());
        }

        // 本体自身命名图（T-Box）同步规则定义：只替换规则三元组，不触发推理
        try {
            if (partialRules) {
                reasoningService.replaceSwrlRulesInGraph(resolveTenantId(id), id, ttlContent, ruleIdToLabel);
            } else {
                reasoningService.replaceSwrlRulesInGraph(resolveTenantId(id), id, ttlContent);
            }
        } catch (Exception e) {
            log.warn("[规则写入] 本体命名图规则替换失败(继续处理实例图): ontologyId={}, error={}", id, e.getMessage());
        }

        // 同一本体已有在途任务时直接复用，避免重复点击并发改写实例图
        String runningJobId = ruleApplyRunning.get(id);
        if (runningJobId != null) {
            Map<String, Object> runningJob = ruleApplyJobs.get(runningJobId);
            if (runningJob != null && "processing".equals(runningJob.get("status"))) {
                Map<String, Object> data = snapshotRuleApplyJob(runningJob);
                data.put("status", "processing");
                data.put("alreadyRunning", true);
                // 复用运行中任务的 total/done，不要用本次（可能不同）选中数覆盖，避免进度条 total 与 done 错位
                data.put("instanceCount", runningJob.get("total"));
                return Result.success(data);
            }
            ruleApplyRunning.remove(id, runningJobId);
        }

        // 实例图：替换规则 + 后台 SWRL 物化（可能耗时，异步执行避免 HTTP 超时）。
        // 通过 job 记录逐图进度，前端可轮询展示「新增规则物化执行过程」。
        final String ontologyId = id;
        final String jobId = UUID.randomUUID().toString();
        final Map<String, Object> job = new java.util.concurrent.ConcurrentHashMap<>();
        job.put("jobId", jobId);
        job.put("ontologyId", ontologyId);
        job.put("status", "processing");
        job.put("total", targets.size());
        job.put("done", 0);
        job.put("ruleCount", 0);
        job.put("inferredTotal", 0L);
        job.put("writtenTotal", 0L);
        job.put("startedAt", System.currentTimeMillis());
        job.put("message", "正在合入规则...");
        job.put("results", java.util.Collections.synchronizedList(new ArrayList<Map<String, Object>>()));
        cleanupFinishedRuleApplyJobs();
        ruleApplyJobs.put(jobId, job);
        ruleApplyRunning.put(ontologyId, jobId);

        new Thread(() -> {
            // 去重后写回总数（实际写入 TDB2 的推断三元组数），对应前端「实际写回」；
            // 前端「SWRL 推断」改由循环结束后 Σ ruleHits（逐规则命中之和）覆盖，与顶部「成功条数」之和严格相等。
            long inferredTotal = 0L;
            int done = 0;
            // 逐规则命中数（规则名 → 命中条数），跨实例累加，供前端顶部展示每条规则成功/失败
            java.util.Map<String, Integer> ruleHits = new java.util.LinkedHashMap<>();
            try {
                for (OntologyInstance inst : targets) {
                    // 用户取消：停止处理剩余实例（当前实例物化完成后生效）
                    if (Boolean.TRUE.equals(job.get("cancelled"))) break;
                    String tenantId = inst.getTenantId();
                    String graphUri = inst.getGraphUri();
                    String instanceName = (inst.getName() != null && !inst.getName().isBlank())
                            ? inst.getName() : String.valueOf(graphUri);
                    job.put("message", "正在处理实例: " + instanceName);
                    job.put("currentInstanceName", instanceName);
                    job.put("currentGraphUri", graphUri == null ? "" : graphUri);
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("instanceId", inst.getId());
                    result.put("instanceName", instanceName);
                    result.put("graphUri", graphUri == null ? "" : graphUri);
                    result.put("status", "processing");
                    java.util.List<Map<String, String>> logs = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                    result.put("logs", logs);   // ★ 引用活列表，前端轮询可实时看到日志流
                    java.util.List<Map<String, String>> diagnostics = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                    java.util.List<Map<String, Object>> ruleDebug = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                    result.put("diagnostics", diagnostics);   // ★ 结构化定位诊断（物化后填充）
                    result.put("ruleDebug", ruleDebug);       // ★ 单步调试（逐规则 body 原子匹配数）
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> results = (List<Map<String, Object>>) job.get("results");
                    results.add(result);   // ★ 处理前先加入，让进行中实例的日志实时可见
                    java.util.function.BiConsumer<String, String> logSink =
                            (level, msg) -> logs.add(Map.of("level", level, "message", msg));
                    try {
                        int ruleCount;
                        long inferred;
                        if (partialRules) {
                            java.util.Set<String> ruleUris = reasoningService.replaceSwrlRulesInGraph(tenantId, graphUri, ttlContent, ruleIdToLabel);
                            inferred = reasoningService.materializeSwrlOnly(tenantId, graphUri, ruleUris, ruleIdToLabel, logSink, ruleHits, diagnostics, ruleDebug);
                            ruleCount = ruleUris == null ? 0 : ruleUris.size();
                        } else {
                            ruleCount = reasoningService.replaceSwrlRulesInGraph(tenantId, graphUri, ttlContent);
                            inferred = reasoningService.materializeSwrlOnly(tenantId, graphUri, logSink);
                        }
                        result.put("ruleCount", ruleCount);
                        result.put("inferred", inferred);
                        result.put("status", "completed");
                        inferredTotal += inferred;
                        job.put("ruleCount", ruleCount);
                        log.info("[规则写入] 实例图完成: graph={}, 规则数={}, SWRL 推断={}", graphUri, ruleCount, inferred);
                        // SWRL 物化把推断三元组（可能含 rdf:type）直写回实例命名图，绕过实例化流水线。
                        // 无论推断条数多少（含 0：规则被删/新规则匹配不到时，clearSwrlProvenance 也会清掉上一轮
                        // 推断事实），图内 ABox 都已变化，须标记概览统计陈旧并后台重算，否则按类统计停留在合入前。
                        overviewStatsService.onGraphMutated(graphUri, tenantId);
                    } catch (Exception e) {
                        result.put("error", e.getMessage());
                        result.put("status", "failed");
                        logSink.accept("error", "实例图处理失败: " + e.getMessage());
                        log.warn("[规则写入] 实例图处理失败: graph={}, error={}", graphUri, e.getMessage(), e);
                    }
                    done++;
                    job.put("done", done);
                    job.put("writtenTotal", inferredTotal);
                }
                // 逐规则结果：规则名 → 命中数（跨实例累加），供前端顶部展示每条规则成功/失败
                java.util.List<Map<String, Object>> ruleResults = new java.util.ArrayList<>();
                for (String label : new java.util.LinkedHashSet<>(ruleIdToLabel.values())) {
                    Map<String, Object> r = new java.util.LinkedHashMap<>();
                    r.put("ruleName", label);
                    r.put("inferred", ruleHits.getOrDefault(label, 0));
                    ruleResults.add(r);
                }
                job.put("ruleResults", ruleResults);
                // ★ 前端「SWRL 推断」= 各规则命中之和（= 顶部成功条数之和，严格相等）；
                //   「实际写回」另列 writtenTotal（去重后实际落库条数）。
                job.put("inferredTotal", (long) ruleHits.values().stream().mapToInt(Integer::intValue).sum());
                if (Boolean.TRUE.equals(job.get("cancelled"))) {
                    job.put("status", "cancelled");
                    job.put("message", "任务已取消（已处理 " + done + "/" + targets.size() + " 个实例图）");
                    log.info("[规则写入] 任务被取消: ontologyId={}, jobId={}, 已处理 {}/{}",
                            ontologyId, jobId, done, targets.size());
                } else {
                    job.put("status", "completed");
                    job.put("message", "测试规则并结果写入TDB2完成");
                    // 持久化本次「测试并写入TDB2」的逐规则推断结果（最后一次覆盖），供规则列表列展示；
                    // 取消的任务不落结果，避免部分实例的中间值覆盖上一次完整结果。
                    persistApplyResults(ruleIdToLabel, ruleHits);
                    log.info("[规则写入] 全部实例图处理完成: ontologyId={}, 数量={}, 推断={}",
                            ontologyId, targets.size(), inferredTotal);
                }
            } catch (Throwable t) {
                if (!Boolean.TRUE.equals(job.get("cancelled"))) {
                    job.put("status", "failed");
                    job.put("message", "规则写入失败: " + t.getMessage());
                    log.error("[规则写入] 任务异常终止: ontologyId={}, jobId={}, error={}",
                            ontologyId, jobId, t.getMessage(), t);
                }
            } finally {
                job.put("finishedAt", System.currentTimeMillis());
                ruleApplyRunning.remove(ontologyId, jobId);
            }
        }, "rule-apply-" + id.substring(0, Math.min(8, id.length()))).start();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", "submitted");
        data.put("jobId", jobId);
        data.put("instanceCount", targets.size());
        data.put("graphs", toGraphSummaries(targets));
        return Result.success(data);
    }

    @GetMapping("/{id}/apply-rules-to-tdb2/status/{jobId}")
    @Operation(summary = "查询测试规则并结果写入TDB2 的物化执行进度",
               description = "返回逐个实例图的规则写入与 SWRL 物化进度；completed/failed/cancelled 为终态")
    public Result<Map<String, Object>> getApplyRulesToTdb2Status(@PathVariable String id,
                                                                @PathVariable String jobId) {
        Map<String, Object> job = ruleApplyJobs.get(jobId);
        if (job == null) {
            return Result.error("任务不存在或已过期");
        }
        if (!id.equals(String.valueOf(job.get("ontologyId")))) {
            return Result.error("任务与本体不匹配");
        }
        return Result.success(snapshotRuleApplyJob(job));
    }

    @PostMapping("/{id}/apply-rules-to-tdb2/cancel/{jobId}")
    @Operation(summary = "取消测试规则并结果写入TDB2 任务", description = "停止后台物化循环（当前实例完成后生效），任务进入 cancelled 终态")
    public Result<Map<String, Object>> cancelApplyRulesToTdb2(@PathVariable String id, @PathVariable String jobId) {
        Map<String, Object> job = ruleApplyJobs.get(jobId);
        if (job == null) {
            return Result.error("任务不存在或已过期");
        }
        if (!id.equals(String.valueOf(job.get("ontologyId")))) {
            return Result.error("任务与本体不匹配");
        }
        if ("processing".equals(job.get("status"))) {
            job.put("cancelled", true);
        }
        return Result.success(snapshotRuleApplyJob(job));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/delete-swrl-rule")
    @Operation(summary = "从 TDB2 删除单条 SWRL 规则",
               description = "按 swrl:Imp 完整 IRI 删除规则定义（规则本体 + body/head 原子 + 参数列表 + 变量声明），"
                       + "同步删除本体命名图与全部实例命名图中的同名规则。removeInferred=true 时同时清除该规则推导的推断结果，"
                       + "否则保留推断结果、仅删规则定义。")
    public Result<Map<String, Object>> deleteSwrlRuleFromTdb2(@PathVariable String id,
                                                              @RequestBody(required = false) Map<String, Object> body) {
        String ruleIri = body == null ? null : String.valueOf(body.getOrDefault("ruleIri", "")).trim();
        if (ruleIri.isEmpty()) {
            return Result.error("缺少 ruleIri");
        }
        boolean removeInferred = Boolean.TRUE.equals(body.getOrDefault("removeInferred", false));
        int totalRemoved = 0;
        int graphsAffected = 0;
        // 本体自身命名图（T-Box 同步了规则定义）
        try {
            int removed = reasoningService.deleteSwrlRuleInGraph(resolveTenantId(id), id, ruleIri, removeInferred);
            totalRemoved += removed;
            if (removed > 0) graphsAffected++;
        } catch (Exception e) {
            log.warn("[SWRL删除] 本体命名图删除规则失败(继续处理实例图): ontologyId={}, error={}", id, e.getMessage());
        }
        // 各实例命名图（规则随实例数据固化，须逐一删除）
        for (OntologyInstance inst : resolveInstantiationTargets(id)) {
            try {
                String tenantId = (inst.getTenantId() != null && !inst.getTenantId().isBlank())
                        ? inst.getTenantId() : resolveTenantId(inst.getGraphUri());
                int removed = reasoningService.deleteSwrlRuleInGraph(tenantId, inst.getGraphUri(), ruleIri, removeInferred);
                totalRemoved += removed;
                if (removed > 0) graphsAffected++;
                // removeInferred=true 会从实例命名图直删该规则的推断结果（可能含 rdf:type），绕过实例化流水线，
                // 须标记概览统计陈旧并后台重算，否则「按类统计实例数量」停留在删除前。
                if (removeInferred && removed > 0) {
                    overviewStatsService.onGraphMutated(inst.getGraphUri(), tenantId);
                }
            } catch (Exception e) {
                log.warn("[SWRL删除] 实例命名图删除规则失败(继续): graph={}, error={}", inst.getGraphUri(), e.getMessage());
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ruleIri", ruleIri);
        data.put("removedTriples", totalRemoved);
        data.put("graphsAffected", graphsAffected);
        data.put("removeInferred", removeInferred);
        log.info("[SWRL删除] 删除规则完成: ontologyId={}, ruleIri={}, 删除三元组={}, 命中图={}, removeInferred={}",
                id, ruleIri, totalRemoved, graphsAffected, removeInferred);
        return Result.success(data);
    }

    /**
     * 对规则写入 job 做快照；results 列表被后台线程并发追加，且每个 result 的 logs 列表
     * 在实例处理过程中实时增长，必须分别在同步块内深拷贝，否则 Jackson 序列化时可能
     * ConcurrentModificationException（日志流式输出的关键）。
     */
    private Map<String, Object> snapshotRuleApplyJob(Map<String, Object> job) {
        Map<String, Object> snapshot = new LinkedHashMap<>(job);
        Object results = job.get("results");
        if (results instanceof List<?> list) {
            List<Map<String, Object>> copied = new ArrayList<>();
            synchronized (list) {
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> m)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> rcopy = new LinkedHashMap<>((Map<String, Object>) m);
                    Object logs = m.get("logs");
                    if (logs instanceof List<?> llist) {
                        synchronized (llist) {
                            rcopy.put("logs", copyLogEntries(llist));
                        }
                    }
                    copied.add(rcopy);
                }
            }
            snapshot.put("results", copied);
        }
        return snapshot;
    }

    /** 拷贝日志条目列表（元素为 {level,message} Map，浅拷贝元素即可，元素不可变）。 */
    private static List<Map<String, String>> copyLogEntries(List<?> logs) {
        List<Map<String, String>> out = new ArrayList<>(logs.size());
        for (Object o : logs) {
            if (o instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, String> entry = (Map<String, String>) m;
                out.add(entry);
            }
        }
        return out;
    }

    /** 清理超过 1 小时的已完成规则写入任务，避免 job 表无限增长。 */
    private void cleanupFinishedRuleApplyJobs() {
        long cutoff = System.currentTimeMillis() - 60L * 60L * 1000L;
        ruleApplyJobs.entrySet().removeIf(e -> {
            Map<String, Object> j = e.getValue();
            if ("processing".equals(j.get("status"))) return false;
            Object finishedAt = j.get("finishedAt");
            return finishedAt instanceof Number && ((Number) finishedAt).longValue() < cutoff;
        });
    }

    /** 清理超过 1 小时的已完成 dry-run 任务，避免 job 表无限增长。 */
    private void cleanupFinishedDryRunJobs() {
        long cutoff = System.currentTimeMillis() - 60L * 60L * 1000L;
        dryRunJobs.entrySet().removeIf(e -> {
            Map<String, Object> j = e.getValue();
            if ("processing".equals(j.get("status"))) return false;
            Object finishedAt = j.get("finishedAt");
            return finishedAt instanceof Number && ((Number) finishedAt).longValue() < cutoff;
        });
    }

    /** 从 TTL 内容中移除 SWRL 规则段和变量声明（匹配 # ===== SWRL... 标记及其后所有内容） */
    private String removeSwrlSection(String ttlContent) {
        // 使用正则匹配 "# ===== SWRL" 开头的行（兼容中文标记如 "SWRL 规则（计算等级）"）
        java.util.regex.Pattern swrlSectionPattern = java.util.regex.Pattern.compile(
                "^#\\s*={4,}\\s*SWRL.*$", java.util.regex.Pattern.MULTILINE);
        java.util.regex.Matcher m = swrlSectionPattern.matcher(ttlContent);
        if (m.find()) {
            return ttlContent.substring(0, m.start()).trim();
        }

        // 没有分隔标记时，逐行移除 SWRL 规则块（swrl:Imp）、原子块（swrl:*Atom）和 swrl:Variable 声明。
        // ★ 原子块是独立语句（:Atom_X_bodyY a swrl:BuiltinAtom ; ... .），不挂在 Imp 块下，
        //   只按 swrl:Imp 匹配会漏删 → 残留旧原子与重生成的新原子同名撞车（同一 BuiltinAtom 双 swrl:builtin）。
        StringBuilder sb = new StringBuilder();
        String[] lines = ttlContent.split("\n", -1);
        boolean inSwrlBlock = false;
        java.util.regex.Pattern swrlStartPattern = java.util.regex.Pattern.compile(
                "^\\s*\\S+\\s+(a|rdf:type)\\s+(swrl:|<[^>]*[#/]swrl#)");
        java.util.regex.Pattern varDeclPattern = java.util.regex.Pattern.compile(
                "^\\s*(var:)?\\w+\\s+(a|rdf:type)\\s+(swrl:Variable|<[^>]*[#/]swrl#Variable)\\s*\\.");

        for (String line : lines) {
            String t = line.trim();
            if (varDeclPattern.matcher(t).matches()) continue;
            if (swrlStartPattern.matcher(t).matches()) {
                // 单行声明（如 LLM 的 :Var_x a swrl:Variable .）直接跳过；多行块（swrl:Imp / swrl:*Atom ;）进入块跳过
                if (!(t.endsWith(".") && !t.endsWith(";"))) {
                    inSwrlBlock = true;
                }
                continue;
            }
            if (inSwrlBlock) {
                if (t.endsWith(".") && !t.endsWith(";")) {
                    inSwrlBlock = false;
                }
                continue;
            }
            sb.append(line).append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * 以 DB 中的 BusinessRule（SWRL 类型）为权威来源，重新生成 TTL 内容里的 SWRL 段。
     * <p>规则编辑器 / fill-swrl 补全 / 重新提取都只更新 DB，不更新磁盘上的 TTL 文件；
     * 因此 TTL 文件里可能残留旧 prompt 生成的「截断 SWRL」（缺少 hasScore 等 DatavaluedPropertyAtom
     * 或 swrlb 内置函数条件），这类规则在推理阶段会被判为 BC（反向链），无法物化出 hasGrade 结论，
     * 最终导致「实例化命中」列显示 "-"。此方法在导出/重新生成 TTL 时强制以 DB 为准重建 SWRL 段。</p>
     * @return 更新后的 TTL 内容；若 DB 无 SWRL 规则则原样返回（保留原有 SWRL 段）。
     */
    private String regenerateSwrlSection(String ttlContent, String ontologyId) {
        List<BusinessRule> allRules = ruleService.findByOntologyId(ontologyId);
        List<BusinessRule> swrlRules = allRules.stream()
                .filter(r -> r.getType() == BusinessRule.RuleType.SWRL
                        && r.getSwrlRule() != null && !r.getSwrlRule().isBlank())
                .collect(java.util.stream.Collectors.toList());
        if (swrlRules.isEmpty()) {
            return ttlContent;
        }
        ttlContent = removeSwrlSection(ttlContent);
        // ★ head 结论属性 domain 自动并入（导出/重建/重新生成 TTL 时同样以 DB 规则为准修正 schema，
        //   覆盖历史遗留的 domain 未覆盖结论主语类问题；幂等）
        ttlContent = reconcileRuleHeadDomainsInTtl(ontologyId, ttlContent, swrlRules);
        // ★ P0：从 TTL 属性声明收集对象/数据属性裸名，供 SWRL 原子类型权威判定
        java.util.Set<String> objPropBareNames = collectPropBareNamesFromTtl(ttlContent, "owl:ObjectProperty");
        java.util.Set<String> dataPropBareNames = collectPropBareNamesFromTtl(ttlContent, "owl:DatatypeProperty");
        StringBuilder swrlSection = new StringBuilder();
        swrlSection.append("\n");
        swrlSection.append(buildSwrlVariableDeclarations(
                swrlRules.stream().map(BusinessRule::getSwrlRule)
                        .collect(java.util.stream.Collectors.toList())));
        swrlSection.append("\n# ===== SWRL 规则 =====\n\n");
        int ruleIndex = 1;
        for (BusinessRule rule : swrlRules) {
            // 聚合自引用退化告警：重建时如实反映 DB 规则，但提醒这类规则会退化（恒等/自身值而非真正聚合）
            String selfRef = SwrlSyntaxValidator.detectSelfReferencingAggregate(rule.getSwrlRule());
            if (selfRef != null) {
                log.warn("[SWRL重建] 规则「{}」存在聚合自引用退化: {}", rule.getName(), selfRef);
            }
            // count 与 0 比较告警：count 恒 ≥ 1，与 0 比较恒 0 命中
            String countZero = SwrlSyntaxValidator.detectCountZeroMatch(rule.getSwrlRule());
            if (countZero != null) {
                log.warn("[SWRL重建] 规则「{}」count 与 0 比较（恒 0 命中）: {}", rule.getName(), countZero);
            }
            // 聚合结果变量在 body 里被比较告警：聚合结果只在 head 绑定，body 占位恒 0 命中
            String aggCompared = SwrlSyntaxValidator.detectAggregateResultComparedInBody(rule.getSwrlRule());
            if (aggCompared != null) {
                log.warn("[SWRL重建] 规则「{}」聚合结果在 body 被比较（恒 0 命中）: {}", rule.getName(), aggCompared);
            }
            Map<String, Object> ruleData = new LinkedHashMap<>();
            ruleData.put("name", rule.getName());
            ruleData.put("ruleId", rule.getId());
            ruleData.put("involvedClasses", rule.getInvolvedClasses());
            ruleData.put("involvedDataProperties", rule.getInvolvedDataProperties());
            swrlSection.append(generateSwrlImp(
                    rule.getName() != null ? rule.getName() : "Rule" + ruleIndex,
                    rule.getSwrlRule(), ruleData, ruleIndex, objPropBareNames, dataPropBareNames));
            ruleIndex++;
        }
        log.info("regenerateSwrlSection: 本体 {} 已从 DB 重新生成 {} 条 SWRL 规则", ontologyId, swrlRules.size());
        // ★ 兜底声明规则中「被当数据属性用(DatavaluedPropertyAtom)」却未声明为数据属性的属性（如 :suspicionType）
        // ★ 补齐 var: 前缀声明：SWRL 段用 var: 变量，但原 TTL 头可能缺 @prefix var:（严格 Turtle 解析报 Undefined prefix: var）
        return ensureSwrlPrefixes(declareMissingSwrlDataProperties(ttlContent.trim() + "\n" + swrlSection));
    }

    /**
     * 若 TTL 使用了 var: 前缀（SWRL 变量）却未声明 @prefix var:，则在文件头补齐该声明。
     * 部分生成/重建路径只输出 var:xxx 变量、不补前缀声明，Jena 严格 Turtle 解析会报
     * "Undefined prefix: var"，导致依赖 Jena 解析的检测（如 SWRL 原子撞车检测）静默失效。
     */
    /**
     * 确保 SWRL 相关前缀（swrl / swrlb / swrlx / var）已声明。
     *
     * <p>用于增量合并（mergeTtlIncremental）等「保留旧 TTL 前缀块」的路径：合并后 SWRL 段
     * 引用了 {@code swrlx:dateAdd} 等，但旧 TTL 的前缀块没有 {@code @prefix swrlx:} 声明，
     * 严格 Turtle 解析会报 {@code Undefined prefix}。仅补充「已使用但未声明」的前缀，幂等。</p>
     */
    private String ensureSwrlPrefixes(String ttl) {
        if (ttl == null || ttl.isBlank()) return ttl;
        StringBuilder missing = new StringBuilder();
        appendMissingPrefix(ttl, missing, "swrl", OntologyNamespaces.SWRL_NS);
        appendMissingPrefix(ttl, missing, "swrlb", OntologyNamespaces.SWRLB_NS);
        appendMissingPrefix(ttl, missing, "swrlx", OntologyNamespaces.SWRLX_NS);
        appendMissingPrefix(ttl, missing, "var", OntologyNamespaces.SWRL_VAR_NS);
        return missing.length() == 0 ? ttl : missing + ttl;
    }

    private void appendMissingPrefix(String ttl, StringBuilder out, String name, String ns) {
        if (ttl.matches("(?s).*@prefix\\s+" + java.util.regex.Pattern.quote(name) + "\\s*:.*")) return; // 已声明
        if (!ttl.contains(name + ":")) return; // 未使用，无需声明
        out.append("@prefix ").append(name).append(": <").append(ns).append("> .\n");
    }

    /** 检测 TTL 中 SWRL 原子撞车（同一 BuiltinAtom 有多份 swrl:builtin），返回撞车原子 IRI 列表。 */
    private java.util.List<String> detectSwrlAtomCollision(String ttlContent) {
        java.util.List<String> collided = new java.util.ArrayList<>();
        if (ttlContent == null || ttlContent.isBlank()) return collided;
        try {
            // SWRL 变量用 var: 前缀，重建/生成路径可能遗漏 @prefix var: 声明，导致严格 Turtle 解析报
            // "Undefined prefix: var"，撞车检测静默失效。解析前补齐该声明再解析。
            String parseTtl = ensureSwrlPrefixes(ttlContent);
            Model m = ModelFactory.createDefaultModel();
            try (java.io.StringReader r = new java.io.StringReader(parseTtl)) {
                m.read(r, null, "TURTLE");
            }
            Resource builtinAtomType = m.getResource("http://www.w3.org/2003/11/swrl#BuiltinAtom");
            Property builtinProp = m.getProperty("http://www.w3.org/2003/11/swrl#builtin");
            m.listResourcesWithProperty(org.apache.jena.vocabulary.RDF.type, builtinAtomType)
                .forEachRemaining(atom -> {
                    int cnt = 0;
                    for (java.util.Iterator<Statement> it = atom.listProperties(builtinProp); it.hasNext(); it.next()) cnt++;
                    if (cnt > 1 && atom.getURI() != null) collided.add(atom.getURI());
                });
        } catch (Exception e) {
            log.warn("检测 SWRL 原子撞车失败: {}", e.getMessage());
        }
        return collided;
    }

    /**
     * 兜底声明 SWRL 规则中被当数据属性用（swrl:DatavaluedPropertyAtom）却未在属性段声明的属性。
     *
     * <p>典型：LLM 按 prompt 用 :suspicionType 给实例打结论标签（argument2=字符串字面量），
     * 却忘了在属性段把它声明成 owl:DatatypeProperty —— 这类「悬空数据属性」会让
     * Jena/Pellet 无法实例化对应的 DatavaluedPropertyAtom，规则静默 0 推断。
     * 此方法扫描最终 TTL 中所有 DatavaluedPropertyAtom 的 propertyPredicate，
     * 对未在 owl:DatatypeProperty/owl:ObjectProperty 声明里出现的属性补一条声明
     * （range=xsd:string，不写 domain 以免误约束）。幂等：已声明则跳过。</p>
     */
    private String declareMissingSwrlDataProperties(String ttlContent) {
        if (ttlContent == null || ttlContent.isBlank()) return ttlContent;
        try {
            // 1. 已声明属性 IRI（裸名），从 owl:DatatypeProperty / owl:ObjectProperty 声明行提取
            java.util.Set<String> declared = new java.util.LinkedHashSet<>();
            java.util.regex.Matcher dm = java.util.regex.Pattern
                    .compile("(\\S+)\\s+a\\s+owl:(?:DatatypeProperty|ObjectProperty)\\b")
                    .matcher(ttlContent);
            while (dm.find()) {
                declared.add(bareIriName(dm.group(1)));
            }

            // 2. 收集被 DatavaluedPropertyAtom 使用、却未声明的属性 IRI
            java.util.Set<String> missing = new java.util.LinkedHashSet<>();
            java.util.regex.Pattern atom = java.util.regex.Pattern.compile(
                    "swrl:DatavaluedPropertyAtom\\b[^.]*?swrl:propertyPredicate\\s+(\\S+)",
                    java.util.regex.Pattern.DOTALL);
            java.util.regex.Matcher am = atom.matcher(ttlContent);
            while (am.find()) {
                String p = bareIriName(am.group(1));
                if (!p.isBlank() && !declared.contains(p)) {
                    missing.add(p);
                }
            }
            if (missing.isEmpty()) return ttlContent;

            StringBuilder sb = new StringBuilder("\n# ===== SWRL 数据属性兜底声明 =====\n");
            for (String p : missing) {
                sb.append(":").append(p).append(" a owl:DatatypeProperty ;\n");
                sb.append("    rdfs:range xsd:string .\n\n");
            }
            log.info("[SWRL属性兜底] 为规则中未声明的数据属性补充 DatatypeProperty 声明: {}",
                    missing);
            return ttlContent.trim() + "\n" + sb;
        } catch (Exception e) {
            log.warn("声明缺失的 SWRL 数据属性失败(忽略): {}", e.getMessage());
            return ttlContent;
        }
    }

    /**
     * 统计 TTL 内容中指定模式（如 owl:ObjectProperty）的出现次数。
     * 用于增量合并后的一致性校验，避免合并导致属性/类声明丢失。
     */
    private int countPatternInTtl(String ttlContent, String pattern) {
        if (ttlContent == null || ttlContent.isBlank()) return 0;
        int count = 0;
        int idx = 0;
        while ((idx = ttlContent.indexOf(pattern, idx)) != -1) {
            count++;
            idx += pattern.length();
        }
        return count;
    }

    /**
     * 从 TTL 内容中提取 SWRL 规则段（从 "# ===== SWRL" 标记开始到文件末尾）。
     * 如果没有找到 SWRL 标记，尝试检测 swrl:Imp 声明作为回退。
     * @return SWRL 段文本（含前导换行），如果没有则返回 null
     */
    private java.util.Map<String, String> extractSwrlExpressionsFromTtl(String ttlContent) {
        java.util.Map<String, String> result = new java.util.LinkedHashMap<>();
        if (ttlContent == null || ttlContent.isBlank()) return result;
        try {
            Model m = ModelFactory.createDefaultModel();
            m.read(new java.io.ByteArrayInputStream(ttlContent.getBytes(StandardCharsets.UTF_8)), null, "TURTLE");
            String swrlNs = "http://www.w3.org/2003/11/swrl#";
            String rdfNs = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
            java.util.List<org.apache.jena.rdf.model.Resource> imps = m
                    .listResourcesWithProperty(org.apache.jena.vocabulary.RDF.type, m.getResource(swrlNs + "Imp")).toList();
            for (org.apache.jena.rdf.model.Resource imp : imps) {
                try {
                    String iri = extractLocalName(imp.getURI());
                    java.util.List<org.apache.jena.rdf.model.Resource> bodyAtoms = traverseRdfList(m, imp,
                            m.getProperty(swrlNs + "body"), m.getProperty(rdfNs + "first"),
                            m.getProperty(rdfNs + "rest"), m.getResource(rdfNs + "nil"));
                    java.util.List<org.apache.jena.rdf.model.Resource> headAtoms = traverseRdfList(m, imp,
                            m.getProperty(swrlNs + "head"), m.getProperty(rdfNs + "first"),
                            m.getProperty(rdfNs + "rest"), m.getResource(rdfNs + "nil"));
                    if (!bodyAtoms.isEmpty() || !headAtoms.isEmpty()) {
                        // 使用完整版 buildAtomText 以正确解析 BuiltinAtom 的 arguments RDF 列表
                        org.apache.jena.rdf.model.Resource classAtomType = m.getResource(swrlNs + "ClassAtom");
                        org.apache.jena.rdf.model.Resource dataPropAtomType = m.getResource(swrlNs + "DatavaluedPropertyAtom");
                        org.apache.jena.rdf.model.Resource indPropAtomType = m.getResource(swrlNs + "IndividualPropertyAtom");
                        org.apache.jena.rdf.model.Resource builtinAtomType = m.getResource(swrlNs + "BuiltinAtom");
                        org.apache.jena.rdf.model.Resource variableType = m.getResource(swrlNs + "Variable");
                        org.apache.jena.rdf.model.Property classPredicate = m.getProperty(swrlNs + "classPredicate");
                        org.apache.jena.rdf.model.Property propertyPredicate = m.getProperty(swrlNs + "propertyPredicate");
                        org.apache.jena.rdf.model.Property argument1 = m.getProperty(swrlNs + "argument1");
                        org.apache.jena.rdf.model.Property argument2 = m.getProperty(swrlNs + "argument2");
                        org.apache.jena.rdf.model.Property builtinProp = m.getProperty(swrlNs + "builtin");
                        org.apache.jena.rdf.model.Property argumentsProp = m.getProperty(swrlNs + "arguments");
                        org.apache.jena.rdf.model.Property rdfFirst = m.getProperty(rdfNs + "first");
                        org.apache.jena.rdf.model.Property rdfRest = m.getProperty(rdfNs + "rest");
                        org.apache.jena.rdf.model.Resource rdfNil = m.getResource(rdfNs + "nil");
                        String bodyText = bodyAtoms.stream()
                                .map(a -> buildAtomText(m, a, classAtomType, dataPropAtomType,
                                        indPropAtomType, builtinAtomType, variableType,
                                        classPredicate, propertyPredicate, argument1, argument2,
                                        builtinProp, argumentsProp, rdfFirst, rdfRest, rdfNil))
                                .filter(t -> !t.isBlank()).collect(java.util.stream.Collectors.joining(" ^ "));
                        String headText = headAtoms.stream()
                                .map(a -> buildAtomText(m, a, classAtomType, dataPropAtomType,
                                        indPropAtomType, builtinAtomType, variableType,
                                        classPredicate, propertyPredicate, argument1, argument2,
                                        builtinProp, argumentsProp, rdfFirst, rdfRest, rdfNil))
                                .filter(t -> !t.isBlank()).collect(java.util.stream.Collectors.joining(" ^ "));
                        String expr = bodyText + (headText.isEmpty() ? "" : (" -> " + headText));
                        if (!expr.trim().isEmpty()) result.put(iri, expr);
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception e) { log.warn("提取LLM TTL SWRL失败: {}", e.getMessage()); }
        log.info("从LLM TTL提取 {} 条SWRL表达式", result.size());
        return result;
    }

    private String buildAtomTextSimple(Model m, org.apache.jena.rdf.model.Resource atom) {
        try {
            String swrlNs = "http://www.w3.org/2003/11/swrl#";
            String rdfNs = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
            org.apache.jena.rdf.model.Statement cps = atom.getProperty(m.getProperty(swrlNs + "classPredicate"));
            org.apache.jena.rdf.model.Statement pps = atom.getProperty(m.getProperty(swrlNs + "propertyPredicate"));
            org.apache.jena.rdf.model.Statement bs = atom.getProperty(m.getProperty(swrlNs + "builtin"));
            if (cps != null) return extractLocalName(cps.getResource().getURI()) + "(?" + argName(m, atom, 1) + ")";
            if (bs != null) {
                String builtin = extractLocalName(bs.getResource().getURI());
                // BuiltinAtom uses swrl:arguments RDF list, NOT swrl:argument1/argument2
                java.util.List<String> argStrs = new java.util.ArrayList<>();
                org.apache.jena.rdf.model.Statement argsListStmt = atom.getProperty(m.getProperty(swrlNs + "arguments"));
                if (argsListStmt != null) {
                    org.apache.jena.rdf.model.Resource current = argsListStmt.getResource();
                    org.apache.jena.rdf.model.Resource rdfNil = m.getResource(rdfNs + "nil");
                    org.apache.jena.rdf.model.Property rdfFirst = m.getProperty(rdfNs + "first");
                    org.apache.jena.rdf.model.Property rdfRest = m.getProperty(rdfNs + "rest");
                    java.util.Set<org.apache.jena.rdf.model.Resource> visited = new java.util.LinkedHashSet<>();
                    while (current != null && !current.equals(rdfNil)) {
                        if (!visited.add(current)) break;
                        org.apache.jena.rdf.model.Statement firstStmt = current.getProperty(rdfFirst);
                        if (firstStmt != null) {
                            if (firstStmt.getObject().isLiteral()) {
                                argStrs.add("\"" + firstStmt.getObject().asLiteral().getString() + "\"");
                            } else if (firstStmt.getObject().isResource()) {
                                org.apache.jena.rdf.model.Resource argRes = firstStmt.getResource();
                                // Check if it's a known variable or just use local name
                                org.apache.jena.rdf.model.Resource varType = m.getResource(swrlNs + "Variable");
                                String varName = (argRes.getURI() != null) ? extractLocalName(argRes.getURI()) : null;
                                if (varName == null && argRes.isAnon()) {
                                    varName = argRes.getId().getLabelString();
                                }
                                if (varName == null) varName = "v";
                                argStrs.add("?" + varName);
                            }
                        }
                        org.apache.jena.rdf.model.Statement restStmt = current.getProperty(rdfRest);
                        if (restStmt != null && restStmt.getObject().isResource()) {
                            current = restStmt.getResource();
                        } else {
                            break;
                        }
                    }
                } else {
                    // Fallback: try argument1/argument2 for backward compatibility
                    String a1 = argName(m, atom, 1);
                    String a2 = argName(m, atom, 2);
                    argStrs.add("?" + a1);
                    argStrs.add("?" + a2);
                }
                return "swrlb:" + builtin + "(" + String.join(", ", argStrs) + ")";
            }
            if (pps != null) return extractLocalName(pps.getResource().getURI()) + "(?" + argName(m, atom, 1) + ", ?" + argName(m, atom, 2) + ")";
        } catch (Exception ignored) {}
        return "";
    }

    private String argName(Model m, org.apache.jena.rdf.model.Resource atom, int n) {
        org.apache.jena.rdf.model.Statement s = atom.getProperty(m.getProperty("http://www.w3.org/2003/11/swrl#argument" + n));
        return (s != null && s.getObject().isResource()) ? extractLocalName(s.getResource().getURI()) : "v" + n;
    }

    /**
     * 去除 TTL 中的 SWRL 段（从 "# ===== SWRL" 标记开始到末尾），
     * 返回类+属性声明部分。用于与 LLM TTL 的 SWRL 段合并。
     */
    private String stripSwrlSection(String ttl) {
        if (ttl == null || ttl.isBlank()) return ttl;
        java.util.regex.Pattern swrlMarker = java.util.regex.Pattern.compile(
                "^#\\s*={4,}\\s*SWRL", java.util.regex.Pattern.MULTILINE);
        java.util.regex.Matcher m = swrlMarker.matcher(ttl);
        if (m.find()) {
            return ttl.substring(0, m.start());
        }
        // 兜底：无 "# ===== SWRL" 标记时，检测首个 swrl:Imp（含其前的 swrl:Variable 声明）截断，
        // 避免旧 SWRL 段残留导致 Atom_XX 原子撞车（同一原子出现两份 swrl:builtin/swrl:arguments，
        // Jena 合并后 builtin 参数串成别的规则的原子 IRI → 0 命中/产错）。
        java.util.regex.Pattern impPattern = java.util.regex.Pattern.compile(
                "^\\s*\\S+\\s+(a|rdf:type)\\s+(swrl:Imp|<[^>]*[#/]swrl#Imp)\\s*[;.]", java.util.regex.Pattern.MULTILINE);
        java.util.regex.Matcher impMatcher = impPattern.matcher(ttl);
        if (!impMatcher.find()) return ttl;
        int impStart = impMatcher.start();
        int sectionStart = impStart;
        java.util.regex.Pattern varDeclPattern = java.util.regex.Pattern.compile(
                "^\\s*(var:)?\\w+\\s+(a|rdf:type)\\s+(swrl:Variable|<[^>]*[#/]swrl#Variable)\\s*\\.");
        String[] lines = ttl.substring(0, impStart).split("\n", -1);
        int varDeclStart = -1;
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.startsWith("###") || line.startsWith("# ===== SWRL")
                    || (line.startsWith("#") && line.contains("SWRL"))) {
                int pos = 0;
                for (int j = 0; j < i; j++) pos += lines[j].length() + 1;
                sectionStart = pos;
                break;
            }
            if (varDeclPattern.matcher(line).matches()) varDeclStart = i;
            if (line.isEmpty() && varDeclStart >= 0) {
                int pos = 0;
                for (int j = 0; j < varDeclStart; j++) pos += lines[j].length() + 1;
                sectionStart = pos;
                break;
            }
        }
        if (sectionStart == impStart && varDeclStart >= 0) {
            int pos = 0;
            for (int j = 0; j < varDeclStart; j++) pos += lines[j].length() + 1;
            sectionStart = pos;
        }
        return ttl.substring(0, sectionStart);
    }

    private String extractSwrlSection(String ttlContent) {
        if (ttlContent == null || ttlContent.isBlank()) return null;

        // 优先匹配 "# ===== SWRL" 标记（兼容中文）
        java.util.regex.Pattern swrlMarker = java.util.regex.Pattern.compile(
                "^#\\s*={4,}\\s*SWRL.*$", java.util.regex.Pattern.MULTILINE);
        java.util.regex.Matcher m = swrlMarker.matcher(ttlContent);
        if (m.find()) {
            return "\n" + ttlContent.substring(m.start());
        }

        // 回退：检测 swrl:Imp 声明，从第一个 swrl:Imp 之前的变量声明或注释行开始提取
        java.util.regex.Pattern impPattern = java.util.regex.Pattern.compile(
                "^\\s*\\S+\\s+(a|rdf:type)\\s+(swrl:Imp|<[^>]*[#/]swrl#Imp)\\s*[;.]", java.util.regex.Pattern.MULTILINE);
        java.util.regex.Matcher impMatcher = impPattern.matcher(ttlContent);
        if (impMatcher.find()) {
            int impStart = impMatcher.start();
            // 向前查找 SWRL 段的真正起点：优先找注释标记，其次找第一个变量声明，
            // 确保变量声明不被丢失在主 TTL 中
            int sectionStart = impStart;
            java.util.regex.Pattern varDeclPattern = java.util.regex.Pattern.compile(
                    "^\\s*(var:)?\\w+\\s+(a|rdf:type)\\s+(swrl:Variable|<[^>]*[#/]swrl#Variable)\\s*\\.");
            String[] lines = ttlContent.substring(0, impStart).split("\n", -1);
            int varDeclStart = -1; // 记录第一个变量声明的行号
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                if (line.startsWith("###") || line.startsWith("# ===== SWRL")
                        || (line.startsWith("#") && line.contains("SWRL"))) {
                    int pos = 0;
                    for (int j = 0; j < i; j++) pos += lines[j].length() + 1;
                    sectionStart = pos;
                    break;
                }
                // 记录变量声明行号，继续向前找到第一个变量声明
                if (varDeclPattern.matcher(line).matches()) {
                    varDeclStart = i;
                }
                // 遇到空行且已找到变量声明时停止，以变量声明为起点
                if (line.isEmpty() && varDeclStart >= 0) {
                    int pos = 0;
                    for (int j = 0; j < varDeclStart; j++) pos += lines[j].length() + 1;
                    sectionStart = pos;
                    break;
                }
            }
            // 如果没有找到注释标记，但找到了变量声明，从变量声明开始
            if (sectionStart == impStart && varDeclStart >= 0) {
                int pos = 0;
                for (int j = 0; j < varDeclStart; j++) pos += lines[j].length() + 1;
                sectionStart = pos;
            }
            return "\n" + ttlContent.substring(sectionStart);
        }

        return null;
    }

    /**
     * 从 TTL 原文中提取 owl:propertyChainAxiom 属性链公理块（含其主语声明，如
     * `a owl:ObjectProperty` / `rdfs:label`）。generateTtlFromExtraction 从 JSON 重建 TTL 时
     * 只生成 SWRL 段、不生成一般 OWL 属性链公理，保存阶段若不回填，属性链逻辑
     * （如 `:hasGrandparent owl:propertyChainAxiom ( :hasParent :hasParent ) .`）会丢失。
     *
     * @return 属性链公理文本（含尾部换行），无则返回 null
     */
    private String extractPropertyChainAxiomSection(String ttlContent) {
        if (ttlContent == null || ttlContent.isBlank()) return null;
        java.util.regex.Pattern chainPat = java.util.regex.Pattern.compile("propertyChainAxiom");
        String[] lines = ttlContent.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (!chainPat.matcher(lines[i]).find()) continue;
            // 向上找块起点：最近的前一行以 "." 结尾（上一语句终止）或为注释/标记行
            int start = i;
            for (int j = i - 1; j >= 0; j--) {
                String t = lines[j].trim();
                if (t.endsWith(".") || t.startsWith("#")) { start = j + 1; break; }
                if (j == 0) start = 0;
            }
            // 向下找块终点：第一个以 "." 结尾的行（含本行）
            int end = i;
            for (int j = i; j < lines.length; j++) {
                end = j;
                if (lines[j].trim().endsWith(".")) break;
            }
            for (int j = start; j <= end; j++) {
                sb.append(lines[j]).append("\n");
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /**
     * 将 LLM TTL 中的 owl:propertyChainAxiom 属性链公理回填到（可能已被 JSON 重建的）TTL，
     * 若 TTL 中已存在属性链则不重复追加。
     */
    private String ensurePropertyChainAxioms(String ttlContent, String llmTtl) {
        if (ttlContent == null) ttlContent = "";
        if (llmTtl == null || llmTtl.isBlank()) return ttlContent;
        String chainSection = extractPropertyChainAxiomSection(llmTtl);
        if (chainSection == null || chainSection.isBlank()) return ttlContent;
        // 已存在属性链则不重复追加（generateTtlFromExtraction 不生成属性链，正常不会命中，仅防御）
        if (ttlContent.contains("propertyChainAxiom")) return ttlContent;
        // 插在 SWRL 段之前：SWRL 之后的段落会被 stripSwrlSection/removeSwrlSection 截断丢失
        return insertSectionBeforeSwrl(ttlContent,
                "# owl:propertyChainAxiom 属性链 (从LLM TTL保留)\n" + chainSection.trim());
    }

    /**
     * 从 TTL 解析所有 owl:propertyChainAxiom 属性链公理（用 Jena，可靠处理 RDF list）。
     *
     * @return 主语 localname → 链各 IRI 的 localname 列表（有序，不含前缀冒号）
     */
    private java.util.Map<String, java.util.List<String>> parsePropertyChainAxioms(String ttl) {
        java.util.Map<String, java.util.List<String>> result = new java.util.LinkedHashMap<>();
        if (ttl == null || ttl.isBlank()) return result;
        try {
            Model m = ModelFactory.createDefaultModel();
            m.read(new java.io.ByteArrayInputStream(ttl.getBytes(StandardCharsets.UTF_8)), null, "TURTLE");
            String owlNs = "http://www.w3.org/2002/07/owl#";
            String rdfNs = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
            org.apache.jena.rdf.model.Property chainProp = m.getProperty(owlNs + "propertyChainAxiom");
            org.apache.jena.rdf.model.Property rdfFirst = m.getProperty(rdfNs + "first");
            org.apache.jena.rdf.model.Property rdfRest = m.getProperty(rdfNs + "rest");
            org.apache.jena.rdf.model.Resource rdfNil = m.getResource(rdfNs + "nil");
            org.apache.jena.rdf.model.ResIterator subjects = m.listSubjectsWithProperty(chainProp);
            while (subjects.hasNext()) {
                org.apache.jena.rdf.model.Resource subject = subjects.next();
                String subjectLocal = extractLocalName(subject.getURI());
                if (subjectLocal == null || subjectLocal.isBlank()) continue;
                org.apache.jena.rdf.model.StmtIterator chainStmts =
                        m.listStatements(subject, chainProp, (org.apache.jena.rdf.model.RDFNode) null);
                while (chainStmts.hasNext()) {
                    org.apache.jena.rdf.model.RDFNode listHead = chainStmts.next().getObject();
                    if (!listHead.isResource()) continue;
                    java.util.List<String> items = new java.util.ArrayList<>();
                    org.apache.jena.rdf.model.Resource node = listHead.asResource();
                    java.util.Set<org.apache.jena.rdf.model.Resource> seen = new java.util.LinkedHashSet<>();
                    while (node != null && !node.equals(rdfNil) && seen.add(node)) {
                        org.apache.jena.rdf.model.Statement fs = node.getProperty(rdfFirst);
                        if (fs != null && fs.getObject().isResource()) {
                            String local = extractLocalName(fs.getResource().getURI());
                            if (local != null && !local.isBlank()) items.add(local);
                        }
                        org.apache.jena.rdf.model.Statement rs = node.getProperty(rdfRest);
                        node = (rs != null && rs.getObject().isResource()) ? rs.getObject().asResource() : null;
                    }
                    if (!items.isEmpty()) result.putIfAbsent(subjectLocal, items);
                }
            }
        } catch (Exception e) {
            log.warn("解析 owl:propertyChainAxiom 失败: {}", e.getMessage());
        }
        return result;
    }

    /** 把任意 IRI（:Name / Name / 全 URI）归一化为 ":Name" 形式（属性链条目）。 */
    private String normalizeChainIri(String iri) {
        if (iri == null || iri.isBlank()) return null;
        String local = extractLocalName(iri);
        return (local == null || local.isBlank()) ? null : ":" + local;
    }

    /** 属性链 localname 列表 → 落库列格式（":p1,:p2"）。 */
    private String propertyChainToColumn(java.util.List<String> localNames) {
        if (localNames == null || localNames.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (String n : localNames) {
            String norm = normalizeChainIri(n);
            if (norm == null) continue;
            if (sb.length() > 0) sb.append(",");
            sb.append(norm);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /** 落库列格式（":p1,:p2"）→ 属性链条目列表（带 ":" 前缀）。 */
    private java.util.List<String> propertyChainFromColumn(String col) {
        java.util.List<String> result = new java.util.ArrayList<>();
        if (col == null || col.isBlank()) return result;
        for (String part : col.split(",")) {
            String norm = normalizeChainIri(part.trim());
            if (norm != null) result.add(norm);
        }
        return result;
    }

    /**
     * 把 TTL 中的 owl:propertyChainAxiom 属性链落库到 LinkType.propertyChain。
     * 按 IRI localname 匹配已创建的 LinkType；未匹配的链主语补建一条无 domain/range 的 LinkType。
     */
    private void persistPropertyChains(String ontologyId, String ttlContent) {
        if (ttlContent == null || ttlContent.isBlank()) return;
        java.util.Map<String, java.util.List<String>> chainsByLocal = parsePropertyChainAxioms(ttlContent);
        if (chainsByLocal.isEmpty()) return;
        java.util.List<LinkType> existing = ontologyService.findLinkTypes(ontologyId);
        java.util.Map<String, LinkType> byLocal = new java.util.LinkedHashMap<>();
        for (LinkType lt : existing) {
            String local = extractLocalName(lt.getIri());
            if (local != null && !local.isBlank()) byLocal.putIfAbsent(local, lt);
        }
        int updated = 0, created = 0;
        for (java.util.Map.Entry<String, java.util.List<String>> e : chainsByLocal.entrySet()) {
            String local = e.getKey();
            String chainCol = propertyChainToColumn(e.getValue());
            if (chainCol == null || chainCol.isBlank()) continue;
            LinkType lt = byLocal.get(local);
            if (lt != null) {
                if (lt.getPropertyChain() == null || !lt.getPropertyChain().equals(chainCol)) {
                    lt.setPropertyChain(chainCol);
                    ontologyService.updateLinkType(lt.getId(), lt);
                    updated++;
                }
            } else {
                LinkType newLt = new LinkType();
                newLt.setIri(":" + local);
                newLt.setLabel(local);
                newLt.setPropertyChain(chainCol);
                ontologyService.createLinkType(ontologyId, newLt);
                created++;
            }
        }
        if (updated > 0 || created > 0) {
            log.info("属性链落库: ontologyId={}, 更新 {} 条、补建 {} 条", ontologyId, updated, created);
        }
    }

    /**
     * 从 DB 的 LinkType.propertyChain 重新生成 owl:propertyChainAxiom 公理并确保存在于 TTL，
     * 供 syncTtlFromDb 等 DB→TTL 重建路径使用，避免属性链因 merge/重建丢失。
     */
    private String ensurePropertyChainsFromDb(String ttlContent, java.util.List<LinkType> linkTypes) {
        if (linkTypes == null || linkTypes.isEmpty()) return ttlContent;
        java.util.Set<String> existingSubjects = new java.util.HashSet<>(
                parsePropertyChainAxioms(ttlContent == null ? "" : ttlContent).keySet());
        StringBuilder chains = new StringBuilder();
        for (LinkType link : linkTypes) {
            if (link.getPropertyChain() == null || link.getPropertyChain().isBlank()) continue;
            java.util.List<String> items = propertyChainFromColumn(link.getPropertyChain());
            if (items.isEmpty()) continue;
            String subjectLocal = extractLocalName(link.getIri());
            if (subjectLocal == null || subjectLocal.isBlank()) continue;
            if (!existingSubjects.add(subjectLocal)) continue;
            chains.append(":").append(subjectLocal).append(" owl:propertyChainAxiom (");
            for (String it : items) chains.append(" ").append(it);
            chains.append(" ) .\n");
        }
        if (chains.length() == 0) return ttlContent;
        String section = "# owl:propertyChainAxiom 属性链 (从DB LinkType.propertyChain 重建)\n"
                + chains.toString().trim();
        if (ttlContent == null || ttlContent.isBlank()) {
            return section;
        }
        // 插在 SWRL 段之前，避免下一次重建时被 stripSwrlSection/removeSwrlSection 截断丢失
        return insertSectionBeforeSwrl(ttlContent, section);
    }

    /**
     * 从 TTL 行列表中提取一个完整的语句块（从 startLine 到第一个以 "." 结尾的行）。
     */
    private String extractTtlBlock(List<String> lines, int startLine) {
        StringBuilder sb = new StringBuilder();
        for (int j = startLine; j < lines.size(); j++) {
            sb.append(lines.get(j)).append("\n");
            if (lines.get(j).trim().endsWith(".")) break;
        }
        return sb.toString();
    }

    /**
     * 从 TTL 块中提取谓词的字面量值（如 rdfs:label "学生"）。
     */
    private String extractTtlLiteral(String block, String predicate) {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                java.util.regex.Pattern.quote(predicate) + "\\s+\"([^\"]*)\"");
        java.util.regex.Matcher m = p.matcher(block);
        if (m.find()) return m.group(1);
        return null;
    }

    /**
     * 从 TTL 块中提取谓词的 IRI 引用值（如 rdfs:domain :Student）。
     */
    private String extractTtlIriRef(String block, String predicate) {
        // 匹配 :prefixName 或 <fullIRI>
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                java.util.regex.Pattern.quote(predicate) + "\\s+([\\w:]+|<[^>]+>)");
        java.util.regex.Matcher m = p.matcher(block);
        if (m.find()) return m.group(1);
        return null;
    }

    /** null-safe string equality */
    private boolean nullSafeEquals(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        return a.equals(b);
    }

    /**
     * 判断 DB 值是否「无需覆盖 TTL 原值」。
     * DB 为 null = 该字段未提交/未精修，保留 TTL 原值（避免把 LLM 生成的 domain/range/comment 冲掉）；
     * DB 为空串 "" = 用户主动清空该字段，视为「变更」触发重建，从而把该字段从 TTL 中移除；
     * 仅当 DB 值（含空串）与 TTL 原值相同时，才视为无需重建。
     */
    private boolean dbValueUnchanged(String ttlValue, String dbValue) {
        if (dbValue == null) return true;
        return nullSafeEquals(ttlValue, dbValue);
    }

    /**
     * 静默解析 Turtle 自检：成功返回 true，失败返回 false（不打 ERROR 日志，供落库前校验等容错场景）。
     */
    private boolean ttlParses(String ttl) {
        return ttlParseError(ttl) == null;
    }

    /** 解析 TTL 并返回 Jena 错误信息（含行列号）；通过则返回 null。 */
    private String ttlParseError(String ttl) {
        if (ttl == null || ttl.isBlank()) return null;
        try {
            Model probe = ModelFactory.createDefaultModel();
            org.apache.jena.riot.RDFParser.create()
                    .source(new java.io.StringReader(ttl))
                    .lang(org.apache.jena.riot.Lang.TURTLE)
                    .checking(false)
                    .errorHandler(new org.apache.jena.riot.system.ErrorHandler() {
                        @Override public void warning(String message, long line, long col) { }
                        @Override public void error(String message, long line, long col) {
                            throw new org.apache.jena.riot.RiotException(message + " [line " + line + ", col " + col + "]");
                        }
                        @Override public void fatal(String message, long line, long col) {
                            throw new org.apache.jena.riot.RiotException(message + " [line " + line + ", col " + col + "]");
                        }
                    })
                    .parse(probe);
            return null;
        } catch (Exception e) {
            return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
    }

    /** 移除「额外 OWL 公理」段（到下一个 # ===== 分段或文末），用于合法性兜底重试。 */
    private String stripAxiomsSection(String ttl) {
        if (ttl == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^#\\s*={4,}\\s*额外 OWL 公理.*$")
                .matcher(ttl);
        if (!m.find()) return ttl;
        int start = m.start();
        int end = ttl.length();
        java.util.regex.Matcher next = java.util.regex.Pattern
                .compile("(?m)^#\\s*={4,}.*$").matcher(ttl);
        next.region(m.end(), ttl.length());
        if (next.find()) end = next.start();
        return ttl.substring(0, start) + ttl.substring(end);
    }

    /** 无法解析的 TTL 转储到磁盘，便于定位具体非法语句。 */
    private String dumpInvalidTtl(String ttl, String tag) {
        try {
            String dir = storageBaseDir + "/ttl/_invalid";
            Files.createDirectories(Paths.get(dir));
            String path = dir + "/" + tag + "-" + System.currentTimeMillis() + ".ttl";
            Files.writeString(Paths.get(path), ttl == null ? "" : ttl, StandardCharsets.UTF_8);
            return path;
        } catch (Exception e) {
            return "(转储失败: " + e.getMessage() + ")";
        }
    }

    /**
     * 在原始 TTL 内容上增量合并数据库精修数据，保留原始格式、顺序和注释
     */
    private String mergeTtlIncremental(String originalTtl, Ontology ontology,
                                         List<ObjectType> objectTypes, List<LinkType> linkTypes) {
        // 解析原始 TTL，按区块分割
        List<String> originalLines = new ArrayList<>(java.util.Arrays.asList(originalTtl.split("\\n", -1)));

        // 用 Jena 解析获取完整的前缀映射（先过一遍语法修复，避免已知悬空续符/缺 . 结尾报 "Triples not terminated by DOT"）
        java.util.Map<String, String> prefixMap = new java.util.LinkedHashMap<>();
        try {
            Model model = ModelFactory.createDefaultModel();
            model.read(new java.io.ByteArrayInputStream(TtlSyntaxFixer.fixAll(originalTtl).getBytes(StandardCharsets.UTF_8)), null, "TURTLE");
            prefixMap.putAll(model.getNsPrefixMap());
        } catch (Exception e) {
            log.warn("Jena 解析原始 TTL 失败，回退到手动提取前缀: {}", e.getMessage());
            prefixMap = extractPrefixesManually(originalLines);
        }
        // 确保基础前缀存在
        prefixMap.putIfAbsent("rdf", "http://www.w3.org/1999/02/22-rdf-syntax-ns#");
        prefixMap.putIfAbsent("rdfs", "http://www.w3.org/2000/01/rdf-schema#");
        prefixMap.putIfAbsent("owl", "http://www.w3.org/2002/07/owl#");
        prefixMap.putIfAbsent("xsd", "http://www.w3.org/2001/XMLSchema#");

        // effectively-final snapshot for use in lambda（避免 prefixMap 在 catch 中被重赋值导致非 effectively final）
        final java.util.Map<String, String> resolvedPrefixMap = prefixMap;

        // ★ IRI 标准化：将 DB 中可能为前缀名（如 :Name）的 IRI 解析为完整 URI，
        //   以便与 extractSubjectIri 解析 TTL 得到的完整 URI 进行正确比较。
        //   否则 DB 前缀格式与 TTL 完整 URI 不匹配会导致属性段被误删！
        java.util.function.Function<String, String> resolveDbIri = (dbIri) -> {
            if (dbIri == null || dbIri.isBlank()) return dbIri;
            // 去除 LLM 可能添加的尖括号 <:Name>
            String cleaned = dbIri.replaceAll("<\\s*(:[A-Za-z_][\\w\\-]*)\\s*>", ":$1");
            // 如果已是完整 URI，直接返回
            if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) return cleaned;
            // 匹配前缀名格式 prefix:localname
            java.util.regex.Matcher pm = java.util.regex.Pattern.compile("^([A-Za-z_]\\w*)?:([A-Za-z_]\\w*)$").matcher(cleaned);
            if (pm.matches()) {
                String pfx = pm.group(1);
                if (pfx == null) pfx = "";
                String local = pm.group(2);
                String ns = resolvedPrefixMap.get(pfx);
                if (ns != null) return ns + local;
            }
            return cleaned;
        };

        // 从数据库中构建当前状态的 IRI 集合（标准化为完整 URI）
        java.util.Set<String> dbClassIris = new java.util.LinkedHashSet<>();
        java.util.Map<String, ObjectType> dbClassMap = new java.util.LinkedHashMap<>();
        for (ObjectType obj : objectTypes) {
            if (obj.getIri() != null && !obj.getIri().isBlank()) {
                String normalized = resolveDbIri.apply(obj.getIri());
                dbClassIris.add(normalized);
                dbClassMap.put(normalized, obj);
            }
        }
        java.util.Set<String> dbObjPropIris = new java.util.LinkedHashSet<>();
        // ★ 支持同一 IRI 多个 LinkType（owl:unionOf 展开后 domain/range 不同）
        java.util.Map<String, java.util.List<LinkType>> dbObjPropMap = new java.util.LinkedHashMap<>();
        java.util.Set<String> dbLinkDtPropIris = new java.util.LinkedHashSet<>(); // LinkType 中的数据属性
        java.util.Map<String, LinkType> dbLinkDtPropMap = new java.util.LinkedHashMap<>();
        for (LinkType link : linkTypes) {
            if (link.getIri() == null || link.getIri().isBlank()) continue;
            String normalized = resolveDbIri.apply(link.getIri());
            if (isXsdDatatypeRange(link.getTargetType())) {
                dbLinkDtPropIris.add(normalized);
                dbLinkDtPropMap.put(normalized, link);
            } else {
                dbObjPropIris.add(normalized);
                dbObjPropMap.computeIfAbsent(normalized, k -> new java.util.ArrayList<>()).add(link);
            }
        }

        // 从原始 TTL 文本中识别已存在的 DatatypeProperty（从数据库中仅收集 propertiesJson 中的）
        java.util.Set<String> dbDataPropIris = new java.util.LinkedHashSet<>();
        // ★ 同一数据属性 IRI 可跨多个 domain 类出现（owl:unionOf 展开后逐类落库到 propertiesJson），
        //    用 List 收集全部记录，导出时合并 domain 回 owl:unionOf（对齐对象属性 dbObjPropMap）。
        java.util.Map<String, java.util.List<java.util.Map<String, String>>> dbDataPropMap = new java.util.LinkedHashMap<>();
        for (ObjectType obj : objectTypes) {
            if (obj.getPropertiesJson() != null && !obj.getPropertiesJson().isBlank()) {
                try {
                    java.util.List<java.util.Map<String, String>> dataProps =
                            objectMapper.readValue(obj.getPropertiesJson(), java.util.List.class);
                    for (java.util.Map<String, String> prop : dataProps) {
                        String propIri = prop.getOrDefault("iri", "");
                        if (!propIri.isBlank()) {
                            String normalized = resolveDbIri.apply(propIri);
                            dbDataPropIris.add(normalized);
                            dbDataPropMap.computeIfAbsent(normalized, k -> new java.util.ArrayList<>()).add(prop);
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        // ===== 解析原始 TTL 文本中的实体及其所在行 =====
        java.util.Map<String, Integer> originalClassLines = new java.util.LinkedHashMap<>();  // IRI -> 起始行号
        java.util.Map<String, Integer> originalObjPropLines = new java.util.LinkedHashMap<>();
        java.util.Map<String, Integer> originalDataPropLines = new java.util.LinkedHashMap<>();
        int classSectionStart = -1, objPropSectionStart = -1, dataPropSectionStart = -1, swrlSectionStart = -1;

        for (int i = 0; i < originalLines.size(); i++) {
            String rawLine = originalLines.get(i);
            // 续行（谓词-宾语）以空白缩进开头，不是主语行；跳过，避免把缩进的 rdfs:subClassOf 等谓词误当主语登记。
            if (!rawLine.isEmpty() && Character.isWhitespace(rawLine.charAt(0))) continue;
            String line = rawLine.trim();
            // 匹配类定义：显式 owl:Class 或 rdfs:subClassOf（LLM 紧凑格式如 :X rdfs:subClassOf :Y .）
            if ((line.contains("owl:Class") || line.contains("rdfs:subClassOf")) && !line.startsWith("#") && !line.startsWith("@prefix")) {
                // 从这行提取 IRI
                String iri = extractSubjectIri(line, prefixMap);
                if (iri != null) {
                    originalClassLines.put(iri, i);
                }
            }
            if (line.contains("owl:ObjectProperty") && !line.startsWith("#") && !line.startsWith("@prefix")) {
                String iri = extractSubjectIri(line, prefixMap);
                if (iri != null) {
                    originalObjPropLines.put(iri, i);
                }
            }
            if (line.contains("owl:DatatypeProperty") && !line.startsWith("#") && !line.startsWith("@prefix")) {
                String iri = extractSubjectIri(line, prefixMap);
                if (iri != null) {
                    originalDataPropLines.put(iri, i);
                }
            }
            // 识别区块标记（兼容中英文格式）
            if (line.contains("# ===== 类定义 =====") || (line.equals("# Classes") && !line.contains("owl:Class"))) {
                classSectionStart = i;
            }
            if (line.contains("# ===== 对象属性") || line.equals("# Object Properties")) {
                objPropSectionStart = i;
            }
            if (line.contains("# ===== 数据属性") || line.equals("# Data Properties")) {
                dataPropSectionStart = i;
            }
            // ★ SWRL 段标记：新增声明必须插到 SWRL 段之前（取第一个命中行，覆盖「SWRL 变量声明」等子段），
            //   否则下方「无数据属性区块标记时追加到文件末尾」会把新类/对象属性/数据属性写到 SWRL 之后，
            //   随后 removeSwrlSection / regenerateSwrlSection 从 "# ===== SWRL" 截断到文件末尾时被一并抹掉。
            if (swrlSectionStart < 0 && line.matches("^#\\s*={4,}\\s*SWRL.*")) {
                swrlSectionStart = i;
            }
        }

        // ★ 第二遍扫描：处理多行格式的 TTL（IRI 在第一行，a owl:ObjectProperty 等类型标记在后续行）
        for (int i = 0; i < originalLines.size(); i++) {
            String rawLine = originalLines.get(i);
            // 续行（谓词-宾语）以空白缩进开头，不是主语行；跳过，否则 rdfs:comment / owl:versionInfo /
            // rdfs:range 等谓词名会被 extractSubjectIri 误当主语 IRI，再被下方向前扫描误登记为
            // 类/属性声明（该假 IRI 不在 DB 中 → 被判为「已删除」→ 整行被删，版本号与注释随之丢失）。
            if (!rawLine.isEmpty() && Character.isWhitespace(rawLine.charAt(0))) continue;
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("@prefix")) continue;
            String iri = extractSubjectIri(line, prefixMap);
            if (iri == null) continue;
            if (originalClassLines.containsKey(iri) || originalObjPropLines.containsKey(iri)
                    || originalDataPropLines.containsKey(iri)) continue;
            for (int j = i + 1; j < Math.min(i + 4, originalLines.size()); j++) {
                String nextLine = originalLines.get(j).trim();
                if (nextLine.isEmpty()) continue;
                if (nextLine.startsWith("#") || nextLine.startsWith("@prefix")) continue;
                if (nextLine.contains("owl:Class") || nextLine.contains("rdfs:subClassOf")) {
                    originalClassLines.put(iri, i);
                    break;
                }
                if (nextLine.contains("owl:ObjectProperty")) {
                    originalObjPropLines.put(iri, i);
                    break;
                }
                if (nextLine.contains("owl:DatatypeProperty")) {
                    originalDataPropLines.put(iri, i);
                    break;
                }
                if (nextLine.endsWith(".")) break;
            }
        }

        // ===== 增量合并 =====
        // 将一个三元组块（以 "." 结尾）序列化为 TTL 行
        // 策略：逐行处理原始 TTL，对每个实体块判断是否需要更新、删除或保留

        // 收集需要新增的类/属性（在数据库中存在但原始 TTL 中不存在）
        java.util.Set<String> newClassIris = new java.util.LinkedHashSet<>(dbClassIris);
        newClassIris.removeAll(originalClassLines.keySet());

        java.util.Set<String> newObjPropIris = new java.util.LinkedHashSet<>(dbObjPropIris);
        newObjPropIris.removeAll(originalObjPropLines.keySet());

        java.util.Set<String> newDataPropIris = new java.util.LinkedHashSet<>(dbDataPropIris);
        newDataPropIris.addAll(dbLinkDtPropIris); // 包含 LinkType 中 range 为 XSD 的数据属性
        newDataPropIris.removeAll(originalDataPropLines.keySet());

        // 需要删除的（原始 TTL 中存在但数据库中不存在）
        java.util.Set<String> removedClassIris = new java.util.LinkedHashSet<>(originalClassLines.keySet());
        removedClassIris.removeAll(dbClassIris);

        java.util.Set<String> removedObjPropIris = new java.util.LinkedHashSet<>(originalObjPropLines.keySet());
        removedObjPropIris.removeAll(dbObjPropIris);
        // 如果 datatype property 的 IRI 原本错误地出现在 ObjectProperty 区块，
        // 将其从 objProp 中移除并归入 dataProp 处理
        for (String iri : dbLinkDtPropIris) {
            if (originalObjPropLines.containsKey(iri)) {
                removedObjPropIris.add(iri);
            }
        }

        java.util.Set<String> removedDataPropIris = new java.util.LinkedHashSet<>(originalDataPropLines.keySet());
        removedDataPropIris.removeAll(dbDataPropIris);
        removedDataPropIris.removeAll(dbLinkDtPropIris); // 已在 LinkType 中保留的数据属性不应删除

        // 构建要删除的行号集合（整个三元组块）
        java.util.Set<Integer> linesToRemove = new java.util.HashSet<>();
        for (String iri : removedClassIris) {
            int startLine = originalClassLines.get(iri);
            for (int j = startLine; j < originalLines.size(); j++) {
                linesToRemove.add(j);
                if (originalLines.get(j).trim().endsWith(".")) break;
            }
        }
        for (String iri : removedObjPropIris) {
            int startLine = originalObjPropLines.get(iri);
            for (int j = startLine; j < originalLines.size(); j++) {
                linesToRemove.add(j);
                if (originalLines.get(j).trim().endsWith(".")) break;
            }
        }
        for (String iri : removedDataPropIris) {
            int startLine = originalDataPropLines.get(iri);
            for (int j = startLine; j < originalLines.size(); j++) {
                linesToRemove.add(j);
                if (originalLines.get(j).trim().endsWith(".")) break;
            }
        }

        // 需要更新的类/属性（IRI 存在于原始 TTL 和数据库中，内容可能有变化）
        java.util.Map<Integer, String> lineUpdates = new java.util.LinkedHashMap<>();  // 行号 -> 新内容
        for (java.util.Map.Entry<String, ObjectType> entry : dbClassMap.entrySet()) {
            String iri = entry.getKey();
            if (originalClassLines.containsKey(iri)) {
                int startLine = originalClassLines.get(iri);
                String originalBlock = extractTtlBlock(originalLines, startLine);
                ObjectType obj = entry.getValue();
                // 比较关键字段，若无变化则保留原始块
                if (dbValueUnchanged(extractTtlLiteral(originalBlock, "rdfs:label"), obj.getLabel())
                        && dbValueUnchanged(extractTtlLiteral(originalBlock, "rdfs:comment"), obj.getDescription())
                        && dbValueUnchanged(extractTtlIriRef(originalBlock, "rdfs:subClassOf"),
                                obj.getParentIri() != null ? shortenIri(obj.getParentIri(), prefixMap) : null)) {
                    continue; // 值未变，保留原始格式
                }
                String newBlock = buildClassBlock(obj, prefixMap);
                if (newBlock != null) {
                    // 找到块的结束行
                    int endLine = startLine;
                    for (int j = startLine; j < originalLines.size(); j++) {
                        endLine = j;
                        if (originalLines.get(j).trim().endsWith(".")) break;
                    }
                    // 标记要替换的行
                    for (int j = startLine; j <= endLine; j++) {
                        lineUpdates.put(j, null); // 标记为删除
                    }
                    lineUpdates.put(startLine, newBlock); // 标记为插入新内容
                }
            }
        }
        for (java.util.Map.Entry<String, java.util.List<LinkType>> entry : dbObjPropMap.entrySet()) {
            String iri = entry.getKey();
            if (originalObjPropLines.containsKey(iri)) {
                int startLine = originalObjPropLines.get(iri);
                String originalBlock = extractTtlBlock(originalLines, startLine);
                java.util.List<LinkType> links = entry.getValue();
                // 值未变则保留原始块（对齐 class / datatype 循环）：单条 LinkType 且
                // label/comment/domain/range 与原始 TTL 一致时跳过重建，避免把完整注解冲成裸声明。
                if (links.size() == 1) {
                    LinkType link = links.get(0);
                    if (dbValueUnchanged(extractTtlLiteral(originalBlock, "rdfs:label"), link.getLabel())
                            && dbValueUnchanged(extractTtlLiteral(originalBlock, "rdfs:comment"), link.getDescription())
                            && dbValueUnchanged(extractTtlIriRef(originalBlock, "rdfs:domain"),
                                    link.getSourceType() != null ? shortenIri(link.getSourceType(), prefixMap) : null)
                            && dbValueUnchanged(extractTtlIriRef(originalBlock, "rdfs:range"),
                                    link.getTargetType() != null ? shortenIri(link.getTargetType(), prefixMap) : null)) {
                        continue; // 值未变，保留原始格式
                    }
                }
                // 合并多条同 IRI 记录为「父属性 + 子属性」声明（多配对保留配对）
                String newBlock = buildObjPropBlockMerged(links, prefixMap);
                if (newBlock != null) {
                    int endLine = startLine;
                    for (int j = startLine; j < originalLines.size(); j++) {
                        endLine = j;
                        if (originalLines.get(j).trim().endsWith(".")) break;
                    }
                    for (int j = startLine; j <= endLine; j++) {
                        lineUpdates.put(j, null);
                    }
                    lineUpdates.put(startLine, newBlock);
                }
            }
        }
        // DatatypeProperty 更新（来自 propertiesJson）
        for (java.util.Map.Entry<String, java.util.List<java.util.Map<String, String>>> entry : dbDataPropMap.entrySet()) {
            String iri = entry.getKey();
            if (originalDataPropLines.containsKey(iri)) {
                int startLine = originalDataPropLines.get(iri);
                String originalBlock = extractTtlBlock(originalLines, startLine);
                java.util.List<java.util.Map<String, String>> props = entry.getValue();
                String newBlock;
                if (props.size() == 1) {
                    java.util.Map<String, String> prop = props.get(0);
                    // 比较关键字段，若无变化则保留原始块
                    // ★ range 也可能被精修修改（如 xsd:string → xsd:integer），必须纳入比较，
                    //    否则只改 range 时会被误判为「未变化」而跳过，导出仍是旧 range。
                    String dpRange = prop.get("range");
                    if (dpRange == null || dpRange.isBlank()) dpRange = prop.get("dataType");
                    if (dbValueUnchanged(extractTtlLiteral(originalBlock, "rdfs:label"), prop.get("label"))
                            && dbValueUnchanged(extractTtlLiteral(originalBlock, "rdfs:comment"), prop.get("description"))
                            && dbValueUnchanged(extractTtlIriRef(originalBlock, "rdfs:domain"),
                                    prop.get("domain") != null ? shortenIri(prop.get("domain"), prefixMap) : null)
                            && dbValueUnchanged(extractTtlIriRef(originalBlock, "rdfs:range"),
                                    dpRange != null && !dpRange.isBlank() ? formatRangeValue(dpRange, prefixMap) : null)) {
                        continue; // 值未变，保留原始格式
                    }
                    newBlock = buildDataPropBlock(prop, prefixMap);
                } else {
                    // 多 domain（owl:unionOf 展开后逐类落库）：合并为带 owl:unionOf 的声明，
                    // 避免导出时把同一数据属性拆成多个单 domain 声明、丢失其它 domain。
                    newBlock = buildDataPropBlockMerged(props, prefixMap);
                }
                if (newBlock != null) {
                    int endLine = startLine;
                    for (int j = startLine; j < originalLines.size(); j++) {
                        endLine = j;
                        if (originalLines.get(j).trim().endsWith(".")) break;
                    }
                    for (int j = startLine; j <= endLine; j++) {
                        lineUpdates.put(j, null);
                    }
                    lineUpdates.put(startLine, newBlock);
                }
            }
        }
        // DatatypeProperty 更新（来自 LinkType，range 为 XSD 类型）
        for (java.util.Map.Entry<String, LinkType> entry : dbLinkDtPropMap.entrySet()) {
            String iri = entry.getKey();
            if (originalDataPropLines.containsKey(iri)) {
                int startLine = originalDataPropLines.get(iri);
                String originalBlock = extractTtlBlock(originalLines, startLine);
                LinkType link = entry.getValue();
                // 比较关键字段，若无变化则保留原始块
                // ★ range 也可能被精修修改（如 xsd:string → xsd:integer），必须纳入比较，
                //    否则只改 range 时会被误判为「未变化」而跳过，导出仍是旧 range。
                if (dbValueUnchanged(extractTtlLiteral(originalBlock, "rdfs:label"), link.getLabel())
                        && dbValueUnchanged(extractTtlLiteral(originalBlock, "rdfs:comment"), link.getDescription())
                        && dbValueUnchanged(extractTtlIriRef(originalBlock, "rdfs:domain"),
                                link.getSourceType() != null ? shortenIri(link.getSourceType(), prefixMap) : null)
                        && dbValueUnchanged(extractTtlIriRef(originalBlock, "rdfs:range"),
                                link.getTargetType() != null && !link.getTargetType().isBlank()
                                        ? formatRangeValue(link.getTargetType(), prefixMap) : null)) {
                    continue; // 值未变，保留原始格式
                }
                String newBlock = buildDataPropBlockFromLinkType(link, prefixMap);
                if (newBlock != null) {
                    int endLine = startLine;
                    for (int j = startLine; j < originalLines.size(); j++) {
                        endLine = j;
                        if (originalLines.get(j).trim().endsWith(".")) break;
                    }
                    for (int j = startLine; j <= endLine; j++) {
                        lineUpdates.put(j, null);
                    }
                    lineUpdates.put(startLine, newBlock);
                }
            }
        }

        // ===== 生成最终 TTL =====
        StringBuilder result = new StringBuilder();
        // 合并所有要跳过的行（null=删除，非 null=替换；替换键也必须进 skip，
        // 否则 lineUpdates 里存的重建块永远写不出去，属性会被剥成裸声明）
        java.util.Set<Integer> skipLines = new java.util.HashSet<>(linesToRemove);
        skipLines.addAll(lineUpdates.keySet());

        // ★ 新增声明插入边界：优先插到 SWRL 段之前。LLM 自动构建的 TTL（generateTtlFromExtraction）
        //   没有「# ===== 类定义/对象属性/数据属性 =====」区块标记，只有 SWRL 段标记；
        //   若把新声明追加到文件末尾（SWRL 段之后），后续 removeSwrlSection 会截断丢失。
        int insertionBoundary = swrlSectionStart >= 0 ? swrlSectionStart : originalLines.size();

        for (int i = 0; i < originalLines.size(); i++) {
            if (skipLines.contains(i)) {
                // 检查是否是有替换内容的行
                if (lineUpdates.containsKey(i) && lineUpdates.get(i) != null) {
                    result.append(lineUpdates.get(i));
                }
                continue;
            }
            result.append(originalLines.get(i)).append("\n");

            // 在对象属性区块标记前追加新类
            if (!newClassIris.isEmpty() && objPropSectionStart >= 0 && i == objPropSectionStart - 1) {
                for (String iri : newClassIris) {
                    result.append(buildClassBlock(dbClassMap.get(iri), prefixMap));
                }
            }
            // 在数据属性区块标记前追加新对象属性
            if (!newObjPropIris.isEmpty() && dataPropSectionStart >= 0 && i == dataPropSectionStart - 1) {
                for (String iri : newObjPropIris) {
                    java.util.List<LinkType> links = dbObjPropMap.get(iri);
                    if (links != null && !links.isEmpty()) {
                        result.append(buildObjPropBlockMerged(links, prefixMap));
                    }
                }
            }
            // 追加新增内容：无对应区块标记时插到 SWRL 段之前（无 SWRL 段则落到文件末尾）
            if (i == insertionBoundary - 1) {
                // 没有对象属性区块标记时，新类插到 SWRL 段之前
                if (!newClassIris.isEmpty() && objPropSectionStart < 0) {
                    for (String iri : newClassIris) {
                        result.append(buildClassBlock(dbClassMap.get(iri), prefixMap));
                    }
                }
                // 没有数据属性区块标记时，新对象属性插到 SWRL 段之前
                if (!newObjPropIris.isEmpty() && dataPropSectionStart < 0) {
                    for (String iri : newObjPropIris) {
                        java.util.List<LinkType> links = dbObjPropMap.get(iri);
                        if (links != null && !links.isEmpty()) {
                            result.append(buildObjPropBlockMerged(links, prefixMap));
                        }
                    }
                }
                // 新数据属性插到 SWRL 段之前
                if (!newDataPropIris.isEmpty()) {
                    if (dataPropSectionStart < 0) {
                        result.append("\n# ===== 数据属性 =====\n");
                    }
                    for (String iri : newDataPropIris) {
                        // 优先从 LinkType 构建（range 为 XSD 的数据属性），否则从 propertiesJson 构建
                        LinkType lt = dbLinkDtPropMap.get(iri);
                        if (lt != null) {
                            result.append(buildDataPropBlockFromLinkType(lt, prefixMap));
                        } else {
                            java.util.List<java.util.Map<String, String>> dps = dbDataPropMap.get(iri);
                            if (dps != null && !dps.isEmpty()) {
                                result.append(dps.size() == 1
                                        ? buildDataPropBlock(dps.get(0), prefixMap)
                                        : buildDataPropBlockMerged(dps, prefixMap));
                            }
                        }
                    }
                }
            }
        }

        return result.toString();
    }

    /**
     * 从 TTL 行中提取主语 IRI（使用前缀映射还原为完整 IRI）
     */
    private String extractSubjectIri(String line, java.util.Map<String, String> prefixMap) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("@prefix")) return null;
        // 提取主语（冒号前缀形式，如 :Customer 或 prop:hasName）
        String subject;
        if (trimmed.startsWith("<") && trimmed.contains(">")) {
            subject = trimmed.substring(1, trimmed.indexOf('>'));
        } else {
            int spaceIdx = trimmed.indexOf(' ');
            if (spaceIdx <= 0) return null;
            subject = trimmed.substring(0, spaceIdx);
        }
        // 还原前缀为完整 IRI
        if (subject.startsWith("<") && subject.endsWith(">")) {
            return subject.substring(1, subject.length() - 1);
        }
        int colonIdx = subject.indexOf(':');
        if (colonIdx >= 0) {
            String prefix = colonIdx > 0 ? subject.substring(0, colonIdx) : "";
            String local = subject.substring(colonIdx + 1);
            String ns = prefixMap.get(prefix);
            // 空前缀 "" 对应 default namespace
            if (ns == null) {
                // 尝试不带冒号的前缀（即默认命名空间）
                ns = prefixMap.get("");
                if (ns != null) {
                    return ns + local;
                }
                return null;
            }
            return ns + local;
        }
        return null;
    }

    /** 从 Jena Model 中提取前缀映射 */
    private java.util.Map<String, String> extractPrefixesFromModel(Model model) {
        java.util.Map<String, String> prefixMap = new java.util.LinkedHashMap<>();
        // 预置常用前缀
        prefixMap.put("owl", "http://www.w3.org/2002/07/owl#");
        prefixMap.put("rdf", "http://www.w3.org/1999/02/22-rdf-syntax-ns#");
        prefixMap.put("rdfs", "http://www.w3.org/2000/01/rdf-schema#");
        prefixMap.put("xsd", "http://www.w3.org/2001/XMLSchema#");
        try {
            model.lock();
            java.util.Iterator<String> prefixes = model.listNameSpaces();
            while (prefixes.hasNext()) {
                String ns = prefixes.next();
                String prefix = model.getNsURIPrefix(ns);
                if (prefix != null && !prefixMap.containsKey(prefix)) {
                    prefixMap.put(prefix, ns);
                }
            }
        } catch (Exception ignored) {}
        return prefixMap;
    }

    /** 从 TTL 行中提取主语（第一个 token，如 ":Customer"、">prop:hasName" 或 ">IRI>"） */
    private String extractSubject(String trimmedLine) {
        trimmedLine = trimmedLine.trim();
        int end = trimmedLine.length();
        // 处理 >IRI> 格式：提取 > 和 > 之间的内容（不含尖括号）
        if (trimmedLine.startsWith("<")) {
            int closeBracket = trimmedLine.indexOf('>');
            if (closeBracket > 1) {
                return trimmedLine.substring(1, closeBracket);
            }
            return "";
        }
        for (int i = 0; i < trimmedLine.length(); i++) {
            char c = trimmedLine.charAt(i);
            if (Character.isWhitespace(c) || c == ';') {
                end = i;
                break;
            }
        }
        return trimmedLine.substring(0, end);
    }

    /** 从 TTL @prefix : 声明中提取基础命名空间 IRI */
    private String extractBaseNamespace(String ttl) {
        for (String line : ttl.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("@prefix")) {
                // 仅匹配默认命名空间 @prefix : <IRI>，排除 @prefix owl: 等具名前缀
                String afterPrefix = trimmed.substring("@prefix".length()).trim();
                if (!afterPrefix.startsWith(":")) continue;
                int start = trimmed.indexOf('<');
                int end = trimmed.indexOf('>');
                if (start >= 0 && end > start) {
                    return trimmed.substring(start + 1, end);
                }
            }
        }
        return null;
    }

    /** 展开前缀缩写为完整 IRI */
    private String expandPrefix(String shortForm, java.util.Map<String, String> prefixMap) {
        if (shortForm == null) return null;
        if (shortForm.startsWith("<") && shortForm.endsWith(">")) {
            return shortForm.substring(1, shortForm.length() - 1);
        }
        int colonIdx = shortForm.indexOf(':');
        if (colonIdx >= 0) {
            String prefix = colonIdx > 0 ? shortForm.substring(0, colonIdx) : "";
            String local = shortForm.substring(colonIdx + 1);
            String ns = prefixMap.get(prefix);
            if (ns != null) return ns + local;
            // 如果显式前缀解析失败，尝试用 "" 默认命名空间再查一次
            if (!prefix.isEmpty()) {
                ns = prefixMap.get("");
                if (ns != null) return ns + local;
            }
        }
        return null;
    }

    /**
     * 判断一行以某个已知命名空间中的谓词开头（如 rdfs:subClassOf），而非以主语开头。
     * 用于文本回退解析器区分 LLM 紧凑格式的类声明和延续行。
     */
    private boolean isStartsWithKnownPredicate(String trimmedLine,
            java.util.Map<String, String> prefixMap, java.util.Set<String> knownNsIris) {
        String firstToken = extractSubject(trimmedLine);
        if (firstToken == null || firstToken.isBlank()) return true; // 无法识别，跳过
        String fullIri = expandPrefix(firstToken, prefixMap);
        if (fullIri == null) {
            fullIri = firstToken;
        }
        return isKnownNsTerm(fullIri, knownNsIris);
    }

    /** 判断一个 IRI 是否属于已知的 W3C 命名空间（如 rdf/rdfs/owl/xsd/swrl） */
    private boolean isKnownNsTerm(String iri, java.util.Set<String> knownNsIris) {
        if (iri == null || iri.isBlank()) return false;
        for (String ns : knownNsIris) {
            if (iri.startsWith(ns)) return true;
        }
        return false;
    }

    /** 从 TTL 块中提取指定属性的值（文本解析方式，用于 Jena 失败时的回退） */
    private String extractTextProperty(String[] lines, int startLine, String propertyName,
                                        java.util.Map<String, String> prefixMap) {
        for (int i = startLine; i < lines.length && i < startLine + 20; i++) {
            String trimmed = lines[i].trim();
            // ★ 先检查当前行是否包含目标属性（必须在 "ends with ." 判断之前，否则 rdfs:range 等作为
            //    块最后一行以 "." 结尾的属性会被跳过，导致 LinkType.targetType 始终为 null）
            if (trimmed.contains(propertyName)) {
                // 提取属性值，可能是缩写 IRI 或完整 IRI
                String value = trimmed.split(propertyName)[1].trim()
                        .replaceAll("[;,\\s\\.].*$", "").trim();
                if (value.startsWith("\"")) {
                    // 字面量值，提取引号内内容
                    int end = value.indexOf('"', 1);
                    return end > 0 ? value.substring(1, end) : value;
                }
                // ★ 展开前缀为完整 IRI（与 ObjectType.iri 保持一致，否则前端图谱匹配会失败）
                String expanded = expandPrefix(value, prefixMap);
                if (expanded != null) {
                    return expanded;
                }
                // 如果 expandPrefix 返回 null，不要直接返回短前缀形式（如 :Foo），
                // 否则与 Jena 解析的 ObjectType.iri（全 URI）不匹配，图谱边将全部丢失。
                // 兜底：尝试用 value 的原始文本匹配基础命名空间
                if (value.startsWith(":") && value.indexOf(':', 1) < 0) {
                    String baseNs = prefixMap.get("");
                    if (baseNs != null) {
                        return baseNs + value.substring(1);
                    }
                }
                // 最终回退：返回原始值（可能是完整 URI <...> 形式）
                return value;
            }
            if (trimmed.endsWith(".")) break; // 块结束
        }
        return null;
    }

    /**
     * 构建类定义的 TTL 块
     */
    private String buildClassBlock(ObjectType obj, java.util.Map<String, String> prefixMap) {
        if (obj.getIri() == null || obj.getIri().isBlank()) return "";
        String shortIri = shortenIri(obj.getIri(), prefixMap);
        StringBuilder sb = new StringBuilder();
        sb.append(shortIri).append(" a owl:Class ;\n");
        sb.append("    rdfs:label \"").append(escapeTtlString(obj.getLabel() != null ? obj.getLabel() : "")).append("\"");
        if (obj.getDescription() != null && !obj.getDescription().isBlank()) {
            sb.append(" ;\n    rdfs:comment \"").append(escapeTtlString(obj.getDescription())).append("\"");
        }
        if (obj.getParentIri() != null && !obj.getParentIri().isBlank()) {
            sb.append(" ;\n    rdfs:subClassOf ").append(shortenIri(obj.getParentIri(), prefixMap));
        }
        sb.append(" .\n");
        return sb.toString();
    }

    /**
     * 构建对象属性的 TTL 块
     */
    private String buildObjPropBlock(LinkType link, java.util.Map<String, String> prefixMap) {
        if (link.getIri() == null || link.getIri().isBlank()) return "";
        String shortIri = shortenIri(link.getIri(), prefixMap);
        StringBuilder sb = new StringBuilder();
        sb.append(shortIri).append(" a owl:ObjectProperty ;\n");
        sb.append("    rdfs:label \"").append(escapeTtlString(link.getLabel() != null ? link.getLabel() : "")).append("\"");
        if (link.getDescription() != null && !link.getDescription().isBlank()) {
            sb.append(" ;\n    rdfs:comment \"").append(escapeTtlString(link.getDescription())).append("\"");
        }
        if (link.getSourceType() != null && !link.getSourceType().isBlank()) {
            sb.append(" ;\n    rdfs:domain ").append(shortenIri(link.getSourceType(), prefixMap));
        }
        if (link.getTargetType() != null && !link.getTargetType().isBlank()) {
            sb.append(" ;\n    rdfs:range ").append(shortenIri(link.getTargetType(), prefixMap));
        }
        if (link.getPropertyChain() != null && !link.getPropertyChain().isBlank()) {
            sb.append(" ;\n    owl:propertyChainAxiom (");
            for (String it : propertyChainFromColumn(link.getPropertyChain())) {
                sb.append(" ").append(shortenIri(it, prefixMap));
            }
            sb.append(" )");
        }
        sb.append(" .\n");
        return sb.toString();
    }

    /**
     * 合并相同 IRI 的多个 LinkType 为 owl:ObjectProperty 声明。
     * 单配对时输出单声明；多配对时输出「父属性 + 每配对一条子属性（rdfs:subPropertyOf）」，
     * 保留配对关系，避免 unionOf 的交叉积过近似。
     */
    private String buildObjPropBlockMerged(java.util.List<LinkType> links,
                                           java.util.Map<String, String> prefixMap) {
        if (links == null || links.isEmpty()) return "";
        LinkType first = links.get(0);
        String shortIri = shortenIri(first.getIri(), prefixMap);

        // ★ 收集配对 (sourceType, targetType)，按 pair 去重、保留顺序（替代旧 domain/ranges 分集合并）
        java.util.List<String[]> pairs = new java.util.ArrayList<>();
        java.util.Set<String> pairKeys = new java.util.LinkedHashSet<>();
        for (LinkType link : links) {
            String d = (link.getSourceType() != null && !link.getSourceType().isBlank()) ? link.getSourceType() : null;
            String r = (link.getTargetType() != null && !link.getTargetType().isBlank()) ? link.getTargetType() : null;
            String key = (d == null ? "" : d) + "\u0000" + (r == null ? "" : r);
            if (pairKeys.add(key)) {
                pairs.add(new String[]{d, r});
            }
        }
        // ★ 确定性排序：DB 查询无 ORDER BY，多配对子属性的输出顺序每次可能不同；
        //   按 domain/range 缩写名排序保证导出稳定（各配对独立生成，顺序无语义）。
        pairs.sort(java.util.Comparator
                .comparing((String[] p) -> p[0] == null ? "" : shortenIri(p[0], prefixMap))
                .thenComparing((String[] p) -> p[1] == null ? "" : shortenIri(p[1], prefixMap)));

        // 属性链公理（派生对象属性）：只挂父属性
        String chainSection = "";
        if (first.getPropertyChain() != null && !first.getPropertyChain().isBlank()) {
            StringBuilder cs = new StringBuilder(" ;\n    owl:propertyChainAxiom (");
            for (String it : propertyChainFromColumn(first.getPropertyChain())) {
                cs.append(" ").append(shortenIri(it, prefixMap));
            }
            cs.append(" )");
            chainSection = cs.toString();
        }

        if (pairs.size() <= 1) {
            String d0 = pairs.isEmpty() ? null : pairs.get(0)[0];
            String r0 = pairs.isEmpty() ? null : pairs.get(0)[1];
            StringBuilder sb = new StringBuilder();
            sb.append(shortIri).append(" a owl:ObjectProperty ;\n");
            sb.append("    rdfs:label \"").append(escapeTtlString(first.getLabel() != null ? first.getLabel() : "")).append("\"");
            if (first.getDescription() != null && !first.getDescription().isBlank()) {
                sb.append(" ;\n    rdfs:comment \"").append(escapeTtlString(first.getDescription())).append("\"");
            }
            if (d0 != null) sb.append(" ;\n    rdfs:domain ").append(shortenIri(d0, prefixMap));
            if (r0 != null) sb.append(" ;\n    rdfs:range ").append(shortenIri(r0, prefixMap));
            sb.append(chainSection);
            sb.append(" .\n");
            return sb.toString();
        }

        // 多配对：父属性（无 domain/range）+ 每配对一条子属性
        StringBuilder sb = new StringBuilder();
        sb.append(shortIri).append(" a owl:ObjectProperty ;\n");
        sb.append("    rdfs:label \"").append(escapeTtlString(first.getLabel() != null ? first.getLabel() : "")).append("\"");
        if (first.getDescription() != null && !first.getDescription().isBlank()) {
            sb.append(" ;\n    rdfs:comment \"").append(escapeTtlString(first.getDescription())).append("\"");
        }
        sb.append(chainSection);
        sb.append(" .\n\n");
        for (String[] p : pairs) {
            String subIri = deriveSubPropertyIri(first.getIri(), p[0], p[1]);
            sb.append(subIri).append(" a owl:ObjectProperty ;\n");
            sb.append("    rdfs:subPropertyOf ").append(shortIri).append(" ;\n");
            sb.append("    rdfs:label \"").append(escapeTtlString(first.getLabel() != null ? first.getLabel() : "")).append("\"");
            if (p[0] != null) sb.append(" ;\n    rdfs:domain ").append(shortenIri(p[0], prefixMap));
            if (p[1] != null) sb.append(" ;\n    rdfs:range ").append(shortenIri(p[1], prefixMap));
            sb.append(" .\n\n");
        }
        return sb.toString();
    }

    /**
     * 将多个类 IRI 格式化为 TTL class expression。
     * - 1 个 → 直接返回 :ClassName
     * - 多个 → [ owl:unionOf (:A :B ...) ]
     */
    private String formatClassSet(java.util.Set<String> iris, java.util.Map<String, String> prefixMap) {
        if (iris.size() == 1) {
            return shortenIri(iris.iterator().next(), prefixMap);
        }
        // ★ 确定性排序：DB 查询无 ORDER BY，同一 unionOf 每次导出顺序可能不同；
        //   按缩写后 IRI 字母序输出，保证每次导出文本一致、diff 稳定（unionOf 本身是集合，顺序无语义）。
        java.util.List<String> sorted = new java.util.ArrayList<>(iris);
        sorted.sort(java.util.Comparator.comparing((String iri) -> shortenIri(iri, prefixMap)));
        StringBuilder sb = new StringBuilder("[ owl:unionOf (");
        for (String iri : sorted) {
            sb.append(shortenIri(iri, prefixMap)).append(" ");
        }
        sb.append(") ]");
        return sb.toString();
    }

    /**
     * 构建数据属性的 TTL 块
     */
    private String buildDataPropBlock(java.util.Map<String, String> prop, java.util.Map<String, String> prefixMap) {
        String iri = prop.getOrDefault("iri", "");
        if (iri.isBlank()) return "";
        String shortIri = shortenIri(iri, prefixMap);
        StringBuilder sb = new StringBuilder();
        sb.append(shortIri).append(" a owl:DatatypeProperty ;\n");
        sb.append("    rdfs:label \"").append(escapeTtlString(prop.getOrDefault("label", ""))).append("\"");
        String description = prop.get("description");
        if (description != null && !description.isBlank()) {
            sb.append(" ;\n    rdfs:comment \"").append(escapeTtlString(description)).append("\"");
        }
        String domain = prop.get("domain");
        if (domain != null && !domain.isBlank()) {
            sb.append(" ;\n    rdfs:domain ").append(shortenIri(domain, prefixMap));
        }
        String range = prop.get("range");
        // ★ 兼容历史落库使用的 dataType 键（import-ttl / syncDbFromTtl 旧版本写入）
        if (range == null || range.isBlank()) range = prop.get("dataType");
        if (range != null && !range.isBlank()) {
            sb.append(" ;\n    rdfs:range ").append(formatRangeValue(range, prefixMap));
        } else {
            sb.append(" ;\n    rdfs:range xsd:string");
        }
        if (OntologyNamespaces.isMultiValuedProp(prop)) OntologyNamespaces.appendMultiValuedAnnotation(sb);
        sb.append(" .\n");
        return sb.toString();
    }

    /**
     * 合并相同 IRI 的多个数据属性记录（owl:unionOf 展开后逐类落库到 propertiesJson）为单个
     * owl:DatatypeProperty 声明，多 domain 用 owl:unionOf 表达，对齐对象属性 buildObjPropBlockMerged 的合并语义。
     * range 取首个非空值（数据属性 range 为单一 xsd 类型，各 domain 记录应一致）。
     */
    private String buildDataPropBlockMerged(java.util.List<java.util.Map<String, String>> props,
                                            java.util.Map<String, String> prefixMap) {
        if (props == null || props.isEmpty()) return "";
        java.util.Map<String, String> first = props.get(0);
        String shortIri = shortenIri(first.getOrDefault("iri", ""), prefixMap);
        if (shortIri.isBlank()) return "";

        // 收集唯一 domain（保留出现顺序），range 取首个非空值
        java.util.Set<String> domains = new java.util.LinkedHashSet<>();
        String range = null;
        for (java.util.Map<String, String> prop : props) {
            String d = prop.get("domain");
            if (d != null && !d.isBlank()) domains.add(d);
            if (range == null) {
                String r = prop.get("range");
                if (r == null || r.isBlank()) r = prop.get("dataType");
                if (r != null && !r.isBlank()) range = r;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append(shortIri).append(" a owl:DatatypeProperty ;\n");
        sb.append("    rdfs:label \"").append(escapeTtlString(first.getOrDefault("label", ""))).append("\"");
        String description = first.get("description");
        if (description != null && !description.isBlank()) {
            sb.append(" ;\n    rdfs:comment \"").append(escapeTtlString(description)).append("\"");
        }
        if (!domains.isEmpty()) {
            sb.append(" ;\n    rdfs:domain ").append(formatClassSet(domains, prefixMap));
        }
        sb.append(" ;\n    rdfs:range ").append(range != null && !range.isBlank() ? formatRangeValue(range, prefixMap) : "xsd:string");
        if (OntologyNamespaces.isMultiValuedProp(first)) OntologyNamespaces.appendMultiValuedAnnotation(sb);
        sb.append(" .\n");
        return sb.toString();
    }

    /**
     * 将 LinkType 记录作为 owl:DatatypeProperty 序列化（range 为 XSD 类型）
     */
    private String buildDataPropBlockFromLinkType(LinkType link, java.util.Map<String, String> prefixMap) {
        if (link.getIri() == null || link.getIri().isBlank()) return "";
        String shortIri = shortenIri(link.getIri(), prefixMap);
        StringBuilder sb = new StringBuilder();
        sb.append(shortIri).append(" a owl:DatatypeProperty ;\n");
        sb.append("    rdfs:label \"").append(escapeTtlString(link.getLabel() != null ? link.getLabel() : "")).append("\"");
        if (link.getDescription() != null && !link.getDescription().isBlank()) {
            sb.append(" ;\n    rdfs:comment \"").append(escapeTtlString(link.getDescription())).append("\"");
        }
        if (link.getSourceType() != null && !link.getSourceType().isBlank()) {
            sb.append(" ;\n    rdfs:domain ").append(shortenIri(link.getSourceType(), prefixMap));
        }
        if (link.getTargetType() != null && !link.getTargetType().isBlank()) {
            sb.append(" ;\n    rdfs:range ").append(formatRangeValue(link.getTargetType(), prefixMap));
        } else {
            sb.append(" ;\n    rdfs:range xsd:string");
        }
        sb.append(" .\n");
        return sb.toString();
    }

    /**
     * 判断 range URI 是否为 XSD 数据类型（用于区分 owl:DatatypeProperty 和 owl:ObjectProperty）。
     */
    private boolean isXsdDatatypeRange(String rangeUri) {
        if (rangeUri == null || rangeUri.isBlank()) return false;
        String u = rangeUri.trim();
        return u.startsWith("http://www.w3.org/2001/XMLSchema#")
                || u.startsWith("http://www.w3.org/2000/10/XMLSchema#")
                || u.startsWith("http://www.w3.org/1999/02/22-rdf-syntax-ns#")
                || u.equals("http://www.w3.org/2000/01/rdf-schema#Literal");
    }

    /**
     * 格式化 DatatypeProperty 的 range 值，确保 TTL 语法正确，并与原始 TTL 的写法对齐。
     * - 先剥掉可能已有的尖括号包装，避免二次包裹成 <<http://...>>
     * - 已是前缀缩写形式（xsd:string / :Thing）或裸类型名保持不变
     * - 完整 URI 优先缩写为已声明前缀（xsd:decimal），无匹配前缀时才补尖括号 <http://...>
     * 注意：比较「值未变则保留原文」与正式输出必须走同一个函数，否则两者永不相等，
     * 会导致每次导出都把全部数据属性判为已修改并重写（见 exportTtl → mergeTtlIncremental）。
     */
    private String formatRangeValue(String range, java.util.Map<String, String> prefixMap) {
        if (range == null || range.isBlank()) return "xsd:string";
        String trimmed = range.trim();
        if (trimmed.startsWith("<") && trimmed.endsWith(">")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
            if (trimmed.isEmpty()) return "xsd:string";
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return shortenIri(trimmed, prefixMap);
        }
        return trimmed;
    }

    /**
     * 将完整 IRI 转换为前缀缩写形式
     */
    private String shortenIri(String fullIri, java.util.Map<String, String> prefixMap) {
        if (fullIri == null || fullIri.isBlank()) return ":Unknown";
        // 如果已经是合法的前缀名形式（如 :Name 或 prefix:Name），直接返回
        if (fullIri.matches("^[A-Za-z_]\\w*:[A-Za-z_]\\w*$") || fullIri.matches("^:[A-Za-z_]\\w*$")) {
            return fullIri;
        }
        // 去除 LLM 可能添加的尖括号包装 <:Name> → :Name
        String cleaned = fullIri.replaceAll("<\\s*(:[A-Za-z_][\\w\\-]*)\\s*>", ":$1");
        if (!cleaned.equals(fullIri)) {
            // 去除尖括号后若已是合法前缀名，直接返回
            if (cleaned.matches("^[A-Za-z_]\\w*:[A-Za-z_]\\w*$") || cleaned.matches("^:[A-Za-z_]\\w*$")) {
                return cleaned;
            }
            fullIri = cleaned;
        }
        // 查找匹配的前缀
        for (java.util.Map.Entry<String, String> entry : prefixMap.entrySet()) {
            String prefix = entry.getKey();
            String ns = entry.getValue();
            if (fullIri.startsWith(ns)) {
                String local = fullIri.substring(ns.length());
                if (prefix.isEmpty()) {
                    return ":" + local;
                }
                return prefix + ":" + local;
            }
        }
        // 最终兜底：如果已经是简单名称（无特殊字符），添加默认前缀
        if (fullIri.matches("^[A-Za-z_]\\w*$")) {
            return ":" + fullIri;
        }
        return "<" + fullIri + ">";
    }

    /**
     * 当 Jena 解析 TTL 失败时，手动从 @prefix 行提取前缀映射
     */
    private java.util.Map<String, String> extractPrefixesManually(List<String> lines) {
        java.util.Map<String, String> prefixes = new java.util.LinkedHashMap<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("@prefix")) {
                try {
                    // @prefix xsd: <http://...> .
                    String content = trimmed.substring("@prefix".length()).trim();
                    if (content.endsWith(".")) content = content.substring(0, content.length() - 1).trim();
                    int colonIdx = content.indexOf(':');
                    if (colonIdx >= 0) {
                        String prefix = colonIdx > 0 ? content.substring(0, colonIdx).trim() : "";
                        String rest = content.substring(colonIdx + 1).trim();
                        if (rest.startsWith("<") && rest.endsWith(">")) {
                            prefixes.put(prefix, rest.substring(1, rest.length() - 1));
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        return prefixes;
    }

    /**
     * 全新生成 TTL（无原始文件时使用）
     */
    private String buildTtlFromScratch(Ontology ontology, List<ObjectType> objectTypes, List<LinkType> linkTypes) {
        // 从现有数据中动态推断前缀
        String classPrefix = "http://ontomind.org/ontology#";
        for (ObjectType obj : objectTypes) {
            if (obj.getIri() != null && obj.getIri().contains("#")) {
                classPrefix = obj.getIri().substring(0, obj.getIri().lastIndexOf('#') + 1);
                break;
            }
        }

        StringBuilder ttl = new StringBuilder();
        ttl.append("@prefix : <").append(classPrefix).append("> .\n");
        ttl.append("@prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .\n");
        ttl.append("@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n");
        ttl.append("@prefix owl: <http://www.w3.org/2002/07/owl#> .\n");
        ttl.append("@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n");
        OntologyNamespaces.appendSwrlPrefixes(ttl);
        ttl.append("\n");
        ttl.append(":Ontology a owl:Ontology ;\n");
        ttl.append("    rdfs:label \"").append(ontology.getName() != null ? ontology.getName() : "OntoMind 本体").append("\" ;\n");
        // ★ versionInfo 与导出/重命名口径一致：优先用户配置的 versionName，回退到 "v"+version
        String versionLabel = (ontology.getVersionName() != null && !ontology.getVersionName().isBlank())
                ? ontology.getVersionName()
                : "v" + (ontology.getVersion() != null ? ontology.getVersion() : "1.0.0");
        ttl.append("    owl:versionInfo \"").append(escapeTtlString(versionLabel)).append("\" .\n\n");

        java.util.Map<String, String> prefixMap = new java.util.LinkedHashMap<>();
        prefixMap.put("", classPrefix);
        prefixMap.put("rdf", "http://www.w3.org/1999/02/22-rdf-syntax-ns#");
        prefixMap.put("rdfs", "http://www.w3.org/2000/01/rdf-schema#");
        prefixMap.put("owl", "http://www.w3.org/2002/07/owl#");
        prefixMap.put("xsd", "http://www.w3.org/2001/XMLSchema#");

        ttl.append("# ===== 类定义 =====\n");
        for (ObjectType obj : objectTypes) {
            ttl.append(buildClassBlock(obj, prefixMap));
        }

        // 分离对象属性和数据属性：range 为 XSD 数据类型的 LinkType 应输出为 owl:DatatypeProperty
        java.util.List<LinkType> objProps = new java.util.ArrayList<>();
        java.util.List<LinkType> dtProps = new java.util.ArrayList<>();
        for (LinkType link : linkTypes) {
            if (isXsdDatatypeRange(link.getTargetType())) {
                dtProps.add(link);
            } else {
                objProps.add(link);
            }
        }

        ttl.append("\n# ===== 对象属性（类之间的关系） =====\n");
        // ★ 合并相同 IRI 的 LinkType（多 domain/range 逐类落库后可能产生多个记录），
        //    将同一属性的多个配对合并为「父属性 + 子属性」声明
        java.util.Map<String, java.util.List<LinkType>> linksByIri = new java.util.LinkedHashMap<>();
        for (LinkType link : objProps) {
            String key = link.getIri() != null ? link.getIri().trim() : "";
            if (key.isBlank()) continue;
            linksByIri.computeIfAbsent(key, k -> new java.util.ArrayList<>()).add(link);
        }
        for (java.util.List<LinkType> links : linksByIri.values()) {
            ttl.append(buildObjPropBlockMerged(links, prefixMap));
        }

        // 数据属性：合并 LinkType 中的 DatatypeProperty 和 propertiesJson
        // ★ 按 IRI 分组（propertiesJson 中同一属性跨多类展开），合并多 domain 为 owl:unionOf，
        //    避免 writtenDataPropIris 去重时把后续 domain 静默丢弃。
        java.util.Map<String, java.util.List<java.util.Map<String, String>>> dataPropsByIri = new java.util.LinkedHashMap<>();
        java.util.Set<String> linkDtPropIris = new java.util.HashSet<>();
        StringBuilder dataPropsSection = new StringBuilder();

        // 先写 LinkType 中的 DatatypeProperty
        for (LinkType link : dtProps) {
            String iri = link.getIri();
            if (iri != null && !iri.isBlank()) {
                dataPropsSection.append(buildDataPropBlockFromLinkType(link, prefixMap));
                linkDtPropIris.add(iri.trim());
            }
        }

        // 再收集 propertiesJson 中的 DatatypeProperty，按 IRI 分组（跳过已从 LinkType 写入的）
        for (ObjectType obj : objectTypes) {
            if (obj.getPropertiesJson() != null && !obj.getPropertiesJson().isBlank()) {
                try {
                    java.util.List<java.util.Map<String, String>> dataProps =
                            objectMapper.readValue(obj.getPropertiesJson(), java.util.List.class);
                    for (java.util.Map<String, String> prop : dataProps) {
                        String iri = prop.getOrDefault("iri", "");
                        if (!iri.isBlank() && !linkDtPropIris.contains(iri.trim())) {
                            dataPropsByIri.computeIfAbsent(iri.trim(), k -> new java.util.ArrayList<>()).add(prop);
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        for (java.util.List<java.util.Map<String, String>> props : dataPropsByIri.values()) {
            dataPropsSection.append(props.size() == 1
                    ? buildDataPropBlock(props.get(0), prefixMap)
                    : buildDataPropBlockMerged(props, prefixMap));
        }
        if (dataPropsSection.length() > 0) {
            ttl.append("\n# ===== 数据属性 =====\n");
            ttl.append(dataPropsSection);
        }

        return ttl.toString();
    }

    /**
     * 从 SWRL 表达式文本中解析涉及的类和数据类型属性。
     * 格式: ClassName(?v) ^ prop(?v1,?v2) ^ swrlb:func(?a) -> head(?v,"val")
     * @return [involvedClassesJson, involvedDataPropertiesJson]
     */
    private String[] parseSwrlInvolved(String swrl) {
        java.util.Set<String> classes = new java.util.LinkedHashSet<>();
        java.util.Set<String> dataProps = new java.util.LinkedHashSet<>();
        try {
            // 分割 body 和 head 中的所有原子
            String[] atoms = swrl.split("\\^|->");
            for (String atom : atoms) {
                atom = atom.trim();
                // 跳过 builtin (swrlb:xxx / swrlx:xxx)
                if (atom.startsWith("swrlb:") || atom.startsWith("swrlx:") || atom.isEmpty()) continue;
                // 匹配单参数: Name(?var) → ClassAtom
                java.util.regex.Matcher cm = java.util.regex.Pattern.compile("^([a-zA-Z_]\\w*(?::[a-zA-Z_]\\w*)?)\\(\\?\\w+\\)$").matcher(atom);
                if (cm.matches()) {
                    String name = cm.group(1);
                    if (!name.equals("owl:Thing")) {
                        classes.add(name.startsWith(":") ? name : ":" + name);
                    }
                    continue;
                }
                // 匹配双参数: propName(?var1, ?var2_or_literal)
                java.util.regex.Matcher pm = java.util.regex.Pattern.compile("^([a-zA-Z_]\\w*)\\(\\?\\w+\\s*,\\s*(.+)\\)$").matcher(atom);
                if (pm.matches()) {
                    String propName = pm.group(1);
                    String arg2 = pm.group(2).trim();
                    // 判断 arg2 是否为字面量（字符串、数字、布尔值）
                    if (arg2.startsWith("\"") || arg2.startsWith("'")
                            || arg2.matches("-?\\d+(\\.\\d+)?")
                            || arg2.equals("true") || arg2.equals("false")) {
                        dataProps.add(propName.startsWith(":") ? propName : ":" + propName);
                    }
                }
            }
        } catch (Exception e) { log.warn("解析SWRL involved失败: {}", e.getMessage()); }
        try {
            String classesJson = objectMapper.writeValueAsString(new java.util.ArrayList<>(classes));
            String dataPropsJson = objectMapper.writeValueAsString(new java.util.ArrayList<>(dataProps));
            return new String[]{ classesJson, dataPropsJson };
        } catch (Exception e) {
            return new String[]{ "[]", "[]" };
        }
    }

    /** 加载 SWRL 补全校验用的已知名集合（类 + 对象属性 + 数据属性短名）。 */
    /**
     * 从 DB（ObjectType.propertiesJson 数据属性 + LinkType 对象属性）加载 SWRL domain 校验索引：
     * 属性短名 → domain 类短名集合，以及类短名 → 父类短名（用于子类覆盖父类 domain）。
     */
    @SuppressWarnings("unchecked")
    private java.util.Map<String, Object> loadSwrlDomainIndex(String ontologyId) {
        java.util.Map<String, java.util.Set<String>> propDomains = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> classParents = new java.util.LinkedHashMap<>();
        try {
            if (ontologyId != null && !ontologyId.isBlank()) {
                for (ObjectType ot : ontologyService.findObjectTypes(ontologyId)) {
                    String cls = swrlShortName(ot.getIri());
                    if (!cls.isBlank()) {
                        String parent = swrlShortName(ot.getParentIri());
                        if (!parent.isBlank() && !parent.equals(cls)) classParents.put(cls, parent);
                    }
                    if (ot.getPropertiesJson() == null || ot.getPropertiesJson().isBlank()) continue;
                    try {
                        java.util.List<Map<String, Object>> props =
                                objectMapper.readValue(ot.getPropertiesJson(), java.util.List.class);
                        if (props == null) continue;
                        for (Map<String, Object> p : props) {
                            String pn = swrlShortName(safeString(p.get("iri")));
                            if (pn.isBlank()) continue;
                            java.util.Set<String> doms = propDomains.computeIfAbsent(pn, k -> new java.util.LinkedHashSet<>());
                            String d = swrlShortName(safeString(p.get("domain")));
                            if (!d.isBlank()) doms.add(d);
                            else if (!cls.isBlank()) doms.add(cls);
                        }
                    } catch (Exception ignored) {}
                }
                for (LinkType lt : ontologyService.findLinkTypes(ontologyId)) {
                    String pn = swrlShortName(lt.getIri());
                    if (pn.isBlank()) continue;
                    String d = swrlShortName(lt.getSourceType());
                    if (!d.isBlank()) propDomains.computeIfAbsent(pn, k -> new java.util.LinkedHashSet<>()).add(d);
                }
            }
        } catch (Exception e) {
            log.warn("加载 SWRL domain 校验索引失败: {}", e.getMessage());
        }
        java.util.Map<String, Object> idx = new java.util.LinkedHashMap<>();
        idx.put("propDomains", propDomains);
        idx.put("classParents", classParents);
        return idx;
    }

    /** 检查 SWRL body 中属性原子主语类是否落在属性 domain 内（子类覆盖父类）；返回不匹配描述列表。 */
    @SuppressWarnings("unchecked")
    private java.util.List<String> swrlBodyDomainViolations(String swrl,
                                                            java.util.Map<String, java.util.Set<String>> propDomains,
                                                            java.util.Map<String, String> classParents) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (swrl == null || swrl.isBlank() || propDomains == null || propDomains.isEmpty()) return out;
        String[] sides = swrl.split("->|→|=>", 2);
        if (sides.length < 2) return out;
        java.util.regex.Pattern atomPat =
                java.util.regex.Pattern.compile("(:?[\\p{L}_][\\p{L}\\p{N}_:\\-]*)\\s*\\(([^)]*)\\)");
        java.util.Map<String, java.util.Set<String>> varTypes = new java.util.LinkedHashMap<>();
        java.util.regex.Matcher bm = atomPat.matcher(sides[0]);
        while (bm.find()) {
            String pred = bm.group(1);
            String args = bm.group(2).trim();
            if (args.isEmpty() || pred.startsWith("swrlb:") || pred.startsWith("swrl:") || pred.startsWith("swrlx:")) continue;
            String[] parts = args.split("\\s*,\\s*");
            if (parts.length != 1 || !parts[0].trim().startsWith("?")) continue;
            String cls = swrlShortName(pred);
            String var = parts[0].trim().substring(1);
            if (!cls.isBlank() && !var.isBlank()) {
                varTypes.computeIfAbsent(var, k -> new java.util.LinkedHashSet<>()).add(cls);
            }
        }
        if (varTypes.isEmpty()) return out;
        java.util.regex.Matcher pm = atomPat.matcher(sides[0]);
        while (pm.find()) {
            String pred = pm.group(1);
            String args = pm.group(2).trim();
            if (args.isEmpty() || pred.startsWith("swrlb:") || pred.startsWith("swrl:") || pred.startsWith("swrlx:")) continue;
            String[] parts = args.split("\\s*,\\s*");
            if (parts.length < 2 || !parts[0].trim().startsWith("?")) continue;
            String prop = swrlShortName(pred);
            String var = parts[0].trim().substring(1);
            java.util.Set<String> doms = propDomains.get(prop);
            if (doms == null || doms.isEmpty()) continue;
            java.util.Set<String> bound = varTypes.get(var);
            if (bound == null || bound.isEmpty()) continue;
            boolean matched = false;
            for (String cls : bound) {
                String cur = cls;
                for (int guard = 0; guard < 32 && cur != null && !cur.isBlank(); guard++) {
                    for (String d : doms) {
                        if (d != null && d.equalsIgnoreCase(cur)) { matched = true; break; }
                    }
                    if (matched) break;
                    cur = classParents != null ? classParents.get(cur) : null;
                }
                if (matched) break;
            }
            if (matched) continue;
            out.add("属性 " + prop + " domain=[" + String.join("/", doms) + "] 与主语类["
                    + String.join("/", bound) + "]不匹配");
        }
        return out;
    }

    private java.util.Set<String> loadSwrlKnownNames(String ontologyId) {
        java.util.Set<String> known = new java.util.HashSet<>();
        try {
            Ontology ontology = ontologyService.findById(ontologyId);
            List<ObjectType> objTypes = ontologyService.findObjectTypes(ontologyId);
            List<LinkType> linkTypes = ontologyService.findLinkTypes(ontologyId);
            if (objTypes != null) {
                for (ObjectType ot : objTypes) {
                    String n = swrlShortName(ot.getIri());
                    if (!n.isBlank()) known.add(n);
                }
            }
            if (linkTypes != null) {
                for (LinkType lt : linkTypes) {
                    String n = swrlShortName(lt.getIri());
                    if (!n.isBlank()) known.add(n);
                }
            }
            // TTL 数据属性
            String ttlPath = ontology.getTtlPath();
            if (ttlPath != null && Files.exists(Paths.get(ttlPath))) {
                Model m = ModelFactory.createDefaultModel();
                try (java.io.InputStream in = Files.newInputStream(Paths.get(ttlPath))) {
                    m.read(in, null, "TURTLE");
                }
                m.listResourcesWithProperty(org.apache.jena.vocabulary.RDF.type,
                        m.getResource("http://www.w3.org/2002/07/owl#DatatypeProperty"))
                    .forEachRemaining(res -> {
                        String iri = res.getURI();
                        if (iri != null) {
                            String n = swrlShortName(iri);
                            if (!n.isBlank()) known.add(n);
                        }
                    });
            }
        } catch (Exception e) {
            log.warn("加载 SWRL 校验词汇失败: {}", e.getMessage());
        }
        return known;
    }

    /** 校验 SWRL 表达式的 atom 名是否都在已知词汇中，返回未识别的名字列表（空=全部合法）。 */
    private java.util.List<String> swrlUnknownAtomNames(String swrl, java.util.Set<String> known) {
        java.util.List<String> bad = new java.util.ArrayList<>();
        if (swrl == null || swrl.isBlank()) return bad;
        for (String atom : swrl.split("\\^|->|→|=>")) {
            atom = atom.trim();
            if (atom.isEmpty() || atom.startsWith("swrlb:") || atom.startsWith("swrl:") || atom.startsWith("swrlx:")) continue;
            java.util.regex.Matcher cm = java.util.regex.Pattern
                    .compile("^([\\w:][\\w.:/#-]*)\\(\\s*\\?\\w[\\w-]*\\s*\\)$").matcher(atom);
            java.util.regex.Matcher pm = java.util.regex.Pattern
                    .compile("^([\\w:][\\w.:/#-]*)\\(\\s*\\?\\w[\\w-]*\\s*,\\s*.+\\)$").matcher(atom);
            String name = null;
            if (cm.matches()) name = cm.group(1);
            else if (pm.matches()) name = pm.group(1);
            if (name == null) continue;
            String bare = name.startsWith(":") ? name.substring(1) : name;
            if (!known.contains(name) && !known.contains(bare) && !bad.contains(name)) bad.add(name);
        }
        return bad;
    }
}
