package com.ontomind.shacl.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 从 Markdown 提取结果（classes / objectProperties / dataProperties / shaclConstraints）
 * 确定性派生 SHACL 形状 TTL（结构性约束 + LLM 业务约束合并）。
 * 纯静态工具，无 Spring 依赖，可独立单测。
 *
 * <p>命名约定与本体 TTL 保持一致：类用 {@code :X}，属性用 {@code prop:x}，
 * 二者都解析到 {@code http://ontomind.org/ontology#}。
 * 形状用空白节点（NodeShape + 内嵌 PropertyShape），避免形状 IRI 与业务 IRI 冲突。</p>
 */
public final class ShaclShapeGenerator {

    public static final String NS = "http://ontomind.org/ontology#";

    private ShaclShapeGenerator() {
    }

    /**
     * 从提取数据派生 SHACL 形状 TTL。无类时返回空串（调用方应跳过持久化）。
     *
     * @param data 提取结果 Map，含 classes / objectProperties / dataProperties / shaclConstraints（可选）
     */
    @SuppressWarnings("unchecked")
    public static String generate(Map<String, Object> data) {
        if (data == null) {
            return "";
        }
        List<Map<String, Object>> classes = castList(data.get("classes"));
        if (classes == null || classes.isEmpty()) {
            return "";
        }

        // 类 short IRI 顺序保持与提取结果一致
        List<String> classTerms = new ArrayList<>();
        Set<String> classTermSet = new LinkedHashSet<>();
        Set<String> pkPropTerms = new LinkedHashSet<>();
        for (Map<String, Object> cls : classes) {
            String term = toClassTerm(str(cls.get("iri")));
            if (term == null) {
                continue;
            }
            classTermSet.add(term);
            classTerms.add(term);
            // owl:hasKey 引用的主键属性 → sh:minCount 1
            Object pkIris = cls.get("primaryKeyIris");
            if (pkIris instanceof List) {
                for (Object pk : (List<Object>) pkIris) {
                    String pkTerm = toPropTerm(str(pk));
                    if (pkTerm != null) {
                        pkPropTerms.add(pkTerm);
                    }
                }
            }
        }
        if (classTermSet.isEmpty()) {
            return "";
        }

        // 每个类 → 每个属性路径 → 属性形状（LinkedHashMap 保序 + 去重）
        Map<String, LinkedHashMap<String, PropertyShape>> shapesByClass = new LinkedHashMap<>();
        for (String term : classTermSet) {
            shapesByClass.put(term, new LinkedHashMap<>());
        }

        // 父类关系（rdfs:subClassOf）→ 用于约束继承：子类并入父类（传递闭包）的属性约束
        Map<String, List<String>> parentsByClass = new LinkedHashMap<>();
        for (Map<String, Object> cls : classes) {
            String term = toClassTerm(str(cls.get("iri")));
            if (term == null || !classTermSet.contains(term)) {
                continue;
            }
            List<String> parents = new ArrayList<>();
            for (String parentRaw : parentIris(cls)) {
                String pt = toClassTerm(parentRaw);
                if (pt != null && !pt.equals(term) && classTermSet.contains(pt) && !parents.contains(pt)) {
                    parents.add(pt);
                }
            }
            if (!parents.isEmpty()) {
                parentsByClass.put(term, parents);
            }
        }

        // 数据属性：sh:datatype（range 映射 xsd）
        List<Map<String, Object>> dataProps = castList(data.get("dataProperties"));
        if (dataProps != null) {
            for (Map<String, Object> prop : dataProps) {
                String path = toPropTerm(str(prop.get("iri")));
                if (path == null) {
                    continue;
                }
                String datatype = datatypeTerm(str(prop.get("range")));
                List<String> domains = expandDomains(prop.get("domain"));
                for (String domain : domains) {
                    PropertyShape ps = shape(shapesByClass, domain, path);
                    ps.datatype = datatype;
                }
            }
        }

        // 对象属性：sh:class（range 映射目标类）或 sh:nodeKind sh:IRI
        List<Map<String, Object>> objProps = castList(data.get("objectProperties"));
        if (objProps != null) {
            for (Map<String, Object> prop : objProps) {
                String path = toPropTerm(str(prop.get("iri")));
                if (path == null) {
                    continue;
                }
                String rangeClass = toClassTerm(str(prop.get("range")));
                List<String> domains = expandDomains(prop.get("domain"));
                for (String domain : domains) {
                    PropertyShape ps = shape(shapesByClass, domain, path);
                    if (rangeClass != null) {
                        ps.clazz = rangeClass;
                    } else {
                        ps.nodeKind = "sh:IRI";
                    }
                }
            }
        }

        // 主键属性 → 全局 minCount 1
        for (String pkTerm : pkPropTerms) {
            for (LinkedHashMap<String, PropertyShape> byPath : shapesByClass.values()) {
                PropertyShape ps = byPath.get(pkTerm);
                if (ps != null && ps.minCount == null) {
                    ps.minCount = 1;
                }
            }
        }

        // LLM 业务约束：合并到匹配的属性形状
        List<Map<String, Object>> constraints = castList(data.get("shaclConstraints"));
        if (constraints != null) {
            for (Map<String, Object> c : constraints) {
                String path = toPropTerm(str(c.get("path")));
                if (path == null) {
                    continue;
                }
                for (LinkedHashMap<String, PropertyShape> byPath : shapesByClass.values()) {
                    PropertyShape ps = byPath.get(path);
                    if (ps != null) {
                        ps.mergeConstraint(c);
                    }
                }
            }
        }

        // 约束继承：把每个父类（传递闭包）的属性形状合并进子类，子类自有约束优先
        Map<String, LinkedHashMap<String, PropertyShape>> effectiveByClass = new LinkedHashMap<>();
        for (String term : classTerms) {
            LinkedHashMap<String, PropertyShape> merged = new LinkedHashMap<>();
            inheritInto(term, shapesByClass, parentsByClass, merged, new LinkedHashSet<>());
            effectiveByClass.put(term, merged);
        }

        // 序列化
        StringBuilder sb = new StringBuilder();
        sb.append("@prefix sh: <http://www.w3.org/ns/shacl#> .\n");
        sb.append("@prefix : <").append(NS).append("> .\n");
        sb.append("@prefix prop: <").append(NS).append("> .\n");
        sb.append("@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n\n");

        for (String classTerm : classTerms) {
            LinkedHashMap<String, PropertyShape> byPath = effectiveByClass.get(classTerm);
            if (byPath == null || byPath.isEmpty()) {
                continue;
            }
            sb.append("[] a sh:NodeShape ;\n");
            sb.append("    sh:targetClass ").append(classTerm).append(" ;\n");
            int i = 0;
            int total = byPath.size();
            for (PropertyShape ps : byPath.values()) {
                sb.append("    sh:property ").append(ps.toTtl()).append(i < total - 1 ? " ;\n" : " .\n");
                i++;
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    // ============ 内部工具 ============

    /** 在指定类的形状映射中按路径取（或新建）属性形状。 */
    private static PropertyShape shape(
            Map<String, LinkedHashMap<String, PropertyShape>> shapesByClass, String domain, String path) {
        LinkedHashMap<String, PropertyShape> byPath = shapesByClass.get(domain);
        if (byPath == null) {
            return null; // domain 不在已知类集合内，忽略
        }
        return byPath.computeIfAbsent(path, PropertyShape::new);
    }

    /** 展开 domain 表达式（:X / :X,:Y / [ owl:unionOf (:X :Y) ] / 完整 URI）为类 short IRI 列表。 */
    private static List<String> expandDomains(Object domainRaw) {
        List<String> out = new ArrayList<>();
        String domain = str(domainRaw);
        if (domain == null || domain.isBlank()) {
            return out;
        }
        // 逗号分隔
        if (domain.contains(",")) {
            for (String part : domain.split(",")) {
                String term = toClassTerm(part.trim());
                if (term != null && !out.contains(term)) {
                    out.add(term);
                }
            }
            return out;
        }
        // owl:unionOf / 列表表达式：抓取 :X 或完整 URI 令牌
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(:[A-Za-z_][\\w\\-]*|https?://[^\\s\\]\\)>]+)")
                .matcher(domain);
        boolean matched = false;
        while (m.find()) {
            String term = toClassTerm(m.group(1));
            if (term != null && !out.contains(term)) {
                out.add(term);
            }
            matched = true;
        }
        if (!matched) {
            String term = toClassTerm(domain);
            if (term != null) {
                out.add(term);
            }
        }
        return out;
    }

    /** 解析类的父类 IRI 列表：优先 parentIri，否则解析 subClassOf（String / List / JSON 数组）。 */
    private static List<String> parentIris(Map<String, Object> cls) {
        List<String> out = new ArrayList<>();
        String parentIri = str(cls.get("parentIri"));
        if (parentIri != null && !parentIri.isBlank()) {
            out.add(parentIri.trim());
            return out;
        }
        Object sub = cls.get("subClassOf");
        if (sub instanceof List) {
            for (Object o : (List<?>) sub) {
                String s = str(o);
                if (s != null && !s.isBlank()) {
                    out.add(s.trim());
                }
            }
        } else if (sub instanceof String) {
            String s = ((String) sub).trim();
            if (s.isEmpty() || s.equals("[]")) {
                return out;
            }
            if (s.startsWith("[") && s.endsWith("]")) {
                String inner = s.substring(1, s.length() - 1);
                for (String part : inner.split(",")) {
                    String v = part.trim();
                    if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                        v = v.substring(1, v.length() - 1);
                    }
                    if (!v.isEmpty()) {
                        out.add(v);
                    }
                }
            } else {
                out.add(s);
            }
        }
        return out;
    }

    /** 递归把类及其祖先（传递闭包）的属性形状合并进 out（父类先入、子类覆盖），带环保护。 */
    private static void inheritInto(
            String term,
            Map<String, LinkedHashMap<String, PropertyShape>> shapesByClass,
            Map<String, List<String>> parentsByClass,
            LinkedHashMap<String, PropertyShape> out,
            Set<String> visiting) {
        if (!visiting.add(term)) {
            return; // 环（异常数据），避免无限递归
        }
        List<String> parents = parentsByClass.get(term);
        if (parents != null) {
            for (String parent : parents) {
                inheritInto(parent, shapesByClass, parentsByClass, out, visiting);
            }
        }
        LinkedHashMap<String, PropertyShape> own = shapesByClass.get(term);
        if (own != null) {
            for (Map.Entry<String, PropertyShape> e : own.entrySet()) {
                out.put(e.getKey(), e.getValue().copy());
            }
        }
        visiting.remove(term);
    }

    /** 类 IRI → :LocalName（仅当落在 ontomind 命名空间；其它完整 URI 保留 <...>，未知则回退 :raw）。 */
    private static String toClassTerm(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().replaceAll("^<|>$", "");
        if (s.matches("^:[A-Za-z_][\\w\\-]*$")) {
            return s;
        }
        if (s.startsWith(NS)) {
            return ":" + s.substring(NS.length());
        }
        if (s.startsWith("http://data2ontology.local/ontology/")) {
            return ":" + s.substring("http://data2ontology.local/ontology/".length());
        }
        if (s.startsWith("http://") || s.startsWith("https://")) {
            return "<" + s + ">";
        }
        return ":" + s;
    }

    /** 属性 IRI → prop:LocalName（规则同 toClassTerm）。 */
    private static String toPropTerm(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().replaceAll("^<|>$", "");
        if (s.matches("^(prop:|:)[A-Za-z_][\\w\\-]*$")) {
            return s.startsWith("prop:") ? s : "prop:" + s.substring(1);
        }
        if (s.startsWith(NS)) {
            return "prop:" + s.substring(NS.length());
        }
        if (s.startsWith("http://data2ontology.local/vocab/")) {
            return "prop:" + s.substring("http://data2ontology.local/vocab/".length());
        }
        if (s.startsWith("http://data2ontology.local/ontology/")) {
            return "prop:" + s.substring("http://data2ontology.local/ontology/".length());
        }
        if (s.startsWith("http://") || s.startsWith("https://")) {
            return "<" + s + ">";
        }
        return "prop:" + s;
    }

    /** range 字符串 → xsd 短类型（xsd:string 兜底）。 */
    private static String datatypeTerm(String raw) {
        if (raw == null || raw.isBlank()) {
            return "xsd:string";
        }
        String s = raw.trim().replaceAll("^<|>$", "");
        if (s.startsWith("xsd:")) {
            return s;
        }
        int idx = s.indexOf("XMLSchema#");
        if (idx >= 0) {
            return "xsd:" + s.substring(idx + "XMLSchema#".length());
        }
        return "xsd:string";
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) {
        if (o instanceof List) {
            return (List<Map<String, Object>>) o;
        }
        return null;
    }

    /** 单个属性形状的可变持有器，字段即 SHACL 谓词。 */
    private static final class PropertyShape {
        final String path;
        String datatype;
        String clazz;
        String nodeKind;
        Integer minCount;
        Integer maxCount;
        String minInclusive;
        String maxInclusive;
        String minExclusive;
        String maxExclusive;
        Integer minLength;
        Integer maxLength;
        String pattern;
        List<String> in;
        String message;

        PropertyShape(String path) {
            this.path = path;
        }

        /** 深拷贝（含 in 列表），用于约束继承时把父类约束复制进子类而不污染父类原形状。 */
        PropertyShape copy() {
            PropertyShape c = new PropertyShape(path);
            c.datatype = datatype;
            c.clazz = clazz;
            c.nodeKind = nodeKind;
            c.minCount = minCount;
            c.maxCount = maxCount;
            c.minInclusive = minInclusive;
            c.maxInclusive = maxInclusive;
            c.minExclusive = minExclusive;
            c.maxExclusive = maxExclusive;
            c.minLength = minLength;
            c.maxLength = maxLength;
            c.pattern = pattern;
            c.in = in == null ? null : new ArrayList<>(in);
            c.message = message;
            return c;
        }

        /** 合并 LLM 业务约束（仅覆盖已识别的键，结构字段冲突时业务约束优先）。 */
        void mergeConstraint(Map<String, Object> c) {
            boolean structural = false;
            if (has(c, "minCount")) { minCount = toInt(c.get("minCount")); if (minCount != null) structural = true; }
            if (has(c, "maxCount")) { maxCount = toInt(c.get("maxCount")); if (maxCount != null) structural = true; }
            if (has(c, "minInclusive")) { minInclusive = literal(c.get("minInclusive")); structural = true; }
            if (has(c, "maxInclusive")) { maxInclusive = literal(c.get("maxInclusive")); structural = true; }
            if (has(c, "minExclusive")) { minExclusive = literal(c.get("minExclusive")); structural = true; }
            if (has(c, "maxExclusive")) { maxExclusive = literal(c.get("maxExclusive")); structural = true; }
            if (has(c, "minLength")) { minLength = toInt(c.get("minLength")); if (minLength != null) structural = true; }
            if (has(c, "maxLength")) { maxLength = toInt(c.get("maxLength")); if (maxLength != null) structural = true; }
            if (has(c, "pattern")) {
                String p = sanitizePattern(c.get("pattern"));
                if (p != null) { pattern = p; structural = true; }
            }
            if (has(c, "datatype")) { datatype = datatypeTerm(String.valueOf(c.get("datatype"))); structural = true; }
            if (has(c, "class")) { clazz = toClassTerm(String.valueOf(c.get("class"))); structural = true; }
            Object inObj = c.get("in");
            if (inObj instanceof List && !((List<?>) inObj).isEmpty()) {
                in = new ArrayList<>();
                for (Object v : (List<?>) inObj) {
                    in.add(literal(v));
                }
                structural = true;
            }
            // message 仅在有真实结构约束时保留：避免「唯一性」这类 SWRL/SHACL 都表达不了的业务说明
            // 被当成 sh:message 挂在无约束的形状上，误导校验结果
            if (has(c, "message") && structural) message = String.valueOf(c.get("message"));
        }

        String toTtl() {
            StringBuilder sb = new StringBuilder("[ sh:path ").append(path);
            if (datatype != null) sb.append(" ; sh:datatype ").append(datatype);
            if (clazz != null) sb.append(" ; sh:class ").append(clazz);
            if (nodeKind != null) sb.append(" ; sh:nodeKind ").append(nodeKind);
            if (minCount != null) sb.append(" ; sh:minCount ").append(minCount);
            if (maxCount != null) sb.append(" ; sh:maxCount ").append(maxCount);
            if (minInclusive != null) sb.append(" ; sh:minInclusive ").append(minInclusive);
            if (maxInclusive != null) sb.append(" ; sh:maxInclusive ").append(maxInclusive);
            if (minExclusive != null) sb.append(" ; sh:minExclusive ").append(minExclusive);
            if (maxExclusive != null) sb.append(" ; sh:maxExclusive ").append(maxExclusive);
            if (minLength != null) sb.append(" ; sh:minLength ").append(minLength);
            if (maxLength != null) sb.append(" ; sh:maxLength ").append(maxLength);
            if (pattern != null) sb.append(" ; sh:pattern ").append(quote(pattern));
            if (in != null && !in.isEmpty()) {
                sb.append(" ; sh:in ( ");
                for (String v : in) {
                    sb.append(v).append(' ');
                }
                sb.append(')');
            }
            if (message != null) sb.append(" ; sh:message ").append(quote(message));
            sb.append(" ]");
            return sb.toString();
        }
    }

    private static boolean has(Map<String, Object> c, String key) {
        Object v = c.get(key);
        return v != null && !String.valueOf(v).isBlank();
    }

    private static Integer toInt(Object v) {
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 数值直接输出，其余当字符串字面量。 */
    private static String literal(Object v) {
        String s = String.valueOf(v).trim();
        if (s.matches("^-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?$")) {
            return s;
        }
        return quote(s);
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * 校验 LLM 提供的 sh:pattern 是否为合法正则，无效则返回 null（跳过该约束）。
     * LLM 常把「唯一值约束（通过数据去重实现）」这类业务说明误填进 pattern——它不是正则，
     * 落成 sh:pattern 后会误伤所有值（该「正则」几乎永不匹配，唯一性反而被静默破坏）。
     * 判据：含中文字符且不含任何正则元字符（^ $ . [ ] ( ) { } * + ? | \ -）即视为描述性文案；
     * 再叠加 Pattern.compile 兜底，语法非法的正则一律丢弃。
     */
    private static String sanitizePattern(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) {
            return null;
        }
        boolean hasCjk = false;
        boolean hasMeta = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                hasCjk = true;
            } else if ("^$.[](){}*+?|\\-".indexOf(c) >= 0) {
                hasMeta = true;
            }
        }
        // 含中文且无正则元字符 → 是业务描述而非正则
        if (hasCjk && !hasMeta) {
            return null;
        }
        try {
            java.util.regex.Pattern.compile(s);
        } catch (java.util.regex.PatternSyntaxException e) {
            return null;
        }
        return s;
    }
}
