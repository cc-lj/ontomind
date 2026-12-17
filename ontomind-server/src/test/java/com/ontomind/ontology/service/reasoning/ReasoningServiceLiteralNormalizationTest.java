package com.ontomind.ontology.service.reasoning;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TDB2 装载前的字面量统一规范化用例（{@code normalizeLiteralNode}）。
 *
 * <p>覆盖三类历史问题：
 * <ul>
 *   <li>整数类型混入小数点/科学计数法（Turtle {@code 5.0}、JDBC {@code 1E3}）；</li>
 *   <li>temporal 无时区被误降级、time 带时区/分钟精度处理；</li>
 *   <li>其它 XSD 类型词法非法（{@code "12%"^^xsd:double}、奇数长度 hexBinary）落库后查询期抛格式异常。</li>
 * </ul>
 * 返回 null 表示无需改写；返回与入参相等的节点同样视为未改写（调用方按 equals 判断）。</p>
 */
class ReasoningServiceLiteralNormalizationTest {

    private static final String XSD = "http://www.w3.org/2001/XMLSchema#";

    private static Node normalize(Node o) throws Exception {
        Method m = ReasoningService.class.getDeclaredMethod(
                "normalizeLiteralNode", Node.class, boolean.class);
        m.setAccessible(true);
        return (Node) m.invoke(null, o, false);
    }

    private static Node literal(String lex, String dtUri) {
        return NodeFactory.createLiteralDT(lex, NodeFactory.getType(dtUri));
    }

    /** RDF 1.1 下纯字符串字面量的 datatype 就是 xsd:string（Jena 5 亦返回 xsd:string）。 */
    private static boolean isPlainString(Node n) {
        String dt = n.getLiteralDatatypeURI();
        return dt == null || (XSD + "string").equals(dt);
    }

    /** 未改写 = 返回 null 或返回与原节点相等的节点（调用方不会替换）。 */
    private static void assertUntouched(Node original) throws Exception {
        Node n = normalize(original);
        assertTrue(n == null || n.equals(original), "不应改写: " + original + " -> " + n);
    }

    @Test
    void integerWithDecimalPointBecomesDecimal() throws Exception {
        Node n = normalize(literal("5.0", XSD + "integer"));
        assertNotNull(n);
        assertEquals(XSD + "decimal", n.getLiteralDatatypeURI());
        assertEquals("5.0", n.getLiteralLexicalForm());
    }

    @Test
    void integerWithExponentBecomesDecimal() throws Exception {
        Node n = normalize(literal("1E3", XSD + "int"));
        assertNotNull(n);
        assertEquals(XSD + "decimal", n.getLiteralDatatypeURI());
        assertEquals("1000", n.getLiteralLexicalForm());
    }

    @Test
    void nonNumericIntegerIsDegradedToString() throws Exception {
        Node n = normalize(literal("设备A", XSD + "integer"));
        assertNotNull(n);
        assertTrue(isPlainString(n), "非法整数字面量应降级为字符串: " + n);
        assertEquals("设备A", n.getLiteralLexicalForm());
    }

    @Test
    void validIntegerIsUntouched() throws Exception {
        assertUntouched(literal("+42", XSD + "integer"));
    }

    @Test
    void doubleSpecialValuesAreKept() throws Exception {
        assertUntouched(literal("INF", XSD + "double"));
        assertUntouched(literal("-INF", XSD + "double"));
        assertUntouched(literal("NaN", XSD + "float"));
    }

    @Test
    void invalidDoubleIsDegradedToString() throws Exception {
        assertTrue(isPlainString(normalize(literal("12%", XSD + "double"))));
    }

    @Test
    void booleanOneStaysTyped() throws Exception {
        assertUntouched(literal("1", XSD + "boolean"));
        assertUntouched(literal("0", XSD + "boolean"));
    }

    @Test
    void dateWithTimezoneIsKept() throws Exception {
        assertUntouched(literal("2026-11-21+08:00", XSD + "date"));
    }

    @Test
    void timeMinutePrecisionGetsSeconds() throws Exception {
        Node n = normalize(literal("10:00", XSD + "time"));
        assertNotNull(n);
        assertEquals("10:00:00", n.getLiteralLexicalForm());
        assertEquals(XSD + "time", n.getLiteralDatatypeURI());
    }

    @Test
    void timeWithTimezoneIsKept() throws Exception {
        assertUntouched(literal("10:00:00+08:00", XSD + "time"));
    }

    @Test
    void invalidHexBinaryIsDegradedToString() throws Exception {
        assertTrue(isPlainString(normalize(literal("ABC", XSD + "hexBinary"))));
        assertUntouched(literal("0A0B", XSD + "hexBinary"));
    }

    @Test
    void decimalWithExponentIsDegradedToString() throws Exception {
        assertTrue(isPlainString(normalize(literal("1E3", XSD + "decimal"))),
                "xsd:decimal 不允许科学计数法");
    }

    @Test
    void outOfRangeByteIsDegradedToString() throws Exception {
        assertTrue(isPlainString(normalize(literal("999", XSD + "byte"))));
        assertUntouched(literal("127", XSD + "byte"));
    }

    @Test
    void plainStringIsUntouched() throws Exception {
        assertNull(normalize(NodeFactory.createLiteralString("2026-11-21T00:00:00")));
    }

    @Test
    void sanitizeModelKeepsDateTimeAndDegradesInvalid() throws Exception {
        ReasoningService svc = new ReasoningService();
        Method m = ReasoningService.class.getDeclaredMethod("sanitizeLiteralsForLoad", Model.class);
        m.setAccessible(true);

        Model model = ModelFactory.createDefaultModel();
        Resource s = model.createResource("http://x/s");
        Property ok = model.createProperty("http://x/ok");
        Property bad = model.createProperty("http://x/bad");
        Property dotted = model.createProperty("http://x/dotted");
        model.add(s, ok, model.createTypedLiteral("2026-11-21T00:00:00", XSD + "dateTime"));
        model.add(s, bad, model.createTypedLiteral("12%", XSD + "double"));
        model.add(s, dotted, model.createTypedLiteral("5.0", XSD + "integer"));

        assertTrue((int) m.invoke(svc, model) >= 2);

        assertEquals(XSD + "dateTime",
                model.listStatements(s, ok, (RDFNode) null).next().getLiteral().getDatatypeURI(),
                "合法无时区 dateTime 不能被降级");
        assertEquals(XSD + "string",
                model.listStatements(s, bad, (RDFNode) null).next().getLiteral().getDatatypeURI(),
                "非法 double 必须降级字符串");
        Literal d = model.listStatements(s, dotted, (RDFNode) null).next().getLiteral();
        assertEquals(XSD + "decimal", d.getDatatypeURI());
        assertEquals("5.0", d.getLexicalForm());
    }
}
