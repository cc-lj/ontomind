package com.ontomind.skill.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.skill.model.Skill;
import com.ontomind.skill.model.SkillFile;
import com.ontomind.skill.model.SkillFileVersion;
import com.ontomind.skill.repository.SkillFileRepository;
import com.ontomind.skill.repository.SkillFileVersionRepository;
import com.ontomind.skill.repository.SkillRepository;
import com.ontomind.skill.repository.SkillVersionRepository;
import com.ontomind.skill.service.SkillService;
import com.ontomind.sop.service.AgentLLMService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * 技能服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SkillServiceImpl implements SkillService {

    private final SkillRepository skillRepository;
    private final ObjectMapper objectMapper;
    private final SkillVersionRepository skillVersionRepository;
    private final SkillFileRepository skillFileRepository;
    private final SkillFileVersionRepository skillFileVersionRepository;

    @Override
    @Transactional
    public Skill create(Skill skill) {
        Skill saved = skillRepository.save(skill);
        log.info("技能创建成功: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    public List<Skill> findAll() {
        return skillRepository.findAll();
    }

    @Override
    public org.springframework.data.domain.Page<Skill> findAll(org.springframework.data.domain.Pageable pageable) {
        return skillRepository.findAll(pageable);
    }

    @Override
    public Skill findById(String id) {
        return skillRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("技能", id));
    }

    @Override
    public List<Skill> findByOntologyId(String ontologyId) {
        return skillRepository.findByOntologyId(ontologyId);
    }

    @Override
    public org.springframework.data.domain.Page<Skill> findByOntologyId(String ontologyId, org.springframework.data.domain.Pageable pageable) {
        return skillRepository.findByOntologyId(ontologyId, pageable);
    }

    @Override
    public Optional<Skill> findByOntologyIdAndNameAndVersion(String ontologyId, String name, String version) {
        return skillRepository.findByOntologyIdAndNameAndVersion(ontologyId, name, version);
    }

    @Override
    @Transactional
    public Skill update(String id, Skill skill) {
        Skill existing = findById(id);
        if (skill.getName() != null) {
            existing.setName(skill.getName());
        }
        if (skill.getDescription() != null) {
            existing.setDescription(skill.getDescription());
        }
        if (skill.getVersion() != null) {
            existing.setVersion(skill.getVersion());
        }
        if (skill.getInputSchemaJson() != null) {
            existing.setInputSchemaJson(skill.getInputSchemaJson());
        }
        if (skill.getOutputSchemaJson() != null) {
            existing.setOutputSchemaJson(skill.getOutputSchemaJson());
        }
        if (skill.getStepsJson() != null) {
            existing.setStepsJson(skill.getStepsJson());
        }
        if (skill.getExecutionMode() != null) {
            existing.setExecutionMode(skill.getExecutionMode());
        }
        if (skill.getStatus() != null) {
            existing.setStatus(skill.getStatus());
        }
        if (skill.getMarkdownContent() != null) {
            existing.setMarkdownContent(skill.getMarkdownContent());
        }
        Skill saved = skillRepository.save(existing);
        log.info("技能更新成功: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    @Transactional
    public void delete(String id) {
        Skill existing = findById(id);
        skillRepository.delete(existing);
        log.info("技能删除成功: {} ({})", existing.getName(), existing.getId());
    }

    @Override
    public Map<String, Object> execute(String id, Map<String, Object> input) {
        Skill skill = findById(id);

        if (skill.getStatus() != Skill.SkillStatus.ACTIVE) {
            throw new BusinessException("技能未激活，无法执行: " + skill.getName());
        }

        log.info("执行技能: {} ({}), 模式: {}", skill.getName(), skill.getId(), skill.getExecutionMode());

        // TODO: 根据执行模式实际调用不同后端
        // AI_AGENT -> 调用 Python Agent 服务
        // API_CALL -> 调用外部 API
        // HUMAN -> 创建人工任务

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("skillId", id);
        result.put("skillName", skill.getName());
        result.put("executionMode", skill.getExecutionMode().name());
        result.put("status", "completed");
        result.put("message", "技能执行完成（模拟结果）");
        result.put("output", Map.of("result", "模拟执行结果"));

        return result;
    }

    // ========================================
    // Markdown 版本管理
    // ========================================

    @Override
    @Transactional
    public Skill saveMarkdown(String id, String markdownContent, String changeDescription, String changedBy, boolean createNewVersion, String versionId) {
        Skill existing = findById(id);
        String oldContent = existing.getMarkdownContent();

        // 防御性裁剪：移除可能从 LLM 流式输出中泄露的思维链
        final String finalContent;
        if (markdownContent != null) {
            String cleaned = AgentLLMService.stripThinkingFromMarkdown(markdownContent);
            if (!cleaned.equals(markdownContent)) {
                log.info("Skill saveMarkdown: 思维链裁剪 {} → {} 字符",
                        markdownContent.length(), cleaned.length());
            }
            finalContent = cleaned;
        } else {
            finalContent = null;
        }

        // 保护性检查：不允许用空白内容覆盖已有内容
        if ((finalContent == null || finalContent.isBlank()) && oldContent != null && !oldContent.isBlank()) {
            log.warn("Skill saveMarkdown: 尝试用空白内容覆盖已有 Skill 内容，跳过保存 skillId={}", id);
            return existing;
        }

        if (finalContent != null && !finalContent.equals(oldContent)) {
            // 1) 先持久化 Skill 实体和同步文件表（确保后续创建文件版本快照时捕获的是最新内容）
            existing.setMarkdownContent(finalContent);
            Skill saved = skillRepository.save(existing);
            upsertSkillFile(id, "SKILL.md", "md", finalContent);

            // 2) 使用悲观锁查询最新版本（SELECT FOR UPDATE），防止并发版本号跳跃
            java.util.Optional<com.ontomind.skill.model.SkillVersion> latestVersion = skillVersionRepository.findTopBySkillIdOrderByVersionNumberDesc(id);
            boolean hasExistingVersions = latestVersion.isPresent();
            if (createNewVersion || !hasExistingVersions) {
                int nextVersion = latestVersion
                        .map(v -> v.getVersionNumber() + 1)
                        .orElse(1);
                com.ontomind.skill.model.SkillVersion version = com.ontomind.skill.model.SkillVersion.builder()
                        .skillId(id)
                        .versionNumber(nextVersion)
                        .markdownSnapshot(finalContent)
                        .changeDescription(changeDescription)
                        .changedBy(changedBy)
                        .build();
                com.ontomind.skill.model.SkillVersion savedVersion = skillVersionRepository.save(version);
                log.info("Skill 版本快照已创建: skillId={}, version={}", id, nextVersion);

                // 同步为当前所有 SkillFile 创建版本快照（此时文件内容已通过 upsertSkillFile 更新）
                // 绑定到此 SkillVersion，确保后续切换版本时能还原该版本的文件列表
                List<SkillFile> currentFiles = skillFileRepository.findBySkillIdOrderByFileNameAsc(id);
                for (SkillFile file : currentFiles) {
                    if (file.getContent() != null && !file.getContent().isBlank()) {
                        SkillFileVersion fileVersion = SkillFileVersion.builder()
                                .skillFileId(file.getId())
                                .skillVersionId(savedVersion.getId())
                                .versionNumber(nextVersion)
                                .contentSnapshot(file.getContent())
                                .changeDescription(changeDescription)
                                .changedBy(changedBy)
                                .build();
                        skillFileVersionRepository.save(fileVersion);
                    }
                }
                log.info("Skill 版本文件快照已创建: skillId={}, version={}, fileCount={}", id, nextVersion, currentFiles.size());
            } else {
                // 保存到当前版本：优先使用 versionId 定位目标版本，否则回退到最新版本
                java.util.Optional<com.ontomind.skill.model.SkillVersion> targetVersion;
                if (versionId != null && !versionId.isBlank()) {
                    targetVersion = skillVersionRepository.findById(versionId);
                    // 防御：确保该版本属于当前 Skill
                    targetVersion = targetVersion.filter(v -> v.getSkillId().equals(id));
                    if (targetVersion.isEmpty()) {
                        log.warn("Skill saveMarkdown: versionId={} 不属于 skillId={}，回退到最新版本", versionId, id);
                        targetVersion = latestVersion;
                    }
                } else {
                    targetVersion = latestVersion;
                }
                targetVersion.ifPresent(target -> {
                    target.setMarkdownSnapshot(finalContent);
                    target.setChangeDescription(changeDescription);
                    target.setChangedBy(changedBy);
                    skillVersionRepository.save(target);
                    log.info("Skill 版本快照已更新: skillId={}, version={}, versionId={}", id, target.getVersionNumber(), target.getId());

                    // 同步刷新该版本下的所有文件快照（确保版本切换时文件内容与版本一致）
                    List<SkillFileVersion> existingFileVersions = skillFileVersionRepository
                            .findBySkillVersionIdOrderBySkillFileId(target.getId());
                    List<SkillFile> currentFiles = skillFileRepository.findBySkillIdOrderByFileNameAsc(id);
                    for (SkillFile file : currentFiles) {
                        if (file.getContent() != null && !file.getContent().isBlank()) {
                            existingFileVersions.stream()
                                    .filter(fv -> fv.getSkillFileId().equals(file.getId()))
                                    .findFirst()
                                    .ifPresentOrElse(
                                            fv -> {
                                                fv.setContentSnapshot(file.getContent());
                                                fv.setChangeDescription(changeDescription);
                                                fv.setChangedBy(changedBy);
                                                skillFileVersionRepository.save(fv);
                                            },
                                            () -> {
                                                SkillFileVersion fv = SkillFileVersion.builder()
                                                        .skillFileId(file.getId())
                                                        .skillVersionId(target.getId())
                                                        .versionNumber(target.getVersionNumber())
                                                        .contentSnapshot(file.getContent())
                                                        .changeDescription(changeDescription)
                                                        .changedBy(changedBy)
                                                        .build();
                                                skillFileVersionRepository.save(fv);
                                            }
                                    );
                        }
                    }
                    log.info("Skill 版本文件快照已刷新: versionId={}, fileCount={}", target.getId(), currentFiles.size());
                });
            }

            log.info("Skill Markdown 已保存: {} ({})", saved.getName(), saved.getId());
            return saved;
        }

        // 内容未变化或 finalContent 为 null：跳过版本快照，但保持实体和文件同步
        if (finalContent != null) {
            existing.setMarkdownContent(finalContent);
        }
        Skill saved = skillRepository.save(existing);
        if (finalContent != null) {
            upsertSkillFile(id, "SKILL.md", "md", finalContent);
        }

        log.info("Skill Markdown 已保存: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    /**
     * 将 SKILL.md 同步到 tm_skill_file（如有则更新，否则创建）
     */
    private void upsertSkillFile(String skillId, String fileName, String fileType, String content) {
        if (content == null || content.isBlank()) {
            log.warn("upsertSkillFile: 内容为空，跳过 SKILL.md 文件同步");
            return;
        }
        skillFileRepository.findBySkillIdAndFileName(skillId, fileName)
                .ifPresentOrElse(
                        f -> { f.setContent(content); skillFileRepository.save(f); },
                        () -> skillFileRepository.save(SkillFile.builder()
                                .skillId(skillId)
                                .fileName(fileName)
                                .fileType(fileType)
                                .content(content)
                                .build())
                );
    }

    /**
     * 从 Markdown YAML frontmatter 中提取字段值
     * 优先在 --- ... --- 之间的 frontmatter 区域搜索，
     * 若无 frontmatter 则在前 500 个字符中搜索（YAML 区域通常在文档头部），
     * 避免匹配正文中偶然出现的同名行。
     */
    private String extractYamlField(String markdown, String key) {
        if (markdown == null || markdown.isBlank()) return null;
        // 提取 YAML frontmatter 区域（第一个 --- 到第二个 --- 之间）
        String frontmatter = extractFrontmatter(markdown);
        String searchText;
        if (frontmatter != null && !frontmatter.isBlank()) {
            searchText = frontmatter;
        } else {
            // 无 frontmatter 定界符时，仅搜索文档前 500 字符（YAML 区域通常在头部）
            searchText = markdown.length() > 500 ? markdown.substring(0, 500) : markdown;
        }
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("^" + key + "\\s*:\\s*(.+)$", java.util.regex.Pattern.MULTILINE);
        java.util.regex.Matcher m = p.matcher(searchText);
        if (m.find()) {
            String value = m.group(1).trim();
            // 去掉可能的引号（双引号和单引号）
            if ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length() - 1);
            }
            // 去掉行尾 YAML 注释（如 name: my-skill # 这是注释）
            int commentIdx = value.indexOf(" #");
            if (commentIdx >= 0) {
                value = value.substring(0, commentIdx).trim();
            }
            return value;
        }
        return null;
    }

    /**
     * 提取 Markdown 中 YAML frontmatter 的内容（--- ... --- 之间的部分）
     * 容错：处理 BOM 头、--- 不在首行、缺少闭合 --- 等情况
     */
    private String extractFrontmatter(String markdown) {
        if (markdown == null || markdown.isBlank()) return null;
        // 去除 BOM（﻿）和首尾空白
        String trimmed = markdown.replace("﻿", "").trim();
        // 查找第一个 "---"（可能在行首，也可能不在首行）
        int firstDash = trimmed.indexOf("---");
        if (firstDash < 0) return null;
        // "---" 必须紧跟在行首或换行符后，避免匹配正文中的 "---"
        if (firstDash > 0 && trimmed.charAt(firstDash - 1) != '\n') return null;
        // 跳过 "---" 行（含紧随的换行符）
        int afterOpen = trimmed.indexOf("\n", firstDash);
        if (afterOpen < 0) return null; // 只有一行 "---"，无 frontmatter 内容
        int start = afterOpen + 1;
        // 查找闭合 "---"（必须是独立行，前后为行边界）
        int end = findClosingFrontmatterDash(trimmed, start);
        if (end < 0) {
            // 无闭合 ---：取第一段连续的 YAML 风格 key:value 行
            return extractYamlLinesUntilBlank(trimmed, start);
        }
        return trimmed.substring(start, end).trim();
    }

    /** 找到 frontmatter 的闭合 ---（独立行，前后为换行或字符串边界） */
    private int findClosingFrontmatterDash(String text, int fromIndex) {
        int searchFrom = fromIndex;
        while (true) {
            int dash = text.indexOf("---", searchFrom);
            if (dash < 0) return -1;
            // 前面必须是换行符
            if (dash > 0 && text.charAt(dash - 1) != '\n') {
                searchFrom = dash + 3;
                continue;
            }
            // 后面必须是换行符或字符串结束
            int after = dash + 3;
            if (after < text.length() && text.charAt(after) != '\n' && text.charAt(after) != '\r') {
                searchFrom = dash + 3;
                continue;
            }
            return dash;
        }
    }

    /** 无闭合 --- 时，提取从 start 位置到第一个空行之间的 YAML 风格 key:value 行 */
    private String extractYamlLinesUntilBlank(String text, int start) {
        StringBuilder sb = new StringBuilder();
        int pos = start;
        while (pos < text.length()) {
            int lineEnd = text.indexOf('\n', pos);
            if (lineEnd < 0) lineEnd = text.length();
            String line = text.substring(pos, lineEnd).trim();
            if (line.isEmpty()) break;
            if (!line.matches("^[a-zA-Z_][a-zA-Z0-9_-]*\\s*:.*")) break;
            sb.append(line).append('\n');
            if (lineEnd >= text.length()) break;
            pos = lineEnd + 1;
        }
        return sb.toString().trim();
    }

    @Override
    public String getSkillExportName(String id) {
        Skill skill = findById(id);
        String name = null;
        String version = null;
        if (skill.getMarkdownContent() != null && !skill.getMarkdownContent().isBlank()) {
            name = extractYamlField(skill.getMarkdownContent(), "name");
            version = extractYamlField(skill.getMarkdownContent(), "version");
        }
        if (name == null || name.isBlank()) {
            name = skill.getName();
        }
        // 优先使用 YAML frontmatter 中的 version，否则回退到 Skill.version 字段
        if (version == null || version.isBlank()) {
            version = skill.getVersion();
        }
        if (version != null && !version.isBlank()) {
            return name + "_v" + version;
        }
        return name;
    }

    @Override
    public byte[] exportSkillPackage(String id) {
        Skill skill = findById(id);

        // 从 Markdown frontmatter 中提取 name 作为文件夹名
        String folderName = extractYamlField(skill.getMarkdownContent(), "name");
        if (folderName == null || folderName.isBlank()) {
            folderName = skill.getName();
        }

        // 从 tm_skill_file 获取所有文件
        List<SkillFile> files = skillFileRepository.findBySkillIdOrderByFileNameAsc(id);

        if (files.isEmpty() && (skill.getMarkdownContent() == null || skill.getMarkdownContent().isBlank())) {
            throw new BusinessException("Skill 无任何文件可导出");
        }

        try {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(baos);

            if (files.isEmpty()) {
                // 兼容：从 Skill.markdownContent 打包
                // 直接放在 zip 根目录，避免解压后多嵌套一层目录
                java.util.zip.ZipEntry skillMd = new java.util.zip.ZipEntry("SKILL.md");
                zos.putNextEntry(skillMd);
                zos.write(skill.getMarkdownContent().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zos.closeEntry();
            } else {
                // 打包所有文件（直接放在 zip 根目录，zip 文件名本身已标识 skill）
                for (SkillFile file : files) {
                    if (file.getContent() == null || file.getContent().isBlank()) continue;
                    byte[] fileBytes = file.isBinary()
                            ? java.util.Base64.getDecoder().decode(file.getContent())
                            : file.getContent().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry(file.getFileName());
                    zos.putNextEntry(entry);
                    zos.write(fileBytes);
                    zos.closeEntry();
                }
            }

            zos.finish();
            zos.close();
            log.info("Skill 包已导出: {} ({})，共 {} 个文件", folderName, skill.getId(), files.size());
            return baos.toByteArray();
        } catch (java.io.IOException e) {
            log.error("导出 Skill 包失败: {}", e.getMessage(), e);
            throw new RuntimeException("导出失败: " + e.getMessage(), e);
        }
    }

    @Override
    public java.util.List<com.ontomind.skill.model.SkillVersion> getVersions(String skillId) {
        findById(skillId);
        return skillVersionRepository.findBySkillIdOrderByVersionNumberDesc(skillId);
    }

    @Override
    public com.ontomind.skill.model.SkillVersion getVersion(String skillId, String versionId) {
        return skillVersionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("Skill版本", versionId));
    }

    @Override
    @Transactional
    public void deleteVersion(String skillId, String versionId) {
        com.ontomind.skill.model.SkillVersion version = getVersion(skillId, versionId);
        skillVersionRepository.delete(version);
        log.info("Skill 版本已删除: skillId={}, version={}", skillId, version.getVersionNumber());
    }

    @Override
    public java.util.Map<String, Object> diffVersions(String skillId, String versionId1, String versionId2) {
        com.ontomind.skill.model.SkillVersion v1 = skillVersionRepository.findById(versionId1)
                .orElseThrow(() -> new NotFoundException("Skill版本", versionId1));
        com.ontomind.skill.model.SkillVersion v2 = skillVersionRepository.findById(versionId2)
                .orElseThrow(() -> new NotFoundException("Skill版本", versionId2));

        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("version1", java.util.Map.of(
                "versionNumber", v1.getVersionNumber(),
                "changedBy", v1.getChangedBy() != null ? v1.getChangedBy() : "",
                "createdAt", v1.getCreatedAt() != null ? v1.getCreatedAt().toString() : ""
        ));
        result.put("version2", java.util.Map.of(
                "versionNumber", v2.getVersionNumber(),
                "changedBy", v2.getChangedBy() != null ? v2.getChangedBy() : "",
                "createdAt", v2.getCreatedAt() != null ? v2.getCreatedAt().toString() : ""
        ));
        result.put("content1", v1.getMarkdownSnapshot());
        result.put("content2", v2.getMarkdownSnapshot());
        return result;
    }

    // ========================================
    // Skill 附属文件管理
    // ========================================

    @Override
    public List<SkillFile> listFiles(String skillId) {
        // 验证 Skill 存在
        findById(skillId);
        List<SkillFile> files = skillFileRepository.findBySkillIdOrderByFileNameAsc(skillId);
        // 列表接口只返回文件元数据，不返回正文 content（大文件/二进制 Base64 会拖慢页面）；
        // 正文由 getFile 按需返回
        for (SkillFile file : files) {
            file.setContent(null);
        }
        return files;
    }

    @Override
    public SkillFile getFile(String fileId) {
        return skillFileRepository.findById(fileId)
                .orElseThrow(() -> new NotFoundException("Skill文件", fileId));
    }

    @Override
    @Transactional
    public SkillFile createFile(String skillId, String fileName, String fileType, String content, boolean binary) {
        // 验证 Skill 存在
        findById(skillId);

        // 自动推断文件类型
        String resolvedType = (fileType != null && !fileType.isBlank()) ? fileType : inferFileType(fileName);

        SkillFile file = SkillFile.builder()
                .skillId(skillId)
                .fileName(fileName)
                .fileType(resolvedType)
                .content(content != null ? content : "")
                .binary(binary)
                .build();
        SkillFile saved = skillFileRepository.save(file);
        log.info("Skill 文件已创建: skillId={}, fileName={}, binary={}", skillId, fileName, binary);
        return saved;
    }

    @Override
    @Transactional
    public SkillFile updateFileContent(String fileId, String content, String changeDescription, String changedBy, boolean createNewVersion, String versionId) {
        SkillFile existing = getFile(fileId);
        String oldContent = existing.getContent();

        // 只有内容真正变化时才处理版本快照
        if (content != null && !content.equals(oldContent)) {
            boolean hasExistingVersions = skillFileVersionRepository.findFirstBySkillFileIdOrderByVersionNumberDesc(fileId).isPresent();
            if (createNewVersion || !hasExistingVersions) {
                int nextVersion = skillFileVersionRepository
                        .findFirstBySkillFileIdOrderByVersionNumberDesc(fileId)
                        .map(v -> v.getVersionNumber() + 1)
                        .orElse(1);
                SkillFileVersion version = SkillFileVersion.builder()
                        .skillFileId(fileId)
                        .versionNumber(nextVersion)
                        .contentSnapshot(content)
                        .changeDescription(changeDescription)
                        .changedBy(changedBy)
                        .build();
                skillFileVersionRepository.save(version);
                log.info("Skill 文件版本快照已创建: fileId={}, version={}", fileId, nextVersion);
            } else {
                // 保存到当前版本：优先使用 versionId 定位目标版本，否则回退到最新版本
                java.util.Optional<SkillFileVersion> targetVersion;
                if (versionId != null && !versionId.isBlank()) {
                    targetVersion = skillFileVersionRepository.findById(versionId);
                    // 防御：确保该版本属于当前文件
                    targetVersion = targetVersion.filter(v -> v.getSkillFileId().equals(fileId));
                    if (targetVersion.isEmpty()) {
                        log.warn("Skill updateFileContent: versionId={} 不属于 fileId={}，回退到最新版本", versionId, fileId);
                        targetVersion = skillFileVersionRepository.findFirstBySkillFileIdOrderByVersionNumberDesc(fileId);
                    }
                } else {
                    targetVersion = skillFileVersionRepository.findFirstBySkillFileIdOrderByVersionNumberDesc(fileId);
                }
                targetVersion.ifPresent(target -> {
                    target.setContentSnapshot(content);
                    target.setChangeDescription(changeDescription);
                    target.setChangedBy(changedBy);
                    skillFileVersionRepository.save(target);
                    log.info("Skill 文件版本快照已更新: fileId={}, version={}, versionId={}", fileId, target.getVersionNumber(), target.getId());
                });
            }
        }

        existing.setContent(content);
        SkillFile saved = skillFileRepository.save(existing);

        // 如果更新的是 SKILL.md，同步更新 Skill.markdownContent
        if ("SKILL.md".equals(existing.getFileName()) && content != null) {
            try {
                Skill skill = findById(existing.getSkillId());
                skill.setMarkdownContent(content);
                skillRepository.save(skill);
            } catch (NotFoundException ignored) {
                // Skill 可能已被删除，忽略
            }
        }

        log.info("Skill 文件内容已更新: fileId={}, fileName={}", fileId, existing.getFileName());
        return saved;
    }

    @Override
    @Transactional
    public SkillFile renameFile(String fileId, String newName) {
        SkillFile existing = getFile(fileId);
        String oldName = existing.getFileName();
        existing.setFileName(newName);
        // 同步更新文件类型
        existing.setFileType(inferFileType(newName));
        SkillFile saved = skillFileRepository.save(existing);
        log.info("Skill 文件已重命名: fileId={}, {} -> {}", fileId, oldName, newName);
        return saved;
    }

    @Override
    @Transactional
    public void deleteFile(String fileId) {
        SkillFile existing = getFile(fileId);
        // 级联删除版本快照
        List<SkillFileVersion> versions = skillFileVersionRepository
                .findBySkillFileIdOrderByVersionNumberDesc(fileId);
        skillFileVersionRepository.deleteAll(versions);
        skillFileRepository.delete(existing);
        log.info("Skill 文件已删除: fileId={}, fileName={}", fileId, existing.getFileName());
    }

    @Override
    public List<SkillFileVersion> getFileVersions(String fileId) {
        // 验证文件存在
        getFile(fileId);
        return skillFileVersionRepository.findBySkillFileIdOrderByVersionNumberDesc(fileId);
    }

    @Override
    public SkillFileVersion getFileVersion(String fileId, String versionId) {
        return skillFileVersionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("Skill文件版本", versionId));
    }

    @Override
    @Transactional
    public void deleteFileVersion(String fileId, String versionId) {
        SkillFileVersion version = getFileVersion(fileId, versionId);
        skillFileVersionRepository.delete(version);
        log.info("Skill 文件版本已删除: fileId={}, version={}", fileId, version.getVersionNumber());
    }

    @Override
    public java.util.List<java.util.Map<String, Object>> getVersionFiles(String skillId, String versionId) {
        // 验证 Skill 和 SkillVersion 存在
        findById(skillId);
        com.ontomind.skill.model.SkillVersion version = skillVersionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("Skill版本", versionId));
        if (!version.getSkillId().equals(skillId)) {
            throw new BusinessException("版本不属于该 Skill");
        }

        // 查询该版本下所有文件快照
        List<SkillFileVersion> fileVersions = skillFileVersionRepository
                .findBySkillVersionIdOrderBySkillFileId(versionId);

        // 合并 SkillFile 的 fileName / fileType
        java.util.List<java.util.Map<String, Object>> result = new java.util.ArrayList<>();
        for (SkillFileVersion fv : fileVersions) {
            java.util.Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("id", fv.getId());
            item.put("skillFileId", fv.getSkillFileId());
            item.put("skillVersionId", fv.getSkillVersionId());
            item.put("versionNumber", fv.getVersionNumber());
            item.put("contentSnapshot", fv.getContentSnapshot());
            item.put("changeDescription", fv.getChangeDescription());
            item.put("changedBy", fv.getChangedBy());
            item.put("createdAt", fv.getCreatedAt());

            // 尝试获取 SkillFile 的 fileName / fileType
            try {
                SkillFile file = skillFileRepository.findById(fv.getSkillFileId()).orElse(null);
                if (file != null) {
                    item.put("fileName", file.getFileName());
                    item.put("fileType", file.getFileType());
                } else {
                    item.put("fileName", "(已删除)");
                    item.put("fileType", "txt");
                }
            } catch (Exception e) {
                item.put("fileName", "(已删除)");
                item.put("fileType", "txt");
            }
            result.add(item);
        }
        return result;
    }

    /**
     * 根据文件名后缀推断文件类型
     */
    private String inferFileType(String fileName) {
        if (fileName == null) return "txt";
        int dot = fileName.lastIndexOf('.');
        if (dot < 0) return "txt";
        return fileName.substring(dot + 1).toLowerCase();
    }
}
