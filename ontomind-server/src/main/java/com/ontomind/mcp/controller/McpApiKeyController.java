package com.ontomind.mcp.controller;

import com.ontomind.common.response.Result;
import com.ontomind.mcp.model.McpApiKey;
import com.ontomind.mcp.model.McpToolCallResponse;
import com.ontomind.mcp.service.McpApiKeyService;
import com.ontomind.mcp.service.McpToolService;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * MCP API Key 管理接口（仅管理员可访问）
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/mcp/api-keys")
@RequiredArgsConstructor
@Tag(name = "MCP API Key 管理", description = "生成/销毁/启停 MCP API Key")
public class McpApiKeyController {

    private final McpApiKeyService apiKeyService;
    private final McpToolService toolService;

    @GetMapping
    public Result<Page<McpApiKey>> getApiKeys(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(defaultValue = "createdAt") String sortBy,
            @RequestParam(defaultValue = "desc") String sortDir) {

        Sort sort = sortDir.equalsIgnoreCase("asc")
                ? Sort.by(sortBy).ascending()
                : Sort.by(sortBy).descending();
        Pageable pageable = PageRequest.of(page, size, sort);

        return Result.success(apiKeyService.getApiKeys(pageable));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping
    public Result<Map<String, Object>> createApiKey(@RequestBody Map<String, String> request) {
        String name = request.get("name");
        // 从 JWT 上下文中获取当前用户名（如果未认证则用 "system"）
        String createdBy = getCurrentUsername();

        McpApiKeyService.CreateApiKeyResult result = apiKeyService.createApiKey(name, createdBy);

        Map<String, Object> response = Map.of(
                "id", result.apiKey().getId(),
                "name", result.apiKey().getName(),
                "keyPrefix", result.apiKey().getKeyPrefix(),
                "enabled", result.apiKey().getEnabled(),
                "createdAt", result.apiKey().getCreatedAt() != null
                        ? result.apiKey().getCreatedAt().toString() : "",
                "fullKey", result.fullKey()
        );

        return Result.success(response);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/{id}/toggle")
    public Result<McpApiKey> toggleApiKey(@PathVariable String id) {
        return Result.success(apiKeyService.toggleApiKey(id));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/{id}")
    public Result<Void> deleteApiKey(@PathVariable String id) {
        apiKeyService.deleteApiKey(id);
        return Result.success(null);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/batch")
    public Result<java.util.Map<String, Object>> batchDeleteApiKeys(@RequestBody java.util.List<String> ids) {
        return Result.success(apiKeyService.batchDeleteApiKeys(ids));
    }

    @GetMapping("/{id}/reveal")
    public Result<Map<String, String>> revealApiKey(@PathVariable String id) {
        String rawKey = apiKeyService.revealApiKey(id);
        if (rawKey == null) {
            return Result.error(404, "该 Key 未存储加密副本，无法恢复（可能是旧版本创建）");
        }
        return Result.success(Map.of("fullKey", rawKey));
    }

    /**
     * 管理端在线测试 MCP 工具（绕过 API Key 校验，通过 JWT 鉴权）
     * 前端「MCP 服务列表 > 在线测试」使用此接口，无需手动传 API Key
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/test-tool")
    public Result<McpToolCallResponse> testTool(@RequestBody Map<String, Object> request) {
        String toolName = (String) request.get("name");
        @SuppressWarnings("unchecked")
        Map<String, Object> arguments = (Map<String, Object>) request.get("arguments");
        if (arguments == null) {
            arguments = Map.of();
        }
        log.info("MCP 管理端测试: tool={}, args={}", toolName, arguments);
        McpToolCallResponse response = toolService.callToolAdmin(toolName, arguments);
        return Result.success(response);
    }

    /**
     * 从 SecurityContext 获取当前用户名
     */
    private String getCurrentUsername() {
        try {
            var auth = org.springframework.security.core.context.SecurityContextHolder
                    .getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated()
                    && !"anonymousUser".equals(auth.getPrincipal())) {
                return auth.getName();
            }
        } catch (Exception ignored) {
        }
        return "system";
    }
}
