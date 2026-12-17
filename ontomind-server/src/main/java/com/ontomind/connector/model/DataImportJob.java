package com.ontomind.connector.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * 数据导入任务实体（Excel/CSV → 物理数据库表）
 */
@Data
@Entity
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "tm_data_import_job")
public class DataImportJob {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "tenant_id", nullable = false)
    @Builder.Default
    private String tenantId = "default";

    @Column(name = "file_upload_id", nullable = false)
    private String fileUploadId;

    @Column(name = "datasource_id", nullable = false)
    private String datasourceId;

    @Column(name = "virtual_table_id")
    private String virtualTableId;

    @Column(name = "physical_table_name", nullable = false, length = 200)
    private String physicalTableName;

    @Column(name = "sheet_name", length = 200)
    private String sheetName;

    @Column(name = "total_rows", nullable = false)
    @Builder.Default
    private Integer totalRows = 0;

    @Column(name = "imported_rows", nullable = false)
    @Builder.Default
    private Integer importedRows = 0;

    @Column(name = "batch_size", nullable = false)
    @Builder.Default
    private Integer batchSize = 1000;

    @Column(name = "progress_percent")
    @Builder.Default
    private Double progressPercent = 0.0;

    @Column(length = 20)
    @Enumerated(EnumType.STRING)
    @Builder.Default
    private ImportStatus status = ImportStatus.PENDING;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    @Column(name = "schema_json", columnDefinition = "TEXT")
    private String schemaJson;

    @Column(name = "config_json", columnDefinition = "TEXT")
    private String configJson;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
        if (tenantId == null) {
            tenantId = "default";
        }
        if (status == null) {
            status = ImportStatus.PENDING;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public enum ImportStatus {
        PENDING,
        PROCESSING,
        COMPLETED,
        FAILED,
        CANCELLED
    }
}
