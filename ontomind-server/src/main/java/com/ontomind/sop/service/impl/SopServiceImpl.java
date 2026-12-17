package com.ontomind.sop.service.impl;

import com.ontomind.common.exception.NotFoundException;
import com.ontomind.sop.model.Sop;
import com.ontomind.sop.model.SopRequirementVersion;
import com.ontomind.sop.model.SopVersion;
import com.ontomind.sop.repository.SopRepository;
import com.ontomind.sop.repository.SopRequirementVersionRepository;
import com.ontomind.sop.repository.SopVersionRepository;
import com.ontomind.sop.service.AgentLLMService;
import com.ontomind.sop.service.SopService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * SOP 业务流程服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SopServiceImpl implements SopService {

    private final SopRepository sopRepository;
    private final SopVersionRepository sopVersionRepository;
    private final SopRequirementVersionRepository requirementVersionRepository;

    @Override
    @Transactional
    public Sop create(Sop sop) {
        if (sop.getStatus() == null) {
            sop.setStatus(Sop.SopStatus.DRAFT);
        }
        Sop saved = sopRepository.save(sop);
        log.info("SOP 创建成功: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    public List<Sop> findAll() {
        return sopRepository.findAll();
    }

    @Override
    public org.springframework.data.domain.Page<Sop> findAll(org.springframework.data.domain.Pageable pageable) {
        return sopRepository.findAll(pageable);
    }

    @Override
    public Sop findById(String id) {
        return sopRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("SOP", id));
    }

    @Override
    @Transactional
    public Sop update(String id, Sop sop) {
        Sop existing = findById(id);
        if (sop.getName() != null) existing.setName(sop.getName());
        if (sop.getDescription() != null) existing.setDescription(sop.getDescription());
        if (sop.getRequirement() != null) existing.setRequirement(sop.getRequirement());
        if (sop.getOntologyId() != null) existing.setOntologyId(sop.getOntologyId());
        if (sop.getStatus() != null) existing.setStatus(sop.getStatus());
        if (sop.getMarkdownContent() != null) existing.setMarkdownContent(sop.getMarkdownContent());
        if (sop.getSkillId() != null) existing.setSkillId(sop.getSkillId());
        Sop saved = sopRepository.save(existing);
        log.info("SOP 更新成功: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    @Transactional
    public void delete(String id) {
        Sop existing = findById(id);
        // 先级联删除关联的版本快照，避免外键约束冲突
        sopVersionRepository.deleteBySopId(id);
        requirementVersionRepository.deleteBySopId(id);
        sopRepository.delete(existing);
        log.info("SOP 删除成功: {} ({})", existing.getName(), existing.getId());
    }

    @Override
    @Transactional
    public Sop saveMarkdown(String id, String markdownContent, String changeDescription, String changedBy, boolean createNewVersion, String versionId) {
        Sop existing = findById(id);
        String oldContent = existing.getMarkdownContent();

        // 防御性裁剪：移除可能从 LLM 流式输出中泄露的思维链
        final String finalContent;
        if (markdownContent != null) {
            String cleaned = AgentLLMService.stripThinkingFromMarkdown(markdownContent);
            if (!cleaned.equals(markdownContent)) {
                log.info("SOP saveMarkdown: 思维链裁剪 {} → {} 字符",
                        markdownContent.length(), cleaned.length());
            }
            finalContent = cleaned;
        } else {
            finalContent = null;
        }

        // 只有内容真正变化时才处理版本快照
        if (finalContent != null && !finalContent.equals(oldContent)) {
            boolean hasExistingVersions = sopVersionRepository.findFirstBySopIdOrderByVersionNumberDesc(id).isPresent();
            if (createNewVersion || !hasExistingVersions) {
                int nextVersion = getNextVersionNumber(id);
                SopVersion version = SopVersion.builder()
                        .sopId(id)
                        .versionNumber(nextVersion)
                        .markdownSnapshot(finalContent)
                        .changeDescription(changeDescription)
                        .changedBy(changedBy)
                        .build();
                sopVersionRepository.save(version);
                log.info("SOP 版本快照已创建: sopId={}, version={}", id, nextVersion);
            } else {
                // 保存到当前版本：优先使用 versionId 定位目标版本，否则回退到最新版本
                java.util.Optional<SopVersion> targetVersion;
                if (versionId != null && !versionId.isBlank()) {
                    targetVersion = sopVersionRepository.findById(versionId);
                    // 防御：确保该版本属于当前 SOP
                    targetVersion = targetVersion.filter(v -> v.getSopId().equals(id));
                    if (targetVersion.isEmpty()) {
                        log.warn("SOP saveMarkdown: versionId={} 不属于 sopId={}，回退到最新版本", versionId, id);
                        targetVersion = sopVersionRepository.findFirstBySopIdOrderByVersionNumberDesc(id);
                    }
                } else {
                    targetVersion = sopVersionRepository.findFirstBySopIdOrderByVersionNumberDesc(id);
                }
                targetVersion.ifPresent(target -> {
                    target.setMarkdownSnapshot(finalContent);
                    target.setChangeDescription(changeDescription);
                    target.setChangedBy(changedBy);
                    sopVersionRepository.save(target);
                    log.info("SOP 版本快照已更新: sopId={}, version={}, versionId={}", id, target.getVersionNumber(), target.getId());
                });
            }

            // 自动从 Markdown # 标题提取 SOP 名称（仅当名称为空或为默认值时）
            String extractedTitle = extractTitleFromMarkdown(finalContent);
            if (extractedTitle != null && !extractedTitle.isBlank()
                    && (existing.getName() == null
                        || existing.getName().isBlank()
                        || existing.getName().equals("业务流程")
                        || existing.getName().equals("untitled")
                        || existing.getName().equals("untitled-skill"))) {
                String oldName = existing.getName();
                existing.setName(extractedTitle);
                log.info("SOP 标题已从 Markdown 自动提取: '{}' → '{}'", oldName, extractedTitle);
            }
        }

        existing.setMarkdownContent(finalContent);
        Sop saved = sopRepository.save(existing);
        log.info("SOP Markdown 已保存: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    public List<SopVersion> getVersions(String sopId) {
        // 验证 SOP 存在
        findById(sopId);
        return sopVersionRepository.findBySopIdOrderByVersionNumberDesc(sopId);
    }

    @Override
    public SopVersion getVersion(String sopId, String versionId) {
        return sopVersionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("SOP版本", versionId));
    }

    @Override
    public Map<String, Object> diffVersions(String sopId, String versionId1, String versionId2) {
        SopVersion v1 = getVersion(sopId, versionId1);
        SopVersion v2 = getVersion(sopId, versionId2);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("version1", Map.of(
                "versionNumber", v1.getVersionNumber(),
                "changedBy", v1.getChangedBy() != null ? v1.getChangedBy() : "",
                "createdAt", v1.getCreatedAt() != null ? v1.getCreatedAt().toString() : ""
        ));
        result.put("version2", Map.of(
                "versionNumber", v2.getVersionNumber(),
                "changedBy", v2.getChangedBy() != null ? v2.getChangedBy() : "",
                "createdAt", v2.getCreatedAt() != null ? v2.getCreatedAt().toString() : ""
        ));
        result.put("content1", v1.getMarkdownSnapshot());
        result.put("content2", v2.getMarkdownSnapshot());
        return result;
    }

    private int getNextVersionNumber(String sopId) {
        return sopVersionRepository.findFirstBySopIdOrderByVersionNumberDesc(sopId)
                .map(v -> v.getVersionNumber() + 1)
                .orElse(1);
    }

    @Override
    @Transactional
    public Sop saveRequirement(String id, String requirement, String changeDescription, String changedBy, boolean createNewVersion, String versionId) {
        Sop existing = findById(id);
        String oldRequirement = existing.getRequirement();

        // 只有内容真正变化时才处理版本快照
        if (requirement != null && !requirement.equals(oldRequirement)) {
            boolean hasExistingVersions = requirementVersionRepository.findFirstBySopIdOrderByVersionNumberDesc(id).isPresent();
            if (createNewVersion || !hasExistingVersions) {
                int nextVersion = getNextRequirementVersionNumber(id);
                SopRequirementVersion version = SopRequirementVersion.builder()
                        .sopId(id)
                        .versionNumber(nextVersion)
                        .requirement(requirement)
                        .changeDescription(changeDescription)
                        .changedBy(changedBy)
                        .build();
                requirementVersionRepository.save(version);
                log.info("业务需求版本快照已创建: sopId={}, version={}", id, nextVersion);
            } else {
                // 保存到当前版本：优先使用 versionId 定位目标版本，否则回退到最新版本
                java.util.Optional<SopRequirementVersion> targetVersion;
                if (versionId != null && !versionId.isBlank()) {
                    targetVersion = requirementVersionRepository.findById(versionId);
                    // 防御：确保该版本属于当前 SOP
                    targetVersion = targetVersion.filter(v -> v.getSopId().equals(id));
                    if (targetVersion.isEmpty()) {
                        log.warn("SOP saveRequirement: versionId={} 不属于 sopId={}，回退到最新版本", versionId, id);
                        targetVersion = requirementVersionRepository.findFirstBySopIdOrderByVersionNumberDesc(id);
                    }
                } else {
                    targetVersion = requirementVersionRepository.findFirstBySopIdOrderByVersionNumberDesc(id);
                }
                targetVersion.ifPresent(target -> {
                    target.setRequirement(requirement);
                    target.setChangeDescription(changeDescription);
                    target.setChangedBy(changedBy);
                    requirementVersionRepository.save(target);
                    log.info("业务需求版本快照已更新: sopId={}, version={}, versionId={}", id, target.getVersionNumber(), target.getId());
                });
            }
        }

        existing.setRequirement(requirement);
        Sop saved = sopRepository.save(existing);
        log.info("业务需求已保存: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    public List<SopRequirementVersion> getRequirementVersions(String sopId) {
        findById(sopId);
        return requirementVersionRepository.findBySopIdOrderByVersionNumberDesc(sopId);
    }

    @Override
    public SopRequirementVersion getRequirementVersion(String sopId, String versionId) {
        return requirementVersionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("业务需求版本", versionId));
    }

    @Override
    @Transactional
    public void deleteRequirementVersion(String sopId, String versionId) {
        SopRequirementVersion version = getRequirementVersion(sopId, versionId);
        requirementVersionRepository.delete(version);
        log.info("业务需求版本已删除: sopId={}, version={}", sopId, version.getVersionNumber());
    }

    @Override
    @Transactional
    public void deleteVersion(String sopId, String versionId) {
        SopVersion version = getVersion(sopId, versionId);
        sopVersionRepository.delete(version);
        log.info("SOP 版本已删除: sopId={}, version={}", sopId, version.getVersionNumber());
    }

    private int getNextRequirementVersionNumber(String sopId) {
        return requirementVersionRepository.findFirstBySopIdOrderByVersionNumberDesc(sopId)
                .map(v -> v.getVersionNumber() + 1)
                .orElse(1);
    }

    /**
     * 从 Markdown 内容中提取一级标题（# 标题）。
     * 返回 # 后面的文本（去除首尾空白），如果找不到则返回 null。
     */
    private String extractTitleFromMarkdown(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return null;
        }
        // 跳过 YAML frontmatter（--- ... ---）
        String content = markdown.trim();
        if (content.startsWith("---")) {
            int closeIdx = content.indexOf("\n---", 3);
            if (closeIdx >= 0) {
                content = content.substring(closeIdx + 4).trim();
            }
        }
        // 查找第一个 "# " 开头的行（一级标题）
        for (String line : content.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("# ") && !trimmed.startsWith("## ")) {
                return trimmed.substring(2).trim();
            }
        }
        return null;
    }
}
