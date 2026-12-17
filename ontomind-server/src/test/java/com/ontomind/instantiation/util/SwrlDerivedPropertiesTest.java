package com.ontomind.instantiation.util;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SWRL 规则 head 推导属性解析用例：Step2 自动映射需把「由推理计算、没有源列」的数据属性
 * 从候选清单中剔除，避免被硬匹配到某列并与推理写回值互相覆盖。
 */
class SwrlDerivedPropertiesTest {

    @Test
    void fromTtl_extractsOnlyDatatypePropertyInHead() {
        String ttl = """
                @prefix : <http://x/> .
                @prefix swrl: <http://www.w3.org/2003/11/swrl#> .
                @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .

                :Rule1 a swrl:Imp ;
                    swrl:body (
                        [ a swrl:ClassAtom ; swrl:classPredicate :Order ; swrl:argument1 :x ]
                        [ a swrl:DatavaluedPropertyAtom ; swrl:propertyPredicate :amount ; swrl:argument1 :x ; swrl:argument2 :a ]
                    ) ;
                    swrl:head (
                        [ a swrl:DatavaluedPropertyAtom ; swrl:propertyPredicate :tax ; swrl:argument1 :x ; swrl:argument2 :t ]
                        [ a swrl:ClassAtom ; swrl:classPredicate :HighValue ; swrl:argument1 :x ]
                    ) .
                """;

        Set<String> derived = SwrlDerivedProperties.fromTtl(ttl);

        assertEquals(Set.of("tax"), derived, "只应识别 head 中的数据属性；body 输入属性/类原子都不算");
    }

    @Test
    void fromTtl_returnsEmptyWhenNoSwrl() {
        String ttl = "@prefix : <http://x/> . :A a <http://www.w3.org/2002/07/owl#Class> .";
        assertTrue(SwrlDerivedProperties.fromTtl(ttl).isEmpty());
    }

    @Test
    void fromTtl_handlesMissingAtomTypeGracefully() {
        // 少数生成器省略 rdf:type：没有 IndividualPropertyAtom/ClassAtom 标记时宽容按数据属性处理
        String ttl = """
                @prefix : <http://x/> .
                @prefix swrl: <http://www.w3.org/2003/11/swrl#> .
                :R a swrl:Imp ;
                    swrl:head ( [ swrl:propertyPredicate :score ] ) .
                """;

        assertEquals(Set.of("score"), SwrlDerivedProperties.fromTtl(ttl));
    }

    @Test
    void fromRuleExpressions_extractsHeadAtomsFromSurfaceSyntax() {
        Set<String> derived = SwrlDerivedProperties.fromRuleExpressions(List.of(
                "Order(?x) ^ amount(?x, ?a) -> tax(?x, ?t)",
                ":Order(?x) -> :level(?x, ?lv)"
        ));

        assertTrue(derived.contains("tax"));
        assertTrue(derived.contains("level"));
        assertFalse(derived.contains("amount"), "body 原子不应计入推导属性");
    }

    @Test
    void fromRuleExpressions_skipsAmbiguousMultiArrowLines() {
        // 一行多箭头 = 多条规则/链式规则，无法可靠区分后续规则的 body 与 head；
        // 平台本身标 needs_split，这里跳过，避免把后续规则的 body 依赖属性误当 head 结果剔除。
        assertTrue(SwrlDerivedProperties.fromRuleExpressions(List.of(
                ":A(?x) -> :b(?x, ?y) -> :c(?x, ?z)"
        )).isEmpty());
    }

    @Test
    void fromRuleExpressions_ignoresRulesWithoutArrow() {
        assertTrue(SwrlDerivedProperties.fromRuleExpressions(List.of(":A(?x) ^ :p(?x, ?y)")).isEmpty());
    }

    @Test
    void fromTtl_excludesPropertyUsedAsBothBodyAndHead() {
        String ttl = """
                @prefix : <http://x/> .
                @prefix swrl: <http://www.w3.org/2003/11/swrl#> .
                @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .

                :Rule1 a swrl:Imp ;
                    swrl:body (
                        [ a swrl:ClassAtom ; swrl:classPredicate :Order ; swrl:argument1 :x ]
                        [ a swrl:DatavaluedPropertyAtom ; swrl:propertyPredicate :amount ; swrl:argument1 :x ; swrl:argument2 :a ]
                    ) ;
                    swrl:head (
                        [ a swrl:DatavaluedPropertyAtom ; swrl:propertyPredicate :amount ; swrl:argument1 :x ; swrl:argument2 :a ]
                        [ a swrl:DatavaluedPropertyAtom ; swrl:propertyPredicate :tax ; swrl:argument1 :x ; swrl:argument2 :t ]
                    ) .
                """;

        Set<String> derived = SwrlDerivedProperties.fromTtl(ttl);
        assertEquals(Set.of("tax"), derived,
                "amount 既是规则输入又是写回目标（累积/增量），不能当纯结果剔除");
    }

