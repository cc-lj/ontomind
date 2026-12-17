package com.ontomind.connector.storage;

import io.minio.*;
import io.minio.errors.*;
import io.minio.http.Method;
import io.minio.messages.Item;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.ontomind.connector.storage.StorageException.StorageErrorCode;

/**
 * MinIO对象存储策略
 */
@Slf4j
@Component
public class MinioStorageStrategy implements StorageStrategy {

    @Value("${file.storage.minio.endpoint:http://localhost:9000}")
    private String endpoint;

    @Value("${file.storage.minio.access-key:minioadmin}")
    private String accessKey;

    @Value("${file.storage.minio.secret-key:minioadmin}")
    private String secretKey;

    @Value("${file.storage.minio.bucket:ontomind-files}")
    private String bucketName;

    @Value("${file.storage.minio.region:}")
    private String region;

    @Value("${file.storage.minio.public-url-prefix:}")
    private String publicUrlPrefix;

    private MinioClient minioClient;
    private boolean initialized = false;

    @Override
    public StorageType getType() {
        return StorageType.MINIO;
    }

    @Override
    public void initialize() {
        try {
            log.info("初始化MinIO存储，端点: {}, Bucket: {}", endpoint, bucketName);

            // 创建MinIO客户端
            minioClient = MinioClient.builder()
                    .endpoint(endpoint)
                    .credentials(accessKey, secretKey)
                    .region(region)
                    .build();

            // 检查连接
            minioClient.listBuckets();

            // 确保Bucket存在
            boolean bucketExists = minioClient.bucketExists(BucketExistsArgs.builder()
                    .bucket(bucketName)
                    .build());

            if (!bucketExists) {
                minioClient.makeBucket(MakeBucketArgs.builder()
                        .bucket(bucketName)
                        .region(region)
                        .build());
                log.info("创建MinIO Bucket: {}", bucketName);
            }

            initialized = true;
            log.info("MinIO存储初始化成功");
        } catch (Exception e) {
            log.warn("MinIO存储初始化失败，MinIO服务可能未启动: {}. 本地存储仍可用。", e.getMessage());
            // 不抛出异常，允许应用继续启动，只是MinIO存储不可用
            initialized = false;
        }
    }

    @Override
    public boolean isAvailable() {
        try {
            if (!initialized) {
                initialize();
            }
            if (!initialized || minioClient == null) {
                return false;
            }
            minioClient.listBuckets();
            return true;
        } catch (Exception e) {
            log.debug("MinIO存储不可用: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public String uploadFile(MultipartFile file, String tenantId, Map<String, String> metadata) throws StorageException {
        try {
            ensureInitialized();

            // 生成唯一的对象名称
            String originalFilename = file.getOriginalFilename();
            String fileExtension = getFileExtension(originalFilename);
            String objectName = tenantId + "/" + UUID.randomUUID().toString().replace("-", "") + fileExtension;

            // 构建对象元数据
            Map<String, String> userMetadata = new HashMap<>();
            userMetadata.put("original-filename", originalFilename);
            userMetadata.put("tenant-id", tenantId);
            userMetadata.put("content-type", file.getContentType());
            userMetadata.put("file-size", String.valueOf(file.getSize()));

            if (metadata != null) {
                userMetadata.putAll(metadata);
            }

            // 上传文件到MinIO
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucketName)
                    .object(objectName)
                    .stream(file.getInputStream(), file.getSize(), -1)
                    .contentType(file.getContentType())
                    .userMetadata(userMetadata)
                    .build());

            log.info("MinIO文件上传成功: {} -> {}", originalFilename, objectName);
            return objectName;
        } catch (Exception e) {
            log.error("MinIO文件上传失败", e);
            throw new StorageException(StorageErrorCode.UPLOAD_FAILED, "MinIO文件上传失败: " + e.getMessage(), e);
        }
    }

