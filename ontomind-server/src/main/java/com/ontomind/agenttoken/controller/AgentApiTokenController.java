package com.ontomind.agenttoken.controller;

import com.ontomind.agenttoken.model.AgentApiToken;
import com.ontomind.agenttoken.service.AgentApiTokenService;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 本体智能体对外服务 API Token 管理接口
 * 每个账号自管理：所有操作仅作用于当前登录账号（username）名下的 Token。
 * /validate 供 Agent 内部校验外部调用，不经前端（内部直连，无 JWT）。
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/agent/api-tokens")
@RequiredArgsConstructor
@Tag(name = "对外服务 API Token", description = "本体智能体对外服务 API 的账号级 Token 管理")
public class AgentApiTokenController {

    private final AgentApiTokenService apiTokenService;

    @GetMapping
    @Operation(summary = "列出当前账号的 Token")
    public Result<Page<Map<String, Object>>> getTokens(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        String username = getCurrentUsername();
        Sort sort = Sort.by("createdAt").descending();
        Pageable pageable = PageRequest.of(page, size, sort);
        Page<Map<String, Object>> tokens = apiTokenService.getTokens(username, AgentApiTokenService.SCOPE_AGENT, pageable)
                .map(this::toTokenMap);
        return Result.success(tokens);
    }

    @PostMapping
    @Operation(summary = "生成新的 API Token（返回一次性完整 Token）")
    public Result<Map<String, Object>> createToken(@RequestBody Map<String, String> request) {
        String name = request.get("name");
        String username = getCurrentUsername();

        AgentApiTokenService.CreateTokenResult result = apiTokenService.createToken(name, username, AgentApiTokenService.SCOPE_AGENT);

        Map<String, Object> response = new LinkedHashMap<>(toTokenMap(result.token()));
        response.put("fullToken", result.fullToken());
        return Result.success(response);
    }

    @PutMapping("/{id}/toggle")
    @Operation(summary = "切换启用/停用")
    public Result<Map<String, Object>> toggleToken(@PathVariable String id) {
        AgentApiToken token = apiTokenService.toggleToken(id, getCurrentUsername());
        return Result.success(toTokenMap(token));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "删除 Token")
    public Result<Void> deleteToken(@PathVariable String id) {
        apiTokenService.deleteToken(id, getCurrentUsername());
        return Result.success();
    }

    @GetMapping("/{id}/reveal")
    @Operation(summary = "解密并返回完整 Token（复制用）")
    public Result<Map<String, String>> revealToken(@PathVariable String id) {
        String rawToken = apiTokenService.revealToken(id, getCurrentUsername());
        if (rawToken == null) {
            return Result.error(404, "该 Token 未存储加密副本，无法恢复");
        }
        return Result.success(Map.of("fullToken", rawToken));
    }

    /**
     * 供 Agent 内部校验外部调用携带的 API Token。
     * 内部直连（无 X-Real-IP）经 InternalServiceAuthFilter 注入 OPERATOR，无需 JWT；
     * 外部请求因 anyRequest().authenticated() 被拦截，无法探测 Token。
     */
    @PostMapping("/validate")
    @Operation(summary = "校验 API Token（内部接口，供 Agent 调用）")
    public Result<Map<String, Object>> validateToken(@RequestBody Map<String, String> request) {
        String token = request.get("token");
        AgentApiToken matched = apiTokenService.validateToken(token, AgentApiTokenService.SCOPE_AGENT);
        if (matched == null) {
            throw BusinessException.unauthorized("无效的 API Token");
        }
        return Result.success(Map.of(
                "valid", true,
                "username", matched.getUsername(),
                "tokenId", matched.getId()
        ));
    }

    private String getCurrentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getPrincipal())) {
            return auth.getName();
        }
        return "anonymous";
    }

    private Map<String, Object> toTokenMap(AgentApiToken t) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", t.getId());
        map.put("name", t.getName());
        map.put("keyPrefix", t.getKeyPrefix());
        map.put("enabled", t.getEnabled());
        map.put("lastUsedAt", t.getLastUsedAt() != null ? t.getLastUsedAt().toString() : null);
        map.put("username", t.getUsername());
        map.put("createdAt", t.getCreatedAt() != null ? t.getCreatedAt().toString() : null);
        map.put("updatedAt", t.getUpdatedAt() != null ? t.getUpdatedAt().toString() : null);
        return map;
    }
}
