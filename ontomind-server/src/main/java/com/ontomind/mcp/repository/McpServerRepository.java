package com.ontomind.mcp.repository;

import com.ontomind.mcp.model.McpServer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 外部 MCP 服务数据访问
 */
@Repository
public interface McpServerRepository extends JpaRepository<McpServer, String> {

    /** 查询所有启用的服务（供 agent 拉取） */
    List<McpServer> findByEnabledTrue();

    /** 按名称查重 */
    boolean existsByName(String name);
}
