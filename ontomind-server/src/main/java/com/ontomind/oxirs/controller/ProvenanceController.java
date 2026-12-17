package com.ontomind.oxirs.controller;

import com.ontomind.common.response.Result;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.repository.OntologyRepository;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.oxirs.ProvenanceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * SWRL rule provenance query API.
 * <p>
 * All endpoints use query parameters (not path variables) because ontology IDs
 * are URIs containing slashes and Chinese characters that Tomcat blocks in URL paths.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/provenance")
@RequiredArgsConstructor
@Tag(name = "规则溯源", description = "查询推断结果的SWRL规则来源")
public class ProvenanceController {

    private final ReasoningService reasoningService;
    private final OntologyRepository ontologyRepository;
    private final OntologyInstanceRepository instanceRepository;
    private final InstantiationTaskRepository instantiationTaskRepository;

    private ProvenanceService getProv() {
        ProvenanceService ps = reasoningService.getProvenanceService();
        if (ps == null) {
            throw new RuntimeException("Provenance service not initialized (TDB2 may not be ready)");
        }
        return ps;
    }

    /**
     * 解析溯源查询的租户 ID。
     * <p>前端把「本体实例的 graphUri」（如 {@code http://ontomind.com/instance/xxx}）当
     * {@code ontologyId} 传进来，而溯源图按 {@code {graphUri}:prov:rule:{rule}} 命名、且
     * 写入时按实例归属的租户落库，所以这里必须优先用 {@code instanceRepository.findByGraphUri}
     * 反查租户；查不到再按实例 UUID / 本体 UUID 兜底，最终落 default。</p>
     */
    private String resolveTenantId(String ontologyId) {
        if (ontologyId == null || ontologyId.isBlank()) {
            return "default";
        }
        // 1) 优先：graphUri → 本体实例 → tenantId（溯源图以实例 graphUri 为前缀）
        try {
            Optional<OntologyInstance> inst = instanceRepository.findByGraphUri(ontologyId);
            if (inst.isPresent() && inst.get().getTenantId() != null && !inst.get().getTenantId().isBlank()) {
                return inst.get().getTenantId();
            }
        } catch (Exception ignored) {}
        // 2) 实例 UUID → tenantId
        try {
            Optional<OntologyInstance> inst = instanceRepository.findById(ontologyId);
            if (inst.isPresent() && inst.get().getTenantId() != null && !inst.get().getTenantId().isBlank()) {
                return inst.get().getTenantId();
            }
        } catch (Exception ignored) {}
        // 3) graphUri 与 jenaModelName 同值，按任务反查兜底，覆盖 findByGraphUri 非唯一/异常场景
        try {
            List<InstantiationTask> tasks = instantiationTaskRepository.findByJenaModelName(ontologyId);
            for (InstantiationTask t : tasks) {
                if (t.getTenantId() != null && !t.getTenantId().isBlank()) {
                    return t.getTenantId();
                }
            }
        } catch (Exception ignored) {}
        // 4) 本体 UUID（TBox 命名图）→ tenantId
        return ontologyRepository.findById(ontologyId)
                .map(Ontology::getTenantId)
                .filter(t -> t != null && !t.isBlank())
                .orElse("default");
    }

