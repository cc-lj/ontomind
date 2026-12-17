package com.ontomind.tablerelationship.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.service.DataSourceService;
import com.ontomind.tablerelationship.model.DomainTable;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 样本值 join 验证 —— 用「源列采样值是否真实存在于目标列」把猜测变成验证。
 *
 * <p>对置信度较低
 * 的关系（列名匹配 / 推断 FK / LLM），把源列的 DISTINCT 样本值拿去目标列做只读成员探测，
 * 命中越多越可信，就地抬升 confidence 并在 metadata_json 记录验证标记。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JoinVerificationService {

    private final DataSourceService dataSourceService;
    private final ObjectMapper objectMapper;

    public int verify(List<DomainTable> tables, Map<String, TableSchema> schemas,
                      List<TableRelationship> relationships) {
        Map<String, DomainTable> byId = new HashMap<>();
        for (DomainTable t : tables) {
            byId.put(t.getId(), t);
        }

        int verified = 0;
        for (TableRelationship rel : relationships) {
            // 声明 FK 已是事实、手动关系不覆盖；桥接表多对多无直接列，均跳过
            if (rel.getDiscoveryMethod() == DiscoveryMethod.FOREIGN_KEY
                    || rel.getDiscoveryMethod() == DiscoveryMethod.MANUAL
                    || rel.getDiscoveryMethod() == DiscoveryMethod.BRIDGE) {
                continue;
            }
            List<String> srcCols = RelationshipMetadata.parseColumns(objectMapper, rel.getSourceColumns());
            List<String> tgtCols = RelationshipMetadata.parseColumns(objectMapper, rel.getTargetColumns());
            if (srcCols.size() != 1 || tgtCols.size() != 1) {
                continue; // 仅验证单列 join
            }
            DomainTable src = byId.get(rel.getSourceTableId());
            DomainTable tgt = byId.get(rel.getTargetTableId());
            if (src == null || tgt == null) {
                continue;
            }
            TableSchema srcSchema = schemas.get(src.getId());
            List<String> samples = findSamples(srcSchema, srcCols.get(0));
            if (samples == null || samples.isEmpty()) {
                continue;
            }

            int matched = dataSourceService.countMatchingValues(
                    tgt.getDatasourceId(), tgt.getSchemaName(), tgt.getTableName(),
                    tgtCols.get(0), samples);
            if (matched <= 0) {
                continue;
            }

            double ratio = Math.min(1.0, (double) matched / samples.size());
            double cur = rel.getConfidence() == null ? 0.0 : rel.getConfidence();
            rel.setConfidence(Math.min(0.95, Math.max(cur, 0.80 + 0.10 * ratio)));
            RelationshipMetadata.setSampleVerified(objectMapper, rel, matched);
            verified++;
        }
        log.info("样本值验证: {} 条关系命中", verified);
        return verified;
    }

    private List<String> findSamples(TableSchema schema, String column) {
        if (schema == null || schema.getColumns() == null) {
            return null;
        }
        for (TableSchema.ColumnSchema col : schema.getColumns()) {
            if (col.getName() != null && col.getName().equalsIgnoreCase(column)) {
                return col.getSampleValues();
            }
        }
        return null;
    }
}
