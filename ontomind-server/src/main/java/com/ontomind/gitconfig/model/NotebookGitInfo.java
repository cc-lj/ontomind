package com.ontomind.gitconfig.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * notebook 工程的 Git 同步信息实体（push 后由 notebook 扩展回写）
 */
@Entity
@Table(name = "tm_notebook_git_info")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NotebookGitInfo {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 50)
    private String username;

    @Column(name = "notebook_id", nullable = false, length = 255)
    private String notebookId;

    @Column(name = "project_folder", nullable = false, length = 200)
    private String projectFolder;

    @Column(nullable = false, length = 100)
    private String branch;

    @Column(name = "last_commit_hash", length = 64)
    private String lastCommitHash;

    @Column(name = "last_commit_message", length = 500)
    private String lastCommitMessage;

    @Column(name = "last_commit_time")
    private LocalDateTime lastCommitTime;

    @Column(name = "last_push_time")
    private LocalDateTime lastPushTime;
}
