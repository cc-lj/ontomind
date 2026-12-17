package com.ontomind.rule.controller;

import com.ontomind.rule.model.BusinessRule;
import com.ontomind.rule.model.MergeRuleRequest;
import com.ontomind.rule.model.SimilarRulePair;
import com.ontomind.rule.service.RuleService;
import com.ontomind.rule.util.SwrlAggregateSplitter;
import com.ontomind.rule.validation.SwrlSyntaxValidator;
import com.ontomind.oxirs.SwrlRuleAnalyzer;
import com.ontomind.ontology.model.LinkType;
import com.ontomind.ontology.model.ObjectType;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.service.OntologyService;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.common.response.Result;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.util.LlmHttpClientFactory;
import com.ontomind.modelconfig.model.ModelConfig;
import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.model.ReasoningConfigUtil;
import com.ontomind.modelconfig.repository.ModelConfigRepository;
import com.ontomind.modelconfig.repository.ModelProviderRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.rdf.model.*;
import org.apache.jena.reasoner.Reasoner;
import org.apache.jena.reasoner.rulesys.GenericRuleReasoner;
import org.apache.jena.reasoner.rulesys.Rule;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 业务规则控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/rules")
@RequiredArgsConstructor
@Tag(name = "业务规则管理", description = "业务规则的增删改查及状态管理")
public class RuleController {

    /** 在线测试 SWRL 的实例图三元组上限：超过则拒绝（整图复制进内存 + InfModel 会显著占用堆）。 */
    private static final long MAX_SWRL_TEST_TRIPLES = 200_000L;

    private final RuleService ruleService;
    private final OntologyService ontologyService;
    private final ReasoningService reasoningService;
    private final OntologyInstanceRepository instanceRepository;
    private final ModelProviderRepository modelProviderRepository;
    private final ModelConfigRepository modelConfigRepository;
    private final ObjectMapper objectMapper;

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    @Operation(summary = "创建业务规则", description = "新增一条业务规则")
    public Result<BusinessRule> create(@Valid @RequestBody BusinessRule rule) {
        return Result.success(ruleService.create(rule));
    }

    @GetMapping
    @Operation(summary = "查询所有业务规则（分页）", description = "获取业务规则列表，排除 TEXT 大字段")
    public Result<Map<String, Object>> findAll(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<BusinessRule> result = ruleService.findAll(pageable);
        return Result.success(buildPageResult(result, RuleController::toRuleSummaryMap));
    }

    @GetMapping("/{id}")
    @Operation(summary = "查询业务规则详情", description = "根据ID获取业务规则详细信息")
    public Result<BusinessRule> findById(@PathVariable String id) {
        BusinessRule rule = ruleService.findById(id);
        if (rule != null) {
            rule.setInvolvedObjectProperties(deriveObjectProperties(rule));
        }
        return Result.success(rule);
    }

    @GetMapping("/ontology/{ontologyId}")
    @Operation(summary = "根据本体查询规则（分页）", description = "获取指定本体下的业务规则，排除 TEXT 大字段")
    public Result<Map<String, Object>> findByOntologyId(
            @PathVariable String ontologyId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<BusinessRule> result = ruleService.findByOntologyId(ontologyId, pageable);
        // 断链风险：该本体最近一次 Step2 映射里断链的对象属性本地名，逐条规则做交集，供前端徽标展示
        java.util.Set<String> brokenProps = ruleService.findBrokenObjectProps(ontologyId);
        return Result.success(buildPageResult(result, r -> {
            Map<String, Object> m = toRuleSummaryMap(r);
            java.util.Set<String> rBroken = new java.util.LinkedHashSet<>();
            if (!brokenProps.isEmpty() && r.getSwrlRule() != null && !r.getSwrlRule().isBlank()) {
                for (String local : brokenProps) {
                    if (r.getSwrlRule().contains(local + "(")) rBroken.add(local);
                }
            }
            m.put("brokenObjProps", rBroken);
            return m;
        }));
    }

