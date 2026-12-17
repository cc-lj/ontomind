package com.ontomind.workshop.controller;

import com.ontomind.common.response.Result;
import com.ontomind.workshop.model.WorkshopApp;
import com.ontomind.workshop.service.WorkshopAppService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Workshop 应用管理控制器
 * 参照 SopController 模式：CRUD + 分页列表（排除大字段）
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/workshop/apps")
@RequiredArgsConstructor
@Tag(name = "Workshop应用管理", description = "Workshop App 的增删改查、发布、克隆")
public class WorkshopAppController {

    private final WorkshopAppService workshopAppService;

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    @Operation(summary = "创建 Workshop 应用")
    public Result<WorkshopApp> create(@Valid @RequestBody WorkshopApp app) {
        return Result.success(workshopAppService.create(app));
    }

    @GetMapping
    @Operation(summary = "查询 Workshop 应用列表（分页）", description = "获取所有应用，排除 configJson 大字段")
    public Result<Map<String, Object>> findAll(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String search) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("updatedAt").descending());
        Page<WorkshopApp> result;
        if (search != null && !search.isBlank()) {
            result = workshopAppService.search(search, pageable);
        } else {
            result = workshopAppService.findAll(pageable);
        }
        return Result.success(buildPageResult(result));
    }

    @GetMapping("/{id}")
    @Operation(summary = "查询 Workshop 应用详情", description = "根据 ID 获取应用完整信息（含 configJson）")
    public Result<WorkshopApp> findById(@PathVariable String id) {
        return Result.success(workshopAppService.findById(id));
    }

    @GetMapping("/slug/{slug}")
    @Operation(summary = "根据发布短链查询", description = "用于 Runtime 公开访问")
    public Result<WorkshopApp> findBySlug(@PathVariable String slug) {
        return Result.success(workshopAppService.findBySlug(slug));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    @Operation(summary = "更新 Workshop 应用", description = "更新应用基本信息或配置")
    public Result<WorkshopApp> update(@PathVariable String id, @Valid @RequestBody WorkshopApp app) {
        return Result.success(workshopAppService.update(id, app));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    @Operation(summary = "删除 Workshop 应用")
    public Result<Void> delete(@PathVariable String id) {
        workshopAppService.delete(id);
        return Result.success();
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/publish")
    @Operation(summary = "发布 Workshop 应用", description = "生成发布短链，状态改为 published")
    public Result<Map<String, Object>> publish(@PathVariable String id) {
        WorkshopApp published = workshopAppService.publish(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("slug", published.getPublishedSlug());
        result.put("status", published.getStatus());
        return Result.success(result);
    }

    @GetMapping("/{id}/published-urls")
    @Operation(summary = "获取发布链接列表", description = "获取应用所有发布链接及其状态")
    public Result<List<Map<String, Object>>> getPublishedUrls(@PathVariable String id) {
        return Result.success(workshopAppService.getPublishedUrls(id));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/published-urls/{urlId}/status")
    @Operation(summary = "更新发布链接状态", description = "上线或下线发布链接")
    public Result<Void> updatePublishedUrlStatus(
            @PathVariable String id,
            @PathVariable String urlId,
            @RequestBody Map<String, String> body) {
        String status = body.getOrDefault("status", "STOPPED");
        workshopAppService.updatePublishedUrlStatus(urlId, status);
        return Result.success(null);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/published-urls/{urlId}")
    @Operation(summary = "删除发布链接", description = "删除发布链接记录")
    public Result<Void> deletePublishedUrl(
            @PathVariable String id,
            @PathVariable String urlId) {
        workshopAppService.deletePublishedUrl(urlId);
        return Result.success(null);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/clone")
    @Operation(summary = "克隆 Workshop 应用")
    public Result<WorkshopApp> clone(@PathVariable String id) {
        return Result.success(workshopAppService.clone(id));
    }

    /** 构建分页响应（排除 configJson 大字段） */
    private Map<String, Object> buildPageResult(Page<WorkshopApp> page) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", page.getContent().stream()
                .map(WorkshopAppController::toAppSummaryMap)
                .collect(Collectors.toList()));
        result.put("totalElements", page.getTotalElements());
        result.put("totalPages", page.getTotalPages());
        result.put("number", page.getNumber());
        result.put("size", page.getSize());
        return result;
    }

    /** 列表轻量 Map：排除 configJson 大字段 */
    private static Map<String, Object> toAppSummaryMap(WorkshopApp app) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", app.getId());
        m.put("name", app.getName());
        m.put("description", app.getDescription());
        m.put("icon", app.getIcon());
        m.put("ontologyModelId", app.getOntologyModelId());
        m.put("theme", app.getTheme());
        m.put("status", app.getStatus());
        m.put("publishedSlug", app.getPublishedSlug());
        m.put("createdBy", app.getCreatedBy());
        m.put("createdAt", app.getCreatedAt());
        m.put("updatedAt", app.getUpdatedAt());
        return m;
    }

    // ==================== 版本管理 ====================

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/versions")
    @Operation(summary = "保存版本快照", description = "保存当前应用配置为新版本或覆盖最新版本")
    public Result<WorkshopApp> saveVersion(@PathVariable String id, @RequestBody Map<String, String> body) {
        return Result.success(workshopAppService.saveVersion(id,
                body.get("configSnapshot"),
                body.get("changeDescription"),
                body.get("changedBy"),
                !"false".equals(body.get("createNewVersion"))
        ));
    }

    @GetMapping("/{id}/versions")
    @Operation(summary = "版本历史", description = "获取应用的所有版本快照（不含快照内容）")
    public Result<java.util.List<java.util.Map<String, Object>>> getVersions(@PathVariable String id) {
        return Result.success(workshopAppService.getVersions(id));
    }

    @GetMapping("/{id}/versions/{versionId}")
    @Operation(summary = "版本详情", description = "获取指定版本快照的完整内容")
    public Result<java.util.Map<String, Object>> getVersion(@PathVariable String id, @PathVariable String versionId) {
        return Result.success(workshopAppService.getVersion(id, versionId));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/versions/{versionId}/restore")
    @Operation(summary = "恢复版本", description = "恢复到指定历史版本（当前状态会先被保存为新版本）")
    public Result<WorkshopApp> restoreVersion(@PathVariable String id, @PathVariable String versionId) {
        return Result.success(workshopAppService.restoreVersion(id, versionId));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/versions/{versionId}")
    @Operation(summary = "删除版本", description = "删除指定版本快照")
    public Result<Void> deleteVersion(@PathVariable String id, @PathVariable String versionId) {
        workshopAppService.deleteVersion(id, versionId);
        return Result.success();
    }
}
