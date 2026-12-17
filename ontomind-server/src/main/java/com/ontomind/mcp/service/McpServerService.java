package com.ontomind.mcp.service;

import com.ontomind.mcp.model.McpServer;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;

/**
 * 外部 MCP 服务管理服务
 */
public interface McpServerService {

    /** 分页列表（headersJson 脱敏） */
    Page<McpServer> list(Pageable pageable);

    /** 创建（校验 name 唯一 + type/url/headersJson 合法） */
    McpServer create(McpServer server);

    /** 更新 */
    McpServer update(String id, McpServer server);

    /** 删除 */
    void delete(String id);

    /** 启用/停用切换 */
    McpServer toggle(String id);

    /** 按 id 查询（完整 headersJson，管理员编辑用，不脱敏） */
    McpServer getById(String id);

    /** 启用中的服务（完整 headersJson，供 agent 拉取） */
    List<McpServer> listEnabled();
}
