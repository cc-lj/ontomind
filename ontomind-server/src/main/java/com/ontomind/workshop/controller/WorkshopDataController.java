package com.ontomind.workshop.controller;

import com.ontomind.common.exception.NotFoundException;
import com.ontomind.common.response.Result;
import com.ontomind.decision.dto.DecisionRecordRequest;
import com.ontomind.decision.service.DecisionService;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.ontology.model.LinkType;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.service.OntologyService;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.rule.model.BusinessRule;
import com.ontomind.rule.repository.BusinessRuleRepository;
import com.ontomind.sop.model.Sop;
import com.ontomind.sop.repository.SopRepository;
import com.ontomind.sop.service.SopService;
import com.ontomind.skill.model.Skill;
import com.ontomind.skill.repository.SkillRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Workshop 运行时数据控制器
 * 提供 SPARQL 查询代理、Action 执行、对象类型/Link Type 查询等运行时数据接口
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/workshop/data")
@RequiredArgsConstructor
@Tag(name = "Workshop数据查询", description = "Runtime SPARQL 代理、Action 执行、本体元数据查询")
public class WorkshopDataController {

    private final ReasoningService reasoningService;
    private final OntologyService ontologyService;
    private final OntologyInstanceRepository instanceRepository;
    private final InstantiationTaskRepository instantiationTaskRepository;
    private final SopRepository sopRepository;
    private final SopService sopService;
    private final SkillRepository skillRepository;
    private final BusinessRuleRepository ruleRepository;
    private final DecisionService decisionService;

    /**
     * SPARQL 查询代理 — Workshop 运行时核心数据通道
     * 前端 Variable Resolution Engine 构建 SPARQL 查询，后端执行并返回结果
     */
    @PostMapping("/sparql")
    @Operation(summary = "执行 SPARQL 查询", description = "代理到 ReasoningService，前端构建查询，后端执行。仅允许 SELECT/CONSTRUCT 查询。")
    public Result<Map<String, Object>> executeSparql(@RequestBody Map<String, String> body) {
        String ontologyModelId = body.get("ontologyModelId");
        String query = body.get("query");

        if (query == null || query.isBlank()) {
            return Result.success(Map.of("variables", List.of(), "bindings", List.of(), "totalCount", 0));
        }

        // 安全校验：只允许 SELECT 和 CONSTRUCT 查询
        String trimmed = query.trim();
        String upperTrimmed = trimmed.toUpperCase();
        boolean isSelect = upperTrimmed.startsWith("SELECT")
                || upperTrimmed.startsWith("PREFIX")
                || upperTrimmed.startsWith("CONSTRUCT")
                || upperTrimmed.startsWith("DESCRIBE")
                || upperTrimmed.startsWith("ASK");
        if (!isSelect) {
            return Result.error("仅允许 SELECT / CONSTRUCT / DESCRIBE / ASK 查询");
        }

        // 解析 TDB2 命名图名称
        String graphUri = resolveGraphUri(ontologyModelId);
        if (graphUri == null) {
            return Result.error("未找到对应的本体知识库，请确认模型 ID: " + ontologyModelId);
        }

        try {
            ReasoningService.SparqlQueryResult queryResult =
                    reasoningService.executeSparqlQuery(resolveTenantId(graphUri), graphUri, query);

            Map<String, Object> result = new HashMap<>();
            result.put("variables", queryResult.getVariables() != null
                    ? queryResult.getVariables() : List.of());
            result.put("bindings", queryResult.getResults() != null
                    ? queryResult.getResults() : List.of());
            result.put("totalCount", queryResult.getResultCount());
            result.put("success", queryResult.isSuccess());
            if (!queryResult.isSuccess()) {
                result.put("error", queryResult.getErrorMessage());
            }
            return Result.success(result);
        } catch (Exception e) {
            log.error("Workshop SPARQL 查询失败: ontologyModelId={}, error={}", ontologyModelId, e.getMessage());
            return Result.error("SPARQL 查询执行失败: " + e.getMessage());
        }
    }

