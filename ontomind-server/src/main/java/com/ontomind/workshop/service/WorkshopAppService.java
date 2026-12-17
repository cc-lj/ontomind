package com.ontomind.workshop.service;

import com.ontomind.workshop.model.WorkshopApp;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;

/**
 * Workshop 应用服务接口
 */
public interface WorkshopAppService {

    /** 创建应用 */
    WorkshopApp create(WorkshopApp app);

    /** 查询所有应用（轻量，不含 configJson） */
    List<WorkshopApp> findAll();

    /** 分页查询所有应用（轻量，不含 configJson） */
    Page<WorkshopApp> findAll(Pageable pageable);

    /** 搜索应用 */
    Page<WorkshopApp> search(String keyword, Pageable pageable);

    /** 根据ID查询（含 configJson） */
    WorkshopApp findById(String id);

    /** 根据发布短链查询 */
    WorkshopApp findBySlug(String slug);

    /** 更新应用 */
    WorkshopApp update(String id, WorkshopApp app);

    /** 删除应用 */
    void delete(String id);

    /** 发布应用（生成 slug） */
    WorkshopApp publish(String id);

    /** 克隆应用 */
    WorkshopApp clone(String id);

    /** 保存版本快照（createNewVersion=false 时更新最新版本） */
    WorkshopApp saveVersion(String id, String configSnapshot, String changeDescription, String changedBy, boolean createNewVersion);

    /** 获取版本历史列表 */
    List<Map<String, Object>> getVersions(String appId);

    /** 获取指定版本快照 */
    Map<String, Object> getVersion(String appId, String versionId);

    /** 恢复指定版本（创建新版本，内容为历史快照） */
    WorkshopApp restoreVersion(String appId, String versionId);

    /** 删除版本 */
    void deleteVersion(String appId, String versionId);

    /** 获取发布链接列表 */
    List<Map<String, Object>> getPublishedUrls(String appId);

    /** 下线/上线发布链接 */
    void updatePublishedUrlStatus(String urlId, String status);

    /** 删除发布链接 */
    void deletePublishedUrl(String urlId);
}
