package com.ontomind.mcp.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ontomind.iam.SessionTokenService;
import com.ontomind.mcp.model.*;
import com.ontomind.mcp.service.McpResourceService;
import com.ontomind.mcp.service.McpToolService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

// @RequestParam is included in the wildcard above but kept for clarity

import java.util.List;
import java.util.Map;

/**
 * MCP JSON-RPC 端点（Streamable HTTP 传输）
 *
 * 兼容 MCP 协议规范 2024-11-05（HTTP+SSE）、2025-03-26（Streamable HTTP）
 * 与 2026-07-28（现代无状态协议）。
 * 客户端向 POST /mcp 发送 JSON-RPC 请求，服务端返回 JSON-RPC 响应。
 * 现代客户端经 server/discover 自动协商 2026-07-28，旧版客户端回退 initialize 握手；
 * tools/list 与 resources/list 按协商生效版本动态补齐现代协议字段（resultType 等），双协议栈共存。
 *
 * 支持的 JSON-RPC 方法：
 * - server/discover: 现代协议发现（返回 supportedVersions + capabilities + _meta 信封）
 * - initialize: 旧版协议握手（按 _meta / 顶层 protocolVersion 协商版本）
 * - notifications/initialized: 初始化完成通知（无需响应）
 * - ping: 心跳检测
 * - tools/list: 列出工具
 * - tools/call: 调用工具
 * - resources/list: 列出资源
 * - resources/read: 读取资源
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class McpJsonRpcController {

    private final McpToolService toolService;
    private final McpResourceService resourceService;
    private final McpRequestContext requestContext;
    private final ObjectMapper objectMapper;
    private final SessionTokenService sessionTokenService;

    /** 旧版握手协议版本（initialize 兜底默认值） */
    private static final String LEGACY_PROTOCOL_VERSION = "2024-11-05";
    /** 现代无状态协议版本（server/discover 协商首选） */
    private static final String MODERN_PROTOCOL_VERSION = "2026-07-28";
    /** 服务端对外支持的协议版本列表 */
    private static final List<String> SUPPORTED_VERSIONS = List.of("2026-07-28", "2024-11-05");
    /** _meta 信封命名空间键 */
    private static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    private static final String META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";
    private static final String META_SERVER_CAPABILITIES = "io.modelcontextprotocol/serverCapabilities";
    private static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
    private static final String JSONRPC = "2.0";

    /**
     * MCP Streamable HTTP 端点 - 处理所有 JSON-RPC 请求
     *
     * 客户端通过 POST /mcp 发送 JSON-RPC 请求。
     * 根据 MCP 规范，支持单个请求或批量请求。
     */
    @PostMapping(
            value = "/mcp",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<?> handleJsonRpc(
            @RequestBody JsonNode request,
            @RequestParam(required = false) String ontology_id,
            @RequestHeader(value = "X-Ontomind-Model", required = false) String modelKeyHeader,
            @RequestHeader(value = "X-Ontomind-Task-Id", required = false) String taskIdHeader,
            @RequestHeader(value = "X-Ontomind-User", required = false) String userHeader,
            @RequestHeader(value = "X-Ontomind-Session-Token", required = false) String sessionTokenHeader,
            @RequestHeader(value = "Mcp-Protocol-Version", required = false) String mcpProtocolVersion,
            @RequestHeader(value = "Mcp-Method", required = false) String mcpMethod,
            @RequestHeader(value = "Mcp-Name", required = false) String mcpName) {

        // URL 参数限定范围（如 ?ontology_id=xxx），仅暴露指定本体的工具和资源
        if (ontology_id != null && !ontology_id.isBlank()) {
            requestContext.setScopedOntologyId(ontology_id.trim());
        }

        // 从 HTTP 头读取 MCP Client 传递的模型 Key（格式 providerId::modelId）
        // 用于 KBQA 工具，确保使用与 chat 页面相同的模型
        if (modelKeyHeader != null && !modelKeyHeader.isBlank()) {
            requestContext.setModelKey(modelKeyHeader.trim());
        }

        // 从 HTTP 头读取 MCP Client 传递的任务 ID，用于 knowledge_update 等写工具
        // 记录决策时回填 taskId，与 hermes.py 的根决策/步骤决策共享同一任务流程
        if (taskIdHeader != null && !taskIdHeader.isBlank()) {
            requestContext.setTaskId(taskIdHeader.trim());
        }

        // 从 HTTP 头读取 MCP Client（agent bridge）转发的终端用户身份，使 IAM 细粒度授权对
        // 「真实用户经智能体调用工具」生效。信任边界在 CurrentSubject：仅当请求主体为内部服务
        // （agent 直连，无 X-Real-IP）时才采纳，外部 JWT 用户不可被头覆盖。
        // 优先采用服务端签发的会话 token（terminal 无法伪造，可读 config.yaml 里的 MCP API key 也
        // 伪造不了他人 token），无 token 才回退 X-Ontomind-User（向后兼容 vendored 桥的旧 header 注入）。
        if (sessionTokenHeader != null && !sessionTokenHeader.isBlank()) {
            String resolved = sessionTokenService.resolve(sessionTokenHeader.trim());
            if (resolved != null) {
                requestContext.setUsername(resolved);
            }
        } else if (userHeader != null && !userHeader.isBlank()) {
            requestContext.setUsername(userHeader.trim());
        }

        log.debug("MCP JSON-RPC 请求: {}", request);

        // 处理批量请求
        if (request.isArray()) {
            ArrayNode responses = objectMapper.createArrayNode();
            for (JsonNode req : request) {
                JsonNode resp = processSingleRequest(req, mcpProtocolVersion, mcpMethod, mcpName);
                if (resp != null) {
                    responses.add(resp);
                }
            }
            return ResponseEntity.ok(responses);
        }

        // 处理单个请求
        JsonNode response = processSingleRequest(request, mcpProtocolVersion, mcpMethod, mcpName);
        if (response == null) {
            // 通知类消息不需要响应（如 notifications/initialized）
            return ResponseEntity.accepted().build();
        }
        return ResponseEntity.ok(response);
    }

    /**
     * GET /mcp - 可选的 SSE 端点（用于服务端推送通知）
     * 对于不需要服务端主动推送的场景，返回 405 即可
     */
    @GetMapping("/mcp")
    public ResponseEntity<Void> getSseEndpoint() {
        // 不支持独立的 SSE 连接，返回 405
        return ResponseEntity.status(405).build();
    }

    /**
     * DELETE /mcp - 终止会话
     */
    @DeleteMapping("/mcp")
    public ResponseEntity<Void> deleteSession() {
        return ResponseEntity.ok().build();
    }

    /**
     * 处理单个 JSON-RPC 请求
     */
    private JsonNode processSingleRequest(JsonNode request, String mcpProtocolVersion, String mcpMethod, String mcpName) {
        // 验证 JSON-RPC 格式
        if (!request.has("jsonrpc") || !JSONRPC.equals(request.path("jsonrpc").asText())) {
            return makeError(null, -32600, "Invalid Request: missing or wrong jsonrpc version");
        }

        String method = request.path("method").asText("");
        JsonNode id = request.get("id"); // null for notifications
        JsonNode params = request.get("params");

        // 2026-07-28 无状态协议标准头校验（仅当客户端携带 Mcp-Protocol-Version 头时启用，旧版客户端不受影响）
        JsonNode headerError = validateHeaders(mcpProtocolVersion, mcpMethod, mcpName, method, params, id);
        if (headerError != null) {
            return headerError;
        }

        if ("ping".equals(method)) {
            log.debug("MCP JSON-RPC: method={}, id={}", method, id);
        } else {
            log.info("MCP JSON-RPC: method={}, id={}", method, id);
        }

        // 协商生效版本：Mcp-Protocol-Version 头优先，其次请求体声明，均无视为旧版客户端
        String effectiveVersion = (mcpProtocolVersion != null && !mcpProtocolVersion.isBlank())
                ? mcpProtocolVersion.trim() : negotiatedVersion(params);

        try {
            Object result = switch (method) {
                case "server/discover" -> handleDiscover();
                case "initialize" -> handleInitialize(params);
                case "notifications/initialized" -> null; // 通知，无需响应
                case "ping" -> handlePing();
                case "tools/list" -> handleToolsList(effectiveVersion);
                case "tools/call" -> handleToolsCall(params);
                case "resources/list" -> handleResourcesList(effectiveVersion);
                case "resources/read" -> handleResourcesRead(params);
                default -> throw new McpMethodNotFoundException("Unknown method: " + method);
            };

            // 通知类消息（没有 id）不需要响应
            if (id == null) {
                return null;
            }

            return makeResult(id, result);

        } catch (McpMethodNotFoundException e) {
            if (id == null) return null;
            return makeError(id, -32601, e.getMessage());
        } catch (Exception e) {
            log.error("MCP JSON-RPC 处理异常: method={}, error={}", method, e.getMessage(), e);
            if (id == null) return null;
            return makeError(id, -32603, "Internal error: " + e.getMessage());
        }
    }

    // ==================== 方法处理器 ====================

    /**
     * 处理现代无状态协议（2026-07-28）的 server/discover 发现请求。
     * 返回 supportedVersions + capabilities + _meta 信封（含 serverInfo / protocolVersion），
     * 客户端据此协商协议版本，无需再走 initialize 握手。
     */
    private ObjectNode handleDiscover() {
        ObjectNode result = objectMapper.createObjectNode();

        ArrayNode supportedVersions = result.putArray("supportedVersions");
        SUPPORTED_VERSIONS.forEach(supportedVersions::add);

        ObjectNode capabilities = objectMapper.createObjectNode();
        capabilities.putObject("tools");
        capabilities.putObject("resources");
        capabilities.putObject("logging");
        result.set("capabilities", capabilities);

        ObjectNode meta = objectMapper.createObjectNode();
        ObjectNode serverInfo = objectMapper.createObjectNode();
        serverInfo.put("name", "ontomind-knowledge-base");
        serverInfo.put("version", "1.0.0");
        meta.set(META_SERVER_INFO, serverInfo);
        meta.put(META_PROTOCOL_VERSION, MODERN_PROTOCOL_VERSION);
        meta.set(META_SERVER_CAPABILITIES, capabilities);
        result.set("_meta", meta);

        log.info("MCP server/discover: supportedVersions={}", SUPPORTED_VERSIONS);
        return result;
    }

    /**
     * 处理 initialize 请求（旧版握手）。
     * 按客户端声明的版本协商：现代客户端经 _meta 信封，旧版客户端经顶层 protocolVersion。
     */
    private ObjectNode handleInitialize(JsonNode params) {
        ObjectNode result = objectMapper.createObjectNode();

        String negotiated = negotiatedVersion(params);
        String version = negotiated != null ? negotiated : LEGACY_PROTOCOL_VERSION;
        result.put("protocolVersion", version);

        // capabilities - MCP 规范要求每个能力字段为对象（非布尔值）
        // 支持的能力用空对象 {}，不支持的能力省略（null）
        ObjectNode capabilities = objectMapper.createObjectNode();
        capabilities.putObject("tools");      // 支持工具调用
        capabilities.putObject("resources");   // 支持资源访问
        // prompts 不支持，不包含该字段
        capabilities.putObject("logging");     // 支持日志
        result.set("capabilities", capabilities);

        // serverInfo
        ObjectNode serverInfo = objectMapper.createObjectNode();
        serverInfo.put("name", "ontomind-knowledge-base");
        serverInfo.put("version", "1.0.0");
        result.set("serverInfo", serverInfo);

        // instructions
        result.put("instructions", """
                # OntoMind 本体知识库

                这是一个 MCP 服务器，提供对 OntoMind 本体知识库的访问能力。

                ## 可用功能

                - **工具调用**: 执行 SPARQL 查询、获取本体结构、搜索概念等
                - **资源访问**: 读取本体数据、访问 SPARQL 端点

                ## 快速开始

                1. 使用 `list_ontologies` 工具查看可用本体
                2. 使用 `get_ontology_schema` 获取本体结构
                3. 使用 `sparql_query` 执行查询

                ## 注意事项

                - 所有查询都是只读的，不会修改知识库数据
                - SPARQL 查询结果限制在 1000 条以内
                """);

        log.info("MCP 初始化完成: protocolVersion={}", version);
        return result;
    }

    /**
     * 处理 ping 请求
     */
    private ObjectNode handlePing() {
        return objectMapper.createObjectNode();
    }

    /**
     * 处理 tools/list 请求
     * 协商生效版本为 2026-07-28 时按规范补齐 resultType/cacheScope/ttlMs；旧版客户端保持经典形状。
     */
    private ObjectNode handleToolsList(String effectiveVersion) {
        List<McpTool> tools = toolService.listTools();
        ObjectNode result = objectMapper.createObjectNode();
        result.set("tools", objectMapper.valueToTree(tools));
        if (MODERN_PROTOCOL_VERSION.equals(effectiveVersion)) {
            result.put("resultType", "complete"); // 服务端全量返回、无分页，列表即完整
            result.put("cacheScope", "private");  // 会话私有缓存
            result.put("ttlMs", 0);               // 不强缓存，无副作用
        }
        return result;
    }

    /**
     * 处理 tools/call 请求
     */
    private ObjectNode handleToolsCall(JsonNode params) {
        String toolName = params.path("name").asText("");
        JsonNode argumentsNode = params.path("arguments");
        @SuppressWarnings("unchecked")
        Map<String, Object> arguments = objectMapper.convertValue(
                argumentsNode.isObject() ? argumentsNode : objectMapper.createObjectNode(),
                Map.class
        );

        log.info("MCP tools/call: tool={}, args={}", toolName, arguments);

        McpToolCallResponse response = toolService.callTool(toolName, arguments);
        return objectMapper.valueToTree(response);
    }

    /**
     * 处理 resources/list 请求
     * 协商生效版本为 2026-07-28 时按规范补齐 resultType/cacheScope/ttlMs；旧版客户端保持经典形状。
     */
    private ObjectNode handleResourcesList(String effectiveVersion) {
        List<McpResource> resources = resourceService.listResources();
        ObjectNode result = objectMapper.createObjectNode();
        result.set("resources", objectMapper.valueToTree(resources));
        if (MODERN_PROTOCOL_VERSION.equals(effectiveVersion)) {
            result.put("resultType", "complete");
            result.put("cacheScope", "private");
            result.put("ttlMs", 0);
        }
        return result;
    }

    /**
     * 处理 resources/read 请求
     */
    private ObjectNode handleResourcesRead(JsonNode params) {
        String uri = params.path("uri").asText("");
        McpResourceReadResponse response = resourceService.readResource(uri);
        return objectMapper.valueToTree(response);
    }

    /**
     * 从请求 params 解析客户端声明的协议版本：优先 _meta 信封（现代），其次顶层 protocolVersion（旧版）。
     * 仅在声明的版本属于服务端支持列表时返回；无有效版本信号时返回 null（由调用方决定兜底）。
     */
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

    /**
     * 校验 2026-07-28 无状态协议标准头与请求体的一致性。
     * 仅当客户端携带 Mcp-Protocol-Version 头（现代协议特征）时启用；旧版客户端不发这些头，跳过校验。
     * 不一致返回 -32020 HeaderMismatch，一致返回 null。
     */
    private JsonNode validateHeaders(String mcpProtocolVersion, String mcpMethod, String mcpName,
                                     String method, JsonNode params, JsonNode id) {
        if (mcpProtocolVersion == null || mcpProtocolVersion.isBlank()) {
            return null;
        }
        // 版本头须与请求体声明的协商版本一致（请求体未声明时无法比对，跳过）
        String negotiated = negotiatedVersion(params);
        if (negotiated != null && !mcpProtocolVersion.equals(negotiated)) {
            return makeError(id, -32020, "HeaderMismatch: Mcp-Protocol-Version=" + mcpProtocolVersion
                    + " != " + negotiated);
        }
        // 方法头须与 JSON-RPC method 一致
        if (mcpMethod != null && !mcpMethod.isBlank() && !mcpMethod.equals(method)) {
            return makeError(id, -32020, "HeaderMismatch: Mcp-Method=" + mcpMethod + " != " + method);
        }
        // 名称头须与 _meta 的 clientInfo.name 一致（能确定时才校验）
        if (mcpName != null && !mcpName.isBlank() && params != null && params.isObject()) {
            JsonNode clientName = params.path("_meta").path(META_CLIENT_INFO).path("name");
            if (!clientName.isMissingNode() && !clientName.isNull() && !clientName.asText().isEmpty()
                    && !clientName.asText().equals(mcpName)) {
                return makeError(id, -32020, "HeaderMismatch: Mcp-Name=" + mcpName + " != " + clientName.asText());
            }
        }
        return null;
    }

    // ==================== JSON-RPC 辅助方法 ====================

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

    /**
     * 自定义异常：方法未找到
     */
    private static class McpMethodNotFoundException extends RuntimeException {
        public McpMethodNotFoundException(String message) {
            super(message);
        }
    }
}
