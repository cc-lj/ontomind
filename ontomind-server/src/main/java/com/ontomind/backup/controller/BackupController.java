package com.ontomind.backup.controller;

import com.ontomind.backup.dto.BackupConfigRequest;
import com.ontomind.backup.dto.BackupStatsResponse;
import com.ontomind.backup.model.BackupConfig;
import com.ontomind.backup.model.BackupRecord;
import com.ontomind.backup.model.RestoreRecord;
import com.ontomind.backup.service.BackupService;
import com.ontomind.common.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 系统备份管理控制器
 */
@Slf4j
@Tag(name = "备份恢复管理", description = "系统备份与恢复管理接口")
@RestController
@RequestMapping("/api/v1/system/backup")
@RequiredArgsConstructor
public class BackupController {

    private final BackupService backupService;

    @Operation(summary = "获取备份配置")
    @GetMapping("/config")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<BackupConfig> getConfig() {
        Optional<BackupConfig> config = backupService.getConfig();
        return Result.success(config.orElse(null));
    }

    @Operation(summary = "保存备份配置")
    @PostMapping("/config")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<BackupConfig> saveConfig(@RequestBody BackupConfigRequest request) {
        BackupConfig config = backupService.saveConfig(request);
        return Result.success(config);
    }

    @Operation(summary = "手动执行备份（异步，返回备份记录ID）")
    @PostMapping("/execute")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, String>> executeBackup() {
        String userId = "admin"; // TODO: 从 SecurityContext 获取实际用户ID
        String backupId = backupService.executeManualBackup(userId);
        return Result.success(Map.of("backupId", backupId));
    }

    @Operation(summary = "取消正在执行的备份任务")
    @PostMapping("/cancel/{backupId}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Boolean> cancelBackup(@PathVariable String backupId) {
        boolean cancelled = backupService.cancelBackup(backupId);
        return Result.success(cancelled);
    }

    @Operation(summary = "获取备份统计信息")
    @GetMapping("/stats")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<BackupStatsResponse> getStats() {
        BackupStatsResponse stats = backupService.getStats();
        return Result.success(stats);
    }

    @Operation(summary = "获取备份记录列表")
    @GetMapping("/records")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Page<BackupRecord>> getRecords(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        Pageable pageable = PageRequest.of(page, size);
        Page<BackupRecord> records = backupService.getBackupRecords(pageable);
        return Result.success(records);
    }

    @Operation(summary = "获取备份记录详情")
    @GetMapping("/records/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<BackupRecord> getRecord(@PathVariable String id) {
        Optional<BackupRecord> record = backupService.getBackupRecord(id);
        return Result.success(record.orElse(null));
    }

    @Operation(summary = "删除备份记录")
    @DeleteMapping("/records/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> deleteRecord(@PathVariable String id) {
        backupService.deleteBackupRecord(id);
        return Result.success(null);
    }

