package com.ontomind.instantiation.util;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 复合主键/外键 → 单列代理键的确定性编码工具。
 *
 * <p>复合键（多列共同唯一标识一行）在 RML 里有两个天然的单列约束：实例 IRI 模板
 * {@code rr:template "..._{idCol}"} 只能引用一个列；下游 {@code effectiveIdColumn}、
 * {@code TableCsvSink} 也都按单列身份列工作。与其把多列一路串进 RML/join/IRI，
 * 不如在 CSV 物化层把复合键收敛成一个确定性代理列 {@code _pk_id}，下游继续走单列。</p>
 *
 * <p>编码规则：逐列 URL 编码后以 {@code ~} 拼接。Java {@link URLEncoder} 会把 {@code ~}
 * 编成 {@code %7E}，故分隔符 {@code ~} 与列值中的 {@code ~} 无歧义；编码后也不含
 * {@code ^}（会编成 {@code %5E}），天然不受 {@link RmlEngineUtils#sanitizeRmlLiteral}
 * 影响。确定性 + 可逆，保证重跑幂等、实例身份稳定、便于按 IRI 反解排障。</p>
 */
public final class CompositeKeyUtil {

    /** 代理身份列名（复合主键表在 CSV 中追加的列）。 */
    public static final String SURROGATE_COL = "_pk_id";

    private static final String SEP = "~";

    private CompositeKeyUtil() {
    }

    /** 主键列是否构成复合主键（列数 &gt; 1）。 */
    public static boolean isComposite(List<String> pkCols) {
        return pkCols != null && pkCols.size() > 1;
    }

    /**
     * 由行中多列值计算确定性代理键。列值按 {@code cols} 顺序拼接，空值按空串编码。
     *
     * @param row  数据行（可为 null）
     * @param cols 复合键列名（有序，即主键列顺序）
     * @return 代理键字符串，如 {@code a%7Eb%7Ec}
     */
    public static String encodeRow(Map<String, Object> row, List<String> cols) {
        StringBuilder sb = new StringBuilder();
        for (String c : cols) {
            if (sb.length() > 0) {
                sb.append(SEP);
            }
            Object v = row == null ? null : row.get(c);
            sb.append(encode(v == null ? "" : String.valueOf(v)));
        }
        return sb.toString();
    }

    private static String encode(String s) {
        try {
            // URLEncoder 对空格输出 '+'，与字面 '+' 歧义，统一转 %20；'~' → %7E。
            return URLEncoder.encode(s, StandardCharsets.UTF_8.name()).replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return s; // UTF-8 必然可用，理论上不可达
        }
    }
}
