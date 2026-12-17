package com.ontomind.query.controller;

import com.ontomind.common.response.Result;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 查询控制器
 * 支持 SPARQL 查询和自然语言查询
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/query")
@RequiredArgsConstructor
@Tag(name = "知识查询", description = "SPARQL 查询和自然语言查询")
public class QueryController {

    private final ReasoningService reasoningService;
    private final InstantiationTaskRepository instantiationTaskRepository;
    private final OntologyInstanceRepository instanceRepository;

    /**
     * SPARQL 查询（通过路径指定 Jena 模型名称）
     * URL: /api/v1/query/{jenaModelName}
     * jenaModelName 格式: inst_{ontologyId}_v{version}
     */
    @PostMapping("/{jenaModelName}")
    @Operation(summary = "SPARQL 查询（按模型）", description = "通过 Jena 模型名称执行 SPARQL 查询，模型名称格式为 inst_{ontologyId}_v{version}，也支持 instanceId UUID / ontologyId UUID / graphUri")
    public Result<Map<String, Object>> sparqlQueryByModel(
            @PathVariable String jenaModelName,
            @RequestBody Map<String, String> request) {
        String query = request.get("query");

        log.info("执行 SPARQL 查询（按模型）, 模型: {}, 查询: {}", jenaModelName, query);

        if (query == null || query.isBlank()) {
            return Result.error("query 不能为空");
        }

        // 先尝试用原始 jenaModelName 直接查询
        ReasoningService.SparqlQueryResult queryResult = reasoningService.executeSparqlQuery(resolveTenantId(jenaModelName), jenaModelName, query);

        // 如果本体未加载，尝试解析 jenaModelName 为实例的 graphUri（支持 instance UUID / ontology UUID / graphUri / 实例名称）
        if (!queryResult.isSuccess() && queryResult.getErrorMessage() != null
                && queryResult.getErrorMessage().contains("本体未加载到 TDB2")) {
            log.info("本体 {} 未直接加载到 TDB2，尝试解析为实例ID...", jenaModelName);

            String resolvedModelName = null;

            // a. 尝试作为 instanceId UUID 查找
            Optional<OntologyInstance> instanceOpt = instanceRepository.findById(jenaModelName);
            if (instanceOpt.isPresent()) {
                resolvedModelName = instanceOpt.get().getGraphUri();
                log.info("QueryController 路径解析: instanceId {} → graphUri {}", jenaModelName, resolvedModelName);
            }

            // b. 尝试作为 graphUri 或实例名称查找
            if (resolvedModelName == null) {
                Optional<OntologyInstance> byGraphUri = instanceRepository.findByGraphUri(jenaModelName);
                if (byGraphUri.isPresent()) {
                    resolvedModelName = byGraphUri.get().getGraphUri();
                    log.info("QueryController 路径解析: graphUri/name {} → {}", jenaModelName, resolvedModelName);
                }
            }
            if (resolvedModelName == null && !jenaModelName.contains("://")) {
                String fullUri = "http://ontomind.com/instance/" + jenaModelName;
                Optional<OntologyInstance> byFullUri = instanceRepository.findByGraphUri(fullUri);
                if (byFullUri.isPresent()) {
                    resolvedModelName = byFullUri.get().getGraphUri();
                    log.info("QueryController 路径解析: name {} → fullUri {} → graphUri {}", jenaModelName, fullUri, resolvedModelName);
                }
            }

            // c. 尝试作为 ontologyId UUID 查找关联实例
            if (resolvedModelName == null) {
                List<OntologyInstance> byOntology = instanceRepository.findByOntologyId(jenaModelName);
                if (!byOntology.isEmpty()) {
                    resolvedModelName = byOntology.get(0).getGraphUri();
                    log.info("QueryController 路径解析: ontologyId {} → instance graphUri {}", jenaModelName, resolvedModelName);
                }
            }

            // d. 尝试作为 taskId 查找（API服务页面可能传的是 taskId）
            if (resolvedModelName == null) {
                Optional<InstantiationTask> byId = instantiationTaskRepository.findById(jenaModelName);
                if (byId.isPresent() && byId.get().getStatus() == InstantiationTask.TaskStatus.COMPLETED) {
                    resolvedModelName = resolveJenaModelName(byId.get());
                    log.info("QueryController 路径解析: taskId {} → jenaModelName {}", jenaModelName, resolvedModelName);
                }
            }

            // e. 尝试作为 ontologyId 通过 InstantiationTask 查找
            if (resolvedModelName == null) {
                List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(jenaModelName);
                Optional<InstantiationTask> completedTask = tasks.stream()
                        .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                        .max(Comparator.comparing(InstantiationTask::getVersion,
                                Comparator.nullsLast(Comparator.reverseOrder())));
                if (completedTask.isPresent()) {
                    resolvedModelName = resolveJenaModelName(completedTask.get());
                    log.info("QueryController 路径解析: ontologyId {} → task {} → jenaModelName {}",
                            jenaModelName, completedTask.get().getId(), resolvedModelName);
                } else {
                    log.warn("本体 {} 没有已完成的实例化任务", jenaModelName);
                }
            }

            // 用解析后的模型名重试查询
            if (resolvedModelName != null) {
                log.info("QueryController 路径解析: 使用解析后的模型名 {} 重试查询", resolvedModelName);
                queryResult = reasoningService.executeSparqlQuery(resolveTenantId(resolvedModelName), resolvedModelName, query);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontologyId", jenaModelName);
        result.put("queryType", "sparql");
        result.put("status", queryResult.isSuccess() ? "success" : "error");
        result.put("variables", queryResult.getVariables());
        result.put("bindings", queryResult.getResults());
        result.put("totalCount", queryResult.getResultCount());

        if (!queryResult.isSuccess()) {
            result.put("errorMessage", queryResult.getErrorMessage());
        }

        return Result.success(result);
    }

    /**
     * SPARQL 查询（通过 TDB2 持久化存储执行，body 中传 ontologyId）
     */
    @PostMapping("/sparql")
    @Operation(summary = "SPARQL 查询", description = "执行 SPARQL 查询语句，返回查询结果")
    public Result<Map<String, Object>> sparqlQuery(@RequestBody Map<String, String> request) {
        String query = request.get("query");
        String ontologyId = request.get("ontologyId");

        log.info("执行 SPARQL 查询, 本体: {}, 查询: {}", ontologyId, query);

        if (ontologyId == null || ontologyId.isBlank()) {
            return Result.error("ontologyId 不能为空");
        }
        if (query == null || query.isBlank()) {
            return Result.error("query 不能为空");
        }

        // ★ Step 0: 尝试解析 ontologyId 为实例的 graphUri（支持 instance UUID / ontology UUID / graphUri / 实例名称）
        String resolvedModelName = null;

        // 0a. 尝试作为 instanceId UUID 查找
        Optional<OntologyInstance> instanceOpt = instanceRepository.findById(ontologyId);
        if (instanceOpt.isPresent()) {
            resolvedModelName = instanceOpt.get().getGraphUri();
            log.info("QueryController ID解析: instanceId {} → graphUri {}", ontologyId, resolvedModelName);
        }

        // 0b. 尝试作为 graphUri 或实例名称查找（如 "smic-hdp-demoV15" 或完整 URI）
        if (resolvedModelName == null) {
            Optional<OntologyInstance> byGraphUri = instanceRepository.findByGraphUri(ontologyId);
            if (byGraphUri.isPresent()) {
                resolvedModelName = byGraphUri.get().getGraphUri();
                log.info("QueryController ID解析: graphUri/name {} → {}", ontologyId, resolvedModelName);
            }
        }
        if (resolvedModelName == null && !ontologyId.contains("://")) {
            String fullUri = "http://ontomind.com/instance/" + ontologyId;
            Optional<OntologyInstance> byFullUri = instanceRepository.findByGraphUri(fullUri);
            if (byFullUri.isPresent()) {
                resolvedModelName = byFullUri.get().getGraphUri();
                log.info("QueryController ID解析: name {} → fullUri {} → graphUri {}", ontologyId, fullUri, resolvedModelName);
            }
        }

        // 0c. 尝试作为 ontologyId UUID 查找关联实例
        if (resolvedModelName == null) {
            List<OntologyInstance> byOntology = instanceRepository.findByOntologyId(ontologyId);
            if (!byOntology.isEmpty()) {
                resolvedModelName = byOntology.get(0).getGraphUri();
                log.info("QueryController ID解析: ontologyId {} → instance graphUri {}", ontologyId, resolvedModelName);
            }
        }

        String effectiveModelName = (resolvedModelName != null) ? resolvedModelName : ontologyId;

        // 先尝试用解析后的 modelName 直接查询
        ReasoningService.SparqlQueryResult queryResult = reasoningService.executeSparqlQuery(resolveTenantId(effectiveModelName), effectiveModelName, query);

        // 如果本体未加载，尝试通过实例化任务找到对应的 TDB2 模型
        if (!queryResult.isSuccess() && queryResult.getErrorMessage() != null
                && queryResult.getErrorMessage().contains("本体未加载到 TDB2")) {
            log.info("本体 {} 未直接加载到 TDB2，尝试查找关联的实例化任务...", ontologyId);

            // 尝试作为 taskId 查找（API服务页面传的是 taskId）
            Optional<InstantiationTask> byId = instantiationTaskRepository.findById(ontologyId);
            if (byId.isPresent() && byId.get().getStatus() == InstantiationTask.TaskStatus.COMPLETED) {
                String jenaModelName = resolveJenaModelName(byId.get());
                log.info("通过 taskId {} 找到实例化任务 (v{})，使用 TDB2 模型: {}",
                        ontologyId, byId.get().getVersion(), jenaModelName);
                queryResult = reasoningService.executeSparqlQuery(byId.get().getTenantId(), jenaModelName, query);
            }

            // 再尝试作为 ontologyId 查找
            if (!queryResult.isSuccess() && queryResult.getErrorMessage() != null
                    && queryResult.getErrorMessage().contains("本体未加载到 TDB2")) {
                List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(ontologyId);
                Optional<InstantiationTask> completedTask = tasks.stream()
                        .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                        .max(Comparator.comparing(InstantiationTask::getVersion,
                                Comparator.nullsLast(Comparator.reverseOrder())));
                if (completedTask.isPresent()) {
                    String jenaModelName = resolveJenaModelName(completedTask.get());
                    log.info("通过 ontologyId {} 找到实例化任务 {} (v{})，使用 TDB2 模型: {}",
                            ontologyId, completedTask.get().getId(), completedTask.get().getVersion(), jenaModelName);
                    queryResult = reasoningService.executeSparqlQuery(completedTask.get().getTenantId(), jenaModelName, query);
                } else {
                    log.warn("本体 {} 没有已完成的实例化任务", ontologyId);
                }
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontologyId", ontologyId);
        result.put("queryType", "sparql");
        result.put("status", queryResult.isSuccess() ? "success" : "error");
        result.put("variables", queryResult.getVariables());
        result.put("bindings", queryResult.getResults());
        result.put("totalCount", queryResult.getResultCount());

        if (!queryResult.isSuccess()) {
            result.put("errorMessage", queryResult.getErrorMessage());
        }

        return Result.success(result);
    }

    /**
     * 数据集级 SPARQL 查询：对整个租户的 TDB2 Dataset（所有命名图，union default graph）执行查询。
     * 用于跨本体实例的全局查询；body 中传 tenantId + query。
     */
    @PostMapping("/dataset/sparql")
    @Operation(summary = "数据集级 SPARQL 查询", description = "对整个租户的 TDB2 Dataset（所有命名图，union default graph）执行 SPARQL 查询")
    public Result<Map<String, Object>> sparqlQueryDataset(@RequestBody Map<String, String> request) {
        String query = request.get("query");
        String tenantId = request.getOrDefault("tenantId", "default");

        if (query == null || query.isBlank()) {
            return Result.error("query 不能为空");
        }

        log.info("执行数据集级 SPARQL 查询, 租户: {}, 查询: {}", tenantId, query);

        ReasoningService.SparqlQueryResult queryResult = reasoningService.executeSparqlQueryOnDataset(tenantId, query);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tenantId", tenantId);
        result.put("queryType", "sparql-dataset");
        result.put("status", queryResult.isSuccess() ? "success" : "error");
        result.put("variables", queryResult.getVariables());
        result.put("bindings", queryResult.getResults());
        result.put("totalCount", queryResult.getResultCount());

        if (!queryResult.isSuccess()) {
            result.put("errorMessage", queryResult.getErrorMessage());
        }

        return Result.success(result);
    }

    /** 获取实例化任务的 Jena 命名图名称 */
    private String resolveJenaModelName(InstantiationTask task) {
        String name = task.getJenaModelName();
        if (name != null && !name.isBlank()) return name;
        // 兼容旧格式
        return "inst_" + task.getId();
    }

    /**
     * 解析模型名（instanceId UUID / ontologyId UUID / graphUri / jenaModelName）对应的租户 ID。
     * 全部解析失败时回退到默认租户。
     */
    private String resolveTenantId(String modelName) {
        if (modelName == null || modelName.isBlank()) return "default";
        try {
            Optional<OntologyInstance> byId = instanceRepository.findById(modelName);
            if (byId.isPresent() && byId.get().getTenantId() != null && !byId.get().getTenantId().isBlank()) {
                return byId.get().getTenantId();
            }
        } catch (Exception ignored) {}
        try {
            Optional<OntologyInstance> byGraphUri = instanceRepository.findByGraphUri(modelName);
            if (byGraphUri.isPresent() && byGraphUri.get().getTenantId() != null && !byGraphUri.get().getTenantId().isBlank()) {
                return byGraphUri.get().getTenantId();
            }
        } catch (Exception ignored) {}
        try {
            List<OntologyInstance> byOntology = instanceRepository.findByOntologyId(modelName);
            if (!byOntology.isEmpty() && byOntology.get(0).getTenantId() != null && !byOntology.get(0).getTenantId().isBlank()) {
                return byOntology.get(0).getTenantId();
            }
        } catch (Exception ignored) {}
        try {
            List<InstantiationTask> tasks = instantiationTaskRepository.findByJenaModelName(modelName);
            for (InstantiationTask t : tasks) {
                if (t.getTenantId() != null && !t.getTenantId().isBlank()) {
                    return t.getTenantId();
                }
            }
        } catch (Exception ignored) {}
        return "default";
    }

    /**
     * 自然语言查询
     */
    @PostMapping("/nl")
    @Operation(summary = "自然语言查询", description = "使用自然语言提问，系统自动转换为 SPARQL 并返回结果")
    public Result<Map<String, Object>> naturalLanguageQuery(@RequestBody Map<String, String> request) {
        String question = request.get("question");
        String ontologyId = request.get("ontologyId");

        log.info("执行自然语言查询, 本体: {}, 问题: {}", ontologyId, question);

        // TODO: 实际调用 LLM 将自然语言转换为 SPARQL，然后执行查询
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontologyId", ontologyId);
        result.put("queryType", "natural_language");
        result.put("originalQuestion", question);
        result.put("generatedSparql", "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10");
        result.put("status", "success");
        result.put("answer", "根据查询结果，系统中包含以下信息...");
        result.put("bindings", List.of());
        result.put("totalCount", 0);

        return Result.success(result);
    }
}
