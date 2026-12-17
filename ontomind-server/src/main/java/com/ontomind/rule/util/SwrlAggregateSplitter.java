package com.ontomind.rule.util;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * SWRL「聚合结果在 body 里被比较」规则的自动拆分工具。
 *
 * <p>聚合结果（count/sum/avg/... 的第一个参数）只在 head 阶段绑定，body 匹配阶段是占位值，
 * 直接写 {@code count(?cnt) ^ greaterThanOrEqual(?cnt, 3)} 会恒 0 命中。本工具把这类规则拆成：</p>
 * <pre>
 *   计数规则: ...body(去掉比较)... ^ count(?cnt) -> :hasCount_xxx(headSubject, ?cnt)
 *   判定规则: :hasCount_xxx(headSubject, ?cnt) ^ greaterThanOrEqual(?cnt, 3) -> 原 head
 * </pre>
 * <p>调用方负责把两条规则落库/返回，并可用 {@link #declareIntermediateProperty} 把中间属性声明写进 TTL。</p>
 */
public final class SwrlAggregateSplitter {

    /** 拆分结果；不可拆时 {@link #split} 返回 null。 */
    public static final class Split {
        public final String countRule;
        public final String judgeRule;
        public final String intermediateProp;
        public final String subjectClass;
        public final String aggregateVar;
        public final String comparisonAtom;

        private Split(String countRule, String judgeRule, String intermediateProp,
                      String subjectClass, String aggregateVar, String comparisonAtom) {
            this.countRule = countRule;
            this.judgeRule = judgeRule;
            this.intermediateProp = intermediateProp;
            this.subjectClass = subjectClass;
            this.aggregateVar = aggregateVar;
            this.comparisonAtom = comparisonAtom;
        }
    }

    private SwrlAggregateSplitter() {
    }

    /** 兼容旧调用：不提供规则名，只用后缀。 */
    public static Split split(String ruleText, String propSuffix) {
        return split(ruleText, null, propSuffix);
    }

    /**
     * 拆分单条规则。
     *
     * @param ruleText   SWRL 表面语法规则
     * @param ruleName   规则显示名（用于中间属性可读前缀；中文/符号会被清洗，空则回退 rule）
     * @param propSuffix 中间属性后缀（调用方用规则 ID/规则文本哈希等保证稳定唯一）
     * @return 拆分结果；不是「聚合结果在 body 被比较」的形态时返回 null
     */
    public static Split split(String ruleText, String ruleName, String propSuffix) {
        if (ruleText == null || ruleText.isBlank()) return null;
        int arrow = arrowIndex(ruleText);
        if (arrow <= 0) return null;
        int arrowLen = (ruleText.startsWith("->", arrow) || ruleText.startsWith("=>", arrow)) ? 2 : 1;
        String body = ruleText.substring(0, arrow).trim();
        String head = ruleText.substring(arrow + arrowLen).trim();
        if (body.isBlank() || head.isBlank()) return null;

        Matcher agg = Pattern.compile(
                "swrlb:(?:count|sum|avg|mean|min|max)\\s*\\(\\s*\\?(\\w[\\w-]*)").matcher(body);
        if (!agg.find()) return null;
        String aggVar = agg.group(1);

        Pattern cmpPattern = Pattern.compile(
                "swrlb:(greaterThan|lessThan|greaterThanOrEqual|lessThanOrEqual|equal|notEqual)\\s*"
                        + "\\(\\s*([^,()]+?)\\s*,\\s*([^,()]+?)\\s*\\)");
        Matcher cm = cmpPattern.matcher(body);
        String cmpAtom = null;
        while (cm.find()) {
            String left = cm.group(2).trim();
            String right = cm.group(3).trim();
            if (left.matches("\\?" + Pattern.quote(aggVar))
                    || right.matches("\\?" + Pattern.quote(aggVar))) {
                cmpAtom = cm.group(0);
                break;
            }
        }
        if (cmpAtom == null) return null;
        final String cmpFinal = cmpAtom;

        String countBody = body.replace(cmpFinal, "");
        countBody = Arrays.stream(countBody.split("\\^"))
                .map(String::trim)
                .filter(s -> !s.isEmpty() && !s.equals(cmpFinal.trim()))
                .collect(Collectors.joining(" ^ "));
        if (countBody.isBlank()) return null;

        Matcher hm = Pattern.compile(
                "([\\p{L}_][\\p{L}\\p{N}_.:\\-]*)\\s*\\(\\s*(\\?[\\w-]+)\\s*(?:,|\\))").matcher(head);
        if (!hm.find()) return null;
        String headSubject = hm.group(2).trim();

        String subjectClass = null;
        Matcher clsM = Pattern.compile(
                "([\\p{L}_][\\p{L}\\p{N}_.:\\-]*)\\s*\\(\\s*"
                        + Pattern.quote(headSubject) + "\\s*\\)").matcher(body);
        if (clsM.find()) subjectClass = bareName(clsM.group(1));

        // 命名策略（B 方案，避免重复拆分产生孤儿）：
        //   ASCII 规则名 → hasCount_<规则名>（稳定、可读；重复拆分复用同一属性）
        //   纯中文/符号名 → hasCount_rule_<规则名哈希>（IRI 不能放中文，TtlSyntaxFixer 会改写）
        //   propSuffix 仅用于同一次生成里区分多条规则；补全链路传 null，不加后缀。
        String namePart = sanitizeName(ruleName);
        String base;
        if (namePart.isEmpty()) {
            String hash = shortHash(ruleName != null && !ruleName.isBlank() ? ruleName : ruleText);
            base = "hasCount_rule_" + hash;
        } else {
            base = "hasCount_" + namePart;
        }
        String suffix = sanitizeSuffix(propSuffix);
        String propLocal = suffix.isEmpty() ? base : base + "_" + suffix;
        String countRule = countBody + " -> " + propLocal + "(" + headSubject + ", ?" + aggVar + ")";
        String judgeRule = propLocal + "(" + headSubject + ", ?" + aggVar + ") ^ " + cmpFinal + " -> " + head;
        return new Split(countRule, judgeRule, propLocal, subjectClass, aggVar, cmpFinal);
    }

    /**
     * 把中间属性声明写进 TTL 的 schema 段（{@code # ===== SWRL} 之前），
     * 后续只重写 SWRL 段的同步不会清掉它。已声明则跳过。
     *
     * @return true=本次新增声明；false=已存在或文件不可写
     */
    public static boolean declareIntermediateProperty(String ttlPath, String propLocal,
                                                      String subjectClass, String label) throws java.io.IOException {
        if (ttlPath == null || ttlPath.isBlank() || propLocal == null || propLocal.isBlank()) return false;
        Path p = Path.of(ttlPath);
        if (!Files.exists(p)) return false;
        String ttl = Files.readString(p, StandardCharsets.UTF_8);
        int marker = ttl.indexOf("# ===== SWRL");
        String schemaSection = marker > 0 ? ttl.substring(0, marker) : ttl;
        Pattern ref = Pattern.compile(":" + Pattern.quote(propLocal) + "\\b");
        if (ref.matcher(schemaSection).find()) return false;
        String safeLabel = (label == null || label.isBlank() ? propLocal : label)
                .replace("\\", "\\\\").replace("\"", "\\\"");
        StringBuilder decl = new StringBuilder();
        decl.append(":").append(propLocal).append(" a owl:DatatypeProperty ;\n");
        decl.append("    rdfs:label \"").append(safeLabel).append("\" ;\n");
        if (subjectClass != null && !subjectClass.isBlank()) {
            decl.append("    rdfs:domain :").append(subjectClass).append(" ;\n");
        }
        decl.append("    rdfs:range xsd:integer ;\n");
        decl.append("    rdfs:comment \"SWRL 自动拆分生成的中间计数属性\" .\n\n");
        String updated = marker > 0
                ? ttl.substring(0, marker) + decl + ttl.substring(marker)
                : ttl.trim() + "\n\n" + decl;
        Files.writeString(p, updated, StandardCharsets.UTF_8);
        return true;
    }

    /**
     * 把中间属性持久化到 DB 的 LinkType（targetType 为 XSD 类型 → TTL 重建时按 owl:DatatypeProperty 输出），
     * 避免从 DB/MD 全量重建 TTL 时丢失声明。已存在同 IRI 则跳过。
     *
     * @return true=本次新增 DB 记录
     */
    public static boolean persistIntermediateProperty(
            com.ontomind.ontology.service.OntologyService ontologyService,
            String ontologyId, String propLocal, String subjectClass, String label) {
        if (ontologyService == null || ontologyId == null || ontologyId.isBlank()
                || propLocal == null || propLocal.isBlank()) return false;
        String local = propLocal.startsWith(":") ? propLocal.substring(1) : propLocal;
        try {
            for (com.ontomind.ontology.model.LinkType lt : ontologyService.findLinkTypes(ontologyId)) {
                String iri = lt.getIri();
                if (iri == null) continue;
                if (iri.equals(":" + local) || iri.equals(local)
                        || iri.endsWith("#" + local) || iri.endsWith("/" + local)) return false;
            }
            String safeLabel = (label == null || label.isBlank()) ? local : label;
            if (safeLabel.length() > 200) safeLabel = safeLabel.substring(0, 200);
            com.ontomind.ontology.model.LinkType link = com.ontomind.ontology.model.LinkType.builder()
                    .iri(":" + local)
                    .label(safeLabel)
                    .sourceType(subjectClass != null && !subjectClass.isBlank() ? ":" + subjectClass : null)
                    // 必须是完整 XSD 命名空间，OntologyServiceImpl.isXsdDatatypeRange 才认作数据属性
                    .targetType("http://www.w3.org/2001/XMLSchema#integer")
                    .description("SWRL 自动拆分生成的中间计数属性")
                    .build();
            ontologyService.createLinkType(ontologyId, link);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 规则文本中第一个箭头（-> / → / =>）的位置；无箭头返回 -1。 */
    private static int arrowIndex(String s) {
        int best = -1;
        for (String arrow : new String[]{"->", "→", "=>"}) {
            int i = s.indexOf(arrow);
            if (i >= 0 && (best < 0 || i < best)) best = i;
        }
        return best;
    }

    /** 后缀只允许字母/数字/下划线；空则不加后缀。 */
    private static String sanitizeSuffix(String suffix) {
        if (suffix == null) return "";
        return suffix.replaceAll("[^A-Za-z0-9_]", "");
    }

    /** 规则名清洗成合法、可读的 IRI local name 片段；中文/符号全部转下划线，空则返回空串由调用方兜底。 */
    private static String sanitizeName(String name) {
        if (name == null) return "";
        String x = name.replaceAll("[^A-Za-z0-9_]+", "_").replaceAll("^_+|_+$", "");
        return x.length() > 40 ? x.substring(0, 40) : x;
    }

    /** 稳定的 8 位十六进制短哈希（用于中文名/无规则名的兜底后缀）。 */
    private static String shortHash(String s) {
        String h = Integer.toHexString(String.valueOf(s).hashCode());
        return h.length() >= 8 ? h.substring(0, 8) : ("00000000" + h).substring(h.length());
    }

    private static String bareName(String iri) {
        if (iri == null) return null;
        String s = iri.trim();
        int hash = s.lastIndexOf('#');
        if (hash >= 0 && hash < s.length() - 1) return s.substring(hash + 1);
        int slash = s.lastIndexOf('/');
        if (slash >= 0 && slash < s.length() - 1) return s.substring(slash + 1);
        if (s.startsWith(":")) return s.substring(1);
        return s;
    }
}
