package com.ontomind.buildtask.controller;

import com.ontomind.buildtask.model.BuildTask;
import com.ontomind.buildtask.service.BuildTaskService;
import com.ontomind.common.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 构建任务控制器
 */
@RestController
@RequestMapping("/api/v1/build-tasks")
@RequiredArgsConstructor
@Tag(name = "构建任务管理", description = "本体构建任务的创建、查询和取消")
public class BuildTaskController {

    private final BuildTaskService buildTaskService;

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    @Operation(summary = "触发构建任务", description = "创建并触发一个新的本体构建任务")
    public Result<BuildTask> create(@Valid @RequestBody BuildTask buildTask) {
        return Result.success(buildTaskService.create(buildTask));
    }

    @GetMapping
    @Operation(summary = "查询所有构建任务（分页）", description = "获取构建任务列表，排除 progressJson/sourcesJson/optionsJson 大字段")
    public Result<Map<String, Object>> findAll(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<BuildTask> result = buildTaskService.findAll(pageable);
        return Result.success(buildPageResult(result, BuildTaskController::toSummaryMap));
    }

    private static Map<String, Object> buildPageResult(Page<BuildTask> page,
            java.util.function.Function<BuildTask, Map<String, Object>> mapper) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("content", page.getContent().stream().map(mapper).collect(Collectors.toList()));
        r.put("totalElements", page.getTotalElements());
        r.put("totalPages", page.getTotalPages());
        r.put("number", page.getNumber());
        r.put("size", page.getSize());
        return r;
    }

    /** 列表排除 progressJson, sourcesJson, optionsJson */
    private static Map<String, Object> toSummaryMap(BuildTask t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.getId());
        m.put("tenantId", t.getTenantId());
        m.put("ontologyId", t.getOntologyId());
        m.put("name", t.getName());
        m.put("status", t.getStatus());
        m.put("startedAt", t.getStartedAt());
        m.put("completedAt", t.getCompletedAt());
        m.put("createdAt", t.getCreatedAt());
        return m;
    }

    @GetMapping("/{taskId}")
    @Operation(summary = "查询构建任务详情", description = "根据ID获取构建任务详细信息")
    public Result<BuildTask> findById(@PathVariable String taskId) {
        return Result.success(buildTaskService.findById(taskId));
    }

    @GetMapping("/{taskId}/progress")
    @Operation(summary = "获取任务进度", description = "获取构建任务的实时进度信息")
    public Result<Map<String, Object>> getProgress(@PathVariable String taskId) {
        return Result.success(buildTaskService.getProgress(taskId));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{taskId}/cancel")
    @Operation(summary = "取消构建任务", description = "取消正在运行或等待中的构建任务")
    public Result<BuildTask> cancel(@PathVariable String taskId) {
        return Result.success(buildTaskService.cancel(taskId));
    }
}
