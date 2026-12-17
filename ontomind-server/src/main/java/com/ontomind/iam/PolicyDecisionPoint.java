package com.ontomind.iam;

import java.util.Set;

/**
 * 策略决策点（PDP）。
 */
public interface PolicyDecisionPoint {

    Decision decide(Subject subject, Action action, Resource resource);

    /**
     * 解析主体在指定租户下可读的命名图（graphUri 集合）。
     * <p>返回 {@code null} = 租户级/组织级全量授权（无需图限制）；空集 = 无任何授权；否则为实例级授权图的交集。</p>
     */
    Set<String> resolveReadableGraphs(Subject subject, String tenantId);

    /**
     * graphUri → 租户 id（未映射返回空串）。用于判定某 graphUri 是否为已注册的实例图
     * （决定单实例查询鉴权是走实例级祖先链还是回退租户级）。
     */
    String resolveGraphTenant(String graphUri);

    /**
     * 解析租户下全部实例命名图（graphUri 集合），供数据集级查询在无实例级图限制（null）时枚举受限图。
     */
    Set<String> resolveAllTenantGraphs(String tenantId);

    /**
     * 解析主体对关系型数据源（datasourceId）的表/列级限制（拒绝名单 + 允许名单）。
     * <p>资源祖先链 datasource → tenant → organization，策略按 assignment 作用域命中，
     * 与 {@link #decide} 同口径；仅收集 {@code resource_type=DATASOURCE} 的策略。</p>
     */
    DatasourceRestrictions resolveDatasourceRestrictions(Subject subject, String datasourceId);

    /**
     * 解析主体对「外部 MCP 服务」的服务/工具级限制（拒绝名单 + 允许名单）。
     * <p>外部 MCP 服务是全局资源（无租户/组织归属），故按主体的全部有效角色收集
     * {@code resource_type=EXTERNAL_MCP} 的策略，不再按资源祖先链过滤。</p>
     */
    McpServerRestrictions resolveMcpServerRestrictions(Subject subject);
}
