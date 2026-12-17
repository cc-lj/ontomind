package com.ontomind.decision.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * 决策间因果边（CAUSED / INFLUENCED / PRECEDENT_FOR），支撑决策链与相似前例检索。
 */
@Entity
@Table(name = "tm_decision_link")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DecisionLink {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "source_decision_id", nullable = false, length = 36)
    private String sourceDecisionId;

    @Column(name = "target_decision_id", nullable = false, length = 36)
    private String targetDecisionId;

    /** 因果边类型 */
    @Column(name = "link_type", nullable = false, length = 30)
    private String linkType;

    @Column(length = 500)
    private String note;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
