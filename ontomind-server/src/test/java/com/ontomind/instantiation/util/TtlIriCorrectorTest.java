package com.ontomind.instantiation.util;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 本体 rdfs:range 的 XSD 字面量类型解析用例。
 *
 * <p>实例化映射若只按 DB 列类型/样例推断，日期时间列常被误判成 xsd:string；
 * Step2/Step5 以本体 range 为权威来源，这里验证解析口径。</p>
 */
class TtlIriCorrectorTest {

    private static final String TTL = """
            @prefix : <http://x/> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

            :t__ts a owl:DatatypeProperty ;
                rdfs:label "时间 v1.0" ;
                rdfs:domain :T ;
                rdfs:range xsd:dateTime .

            :t__d a owl:DatatypeProperty ;
                rdfs:range <http://www.w3.org/2001/XMLSchema#date> .

            :t__n a owl:DatatypeProperty ;
                rdfs:range xsd:integer .

            :t__x a owl:DatatypeProperty ;
                rdfs:range xsd:datatime .

            :hasT a owl:ObjectProperty ;
                rdfs:domain :T ;
                rdfs:range :T2 .
            """;

    @Test
    void extractDataPropertyTypes_prefixedAndFullIri() {
        Map<String, String> types = TtlIriCorrector.extractDataPropertyTypes(TTL);
        assertEquals("xsd:dateTime", types.get("t__ts"));
        assertEquals("xsd:date", types.get("t__d"));
        assertEquals("xsd:integer", types.get("t__n"));
        // 拼写错误也原样解析出来，由 RmlEngineUtils.rmlDatatypeAttr 负责兜底
        assertEquals("xsd:datatime", types.get("t__x"));
        // 对象属性的类 range 不应进入数据属性类型表
        assertFalse(types.containsKey("hasT"));
    }

    @Test
    void parseTtlProperties_keepsDomainAndDataType() {
        Map<String, Map<String, String>> props = TtlIriCorrector.parseTtlProperties(TTL);
        assertEquals("T", props.get("t__ts").get("domain"));
        assertEquals("xsd:dateTime", props.get("t__ts").get("dataType"));
    }

    @Test
    void parseTtlProperties_handlesDecimalsAndLongStrings() {
        String ttl = "@prefix : <http://x/> .\n"
                + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                + "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n\n"
                // 注释里的句点和伪属性声明不应影响解析
                + "# 注释：版本 1.0，:fake a owl:DatatypeProperty .\n"
                + ":p a owl:DatatypeProperty ;\n"
                + "    rdfs:label \"\"\"版本 2.5，含句点 . 与小数\"\"\" ;\n"
                + "    owl:versionInfo 2.5 ;\n"
                + "    rdfs:range xsd:dateTime .\n";
        assertEquals("xsd:dateTime", TtlIriCorrector.extractDataPropertyTypes(ttl).get("p"));
        assertFalse(TtlIriCorrector.extractDataPropertyTypes(ttl).containsKey("fake"), "注释中的伪声明不应被解析");
        assertEquals("版本 2.5，含句点 . 与小数", TtlIriCorrector.parseTtlProperties(ttl).get("p").get("label"));
    }

    @Test
    void parseTtlProperties_supportsPropPrefix() {
        // 平台生成的 TTL 数据/对象属性用 prop: 前缀（@prefix prop: <ontology#>），类用 :。
        String ttl = """
                @prefix : <http://ontomind.org/ontology#> .
                @prefix prop: <http://ontomind.org/ontology#> .
                @prefix owl: <http://www.w3.org/2002/07/owl#> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
                @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

                prop:dataTime a owl:DatatypeProperty ;
                    rdfs:label "数据时间" ;
                    rdfs:domain :TransformerAreaDailyFreezeMeterReading ;
                    rdfs:range xsd:dateTime .

                prop:hasArea a owl:ObjectProperty ;
                    rdfs:domain :A ;
                    rdfs:range :B .
                """;
        Map<String, Map<String, String>> props = TtlIriCorrector.parseTtlProperties(ttl);
        assertTrue(props.containsKey("dataTime"), "prop: 前缀的数据属性必须被解析: " + props.keySet());
        assertEquals("http://ontomind.org/ontology#dataTime", props.get("dataTime").get("iri"));
        assertEquals("xsd:dateTime", props.get("dataTime").get("dataType"));
        assertEquals("TransformerAreaDailyFreezeMeterReading", props.get("dataTime").get("domain"));
        assertEquals("xsd:dateTime", TtlIriCorrector.extractDataPropertyTypes(ttl).get("dataTime"));

        Map<String, Map<String, String>> objProps = TtlIriCorrector.parseTtlObjectProperties(ttl);
        assertTrue(objProps.containsKey("hasArea"), "prop: 前缀的对象属性必须被解析: " + objProps.keySet());
        assertEquals("B", objProps.get("hasArea").get("range"));
    }

