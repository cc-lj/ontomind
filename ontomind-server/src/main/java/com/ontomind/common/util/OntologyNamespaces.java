package com.ontomind.common.util;

/**
 * 本体 / SWRL 推理相关的公共命名空间常量。
 *
 * <p>统一散落在多个类（OntologyController、OntologyServiceImpl、TtlSyntaxFixer）里的硬编码字符串，
 * 避免某处改漏导致 {@code var:} 前缀命名空间漂移。</p>
 */
public final class OntologyNamespaces {

    private OntologyNamespaces() {
        // 工具类，禁止实例化
    }

    /**
     * SWRL 变量前缀 {@code var:} 的命名空间。
     *
     * <p>不得用 {@code urn:swrl#}：会产出非法 IRI（Jena 报 SCHEME_PATTERN_MATCH_FAILED），
     * 且不含 {@code /variable#} 子串，{@code ReasoningService.rdfNodeToJenaValue} 靠 {@code /variable#}
     * 识别变量会失效。</p>
     */
    public static final String SWRL_VAR_NS = "http://www.example.org/variable#";

    /** SWRL 本体命名空间 */
    public static final String SWRL_NS = "http://www.w3.org/2003/11/swrl#";
    /** SWRL 内置函数命名空间 */
    public static final String SWRLB_NS = "http://www.w3.org/2003/11/swrlb#";
    /** SWRL 扩展内置函数命名空间（OxiRS 扩展，如 dateAdd/dateDiff/now） */
    public static final String SWRLX_NS = "http://www.w3.org/2003/11/swrlx#";

    /** 平台内部注解命名空间（如多值数据属性标记 isMultiValued） */
    public static final String ONTOMIND_VOCAB_NS = "http://ontomind.com/vocab#";

    /**
     * 多值数据属性标记谓词（完整 IRI）。数据属性声明里出现
     * {@code <http://ontomind.com/vocab#isMultiValued> true} 即表示该属性可有多值，
     * SWRL 推理写回应保留全部推断值而非坍缩为单值。
     */
    public static final String MULTI_VALUED_PROP = ONTOMIND_VOCAB_NS + "isMultiValued";

    /**
     * 判断数据属性 map 是否标记为多值（{@code isMultiValued=true}，兼容布尔/字符串）。
     * 数据属性在提取/落库链路中 isMultiValued 可能以 {@code Boolean.TRUE} 或字符串 {@code "true"} 出现。
     */
    public static boolean isMultiValuedProp(java.util.Map<?, ?> prop) {
        if (prop == null) return false;
        Object v = prop.get("isMultiValued");
        return v != null && "true".equalsIgnoreCase(String.valueOf(v).trim());
    }

    /**
     * 向 TTL 追加多值属性注解（作为当前语句的续行；调用后需自行以 {@code .} 结束语句）。
     * 使用完整 IRI 而非前缀形式，避免各 TTL 生成入口的 @prefix 声明不一致导致解析失败。
     */
    public static void appendMultiValuedAnnotation(StringBuilder sb) {
        sb.append(" ;\n    <").append(MULTI_VALUED_PROP).append("> true");
    }

    /**
     * 向 TTL 追加 SWRL 相关的 {@code @prefix} 声明（swrl / swrlb / swrlx / var）。
     *
     * <p>所有构建本体 TTL 的入口（{@code generateTtlFromExtraction} /
     * {@code buildTtlFromScratch} 等）必须统一走这里，避免新增命名空间（如 swrlx）
     * 时漏改某处，导致 Jena 解析 SWRL 段报 {@code Undefined prefix}。</p>
     */
    public static void appendSwrlPrefixes(StringBuilder ttl) {
        ttl.append("@prefix swrl: <").append(SWRL_NS).append("> .\n");
        ttl.append("@prefix swrlb: <").append(SWRLB_NS).append("> .\n");
        ttl.append("@prefix swrlx: <").append(SWRLX_NS).append("> .\n");
        ttl.append("@prefix var: <").append(SWRL_VAR_NS).append("> .\n");
    }
}
