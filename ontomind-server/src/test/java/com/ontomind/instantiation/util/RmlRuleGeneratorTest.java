package com.ontomind.instantiation.util;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RmlRuleGenerator 单元测试，覆盖四缺陷修复计划中的用例 U1 - U8：
 *
 * U1: 同表正向对象属性（外键）使用同行模板
 * U2: 同表反向对象属性（显式 joinCondition）
 * U3: 同表反向不可判定时跳过并警告
 * U4: 跨表对象属性保持原有逻辑
 * U5: 场景 B 共享主键跨表竖切合并基类 IRI
 * U6: 场景 A 同表互斥子类严格保持独立 IRI
 * U7: 场景 B 限制条件（无 subClassOf、PK 重叠率 < 90% 等不合并）
 * U8: rdf_list 属性在场景 B 子类上统一走基类 IRI
 */
class RmlRuleGeneratorTest {

    private static final String BASE_URI = "http://example.org#";

    @Test
    void testU1_sameTable_forward_usesTemplateWithForeignKey() {
        // U1: 同表正向（matchedColumn=PARENT）
        List<Map<String, Object>> dpMappings = List.of(
                createDp("TDMSubTest", "TDMSUBTEST", "ID", "http://example.org#id", "xsd:string"),
                createDp("TDMSubTest", "TDMSUBTEST", "PARENT", "http://example.org#parent", "xsd:string")
        );

        List<Map<String, Object>> opMappings = List.of(
                createOp("TDMSubTest", "TDMSUBTEST", "PARENT",
                        "TDMSubTest", "TDMSUBTEST", "",
                        "http://example.org#hasParentSubTest")
        );

        Map<String, String> classTableMap = Map.of("TDMSubTest", "TDMSUBTEST");
        Map<String, String> tablePk = Map.of("TDMSUBTEST", "ID");
        Map<String, String> labelToIriShort = Map.of("TDMSubTest", "TDMSubTest");

        Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                "TDMSUBTEST", List.of(
                        Map.of("ID", "10", "PARENT", "1"),
                        Map.of("ID", "1", "PARENT", "")
                )
        );

        String rml = RmlRuleGenerator.generateRmlRules(dpMappings, opMappings, classTableMap, BASE_URI, tablePk, labelToIriShort, allTableRows);

