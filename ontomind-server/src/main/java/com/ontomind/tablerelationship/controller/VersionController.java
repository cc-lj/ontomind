package com.ontomind.tablerelationship.controller;

import com.ontomind.common.response.Result;
import com.ontomind.tablerelationship.dto.VersionDiffResult;
import com.ontomind.tablerelationship.model.DomainVersion;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.VersionTriggerType;
import com.ontomind.tablerelationship.repository.DomainVersionRepository;
import com.ontomind.tablerelationship.repository.TableRelationshipRepository;
import com.ontomind.tablerelationship.service.YamlSpecService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/v1/table-relationships/domains/{domainId}/versions")
@RequiredArgsConstructor
@Tag(name = "版本管理", description = "领域版本列表、详情、回滚、对比、导出")
public class VersionController {

    private final DomainVersionRepository versionRepository;
    private final TableRelationshipRepository relationshipRepository;
    private final YamlSpecService yamlSpecService;

    @GetMapping
    @Operation(summary = "获取领域的所有版本列表")
    public Result<?> listVersions(@PathVariable String domainId) {
        List<DomainVersion> versions = versionRepository.findByDomainIdOrderByVersionNumberDesc(domainId);
        // 最新版本应实时反映当前领域关系总数（含手动关系），避免因快照计数漂移导致与表格数量不一致
        if (!versions.isEmpty()) {
            versions.get(0).setRelationshipsCount(relationshipRepository.findByDomainId(domainId).size());
        }
        return Result.success(versions);
    }

    @GetMapping("/latest")
    @Operation(summary = "获取领域的最新版本")
    public Result<?> getLatestVersion(@PathVariable String domainId) {
        DomainVersion version = versionRepository.findTopByDomainIdOrderByVersionNumberDesc(domainId)
                .orElse(null);
        return Result.success(version);
    }

    @GetMapping("/{versionId}")
    @Operation(summary = "获取版本详情")
    public Result<?> getVersionDetail(@PathVariable String domainId,
                                      @PathVariable String versionId) {
        DomainVersion version = versionRepository.findById(versionId)
                .orElse(null);
        if (version == null) {
            return Result.notFound("版本不存在");
        }
        return Result.success(version);
    }

