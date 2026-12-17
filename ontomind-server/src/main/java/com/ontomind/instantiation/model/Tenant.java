package com.ontomind.instantiation.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "tm_tenant")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Tenant {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(nullable = false, length = 100, unique = true)
    private String name;

    @Column(length = 500)
    private String description;

    /** 资源侧归属组织（IAM，V143 加入） */
    @Column(name = "organization_id", length = 36)
    private String organizationId;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** 租户下所有实例占用磁盘空间（字节，非持久化，列表查询时由服务层累加各实例估算填充）。 */
    @Transient
    private Long storageSizeBytes;

    /** 租户 TDB2 数据集目录实际磁盘占用（字节，含本体 schema/溯源图，非持久化，供前端 tooltip 对照）。 */
    @Transient
    private Long directorySizeBytes;

    /** 租户下实例数量（非持久化，供前端 tooltip 展示）。 */
    @Transient
    private Long instanceCount;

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
