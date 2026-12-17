package com.ontomind.skill.model;

import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * Skill 文件版本快照实体
 * 每次修改文件内容时自动创建一条版本记录
 */
@Entity
@Table(name = "tm_skill_file_version")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class SkillFileVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    /** 关联的 Skill 文件 ID */
    @Column(name = "skill_file_id", length = 36, nullable = false)
    private String skillFileId;

    /** 关联的 Skill 版本 ID（与 tm_skill_version 对齐，便于按版本还原文件列表） */
    @Column(name = "skill_version_id", length = 36)
    private String skillVersionId;

    /** 版本号 */
    @Column(name = "version_number", nullable = false)
    private Integer versionNumber;

    /** 文件内容快照（保存时的完整内容） */
    @Column(name = "content_snapshot", columnDefinition = "LONGTEXT", nullable = false)
    private String contentSnapshot;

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
