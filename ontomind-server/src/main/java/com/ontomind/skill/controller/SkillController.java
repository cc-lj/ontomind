package com.ontomind.skill.controller;

import com.ontomind.skill.model.Skill;
import com.ontomind.skill.service.SkillService;
import com.ontomind.common.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 技能管理控制器
 */
@RestController
@RequestMapping("/api/v1/skills")
@RequiredArgsConstructor
@Tag(name = "技能管理", description = "技能的增删改查及执行")
public class SkillController {

    private final SkillService skillService;

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    @Operation(summary = "创建技能", description = "新增一个技能定义")
    public Result<Skill> create(@Valid @RequestBody Skill skill) {
        return Result.success(skillService.create(skill));
    }

    @GetMapping
    @Operation(summary = "查询所有技能（分页）", description = "获取技能列表，排除 markdownContent LONGTEXT 等大字段")
    public Result<Map<String, Object>> findAll(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<Skill> result = skillService.findAll(pageable);
        return Result.success(buildPageResult(result, SkillController::toSkillSummaryMap));
    }

    @GetMapping("/{id}")
    @Operation(summary = "查询技能详情", description = "根据ID获取技能详细信息")
    public Result<Skill> findById(@PathVariable String id) {
        return Result.success(skillService.findById(id));
    }

    @GetMapping("/ontology/{ontologyId}")
    @Operation(summary = "根据本体实例查询技能（分页）", description = "获取指定本体实例下的技能，排除大字段")
    public Result<Map<String, Object>> findByOntologyId(
            @PathVariable String ontologyId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<Skill> result = skillService.findByOntologyId(ontologyId, pageable);
        return Result.success(buildPageResult(result, SkillController::toSkillSummaryMap));
    }

