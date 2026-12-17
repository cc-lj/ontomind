package com.ontomind.gitconfig.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * Notebook AI 全局 Git 连接配置实体
 * 每用户一个 GitLab 仓库，token AES-128-CBC 加密存储（不存明文）
 */
@Entity
@Table(name = "tm_git_connection")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class GitConnection {

    @Id
    @Column(length = 50)
    private String username;

    @Column(name = "gitlab_base_url", nullable = false, length = 500)
    private String gitlabBaseUrl;

    @Column(name = "project_id", nullable = false, length = 100)
    private String projectId;

    @Column(name = "project_path", length = 500)
    private String projectPath;

    @Column(name = "repo_url", nullable = false, length = 500)
    private String repoUrl;

    @Column(nullable = false, length = 100)
    @Builder.Default
    private String branch = "main";

    @JsonIgnore
    @Column(name = "token_encrypted", columnDefinition = "TEXT")
    private String tokenEncrypted;

    /** 掩码后的 token（仅用于返回前端回显，不落库），如 glpat-****h8k */
    @Transient
    private String tokenMasked;

    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