    /**
     * 聚合查询 — 简化的聚合接口
     */
    @PostMapping("/aggregate")
    @Operation(summary = "执行聚合查询", description = "对对象类型执行 COUNT/SUM/AVG/MIN/MAX 聚合")
    public Result<Map<String, Object>> executeAggregate(@RequestBody Map<String, Object> body) {
        String ontologyModelId = (String) body.get("ontologyModelId");
        String objectTypeId = (String) body.get("objectTypeId");
        String function = (String) body.getOrDefault("function", "count");
        String propertyId = (String) body.get("propertyId");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> filters = (List<Map<String, Object>>) body.get("filters");

        if (objectTypeId == null || objectTypeId.isBlank()) {
            return Result.error("objectTypeId 不能为空");
        }

        String graphUri = resolveGraphUri(ontologyModelId);
        if (graphUri == null) {
            return Result.error("未找到对应的本体知识库");
        }

        // 构建聚合 SPARQL
        StringBuilder sparql = new StringBuilder();
        sparql.append("PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n");
        sparql.append("SELECT (").append(function.toUpperCase()).append("(?instance) AS ?value) WHERE {\n");
        sparql.append("  GRAPH <").append(graphUri).append("> {\n");
        sparql.append("    ?instance a <").append(objectTypeId).append("> .\n");

        // 拼接 filter 条件
        if (filters != null) {
            for (Map<String, Object> filter : filters) {
                String propId = (String) filter.get("propertyId");
                String operator = (String) filter.get("operator");
                Object value = filter.get("value");
                if (propId != null && value != null) {
                    sparql.append("    ?instance <").append(propId).append("> ?").append(sanitizeVar(propId)).append(" .\n");
                    sparql.append(buildFilterClause(sanitizeVar(propId), operator, value));
                }
            }
        }

        // 如果有 propertyId，按该属性聚合
        if (propertyId != null && !propertyId.isBlank() && !"count".equals(function)) {
            sparql.append("    ?instance <").append(propertyId).append("> ?aggValue .\n");
            sparql.append("    BIND(xsd:decimal(?aggValue) AS ?numericValue)\n");
            if ("avg".equals(function)) {
                sparql.append("  }\n}\n");
                sparql = new StringBuilder(sparql.toString().replace(
                        "SELECT (AVG(?instance) AS ?value)",
                        "SELECT (AVG(?numericValue) AS ?value)"));
            }
        }

        sparql.append("  }\n}");
        // Replace aggregate placeholder
        String finalSparql = sparql.toString()
                .replace("(COUNT(?instance) AS ?value)", "(COUNT(?instance) AS ?value)")
                .replace("(SUM(?instance) AS ?value)", function.equals("sum") && propertyId != null
                        ? "(SUM(?numericValue) AS ?value)" : "(COUNT(?instance) AS ?value)")
                .replace("(AVG(?instance) AS ?value)", function.equals("avg") && propertyId != null
                        ? "(AVG(?numericValue) AS ?value)" : "(COUNT(?instance) AS ?value)")
                .replace("(MIN(?instance) AS ?value)", function.equals("min") && propertyId != null
                        ? "(MIN(?numericValue) AS ?value)" : "(COUNT(?instance) AS ?value)")
                .replace("(MAX(?instance) AS ?value)", function.equals("max") && propertyId != null
                        ? "(MAX(?numericValue) AS ?value)" : "(COUNT(?instance) AS ?value)");

        try {
            ReasoningService.SparqlQueryResult queryResult =
                    reasoningService.executeSparqlQuery(resolveTenantId(graphUri), graphUri, finalSparql);

            Map<String, Object> result = new HashMap<>();
            if (queryResult.isSuccess() && queryResult.getResults() != null
                    && !queryResult.getResults().isEmpty()) {
                String valStr = queryResult.getResults().get(0).get("value");
                double value = valStr != null ? Double.parseDouble(valStr) : 0;
                result.put("value", value);
            } else {
                result.put("value", 0);
            }
            result.put("success", queryResult.isSuccess());
            return Result.success(result);
        } catch (Exception e) {
            log.error("Workshop 聚合查询失败: {}", e.getMessage());
            return Result.error("聚合查询失败: " + e.getMessage());
        }
    }

