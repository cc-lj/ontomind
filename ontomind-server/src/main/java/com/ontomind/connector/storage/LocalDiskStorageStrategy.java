package com.ontomind.connector.storage;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static com.ontomind.connector.storage.StorageException.StorageErrorCode;

/**
 * 本地磁盘存储策略
 */
@Slf4j
@Component
public class LocalDiskStorageStrategy implements StorageStrategy {

    @Value("${file.storage.local.base-dir:./storage}")
    private String baseDir;

    @Value("${file.storage.local.public-url-prefix:}")
    private String publicUrlPrefix;

    private Path storageRoot;

    @Override
    public StorageType getType() {
        return StorageType.LOCAL;
    }

    @Override
    public void initialize() {
        try {
            // 确保 baseDir 不为 null 或空
            if (baseDir == null || baseDir.trim().isEmpty()) {
                baseDir = "./storage";
                log.warn("baseDir 未配置，使用默认值: {}", baseDir);
            }
            storageRoot = Paths.get(baseDir).toAbsolutePath().normalize();
            if (!Files.exists(storageRoot)) {
                Files.createDirectories(storageRoot);
                log.info("创建本地存储目录: {}", storageRoot);
            }
            log.info("本地磁盘存储初始化完成，根目录: {}", storageRoot);
        } catch (IOException e) {
            throw new RuntimeException("本地磁盘存储初始化失败: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean isAvailable() {
        try {
            return storageRoot != null && Files.exists(storageRoot) && Files.isWritable(storageRoot);
        } catch (Exception e) {
            log.error("本地存储可用性检查失败", e);
            return false;
        }
    }

    @Override
    public String uploadFile(MultipartFile file, String tenantId, Map<String, String> metadata) throws StorageException {
        try {
            initializeIfNeeded();

            // 验证参数
            if (tenantId == null || tenantId.trim().isEmpty()) {
                tenantId = "default";
            }
            // 清理 tenantId，避免路径注入问题（只保留字母、数字、下划线、横杠）
            tenantId = tenantId.replaceAll("[^a-zA-Z0-9_-]", "_");

            // 生成唯一的文件名
            String originalFilename = file.getOriginalFilename();
            String fileExtension = getFileExtension(originalFilename);
            String uniqueFilename = UUID.randomUUID().toString().replace("-", "") + fileExtension;

            // 创建租户目录
            Path tenantDir = storageRoot.resolve(tenantId).normalize();
            log.debug("准备创建租户目录: {} (storageRoot={}, tenantId={})", tenantDir, storageRoot, tenantId);
            if (!Files.exists(tenantDir)) {
                Files.createDirectories(tenantDir);
                log.info("创建租户存储目录: {}", tenantDir);
            }

            // 保存文件
            Path targetPath = tenantDir.resolve(uniqueFilename).normalize();
            log.debug("保存文件到: {} (原始文件名: {})", targetPath, originalFilename);
            Files.copy(file.getInputStream(), targetPath, StandardCopyOption.REPLACE_EXISTING);

            // 构建存储路径（相对路径）
            String storagePath = tenantId + "/" + uniqueFilename;
            log.info("文件上传成功: {} -> {}", originalFilename, storagePath);

            return storagePath;
        } catch (IOException e) {
            log.error("本地磁盘文件上传失败: baseDir={}, storageRoot={}, tenantId={}, error={}",
                    baseDir, storageRoot, tenantId, e.getMessage(), e);
            throw new StorageException(StorageErrorCode.UPLOAD_FAILED, "文件上传失败: " + e.getMessage(), e);
        } catch (Exception e) {
            log.error("本地磁盘文件上传异常: {}", e.getMessage(), e);
            throw new StorageException(StorageErrorCode.UPLOAD_FAILED, "文件上传失败: " + e.getMessage(), e);
        }
    }

    @Override
    public InputStream getFileInputStream(String storagePath) throws StorageException {
        try {
            initializeIfNeeded();
            Path filePath = resolveStoragePath(storagePath);
            if (!Files.exists(filePath)) {
                throw new StorageException(StorageErrorCode.FILE_NOT_FOUND, "文件不存在: " + storagePath);
            }
            return Files.newInputStream(filePath);
        } catch (IOException e) {
            log.error("获取文件输入流失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.DOWNLOAD_FAILED, "获取文件失败: " + e.getMessage(), e);
        }
    }

    @Override
    public String getFileDownloadUrl(String storagePath, int expiresInSeconds) {
        // 本地存储通常不提供预签名URL，返回文件路径或通过API端点下载
        if (publicUrlPrefix != null && !publicUrlPrefix.isEmpty()) {
            return publicUrlPrefix + "/" + storagePath;
        }
        return null; // 表示不支持直接下载URL
    }

    @Override
    public String getFilePreviewUrl(String storagePath) {
        // 本地存储通常需要额外的预览服务
        return null; // 表示不支持直接预览URL
    }

    @Override
    public void deleteFile(String storagePath) throws StorageException {
        try {
            initializeIfNeeded();
            Path filePath = resolveStoragePath(storagePath);
            if (Files.exists(filePath)) {
                Files.delete(filePath);
                log.info("删除文件成功: {}", storagePath);
            }
        } catch (IOException e) {
            log.error("删除文件失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.DELETE_FAILED, "删除文件失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void overwriteFile(String storagePath, byte[] content, String contentType) throws StorageException {
        try {
            initializeIfNeeded();
            Path filePath = resolveStoragePath(storagePath);
            Path parentDir = filePath.getParent();
            if (parentDir != null && !Files.exists(parentDir)) {
                Files.createDirectories(parentDir);
            }
            Files.write(filePath, content);
            log.info("文件覆盖写入成功: {} ({} bytes)", storagePath, content.length);
        } catch (IOException e) {
            log.error("文件覆盖写入失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.UPLOAD_FAILED, "文件覆盖写入失败: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean fileExists(String storagePath) throws StorageException {
        try {
            initializeIfNeeded();
            Path filePath = resolveStoragePath(storagePath);
            return Files.exists(filePath);
        } catch (Exception e) {
            log.error("检查文件存在失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.GENERIC_ERROR, "检查文件存在失败: " + e.getMessage(), e);
        }
    }

    @Override
    public long getFileSize(String storagePath) throws StorageException {
        try {
            initializeIfNeeded();
            Path filePath = resolveStoragePath(storagePath);
            if (!Files.exists(filePath)) {
                throw new StorageException(StorageErrorCode.FILE_NOT_FOUND, "文件不存在: " + storagePath);
            }
            return Files.size(filePath);
        } catch (IOException e) {
            log.error("获取文件大小失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.GENERIC_ERROR, "获取文件大小失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Map<String, String> getFileMetadata(String storagePath) throws StorageException {
        try {
            initializeIfNeeded();
            Path filePath = resolveStoragePath(storagePath);
            if (!Files.exists(filePath)) {
                throw new StorageException(StorageErrorCode.FILE_NOT_FOUND, "文件不存在: " + storagePath);
            }

            Map<String, String> metadata = new HashMap<>();
            metadata.put("storageType", getType().name());
            metadata.put("storagePath", storagePath);
            metadata.put("fileSize", String.valueOf(Files.size(filePath)));
            metadata.put("lastModified", Files.getLastModifiedTime(filePath).toString());
            metadata.put("absolutePath", filePath.toAbsolutePath().toString());

            return metadata;
        } catch (IOException e) {
            log.error("获取文件元数据失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.GENERIC_ERROR, "获取文件元数据失败: " + e.getMessage(), e);
        }
    }

    /**
     * 确保存储已初始化
     */
    private void initializeIfNeeded() throws StorageException {
        if (storageRoot == null) {
            initialize();
        }
        // 验证存储根目录是否可写
        if (!Files.isWritable(storageRoot)) {
            log.error("存储根目录不可写: {}", storageRoot);
            throw new StorageException(StorageErrorCode.GENERIC_ERROR, "存储目录不可写: " + storageRoot);
        }
    }

    /**
     * 解析存储路径为绝对路径（增加路径遍历攻击防护）
     */
    private Path resolveStoragePath(String storagePath) throws StorageException {
        if (storagePath == null || storagePath.trim().isEmpty()) {
            throw new StorageException(StorageErrorCode.FILE_NOT_FOUND, "存储路径不能为空");
        }
        Path resolved = storageRoot.resolve(storagePath).normalize();
        // 防止路径遍历攻击：确保结果路径仍在 storageRoot 内
        if (!resolved.startsWith(storageRoot)) {
            throw new StorageException(StorageErrorCode.FILE_NOT_FOUND, "非法存储路径: " + storagePath);
        }
        return resolved;
    }

    /**
     * 获取文件扩展名
     */
    private String getFileExtension(String filename) {
        if (filename == null) {
            return "";
        }
        int lastDotIndex = filename.lastIndexOf('.');
        return (lastDotIndex > 0) ? filename.substring(lastDotIndex) : "";
    }
}