    @Operation(summary = "批量删除备份记录")
    @PostMapping("/records/batch-delete")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public Result<Void> batchDeleteRecords(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的备份记录");
        }
        for (String id : ids) {
            backupService.deleteBackupRecord(id);
        }
        return Result.success(null);
    }

    @Operation(summary = "获取可用备份列表（用于恢复）")
    @GetMapping("/available")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<List<BackupRecord>> getAvailableBackups() {
        List<BackupRecord> backups = backupService.getAvailableBackups();
        return Result.success(backups);
    }

    @Operation(summary = "从已有备份恢复（异步，返回恢复记录ID）")
    @PostMapping("/restore/{backupId}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, String>> restoreFromBackup(@PathVariable String backupId) {
        String userId = "admin";
        String restoreId = backupService.restoreFromBackup(backupId, userId);
        return Result.success(Map.of("restoreId", restoreId));
    }

    @Operation(summary = "SSE流式订阅恢复进度")
    @GetMapping(value = "/restore/stream/{restoreId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public SseEmitter streamRestoreProgress(@PathVariable String restoreId) {
        return backupService.streamRestoreProgress(restoreId);
    }

    @Operation(summary = "SSE流式订阅备份进度")
    @GetMapping(value = "/stream/{backupId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public SseEmitter streamBackupProgress(@PathVariable String backupId) {
        return backupService.streamBackupProgress(backupId);
    }

    @Operation(summary = "从上传文件恢复（异步，返回恢复记录ID）")
    @PostMapping("/restore/upload")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, String>> restoreFromUpload(@RequestParam("file") MultipartFile file) {
        String userId = "admin"; // TODO: 从 SecurityContext 获取实际用户ID
        String restoreId = backupService.restoreFromUploadedFile(file, userId);
        return Result.success(Map.of("restoreId", restoreId));
    }

    @Operation(summary = "从本地备份文件恢复（异步，返回恢复记录ID）")
    @PostMapping("/restore/local")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, String>> restoreFromLocal(@RequestParam("filePath") String filePath) {
        String userId = "admin"; // TODO: 从 SecurityContext 获取实际用户ID
        String restoreId = backupService.restoreFromLocalFile(filePath, userId);
        return Result.success(Map.of("restoreId", restoreId));
    }

    @Operation(summary = "获取恢复记录列表")
    @GetMapping("/restore/records")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Page<RestoreRecord>> getRestoreRecords(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        Pageable pageable = PageRequest.of(page, size);
        Page<RestoreRecord> records = backupService.getRestoreRecords(pageable);
        return Result.success(records);
    }

    @Operation(summary = "获取本地备份目录下的可用文件")
    @GetMapping("/local-files")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<List<String>> getLocalBackupFiles() {
        List<String> files = backupService.getLocalBackupFiles();
        return Result.success(files);
    }

    @Operation(summary = "删除恢复记录")
    @DeleteMapping("/restore/records/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> deleteRestoreRecord(@PathVariable String id) {
        backupService.deleteRestoreRecord(id);
        return Result.success(null);
    }

    @Operation(summary = "批量删除恢复记录")
    @PostMapping("/restore/records/batch-delete")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public Result<Void> batchDeleteRestoreRecords(@RequestBody List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Result.error("请选择要删除的恢复记录");
        }
        for (String id : ids) {
            backupService.deleteRestoreRecord(id);
        }
        return Result.success(null);
    }

    @Operation(summary = "下载备份文件")
    @GetMapping("/download/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public void downloadBackup(@PathVariable String id, HttpServletResponse response) throws IOException {
        Optional<BackupRecord> recordOpt = backupService.getBackupRecord(id);
        if (recordOpt.isEmpty()) {
            log.warn("备份记录不存在: {}", id);
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":404,\"message\":\"备份记录不存在\"}");
            return;
        }

        BackupRecord record = recordOpt.get();
        if (record.getFileName() == null) {
            log.warn("备份文件名称为空: {}", id);
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":404,\"message\":\"备份文件名称为空\"}");
            return;
        }

        // RFC 5987：filename* 用 UTF-8 编码，兼容中文文件名；
        // 同时给一个 ASCII 兜底 filename，避免旧浏览器解析失败。
        String rawFileName = record.getFileName();
        String asciiFallback = rawFileName.replaceAll("[^\\x20-\\x7E]", "_");
        String encodedFileName = URLEncoder.encode(rawFileName, StandardCharsets.UTF_8);
        response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + asciiFallback + "\"; filename*=UTF-8''" + encodedFileName);

        // MinIO 单 zip 对象备份：已知精确大小，设置 Content-Length 让浏览器显示进度并检测截断。
        // （分组件前缀格式是边读边打包，大小未知，不能设；本地文件不在本分支。）
        if (record.getStorageType() == BackupRecord.StorageType.MINIO
                && record.getStoragePath() != null && record.getStoragePath().endsWith(".zip")
                && record.getFileSize() != null && record.getFileSize() > 0) {
            response.setContentLengthLong(record.getFileSize());
        }

        // 按 storage_type 分流：本地文件 / MinIO 单对象 / 分组件前缀打包。
        // 注意：不要把 response.getOutputStream() 放进 try-with-resources 关闭——
        // 分组件 zip 打包内部用 finish() 结束 zip 但保留响应流，由这里统一 flush。
        OutputStream out = response.getOutputStream();
        try {
            backupService.downloadBackup(id, out);
            out.flush();
        } catch (Exception e) {
            if (response.isCommitted()) {
                // 流式响应已开始发送，中途失败多半是客户端断开（关页面/网络中断），降级为 warn
                log.warn("备份下载流式中断: id={}, msg={}", id, e.getMessage());
            } else {
                log.error("备份文件下载失败: {}", id, e);
                response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"code\":500,\"message\":\"备份文件下载失败: " + e.getMessage() + "\"}");
            }
        }
    }
}
