package com.ontomind.sop.model;

import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * 业务流程 SOP 实体
 * 存储业务可读的 WHEN/THEN 格式流程描述
 */
@Entity
@Table(name = "tm_sop")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class Sop {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    /** 所属本体实例名（如「租户名 / 实例名」） */
    @Column(name = "ontology_id", length = 36)
    private String ontologyId;

    /** SOP 名称 */
    @Column(nullable = false, length = 200)
    private String name;

    /** 描述 */
    @Column(columnDefinition = "TEXT")
    private String description;

    /** 业务需求描述（用户在"业务需求"页签输入的内容） */
    @Column(columnDefinition = "TEXT")
    private String requirement;

    /** SOP Markdown 正文（WHEN/THEN 格式） */
    @Column(name = "markdown_content", columnDefinition = "LONGTEXT")
    private String markdownContent;

    /** 关联的 Skill ID（生成 SKILL.md 后关联） */
    @Column(name = "skill_id", length = 36)
    private String skillId;

    /** 状态 */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private SopStatus status = SopStatus.DRAFT;

    /** 创建时间 */
    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    /** 更新时间 */
    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /**
     * SOP 状态枚举
     */
    public enum SopStatus {
        DRAFT,      // 草稿
        ACTIVE,     // 活跃
        DEPRECATED  // 已弃用
    }
}