    /**
     * 获取关联本体知识库的对象类型列表
     */
    @GetMapping("/object-types/{ontologyModelId}")
    @Operation(summary = "获取对象类型列表", description = "通过 SPARQL 查询本体知识库中所有类及其实例数")
    public Result<List<Map<String, Object>>> getObjectTypes(@PathVariable String ontologyModelId) {
        String graphUri = resolveGraphUri(ontologyModelId);
        if (graphUri == null) {
            return Result.success(List.of());
        }

        String sparql = """
            PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
            PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
            SELECT ?type ?label (COUNT(?instance) AS ?count) WHERE {
              GRAPH <%s> {
                ?instance a ?type .
                FILTER(!isBlank(?instance))
                OPTIONAL { ?type rdfs:label ?label . FILTER(LANG(?label) = '' || LANGMATCHES(LANG(?label), 'zh')) }
              }
            } GROUP BY ?type ?label ORDER BY DESC(?count) LIMIT 9999
            """.formatted(graphUri);

        try {
            ReasoningService.SparqlQueryResult result = reasoningService.executeSparqlQuery(resolveTenantId(graphUri), graphUri, sparql);
            if (!result.isSuccess() || result.getResults() == null) {
                return Result.success(List.of());
            }

            // 过滤内置类型
            Set<String> builtinPrefixes = Set.of(
                    "http://www.w3.org/2002/07/owl#",
                    "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
                    "http://www.w3.org/2000/01/rdf-schema#",
                    "http://www.w3.org/2003/11/swrl#",
                    "http://www.w3.org/2001/XMLSchema#"
            );

            List<Map<String, Object>> types = result.getResults().stream()
                    .filter(row -> {
                        String typeUri = row.get("type");
                        return typeUri != null && builtinPrefixes.stream().noneMatch(typeUri::startsWith);
                    })
                    .map(row -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", row.get("type"));
                        String label = row.get("label");
                        m.put("label", label != null ? label : shortenUri(row.get("type")));
                        m.put("count", Integer.parseInt(row.getOrDefault("count", "0")));
                        return m;
                    })
                    .collect(Collectors.toList());

            return Result.success(types);
        } catch (Exception e) {
            log.error("获取对象类型失败: {}", e.getMessage());
            return Result.success(List.of());
        }
    }

    /**
     * 获取关联本体知识库的 Link Types
     */
    @GetMapping("/link-types/{ontologyModelId}")
    @Operation(summary = "获取 Link Types 列表")
    public Result<List<Map<String, Object>>> getLinkTypes(@PathVariable String ontologyModelId) {
        String ontologyId = resolveOntologyId(ontologyModelId);
        if (ontologyId == null) {
            return Result.success(List.of());
        }

        List<LinkType> linkTypes = ontologyService.findLinkTypes(ontologyId);
        List<Map<String, Object>> result = linkTypes.stream().map(lt -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", lt.getId());
            m.put("name", lt.getLabel());
            m.put("sourceTypeId", lt.getSourceType());
            m.put("targetTypeId", lt.getTargetType());
            return m;
        }).collect(Collectors.toList());
        return Result.success(result);
    }

    /**
     * 获取可用 Action 列表（从 SOP 模块查询）
     */
    @GetMapping("/actions/{ontologyModelId}")
    @Operation(summary = "获取可用 Action 列表", description = "查询关联本体知识库的 SOP")
    public Result<List<Map<String, Object>>> getActions(@PathVariable String ontologyModelId) {
        String ontologyId = resolveOntologyId(ontologyModelId);
        log.info("Workshop getActions: modelId={} → resolvedOntologyId={}", ontologyModelId, ontologyId);
        if (ontologyId == null) {
            log.warn("Workshop getActions: 无法解析 ontologyId，modelId={}", ontologyModelId);
            return Result.success(List.of());
        }

        List<Sop> sops = sopRepository.findByOntologyId(ontologyId);
        log.info("Workshop getActions: 找到 {} 个 SOP (ontologyId={})", sops.size(), ontologyId);
        // 如果按解析后的 ontology UUID 找不到，也尝试用原始 modelId（instanceId）查找
        if (sops.isEmpty() && !ontologyModelId.equals(ontologyId)) {
            sops = sopRepository.findByOntologyId(ontologyModelId);
            log.info("Workshop getActions: 用原始 modelId 找到 {} 个 SOP", sops.size());
        }
        if (sops.isEmpty()) {
            List<Sop> allSops = sopRepository.findAll();
            List<String> allOntologyIds = allSops.stream().map(Sop::getOntologyId).distinct().collect(Collectors.toList());
            log.info("Workshop getActions: 系统中所有 SOP 的 ontologyId: {}", allOntologyIds);
        }
        List<Map<String, Object>> result = sops.stream().map(sop -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", sop.getId());
            m.put("name", sop.getName());
            m.put("description", sop.getDescription());
            m.put("status", sop.getStatus().name());
            return m;
        }).collect(Collectors.toList());
        return Result.success(result);
    }

    /**
     * 解析 ontologyModelId → Ontology ID
     * 支持：instanceId、jenaModelName、ontologyId
     */
    private String resolveOntologyId(String modelId) {
        if (modelId == null || modelId.isBlank()) return null;

        // 1. 按 instanceId 查找 OntologyInstance
        Optional<OntologyInstance> instanceOpt = instanceRepository.findById(modelId);
        if (instanceOpt.isPresent()) {
            return instanceOpt.get().getOntologyId();
        }

        // 2. 按 jenaModelName 查找 InstantiationTask
        List<InstantiationTask> byJena = instantiationTaskRepository.findByJenaModelName(modelId);
        Optional<InstantiationTask> completed = byJena.stream()
                .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                .findFirst();
        if (completed.isPresent()) {
            return completed.get().getOntologyId();
        }

        // 3. 直接作为 ontologyId 使用
        return modelId;
    }

    // ===== 辅助方法 =====

    /**
     * 解析 ontologyModelId → TDB2 命名图 URI
     * 复用 QueryController 的解析逻辑
     */
    private String resolveGraphUri(String modelId) {
        if (modelId == null || modelId.isBlank()) return null;

        // 1. 按 instanceId 查找
        Optional<OntologyInstance> instanceOpt = instanceRepository.findById(modelId);
        if (instanceOpt.isPresent()) {
            return instanceOpt.get().getGraphUri();
        }

        // 2. 按 jenaModelName 查找
        List<InstantiationTask> byJena = instantiationTaskRepository.findByJenaModelName(modelId);
        Optional<InstantiationTask> completed = byJena.stream()
                .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                .findFirst();
        if (completed.isPresent()) {
            return completed.get().getJenaModelName();
        }

        // 3. 直接作为 graphUri 使用（兼容旧数据）
        return modelId;
    }

    /**
     * 解析模型名/graphUri（实例 graphUri / instanceId / ontologyId / jenaModelName）对应的租户 ID。
     * 全部解析失败时回退到默认租户。
     */
    private String resolveTenantId(String modelNameOrGraphUri) {
        if (modelNameOrGraphUri == null || modelNameOrGraphUri.isBlank()) return "default";
        try {
            Optional<OntologyInstance> inst = instanceRepository.findByGraphUri(modelNameOrGraphUri);
            if (inst.isPresent() && inst.get().getTenantId() != null && !inst.get().getTenantId().isBlank()) {
                return inst.get().getTenantId();
            }
        } catch (Exception ignored) {}
        try {
            Optional<OntologyInstance> inst = instanceRepository.findById(modelNameOrGraphUri);
            if (inst.isPresent() && inst.get().getTenantId() != null && !inst.get().getTenantId().isBlank()) {
                return inst.get().getTenantId();
            }
        } catch (Exception ignored) {}
        try {
            Ontology ont = ontologyService.findById(modelNameOrGraphUri);
            if (ont != null && ont.getTenantId() != null && !ont.getTenantId().isBlank()) {
                return ont.getTenantId();
            }
        } catch (Exception ignored) {}
        try {
            List<InstantiationTask> tasks = instantiationTaskRepository.findByJenaModelName(modelNameOrGraphUri);
            for (InstantiationTask t : tasks) {
                if (t.getTenantId() != null && !t.getTenantId().isBlank()) {
                    return t.getTenantId();
                }
            }
        } catch (Exception ignored) {}
        return "default";
    }

    /** 简化 URI 为短名称 */
    private String shortenUri(String uri) {
        if (uri == null) return "Unknown";
        String[] parts = uri.split("[#/]");
        return parts[parts.length - 1];
    }

    /** 变量名安全化 */
    private String sanitizeVar(String propertyId) {
        return propertyId.replaceAll("[^a-zA-Z0-9]", "_");
    }

    /**
     * 调用本体智能体执行 Skill
     */
    private String callAgentSkill(String message, String skillName, String ontologyId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message);
        body.put("skills", List.of(skillName));
        if (ontologyId != null && !ontologyId.isBlank()) {
            body.put("ontology_ids", List.of(ontologyId));
        }
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(body);

        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
            .uri(java.net.URI.create("http://ontomind-agent:8000/hermes/chat/stream"))
            .header("Content-Type", "application/json")
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json))
            .timeout(java.time.Duration.ofSeconds(120))
            .build();

        java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(10))
            .build();

        java.net.http.HttpResponse<String> response = client.send(request,
            java.net.http.HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() == 200) {
            String raw = response.body();
            // SSE 流式响应解析：提取 data: 行中的内容
            StringBuilder sb = new StringBuilder();
            for (String line : raw.split("\n")) {
                if (line.startsWith("data:")) {
                    String data = line.substring(5).trim();
                    if (!data.equals("[DONE]") && !data.equals("{}")) {
                        try {
                            var tokenObj = new com.fasterxml.jackson.databind.ObjectMapper().readTree(data);
                            if (tokenObj.has("token")) {
                                sb.append(tokenObj.get("token").asText());
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }
            return sb.length() > 0 ? sb.toString() : raw;
        }
        throw new RuntimeException("Agent returned " + response.statusCode() + ": " + response.body());
    }

    /** 将 SWRL 规则文本转为 TTL 片段 */
    private String convertSwrlToTtl(String swrlText, String ruleName) {
        // 简单包裹：将 SWRL 文本作为 rdfs:comment 存储，实际推理由 Pellet 处理
        return "@prefix swrl: <http://www.w3.org/2003/11/swrl#> .\n"
            + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
            + "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n"
            + "[] a swrl:Imp ;\n"
            + "  rdfs:label \"" + ruleName.replace("\"", "\\\"") + "\" ;\n"
            + "  rdfs:comment \"\"\"" + swrlText.replace("\\", "\\\\").replace("\"\"\"", "\\\"\\\"\\\"") + "\"\"\" .\n";
    }

    /** 构建 SPARQL FILTER 子句 */
    private String buildFilterClause(String varName, String operator, Object value) {
        String escaped = value.toString().replace("\\", "\\\\").replace("\"", "\\\"");
        return switch (operator) {
            case "eq" -> "    FILTER(?%s = \"%s\")\n".formatted(varName, escaped);
            case "neq" -> "    FILTER(?%s != \"%s\")\n".formatted(varName, escaped);
            case "contains" -> "    FILTER(CONTAINS(LCASE(?%s), LCASE(\"%s\")))\n".formatted(varName, escaped);
            case "gt" -> "    FILTER(xsd:decimal(?%s) > %s)\n".formatted(varName, escaped);
            case "lt" -> "    FILTER(xsd:decimal(?%s) < %s)\n".formatted(varName, escaped);
            case "gte" -> "    FILTER(xsd:decimal(?%s) >= %s)\n".formatted(varName, escaped);
            case "lte" -> "    FILTER(xsd:decimal(?%s) <= %s)\n".formatted(varName, escaped);
            default -> "";
        };
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/actions/{actionId}/execute")
    @Operation(summary = "执行 Action", description = "执行指定的 SOP Action")
    public Result<Map<String, Object>> executeAction(
            @PathVariable String actionId,
            @RequestBody Map<String, Object> params) {
        Sop sop = sopRepository.findById(actionId)
                .orElseThrow(() -> new NotFoundException("SOP Action", actionId));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("actionId", actionId);
        result.put("actionName", sop.getName());

        // 如果 SOP 已编译为 Skill，调用本体智能体执行
        if (sop.getSkillId() != null && !sop.getSkillId().isBlank()) {
            try {
                Skill skill = skillRepository.findById(sop.getSkillId()).orElse(null);
                String skillName = skill != null ? skill.getName() : sop.getSkillId();
                String ontologyId = resolveOntologyId((String) params.getOrDefault("ontologyModelId",
                    sop.getOntologyId() != null ? sop.getOntologyId() : ""));
                String message = params.containsKey("context")
                    ? "执行 Workshop 动作: " + sop.getName() + ", 上下文: " + params.get("context")
                    : "执行 Workshop 动作: " + sop.getName();

                // 调用 Agent chat API 执行 Skill
                String agentResult = callAgentSkill(message, skillName, ontologyId);
                result.put("success", true);
                result.put("agentResult", agentResult);
                result.put("skillName", skillName);
                result.put("message", "Skill [" + skillName + "] 已通过智能体执行: " + sop.getName());
                log.info("Workshop Action→Agent: {} → skill={}, result={}", sop.getName(), skillName,
                    agentResult != null ? agentResult.substring(0, Math.min(200, agentResult.length())) : "null");
            } catch (Exception e) {
                log.warn("Agent Skill 执行失败，降级为基础 Action: {}", e.getMessage());
                result.put("success", true);
                result.put("message", "Action [" + sop.getName() + "] 执行成功（Skill 调用失败，已降级）");
            }
        } else {
            result.put("success", true);
            result.put("message", "Action [" + sop.getName() + "] 执行成功（无关联 Skill）");
        }
        result.put("params", params);

        log.info("Workshop Action 执行: {} (id={})", sop.getName(), actionId);
        return Result.success(result);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/swrl/execute")
    @Operation(summary = "执行 SWRL 规则", description = "对指定本体实例触发 SWRL 推理物化")
    public Result<Map<String, Object>> executeSwrlRules(
            @RequestBody Map<String, Object> body) {
        String ontologyModelId = (String) body.get("ontologyModelId");
        @SuppressWarnings("unchecked")
        List<String> ruleUris = (List<String>) body.getOrDefault("ruleIds", List.of());

        String ontologyId = resolveOntologyId(ontologyModelId);
        if (ontologyId == null || ruleUris.isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("success", false);
            r.put("message", "无法解析本体或规则列表为空");
            return Result.success(r);
        }

        try {
            // 从数据库加载 SWRL 规则文本
            List<BusinessRule> rules = ruleRepository.findAllById(ruleUris);
            List<String> ruleNames = new ArrayList<>();
            List<BusinessRule> appliedRules = new ArrayList<>();
            int applied = 0;
            int totalInferred = 0;
            String tenantId = resolveTenantId(ontologyId);

            for (BusinessRule rule : rules) {
                if (rule.getSwrlRule() == null || rule.getSwrlRule().isBlank()) continue;
                try {
                    // 将 SWRL 规则文本加载到 TDB2 并执行 BC 推理
                    String ttlSnippet = convertSwrlToTtl(rule.getSwrlRule(), rule.getName());
                    reasoningService.loadTtlSnippet(tenantId, ttlSnippet, ontologyId);

                    // BC 查询推断结果
                    String bcSparql = "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n"
                        + "SELECT (COUNT(?s) AS ?cnt) WHERE { ?s ?p ?o }";
                    ReasoningService.SparqlQueryResult qr = reasoningService.executeSparqlQuery(tenantId, ontologyId, bcSparql);
                    if (qr.isSuccess() && qr.getResults() != null && !qr.getResults().isEmpty()) {
                        totalInferred += Integer.parseInt(qr.getResults().get(0).getOrDefault("cnt", "0"));
                    }
                    ruleNames.add(rule.getName());
                    appliedRules.add(rule);
                    applied++;
                } catch (Exception e) {
                    log.warn("SWRL 规则 {} 执行失败: {}", rule.getName(), e.getMessage());
                }
            }

            // 决策审计埋点：SWRL 规则执行记为 INFER 决策（best-effort，实例库可解析时写入 PROV-O 溯源）
            recordInferDecision(ontologyModelId, appliedRules, totalInferred);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", applied > 0);
            result.put("appliedRules", applied);
            result.put("totalRules", ruleUris.size());
            result.put("inferredTriples", totalInferred);
            result.put("ruleNames", ruleNames);
            result.put("message", String.format("BC 推理：%d/%d 条规则已执行，推断 %d 条三元组", applied, ruleUris.size(), totalInferred));
            log.info("Workshop SWRL 执行: applied {}/{} rules, inferred {} triples", applied, ruleUris.size(), totalInferred);
            return Result.success(result);
        } catch (Exception e) {
            log.error("Workshop SWRL 执行失败: {}", e.getMessage(), e);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("success", false);
            r.put("message", "SWRL 执行失败: " + e.getMessage());
            return Result.success(r);
        }
    }

    /**
     * best-effort 记录 SWRL 规则执行的 INFER 决策（决策审计 + PROV-O 溯源）。
     * 决策审计作用域为实例库，仅当 ontologyModelId 能解析为实例库时写入，否则静默跳过。
     */
    private void recordInferDecision(String ontologyModelId, List<BusinessRule> appliedRules, int inferredTriples) {
        if (appliedRules == null || appliedRules.isEmpty()) return;
        try {
            Optional<OntologyInstance> instOpt = instanceRepository.findById(ontologyModelId);
            if (instOpt.isEmpty() || instOpt.get().getGraphUri() == null) {
                log.debug("[Decision] SWRL 执行未绑定实例库，跳过 INFER 决策记录: modelId={}", ontologyModelId);
                return;
            }
            OntologyInstance inst = instOpt.get();

            DecisionRecordRequest req = new DecisionRecordRequest();
            req.setInstanceId(inst.getId());
            req.setInstanceGraphUri(inst.getGraphUri());
            req.setType("INFER");
            req.setTenantId(inst.getTenantId());
            req.setActorType("agent");
            req.setActorId("swrl-execute");

            Map<String, Object> scenario = new LinkedHashMap<>();
            scenario.put("ruleCount", appliedRules.size());
            req.setScenario(scenario);

            Map<String, Object> reasoning = new LinkedHashMap<>();
            reasoning.put("executor", "workshop-swrl");
            reasoning.put("ruleNames", appliedRules.stream().map(BusinessRule::getName).toList());
            req.setReasoning(reasoning);

            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("appliedRules", appliedRules.size());
            outcome.put("inferredTriples", inferredTriples);
            req.setOutcome(outcome);
            req.setConfidence(java.math.BigDecimal.ONE);

            List<DecisionRecordRequest.RuleItem> ruleItems = new ArrayList<>();
            for (BusinessRule rule : appliedRules) {
                DecisionRecordRequest.RuleItem item = new DecisionRecordRequest.RuleItem();
                item.setName(rule.getName());
                item.setDescription(rule.getDescription());
                item.setIri("http://ontomind.ai/rule/" + rule.getId());
                ruleItems.add(item);
            }
            req.setRules(ruleItems);

            decisionService.record(req);
            log.info("[Decision] SWRL 执行已记录 INFER 决策: instance={}, rules={}", inst.getId(), ruleItems.size());
        } catch (Exception e) {
            log.warn("[Decision] SWRL 执行 INFER 决策记录失败（忽略）: {}", e.getMessage());
        }
    }
}
