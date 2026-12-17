package com.ontomind.rule.validation;

import java.util.*;

/**
 * SWRL 规则相似度计算器
 * <p>
 * 通过解析 SWRL 规则为结构化 Atom，将变量名规范化后计算 Atom 集合的 Jaccard 相似度。
 * 核心算法保证结构相同但变量命名不同的规则被识别为等价。
 * </p>
 *
 * <p>使用方式：</p>
 * <pre>
 *   SwrlSimilarityCalculator calc = new SwrlSimilarityCalculator();
 *   SimilarityScore score = calc.compute(swrl1, swrl2);
 *   if (score != null && score.getCombined() >= 0.6) { ... }
 * </pre>
 */
public class SwrlSimilarityCalculator {

    /** 解析缓存：swrlText → ParseResult，避免重复解析 */
    private final Map<String, ParseResult> parseCache = new HashMap<>();

    /**
     * 解析结果（规范化后，可直接用于比较）
     */
    public static class ParseResult {
        private final List<String> bodySignatures;
        private final List<String> headSignatures;
        private final Set<String> bodySignatureSet;
        private final Set<String> headSignatureSet;
        private final List<SwrlSyntaxValidator.ParsedAtom> bodyAtoms;
        private final List<SwrlSyntaxValidator.ParsedAtom> headAtoms;
        /** 原始变量名 → 规范化变量名（如 ?x → v0） */
        private final Map<String, String> canonicalVarMap;

        public ParseResult(List<String> bodySignatures, List<String> headSignatures,
                           List<SwrlSyntaxValidator.ParsedAtom> bodyAtoms,
                           List<SwrlSyntaxValidator.ParsedAtom> headAtoms,
                           Map<String, String> canonicalVarMap) {
            this.bodySignatures = Collections.unmodifiableList(bodySignatures);
            this.headSignatures = Collections.unmodifiableList(headSignatures);
            this.bodySignatureSet = Collections.unmodifiableSet(new LinkedHashSet<>(bodySignatures));
            this.headSignatureSet = Collections.unmodifiableSet(new LinkedHashSet<>(headSignatures));
            this.bodyAtoms = Collections.unmodifiableList(bodyAtoms);
            this.headAtoms = Collections.unmodifiableList(headAtoms);
            this.canonicalVarMap = Collections.unmodifiableMap(canonicalVarMap);
        }

        public List<String> getBodySignatures() { return bodySignatures; }
        public List<String> getHeadSignatures() { return headSignatures; }
        public Set<String> getBodySignatureSet() { return bodySignatureSet; }
        public Set<String> getHeadSignatureSet() { return headSignatureSet; }
        public List<SwrlSyntaxValidator.ParsedAtom> getBodyAtoms() { return bodyAtoms; }
        public List<SwrlSyntaxValidator.ParsedAtom> getHeadAtoms() { return headAtoms; }
        public Map<String, String> getCanonicalVarMap() { return canonicalVarMap; }
    }

    /**
     * 相似度得分（含解析结果引用，用于构建 diff）
     */
    public static class SimilarityScore {
        private final double combined;   // 0.4 * head + 0.6 * body
        private final double head;
        private final double body;
        /** 规范化后的 Body 签名交/差集 */
        private final Set<String> bodyCommon, bodyOnly1, bodyOnly2;
        /** 规范化后的 Head 签名交/差集 */
        private final Set<String> headCommon, headOnly1, headOnly2;
        /** 两条规则的解析结果（含规范化签名） */
        private final ParseResult pr1, pr2;

        public SimilarityScore(double head, double body,
                               Set<String> bodyCommon, Set<String> bodyOnly1, Set<String> bodyOnly2,
                               Set<String> headCommon, Set<String> headOnly1, Set<String> headOnly2,
                               ParseResult pr1, ParseResult pr2) {
            this.head = head;
            this.body = body;
            this.combined = 0.4 * head + 0.6 * body;
            this.bodyCommon = Collections.unmodifiableSet(bodyCommon);
            this.bodyOnly1 = Collections.unmodifiableSet(bodyOnly1);
            this.bodyOnly2 = Collections.unmodifiableSet(bodyOnly2);
            this.headCommon = Collections.unmodifiableSet(headCommon);
            this.headOnly1 = Collections.unmodifiableSet(headOnly1);
            this.headOnly2 = Collections.unmodifiableSet(headOnly2);
            this.pr1 = pr1;
            this.pr2 = pr2;
        }

