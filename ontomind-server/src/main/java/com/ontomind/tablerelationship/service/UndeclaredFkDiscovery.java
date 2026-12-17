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
 * 未声明外键推断 —— 对没有 JDBC 外键约束、列名也不相同的列，用命名约定 + 唯一性门控推断外键。
 *
 * <p>以 <code>*_id / *Id / *_key / *_no</code> 等
 * 命名形态识别候选 FK 列，用前缀解析目标表，并要求目标列唯一（画像 isUnique 或目标表主键）才成立。
 * 这样能覆盖真实库里最常见的「customer_id → customers.id」这类未声明、异名 FK。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UndeclaredFkDiscovery {

    private final ObjectMapper objectMapper;

    /**
     * @param schemas 领域表结构（已由 {@link ColumnProfileService} 填充 sampleValues/isUnique）
     * @param existing 已发现的关系（FK + 列名匹配），用于排除已占用的源列与列对
     */
    public List<TableRelationship> discover(String domainId, List<DomainTable> tables,
                                            Map<String, TableSchema> schemas,
                                            List<TableRelationship> existing) {
        List<TableRelationship> results = new ArrayList<>();

        Map<String, DomainTable> byId = new HashMap<>();
        Map<String, DomainTable> byNormName = new HashMap<>();
        for (DomainTable t : tables) {
            byId.put(t.getId(), t);
            byNormName.putIfAbsent(normalize(t.getTableName()), t);
        }

        // 已占用的源列与列对，避免与 FK/列名匹配重复
        Set<String> coveredSourceCols = new HashSet<>();
        Set<String> coveredPairs = new HashSet<>();
        for (TableRelationship r : existing) {
            coveredPairs.add(RelationshipMetadata.columnPairKey(objectMapper, r));
            for (String c : RelationshipMetadata.parseColumns(objectMapper, r.getSourceColumns())) {
                coveredSourceCols.add(r.getSourceTableId() + "|" + normalize(c));
            }
        }

        for (DomainTable source : tables) {
            TableSchema schema = schemas.get(source.getId());
            if (schema == null || schema.getColumns() == null) {
                continue;
            }
            Set<String> pk = new HashSet<>();
            if (schema.getPrimaryKey() != null) {
                for (String p : schema.getPrimaryKey()) {
                    pk.add(normalize(p));
                }
            }

            for (TableSchema.ColumnSchema col : schema.getColumns()) {
                String name = col.getName();
                if (name == null || name.isBlank()) {
                    continue;
                }
                String norm = normalize(name);
                if (pk.contains(norm)) {
                    continue; // 自身主键不是外键
                }
                if (coveredSourceCols.contains(source.getId() + "|" + norm)) {
                    continue;
                }

                String prefix = fkPrefix(name);
                if (prefix == null) {
                    continue; // 不具备 FK 命名形态
                }

                DomainTable target = resolveTargetTable(prefix, byNormName);
                if (target == null || target.getId().equals(source.getId())) {
                    continue;
                }

                String targetCol = pickTargetColumn(prefix, schemas.get(target.getId()));
                if (targetCol == null) {
                    continue; // 目标表无可验证的唯一引用列
                }

                TableRelationship rel = TableRelationship.builder()
                        .domainId(domainId)
                        .sourceTableId(source.getId())
                        .targetTableId(target.getId())
                        .sourceColumns(toJson(List.of(name)))
                        .targetColumns(toJson(List.of(targetCol)))
                        .relationshipType(RelationshipType.MANY_TO_ONE)
                        .joinType(JoinType.INNER_JOIN)
                        .joinCondition(source.getTableName() + "." + name + " = "
                                + target.getTableName() + "." + targetCol)
                        .description("推断外键: " + name + " → " + targetCol)
                        .confidence(0.75)
                        .discoveryMethod(DiscoveryMethod.INFERRED_FK)
                        .semanticLabel(SemanticNaming.relationshipLabel(name))
                        .build();

                String key = RelationshipMetadata.columnPairKey(objectMapper, rel);
                if (coveredPairs.contains(key)) {
                    continue;
                }
                coveredPairs.add(key);
                coveredSourceCols.add(source.getId() + "|" + norm);
                results.add(rel);
                log.info("推断FK: {} (conf=0.75)", rel.getJoinCondition());
            }
        }
        return results;
    }

    /** 提取 FK 命名前缀（snake_case 与 camelCase 两种形态），无形态返回 null。 */
    private String fkPrefix(String name) {
        if (name == null) {
            return null;
        }
        String n = name.trim();
        String lower = n.toLowerCase();
        for (String suffix : new String[]{"_id", "_key", "_code", "_no", "_fk", "_uuid", "_guid", "_ref"}) {
            if (lower.endsWith(suffix)) {
                return safePrefix(n.substring(0, n.length() - suffix.length()));
            }
        }
        for (String suffix : new String[]{"Id", "Key", "Code", "No", "Fk", "Uuid", "Guid", "Ref"}) {
            if (n.endsWith(suffix) && n.length() > suffix.length()) {
                char prev = n.charAt(n.length() - suffix.length() - 1);
                if (Character.isLowerCase(prev) || Character.isDigit(prev)) {
                    return safePrefix(n.substring(0, n.length() - suffix.length()));
                }
            }
        }
        return null;
    }

    private String safePrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return null;
        }
        String np = normalize(prefix);
        return np.isEmpty() ? null : np;
    }

    /** 前缀 → 目标表：精确 > 单复数 > 最短包含匹配。 */
    private DomainTable resolveTargetTable(String prefix, Map<String, DomainTable> byNormName) {
        if (prefix.length() < 3) {
            return null; // 过短前缀易误配
        }
        DomainTable t = byNormName.get(prefix);
        if (t != null) {
            return t;
        }
        t = byNormName.get(prefix + "s");
        if (t != null) {
            return t;
        }
        if (prefix.endsWith("s")) {
            t = byNormName.get(prefix.substring(0, prefix.length() - 1));
            if (t != null) {
                return t;
            }
        }
        String bestName = null;
        DomainTable best = null;
        for (Map.Entry<String, DomainTable> e : byNormName.entrySet()) {
            String tbl = e.getKey();
            if (tbl.contains(prefix) && (bestName == null || tbl.length() < bestName.length())) {
                bestName = tbl;
                best = e.getValue();
            }
        }
        return best;
    }

    /** 目标引用列：目标表主键优先，其次 id / &lt;prefix&gt;_id / &lt;prefix&gt;_uuid，且须唯一。 */
    private String pickTargetColumn(String prefix, TableSchema ts) {
        if (ts == null || ts.getColumns() == null) {
            return null;
        }
        Set<String> pks = new HashSet<>();
        if (ts.getPrimaryKey() != null) {
            for (String p : ts.getPrimaryKey()) {
                pks.add(normalize(p));
            }
        }
        List<String> candidates = new ArrayList<>();
        if (ts.getPrimaryKey() != null) {
            candidates.addAll(ts.getPrimaryKey());
        }
        candidates.add("id");
        candidates.add(prefix + "_id");
        candidates.add(prefix + "_uuid");
        for (String c : candidates) {
            String actual = findColumnName(ts, c);
            if (actual == null) {
                continue;
            }
            boolean unique = pks.contains(normalize(actual)) || isUnique(ts, actual);
            if (unique) {
                return actual;
            }
        }
        return null;
    }

    private String findColumnName(TableSchema ts, String c) {
        if (c == null) {
            return null;
        }
        for (TableSchema.ColumnSchema col : ts.getColumns()) {
            if (col.getName() != null && col.getName().equalsIgnoreCase(c)) {
                return col.getName();
            }
        }
        return null;
    }

    private boolean isUnique(TableSchema ts, String actual) {
        for (TableSchema.ColumnSchema col : ts.getColumns()) {
            if (col.getName() != null && col.getName().equalsIgnoreCase(actual)) {
                return Boolean.TRUE.equals(col.getIsUnique());
            }
        }
        return false;
    }

    private String normalize(String s) {
        if (s == null) {
            return "";
        }
        return s.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }
}
