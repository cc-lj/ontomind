package com.ontomind.iam;

import java.util.Set;

/**
 * 外部 MCP 服务/工具级限制（拒绝名单 + 允许名单）。
 * <ul>
 *   <li>servers：服务 ID 集合（{@code *} = 全部外部服务）；</li>
 *   <li>tools：工具复合键集合（{@code 服务ID\u0001工具名}，{@code *\u0001工具名} = 所有服务的该工具）。</li>
 * </ul>
 * 空集 = 无对应限制。
 */
public record McpServerRestrictions(
        Set<String> deniedServers, Set<String> allowedServers,
        Set<String> deniedTools, Set<String> allowedTools) {

    public static McpServerRestrictions none() {
        return new McpServerRestrictions(Set.of(), Set.of(), Set.of(), Set.of());
    }

    /** 拒绝全部外部 MCP 服务（deny-by-default：主体无任何授予 READ 的角色时不暴露任何服务）。 */
    public static McpServerRestrictions denyAll() {
        return new McpServerRestrictions(Set.of("*"), Set.of(), Set.of(), Set.of());
    }

    public boolean unrestricted() {
        return (deniedServers == null || deniedServers.isEmpty())
                && (allowedServers == null || allowedServers.isEmpty())
                && (deniedTools == null || deniedTools.isEmpty())
                && (allowedTools == null || allowedTools.isEmpty());
    }
}
