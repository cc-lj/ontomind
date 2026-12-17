package com.ontomind.instantiation.util;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RmlEngineUtils 的实例化辅助工具用例：列级 datatype 兼容性、主体/join 列识别、类型命名空间判断。
 */
class RmlEngineUtilsTest {

    private static final String XSD_DATETIME = "xsd:dateTime";

    @Test
    void samplesCompatible_allInvalid_false() {
        List<Map<String, Object>> rows = List.of(
                Map.of("TS", "0000-00-00 00:00:00"),
                Map.of("TS", "0000-00-00 00:00:00"));
        assertFalse(RmlEngineUtils.samplesCompatible(rows, "TS", XSD_DATETIME, true));
    }

    @Test
    void samplesCompatible_someValid_true() {
        List<Map<String, Object>> rows = List.of(
                Map.of("TS", "2024-01-01 12:00:00"),
                Map.of("TS", "0000-00-00 00:00:00"));
        assertTrue(RmlEngineUtils.samplesCompatible(rows, "TS", XSD_DATETIME, true));
    }

    @Test
    void samplesCompatible_emptyOrNull_true() {
        assertTrue(RmlEngineUtils.samplesCompatible(null, "TS", XSD_DATETIME, true));
        assertTrue(RmlEngineUtils.samplesCompatible(List.of(), "TS", XSD_DATETIME, true));
        assertTrue(RmlEngineUtils.samplesCompatible(List.of(Map.of("OTHER", "x")), "TS", XSD_DATETIME, true));
    }

    @Test
    void samplesCompatible_protectedColumnCheckedWithoutTypedNormalization() {
        // 受保护列 CSV 不做类型规范化：'Y' 不会被改成 true，因此整列非法
        List<Map<String, Object>> rows = List.of(Map.of("F", "Y"));
        assertFalse(RmlEngineUtils.samplesCompatible(rows, "F", "xsd:boolean", false));
        // 普通列会先规范化为 true，仍可保留类型
        assertTrue(RmlEngineUtils.samplesCompatible(rows, "F", "xsd:boolean", true));
    }

    @Test
    void multiValuesCompatible_allInvalid_false() {
        List<Map<String, Object>> rows = List.of(Map.of("TS", "bad;worse"));
        assertFalse(RmlEngineUtils.multiValuesCompatible(rows, "TS", "semicolon", "", XSD_DATETIME));
        List<Map<String, Object>> mixed = List.of(Map.of("TS", "2024-01-01 12:00:00;bad"));
        assertTrue(RmlEngineUtils.multiValuesCompatible(mixed, "TS", "semicolon", "", XSD_DATETIME));
    }

    @Test
    void identityColumnsByTable_marksPkJoinAndCrossTableKeys() {
        Map<String, Set<String>> m = RmlEngineUtils.identityColumnsByTable(
                Map.of("t1", "ID"),
                List.of(Map.of(
                        "className", "C",
                        "sourceMatchedColumn", "FK",
                        "targetClassLabel", "D",
                        "targetMatchedColumn", "ID2")),
                List.of(Map.of(
                        "className", "C",
                        "tableName", "t2",
                        "joinKeyColumn", "K1,K2",
                        "mainKeyColumn", "M1，M2")),
                Map.of("C", "t1", "D", "t3"));
        assertTrue(m.get("t1").contains("id"), "主键列应受保护");
        assertTrue(m.get("t3").contains("id2"), "对象属性目标 join 列应受保护");
        assertTrue(m.get("t1").contains("fk"), "对象属性源 join 列应受保护");
        assertTrue(m.get("t2").containsAll(Set.of("k1", "k2")), "扩展表复合关联键列应受保护");
        assertTrue(m.get("t1").containsAll(Set.of("m1", "m2")), "主表复合关联键列应受保护");
    }

    @Test
    void canonicalXsdDatatype_onlyXsdNamespace() {
        assertEquals("xsd:dateTime", RmlEngineUtils.canonicalXsdDatatype("xsd:dateTime"));
        assertNull(RmlEngineUtils.canonicalXsdDatatype("http://ex/types/dateTime"), "自定义命名空间不应被识别为 XSD");
        assertNull(RmlEngineUtils.canonicalXsdDatatype("ex:dateTime"));
    }

    @Test
    void rmlDatatypeAttr_langString_fallsBackToString() {
        assertEquals("", RmlEngineUtils.rmlDatatypeAttr("rdf:langString", ""));
        assertEquals("", RmlEngineUtils.rmlDatatypeAttr(
                "http://www.w3.org/1999/02/22-rdf-syntax-ns#langString", ""));
    }
}
