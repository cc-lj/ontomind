package com.ontomind.mcp.service;

import java.util.Map;

/**
 * 服务端最小 MCP 客户端（JSON-RPC 2.0）
 * 用于管理页「连接测试 / 查看工具」，走服务端代理，避免 CORS 与认证头泄露
 */
public interface McpClientService {

    /** 连接测试（initialize 握手） */
    Map<String, Object> test(String serverId);

    /** 查看工具列表（initialize + tools/list） */
    Map<String, Object> listTools(String serverId);

    /** 查看工具列表（网关变体）：forwardedIdentity 仅在服务开启 forwardIdentity 时附带到上游请求头 */
    Map<String, Object> listTools(String serverId, Map<String, String> forwardedIdentity);

    /** 调用 MCP 工具（tools/call，双协议协商） */
    Map<String, Object> callTool(String serverId, String toolName, Map<String, Object> arguments);

    /** 调用 MCP 工具（网关变体）：forwardedIdentity 仅在服务开启 forwardIdentity 时附带到上游请求头 */
    Map<String, Object> callTool(String serverId, String toolName, Map<String, Object> arguments,
                                 Map<String, String> forwardedIdentity);

    /**
     * 通用探测：工具清单 + 对「域工具」（描述含 discover/empty object 的渐进式暴露工具）
     * 各调一次空对象，收集其子工具/schema 返回。
     * 供 agent 拉取并注入提示词，作为外部数据源（如 Doris-MCP）的领域 schema 上下文。
     */
    Map<String, Object> probe(String serverId);

    /** 通用探测（网关变体）：forwardedIdentity 仅在服务开启 forwardIdentity 时附带到上游请求头 */
    Map<String, Object> probe(String serverId, Map<String, String> forwardedIdentity);
}
