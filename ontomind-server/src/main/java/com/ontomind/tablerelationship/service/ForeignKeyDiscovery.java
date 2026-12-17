package com.ontomind.tablerelationship.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.service.DataSourceService;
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
 * 外键发现器 — 基于 JDBC 元数据的外键自动发现
 *
 * 对领域中的每张表，获取其外键信息。
 * 如果外键目标表也在领域中，则自动建立关系（confidence=1.0, method=FOREIGN_KEY）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ForeignKeyDiscovery {

    private final DataSourceService dataSourceService;
    private final ObjectMapper objectMapper;

    /**
     * 执行外键发现
     *
     * @param domainId   领域 ID
     * @param tables     领域中的表列表
     * @return 发现的关系列表
     */
    public List<TableRelationship> discover(String domainId, List<DomainTable> tables) {
        List<TableRelationship> results = new ArrayList<>();

        // 构建表名 → DomainTable 映射，用于快速查找目标表
        Map<String, DomainTable> tableNameMap = new HashMap<>();
        for (DomainTable dt : tables) {
            // 使用 datasourceId:tableName 作为匹配键
            String key = dt.getDatasourceId() + ":" + dt.getTableName();
            tableNameMap.put(key, dt);
            // 也加入仅表名的匹配（跨 schema 场景）
            tableNameMap.put(dt.getTableName(), dt);
        }

        // 列对去重：同一张表同一外键列指向同一目标列只保留一条；
        // 同一表对的多条不同外键列（如 billing_address_id / shipping_address_id → address）
        // 各自独立保留，不再被压成一条。
        Set<String> processedColumns = new HashSet<>();

        for (DomainTable sourceTable : tables) {
            try {
                TableSchema schema = dataSourceService.getTableSchema(
                        sourceTable.getDatasourceId(),
                        sourceTable.getSchemaName(),
                        sourceTable.getTableName());

                if (schema == null || schema.getForeignKeys() == null || schema.getForeignKeys().isEmpty()) {
                    continue;
                }

                for (TableSchema.ForeignKeySchema fk : schema.getForeignKeys()) {
                    // 查找目标表是否在领域中
                    String targetKey = sourceTable.getDatasourceId() + ":" + fk.getTargetTable();
                    DomainTable targetTable = tableNameMap.get(targetKey);

                    if (targetTable == null) {
                        // 尝试纯表名匹配
                        targetTable = tableNameMap.get(fk.getTargetTable());
                    }

                    if (targetTable == null) {
                        log.debug("FK target table {} not in domain, skipping", fk.getTargetTable());
                        continue;
                    }

                    // 避免自引用
                    if (sourceTable.getId().equals(targetTable.getId())) {
                        continue;
                    }

                    String colKey = sourceTable.getId() + "|" + fk.getColumn()
                            + "|" + targetTable.getId() + "|" + fk.getTargetColumn();
                    if (!processedColumns.add(colKey)) {
                        continue;
                    }

                    // 创建关系（一条外键列 = 一条关系）
                    TableRelationship rel = TableRelationship.builder()
                            .domainId(domainId)
                            .sourceTableId(sourceTable.getId())
                            .targetTableId(targetTable.getId())
                            .sourceColumns(toJson(List.of(fk.getColumn())))
                            .targetColumns(toJson(List.of(fk.getTargetColumn())))
                            .relationshipType(RelationshipType.MANY_TO_ONE)
                            .joinType(JoinType.INNER_JOIN)
                            .joinCondition(sourceTable.getTableName() + "." + fk.getColumn()
                                    + " = " + targetTable.getTableName() + "." + fk.getTargetColumn())
                            .description("外键: " + fk.getColumn() + " → " + fk.getTargetColumn())
                            .confidence(1.0)
                            .discoveryMethod(DiscoveryMethod.FOREIGN_KEY)
                            .semanticLabel("FK_" + fk.getColumn())
                            .build();

                    results.add(rel);
                    log.info("FK发现: {} ({}→{})", rel.getJoinCondition(),
                            sourceTable.getTableName(), targetTable.getTableName());
                }
            } catch (Exception e) {
                log.warn("FK discovery failed for table {}: {}", sourceTable.getTableName(), e.getMessage());
            }
        }

        // 同一表对存在多条外键角色时，标记默认 join 角色
        markDefaultJoinRoles(results);
        return results;
    }

    /**
     * 对同一 (源表, 目标表) 的多条 FK 关系标记默认 join 角色。
     * 例如 orders.billing_address_id / orders.shipping_address_id 都指向 address，
     * 无条件的 join 存在歧义，因此选一条作为默认，其余保留为显式角色。
     * 确定性兜底取「源列名自然序最小者」。
     */
    private void markDefaultJoinRoles(List<TableRelationship> rels) {
        Map<String, List<TableRelationship>> byPair = new LinkedHashMap<>();
        for (TableRelationship r : rels) {
            byPair.computeIfAbsent(r.getSourceTableId() + ":" + r.getTargetTableId(),
                    k -> new ArrayList<>()).add(r);
        }
        for (List<TableRelationship> group : byPair.values()) {
            if (group.size() <= 1) {
                continue;
            }
            TableRelationship defaultRel = group.stream()
                    .min(Comparator.comparing(this::firstSourceColumn))
                    .orElse(group.get(0));
            for (TableRelationship r : group) {
                RelationshipMetadata.setDefaultJoin(objectMapper, r, r == defaultRel);
            }
        }
    }

    private String firstSourceColumn(TableRelationship r) {
        try {
            List<String> cols = objectMapper.readValue(r.getSourceColumns(),
                    new TypeReference<List<String>>() {});
            return (cols == null || cols.isEmpty()) ? "" : cols.get(0).toLowerCase();
        } catch (Exception e) {
            return "";
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }
}
