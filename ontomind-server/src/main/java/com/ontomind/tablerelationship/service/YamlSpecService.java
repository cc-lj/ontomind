package com.ontomind.tablerelationship.service;

import com.ontomind.tablerelationship.dto.YamlImportResult;
import com.ontomind.tablerelationship.model.DomainVersion;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.VersionTriggerType;

import java.util.List;

/**
 * YAML 规范服务 — OSSIE YAML 序列化/反序列化 + OKF Markdown Bundle 导出 + 版本快照
 */
public interface YamlSpecService {

    /**
     * 将领域的关系数据序列化为 OSSIE 兼容 YAML 字符串
     */
    String exportToYaml(String domainId, String tenantId);

    /**
     * 导出指定版本的 OSSIE YAML
     */
    String exportVersionToYaml(String domainId, String versionId);

    /**
     * 将领域的关系数据导出为单个 Markdown 字符串
     */
    String exportToMarkdown(String domainId, String tenantId);

    /**
     * 导出指定版本的 Markdown
     */
    String exportVersionToMarkdown(String domainId, String versionId);

    /**
     * 将领域的关系数据导出为 OKF Bundle ZIP 字节数组
     */
    byte[] exportToOkfBundle(String domainId, String tenantId);

    /**
     * 导出指定版本的 OKF Bundle ZIP
     */
    byte[] exportVersionToOkfBundle(String domainId, String versionId);

    /**
     * 从 OSSIE YAML 字符串导入关系，按 relationships[].name 做智能合并
     */
    YamlImportResult importFromYaml(String domainId, String yamlContent, String tenantId);

    /**
     * 校验 YAML 格式是否符合 OSSIE 规范
     * @return 错误列表，空列表表示通过
     */
    List<String> validateYaml(String yamlContent);

    /**
     * 为领域创建新版本快照（YAML 全量快照 + 关系计数）
     * @param versionLabel 用户设置的版本标签，为 null 时自动生成
     */
    DomainVersion createVersionSnapshot(String domainId, VersionTriggerType triggerType,
                                        String changeSummary, String createdBy, String versionLabel);

    /**
     * 刷新已有版本快照的 YAML 内容和关系计数（不创建新版本）
     */
    void refreshVersionSnapshot(String versionId);

    /**
     * 获取指定版本下的关系列表。
     * 最新版本返回当前实时关系（含手动关系）；历史版本从不可变 YAML 快照还原。
     */
    List<TableRelationship> getVersionRelationships(String domainId, String versionId);

    /**
     * 删除指定版本快照（只删除快照，不删除领域内的实时关系）。
     * 若删除的是领域的当前版本，则把当前版本指针回退到新的最新版本。
     */
    void deleteVersion(String domainId, String versionId);
}
