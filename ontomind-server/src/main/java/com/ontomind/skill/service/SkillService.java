package com.ontomind.skill.service;

import com.ontomind.skill.model.Skill;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;

/**
 * 技能服务接口
 */
public interface SkillService {

    /**
     * 创建技能
     */
    Skill create(Skill skill);

    /**
     * 查询所有技能
     */
    List<Skill> findAll();

    /**
     * 分页查询所有技能
     */
    Page<Skill> findAll(Pageable pageable);

    /**
     * 根据ID查询技能
     */
    Skill findById(String id);

    /**
     * 根据本体ID查询技能列表
     */
    List<Skill> findByOntologyId(String ontologyId);

    /**
     * 分页查询指定本体下的技能
     */
    Page<Skill> findByOntologyId(String ontologyId, Pageable pageable);

    /**
     * 根据本体ID、名称和版本查找技能（同名不同版本视为不同技能）
     */
    Optional<Skill> findByOntologyIdAndNameAndVersion(String ontologyId, String name, String version);

    /**
     * 更新技能
     */
    Skill update(String id, Skill skill);

    /**
     * 删除技能
     */
    void delete(String id);

    /**
     * 执行技能
     */
    java.util.Map<String, Object> execute(String id, java.util.Map<String, Object> input);

    /**
     * 保存 Markdown，createNewVersion=false 时覆盖当前版本不创建新快照
     * @param versionId 当 createNewVersion=false 时，指定要覆盖的版本ID；为null时回退到最新版本
     */
    Skill saveMarkdown(String id, String markdownContent, String changeDescription, String changedBy, boolean createNewVersion, String versionId);

    /**
     * 导出 Skill 为 .zip 包
     */
    byte[] exportSkillPackage(String id);

    /**
     * 获取 Skill 导出文件名（从 Markdown frontmatter 提取 name）
     */
    String getSkillExportName(String id);

    /**
     * 获取版本历史
     */
    java.util.List<com.ontomind.skill.model.SkillVersion> getVersions(String skillId);

    /**
     * 获取单个版本详情
     */
    com.ontomind.skill.model.SkillVersion getVersion(String skillId, String versionId);

    /**
     * 删除版本快照
     */
    void deleteVersion(String skillId, String versionId);

    /**
     * 版本对比
     */
    java.util.Map<String, Object> diffVersions(String skillId, String versionId1, String versionId2);

    // ========================================
    // Skill 附属文件管理
    // ========================================

    /**
     * 获取 Skill 下的所有文件列表
     */
    java.util.List<com.ontomind.skill.model.SkillFile> listFiles(String skillId);

    /**
     * 获取单个文件详情
     */
    com.ontomind.skill.model.SkillFile getFile(String fileId);

    /**
     * 创建/上传文件到 Skill
     * @param binary 是否为二进制文件（二进制内容以 Base64 编码存储在 content 中）
     */
    com.ontomind.skill.model.SkillFile createFile(String skillId, String fileName, String fileType, String content, boolean binary);

    /**
     * 更新文件内容，createNewVersion=false 时覆盖当前版本不创建新快照
     * @param versionId 当 createNewVersion=false 时，指定要覆盖的版本ID；为null时回退到最新版本
     */
    com.ontomind.skill.model.SkillFile updateFileContent(String fileId, String content, String changeDescription, String changedBy, boolean createNewVersion, String versionId);

    /**
     * 重命名文件
     */
    com.ontomind.skill.model.SkillFile renameFile(String fileId, String newName);

    /**
     * 删除文件
     */
    void deleteFile(String fileId);

    /**
     * 获取文件版本历史
     */
    java.util.List<com.ontomind.skill.model.SkillFileVersion> getFileVersions(String fileId);

    /**
     * 获取单个文件版本详情
     */
    com.ontomind.skill.model.SkillFileVersion getFileVersion(String fileId, String versionId);

    /**
     * 删除文件版本快照
     */
    void deleteFileVersion(String fileId, String versionId);

    /**
     * 获取指定 Skill 版本下的文件列表（含文件名/类型/内容快照）
     * 用于版本切换时还原该版本对应的文件状态
     */
    java.util.List<java.util.Map<String, Object>> getVersionFiles(String skillId, String versionId);
}