        assertTrue(rml.contains("rr:predicate <http://example.org#hasParentSubTest>"), "应包含 hasParentSubTest 谓词");
        assertTrue(rml.contains("rr:template \"http://example.org#TDMSubTest_{PARENT}\""), "应使用 PARENT 外键构造目标模板");
        assertFalse(rml.contains("rr:predicate <http://example.org#hasParentSubTest>;\n    rr:objectMap [\n      rr:template \"http://example.org#TDMSubTest_{ID}\""), "不应使用 ID 构造自环目标模板");
        assertFalse(rml.contains("rr:parentTriplesMap"), "正向同表不应生成 parentTriplesMap");
    }

    @Test
    void testU2_sameTable_reverse_usesExplicitJoinCondition() {
        // U2: 同表反向+显式 join（srcLinkCol=ID，tgtJoinCol=PARENT）
        List<Map<String, Object>> dpMappings = List.of(
                createDp("TDMSubTest", "TDMSUBTEST", "ID", "http://example.org#id", "xsd:string"),
                createDp("TDMSubTest", "TDMSUBTEST", "PARENT", "http://example.org#parent", "xsd:string")
        );

        List<Map<String, Object>> opMappings = List.of(
                createOp("TDMSubTest", "TDMSUBTEST", "ID",
                        "TDMSubTest", "TDMSUBTEST", "PARENT",
                        "http://example.org#hasChildSubTest")
        );

        Map<String, String> classTableMap = Map.of("TDMSubTest", "TDMSUBTEST");
        Map<String, String> tablePk = Map.of("TDMSUBTEST", "ID");
        Map<String, String> labelToIriShort = Map.of("TDMSubTest", "TDMSubTest");

        Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                "TDMSUBTEST", List.of(
                        Map.of("ID", "1", "PARENT", ""),
                        Map.of("ID", "10", "PARENT", "1")
                )
        );

        String rml = RmlRuleGenerator.generateRmlRules(dpMappings, opMappings, classTableMap, BASE_URI, tablePk, labelToIriShort, allTableRows);

        assertTrue(rml.contains("rr:predicate <http://example.org#hasChildSubTest>"));
        // 建议项 2: 使用别名 TriplesMap 消除自引用
        assertTrue(rml.contains("rr:parentTriplesMap <#TM0_parent>"), "同表自引用应指向别名 parentTriplesMap");
        assertFalse(rml.contains("rr:parentTriplesMap <#TM0>;"), "同表自引用不应直接引用自身 TriplesMap");
        assertTrue(rml.contains("<#TM0_parent>"), "应生成别名 TriplesMap 声明");
        assertTrue(rml.contains("rr:child \"ID\""));
        assertTrue(rml.contains("rr:parent \"PARENT\""));
    }

    @Test
    void testU3_sameTable_reverse_missingConfig_skipsAndWarns() {
        // U3: 同表反向无显式配置：不生成该 predicateObjectMap，记录 warn
        List<Map<String, Object>> dpMappings = List.of(
                createDp("TDMSubTest", "TDMSUBTEST", "ID", "http://example.org#id", "xsd:string")
        );

        // matchedColumn 为 ID，但未显式配置 targetMatchedColumn
        List<Map<String, Object>> opMappings = List.of(
                createOp("TDMSubTest", "TDMSUBTEST", "ID",
                        "TDMSubTest", "TDMSUBTEST", "",
                        "http://example.org#hasChildSubTest")
        );

        Map<String, String> classTableMap = Map.of("TDMSubTest", "TDMSUBTEST");
        Map<String, String> tablePk = Map.of("TDMSUBTEST", "ID");
        Map<String, String> labelToIriShort = Map.of("TDMSubTest", "TDMSubTest");

        Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                "TDMSUBTEST", List.of(Map.of("ID", "1"))
        );

        List<String> warnLogs = new ArrayList<>();
        String rml = RmlRuleGenerator.generateRmlRules(dpMappings, opMappings, classTableMap, BASE_URI, tablePk, labelToIriShort, allTableRows,
                (lvl, msg) -> {
                    if ("warn".equals(lvl)) warnLogs.add(msg);
                });

        assertFalse(rml.contains("rr:predicate <http://example.org#hasChildSubTest>"), "无法判定方向时应跳过生成");
        assertTrue(warnLogs.stream().anyMatch(msg -> msg.contains("[同表对象属性无法判定方向]")), "应记录无法判定方向的警告");
    }

    @Test
    void testU4_crossTable_generatesNormalJoinCondition() {
        // U4: 跨表对象属性，目标匹配列 != 目标表主键 → 走 rr:joinCondition（parentTriplesMap）
        // （目标匹配列 == 主键时会被模板直连优化接走，见 testCrossTable_templateDirect_whenTargetJoinColIsPk）
        List<Map<String, Object>> dpMappings = List.of(
                createDp("TDMSubTest", "TDMSUBTEST", "ID", "http://example.org#id", "xsd:string"),
                createDp("TDMSubTest", "TDMSUBTEST", "TEST_ID", "http://example.org#testId", "xsd:string"),
                createDp("TDMTest", "TDMTEST", "ID", "http://example.org#id", "xsd:string"),
                createDp("TDMTest", "TDMTEST", "CODE", "http://example.org#code", "xsd:string")
        );

        List<Map<String, Object>> opMappings = List.of(
                createOp("TDMSubTest", "TDMSUBTEST", "TEST_ID",
                        "TDMTest", "TDMTEST", "CODE",
                        "http://example.org#isSubTestOf")
        );

        Map<String, String> classTableMap = Map.of("TDMSubTest", "TDMSUBTEST", "TDMTest", "TDMTEST");
        Map<String, String> tablePk = Map.of("TDMSUBTEST", "ID", "TDMTEST", "ID");
        Map<String, String> labelToIriShort = Map.of("TDMSubTest", "TDMSubTest", "TDMTest", "TDMTest");

        Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                "TDMSUBTEST", List.of(Map.of("ID", "1", "TEST_ID", "100")),
                "TDMTEST", List.of(Map.of("ID", "100", "CODE", "100"))
        );

        String rml = RmlRuleGenerator.generateRmlRules(dpMappings, opMappings, classTableMap, BASE_URI, tablePk, labelToIriShort, allTableRows);

        assertTrue(rml.contains("rr:predicate <http://example.org#isSubTestOf>"));
        assertTrue(rml.contains("rr:parentTriplesMap <#TM"));
        assertTrue(rml.contains("rr:child \"TEST_ID\""));
        assertTrue(rml.contains("rr:parent \"CODE\""));
    }

    @Test
    void testCrossTable_valueDomainMidRange_falseNegativeDowngradedToInfo() {
        // 值域匹配率落在 5%~50% 区间（33%）时，若精确复核（valueDomainResolver）返回高覆盖率，
        // 应判定为「顺序前100行采样假阴性」降级 info，而非误报 join字段匹配率偏低 警告。
        // 场景：96 点表按实体聚簇，前 100 行只覆盖 1 个实体，与维度表 3 个实体的交集 = 1/3 = 33%。
        List<Map<String, Object>> dpMappings = List.of(
                createDp("TA", "DIM_TA", "TG_NO", "http://example.org#tgNo", "xsd:string"),
                createDp("PA", "LOAD_PA", "AREA_NETWORK_NO", "http://example.org#areaNetworkNo", "xsd:string")
        );
        List<Map<String, Object>> opMappings = List.of(
                createOp("TA", "DIM_TA", "TG_NO", "PA", "LOAD_PA", "AREA_NETWORK_NO", "http://example.org#hasPA")
        );
        Map<String, String> classTableMap = Map.of("TA", "DIM_TA", "PA", "LOAD_PA");
        Map<String, String> tablePk = Map.of("DIM_TA", "TG_NO", "LOAD_PA", "ID");
        Map<String, String> labelToIriShort = Map.of("TA", "TA", "PA", "PA");

        List<Map<String, Object>> dimRows = List.of(
                Map.of("TG_NO", "A"),
                Map.of("TG_NO", "B"),
                Map.of("TG_NO", "C")
        );
        List<Map<String, Object>> loadRows = new ArrayList<>();
        for (int i = 0; i < 100; i++) loadRows.add(Map.of("ID", String.valueOf(i), "AREA_NETWORK_NO", "A"));
        loadRows.add(Map.of("ID", "100", "AREA_NETWORK_NO", "B"));
        loadRows.add(Map.of("ID", "101", "AREA_NETWORK_NO", "C"));
        Map<String, List<Map<String, Object>>> allTableRows = Map.of("DIM_TA", dimRows, "LOAD_PA", loadRows);

        List<String[]> emitted = new ArrayList<>();
        RmlRuleGenerator.generateRmlRules(
                dpMappings, opMappings, classTableMap, BASE_URI, tablePk, labelToIriShort, allTableRows,
                Map.of("DIM_TA", 3L, "LOAD_PA", 102L),
                (level, msg) -> emitted.add(new String[]{level, msg}),
                "sdm_rdfizer",
                Map.of(),
                null, // columnUniqueResolver（此处不触发 N:N 检测）
                (srcTable, srcCol, tgtTable, tgtCol) -> 1.0, // 精确复核返回 100% 覆盖率
                null  // isSurrogateKeyResolver
        );

        boolean hasInfoFalseNegative = emitted.stream().anyMatch(e ->
                "info".equals(e[0]) && e[1].contains("判定为顺序采样假阴性"));
        boolean hasMismatchWarn = emitted.stream().anyMatch(e ->
                "warn".equals(e[0]) && e[1].contains("join字段匹配率偏低") && e[1].contains("TA → PA"));
        assertTrue(hasInfoFalseNegative, "精确复核高覆盖率时应降级为 info（顺序采样假阴性），实际: " + emitted);
        assertFalse(hasMismatchWarn, "精确复核高覆盖率时不应再报 join字段匹配率偏低 警告，实际: " + emitted);
    }

    @Test
    void testCrossTable_templateDirect_whenTargetJoinColIsPk() {
        // 跨表对象属性，目标匹配列 == 目标表主键 → 模板直连（免 join），不生成 parentTriplesMap/joinCondition
        List<Map<String, Object>> dpMappings = List.of(
                createDp("TDMSubTest", "TDMSUBTEST", "ID", "http://example.org#id", "xsd:string"),
                createDp("TDMSubTest", "TDMSUBTEST", "TEST_ID", "http://example.org#testId", "xsd:string"),
                createDp("TDMTest", "TDMTEST", "ID", "http://example.org#id", "xsd:string")
        );

        List<Map<String, Object>> opMappings = List.of(
                createOp("TDMSubTest", "TDMSUBTEST", "TEST_ID",
                        "TDMTest", "TDMTEST", "ID",
                        "http://example.org#isSubTestOf")
        );

        Map<String, String> classTableMap = Map.of("TDMSubTest", "TDMSUBTEST", "TDMTest", "TDMTEST");
        Map<String, String> tablePk = Map.of("TDMSUBTEST", "ID", "TDMTEST", "ID");
        Map<String, String> labelToIriShort = Map.of("TDMSubTest", "TDMSubTest", "TDMTest", "TDMTest");

        Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                "TDMSUBTEST", List.of(Map.of("ID", "1", "TEST_ID", "100")),
                "TDMTEST", List.of(Map.of("ID", "100"))
        );

        String rml = RmlRuleGenerator.generateRmlRules(dpMappings, opMappings, classTableMap, BASE_URI, tablePk, labelToIriShort, allTableRows);

        assertTrue(rml.contains("rr:predicate <http://example.org#isSubTestOf>"));
        assertTrue(rml.contains("rr:template \"http://example.org#TDMTest_{TEST_ID}\""), "目标匹配列即主键时应走模板直连");
        assertFalse(rml.contains("rr:parentTriplesMap"), "模板直连不得生成 parentTriplesMap");
    }

    @Test
    void testU5_scenarioB_sharedPkCrossTable_mergesBaseIri() {
        System.setProperty("RML_SHARED_PK_BASE_IRI", "true");
        try {
            // U5: 场景 B：TDMSubTest→表A、TDMSortie→表B，subClassOf 链 + PK 重叠 ≥90%
            String ttl = "@prefix : <http://example.org#> .\n"
                    + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                    + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                    + ":TDMSubTest a owl:Class .\n"
                    + ":TDMSortie a owl:Class ;\n"
                    + "  rdfs:subClassOf :TDMSubTest .\n";

            Map<String, String> classTableMap = new LinkedHashMap<>();
            classTableMap.put("TDMSubTest", "TDMSUBTEST");
            classTableMap.put("TDMSortie", "TDMSORTIE");

            Map<String, String> tablePk = Map.of("TDMSUBTEST", "ID", "TDMSORTIE", "ID");
            Map<String, String> labelToIriShort = Map.of("TDMSubTest", "TDMSubTest", "TDMSortie", "TDMSortie");

            Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                    "TDMSUBTEST", List.of(
                            Map.of("ID", "1"), Map.of("ID", "2"), Map.of("ID", "3")
                    ),
                    "TDMSORTIE", List.of(
                            Map.of("ID", "1"), Map.of("ID", "2")
                    )
            );

            List<String> infoLogs = new ArrayList<>();
            Map<String, String> baseIriMap = RmlRuleGenerator.computeSharedPkBaseIriMap(
                    ttl, classTableMap, tablePk, labelToIriShort, allTableRows,
                    (lvl, msg) -> {
                        if ("info".equals(lvl)) infoLogs.add(msg);
                    });

            assertEquals("TDMSubTest", baseIriMap.get("TDMSortie"), "TDMSortie 应映射到基类 IRI TDMSubTest");
            assertTrue(infoLogs.stream().anyMatch(msg -> msg.contains("[共享主键竖切] TDMSortie 并入基类 IRI TDMSubTest")));

            List<Map<String, Object>> dpMappings = List.of(
                    createDp("TDMSubTest", "TDMSUBTEST", "ID", "http://example.org#id", "xsd:string"),
                    createDp("TDMSortie", "TDMSORTIE", "ID", "http://example.org#id", "xsd:string")
            );

            String rml = RmlRuleGenerator.generateRmlRules(dpMappings, List.of(), classTableMap, BASE_URI, tablePk, labelToIriShort, allTableRows, null, baseIriMap);

            // 两个 TriplesMap 的 subject 模板同为 TDMSubTest_{ID}
            assertTrue(rml.contains("rr:template \"http://example.org#TDMSubTest_{ID}\";\n    rr:class <http://example.org#TDMSubTest>;"));
            assertTrue(rml.contains("rr:template \"http://example.org#TDMSubTest_{ID}\";\n    rr:class <http://example.org#TDMSortie>;"),
                    "TDMSortie 的 subjectMap 模板应并入 TDMSubTest_{ID}，同时保留自身 rr:class <...#TDMSortie>");
        } finally {
            System.clearProperty("RML_SHARED_PK_BASE_IRI");
        }
    }

    @Test
    void testU6_scenarioA_disjointSameTable_keepsSeparateIris() {
        System.setProperty("RML_SHARED_PK_BASE_IRI", "true");
        try {
            // U6: 场景 A：TDMSubProject、TDMTestSubject→同一张表（互斥子类）保持独立 IRI，不合并
            String ttl = "@prefix : <http://example.org#> .\n"
                    + "@prefix owl: <http://www.w3.org/2002/07/owl#> .\n"
                    + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                    + ":TDMSubProject a owl:Class ; rdfs:subClassOf :TDMSubTest .\n"
                    + ":TDMTestSubject a owl:Class ; rdfs:subClassOf :TDMSubTest .\n";

            Map<String, String> classTableMap = new LinkedHashMap<>();
            classTableMap.put("TDMSubProject", "TDMSUBTEST");
            classTableMap.put("TDMTestSubject", "TDMSUBTEST");

            Map<String, String> tablePk = Map.of("TDMSUBTEST", "ID");
            Map<String, String> labelToIriShort = Map.of("TDMSubProject", "TDMSubProject", "TDMTestSubject", "TDMTestSubject");

            Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                    "TDMSUBTEST", List.of(Map.of("ID", "1"), Map.of("ID", "2"))
            );

            Map<String, String> baseIriMap = RmlRuleGenerator.computeSharedPkBaseIriMap(
                    ttl, classTableMap, tablePk, labelToIriShort, allTableRows, null);

            assertTrue(baseIriMap.isEmpty(), "同表子类属于场景 A，严禁跨类合并基类 IRI");

            List<Map<String, Object>> dpMappings = List.of(
                    createDp("TDMSubProject", "TDMSUBTEST", "ID", "http://example.org#id", "xsd:string"),
                    createDp("TDMTestSubject", "TDMSUBTEST", "ID", "http://example.org#id", "xsd:string")
            );

            String rml = RmlRuleGenerator.generateRmlRules(dpMappings, List.of(), classTableMap, BASE_URI, tablePk, labelToIriShort, allTableRows, null, baseIriMap);

            assertTrue(rml.contains("rr:template \"http://example.org#TDMSubProject_{ID}\";"));
            assertTrue(rml.contains("rr:template \"http://example.org#TDMTestSubject_{ID}\";"));
        } finally {
            System.clearProperty("RML_SHARED_PK_BASE_IRI");
        }
    }

    @Test
    void testU7_scenarioB_boundaryConditions_noMerge() {
        System.setProperty("RML_SHARED_PK_BASE_IRI", "true");
        try {
            // U7: 场景 B 边界条件：无 subClassOf 或 PK 重叠率 < 90% 不合并
            // 1. 无 subClassOf
            String ttlNoSubClass = ":A a owl:Class . :B a owl:Class .";
            Map<String, String> classTableMap = Map.of("A", "TABLE_A", "B", "TABLE_B");
            Map<String, String> tablePk = Map.of("TABLE_A", "ID", "TABLE_B", "ID");
            Map<String, String> labelToIriShort = Map.of("A", "A", "B", "B");
            Map<String, List<Map<String, Object>>> rowsFull = Map.of(
                    "TABLE_A", List.of(Map.of("ID", "1")),
                    "TABLE_B", List.of(Map.of("ID", "1"))
            );

            Map<String, String> res1 = RmlRuleGenerator.computeSharedPkBaseIriMap(
                    ttlNoSubClass, classTableMap, tablePk, labelToIriShort, rowsFull, null);
            assertTrue(res1.isEmpty(), "无 subClassOf 链不应合并");

            // 2. PK 重叠率 < 90%
            String ttlWithSubClass = ":B rdfs:subClassOf :A .";
            List<Map<String, Object>> rowsB = new ArrayList<>();
            // 10 行中只有 5 行与 A 重叠（50% < 90%）
            for (int i = 1; i <= 10; i++) {
                rowsB.add(Map.of("ID", String.valueOf(i)));
            }
            List<Map<String, Object>> rowsA = List.of(
                    Map.of("ID", "1"), Map.of("ID", "2"), Map.of("ID", "3"), Map.of("ID", "4"), Map.of("ID", "5")
            );
            Map<String, List<Map<String, Object>>> rowsLowOverlap = Map.of("TABLE_A", rowsA, "TABLE_B", rowsB);

            Map<String, String> res2 = RmlRuleGenerator.computeSharedPkBaseIriMap(
                    ttlWithSubClass, classTableMap, tablePk, labelToIriShort, rowsLowOverlap, null);
            assertTrue(res2.isEmpty(), "PK 重叠率低于 90% 不应合并");
        } finally {
            System.clearProperty("RML_SHARED_PK_BASE_IRI");
        }
    }

    @Test
    void testU8_rdfList_scenarioB_usesBaseIriShort() {
        // U8: rdf_list 属性落在场景 B 子类上，生成的 subject 走基类 iriShort
        List<Map<String, Object>> dpMappings = List.of(
                createRdfListDp("TDMSortie", "TDMSORTIE", "TAGS", "http://example.org#tags")
        );

        Map<String, String> classTableMap = Map.of("TDMSortie", "TDMSORTIE");
        Map<String, String> tablePk = Map.of("TDMSORTIE", "ID");
        Map<String, String> labelToIriShort = Map.of("TDMSortie", "TDMSortie");
        Map<String, String> classToBaseIriShort = Map.of("TDMSortie", "TDMSubTest");

        Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                "TDMSORTIE", List.of(Map.of("ID", "101", "TAGS", "tag1;tag2"))
        );

        String ttl = RmlRuleGenerator.generateRdfListTriples(
                dpMappings, classTableMap, BASE_URI, allTableRows, labelToIriShort, tablePk, classToBaseIriShort);

        assertTrue(ttl.contains("<http://example.org#TDMSubTest_101> <http://example.org#tags>"),
                "rdf_list subject 应当使用并入后的基类 IRI TDMSubTest_101");
        assertFalse(ttl.contains("<http://example.org#TDMSortie_101>"),
                "rdf_list 不应使用原子类 IRI");
    }

    @Test
    void testRdfList_pkWithLeadingTrailingSpace_trimmedToMatchMainSubject() {
        // 主键值前后带空格（含全角空格）时，rdf:List 主语必须与主实例主语一致（去掉前后空白）。
        List<Map<String, Object>> dpMappings = List.of(
                createRdfListDp("Meter", "METER", "TAGS", "http://example.org#tags")
        );

        Map<String, String> classTableMap = Map.of("Meter", "METER");
        Map<String, String> tablePk = Map.of("METER", "ID");
        Map<String, String> labelToIriShort = Map.of("Meter", "Meter");

        Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                "METER", List.of(Map.of("ID", "　101  ", "TAGS", "tag1;tag2"))
        );

        String ttl = RmlRuleGenerator.generateRdfListTriples(
                dpMappings, classTableMap, BASE_URI, allTableRows, labelToIriShort, tablePk, null);

        assertTrue(ttl.contains("<http://example.org#Meter_101> <http://example.org#tags>"),
                "rdf:List 主语应去掉前后空格后得到 Meter_101");
        assertFalse(ttl.contains("Meter_　101"), "rdf:List 主语不得包含未清理的空白");
    }

    @Test
    void testMainPlusExtensionTable_readsFieldsFromEachSourceTable() {
        // 主表 + 扩展表共享主键合并为一个对象：扩展表字段必须从扩展表 CSV 读取，
        // 不能从主表（classTableMap 单表）误读或跳过。同名列（NAME）在两表各指不同属性时更须按表区分。
        List<Map<String, Object>> dpMappings = List.of(
                createDp("Meter", "METER", "ID", "http://example.org#id", "xsd:string"),
                createDp("Meter", "METER", "NAME", "http://example.org#name", "xsd:string"),
                createDp("Meter", "METER_DETAIL", "NAME", "http://example.org#detailName", "xsd:string"),
                createDp("Meter", "METER_DETAIL", "ADDRESS", "http://example.org#address", "xsd:string")
        );

        Map<String, String> classTableMap = Map.of("Meter", "METER");
        Map<String, String> tablePk = Map.of("METER", "ID", "METER_DETAIL", "ID");
        Map<String, String> labelToIriShort = Map.of("Meter", "Meter");

        Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                "METER", List.of(Map.of("ID", "1", "NAME", "主表名")),
                "METER_DETAIL", List.of(Map.of("ID", "1", "NAME", "扩展表名", "ADDRESS", "地址"))
        );

        String rml = RmlRuleGenerator.generateRmlRules(dpMappings, List.of(), classTableMap, BASE_URI, tablePk, labelToIriShort, allTableRows);

        // 扩展表字段不再因「主表无此列」被跳过，也不再因「主表同名列」被误读
        assertTrue(rml.contains("rml:source \"METER_DETAIL.csv\""), "应为扩展表生成独立 TriplesMap");
        assertTrue(rml.contains("rml:reference \"ADDRESS\""), "扩展表独有列 ADDRESS 应被映射而非跳过");
        assertTrue(rml.contains("rr:predicate <http://example.org#detailName>"), "扩展表同名列 NAME 应映射到 detailName 属性");
        assertTrue(rml.contains("rr:predicate <http://example.org#address>"), "扩展表 ADDRESS 应映射到 address 属性");

        // ADDRESS 应落在扩展表 TriplesMap 内，而非主表 TriplesMap 内
        int mainSrc = rml.indexOf("rml:source \"METER.csv\"");
        int extSrc = rml.indexOf("rml:source \"METER_DETAIL.csv\"");
        assertTrue(extSrc > mainSrc, "扩展表 TriplesMap 应排在主表之后");
        String extBlock = rml.substring(extSrc);
        assertTrue(extBlock.contains("rml:reference \"ADDRESS\""), "ADDRESS 引用应位于扩展表 TriplesMap 内");
        String mainBlock = rml.substring(mainSrc, extSrc);
        assertFalse(mainBlock.contains("rml:reference \"ADDRESS\""), "ADDRESS 不得出现在主表 TriplesMap 内");
    }

    @Test
    void testSharedPk_defaultDisabled_doesNotMerge() {
        // 默认未开启 RML_SHARED_PK_BASE_IRI 开关时，即使存在 subClassOf 且 100% 重叠也不合并
        System.clearProperty("RML_SHARED_PK_BASE_IRI");
        String ttl = "@prefix : <http://example.org#> .\n"
                + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                + ":TDMSortie rdfs:subClassOf :TDMSubTest .\n";
        Map<String, String> classTableMap = Map.of("TDMSubTest", "TDMSUBTEST", "TDMSortie", "TDMSORTIE");
        Map<String, String> tablePk = Map.of("TDMSUBTEST", "ID", "TDMSORTIE", "ID");
        Map<String, String> labelToIriShort = Map.of("TDMSubTest", "TDMSubTest", "TDMSortie", "TDMSortie");
        Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                "TDMSUBTEST", List.of(Map.of("ID", "1"), Map.of("ID", "2")),
                "TDMSORTIE", List.of(Map.of("ID", "1"), Map.of("ID", "2"))
        );

        Map<String, String> res = RmlRuleGenerator.computeSharedPkBaseIriMap(
                ttl, classTableMap, tablePk, labelToIriShort, allTableRows, null);
        assertTrue(res.isEmpty(), "默认关闭时不得执行跨表竖切合并");
    }

    @Test
    void testSharedPk_enabled_subCountGreaterThanBaseCount_doesNotMerge() {
        System.setProperty("RML_SHARED_PK_BASE_IRI", "true");
        try {
            String ttl = "@prefix : <http://example.org#> .\n"
                    + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                    + ":TDMSortie rdfs:subClassOf :TDMSubTest .\n";
            Map<String, String> classTableMap = Map.of("TDMSubTest", "TDMSUBTEST", "TDMSortie", "TDMSORTIE");
            Map<String, String> tablePk = Map.of("TDMSUBTEST", "ID", "TDMSORTIE", "ID");
            Map<String, String> labelToIriShort = Map.of("TDMSubTest", "TDMSubTest", "TDMSortie", "TDMSortie");
            Map<String, List<Map<String, Object>>> sampleRows = Map.of(
                    "TDMSUBTEST", List.of(Map.of("ID", "1"), Map.of("ID", "2")),
                    "TDMSORTIE", List.of(Map.of("ID", "1"), Map.of("ID", "2"))
            );
            // 基表 10 行 < 子表 20 行
            Map<String, Long> tableRowCounts = Map.of("TDMSUBTEST", 10L, "TDMSORTIE", 20L);

            Map<String, String> res = RmlRuleGenerator.computeSharedPkBaseIriMap(
                    ttl, classTableMap, tablePk, labelToIriShort, sampleRows, tableRowCounts, null);
            assertTrue(res.isEmpty(), "基表行数 < 子表行数时不得合并");
        } finally {
            System.clearProperty("RML_SHARED_PK_BASE_IRI");
        }
    }

    @Test
    void testSharedPk_enabled_rowCountsSatisfied_mergesNormally() {
        System.setProperty("RML_SHARED_PK_BASE_IRI", "1");
        try {
            String ttl = "@prefix : <http://example.org#> .\n"
                    + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                    + ":TDMSortie rdfs:subClassOf :TDMSubTest .\n";
            Map<String, String> classTableMap = Map.of("TDMSubTest", "TDMSUBTEST", "TDMSortie", "TDMSORTIE");
            Map<String, String> tablePk = Map.of("TDMSUBTEST", "ID", "TDMSORTIE", "ID");
            Map<String, String> labelToIriShort = Map.of("TDMSubTest", "TDMSubTest", "TDMSortie", "TDMSortie");
            Map<String, List<Map<String, Object>>> sampleRows = Map.of(
                    "TDMSUBTEST", List.of(Map.of("ID", "1"), Map.of("ID", "2"), Map.of("ID", "3")),
                    "TDMSORTIE", List.of(Map.of("ID", "1"), Map.of("ID", "2"))
            );
            // 基表 100 行 >= 子表 50 行
            Map<String, Long> tableRowCounts = Map.of("TDMSUBTEST", 100L, "TDMSORTIE", 50L);

            Map<String, String> res = RmlRuleGenerator.computeSharedPkBaseIriMap(
                    ttl, classTableMap, tablePk, labelToIriShort, sampleRows, tableRowCounts, null);
            assertEquals("TDMSubTest", res.get("TDMSortie"), "全条件满足时应正常合并基类 IRI");
        } finally {
            System.clearProperty("RML_SHARED_PK_BASE_IRI");
        }
    }

    @Test
    void testClassIri_nameWithSpace_alignedWithTemplate() {
        // 类名 "Oil Well" 未在 labelToIriShort 中配置，fallback 去空格应与 resolveIriShort 对齐为 OilWell
        List<Map<String, Object>> dpMappings = List.of(
                createDp("Oil Well", "OIL_WELL", "ID", "http://example.org#id", "xsd:string")
        );
        Map<String, String> classTableMap = Map.of("Oil Well", "OIL_WELL");
        Map<String, String> tablePk = Map.of("OIL_WELL", "ID");
        Map<String, String> labelToIriShort = Map.of(); // 空映射，触发 fallback
        Map<String, List<Map<String, Object>>> allTableRows = Map.of(
                "OIL_WELL", List.of(Map.of("ID", "1"))
        );

        String rml = RmlRuleGenerator.generateRmlRules(dpMappings, List.of(), classTableMap, BASE_URI, tablePk, labelToIriShort, allTableRows);

        assertTrue(rml.contains("rr:template \"http://example.org#OilWell_{ID}\";"), "template 应去除空格生成 OilWell_{ID}");
        assertTrue(rml.contains("rr:class <http://example.org#OilWell>;"), "rr:class 必须与 template 去空格后的前缀一致");
        assertFalse(rml.contains("rr:class <http://example.org#Oil Well>"), "rr:class 不得包含非法空格");
    }

    @Test
    void testParseSubClassParents_validTtlWithComment_ignoresComment() {
        // 合法 TTL：Jena 成功解析，注释中的伪声明直接被忽略，不应落入正则提取
        String ttl = "@prefix : <http://example.org#> .\n"
                + "@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .\n"
                + "# :FakeSubClass rdfs:subClassOf :FakeParent .\n"
                + ":RealSubClass rdfs:subClassOf :RealParent .\n";

        Map<String, Set<String>> map = RmlRuleGenerator.parseSubClassParents(ttl);
        assertTrue(map.containsKey("RealSubClass"), "真实关系应提取");
        assertEquals(Set.of("RealParent"), map.get("RealSubClass"));
        assertFalse(map.containsKey("FakeSubClass"), "注释中的关系绝不能被解析");
    }

    @Test
    void testParseSubClassParents_malformedTtl_failsOverToRegex() {
        // 故意构造 Jena 无法解析的非法 TTL（例如缺少前缀声明的非法缩写语法），failover 到正则兜底
        String brokenTtl = "This is not valid turtle syntax at all !!!\n"
                + "# :CommentedSub rdfs:subClassOf :CommentedParent\n"
                + ":FallbackChild rdfs:subClassOf :FallbackParent\n";

        Map<String, Set<String>> map = RmlRuleGenerator.parseSubClassParents(brokenTtl);
        assertTrue(map.containsKey("FallbackChild"), "Jena 异常后正则兜底应提取出 FallbackChild");
        assertEquals(Set.of("FallbackParent"), map.get("FallbackChild"));
        assertFalse(map.containsKey("CommentedSub"), "正则兜底亦应剔除注释行");
    }

    @Test
    void tableCsvSink_hexColumns_encodesBase64AsHex(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path csv = dir.resolve("t.csv");
        String base64 = java.util.Base64.getEncoder().encodeToString(new byte[]{0x01, 0x0f, (byte) 0xab});
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ID", "1");
        row.put("BIN", base64);
        try (RmlRuleGenerator.TableCsvSink sink = new RmlRuleGenerator.TableCsvSink(
                csv, List.of("ID", "BIN"), "ID", List.of(), null, Map.of("bin", "xsd:hexBinary"))) {
            sink.writeRow(row);
        }
        String content = java.nio.file.Files.readString(csv).toLowerCase();
        assertTrue(content.contains("010fab"), "hexBinary 列应写成十六进制: " + content);
    }

    @Test
    void tableCsvSink_typedColumns_normalize(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path csv = dir.resolve("typed.csv");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ID", "1");
        row.put("FLAG", "Y");
        row.put("TS", "2024-01-01 12:00:00");
        row.put("NUM", "1E+3");
        Map<String, String> types = new LinkedHashMap<>();
        types.put("flag", "xsd:boolean");
        types.put("ts", "xsd:dateTime");
        types.put("num", "xsd:decimal");
        try (RmlRuleGenerator.TableCsvSink sink = new RmlRuleGenerator.TableCsvSink(
                csv, List.of("ID", "FLAG", "TS", "NUM"), "ID", List.of(), null, types)) {
            sink.writeRow(row);
        }
        String content = java.nio.file.Files.readString(csv);
        assertTrue(content.contains("true"), "布尔列应规范化为 true: " + content);
        assertTrue(content.contains("2024-01-01T12:00:00"), "日期时间应使用 T 分隔: " + content);
        assertTrue(content.contains("1000"), "decimal 科学计数法应展开: " + content);
    }

    @Test
    void tableCsvSink_typedColumns_invalidValueFallsBackToUntypedLexical(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        // 列级降级为字符串时，CSV 写出的值必须与直接执行器 cellText 一致（不会遗留“更规范化”的词法）
        java.nio.file.Path csv = dir.resolve("invalid.csv");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ID", "1");
        row.put("TS", "0000-00-00 00:00:00");
        try (RmlRuleGenerator.TableCsvSink sink = new RmlRuleGenerator.TableCsvSink(
                csv, List.of("ID", "TS"), "ID", List.of(), null, Map.of("ts", "xsd:dateTime"))) {
            sink.writeRow(row);
        }
        String content = java.nio.file.Files.readString(csv);
        String expected = RmlEngineUtils.cellText("0000-00-00 00:00:00");
        assertTrue(content.contains(expected), "非法值应与直接执行器口径一致: " + content + " expected=" + expected);
    }

    @Test
    void generateRmlRules_keepsDatatypeWhenSamplesValid() {
        List<Map<String, Object>> dps = List.of(createDp("T", "TBL", "TS", "http://x/ts", "xsd:dateTime"));
        String rml = RmlRuleGenerator.generateRmlRules(dps, List.of(), Map.of("T", "TBL"), BASE_URI,
                Map.of("TBL", "ID"), Map.of("T", "T"),
                Map.of("TBL", List.of(Map.of("ID", "1", "TS", "2024-01-01 12:00:00"))));
        assertTrue(rml.contains("rr:datatype xsd:dateTime"), "合法样本应保留类型: " + rml);
    }

    @Test
    void generateRmlRules_demotesColumnWithInvalidSamples() {
        // 全列零日期无法表示为 xsd:dateTime：rr:datatype 列级不可逐值回退，整列降级字符串
        List<Map<String, Object>> dps = List.of(createDp("T", "TBL", "TS", "http://x/ts", "xsd:dateTime"));
        String rml = RmlRuleGenerator.generateRmlRules(dps, List.of(), Map.of("T", "TBL"), BASE_URI,
                Map.of("TBL", "ID"), Map.of("T", "T"),
                Map.of("TBL", List.of(Map.of("ID", "1", "TS", "0000-00-00 00:00:00"))));
        assertFalse(rml.contains("rr:datatype xsd:dateTime"), "全部非法的样本应降级为字符串: " + rml);
        assertTrue(rml.contains("rml:reference \"TS\""), "仍应输出字符串映射: " + rml);
    }

    @Test
    void generateRmlRules_keepsDatatypeWhenSomeSamplesValid() {
        // 个别脏值不降级整列（否则有效值全部丢失类型）；脏值由直接执行器逐值回退
        List<Map<String, Object>> dps = List.of(createDp("T", "TBL", "TS", "http://x/ts", "xsd:dateTime"));
        String rml = RmlRuleGenerator.generateRmlRules(dps, List.of(), Map.of("T", "TBL"), BASE_URI,
                Map.of("TBL", "ID"), Map.of("T", "T"),
                Map.of("TBL", List.of(
                        Map.of("ID", "1", "TS", "2024-01-01 12:00:00"),
                        Map.of("ID", "2", "TS", "0000-00-00 00:00:00"))));
        assertTrue(rml.contains("rr:datatype xsd:dateTime"), "存在有效样本时应保留列类型: " + rml);
    }

    // --- 辅助构造方法 ---
    private static Map<String, Object> createDp(String cls, String table, String col, String propIri, String dataType) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("className", cls);
        m.put("tableName", table);
        m.put("column", col);
        m.put("propertyIri", propIri);
        m.put("dataType", dataType);
        return m;
    }

    private static Map<String, Object> createRdfListDp(String cls, String table, String col, String propIri) {
        Map<String, Object> m = createDp(cls, table, col, propIri, "xsd:string");
        m.put("collectionType", "rdf_list");
        m.put("isMultiValued", true);
        m.put("valueSeparator", "semicolon");
        return m;
    }

    private static Map<String, Object> createOp(String srcCls, String srcTable, String srcCol,
                                               String tgtCls, String tgtTable, String tgtCol,
                                               String propIri) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("className", srcCls);
        m.put("classLabel", srcCls);
        m.put("sourceTableName", srcTable);
        m.put("matchedColumn", srcCol);
        m.put("targetClassLabel", tgtCls);
        m.put("targetTableName", tgtTable);
        m.put("targetMatchedColumn", tgtCol);
        m.put("objectPropertyIri", propIri);
        return m;
    }
}
