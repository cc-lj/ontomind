package com.ontomind.tdb2compact;

import com.ontomind.common.response.Result;
import com.ontomind.ontology.service.reasoning.Tdb2OrphanGraphCleaner;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * TDB2 维护接口（仅管理员）：手动触发孤儿版本图清理。
 *
 * <p>日常由 {@link Tdb2OrphanGraphCleaner} 每天 02:30 自动执行；此接口用于「反复覆盖测试后
 * 想立即回收历史孤儿图」的运维场景。清理异步执行，期间遇到装载/压缩只会暂停、不会丢弃。</p>
 */
@RestController
@RequestMapping("/api/v1/system/tdb2")
@RequiredArgsConstructor
@Tag(name = "TDB2 维护", description = "孤儿版本图清理")
public class Tdb2MaintenanceController {

    private final Tdb2OrphanGraphCleaner orphanGraphCleaner;

    @Operation(summary = "手动触发孤儿版本图清理（异步）")
    @PostMapping("/orphan-clean")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, Object>> triggerOrphanClean() {
        boolean accepted = orphanGraphCleaner.triggerAsync();
        return Result.success(Map.of(
                "accepted", accepted,
                "message", accepted ? "已受理，后台分批清理" : "已有清理任务在运行"));
    }
}
