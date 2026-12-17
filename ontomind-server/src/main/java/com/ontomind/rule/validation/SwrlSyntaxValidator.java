package com.ontomind.rule.validation;

import com.ontomind.rule.service.SwrlBuiltinCatalog;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * SWRL 表面语法解析与校验器
 * <p>
 * 解析 SWRL 表达式语法（非 RDF/XML）：
 * <pre>
 *   Atom1 ^ Atom2 ^ ... -> Head1 ^ Head2
 * </pre>
 * <p>
 * Atom 类型：
 * <ul>
 *   <li>ClassAtom:       ClassName(?var)</li>
 *   <li>ObjectPropertyAtom: propName(?v1, ?v2)</li>
 *   <li>DataPropertyAtom:   propName(?v1, ?v2) 或 propName(?v1, "literal")</li>
 *   <li>BuiltinAtom:     swrlb:name(arg1, arg2, ...)</li>
 *   <li>SameAsAtom:      SameAs(?v1, ?v2)</li>
 *   <li>DifferentFromAtom: DifferentFrom(?v1, ?v2)</li>
 * </ul>
 */
@Slf4j
public class SwrlSyntaxValidator {

    // Atom 类型标识
    public enum AtomType {
        CLASS("Class"),
        OBJECT_PROPERTY("ObjectProperty"),
        DATA_PROPERTY("DataProperty"),
        BUILTIN("Builtin"),
        SAME_AS("SameAs"),
        DIFFERENT_FROM("DifferentFrom");

        private final String label;

        AtomType(String label) { this.label = label; }
        public String getLabel() { return label; }
    }

    /** 校验问题 */
    public static class Issue {
        private final String type;     // ERROR / WARNING
        private final String message;
        private final Integer position; // 字符串中的大致位置

        public Issue(String type, String message, Integer position) {
            this.type = type;
            this.message = message;
            this.position = position;
        }

        public String getType() { return type; }
        public String getMessage() { return message; }
        public Integer getPosition() { return position; }
    }

    /** 解析后的 Atom */
    public static class ParsedAtom {
        private final String type;
        private final Map<String, Object> fields;

        public ParsedAtom(String type, Map<String, Object> fields) {
            this.type = type;
            this.fields = fields;
        }

        public String getType() { return type; }
        public Map<String, Object> getFields() { return fields; }
    }

    /** 校验结果 */
    public static class ValidationResult {
        private final boolean valid;
        private final List<Issue> errors;
        private final List<Issue> warnings;
        private final Map<String, Object> parsed; // 解析后的结构化结果
        private final List<String> variables;

        public ValidationResult(boolean valid, List<Issue> errors, List<Issue> warnings,
                                List<ParsedAtom> bodyAtoms, List<ParsedAtom> headAtoms,
                                List<String> variables) {
            this.valid = valid;
            this.errors = Collections.unmodifiableList(errors);
            this.warnings = Collections.unmodifiableList(warnings);
            this.variables = Collections.unmodifiableList(variables);
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("body", bodyAtoms);
            p.put("head", headAtoms);
            this.parsed = Collections.unmodifiableMap(p);
        }

        public boolean isValid() { return valid; }
        public List<Issue> getErrors() { return errors; }
        public List<Issue> getWarnings() { return warnings; }
        public Map<String, Object> getParsed() { return parsed; }
        public List<String> getVariables() { return variables; }
    }

    // ---- Regex patterns ----

    // 匹配变量: ?varName
    private static final Pattern VAR_PATTERN = Pattern.compile("\\?(\\w[\\w-]*)");
    // 匹配带引号的字面量: "value" 或 'value'
    private static final Pattern LITERAL_PATTERN = Pattern.compile("\"([^\"]*)\"|'([^']*)'");
    // 匹配数字字面量: 123, 3.14, -5
    private static final Pattern NUMBER_PATTERN = Pattern.compile("^-?\\d+(\\.\\d+)?$");
    // 匹配 ClassAtom: ClassName(?var)
    private static final Pattern CLASS_ATOM = Pattern.compile(
            "^([\\w:][\\w.:-]*)\\s*\\(\\s*\\?(\\w[\\w-]*)\\s*\\)$");
    // 匹配 PropertyAtom: propName(?v1, ?v2 或 "literal" 或 数字)
    private static final Pattern PROP_ATOM = Pattern.compile(
            "^([\\w:][\\w.:-]*)\\s*\\(\\s*\\?(\\w[\\w-]*)\\s*,\\s*(.+)\\s*\\)$");
    // 匹配 BuiltinAtom: swrlb:name(args...) 或 swrlx:name(args...)（OxiRS 扩展内置，如 dateAdd）
    private static final Pattern BUILTIN_ATOM = Pattern.compile(
            "^((?:swrlb|swrlx):[\\w]+)\\s*\\((.+)\\)$");
    // 匹配 SameAs/DifferentFrom
    private static final Pattern SAME_AS_ATOM = Pattern.compile(
            "^SameAs\\s*\\(\\s*\\?(\\w[\\w-]*)\\s*,\\s*\\?(\\w[\\w-]*)\\s*\\)$");
    private static final Pattern DIFF_FROM_ATOM = Pattern.compile(
            "^DifferentFrom\\s*\\(\\s*\\?(\\w[\\w-]*)\\s*,\\s*\\?(\\w[\\w-]*)\\s*\\)$");

