package com.ontomind.connector.migration;

import com.ontomind.connector.model.FileUpload;
import com.ontomind.connector.model.Folder;
import com.ontomind.connector.repository.FileUploadRepository;
import com.ontomind.connector.repository.FolderRepository;
import com.ontomind.connector.storage.MinioStorageStrategy;
import com.ontomind.connector.storage.StorageStrategy;
import com.ontomind.connector.storage.StorageStrategyFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.net.URLConnection;
import java.util.List;

/**
 * 本地磁盘 -> MinIO 存量数据自动迁移器。
 *
 * <p>在应用启动阶段执行，将历史遗留的 {@code storage_type=LOCAL} 文件复制到 MinIO 后
 * 翻转数据库记录，实现「升级即自动迁移」，无需任何手工步骤。</p>
 *
 * <p>安全性与幂等性设计：</p>
 * <ul>
 *   <li>仅处理 {@code LOCAL} 记录，翻转成功后即为 {@code MINIO}，不会重复处理；</li>
 *   <li>本地文件永不删除，作为兜底备份；</li>
 *   <li>每条记录在「复制成功且大小校验一致」后才翻转，无半态；</li>
 *   <li>单条失败不影响整体，失败记录保持 {@code LOCAL}，下次启动自动续迁。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LocalToMinioMigrationRunner implements CommandLineRunner {

    private final FileUploadRepository fileUploadRepository;
    private final FolderRepository folderRepository;
    private final StorageStrategyFactory storageStrategyFactory;
    private final MinioStorageStrategy minioStorageStrategy;

    @Value("${file.storage.auto-migrate-local:true}")
    private boolean autoMigrateLocal;

    @Override
    public void run(String... args) {
        if (!autoMigrateLocal) {
            log.info("[存储迁移] 本地->MinIO 自动迁移已禁用 (file.storage.auto-migrate-local=false)");
            return;
        }
        try {
            doMigrate();
        } catch (Exception e) {
            // 迁移任何异常都不得阻断应用启动：本地文件仍在、记录仍为 LOCAL，下次启动自动续迁
            log.error("[存储迁移] 自动迁移执行异常（不影响应用启动，待下次重启重试）", e);
        }
    }

    private void doMigrate() {
        // 先查存量，无 LOCAL 数据则直接返回，避免无谓等待 MinIO（也保证测试/空库场景秒过）
        List<FileUpload> localFiles = fileUploadRepository.findByStorageType(FileUpload.StorageType.LOCAL);
        List<Folder> localFolders = folderRepository.findByStorageType(Folder.StorageType.LOCAL);
        if (localFiles.isEmpty() && localFolders.isEmpty()) {
            log.info("[存储迁移] 无 LOCAL 存量数据，无需迁移");
            return;
        }

        // 有文件待迁移时才需要 MinIO；就绪检查带短暂重试，规避启动时序问题
        if (!localFiles.isEmpty() && !waitForMinioReady(60_000)) {
            log.warn("[存储迁移] MinIO 暂不可用，跳过本次自动迁移；待 MinIO 就绪后重启将自动续迁（幂等）");
            return;
        }

        if (!localFiles.isEmpty()) {
            StorageStrategy localStrategy = storageStrategyFactory.getStrategy(StorageStrategy.StorageType.LOCAL);
            migrateFiles(localStrategy, localFiles);
        }
        if (!localFolders.isEmpty()) {
            migrateFolders(localFolders);
        }
    }

    /**
     * 迁移文件记录：读本地 -> 写 MinIO -> 校验大小 -> 翻转 storage_type。
     */
    private void migrateFiles(StorageStrategy localStrategy, List<FileUpload> localFiles) {
        log.info("[存储迁移] 开始将 {} 个 LOCAL 文件迁移到 MinIO ...", localFiles.size());
        int migrated = 0;
        int failed = 0;
        int skipped = 0;

        for (FileUpload file : localFiles) {
            String storagePath = resolveStoragePath(file);
            if (storagePath == null) {
                log.warn("[存储迁移] 文件 {} 无有效存储路径，跳过", file.getId());
                skipped++;
                continue;
            }
            try {
                if (!localStrategy.fileExists(storagePath)) {
                    log.warn("[存储迁移] 本地文件缺失，跳过: {} (id={})", storagePath, file.getId());
                    skipped++;
                    continue;
                }

                long size = localStrategy.getFileSize(storagePath);

                // 幂等优化：MinIO 已存在且大小一致，直接翻转，不重复上传
                if (minioStorageStrategy.fileExists(storagePath)
                        && minioStorageStrategy.getFileSize(storagePath) == size) {
                    flipToMinio(file);
                    migrated++;
                    continue;
                }

                try (InputStream in = localStrategy.getFileInputStream(storagePath)) {
                    minioStorageStrategy.uploadFromStream(storagePath, in, size, guessContentType(file.getOriginalFilename()));
                }

                // 上传后校验大小，确保数据完整
                if (minioStorageStrategy.getFileSize(storagePath) != size) {
                    log.error("[存储迁移] 迁移后大小不一致，保持 LOCAL: {} (期望 {} 实际 {})",
                            storagePath, size, minioStorageStrategy.getFileSize(storagePath));
                    failed++;
                    continue;
                }

                flipToMinio(file);
                migrated++;
                if (migrated % 50 == 0) {
                    log.info("[存储迁移] 进度: 已迁移 {} / {}", migrated, localFiles.size());
                }
            } catch (Exception e) {
                log.error("[存储迁移] 迁移失败，保持 LOCAL 以便下次重试: {} (id={}) - {}",
                        storagePath, file.getId(), e.getMessage());
                failed++;
            }
        }

        log.info("[存储迁移] 文件迁移完成: 成功 {} 个，失败 {} 个，跳过 {} 个", migrated, failed, skipped);
    }

    /**
     * 文件夹无二进制内容，仅翻转 storage_type 以保持一致性。
     */
    private void migrateFolders(List<Folder> localFolders) {
        int n = 0;
        for (Folder folder : localFolders) {
            folder.setStorageType(Folder.StorageType.MINIO);
            folderRepository.save(folder);
            n++;
        }
        log.info("[存储迁移] 文件夹存储类型已翻转: {} 个 LOCAL -> MINIO", n);
    }

    private void flipToMinio(FileUpload file) {
        file.setStorageType(FileUpload.StorageType.MINIO);
        fileUploadRepository.save(file);
    }

    private boolean waitForMinioReady(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (minioStorageStrategy.isAvailable()) {
                    return true;
                }
            } catch (Exception e) {
                log.debug("[存储迁移] MinIO 可用性探测失败: {}", e.getMessage());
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

    /**
     * 解析有效存储路径：优先 storage_path，回退 file_path（等价于 SQL 的 COALESCE(NULLIF(storage_path,''), file_path)）。
     */
    private String resolveStoragePath(FileUpload file) {
        String p = file.getStoragePath();
        if (p != null && !p.isBlank()) {
            return p;
        }
        String fp = file.getFilePath();
        return (fp != null && !fp.isBlank()) ? fp : null;
    }

    private String guessContentType(String filename) {
        if (filename == null) {
            return "application/octet-stream";
        }
        String contentType = URLConnection.guessContentTypeFromName(filename);
        return contentType != null ? contentType : "application/octet-stream";
    }
}