        public double getCombined() { return combined; }
        public double getHead() { return head; }
        public double getBody() { return body; }
        public Set<String> getBodyCommon() { return bodyCommon; }
        public Set<String> getBodyOnly1() { return bodyOnly1; }
        public Set<String> getBodyOnly2() { return bodyOnly2; }
        public Set<String> getHeadCommon() { return headCommon; }
        public Set<String> getHeadOnly1() { return headOnly1; }
        public Set<String> getHeadOnly2() { return headOnly2; }
        public ParseResult getPr1() { return pr1; }
        public ParseResult getPr2() { return pr2; }

        /** 合并 body+head 的公共签名 */
        public List<String> getCommonSignatures() {
            Set<String> all = new LinkedHashSet<>(bodyCommon);
            all.addAll(headCommon);
            return new ArrayList<>(all);
        }
        public List<String> getOnlyInFirstSignatures() {
            Set<String> all = new LinkedHashSet<>(bodyOnly1);
            all.addAll(headOnly1);
            return new ArrayList<>(all);
        }
        public List<String> getOnlyInSecondSignatures() {
            Set<String> all = new LinkedHashSet<>(bodyOnly2);
            all.addAll(headOnly2);
            return new ArrayList<>(all);
        }
    }

    // ==================== 公共方法 ====================

    /**
     * 计算两条 SWRL 规则的相似度
     *
     * @param swrl1 第一条 SWRL 表达式
     * @param swrl2 第二条 SWRL 表达式
     * @return 相似度得分，解析失败返回 null
     */
    public SimilarityScore compute(String swrl1, String swrl2) {
        ParseResult pr1 = parseOrCached(swrl1);
        ParseResult pr2 = parseOrCached(swrl2);

        if (pr1 == null || pr2 == null) return null;

        // Body 相似度
        double bodySim = jaccard(pr1.getBodySignatureSet(), pr2.getBodySignatureSet());

        // Head 相似度
        double headSim = jaccard(pr1.getHeadSignatureSet(), pr2.getHeadSignatureSet());

        // 分别计算 body 和 head 的 diff 集合
        Set<String> bodyCommon = new LinkedHashSet<>(pr1.getBodySignatureSet());
        bodyCommon.retainAll(pr2.getBodySignatureSet());
        Set<String> bodyOnly1 = new LinkedHashSet<>(pr1.getBodySignatureSet());
        bodyOnly1.removeAll(pr2.getBodySignatureSet());
        Set<String> bodyOnly2 = new LinkedHashSet<>(pr2.getBodySignatureSet());
        bodyOnly2.removeAll(pr1.getBodySignatureSet());

        Set<String> headCommon = new LinkedHashSet<>(pr1.getHeadSignatureSet());
        headCommon.retainAll(pr2.getHeadSignatureSet());
        Set<String> headOnly1 = new LinkedHashSet<>(pr1.getHeadSignatureSet());
        headOnly1.removeAll(pr2.getHeadSignatureSet());
        Set<String> headOnly2 = new LinkedHashSet<>(pr2.getHeadSignatureSet());
        headOnly2.removeAll(pr1.getHeadSignatureSet());

        return new SimilarityScore(headSim, bodySim,
                bodyCommon, bodyOnly1, bodyOnly2,
                headCommon, headOnly1, headOnly2,
                pr1, pr2);
    }

    /**
     * 获取解析结果（带缓存）
     */
    public ParseResult parseOrCached(String swrl) {
        if (swrl == null || swrl.isBlank()) return null;
        return parseCache.computeIfAbsent(swrl.trim(), this::doParse);
    }

    /**
     * 清除解析缓存
     */
    public void clearCache() {
        parseCache.clear();
    }

