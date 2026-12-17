package com.ontomind.agenttoken.model;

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
 * 本体智能体对外服务 API Token 实体
 * 每个账号自管理，存储 SHA-256 哈希，不存明文（加密副本用于复制展示）
 */
@Entity
@Table(name = "tm_agent_api_token")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class AgentApiToken {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 100)
    private String name;

    @JsonIgnore
    @Column(name = "key_hash", nullable = false, length = 128)
    private String keyHash;

    @Column(name = "key_prefix", nullable = false, length = 20)
    private String keyPrefix;

    @JsonIgnore
    @Column(name = "encrypted_key", columnDefinition = "TEXT")
    private String encryptedKey;

    @Column(nullable = false)
    @Builder.Default
    private Boolean enabled = true;

    /**
     * Token 作用域：AGENT = 本体智能体对外服务，NOTEBOOK = notebook chat/git 对外服务
     */
    @Column(nullable = false, length = 20)
    @Builder.Default
    private String scope = "AGENT";

    @Column(name = "last_used_at")
    private LocalDateTime lastUsedAt;

    @Column(nullable = false, length = 50)
    private String username;

    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
