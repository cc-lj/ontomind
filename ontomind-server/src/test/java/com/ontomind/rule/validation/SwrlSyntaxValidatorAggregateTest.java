package com.ontomind.rule.validation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SWRL 聚合反模式检测器单元测试。
 *
 * 覆盖四个「恒 0 命中」死规则的检测器，重点回归 {@link SwrlSyntaxValidator#detectAggregateResultComparedInBody}
 * （聚合结果变量在 body 里被比较——OxiRS body 匹配阶段聚合是占位 no-op，比较恒为假）：
 * <ul>
 *   <li>detectAggregateResultComparedInBody（新增）</li>
 *   <li>detectSelfReferencingAggregate（聚合结果写回被聚合属性）</li>
 *   <li>detectUnboundAggregateValue（被聚合值变量未在 body 绑定）</li>
 *   <li>detectCountZeroMatch（count 与 0 比较）</li>
 * </ul>
 */
class SwrlSyntaxValidatorAggregateTest {

    // ==================== detectAggregateResultComparedInBody ====================

    @Test
    void detectAggregateResultComparedInBody_countComparedToThreshold() {
        // 本次「地址工单量异常判断」的原样反模式：count 结果在 body 被 greaterThan 比较
        String swrl = "MkWoInfo(?wo) ^ JghYddz(?addr) ^ hasAddress(?wo, ?addr) "
                + "^ swrlb:count(?n) ^ swrlb:greaterThan(?n, 10) -> hasWoAnomaly(?addr, \"异常\")";
        String hit = SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl);
        assertNotNull(hit, "count 结果在 body 被 greaterThan 比较应被检出");
        assertTrue(hit.contains("count"), "提示应指明聚合函数名");
    }

    @Test
    void detectAggregateResultComparedInBody_countComparedToZero() {
        // count 与 0 比较：同时命中 detectCountZeroMatch，但本检测器也应覆盖（equal 引用聚合结果变量）
        String swrl = "Student(?x) ^ enrollsIn(?x, ?c) ^ swrlb:count(?n) ^ swrlb:equal(?n, 0) -> status(?x, \"异常\")";
        assertNotNull(SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl));
    }

    @Test
    void detectAggregateResultComparedInBody_sumComparedToThreshold() {
        String swrl = "Student(?x) ^ hasScore(?x, ?score) ^ swrlb:sum(?total, ?score) "
                + "^ swrlb:greaterThan(?total, 90) -> hasPass(?x, \"true\")";
        assertNotNull(SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl));
    }

    @Test
    void detectAggregateResultComparedInBody_avgComparedToThreshold() {
        String swrl = "Student(?x) ^ hasScore(?x, ?score) ^ swrlb:avg(?avg, ?score) "
                + "^ swrlb:lessThan(?avg, 60) -> hasFail(?x, \"true\")";
        assertNotNull(SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl));
    }

    @Test
    void detectAggregateResultComparedInBody_minComparedToThreshold() {
        String swrl = "Student(?x) ^ hasScore(?x, ?score) ^ swrlb:min(?mn, ?score) "
                + "^ swrlb:greaterThanOrEqual(?mn, 90) -> hasGood(?x, \"true\")";
        assertNotNull(SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl));
    }

    @Test
    void detectAggregateResultComparedInBody_correctCountRuleIsNotFlagged() {
        // 正确写法：聚合结果写为 head 的 object，不在 body 里比较 → 不应误报
        String swrl = "MkWoInfo(?wo) ^ JghYddz(?addr) ^ hasAddress(?wo, ?addr) "
                + "^ swrlb:count(?n) -> hasWoCount(?addr, ?n)";
        assertNull(SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl));
    }

    @Test
    void detectAggregateResultComparedInBody_filterOnPrematerializedCountIsNotFlagged() {
        // 正确写法（拆两条的第二条）：?n 来自数据属性，非聚合结果 → 不应误报
        String swrl = "JghYddz(?addr) ^ hasWoCount(?addr, ?n) ^ swrlb:greaterThan(?n, 10) -> hasWoAnomaly(?addr, \"异常\")";
        assertNull(SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl));
    }

    @Test
    void detectAggregateResultComparedInBody_threeArgSumNaryAddIsNotFlagged() {
        // sum 的 3+ 参形式是 n 元加法（历史把 sum 当 add 别名），结果在 body 里算、可合法比较 → 不应误报
        String swrl = "hasA(?x, ?a) ^ hasB(?x, ?b) ^ swrlb:sum(?total, ?a, ?b) "
                + "^ swrlb:greaterThan(?total, 90) -> hasPass(?x, \"true\")";
        assertNull(SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl));
    }

    @Test
    void detectAggregateResultComparedInBody_noAggregateIsNotFlagged() {
        // 纯比较规则（无聚合内置）→ 不应误报
        String swrl = "Student(?x) ^ hasGrade(?x, ?g) ^ swrlb:greaterThan(?g, 90) -> hasPass(?x, \"true\")";
        assertNull(SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl));
    }

    @Test
    void detectAggregateResultComparedInBody_aggregateResultNotComparedIsNotFlagged() {
        // 聚合结果只作 head 的 object、body 里不比较 → 不应误报
        String swrl = "Student(?x) ^ hasScore(?x, ?score) ^ swrlb:avg(?avg, ?score) -> hasAvgScore(?x, ?avg)";
        assertNull(SwrlSyntaxValidator.detectAggregateResultComparedInBody(swrl));
    }

    @Test
    void validate_emitsWarningForAggregateResultComparedInBody() {
        SwrlSyntaxValidator.ValidationResult r = new SwrlSyntaxValidator().validate(
                "MkWoInfo(?wo) ^ JghYddz(?addr) ^ hasAddress(?wo, ?addr) "
                        + "^ swrlb:count(?n) ^ swrlb:greaterThan(?n, 10) -> hasWoAnomaly(?addr, \"异常\")",
                null, null);
        assertTrue(r.getWarnings().stream().anyMatch(w -> w.getMessage().contains("聚合")),
                "validate() 应把「聚合结果在 body 被比较」作为告警暴露");
    }

    // ==================== detectCountZeroMatch ====================

    @Test
    void detectCountZeroMatch_countEqualToZero() {
        String swrl = "Student(?x) ^ enrollsIn(?x, ?c) ^ swrlb:count(?n) ^ swrlb:equal(?n, 0) -> status(?x, \"异常\")";
        assertNotNull(SwrlSyntaxValidator.detectCountZeroMatch(swrl));
    }

    @Test
    void detectCountZeroMatch_countGreaterThanThresholdIsNotZeroMatch() {
        // count 与非 0 阈值比较不是「count 与 0 比较」反模式（由 detectAggregateResultComparedInBody 覆盖）
        String swrl = "Student(?x) ^ enrollsIn(?x, ?c) ^ swrlb:count(?n) ^ swrlb:greaterThan(?n, 10) -> status(?x, \"异常\")";
        assertNull(SwrlSyntaxValidator.detectCountZeroMatch(swrl));
    }

    // ==================== detectUnboundAggregateValue ====================

    @Test
    void detectUnboundAggregateValue_aggregatedValueNotBound() {
        // 漏写绑定 ?score 的属性原子 → 被聚合值未绑定 → 0 命中
        String swrl = "Student(?s) ^ swrlb:avg(?avg, ?score) -> hasAvg(?s, ?avg)";
        assertNotNull(SwrlSyntaxValidator.detectUnboundAggregateValue(swrl));
    }

    @Test
    void detectUnboundAggregateValue_aggregatedValueBound() {
        String swrl = "Student(?s) ^ hasScore(?s, ?score) ^ swrlb:avg(?avg, ?score) -> hasAvg(?s, ?avg)";
        assertNull(SwrlSyntaxValidator.detectUnboundAggregateValue(swrl));
    }

    // ==================== detectSelfReferencingAggregate ====================

    @Test
    void detectSelfReferencingAggregate_sumWritesBackToAggregatedProperty() {
        // 聚合结果写回被聚合的属性自身（hasScore）→ 自引用退化
        String swrl = "hasScore(?x, ?score) ^ swrlb:sum(?total, ?score) -> hasScore(?x, ?total)";
        assertNotNull(SwrlSyntaxValidator.detectSelfReferencingAggregate(swrl));
    }

    @Test
    void detectSelfReferencingAggregate_sumWritesToDifferentProperty() {
        String swrl = "hasScore(?x, ?score) ^ swrlb:sum(?total, ?score) -> hasTotalScore(?x, ?total)";
        assertNull(SwrlSyntaxValidator.detectSelfReferencingAggregate(swrl));
    }
}
