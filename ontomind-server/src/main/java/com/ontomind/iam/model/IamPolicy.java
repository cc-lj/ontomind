package com.ontomind.iam.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * 细粒度 ABAC 条件策略（行/列级）。
 */
@Data
@Entity
@Table(name = "iam_policy")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IamPolicy {

    public static final String RESOURCE_PREDICATE = "PREDICATE";
    public static final String RESOURCE_SUBJECT_TYPE = "SUBJECT_TYPE";
    public static final String RESOURCE_GRAPH = "GRAPH";
    public static final String RESOURCE_TOOL = "TOOL";
    /** 关系型数据源列/表级策略（scope=DATASOURCE，class_pattern=表名，resource_pattern=表名\u0001列名）。 */
    public static final String RESOURCE_DATASOURCE = "DATASOURCE";
    /** 外部 MCP 服务/工具级策略（scope=MCP_SERVER，resource_pattern=工具名，*=全部工具）。 */
    public static final String RESOURCE_EXTERNAL_MCP = "EXTERNAL_MCP";

    @Id
    private String id;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(name = "scope_type", nullable = false, length = 20)
    private String scopeType;

    /** 支持多实例库逗号合并，放宽为 TEXT。 */
    @Column(name = "scope_id", nullable = false, columnDefinition = "TEXT")
    private String scopeId;

    @Column(nullable = false, length = 10)
    private String effect;

    /** 逗号分隔的动作集合（READ,WRITE,DELETE），与 iam_role.permissions 一致。 */
    @Column(nullable = false, length = 100)
    private String action;

    @Column(name = "resource_type", nullable = false, length = 20)
    private String resourceType;

    /** 支持多谓词/类 IRI 逗号合并，放宽为 TEXT。 */
    @Column(name = "resource_pattern", nullable = false, columnDefinition = "TEXT")
    private String resourcePattern;

    /** 本体类 IRI（逗号合并，类级 deny；可空）。 */
    @Column(name = "class_pattern", columnDefinition = "TEXT")
    private String classPattern;

    @Column(name = "condition_json", columnDefinition = "TEXT")
    private String conditionJson;

    @Column(nullable = false)
    private Integer priority;

    /** 内置策略（系统种子，如默认基础权限策略）：删除时直接放行，不做角色引用拦截。 */
    @Column(name = "is_builtin", nullable = false)
    private Boolean isBuiltin;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        if (priority == null) {
            priority = 0;
        }
        if (isBuiltin == null) {
            isBuiltin = false;
        }
    }
}
