package com.ontomind.instantiation.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RML 引擎纯函数工具集。
 *
 * <p>从 Python 端 {@code src/ontomind_knowledge/pipeline.py} 平移而来，承载实例化流水线中无 DB/文件/LLM 依赖的
 * 纯逻辑，全部为静态方法，可单测。对应关系：</p>
 * <ul>
 *   <li>{@link #sanitizeRmlLiteral} ← {@code _sanitize_rml_literal}</li>
 *   <li>{@link #sanitizeIri} ← {@code _sanitize_iri}</li>
 *   <li>{@link #escapeTurtleLiteral} ← {@code _escape_turtle_literal}</li>
 *   <li>{@link #splitValue} ← {@code _split_value}</li>
 *   <li>{@link #inferDatatypeFromColumnType} ← {@code _infer_datatype_from_column_type}</li>
 *   <li>{@link #rmlDatatypeAttr} ← {@code _rml_datatype_attr}</li>
 *   <li>{@link #parseDuration} ← {@code _parse_duration}</li>
 *   <li>{@link #computeSinceTimestamp} ← {@code _compute_since_timestamp}</li>
 *   <li>{@link #extractColumnPatterns} ← {@code _extract_column_patterns}</li>
 *   <li>{@link #resolveTableConfig} ← {@code _resolve_table_config}</li>
 *   <li>{@link #resolveCustomSql} ← {@code _resolve_custom_sql}</li>
 *   <li>{@link #getIriShort} ← {@code _get_iri_short}</li>
 *   <li>{@link #columnToWords} ← {@code _column_to_words}</li>
 *   <li>{@link #matchTableForClass} ← {@code _match_table_for_class}</li>
 *   <li>{@link #detectPkByHeuristic} ← {@code _detect_pk_by_heuristic}</li>
 *   <li>{@link #extractTtlNamespace} ← {@code _extract_ttl_namespace}</li>
 *   <li>{@link #buildSimpleLabelToIri} ← {@code _build_simple_label_to_iri}</li>
 * </ul>
 */
public final class RmlEngineUtils {

    private static final Logger log = LoggerFactory.getLogger(RmlEngineUtils.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String XSD_NS = "http://www.w3.org/2001/XMLSchema#";
    private static final String RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
    private static final String RDFS_NS = "http://www.w3.org/2000/01/rdf-schema#";
    private static final String OWL_NS = "http://www.w3.org/2002/07/owl#";

    /** 匹配 2 个及以上连续 "^"（会触发 RMLMapper 字面量解析缺陷）。预编译一次复用，避免逐格 Pattern.compile。 */
    private static final Pattern RML_CARET_RUN = Pattern.compile("\\^{2,}");

    private RmlEngineUtils() {
    }

    /** 取对象的安全字符串表示，null 返回空串。 */
    public static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** 从 IRI 中提取短名，如 http://example.org/ontology#PriceStandard → PriceStandard。 */
    public static String getIriShort(String iri) {
        if (iri == null || iri.isEmpty()) {
            return "";
        }
        if (iri.contains("#")) {
            return iri.substring(iri.lastIndexOf("#") + 1);
        }
        String r = iri;
        while (r.endsWith("/")) {
            r = r.substring(0, r.length() - 1);
        }
        int idx = r.lastIndexOf("/");
        return idx >= 0 ? r.substring(idx + 1) : r;
    }

    /** 将列名转换为合法标识符片段（非 [a-zA-Z0-9_] 替换为 _）。 */
    public static String sanitizeIri(String name) {
        if (name == null) {
            return "";
        }
        return name.replaceAll("[^a-zA-Z0-9_]", "_");
    }

    /**
     * 去掉首尾空白，供「把数据库字符串拼入 IRI」使用。
     *
     * <p>{@link String#strip()} 已覆盖常规空白（含全角空格、制表符、换行），但不覆盖不换行空格
     * （U+00A0 等，Excel/HTML/Word 粘贴数据常见）；这些字符混进主语/对象 IRI 同样会触发非法 IRI 错误。
     * 这里一并去掉，确保拼进 IRI 的值两端干净。</p>
     */
    public static String stripIriValue(String value) {
        if (value == null) {
            return null;
        }
        int start = 0;
        int end = value.length();
        while (start < end && isIriWhitespace(value.charAt(start))) {
            start++;
        }
        while (end > start && isIriWhitespace(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean isIriWhitespace(char c) {
        return Character.isWhitespace(c)
                || c == ' '   // 不换行空格 NBSP
                || c == ' '   // 图空格 Figure Space
                || c == ' ';  // 窄不换行空格 Narrow NBSP
    }

    /**
     * 转义为合法的 Turtle 字符串字面量内容（双引号定界）。
     * 反斜杠必须最先转义，否则后续转义产生的新反斜杠会被二次转义。
     */
    public static String escapeTurtleLiteral(String value) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (ch < 0x20 || ch == 0x7F) {
                        out.append(String.format("\\u%04X", (int) ch));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        return out.toString();
    }

    /**
     * 消除会触发 RMLMapper 字面量解析缺陷的连续 "^^"：把 2 个及以上连续 "^" 拆成空格分隔的单个 "^"。
     */
    public static String sanitizeRmlLiteral(String value) {
        if (value == null) {
            return null;
        }
        // 快速路径：绝大多数单元格不含 '^'，直接返回，省去正则匹配（导出 CSV 时逐格调用，数量级可达数千万次）。
        if (value.indexOf('^') < 0) {
            return value;
        }
        return RML_CARET_RUN
                .matcher(value)
                .replaceAll(m -> String.join(" ", java.util.Collections.nCopies(m.group().length(), "^")));
    }

    /** 日期时间串：兼容 SQL 风格空格分隔、缺秒/分钟精度、非补零、毫秒与时区（{@code +08}/{@code +0800}）。 */
    private static final Pattern DATETIME_LEXICAL = Pattern.compile(
            "^(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})[ T](\\d{1,2}):(\\d{1,2})"
                    + "(?::(\\d{1,2})(\\.\\d+)?)?(?:\\s*(Z|[+-]\\d{2}(?::?\\d{2})?))?$");

    /**
     * 把数据里的日期时间串规范化成合法的 xsd:dateTime 词法形式。
     *
     * <p>Jena 只认 {@code YYYY-MM-DDTHH:MM:SS}：SQL/驱动常见的空格分隔 {@code YYYY-MM-DD HH:MM:SS}、
     * 分钟精度 {@code HH:MM}、非补零、{@code +08} 时区都会被判为非法（{@code Datatype format exception}），
     * 按时间过滤/排序失效。统一补零、空格换 'T'、补秒、时区补 {@code :00}。
     * 快速路径：长度 < 16 或第 5 位不是日期分隔符时直接返回（导出 CSV 逐格调用，避免无谓正则）。</p>
     */
    public static String normalizeDateTimeLiteral(String value) {
        if (value == null || value.length() < 16) {
            return value;
        }
        // java.time.ZonedDateTime.toString() 形如 2024-01-01T12:00:00+08:00[Asia/Shanghai]，XSD 不认 [] 区域
        if (value.endsWith("]") && value.indexOf('[') > 0) {
            value = value.substring(0, value.indexOf('['));
        }
        char c4 = value.charAt(4);
        if (c4 != '-' && c4 != '/') {
            return value;
        }
        Matcher m = DATETIME_LEXICAL.matcher(value);
        if (!m.matches()) {
            return value;
        }
        return formatDateTime(m);
    }

    /** 用 {@link #DATETIME_LEXICAL} 的分组统一补零/补秒/规范时区。 */
    private static String formatDateTime(Matcher m) {
        StringBuilder sb = new StringBuilder(25);
        sb.append(m.group(1)).append('-').append(pad2(m.group(2))).append('-').append(pad2(m.group(3)))
                .append('T').append(pad2(m.group(4))).append(':').append(pad2(m.group(5)))
                .append(':').append(pad2(m.group(6)));
        if (m.group(7) != null) {
            sb.append(m.group(7));
        }
        if (m.group(8) != null) {
            sb.append(canonicalTimezone(m.group(8)));
        }
        return sb.toString();
    }

    /** {@code +08} / {@code -0530} → {@code +08:00} / {@code -05:30}，XSD 时区要求 HH:MM。 */
    private static String canonicalTimezone(String tz) {
        if ("Z".equals(tz)) {
            return tz;
        }
        String sign = tz.substring(0, 1);
        String digits = tz.substring(1).replace(":", "");
        if (digits.length() == 2) {
            return sign + digits + ":00";
        }
        return sign + digits.substring(0, 2) + ":" + digits.substring(2);
    }

    private static String pad2(String s) {
        if (s == null || s.isEmpty()) {
            return "00";
        }
        return s.length() == 1 ? "0" + s : s;
    }

    /**
     * 单元格序列化（CSV 导出 / 直接执行器 / 样本校验共用）：null→空、数值→toString（BigDecimal 展开科学计数法）、
     * 其它→去首尾空白+反脱字符清洗+日期时间规范化。
     */
    public static String cellText(Object v) {
        if (v == null) {
            return "";
        }
        if (v instanceof Integer || v instanceof Long || v instanceof Double || v instanceof Float
                || v instanceof Short || v instanceof Byte || v instanceof java.math.BigInteger) {
            return String.valueOf(v);
        }
        if (v instanceof java.math.BigDecimal bd) {
            return bd.toPlainString();
        }
        String raw = stripIriValue(String.valueOf(v));
        return normalizeDateTimeLiteral(sanitizeRmlLiteral(raw));
    }

    /** rr:datatype 写法（{@code xsd:xxx} / {@code <iri>}）→ 完整 datatype IRI；自定义前缀返回 null。 */
    public static String datatypeIri(String datatypeAttr) {
        if (datatypeAttr == null || datatypeAttr.isBlank()) {
            return null;
        }
        String a = datatypeAttr.strip();
        if (a.startsWith("<") && a.endsWith(">")) {
            return a.substring(1, a.length() - 1);
        }
        String lower = a.toLowerCase();
        if (lower.startsWith("xsd:")) return XSD_NS + a.substring(4);
        if (lower.startsWith("rdf:")) return RDF_NS + a.substring(4);
        if (lower.startsWith("rdfs:")) return RDFS_NS + a.substring(5);
        if (lower.startsWith("owl:")) return OWL_NS + a.substring(4);
        return null;
    }

    /** 词法是否符合 datatypeAttr；自定义/无法识别的类型 fail-open 返回 true。 */
    public static boolean isLexicallyValid(String value, String datatypeAttr) {
        String iri = datatypeIri(datatypeAttr);
        if (iri == null) {
            return true;
        }
        org.apache.jena.datatypes.TypeMapper tm = org.apache.jena.datatypes.TypeMapper.getInstance();
        if (tm.getTypeByName(iri) == null && canonicalXsdDatatype(iri) == null) {
            return true; // 自定义占位类型不校验
        }
        return tm.getSafeTypeByName(iri).isValid(value == null ? "" : value);
    }

    /**
     * 判断样本行中某列的值是否都能表示为 datatypeAttr（用于 RML 引擎路径的列级类型降级）。
     * <p>RML 的 {@code rr:datatype} 是列级的，无法逐值回退字符串；若样本中所有非空值都无法表示
     * （如整列 MySQL 零日期、ID 串配数值类型），整列降级为字符串，其余情况保留类型（个别脏值由直接执行器逐值回退）。</p>
     *
     * @param typedNormalization true=按类型先规范化（普通数据属性列）；false=只做基础清洗（主体/join 列）
     * @return 无样本/无值时返回 true；至少一个值可表示时也返回 true（部分脏值由直接执行器逐值回退），
     *         仅当所有非空样本值都不可表示时才返回 false（整列降级字符串）
     */
    public static boolean samplesCompatible(List<Map<String, Object>> rows, String column, String datatypeAttr,
                                            boolean typedNormalization) {
        if (rows == null || rows.isEmpty() || column == null || column.isEmpty()
                || datatypeAttr == null || datatypeAttr.isEmpty()) {
            return true;
        }
        int checked = 0;
        int valid = 0;
        int limit = Math.min(rows.size(), 200);
        for (int i = 0; i < limit; i++) {
            Map<String, Object> row = rows.get(i);
            if (row == null) {
                continue;
            }
            Object v = row.get(column);
            if (v == null) {
                continue;
            }
            String text = cellText(v);
            if (text.isEmpty()) {
                continue;
            }
            if (typedNormalization) {
                text = normalizeTypedLexical(text, datatypeAttr);
            }
            checked++;
            if (isLexicallyValid(text, datatypeAttr)) {
                valid++;
            }
        }
        return checked == 0 || valid > 0;
    }

    /** 多值列（rdf:List 元素）样本值是否至少有一个可表示为 datatypeAttr（口径同 samplesCompatible）。 */
    public static boolean multiValuesCompatible(List<Map<String, Object>> rows, String column,
                                                String separator, String customSep, String datatypeAttr) {
        if (rows == null || rows.isEmpty() || column == null || column.isEmpty()
                || datatypeAttr == null || datatypeAttr.isEmpty()) {
            return true;
        }
        int checked = 0;
        boolean anyValid = false;
        int limit = Math.min(rows.size(), 200);
        for (int i = 0; i < limit; i++) {
            Map<String, Object> row = rows.get(i);
            if (row == null) {
                continue;
            }
            Object v = row.get(column);
            if (v == null) {
                continue;
            }
            List<String> parts = splitValue(v, separator, customSep);
            if (parts.size() <= 1 && !str(v).strip().isEmpty()) {
                parts = List.of(str(v).strip());
            }
            for (String part : parts) {
                checked++;
                if (isLexicallyValid(normalizeTypedLexical(part, datatypeAttr), datatypeAttr)) {
                    anyValid = true;
                }
                if (checked > 500) {
                    return anyValid;
                }
            }
        }
        return checked == 0 || anyValid;
    }

    /**
     * 主体/join 列（实例 IRI 与连接键）的集合：这些列在 CSV 导出时不做类型规范化，避免改变 IRI/join 键。
     * 输出：表 key → 小写列名集合。表 key 解析口径与确定性预映射一致（classTableMap → tableName）。
     */
    public static Map<String, Set<String>> identityColumnsByTable(
            Map<String, String> tablePk,
            List<Map<String, Object>> opMappings,
            List<Map<String, Object>> tableJoinKeys,
            Map<String, String> classTableMap) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        if (tablePk != null) {
            for (Map.Entry<String, String> e : tablePk.entrySet()) {
                addIdentityColumn(result, e.getKey(), e.getValue());
            }
        }
        if (tableJoinKeys != null) {
            for (Map<String, Object> jk : tableJoinKeys) {
                String cls = str(jk.get("className")).isEmpty() ? str(jk.get("classLabel")) : str(jk.get("className"));
                String tbl = str(jk.get("tableName"));
                if (tbl.isEmpty() && classTableMap != null) tbl = classTableMap.getOrDefault(cls, "");
                String mainTbl = str(jk.get("mainTable"));
                if (mainTbl.isEmpty() && classTableMap != null) mainTbl = classTableMap.getOrDefault(cls, "");
                addIdentityColumns(result, tbl, jk.get("joinKeyColumn"));
                addIdentityColumns(result, mainTbl, jk.get("mainKeyColumn"));
            }
        }
        if (opMappings != null) {
            for (Map<String, Object> op : opMappings) {
                String srcCls = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
                String tgtCls = str(op.get("targetClassLabel"));
                String srcTbl = classTableMap == null ? "" : classTableMap.getOrDefault(srcCls, "");
                if (srcTbl.isEmpty()) srcTbl = str(op.get("sourceTableName"));
                String tgtTbl = classTableMap == null ? "" : classTableMap.getOrDefault(tgtCls, "");
                if (tgtTbl.isEmpty()) tgtTbl = str(op.get("targetTableName"));
                String srcCol = str(op.get("sourceMatchedColumn")).isEmpty()
                        ? str(op.get("matchedColumn")) : str(op.get("sourceMatchedColumn"));
                addIdentityColumn(result, srcTbl, srcCol);
                addIdentityColumns(result, srcTbl, op.get("sourceMatchedColumns"));
                addIdentityColumn(result, tgtTbl, str(op.get("targetMatchedColumn")));
                addIdentityColumns(result, tgtTbl, op.get("targetMatchedColumns"));
            }
        }
        return result;
    }

    private static void addIdentityColumns(Map<String, Set<String>> map, String table, Object columns) {
        if (columns == null) {
            return;
        }
        if (columns instanceof Iterable<?> iterable) {
            for (Object c : iterable) {
                addIdentityColumn(map, table, str(c));
            }
        } else {
            for (String c : str(columns).split("[,，;；]")) {
                addIdentityColumn(map, table, c);
            }
        }
    }

    private static void addIdentityColumn(Map<String, Set<String>> map, String table, String column) {
        if (table == null || table.isEmpty() || column == null || column.isBlank()) {
            return;
        }
        map.computeIfAbsent(table, k -> new LinkedHashSet<>()).add(column.strip().toLowerCase());
    }

    /**
     * 把数据源层统一编码的 Base64 二进制值转成十六进制词法（供本体声明 {@code xsd:hexBinary} 的属性使用）。
     * 值本身已是偶数位十六进制串时原样返回（无法区分时按 hex 解释，符合本体声明）；无法解码时返回原值，
     * 由调用方决定回退字符串。
     */
    public static String toHexBinaryLexical(String value) {
        if (value == null) {
            return null;
        }
        String s = value.strip().replace(" ", "");
        if (s.matches("(?:[0-9A-Fa-f]{2})*")) {
            return s;
        }
        try {
            return java.util.HexFormat.of().formatHex(java.util.Base64.getDecoder().decode(s));
        } catch (IllegalArgumentException ignored) {
            return value;
        }
    }

    // ==================== 按目标 datatype 规范化词法（直接执行器 / CSV / rdf:List 共用） ====================

    /** 类型化日期时间：支持日期-only（补 00:00:00）、非补零、斜杠/中文日期与毫秒、时区。 */
    private static final Pattern TYPED_DATETIME = Pattern.compile(
            "^(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})[ T](\\d{1,2}):(\\d{1,2})"
                    + "(?::(\\d{1,2})(\\.\\d+)?)?(?:\\s*(Z|[+-]\\d{2}(?::?\\d{2})?))?$");
    private static final Pattern TYPED_DATE = Pattern.compile(
            "^(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})(?:[ T].*)?$");
    private static final Pattern TYPED_TIME = Pattern.compile(
            "^(\\d{1,2}):(\\d{1,2})(?::(\\d{1,2})(\\.\\d+)?)?(?:\\s*(Z|[+-]\\d{2}(?::?\\d{2})?))?$");
    /** Oracle NLS 默认日期格式：{@code 01-JAN-24 12.00.00.000000000 AM} / {@code 2024-01-01 12:00:00}. */
    private static final Pattern ORACLE_DATETIME = Pattern.compile(
            "^(\\d{1,2})[-/.]([A-Za-z]{3})[-/.](\\d{2,4})"
                    + "(?:[ T](\\d{1,2})[.:](\\d{1,2})[.:](\\d{1,2})(?:[.:](\\d+))?\\s*([AaPp][Mm])?)?$");
    private static final Map<String, Integer> MONTHS = Map.ofEntries(
            Map.entry("JAN", 1), Map.entry("FEB", 2), Map.entry("MAR", 3), Map.entry("APR", 4),
            Map.entry("MAY", 5), Map.entry("JUN", 6), Map.entry("JUL", 7), Map.entry("AUG", 8),
            Map.entry("SEP", 9), Map.entry("OCT", 10), Map.entry("NOV", 11), Map.entry("DEC", 12));

    /**
     * 按目标 XSD 类型规范化词法，供直接执行器、CSV 导出（RML 引擎）与 rdf:List 元素共用：
     * <ul>
     *   <li>dateTime/date/time：SQL 空格格式、非补零、缺秒、斜杠/中文日期、时区；</li>
     *   <li>boolean：t/f、Y/N、1/0、是/否 → true/false；</li>
     *   <li>decimal / integer / double / float：科学计数法、整数值 .00、Infinity；</li>
     *   <li>hexBinary：Base64 → 十六进制。</li>
     * </ul>
     * 其它类型（含 xsd:string）原样返回。datatype 可传完整 IRI 或 {@code xsd:dateTime} 短名。
     */
    public static String normalizeTypedLexical(String lexical, String datatypeIri) {
        if (lexical == null || datatypeIri == null || datatypeIri.isEmpty()) {
            return lexical;
        }
        // 兼容 rr:datatype 的 <full-IRI> 写法
        String dt = datatypeIri.strip();
        if (dt.startsWith("<") && dt.endsWith(">")) {
            dt = dt.substring(1, dt.length() - 1);
        }
        // 只对 XSD 类型做词法规范化：自定义 datatype（如 ex:dateTime / http://ex/types/date）
        // 的本地名可能与 XSD 重名，不能按 xsd: 规则改写。
        if (canonicalXsdDatatype(dt) == null) {
            return lexical;
        }
        int sep = Math.max(dt.lastIndexOf('#'), dt.lastIndexOf('/'));
        if (sep < 0) {
            sep = dt.lastIndexOf(':');
        }
        String local = dt.substring(sep + 1);
        String v = lexical.strip();
        String normalized;
        switch (local) {
            case "dateTime":
            case "dateTimeStamp":
                normalized = normalizeTypedDateTime(v);
                break;
            case "date":
                normalized = normalizeTypedDate(v);
                break;
            case "time":
                normalized = normalizeTypedTime(v);
                break;
            case "boolean":
                normalized = normalizeTypedBoolean(v);
                break;
            case "decimal":
                normalized = normalizeTypedDecimal(v);
                break;
            case "integer":
            case "int":
            case "long":
            case "short":
            case "byte":
            case "nonNegativeInteger":
            case "positiveInteger":
            case "nonPositiveInteger":
            case "negativeInteger":
            case "unsignedInt":
            case "unsignedLong":
            case "unsignedShort":
            case "unsignedByte":
                normalized = normalizeTypedInteger(v);
                break;
            case "double":
            case "float":
                normalized = normalizeTypedFloating(v);
                break;
            case "hexBinary":
                normalized = toHexBinaryLexical(v);
                break;
            default:
                return lexical;
        }
        // 规范化后仍非法（零日期、ID 串配数值等）→ 返回原始词法。
        // 这样 RML 引擎路径在列级降级为字符串时写出的值与直接执行器回退字符串的值完全一致。
        return isLexicallyValid(normalized, datatypeIri) ? normalized : v;
    }

    private static String normalizeTypedDateTime(String v) {
        // java.time.ZonedDateTime.toString()：2024-01-01T12:00:00+08:00[Asia/Shanghai]
        if (v.endsWith("]") && v.indexOf('[') > 0) {
            v = v.substring(0, v.indexOf('['));
        }
        v = normalizeChineseDateTime(v);
        Matcher m = TYPED_DATETIME.matcher(v);
        if (m.matches()) {
            return formatDateTime(m);
        }
        Matcher d = TYPED_DATE.matcher(v);
        if (d.matches()) {
            return d.group(1) + '-' + pad2(d.group(2)) + '-' + pad2(d.group(3)) + "T00:00:00";
        }
        // Oracle NLS 文本时间（驱动把 DATE/TIMESTAMP 以字符串返回时）
        String oracle = parseOracleDateTime(v);
        if (oracle != null) {
            return oracle;
        }
        return v;
    }

    private static String normalizeTypedDate(String v) {
        v = normalizeChineseDateTime(v);
        Matcher d = TYPED_DATE.matcher(v);
        if (d.matches()) {
            return d.group(1) + '-' + pad2(d.group(2)) + '-' + pad2(d.group(3));
        }
        String oracle = parseOracleDateTime(v);
        if (oracle != null) {
            return oracle.substring(0, 10);
        }
        return v;
    }

    /** 解析 Oracle NLS 文本日期（{@code DD-MON-YY HH.MI.SS[.FF] [AM|PM]}），返回 ISO 日期时间；无法识别返回 null。 */
    private static String parseOracleDateTime(String v) {
        Matcher m = ORACLE_DATETIME.matcher(v);
        if (!m.matches()) {
            return null;
        }
        Integer month = MONTHS.get(m.group(2).toUpperCase());
        if (month == null) {
            return null;
        }
        int day = Integer.parseInt(m.group(1));
        int year = Integer.parseInt(m.group(3));
        if (m.group(3).length() == 2) {
            // Oracle RR 规则：0-49 → 2000-2049，50-99 → 1950-1999
            year = year < 50 ? 2000 + year : 1900 + year;
        }
        int hour = 0;
        int minute = 0;
        int second = 0;
        if (m.group(4) != null) {
            hour = Integer.parseInt(m.group(4));
            minute = Integer.parseInt(m.group(5));
            second = Integer.parseInt(m.group(6));
            String amPm = m.group(8);
            if (amPm != null) {
                if (hour == 12) {
                    hour = 0;
                }
                if (amPm.equalsIgnoreCase("PM")) {
                    hour += 12;
                }
            }
        }
        if (day < 1 || day > 31 || hour > 23 || minute > 59 || second > 59) {
            return null;
        }
        return String.format("%04d-%02d-%02dT%02d:%02d:%02d", year, month, day, hour, minute, second);
    }

    private static String normalizeTypedTime(String v) {
        Matcher t = TYPED_TIME.matcher(v);
        if (!t.matches()) {
            return v;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(pad2(t.group(1))).append(':').append(pad2(t.group(2)))
                .append(':').append(pad2(t.group(3)));
        if (t.group(4) != null) {
            sb.append(t.group(4));
        }
        if (t.group(5) != null) {
            sb.append(canonicalTimezone(t.group(5)));
        }
        return sb.toString();
    }

    /** SQL/JDBC 布尔变体统一成 XSD 词法（true/false）。 */
    private static String normalizeTypedBoolean(String v) {
        switch (v.toLowerCase()) {
            case "1": case "t": case "true": case "y": case "yes": case "是": return "true";
            case "0": case "f": case "false": case "n": case "no": case "否": return "false";
            default: return v;
        }
    }

    /** BigDecimal 科学计数法（{@code 1E+3}）不是合法 xsd:decimal，转回普通十进制写法。 */
    private static String normalizeTypedDecimal(String v) {
        if (v.indexOf('E') < 0 && v.indexOf('e') < 0) {
            return v;
        }
        try {
            return new java.math.BigDecimal(v).toPlainString();
        } catch (NumberFormatException ignored) {
            return v;
        }
    }

    /** JDBC 常把整数列读成 {@code 123.00} / {@code 1E+3}，不是合法 xsd:integer 词法；能无损转整数时转。 */
    private static String normalizeTypedInteger(String v) {
        if (v.matches("[+-]?\\d+")) {
            return v;
        }
        if (!v.matches("[+-]?\\d+(?:\\.0+)?(?:[eE][+-]?\\d+)?")) {
            return v;
        }
        try {
            return new java.math.BigDecimal(v).toBigIntegerExact().toString();
        } catch (ArithmeticException | NumberFormatException ignored) {
            return v;
        }
    }

    /** Java 的 Infinity 不是合法 xsd:double/float 词法（应为 INF/-INF）。 */
    private static String normalizeTypedFloating(String v) {
        if ("Infinity".equals(v) || "+Infinity".equals(v)) {
            return "INF";
        }
        if ("-Infinity".equals(v)) {
            return "-INF";
        }
        return v;
    }

    /** 中文日期时间转 ISO 形态：{@code 2024年1月5日 9时7分30秒} → {@code 2024-1-5 9:7:30}。 */
    private static String normalizeChineseDateTime(String v) {
        if (v.indexOf('年') < 0 && v.indexOf('月') < 0 && v.indexOf('日') < 0) {
            return v;
        }
        String s = v.replace('年', '-').replace('月', '-').replace('日', ' ')
                .replace('时', ':').replace('分', ':').replace("秒", "")
                .replace('：', ':').replace('　', ' ');
        s = s.replaceAll("\\s+", " ").strip();
        while (s.endsWith(":")) {
            s = s.substring(0, s.length() - 1).strip();
        }
        return s;
    }

    /** 按分隔符拆分多值列的原始值（对应 {@code _split_value}）。 */
    @SuppressWarnings("unchecked")
    public static List<String> splitValue(Object value, String separator, String customSep) {
        if (value == null) {
            return new ArrayList<>();
        }
        if (!(value instanceof String)) {
            List<String> single = new ArrayList<>();
            single.add(String.valueOf(value));
            return single;
        }
        String v = ((String) value).strip();
        if (v.isEmpty()) {
            return new ArrayList<>();
        }
        if ("json_array".equals(separator)) {
            try {
                Object parsed = JSON.readValue(v, Object.class);
                if (parsed instanceof List) {
                    List<String> out = new ArrayList<>();
                    for (Object p : (List<Object>) parsed) {
                        if (p != null) {
                            out.add(String.valueOf(p).strip());
                        }
                    }
                    return out;
                }
            } catch (Exception ignored) {
            }
            List<String> single = new ArrayList<>();
            single.add(v);
            return single;
        }
        String sep;
        switch (separator == null ? "" : separator) {
            case "comma" -> sep = ",";
            case "semicolon" -> sep = ";";
            case "pipe" -> sep = "|";
            default -> sep = (customSep != null && !customSep.isEmpty()) ? customSep : ",";
        }
        List<String> out = new ArrayList<>();
        for (String part : v.split(Pattern.quote(sep), -1)) {
            String s = part.strip();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    /** 当 LLM 未提供 dataType 时，从数据库列类型推断 XSD 类型（对应 {@code _infer_datatype_from_column_type}）。 */
    public static String inferDatatypeFromColumnType(String columnType) {
        if (columnType == null || columnType.isEmpty()) {
            return "";
        }
        String ct = columnType.toLowerCase().strip();
        // 子串误判防护：interval 含 "int"、point 含 "int"（几何类型）、json 不应被当数值/时间
        if (ct.contains("interval") || ct.contains("geometry") || ct.contains("geography")
                || ct.startsWith("point") || ct.contains("json")) {
            return "";
        }
        if (containsAny(ct, "decimal", "numeric", "float", "double", "real")) {
            return "xsd:decimal";
        }
        if (containsAny(ct, "int", "serial", "bigserial")) {
            return "xsd:integer";
        }
        if (containsAny(ct, "bool", "bit")) {
            return "xsd:boolean";
        }
        if (ct.contains("timestamp") || ct.contains("datetime")) {
            return "xsd:dateTime";
        }
        if (ct.contains("date")) {
            return "xsd:date";
        }
        if (ct.contains("time")) {
            return "xsd:time";
        }
        if (containsAny(ct, "binary", "blob", "raw", "bytea")) {
            return "xsd:base64Binary";
        }
        return "";
    }

    /** 日期时间类 XSD 类型本地名（小写）。这类属性的 DB 列常为 varchar，列类型推断会误判成 xsd:string。 */
    private static final Set<String> TEMPORAL_TYPES = Set.of(
            "datetime", "datetimestamp", "date", "time",
            "gyear", "gyearmonth", "gmonth", "gmonthday", "gday",
            "duration", "yearmonthduration", "daytimeduration");

    /**
     * 判断本体声明的 dataType 是否日期时间类。支持 {@code xsd:dateTime}、完整 IRI 与裸本地名。
     * 用于实例化映射：日期时间列以本体 rdfs:range 为准，而非 DB 列类型。
     */
    public static boolean isTemporalDatatype(String dataType) {
        if (dataType == null || dataType.isBlank()) {
            return false;
        }
        String t = dataType.strip();
        int sep = Math.max(t.lastIndexOf('#'), Math.max(t.lastIndexOf('/'), t.lastIndexOf(':')));
        String local = (sep >= 0 ? t.substring(sep + 1) : t).toLowerCase();
        return TEMPORAL_TYPES.contains(local);
    }

    /** XSD 数据类型本地名（小写）→ 规范大小写。LLM/列类型常给出 dateTime / datetime / Datetime 混写，
     *  小写查表统一纠正，避免 TypeMapper 拿到未注册的大小写变体写成占位/异常 datatype。 */
    private static final Map<String, String> XSD_CANONICAL = Map.ofEntries(
            Map.entry("string", "string"),
            Map.entry("normalizedstring", "normalizedString"),
            Map.entry("token", "token"),
            Map.entry("language", "language"),
            Map.entry("decimal", "decimal"),
            Map.entry("integer", "integer"),
            Map.entry("int", "int"),
            Map.entry("long", "long"),
            Map.entry("short", "short"),
            Map.entry("byte", "byte"),
            Map.entry("nonnegativeinteger", "nonNegativeInteger"),
            Map.entry("positiveinteger", "positiveInteger"),
            Map.entry("nonpositiveinteger", "nonPositiveInteger"),
            Map.entry("negativeinteger", "negativeInteger"),
            Map.entry("unsignedint", "unsignedInt"),
            Map.entry("unsignedlong", "unsignedLong"),
            Map.entry("unsignedshort", "unsignedShort"),
            Map.entry("unsignedbyte", "unsignedByte"),
            Map.entry("float", "float"),
            Map.entry("double", "double"),
            Map.entry("boolean", "boolean"),
            Map.entry("date", "date"),
            Map.entry("datetime", "dateTime"),
            Map.entry("datetimestamp", "dateTimeStamp"),
            Map.entry("time", "time"),
            Map.entry("gyear", "gYear"),
            Map.entry("gyearmonth", "gYearMonth"),
            Map.entry("gmonth", "gMonth"),
            Map.entry("gmonthday", "gMonthDay"),
            Map.entry("gday", "gDay"),
            Map.entry("duration", "duration"),
            Map.entry("yearmonthduration", "yearMonthDuration"),
            Map.entry("daytimeduration", "dayTimeDuration"),
            Map.entry("anyuri", "anyURI"),
            Map.entry("hexbinary", "hexBinary"),
            Map.entry("base64binary", "base64Binary"),
            Map.entry("name", "Name"),
            Map.entry("ncname", "NCName"),
            Map.entry("nmtoken", "NMTOKEN"),
            Map.entry("nmtokens", "NMTOKENS"),
            Map.entry("anyatomictype", "anyAtomicType"));

    /** 返回 XSD datatype 的规范短名（如 {@code xsd:dateTime}）；未知类型返回 null。 */
    public static String canonicalXsdDatatype(String dataType) {
        if (dataType == null || dataType.isBlank()) {
            return null;
        }
        String dt = dataType.strip();
        String local;
        if (dt.startsWith("http://") || dt.startsWith("https://")) {
            // 只有 XSD 命名空间才按本表纠正；自定义 datatype（如 http://ex/types/date）不能误认成 xsd:date
            if (!dt.startsWith(XSD_NS) && !dt.startsWith("http://www.w3.org/2000/10/XMLSchema#")) {
                return null;
            }
            int sep = Math.max(dt.lastIndexOf('#'), dt.lastIndexOf('/'));
            local = sep >= 0 ? dt.substring(sep + 1) : dt;
        } else {
            int colon = dt.indexOf(':');
            if (colon >= 0) {
                String prefix = dt.substring(0, colon);
                if (!"xsd".equalsIgnoreCase(prefix)) {
                    return null; // 非 XSD 命名空间（rdf:/rdfs:/自定义）交给调用方原样处理
                }
                local = dt.substring(colon + 1);
            } else {
                local = dt;
            }
        }
        String canonical = XSD_CANONICAL.get(local.toLowerCase());
        return canonical == null ? null : "xsd:" + canonical;
    }

    /**
     * 将本体/LLM dataType 映射为 RML rr:datatype 的 IRI 值（对应 {@code _rml_datatype_attr}）。
     * <p>XSD 类型按小写表统一纠正大小写（dateTime / Datetime → xsd:dateTime）；拼错或未注册的 XSD 类型
     * （如 xsd:datatime）返回空串按字符串处理，避免把非法 datatype IRI 写进 TDB2。自定义命名空间原样保留。</p>
     */
    public static String rmlDatatypeAttr(String dataType, String columnType) {
        if (dataType == null || dataType.isEmpty()) {
            dataType = inferDatatypeFromColumnType(columnType);
            if (dataType == null || dataType.isEmpty()) {
                return "";
            }
        }
        String dt = dataType.strip();
        String dtLower = dt.toLowerCase();
        // rdf:langString 必须带语言标签，映射源头没有语言信息，按字符串落库避免产出非法 RDF
        if (dtLower.equals("rdf:langstring") || dtLower.equals(RDF_NS + "langstring")) {
            log.info("[DATATYPE] rdf:langString 无语言标签来源，按字符串处理");
            return "";
        }
        if (dtLower.startsWith("rdf:") || dtLower.startsWith("rdfs:") || dtLower.startsWith("owl:")) {
            return dt;
        }

        String canonical = canonicalXsdDatatype(dt);
        if (canonical == null) {
            if (dt.startsWith("http://") || dt.startsWith("https://")) {
                if (dt.contains("XMLSchema#") || dt.contains("XMLSchema/")) {
                    log.warn("[DATATYPE] 未注册的 XSD 数据类型 '{}'，按字符串处理（检查拼写，如 dateTime）", dataType);
                    return "";
                }
                return "<" + dt + ">";
            }
            if (dt.contains(":")) {
                String prefix = dt.substring(0, dt.indexOf(':'));
                if ("xsd".equalsIgnoreCase(prefix)) {
                    log.warn("[DATATYPE] 未注册的 XSD 数据类型 '{}'，按字符串处理（检查拼写，如 dateTime）", dataType);
                    return "";
                }
                return dt; // 自定义前缀原样保留
            }
            log.warn("[DATATYPE] 无法识别的数据类型 '{}'，按字符串处理", dataType);
            return "";
        }

        // 防御：LLM 输出 integer 但数据库列是 decimal/numeric/float/double → 自动纠正
        if (columnType != null && !columnType.isEmpty()
                && (canonical.endsWith(":integer") || canonical.endsWith(":int") || canonical.endsWith(":long"))) {
            String ct = columnType.toLowerCase().strip();
            if (containsAny(ct, "decimal", "numeric", "float", "double", "real")) {
                log.info("[DATATYPE] dataType '{}' 与列类型 '{}' 冲突，自动纠正为 xsd:decimal", dataType, columnType);
                return "xsd:decimal";
            }
        }
        return canonical;
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }

    private static final Pattern DURATION_PATTERN = Pattern.compile("^(\\d+)(h|m|d)$");

    /** 解析时长字符串如 '1h', '24h', '7d', '30d'，返回 Duration，非法返回 null。 */
    public static Duration parseDuration(String value) {
        if (value == null) {
            return null;
        }
        Matcher m = DURATION_PATTERN.matcher(value.trim());
        if (!m.matches()) {
            return null;
        }
        int num = Integer.parseInt(m.group(1));
        return switch (m.group(2)) {
            case "h" -> Duration.ofHours(num);
            case "m" -> Duration.ofMinutes(num);
            case "d" -> Duration.ofDays(num);
            default -> null;
        };
    }

    private static final DateTimeFormatter SINCE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 根据时间范围配置计算 since 时间戳（对应 {@code _compute_since_timestamp}）。
     *
     * <p>返回值格式为 "yyyy-MM-dd HH:mm:ss"，可直接被 {@code java.sql.Timestamp.valueOf} 解析
     * （Python 端 isoformat 含 "T"/时区偏移，但 Java 端 {@code convertPkValue} 仅接受该格式）。</p>
     */
    @SuppressWarnings("unchecked")
    public static String computeSinceTimestamp(String lastRunAt, Map<String, Object> timeFilterConfig) {
        if (timeFilterConfig == null || !"incremental".equals(str(timeFilterConfig.get("extractMode")))) {
            // 向后兼容：没有配置但之前有 last_run_at
            if (lastRunAt != null && !lastRunAt.isEmpty()
                    && (timeFilterConfig == null || !"full".equals(str(timeFilterConfig.get("extractMode"))))) {
                return lastRunAt;
            }
            return "";
        }

        Map<String, Object> tr = asMap(timeFilterConfig.get("timeRange"));
        String mode = str(tr.get("mode"));
        if (mode.isEmpty()) {
            mode = "sinceLastRun";
        }

        if ("relative".equals(mode)) {
            String value = str(tr.get("value"));
            if (value.isEmpty()) {
                value = "24h";
            }
            Duration delta = parseDuration(value);
            if (delta != null) {
                return LocalDateTime.now().minus(delta).format(SINCE_FORMAT);
            }
        } else if ("sinceLastRun".equals(mode)) {
            return lastRunAt == null ? "" : lastRunAt;
        }
        return "";
    }

    /**
     * 从时间过滤配置中提取列模式，返回 JSON 数组字符串（用于 API 传输），对应 {@code _extract_column_patterns}。
     */
    @SuppressWarnings("unchecked")
    public static String extractColumnPatterns(Map<String, Object> timeFilterConfig) {
        if (timeFilterConfig == null || !"incremental".equals(str(timeFilterConfig.get("extractMode")))) {
            return null;
        }
        if (!"timeRange".equals(str(timeFilterConfig.get("incrementalMode")))) {
            return null;
        }
        Map<String, Object> cd = asMap(timeFilterConfig.get("columnDetection"));
        String mode = str(cd.get("mode"));
        if (mode.isEmpty()) {
            mode = "regex";
        }
        if ("regex".equals(mode)) {
            Object patternsObj = cd.get("patterns");
            if (patternsObj instanceof List && !((List<?>) patternsObj).isEmpty()) {
                StringBuilder sb = new StringBuilder("[");
                boolean first = true;
                for (Object p : (List<Object>) patternsObj) {
                    if (!first) {
                        sb.append(",");
                    }
                    first = false;
                    sb.append("{\"regex\":\"").append(escapeJson(str(p))).append("\",\"flags\":\"i\"}");
                }
                sb.append("]");
                return sb.toString();
            }
        }
        return null;
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * 解析单表的抽取配置 = 全局默认 merge 单表覆盖（对应 {@code _resolve_table_config}）。
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> resolveTableConfig(Map<String, Object> timeFilterConfig, String tableName) {
        if (timeFilterConfig == null) {
            Map<String, Object> full = new LinkedHashMap<>();
            full.put("extractMode", "full");
            return full;
        }
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("extractMode", str(timeFilterConfig.get("extractMode")).isEmpty()
                ? "full" : str(timeFilterConfig.get("extractMode")));
        base.put("incrementalMode", str(timeFilterConfig.get("incrementalMode")).isEmpty()
                ? "timeRange" : str(timeFilterConfig.get("incrementalMode")));
        base.put("timeRange", asMap(timeFilterConfig.get("timeRange")));
        base.put("columnDetection", asMap(timeFilterConfig.get("columnDetection")));
        base.put("customSql", str(timeFilterConfig.get("customSql")));

        Map<String, Object> overrides = asMap(asMap(timeFilterConfig.get("tableOverrides")).get(tableName));
        if (!overrides.isEmpty()) {
            for (String k : List.of("extractMode", "incrementalMode", "customSql")) {
                Object v = overrides.get(k);
                if (v != null && !str(v).isEmpty()) {
                    base.put(k, v);
                }
            }
            if (overrides.get("timeRange") != null) {
                base.put("timeRange", overrides.get("timeRange"));
            }
            if (overrides.get("columnDetection") != null) {
                base.put("columnDetection", overrides.get("columnDetection"));
            }
        }
        return base;
    }

    /** 替换自定义 SQL 中的时间占位符 {{.Since}}（对应 {@code _resolve_custom_sql}）。 */
    public static String resolveCustomSql(String customSql, String since) {
        return customSql.replace("{{.Since}}", since);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        if (o instanceof Map) {
            return (Map<String, Object>) o;
        }
        return new LinkedHashMap<>();
    }

    private static final Pattern CAMEL_PART = Pattern.compile("[A-Z]?[a-z]+|[A-Z]+(?=[A-Z][a-z]|\\d|$)");

    /** 将列名拆分为语义单词集合（支持下划线和驼峰），对应 {@code _column_to_words}。 */
    public static Set<String> columnToWords(String colName) {
        Set<String> words = new LinkedHashSet<>();
        for (String part : colName.split("[_\\-]+")) {
            if (part.isEmpty()) {
                continue;
            }
            Matcher cm = CAMEL_PART.matcher(part);
            boolean found = false;
            while (cm.find()) {
                String w = cm.group();
                found = true;
                if (w.length() > 1) {
                    words.add(w.toLowerCase());
                }
            }
            if (!found) {
                words.add(part.toLowerCase());
            }
        }
        words.add(colName.toLowerCase().replace("_", "").replace("-", ""));
        return words;
    }

    /** 将本体类名匹配到数据库表名（对应 {@code _match_table_for_class}）。 */
    public static String matchTableForClass(String className, List<String> tables) {
        if (tables == null || tables.isEmpty() || className == null || className.isEmpty()) {
            return null;
        }
        for (String t : tables) {
            if (t.toLowerCase().equals(className.toLowerCase())) {
                return t;
            }
        }
        // 驼峰 -> 下划线
        String snake = Pattern.compile("(?<!^)(?=[A-Z])").matcher(className).replaceAll("_").toLowerCase();
        for (String t : tables) {
            if (t.toLowerCase().equals(snake)) {
                return t;
            }
        }
        // 下划线 -> 驼峰
        StringBuilder camel = new StringBuilder();
        String[] snakeParts = snake.split("_");
        for (int i = 0; i < snakeParts.length; i++) {
            if (i > 0 && !snakeParts[i].isEmpty()) {
                camel.append(Character.toUpperCase(snakeParts[i].charAt(0)));
                if (snakeParts[i].length() > 1) {
                    camel.append(snakeParts[i].substring(1));
                }
            } else {
                camel.append(snakeParts[i]);
            }
        }
        for (String t : tables) {
            if (t.toLowerCase().equals(camel.toString().toLowerCase())) {
                return t;
            }
        }
        // 包含匹配
        String cl = className.toLowerCase().replace("_", "");
        for (String t : tables) {
            String tl = t.toLowerCase().replace("_", "");
            if (tl.contains(cl) || cl.contains(tl)) {
                return t;
            }
        }
        return null;
    }

    private static final List<String> PK_PATTERNS = List.of("id", "uuid", "code", "no", "number", "name");
    private static final List<String> PK_EXCLUDE_PATTERNS = List.of(
            "description", "desc", "comment", "note", "remark", "memo",
            "content", "text", "detail", "info", "message");

    /** 启发式探测主键列（对应 {@code _detect_pk_by_heuristic}）。 */
    public static String detectPkByHeuristic(List<String> columns, String tableName) {
        if (columns == null || columns.isEmpty()) {
            return null;
        }
        // 第一轮：精确匹配（忽略大小写），按列顺序
        for (String pk : PK_PATTERNS) {
            for (String col : columns) {
                if (isPkExcluded(col)) {
                    continue;
                }
                if (pk.equals(col.toLowerCase())) {
                    return col;
                }
            }
        }
        // 第二轮：包含匹配，去掉下划线后包含模式串且长度差不超过5
        for (String pk : PK_PATTERNS) {
            for (String col : columns) {
                if (isPkExcluded(col)) {
                    continue;
                }
                String colNoUnderscore = col.toLowerCase().replace("_", "");
                if (colNoUnderscore.contains(pk) && colNoUnderscore.length() - pk.length() <= 5) {
                    return col;
                }
            }
        }
        // 第三轮：返回第一个非排除列
        for (String col : columns) {
            if (!isPkExcluded(col)) {
                return col;
            }
        }
        return columns.get(0);
    }

    private static boolean isPkExcluded(String col) {
        String c = col.toLowerCase();
        for (String ex : PK_EXCLUDE_PATTERNS) {
            if (c.contains(ex)) {
                return true;
            }
        }
        return false;
    }

    private static final Pattern NS_PREFIX_PATTERN = Pattern.compile("@prefix\\s+:\\s*<\\s*([^>]+)\\s*>");

    /** 从 TTL 内容中提取本体命名空间（对应 {@code _extract_ttl_namespace}，这里直接基于内容而非文件路径）。 */
    public static String extractTtlNamespace(String content) {
        if (content == null || content.isEmpty()) {
            return null;
        }
        int len = Math.min(content.length(), 4000);
        Matcher m = NS_PREFIX_PATTERN.matcher(content.substring(0, len));
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    /** 从映射配置中提取类标签→IRI短名映射（仅作兜底，只处理 ASCII 标签），对应 {@code _build_simple_label_to_iri}。 */
    public static Map<String, String> buildSimpleLabelToIri(List<Map<String, Object>> dpMappings) {
        Map<String, String> labelToIri = new LinkedHashMap<>();
        for (Map<String, Object> dp : dpMappings) {
            String lbl = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
            String iri = str(dp.get("classIri"));
            if (!lbl.isEmpty() && !iri.isEmpty()) {
                String iriShort = getIriShort(iri);
                if (!iriShort.isEmpty()) {
                    labelToIri.put(lbl, iriShort);
                }
            }
        }
        for (Map<String, Object> dp : dpMappings) {
            String lbl = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
            if (!lbl.isEmpty() && !labelToIri.containsKey(lbl) && isAscii(lbl)) {
                labelToIri.put(lbl, lbl);
            }
        }
        return labelToIri;
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) {
                return false;
            }
        }
        return true;
    }
}
