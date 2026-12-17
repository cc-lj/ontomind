package com.ontomind.connector.service;

import com.ontomind.connector.model.Folder;

import java.util.List;

/**
 * 文件夹服务接口
 */
public interface FolderService {

    /**
     * 获取所有文件夹列表
     */
    List<Folder> listAllFolders();

    /**
     * 根据租户ID获取文件夹列表
     */
    List<Folder> listFoldersByTenantId(String tenantId);

    /**
     * 根据租户ID和存储类型获取文件夹列表
     */
    List<Folder> listFoldersByTenantIdAndStorageType(String tenantId, String storageType);

    /**
     * 创建文件夹
     * @param name 文件夹名称
     * @param path 文件夹完整路径（如 /myFolder）
     * @param tenantId 租户ID
     * @return 创建的文件夹
     */
    Folder createFolder(String name, String path, String tenantId);

    /**
     * 创建文件夹（指定存储类型）
     * @param name 文件夹名称
     * @param path 文件夹完整路径
     * @param tenantId 租户ID
     * @param storageType 存储类型（LOCAL/MINIO/S3）
     * @return 创建的文件夹
     */
    Folder createFolder(String name, String path, String tenantId, String storageType);

    /**
     * 删除文件夹（仅删除文件夹记录，不删除其中的文件）
     * @param id 文件夹ID
     */
    void deleteFolder(String id);

    /**
     * 按路径删除文件夹记录（幂等：不存在则跳过）。
     * 若该文件夹下仍有文件登记记录，先迁移到根目录再删除，避免误删。
     *
     * @param path 文件夹完整路径（如 /agent-skills/my-skill）
     */
    void deleteFolderByPath(String path);

    /**
     * 重命名文件夹（同时级联更新子文件夹的路径）
     * @param id 文件夹ID
     * @param newName 新名称
     * @return 更新后的文件夹
     */
    Folder renameFolder(String id, String newName);
}
