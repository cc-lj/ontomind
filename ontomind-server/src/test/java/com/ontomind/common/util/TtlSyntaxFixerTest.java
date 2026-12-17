package com.ontomind.common.util;

import com.ontomind.systemconfig.service.SystemConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TtlSyntaxFixer 单元测试。
 *
 * 重点回归 O(n²)→O(n) 重构（fixXsdTypeTypos / fixChineseIriLocalNames）后行为不变：
 * 1. XSD 类型拼写修复（fix7），含词边界不误伤合法类型、长 token 优先于前缀 token；
 * 2. 中文 IRI 本地名重命名（fix5），由 SWRL 触发。
 */
class TtlSyntaxFixerTest {

    @AfterEach
    void resetTzOverride() {
        SystemConfigService.setAppendBeijingOffsetForTests(null);
    }

    @Test
    void fixXsdTypeTypos_replacesCommonTypos() {
        String in = "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n"
                + ":s :p \"x\"^^xsd:bool .\n"
                + ":s :p \"2024-01-01\"^^xsd:datetime .\n"
                + ":s :p \"123\"^^xsd:Integer .\n"
                + ":s :p \"x\"^^rdfs:LangString .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("^^xsd:boolean"), "xsd:bool 应修复为 xsd:boolean");
        assertTrue(out.contains("^^xsd:dateTime"), "xsd:datetime 应修复为 xsd:dateTime");
        assertTrue(out.contains("^^xsd:integer"), "xsd:Integer 应修复为 xsd:integer");
        assertTrue(out.contains("^^rdf:langString"), "rdfs:LangString 应修复为 rdf:langString");
    }

    @Test
    void fixXsdTypeTypos_doesNotCorruptValidTypes() {
        String in = "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n"
                + ":s :p \"x\"^^xsd:string .\n"
                + ":s :p \"1\"^^xsd:integer .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("^^xsd:string"), "合法 xsd:string 不应被 xsd:str 误伤");
        assertTrue(out.contains("^^xsd:integer"), "合法 xsd:integer 不应被 xsd:Int 误伤");
    }

