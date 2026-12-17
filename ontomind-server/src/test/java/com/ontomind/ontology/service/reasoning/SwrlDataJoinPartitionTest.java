package com.ontomind.ontology.service.reasoning;

import com.ontomind.oxirs.grpc.Triple;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.reasoner.rulesys.Rule;
import org.apache.jena.vocabulary.RDF;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 跨主体数据属性 join 分块回归测试。
 *
 * <p>背景：「台区日线损输出电量」这类规则的 join 键是 {@code areaCode} / {@code meterAssetNo}
 * 等数据属性的值相等，没有对象属性边。若分块只沿对象属性连边，两端主体会被拆到不同批，
 * OxiRS 每批只看到半条 join → {@code final → 0 bindings}；而单条规则执行时整批发送则有结果。</p>
 */
class SwrlDataJoinPartitionTest {

    private static final String NS = "http://ontomind.org/test#";

    /** 简化自「台区日线损输出电量」：areaCode 连接日线损与快照，meterAssetNo 连接拓扑与读数。 */
    private static Rule areaLossRule() {
        return Rule.parseRule("[R: (?dl rdf:type <" + NS + "Loss>) (?dl <" + NS + "areaCode> ?area)"
                + " (?snap rdf:type <" + NS + "Snap>) (?snap <" + NS + "areaCode> ?area)"
                + " (?topo rdf:type <" + NS + "Topo>) (?topo <" + NS + "meterAssetNo> ?meter)"
                + " (?m1 rdf:type <" + NS + "Reading>) (?m1 <" + NS + "meterAssetNo> ?meter)"
                + " (?m2 rdf:type <" + NS + "Reading>) (?m2 <" + NS + "meterAssetNo> ?meter)"
                + " -> (?dl <" + NS + "outputPower> ?area)]");
    }

    @Test
    void extractDataJoinPropsFindsCrossSubjectDataKeys() {
        Set<String> props = ReasoningService.extractDataJoinProps(
                List.of(areaLossRule()), ModelFactory.createDefaultModel(), Collections.emptySet());
        assertTrue(props.contains(NS + "areaCode"), "areaCode 被两个不同主体共享，应识别为 join 键: " + props);
        assertTrue(props.contains(NS + "meterAssetNo"), "meterAssetNo 被三个主体共享，应识别为 join 键: " + props);
        assertFalse(props.contains(NS + "outputPower"), "head 属性不应进 join 键: " + props);
        assertFalse(props.contains(NS + "area"), "变量名不是属性: " + props);
    }

    @Test
    void projectionComponentsUnionSubjectsSharingDataValue() {
        Model m = ModelFactory.createDefaultModel();
        var dl = m.createResource(NS + "dl1");
        var snap = m.createResource(NS + "snap1");
        var other = m.createResource(NS + "x1");
        var areaCode = m.createProperty(NS + "areaCode");
        dl.addProperty(areaCode, "A1");
        snap.addProperty(areaCode, "A1");
        other.addProperty(areaCode, "B1");
        Set<String> projected = new LinkedHashSet<>(List.of(dl.getURI(), snap.getURI(), other.getURI()));

        Map<String, List<String>> withoutJoin = ReasoningService.buildProjectionComponents(
                m, projected, Collections.emptySet());
        assertNotEquals(rootOf(withoutJoin, dl.getURI()), rootOf(withoutJoin, snap.getURI()),
                "不传数据 join 键时，无对象属性边的两端应各自独立");

        Map<String, List<String>> withJoin = ReasoningService.buildProjectionComponents(
                m, projected, Collections.emptySet(), Set.of(NS + "areaCode"));
        assertEquals(rootOf(withJoin, dl.getURI()), rootOf(withJoin, snap.getURI()),
                "共享 areaCode 的两端应在同一分量");
        assertNotEquals(rootOf(withJoin, dl.getURI()), rootOf(withJoin, other.getURI()),
                "areaCode 不同的实例不应被合并");
    }

