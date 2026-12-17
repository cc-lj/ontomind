package com.ontomind.rule.service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * SWRL Builtin 函数静态目录
 * <p>
 * 为前端可视化规则构建器提供 builtin 函数的分类、签名和参数信息。
 * SWRL 推理引擎为 OxiRS，各 builtin 的支持状态：
 * FULL（OxiRS 核心内置，标准 SWRL 内置函数）、
 * OXIRS_ONLY（OxiRS 扩展内置，仅 OxiRS 提供）。
 *
 * @see com.ontomind.ontology.service.reasoning.ReasoningService#mapSwrlBuiltin
 */
public final class SwrlBuiltinCatalog {

    private SwrlBuiltinCatalog() {
    }

    /** SWRL Builtin 命名空间 */
    public static final String SWRLB_NS = "http://www.w3.org/2003/11/swrlb#";
    /** SWRLX 扩展命名空间（OxiRS 自定义扩展内置，如 dateAdd/dateDiff/now） */
    public static final String SWRLX_NS = "http://www.w3.org/2003/11/swrlx#";

    /** 支持级别 */
    public enum SupportLevel {
        /** OxiRS 核心内置（标准 SWRL 内置函数） */
        FULL,
        /** OxiRS 扩展内置（仅 OxiRS 提供） */
        OXIRS_ONLY
    }

    /** Builtin 分类 */
    public enum Category {
        COMPARISON("比较", "fa6-solid:greater-than"),
        ARITHMETIC("算术", "fa6-solid:calculator"),
        STRING("字符串", "fa6-solid:font"),
        DATETIME("日期时间", "fa6-solid:calendar"),
        TYPE_CHECK("类型检查", "fa6-solid:check"),
        LIST("列表", "fa6-solid:list"),
        BOOLEAN("布尔", "fa6-solid:toggle-on");

        private final String label;
        private final String icon;

        Category(String label, String icon) {
            this.label = label;
            this.icon = icon;
        }

        public String getLabel() { return label; }
        public String getIcon() { return icon; }
    }

    /** Builtin 函数描述 */
    public static class BuiltinDef {
        private final String iri;          // 完整 IRI（如 swrlb:greaterThan / swrlx:dateAdd）
        private final String prefix;       // 命名空间前缀（swrlb / swrlx）
        private final String shortName;    // 短名称（如 greaterThan）
        private final String displayName;  // 中文显示名（如 大于）
        private final String description;  // 描述
        private final int argCount;        // 参数数量（-1 表示可变）
        private final String[] argLabels;  // 参数标签（用于 UI 占位符）
        private final Category category;
        private final SupportLevel support;

        BuiltinDef(String shortName, String displayName, String description,
                   int argCount, String[] argLabels, Category category, SupportLevel support) {
            this("swrlb", shortName, displayName, description, argCount, argLabels, category, support);
        }

        BuiltinDef(String prefix, String shortName, String displayName, String description,
                   int argCount, String[] argLabels, Category category, SupportLevel support) {
            this.prefix = prefix;
            this.iri = ("swrlx".equals(prefix) ? SWRLX_NS : SWRLB_NS) + shortName;
            this.shortName = shortName;
            this.displayName = displayName;
            this.description = description;
            this.argCount = argCount;
            this.argLabels = argLabels;
            this.category = category;
            this.support = support;
        }

        public String getIri() { return iri; }
        public String getPrefix() { return prefix; }
        public String getShortName() { return shortName; }
        public String getDisplayName() { return displayName; }
        public String getDescription() { return description; }
        public int getArgCount() { return argCount; }
        public String[] getArgLabels() { return argLabels; }
        public Category getCategory() { return category; }
        public SupportLevel getSupport() { return support; }

        /** 前端友好的 SWRL 表达式示例 */
        public String getUsageExample() {
            StringBuilder sb = new StringBuilder(prefix).append(":");
            sb.append(shortName).append("(");
            if (argLabels != null && argLabels.length > 0) {
                sb.append(String.join(", ", argLabels));
            }
            sb.append(")");
            return sb.toString();
        }

