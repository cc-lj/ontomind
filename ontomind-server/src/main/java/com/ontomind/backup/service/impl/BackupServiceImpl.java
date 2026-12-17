package com.ontomind.backup.service.impl;

import com.ontomind.backup.dto.BackupConfigRequest;
import com.ontomind.backup.dto.BackupStatsResponse;
import com.ontomind.backup.model.BackupConfig;
import com.ontomind.backup.model.BackupRecord;
import com.ontomind.backup.model.RestoreRecord;
import com.ontomind.backup.repository.BackupConfigRepository;
import com.ontomind.backup.repository.BackupRecordRepository;
import com.ontomind.backup.repository.RestoreRecordRepository;
import com.ontomind.backup.service.BackupService;
import com.ontomind.common.util.RedisCliCommandFactory;
import com.ontomind.connector.service.FileUploadService;
import com.ontomind.connector.storage.MinioStorageStrategy;
import com.ontomind.connector.storage.StorageException;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.tdb2compact.Tdb2CompactService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.flywaydb.core.Flyway;
import org.sqlite.SQLiteConfig;

import java.io.*;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 备份服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BackupServiceImpl implements BackupService {

    private final BackupConfigRepository configRepository;
    private final BackupRecordRepository recordRepository;
    private final RestoreRecordRepository restoreRecordRepository;
    private final MinioStorageStrategy minioStorageStrategy;
    private final FileUploadService fileUploadService;
    private final ReasoningService reasoningService;
    /** 数据库恢复后重新跑增量迁移（线上恢复不重启服务，Flyway 不会自动重跑，需手动触发补齐） */
    private final Optional<Flyway> flyway;

    /** TDB2 压缩整理（compact）服务；用 ObjectProvider 延迟解析，避免 BackupService ↔ Tdb2CompactService 相互依赖形成循环 */
    private final ObjectProvider<Tdb2CompactService> tdb2CompactServiceProvider;

    /** redis-cli 命令工厂（k8s 下经 Sentinel 解析当前主，单机直连） */
    private final RedisCliCommandFactory redisCli;

    @Value("${BACKUP_DEFAULT_DIR:/app/backups}")
    private String defaultBackupDir;

    @Value("${spring.datasource.url}")
    private String datasourceUrl;

    @Value("${spring.datasource.username}")
    private String datasourceUsername;

    @Value("${spring.datasource.password}")
    private String datasourcePassword;

    @Value("${REDIS_DATA_PATH:}")
    private String redisDataPath;

    @Value("${FILE_STORAGE_LOCAL_BASE_DIR:./storage}")
    private String storageBaseDir;

    @Value("${jena.tdb2.storage-path:./storage/tdb2}")
    private String tdb2Path;

    /** notebook 作业目录（AI 作业 / .ipynb），挂载自 notebooks_data 卷 */
    @Value("${NOTEBOOKS_PATH:}")
    private String notebooksPath;

    /** JupyterHub 状态数据，挂载自 jupyterhub_data 卷 */
    @Value("${JUPYTERHUB_PATH:}")
    private String jupyterhubPath;

    /** 备份存储后端：minio（对象存储）/ local（本地磁盘），默认 minio */
    @Value("${backup.storage.type:minio}")
    private String backupStorageType;

    /** 备份对象在 MinIO 中的前缀，默认 backup/ */
    @Value("${backup.storage.prefix:backup/}")
    private String backupPrefix;

    /** 执行备份前要求的最小可用空间（1 GB），低于此阈值拒绝执行避免雪上加霜 */
    private static final long MIN_FREE_SPACE_BYTES = 1_073_741_824L;

    private static final DateTimeFormatter TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    /** 备份条目在「非结构化数据管理」中挂载的虚拟文件夹路径 */
    private static final String BACKUP_FOLDER_PATH = "/系统备份";

    /** 防止定时备份并发执行 */
    private final AtomicBoolean backupRunning = new AtomicBoolean(false);

    /** 备份取消标志：backupId -> 是否已请求取消（异步任务在组件步骤间检查） */
    private final java.util.concurrent.ConcurrentHashMap<String, AtomicBoolean> backupCancelFlags =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public Optional<BackupConfig> getConfig() {
        return configRepository.findFirstByOrderByCreatedAtDesc();
    }

    @Override
    public boolean isBackupRunning() {
        return backupRunning.get();
    }

    @Override
    @Transactional
    public BackupConfig saveConfig(BackupConfigRequest request) {
        Optional<BackupConfig> existing = configRepository.findFirstByOrderByCreatedAtDesc();
        BackupConfig config = existing.orElseGet(BackupConfig::new);

        if (request.getScheduledEnabled() != null) {
            config.setScheduledEnabled(request.getScheduledEnabled());
        }
        if (request.getScheduleFrequency() != null) {
            config.setScheduleFrequency(BackupConfig.ScheduleFrequency.valueOf(request.getScheduleFrequency()));
        }
        if (request.getScheduleTime() != null) {
            config.setScheduleTime(request.getScheduleTime());
        }
        if (request.getScheduleDayOfWeek() != null) {
            config.setScheduleDayOfWeek(request.getScheduleDayOfWeek());
        }
        if (request.getScheduleDayOfMonth() != null) {
            config.setScheduleDayOfMonth(request.getScheduleDayOfMonth());
        }
        if (request.getScheduleTimes() != null) {
            config.setScheduleTimes(request.getScheduleTimes());
        }
        if (request.getRetentionDays() != null) {
            config.setRetentionDays(request.getRetentionDays());
        }
        if (request.getCompressEnabled() != null) {
            config.setCompressEnabled(request.getCompressEnabled());
        }
        if (request.getIncludeDatabase() != null) {
            config.setIncludeDatabase(request.getIncludeDatabase());
        }
        if (request.getIncludeRedis() != null) {
            config.setIncludeRedis(request.getIncludeRedis());
        }
        if (request.getIncludeStorage() != null) {
            config.setIncludeStorage(request.getIncludeStorage());
        }
        if (request.getIncludeTdb2() != null) {
            config.setIncludeTdb2(request.getIncludeTdb2());
        }

        return configRepository.save(config);
    }

    @Override
    @Transactional
    public String executeManualBackup(String userId) {
        // 先创建备份记录（状态为 RUNNING）
        BackupRecord record = BackupRecord.builder()
                .type(BackupRecord.BackupType.MANUAL)
                .status(BackupRecord.BackupStatus.RUNNING)
                .executedBy(userId)
                .startTime(LocalDateTime.now())
                .build();
        final BackupRecord savedRecord = recordRepository.save(record);
        final String backupId = savedRecord.getId();

        // 初始化进度
        BackupProgress progress = new BackupProgress();
        backupProgresses.put(backupId, progress);
        backupCancelFlags.put(backupId, new AtomicBoolean(false));

        // 占用「备份运行中」标志：手动备份此前未占用该标志，导致 compact 等后台任务可能在备份期间并发改写 TDB2。
        // 与定时备份共用同一把锁；任务结束（成功/失败/取消）时在 executeBackupAsync 的 finally 释放。
        backupRunning.set(true);

        // 异步执行备份
        backupExecutor.submit(() -> executeBackupAsync(backupId, savedRecord));

        return backupId;
    }

    @Override
    public boolean cancelBackup(String backupId) {
        AtomicBoolean flag = backupCancelFlags.get(backupId);
        if (flag == null) {
            // 任务不在运行（已结束或不存在），无法取消
            return false;
        }
        flag.set(true);
        log.info("已请求取消备份任务: {}", backupId);
        return true;
    }

    /** 备份是否已被请求取消 */
    private boolean isBackupCancelled(String backupId) {
        AtomicBoolean flag = backupCancelFlags.get(backupId);
        return flag != null && flag.get();
    }

    /** 检查取消标志，已取消则抛内部信号中断执行 */
    private void checkBackupCancelled(String backupId) {
        if (isBackupCancelled(backupId)) {
            throw new BackupCancelledException();
        }
    }

    /** 备份被用户取消的内部信号 */
    private static class BackupCancelledException extends RuntimeException {
        BackupCancelledException() {
            super("备份已被用户取消");
        }
    }

    /**
     * 异步执行备份（带 SSE 进度推送）
     */
    private void executeBackupAsync(String backupId, BackupRecord record) {
        long startTime = System.currentTimeMillis();
        BackupProgress progress = backupProgresses.get(backupId);

        // MinIO 存储分支：备份产物直接写对象存储，不落本地 zip
        if (isMinioBackup()) {
            executeBackupToMinio(backupId, record, progress);
            return;
        }

        Path zipPath = null;
        try {
            String backupDir = getBackupDirectory();
            String timestamp = LocalDateTime.now().format(TIMESTAMP_FORMAT);
            String backupName = "backup_" + timestamp;

            sendBackupLog(backupId, "info", "开始执行备份...");
            sendBackupProgress(backupId, 2, 0, 5);

            // 空间预检：备份目录所在文件系统剩余空间不足 1GB 时拒绝执行
            Files.createDirectories(Paths.get(backupDir));
            long freeSpace = Files.getFileStore(Paths.get(backupDir)).getUsableSpace();
            if (freeSpace < MIN_FREE_SPACE_BYTES) {
                String msg = String.format("备份目录 %s 所在文件系统可用空间不足（剩余 %.1f GB），"
                        + "需要至少 1 GB 空闲空间", backupDir, freeSpace / 1_073_741_824.0);
                log.error(msg);
                sendBackupLog(backupId, "error", msg);
                throw new IOException(msg);
            }

            BackupConfig config = getConfig().orElseGet(this::getDefaultConfig);
            int successCount = 0;
            int totalCount = 0;
            StringBuilder errorMessages = new StringBuilder();

            // 计算实际步骤数（4个组件，流式压缩无需单独压缩步骤）
            int stepIndex = 0;
            int actualSteps = 0;
            if (config.getIncludeDatabase()) actualSteps++;
            if (config.getIncludeRedis()) actualSteps++;
            if (config.getIncludeStorage()) actualSteps++;
            if (config.getIncludeTdb2()) actualSteps++;
            if (actualSteps == 0) actualSteps = 1;

            // 流式压缩：直接写入 .zip 文件，各个组件流式写入 zip entry，
            // 不再先创建临时目录再压缩（避免 2x 磁盘占用）
            String zipPathStr = backupDir + File.separator + backupName + ".zip";
            zipPath = Paths.get(zipPathStr);
            String finalPath = zipPathStr;
            try (ZipOutputStream zos = new ZipOutputStream(
                    new BufferedOutputStream(new FileOutputStream(zipPath.toFile())), StandardCharsets.UTF_8)) {

                // 备份数据库
                if (config.getIncludeDatabase()) {
                    checkBackupCancelled(backupId);
                    totalCount++;
                    record.setDatabaseSuccess(false);
                    sendBackupLog(backupId, "info", "正在备份数据库（流式）...");
                    sendBackupProgress(backupId, 5 + stepIndex * 90 / actualSteps, stepIndex, actualSteps);
                    try {
                        backupDatabaseStream(zos);
                        record.setDatabaseSuccess(true);
                        successCount++;
                        sendBackupLog(backupId, "info", "数据库备份成功");
                    } catch (Exception e) {
                        log.error("数据库备份失败", e);
                        sendBackupLog(backupId, "error", "数据库备份失败: " + e.getMessage());
                        errorMessages.append("数据库: ").append(e.getMessage()).append("; ");
                    }
                    stepIndex++;
                }

                // 备份Redis
                if (config.getIncludeRedis()) {
                    checkBackupCancelled(backupId);
                    totalCount++;
                    record.setRedisSuccess(false);
                    sendBackupLog(backupId, "info", "正在备份 Redis（流式）...");
                    sendBackupProgress(backupId, 5 + stepIndex * 90 / actualSteps, stepIndex, actualSteps);
                    try {
                        backupRedisStream(zos);
                        record.setRedisSuccess(true);
                        successCount++;
                        sendBackupLog(backupId, "info", "Redis 备份成功");
                    } catch (Exception e) {
                        log.error("Redis备份失败", e);
                        sendBackupLog(backupId, "error", "Redis 备份失败: " + e.getMessage());
                        errorMessages.append("Redis: ").append(e.getMessage()).append("; ");
                    }
                    stepIndex++;
                }

                // 备份文件存储（流式：遍历源目录直接写入 zip，不创建中间副本）
                if (config.getIncludeStorage()) {
                    checkBackupCancelled(backupId);
                    totalCount++;
                    record.setStorageSuccess(false);
                    sendBackupLog(backupId, "info", "正在备份文件存储（流式）...");
                    sendBackupProgress(backupId, 5 + stepIndex * 90 / actualSteps, stepIndex, actualSteps);
                    try {
                        backupStorageStream(backupId, zos);
                        record.setStorageSuccess(true);
                        successCount++;
                        sendBackupLog(backupId, "info", "文件存储备份成功");
                    } catch (BackupCancelledException e) {
                        throw e; // 取消信号必须穿透，不能被当成普通失败吞掉
                    } catch (Exception e) {
                        log.error("文件存储备份失败", e);
                        sendBackupLog(backupId, "error", "文件存储备份失败: " + e.getMessage());
                        errorMessages.append("文件存储: ").append(e.getMessage()).append("; ");
                    }
                    stepIndex++;
                }

                // 备份TDB2（流式：遍历源目录直接写入 zip，不创建中间副本）
                if (config.getIncludeTdb2()) {
                    checkBackupCancelled(backupId);
                    totalCount++;
                    record.setTdb2Success(false);
                    sendBackupLog(backupId, "info", "正在备份 TDB2（流式）...");
                    sendBackupProgress(backupId, 5 + stepIndex * 90 / actualSteps, stepIndex, actualSteps);
                    try {
                        backupTdb2Stream(backupId, zos);
                        record.setTdb2Success(true);
                        successCount++;
                        sendBackupLog(backupId, "info", "TDB2 备份成功");
                    } catch (BackupCancelledException e) {
                        throw e; // 取消信号必须穿透，不能被当成普通失败吞掉
                    } catch (Exception e) {
                        log.error("TDB2备份失败", e);
                        sendBackupLog(backupId, "error", "TDB2 备份失败: " + e.getMessage());
                        errorMessages.append("TDB2: ").append(e.getMessage()).append("; ");
                    }
                    stepIndex++;
                }

            } // ZipOutputStream 自动关闭

            // 设置错误信息
            if (errorMessages.length() > 0) {
                record.setErrorMessage(errorMessages.toString());
            }

            // 更新记录
            record.setFilePath(finalPath);
            record.setFileName(Paths.get(finalPath).getFileName().toString());
            record.setFileSize(getFileSize(finalPath));
            record.setEndTime(LocalDateTime.now());
            record.setDurationMs(System.currentTimeMillis() - startTime);
            record.setStatus(successCount == totalCount ? BackupRecord.BackupStatus.SUCCESS :
                    successCount > 0 ? BackupRecord.BackupStatus.PARTIAL : BackupRecord.BackupStatus.FAILED);
            recordRepository.save(record);

            sendBackupProgress(backupId, 100, actualSteps, actualSteps);
            if (record.getStatus() == BackupRecord.BackupStatus.SUCCESS) {
                sendBackupLog(backupId, "info", "备份完成！文件: " + record.getFileName() +
                        " (" + formatFileSize(record.getFileSize() != null ? record.getFileSize() : 0L) + ")");
                sendBackupDone(backupId, "success", 100);
            } else if (record.getStatus() == BackupRecord.BackupStatus.PARTIAL) {
                sendBackupLog(backupId, "warn", "备份部分成功，请检查详情");
                sendBackupDone(backupId, "partial", 100);
            } else {
                sendBackupLog(backupId, "error", "备份失败: " + (errorMessages.length() > 0 ? errorMessages.toString() : "未知错误"));
                sendBackupDone(backupId, "failed", 0);
            }

        } catch (BackupCancelledException e) {
            handleLocalBackupCancelled(backupId, record, zipPath, startTime);
        } catch (Exception e) {
            log.error("备份执行失败", e);
            record.setStatus(BackupRecord.BackupStatus.FAILED);
            record.setEndTime(LocalDateTime.now());
            record.setDurationMs(System.currentTimeMillis() - startTime);
            record.setErrorMessage(e.getMessage());
            recordRepository.save(record);
            sendBackupLog(backupId, "error", "备份失败: " + e.getMessage());
            sendBackupDone(backupId, "failed", 0);
        } finally {
            backupRunning.set(false);
            // 保留 progress 供延迟连接的 SSE 客户端回放
            if (progress != null) {
                progress.completed = true;
            }
            backupCancelFlags.remove(backupId);
        }
    }

    /** 处理本地（zip）备份被取消：删除半成品 zip，标记 CANCELLED 并推送 done */
    private void handleLocalBackupCancelled(String backupId, BackupRecord record, Path zipPath, long startTime) {
        log.info("本地备份任务被取消，清理半成品: {}", backupId);
        if (zipPath != null) {
            try {
                Files.deleteIfExists(zipPath);
            } catch (IOException e) {
                log.warn("清理已取消备份的 zip 文件失败: {}", zipPath, e);
            }
        }
        record.setStatus(BackupRecord.BackupStatus.CANCELLED);
        record.setEndTime(LocalDateTime.now());
        record.setDurationMs(System.currentTimeMillis() - startTime);
        record.setErrorMessage("备份已被用户取消");
        recordRepository.save(record);
        sendBackupLog(backupId, "warn", "备份已取消，已清理未完成的备份数据");
        sendBackupDone(backupId, "cancelled", 0);
    }

    /**
     * MinIO 存储分支的异步备份：把各组件流式打包成单个 zip 对象写入 backup/{backupId}.zip。
     * 打包复用与本地备份相同的 backupXxxStream 组件写入逻辑，先落本地临时 zip，
     * 再流式上传 MinIO，最后删除临时文件——避免下载时「边读边打包」的脆弱性。
     */
    private void executeBackupToMinio(String backupId, BackupRecord record, BackupProgress progress) {
        long startTime = System.currentTimeMillis();
        String zipKey = null;
        Path tempZip = null;
        try {
            String timestamp = LocalDateTime.now().format(TIMESTAMP_FORMAT);
            zipKey = normalizePrefix(backupPrefix) + backupId + ".zip";

            sendBackupLog(backupId, "info", "开始执行备份（打包写入 MinIO）...");
            sendBackupProgress(backupId, 2, 0, 5);

            BackupConfig config = getConfig().orElseGet(this::getDefaultConfig);
            int successCount = 0;
            int totalCount = 0;
            StringBuilder errorMessages = new StringBuilder();

            int stepIndex = 0;
            int actualSteps = 0;
            if (config.getIncludeDatabase()) actualSteps++;
            if (config.getIncludeRedis()) actualSteps++;
            if (config.getIncludeStorage()) actualSteps++;
            if (config.getIncludeTdb2()) actualSteps++;
            if (actualSteps == 0) actualSteps = 1;

            // 先打包到本地临时 zip，再上传 MinIO
            tempZip = createBackupTempZip(Boolean.TRUE.equals(config.getIncludeTdb2()));
            try (ZipOutputStream zos = new ZipOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(tempZip)), StandardCharsets.UTF_8)) {

                if (config.getIncludeDatabase()) {
                    checkBackupCancelled(backupId);
                    totalCount++;
                    record.setDatabaseSuccess(false);
                    sendBackupLog(backupId, "info", "正在备份数据库...");
                    sendBackupProgress(backupId, 5 + stepIndex * 80 / actualSteps, stepIndex, actualSteps);
                    try {
                        backupDatabaseStream(zos);
                        record.setDatabaseSuccess(true);
                        successCount++;
                        sendBackupLog(backupId, "info", "数据库备份成功");
                    } catch (Exception e) {
                        log.error("数据库备份失败", e);
                        sendBackupLog(backupId, "error", "数据库备份失败: " + e.getMessage());
                        errorMessages.append("数据库: ").append(e.getMessage()).append("; ");
                    }
                    stepIndex++;
                }

                if (config.getIncludeRedis()) {
                    checkBackupCancelled(backupId);
                    totalCount++;
                    record.setRedisSuccess(false);
                    sendBackupLog(backupId, "info", "正在备份 Redis...");
                    sendBackupProgress(backupId, 5 + stepIndex * 80 / actualSteps, stepIndex, actualSteps);
                    try {
                        backupRedisStream(zos);
                        record.setRedisSuccess(true);
                        successCount++;
                        sendBackupLog(backupId, "info", "Redis 备份成功");
                    } catch (Exception e) {
                        log.error("Redis备份失败", e);
                        sendBackupLog(backupId, "error", "Redis 备份失败: " + e.getMessage());
                        errorMessages.append("Redis: ").append(e.getMessage()).append("; ");
                    }
                    stepIndex++;
                }

                if (config.getIncludeStorage()) {
                    checkBackupCancelled(backupId);
                    totalCount++;
                    record.setStorageSuccess(false);
                    sendBackupLog(backupId, "info", "正在备份文件存储...");
                    sendBackupProgress(backupId, 5 + stepIndex * 80 / actualSteps, stepIndex, actualSteps);
                    try {
                        backupStorageStream(backupId, zos);
                        record.setStorageSuccess(true);
                        successCount++;
                        sendBackupLog(backupId, "info", "文件存储备份成功");
                    } catch (BackupCancelledException e) {
                        throw e; // 取消信号必须穿透，不能被当成普通失败吞掉
                    } catch (Exception e) {
                        log.error("文件存储备份失败", e);
                        sendBackupLog(backupId, "error", "文件存储备份失败: " + e.getMessage());
                        errorMessages.append("文件存储: ").append(e.getMessage()).append("; ");
                    }
                    stepIndex++;
                }

                if (config.getIncludeTdb2()) {
                    checkBackupCancelled(backupId);
                    totalCount++;
                    record.setTdb2Success(false);
                    sendBackupLog(backupId, "info", "正在备份 TDB2...");
                    sendBackupProgress(backupId, 5 + stepIndex * 80 / actualSteps, stepIndex, actualSteps);
                    try {
                        backupTdb2Stream(backupId, zos);
                        record.setTdb2Success(true);
                        successCount++;
                        sendBackupLog(backupId, "info", "TDB2 备份成功");
                    } catch (BackupCancelledException e) {
                        throw e; // 取消信号必须穿透，不能被当成普通失败吞掉
                    } catch (Exception e) {
                        log.error("TDB2备份失败", e);
                        sendBackupLog(backupId, "error", "TDB2 备份失败: " + e.getMessage());
                        errorMessages.append("TDB2: ").append(e.getMessage()).append("; ");
                    }
                    stepIndex++;
                }
            } // ZipOutputStream 自动关闭，zip 写完

            // 上传单个 zip 对象到 MinIO
            checkBackupCancelled(backupId);
            long zipSize = Files.size(tempZip);
            sendBackupLog(backupId, "info", "正在上传备份到 MinIO...");
            sendBackupProgress(backupId, 88, actualSteps, actualSteps);
            try (InputStream in = Files.newInputStream(tempZip)) {
                minioStorageStrategy.uploadFromStream(zipKey, in, zipSize, "application/zip");
            }

            if (errorMessages.length() > 0) {
                record.setErrorMessage(errorMessages.toString());
            }

            record.setStorageType(BackupRecord.StorageType.MINIO);
            record.setStoragePath(zipKey);
            record.setFileName("backup_" + timestamp + ".zip");
            record.setFileSize(zipSize);
            record.setEndTime(LocalDateTime.now());
            record.setDurationMs(System.currentTimeMillis() - startTime);
            record.setStatus(successCount == totalCount ? BackupRecord.BackupStatus.SUCCESS :
                    successCount > 0 ? BackupRecord.BackupStatus.PARTIAL : BackupRecord.BackupStatus.FAILED);
            recordRepository.save(record);

            // 登记到「非结构化数据管理」的「系统备份」目录
            registerBackupEntry(record, zipSize);

            sendBackupProgress(backupId, 100, actualSteps, actualSteps);
            if (record.getStatus() == BackupRecord.BackupStatus.SUCCESS) {
                sendBackupLog(backupId, "info", "备份完成！文件: " + record.getFileName() +
                        " (" + formatFileSize(zipSize) + ")");
                sendBackupDone(backupId, "success", 100);
            } else if (record.getStatus() == BackupRecord.BackupStatus.PARTIAL) {
                sendBackupLog(backupId, "warn", "备份部分成功，请检查详情");
                sendBackupDone(backupId, "partial", 100);
            } else {
                sendBackupLog(backupId, "error", "备份失败: " + (errorMessages.length() > 0 ? errorMessages.toString() : "未知错误"));
                sendBackupDone(backupId, "failed", 0);
            }
        } catch (BackupCancelledException e) {
            handleBackupCancelled(backupId, record, zipKey, startTime);
        } catch (Exception e) {
            log.error("备份执行失败（MinIO）", e);
            record.setStatus(BackupRecord.BackupStatus.FAILED);
            record.setEndTime(LocalDateTime.now());
            record.setDurationMs(System.currentTimeMillis() - startTime);
            record.setErrorMessage(e.getMessage());
            recordRepository.save(record);
            sendBackupLog(backupId, "error", "备份失败: " + e.getMessage());
            sendBackupDone(backupId, "failed", 0);
        } finally {
            backupRunning.set(false);
            // 清理本地临时 zip（无论成功/失败/取消）
            if (tempZip != null) {
                try { Files.deleteIfExists(tempZip); } catch (IOException e) { log.warn("清理临时备份 zip 失败: {}", tempZip, e); }
            }
            if (progress != null) {
                progress.completed = true;
            }
            backupCancelFlags.remove(backupId);
        }
    }

    /** 处理备份被取消：清理已写入的 MinIO 半成品对象，标记记录为 CANCELLED 并推送 done */
    private void handleBackupCancelled(String backupId, BackupRecord record, String prefix, long startTime) {
        log.info("备份任务被取消，清理半成品: {}", backupId);
        if (prefix != null) {
            try {
                deleteMinioBackup(prefix);
            } catch (Exception e) {
                log.warn("清理已取消备份的 MinIO 对象失败: {}", prefix, e);
            }
        }
        record.setStatus(BackupRecord.BackupStatus.CANCELLED);
        record.setEndTime(LocalDateTime.now());
        record.setDurationMs(System.currentTimeMillis() - startTime);
        record.setErrorMessage("备份已被用户取消");
        record.setStoragePath(null);
        record.setFileSize(0L);
        recordRepository.save(record);
        sendBackupLog(backupId, "warn", "备份已取消，已清理未完成的备份数据");
        sendBackupDone(backupId, "cancelled", 0);
    }

    /** 判断新备份是否走 MinIO 存储后端 */
    private boolean isMinioBackup() {
        return "minio".equalsIgnoreCase(backupStorageType) && minioStorageStrategy.isAvailable();
    }

    /** 规范化对象前缀，确保以 / 结尾 */
    private String normalizePrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return "backup/";
        }
        String p = prefix.strip();
        return p.endsWith("/") ? p : p + "/";
    }

    /** 额外工作区数据目录（notebook / jupyterhub）：label -> 本地路径。
     *  这些卷可选挂载，路径为空（未配置 env）时跳过，不视为错误。
     *  注意：jupyterhub 目录内含 SQLite 库，备份时不能直拷（撕裂页/漏 WAL），需走在线快照
     *  （backupJupyterhubToZip）；恢复时无此限制，直接回拷即可。 */
    private List<Map.Entry<String, String>> workspaceDataDirs() {
        List<Map.Entry<String, String>> dirs = new ArrayList<>();
        if (notebooksPath != null && !notebooksPath.isBlank()) {
            dirs.add(Map.entry("notebooks", notebooksPath));
        }
        if (jupyterhubPath != null && !jupyterhubPath.isBlank()) {
            dirs.add(Map.entry("jupyterhub", jupyterhubPath));
        }
        return dirs;
    }

    /**
     * 创建恢复用的临时目录。优先放在备份卷（defaultBackupDir）下，供 --volumes-from 的 root 临时容器访问；
     * 该卷不可写（本地开发/测试环境）时回退到系统临时目录。
     */
    private Path createRestoreTempDir(String prefix) throws IOException {
        Path base = Paths.get(defaultBackupDir);
        try {
            Files.createDirectories(base);
            if (Files.isWritable(base)) {
                return Files.createTempDirectory(base, prefix);
            }
        } catch (IOException ignored) {
            // 回退到系统临时目录
        }
        return Files.createTempDirectory(prefix);
    }

    /** jupyterhub 目录里需要「SQLite 在线一致快照」才能安全备份的库文件名 */
    private static final String JUPYTERHUB_SQLITE = "jupyterhub.sqlite";

    /** jupyterhub 目录里 root:0600 的敏感文件，服务容器无读权限，备份时显式跳过。
     *  恢复后由 JupyterHub 自行重建密钥，仅使已有会话失效，不丢业务数据。 */
    private static final Set<String> JUPYTERHUB_SKIP_FILES = Set.of("jupyterhub_cookie_secret");

    /** 对运行中的 SQLite 库做在线一致快照（VACUUM INTO），避免直拷拿到撕裂页 / 漏掉 WAL 未 checkpoint 的数据。 */
    private void sqliteOnlineBackup(Path source, Path dest) throws Exception {
        SQLiteConfig cfg = new SQLiteConfig();
        cfg.setBusyTimeout(5000);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + source.toAbsolutePath(), cfg.toProperties());
             Statement stmt = conn.createStatement()) {
            stmt.execute("VACUUM INTO '" + dest.toAbsolutePath().toString().replace("'", "''") + "'");
        }
    }

    /** 备份 jupyterhub 目录到 zip：jupyterhub.sqlite 走在线快照，其它文件直拷。 */
    private void backupJupyterhubToZip(ZipOutputStream zos) throws Exception {
        Path dir = Paths.get(jupyterhubPath);
        if (!Files.isDirectory(dir)) {
            return;
        }
        Path sqlite = dir.resolve(JUPYTERHUB_SQLITE);
        if (Files.isRegularFile(sqlite)) {
            Path snapshot = Files.createTempFile("jupyterhub_snapshot_", ".sqlite");
            Files.delete(snapshot);
            try {
                sqliteOnlineBackup(sqlite, snapshot);
                zos.putNextEntry(new ZipEntry("jupyterhub/" + JUPYTERHUB_SQLITE));
                Files.copy(snapshot, zos);
                zos.closeEntry();
            } finally {
                Files.deleteIfExists(snapshot);
            }
        }
        try (var stream = Files.walk(dir)) {
            for (Path f : stream.filter(p -> !Files.isDirectory(p)).toList()) {
                String name = f.getFileName().toString();
                if (name.equals(JUPYTERHUB_SQLITE) || name.startsWith(JUPYTERHUB_SQLITE + "-")) {
                    continue;
                }
                String relative = dir.relativize(f).toString().replace('\\', '/');
                if (JUPYTERHUB_SKIP_FILES.contains(name)) {
                    log.info("jupyterhub 跳过 root-only 敏感文件（恢复后由 JupyterHub 重建，不影响数据）: {}", relative);
                    continue;
                }
                try {
                    zos.putNextEntry(new ZipEntry("jupyterhub/" + relative));
                    Files.copy(f, zos);
                } catch (Exception e) {
                    // 单个非关键文件读失败时降级：记录告警并跳过，不拖垮整个 jupyterhub 组件。
                    log.warn("jupyterhub 单文件备份失败，跳过: {}", f, e);
                } finally {
                    try {
                        zos.closeEntry();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    /** 枚举 MinIO 桶中所有文件对象（整桶列举，仅排除 backup/ 备份前缀）。
     *  放弃按 DB 记录精确备份：精准备份会漏掉「野生对象」（Agent 直传登记失败、外部直写桶、
     *  记录已删但物理对象残留、上传成功但 DB 事务回滚等），恢复时这些对象会永久丢失。
     *  整桶列举兜底覆盖全部对象，只排除 backup/ 前缀避免「备份套娃」。
     *  列举失败直接上抛，让存储备份步骤标记失败，绝不静默跳过。 */
    private List<String> listMinioFileStorageObjectKeys() throws StorageException {
        List<Map<String, Object>> items = minioStorageStrategy.listObjects("");
        String skipPrefix = normalizePrefix(backupPrefix);
        List<String> keys = new ArrayList<>();
        for (Map<String, Object> item : items) {
            Object k = item.get("key");
            String key = k == null ? null : String.valueOf(k);
            if (key == null || key.isBlank() || key.startsWith(skipPrefix) || key.endsWith("/")) {
                continue; // 排除备份前缀 + 零字节目录占位对象（key 以 / 结尾，非真实数据）
            }
            keys.add(key);
        }
        log.info("MinIO 桶共 {} 个对象，排除备份前缀 {} 后，{} 个对象需备份", items.size(), skipPrefix, keys.size());
        return keys;
    }

    /** 把备份登记为「非结构化数据管理」中「系统备份」目录下的一个条目（登记单个 zip 对象本身） */
    private void registerBackupEntry(BackupRecord record, long size) {
        try {
            fileUploadService.registerFile(
                    record.getFileName(), "BACKUP", size, "MINIO",
                    record.getStoragePath(), BACKUP_FOLDER_PATH);
        } catch (Exception e) {
            log.warn("备份条目登记失败（不影响备份主体）: {}", record.getStoragePath(), e);
        }
    }

    /** 按文件名推断内容类型 */
    private String guessContentType(String filename) {
        if (filename == null) {
            return "application/octet-stream";
        }
        String contentType = URLConnection.guessContentTypeFromName(filename);
        return contentType != null ? contentType : "application/octet-stream";
    }

    @Override
    @Scheduled(cron = "0 * * * * ?") // 每分钟检查一次，匹配配置的备份时间点
    public void executeScheduledBackup() {
        Optional<BackupConfig> configOpt = getConfig();
        if (configOpt.isEmpty() || !configOpt.get().getScheduledEnabled()) {
            log.debug("定时备份未启用，跳过");
            return;
        }

        // 防止上一次备份未完成时重复触发
        if (!backupRunning.compareAndSet(false, true)) {
            log.debug("上一次定时备份仍在执行中，跳过本轮检查");
            return;
        }

        BackupConfig config = configOpt.get();
        LocalDateTime now = LocalDateTime.now();
        String[] timeParts = config.getScheduleTime().split(":");
        int scheduleHour = Integer.parseInt(timeParts[0]);
        int scheduleMinute = timeParts.length > 1 ? Integer.parseInt(timeParts[1]) : 0;

        boolean shouldRun = false;
        switch (config.getScheduleFrequency()) {
            case DAILY:
                shouldRun = now.getHour() == scheduleHour && now.getMinute() == scheduleMinute;
                break;
            case WEEKLY:
                shouldRun = now.getDayOfWeek().getValue() == config.getScheduleDayOfWeek()
                        && now.getHour() == scheduleHour && now.getMinute() == scheduleMinute;
                break;
            case MONTHLY:
                shouldRun = now.getDayOfMonth() == config.getScheduleDayOfMonth()
                        && now.getHour() == scheduleHour && now.getMinute() == scheduleMinute;
                break;
            case CUSTOM:
                if (config.getScheduleTimes() != null && !config.getScheduleTimes().isBlank()) {
                    String currentTime = now.format(DateTimeFormatter.ofPattern("HH:mm"));
                    String[] times = config.getScheduleTimes().split(",");
                    for (String t : times) {
                        if (t.trim().equals(currentTime)) {
                            shouldRun = true;
                            break;
                        }
                    }
                }
                break;
            default:
                break;
        }

        if (shouldRun) {
            log.info("开始执行定时备份...");
            try {
                doBackup(BackupRecord.BackupType.SCHEDULED, "SYSTEM");
            } finally {
                backupRunning.set(false);
            }
        } else {
            backupRunning.set(false);
        }
    }

    private BackupRecord doBackup(BackupRecord.BackupType type, String userId) {
        BackupRecord record = BackupRecord.builder()
                .type(type)
                .status(BackupRecord.BackupStatus.RUNNING)
                .executedBy(userId)
                .startTime(LocalDateTime.now())
                .build();
        record = recordRepository.save(record);

        // MinIO 存储分支（定时备份同步执行）
        if (isMinioBackup()) {
            return doBackupToMinio(record);
        }

        long startTime = System.currentTimeMillis();
        String backupDir = getBackupDirectory();
        String timestamp = LocalDateTime.now().format(TIMESTAMP_FORMAT);
        String backupName = "backup_" + timestamp;

        try {
            // 空间预检
            Files.createDirectories(Paths.get(backupDir));
            long freeSpace = Files.getFileStore(Paths.get(backupDir)).getUsableSpace();
            if (freeSpace < MIN_FREE_SPACE_BYTES) {
                throw new IOException(String.format(
                        "备份目录 %s 可用空间不足（剩余 %.1f GB），需要至少 1 GB",
                        backupDir, freeSpace / 1_073_741_824.0));
            }
            log.info("备份目录 {} 可用空间 {} GB", backupDir,
                    String.format("%.1f", freeSpace / 1_073_741_824.0));

            BackupConfig config = getConfig().orElseGet(this::getDefaultConfig);
            int successCount = 0;
            int totalCount = 0;
            StringBuilder errorMessages = new StringBuilder();

            // 流式压缩：直接写入 .zip，各组件流式写入 zip entry
            String zipPathStr = backupDir + File.separator + backupName + ".zip";
            Path zipPath = Paths.get(zipPathStr);
            String finalPath = zipPathStr;
            try (ZipOutputStream zos = new ZipOutputStream(
                    new BufferedOutputStream(new FileOutputStream(zipPath.toFile())), StandardCharsets.UTF_8)) {

                if (config.getIncludeDatabase()) {
                    totalCount++;
                    record.setDatabaseSuccess(false);
                    try {
                        backupDatabaseStream(zos);
                        record.setDatabaseSuccess(true);
                        successCount++;
                        log.info("数据库备份成功");
                    } catch (Exception e) {
                        log.error("数据库备份失败", e);
                        errorMessages.append("数据库: ").append(e.getMessage()).append("; ");
                    }
                }

                if (config.getIncludeRedis()) {
                    totalCount++;
                    record.setRedisSuccess(false);
                    try {
                        backupRedisStream(zos);
                        record.setRedisSuccess(true);
                        successCount++;
                        log.info("Redis备份成功");
                    } catch (Exception e) {
                        log.error("Redis备份失败", e);
                        errorMessages.append("Redis: ").append(e.getMessage()).append("; ");
                    }
                }

                if (config.getIncludeStorage()) {
                    totalCount++;
                    record.setStorageSuccess(false);
                    try {
                        backupStorageStream(record.getId(), zos);
                        record.setStorageSuccess(true);
                        successCount++;
                        log.info("文件存储备份成功");
                    } catch (Exception e) {
                        log.error("文件存储备份失败", e);
                        errorMessages.append("文件存储: ").append(e.getMessage()).append("; ");
                    }
                }

                if (config.getIncludeTdb2()) {
                    totalCount++;
                    record.setTdb2Success(false);
                    try {
                        backupTdb2Stream(record.getId(), zos);
                        record.setTdb2Success(true);
                        successCount++;
                        log.info("TDB2备份成功");
                    } catch (Exception e) {
                        log.error("TDB2备份失败", e);
                        errorMessages.append("TDB2: ").append(e.getMessage()).append("; ");
                    }
                }

            } // ZipOutputStream 自动关闭

            // 设置错误信息
            if (errorMessages.length() > 0) {
                record.setErrorMessage(errorMessages.toString());
            }

            // 更新记录
            record.setFilePath(finalPath);
            record.setFileName(Paths.get(finalPath).getFileName().toString());
            record.setFileSize(getFileSize(finalPath));
            record.setStatus(successCount == totalCount ? BackupRecord.BackupStatus.SUCCESS :
                    successCount > 0 ? BackupRecord.BackupStatus.PARTIAL : BackupRecord.BackupStatus.FAILED);

        } catch (Exception e) {
            log.error("备份执行失败", e);
            record.setStatus(BackupRecord.BackupStatus.FAILED);
            record.setErrorMessage(e.getMessage());
        }

        record.setEndTime(LocalDateTime.now());
        record.setDurationMs(System.currentTimeMillis() - startTime);
        return recordRepository.save(record);
    }

    /**
     * MinIO 存储分支的定时备份（同步执行，无 SSE 进度推送）：打包成单个 zip 对象写入 MinIO。
     */
    private BackupRecord doBackupToMinio(BackupRecord record) {
        long startTime = System.currentTimeMillis();
        String zipKey = null;
        Path tempZip = null;
        try {
            String timestamp = LocalDateTime.now().format(TIMESTAMP_FORMAT);
            zipKey = normalizePrefix(backupPrefix) + record.getId() + ".zip";

            BackupConfig config = getConfig().orElseGet(this::getDefaultConfig);
            int successCount = 0;
            int totalCount = 0;
            StringBuilder errorMessages = new StringBuilder();

            tempZip = createBackupTempZip(Boolean.TRUE.equals(config.getIncludeTdb2()));
            try (ZipOutputStream zos = new ZipOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(tempZip)), StandardCharsets.UTF_8)) {

                if (config.getIncludeDatabase()) {
                    totalCount++;
                    record.setDatabaseSuccess(false);
                    try {
                        backupDatabaseStream(zos);
                        record.setDatabaseSuccess(true);
                        successCount++;
                        log.info("数据库备份成功");
                    } catch (Exception e) {
                        log.error("数据库备份失败", e);
                        errorMessages.append("数据库: ").append(e.getMessage()).append("; ");
                    }
                }
                if (config.getIncludeRedis()) {
                    totalCount++;
                    record.setRedisSuccess(false);
                    try {
                        backupRedisStream(zos);
                        record.setRedisSuccess(true);
                        successCount++;
                        log.info("Redis备份成功");
                    } catch (Exception e) {
                        log.error("Redis备份失败", e);
                        errorMessages.append("Redis: ").append(e.getMessage()).append("; ");
                    }
                }
                if (config.getIncludeStorage()) {
                    totalCount++;
                    record.setStorageSuccess(false);
                    try {
                        backupStorageStream(record.getId(), zos);
                        record.setStorageSuccess(true);
                        successCount++;
                        log.info("文件存储备份成功");
                    } catch (Exception e) {
                        log.error("文件存储备份失败", e);
                        errorMessages.append("文件存储: ").append(e.getMessage()).append("; ");
                    }
                }
                if (config.getIncludeTdb2()) {
                    totalCount++;
                    record.setTdb2Success(false);
                    try {
                        backupTdb2Stream(record.getId(), zos);
                        record.setTdb2Success(true);
                        successCount++;
                        log.info("TDB2备份成功");
                    } catch (Exception e) {
                        log.error("TDB2备份失败", e);
                        errorMessages.append("TDB2: ").append(e.getMessage()).append("; ");
                    }
                }
            }

            long zipSize = Files.size(tempZip);
            try (InputStream in = Files.newInputStream(tempZip)) {
                minioStorageStrategy.uploadFromStream(zipKey, in, zipSize, "application/zip");
            }

            if (errorMessages.length() > 0) {
                record.setErrorMessage(errorMessages.toString());
            }

            record.setStorageType(BackupRecord.StorageType.MINIO);
            record.setStoragePath(zipKey);
            record.setFileName("backup_" + timestamp + ".zip");
            record.setFileSize(zipSize);
            record.setStatus(successCount == totalCount ? BackupRecord.BackupStatus.SUCCESS :
                    successCount > 0 ? BackupRecord.BackupStatus.PARTIAL : BackupRecord.BackupStatus.FAILED);

            // 登记到「非结构化数据管理」的「系统备份」目录
            registerBackupEntry(record, zipSize);
        } catch (Exception e) {
            log.error("备份执行失败（MinIO）", e);
            record.setStatus(BackupRecord.BackupStatus.FAILED);
            record.setErrorMessage(e.getMessage());
        } finally {
            if (tempZip != null) {
                try { Files.deleteIfExists(tempZip); } catch (IOException e) { log.warn("清理临时备份 zip 失败: {}", tempZip, e); }
            }
        }
        record.setEndTime(LocalDateTime.now());
        record.setDurationMs(System.currentTimeMillis() - startTime);
        return recordRepository.save(record);
    }

    private String getBackupDirectory() {
        // 备份目录固定为系统默认位置，不再允许用户修改。
        // 本地备份落盘在此；MinIO 备份打包上传时也在此生成临时 zip（上传后即删）。
        return defaultBackupDir;
    }

    /** 在备份目录下创建临时 zip（MinIO 打包上传用）。
     *  落盘在备份卷而非系统 /tmp，避免 tmpfs/小磁盘空间限制；调用方负责上传后删除。 */
    private Path createBackupTempZip(boolean includeTdb2) throws IOException {
        Path dir = Paths.get(getBackupDirectory());
        Files.createDirectories(dir);
        long freeSpace = Files.getFileStore(dir).getUsableSpace();
        // TDB2 现在按不压缩方式打包，输出 zip 体积 ≈ TDB2 目录大小，是占用空间的大头，
        // 预检必须把它算进去，否则大库（60GB）会在打包中途把盘写满。
        long required = MIN_FREE_SPACE_BYTES;
        if (includeTdb2) {
            Path tdb2Dir = Paths.get(tdb2Path);
            if (Files.isDirectory(tdb2Dir)) {
                required += directorySize(tdb2Dir);
            }
        }
        if (freeSpace < required) {
            throw new IOException(String.format("备份目录 %s 可用空间不足（剩余 %s，预计至少需要 %s），无法生成临时打包文件",
                    dir, formatFileSize(freeSpace), formatFileSize(required)));
        }
        return Files.createTempFile(dir, "minio_backup_", ".zip");
    }

    /** 统计目录下所有文件的字节总数（仅 stat，不读内容，用于备份前空间预检） */
    private long directorySize(Path dir) throws IOException {
        long total = 0;
        try (var stream = Files.walk(dir)) {
            var it = stream.iterator();
            while (it.hasNext()) {
                Path p = it.next();
                if (!Files.isDirectory(p)) {
                    total += Files.size(p);
                }
            }
        }
        return total;
    }

    /** 检查备份临时 zip 所在卷剩余空间，低于阈值则中止打包，避免写满磁盘 */
    private void ensureFreeSpaceForTempZip() throws IOException {
        long free = Files.getFileStore(Paths.get(getBackupDirectory())).getUsableSpace();
        if (free < MIN_FREE_SPACE_BYTES) {
            throw new IOException("备份目录可用空间不足（剩余 " + formatFileSize(free) + "），已中止打包以避免写满磁盘");
        }
    }

    private BackupConfig getDefaultConfig() {
        return BackupConfig.builder()
                .targetDirectory(defaultBackupDir)
                .includeDatabase(true)
                .includeRedis(true)
                .includeStorage(true)
                .includeTdb2(true)
                .compressEnabled(true)
                .build();
    }

    /**
     * 安全执行外部进程，在后台消费 stdout/stderr 防止管道缓冲区满导致死锁
     */
    private int runProcess(ProcessBuilder pb, StringBuilder output) throws Exception {
        pb.redirectErrorStream(true);
        Process process = pb.start();
        Thread drainer = new Thread(() -> {
            try (InputStream is = process.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    if (output != null) {
                        output.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                    }
                }
            } catch (IOException ignored) {}
        }, "proc-drainer");
        drainer.start();
        int exitCode = process.waitFor();
        drainer.join(5000);
        return exitCode;
    }

    private void backupDatabase(Path backupPath) throws Exception {
        String outputFile = backupPath.resolve("database.sql").toString();

        // 解析数据库连接信息
        String host = "localhost";
        int port = 5432;
        String dbName = "ontomind";

        if (datasourceUrl.contains("postgresql://")) {
            String[] parts = datasourceUrl.split("//")[1].split("/");
            String[] hostPort = parts[0].split(":");
            host = hostPort[0];
            if (hostPort.length > 1) {
                port = Integer.parseInt(hostPort[1].split(",")[0]);
            }
            if (parts.length > 1) {
                dbName = parts[1].split("\\?")[0];
            }
        }

        ProcessBuilder pb = new ProcessBuilder(
                "pg_dump",
                "--clean", "--if-exists",
                "-h", host,
                "-p", String.valueOf(port),
                "-U", datasourceUsername,
                "-d", dbName,
                "-f", outputFile
        );
        pb.environment().put("PGPASSWORD", datasourcePassword);

        StringBuilder output = new StringBuilder();
        int exitCode = runProcess(pb, output);

        if (exitCode != 0) {
            throw new RuntimeException("pg_dump 失败: " + output.toString());
        }
    }

    private void backupRedis(Path backupPath) throws Exception {
        String outputFile = backupPath.resolve("redis.rdb").toString();

        // 使用 redis-cli --rdb 通过 SYNC 协议直接导出 RDB 到本地
        ProcessBuilder pb = new ProcessBuilder(
                buildRedisCliCommand("--rdb", outputFile)
        );

        StringBuilder output = new StringBuilder();
        int exitCode = runProcess(pb, output);

        if (exitCode != 0) {
            throw new RuntimeException("redis-cli --rdb 失败: " + output.toString());
        }

        if (!Files.exists(Paths.get(outputFile))) {
            throw new RuntimeException("redis-cli --rdb 未生成 RDB 文件");
        }
    }

    private void backupStorage(Path backupPath) throws Exception {
        Path storagePath = backupPath.resolve("storage");
        Files.createDirectories(storagePath);

        Path sourcePath = Paths.get(storageBaseDir);
        if (Files.exists(sourcePath)) {
            copyDirectory(sourcePath, storagePath);
        }
    }

    private void backupTdb2(Path backupPath) throws Exception {
        Path tdb2BackupPath = backupPath.resolve("tdb2");
        Files.createDirectories(tdb2BackupPath);

        Path sourcePath = Paths.get(tdb2Path);
        if (Files.exists(sourcePath)) {
            copyDirectory(sourcePath, tdb2BackupPath);
        }
    }

    private String compressBackup(Path backupPath) throws Exception {
        String zipPath = backupPath.toString() + ".zip";
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipPath), StandardCharsets.UTF_8);
             var stream = Files.walk(backupPath)) {
            stream.filter(path -> !Files.isDirectory(path))
                    .forEach(path -> {
                        ZipEntry zipEntry = new ZipEntry(backupPath.relativize(path).toString());
                        try {
                            zos.putNextEntry(zipEntry);
                            Files.copy(path, zos);
                            zos.closeEntry();
                        } catch (IOException e) {
                            log.error("压缩文件失败: {}", path, e);
                        }
                    });
        }
        return zipPath;
    }

    // ==================== 流式压缩备份（避免 2x 磁盘占用） ====================

    /**
     * 遍历目录，将所有文件直接写入 ZipOutputStream（跳过中间临时目录，避免双倍磁盘占用）
     */
    private void addDirectoryToZip(String backupId, ZipOutputStream zos, Path sourceRoot, String zipDirPrefix, String componentLabel) throws IOException {
        if (!Files.exists(sourceRoot) || !Files.isDirectory(sourceRoot)) {
            return;
        }
        try (var stream = Files.walk(sourceRoot)) {
            var files = stream.filter(p -> !Files.isDirectory(p)).toList();
            long totalBytes = 0;
            int count = 0;
            long nextLogAt = 256L * 1024 * 1024; // 每写入 256MB 报一次进度
            long lastSpaceCheck = 0;
            sendBackupLog(backupId, "info", componentLabel + " 待备份文件数: " + files.size());
            for (Path file : files) {
                checkBackupCancelled(backupId);
                // 打包过程中持续检查目标卷剩余空间，避免大目录（如 60GB TDB2）中途把盘写满后才失败
                long now = System.currentTimeMillis();
                if (now - lastSpaceCheck >= 3000) {
                    ensureFreeSpaceForTempZip();
                    lastSpaceCheck = now;
                }
                long fileSize = Files.size(file);
                String entryName = zipDirPrefix + sourceRoot.relativize(file).toString()
                        .replace('\\', '/');
                zos.putNextEntry(new ZipEntry(entryName));
                Files.copy(file, zos);
                zos.closeEntry();
                totalBytes += fileSize;
                count++;
                if (totalBytes >= nextLogAt || count == files.size()) {
                    String msg = componentLabel + " 备份进行中: " + count + "/" + files.size()
                            + " 个文件, 已写入 " + formatFileSize(totalBytes);
                    log.info("{}", msg);
                    sendBackupLog(backupId, "info", msg);
                    nextLogAt = totalBytes + 256L * 1024 * 1024;
                }
            }
        }
    }

    /**
     * 流式备份数据库：pg_dump stdout 直接管道写入 zip entry，不落盘
     */
    private void backupDatabaseStream(ZipOutputStream zos) throws Exception {
        String host = "localhost";
        int port = 5432;
        String dbName = "ontomind";
        if (datasourceUrl.contains("postgresql://")) {
            String[] parts = datasourceUrl.split("//")[1].split("/");
            String[] hostPort = parts[0].split(":");
            host = hostPort[0];
            if (hostPort.length > 1) { port = Integer.parseInt(hostPort[1].split(",")[0]); }
            if (parts.length > 1) { dbName = parts[1].split("\\?")[0]; }
        }
        ProcessBuilder pb = new ProcessBuilder(
                "pg_dump", "--clean", "--if-exists",
                "-h", host, "-p", String.valueOf(port),
                "-U", datasourceUsername, "-d", dbName);
        pb.environment().put("PGPASSWORD", datasourcePassword);
        pb.redirectErrorStream(true);

        zos.putNextEntry(new ZipEntry("database.sql"));
        Process process = pb.start();
        long totalBytes = 0;
        byte[] buf = new byte[65536];
        try (InputStream is = process.getInputStream()) {
            int n;
            while ((n = is.read(buf)) != -1) {
                zos.write(buf, 0, n);
                totalBytes += n;
            }
        }
        int exitCode = process.waitFor();
        zos.closeEntry();
        if (exitCode != 0) {
            throw new RuntimeException("pg_dump 失败, exit code: " + exitCode);
        }
        log.info("数据库流式备份完成, {} bytes", totalBytes);
    }

    /**
     * 流式备份 Redis：先导出到临时文件（redis-cli --rdb 不支持 stdout），
     * 再写入 zip entry 后删除临时文件（Redis RDB 很小，不会造成空间压力）
     */
    private void backupRedisStream(ZipOutputStream zos) throws Exception {
        Path tempRdb = Files.createTempFile("ontomind_redis_backup_", ".rdb");
        try {
            ProcessBuilder pb = new ProcessBuilder(buildRedisCliCommand("--rdb", tempRdb.toString()));
            StringBuilder output = new StringBuilder();
            int exitCode = runProcess(pb, output);
            if (exitCode != 0) {
                throw new RuntimeException("redis-cli --rdb 失败: " + output);
            }
            if (!Files.exists(tempRdb)) {
                throw new RuntimeException("redis-cli --rdb 未生成 RDB 文件");
            }
            zos.putNextEntry(new ZipEntry("redis.rdb"));
            Files.copy(tempRdb, zos);
            zos.closeEntry();
        } finally {
            Files.deleteIfExists(tempRdb);
        }
    }

    /**
     * 流式备份文件存储：遍历源目录直接写入 zip 条目
     */
    private void backupStorageStream(String backupId, ZipOutputStream zos) throws Exception {
        Path sourcePath = Paths.get(storageBaseDir);
        if (Files.exists(sourcePath)) {
            addDirectoryToZip(backupId, zos, sourcePath, "storage/", "文件存储");
        }
        // 文件存储可能混合 LOCAL（/app/storage）与 MINIO（ontomind-files 桶）两种后端，
        // 本地目录之外的 MinIO 桶对象（含 DB 未登记的野生对象）也要备份，否则恢复时会丢文件。
        backupMinioStorageStream(backupId, zos);
        // 工作区目录（notebook / jupyterhub），可选挂载，目录不存在时跳过。
        // jupyterhub 内含 SQLite 库，需走在线快照，不能整体直拷。
        for (Map.Entry<String, String> ws : workspaceDataDirs()) {
            if ("jupyterhub".equals(ws.getKey())) {
                backupJupyterhubToZip(zos);
                continue;
            }
            Path wsPath = Paths.get(ws.getValue());
            if (Files.exists(wsPath) && Files.isDirectory(wsPath)) {
                addDirectoryToZip(backupId, zos, wsPath, ws.getKey() + "/", ws.getKey());
            }
        }
    }

    /**
     * 流式备份 TDB2：先做一次 compact（回收死三元组、合并 journal 减小体积），再把目录拷贝
     * 夹进「静默 → compact → 拷贝 → 放行」的同一窗口内完成。拷贝发生在全部 Dataset 已关闭、
     * 新访问被阻塞的静默期内，避免 compact 后 resume 再直拷时，用户写入重开 Dataset 写 journal
     * 导致 .jrnl/data 快照不一致。
     */
    private void backupTdb2Stream(String backupId, ZipOutputStream zos) throws Exception {
        Path sourcePath = Paths.get(tdb2Path);
        if (Files.exists(sourcePath)) {
            sendBackupLog(backupId, "info", "正在压缩整理 TDB2（compact）...");
            tdb2CompactServiceProvider.getObject().compactAndCopyWhileSuspended(
                    () -> addDirectoryToZip(backupId, zos, sourcePath, "tdb2/", "TDB2"));
        }
    }

    /**
     * 流式备份 MinIO 文件对象：整桶列举（仅排除 backup/ 备份前缀），写入 zip 的 minio-storage/ 前缀下。
     * 文件存储后端可能是 MINIO（ontomind-files 桶里的对象），本地 /app/storage 目录备份不到这些内容；
     * 整桶列举能覆盖 DB 未登记的「野生对象」，避免恢复时丢失。
     */
    private void backupMinioStorageStream(String backupId, ZipOutputStream zos) throws Exception {
        if (!minioStorageStrategy.isAvailable()) {
            log.warn("MinIO 不可用，跳过 MinIO 文件对象备份");
            return;
        }
        List<String> keys = listMinioFileStorageObjectKeys();
        int count = 0;
        for (String key : keys) {
            checkBackupCancelled(backupId);
            if (!minioStorageStrategy.fileExists(key)) {
                log.warn("MinIO 对象在列举后缺失（可能被并发删除），跳过备份: {}", key);
                continue;
            }
            zos.putNextEntry(new ZipEntry("minio-storage/" + key));
            try (InputStream in = minioStorageStrategy.getFileInputStream(key)) {
                in.transferTo(zos);
            }
            zos.closeEntry();
            count++;
        }
        log.info("MinIO 文件对象流式备份完成，共 {} 个对象", count);
    }

    private void copyDirectory(Path source, Path target) throws IOException {
        List<String> failedPaths = new ArrayList<>();
        try (var stream = Files.walk(source)) {
            for (Path path : stream.toList()) {
                try {
                    Path relativePath = source.relativize(path);
                    Path targetPath = target.resolve(relativePath);
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(targetPath);
                    } else {
                        Files.copy(path, targetPath, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    log.error("复制文件失败: {}", path, e);
                    failedPaths.add(path.toString());
                }
            }
        }
        if (!failedPaths.isEmpty()) {
            // 复制失败必须上抛，让上层把该组件标记为失败（PARTIAL/FAILED），不能静默吞掉导致数据缺失
            throw new IOException("以下文件复制失败: " + String.join(", ", failedPaths));
        }
    }

    private void deleteDirectory(Path path) throws IOException {
        if (Files.exists(path)) {
            List<String> failedPaths = new ArrayList<>();
            Files.walk(path)
                    .sorted((a, b) -> b.compareTo(a))
                    .forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (IOException e) {
                            log.warn("删除文件失败: {} - {}", p, e.getMessage());
                            failedPaths.add(p.toString());
                        }
                    });
            if (!failedPaths.isEmpty()) {
                throw new IOException("以下文件无法删除: " + String.join(", ", failedPaths));
            }
        }
    }

    /**
     * 清空目录内容但不删除目录本身（用于 Docker volume 挂载点等不可删除的目录）
     */
    private void clearDirectoryContents(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            Files.createDirectories(dir);
            return;
        }
        List<String> failedPaths = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            var children = stream.toList();
            for (Path child : children) {
                if (Files.isDirectory(child)) {
                    try {
                        deleteDirectory(child);
                    } catch (IOException e) {
                        log.warn("无法删除目录: {} - {}", child, e.getMessage());
                        failedPaths.add(child.toString());
                    }
                } else {
                    try {
                        Files.delete(child);
                    } catch (IOException e) {
                        log.warn("无法删除文件（可能被占用）: {} - {}", child, e.getMessage());
                        failedPaths.add(child.toString());
                    }
                }
            }
        }
        if (!failedPaths.isEmpty()) {
            // 清空失败必须上抛：若目标目录没清干净就回拷，会产生新旧混杂，甚至残留脏数据
            throw new IOException("以下文件无法删除: " + String.join(", ", failedPaths));
        }
    }

    private Long getFileSize(String path) {
        try {
            return Files.size(Paths.get(path));
        } catch (IOException e) {
            return 0L;
        }
    }

    @Override
    public Page<BackupRecord> getBackupRecords(Pageable pageable) {
        return recordRepository.findByOrderByStartTimeDesc(pageable);
    }

    @Override
    public void downloadBackup(String id, OutputStream out) throws IOException {
        BackupRecord record = recordRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("备份记录不存在: " + id));

        // MinIO 存储分支
        if (record.getStorageType() == BackupRecord.StorageType.MINIO && record.getStoragePath() != null) {
            downloadMinioBackup(record.getStoragePath(), out);
            return;
        }

        // 本地文件
        if (record.getFilePath() == null) {
            throw new IOException("备份文件路径为空");
        }
        Path path = Paths.get(record.getFilePath());
        if (!Files.exists(path)) {
            throw new IOException("备份文件不存在（可能容器重建后丢失）: " + record.getFilePath());
        }
        try (InputStream in = Files.newInputStream(path)) {
            in.transferTo(out);
        }
    }

    /**
     * 下载 MinIO 备份：历史 zip 单对象直接流式返回，分组件备份打包为 zip。
     */
    private void downloadMinioBackup(String storagePath, OutputStream out) throws IOException {
        long start = System.currentTimeMillis();
        if (storagePath.endsWith(".zip")) {
            try (InputStream in = getMinioInputStream(storagePath)) {
                in.transferTo(out);
            }
            log.info("MinIO备份单对象下载完成: path={}, 耗时={}ms", storagePath, System.currentTimeMillis() - start);
            return;
        }

        String prefix = storagePath.endsWith("/") ? storagePath : storagePath + "/";
        List<Map<String, Object>> items = listMinioObjects(prefix);
        long totalSize = 0L;
        for (Map<String, Object> it : items) {
            Object sz = it.get("size");
            if (sz instanceof Number) {
                totalSize += ((Number) sz).longValue();
            }
        }
        log.info("MinIO备份打包下载开始: prefix={}, 对象数={}, 原始大小={} ({})",
                prefix, items.size(), totalSize, formatFileSize(totalSize));

        // 用 finish() 结束 zip（写出中央目录并 flush）而不是 close()：
        // close() 会连带关闭底层响应流，导致 controller 后续 flush 时流已被关闭，
        // 且流式响应可能被过早终止 → 浏览器报「网络错误」。
        ZipOutputStream zos = new ZipOutputStream(out, StandardCharsets.UTF_8);
        boolean success = false;
        int done = 0;
        try {
            for (Map<String, Object> item : items) {
                String key = String.valueOf(item.get("key"));
                String entryName = key.startsWith(prefix) ? key.substring(prefix.length()) : key;
                if (entryName.isEmpty()) {
                    continue;
                }
                zos.putNextEntry(new ZipEntry(entryName));
                try (InputStream in = getMinioInputStream(key)) {
                    in.transferTo(zos);
                }
                zos.closeEntry();
                done++;
                log.debug("MinIO备份打包进度: {}/{} {}", done, items.size(), key);
            }
            success = true;
            log.info("MinIO备份打包下载完成: prefix={}, 对象数={}, 原始大小={}, 耗时={}ms",
                    prefix, items.size(), formatFileSize(totalSize), System.currentTimeMillis() - start);
        } finally {
            if (success) {
                zos.finish(); // 成功：结束 zip，保留底层响应流供 controller flush
            } else {
                log.warn("MinIO备份打包下载中断: prefix={}, 已完成 {}/{} 个对象（失败点就在下一个对象）",
                        prefix, done, items.size());
                try { zos.close(); } catch (IOException ignored) { } // 失败：关闭流让异常向上传播
            }
        }
    }

    private InputStream getMinioInputStream(String key) throws IOException {
        try {
            return minioStorageStrategy.getFileInputStream(key);
        } catch (StorageException e) {
            throw new IOException("读取 MinIO 对象失败: " + key, e);
        }
    }

    private List<Map<String, Object>> listMinioObjects(String prefix) throws IOException {
        try {
            return minioStorageStrategy.listObjects(prefix);
        } catch (StorageException e) {
            throw new IOException("列出 MinIO 对象失败: " + prefix, e);
        }
    }

    @Override
    public Optional<BackupRecord> getBackupRecord(String id) {
        return recordRepository.findById(id);
    }

    @Override
    @Transactional
    public void deleteBackupRecord(String id) {
        BackupRecord record = recordRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("备份记录不存在: " + id));

        // MinIO 存储分支：删除对象 + 清理「非结构化数据管理」登记
        if (record.getStorageType() == BackupRecord.StorageType.MINIO && record.getStoragePath() != null) {
            deleteMinioBackup(record.getStoragePath());
        }

        // 删除备份文件
        if (record.getFilePath() != null) {
            try {
                Path path = Paths.get(record.getFilePath());
                if (Files.exists(path)) {
                    Files.delete(path);
                }
                // 同时清理可能残留的未压缩目录
                // （Bug 修复：doBackup 中 deleteDirectory 静默失败可能导致 .zip 被删但目录残留）
                if (record.getFilePath().endsWith(".zip")) {
                    Path dir = Paths.get(record.getFilePath().replaceAll("\\.zip$", ""));
                    if (Files.exists(dir)) {
                        log.warn("发现残留备份目录，自动清理: {}", dir);
                        deleteDirectory(dir);
                        log.info("残留备份目录已清理: {}", dir);
                    }
                }
            } catch (IOException e) {
                log.error("删除备份文件失败: {}", record.getFilePath(), e);
            }
        }

        recordRepository.deleteById(id);
    }

    /**
     * 删除 MinIO 上的备份对象，并清理「非结构化数据管理」中的登记记录（幂等）。
     */
    private void deleteMinioBackup(String storagePath) {
        try {
            if (storagePath.endsWith(".zip")) {
                // 历史 zip 单对象
                minioStorageStrategy.deleteFile(storagePath);
            } else {
                // 分组件备份：删除前缀下所有对象
                String prefix = storagePath.endsWith("/") ? storagePath : storagePath + "/";
                List<Map<String, Object>> items = minioStorageStrategy.listObjects(prefix);
                for (Map<String, Object> item : items) {
                    String key = String.valueOf(item.get("key"));
                    try {
                        minioStorageStrategy.deleteFile(key);
                    } catch (Exception e) {
                        log.warn("删除 MinIO 对象失败: {}", key, e);
                    }
                }
            }
            // 清理「非结构化数据管理」登记（仅删 DB 记录，不删物理对象，这里物理对象已删）
            fileUploadService.deleteRegisteredByStoragePathPrefix(storagePath);
        } catch (Exception e) {
            log.error("删除 MinIO 备份对象失败: {}", storagePath, e);
        }
    }

    @Override
    @Scheduled(cron = "0 0 3 * * ?") // 每天凌晨3点清理过期备份
    @Transactional
    public void cleanupExpiredBackups() {
        BackupConfig config = getConfig().orElse(null);
        if (config == null) {
            return;
        }

        int retentionDays = config.getRetentionDays();
        LocalDateTime cutoffTime = LocalDateTime.now().minusDays(retentionDays);

        // LocalDateTime.MIN（年 -999999999）超出 PostgreSQL timestamp 范围（下限 4713 BC），
        // 会被 JDBC 驱动转 epoch 时溢出成乱码年份导致 "timestamp out of range" 写入失败。
        // 备份记录不可能早于平台上线，用 1970-01-01 作为安全下界即可。
        List<BackupRecord> expiredRecords = recordRepository.findByStartTimeBetween(
                LocalDateTime.of(1970, 1, 1, 0, 0), cutoffTime
        );

        for (BackupRecord record : expiredRecords) {
            try {
                deleteBackupRecord(record.getId());
                log.info("已清理过期备份: {}", record.getFileName());
            } catch (Exception e) {
                log.error("清理备份失败: {}", record.getId(), e);
            }
        }
    }

    @Override
    public BackupStatsResponse getStats() {
        long totalBackups = recordRepository.count();
        long successCount = recordRepository.countByStatus(BackupRecord.BackupStatus.SUCCESS);
        long failedCount = recordRepository.countByStatus(BackupRecord.BackupStatus.FAILED);
        Long totalSize = recordRepository.getTotalBackupSize();

        Optional<BackupRecord> lastBackup = recordRepository.findByOrderByStartTimeDesc(Pageable.unpaged())
                .stream().findFirst();

        Optional<BackupConfig> config = getConfig();

        return BackupStatsResponse.builder()
                .totalBackups(totalBackups)
                .successCount(successCount)
                .failedCount(failedCount)
                .totalSizeBytes(totalSize != null ? totalSize : 0L)
                .totalSizeReadable(formatFileSize(totalSize != null ? totalSize : 0L))
                .lastBackupTime(lastBackup.map(r -> r.getStartTime().toString()).orElse(null))
                .lastBackupStatus(lastBackup.map(r -> r.getStatus().name()).orElse(null))
                .scheduledEnabled(config.map(BackupConfig::getScheduledEnabled).orElse(false))
                .storageType(resolveStorageTypeName())
                .build();
    }

    /** 当前备份存储后端名称（MINIO / LOCAL），用于前端展示；反映实际生效结果（minio 配置 + MinIO 可用才为 MINIO，否则回退本地） */
    private String resolveStorageTypeName() {
        return isMinioBackup() ? "MINIO" : "LOCAL";
    }

    private String formatFileSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
    }

    @Override
    public List<BackupRecord> getAvailableBackups() {
        return recordRepository.findByOrderByStartTimeDesc(Pageable.unpaged()).getContent();
    }

    // ==================== 异步备份 + SSE 进度推送 ====================

    private final java.util.concurrent.ConcurrentHashMap<String, SseEmitter> backupEmitters = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, BackupProgress> backupProgresses = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService backupExecutor = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "backup-worker");
        t.setDaemon(true);
        return t;
    });

    // ==================== 异步恢复 + SSE 进度推送 ====================

    private final java.util.concurrent.ConcurrentHashMap<String, SseEmitter> restoreEmitters = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, RestoreProgress> restoreProgresses = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService restoreExecutor = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "restore-worker");
        t.setDaemon(true);
        return t;
    });

    @Override
    @Transactional
    public String restoreFromBackup(String backupId, String userId) {
        BackupRecord record = recordRepository.findById(backupId)
                .orElseThrow(() -> new RuntimeException("备份记录不存在: " + backupId));

        // 恢复记录不提前落库：恢复的数据库步骤会 DROP SCHEMA public CASCADE 整张删掉
        // tm_restore_record，提前 INSERT 会被一并删除，导致「本次恢复记录看不到」。
        // 改为恢复完成后在 async 的 finally 里一次性 save；ID 不预生成，留给 Hibernate 在 save 时
        // 生成（保证走 persist 而非 merge，避免 merge 对「非空 ID 但 DB 无行」的新实体不落库）。
        // restoreId 仅用于 SSE 进度推送，与落库后的记录 ID 解耦。
        final String restoreId = UUID.randomUUID().toString();
        RestoreRecord restoreRecord = RestoreRecord.builder()
                .source(RestoreRecord.RestoreSource.BACKUP_RECORD)
                .status(RestoreRecord.RestoreStatus.RUNNING)
                .backupRecordId(backupId)
                .sourceFileName(record.getFileName())
                .sourceFilePath(record.getFilePath())
                .executedBy(userId)
                .startTime(LocalDateTime.now())
                .build();

        // 初始化进度
        RestoreProgress progress = new RestoreProgress();
        restoreProgresses.put(restoreId, progress);

        // 异步执行恢复
        restoreExecutor.submit(() -> executeRestoreAsync(restoreId, record, restoreRecord));

        return restoreId;
    }

    private void executeRestoreAsync(String restoreId, BackupRecord record, RestoreRecord restoreRecord) {
        long startTime = System.currentTimeMillis();
        Path tempDir = null;
        RestoreProgress progress = restoreProgresses.get(restoreId);

        try {
            // MinIO 存储分支
            if (record.getStorageType() == BackupRecord.StorageType.MINIO) {
                executeRestoreFromMinio(restoreId, record, restoreRecord);
                return;
            }

            Path backupPath = Paths.get(record.getFilePath());
            if (!Files.exists(backupPath)) {
                throw new RuntimeException("备份文件不存在（可能容器重建后丢失）: " + record.getFilePath());
            }

            sendLog(restoreId, "info", "开始恢复备份: " + record.getFileName());
            sendProgress(restoreId, 5, 0, 4);

            // 如果 filePath 指向 .zip 文件，先解压
            if (record.getFilePath() != null && record.getFilePath().endsWith(".zip")) {
                sendLog(restoreId, "info", "正在解压备份文件...");
                tempDir = createRestoreTempDir("backup_restore_");
                log.info("解压备份文件到临时目录: {}", tempDir);
                unzipFileWithProgress(backupPath, tempDir, restoreId);
                sendLog(restoreId, "info", "解压完成");
                sendProgress(restoreId, 20, 1, 4);
                doRestoreFromPathWithProgress(tempDir, restoreRecord, restoreId, 20);
            } else {
                sendProgress(restoreId, 20, 1, 4);
                doRestoreFromPathWithProgress(backupPath, restoreRecord, restoreId, 20);
            }

            // 更新恢复记录
            RestoreRecord.RestoreStatus status = determineRestoreStatus(restoreRecord);
            restoreRecord.setStatus(status);
            if (progress != null) progress.completed = true;

            // 确保进度到 100%
            sendProgress(restoreId, 100, 4, 4);
            if (status == RestoreRecord.RestoreStatus.SUCCESS) {
                sendLog(restoreId, "info", "恢复完成！");
                sendDone(restoreId, "success", 100);
            } else if (status == RestoreRecord.RestoreStatus.PARTIAL) {
                sendLog(restoreId, "warn", "恢复部分成功，请检查详情");
                sendDone(restoreId, "partial", 100);
            } else {
                sendDone(restoreId, "failed", 100);
            }

        } catch (Exception e) {
            log.error("恢复备份失败", e);
            restoreRecord.setStatus(RestoreRecord.RestoreStatus.FAILED);
            restoreRecord.setErrorMessage(e.getMessage());
            sendLog(restoreId, "error", "恢复失败: " + e.getMessage());
            sendDone(restoreId, "failed", 0);
        } finally {
            if (tempDir != null) {
                try { deleteDirectory(tempDir); } catch (IOException e) { log.warn("清理临时目录失败", e); }
            }
            restoreRecord.setEndTime(LocalDateTime.now());
            restoreRecord.setDurationMs(System.currentTimeMillis() - startTime);
            try {
                restoreRecordRepository.save(restoreRecord);
            } catch (Exception e) {
                log.error("保存恢复记录失败（restoreId={}）: {}", restoreId, e.getMessage(), e);
            }
            // 保留 progress 供延迟连接的 SSE 客户端回放，由 emitter.onCompletion 负责清理
        }
    }

    /**
     * 从 MinIO 恢复备份：分组件备份按前缀还原，历史 zip 单对象则下载解压后走本地恢复路径。
     */
    private void executeRestoreFromMinio(String restoreId, BackupRecord record, RestoreRecord restoreRecord) {
        String storagePath = record.getStoragePath();
        if (storagePath == null || storagePath.isBlank()) {
            restoreRecord.setStatus(RestoreRecord.RestoreStatus.FAILED);
            restoreRecord.setErrorMessage("MinIO 备份缺少存储路径: " + record.getId());
            sendLog(restoreId, "error", "恢复失败: MinIO 备份缺少存储路径");
            sendDone(restoreId, "failed", 0);
            return;
        }

        // 历史 zip 单对象（backup/legacy/xxx.zip）
        if (storagePath.endsWith(".zip")) {
            restoreLegacyZipFromMinio(restoreId, storagePath, restoreRecord);
            return;
        }

        String prefix = storagePath.endsWith("/") ? storagePath : storagePath + "/";
        sendLog(restoreId, "info", "开始从 MinIO 恢复备份: " + record.getFileName());
        sendProgress(restoreId, 5, 0, 4);

        boolean hasDatabase = minioObjectNonEmpty(prefix + "database.sql");
        boolean hasRedis = minioObjectNonEmpty(prefix + "redis.rdb");
        boolean hasStorage = hasPrefix(prefix + "storage/");
        boolean hasMinioStorage = hasPrefix(prefix + "minio-storage/");
        boolean hasTdb2 = hasPrefix(prefix + "tdb2/");
        boolean hasWorkspace = workspaceDataDirs().stream()
                .anyMatch(ws -> hasPrefix(prefix + ws.getKey() + "/"));

        int totalSteps = 0;
        if (hasDatabase) totalSteps++;
        if (hasRedis) totalSteps++;
        if (hasStorage || hasMinioStorage) totalSteps++;
        if (hasTdb2) totalSteps++;
        if (hasWorkspace) totalSteps++;
        if (totalSteps == 0) {
            restoreRecord.setStatus(RestoreRecord.RestoreStatus.FAILED);
            restoreRecord.setErrorMessage("MinIO 备份不含任何有效组件（database.sql / storage / minio-storage / tdb2 / redis.rdb 均缺失或为空），拒绝恢复以避免清空现有数据");
            sendLog(restoreId, "error", restoreRecord.getErrorMessage());
            sendDone(restoreId, "failed", 0);
            return;
        }
        int completed = 0;
        int stepPercent = 80 / totalSteps;

        if (hasDatabase) {
            sendLog(restoreId, "info", "正在恢复数据库...");
            try {
                Path tempSql = Files.createTempFile("ontomind_db_restore_", ".sql");
                try {
                    downloadObjectToFile(prefix + "database.sql", tempSql);
                    restoreDatabase(tempSql);
                    restoreRecord.setDatabaseSuccess(true);
                    sendLog(restoreId, "info", "数据库恢复成功");
                } finally {
                    Files.deleteIfExists(tempSql);
                }
            } catch (Exception e) {
                log.error("数据库恢复失败", e);
                sendLog(restoreId, "error", "数据库恢复失败: " + e.getMessage());
            }
            completed++;
            sendProgress(restoreId, 5 + completed * stepPercent, completed, totalSteps);
        }

        if (hasStorage || hasMinioStorage) {
            sendLog(restoreId, "info", "正在恢复文件存储...");
            try {
                if (hasStorage) {
                    restorePrefixToLocal(prefix + "storage/", storageBaseDir);
                }
                if (hasMinioStorage) {
                    restoreMinioStorageFromPrefix(prefix + "minio-storage/");
                }
                restoreRecord.setStorageSuccess(true);
                sendLog(restoreId, "info", "文件存储恢复成功");
            } catch (Exception e) {
                log.error("文件存储恢复失败", e);
                sendLog(restoreId, "error", "文件存储恢复失败: " + e.getMessage());
            }
            completed++;
            sendProgress(restoreId, 5 + completed * stepPercent, completed, totalSteps);
        }

        if (hasWorkspace) {
            sendLog(restoreId, "info", "正在恢复工作区目录（notebook / jupyterhub，停起相关容器）...");
            try {
                Path wsTemp = createRestoreTempDir("ontomind_ws_restore_");
                try {
                    for (Map.Entry<String, String> ws : workspaceDataDirs()) {
                        if (hasPrefix(prefix + ws.getKey() + "/")) {
                            restorePrefixToLocal(prefix + ws.getKey() + "/", wsTemp.resolve(ws.getKey()).toString());
                        }
                    }
                    restoreWorkspaceDirs(wsTemp);
                } finally {
                    deleteDirectory(wsTemp);
                }
                restoreRecord.setWorkspaceSuccess(true);
                sendLog(restoreId, "info", "工作区目录恢复成功");
            } catch (Exception e) {
                log.error("工作区目录恢复失败", e);
                sendLog(restoreId, "error", "工作区目录恢复失败: " + e.getMessage());
            }
            completed++;
            sendProgress(restoreId, 5 + completed * stepPercent, completed, totalSteps);
        }

        if (hasRedis) {
            sendLog(restoreId, "info", "正在恢复 Redis...");
            try {
                Path tempRdb = Files.createTempFile("ontomind_redis_restore_", ".rdb");
                try {
                    downloadObjectToFile(prefix + "redis.rdb", tempRdb);
                    restoreRedis(tempRdb);
                    restoreRecord.setRedisSuccess(true);
                    sendLog(restoreId, "info", "Redis 恢复成功");
                } finally {
                    Files.deleteIfExists(tempRdb);
                }
            } catch (Exception e) {
                log.error("Redis 恢复失败", e);
                sendLog(restoreId, "error", "Redis 恢复失败: " + e.getMessage());
            }
            completed++;
            sendProgress(restoreId, 5 + completed * stepPercent, completed, totalSteps);
        }

        if (hasTdb2) {
            sendLog(restoreId, "info", "正在恢复 TDB2 三元组（暂停 Jena）...");
            try {
                Path tdb2Temp = createRestoreTempDir("ontomind_tdb2_restore_");
                try {
                    restorePrefixToLocal(prefix + "tdb2/", tdb2Temp.toString());
                    restoreTdb2(tdb2Temp);
                } finally {
                    deleteDirectory(tdb2Temp);
                }
                restoreRecord.setTdb2Success(true);
                sendLog(restoreId, "info", "TDB2 恢复成功");
            } catch (Exception e) {
                log.error("TDB2 恢复失败", e);
                sendLog(restoreId, "error", "TDB2 恢复失败: " + e.getMessage());
            }
            completed++;
            sendProgress(restoreId, 5 + completed * stepPercent, completed, totalSteps);
        }

        restoreRecord.setStatus(determineRestoreStatus(restoreRecord));
        sendProgress(restoreId, 100, 4, 4);
        if (restoreRecord.getStatus() == RestoreRecord.RestoreStatus.SUCCESS) {
            sendLog(restoreId, "info", "恢复完成！");
            sendDone(restoreId, "success", 100);
        } else if (restoreRecord.getStatus() == RestoreRecord.RestoreStatus.PARTIAL) {
            sendLog(restoreId, "warn", "恢复部分成功，请检查详情");
            sendDone(restoreId, "partial", 100);
        } else {
            sendDone(restoreId, "failed", 100);
        }
    }

    /** 从 MinIO 下载历史 zip 单对象，解压后复用本地恢复路径 */
    private void restoreLegacyZipFromMinio(String restoreId, String key, RestoreRecord restoreRecord) {
        Path tempZip = null;
        Path tempDir = null;
        try {
            sendLog(restoreId, "info", "正在下载历史备份 zip...");
            tempZip = Files.createTempFile("backup_legacy_restore_", ".zip");
            downloadObjectToFile(key, tempZip);
            sendLog(restoreId, "info", "正在解压备份文件...");
            tempDir = createRestoreTempDir("backup_legacy_restore_");
            unzipFileWithProgress(tempZip, tempDir, restoreId);
            sendLog(restoreId, "info", "解压完成");
            sendProgress(restoreId, 25, 0, 1);
            doRestoreFromPathWithProgress(tempDir, restoreRecord, restoreId, 25);
            restoreRecord.setStatus(determineRestoreStatus(restoreRecord));
            sendProgress(restoreId, 100, 4, 4);
            if (restoreRecord.getStatus() == RestoreRecord.RestoreStatus.SUCCESS) {
                sendLog(restoreId, "info", "恢复完成！");
                sendDone(restoreId, "success", 100);
            } else if (restoreRecord.getStatus() == RestoreRecord.RestoreStatus.PARTIAL) {
                sendLog(restoreId, "warn", "恢复部分成功，请检查详情");
                sendDone(restoreId, "partial", 100);
            } else {
                sendDone(restoreId, "failed", 100);
            }
        } catch (Exception e) {
            log.error("从 MinIO 历史 zip 恢复失败", e);
            restoreRecord.setStatus(RestoreRecord.RestoreStatus.FAILED);
            restoreRecord.setErrorMessage(e.getMessage());
            sendLog(restoreId, "error", "恢复失败: " + e.getMessage());
            sendDone(restoreId, "failed", 0);
        } finally {
            if (tempZip != null) { try { Files.deleteIfExists(tempZip); } catch (IOException e) { log.warn("清理临时文件失败", e); } }
            if (tempDir != null) { try { deleteDirectory(tempDir); } catch (IOException e) { log.warn("清理临时目录失败", e); } }
        }
    }

    /** 下载 MinIO 单对象到本地文件 */
    private void downloadObjectToFile(String key, Path target) throws Exception {
        try (InputStream in = minioStorageStrategy.getFileInputStream(key)) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 判断 MinIO 单对象是否存在且非空（空对象视为缺失，避免「先清空再导入空内容」丢数据） */
    private boolean minioObjectNonEmpty(String key) {
        try {
            if (!minioStorageStrategy.fileExists(key)) {
                return false;
            }
            return minioStorageStrategy.getFileSize(key) > 0;
        } catch (Exception e) {
            log.warn("检查 MinIO 对象存在/大小失败: {}", key, e);
            return false;
        }
    }

    /** 判断 MinIO 前缀下是否有对象 */
    private boolean hasPrefix(String prefix) {
        try {
            return !minioStorageStrategy.listObjects(prefix).isEmpty();
        } catch (Exception e) {
            log.warn("列出 MinIO 前缀失败: {}", prefix, e);
            return false;
        }
    }

    /** 把 MinIO 前缀下所有对象下载写回本地目录（清空目标目录内容后还原） */
    private void restorePrefixToLocal(String prefix, String targetDir) throws Exception {
        List<Map<String, Object>> items = minioStorageStrategy.listObjects(prefix);
        Path targetRoot = Paths.get(targetDir);
        clearDirectoryContents(targetRoot);
        for (Map<String, Object> item : items) {
            String key = String.valueOf(item.get("key"));
            String relative = key.startsWith(prefix) ? key.substring(prefix.length()) : key;
            if (relative.isEmpty()) {
                continue;
            }
            Path target = targetRoot.resolve(relative).normalize();
            if (!target.startsWith(targetRoot)) {
                log.warn("拒绝非法恢复路径: {}", key);
                continue;
            }
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            downloadObjectToFile(key, target);
        }
    }

    /** 从 MinIO 备份前缀 minio-storage/ 下恢复文件对象，回写其原始对象键 */
    private void restoreMinioStorageFromPrefix(String prefix) throws Exception {
        if (!minioStorageStrategy.isAvailable()) {
            throw new RuntimeException("MinIO 不可用，无法恢复 MinIO 文件对象");
        }
        List<Map<String, Object>> items = minioStorageStrategy.listObjects(prefix);
        int count = 0;
        for (Map<String, Object> item : items) {
            String key = String.valueOf(item.get("key"));
            String relative = key.startsWith(prefix) ? key.substring(prefix.length()) : key;
            if (relative.isEmpty()) {
                continue;
            }
            long size = item.get("size") instanceof Number n ? n.longValue() : 0L;
            try (InputStream in = minioStorageStrategy.getFileInputStream(key)) {
                minioStorageStrategy.uploadFromStream(relative, in, size, guessContentType(relative));
            }
            count++;
        }
        log.info("MinIO 文件对象恢复完成，共 {} 个对象", count);
    }

    /** 从本地 zip 解压出的 minio-storage/ 目录恢复文件对象，回写其原始对象键 */
    private void restoreMinioStorageFromPath(Path minioStorageDir) throws Exception {
        if (!minioStorageStrategy.isAvailable()) {
            throw new RuntimeException("MinIO 不可用，无法恢复 MinIO 文件对象");
        }
        int count = 0;
        try (var stream = Files.walk(minioStorageDir)) {
            for (Path file : stream.filter(p -> !Files.isDirectory(p)).toList()) {
                String key = minioStorageDir.relativize(file).toString().replace('\\', '/');
                long size = Files.size(file);
                try (InputStream in = Files.newInputStream(file)) {
                    minioStorageStrategy.uploadFromStream(key, in, size, guessContentType(key));
                }
                count++;
            }
        }
        log.info("MinIO 文件对象恢复完成，共 {} 个对象", count);
    }

    private void doRestoreFromPathWithProgress(Path actualBackupPath, RestoreRecord restoreRecord,
                                                String restoreId, int basePercent) throws Exception {
        // 恢复前完整性校验：备份含「存在但为空」的组件时直接拒绝，避免先清空现有数据再导入失败（丢数据根因）。
        validateBackupCompleteness(actualBackupPath, restoreId);

        // 确定实际备份目录（在线恢复处理数据库 / 文件存储 / Redis / TDB2 / 工作区目录，
        // TDB2 与工作区目录通过关闭 Jena Dataset + docker 停起相关容器释放文件锁后回拷）
        int totalSteps = 0;
        if (Files.exists(actualBackupPath.resolve("database.sql"))) totalSteps++;
        if (Files.exists(actualBackupPath.resolve("storage")) || Files.exists(actualBackupPath.resolve("minio-storage"))) totalSteps++;
        if (Files.exists(actualBackupPath.resolve("redis.rdb"))) totalSteps++;
        if (Files.exists(actualBackupPath.resolve("tdb2"))) totalSteps++;
        if (workspaceDataDirs().stream().anyMatch(ws -> Files.exists(actualBackupPath.resolve(ws.getKey())))) totalSteps++;
        if (totalSteps == 0) totalSteps = 1;
        int completed = 0;
        int stepPercent = (100 - basePercent) / totalSteps;

        // 数据库恢复
        Path sqlFile = actualBackupPath.resolve("database.sql");
        if (Files.exists(sqlFile)) {
            sendLog(restoreId, "info", "正在恢复数据库...");
            try {
                restoreDatabase(sqlFile);
                restoreRecord.setDatabaseSuccess(true);
                sendLog(restoreId, "info", "数据库恢复成功");
            } catch (Exception e) {
                log.error("数据库恢复失败", e);
                sendLog(restoreId, "error", "数据库恢复失败: " + e.getMessage());
            }
            completed++;
            sendProgress(restoreId, basePercent + completed * stepPercent, completed, totalSteps);
        }

        // 文件存储恢复（本地 /app/storage + MinIO ontomind-files 桶对象）
        Path storageBackup = actualBackupPath.resolve("storage");
        Path minioStorageBackup = actualBackupPath.resolve("minio-storage");
        if (Files.exists(storageBackup) || Files.exists(minioStorageBackup)) {
            sendLog(restoreId, "info", "正在恢复文件存储...");
            try {
                if (Files.exists(storageBackup)) {
                    Path targetPath = Paths.get(storageBaseDir);
                    // 清空目标目录内容（不删目录本身，避免 Docker volume 挂载点 busy 报错）
                    clearDirectoryContents(targetPath);
                    copyDirectory(storageBackup, targetPath);
                }
                if (Files.exists(minioStorageBackup)) {
                    restoreMinioStorageFromPath(minioStorageBackup);
                }
                restoreRecord.setStorageSuccess(true);
                sendLog(restoreId, "info", "文件存储恢复成功");
            } catch (Exception e) {
                log.error("文件存储恢复失败", e);
                sendLog(restoreId, "error", "文件存储恢复失败: " + e.getMessage());
            }
            completed++;
            sendProgress(restoreId, basePercent + completed * stepPercent, completed, totalSteps);
        }

        // 工作区目录（notebook / jupyterhub）：需停掉持有文件锁的容器（notebook/jupyterhub/mcp/ray）后回拷。
        boolean hasWorkspace = workspaceDataDirs().stream()
                .anyMatch(ws -> Files.exists(actualBackupPath.resolve(ws.getKey())));
        if (hasWorkspace) {
            sendLog(restoreId, "info", "正在恢复工作区目录（notebook / jupyterhub，停起相关容器）...");
            try {
                restoreWorkspaceDirs(actualBackupPath);
                restoreRecord.setWorkspaceSuccess(true);
                sendLog(restoreId, "info", "工作区目录恢复成功");
            } catch (Exception e) {
                log.error("工作区目录恢复失败", e);
                sendLog(restoreId, "error", "工作区目录恢复失败: " + e.getMessage());
            }
            completed++;
            sendProgress(restoreId, basePercent + completed * stepPercent, completed, totalSteps);
        }

        // Redis 恢复
        Path redisBackup = actualBackupPath.resolve("redis.rdb");
        if (Files.exists(redisBackup)) {
            sendLog(restoreId, "info", "正在恢复 Redis...");
            try {
                restoreRedis(redisBackup);
                restoreRecord.setRedisSuccess(true);
                sendLog(restoreId, "info", "Redis 恢复成功");
            } catch (Exception e) {
                log.error("Redis 恢复失败", e);
                sendLog(restoreId, "error", "Redis 恢复失败: " + e.getMessage());
            }
            completed++;
            sendProgress(restoreId, basePercent + completed * stepPercent, completed, totalSteps);
        }

        // TDB2 恢复：关闭本进程 Jena Dataset 释放文件锁，再回拷并重开。
        Path tdb2Backup = actualBackupPath.resolve("tdb2");
        if (Files.exists(tdb2Backup)) {
            sendLog(restoreId, "info", "正在恢复 TDB2 三元组（暂停 Jena）...");
            try {
                restoreTdb2(tdb2Backup);
                restoreRecord.setTdb2Success(true);
                sendLog(restoreId, "info", "TDB2 恢复成功");
            } catch (Exception e) {
                log.error("TDB2 恢复失败", e);
                sendLog(restoreId, "error", "TDB2 恢复失败: " + e.getMessage());
            }
            completed++;
            sendProgress(restoreId, basePercent + completed * stepPercent, completed, totalSteps);
        }
    }

    // ==================== TDB2 / 工作区目录在线恢复（需 docker socket + 容器停起） ====================

    /**
     * 恢复 TDB2：先关本进程 Jena Dataset 释放文件锁，回拷后重开 Dataset。
     * 无论中间哪步失败，都会在 finally 中重开 Jena Dataset，避免 getDataset() 永久阻塞。
     */
    private void restoreTdb2(Path tdb2Backup) throws Exception {
        reasoningService.suspendTdb2ForRestore();
        try {
            Path targetPath = Paths.get(tdb2Path);
            clearDirectoryContents(targetPath);
            copyDirectory(tdb2Backup, targetPath);
        } finally {
            reasoningService.resumeTdb2AfterRestore();
        }
    }

    /**
     * 恢复工作区目录（notebook / jupyterhub）：停掉持锁容器 → 回拷 → 起容器。
     * 这些容器都挂载 notebooks_data / jupyterhub_data 卷，运行时会持有文件锁。
     */
    private void restoreWorkspaceDirs(Path actualBackupPath) throws Exception {
        List<String> lockContainers = List.of("ontomind-notebook", "ontomind-jupyterhub", "ontomind-mcp", "ontomind-ray");
        List<String> stopped = new ArrayList<>();
        try {
            for (String container : lockContainers) {
                dockerStop(container);
                stopped.add(container);
            }
            // 只处理备份里确实存在对应子目录的工作区卷
            List<Map.Entry<String, String>> targets = new ArrayList<>();
            for (Map.Entry<String, String> ws : workspaceDataDirs()) {
                if (Files.exists(actualBackupPath.resolve(ws.getKey()))) {
                    targets.add(ws);
                }
            }
            if (!targets.isEmpty()) {
                restoreWorkspaceViaRootContainer(actualBackupPath, targets);
            }
        } finally {
            // 只回起「本方法真正停掉」的容器，避免中途停容器失败时遗留半停状态
            for (String container : stopped) {
                dockerStart(container);
            }
        }
    }

    /**
     * 工作区卷里的文件归 notebook(jovyan=1000)/jupyterhub(root=0) 所有，服务进程（ontomind=101）
     * 无权限清空/回拷，故用一个 root 临时容器（--volumes-from 复用本服务的卷挂载）做清空+回拷+还原属主。
     */
    private void restoreWorkspaceViaRootContainer(Path actualBackupPath, List<Map.Entry<String, String>> targets) throws Exception {
        StringBuilder script = new StringBuilder("set -e; ");
        for (Map.Entry<String, String> ws : targets) {
            Path target = Paths.get(ws.getValue());
            Path backup = actualBackupPath.resolve(ws.getKey());
            int uid = ((Number) Files.getAttribute(target, "unix:uid")).intValue();
            int gid = ((Number) Files.getAttribute(target, "unix:gid")).intValue();
            script.append("find '").append(target).append("' -mindepth 1 -delete; ");
            script.append("cp -a '").append(backup).append("/.' '").append(target).append("/'; ");
            script.append("chown -R ").append(uid).append(':').append(gid).append(" '").append(target).append("'; ");
        }
        runDockerCommand("run", "--rm", "--entrypoint", "/bin/sh", "--volumes-from", "ontomind-server",
                "ontomind/server:latest", "-c", script.toString());
    }

    /** 执行 docker 命令，超时或非零退出时抛 IOException。 */
    private void runDockerCommand(String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("docker"));
        cmd.addAll(Arrays.asList(args));
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        boolean finished = process.waitFor(120, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new IOException("docker 命令超时: " + String.join(" ", cmd));
        }
        String output;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            output = reader.lines().collect(Collectors.joining("\n"));
        }
        if (process.exitValue() != 0) {
            throw new IOException("docker 命令失败(exit=" + process.exitValue() + "): " + String.join(" ", cmd)
                    + (output.isBlank() ? "" : " -> " + output));
        }
        if (!output.isBlank()) {
            log.info("docker {} -> {}", String.join(" ", args), output);
        }
    }

    /** 停容器：容器不存在时视为已停（幂等），其余错误上抛。 */
    private void dockerStop(String container) throws IOException, InterruptedException {
        try {
            runDockerCommand("stop", container);
        } catch (IOException e) {
            if (isNoSuchContainer(e)) {
                log.warn("容器 {} 不存在，跳过 stop", container);
            } else {
                throw e;
            }
        }
    }

    /** 起容器：容器不存在时记录告警（说明该组件未部署），其余错误上抛。 */
    private void dockerStart(String container) throws IOException, InterruptedException {
        try {
            runDockerCommand("start", container);
        } catch (IOException e) {
            if (isNoSuchContainer(e)) {
                log.warn("容器 {} 不存在，跳过 start", container);
            } else {
                throw e;
            }
        }
    }

    private boolean isNoSuchContainer(IOException e) {
        String msg = e.getMessage();
        return msg != null && msg.contains("No such container");
    }

    /**
     * 恢复前完整性校验：在清空/回拷任何数据之前，先确认备份各组件存在且非空。
     * 任一「存在但为空」的组件都会导致恢复时「先清空现有数据、再导入空内容」，即静默丢数据。
     * 空组件直接抛异常拒绝恢复，由上层标记为 FAILED。
     */
    private void validateBackupCompleteness(Path backupPath, String restoreId) throws IOException {
        Path sqlFile = backupPath.resolve("database.sql");
        Path storageDir = backupPath.resolve("storage");
        Path minioStorageDir = backupPath.resolve("minio-storage");
        Path redisFile = backupPath.resolve("redis.rdb");
        Path tdb2Dir = backupPath.resolve("tdb2");

        List<String> present = new ArrayList<>();
        if (Files.exists(sqlFile)) present.add("database.sql");
        if (Files.exists(storageDir)) present.add("storage");
        if (Files.exists(minioStorageDir)) present.add("minio-storage");
        if (Files.exists(redisFile)) present.add("redis.rdb");
        if (Files.exists(tdb2Dir)) present.add("tdb2");
        for (Map.Entry<String, String> ws : workspaceDataDirs()) {
            if (Files.exists(backupPath.resolve(ws.getKey()))) present.add(ws.getKey());
        }

        if (present.isEmpty()) {
            throw new IOException("备份内容为空：未找到 database.sql / storage / minio-storage / redis.rdb / tdb2 任一组件，"
                    + "拒绝恢复以避免清空现有数据。请检查备份文件是否完整。");
        }

        List<String> emptyComponents = new ArrayList<>();
        if (Files.exists(sqlFile) && Files.size(sqlFile) == 0) emptyComponents.add("database.sql(空)");
        if (Files.exists(redisFile) && Files.size(redisFile) == 0) emptyComponents.add("redis.rdb(空)");
        if (Files.exists(storageDir) && isEmptyDirectory(storageDir)) emptyComponents.add("storage(空)");
        if (Files.exists(minioStorageDir) && isEmptyDirectory(minioStorageDir)) emptyComponents.add("minio-storage(空)");
        if (Files.exists(tdb2Dir) && isEmptyDirectory(tdb2Dir)) emptyComponents.add("tdb2(空)");
        for (Map.Entry<String, String> ws : workspaceDataDirs()) {
            Path wsDir = backupPath.resolve(ws.getKey());
            if (Files.exists(wsDir) && isEmptyDirectory(wsDir)) emptyComponents.add(ws.getKey() + "(空)");
        }

        if (!emptyComponents.isEmpty()) {
            throw new IOException("备份组件为空，拒绝恢复以避免清空现有数据: " + String.join(", ", emptyComponents)
                    + "。请重新执行备份后再恢复。");
        }

        log.info("备份完整性校验通过（restoreId={}），组件: {}", restoreId, present);
    }

    private boolean isEmptyDirectory(Path dir) throws IOException {
        try (var stream = Files.walk(dir)) {
            return stream.noneMatch(Files::isRegularFile);
        }
    }

    // ==================== SSE 事件发送 ====================

    @Override
    public SseEmitter streamRestoreProgress(String restoreId) {
        SseEmitter emitter = new SseEmitter(21_600_000L);
        restoreEmitters.put(restoreId, emitter);
        emitter.onCompletion(() -> { restoreEmitters.remove(restoreId); restoreProgresses.remove(restoreId); });
        emitter.onTimeout(() -> { restoreEmitters.remove(restoreId); restoreProgresses.remove(restoreId); });
        emitter.onError(e -> { restoreEmitters.remove(restoreId); restoreProgresses.remove(restoreId); });

        // 回放已有进度日志
        RestoreProgress progress = restoreProgresses.get(restoreId);
        if (progress != null) {
            synchronized (progress) {
                for (String log : progress.logs) {
                    sendSse(emitter, log);
                }
                if (progress.completed) {
                    String doneEvent = progress.doneEvent;
                    if (doneEvent != null) {
                        try { emitter.send(SseEmitter.event().name("done").data(doneEvent)); } catch (Exception ignored) {}
                    }
                    try { emitter.complete(); } catch (Exception ignored) {}
                }
            }
        }

        return emitter;
    }

    private void sendLog(String restoreId, String level, String message) {
        String data = "{\"level\":\"" + level + "\",\"message\":\"" + escapeJson(message) + "\",\"timestamp\":\"" + LocalDateTime.now() + "\"}";
        String event = "event: log\ndata: " + data + "\n\n";

        // 存到进度中
        RestoreProgress progress = restoreProgresses.get(restoreId);
        if (progress != null) {
            synchronized (progress) { progress.logs.add(event); }
        }

        // 推送给已连接的 SSE 客户端
        SseEmitter emitter = restoreEmitters.get(restoreId);
        if (emitter != null) {
            try { emitter.send(SseEmitter.event().name("log").data(data)); } catch (Exception ignored) {}
        }
    }

    private void sendProgress(String restoreId, int percent, int completed, int total) {
        String data = "{\"percent\":" + percent + ",\"completed\":" + completed + ",\"total\":" + total + "}";
        SseEmitter emitter = restoreEmitters.get(restoreId);
        if (emitter != null) {
            try { emitter.send(SseEmitter.event().name("progress").data(data)); } catch (Exception ignored) {}
        }
    }

    private void sendDone(String restoreId, String status, int progress) {
        String data = "{\"status\":\"" + status + "\",\"progress\":" + progress + "}";
        // 保存 done 事件供延迟连接的 SSE 客户端回放
        RestoreProgress rp = restoreProgresses.get(restoreId);
        if (rp != null) {
            rp.doneEvent = data;
            rp.completed = true;
        }
        SseEmitter emitter = restoreEmitters.get(restoreId);
        if (emitter != null) {
            try {
                emitter.send(SseEmitter.event().name("done").data(data));
                emitter.complete();
            } catch (Exception ignored) {}
        }
    }

    private void sendSse(SseEmitter emitter, String rawEvent) {
        try {
            // rawEvent 是 "event: xxx\ndata: yyy\n\n" 格式
            String[] parts = rawEvent.split("\n", 2);
            String eventName = "log";
            String data = "";
            for (String part : parts) {
                if (part.startsWith("event: ")) eventName = part.substring(7);
                else if (part.startsWith("data: ")) data = part.substring(6);
            }
            if (!data.isEmpty()) {
                emitter.send(SseEmitter.event().name(eventName).data(data));
            }
        } catch (Exception ignored) {}
    }

    private String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }

    // ==================== 备份 SSE 事件发送 ====================

    @Override
    public SseEmitter streamBackupProgress(String backupId) {
        SseEmitter emitter = new SseEmitter(21_600_000L); // 大库（TDB2 60GB+）备份可能耗时数小时，与恢复一致设 6 小时，避免前端进度流中途断开
        backupEmitters.put(backupId, emitter);
        emitter.onCompletion(() -> { backupEmitters.remove(backupId); backupProgresses.remove(backupId); });
        emitter.onTimeout(() -> { backupEmitters.remove(backupId); backupProgresses.remove(backupId); });
        emitter.onError(e -> { backupEmitters.remove(backupId); backupProgresses.remove(backupId); });

        // 回放已有进度日志
        BackupProgress progress = backupProgresses.get(backupId);
        if (progress != null) {
            synchronized (progress) {
                for (String log : progress.logs) {
                    sendSse(emitter, log);
                }
                if (progress.completed) {
                    String doneEvent = progress.doneEvent;
                    if (doneEvent != null) {
                        try { emitter.send(SseEmitter.event().name("done").data(doneEvent)); } catch (Exception ignored) {}
                    }
                    try { emitter.complete(); } catch (Exception ignored) {}
                }
            }
        }

        return emitter;
    }

    private void sendBackupLog(String backupId, String level, String message) {
        String data = "{\"level\":\"" + level + "\",\"message\":\"" + escapeJson(message) + "\",\"timestamp\":\"" + LocalDateTime.now() + "\"}";
        String event = "event: log\ndata: " + data + "\n\n";

        BackupProgress progress = backupProgresses.get(backupId);
        if (progress != null) {
            synchronized (progress) { progress.logs.add(event); }
        }

        SseEmitter emitter = backupEmitters.get(backupId);
        if (emitter != null) {
            try { emitter.send(SseEmitter.event().name("log").data(data)); } catch (Exception ignored) {}
        }
    }

    private void sendBackupProgress(String backupId, int percent, int completed, int total) {
        String data = "{\"percent\":" + percent + ",\"completed\":" + completed + ",\"total\":" + total + "}";
        SseEmitter emitter = backupEmitters.get(backupId);
        if (emitter != null) {
            try { emitter.send(SseEmitter.event().name("progress").data(data)); } catch (Exception ignored) {}
        }
    }

    private void sendBackupDone(String backupId, String status, int progress) {
        String data = "{\"status\":\"" + status + "\",\"progress\":" + progress + "}";
        BackupProgress bp = backupProgresses.get(backupId);
        if (bp != null) {
            bp.doneEvent = data;
            bp.completed = true;
        }
        SseEmitter emitter = backupEmitters.get(backupId);
        if (emitter != null) {
            try {
                emitter.send(SseEmitter.event().name("done").data(data));
                emitter.complete();
            } catch (Exception ignored) {}
        }
    }

    // ==================== 内部进度类 ====================

    static class BackupProgress {
        final java.util.List<String> logs = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        volatile boolean completed = false;
        volatile String doneEvent = null;
    }

    static class RestoreProgress {
        final java.util.List<String> logs = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        volatile boolean completed = false;
        volatile String doneEvent = null;
    }

    // ==================== 原解压方法（带进度） ====================

    private void unzipFileWithProgress(Path zipFile, Path targetDir, String restoreId) throws IOException {
        // 规范化目标目录，防止 Zip Slip 攻击
        Path normalizedTargetDir = targetDir.toAbsolutePath().normalize();
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(
                new java.io.BufferedInputStream(new FileInputStream(zipFile.toFile())))) {
            java.util.zip.ZipEntry entry;
            int count = 0;
            while ((entry = zis.getNextEntry()) != null) {
                Path entryPath = normalizedTargetDir.resolve(entry.getName()).normalize();
                // 防止 Zip Slip：确保解压路径在目标目录内
                if (!entryPath.startsWith(normalizedTargetDir)) {
                    log.warn("拒绝 Zip Slip 攻击: entry={}, resolvedPath={}, targetDir={}",
                            entry.getName(), entryPath, normalizedTargetDir);
                    zis.closeEntry();
                    continue;
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(entryPath);
                } else {
                    Files.createDirectories(entryPath.getParent());
                    Files.copy(zis, entryPath, StandardCopyOption.REPLACE_EXISTING);
                }
                zis.closeEntry();
                count++;
                if (count % 100 == 0) {
                    sendLog(restoreId, "info", "已解压 " + count + " 个文件...");
                }
            }
        }
    }

    @Override
    @Transactional
    public String restoreFromUploadedFile(MultipartFile file, String userId) {
        String originalFilename = file.getOriginalFilename();
        if (originalFilename == null) {
            originalFilename = "uploaded_backup.zip";
        }

        final String restoreId = UUID.randomUUID().toString();
        RestoreRecord restoreRecord = RestoreRecord.builder()
                .source(RestoreRecord.RestoreSource.UPLOAD_FILE)
                .status(RestoreRecord.RestoreStatus.RUNNING)
                .sourceFileName(originalFilename)
                .executedBy(userId)
                .startTime(LocalDateTime.now())
                .build();

        // 初始化进度
        RestoreProgress progress = new RestoreProgress();
        restoreProgresses.put(restoreId, progress);

        // ★ 同步先把上传文件落盘到临时目录，再异步恢复。
        //   MultipartFile 底层是 Tomcat 临时文件，请求结束后会被清理；若放到异步线程再 transferTo
        //   会抛 FileNotFoundException（恢复上传文件失败根因之一）。
        Path uploadedZip = null;
        try {
            uploadedZip = Files.createTempFile("upload_backup_", ".zip");
            file.transferTo(uploadedZip.toFile());
        } catch (IOException e) {
            if (uploadedZip != null) {
                try { Files.deleteIfExists(uploadedZip); } catch (IOException ignored) {}
            }
            log.error("接收上传文件失败", e);
            throw new RuntimeException("接收上传文件失败: " + e.getMessage(), e);
        }
        final Path capturedZip = uploadedZip;
        restoreExecutor.submit(() -> executeRestoreFromUploadAsync(restoreId, capturedZip, restoreRecord));

        return restoreId;
    }

    private void executeRestoreFromUploadAsync(String restoreId, Path uploadedZip, RestoreRecord restoreRecord) {
        long startTime = System.currentTimeMillis();
        Path tempFile = uploadedZip; // 已在同步阶段落盘，直接使用
        Path tempDir = null;

        try {
            sendLog(restoreId, "info", "开始从上传文件恢复");
            sendProgress(restoreId, 5, 0, 1);
            sendLog(restoreId, "info", "文件接收完成");
            sendProgress(restoreId, 15, 0, 1);

            // 解压到临时目录
            sendLog(restoreId, "info", "正在解压备份文件...");
            tempDir = createRestoreTempDir("upload_restore_");
            log.info("解压上传的备份文件到: {}", tempDir);
            unzipFileWithProgress(tempFile, tempDir, restoreId);
            sendLog(restoreId, "info", "解压完成");
            sendProgress(restoreId, 25, 0, 1);

            doRestoreFromPathWithProgress(tempDir, restoreRecord, restoreId, 25);
            restoreRecord.setStatus(determineRestoreStatus(restoreRecord));

            if (restoreRecord.getStatus() == RestoreRecord.RestoreStatus.SUCCESS) {
                sendLog(restoreId, "info", "恢复完成！");
                sendDone(restoreId, "success", 100);
            } else if (restoreRecord.getStatus() == RestoreRecord.RestoreStatus.PARTIAL) {
                sendLog(restoreId, "warn", "恢复部分成功，请检查详情");
                sendDone(restoreId, "partial", 100);
            } else {
                sendDone(restoreId, "failed", 100);
            }

        } catch (Exception e) {
            log.error("从上传文件恢复失败", e);
            restoreRecord.setStatus(RestoreRecord.RestoreStatus.FAILED);
            restoreRecord.setErrorMessage(e.getMessage());
            sendLog(restoreId, "error", "恢复失败: " + e.getMessage());
            sendDone(restoreId, "failed", 0);
        } finally {
            // 清理临时文件
            try {
                if (tempFile != null) Files.deleteIfExists(tempFile);
                if (tempDir != null) deleteDirectory(tempDir);
            } catch (IOException e) {
                log.warn("清理临时文件失败", e);
            }
            restoreRecord.setEndTime(LocalDateTime.now());
            restoreRecord.setDurationMs(System.currentTimeMillis() - startTime);
            try {
                restoreRecordRepository.save(restoreRecord);
            } catch (Exception e) {
                log.error("保存恢复记录失败（restoreId={}）: {}", restoreId, e.getMessage(), e);
            }
        }
    }

    @Override
    @Transactional
    public String restoreFromLocalFile(String filePath, String userId) {
        // 路径穿越防护（同步校验，不安全直接拒绝）
        Path backupDir = Paths.get(getBackupDirectory()).toAbsolutePath().normalize();
        Path resolvedPath = backupDir.resolve(filePath).normalize();
        if (!resolvedPath.startsWith(backupDir)) {
            log.warn("拒绝路径穿越攻击: filePath={}, resolvedPath={}, backupDir={}",
                    filePath, resolvedPath, backupDir);
            throw new SecurityException("不允许访问备份目录外的文件: " + filePath);
        }

        // 二次确认：使用 toRealPath() 解析符号链接，防止 symlink 绕过
        try {
            Path realBackupDir = backupDir.toRealPath();
            if (Files.exists(resolvedPath)) {
                Path realPath = resolvedPath.toRealPath();
                if (!realPath.startsWith(realBackupDir)) {
                    log.warn("拒绝符号链接绕过攻击: filePath={}, realPath={}, realBackupDir={}",
                            filePath, realPath, realBackupDir);
                    throw new SecurityException("不允许通过符号链接访问备份目录外的文件: " + filePath);
                }
            }
        } catch (SecurityException e) {
            throw e;
        } catch (IOException e) {
            log.warn("无法解析文件真实路径（可能文件不存在或权限不足）: filePath={}, error={}",
                    filePath, e.getMessage());
        }

        String fileName = resolvedPath.getFileName() != null
                ? resolvedPath.getFileName().toString()
                : filePath;

        final String restoreId = UUID.randomUUID().toString();
        RestoreRecord restoreRecord = RestoreRecord.builder()
                .source(RestoreRecord.RestoreSource.LOCAL_FILE)
                .status(RestoreRecord.RestoreStatus.RUNNING)
                .sourceFileName(fileName)
                .sourceFilePath(filePath)
                .executedBy(userId)
                .startTime(LocalDateTime.now())
                .build();

        // 初始化进度
        RestoreProgress progress = new RestoreProgress();
        restoreProgresses.put(restoreId, progress);

        // 异步执行恢复
        restoreExecutor.submit(() -> executeRestoreFromLocalAsync(restoreId, resolvedPath, restoreRecord));

        return restoreId;
    }

    private void executeRestoreFromLocalAsync(String restoreId, Path resolvedPath, RestoreRecord restoreRecord) {
        long startTime = System.currentTimeMillis();
        Path tempDir = null;

        try {
            sendLog(restoreId, "info", "开始从本地文件恢复");
            sendProgress(restoreId, 5, 0, 1);

            if (!Files.exists(resolvedPath)) {
                throw new RuntimeException("备份文件不存在: " + resolvedPath);
            }

            Path actualPath = resolvedPath;

            // 如果是压缩文件，先解压
            if (resolvedPath.getFileName() != null && resolvedPath.getFileName().toString().endsWith(".zip")) {
                sendLog(restoreId, "info", "正在解压备份文件...");
                tempDir = createRestoreTempDir("local_restore_");
                log.info("解压本地备份文件到: {}", tempDir);
                unzipFileWithProgress(resolvedPath, tempDir, restoreId);
                sendLog(restoreId, "info", "解压完成");
                sendProgress(restoreId, 25, 0, 1);
                actualPath = tempDir;
            } else {
                sendProgress(restoreId, 20, 0, 1);
            }

            doRestoreFromPathWithProgress(actualPath, restoreRecord, restoreId,
                    restoreId.equals(resolvedPath.toString()) ? 20 : 25);
            restoreRecord.setStatus(determineRestoreStatus(restoreRecord));

            if (restoreRecord.getStatus() == RestoreRecord.RestoreStatus.SUCCESS) {
                sendLog(restoreId, "info", "恢复完成！");
                sendDone(restoreId, "success", 100);
            } else if (restoreRecord.getStatus() == RestoreRecord.RestoreStatus.PARTIAL) {
                sendLog(restoreId, "warn", "恢复部分成功，请检查详情");
                sendDone(restoreId, "partial", 100);
            } else {
                sendDone(restoreId, "failed", 100);
            }

        } catch (Exception e) {
            log.error("从本地文件恢复失败", e);
            restoreRecord.setStatus(RestoreRecord.RestoreStatus.FAILED);
            restoreRecord.setErrorMessage(e.getMessage());
            sendLog(restoreId, "error", "恢复失败: " + e.getMessage());
            sendDone(restoreId, "failed", 0);
        } finally {
            // 清理临时目录
            if (tempDir != null) {
                try {
                    deleteDirectory(tempDir);
                } catch (IOException e) {
                    log.warn("清理临时目录失败", e);
                }
            }
            restoreRecord.setEndTime(LocalDateTime.now());
            restoreRecord.setDurationMs(System.currentTimeMillis() - startTime);
            try {
                restoreRecordRepository.save(restoreRecord);
            } catch (Exception e) {
                log.error("保存恢复记录失败（restoreId={}）: {}", restoreId, e.getMessage(), e);
            }
        }
    }

    /**
     * 确定恢复状态
     */
    private RestoreRecord.RestoreStatus determineRestoreStatus(RestoreRecord record) {
        int successCount = 0;
        int totalCount = 0;

        if (record.getDatabaseSuccess() != null && record.getDatabaseSuccess()) successCount++;
        if (record.getRedisSuccess() != null && record.getRedisSuccess()) successCount++;
        if (record.getStorageSuccess() != null && record.getStorageSuccess()) successCount++;
        if (record.getTdb2Success() != null && record.getTdb2Success()) successCount++;
        if (record.getWorkspaceSuccess() != null && record.getWorkspaceSuccess()) successCount++;

        if (record.getDatabaseSuccess() != null) totalCount++;
        if (record.getRedisSuccess() != null) totalCount++;
        if (record.getStorageSuccess() != null) totalCount++;
        if (record.getTdb2Success() != null) totalCount++;
        if (record.getWorkspaceSuccess() != null) totalCount++;

        if (successCount == 0) return RestoreRecord.RestoreStatus.FAILED;
        if (successCount == totalCount) return RestoreRecord.RestoreStatus.SUCCESS;
        return RestoreRecord.RestoreStatus.PARTIAL;
    }

    /**
     * 解压 ZIP 文件
     */
    private void unzipFile(Path zipFile, Path targetDir) throws IOException {
        // 规范化目标目录，防止 Zip Slip 攻击
        Path normalizedTargetDir = targetDir.toAbsolutePath().normalize();
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(
                new FileInputStream(zipFile.toFile()))) {
            java.util.zip.ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                Path entryPath = normalizedTargetDir.resolve(entry.getName()).normalize();
                // 防止 Zip Slip：确保解压路径在目标目录内
                if (!entryPath.startsWith(normalizedTargetDir)) {
                    log.warn("拒绝 Zip Slip 攻击: entry={}, resolvedPath={}, targetDir={}",
                            entry.getName(), entryPath, normalizedTargetDir);
                    zis.closeEntry();
                    continue;
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(entryPath);
                } else {
                    Files.createDirectories(entryPath.getParent());
                    Files.copy(zis, entryPath, StandardCopyOption.REPLACE_EXISTING);
                }
                zis.closeEntry();
            }
        }
    }

    private void restoreDatabase(Path sqlFile) throws Exception {
        String host = "localhost";
        int port = 5432;
        String dbName = "ontomind";

        if (datasourceUrl.contains("postgresql://")) {
            String[] parts = datasourceUrl.split("//")[1].split("/");
            String[] hostPort = parts[0].split(":");
            host = hostPort[0];
            if (hostPort.length > 1) {
                port = Integer.parseInt(hostPort[1].split(",")[0]);
            }
            if (parts.length > 1) {
                dbName = parts[1].split("\\?")[0];
            }
        }

        // 1) 先清空 public schema 再重建（干净环境）。旧数据若保留，pg_dump 的 COPY 会撞主键、
        //    因 COPY 原子性整段回滚，且 psql 默认「遇错继续」导致部分表没导入却仍报成功——这是丢数据根因。
        ProcessBuilder dropPb = new ProcessBuilder(
                "psql",
                "-q",
                "-h", host,
                "-p", String.valueOf(port),
                "-U", datasourceUsername,
                "-d", dbName,
                "-v", "ON_ERROR_STOP=1",
                "-c", "DROP SCHEMA public CASCADE; CREATE SCHEMA public;"
        );
        dropPb.environment().put("PGPASSWORD", datasourcePassword);
        StringBuilder dropOutput = new StringBuilder();
        int dropExit = runProcess(dropPb, dropOutput);
        if (dropExit != 0) {
            throw new RuntimeException("清空数据库 schema 失败: " + dropOutput.toString());
        }

        // 2) 恢复数据库。-q 静默模式防止输出过多死锁；-v ON_ERROR_STOP=1 让任何 SQL 错误立即终止并报错。
        //    先过滤掉高版本 pg_dump 特有的 SET transaction_timeout 行，兼容「高版本备份 → 低版本恢复」跨版本场景。
        Path filteredSql = null;
        try {
            filteredSql = filterPostgresDump(sqlFile);
            ProcessBuilder pb = new ProcessBuilder(
                    "psql",
                    "-q",
                    "-h", host,
                    "-p", String.valueOf(port),
                    "-U", datasourceUsername,
                    "-d", dbName,
                    "-v", "ON_ERROR_STOP=1",
                    "-f", filteredSql.toString()
            );
            pb.environment().put("PGPASSWORD", datasourcePassword);

            StringBuilder output = new StringBuilder();
            int exitCode = runProcess(pb, output);

            if (exitCode != 0) {
                throw new RuntimeException("psql 恢复失败: " + output.toString());
            }
        } finally {
            if (filteredSql != null) {
                try { Files.deleteIfExists(filteredSql); } catch (IOException e) { log.warn("清理过滤后的 SQL 临时文件失败", e); }
            }
        }

        // 3) 数据库已还原，重新跑 Flyway 补齐「备份点之后新增」的迁移（如 V64 的 workspace_success 列）。
        //    线上恢复是在运行中的服务里回放 pg_dump（含 flyway_schema_history），服务不重启，
        //    Flyway 不会自动重跑，导致备份之后新增的迁移漏掉 → 实体字段对应列缺失（历史记录 500 根因）。
        //    幂等安全：已应用的迁移会被跳过，只补齐增量。
        flyway.ifPresent(fw -> {
            try {
                fw.migrate();
                log.info("数据库恢复后 Flyway 增量迁移已补齐");
            } catch (Exception e) {
                log.error("数据库恢复后 Flyway 增量迁移失败（不影响数据恢复，列由启动兜底补齐）: {}", e.getMessage(), e);
            }
        });
    }

    /**
     * PostgreSQL 17 的 pg_dump 会在导出 SQL 头部写入 `SET transaction_timeout = 0;`，
     * 而 17 以下的 PostgreSQL 不认识该参数，psql 回放时直接报
     * "unrecognized configuration parameter \"transaction_timeout\""，导致数据库恢复失败。
     * 这里对 SQL 做一次流式过滤，剔除 transaction_timeout 相关 SET 行后再回放。
     */
    private Path filterPostgresDump(Path sqlFile) throws IOException {
        Path filtered = Files.createTempFile("ontomind_db_restore_filtered_", ".sql");
        try (BufferedReader reader = Files.newBufferedReader(sqlFile, StandardCharsets.UTF_8);
             BufferedWriter writer = Files.newBufferedWriter(filtered, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().startsWith("SET transaction_timeout")) {
                    continue; // 跳过低版本不认识的参数
                }
                writer.write(line);
                writer.newLine();
            }
        }
        return filtered;
    }

    /**
     * 恢复 Redis 数据
     * 通过复制 RDB 文件到 Redis 数据目录并触发重载
     */
    /**
     * 构建 redis-cli 命令，指向经 Sentinel 解析出的当前 master（单机直连 redis.host），
     * 仅当密码非空时才传递 -a 参数，避免空密码导致后续参数（如 --rdb）被误解析为密码。
     */
    private List<String> buildRedisCliCommand(String... subCommand) {
        return redisCli.buildCommand(subCommand);
    }

    private void restoreRedis(Path rdbFile) throws Exception {
        if (redisDataPath == null || redisDataPath.isBlank()) {
            log.warn("REDIS_DATA_PATH 未配置，跳过 Redis 恢复");
            return;
        }

        Path targetDir = Paths.get(redisDataPath);
        if (!Files.exists(targetDir)) {
            throw new RuntimeException("Redis 数据目录不存在: " + redisDataPath);
        }

        // 1. 校验备份 RDB 有效性（非空 + REDIS 魔数），避免用损坏/空文件覆盖现有数据
        long rdbSize = Files.size(rdbFile);
        if (rdbSize == 0) {
            throw new RuntimeException("备份的 Redis RDB 文件为空，拒绝覆盖现有数据: " + rdbFile);
        }
        try (InputStream in = new BufferedInputStream(Files.newInputStream(rdbFile))) {
            byte[] magic = new byte[5];
            int read = in.read(magic);
            if (read < 5 || !"REDIS".equals(new String(magic, 0, read, StandardCharsets.US_ASCII))) {
                throw new RuntimeException("备份的 Redis RDB 文件魔数校验失败，拒绝覆盖现有数据: " + rdbFile);
            }
        }

        // 2. 先复制到 dump.rdb（覆盖前先备份现有 dump.rdb，失败可回滚，避免「先 FLUSHALL 再复制失败」丢数据）
        Path targetRdb = targetDir.resolve("dump.rdb");
        Path existingBackup = targetDir.resolve("dump.rdb.bak");
        boolean hadExisting = Files.exists(targetRdb);
        if (hadExisting) {
            try {
                Files.copy(targetRdb, existingBackup, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                log.warn("备份现有 dump.rdb 失败（继续恢复）: {}", e.getMessage());
            }
        }
        try {
            Files.copy(rdbFile, targetRdb, StandardCopyOption.REPLACE_EXISTING);
            log.info("已复制 Redis RDB 文件到: {}", targetRdb);
        } catch (IOException e) {
            // 覆盖失败则回滚，避免留下半截 dump.rdb 导致重启后 Redis 数据损坏
            if (hadExisting) {
                try { Files.copy(existingBackup, targetRdb, StandardCopyOption.REPLACE_EXISTING); } catch (IOException ignored) {}
            }
            throw new RuntimeException("复制 Redis RDB 文件失败: " + e.getMessage(), e);
        }

        // 3. 触发内存重载：DEBUG RELOAD NOSAVE 直接从磁盘 RDB 加载进内存（rdbLoad 内部先清空数据集），无需先 FLUSHALL。
        //    重载失败时磁盘 dump.rdb 已就位，重启 Redis 后仍会自动加载，不会丢数据。
        ProcessBuilder reloadPb = new ProcessBuilder(buildRedisCliCommand("DEBUG", "RELOAD", "NOSAVE"));
        StringBuilder reloadOutput = new StringBuilder();
        int reloadExit = runProcess(reloadPb, reloadOutput);
        if (reloadExit != 0) {
            log.warn("Redis 内存热重载失败（exit={}），磁盘 RDB 已就位。{}", reloadExit, reloadOutput.toString().trim());
        } else {
            log.info("Redis 内存重载成功（DEBUG RELOAD NOSAVE）");
        }

        // 4. 同步 AOF：Redis 配置了 appendonly yes，重启时会优先加载 AOF；若不重写 AOF，
        //    恢复后的数据会在下次重启时被旧 AOF 覆盖丢失。BGREWRITEAOF 基于当前内存重写 AOF。
        ProcessBuilder aofPb = new ProcessBuilder(buildRedisCliCommand("BGREWRITEAOF"));
        StringBuilder aofOutput = new StringBuilder();
        int aofExit = runProcess(aofPb, aofOutput);
        if (aofExit != 0) {
            log.warn("Redis AOF 重写触发失败（exit={}）。重启前请手动执行 BGREWRITEAOF，避免旧 AOF 覆盖恢复数据。{}",
                    aofExit, aofOutput.toString().trim());
        } else {
            log.info("Redis AOF 重写已触发（BGREWRITEAOF），重启后 AOF 与恢复数据一致");
        }

        // 5. 清理备份文件
        if (hadExisting) {
            try { Files.deleteIfExists(existingBackup); } catch (IOException ignored) {}
        }
    }

    @Override
    public Page<RestoreRecord> getRestoreRecords(Pageable pageable) {
        return restoreRecordRepository.findByOrderByStartTimeDesc(pageable);
    }

    @Override
    public List<String> getLocalBackupFiles() {
        List<String> backupFiles = new ArrayList<>();
        String backupDir = getBackupDirectory();

        try {
            Path backupPath = Paths.get(backupDir);
            if (!Files.exists(backupPath)) {
                return backupFiles;
            }

            try (var stream = Files.list(backupPath)) {
                stream
                    .filter(p -> p.getFileName().toString().endsWith(".zip") ||
                                 Files.isDirectory(p) && p.getFileName().toString().startsWith("backup_"))
                    .sorted((a, b) -> {
                        // 按修改时间倒序排列
                        try {
                            return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a));
                        } catch (IOException e) {
                            return 0;
                        }
                    })
                    .forEach(p -> backupFiles.add(p.toString()));
            }
        } catch (IOException e) {
            log.error("获取本地备份文件列表失败", e);
        }

        return backupFiles;
    }

    @Override
    @Transactional
    public void deleteRestoreRecord(String id) {
        restoreRecordRepository.deleteById(id);
    }
}
