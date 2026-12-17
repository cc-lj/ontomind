package com.ontomind.instantiation.util;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SWRL 推导属性「按类归属」解析用例。
 *
 * <p>历史缺陷：剔除逻辑按属性名全局生效——某条规则在 A 类上推导了 dataTime，
 * 就把所有类的 dataTime 映射都删了，导致真实源列（如 15 个表码类的 data_time 列）被误删。
 * 这里锁定「只归属规则实际作用的类」的口径。</p>
 */
class SwrlDerivedPropertiesByClassTest {

    private static final Set<String> CLASSES = Set.of(
            "User", "Branch", "Branch15MinLineLoss", "Branch15MinMeterReading",
            "User15MinMeterReading", "ElectricMeter", "AbnormalDefinition",
            "TransformerArea", "TransformerAreaLineLossDiagnosis", "UserMeterEvent");

    private static Set<String> propsOf(Map<String, Set<String>> m, String cls) {
        return m.getOrDefault(cls.toLowerCase(), Set.of());
    }

    @Test
    void headPropertiesAreAttributedToBodyClass() {
        String rule = "Branch(?b) ^ hasBranch15MinLineLoss(?b,?l) ^ Branch15MinLineLoss(?l) "
                + "^ hasBranch15MinMeterReading(?b,?m) ^ Branch15MinMeterReading(?m) "
                + "^ dataTime(?m,?t) ^ areaCode(?m,?area) ^ areaName(?m,?name) "
                + "-> dataTime(?l,?t) ^ areaCode(?l,?area) ^ areaName(?l,?name)";
        Map<String, Set<String>> m = SwrlDerivedProperties.fromRuleExpressionsByClass(List.of(rule), CLASSES);

        Set<String> loss = propsOf(m, "Branch15MinLineLoss");
        assertTrue(loss.contains("dataTime"), "dataTime 应只归属 Branch15MinLineLoss: " + m);
        assertTrue(loss.contains("areaCode"));
        assertTrue(loss.contains("areaName"));

        // body 里读到的 dataTime 不应被当成推导属性归到其它类
        assertFalse(propsOf(m, "Branch15MinMeterReading").contains("dataTime"), "body 属性不能算推导: " + m);
        assertTrue(propsOf(m, "Branch15MinMeterReading").isEmpty(), m.toString());
    }

    @Test
    void headClassAtomOverridesBodyClass() {
        // 规则用 User 作为 body，但在 head 里显式声明新个体属于 TransformerAreaLineLossDiagnosis
        String rule = "User(?u) ^ compMultiplier(?u, ?cnt) ^ swrlb:greaterThanOrEqual(?cnt, 40) "
                + "-> TransformerAreaLineLossDiagnosis(?u) ^ abnormalType(?u, \"低压用户低电压\") "
                + "^ analysisConclusion(?u, \"x\") ^ disposalSuggestion(?u, \"y\")";
        Map<String, Set<String>> m = SwrlDerivedProperties.fromRuleExpressionsByClass(List.of(rule), CLASSES);

        Set<String> diag = propsOf(m, "TransformerAreaLineLossDiagnosis");
        assertTrue(diag.contains("abnormalType"), m.toString());
        assertTrue(diag.contains("analysisConclusion"));
        assertFalse(propsOf(m, "User").contains("abnormalType"), "head 声明的类优先于 body 类: " + m);
    }

    @Test
    void compMultiplierDerivedOnlyOnUser() {
        String rule = "User(?u) ^ userNo(?u, ?un) ^ User15MinMeterReading(?m) ^ userNo(?m, ?un) "
                + "^ dataTime(?m, ?t) ^ meter96pointVoltageA(?m, ?v) ^ swrlb:lessThan(?v, 204.6) "
                + "-> compMultiplier(?u, ?cnt)";
        Map<String, Set<String>> m = SwrlDerivedProperties.fromRuleExpressionsByClass(List.of(rule), CLASSES);

        assertTrue(propsOf(m, "User").contains("compMultiplier"), m.toString());
        assertFalse(propsOf(m, "User15MinMeterReading").contains("compMultiplier"), m.toString());
        assertFalse(propsOf(m, "User15MinMeterReading").contains("dataTime"), "body 的 dataTime 不能算推导: " + m);
    }

    @Test
    void ttlStructuredRulesAreGroupedByClass() {
        String ttl = """
                @prefix : <http://x/> .
                @prefix swrl: <http://www.w3.org/2003/11/swrl#> .
                @prefix var: <urn:swrl:var#> .

                :r1 a swrl:Imp ;
                    swrl:body (
                        [ a swrl:ClassAtom ; swrl:classPredicate :Branch15MinLineLoss ; swrl:argument1 var:x ]
                        [ a swrl:DatavaluedPropertyAtom ; swrl:propertyPredicate :dataTime ; swrl:argument1 var:x ; swrl:argument2 var:t ]
                    ) ;
                    swrl:head (
                        [ a swrl:DatavaluedPropertyAtom ; swrl:propertyPredicate :dataTime ; swrl:argument1 var:x ; swrl:argument2 var:t ]
                    ) .
                """;
        Map<String, Set<String>> m = SwrlDerivedProperties.fromTtlByClass(ttl);

        assertEquals(Set.of("dataTime"), propsOf(m, "Branch15MinLineLoss"), m.toString());
        assertEquals(1, m.size(), "只应有一个类归属: " + m);
    }

    @Test
    void unboundHeadSubjectFallsIntoUnscopedBucket() {
        // head 主语是常量/未在 body 绑定的变量 → 无法确定类，进空串桶（调用方按全局处理）
        String rule = "ElectricMeter(?e) ^ assetNo(?e, ?a) -> dataTime(?nobody, \"2026-01-01\")";
        Map<String, Set<String>> m = SwrlDerivedProperties.fromRuleExpressionsByClass(List.of(rule), CLASSES);
        assertTrue(m.getOrDefault("", Set.of()).contains("dataTime"), m.toString());
    }
}
