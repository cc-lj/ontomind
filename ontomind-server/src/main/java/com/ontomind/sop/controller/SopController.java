package com.ontomind.sop.controller;

import com.ontomind.common.response.Result;
import com.ontomind.skill.model.Skill;
import com.ontomind.skill.service.SkillService;
import com.ontomind.sop.model.*;
import com.ontomind.sop.service.AgentLLMService;
import com.ontomind.sop.service.SkillMarkdownNormalizer;
import com.ontomind.sop.service.SopService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * SOP 业务流程管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/sops")
@RequiredArgsConstructor
@Tag(name = "业务流程管理", description = "SOP 的增删改查、Markdown 编辑、LLM 生成")
public class SopController {

    private final SopService sopService;
    private final SkillService skillService;
    private final AgentLLMService agentLLMService;

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    @Operation(summary = "创建 SOP", description = "手动创建空白 SOP")
    public Result<Sop> create(@Valid @RequestBody Sop sop) {
        return Result.success(sopService.create(sop));
    }

    @GetMapping
    @Operation(summary = "查询 SOP 列表（分页）", description = "获取所有 SOP，排除 markdownContent LONGTEXT 等大字段")
    public Result<Map<String, Object>> findAll(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<Sop> result = sopService.findAll(pageable);
        return Result.success(buildPageResult(result, SopController::toSopSummaryMap));
    }

