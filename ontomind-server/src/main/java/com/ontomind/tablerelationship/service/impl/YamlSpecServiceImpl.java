package com.ontomind.tablerelationship.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.connector.model.DataSource;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.repository.DataSourceRepository;
import com.ontomind.connector.service.DataSourceService;
import com.ontomind.tablerelationship.dto.YamlImportResult;
import com.ontomind.tablerelationship.model.*;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import com.ontomind.tablerelationship.model.enums.JoinType;
import com.ontomind.tablerelationship.model.enums.RelationshipType;
import com.ontomind.tablerelationship.model.enums.VersionTriggerType;
import com.ontomind.tablerelationship.repository.*;
import com.ontomind.tablerelationship.service.RelationshipMetadata;
import com.ontomind.tablerelationship.service.YamlSpecService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Slf4j
@Service
@RequiredArgsConstructor
public class YamlSpecServiceImpl implements YamlSpecService {

    private static final String OSSIE_VERSION = "0.2.0.dev0";
    private static final String VENDOR_NAME = "ONTOMIND";
    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");

    private final BusinessDomainRepository domainRepository;
    private final DomainVersionRepository versionRepository;
    private final DomainTableRepository domainTableRepository;
    private final TableRelationshipRepository relationshipRepository;
    private final DataSourceRepository dataSourceRepository;
    private final DataSourceService dataSourceService;
    private final ObjectMapper objectMapper;

    private final YAMLMapper yamlMapper = YAMLMapper.builder().build();

    // ========================================================================
    // YAML Export
    // ========================================================================

    @Override
    public String exportToYaml(String domainId, String tenantId) {
        BusinessDomain domain = domainRepository.findById(domainId)
                .orElseThrow(() -> new NotFoundException("业务领域", domainId));
        List<DomainTable> tables = domainTableRepository.findByDomainId(domainId);
        List<TableRelationship> relationships = relationshipRepository.findByDomainId(domainId);
        return buildYaml(domain, tables, relationships, tenantId);
    }

