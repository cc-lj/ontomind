package com.ontomind.mcp.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.mcp.model.McpServer;
import com.ontomind.mcp.repository.McpServerRepository;
import com.ontomind.mcp.service.McpClientService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 服务端 MCP JSON-RPC 2.0 客户端。
 * 同时兼容现代无状态协议（2026-07-28）与旧版握手协议（2024-11-05 / 2025-03-26 / 2025-06-18）。
 * 策略：先以 server/discover（带 params._meta 信封）探测现代协议，失败则回退 initialize 握手。
 * 复用 RestTemplate，支持 Streamable HTTP（POST）与旧式 SSE（best-effort）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class McpClientServiceImpl implements McpClientService {

    /** 旧版握手协议版本（initialize 兜底默认值） */
    private static final String LEGACY_PROTOCOL_VERSION = "2024-11-05";
    /** 现代无状态协议版本（本客户端首选协商版本） */
    private static final String MODERN_PROTOCOL_VERSION = "2026-07-28";
    /** _meta 信封的命名空间键 */
    private static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";
    private static final String META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";
    private static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";
    private static final String META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";
    private static final String CLIENT_NAME = "ontomind-admin";
    private static final String CLIENT_VERSION = "1.0.0";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 单次探测超时（connect/read），防止慢/挂起服务阻塞管理端点线程 */
    private static final int TIMEOUT_MS = 10_000;
    // 非 final：测试用反射替换为 spy；final 字段在 JDK17 下反射替换会抛 IllegalAccessException
    private RestTemplate restTemplate = buildRestTemplate();

    private final McpServerRepository repository;

    /** 构建带 10s connect/read 超时的 RestTemplate（JDK 内置 factory，无额外依赖） */
    private static RestTemplate buildRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(TIMEOUT_MS);
        factory.setReadTimeout(TIMEOUT_MS);
        return new RestTemplate(factory);
    }

    @Override
    public Map<String, Object> test(String serverId) {
        McpServer server = getServer(serverId);
        checkSupportedType(server);
        long start = System.nanoTime();
        try {
            Map<String, Object> result;
            String protocolVersion;
            try {
                result = discover(server);
                protocolVersion = extractModernProtocolVersion(result);
            } catch (Exception modernEx) {
                log.debug("server/discover 探测失败，回退旧版 initialize 握手: server={}, reason={}", server.getName(), rootMessage(modernEx));
                result = initializeLegacy(server);
                protocolVersion = String.valueOf(result.getOrDefault("protocolVersion", LEGACY_PROTOCOL_VERSION));
            }
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            JsonNode serverInfo = extractServerInfo(result);
            return new LinkedHashMap<>(Map.of(
                    "ok", true,
                    "protocolVersion", protocolVersion,
                    "serverInfo", Map.of(
                            "name", serverInfo != null && serverInfo.hasNonNull("name") ? serverInfo.get("name").asText() : "",
                            "version", serverInfo != null && serverInfo.hasNonNull("version") ? serverInfo.get("version").asText() : ""),
                    "latencyMs", latencyMs));
        } catch (Exception e) {
            log.warn("MCP 连接测试失败: server={}, error={}", server.getName(), rootMessage(e));
            return Map.of("ok", false, "error", friendlyError(e));
        }
    }

    /**
     * 网关透传给上游 MCP 的调用方身份头（仅 forwardIdentity=true 的服务生效）。
     * 用 ThreadLocal 按调用线程传递：buildHeaders 在 rpc 深处调用，逐层改签名侵入太大；
     * 网关调用是同步的请求线程，set/remove 成对出现，不会跨请求泄漏。
     */
    private static final ThreadLocal<Map<String, String>> FORWARDED_IDENTITY = new ThreadLocal<>();

    @Override
    public Map<String, Object> listTools(String serverId, Map<String, String> forwardedIdentity) {
        FORWARDED_IDENTITY.set(forwardedIdentity);
        try {
            return listTools(serverId);
        } finally {
            FORWARDED_IDENTITY.remove();
        }
    }

    @Override
    public Map<String, Object> callTool(String serverId, String toolName, Map<String, Object> arguments,
                                        Map<String, String> forwardedIdentity) {
        FORWARDED_IDENTITY.set(forwardedIdentity);
        try {
            return callTool(serverId, toolName, arguments);
        } finally {
            FORWARDED_IDENTITY.remove();
        }
    }

    @Override
    public Map<String, Object> probe(String serverId, Map<String, String> forwardedIdentity) {
        FORWARDED_IDENTITY.set(forwardedIdentity);
        try {
            return probe(serverId);
        } finally {
            FORWARDED_IDENTITY.remove();
        }
    }

    @Override
    public Map<String, Object> listTools(String serverId) {
        McpServer server = getServer(serverId);
        checkSupportedType(server);
        try {
            Map<String, Object> toolsResult;
            try {
                toolsResult = toolsList(server, true);
            } catch (Exception modernEx) {
                log.debug("tools/list（现代协议）失败，回退旧版: server={}, reason={}", server.getName(), rootMessage(modernEx));
                initializeLegacy(server);
                toolsResult = toolsList(server, false);
            }
            JsonNode tools = MAPPER.valueToTree(toolsResult.getOrDefault("tools", List.of()));
            List<Map<String, Object>> list = new ArrayList<>();
            if (tools.isArray()) {
                for (JsonNode t : tools) {
                    list.add(Map.of(
                            "name", t.hasNonNull("name") ? t.get("name").asText() : "",
                            "description", t.hasNonNull("description") ? t.get("description").asText() : "",
                            "inputSchema", t.hasNonNull("inputSchema") ? t.get("inputSchema") : MAPPER.nullNode()));
                }
            }
            return Map.of("tools", list);
        } catch (Exception e) {
            log.warn("MCP 工具列表获取失败: server={}, error={}", server.getName(), rootMessage(e));
            return Map.of("ok", false, "error", friendlyError(e));
        }
    }

    @Override
    public Map<String, Object> callTool(String serverId, String toolName, Map<String, Object> arguments) {
        McpServer server = getServer(serverId);
        checkSupportedType(server);
        try {
            Map<String, Object> result;
            try {
                result = toolsCall(server, true, toolName, arguments);
            } catch (Exception modernEx) {
                log.debug("tools/call（现代协议）失败，回退旧版: server={}, tool={}, reason={}",
                        server.getName(), toolName, rootMessage(modernEx));
                initializeLegacy(server);
                result = toolsCall(server, false, toolName, arguments);
            }
            return result;
        } catch (Exception e) {
            log.warn("MCP 工具调用失败: server={}, tool={}, error={}", server.getName(), toolName, rootMessage(e));
            return Map.of("ok", false, "error", friendlyError(e));
        }
    }

    @Override
    public Map<String, Object> probe(String serverId) {
        McpServer server = getServer(serverId);
        checkSupportedType(server);
        try {
            // 1. 拿工具清单（现代协议优先，失败回退旧版；现代/旧版标志贯穿后续 tools/call）
            boolean modern;
            Map<String, Object> toolsResult;
            try {
                toolsResult = toolsList(server, true);
                modern = true;
            } catch (Exception modernEx) {
                log.debug("tools/list（现代协议）失败，回退旧版: server={}, reason={}", server.getName(), rootMessage(modernEx));
                initializeLegacy(server);
                toolsResult = toolsList(server, false);
                modern = false;
            }

            JsonNode tools = MAPPER.valueToTree(toolsResult.getOrDefault("tools", List.of()));
            List<Map<String, Object>> toolList = new ArrayList<>();
            if (tools.isArray()) {
                for (JsonNode t : tools) {
                    toolList.add(Map.of(
                            "name", t.hasNonNull("name") ? t.get("name").asText() : "",
                            "description", t.hasNonNull("description") ? t.get("description").asText() : ""));
                }
            }

            // 2. 对「域工具」（描述含 discover/empty object 的渐进式暴露工具）各调一次空对象，
            //    收集其子工具/schema。不硬编码服务名/工具名，仅按描述特征识别。
            List<Map<String, Object>> discovered = new ArrayList<>();
            if (tools.isArray()) {
                for (JsonNode t : tools) {
                    if (!t.isObject()) continue;
                    String name = t.hasNonNull("name") ? t.get("name").asText() : "";
                    String desc = t.hasNonNull("description") ? t.get("description").asText() : "";
                    if (name.isEmpty() || !isDomainTool(desc)) continue;
                    String text = discoverDomainTool(server, modern, name);
                    if (text != null) {
                        discovered.add(Map.of(
                                "name", name,
                                "description", desc,
                                "content", text));
                    }
                }
            }

            return Map.of("ok", true, "tools", toolList, "discovered", discovered);
        } catch (Exception e) {
            log.warn("MCP 服务探测失败: server={}, error={}", server.getName(), rootMessage(e));
            return Map.of("ok", false, "error", friendlyError(e));
        }
    }

    private McpServer getServer(String id) {
        return repository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "服务不存在"));
    }

    /** SSE 类型走旧式事件流，暂不支持服务端自动探测（不影响注册与 Hermes 接入） */
    private void checkSupportedType(McpServer server) {
        if ("sse".equalsIgnoreCase(server.getType())) {
            throw new BusinessException("该 SSE 服务暂不支持自动探测（best-effort），不影响注册与 Hermes 接入");
        }
    }

    private Map<String, String> buildHeaders(McpServer server) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json, text/event-stream");
        if (server.getHeadersJson() != null && !server.getHeadersJson().isBlank()) {
            try {
                JsonNode node = MAPPER.readTree(server.getHeadersJson());
                node.fields().forEachRemaining(e -> headers.put(e.getKey(), e.getValue().asText()));
            } catch (Exception e) {
                log.warn("headersJson 解析失败，忽略认证头: {}", server.getName());
            }
        }
        // 按服务开关透传调用方身份（仅网关 tools/call、tools/list 设置；管理页探测无此上下文）：
        // 上游为平台内部 MCP（如 ontomind-mcp）时，它回调 server REST 需要真实主体，
        // 否则 IAM 对「内部服务未转发身份」fail-closed 为匿名 → /datasources 403。
        if (Boolean.TRUE.equals(server.getForwardIdentity())) {
            Map<String, String> forwarded = FORWARDED_IDENTITY.get();
            if (forwarded != null && !forwarded.isEmpty()) {
                headers.putAll(forwarded);
            }
        }
        return headers;
    }

    /** 现代协议（2026-07-28）：params 仅携带 _meta 信封 */
    private Map<String, Object> buildMetaParams() {
        return Map.of(
                "_meta", Map.of(
                        META_PROTOCOL_VERSION, MODERN_PROTOCOL_VERSION,
                        META_CLIENT_CAPABILITIES, Map.of(),
                        META_CLIENT_INFO, Map.of("name", CLIENT_NAME, "version", CLIENT_VERSION)));
    }

    /** 现代协议发现：server/discover（带 _meta）。校验返回确为 DiscoverResult，否则视为旧版服务。 */
    private Map<String, Object> discover(McpServer server) {
        Map<String, Object> result = rpc(server, "server/discover", buildMetaParams());
        if (!result.containsKey("supportedVersions")) {
            throw new BusinessException("服务端未返回 supportedVersions，视为旧版协议");
        }
        return result;
    }

    /** 旧版握手：initialize（params 平铺，无 _meta） */
    private Map<String, Object> initializeLegacy(McpServer server) {
        Map<String, Object> params = Map.of(
                "protocolVersion", LEGACY_PROTOCOL_VERSION,
                "capabilities", Map.of(),
                "clientInfo", Map.of("name", CLIENT_NAME, "version", CLIENT_VERSION));
        return rpc(server, "initialize", params);
    }

    /** tools/list：现代协议带 _meta，旧版协议空 params */
    private Map<String, Object> toolsList(McpServer server, boolean modern) {
        Map<String, Object> params = modern ? buildMetaParams() : Map.of();
        return rpc(server, "tools/list", params);
    }

    /** tools/call：现代协议带 _meta + name/arguments，旧版协议仅 name/arguments */
    private Map<String, Object> toolsCall(McpServer server, boolean modern, String name, Map<String, Object> arguments) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (modern) {
            params.putAll(buildMetaParams());
        }
        params.put("name", name);
        params.put("arguments", arguments == null ? Map.of() : arguments);
        return rpc(server, "tools/call", params);
    }

    /** tools/call 不带 arguments 字段（区别于空对象 {}，部分服务端按「无参」触发子工具发现） */
    private Map<String, Object> toolsCallNoArgs(McpServer server, boolean modern, String name) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (modern) {
            params.putAll(buildMetaParams());
        }
        params.put("name", name);
        return rpc(server, "tools/call", params);
    }

    /**
     * 判断工具是否为「渐进式暴露」域工具：描述里约定「传空对象先发现子工具」。
     * 以描述特征识别（discover / empty object），不硬编码任何服务名或工具名。
     */
    private boolean isDomainTool(String description) {
        if (description == null || description.isBlank()) {
            return false;
        }
        String lower = description.toLowerCase();
        return lower.contains("discover")
                || lower.contains("empty object")
                || lower.contains("sub-tool") || lower.contains("subtool")
                || lower.contains("child tool") || lower.contains("child_tool")
                || lower.contains("子工具") || lower.contains("域工具");
    }

    /**
     * 对域工具做「子工具发现」：先空对象 {} 探测，失败回退「无参」探测。
     * 部分服务端区分两者（空对象可能被当作无效查询，无参才触发子工具发现）。
     * 两路都失败返回 null（非致命），由调用方跳过注入。
     */
    private String discoverDomainTool(McpServer server, boolean modern, String name) {
        try {
            return extractToolResultText(toolsCall(server, modern, name, Map.of()));
        } catch (Exception firstEx) {
            try {
                return extractToolResultText(toolsCallNoArgs(server, modern, name));
            } catch (Exception secondEx) {
                log.warn("域工具 {} 子工具发现失败（非致命，不会注入其子工具/schema）: 空对象={}, 无参={}",
                        name, rootMessage(firstEx), rootMessage(secondEx));
                return null;
            }
        }
    }

    /**
     * 从 MCP tools/call 返回中提取文本内容，兼容多种结构：
     * - content: [{type: "text", text: "..."}]（标准）
     * - structuredContent: {...}（结构化）
     * - 其他：整体序列化兜底
     */
    private String extractToolResultText(Map<String, Object> result) {
        if (result == null) {
            return "";
        }
        Object content = result.get("content");
        if (content instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Object text = m.get("text");
                    if (text != null) {
                        sb.append(text).append('\n');
                    }
                }
            }
            if (!sb.isEmpty()) {
                return sb.toString();
            }
        }
        Object structured = result.get("structuredContent");
        if (structured != null) {
            return MAPPER.valueToTree(structured).toString();
        }
        return MAPPER.valueToTree(result).toString();
    }

    /** 从 DiscoverResult 提取协商到的协议版本：优先 2026-07-28，否则取 supportedVersions 首个 */
    private String extractModernProtocolVersion(Map<String, Object> discoverResult) {
        Object sv = discoverResult.get("supportedVersions");
        if (sv instanceof List<?> list) {
            for (Object v : list) {
                if (MODERN_PROTOCOL_VERSION.equals(String.valueOf(v))) {
                    return MODERN_PROTOCOL_VERSION;
                }
            }
            if (!list.isEmpty()) {
                return String.valueOf(list.get(0));
            }
        }
        return MODERN_PROTOCOL_VERSION;
    }

    /** 提取 serverInfo：现代协议在 _meta['io.modelcontextprotocol/serverInfo']，旧版在顶层 serverInfo */
    private JsonNode extractServerInfo(Map<String, Object> result) {
        Object meta = result.get("_meta");
        if (meta instanceof Map<?, ?> metaMap) {
            Object si = metaMap.get(META_SERVER_INFO);
            if (si != null) {
                return MAPPER.valueToTree(si);
            }
        }
        Object si = result.get("serverInfo");
        return si == null ? null : MAPPER.valueToTree(si);
    }

    /** 请求所携带的协议版本：现代协议取自 _meta['io.modelcontextprotocol/protocolVersion']，旧版取自顶层 protocolVersion */
    private String protocolVersionOf(Map<String, Object> params) {
        Object meta = params.get("_meta");
        if (meta instanceof Map<?, ?> metaMap) {
            Object pv = metaMap.get(META_PROTOCOL_VERSION);
            if (pv != null) {
                return String.valueOf(pv);
            }
        }
        Object pv = params.get("protocolVersion");
        return pv == null ? LEGACY_PROTOCOL_VERSION : String.valueOf(pv);
    }

    /** 发送 JSON-RPC 请求（http 类型：POST url，解析 JSON 或 SSE data: 事件） */
    @SuppressWarnings("unchecked")
    private Map<String, Object> rpc(McpServer server, String method, Map<String, Object> params) {
        // 发起请求前兜底复检 URL 协议白名单，防 DB 篡改或不经 validate 的写路径造成 SSRF
        String url = server.getUrl();
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
            throw new BusinessException("仅支持 http/https 协议的服务地址");
        }

        Map<String, Object> body = Map.of(
                "jsonrpc", "2.0",
                "id", System.currentTimeMillis(),
                "method", method,
                "params", params);

        HttpHeaders headers = new HttpHeaders();
        buildHeaders(server).forEach(headers::set);
        // 2026-07-28 无状态协议要求以下标准头与请求体一致，否则被 -32020 HeaderMismatch 拒绝：
        // Mcp-Protocol-Version ↔ _meta 的 protocolVersion；Mcp-Method ↔ body.method
        headers.set("Mcp-Protocol-Version", protocolVersionOf(params));
        headers.set("Mcp-Method", method);
        // Mcp-Name：tools/call 时与 body 的 name（工具名）一致——部分网关（如 Doris MCP）校验该头等于工具名；
        // discover/initialize/tools/list 的 params 无顶层 name，保持与 clientInfo.name 一致。
        headers.set("Mcp-Name", params.containsKey("name") ? String.valueOf(params.get("name")) : CLIENT_NAME);
        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);

        ResponseEntity<String> resp = restTemplate.exchange(
                url, HttpMethod.POST, entity, String.class);

        return parseResponse(resp.getBody());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseResponse(String body) {
        if (body == null || body.isBlank()) {
            throw new BusinessException("空响应");
        }
        String trimmed = body.trim();
        // 优先按 JSON 解析；避免含 "data:" 子串的合法 JSON 被误判为 SSE
        if (isJson(trimmed)) {
            return extractResult(trimmed);
        }
        // 非 JSON 且确为 SSE（以 event:/data: 开头）时，回退按 data: 行提取 JSON-RPC result
        if (trimmed.startsWith("event:") || trimmed.startsWith("data:")) {
            for (String line : trimmed.split("\n")) {
                String l = line.trim();
                if (l.startsWith("data:")) {
                    String json = l.substring("data:".length()).trim();
                    return extractResult(json);
                }
            }
            throw new BusinessException("未解析到 SSE data 事件");
        }
        return extractResult(trimmed);
    }

    /** 是否可解析为 JSON（用于区分 Streamable HTTP 的 JSON 响应与 SSE 事件流） */
    private boolean isJson(String s) {
        try {
            MAPPER.readTree(s);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> extractResult(String json) {
        try {
            JsonNode node = MAPPER.readTree(json);
            if (node.hasNonNull("error")) {
                throw new BusinessException("JSON-RPC 错误: " + node.get("error"));
            }
            JsonNode result = node.get("result");
            if (result == null || result.isNull()) {
                return Map.of();
            }
            return MAPPER.convertValue(result, Map.class);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("非 JSON-RPC 响应: " + e.getMessage());
        }
    }

    private String friendlyError(Exception e) {
        String msg = rootMessage(e);
        if (msg.contains("Connection refused") || msg.contains("Connection timed out")
                || msg.contains("UnknownHost") || msg.contains("connect timed out")) {
            return "连接失败，请检查 URL 与网络";
        }
        return msg;
    }

    /** 追溯到根因的 message（无 message 时回退类名），供错误提示与日志复用 */
    private String rootMessage(Exception e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }
}
