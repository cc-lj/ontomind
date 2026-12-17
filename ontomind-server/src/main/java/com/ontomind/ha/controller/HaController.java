package com.ontomind.ha.controller;

import com.ontomind.common.response.Result;
import com.ontomind.ha.model.HaFailoverHistory;
import com.ontomind.ha.service.HaFailoverService;
import com.ontomind.ha.service.HaRoleReader;
import com.ontomind.ontology.service.reasoning.Tdb2TenantManager;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * server 主备管理控制器（设计 §6.4.1 主备管理页 / D10 的 /api/v1/ha/*）。
 *
 * <p>角色经 pod label 传递：failover 控制器切主时 patch label，k8s Downward API 把
 * {@code metadata.labels['role']} / {@code metadata.labels['active']} 挂成文件实时读
 * （env 在 pod 启动后不可变，不能承载切主变更）。</p>
 *
 * <p>写路径（手动切换）经 {@link HaFailoverService}：server 写历史 + 写 k8s ConfigMap 信号，
 * 真正的切主动作（scale StatefulSet / patch label / Lease）仍在 failover 控制器手里，
 * server 对 k8s API 只有「写单个 ConfigMap」的最小权限。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/ha")
@RequiredArgsConstructor
@Tag(name = "主备管理", description = "server 主备状态查看 + 手动切换 + 切换历史")
public class HaController {

    private final Tdb2TenantManager tdb2TenantManager;
    private final HaRoleReader haRoleReader;
    private final HaFailoverService haFailoverService;

    @GetMapping("/status")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "主备状态", description = "当前节点角色（label 文件）+ TDB2 锁状态 + 就绪")
    public Result<Map<String, Object>> status() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("role", haRoleReader.role());
        data.put("active", haRoleReader.readLabel("active", "false"));
        data.put("tdb2Lock", tdb2TenantManager.probeLockStatus());
        // 本接口由 Service selector（active:"true"）路由，能收到请求即代表已过 readiness 探针
        data.put("ready", true);
        data.put("timestamp", LocalDateTime.now().toString());
        return Result.success(data);
    }

    @PostMapping("/failover")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "手动切换主备", description = "提交切换请求，由 failover 控制器翻转；返回后轮询 /status 或 /failover/history 看结果")
    public Result<Map<String, Object>> failover() {
        try {
            return Result.success("切换请求已提交", haFailoverService.trigger(currentUsername()));
        } catch (IllegalStateException e) {
            return Result.error(400, e.getMessage());
        }
    }

    @GetMapping("/failover/history")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "切换历史", description = "最近 N 次切换（时间、触发人、结果、耗时），落 PG 跨主备共享")
    public Result<List<HaFailoverHistory>> failoverHistory(
            @RequestParam(defaultValue = "20") int limit) {
        return Result.success(haFailoverService.history(limit));
    }

    /** 当前登录用户（JWT principal 名），匿名/服务间调用回退 "system"。 */
    private String currentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getName() != null && !"anonymousUser".equals(auth.getName())) {
            return auth.getName();
        }
        return "system";
    }
}
