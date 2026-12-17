package com.ontomind.ontology.service.reasoning;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.reasoner.rulesys.Functor;
import org.apache.jena.reasoner.rulesys.Rule;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.vocabulary.RDF;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自连接 + builtin 规则 SPARQL hash join 求值（{@code evaluateSelfJoinRuleViaSparql}）回归测试。
 *
 * <p>覆盖新增的自连接检测、builtin → SPARQL BIND/FILTER 翻译、以及端到端求值：
 * OxiRS 前向链对自连接笛卡尔积会触发 max_bindings 守卫跳过，本路径靠 ARQ 索引/hash join 规避，
 * 使「电量下降」这类 ?r/?rPrev 同为某类且带 multiply/lessThan 的规则不再漏推。
 *
 * <p>测试通过反射调用 ReasoningService 私有方法，无 Spring/TDB2/OxiRS 依赖。
 */
class SwrlSelfJoinSparqlTest {

    private static final String NS = "http://ontomind.org/test#";

    /** 反射调用 ReasoningService 私有方法。 */
    private static Object invoke(String method, Class<?>[] paramTypes, Object... args) throws Exception {
        Method m = ReasoningService.class.getDeclaredMethod(method, paramTypes);
        m.setAccessible(true);
        return m.invoke(new ReasoningService(), args);
    }

    // ---------- isSelfJoinRule ----------

    @Test
    void isSelfJoinRuleTrueWhenTwoVarsShareClass() throws Exception {
        Rule r = Rule.parseRule("[R: (?a rdf:type <" + NS + "Reading>) (?b rdf:type <" + NS + "Reading>)"
                + " (?u <" + NS + "hasReading> ?a) (?u <" + NS + "hasReading> ?b) -> (?u <" + NS + "drop> \"y\")]");
        assertTrue((Boolean) invoke("isSelfJoinRule", new Class[]{Rule.class}, r),
                "两个变量绑同类应判为自连接");
    }

    @Test
    void isSelfJoinRuleFalseWhenSingleClassVar() throws Exception {
        Rule r = Rule.parseRule("[R: (?u rdf:type <" + NS + "User>) (?u <" + NS + "hasReading> ?r)"
                + " -> (?u <" + NS + "ok> \"y\")]");
        assertFalse((Boolean) invoke("isSelfJoinRule", new Class[]{Rule.class}, r),
                "单一类变量不应判为自连接");
    }

    // ---------- sparqlTerm ----------

    @Test
    void sparqlTermTranslatesNodes() throws Exception {
        assertEquals("?x", invoke("sparqlTerm", new Class[]{Node.class}, NodeFactory.createVariable("x")));
        assertEquals("<" + NS + "C>", invoke("sparqlTerm", new Class[]{Node.class}, NodeFactory.createURI(NS + "C")));
        assertEquals("0.5", invoke("sparqlTerm", new Class[]{Node.class}, NodeFactory.createLiteral("0.5")),
                "数值字面量应裸写以参与 SPARQL 算术");
        assertEquals("\"abc\"", invoke("sparqlTerm", new Class[]{Node.class}, NodeFactory.createLiteral("abc")));
    }

    // ---------- sparqlBuiltin ----------

    @Test
    void sparqlBuiltinProductResultLast() throws Exception {
        Functor f = new Functor("product", new Node[]{
                NodeFactory.createVariable("prev"),
                NodeFactory.createLiteral("0.5"),
                NodeFactory.createVariable("half")
        });
        assertEquals("  BIND((?prev * 0.5) AS ?half)\n",
                invoke("sparqlBuiltin", new Class[]{Functor.class}, f));
    }

    @Test
    void sparqlBuiltinLessThanFilter() throws Exception {
        Functor f = new Functor("lessThan", new Node[]{
                NodeFactory.createVariable("i"),
                NodeFactory.createVariable("half")
        });
        assertEquals("  FILTER(?i < ?half)\n",
                invoke("sparqlBuiltin", new Class[]{Functor.class}, f));
    }

