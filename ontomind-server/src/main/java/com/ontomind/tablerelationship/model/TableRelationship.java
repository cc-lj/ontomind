package com.ontomind.tablerelationship.model;

import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import com.ontomind.tablerelationship.model.enums.JoinType;
import com.ontomind.tablerelationship.model.enums.RelationshipType;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 表关系 — 两张表之间的关联定义（兼容 OSSIE Relationship schema）
 */
@Data
@Entity
@Table(name = "tm_table_relationship")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TableRelationship {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    @Column(name = "domain_id", nullable = false, length = 36)
    private String domainId;

    @Column(name = "version_id", length = 36)
    private String versionId;

    @Column(name = "source_table_id", nullable = false, length = 36)
    private String sourceTableId;

    @Column(name = "target_table_id", nullable = false, length = 36)
    private String targetTableId;

    /** JSON array of column names, e.g. ["customer_id"] */
    @Column(name = "source_columns", nullable = false, columnDefinition = "TEXT")
    private String sourceColumns;

    /** JSON array of column names, e.g. ["customer_id"] */
    @Column(name = "target_columns", nullable = false, columnDefinition = "TEXT")
    private String targetColumns;

    @Enumerated(EnumType.STRING)
    @Column(name = "relationship_type", nullable = false, length = 20)
    @Builder.Default
    private RelationshipType relationshipType = RelationshipType.ONE_TO_MANY;

    @Enumerated(EnumType.STRING)
    @Column(name = "join_type", nullable = false, length = 20)
    @Builder.Default
    private JoinType joinType = JoinType.INNER_JOIN;

    @Column(name = "join_condition", columnDefinition = "TEXT")
    private String joinCondition;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(nullable = false)
    @Builder.Default
    private Double confidence = 0.0;

    @Enumerated(EnumType.STRING)
    @Column(name = "discovery_method", nullable = false, length = 20)
    @Builder.Default
    private DiscoveryMethod discoveryMethod = DiscoveryMethod.MANUAL;

    @Column(name = "semantic_label", length = 255)
    private String semanticLabel;

    /** Extended metadata JSON (business rules, custom properties) */
    @Column(name = "metadata_json", columnDefinition = "TEXT")
    private String metadataJson;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