    private static Map<String, Object> buildPageResult(Page<Sop> page,
            java.util.function.Function<Sop, Map<String, Object>> mapper) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", page.getContent().stream().map(mapper).collect(Collectors.toList()));
        result.put("totalElements", page.getTotalElements());
        result.put("totalPages", page.getTotalPages());
        result.put("number", page.getNumber());
        result.put("size", page.getSize());
        return result;
    }

    /** 列表轻量 Map：排除 requirement, markdownContent 等大字段 */
    private static Map<String, Object> toSopSummaryMap(Sop s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("ontologyId", s.getOntologyId());
        m.put("name", s.getName());
        m.put("description", s.getDescription());
        m.put("skillId", s.getSkillId());
        m.put("status", s.getStatus());
        m.put("createdAt", s.getCreatedAt());
        m.put("updatedAt", s.getUpdatedAt());
        return m;
    }

    @GetMapping("/{id}")
    @Operation(summary = "查询 SOP 详情", description = "根据 ID 获取 SOP 完整信息")
    public Result<Sop> findById(@PathVariable String id) {
        return Result.success(sopService.findById(id));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    @Operation(summary = "更新 SOP 基本信息", description = "更新 SOP 的名称、描述、本体关联、状态")
    public Result<Sop> update(@PathVariable String id, @Valid @RequestBody Sop sop) {
        return Result.success(sopService.update(id, sop));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    @Operation(summary = "删除 SOP", description = "删除指定 SOP")
    public Result<Void> delete(@PathVariable String id) {
        sopService.delete(id);
        return Result.success();
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/markdown")
    @Operation(summary = "保存 Markdown", description = "保存 SOP Markdown 内容，可选择覆盖当前版本或创建新版本快照")
    public Result<Sop> saveMarkdown(@PathVariable String id,
                                     @RequestBody Map<String, String> body) {
        String markdownContent = body.get("markdownContent");
        String changeDescription = body.get("changeDescription");
        String changedBy = body.get("changedBy");
        boolean createNewVersion = !"false".equals(body.get("createNewVersion"));
        String versionId = body.get("versionId");
        // 防御性裁剪：移除 LLM 可能输出的思维链前缀（流式生成保存时尤其需要）
        if (markdownContent != null) {
            String cleaned = AgentLLMService.stripThinkingFromMarkdown(markdownContent);
            if (!cleaned.equals(markdownContent)) {
                log.info("saveMarkdown: 思维链裁剪 {} → {} 字符",
                        markdownContent.length(), cleaned.length());
                markdownContent = cleaned;
            }
        }
        return Result.success(sopService.saveMarkdown(id, markdownContent, changeDescription, changedBy, createNewVersion, versionId));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/generate")
    @Operation(summary = "LLM 生成 SOP", description = "输入业务需求，LLM 生成 SOP Markdown")
    public Result<Map<String, Object>> generate(@RequestBody SopGenerateRequest request) {
        String markdown = agentLLMService.generateSop(
                request.getRequirement(),
                request.getName(),
                ""  // ontologyName will be resolved by the caller
        );
        // 防御性裁剪：移除 LLM 可能输出的思维链前缀
        if (markdown != null) {
            markdown = AgentLLMService.stripThinkingFromMarkdown(markdown);
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("markdown", markdown);
        result.put("success", markdown != null);
        return Result.success(result);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/compile")
    @Operation(summary = "LLM 生成 SKILL.md", description = "将 SOP 生成为 Hermes SKILL.md 格式，保存为关联 Skill。可选传入 markdownContent 跳过 LLM 调用")
    public Result<Map<String, Object>> compile(@PathVariable String id,
                                               @RequestBody(required = false) Map<String, String> body) {
        Sop sop = sopService.findById(id);
        if (sop.getMarkdownContent() == null || sop.getMarkdownContent().isBlank()) {
            return Result.error("SOP Markdown 内容为空，请先保存 Markdown");
        }

        // 如果前端已传入流式生成结果，直接使用，跳过 LLM 调用
        String providedContent = body != null ? body.get("markdownContent") : null;
        String providedChangedBy = body != null ? body.get("changedBy") : null;
        String ontologyName = body != null ? body.get("ontologyName") : null;
        // 优先使用前端传入的本体实例名，回退到 SOP 记录的本体实例名（sop.ontologyId 现在存的就是名字）
        String effectiveOntologyName = (ontologyName != null && !ontologyName.isBlank())
                ? ontologyName : sop.getOntologyId();
        String skillMarkdown;
        if (providedContent != null && !providedContent.isBlank()) {
            skillMarkdown = providedContent;
            // 同样做防御性裁剪和正规化
            skillMarkdown = AgentLLMService.stripThinkingFromMarkdown(skillMarkdown);
            skillMarkdown = SkillMarkdownNormalizer.normalize(skillMarkdown);
            log.info("使用前端传入的生成结果，长度: {}", skillMarkdown.length());
        } else {
            // 调用 LLM 生成（传入本体实例名绑定信息）
            skillMarkdown = agentLLMService.generateSkill(
                    sop.getMarkdownContent(), effectiveOntologyName);
            if (skillMarkdown == null) {
                return Result.error("生成失败，请稍后重试");
            }
            // 防御性裁剪：移除 LLM 可能输出的思维链前缀
            skillMarkdown = AgentLLMService.stripThinkingFromMarkdown(skillMarkdown);
            // 后处理正规化：修复常见格式问题（YAML空格、标题空格、标点混用等）
            skillMarkdown = SkillMarkdownNormalizer.normalize(skillMarkdown);
            log.info("SKILL.md 正规化完成，长度: {}", skillMarkdown.length());
        }

        // 查找或创建关联 Skill
        // 优先从生成的 Markdown YAML frontmatter 中提取 name/version，回退到 SOP 名称转写
        String yamlName = extractYamlFieldFromSkillMarkdown(skillMarkdown, "name");
        String yamlVersion = extractYamlFieldFromSkillMarkdown(skillMarkdown, "version");
        String skillName = (yamlName != null && !yamlName.isBlank())
                ? yamlName : toSkillName(sop.getName());
        String skillVersion = (yamlVersion != null && !yamlVersion.isBlank())
                ? yamlVersion : "1.0.0";
        // 同名不同版本视为不同技能：按 ontologyId + name + version 组合查找
        Skill skill = skillService.findByOntologyIdAndNameAndVersion(
                sop.getOntologyId(), skillName, skillVersion).orElse(null);

        if (skill == null) {
            skill = Skill.builder()
                    .ontologyId(sop.getOntologyId())
                    .name(skillName)
                    .description("由 SOP [" + sop.getName() + "] 生成")
                    .version(skillVersion)
                    .executionMode(Skill.ExecutionMode.AI_AGENT)
                    .status(Skill.SkillStatus.DRAFT)
                    .build();
            skill = skillService.create(skill);
        }

        // 保存 SKILL.md 到 Skill（使用 saveMarkdown 自动创建版本快照）
        String changedBy = (providedChangedBy != null && !providedChangedBy.isBlank())
                ? providedChangedBy : "系统";
        skill = skillService.saveMarkdown(skill.getId(), skillMarkdown, "AI生成", changedBy, true, null);

        // 持久化 SOP → Skill 关联
        sopService.update(id, Sop.builder().skillId(skill.getId()).build());

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("skillId", skill.getId());
        result.put("skillName", skill.getName());
        result.put("markdown", skillMarkdown);
        result.put("success", true);
        return Result.success(result);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/merge-skill")
    @Operation(summary = "合流自演进技能", description = "将用户在对话中自演进的 SKILL.md 回写为共享技能的新版本快照")
    public Result<Map<String, Object>> mergeSkill(@PathVariable String id,
                                                  @RequestBody Map<String, String> body) {
        String markdownContent = body != null ? body.get("markdownContent") : null;
        String changedBy = body != null ? body.get("changedBy") : null;
        String sourceUser = body != null ? body.get("sourceUser") : null;
        if (markdownContent == null || markdownContent.isBlank()) {
            return Result.error("SKILL.md 内容为空，无法合流");
        }

        Sop sop = sopService.findById(id);
        if (sop.getSkillId() == null || sop.getSkillId().isBlank()) {
            return Result.error("SOP 尚未关联 Skill，请先编译生成 SKILL.md");
        }

        // 防御性裁剪 + 正规化（与 compile 流程一致）
        String cleaned = AgentLLMService.stripThinkingFromMarkdown(markdownContent);
        cleaned = SkillMarkdownNormalizer.normalize(cleaned);

        // 归属口径：changedBy 记「操作人」（谁执行合流，与其余 SOP/Skill 保存一致），
        // 被合流副本的「原作者」记入变更说明，管理员代合流他人副本时保留原作者信息。
        String who = (changedBy != null && !changedBy.isBlank()) ? changedBy : "系统";
        String description = "自演进合流";
        if (sourceUser != null && !sourceUser.isBlank() && !sourceUser.equals(who)) {
            description = "自演进合流（原作者：" + sourceUser + "）";
        }
        Skill skill = skillService.saveMarkdown(sop.getSkillId(), cleaned, description, who, true, null);

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("skillId", skill.getId());
        result.put("skillName", skill.getName());
        result.put("changedBy", who);
        result.put("success", true);
        return Result.success(result);
    }

    @GetMapping("/{id}/versions")
    @Operation(summary = "版本历史", description = "获取 SOP 的所有版本快照")
    public Result<List<SopVersion>> getVersions(@PathVariable String id) {
        return Result.success(sopService.getVersions(id));
    }

    @GetMapping("/{id}/versions/{versionId}")
    @Operation(summary = "版本详情", description = "获取指定版本快照")
    public Result<SopVersion> getVersion(@PathVariable String id,
                                          @PathVariable String versionId) {
        return Result.success(sopService.getVersion(id, versionId));
    }

    @GetMapping("/{id}/versions/{versionId}/diff")
    @Operation(summary = "版本对比", description = "比较两个版本的 Markdown 差异")
    public Result<Map<String, Object>> diffVersions(@PathVariable String id,
                                                     @PathVariable String versionId,
                                                     @RequestParam String compare) {
        return Result.success(sopService.diffVersions(id, versionId, compare));
    }

    /**
     * 从 SKILL.md Markdown 的 YAML frontmatter 中提取字段值（简易版，用于生成流程）
     */
    private String extractYamlFieldFromSkillMarkdown(String markdown, String key) {
        if (markdown == null || markdown.isBlank()) return null;
        // 去除 BOM 并 trim
        String text = markdown.replace("﻿", "").trim();
        // 提取 --- ... --- 之间的 frontmatter 区域
        int firstDash = text.indexOf("---");
        if (firstDash < 0) return null;
        if (firstDash > 0 && text.charAt(firstDash - 1) != '\n') return null;
        int afterOpen = text.indexOf('\n', firstDash);
        if (afterOpen < 0) return null;
        int closeDash = text.indexOf("\n---", afterOpen);
        String frontmatter;
        if (closeDash >= 0) {
            frontmatter = text.substring(afterOpen + 1, closeDash);
        } else {
            frontmatter = text.substring(afterOpen + 1);
        }
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                "^" + key + "\\s*:\\s*(.+)$", java.util.regex.Pattern.MULTILINE);
        java.util.regex.Matcher m = p.matcher(frontmatter);
        if (m.find()) {
            String value = m.group(1).trim();
            if ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length() - 1);
            }
            int commentIdx = value.indexOf(" #");
            if (commentIdx >= 0) {
                value = value.substring(0, commentIdx).trim();
            }
            return value;
        }
        return null;
    }

    private String toSkillName(String sopName) {
        if (sopName == null || sopName.isBlank()) {
            return "untitled-skill";
        }
        // 将中文等非 ASCII 字符逐个替换为 "-"，保留字母数字
        String result = sopName
                .replaceAll("[^a-zA-Z0-9]", "-")
                .replaceAll("-{2,}", "-")
                .replaceAll("^-|-$", "");
        // 如果全部是非 ASCII 字符导致结果为空，使用 "skill-" 前缀 + 保留原始字符
        if (result.isEmpty()) {
            result = "skill";
        }
        return result.toLowerCase();
    }

    // ========================================
    // SSE 流式端点
    // ========================================

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping(value = "/generate/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "LLM 流式生成 SOP", description = "SSE 流式返回 SOP Markdown 生成过程")
    public SseEmitter generateStream(@RequestBody Map<String, String> body) {
        String requirement = body.get("requirement");
        String name = body.get("name");
        String ontologyName = body.get("ontologyName");
        String systemPrompt = body.get("systemPrompt"); // 可选自定义提示词
        String model = body.get("model"); // 用户选定的模型（providerId::modelId）

        SseEmitter emitter = new SseEmitter(600_000L); // 10min timeout

        new Thread(() -> {
            try {
                if (systemPrompt != null && !systemPrompt.isBlank()) {
                    agentLLMService.generateSopStreamWithPrompt(requirement, name,
                            ontologyName != null ? ontologyName : "", systemPrompt, model,
                            token -> sendSseEvent(emitter, "token", token));
                } else {
                    agentLLMService.generateSopStream(requirement, name,
                            ontologyName != null ? ontologyName : "", model,
                            token -> sendSseEvent(emitter, "token", token));
                }
                sendSseEvent(emitter, "done", "{}");
                emitter.complete();
            } catch (Exception e) {
                log.error("SOP 流式生成失败: {}", e.getMessage(), e);
                sendSseEvent(emitter, "error", "{\"message\":\"" + escapeJson(e.getMessage()) + "\"}");
                emitter.completeWithError(e);
            }
        }, "sop-generate-stream").start();

        return emitter;
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping(value = "/{id}/compile/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "LLM 流式生成 SKILL.md", description = "SSE 流式返回 SKILL.md 生成过程")
    public SseEmitter compileStream(@PathVariable String id, @RequestBody Map<String, String> body) {
        Sop sop = sopService.findById(id);
        if (sop.getMarkdownContent() == null || sop.getMarkdownContent().isBlank()) {
            SseEmitter emitter = new SseEmitter();
            sendSseEvent(emitter, "error", "{\"message\":\"SOP Markdown 内容为空\"}");
            emitter.complete();
            return emitter;
        }

        String systemPrompt = body != null ? body.get("systemPrompt") : null;
        String model = body != null ? body.get("model") : null; // 用户选定的模型
        String ontologyName = body != null ? body.get("ontologyName") : null;
        // 优先使用前端传入的本体实例名，回退到 SOP 记录的本体实例名（sop.ontologyId 现在存的就是名字）
        String effectiveOntologyName = (ontologyName != null && !ontologyName.isBlank())
                ? ontologyName : sop.getOntologyId();
        SseEmitter emitter = new SseEmitter(600_000L);

        new Thread(() -> {
            try {
                if (systemPrompt != null && !systemPrompt.isBlank()) {
                    agentLLMService.generateSkillStreamWithPrompt(sop.getMarkdownContent(), systemPrompt,
                            effectiveOntologyName, model,
                            token -> sendSseEvent(emitter, "token", token));
                } else {
                    agentLLMService.generateSkillStream(sop.getMarkdownContent(),
                            effectiveOntologyName, model,
                            token -> sendSseEvent(emitter, "token", token));
                }
                sendSseEvent(emitter, "done", "{}");
                emitter.complete();
            } catch (Exception e) {
                log.error("SKILL.md 流式生成失败: {}", e.getMessage(), e);
                sendSseEvent(emitter, "error", "{\"message\":\"" + escapeJson(e.getMessage()) + "\"}");
                emitter.completeWithError(e);
            }
        }, "skill-generate-stream").start();

        return emitter;
    }

    private void sendSseEvent(SseEmitter emitter, String type, String data) {
        try {
            emitter.send(SseEmitter.event().name(type).data(data));
        } catch (Exception ignored) {
            // 客户端断开连接
        }
    }

    private String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    @GetMapping("/default-prompt")
    @Operation(summary = "获取默认 SOP 生成提示词", description = "返回内置的系统提示词")
    public Result<Map<String, String>> getDefaultPrompt() {
        Map<String, String> result = Map.of(
                "sopGeneratePrompt", AgentLLMService.SOP_GENERATION_PROMPT,
                "skillGeneratePrompt", AgentLLMService.SKILL_GENERATE_PROMPT
        );
        return Result.success(result);
    }

    // ========================================
    // 业务需求版本管理
    // ========================================

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/requirement")
    @Operation(summary = "保存业务需求", description = "保存业务需求描述，可选择覆盖当前版本或创建新版本快照")
    public Result<Sop> saveRequirement(@PathVariable String id,
                                       @RequestBody Map<String, String> body) {
        String requirement = body.get("requirement");
        String changeDescription = body.get("changeDescription");
        String changedBy = body.get("changedBy");
        boolean createNewVersion = !"false".equals(body.get("createNewVersion"));
        String versionId = body.get("versionId");
        return Result.success(sopService.saveRequirement(id, requirement, changeDescription, changedBy, createNewVersion, versionId));
    }

    @GetMapping("/{id}/requirement-versions")
    @Operation(summary = "需求版本历史", description = "获取业务需求的所有版本快照")
    public Result<List<SopRequirementVersion>> getRequirementVersions(@PathVariable String id) {
        return Result.success(sopService.getRequirementVersions(id));
    }

    @GetMapping("/{id}/requirement-versions/{versionId}")
    @Operation(summary = "需求版本详情", description = "获取指定版本的业务需求内容")
    public Result<SopRequirementVersion> getRequirementVersion(@PathVariable String id,
                                                                @PathVariable String versionId) {
        return Result.success(sopService.getRequirementVersion(id, versionId));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/requirement-versions/{versionId}")
    @Operation(summary = "删除需求版本", description = "删除指定业务需求版本快照")
    public Result<Void> deleteRequirementVersion(@PathVariable String id,
                                                  @PathVariable String versionId) {
        sopService.deleteRequirementVersion(id, versionId);
        return Result.success();
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/versions/{versionId}")
    @Operation(summary = "删除 SOP 版本", description = "删除指定 SOP Markdown 版本快照")
    public Result<Void> deleteVersion(@PathVariable String id,
                                       @PathVariable String versionId) {
        sopService.deleteVersion(id, versionId);
        return Result.success();
    }
}
