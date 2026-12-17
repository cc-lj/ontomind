package com.ontomind.monitor.controller;

import com.ontomind.common.response.Result;
import com.ontomind.monitor.service.MonitorAlertService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 历史日志告警控制器：容器告警 + 作业类告警的统一查询（历史表格 / 每日趋势）、删除、手工恢复。
 * 数据落库见 {@code ContainerLogAlertScheduler}（容器）与 {@code JobAlertScheduler}（作业类）。
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/monitor/alerts")
@RequiredArgsConstructor
@Tag(name = "系统监控", description = "历史日志告警：容器 + 作业类告警的统一查询/删除/恢复")
public class MonitorAlertController {

    private final MonitorAlertService monitorAlertService;

    @GetMapping("/history")
    @Operation(summary = "历史告警列表", description = "容器 + 作业类告警合并分页查询，支持分类/状态/关键字过滤")
    public Result<Map<String, Object>> history(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String keyword) {
        return Result.success(monitorAlertService.history(page, size, status, category, keyword));
    }

    @GetMapping("/trend")
    @Operation(summary = "每日告警数趋势", description = "近 N 天（默认 30）每日告警数量，零填充缺失天")
    public Result<List<Map<String, Object>>> trend(@RequestParam(defaultValue = "30") int days) {
        int d = Math.max(1, Math.min(365, days));
        return Result.success(monitorAlertService.trend(d));
    }

    @DeleteMapping("/{category}/{id}")
    @Operation(summary = "删除告警", description = "软删除指定告警（category=container/build/pipeline），扫描器不再重建")
    public Result<Void> delete(@PathVariable String category, @PathVariable String id) {
        monitorAlertService.delete(category, id);
        return Result.success();
    }

    @PutMapping("/{category}/{id}/resolve")
    @Operation(summary = "手工恢复", description = "把指定告警置为已恢复并打上手工恢复标记，扫描器不再强制回 active")
    public Result<Void> resolve(@PathVariable String category, @PathVariable String id) {
        monitorAlertService.resolve(category, id);
        return Result.success();
    }
}
