package com.ontomind.ontology.service.reasoning;

import org.apache.jena.graph.Node;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 装载 sink 的 temporal 字面量规范化用例。
 *
 * <p>历史缺陷：{@code normalizeTemporalLiteral} 对 xsd:dateTime 无条件调用
 * {@link java.time.OffsetDateTime#parse(CharSequence)}，而 {@code tdb2.datetime.append-beijing-offset}
 * 默认关闭时不会补时区，无时区的本地时间必然解析失败 → 字面量被降级成 xsd:string。
 * 表现为「本体声明 xsd:dateTime、映射 rr:datatype 也是 xsd:dateTime，落库查询却是 string」。</p>
 */
class ReasoningServiceTemporalLiteralTest {

    private static final String XSD_DATETIME = "http://www.w3.org/2001/XMLSchema#dateTime";
    private static final String XSD_DATE = "http://www.w3.org/2001/XMLSchema#date";

    private static Node normalize(String lex, String dtUri, boolean appendBeijingOffset) throws Exception {
        Method m = ReasoningService.class.getDeclaredMethod(
                "normalizeTemporalLiteral", String.class, String.class, boolean.class);
        m.setAccessible(true);
        return (Node) m.invoke(null, lex, dtUri, appendBeijingOffset);
    }

    @Test
    void naiveDateTimeKeepsTypeWhenOffsetDisabled() throws Exception {
        Node n = normalize("2026-11-21T00:00:00", XSD_DATETIME, false);
        assertNotNull(n, "无时区的本地 xsd:dateTime 是合法词法，不能降级成字符串");
        assertTrue(n.isLiteral());
        assertEquals(XSD_DATETIME, n.getLiteralDatatypeURI());
        assertEquals("2026-11-21T00:00:00", n.getLiteralLexicalForm());
    }

    @Test
    void naiveDateTimeAppendsBeijingOffsetWhenEnabled() throws Exception {
        Node n = normalize("2026-11-21T00:00:00", XSD_DATETIME, true);
        assertNotNull(n);
        assertEquals("2026-11-21T00:00:00+08:00", n.getLiteralLexicalForm());
        assertEquals(XSD_DATETIME, n.getLiteralDatatypeURI());
    }

    @Test
    void existingOffsetIsNotDuplicated() throws Exception {
        Node n = normalize("2026-11-21T00:00:00+08:00", XSD_DATETIME, true);
        assertNotNull(n);
        assertEquals("2026-11-21T00:00:00+08:00", n.getLiteralLexicalForm());
    }

    @Test
    void shortTimezoneIsExpanded() throws Exception {
        Node n = normalize("2026-11-21T00:00:00+08", XSD_DATETIME, false);
        assertNotNull(n);
        assertEquals("2026-11-21T00:00:00+08:00", n.getLiteralLexicalForm());
        assertEquals(XSD_DATETIME, n.getLiteralDatatypeURI());
    }

    @Test
    void dateTimeStampKeepsDeclaredType() throws Exception {
        String stamp = XSD_DATETIME + "Stamp";
        Node n = normalize("2026-11-21T00:00:00+08:00", stamp, false);
        assertNotNull(n);
        assertEquals(stamp, n.getLiteralDatatypeURI(), "dateTimeStamp 不能被悄悄降成 dateTime");
        // 无时区 + 开关打开 → 补时区后仍是 dateTimeStamp
        Node n2 = normalize("2026-11-21T00:00:00", stamp, true);
        assertNotNull(n2);
        assertEquals("2026-11-21T00:00:00+08:00", n2.getLiteralLexicalForm());
        assertEquals(stamp, n2.getLiteralDatatypeURI());
    }

    @Test
    void sqlStyleSpaceAndMinutePrecisionAreNormalized() throws Exception {
        assertEquals("2026-11-21T00:00:00",
                normalize("2026-11-21 00:00:00", XSD_DATETIME, false).getLiteralLexicalForm());
        assertEquals("2026-11-21T00:00:00",
                normalize("2026-11-21T00:00", XSD_DATETIME, false).getLiteralLexicalForm());
    }

    @Test
    void invalidTemporalStillDemotesToNull() throws Exception {
        assertNull(normalize("设备A", XSD_DATETIME, false), "非法时间串仍应降级（调用方转 xsd:string）");
        assertNull(normalize("", XSD_DATETIME, false));
    }

    @Test
    void naiveDateIsUnaffected() throws Exception {
        Node n = normalize("2026-11-21", XSD_DATE, false);
        assertNotNull(n);
        assertEquals(XSD_DATE, n.getLiteralDatatypeURI());
    }
}
