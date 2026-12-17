package com.ontomind.decision.controller;

import com.ontomind.common.response.Result;
import com.ontomind.decision.dto.DecisionRecordRequest;
import com.ontomind.decision.model.Decision;
import com.ontomind.decision.scheduler.DecisionArchiveScheduler;
import com.ontomind.decision.service.DecisionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/**
 * 决策审计接口。
 * <p>
 * 上报接口（POST）供 Agent 内部 fire-and-forget 调用（SecurityConfig 已放行 /api/v1/decisions/**）。
 */
@RestController
@RequestMapping("/api/v1/decisions")
@RequiredArgsConstructor
@Tag(name = "决策审计", description = "决策一等节点 + PROV-O 溯源")
public class DecisionController {

    private final DecisionService decisionService;
    private final DecisionArchiveScheduler decisionArchiveScheduler;

    /** 单次批量删除的最大条数，防止 IN 子句过长触发 PG 参数上限或性能问题 */
    private static final int MAX_BATCH_DELETE = 500;

    /** 上报一个决策（Agent 埋点，fire-and-forget） */
    @PostMapping
    @Operation(summary = "上报决策")
    public Result<Decision> record(@RequestBody DecisionRecordRequest req) {
        return Result.success(decisionService.record(req));
    }

    /** 分页列表 */
    @GetMapping
    @Operation(summary = "决策列表")
    public Result<Page<Decision>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "createdAt") String sortBy,
            @RequestParam(defaultValue = "desc") String sortDir,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String instanceId,
            @RequestParam(required = false) String actorId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        Sort sort = sortDir.equalsIgnoreCase("asc")
                ? Sort.by(sortBy).ascending()
                : Sort.by(sortBy).descending();
        Pageable pageable = PageRequest.of(page, size, sort);
        LocalDateTime fromTime = parseTime(from);
        LocalDateTime toTime = parseTime(to);
        return Result.success(decisionService.list(type, instanceId, actorId, keyword, fromTime, toTime, pageable));
    }

    /** 任务流程列表（一次智能体运行 = 一个任务） */
    @GetMapping("/tasks")
    @Operation(summary = "任务流程列表")
    public Result<List<Map<String, Object>>> listTasks(
            @RequestParam(required = false) String instanceId,
            @RequestParam(required = false) String actorId) {
        return Result.success(decisionService.listTasks(instanceId, actorId));
    }

    /** 任务流程详情：根决策 + 步骤决策序列 */
    @GetMapping("/tasks/{taskId}")
    @Operation(summary = "任务流程详情")
    public Result<Map<String, Object>> taskFlow(@PathVariable String taskId) {
        return Result.success(decisionService.getTaskFlow(taskId));
    }

    /** 详情 */
    @GetMapping("/{id}")
    @Operation(summary = "决策详情")
    public Result<Map<String, Object>> detail(@PathVariable String id) {
        return Result.success(decisionService.getDetail(id));
    }

    /** PROV-O 溯源子图（G6 渲染用） */
    @GetMapping("/{id}/provenance")
    @Operation(summary = "PROV-O 溯源图")
    public Result<Map<String, Object>> provenance(@PathVariable String id) {
        return Result.success(decisionService.getProvenance(id));
    }

    /** 相似历史决策 */
    @GetMapping("/{id}/similar")
    @Operation(summary = "相似历史决策")
    public Result<List<Decision>> similar(@PathVariable String id) {
        return Result.success(decisionService.getSimilar(id));
    }

    /** 批量删除决策（破坏性操作，仅管理员） */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/batch-delete")
    @Operation(summary = "批量删除决策")
    public Result<Integer> batchDelete(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.success(0);
        }
        if (ids.size() > MAX_BATCH_DELETE) {
            return Result.badRequest("单次批量删除最多 " + MAX_BATCH_DELETE + " 条，当前 " + ids.size() + " 条");
        }
        return Result.success(decisionService.delete(ids));
    }

    /** 归档决策对象列表（MinIO 冷存储，供「非结构化数据管理」浏览） */
    @GetMapping("/archive")
    @Operation(summary = "归档决策对象列表")
    public Result<List<Map<String, Object>>> listArchived() {
        return Result.success(decisionService.listArchivedDecisions());
    }

    /** 手工触发归档（仅管理员）：先登记历史归档对象，再把全部决策转存冷存储 */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/archive/run")
    @Operation(summary = "手工触发决策归档")
    public Result<Integer> runArchive() {
        return Result.success(decisionService.triggerArchive());
    }

    /** 按保留期立即执行归档（等价于定时任务逻辑，尊重 retention-days 与 archive-enabled） */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/archive/run-retention")
    @Operation(summary = "按保留期立即执行归档")
    public Result<Integer> runRetentionArchive() {
        return Result.success(decisionArchiveScheduler.archiveExpiredDecisions());
    }

    /** 下载单个归档决策 JSON（仅允许 decision-archive/ 前缀） */
    @GetMapping("/archive/download")
    @Operation(summary = "下载归档决策 JSON")
    public ResponseEntity<byte[]> downloadArchived(@RequestParam("key") String key) {
        byte[] bytes = decisionService.readArchivedDecision(key);
        String filename = key.substring(key.lastIndexOf('/') + 1);
        String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename*=UTF-8''" + encoded)
                .body(bytes);
    }

    private LocalDateTime parseTime(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return LocalDateTime.parse(s);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