    private static Map<String, Object> buildPageResult(Page<Skill> page,
            java.util.function.Function<Skill, Map<String, Object>> mapper) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", page.getContent().stream().map(mapper).collect(Collectors.toList()));
        result.put("totalElements", page.getTotalElements());
        result.put("totalPages", page.getTotalPages());
        result.put("number", page.getNumber());
        result.put("size", page.getSize());
        return result;
    }

    /** 列表轻量 Map：排除 inputSchemaJson, outputSchemaJson, markdownContent 等 JSON/大字段，保留元数据 */
    private static Map<String, Object> toSkillSummaryMap(Skill s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("ontologyId", s.getOntologyId());
        m.put("name", s.getName());
        m.put("description", s.getDescription());
        m.put("version", s.getVersion());
        m.put("executionMode", s.getExecutionMode());
        m.put("status", s.getStatus());
        m.put("stepCount", parseStepCount(s.getStepsJson()));
        m.put("createdAt", s.getCreatedAt());
        m.put("updatedAt", s.getUpdatedAt());
        return m;
    }

    private static int parseStepCount(String stepsJson) {
        if (stepsJson == null || stepsJson.isBlank()) return 0;
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(stepsJson).size();
        } catch (Exception e) {
            return 0;
        }
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    @Operation(summary = "更新技能", description = "更新技能定义")
    public Result<Skill> update(@PathVariable String id, @Valid @RequestBody Skill skill) {
        return Result.success(skillService.update(id, skill));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    @Operation(summary = "删除技能", description = "删除指定技能")
    public Result<Void> delete(@PathVariable String id) {
        skillService.delete(id);
        return Result.success();
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/execute")
    @Operation(summary = "执行技能", description = "执行指定技能")
    public Result<Map<String, Object>> execute(@PathVariable String id, @RequestBody Map<String, Object> input) {
        return Result.success(skillService.execute(id, input));
    }

    // ========================================
    // Skill Markdown 与版本管理
    // ========================================

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/markdown")
    @Operation(summary = "保存 Skill Markdown", description = "保存 SKILL.md 内容，可选择覆盖当前版本或创建新版本快照")
    public Result<Skill> saveMarkdown(@PathVariable String id,
                                       @RequestBody Map<String, String> body) {
        String markdownContent = body.get("markdownContent");
        String changeDescription = body.get("changeDescription");
        String changedBy = body.get("changedBy");
        boolean createNewVersion = !"false".equals(body.get("createNewVersion"));
        String versionId = body.get("versionId");
        return Result.success(skillService.saveMarkdown(id, markdownContent, changeDescription, changedBy, createNewVersion, versionId));
    }

    @GetMapping("/{id}/export")
    @Operation(summary = "导出 Skill 包", description = "打包 SKILL.md 为 .zip 文件下载")
    public void exportSkill(@PathVariable String id,
                            jakarta.servlet.http.HttpServletResponse response) {
        byte[] zipBytes = skillService.exportSkillPackage(id);
        String exportName = skillService.getSkillExportName(id);
        String filename = exportName + ".zip";
        String encodedFilename = URLEncoder.encode(filename, StandardCharsets.UTF_8)
                .replace("+", "%20");
        response.setContentType("application/zip");
        response.setHeader("Content-Disposition",
                "attachment; filename=\"" + encodedFilename
                        + "\"; filename*=UTF-8''" + encodedFilename);
        response.setContentLength(zipBytes.length);
        try {
            response.getOutputStream().write(zipBytes);
            response.getOutputStream().flush();
        } catch (java.io.IOException e) {
            throw new RuntimeException("导出失败", e);
        }
    }

    @GetMapping("/{id}/versions")
    @Operation(summary = "Skill 版本历史", description = "获取 Skill 的所有版本快照")
    public Result<List<com.ontomind.skill.model.SkillVersion>> getVersions(@PathVariable String id) {
        return Result.success(skillService.getVersions(id));
    }

    @GetMapping("/{id}/versions/{versionId}")
    @Operation(summary = "Skill 版本详情", description = "获取指定版本的 Skill Markdown 内容")
    public Result<com.ontomind.skill.model.SkillVersion> getVersion(@PathVariable String id,
                                                                     @PathVariable String versionId) {
        return Result.success(skillService.getVersion(id, versionId));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/versions/{versionId}")
    @Operation(summary = "删除 Skill 版本", description = "删除指定 Skill Markdown 版本快照")
    public Result<Void> deleteVersion(@PathVariable String id,
                                       @PathVariable String versionId) {
        skillService.deleteVersion(id, versionId);
        return Result.success();
    }

    @GetMapping("/{id}/versions/{versionId}/diff")
    @Operation(summary = "Skill 版本对比", description = "比较两个版本的 Markdown 差异")
    public Result<Map<String, Object>> diffVersions(@PathVariable String id,
                                                     @PathVariable String versionId,
                                                     @RequestParam String compare) {
        return Result.success(skillService.diffVersions(id, versionId, compare));
    }

    // ========================================
    // Skill 附属文件管理
    // ========================================

    @GetMapping("/{id}/files")
    @Operation(summary = "Skill 文件列表", description = "获取 Skill 下的所有附属文件")
    public Result<List<com.ontomind.skill.model.SkillFile>> listFiles(@PathVariable String id) {
        return Result.success(skillService.listFiles(id));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{id}/files")
    @Operation(summary = "创建/上传 Skill 文件", description = "在 Skill 下创建新文件，支持 JSON body 或 multipart 上传")
    public Result<com.ontomind.skill.model.SkillFile> createFile(
            @PathVariable String id,
            @RequestBody Map<String, String> body) {
        String fileName = body.get("fileName");
        String fileType = body.get("fileType");
        String content = body.getOrDefault("content", "");
        return Result.success(skillService.createFile(id, fileName, fileType, content, false));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping(value = "/{id}/files/upload", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "上传 Skill 文件", description = "通过 multipart/form-data 上传文件到 Skill")
    public Result<com.ontomind.skill.model.SkillFile> uploadFile(
            @PathVariable String id,
            @RequestParam("file") org.springframework.web.multipart.MultipartFile file) {
        try {
            String fileName = file.getOriginalFilename();
            byte[] bytes = file.getBytes();
            // 二进制文件（含 NUL 空字节或二进制扩展名）以 Base64 编码存储，避免数据库 TEXT 列拒绝 0x00
            boolean binary = containsNullByte(bytes) || isBinaryFileName(fileName);
            String content = binary
                    ? java.util.Base64.getEncoder().encodeToString(bytes)
                    : new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            String fileType = null;
            if (fileName != null) {
                int dot = fileName.lastIndexOf('.');
                if (dot >= 0) fileType = fileName.substring(dot + 1).toLowerCase();
            }
            return Result.success(skillService.createFile(id, fileName, fileType, content, binary));
        } catch (java.io.IOException e) {
            throw new RuntimeException("文件上传失败: " + e.getMessage(), e);
        }
    }

    /** 判断扩展名是否属于常见二进制类型 */
    private boolean isBinaryFileName(String fileName) {
        if (fileName == null) return false;
        String lower = fileName.toLowerCase();
        return lower.endsWith(".exe") || lower.endsWith(".dll") || lower.endsWith(".so")
                || lower.endsWith(".rar") || lower.endsWith(".zip") || lower.endsWith(".7z")
                || lower.endsWith(".tar") || lower.endsWith(".gz") || lower.endsWith(".jar")
                || lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".bmp") || lower.endsWith(".ico")
                || lower.endsWith(".pdf") || lower.endsWith(".doc") || lower.endsWith(".docx")
                || lower.endsWith(".xls") || lower.endsWith(".xlsx") || lower.endsWith(".ppt")
                || lower.endsWith(".pptx") || lower.endsWith(".iso") || lower.endsWith(".bin")
                || lower.endsWith(".dmg") || lower.endsWith(".mp3") || lower.endsWith(".mp4")
                || lower.endsWith(".avi") || lower.endsWith(".mov") || lower.endsWith(".woff")
                || lower.endsWith(".woff2") || lower.endsWith(".ttf") || lower.endsWith(".eot");
    }

    /** 检测字节数组是否包含 NUL 空字节（文本文件不含 0x00，含之即视为二进制） */
    private boolean containsNullByte(byte[] bytes) {
        if (bytes == null) return false;
        for (byte b : bytes) {
            if (b == 0x00) return true;
        }
        return false;
    }

    @GetMapping("/{id}/files/{fileId}")
    @Operation(summary = "获取 Skill 文件详情", description = "获取单个 Skill 附属文件")
    public Result<com.ontomind.skill.model.SkillFile> getFile(@PathVariable String id,
                                                               @PathVariable String fileId) {
        return Result.success(skillService.getFile(fileId));
    }

    @GetMapping("/{id}/files/{fileId}/download")
    @Operation(summary = "下载 Skill 文件（原始字节）", description = "下载文件内容，二进制文件自动 Base64 解码还原")
    public void downloadFile(@PathVariable String id,
                             @PathVariable String fileId,
                             jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {
        com.ontomind.skill.model.SkillFile file = skillService.getFile(fileId);

        // 二进制内容 Base64 解码还原为原始字节，文本内容按 UTF-8 编码
        byte[] bytes;
        if (file.isBinary()) {
            bytes = java.util.Base64.getDecoder().decode(file.getContent());
        } else {
            bytes = file.getContent() == null ? new byte[0]
                    : file.getContent().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }

        String fileName = file.getFileName();
        response.setContentType(file.isBinary() ? "application/octet-stream" : "text/plain;charset=UTF-8");
        response.setContentLengthLong(bytes.length);
        response.setHeader("Content-Disposition",
                "attachment; filename*=UTF-8''" + java.net.URLEncoder.encode(fileName, java.nio.charset.StandardCharsets.UTF_8));
        try (java.io.OutputStream out = response.getOutputStream()) {
            out.write(bytes);
            out.flush();
        }
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/files/{fileId}/content")
    @Operation(summary = "更新 Skill 文件内容", description = "更新文件内容，可选择覆盖当前版本或创建新版本快照")
    public Result<com.ontomind.skill.model.SkillFile> updateFileContent(
            @PathVariable String id,
            @PathVariable String fileId,
            @RequestBody Map<String, String> body) {
        String content = body.get("content");
        String changeDescription = body.get("changeDescription");
        String changedBy = body.get("changedBy");
        boolean createNewVersion = !"false".equals(body.get("createNewVersion"));
        String versionId = body.get("versionId");
        return Result.success(skillService.updateFileContent(fileId, content, changeDescription, changedBy, createNewVersion, versionId));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}/files/{fileId}/rename")
    @Operation(summary = "重命名 Skill 文件", description = "修改文件名")
    public Result<com.ontomind.skill.model.SkillFile> renameFile(
            @PathVariable String id,
            @PathVariable String fileId,
            @RequestBody Map<String, String> body) {
        String newName = body.get("newName");
        return Result.success(skillService.renameFile(fileId, newName));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/files/{fileId}")
    @Operation(summary = "删除 Skill 文件", description = "删除 Skill 附属文件及其所有版本快照")
    public Result<Void> deleteFile(@PathVariable String id,
                                    @PathVariable String fileId) {
        skillService.deleteFile(fileId);
        return Result.success();
    }

    @GetMapping("/{id}/files/{fileId}/versions")
    @Operation(summary = "Skill 文件版本历史", description = "获取文件的版本快照列表")
    public Result<List<com.ontomind.skill.model.SkillFileVersion>> getFileVersions(
            @PathVariable String id,
            @PathVariable String fileId) {
        return Result.success(skillService.getFileVersions(fileId));
    }

    @GetMapping("/{id}/files/{fileId}/versions/{versionId}")
    @Operation(summary = "Skill 文件版本详情", description = "获取指定文件版本的内容")
    public Result<com.ontomind.skill.model.SkillFileVersion> getFileVersion(
            @PathVariable String id,
            @PathVariable String fileId,
            @PathVariable String versionId) {
        return Result.success(skillService.getFileVersion(fileId, versionId));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/files/{fileId}/versions/{versionId}")
    @Operation(summary = "删除 Skill 文件版本", description = "删除指定文件版本快照")
    public Result<Void> deleteFileVersion(@PathVariable String id,
                                           @PathVariable String fileId,
                                           @PathVariable String versionId) {
        skillService.deleteFileVersion(fileId, versionId);
        return Result.success();
    }

    @GetMapping("/{id}/versions/{versionId}/files")
    @Operation(summary = "Skill 版本文件列表", description = "获取指定 Skill 版本下的文件列表（含文件名/类型/内容快照），用于版本切换时还原文件状态")
    public Result<List<Map<String, Object>>> getVersionFiles(@PathVariable String id,
                                                              @PathVariable String versionId) {
        return Result.success(skillService.getVersionFiles(id, versionId));
    }
}
