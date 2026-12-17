package com.ontomind.instantiation.util;

import org.apache.jena.graph.Node;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DirectTripleLoader 单元格序列化 / 主语 IRI 构造的空白清理用例。
 *
 * <p>数据库字符串字段常见前后空格（含全角空格、不换行空格），直接拼进主语/对象 IRI
 * 会产出非法 IRI 字符。这里验证 cellText / subjectIri 自动去掉前后空白，且内部空格保留。</p>
 */
class DirectTripleLoaderTest {

    @Test
    void cellText_trimsLeadingAndTrailingWhitespace() {
        assertEquals("ABC", DirectTripleLoader.cellText("  ABC  "));
        assertEquals("ABC", DirectTripleLoader.cellText("\tABC\r\n"));
        // 全角空格与不换行空格也应去掉
        assertEquals("ABC", DirectTripleLoader.cellText("　ABC　"));
        assertEquals("ABC", DirectTripleLoader.cellText(" ABC "));
    }

    @Test
    void cellText_preservesInternalWhitespace() {
        assertEquals("AB C", DirectTripleLoader.cellText("AB C"));
        assertEquals("中 文", DirectTripleLoader.cellText("  中 文  "));
    }

    @Test
    void cellText_nonStringAndNull_unaffected() {
        assertEquals("", DirectTripleLoader.cellText(null));
        assertEquals("42", DirectTripleLoader.cellText(42));
        assertEquals("3.14", DirectTripleLoader.cellText(3.14d));
    }

    @Test
    void subjectIri_trimsPkValueIntoValidIri() {
        DirectTripleLoader.TripleMap map = new DirectTripleLoader.TripleMap();
        map.subjectPrefix = "http://example.org#Foo";
        map.idCol = "ID";

        Map<String, Object> row = Map.of("ID", "  ABC  ");
        String iri = DirectTripleLoader.subjectIri(map, row, List.of(), 1L);

        assertEquals("http://example.org#Foo_ABC", iri);
        assertFalse(iri.contains(" "), "主语 IRI 不得包含空格");
    }

    @Test
    void subjectIri_surrogateAndRowId_bypassTrim() {
        DirectTripleLoader.TripleMap map = new DirectTripleLoader.TripleMap();
        map.subjectPrefix = "http://example.org#Foo";

        // 无主键走 _row_id：直接使用行号，不经过 cellText
        map.idCol = "_row_id";
        assertEquals("http://example.org#Foo_5", DirectTripleLoader.subjectIri(map, Map.of(), List.of(), 5L));

        // 复合主键走 _pk_id 代理列：用确定性编码，不经过 cellText
        map.idCol = CompositeKeyUtil.SURROGATE_COL;
        Map<String, Object> compositeRow = Map.of("A", "x", "B", "y");
        String expected = "http://example.org#Foo_" + CompositeKeyUtil.encodeRow(compositeRow, List.of("A", "B"));
        assertEquals(expected, DirectTripleLoader.subjectIri(map, compositeRow, List.of("A", "B"), 1L));
    }

    // ==================== 带类型字面量：词法规范化 / 非法回退 ====================

    private static final String XSD = "http://www.w3.org/2001/XMLSchema#";

    @Test
    void literalNode_sqlDateTime_normalizedToXsdDateTime() {
        Node n = DirectTripleLoader.literalNode("2024-01-01 12:00:00", XSD + "dateTime");
        assertEquals(XSD + "dateTime", n.getLiteralDatatypeURI());
        assertEquals("2024-01-01T12:00:00", n.getLiteralLexicalForm());

        Node min = DirectTripleLoader.literalNode("2024-1-5 9:07", XSD + "dateTime");
        assertEquals("2024-01-05T09:07:00", min.getLiteralLexicalForm());

        Node tz = DirectTripleLoader.literalNode("2024-01-01 12:00:00+08", XSD + "dateTime");
        assertEquals("2024-01-01T12:00:00+08:00", tz.getLiteralLexicalForm());
    }

    @Test
    void literalNode_dateAndTime_normalized() {
        Node date = DirectTripleLoader.literalNode("2024/1/5 00:00:00", XSD + "date");
        assertEquals(XSD + "date", date.getLiteralDatatypeURI());
        assertEquals("2024-01-05", date.getLiteralLexicalForm());

        Node time = DirectTripleLoader.literalNode("9:07", XSD + "time");
        assertEquals("09:07:00", time.getLiteralLexicalForm());
    }

    @Test
    void literalNode_booleanVariants_normalized() {
        assertEquals("true", DirectTripleLoader.literalNode("Y", XSD + "boolean").getLiteralLexicalForm());
        assertEquals("true", DirectTripleLoader.literalNode("1", XSD + "boolean").getLiteralLexicalForm());
        assertEquals("false", DirectTripleLoader.literalNode("否", XSD + "boolean").getLiteralLexicalForm());
    }

