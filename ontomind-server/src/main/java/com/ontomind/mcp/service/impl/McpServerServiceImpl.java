package com.ontomind.mcp.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.mcp.model.McpServer;
import com.ontomind.mcp.repository.McpServerRepository;
import com.ontomind.mcp.service.McpServerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 外部 MCP 服务管理实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class McpServerServiceImpl implements McpServerService {

    private static final Pattern NAME_PATTERN = Pattern.compile("^[\\u4e00-\\u9fffa-zA-Z0-9_-]+$");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final McpServerRepository repository;

    @Override
    @Transactional(readOnly = true)
    public Page<McpServer> list(Pageable pageable) {
        Page<McpServer> page = repository.findAll(pageable);
        // 脱敏 headersJson（列表只展示 header 名，值打码），避免敏感 token 泄露
        page.getContent().forEach(this::maskHeadersJson);
        return page;
    }

    @Override
    @Transactional
    public McpServer create(McpServer server) {
        validate(server);
        if (repository.existsByName(server.getName().trim())) {
            throw new BusinessException(400, "服务名称已存在: " + server.getName());
        }
        McpServer entity = McpServer.builder()
                .name(server.getName().trim())
                .type(server.getType().trim().toLowerCase())
                .url(server.getUrl().trim())
                .headersJson(server.getHeadersJson())
                .description(server.getDescription())
                .enabled(server.getEnabled() == null || server.getEnabled())
                .parallelToolCalls(Boolean.TRUE.equals(server.getParallelToolCalls()))
                .forwardIdentity(Boolean.TRUE.equals(server.getForwardIdentity()))
                .schemaLoad(normalizeSchemaLoad(server.getSchemaLoad()))
                .build();
        McpServer saved = repository.save(entity);
        log.info("外部 MCP 服务已创建: id={}, name={}, type={}", saved.getId(), saved.getName(), saved.getType());
        return saved;
    }

    @Override
    @Transactional
    public McpServer update(String id, McpServer server) {
        McpServer existing = repository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "服务不存在"));
        validate(server);
        if (!existing.getName().equals(server.getName().trim())
                && repository.existsByName(server.getName().trim())) {
            throw new BusinessException(400, "服务名称已存在: " + server.getName());
        }
        existing.setName(server.getName().trim());
        existing.setType(server.getType().trim().toLowerCase());
        existing.setUrl(server.getUrl().trim());
        // “打码值不回写”语义：incoming 中值为 *** 的 key 用存量真实值回填，避免编辑回显脱敏后把认证头冲掉
        existing.setHeadersJson(mergeHeadersJson(existing.getHeadersJson(), server.getHeadersJson()));
        existing.setDescription(server.getDescription());
        existing.setParallelToolCalls(Boolean.TRUE.equals(server.getParallelToolCalls()));
        existing.setForwardIdentity(Boolean.TRUE.equals(server.getForwardIdentity()));
        existing.setSchemaLoad(normalizeSchemaLoad(server.getSchemaLoad()));
        McpServer saved = repository.save(existing);
        log.info("外部 MCP 服务已更新: id={}, name={}", id, saved.getName());
        return saved;
    }

    @Override
    @Transactional
    public void delete(String id) {
        if (!repository.existsById(id)) {
            throw new BusinessException(404, "服务不存在");
        }
        repository.deleteById(id);
        log.info("外部 MCP 服务已删除: id={}", id);
    }

    @Override
    @Transactional
    public McpServer toggle(String id) {
        McpServer server = repository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "服务不存在"));
        server.setEnabled(!server.getEnabled());
        McpServer saved = repository.save(server);
        log.info("外部 MCP 服务状态切换: id={}, enabled={}", id, saved.getEnabled());
        return saved;
    }

    @Override
    @Transactional(readOnly = true)
    public McpServer getById(String id) {
        return repository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "服务不存在"));
    }

    @Override
    @Transactional(readOnly = true)
    public List<McpServer> listEnabled() {
        return repository.findByEnabledTrue();
    }

    /** 归一化 schema 加载策略：仅接受 eager/lazy，其余（含 null）回退 eager */
    private String normalizeSchemaLoad(String value) {
        return "lazy".equalsIgnoreCase(value == null ? "" : value.trim()) ? "lazy" : "eager";
    }

    /** 校验 name/type/url/headersJson 合法性 */
    private void validate(McpServer server) {
        if (server.getName() == null || server.getName().isBlank()) {
            throw new BusinessException(400, "服务名称不能为空");
        }
        if (!NAME_PATTERN.matcher(server.getName().trim()).matches()) {
            throw new BusinessException(400, "服务名称仅允许中文、字母、数字、下划线、中划线");
        }
        if ("ontomind-kb".equals(server.getName().trim())) {
            throw new BusinessException(400, "服务名 ontomind-kb 为内置保留名称，请更换");
        }
        if (server.getType() == null || server.getType().isBlank()) {
            throw new BusinessException(400, "服务类型不能为空");
        }
        String type = server.getType().trim().toLowerCase();
        if (!"http".equals(type) && !"sse".equals(type)) {
            throw new BusinessException(400, "服务类型仅支持 http 或 sse");
        }
        if (server.getUrl() == null || server.getUrl().isBlank()) {
            throw new BusinessException(400, "服务地址不能为空");
        }
        String url = server.getUrl().trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new BusinessException(400, "服务地址仅支持 http/https 协议");
        }
        if (server.getHeadersJson() != null && !server.getHeadersJson().isBlank()) {
            try {
                JsonNode node = MAPPER.readTree(server.getHeadersJson());
                if (!node.isObject()) {
                    throw new BusinessException(400, "认证头必须是 JSON 对象");
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                throw new BusinessException(400, "认证头不是合法 JSON");
            }
        }
    }

    /** incoming 中值为 *** 的认证头回填存量真实值；其余按 incoming 落库（删除的 key 自然被移除）。解析失败原样返回 incoming。 */
    private String mergeHeadersJson(String existingJson, String incomingJson) {
        if (incomingJson == null || incomingJson.isBlank()) {
            return incomingJson;
        }
        if (existingJson == null || existingJson.isBlank()) {
            return incomingJson;
        }
        try {
            ObjectNode existing = (ObjectNode) MAPPER.readTree(existingJson);
            ObjectNode incoming = (ObjectNode) MAPPER.readTree(incomingJson);
            incoming.fieldNames().forEachRemaining(k -> {
                if ("***".equals(incoming.get(k).asText(""))) {
                    JsonNode existingVal = existing.get(k);
                    if (existingVal != null) {
                        incoming.set(k, existingVal);
                    }
                }
            });
            return incoming.toString();
        } catch (Exception e) {
            return incomingJson;
        }
    }

    /** 将 headersJson 的值打码为 ***，保留 key 名（列表展示用） */
    private void maskHeadersJson(McpServer server) {
        if (server.getHeadersJson() == null || server.getHeadersJson().isBlank()) {
            return;
        }
        try {
            ObjectNode node = (ObjectNode) MAPPER.readTree(server.getHeadersJson());
            node.fieldNames().forEachRemaining(f -> node.put(f, "***"));
            server.setHeadersJson(node.toString());
        } catch (Exception e) {
            // 非法 JSON 直接置空，避免序列化失败
            server.setHeadersJson(null);
        }
    }
}