    /** 构建分页响应，排除 TEXT 大字段 */
    private static Map<String, Object> buildPageResult(Page<BusinessRule> page,
            java.util.function.Function<BusinessRule, Map<String, Object>> mapper) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", page.getContent().stream().map(mapper).collect(Collectors.toList()));
        result.put("totalElements", page.getTotalElements());
        result.put("totalPages", page.getTotalPages());
        result.put("number", page.getNumber());
        result.put("size", page.getSize());
        return result;
    }

    /** 列表轻量 Map：排除 actionJson 等大字段，保留 SWRL 表达式及元数据 */
    private static Map<String, Object> toRuleSummaryMap(BusinessRule r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("ontologyId", r.getOntologyId());
        m.put("name", r.getName());
        m.put("description", r.getDescription());
        m.put("type", r.getType());
        m.put("priority", r.getPriority());
        m.put("swrlRule", r.getSwrlRule());
        m.put("involvedClasses", r.getInvolvedClasses());
        m.put("involvedDataProperties", r.getInvolvedDataProperties());
        m.put("involvedObjectProperties", deriveObjectProperties(r));
        m.put("dryRunMatched", r.getDryRunMatched());
        m.put("dryRunDerived", r.getDryRunDerived());
        m.put("applyInferred", r.getApplyInferred());
        m.put("conditionJson", r.getConditionJson());
        m.put("source", r.getSource());
        m.put("confidence", r.getConfidence());
        m.put("status", r.getStatus());
        m.put("swrlStatus", classifySwrlStatus(r));
        // 状态具体原因（含多行规则 / 含否定 / 无箭头 / head 内置函数等），供前端徽标提示
        String swrlExpr = r.getSwrlRule();
        m.put("swrlStatusReason", swrlExpr == null || swrlExpr.isBlank() ? null : swrlStatusReason(swrlExpr));
        m.put("effectiveFrom", r.getEffectiveFrom());
        m.put("effectiveUntil", r.getEffectiveUntil());
        m.put("createdAt", r.getCreatedAt());
        m.put("updatedAt", r.getUpdatedAt());
        return m;
    }

    /** 从 SWRL 表达式推导规则涉及的对象属性（= 二进制原子谓词 - 数据属性 - 类），返回 JSON 数组（:shortName）。 */
    private static String deriveObjectProperties(BusinessRule r) {
        java.util.Set<String> objProps = new java.util.LinkedHashSet<>();
        String swrl = r.getSwrlRule();
        if (swrl == null || swrl.isBlank()) return "[]";
        java.util.Set<String> dataProps = parseIriListNames(r.getInvolvedDataProperties());
        java.util.Set<String> classes = parseIriListNames(r.getInvolvedClasses());
        for (String atom : swrl.split("\\^|->|→|=>")) {
            atom = atom.trim();
            if (atom.isEmpty() || atom.startsWith("swrlb:") || atom.startsWith("swrl:") || atom.startsWith("swrlx:")) continue;
            // 只匹配二元原子 prop(?x, ?y) / prop(?x, "lit") / prop(?x, 123)；单参数 ClassAtom Name(?x) 不匹配
            java.util.regex.Matcher pm = java.util.regex.Pattern
                    .compile("^([\\w:][\\w.:/#-]*)\\(\\s*\\?\\w[\\w-]*\\s*,\\s*(.+?)\\s*\\)$").matcher(atom);
            if (!pm.matches()) continue;
            String pred = pm.group(1);
            String arg2 = pm.group(2).trim();
            String bare = pred.startsWith(":") ? pred.substring(1) : pred;
            // 字面量宾语（字符串/数字/布尔）→ 数据属性，必非对象属性
            if (arg2.startsWith("\"") || arg2.startsWith("'")
                    || arg2.matches("-?\\d+(\\.\\d+)?")
                    || arg2.equals("true") || arg2.equals("false")) {
                continue;
            }
            // IRI 宾语（:xxx 或 http://）→ 对象属性（指向个体）
            if (arg2.startsWith(":") || arg2.startsWith("http://") || arg2.startsWith("https://")) {
                objProps.add(":" + bare);
                continue;
            }
            // 变量宾语（?y）→ 语义歧义：按 involvedDataProperties / involvedClasses 反查，排除已知数据属性/类后归为对象属性
            if (dataProps.contains(bare) || classes.contains(bare)) continue;
            objProps.add(":" + bare);
        }
        try {
            return new ObjectMapper().writeValueAsString(new java.util.ArrayList<>(objProps));
        } catch (Exception e) {
            return "[]";
        }
    }

    /** 解析 involvedClasses / involvedDataProperties 的 JSON 数组，返回本地名集合。 */
    private static java.util.Set<String> parseIriListNames(String json) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        if (json == null || json.isBlank()) return names;
        try {
            ObjectMapper om = new ObjectMapper();
            java.util.List<?> list = om.readValue(json, java.util.List.class);
            for (Object o : list) {
                if (o == null) continue;
                String bare = bareName(o.toString());
                if (!bare.isBlank()) names.add(bare);
            }
        } catch (Exception ignored) {
        }
        return names;
    }

    /** IRI → 本地名（去掉 # 或 / 之后的部分及前导冒号）。 */
    private static String bareName(String iri) {
        if (iri == null || iri.isBlank()) return "";
        String s = iri.trim();
        if (s.startsWith("<") && s.endsWith(">")) s = s.substring(1, s.length() - 1);
        int idx = Math.max(s.lastIndexOf('#'), s.lastIndexOf('/'));
        if (idx >= 0) s = s.substring(idx + 1);
        if (s.startsWith(":")) s = s.substring(1);
        return s;
    }

    /**
     * ★ P3：SWRL 规则可执行性状态（供前端徽标）。
     * <ul>
     *   <li>{@code ok} —— 有表达式且结构合法，可执行；</li>
     *   <li>{@code degraded} —— 无 swrl 表达式（已降级/未生成），推理不触发；</li>
     *   <li>{@code needs_split} —— 单条 swrlRule 含多行规则（if-else 拆分），可一键拆分后分别执行；</li>
     *   <li>{@code broken} —— 结构损坏（否定/无箭头/head 内置函数），即使有表达式也无法执行。</li>
     * </ul>
     */
    private static String classifySwrlStatus(BusinessRule r) {
        String swrl = r.getSwrlRule();
        if (swrl == null || swrl.isBlank()) return "degraded";
        if (isMultiRuleSwrl(swrl)) return "needs_split";
        return swrlStructuralProblem(swrl) == null ? "ok" : "broken";
    }

    /** 单条 swrlRule 内是否含多条规则（多个箭头，无论是否换行，如换行多规则或 A -> B -> C 链式箭头） */
    private static boolean isMultiRuleSwrl(String swrl) {
        return swrl.split("->|→|=>", -1).length - 1 > 1;
    }

    /** 返回 SWRL 表达式的「不可执行」结构问题描述，合法返回 null；多行规则单独归入 needs_split，不在此列 */
    private static String swrlStructuralProblem(String swrl) {
        if (swrl.contains("¬")
                || java.util.regex.Pattern.compile("\\bnot\\b\\s*[?(]", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(swrl).find()) {
            return "含否定(not/¬)，SWRL 不可表达";
        }
        String[] parts = swrl.split("->|→|=>");
        if (parts.length < 2) return "无规则箭头(->)";
        String body = parts[0].trim();
        String head = parts[1].trim();
        if (body.isEmpty() || head.isEmpty()) return "body/head 为空";
        if (head.contains("swrlb:") || head.contains("swrl:") || head.contains("swrlx:")) return "head 含内置函数(DL-safe 违规)";
        if (containsHeadSelfLoop(head)) return "head 自环 pred(?v,?v)(无环伪实现)";
        return null;
    }

    /** head 半部是否含自环原子 pred(?v,?v)（同变量既作主语又作宾语/值），属「无环」伪实现；排除 swrlb:/swrl: 内置函数 */
    private static boolean containsHeadSelfLoop(String head) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([\\w:][\\w.:/#-]*)\\s*\\(\\s*\\?(\\w[\\w-]*)\\s*,\\s*\\?\\2\\s*\\)")
                .matcher(head);
        while (m.find()) {
            String pred = m.group(1);
            if (!pred.startsWith("swrlb:") && !pred.startsWith("swrl:") && !pred.startsWith("swrlx:")) return true;
        }
        return false;
    }

    /** 返回状态的展示原因，供前端徽标 Tooltip；ok/degraded 时返回 null */
    private static String swrlStatusReason(String swrl) {
        if (isMultiRuleSwrl(swrl)) return "含多行规则(if-else 拆分)，需拆分为多条";
        return swrlStructuralProblem(swrl);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    @Operation(summary = "更新业务规则", description = "更新业务规则定义")
    public Result<BusinessRule> update(@PathVariable String id, @Valid @RequestBody BusinessRule rule) {
        return Result.success(ruleService.update(id, rule));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    @Operation(summary = "删除业务规则", description = "删除指定业务规则")
    public Result<Void> delete(@PathVariable String id) {
        ruleService.delete(id);
        return Result.success();
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/batch-delete")
    @Operation(summary = "批量删除业务规则", description = "按 ID 列表批量删除业务规则；不存在的 ID 跳过并在 notFound 中返回，删除异常的 ID 在 failed 中返回")
    public Result<Map<String, Object>> batchDelete(@RequestBody Map<String, Object> body) {
        Object raw = body.get("ids");
        if (!(raw instanceof List<?> ids) || ids.isEmpty()) {
            throw new BusinessException("请选择要删除的规则");
        }
        int deleted = 0;
        List<String> notFound = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Object item : ids) {
            if (item == null || item.toString().isBlank()) continue;
            String id = item.toString();
            try {
                ruleService.delete(id);
                deleted++;
            } catch (BusinessException e) {
                // 规则不存在（可能已被其他操作删除）：跳过，不算失败
                notFound.add(id);
                log.warn("批量删除规则跳过，规则不存在: {} ({})", id, e.getMessage());
            } catch (Exception e) {
                failed.add(id);
                log.error("批量删除规则失败，已跳过: {}", id, e);
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deleted", deleted);
        data.put("notFound", notFound);
        data.put("failed", failed);
        return Result.success(data);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/activate")
    @Operation(summary = "激活业务规则", description = "将规则状态设置为活跃")
    public Result<BusinessRule> activate(@PathVariable String id) {
        return Result.success(ruleService.activate(id));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/deactivate")
    @Operation(summary = "停用业务规则", description = "将规则状态设置为草稿")
    public Result<BusinessRule> deactivate(@PathVariable String id) {
        return Result.success(ruleService.deactivate(id));
    }

    @GetMapping("/swrl-count")
    @Operation(summary = "统计SWRL规则数量", description = "获取数据库中SWRL类型规则的总数")
    public Result<Long> getSwrlRuleCount() {
        return Result.success(ruleService.countSwrlRules());
    }

    @PostMapping("/validate-swrl")
    @Operation(summary = "校验 SWRL 表达式", description = "解析并校验 SWRL 表面语法，可选地检查引用的类和属性是否存在于指定本体中。支持 swrlRules 数组批量校验并做跨规则语义冲突检测")
    public Result<Map<String, Object>> validateSwrl(@RequestBody Map<String, Object> body) {
        String swrlRule = (String) body.get("swrlRule");
        String ontologyId = (String) body.get("ontologyId");
        @SuppressWarnings("unchecked")
        List<String> swrlRules = body.get("swrlRules") instanceof List
                ? (List<String>) body.get("swrlRules") : null;

        // 归一化：单条 swrlRule 里若含多行（多条规则，典型 if-else 拆分产物），
        // 同样拆分为规则列表，复用下方批量校验 + 跨规则冲突检测逻辑。
        if (swrlRules == null || swrlRules.isEmpty()) {
            swrlRules = splitSwrlRules(swrlRule == null ? "" : swrlRule);
            if (swrlRules.isEmpty() && swrlRule != null && !swrlRule.isBlank()) {
                swrlRules = new ArrayList<>();
                swrlRules.add(swrlRule.trim());
            }
        }

        SwrlSyntaxValidator validator = new SwrlSyntaxValidator();

        // 如果指定了本体 ID，从 DB 加载词汇表用于存在性校验
        KnownVocabulary kv = loadKnownVocabulary(ontologyId);
        Set<String> knownClasses = kv != null ? kv.classes : null;
        Set<String> knownProperties = kv != null ? kv.properties : null;

        Map<String, Object> response = new LinkedHashMap<>();
        if (swrlRules != null && swrlRules.size() > 1) {
            // 批量校验：逐条语法校验 + 跨规则语义冲突检测
            boolean allValid = true;
            List<Map<String, Object>> errors = new ArrayList<>();
            List<Map<String, Object>> warnings = new ArrayList<>();
            for (int i = 0; i < swrlRules.size(); i++) {
                SwrlSyntaxValidator.ValidationResult r = validator.validate(swrlRules.get(i), knownClasses, knownProperties);
                if (!r.isValid()) allValid = false;
                for (SwrlSyntaxValidator.Issue e : r.getErrors()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("ruleIndex", i + 1);
                    m.put("type", e.getType()); m.put("message", e.getMessage()); m.put("position", e.getPosition());
                    errors.add(m);
                }
                for (SwrlSyntaxValidator.Issue w : r.getWarnings()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("ruleIndex", i + 1);
                    m.put("type", w.getType()); m.put("message", w.getMessage()); m.put("position", w.getPosition());
                    warnings.add(m);
                }
                if (kv != null) {
                    List<String> de = new ArrayList<>();
                    List<String> dw = new ArrayList<>();
                    checkRuleDomainConsistency(r.getParsed(), kv.propertyDomains, kv.classParents, de, dw);
                    de.addAll(dw);
                    for (String msg : de) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("ruleIndex", i + 1);
                        m.put("type", "WARNING"); m.put("message", msg); m.put("position", null);
                        warnings.add(m);
                    }
                }
            }
            List<String> conflicts = SwrlSyntaxValidator.detectCrossRuleConflicts(swrlRules,
                    kv != null ? kv.multiValuedProperties : null);
            response.put("valid", allValid && conflicts.isEmpty());
            response.put("errors", errors);
            response.put("warnings", warnings);
            response.put("conflicts", conflicts);
            return Result.success(response);
        }

        // 单条路径：swrlRule 为空但 swrlRules 恰好一条时（如仅传单元素数组），回退到该条
        String effectiveSwrl = (swrlRule == null || swrlRule.isBlank()) && swrlRules != null && swrlRules.size() == 1
                ? swrlRules.get(0) : swrlRule;
        SwrlSyntaxValidator.ValidationResult result = validator.validate(effectiveSwrl, knownClasses, knownProperties);

        response.put("valid", result.isValid());
        response.put("errors", result.getErrors().stream().map(e -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", e.getType()); m.put("message", e.getMessage()); m.put("position", e.getPosition());
            return m;
        }).collect(Collectors.toList()));
        response.put("warnings", result.getWarnings().stream().map(w -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", w.getType()); m.put("message", w.getMessage()); m.put("position", w.getPosition());
            return m;
        }).collect(Collectors.toList()));
        if (kv != null) {
            List<String> de = new ArrayList<>();
            List<String> dw = new ArrayList<>();
            checkRuleDomainConsistency(result.getParsed(), kv.propertyDomains, kv.classParents, de, dw);
            de.addAll(dw);
            if (!de.isEmpty()) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> warnings = (List<Map<String, Object>>) response.get("warnings");
                for (String msg : de) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("type", "WARNING"); m.put("message", msg); m.put("position", null);
                    warnings.add(m);
                }
            }
        }
        response.put("parsedAtoms", result.getParsed());
        response.put("variables", result.getVariables());

        return Result.success(response);
    }

    @PostMapping("/test-swrl")
    @Operation(summary = "测试 SWRL 表达式（无需保存）",
               description = "在隔离的 Jena 内存模型中执行单条 SWRL 规则，返回推断出的新三元组")
    public Result<Map<String, Object>> testAdHocSwrl(@RequestBody Map<String, Object> body) {
        String swrlRule = (String) body.get("swrlRule");
        String ontologyId = (String) body.get("ontologyId");

        if (swrlRule == null || swrlRule.isBlank()) {
            return Result.error("SWRL 表达式不能为空");
        }
        if (ontologyId == null || ontologyId.isBlank()) {
            return Result.error("必须指定本体 ID");
        }

        long startTime = System.currentTimeMillis();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dataSource", "本体模型（TBox）");

        try {
            Ontology ontology = ontologyService.findById(ontologyId);
            Model baseModel = ModelFactory.createDefaultModel();

            // 可选：指定实例 ID 时在「实例图」上测试，而不是只在本体 TBox 上测试。
            // 已实例化本体的规则通常针对实例数据，只测 TBox 会恒为 0 推断，误导用户。
            String instanceId = str(body.get("instanceId"));
            boolean loadedFromInstance = false;
            if (!instanceId.isBlank()) {
                OntologyInstance target = instanceRepository.findById(instanceId).orElse(null);
                if (target == null) {
                    result.put("success", false);
                    result.put("error", "实例不存在: " + instanceId);
                    result.put("executionTimeMs", System.currentTimeMillis() - startTime);
                    return Result.success(result);
                }
                String instanceTenantId = target.getTenantId();
                String graphUri = target.getGraphUri();
                org.apache.jena.query.Dataset ds = reasoningService.getDataset(instanceTenantId);
                if (ds == null || !reasoningService.hasModel(instanceTenantId, graphUri)) {
                    result.put("success", false);
                    result.put("error", "实例图未加载到 TDB2: " + graphUri);
                    result.put("executionTimeMs", System.currentTimeMillis() - startTime);
                    return Result.success(result);
                }
                ds.begin(org.apache.jena.query.ReadWrite.READ);
                try {
                    Model graph = ds.getNamedModel(graphUri);
                    long size = graph.size();
                    if (size > MAX_SWRL_TEST_TRIPLES) {
                        result.put("success", false);
                        result.put("error", "实例图过大（" + size + " 条三元组），在线测试会占用大量内存；"
                                + "请保存后点「测试规则并结果写入TDB2」查看推断结果");
                        result.put("executionTimeMs", System.currentTimeMillis() - startTime);
                        return Result.success(result);
                    }
                    baseModel.add(graph);
                    loadedFromInstance = true;
                    result.put("dataSource", "实例图：" + (target.getName() != null && !target.getName().isBlank()
                            ? target.getName() : graphUri));
                } finally {
                    ds.end();
                }
                // TDB2 不保存 prefix 映射：从本体 TTL 补回命名空间，保证规则里的 :LocalName 能解析
                applyOntologyPrefixes(baseModel, ontology);
            }

            // 优先从磁盘 TTL 加载，失败则回退到 TDB2（与流水线共用同一数据源）
            boolean loadedFromTdb2 = false;
            if (!loadedFromInstance && ontology.getTtlPath() != null && Files.exists(Paths.get(ontology.getTtlPath()))) {
                String rawTtl = Files.readString(Paths.get(ontology.getTtlPath()), StandardCharsets.UTF_8);
                try {
                    String ttl = com.ontomind.common.util.TtlSyntaxFixer.fixAll(rawTtl);
                    baseModel.read(new StringReader(ttl), null, "TTL");
                } catch (Exception diskEx) {
                    // 磁盘 TTL 解析失败，回退到 TDB2（流水线的数据源）
                    try {
                        org.apache.jena.query.Dataset ds = reasoningService.getDataset(ontology.getTenantId());
                        if (ds != null) {
                            ds.begin(org.apache.jena.query.ReadWrite.READ);
                            try {
                                Model tdb2Model = ds.getNamedModel(ontologyId);
                                if (tdb2Model != null && !tdb2Model.isEmpty()) {
                                    baseModel = ModelFactory.createDefaultModel();
                                    baseModel.add(tdb2Model);
                                    loadedFromTdb2 = true;
                                }
                            } finally {
                                ds.end();
                            }
                        }
                    } catch (Exception tdb2Ex) {
                        // TDB2 也失败，报告原始磁盘错误
                        String msg = diskEx.getMessage();
                        result.put("success", false);
                        result.put("error", "TTL 文件解析失败: " + (msg != null ? msg.substring(0, Math.min(200, msg.length())) : "未知错误"));
                        result.put("executionTimeMs", System.currentTimeMillis() - startTime);
                        return Result.success(result);
                    }
                }
            } else if (!loadedFromInstance && reasoningService.getDataset(ontology.getTenantId()) != null) {
                // 无磁盘 TTL 文件，直接从 TDB2 加载
                org.apache.jena.query.Dataset ds = reasoningService.getDataset(ontology.getTenantId());
                ds.begin(org.apache.jena.query.ReadWrite.READ);
                try {
                    Model tdb2Model = ds.getNamedModel(ontologyId);
                    if (tdb2Model != null && !tdb2Model.isEmpty()) {
                        baseModel.add(tdb2Model);
                        loadedFromTdb2 = true;
                    }
                } finally {
                    ds.end();
                }
            }

            long inputTriples = baseModel.size();

            // 从 TTL 模型中提取默认命名空间，解析 SWRL 中的简称
            String defaultNs = baseModel.getNsPrefixURI("");
            String resolvedSwrl = swrlRule.trim();

            if (defaultNs != null && !defaultNs.isEmpty()) {
                // 1) 将 :ClassName 替换为完整 IRI
                //    使用 (?<!\w) 防止匹配 swrlb:name 或 prefix:name 中的 :name 部分
                resolvedSwrl = resolvedSwrl.replaceAll("(?<!\\w):(\\w[\\w-]*)", defaultNs + "$1");
            }

            // 2) 对 TTL 中已定义的 IRI 短名（裸名，无前缀），也用完整 IRI 替换
            //    收集 TTL 模型中所有的本地名 → 完整 IRI 映射
            java.util.Map<String, String> localNameMap = new java.util.HashMap<>();
            baseModel.listSubjects().forEachRemaining(r -> {
                if (r.isURIResource()) {
                    String uri = r.getURI();
                    String local = uri.contains("#") ? uri.substring(uri.lastIndexOf('#') + 1)
                            : uri.substring(uri.lastIndexOf('/') + 1);
                    if (!local.isEmpty()) localNameMap.put(local, uri);
                }
            });
            // 将 SWRL 中的裸名替换为完整 IRI（仅替换已知的 TTL 定义名，避免误伤 builtin）
            // 先收集需要移除的 key（与 swrlb: 内置函数同名的），防止把 swrlb:multiply(...)
            // 中的 multiply 替换为完整 IRI 导致 swrlbhttp://... 这种非法前缀
            java.util.Set<String> builtinNames = new java.util.HashSet<>();
            for (String local : localNameMap.keySet()) {
                if (resolvedSwrl.contains("swrlb:" + local + "(") || resolvedSwrl.contains("swrlx:" + local + "(")) {
                    builtinNames.add(local);
                }
            }
            builtinNames.forEach(localNameMap::remove);
            for (java.util.Map.Entry<String, String> e : localNameMap.entrySet()) {
                String local = e.getKey();
                String fullUri = e.getValue();
                // 使用边界匹配，只替换完整的标识符（排除前缀名后的 : 如 swrlb:name、:name）
                resolvedSwrl = resolvedSwrl.replaceAll(
                        "(?<![\\w<>/:])" + java.util.regex.Pattern.quote(local) + "(?=\\()",
                        fullUri);
            }

            // 兜底检查：如果命名空间解析意外破坏了 swrlb: 内置函数（如 swrlb:equal 被
            // 替换为 swrlbhttp://...equal），回退到原始 SWRL 表达式（不解析命名空间）
            if (resolvedSwrl.contains("swrlbhttp://") || resolvedSwrl.contains("swrlbhttp;//")) {
                resolvedSwrl = swrlRule.trim();
            }

            // 将 SWRL 表面语法转换为 Jena Rule 语法
            // SWRL: ClassName(?x) ^ prop(?x, ?y) ^ swrlb:gt(?y, 10) -> Target(?x)
            // Jena: [rule: (?x rdf:type ns:ClassName) (?x ns:prop ?y) greaterThan(?y, 10) -> (?x rdf:type ns:Target)]
            String jenaRuleStr = convertSwrlToJenaRule(resolvedSwrl, defaultNs);
            if (jenaRuleStr == null) {
                result.put("success", false);
                result.put("error", "SWRL 语法无法转换为 Jena Rule，请检查 SWRL 表达式格式");
                result.put("executionTimeMs", System.currentTimeMillis() - startTime);
                return Result.success(result);
            }

            List<Rule> jenaRules;
            try {
                jenaRules = Rule.parseRules(jenaRuleStr);
            } catch (Exception e) {
                result.put("success", false);
                result.put("error", "SWRL 语法无法解析为 Jena Rule: " + e.getMessage());
                result.put("executionTimeMs", System.currentTimeMillis() - startTime);
                return Result.success(result);
            }

            Reasoner reasoner = new GenericRuleReasoner(jenaRules);
            InfModel infModel = ModelFactory.createInfModel(reasoner, baseModel);
            infModel.prepare();

            Model inferredModel = infModel.getDeductionsModel();
            long inferredCount = inferredModel.size();

            List<Map<String, String>> inferredTriples = new ArrayList<>();
            StmtIterator iter = inferredModel.listStatements();
            int maxShow = 200;
            int count = 0;
            while (iter.hasNext() && count < maxShow) {
                Statement stmt = iter.nextStatement();
                Map<String, String> triple = new LinkedHashMap<>();
                triple.put("subject", str(stmt.getSubject()));
                triple.put("predicate", str(stmt.getPredicate()));
                triple.put("object", str(stmt.getObject()));
                inferredTriples.add(triple);
                count++;
            }

            result.put("success", true);
            result.put("inferredTriples", inferredTriples);
            result.put("inferredCount", inferredCount);
            result.put("inputTriplesUsed", inputTriples);
            result.put("executionTimeMs", System.currentTimeMillis() - startTime);
        } catch (Exception e) {
            result.put("success", false);
            result.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            result.put("executionTimeMs", System.currentTimeMillis() - startTime);
        }

        return Result.success(result);
    }

    @PostMapping("/{id}/test")
    @Operation(summary = "测试已保存的 SWRL 规则",
               description = "根据规则 ID 加载对应的 SWRL 表达式，在隔离模型中执行推理并返回推断三元组")
    public Result<Map<String, Object>> testRule(@PathVariable String id) {
        BusinessRule rule = ruleService.findById(id);
        if (rule.getSwrlRule() == null || rule.getSwrlRule().isBlank()) {
            return Result.error("该规则没有 SWRL 表达式");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("swrlRule", rule.getSwrlRule());
        body.put("ontologyId", rule.getOntologyId());
        return testAdHocSwrl(body);
    }

    @GetMapping("/ontology/{ontologyId}/similar")
    @Operation(summary = "查找相似规则对",
               description = "扫描指定本体下所有 SWRL 规则，结构 + LLM 语义综合评分。可选 model（格式 providerId::modelId）指定语义分析 LLM")
    public Result<List<SimilarRulePair>> findSimilarRules(
            @PathVariable String ontologyId,
            @RequestParam(defaultValue = "0.6") double threshold,
            @RequestParam(required = false) String model) {
        return Result.success(ruleService.findSimilarRules(ontologyId, threshold, model));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/merge")
    @Operation(summary = "合并规则",
               description = "将两条规则合并为一条新规则，原规则状态设为已弃用")
    public Result<BusinessRule> mergeRules(@Valid @RequestBody MergeRuleRequest request) {
        return Result.success(ruleService.mergeRules(
                request.getRuleId1(), request.getRuleId2(), request.getMergedRule()));
    }

    @GetMapping("/ontology/{ontologyId}/dependency-graph")
    @Operation(summary = "获取规则依赖图",
               description = "返回指定本体下所有 SWRL 规则的依赖关系图（谓词级依赖 + FC/BC 分类 + 执行深度）")
    public Result<Map<String, Object>> getRuleDependencyGraph(@PathVariable String ontologyId) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        int fcCount = 0;
        int bcCount = 0;

        try {
            List<BusinessRule> rules = ruleService.findByOntologyId(ontologyId);
            List<BusinessRule> swrlRules = rules.stream()
                    .filter(r -> r.getType() == BusinessRule.RuleType.SWRL)
                    .collect(Collectors.toList());

            SwrlSyntaxValidator validator = new SwrlSyntaxValidator();
            Map<String, SwrlDependencyInfo> infoById = new LinkedHashMap<>();
            for (BusinessRule r : swrlRules) {
                infoById.put(r.getId(), analyzeRuleDependency(r, validator));
            }

            // 依赖边：consumer 的 body 谓词命中 producer 的 head 谓词 → 记一条 producer → consumer（执行顺序）。
            // 同 (producer, consumer) 只保留一条边，label 列出共享谓词，避免多谓词共享时边爆炸。
            for (BusinessRule consumer : swrlRules) {
                SwrlDependencyInfo c = infoById.get(consumer.getId());
                for (BusinessRule producer : swrlRules) {
                    if (consumer.getId().equals(producer.getId())) continue;
                    SwrlDependencyInfo p = infoById.get(producer.getId());
                    Set<String> shared = new LinkedHashSet<>(c.bodyPreds);
                    shared.retainAll(p.headPreds);
                    if (shared.isEmpty()) continue;
                    Map<String, Object> edge = new LinkedHashMap<>();
                    edge.put("from", producer.getId());
                    edge.put("to", consumer.getId());
                    edge.put("label", String.join(", ", shared));
                    edges.add(edge);
                }
            }

            // 执行深度：无入边=1；r 深度 = max(入边 producer 深度)+1（环按 1 处理，与 computeFcDependencyDepth 同口径）
            Map<String, Set<String>> dependsOn = new HashMap<>(); // consumer -> producers
            for (Map<String, Object> e : edges) {
                dependsOn.computeIfAbsent((String) e.get("to"), k -> new LinkedHashSet<>())
                        .add((String) e.get("from"));
            }
            Map<String, Integer> depthMemo = new HashMap<>();
            Set<String> visiting = new HashSet<>();
            Map<String, Integer> depth = new HashMap<>();
            for (BusinessRule r : swrlRules) {
                depth.put(r.getId(), dependencyDepth(r.getId(), dependsOn, depthMemo, visiting));
            }

            for (BusinessRule r : swrlRules) {
                SwrlDependencyInfo info = infoById.get(r.getId());
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("id", r.getId());
                node.put("label", (r.getName() != null && !r.getName().isBlank())
                        ? r.getName() : "规则-" + shortId(r.getId()));
                node.put("type", "SWRL");
                node.put("status", r.getStatus() != null ? r.getStatus().name() : "DRAFT");
                node.put("fcBc", info.fcBc);
                node.put("swrl", r.getSwrlRule());
                node.put("description", r.getDescription());
                node.put("depth", depth.getOrDefault(r.getId(), 1));
                if ("FC".equals(info.fcBc)) fcCount++; else bcCount++;
                nodes.add(node);
            }
        } catch (Exception e) {
            log.warn("[RuleDependencyGraph] 构建依赖图失败: {}", e.getMessage(), e);
        }

        result.put("nodes", nodes);
        result.put("edges", edges);
        result.put("fcCount", fcCount);
        result.put("bcCount", bcCount);
        return Result.success(result);
    }

    /** 单条 SWRL 规则的依赖分析结果。 */
    private static final class SwrlDependencyInfo {
        final Set<String> bodyPreds;
        final Set<String> headPreds;
        final String fcBc;

        SwrlDependencyInfo(Set<String> bodyPreds, Set<String> headPreds, String fcBc) {
            this.bodyPreds = bodyPreds;
            this.headPreds = headPreds;
            this.fcBc = fcBc;
        }
    }

    /**
     * 解析单条 SWRL 规则的 body/head 谓词（类/属性/内建函数短名）并做 FC/BC 分类。
     * 分类口径与 {@link com.ontomind.oxirs.SwrlRuleClassifier#classifySingle} 完全一致：
     * ① body 含 BC 不支持的 builtin → FC；② 自连接且无 builtin → BC；③ 其余 → FC。
     */
    private SwrlDependencyInfo analyzeRuleDependency(BusinessRule rule, SwrlSyntaxValidator validator) {
        Set<String> bodyPreds = new LinkedHashSet<>();
        Set<String> headPreds = new LinkedHashSet<>();
        boolean hasBuiltin = false;
        boolean hasBcUnsupportedBuiltin = false;
        Map<String, Set<String>> classVars = new HashMap<>();

        String swrl = rule.getSwrlRule();
        if (swrl == null || swrl.isBlank()) {
            return new SwrlDependencyInfo(bodyPreds, headPreds, "FC");
        }

        try {
            SwrlSyntaxValidator.ValidationResult vr = validator.validate(swrl, null, null);
            @SuppressWarnings("unchecked")
            List<SwrlSyntaxValidator.ParsedAtom> bodyAtoms =
                    (List<SwrlSyntaxValidator.ParsedAtom>) vr.getParsed().get("body");
            @SuppressWarnings("unchecked")
            List<SwrlSyntaxValidator.ParsedAtom> headAtoms =
                    (List<SwrlSyntaxValidator.ParsedAtom>) vr.getParsed().get("head");

            if (bodyAtoms != null) {
                for (SwrlSyntaxValidator.ParsedAtom atom : bodyAtoms) {
                    Map<String, Object> f = atom.getFields();
                    String type = atom.getType();
                    if ("CLASS".equals(type)) {
                        String cn = normalizePredicate((String) f.get("className"));
                        bodyPreds.add(cn);
                        String v = (String) f.get("variable1");
                        if (v != null) classVars.computeIfAbsent(cn, k -> new HashSet<>()).add(v);
                    } else if ("OBJECT_PROPERTY".equals(type) || "DATA_PROPERTY".equals(type)) {
                        bodyPreds.add(normalizePredicate((String) f.get("propertyName")));
                    } else if ("BUILTIN".equals(type)) {
                        hasBuiltin = true;
                        String bn = normalizePredicate((String) f.get("builtinName"));
                        bodyPreds.add(bn);
                        if (!SwrlRuleAnalyzer.BC_SUPPORTED_BUILTINS.contains(bn)) {
                            hasBcUnsupportedBuiltin = true;
                        }
                    }
                }
            }
            if (headAtoms != null) {
                for (SwrlSyntaxValidator.ParsedAtom atom : headAtoms) {
                    Map<String, Object> f = atom.getFields();
                    String type = atom.getType();
                    if ("CLASS".equals(type)) {
                        headPreds.add(normalizePredicate((String) f.get("className")));
                    } else if ("OBJECT_PROPERTY".equals(type) || "DATA_PROPERTY".equals(type)) {
                        headPreds.add(normalizePredicate((String) f.get("propertyName")));
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[RuleDependencyGraph] 解析规则 {} 失败: {}", rule.getName(), e.getMessage());
        }

        boolean selfJoin = classVars.values().stream().anyMatch(s -> s.size() >= 2);
        String fcBc;
        if (hasBcUnsupportedBuiltin) {
            fcBc = "FC";
        } else if (selfJoin && !hasBuiltin) {
            fcBc = "BC";
        } else {
            fcBc = "FC";
        }
        return new SwrlDependencyInfo(bodyPreds, headPreds, fcBc);
    }

    /** 把谓词 token 归一化为短名（:hasScore / ns:hasScore / swrlb:greaterThan → hasScore / greaterThan）。 */
    private String normalizePredicate(String token) {
        if (token == null) return "";
        int cut = Math.max(token.lastIndexOf('#'), Math.max(token.lastIndexOf('/'), token.lastIndexOf(':')));
        return (cut >= 0 && cut < token.length() - 1) ? token.substring(cut + 1) : token;
    }

    /** 规则 id 截短用于兜底 label。 */
    private String shortId(String id) {
        return (id == null || id.length() <= 8) ? (id == null ? "?" : id) : id.substring(0, 8);
    }

    /** DFS 求规则执行深度（环按 1 处理，避免互相依赖无限递归）。 */
    private int dependencyDepth(String ruleId, Map<String, Set<String>> dependsOn,
                                Map<String, Integer> memo, Set<String> visiting) {
        if (memo.containsKey(ruleId)) return memo.get(ruleId);
        if (visiting.contains(ruleId)) return 1;
        visiting.add(ruleId);
        int d = 1;
        for (String prod : dependsOn.getOrDefault(ruleId, Collections.emptySet())) {
            d = Math.max(d, 1 + dependencyDepth(prod, dependsOn, memo, visiting));
        }
        visiting.remove(ruleId);
        memo.put(ruleId, d);
        return d;
    }

    /**
     * 将 SWRL 表面语法转换为 Jena Rule 语法
     * SWRL:  ClassName(?x) ^ prop(?x, ?y) ^ swrlb:gt(?y, 10) -> Target(?x)
     * Jena:  [rule: (?x rdf:type ns:ClassName) (?x ns:prop ?y) greaterThan(?y, 10) -> (?x rdf:type ns:Target)]
     */
    /**
     * 从本体 TTL 文件读取 prefix 映射并写入测试模型。
     * <p>TDB2 不持久化 prefix 映射，直接读命名图得到的 Model 没有默认命名空间，
     * 规则里的 {@code :LocalName} 会解析到错误命名空间。</p>
     */
    private void applyOntologyPrefixes(Model target, Ontology ontology) {
        try {
            if (ontology.getTtlPath() == null || !Files.exists(Paths.get(ontology.getTtlPath()))) return;
            String raw = Files.readString(Paths.get(ontology.getTtlPath()), StandardCharsets.UTF_8);
            Model prefixModel = ModelFactory.createDefaultModel();
            prefixModel.read(new StringReader(com.ontomind.common.util.TtlSyntaxFixer.fixAll(raw)), null, "TTL");
            if (!prefixModel.getNsPrefixMap().isEmpty()) {
                target.setNsPrefixes(prefixModel.getNsPrefixMap());
            }
        } catch (Exception e) {
            log.debug("读取本体前缀失败(忽略): {}", e.getMessage());
        }
    }

    private String convertSwrlToJenaRule(String swrl, String defaultNs) {
        if (swrl == null || (!swrl.contains("->") && !swrl.contains("→") && !swrl.contains("=>"))) return null;
        String ns = (defaultNs != null && !defaultNs.isEmpty()) ? defaultNs : "http://ontomind.org/ns#";

        // 支持多条规则（每条一行、每条恰好一个箭头，典型 if-else 拆分产物）：
        // 逐条转换为 Jena 规则块后拼接为多规则字符串，避免多行输入被 split("->") 切成 3 段而报错。
        List<String> singleRules = splitSwrlRules(swrl);
        if (singleRules.isEmpty()) {
            singleRules = new ArrayList<>();
            singleRules.add(swrl.trim());
        }

        List<String> blocks = new ArrayList<>();
        try {
            for (String single : singleRules) {
                String[] parts = single.split("->|→|=>");
                if (parts.length != 2) return null; // 单条内部仍含多个箭头，无法判定 body/head
                String bodyStr = parts[0].trim();
                String headStr = parts[1].trim();

                List<String> jenaBody = new ArrayList<>();
                List<String> jenaHead = new ArrayList<>();

                // 解析 SWRL body
                parseSwrlAtoms(bodyStr, ns, jenaBody);

                // 解析 SWRL head
                parseSwrlAtoms(headStr, ns, jenaHead);

                if (jenaBody.isEmpty() || jenaHead.isEmpty()) return null;

                blocks.add("[testRule" + (blocks.size() + 1) + ": "
                        + String.join(" ", jenaBody) + " -> " + String.join(" ", jenaHead) + "]");
            }
        } catch (Exception e) {
            return null;
        }

        if (blocks.isEmpty()) return null;
        return String.join(" ", blocks);
    }

    /**
     * 解析 SWRL atom 字符串为 Jena rule clause
     */
    private void parseSwrlAtoms(String atomsStr, String ns, List<String> jenaClauses) {
        // 按 ^ 分割（小心括号嵌套）
        List<String> atoms = splitSwrlAtoms(atomsStr);
        for (String atom : atoms) {
            atom = atom.trim();
            if (atom.isEmpty()) continue;

            // 1) BuiltinAtom: swrlb:name(args...) → name(args...)（必须最先判：单参内置如 swrlb:count(?n)、
            //    swrlb:bound(?x) 会被下方 ClassAtom 宽泛正则误当成类 swrlb:count，产生未识别 qname 前缀报错）
            java.util.regex.Matcher builtinMatch = java.util.regex.Pattern.compile(
                    "^(?:swrlb|swrlx):(\\w+)\\((.+)\\)$").matcher(atom);
            if (builtinMatch.matches()) {
                String builtin = builtinMatch.group(1);
                String args = builtinMatch.group(2).trim();
                jenaClauses.add(builtin + "(" + args + ")");
                continue;
            }

            // 2) ClassAtom: ClassName(?var) → (?var rdf:type ns:ClassName)
            java.util.regex.Matcher classMatch = java.util.regex.Pattern.compile(
                    "^([\\w:][\\w.:/#-]*)\\(\\s*\\?(\\w[\\w-]*)\\s*\\)$").matcher(atom);
            if (classMatch.matches()) {
                String cls = resolveName(classMatch.group(1), ns);
                String var = classMatch.group(2);
                jenaClauses.add("(?" + var + " rdf:type " + cls + ")");
                continue;
            }

            // 3) PropertyAtom: propName(?v1, ?v2) 或 propName(?v1, "literal") 或 propName(?v1, 123)
            java.util.regex.Matcher propMatch = java.util.regex.Pattern.compile(
                    "^([\\w:][\\w.:/#-]*)\\(\\s*\\?(\\w[\\w-]*)\\s*,\\s*(.+)\\s*\\)$").matcher(atom);
            if (propMatch.matches()) {
                String prop = resolveName(propMatch.group(1), ns);
                String var1 = propMatch.group(2);
                String var2 = propMatch.group(3).trim();
                // 去引号
                if (var2.startsWith("\"") && var2.endsWith("\"")) {
                    var2 = var2.substring(1, var2.length() - 1);
                }
                if (var2.startsWith("?")) {
                    jenaClauses.add("(?" + var1 + " " + prop + " ?" + var2.substring(1) + ")");
                } else {
                    // 字面量值
                    boolean isNumeric = var2.matches("^-?\\d+(\\.\\d+)?$");
                    if (isNumeric) {
                        jenaClauses.add("(?" + var1 + " " + prop + " " + var2 + ")");
                    } else {
                        jenaClauses.add("(?" + var1 + " " + prop + " '" + var2 + "')");
                    }
                }
                continue;
            }

            // 4) SameAs/DifferentFrom
            if (atom.startsWith("SameAs(") || atom.startsWith("DifferentFrom(")) {
                jenaClauses.add(atom); // Jena 内置支持
                continue;
            }
        }
    }

    /** 按 ^ 或 ∧ 分割 atom（处理括号嵌套） */
    private List<String> splitSwrlAtoms(String part) {
        List<String> atoms = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if ((c == '^' || c == '∧') && depth == 0) {
                String atom = current.toString().trim();
                if (!atom.isEmpty()) atoms.add(atom);
                current = new StringBuilder();
                continue;
            }
            current.append(c);
        }
        String last = current.toString().trim();
        if (!last.isEmpty()) atoms.add(last);
        return atoms;
    }

    /** 解析名称：如果已经是完整 URI 则保持，否则拼接命名空间 */
    private String resolveName(String name, String ns) {
        if (name.startsWith("http://") || name.startsWith("https://")) return "<" + name + ">";
        // 如果带冒号前缀，保留原样（Jena 能解析已知前缀）
        if (name.contains(":")) return name;
        // 裸名 → 完整 URI
        return "<" + ns + name + ">";
    }

    /** 从 TTL 错误信息中提取行号，返回对应行及前后行内容（用于错误诊断） */
    private String extractTtlLine(String ttl, String errorMsg) {
        if (ttl == null || errorMsg == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[line:\\s*(\\d+)").matcher(errorMsg);
        if (m.find()) {
            try {
                int lineNum = Integer.parseInt(m.group(1));
                String[] lines = ttl.split("\n", -1);
                if (lineNum > 0 && lineNum <= lines.length) {
                    StringBuilder ctx = new StringBuilder();
                    if (lineNum > 1) {
                        String prev = lines[lineNum - 2].trim();
                        ctx.append("L").append(lineNum - 1).append(": ")
                           .append(prev.length() > 80 ? prev.substring(0, 80) + "..." : prev)
                           .append("\n");
                    }
                    String curr = lines[lineNum - 1].trim();
                    ctx.append(">>> L").append(lineNum).append(": ")
                       .append(curr.length() > 80 ? curr.substring(0, 80) + "..." : curr);
                    if (lineNum < lines.length) {
                        String next = lines[lineNum].trim();
                        ctx.append("\nL").append(lineNum + 1).append(": ")
                           .append(next.length() > 80 ? next.substring(0, 80) + "..." : next);
                    }
                    return ctx.toString();
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private String str(org.apache.jena.rdf.model.RDFNode node) {
        if (node.isURIResource()) return node.asResource().getURI();
        if (node.isLiteral()) {
            org.apache.jena.rdf.model.Literal lit = node.asLiteral();
            return lit.getLexicalForm();
        }
        return node.toString();
    }

    private String getShortName(String iri, String fallback) {
        if (iri != null && iri.contains("#")) return iri.substring(iri.lastIndexOf('#') + 1);
        if (iri != null && iri.contains("/")) return iri.substring(iri.lastIndexOf('/') + 1);
        return fallback != null ? fallback : (iri != null ? iri : "");
    }

    /**
     * SWRL atom 用本地名：支持 {@code <:Name>} / {@code :Name} / 完整 URI，一律取英文本地名。
     * <p>不能用 {@link #getShortName(String, String)}——{@code :Name} 没有 # / 时会回退到中文 label，
     * 导致英文 atom 被误判为“本体中不存在”。</p>
     */
    private static String swrlLocalName(String iri) {
        if (iri == null || iri.isBlank()) return "";
        String name = iri.trim();
        if (name.startsWith("<") && name.endsWith(">")) {
            name = name.substring(1, name.length() - 1).trim();
        }
        if (name.contains("#") || name.contains("/")) {
            int idx = Math.max(name.lastIndexOf('#'), name.lastIndexOf('/'));
            name = name.substring(idx + 1);
        }
        if (name.startsWith(":")) name = name.substring(1);
        return name;
    }

    /** 本体词汇表（类/对象属性/数据属性短名），用于 SWRL 存在性校验。 */
    private static final class KnownVocabulary {
        final Set<String> classes;
        final Set<String> objectProperties;
        final Set<String> dataProperties;
        final Set<String> properties;  // 合并集合（向后兼容 validateSwrl 的扁平校验）
        final Set<String> multiValuedProperties;  // 多值数据属性短名（isMultiValued=true）
        final Map<String, Set<String>> propertyDomains;  // 属性短名 → 声明的 domain 类短名集合
        final Map<String, String> classParents;          // 类短名 → 父类短名

        KnownVocabulary(Set<String> classes, Set<String> objectProperties, Set<String> dataProperties,
                        Set<String> multiValuedProperties,
                        Map<String, Set<String>> propertyDomains, Map<String, String> classParents) {
            this.classes = classes;
            this.objectProperties = objectProperties;
            this.dataProperties = dataProperties;
            this.properties = new HashSet<>();
            this.properties.addAll(objectProperties);
            this.properties.addAll(dataProperties);
            this.multiValuedProperties = multiValuedProperties != null ? multiValuedProperties : new HashSet<>();
            this.propertyDomains = propertyDomains != null ? propertyDomains : new HashMap<>();
            this.classParents = classParents != null ? classParents : new HashMap<>();
        }
    }

    private static void addDomain(Map<String, Set<String>> domains, String prop, String cls) {
        if (prop == null || prop.isBlank() || cls == null || cls.isBlank()) return;
        domains.computeIfAbsent(prop, k -> new LinkedHashSet<>()).add(cls);
    }

    /** 从 DB 加载本体的类/对象属性/数据属性短名；加载失败返回 null（调用方跳过存在性校验）。 */
    private KnownVocabulary loadKnownVocabulary(String ontologyId) {
        if (ontologyId == null || ontologyId.isBlank()) return null;
        try {
            Set<String> classes = new HashSet<>();
            Set<String> objectProperties = new HashSet<>();
            Set<String> dataProperties = new HashSet<>();
            Set<String> multiValuedProperties = new HashSet<>();
            Map<String, Set<String>> propertyDomains = new HashMap<>();
            Map<String, String> classParents = new HashMap<>();

            List<ObjectType> objectTypes = ontologyService.findObjectTypes(ontologyId);
            for (ObjectType ot : objectTypes) {
                String shortName = swrlLocalName(ot.getIri());
                if (!shortName.isBlank()) {
                    classes.add(shortName);
                    String parent = swrlLocalName(ot.getParentIri());
                    if (!parent.isBlank() && !parent.equals(shortName)) classParents.put(shortName, parent);
                }

                // 从 propertiesJson 提取数据属性
                if (ot.getPropertiesJson() != null && !ot.getPropertiesJson().isBlank()) {
                    try {
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> props = objectMapper.readValue(ot.getPropertiesJson(), List.class);
                        if (props != null) {
                            for (Map<String, Object> p : props) {
                                String propIri = (String) p.get("iri");
                                if (propIri != null) {
                                    String propName = swrlLocalName(propIri);
                                    if (!propName.isBlank()) {
                                        dataProperties.add(propName);
                                        // 条目自带 domain 优先（ObjectType 兜底挂载可能把属性挂到无关类）；
                                        // 无 domain 字段时以所属 ObjectType 类为准
                                        String entryDomain = swrlLocalName(str(p.get("domain")));
                                        addDomain(propertyDomains, propName,
                                                !entryDomain.isBlank() ? entryDomain : shortName);
                                        // 多值属性：isMultiValued=true → 冲突检测跳过
                                        if ("true".equalsIgnoreCase(str(p.get("isMultiValued")))) {
                                            multiValuedProperties.add(propName);
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }

            List<LinkType> linkTypes = ontologyService.findLinkTypes(ontologyId);
            for (LinkType lt : linkTypes) {
                String shortName = swrlLocalName(lt.getIri());
                if (!shortName.isBlank()) {
                    objectProperties.add(shortName);
                    addDomain(propertyDomains, shortName, swrlLocalName(lt.getSourceType()));
                }
            }
            return new KnownVocabulary(classes, objectProperties, dataProperties, multiValuedProperties,
                    propertyDomains, classParents);
        } catch (Exception e) {
            // 词汇表加载失败不影响校验
            return null;
        }
    }

    // ==================== AI 生成/解释 SWRL（去 Agent 服务化：直连 LLM） ====================

    @PostMapping("/generate-swrl")
    @Operation(summary = "AI 生成 SWRL 规则", description = "根据自然语言描述和本体词汇表，使用 LLM 生成 SWRL 规则表达式（去 Agent 服务化，直连 LLM）。若描述含 if-else（否则）语义，会生成多条规则，每条一行，由 swrls 字段返回")
    public Map<String, Object> generateSwrl(@RequestBody Map<String, Object> body) {
        String description = str(body.get("description")).trim();
        if (description.isEmpty()) {
            throw new BusinessException(400, "description 不能为空");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> vocabulary = body.get("vocabulary") instanceof Map
                ? (Map<String, Object>) body.get("vocabulary") : new HashMap<>();
        String providerId = str(body.get("providerId"));
        String modelId = str(body.get("modelId"));
        // 可选：传入本体 ID 时用 DB 词汇表做严格存在性校验（词汇表比前端拼的更全）
        String ontologyId = str(body.get("ontologyId"));

        String vocabText = buildSwrlVocabText(vocabulary);
        String prompt = "你是一个 SWRL 规则专家。根据用户的自然语言描述和下面的本体模型定义，生成 SWRL 规则表达式。\n\n"
                + vocabText + "\n用户描述: " + description + "\n\n"
                + "生成 SWRL 规则要求:\n"
                + "1. **必须使用 TTL 中 <:name> 格式的 IRI 名称**，把你看到的 <:名称> 去掉尖括号作为 Atom 名称\n"
                + "   例如 TTL 有 `<:IS_PARK_NEW_SETTLE_IN>` → SWRL 中写 `IS_PARK_NEW_SETTLE_IN(?x, ?v)`\n"
                + "   例如 TTL 有 `<:landAuctionPointsTo>` → SWRL 中写 `landAuctionPointsTo(?x, ?y)`\n"
                + "2. **严禁使用任何中文作为属性名或类名**，TTL 中中文只出现在 rdfs:label 中，那不是 IRI 名称\n"
                + "3. 格式: BodyAtom1 ^ BodyAtom2 ^ ... -> HeadAtom1 ^ HeadAtom2\n"
                + "4. 内置函数: swrlb:greaterThan, swrlb:lessThan, swrlb:greaterThanOrEqual, swrlb:lessThanOrEqual, swrlb:equal, swrlb:notEqual, swrlb:multiply, swrlb:divide 等\n"
                + "4b. 日期时间运算（swrlx: 前缀，结果可绑定到新变量）: swrlx:dateAdd(?date, n, \"unit\", ?result)（n 负=向前，unit=seconds/minutes/hours/days/weeks/months/years，下一天=swrlx:dateAdd(?d,1,\"days\",?next)、前一天=swrlx:dateAdd(?d,-1,\"days\",?prev)）；swrlx:dateDiff(?d1,?d2,?sec)；swrlx:now(?now)；swrlx:date(?y,?m,?d,?r)/swrlx:time(?h,?m,?s,?r)；swrlx:year/month/day/hour/minute/second(?date,?v)。兼容 xsd:date 与 xsd:dateTime\n"
                + "5. 数字不要加引号，字符串加双引号\n"
                + "6. 直接输出 SWRL 表达式，不要包含任何解释或 markdown 标记\n"
                + "7. **SWRL 无法表达否定 / else（否则）语义**：当描述包含 if-else（如果…则…否则…）时，必须拆成多条独立规则，每条规则独占一行（用换行分隔），每条恰好包含一个 '->' 箭头\n"
                + "8. **否则分支必须用互补比较符，禁止区间重叠**：if 用 greaterThan(?x, N)，else 就用 lessThanOrEqual(?x, N)；if 用 lessThan(?x, N)，else 就用 greaterThanOrEqual(?x, N)。绝不要用 lessThan(?x, N+1) 或 greaterThan(?x, N-1) 这种相邻值近似，否则两条规则会重叠、同一实例同时命中并写入冲突结论\n"
                + "9. **对象属性 vs 数据属性，必须逐字使用清单里的名字，禁止编造**：\n"
                + "   - 对象属性是「个体 ↔ 个体」的二元关系，形如 `P(?x, ?y)`（?y 是另一个个体/变量），只能用上面【对象属性清单】里的名字，例如 `owns(?u, ?r)`、`hasBranch(?b, ?x)`；严禁编造 hasXxx/relatesTo/belongsTo 这类清单里没有的关系名\n"
                + "   - 数据属性是「个体 → 字面量」的关系，形如 `P(?x, \"值\")` 或 `P(?x, ?v)`（?v 最终绑定数值/字符串），只能用【数据属性】清单里的名字\n"
                + "   - 一个名字是对象属性还是数据属性，以清单标注为准，不要凭语义猜\n"
                + "9b. **多值数据属性（清单里标注「多值」的数据属性）**：允许同一实例写出多个不同的值，推理写回会保留全部值。三种写法：① 一条规则 head 多个原子 `P(?x, \"甲\") ^ P(?x, \"乙\")`；② head 用 body 里绑定多个值的变量 `P(?x, ?v)`；③ 多条规则写不同常量。多值属性的各值必须互不相同（RDF 集合语义，完全相同三元组会去重）。单值属性（未标注多值）仍只能写一个结论值，多条规则写同一属性时各值必须不同。\n"
                + "9c. **关联两个类优先用数据属性 join，慎用对象属性链**：当两个类（如 台区→用户）既能用对象属性链 `hasTopology(?ta,?topo) ^ topologyRelatesToUser(?topo,?u)` 关联、又能用「同一字段值相等」的数据属性 join `transformerAreaCode(?ta,?code) ^ transformerAreaCode(?u,?code)` 关联时，**优先用数据属性 join**。原因：对象属性链在宽表实例化时经常没建出来（0 三元组），会让规则永远 0 命中；数据属性 join 更可靠。只有当对象属性是清单里明确、且描述语义确实需要拓扑/档案这类显式关系时才用对象属性链。\n"
                + "9d. **Head 主语变量必须在 Body 里有 ClassAtom**：如 `-> inputPower(?loss, ?v)` 的 `?loss` 必须在 body 里出现 `TransformerAreaDailyLineLoss(?loss)`；只通过对象属性引入（如 `hasDailyLineLoss(?area, ?loss)`）不算。通过对象属性引入的用该属性 range 类补，通过数据属性引入的用该属性 domain 类补。缺 ClassAtom 会导致规则命中但写回时找不到目标类，结果写不进图。\n"
                + "9e. **属性 domain 约束（body/head 都必须检查）**：属性原子 `prop(?x, ...)` 的主语变量 `?x` 在 body 中的 ClassAtom 类必须落在该属性声明的 domain 集合内（清单里属性列在哪个「类:」下，即该类的 domain；对象属性同时看 domain→range）。body 不匹配时先通过对象属性关联到 domain 类，禁止对不匹配的类直接用该属性（永不命中）。head 结论属性必须是清单中已有属性；复用跨类结论属性（如 `ruleConclusion`）时 body 仍必须用 ClassAtom 显式声明结论主语类（后端会把该主语类并入属性 union domain）。\n"
                + "10. **聚合函数（COUNT/SUM/AVG/MEAN/MIN/MAX，集合聚合）**：当描述需要「计数/求和/平均/最值」时，聚合 builtin 写在 body 里（须带 swrlb: 前缀），结果变量（第一个参数）必须等于 head 的 object，按 head 的主语分组：\n"
                + "   - 计数:  swrlb:count(?n) -> hasCount(?x, ?n)（按 ?x 分组计数）；全局计数时 head 主语用常量，如 swrlb:count(?n) -> hasTotalCount(?n)\n"
                + "   - 求和:  swrlb:sum(?total, ?score) -> hasTotalScore(?x, ?total)（按 ?x 分组对 ?score 求和）\n"
                + "   - 平均:  swrlb:avg(?avg, ?score) / swrlb:mean(?m, ?score)\n"
                + "   - 最值:  swrlb:min(?mn, ?score) / swrlb:max(?mx, ?score)\n"
                + "   例: Student(?x) ^ hasScore(?x, ?score) ^ swrlb:sum(?total, ?score) -> hasTotalScore(?x, ?total)\n"
                + "   例: Student(?x) ^ swrlb:count(?n) -> hasStudentCount(?n)\n"
                + "   - 🔴 被聚合值变量（sum/avg/mean/min/max 的第二个参数，如 avg(?avg,?score) 的 ?score）必须由 body 属性原子绑定（如 hasScore(?x,?score)），否则聚合 0 命中\n"
                + "   - 🔴 聚合拿不到「零匹配/不存在」的 0：count/sum/avg 只对已存在的绑定求值，某实例零匹配时规则不触发、count 恒 ≥ 1，与 0 比较（如 swrlb:equal(?n, 0)）恒 0 命中。要表达「没有记录/不存在」请预物化判别属性（如 hasXxxCount 对每个实例落 0）再判 0，或改用 SPARQL/降级留档\n"
                + "   - 🔴 聚合结果变量（count/sum/avg/mean/min/max 的第一个参数）只能在 head 的 object 使用，严禁在 body 的 builtin（greaterThan/lessThan/equal 等）里比较/运算——body 阶段是占位 0，比较恒假、规则恒 0 命中。需要阈值判断必须拆两条规则：① 聚合规则把结果落到中间属性（如 hasXxxCount）；② 判定规则读该中间属性再比较\n\n"
                + "SWRL 规则:";

        String raw = callLlmDirectChat(providerId, modelId, prompt, 0.1);
        String swrl = cleanSwrlOutput(raw);
        swrl = replaceChineseWithShortname(swrl, toMapList(vocabulary.get("classes")));

        // ★ if-else（否则）语义会被 LLM 拆成多条规则，每行一条；此处按行拆分为单条规则列表，
        //   供前端逐条入库（一条 BusinessRule 只能承载一个 body -> head）。
        List<String> swrls = splitSwrlRules(swrl);
        if (swrls.isEmpty()) {
            swrls = Collections.singletonList(swrl);
        }
        // 聚合结果在 body 被比较 → 自动拆成「计数规则 + 判定规则」，中间属性同步 TTL schema 段与 DB LinkType
        Set<String> splitDataProps = new LinkedHashSet<>();
        swrls = autoSplitGeneratedRules(swrls, ontologyId, splitDataProps);

        // ★ 生成即自检（结构/安全性 + 类属性存在性 + Jena 可解析性）：
        //   不通过的规则入库后会静默 0 推断（引用 TTL 里没有的类/属性，或根本解析不成 swrl:Imp）。
        //   带错误反馈重试一次，让 LLM 按词汇表修正；仍不通过则如实返回 validation，由前端提示。
        Map<String, Object> selfCheck = selfCheckGeneratedSwrl(swrls, vocabulary, ontologyId, splitDataProps);
        if (!Boolean.TRUE.equals(selfCheck.get("passed"))) {
            log.warn("SWRL 生成未通过自检，带错误反馈重试一次: {}", selfCheck.get("errors"));
            try {
                String retryPrompt = prompt + "\n\n【上一次输出未通过自检，必须修正后重新输出完整的 SWRL 规则】\n"
                        + "错误:\n- " + String.join("\n- ", toStringList(selfCheck.get("errors"))) + "\n\n"
                        + "上一次输出:\n" + String.join("\n", swrls) + "\n\n"
                        + "修正要求: 类/属性名必须逐字使用上面词汇表中的名称；只输出 SWRL 规则，不要解释。\nSWRL 规则:";
                String retrySwrl = cleanSwrlOutput(callLlmDirectChat(providerId, modelId, retryPrompt, 0.1));
                retrySwrl = replaceChineseWithShortname(retrySwrl, toMapList(vocabulary.get("classes")));
                List<String> retryList = splitSwrlRules(retrySwrl);
                if (retryList.isEmpty()) retryList = Collections.singletonList(retrySwrl);
                Set<String> retrySplitProps = new LinkedHashSet<>();
                retryList = autoSplitGeneratedRules(retryList, ontologyId, retrySplitProps);
                Map<String, Object> retryCheck = selfCheckGeneratedSwrl(retryList, vocabulary, ontologyId, retrySplitProps);
                boolean retryBetter = Boolean.TRUE.equals(retryCheck.get("passed"))
                        || toStringList(retryCheck.get("errors")).size() < toStringList(selfCheck.get("errors")).size();
                if (retryBetter) {
                    swrl = retrySwrl;
                    swrls = retryList;
                    selfCheck = retryCheck;
                    log.info("SWRL 重试结果已采用: passed={}", selfCheck.get("passed"));
                }
            } catch (Exception e) {
                log.warn("SWRL 自检重试失败(保留首次结果): {}", e.getMessage());
            }
        }

        log.info("SWRL 生成完成: description='{}'... -> {} 条规则, 自检通过={}: {}",
                description.substring(0, Math.min(50, description.length())),
                swrls.size(), selfCheck.get("passed"),
                swrls.stream().map(r -> r.substring(0, Math.min(60, r.length()))).collect(Collectors.toList()));

        Map<String, Object> result = new LinkedHashMap<>();
        // 展示与实际入库保持一致：自动拆分后可能是「计数 + 判定」两条
        result.put("swrl", String.join("\n", swrls));
        result.put("swrls", swrls);     // 拆分后的单条规则列表
        result.put("testPassed", selfCheck.get("passed")); // 生成即自检是否通过
        result.put("validation", selfCheck);               // 逐条错误/告警，供前端提示
        return result;
    }

    /** 清理 LLM 输出：去思考内容、markdown 代码围栏与首尾空白。 */
    private String cleanSwrlOutput(String raw) {
        String out = stripThinking(raw);
        if (out == null) return "";
        return out.replace("```swrl", "").replace("```ttl", "").replace("```", "").trim();
    }

    /**
     * 生成结果自动拆分：把「聚合结果在 body 被比较」的规则拆成计数规则 + 判定规则，
     * 中间属性同步写 TTL schema 段与 DB LinkType（保证后续从 DB/MD 重建 TTL 不丢）。
     */
    private List<String> autoSplitGeneratedRules(List<String> rules, String ontologyId,
                                                 Set<String> extraDataProperties) {
        if (rules == null || rules.isEmpty()) return rules;
        List<String> out = new ArrayList<>();
        for (String rule : rules) {
            if (rule == null || rule.isBlank()) { out.add(rule); continue; }
            String suffix = Integer.toHexString(rule.hashCode());
            SwrlAggregateSplitter.Split split = SwrlAggregateSplitter.split(rule, "gen", suffix);
            if (split == null) { out.add(rule); continue; }
            out.add(split.countRule);
            out.add(split.judgeRule);
            if (extraDataProperties != null) extraDataProperties.add(split.intermediateProp);
            declareGeneratedIntermediateProperty(ontologyId, split);
            log.info("[SWRL生成自动拆分] 规则已拆分为计数 + 判定，中间属性 :{}", split.intermediateProp);
        }
        return out;
    }

    private void declareGeneratedIntermediateProperty(String ontologyId, SwrlAggregateSplitter.Split split) {
        if (ontologyId == null || ontologyId.isBlank()) return;
        String label = "自动拆分计数";
        try {
            Ontology ontology = ontologyService.findById(ontologyId);
            String ttlPath = ontology != null ? ontology.getTtlPath() : null;
            if (ttlPath != null && !ttlPath.isBlank()) {
                SwrlAggregateSplitter.declareIntermediateProperty(ttlPath, split.intermediateProp,
                        split.subjectClass, label);
            }
        } catch (Exception e) {
            log.warn("[SWRL生成自动拆分] TTL 补中间属性失败（规则仍可推理）: {}", e.getMessage());
        }
        try {
            if (SwrlAggregateSplitter.persistIntermediateProperty(ontologyService, ontologyId,
                    split.intermediateProp, split.subjectClass, label)) {
                log.info("[SWRL生成自动拆分] 已持久化中间属性到 DB LinkType: :{}", split.intermediateProp);
            }
        } catch (Exception e) {
            log.warn("[SWRL生成自动拆分] DB 持久化中间属性失败（TTL 声明仍有效）: {}", e.getMessage());
        }
    }

    /** 生成结果自检：结构/安全性（SwrlSyntaxValidator）+ 类/属性存在性 + Jena 可解析性。 */
    private Map<String, Object> selfCheckGeneratedSwrl(List<String> rules, Map<String, Object> vocabulary, String ontologyId) {
        return selfCheckGeneratedSwrl(rules, vocabulary, ontologyId, Collections.emptySet());
    }

    private Map<String, Object> selfCheckGeneratedSwrl(List<String> rules, Map<String, Object> vocabulary,
                                                       String ontologyId, Set<String> extraDataProperties) {
        Set<String> knownClasses = new HashSet<>();
        Set<String> knownObjectProperties = new HashSet<>();
        Set<String> knownDataProperties = new HashSet<>();
        Map<String, Set<String>> propDomains = new HashMap<>();
        Map<String, String> classParents = new HashMap<>();
        for (Map<String, Object> c : toMapList(vocabulary.get("classes"))) {
            String name = str(c.get("name"));
            if (!name.isBlank()) knownClasses.add(name);
            for (Map<String, Object> p : toMapList(c.get("objectProperties"))) {
                String pn = str(p.get("name"));
                if (!pn.isBlank()) {
                    knownObjectProperties.add(pn);
                    addDomain(propDomains, swrlLocalName(pn), swrlLocalName(name));
                }
            }
            for (Map<String, Object> p : toMapList(c.get("dataProperties"))) {
                String pn = str(p.get("name"));
                if (!pn.isBlank()) {
                    knownDataProperties.add(pn);
                    addDomain(propDomains, swrlLocalName(pn), swrlLocalName(name));
                }
            }
        }
        // 前端词汇表按「属性 → domain 类」分组，缺 domain 的属性会漏掉；有 ontologyId 时并上 DB 全量词汇，
        // 避免把合法属性误判为「不在本体中」。
        KnownVocabulary dbVocab = loadKnownVocabulary(ontologyId);
        if (dbVocab != null) {
            knownClasses.addAll(dbVocab.classes);
            knownObjectProperties.addAll(dbVocab.objectProperties);
            knownDataProperties.addAll(dbVocab.dataProperties);
            for (Map.Entry<String, Set<String>> e : dbVocab.propertyDomains.entrySet()) {
                // DB 为权威：整组覆盖前端词汇表按类分组的启发式 domain（避免子串匹配把属性归错类）
                propDomains.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
            }
            classParents.putAll(dbVocab.classParents);
        }
        // 自动拆分生成的中间计数属性：不在原词汇表里，但已在 TTL/DB 声明，自检时放行
        if (extraDataProperties != null) knownDataProperties.addAll(extraDataProperties);
        String defaultNs = extractTtlDefaultNamespace(str(vocabulary.get("ttlContent")));
        SwrlSyntaxValidator validator = new SwrlSyntaxValidator();

        List<String> allErrors = new ArrayList<>();
        List<Map<String, Object>> ruleResults = new ArrayList<>();
        for (int i = 0; i < rules.size(); i++) {
            String rule = rules.get(i);
            List<String> ruleErrors = new ArrayList<>();
            List<String> ruleWarnings = new ArrayList<>();

            // 1) 结构 / SWRL 安全性（head 变量必须在 body 绑定等）
            SwrlSyntaxValidator.ValidationResult vr = validator.validate(rule, null, null);
            for (SwrlSyntaxValidator.Issue e : vr.getErrors()) ruleErrors.add(e.getMessage());
            for (SwrlSyntaxValidator.Issue w : vr.getWarnings()) ruleWarnings.add(w.getMessage());

            // 聚合自引用退化（sum/count/avg/... 结果写回被聚合的属性自身）作为硬错误，
            // 触发重试让 LLM 改写成非自引用 head（如 head 换成 hasTotalScore 或固定主语）。
            String selfRef = SwrlSyntaxValidator.detectSelfReferencingAggregate(rule);
            if (selfRef != null) ruleErrors.add(selfRef);

            // count 结果与 0 比较（count 恒 ≥ 1，与 0 比较恒 0 命中）作为硬错误，触发重试
            String countZero = SwrlSyntaxValidator.detectCountZeroMatch(rule);
            if (countZero != null) ruleErrors.add(countZero);

            // 聚合结果变量在 body 里被比较（聚合结果只在 head 绑定，body 占位恒 0 命中）作为硬错误，触发重试
            String aggCompared = SwrlSyntaxValidator.detectAggregateResultComparedInBody(rule);
            if (aggCompared != null) ruleErrors.add(aggCompared);

            // 2) 类/属性存在性（严格：生成的规则必须只用本体已有词汇；对象属性原子只能引用对象属性，数据属性原子只能引用数据属性）
            if (ruleErrors.isEmpty()) {
                checkAtomNamesExist(vr.getParsed(), knownClasses, knownObjectProperties, knownDataProperties, ruleErrors);
            }
            // 2b) 属性 domain 一致性：body 不匹配 → 永不命中（硬错误触发重试）；
            //     head 不匹配 → 告警（保存同步时后端会把结论主语类并入属性 union domain）
            if (ruleErrors.isEmpty()) {
                checkRuleDomainConsistency(vr.getParsed(), propDomains, classParents, ruleErrors, ruleWarnings);
            }

            // 3) Jena 可解析性：与「测试」按钮同一转换链路，保证规则确实可执行
            if (ruleErrors.isEmpty()) {
                String resolved = resolveColonNamesForCheck(rule, defaultNs);
                String jenaRule = convertSwrlToJenaRule(resolved, defaultNs);
                if (jenaRule == null) {
                    ruleErrors.add("无法转换为 Jena 规则（存在不支持/无法识别的原子）");
                } else {
                    try {
                        Rule.parseRules(jenaRule);
                    } catch (Exception ex) {
                        ruleErrors.add("Jena 规则解析失败: " + ex.getMessage());
                    }
                }
            }

            Map<String, Object> rr = new LinkedHashMap<>();
            rr.put("ruleIndex", i + 1);
            rr.put("valid", ruleErrors.isEmpty());
            rr.put("errors", ruleErrors);
            rr.put("warnings", ruleWarnings);
            ruleResults.add(rr);
            for (String e : ruleErrors) {
                allErrors.add("规则#" + (i + 1) + " " + e);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("passed", allErrors.isEmpty());
        out.put("errors", allErrors);
        out.put("rules", ruleResults);
        return out;
    }

    /** 校验解析出的类原子/属性原子是否都在本体词汇表中（容忍 :前缀、大小写与下划线差异）；对象属性/数据属性分开校验。 */
    @SuppressWarnings("unchecked")
    private void checkAtomNamesExist(Map<String, Object> parsed,
                                     Set<String> knownClasses, Set<String> knownObjectProperties,
                                     Set<String> knownDataProperties, List<String> errors) {
        for (String side : new String[]{"body", "head"}) {
            Object atoms = parsed != null ? parsed.get(side) : null;
            if (!(atoms instanceof List)) continue;
            for (Object o : (List<Object>) atoms) {
                if (!(o instanceof SwrlSyntaxValidator.ParsedAtom)) continue;
                SwrlSyntaxValidator.ParsedAtom atom = (SwrlSyntaxValidator.ParsedAtom) o;
                Map<String, Object> fields = atom.getFields();
                String type = atom.getType();
                if (SwrlSyntaxValidator.AtomType.CLASS.name().equals(type)) {
                    String cls = str(fields.get("className"));
                    // 词汇表为空时无从校验，跳过（否则会把所有类误判为不存在）
                    if (!knownClasses.isEmpty() && !isKnownSwrlName(cls, knownClasses)) {
                        errors.add("类 '" + cls + "' 不在当前本体中（必须逐字使用词汇表里的类名）");
                    }
                } else if (SwrlSyntaxValidator.AtomType.OBJECT_PROPERTY.name().equals(type)) {
                    String prop = str(fields.get("propertyName"));
                    // 变量宾语语义歧义：可能是对象属性，也可能是「数据属性 + 变量值」（如 inputEnergy(?x, ?loss)）。
                    // 用对象+数据属性并集校验存在性，避免把合法的数据属性变量形式误判为「对象属性不存在」。
                    Set<String> anyProps = new HashSet<>(knownObjectProperties);
                    anyProps.addAll(knownDataProperties);
                    if (!anyProps.isEmpty() && !isKnownSwrlName(prop, anyProps)) {
                        errors.add("属性 '" + prop + "' 不在当前本体中（必须逐字使用词汇表里的类/属性名，禁止编造关系名）");
                    }
                } else if (SwrlSyntaxValidator.AtomType.DATA_PROPERTY.name().equals(type)) {
                    String prop = str(fields.get("propertyName"));
                    // 字面量宾语：必为数据属性；对象属性不能接字面量值（如 owns(?x, "某值")）
                    if (!knownDataProperties.isEmpty() && !isKnownSwrlName(prop, knownDataProperties)) {
                        errors.add("数据属性 '" + prop + "' 不在当前本体中（或该名称是对象属性，不能接字面量值）");
                    }
                }
            }
        }
    }

    /**
     * 检查规则属性原子的 domain 一致性：body 侧不匹配 → 规则永不命中（硬错误）；
     * head 侧不匹配 → 告警（保存同步时后端会把结论主语类并入属性 union domain）。
     */
    @SuppressWarnings("unchecked")
    private void checkRuleDomainConsistency(Map<String, Object> parsed,
                                            Map<String, Set<String>> propDomains,
                                            Map<String, String> classParents,
                                            List<String> errors, List<String> warnings) {
        if (parsed == null || propDomains == null || propDomains.isEmpty()) return;
        // body ClassAtom → 变量绑定类集合
        Map<String, Set<String>> varTypes = new HashMap<>();
        Object bodyObj = parsed.get("body");
        if (bodyObj instanceof List<?>) {
            for (Object o : (List<?>) bodyObj) {
                if (!(o instanceof SwrlSyntaxValidator.ParsedAtom)) continue;
                SwrlSyntaxValidator.ParsedAtom a = (SwrlSyntaxValidator.ParsedAtom) o;
                if (!SwrlSyntaxValidator.AtomType.CLASS.name().equals(a.getType())) continue;
                String cls = swrlLocalName(str(a.getFields().get("className")));
                String var = str(a.getFields().get("variable1"));
                if (!cls.isBlank() && !var.isBlank()) {
                    varTypes.computeIfAbsent(var, k -> new LinkedHashSet<>()).add(cls);
                }
            }
        }
        if (varTypes.isEmpty()) return;
        for (String side : new String[]{"body", "head"}) {
            Object atoms = parsed.get(side);
            if (!(atoms instanceof List<?>)) continue;
            for (Object o : (List<?>) atoms) {
                if (!(o instanceof SwrlSyntaxValidator.ParsedAtom)) continue;
                SwrlSyntaxValidator.ParsedAtom a = (SwrlSyntaxValidator.ParsedAtom) o;
                String type = a.getType();
                if (SwrlSyntaxValidator.AtomType.CLASS.name().equals(type)
                        || SwrlSyntaxValidator.AtomType.BUILTIN.name().equals(type)
                        || SwrlSyntaxValidator.AtomType.SAME_AS.name().equals(type)
                        || SwrlSyntaxValidator.AtomType.DIFFERENT_FROM.name().equals(type)) continue;
                String prop = swrlLocalName(str(a.getFields().get("propertyName")));
                String var = str(a.getFields().get("variable1"));
                if (prop.isBlank() || var.isBlank()) continue;
                Set<String> domains = propDomains.get(prop);
                if (domains == null || domains.isEmpty()) continue;
                Set<String> bound = varTypes.get(var);
                if (bound == null || bound.isEmpty()) continue;
                boolean matched = false;
                for (String cls : bound) {
                    if (isDomainCovered(cls, domains, classParents)) { matched = true; break; }
                }
                if (matched) continue;
                if ("body".equals(side)) {
                    errors.add("属性 '" + prop + "' 的 domain 是 [" + String.join(", ", domains) + "]，但 body 主语变量 ?"
                            + var + " 绑定到类 [" + String.join(", ", bound) + "]，domain 不匹配（该原子永不命中；"
                            + "请改用该类的属性，或先经对象属性关联到 domain 类）");
                } else {
                    warnings.add("head 属性 '" + prop + "' 的 domain 是 [" + String.join(", ", domains)
                            + "]，未覆盖结论主语类 [" + String.join(", ", bound)
                            + "]；保存同步时后端会将该类并入属性 union domain，请确认是否确为复用结论属性");
                }
            }
        }
    }

    /** 类（或其祖先类）是否命中属性 domain 集合（沿 parentIri 向上查找，防环）。 */
    private boolean isDomainCovered(String cls, Set<String> domains, Map<String, String> classParents) {
        String cur = cls;
        for (int i = 0; i < 32 && cur != null && !cur.isBlank(); i++) {
            for (String d : domains) {
                if (d != null && d.equalsIgnoreCase(cur)) return true;
            }
            cur = classParents != null ? classParents.get(cur) : null;
        }
        return false;
    }

    /** 名称是否命中已知词汇表（容忍 : 前缀、大小写、下划线/连字符/空格差异）。 */
    private static boolean isKnownSwrlName(String name, Set<String> known) {
        if (name == null || name.isBlank() || known.isEmpty()) return false;
        String bare = name.startsWith(":") ? name.substring(1) : name;
        if (known.contains(name) || known.contains(bare)) return true;
        String norm = normalizeSwrlName(bare);
        for (String k : known) {
            if (normalizeSwrlName(k).equals(norm)) return true;
        }
        return false;
    }

    private static String normalizeSwrlName(String s) {
        return s.replace("_", "").replace("-", "").replace(" ", "").toLowerCase(Locale.ROOT);
    }

    /** 从 TTL 内容提取默认命名空间（@prefix : <...> 或 PREFIX : <...>），无则返回 null。 */
    private static String extractTtlDefaultNamespace(String ttlContent) {
        if (ttlContent == null || ttlContent.isBlank()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?:@prefix|PREFIX)\\s*:\\s*<([^>]+)>", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(ttlContent);
        return m.find() ? m.group(1) : null;
    }

    /** 把 SWRL 里的 :Name 展开为完整 IRI，供 Jena 规则转换/解析自检（不动 swrlb: 等前缀形式）。 */
    private static String resolveColonNamesForCheck(String swrl, String defaultNs) {
        String base = (defaultNs != null && !defaultNs.isBlank()) ? defaultNs : "http://ontomind.org/ns#";
        String safeBase = base.replace("\\", "\\\\").replace("$", "\\$");
        return swrl.replaceAll("(?<!\\w):([A-Za-z_]\\w*)", safeBase + "$1");
    }

    @SuppressWarnings("unchecked")
    private static List<String> toStringList(Object o) {
        if (!(o instanceof List)) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (Object item : (List<Object>) o) {
            if (item != null) out.add(item.toString());
        }
        return out;
    }

    /**
     * 将可能包含多条 SWRL 规则（每条一行）的 LLM 输出拆分为单条规则表达式列表。
     * 只保留含 '->' / '→' / '=>' 箭头的非空行；无箭头的行（说明/包装换行）会被丢弃，
     * 若因此为空，调用方会回退为原文整体。
     */
    static List<String> splitSwrlRules(String swrl) {
        List<String> rules = new ArrayList<>();
        if (swrl == null || swrl.isBlank()) return rules;
        for (String rawLine : swrl.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("```") || line.startsWith("#")) continue;
            if (line.contains("->") || line.contains("→") || line.contains("=>")) {
                rules.add(line);
            }
        }
        return rules;
    }

    @PostMapping("/explain-swrl")
    @Operation(summary = "AI 解释 SWRL 规则", description = "根据 SWRL 表达式和本体词汇表，使用 LLM 生成自然语言解释（去 Agent 服务化，直连 LLM）")
    public Map<String, String> explainSwrl(@RequestBody Map<String, Object> body) {
        String swrl = str(body.get("swrl")).trim();
        if (swrl.isEmpty()) {
            throw new BusinessException(400, "swrl 不能为空");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> vocabulary = body.get("vocabulary") instanceof Map
                ? (Map<String, Object>) body.get("vocabulary") : new HashMap<>();
        String providerId = str(body.get("providerId"));
        String modelId = str(body.get("modelId"));

        String vocabText = buildExplainVocabText(vocabulary);
        String prompt = "你是一个 SWRL 规则解释专家。请根据下面的本体模型定义，用通俗易懂的自然语言解释这条 SWRL 规则的含义。\n\n"
                + vocabText + "\nSWRL 规则:\n" + swrl + "\n\n"
                + "内置函数含义提示：swrlx:dateAdd(?d, n, \"unit\", ?r) 表示对日期 ?d 按单位 unit（days/hours/minutes/seconds/months/years 等）偏移 n（负数为向前，下一天/前一天即 +1/-1 天）；swrlx:dateDiff(?a,?b,?s) 表示 ?b-?a 的秒数差；swrlx:now(?t) 表示当前时间。\n\n"
                + "请按照以下 IF-THEN 格式解释这条 SWRL 规则，结合 TTL 中的 rdfs:label 和 rdfs:comment 给出业务含义，每行一条，简洁清晰：\n\n"
                + "IF (当以下条件全部满足时):\n"
                + "  · 条件1（引用具体的属性中文名和比较逻辑）\n"
                + "  · 条件2\n"
                + "  ...\n\n"
                + "THEN (推导出以下结论):\n"
                + "  · 结论（引用具体的目标类中文名）\n\n"
                + "要求：\n"
                + "- 直接按格式输出，不要输出思考过程、分析过程或任何前缀标记\n"
                + "- 不要输出 markdown 代码块\n"
                + "- 每行以 · 开头\n"
                + "- 总共不超过 8 行";

        String raw = callLlmDirectChat(providerId, modelId, prompt, 0.1);
        String explanation = stripThinking(raw).trim();

        log.info("SWRL 解释成功: {}... -> {}...",
                swrl.substring(0, Math.min(50, swrl.length())),
                explanation.substring(0, Math.min(50, explanation.length())));
        Map<String, String> result = new LinkedHashMap<>();
        result.put("explanation", explanation);
        return result;
    }

    @PostMapping("/dry-run-summary")
    @Operation(summary = "AI 分析规则 dry-run 结果", description = "根据规则 dry-run 命中结果，用 LLM 分析原因并给出修改建议")
    public Map<String, String> dryRunSummary(@RequestBody Map<String, Object> body) {
        String swrl = str(body.get("swrl")).trim();
        if (swrl.isEmpty()) {
            throw new BusinessException(400, "swrl 不能为空");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> dryRun = body.get("dryRun") instanceof Map
                ? (Map<String, Object>) body.get("dryRun") : new HashMap<>();
        String providerId = str(body.get("providerId"));
        String modelId = str(body.get("modelId"));

        String logsText = "";
        Object logsObj = dryRun.get("logs");
        if (logsObj instanceof java.util.List<?> logList && !logList.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (Object o : logList) {
                if (o instanceof Map<?, ?> m) {
                    Object lv = m.get("level");
                    Object msg = m.get("message");
                    sb.append("  · ").append(lv != null ? lv : "info").append(": ")
                            .append(msg != null ? msg : "").append("\n");
                    if (++n >= 200) { sb.append("  · …（其余日志略）\n"); break; }
                }
            }
            logsText = sb.toString();
        }

        String prompt = "你是一个本体 SWRL 规则分析专家。下面是一条规则 dry-run 测试结果（只读试算，未写库）：\n\n"
                + "SWRL 规则:\n" + swrl + "\n\n"
                + "测试结果:\n"
                + "  - 命中实例: " + dryRun.getOrDefault("matched", 0) + " 个\n"
                + "  - 新推导: " + dryRun.getOrDefault("derived", 0) + " 条\n"
                + "  - 已存在（不重复推导）: " + dryRun.getOrDefault("alreadyKnown", 0) + " 条\n"
                + "  - 命中实例列表:\n" + formatMatchedSubjects(dryRun.get("matchedSubjects"))
                + "  - 新推导三元组:\n" + formatInferredTriples(dryRun.get("inferredTriples"))
                + "  - 系统诊断: " + dryRun.getOrDefault("diagnosis", "") + "\n"
                + (logsText.isEmpty() ? "" : "推理过程日志:\n" + logsText + "\n")
                + "请用通俗中文分析这次测试结果。请发挥你的理解能力，根据实际情况灵活组织内容，不要机械套用固定模板，也不要凭空补充不存在的维度：\n"
                + "1) 规则正常命中并正确推导出结论时：直接说明命中了哪些实例、推导出了什么结论、推理链路是否正常即可，无需写「不命中情况」「根因判定」「数据问题定位」「修改建议」等段落；\n"
                + "2) 只有当结果确实存在异常时才针对异常展开说明，例如：\n"
                + "   - 存在本应命中却未命中的实例（漏命中）时，说明漏掉了哪些实例及其判断依据；\n"
                + "   - 推导数为 0、执行失败或怀疑规则/数据有问题时，判定是「SWRL 规则问题」（条件写错、阈值不对、属性名不匹配、类名写错）还是「数据问题」（缺实例、缺属性值、缺关联边、数值不在阈值内），并定位具体缺在哪、给出可执行的修改建议；\n"
                + "3) 输出用 markdown 段落，标题按实际内容灵活增删（命中正常就写「## 命中情况」，有异常才写「## 根因判定」「## 数据问题定位」「## 修改建议」），不要输出思考过程，不要代码块。";

        String raw = callLlmDirectChat(providerId, modelId, prompt, 0.3);
        String summary = stripThinking(raw).trim();

        log.info("SWRL dry-run 总结成功: {}", swrl.substring(0, Math.min(50, swrl.length())));
        Map<String, String> result = new LinkedHashMap<>();
        result.put("summary", summary);
        return result;
    }

    /** 把 matchedSubjects（[{uri,name}]）格式化成可读文本行，避免把整列表 toString 喂给 LLM。 */
    private String formatMatchedSubjects(Object matchedSubjects) {
        if (!(matchedSubjects instanceof java.util.List<?> list) || list.isEmpty()) return "无\n";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                Object name = m.get("name");
                Object uri = m.get("uri");
                String shown = (name != null && !name.toString().isBlank()) ? name.toString() : shortIri(uri);
                sb.append("  · ").append(shown).append("\n");
                if (++n >= 50) { sb.append("  · …（其余略）\n"); break; }
            }
        }
        return sb.toString();
    }

    /** 把 inferredTriples（[{subject,subjectName,predicate,object}]）格式化成可读文本行。 */
    private String formatInferredTriples(Object inferredTriples) {
        if (!(inferredTriples instanceof java.util.List<?> list) || list.isEmpty()) return "无\n";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                Object subjectName = m.get("subjectName");
                Object subject = m.get("subject");
                Object predicate = m.get("predicate");
                Object object = m.get("object");
                String s = (subjectName != null && !subjectName.toString().isBlank())
                        ? subjectName.toString() : shortIri(subject);
                sb.append("  · ").append(s).append(" — ").append(shortIri(predicate)).append(" — ").append(object).append("\n");
                if (++n >= 50) { sb.append("  · …（其余略）\n"); break; }
            }
        }
        return sb.toString();
    }

    /** 取 IRI 短名（最后一个 # 或 / 之后）。 */
    private String shortIri(Object iri) {
        if (iri == null) return "";
        String s = iri.toString();
        int idx = Math.max(s.lastIndexOf('/'), s.lastIndexOf('#'));
        return idx >= 0 ? s.substring(idx + 1) : s;
    }

    @PostMapping("/apply-summary")
    @Operation(summary = "AI 分析测试规则并结果写入TDB2 结果", description = "根据规则写入物化的逐实例结果（写入规则数/推断条数/日志），用 LLM 分析命中与不命中根因")
    public Map<String, String> applySummary(@RequestBody Map<String, Object> body) {
        String providerId = str(body.get("providerId"));
        String modelId = str(body.get("modelId"));

        // 把逐实例结果 + 推理日志拼成文本喂给 LLM
        StringBuilder resultText = new StringBuilder();
        Object resultsObj = body.get("results");
        if (resultsObj instanceof java.util.List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> r)) continue;
                Object name = r.get("instanceName");
                resultText.append("- 实例: ").append(name != null ? name : "未知").append("\n");
                Object rc = r.get("ruleCount");
                Object inf = r.get("inferred");
                resultText.append("  合入规则: ").append(rc != null ? rc : 0).append(" 条，SWRL 推断: ")
                        .append(inf != null ? inf : 0).append(" 条");
                if (r.get("error") != null) resultText.append("，执行失败: ").append(r.get("error"));
                resultText.append("\n");
                Object logsObj = r.get("logs");
                if (logsObj instanceof java.util.List<?> logList && !logList.isEmpty()) {
                    resultText.append("  推理日志:\n");
                    int logLines = 0;
                    for (Object lo : logList) {
                        if (lo instanceof Map<?, ?> lm) {
                            Object lv = lm.get("level");
                            Object msg = lm.get("message");
                            String msgStr = msg != null ? msg.toString() : "";
                            // 跳过 OxiRS 输入快照等「推理前」状态行：它们是输入而非结果，含全部规则的原子
                            // （如其它规则的 head 字面量 "B"）和实例旧值（如 Charlie 已有的 hasGrade "E"），
                            // 直接喂给 LLM 会被误当成「命中的实例/推导出的三元组」，产生幻觉。
                            if (msgStr.startsWith("[SWRL] OxiRS 输入")) continue;
                            resultText.append("    · ").append(lv != null ? lv : "info").append(": ")
                                    .append(msgStr).append("\n");
                            if (++logLines >= 200) { resultText.append("    · …（其余日志略）\n"); break; }
                        }
                    }
                }
            }
        }

        String prompt = "你是一个本体 SWRL 规则分析专家。下面是把规则写入多个实例图并重跑 SWRL 推理的逐实例结果：\n\n"
                + resultText + "\n"
                + "日志说明：「执行规则「X」（…）」行标注了规则类型（如「自连接+builtin → SPARQL hash join 求值」）；「OxiRS 规则「X」: 推断 N 条」「OxiRS 规则「X」: 0 推断，命中 N 条但结论已存在」是每条规则的命中汇总，请优先据此判断命中与漏命中，不要忽略这些汇总行。\n"
                + "特别注意区分「0 推断」的两种含义：出现「命中 N 条但结论已存在（非漏命中/非缺数据）」说明规则 body 匹配到了实例、只是推导结论已在库里（这是规则写法或已落库导致，不是缺数据）；只有完全没有任何「命中…」汇总行、也没有「聚合规则产出/合并写回」行时，才可能是规则 body 未匹配到数据。\n"
                + "「合入规则: N 条」是本次勾选执行的规则数；日志里「规则转换: M 条」「规则分类: X FC + Y BC」「FC 规则: A/B 条」里的 M、B 是图内规则总数（全量重写后恒等于本体 TTL 的规则总数），A 是本次勾选执行的 FC 数（A ≤ N）。只勾选部分规则时 N < M 是正常的，不要据此判为「计数不一致」或规则丢失。\n"
                + "请用通俗中文分析这次逐实例结果。请发挥你的理解能力，根据实际情况灵活组织内容，不要机械套用固定模板，也不要凭空补充不存在的维度：\n"
                + "1) 规则正常命中并正确推导出结论时：直接说明哪些实例推导出了新三元组、推理是否正常即可，无需写「不命中情况」「根因判定」「数据问题定位」「修改建议」等段落；\n"
                + "2) 只有当结果确实存在异常时才针对异常展开说明，例如：\n"
                + "   - 有实例推断为 0 或执行失败（漏命中）时，说明是哪些实例及其判断依据；\n"
                + "   - 怀疑规则或数据有问题时，判定是「SWRL 规则问题」（条件写错、阈值不对、属性名不匹配、类名写错）还是「数据问题」（缺实例、缺属性值、缺关联边、数值不在阈值内），并定位具体缺在哪、给出可执行的修改建议；\n"
                + "3) 输出用 markdown 段落，标题按实际内容灵活增删（命中正常就写「## 命中情况」，有异常才写「## 根因判定」「## 数据问题定位」「## 修改建议」），不要输出思考过程，不要代码块。";

        String raw = callLlmDirectChat(providerId, modelId, prompt, 0.3);
        String summary = stripThinking(raw).trim();
        Map<String, String> result = new LinkedHashMap<>();
        result.put("summary", summary);
        return result;
    }

    /**
     * 非流式直连 LLM 的 /chat/completions（去 Agent 服务化），返回 message.content。
     * providerId/modelId 为空时回退到 null provider 报错（前端始终会传）。
     */
    private String callLlmDirectChat(String providerId, String modelId, String userPrompt,
                                     double temperature) {
        ModelProvider provider = (providerId != null && !providerId.isBlank())
                ? modelProviderRepository.findById(providerId).orElse(null) : null;
        if (provider == null) {
            throw new BusinessException(502, "模型供应商不存在或未指定: " + providerId);
        }
        if (provider.getApiKey() == null || provider.getApiKey().isBlank()) {
            throw new BusinessException(502, "AI模型API Key未配置，请在模型管理页面配置供应商的API Key");
        }
        ModelConfig config = (modelId != null && !modelId.isBlank())
                ? modelConfigRepository.findByProviderIdAndModelId(providerId, modelId).orElse(null) : null;

        String apiUrl = provider.getApiUrl().trim().replaceAll("^(https?://)+", "$1").replaceAll("/$", "").replaceAll("/responses$", "");
        if (!apiUrl.endsWith("/chat/completions")) {
            apiUrl = apiUrl + "/chat/completions";
        }
        String model = (modelId != null && !modelId.isBlank()) ? modelId : "default";
        int maxTokens = (config != null && config.getMaxTokens() != null) ? config.getMaxTokens() : 65536;
        double effectiveTemp = (config != null && config.getTemperature() != null) ? config.getTemperature() : temperature;

        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "user", "content", userPrompt));

        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("model", model);
        reqBody.put("messages", messages);
        reqBody.put("max_tokens", maxTokens);
        reqBody.put("temperature", effectiveTemp);
        reqBody.put("stream", false);
        // 思考开关 + 强度：按供应商最新能力分流（DeepSeek/Qwen 可关，GLM/Kimi 常开）
        ReasoningConfigUtil.apply(reqBody, provider.getType(),
                config == null ? null : config.getThinkingEnabled(),
                config == null ? null : config.getReasoningEffort());

        try {
            String jsonBody = objectMapper.writeValueAsString(reqBody);
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(apiUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", ModelProvider.authHeaderValue(provider.getApiKey(), provider.getAuthScheme()))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(jsonBody))
                    .timeout(java.time.Duration.ofSeconds(600))
                    .build();
            java.net.http.HttpResponse<String> response = LlmHttpClientFactory.clientFor(provider.getIgnoreSslErrors())
                    .send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            int statusCode = response.statusCode();
            if (statusCode != 200) {
                String errBody = response.body() != null ? response.body() : "";
                log.error("LLM API返回错误: status={}, body={}", statusCode,
                        errBody.length() > 500 ? errBody.substring(0, 500) : errBody);
                throw new BusinessException(502, "AI模型服务错误(" + statusCode + "): "
                        + (errBody.length() > 200 ? errBody.substring(0, 200) + "..." : errBody));
            }
            com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(response.body());
            com.fasterxml.jackson.databind.JsonNode choices = root.get("choices");
            if (choices != null && choices.size() > 0) {
                com.fasterxml.jackson.databind.JsonNode msg = choices.get(0).get("message");
                if (msg != null) {
                    com.fasterxml.jackson.databind.JsonNode content = msg.get("content");
                    if (content != null && !content.isNull() && !content.asText().isEmpty()) {
                        return content.asText();
                    }
                    // 推理模型可能正文为空、思维链有值，回退到 reasoning_content
                    com.fasterxml.jackson.databind.JsonNode reasoning = msg.get("reasoning_content");
                    if (reasoning != null && !reasoning.isNull() && !reasoning.asText().isEmpty()) {
                        return reasoning.asText();
                    }
                }
            }
            throw new BusinessException(502, "AI模型返回空结果，请重试");
        } catch (BusinessException e) {
            throw e;
        } catch (java.net.ConnectException e) {
            throw new BusinessException(502, "无法连接AI模型服务，请检查模型配置（API地址、密钥）");
        } catch (Exception e) {
            log.error("SWRL LLM直连调用失败: {}", e.getMessage(), e);
            throw new BusinessException(502, "AI服务异常: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }
    }

    /** 构建 SWRL 生成用的词汇表文本（含 TTL 清理，去掉中文 label/comment 避免干扰 IRI 名称） */
    private String buildSwrlVocabText(Map<String, Object> vocabulary) {
        List<Map<String, Object>> classes = toMapList(vocabulary.get("classes"));
        String ttlContent = str(vocabulary.get("ttlContent"));

        StringBuilder vocabText = new StringBuilder();
        if (ttlContent.length() > 50) {
            StringBuilder clean = new StringBuilder();
            for (String line : ttlContent.split("\n")) {
                String stripped = line.trim();
                if (stripped.matches("(?s).*rdfs:label\\s+\"[^\"]*[一-鿿].*")) continue;
                if (stripped.contains("rdfs:comment")) continue;
                if (stripped.contains("a owl:Class") || stripped.contains("a owl:ObjectProperty")
                        || stripped.contains("a owl:DatatypeProperty") || stripped.contains("rdfs:domain")
                        || stripped.contains("rdfs:range") || stripped.contains("rdfs:subClassOf")) {
                    clean.append(line).append("\n");
                }
            }
            String ttlCleaned = clean.toString();
            if (ttlCleaned.length() > 100) {
                // 上限 48000（原 6000 硬截会让大本体后半段的类/属性进不了生成上下文，
                // LLM 只能凭记忆编名字 → 生成的规则引用本体里不存在的类）
                if (ttlCleaned.length() > 48000) {
                    int cut = ttlCleaned.lastIndexOf('\n', 48000);
                    ttlCleaned = cut > 0 ? ttlCleaned.substring(0, cut) : ttlCleaned.substring(0, 48000);
                }
                vocabText.append("以下是本体 TTL 中定义的精确 IRI 名称（<:name> 格式，必须严格使用）:\n\n")
                        .append(ttlCleaned).append("\n\n---\n\n");
            }
        }

        // ★ 对象属性清单单独醒目列出（含 domain → range），防止 LLM 编造跨个体关系名
        java.util.List<Map<String, Object>> allObjProps = new java.util.ArrayList<>();
        java.util.Map<String, java.util.Set<String>> objPropDomains = new java.util.LinkedHashMap<>();
        for (Map<String, Object> c : classes) {
            String cname = str(c.get("name"));
            for (Map<String, Object> p : toMapList(c.get("objectProperties"))) {
                if (p == null) continue;
                if (!allObjProps.contains(p)) allObjProps.add(p);
                String pname = str(p.get("name"));
                if (!pname.isEmpty() && !cname.isEmpty()) {
                    objPropDomains.computeIfAbsent(pname, k -> new java.util.LinkedHashSet<>()).add(cname);
                }
            }
        }
        if (!allObjProps.isEmpty()) {
            vocabText.append("【对象属性清单——个体与个体之间的关系，SWRL 里 P(?x, ?y) 这种二元关系只能用下面的名字，禁止编造】:\n");
            for (Map<String, Object> p : allObjProps) {
                String pname = str(p.get("name"));
                String prange = str(p.get("range"));
                String pdesc = str(p.get("description"));
                java.util.Set<String> doms = objPropDomains.getOrDefault(pname, java.util.Set.of());
                vocabText.append("  ").append(pname);
                if (!doms.isEmpty()) vocabText.append("(domain=").append(String.join("/", doms)).append(")");
                if (!prange.isEmpty()) vocabText.append(" → ").append(prange);
                if (!pdesc.isEmpty()) vocabText.append("  # ").append(pdesc);
                vocabText.append("\n");
            }
            vocabText.append("\n");
        }

        vocabText.append("本体模型摘要（只能使用下面列出的名称，严格复制，不要翻译或修改）:\n\n");
        for (Map<String, Object> c : classes) {
            String name = str(c.get("name"));
            String desc = str(c.get("description"));
            vocabText.append("类: ").append(name);
            if (!desc.isEmpty()) vocabText.append("  # ").append(desc);
            vocabText.append("\n");
            for (Map<String, Object> p : toMapList(c.get("objectProperties"))) {
                String pname = str(p.get("name"));
                String prange = str(p.get("range"));
                String pdesc = str(p.get("description"));
                vocabText.append("  ").append(pname);
                if (!prange.isEmpty()) vocabText.append(" → ").append(prange);
                if (!pdesc.isEmpty()) vocabText.append("  # ").append(pdesc);
                vocabText.append(" (对象属性, domain=").append(name).append(")\n");
            }
            for (Map<String, Object> p : toMapList(c.get("dataProperties"))) {
                String pname = str(p.get("name"));
                String ptype = str(p.get("datatype"));
                if (ptype.isEmpty()) ptype = "string";
                String pdesc = str(p.get("description"));
                boolean mv = "true".equalsIgnoreCase(str(p.get("isMultiValued")))
                        || "true".equalsIgnoreCase(str(p.get("is_multi_valued")));
                vocabText.append("  ").append(pname).append(" : ").append(ptype);
                if (!pdesc.isEmpty()) vocabText.append("  # ").append(pdesc);
                vocabText.append(" (数据属性, domain=").append(name);
                if (mv) vocabText.append("·多值");
                vocabText.append(")\n");
            }
            vocabText.append("\n");
        }
        return vocabText.toString();
    }

    /** 构建 SWRL 解释用的词汇表文本（保留中文 label，便于生成有业务含义的解释） */
    private String buildExplainVocabText(Map<String, Object> vocabulary) {
        List<Map<String, Object>> classes = toMapList(vocabulary.get("classes"));
        String ttlContent = str(vocabulary.get("ttlContent"));

        StringBuilder vocabText = new StringBuilder();
        if (ttlContent.length() > 50) {
            String ttlTrimmed = ttlContent.length() > 6000 ? ttlContent.substring(0, 6000) : ttlContent;
            vocabText.append("本体的 TTL 定义（可参考理解属性含义）:\n\n").append(ttlTrimmed).append("\n\n---\n\n");
        }
        vocabText.append("本体模型定义:\n\n");
        for (Map<String, Object> c : classes) {
            String name = str(c.get("name"));
            String label = str(c.get("label"));
            String desc = str(c.get("description"));
            vocabText.append("  类: ").append(name);
            if (!label.isEmpty() && !label.equals(name)) vocabText.append(" (").append(label).append(")");
            if (!desc.isEmpty()) vocabText.append(" — ").append(desc);
            vocabText.append("\n");
            for (Map<String, Object> p : toMapList(c.get("objectProperties"))) {
                String pname = str(p.get("name"));
                String plabel = str(p.get("label"));
                String prange = str(p.get("range"));
                vocabText.append("    对象属性: ").append(pname);
                if (!plabel.isEmpty() && !plabel.equals(pname)) vocabText.append(" (").append(plabel).append(")");
                if (!prange.isEmpty()) vocabText.append(" → ").append(prange);
                vocabText.append("\n");
            }
            for (Map<String, Object> p : toMapList(c.get("dataProperties"))) {
                String pname = str(p.get("name"));
                String plabel = str(p.get("label"));
                String ptype = str(p.get("datatype"));
                if (ptype.isEmpty()) ptype = "string";
                vocabText.append("    数据属性: ").append(pname);
                if (!plabel.isEmpty() && !plabel.equals(pname)) vocabText.append(" (").append(plabel).append(")");
                vocabText.append(" : ").append(ptype).append("\n");
            }
        }
        return vocabText.toString();
    }

    /** 将 SWRL 中的中文标签替换为英文 shortName（对应 agent 侧 _replace_chinese_with_shortname） */
    private String replaceChineseWithShortname(String swrl, List<Map<String, Object>> classes) {
        if (classes == null || classes.isEmpty()) return swrl;
        if (!swrl.matches("(?s).*[一-鿿].*")) return swrl;
        Map<String, String> labelMap = new LinkedHashMap<>();
        for (Map<String, Object> c : classes) {
            addLabelMapping(labelMap, str(c.get("name")), str(c.get("label")));
            for (Map<String, Object> p : toMapList(c.get("objectProperties"))) {
                addLabelMapping(labelMap, str(p.get("name")), str(p.get("label")));
            }
            for (Map<String, Object> p : toMapList(c.get("dataProperties"))) {
                addLabelMapping(labelMap, str(p.get("name")), str(p.get("label")));
            }
        }
        List<String> labels = new ArrayList<>(labelMap.keySet());
        labels.sort((a, b) -> Integer.compare(b.length(), a.length()));
        for (String label : labels) {
            if (!label.isEmpty() && swrl.contains(label)) {
                swrl = swrl.replace(label, labelMap.get(label));
            }
        }
        return swrl;
    }

    private static void addLabelMapping(Map<String, String> labelMap, String name, String label) {
        if (!label.isEmpty() && !label.equals(name) && label.matches(".*[一-鿿].*")) {
            labelMap.put(label, name);
        }
    }

    /** 移除 <think>...</think> 标签及其内容（对应 agent 侧 gateway._strip_thinking） */
    private String stripThinking(String text) {
        if (text == null || text.isEmpty()) return text;
        return text.replaceAll("(?is)<think[^>]*>.*?</think\\s*>", "");
    }

    private static String str(Object o) {
        return o != null ? o.toString() : "";
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toMapList(Object o) {
        if (!(o instanceof List)) return new ArrayList<>();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : (List<?>) o) {
            if (item instanceof Map) result.add((Map<String, Object>) item);
        }
        return result;
    }
}
