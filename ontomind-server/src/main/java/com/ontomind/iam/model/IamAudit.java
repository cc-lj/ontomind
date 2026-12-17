package com.ontomind.iam.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * IAM 审计（授权变更必记，拒绝访问可选记）。
 */
@Data
@Entity
@Table(name = "iam_audit")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IamAudit {

    @Id
    private String id;

    @Column(name = "subject_id", length = 36)
    private String subjectId;

    @Column(nullable = false, length = 20)
    private String action;

    @Column(columnDefinition = "TEXT")
    private String target;

    @Column(columnDefinition = "TEXT")
    private String detail;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
