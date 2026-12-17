package com.ontomind.tablerelationship.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.tablerelationship.dto.RelationshipCreateRequest;
import com.ontomind.tablerelationship.model.DomainTable;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import com.ontomind.tablerelationship.model.enums.VersionTriggerType;
import com.ontomind.tablerelationship.repository.DomainTableRepository;
import com.ontomind.tablerelationship.repository.DomainVersionRepository;
import com.ontomind.tablerelationship.repository.TableRelationshipRepository;
import com.ontomind.tablerelationship.service.RelationshipMetadata;
import com.ontomind.tablerelationship.service.RelationshipService;
import com.ontomind.tablerelationship.service.YamlSpecService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class RelationshipServiceImpl implements RelationshipService {

    private final TableRelationshipRepository relationshipRepository;
    private final DomainTableRepository domainTableRepository;
    private final DomainVersionRepository versionRepository;
    private final YamlSpecService yamlSpecService;
    private final ObjectMapper objectMapper;

    @Override
    @Transactional
    public TableRelationship createRelationship(String domainId, RelationshipCreateRequest request) {
        // 验证源表和目标表存在且属于同一领域
        DomainTable source = domainTableRepository.findById(request.getSourceTableId())
                .orElseThrow(() -> new NotFoundException("源表", request.getSourceTableId()));
        DomainTable target = domainTableRepository.findById(request.getTargetTableId())
                .orElseThrow(() -> new NotFoundException("目标表", request.getTargetTableId()));
        if (!source.getDomainId().equals(domainId) || !target.getDomainId().equals(domainId)) {
            throw new BusinessException("源表和目标表必须属于同一领域");
        }

        // 检查重复
        Page<TableRelationship> existing = relationshipRepository.findByDomainId(domainId, Pageable.unpaged());
        boolean duplicate = existing.getContent().stream().anyMatch(r ->
                (r.getSourceTableId().equals(request.getSourceTableId())
                        && r.getTargetTableId().equals(request.getTargetTableId()))
                        || (r.getSourceTableId().equals(request.getTargetTableId())
                        && r.getTargetTableId().equals(request.getSourceTableId())));
        if (duplicate) {
            throw new BusinessException(409, "这两个表之间已存在关系，请勿重复创建");
        }

        // Build metadata JSON for business_rule
        String metadataJson = null;
        if (request.getBusinessRule() != null && !request.getBusinessRule().isBlank()) {
            try {
                Map<String, String> meta = new LinkedHashMap<>();
                meta.put("business_rule", request.getBusinessRule());
                metadataJson = objectMapper.writeValueAsString(meta);
            } catch (Exception ignored) {}
        }

        // Get current latest version ID to tag the relationship
        String latestVersionId = versionRepository.findTopByDomainIdOrderByVersionNumberDesc(domainId)
                .map(v -> v.getId()).orElse(null);

        TableRelationship rel = TableRelationship.builder()
                .domainId(domainId)
                .versionId(latestVersionId)
                .sourceTableId(request.getSourceTableId())
                .targetTableId(request.getTargetTableId())
                .sourceColumns(toJson(request.getSourceColumns()))
                .targetColumns(toJson(request.getTargetColumns()))
                .relationshipType(request.getRelationshipType())
                .joinType(request.getJoinType())
                .joinCondition(request.getJoinCondition())
                .description(request.getDescription())
                .confidence(request.getConfidence() != null ? request.getConfidence() : 1.0)
                .discoveryMethod(DiscoveryMethod.MANUAL)
                .semanticLabel(request.getSemanticLabel())
                .metadataJson(metadataJson)
                .build();
        rel = relationshipRepository.save(rel);

        log.info("关系创建成功: {} ({} → {})", rel.getId(), source.getTableName(), target.getTableName());
        return rel;
    }

    @Override
    @Transactional
    public TableRelationship updateRelationship(String relationshipId, RelationshipCreateRequest request) {
        TableRelationship rel = relationshipRepository.findById(relationshipId)
                .orElseThrow(() -> new NotFoundException("关系", relationshipId));

        if (request.getSourceTableId() != null) rel.setSourceTableId(request.getSourceTableId());
        if (request.getTargetTableId() != null) rel.setTargetTableId(request.getTargetTableId());
        if (request.getSourceColumns() != null) rel.setSourceColumns(toJson(request.getSourceColumns()));
        if (request.getTargetColumns() != null) rel.setTargetColumns(toJson(request.getTargetColumns()));
        if (request.getRelationshipType() != null) rel.setRelationshipType(request.getRelationshipType());
        if (request.getJoinType() != null) rel.setJoinType(request.getJoinType());
        if (request.getJoinCondition() != null) rel.setJoinCondition(request.getJoinCondition());
        if (request.getDescription() != null) rel.setDescription(request.getDescription());
        if (request.getConfidence() != null) rel.setConfidence(request.getConfidence());
        if (request.getSemanticLabel() != null) rel.setSemanticLabel(request.getSemanticLabel());

        // Update business_rule in metadata
        if (request.getBusinessRule() != null) {
            try {
                Map<String, String> meta = new LinkedHashMap<>();
                meta.put("business_rule", request.getBusinessRule());
                rel.setMetadataJson(objectMapper.writeValueAsString(meta));
            } catch (Exception ignored) {}
        }

        rel = relationshipRepository.save(rel);
        return rel;
    }

    @Override
    @Transactional
    public void deleteRelationship(String relationshipId, String domainId) {
        TableRelationship rel = relationshipRepository.findById(relationshipId)
                .orElseThrow(() -> new NotFoundException("关系", relationshipId));
        relationshipRepository.delete(rel);
        log.info("关系已删除: {}", relationshipId);
    }

    @Override
    public TableRelationship getRelationship(String relationshipId) {
        return relationshipRepository.findById(relationshipId)
                .orElseThrow(() -> new NotFoundException("关系", relationshipId));
    }

    @Override
    public Page<TableRelationship> listRelationships(String domainId, Pageable pageable) {
        return relationshipRepository.findByDomainId(domainId, pageable);
    }

    @Override
    public Page<TableRelationship> listByMethod(String domainId, DiscoveryMethod method, Pageable pageable) {
        return relationshipRepository.findByDomainIdAndDiscoveryMethod(domainId, method, pageable);
    }

    @Override
    public Page<TableRelationship> listByMinConfidence(String domainId, Double minConfidence, Pageable pageable) {
        return relationshipRepository.findByDomainIdAndConfidenceGreaterThanEqual(domainId, minConfidence, pageable);
    }

    @Override
    public List<TableRelationship> listAllRelationships(String domainId) {
        return relationshipRepository.findByDomainId(domainId);
    }

    @Override
    @Transactional
    public int batchConfirm(List<String> relationshipIds, String domainId) {
        int count = 0;
        for (String id : relationshipIds) {
            relationshipRepository.findById(id).ifPresent(rel -> {
                if (rel.getDomainId().equals(domainId)) {
                    rel.setConfidence(1.0);
                    relationshipRepository.save(rel);
                }
            });
            count++;
        }
        return count;
    }

    @Override
    @Transactional
    public int batchDelete(List<String> relationshipIds, String domainId) {
        int count = 0;
        for (String id : relationshipIds) {
            if (relationshipRepository.existsById(id)) {
                TableRelationship rel = relationshipRepository.findById(id).orElse(null);
                if (rel != null && rel.getDomainId().equals(domainId)) {
                    relationshipRepository.delete(rel);
                    count++;
                }
            }
        }
        return count;
    }

    @Override
    public Map<String, Object> getRelationshipDetail(String relationshipId) {
        TableRelationship rel = getRelationship(relationshipId);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("id", rel.getId());
        detail.put("domainId", rel.getDomainId());
        detail.put("sourceTableId", rel.getSourceTableId());
        detail.put("targetTableId", rel.getTargetTableId());

        // Resolve table names
        domainTableRepository.findById(rel.getSourceTableId()).ifPresent(dt -> {
            detail.put("sourceTableName", dt.getTableName());
            detail.put("sourceSchemaName", dt.getSchemaName());
            detail.put("sourceDatasourceId", dt.getDatasourceId());
        });
        domainTableRepository.findById(rel.getTargetTableId()).ifPresent(dt -> {
            detail.put("targetTableName", dt.getTableName());
            detail.put("targetSchemaName", dt.getSchemaName());
            detail.put("targetDatasourceId", dt.getDatasourceId());
        });

        detail.put("sourceColumns", parseJsonArray(rel.getSourceColumns()));
        detail.put("targetColumns", parseJsonArray(rel.getTargetColumns()));
        detail.put("relationshipType", rel.getRelationshipType() != null ? rel.getRelationshipType().name() : null);
        detail.put("joinType", rel.getJoinType() != null ? rel.getJoinType().name() : null);
        detail.put("joinCondition", rel.getJoinCondition());
        detail.put("description", rel.getDescription());
        detail.put("confidence", rel.getConfidence());
        detail.put("discoveryMethod", rel.getDiscoveryMethod() != null ? rel.getDiscoveryMethod().name() : null);
        detail.put("semanticLabel", rel.getSemanticLabel());
        detail.put("isDefaultJoin", RelationshipMetadata.isDefaultJoin(objectMapper, rel));
        detail.put("metadataJson", rel.getMetadataJson());
        detail.put("createdAt", rel.getCreatedAt());
        detail.put("updatedAt", rel.getUpdatedAt());
        return detail;
    }

    // ====== helpers ======

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> parseJsonArray(String json) {
        try {
            return objectMapper.readValue(json, List.class);
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }
}
