package com.ontomind.mcp.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.iam.CurrentSubject;
import com.ontomind.iam.McpServerRestrictions;
import com.ontomind.iam.PolicyDecisionPoint;
import com.ontomind.iam.Subject;
import com.ontomind.mcp.model.McpServer;
import com.ontomind.mcp.service.McpClientService;
import com.ontomind.mcp.service.McpServerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 外部 MCP 代理网关（MCP JSON-RPC 传输）。
 *
 * <p>Hermes 不再直连外部 MCP 服务，而是连本网关（每服务一个 URL：{@code /api/v1/mcp/servers/{serverId}/mcp}）。
 * 网关以当前主体（agent 经 {@code X-Ontomind-Session-Token} 转发的真实用户）做服务级 + 工具级 DENY/ALLOW 判定，
 * 再经 {@link McpClientService} 转发到外部服务，堵住「agent 直连外部 MCP 绕过工具级 DENY」的软拦截。</p>
 *
 * <p>支持 MCP 协议 2026-07-28（server/discover 无状态）与 2024-11-05（initialize 握手）双栈。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/mcp/servers/{serverId}/mcp")
@RequiredArgsConstructor
public class ExternalMcpProxyController {

    private static final String JSONRPC = "2.0";
    private static final String LEGACY_PROTOCOL_VERSION = "2024-11-05";
    private static final String MODERN_PROTOCOL_VERSION = "2026-07-28";
    private static final List<String> SUPPORTED_VERSIONS = List.of("2026-07-28", "2024-11-05");
    private static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    private static final String META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";
    private static final String META_SERVER_CAPABILITIES = "io.modelcontextprotocol/serverCapabilities";
    private static final String TOOL_DELIM = "\u0001";

    private final McpClientService clientService;
    private final McpServerService serverService;
    private final CurrentSubject currentSubject;
    private final PolicyDecisionPoint policyDecisionPoint;
    private final ObjectMapper objectMapper;

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> proxy(
            @PathVariable String serverId,
            @RequestBody JsonNode request,
            @RequestHeader(value = "Mcp-Protocol-Version", required = false) String mcpProtocolVersion,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        Subject subject = currentSubject.resolve();
        McpServerRestrictions r = policyDecisionPoint.resolveMcpServerRestrictions(subject);
        boolean serverOk = serverAllowed(serverId, r);
        boolean anonymous = subject == null || subject.anonymous();
        // 服务存在性/启用状态/传输类型：disabled 或 SSE 无法经网关转发，fail-closed 不给工具
        McpServer server = loadServer(serverId);
        String proxyDeny = proxyDenyReason(server);
        // 身份透传：仅服务显式开启 forwardIdentity 时，把入站身份头带给上游（可信内部 MCP）
        Map<String, String> identity = forwardedIdentity(server, httpRequest);

        if (request.isArray()) {
            ArrayNode responses = objectMapper.createArrayNode();
            for (JsonNode req : request) {
                JsonNode resp = processSingle(serverId, req, r, serverOk, proxyDeny, mcpProtocolVersion,
                        anonymous, identity);
                if (resp != null) {
                    responses.add(resp);
                }
            }
            return ResponseEntity.ok(responses);
        }
        JsonNode response = processSingle(serverId, request, r, serverOk, proxyDeny, mcpProtocolVersion,
                anonymous, identity);
        if (response == null) {
            return ResponseEntity.accepted().build();
        }
        return ResponseEntity.ok(response);
    }

    /** 读取服务实体；不存在返回 null（由 proxyDenyReason 给出拒绝原因）。 */
    private McpServer loadServer(String serverId) {
        try {
            return serverService.getById(serverId);
        } catch (Exception e) {
            return null;
        }
    }

    /** 服务可否经网关转发；返回 null=可转发，否则为拒绝原因（不存在/已停用/SSE 不支持）。 */
    private String proxyDenyReason(McpServer server) {
        if (server == null) {
            return "外部 MCP 服务不存在";
        }
        if (Boolean.FALSE.equals(server.getEnabled())) {
            return "外部 MCP 服务已停用";
        }
        if ("sse".equalsIgnoreCase(server.getType())) {
            return "SSE 传输暂不支持代理网关";
        }
        return null;
    }