    @Test
    void fromRuleExpressionsByClass_excludesPropertyUsedAsBothBodyAndHead() {
        Map<String, Set<String>> byClass = SwrlDerivedProperties.fromRuleExpressionsByClass(
                List.of("台区档案(?x) ^ meterAssetNo(?x, ?a) -> 台区档案(?x) ^ meterAssetNo(?x, ?a) ^ measurePointNo(?x, ?m)"),
                Set.of("台区档案"));

        assertEquals(Set.of("measurePointNo"), byClass.getOrDefault("台区档案", Set.of()),
                "meterAssetNo 同时出现在 body/head，是依赖属性，不能剔除");
    }

    @Test
    void fromRuleExpressionsByClass_keepsPropsUsedAsBodyInAnyRule() {
        // score 是规则1的 head，但规则2把它当输入；它仍是依赖属性，不能剔除其映射
        Map<String, Set<String>> byClass = SwrlDerivedProperties.fromRuleExpressionsByClass(List.of(
                "台区档案(?x) ^ amount(?x, ?a) -> 台区档案(?x) ^ score(?x, ?s)",
                "台区档案(?x) ^ score(?x, ?s) -> 台区档案(?x) ^ level(?x, ?l)"
        ), Set.of("台区档案"));

        assertEquals(Set.of("level"), byClass.getOrDefault("台区档案", Set.of()));
    }

    @Test
    void fromRuleExpressions_dropsHeadPropsUsedAsBodyElsewhere() {
        Set<String> derived = SwrlDerivedProperties.fromRuleExpressions(List.of(
                "Order(?x) ^ amount(?x, ?a) -> score(?x, ?s)",
                "Order(?x) ^ score(?x, ?s) -> level(?x, ?l)"
        ));
        assertFalse(derived.contains("score"), "score 在第二条规则里是依赖输入");
        assertTrue(derived.contains("level"));
    }

    @Test
    void fromRuleExpressionsByClass_excludesBodyProperties() {
        Map<String, Set<String>> byClass = SwrlDerivedProperties.fromRuleExpressionsByClass(
                List.of("台区档案(?x) ^ meterAssetNo(?x, ?a) ^ date(?x, ?d) -> 台区档案(?x) ^ measurePointNo(?x, ?m) ^ userNo(?x, ?u)"),
                Set.of("台区档案"));

        Set<String> derived = byClass.getOrDefault("台区档案", Set.of());
        assertEquals(Set.of("measurePointNo", "userNo"), derived,
                "只应包含 head 结果属性；body 依赖的 meterAssetNo/date 不能被当作推导结果");
        assertFalse(derived.contains("meterAssetNo"));
        assertFalse(derived.contains("date"));
    }

    @Test
    void isDerivedForClassOrAncestor_followsSuperClassOnlyUpwards() {
        Map<String, Set<String>> derived = Map.of("parent", Set.of("score"));
        Map<String, Set<String>> supers = Map.of("child", Set.of("parent"));

        assertTrue(SwrlDerivedProperties.isDerivedForClassOrAncestor(derived, supers, "child", "score"),
                "规则在父类上推导，子类应继承");
        assertTrue(SwrlDerivedProperties.isDerivedForClassOrAncestor(derived, supers, "parent", "score"));
        assertFalse(SwrlDerivedProperties.isDerivedForClassOrAncestor(derived, supers, "other", "score"));

        Map<String, Set<String>> derivedOnChild = Map.of("child", Set.of("score"));
        assertFalse(SwrlDerivedProperties.isDerivedForClassOrAncestor(derivedOnChild, supers, "parent", "score"),
                "规则只对子类推导时，父类的真实列不能被删");
    }

    @Test
    void findAmbiguousMultiArrowRules_detectsChains() {
        assertEquals(List.of("A(?x) -> B(?x, ?y) -> C(?x, ?z)"),
                SwrlDerivedProperties.findAmbiguousMultiArrowRules(List.of("A(?x) -> B(?x, ?y) -> C(?x, ?z)")));
        assertTrue(SwrlDerivedProperties.findAmbiguousMultiArrowRules(List.of("A(?x) -> B(?x, ?y)")).isEmpty());
    }

    @Test
    void fromTtlByClass_attributesHeadToBodyClassWithoutRemovingBodyProps() {
        String ttl = """
                @prefix : <http://x/> .
                @prefix swrl: <http://www.w3.org/2003/11/swrl#> .
                @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .

                :Rule1 a swrl:Imp ;
                    swrl:body (
                        [ a swrl:ClassAtom ; swrl:classPredicate :Order ; swrl:argument1 :x ]
                        [ a swrl:DatavaluedPropertyAtom ; swrl:propertyPredicate :amount ; swrl:argument1 :x ; swrl:argument2 :a ]
                    ) ;
                    swrl:head (
                        [ a swrl:DatavaluedPropertyAtom ; swrl:propertyPredicate :tax ; swrl:argument1 :x ; swrl:argument2 :t ]
                    ) .
                """;

        Map<String, Set<String>> byClass = SwrlDerivedProperties.fromTtlByClass(ttl);
        assertEquals(Set.of("tax"), byClass.get("order"), "按类归属键为小写类短名");
        assertFalse(byClass.values().stream().anyMatch(s -> s.contains("amount")),
                "body 输入属性不能被登记为推导结果");
    }
}
