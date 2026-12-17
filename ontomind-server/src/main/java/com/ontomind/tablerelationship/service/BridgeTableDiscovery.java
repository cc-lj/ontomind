package com.ontomind.tablerelationship.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.tablerelationship.model.DomainTable;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import com.ontomind.tablerelationship.model.enums.JoinType;
import com.ontomind.tablerelationship.model.enums.RelationshipType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 桥接表（交叉表）发现 —— 识别「纯 FK 桥接表」，并在其连接的实体间合成多对多关系。
 *
 * <p>当一张表除（可选）代理主键外全部列都是外键角色、
 * 且存在 ≥2 个 FK 角色时，判定为桥接表。此时在其 FK 目标表之间合成一条 MANY_TO_MANY 关系，
 * 让用户直接看到「订单 × 产品」这类多对多语义，而不必从桥接表的两条腿自行推导。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BridgeTableDiscovery {

    private final ObjectMapper objectMapper;

    public List<TableRelationship> discover(String domainId, List<DomainTable> tables,
                                            Map<String, TableSchema> schemas,
                                            List<TableRelationship> fkRelationships,
                                            List<TableRelationship> existing) {
        List<TableRelationship> results = new ArrayList<>();

        Map<String, DomainTable> byId = new HashMap<>();
        for (DomainTable t : tables) {
            byId.put(t.getId(), t);
        }

        // 已存在的列对（含多对多占位键），避免重复合成
        Set<String> coveredPairs = new HashSet<>();
        for (TableRelationship r : existing) {
            coveredPairs.add(RelationshipMetadata.columnPairKey(objectMapper, r));
        }

        // tableId -> 归一化 FK 角色列；tableId -> (归一化列 -> FK 角色完整信息)
        Map<String, Set<String>> fkRoleCols = new HashMap<>();
        Map<String, Map<String, FkRole>> fkRoleByCol = new HashMap<>();
        for (TableRelationship r : fkRelationships) {
            if (r.getDiscoveryMethod() != DiscoveryMethod.FOREIGN_KEY
                    && r.getDiscoveryMethod() != DiscoveryMethod.INFERRED_FK) {
                continue;
            }
            List<String> srcCols = RelationshipMetadata.parseColumns(objectMapper, r.getSourceColumns());
            List<String> tgtCols = RelationshipMetadata.parseColumns(objectMapper, r.getTargetColumns());
            for (int i = 0; i < srcCols.size(); i++) {
                String srcCol = srcCols.get(i);
                String norm = normalize(srcCol);
                String tgtCol = i < tgtCols.size() ? tgtCols.get(i) : null;
                fkRoleCols.computeIfAbsent(r.getSourceTableId(), k -> new HashSet<>()).add(norm);
                fkRoleByCol.computeIfAbsent(r.getSourceTableId(), k -> new HashMap<>())
                        .put(norm, new FkRole(srcCol, r.getTargetTableId(), tgtCol));
            }
        }

        for (DomainTable table : tables) {
            TableSchema schema = schemas.get(table.getId());
            if (schema == null || schema.getColumns() == null) {
                continue;
            }
            Set<String> roles = fkRoleCols.getOrDefault(table.getId(), Set.of());
            if (roles.size() < 2) {
                continue;
            }
            // 纯 FK 桥接：所有非主键列都是 FK 角色
            Set<String> pks = new HashSet<>();
            if (schema.getPrimaryKey() != null) {
                for (String p : schema.getPrimaryKey()) {
                    pks.add(normalize(p));
                }
            }
            boolean pureBridge = true;
            for (TableSchema.ColumnSchema col : schema.getColumns()) {
                String n = col.getName() == null ? null : normalize(col.getName());
                if (n == null || pks.contains(n)) {
                    continue;
                }
                if (!roles.contains(n)) {
                    pureBridge = false;
                    break;
                }
            }
            if (!pureBridge) {
                continue;
            }

            // 去重目标表（每条 FK 角色一个目标表）
            Map<String, FkRole> roleByTarget = new LinkedHashMap<>();
            for (FkRole role : fkRoleByCol.getOrDefault(table.getId(), Map.of()).values()) {
                if (!table.getId().equals(role.targetTableId)) { // 排除自引用
                    roleByTarget.putIfAbsent(role.targetTableId, role);
                }
            }
            if (roleByTarget.size() < 2) {
                log.debug("桥接表 {} 目标表 <2，跳过合成多对多", table.getTableName());
                continue;
            }

            List<Map.Entry<String, FkRole>> targetList = new ArrayList<>(roleByTarget.entrySet());
            // 按目标表 ID 排序，保证源/目标方向稳定，重跑发现不会产生 A↔B / B↔A 翻转的重复
            targetList.sort(Comparator.comparing(Map.Entry::getKey));
            // 恰好两个目标 → 一条多对多；多于两个 → 以第一个为星型中心各连一条（有界）
            int pairs = targetList.size() == 2 ? 1 : targetList.size() - 1;
            for (int i = 1; i <= pairs && i < targetList.size(); i++) {
                DomainTable a = byId.get(targetList.get(0).getKey());
                DomainTable b = byId.get(targetList.get(i).getKey());
                FkRole roleA = targetList.get(0).getValue();
                FkRole roleB = targetList.get(i).getValue();
                if (a == null || b == null) {
                    continue;
                }

                // 两跳 join 路径：A.pk = J.colA  AND  J.colB = B.pk
                String aCol = resolveTargetColumn(schemas.get(a.getId()), roleA.targetColumn);
                String bCol = resolveTargetColumn(schemas.get(b.getId()), roleB.targetColumn);
                if (aCol == null || bCol == null) {
                    continue;
                }
                String joinCondition = a.getTableName() + "." + aCol + " = "
                        + table.getTableName() + "." + roleA.sourceColumn
                        + " AND " + table.getTableName() + "." + roleB.sourceColumn
                        + " = " + b.getTableName() + "." + bCol;

                TableRelationship rel = TableRelationship.builder()
                        .domainId(domainId)
                        .sourceTableId(a.getId())
                        .targetTableId(b.getId())
                        .sourceColumns("[]")
                        .targetColumns("[]")
                        .relationshipType(RelationshipType.MANY_TO_MANY)
                        .joinType(JoinType.INNER_JOIN)
                        .joinCondition(joinCondition)
                        .description("桥接表 " + table.getTableName() + " 连接 "
                                + a.getTableName() + " 与 " + b.getTableName())
                        .confidence(0.8)
                        .discoveryMethod(DiscoveryMethod.BRIDGE)
                        .semanticLabel(SemanticNaming.bridgeLabel(a.getTableName(), b.getTableName()))
                        .build();

                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("bridge_table", table.getTableName());
                meta.put("bridge_table_id", table.getId());
                meta.put("is_junction_table", true);
                meta.put("join_path", List.of(
                        joinLeg(roleA.sourceColumn, a.getTableName(), aCol, a.getId()),
                        joinLeg(roleB.sourceColumn, b.getTableName(), bCol, b.getId())));
                try {
                    rel.setMetadataJson(objectMapper.writeValueAsString(meta));
                } catch (Exception ignored) {
                }

                String key = RelationshipMetadata.columnPairKey(objectMapper, rel);
                if (coveredPairs.contains(key)) {
                    continue;
                }
                coveredPairs.add(key);
                results.add(rel);
                log.info("桥接表多对多: {} ↔ {} (via {})", a.getTableName(), b.getTableName(), table.getTableName());
            }
        }
        return results;
    }

    private String normalize(String s) {
        if (s == null) {
            return "";
        }
        return s.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
    }

    /** 单条 FK 角色的完整信息（桥接表源列 + 目标表 + 目标引用列）。 */
    private static class FkRole {
        final String sourceColumn;
        final String targetTableId;
        final String targetColumn;

        FkRole(String sourceColumn, String targetTableId, String targetColumn) {
            this.sourceColumn = sourceColumn;
            this.targetTableId = targetTableId;
            this.targetColumn = targetColumn;
        }
    }

    /** 目标表的引用列：优先用 FK 角色里带的 targetColumn，缺失时回退目标表主键（首列）。 */
    private String resolveTargetColumn(TableSchema targetSchema, String fkTargetColumn) {
        if (fkTargetColumn != null && !fkTargetColumn.isBlank()) {
            return fkTargetColumn;
        }
        if (targetSchema != null && targetSchema.getPrimaryKey() != null && !targetSchema.getPrimaryKey().isEmpty()) {
            return targetSchema.getPrimaryKey().get(0);
        }
        return null;
    }

    private Map<String, String> joinLeg(String bridgeColumn, String targetTable, String targetColumn,
                                        String targetTableId) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("bridge_column", bridgeColumn);
        m.put("target_table", targetTable);
        m.put("target_table_id", targetTableId);
        m.put("target_column", targetColumn);
        return m;
    }
}
