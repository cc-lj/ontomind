package com.ontomind.iam.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import java.util.List;

/**
 * IAM 角色（RBAC）。
 */
@Data
@Entity
@Table(name = "iam_role")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IamRole {

    @Id
    private String id;

    @Column(nullable = false, length = 100, unique = true)
    private String name;

    @Column(length = 500)
    private String description;

    @Column(name = "is_builtin", nullable = false)
    private Boolean isBuiltin;

    @Column(name = "external_source", length = 20)
    private String externalSource;

    @Column(name = "external_id", length = 200)
    private String externalId;

    /** 逗号分隔的动作集合（READ,WRITE,DELETE,ADMIN...），空则回退内置角色映射 */
    @Column(length = 200)
    private String permissions;

    /** 绑定的数据策略名（非持久化，列表展示用，服务层反查 iam_role_policy 填充） */
    @Transient
    private List<String> policyNames;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        if (isBuiltin == null) {
            isBuiltin = false;
        }
    }
}
