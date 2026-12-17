package com.ontomind.backup.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * 备份记录实体
 * 记录每次备份的详细信息
 */
@Data
@Entity
@Table(name = "tm_backup_record")
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BackupRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    /** 备份类型：MANUAL, SCHEDULED */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private BackupType type;

    /** 备份状态：RUNNING, SUCCESS, FAILED, PARTIAL, CANCELLED */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    @Builder.Default
    private BackupStatus status = BackupStatus.RUNNING;

    /** 备份文件名 */
    private String fileName;

    /** 备份文件路径（完整路径，本地存储时有效） */
    private String filePath;

    /** 备份存储后端：LOCAL（本地磁盘）/ MINIO（对象存储） */
    @Enumerated(EnumType.STRING)
    @Column(name = "storage_type", length = 20)
    @Builder.Default
    private StorageType storageType = StorageType.LOCAL;

    /** MinIO 对象前缀（storage_type=MINIO 时有效，如 backup/{backupId}/） */
    @Column(name = "storage_path", length = 500)
    private String storagePath;

    /** 备份文件大小（字节） */
    private Long fileSize;

    /** 各组件备份状态详情（JSON 格式） */
    @Column(columnDefinition = "TEXT")
    private String componentStatus;

    /** 数据库备份是否成功（null=未包含在备份中, true=成功, false=失败） */
    private Boolean databaseSuccess;

    /** Redis 备份是否成功（null=未包含在备份中, true=成功, false=失败） */
    private Boolean redisSuccess;

    /** 文件存储备份是否成功（null=未包含在备份中, true=成功, false=失败） */
    private Boolean storageSuccess;

    /** TDB2 备份是否成功（null=未包含在备份中, true=成功, false=失败） */
    @Column(name = "tdb2_success")
    private Boolean tdb2Success;

    /** 备份耗时（毫秒） */
    private Long durationMs;

    /** 错误信息 */
    @Column(columnDefinition = "TEXT")
    private String errorMessage;

    /** 执行备份的用户ID */
    private String executedBy;

    /** 开始时间 */
    private LocalDateTime startTime;

    /** 结束时间 */
    private LocalDateTime endTime;

    @PrePersist
    protected void onCreate() {
        if (startTime == null) {
            startTime = LocalDateTime.now();
        }
    }

    public enum BackupType {
        MANUAL, SCHEDULED
    }

    public enum BackupStatus {
        RUNNING, SUCCESS, FAILED, PARTIAL, CANCELLED
    }

    public enum StorageType {
        LOCAL, MINIO
    }
}