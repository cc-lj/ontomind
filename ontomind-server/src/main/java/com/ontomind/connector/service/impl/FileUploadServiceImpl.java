package com.ontomind.connector.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ontomind.common.util.CsvCharsetDetector;
import com.ontomind.common.util.ExcelStreamReader;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.connector.model.FileUpload;
import com.ontomind.connector.model.Folder;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.repository.FileUploadRepository;
import com.ontomind.connector.repository.FolderRepository;
import com.ontomind.connector.service.FileUploadService;
import com.ontomind.connector.storage.StorageException;
import com.ontomind.connector.storage.StorageStrategy;
import com.ontomind.connector.storage.StorageStrategyFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.poi.ss.usermodel.*;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 文件上传服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileUploadServiceImpl implements FileUploadService {

    private final FileUploadRepository fileUploadRepository;
    private final ObjectMapper objectMapper;
    private final StorageStrategyFactory storageStrategyFactory;
    private final FolderRepository folderRepository;

    @Value("${file.upload.dir:./uploads}")
    private String uploadDir;

    @Value("${mcp.platform-service-url:http://ontomind-mcp:8101}")
    private String mcpPlatformServiceUrl;

    /** chat 工作区文件的 MinIO 顶层前缀（与 ontomind-mcp chat_syncer.CHAT_DIR 一致） */
    private static final String CHAT_STORAGE_PREFIX = "AI生成文件/";

    @Override
    @Transactional
    public FileUpload uploadFile(MultipartFile file, String tenantId, String configJson, boolean autoRenameOnConflict) {
        try {
            // 根目录统一归一为 default，避免空/斜杠别名导致查重、入库目录与前端目录展示不一致
            if (tenantId == null || tenantId.isBlank() || "/".equals(tenantId)) {
                tenantId = "default";
            }
            // 安全检查：拒绝路径穿越攻击（tenantId 作为文件夹路径使用）
            validateTenantId(tenantId);

            // 验证文件
            if (file.isEmpty()) {
                throw new BusinessException("上传的文件为空");
            }

            String originalFilename = file.getOriginalFilename();
            if (originalFilename == null || originalFilename.trim().isEmpty()) {
                throw new BusinessException("文件名不能为空");
            }

            // 同一目录下不允许存在同名文件/文件夹（大小写不敏感）：未开启自动重命名则报冲突，开启则自动追加序号
            String resolvedFilename = originalFilename;
            if (filenameExists(tenantId, originalFilename, null)) {
                if (!autoRenameOnConflict) {
                    throw new BusinessException(409, "当前目录已存在同名文件或文件夹：" + originalFilename);
                }
                resolvedFilename = generateAvailableFilename(tenantId, originalFilename);
                log.info("同名文件自动重命名: {} -> {} (tenantId={})", originalFilename, resolvedFilename, tenantId);
            }

            // 确定文件类型
            String fileType = determineFileType(resolvedFilename);
            String filename = generateUniqueFilename(resolvedFilename);

            // 使用存储策略上传文件
            StorageStrategy storageStrategy;
            try {
                if (configJson != null && !configJson.trim().isEmpty()) {
                    JsonNode configNode = objectMapper.readTree(configJson);
                    JsonNode storageTypeNode = configNode.path("storageType");
                    if (!storageTypeNode.isMissingNode() && !storageTypeNode.asText().isEmpty()) {
                        storageStrategy = storageStrategyFactory.getStrategy(storageTypeNode.asText());
                    } else {
                        storageStrategy = storageStrategyFactory.getDefaultStrategy();
                    }
                } else {
                    storageStrategy = storageStrategyFactory.getDefaultStrategy();
                }
            } catch (Exception e) {
                log.warn("解析configJson失败，使用默认存储策略", e);
                storageStrategy = storageStrategyFactory.getDefaultStrategy();
            }

            // 自动补建父文件夹链，使上传的文件在「非结构化数据管理」目录树中可见
            ensureParentFolders(tenantId, FileUpload.StorageType.valueOf(storageStrategy.getType().name()));

            Map<String, String> metadata = new HashMap<>();
            metadata.put("original-filename", resolvedFilename);
            metadata.put("tenant-id", tenantId);
            metadata.put("content-type", file.getContentType());

            String storagePath = storageStrategy.uploadFile(file, tenantId, metadata);

            // 创建文件上传记录
            FileUpload fileUpload = FileUpload.builder()
                    .tenantId(tenantId)
                    .filename(filename)
                    .originalFilename(resolvedFilename)
                    .fileType(fileType)
                    .fileSize(file.getSize())
                    .filePath(storagePath) // 存储路径（对象名称或文件路径）
                    .storageType(FileUpload.StorageType.valueOf(storageStrategy.getType().name()))
                    .storagePath(storagePath)
                    .configJson(configJson)
                    .status(FileUpload.UploadStatus.COMPLETED)
                    .build();

            FileUpload saved;
            try {
                saved = fileUploadRepository.saveAndFlush(fileUpload);
            } catch (org.springframework.dao.DataIntegrityViolationException e) {
                if (isUniqueNameViolation(e)) {
                    // 并发竞态兜底：数据库唯一索引 uq_tm_file_upload_tenant_lower_name 拦截同名插入，清理刚上传的物理对象
                    try {
                        storageStrategy.deleteFile(storagePath);
                    } catch (Exception ignored) {
                        // best-effort 清理
                    }
                    throw new BusinessException(409, "当前目录已存在同名文件或文件夹：" + resolvedFilename);
                }
                throw e;
            }
            log.info("文件上传成功: {} -> {}", resolvedFilename, saved.getId());

            return saved;
        } catch (BusinessException e) {
            throw e;
        } catch (StorageException e) {
            log.error("文件存储失败", e);
            throw new BusinessException("文件存储失败: " + e.getMessage());
        } catch (Exception e) {
            log.error("文件上传处理失败", e);
            throw new BusinessException("文件上传处理失败: " + e.getMessage());
        }
    }

    /** 唯一约束索引名（与 V180 迁移脚本保持一致） */
    private static final String UNIQUE_NAME_INDEX = "uq_tm_file_upload_tenant_lower_name";

    /**
     * 校验同一目录（tenantId 即目录路径）下名称唯一（大小写不敏感，文件名与文件夹名互斥）。
     * 根目录历史上可能存在 "default" 与 "/" 两种别名，统一都查。
     *
     * @param excludeId 重命名时排除记录自身，上传传 null
     */
    private void validateFilenameUnique(String tenantId, String filename, String excludeId) {
        if (filenameExists(tenantId, filename, excludeId)) {
            throw new BusinessException(409, "当前目录已存在同名文件或文件夹：" + filename);
        }
    }

    private boolean filenameExists(String tenantId, String filename, String excludeId) {
        if (fileRecordExists(tenantId, filename, excludeId)) {
            return true;
        }
        if (isRootDir(tenantId) && fileRecordExists("/", filename, excludeId)) {
            return true;
        }
        // 同级文件夹同名冲突（大小写不敏感）：目录下不能同时存在同名文件与文件夹
        String dirPath = isRootDir(tenantId) ? "/" : tenantId;
        String folderPath = "/".equals(dirPath) ? "/" + filename : dirPath + "/" + filename;
        return folderRepository.existsByPathIgnoreCase(folderPath);
    }

    private boolean fileRecordExists(String tenantId, String filename, String excludeId) {
        return excludeId == null
                ? fileUploadRepository.existsByTenantIdAndOriginalFilenameIgnoreCase(tenantId, filename)
                : fileUploadRepository.existsByTenantIdAndOriginalFilenameIgnoreCaseAndIdNot(tenantId, filename, excludeId);
    }

    private static boolean isUniqueNameViolation(Throwable e) {
        Throwable cause = e;
        while (cause != null) {
            String msg = cause.getMessage();
            if (msg != null && msg.contains(UNIQUE_NAME_INDEX)) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * 为同名文件生成可用名称：名称_1.扩展名、名称_2.扩展名…（跳过已被占用的名称，长度不超过 500）
     */
    private String generateAvailableFilename(String tenantId, String filename) {
        String base = filename;
        String ext = "";
        int dotIndex = filename.lastIndexOf('.');
        if (dotIndex > 0) {
            base = filename.substring(0, dotIndex);
            ext = filename.substring(dotIndex);
        }
        for (int seq = 1; ; seq++) {
            String suffix = "_" + seq;
            int maxBaseLen = 500 - ext.length() - suffix.length();
            String candidateBase = base.length() > maxBaseLen
                    ? base.substring(0, Math.max(1, maxBaseLen)) : base;
            String candidate = candidateBase + suffix + ext;
            if (!filenameExists(tenantId, candidate, null)) {
                return candidate;
            }
        }
    }

    private static boolean isRootDir(String tenantId) {
        return tenantId == null || tenantId.isBlank() || "default".equals(tenantId) || "/".equals(tenantId);
    }

    @Override
    public FileUpload getFileUpload(String id) {
        return fileUploadRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("文件上传记录不存在: " + id));
    }

    @Override
    public List<FileUpload> listFileUploads(String tenantId) {
        return fileUploadRepository.findByTenantId(tenantId);
    }

    @Override
    public List<FileUpload> listFileUploads(String tenantId, String storageType) {
        if (storageType == null || storageType.isBlank()) {
            return listFileUploads(tenantId);
        }
        try {
            FileUpload.StorageType st = FileUpload.StorageType.valueOf(storageType.toUpperCase());
            return fileUploadRepository.findByTenantIdAndStorageType(tenantId, st);
        } catch (IllegalArgumentException e) {
            log.warn("无效的存储类型参数: {}, 返回全部文件", storageType);
            return listFileUploads(tenantId);
        }
    }

    @Override
    public org.springframework.data.domain.Page<FileUpload> listFileUploads(
            String tenantId, String storageType, org.springframework.data.domain.Pageable pageable) {
        if (storageType == null || storageType.isBlank()) {
            return fileUploadRepository.findByTenantId(tenantId, pageable);
        }
        try {
            FileUpload.StorageType st = FileUpload.StorageType.valueOf(storageType.toUpperCase());
            return fileUploadRepository.findByTenantIdAndStorageType(tenantId, st, pageable);
        } catch (IllegalArgumentException e) {
            log.warn("无效的存储类型参数: {}, 返回全部文件", storageType);
            return fileUploadRepository.findByTenantId(tenantId, pageable);
        }
    }

    @Override
    public List<FileUpload> listAllCompletedFileUploads() {
        List<FileUpload> files = fileUploadRepository.findByStatus(FileUpload.UploadStatus.COMPLETED);
        log.info("listAllCompletedFileUploads 返回 {} 个文件", files.size());
        // 打印 tenantId 分布
        Map<String, Long> tenantCount = new HashMap<>();
        files.forEach(f -> {
            String key = f.getTenantId() != null ? f.getTenantId() : "null";
            tenantCount.put(key, tenantCount.getOrDefault(key, 0L) + 1);
        });
        log.info("tenantId 分布: {}", tenantCount);
        return files;
    }

    @Override
    public List<FileUpload> listAllCompletedFileUploads(String storageType) {
        if (storageType == null || storageType.isBlank()) {
            return listAllCompletedFileUploads();
        }
        try {
            FileUpload.StorageType st = FileUpload.StorageType.valueOf(storageType.toUpperCase());
            List<FileUpload> files = fileUploadRepository.findByStatusAndStorageType(FileUpload.UploadStatus.COMPLETED, st);
            log.info("listAllCompletedFileUploads(storageType={}) 返回 {} 个文件", storageType, files.size());
            return files;
        } catch (IllegalArgumentException e) {
            log.warn("无效的存储类型参数: {}, 返回全部已完成文件", storageType);
            return listAllCompletedFileUploads();
        }
    }

    @Override
    @Transactional
    public FileUpload updateFileContent(String id, String content) {
        if (content == null) {
            throw new BusinessException("文件内容不能为空");
        }

        FileUpload fileUpload = getFileUpload(id);

        // 获取存储策略
        StorageStrategy storageStrategy;
        if (fileUpload.getStorageType() != null) {
            storageStrategy = storageStrategyFactory.getStrategy(
                    StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        } else {
            storageStrategy = storageStrategyFactory.getDefaultStrategy();
        }

        try {
            byte[] contentBytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String contentType = determineContentTypeForEdit(fileUpload.getOriginalFilename());
            storageStrategy.overwriteFile(fileUpload.getStoragePath(), contentBytes, contentType);

            // 更新文件大小
            fileUpload.setFileSize((long) contentBytes.length);
            FileUpload saved = fileUploadRepository.save(fileUpload);
            log.info("文件内容更新成功: id={}, filename={}, newSize={}", id, fileUpload.getOriginalFilename(), contentBytes.length);
            return saved;
        } catch (StorageException e) {
            log.error("文件内容更新失败: id={}", id, e);
            throw new BusinessException("文件内容更新失败: " + e.getMessage());
        }
    }

    /**
     * 根据文件名推断 Content-Type（用于在线编辑保存）
     */
    private String determineContentTypeForEdit(String filename) {
        if (filename == null) return "text/plain; charset=utf-8";
        String lower = filename.toLowerCase();
        if (lower.endsWith(".json")) return "application/json; charset=utf-8";
        if (lower.endsWith(".xml")) return "application/xml; charset=utf-8";
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html; charset=utf-8";
        if (lower.endsWith(".css")) return "text/css; charset=utf-8";
        if (lower.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (lower.endsWith(".csv")) return "text/csv; charset=utf-8";
        if (lower.endsWith(".yaml") || lower.endsWith(".yml")) return "text/yaml; charset=utf-8";
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) return "text/markdown; charset=utf-8";
        if (lower.endsWith(".sql")) return "text/x-sql; charset=utf-8";
        return "text/plain; charset=utf-8";
    }

    @Override
    @Transactional
    public FileUpload renameFileUpload(String id, String newName) {
        if (newName == null || newName.isBlank()) {
            throw new BusinessException("文件名不能为空");
        }
        if (newName.contains("/") || newName.contains("\\")) {
            throw new BusinessException("文件名不能包含路径分隔符");
        }

        FileUpload fileUpload = getFileUpload(id);
        String oldName = fileUpload.getOriginalFilename();

        if (newName.equals(oldName)) {
            return fileUpload;
        }

        // 重命名后不能与同目录下其它文件/文件夹同名（大小写不敏感）
        validateFilenameUnique(fileUpload.getTenantId(), newName, id);

        // 如果扩展名变化，重新检测文件类型
        String oldExt = getExtension(oldName);
        String newExt = getExtension(newName);
        if (newExt != null && !newExt.equals(oldExt)) {
            String newFileType = determineFileType(newName);
            fileUpload.setFileType(newFileType);
        }

        fileUpload.setOriginalFilename(newName);
        FileUpload saved;
        try {
            saved = fileUploadRepository.saveAndFlush(fileUpload);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            if (isUniqueNameViolation(e)) {
                throw new BusinessException(409, "当前目录已存在同名文件或文件夹：" + newName);
            }
            throw e;
        }
        log.info("文件重命名成功: id={}, {} -> {}", id, oldName, newName);
        return saved;
    }

    @Override
    @Transactional
    public FileUpload updateStorageLocation(String id, String storagePath, FileUpload.StorageType storageType, String folderPath) {
        if (storagePath == null || storagePath.isBlank()) {
            throw new BusinessException("存储路径不能为空");
        }
        FileUpload fileUpload = getFileUpload(id);
        String oldPath = fileUpload.getStoragePath();
        String oldFolder = fileUpload.getTenantId();
        fileUpload.setStoragePath(storagePath);
        if (storageType != null) {
            fileUpload.setStorageType(storageType);
        }
        // 文件管理器用 tenant_id 承载目录路径（与上传到文件夹时的约定一致）
        if (folderPath != null && !folderPath.isBlank()) {
            fileUpload.setTenantId(folderPath);
        }
        // 目标目录下已有同名文件/文件夹时自动追加序号（如 TTL 归档多版本同源文件名迁入同一模型目录）
        String targetTenant = fileUpload.getTenantId() != null ? fileUpload.getTenantId() : "default";
        String currentName = fileUpload.getOriginalFilename();
        if (currentName != null && filenameExists(targetTenant, currentName, id)) {
            String resolvedName = generateAvailableFilename(targetTenant, currentName);
            log.info("文件迁移目录时同名自动重命名: {} -> {} (tenantId={})", currentName, resolvedName, targetTenant);
            fileUpload.setOriginalFilename(resolvedName);
        }
        FileUpload saved = fileUploadRepository.saveAndFlush(fileUpload);
        log.info("文件存储位置已更新: id={}, {} -> {}，目录 {} -> {}",
                id, oldPath, storagePath, oldFolder, fileUpload.getTenantId());
        return saved;
    }

    @Override
    @Transactional
    public FileUpload upsertArchivedFile(String originalFilename, String fileType, Long fileSize,
                                         String storagePath, String tenantId) {
        if (originalFilename == null || originalFilename.isBlank()) {
            throw new BusinessException("文件名不能为空");
        }
        if (storagePath == null || storagePath.isBlank()) {
            throw new BusinessException("存储路径不能为空");
        }
        String normalizedTenantId = (tenantId == null || tenantId.isBlank() || "/".equals(tenantId)) ? "default" : tenantId;
        String ft = (fileType == null || fileType.isBlank()) ? determineFileType(originalFilename) : fileType;
        // 自动补建 /本体模型、/本体模型/<模型名> 目录
        ensureParentFolders(normalizedTenantId, FileUpload.StorageType.MINIO);

        FileUpload existing = fileUploadRepository.findByStoragePath(storagePath).orElse(null);
        FileUpload fileUpload = existing != null ? existing : new FileUpload();
        // 系统归档同名冲突时自动追加序号，保证目录内展示名唯一
        String resolvedFilename = originalFilename;
        String excludeId = existing != null ? existing.getId() : null;
        if (filenameExists(normalizedTenantId, resolvedFilename, excludeId)) {
            resolvedFilename = generateAvailableFilename(normalizedTenantId, resolvedFilename);
            log.info("系统归档文件同名自动重命名: {} -> {} (tenantId={})", originalFilename, resolvedFilename, normalizedTenantId);
        }
        fileUpload.setTenantId(normalizedTenantId);
        fileUpload.setFilename(resolvedFilename);
        fileUpload.setOriginalFilename(resolvedFilename);
        fileUpload.setFileType(ft);
        fileUpload.setFileSize(fileSize != null ? fileSize : 0L);
        fileUpload.setFilePath(storagePath);
        fileUpload.setStorageType(FileUpload.StorageType.MINIO);
        fileUpload.setStoragePath(storagePath);
        fileUpload.setStatus(FileUpload.UploadStatus.COMPLETED);
        FileUpload saved = fileUploadRepository.save(fileUpload);
        log.info("系统归档文件已登记/更新: {} -> {} (tenantId={}, path={})",
                resolvedFilename, saved.getId(), normalizedTenantId, storagePath);
        return saved;
    }

    @Override
    @Transactional
    public FileUpload registerFile(String originalFilename, String fileType, Long fileSize,
                                   String storageType, String storagePath, String tenantId) {
        if (originalFilename == null || originalFilename.trim().isEmpty()) {
            throw new BusinessException("文件名不能为空");
        }
        if (storagePath == null || storagePath.isBlank()) {
            throw new BusinessException("存储路径不能为空");
        }
        // 幂等：同一存储路径已登记过则直接返回既有记录，避免重复登记（如技能重传/重启恢复）
        Optional<FileUpload> existing = fileUploadRepository.findByStoragePath(storagePath);
        if (existing.isPresent()) {
            log.info("Agent 生成文件已登记过，跳过重复登记: {}", storagePath);
            return existing.get();
        }
        String normalizedTenantId = (tenantId == null || tenantId.isBlank() || "/".equals(tenantId)) ? "default" : tenantId;

        // 存储类型（默认 MINIO）
        FileUpload.StorageType st = FileUpload.StorageType.MINIO;
        if (storageType != null && !storageType.isBlank()) {
            try {
                st = FileUpload.StorageType.valueOf(storageType.toUpperCase());
            } catch (IllegalArgumentException e) {
                log.warn("无效的存储类型: {}, 使用默认 MINIO", storageType);
            }
        }

        // 文件类型（默认按扩展名推断）
        String ft = (fileType == null || fileType.isBlank()) ? determineFileType(originalFilename) : fileType;

        // 确保父文件夹存在（供「非结构化数据管理」目录导航）
        ensureParentFolders(normalizedTenantId, st);

        // 系统登记同名冲突时自动追加序号，保证目录内展示名唯一
        String resolvedFilename = originalFilename;
        if (filenameExists(normalizedTenantId, resolvedFilename, null)) {
            resolvedFilename = generateAvailableFilename(normalizedTenantId, resolvedFilename);
            log.info("Agent 生成文件同名自动重命名: {} -> {} (tenantId={})", originalFilename, resolvedFilename, normalizedTenantId);
        }

        FileUpload fileUpload = FileUpload.builder()
                .tenantId(normalizedTenantId)
                .filename(resolvedFilename)
                .originalFilename(resolvedFilename)
                .fileType(ft)
                .fileSize(fileSize != null ? fileSize : 0L)
                .filePath(storagePath)
                .storageType(st)
                .storagePath(storagePath)
                .status(FileUpload.UploadStatus.COMPLETED)
                .build();

        FileUpload saved = fileUploadRepository.save(fileUpload);
        log.info("Agent 生成文件登记成功: {} -> {} (tenantId={}, path={})",
                resolvedFilename, saved.getId(), normalizedTenantId, storagePath);
        return saved;
    }

    @Override
    @Transactional
    public int deleteRegisteredByStoragePathPrefix(String storagePathPrefix) {
        if (storagePathPrefix == null || storagePathPrefix.isBlank()) {
            return 0;
        }
        // 仅删除 DB 登记记录，不删除物理对象：物理对象已由 Agent 侧（或 MinIO 管理）负责清理
        long deleted = fileUploadRepository.deleteByStoragePathStartingWith(storagePathPrefix);
        log.info("删除登记文件记录（前缀 {}）: {} 条", storagePathPrefix, deleted);
        return (int) deleted;
    }

    @Override
    public long countUserFiles() {
        return fileUploadRepository.countUserFiles();
    }

    /**
     * 确保文件夹路径中的每一级文件夹都存在（幂等）。
     * 文件夹记录统一挂在 tenantId="default" 下（与前端「非结构化数据管理」查询一致），
     * 文件夹的 path 即文件记录的 tenantId（目录导航路径）。
     */
    private void ensureParentFolders(String tenantId, FileUpload.StorageType storageType) {
        if (tenantId == null || tenantId.isBlank() || "default".equals(tenantId) || "/".equals(tenantId)) {
            return;
        }
        String normalized = tenantId.replace('\\', '/');
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        String[] segments = normalized.split("/");
        StringBuilder path = new StringBuilder();
        for (String seg : segments) {
            if (seg == null || seg.isBlank()) {
                continue;
            }
            path.append("/").append(seg);
            String folderPath = path.toString();
            if (folderRepository.existsByPathIgnoreCase(folderPath)) {
                continue;
            }
            String parentPath = folderPath.lastIndexOf('/') > 0
                    ? folderPath.substring(0, folderPath.lastIndexOf('/'))
                    : null;
            Folder folder = Folder.builder()
                    .name(seg)
                    .path(folderPath)
                    .tenantId("default")
                    .parentPath(parentPath)
                    .storageType(Folder.StorageType.valueOf(storageType.name()))
                    .build();
            folderRepository.save(folder);
            log.info("自动创建文件夹: {} (path={})", seg, folderPath);
        }
    }

    private String getExtension(String filename) {
        if (filename == null || !filename.contains(".")) return null;
        int dotIndex = filename.lastIndexOf('.');
        return dotIndex < filename.length() - 1 ? filename.substring(dotIndex).toLowerCase() : null;
    }

    @Override
    @Transactional
    public void deleteFileUpload(String id) {
        FileUpload fileUpload = getFileUpload(id);
        // 保护：决策归档冷存储对象（decision-archive/ 前缀）不允许从文件管理器删除，
        // 归档数据是决策审计的保留凭据，删除应由决策审计模块（或 MinIO 管理）显式处理。
        if (fileUpload.getStoragePath() != null
                && fileUpload.getStoragePath().startsWith("decision-archive/")) {
            throw new BusinessException("决策归档对象不允许从文件管理器删除");
        }
        // 使用存储策略删除物理文件
        StorageStrategy storageStrategy;
        if (fileUpload.getStorageType() != null) {
            storageStrategy = storageStrategyFactory.getStrategy(StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        } else {
            storageStrategy = storageStrategyFactory.getDefaultStrategy();
        }
        try {
            storageStrategy.deleteFile(fileUpload.getStoragePath());
        } catch (Exception e) {
            // 磁盘文件删除失败时，不能静默跳过——否则 DB 记录被删但磁盘残留孤儿文件
            log.error("删除物理文件失败，DB 记录也将保留: path={}, id={}", fileUpload.getStoragePath(), id, e);
            throw new RuntimeException("删除文件失败: " + e.getMessage(), e);
        }
        // 删除联动：chat 工作区文件在共享卷上还有本地副本（persona 生成），
        // 若不联动删除，chat_syncer 会在下一个周期（5s）把本地残留文件重新同步回 MinIO。
        // 通知 ontomind-mcp 删除本地副本（best-effort，失败仅记日志，不阻断删除主流程）。
        if (fileUpload.getStoragePath() != null
                && fileUpload.getStoragePath().startsWith(CHAT_STORAGE_PREFIX)) {
            deleteLocalChatFile(fileUpload.getStoragePath());
        }
        // 只有磁盘文件成功删除后，才删除 DB 记录
        fileUploadRepository.deleteById(id);
        log.info("删除文件上传记录: {}, path={}", id, fileUpload.getStoragePath());
    }

    /**
     * 删除本地 chat 文件（文件管理器删除联动回调 ontomind-mcp）。
     * 使用 HttpURLConnection（与 AgentLLMService 一致，避免 Java HttpClient 与 uvicorn 兼容性问题）。
     * best-effort：任何失败仅记日志、不抛出，避免阻断文件管理器删除主流程。
     */
    private void deleteLocalChatFile(String storagePath) {
        if (mcpPlatformServiceUrl == null || mcpPlatformServiceUrl.isBlank()) {
            return;
        }
        try {
            String encoded = java.net.URLEncoder.encode(storagePath, java.nio.charset.StandardCharsets.UTF_8)
                    .replace("+", "%20");
            String urlStr = mcpPlatformServiceUrl + "/api/v1/mdp/chat-files?storagePath=" + encoded;
            java.net.URL url = java.net.URI.create(urlStr).toURL();
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setRequestMethod("DELETE");
            conn.setConnectTimeout(5_000);
            conn.setReadTimeout(5_000);
            int status = conn.getResponseCode();
            conn.disconnect();
            if (status >= 200 && status < 300) {
                log.info("联动删除本地 chat 文件成功: {}", storagePath);
            } else {
                log.warn("联动删除本地 chat 文件失败: HTTP {} path={}", status, storagePath);
            }
        } catch (Exception e) {
            log.warn("联动删除本地 chat 文件异常: path={}, error={}", storagePath, e.getMessage());
        }
    }

    @Override
    public List<List<String>> previewFileContent(String fileUploadId, int limit) {
        FileUpload fileUpload = getFileUpload(fileUploadId);
        List<List<String>> previewData = new ArrayList<>();

        // 获取存储策略
        StorageStrategy storageStrategy;
        if (fileUpload.getStorageType() != null) {
            storageStrategy = storageStrategyFactory.getStrategy(StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        } else {
            storageStrategy = storageStrategyFactory.getDefaultStrategy();
        }

        try (InputStream inputStream = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
            String fileType = fileUpload.getFileType();

            if ("CSV".equalsIgnoreCase(fileType)) {
                // 解析CSV文件
                JsonNode config = fileUpload.getConfigJson() != null ?
                        objectMapper.readTree(fileUpload.getConfigJson()) : objectMapper.createObjectNode();

                char delimiter = config.path("delimiter").asText(",").charAt(0);
                String encoding = config.path("encoding").asText(null);
                boolean hasHeader = config.path("hasHeader").asBoolean(true);

                try (BufferedReader reader = new BufferedReader(CsvCharsetDetector.openAutoDetectReader(inputStream, encoding));
                     CSVParser parser = CSVFormat.newFormat(delimiter)
                             .withIgnoreEmptyLines(true)
                             .withTrim(true)
                             .withQuote('"')
                             .parse(reader)) {

                    int rowCount = 0;
                    boolean isFirstRow = true;
                    for (CSVRecord record : parser) {
                        // 跳过表头行（表头已作为列名，避免在样本预览中重复显示）
                        if (isFirstRow) {
                            isFirstRow = false;
                            if (hasHeader) continue;
                        }
                        if (rowCount >= limit) break;

                        List<String> row = new ArrayList<>();
                        for (String value : record) {
                            row.add(value);
                        }
                        previewData.add(row);
                        rowCount++;
                    }
                }
            } else if ("EXCEL".equalsIgnoreCase(fileType)) {
                // 流式解析 Excel：只读前 limit 行样本，避免大文件整份加载 OOM
                JsonNode config = fileUpload.getConfigJson() != null ?
                        objectMapper.readTree(fileUpload.getConfigJson()) : objectMapper.createObjectNode();
                boolean hasHeader = config.path("hasHeader").asBoolean(true);
                int headerRowIndex = config.path("headerRowIndex").asInt(0);

                ExcelStreamReader.forEachRow(inputStream, null, headerRowIndex + limit + 1, (rowIndex, rowValues) -> {
                    // 跳过表头行（表头已作为列名，避免在样本预览中重复显示）
                    if (hasHeader && rowIndex == headerRowIndex) return;
                    if (previewData.size() >= limit) return;
                    previewData.add(new ArrayList<>(rowValues));
                });
            } else if ("WORD".equalsIgnoreCase(fileType)) {
                // Word 文件预览：提取文本内容按行展示
                String wordFileName = fileUpload.getOriginalFilename() != null ? fileUpload.getOriginalFilename() : fileUpload.getFilename();
                String text = extractWordText(inputStream, wordFileName);
                String[] textLines = text.split("\\r?\\n");
                int lineCount = 0;
                for (String textLine : textLines) {
                    if (lineCount >= limit) break;
                    if (!textLine.trim().isEmpty()) {
                        previewData.add(List.of(textLine));
                        lineCount++;
                    }
                }
            } else if ("PDF".equalsIgnoreCase(fileType)) {
                // PDF 文件预览：提取文本内容按行展示
                String text = extractPdfText(inputStream);
                String[] textLines = text.split("\\r?\\n");
                int lineCount = 0;
                for (String textLine : textLines) {
                    if (lineCount >= limit) break;
                    if (!textLine.trim().isEmpty()) {
                        previewData.add(List.of(textLine));
                        lineCount++;
                    }
                }
            } else {
                // 文本文件预览：可能包含 CSV 格式内容，跳过前导非 CSV 行
                JsonNode config = fileUpload.getConfigJson() != null ?
                        objectMapper.readTree(fileUpload.getConfigJson()) : objectMapper.createObjectNode();
                boolean hasHeader = config.path("hasHeader").asBoolean(true);

                try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream))) {
                    java.util.List<String> allLines = new java.util.ArrayList<>();
                    String line;
                    int readCount = 0;
                    while ((line = reader.readLine()) != null && readCount < limit + 20) {
                        allLines.add(line);
                        readCount++;
                    }

                    // 查找第一个 CSV 格式行（跳过标题等非 CSV 前导行）
                    int csvStart = -1;
                    char csvDelim = ',';
                    for (int i = 0; i < allLines.size(); i++) {
                        String l = allLines.get(i);
                        if (l.trim().isEmpty()) continue;
                        if (parseCsvLine(l, ',').size() > 1) {
                            csvStart = i;
                            csvDelim = ',';
                            break;
                        }
                        if (parseCsvLine(l, '\t').size() > 1) {
                            csvStart = i;
                            csvDelim = '\t';
                            break;
                        }
                    }

                    int displayCount = 0;
                    for (int i = 0; i < allLines.size(); i++) {
                        if (displayCount >= limit) break;
                        String l = allLines.get(i);
                        if (l.trim().isEmpty()) continue;
                        // 有表头时跳过 CSV 表头行（已在 parseFile 中作为列名，避免在样本预览中重复显示）
                        if (hasHeader && csvStart >= 0 && i == csvStart) continue;
                        if (csvStart >= 0 && i >= csvStart) {
                            previewData.add(parseCsvLine(l, csvDelim));
                        } else {
                            previewData.add(List.of(l));
                        }
                        displayCount++;
                    }
                }
            }

            return previewData;
        } catch (Exception e) {
            log.error("文件预览失败", e);
            throw new BusinessException("文件预览失败: " + e.getMessage());
        }
    }

    @Override
    public FileParseTestResult testFileParse(String fileUploadId, String configJson) {
        try {
            FileUpload fileUpload = getFileUpload(fileUploadId);
            TableSchema tableSchema = parseFile(fileUpload, configJson);
            return new FileParseTestResult(true, "文件解析测试成功", tableSchema);
        } catch (Exception e) {
            return new FileParseTestResult(false, "文件解析测试失败: " + e.getMessage(), null);
        }
    }

    @Override
    public FilePreviewResult parseFilePreview(String fileUploadId, int sampleLimit, String configJson) {
        FileUpload fileUpload = getFileUpload(fileUploadId);
        StorageStrategy storageStrategy = resolveStorageStrategy(fileUpload);
        String fileType = fileUpload.getFileType();
        String fileName = fileUpload.getOriginalFilename() != null
                ? fileUpload.getOriginalFilename() : fileUpload.getFilename();

        JsonNode config;
        try {
            config = objectMapper.readTree(resolveParseConfig(fileUpload, configJson));
        } catch (JsonProcessingException e) {
            throw new BusinessException("解析导入配置失败: " + e.getMessage());
        }
        boolean hasHeader = config.path("hasHeader").asBoolean(true);
        int headerRowIndex = config.path("headerRowIndex").asInt(0);
        int maxRowsToAnalyze = config.path("maxRowsToAnalyze").asInt(10000);

        try (InputStream inputStream = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
            if ("EXCEL".equalsIgnoreCase(fileType)) {
                return previewExcel(inputStream, fileName, hasHeader, headerRowIndex, maxRowsToAnalyze, sampleLimit);
            }
            if ("CSV".equalsIgnoreCase(fileType)) {
                return previewCsv(inputStream, fileName, config, hasHeader, maxRowsToAnalyze, sampleLimit);
            }
            return previewText(inputStream, fileName, sampleLimit);
        } catch (StorageException e) {
            throw new BusinessException("文件预览失败: " + e.getMessage());
        } catch (IOException e) {
            throw new BusinessException("文件预览失败: " + e.getMessage());
        }
    }

    /** Excel 单次解析：表头 → 列名、前 N 行类型推断、前 sampleLimit 行样本、总行数（流式，不整份加载） */
    private FilePreviewResult previewExcel(InputStream inputStream, String fileName,
                                           boolean hasHeader, int headerRowIndex,
                                           int maxRowsToAnalyze, int sampleLimit) throws IOException {
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        List<List<String>> sampleData = new ArrayList<>();

        int[] totalRowsRef = {0};
        try {
            ExcelStreamReader.forEachRow(inputStream, null, (rowIndex, rowValues) -> {
                boolean isHeaderRow = hasHeader && rowIndex == headerRowIndex;
                if (!isHeaderRow && hasAnyData(rowValues)) {
                    totalRowsRef[0]++;
                }
                if (rowIndex >= maxRowsToAnalyze) return;

                if (isHeaderRow && !rowValues.isEmpty()) {
                    // 表头行 → 列名
                    for (int i = 0; i < rowValues.size(); i++) {
                        String headerName = rowValues.get(i);
                        if (headerName == null || headerName.trim().isEmpty()) {
                            headerName = "Column_" + (i + 1);
                        }
                        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
                        column.setName(headerName.trim());
                        column.setType("string");
                        column.setNullable(true);
                        columns.add(column);
                    }
                } else if (columns.isEmpty()) {
                    // 无表头：生成列名并推断类型
                    for (int i = 0; i < rowValues.size(); i++) {
                        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
                        column.setName("Column_" + (i + 1));
                        column.setType(inferDataType(rowValues.get(i)));
                        column.setNullable(true);
                        columns.add(column);
                    }
                } else {
                    // 数据行：推断更具体的类型
                    for (int i = 0; i < Math.min(rowValues.size(), columns.size()); i++) {
                        TableSchema.ColumnSchema column = columns.get(i);
                        String inferredType = inferDataType(rowValues.get(i));
                        if (isTypeMoreSpecific(column.getType(), inferredType)) {
                            column.setType(inferredType);
                        }
                    }
                }

                if (!isHeaderRow && sampleData.size() < sampleLimit) {
                    sampleData.add(new ArrayList<>(rowValues));
                }
            });
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Excel 预览解析失败: " + e.getMessage(), e);
        }

        int totalRows = totalRowsRef[0];

        if (columns.isEmpty()) {
            TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
            column.setName("Data");
            column.setType("string");
            column.setNullable(true);
            columns.add(column);
        }

        String tableName = fileName.replaceAll("\\.[^.]*$", "");
        TableSchema schema = TableSchema.builder()
                .tableName(tableName)
                .columns(columns)
                .primaryKey(new ArrayList<>())
                .foreignKeys(new ArrayList<>())
                .build();
        return new FilePreviewResult(schema, sampleData, totalRows);
    }

    /** 判断一行是否含任意非空单元格（用于统计有效数据行数，口径与导入时的空行跳过一致）。 */
    private static boolean hasAnyData(List<String> values) {
        if (values == null) return false;
        for (String v : values) {
            if (v != null && !v.isEmpty()) return true;
        }
        return false;
    }

    /**
     * 用 Apache Commons CSV 解析单行，正确处理引号包裹的逗号（与 .csv 路径同解析器）。
     * TEXT 型文件（.txt/.bin）若实为逗号/制表符分隔内容，字段里的逗号必须用引号包裹；
     * 此前用 String.split 会把引号内的逗号误当分隔符，拆散单个单元格的数据，导致预览/列识别与导入不一致。
     */
    private static List<String> parseCsvLine(String line, char delimiter) {
        try (CSVParser parser = CSVFormat.newFormat(delimiter)
                .withQuote('"')
                .parse(new StringReader(line))) {
            java.util.Iterator<CSVRecord> it = parser.iterator();
            if (!it.hasNext()) {
                return List.of();
            }
            List<String> fields = new ArrayList<>();
            for (String v : it.next()) {
                fields.add(v);
            }
            return fields;
        } catch (IOException e) {
            // StringReader 不会抛 IOException，兜底整行作为单字段，避免解析异常中断预览
            return List.of(line);
        }
    }

    /** CSV 单次解析：表头 → 列名、前 N 行类型推断、前 sampleLimit 行样本、总数据行数 */
    private FilePreviewResult previewCsv(InputStream inputStream, String fileName, JsonNode config,
                                         boolean hasHeader, int maxRowsToAnalyze, int sampleLimit) throws IOException {
        char delimiter = config.path("delimiter").asText(",").charAt(0);
        String encoding = config.path("encoding").asText(null);
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        List<List<String>> sampleData = new ArrayList<>();
        int totalRows = 0;

        try (BufferedReader reader = new BufferedReader(CsvCharsetDetector.openAutoDetectReader(inputStream, encoding));
             CSVParser parser = CSVFormat.newFormat(delimiter)
                     .withIgnoreEmptyLines(true)
                     .withTrim(true)
                     .withQuote('"')
                     .parse(reader)) {

            boolean firstRecord = true;
            int analyzedRows = 0;
            for (CSVRecord record : parser) {
                List<String> row = new ArrayList<>();
                for (String value : record) {
                    row.add(value);
                }

                // 表头行：作为列名，不计入数据行、不进样本
                if (firstRecord && hasHeader) {
                    for (int i = 0; i < row.size(); i++) {
                        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
                        column.setName(row.get(i).trim());
                        column.setType("string");
                        column.setNullable(true);
                        columns.add(column);
                    }
                    firstRecord = false;
                    continue;
                }
                firstRecord = false;

                totalRows++;
                if (sampleData.size() < sampleLimit) {
                    sampleData.add(row);
                }

                if (analyzedRows >= maxRowsToAnalyze) {
                    continue;
                }

                if (columns.isEmpty()) {
                    // 无表头：生成列名并推断类型
                    for (int i = 0; i < row.size(); i++) {
                        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
                        column.setName("column_" + (i + 1));
                        column.setType(inferDataType(row.get(i)));
                        column.setNullable(true);
                        columns.add(column);
                    }
                } else {
                    for (int i = 0; i < Math.min(row.size(), columns.size()); i++) {
                        TableSchema.ColumnSchema column = columns.get(i);
                        String inferredType = inferDataType(row.get(i));
                        if (isTypeMoreSpecific(column.getType(), inferredType)) {
                            column.setType(inferredType);
                        }
                    }
                }
                analyzedRows++;
            }
        }

        String tableName = fileName.replaceAll("\\.[^.]*$", "");
        TableSchema schema = TableSchema.builder()
                .tableName(tableName)
                .columns(columns)
                .primaryKey(new ArrayList<>())
                .foreignKeys(new ArrayList<>())
                .build();
        return new FilePreviewResult(schema, sampleData, totalRows);
    }

    /** TEXT 单次解析：识别 CSV/TSV 类内容（首条多列行作表头），否则按单列文本处理 */
    private FilePreviewResult previewText(InputStream inputStream, String fileName, int sampleLimit) throws IOException {
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        List<List<String>> sampleData = new ArrayList<>();
        int totalRows = 0;
        boolean csvLike = false;
        boolean headerSkipped = false;
        char csvDelim = ',';

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(inputStream, java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) continue;

                if (!csvLike) {
                    List<String> probe = parseCsvLine(line, ',');
                    if (probe.size() > 1) {
                        csvLike = true;
                        csvDelim = ',';
                    } else {
                        probe = parseCsvLine(line, '\t');
                        if (probe.size() > 1) {
                            csvLike = true;
                            csvDelim = '\t';
                        }
                    }
                }

                if (csvLike) {
                    List<String> parts = parseCsvLine(line, csvDelim);
                    if (!headerSkipped) {
                        // 首条多列行 = 表头 → 列名
                        for (String p : parts) {
                            TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
                            column.setName(p.trim());
                            column.setType("string");
                            column.setNullable(true);
                            columns.add(column);
                        }
                        headerSkipped = true;
                        continue;
                    }
                    totalRows++;
                    if (sampleData.size() < sampleLimit) {
                        sampleData.add(new ArrayList<>(parts));
                    }
                } else {
                    // 纯文本：整行单列
                    totalRows++;
                    if (sampleData.size() < sampleLimit) {
                        sampleData.add(List.of(line));
                    }
                }
            }
        }

        if (columns.isEmpty()) {
            TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
            column.setName("content");
            column.setType("string");
            column.setNullable(true);
            columns.add(column);
        }

        String tableName = fileName.replaceAll("\\.[^.]*$", "");
        TableSchema schema = TableSchema.builder()
                .tableName(tableName)
                .columns(columns)
                .primaryKey(new ArrayList<>())
                .foreignKeys(new ArrayList<>())
                .build();
        return new FilePreviewResult(schema, sampleData, totalRows);
    }

    private StorageStrategy resolveStorageStrategy(FileUpload fileUpload) {
        if (fileUpload.getStorageType() != null) {
            return storageStrategyFactory.getStrategy(
                    StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        }
        return storageStrategyFactory.getDefaultStrategy();
    }

    /**
     * 合并文件上传配置与导入侧覆盖配置：以文件上传时的 configJson 为基准，
     * 用导入侧传入的 configJson 覆盖 hasHeader/headerRowIndex 等字段。
     * 用于导入弹窗里切换「首行是否为表头」，使预览/解析/导入读同一份 hasHeader。
     */
    private String resolveParseConfig(FileUpload fileUpload, String overrideConfigJson) {
        ObjectNode merged = objectMapper.createObjectNode();
        String fileCfg = fileUpload.getConfigJson();
        if (fileCfg != null && !fileCfg.isBlank()) {
            try {
                JsonNode n = objectMapper.readTree(fileCfg);
                if (n != null && n.isObject()) {
                    merged.setAll((ObjectNode) n);
                }
            } catch (Exception e) {
                log.warn("解析文件配置 JSON 失败: {}", e.getMessage());
            }
        }
        if (overrideConfigJson != null && !overrideConfigJson.isBlank()) {
            try {
                JsonNode ov = objectMapper.readTree(overrideConfigJson);
                if (ov != null && ov.isObject()) {
                    ov.fieldNames().forEachRemaining(f -> merged.set(f, ov.get(f)));
                }
            } catch (Exception e) {
                log.warn("解析导入覆盖配置 JSON 失败: {}", e.getMessage());
            }
        }
        return merged.toString();
    }

    /**
     * 解析文件并生成表结构
     */
    private TableSchema parseFile(FileUpload fileUpload, String configJson) throws IOException {
        // 获取存储策略
        StorageStrategy storageStrategy;
        if (fileUpload.getStorageType() != null) {
            storageStrategy = storageStrategyFactory.getStrategy(StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        } else {
            storageStrategy = storageStrategyFactory.getDefaultStrategy();
        }

        String fileType = fileUpload.getFileType();
        String fileName = fileUpload.getOriginalFilename();
        if (fileName == null || fileName.trim().isEmpty()) {
            fileName = fileUpload.getFilename();
        }

        // 合并文件上传配置与导入侧覆盖配置（hasHeader/headerRowIndex 等）
        String effectiveConfig = resolveParseConfig(fileUpload, configJson);

        try (InputStream inputStream = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
            // 压缩包/归档文件不解析内容，直接返回简单表结构
            if ("ARCHIVE".equalsIgnoreCase(fileType)) {
                return buildSingleColumnSchema(fileName, "ARCHIVE");
            }
            if ("CSV".equalsIgnoreCase(fileType)) {
                return parseCsvFile(inputStream, fileName, effectiveConfig);
            } else if ("EXCEL".equalsIgnoreCase(fileType)) {
                return parseExcelFile(inputStream, fileName, effectiveConfig);
            } else if ("WORD".equalsIgnoreCase(fileType)) {
                return parseWordFile(inputStream, fileName);
            } else if ("PDF".equalsIgnoreCase(fileType)) {
                return parsePdfFile(inputStream, fileName);
            } else {
                // 通用文本文件解析：先检测是否为 CSV/TSV 格式内容
                int csvStart = findCsvStartLine(inputStream);
                if (csvStart >= 0) {
                    // 重新打开流，跳过前导非 CSV 行（如标题行）后按 CSV 解析
                    try (InputStream rawStream = storageStrategy.getFileInputStream(fileUpload.getStoragePath());
                         java.io.BufferedReader bufReader = new java.io.BufferedReader(
                                 new java.io.InputStreamReader(rawStream, java.nio.charset.StandardCharsets.UTF_8))) {
                        // 跳过前导非 CSV 行
                        for (int i = 0; i < csvStart; i++) {
                            bufReader.readLine();
                        }
                        // 读取剩余 CSV 内容
                        StringBuilder csvContent = new StringBuilder();
                        String csvLine;
                        while ((csvLine = bufReader.readLine()) != null) {
                            csvContent.append(csvLine).append("\n");
                        }
                        try (InputStream csvStream = new java.io.ByteArrayInputStream(
                                csvContent.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                            return parseCsvFile(csvStream, fileName, effectiveConfig);
                        }
                    }
                }
                // 非 CSV 文本，重新打开流按单列文本解析
                try (InputStream textStream = storageStrategy.getFileInputStream(fileUpload.getStoragePath())) {
                    return parseTextFile(textStream, fileName);
                }
            }
        } catch (StorageException e) {
            throw new IOException("获取文件输入流失败: " + e.getMessage(), e);
        }
    }

    /**
     * 解析CSV文件
     */
    private TableSchema parseCsvFile(InputStream inputStream, String fileName, String configJson) throws IOException {
        JsonNode config = configJson != null ?
                objectMapper.readTree(configJson) : objectMapper.createObjectNode();

        char delimiter = config.path("delimiter").asText(",").charAt(0);
        String encoding = config.path("encoding").asText(null);
        boolean hasHeader = config.path("hasHeader").asBoolean(true);
        // 类型推断采样行数：可配置，默认扫描足够多的行以避免遗漏小数/日期等类型变体
        int maxRowsToAnalyze = config.path("maxRowsToAnalyze").asInt(10000);

        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        List<List<String>> sampleData = new ArrayList<>();

        try (BufferedReader reader = new BufferedReader(CsvCharsetDetector.openAutoDetectReader(inputStream, encoding));
             CSVParser parser = CSVFormat.newFormat(delimiter)
                     .withIgnoreEmptyLines(true)
                     .withTrim(true)
                     .withQuote('"')
                     .parse(reader)) {

            boolean isFirstRow = true;
            int rowCount = 0;

            for (CSVRecord record : parser) {
                if (rowCount >= maxRowsToAnalyze) break;

                List<String> row = new ArrayList<>();
                for (String value : record) {
                    row.add(value);
                }
                sampleData.add(row);

                if (isFirstRow && hasHeader) {
                    // 第一行是表头
                    for (int i = 0; i < row.size(); i++) {
                        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
                        column.setName(row.get(i).trim());
                        column.setType("string"); // 初始类型
                        column.setNullable(true);
                        columns.add(column);
                    }
                } else if (isFirstRow && !hasHeader) {
                    // 没有表头，生成列名
                    for (int i = 0; i < row.size(); i++) {
                        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
                        column.setName("column_" + (i + 1));
                        column.setType(inferDataType(row.get(i)));
                        column.setNullable(true);
                        columns.add(column);
                    }
                } else if (!isFirstRow && columns.isEmpty()) {
                    // 没有表头且第一行是数据
                    for (int i = 0; i < row.size(); i++) {
                        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
                        column.setName("column_" + (i + 1));
                        column.setType(inferDataType(row.get(i)));
                        column.setNullable(true);
                        columns.add(column);
                    }
                } else if (!isFirstRow) {
                    // 分析数据类型
                    for (int i = 0; i < Math.min(row.size(), columns.size()); i++) {
                        String value = row.get(i);
                        TableSchema.ColumnSchema column = columns.get(i);
                        String currentType = column.getType();
                        String inferredType = inferDataType(value);

                        // 更新为更具体的类型
                        if (isTypeMoreSpecific(currentType, inferredType)) {
                            column.setType(inferredType);
                        }
                    }
                }

                isFirstRow = false;
                rowCount++;
            }
        }

        // 构建表结构
        String tableName = fileName.replaceAll("\\.[^.]*$", "");
        return TableSchema.builder()
                .tableName(tableName)
                .columns(columns)
                .primaryKey(new ArrayList<>())
                .foreignKeys(new ArrayList<>())
                .build();
    }

    /**
     * 解析Excel文件（流式，只读前 maxRowsToAnalyze 行，不整份加载）
     */
    private TableSchema parseExcelFile(InputStream inputStream, String fileName, String configJson) throws IOException {
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();

        JsonNode config = configJson != null ?
                objectMapper.readTree(configJson) : objectMapper.createObjectNode();

        boolean hasHeader = config.path("hasHeader").asBoolean(true);
        int headerRowIndex = config.path("headerRowIndex").asInt(0);
        int dataStartRowIndex = hasHeader ? headerRowIndex + 1 : headerRowIndex;
        int maxRowsToAnalyze = config.path("maxRowsToAnalyze").asInt(10000);

        try {
            ExcelStreamReader.forEachRow(inputStream, null, maxRowsToAnalyze, (rowIndex, rowValues) -> {
                if (rowIndex == headerRowIndex && hasHeader && !rowValues.isEmpty()) {
                    // 处理表头行
                    for (int i = 0; i < rowValues.size(); i++) {
                        String headerName = rowValues.get(i);
                        if (headerName == null || headerName.trim().isEmpty()) {
                            headerName = "Column_" + (i + 1);
                        }

                        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
                        column.setName(headerName.trim());
                        column.setType("string"); // 初始类型
                        column.setNullable(true);
                        columns.add(column);
                    }
                } else if (rowIndex >= dataStartRowIndex && columns.isEmpty()) {
                    // 没有表头，生成列名
                    for (int i = 0; i < rowValues.size(); i++) {
                        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
                        column.setName("Column_" + (i + 1));
                        column.setType(inferDataType(rowValues.get(i)));
                        column.setNullable(true);
                        columns.add(column);
                    }
                } else if (rowIndex >= dataStartRowIndex && !columns.isEmpty()) {
                    // 分析数据类型
                    for (int i = 0; i < Math.min(rowValues.size(), columns.size()); i++) {
                        String cellValue = rowValues.get(i);
                        TableSchema.ColumnSchema column = columns.get(i);
                        String currentType = column.getType();
                        String inferredType = inferDataType(cellValue);

                        // 更新为更具体的类型
                        if (isTypeMoreSpecific(currentType, inferredType)) {
                            column.setType(inferredType);
                        }
                    }
                }
            });
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Excel 解析失败: " + e.getMessage(), e);
        }

        // 如果经过分析后仍然没有列，创建默认列
        if (columns.isEmpty()) {
            TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
            column.setName("Data");
            column.setType("string");
            column.setNullable(true);
            columns.add(column);
        }

        String tableName = fileName.replaceAll("\\.[^.]*$", "");
        return TableSchema.builder()
                .tableName(tableName)
                .columns(columns)
                .primaryKey(new ArrayList<>())
                .foreignKeys(new ArrayList<>())
                .build();
    }

    /**
     * 检测 TEXT 文件内容是否实际为 CSV/TSV 格式（逗号或制表符分隔）
     * 读取前 20 行，跳过非 CSV 行（如标题），检查是否有一致的多列结构
     */
    private boolean isCsvLikeContent(InputStream inputStream) throws IOException {
        return findCsvStartLine(inputStream) >= 0;
    }

    /**
     * 在文本文件中查找 CSV 内容起始行号（跳过开头的标题行等非 CSV 行）
     *
     * 安全保护：每行最多读取 1MB，超过则视为非 CSV 文件。
     * 防止大文件（尤其是 2.4GB+ 的二进制镜像包）被 BufferedReader.readLine()
     * 无限读取导致 OOM — 二进制文件中换行符 (0x0A) 极少，readLine() 会尝试
     * 将整个文件读入一个 String，撑爆 JVM 堆内存。
     *
     * @return CSV 内容起始行号（0-based），未找到返回 -1
     */
    private int findCsvStartLine(InputStream inputStream) throws IOException {
        // 每行最大读取字节数（1MB），超过则判定为非 CSV 文件
        final int MAX_LINE_BYTES = 1_048_576;

        try (java.io.BufferedInputStream bis = new java.io.BufferedInputStream(inputStream)) {
            java.io.ByteArrayOutputStream lineBuf = new java.io.ByteArrayOutputStream(8192);
            int lineIndex = 0;
            int expectedColumns = -1;
            int csvStartIndex = -1;
            int consecutiveCsv = 0;

            while (lineIndex < 20) {
                lineBuf.reset();
                int b;
                int lineBytes = 0;

                // 逐字节读取直到遇到换行符或超过大小上限
                while ((b = bis.read()) != -1) {
                    if (b == '\n') {
                        break; // 行结束
                    }
                    if (b == '\r') {
                        // 处理 \r\n（预读下一个字节）
                        bis.mark(1);
                        int next = bis.read();
                        if (next != '\n' && next != -1) {
                            bis.reset(); // 不是 \r\n，回退
                        }
                        break;
                    }
                    lineBytes++;
                    if (lineBytes > MAX_LINE_BYTES) {
                        // 单行过长，肯定是二进制文件（如镜像压缩包），
                        // 直接返回 -1 避免 OOM
                        log.debug("findCsvStartLine: 行 {} 超过 {} 字节上限，判定为非 CSV 文件",
                                lineIndex, MAX_LINE_BYTES);
                        return -1;
                    }
                    lineBuf.write(b);
                }

                if (b == -1 && lineBuf.size() == 0) {
                    break; // EOF
                }

                String line = lineBuf.toString(java.nio.charset.StandardCharsets.UTF_8);

                if (line.trim().isEmpty()) {
                    lineIndex++;
                    continue;
                }

                // 尝试逗号分隔，如果只有1列则尝试制表符（quote-aware，引号内的逗号不算分隔符）
                List<String> parts = parseCsvLine(line, ',');
                if (parts.size() <= 1) {
                    parts = parseCsvLine(line, '\t');
                }
                int colCount = parts.size();

                // 单列：跳过此行（可能是标题行），重置连续计数
                if (colCount <= 1) {
                    consecutiveCsv = 0;
                    expectedColumns = -1;
                    csvStartIndex = -1;
                    lineIndex++;
                    continue;
                }

                // 多列：检查一致性
                if (expectedColumns == -1) {
                    expectedColumns = colCount;
                    csvStartIndex = lineIndex;
                    consecutiveCsv = 1;
                } else if (colCount == expectedColumns) {
                    consecutiveCsv++;
                } else {
                    // 列数不一致，跳过此行
                    lineIndex++;
                    continue;
                }
                lineIndex++;
            }

            // 至少找到 2 行一致的 CSV 行（表头 + 数据行）
            return consecutiveCsv >= 2 ? csvStartIndex : -1;
        }
    }

    /**
     * 解析文本文件
     */
    private TableSchema parseTextFile(InputStream inputStream, String fileName) throws IOException {
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();

        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
        column.setName("content");
        column.setType("string");
        column.setNullable(true);
        columns.add(column);

        String tableName = fileName.replaceAll("\\.[^.]*$", "");
        return TableSchema.builder()
                .tableName(tableName)
                .columns(columns)
                .primaryKey(new ArrayList<>())
                .foreignKeys(new ArrayList<>())
                .build();
    }

    /**
     * 解析 Word 文件（docx/doc）- 提取文本后构建单列表结构
     */
    private TableSchema parseWordFile(InputStream inputStream, String fileName) throws IOException {
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
        column.setName("content");
        column.setType("string");
        column.setNullable(true);
        columns.add(column);

        String tableName = fileName.replaceAll("\\.[^.]*$", "");
        return TableSchema.builder()
                .tableName(tableName)
                .columns(columns)
                .primaryKey(new ArrayList<>())
                .foreignKeys(new ArrayList<>())
                .build();
    }

    /**
     * 解析 PDF 文件 - 提取文本后构建单列表结构
     */
    private TableSchema parsePdfFile(InputStream inputStream, String fileName) throws IOException {
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
        column.setName("content");
        column.setType("string");
        column.setNullable(true);
        columns.add(column);

        String tableName = fileName.replaceAll("\\.[^.]*$", "");
        return TableSchema.builder()
                .tableName(tableName)
                .columns(columns)
                .primaryKey(new ArrayList<>())
                .foreignKeys(new ArrayList<>())
                .build();
    }

    /**
     * 提取 Word 文件文本内容
     */
    private String extractWordText(InputStream inputStream, String fileName) throws IOException {
        String lowerName = fileName.toLowerCase();
        if (lowerName.endsWith(".docx")) {
            try (XWPFDocument document = com.ontomind.common.util.DocxSafeOpener.open(inputStream);
                 XWPFWordExtractor extractor = new XWPFWordExtractor(document)) {
                return extractor.getText();
            }
        } else if (lowerName.endsWith(".doc")) {
            try (HWPFDocument document = new HWPFDocument(inputStream);
                 WordExtractor extractor = new WordExtractor(document)) {
                return extractor.getText();
            }
        }
        return "";
    }

    /**
     * 提取 PDF 文件文本内容
     */
    private String extractPdfText(InputStream inputStream) throws IOException {
        try (PDDocument document = PDDocument.load(inputStream)) {
            PDFTextStripper stripper = new PDFTextStripper();
            return stripper.getText(document);
        }
    }

    /**
     * 构建单列表结构（用于跳过内容解析的文件类型，如压缩包）
     */
    private TableSchema buildSingleColumnSchema(String fileName, String columnName) {
        List<TableSchema.ColumnSchema> columns = new ArrayList<>();
        TableSchema.ColumnSchema column = new TableSchema.ColumnSchema();
        column.setName(columnName);
        column.setType("string");
        column.setNullable(true);
        columns.add(column);

        String tableName = fileName.replaceAll("\\.[^.]*$", "");
        return TableSchema.builder()
                .tableName(tableName)
                .columns(columns)
                .primaryKey(new ArrayList<>())
                .foreignKeys(new ArrayList<>())
                .build();
    }

    /**
     * 推断数据类型
     */
    private String inferDataType(String value) {
        if (value == null || value.trim().isEmpty()) {
            return "string";
        }

        String trimmed = value.trim();

        // 检查是否为整数
        if (trimmed.matches("-?\\d+")) {
            return "integer";
        }

        // 检查是否为小数
        if (trimmed.matches("-?\\d+\\.\\d+")) {
            return "float";
        }

        // 检查是否为布尔值
        if (trimmed.equalsIgnoreCase("true") || trimmed.equalsIgnoreCase("false") ||
            trimmed.equalsIgnoreCase("yes") || trimmed.equalsIgnoreCase("no")) {
            return "boolean";
        }

        // 检查是否为日期时间（含时间部分）
        // 支持：yyyy-MM-dd HH:mm:ss, yyyy/MM/dd HH:mm:ss, yyyy-M-d H:mm:ss, yyyy/M/d H:mm:ss
        // 也支持仅有 HH:mm（无秒）：yyyy/M/d H:mm, yyyy-MM-dd H:mm 等
        if (trimmed.matches("\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}[ T]\\d{1,2}:\\d{1,2}(:\\d{1,2})?")) {
            return "datetime";
        }

        // 检查是否为日期（简单模式，无时间部分）
        // 支持：yyyy-MM-dd, yyyy/MM/dd, yyyy-M-d, yyyy/M/d
        if (trimmed.matches("\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}")) {
            return "date";
        }

        // 默认字符串类型
        return "string";
    }

    /**
     * 判断类型是否更具体
     */
    private boolean isTypeMoreSpecific(String currentType, String newType) {
        // 类型优先级：string < boolean < integer < float < date < datetime
        List<String> typeHierarchy = List.of("string", "boolean", "integer", "float", "decimal", "date", "datetime");

        int currentIndex = typeHierarchy.indexOf(currentType);
        int newIndex = typeHierarchy.indexOf(newType);

        if (currentIndex == -1) return true;
        if (newIndex == -1) return false;

        return newIndex > currentIndex;
    }

    /** 压缩包/归档文件扩展名 — 跳过内容解析，避免误读二进制数据导致 OOM */
    private static final Set<String> ARCHIVE_EXTENSIONS = Set.of(
            "tar.gz", "tgz", "tar.bz2", "tbz2", "tar.xz", "txz",
            "tar", "gz", "bz2", "xz", "zip", "rar", "7z",
            "iso", "img", "dmg", "vmdk", "vhd", "qcow2",
            "jar", "war", "ear", "apk", "aab"
    );

    /**
     * 确定文件类型
     */
    private String determineFileType(String filename) {
        String lowerName = filename.toLowerCase();
        // 先检查多后缀压缩格式（如 .tar.gz、.tar.bz2）
        for (String ext : ARCHIVE_EXTENSIONS) {
            if (ext.contains(".")) {
                if (lowerName.endsWith("." + ext)) {
                    return "ARCHIVE";
                }
            }
        }
        // 单后缀压缩格式
        if (ARCHIVE_EXTENSIONS.contains(getExtensionOnly(lowerName))) {
            return "ARCHIVE";
        }
        if (lowerName.endsWith(".csv")) {
            return "CSV";
        } else if (lowerName.endsWith(".xlsx") || lowerName.endsWith(".xls")) {
            return "EXCEL";
        } else if (lowerName.endsWith(".json")) {
            return "JSON";
        } else if (lowerName.endsWith(".xml")) {
            return "XML";
        } else if (lowerName.endsWith(".docx") || lowerName.endsWith(".doc")) {
            return "WORD";
        } else if (lowerName.endsWith(".pdf")) {
            return "PDF";
        } else if (lowerName.endsWith(".pptx") || lowerName.endsWith(".ppt")) {
            return "PPT";
        } else {
            return "TEXT";
        }
    }

    /** 获取纯扩展名（不含点号），如 "tar.gz" → "gz" */
    private String getExtensionOnly(String filename) {
        if (filename == null || !filename.contains(".")) return "";
        int dotIndex = filename.lastIndexOf('.');
        return dotIndex < filename.length() - 1 ? filename.substring(dotIndex + 1) : "";
    }

    /**
     * 生成唯一文件名
     */
    private String generateUniqueFilename(String originalFilename) {
        String extension = "";
        int dotIndex = originalFilename.lastIndexOf('.');
        if (dotIndex > 0) {
            extension = originalFilename.substring(dotIndex);
        }
        return UUID.randomUUID().toString().replace("-", "") + extension;
    }

    @Override
    public String getFileDownloadUrl(String fileUploadId, int expiresInSeconds) {
        FileUpload fileUpload = getFileUpload(fileUploadId);
        StorageStrategy storageStrategy;
        if (fileUpload.getStorageType() != null) {
            storageStrategy = storageStrategyFactory.getStrategy(StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        } else {
            storageStrategy = storageStrategyFactory.getDefaultStrategy();
        }
        try {
            return storageStrategy.getFileDownloadUrl(fileUpload.getStoragePath(), expiresInSeconds);
        } catch (StorageException e) {
            throw new BusinessException("获取文件下载URL失败: " + e.getMessage());
        }
    }

    /**
     * 校验 tenantId 安全性：拒绝路径穿越攻击。
     * tenantId 在系统中被用作文件夹路径，必须防止 ../ 穿越。
     */
    private void validateTenantId(String tenantId) {
        if (tenantId == null || tenantId.isBlank() || "default".equals(tenantId)) {
            return; // 根目录，放行
        }
        String normalized = tenantId.replace('\\', '/');
        if (normalized.contains("/../") || normalized.endsWith("/..")
                || normalized.startsWith("../") || normalized.equals("..")
                || normalized.contains("/./") || normalized.endsWith("/.")
                || normalized.equals(".")) {
            throw new BusinessException("上传目标路径包含非法字符");
        }
        // 必须以 / 开头（限制在虚拟根目录内）
        if (!tenantId.startsWith("/")) {
            throw new BusinessException("上传目标路径必须以 / 开头");
        }
    }

    @Override
    public String getFilePreviewUrl(String fileUploadId) {
        FileUpload fileUpload = getFileUpload(fileUploadId);
        StorageStrategy storageStrategy;
        if (fileUpload.getStorageType() != null) {
            storageStrategy = storageStrategyFactory.getStrategy(StorageStrategy.StorageType.valueOf(fileUpload.getStorageType().name()));
        } else {
            storageStrategy = storageStrategyFactory.getDefaultStrategy();
        }
        try {
            return storageStrategy.getFilePreviewUrl(fileUpload.getStoragePath());
        } catch (StorageException e) {
            throw new BusinessException("获取文件预览URL失败: " + e.getMessage());
        }
    }
}