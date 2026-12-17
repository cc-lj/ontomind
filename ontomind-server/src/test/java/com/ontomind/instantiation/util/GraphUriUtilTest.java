package com.ontomind.instantiation.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 命名图版本指纹工具：反复覆盖/清空不能把 __v<时间戳> 无限叠加（会撑爆 jena_model_name 列宽）。
 */
class GraphUriUtilTest {

    private static final String BASE = "http://ontomind.com/instance/zoudaizhu_1207/zoudaizhu_1207";

    @Test
    void stripVersionSuffix_removesAllLayers() {
        assertEquals(BASE, GraphUriUtil.stripVersionSuffix(BASE));
        assertEquals(BASE, GraphUriUtil.stripVersionSuffix(BASE + "__v1796610570116"));
        assertEquals(BASE, GraphUriUtil.stripVersionSuffix(
                BASE + "__v1796610570116__v1796614693145__v1796700028009"));
    }

    @Test
    void nextVersionedUri_neverAccumulates() {
        String first = GraphUriUtil.nextVersionedUri(BASE, 1000L);
        assertEquals(BASE + "__v1000", first);
        String second = GraphUriUtil.nextVersionedUri(first, 2000L);
        assertEquals(BASE + "__v2000", second, "第二次换图应替换旧指纹而不是叠加");
        assertTrue(second.length() < 250, "URI 长度应保持稳定");
    }

    @Test
    void handelsNullOrEmpty() {
        assertNull(GraphUriUtil.stripVersionSuffix(null));
        assertEquals("", GraphUriUtil.stripVersionSuffix(""));
        assertNull(GraphUriUtil.nextVersionedUri(null, 1000L));
    }
}
