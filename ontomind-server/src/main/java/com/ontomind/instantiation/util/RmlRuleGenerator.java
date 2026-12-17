package com.ontomind.instantiation.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RML 映射规则生成器。
 *
 * <p>从 Python 端 {@code src/ontomind_knowledge/pipeline.py} 平移而来，承载实例化流水线中的 RML 生成逻辑：</p>
 * <ul>
 *   <li>{@link #generateRmlRules} ← {@code _generate_rml_rules}</li>
 *   <li>{@link #exportDataToCsv} ← {@code _export_data_to_csv}</li>
 *   <li>{@link #generateRdfListTriples} ← {@code _generate_rdf_list_triples}</li>
 * </ul>
 *
 * <p>纯字符串/集合逻辑，无 DB 依赖，可单测（exportDataToCsv 除外，需文件系统）。</p>
 */
public final class RmlRuleGenerator {

    private static final Logger log = LoggerFactory.getLogger(RmlRuleGenerator.class);

    private RmlRuleGenerator() {
    }

    /** CSV 导出结果：csvPaths = tableKey → 文件绝对路径；sanitizedCount = 被安全拆分的 "^^" 单元格数。 */
    public static final class CsvExportResult {
        public final Map<String, String> csvPaths;
        public final int sanitizedCount;

        CsvExportResult(Map<String, String> csvPaths, int sanitizedCount) {
            this.csvPaths = csvPaths;
            this.sanitizedCount = sanitizedCount;
        }
    }

    /**
     * 值域匹配精确复核回调：计算「源列值在目标列的命中覆盖率」（外键→主键稳健定义）。
     *
     * <p>用于消除「顺序前 100 行抽样」在大表外键→主键场景下的假阴性：源列（外键）前 100 行的值
     * 恰好没落进目标维度表前 100 行（按物理顺序）时，采样交集会接近 0，把合法关系误判为值域不匹配。</p>
     *
     * <p>覆盖率 = 源列采样值在目标列全表中真实命中的 DISTINCT 个数 / 源列采样值个数。
     * 这是判断「源列是否指向目标列」的正确度量（外键→主键时覆盖率应接近 1）；不用 Jaccard
     * （|A∩B|/|A∪B|），因为外键值域是主键值域的子集，并集被主键大值域撑大，Jaccard 会系统性偏低。</p>
     *
     * @param srcTable 源表名（可能是 LLM 裸表名，由实现方自行反查为真实表/datasource/schema）
     * @param srcCol   源列名
     * @param tgtTable 目标表名（可能是 LLM 裸表名）
     * @param tgtCol   目标列名
     * @return 覆盖率 (0~1)；返回 {@code null} 表示无法精确校验（表名反查失败 / DB 查询异常），调用方回退到抽样判断
     */
    @FunctionalInterface
    public interface ValueDomainResolver {
        Double computeCoverage(String srcTable, String srcCol, String tgtTable, String tgtCol);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** 将值转成非空字符串列表（兼容单字符串与字符串列表），供复合 join 的多列匹配列解析。 */
    private static List<String> strList(Object o) {
        if (o == null) return List.of();
        if (o instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object e : list) {
                if (e != null && !String.valueOf(e).isBlank()) out.add(String.valueOf(e).trim());
            }
            return out;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? List.of() : List.of(s);
    }

    /** 把「逗号/分号/顿号拼接的列名字符串」或「字符串列表」拆成非空列名列表（复合跨表关联键解析用）。 */
    private static List<String> splitCols(Object o) {
        if (o == null) return List.of();
        if (o instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object e : list) {
                if (e != null) out.addAll(splitCols(e));
            }
            return out;
        }
        String s = String.valueOf(o).trim();
        if (s.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String p : s.split("[,，;；、]+")) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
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

    /**
     * 生成 RML 映射规则 Turtle 字符串（对应 {@code _generate_rml_rules}）。
     */
    public static String generateRmlRules(
            List<Map<String, Object>> dpMappings,
            List<Map<String, Object>> opMappings,
            Map<String, String> classTableMap,
            String baseUri,
            Map<String, String> tablePk,
            Map<String, String> labelToIriShort,
            Map<String, List<Map<String, Object>>> allTableRows) {
        return generateRmlRules(dpMappings, opMappings, classTableMap, baseUri, tablePk, labelToIriShort, allTableRows, null, null, null, null, null);
    }

    /**
     * 生成 RML 映射规则（可携带外部日志回调，用于把 join 字段配对与疑似配错检测回传到 Step3 界面）。
     * logSink 为 (level, message) 回调，传 null 时仅记录后端日志。
     *
     * <p>方案1：{@code allTableRows} 现只需携带每表前 N 行抽样（join 字段配对与值域匹配检测用
     * {@code sampleStringValues} 最多取 100 行）；每表精确行数改由 {@code tableRowCounts} 提供，
     * 用于 join 规模预警与值域匹配率分母。大表因此无需把全量行驻留内存。</p>
     */
    public static String generateRmlRules(
            List<Map<String, Object>> dpMappings,
            List<Map<String, Object>> opMappings,
            Map<String, String> classTableMap,
            String baseUri,
            Map<String, String> tablePk,
            Map<String, String> labelToIriShort,
            Map<String, List<Map<String, Object>>> allTableRows,
            BiConsumer<String, String> logSink) {
        return generateRmlRules(dpMappings, opMappings, classTableMap, baseUri, tablePk, labelToIriShort, allTableRows, null, logSink, null, null, null);
    }

    /**
     * 生成 RML 映射规则，支持共享主键跨表竖切基类 IRI 映射（场景 B）。
     *
     * @param classToBaseIriShort 子类到基类 IRI shortName 的映射（用于合并跨表竖切实体的 subject 前缀）
     */
    public static String generateRmlRules(
            List<Map<String, Object>> dpMappings,
            List<Map<String, Object>> opMappings,
            Map<String, String> classTableMap,
            String baseUri,
            Map<String, String> tablePk,
            Map<String, String> labelToIriShort,
            Map<String, List<Map<String, Object>>> allTableRows,
            BiConsumer<String, String> logSink,
            Map<String, String> classToBaseIriShort) {
        return generateRmlRules(dpMappings, opMappings, classTableMap, baseUri, tablePk, labelToIriShort, allTableRows, null, logSink, null, classToBaseIriShort, null);
    }

    /**
     * 生成 RML 映射规则（携带精确行数）。
     */
    public static String generateRmlRules(
            List<Map<String, Object>> dpMappings,
            List<Map<String, Object>> opMappings,
            Map<String, String> classTableMap,
            String baseUri,
            Map<String, String> tablePk,
            Map<String, String> labelToIriShort,
            Map<String, List<Map<String, Object>>> allTableRows,
            Map<String, Long> tableRowCounts,
            BiConsumer<String, String> logSink) {
        return generateRmlRules(dpMappings, opMappings, classTableMap, baseUri, tablePk, labelToIriShort, allTableRows, tableRowCounts, logSink, null, null, null);
    }

    /**
     * 与上一重载相同，额外携带 Step3 实例生成引擎（{@code "rmlmapper"} / {@code "sdm_rdfizer"}），
     * 用于让 join 规模预警等提示文字按实际引擎措辞（RMLMapper 单线程笛卡尔积 join vs SDM-RDFizer 索引并行 join）。
     */
    public static String generateRmlRules(
            List<Map<String, Object>> dpMappings,
            List<Map<String, Object>> opMappings,
            Map<String, String> classTableMap,
            String baseUri,
            Map<String, String> tablePk,
            Map<String, String> labelToIriShort,
            Map<String, List<Map<String, Object>>> allTableRows,
            Map<String, Long> tableRowCounts,
            BiConsumer<String, String> logSink,
            String engine) {
        return generateRmlRules(dpMappings, opMappings, classTableMap, baseUri, tablePk, labelToIriShort, allTableRows, tableRowCounts, logSink, engine, null, null);
    }

    /**
     * 生成 RML 映射规则（全参数方法，不含跨表关联键）。
     * 委托给带 {@code tableJoinKeys} 的重载（传 null 表示不覆盖主语键，回退到各表主键）。
     */
    public static String generateRmlRules(
            List<Map<String, Object>> dpMappings,
            List<Map<String, Object>> opMappings,
            Map<String, String> classTableMap,
            String baseUri,
            Map<String, String> tablePk,
            Map<String, String> labelToIriShort,
            Map<String, List<Map<String, Object>>> allTableRows,
            Map<String, Long> tableRowCounts,
            BiConsumer<String, String> logSink,
            String engine,
            Map<String, String> classToBaseIriShort,
            BiFunction<String, String, Boolean> columnUniqueResolver) {
        return generateRmlRules(dpMappings, opMappings, classTableMap, baseUri, tablePk, labelToIriShort, allTableRows,
                tableRowCounts, logSink, engine, classToBaseIriShort, columnUniqueResolver, null, null, null, null);
    }

    /**
     * 生成 RML 映射规则（含值域精确复核与自增键识别回调）。
     * 委托给全参数方法（传 null 表示不覆盖主语键、不收集结构化报告）。
     *
     * @param valueDomainResolver 值域匹配精确复核回调（见 {@link ValueDomainResolver}），传 null 时值域匹配率 <5%
     *                            不再跳过、降级为警告保留（避免抽样假阴性误跳过合法关系）。
     * @param isSurrogateKeyResolver (tableName, columnName) → 是否自增/代理键（TRUE 自增 / FALSE 非自增 / null 未知）。
     *                              由调用方注入 JDBC IS_AUTOINCREMENT 精确识别，传 null 或返回 null 则回退列名白名单。
     */
    public static String generateRmlRules(
            List<Map<String, Object>> dpMappings,
            List<Map<String, Object>> opMappings,
            Map<String, String> classTableMap,
            String baseUri,
            Map<String, String> tablePk,
            Map<String, String> labelToIriShort,
            Map<String, List<Map<String, Object>>> allTableRows,
            Map<String, Long> tableRowCounts,
            BiConsumer<String, String> logSink,
            String engine,
            Map<String, String> classToBaseIriShort,
            BiFunction<String, String, Boolean> columnUniqueResolver,
            ValueDomainResolver valueDomainResolver,
            BiFunction<String, String, Boolean> isSurrogateKeyResolver) {
        return generateRmlRules(dpMappings, opMappings, classTableMap, baseUri, tablePk, labelToIriShort, allTableRows,
                tableRowCounts, logSink, engine, classToBaseIriShort, columnUniqueResolver, valueDomainResolver,
                isSurrogateKeyResolver, null, null);
    }

    /**
     * 生成 RML 映射规则（全参数方法）。
     *
     * @param tableRowCounts 每表精确行数（用于 join 规模预警与值域匹配分母）
     * @param logSink (level, message) 回调
     * @param engine Step3 实例生成引擎（"rmlmapper" / "sdm_rdfizer"）
     * @param classToBaseIriShort 子类到基类 IRI shortName 的映射（用于合并跨表竖切实体的 subject 前缀）
     * @param columnUniqueResolver (tableName, columnName) → 精确唯一性（TRUE 唯一 / FALSE 非唯一 / null 未知）。
     *                              由调用方注入 DB 端 {@code COUNT(DISTINCT)=COUNT(*)} 校验，传 null 则退回 100 行抽样。
     * @param valueDomainResolver 值域匹配精确复核回调（见 {@link ValueDomainResolver}）。传 null 时值域匹配率 <5%
     *                              不再跳过、降级为警告保留（避免抽样假阴性误跳过合法关系）。
     * @param isSurrogateKeyResolver (tableName, columnName) → 是否自增/代理键（TRUE 自增 / FALSE 非自增 / null 未知）。
     *                              由调用方注入 JDBC IS_AUTOINCREMENT 精确识别，传 null 或返回 null 则回退列名白名单。
     * @param tableJoinKeys 跨表关联键列表（同一类跨多张表时，主表/扩展表的键列覆盖）。传 null/空表示不覆盖主语键。
     * @param report 结构化映射报告收集器（传 null 则不收集）。非空时回填：
     *               engine/baseUri/classCount/classes[]/dataPropertyCount/objectPropertyCount/
     *               objectProperties[]（每项 src/tgt/iri/method/srcCol/tgtCol/note）/skippedCount。
     */
    public static String generateRmlRules(
            List<Map<String, Object>> dpMappings,
            List<Map<String, Object>> opMappings,
            Map<String, String> classTableMap,
            String baseUri,
            Map<String, String> tablePk,
            Map<String, String> labelToIriShort,
            Map<String, List<Map<String, Object>>> allTableRows,
            Map<String, Long> tableRowCounts,
            BiConsumer<String, String> logSink,
            String engine,
            Map<String, String> classToBaseIriShort,
            BiFunction<String, String, Boolean> columnUniqueResolver,
            ValueDomainResolver valueDomainResolver,
            BiFunction<String, String, Boolean> isSurrogateKeyResolver,
            List<Map<String, Object>> tableJoinKeys,
            Map<String, Object> report) {

        if (baseUri != null && !baseUri.contains("#") && !baseUri.endsWith("/")) {
            baseUri = baseUri + "/";
        }

        // 主体/join 列（实例 IRI 与连接键）不做类型规范化；其余数据属性列按类型规范化后再校验词法。
        Map<String, Set<String>> identityColsByTable =
                RmlEngineUtils.identityColumnsByTable(tablePk, opMappings, tableJoinKeys, classTableMap);
        // 列级 datatype 兼容性缓存（同一列可能被多个类映射）
        Map<String, Boolean> datatypeCompatCache = new HashMap<>();

        List<String> lines = new ArrayList<>();
        lines.add("@base <http://ontomind.org/rml/> .");
        lines.add("@prefix rr: <http://www.w3.org/ns/r2rml#> .");
        lines.add("@prefix rml: <http://semweb.mmlab.be/ns/rml#> .");
        lines.add("@prefix ql: <http://semweb.mmlab.be/ns/ql#> .");
        // SDM-RDFizer 用 rdflib 严格 N3 解析器解析 mapping 文件，rr:datatype 引用的 xsd: 等前缀必须显式声明
        // （RMLMapper 的 parser 能容忍未声明前缀，rdflib 不行，缺前缀直接 BadSyntax "Prefix not bound"）。
        lines.add("@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .");
        lines.add("@prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .");
        lines.add("@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .");
        lines.add("@prefix owl: <http://www.w3.org/2002/07/owl#> .");
        lines.add("");

        // 按类聚合数据属性映射
        Map<String, List<Map<String, Object>>> classDpMap = new LinkedHashMap<>();
        for (Map<String, Object> dp : dpMappings) {
            String cls = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
            if (!cls.isEmpty() && !str(dp.get("propertyIri")).isEmpty() && !str(dp.get("column")).isEmpty()) {
                classDpMap.computeIfAbsent(cls, k -> new ArrayList<>()).add(dp);
            }
        }

        // 为对象属性的 join 列自动补充数据属性映射（跨类 Domain 保护）
        Map<String, String> colToPropIri = new LinkedHashMap<>();
        Map<String, String> colOwnerClass = new LinkedHashMap<>();
        for (Map<String, Object> dp : dpMappings) {
            String col = str(dp.get("column"));
            String propIri = str(dp.get("propertyIri"));
            if (!col.isEmpty() && !propIri.isEmpty() && !colToPropIri.containsKey(col)) {
                colToPropIri.put(col, propIri);
                colOwnerClass.put(col, str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className")));
            }
        }
        Map<String, Set<String>> classCols = new LinkedHashMap<>();
        for (Map<String, Object> dp : dpMappings) {
            String cls = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
            String col = str(dp.get("column"));
            if (!cls.isEmpty() && !col.isEmpty()) {
                classCols.computeIfAbsent(cls, k -> new LinkedHashSet<>()).add(col);
            }
        }
        for (Map<String, Object> op : opMappings) {
            String srcClass = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
            String joinCol = str(op.get("matchedColumn"));
            if (srcClass.isEmpty() || joinCol.isEmpty()) {
                continue;
            }
            String owner = colOwnerClass.getOrDefault(joinCol, "");
            if (!owner.isEmpty()) {
                long colClassCount = dpMappings.stream()
                        .filter(dp -> str(dp.get("column")).equals(joinCol) && !str(dp.get("className")).isEmpty())
                        .count();
                if (colClassCount == 1 && !owner.equals(srcClass)) {
                    continue;
                }
            }
            if (colToPropIri.containsKey(joinCol) && !classCols.getOrDefault(srcClass, Set.of()).contains(joinCol)) {
                Map<String, Object> joinDp = new LinkedHashMap<>();
                joinDp.put("className", srcClass);
                joinDp.put("propertyIri", colToPropIri.get(joinCol));
                joinDp.put("column", joinCol);
                joinDp.put("dataType", "");
                // 补充的 join 列数据属性归属源类的主表（classTableMap 已解析为全局 tableKey）
                joinDp.put("tableName", classTableMap.getOrDefault(srcClass, ""));
                classDpMap.computeIfAbsent(srcClass, k -> new ArrayList<>()).add(joinDp);
                classCols.computeIfAbsent(srcClass, k -> new LinkedHashSet<>()).add(joinCol);
            }
        }

        // 使用 ASCII 安全 ID：TM0, TM1, ...
        int mapIndex = 0;
        Map<String, String> classMapId = new LinkedHashMap<>();
        for (String className : classTableMap.keySet()) {
            classMapId.put(className, "TM" + mapIndex);
            mapIndex++;
        }

        // 只生成有实际数据的表的映射规则
        Set<String> tablesWithData = new LinkedHashSet<>();
        if (allTableRows != null) {
            for (Map.Entry<String, List<Map<String, Object>>> e : allTableRows.entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    tablesWithData.add(e.getKey());
                }
            }
        }
        Set<String> definedMaps = new LinkedHashSet<>();
        Map<String, Set<String>> classMissingCols = new LinkedHashMap<>();

        // 跨表关联键索引：key = className + "\u0000" + tableName → 扩展表关联键列（可复合，多列逗号分隔）。
        // 用于同一类的数据属性跨多张表时，显式指定主表/扩展表的主语键列（覆盖各表自身主键）。
        // mainKeyColumn 语义上属于「主表」而非扩展表，故单独按类提取（首个非空即生效），
        // 使一个类跨三/四张表时，主表键列只需填一次、对所有扩展表统一生效。
        Map<String, List<String>> mainKeyColsMap = new LinkedHashMap<>(); // className → 主表键列
        Map<String, List<String>> joinKeyColsMap = new LinkedHashMap<>(); // className\0tableName → 扩展表键列
        if (tableJoinKeys != null) {
            for (Map<String, Object> jk : tableJoinKeys) {
                if (jk == null) continue;
                String jc = str(jk.get("className"));
                String jt = str(jk.get("tableName"));
                if (jc.isEmpty()) continue;
                List<String> mkCols = splitCols(jk.get("mainKeyColumn"));
                if (!mkCols.isEmpty()) mainKeyColsMap.putIfAbsent(jc, mkCols);
                if (jt.isEmpty()) continue;
                joinKeyColsMap.put(jc + "\u0000" + jt, splitCols(jk.get("joinKeyColumn")));
            }
        }

        // 数据属性映射按 (类, 源表) 分组：一个类可能跨多张表（主表 + 扩展表共享主键合并为一个对象），
        // 每张表各自生成一个 TriplesMap（同一 subject 模板），逻辑源指向各自 CSV，列存在性校验也按各自表做。
        // 否则扩展表字段会误从主表读取（列名恰好同名时取错列）或因列在主表不存在而被跳过。
        Map<String, Map<String, List<Map<String, Object>>>> classTableDpMap = new LinkedHashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> cd : classDpMap.entrySet()) {
            String cls = cd.getKey();
            for (Map<String, Object> dp : cd.getValue()) {
                String tbl = str(dp.get("tableName"));
                if (tbl.isEmpty()) {
                    tbl = classTableMap.getOrDefault(cls, "");
                }
                if (tbl.isEmpty()) {
                    continue;
                }
                classTableDpMap.computeIfAbsent(cls, k -> new LinkedHashMap<>())
                        .computeIfAbsent(tbl, k -> new ArrayList<>())
                        .add(dp);
            }
        }

        for (Map.Entry<String, String> e : classTableMap.entrySet()) {
            String className = e.getKey();
            String mainTable = e.getValue();
            String iriShort = labelToIriShort.getOrDefault(className, className).replace(" ", "");
            String classIri = baseUri + iriShort;
            String subjectIriShort = resolveIriShort(className, labelToIriShort, classToBaseIriShort);

            // 该类的源表集合：主表在前，其余扩展表按映射出现顺序追加（确定性输出）
            LinkedHashSet<String> classTables = new LinkedHashSet<>();
            if (tablesWithData.contains(mainTable)) {
                classTables.add(mainTable);
            }
            Map<String, List<Map<String, Object>>> tableDps = classTableDpMap.getOrDefault(className, Map.of());
            for (String tbl : tableDps.keySet()) {
                if (tablesWithData.contains(tbl)) {
                    classTables.add(tbl);
                }
            }
            if (classTables.isEmpty()) {
                continue;
            }

            for (String tableName : classTables) {
                String mapId;
                boolean isMainTable = tableName.equals(mainTable);
                if (isMainTable) {
                    mapId = classMapId.get(className);
                    definedMaps.add(mapId);
                } else {
                    // 扩展表：独立 TriplesMap，仅承载该表的数据属性三元组（同一 subject，落到同一对象上），
                    // 不参与对象属性 join 的 parentTriplesMap 引用。
                    mapId = "TM" + mapIndex;
                    mapIndex++;
                }

                // 该表实际存在的列（校验数据属性列是否真实存在，避免 SDM-RDFizer 逐行 "attribute missing" 静默丢三元组）
                Set<String> actualCols = null;
                Map<String, String> actualColsLower = null;
                if (allTableRows != null) {
                    List<Map<String, Object>> rows = allTableRows.get(tableName);
                    if (rows != null && !rows.isEmpty() && rows.get(0) != null) {
                        actualCols = rows.get(0).keySet();
                        actualColsLower = new LinkedHashMap<>();
                        for (String c : actualCols) {
                            actualColsLower.putIfAbsent(c.toLowerCase(), c);
                        }
                    }
                }

                // 主语键 = 该表自己的主键。主表 + 扩展表合并为一个对象的前提是两表主语键值域一致（共享主键）：
                // subject 模板里的 {列} 会被引擎替换成列值，值相同即落到同一实例 IRI（列名不同不影响）。
                // 扩展表若用自增主键 + 外键关联主表，需改取外键列当主语键——由 Step2「跨表关联键」tableJoinKeys 显式指定：
                // 主表用 mainKeyColumn、扩展表用 joinKeyColumn 覆盖各自主键。复合关联键（多列）统一收敛到
                // 确定性代理列 _pk_id（由 CSV 物化层按关联键列计算），主表与扩展表在同一复合业务键上合并为同一实例。
                String pkCol = tablePk.get(tableName);
                String idCol = effectiveIdColumn(tableName, pkCol, allTableRows);
                List<String> keyCols = isMainTable
                        ? mainKeyColsMap.getOrDefault(className, List.of())
                        : joinKeyColsMap.getOrDefault(className + "\u0000" + tableName, List.of());
                if (!keyCols.isEmpty()) {
                    if (keyCols.size() > 1) {
                        // 复合关联键：所有键列都真实存在于表抽样行时才用代理列 _pk_id（CSV 物化层已按同列计算），
                        // 否则（键列缺失/配错）回退该表自身主键，避免 subject 模板引用不存在的 _pk_id 产生坏 RML。
                        boolean allPresent = true;
                        if (actualColsLower != null) {
                            for (String c : keyCols) {
                                if (!actualColsLower.containsKey(c.toLowerCase())) {
                                    allPresent = false;
                                    break;
                                }
                            }
                        }
                        if (allPresent) {
                            idCol = CompositeKeyUtil.SURROGATE_COL;
                            log.info("[RML] 类 {} 表 {} 使用复合关联键 {} → 主语键 {}", className, tableName, keyCols, idCol);
                        } else {
                            log.warn("[RML] 类 {} 表 {} 的复合关联键 {} 中有列不存在，回退到主语键 {}", className, tableName, keyCols, idCol);
                        }
                    } else {
                        String single = keyCols.get(0);
                        if (actualColsLower != null) {
                            if (actualColsLower.containsKey(single.toLowerCase())) {
                                idCol = actualColsLower.get(single.toLowerCase());
                            } else {
                                log.warn("[RML] 类 {} 表 {} 的关联键列 {} 在表中不存在，回退到主语键 {}", className, tableName, single, idCol);
                            }
                        } else {
                            // 无抽样列信息，信任用户指定的列名（subject 模板引用该列）
                            idCol = single;
                        }
                    }
                }

                lines.add("<#" + mapId + ">");
                lines.add("  rml:logicalSource [");
                lines.add("    rml:source \"" + tableName + ".csv\";");
                lines.add("    rml:referenceFormulation ql:CSV");
                lines.add("  ];");
                lines.add("  rr:subjectMap [");
                lines.add("    rr:template \"" + baseUri + subjectIriShort + "_{" + idCol + "}\";");
                lines.add("    rr:class <" + classIri + ">;");
                lines.add("    rr:class <http://www.w3.org/2002/07/owl#NamedIndividual>");
                lines.add("  ];");

                String labelColumn = null;
                for (Map<String, Object> dp : tableDps.getOrDefault(tableName, List.of())) {
                    String propIri = str(dp.get("propertyIri"));
                    String col = str(dp.get("column"));
                    if (propIri.isEmpty() || col.isEmpty()) {
                        continue;
                    }
                    // 列存在性校验：精确匹配 → 忽略大小写匹配 → 缺失则记录并跳过该三元组映射
                    String resolvedCol = col;
                    if (actualCols != null) {
                        if (actualCols.contains(col)) {
                            resolvedCol = col;
                        } else if (actualColsLower != null && actualColsLower.containsKey(col.toLowerCase())) {
                            resolvedCol = actualColsLower.get(col.toLowerCase());
                        } else {
                            classMissingCols.computeIfAbsent(className + "\u0000" + tableName, k -> new LinkedHashSet<>()).add(col);
                            continue;
                        }
                    }
                    String dataType = str(dp.get("dataType"));
                    String columnType = str(dp.get("columnType"));
                    String dtAttr = RmlEngineUtils.rmlDatatypeAttr(dataType, columnType);
                    // rr:datatype 是列级的，无法逐值回退字符串：样本中所有非空值都非法（零日期/ID 串配数值类型等）时
                    // 整列降级为字符串；个别脏值保留类型，由直接执行器逐值回退。
                    if (!dtAttr.isEmpty()) {
                        boolean typedNormalization = !identityColsByTable
                                .getOrDefault(tableName, Set.of()).contains(resolvedCol.toLowerCase());
                        String compatKey = tableName + "\u0000" + resolvedCol + "\u0000" + dtAttr;
                        Boolean cached = datatypeCompatCache.get(compatKey);
                        boolean compatible;
                        if (cached != null) {
                            compatible = cached;
                        } else {
                            compatible = RmlEngineUtils.samplesCompatible(
                                    allTableRows == null ? null : allTableRows.get(tableName),
                                    resolvedCol, dtAttr, typedNormalization);
                            datatypeCompatCache.put(compatKey, compatible);
                        }
                        if (!compatible) {
                            emit(logSink, "warn", "类 " + className + " 列 " + tableName + "." + col
                                    + " 的样本值全部与 " + dtAttr + " 不兼容（如整列零日期/非法值），已按字符串落库");
                            dtAttr = "";
                        }
                    }
                    lines.add("  rr:predicateObjectMap [");
                    lines.add("    rr:predicate <" + propIri + ">;");
                    if (!dtAttr.isEmpty()) {
                        lines.add("    rr:objectMap [ rml:reference \"" + resolvedCol + "\"; rr:datatype " + dtAttr + " ]");
                    } else {
                        lines.add("    rr:objectMap [ rml:reference \"" + resolvedCol + "\" ]");
                    }
                    lines.add("  ];");
                    if (labelColumn == null) {
                        String propLabel = str(dp.get("propertyLabel"));
                        if (propLabel.toLowerCase().endsWith("name")) {
                            labelColumn = resolvedCol;
                        }
                    }
                }

                if (labelColumn != null) {
                    lines.add("  rr:predicateObjectMap [");
                    lines.add("    rr:predicate <http://www.w3.org/2000/01/rdf-schema#label>;");
                    lines.add("    rr:objectMap [ rml:reference \"" + labelColumn + "\" ]");
                    lines.add("  ];");
                }

                lines.add(".");
                lines.add("");
            }
        }

        // 汇总缺失列告警（一处集中提示，替代 SDM-RDFizer 逐行 "attribute missing" 刷屏）
        if (!classMissingCols.isEmpty()) {
            int totalMissing = classMissingCols.values().stream().mapToInt(Set::size).sum();
            log.warn("[RML] 共 {} 个数据属性列在对应表中不存在，已跳过映射：", totalMissing);
            for (Map.Entry<String, Set<String>> m : classMissingCols.entrySet()) {
                String key = m.getKey();
                int sep = key.indexOf('\u0000');
                String cls = sep >= 0 ? key.substring(0, sep) : key;
                String tbl = sep >= 0 ? key.substring(sep + 1) : classTableMap.getOrDefault(cls, "");
                log.warn("[RML]   类 {}（表 {}）缺失列: {}", cls, tbl, m.getValue());
                emit(logSink, "warn", "数据属性列缺失: 类 " + cls + "（表 " + tbl + "）以下列在表中不存在已跳过: " + m.getValue());
            }
        }

        // 对象属性（join 条件）
        int opSkipped = 0;
        int opProcessed = 0;
        int opSrcColMissing = 0;
        int opExplicitJoin = 0;
        int opNoTargetBody = 0;
        int opTemplateFallback = 0;
        int opTemplateDirect = 0;  // 模板直连：目标 join 列即目标类 ID 列（1:1 / N:1 外键→主键），免大表 join
        int opSrcColUnreliable = 0;
        int opPkFallback = 0;
        int pairMismatchCount = 0; // 真实配对问题：自引用不同列 / 值域匹配率低 / 多对多 N:N / 同表方向不可判定
        int scaleWarnCount = 0;    // 仅两表组合规模偏大提示（非配对错误）
        int opZeroMatchSkipped = 0;
        int opUnsafeSkipped = 0;
        int opColNotInClassTable = 0;
        int opCompositeMismatch = 0;
        // 映射报告收集（report 非空时回填每条对象属性的落点方法与跳过原因）
        List<Map<String, Object>> reportOps = (report != null) ? new ArrayList<>() : null;
        int reportSkipCount = 0;
        // 列唯一性探测缓存（表.列 -> 是否唯一），避免对同一大表列反复全扫描
        Map<String, Boolean> colUniqueCache = new HashMap<>();

        for (Map<String, Object> op : opMappings) {
            String srcClass = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
            String tgtClass = str(op.get("targetClassLabel"));
            String objPropIri = str(op.get("objectPropertyIri"));
            String linkCol = str(op.get("sourceMatchedColumn")).isEmpty() ? str(op.get("matchedColumn")) : str(op.get("sourceMatchedColumn"));
            String srcTableExplicit = str(op.get("sourceTableName"));
            String tgtTableExplicit = str(op.get("targetTableName"));
            String tgtColExplicit = str(op.get("targetMatchedColumn"));

            if (srcClass.isEmpty() || tgtClass.isEmpty() || objPropIri.isEmpty() || linkCol.isEmpty()) {
                opSkipped++;
                log.warn("[RML] 对象属性映射跳过 (字段缺失): src_class={}, tgt_class={}, iri={}, sourceMatchedColumn={}",
                        srcClass, tgtClass, objPropIri, linkCol);
                reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", linkCol, "", "字段缺失（类/属性IRI/匹配列为空）");
                reportSkipCount++;
                continue;
            }

            // —— 复合 join：多列匹配列（联合外键 → 联合主键），生成多条 rr:joinCondition 的 AND 连接。——
            // 联合主键/外键的实例身份已由 _pk_id 代理列统一（subjectMap），此处只需按列序成对连接。
            List<String> compSrcCols = strList(op.get("sourceMatchedColumns"));
            List<String> compTgtCols = strList(op.get("targetMatchedColumns"));
            // 复合键列数不一致（两侧任一为多列且列数不等）→ 复合 join 会退化为单列误连（如源 2 列 vs 目标 4 列
            // 只取首列 tg_no=tg_no 错误 join），显式跳过而非静默降级，避免产出错误 RML。
            // 排在 _joinUnsafe 之前：列数不一致是结构错误，比多对多更优先、更准确反映根因。
            if ((compSrcCols.size() > 1 || compTgtCols.size() > 1) && compSrcCols.size() != compTgtCols.size()) {
                opCompositeMismatch++;
                emit(logSink, "warn", "[对象属性断链] " + srcClass + " → " + tgtClass
                        + " 复合匹配列数不一致（源 " + compSrcCols.size() + " 列 " + compSrcCols
                        + " vs 目标 " + compTgtCols.size() + " 列 " + compTgtCols
                        + "），已跳过该关系，请回 Step2 对齐两侧列数或改单列映射");
                reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", String.join("+", compSrcCols), String.join("+", compTgtCols), "复合键列数不匹配");
                reportSkipCount++;
                continue;
            }

            // Step2 多对多校验标记的目标列非唯一 join：跳过，避免事实表×事实表 N:N 笛卡尔积膨胀拖死引擎
            if (boolVal(op.get("_joinUnsafe"))) {
                opUnsafeSkipped++;
                emit(logSink, "warn", "[对象属性断链] " + srcClass + " → " + tgtClass
                        + " 目标匹配列非唯一（多对多膨胀风险），已跳过该关系，请回 Step2 把「目标匹配列」改为目标表的唯一列/主键");
                reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", linkCol, "", "多对多N:N笛卡尔积风险");
                reportSkipCount++;
                continue;
            }
            if (compSrcCols.size() > 1 && compTgtCols.size() > 1 && compSrcCols.size() == compTgtCols.size()) {
                // 优先用类归属表（Step3 已把 LLM 裸表名解析成全局唯一 tableKey，含跨 schema 消歧），
                // 仅当类未进 classTableMap 时才回退到显式表名，保证 tablePk/tablesWithData/effectiveIdColumn 按键一致。
                String cSrcTable = classTableMap.getOrDefault(srcClass, "");
                if (cSrcTable.isEmpty()) cSrcTable = srcTableExplicit;
                String cTgtTable = classTableMap.getOrDefault(tgtClass, "");
                if (cTgtTable.isEmpty()) cTgtTable = tgtTableExplicit;
                if (cSrcTable.isEmpty() || cTgtTable.isEmpty()) {
                    opSkipped++;
                    log.warn("[RML] 复合对象属性映射跳过 (表缺失): {}→{}", srcClass, tgtClass);
                    reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", String.join("+", compSrcCols), String.join("+", compTgtCols), "复合join表缺失");
                    reportSkipCount++;
                    continue;
                }
                // 复合 join 列存在性校验：任一列在对应表抽样行中不存在即跳过，避免产出坏 RML（SDM-RDFizer attribute missing）。
                boolean compColOk = true;
                if (allTableRows != null) {
                    List<Map<String, Object>> compSrcRows = allTableRows.get(cSrcTable);
                    if (compSrcRows != null && !compSrcRows.isEmpty() && compSrcRows.get(0) != null) {
                        for (String c : compSrcCols) {
                            if (!compSrcRows.get(0).containsKey(c)) { compColOk = false; break; }
                        }
                    }
                    if (compColOk) {
                        List<Map<String, Object>> compTgtRows = allTableRows.get(cTgtTable);
                        if (compTgtRows != null && !compTgtRows.isEmpty() && compTgtRows.get(0) != null) {
                            for (String c : compTgtCols) {
                                if (!compTgtRows.get(0).containsKey(c)) { compColOk = false; break; }
                            }
                        }
                    }
                }
                if (!compColOk) {
                    opColNotInClassTable++;
                    emit(logSink, "warn", "[对象属性断链] " + srcClass + " → " + tgtClass
                            + ": 复合匹配列 " + compSrcCols + " / " + compTgtCols
                            + " 中存在表内缺失列，已跳过该关系，请回 Step2 修正");
                    reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", String.join("+", compSrcCols), String.join("+", compTgtCols), "复合匹配列缺失");
                    reportSkipCount++;
                    continue;
                }
                if (!classMapId.containsKey(srcClass)) {
                    classMapId.put(srcClass, "TM" + mapIndex);
                    mapIndex++;
                }
                if (!classMapId.containsKey(tgtClass)) {
                    classMapId.put(tgtClass, "TM" + mapIndex);
                    mapIndex++;
                }
                String cSrcMapId = classMapId.get(srcClass);
                String cTgtMapId = classMapId.get(tgtClass);
                String cTgtIriShort = labelToIriShort.getOrDefault(tgtClass, tgtClass).replace(" ", "");
                String cTgtResolvedIriShort = resolveIriShort(tgtClass, labelToIriShort, classToBaseIriShort);
                String cTgtClassIri = baseUri + cTgtIriShort;
                String cTgtPk = (cTgtTable != null && !cTgtTable.isEmpty()) ? tablePk.get(cTgtTable) : null;
                String cTgtIdCol = effectiveIdColumn(cTgtTable, cTgtPk, allTableRows);

                boolean cTgtHasData = tablesWithData.contains(cTgtTable);
                if (!cTgtHasData) {
                    opNoTargetBody++;
                    emit(logSink, "warn", "[对象属性断链] " + srcClass + " → " + tgtClass
                            + " 目标表 " + cTgtTable + " 无数据，已跳过复合 join");
                    reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", String.join("+", compSrcCols), String.join("+", compTgtCols), "目标表无数据");
                    reportSkipCount++;
                    continue;
                }
                if (!definedMaps.contains(cTgtMapId)) {
                    lines.add("<#" + cTgtMapId + ">");
                    lines.add("  rml:logicalSource [");
                    lines.add("    rml:source \"" + cTgtTable + ".csv\";");
                    lines.add("    rml:referenceFormulation ql:CSV");
                    lines.add("  ];");
                    lines.add("  rr:subjectMap [");
                    lines.add("    rr:template \"" + baseUri + cTgtResolvedIriShort + "_{" + cTgtIdCol + "}\";");
                    lines.add("    rr:class <" + cTgtClassIri + ">;");
                    lines.add("    rr:class <http://www.w3.org/2002/07/owl#NamedIndividual>");
                    lines.add("  ].");
                    lines.add("");
                    definedMaps.add(cTgtMapId);
                }

                lines.add("<#" + cSrcMapId + ">");
                lines.add("  rr:predicateObjectMap [");
                lines.add("    rr:predicate <" + objPropIri + ">;");
                lines.add("    rr:objectMap [");
                lines.add("      rr:parentTriplesMap <#" + cTgtMapId + ">;");
                for (int i = 0; i < compSrcCols.size(); i++) {
                    lines.add("      rr:joinCondition [");
                    lines.add("        rr:child \"" + compSrcCols.get(i) + "\";");
                    lines.add("        rr:parent \"" + compTgtCols.get(i) + "\"");
                    lines.add("      ]" + (i < compSrcCols.size() - 1 ? ";" : ""));
                }
                lines.add("    ]");
                lines.add("  ].");
                lines.add("");
                opProcessed++;
                opExplicitJoin++;
                emit(logSink, "info", "[对象属性join(复合)] " + srcClass + " → " + tgtClass
                        + ": " + cSrcTable + "." + compSrcCols + " = " + cTgtTable + "." + compTgtCols);
                reportOp(reportOps, srcClass, tgtClass, objPropIri, "复合join",
                        String.join("+", compSrcCols), String.join("+", compTgtCols),
                        cSrcTable + "." + compSrcCols + " = " + cTgtTable + "." + compTgtCols);
                continue;
            }

            if (!classMapId.containsKey(srcClass)) {
                classMapId.put(srcClass, "TM" + mapIndex);
                mapIndex++;
            }
            if (!classMapId.containsKey(tgtClass)) {
                classMapId.put(tgtClass, "TM" + mapIndex);
                mapIndex++;
            }

            String srcTable = !srcTableExplicit.isEmpty() ? srcTableExplicit : classTableMap.getOrDefault(srcClass, "");
            String srcLinkCol = linkCol;

            String tgtTable = !tgtTableExplicit.isEmpty() ? tgtTableExplicit : classTableMap.getOrDefault(tgtClass, "");
            String tgtPk = (tgtTable != null && !tgtTable.isEmpty()) ? tablePk.get(tgtTable) : null;
            if (tgtPk == null || tgtPk.isEmpty()) {
                tgtPk = "_row_id";
            }

            boolean hasExplicitJoin = !srcTableExplicit.isEmpty() && !tgtTableExplicit.isEmpty() && !tgtColExplicit.isEmpty();
            String tgtJoinCol;
            String joinMatchMethod;

            if (hasExplicitJoin) {
                tgtJoinCol = tgtColExplicit;
                joinMatchMethod = "explicit";
                opExplicitJoin++;
                log.info("[RML] 对象属性 join (显式): {}→{}, {}.{} = {}.{}",
                        srcClass, tgtClass, srcTable, srcLinkCol, tgtTable, tgtJoinCol);

                // —— Step3 界面可读的 join 字段配对清单 + 疑似配错检测 ——
                emit(logSink, "info", "[对象属性join] " + srcClass + " → " + tgtClass
                        + ": " + srcTable + "." + srcLinkCol + " = " + tgtTable + "." + tgtJoinCol);

                List<Map<String, Object>> jSrcRows = (allTableRows != null) ? allTableRows.get(srcTable) : null;
                List<Map<String, Object>> jTgtRows = (allTableRows != null) ? allTableRows.get(tgtTable) : null;
                boolean joinSelfTable = !srcTable.isEmpty() && srcTable.equals(tgtTable);
                boolean colNameDiffers = !srcLinkCol.isEmpty() && !srcLinkCol.equalsIgnoreCase(tgtJoinCol);

                // 1) 自引用 + 两列名不同：高度可疑（如 FLEX_VALUE_SET_ID = FLEX_VALUE_ID 跨域自关联）
                if (joinSelfTable && colNameDiffers) {
                    pairMismatchCount++;
                    emit(logSink, "warn", "[join疑似配错] 自引用关系 " + srcClass + " → " + tgtClass
                            + " 用了不同列 " + srcLinkCol + " = " + tgtJoinCol
                            + "，若不是有意的父子/层级关系，请到 Step2 修改该对象属性的「目标匹配列」为与源列同域的字段");
                }

                // 2) 值域匹配率检测（对非自增 ID 字段有效；自增序列重合会漏检，故配合 1) 一起用）
                if (colNameDiffers && jSrcRows != null && !jSrcRows.isEmpty()
                        && jTgtRows != null && !jTgtRows.isEmpty()) {
                    // 自增/代理键识别：JDBC IS_AUTOINCREMENT 精确（回调）优先，列名白名单兜底。
                    // 两列都是自增键时覆盖率检测失效（自增序列天然重合），跳过覆盖率判断、只警告（可能是共享主键合法场景，不跳过）。
                    boolean srcSurrogate = isSurrogateKey(srcTable, srcLinkCol, isSurrogateKeyResolver);
                    boolean tgtSurrogate = isSurrogateKey(tgtTable, tgtJoinCol, isSurrogateKeyResolver);
                    if (srcSurrogate && tgtSurrogate) {
                        pairMismatchCount++;
                        emit(logSink, "warn", "[join疑似配错] " + srcClass + " → " + tgtClass
                                + " 源列 " + srcLinkCol + " 与目标列 " + tgtJoinCol
                                + " 都是自增/代理键，自增序列天然重合无法用值域区分，请确认是共享主键还是配错列");
                    } else {
                        Set<String> srcVals = sampleStringValues(jSrcRows, srcLinkCol, 100);
                        Set<String> tgtVals = sampleStringValues(jTgtRows, tgtJoinCol, 100);
                        if (!srcVals.isEmpty()) {
                            Set<String> inter = new LinkedHashSet<>(srcVals);
                            inter.retainAll(tgtVals);
                            double ratio = (double) inter.size() / srcVals.size();
                            // 采样值域重叠偏低（<50%）既可能是配错列，也可能是「顺序前100行」采样的假阴性：
                            // 时间序表按主键聚簇（如 96 点表每个实体连续 96 行），前 100 行只覆盖极少数实体，
                            // 与维度表前 100 行的交集会系统性偏低。故对 <50% 的情况统一做一次精确复核
                            // （源列随机 DISTINCT 采样 + 目标列全表 IN 命中）二次判定，消除顺序采样假阴性。
                            Double exactCoverage = null;
                            if (ratio < 0.5 && valueDomainResolver != null) {
                                try {
                                    exactCoverage = valueDomainResolver.computeCoverage(srcTable, srcLinkCol, tgtTable, tgtJoinCol);
                                } catch (Exception e) {
                                    log.warn("[RML] 值域匹配精确复核失败: {}.{} -> {}.{} error={}",
                                            srcTable, srcLinkCol, tgtTable, tgtJoinCol, e.getMessage());
                                }
                            }
                            if (ratio < 0.05) {
                                if (exactCoverage != null && exactCoverage < 0.05) {
                                    pairMismatchCount++;
                                    opZeroMatchSkipped++;
                                    emit(logSink, "warn", "[对象属性断链] " + srcClass + " → " + tgtClass
                                            + " 源列 " + srcLinkCol + " 与目标列 " + tgtJoinCol
                                            + " 值域匹配率仅 " + String.format("%.0f%%", ratio * 100)
                                            + "（精确覆盖率 " + String.format("%.0f%%", exactCoverage * 100)
                                            + "），两列大概率不是同一 ID 域，已跳过该关系，请回 Step2 把「目标匹配列」改为与源列同域的正确字段");
                                    reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", srcLinkCol, tgtJoinCol, "值域匹配率<5%");
                                    reportSkipCount++;
                                    continue;
                                }
                                // 精确复核通过（采样假阴性）或不可用：降级为警告，保留该关系
                                pairMismatchCount++;
                                String exactNote = exactCoverage != null
                                        ? "（精确覆盖率 " + String.format("%.0f%%", exactCoverage * 100) + "，采样为假阴性，保留该关系）"
                                        : "（无法精确复核，保留该关系，请到 Step2 确认）";
                                emit(logSink, "warn", "[join字段匹配率偏低] " + srcClass + " → " + tgtClass
                                        + " 源列 " + srcLinkCol + " 与目标列 " + tgtJoinCol
                                        + " 值域匹配率仅 " + String.format("%.0f%%", ratio * 100) + exactNote
                                        + "，可能是采样假阴性或字段配对有误，请到 Step2 确认");
                            } else if (ratio < 0.5) {
                                if (exactCoverage != null && exactCoverage >= 0.5) {
                                    // 精确复核确认高覆盖率 → 顺序采样假阴性（时间序表前100行未覆盖全量实体），字段配对正确，降级 info
                                    emit(logSink, "info", "[join字段不同名] " + srcClass + " → " + tgtClass
                                            + " 两列名不同（" + srcLinkCol + " vs " + tgtJoinCol
                                            + "）采样值域匹配率仅 " + String.format("%.0f%%", ratio * 100)
                                            + " 但精确覆盖率 " + String.format("%.0f%%", exactCoverage * 100)
                                            + "，判定为顺序采样假阴性，字段配对正确");
                                } else {
                                    pairMismatchCount++;
                                    String exactNote = exactCoverage != null
                                            ? "（精确覆盖率 " + String.format("%.0f%%", exactCoverage * 100) + "，仍偏低，疑似配错或数据不完整）"
                                            : "（无法精确复核）";
                                    emit(logSink, "warn", "[join字段匹配率偏低] " + srcClass + " → " + tgtClass
                                            + " 源列 " + srcLinkCol + " 与目标列 " + tgtJoinCol
                                            + " 值域匹配率 " + String.format("%.0f%%", ratio * 100) + exactNote
                                            + "，请到 Step2 确认字段配对是否正确");
                                }
                            } else {
                                emit(logSink, "info", "[join字段不同名] " + srcClass + " → " + tgtClass
                                        + " 两列名不同（" + srcLinkCol + " vs " + tgtJoinCol
                                        + "）但值域匹配率 " + String.format("%.0f%%", ratio * 100)
                                        + "，可能是有意的主外键关系，请到 Step2 确认");
                            }
                        }
                    }
                }

                // 2.5) 真 N:N 检测（与 Step2 的 _joinUnsafe 互为兜底）：源列与目标列都非唯一时，
                //      join 会退化成笛卡尔积（如 台区96点 × 用户96点 = 247 亿），直接跳过。
                //      仅两端都非唯一才跳过；源列唯一=合法 1:N、目标列唯一=合法 N:1，均保留。
                if (jSrcRows != null && !jSrcRows.isEmpty() && jTgtRows != null && !jTgtRows.isEmpty()
                        && !srcLinkCol.isEmpty() && !tgtJoinCol.isEmpty()) {
                    // 用类归属表（classTableMap 的 tableKey）查主键/唯一性：srcTable/tgtTable 在显式 join 分支是
                    // LLM 裸表名，对不上 tablePk 的 tableKey，直接查会导致主键短路失效 + resolver 走 O(N) 反查甚至跨 schema 歧义。
                    String srcTableKey = classTableMap.getOrDefault(srcClass, srcTable);
                    String tgtTableKey = classTableMap.getOrDefault(tgtClass, tgtTable);
                    boolean srcUnique = isColumnUnique(srcTableKey, srcLinkCol, tablePk, colUniqueCache, jSrcRows, columnUniqueResolver);
                    boolean tgtUnique = isColumnUnique(tgtTableKey, tgtJoinCol, tablePk, colUniqueCache, jTgtRows, columnUniqueResolver);
                    if (!srcUnique && !tgtUnique) {
                        pairMismatchCount++;
                        opUnsafeSkipped++;
                        emit(logSink, "warn", "[对象属性断链] " + srcClass + " → " + tgtClass
                                + " 源列 " + srcLinkCol + " 与目标列 " + tgtJoinCol
                                + " 都不唯一（多对多笛卡尔积），已跳过该关系，请回 Step2 改用目标表的唯一列/主键");
                        reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", srcLinkCol, tgtJoinCol, "多对多N:N笛卡尔积风险");
                        reportSkipCount++;
                        continue;
                    }
                }

                // 3) join 规模预警：RMLMapper 为内存笛卡尔积 join，大表相乘易 OOM / 极慢；
                //    SDM-RDFizer 走索引+并行 join，无单线程笛卡尔积 OOM 风险，仅提示组合规模偏大可能较慢。
                //    目标 join 列 == 目标表主键时（1:1 / N:1 外键→主键）走 rr:template 直连，不产生 join，无需预警。
                boolean joinColIsTargetPk = !joinSelfTable
                        && tgtJoinCol != null && tgtPk != null && !tgtPk.isEmpty()
                        && tgtJoinCol.equalsIgnoreCase(tgtPk);
                if (jSrcRows != null && jTgtRows != null && !joinColIsTargetPk) {
                    long srcCnt = tableCount(tableRowCounts, srcTable, jSrcRows.size());
                    long tgtCnt = tableCount(tableRowCounts, tgtTable, jTgtRows.size());
                    long product = srcCnt * tgtCnt;
                    if (product >= 100_000_000L) {
                        scaleWarnCount++;
                        boolean sdm = "sdm_rdfizer".equals(engine);
                        String scaleDesc = sdm
                                ? "两表 " + srcCnt + " × " + tgtCnt + " = " + product
                                        + " 组合规模大，SDM-RDFizer join 可能较慢，建议精简映射或减少大表之间的对象属性关联"
                                : "两表 " + srcCnt + " × " + tgtCnt + " = " + product
                                        + " 次内存比较，RMLMapper 单线程 join 可能 OOM 或极慢，建议精简映射或减少大表之间的对象属性关联";
                        emit(logSink, "warn", "[join规模预警] " + srcClass + " → " + tgtClass + " " + scaleDesc);
                    }
                }
            } else {
                // 0. 校验 link_col 是否存在于源表；不存在则用值匹配找出最可能的列
                Set<String> srcCols = new LinkedHashSet<>();
                List<Map<String, Object>> srcRowsRef = (srcTable != null && !srcTable.isEmpty() && allTableRows != null)
                        ? allTableRows.get(srcTable) : null;
                if (srcRowsRef != null && !srcRowsRef.isEmpty()) {
                    srcCols = new LinkedHashSet<>(srcRowsRef.get(0).keySet());
                    if (!srcCols.contains(linkCol)) {
                        opSrcColMissing++;
                        List<Map<String, Object>> tgtRowsRef = (tgtTable != null && !tgtTable.isEmpty() && allTableRows != null)
                                ? allTableRows.get(tgtTable) : null;
                        String bestSrcCol = null;
                        int bestSrcOverlap = 0;
                        for (String scol : srcCols) {
                            Set<String> svals = sampleStringValues(srcRowsRef, scol, 100);
                            if (svals.isEmpty()) {
                                continue;
                            }
                            Set<String> tgtColNames = (tgtRowsRef != null && !tgtRowsRef.isEmpty())
                                    ? tgtRowsRef.get(0).keySet() : Set.of();
                            for (String tcol : tgtColNames) {
                                Set<String> tvals = sampleStringValues(tgtRowsRef, tcol, 100);
                                Set<String> inter = new LinkedHashSet<>(svals);
                                inter.retainAll(tvals);
                                if (inter.size() > bestSrcOverlap) {
                                    bestSrcOverlap = inter.size();
                                    bestSrcCol = scol;
                                }
                            }
                        }
                        if (bestSrcCol != null && bestSrcOverlap > 0 && !srcRowsRef.isEmpty()) {
                            long srcTotal = tableCount(tableRowCounts, srcTable, srcRowsRef.size());
                            double ratio = (double) bestSrcOverlap / Math.max(srcTotal, 1);
                            if (ratio >= 0.3) {
                                srcLinkCol = bestSrcCol;
                                log.info("[RML] matchedColumn '{}' 在源表 '{}' 不存在，值匹配修正为 '{}' (重叠率 {})",
                                        linkCol, srcTable, bestSrcCol, String.format("%.0f%%", ratio * 100));
                            } else {
                                opSrcColUnreliable++;
                                log.warn("[RML] matchedColumn '{}' 在源表 '{}' 不存在，最佳值匹配列 '{}' 重叠率仅 {} (< 30%)，保持原列名。源表列: {}",
                                        linkCol, srcTable, bestSrcCol, String.format("%.0f%%", ratio * 100), sortedPreview(srcCols));
                            }
                        } else {
                            opSrcColUnreliable++;
                            log.warn("[RML] matchedColumn '{}' 在源表 '{}' 不存在，且值匹配也未找到合适列。源表列: {}",
                                    linkCol, srcTable, sortedPreview(srcCols));
                        }
                    }
                }

                // 确定 join 条件中目标表的列：精确 → 大小写不敏感 → 规范化 → 值重叠 → PK 回退
                tgtJoinCol = tgtPk;
                boolean joinColMatched = false;
                joinMatchMethod = "pk_fallback";
                List<Map<String, Object>> tgtRows = (tgtTable != null && !tgtTable.isEmpty() && allTableRows != null)
                        ? allTableRows.get(tgtTable) : null;
                if (tgtRows != null && !tgtRows.isEmpty()) {
                    Set<String> tgtCols = new LinkedHashSet<>(tgtRows.get(0).keySet());
                    List<String> candidateCols = new ArrayList<>();
                    candidateCols.add(srcLinkCol);
                    if (!srcLinkCol.equals(linkCol)) {
                        candidateCols.add(linkCol);
                    }
                    for (String cand : candidateCols) {
                        if (tgtCols.contains(cand)) {
                            tgtJoinCol = cand;
                            joinColMatched = true;
                            joinMatchMethod = cand.equals(srcLinkCol) ? "exact" : "exact(fallback_col)";
                            break;
                        }
                    }
                    if (!joinColMatched) {
                        Map<String, String> tgtColsLower = new LinkedHashMap<>();
                        for (String c : tgtCols) {
                            tgtColsLower.put(c.toLowerCase(), c);
                        }
                        for (String cand : candidateCols) {
                            if (tgtColsLower.containsKey(cand.toLowerCase())) {
                                tgtJoinCol = tgtColsLower.get(cand.toLowerCase());
                                joinColMatched = true;
                                joinMatchMethod = "case_insensitive";
                                break;
                            }
                        }
                    }
                    if (!joinColMatched) {
                        Map<String, String> normMap = new LinkedHashMap<>();
                        for (String c : tgtCols) {
                            normMap.put(normalize(c), c);
                        }
                        for (String cand : candidateCols) {
                            String normCand = normalize(cand);
                            if (normMap.containsKey(normCand)) {
                                tgtJoinCol = normMap.get(normCand);
                                joinColMatched = true;
                                joinMatchMethod = "normalized";
                                break;
                            }
                        }
                    }
                    if (!joinColMatched) {
                        List<Map<String, Object>> srcRows = (srcTable != null && !srcTable.isEmpty() && allTableRows != null)
                                ? allTableRows.get(srcTable) : null;
                        if (srcRows != null) {
                            Set<String> srcVals = sampleStringValues(srcRows, srcLinkCol, 100);
                            if (!srcVals.isEmpty()) {
                                String bestCol = null;
                                int bestOverlap = 0;
                                for (String col : tgtCols) {
                                    Set<String> tgtVals = sampleStringValues(tgtRows, col, 100);
                                    Set<String> inter = new LinkedHashSet<>(srcVals);
                                    inter.retainAll(tgtVals);
                                    if (inter.size() > bestOverlap) {
                                        bestOverlap = inter.size();
                                        bestCol = col;
                                    }
                                }
                                if (bestCol != null && bestOverlap > 0 && !srcVals.isEmpty()) {
                                    double overlapRatio = (double) bestOverlap / srcVals.size();
                                    if (overlapRatio >= 0.5) {
                                        tgtJoinCol = bestCol;
                                        joinColMatched = true;
                                        joinMatchMethod = "value_overlap(" + String.format("%.0f%%", overlapRatio * 100) + ")";
                                        log.info("[RML] 值匹配发现 join 列: '{}' -> '{}' (重叠率 {}, {}/{} 值)",
                                                srcLinkCol, bestCol, String.format("%.0f%%", overlapRatio * 100), bestOverlap, srcVals.size());
                                    }
                                }
                            }
                        }
                    }
                }
                if (!joinColMatched) {
                    opPkFallback++;
                    log.warn("[RML] 对象属性 join '{}' ({}→{}): 列 '{}' 在目标表 '{}' 中无法匹配任何列，回退到 PK '{}'",
                            objPropIri, srcClass, tgtClass, srcLinkCol, tgtTable, tgtPk);
                } else {
                    log.info("[RML] 对象属性 join (启发式): {}→{}, '{}' (源) = '{}' (目标) [匹配方式: {}]",
                            srcClass, tgtClass, srcLinkCol, tgtJoinCol, joinMatchMethod);
                }
            }

            // —— 用「类实际归属表」(classTableMap) 校验 join 两端列是否真实存在 ——
            // op 的显式表名(sourceTableName/targetTableName)可能与类归属表不一致（Step2 误配），
            // 此时生成的 rr:child/rr:parent 或 template 会引用不存在列，触发 SDM-RDFizer "attribute missing" 刷屏。
            // 两端列任一缺失即跳过该关系并集中告警（留给用户回 Step2 修正），不产出坏 RML。
            String srcClassTable = classTableMap.getOrDefault(srcClass, srcTable);
            String tgtClassTable = classTableMap.getOrDefault(tgtClass, tgtTable);
            boolean srcColOk = true;
            boolean tgtColOk = true;
            if (allTableRows != null) {
                List<Map<String, Object>> scRows = allTableRows.get(srcClassTable);
                if (scRows != null && !scRows.isEmpty() && scRows.get(0) != null && !scRows.get(0).containsKey(srcLinkCol)) {
                    srcColOk = false;
                }
                List<Map<String, Object>> tcRows = allTableRows.get(tgtClassTable);
                if (tcRows != null && !tcRows.isEmpty() && tcRows.get(0) != null && !tcRows.get(0).containsKey(tgtJoinCol)) {
                    tgtColOk = false;
                }
            }
            if (!srcColOk || !tgtColOk) {
                opColNotInClassTable++;
                emit(logSink, "warn", "[对象属性断链] " + srcClass + " → " + tgtClass
                        + ": 源列 '" + srcLinkCol + "'（源类归属表 " + srcClassTable + "）或目标列 '" + tgtJoinCol
                        + "'（目标类归属表 " + tgtClassTable + "）不存在，已跳过该关系，请回 Step2 修正映射");
                reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", srcLinkCol, tgtJoinCol, "列不在类归属表");
                reportSkipCount++;
                continue;
            }

            opProcessed++;

            String srcMapId = classMapId.get(srcClass);
            String tgtMapId = classMapId.get(tgtClass);
            String tgtIriShort = labelToIriShort.getOrDefault(tgtClass, tgtClass).replace(" ", "");
            String tgtResolvedIriShort = resolveIriShort(tgtClass, labelToIriShort, classToBaseIriShort);
            String tgtClassIri = baseUri + tgtIriShort;
            String tgtIdCol = effectiveIdColumn(tgtClassTable, tgtPk, allTableRows);
            boolean sameTable = !srcClassTable.isEmpty() && !tgtClassTable.isEmpty() && srcClassTable.equals(tgtClassTable);

            // 为目标类补全 TriplesMap body（如果尚未定义）
            boolean tgtHasData = tgtTable != null && tablesWithData.contains(tgtTable);

            // 模板直连优化：目标 join 列 == 目标类 ID 列（1:1 或 N:1 外键→主键）时，目标实例 IRI 是源行
            // join 列值的确定性函数，可直接用 rr:template 构造对象 IRI，省掉 rr:joinCondition。
            // 否则大表 × 大表会让 SDM-RDFizer 退化成笛卡尔积 join 拖死引擎（如 438 万 × 438 万，3600s 超时）。
            // 注意：
            //  1) 目标类主表若被「跨表关联键」mainKeyColumn 覆盖主语键，其 subject 模板用的不是主键而是覆盖列，
            //     此时 tgtJoinCol==主键 的模板直连会指向错误 IRI，须回退 join（join 引用真实行，天然正确）。
            //  2) 目标实例真实主语键取「目标类主表」(tgtClassTable) 的主键，而非显式 tgtTable 的主键（两者在
            //     Step2 误配表时可能不一致），与数据属性段的 subject 模板保持一致，避免直连指向错误 IRI。
            String tgtSubjectIdCol = effectiveIdColumn(tgtClassTable, tablePk.get(tgtClassTable), allTableRows);
            boolean templateDirectCandidate = tgtHasData && !sameTable
                    && !mainKeyColsMap.containsKey(tgtClass)
                    && tgtJoinCol != null && tgtSubjectIdCol != null
                    && tgtJoinCol.equalsIgnoreCase(tgtSubjectIdCol)
                    && srcLinkCol != null && !srcLinkCol.isEmpty();
            // 模板直连的隐含前提是「目标 ID 列在目标表数据里真实唯一」。但声明的主键（含手工 PK override）
            // 可能并不唯一——如把外键 yhbh 误配成地址表主键，直连会把同一 ID 的多行塌缩成同一 IRI、静默丢数据。
            // isColumnUnique 对声明主键有短路（直接判唯一），此处绕过它、直接用 DB 精确唯一性复核
            // （COUNT(DISTINCT)=COUNT(*)）；非唯一则回退 join（1:N 走 hash join 每行一条三元组），唯一/未知维持原行为。
            boolean tgtSubjectIdNotUnique = templateDirectCandidate
                    && columnUniqueResolver != null
                    && Boolean.FALSE.equals(columnUniqueResolver.apply(tgtClassTable, tgtSubjectIdCol));
            boolean templateDirect = templateDirectCandidate && !tgtSubjectIdNotUnique;
            if (tgtSubjectIdNotUnique) {
                emit(logSink, "warn", "[对象属性join回退] " + srcClass + " → " + tgtClass
                        + ": 目标 ID 列 " + tgtClassTable + "." + tgtSubjectIdCol
                        + " 声明为主键但数据中不唯一，模板直连会塌缩多行，已回退 join（请到 Step2 复核主键/目标匹配列）");
            }

            if (!definedMaps.contains(tgtMapId) && tgtHasData) {
                lines.add("<#" + tgtMapId + ">");
                lines.add("  rml:logicalSource [");
                lines.add(!tgtTable.isEmpty()
                        ? "    rml:source \"" + tgtTable + ".csv\";"
                        : "    rml:source \"" + tgtClass + ".csv\";");
                lines.add("    rml:referenceFormulation ql:CSV");
                lines.add("  ];");
                lines.add("  rr:subjectMap [");
                lines.add("    rr:template \"" + baseUri + tgtResolvedIriShort + "_{" + tgtIdCol + "}\";");
                lines.add("    rr:class <" + tgtClassIri + ">;");
                lines.add("    rr:class <http://www.w3.org/2002/07/owl#NamedIndividual>");
                lines.add("  ];");
                String tgtLabelCol = null;
                for (Map<String, Object> tgtDp : classDpMap.getOrDefault(tgtClass, List.of())) {
                    String col = str(tgtDp.get("column"));
                    String propLabel = str(tgtDp.get("propertyLabel"));
                    if (!col.isEmpty() && propLabel.toLowerCase().endsWith("name")) {
                        tgtLabelCol = col;
                        break;
                    }
                }
                if (tgtLabelCol != null) {
                    lines.add("  rr:predicateObjectMap [");
                    lines.add("    rr:predicate <http://www.w3.org/2000/01/rdf-schema#label>;");
                    lines.add("    rr:objectMap [ rml:reference \"" + tgtLabelCol + "\" ]");
                    lines.add("  ];");
                }
                lines.add(".");
                lines.add("");
                definedMaps.add(tgtMapId);
            }

            if (templateDirect) {
                // 模板直连：目标实例 IRI = baseUri_tgtIriShort_{srcLinkCol}，与目标 subjectMap 模板一致，
                // 从源行直接取 join 列值构造对象 IRI，无需 rr:parentTriplesMap + rr:joinCondition。
                lines.add("<#" + srcMapId + ">");
                lines.add("  rr:predicateObjectMap [");
                lines.add("    rr:predicate <" + objPropIri + ">;");
                lines.add("    rr:objectMap [");
                lines.add("      rr:template \"" + baseUri + tgtResolvedIriShort + "_{" + srcLinkCol + "}\"");
                lines.add("    ]");
                lines.add("  ].");
                lines.add("");
                opTemplateDirect++;
                log.info("[RML] 对象属性 '{}' ({}→{}): 目标 join 列 {} 即目标类 ID 列，改用 rr:template 直连 {}_{{{}}}，避免大表 join",
                        objPropIri, srcClass, tgtClass, tgtJoinCol, tgtResolvedIriShort, srcLinkCol);
                emit(logSink, "info", "[对象属性join(模板直连)] " + srcClass + " → " + tgtClass
                        + ": " + tgtJoinCol + " 即目标类 ID 列，对象 IRI 直接用源列 " + srcLinkCol
                        + " 模板构造（免大表 join）");
                reportOp(reportOps, srcClass, tgtClass, objPropIri, "模板直连", srcLinkCol, tgtJoinCol,
                        tgtJoinCol + " 即目标类 ID 列，免大表 join");
            } else if (sameTable) {
                boolean linkIsFk = !srcLinkCol.equalsIgnoreCase(tgtIdCol);
                // 目标 ID 列是注入的代理键（无主键 _row_id / 复合主键 _pk_id）时，同表模板直连不可用：
                // 模板用源外键列值（如 sjdzbs=上级地址编码）构造对象 IRI，而主语 IRI 用代理键（行号）构造，
                // 两值域不同 → 父子链接全部悬空。此时改走情形 B 的同表 join（用真实 join 列如 dzbs 建 hash map 反查），
                // 才能把「上级地址编码 → 父行」正确解析到父实例。
                boolean surrogateIdCol = "_row_id".equals(tgtIdCol) || CompositeKeyUtil.SURROGATE_COL.equals(tgtIdCol);
                if (linkIsFk && !surrogateIdCol) {
                    // 情形 A：正向 N:1，同行模板取外键列
                    lines.add("<#" + srcMapId + ">");
                    lines.add("  rr:predicateObjectMap [");
                    lines.add("    rr:predicate <" + objPropIri + ">;");
                    lines.add("    rr:objectMap [");
                    lines.add("      rr:template \"" + baseUri + tgtResolvedIriShort + "_{" + srcLinkCol + "}\"");
                    lines.add("    ]");
                    lines.add("  ].");
                    lines.add("");
                    log.info("[RML] 同表对象属性 ({} → {}): 使用外键列 {} 构造 {}_{{{}}}",
                            srcClass, tgtClass, srcLinkCol, tgtResolvedIriShort, srcLinkCol);
                    reportOp(reportOps, srcClass, tgtClass, objPropIri, "同表模板", srcLinkCol, tgtIdCol, "同表外键列构造对象 IRI");
                } else if (hasExplicitJoin && !tgtJoinCol.equalsIgnoreCase(tgtIdCol)) {
                    // 情形 B：同表 join（反向 1:N 用显式子表外键列；代理键自引用的正向 N:1 也从情形 A 回退到这里）
                    String effectiveParentMapId = tgtMapId;
                    if (srcMapId.equals(tgtMapId)) {
                        // 建议项 2: 自引用时生成别名 TriplesMap，消除引擎自身 join 风险
                        String aliasMapId = tgtMapId + "_parent";
                        if (!definedMaps.contains(aliasMapId)) {
                            lines.add("<#" + aliasMapId + ">");
                            lines.add("  rml:logicalSource [");
                            lines.add(!tgtTable.isEmpty()
                                    ? "    rml:source \"" + tgtTable + ".csv\";"
                                    : "    rml:source \"" + tgtClass + ".csv\";");
                            lines.add("    rml:referenceFormulation ql:CSV");
                            lines.add("  ];");
                            lines.add("  rr:subjectMap [");
                            lines.add("    rr:template \"" + baseUri + tgtResolvedIriShort + "_{" + tgtIdCol + "}\";");
                            lines.add("    rr:class <" + tgtClassIri + ">;");
                            lines.add("    rr:class <http://www.w3.org/2002/07/owl#NamedIndividual>");
                            lines.add("  ].");
                            lines.add("");
                            definedMaps.add(aliasMapId);
                        }
                        effectiveParentMapId = aliasMapId;
                    }
                    lines.add("<#" + srcMapId + ">");
                    lines.add("  rr:predicateObjectMap [");
                    lines.add("    rr:predicate <" + objPropIri + ">;");
                    lines.add("    rr:objectMap [");
                    lines.add("      rr:parentTriplesMap <#" + effectiveParentMapId + ">;");
                    lines.add("      rr:joinCondition [");
                    lines.add("        rr:child \"" + srcLinkCol + "\";");
                    lines.add("        rr:parent \"" + tgtJoinCol + "\"");
                    lines.add("      ]");
                    lines.add("    ]");
                    lines.add("  ].");
                    lines.add("");
                    log.info("[RML] 同表对象属性join ({} → {}): {}.{} = {}.{}",
                            srcClass, tgtClass, srcTable, srcLinkCol, tgtTable, tgtJoinCol);
                    reportOp(reportOps, srcClass, tgtClass, objPropIri, "同表join", srcLinkCol, tgtJoinCol,
                            srcTable + "." + srcLinkCol + " = " + tgtTable + "." + tgtJoinCol);
                } else {
                    // 情形 C：缺配置不可判定，跳过并警告
                    pairMismatchCount++;
                    emit(logSink, "warn", "[同表对象属性无法判定方向] " + srcClass + " → " + tgtClass
                            + " (" + objPropIri + ")：匹配列 " + srcLinkCol + " 是目标表主键且未显式配置目标匹配列，"
                            + "已跳过以避免生成自环；若是父子层级关系，请到 Step2 把「目标匹配列」配置为子表外键列（如 PARENT）");
                    reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", srcLinkCol, tgtJoinCol, "同表方向不可判定");
                    reportSkipCount++;
                }
            } else if (!definedMaps.contains(tgtMapId)) {
                if (definedMaps.contains(srcMapId) && !srcLinkCol.isEmpty()) {
                    boolean srcHasCol = true;
                    List<Map<String, Object>> srcRows = (srcTable != null && !srcTable.isEmpty() && allTableRows != null)
                            ? allTableRows.get(srcTable) : null;
                    if (srcRows != null && !srcRows.isEmpty() && !srcRows.get(0).containsKey(srcLinkCol)) {
                        srcHasCol = false;
                        log.warn("[RML] 对象属性 '{}' ({}→{}): 目标 TriplesMap 无 LogicalSource，且源表 '{}' 中无列 '{}'，无法使用 template 兜底，跳过",
                                objPropIri, srcClass, tgtClass, srcTable, srcLinkCol);
                    }
                    if (srcHasCol) {
                        lines.add("<#" + srcMapId + ">");
                        lines.add("  rr:predicateObjectMap [");
                        lines.add("    rr:predicate <" + objPropIri + ">;");
                        lines.add("    rr:objectMap [");
                        lines.add("      rr:template \"" + baseUri + tgtResolvedIriShort + "_{" + srcLinkCol + "}\"");
                        lines.add("    ]");
                        lines.add("  ].");
                        lines.add("");
                        opTemplateFallback++;
                        log.info("[RML] 对象属性 '{}' ({}→{}): 目标 TriplesMap 无 LogicalSource，使用 rr:template 从源列 '{}' 构造目标 IRI {}_{{{}}}",
                                objPropIri, srcClass, tgtClass, srcLinkCol, tgtResolvedIriShort, srcLinkCol);
                        reportOp(reportOps, srcClass, tgtClass, objPropIri, "模板兜底", srcLinkCol, tgtJoinCol, "目标无 LogicalSource，模板构造对象 IRI");
                    } else {
                        opNoTargetBody++;
                        reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", srcLinkCol, tgtJoinCol, "目标无 LogicalSource 且源表缺列");
                        reportSkipCount++;
                    }
                } else {
                    opNoTargetBody++;
                    log.warn("[RML] 对象属性 '{}' ({}→{}): 目标 TriplesMap {} 无 LogicalSource，且源 TriplesMap 不可用，跳过",
                            objPropIri, srcClass, tgtClass, tgtMapId);
                    reportOp(reportOps, srcClass, tgtClass, objPropIri, "跳过", srcLinkCol, tgtJoinCol, "目标无 LogicalSource");
                    reportSkipCount++;
                }
            } else {
                lines.add("<#" + srcMapId + ">");
                lines.add("  rr:predicateObjectMap [");
                lines.add("    rr:predicate <" + objPropIri + ">;");
                lines.add("    rr:objectMap [");
                lines.add("      rr:parentTriplesMap <#" + tgtMapId + ">;");
                lines.add("      rr:joinCondition [");
                lines.add("        rr:child \"" + srcLinkCol + "\";");
                lines.add("        rr:parent \"" + tgtJoinCol + "\"");
                lines.add("      ]");
                lines.add("    ]");
                lines.add("  ].");
                lines.add("");
                reportOp(reportOps, srcClass, tgtClass, objPropIri, "join", srcLinkCol, tgtJoinCol,
                        srcClassTable + "." + srcLinkCol + " = " + tgtClassTable + "." + tgtJoinCol);
            }
        }

        if (!opMappings.isEmpty()) {
            log.info("[RML] 对象属性映射汇总: 总数={}, 已处理={}, 跳过(字段缺失)={}, matchedColumn在源表不存在需修正={}, "
                            + "显式双端join={}, template直连(join列=目标ID列)={}, template兜底(目标无LogicalSource)={}, 跳过(目标无LogicalSource且无法兜底)={}, "
                            + "源列值匹配不可靠={}, PK回退={}, 跳过(列不在类归属表)={}, 跳过(值域匹配率0%)={}, 跳过(目标列非唯一/N:N)={}, 跳过(复合键列数不匹配)={}",
                    opMappings.size(), opProcessed, opSkipped, opSrcColMissing,
                    opExplicitJoin, opTemplateDirect, opTemplateFallback, opNoTargetBody,
                    opSrcColUnreliable, opPkFallback, opColNotInClassTable, opZeroMatchSkipped, opUnsafeSkipped, opCompositeMismatch);
            if (pairMismatchCount > 0) {
                emit(logSink, "warn", "[对象属性join汇总] 共 " + opMappings.size() + " 条对象属性关系，其中 "
                        + pairMismatchCount + " 条 join 字段疑似配对错误"
                        + (opZeroMatchSkipped > 0 ? "（" + opZeroMatchSkipped + " 条值域匹配率 0% 已自动跳过）" : "")
                        + (opUnsafeSkipped > 0 ? "（" + opUnsafeSkipped + " 条多对多/N:N 已自动跳过）" : "")
                        + "，请回到 Step2 检查对应关系的「目标匹配列」是否与源列属于同一 ID 域");
            }
            if (scaleWarnCount > 0) {
                emit(logSink, "warn", "[join规模汇总] 共 " + scaleWarnCount
                        + " 条对象属性 join 两表组合规模偏大（仅提示可能较慢，非配对错误），建议精简映射或减少大表之间的对象属性关联");
            }
            if (pairMismatchCount == 0 && scaleWarnCount == 0) {
                emit(logSink, "info", "[对象属性join汇总] 共 " + opMappings.size() + " 条对象属性关系，join 字段配对未见明显异常");
            }
        }

        if (report != null) {
            report.put("engine", engine);
            report.put("baseUri", baseUri);
            report.put("classCount", classTableMap.size());
            List<Map<String, Object>> classes = new ArrayList<>();
            for (Map.Entry<String, String> e : classTableMap.entrySet()) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("class", e.getKey());
                c.put("table", e.getValue());
                classes.add(c);
            }
            report.put("classes", classes);
            report.put("dataPropertyCount", dpMappings.size());
            report.put("objectPropertyCount", opMappings.size());
            report.put("objectProperties", reportOps != null ? reportOps : List.of());
            report.put("skippedCount", reportSkipCount);
        }

        return String.join("\n", lines);
    }

    private static String normalize(String name) {
        return name.replace("_", "").replace(" ", "").replace("-", "").toLowerCase();
    }

    /** 判定 join 列是否唯一（N:N 检测用），按优先级：① 命中表主键 → 定义上唯一；② 有 DB 精确唯一性回调 →
     *  用精确结果（COUNT(DISTINCT)=COUNT(*)）；③ 回调不可用 → 回退 100 行抽样。返回 TRUE=唯一 / FALSE=非唯一。 */
    private static boolean isColumnUnique(String table, String col, Map<String, String> tablePk,
            Map<String, Boolean> sampleCache, List<Map<String, Object>> sampleRows,
            BiFunction<String, String, Boolean> columnUniqueResolver) {
        if (col == null || col.isEmpty()) {
            return true; // 无列名，按唯一放行，避免误跳过
        }
        // ① 主键短路：单列主键（或复合主键代理列 _pk_id）定义上唯一。复合主键的单个组成列不在此列，仍走精确校验。
        if (table != null && tablePk != null) {
            String pk = tablePk.get(table);
            if (pk != null && pk.equalsIgnoreCase(col)) {
                return true;
            }
        }
        // ② DB 精确唯一性（调用方注入，结果已在解析器内部缓存）
        if (table != null && columnUniqueResolver != null) {
            Boolean exact = columnUniqueResolver.apply(table, col);
            if (exact != null) {
                return exact;
            }
        }
        // ③ 回退抽样
        return columnUniqueInRows(sampleCache, table + "." + col, sampleRows, col);
    }

    /** 判断某表某列在已加载的全量数据中是否唯一（遇到第一个重复即判非唯一提前返回；唯一列需全扫描）。 */
    private static boolean columnUniqueInRows(Map<String, Boolean> cache, String cacheKey,
            List<Map<String, Object>> rows, String col) {
        Boolean cached = cache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        Set<String> seen = new HashSet<>();
        boolean unique = true;
        if (rows != null) {
            for (Map<String, Object> r : rows) {
                Object v = r.get(col);
                String s = (v == null) ? "" : String.valueOf(v);
                if (!seen.add(s)) {
                    unique = false;
                    break;
                }
            }
        }
        cache.put(cacheKey, unique);
        return unique;
    }

    /** 同时写入后端日志与外部 logSink（Step3 界面回传）。 */
    private static void emit(BiConsumer<String, String> logSink, String level, String msg) {
        if ("warn".equals(level)) {
            log.warn("[RML] {}", msg);
        } else {
            log.info("[RML] {}", msg);
        }
        if (logSink != null) {
            logSink.accept(level, msg);
        }
    }

    /** 记录一条对象属性映射结果到报告收集器（ops 为 null 时跳过）。 */
    private static void reportOp(List<Map<String, Object>> ops, String src, String tgt, String iri,
            String method, String srcCol, String tgtCol, String note) {
        if (ops == null) return;
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("src", src);
        e.put("tgt", tgt);
        e.put("iri", iri);
        e.put("method", method);
        e.put("srcCol", srcCol == null ? "" : srcCol);
        e.put("tgtCol", tgtCol == null ? "" : tgtCol);
        e.put("note", note == null ? "" : note);
        ops.add(e);
    }

    /** 把结构化映射报告渲染成 Markdown（供 Step3 界面切换查看与下载）。 */
    public static String renderReportMarkdown(Map<String, Object> report) {
        if (report == null) return "";
        StringBuilder md = new StringBuilder();
        md.append("# RML 映射报告\n\n");
        String engine = str(report.get("engine"));
        md.append("- 生成引擎：").append("sdm_rdfizer".equals(engine) ? "SDM-RDFizer"
                : "rmlmapper".equals(engine) ? "RMLMapper" : (engine.isEmpty() ? "—" : engine)).append("\n");
        md.append("- Base URI：`").append(str(report.get("baseUri"))).append("`\n");
        md.append("- 本体类数：").append(report.getOrDefault("classCount", 0)).append("\n");
        md.append("- 数据属性数：").append(report.getOrDefault("dataPropertyCount", 0)).append("\n");
        md.append("- 对象属性数：").append(report.getOrDefault("objectPropertyCount", 0)).append("\n");
        md.append("- 跳过关系：").append(report.getOrDefault("skippedCount", 0)).append("\n\n");

        Object classesObj = report.get("classes");
        if (classesObj instanceof List && !((List<?>) classesObj).isEmpty()) {
            md.append("## 类 → 表映射\n\n");
            md.append("| 本体类 | 数据表 |\n| --- | --- |\n");
            for (Object o : (List<?>) classesObj) {
                if (o instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) o;
                    md.append("| ").append(escapeMd(str(m.get("class"))))
                            .append(" | ").append(escapeMd(str(m.get("table")))).append(" |\n");
                }
            }
            md.append("\n");
        }

        Object opsObj = report.get("objectProperties");
        if (opsObj instanceof List && !((List<?>) opsObj).isEmpty()) {
            md.append("## 对象属性 join 明细\n\n");
            md.append("| 关系 | 落点方法 | join 列 | 说明 |\n| --- | --- | --- | --- |\n");
            for (Object o : (List<?>) opsObj) {
                if (o instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) o;
                    String rel = str(m.get("src")) + " → " + str(m.get("tgt"));
                    String cols = str(m.get("srcCol")) + " = " + str(m.get("tgtCol"));
                    md.append("| ").append(escapeMd(rel))
                            .append(" | ").append(escapeMd(str(m.get("method"))))
                            .append(" | ").append(escapeMd(cols))
                            .append(" | ").append(escapeMd(str(m.get("note")))).append(" |\n");
                }
            }
            md.append("\n");
        }
        return md.toString();
    }

    /** 转义 Markdown 表格单元格里的竖线/换行，避免破坏表格结构。 */
    private static String escapeMd(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    /** 主键列若真实存在于表数据则返回之，否则回退 _row_id（exportDataToCsv 在无有效主键时注入 _row_id 列，二者保持一致）。 */
    private static String effectiveIdColumn(String tableName, String pkCol, Map<String, List<Map<String, Object>>> allTableRows) {
        if (pkCol != null && !pkCol.isEmpty() && allTableRows != null) {
            List<Map<String, Object>> rows = allTableRows.get(tableName);
            if (rows != null && !rows.isEmpty() && rows.get(0) != null && rows.get(0).containsKey(pkCol)) {
                return pkCol;
            }
        }
        return "_row_id";
    }

    private static Set<String> sampleStringValues(List<Map<String, Object>> rows, String col, int limit) {
        Set<String> vals = new LinkedHashSet<>();
        int n = 0;
        for (Map<String, Object> r : rows) {
            if (n >= limit) {
                break;
            }
            Object v = r.get(col);
            if (v != null) {
                vals.add(String.valueOf(v));
            }
            n++;
        }
        return vals;
    }

    /** 判断列名是否为「id 型代理键」（纯代理键名、不含业务前缀），用于值域高重合时识别
     *  自增/代理键天然重合的假阳性：两个自增序列都从 1 递增，值域重合无法证明两列同域。 */
    private static boolean isIdLikeKey(String col) {
        if (col == null) return false;
        String c = col.trim().toLowerCase();
        return c.equals("id") || c.equals("_id") || c.equals("rid") || c.equals("_rid")
                || c.equals("oid") || c.equals("_oid") || c.equals("rowid") || c.equals("row_id")
                || c.equals("auto_id") || c.equals("autoid") || c.equals("seq_id") || c.equals("seqid")
                || c.equals("pk_id") || c.equals("pkid");
    }

    /** 判断某表某列是否为自增/代理键：JDBC IS_AUTOINCREMENT 精确（回调）优先，列名白名单兜底。
     *  自增序列天然重合，值域重合无法证明两列同域，故值域检测对自增键需特殊处理（跳过覆盖率判断）。 */
    private static boolean isSurrogateKey(String table, String col, BiFunction<String, String, Boolean> isSurrogateKeyResolver) {
        if (isSurrogateKeyResolver != null) {
            Boolean exact = isSurrogateKeyResolver.apply(table, col);
            if (exact != null) {
                return exact;
            }
        }
        return isIdLikeKey(col);
    }

    /** 取表行数：优先用 tableRowCounts 里的精确计数，否则回退到抽样行数（兼容未传计数的旧调用方）。 */
    private static long tableCount(Map<String, Long> tableRowCounts, String table, long fallback) {
        if (tableRowCounts != null && table != null && tableRowCounts.containsKey(table)) {
            Long c = tableRowCounts.get(table);
            if (c != null) {
                return c;
            }
        }
        return fallback;
    }

    private static String sortedPreview(Set<String> cols) {
        List<String> sorted = new ArrayList<>(cols);
        java.util.Collections.sort(sorted);
        List<String> head = sorted.subList(0, Math.min(15, sorted.size()));
        return head.toString();
    }

    /**
     * 单表 CSV 流式写入器：逐行写盘、不把整表拼进 StringBuilder，内存占用 ≈ 单行。
     * 供大表边读边写场景复用（方案1）；与 {@link #exportDataToCsv} 共用同一套 sanitize/_row_id 序列化逻辑。
     */
    public static final class TableCsvSink implements AutoCloseable {
        private final java.io.BufferedWriter writer;
        private final List<String> columns;
        private final int rowIdIdx;
        private final List<String> compositePkCols;
        private final int surrogateIdx;
        private final java.util.concurrent.atomic.AtomicInteger sanitizedCount;
        /** 列（小写）→ 目标 XSD 类型。CSV 导出前按类型规范化词法（日期/布尔/数值/hex），
         *  保证 RML 引擎路径与直接执行器落库字面量一致。 */
        private final Map<String, String> columnDatatypes;
        private int rowIdx = 0;

        /**
         * @param firstRowColumns 首行数据的列名（决定 CSV 表头及列顺序）
         * @param pkCol           表主键列（可能为 null/空）；不存在于数据列时注入 _row_id
         * @param sanitizedCount  跨表共享的 sanitize 命中计数器（可传 null，内部自建）
         */
        public TableCsvSink(Path csvPath, List<String> firstRowColumns, String pkCol,
                java.util.concurrent.atomic.AtomicInteger sanitizedCount) throws IOException {
            this(csvPath, firstRowColumns, pkCol, List.of(), sanitizedCount);
        }

        /**
         * @param compositePkCols 复合主键列（有序，&gt;1 列才生效）。非空时逐行计算确定性代理列
         *                        {@code _pk_id}（见 {@link CompositeKeyUtil}），并以它作为身份列，
         *                        不注入 {@code _row_id}。
         */
        public TableCsvSink(Path csvPath, List<String> firstRowColumns, String pkCol,
                List<String> compositePkCols, java.util.concurrent.atomic.AtomicInteger sanitizedCount) throws IOException {
            this(csvPath, firstRowColumns, pkCol, compositePkCols, sanitizedCount, Map.of());
        }

        /**
         * @param columnDatatypes 列名（大小写不敏感）→ 目标 XSD 类型（如 {@code xsd:dateTime}）。
         *                        写 CSV 前按类型规范化词法，使 RML 引擎路径与直接执行器一致。
         */
        public TableCsvSink(Path csvPath, List<String> firstRowColumns, String pkCol,
                List<String> compositePkCols, java.util.concurrent.atomic.AtomicInteger sanitizedCount,
                Map<String, String> columnDatatypes) throws IOException {
            this.sanitizedCount = sanitizedCount != null ? sanitizedCount : new java.util.concurrent.atomic.AtomicInteger();
            this.compositePkCols = (compositePkCols == null || compositePkCols.isEmpty())
                    ? List.of() : new ArrayList<>(compositePkCols);
            Map<String, String> dtLower = new java.util.HashMap<>();
            if (columnDatatypes != null) {
                for (Map.Entry<String, String> e : columnDatatypes.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null && !e.getValue().isEmpty()) {
                        dtLower.put(e.getKey().toLowerCase(), e.getValue());
                    }
                }
            }
            this.columnDatatypes = dtLower;
            List<String> cols = new ArrayList<>(firstRowColumns);
            boolean composite = !this.compositePkCols.isEmpty();
            // 复合主键：_pk_id 是计算列，由 writeRow 逐行注入；表头需包含它。
            if (composite && !cols.contains(CompositeKeyUtil.SURROGATE_COL)) {
                cols.add(CompositeKeyUtil.SURROGATE_COL);
            }
            // 主键列必须真实存在于表数据中才算有效；否则视为无主键，注入 _row_id 列，
            // 与 generateRmlRules 中 effectiveIdColumn 的回退保持一致，避免 subject template 引用缺失列。
            boolean hasPk = composite || (pkCol != null && !pkCol.isEmpty() && cols.contains(pkCol));
            if (!hasPk && !cols.contains("_row_id")) {
                List<String> withRowId = new ArrayList<>();
                withRowId.add("_row_id");
                withRowId.addAll(cols);
                cols = withRowId;
            }
            this.columns = cols;
            this.rowIdIdx = hasPk ? -1 : cols.indexOf("_row_id");
            this.surrogateIdx = composite ? cols.indexOf(CompositeKeyUtil.SURROGATE_COL) : -1;
            this.writer = Files.newBufferedWriter(csvPath, StandardCharsets.UTF_8);
            this.writer.write(csvRow(this.columns));
        }

        /** 写入一行数据。 */
        public void writeRow(Map<String, Object> row) throws IOException {
            // 复合主键：计算确定性代理列并回写到行对象，内存侧（抽样/实例 IRI 生成/rdf:List 主语）与 CSV 保持一致。
            String surrogate = null;
            if (!compositePkCols.isEmpty()) {
                surrogate = CompositeKeyUtil.encodeRow(row, compositePkCols);
                row.put(CompositeKeyUtil.SURROGATE_COL, surrogate);
            }
            // 无主键时把 _row_id 回写到行对象：内存侧（rdf:List 主语生成、抽样）需拿到与 CSV 一致的 1-based 行号，
            // 否则 generateRdfListTriples 对无主键表读不到 _row_id，主语会塌缩成同一个 "_N"。CSV 与内存共用本计数器。
            if (rowIdIdx >= 0) {
                row.put("_row_id", String.valueOf(rowIdx + 1));
            }
            List<String> values = new ArrayList<>(columns.size());
            for (String col : columns) {
                Object v = row.get(col);
                String text;
                if (v == null) {
                    text = "";
                } else if (v instanceof Integer || v instanceof Long || v instanceof Double || v instanceof Float
                        || v instanceof Short || v instanceof Byte || v instanceof java.math.BigInteger) {
                    text = String.valueOf(v);
                } else if (v instanceof java.math.BigDecimal bd) {
                    // BigDecimal.toString() 可能是科学计数法（1E+3），不是合法 xsd:decimal 词法
                    text = bd.toPlainString();
                } else {
                    // 去掉前后空白（含全角空格/不换行空格），否则作为 rr:template 主语/对象 IRI 组成部分时会产生非法 IRI 字符。
                    String raw = RmlEngineUtils.stripIriValue(String.valueOf(v));
                    String sanitized = RmlEngineUtils.sanitizeRmlLiteral(raw);
                    if (!sanitized.equals(raw)) {
                        sanitizedCount.incrementAndGet();
                    }
                    // 分钟精度时间戳补秒，避免 xsd:dateTime 字面量非法（Jena Datatype format exception）
                    text = RmlEngineUtils.normalizeDateTimeLiteral(sanitized);
                    // 该列有目标类型时按类型规范化（布尔/数值/日期/hex），与直接执行器口径一致
                    String datatype = columnDatatypes.get(col.toLowerCase());
                    if (datatype != null) {
                        text = RmlEngineUtils.normalizeTypedLexical(text, datatype);
                    }
                }
                values.add(text);
            }
            if (rowIdIdx >= 0) {
                values.set(rowIdIdx, String.valueOf(rowIdx + 1));
            }
            if (surrogateIdx >= 0) {
                // 代理键写原始值，不经 sanitize/datetime 规范化，保证确定性。
                values.set(surrogateIdx, surrogate);
            }
            writer.write(csvRow(values));
            rowIdx++;
        }

        @Override
        public void close() throws IOException {
            writer.close();
        }
    }

    /**
     * 导出数据库表数据为 CSV（对应 {@code _export_data_to_csv}）。
     */
    public static CsvExportResult exportDataToCsv(
            Map<String, List<Map<String, Object>>> allTableRows,
            String outputDir,
            Map<String, String> tablePk) {

        Map<String, String> csvPaths = new LinkedHashMap<>();
        java.util.concurrent.atomic.AtomicInteger sanitizedCount = new java.util.concurrent.atomic.AtomicInteger();
        for (Map.Entry<String, List<Map<String, Object>>> entry : allTableRows.entrySet()) {
            String tableName = entry.getKey();
            List<Map<String, Object>> rows = entry.getValue();
            if (rows == null || rows.isEmpty()) {
                continue;
            }
            Path csvPath = Paths.get(outputDir, tableName + ".csv");
            // 流式写 CSV：逐行写入 BufferedWriter，而非把整表 CSV 拼进单个 StringBuilder 再 toString()。
            // 大表下旧做法会产生「整表大小的 StringBuilder + toString() 复制副本 + UTF-8 编码副本」三重临时内存，
            // 叠加已驻留内存的全量行数据极易触发 OOM，导致实例生成线程静默死亡、作业卡死。
            try (TableCsvSink sink = new TableCsvSink(csvPath, new ArrayList<>(rows.get(0).keySet()), tablePk.get(tableName), sanitizedCount)) {
                for (Map<String, Object> row : rows) {
                    sink.writeRow(row);
                }
            } catch (IOException e) {
                throw new RuntimeException("导出 CSV 失败: " + csvPath + " - " + e.getMessage(), e);
            }
            csvPaths.put(tableName, csvPath.toAbsolutePath().toString());
        }
        return new CsvExportResult(csvPaths, sanitizedCount.get());
    }

    /** CSV 行序列化（RFC4180 QUOTE_MINIMAL，换行符用 \r\n 与 Python csv 默认一致）。 */
    private static String csvRow(List<String> fields) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String f = fields.get(i);
            if (f.contains(",") || f.contains("\"") || f.contains("\n") || f.contains("\r")) {
                sb.append('"').append(f.replace("\"", "\"\"")).append('"');
            } else {
                sb.append(f);
            }
        }
        sb.append("\r\n");
        return sb.toString();
    }

    /**
     * 把单个表 CSV 按行切成多个分片（每个分片保留表头），供 SDM-RDFizer 大表分块使用。
     * <p>切分是「行对齐 + 引号感知」的：字段值里若含逗号/引号/换行，{@link #csvRow} 会用双引号包裹（RFC4180），
     * 故切分器必须跟踪引号状态，避免把跨行的带引号字段误当行边界。返回的分片文件名形如 {@code 表名__chunk_N.csv}，
     * 与原始 CSV 同目录。若行数不超过 chunkRows 则仍切成 1 份（或源文件为空时返回空列表）。</p>
     *
     * <p>{@code _row_id} 列的取值在写 CSV 时已按全局行号烙进文件，切分后各分片保留原值，不会因分片而重排导致 IRI 冲突。</p>
     */
    public static List<Path> splitCsvIntoChunks(Path csvPath, int chunkRows) throws IOException {
        List<Path> chunks = new ArrayList<>();
        if (chunkRows <= 0 || csvPath == null || !Files.exists(csvPath) || Files.size(csvPath) == 0) {
            return chunks;
        }
        String fileName = csvPath.getFileName().toString();
        String stem = fileName.endsWith(".csv") ? fileName.substring(0, fileName.length() - 4) : fileName;

        try (java.io.PushbackReader in = new java.io.PushbackReader(Files.newBufferedReader(csvPath, StandardCharsets.UTF_8), 2)) {
            String header = readCsvRow(in);
            if (header == null) {
                return chunks;
            }
            int chunkIdx = 0;
            int rowsInChunk = 0;
            java.io.BufferedWriter w = null;
            String row;
            while ((row = readCsvRow(in)) != null) {
                if (w == null || rowsInChunk >= chunkRows) {
                    if (w != null) {
                        w.close();
                    }
                    Path chunkPath = csvPath.resolveSibling(stem + "__chunk_" + chunkIdx + ".csv");
                    w = Files.newBufferedWriter(chunkPath, StandardCharsets.UTF_8);
                    w.write(header);
                    w.write("\r\n");
                    chunks.add(chunkPath);
                    chunkIdx++;
                    rowsInChunk = 0;
                }
                w.write(row);
                w.write("\r\n");
                rowsInChunk++;
            }
            if (w != null) {
                w.close();
            }
        }
        return chunks;
    }

    /** 读取一条完整 CSV 逻辑行（引号感知），返回不含行终止符的内容；EOF 且无内容返回 null。 */
    private static String readCsvRow(java.io.PushbackReader in) throws IOException {
        StringBuilder sb = new StringBuilder();
        boolean inQuotes = false;
        int c;
        while ((c = in.read()) != -1) {
            if (c == '"') {
                if (inQuotes) {
                    int nxt = in.read();
                    if (nxt == '"') {
                        sb.append('"').append('"'); // 转义引号，仍在引号内
                    } else {
                        if (nxt != -1) {
                            in.unread(nxt);
                        }
                        inQuotes = false;
                        sb.append('"');
                    }
                } else {
                    inQuotes = true;
                    sb.append('"');
                }
            } else if (c == '\n' && !inQuotes) {
                stripTrailingCr(sb);
                return sb.toString();
            } else {
                sb.append((char) c);
            }
        }
        if (sb.length() == 0) {
            return null;
        }
        stripTrailingCr(sb);
        return sb.toString();
    }

    private static void stripTrailingCr(StringBuilder sb) {
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == '\r') {
            sb.setLength(len - 1);
        }
    }

    /**
     * 为 collectionType='rdf_list' 的属性生成 rdf:List 链表 TTL 字符串（对应 {@code _generate_rdf_list_triples}）。
     */
    public static String generateRdfListTriples(
            List<Map<String, Object>> dpMappings,
            Map<String, String> classTableMap,
            String baseUri,
            Map<String, List<Map<String, Object>>> allTableRows,
            Map<String, String> labelToIriShort,
            Map<String, String> tablePk) {
        return generateRdfListTriples(dpMappings, classTableMap, baseUri, allTableRows, labelToIriShort, tablePk, null);
    }

    /**
     * 为 collectionType='rdf_list' 的属性生成 rdf:List 链表 TTL 字符串，支持共享主键基类 IRI 解析。
     */
    public static String generateRdfListTriples(
            List<Map<String, Object>> dpMappings,
            Map<String, String> classTableMap,
            String baseUri,
            Map<String, List<Map<String, Object>>> allTableRows,
            Map<String, String> labelToIriShort,
            Map<String, String> tablePk,
            Map<String, String> classToBaseIriShort) {

        List<String> triples = new ArrayList<>();
        triples.add("");
        triples.add("# === rdf:List linked-list triples (collectionType=rdf_list) ===");
        triples.add("@prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .");
        // 元素字面量可能带 ^^xsd:string / xsd:integer 等类型，需声明 xsd 前缀，否则 Jena/rdflib 严格解析器报 "Prefix not bound"
        triples.add("@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .");
        triples.add("");

        for (Map<String, Object> dp : dpMappings) {
            if (!"rdf_list".equals(str(dp.get("collectionType")))) {
                continue;
            }
            if (!boolVal(dp.get("isMultiValued"))) {
                continue;
            }
            String propIri = str(dp.get("propertyIri"));
            String col = str(dp.get("column"));
            String cls = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
            // 与 generateRmlRules 一致：多值属性按自身 tableName 归属表读取（主表 + 扩展表合并场景），
            // 否则扩展表里的多值列会被误当成主表列，读不到或读错。
            String tableName = str(dp.get("tableName"));
            if (tableName.isEmpty()) {
                tableName = classTableMap.get(cls);
            }
            if (tableName == null || !allTableRows.containsKey(tableName)) {
                continue;
            }
            String sep = str(dp.get("valueSeparator"));
            if (sep.isEmpty()) {
                sep = "semicolon";
            }
            String customSep = str(dp.get("customSeparator"));
            // 多值元素类型同样走统一映射：纠正大小写（dateTime/Datetime）并丢弃拼错/未注册的 XSD 类型
            String elementType = RmlEngineUtils.rmlDatatypeAttr(str(dp.get("dataType")), "");
            if (elementType.isEmpty()) {
                elementType = "xsd:string";
            }
            // 元素值存在非法词法时整列降级字符串（rdf:List 的 ^^ 类型同样无法逐值回退）
            if (!"xsd:string".equals(elementType)
                    && !RmlEngineUtils.multiValuesCompatible(allTableRows.get(tableName), col, sep, customSep, elementType)) {
                log.warn("[RML] rdf:List 元素值与 {} 不兼容，降级为 xsd:string: {}.{}", elementType, tableName, col);
                elementType = "xsd:string";
            }
            String clsIriShort = resolveIriShort(cls, labelToIriShort, classToBaseIriShort);
            String pkCol = effectiveIdColumn(tableName, tablePk != null ? tablePk.get(tableName) : null, allTableRows);
            String sanitizedCol = RmlEngineUtils.sanitizeIri(col);

            for (Map<String, Object> row : allTableRows.getOrDefault(tableName, List.of())) {
                Object cellVal = row.get(col);
                List<String> parts = RmlEngineUtils.splitValue(cellVal == null ? "" : String.valueOf(cellVal), sep, customSep);
                if (parts.size() <= 1) {
                    parts = new ArrayList<>();
                    if (cellVal != null && !String.valueOf(cellVal).strip().isEmpty()) {
                        parts.add(String.valueOf(cellVal).strip());
                    }
                }
                if (parts.isEmpty()) {
                    continue;
                }
                // 与 TableCsvSink/subjectIri 一致：先去掉前后空白，保证 rdf:List 主语与主实例主语同一条 IRI。
                String rowId = RmlEngineUtils.stripIriValue(str(row.get(pkCol)));
                if (rowId.isEmpty()) {
                    rowId = "N";
                }
                rowId = rowId.replace(" ", "_");
                String subject = "<" + baseUri + clsIriShort + "_" + rowId + ">";
                List<String> blankNodes = new ArrayList<>();
                for (int i = 0; i < parts.size(); i++) {
                    blankNodes.add("_:list_" + rowId + "_" + sanitizedCol + "_" + i);
                }
                triples.add(subject + " <" + propIri + "> " + blankNodes.get(0) + " .");
                for (int i = 0; i < blankNodes.size(); i++) {
                    String bn = blankNodes.get(i);
                    // 元素词法按目标 datatype 统一规范化（日期时间/布尔/数值/hex），与直接执行器一致
                    String val = RmlEngineUtils.normalizeTypedLexical(parts.get(i), elementType);
                    String escapedVal = RmlEngineUtils.escapeTurtleLiteral(val);
                    if (elementType.startsWith("xsd:")) {
                        triples.add(bn + " rdf:first \"" + escapedVal + "\"^^" + elementType + " .");
                    } else {
                        triples.add(bn + " rdf:first \"" + escapedVal + "\" .");
                    }
                    if (i < blankNodes.size() - 1) {
                        triples.add(bn + " rdf:rest " + blankNodes.get(i + 1) + " .");
                    } else {
                        triples.add(bn + " rdf:rest rdf:nil .");
                    }
                }
            }
        }
        return triples.size() > 5 ? String.join("\n", triples) : "";
    }

    /**
     * 解析类的 IRI 短名称，若存在基类映射（场景 B 共享主键竖切）则返回基类 IRI shortName。
     */
    public static String resolveIriShort(
            String className,
            Map<String, String> labelToIriShort,
            Map<String, String> classToBaseIriShort) {
        if (className == null || className.isEmpty()) {
            return "";
        }
        if (classToBaseIriShort != null && classToBaseIriShort.containsKey(className)) {
            return classToBaseIriShort.get(className);
        }
        String shortName = labelToIriShort != null ? labelToIriShort.getOrDefault(className, className) : className;
        if (classToBaseIriShort != null && classToBaseIriShort.containsKey(shortName)) {
            return classToBaseIriShort.get(shortName);
        }
        return shortName.replace(" ", "");
    }

    /**
     * 计算共享主键跨表竖切子类到基类 IRI 前缀的映射（场景 B）。
     *
     * <p>识别信号（多重条件同时成立才合并）：</p>
     * <ol>
     *   <li>系统属性/环境变量 {@code RML_SHARED_PK_BASE_IRI} 显式置 true / 1（默认关闭，避免独立表自增 ID 误合并）；</li>
     *   <li>类间存在 {@code rdfs:subClassOf} 继承链（从本体 TTL 解析）；</li>
     *   <li>若提供了 {@code tableRowCounts}，基表行数必须 &ge; 子表行数；</li>
     *   <li>两表<b>表名不同</b>但子表主键在基表主键值域中的重叠率 &ge; 90%。</li>
     * </ol>
     */
    public static Map<String, String> computeSharedPkBaseIriMap(
            String ttlContent,
            Map<String, String> classTableMap,
            Map<String, String> tablePkMap,
            Map<String, String> labelToIriShort,
            Map<String, List<Map<String, Object>>> allTableRows,
            BiConsumer<String, String> logSink) {
        return computeSharedPkBaseIriMap(ttlContent, classTableMap, tablePkMap, labelToIriShort, allTableRows, null, logSink);
    }

    public static Map<String, String> computeSharedPkBaseIriMap(
            String ttlContent,
            Map<String, String> classTableMap,
            Map<String, String> tablePkMap,
            Map<String, String> labelToIriShort,
            Map<String, List<Map<String, Object>>> allTableRows,
            Map<String, Long> tableRowCounts,
            BiConsumer<String, String> logSink) {

        Map<String, String> result = new LinkedHashMap<>();
        if (classTableMap == null || classTableMap.isEmpty() || allTableRows == null || allTableRows.isEmpty()) {
            return result;
        }

        // 1. 检查环境变量/系统属性开关（默认关闭，仅显式 true/1 时启用）
        String envVal = System.getProperty("RML_SHARED_PK_BASE_IRI", System.getenv("RML_SHARED_PK_BASE_IRI"));
        boolean enabled = envVal != null && ("true".equalsIgnoreCase(envVal.trim()) || "1".equals(envVal.trim()));
        if (!enabled) {
            log.info("[RML] RML_SHARED_PK_BASE_IRI 未显式开启（默认关闭），跳过共享主键跨表竖切合并");
            return result;
        }

        // 2. 解析 TTL 中的 rdfs:subClassOf 关系
        Map<String, Set<String>> subClassParents = parseSubClassParents(ttlContent);
        if (subClassParents.isEmpty()) {
            return result;
        }

        // 3. 逐类比对
        for (Map.Entry<String, String> entry : classTableMap.entrySet()) {
            String subClass = entry.getKey();
            String subTable = entry.getValue();
            if (subTable == null || subTable.isEmpty() || !allTableRows.containsKey(subTable)) {
                continue;
            }
            String subShort = labelToIriShort != null ? labelToIriShort.getOrDefault(subClass, subClass) : subClass;

            for (Map.Entry<String, String> candidate : classTableMap.entrySet()) {
                String baseClass = candidate.getKey();
                String baseTable = candidate.getValue();
                if (baseTable == null || baseTable.isEmpty() || !allTableRows.containsKey(baseTable)) {
                    continue;
                }
                // 场景 A 约束：同表互斥子类严格不合并
                if (subTable.equalsIgnoreCase(baseTable)) {
                    continue;
                }
                String baseShort = labelToIriShort != null ? labelToIriShort.getOrDefault(baseClass, baseClass) : baseClass;
                if (subShort.equalsIgnoreCase(baseShort)) {
                    continue;
                }

                // 条件 1: 存在 subClassOf 链
                if (!isSubClassOfTransitive(subShort, baseShort, subClassParents)
                        && !isSubClassOfTransitive(subClass, baseClass, subClassParents)
                        && !isSubClassOfTransitive(subClass, baseShort, subClassParents)
                        && !isSubClassOfTransitive(subShort, baseClass, subClassParents)) {
                    continue;
                }

                // 条件 2: 表总行数超集约束（增强防线：基表总行数 >= 子表总行数；计数缺失时放行）
                if (tableRowCounts != null) {
                    Long subCount = findRowCount(tableRowCounts, subTable);
                    Long baseCount = findRowCount(tableRowCounts, baseTable);
                    if (subCount != null && baseCount != null && baseCount < subCount) {
                        log.debug("[RML] 共享主键候选跳过: 基表 {} 行数 ({}) < 子表 {} 行数 ({})",
                                baseTable, baseCount, subTable, subCount);
                        continue;
                    }
                }

                // 条件 3: PK 值域重叠率 >= 90%
                String subPkCol = effectiveIdColumn(subTable, tablePkMap != null ? tablePkMap.get(subTable) : null, allTableRows);
                String basePkCol = effectiveIdColumn(baseTable, tablePkMap != null ? tablePkMap.get(baseTable) : null, allTableRows);
                // _row_id 是无主键表逐表生成的合成序号，跨表无共享语义；且 fullRows/sample 注入 _row_id 后，
                // 两张无主键表的 _row_id 会 100% 重叠，误判为共享主键竖切，故必须跳过无真实主键的表。
                // _pk_id 同理：复合主键表逐表按各自列计算代理键，跨表无共享语义，也必须跳过。
                if ("_row_id".equals(subPkCol) || "_row_id".equals(basePkCol)
                        || CompositeKeyUtil.SURROGATE_COL.equals(subPkCol) || CompositeKeyUtil.SURROGATE_COL.equals(basePkCol)) {
                    continue;
                }

                List<Map<String, Object>> subRows = allTableRows.get(subTable);
                List<Map<String, Object>> baseRows = allTableRows.get(baseTable);
                if (subRows == null || subRows.isEmpty() || baseRows == null || baseRows.isEmpty()) {
                    continue;
                }

                Set<String> subVals = sampleStringValues(subRows, subPkCol, 1000);
                if (subVals.isEmpty()) {
                    continue;
                }
                Set<String> baseVals = sampleStringValues(baseRows, basePkCol, 10000);
                int overlap = 0;
                for (String v : subVals) {
                    if (baseVals.contains(v)) {
                        overlap++;
                    }
                }
                double overlapRatio = (double) overlap / subVals.size();
                if (overlapRatio >= 0.90) {
                    result.put(subClass, baseShort);
                    result.put(subShort, baseShort);
                    String ratioPct = String.format("%.0f%%", overlapRatio * 100);
                    emit(logSink, "info", "[共享主键竖切] " + subClass + " 并入基类 IRI " + baseShort + "（PK 重叠率 " + ratioPct + "）");
                    break;
                }
            }
        }

        return result;
    }

    private static Long findRowCount(Map<String, Long> tableRowCounts, String table) {
        if (tableRowCounts == null || table == null) return null;
        Long c = tableRowCounts.get(table);
        if (c != null) return c;
        for (Map.Entry<String, Long> e : tableRowCounts.entrySet()) {
            if (table.equalsIgnoreCase(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    /** 从 TTL 解析直接父类关系 childShort -> Set<parentShort> */
    public static Map<String, Set<String>> parseSubClassParents(String ttlContent) {
        Map<String, Set<String>> parentsMap = new LinkedHashMap<>();
        if (ttlContent == null || ttlContent.isBlank()) {
            return parentsMap;
        }

        // 尝试用 Jena 解析；成功即直接返回（含空结果，避免落入正则导致注释行误识别）
        try {
            org.apache.jena.rdf.model.Model model = org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
            model.read(new java.io.StringReader(ttlContent), null, "TURTLE");
            org.apache.jena.rdf.model.Property subClassOf =
                    model.getProperty("http://www.w3.org/2000/01/rdf-schema#subClassOf");
            org.apache.jena.rdf.model.StmtIterator it = model.listStatements(null, subClassOf, (org.apache.jena.rdf.model.RDFNode) null);
            while (it.hasNext()) {
                org.apache.jena.rdf.model.Statement s = it.nextStatement();
                if (s.getSubject().isURIResource() && s.getObject().isURIResource()) {
                    String sub = extractLocalNameOrShort(s.getSubject().getURI());
                    String par = extractLocalNameOrShort(s.getObject().asResource().getURI());
                    if (!sub.isEmpty() && !par.isEmpty() && !sub.equalsIgnoreCase(par)) {
                        parentsMap.computeIfAbsent(sub, k -> new LinkedHashSet<>()).add(par);
                    }
                }
            }
            return parentsMap;
        } catch (Throwable t) {
            log.debug("[RML] Jena 解析 TTL 失败，回退到正则提取 subClassOf: {}", t.getMessage());
        }

        // 正则兜底：仅在 Jena 失败时作为 failover 触发
        // 预过滤：剔除注释行（以 # 开头），避免注释伪声明干扰
        String[] lines = ttlContent.split("\r?\n");
        StringBuilder cleanBuf = new StringBuilder();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("#")) {
                continue;
            }
            cleanBuf.append(line).append("\n");
        }
        String cleanContent = cleanBuf.toString();

        // 模式 1: 单行紧凑形式（排除 # 在字符类中）
        Pattern compactPattern = Pattern.compile("(?m)^\\s*(<?:?[A-Za-z0-9_\\-\\./]+>?)\\s+rdfs:subClassOf\\s+(<?:?[A-Za-z0-9_\\-\\./]+>?)");
        Matcher cm = compactPattern.matcher(cleanContent);
        while (cm.find()) {
            String sub = extractLocalNameOrShort(cm.group(1));
            String par = extractLocalNameOrShort(cm.group(2));
            if (!sub.isEmpty() && !par.isEmpty() && !sub.equalsIgnoreCase(par)) {
                parentsMap.computeIfAbsent(sub, k -> new LinkedHashSet<>()).add(par);
            }
        }

        // 模式 2: 块形式 (多行中间出现 rdfs:subClassOf)
        String currentSubject = null;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (!trimmed.startsWith(";") && !trimmed.startsWith(".") && (trimmed.contains("owl:Class") || trimmed.contains("rdfs:Class") || trimmed.contains(":"))) {
                String[] tokens = trimmed.split("\\s+");
                if (tokens.length > 0 && !tokens[0].startsWith("@") && !tokens[0].contains("subClassOf")) {
                    currentSubject = extractLocalNameOrShort(tokens[0]);
                }
            }
            if (currentSubject != null && trimmed.contains("rdfs:subClassOf")) {
                int idx = trimmed.indexOf("rdfs:subClassOf");
                String rest = trimmed.substring(idx + "rdfs:subClassOf".length()).trim();
                String[] restTokens = rest.split("[;,\\s\\.]");
                if (restTokens.length > 0) {
                    String par = extractLocalNameOrShort(restTokens[0]);
                    if (!par.isEmpty() && !currentSubject.equalsIgnoreCase(par)) {
                        parentsMap.computeIfAbsent(currentSubject, k -> new LinkedHashSet<>()).add(par);
                    }
                }
            }
            if (trimmed.endsWith(".")) {
                currentSubject = null;
            }
        }

        return parentsMap;
    }

    private static String extractLocalNameOrShort(String term) {
        if (term == null) return "";
        term = term.trim();
        if (term.startsWith("<") && term.endsWith(">")) {
            term = term.substring(1, term.length() - 1).trim();
        }
        if (term.contains("#")) {
            return term.substring(term.lastIndexOf('#') + 1);
        }
        if (term.contains("/")) {
            return term.substring(term.lastIndexOf('/') + 1);
        }
        if (term.startsWith(":")) {
            return term.substring(1);
        }
        if (term.contains(":")) {
            return term.substring(term.indexOf(':') + 1);
        }
        return term;
    }

    private static boolean isSubClassOfTransitive(String sub, String base, Map<String, Set<String>> parentsMap) {
        if (sub == null || base == null || parentsMap == null || parentsMap.isEmpty()) {
            return false;
        }
        Set<String> visited = new HashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        queue.add(sub);
        visited.add(sub.toLowerCase());

        while (!queue.isEmpty()) {
            String curr = queue.poll();
            Set<String> parents = parentsMap.get(curr);
            if (parents == null) {
                // 尝试忽略大小写匹配
                for (Map.Entry<String, Set<String>> e : parentsMap.entrySet()) {
                    if (e.getKey().equalsIgnoreCase(curr)) {
                        parents = e.getValue();
                        break;
                    }
                }
            }
            if (parents != null) {
                for (String p : parents) {
                    if (p.equalsIgnoreCase(base)) {
                        return true;
                    }
                    if (visited.add(p.toLowerCase())) {
                        queue.add(p);
                    }
                }
            }
        }
        return false;
    }
}
