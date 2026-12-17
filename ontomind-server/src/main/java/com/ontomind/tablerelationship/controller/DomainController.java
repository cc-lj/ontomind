package com.ontomind.tablerelationship.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.response.Result;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.service.impl.DataSourceServiceImpl;
import com.ontomind.tablerelationship.dto.*;
import com.ontomind.tablerelationship.model.DomainTable;
import com.ontomind.tablerelationship.model.DomainVersion;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.VersionTriggerType;
import com.ontomind.tablerelationship.service.DiscoveryEngine;
import com.ontomind.tablerelationship.service.LLMDiscoveryService;
import com.ontomind.tablerelationship.service.DomainService;
import com.ontomind.tablerelationship.service.RelationshipService;
import com.ontomind.tablerelationship.service.YamlSpecService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/v1/table-relationships/domains")
@RequiredArgsConstructor
@Tag(name = "业务领域管理", description = "业务领域的 CRUD + 表引入/移除 + 发现触发 + 导入导出")
public class DomainController {

    private final DomainService domainService;
    private final RelationshipService relationshipService;
    private final YamlSpecService yamlSpecService;
    private final DiscoveryEngine discoveryEngine;
    private final DataSourceServiceImpl dataSourceService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // ========================================================================
    // Domain CRUD
    // ========================================================================

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    @Operation(summary = "创建业务领域")
    public Result<?> createDomain(@Valid @RequestBody DomainCreateRequest request,
                                  @RequestParam(defaultValue = "default") String tenantId) {
        return Result.success(domainService.createDomain(tenantId, request));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{domainId}")
    @Operation(summary = "更新业务领域")
    public Result<?> updateDomain(@PathVariable String domainId,
                                  @Valid @RequestBody DomainCreateRequest request) {
        return Result.success(domainService.updateDomain(domainId, request));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{domainId}")
    @Operation(summary = "删除业务领域")
    public Result<?> deleteDomain(@PathVariable String domainId) {
        domainService.deleteDomain(domainId);
        return Result.success("领域已删除");
    }

    @GetMapping("/{domainId}")
    @Operation(summary = "获取业务领域详情")
    public Result<?> getDomain(@PathVariable String domainId) {
        return Result.success(domainService.getDomain(domainId));
    }

    @GetMapping
    @Operation(summary = "分页列出业务领域")
    public Result<?> listDomains(@RequestParam(defaultValue = "default") String tenantId,
                                 @RequestParam(required = false) String keyword,
                                 @RequestParam(defaultValue = "0") int page,
                                 @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "updatedAt"));
        Page<?> result = domainService.listDomains(tenantId, keyword, pageable);
        return Result.success(result);
    }

    @GetMapping("/summary")
    @Operation(summary = "获取所有领域摘要（下拉框用）")
    public Result<?> getDomainSummaries(@RequestParam(defaultValue = "default") String tenantId) {
        List<Map<String, Object>> summaries = domainService.getDomainSummaries(tenantId);
        return Result.success(summaries);
    }

    @GetMapping("/discovery-default-prompt")
    @Operation(summary = "获取LLM关系发现的默认系统提示词", description = "由后端统一维护，避免前端硬编码与后端不一致")
    public Result<Map<String, String>> getDiscoveryDefaultPrompt() {
        return Result.success(Map.of("prompt", LLMDiscoveryService.DISCOVERY_SYSTEM_PROMPT));
    }

