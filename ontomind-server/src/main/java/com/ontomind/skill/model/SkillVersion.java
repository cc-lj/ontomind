package com.ontomind.skill.model;

import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * Skill 版本快照实体
 */
@Entity
@Table(name = "tm_skill_version")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class SkillVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    /** 关联的 Skill ID */
    @Column(name = "skill_id", length = 36, nullable = false)
    private String skillId;

    /** 版本号 */
    @Column(name = "version_number", nullable = false)
    private Integer versionNumber;

    /** Markdown 快照 */
    @Column(name = "markdown_snapshot", columnDefinition = "LONGTEXT", nullable = false)
    private String markdownSnapshot;

    /** 变更说明 */
    @Column(name = "change_description", columnDefinition = "TEXT")
    private String changeDescription;

    /** 变更人 */
    @Column(name = "changed_by", length = 100)
    private String changedBy;

    /** 创建时间 */
    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;
}
