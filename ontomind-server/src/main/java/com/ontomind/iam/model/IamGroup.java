package com.ontomind.iam.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import java.util.List;

/**
 * IAM 组/部门（主体侧，挂组织下，可嵌套）。
 */
@Data
@Entity
@Table(name = "iam_group",
       uniqueConstraints = @UniqueConstraint(name = "uq_iam_group_org_name", columnNames = {"organization_id", "name"}))
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IamGroup {

    @Id
    private String id;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(length = 500)
    private String description;

    @Column(name = "organization_id", nullable = false, length = 36)
    private String organizationId;

    @Column(name = "parent_id", length = 36)
    private String parentId;

    @Column(name = "external_source", length = 20)
    private String externalSource;

    @Column(name = "external_id", length = 200)
    private String externalId;

    /** 已配置的数据角色名（非持久化，列表展示用，服务层反查 iam_role_assignment 填充） */
    @Transient
    private List<String> roleNames;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
