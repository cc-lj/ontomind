package com.ontomind.connector.service;

import com.ontomind.connector.model.FileUpload;
import com.ontomind.connector.model.TableSchema;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 文件上传服务接口
 */
public interface FileUploadService {

    /**
     * 上传文件
     * @param file 上传的文件
     * @param tenantId 租户ID
     * @param configJson 配置文件（可选）
     * @return 文件上传记录
     */
    default FileUpload uploadFile(MultipartFile file, String tenantId, String configJson) {
        return uploadFile(file, tenantId, configJson, false);
    }

    /**
     * 上传文件（可选同名冲突自动重命名）
     * @param autoRenameOnConflict 当前目录存在同名文件时，是否自动追加序号（名称_1、名称_2…）继续上传
     */
    FileUpload uploadFile(MultipartFile file, String tenantId, String configJson, boolean autoRenameOnConflict);

    /**
     * 获取文件上传记录
     * @param id 文件上传记录ID
     * @return 文件上传记录
     */
    FileUpload getFileUpload(String id);

    /**
     * 获取租户下的所有文件上传记录
     * @param tenantId 租户ID
     * @return 文件上传记录列表
     */
    List<FileUpload> listFileUploads(String tenantId);

    /**
     * 获取租户下指定存储类型的文件上传记录
     * @param tenantId 租户ID
     * @param storageType 存储类型（LOCAL/MINIO/S3），为空则返回全部
     * @return 文件上传记录列表
     */
    List<FileUpload> listFileUploads(String tenantId, String storageType);

    /** 分页查询指定租户和存储类型的文件上传记录 */
    Page<FileUpload> listFileUploads(String tenantId, String storageType, Pageable pageable);

    /**
     * 获取所有已完成的文件上传记录（跨文件夹）
     * @return 文件上传记录列表
     */
    List<FileUpload> listAllCompletedFileUploads();

    /**
     * 获取指定存储类型的所有已完成文件上传记录（跨文件夹）
     * @param storageType 存储类型（LOCAL/MINIO/S3），为空则返回全部
     * @return 文件上传记录列表
     */
    List<FileUpload> listAllCompletedFileUploads(String storageType);

    /**
     * 删除文件上传记录
     * @param id 文件上传记录ID
     */
    void deleteFileUpload(String id);

    /**
     * 获取文件内容预览
     * @param fileUploadId 文件上传记录ID
     * @param limit 限制行数
     * @return 预览内容
     */
    List<List<String>> previewFileContent(String fileUploadId, int limit);

    /**
     * 测试文件解析
     * @param fileUploadId 文件上传记录ID
     * @param configJson   导入侧覆盖配置（可覆盖 hasHeader/headerRowIndex），可为 null
     * @return 测试结果
     */
    FileParseTestResult testFileParse(String fileUploadId, String configJson);

    /**
     * 单次读取文件，一次得到表结构、样本数据与总行数。
     * 用于数据导入的「结构预览」：避免原先 testFileParse + previewFileContent + countFileRows
     * 各自独立下载/解析大文件（对象存储下要下载 3 遍）造成的卡顿。
     *
     * @param fileUploadId 文件上传记录ID
     * @param sampleLimit  样本数据最大行数
     * @param configJson   导入侧覆盖配置（可覆盖 hasHeader/headerRowIndex），可为 null
     * @return 预览结果（schema + 样本 + 总行数）
     */
    FilePreviewResult parseFilePreview(String fileUploadId, int sampleLimit, String configJson);

    /**
     * 获取文件下载URL
     * @param fileUploadId 文件上传记录ID
     * @param expiresInSeconds URL有效期（秒）
     * @return 下载URL
     */
    String getFileDownloadUrl(String fileUploadId, int expiresInSeconds);

    /**
     * 获取文件预览URL（仅支持可预览的文件类型）
     * @param fileUploadId 文件上传记录ID
     * @return 预览URL，如果不支持预览则返回null
     */
    String getFilePreviewUrl(String fileUploadId);

    /**
     * 更新文件内容（在线编辑，覆盖写入）
     * @param id 文件上传记录ID
     * @param content 新的文件内容
     * @return 更新后的文件上传记录
     */
    FileUpload updateFileContent(String id, String content);

    /**
     * 重命名文件上传记录（修改原始文件名）
     * @param id 文件上传记录ID
     * @param newName 新文件名
     * @return 更新后的文件上传记录
     */
    FileUpload renameFileUpload(String id, String newName);

    /**
     * 更新文件记录的存储位置（物理对象已由调用方搬运到新位置后调用）。
     * 用于把导入的源 TTL 从租户目录移动到「本体模型/&lt;模型名&gt;/source/」归档目录。
     *
     * @param id          文件上传记录ID
     * @param storagePath 新的对象键/存储路径
     * @param storageType 新的存储类型
     * @param folderPath  归入的文件管理器目录路径（如 /本体模型/教育本体模型）；为空则不改目录
     * @return 更新后的文件上传记录
     */
    FileUpload updateStorageLocation(String id, String storagePath, FileUpload.StorageType storageType, String folderPath);

    /**
     * 登记一个已存在于对象存储中的文件（由 Agent 生成并上传到 MinIO），
     * 创建对应的文件上传记录并自动补建父文件夹，使其出现在「非结构化数据管理」中。
     *
     * @param originalFilename 原始文件名
     * @param fileType         文件类型（CSV/EXCEL/JSON/XML/TEXT 等），为空时按扩展名推断
     * @param fileSize         文件大小（字节）
     * @param storageType      存储类型（LOCAL/MINIO/S3），为空默认 MINIO
     * @param storagePath      对象存储键（如 agent-chat/{sessionId}/xxx.html）
     * @param tenantId         文件夹路径（如 /agent-chat/{sessionId}）
     * @return 登记后的文件上传记录
     */
    FileUpload registerFile(String originalFilename, String fileType, Long fileSize,
                            String storageType, String storagePath, String tenantId);

    /**
     * 登记/更新系统归档文件（如本体版本 TTL）：按 storagePath 幂等，
     * 不存在则创建文件记录并自动补建目录，已存在则更新文件名/大小/目录归属。
     *
     * @param originalFilename 展示文件名
     * @param fileType         文件类型（为空按扩展名推断）
     * @param fileSize         文件大小（字节）
     * @param storagePath      MinIO 对象键
     * @param tenantId         所属目录路径（如 /本体模型/教育本体模型）
     * @return 文件上传记录
     */
    FileUpload upsertArchivedFile(String originalFilename, String fileType, Long fileSize,
                                  String storagePath, String tenantId);

    /**
     * 删除存储路径以指定前缀开头的所有文件登记记录（仅删 DB 记录，不删物理对象）。
     * 用于技能删除时同步清理「非结构化数据管理」中的登记记录。
     *
     * @param storagePathPrefix 存储路径前缀（如 agent-skills/{skill_name}/）
     * @return 删除的记录数
     */
    int deleteRegisteredByStoragePathPrefix(String storagePathPrefix);

    /**
     * 统计「文件」数量（仅排除内部产物文件夹：决策归档 / 系统备份 / AI生成文件；
     * agent-chat / notebook / agent-skills 生成文件计入）。
     *
     * @return 文件记录数
     */
    long countUserFiles();

    /**
     * 文件解析测试结果
     */
    record FileParseTestResult(boolean success, String message, TableSchema tableSchema) {}

    /**
     * 文件预览结果：一次读取得到的表结构、样本数据与总行数
     */
    record FilePreviewResult(TableSchema tableSchema, List<List<String>> sampleData, int totalRows) {}
}