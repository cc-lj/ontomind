package com.ontomind.connector.storage;

import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Map;

/**
 * 存储策略接口
 * 支持多种存储后端：本地磁盘、MinIO、云存储等
 */
public interface StorageStrategy {

    /**
     * 存储类型
     */
    enum StorageType {
        LOCAL,      // 本地磁盘存储
        MINIO,      // MinIO对象存储
        S3          // AWS S3兼容存储
    }

    /**
     * 获取存储类型
     */
    StorageType getType();

    /**
     * 初始化存储客户端
     */
    void initialize();

    /**
     * 检查存储是否可用
     */
    boolean isAvailable();

    /**
     * 上传文件
     * @param file 上传的文件
     * @param tenantId 租户ID
     * @param metadata 文件元数据
     * @return 存储路径/标识符
     */
    String uploadFile(MultipartFile file, String tenantId, Map<String, String> metadata) throws StorageException;

    /**
     * 获取文件输入流
     * @param storagePath 存储路径/标识符
     * @return 文件输入流
     */
    InputStream getFileInputStream(String storagePath) throws StorageException;

    /**
     * 获取文件下载URL（如果支持）
     * @param storagePath 存储路径/标识符
     * @param expiresInSeconds URL过期时间（秒）
     * @return 下载URL，如果不支持则返回null
     */
    String getFileDownloadUrl(String storagePath, int expiresInSeconds) throws StorageException;

    /**
     * 获取文件预览URL（如果支持）
     * @param storagePath 存储路径/标识符
     * @return 预览URL，如果不支持则返回null
     */
    String getFilePreviewUrl(String storagePath) throws StorageException;

    /**
     * 删除文件
     * @param storagePath 存储路径/标识符
     */
    void deleteFile(String storagePath) throws StorageException;

    /**
     * 覆盖写入文件内容（用于在线编辑）
     * @param storagePath 存储路径/标识符
     * @param content 文件内容字节数组
     * @param contentType 文件内容类型（如 text/plain）
     */
    void overwriteFile(String storagePath, byte[] content, String contentType) throws StorageException;

    /**
     * 检查文件是否存在
     * @param storagePath 存储路径/标识符
     */
    boolean fileExists(String storagePath) throws StorageException;

    /**
     * 获取文件大小
     * @param storagePath 存储路径/标识符
     * @return 文件大小（字节）
     */
    long getFileSize(String storagePath) throws StorageException;

    /**
     * 获取文件元数据
     * @param storagePath 存储路径/标识符
     * @return 文件元数据
     */
    Map<String, String> getFileMetadata(String storagePath) throws StorageException;
}