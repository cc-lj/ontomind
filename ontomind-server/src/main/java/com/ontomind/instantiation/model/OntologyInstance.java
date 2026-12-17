package com.ontomind.instantiation.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * 本体实例 — 租户下的一个加载目标，对应 Jena TDB2 中一个命名图。
 * 同一租户可创建多个本体实例，同一实例可被多次流水线作业增量追加。
 */
@Data
@Entity
@Table(name = "tm_ontology_instance",
       uniqueConstraints = @UniqueConstraint(name = "uq_instance_tenant_name", columnNames = {"tenant_id", "name"}))
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OntologyInstance {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "tenant_id", nullable = false, length = 36)
    private String tenantId;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(name = "graph_uri", nullable = false, length = 5000, unique = true)
    private String graphUri;

    @Column(name = "ontology_id", length = 36)
    private String ontologyId;

    /** 关联本体名称（非持久化，列表查询时由服务层反查 tm_ontology 填充，供前端直接展示） */
    @Transient
    private String ontologyName;

    /** 关联本体版本名称（非持久化，同上） */
    @Transient
    private String ontologyVersionName;

    @Column(length = 500)
    private String description;

    /** 实例命名图占用磁盘空间（字节，非持久化，列表查询时由服务层按三元组数估算填充）。 */
    @Transient
    private Long storageSizeBytes;

    /** 实例命名图三元组数（非持久化，列表查询时由服务层实时统计填充）。 */
    @Transient
    private Long tripleCount;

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
