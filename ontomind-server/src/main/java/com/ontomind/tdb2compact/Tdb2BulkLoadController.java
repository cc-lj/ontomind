package com.ontomind.tdb2compact;

import com.ontomind.common.response.Result;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * TDB2 批量装载辅助接口（仅管理员）：给系统配置页展示「0=自动」参数的当前环境估算值。
 */
@RestController
@RequestMapping("/api/v1/system/tdb2/bulk-load")
@RequiredArgsConstructor
@Tag(name = "TDB2 批量装载", description = "批量装载自动参数估算")
public class Tdb2BulkLoadController {

    private final ReasoningService reasoningService;

    /** 只读快照：容器上限、MemAvailable、主进程最大堆及各项自动推导值；实际装载时仍会重新计算。 */
    @Operation(summary = "查询批量装载自动参数的当前环境估算值")
    @GetMapping("/auto-values")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, Object>> autoValues() {
        return Result.success(reasoningService.getBulkLoadAutoHints());
    }
}
