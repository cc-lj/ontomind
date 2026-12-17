package com.ontomind.mcp.repository;

import com.ontomind.mcp.model.McpApiKey;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * MCP API Key 数据访问
 */
@Repository
public interface McpApiKeyRepository extends JpaRepository<McpApiKey, String> {

    /**
     * 查询所有启用的 Key
     */
    List<McpApiKey> findByEnabledTrue();

    /**
     * 按哈希查找启用的 Key（SHA-256 匹配，O(1) 查询）
     */
    Optional<McpApiKey> findByEnabledTrueAndKeyHash(String keyHash);
}
