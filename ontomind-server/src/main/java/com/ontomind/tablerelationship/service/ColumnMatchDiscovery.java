package com.ontomind.tablerelationship.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.service.DataSourceService;
import com.ontomind.systemconfig.service.SystemConfigService;
import com.ontomind.tablerelationship.model.DomainTable;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import com.ontomind.tablerelationship.model.enums.JoinType;
import com.ontomind.tablerelationship.model.enums.RelationshipType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 列名匹配发现器 — 基于列名相似度的关系发现
 *
 * 对未建立 FK 关系的表对，计算同名列的匹配得分。
 * confidence = 0.7 + 0.15 × (matchCount / min(colsA, colsB))，限制在 [0.7, 0.85]。
 *
 * ★ 主键门控：只有匹配列在**一侧**是主键（该侧为 one 端）时才生成 MANY_TO_ONE 关系。
 *   这从根上区分了两种同名列场景：
 *   - fact→dimension（dimension 表的 zone_no/org_name 是主键）→ 保留；
 *   - fact↔fact（共享维度列 zone_no/org_name 均非主键）→ 剔除，消除完全图误配。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ColumnMatchDiscovery {

    private final DataSourceService dataSourceService;
    private final ObjectMapper objectMapper;
    private final SystemConfigService systemConfigService;

    /**
     * 执行列名匹配发现
     *
     * @param domainId         领域 ID
     * @param tables           领域中的表列表
     * @param existingPairs    已存在的表对集合（避免与 FK 发现重复），格式 "sourceId:targetId"
     * @return 发现的关系列表
     */
    public List<TableRelationship> discover(String domainId, List<DomainTable> tables,
                                            Set<String> existingPairs) {
        List<TableRelationship> results = new ArrayList<>();

        // 预加载所有表的 Schema
        Map<String, TableSchema> schemaCache = new HashMap<>();
        for (DomainTable dt : tables) {
            try {
                TableSchema schema = dataSourceService.getTableSchema(
                        dt.getDatasourceId(), dt.getSchemaName(), dt.getTableName());
                if (schema != null) {
                    schemaCache.put(dt.getId(), schema);
                }
            } catch (Exception e) {
                log.warn("Failed to get schema for table {}: {}", dt.getTableName(), e.getMessage());
            }
        }

        // 加载可配置的通用列黑名单（精确名 + 正则），避免列名硬编码；后台「系统参数」可增删
        Set<String> genericColumns = new HashSet<>();
        for (String s : splitCsv(systemConfigService.getString(
                SystemConfigService.KEY_COLUMN_MATCH_GENERIC_COLUMNS,
                SystemConfigService.DEFAULT_COLUMN_MATCH_GENERIC_COLUMNS))) {
            genericColumns.add(s.toLowerCase());
        }
        List<Pattern> genericPatterns = new ArrayList<>();
        for (String s : splitCsv(systemConfigService.getString(
                SystemConfigService.KEY_COLUMN_MATCH_GENERIC_PATTERNS,
                SystemConfigService.DEFAULT_COLUMN_MATCH_GENERIC_PATTERNS))) {
            try {
                genericPatterns.add(Pattern.compile(s));
            } catch (Exception e) {
                log.warn("列名匹配发现: 忽略非法正则配置 '{}': {}", s, e.getMessage());
            }
        }

        // 遍历所有表对
        for (int i = 0; i < tables.size(); i++) {
            for (int j = i + 1; j < tables.size(); j++) {
                DomainTable tableA = tables.get(i);
                DomainTable tableB = tables.get(j);

                String pairKey = tableA.getId() + ":" + tableB.getId();
                String reverseKey = tableB.getId() + ":" + tableA.getId();
                if (existingPairs.contains(pairKey) || existingPairs.contains(reverseKey)) {
                    continue;
                }

                TableSchema schemaA = schemaCache.get(tableA.getId());
                TableSchema schemaB = schemaCache.get(tableB.getId());
                if (schemaA == null || schemaB == null || schemaA.getColumns() == null || schemaB.getColumns() == null) {
                    continue;
                }

                // 收集同名列
                Map<String, String> colBTypes = new HashMap<>();
                for (var col : schemaB.getColumns()) {
                    colBTypes.put(col.getName().toLowerCase(), col.getType());
                }

                List<String> matchedColsA = new ArrayList<>();
                List<String> matchedColsB = new ArrayList<>();
                for (var colA : schemaA.getColumns()) {
                    String colName = colA.getName().toLowerCase();
                    if (colBTypes.containsKey(colName)) {
                        // 排除通用列（可配置黑名单：时间戳/序号/日期/审计备注/按小时切片等永不作关联键的列）。
                        // id/name 这类「可能是合法外键」的列**不**在黑名单，交由下方「主键门控」判定——
                        // 只有一侧是主键才成关系，从而既保留 fact→dimension 关联，又剔除同名通用列误配。
                        if (genericColumns.contains(colName) || matchesAnyPattern(genericPatterns, colName)) {
                            continue;
                        }
                        matchedColsA.add(colA.getName());
                        // 从 schemaB 中找到对应的原始列名
                        for (var colB : schemaB.getColumns()) {
                            if (colB.getName().equalsIgnoreCase(colA.getName())) {
                                matchedColsB.add(colB.getName());
                                break;
                            }
                        }
                    }
                }

                if (matchedColsA.isEmpty()) {
                    continue;
                }

                // 计算置信度：随匹配列占比线性映射到 [0.7, 0.85]
                // 修复：原公式 0.7 × ratio 因 ratio ∈ [0,1] 恒 ≤ 0.7，再被 max(0.7, …) 钳位，导致置信度恒为 0.7
                int minCols = Math.min(schemaA.getColumns().size(), schemaB.getColumns().size());
                double ratio = (double) matchedColsA.size() / minCols;
                double rawConfidence = 0.7 + 0.15 * ratio;
                double confidence = Math.min(0.85, Math.max(0.7, rawConfidence));

                // 确定关系方向：如果 matched 列是 A 的主键且 B 的非主键 → MANY_TO_ONE (A→B)
                boolean aHasPk = schemaA.getPrimaryKey() != null && !schemaA.getPrimaryKey().isEmpty();
                boolean bHasPk = schemaB.getPrimaryKey() != null && !schemaB.getPrimaryKey().isEmpty();
                boolean aColsArePk = aHasPk && schemaA.getPrimaryKey().stream()
                        .anyMatch(pk -> matchedColsA.stream().anyMatch(mc -> mc.equalsIgnoreCase(pk)));
                boolean bColsArePk = bHasPk && schemaB.getPrimaryKey().stream()
                        .anyMatch(pk -> matchedColsB.stream().anyMatch(mc -> mc.equalsIgnoreCase(pk)));

                DomainTable sourceTable, targetTable;
                List<String> sourceCols, targetCols;
                RelationshipType relType;

                if (aColsArePk && !bColsArePk) {
                    // A 的列是 PK → A 是目标（one 端）
                    targetTable = tableA;
                    sourceTable = tableB;
                    targetCols = matchedColsA;
                    sourceCols = matchedColsB;
                    relType = RelationshipType.MANY_TO_ONE;
                } else if (bColsArePk && !aColsArePk) {
                    // B 的列是 PK → B 是目标（one 端）
                    targetTable = tableB;
                    sourceTable = tableA;
                    sourceCols = matchedColsA;
                    targetCols = matchedColsB;
                    relType = RelationshipType.MANY_TO_ONE;
                } else {
                    // ★ 主键门控：两侧同为 PK 或同为非 PK，均不构成 MANY_TO_ONE 关联：
                    //   - 同为 PK：同名主键自匹配（如两张表都有 id），非关联；
                    //   - 同为非 PK：共享维度列（如 fact 表都有 zone_no，但 zone_no 非各自主键），
                    //     属于「事实表共享维度」而非「事实表→维度表」关联。
                    //   只有一侧是主键（该侧为 one 端）时才构成关联——这样 fact→dimension
                    //   （dimension 表的 zone_no 是主键）被保留，fact↔fact 误配被剔除，
                    //   从根上消除「通用维度列导致的完全图」问题。
                    log.debug("列名匹配跳过（无主键方向）: {} 与 {} 共享列 {} 均非单侧主键",
                            tableA.getTableName(), tableB.getTableName(), matchedColsA);
                    continue;
                }

                String joinCondition = sourceTable.getTableName() + "." + sourceCols.get(0)
                        + " = " + targetTable.getTableName() + "." + targetCols.get(0);

                TableRelationship rel = TableRelationship.builder()
                        .domainId(domainId)
                        .sourceTableId(sourceTable.getId())
                        .targetTableId(targetTable.getId())
                        .sourceColumns(toJson(sourceCols))
                        .targetColumns(toJson(targetCols))
                        .relationshipType(relType)
                        .joinType(JoinType.INNER_JOIN)
                        .joinCondition(joinCondition)
                        .description("列名匹配: " + String.join(", ", matchedColsA))
                        .confidence(confidence)
                        .discoveryMethod(DiscoveryMethod.COLUMN_MATCH)
                        .semanticLabel("COL_MATCH_" + sourceCols.get(0))
                        .build();

                results.add(rel);
                log.info("列名匹配发现: {} ({}匹配列, conf={})", joinCondition, matchedColsA.size(), String.format("%.2f", confidence));
            }
        }

        return results;
    }

    /** 逗号分隔字符串拆分为去空格、去空的列表 */
    private List<String> splitCsv(String csv) {
        List<String> result = new ArrayList<>();
        if (csv == null || csv.isBlank()) return result;
        for (String s : csv.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) result.add(t);
        }
        return result;
    }

    /** 列名是否命中任意一个通用列正则（整串匹配） */
    private boolean matchesAnyPattern(List<Pattern> patterns, String colName) {
        for (Pattern p : patterns) {
            if (p.matcher(colName).matches()) return true;
        }
        return false;
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }
}