    @Test
    void parseTtlProperties_supportsChineseClassLocalNames() {
        // 本体类常用中文本地名（:台区 / :台区档案）。旧正则只认 \w（ASCII），domain 解析为空，
        // 导致 Step2 属性清单不按类分组、AI 把「台区档案」的属性写到「台区」。
        String ttl = """
                @prefix : <http://ontomind.org/ontology#> .
                @prefix owl: <http://www.w3.org/2002/07/owl#> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
                @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

                :台区 a owl:Class ;
                    rdfs:label "台区" .
                :台区档案 a owl:Class ;
                    rdfs:label "台区档案" .

                :meterAssetNo a owl:DatatypeProperty ;
                    rdfs:label "表计资产编号" ;
                    rdfs:domain :台区档案 ;
                    rdfs:range xsd:string .
                :areaName a owl:DatatypeProperty ;
                    rdfs:label "台区名称" ;
                    rdfs:domain :台区 ;
                    rdfs:range xsd:string .
                """;

        Map<String, Map<String, String>> props = TtlIriCorrector.parseTtlProperties(ttl);
        assertEquals("台区档案", props.get("meterAssetNo").get("domain"));
        assertEquals("台区", props.get("areaName").get("domain"));

        Map<String, Map<String, String>> classes = TtlIriCorrector.parseTtlClasses(ttl);
        assertTrue(classes.containsKey("台区"));
        assertTrue(classes.containsKey("台区档案"));
        assertEquals("http://ontomind.org/ontology#台区档案", classes.get("台区档案").get("iri"));
    }

    @Test
    void parseTtlDataPropertyDomains_isStatementScopedAndKeepsMultiDomain() {
        String ttl = """
                @prefix : <http://x/> .
                @prefix owl: <http://www.w3.org/2002/07/owl#> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
                @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

                # 自身没有 domain，不能越过语句边界继承下一个属性的 domain
                :noDomain a owl:DatatypeProperty ;
                    rdfs:label "无域属性" ;
                    rdfs:range xsd:string .
                :multi a owl:DatatypeProperty ;
                    rdfs:label "多域属性" ;
                    rdfs:domain :A, :B ;
                    rdfs:range xsd:string .
                :fullIri a owl:DatatypeProperty ;
                    rdfs:label "完整IRI域属性" ;
                    rdfs:domain <http://x/ns#FullIriClass> ;
                    rdfs:range xsd:string .
                """;

        Map<String, java.util.Set<String>> domains = TtlIriCorrector.parseTtlDataPropertyDomains(ttl);
        assertFalse(domains.containsKey("noDomain"), "无 domain 的属性不应继承后方属性的 domain: " + domains);
        assertEquals(java.util.Set.of("A", "B"), domains.get("multi"));
        assertEquals(java.util.Set.of("FullIriClass"), domains.get("fullIri"),
                "完整 IRI 形式 <...#Class> 不能被 http://www.w3.org 里的点截断");
    }

    @Test
    void parseTtlSubClassOf_supportsChineseNamesAndFullIri() {
        String ttl = """
                @prefix : <http://x/> .
                @prefix owl: <http://www.w3.org/2002/07/owl#> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

                :台区 a owl:Class ;
                    rdfs:subClassOf :台区档案 .
                :SubArea a owl:Class ;
                    rdfs:subClassOf <http://x/ns#台区档案>, :基础档案 .
                """;

        Map<String, java.util.Set<String>> edges = TtlIriCorrector.parseTtlSubClassOf(ttl);
        assertEquals(java.util.Set.of("台区档案"), edges.get("台区"));
        assertEquals(java.util.Set.of("台区档案", "基础档案"), edges.get("SubArea"));
    }

    @Test
    void parseTtlEquivalentClass_isBidirectional() {
        String ttl = """
                @prefix : <http://x/> .
                @prefix owl: <http://www.w3.org/2002/07/owl#> .

                :台区 owl:equivalentClass :TransformerArea .
                """;

        Map<String, java.util.Set<String>> edges = TtlIriCorrector.parseTtlEquivalentClass(ttl);
        assertEquals(java.util.Set.of("TransformerArea"), edges.get("台区"));
        assertEquals(java.util.Set.of("台区"), edges.get("TransformerArea"),
                "equivalentClass 是等价关系，必须双向登记");
    }

    @Test
    void parseTtlObjectProperties_survivesDotsInLabelAndComment() {
        String ttl = """
                @prefix : <http://x/> .
                @prefix owl: <http://www.w3.org/2002/07/owl#> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

                :hasT a owl:ObjectProperty ;
                    rdfs:label "关系 v1.0" ;
                    rdfs:comment "关联条件 dwd_a.id=dwd_b.a_id（关系基数：多对一）" ;
                    rdfs:domain :A ;
                    rdfs:range :B .
                """;
        Map<String, Map<String, String>> props = TtlIriCorrector.parseTtlObjectProperties(ttl);
        assertTrue(props.containsKey("hasT"));
        assertEquals("A", props.get("hasT").get("domain"));
        assertEquals("B", props.get("hasT").get("range"));
        assertTrue(props.get("hasT").get("comment").contains("dwd_a.id=dwd_b.a_id"));
    }
}
