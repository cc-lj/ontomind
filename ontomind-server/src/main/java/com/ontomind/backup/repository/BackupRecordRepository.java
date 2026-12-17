package com.ontomind.backup.repository;

import com.ontomind.backup.model.BackupRecord;
import com.ontomind.backup.model.BackupRecord.BackupStatus;
import com.ontomind.backup.model.BackupRecord.BackupType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface BackupRecordRepository extends JpaRepository<BackupRecord, String> {

    Page<BackupRecord> findByOrderByStartTimeDesc(Pageable pageable);

    Page<BackupRecord> findByTypeOrderByStartTimeDesc(BackupType type, Pageable pageable);

    Page<BackupRecord> findByStatusOrderByStartTimeDesc(BackupStatus status, Pageable pageable);

    List<BackupRecord> findByStatusAndStartTimeBefore(BackupStatus status, LocalDateTime time);

    @Query("SELECT b FROM BackupRecord b WHERE b.startTime >= :start AND b.startTime <= :end ORDER BY b.startTime DESC")
    List<BackupRecord> findByStartTimeBetween(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Query("SELECT SUM(b.fileSize) FROM BackupRecord b WHERE b.status = 'SUCCESS'")
    Long getTotalBackupSize();

    long countByStatus(BackupStatus status);

    /**
     * 查找仍指向本地文件的备份记录（storage_type 为 NULL 或 LOCAL，且 file_path 非空）。
     * 用于本地 zip -> MinIO 存量迁移。存量行 storage_type 在 ALTER 后为 NULL，需一并覆盖。
     */
    @Query("SELECT b FROM BackupRecord b WHERE b.filePath IS NOT NULL "
            + "AND (b.storageType IS NULL OR b.storageType <> 'MINIO')")
    List<BackupRecord> findLocalBackupRecords();
}