    @Override
    public String exportVersionToYaml(String domainId, String versionId) {
        DomainVersion version = versionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("版本", versionId));
        if (version.getYamlFullSnapshot() != null) {
            return version.getYamlFullSnapshot();
        }
        // Fallback: regenerate from current data
        return exportToYaml(domainId, null);
    }

    private String buildYaml(BusinessDomain domain, List<DomainTable> tables,
                             List<TableRelationship> relationships, String tenantId) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", OSSIE_VERSION);

        // Build datasource mappings
        Map<String, DataSource> dsCache = new HashMap<>();
        List<Map<String, Object>> dsMappings = new ArrayList<>();
        List<Map<String, Object>> datasets = new ArrayList<>();

        for (DomainTable dt : tables) {
            DataSource ds = dsCache.computeIfAbsent(dt.getDatasourceId(),
                    id -> dataSourceRepository.findById(id).orElse(null));
            String dsName = ds != null ? ds.getName() : dt.getDatasourceId();
            String dsType = ds != null && ds.getType() != null ? ds.getType().name().toLowerCase() : "unknown";

            // DataSource mapping entry
            String sourceRef = dt.getDatasourceId() + "." + (dt.getSchemaName() != null ? dt.getSchemaName() + "." : "") + dt.getTableName();
            Map<String, Object> mapping = new LinkedHashMap<>();
            mapping.put("dataset_ref", dt.getTableName());
            mapping.put("datasource_id", dt.getDatasourceId());
            mapping.put("datasource_name", dsName);
            mapping.put("datasource_type", dsType);
            mapping.put("schema", dt.getSchemaName() != null ? dt.getSchemaName() : "public");
            mapping.put("table", dt.getTableName());
            dsMappings.add(mapping);

            // Build dataset entry
            Map<String, Object> dataset = new LinkedHashMap<>();
            dataset.put("name", dt.getTableName());
            dataset.put("source", sourceRef);
            dataset.put("description", dsName + " - " + dt.getTableName());

            // Build fields from TableSchema
            try {
                TableSchema schema = dataSourceService.getTableSchema(dt.getDatasourceId(),
                        dt.getSchemaName(), dt.getTableName());
                if (schema != null) {
                    // Primary key
                    if (schema.getPrimaryKey() != null && !schema.getPrimaryKey().isEmpty()) {
                        dataset.put("primary_key", schema.getPrimaryKey());
                    }
                    // Fields
                    if (schema.getColumns() != null) {
                        List<Map<String, Object>> fields = new ArrayList<>();
                        for (var col : schema.getColumns()) {
                            Map<String, Object> field = new LinkedHashMap<>();
                            field.put("name", col.getName());
                            Map<String, Object> expr = new LinkedHashMap<>();
                            List<Map<String, String>> dialects = new ArrayList<>();
                            Map<String, String> dialectExpr = new LinkedHashMap<>();
                            dialectExpr.put("dialect", "ANSI_SQL");
                            dialectExpr.put("expression", col.getName());
                            dialects.add(dialectExpr);
                            expr.put("dialects", dialects);
                            field.put("expression", expr);
                            if (col.getComment() != null && !col.getComment().isEmpty()) {
                                field.put("description", col.getComment());
                            }
                            if (col.getType() != null) {
                                field.put("datatype", col.getType());
                            }
                            fields.add(field);
                        }
                        dataset.put("fields", fields);
                    }
                }
            } catch (Exception e) {
                log.warn("Failed to get schema for table {} in datasource {}: {}",
                        dt.getTableName(), dt.getDatasourceId(), e.getMessage());
            }

            datasets.add(dataset);
        }

        // ONTOMIND custom extension on semantic_model
        Map<String, Object> ontoExt = new LinkedHashMap<>();
        ontoExt.put("vendor_name", VENDOR_NAME);
        Map<String, Object> extData = new LinkedHashMap<>();
        extData.put("datasource_mappings", dsMappings);
        extData.put("domain_version", "v" + (versionRepository.findTopByDomainIdOrderByVersionNumberDesc(domain.getId())
                .map(v -> v.getVersionNumber()).orElse(0)));
        extData.put("updated", LocalDateTime.now().format(TS_FORMAT));
        ontoExt.put("data", safeJson(extData));
        List<Map<String, Object>> topExtensions = new ArrayList<>();
        topExtensions.add(ontoExt);

        // Build relationships
        List<Map<String, Object>> rels = new ArrayList<>();
        // Pre-build domain table id -> name map
        Map<String, String> tableIdToName = tables.stream()
                .collect(Collectors.toMap(DomainTable::getId, DomainTable::getTableName));

        for (TableRelationship r : relationships) {
            Map<String, Object> rel = new LinkedHashMap<>();
            rel.put("name", makeRelName(r, tableIdToName));

            String fromTable = tableIdToName.getOrDefault(r.getSourceTableId(), r.getSourceTableId());
            String toTable = tableIdToName.getOrDefault(r.getTargetTableId(), r.getTargetTableId());
            rel.put("from", fromTable);
            rel.put("to", toTable);

            try {
                rel.put("from_columns", objectMapper.readTree(r.getSourceColumns()));
            } catch (Exception e) {
                rel.put("from_columns", r.getSourceColumns());
            }
            try {
                rel.put("to_columns", objectMapper.readTree(r.getTargetColumns()));
            } catch (Exception e) {
                rel.put("to_columns", r.getTargetColumns());
            }

            // ai_context
            Map<String, Object> aiCtx = new LinkedHashMap<>();
            if (r.getDescription() != null) {
                aiCtx.put("instructions", r.getDescription());
            }
            if (r.getSemanticLabel() != null) {
                aiCtx.put("synonyms", Collections.singletonList(r.getSemanticLabel()));
            }
            if (!aiCtx.isEmpty()) {
                rel.put("ai_context", aiCtx);
            }

            // ONTOMIND custom_extensions on relationship
            Map<String, Object> relExtMeta = new LinkedHashMap<>();
            relExtMeta.put("join_type", r.getJoinType() != null ? r.getJoinType().name() : "INNER_JOIN");
            if (r.getJoinCondition() != null) {
                relExtMeta.put("join_condition", r.getJoinCondition());
            }
            relExtMeta.put("confidence", r.getConfidence());
            relExtMeta.put("discovery_method", r.getDiscoveryMethod() != null ? r.getDiscoveryMethod().name() : "MANUAL");
            relExtMeta.put("relationship_type", r.getRelationshipType() != null ? r.getRelationshipType().name() : "ONE_TO_MANY");
            if (r.getSemanticLabel() != null) {
                relExtMeta.put("semantic_label", r.getSemanticLabel());
            }
            if (r.getMetadataJson() != null) {
                try {
                    Map<String, Object> meta = objectMapper.readValue(r.getMetadataJson(),
                            new TypeReference<Map<String, Object>>() {});
                    relExtMeta.putAll(meta);
                } catch (Exception ignored) {}
            }
            Map<String, Object> relExt = new LinkedHashMap<>();
            relExt.put("vendor_name", VENDOR_NAME);
            relExt.put("data", safeJson(relExtMeta));
            rel.put("custom_extensions", Collections.singletonList(relExt));

            rels.add(rel);
        }

        // Semantic model
        Map<String, Object> semanticModel = new LinkedHashMap<>();
        semanticModel.put("name", domain.getName());
        semanticModel.put("description", domain.getDescription() != null ? domain.getDescription() : "");
        semanticModel.put("custom_extensions", topExtensions);
        semanticModel.put("datasets", datasets);
        semanticModel.put("relationships", rels);
        semanticModel.put("metrics", Collections.emptyList());

        root.put("semantic_model", Collections.singletonList(semanticModel));

        try {
            return yamlMapper.writeValueAsString(root);
        } catch (Exception e) {
            throw new BusinessException("YAML 序列化失败: " + e.getMessage());
        }
    }

    private String makeRelName(TableRelationship r, Map<String, String> idToName) {
        String from = idToName.getOrDefault(r.getSourceTableId(), r.getSourceTableId());
        String to = idToName.getOrDefault(r.getTargetTableId(), r.getTargetTableId());
        if (r.getSemanticLabel() != null && !r.getSemanticLabel().isEmpty()) {
            return from + "_" + to + "_" + sanitizeNamePart(r.getSemanticLabel());
        }
        return from + "_to_" + to;
    }

    /** 关系名中的语义标签部分：·、空格等非字母数字/中文统一为下划线，保证 name 可作文件名与稳定匹配键。 */
    private String sanitizeNamePart(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("[^A-Za-z0-9\\u4e00-\\u9fa5]+", "_").replaceAll("^_+|_+$", "");
    }

    private String safeJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    // ========================================================================
    // Single Markdown Export
    // ========================================================================

    @Override
    public String exportToMarkdown(String domainId, String tenantId) {
        BusinessDomain domain = domainRepository.findById(domainId)
                .orElseThrow(() -> new NotFoundException("业务领域", domainId));
        List<DomainTable> tables = domainTableRepository.findByDomainId(domainId);
        List<TableRelationship> relationships = relationshipRepository.findByDomainId(domainId);
        return buildSingleMarkdown(domain, tables, relationships);
    }

    @Override
    public String exportVersionToMarkdown(String domainId, String versionId) {
        DomainVersion version = versionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("版本", versionId));
        BusinessDomain domain = domainRepository.findById(domainId)
                .orElseThrow(() -> new NotFoundException("业务领域", domainId));
        List<DomainTable> tables = domainTableRepository.findByDomainId(domainId);
        List<TableRelationship> rels = relationshipRepository.findByVersionId(versionId);
        if (rels.isEmpty()) rels = relationshipRepository.findByDomainId(domainId);
        return buildSingleMarkdown(domain, tables, rels);
    }

    private String buildSingleMarkdown(BusinessDomain domain, List<DomainTable> tables,
                                       List<TableRelationship> relationships) {
        Map<String, String> tableIdToName = tables.stream()
                .collect(Collectors.toMap(DomainTable::getId, DomainTable::getTableName));

        Map<String, String> dsNameCache = new HashMap<>();
        for (DomainTable dt : tables) {
            if (!dsNameCache.containsKey(dt.getDatasourceId())) {
                DataSource ds = dataSourceRepository.findById(dt.getDatasourceId()).orElse(null);
                dsNameCache.put(dt.getDatasourceId(), ds != null ? ds.getName() : dt.getDatasourceId());
            }
        }

        StringBuilder sb = new StringBuilder();

        // === OKF Frontmatter ===
        // All metadata is deterministic (from DB), no LLM generation needed.
        // Per-relationship semantic labels/descriptions are already produced by LLM during discovery.
        long fkCount = relationships.stream().filter(r -> r.getDiscoveryMethod() == DiscoveryMethod.FOREIGN_KEY).count();
        long colCount = relationships.stream().filter(r -> r.getDiscoveryMethod() == DiscoveryMethod.COLUMN_MATCH).count();
        long inferredFkCount = relationships.stream().filter(r -> r.getDiscoveryMethod() == DiscoveryMethod.INFERRED_FK).count();
        long bridgeCount = relationships.stream().filter(r -> r.getDiscoveryMethod() == DiscoveryMethod.BRIDGE).count();
        long llmCount = relationships.stream().filter(r -> r.getDiscoveryMethod() == DiscoveryMethod.LLM_SEMANTIC).count();
        long manualCount = relationships.stream().filter(r -> r.getDiscoveryMethod() == DiscoveryMethod.MANUAL).count();

        sb.append("---\n");
        sb.append("okf_version: \"0.1\"\n");
        sb.append("ossie_version: \"").append(OSSIE_VERSION).append("\"\n");
        sb.append("type: Semantic Model\n");
        sb.append("vendor: ").append(VENDOR_NAME).append("\n");
        sb.append("title: \"").append(domain.getName()).append("\"\n");
        sb.append("description: \"").append(domain.getDescription() != null ? domain.getDescription() : domain.getName() + " 领域多表关系语义模型").append("\"\n");
        sb.append("created: ").append(domain.getCreatedAt() != null ? domain.getCreatedAt().format(TS_FORMAT) : "").append("\n");
        sb.append("updated: ").append(LocalDateTime.now().format(TS_FORMAT)).append("\n");
        sb.append("domain_id: \"").append(domain.getId()).append("\"\n");
        sb.append("tags: [table-relationship, semantic-model, ontomind]\n");
        sb.append("statistics:\n");
        sb.append("  tables: ").append(tables.size()).append("\n");
        sb.append("  relationships: ").append(relationships.size()).append("\n");
        sb.append("  by_method:\n");
        sb.append("    foreign_key: ").append(fkCount).append("\n");
        sb.append("    column_match: ").append(colCount).append("\n");
        sb.append("    inferred_fk: ").append(inferredFkCount).append("\n");
        sb.append("    bridge: ").append(bridgeCount).append("\n");
        sb.append("    llm_semantic: ").append(llmCount).append("\n");
        sb.append("    manual: ").append(manualCount).append("\n");
        sb.append("---\n\n");

        // Header / Overview
        sb.append("# ").append(domain.getName()).append(" — 多表关系语义\n\n");
        if (domain.getDescription() != null && !domain.getDescription().isEmpty()) {
            sb.append("> ").append(domain.getDescription()).append("\n\n");
        }
        sb.append("---\n\n");

        // DataSource Mappings table
        sb.append("## 数据源映射\n\n");
        sb.append("| 数据集 | 数据源 | Schema | 表 |\n");
        sb.append("|--------|--------|--------|-----|\n");
        for (DomainTable dt : tables) {
            sb.append("| ").append(dt.getTableName())
                    .append(" | ").append(dsNameCache.getOrDefault(dt.getDatasourceId(), dt.getDatasourceId()))
                    .append(" | ").append(dt.getSchemaName() != null ? dt.getSchemaName() : "public")
                    .append(" | ").append(dt.getTableName()).append(" |\n");
        }
        sb.append("\n");

        // Datasets section
        sb.append("## 数据集详情\n\n");
        for (DomainTable dt : tables) {
            sb.append("### ").append(dt.getTableName()).append("\n\n");
            sb.append("- **数据源**: ").append(dsNameCache.getOrDefault(dt.getDatasourceId(), dt.getDatasourceId())).append("\n");
            sb.append("- **Schema**: ").append(dt.getSchemaName() != null ? dt.getSchemaName() : "public").append("\n\n");

            sb.append("| 列名 | 类型 | 描述 |\n");
            sb.append("|------|------|------|\n");
            try {
                TableSchema schema = dataSourceService.getTableSchema(dt.getDatasourceId(), dt.getSchemaName(), dt.getTableName());
                if (schema != null && schema.getColumns() != null) {
                    for (var col : schema.getColumns()) {
                        sb.append("| `").append(col.getName()).append("` | ")
                                .append(col.getType() != null ? col.getType() : "").append(" | ")
                                .append(col.getComment() != null ? col.getComment() : "").append(" |\n");
                    }
                }
            } catch (Exception e) {
                sb.append("| — | — | Schema 获取失败: ").append(e.getMessage()).append(" |\n");
            }

            // Related relationships for this table
            List<String> fromRels = new ArrayList<>();
            List<String> toRels = new ArrayList<>();
            for (TableRelationship r : relationships) {
                if (dt.getId().equals(r.getSourceTableId())) {
                    String tgt = tableIdToName.getOrDefault(r.getTargetTableId(), r.getTargetTableId());
                    fromRels.add(tgt);
                }
                if (dt.getId().equals(r.getTargetTableId())) {
                    String src = tableIdToName.getOrDefault(r.getSourceTableId(), r.getSourceTableId());
                    toRels.add(src);
                }
            }
            if (!toRels.isEmpty() || !fromRels.isEmpty()) {
                sb.append("\n**关联关系:**\n");
                if (!toRels.isEmpty()) {
                    sb.append("- 被引用 (from): ").append(String.join(", ", toRels)).append("\n");
                }
                if (!fromRels.isEmpty()) {
                    sb.append("- 引用 (to): ").append(String.join(", ", fromRels)).append("\n");
                }
            }
            sb.append("\n");
        }

        // Relationships section
        sb.append("## 关系详情\n\n");
        if (relationships.isEmpty()) {
            sb.append("暂无关系。\n\n");
        } else {
            sb.append("| 名称 | From | To | 方法 | 置信度 | 连接类型 |\n");
            sb.append("|------|------|----|------|--------|----------|\n");
            for (TableRelationship r : relationships) {
                String fromName = tableIdToName.getOrDefault(r.getSourceTableId(), r.getSourceTableId());
                String toName = tableIdToName.getOrDefault(r.getTargetTableId(), r.getTargetTableId());
                String relName = r.getSemanticLabel() != null && !r.getSemanticLabel().isEmpty()
                        ? r.getSemanticLabel() : (fromName + " → " + toName);
                sb.append("| ").append(relName)
                        .append(" | ").append(fromName)
                        .append(" | ").append(toName)
                        .append(" | ").append(r.getDiscoveryMethod() != null ? r.getDiscoveryMethod().name() : "MANUAL")
                        .append(" | ").append(String.format("%.2f", r.getConfidence()))
                        .append(" | ").append(r.getJoinType() != null ? r.getJoinType().name() : "INNER_JOIN")
                        .append(" |\n");
            }
            sb.append("\n");

            // Detailed relationships
            for (TableRelationship r : relationships) {
                String fromName = tableIdToName.getOrDefault(r.getSourceTableId(), r.getSourceTableId());
                String toName = tableIdToName.getOrDefault(r.getTargetTableId(), r.getTargetTableId());
                String relName = r.getSemanticLabel() != null && !r.getSemanticLabel().isEmpty()
                        ? r.getSemanticLabel() : (fromName + " → " + toName);

                sb.append("### ").append(relName).append("\n\n");
                sb.append("| 属性 | 值 |\n");
                sb.append("|------|-----|\n");
                sb.append("| From | ").append(fromName).append(" |\n");
                sb.append("| To | ").append(toName).append(" |\n");
                sb.append("| 连接类型 | `").append(r.getJoinType() != null ? r.getJoinType().name() : "INNER_JOIN").append("` |\n");
                if (r.getJoinCondition() != null) {
                    sb.append("| 连接条件 | `").append(r.getJoinCondition()).append("` |\n");
                }
                sb.append("| 置信度 | ").append(String.format("%.0f%%", r.getConfidence() * 100)).append(" |\n");
                sb.append("| 发现方法 | `").append(r.getDiscoveryMethod() != null ? r.getDiscoveryMethod().name() : "MANUAL").append("` |\n");
                if (r.getSemanticLabel() != null) {
                    sb.append("| 语义标签 | `").append(r.getSemanticLabel()).append("` |\n");
                }
                if (r.getDescription() != null && !r.getDescription().isEmpty()) {
                    sb.append("\n**说明:** ").append(r.getDescription()).append("\n");
                }
                sb.append("\n");
            }
        }

        // Footer
        sb.append("---\n\n");
        sb.append("*由 ONTOMIND 多表关系发现引擎生成，兼容 Apache OSSIE v").append(OSSIE_VERSION).append("*\n");

        return sb.toString();
    }

    // ========================================================================
    // OKF Markdown Bundle Export
    // ========================================================================

    @Override
    public byte[] exportToOkfBundle(String domainId, String tenantId) {
        BusinessDomain domain = domainRepository.findById(domainId)
                .orElseThrow(() -> new NotFoundException("业务领域", domainId));
        List<DomainTable> tables = domainTableRepository.findByDomainId(domainId);
        List<TableRelationship> relationships = relationshipRepository.findByDomainId(domainId);
        return buildOkfBundle(domain, tables, relationships);
    }

    @Override
    public byte[] exportVersionToOkfBundle(String domainId, String versionId) {
        DomainVersion version = versionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("版本", versionId));
        if (version.getYamlFullSnapshot() != null) {
            // Use the snapshot for OKF export
            BusinessDomain domain = domainRepository.findById(domainId)
                    .orElseThrow(() -> new NotFoundException("业务领域", domainId));
            List<DomainTable> tables = domainTableRepository.findByDomainId(domainId);
            List<TableRelationship> rels = relationshipRepository.findByVersionId(versionId);
            return buildOkfBundle(domain, tables, rels.isEmpty() ? relationshipRepository.findByDomainId(domainId) : rels);
        }
        return exportToOkfBundle(domainId, null);
    }

    private byte[] buildOkfBundle(BusinessDomain domain, List<DomainTable> tables,
                                  List<TableRelationship> relationships) {
        Map<String, String> tableIdToName = tables.stream()
                .collect(Collectors.toMap(DomainTable::getId, DomainTable::getTableName));

        try (ByteArrayOutputStream bos = new ByteArrayOutputStream();
             ZipOutputStream zos = new ZipOutputStream(bos)) {

            // Datasource name cache
            Map<String, String> dsNameCache = new HashMap<>();
            for (DomainTable dt : tables) {
                if (!dsNameCache.containsKey(dt.getDatasourceId())) {
                    DataSource ds = dataSourceRepository.findById(dt.getDatasourceId()).orElse(null);
                    dsNameCache.put(dt.getDatasourceId(), ds != null ? ds.getName() : dt.getDatasourceId());
                }
            }

            // index.md
            zos.putNextEntry(new ZipEntry("index.md"));
            zos.write(buildIndexMd(domain, tables, relationships, dsNameCache).getBytes("UTF-8"));
            zos.closeEntry();

            // datasets/index.md
            zos.putNextEntry(new ZipEntry("datasets/index.md"));
            zos.write(buildDatasetsIndexMd(tables).getBytes("UTF-8"));
            zos.closeEntry();

            // datasets/<name>.md
            for (DomainTable dt : tables) {
                zos.putNextEntry(new ZipEntry("datasets/" + dt.getTableName() + ".md"));
                zos.write(buildDatasetMd(dt, relationships, tableIdToName, dsNameCache).getBytes("UTF-8"));
                zos.closeEntry();
            }

            // relationships/index.md
            zos.putNextEntry(new ZipEntry("relationships/index.md"));
            zos.write(buildRelationshipsIndexMd(relationships, tableIdToName).getBytes("UTF-8"));
            zos.closeEntry();

            // relationships/<name>.md
            for (TableRelationship r : relationships) {
                String fromName = tableIdToName.getOrDefault(r.getSourceTableId(), r.getSourceTableId());
                String toName = tableIdToName.getOrDefault(r.getTargetTableId(), r.getTargetTableId());
                String relName = makeRelName(r, tableIdToName);
                zos.putNextEntry(new ZipEntry("relationships/" + relName + ".md"));
                zos.write(buildRelationshipMd(r, fromName, toName).getBytes("UTF-8"));
                zos.closeEntry();
            }

            zos.finish();
            return bos.toByteArray();
        } catch (Exception e) {
            throw new BusinessException("OKF Bundle 生成失败: " + e.getMessage());
        }
    }

    private String buildIndexMd(BusinessDomain domain, List<DomainTable> tables,
                                List<TableRelationship> relationships, Map<String, String> dsNameCache) {
        StringBuilder sb = new StringBuilder();
        sb.append("---\n");
        sb.append("okf_version: \"0.1\"\n");
        sb.append("ossie_version: \"").append(OSSIE_VERSION).append("\"\n");
        sb.append("type: Semantic Model\n");
        sb.append("title: ").append(domain.getName()).append("\n");
        sb.append("description: ").append(domain.getDescription() != null ? domain.getDescription() : "").append("\n");
        sb.append("tags: [table-relationship, onto-mind]\n");
        sb.append("timestamp: ").append(LocalDateTime.now().format(TS_FORMAT)).append("\n");
        sb.append("---\n\n");

        sb.append("# ").append(domain.getName()).append(" — 语义模型总览\n\n");
        if (domain.getDescription() != null && !domain.getDescription().isEmpty()) {
            sb.append(domain.getDescription()).append("\n\n");
        }

        sb.append("## DataSource Mappings\n\n");
        sb.append("| Dataset | DataSource ID | Name | Schema | Table |\n");
        sb.append("|---------|:---:|------|--------|-------|\n");
        for (DomainTable dt : tables) {
            sb.append("| [").append(dt.getTableName()).append("](datasets/").append(dt.getTableName()).append(".md) | ")
                    .append(dt.getDatasourceId()).append(" | ")
                    .append(dsNameCache.getOrDefault(dt.getDatasourceId(), dt.getDatasourceId())).append(" | ")
                    .append(dt.getSchemaName() != null ? dt.getSchemaName() : "public").append(" | ")
                    .append(dt.getTableName()).append(" |\n");
        }
        sb.append("\n## Contents\n\n### Datasets\n");
        for (DomainTable dt : tables) {
            sb.append("* [").append(dt.getTableName()).append("](datasets/").append(dt.getTableName()).append(".md)\n");
        }

        sb.append("\n### Relationships\n");
        Map<String, String> tidToName = tables.stream()
                .collect(Collectors.toMap(DomainTable::getId, DomainTable::getTableName));
        for (TableRelationship r : relationships) {
            String fromName = tidToName.getOrDefault(r.getSourceTableId(), r.getSourceTableId());
            String toName = tidToName.getOrDefault(r.getTargetTableId(), r.getTargetTableId());
            String relName = makeRelName(r, tidToName);
            sb.append("* [").append(relName).append("](relationships/").append(relName).append(".md) — ")
                    .append(fromName).append(" → ").append(toName)
                    .append(" (").append(r.getDiscoveryMethod() != null ? r.getDiscoveryMethod().name() : "MANUAL").append(", ")
                    .append(String.format("%.2f", r.getConfidence())).append(")\n");
        }
        return sb.toString();
    }

    private String buildDatasetsIndexMd(List<DomainTable> tables) {
        StringBuilder sb = new StringBuilder();
        sb.append("---\ntype: Index\ntitle: Datasets\ndescription: 数据集目录\n---\n\n");
        sb.append("# Datasets\n\n");
        for (DomainTable dt : tables) {
            sb.append("* [").append(dt.getTableName()).append("](").append(dt.getTableName()).append(".md)\n");
        }
        return sb.toString();
    }

    private String buildDatasetMd(DomainTable dt, List<TableRelationship> relationships,
                                  Map<String, String> tableIdToName, Map<String, String> dsNameCache) {
        StringBuilder sb = new StringBuilder();
        sb.append("---\n");
        sb.append("type: Dataset\n");
        sb.append("title: ").append(dt.getTableName()).append("\n");
        sb.append("resource: ").append(dt.getDatasourceId()).append(".").append(
                dt.getSchemaName() != null ? dt.getSchemaName() : "public").append(".").append(dt.getTableName()).append("\n");
        sb.append("timestamp: ").append(LocalDateTime.now().format(TS_FORMAT)).append("\n");
        sb.append("---\n\n");

        sb.append("# Schema\n\n");
        sb.append("| Column | Type | Description |\n");
        sb.append("|--------|------|-------------|\n");
        try {
            TableSchema schema = dataSourceService.getTableSchema(dt.getDatasourceId(), dt.getSchemaName(), dt.getTableName());
            if (schema != null && schema.getColumns() != null) {
                for (var col : schema.getColumns()) {
                    sb.append("| `").append(col.getName()).append("` | ")
                            .append(col.getType() != null ? col.getType() : "").append(" | ")
                            .append(col.getComment() != null ? col.getComment() : "").append(" |\n");
                }
            }
        } catch (Exception e) {
            sb.append("| — | — | Schema 获取失败: ").append(e.getMessage()).append(" |\n");
        }
        sb.append("\n## Related\n\n");

        // Relationships where this is `from` (many side)
        List<String> fromRels = new ArrayList<>();
        List<String> toRels = new ArrayList<>();
        for (TableRelationship r : relationships) {
            if (dt.getId().equals(r.getSourceTableId())) {
                String tgt = tableIdToName.getOrDefault(r.getTargetTableId(), r.getTargetTableId());
                fromRels.add(tgt);
            }
            if (dt.getId().equals(r.getTargetTableId())) {
                String src = tableIdToName.getOrDefault(r.getSourceTableId(), r.getSourceTableId());
                toRels.add(src);
            }
        }
        if (!toRels.isEmpty()) {
            sb.append("- **Referenced by (from side)**: ").append(String.join(", ", toRels)).append("\n");
        }
        if (!fromRels.isEmpty()) {
            sb.append("- **References (to side)**: ").append(String.join(", ", fromRels)).append("\n");
        }
        return sb.toString();
    }

    private String buildRelationshipsIndexMd(List<TableRelationship> relationships,
                                             Map<String, String> tableIdToName) {
        StringBuilder sb = new StringBuilder();
        sb.append("---\ntype: Index\ntitle: Relationships\ndescription: 关系目录\n---\n\n");
        sb.append("# Relationships\n\n");
        sb.append("| Name | From | To | Method | Confidence |\n");
        sb.append("|------|------|----|--------|------------|\n");
        for (TableRelationship r : relationships) {
            String fromName = tableIdToName.getOrDefault(r.getSourceTableId(), r.getSourceTableId());
            String toName = tableIdToName.getOrDefault(r.getTargetTableId(), r.getTargetTableId());
            String relName = makeRelName(r, tableIdToName);
            sb.append("| [").append(relName).append("](").append(relName).append(".md) | ")
                    .append(fromName).append(" | ").append(toName).append(" | ")
                    .append(r.getDiscoveryMethod() != null ? r.getDiscoveryMethod().name() : "MANUAL").append(" | ")
                    .append(String.format("%.2f", r.getConfidence())).append(" |\n");
        }
        return sb.toString();
    }

    private String buildRelationshipMd(TableRelationship r, String fromName, String toName) {
        StringBuilder sb = new StringBuilder();
        sb.append("---\n");
        sb.append("type: Relationship\n");
        String relName = r.getSemanticLabel() != null ? r.getSemanticLabel() : (fromName + "_to_" + toName);
        sb.append("title: ").append(relName).append("\n");
        sb.append("description: ").append(r.getDescription() != null ? r.getDescription() : "").append("\n");
        sb.append("tags: [").append(r.getDiscoveryMethod() != null ? r.getDiscoveryMethod().name().toLowerCase() : "manual").append("]\n");
        sb.append("timestamp: ").append(r.getCreatedAt() != null ? r.getCreatedAt().format(TS_FORMAT) : LocalDateTime.now().format(TS_FORMAT)).append("\n");
        sb.append("from: ").append(fromName).append("\n");
        sb.append("to: ").append(toName).append("\n");
        sb.append("join_type: ").append(r.getJoinType() != null ? r.getJoinType().name() : "INNER_JOIN").append("\n");
        if (r.getJoinCondition() != null) {
            sb.append("join_condition: ").append(r.getJoinCondition()).append("\n");
        }
        sb.append("confidence: ").append(String.format("%.2f", r.getConfidence())).append("\n");
        sb.append("discovery_method: ").append(r.getDiscoveryMethod() != null ? r.getDiscoveryMethod().name() : "MANUAL").append("\n");
        if (r.getSemanticLabel() != null) {
            sb.append("semantic_label: ").append(r.getSemanticLabel()).append("\n");
        }
        sb.append("---\n\n");

        sb.append("# ").append(relName).append("\n\n");
        sb.append("- **From** (many): [").append(fromName).append("](../datasets/").append(fromName).append(".md)\n");
        sb.append("- **To** (one): [").append(toName).append("](../datasets/").append(toName).append(".md)\n\n");

        sb.append("## Join Details\n\n");
        sb.append("| Property | Value |\n|----------|-------|\n");
        sb.append("| Join Type | `").append(r.getJoinType() != null ? r.getJoinType().name() : "INNER_JOIN").append("` |\n");
        if (r.getJoinCondition() != null) {
            sb.append("| Join Condition | `").append(r.getJoinCondition()).append("` |\n");
        }
        sb.append("\n## OntoMind Extensions\n\n");
        sb.append("| Property | Value |\n|----------|-------|\n");
        sb.append("| Confidence | ").append(String.format("%.2f", r.getConfidence())).append(" |\n");
        sb.append("| Discovery Method | `").append(r.getDiscoveryMethod() != null ? r.getDiscoveryMethod().name() : "MANUAL").append("` |\n");
        if (r.getSemanticLabel() != null) {
            sb.append("| Semantic Label | `").append(r.getSemanticLabel()).append("` |\n");
        }
        if (r.getDescription() != null) {
            sb.append("\n## AI Context\n\n").append(r.getDescription()).append("\n");
        }
        return sb.toString();
    }

    // ========================================================================
    // YAML Import
    // ========================================================================

    @Override
    @Transactional
    public YamlImportResult importFromYaml(String domainId, String yamlContent, String tenantId) {
        YamlImportResult result = new YamlImportResult();

        // Validate first
        List<String> validationErrors = validateYaml(yamlContent);
        if (!validationErrors.isEmpty()) {
            result.getErrors().addAll(validationErrors);
            return result;
        }

        try {
            Map<String, Object> root = yamlMapper.readValue(yamlContent,
                    new TypeReference<Map<String, Object>>() {});

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> models = (List<Map<String, Object>>) root.get("semantic_model");
            if (models == null || models.isEmpty()) {
                result.getErrors().add("YAML 中未找到 semantic_model 定义");
                return result;
            }

            Map<String, Object> model = models.get(0);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rels = (List<Map<String, Object>>) model.get("relationships");
            // Step 1: Import datasets (tables) from YAML before processing relationships
            // Parse datasource_mappings from the model's custom_extensions
            Map<String, Map<String, String>> dsMappingsByRef = parseDatasourceMappings(model);
            int tablesImported = importDatasetsFromYaml(domainId, model, dsMappingsByRef);

            // Build domain table name→id map (now includes newly imported tables)
            List<DomainTable> tables = domainTableRepository.findByDomainId(domainId);
            Map<String, String> tableNameToId = tables.stream()
                    .collect(Collectors.toMap(DomainTable::getTableName, DomainTable::getId));

            if (rels == null || rels.isEmpty()) {
                if (tablesImported > 0) {
                    result.getErrors().add("从 YAML 导入了 " + tablesImported + " 张表（无关系数据）");
                }
                return result; // No relationships to import, but tables may have been imported
            }

            // Existing relationships by name
            Map<String, String> idToName = tables.stream()
                    .collect(Collectors.toMap(DomainTable::getId, DomainTable::getTableName));
            List<TableRelationship> existing = relationshipRepository.findByDomainId(domainId);
            Map<String, TableRelationship> existingByName = new HashMap<>();
            for (TableRelationship er : existing) {
                existingByName.put(makeRelName(er, idToName), er);
            }

            for (Map<String, Object> relMap : rels) {
                String name = (String) relMap.get("name");
                String from = (String) relMap.get("from");
                String to = (String) relMap.get("to");

                if (name == null || from == null || to == null) {
                    result.getErrors().add("关系缺少必填字段 (name/from/to): " + relMap);
                    result.setSkipped(result.getSkipped() + 1);
                    continue;
                }

                String sourceId = tableNameToId.get(from);
                String targetId = tableNameToId.get(to);
                if (sourceId == null || targetId == null) {
                    result.getErrors().add("关系引用的表不在当前领域: " + from + " → " + to);
                    result.setSkipped(result.getSkipped() + 1);
                    continue;
                }

                // Parse columns
                @SuppressWarnings("unchecked")
                List<String> fromCols = (List<String>) relMap.get("from_columns");
                @SuppressWarnings("unchecked")
                List<String> toCols = (List<String>) relMap.get("to_columns");
                if (fromCols == null) fromCols = Collections.emptyList();
                if (toCols == null) toCols = Collections.emptyList();

                // Parse ONTOMIND extensions
                String joinType = "INNER_JOIN";
                String joinCondition = null;
                Double confidence = 0.0;
                String semanticLabel = null;
                String description = null;
                String discoveryMethod = "MANUAL";
                String metadataJson = null;
                RelationshipType relationshipType = null;
                Map<String, Object> parsedExtData = null;

                @SuppressWarnings("unchecked")
                List<Map<String, Object>> exts = (List<Map<String, Object>>) relMap.get("custom_extensions");
                if (exts != null) {
                    for (Map<String, Object> ext : exts) {
                        if (VENDOR_NAME.equals(ext.get("vendor_name"))) {
                            String dataStr = (String) ext.get("data");
                            if (dataStr != null) {
                                try {
                                    Map<String, Object> extData = objectMapper.readValue(dataStr,
                                            new TypeReference<Map<String, Object>>() {});
                                    parsedExtData = extData;
                                    if (extData.get("join_type") != null) {
                                        joinType = extData.get("join_type").toString();
                                    }
                                    joinCondition = (String) extData.get("join_condition");
                                    if (extData.get("confidence") != null) {
                                        confidence = Double.parseDouble(extData.get("confidence").toString());
                                    }
                                    semanticLabel = (String) extData.get("semantic_label");
                                    if (extData.get("discovery_method") != null) {
                                        discoveryMethod = extData.get("discovery_method").toString();
                                    }
                                    if (extData.get("relationship_type") != null) {
                                        relationshipType = parseRelationshipType(extData.get("relationship_type"));
                                    }
                                } catch (Exception ignored) {}
                            }
                        }
                    }
                }

                // 重建完整 metadata_json（保留所有非结构字段：业务规则/默认join/样本验证/桥接表/join_path 等）
                if (parsedExtData != null) {
                    metadataJson = extractMetadataJson(parsedExtData);
                }

                // ai_context
                Object aiCtx = relMap.get("ai_context");
                if (aiCtx instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> aiCtxMap = (Map<String, Object>) aiCtx;
                    description = (String) aiCtxMap.get("instructions");
                }

                if (relationshipType == null) {
                    relationshipType = determineRelationshipType(sourceId, targetId, fromCols, toCols, tables);
                }
                // 桥接表多对多关系允许空列（join 路径在 join_condition / metadata.join_path 里）
                boolean emptyColumns = fromCols.isEmpty() || toCols.isEmpty();
                if (emptyColumns && relationshipType != RelationshipType.MANY_TO_MANY) {
                    result.getErrors().add("关系缺少必填列: " + name);
                    result.setSkipped(result.getSkipped() + 1);
                    continue;
                }

                if (existingByName.containsKey(name)) {
                    // Update existing
                    TableRelationship existingRel = existingByName.get(name);
                    existingRel.setSourceTableId(sourceId);
                    existingRel.setTargetTableId(targetId);
                    existingRel.setSourceColumns(safeJson(fromCols));
                    existingRel.setTargetColumns(safeJson(toCols));
                    existingRel.setRelationshipType(relationshipType);
                    existingRel.setJoinType(parseJoinType(joinType));
                    existingRel.setJoinCondition(joinCondition);
                    existingRel.setDescription(description);
                    existingRel.setConfidence(confidence);
                    existingRel.setDiscoveryMethod(parseDiscoveryMethod(discoveryMethod));
                    existingRel.setSemanticLabel(semanticLabel);
                    existingRel.setMetadataJson(metadataJson);
                    relationshipRepository.save(existingRel);
                    result.setUpdated(result.getUpdated() + 1);
                } else {
                    // Insert new
                    TableRelationship newRel = TableRelationship.builder()
                            .domainId(domainId)
                            .sourceTableId(sourceId)
                            .targetTableId(targetId)
                            .sourceColumns(safeJson(fromCols))
                            .targetColumns(safeJson(toCols))
                            .relationshipType(relationshipType)
                            .joinType(parseJoinType(joinType))
                            .joinCondition(joinCondition)
                            .description(description)
                            .confidence(confidence)
                            .discoveryMethod(parseDiscoveryMethod(discoveryMethod))
                            .semanticLabel(semanticLabel)
                            .metadataJson(metadataJson)
                            .build();
                    relationshipRepository.save(newRel);
                    result.setImported(result.getImported() + 1);
                }
            }

            // Create version snapshot for import
            if (result.getImported() > 0 || result.getUpdated() > 0) {
                createVersionSnapshot(domainId, VersionTriggerType.YAML_IMPORT,
                        "YAML 导入: " + result.getImported() + " 新增, " + result.getUpdated() + " 更新", null, null);
            }

        } catch (Exception e) {
            log.error("YAML import failed for domain {}: {}", domainId, e.getMessage(), e);
            result.getErrors().add("YAML 解析失败: " + e.getMessage());
        }

        return result;
    }

    // ========================================================================
    // Validation
    // ========================================================================

    @Override
    public List<String> validateYaml(String yamlContent) {
        List<String> errors = new ArrayList<>();
        try {
            Map<String, Object> root = yamlMapper.readValue(yamlContent,
                    new TypeReference<Map<String, Object>>() {});
            if (!root.containsKey("version")) {
                errors.add("缺少顶层 version 字段");
            }
            if (!root.containsKey("semantic_model")) {
                errors.add("缺少顶层 semantic_model 字段");
                return errors;
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> models = (List<Map<String, Object>>) root.get("semantic_model");
            if (models.isEmpty()) {
                errors.add("semantic_model 数组为空");
                return errors;
            }
            Map<String, Object> model = models.get(0);
            if (!model.containsKey("name")) {
                errors.add("semantic_model[0] 缺少 name 字段");
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rels = (List<Map<String, Object>>) model.get("relationships");
            if (rels != null) {
                for (int i = 0; i < rels.size(); i++) {
                    Map<String, Object> rel = rels.get(i);
                    String prefix = "relationships[" + i + "]";
                    if (!rel.containsKey("name")) errors.add(prefix + " 缺少 name");
                    if (!rel.containsKey("from")) errors.add(prefix + " 缺少 from");
                    if (!rel.containsKey("to")) errors.add(prefix + " 缺少 to");
                    if (!rel.containsKey("from_columns")) errors.add(prefix + " 缺少 from_columns");
                    if (!rel.containsKey("to_columns")) errors.add(prefix + " 缺少 to_columns");
                }
            }
        } catch (Exception e) {
            errors.add("YAML 格式错误: " + e.getMessage());
        }
        return errors;
    }

    // ========================================================================
    // Version Snapshot
    // ========================================================================

    @Override
    @Transactional
    public DomainVersion createVersionSnapshot(String domainId, VersionTriggerType triggerType,
                                               String changeSummary, String createdBy, String versionLabel) {
        BusinessDomain domain = domainRepository.findById(domainId)
                .orElseThrow(() -> new NotFoundException("业务领域", domainId));

        // Get next version number
        int nextVersion = versionRepository.findTopByDomainIdOrderByVersionNumberDesc(domainId)
                .map(v -> v.getVersionNumber() + 1)
                .orElse(1);

        // Count relationships
        List<TableRelationship> rels = relationshipRepository.findByDomainId(domainId);
        int count = rels.size();

        // Generate YAML snapshot
        List<DomainTable> tables = domainTableRepository.findByDomainId(domainId);
        String yamlSnapshot;
        try {
            yamlSnapshot = buildYaml(domain, tables, rels, domain.getTenantId());
        } catch (Exception e) {
            log.warn("Failed to generate YAML snapshot: {}", e.getMessage());
            yamlSnapshot = null;
        }

        // Generate version label: use user-provided label if available, otherwise auto-generate
        String label;
        if (versionLabel != null && !versionLabel.isBlank()) {
            label = versionLabel;
        } else {
            label = switch (triggerType) {
                case AUTO_DISCOVER -> "v" + nextVersion + "-自动发现";
                case MANUAL_SAVE -> "v" + nextVersion + "-手动保存";
                case YAML_IMPORT -> "v" + nextVersion + "-导入YAML";
                case ROLLBACK -> "v" + nextVersion + "-回滚";
            };
        }

        DomainVersion version = DomainVersion.builder()
                .domainId(domainId)
                .versionLabel(label)
                .versionNumber(nextVersion)
                .triggerType(triggerType)
                .changeSummary(changeSummary != null ? changeSummary : generateChangeSummary(triggerType, count))
                .yamlFullSnapshot(yamlSnapshot)
                .relationshipsCount(count)
                .createdBy(createdBy)
                .build();
        version = versionRepository.save(version);

        // Update domain's current version pointer
        domain.setCurrentVersionId(version.getId());
        domainRepository.save(domain);

        log.info("Created version {} for domain {}: {} relationships", label, domain.getName(), count);
        return version;
    }

    @Override
    @Transactional
    public void refreshVersionSnapshot(String versionId) {
        DomainVersion version = versionRepository.findById(versionId).orElse(null);
        if (version == null) {
            log.warn("Version not found for refresh: {}", versionId);
            return;
        }
        BusinessDomain domain = domainRepository.findById(version.getDomainId()).orElse(null);
        if (domain == null) return;
        List<DomainTable> tables = domainTableRepository.findByDomainId(version.getDomainId());
        // Snapshot must reflect the FULL domain state (discovered + manual relationships),
        // otherwise manual relationships are silently dropped from the version snapshot and
        // the stored relationshipsCount drifts from the actual domain count.
        List<TableRelationship> rels = relationshipRepository.findByDomainId(version.getDomainId());
        try {
            version.setYamlFullSnapshot(buildYaml(domain, tables, rels, domain.getTenantId()));
        } catch (Exception e) {
            log.warn("Failed to refresh YAML snapshot for version {}: {}", versionId, e.getMessage());
        }
        version.setRelationshipsCount(rels.size());
        versionRepository.save(version);
        log.info("Refreshed version snapshot {}: {} relationships", version.getVersionLabel(), rels.size());
    }

    @Override
    public List<TableRelationship> getVersionRelationships(String domainId, String versionId) {
        DomainVersion version = versionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("版本", versionId));
        if (!version.getDomainId().equals(domainId)) {
            throw new BusinessException("版本不属于该领域");
        }

        // Latest version: return live relationships (authoritative full state, includes manual edits)
        DomainVersion latest = versionRepository.findTopByDomainIdOrderByVersionNumberDesc(domainId).orElse(null);
        if (latest != null && latest.getId().equals(versionId)) {
            return relationshipRepository.findByDomainId(domainId);
        }

        // Historical version: reconstruct from the immutable YAML snapshot
        if (version.getYamlFullSnapshot() == null) {
            return relationshipRepository.findByDomainId(domainId);
        }
        return parseSnapshotRelationships(domainId, version.getYamlFullSnapshot());
    }

    @Override
    @Transactional
    public void deleteVersion(String domainId, String versionId) {
        DomainVersion version = versionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("版本", versionId));
        if (!version.getDomainId().equals(domainId)) {
            throw new BusinessException("版本不属于该领域");
        }

        versionRepository.delete(version);

        // 若删除的是领域当前版本指针，回退到新的最新版本（无剩余版本则置空）
        BusinessDomain domain = domainRepository.findById(domainId).orElse(null);
        if (domain != null && versionId.equals(domain.getCurrentVersionId())) {
            DomainVersion latest = versionRepository.findTopByDomainIdOrderByVersionNumberDesc(domainId).orElse(null);
            domain.setCurrentVersionId(latest != null ? latest.getId() : null);
            domainRepository.save(domain);
        }

        log.info("Deleted version {} ({}) for domain {}", versionId, version.getVersionLabel(), domainId);
    }

    /**
     * 从不可变 YAML 快照还原指定版本的关系列表。
     * 复用当前仍存在关系的真实 ID（支持编辑/删除），否则用快照内 name 作为占位 ID。
     */
    private List<TableRelationship> parseSnapshotRelationships(String domainId, String yamlContent) {
        List<TableRelationship> result = new ArrayList<>();
        try {
            Map<String, Object> root = yamlMapper.readValue(yamlContent,
                    new TypeReference<Map<String, Object>>() {});
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> models = (List<Map<String, Object>>) root.get("semantic_model");
            if (models == null || models.isEmpty()) return result;
            Map<String, Object> model = models.get(0);

            // Table name -> id mapping
            Map<String, String> nameToId = domainTableRepository.findByDomainId(domainId).stream()
                    .collect(Collectors.toMap(DomainTable::getTableName, DomainTable::getId, (a, b) -> a));

            // Current live relationships: reuse real IDs for still-existing pairs so edit/delete works
            Map<String, String> pairToId = new HashMap<>();
            for (TableRelationship lr : relationshipRepository.findByDomainId(domainId)) {
                pairToId.put(RelationshipMetadata.columnPairKey(objectMapper, lr), lr.getId());
            }

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rels = (List<Map<String, Object>>) model.get("relationships");
            if (rels == null) return result;

            for (Map<String, Object> rel : rels) {
                String name = (String) rel.get("name");
                String from = (String) rel.get("from");
                String to = (String) rel.get("to");
                String sourceId = from != null ? nameToId.get(from) : null;
                String targetId = to != null ? nameToId.get(to) : null;
                if (sourceId == null || targetId == null) continue;

                @SuppressWarnings("unchecked")
                List<String> fromCols = (List<String>) rel.get("from_columns");
                @SuppressWarnings("unchecked")
                List<String> toCols = (List<String>) rel.get("to_columns");

                String joinType = "INNER_JOIN";
                String joinCondition = null;
                Double confidence = 0.0;
                String semanticLabel = null;
                String discoveryMethod = "MANUAL";
                String description = null;
                RelationshipType relationshipType = RelationshipType.ONE_TO_MANY;
                String metadataJson = null;
                Map<String, Object> parsedExtData = null;

                @SuppressWarnings("unchecked")
                List<Map<String, Object>> exts = (List<Map<String, Object>>) rel.get("custom_extensions");
                if (exts != null) {
                    for (Map<String, Object> ext : exts) {
                        if (VENDOR_NAME.equals(ext.get("vendor_name"))) {
                            String dataStr = (String) ext.get("data");
                            if (dataStr != null) {
                                try {
                                    Map<String, Object> extData = objectMapper.readValue(dataStr,
                                            new TypeReference<Map<String, Object>>() {});
                                    parsedExtData = extData;
                                    if (extData.get("join_type") != null) joinType = extData.get("join_type").toString();
                                    joinCondition = (String) extData.get("join_condition");
                                    if (extData.get("confidence") != null) confidence = Double.parseDouble(extData.get("confidence").toString());
                                    semanticLabel = (String) extData.get("semantic_label");
                                    if (extData.get("discovery_method") != null) discoveryMethod = extData.get("discovery_method").toString();
                                    if (extData.get("relationship_type") != null) relationshipType = parseRelationshipType(extData.get("relationship_type"));
                                } catch (Exception ignored) {}
                            }
                        }
                    }
                }

                if (parsedExtData != null) {
                    metadataJson = extractMetadataJson(parsedExtData);
                }

                Object aiCtx = rel.get("ai_context");
                if (aiCtx instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> aiCtxMap = (Map<String, Object>) aiCtx;
                    description = (String) aiCtxMap.get("instructions");
                }

                String relId = pairToId.getOrDefault(
                        RelationshipMetadata.columnPairKey(sourceId, fromCols, targetId, toCols), name);

                TableRelationship r = TableRelationship.builder()
                        .id(relId)
                        .domainId(domainId)
                        .versionId(null)
                        .sourceTableId(sourceId)
                        .targetTableId(targetId)
                        .sourceColumns(fromCols != null ? safeJson(fromCols) : "[]")
                        .targetColumns(toCols != null ? safeJson(toCols) : "[]")
                        .relationshipType(relationshipType)
                        .joinType(parseJoinType(joinType))
                        .joinCondition(joinCondition)
                        .description(description)
                        .confidence(confidence)
                        .discoveryMethod(parseDiscoveryMethod(discoveryMethod))
                        .semanticLabel(semanticLabel)
                        .metadataJson(metadataJson)
                        .build();
                result.add(r);
            }
        } catch (Exception e) {
            log.warn("Failed to parse version snapshot for domain {}: {}", domainId, e.getMessage());
        }
        return result;
    }

    private DiscoveryMethod parseDiscoveryMethod(String method) {
        try {
            return DiscoveryMethod.valueOf(method);
        } catch (Exception e) {
            return DiscoveryMethod.MANUAL;
        }
    }

    private String generateChangeSummary(VersionTriggerType triggerType, int count) {
        return switch (triggerType) {
            case AUTO_DISCOVER -> "自动发现完成，共 " + count + " 个关系";
            case MANUAL_SAVE -> "手动保存，共 " + count + " 个关系";
            case YAML_IMPORT -> "从 YAML 导入，共 " + count + " 个关系";
            case ROLLBACK -> "回滚至历史版本，共 " + count + " 个关系";
        };
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    /**
     * 旧 YAML 缺少 relationship_type 时的兜底推断：按「哪一侧列命中该表主键」判基数。
     * 目标列命中目标表主键 → 源多对一目标（MANY_TO_ONE）；源列命中源表主键 → 源一对多目标（ONE_TO_MANY）；
     * 均不命中时保守取 ONE_TO_MANY。表结构缺失/查询失败一律回退 ONE_TO_MANY，不阻断导入。
     */
    private RelationshipType determineRelationshipType(String sourceTableId, String targetTableId,
                                                       List<String> fromCols, List<String> toCols,
                                                       List<DomainTable> tables) {
        Map<String, DomainTable> byId = tables.stream()
                .collect(Collectors.toMap(DomainTable::getId, t -> t));
        DomainTable source = byId.get(sourceTableId);
        DomainTable target = byId.get(targetTableId);
        if (source == null || target == null) {
            return RelationshipType.ONE_TO_MANY;
        }
        if (!toCols.isEmpty() && matchesPrimaryKey(target, toCols)) {
            return RelationshipType.MANY_TO_ONE;
        }
        if (!fromCols.isEmpty() && matchesPrimaryKey(source, fromCols)) {
            return RelationshipType.ONE_TO_MANY;
        }
        return RelationshipType.ONE_TO_MANY;
    }

    /** 列集合是否精确命中表主键（大小一致且逐列匹配，忽略大小写）。 */
    private boolean matchesPrimaryKey(DomainTable table, List<String> cols) {
        try {
            TableSchema schema = dataSourceService.getTableSchema(table.getDatasourceId(),
                    table.getSchemaName(), table.getTableName());
            if (schema == null || schema.getPrimaryKey() == null
                    || schema.getPrimaryKey().size() != cols.size()) {
                return false;
            }
            Set<String> pk = new HashSet<>();
            for (String p : schema.getPrimaryKey()) {
                if (p != null) pk.add(p.toLowerCase());
            }
            for (String c : cols) {
                if (c == null || !pk.contains(c.toLowerCase())) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private JoinType parseJoinType(String joinType) {
        try {
            return JoinType.valueOf(joinType);
        } catch (Exception e) {
            return JoinType.INNER_JOIN;
        }
    }

    /** 关系级 custom_extensions 中的结构性字段（不属于 metadata_json 内容）。 */
    private static final Set<String> REL_STRUCTURAL_KEYS = Set.of(
            "join_type", "join_condition", "confidence", "discovery_method", "semantic_label", "relationship_type");

    /**
     * 从关系级 custom_extensions 数据里重建完整 metadata_json：
     * 导出时把 metadata_json 的所有键摊平进 extData，这里反向把「非结构字段」挑回来，
     * 保证桥接表（bridge_table / is_junction_table / join_path）、样本验证（sample_verified / matched_samples）、
     * 默认 join（is_default_join）、业务规则（business_rule）等全部 round-trip。
     */
    private String extractMetadataJson(Map<String, Object> extData) {
        Map<String, Object> meta = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : extData.entrySet()) {
            if (!REL_STRUCTURAL_KEYS.contains(e.getKey())) {
                meta.put(e.getKey(), e.getValue());
            }
        }
        if (meta.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(meta);
        } catch (Exception e) {
            return null;
        }
    }

    private RelationshipType parseRelationshipType(Object value) {
        if (value != null) {
            try {
                return RelationshipType.valueOf(value.toString());
            } catch (IllegalArgumentException ignored) {}
        }
        return RelationshipType.ONE_TO_MANY;
    }

    // ========================================================================
    // YAML Import Helpers — Datasource Mappings & Dataset Import
    // ========================================================================

    /**
     * Parse datasource_mappings from the model-level custom_extensions.
     * Returns a map keyed by dataset_ref (table name) → {datasourceId, schemaName, tableName}.
     */
    private Map<String, Map<String, String>> parseDatasourceMappings(Map<String, Object> model) {
        Map<String, Map<String, String>> mappingsByRef = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> topExts = (List<Map<String, Object>>) model.get("custom_extensions");
        if (topExts != null) {
            for (Map<String, Object> ext : topExts) {
                if (VENDOR_NAME.equals(ext.get("vendor_name"))) {
                    String dataStr = (String) ext.get("data");
                    if (dataStr != null) {
                        try {
                            Map<String, Object> extData = objectMapper.readValue(dataStr,
                                    new TypeReference<Map<String, Object>>() {});
                            @SuppressWarnings("unchecked")
                            List<Map<String, Object>> dsMappings =
                                    (List<Map<String, Object>>) extData.get("datasource_mappings");
                            if (dsMappings != null) {
                                for (Map<String, Object> m : dsMappings) {
                                    String ref = (String) m.get("dataset_ref");
                                    if (ref != null) {
                                        Map<String, String> info = new LinkedHashMap<>();
                                        info.put("datasource_id", (String) m.get("datasource_id"));
                                        info.put("schema", (String) m.get("schema"));
                                        info.put("table", (String) m.get("table"));
                                        mappingsByRef.put(ref, info);
                                    }
                                }
                            }
                        } catch (Exception ignored) {
                            log.debug("Failed to parse datasource_mappings from custom_extensions: {}", ignored.getMessage());
                        }
                    }
                }
            }
        }
        return mappingsByRef;
    }

    /**
     * Import datasets from the YAML model into the domain as DomainTable entries.
     * Tables that already exist are skipped (idempotent).
     * Returns the number of newly imported tables.
     */
    private int importDatasetsFromYaml(String domainId, Map<String, Object> model,
                                       Map<String, Map<String, String>> dsMappingsByRef) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> datasets = (List<Map<String, Object>>) model.get("datasets");
        if (datasets == null || datasets.isEmpty()) {
            return 0;
        }

        List<DomainTable> existingTables = domainTableRepository.findByDomainId(domainId);
        Set<String> existingKeys = existingTables.stream()
                .map(t -> t.getDatasourceId() + "|" + t.getSchemaName() + "|" + t.getTableName())
                .collect(Collectors.toSet());

        int imported = 0;
        for (Map<String, Object> ds : datasets) {
            String datasetName = (String) ds.get("name");
            if (datasetName == null) continue;

            // Find datasource info: first from mappings, then fallback to source field
            String datasourceId = null;
            String schemaName = null;
            Map<String, String> mapping = dsMappingsByRef.get(datasetName);
            if (mapping != null) {
                datasourceId = mapping.get("datasource_id");
                schemaName = mapping.get("schema");
            }

            // Fallback: parse source field "datasourceId.schema.tableName"
            if (datasourceId == null) {
                String source = (String) ds.get("source");
                if (source != null) {
                    int firstDot = source.indexOf('.');
                    if (firstDot > 0) {
                        datasourceId = source.substring(0, firstDot);
                        String remainder = source.substring(firstDot + 1);
                        int secondDot = remainder.indexOf('.');
                        if (secondDot > 0) {
                            schemaName = remainder.substring(0, secondDot);
                        }
                    }
                }
            }

            if (datasourceId == null) {
                log.warn("Cannot determine datasource for dataset '{}', skipping table import", datasetName);
                continue;
            }

            // Validate datasource exists
            if (!dataSourceRepository.existsById(datasourceId)) {
                log.warn("Datasource '{}' not found for dataset '{}', skipping table import", datasourceId, datasetName);
                continue;
            }

            // 空 schema 按方言归一化（仅 PG 系 "public"，MySQL 等空串交给下游回退真实库名）
            if (schemaName == null) {
                schemaName = defaultSchemaName(datasourceId);
            }

            // Idempotent: skip if already exists
            String key = datasourceId + "|" + schemaName + "|" + datasetName;
            if (existingKeys.contains(key)) {
                continue;
            }

            // Create DomainTable
            DomainTable dt = DomainTable.builder()
                    .domainId(domainId)
                    .datasourceId(datasourceId)
                    .schemaName(schemaName)
                    .tableName(datasetName)
                    .build();
            domainTableRepository.save(dt);
            existingKeys.add(key);
            imported++;
            log.info("Imported dataset '{}' (datasource={}, schema={}) into domain {}", datasetName, datasourceId, schemaName, domainId);
        }

        if (imported > 0) {
            log.info("Imported {} new tables from YAML datasets into domain {}", imported, domainId);
        }
        return imported;
    }

    /**
     * 空 schema 的方言默认值：仅 PostgreSQL 系默认 "public"（其默认 schema 名）。
     * MySQL/Hive/Oracle/Doris/ClickHouse 等返回空串，交给下游 resolveTableContainer /
     * 各方言 getXxxSchema 回退到真实库名（MySQL 的库名在 catalog）。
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
}