    @Test
    void literalNode_numericLexicalEdgeCases() {
        assertEquals("1000", DirectTripleLoader.literalNode("1E+3", XSD + "decimal").getLiteralLexicalForm());
        assertEquals("123", DirectTripleLoader.literalNode("123.00", XSD + "integer").getLiteralLexicalForm());
        assertEquals("INF", DirectTripleLoader.literalNode("Infinity", XSD + "double").getLiteralLexicalForm());
    }

    @Test
    void literalNode_incompatibleLexical_fallsBackToString() {
        // ID 串不能写成 xsd:integer
        Node n = DirectTripleLoader.literalNode("JL0001", XSD + "integer");
        assertEquals(XSD + "string", n.getLiteralDatatypeURI());
        // 非法日期
        Node d = DirectTripleLoader.literalNode("0000-00-00 00:00:00", XSD + "dateTime");
        assertEquals(XSD + "string", d.getLiteralDatatypeURI());
    }

    @Test
    void literalNode_unknownXsdDatatype_fallsBackToString() {
        Node n = DirectTripleLoader.literalNode("2024-01-01", XSD + "datatime"); // 拼写错误
        assertEquals(XSD + "string", n.getLiteralDatatypeURI());
    }

    @Test
    void literalNode_knownButUnregisteredXsdType_keepsType() {
        // Jena 未注册 NMTOKENS/anyAtomicType，但它们是合法 XSD 类型，应保留类型而非回退字符串
        assertEquals(XSD + "NMTOKENS", DirectTripleLoader.literalNode("a b", XSD + "NMTOKENS").getLiteralDatatypeURI());
        assertEquals(XSD + "anyAtomicType", DirectTripleLoader.literalNode("x", XSD + "anyAtomicType").getLiteralDatatypeURI());
    }

    @Test
    void literalNode_caseVariantXsdType_canonicalized() {
        Node n = DirectTripleLoader.literalNode("2024-01-01 12:00:00", XSD + "datetime");
        assertEquals(XSD + "dateTime", n.getLiteralDatatypeURI());
    }

    @Test
    void normalizeTypedLexical_customDatatypeNotTreatedAsXsd() {
        // 自定义 datatype 的本地名与 XSD 重名时不能被按 XSD 规则改写
        assertEquals("2024-01-01 12:00:00",
                RmlEngineUtils.normalizeTypedLexical("2024-01-01 12:00:00", "http://ex/types/dateTime"));
        // rr:datatype 的 <full-IRI> 写法仍应识别为 XSD
        assertEquals("2024-01-01T12:00:00", RmlEngineUtils.normalizeTypedLexical(
                "2024-01-01 12:00:00", "<http://www.w3.org/2001/XMLSchema#dateTime>"));
    }

    @Test
    void literalNode_customDatatype_keepsCustomIri() {
        Node n = DirectTripleLoader.literalNode("abc", "http://ex/types/date");
        assertEquals("http://ex/types/date", n.getLiteralDatatypeURI());
        assertEquals("abc", n.getLiteralLexicalForm());
    }

    @Test
    void literalNode_rdfLangString_fallsBackToString() {
        Node n = DirectTripleLoader.literalNode("abc",
                "http://www.w3.org/1999/02/22-rdf-syntax-ns#langString");
        assertEquals(XSD + "string", n.getLiteralDatatypeURI());
    }

    @Test
    void literalNode_oracleNlsDateTime_parsed() {
        Node am = DirectTripleLoader.literalNode("01-JAN-24 12.00.00.000000000 AM", XSD + "dateTime");
        assertEquals(XSD + "dateTime", am.getLiteralDatatypeURI());
        assertEquals("2024-01-01T00:00:00", am.getLiteralLexicalForm());

        Node pm = DirectTripleLoader.literalNode("01-JAN-24 01.30.00 PM", XSD + "dateTime");
        assertEquals("2024-01-01T13:30:00", pm.getLiteralLexicalForm());
    }

    @Test
    void cellText_bigDecimalToPlainString() {
        assertEquals("1000", DirectTripleLoader.cellText(new java.math.BigDecimal("1E+3")));
    }

    @Test
    void literalNode_hexBinary_convertsBase64ToHex() {
        String base64 = java.util.Base64.getEncoder().encodeToString(new byte[]{0x01, 0x0f, (byte) 0xab});
        Node n = DirectTripleLoader.literalNode(base64, XSD + "hexBinary");
        assertEquals(XSD + "hexBinary", n.getLiteralDatatypeURI());
        assertEquals("010fab", n.getLiteralLexicalForm().toLowerCase());
    }

    @Test
    void literalNode_hexBinary_keepsHexAsIs() {
        Node n = DirectTripleLoader.literalNode("010FAB", XSD + "hexBinary");
        assertEquals("010FAB", n.getLiteralLexicalForm());
    }
}
