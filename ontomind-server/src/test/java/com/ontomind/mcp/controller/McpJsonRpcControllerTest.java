package com.ontomind.mcp.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.iam.SessionTokenService;
import com.ontomind.mcp.model.McpRequestContext;
import com.ontomind.mcp.service.McpResourceService;
import com.ontomind.mcp.service.McpToolService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class McpJsonRpcControllerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final McpToolService toolService = mock(McpToolService.class);
    private final McpResourceService resourceService = mock(McpResourceService.class);
    private final SessionTokenService sessionTokenService = mock(SessionTokenService.class);
    private final McpRequestContext requestContext = new McpRequestContext();

    private McpJsonRpcController controller;

    @BeforeEach
    void setUp() {
        controller = new McpJsonRpcController(toolService, resourceService, requestContext, mapper,
                sessionTokenService);
    }

    private JsonNode rpc(String method, String paramsJson) throws Exception {
        String body = String.format(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"%s\",\"params\":%s}", method, paramsJson);
        return mapper.readTree(body);
    }

    @Test
    void serverDiscoverReturnsSupportedVersions() throws Exception {
        JsonNode req = rpc("server/discover",
                "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}");

        ResponseEntity<?> resp = controller.handleJsonRpc(
                req, null, null, null, null, null, "2026-07-28", "server/discover", "ontomind-admin");

        JsonNode result = mapper.valueToTree(resp.getBody()).path("result");
        String versions = result.path("supportedVersions").toString();
        assertTrue(versions.contains("2026-07-28"), "supportedVersions 应含 2026-07-28");
        assertTrue(versions.contains("2024-11-05"), "supportedVersions 应含 2024-11-05");
        assertEquals("ontomind-knowledge-base",
                result.path("_meta").path("io.modelcontextprotocol/serverInfo").path("name").asText());
        assertEquals("2026-07-28",
                result.path("_meta").path("io.modelcontextprotocol/protocolVersion").asText());
    }

    @Test
    void legacyInitializeReturnsLegacyVersion() throws Exception {
        JsonNode req = rpc("initialize",
                "{\"protocolVersion\":\"2024-11-05\",\"clientInfo\":{\"name\":\"test\",\"version\":\"1.0\"}}");

        // 旧版客户端不带 Mcp-* 标准头
        ResponseEntity<?> resp = controller.handleJsonRpc(req, null, null, null, null, null, null, null, null);

        JsonNode result = mapper.valueToTree(resp.getBody()).path("result");
        assertEquals("2024-11-05", result.path("protocolVersion").asText());
    }

    @Test
    void modernInitializeViaMetaNegotiatesModern() throws Exception {
        JsonNode req = rpc("initialize",
                "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}");

        ResponseEntity<?> resp = controller.handleJsonRpc(
                req, null, null, null, null, null, "2026-07-28", "initialize", "ontomind-admin");

        JsonNode result = mapper.valueToTree(resp.getBody()).path("result");
        assertEquals("2026-07-28", result.path("protocolVersion").asText());
    }

    @Test
    void initializeClampsUnsupportedVersionToLegacy() throws Exception {
        JsonNode req = rpc("initialize",
                "{\"protocolVersion\":\"1999-01-01\",\"clientInfo\":{\"name\":\"zcode\",\"version\":\"1.0\"}}");

        ResponseEntity<?> resp = controller.handleJsonRpc(req, null, null, null, null, null, null, null, null);

        JsonNode result = mapper.valueToTree(resp.getBody()).path("result");
        assertEquals("2024-11-05", result.path("protocolVersion").asText(),
                "请求不受支持的协议版本应被稳健钳制为 2024-11-05");
    }

    @Test
    void headerMethodMismatchReturns32020() throws Exception {
        JsonNode req = rpc("tools/list",
                "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}");

        // 版本头一致，但方法头 tools/call 与请求体 tools/list 不一致
        ResponseEntity<?> resp = controller.handleJsonRpc(
                req, null, null, null, null, null, "2026-07-28", "tools/call", "ontomind-admin");

        JsonNode body = mapper.valueToTree(resp.getBody());
        assertEquals(-32020, body.path("error").path("code").asInt());
        assertTrue(body.path("error").path("message").asText().contains("Mcp-Method"));
    }

    @Test
    void headerVersionMismatchReturns32020() throws Exception {
        JsonNode req = rpc("tools/list",
                "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2024-11-05\"}}");

        // 版本头 2026-07-28 与请求体 _meta 声明的 2024-11-05 不一致
        ResponseEntity<?> resp = controller.handleJsonRpc(
                req, null, null, null, null, null, "2026-07-28", "tools/list", "ontomind-admin");

        JsonNode body = mapper.valueToTree(resp.getBody());
        assertEquals(-32020, body.path("error").path("code").asInt());
        assertTrue(body.path("error").path("message").asText().contains("Mcp-Protocol-Version"));
    }

    @Test
    void legacyClientWithoutHeadersWorks() throws Exception {
        when(toolService.listTools()).thenReturn(List.of());
        JsonNode req = rpc("tools/list", "{}");

        ResponseEntity<?> resp = controller.handleJsonRpc(req, null, null, null, null, null, null, null, null);

        JsonNode body = mapper.valueToTree(resp.getBody());
        assertFalse(body.has("error"), "旧版客户端不应被标准头校验拦截");
        assertTrue(body.path("result").has("tools"));
    }

    @Test
    void modernToolsListIncludesResultFields() throws Exception {
        when(toolService.listTools()).thenReturn(List.of());
        JsonNode req = rpc("tools/list",
                "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}");

        ResponseEntity<?> resp = controller.handleJsonRpc(
                req, null, null, null, null, null, "2026-07-28", "tools/list", "ontomind-admin");

        JsonNode result = mapper.valueToTree(resp.getBody()).path("result");
        assertEquals("complete", result.path("resultType").asText());
        assertEquals("private", result.path("cacheScope").asText());
        assertEquals(0, result.path("ttlMs").asInt());
    }

    @Test
    void modernResourcesListIncludesResultFields() throws Exception {
        when(resourceService.listResources()).thenReturn(List.of());
        JsonNode req = rpc("resources/list",
                "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}");

        ResponseEntity<?> resp = controller.handleJsonRpc(
                req, null, null, null, null, null, "2026-07-28", "resources/list", "ontomind-admin");

        JsonNode result = mapper.valueToTree(resp.getBody()).path("result");
        assertEquals("complete", result.path("resultType").asText());
        assertEquals("private", result.path("cacheScope").asText());
        assertEquals(0, result.path("ttlMs").asInt());
    }

    @Test
    void legacyToolsListOmitsResultFields() throws Exception {
        when(toolService.listTools()).thenReturn(List.of());
        JsonNode req = rpc("tools/list", "{}");

        // 旧版客户端：无标准头、请求体无版本声明
        ResponseEntity<?> resp = controller.handleJsonRpc(req, null, null, null, null, null, null, null, null);

        JsonNode result = mapper.valueToTree(resp.getBody()).path("result");
        assertTrue(result.has("tools"));
        assertFalse(result.has("resultType"), "旧版客户端不应收到现代协议字段");
        assertFalse(result.has("cacheScope"));
        assertFalse(result.has("ttlMs"));
    }

    @Test
    void headerOnlyModernVersionGetsFields() throws Exception {
        when(toolService.listTools()).thenReturn(List.of());
        JsonNode req = rpc("tools/list", "{}"); // 请求体无版本声明

        // 仅经 Mcp-Protocol-Version 头声明现代版本，验证头优先级
        ResponseEntity<?> resp = controller.handleJsonRpc(
                req, null, null, null, null, null, "2026-07-28", "tools/list", "ontomind-admin");

        JsonNode result = mapper.valueToTree(resp.getBody()).path("result");
        assertEquals("complete", result.path("resultType").asText(),
                "头优先于请求体声明，仅头声明 2026-07-28 也应补齐字段");
    }

    @Test
    void metaOnlyModernVersionGetsFields() throws Exception {
        when(toolService.listTools()).thenReturn(List.of());
        JsonNode req = rpc("tools/list",
                "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}");

        // 无 Mcp-Protocol-Version 头，仅请求体 _meta 声明现代版本 → 走 negotiatedVersion(params) 兜底
        ResponseEntity<?> resp = controller.handleJsonRpc(req, null, null, null, null, null, null, null, null);

        JsonNode result = mapper.valueToTree(resp.getBody()).path("result");
        assertEquals("complete", result.path("resultType").asText(),
                "无头但 _meta 声明 2026-07-28 也应按现代协议补齐字段");
        assertEquals("private", result.path("cacheScope").asText());
        assertEquals(0, result.path("ttlMs").asInt());
    }
}
