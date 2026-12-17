package com.ontomind.ontology.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * 本体链接类型
 */
@Data
@Entity
@Table(name = "tm_link_type")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LinkType {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "ontology_id", nullable = false)
    private String ontologyId;

    @Column(nullable = false, length = 500)
    private String iri;

    @Column(nullable = false, length = 200)
    private String label;

    @Column(name = "source_type", length = 500)
    private String sourceType;

    @Column(name = "target_type", length = 500)
    private String targetType;

    @Column(columnDefinition = "TEXT")
    private String description;

    /**
     * owl:propertyChainAxiom 属性链（逗号分隔的 IRI 列表，如 ":hasParent,:hasParent"）。
     * 用于保存派生对象属性的属性链公理，避免从 JSON 重建 TTL 时丢失一般 OWL 属性链逻辑。
     * 空串/null 表示该对象属性无属性链。
     */
    @Column(name = "property_chain", columnDefinition = "TEXT")
    private String propertyChain;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() { createdAt = LocalDateTime.now(); }
}
