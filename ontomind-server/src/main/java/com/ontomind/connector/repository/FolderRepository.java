package com.ontomind.connector.repository;

import com.ontomind.connector.model.Folder;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 文件夹仓库
 */
@Repository
public interface FolderRepository extends JpaRepository<Folder, String> {

    /**
     * 查找所有文件夹（按路径排序）
     */
    List<Folder> findAllByOrderByPathAsc();

    /**
     * 根据租户ID查找文件夹
     */
    List<Folder> findByTenantIdOrderByPathAsc(String tenantId);

    /**
     * 根据路径查找文件夹
     */
    Optional<Folder> findByPath(String path);

    /**
     * 根据父路径查找子文件夹
     */
    List<Folder> findByParentPathOrderByPathAsc(String parentPath);

    /**
     * 检查路径是否已存在
     */
    boolean existsByPath(String path);

    /**
     * 删除指定路径的文件夹
     */
    void deleteByPath(String path);

    /**
     * 检查路径是否已存在（排除指定ID）
     */
    boolean existsByPathAndIdNot(String path, String id);

    /**
     * 检查路径是否已存在（大小写不敏感）
     */
    @org.springframework.data.jpa.repository.Query(
            value = "SELECT EXISTS (SELECT 1 FROM tm_folder f WHERE LOWER(f.path) = LOWER(:path))",
            nativeQuery = true)
    boolean existsByPathIgnoreCase(@org.springframework.data.repository.query.Param("path") String path);

    /**
     * 检查路径是否已存在（大小写不敏感，排除指定ID）
     */
    @org.springframework.data.jpa.repository.Query(
            value = "SELECT EXISTS (SELECT 1 FROM tm_folder f WHERE LOWER(f.path) = LOWER(:path) AND f.id <> :excludeId)",
            nativeQuery = true)
    boolean existsByPathIgnoreCaseAndIdNot(
            @org.springframework.data.repository.query.Param("path") String path,
            @org.springframework.data.repository.query.Param("excludeId") String excludeId);

    /**
     * 查找路径以指定前缀开头的所有文件夹（用于级联更新子文件夹）
     */
    List<Folder> findByPathStartingWith(String pathPrefix);

    /**
     * 根据租户ID和存储类型查找文件夹
     */
    List<Folder> findByTenantIdAndStorageTypeOrderByPathAsc(String tenantId, Folder.StorageType storageType);

    /**
     * 根据存储类型查找所有文件夹（用于本地->MinIO迁移）
     */
    List<Folder> findByStorageType(Folder.StorageType storageType);
}
