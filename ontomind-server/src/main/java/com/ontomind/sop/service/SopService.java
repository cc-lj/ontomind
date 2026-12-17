package com.ontomind.sop.service;

import com.ontomind.sop.model.Sop;
import com.ontomind.sop.model.SopRequirementVersion;
import com.ontomind.sop.model.SopVersion;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;

/**
 * SOP 业务流程服务接口
 */
public interface SopService {

    /** 创建 SOP */
    Sop create(Sop sop);

    /** 查询所有 SOP */
    List<Sop> findAll();

    /** 分页查询所有 SOP */
    Page<Sop> findAll(Pageable pageable);

    /** 根据ID查询 */
    Sop findById(String id);

    /** 更新 SOP */
    Sop update(String id, Sop sop);

    /** 删除 SOP */
    void delete(String id);

    /** 保存 Markdown，createNewVersion=false 时覆盖当前版本不创建新快照
     * @param versionId 当 createNewVersion=false 时，指定要覆盖的版本ID；为null时回退到最新版本
     */
    Sop saveMarkdown(String id, String markdownContent, String changeDescription, String changedBy, boolean createNewVersion, String versionId);

    /** 获取版本历史 */
    List<SopVersion> getVersions(String sopId);

    /** 获取版本详情 */
    SopVersion getVersion(String sopId, String versionId);

    /** 版本对比 */
    Map<String, Object> diffVersions(String sopId, String versionId1, String versionId2);

    /** 保存业务需求，createNewVersion=false 时覆盖当前版本不创建新快照
     * @param versionId 当 createNewVersion=false 时，指定要覆盖的版本ID；为null时回退到最新版本
     */
    Sop saveRequirement(String id, String requirement, String changeDescription, String changedBy, boolean createNewVersion, String versionId);

    /** 获取业务需求版本历史 */
    List<SopRequirementVersion> getRequirementVersions(String sopId);

    /** 获取指定版本的业务需求 */
    SopRequirementVersion getRequirementVersion(String sopId, String versionId);

    /** 删除业务需求版本 */
    void deleteRequirementVersion(String sopId, String versionId);

    /** 删除 SOP Markdown 版本 */
    void deleteVersion(String sopId, String versionId);
}