    @Test
    void fixXsdTypeTypos_longestTokenWinsOverPrefix() {
        // xsd:Int 是 xsd:Integer 的前缀；按长度降序应保证 xsd:Integer 整体匹配，不会先被 xsd:Int 截断
        String in = "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n"
                + ":s :p \"1\"^^xsd:Integer .\n"
                + ":s :p \"2\"^^xsd:Int .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("\"1\"^^xsd:integer"), "xsd:Integer 应整体修复为 xsd:integer，而非被 xsd:Int 截断成 intger");
        assertTrue(out.contains("\"2\"^^xsd:int"), "xsd:Int 应修复为 xsd:int");
    }

    @Test
    void fixChineseIriLocalNames_renamesIndividualInSwrl() {
        String in = "@prefix : <http://example.org#> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                + "@prefix swrl: <http://www.w3.org/2003/11/swrl#> .\n\n"
                + ":测试个体X a owl:NamedIndividual .\n"
                + ":测试个体X rdfs:label \"测试\" .\n\n"
                + ":rule1 a swrl:Imp .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertFalse(out.contains(":测试个体X"), "中文本地名应被重命名为英文名");
        assertTrue(out.contains(":Individual_1"), "个体应重命名为 Individual_1");
    }

    @Test
    void fixColonPrefixedAbsoluteIri_wrapsBareFullIriInAngleBrackets() {
        // LLM 在完整 IRI 前误加默认前缀 ":"，导致 Turtle 解析在 "/" 处报 SLASH
        String in = "@prefix : <http://ontomind.com/ontology/88aaa82d-6d06-462e-bc25-dbc07d7cd44d#> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                + "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n\n"
                + ":Ontology a owl:Ontology ;\n"
                + "  rdfs:label \"smic_static\"@zh .\n\n"
                + ":http://ontomind.org/ontology#wat_param a owl:Class ;\n"
                + "  rdfs:label \"WAT参数\"@zh .\n\n"
                + ":http://ontomind.org/ontology#leadsToRootCause a owl:ObjectProperty ;\n"
                + "  rdfs:domain :http://ontomind.org/ontology#deviation_impact ;\n"
                + "  rdfs:range :http://ontomind.org/ontology#root_cause .\n";
        String out = TtlSyntaxFixer.fixAll(in);

        assertFalse(out.contains(":http://"), "冒号前缀的完整 IRI 应被修复");
        assertTrue(out.contains("<http://ontomind.org/ontology#wat_param>"),
                "类 IRI 应包裹为尖括号形式");
        assertTrue(out.contains("rdfs:domain <http://ontomind.org/ontology#deviation_impact>"),
                "domain 引用应修复为尖括号 IRI");
        assertTrue(out.contains("rdfs:range <http://ontomind.org/ontology#root_cause>"),
                "range 引用应修复为尖括号 IRI");
    }

    @Test
    void fixColonPrefixedAbsoluteIri_doesNotCorruptAlreadyWrappedIri() {
        // 已合法的 <http://...> 不应被破坏
        String in = "@prefix : <http://example.org#> .\n"
                + ":s :p <http://example.org/foo#bar> .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("<http://example.org/foo#bar>"), "合法尖括号 IRI 应保持不变");
        assertFalse(out.contains("<<"), "不应产生双层尖括号");
    }

    @Test
    void fixDanglingContinuations_doesNotBreakMultilineTriplesWithMultiWordLiteral() {
        // TURTLE_BLOCKS 风格的合法续行：第二行是「谓词 + 多词字面量宾语」，
        // 若被 isClearlyNewSubject 按空白 token 数误判为新主语，fix17 会把上一行 ';'
        // 改成 '.'，拆散三元组并产生 "Expected IRI for predicate: got STRING"。
        String in = "@prefix : <http://example.org#> .\n"
                + "<http://example.org/C_1>\n"
                + "    <http://example.org/p1>  \"some value\" ;\n"
                + "    <http://example.org/p2>  \"MM1090YLC W\" .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("\"some value\" ;"),
                "多词字面量宾语前的 ';' 续符不应被拆散为 '.'");
        assertTrue(out.contains("<http://example.org/p2>  \"MM1090YLC W\" ."),
                "谓词+多词字面量宾语续行应保持不变");
        assertFalse(out.contains("\"some value\" .\n    <http://example.org/p2>"),
                "不应产生被拆散的独立三元组");
    }

    @Test
    void fixDanglingContinuations_stillFixesDanglingSemicolonBeforeRealTriple() {
        // 回归：真实的「悬空分号 + 下一行新主语三元组」仍应被修复，不能因上一条修复而失效
        String in = "@prefix : <http://example.org#> .\n"
                + "<http://example.org/s> <http://example.org/p> \"value\" ;\n"
                + "<http://example.org/s2> <http://example.org/p2> \"value2\" .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertFalse(out.contains("\"value\" ;"),
                "悬空 ';' 应被替换为 '.'");
        assertTrue(out.contains("<http://example.org/s2> <http://example.org/p2> \"value2\" ."),
                "下一行真实三元组应保留");
    }

    @Test
    void fixDanglingContinuations_fixesDanglingSemicolonBeforeBareSubjectLine() {
        // 机器导出 TTL 的「主语独占一行、谓词下一缩进行」排版：悬空 ';' 后跟独立成行的主语，
        // isClearlyNewSubject 因主语行无同行 a/rdf:type 会漏判，导致 "Triples not terminated by DOT"。
        String in = "@prefix gxc: <http://example.org/class/> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n\n"
                + "<http://example.org/ontology>\n"
                + "    rdf:type owl:Ontology ;\n\n"
                + "gxc:CT01\n"
                + "    rdf:type owl:Class ;\n\n"
                + "gxc:CT02\n"
                + "    rdf:type owl:Class ;\n"
                + "    rdfs:label \"计量管理集\" .\n";
        String out = TtlSyntaxFixer.fixAll(in);

        assertFalse(out.contains("owl:Ontology ;"),
                "本体头悬空 ';' 应改为 '.'");
        assertFalse(out.contains("gxc:CT01\n    rdf:type owl:Class ;"),
                "无 label/comment 的类声明悬空 ';' 应改为 '.'");
        assertTrue(out.contains("gxc:CT02\n    rdf:type owl:Class ;"),
                "有后续谓词的类声明 ';' 续符应保留");
        assertFalse(out.contains("rdf:type owl:Class ;\n\ngxc:CT02"),
                "不应保留跨语句的悬空 ';'");
    }

    @Test
    void fixOrphanBareSubjects_removesEmptyDeclarationsButKeepsDeclaredSubjects() {
        // 机器导出 TTL 的 bug：部分类/字段只有主语行，漏掉 rdf:type owl:Class . 声明，
        // 导致 Jena 报 "Triples not terminated by DOT"（空声明后紧跟另一个主语）。
        String in = "@prefix gxc: <http://example.org/class/> .\n"
                + "@prefix gxp: <http://example.org/field/> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n\n"
                + "gxc:TB155\n"
                + "    rdf:type owl:Class ;\n"
                + "    rdfs:label \"表155\" .\n\n"
                + "gxc:TB156\n\n"
                + "gxc:TB157\n\n"
                + "gxp:FD06977\n\n"
                + "gxp:FD00001\n"
                + "    rdf:type owl:DatatypeProperty .\n";
        String out = TtlSyntaxFixer.fixAll(in);

        assertFalse(out.contains("gxc:TB156"), "无谓词-宾语的空类声明应被移除");
        assertFalse(out.contains("gxc:TB157"), "无谓词-宾语的空类声明应被移除");
        assertFalse(out.contains("gxp:FD06977"), "无谓词-宾语的空字段声明应被移除");
        assertTrue(out.contains("gxc:TB155"), "有谓词-宾语的类声明应保留");
        assertTrue(out.contains("gxp:FD00001"), "有 rdf:type 的字段声明应保留");
    }

    @Test
    void fixOrphanBareSubjects_removesTrailingBareSubjectAtEof() {
        // 文件末尾只剩一个 bare 主语（截断），应被移除，避免 "Not a valid token ... [EOF]"
        String in = "@prefix gxc: <http://example.org/class/> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n\n"
                + "gxc:OB026\n"
                + "    rdf:type owl:Class .\n\n"
                + "gxc:OB027\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertFalse(out.contains("gxc:OB027"), "文件末尾的 bare 主语应被移除");
        assertTrue(out.contains("gxc:OB026"), "有谓词-宾语的声明应保留");
    }

    @Test
    void truncateIncompleteFinalStatement_keepsMultilineStringLiteral() {
        // Turtle 允许字符串字面量跨行（"..." 跨多行）。fix16 旧实现逐行数引号，
        // 会把跨行字符串误判为「未闭合」而截断其后的合法内容（数据丢失）。
        // 用 IRI 谓词避免触发 fix22 的 QName+字面量续行识别，聚焦验证 fix16 不误截断。
        String in = "@prefix : <http://example.org#> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                + ":s <http://example.org/p> \"line one\n"
                + "line two\" .\n"
                + ":KeepClass a owl:Class .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("line two\" ."), "跨行字符串不应被截断");
        assertTrue(out.contains(":KeepClass a owl:Class ."), "跨行字符串之后的合法声明应保留");
    }

    @Test
    void truncateIncompleteFinalStatement_stillClosesGenuinelyUnclosedStringAtEof() {
        // LLM 流式输出真正在字符串中间被截断的场景仍应被修复：关闭字符串并截断其后内容
        String in = "@prefix : <http://example.org#> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                + ":KeepClass a owl:Class .\n"
                + ":broken <http://example.org/p> \"unclosed string\n"
                + "content after should be dropped .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains(":KeepClass a owl:Class ."), "完整声明应保留");
        assertTrue(out.contains("\"unclosed string\" ."), "未闭合字符串应被关闭");
        assertFalse(out.contains("content after"), "未闭合字符串之后的内容应被截断");
    }

    @Test
    void truncateIncompleteFinalStatement_closesUnclosedTripleQuotedStringWithTripleQuotes() {
        // 未闭合的 """ 长字符串应补 """ 关闭，而不是补单个 "，否则产出 """unclosed" . 这类非法 Turtle。
        String in = "@prefix : <http://example.org#> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                + ":KeepClass a owl:Class .\n"
                + ":broken <http://example.org/p> \"\"\"unclosed long string\n"
                + "content after should be dropped .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains(":KeepClass a owl:Class ."), "完整声明应保留");
        assertTrue(out.contains("\"\"\"unclosed long string\"\"\" ."),
                "未闭合的三引号长字符串应补 \"\"\" 关闭");
        assertFalse(out.contains("content after"), "未闭合字符串之后的内容应被截断");
    }

    @Test
    void fixUnescapedQuotesInLiterals_preservesTripleQuotedMultilineString() {
        // Turtle 的 """...""" 长字符串可合法跨行。fix9 旧实现逐行数引号，
        // 会把开闭行的 3 个引号误判为「奇数个未转义内部引号」而转义破坏字符串，
        // 导致 Jena 报 "Triples not terminated by DOT" 并使整个文件解析失败（0 类 0 属性）。
        String in = "@prefix : <http://example.org#> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                + ":Ont a owl:Ontology ;\n"
                + "    rdfs:comment \"\"\"V4.1 按实测数据做了一次精简，规则只有一条。\n"
                + "\"\"\"@zh ;\n"
                + "    rdfs:label \"测试本体\"@zh .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("\"\"\"V4.1 按实测数据做了一次精简，规则只有一条。"),
                "三引号长字符串的开闭引号不应被转义破坏");
        assertTrue(out.contains("\"\"\"@zh ;"), "三引号闭合行应保留");
        assertTrue(out.contains("rdfs:label \"测试本体\"@zh ."),
                "三引号长字符串之后的声明应保留");
    }

    @Test
    void fixPeriodInsteadOfSemicolon_convertsDotToSemicolonBetweenPredicates() {
        // LLM 把同一主语下多个谓词之间的续符 ';' 误写成 '.'，导致 Jena 报
        // "expect IRI for predicate: got STRING"。
        String in = "@prefix : <http://example.org#> .\n"
                + ":Customer_1 a :Customer ;\n"
                + "    :customerName \"张三\" .\n"
                + "    :shippingMethod \"Hand Carry\" .\n"
                + "    :amount 1000 .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains(":customerName \"张三\" ;"),
                "中间谓词后的 '.' 应改为 ';'");
        assertTrue(out.contains(":shippingMethod \"Hand Carry\" ;"),
                "中间谓词后的 '.' 应改为 ';'");
        assertTrue(out.contains(":amount 1000 ."),
                "最后一个谓词后的 '.' 应保留");
        assertFalse(out.contains("\"Hand Carry\" .\n"),
                "不应保留中间谓词的独立三元组");
    }

    @Test
    void fixPeriodInsteadOfSemicolon_fixesSubjectLineEndingWithDot() {
        // 主语行本身末尾误写 '.'（应为 ';'），后跟字面量续行
        String in = "@prefix : <http://example.org#> .\n"
                + ":Customer_1 a :Customer .\n"
                + "    :shippingMethod \"Hand Carry\" .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains(":Customer_1 a :Customer ;"),
                "主语行末尾 '.' 应改为 ';'");
        assertTrue(out.contains(":shippingMethod \"Hand Carry\" ."),
                "字面量续行应保留");
    }

    @Test
    void fixPeriodInsteadOfSemicolon_doesNotTouchCompleteTriples() {
        // 合法完整三元组（主语 谓词 宾语，宾语为 IRI）不应被误改
        String in = "@prefix : <http://example.org#> .\n"
                + ":s :p :o .\n"
                + ":s2 :p2 :o2 .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains(":s :p :o ."), "完整三元组应保持不变");
        assertTrue(out.contains(":s2 :p2 :o2 ."), "完整三元组应保持不变");
        assertFalse(out.contains(":o ;"), "不应把 IRI 宾语后的 '.' 改成 ';'");
    }

    @Test
    void fixPeriodInsteadOfSemicolon_convertsDotBeforeBooleanLiteral() {
        // 布尔字面量续行：:active true 也是「谓词 + 字面量宾语」，上一行 '.' 应改为 ';'
        String in = "@prefix : <http://example.org#> .\n"
                + ":Customer_1 a :Customer ;\n"
                + "    :customerName \"张三\" .\n"
                + "    :active true .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains(":customerName \"张三\" ;"),
                "布尔续行前一行 '.' 应改为 ';'");
        assertTrue(out.contains(":active true ."),
                "布尔续行本身末尾 '.' 应保留");
        assertFalse(out.contains("\"张三\" ."),
                "不应保留被拆散的独立三元组");
    }

    @Test
    void fixPeriodInsteadOfSemicolon_doesNotTreatWordStartingWithTrueAsBoolean() {
        // trueValue 不是布尔字面量，\\b 边界应排除它，不应误触发续行识别
        String in = "@prefix : <http://example.org#> .\n"
                + ":s :p :o .\n"
                + ":prop trueValue .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains(":s :p :o ."), "前一行完整三元组的 '.' 不应被改成 ';'");
    }

    @Test
    void fixAll_largeTtl_skipsBlankLineCollapse() {
        // fix13（空白行压缩）是纯美化步骤；超过 8MB 阈值时应跳过，保留原始连续空行
        String prefix = "@prefix : <http://example.org#> .\n"
                + ":s :p \"a\" .\n";
        String blankRun = "\n\n\n\n"; // 4 个换行 = 3 个连续空行
        String marker = ":__MARKER__ :p \"b\" .\n";

        // 小文件：fix13 生效，连续空行压缩为单个空行
        String small = prefix + blankRun + marker;
        String smallOut = TtlSyntaxFixer.fixAll(small);
        int smallIdx = smallOut.indexOf(":__MARKER__");
        assertTrue(smallIdx > 0);
        assertFalse(smallOut.substring(0, smallIdx).contains("\n\n\n"),
                "小文件应压缩连续空行");

        // 大文件：超过阈值，fix13 跳过，连续空行保留
        StringBuilder big = new StringBuilder(9 * 1024 * 1024);
        big.append(prefix).append(blankRun).append(marker);
        while (big.length() < 8 * 1024 * 1024) {
            big.append(":s :p \"padding\" .\n");
        }
        assertTrue(big.length() > 8 * 1024 * 1024, "测试输入应超过 8MB 阈值");
        String bigOut = TtlSyntaxFixer.fixAll(big.toString());
        int bigIdx = bigOut.indexOf(":__MARKER__");
        assertTrue(bigIdx > 0, "大文件输出应保留 marker");
        assertTrue(bigOut.substring(0, bigIdx).contains("\n\n\n"),
                "大文件应跳过空白行压缩，保留连续空行");
    }

    @Test
    void fixDateTime_dateOnly_prefix_fixedToIsoWithTz() {
        // U9: 纯日期缺少时间部分，fix18 补 T00:00:00，随后 fix19 补时区（开关开启时）
        SystemConfigService.setAppendBeijingOffsetForTests(true);
        String in = ":s :p \"2026-07-10\"^^xsd:dateTime .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("\"2026-07-10T00:00:00+08:00\"^^xsd:dateTime"),
                "纯日期 xsd:dateTime 应补齐时间并追加 +08:00 时区");
    }

    @Test
    void fixDateTime_withMillis_completesTimezone() {
        // U10: 带毫秒的 dateTime 应能被识别并补全时区（开关开启时）
        SystemConfigService.setAppendBeijingOffsetForTests(true);
        String in = ":s :p \"2026-07-16T09:10:39.0\"^^xsd:dateTime .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("\"2026-07-16T09:10:39.0+08:00\"^^xsd:dateTime"),
                "带毫秒的 xsd:dateTime 应保留毫秒并追加时区");
    }

    @Test
    void fixDateTime_fullIri_spaceToT_and_completesTimezone() {
        // U11: 完整 IRI 形式，空格转 T 并补全时区（开关开启时）
        SystemConfigService.setAppendBeijingOffsetForTests(true);
        String in = ":s :p \"2026-07-16 09:10:39\"^^<http://www.w3.org/2001/XMLSchema#dateTime> .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("\"2026-07-16T09:10:39+08:00\"^^<http://www.w3.org/2001/XMLSchema#dateTime>"),
                "完整 IRI 形式应将空格转 T 并补全时区");
    }

    @Test
    void fixDateTime_alreadyHasTimezone_untouched() {
        // U12: 已带时区（Z 或 +08:00）的串不应被二次追加时区（开关开启时）
        SystemConfigService.setAppendBeijingOffsetForTests(true);
        String inZ = ":s :p \"2026-07-16T09:10:39Z\"^^xsd:dateTime .\n";
        String outZ = TtlSyntaxFixer.fixAll(inZ);
        assertTrue(outZ.contains("\"2026-07-16T09:10:39Z\"^^xsd:dateTime"), "已带 Z 的串应保持不变");
        assertFalse(outZ.contains("+08:00"), "带 Z 的串不应被追加 +08:00");

        String inOffset = ":s :p \"2026-07-16T09:10:39+08:00\"^^xsd:dateTime .\n";
        String outOffset = TtlSyntaxFixer.fixAll(inOffset);
        assertTrue(outOffset.contains("\"2026-07-16T09:10:39+08:00\"^^xsd:dateTime"), "已带 +08:00 的串应保持不变");
        assertFalse(outOffset.contains("+08:00+08:00"), "不应重复追加时区");
    }

    @Test
    void fixDateTime_timezoneDisabledByDefault_noOffsetAppended() {
        // U13: 开关默认关闭（不加时区），fix19 应为 no-op，datetime 保持 naive
        String in = ":s :p \"2026-07-16T09:10:39\"^^xsd:dateTime .\n";
        String out = TtlSyntaxFixer.fixAll(in);
        assertTrue(out.contains("\"2026-07-16T09:10:39\"^^xsd:dateTime"),
                "开关关闭时不应追加时区");
        assertFalse(out.contains("+08:00"), "开关关闭时不应出现 +08:00");
    }
}

