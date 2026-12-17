package com.ontomind.shacl.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * SHACL 形状实体。
 * 实例级（B 点）按 graph_uri（本体实例命名图）维度一套形状合同；模式级（A 点）挂 ontology_id。
 * 形状仅允许原生约束组件（datatype/class/minCount/maxCount/in/pattern/closed），严禁 sh:sparql。
 */
@Data
@Entity
@Table(name = "tm_shacl_shape")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ShaclShape {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "graph_uri", length = 5000)
    private String graphUri;

    @Column(name = "ontology_id", length = 100)
    private String ontologyId;

    @Column(length = 200)
    private String name;

    @Column(name = "ttl_content", nullable = false, columnDefinition = "TEXT")
    private String ttlContent;

    @Column(nullable = false)
    @Builder.Default
    private Integer version = 1;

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