    @GetMapping("/{versionId}/relationships")
    @Operation(summary = "获取指定版本下的关系列表")
    public Result<?> getVersionRelationships(@PathVariable String domainId,
                                             @PathVariable String versionId) {
        return Result.success(yamlSpecService.getVersionRelationships(domainId, versionId));
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/{versionId}/rollback")
    @Operation(summary = "回滚到指定版本")
    public Result<?> rollbackToVersion(@PathVariable String domainId,
                                       @PathVariable String versionId) {
        DomainVersion targetVersion = versionRepository.findById(versionId)
                .orElse(null);
        if (targetVersion == null) {
            return Result.notFound("目标版本不存在");
        }
        if (!targetVersion.getDomainId().equals(domainId)) {
            return Result.badRequest("版本不属于指定领域");
        }
        if (targetVersion.getYamlFullSnapshot() == null) {
            return Result.error("目标版本没有 YAML 快照，无法回滚");
        }

        // Import the YAML snapshot to restore relationships
        yamlSpecService.importFromYaml(domainId, targetVersion.getYamlFullSnapshot(), null);

        // Create a rollback version entry
        DomainVersion rollbackVersion = yamlSpecService.createVersionSnapshot(
                domainId, VersionTriggerType.ROLLBACK,
                "回滚至 " + targetVersion.getVersionLabel(), null, null);

        return Result.success("已回滚至 " + targetVersion.getVersionLabel(), rollbackVersion);
    }

    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{versionId}")
    @Operation(summary = "删除指定版本快照")
    public Result<?> deleteVersion(@PathVariable String domainId,
                                   @PathVariable String versionId) {
        DomainVersion version = versionRepository.findById(versionId)
                .orElse(null);
        if (version == null) {
            return Result.notFound("版本不存在");
        }
        if (!version.getDomainId().equals(domainId)) {
            return Result.badRequest("版本不属于指定领域");
        }
        yamlSpecService.deleteVersion(domainId, versionId);
        return Result.success("版本已删除");
    }

    @GetMapping("/diff")
    @Operation(summary = "对比两个版本的关系差异")
    public Result<?> diffVersions(@PathVariable String domainId,
                                  @RequestParam String versionIdA,
                                  @RequestParam String versionIdB) {
        DomainVersion vA = versionRepository.findById(versionIdA).orElse(null);
        DomainVersion vB = versionRepository.findById(versionIdB).orElse(null);
        if (vA == null || vB == null) {
            return Result.badRequest("版本不存在");
        }

        // Get relationships at each version
        List<TableRelationship> relsA = relationshipRepository.findByVersionId(versionIdA);
        List<TableRelationship> relsB = relationshipRepository.findByVersionId(versionIdB);

        // If versions don't have relationship snapshots, fallback to current data
        if (relsA.isEmpty()) relsA = relationshipRepository.findByDomainId(domainId);
        if (relsB.isEmpty()) relsB = relationshipRepository.findByDomainId(domainId);

        // Compute diff by ID matching
        Set<String> idsA = relsA.stream().map(TableRelationship::getId).collect(Collectors.toSet());
        Set<String> idsB = relsB.stream().map(TableRelationship::getId).collect(Collectors.toSet());

        List<TableRelationship> added = relsB.stream()
                .filter(r -> !idsA.contains(r.getId()))
                .collect(Collectors.toList());
        List<TableRelationship> removed = relsA.stream()
                .filter(r -> !idsB.contains(r.getId()))
                .collect(Collectors.toList());

        // Detect modified (same ID, different fields)
        Map<String, TableRelationship> mapB = relsB.stream()
                .collect(Collectors.toMap(TableRelationship::getId, r -> r, (a, b) -> a));
        List<VersionDiffResult.ModifiedPair> modified = new ArrayList<>();
        for (TableRelationship ra : relsA) {
            TableRelationship rb = mapB.get(ra.getId());
            if (rb != null && !relationshipsEqual(ra, rb)) {
                modified.add(VersionDiffResult.ModifiedPair.builder()
                        .before(ra)
                        .after(rb)
                        .build());
            }
        }

        VersionDiffResult diff = VersionDiffResult.builder()
                .added(added)
                .removed(removed)
                .modified(modified)
                .build();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("versionA", Map.of("id", vA.getId(), "label", vA.getVersionLabel()));
        result.put("versionB", Map.of("id", vB.getId(), "label", vB.getVersionLabel()));
        result.put("diff", diff);
        return Result.success(result);
    }

    @GetMapping("/{versionId}/yaml-content")
    @Operation(summary = "获取指定版本的 YAML 内容（用于下游注入）")
    public Result<?> getVersionYamlContent(@PathVariable String domainId,
                                           @PathVariable String versionId) {
        String yaml = yamlSpecService.exportVersionToYaml(domainId, versionId);
        return Result.success(Map.of("yamlContent", yaml));
    }

    @GetMapping("/{versionId}/export/yaml")
    @Operation(summary = "导出指定版本的 OSSIE YAML 文件")
    public ResponseEntity<byte[]> downloadVersionYaml(@PathVariable String domainId,
                                                      @PathVariable String versionId) {
        String yaml = yamlSpecService.exportVersionToYaml(domainId, versionId);
        byte[] bytes = yaml.getBytes(StandardCharsets.UTF_8);
        String filename = "relationships-v" + versionId.substring(0, 8) + ".yaml";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .contentType(MediaType.parseMediaType("application/x-yaml"))
                .body(bytes);
    }

    @GetMapping("/{versionId}/export/md")
    @Operation(summary = "导出指定版本的 Markdown 文件")
    public ResponseEntity<byte[]> downloadVersionMarkdown(@PathVariable String domainId,
                                                     @PathVariable String versionId) {
        String markdown = yamlSpecService.exportVersionToMarkdown(domainId, versionId);
        byte[] bytes = markdown.getBytes(StandardCharsets.UTF_8);
        String filename = "relationships-v" + versionId.substring(0, 8) + ".md";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .contentType(MediaType.parseMediaType("text/markdown"))
                .body(bytes);
    }

    @GetMapping("/latest/relationships-summary")
    @Operation(summary = "获取最新版本的关系摘要（供 Notebook AI 使用）")
    public Result<?> getLatestRelationshipsSummary(@PathVariable String domainId) {
        List<TableRelationship> rels = relationshipRepository.findByDomainId(domainId);
        List<Map<String, Object>> summaries = new ArrayList<>();
        for (TableRelationship r : rels) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("id", r.getId());
            s.put("sourceTableId", r.getSourceTableId());
            s.put("targetTableId", r.getTargetTableId());
            s.put("relationshipType", r.getRelationshipType() != null ? r.getRelationshipType().name() : null);
            s.put("joinType", r.getJoinType() != null ? r.getJoinType().name() : null);
            s.put("joinCondition", r.getJoinCondition());
            s.put("confidence", r.getConfidence());
            s.put("discoveryMethod", r.getDiscoveryMethod() != null ? r.getDiscoveryMethod().name() : null);
            s.put("semanticLabel", r.getSemanticLabel());
            s.put("description", r.getDescription());
            summaries.add(s);
        }
        return Result.success(summaries);
    }

    // ====== helpers ======

    private boolean relationshipsEqual(TableRelationship a, TableRelationship b) {
        return Objects.equals(a.getSourceTableId(), b.getSourceTableId())
                && Objects.equals(a.getTargetTableId(), b.getTargetTableId())
                && Objects.equals(a.getSourceColumns(), b.getSourceColumns())
                && Objects.equals(a.getTargetColumns(), b.getTargetColumns())
                && a.getRelationshipType() == b.getRelationshipType()
                && a.getJoinType() == b.getJoinType()
                && Objects.equals(a.getJoinCondition(), b.getJoinCondition())
                && Objects.equals(a.getDescription(), b.getDescription())
                && Objects.equals(a.getConfidence(), b.getConfidence())
                && Objects.equals(a.getSemanticLabel(), b.getSemanticLabel());
    }
}
