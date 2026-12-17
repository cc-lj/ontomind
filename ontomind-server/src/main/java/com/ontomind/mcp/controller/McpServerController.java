package com.ontomind.mcp.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.response.Result;
import com.ontomind.iam.CurrentSubject;
import com.ontomind.iam.McpServerRestrictions;
import com.ontomind.iam.PolicyDecisionPoint;
import com.ontomind.mcp.model.McpServer;
import com.ontomind.mcp.service.McpClientService;
import com.ontomind.mcp.service.McpServerService;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 外部 MCP 服务管理接口
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/mcp/servers")
@RequiredArgsConstructor
@Tag(name = "外部 MCP 服务", description = "第三方 MCP 服务注册表管理")
public class McpServerController {

    private final McpServerService serverService;
    private final McpClientService clientService;
    private final ObjectMapper objectMapper;
    private final CurrentSubject currentSubject;
    private final PolicyDecisionPoint policyDecisionPoint;

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping
    public Result<Page<McpServer>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(defaultValue = "createdAt") String sortBy,
            @RequestParam(defaultValue = "desc") String sortDir) {
        Sort sort = sortDir.equalsIgnoreCase("asc")
                ? Sort.by(sortBy).ascending()
                : Sort.by(sortBy).descending();
        Pageable pageable = PageRequest.of(page, size, sort);
        return Result.success(serverService.list(pageable));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/{id}")
    public Result<McpServer> get(@PathVariable String id) {
        return Result.success(maskHeaders(serverService.getById(id)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping
    public Result<McpServer> create(@RequestBody McpServer server) {
        return Result.success(maskHeaders(serverService.create(server)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/{id}")
    public Result<McpServer> update(@PathVariable String id, @RequestBody McpServer server) {
        return Result.success(maskHeaders(serverService.update(id, server)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        serverService.delete(id);
        return Result.success(null);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/{id}/toggle")
    public Result<McpServer> toggle(@PathVariable String id) {
        return Result.success(serverService.toggle(id));
    }

    /** 启用中的服务精简列表（供 agent 拉取，内部网络免 JWT）；按当前主体 IAM 服务级过滤 */
    @GetMapping("/enabled")
    public Result<List<Map<String, Object>>> enabled() {
        McpServerRestrictions r = policyDecisionPoint.resolveMcpServerRestrictions(currentSubject.resolve());
        List<Map<String, Object>> data = serverService.listEnabled().stream()
                .filter(s -> serverAllowed(s.getId(), r))
                .map(s -> Map.<String, Object>of(
                        "id", s.getId(),
                        "name", s.getName(),
                        "type", s.getType(),
                        "url", s.getUrl(),
                        "headersJson", s.getHeadersJson() == null ? "" : s.getHeadersJson(),
                        "parallelToolCalls", Boolean.TRUE.equals(s.getParallelToolCalls()),
                        "schemaLoad", s.getSchemaLoad() == null ? "eager" : s.getSchemaLoad()))
                .toList();
        return Result.success(data);
    }

    /** 前端「虚拟库 → 外部 MCP」下拉选择器列表：启用中且当前主体有权限的服务（仅 id/name/type/schemaLoad，无 URL/headersJson 密钥），登录用户可调 */
    @GetMapping("/available")
    public Result<List<Map<String, Object>>> available() {
        McpServerRestrictions r = policyDecisionPoint.resolveMcpServerRestrictions(currentSubject.resolve());
        List<Map<String, Object>> data = serverService.listEnabled().stream()
                .filter(s -> serverAllowed(s.getId(), r))
                .map(s -> Map.<String, Object>of(
                        "id", s.getId(),
                        "name", s.getName(),
                        "type", s.getType(),
                        "schemaLoad", s.getSchemaLoad() == null ? "eager" : s.getSchemaLoad()))
                .toList();
        return Result.success(data);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/{id}/test")
    public Result<Map<String, Object>> test(@PathVariable String id) {
        return Result.success(clientService.test(id));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/{id}/tools")
    public Result<Map<String, Object>> tools(@PathVariable String id) {
        return Result.success(clientService.listTools(id));
    }

    /** 通用探测：工具清单 + 域工具空对象 discover 结果（供 agent 拉取注入提示词，内部网络免 JWT）；按当前主体 IAM 工具级过滤 */
    @PostMapping("/{id}/probe")
    public Result<Map<String, Object>> probe(@PathVariable String id,
                                             jakarta.servlet.http.HttpServletRequest request) {
        McpServerRestrictions r = policyDecisionPoint.resolveMcpServerRestrictions(currentSubject.resolve());
        // 服务级被 DENY → 整个探测拒绝
        if (!serverAllowed(id, r)) {
            return Result.success(Map.of("ok", false, "error", "无权访问该外部 MCP 服务"));
        }
        Map<String, Object> result = clientService.probe(id, forwardedIdentity(id, request));
        // 工具级过滤：影响 schema 上下文注入（实际工具调用由外部服务 dispatch，平台无法拦截，此为提示词侧收口）
        if (Boolean.TRUE.equals(result.get("ok"))
                && (!r.deniedTools().isEmpty() || !r.allowedTools().isEmpty())) {
            Object toolsObj = result.get("tools");
            if (toolsObj instanceof List<?> list) {
                List<Map<String, Object>> filtered = new ArrayList<>();
                for (Object t : list) {
                    if (t instanceof Map<?, ?> m) {
                        String name = m.get("name") == null ? "" : String.valueOf(m.get("name"));
                        if (toolAllowed(id, name, r)) {
                            filtered.add((Map<String, Object>) m);
                        }
                    }
                }
                Map<String, Object> copy = new LinkedHashMap<>(result);
                copy.put("tools", filtered);
                result = copy;
            }
        }
        return Result.success(result);
    }

    /**
     * 外部 MCP 工具调用网关：经平台统一鉴权（服务级 + 工具级）后转发，堵住 agent 直连外部 MCP 绕过工具级 DENY。
     * <p>请求体 {@code {"tool":"<工具名>","arguments":{...}}}；按当前主体（agent 经 X-Ontomind-Session-Token 转发真实用户）
     * 做服务/工具级 DENY/ALLOW 判定，未放行直接 403，绝不让调用落到外部服务。</p>
     */
    @PostMapping("/{id}/call")
    public Result<Map<String, Object>> callTool(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                jakarta.servlet.http.HttpServletRequest request) {
        String toolName = body == null ? null : String.valueOf(body.getOrDefault("tool", ""));
        if (toolName == null || toolName.isBlank()) {
            throw new BusinessException("工具名不能为空");
        }
        McpServerRestrictions r = policyDecisionPoint.resolveMcpServerRestrictions(currentSubject.resolve());
        if (!serverAllowed(id, r)) {
            throw new BusinessException(403, "无权访问该外部 MCP 服务");
        }
        if (!toolAllowed(id, toolName, r)) {
            throw new BusinessException(403, "无权调用该外部 MCP 工具: " + toolName);
        }
        Object argsObj = body == null ? null : body.get("arguments");
        @SuppressWarnings("unchecked")
        Map<String, Object> args = argsObj instanceof Map ? (Map<String, Object>) argsObj : Map.of();
        return Result.success(clientService.callTool(id, toolName, args, forwardedIdentity(id, request)));
    }

    /**
     * 透传给上游的身份头：仅 forwardIdentity=true 的服务生效。
     * 只转发短时会话 token 与用户名，不转发登录 JWT（避免把长期凭据交给上游）。
     */
    private Map<String, String> forwardedIdentity(String serverId, jakarta.servlet.http.HttpServletRequest request) {
        try {
            McpServer server = serverService.getById(serverId);
            if (!Boolean.TRUE.equals(server.getForwardIdentity()) || request == null) {
                return Map.of();
            }
        } catch (Exception e) {
            return Map.of();
        }
        Map<String, String> identity = new LinkedHashMap<>();
        String sessionToken = request.getHeader("X-Ontomind-Session-Token");
        if (sessionToken != null && !sessionToken.isBlank()) {
            identity.put("X-Ontomind-Session-Token", sessionToken.trim());
        }
        String user = request.getHeader("X-Ontomind-User");
        if (user != null && !user.isBlank()) {
            identity.put("X-Ontomind-User", user.trim());
        }
        return identity;
    }

    /** 服务级是否放行：DENY 命中即拒，ALLOW 白名单未放行即拒。 */
    private boolean serverAllowed(String serverId, McpServerRestrictions r) {
        if (r.deniedServers() != null && (r.deniedServers().contains(serverId) || r.deniedServers().contains("*"))) {
            return false;
        }
        if (r.allowedServers() != null && !r.allowedServers().isEmpty()
                && !r.allowedServers().contains(serverId) && !r.allowedServers().contains("*")) {
            return false;
        }
        return true;
    }

    /** 工具级是否放行（复合键 服务\u0001工具；*\u0001工具 表示所有服务的该工具）。 */
    private boolean toolAllowed(String serverId, String toolName, McpServerRestrictions r) {
        String delim = "\u0001";
        String key = serverId + delim + toolName;
        String anyKey = "*" + delim + toolName;
        if (r.deniedTools() != null && (r.deniedTools().contains(key) || r.deniedTools().contains(anyKey))) {
            return false;
        }
        if (r.allowedTools() != null && !r.allowedTools().isEmpty()
                && !r.allowedTools().contains(key) && !r.allowedTools().contains(anyKey)) {
            return false;
        }
        return true;
    }

    /** 回显脱敏：headersJson 的值打码为 ***（保留 key 名），与列表页脱敏一致；enabled 内部接口不走此方法 */
    private McpServer maskHeaders(McpServer server) {
        if (server != null && server.getHeadersJson() != null && !server.getHeadersJson().isBlank()) {
            try {
                ObjectNode node = (ObjectNode) objectMapper.readTree(server.getHeadersJson());
                node.fieldNames().forEachRemaining(f -> node.put(f, "***"));
                server.setHeadersJson(node.toString());
            } catch (Exception e) {
                server.setHeadersJson(null);
            }
        }
        return server;
    }
}
