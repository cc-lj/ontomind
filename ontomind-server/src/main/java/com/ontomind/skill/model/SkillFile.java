package com.ontomind.skill.model;

import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * Skill 附属文件实体
 * 每个 Skill 可包含多个文件（SKILL.md / config.py / utils.txt 等）
 */
@Entity
@Table(name = "tm_skill_file")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class SkillFile {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    /** 关联的 Skill ID */
    @Column(name = "skill_id", length = 36, nullable = false)
    private String skillId;

    /** 文件名 */
    @Column(name = "file_name", length = 500, nullable = false)
    private String fileName;

    /** 文件类型（从扩展名推断，如 md / py / txt / json / yaml） */
    @Column(name = "file_type", length = 50)
    private String fileType;

    /** 文件正文 */
    @Column(columnDefinition = "LONGTEXT")
    private String content;

    /** 是否为二进制文件（二进制内容以 Base64 编码存储在 content 中） */
    @Column(name = "is_binary", columnDefinition = "boolean not null default false")
    @Builder.Default
    private boolean binary = false;

    /** 创建时间 */
    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    /** 更新时间 */
    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