    @Test
    void classConstrainedJoinDoesNotMergeUnrelatedClasses() {
        // 规则只在 A、B 之间按 code join；C 也有同名 code，但不应被并入同一分量
        Rule rule = Rule.parseRule("[R: (?a rdf:type <" + NS + "A>) (?a <" + NS + "code> ?c)"
                + " (?b rdf:type <" + NS + "B>) (?b <" + NS + "code> ?c)"
                + " -> (?a <" + NS + "out> ?c)]");
        ReasoningService.DataJoinSpec spec = ReasoningService.extractDataJoinSpec(
                List.of(rule), ModelFactory.createDefaultModel(), Collections.emptySet());
        assertTrue(spec.predClassSets.containsKey(NS + "code"), "应识别 code join: " + spec.predClassSets);

        Model m = ModelFactory.createDefaultModel();
        var a = m.createResource(NS + "a1");
        var b = m.createResource(NS + "b1");
        var c = m.createResource(NS + "c1");
        var code = m.createProperty(NS + "code");
        a.addProperty(RDF.type, m.createResource(NS + "A"));
        b.addProperty(RDF.type, m.createResource(NS + "B"));
        c.addProperty(RDF.type, m.createResource(NS + "C"));
        a.addProperty(code, "X");
        b.addProperty(code, "X");
        c.addProperty(code, "X");
        Set<String> projected = new LinkedHashSet<>(List.of(a.getURI(), b.getURI(), c.getURI()));

        Map<String, List<String>> constrained = ReasoningService.buildProjectionComponents(
                m, projected, Collections.emptySet(), spec);
        assertEquals(rootOf(constrained, a.getURI()), rootOf(constrained, b.getURI()),
                "规则内的 A/B 应因 code join 合并");
        assertNotEquals(rootOf(constrained, a.getURI()), rootOf(constrained, c.getURI()),
                "规则外的 C 不应被 code 值合并进来（否则会重新形成全库巨分量）");

        // 旧 Set 入口 = 无类约束通配，C 也会被合并（保留兼容行为）
        Map<String, List<String>> wildcard = ReasoningService.buildProjectionComponents(
                m, projected, Collections.emptySet(), Set.of(NS + "code"));
        assertEquals(rootOf(wildcard, a.getURI()), rootOf(wildcard, c.getURI()),
                "通配入口保持旧行为：同值即合并");
    }

    @Test
    void fullPathDatePartitionKeepsDayAtomicAndOverlaps() throws Exception {
        List<Triple> triples = new ArrayList<>();
        addDatedSubject(triples, "a1", "2026-11-20", "root");
        addDatedSubject(triples, "a2", "2026-11-20", "root");
        addDatedSubject(triples, "b1", "2026-11-21", "root");
        addDatedSubject(triples, "c1", "2026-11-22", "root");
        addDatedSubject(triples, "d1", "2026-11-23", "root");
        String rdfType = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
        triples.add(uriTriple(NS + "root", rdfType, NS + "Root"));
        triples.add(literalTriple(NS + "root", NS + "date", "2026-11-20"));
        // 总量 2 + 5×4 = 22 条 > 单批上限 20，必须日期分区（不能触发「整分量可单批」短路）。
        // 第一天恰好 10 条（日目标 = 上限一半），之后每天只放 1 个主体，避免单日内再被拆批。
        List<Set<String>> skips = new ArrayList<>();
        List<List<Triple>> batches = buildSubjectBatchesWithSkips(
                triples, Set.of(NS + "hasRoot"), skips, 20);

        assertTrue(sameBatch(batches, NS + "a1", NS + "a2"),
                "同一天的两个主体应留在同一批，不能被 subject 顺序拆开");
        assertTrue(sameBatch(batches, NS + "a1", NS + "b1"),
                "跨天边界应把前一天重叠进下一批，保证 D/D+1 规则可见");
        assertEquals(batches.size(), skips.size(), "skip 集应与批次一一对应");

        int b1Batch = batchIndexOf(batches, NS + "b1");
        assertTrue(b1Batch >= 0, "应找到包含 b1 的批次");
        assertTrue(skips.get(b1Batch).contains(NS + "a1"),
                "重叠批的 skip 集应包含前一天主体，聚合结果需跳过以免重复求和");
    }

