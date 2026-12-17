package com.ontomind.tablerelationship.service;

import com.ontomind.tablerelationship.dto.RelationshipCreateRequest;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;

/**
 * 表关系服务 — 关系的 CRUD + 批量操作
 */
public interface RelationshipService {

    /**
     * 手动创建关系（自动生成版本快照）
     */
    TableRelationship createRelationship(String domainId, RelationshipCreateRequest request);

    /**
     * 更新关系（自动生成版本快照）
     */
    TableRelationship updateRelationship(String relationshipId, RelationshipCreateRequest request);

    /**
     * 删除关系
     */
    void deleteRelationship(String relationshipId, String domainId);

    /**
     * 获取单个关系
     */
    TableRelationship getRelationship(String relationshipId);

    /**
     * 分页列出领域下的关系
     */
    Page<TableRelationship> listRelationships(String domainId, Pageable pageable);

    /**
     * 按发现方法过滤关系
     */
    Page<TableRelationship> listByMethod(String domainId, DiscoveryMethod method, Pageable pageable);

    /**
     * 按置信度过滤关系
     */
    Page<TableRelationship> listByMinConfidence(String domainId, Double minConfidence, Pageable pageable);

    /**
     * 列出领域下所有关系
     */
    List<TableRelationship> listAllRelationships(String domainId);

    /**
     * 批量确认关系（将 LLM 发现的关系标记为已确认）
     */
    int batchConfirm(List<String> relationshipIds, String domainId);

    /**
     * 批量删除关系
     */
    int batchDelete(List<String> relationshipIds, String domainId);

    /**
     * 获取关系详情（含源表/目标表名称等扩展信息）
     */
    Map<String, Object> getRelationshipDetail(String relationshipId);
}
