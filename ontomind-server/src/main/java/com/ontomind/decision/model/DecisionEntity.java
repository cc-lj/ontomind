package com.ontomind.decision.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * 决策涉及的 PROV-O 实体（Entity / Activity / Agent / 三元组 / 答案 / 规则等）。
 */
@Entity
@Table(name = "tm_decision_entity")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DecisionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "decision_id", nullable = false, length = 36)
    private String decisionId;

    /** PROV-O 实体 IRI */
    @Column(name = "prov_entity_uri", length = 500)
    private String provEntityUri;

    /** 实体类型：完整 class IRI（如 http://…/Person）或短分类（CLASS/INSTANCE/TRIPLE/ANSWER/RULE/ACTIVITY/AGENT） */
    @Column(name = "entity_type", length = 500)
    private String entityType;

    @Column(length = 500)
    private String label;

    @Column(length = 500)
    private String iri;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