    /**
     * 校验 SWRL 表达式
     *
     * @param swrlText        SWRL 表达式字符串
     * @param knownClasses    已知的本体类 IRI 集合（可为 null 跳过类存在性校验）
     * @param knownProperties 已知的属性 IRI 集合（可为 null 跳过属性存在性校验）
     * @return 校验结果
     */
    public ValidationResult validate(String swrlText, Set<String> knownClasses, Set<String> knownProperties) {
        List<Issue> errors = new ArrayList<>();
        List<Issue> warnings = new ArrayList<>();
        List<ParsedAtom> bodyAtoms = new ArrayList<>();
        List<ParsedAtom> headAtoms = new ArrayList<>();
        Set<String> variables = new LinkedHashSet<>();

        if (swrlText == null || swrlText.trim().isEmpty()) {
            errors.add(new Issue("ERROR", "SWRL 表达式不能为空", 0));
            return new ValidationResult(false, errors, warnings, bodyAtoms, headAtoms, new ArrayList<>());
        }

        String trimmed = swrlText.trim();

        // 多行输入（每条一行、含多个箭头，典型 if-else 拆分产物）：拆分为单条规则逐条校验并聚合，
        // 避免整段被 split("->") 切成多段而误报「必须包含恰好一个 '->'」。
        List<String> rules = splitRules(trimmed);
        if (rules.size() > 1) {
            return validateMultiple(rules, knownClasses, knownProperties);
        }

        // 1. 分割 body 和 head（兼容 ASCII -> 与 Unicode → / => ，与 generateSwrlImp 一致）
        String[] parts = trimmed.split("->|→|=>");
        if (parts.length != 2) {
            errors.add(new Issue("ERROR", "SWRL 表达式必须包含恰好一个 '->'（或 '→'）箭头，分隔条件和结论",
                    Math.max(0, trimmed.indexOf("->"))));
            if (parts.length < 2) {
                return new ValidationResult(false, errors, warnings, bodyAtoms, headAtoms, new ArrayList<>());
            }
        }

        String bodyPart = parts[0].trim();
        String headPart = (parts.length >= 2) ? parts[1].trim() : "";

        if (bodyPart.isEmpty()) {
            errors.add(new Issue("ERROR", "SWRL 规则体 (Body / IF 部分) 不能为空", 0));
        }
        if (headPart.isEmpty()) {
            errors.add(new Issue("ERROR", "SWRL 规则头 (Head / THEN 部分) 不能为空",
                    trimmed.length()));
        }

        // 2. 解析 body atoms
        List<String> bodyAtomStrs = splitAtoms(bodyPart);
        Set<String> bodyVars = new LinkedHashSet<>();
        for (int i = 0; i < bodyAtomStrs.size(); i++) {
            String atomStr = bodyAtomStrs.get(i).trim();
            if (atomStr.isEmpty()) continue;
            int pos = bodyPart.indexOf(atomStr);
            try {
                ParsedAtom atom = parseAtom(atomStr, knownClasses, knownProperties, errors, warnings, pos);
                if (atom != null) {
                    bodyAtoms.add(atom);
                    extractVars(atom, bodyVars);
                }
            } catch (Exception e) {
                errors.add(new Issue("ERROR", "无法解析 Body Atom #" + (i + 1) + ": " + atomStr + " — " + e.getMessage(), pos));
            }
        }
        variables.addAll(bodyVars);

        // 3. 解析 head atoms
        List<String> headAtomStrs = splitAtoms(headPart);
        Set<String> headVars = new LinkedHashSet<>();
        for (int i = 0; i < headAtomStrs.size(); i++) {
            String atomStr = headAtomStrs.get(i).trim();
            if (atomStr.isEmpty()) continue;
            int pos = trimmed.indexOf(headPart) + headPart.indexOf(atomStr);
            try {
                ParsedAtom atom = parseAtom(atomStr, knownClasses, knownProperties, errors, warnings, pos);
                if (atom != null) {
                    headAtoms.add(atom);
                    extractVars(atom, headVars);
                }
            } catch (Exception e) {
                errors.add(new Issue("ERROR", "无法解析 Head Atom #" + (i + 1) + ": " + atomStr + " — " + e.getMessage(), pos));
            }
        }
        variables.addAll(headVars);

        // 4. SWRL 安全性校验：Head 中的变量必须全部出现在 Body 中
        Set<String> headOnly = new LinkedHashSet<>(headVars);
        headOnly.removeAll(bodyVars);
        if (!headOnly.isEmpty()) {
            for (String var : headOnly) {
                errors.add(new Issue("ERROR",
                        "变量 ?" + var + " 出现在 Head 中但未在 Body 中声明（违反 SWRL 安全性条件）",
                        trimmed.indexOf("?" + var)));
            }
        }

        // 4b. Head 主语变量缺少 ClassAtom：写回目标类可能无法确定（只通过属性原子引入）。
        //     推理写回按 head 主语的 ClassAtom / 属性 domain 确定目标类；缺失时可能写到错误的类，
        //     表现为规则命中但图里查不到。这里只告警（不阻断），建议补 Class(?var)。
        Set<String> bodyClassVars = new LinkedHashSet<>();
        for (ParsedAtom a : bodyAtoms) {
            if (AtomType.CLASS.name().equals(a.getType())) {
                Object v = a.getFields().get("variable1");
                if (v != null) bodyClassVars.add(v.toString());
            }
        }
        Set<String> warnedHeadVars = new LinkedHashSet<>();
        for (ParsedAtom a : headAtoms) {
            String type = a.getType();
            // head 类断言（rdf:type）本身已给出目标类，不在本告警范围
            if (!(AtomType.OBJECT_PROPERTY.name().equals(type)
                    || AtomType.DATA_PROPERTY.name().equals(type))) continue;
            Object propName = a.getFields().get("propertyName");
            String propNameStr = propName == null ? "" : propName.toString();
            if ("type".equals(propNameStr) || "rdf:type".equals(propNameStr)) continue;
            Object v = a.getFields().get("variable1");
            if (v == null) continue;
            String var = v.toString();
            if (bodyClassVars.contains(var) || !warnedHeadVars.add(var)) continue;
            warnings.add(new Issue("WARNING",
                    "Head 主语变量 ?" + var + " 在 Body 中没有 ClassAtom（仅通过属性原子引入）。"
                            + "推理写回需要据此确定目标类；建议补 Class(?" + var + ")，"
                            + "通过对象属性引入时用该属性的 range 类。",
                    Math.max(0, trimmed.indexOf("?" + var))));
        }

        // 5. 变量使用情况：Body-only 变量是合法的（用于过滤/约束），无需警告
        //    Head-only 变量已在第4步作为 ERROR 捕获（违反 SWRL 安全性条件）

        // 6. 聚合规则自引用退化检测：sum/count/avg/... 结果写回被聚合的属性自身 → 得到恒等/自身值而非真正聚合
        String selfRef = detectSelfReferencingAggregate(trimmed);
        if (selfRef != null) {
            warnings.add(new Issue("WARNING", selfRef, 0));
        }

        // 7. 聚合内置被聚合值变量未绑定检测（如 avg(?avg, ?score) 漏写 hasScore(?s, ?score)）→ 聚合 0 命中，作为硬错误
        String unboundAgg = detectUnboundAggregateValue(trimmed);
        if (unboundAgg != null) {
            errors.add(new Issue("ERROR", unboundAgg, 0));
        }

        // 8. count 结果与 0 比较的反模式（count 恒 ≥ 1，与 0 比较恒 0 命中）→ 作为告警
        String countZero = detectCountZeroMatch(trimmed);
        if (countZero != null) {
            warnings.add(new Issue("WARNING", countZero, 0));
        }

        // 9. 聚合结果变量在 body 里被比较 builtin 使用（聚合结果只在 head 绑定，body 占位恒 0 命中）→ 作为告警
        String aggCompared = detectAggregateResultComparedInBody(trimmed);
        if (aggCompared != null) {
            warnings.add(new Issue("WARNING", aggCompared, 0));
        }

        boolean valid = errors.isEmpty();
        return new ValidationResult(valid, errors, warnings, bodyAtoms, headAtoms, new ArrayList<>(variables));
    }