    @Test
    void sparqlBuiltinUnsupportedReturnsNull() throws Exception {
        Functor f = new Functor("pow", new Node[]{
                NodeFactory.createVariable("a"),
                NodeFactory.createVariable("b"),
                NodeFactory.createVariable("r")
        });
        assertNull(invoke("sparqlBuiltin", new Class[]{Functor.class}, f),
                "不支持的 builtin 应返回 null 触发放弃");
    }

    // ---------- evaluateSelfJoinRuleViaSparql ----------

    @Test
    void evaluateSelfJoinRuleProducesExpectedDrop() throws Exception {
        // 「电量下降」的简化版：同一用户两笔读数，?r 的 current 低于 ?rPrev 的一半 → 标记 drop
        Rule r = Rule.parseRule("[R: (?u rdf:type <" + NS + "User>) (?u <" + NS + "hasReading> ?r)"
                + " (?r rdf:type <" + NS + "Reading>) (?r <" + NS + "current> ?i)"
                + " (?u <" + NS + "hasReading> ?rPrev) (?rPrev rdf:type <" + NS + "Reading>)"
                + " (?rPrev <" + NS + "current> ?prev)"
                + " product(?prev, 0.5, ?half) lessThan(?i, ?half)"
                + " -> (?u <" + NS + "abnormal> \"drop\")]");

        Model data = ModelFactory.createDefaultModel();
        Resource u1 = data.createResource(NS + "u1");
        Resource r1 = data.createResource(NS + "r1");
        Resource r2 = data.createResource(NS + "r2");
        data.add(u1, RDF.type, data.createResource(NS + "User"));
        data.add(u1, data.createProperty(NS + "hasReading"), r1);
        data.add(u1, data.createProperty(NS + "hasReading"), r2);
        data.add(r1, RDF.type, data.createResource(NS + "Reading"));
        data.add(r1, data.createProperty(NS + "current"), data.createTypedLiteral(3));
        data.add(r2, RDF.type, data.createResource(NS + "Reading"));
        data.add(r2, data.createProperty(NS + "current"), data.createTypedLiteral(10));

        Model out = (Model) invoke("evaluateSelfJoinRuleViaSparql", new Class[]{Rule.class, Model.class}, r, data);
        assertNotNull(out, "自连接 SPARQL 求值不应返回 null");
        assertTrue(out.contains(u1, ResourceFactory.createProperty(NS + "abnormal"), "drop"),
                "current=3 低于 prev=10 的一半(5)，应推出 abnormal=drop，实际: " + out);
        assertEquals(1, out.size(), "只有 (r=3, rPrev=10) 这一方向命中，另一方向(10 < 1.5)不应命中");
    }

    @Test
    void evaluateSelfJoinRuleExcludesSelfPairs() throws Exception {
        // equal 约束下 self-pair（?a==?b）也会满足，须靠 != 过滤剔除；否则会多出 c1→c1、c2→c2 两条自比较
        Rule r = Rule.parseRule("[R: (?a rdf:type <" + NS + "C>) (?a <" + NS + "val> ?v1)"
                + " (?b rdf:type <" + NS + "C>) (?b <" + NS + "val> ?v2)"
                + " ontomindEqual(?v1, ?v2)"
                + " -> (?a <" + NS + "relatedTo> ?b)]");

        Model data = ModelFactory.createDefaultModel();
        Resource c1 = data.createResource(NS + "c1");
        Resource c2 = data.createResource(NS + "c2");
        data.add(c1, RDF.type, data.createResource(NS + "C"));
        data.add(c1, data.createProperty(NS + "val"), data.createTypedLiteral(5));
        data.add(c2, RDF.type, data.createResource(NS + "C"));
        data.add(c2, data.createProperty(NS + "val"), data.createTypedLiteral(5));

        Model out = (Model) invoke("evaluateSelfJoinRuleViaSparql", new Class[]{Rule.class, Model.class}, r, data);
        assertNotNull(out);
        assertEquals(2, out.size(),
                "仅保留 c1↔c2 两个不同实例对，应剔除 c1→c1、c2→c2 两个自比较，实际: " + out);
        assertFalse(out.contains(c1, ResourceFactory.createProperty(NS + "relatedTo"), c1),
                "自比较 c1→c1 应被 != 过滤剔除");
    }

