package com.ontomind.iam;

import java.util.Set;

/**
 * 关系型数据源（Doris/MySQL/PostgreSQL/StarRocks/OceanBase 等）的表/列级限制（拒绝名单 + 允许名单）。
 * <ul>
 *   <li>tables：表名集合（裸表名，如 {@code users}）；</li>
 *   <li>columns：列复合键集合（{@code 表名\u0001列名}，如 {@code users\u0001email}）。</li>
 * </ul>
 * 空集 = 无对应限制。语义与本体 {@link Decision} 的 deniedPredicates/allowedPredicates 对齐：
 * DENY 表 = 隐藏整张表，DENY 列 = 隐藏某列（表仍可见）。
 */
public record DatasourceRestrictions(
        Set<String> deniedTables, Set<String> allowedTables,
        Set<String> deniedColumns, Set<String> allowedColumns) {

    public static DatasourceRestrictions none() {
        return new DatasourceRestrictions(Set.of(), Set.of(), Set.of(), Set.of());
    }

    /** 是否无任何表/列级限制。 */
    public boolean unrestricted() {
        return (deniedTables == null || deniedTables.isEmpty())
                && (allowedTables == null || allowedTables.isEmpty())
                && (deniedColumns == null || deniedColumns.isEmpty())
                && (allowedColumns == null || allowedColumns.isEmpty());
    }
}