    // ========================================================================
    // Table Import / Remove
    // ========================================================================

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{domainId}/tables")
    @Operation(summary = "批量引入表到领域")
    public Result<?> importTables(@PathVariable String domainId,
                                  @Valid @RequestBody TableImportRequest request) {
        List<DomainTable> tables = domainService.importTables(domainId, request);
        return Result.success("成功引入 " + tables.size() + " 张表", tables);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{domainId}/tables/{tableId}")
    @Operation(summary = "从领域移除表")
    public Result<?> removeTable(@PathVariable String domainId,
                                 @PathVariable String tableId) {
        domainService.removeTable(domainId, tableId);
        return Result.success("表已移除");
    }

    @GetMapping("/{domainId}/tables")
    @Operation(summary = "获取领域下的所有表")
    public Result<?> getDomainTables(@PathVariable String domainId) {
        return Result.success(domainService.getDomainTables(domainId));
    }

    // ========================================================================
    // Relationships (within domain context)
    // ========================================================================

    @GetMapping("/{domainId}/relationships")
    @Operation(summary = "获取领域下的所有关系")
    public Result<?> getDomainRelationships(@PathVariable String domainId) {
        return Result.success(relationshipService.listAllRelationships(domainId));
    }

    // ========================================================================
    // YAML / OKF Export & Import
    // ========================================================================

    @GetMapping("/{domainId}/export/yaml")
    @Operation(summary = "导出 OSSIE 兼容 YAML 文件（Apache OSSIE）")
    public ResponseEntity<byte[]> exportYaml(@PathVariable String domainId,
                                             @RequestParam(defaultValue = "default") String tenantId) {
        String yaml = yamlSpecService.exportToYaml(domainId, tenantId);
        byte[] bytes = yaml.getBytes(StandardCharsets.UTF_8);
        String filename = "relationships-" + domainId.substring(0, 8) + ".yaml";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .contentType(MediaType.parseMediaType("application/x-yaml"))
                .body(bytes);
    }

    @GetMapping("/{domainId}/export/md")
    @Operation(summary = "导出 Markdown 文件")
    public ResponseEntity<byte[]> exportMarkdown(@PathVariable String domainId,
                                                  @RequestParam(defaultValue = "default") String tenantId) {
        String markdown = yamlSpecService.exportToMarkdown(domainId, tenantId);
        byte[] bytes = markdown.getBytes(StandardCharsets.UTF_8);
        String filename = "relationships-" + domainId.substring(0, 8) + ".md";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .contentType(MediaType.parseMediaType("text/markdown"))
                .body(bytes);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{domainId}/import/yaml")
    @Operation(summary = "从 OSSIE YAML 文件导入关系")
    public Result<?> importYaml(@PathVariable String domainId,
                                @RequestParam("file") MultipartFile file,
                                @RequestParam(defaultValue = "default") String tenantId) {
        try {
            String yamlContent = new String(file.getBytes(), StandardCharsets.UTF_8);
            YamlImportResult result = yamlSpecService.importFromYaml(domainId, yamlContent, tenantId);
            if (!result.getErrors().isEmpty()) {
                return Result.success("导入完成（有警告）", result);
            }
            return Result.success("导入成功: " + result.getImported() + " 新增, "
                    + result.getUpdated() + " 更新", result);
        } catch (Exception e) {
            log.error("YAML import failed for domain {}", domainId, e);
            return Result.error("YAML 导入失败: " + e.getMessage());
        }
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{domainId}/import/yaml-text")
    @Operation(summary = "从 YAML 文本内容导入关系")
    public Result<?> importYamlText(@PathVariable String domainId,
                                    @RequestBody Map<String, String> body,
                                    @RequestParam(defaultValue = "default") String tenantId) {
        String yamlContent = body.get("yamlContent");
        if (yamlContent == null || yamlContent.isBlank()) {
            return Result.badRequest("yamlContent 不能为空");
        }
        YamlImportResult result = yamlSpecService.importFromYaml(domainId, yamlContent, tenantId);
        return Result.success(result);
    }

    @PostMapping("/validate/yaml")
    @Operation(summary = "校验 YAML 文本是否符合 OSSIE 规范")
    public Result<?> validateYaml(@RequestBody Map<String, String> body) {
        String yamlContent = body.get("yamlContent");
        if (yamlContent == null || yamlContent.isBlank()) {
            return Result.badRequest("yamlContent 不能为空");
        }
        List<String> errors = yamlSpecService.validateYaml(yamlContent);
        if (errors.isEmpty()) {
            return Result.success("YAML 校验通过");
        }
        return Result.success("YAML 校验发现 " + errors.size() + " 个问题", errors);
    }

    // ========================================================================
    // Discovery
    // ========================================================================

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{domainId}/discover")
    @Operation(summary = "触发关系发现（FK + 列名匹配 + 可选 LLM 语义发现）")
    public Result<?> triggerDiscovery(@PathVariable String domainId,
                                      @RequestBody(required = false) DiscoveryRequest request) {
        String providerId = request != null ? request.getProviderId() : null;
        String modelId = request != null ? request.getModelId() : null;
        String taskId = discoveryEngine.triggerDiscovery(domainId, providerId, modelId);
        return Result.success("发现任务已启动", Map.of("taskId", taskId));
    }

    @GetMapping("/{domainId}/discover/{taskId}")
    @Operation(summary = "查询发现任务进度")
    public Result<?> getDiscoveryProgress(@PathVariable String domainId,
                                          @PathVariable String taskId) {
        DiscoveryProgress progress = discoveryEngine.getProgress(taskId);
        return Result.success(progress);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping(path = "/{domainId}/discover-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "SSE 流式关系发现")
    public SseEmitter discoverStream(@PathVariable String domainId,
                                     @RequestBody(required = false) DiscoveryStreamRequest request) {
        String providerId = request != null ? request.getProviderId() : null;
        String modelId = request != null ? request.getModelId() : null;
        String versionLabel = request != null ? request.getVersionLabel() : null;
        String contextText = request != null ? request.getContextText() : null;
        String systemPrompt = request != null ? request.getSystemPrompt() : null;
        SseEmitter emitter = new SseEmitter(600000L);
        discoveryEngine.triggerDiscoveryStream(domainId, providerId, modelId, versionLabel, contextText, systemPrompt, emitter);
        return emitter;
    }

    // ========================================================================
    // Version Snapshot (delegated to YamlSpecService)
    // ========================================================================

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{domainId}/versions/snapshot")
    @Operation(summary = "手动创建版本快照")
    public Result<?> createSnapshot(@PathVariable String domainId,
                                    @RequestParam(defaultValue = "MANUAL_SAVE") String triggerType,
                                    @RequestParam(required = false) String summary) {
        DomainVersion version = yamlSpecService.createVersionSnapshot(domainId,
                VersionTriggerType.valueOf(triggerType), summary, null, null);
        return Result.success(version);
    }

    // ========================================================================
    // Notebook AI Code-Generation Context
    // ========================================================================

    @GetMapping("/{domainId}/notebook-context")
    @Operation(summary = "获取 Notebook AI 代码生成上下文（表Schema + 关系 + 主键）")
    public Result<?> getNotebookContext(@PathVariable String domainId) {
        List<DomainTable> tables = domainService.getDomainTables(domainId);
        List<TableRelationship> relationships = relationshipService.listAllRelationships(domainId);

        // Build table ID → name mapping
        Map<String, String> tableIdToName = tables.stream()
                .collect(Collectors.toMap(DomainTable::getId, DomainTable::getTableName));

        // Build table schemas
        List<Map<String, Object>> tableSchemas = new ArrayList<>();
        for (DomainTable dt : tables) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("tableId", dt.getId());
            schema.put("tableName", dt.getTableName());
            schema.put("schemaName", dt.getSchemaName());
            schema.put("datasourceId", dt.getDatasourceId());

            // Try to fetch actual schema info (columns, PK)
            try {
                TableSchema ts = dataSourceService.getTableSchema(dt.getDatasourceId(),
                        dt.getSchemaName(), dt.getTableName());
                if (ts != null) {
                    if (ts.getPrimaryKey() != null && !ts.getPrimaryKey().isEmpty()) {
                        schema.put("primaryKey", ts.getPrimaryKey());
                    }
                    if (ts.getColumns() != null) {
                        List<Map<String, Object>> columns = new ArrayList<>();
                        for (var col : ts.getColumns()) {
                            Map<String, Object> c = new LinkedHashMap<>();
                            c.put("name", col.getName());
                            c.put("type", col.getType());
                            if (col.getComment() != null && !col.getComment().isEmpty()) {
                                c.put("comment", col.getComment());
                            }
                            columns.add(c);
                        }
                        schema.put("columns", columns);
                    }
                }
            } catch (Exception e) {
                schema.put("schemaError", "unavailable: " + e.getMessage());
            }
            tableSchemas.add(schema);
        }

        // Build relationship summaries with table names (not just IDs)
        List<Map<String, Object>> relSummaries = new ArrayList<>();
        for (TableRelationship r : relationships) {
            Map<String, Object> rel = new LinkedHashMap<>();
            rel.put("id", r.getId());
            rel.put("fromTable", tableIdToName.getOrDefault(r.getSourceTableId(), r.getSourceTableId()));
            rel.put("toTable", tableIdToName.getOrDefault(r.getTargetTableId(), r.getTargetTableId()));
            rel.put("fromTableId", r.getSourceTableId());
            rel.put("toTableId", r.getTargetTableId());
            rel.put("relationshipType", r.getRelationshipType() != null ? r.getRelationshipType().name() : null);
            rel.put("joinType", r.getJoinType() != null ? r.getJoinType().name() : null);
            rel.put("joinCondition", r.getJoinCondition());

            // Parse source/target columns from JSON
            try {
                rel.put("fromColumns", objectMapper.readTree(r.getSourceColumns()));
            } catch (Exception e) {
                rel.put("fromColumns", r.getSourceColumns());
            }
            try {
                rel.put("toColumns", objectMapper.readTree(r.getTargetColumns()));
            } catch (Exception e) {
                rel.put("toColumns", r.getTargetColumns());
            }

            rel.put("confidence", r.getConfidence());
            rel.put("discoveryMethod", r.getDiscoveryMethod() != null ? r.getDiscoveryMethod().name() : null);
            rel.put("description", r.getDescription());
            relSummaries.add(rel);
        }

        // Build a compact LLM-friendly text summary for system prompt injection
        StringBuilder llmContext = new StringBuilder();
        llmContext.append("## 领域数据目录 (Domain Data Catalog)\n\n");
        llmContext.append("### 表结构 (Tables)\n");
        for (Map<String, Object> t : tableSchemas) {
            llmContext.append(String.format("- **%s**", t.get("tableName")));
            if (t.get("schemaName") != null) {
                llmContext.append(String.format(" (schema: %s)", t.get("schemaName")));
            }
            if (t.get("primaryKey") != null) {
                llmContext.append(String.format(" [PK: %s]", t.get("primaryKey")));
            }
            llmContext.append("\n");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> cols = (List<Map<String, Object>>) t.get("columns");
            if (cols != null) {
                // 折叠时间点列（v0000..v2355 这类每5分钟采样点）为单一逻辑列，
                // 避免逐列展开成数百个 dataProperty 导致 LLM 输出 token 爆炸、静默丢列。
                for (Map<String, Object> c : collapseTimePointColumns(cols)) {
                    llmContext.append(String.format("  - `%s` : %s", c.get("name"), c.get("type")));
                    if (c.get("comment") != null) {
                        llmContext.append(String.format(" -- %s", c.get("comment")));
                    }
                    llmContext.append("\n");
                }
            }
        }
        llmContext.append("\n### 表关系 (Relationships)\n");
        for (Map<String, Object> r : relSummaries) {
            llmContext.append(String.format("- **%s** → **%s**", r.get("fromTable"), r.get("toTable")));
            if (r.get("joinType") != null) {
                llmContext.append(String.format(" [%s]", r.get("joinType")));
            }
            if (r.get("relationshipType") != null) {
                llmContext.append(String.format(" (%s)", r.get("relationshipType")));
            }
            if (r.get("fromColumns") != null) {
                llmContext.append(String.format(" ON %s.%s = %s.%s",
                        r.get("fromTable"), r.get("fromColumns"),
                        r.get("toTable"), r.get("toColumns")));
            }
            if (r.get("joinCondition") != null) {
                llmContext.append(String.format(" | condition: %s", r.get("joinCondition")));
            }
            if (r.get("description") != null) {
                llmContext.append(String.format(" | note: %s", r.get("description")));
            }
            llmContext.append("\n");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("domainId", domainId);
        result.put("tableCount", tables.size());
        result.put("relationshipCount", relationships.size());
        result.put("tables", tableSchemas);
        result.put("relationships", relSummaries);
        result.put("llmContext", llmContext.toString());

        return Result.success(result);
    }

    /**
     * 折叠时间点列：把连续的时点采样列（vHHMM 如 v0000、v0005…v2355 每5分钟一个采样点；
     * time_NN 如 time_00…time_23 每小时一个采样点）合并为单一逻辑列，
     * 供 LLM 生成一个测量值数据属性，而非数百个独立属性，避免输出 token 爆炸后静默丢列。
     * 仅作用于 llmContext 提示词文本，不影响 tables 结构化返回的完整列清单。
     */
    private java.util.List<Map<String, Object>> collapseTimePointColumns(java.util.List<Map<String, Object>> cols) {
        // 匹配两类时间点列：vHHMM（遥测/模拟量 5min 采样）与 time_NN（按小时切片）。
        // 用 CASE_INSENSITIVE 覆盖 TIME_NN / Time_NN 等大小写变体。
        java.util.regex.Pattern timePointPattern = java.util.regex.Pattern.compile(
                "^[vV]\\d{4}$|^time_?\\d+$", java.util.regex.Pattern.CASE_INSENSITIVE);
        java.util.List<Map<String, Object>> merged = new java.util.ArrayList<>();
        java.util.List<Map<String, Object>> pending = new java.util.ArrayList<>();
        for (Map<String, Object> c : cols) {
            String name = c.get("name") != null ? c.get("name").toString() : "";
            if (timePointPattern.matcher(name).matches()) {
                pending.add(c);
            } else {
                if (!pending.isEmpty()) {
                    merged.add(buildMergedTimePointColumn(pending));
                    pending.clear();
                }
                merged.add(c);
            }
        }
        if (!pending.isEmpty()) {
            merged.add(buildMergedTimePointColumn(pending));
        }
        return merged;
    }

    private Map<String, Object> buildMergedTimePointColumn(java.util.List<Map<String, Object>> timePointCols) {
        // 按名称排序取首尾，保证范围形如 v0000..v2355 或 time_00..time_23，不受输入顺序影响
        java.util.List<Map<String, Object>> sorted = new java.util.ArrayList<>(timePointCols);
        sorted.sort(java.util.Comparator.comparing(c -> c.get("name") != null ? c.get("name").toString() : ""));
        String first = sorted.get(0).get("name").toString();
        String last = sorted.get(sorted.size() - 1).get("name").toString();
        String type = sorted.get(0).get("type") != null ? sorted.get(0).get("type").toString() : "unknown";
        Map<String, Object> merged = new java.util.LinkedHashMap<>();
        merged.put("name", first + ".." + last);
        merged.put("type", type);
        merged.put("comment", String.format(
                "%d个时间点采样列（%s..%s），合并为单一测量值数据属性，IRI 建议 :measurementValue",
                sorted.size(), first, last));
        return merged;
    }
}
