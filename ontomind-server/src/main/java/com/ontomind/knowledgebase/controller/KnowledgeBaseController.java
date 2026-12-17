package com.ontomind.knowledgebase.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ontomind.mdp.MdpCatalogNotifier;
import com.ontomind.common.response.Result;
import com.ontomind.knowledgebase.model.KnowledgeBase;
import com.ontomind.knowledgebase.service.KnowledgeBaseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/v1/knowledge-bases")
@RequiredArgsConstructor
@Tag(name = "知识库管理", description = "RAG 向量知识库与图知识库的连接注册、测试、浏览与查询")
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;
    private final MdpCatalogNotifier mdpCatalogNotifier;
    private final ObjectMapper objectMapper;

    @Operation(summary = "获取知识库统计（租户数、实例总数）")
    @GetMapping("/stats")
    public Result<Map<String, Long>> stats() {
        long tenantCount = knowledgeBaseService.countDistinctTenants();
        long totalCount = knowledgeBaseService.countAll();
        return Result.success(Map.of("tenantCount", tenantCount, "totalCount", totalCount));
    }

    @Operation(summary = "创建知识库")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    public Result<KnowledgeBase> create(@Valid @RequestBody KnowledgeBase knowledgeBase) {
        KnowledgeBase result = knowledgeBaseService.create(knowledgeBase);
        mdpCatalogNotifier.notifyRefresh("KnowledgeBaseController.create");
        return Result.success(maskConfigSecrets(result));
    }

    @Operation(summary = "获取知识库列表（分页，不含敏感配置字段）")
    @GetMapping
    public Result<Map<String, Object>> list(
            @RequestParam(defaultValue = "default") String tenantId,
            @RequestParam(required = false) String category,
            @RequestParam(required = false, defaultValue = "0") int page,
            @RequestParam(required = false, defaultValue = "10") int size,
            @RequestParam(defaultValue = "false") boolean allTenants) {
        Pageable pageable = page >= 0 && size > 0 ? PageRequest.of(page, size) : Pageable.unpaged();
        Page<KnowledgeBase> dataPage = knowledgeBaseService.list(tenantId, category, pageable, allTenants);

        // 排除 configJson 敏感字段，避免泄露连接密码
        List<Map<String, Object>> safeContent = dataPage.getContent().stream()
                .map(this::toSafeMap)
                .collect(Collectors.toList());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", safeContent);
        result.put("totalElements", dataPage.getTotalElements());
        result.put("totalPages", dataPage.getTotalPages());
        result.put("number", dataPage.getNumber());
        result.put("size", dataPage.getSize());
        return Result.success(result);
    }

    /** 构建安全的列表项 Map，排除 configJson（含密码等敏感字段） */
    private Map<String, Object> toSafeMap(KnowledgeBase kb) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", kb.getId());
        m.put("tenantId", kb.getTenantId());
        m.put("name", kb.getName());
        m.put("description", kb.getDescription());
        m.put("category", kb.getCategory());
        m.put("backend", kb.getBackend());
        m.put("status", kb.getStatus());
        m.put("lastConnectedAt", kb.getLastConnectedAt());
        m.put("createdAt", kb.getCreatedAt());
        m.put("updatedAt", kb.getUpdatedAt());
        // 明确排除 configJson
        return m;
    }

    @Operation(summary = "获取知识库详情（含 configJson，敏感字段已脱敏，用于编辑）")
    @GetMapping("/{id}")
    public Result<Map<String, Object>> getById(@PathVariable String id) {
        KnowledgeBase kb = knowledgeBaseService.getById(id);
        maskConfigSecrets(kb);
        Map<String, Object> m = toSafeMap(kb);
        m.put("configJson", kb.getConfigJson());
        m.put("hasCredentials", kb.isHasCredentials());
        return Result.success(m);
    }

    @Operation(summary = "更新知识库")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    public Result<KnowledgeBase> update(@PathVariable String id, @RequestBody KnowledgeBase knowledgeBase) {
        KnowledgeBase result = knowledgeBaseService.update(id, knowledgeBase);
        mdpCatalogNotifier.notifyRefresh("KnowledgeBaseController.update");
        return Result.success(maskConfigSecrets(result));
    }

    @Operation(summary = "删除知识库")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        knowledgeBaseService.delete(id);
        mdpCatalogNotifier.notifyRefresh("KnowledgeBaseController.delete");
        return Result.success();
    }

    @Operation(summary = "批量删除知识库")
    @PostMapping("/batch-delete")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public Result<Void> batchDelete(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的知识库");
        }
        for (String id : ids) {
            knowledgeBaseService.delete(id);
        }
        mdpCatalogNotifier.notifyRefresh("KnowledgeBaseController.batchDelete");
        return Result.success();
    }

    @Operation(summary = "测试知识库连接")
    @PostMapping("/{id}/test-connection")
    public Result<KnowledgeBaseService.ConnectionTestResult> testConnection(@PathVariable String id) {
        return Result.success(knowledgeBaseService.testConnection(id));
    }

    @Operation(summary = "浏览知识库（索引/图列表）")
    @GetMapping("/{id}/browse")
    public Result<KnowledgeBaseService.BrowseResult> browse(@PathVariable String id) {
        return Result.success(knowledgeBaseService.browse(id));
    }

    @Operation(summary = "RAG: 向量相似性搜索")
    @PostMapping("/{id}/search")
    public Result<KnowledgeBaseService.SearchResult> search(
            @PathVariable String id,
            @RequestBody Map<String, Object> body) {
        String query = (String) body.getOrDefault("query", "");
        int topK = body.containsKey("topK") ? ((Number) body.get("topK")).intValue() : 10;
        return Result.success(knowledgeBaseService.search(id, query, topK));
    }

    @Operation(summary = "Graph: 获取图 Schema（标签、属性、关系、样本数据）")
    @GetMapping("/{id}/schema")
    public Result<KnowledgeBaseService.GraphSchemaResult> graphSchema(@PathVariable String id) {
        return Result.success(knowledgeBaseService.probeSchema(id));
    }

    @Operation(summary = "Graph: 执行图查询")
    @PostMapping("/{id}/query")
    public Result<KnowledgeBaseService.QueryResult> executeQuery(
            @PathVariable String id,
            @RequestBody Map<String, Object> body) {
        String query = (String) body.getOrDefault("query", "");
        String language = (String) body.getOrDefault("language", "cypher");
        return Result.success(knowledgeBaseService.executeQuery(id, query, language));
    }

    /** 知识库 configJson 中的敏感凭据字段名（与 KnowledgeBaseServiceImpl.SENSITIVE_KEYS 保持一致） */
    private static final java.util.Set<String> SENSITIVE_KEYS = java.util.Set.of("api_key", "password", "connection_string");

    /** 回显脱敏：把 configJson 里的敏感字段（api_key/password/connection_string）置空，仅用 hasCredentials 标记“已配置” */
    private KnowledgeBase maskConfigSecrets(KnowledgeBase kb) {
        if (kb == null || kb.getConfigJson() == null || kb.getConfigJson().isBlank()) {
            return kb;
        }
        try {
            JsonNode root = objectMapper.readTree(kb.getConfigJson());
            if (root instanceof ObjectNode node) {
                for (String key : SENSITIVE_KEYS) {
                    if (node.hasNonNull(key) && !node.get(key).asText("").isEmpty()) {
                        kb.setHasCredentials(true);
                        node.put(key, "");
                    }
                }
                kb.setConfigJson(objectMapper.writeValueAsString(node));
            }
        } catch (Exception e) {
            // 非法 JSON 置空，避免序列化失败
            kb.setConfigJson("");
        }
        return kb;
    }
}