    // ==================== 解析逻辑 ====================

    /**
     * 解析 SWRL → ParseResult（可能返回 null 表示解析失败）
     */
    private ParseResult doParse(String swrl) {
        SwrlSyntaxValidator validator = new SwrlSyntaxValidator();
        SwrlSyntaxValidator.ValidationResult vr = validator.validate(swrl, null, null);

        @SuppressWarnings("unchecked")
        List<SwrlSyntaxValidator.ParsedAtom> bodyAtoms =
                (List<SwrlSyntaxValidator.ParsedAtom>) vr.getParsed().get("body");
        @SuppressWarnings("unchecked")
        List<SwrlSyntaxValidator.ParsedAtom> headAtoms =
                (List<SwrlSyntaxValidator.ParsedAtom>) vr.getParsed().get("head");

        if (bodyAtoms == null) bodyAtoms = Collections.emptyList();
        if (headAtoms == null) headAtoms = Collections.emptyList();

        // 只要 body 或 head 有 atom，就参与比较（容忍部分解析错误）
        // 完全不包含 -> 导致 body/head 均为空时，跳过
        if (bodyAtoms.isEmpty() && headAtoms.isEmpty()) return null;

        // 第1步：收集所有变量并按首次出现顺序分配规范化名称
        Map<String, String> canonicalVarMap = buildCanonicalVarMap(bodyAtoms, headAtoms);

        // 第2步：为每个 atom 生成规范化签名
        List<String> bodySignatures = new ArrayList<>();
        for (SwrlSyntaxValidator.ParsedAtom atom : bodyAtoms) {
            bodySignatures.add(buildSignature(atom, canonicalVarMap));
        }

        List<String> headSignatures = new ArrayList<>();
        for (SwrlSyntaxValidator.ParsedAtom atom : headAtoms) {
            headSignatures.add(buildSignature(atom, canonicalVarMap));
        }

        return new ParseResult(bodySignatures, headSignatures, bodyAtoms, headAtoms, canonicalVarMap);
    }

    // ==================== 变量规范化 ====================

    /**
     * 按 atom 遍历顺序，为每个变量分配规范化名称：v0, v1, v2, ...
     */
    private Map<String, String> buildCanonicalVarMap(
            List<SwrlSyntaxValidator.ParsedAtom> bodyAtoms,
            List<SwrlSyntaxValidator.ParsedAtom> headAtoms) {

        Map<String, String> varMap = new LinkedHashMap<>();
        int counter = 0;

        // 先遍历 body，再遍历 head
        for (SwrlSyntaxValidator.ParsedAtom atom : bodyAtoms) {
            counter = collectVars(atom, varMap, counter);
        }
        for (SwrlSyntaxValidator.ParsedAtom atom : headAtoms) {
            counter = collectVars(atom, varMap, counter);
        }

        return varMap;
    }

    /**
     * 从 atom 中提取变量名，代入规范化映射
     */
    private int collectVars(SwrlSyntaxValidator.ParsedAtom atom, Map<String, String> varMap, int counter) {
        Map<String, Object> f = atom.getFields();

        // variable1
        if (f.containsKey("variable1") && f.get("variable1") != null) {
            String varName = f.get("variable1").toString();
            if (!varMap.containsKey(varName)) {
                varMap.put(varName, "v" + counter);
                counter++;
            }
        }

        // variable2 (仅当是变量时)
        if (f.containsKey("variable2") && f.get("variable2") != null
                && "VARIABLE".equals(f.get("variable2Type"))) {
            String varName = f.get("variable2").toString();
            if (!varMap.containsKey(varName)) {
                varMap.put(varName, "v" + counter);
                counter++;
            }
        }

        // builtin args 中的变量
        if (f.containsKey("args")) {
            @SuppressWarnings("unchecked")
            List<Map<String, String>> args = (List<Map<String, String>>) f.get("args");
            if (args != null) {
                for (Map<String, String> arg : args) {
                    if ("VARIABLE".equals(arg.get("type")) && arg.get("value") != null) {
                        String varName = arg.get("value");
                        if (!varMap.containsKey(varName)) {
                            varMap.put(varName, "v" + counter);
                            counter++;
                        }
                    }
                }
            }
        }

        return counter;
    }

