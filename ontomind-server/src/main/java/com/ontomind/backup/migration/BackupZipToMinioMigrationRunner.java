package com.ontomind.backup.migration;

import com.ontomind.backup.model.BackupRecord;
import com.ontomind.backup.repository.BackupRecordRepository;
import com.ontomind.connector.service.FileUploadService;
import com.ontomind.connector.storage.MinioStorageStrategy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * 本地磁盘 -> MinIO 存量备份 zip 自动迁移器。
 *
 * <p>在应用启动阶段执行，把历史遗留的 {@code storage_type=LOCAL} 备份 zip 复制到 MinIO 的
 * {@code backup/legacy/} 前缀下，翻转数据库记录的存储后端，并把每个 zip 登记到「非结构化
 * 数据管理」的「系统备份」目录，实现「升级即自动迁移」，无需任何手工步骤。</p>
 *
 * <p>安全性与幂等性设计：</p>
 * <ul>
 *   <li>仅处理仍指向本地文件的记录（storage_type 为 NULL/LOCAL），翻转成功后即为 {@code MINIO}，不重复处理；</li>
 *   <li>本地 zip 永不删除，作为兜底备份；</li>
 *   <li>每条记录在「上传成功且大小校验一致」后才翻转，无半态；</li>
 *   <li>单条失败不影响整体，失败记录保持 LOCAL，下次启动自动续迁。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BackupZipToMinioMigrationRunner implements CommandLineRunner {

    private final BackupRecordRepository backupRecordRepository;
    private final FileUploadService fileUploadService;
    private final MinioStorageStrategy minioStorageStrategy;

    @Value("${backup.storage.auto-migrate-legacy:true}")
    private boolean autoMigrateLegacy;

    /** 历史 zip 在 MinIO 中的目标前缀 */
    private static final String LEGACY_PREFIX = "backup/legacy/";

    /** 备份条目在「非结构化数据管理」中挂载的虚拟文件夹路径 */
    private static final String BACKUP_FOLDER_PATH = "/系统备份";

    @Override
    public void run(String... args) {
        if (!autoMigrateLegacy) {
            log.info("[备份迁移] 本地->MinIO 自动迁移已禁用 (backup.storage.auto-migrate-legacy=false)");
            return;
        }
        try {
            doMigrate();
        } catch (Exception e) {
            // 迁移任何异常都不得阻断应用启动：本地 zip 仍在、记录仍为 LOCAL，下次启动自动续迁
            log.error("[备份迁移] 自动迁移执行异常（不影响应用启动，待下次重启重试）", e);
        }
    }

    private void doMigrate() {
        // 先查存量，无本地记录则直接返回，避免无谓等待 MinIO（也保证测试/空库场景秒过）
        List<BackupRecord> localRecords = backupRecordRepository.findLocalBackupRecords();
        if (localRecords.isEmpty()) {
            log.info("[备份迁移] 无 LOCAL 存量备份，无需迁移");
            return;
        }

        // 有备份待迁移时才需要 MinIO；就绪检查带短暂重试，规避启动时序问题
        if (!waitForMinioReady(60_000)) {
            log.warn("[备份迁移] MinIO 暂不可用，跳过本次自动迁移；待 MinIO 就绪后重启将自动续迁（幂等）");
            return;
        }

        log.info("[备份迁移] 开始将 {} 个 LOCAL 备份 zip 迁移到 MinIO ...", localRecords.size());
        int migrated = 0;
        int failed = 0;
        int skipped = 0;

        for (BackupRecord record : localRecords) {
            try {
                if (record.getFilePath() == null || record.getFilePath().isBlank()) {
                    skipped++;
                    continue;
                }
                Path zipPath = Paths.get(record.getFilePath());
                if (!Files.exists(zipPath)) {
                    log.warn("[备份迁移] 本地 zip 缺失，跳过: {} (id={})", zipPath, record.getId());
                    skipped++;
                    continue;
                }

                long size = Files.size(zipPath);
                String fileName = resolveFileName(record, zipPath);
                String targetKey = LEGACY_PREFIX + fileName;

                // 幂等优化：MinIO 已存在且大小一致，直接翻转，不重复上传
                if (minioStorageStrategy.fileExists(targetKey)
                        && minioStorageStrategy.getFileSize(targetKey) == size) {
                    flipToMinio(record, targetKey);
                    migrated++;
                    continue;
                }

                try (InputStream in = Files.newInputStream(zipPath)) {
                    minioStorageStrategy.uploadFromStream(targetKey, in, size, "application/zip");
                }

                // 上传后校验大小，确保数据完整
                if (minioStorageStrategy.getFileSize(targetKey) != size) {
                    log.error("[备份迁移] 迁移后大小不一致，保持 LOCAL: {} (期望 {} 实际 {})",
                            targetKey, size, minioStorageStrategy.getFileSize(targetKey));
                    failed++;
                    continue;
                }

                flipToMinio(record, targetKey);
                registerBackupFile(fileName, size, targetKey);
                migrated++;
            } catch (Exception e) {
                log.error("[备份迁移] 迁移失败，保持 LOCAL 以便下次重试: {} (id={}) - {}",
                        record.getFilePath(), record.getId(), e.getMessage());
                failed++;
            }
        }

        log.info("[备份迁移] 备份 zip 迁移完成: 成功 {} 个，失败 {} 个，跳过 {} 个", migrated, failed, skipped);
    }

    /**
     * 翻转记录存储后端为 MINIO，保留 file_path 作为本地兜底。
     */
    private void flipToMinio(BackupRecord record, String targetKey) {
        record.setStorageType(BackupRecord.StorageType.MINIO);
        record.setStoragePath(targetKey);
        backupRecordRepository.save(record);
    }

    /**
     * 把已迁移的 zip 登记到「非结构化数据管理」的「系统备份」目录（幂等）。
     */
    private void registerBackupFile(String fileName, long size, String targetKey) {
        try {
            fileUploadService.registerFile(fileName, "ZIP", size, "MINIO", targetKey, BACKUP_FOLDER_PATH);
        } catch (Exception e) {
            log.warn("[备份迁移] 备份 zip 登记失败（不影响迁移主体）: {} - {}", targetKey, e.getMessage());
        }
    }

    private String resolveFileName(BackupRecord record, Path zipPath) {
        if (record.getFileName() != null && !record.getFileName().isBlank()) {
            return record.getFileName();
        }
        Path name = zipPath.getFileName();
        return name != null ? name.toString() : "backup_legacy.zip";
    }

    private boolean waitForMinioReady(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (minioStorageStrategy.isAvailable()) {
                    return true;
                }
            } catch (Exception e) {
                log.debug("[备份迁移] MinIO 可用性探测失败: {}", e.getMessage());
            }
            try {
                Thread.sleep(3000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }
}
