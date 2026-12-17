package com.ontomind.oxirs;

import org.apache.jena.rdf.model.Model;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Classifies SWRL rules into FC (forward chain / materialize eagerly) or BC (backward chain / derive at query time).
 *
 * Decision logic:
 * 1. Rules with builtins unsupported by the BC engine (arithmetic/string/aggregate/datetime) → force FC
 * 2. Self-join rules without builtins → BC (O(N²) Cartesian, lazy evaluation avoids blowup)
 * 3. Everything else → FC (materialize eagerly, avoid query-time backward chaining)
 */
public class SwrlRuleClassifier {

    private static final Logger log = LoggerFactory.getLogger(SwrlRuleClassifier.class);

    private final SwrlRuleAnalyzer analyzer = new SwrlRuleAnalyzer();

    /**
     * Classifies all SWRL rules in the model.
     *
     * @return classification result with FC and BC rule lists
     */
    public ClassificationResult classify(Model model) {
        // Phase 1: structural analysis
        List<RuleProfile> profiles = analyzer.analyze(model);
        if (profiles.isEmpty()) {
            return ClassificationResult.empty();
        }

        // Phase 2: build dependency graph
        RuleDependencyGraph depGraph = new RuleDependencyGraph(profiles);
        depGraph.build();

        // Phase 3: classify
        for (RuleProfile profile : profiles) {
            classifySingle(profile);
        }

        List<RuleProfile> fcRules = profiles.stream()
                .filter(RuleProfile::isFC).collect(Collectors.toList());
        List<RuleProfile> bcRules = profiles.stream()
                .filter(RuleProfile::isBC).collect(Collectors.toList());

        log.info("[SwrlClassifier] Classification complete: {} FC + {} BC (out of {})",
                fcRules.size(), bcRules.size(), profiles.size());
        for (RuleProfile p : profiles) {
            log.info("[SwrlClassifier]   {}", p);
        }

        return new ClassificationResult(fcRules, bcRules, profiles);
    }

    private void classifySingle(RuleProfile profile) {
        // ① 含 BC 引擎不支持的 builtin（算术/字符串/聚合/日期时间）→ 必须强制 FC，
        //    否则判 BC 后这些约束会被 OxiRS 静默丢弃（"Unknown built-in predicate" → None），产出错误结果。
        //    FC（forward_chainer.rs）已完整支持这些 builtin，物化安全。
        if (profile.hasBcUnsupportedBuiltin()) {
            profile.setClassification(RuleProfile.Classification.FC);
            profile.setReasoning("Body has builtins unsupported by BC engine (arithmetic/string/aggregate/datetime) → force FC");
            return;
        }

        // ② 自连接 + 无 builtin → BC：前向物化会笛卡尔积 O(N²) 组合爆炸，惰性求值（唯一保留 BC 的场景）。
        //    典型如「台区同一性判定」(?a rdf:type C)(?b rdf:type C)(?a taiquId ?id)(?b taiquId ?id)（不带 notEqual 的纯成对判定）。
        if (profile.isSelfJoin() && !profile.hasBuiltin()) {
            profile.setClassification(RuleProfile.Classification.BC);
            profile.setReasoning("Self-join without builtins (same class bound to ≥2 vars) → O(N²) Cartesian, prefer BC/lazy");
            return;
        }

        // ③ 其余全部 FC：结构闭包 / 带 builtin（含自连接+builtin 回退）/ 条件推导 / 叶子 / 非叶子。
        profile.setClassification(RuleProfile.Classification.FC);
        profile.setReasoning("Materialize eagerly (FC)");
    }

    /**
     * Result container for classification output.
     */
    public static class ClassificationResult {
        private final List<RuleProfile> fcRules;
        private final List<RuleProfile> bcRules;
        private final List<RuleProfile> allRules;

        public ClassificationResult(List<RuleProfile> fcRules, List<RuleProfile> bcRules,
                                     List<RuleProfile> allRules) {
            this.fcRules = fcRules;
            this.bcRules = bcRules;
            this.allRules = allRules;
        }

        public static ClassificationResult empty() {
            return new ClassificationResult(List.of(), List.of(), List.of());
        }

        public List<RuleProfile> getFcRules() { return fcRules; }
        public List<RuleProfile> getBcRules() { return bcRules; }
        public List<RuleProfile> getAllRules() { return allRules; }
        public boolean hasBcRules() { return !bcRules.isEmpty(); }
        public int totalCount() { return allRules.size(); }
    }
}
