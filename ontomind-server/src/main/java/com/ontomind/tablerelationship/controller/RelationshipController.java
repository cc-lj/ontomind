package com.ontomind.tablerelationship.controller;

import com.ontomind.common.response.Result;
import com.ontomind.tablerelationship.dto.RelationshipCreateRequest;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import com.ontomind.tablerelationship.service.RelationshipService;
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

import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/v1/table-relationships/relationships")
@RequiredArgsConstructor
@Tag(name = "关系管理", description = "表关系的 CRUD + 批量操作")
public class RelationshipController {

    private final RelationshipService relationshipService;

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    @Operation(summary = "手动创建关系")
    public Result<?> createRelationship(@Valid @RequestBody RelationshipCreateRequest request,
                                        @RequestParam String domainId) {
        TableRelationship rel = relationshipService.createRelationship(domainId, request);
        return Result.success(rel);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{relationshipId}")
    @Operation(summary = "更新关系")
    public Result<?> updateRelationship(@PathVariable String relationshipId,
                                        @Valid @RequestBody RelationshipCreateRequest request) {
        TableRelationship rel = relationshipService.updateRelationship(relationshipId, request);
        return Result.success(rel);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{relationshipId}")
    @Operation(summary = "删除关系")
    public Result<?> deleteRelationship(@PathVariable String relationshipId,
                                        @RequestParam String domainId) {
        relationshipService.deleteRelationship(relationshipId, domainId);
        return Result.success("关系已删除");
    }

    @GetMapping("/{relationshipId}")
    @Operation(summary = "获取关系详情（含表名等扩展信息）")
    public Result<?> getRelationship(@PathVariable String relationshipId) {
        Map<String, Object> detail = relationshipService.getRelationshipDetail(relationshipId);
        return Result.success(detail);
    }

    @GetMapping
    @Operation(summary = "分页列出关系")
    public Result<?> listRelationships(@RequestParam String domainId,
                                       @RequestParam(defaultValue = "0") int page,
                                       @RequestParam(defaultValue = "50") int size,
                                       @RequestParam(required = false) String method,
                                       @RequestParam(required = false) Double minConfidence) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<TableRelationship> result;

        if (method != null && !method.isBlank()) {
            try {
                DiscoveryMethod dm = DiscoveryMethod.valueOf(method.toUpperCase());
                result = relationshipService.listByMethod(domainId, dm, pageable);
            } catch (IllegalArgumentException e) {
                return Result.badRequest("不支持的方法类型: " + method);
            }
        } else if (minConfidence != null) {
            result = relationshipService.listByMinConfidence(domainId, minConfidence, pageable);
        } else {
            result = relationshipService.listRelationships(domainId, pageable);
        }

        return Result.success(result);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/batch/confirm")
    @Operation(summary = "批量确认关系")
    public Result<?> batchConfirm(@RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<String> ids = (List<String>) body.get("relationshipIds");
        String domainId = (String) body.get("domainId");
        if (ids == null || ids.isEmpty()) {
            return Result.badRequest("relationshipIds 不能为空");
        }
        int count = relationshipService.batchConfirm(ids, domainId);
        return Result.success("已确认 " + count + " 个关系");
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/batch/delete")
    @Operation(summary = "批量删除关系")
    public Result<?> batchDelete(@RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<String> ids = (List<String>) body.get("relationshipIds");
        String domainId = (String) body.get("domainId");
        if (ids == null || ids.isEmpty()) {
            return Result.badRequest("relationshipIds 不能为空");
        }
        int count = relationshipService.batchDelete(ids, domainId);
        return Result.success("已删除 " + count + " 个关系");
    }
}
