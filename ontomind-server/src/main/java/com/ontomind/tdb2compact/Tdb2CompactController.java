package com.ontomind.tdb2compact;

import com.ontomind.common.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * TDB2 压缩整理管理接口（仅管理员）。
 */
@RestController
@RequestMapping("/api/v1/system/tdb2")
@RequiredArgsConstructor
@Tag(name = "TDB2 压缩整理", description = "TDB2 存储死三元组回收（compact）")
public class Tdb2CompactController {

    private final Tdb2CompactService compactService;

    @Operation(summary = "手动触发 TDB2 压缩整理（异步）")
    @PostMapping("/compact")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<CompactTriggerResult> compact() {
        return Result.success(compactService.triggerCompact());
    }

    @Operation(summary = "查询 TDB2 压缩整理状态与上次结果")
    @GetMapping("/compact/status")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<CompactStatus> status() {
        return Result.success(compactService.getStatus());
    }
}