    /**
     * 透传给上游的身份头：仅 forwardIdentity=true 的服务生效。
     * 只转发短时会话 token 与用户名，不转发用户的登录 JWT——避免把长期凭据交给上游服务。
     */
    private Map<String, String> forwardedIdentity(McpServer server, jakarta.servlet.http.HttpServletRequest request) {
        if (server == null || !Boolean.TRUE.equals(server.getForwardIdentity()) || request == null) {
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

    private JsonNode processSingle(String serverId, JsonNode request, McpServerRestrictions r,
                                   boolean serverOk, String proxyDeny, String mcpProtocolVersion,
                                   boolean anonymous, Map<String, String> identity) {
        if (request == null || !request.has("jsonrpc") || !JSONRPC.equals(request.path("jsonrpc").asText())) {
            return makeError(null, -32600, "Invalid Request: missing or wrong jsonrpc version");
        }
        String method = request.path("method").asText("");
        JsonNode id = request.get("id");
        JsonNode params = request.get("params");
        String effectiveVersion = (mcpProtocolVersion != null && !mcpProtocolVersion.isBlank())
                ? mcpProtocolVersion.trim() : negotiatedVersion(params);

        try {
            Object result = switch (method) {
                case "server/discover" -> handleDiscover(serverId);
                case "initialize" -> handleInitialize(serverId, params);
                case "notifications/initialized" -> null;
                case "ping" -> objectMapper.createObjectNode();
                case "tools/list" -> handleToolsList(serverId, r, serverOk, proxyDeny, effectiveVersion,
                        anonymous, identity);
                case "tools/call" -> handleToolsCall(serverId, params, r, serverOk, proxyDeny, identity);
                default -> throw new BusinessException("Unknown method: " + method);
            };
            if (id == null) {
                return null;
            }
            return makeResult(id, result);
        } catch (BusinessException e) {
            log.warn("外部 MCP 代理拒绝: server={}, method={}, error={}", serverId, method, e.getMessage());
            if (id == null) {
                return null;
            }
            return makeError(id, -32001, e.getMessage());
        } catch (Exception e) {
            log.error("外部 MCP 代理异常: server={}, method={}, error={}", serverId, method, e.getMessage(), e);
            if (id == null) {
                return null;
            }
            return makeError(id, -32603, "Internal error: " + e.getMessage());
        }
    }

    /** server/discover：网关对外作为 MCP 服务，暴露双协议栈（现代无状态 + 旧版握手）。 */
    private ObjectNode handleDiscover(String serverId) {
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode supportedVersions = result.putArray("supportedVersions");
        SUPPORTED_VERSIONS.forEach(supportedVersions::add);
        ObjectNode capabilities = objectMapper.createObjectNode();
        capabilities.putObject("tools");
        result.set("capabilities", capabilities);
        ObjectNode meta = objectMapper.createObjectNode();
        meta.set(META_SERVER_INFO, serverInfo(serverId));
        meta.put(META_PROTOCOL_VERSION, MODERN_PROTOCOL_VERSION);
        meta.set(META_SERVER_CAPABILITIES, capabilities);
        result.set("_meta", meta);
        return result;
    }

    private ObjectNode handleInitialize(String serverId, JsonNode params) {
        ObjectNode result = objectMapper.createObjectNode();
        String version = negotiatedVersion(params);
        result.put("protocolVersion", version != null ? version : LEGACY_PROTOCOL_VERSION);
        ObjectNode capabilities = objectMapper.createObjectNode();
        capabilities.putObject("tools");
        result.set("capabilities", capabilities);
        result.set("serverInfo", serverInfo(serverId));
        return result;
    }

    /** tools/list：转外部服务取工具清单，再按当前主体工具级 IAM 过滤（服务级 DENY/不可转发 → 空清单）。
     *
     * <p>匿名（bridge 初始化发现探测，无身份可过滤）不 fail-closed：列出全部工具供 AIAgent 挂载，
     * 真正的 deny-by-default 硬拦截在 {@link #handleToolsCall}（按每轮会话 token 解析主体）。
     * 服务级/工具级 DENY 只对「带真实身份」的列表请求生效。</p>
     */
    private ObjectNode handleToolsList(String serverId, McpServerRestrictions r, boolean serverOk,
                                       String proxyDeny, String effectiveVersion, boolean anonymous,
                                       Map<String, String> identity) {
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode tools = result.putArray("tools");
        // 服务配置层面不可转发（不存在/已停用/SSE）始终空清单
        if (proxyDeny != null) {
            log.warn("外部 MCP tools/list 拒绝: server={}, reason={}", serverId, proxyDeny);
            return result;
        }
        // 已认证主体且服务级被 DENY → 空清单；匿名发现探测则跳过 IAM 收窄（tools/call 仍兜底）
        if (!anonymous && !serverOk) {
            return result;
        }
        try {
            Map<String, Object> toolsResult = clientService.listTools(serverId, identity);
            Object raw = toolsResult.get("tools");
            if (raw instanceof List<?> list) {
                for (Object t : list) {
                    if (!(t instanceof Map<?, ?> m)) {
                        continue;
                    }
                    String name = m.get("name") == null ? "" : String.valueOf(m.get("name"));
                    if (anonymous || toolAllowed(serverId, name, r)) {
                        tools.add(objectMapper.valueToTree(m));
                    }
                }
            }
        } catch (Exception e) {
            log.warn("外部 MCP tools/list 转发失败: server={}, error={}", serverId, e.getMessage());
        }
        if (MODERN_PROTOCOL_VERSION.equals(effectiveVersion)) {
            result.put("resultType", "complete");
            result.put("cacheScope", "private");
            result.put("ttlMs", 0);
        }
        return result;
    }

    /** tools/call：服务级 + 工具级 IAM 判定后转发；未放行直接 JSON-RPC 错误。 */
    private ObjectNode handleToolsCall(String serverId, JsonNode params, McpServerRestrictions r,
                                       boolean serverOk, String proxyDeny, Map<String, String> identity) {
        String toolName = params == null ? "" : params.path("name").asText("");
        if (!serverOk) {
            throw new BusinessException("无权访问该外部 MCP 服务");
        }
        if (proxyDeny != null) {
            throw new BusinessException(proxyDeny);
        }
        if (!toolAllowed(serverId, toolName, r)) {
            throw new BusinessException("无权调用该外部 MCP 工具: " + toolName);
        }
        JsonNode argumentsNode = params == null ? null : params.get("arguments");
        @SuppressWarnings("unchecked")
        Map<String, Object> args = (argumentsNode != null && argumentsNode.isObject())
                ? objectMapper.convertValue(argumentsNode, Map.class) : Map.of();
        Map<String, Object> result = clientService.callTool(serverId, toolName, args, identity);
        return objectMapper.valueToTree(result);
    }

    private ObjectNode serverInfo(String serverId) {
        ObjectNode info = objectMapper.createObjectNode();
        String name = serverId;
        try {
            var server = serverService.getById(serverId);
            name = server.getName() != null ? server.getName() : serverId;
        } catch (Exception ignored) {
            // 服务名缺失不影响握手
        }
        info.put("name", name);
        info.put("version", "1.0.0");
        return info;
    }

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

    private boolean toolAllowed(String serverId, String toolName, McpServerRestrictions r) {
        String key = serverId + TOOL_DELIM + toolName;
        String anyKey = "*" + TOOL_DELIM + toolName;
        if (r.deniedTools() != null && (r.deniedTools().contains(key) || r.deniedTools().contains(anyKey))) {
            return false;
        }
        if (r.allowedTools() != null && !r.allowedTools().isEmpty()
                && !r.allowedTools().contains(key) && !r.allowedTools().contains(anyKey)) {
            return false;
        }
        return true;
    }

    private String negotiatedVersion(JsonNode params) {
        if (params == null || !params.isObject()) {
            return null;
        }
        JsonNode meta = params.get("_meta");
        if (meta != null && meta.isObject()) {
            String v = meta.path(META_PROTOCOL_VERSION).asText(null);
            if (v != null && SUPPORTED_VERSIONS.contains(v)) {
                return v;
            }
        }
        String v = params.path("protocolVersion").asText(null);
        if (v != null && SUPPORTED_VERSIONS.contains(v)) {
            return v;
        }
        return null;
    }

    private JsonNode makeResult(JsonNode id, Object result) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", JSONRPC);
        response.set("id", id);
        if (result instanceof JsonNode node) {
            response.set("result", node);
        } else if (result != null) {
            response.set("result", objectMapper.valueToTree(result));
        } else {
            response.putNull("result");
        }
        return response;
    }

    private JsonNode makeError(JsonNode id, int code, String message) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jsonrpc", JSONRPC);
        if (id != null) {
            response.set("id", id);
        } else {
            response.putNull("id");
        }
        ObjectNode error = objectMapper.createObjectNode();
        error.put("code", code);
        error.put("message", message);
        response.set("error", error);
        return response;
    }
}
