package com.ontomind.instantiation.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TTL 解析与 IRI 修正器。
 *
 * <p>从 Python 端 {@code src/ontomind_knowledge/pipeline.py} 平移而来，用于在实例生成前根据本体 TTL
 * 修正 LLM 生成的 classIri / propertyIri / objectPropertyIri，并在映射为空时从表结构/本体自动推断映射。</p>
 *
 * <p>全部基于 TTL <b>内容字符串</b>（而非文件路径）工作，与 Java 端内存中的 TTL 一致。对应关系：</p>
 * <ul>
 *   <li>{@link #parseTtlProperties} ← {@code _parse_ttl_properties}</li>
 *   <li>{@link #parseTtlClasses} ← {@code _parse_ttl_classes}</li>
 *   <li>{@link #parseTtlObjectProperties} ← {@code _parse_ttl_object_properties}</li>
 *   <li>{@link #correctPropertyIris} ← {@code _correct_property_iris}</li>
 *   <li>{@link #correctClassIris} ← {@code _correct_class_iris}</li>
 *   <li>{@link #correctObjectPropertyIris} ← {@code _correct_object_property_iris}</li>
 *   <li>{@link #autoGenerateMappingsFromDb} ← {@code _auto_generate_mappings_from_db}</li>
 *   <li>{@link #autoGenerateOpMappingsFromTtl} ← {@code _auto_generate_op_mappings_from_ttl}</li>
 * </ul>
 */
public final class TtlIriCorrector {

    private static final Logger log = LoggerFactory.getLogger(TtlIriCorrector.class);

    private TtlIriCorrector() {
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static boolean boolVal(Object o) {
        if (o == null) {
            return false;
        }
        if (o instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(o).trim().toLowerCase();
        return s.equals("true") || s.equals("1") || s.equals("yes");
    }

    /** Turtle 本地名：允许中文等 Unicode 字母（本体类常用中文名，如 :台区档案），不能只用 \\w。 */
    private static final String LOCAL_NAME_REGEX = "[\\p{L}_][\\p{L}\\p{N}_-]*";

    /** Turtle 主语/属性名：支持默认前缀 {@code :name}、命名前缀 {@code prop:name} 与尖括号写法。 */
    private static final String SUBJECT_PREFIX_REGEX = "<?(" + LOCAL_NAME_REGEX + ")?:(" + LOCAL_NAME_REGEX + ")>?";

    /** 解析 TTL 的 @prefix 声明：前缀名（默认前缀为空串）→ 命名空间。 */
    private static Map<String, String> parsePrefixes(String content) {
        Map<String, String> prefixes = new LinkedHashMap<>();
        Matcher m = Pattern.compile("@prefix\\s+([A-Za-z_][\\w-]*)?\\s*:\\s*<([^>]*)>").matcher(content);
        while (m.find()) {
            String prefix = m.group(1) == null ? "" : m.group(1);
            prefixes.putIfAbsent(prefix, m.group(2));
        }
        return prefixes;
    }

    /** 按前缀解析属性/类 IRI；未知前缀退化为 {@code prefix:local}，默认前缀用 baseNs。 */
    private static String prefixedIri(String prefix, String local, Map<String, String> prefixes, String baseNs) {
        if (prefix != null && !prefix.isEmpty()) {
            String ns = prefixes.get(prefix);
            return ns != null ? ns + local : prefix + ":" + local;
        }
        return baseNs.isEmpty() ? local : baseNs + local;
    }

    private static final Pattern FULL_IRI_SUBJECT = Pattern.compile("^\\s*<([^>]+)>\\s");
    private static final Pattern PREFIXED_SUBJECT = Pattern.compile("^\\s*" + SUBJECT_PREFIX_REGEX + "\\s");

    /**
     * 解析语句主语，返回 {@code [prefix, localName, fullIri]}：
     * 支持 {@code :name}、{@code prop:name} 与完整 IRI {@code <http://...#name>}（上传/Protégé TTL）。
     * 解析不到返回 null。prefix 与 fullIri 互斥（一个为 null）。
     */
    private static String[] matchStatementSubject(String stmt) {
        Matcher full = FULL_IRI_SUBJECT.matcher(stmt);
        if (full.find()) {
            String iri = full.group(1);
            int sep = Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/'));
            String local = sep >= 0 ? iri.substring(sep + 1) : iri;
            return new String[]{null, local, iri};
        }
        Matcher prefixed = PREFIXED_SUBJECT.matcher(stmt);
        if (!prefixed.find()) {
            return null;
        }
        return new String[]{prefixed.group(1), prefixed.group(2), null};
    }

    /** 从 TTL 内容提取本体命名空间，含 4 层兜底（与 Python {@code _parse_ttl_properties} 的 base_ns 逻辑一致）。 */
    private static String extractBaseNs(String content) {
        Matcher m = Pattern.compile("@prefix\\s+:\\s*<\\s*([^>]+)\\s*>").matcher(content);
        if (m.find()) {
            return m.group(1);
        }
        m = Pattern.compile("@prefix\\s*\\w*\\s*:\\s*<\\s*([^>]+)\\s*>").matcher(content);
        if (m.find()) {
            return m.group(1);
        }
        m = Pattern.compile("(https?://[^>\\s]+#)").matcher(content);
        if (m.find()) {
            return m.group(1);
        }
        m = Pattern.compile("@prefix\\s+\\S*:\\s*<([^>]+)>").matcher(content);
        if (m.find()) {
            return m.group(1);
        }
        return "";
    }

    /**
     * 从 domain/range 表达式中提取首个有效类名。
     * 支持两种形态：单个 {@code :Class}，以及 {@code [ owl:unionOf (:A :B) ]}（取首个成员）。
     * 跳过 owl/rdf/rdfs/xsd 等内置前缀与 unionOf/oneOf/intersectionOf 等 OWL 关键字。
     */
    private static String extractFirstClassName(String expr) {
        if (expr == null || expr.isEmpty()) return null;
        // 完整 IRI 形式 <http://...#ClassName>：直接取本地名，不能落到下面的前缀正则（否则会取到 "http"）
        Matcher iriM = Pattern.compile("<([^>]+)>").matcher(expr);
        while (iriM.find()) {
            String iri = iriM.group(1);
            int sep = Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/'));
            String local = sep >= 0 ? iri.substring(sep + 1) : iri;
            if (local.isEmpty() || local.startsWith("xsd") || local.startsWith("rdf") || local.startsWith("owl")
                    || local.equals("Class") || local.equals("Thing")
                    || local.equals("unionOf") || local.equals("oneOf")
                    || local.equals("intersectionOf") || local.equals("complementOf")) {
                continue;
            }
            return local;
        }
        Matcher m = Pattern.compile(":?(" + LOCAL_NAME_REGEX + ")").matcher(expr);
        while (m.find()) {
            String name = m.group(1);
            if (name.startsWith("owl") || name.startsWith("rdf") || name.startsWith("rdfs") || name.startsWith("xsd")
                    || name.equals("unionOf") || name.equals("oneOf")
                    || name.equals("intersectionOf") || name.equals("complementOf")
                    || name.equals("Class") || name.equals("Thing")) {
                continue;
            }
            return name;
        }
        return null;
    }

    /**
     * 从 rdfs:range 表达式提取 XSD/RDF 字面量类型短名（如 {@code xsd:dateTime}）。
     * 支持 {@code xsd:dateTime} 与 {@code <http://www.w3.org/2001/XMLSchema#dateTime>} 两种写法；
     * 非字面量类型（对象属性的类 range）返回 null。
     */
    private static String extractLiteralDatatype(String expr) {
        if (expr == null || expr.isBlank()) {
            return null;
        }
        Matcher full = Pattern.compile(
                "<\\s*(http://www\\.w3\\.org/2001/XMLSchema#|http://www\\.w3\\.org/1999/02/22-rdf-syntax-ns#|http://www\\.w3\\.org/2000/01/rdf-schema#)([A-Za-z_][\\w.-]*)\\s*>")
                .matcher(expr);
        if (full.find()) {
            String ns = full.group(1);
            if (ns.contains("XMLSchema")) {
                return "xsd:" + full.group(2);
            }
            return ns.contains("rdf-syntax-ns") ? "rdf:" + full.group(2) : "rdfs:" + full.group(2);
        }
        Matcher pref = Pattern.compile("\\b(xsd|rdf|rdfs):([A-Za-z_][\\w.-]*)").matcher(expr);
        if (pref.find()) {
            return pref.group(1) + ":" + pref.group(2);
        }
        return null;
    }

    /** 解析 TTL 中所有数据属性（对应 {@code _parse_ttl_properties}），返回 shortName → {iri,label,comment,domain,dataType}。 */
    public static Map<String, Map<String, String>> parseTtlProperties(String content) {
        Map<String, Map<String, String>> props = new LinkedHashMap<>();
        if (content == null || content.isEmpty()) {
            return props;
        }
        String baseNs = extractBaseNs(content);
        // 本体 TTL 的数据/对象属性常用 prop: 前缀（@prefix prop: <http://ontomind.org/ontology#>），
        // 类用 :；解析必须两种都认，否则 range/domain 全丢（实例化 dataType 退化为 xsd:string 的根因）。
        Map<String, String> prefixes = parsePrefixes(content);

        // 先解析所有 owl:ObjectProperty 声明，避免误认
        Set<String> objPropNames = new LinkedHashSet<>();
        Matcher om = Pattern.compile(SUBJECT_PREFIX_REGEX + "\\s+a\\s+owl:ObjectProperty\\b").matcher(content);
        while (om.find()) {
            objPropNames.add(om.group(2));
        }

        // 语句级扫描（引号字符串/完整 IRI 内的 '.' 不当作语句结束），避免 label/comment 含 "v1.0"
        // 这类句点时跨语句正则匹配不到 domain/range。每条语句一次性提取 subject/domain/range/label：
        //   - 显式 owl:DatatypeProperty（策略2）；
        //   - 仅有 rdfs:domain 的属性（策略1，排除对象属性）；
        //   - rdfs:range 的 XSD 字面量类型（策略2.5，供实例化映射按本体类型落库）。
        List<String> statements = splitTurtleStatements(content);
        Pattern domainPattern = Pattern.compile("rdfs:domain\\s+(<[^>]*>|[^;.]+)");
        Pattern rangePattern = Pattern.compile("rdfs:range\\s+(<[^>]*>|[^;.\\s]+)");
        Pattern labelPattern = Pattern.compile("rdfs:label\\s+" + TTL_STRING_REGEX);

        for (String stmt : statements) {
            String[] subj = matchStatementSubject(stmt);
            if (subj == null) {
                continue;
            }
            String prefix = subj[0];
            String propName = subj[1];
            String fullIri = subj[2];
            boolean isObj = objPropNames.contains(propName) || stmt.contains("a owl:ObjectProperty");
            boolean isDataDecl = stmt.contains("a owl:DatatypeProperty");

            String clsName = null;
            Matcher dm = domainPattern.matcher(stmt);
            if (!isObj && dm.find()) {
                clsName = extractFirstClassName(dm.group(1));
            }
            String dataType = null;
            Matcher rm = rangePattern.matcher(stmt);
            if (!isObj && rm.find()) {
                dataType = extractLiteralDatatype(rm.group(1));
            }
            if (!isDataDecl && clsName == null) {
                continue;
            }

            Map<String, String> info = props.get(propName);
            if (info == null) {
                info = new LinkedHashMap<>();
                info.put("iri", fullIri != null ? fullIri : prefixedIri(prefix, propName, prefixes, baseNs));
                info.put("label", "");
                info.put("comment", "");
                info.put("domain", "");
                info.put("dataType", "");
                props.put(propName, info);
            }
            if (clsName != null && info.get("domain").isEmpty()) {
                info.put("domain", clsName);
            }
            if (dataType != null && !dataType.isEmpty()) {
                info.put("dataType", dataType);
            }
            Matcher lm = labelPattern.matcher(stmt);
            if (lm.find()) {
                info.put("label", firstStringGroup(lm));
            }
        }

        log.info("[DEBUG] parseTtlProperties: 解析到 {} 个数据属性: {}", props.size(), props.keySet());
        return props;
    }

    /** Turtle 字符串字面量：长字符串 """…""" / 普通双引号串 / 单引号串（普通串支持反斜杠转义）。 */
    private static final String TTL_STRING_REGEX =
            "(?:\"\"\"([\\s\\S]*?)\"\"\"|\"((?:[^\"\\\\]|\\\\.)*)\"|'((?:[^'\\\\]|\\\\.)*)')";

    private static String firstStringGroup(Matcher m) {
        for (int g = 1; g <= m.groupCount(); g++) {
            if (m.group(g) != null) {
                return m.group(g);
            }
        }
        return "";
    }

    /**
     * 按语句结束符 '.' 切分 Turtle。跳过：
     * <ul>
     *   <li>双/单引号字符串（含 {@code """}/{@code '''} 长字符串）；</li>
     *   <li>完整 IRI {@code <...>}；</li>
     *   <li>十进制字面量（{@code 1.0}、{@code .5}）与含 '.' 的前缀本地名（{@code :foo.bar}）。</li>
     * </ul>
     */
    private static List<String> splitTurtleStatements(String content) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int i = 0;
        int n = content.length();
        while (i < n) {
            char c = content.charAt(i);
            if (c == '#') {
                // 注释整行丢弃，避免注释里的 '.' 或 ":x a owl:DatatypeProperty" 干扰解析
                int nl = content.indexOf('\n', i);
                if (nl < 0) {
                    break;
                }
                cur.append('\n');
                i = nl + 1;
                continue;
            }
            if (c == '"' || c == '\'') {
                String triple = new String(new char[]{c, c, c});
                int stop;
                if (content.startsWith(triple, i)) {
                    int end = findLongStringEnd(content, i + 3, triple);
                    stop = end < 0 ? n : end + 3;
                } else {
                    // 普通引号字符串：反斜杠转义下一个字符
                    int j = i + 1;
                    while (j < n) {
                        char q = content.charAt(j);
                        if (q == '\\') {
                            j += 2;
                        } else if (q == c) {
                            j++;
                            break;
                        } else {
                            j++;
                        }
                    }
                    stop = Math.min(j, n);
                }
                cur.append(content, i, stop);
                i = stop;
                continue;
            }
            if (c == '<') {
                int end = content.indexOf('>', i + 1);
                int stop = end < 0 ? n : end + 1;
                cur.append(content, i, stop);
                i = stop;
                continue;
            }
            if (c == '.') {
                char prev = cur.length() > 0 ? cur.charAt(cur.length() - 1) : ' ';
                char next = i + 1 < n ? content.charAt(i + 1) : ' ';
                // 小数点（1.0 / .5）：下一个字符是数字时必定不是语句结束符
                boolean numberDot = Character.isDigit(next);
                // 前缀名内部的 '.'（:foo.bar）：两侧都是本地名字符
                boolean nameDot = isLocalNameChar(prev) && isLocalNameChar(next);
                if (!numberDot && !nameDot) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    i++;
                    continue;
                }
            }
            cur.append(c);
            i++;
        }
        if (!cur.toString().isBlank()) {
            out.add(cur.toString());
        }
        return out;
    }

    private static boolean isLocalNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-';
    }

    /** 查找长字符串结束分隔符（跳过 {@code \\} 转义），返回分隔符起始下标；未找到返回 -1。 */
    private static int findLongStringEnd(String content, int from, String triple) {
        int i = from;
        int n = content.length();
        while (i < n) {
            char c = content.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (content.startsWith(triple, i)) {
                return i;
            }
            i++;
        }
        return -1;
    }

    /**
     * 提取本体数据属性短名 → rdfs:range 声明的 XSD 字面量类型（如 {@code xsd:dateTime}）。
     * 未声明 range 或 range 是类（对象属性）的属性不会出现在结果中。
     */
    public static Map<String, String> extractDataPropertyTypes(String content) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : parseTtlProperties(content).entrySet()) {
            String dataType = e.getValue().getOrDefault("dataType", "");
            if (!dataType.isEmpty()) {
                result.put(e.getKey(), dataType);
            }
        }
        return result;
    }

    /**
     * 语句级解析「数据属性短名 → rdfs:domain 类短名集合」。
     *
     * <p>与 {@link #parseTtlProperties} 的单 domain 口径不同，这里保留属性的<b>全部</b> domain，
     * 供 Step2 校验「属性是否属于该映射类」使用（一个属性声明多个 domain 时，映射到任一 domain 都合法）。
     * 只处理非对象属性声明；`owl:unionOf` / `owl:Restriction` 等匿名类表达式不参与归属判定。</p>
     */
    public static Map<String, Set<String>> parseTtlDataPropertyDomains(String content) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        if (content == null || content.isEmpty()) {
            return result;
        }
        // 完整 IRI 形式 <http://...#Class> 里含 '.'：用 (?:<[^>]*>|[^;.])+ 让点只在 IRI 内部被消费，
        // 同时保留 `<IRI>, :B` 这类「完整 IRI + 前缀名」混写的多值 domain。
        Pattern domainPattern = Pattern.compile("rdfs:domain\\s+((?:<[^>]*>|[^;.])+)");
        for (String stmt : splitTurtleStatements(content)) {
            if (stmt.contains("a owl:ObjectProperty") || stmt.contains("rdf:type owl:ObjectProperty")) {
                continue; // 对象属性的 domain 不是数据属性归属
            }
            String[] subj = matchStatementSubject(stmt);
            if (subj == null || subj[1] == null || subj[1].isEmpty()) {
                continue;
            }
            String propName = subj[1];
            Matcher dm = domainPattern.matcher(stmt);
            while (dm.find()) {
                for (String d : extractClassTokens(dm.group(1))) {
                    result.computeIfAbsent(propName, k -> new LinkedHashSet<>()).add(d);
                }
            }
        }
        return result;
    }

    /**
     * 语句级解析 {@code rdfs:subClassOf} 直接关系（子类短名 → 父类短名集合），供类归属校验时判断
     * 「映射类是否是属性 domain 的子类」。匿名父类表达式（unionOf/Restriction 等）忽略。
     */
    public static Map<String, Set<String>> parseTtlSubClassOf(String content) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        if (content == null || content.isEmpty()) {
            return result;
        }
        Pattern subPattern = Pattern.compile("rdfs:subClassOf\\s+((?:<[^>]*>|[^;.])+)");
        for (String stmt : splitTurtleStatements(content)) {
            String[] subj = matchStatementSubject(stmt);
            if (subj == null || subj[1] == null || subj[1].isEmpty()) {
                continue;
            }
            String child = subj[1];
            Matcher sm = subPattern.matcher(stmt);
            while (sm.find()) {
                for (String parent : extractClassTokens(sm.group(1))) {
                    if (!parent.equalsIgnoreCase(child)) {
                        result.computeIfAbsent(child, k -> new LinkedHashSet<>()).add(parent);
                    }
                }
            }
        }
        return result;
    }

    /**
     * 解析 {@code owl:equivalentClass}，并按等价关系生成<b>双向</b>的「子类 → 父类」边，
     * 供类归属校验使用（属性 domain 声明为 A、映射类 B 与 A 等价时不应被改回 A）。
     */
    public static Map<String, Set<String>> parseTtlEquivalentClass(String content) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        if (content == null || content.isEmpty()) {
            return result;
        }
        Pattern eqPattern = Pattern.compile("owl:equivalentClass\\s+((?:<[^>]*>|[^;.])+)");
        for (String stmt : splitTurtleStatements(content)) {
            String[] subj = matchStatementSubject(stmt);
            if (subj == null || subj[1] == null || subj[1].isEmpty()) {
                continue;
            }
            String child = subj[1];
            Matcher em = eqPattern.matcher(stmt);
            while (em.find()) {
                for (String other : extractClassTokens(em.group(1))) {
                    if (other.equalsIgnoreCase(child)) continue;
                    result.computeIfAbsent(child, k -> new LinkedHashSet<>()).add(other);
                    result.computeIfAbsent(other, k -> new LinkedHashSet<>()).add(child);
                }
            }
        }
        return result;
    }

    /** 从 domain/subClassOf 表达式中提取全部类短名（支持前缀与完整 IRI、逗号分隔多值）。 */
    private static Set<String> extractClassTokens(String expr) {
        Set<String> out = new LinkedHashSet<>();
        if (expr == null || expr.isBlank() || isAnonymousClassExpr(expr)) {
            return out;
        }
        // 先取完整 IRI 的本地名，再从剩余文本中取前缀形式（避免把 http/www 当成类名）
        Matcher iriM = Pattern.compile("<([^>]+)>").matcher(expr);
        while (iriM.find()) {
            String local = localNameOfIri(iriM.group(1));
            if (!local.isEmpty() && !isBuiltinClassToken(local)) {
                out.add(local);
            }
        }
        String rest = expr.replaceAll("<[^>]*>", " ");
        Matcher cm = Pattern.compile(":?(" + LOCAL_NAME_REGEX + ")").matcher(rest);
        while (cm.find()) {
            String d = cm.group(1);
            if (!isBuiltinClassToken(d)) {
                out.add(d);
            }
        }
        return out;
    }

    private static String localNameOfIri(String iri) {
        int sep = Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/'));
        return sep >= 0 && sep < iri.length() - 1 ? iri.substring(sep + 1) : iri;
    }

    /** 匿名类表达式（unionOf / intersectionOf / Restriction 等）不做类归属判定。 */
    private static boolean isAnonymousClassExpr(String expr) {
        String e = expr.toLowerCase();
        return e.contains("[") || e.contains("unionof") || e.contains("intersectionof")
                || e.contains("complementof") || e.contains("restriction")
                || e.contains("somevaluesfrom") || e.contains("allvaluesfrom")
                || e.contains("hasvalue") || e.contains("onproperty");
    }

    /** 判断 token 是否为数据类型/OWL 关键字而非本体类短名。 */
    private static boolean isBuiltinClassToken(String name) {
        return name.startsWith("xsd") || name.startsWith("rdf") || name.startsWith("owl")
                || name.equals("a") || name.equals("Class") || name.equals("Thing")
                || name.equals("Resource") || name.equals("Datatype") || name.equals("Literal")
                || name.equals("string") || name.equals("integer") || name.equals("decimal")
                || name.equals("boolean") || name.equals("float") || name.equals("double")
                || name.equals("dateTime") || name.equals("date") || name.equals("time")
                || name.equals("anyURI") || name.equals("langString")
                || name.equals("unionOf") || name.equals("oneOf")
                || name.equals("intersectionOf") || name.equals("complementOf");
    }

    /** 解析 TTL 中所有类（对应 {@code _parse_ttl_classes}），返回 shortName → {iri,label}。 */
    public static Map<String, Map<String, String>> parseTtlClasses(String content) {
        Map<String, Map<String, String>> classes = new LinkedHashMap<>();
        if (content == null || content.isEmpty()) {
            return classes;
        }
        String baseNs = extractBaseNs(content);
        Map<String, String> prefixes = parsePrefixes(content);

        // 语句级扫描（与数据/对象属性解析同口径）：跳过注释、引号与完整 IRI 内的 '.'
        Pattern labelPattern = Pattern.compile("rdfs:label\\s+" + TTL_STRING_REGEX);
        for (String stmt : splitTurtleStatements(content)) {
            if (!stmt.contains("a owl:Class")) {
                continue;
            }
            String[] subj = matchStatementSubject(stmt);
            if (subj == null) {
                continue;
            }
            String prefix = subj[0];
            String name = subj[1];
            String fullIri = subj[2];
            Map<String, String> info = classes.get(name);
            if (info == null) {
                info = new LinkedHashMap<>();
                info.put("iri", fullIri != null ? fullIri : prefixedIri(prefix, name, prefixes, baseNs));
                info.put("label", "");
                classes.put(name, info);
            }
            Matcher lm = labelPattern.matcher(stmt);
            if (lm.find()) {
                info.put("label", firstStringGroup(lm));
            }
        }
        log.info("[DEBUG] parseTtlClasses: 解析到 {} 个类: {}", classes.size(), classes.keySet());
        return classes;
    }

    /** 解析 TTL 中所有对象属性（对应 {@code _parse_ttl_object_properties}）。 */
    public static Map<String, Map<String, String>> parseTtlObjectProperties(String content) {
        Map<String, Map<String, String>> props = new LinkedHashMap<>();
        if (content == null || content.isEmpty()) {
            return props;
        }
        String baseNs = extractBaseNs(content);
        Map<String, String> prefixes = parsePrefixes(content);

        Set<String> dpNames = new LinkedHashSet<>();
        Matcher dpm = Pattern.compile(SUBJECT_PREFIX_REGEX + "\\s+a\\s+owl:DatatypeProperty\\b").matcher(content);
        while (dpm.find()) {
            dpNames.add(dpm.group(2));
        }

        // 语句级扫描：外键 comment（"关联条件 表1.列=表2.列"）里含 '.'，旧的 [^.]*? 跨语句正则会在 comment
        // 的句点上截断，导致 range/label 丢失。这里按语句切分后再逐条提取，引号/完整 IRI 内的 '.' 不截断。
        List<String> statements = splitTurtleStatements(content);
        Pattern domainPattern = Pattern.compile("rdfs:domain\\s+(<[^>]*>|[^;.]+)");
        Pattern rangePattern = Pattern.compile("rdfs:range\\s+(<[^>]*>|[^;.]+)");
        Pattern labelPattern = Pattern.compile("rdfs:label\\s+" + TTL_STRING_REGEX);
        Pattern commentPattern = Pattern.compile("rdfs:comment\\s+" + TTL_STRING_REGEX);

        for (String stmt : statements) {
            String[] subj = matchStatementSubject(stmt);
            if (subj == null) {
                continue;
            }
            String prefix = subj[0];
            String propName = subj[1];
            String fullIri = subj[2];
            if (dpNames.contains(propName) || stmt.contains("a owl:DatatypeProperty")) {
                continue;
            }
            boolean isObjDecl = stmt.contains("a owl:ObjectProperty");
            String clsName = null;
            Matcher dm = domainPattern.matcher(stmt);
            if (dm.find()) {
                clsName = extractFirstClassName(dm.group(1));
            }
            if (!isObjDecl && clsName == null) {
                continue;
            }
            Map<String, String> info = props.get(propName);
            if (info == null) {
                info = new LinkedHashMap<>();
                info.put("iri", fullIri != null ? fullIri : prefixedIri(prefix, propName, prefixes, baseNs));
                info.put("label", "");
                info.put("comment", "");
                info.put("domain", "");
                info.put("range", "");
                props.put(propName, info);
            }
            if (clsName != null && info.get("domain").isEmpty()) {
                info.put("domain", clsName);
            }
            Matcher rm = rangePattern.matcher(stmt);
            if (rm.find()) {
                String rangeCls = extractFirstClassName(rm.group(1));
                if (rangeCls != null) {
                    info.put("range", rangeCls);
                }
            }
            Matcher lm = labelPattern.matcher(stmt);
            if (lm.find()) {
                info.put("label", firstStringGroup(lm));
            }
            // rdfs:comment 携带外键关联条件，供确定性预映射解析外键列
            Matcher cm = commentPattern.matcher(stmt);
            if (cm.find()) {
                info.put("comment", firstStringGroup(cm));
            }
        }
        log.info("[DEBUG] parseTtlObjectProperties: 解析到 {} 个对象属性: {}", props.size(), props.keySet());
        return props;
    }

    /** 修正 LLM 生成的 propertyIri（对应 {@code _correct_property_iris}），就地修改 dp_mappings。 */
    public static int correctPropertyIris(List<Map<String, Object>> dpMappings, String ttlContent, Set<String> joinColumns) {
        if (joinColumns == null) {
            joinColumns = Set.of();
        }
        Map<String, Map<String, String>> ttlProps = parseTtlProperties(ttlContent);
        if (ttlProps.isEmpty()) {
            log.info("[DEBUG] correctPropertyIris: TTL中未找到数据属性定义，跳过修正");
            String ttlNs = ttlContent != null ? RmlEngineUtils.extractTtlNamespace(ttlContent) : "";
            if (ttlNs != null && ttlNs.endsWith("#")) {
                int fallbackCorrected = 0;
                for (Map<String, Object> dp : dpMappings) {
                    String propIri = str(dp.get("propertyIri"));
                    if (propIri.isEmpty()) {
                        continue;
                    }
                    String propShort = RmlEngineUtils.getIriShort(propIri);
                    String newIri = ttlNs + propShort;
                    if (!newIri.equals(propIri)) {
                        dp.put("propertyIri", newIri);
                        fallbackCorrected++;
                    }
                }
                return fallbackCorrected;
            }
            return 0;
        }

        int corrected = 0;
        for (Map<String, Object> dp : dpMappings) {
            String propIri = str(dp.get("propertyIri"));
            if (propIri.isEmpty()) {
                continue;
            }
            String propShort = RmlEngineUtils.getIriShort(propIri);
            String col = str(dp.get("column"));
            String propLabel = str(dp.get("propertyLabel"));

            if (ttlProps.containsKey(propShort)) {
                String ttlIri = ttlProps.get(propShort).getOrDefault("iri", "");
                if (!ttlIri.isEmpty() && !ttlIri.equals(propIri)) {
                    log.info("[DEBUG] correctPropertyIris: IRI命名空间修正 {} → {}", propIri, ttlIri);
                    dp.put("propertyIri", ttlIri);
                    corrected++;
                }
                continue;
            }

            if (!col.isEmpty() && joinColumns.contains(col)) {
                log.info("[DEBUG] correctPropertyIris: 跳过join键列 '{}' 的IRI修正 (属性={})", col, propShort);
                continue;
            }

            Set<String> colWords = col.isEmpty() ? Set.of() : RmlEngineUtils.columnToWords(col);
            Set<String> propLabelWords = propLabel.isEmpty() ? Set.of() : RmlEngineUtils.columnToWords(propLabel);

            String bestMatch = null;
            int bestScore = 0;
            for (Map.Entry<String, Map<String, String>> e : ttlProps.entrySet()) {
                String ttlName = e.getKey();
                Map<String, String> ttlInfo = e.getValue();
                int score = 0;
                String ttlLabel = ttlInfo.getOrDefault("label", "");
                Set<String> ttlLabelWords = ttlLabel.isEmpty() ? Set.of() : RmlEngineUtils.columnToWords(ttlLabel);
                Set<String> ttlNameWords = RmlEngineUtils.columnToWords(ttlName);

                score += overlap(colWords, ttlLabelWords) * 3;
                score += overlap(colWords, ttlNameWords) * 2;
                score += overlap(propLabelWords, ttlLabelWords) * 3;
                score += overlap(propLabelWords, ttlNameWords) * 2;

                score += synonymScore(colWords, ttlLabelWords, ttlNameWords);

                if (score > bestScore) {
                    bestScore = score;
                    bestMatch = ttlName;
                }
            }

            if (bestMatch != null && bestScore >= 2) {
                String ttlIri = ttlProps.get(bestMatch).getOrDefault("iri", "");
                String newIri;
                if (!ttlIri.isEmpty()) {
                    newIri = ttlIri;
                } else if (propIri.contains("#")) {
                    newIri = propIri.substring(0, propIri.lastIndexOf("#") + 1) + bestMatch;
                } else {
                    newIri = propIri.substring(0, propIri.lastIndexOf("/") + 1) + bestMatch;
                }
                dp.put("propertyIri", newIri);
                corrected++;
                log.info("[CORRECT] propertyIri: :{} → :{} (列={}, 分数={})", propShort, bestMatch, col, bestScore);
            } else if (!ttlProps.containsKey(propShort)) {
                log.warn("[WARN] 属性 :{} (列={}) 在TTL中不存在且未找到合适匹配 (最佳候选=:{}, 分数={})",
                        propShort, col, bestMatch, bestScore);
            }
        }

        if (corrected > 0) {
            int total = dpMappings.size();
            int pct = total > 0 ? corrected * 100 / total : 0;
            if (pct > 30) {
                log.warn("[QUALITY] IRI修正率偏高: {}/{} ({}%) — 请检查LLM映射质量或本体IRI命名是否规范", corrected, total, pct);
            } else {
                log.info("[QUALITY] IRI修正: {}/{} ({}%)", corrected, total, pct);
            }
        }
        return corrected;
    }

    private static final Map<String, Set<String>> SYNONYMS = Map.of(
            "name", Set.of("label", "title", "id"),
            "code", Set.of("id", "key", "number"),
            "amount", Set.of("total", "sum", "value"),
            "total", Set.of("amount", "sum", "value"),
            "type", Set.of("category", "kind", "class"),
            "rate", Set.of("price", "cost", "fee"),
            "price", Set.of("rate", "cost", "fee"));

    private static int overlap(Set<String> a, Set<String> b) {
        Set<String> inter = new LinkedHashSet<>(a);
        inter.retainAll(b);
        return inter.size();
    }

    private static int synonymScore(Set<String> colWords, Set<String> ttlLabelWords, Set<String> ttlNameWords) {
        int score = 0;
        for (String word : colWords) {
            Set<String> syns = SYNONYMS.get(word);
            if (syns != null) {
                for (String syn : syns) {
                    if (ttlLabelWords.contains(syn) || ttlNameWords.contains(syn)) {
                        score += 1;
                    }
                }
            }
        }
        return score;
    }

    /** 修正 LLM 生成的 classIri（对应 {@code _correct_class_iris}），就地修改 dp_mappings/op_mappings。 */
    public static int correctClassIris(List<Map<String, Object>> dpMappings, List<Map<String, Object>> opMappings, String ttlContent) {
        Map<String, Map<String, String>> ttlClasses = parseTtlClasses(ttlContent);
        if (ttlClasses.isEmpty()) {
            log.info("[DEBUG] correctClassIris: TTL中未找到类定义，跳过修正");
            return 0;
        }

        Set<String> ttlClassNames = ttlClasses.keySet();
        Map<String, String> labelToTtlName = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : ttlClasses.entrySet()) {
            String label = e.getValue().getOrDefault("label", "");
            if (!label.isEmpty()) {
                labelToTtlName.put(label, e.getKey());
            }
        }

        Map<String, Map<String, String>> ttlProps = parseTtlProperties(ttlContent);
        Map<String, String> propToDomainClass = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : ttlProps.entrySet()) {
            String domainShort = e.getValue().getOrDefault("domain", "");
            if (!domainShort.isEmpty()) {
                propToDomainClass.put(e.getKey(), domainShort);
                String fullIri = e.getValue().getOrDefault("iri", "");
                if (!fullIri.isEmpty()) {
                    propToDomainClass.put(fullIri, domainShort);
                }
            }
        }

        int corrected = 0;
        Map<String, String> seenClassIris = new LinkedHashMap<>();
        for (Map<String, Object> dp : dpMappings) {
            String classIri = str(dp.get("classIri"));
            String className = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));

            if (classIri.isEmpty()) {
                // 类名本身就是 TTL 类短名（中文类名+英文 label 的本体常见）时直接命中
                if (ttlClasses.containsKey(className)) {
                    String newIri = ttlClasses.get(className).get("iri");
                    dp.put("classIri", newIri);
                    corrected++;
                    seenClassIris.put(className, newIri);
                    continue;
                }
                if (labelToTtlName.containsKey(className)) {
                    String ttlName = labelToTtlName.get(className);
                    String newIri = ttlClasses.get(ttlName).get("iri");
                    dp.put("classIri", newIri);
                    corrected++;
                    seenClassIris.put(className, newIri);
                    continue;
                }
                String propIri = str(dp.get("propertyIri"));
                if (!propIri.isEmpty()) {
                    String propShort = RmlEngineUtils.getIriShort(propIri);
                    String domainClass = propToDomainClass.get(propShort) != null
                            ? propToDomainClass.get(propShort) : propToDomainClass.get(propIri);
                    if (domainClass != null && ttlClasses.containsKey(domainClass)) {
                        String newIri = ttlClasses.get(domainClass).get("iri");
                        dp.put("classIri", newIri);
                        corrected++;
                        seenClassIris.put(className, newIri);
                        continue;
                    }
                }
                boolean matched = false;
                for (Map.Entry<String, String> e : labelToTtlName.entrySet()) {
                    if (e.getKey().contains(className) || className.contains(e.getKey())) {
                        String newIri = ttlClasses.get(e.getValue()).get("iri");
                        dp.put("classIri", newIri);
                        corrected++;
                        seenClassIris.put(className, newIri);
                        matched = true;
                        break;
                    }
                }
                if (!matched) {
                    log.warn("[WARN] classIri为空且无法推断 (类名='{}', propertyIri='{}')", className, propIri);
                }
                continue;
            }

            String iriShort = RmlEngineUtils.getIriShort(classIri);
            if (ttlClassNames.contains(iriShort)) {
                seenClassIris.put(className, classIri);
                continue;
            }
            if (labelToTtlName.containsKey(className)) {
                String ttlName = labelToTtlName.get(className);
                String newIri = ttlClasses.get(ttlName).get("iri");
                dp.put("classIri", newIri);
                corrected++;
                seenClassIris.put(className, newIri);
                log.info("[CORRECT] classIri: :{} → :{} (类名='{}')", iriShort, ttlName, className);
                continue;
            }
            for (Map.Entry<String, String> e : labelToTtlName.entrySet()) {
                if (e.getKey().contains(className) || className.contains(e.getKey())) {
                    String newIri = ttlClasses.get(e.getValue()).get("iri");
                    dp.put("classIri", newIri);
                    corrected++;
                    seenClassIris.put(className, newIri);
                    log.info("[CORRECT] classIri (模糊): :{} → :{} (类名='{}' ↔ 标签='{}')", iriShort, e.getValue(), className, e.getKey());
                    break;
                }
            }
            if (!seenClassIris.containsKey(className)) {
                log.warn("[WARN] classIri :{} (类名='{}') 在TTL中不存在且无法匹配", iriShort, className);
            }
        }

        // 同步修正 op_mappings
        // 注意：对象属性端点类可能完全没有数据属性映射（如「台区15分钟线损」只作为 台区→X 的 range 出现），
        // 此时既不在 seenClassIris 里、也无法从 dp 反查 classIri，必须直接按类名/标签在 TTL 中解析，
        // 否则实例化侧只能兜底成 Class0/Class1，写出一个本体里不存在的类 IRI。
        for (Map<String, Object> op : opMappings) {
            String srcName = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
            String srcIri = resolveClassIriForName(srcName, seenClassIris, ttlClasses, labelToTtlName);
            if (srcIri != null && !srcIri.isEmpty()) {
                op.put("classIri", srcIri);
            }
            String tgtName = str(op.get("targetClassLabel"));
            String tgtIri = resolveClassIriForName(tgtName, seenClassIris, ttlClasses, labelToTtlName);
            if (tgtIri != null && !tgtIri.isEmpty()) {
                op.put("targetClassIri", tgtIri);
            } else {
                String existing = str(op.get("targetClassIri"));
                if (!existing.isEmpty() && !ttlClassNames.contains(RmlEngineUtils.getIriShort(existing))) {
                    log.warn("[WARN] targetClassIri :{} (目标类名='{}') 在TTL中不存在且无法匹配",
                            RmlEngineUtils.getIriShort(existing), tgtName);
                }
            }
        }

        if (corrected > 0 && !dpMappings.isEmpty()) {
            int pct = corrected * 100 / dpMappings.size();
            if (pct > 30) {
                log.warn("[QUALITY] classIri修正率偏高: {}/{} ({}%) — 请检查LLM映射质量", corrected, dpMappings.size(), pct);
            } else {
                log.info("[QUALITY] classIri修正: {}/{} ({}%)", corrected, dpMappings.size(), pct);
            }
        }
        return corrected;
    }

    /**
     * 类名 → TTL 类 IRI：优先复用已修正的 dp 结果，其次 TTL 类短名精确匹配，再 rdfs:label 精确/包含匹配。
     * 返回 null 表示本体中确实找不到该类（调用方保留原值并告警）。
     */
    private static String resolveClassIriForName(String className, Map<String, String> seenClassIris,
                                                 Map<String, Map<String, String>> ttlClasses,
                                                 Map<String, String> labelToTtlName) {
        if (className == null || className.isEmpty()) {
            return null;
        }
        if (seenClassIris.containsKey(className)) {
            return seenClassIris.get(className);
        }
        if (ttlClasses.containsKey(className)) {
            return ttlClasses.get(className).get("iri");
        }
        if (labelToTtlName.containsKey(className)) {
            return ttlClasses.get(labelToTtlName.get(className)).get("iri");
        }
        // 包含匹配取「最长命中」并过滤长度悬殊的候选：
        // 否则「台区15分钟线损」会先撞上「台区」这类短标签，把目标类错挂到父类 IRI 上。
        String bestLabel = null;
        for (String lbl : labelToTtlName.keySet()) {
            if (lbl.isEmpty() || !(lbl.contains(className) || className.contains(lbl))) {
                continue;
            }
            int shorter = Math.min(lbl.length(), className.length());
            int longer = Math.max(lbl.length(), className.length());
            if (shorter * 2 < longer) {
                continue;
            }
            if (bestLabel == null || lbl.length() > bestLabel.length()) {
                bestLabel = lbl;
            }
        }
        return bestLabel == null ? null : ttlClasses.get(labelToTtlName.get(bestLabel)).get("iri");
    }

    /** 修正 LLM 生成的 objectPropertyIri（对应 {@code _correct_object_property_iris}），就地修改 op_mappings/dp_mappings。 */
    public static int correctObjectPropertyIris(List<Map<String, Object>> opMappings, List<Map<String, Object>> dpMappings, String ttlContent) {
        Map<String, Map<String, String>> ttlObjProps = parseTtlObjectProperties(ttlContent);
        if (ttlObjProps.isEmpty()) {
            log.info("[DEBUG] correctObjectPropertyIris: TTL中未找到对象属性定义，跳过修正");
            return 0;
        }
        Map<String, Map<String, String>> ttlDataProps = parseTtlProperties(ttlContent);

        Set<String> ttlObjNames = ttlObjProps.keySet();
        Set<String> ttlDpNames = ttlDataProps.keySet();

        int corrected = 0;
        int movedToDp = 0;
        List<Integer> entriesToRemove = new ArrayList<>();
        for (int i = 0; i < opMappings.size(); i++) {
            Map<String, Object> op = opMappings.get(i);
            String objPropIri = str(op.get("objectPropertyIri"));
            if (objPropIri.isEmpty()) {
                continue;
            }
            String objPropShort = RmlEngineUtils.getIriShort(objPropIri);

            if (ttlObjNames.contains(objPropShort)) {
                continue;
            }

            if (ttlDpNames.contains(objPropShort) && !ttlObjNames.contains(objPropShort)) {
                String col = str(op.get("sourceMatchedColumn")).isEmpty() ? str(op.get("matchedColumn")) : str(op.get("sourceMatchedColumn"));
                Map<String, Object> dpEntry = new LinkedHashMap<>();
                dpEntry.put("className", str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className")));
                dpEntry.put("classIri", str(op.get("classIri")));
                dpEntry.put("propertyIri", objPropIri);
                dpEntry.put("propertyLabel", str(op.get("objectPropertyLabel")));
                dpEntry.put("column", col);
                dpEntry.put("columnType", "");
                dpEntry.put("columnComment", "");
                dpEntry.put("dataType", "");
                dpEntry.put("transformRule", "直接映射");
                dpEntry.put("confidence", op.getOrDefault("confidence", 5));
                String reason = str(op.get("reason")) + "; 该属性在本体中为数据属性，已自动从对象属性列表转移";
                dpEntry.put("reason", reason.replaceAll("^;\\s*", ""));
                dpEntry.put("isMultiValued", boolVal(op.get("isMultiValued")));
                dpEntry.put("valueSeparator", str(op.get("valueSeparator")));
                dpEntry.put("customSeparator", str(op.get("customSeparator")));
                dpEntry.put("collectionType", str(op.get("collectionType")).isEmpty() ? "multi" : str(op.get("collectionType")));
                dpMappings.add(dpEntry);
                entriesToRemove.add(i);
                movedToDp++;
                log.info("[CORRECT] objectPropertyIri: :{} 为数据属性，已转移到数据属性映射", objPropShort);
                continue;
            }

            String propLabel = str(op.get("objectPropertyLabel"));
            String matchedCol = str(op.get("matchedColumn"));
            Set<String> colWords = matchedCol.isEmpty() ? Set.of() : RmlEngineUtils.columnToWords(matchedCol);
            Set<String> propLabelWords = propLabel.isEmpty() ? Set.of() : RmlEngineUtils.columnToWords(propLabel);

            String bestMatch = null;
            int bestScore = 0;
            for (Map.Entry<String, Map<String, String>> e : ttlObjProps.entrySet()) {
                String ttlName = e.getKey();
                Map<String, String> ttlInfo = e.getValue();
                int score = 0;
                String ttlLabel = ttlInfo.getOrDefault("label", "");
                Set<String> ttlLabelWords = ttlLabel.isEmpty() ? Set.of() : RmlEngineUtils.columnToWords(ttlLabel);
                Set<String> ttlNameWords = RmlEngineUtils.columnToWords(ttlName);

                score += overlap(colWords, ttlLabelWords) * 3;
                score += overlap(colWords, ttlNameWords) * 2;
                score += overlap(propLabelWords, ttlLabelWords) * 3;
                score += overlap(propLabelWords, ttlNameWords) * 2;

                if (score > bestScore) {
                    bestScore = score;
                    bestMatch = ttlName;
                }
            }

            if (bestMatch != null && bestScore >= 2) {
                String ttlIri = ttlObjProps.get(bestMatch).getOrDefault("iri", "");
                String newIri;
                if (!ttlIri.isEmpty()) {
                    newIri = ttlIri;
                } else if (objPropIri.contains("#")) {
                    newIri = objPropIri.substring(0, objPropIri.lastIndexOf("#") + 1) + bestMatch;
                } else {
                    newIri = objPropIri.substring(0, objPropIri.lastIndexOf("/") + 1) + bestMatch;
                }
                op.put("objectPropertyIri", newIri);
                corrected++;
                log.info("[CORRECT] objectPropertyIri: :{} → :{} (分数={})", objPropShort, bestMatch, bestScore);
            } else if (!ttlObjNames.contains(objPropShort)) {
                log.warn("[WARN] 对象属性 :{} 在TTL中不存在且未找到合适匹配 (最佳候选=:{}, 分数={})", objPropShort, bestMatch, bestScore);
            }
        }

        for (int i = entriesToRemove.size() - 1; i >= 0; i--) {
            opMappings.remove((int) entriesToRemove.get(i));
        }

        int totalChanges = corrected + movedToDp;
        if (totalChanges > 0) {
            if (movedToDp > 0) {
                log.info("[CORRECT] objectPropertyIri: 将 {} 条数据属性IRI转移到数据属性映射", movedToDp);
            }
        }
        return totalChanges;
    }

    /**
     * 当 LLM 映射为空时，从数据库表列自动推断基本映射（对应 {@code _auto_generate_mappings_from_db}）。
     *
     * @param tables          多数据源聚合表信息（getDataSourceInfoMultiple 的 tables，含 tableKey/tableName/datasourceId/columns）
     * @param selectedTables  选中的 tableKey 列表（可为空，为空则用全部表）
     * @param ttlContent      本体 TTL 内容（用于类-表语义匹配，可为 null）
     * @param baseUri         本体命名空间
     * @param logFn           日志回调（level, message），可为 null
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> autoGenerateMappingsFromDb(
            List<Map<String, Object>> tables,
            List<String> selectedTables,
            String ttlContent,
            String baseUri,
            BiConsumer<String, String> logFn) {

        List<Map<String, Object>> allMappings = new ArrayList<>();
        if (tables == null || tables.isEmpty()) {
            if (logFn != null) {
                logFn.accept("warn", "自动映射: 数据源中无表");
            }
            return allMappings;
        }

        // 本体已声明的数据属性（显式 owl:DatatypeProperty + rdfs:domain 推断）是列→属性的唯一来源。
        // 与 Step2 收紧后的口径一致：不再为每个 DB 列凭空造 :列名 IRI，只映射本体已声明的属性。
        Map<String, Map<String, String>> ttlDataProps = (ttlContent != null && !ttlContent.isEmpty())
                ? parseTtlProperties(ttlContent) : new LinkedHashMap<>();
        // 不再依据 SWRL 规则 head 跳过属性：同一属性在其它类上通常仍是真实源列，
        // 自动映射只按「本体已声明属性 + 列名匹配」产出，不做规则推导剔除。
        Set<String> dataPropNames = new LinkedHashSet<>(ttlDataProps.keySet());
        if (dataPropNames.isEmpty()) {
            if (logFn != null) {
                logFn.accept("warn", "自动映射: 本体 TTL 未声明任何数据属性，跳过自动映射（不再凭空造属性）");
            }
            return allMappings;
        }

        // 候选表过滤
        List<Map<String, Object>> candidateTables = new ArrayList<>();
        if (selectedTables != null && !selectedTables.isEmpty()) {
            for (Map<String, Object> t : tables) {
                String key = str(t.get("tableKey")).isEmpty() ? str(t.get("tableName")) : str(t.get("tableKey"));
                if (selectedTables.contains(key)) {
                    candidateTables.add(t);
                }
            }
        } else {
            candidateTables.addAll(tables);
        }

        Map<String, Map<String, String>> ttlClasses = (ttlContent != null) ? parseTtlClasses(ttlContent) : new LinkedHashMap<>();

        for (Map<String, Object> table : candidateTables) {
            String tblKey = str(table.get("tableKey")).isEmpty() ? str(table.get("tableName")) : str(table.get("tableKey"));
            String tblName = str(table.get("tableName"));
            String tblDsId = str(table.get("datasourceId"));
            Object columnsObj = table.get("columns");
            List<Map<String, Object>> columns = columnsObj instanceof List ? (List<Map<String, Object>>) columnsObj : List.of();

            // 本体数据属性 :表名__列名 的前缀用裸表名（不含 schema），此处同步剥掉 schema 前缀对齐。
            String bareTbl = bareTableName(tblName.isEmpty() ? tblKey : tblName);

            String matchedClassLabel = tblName;
            String matchedClassIri = "";

            for (Map.Entry<String, Map<String, String>> e : ttlClasses.entrySet()) {
                String clsShort = e.getKey();
                String clsLabel = e.getValue().getOrDefault("label", "");
                String match1 = RmlEngineUtils.matchTableForClass(clsShort, List.of(tblName));
                String match2 = (!clsLabel.isEmpty()) ? RmlEngineUtils.matchTableForClass(clsLabel, List.of(tblName)) : null;
                if (match1 != null || match2 != null) {
                    matchedClassIri = e.getValue().getOrDefault("iri", "");
                    matchedClassLabel = clsLabel.isEmpty() ? clsShort : clsLabel;
                    break;
                }
            }

            if (matchedClassIri.isEmpty() && baseUri != null && !baseUri.isEmpty()) {
                String classShortSafe = tblName.replace(" ", "_").replace("-", "_");
                String ns = baseUri.endsWith("#") || baseUri.endsWith("/") ? baseUri : baseUri + "#";
                matchedClassIri = ns + classShortSafe;
            }

            for (Map<String, Object> col : columns) {
                String colName = str(col.get("name"));
                String colType = str(col.get("type"));
                String colComment = str(col.get("comment"));

                String lower = colName.toLowerCase();
                if (lower.equals("id") || lower.equals("created_at") || lower.equals("updated_at") || lower.equals("deleted_at")
                        || lower.equals("create_time") || lower.equals("update_time") || lower.equals("is_deleted")) {
                    continue;
                }

                // 只匹配本体已声明的数据属性：优先 :表名__列名，其次 :列名；都匹配不到则跳过，不再凭空造 IRI。
                String matchedProp = null;
                if (!bareTbl.isEmpty() && dataPropNames.contains(bareTbl + "__" + colName)) {
                    matchedProp = bareTbl + "__" + colName;
                } else if (dataPropNames.contains(colName)) {
                    matchedProp = colName;
                }
                if (matchedProp == null) {
                    if (logFn != null) {
                        logFn.accept("info", "自动映射: 列 " + tblKey + "." + colName + " 无本体已声明的数据属性，跳过");
                    }
                    continue;
                }
                Map<String, String> dpInfo = ttlDataProps.get(matchedProp);
                String propIri = dpInfo.getOrDefault("iri", "");
                if (propIri.isEmpty()) {
                    String ns = (baseUri == null || baseUri.isEmpty()) ? ""
                            : (baseUri.endsWith("#") || baseUri.endsWith("/") ? baseUri : baseUri + "#");
                    propIri = ns + matchedProp;
                }
                String propLabel = dpInfo.getOrDefault("label", "");
                if (propLabel.isEmpty()) {
                    propLabel = colComment.isEmpty() ? colName : colComment;
                }

                Map<String, Object> m = new LinkedHashMap<>();
                m.put("className", matchedClassLabel);
                m.put("classLabel", matchedClassLabel);
                m.put("classIri", matchedClassIri);
                m.put("tableName", tblKey);
                m.put("datasourceId", tblDsId);
                m.put("propertyIri", propIri);
                m.put("propertyLabel", propLabel);
                m.put("column", colName);
                m.put("columnType", colType);
                m.put("columnComment", colComment);
                // 日期时间类属性以本体 rdfs:range 为准：DB 列常为 varchar，按列类型推断会误判成 xsd:string。
                String ontoDataType = dpInfo.getOrDefault("dataType", "");
                m.put("dataType", RmlEngineUtils.isTemporalDatatype(ontoDataType)
                        ? RmlEngineUtils.rmlDatatypeAttr(ontoDataType, colType)
                        : RmlEngineUtils.rmlDatatypeAttr("", colType));
                m.put("transformRule", "直接映射");
                m.put("confidence", 5);
                m.put("reason", "自动从数据库列匹配本体已声明的数据属性（未执行LLM映射步骤）");
                m.put("isMultiValued", false);
                m.put("valueSeparator", "");
                m.put("customSeparator", "");
                m.put("collectionType", "multi");
                allMappings.add(m);
            }
        }

        if (logFn != null) {
            logFn.accept("info", "自动映射生成完成: " + allMappings.size() + " 条，覆盖 " + candidateTables.size() + " 个表");
        }
        return allMappings;
    }

    /** 去掉表名的 schema 前缀（如 public.dwd_x → dwd_x），与本体的 :表名__列名 前缀对齐。 */
    private static String bareTableName(String tableName) {
        if (tableName == null) return "";
        String t = tableName.trim();
        int dot = t.lastIndexOf('.');
        return dot >= 0 ? t.substring(dot + 1) : t;
    }

    /** 从本体 TTL 推断对象属性映射（对应 {@code _auto_generate_op_mappings_from_ttl}）。 */
    public static List<Map<String, Object>> autoGenerateOpMappingsFromTtl(
            String ttlContent, List<Map<String, Object>> dpMappings, Map<String, String> labelToIriShort) {

        Map<String, Map<String, String>> ttlObjProps = parseTtlObjectProperties(ttlContent);
        if (ttlObjProps.isEmpty()) {
            return new ArrayList<>();
        }

        Map<String, String> dpClasses = new LinkedHashMap<>();
        for (Map<String, Object> dp : dpMappings) {
            String iri = str(dp.get("classIri"));
            String clsName = str(dp.get("className"));
            String shortName = iri.isEmpty() ? "" : RmlEngineUtils.getIriShort(iri);
            if (!shortName.isEmpty() && !dpClasses.containsKey(shortName)) {
                dpClasses.put(shortName, iri);
            }
            if (!clsName.isEmpty()) {
                String mappedShort = labelToIriShort.getOrDefault(clsName, "");
                if (!mappedShort.isEmpty() && !dpClasses.containsKey(mappedShort)) {
                    dpClasses.put(mappedShort, iri);
                }
                if (!dpClasses.containsKey(clsName)) {
                    dpClasses.put(clsName, iri);
                }
            }
        }

        Map<String, String> iriToClassname = new LinkedHashMap<>();
        for (Map<String, Object> dp : dpMappings) {
            String iri = str(dp.get("classIri"));
            String cls = str(dp.get("className"));
            if (!iri.isEmpty() && !cls.isEmpty()) {
                iriToClassname.put(iri, cls);
            }
        }
        for (Map.Entry<String, String> e : labelToIriShort.entrySet()) {
            String fullIri = dpClasses.getOrDefault(e.getValue(), e.getValue());
            if (!fullIri.isEmpty()) {
                iriToClassname.put(fullIri, e.getKey());
            }
        }

        List<Map<String, Object>> opMappings = new ArrayList<>();
        for (Map.Entry<String, Map<String, String>> e : ttlObjProps.entrySet()) {
            String propName = e.getKey();
            Map<String, String> propInfo = e.getValue();
            String domainShort = propInfo.getOrDefault("domain", "");
            String rangeShort = propInfo.getOrDefault("range", "");
            String propIri = propInfo.getOrDefault("iri", "");

            if (domainShort.isEmpty() || rangeShort.isEmpty() || propIri.isEmpty()) {
                continue;
            }

            String srcIri = dpClasses.getOrDefault(domainShort, "");
            if (srcIri.isEmpty()) {
                for (Map.Entry<String, String> de : dpClasses.entrySet()) {
                    if (de.getKey().equals(domainShort) || de.getValue().endsWith("#" + domainShort) || de.getValue().endsWith("/" + domainShort)) {
                        srcIri = de.getValue();
                        break;
                    }
                }
            }
            String tgtIri = dpClasses.getOrDefault(rangeShort, "");
            if (tgtIri.isEmpty()) {
                for (Map.Entry<String, String> de : dpClasses.entrySet()) {
                    if (de.getKey().equals(rangeShort) || de.getValue().endsWith("#" + rangeShort) || de.getValue().endsWith("/" + rangeShort)) {
                        tgtIri = de.getValue();
                        break;
                    }
                }
            }

            if (srcIri.isEmpty() || tgtIri.isEmpty()) {
                continue;
            }

            String srcClassName = iriToClassname.getOrDefault(srcIri, domainShort);
            String tgtClassName = iriToClassname.getOrDefault(tgtIri, rangeShort);

            Map<String, Object> op = new LinkedHashMap<>();
            op.put("className", srcClassName);
            op.put("classIri", srcIri);
            op.put("sourceTableName", "");
            op.put("sourceMatchedColumn", "");
            op.put("objectPropertyIri", propIri);
            op.put("objectPropertyLabel", propName);
            op.put("targetClassIri", tgtIri);
            op.put("targetClassLabel", tgtClassName);
            op.put("targetTableName", "");
            op.put("targetMatchedColumn", "");
            op.put("matchedColumn", "");
            op.put("confidence", 0.5);
            op.put("reason", "从本体 TTL 自动推断 (domain=:" + domainShort + ", range=:" + rangeShort + ")");
            opMappings.add(op);
        }

        if (!opMappings.isEmpty()) {
            log.info("[DEBUG] autoGenerateOpMappingsFromTtl: 推断出 {} 条对象属性映射", opMappings.size());
        }
        return opMappings;
    }
}
