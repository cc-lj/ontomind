package com.ontomind.iam.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * 角色授权到作用域（RBAC + ReBAC 作用域继承，Azure 式）。
 * 三元组：(主体, 角色, 作用域, effect)。
 */
@Data
@Entity
@Table(name = "iam_role_assignment",
       uniqueConstraints = @UniqueConstraint(name = "uq_iam_role_assignment",
               columnNames = {"subject_type", "subject_id", "role_id", "scope_type", "scope_id"}))
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IamRoleAssignment {

    public static final String SUBJECT_USER = "USER";
    public static final String SUBJECT_GROUP = "GROUP";
    public static final String SUBJECT_ORGANIZATION = "ORGANIZATION";
    public static final String SUBJECT_SERVICE = "SERVICE";

    public static final String SCOPE_ORGANIZATION = "ORGANIZATION";
    public static final String SCOPE_TENANT = "TENANT";
    public static final String SCOPE_INSTANCE = "INSTANCE";
    public static final String SCOPE_DATASOURCE = "DATASOURCE";
    public static final String SCOPE_MCP_SERVER = "MCP_SERVER";

    public static final String EFFECT_ALLOW = "ALLOW";
    public static final String EFFECT_DENY = "DENY";

    @Id
    private String id;

    /** USER / GROUP / ORGANIZATION / SERVICE */
    @Column(name = "subject_type", nullable = false, length = 20)
    private String subjectType;

    /** 归一化 id：USER/SERVICE→iam_identity.id，GROUP→iam_group.id，ORGANIZATION→iam_organization.id */
    @Column(name = "subject_id", nullable = false, length = 36)
    private String subjectId;

    @Column(name = "role_id", nullable = false, length = 36)
    private String roleId;

    /** ORGANIZATION / TENANT / INSTANCE */
    @Column(name = "scope_type", nullable = false, length = 20)
    private String scopeType;

    /** ORGANIZATION→iam_organization.id；TENANT→tm_tenant.id；INSTANCE→graphUri */
    @Column(name = "scope_id", nullable = false, length = 500)
    private String scopeId;

    /** ALLOW / DENY */
    @Column(nullable = false, length = 10)
    private String effect;

    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    /** 展示用：主体名称（USER/SERVICE→identity.displayName，GROUP→group.name，ORGANIZATION→organization.name），不回写库。 */
    @Transient
    private String subjectName;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
