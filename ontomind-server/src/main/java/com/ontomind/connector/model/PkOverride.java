package com.ontomind.connector.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * 手工主键覆盖实体：用户对某张数据源表手工指定的主键列（多列即复合键）。
 *
 * <p>主键（含复合键）默认由 JDBC 元数据自动识别，本表提供手工修正入口；
 * 读取主键时手工覆盖优先于自动识别，可清除覆盖恢复自动识别。</p>
 */
@Data
@Entity
@Table(name = "tm_pk_override")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PkOverride {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "tenant_id", nullable = false)
    private String tenantId;

    @Column(name = "datasource_id", nullable = false)
    private String datasourceId;

    /** 物理 schema 名（无 schema 的数据源归为空串 ""）。 */
    @Column(name = "schema_name", nullable = false)
    private String schemaName;

    @Column(name = "table_name", nullable = false)
    private String tableName;

    /** 手工指定的主键列列表（JSON 数组字符串，多列即复合键）。 */
    @Column(name = "pk_columns", columnDefinition = "TEXT", nullable = false)
    private String pkColumns;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
        if (tenantId == null) tenantId = "default";
        if (schemaName == null) schemaName = "";
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