    @Test
    void fullPathWholeComponentFittingSingleBatchSkipsDateSplit() throws Exception {
        // 分量总量 ≤ 单批上限，即使带日期也不能按天半预算拆批（跨天 join 配对会被拆断）。
        List<Triple> triples = new ArrayList<>();
        addDatedSubject(triples, "a1", "2026-11-20", "root");
        addDatedSubject(triples, "a2", "2026-11-20", "root");
        addDatedSubject(triples, "b1", "2026-11-21", "root");
        String rdfType = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
        triples.add(uriTriple(NS + "root", rdfType, NS + "Root"));
        triples.add(literalTriple(NS + "root", NS + "date", "2026-11-20"));

        List<Set<String>> skips = new ArrayList<>();
        // 总量 14 条 ≤ 上限 20（> 半预算 10）：应整批发送，不拆批、无重叠 skip。
        List<List<Triple>> batches = buildSubjectBatchesWithSkips(
                triples, Set.of(NS + "hasRoot"), skips, 20);

        assertEquals(1, batches.size(), "整分量可放进单批时不应按日期拆批");
        assertEquals(14, batches.get(0).size(), "单批应包含全部三元组");
        assertTrue(sameBatch(batches, NS + "a1", NS + "b1"), "跨天主体必须仍在同一批");
        assertTrue(skips.get(0).isEmpty(), "未拆批不应产生重叠 skip 集");
    }

    @Test
    void perRuleAttributionDropsTriplesNotInFinalInferred() throws Exception {
        ReasoningService svc = new ReasoningService();
        Resource s = ResourceFactory.createResource(NS + "inst1");
        Property p = ResourceFactory.createProperty(NS + "score");
        Model finalInferred = ModelFactory.createDefaultModel();
        finalInferred.add(s, p, ResourceFactory.createTypedLiteral(15));
        Model candidate = ModelFactory.createDefaultModel();
        candidate.add(s, p, ResourceFactory.createTypedLiteral(15));   // 存活
        candidate.add(s, p, ResourceFactory.createTypedLiteral(99));   // 被块内去重丢弃
        candidate.add(ResourceFactory.createResource(NS + "inst2"), p,
                ResourceFactory.createTypedLiteral(7));                 // 被过滤/未进最终集

        Map<String, Model> blockPerRule = new java.util.LinkedHashMap<>();
        blockPerRule.put("ruleA", candidate);
        Map<String, Model> acc = new java.util.LinkedHashMap<>();
        Method m = ReasoningService.class.getDeclaredMethod(
                "mergePerRuleAfterNormalization", Map.class, Model.class, Map.class);
        m.setAccessible(true);
        m.invoke(svc, blockPerRule, finalInferred, acc);

        assertEquals(1, acc.get("ruleA").size(), "逐规则命中只应保留最终 inferredModel 中的三元组");
        assertEquals(s, acc.get("ruleA").listStatements().nextStatement().getSubject());
    }

