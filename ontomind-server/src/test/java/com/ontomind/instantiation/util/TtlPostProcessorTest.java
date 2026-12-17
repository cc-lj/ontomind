package com.ontomind.instantiation.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TtlPostProcessor 单元测试。
 *
 * 平移自 Python 端 tests/test_pipeline_ttl_filter.py，守护 RDF 引擎 Java 化后
 * TTL 后处理行为与历史一致：
 * 1. filterRmlMapperSchemaDuplicates 对字符串字面量中 schema 关键字的误判修复；
 * 2. maskStringLiterals 对各类 Turtle 字符串字面量的掩码；
 * 3. deduplicateTurtleDeclarations / stripNamedIndividuals / addInverseOfDeclarations 行为。
 */
class TtlPostProcessorTest {

    // ==================== maskStringLiterals ====================

    @Test
    void maskStringLiterals_masksSimpleDoubleQuoted() {
        assertEquals("\"\"", TtlPostProcessor.maskStringLiterals("\"rdfs:subClassOf\""));
        assertEquals(":x \"\" .", TtlPostProcessor.maskStringLiterals(":x \"a rdfs:subClassOf b\" ."));
    }

    @Test
    void maskStringLiterals_masksTripleQuotedMultiline() {
        // 三引号跨行字符串：内容（含换行）被整体掩码，仅保留首尾引号
        String in = ":x '''multi\nrdfs:subClassOf\n''' .";
        assertEquals(":x '''''' .", TtlPostProcessor.maskStringLiterals(in));
    }

    @Test
    void maskStringLiterals_handlesEscapedQuotes() {
        // 转义的单/双引号（反斜杠 + 引号）
        assertEquals(":x '' .", TtlPostProcessor.maskStringLiterals(":x 'it\\'s rdfs:subClassOf' ."));
        assertEquals(":x \"\" .", TtlPostProcessor.maskStringLiterals(":x \"esc \\\" rdfs:subClassOf\" ."));
    }

    // ==================== filterRmlMapperSchemaDuplicates ====================

    @Test
    void filter_keepsInstanceWithSchemaKeywordInLiteral() {
        // 实例字段值里出现 rdfs:subClassOf 关键字时，实例必须保留
        String instance = "@prefix : <http://example.com/ns#> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                + "\n"
                + ":CC_107 a :CommunityContribution ;\n"
                + "    :industrySquad \"Agent能力域\" ;\n"
                + "    :communityName \"ascend-agent\" ;\n"
                + "    :requirementBrief \"多个 rdfs:subClassOf 全部收集，丢弃时记录 WARN 日志\" .\n";
        String out = TtlPostProcessor.filterRmlMapperSchemaDuplicates(instance);
        assertTrue(out.contains(":CC_107 a :CommunityContribution"), "含 schema 关键字的实例必须保留");
        assertTrue(out.contains("rdfs:subClassOf"), "字面量中的 rdfs:subClassOf 应原样保留");
    }

    @Test
    void filter_removesRealSchemaDeclarations() {
        // 真实的 schema 声明（类/子类/属性）仍应被过滤，避免回归
        String schema = "@prefix : <http://example.com/ns#> .\n"
                + ":Person a owl:Class .\n"
                + ":Employee rdfs:subClassOf :Person .\n"
                + ":hasName a owl:DatatypeProperty ;\n"
                + "    rdfs:domain :Person ;\n"
                + "    rdfs:range xsd:string .\n";
        String out = TtlPostProcessor.filterRmlMapperSchemaDuplicates(schema);
        assertFalse(out.contains(":Person a owl:Class"), "裸类声明应被过滤");
        assertFalse(out.contains("rdfs:subClassOf :Person"), "子类声明应被过滤");
        assertFalse(out.contains(":hasName a owl:DatatypeProperty"), "属性声明应被过滤");
    }

    // ==================== deduplicateTurtleDeclarations ====================

    @Test
    void deduplicate_keepsLabeledVersionOverBareDeclaration() {
        String in = ":Person a owl:Class .\n"
                + ":Person a owl:Class ;\n"
                + "    rdfs:label \"人\" .\n";
        String out = TtlPostProcessor.deduplicateTurtleDeclarations(in);
        assertFalse(out.contains(":Person a owl:Class ."), "裸类声明应被移除");
        assertTrue(out.contains("rdfs:label \"人\""), "带 label 的完整声明应保留");
    }

    // ==================== stripNamedIndividuals ====================

    @Test
    void stripNamedIndividuals_keepsReferencedIndividual() {
        String in = "@prefix : <http://example.org#> .\n"
                + ":individualA a owl:NamedIndividual .\n"
                + ":ref a owl:NamedIndividual ;\n"
                + "    rdfs:label \"参考\" .\n"
                + ":rule1 a swrl:Imp ;\n"
                + "    swrl:argument1 :ref .\n";
        String out = TtlPostProcessor.stripNamedIndividuals(in);
        assertFalse(out.contains(":individualA a owl:NamedIndividual"), "未引用的个体应被移除");
        assertTrue(out.contains(":ref a owl:NamedIndividual"), "被 SWRL 引用的个体应保留");
        assertTrue(out.contains("rdfs:label \"参考\""));
    }

