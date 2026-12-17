package com.ontomind.tablerelationship.model;

import com.ontomind.tablerelationship.model.enums.VersionTriggerType;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 领域版本快照 — 每次保存/发现/导入自动生成不可变快照
 */
@Data
@Entity
@Table(name = "tm_domain_version")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DomainVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    @Column(name = "domain_id", nullable = false, length = 36)
    private String domainId;

    @Column(name = "version_label", nullable = false, length = 100)
    private String versionLabel;

    @Column(name = "version_number", nullable = false)
    private Integer versionNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "trigger_type", nullable = false, length = 30)
    private VersionTriggerType triggerType;

    @Column(name = "change_summary", columnDefinition = "TEXT")
    private String changeSummary;

    @Column(name = "yaml_full_snapshot", columnDefinition = "TEXT")
    private String yamlFullSnapshot;

    @Column(name = "relationships_count", nullable = false)
    @Builder.Default
    private Integer relationshipsCount = 0;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "created_by", length = 100)
    private String createdBy;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