    // ==================== 签名生成 ====================

    /**
     * 为 atom 生成规范化签名
     * <p>格式示例：</p>
     * <ul>
     *   <li>CLASS:  "C|ClassName"</li>
     *   <li>OBJECT_PROPERTY: "OP|propName|v0|v1"</li>
     *   <li>DATA_PROPERTY:   "DP|propName|v0|{literal}"</li>
     *   <li>BUILTIN: "B|swrlb:gt|v0|{10}"</li>
     *   <li>SAME_AS: "SA|v0|v1"</li>
     *   <li>DIFFERENT_FROM: "DF|v0|v1"</li>
     * </ul>
     */
    private String buildSignature(SwrlSyntaxValidator.ParsedAtom atom, Map<String, String> varMap) {
        Map<String, Object> f = atom.getFields();
        String type = atom.getType();
        StringBuilder sb = new StringBuilder();

        switch (type) {
            case "CLASS":
                sb.append("C|").append(f.getOrDefault("className", "?"));
                break;

            case "OBJECT_PROPERTY":
                sb.append("OP|").append(f.getOrDefault("propertyName", "?"));
                sb.append("|").append(canonicalVar(f.get("variable1"), varMap));
                sb.append("|").append(canonicalVar(f.get("variable2"), varMap));
                break;

            case "DATA_PROPERTY":
                sb.append("DP|").append(f.getOrDefault("propertyName", "?"));
                sb.append("|").append(canonicalVar(f.get("variable1"), varMap));
                sb.append("|{").append(f.getOrDefault("variable2", "?")).append("}");
                break;

            case "BUILTIN":
                sb.append("B|").append(f.getOrDefault("builtinName", "?"));
                @SuppressWarnings("unchecked")
                List<Map<String, String>> args = (List<Map<String, String>>) f.get("args");
                if (args != null) {
                    for (Map<String, String> arg : args) {
                        sb.append("|");
                        if ("VARIABLE".equals(arg.get("type"))) {
                            sb.append(canonicalVar(arg.get("value"), varMap));
                        } else {
                            sb.append("{").append(arg.getOrDefault("value", "?")).append("}");
                        }
                    }
                }
                break;

            case "SAME_AS":
                sb.append("SA|").append(canonicalVar(f.get("variable1"), varMap));
                sb.append("|").append(canonicalVar(f.get("variable2"), varMap));
                break;

            case "DIFFERENT_FROM":
                sb.append("DF|").append(canonicalVar(f.get("variable1"), varMap));
                sb.append("|").append(canonicalVar(f.get("variable2"), varMap));
                break;

            default:
                // 未知类型，用所有字段生成通用签名
                sb.append("UNK|").append(type);
                for (Map.Entry<String, Object> entry : f.entrySet()) {
                    sb.append("|").append(entry.getKey()).append("=").append(entry.getValue());
                }
                break;
        }

        return sb.toString();
    }

    /**
     * 获取变量的规范化名称；如果变量不在映射中（不应发生），返回原值
     */
    private String canonicalVar(Object varName, Map<String, String> varMap) {
        if (varName == null) return "?";
        String name = varName.toString();
        return varMap.getOrDefault(name, name);
    }

    // ==================== Jaccard 相似度 ====================

    /**
     * 计算两个集合的 Jaccard 相似度：|A ∩ B| / |A ∪ B|
     * <p>两个集合都为空时返回 1.0（都无 head/body atom）</p>
     * <p>一个集合为空时返回 0.0</p>
     */
    private double jaccard(Set<String> set1, Set<String> set2) {
        if (set1.isEmpty() && set2.isEmpty()) return 1.0;
        if (set1.isEmpty() || set2.isEmpty()) return 0.0;

        Set<String> intersection = new LinkedHashSet<>(set1);
        intersection.retainAll(set2);

        Set<String> union = new LinkedHashSet<>(set1);
        union.addAll(set2);

        return (double) intersection.size() / union.size();
    }
}