    @Override
    public InputStream getFileInputStream(String storagePath) throws StorageException {
        try {
            ensureInitialized();

            GetObjectResponse response = minioClient.getObject(GetObjectArgs.builder()
                    .bucket(bucketName)
                    .object(storagePath)
                    .build());

            return response;
        } catch (Exception e) {
            log.error("获取MinIO文件输入流失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.DOWNLOAD_FAILED, "获取文件失败: " + e.getMessage(), e);
        }
    }

    @Override
    public String getFileDownloadUrl(String storagePath, int expiresInSeconds) throws StorageException {
        try {
            ensureInitialized();

            // 生成预签名URL
            String url = minioClient.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(bucketName)
                    .object(storagePath)
                    .expiry(expiresInSeconds, TimeUnit.SECONDS)
                    .build());

            log.debug("生成MinIO下载URL: {} (有效期: {}秒)", url, expiresInSeconds);
            return url;
        } catch (Exception e) {
            log.error("生成MinIO下载URL失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.DOWNLOAD_FAILED, "生成下载URL失败: " + e.getMessage(), e);
        }
    }

    @Override
    public String getFilePreviewUrl(String storagePath) throws StorageException {
        try {
            ensureInitialized();

            // 检查文件类型是否支持预览
            String contentType = getFileContentType(storagePath);
            if (isPreviewableContentType(contentType)) {
                // 对于图片等可预览文件，生成预览URL（有效期较长）
                return getFileDownloadUrl(storagePath, 3600); // 1小时有效期
            }

            return null; // 不支持预览的文件类型
        } catch (Exception e) {
            log.error("生成MinIO预览URL失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.GENERIC_ERROR, "生成预览URL失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void deleteFile(String storagePath) throws StorageException {
        try {
            ensureInitialized();

            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(bucketName)
                    .object(storagePath)
                    .build());

            log.info("删除MinIO文件成功: {}", storagePath);
        } catch (Exception e) {
            log.error("删除MinIO文件失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.DELETE_FAILED, "删除文件失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void overwriteFile(String storagePath, byte[] content, String contentType) throws StorageException {
        try {
            ensureInitialized();
            ByteArrayInputStream inputStream = new ByteArrayInputStream(content);
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucketName)
                    .object(storagePath)
                    .stream(inputStream, content.length, -1)
                    .contentType(contentType != null ? contentType : "application/octet-stream")
                    .build());
            log.info("MinIO文件覆盖写入成功: {} ({} bytes)", storagePath, content.length);
        } catch (Exception e) {
            log.error("MinIO文件覆盖写入失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.UPLOAD_FAILED, "MinIO文件覆盖写入失败: " + e.getMessage(), e);
        }
    }

    /**
     * 流式上传文件到指定对象键（用于本地->MinIO迁移，避免将大文件整体读入内存）
     * @param storagePath 对象键
     * @param inputStream 文件输入流
     * @param size 文件大小（字节）
     * @param contentType 内容类型
     */
    public void uploadFromStream(String storagePath, InputStream inputStream, long size, String contentType) throws StorageException {
        try {
            ensureInitialized();
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucketName)
                    .object(storagePath)
                    .stream(inputStream, size, -1)
                    .contentType(contentType != null ? contentType : "application/octet-stream")
                    .build());
            log.info("MinIO流式上传成功: {} ({} bytes)", storagePath, size);
        } catch (Exception e) {
            log.error("MinIO流式上传失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.UPLOAD_FAILED, "MinIO流式上传失败: " + e.getMessage(), e);
        }
    }

    /**
     * 列出指定前缀下的对象元数据（递归，仅返回对象，不含伪目录）。
     * @param prefix 对象键前缀（可为空，空则列出整桶）
     * @return 对象列表，每项含 key / size / lastModified / etag
     */
    public List<Map<String, Object>> listObjects(String prefix) throws StorageException {
        try {
            ensureInitialized();
            String normalizedPrefix = prefix == null ? "" : prefix;
            List<Map<String, Object>> result = new java.util.ArrayList<>();
            Iterable<Result<Item>> items = minioClient.listObjects(ListObjectsArgs.builder()
                    .bucket(bucketName)
                    .prefix(normalizedPrefix)
                    .recursive(true)
                    .build());
            for (Result<Item> itemResult : items) {
                Item item = itemResult.get();
                if (item.isDir()) {
                    continue;
                }
                Map<String, Object> meta = new HashMap<>();
                meta.put("key", item.objectName());
                meta.put("size", item.size());
                meta.put("lastModified", item.lastModified() != null ? item.lastModified().toString() : null);
                meta.put("etag", item.etag());
                result.add(meta);
            }
            return result;
        } catch (Exception e) {
            log.error("列出MinIO对象失败: prefix={}", prefix, e);
            throw new StorageException(StorageErrorCode.GENERIC_ERROR, "列出对象失败: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean fileExists(String storagePath) throws StorageException {
        try {
            ensureInitialized();

            try {
                minioClient.statObject(StatObjectArgs.builder()
                        .bucket(bucketName)
                        .object(storagePath)
                        .build());
                return true;
            } catch (ErrorResponseException e) {
                if (e.errorResponse().code().equals("NoSuchKey")) {
                    return false;
                }
                throw e;
            }
        } catch (Exception e) {
            log.error("检查MinIO文件存在失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.GENERIC_ERROR, "检查文件存在失败: " + e.getMessage(), e);
        }
    }

    @Override
    public long getFileSize(String storagePath) throws StorageException {
        try {
            ensureInitialized();

            StatObjectResponse stat = minioClient.statObject(StatObjectArgs.builder()
                    .bucket(bucketName)
                    .object(storagePath)
                    .build());

            return stat.size();
        } catch (Exception e) {
            log.error("获取MinIO文件大小失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.GENERIC_ERROR, "获取文件大小失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Map<String, String> getFileMetadata(String storagePath) throws StorageException {
        try {
            ensureInitialized();

            StatObjectResponse stat = minioClient.statObject(StatObjectArgs.builder()
                    .bucket(bucketName)
                    .object(storagePath)
                    .build());

            Map<String, String> metadata = new HashMap<>();
            metadata.put("storageType", getType().name());
            metadata.put("storagePath", storagePath);
            metadata.put("bucket", bucketName);
            metadata.put("fileSize", String.valueOf(stat.size()));
            metadata.put("contentType", stat.contentType());
            metadata.put("lastModified", stat.lastModified().toString());
            metadata.put("etag", stat.etag());

            // 添加用户自定义元数据
            if (stat.userMetadata() != null) {
                metadata.putAll(stat.userMetadata());
            }

            return metadata;
        } catch (Exception e) {
            log.error("获取MinIO文件元数据失败: {}", storagePath, e);
            throw new StorageException(StorageErrorCode.GENERIC_ERROR, "获取文件元数据失败: " + e.getMessage(), e);
        }
    }

    /**
     * 确保存储已初始化
     */
    private void ensureInitialized() throws StorageException {
        if (!initialized) {
            try {
                initialize();
            } catch (Exception e) {
                throw new StorageException(StorageErrorCode.CLIENT_INITIALIZATION_ERROR,
                        "MinIO客户端初始化失败", e);
            }
        }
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

    /**
     * 获取文件内容类型
     */
    private String getFileContentType(String storagePath) throws Exception {
        ensureInitialized();

        StatObjectResponse stat = minioClient.statObject(StatObjectArgs.builder()
                .bucket(bucketName)
                .object(storagePath)
                .build());

        return stat.contentType();
    }

    /**
     * 检查内容类型是否支持预览
     */
    private boolean isPreviewableContentType(String contentType) {
        if (contentType == null) {
            return false;
        }

        return contentType.startsWith("image/") ||
               contentType.startsWith("text/") ||
               contentType.equals("application/pdf") ||
               contentType.equals("application/json") ||
               contentType.equals("application/xml");
    }
}