    /**
     * Query which SWRL rules produced a specific triple.
     *
     * @param ontologyId the ontology ID (TDB2 named graph URI)
     * @param subject    subject URI (full IRI)
     * @param predicate  predicate URI (full IRI)
     * @param object     object value (literal string or URI), optional
     */
    @GetMapping("/trace")
    @Operation(summary = "查询三元组的规则来源")
    public Result<Map<String, Object>> traceTriple(
            @RequestParam String ontologyId,
            @RequestParam String subject,
            @RequestParam String predicate,
            @RequestParam(required = false) String object) {

        ProvenanceService provenanceService = getProv();

        List<String> rules;
        if (object != null && !object.isBlank()) {
            rules = provenanceService.queryRuleProvenance(resolveTenantId(ontologyId), ontologyId, subject, predicate, object);
        } else {
            rules = provenanceService.queryRuleProvenance(resolveTenantId(ontologyId), ontologyId, subject, predicate, null);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontologyId", ontologyId);
        result.put("subject", subject);
        result.put("predicate", predicate);
        result.put("object", object);
        result.put("rules", rules);
        result.put("derived", !rules.isEmpty());

        return Result.success(result);
    }

    /**
     * List all rules with provenance data for an ontology.
     */
    @GetMapping("/rules")
    @Operation(summary = "列出有溯源数据的规则")
    public Result<Map<String, Object>> listRules(@RequestParam String ontologyId) {
        ProvenanceService provenanceService = getProv();

        List<String> rules = provenanceService.listTrackedRules(resolveTenantId(ontologyId), ontologyId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontologyId", ontologyId);
        result.put("ruleCount", rules.size());
        result.put("rules", rules);

        return Result.success(result);
    }

    /**
     * Get per-rule inference statistics for an ontology.
     */
    @GetMapping("/rule-stats")
    @Operation(summary = "规则推断统计")
    public Result<Map<String, Object>> ruleStats(@RequestParam String ontologyId) {
        ProvenanceService provenanceService = getProv();
        Map<String, Integer> stats = provenanceService.getRuleInferenceStats(resolveTenantId(ontologyId), ontologyId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontologyId", ontologyId);
        result.put("stats", stats);
        result.put("totalInferred", stats.values().stream().mapToInt(Integer::intValue).sum());

        return Result.success(result);
    }

    /**
     * Get all inferred triples for a specific rule.
     */
    @GetMapping("/rule-triples")
    @Operation(summary = "规则的推断三元组列表")
    public Result<Map<String, Object>> ruleTriples(
            @RequestParam String ontologyId,
            @RequestParam String ruleName) {
        ProvenanceService provenanceService = getProv();
        List<Map<String, String>> triples = provenanceService.getRuleInferredTriples(resolveTenantId(ontologyId), ontologyId, ruleName);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontologyId", ontologyId);
        result.put("ruleName", ruleName);
        result.put("triples", triples);
        result.put("count", triples.size());

        return Result.success(result);
    }

    /**
     * BC（反向链）规则命中统计：chat 侧 sparql_query 触发 BC 规则时按规则名累加命中次数，
     * 落到 {@code {ontologyId}:prov:bc-hits} 溯源摘要图。
     */
    @GetMapping("/bc-rule-hits")
    @Operation(summary = "BC 规则命中统计", description = "返回反向链规则命中次数（chat sparql_query 触发，持久化于 prov:bc-hits）")
    public Result<Map<String, Object>> bcRuleHits(@RequestParam String ontologyId) {
        ProvenanceService provenanceService = getProv();
        Map<String, Integer> hits = provenanceService.getBcRuleHits(resolveTenantId(ontologyId), ontologyId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontologyId", ontologyId);
        result.put("hits", hits);

        return Result.success(result);
    }

    /**
     * 「执行了但 0 命中」的规则清单：FC 物化时规则被发送执行、但 body 未匹配到任何数据，
     * 落 {@code {ontologyId}:prov:zero-hit} 标记图，用于区分「未执行」与「执行了但 0 命中」。
     */
    @GetMapping("/zero-hit-rules")
    @Operation(summary = "执行了但 0 命中的规则", description = "返回已执行但 body 未匹配到任何数据的规则名（持久化于 prov:zero-hit）")
    public Result<Map<String, Object>> zeroHitRules(@RequestParam String ontologyId) {
        ProvenanceService provenanceService = getProv();
        List<String> rules = provenanceService.getZeroHitRules(resolveTenantId(ontologyId), ontologyId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontologyId", ontologyId);
        result.put("rules", rules);

        return Result.success(result);
    }

    /**
     * Batch trace: for a list of triples, return which rules produced each one.
     * Body: { "ontologyId": "...", "triples": [{ "subject": "...", "predicate": "...", "object": "..." }, ...] }
     */
    @PostMapping("/batch-trace")
    @Operation(summary = "批量三元组溯源")
    public Result<Map<String, Object>> batchTrace(@RequestBody Map<String, Object> body) {
        ProvenanceService provenanceService = getProv();

        String ontologyId = (String) body.get("ontologyId");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> triples = (List<Map<String, String>>) body.get("triples");

        Map<String, List<String>> trace = provenanceService.batchTrace(resolveTenantId(ontologyId), ontologyId, triples);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ontologyId", ontologyId);
        result.put("trace", trace);

        return Result.success(result);
    }
}
