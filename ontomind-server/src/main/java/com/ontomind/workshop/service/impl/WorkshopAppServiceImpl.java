package com.ontomind.workshop.service.impl;

import com.ontomind.common.exception.NotFoundException;
import com.ontomind.workshop.model.WorkshopApp;
import com.ontomind.workshop.model.WorkshopAppVersion;
import com.ontomind.workshop.model.WorkshopPublishedUrl;
import com.ontomind.workshop.repository.WorkshopAppRepository;
import com.ontomind.workshop.repository.WorkshopAppVersionRepository;
import com.ontomind.workshop.repository.WorkshopPublishedUrlRepository;
import com.ontomind.workshop.service.WorkshopAppService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.text.Normalizer;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Workshop 应用服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkshopAppServiceImpl implements WorkshopAppService {

    private final WorkshopAppRepository workshopAppRepository;
    private final WorkshopAppVersionRepository versionRepository;
    private final WorkshopPublishedUrlRepository publishedUrlRepository;

    @Override
    @Transactional
    public WorkshopApp create(WorkshopApp app) {
        if (app.getStatus() == null) {
            app.setStatus(WorkshopApp.AppStatus.DRAFT);
        }
        if (app.getTheme() == null) {
            app.setTheme(WorkshopApp.AppTheme.LIGHT);
        }
        WorkshopApp saved = workshopAppRepository.save(app);
        log.info("Workshop 应用创建成功: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    public List<WorkshopApp> findAll() {
        List<WorkshopApp> apps = workshopAppRepository.findAll(
                Sort.by(Sort.Direction.DESC, "updatedAt"));
        // 列表查询清除大字段，减少传输量
        apps.forEach(this::clearConfigForList);
        return apps;
    }

    @Override
    public Page<WorkshopApp> findAll(Pageable pageable) {
        Page<WorkshopApp> page = workshopAppRepository.findAll(pageable);
        page.getContent().forEach(this::clearConfigForList);
        return page;
    }

    @Override
    public Page<WorkshopApp> search(String keyword, Pageable pageable) {
        if (keyword == null || keyword.isBlank()) {
            return findAll(pageable);
        }
        // 使用 JPQL 搜索，手动分页
        List<WorkshopApp> results = workshopAppRepository.search(keyword);
        results.forEach(this::clearConfigForList);
        int start = (int) pageable.getOffset();
        int end = Math.min(start + pageable.getPageSize(), results.size());
        if (start >= results.size()) {
            return Page.empty(pageable);
        }
        return new org.springframework.data.domain.PageImpl<>(
                results.subList(start, end), pageable, results.size());
    }

    @Override
    public WorkshopApp findById(String id) {
        return workshopAppRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("Workshop应用", id));
    }

    @Override
    public WorkshopApp findBySlug(String slug) {
        WorkshopApp app = workshopAppRepository.findByPublishedSlug(slug)
                .orElseThrow(() -> new NotFoundException("Workshop应用(slug)", slug));

        // 校验发布链接状态：只有 ACTIVE 的链接才能访问
        List<WorkshopPublishedUrl> activeUrls = publishedUrlRepository
                .findBySlugAndStatus(slug, WorkshopPublishedUrl.UrlStatus.ACTIVE);
        if (activeUrls.isEmpty()) {
            throw new NotFoundException("该发布链接已下线或不存在", slug);
        }

        return app;
    }

    @Override
    @Transactional
    public WorkshopApp update(String id, WorkshopApp app) {
        WorkshopApp existing = findById(id);
        if (app.getName() != null) existing.setName(app.getName());
        if (app.getDescription() != null) existing.setDescription(app.getDescription());
        if (app.getIcon() != null) existing.setIcon(app.getIcon());
        if (app.getOntologyModelId() != null) existing.setOntologyModelId(app.getOntologyModelId());
        if (app.getConfigJson() != null) existing.setConfigJson(app.getConfigJson());
        if (app.getTheme() != null) existing.setTheme(app.getTheme());
        if (app.getStatus() != null) existing.setStatus(app.getStatus());
        if (app.getPublishedSlug() != null) existing.setPublishedSlug(app.getPublishedSlug());
        WorkshopApp saved = workshopAppRepository.save(existing);
        log.info("Workshop 应用更新成功: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    @Transactional
    public void delete(String id) {
        WorkshopApp existing = findById(id);
        workshopAppRepository.delete(existing);
        log.info("Workshop 应用删除成功: {} ({})", existing.getName(), id);
    }

    @Override
    @Transactional
    public WorkshopApp publish(String id) {
        WorkshopApp existing = findById(id);
        // 用短 UUID 做 slug，防止 URL 被猜测
        String slug = "pub-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        // 防止重复
        while (workshopAppRepository.findByPublishedSlug(slug).isPresent()) {
            slug = "pub-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        }
        existing.setPublishedSlug(slug);
        existing.setStatus(WorkshopApp.AppStatus.PUBLISHED);
        WorkshopApp saved = workshopAppRepository.save(existing);

        // 记录发布历史
        WorkshopPublishedUrl pubUrl = WorkshopPublishedUrl.builder()
                .appId(saved.getId())
                .slug(slug)
                .versionLabel("latest")
                .status(WorkshopPublishedUrl.UrlStatus.ACTIVE)
                .build();
        publishedUrlRepository.save(pubUrl);

        log.info("Workshop 应用发布成功: {} (slug={})", saved.getName(), slug);
        return saved;
    }

    @Override
    @Transactional
    public WorkshopApp clone(String id) {
        WorkshopApp original = findById(id);
        WorkshopApp cloned = WorkshopApp.builder()
                .name(original.getName() + " (副本)")
                .description(original.getDescription())
                .icon(original.getIcon())
                .ontologyModelId(original.getOntologyModelId())
                .configJson(original.getConfigJson())
                .theme(original.getTheme())
                .status(WorkshopApp.AppStatus.DRAFT)
                .createdBy(original.getCreatedBy())
                .build();
        WorkshopApp saved = workshopAppRepository.save(cloned);
        log.info("Workshop 应用克隆成功: {} → {}", original.getName(), saved.getId());
        return saved;
    }

    // ==================== 版本管理 ====================

    @Override
    @Transactional
    public WorkshopApp saveVersion(String id, String configSnapshot, String changeDescription, String changedBy, boolean createNewVersion) {
        WorkshopApp app = findById(id);
        int maxVersion = versionRepository.findTopByAppIdOrderByVersionNumberDesc(id)
                .map(WorkshopAppVersion::getVersionNumber).orElse(0);

        if (!createNewVersion && maxVersion > 0) {
            // 覆盖最新版本
            WorkshopAppVersion latest = versionRepository.findByAppIdOrderByVersionNumberDesc(id)
                    .stream().findFirst().orElse(null);
            if (latest != null) {
                latest.setConfigSnapshot(configSnapshot);
                latest.setChangeDescription(changeDescription);
                latest.setChangedBy(changedBy);
                versionRepository.save(latest);
                log.info("Workshop 版本更新: app={} v{}", app.getName(), latest.getVersionNumber());
            }
        } else {
            // 创建新版本
            int newVersion = maxVersion + 1;
            WorkshopAppVersion version = WorkshopAppVersion.builder()
                    .appId(id)
                    .versionNumber(newVersion)
                    .configSnapshot(configSnapshot)
                    .changeDescription(changeDescription)
                    .changedBy(changedBy)
                    .build();
            versionRepository.save(version);
            log.info("Workshop 新版本创建: app={} v{}", app.getName(), newVersion);
        }
        // 同时更新应用的 configJson
        app.setConfigJson(configSnapshot);
        return workshopAppRepository.save(app);
    }

    @Override
    public List<Map<String, Object>> getVersions(String appId) {
        return versionRepository.findByAppIdOrderByVersionNumberDesc(appId).stream()
                .map(v -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", v.getId());
                    m.put("versionNumber", v.getVersionNumber());
                    m.put("changeDescription", v.getChangeDescription());
                    m.put("changedBy", v.getChangedBy());
                    m.put("createdAt", v.getCreatedAt());
                    return m;
                }).collect(Collectors.toList());
    }

    @Override
    public Map<String, Object> getVersion(String appId, String versionId) {
        WorkshopAppVersion v = versionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("Workshop版本", versionId));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.getId());
        m.put("versionNumber", v.getVersionNumber());
        m.put("configSnapshot", v.getConfigSnapshot());
        m.put("changeDescription", v.getChangeDescription());
        m.put("changedBy", v.getChangedBy());
        m.put("createdAt", v.getCreatedAt());
        return m;
    }

    @Override
    @Transactional
    public WorkshopApp restoreVersion(String appId, String versionId) {
        Map<String, Object> version = getVersion(appId, versionId);
        String configSnapshot = (String) version.get("configSnapshot");
        if (configSnapshot == null || configSnapshot.isBlank()) {
            throw new NotFoundException("版本快照内容为空", versionId);
        }
        WorkshopApp app = findById(appId);
        // 恢复版本：先保存当前状态为新版本，再应用历史快照
        saveVersion(appId, configSnapshot, "恢复到 v" + version.get("versionNumber"), "系统", true);
        app.setConfigJson(configSnapshot);
        return workshopAppRepository.save(app);
    }

    @Override
    @Transactional
    public void deleteVersion(String appId, String versionId) {
        versionRepository.deleteById(versionId);
        log.info("Workshop 版本删除: appId={} versionId={}", appId, versionId);
    }

    @Override
    public List<Map<String, Object>> getPublishedUrls(String appId) {
        return publishedUrlRepository.findByAppIdOrderByCreatedAtDesc(appId).stream().map(url -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", url.getId());
            m.put("slug", url.getSlug());
            m.put("versionLabel", url.getVersionLabel());
            m.put("status", url.getStatus().name());
            m.put("createdAt", url.getCreatedAt() != null ? url.getCreatedAt().toString() : null);
            return m;
        }).collect(Collectors.toList());
    }

    @Override
    @Transactional
    public void updatePublishedUrlStatus(String urlId, String status) {
        WorkshopPublishedUrl url = publishedUrlRepository.findById(urlId)
                .orElseThrow(() -> new NotFoundException("发布链接", urlId));
        url.setStatus(WorkshopPublishedUrl.UrlStatus.valueOf(status.toUpperCase()));
        publishedUrlRepository.save(url);
        log.info("Workshop 发布链接状态更新: slug={}, status={}", url.getSlug(), status);
    }

    @Override
    @Transactional
    public void deletePublishedUrl(String urlId) {
        publishedUrlRepository.deleteById(urlId);
        log.info("Workshop 发布链接删除: id={}", urlId);
    }

    /** 清除列表项中的大字段 */
    private void clearConfigForList(WorkshopApp app) {
        app.setConfigJson(null);
    }
}
