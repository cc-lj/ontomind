package com.ontomind.tablerelationship.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.connector.model.DataSource;
import com.ontomind.connector.repository.DataSourceRepository;
import com.ontomind.tablerelationship.dto.DomainCreateRequest;
import com.ontomind.tablerelationship.dto.TableImportRequest;
import com.ontomind.tablerelationship.model.BusinessDomain;
import com.ontomind.tablerelationship.model.DomainTable;
import com.ontomind.tablerelationship.model.enums.VersionTriggerType;
import com.ontomind.tablerelationship.repository.BusinessDomainRepository;
import com.ontomind.tablerelationship.repository.DomainTableRepository;
import com.ontomind.tablerelationship.repository.DomainVersionRepository;
import com.ontomind.tablerelationship.repository.TableRelationshipRepository;
import com.ontomind.tablerelationship.service.DomainService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class DomainServiceImpl implements DomainService {

    private final BusinessDomainRepository domainRepository;
    private final DomainTableRepository domainTableRepository;
    private final DomainVersionRepository versionRepository;
    private final TableRelationshipRepository relationshipRepository;
    private final DataSourceRepository dataSourceRepository;
    private final ObjectMapper objectMapper;

    @Override
    @Transactional
    public BusinessDomain createDomain(String tenantId, DomainCreateRequest request) {
        BusinessDomain domain = BusinessDomain.builder()
                .tenantId(tenantId)
                .name(request.getName())
                .description(request.getDescription())
                .build();
        domain = domainRepository.save(domain);
        log.info("业务领域创建成功: {} ({})", domain.getName(), domain.getId());
        return domain;
    }

    @Override
    @Transactional
    public BusinessDomain updateDomain(String domainId, DomainCreateRequest request) {
        BusinessDomain domain = domainRepository.findById(domainId)
                .orElseThrow(() -> new NotFoundException("业务领域", domainId));
        domain.setName(request.getName());
        domain.setDescription(request.getDescription());
        domain = domainRepository.save(domain);
        log.info("业务领域更新成功: {}", domain.getId());
        return domain;
    }

    @Override
    @Transactional
    public void deleteDomain(String domainId) {
        if (!domainRepository.existsById(domainId)) {
            throw new NotFoundException("业务领域", domainId);
        }
        // 级联删除：关系 → 表 → 版本 → 领域
        relationshipRepository.deleteByDomainId(domainId);
        domainTableRepository.deleteByDomainId(domainId);
        versionRepository.findByDomainIdOrderByVersionNumberDesc(domainId)
                .forEach(v -> versionRepository.delete(v));
        domainRepository.deleteById(domainId);
        log.info("业务领域及关联数据已删除: {}", domainId);
    }

    @Override
    public BusinessDomain getDomain(String domainId) {
        return domainRepository.findById(domainId)
                .orElseThrow(() -> new NotFoundException("业务领域", domainId));
    }

    @Override
    public Page<BusinessDomain> listDomains(String tenantId, String keyword, Pageable pageable) {
        if (keyword != null && !keyword.isBlank()) {
            return domainRepository.findByTenantIdAndNameContainingIgnoreCase(tenantId, keyword, pageable);
        }
        return domainRepository.findByTenantIdAndNameContainingIgnoreCase(tenantId, "", pageable);
    }

    @Override
    public List<BusinessDomain> listAllDomains(String tenantId) {
        return domainRepository.findByTenantId(tenantId);
    }

    @Override
    @Transactional
    public List<DomainTable> importTables(String domainId, TableImportRequest request) {
        if (!domainRepository.existsById(domainId)) {
            throw new NotFoundException("业务领域", domainId);
        }

        List<DomainTable> result = new ArrayList<>();
        for (TableImportRequest.TableEntry entry : request.getTables()) {
            // 空 schema 按方言归一化（仅 PG 系 "public"，MySQL 等空串交给下游回退真实库名），
            // 幂等检查与落库用同一个归一化值，避免 null 下 findBy 恒 false 造成重复建行。
            String effectiveSchema = entry.getSchemaName() != null
                    ? entry.getSchemaName()
                    : defaultSchemaName(entry.getDatasourceId());
            Optional<DomainTable> existing = domainTableRepository
                    .findByDomainIdAndDatasourceIdAndSchemaNameAndTableName(
                            domainId, entry.getDatasourceId(), effectiveSchema, entry.getTableName());
            if (existing.isPresent()) {
                result.add(existing.get());
                continue;
            }
            // 验证数据源存在
            if (!dataSourceRepository.existsById(entry.getDatasourceId())) {
                log.warn("数据源 {} 不存在，跳过表 {}", entry.getDatasourceId(), entry.getTableName());
                continue;
            }
            DomainTable dt = DomainTable.builder()
                    .domainId(domainId)
                    .datasourceId(entry.getDatasourceId())
                    .schemaName(effectiveSchema)
                    .tableName(entry.getTableName())
                    .build();
            dt = domainTableRepository.save(dt);
            result.add(dt);
        }
        log.info("领域 {} 引入 {} 张表", domainId, result.size());
        return result;
    }

    /**
     * 空 schema 的方言默认值：仅 PostgreSQL 系默认 "public"（其默认 schema 名）。
     * MySQL/Hive/Oracle/Doris/ClickHouse 等返回空串，交给下游 resolveTableContainer /
     * 各方言 getXxxSchema 回退到真实库名（MySQL 的库名在 catalog），
     * 避免把 PG 的 "public" 错写进 MySQL 表，导致 getColumns('public') 查空、列信息全丢。
     */
    private String defaultSchemaName(String datasourceId) {
        DataSource ds = dataSourceRepository.findById(datasourceId).orElse(null);
        if (ds == null || ds.getConfigJson() == null || ds.getConfigJson().isBlank()) {
            return "";
        }
        try {
            JsonNode config = objectMapper.readTree(ds.getConfigJson());
            String dbType = config.path("dbType").asText("").trim().toLowerCase();
            String url = config.path("url").asText("");
            boolean pgFamily = "postgresql".equals(dbType) || "postgres".equals(dbType)
                    || "gaussdb".equals(dbType) || "opengauss".equals(dbType)
                    || url.startsWith("jdbc:postgresql:")
                    || url.startsWith("jdbc:gaussdb:")
                    || url.startsWith("jdbc:opengauss:");
            return pgFamily ? "public" : "";
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    @Transactional
    public void removeTable(String domainId, String tableId) {
        DomainTable dt = domainTableRepository.findById(tableId)
                .orElseThrow(() -> new NotFoundException("领域表", tableId));
        if (!dt.getDomainId().equals(domainId)) {
            throw new BusinessException("该表不属于指定领域");
        }
        // 删除涉及此表的关系
        List<com.ontomind.tablerelationship.model.TableRelationship> rels = relationshipRepository.findByDomainId(domainId);
        for (var rel : rels) {
            if (rel.getSourceTableId().equals(tableId) || rel.getTargetTableId().equals(tableId)) {
                relationshipRepository.delete(rel);
            }
        }
        domainTableRepository.delete(dt);
        log.info("从领域 {} 移除表 {}", domainId, dt.getTableName());
    }

    @Override
    public List<DomainTable> getDomainTables(String domainId) {
        return domainTableRepository.findByDomainId(domainId);
    }

    @Override
    public List<Map<String, Object>> getDomainSummaries(String tenantId) {
        List<BusinessDomain> domains = domainRepository.findByTenantId(tenantId);
        List<Map<String, Object>> summaries = new ArrayList<>();
        for (BusinessDomain d : domains) {
            List<DomainTable> tables = domainTableRepository.findByDomainId(d.getId());

            // Collect unique datasource names
            Set<String> dsNames = new LinkedHashSet<>();
            for (DomainTable dt : tables) {
                dataSourceRepository.findById(dt.getDatasourceId()).ifPresent(ds -> dsNames.add(ds.getName()));
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("id", d.getId());
            summary.put("name", d.getName());
            summary.put("description", d.getDescription());
            summary.put("tableCount", tables.size());
            summary.put("relationshipCount", relationshipRepository.findByDomainId(d.getId()).size());
            summary.put("dsNames", new ArrayList<>(dsNames));
            summary.put("currentVersionId", d.getCurrentVersionId());
            summary.put("createdAt", d.getCreatedAt());
            summary.put("updatedAt", d.getUpdatedAt());
            summaries.add(summary);
        }
        return summaries;
    }
}
