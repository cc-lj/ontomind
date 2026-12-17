package com.ontomind.connector.repository;

import com.ontomind.connector.model.FileUpload;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 文件上传记录仓库
 */
@Repository
public interface FileUploadRepository extends JpaRepository<FileUpload, String> {

    /**
     * 根据租户ID查找文件上传记录
     * @param tenantId 租户ID
     * @return 文件上传记录列表
     */
    List<FileUpload> findByTenantId(String tenantId);

    /** 分页查询指定租户的文件上传记录 */
    Page<FileUpload> findByTenantId(String tenantId, Pageable pageable);

    /**
     * 根据租户ID和状态查找文件上传记录
     * @param tenantId 租户ID
     * @param status 状态
     * @return 文件上传记录列表
     */
    List<FileUpload> findByTenantIdAndStatus(String tenantId, FileUpload.UploadStatus status);

    /**
     * 根据租户ID和存储类型查找文件上传记录
     * @param tenantId 租户ID
     * @param storageType 存储类型
     * @return 文件上传记录列表
     */
    List<FileUpload> findByTenantIdAndStorageType(String tenantId, FileUpload.StorageType storageType);

    /** 分页查询指定租户和存储类型的文件上传记录 */
    Page<FileUpload> findByTenantIdAndStorageType(String tenantId, FileUpload.StorageType storageType, Pageable pageable);

    /**
     * 查找所有已完成状态的文件上传记录（跨文件夹）
     * @return 文件上传记录列表
     */
    List<FileUpload> findByStatus(FileUpload.UploadStatus status);

    /**
     * 根据存储类型查找所有已完成状态的文件上传记录（跨文件夹）
     * @param status 状态
     * @param storageType 存储类型
     * @return 文件上传记录列表
     */
    List<FileUpload> findByStatusAndStorageType(FileUpload.UploadStatus status, FileUpload.StorageType storageType);

    /**
     * 查找 tenantId 以指定前缀开头的所有文件上传记录（用于文件夹重命名时级联更新文件所属路径）
     * @param tenantIdPrefix tenantId 前缀（即旧文件夹路径 + "/"）
     * @return 文件上传记录列表
     */
    List<FileUpload> findByTenantIdStartingWith(String tenantIdPrefix);

    /**
     * 判断指定目录（tenantId 即目录路径）下是否已存在同名文件（大小写不敏感，上传查重）
     */
    @Query(value = "SELECT EXISTS (SELECT 1 FROM tm_file_upload f "
            + "WHERE f.tenant_id = :tenantId AND LOWER(f.original_filename) = LOWER(:filename))",
            nativeQuery = true)
    boolean existsByTenantIdAndOriginalFilenameIgnoreCase(
            @org.springframework.data.repository.query.Param("tenantId") String tenantId,
            @org.springframework.data.repository.query.Param("filename") String filename);

    /**
     * 判断指定目录下是否已存在同名文件（大小写不敏感，排除指定记录自身，重命名查重）
     */
    @Query(value = "SELECT EXISTS (SELECT 1 FROM tm_file_upload f "
            + "WHERE f.tenant_id = :tenantId AND LOWER(f.original_filename) = LOWER(:filename) "
            + "AND f.id <> :excludeId)",
            nativeQuery = true)
    boolean existsByTenantIdAndOriginalFilenameIgnoreCaseAndIdNot(
            @org.springframework.data.repository.query.Param("tenantId") String tenantId,
            @org.springframework.data.repository.query.Param("filename") String filename,
            @org.springframework.data.repository.query.Param("excludeId") String excludeId);

    /**
     * 根据存储类型查找所有文件上传记录（用于本地->MinIO迁移）
     * @param storageType 存储类型
     * @return 文件上传记录列表
     */
    List<FileUpload> findByStorageType(FileUpload.StorageType storageType);

    /**
     * 判断指定存储路径是否已有文件记录（用于归档文件注册幂等）
     */
    boolean existsByStoragePath(String storagePath);

    /**
     * 按存储路径查找文件记录（用于登记幂等：同一存储路径只登记一次）
     */
    Optional<FileUpload> findByStoragePath(String storagePath);

    /**
     * 删除存储路径以指定前缀开头的所有文件记录（仅删 DB 记录，不删物理对象）。
     * 用于技能删除时同步清理「非结构化数据管理」中的登记记录。
     */
    long deleteByStoragePathStartingWith(String storagePathPrefix);

    /**
     * 统计「文件」数量：仅排除内部产物文件夹（决策归档 / 系统备份 / AI生成文件）。
     * 其余均计入，含根目录（default）、用户自建文件夹、以及 agent-chat / notebook / agent-skills 生成文件。
     */
    @Query("SELECT COUNT(f) FROM FileUpload f "
            + "WHERE f.tenantId NOT LIKE '/决策归档%' "
            + "AND f.tenantId NOT LIKE '/系统备份%' "
            + "AND f.tenantId NOT LIKE 'AI生成文件%'")
    long countUserFiles();
}