    /**
     * 多条规则逐条校验并聚合结果：每条 error/warning 前缀「规则#N」，
     * parsed（body/head atoms）与 variables 取各条规则的并集。
     * 用于多行输入（if-else 拆分产物）的统一校验入口，与 RuleController 的批量校验语义一致。
     */
    public ValidationResult validateMultiple(List<String> rules, Set<String> knownClasses, Set<String> knownProperties) {
        List<Issue> errors = new ArrayList<>();
        List<Issue> warnings = new ArrayList<>();
        List<ParsedAtom> bodyAtoms = new ArrayList<>();
        List<ParsedAtom> headAtoms = new ArrayList<>();
        Set<String> variables = new LinkedHashSet<>();

        for (int i = 0; i < rules.size(); i++) {
            ValidationResult r = validate(rules.get(i), knownClasses, knownProperties);
            for (Issue e : r.getErrors()) {
                errors.add(new Issue(e.getType(), "规则#" + (i + 1) + " " + e.getMessage(), e.getPosition()));
            }
            for (Issue w : r.getWarnings()) {
                warnings.add(new Issue(w.getType(), "规则#" + (i + 1) + " " + w.getMessage(), w.getPosition()));
            }
            @SuppressWarnings("unchecked")
            List<ParsedAtom> b = (List<ParsedAtom>) r.getParsed().get("body");
            @SuppressWarnings("unchecked")
            List<ParsedAtom> h = (List<ParsedAtom>) r.getParsed().get("head");
            if (b != null) bodyAtoms.addAll(b);
            if (h != null) headAtoms.addAll(h);
            variables.addAll(r.getVariables());
        }
        return new ValidationResult(errors.isEmpty(), errors, warnings, bodyAtoms, headAtoms, new ArrayList<>(variables));
    }