    @Test
    void reducedRuleModelKeepsRelevantAndSubclassInstances() throws Exception {
        String owlClass = "http://www.w3.org/2002/07/owl#Class";
        String subClassOf = "http://www.w3.org/2000/01/rdf-schema#subClassOf";
        String rdfsLabel = "http://www.w3.org/2000/01/rdf-schema#label";
        Model src = ModelFactory.createDefaultModel();
        Resource a = src.createResource(NS + "A");
        Resource b = src.createResource(NS + "B");
        Resource c = src.createResource(NS + "C");
        src.add(a, RDF.type, src.createResource(owlClass));
        src.add(b, RDF.type, src.createResource(owlClass));
        src.add(b, src.createProperty(subClassOf), a);
        Resource y = src.createResource(NS + "y");
        Resource x = src.createResource(NS + "x");
        y.addProperty(RDF.type, b);
        y.addProperty(src.createProperty(NS + "p"), "v");
        x.addProperty(RDF.type, c);
        x.addProperty(src.createProperty(rdfsLabel), "irrelevant-label");
        Rule rule = Rule.parseRule("[R: (?y rdf:type <" + NS + "A>) (?y <" + NS + "p> ?v)"
                + " -> (?y rdf:type <" + NS + "D>)]");

        ReasoningService svc = new ReasoningService();
        Method m = ReasoningService.class.getDeclaredMethod("buildReducedRuleModelFromTdb2",
                Model.class, List.class, Set.class, Set.class);
        m.setAccessible(true);
        Model reduced = (Model) m.invoke(svc, src, List.of(rule), Set.of(), Set.of());

        assertTrue(reduced.contains(y, RDF.type, b), "body 类 A 的子类 B 实例应保留");
        assertTrue(reduced.contains(y, src.createProperty(NS + "p"), "v"));
        assertTrue(reduced.contains(a, RDF.type, src.createResource(owlClass)), "schema 子图应保留");
        assertTrue(reduced.contains(b, src.createProperty(subClassOf), a), "TBox 公理应保留");
        assertFalse(reduced.contains(x, RDF.type, c), "无关类实例应被裁掉");
        assertFalse(reduced.contains(x, src.createProperty(rdfsLabel), (RDFNode) null),
                "无关实例的 rdfs:label 不应被整图带入");
    }

    @Test
    void detectDateWindowFromDateAddConstants() throws Exception {
        Method detect = ReasoningService.class.getDeclaredMethod("detectDateWindowDays", String.class);
        detect.setAccessible(true);
        assertEquals(7, detect.invoke(new ReasoningService(),
                "[R: (?x <p> ?d) dateAdd(?d, 7, \"days\", ?n) -> (?x <q> ?n)]"));
        assertEquals(7, detect.invoke(new ReasoningService(),
                "[R: (?x <p> ?d) dateAdd(?d, 1, \"weeks\", ?n) -> (?x <q> ?n)]"));
        assertEquals(1, detect.invoke(new ReasoningService(),
                "[R: (?x <p> ?d) dateAdd(?d, -1, \"days\", ?n) -> (?x <q> ?n)]"));
        assertEquals(1, detect.invoke(new ReasoningService(),
                "[R: (?x <p> ?d) dateAdd(?d, \"1\"^^xsd:long, \"days\", ?n) -> (?x <q> ?n)]"));
        assertEquals(0, detect.invoke(new ReasoningService(),
                "[R: (?x <p> ?d) -> (?x <q> ?d)]"));
    }

    @Test
    void dayKeyHelpersForDatePartitioning() throws Exception {
        Method dayKeyOf = ReasoningService.class.getDeclaredMethod("dayKeyOf", String.class);
        dayKeyOf.setAccessible(true);
        assertEquals("2026-11-21", dayKeyOf.invoke(null, "2026-11-21T00:00:00"));
        assertEquals("2026-11-21", dayKeyOf.invoke(null, "2026-11-21"));
        assertNull(dayKeyOf.invoke(null, "not-a-date"));
        assertNull(dayKeyOf.invoke(null, "2026/11/21"));

        Method isDateLike = ReasoningService.class.getDeclaredMethod(
                "isDateLikePredicate", String.class, List.class);
        isDateLike.setAccessible(true);
        List<String> patterns = List.of("date", "time");
        assertEquals(Boolean.TRUE, isDateLike.invoke(null, NS + "archiveDate", patterns));
        assertEquals(Boolean.TRUE, isDateLike.invoke(null, NS + "dataTime", patterns));
        assertEquals(Boolean.FALSE, isDateLike.invoke(null, NS + "areaCode", patterns));
    }

