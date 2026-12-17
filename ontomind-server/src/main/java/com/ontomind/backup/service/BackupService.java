package com.ontomind.backup.service;

import com.ontomind.backup.dto.BackupConfigRequest;
import com.ontomind.backup.dto.BackupStatsResponse;
import com.ontomind.backup.model.BackupConfig;
import com.ontomind.backup.model.BackupRecord;
import com.ontomind.backup.model.RestoreRecord;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Optional;

/**
 * 备份服务接口
 */
public interface BackupService {

    /**
     * 获取当前备份配置
     */
    Optional<BackupConfig> getConfig();

    /**
     * 保存备份配置
     */
    BackupConfig saveConfig(BackupConfigRequest request);

    /**
     * 手动执行备份（异步执行，立即返回备份记录ID）
     * @param userId 执行用户ID
     * @return 备份记录ID
     */
    String executeManualBackup(String userId);

    /**
     * 取消正在执行的备份任务（异步任务在组件步骤间检查取消标志后中断并清理半成品）。
     * @param backupId 备份记录ID
     * @return 是否成功发出取消请求（任务不存在或已结束时返回 false）
     */
    boolean cancelBackup(String backupId);

    /**
     * 执行定时备份（由调度器调用）
     */
    void executeScheduledBackup();

    /**
     * 当前是否有备份任务正在执行（供压缩整理等后台任务协调，备份期间跳过）
     */
    boolean isBackupRunning();

    /**
     * 获取备份记录列表
     */
    Page<BackupRecord> getBackupRecords(Pageable pageable);

    /**
     * 获取备份记录详情
     */
    Optional<BackupRecord> getBackupRecord(String id);

    /**
     * 删除备份记录及文件
     */
    void deleteBackupRecord(String id);

    /**
     * 清理过期备份
     */
    void cleanupExpiredBackups();

    /**
     * 获取备份统计信息
     */
    BackupStatsResponse getStats();

    /**
     * 获取可用的备份文件列表
     */
    List<BackupRecord> getAvailableBackups();

    /**
     * 从已有备份记录恢复（异步执行，立即返回恢复记录ID）
     * @param backupId 备份记录ID
     * @param userId 执行用户ID
     * @return 恢复记录ID
     */
    String restoreFromBackup(String backupId, String userId);

    /**
     * 从上传的备份文件恢复（异步执行，立即返回恢复记录ID）
     * @param file 上传的备份文件
     * @param userId 执行用户ID
     * @return 恢复记录ID
     */
    String restoreFromUploadedFile(MultipartFile file, String userId);

    /**
     * 从本地备份目录恢复（异步执行，立即返回恢复记录ID）
     * @param filePath 本地备份文件路径
     * @param userId 执行用户ID
     * @return 恢复记录ID
     */
    String restoreFromLocalFile(String filePath, String userId);

    /**
     * 获取恢复记录列表
     */
    Page<RestoreRecord> getRestoreRecords(Pageable pageable);

    /**
     * 获取备份目录下的可用备份文件
     */
    List<String> getLocalBackupFiles();

    /**
     * 删除恢复记录
     */
    void deleteRestoreRecord(String id);

    /**
     * SSE 流式订阅恢复进度
     * @param restoreId 恢复记录ID
     */
    SseEmitter streamRestoreProgress(String restoreId);

    /**
     * SSE 流式订阅备份进度
     * @param backupId 备份记录ID
     */
    SseEmitter streamBackupProgress(String backupId);

    /**
     * 下载备份文件到输出流（按 storage_type 分流：本地文件 / MinIO 单对象 / 分组件前缀打包）。
     * @param id 备份记录ID
     * @param out 输出流
     */
    void downloadBackup(String id, OutputStream out) throws IOException;
}