    /** 将可能含多条规则（每条一行）的文本拆分为单条规则列表（与 RuleController.splitSwrlRules 对齐） */
    private List<String> splitRules(String text) {
        List<String> rules = new ArrayList<>();
        if (text == null || text.isBlank()) return rules;
        for (String rawLine : text.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("```") || line.startsWith("#")) continue;
            if (line.contains("->") || line.contains("→") || line.contains("=>")) rules.add(line);
        }
        return rules;
    }

    /** 按 ^ 或 ∧ 分割 Atom 列表（处理括号内嵌套的情况） */
    List<String> splitAtoms(String part) {
        List<String> atoms = new ArrayList<>();
        if (part == null || part.trim().isEmpty()) return atoms;

        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if ((c == '^' || c == '∧') && depth == 0) {
                String atom = current.toString().trim();
                if (!atom.isEmpty()) atoms.add(atom);
                current = new StringBuilder();
                continue;
            }
            current.append(c);
        }
        String last = current.toString().trim();
        if (!last.isEmpty()) atoms.add(last);
        return atoms;
    }

    /** 解析单个 Atom */
    ParsedAtom parseAtom(String atomStr, Set<String> knownClasses, Set<String> knownProperties,
                         List<Issue> errors, List<Issue> warnings, int position) {
        String trimmed = atomStr.trim();

        // SameAs
        Matcher sameAs = SAME_AS_ATOM.matcher(trimmed);
        if (sameAs.matches()) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("type", AtomType.SAME_AS.name());
            fields.put("variable1", sameAs.group(1));
            fields.put("variable2", sameAs.group(2));
            return new ParsedAtom(AtomType.SAME_AS.name(), fields);
        }

        // DifferentFrom
        Matcher diffFrom = DIFF_FROM_ATOM.matcher(trimmed);
        if (diffFrom.matches()) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("type", AtomType.DIFFERENT_FROM.name());
            fields.put("variable1", diffFrom.group(1));
            fields.put("variable2", diffFrom.group(2));
            return new ParsedAtom(AtomType.DIFFERENT_FROM.name(), fields);
        }

        // BuiltinAtom: swrlb:name(...)
        Matcher builtin = BUILTIN_ATOM.matcher(trimmed);
        if (builtin.matches()) {
            String builtinName = builtin.group(1);
            String argsStr = builtin.group(2);

            // 检查 builtin 名称是否合法（去掉 swrlb:/swrlx: 前缀）
            if (SwrlBuiltinCatalog.findByShortName(builtinName.substring(builtinName.indexOf(':') + 1)).isEmpty()) {
                warnings.add(new Issue("WARNING",
                        "Builtin 函数 '" + builtinName + "' 在已知目录中未找到，可能不被推理引擎支持",
                        position));
            }

            List<Map<String, String>> args = parseArgs(argsStr);
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("type", AtomType.BUILTIN.name());
            fields.put("builtinName", builtinName);
            fields.put("args", args);
            return new ParsedAtom(AtomType.BUILTIN.name(), fields);
        }

        // ClassAtom: ClassName(?var)
        Matcher classMatch = CLASS_ATOM.matcher(trimmed);
        if (classMatch.matches()) {
            String className = classMatch.group(1);
            String variable = classMatch.group(2);

            if (knownClasses != null && !knownClasses.isEmpty()
                    && !matchesKnownName(className, knownClasses)) {
                warnings.add(new Issue("WARNING",
                        "类 '" + className + "' 在当前本体中未找到，将被视为新类声明",
                        position));
            }

            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("type", AtomType.CLASS.name());
            fields.put("className", className);
            fields.put("variable1", variable);
            return new ParsedAtom(AtomType.CLASS.name(), fields);
        }

        // PropertyAtom: propName(?v1, ?v2 或 "literal" 或 数字)
        Matcher propMatch = PROP_ATOM.matcher(trimmed);
        if (propMatch.matches()) {
            String propName = propMatch.group(1);
            String subjectVar = propMatch.group(2);
            String objectPart = propMatch.group(3).trim();

            if (knownProperties != null && !knownProperties.isEmpty()
                    && !matchesKnownName(propName, knownProperties)) {
                warnings.add(new Issue("WARNING",
                        "属性 '" + propName + "' 在当前本体中未找到，将被视为新属性声明",
                        position));
            }

            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("propertyName", propName);
            fields.put("variable1", subjectVar);

            // 判断 objectPart 是变量还是字面量
            if (objectPart.startsWith("?")) {
                // 是变量 → ObjectProperty (或 DataProperty 的变量形式)
                fields.put("type", AtomType.OBJECT_PROPERTY.name());
                fields.put("variable2", objectPart.substring(1));
                fields.put("variable2Type", "VARIABLE");
            } else if (LITERAL_PATTERN.matcher(objectPart).matches() || NUMBER_PATTERN.matcher(objectPart).matches()) {
                // 是字面量 → DataProperty
                fields.put("type", AtomType.DATA_PROPERTY.name());
                String literalValue = objectPart;
                if (literalValue.startsWith("\"") && literalValue.endsWith("\"")) {
                    literalValue = literalValue.substring(1, literalValue.length() - 1);
                }
                fields.put("variable2", literalValue);
                fields.put("variable2Type", "LITERAL");
            } else {
                // 无法判断，暂按变量处理
                fields.put("type", AtomType.DATA_PROPERTY.name());
                fields.put("variable2", objectPart);
                fields.put("variable2Type", "VARIABLE");
                warnings.add(new Issue("WARNING",
                        "无法确定参数 '" + objectPart + "' 的类型，将按变量处理",
                        position));
            }
            return new ParsedAtom(fields.get("type").toString(), fields);
        }

        // 无法匹配任何已知 Atom 类型
        errors.add(new Issue("ERROR", "无法识别的 Atom 语法: '" + trimmed + "'", position));
        return null;
    }

    /** 解析 builtin 参数列表 */
    List<Map<String, String>> parseArgs(String argsStr) {
        List<Map<String, String>> args = new ArrayList<>();
        // 按逗号分割（处理嵌套括号）
        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < argsStr.length(); i++) {
            char c = argsStr.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == ',' && depth == 0) {
                args.add(parseArg(current.toString().trim()));
                current = new StringBuilder();
                continue;
            }
            current.append(c);
        }
        String last = current.toString().trim();
        if (!last.isEmpty()) args.add(parseArg(last));
        return args;
    }

    /** 解析单个 builtin 参数 */
    Map<String, String> parseArg(String arg) {
        Map<String, String> map = new LinkedHashMap<>();
        if (arg.startsWith("?")) {
            map.put("type", "VARIABLE");
            map.put("value", arg.substring(1));
        } else if (LITERAL_PATTERN.matcher(arg).matches()) {
            map.put("type", "LITERAL");
            String val = arg;
            if (val.startsWith("\"") && val.endsWith("\"")) {
                val = val.substring(1, val.length() - 1);
            }
            map.put("value", val);
        } else if (NUMBER_PATTERN.matcher(arg).matches()) {
            map.put("type", "LITERAL");
            map.put("value", arg);
        } else {
            map.put("type", "LITERAL");
            map.put("value", arg);
        }
        return map;
    }

    /**
     * 检查名称是否匹配已知词汇表。
     * 处理 : 前缀（默认命名空间简写），如 :Student 会同时尝试匹配 Student。
     */
    private boolean matchesKnownName(String name, Set<String> knownSet) {
        if (knownSet.contains(name)) return true;
        // 去掉前导 : 再匹配（:Student → Student）
        if (name.startsWith(":") && knownSet.contains(name.substring(1))) return true;
        // 加上前导 : 再匹配（Student → :Student）
        if (!name.startsWith(":") && knownSet.contains(":" + name)) return true;
        return false;
    }

    /** 从解析后的 Atom 中提取变量名 */
    void extractVars(ParsedAtom atom, Set<String> varSet) {
        Map<String, Object> f = atom.getFields();
        if (f.containsKey("variable1") && f.get("variable1") != null) {
            varSet.add(f.get("variable1").toString());
        }
        if (f.containsKey("variable2") && f.get("variable2") != null
                && "VARIABLE".equals(f.get("variable2Type"))) {
            varSet.add(f.get("variable2").toString());
        }
        if (f.containsKey("args")) {
            @SuppressWarnings("unchecked")
            List<Map<String, String>> args = (List<Map<String, String>>) f.get("args");
            for (Map<String, String> arg : args) {
                if ("VARIABLE".equals(arg.get("type"))) {
                    varSet.add(arg.get("value"));
                }
            }
        }
    }

    // ==================== 跨规则语义冲突检测（if-else 拆分场景） ====================

    /** 比较类内置函数原子：swrlb:op(arg1, arg2)，arg 为变量或数值常量 */
    private static final Pattern COMPARE_BUILTIN_ATOM = Pattern.compile(
            "^swrlb:(greaterThan|lessThan|greaterThanOrEqual|lessThanOrEqual|equal)\\s*\\(\\s*([^,()]+?)\\s*,\\s*([^,()]+?)\\s*\\)$");
    /** 数值常量（含负数/小数） */
    private static final Pattern NUMERIC_CONST = Pattern.compile("^-?\\d+(\\.\\d+)?$");

    /** 单条规则解析出的冲突检测信息 */
    private static class RuleConflictInfo {
        final List<String[]> headConsts = new ArrayList<>();   // {predicate, subjectVar, literalValue}
        final Map<String, List<Interval>> intervals = new LinkedHashMap<>(); // var -> 数值区间
    }

    /** 一个变量上的数值区间（一侧界可为 null 表示无界） */
    private static class Interval {
        final String var;
        final Double lower; final boolean lowerInc;
        final Double upper; final boolean upperInc;
        Interval(String var, Double lower, boolean lowerInc, Double upper, boolean upperInc) {
            this.var = var; this.lower = lower; this.lowerInc = lowerInc;
            this.upper = upper; this.upperInc = upperInc;
        }
    }

    /**
     * 跨规则语义冲突检测：针对同批保存的多条规则（典型 if-else 拆分产物）。
     * 当两条规则对「同一 head 数据属性 + 同一主体变量」写入「不同常量值」，且 body 对同一变量的
     * 数值区间重叠时，同一实例会同时命中两条规则、产生冲突结论（如 count&gt;5 与 count&lt;6 重叠于 (5,6)）。
     * <p>
     * 只做轻量启发式检测：能捕获互补条件写错（用 lessThan(?x, N+1) 近似 else）导致的区间重叠，
     * 不做完整的数值区间代数。
     *
     * @return 冲突描述列表（人类可读），无冲突返回空列表
     */
    public static List<String> detectCrossRuleConflicts(List<String> swrlRules) {
        return detectCrossRuleConflicts(swrlRules, java.util.Collections.emptySet());
    }

    /**
     * 跨规则语义冲突检测（多值属性感知）。多值数据属性（本体 isMultiValued=true）允许同一主体写入多个
     * 不同值，不再视为冲突（推理写回会保留全部值）。{@code multiValuedProps} 为多值属性短名集合（空/为 null 则不跳过）。
     */
    public static List<String> detectCrossRuleConflicts(List<String> swrlRules, java.util.Set<String> multiValuedProps) {
        List<String> conflicts = new ArrayList<>();
        if (swrlRules == null || swrlRules.size() < 2) return conflicts;

        List<RuleConflictInfo> infos = new ArrayList<>();
        for (String r : swrlRules) infos.add(parseConflictInfo(r));

        for (int i = 0; i < infos.size(); i++) {
            for (int j = i + 1; j < infos.size(); j++) {
                RuleConflictInfo a = infos.get(i);
                RuleConflictInfo b = infos.get(j);
                for (String[] h1 : a.headConsts) {
                    for (String[] h2 : b.headConsts) {
                        if (!h1[0].equals(h2[0]) || !h1[1].equals(h2[1])) continue; // 同谓词 + 同主体变量
                        if (h1[2].equals(h2[2])) continue; // 常量值相同不冲突
                        // 多值属性：同一主体写多个不同值是合法行为，跳过冲突判定
                        if (isMultiValuedName(h1[0], multiValuedProps)) continue;
                        if (overlapsOnAnyVar(a.intervals, b.intervals)) {
                            conflicts.add("规则#" + (i + 1) + " 与 规则#" + (j + 1)
                                    + " 对同一属性 " + h1[0] + " 写入冲突结论（\"" + h1[2] + "\" / \"" + h2[2]
                                    + "\"），且 body 数值区间重叠——同一实例可能同时命中两条规则，请使用互补比较符（如 greaterThan 对应 lessThanOrEqual）");
                        }
                    }
                }
            }
        }
        return conflicts;
    }

    /** 将 SWRL 谓词名归一化为裸名（去 : 前缀 / # / 命名空间），并与多值属性短名集合匹配。 */
    private static boolean isMultiValuedName(String pred, java.util.Set<String> multiValuedProps) {
        if (pred == null || multiValuedProps == null || multiValuedProps.isEmpty()) return false;
        if (multiValuedProps.contains(pred)) return true;
        int cut = Math.max(pred.lastIndexOf('#'), Math.max(pred.lastIndexOf('/'), pred.lastIndexOf(':')));
        return cut >= 0 && multiValuedProps.contains(pred.substring(cut + 1));
    }

    /** 聚合 builtin 短名集合（结果变量=第一个参数，须等于 head object 才构成集合聚合） */
    private static final Set<String> AGGREGATE_FUNCS =
            new HashSet<>(Arrays.asList("sum", "count", "avg", "mean", "min", "max"));

    /**
     * 检测聚合规则自引用退化：聚合 builtin（sum/count/avg/mean/min/max）的结果变量等于 head 的 object，
     * 且 head 的属性谓词同时出现在 body、且该 body 属性绑定着被聚合的输入变量（count 场景绑定任意值）。
     * <p>
     * 这种规则把聚合结果写回被聚合的属性自身，得到每个实例自身的值而非真正的聚合结果，典型如
     * 「所有学生成绩求和」被写成 {@code (?x hasScore ?score) ^ sum(?total, ?score) -> (?x hasScore ?total)}：
     * 按 ?x 分组每组只有一条成绩，求和=该成绩本身，写回 hasScore 后与旧值相同 → 0 新推断。
     *
     * @return 问题描述（人类可读，含修正建议），无此问题返回 null
     */
    public static String detectSelfReferencingAggregate(String swrlText) {
        if (swrlText == null || swrlText.isBlank()) return null;
        String trimmed = swrlText.trim();
        String[] parts = trimmed.split("->|→|=>");
        if (parts.length < 2) return null;
        SwrlSyntaxValidator v = new SwrlSyntaxValidator();
        String body = parts[0].trim();
        String head = parts[1].trim();

        // head 属性原子：prop(?subj, ?obj)，取第一个属性原子的谓词与对象变量
        String headProp = null;
        String headObjVar = null;
        for (String atom : v.splitAtoms(head)) {
            Matcher m = PROP_ATOM.matcher(atom.trim());
            if (m.matches()) {
                headProp = m.group(1);
                String obj = m.group(3).trim();
                if (obj.startsWith("?")) headObjVar = obj.substring(1);
                break;
            }
        }
        if (headProp == null || headObjVar == null) return null;

        // body 聚合 builtin：swrlb:(sum|count|avg|mean|min|max)(?result[, ?arg])，?result == headObjVar
        String aggFunc = null;
        String aggArg = null; // count 为 null（计数绑定条数，不聚合某属性）
        for (String atom : v.splitAtoms(body)) {
            Matcher bm = BUILTIN_ATOM.matcher(atom.trim());
            if (!bm.matches()) continue;
            String fn = bm.group(1);
            if (fn.startsWith("swrlb:")) fn = fn.substring("swrlb:".length());
            if (!AGGREGATE_FUNCS.contains(fn)) continue;
            List<Map<String, String>> args = v.parseArgs(bm.group(2));
            if (args.isEmpty() || !"VARIABLE".equals(args.get(0).get("type"))) continue;
            if (!headObjVar.equals(args.get(0).get("value"))) continue;
            if ("count".equals(fn)) {
                aggArg = null;
            } else if (args.size() >= 2 && "VARIABLE".equals(args.get(1).get("type"))) {
                aggArg = args.get(1).get("value");
            } else {
                continue;
            }
            aggFunc = fn;
            break;
        }
        if (aggFunc == null) return null;

        // body 属性原子：prop(?subj, ?obj) 且 prop == headProp；count 场景 obj 任意、其它场景 obj == aggArg
        for (String atom : v.splitAtoms(body)) {
            Matcher pm = PROP_ATOM.matcher(atom.trim());
            if (!pm.matches()) continue;
            if (!headProp.equals(pm.group(1))) continue;
            String obj = pm.group(3).trim();
            if (aggArg == null) {
                return "聚合规则把 " + aggFunc + " 结果写回 body 中已被读取的属性 '" + headProp
                        + "'（自引用退化），得到每个实例自身的值而非真正的聚合结果；求「全体总和」时 head 主语应写固定个体（如 :总分），"
                        + "求「每实例多值汇总」时 head 应写入另一个属性（如 hasTotalScore）";
            }
            if (obj.startsWith("?") && aggArg.equals(obj.substring(1))) {
                return "聚合规则把 " + aggFunc + " 结果写回被聚合的属性 '" + headProp
                        + "'（自引用退化），" + aggFunc + " 得到的是每个实例自身的值而非真正的聚合结果；求「全体总和」时 head 主语应写固定个体（如 :总分），"
                        + "求「每实例多值汇总」时 head 应写入另一个属性（如 hasTotalScore）";
            }
        }
        return null;
    }

    /**
     * 检测 head 引入 body 未绑定的变量（违反 SWRL 安全性条件）。
     * <p>这类规则的 head 变量永远无法绑定：推理引擎对未绑定变量返回 None，整条规则恒 0 产出。
     * 典型如 LLM 在 head 里写新个体变量 {@code AverageScore(?a) ^ averageScore(?a, ?avg)}，
     * 但 body 里从未声明 {@code ?a}。</p>
     *
     * @return head-only 变量的人类可读描述（含修正建议），无此问题返回 null
     */
    public static String detectUnboundHeadVariable(String swrlText) {
        if (swrlText == null || swrlText.isBlank()) return null;
        SwrlSyntaxValidator v = new SwrlSyntaxValidator();
        ValidationResult r = v.validate(swrlText, null, null);
        for (Issue e : r.getErrors()) {
            String m = e.getMessage();
            if (m != null && m.contains("Head 中但未在 Body 中声明")) {
                return m + "；该规则 head 变量永远无法绑定、恒 0 产出，请把对应 ClassAtom 移到 body"
                        + "（或 head 主体改用已绑定变量/固定个体）";
            }
        }
        return null;
    }

    /**
     * 检测聚合内置（sum/avg/mean/min/max）的「被聚合值」变量未在 body 绑定（如 avg(?avg, ?score)
     * 却漏写 hasScore(?s, ?score)）。这类规则 body 匹配出绑定、但聚合引擎对被聚合值拿不到数值 → 0 命中。
     *
     * @return 问题描述（含修正建议），无此问题返回 null
     */
    public static String detectUnboundAggregateValue(String swrlText) {
        if (swrlText == null || swrlText.isBlank()) return null;
        String trimmed = swrlText.trim();
        String[] parts = trimmed.split("->|→|=>");
        if (parts.length < 2) return null;
        SwrlSyntaxValidator v = new SwrlSyntaxValidator();
        String body = parts[0].trim();

        // body 里所有类/属性原子绑定的变量（被聚合值必须出现在这里，才有值可聚合）
        Set<String> boundVars = new LinkedHashSet<>();
        for (String atom : v.splitAtoms(body)) {
            String a = atom.trim();
            Matcher pm = PROP_ATOM.matcher(a);
            if (pm.matches()) {
                String obj = pm.group(3).trim();
                if (obj.startsWith("?")) boundVars.add(obj.substring(1));
                continue;
            }
            Matcher cm = CLASS_ATOM.matcher(a);
            if (cm.matches()) {
                boundVars.add(cm.group(2));
            }
        }

        // sum/avg/mean/min/max 的第二个参数 = 被聚合值，须在 boundVars 中（count 聚合的是绑定条数，无被聚合值，跳过）
        for (String atom : v.splitAtoms(body)) {
            String a = atom.trim();
            Matcher bm = BUILTIN_ATOM.matcher(a);
            if (!bm.matches()) continue;
            String fn = bm.group(1);
            if (fn.startsWith("swrlb:")) fn = fn.substring("swrlb:".length());
            if (!AGGREGATE_FUNCS.contains(fn) || "count".equals(fn)) continue;
            List<Map<String, String>> args = v.parseArgs(bm.group(2));
            if (args.size() < 2) continue;
            Map<String, String> arg1 = args.get(1);
            if (!"VARIABLE".equals(arg1.get("type"))) continue;
            String valueVar = arg1.get("value");
            if (!boundVars.contains(valueVar)) {
                return "聚合内置 " + fn + " 的「被聚合值」变量 ?" + valueVar
                        + " 未在 body 中绑定（body 里没有任何类/属性原子绑定它），聚合将 0 命中；"
                        + "请在 body 补上绑定它的属性原子（如 hasScore(?s, ?" + valueVar + ")）";
            }
        }
        return null;
    }

    /**
     * 检测「count 结果与 0 比较」的反模式（如 {@code count(?n) ^ swrlb:equal(?n, 0)}）。
     * <p>{@code swrlb:count} 只对 body 已存在的绑定条数计数；某实例零匹配时 body 根本不产生绑定，
     * count 不会被求值，因此 count 结果恒 ≥ 1，「与 0 比较」永不成立 → 规则恒 0 命中。
     * SWRL 无否证，「没有记录/不存在」应预物化成判别属性（如 hasXxxCount 对每个实例落值、含 0）再判 0，
     * 或按「降级纪律」留档。</p>
     *
     * @return 问题描述（含修正建议），无此问题返回 null
     */
    public static String detectCountZeroMatch(String swrlText) {
        if (swrlText == null || swrlText.isBlank()) return null;
        String trimmed = swrlText.trim();
        String[] parts = trimmed.split("->|→|=>");
        if (parts.length < 2) return null;
        SwrlSyntaxValidator v = new SwrlSyntaxValidator();
        String body = parts[0].trim();

        // 找出 body 里 count(?result) 的结果变量（count 聚合的是绑定条数，无被聚合值）
        String countResultVar = null;
        for (String atom : v.splitAtoms(body)) {
            Matcher bm = BUILTIN_ATOM.matcher(atom.trim());
            if (!bm.matches()) continue;
            String fn = bm.group(1);
            if (fn.startsWith("swrlb:")) fn = fn.substring("swrlb:".length());
            if (!"count".equals(fn)) continue;
            List<Map<String, String>> args = v.parseArgs(bm.group(2));
            if (args.isEmpty() || !"VARIABLE".equals(args.get(0).get("type"))) continue;
            countResultVar = args.get(0).get("value");
            break;
        }
        if (countResultVar == null) return null;

        // 该结果变量是否被 equal/lessThanOrEqual/lessThan 与 0（或 lessThan 与 1）比较
        for (String atom : v.splitAtoms(body)) {
            Matcher cm = COMPARE_BUILTIN_ATOM.matcher(atom.trim());
            if (!cm.matches()) continue;
            String op = cm.group(1);
            String a1 = cm.group(2).trim();
            String a2 = cm.group(3).trim();
            boolean dead = false;
            if ("equal".equals(op) || "lessThanOrEqual".equals(op) || "lessThan".equals(op)) {
                dead = varVsNum(countResultVar, a1, a2, 0.0);
            }
            if (!dead && "lessThan".equals(op)) {
                dead = varVsNum(countResultVar, a1, a2, 1.0); // lessThan(?n, 1) ≡ count == 0
            }
            if (dead) {
                return "count 结果变量 ?" + countResultVar + " 被 " + op + " 与 0 比较：count 只对已存在的绑定计数，"
                        + "零匹配分组不会被求值、count 恒 ≥ 1，该比较永不成立 → 规则恒 0 命中。SWRL 无否证，"
                        + "「没有记录/不存在」请预物化成判别属性（如 hasXxxCount 对每个实例落值、含 0）再判 0，"
                        + "或按「降级纪律」留档";
            }
        }
        return null;
    }

    /**
     * 检测「聚合结果变量在 body 里被比较 builtin 使用」的反模式（如 count(?n) ^ greaterThan(?n, 10)）。
     * <p>聚合内置（count/sum/avg/mean/min/max）的结果变量（第一个参数）只在 head 阶段绑定为 head 的 object；
     * body 匹配阶段聚合是占位 no-op（count 绑 "0"，sum/avg/... 绑占位值），此时对结果变量做比较恒为假
     * → 规则恒 0 命中。要比较聚合结果，必须拆两条规则：先聚合写 head（object=结果变量）落一个中间属性，
     * 再用另一条规则读该中间属性做比较；或把聚合结果预物化成判别属性（对每个实例落值、含 0）再判。</p>
     *
     * @return 问题描述（含修正建议），无此问题返回 null
     */
    public static String detectAggregateResultComparedInBody(String swrlText) {
        if (swrlText == null || swrlText.isBlank()) return null;
        String trimmed = swrlText.trim();
        String[] parts = trimmed.split("->|→|=>");
        if (parts.length < 2) return null;
        SwrlSyntaxValidator v = new SwrlSyntaxValidator();
        String body = parts[0].trim();

        // 1) 聚合内置结果变量（第一个参数）：count(?r) / sum|avg|mean|min|max(?r, ?arg)
        //    与 detectAggregate 同口径：count 单参；sum/avg/mean/min/max 双参（结果变量 + 被聚合值）。
        //    sum 的 3+ 参形式是 n 元加法（历史把 sum 当 add 别名），结果在 body 里算、可合法比较，须跳过。
        java.util.Map<String, String> aggResults = new LinkedHashMap<>(); // 结果变量名 -> 函数名
        for (String atom : v.splitAtoms(body)) {
            Matcher bm = BUILTIN_ATOM.matcher(atom.trim());
            if (!bm.matches()) continue;
            String fn = bm.group(1);
            if (fn.startsWith("swrlb:")) fn = fn.substring("swrlb:".length());
            if (!AGGREGATE_FUNCS.contains(fn)) continue;
            List<Map<String, String>> args = v.parseArgs(bm.group(2));
            if (args.isEmpty() || !"VARIABLE".equals(args.get(0).get("type"))) continue;
            // count 单参；sum/avg/mean/min/max 双参（结果变量 + 被聚合值）。
            // 其余参数量（如 3+ 参 sum 的 n 元加法回退）结果在 body 里算、非「head 阶段才绑定的聚合」，跳过。
            if ("count".equals(fn)) {
                if (args.size() != 1) continue;
            } else if (args.size() != 2) {
                continue;
            }
            aggResults.putIfAbsent(args.get(0).get("value"), fn);
        }
        if (aggResults.isEmpty()) return null;

        // 2) 比较 builtin 是否引用了聚合结果变量
        Set<String> compareOps = new HashSet<>(Arrays.asList(
                "equal", "notEqual", "greaterThan", "lessThan", "greaterThanOrEqual", "lessThanOrEqual"));
        for (String atom : v.splitAtoms(body)) {
            Matcher bm = BUILTIN_ATOM.matcher(atom.trim());
            if (!bm.matches()) continue;
            String fn = bm.group(1);
            if (fn.startsWith("swrlb:")) fn = fn.substring("swrlb:".length());
            if (!compareOps.contains(fn)) continue;
            List<Map<String, String>> args = v.parseArgs(bm.group(2));
            for (Map<String, String> arg : args) {
                if (!"VARIABLE".equals(arg.get("type"))) continue;
                String usedVar = arg.get("value");
                String aggFn = aggResults.get(usedVar);
                if (aggFn != null) {
                    return "聚合内置 " + aggFn + " 的结果变量 ?" + usedVar + " 在 body 里被 " + fn
                            + " 使用：聚合结果只在 head 阶段（head 的 object）绑定，body 匹配阶段是占位值（count 恒为 \"0\"），"
                            + "此时比较恒为假 → 规则恒 0 命中。要比较聚合结果，请拆两条规则：先 "
                            + aggFn + "(?" + usedVar + ", ...) -> 中间属性(?x, ?" + usedVar + ") 落中间属性，"
                            + "再用另一条规则读该中间属性做 " + fn + " 比较；或把聚合结果预物化成判别属性（对每个实例落值、含 0）再判";
                }
            }
        }
        return null;
    }

    /** 判断 a1/a2 是否一侧是变量 var、另一侧是数值 target */
    private static boolean varVsNum(String var, String a1, String a2, double target) {
        return (("?" + var).equals(a1) && isNumericConst(a2, target))
                || (("?" + var).equals(a2) && isNumericConst(a1, target));
    }

    private static boolean isNumericConst(String s, double target) {
        if (s == null) return false;
        String t = s.trim();
        if (!NUMERIC_CONST.matcher(t).matches()) return false;
        try {
            return Double.parseDouble(t) == target;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 解析单条规则，提取 head 常量结论与 body 数值区间 */
    private static RuleConflictInfo parseConflictInfo(String swrlRule) {
        RuleConflictInfo info = new RuleConflictInfo();
        if (swrlRule == null || swrlRule.isBlank()) return info;
        String[] parts = swrlRule.split("->|→|=>");
        String body = parts.length > 0 ? parts[0] : "";
        String head = parts.length > 1 ? parts[1] : "";

        SwrlSyntaxValidator v = new SwrlSyntaxValidator();

        // head：数据属性 + 字面量常量的原子（如 rule(?device, "false")）
        for (String atom : v.splitAtoms(head)) {
            Matcher m = PROP_ATOM.matcher(atom.trim());
            if (!m.matches()) continue;
            String prop = m.group(1);
            String subj = m.group(2);
            String obj = m.group(3).trim();
            if (obj.startsWith("\"") || obj.startsWith("'")) {
                info.headConsts.add(new String[]{prop, subj, obj.substring(1, obj.length() - 1)});
            }
        }

        // body：数值比较 builtin，提取区间
        for (String atom : v.splitAtoms(body)) {
            Matcher m = COMPARE_BUILTIN_ATOM.matcher(atom.trim());
            if (!m.matches()) continue;
            String op = m.group(1);
            String a1 = m.group(2).trim();
            String a2 = m.group(3).trim();
            String var;
            double c;
            boolean reversed;
            if (a1.startsWith("?")) {
                var = a1;
                if (!NUMERIC_CONST.matcher(a2).matches()) continue;
                c = Double.parseDouble(a2);
                reversed = false;
            } else if (a2.startsWith("?")) {
                var = a2;
                if (!NUMERIC_CONST.matcher(a1).matches()) continue;
                c = Double.parseDouble(a1);
                reversed = true;
            } else {
                continue;
            }
            Interval iv = buildInterval(var, op, c, reversed);
            if (iv != null) {
                info.intervals.computeIfAbsent(var, k -> new ArrayList<>()).add(iv);
            }
        }
        return info;
    }

    /** 由比较 builtin 构造区间；reversed=true 表示常量在左（greaterThan(c, ?v) 等价 ?v < c） */
    private static Interval buildInterval(String var, String op, double c, boolean reversed) {
        String eff = op;
        if (reversed) {
            if (op.equals("greaterThan")) eff = "lessThan";
            else if (op.equals("greaterThanOrEqual")) eff = "lessThanOrEqual";
            else if (op.equals("lessThan")) eff = "greaterThan";
            else if (op.equals("lessThanOrEqual")) eff = "greaterThanOrEqual";
        }
        switch (eff) {
            case "greaterThan":       return new Interval(var, c, false, null, false);
            case "greaterThanOrEqual": return new Interval(var, c, true,  null, false);
            case "lessThan":          return new Interval(var, null, false, c, false);
            case "lessThanOrEqual":   return new Interval(var, null, false, c, true);
            case "equal":             return new Interval(var, c, true, c, true);
            default:                  return null;
        }
    }

    /** 两组规则是否在任一共享变量上存在区间重叠 */
    private static boolean overlapsOnAnyVar(Map<String, List<Interval>> a, Map<String, List<Interval>> b) {
        for (Map.Entry<String, List<Interval>> e : a.entrySet()) {
            List<Interval> others = b.get(e.getKey());
            if (others == null) continue;
            for (Interval ia : e.getValue()) {
                for (Interval ib : others) {
                    if (overlaps(ia, ib)) return true;
                }
            }
        }
        return false;
    }

    /** 判断两个（可能单侧无界的）数值区间是否重叠 */
    private static boolean overlaps(Interval a, Interval b) {
        // 取一方下界、另一方上界进行比对（if-else 互补/重叠的典型形态）
        Interval lowerI = a.lower != null ? a : b;
        Interval upperI = a.upper != null ? a : b;
        if (lowerI.lower != null && upperI.upper != null) {
            double lo = lowerI.lower;
            double hi = upperI.upper;
            if (lo < hi) return true;
            if (lo > hi) return false;
            return lowerI.lowerInc && upperI.upperInc;
        }
        // 双方都只有下界（都向 +∞ 延伸）或都只有上界（都向 -∞ 延伸）→ 必重叠
        return true;
    }
}
