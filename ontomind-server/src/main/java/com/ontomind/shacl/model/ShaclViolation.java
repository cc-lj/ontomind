package com.ontomind.shacl.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * SHACL 违规记录实体（档0：仅报告/标记，不自动改数据）。
 * 供违规看板逐条查看（focusNode / resultPath / message / severity）。
 */
@Data
@Entity
@Table(name = "tm_shacl_violation")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ShaclViolation {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "ontology_id", length = 100)
    private String ontologyId;

    @Column(name = "graph_uri", length = 5000)
    private String graphUri;

    @Column(name = "focus_node", columnDefinition = "TEXT")
    private String focusNode;

    @Column(name = "result_path", columnDefinition = "TEXT")
    private String resultPath;

    @Column(columnDefinition = "TEXT")
    private String message;

    @Column(length = 16)
    private String severity;

    @Column(name = "source_shape", columnDefinition = "TEXT")
    private String sourceShape;

    @Column(name = "value", columnDefinition = "TEXT")
    private String value;

    @Column(name = "checked_at")
    private LocalDateTime checkedAt;

    @PrePersist
    protected void onCreate() {
        if (checkedAt == null) {
            checkedAt = LocalDateTime.now();
        }
    }
}