    @Test
    void buildSubjectBatchesRespectsClassConstrainedJoin() throws Exception {
        Rule rule = Rule.parseRule("[R: (?a rdf:type <" + NS + "A>) (?a <" + NS + "code> ?c)"
                + " (?b rdf:type <" + NS + "B>) (?b <" + NS + "code> ?c)"
                + " -> (?a <" + NS + "out> ?c)]");
        ReasoningService.DataJoinSpec spec = ReasoningService.extractDataJoinSpec(
                List.of(rule), ModelFactory.createDefaultModel(), Collections.emptySet());

        List<Triple> triples = new ArrayList<>();
        addTypedAnchor(triples, "a1", "A", "p1");
        addTypedAnchor(triples, "b1", "B", "p2");
        addTypedAnchor(triples, "c1", "C", "p3");
        triples.add(literalTriple(NS + "a1", NS + "code", "X"));
        triples.add(literalTriple(NS + "b1", NS + "code", "X"));
        triples.add(literalTriple(NS + "c1", NS + "code", "X"));

        List<List<Triple>> constrained = buildSubjectBatches(triples, Set.of(NS + "hasX"), spec);
        assertTrue(sameBatch(constrained, NS + "a1", NS + "b1"),
                "规则内 A/B 应同批，OxiRS 才能完成 code join");
        assertFalse(sameBatch(constrained, NS + "a1", NS + "c1"),
                "规则外的 C 不应被并进同一批（避免巨分量被硬切）");

        List<List<Triple>> wildcard = buildSubjectBatches(triples, Set.of(NS + "hasX"), Set.of(NS + "code"));
        assertTrue(sameBatch(wildcard, NS + "a1", NS + "c1"),
                "旧通配入口保持原行为：同值即合并");
    }

    @Test
    void buildSubjectBatchesKeepsDataJoinPartnersInSameBatch() throws Exception {
        // 两端分别通过对象属性 hasX 挂在两个不同分量上（模拟真实数据里的 TransformerArea / User 边），
        // 只有数据属性 areaCode 能把它们连起来。不开数据 join 合并时会被拆进不同批。
        List<Triple> triples = new ArrayList<>();
        triples.add(literalTriple(NS + "dl1", NS + "areaCode", "A1"));
        triples.add(uriTriple(NS + "dl1", NS + "hasX", NS + "a1"));
        triples.add(uriTriple(NS + "a1", "http://www.w3.org/1999/02/22-rdf-syntax-ns#type", NS + "Anchor"));
        triples.add(literalTriple(NS + "snap1", NS + "areaCode", "A1"));
        triples.add(uriTriple(NS + "snap1", NS + "hasX", NS + "b1"));
        triples.add(uriTriple(NS + "b1", "http://www.w3.org/1999/02/22-rdf-syntax-ns#type", NS + "Anchor"));

        List<List<Triple>> withoutJoin = buildSubjectBatches(triples, Set.of(NS + "hasX"), Collections.emptySet());
        assertFalse(sameBatch(withoutJoin, NS + "dl1", NS + "snap1"),
                "仅按对象属性分块时 dl/snap 应在不同批（复现 0 bindings）");

        List<List<Triple>> withJoin = buildSubjectBatches(
                triples, Set.of(NS + "hasX"), Set.of(NS + "areaCode"));
        assertTrue(sameBatch(withJoin, NS + "dl1", NS + "snap1"),
                "共享 areaCode 的 dl/snap 必须在同一批，否则 OxiRS 只会看到半条 join");
    }

