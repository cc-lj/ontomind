package com.ontomind.gitsync.model;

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
 * Notebook Git 仓库绑定实体
 * notebook ↔ 私有 Git 仓库，token AES-128-CBC 加密存储（不存明文）
 */
@Entity
@Table(name = "tm_git_repo_binding")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class GitRepoBinding {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 50)
    private String username;

    @Column(name = "notebook_path", nullable = false, length = 500)
    private String notebookPath;

    @Column(name = "repo_url", nullable = false, length = 500)
    private String repoUrl;

    @Column(nullable = false, length = 100)
    @Builder.Default
    private String branch = "main";

    @JsonIgnore
    @Column(name = "token_encrypted", columnDefinition = "TEXT")
    private String tokenEncrypted;

    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
