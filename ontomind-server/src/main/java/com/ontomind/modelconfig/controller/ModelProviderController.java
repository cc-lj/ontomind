package com.ontomind.modelconfig.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.response.Result;
import com.ontomind.modelconfig.model.ModelConfig;
import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.service.ModelConfigService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/v1/model-providers")
@RequiredArgsConstructor
@Tag(name = "模型管理", description = "LLM 供应商和模型配置管理")
public class ModelProviderController {

    private final ModelConfigService modelConfigService;

    @GetMapping
    @Operation(summary = "获取所有供应商（不含 apiKey）")
    public Result<List<Map<String, Object>>> findAll() {
        return Result.success(toSafeList(modelConfigService.findAllProviders()));
    }

    @GetMapping("/active")
    @Operation(summary = "获取所有启用的供应商（不含 apiKey）")
    public Result<List<Map<String, Object>>> findActive() {
        return Result.success(toSafeList(modelConfigService.findActiveProviders()));
    }

    /** 列表项（含 apiKey 供 Hermes Agent 初始化，hasApiKey 供前端显示状态） */
    private static List<Map<String, Object>> toSafeList(List<ModelProvider> providers) {
        return providers.stream().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("name", p.getName());
            m.put("type", p.getType());
            m.put("apiUrl", p.getApiUrl());
            m.put("apiKey", p.getApiKey());
            m.put("authScheme", p.getAuthScheme() != null ? p.getAuthScheme().name() : ModelProvider.AuthScheme.BEARER.name());
            m.put("ignoreSslErrors", p.getIgnoreSslErrors() != null && p.getIgnoreSslErrors());
            m.put("hasApiKey", p.getApiKey() != null && !p.getApiKey().isBlank());
            m.put("status", p.getStatus());
            m.put("models", p.getModels());
            m.put("createdAt", p.getCreatedAt());
            m.put("updatedAt", p.getUpdatedAt());
            return m;
        }).collect(Collectors.toList());
    }

    /** 构建详情 Map（列表页已脱敏，详情页用户需 apiKey 用于测试连接） */
    private static Map<String, Object> toSafeDetail(ModelProvider p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("name", p.getName());
        m.put("type", p.getType());
        m.put("apiUrl", p.getApiUrl());
        m.put("apiKey", p.getApiKey());
        m.put("authScheme", p.getAuthScheme() != null ? p.getAuthScheme().name() : ModelProvider.AuthScheme.BEARER.name());
        m.put("ignoreSslErrors", p.getIgnoreSslErrors() != null && p.getIgnoreSslErrors());
        m.put("status", p.getStatus());
        m.put("models", p.getModels());
        m.put("createdAt", p.getCreatedAt());
        m.put("updatedAt", p.getUpdatedAt());
        return m;
    }

    @GetMapping("/{id}")
    @Operation(summary = "获取供应商详情（排除 apiKey 敏感字段）")
    public Result<Map<String, Object>> findById(@PathVariable String id) {
        ModelProvider provider = modelConfigService.findProviderById(id);
        Map<String, Object> safe = toSafeDetail(provider);
        return Result.success(safe);
    }

    @PostMapping
    @Operation(summary = "创建供应商")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<ModelProvider> create(@RequestBody ModelProvider provider) {
        return Result.success(modelConfigService.createProvider(provider));
    }

    @PutMapping("/{id}")
    @Operation(summary = "更新供应商")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<ModelProvider> update(@PathVariable String id, @RequestBody ModelProvider provider) {
        return Result.success(modelConfigService.updateProvider(id, provider));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "删除供应商")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> delete(@PathVariable String id) {
        modelConfigService.deleteProvider(id);
        return Result.success(null);
    }

    @PostMapping("/batch-delete")
    @Operation(summary = "批量删除供应商")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public Result<Void> batchDelete(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的供应商");
        }
        for (String id : ids) {
            modelConfigService.deleteProvider(id);
        }
        return Result.success(null);
    }

    @PostMapping("/{id}/test")
    @Operation(summary = "测试供应商连接")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, Object>> testConnection(@PathVariable String id) {
        boolean success = modelConfigService.testConnection(id);
        return Result.success(Map.of("success", success, "message", success ? "连接成功" : "连接失败"));
    }

    /**
     * 代理 Chat Completions 请求，避免前端直接 fetch 外部 API 的 CORS 问题
     */
    @PostMapping("/proxy-chat")
    @Operation(summary = "代理 Chat 请求", description = "后端代理转发 chat/completions 请求，避免浏览器 CORS 限制")
    public Result<Map<String, Object>> proxyChat(@RequestBody Map<String, Object> body) {
        try {
            return Result.success(modelConfigService.proxyChatCompletion(body));
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : "代理请求失败";
            return Result.error(msg);
        }
    }

    @GetMapping("/{id}/models")
    @Operation(summary = "获取供应商下的模型列表")
    public Result<List<ModelConfig>> findModels(@PathVariable String id) {
        return Result.success(modelConfigService.findModelsByProvider(id));
    }
}

@RestController
@RequestMapping("/api/v1/model-configs")
@RequiredArgsConstructor
@Tag(name = "模型配置", description = "模型配置管理")
class ModelConfigController {

    private final ModelConfigService modelConfigService;
    private final ObjectMapper objectMapper;

    @PostMapping
    @Operation(summary = "添加模型配置")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<ModelConfig> create(@RequestBody ModelConfig config) {
        return Result.success(modelConfigService.createModelConfig(config));
    }

    @PutMapping("/{id}")
    @Operation(summary = "更新模型配置")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<ModelConfig> update(@PathVariable String id, @RequestBody ModelConfig config) {
        return Result.success(modelConfigService.updateModelConfig(id, config));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "删除模型配置")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> delete(@PathVariable String id) {
        modelConfigService.deleteModelConfig(id);
        return Result.success(null);
    }

    @PostMapping("/batch-delete")
    @Operation(summary = "批量删除模型配置")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public Result<Void> batchDelete(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的模型");
        }
        for (String id : ids) {
            modelConfigService.deleteModelConfig(id);
        }
        return Result.success(null);
    }
}
