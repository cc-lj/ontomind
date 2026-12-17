package com.ontomind.api.controller;

import com.ontomind.common.response.Result;
import com.ontomind.monitor.model.ContainerLogAlert;
import com.ontomind.monitor.repository.ContainerLogAlertRepository;
import com.ontomind.monitor.service.ContainerLogQueryService;
import com.ontomind.monitor.service.SystemResourceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统监控控制器：容器日志告警（系统类告警）与系统资源监控（CPU/内存/磁盘/网络 IO）。
 * 容器日志告警由 {@code ContainerLogAlertScheduler} 每 5 分钟扫描 docker 日志并落库，本接口只查库。
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/monitor")
@RequiredArgsConstructor
@Tag(name = "系统监控", description = "容器日志告警与系统资源监控")
public class MonitorController {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ContainerLogAlertRepository alertRepository;
    private final SystemResourceService systemResourceService;
    private final ContainerLogQueryService containerLogQueryService;

    @GetMapping("/container-alerts")
    @Operation(summary = "容器日志告警", description = "查询已沉淀的容器日志告警（每 5 分钟扫描落库），按容器分组返回；active 全量 + resolved 最近 200 条")
    public Result<List<Map<String, Object>>> containerAlerts() {
        // active 告警 = 最近 10 分钟内仍出现的错误，数量天然很小，全量返回；
        // resolved 告警会随 30 天保留期无限累积，只取最近 N 条，避免全量拉取（含 message/AI 分析大字段）撑爆前端。
        final int RESOLVED_LIMIT = 200;
        final int ACTIVE_LIMIT = 1000; // 防御性上限：异常极多时也不让响应无限膨胀
        List<ContainerLogAlert> active = alertRepository.findByDeletedFalseAndStatusOrderByLastSeenAtDesc(
                "active", PageRequest.of(0, ACTIVE_LIMIT));
        List<ContainerLogAlert> resolved = alertRepository.findByDeletedFalseAndStatusOrderByLastSeenAtDesc(
                "resolved", PageRequest.of(0, RESOLVED_LIMIT));
        List<ContainerLogAlert> all = new ArrayList<>(active.size() + resolved.size());
        all.addAll(active);
        all.addAll(resolved);
        all.sort(Comparator.comparing(ContainerLogAlert::getLastSeenAt).reversed());

        List<Map<String, Object>> result = new ArrayList<>();
        // 按容器分组：先按 last_seen_at 倒序，顺序遍历时用 LinkedHashMap 保持容器首次出现顺序
        Map<String, Map<String, Object>> byContainer = new LinkedHashMap<>();
        for (ContainerLogAlert a : all) {
            Map<String, Object> entry = byContainer.computeIfAbsent(a.getContainer(), k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("container", a.getContainer());
                m.put("image", a.getImage());
                m.put("lines", new ArrayList<Map<String, Object>>());
                return m;
            });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> lines = (List<Map<String, Object>>) entry.get("lines");
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("id", a.getId());
            line.put("level", a.getLevel());
            line.put("status", a.getStatus() == null ? "active" : a.getStatus());
            line.put("message", a.getMessage());
            line.put("reason", a.getReason());
            line.put("aiTitle", a.getAiTitle());
            line.put("aiSummary", a.getAiSummary());
            line.put("aiSuggestion", a.getAiSuggestion());
            line.put("time", a.getLastSeenAt() == null ? null : a.getLastSeenAt().format(TIME_FMT));
            lines.add(line);
        }
        result.addAll(byContainer.values());
        return Result.success(result);
    }

    @GetMapping("/container-alerts/count")
    @Operation(summary = "容器日志告警计数", description = "active/resolved 告警总数（与列表截断无关，供前端展示准确的异常/已消解统计）")
    public Result<Map<String, Long>> containerAlertCounts() {
        long active = alertRepository.countByDeletedFalseAndStatus("active");
        long resolved = alertRepository.countByDeletedFalseAndStatus("resolved");
        return Result.success(Map.of("activeCount", active, "resolvedCount", resolved));
    }

    @GetMapping("/system-resources")
    @Operation(summary = "系统资源监控", description = "采集 CPU / 内存 / 磁盘 / 网络 IO 使用情况")
    public Result<Map<String, Object>> systemResources() {
        return Result.success(systemResourceService.getResources());
    }

    @GetMapping("/containers")
    @Operation(summary = "容器列表", description = "列出运行中的 docker 容器（名称/镜像/状态），供 Agent 值守按需拉取日志时发现容器名")
    public Result<List<Map<String, String>>> containers() {
        return Result.success(containerLogQueryService.listContainers());
    }

    @GetMapping("/container-logs")
    @Operation(summary = "容器日志查询", description = "按需查询指定容器某个时间段的日志（server 侧执行 docker logs），供 Agent 值守落成文件下载")
    public Result<Map<String, Object>> containerLogs(
            @RequestParam String container,
            @RequestParam(required = false) String since,
            @RequestParam(required = false) String until,
            @RequestParam(required = false) Integer tail) {
        return Result.success(containerLogQueryService.getContainerLogs(container, since, until, tail));
    }
}