    /** 反射调用私有 buildSubjectBatches，并给未由 Spring 注入的批量上限/字节预算赋兜底值。 */
    private static List<List<Triple>> buildSubjectBatches(
            List<Triple> triples, Set<String> bodyObjProps, Set<String> joinDataProps) throws Exception {
        ReasoningService svc = newReasoningServiceWithBatchDefaults();
        Method m = ReasoningService.class.getDeclaredMethod("buildSubjectBatches",
                List.class, Set.class, Set.class, java.util.function.BiConsumer.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<List<Triple>> batches = (List<List<Triple>>) m.invoke(svc, triples, bodyObjProps, joinDataProps, null);
        return batches;
    }

    /** 带类约束的 join 规格入口。 */
    private static List<List<Triple>> buildSubjectBatches(
            List<Triple> triples, Set<String> bodyObjProps, ReasoningService.DataJoinSpec spec) throws Exception {
        ReasoningService svc = newReasoningServiceWithBatchDefaults();
        Method m = ReasoningService.class.getDeclaredMethod("buildSubjectBatches",
                List.class, Set.class, ReasoningService.DataJoinSpec.class, java.util.function.BiConsumer.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<List<Triple>> batches = (List<List<Triple>>) m.invoke(svc, triples, bodyObjProps, spec, null);
        return batches;
    }

    private static List<List<Triple>> buildSubjectBatchesWithSkips(
            List<Triple> triples, Set<String> bodyObjProps, List<Set<String>> skips, int maxTriples) throws Exception {
        ReasoningService svc = new ReasoningService();
        setField(svc, "maxTriplesPerBatch", maxTriples);
        setField(svc, "maxBlockBytes", 56L * 1024 * 1024);
        setField(svc, "dateBlockOverlapDays", 1);
        Method m = ReasoningService.class.getDeclaredMethod("buildSubjectBatches",
                List.class, Set.class, ReasoningService.DataJoinSpec.class,
                java.util.function.BiConsumer.class, List.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<List<Triple>> batches = (List<List<Triple>>) m.invoke(
                svc, triples, bodyObjProps, null, null, skips);
        return batches;
    }

    private static void addDatedSubject(List<Triple> triples, String subject, String day, String root) {
        String rdfType = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
        triples.add(uriTriple(NS + subject, rdfType, NS + "Loss"));
        triples.add(literalTriple(NS + subject, NS + "date", day));
        triples.add(literalTriple(NS + subject, NS + "v", "1"));
        triples.add(uriTriple(NS + subject, NS + "hasRoot", NS + root));
    }

    private static int batchIndexOf(List<List<Triple>> batches, String subject) {
        for (int i = 0; i < batches.size(); i++) {
            for (Triple t : batches.get(i)) {
                if (subject.equals(t.getSubject())) return i;
            }
        }
        return -1;
    }

    private static ReasoningService newReasoningServiceWithBatchDefaults() throws Exception {
        ReasoningService svc = new ReasoningService();
        setField(svc, "maxTriplesPerBatch", 1000);
        setField(svc, "maxBlockBytes", 56L * 1024 * 1024);
        return svc;
    }

    /** 主体加 rdf:type + hasX 锚点（把主体挂进独立对象属性分量，避免进 globalContext）。 */
    private static void addTypedAnchor(List<Triple> triples, String subject, String type, String anchor) {
        String rdfType = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
        triples.add(uriTriple(NS + subject, rdfType, NS + type));
        triples.add(uriTriple(NS + subject, NS + "hasX", NS + anchor));
        triples.add(uriTriple(NS + anchor, rdfType, NS + "Anchor"));
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = ReasoningService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    /** 是否存在某一批同时包含两个主体（日期重叠时同一主体可能出现在多批，需按「存在」判断）。 */
    private static boolean sameBatch(List<List<Triple>> batches, String s1, String s2) {
        for (List<Triple> b : batches) {
            Set<String> subjects = new LinkedHashSet<>();
            for (Triple t : b) subjects.add(t.getSubject());
            if (subjects.contains(s1) && subjects.contains(s2)) return true;
        }
        return false;
    }

    private static String rootOf(Map<String, List<String>> components, String uri) {
        for (Map.Entry<String, List<String>> e : components.entrySet()) {
            if (e.getValue().contains(uri)) return e.getKey();
        }
        fail("未找到主体: " + uri);
        return null;
    }

    private static Triple literalTriple(String s, String p, String o) {
        return Triple.newBuilder().setSubject(s).setPredicate(p).setObject(o).setIsLiteral(true).build();
    }

    private static Triple uriTriple(String s, String p, String o) {
        return Triple.newBuilder().setSubject(s).setPredicate(p).setObject(o).setIsLiteral(false).build();
    }
}
