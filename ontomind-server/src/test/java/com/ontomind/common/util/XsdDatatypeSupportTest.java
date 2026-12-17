package com.ontomind.common.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * XsdDatatypeSupport 单元测试：datatype 归一化 + 词法校验。
 */
class XsdDatatypeSupportTest {

    private static final String XSD = "http://www.w3.org/2001/XMLSchema#";

    @Test
    void normalizePrefixForm() {
        assertEquals(XSD + "integer", XsdDatatypeSupport.normalizeToIri("xsd:integer"));
        assertEquals(XSD + "integer", XsdDatatypeSupport.normalizeToIri("XSD:integer"));
        assertEquals(XSD + "integer", XsdDatatypeSupport.normalizeToIri("xsd#integer"));
    }

    @Test
    void normalizeBareForm() {
        assertEquals(XSD + "integer", XsdDatatypeSupport.normalizeToIri("integer"));
        assertEquals(XSD + "decimal", XsdDatatypeSupport.normalizeToIri("decimal"));
        assertEquals(XSD + "dateTime", XsdDatatypeSupport.normalizeToIri("datetime"));
    }

    @Test
    void normalizeFullIriPassesThrough() {
        assertEquals(XSD + "integer", XsdDatatypeSupport.normalizeToIri(XSD + "integer"));
    }

    @Test
    void normalizeUnknownReturnsNull() {
        assertNull(XsdDatatypeSupport.normalizeToIri("myCustomType"));
        assertNull(XsdDatatypeSupport.normalizeToIri(""));
        assertNull(XsdDatatypeSupport.normalizeToIri(null));
    }

    @Test
    void integerValidation() {
        String iri = XsdDatatypeSupport.normalizeToIri("xsd:integer");
        assertTrue(XsdDatatypeSupport.isValid(iri, "20"));
        assertFalse(XsdDatatypeSupport.isValid(iri, "abc"));
        assertTrue(XsdDatatypeSupport.isValid(iri, "-3"));
    }

    @Test
    void decimalValidation() {
        String iri = XsdDatatypeSupport.normalizeToIri("xsd:decimal");
        assertTrue(XsdDatatypeSupport.isValid(iri, "3.14"));
        assertFalse(XsdDatatypeSupport.isValid(iri, "abc"));
    }

    @Test
    void booleanValidation() {
        String iri = XsdDatatypeSupport.normalizeToIri("xsd:boolean");
        assertTrue(XsdDatatypeSupport.isValid(iri, "true"));
        assertTrue(XsdDatatypeSupport.isValid(iri, "false"));
        assertFalse(XsdDatatypeSupport.isValid(iri, "maybe"));
    }

    @Test
    void dateValidation() {
        String iri = XsdDatatypeSupport.normalizeToIri("xsd:date");
        assertTrue(XsdDatatypeSupport.isValid(iri, "2024-01-01"));
        assertFalse(XsdDatatypeSupport.isValid(iri, "not-a-date"));
    }

    @Test
    void unknownDatatypeFailsOpen() {
        // 自定义/未知 datatype 不做严格校验，返回 true（不阻塞）
        assertTrue(XsdDatatypeSupport.isValid("http://example.org/customType", "anything"));
    }
}
