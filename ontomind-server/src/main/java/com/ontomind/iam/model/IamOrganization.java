package com.ontomind.iam.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import java.util.List;

/**
 * IAM 组织（主体侧顶级 + 资源侧归属，标准组织模型）。
 */
@Data
@Entity
@Table(name = "iam_organization")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IamOrganization {

    @Id
    private String id;

    @Column(nullable = false, length = 100, unique = true)
    private String name;

    @Column(length = 500)
    private String description;

    /** 可空：多级组织（集团→子公司） */
    @Column(name = "parent_id", length = 36)
    private String parentId;

    /** 外部来源：wecom / dingtalk / ldap / local */
    @Column(name = "external_source", length = 20)
    private String externalSource;

    /** 外部唯一标识（企微 corpid / LDAP 根） */
    @Column(name = "external_id", length = 200)
    private String externalId;

    /** 关联的组名（非持久化，列表展示用，服务层反查 iam_group.organization_id 填充） */
    @Transient
    private List<String> groupNames;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