    // ==================== addInverseOfDeclarations ====================

    @Test
    void addInverseOf_declaresInversePair() {
        String in = ":match a owl:ObjectProperty ;\n"
                + "    rdfs:domain :A ;\n"
                + "    rdfs:range :B .\n"
                + ":prediction a owl:ObjectProperty ;\n"
                + "    rdfs:domain :B ;\n"
                + "    rdfs:range :A .\n"
                + ":hasName a owl:DatatypeProperty ;\n"
                + "    rdfs:domain :A ;\n"
                + "    rdfs:range xsd:string .\n";
        String out = TtlPostProcessor.addInverseOfDeclarations(in);
        assertTrue(out.contains(":match owl:inverseOf :prediction ."), "应声明 match↔prediction 互逆");
        assertTrue(out.contains(":prediction owl:inverseOf :match ."), "应声明反向互逆");
        assertTrue(out.indexOf(":match owl:inverseOf") < out.indexOf(":hasName"), "inverseOf 应插入 DatatypeProperty 段之前");
    }

    // ==================== deduplicateSwrlVariableDeclarations ====================

    @Test
    void dedupeSwrlVariable_removesDuplicateFullIriDeclarations() {
        // 生产实际形态：同一变量 IRI 在每条引用它的规则里重复声明
        String in = "<http://ontomind.com/ontology/9bdb84ec-5f36-4c4d-939f-646f9248a415#Var_s> a swrl:Variable .\n"
                + "<http://ontomind.com/ontology/9bdb84ec-5f36-4c4d-939f-646f9248a415#Var_score> a swrl:Variable .\n"
                + "<http://ontomind.com/ontology/9bdb84ec-5f36-4c4d-939f-646f9248a415#Var_s> a swrl:Variable .\n"
                + "<http://ontomind.com/ontology/9bdb84ec-5f36-4c4d-939f-646f9248a415#Var_score> a swrl:Variable .\n"
                + "<http://ontomind.com/ontology/9bdb84ec-5f36-4c4d-939f-646f9248a415#Var_student> a swrl:Variable .\n";
        String out = TtlPostProcessor.deduplicateSwrlVariableDeclarations(in);
        assertEquals(3, occurrences(out, "swrl:Variable"), "三个不同变量各保留一条");
        assertTrue(out.contains("#Var_s> a swrl:Variable"));
        assertTrue(out.contains("#Var_score> a swrl:Variable"));
        assertTrue(out.contains("#Var_student> a swrl:Variable"));
    }

    @Test
    void dedupeSwrlVariable_handlesPrefixedAndRdfTypeForms() {
        // a 与 rdf:type 两种写法、var:/: 前缀，同一主体 IRI 均视为重复
        String in = "var:s a swrl:Variable .\n"
                + "var:score rdf:type swrl:Variable .\n"
                + "var:s rdf:type swrl:Variable .\n"
                + "var:score a swrl:Variable .\n"
                + ":s a swrl:Variable .\n";
        String out = TtlPostProcessor.deduplicateSwrlVariableDeclarations(in);
        assertEquals(3, occurrences(out, "swrl:Variable"), "var:s / var:score / :s 各一条");
        assertTrue(out.contains("var:s a swrl:Variable"));
        assertTrue(out.contains("var:score rdf:type swrl:Variable"));
        assertTrue(out.contains(":s a swrl:Variable"));
    }

    @Test
    void dedupeSwrlVariable_doesNotTouchInstanceTriples() {
        String in = ":stu1 a :Student .\n"
                + ":stu1 :hasScore \"90\"^^xsd:integer .\n"
                + ":stu1 :note \"a swrl:Variable in a literal\" .\n"
                + ":Var_s a swrl:Variable .\n"
                + ":Var_s a swrl:Variable .\n";
        String out = TtlPostProcessor.deduplicateSwrlVariableDeclarations(in);
        assertEquals(1, occurrences(out, "a swrl:Variable ."), "重复变量声明应合并为一条");
        assertTrue(out.contains(":stu1 a :Student"), "实例类断言不受影响");
        assertTrue(out.contains(":stu1 :hasScore"), "实例数据属性不受影响");
        assertTrue(out.contains("a swrl:Variable in a literal"), "字面量中的字样不受影响");
    }

    @Test
    void dedupeSwrlVariable_noDuplicatesReturnsUnchanged() {
        String in = ":Var_s a swrl:Variable .\n"
                + ":Var_score a swrl:Variable .\n"
                + ":stu1 a :Student .\n";
        assertEquals(in, TtlPostProcessor.deduplicateSwrlVariableDeclarations(in), "无重复时应原样返回");
    }

    private static int occurrences(String haystack, String needle) {
        int count = 0;
        for (int i = 0; (i = haystack.indexOf(needle, i)) != -1; i += needle.length()) {
            count++;
        }
        return count;
    }
}
