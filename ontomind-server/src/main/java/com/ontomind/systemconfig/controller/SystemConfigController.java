package com.ontomind.systemconfig.controller;

import com.ontomind.common.response.Result;
import com.ontomind.systemconfig.model.SystemConfig;
import com.ontomind.systemconfig.service.SystemConfigService;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 系统配置管理接口（后台可编辑的 key-value 参数）
 */
@RestController
@RequestMapping("/api/v1/system-configs")
@RequiredArgsConstructor
@Tag(name = "系统配置", description = "平台级后台配置参数管理")
public class SystemConfigController {

    private final SystemConfigService configService;

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping
    public Result<List<SystemConfig>> list() {
        return Result.success(configService.getAll());
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping
    public Result<Void> upsert(@RequestBody Map<String, String> entries) {
        configService.upsert(entries);
        return Result.success(null);
    }

    /** Notebook AI 容器读取对话运行参数（内部直连注入 OPERATOR，免 JWT） */
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @GetMapping("/notebook/chat")
    public Result<Map<String, Object>> notebookChatConfig() {
        return Result.success(configService.getNotebookChatConfig());
    }

    /** JupyterHub 容器读取 spawn 参数（内部直连注入 OPERATOR，免 JWT） */
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @GetMapping("/notebook/spawn")
    public Result<Map<String, Object>> notebookSpawnConfig() {
        return Result.success(configService.getNotebookSpawnConfig());
    }

    /** 宿主机 docker/io-throttle.sh 读取批量装载写 IOPS 限流比例（内部直连注入 OPERATOR，免 JWT） */
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @GetMapping("/tdb2/bulk-load")
    public Result<Map<String, Object>> tdb2BulkLoadConfig() {
        return Result.success(configService.getTdb2BulkLoadIoSettings());
    }

    /** 本体智能体容器读取多轮对话记忆参数（内部直连注入 OPERATOR，免 JWT） */
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @GetMapping("/agent/chat/memory")
    public Result<Map<String, Object>> agentChatMemoryConfig() {
        return Result.success(configService.getAgentChatMemoryConfig());
    }

    /** Dots 容器读取并发与多轮对话记忆参数（内部直连注入 OPERATOR，免 JWT） */
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @GetMapping("/agent/dots")
    public Result<Map<String, Object>> agentDotsConfig() {
        return Result.success(configService.getAgentDotsConfig());
    }
}
