package com.ontomind.knowledgebase.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "tm_knowledge_base")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeBase {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "tenant_id", nullable = false)
    private String tenantId;

    @Column(nullable = false, length = 100)
    private String name;

    @Column
    private String description;

    @Column(nullable = false, length = 10)
    @Enumerated(EnumType.STRING)
    private Category category;

    @Column(nullable = false, length = 20)
    @Enumerated(EnumType.STRING)
    private BackendType backend;

    @Convert(converter = com.ontomind.common.security.EncryptedAttributeConverter.class)
    @Column(name = "config_json", columnDefinition = "TEXT", nullable = false)
    private String configJson;

    /** 是否已配置凭据（不落库，仅用于 API 回显：提示前端“留空则不修改”，避免明文回传） */
    @Transient
    private boolean hasCredentials;

    @Column(length = 20)
    @Enumerated(EnumType.STRING)
    private ConnectionStatus status;

    @Column(name = "last_connected_at")
    private LocalDateTime lastConnectedAt;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
        if (status == null) status = ConnectionStatus.disconnected;
        if (tenantId == null) tenantId = "default";
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public enum Category {
        rag, graph
    }

    public enum BackendType {
        pinecone, weaviate, qdrant, milvus, pgvector,
        neo4j, falkordb, apache_age, hugegraph
    }

    public enum ConnectionStatus {
        connected, disconnected, error
    }
}