    @Test
    void findSelfJoinVarsReturnsAllSameClassVars() throws Exception {
        // 三个同类变量应全部返回（不丢第三个）
        Rule r = Rule.parseRule("[R: (?r rdf:type <" + NS + "Reading>) (?rPrev rdf:type <" + NS + "Reading>)"
                + " (?rNext rdf:type <" + NS + "Reading>) -> (?x <" + NS + "ok> \"y\")]");
        @SuppressWarnings("unchecked")
        java.util.List<String> vars = (java.util.List<String>) invoke("findSelfJoinVars", new Class[]{Rule.class}, r);
        assertNotNull(vars);
        assertEquals(3, vars.size(), "三个同类变量应全部返回: " + vars);
        assertTrue(vars.contains("r") && vars.contains("rPrev") && vars.contains("rNext"),
                "应包含全部三个变量: " + vars);
    }

    @Test
    void selfJoinDistinctFilterGeneratesPairwiseInequality() throws Exception {
        java.util.List<String> vars = java.util.List.of("r", "rPrev", "rNext");
        String filter = (String) invoke("selfJoinDistinctFilter",
                new Class[]{java.util.List.class}, vars);
        assertNotNull(filter);
        assertTrue(filter.contains("?r != ?rPrev"), "缺 r != rPrev: " + filter);
        assertTrue(filter.contains("?r != ?rNext"), "缺 r != rNext: " + filter);
        assertTrue(filter.contains("?rPrev != ?rNext"), "缺 rPrev != rNext: " + filter);
    }

    @Test
    void sparqlBuiltinStringConcatAndContains() throws Exception {
        // strConcat(result, a, b) → CONCAT(a, b)
        Functor concat = new Functor("strConcat", new Node[]{
                NodeFactory.createVariable("r"), NodeFactory.createVariable("a"), NodeFactory.createLiteral("b")
        });
        assertEquals("  BIND(CONCAT(?a, \"b\") AS ?r)\n",
                invoke("sparqlBuiltin", new Class[]{Functor.class}, concat));

        // swrlStrContains(str, substr) → CONTAINS(str, substr)
        Functor contains = new Functor("swrlStrContains", new Node[]{
                NodeFactory.createVariable("s"), NodeFactory.createLiteral("x")
        });
        assertEquals("  FILTER(CONTAINS(?s, \"x\"))\n",
                invoke("sparqlBuiltin", new Class[]{Functor.class}, contains));

        // swrlAbs(x, result) → ABS(x)
        Functor abs = new Functor("swrlAbs", new Node[]{
                NodeFactory.createVariable("x"), NodeFactory.createVariable("r")
        });
        assertEquals("  BIND(ABS(?x) AS ?r)\n",
                invoke("sparqlBuiltin", new Class[]{Functor.class}, abs));
    }

    @Test
    void sparqlBuiltinBoundLengthNot() throws Exception {
        // swrlBound(?x, ?y) → 全部绑定
        Functor bound = new Functor("swrlBound", new Node[]{
                NodeFactory.createVariable("x"), NodeFactory.createVariable("y")
        });
        assertEquals("  FILTER(BOUND(?x) && BOUND(?y))\n",
                invoke("sparqlBuiltin", new Class[]{Functor.class}, bound));

        // stringLength(?str, ?len) → STRLEN
        Functor len = new Functor("stringLength", new Node[]{
                NodeFactory.createVariable("str"), NodeFactory.createVariable("len")
        });
        assertEquals("  BIND(STRLEN(?str) AS ?len)\n",
                invoke("sparqlBuiltin", new Class[]{Functor.class}, len));

        // swrlNot(?x) → 未绑定或取 EBV 否定
        Functor not = new Functor("swrlNot", new Node[]{
                NodeFactory.createVariable("x")
        });
        assertEquals("  FILTER(!BOUND(?x) || !(?x))\n",
                invoke("sparqlBuiltin", new Class[]{Functor.class}, not));
    }
}
