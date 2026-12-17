package com.ontomind.mcp.service;

import com.ontomind.mcp.model.McpApiKey;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/**
 * MCP API Key 管理服务
 */
public interface McpApiKeyService {

    /**
     * 分页查询 API Key 列表（不返回完整 Key）
     */
    Page<McpApiKey> getApiKeys(Pageable pageable);

    /**
     * 生成新的 API Key
     * @param name 名称标识
     * @param createdBy 创建人
     * @return API Key 实体（通过 getFullKey() 获取一次性完整 Key）
     */
    CreateApiKeyResult createApiKey(String name, String createdBy);

    /**
     * 切换启用/停用状态
     */
    McpApiKey toggleApiKey(String id);

    /**
     * 删除 API Key
     */
    void deleteApiKey(String id);

    /**
     * 批量删除 API Key
     * @return 删除结果统计
     */
    java.util.Map<String, Object> batchDeleteApiKeys(java.util.List<String> ids);

    /**
     * 创建结果：包含实体和一次性完整 Key
     */
    record CreateApiKeyResult(McpApiKey apiKey, String fullKey) {}

    /**
     * 校验提供的 Key 是否有效，返回对应的实体（null = 无效）
     */
    McpApiKey validateApiKey(String providedKey);

    /**
     * 加密原始 Key（AES-128-CBC）
     */
    String encryptKey(String rawKey);

    /**
     * 解密已存储的 Key（管理员复制时用）
     * @return 解密后的原始 Key，如果未存储加密副本则返回 null
     */
    String revealApiKey(String id);
}
