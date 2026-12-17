package com.ontomind.iam.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * IAM 身份归一：本地账号 + 外部账号 → 归一化主体。
 * 本地账号的 id 复用 tm_user.id（V143 种子），外部账号由 IdP 适配器生成。
 */
@Data
@Entity
@Table(name = "iam_identity",
       uniqueConstraints = @UniqueConstraint(name = "uq_iam_identity_source_external", columnNames = {"source", "external_id"}))
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IamIdentity {

    @Id
    private String id;

    /** 身份来源：local / ldap / wecom / dingtalk / oidc / saml */
    @Column(nullable = false, length = 20)
    private String source;

    /** 外部体系唯一 ID（企微 userid / LDAP uid） */
    @Column(name = "external_id", length = 200)
    private String externalId;

    /** 本地账号则指向 tm_user.id */
    @Column(name = "local_user_id", length = 36)
    private String localUserId;

    @Column(name = "display_name", length = 100)
    private String displayName;

    /** 归一化属性（部门/职级等，供 ABAC） */
    @Column(name = "attributes_json", columnDefinition = "TEXT")
    private String attributesJson;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
