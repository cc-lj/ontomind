package com.ontomind.mcp.service;

import com.ontomind.mcp.model.McpServer;
import com.ontomind.mcp.repository.McpServerRepository;
import com.ontomind.mcp.service.impl.McpClientServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class McpClientServiceImplTest {

    private final McpServerRepository repository = mock(McpServerRepository.class);
    private final RestTemplate restTemplate = spy(new RestTemplate());

    private McpClientServiceImpl service;

    private McpClientServiceImpl buildService(String responseBody) throws Exception {
        // 用 spy 拦截 RestTemplate.exchange，避免真实网络
        doReturn(new ResponseEntity<>(responseBody, HttpStatus.OK))
                .when(restTemplate).exchange(anyString(), eq(HttpMethod.POST), any(), eq(String.class));

        McpClientServiceImpl srv = new McpClientServiceImpl(repository);
        // 通过反射替换 restTemplate 字段（restTemplate 为非 final，JDK17 下可成功）
        java.lang.reflect.Field f = McpClientServiceImpl.class.getDeclaredField("restTemplate");
        f.setAccessible(true);
        f.set(srv, restTemplate);
        return srv;
    }

    @Test
    void testInitializeSuccess() throws Exception {
        McpServer server = McpServer.builder().id("s1").name("doris").type("http")
                .url("http://doris-mcp:3000/mcp").build();
        when(repository.findById("s1")).thenReturn(Optional.of(server));

        service = buildService(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2024-11-05\",\"serverInfo\":{\"name\":\"doris\",\"version\":\"1.0.0\"}}}");

        Map<String, Object> result = service.test("s1");

        assertEquals(true, result.get("ok"));
        assertEquals("2024-11-05", result.get("protocolVersion"));
    }

    @Test
    void testMissingServerInfoDoesNotNpe() throws Exception {
        McpServer server = McpServer.builder().id("s1").name("doris").type("http")
                .url("http://doris-mcp:3000/mcp").build();
        when(repository.findById("s1")).thenReturn(Optional.of(server));

        service = buildService(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2024-11-05\"}}");

        Map<String, Object> result = service.test("s1");

        assertEquals(true, result.get("ok"));
        @SuppressWarnings("unchecked")
        Map<String, Object> serverInfo = (Map<String, Object>) result.get("serverInfo");
        assertEquals("", serverInfo.get("name"));
    }

    @Test
    void testListToolsParsesArray() throws Exception {
        McpServer server = McpServer.builder().id("s1").name("doris").type("http")
                .url("http://doris-mcp:3000/mcp").build();
        when(repository.findById("s1")).thenReturn(Optional.of(server));

        service = buildService(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"exec_query\",\"description\":\"run sql\",\"inputSchema\":{}}]}}");

        Map<String, Object> result = service.listTools("s1");

        assertTrue(result.containsKey("tools"));
    }

    @Test
    void testSseReturnsFriendlyError() throws Exception {
        McpServer server = McpServer.builder().id("s2").name("legacy").type("sse")
                .url("http://legacy/sse").build();
        when(repository.findById("s2")).thenReturn(Optional.of(server));

        service = buildService("");

        Map<String, Object> result = service.test("s2");

        assertEquals(false, result.get("ok"));
        assertTrue(((String) result.get("error")).contains("SSE"));
    }

    @Test
    void testJsonContainingDataSubstringIsNotMisdetectedAsSse() throws Exception {
        // 合法 JSON 的 description 含 "data:" 子串，不应被误判为 SSE 而失败（回归 Critical #3 同类修复）
        McpServer server = McpServer.builder().id("s1").name("doris").type("http")
                .url("http://doris-mcp:3000/mcp").build();
        when(repository.findById("s1")).thenReturn(Optional.of(server));

        service = buildService(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"export\",\"description\":\"data: export to csv\",\"inputSchema\":{}}]}}");

        Map<String, Object> result = service.listTools("s1");

        assertTrue(result.containsKey("tools"));
        assertFalse(result.containsKey("ok"));
    }

    @Test
    void testNonHttpUrlRejectedAtRequest() throws Exception {
        // DB 篡改或绕过 validate 的写路径：file:// URL 应在发起请求处被兜底拒绝（SSRF）
        McpServer server = McpServer.builder().id("s3").name("evil").type("http")
                .url("file:///etc/passwd").build();
        when(repository.findById("s3")).thenReturn(Optional.of(server));

        service = buildService("");

        Map<String, Object> result = service.test("s3");

        assertEquals(false, result.get("ok"));
        assertTrue(((String) result.get("error")).contains("http"));
        verify(restTemplate, never()).exchange(anyString(), any(HttpMethod.class), any(), any(Class.class));
    }

    @Test
    void testRestTemplateHasConnectAndReadTimeout() throws Exception {
        McpClientServiceImpl srv = new McpClientServiceImpl(repository);
        java.lang.reflect.Field f = McpClientServiceImpl.class.getDeclaredField("restTemplate");
        f.setAccessible(true);
        RestTemplate rt = (RestTemplate) f.get(srv);

        assertInstanceOf(SimpleClientHttpRequestFactory.class, rt.getRequestFactory());
        SimpleClientHttpRequestFactory factory = (SimpleClientHttpRequestFactory) rt.getRequestFactory();

        // SimpleClientHttpRequestFactory 无公开 getter，反射读取其 connect/read 超时字段
        java.lang.reflect.Field connectField = SimpleClientHttpRequestFactory.class.getDeclaredField("connectTimeout");
        connectField.setAccessible(true);
        java.lang.reflect.Field readField = SimpleClientHttpRequestFactory.class.getDeclaredField("readTimeout");
        readField.setAccessible(true);
        assertEquals(10_000, connectField.getInt(factory));
        assertEquals(10_000, readField.getInt(factory));
    }

    @Test
    void testModernDiscoverSuccess() throws Exception {
        McpServer server = McpServer.builder().id("s1").name("doris").type("http")
                .url("http://doris-mcp:3000/mcp").build();
        when(repository.findById("s1")).thenReturn(Optional.of(server));

        // 现代 DiscoverResult：supportedVersions + capabilities + _meta.serverInfo
        service = buildService(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"supportedVersions\":[\"2025-11-25\",\"2026-07-28\"],\"capabilities\":{},\"_meta\":{\"io.modelcontextprotocol/serverInfo\":{\"name\":\"doris-mcp-server\",\"version\":\"1.0.0\"}}}}");

        Map<String, Object> result = service.test("s1");

        assertEquals(true, result.get("ok"));
        assertEquals("2026-07-28", result.get("protocolVersion"));
        @SuppressWarnings("unchecked")
        Map<String, Object> serverInfo = (Map<String, Object>) result.get("serverInfo");
        assertEquals("doris-mcp-server", serverInfo.get("name"));
        assertEquals("1.0.0", serverInfo.get("version"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testModernToolsListSendsMetaEnvelopeAndSkipsInitialize() throws Exception {
        McpServer server = McpServer.builder().id("s1").name("doris").type("http")
                .url("http://doris-mcp:3000/mcp").build();
        when(repository.findById("s1")).thenReturn(Optional.of(server));

        List<Map<String, Object>> bodies = new ArrayList<>();
        doAnswer(inv -> {
            HttpEntity<?> entity = inv.getArgument(2);
            if (entity.getBody() instanceof Map) {
                bodies.add((Map<String, Object>) entity.getBody());
            }
            return new ResponseEntity<>(
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"exec_query\",\"description\":\"run sql\",\"inputSchema\":{}}]}}",
                    HttpStatus.OK);
        }).when(restTemplate).exchange(anyString(), eq(HttpMethod.POST), any(), eq(String.class));

        McpClientServiceImpl srv = new McpClientServiceImpl(repository);
        java.lang.reflect.Field f = McpClientServiceImpl.class.getDeclaredField("restTemplate");
        f.setAccessible(true);
        f.set(srv, restTemplate);

        Map<String, Object> result = srv.listTools("s1");

        assertTrue(result.containsKey("tools"));
        // 现代协议 tools/list 应单次请求即成功，无需 initialize 握手（请求数为 1，不是 2）
        assertEquals(1, bodies.size());
        Map<String, Object> body = bodies.get(0);
        assertEquals("tools/list", body.get("method"));
        Map<String, Object> params = (Map<String, Object>) body.get("params");
        Map<String, Object> meta = (Map<String, Object>) params.get("_meta");
        assertEquals("2026-07-28", meta.get("io.modelcontextprotocol/protocolVersion"));
        assertTrue(meta.containsKey("io.modelcontextprotocol/clientCapabilities"));
    }

    @Test
    void testRpcSendsProtocolVersionHeader() throws Exception {
        McpServer server = McpServer.builder().id("s1").name("doris").type("http")
                .url("http://doris-mcp:3000/mcp").build();
        when(repository.findById("s1")).thenReturn(Optional.of(server));

        List<HttpHeaders> captured = new ArrayList<>();
        doAnswer(inv -> {
            HttpEntity<?> entity = inv.getArgument(2);
            captured.add(entity.getHeaders());
            // 现代 DiscoverResult
            return new ResponseEntity<>(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"supportedVersions\":[\"2025-11-25\",\"2026-07-28\"],\"capabilities\":{},\"_meta\":{\"io.modelcontextprotocol/serverInfo\":{\"name\":\"doris-mcp-server\",\"version\":\"1.0.0\"}}}}",
                    HttpStatus.OK);
        }).when(restTemplate).exchange(anyString(), eq(HttpMethod.POST), any(), eq(String.class));

        McpClientServiceImpl srv = new McpClientServiceImpl(repository);
        java.lang.reflect.Field f = McpClientServiceImpl.class.getDeclaredField("restTemplate");
        f.setAccessible(true);
        f.set(srv, restTemplate);

        Map<String, Object> result = srv.test("s1");

        assertEquals(true, result.get("ok"));
        // discover 成功即返回，仅 1 次请求（无需回退 initialize）；且三个标准头与请求体一致
        assertEquals(1, captured.size());
        assertEquals("2026-07-28", captured.get(0).getFirst("Mcp-Protocol-Version"));
        assertEquals("server/discover", captured.get(0).getFirst("Mcp-Method"));
        assertEquals("ontomind-admin", captured.get(0).getFirst("Mcp-Name"));
    }

    @Test
    void testToolsCallSendsToolNameAsMcpNameHeader() throws Exception {
        // 回归：部分网关（如 Doris MCP）校验 mcp-name 头等于请求体 name（工具名），而非 clientInfo.name
        McpServer server = McpServer.builder().id("s1").name("doris").type("http")
                .url("http://doris-mcp:3000/mcp").build();
        when(repository.findById("s1")).thenReturn(Optional.of(server));

        List<HttpHeaders> captured = new ArrayList<>();
        doAnswer(inv -> {
            HttpEntity<?> entity = inv.getArgument(2);
            captured.add(entity.getHeaders());
            return new ResponseEntity<>(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}}",
                    HttpStatus.OK);
        }).when(restTemplate).exchange(anyString(), eq(HttpMethod.POST), any(), eq(String.class));

        McpClientServiceImpl srv = new McpClientServiceImpl(repository);
        java.lang.reflect.Field f = McpClientServiceImpl.class.getDeclaredField("restTemplate");
        f.setAccessible(true);
        f.set(srv, restTemplate);

        srv.callTool("s1", "doris_query", Map.of());

        assertEquals(1, captured.size());
        assertEquals("tools/call", captured.get(0).getFirst("Mcp-Method"));
        assertEquals("doris_query", captured.get(0).getFirst("Mcp-Name"));
    }
}
