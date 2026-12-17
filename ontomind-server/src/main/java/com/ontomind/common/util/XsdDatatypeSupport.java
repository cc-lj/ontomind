package com.ontomind.common.util;

import org.apache.jena.datatypes.RDFDatatype;
import org.apache.jena.datatypes.TypeMapper;

import java.util.Locale;
import java.util.Map;

/**
 * XSD datatype 归一化与词法校验（供 {@code knowledge_update} facts 的 datatype 字段使用）。
 * <p>
 * LLM 给的 datatype 可能是 {@code "xsd:integer"} / {@code "integer"} / 完整 IRI 等多种写法，
 * 统一归一化成完整 IRI 供 {@code createTypedLiteral} 使用；词法校验走 Jena TypeMapper 的
 * {@code isValid}（非法词法如 xsd:integer + "abc" 判 false，写前拒绝）。
 */
public final class XsdDatatypeSupport {

    private static final String XSD = "http://www.w3.org/2001/XMLSchema#";

    /** 常用短名 → 完整 XSD IRI（键统一小写）。 */
    private static final Map<String, String> SHORT_TO_IRI = Map.ofEntries(
            Map.entry("string", XSD + "string"),
            Map.entry("integer", XSD + "integer"),
            Map.entry("int", XSD + "int"),
            Map.entry("long", XSD + "long"),
            Map.entry("short", XSD + "short"),
            Map.entry("byte", XSD + "byte"),
            Map.entry("decimal", XSD + "decimal"),
            Map.entry("double", XSD + "double"),
            Map.entry("float", XSD + "float"),
            Map.entry("boolean", XSD + "boolean"),
            Map.entry("date", XSD + "date"),
            Map.entry("datetime", XSD + "dateTime"),
            Map.entry("time", XSD + "time"),
            Map.entry("anyuri", XSD + "anyURI"),
            Map.entry("token", XSD + "token")
    );

    private XsdDatatypeSupport() {}

    /**
     * 把 datatype 字符串归一化为完整 IRI；无法识别返回 null（调用方按 plain literal 处理，不阻塞）。
     * <p>支持：完整 IRI、"xsd:integer"、"xsd#integer"、"XSD:integer"、"integer" 等写法。</p>
     */
    public static String normalizeToIri(String datatype) {
        if (datatype == null) return null;
        String t = datatype.trim();
        if (t.isEmpty()) return null;
        // 完整 IRI 原样返回（不区分大小写校验，由 TypeMapper 解析）
        if (t.startsWith("http://") || t.startsWith("https://")) {
            return t;
        }
        // 去掉前缀（xsd: / xsd# / XSD: 等）：取第一个 ':' 或 '#' 之后的片段
        String local = t;
        int colon = local.indexOf(':');
        if (colon >= 0) {
            local = local.substring(colon + 1);
        }
        int hash = local.indexOf('#');
        if (hash >= 0) {
            local = local.substring(hash + 1);
        }
        local = local.trim();
        if (local.isEmpty()) return null;
        return SHORT_TO_IRI.get(local.toLowerCase(Locale.ROOT));
    }

    /**
     * 校验词法形式是否符合该 datatype。unknown/自定义 datatype 无法严格校验，返回 true（fail-open，不阻塞）。
     */
    public static boolean isValid(String datatypeIri, String lexicalForm) {
        if (datatypeIri == null || lexicalForm == null) return true;
        try {
            RDFDatatype dt = TypeMapper.getInstance().getSafeTypeByName(datatypeIri);
            return dt.isValid(lexicalForm);
        } catch (Exception e) {
            return true; // 校验异常 fail-open，不阻塞写入
        }
    }
}
