package com.ontomind.mcp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.mcp.model.McpServer;
import com.ontomind.mcp.repository.McpServerRepository;
import com.ontomind.mcp.service.impl.McpServerServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class McpServerServiceImplTest {

    @Mock
    private McpServerRepository repository;

    @InjectMocks
    private McpServerServiceImpl service;

    private McpServer validServer;

    @BeforeEach
    void setUp() {
        validServer = McpServer.builder()
                .id("srv-1")
                .name("doris")
                .type("http")
                .url("http://doris-mcp:3000/mcp")
                .headersJson("{\"Authorization\":\"Bearer token\"}")
                .enabled(true)
                .build();
    }

    @Test
    void createValid() {
        when(repository.existsByName("doris")).thenReturn(false);
        when(repository.save(any(McpServer.class))).thenReturn(validServer);

        McpServer result = service.create(validServer);

        assertNotNull(result);
        assertEquals("doris", result.getName());
        verify(repository).save(any(McpServer.class));
    }

    @Test
    void createDuplicateNameThrows() {
        when(repository.existsByName("doris")).thenReturn(true);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(validServer));
        assertEquals(400, ex.getCode());
    }

    @Test
    void createInvalidNameThrows() {
        validServer.setName("bad name!");
        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(validServer));
        assertEquals(400, ex.getCode());
    }

    @Test
    void createChineseNameAllowed() {
        validServer.setName("Doris查询服务");
        when(repository.existsByName("Doris查询服务")).thenReturn(false);
        when(repository.save(any(McpServer.class))).thenReturn(validServer);

        McpServer result = service.create(validServer);

        assertNotNull(result);
        assertEquals("Doris查询服务", result.getName());
    }

    @Test
    void createReservedNameOntomindKbThrows() {
        validServer.setName("ontomind-kb");
        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(validServer));
        assertEquals(400, ex.getCode());
    }

    @Test
    void createInvalidTypeThrows() {
        validServer.setType("ftp");
        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(validServer));
        assertEquals(400, ex.getCode());
    }

    @Test
    void createUnsafeUrlThrows() {
        validServer.setUrl("file:///etc/passwd");
        BusinessException ex = assertThrows(BusinessException.class, () -> service.create(validServer));
        assertEquals(400, ex.getCode());
    }

    @Test
    void createSchemaLoadDefaultsToEagerWhenNull() {
        validServer.setSchemaLoad(null);
        when(repository.existsByName("doris")).thenReturn(false);
        when(repository.save(any(McpServer.class))).thenAnswer(inv -> inv.getArgument(0));

        McpServer result = service.create(validServer);

        assertEquals("eager", result.getSchemaLoad());
    }

    @Test
    void createSchemaLoadLazy() {
        validServer.setSchemaLoad("lazy");
        when(repository.existsByName("doris")).thenReturn(false);
        when(repository.save(any(McpServer.class))).thenAnswer(inv -> inv.getArgument(0));

        McpServer result = service.create(validServer);

        assertEquals("lazy", result.getSchemaLoad());
    }

    @Test
    void createSchemaLoadCaseInsensitive() {
        validServer.setSchemaLoad("LAZY");
        when(repository.existsByName("doris")).thenReturn(false);
        when(repository.save(any(McpServer.class))).thenAnswer(inv -> inv.getArgument(0));

        McpServer result = service.create(validServer);

        assertEquals("lazy", result.getSchemaLoad());
    }

    @Test
    void createSchemaLoadInvalidFallsBackToEager() {
        validServer.setSchemaLoad("weird");
        when(repository.existsByName("doris")).thenReturn(false);
        when(repository.save(any(McpServer.class))).thenAnswer(inv -> inv.getArgument(0));

        McpServer result = service.create(validServer);

        assertEquals("eager", result.getSchemaLoad());
    }

    @Test
    void updateSchemaLoadLazy() {
        McpServer existing = McpServer.builder()
                .id("srv-1")
                .name("doris")
                .type("http")
                .url("http://doris-mcp:3000/mcp")
                .enabled(true)
                .schemaLoad("eager")
                .build();
        McpServer incoming = McpServer.builder()
                .name("doris")
                .type("http")
                .url("http://doris-mcp:3000/mcp")
                .schemaLoad("lazy")
                .build();
        when(repository.findById("srv-1")).thenReturn(Optional.of(existing));
        when(repository.save(any(McpServer.class))).thenAnswer(inv -> inv.getArgument(0));

        McpServer result = service.update("srv-1", incoming);

        assertEquals("lazy", result.getSchemaLoad());
    }

    @Test
    void toggleFlipsEnabled() {
        when(repository.findById("srv-1")).thenReturn(Optional.of(validServer));
        when(repository.save(any(McpServer.class))).thenAnswer(inv -> inv.getArgument(0));

        McpServer result = service.toggle("srv-1");

        assertFalse(result.getEnabled());
    }

    @Test
    void getByIdReturnsUnmasked() throws Exception {
        when(repository.findById("srv-1")).thenReturn(Optional.of(validServer));

        McpServer result = service.getById("srv-1");

        assertEquals("srv-1", result.getId());
        JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(result.getHeadersJson());
        assertEquals("Bearer token", node.get("Authorization").asText());
    }

    @Test
    void listEnabledReturnsAll() throws Exception {
        when(repository.findByEnabledTrue()).thenReturn(List.of(validServer));

        List<McpServer> result = service.listEnabled();

        assertEquals(1, result.size());
        assertEquals("Bearer token", new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(result.get(0).getHeadersJson()).get("Authorization").asText());
    }

    @Test
    void listMasksHeadersJson() throws Exception {
        McpServer item = McpServer.builder()
                .id("srv-2")
                .name("masked")
                .type("sse")
                .url("https://mcp.example.com/mcp")
                .headersJson("{\"Authorization\":\"Bearer token\",\"X-Api-Key\":\"secret\"}")
                .enabled(true)
                .build();
        when(repository.findAll(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(item)));

        Page<McpServer> result = service.list(PageRequest.of(0, 10));

        JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(result.getContent().get(0).getHeadersJson());
        assertEquals("***", node.get("Authorization").asText());
        assertEquals("***", node.get("X-Api-Key").asText());
    }

    @Test
    void listInvalidHeadersJsonBecomesNull() {
        McpServer item = McpServer.builder()
                .id("srv-3")
                .name("badjson")
                .type("http")
                .url("http://mcp.example.com/mcp")
                .headersJson("not-valid-json")
                .enabled(true)
                .build();
        when(repository.findAll(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(item)));

        Page<McpServer> result = service.list(PageRequest.of(0, 10));

        assertNull(result.getContent().get(0).getHeadersJson());
    }
}