        /** 转为前端 JSON */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("iri", iri);
            map.put("prefix", prefix);
            map.put("shortName", shortName);
            map.put("displayName", displayName);
            map.put("description", description);
            map.put("argCount", argCount);
            map.put("argLabels", argLabels);
            map.put("category", category.name());
            map.put("categoryLabel", category.getLabel());
            map.put("support", support.name());
            map.put("usageExample", getUsageExample());
            return map;
        }
    }

    // ==================== 比较类 (Comparison) ====================

    public static final BuiltinDef GREATER_THAN = new BuiltinDef(
            "greaterThan", "大于", "判断 arg1 是否大于 arg2",
            2, new String[]{"值1", "值2"}, Category.COMPARISON, SupportLevel.FULL
    );
    public static final BuiltinDef LESS_THAN = new BuiltinDef(
            "lessThan", "小于", "判断 arg1 是否小于 arg2",
            2, new String[]{"值1", "值2"}, Category.COMPARISON, SupportLevel.FULL
    );
    public static final BuiltinDef GREATER_THAN_OR_EQUAL = new BuiltinDef(
            "greaterThanOrEqual", "大于等于", "判断 arg1 是否大于等于 arg2",
            2, new String[]{"值1", "值2"}, Category.COMPARISON, SupportLevel.FULL
    );
    public static final BuiltinDef LESS_THAN_OR_EQUAL = new BuiltinDef(
            "lessThanOrEqual", "小于等于", "判断 arg1 是否小于等于 arg2",
            2, new String[]{"值1", "值2"}, Category.COMPARISON, SupportLevel.FULL
    );
    public static final BuiltinDef EQUAL = new BuiltinDef(
            "equal", "等于", "判断 arg1 是否等于 arg2",
            2, new String[]{"值1", "值2"}, Category.COMPARISON, SupportLevel.FULL
    );
    public static final BuiltinDef NOT_EQUAL = new BuiltinDef(
            "notEqual", "不等于", "判断 arg1 是否不等于 arg2",
            2, new String[]{"值1", "值2"}, Category.COMPARISON, SupportLevel.FULL
    );
    public static final BuiltinDef BETWEEN = new BuiltinDef(
            "between", "介于", "判断 value 是否在 min 和 max 之间（含边界）",
            3, new String[]{"值", "最小值", "最大值"}, Category.COMPARISON, SupportLevel.OXIRS_ONLY
    );

    // ==================== 算术类 (Arithmetic) ====================

    public static final BuiltinDef ADD = new BuiltinDef(
            "add", "加法", "arg1 + arg2 = result",
            3, new String[]{"加数1", "加数2", "结果"}, Category.ARITHMETIC, SupportLevel.FULL
    );
    public static final BuiltinDef SUBTRACT = new BuiltinDef(
            "subtract", "减法", "arg1 - arg2 = result",
            3, new String[]{"被减数", "减数", "结果"}, Category.ARITHMETIC, SupportLevel.FULL
    );
    public static final BuiltinDef MULTIPLY = new BuiltinDef(
            "multiply", "乘法", "arg1 × arg2 = result",
            3, new String[]{"乘数1", "乘数2", "结果"}, Category.ARITHMETIC, SupportLevel.FULL
    );
    public static final BuiltinDef DIVIDE = new BuiltinDef(
            "divide", "除法", "dividend ÷ divisor = result",
            3, new String[]{"被除数", "除数", "结果"}, Category.ARITHMETIC, SupportLevel.FULL
    );
    public static final BuiltinDef INTEGER_DIVIDE = new BuiltinDef(
            "integerDivide", "整数除法", "dividend ÷ divisor = result（整数商）",
            3, new String[]{"被除数", "除数", "整数商"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef MOD = new BuiltinDef(
            "mod", "取余", "dividend % divisor = remainder",
            3, new String[]{"被除数", "除数", "余数"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef POW = new BuiltinDef(
            "pow", "幂运算", "base ^ exponent = result",
            3, new String[]{"底数", "指数", "结果"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef SQRT = new BuiltinDef(
            "sqrt", "平方根", "√input = result",
            2, new String[]{"输入", "平方根"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef ABS = new BuiltinDef(
            "abs", "绝对值", "|input| = result",
            2, new String[]{"输入", "绝对值"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef FLOOR = new BuiltinDef(
            "floor", "向下取整", "floor(input) = result",
            2, new String[]{"输入", "取整结果"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef CEIL = new BuiltinDef(
            "ceil", "向上取整", "ceil(input) = result",
            2, new String[]{"输入", "取整结果"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef ROUND = new BuiltinDef(
            "round", "四舍五入", "round(input) = result",
            2, new String[]{"输入", "舍入结果"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef UNARY_MINUS = new BuiltinDef(
            "unaryMinus", "取负", "-input = result",
            2, new String[]{"输入", "相反数"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef UNARY_PLUS = new BuiltinDef(
            "unaryPlus", "取正", "+input = result（保留原值）",
            2, new String[]{"输入", "结果"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef SIN = new BuiltinDef(
            "sin", "正弦", "sin(input) = result",
            2, new String[]{"弧度", "正弦值"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef COS = new BuiltinDef(
            "cos", "余弦", "cos(input) = result",
            2, new String[]{"弧度", "余弦值"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef TAN = new BuiltinDef(
            "tan", "正切", "tan(input) = result",
            2, new String[]{"弧度", "正切值"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef LOG = new BuiltinDef(
            "log", "自然对数", "ln(input) = result",
            2, new String[]{"输入", "对数值"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef EXP = new BuiltinDef(
            "exp", "指数", "e^input = result",
            2, new String[]{"指数", "结果"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );

    // ==================== 聚合函数（集合聚合，按 head 主语分组对 body 绑定求值） ====================
    // 写法约定：聚合 builtin 写在 body 里，结果变量（第一个参数）必须等于 head 的 object；分组键 = head 的主语。
    public static final BuiltinDef COUNT = new BuiltinDef(
            "count", "计数", "对 body 匹配的绑定条数计数（按 head 主语分组）：count(?n)",
            1, new String[]{"结果"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef SUM = new BuiltinDef(
            "sum", "求和", "对 body 变量求和（按 head 主语分组）：sum(?total, ?score)",
            2, new String[]{"结果", "聚合变量"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef AVG = new BuiltinDef(
            "avg", "平均值", "对 body 变量求平均（按 head 主语分组）：avg(?avg, ?score)",
            2, new String[]{"结果", "聚合变量"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef MEAN = new BuiltinDef(
            "mean", "平均值(别名)", "同 avg，对 body 变量求平均：mean(?m, ?score)",
            2, new String[]{"结果", "聚合变量"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef MIN = new BuiltinDef(
            "min", "最小值", "对 body 变量求最小（按 head 主语分组）：min(?mn, ?score)",
            2, new String[]{"结果", "聚合变量"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef MAX = new BuiltinDef(
            "max", "最大值", "对 body 变量求最大（按 head 主语分组）：max(?mx, ?score)",
            2, new String[]{"结果", "聚合变量"}, Category.ARITHMETIC, SupportLevel.OXIRS_ONLY
    );

    // ==================== 字符串类 (String) ====================

    public static final BuiltinDef STRING_LENGTH = new BuiltinDef(
            "stringLength", "字符串长度", "计算字符串的长度",
            2, new String[]{"字符串", "长度值"}, Category.STRING, SupportLevel.FULL
    );
    public static final BuiltinDef STRING_EQUAL_IGNORE_CASE = new BuiltinDef(
            "stringEqualIgnoreCase", "忽略大小写比较", "忽略大小写比较两个字符串是否相等",
            2, new String[]{"字符串1", "字符串2"}, Category.STRING, SupportLevel.FULL
    );
    public static final BuiltinDef STRING_CONCAT = new BuiltinDef(
            "stringConcat", "字符串拼接", "拼接多个字符串",
            -1, new String[]{"字符串1", "字符串2", "...", "结果"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef SUBSTRING = new BuiltinDef(
            "substring", "子串", "提取子字符串（从 beginIndex 到 endIndex）",
            4, new String[]{"原字符串", "起始位置", "结束位置", "子串"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef UPPER_CASE = new BuiltinDef(
            "upperCase", "转大写", "将字符串转换为大写",
            2, new String[]{"原字符串", "大写结果"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef LOWER_CASE = new BuiltinDef(
            "lowerCase", "转小写", "将字符串转换为小写",
            2, new String[]{"原字符串", "小写结果"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef CONTAINS = new BuiltinDef(
            "contains", "包含判断", "判断字符串是否包含子串（大小写敏感）",
            2, new String[]{"原字符串", "子串"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef CONTAINS_IGNORE_CASE = new BuiltinDef(
            "containsIgnoreCase", "包含判断(忽略大小写)", "判断字符串是否包含子串（忽略大小写）",
            2, new String[]{"原字符串", "子串"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef STARTS_WITH = new BuiltinDef(
            "startsWith", "以...开头", "判断字符串是否以指定前缀开头",
            2, new String[]{"字符串", "前缀"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef ENDS_WITH = new BuiltinDef(
            "endsWith", "以...结尾", "判断字符串是否以指定后缀结尾",
            2, new String[]{"字符串", "后缀"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef MATCHES = new BuiltinDef(
            "matches", "正则匹配", "判断字符串是否匹配正则表达式",
            2, new String[]{"字符串", "正则表达式"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef REPLACE = new BuiltinDef(
            "replace", "替换", "替换字符串中的匹配项",
            4, new String[]{"原字符串", "正则", "替换为", "结果"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef NORMALIZE_SPACE = new BuiltinDef(
            "normalizeSpace", "规范化空白", "去除首尾空白并压缩内部连续空白",
            2, new String[]{"原字符串", "规范化结果"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef TRANSLATE = new BuiltinDef(
            "translate", "字符翻译", "逐字符替换（如大小写转换）",
            4, new String[]{"原字符串", "源字符集", "目标字符集", "结果"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef TOKENIZE = new BuiltinDef(
            "tokenize", "分词", "按分隔符将字符串拆分为 token 列表",
            3, new String[]{"字符串", "分隔符", "结果列表"}, Category.STRING, SupportLevel.OXIRS_ONLY
    );

    // ==================== 日期时间类 (DateTime) ====================

    public static final BuiltinDef DATE = new BuiltinDef(
            "swrlx", "date", "日期", "构造日期值（年, 月, 日, 结果）",
            4, new String[]{"年", "月", "日", "日期值"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef TIME = new BuiltinDef(
            "swrlx", "time", "时间", "构造时间值（时, 分, 秒, 结果）",
            4, new String[]{"时", "分", "秒", "时间值"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef YEAR = new BuiltinDef(
            "swrlx", "year", "取年", "提取日期中的年份（日期, 年）",
            2, new String[]{"日期", "年"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef MONTH = new BuiltinDef(
            "swrlx", "month", "取月", "提取日期中的月份（日期, 月）",
            2, new String[]{"日期", "月"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef DAY = new BuiltinDef(
            "swrlx", "day", "取日", "提取日期中的日（日期, 日）",
            2, new String[]{"日期", "日"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef HOUR = new BuiltinDef(
            "swrlx", "hour", "取时", "提取时间中的小时（时间, 时）",
            2, new String[]{"时间", "时"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef MINUTE = new BuiltinDef(
            "swrlx", "minute", "取分", "提取时间中的分钟（时间, 分）",
            2, new String[]{"时间", "分"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef SECOND = new BuiltinDef(
            "swrlx", "second", "取秒", "提取时间中的秒（时间, 秒）",
            2, new String[]{"时间", "秒"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );

    // 日期运算（swrlx 命名空间，OxiRS 绑定式内置：可把结果算进未绑定变量）
    public static final BuiltinDef DATE_ADD = new BuiltinDef(
            "swrlx", "dateAdd", "日期加减",
            "对日期按单位做有符号偏移：dateAdd(?date, n, \"unit\", ?result)。unit ∈ seconds/minutes/hours/days/weeks/months/years；n 为负表示向前（前一天 = dateAdd(?d, -1, \"days\", ?r)）。兼容 xsd:date 与 xsd:dateTime。",
            4, new String[]{"日期", "偏移量", "单位", "结果"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef DATE_DIFF = new BuiltinDef(
            "swrlx", "dateDiff", "日期差",
            "计算两日期差的秒数（date2 - date1）：dateDiff(?date1, ?date2, ?result)。兼容 xsd:date 与 xsd:dateTime。",
            3, new String[]{"日期1", "日期2", "秒数差"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef NOW = new BuiltinDef(
            "swrlx", "now", "当前时间",
            "当前北京时间（ISO 日期时间）：now(?result)",
            1, new String[]{"结果"}, Category.DATETIME, SupportLevel.OXIRS_ONLY
    );

    // ==================== 类型检查类 (Type Check) ====================

    public static final BuiltinDef IS_NUMERIC = new BuiltinDef(
            "isNumeric", "是数值", "判断值是否为数值类型",
            1, new String[]{"值"}, Category.TYPE_CHECK, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef IS_STRING = new BuiltinDef(
            "isString", "是字符串", "判断值是否为字符串类型",
            1, new String[]{"值"}, Category.TYPE_CHECK, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef IS_DATE = new BuiltinDef(
            "isDate", "是日期", "判断值是否为日期类型",
            1, new String[]{"值"}, Category.TYPE_CHECK, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef IS_URI = new BuiltinDef(
            "isURI", "是URI", "判断值是否为 URI 类型",
            1, new String[]{"值"}, Category.TYPE_CHECK, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef IS_IRI = new BuiltinDef(
            "isIRI", "是IRI", "判断值是否为 IRI 类型",
            1, new String[]{"值"}, Category.TYPE_CHECK, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef IS_LITERAL = new BuiltinDef(
            "isLiteral", "是字面量", "判断值是否为字面量类型",
            1, new String[]{"值"}, Category.TYPE_CHECK, SupportLevel.OXIRS_ONLY
    );

    // ==================== 布尔类 (Boolean) ====================

    public static final BuiltinDef BOOLEAN_VALUE = new BuiltinDef(
            "booleanValue", "布尔值", "将字符串转换为布尔值",
            2, new String[]{"字符串", "布尔结果"}, Category.BOOLEAN, SupportLevel.OXIRS_ONLY
    );

    // ==================== 列表类 (List) ====================

    public static final BuiltinDef LIST_CONCAT = new BuiltinDef(
            "listConcat", "列表拼接", "拼接多个列表",
            -1, new String[]{"列表1", "列表2", "...", "结果列表"}, Category.LIST, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef LIST_INTERSECTION = new BuiltinDef(
            "listIntersection", "列表交集", "计算多个列表的交集",
            -1, new String[]{"列表1", "列表2", "...", "交集"}, Category.LIST, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef LIST_SUBTRACT = new BuiltinDef(
            "listSubtract", "列表差集", "从前一个列表中减去后续列表的元素",
            -1, new String[]{"列表1", "列表2", "...", "差集"}, Category.LIST, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef LIST_LENGTH = new BuiltinDef(
            "listLength", "列表长度", "计算列表中元素的数量",
            2, new String[]{"列表", "长度"}, Category.LIST, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef LIST_MEMBER = new BuiltinDef(
            "listMember", "列表成员", "判断元素是否在列表中",
            2, new String[]{"元素", "列表"}, Category.LIST, SupportLevel.OXIRS_ONLY
    );
    public static final BuiltinDef LIST_SORT = new BuiltinDef(
            "listSort", "列表排序", "对列表进行排序",
            2, new String[]{"原列表", "排序后列表"}, Category.LIST, SupportLevel.OXIRS_ONLY
    );

    // ==================== 聚合方法 ====================

    /** 所有已注册的 Builtin 定义 */
    private static final List<BuiltinDef> ALL = buildAllList();

    private static List<BuiltinDef> buildAllList() {
        List<BuiltinDef> list = new ArrayList<>();
        // 比较
        list.add(GREATER_THAN);
        list.add(LESS_THAN);
        list.add(GREATER_THAN_OR_EQUAL);
        list.add(LESS_THAN_OR_EQUAL);
        list.add(EQUAL);
        list.add(NOT_EQUAL);
        list.add(BETWEEN);
        // 算术
        list.add(ADD);
        list.add(SUBTRACT);
        list.add(MULTIPLY);
        list.add(DIVIDE);
        list.add(INTEGER_DIVIDE);
        list.add(MOD);
        list.add(POW);
        list.add(SQRT);
        list.add(ABS);
        list.add(FLOOR);
        list.add(CEIL);
        list.add(ROUND);
        list.add(UNARY_MINUS);
        list.add(UNARY_PLUS);
        list.add(SIN);
        list.add(COS);
        list.add(TAN);
        list.add(LOG);
        list.add(EXP);
        list.add(COUNT);
        list.add(SUM);
        list.add(AVG);
        list.add(MEAN);
        list.add(MIN);
        list.add(MAX);
        // 字符串
        list.add(STRING_LENGTH);
        list.add(STRING_EQUAL_IGNORE_CASE);
        list.add(STRING_CONCAT);
        list.add(SUBSTRING);
        list.add(UPPER_CASE);
        list.add(LOWER_CASE);
        list.add(CONTAINS);
        list.add(CONTAINS_IGNORE_CASE);
        list.add(STARTS_WITH);
        list.add(ENDS_WITH);
        list.add(MATCHES);
        list.add(REPLACE);
        list.add(NORMALIZE_SPACE);
        list.add(TRANSLATE);
        list.add(TOKENIZE);
        // 日期时间
        list.add(DATE);
        list.add(TIME);
        list.add(YEAR);
        list.add(MONTH);
        list.add(DAY);
        list.add(HOUR);
        list.add(MINUTE);
        list.add(SECOND);
        list.add(DATE_ADD);
        list.add(DATE_DIFF);
        list.add(NOW);
        // 类型检查
        list.add(IS_NUMERIC);
        list.add(IS_STRING);
        list.add(IS_DATE);
        list.add(IS_URI);
        list.add(IS_IRI);
        list.add(IS_LITERAL);
        // 布尔
        list.add(BOOLEAN_VALUE);
        // 列表
        list.add(LIST_CONCAT);
        list.add(LIST_INTERSECTION);
        list.add(LIST_SUBTRACT);
        list.add(LIST_LENGTH);
        list.add(LIST_MEMBER);
        list.add(LIST_SORT);
        return Collections.unmodifiableList(list);
    }

    // ==================== 公共 API ====================

    /** 获取全部 Builtin 列表 */
    public static List<BuiltinDef> getAll() {
        return ALL;
    }

    /** 按分类获取 Builtin */
    public static Map<Category, List<BuiltinDef>> getByCategory() {
        return ALL.stream()
                .collect(Collectors.groupingBy(
                        BuiltinDef::getCategory,
                        LinkedHashMap::new,
                        Collectors.toList()
                ));
    }

    /** 获取当前引擎完全支持的 Builtin */
    public static List<BuiltinDef> getFullySupported() {
        return ALL.stream()
                .filter(b -> b.getSupport() == SupportLevel.FULL)
                .collect(Collectors.toList());
    }

    /** 按短名称查找 */
    public static Optional<BuiltinDef> findByShortName(String shortName) {
        return ALL.stream()
                .filter(b -> b.getShortName().equals(shortName))
                .findFirst();
    }

    /** 按 IRI 查找 */
    public static Optional<BuiltinDef> findByIri(String iri) {
        return ALL.stream()
                .filter(b -> b.getIri().equals(iri))
                .findFirst();
    }

    /** 转为前端友好的 JSON 结构（供 swrl-vocabulary 端点使用） */
    public static List<Map<String, Object>> toCategoryList() {
        Map<Category, List<BuiltinDef>> grouped = getByCategory();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<Category, List<BuiltinDef>> entry : grouped.entrySet()) {
            Map<String, Object> cat = new LinkedHashMap<>();
            cat.put("category", entry.getKey().name());
            cat.put("label", entry.getKey().getLabel());
            cat.put("icon", entry.getKey().getIcon());
            cat.put("functions", entry.getValue().stream()
                    .map(BuiltinDef::toMap)
                    .collect(Collectors.toList()));
            result.add(cat);
        }
        return result;
    }

    /**
     * 根据 datatype 推荐合适的 builtin 函数
     * 用于表达式编辑器中根据属性类型自动过滤可用的运算符
     */
    public static List<BuiltinDef> recommendForDatatype(String datatypeUri) {
        if (datatypeUri == null) return Collections.emptyList();

        List<BuiltinDef> recommended = new ArrayList<>();
        // 数值类型：推荐比较 + 算术
        if (isNumericDatatype(datatypeUri)) {
            recommended.addAll(getByCategory().getOrDefault(Category.COMPARISON, Collections.emptyList()));
            recommended.addAll(getByCategory().getOrDefault(Category.ARITHMETIC, Collections.emptyList()));
        }
        // 字符串类型：推荐字符串类 builtins
        if (datatypeUri.contains("string") || datatypeUri.contains("String")) {
            recommended.addAll(getByCategory().getOrDefault(Category.STRING, Collections.emptyList()));
            recommended.add(EQUAL);
            recommended.add(NOT_EQUAL);
        }
        // 日期类型：推荐日期类 builtins
        if (datatypeUri.contains("date") || datatypeUri.contains("DateTime") || datatypeUri.contains("Date")) {
            recommended.addAll(getByCategory().getOrDefault(Category.DATETIME, Collections.emptyList()));
        }
        return recommended;
    }

    private static boolean isNumericDatatype(String uri) {
        return uri.contains("integer") || uri.contains("int")
                || uri.contains("decimal") || uri.contains("float")
                || uri.contains("double") || uri.contains("number")
                || uri.contains("short") || uri.contains("long")
                || uri.contains("byte") || uri.contains("unsigned");
    }
}
