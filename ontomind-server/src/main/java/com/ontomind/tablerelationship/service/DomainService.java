package com.ontomind.tablerelationship.service;

import com.ontomind.tablerelationship.dto.DomainCreateRequest;
import com.ontomind.tablerelationship.dto.TableImportRequest;
import com.ontomind.tablerelationship.model.BusinessDomain;
import com.ontomind.tablerelationship.model.DomainTable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;

/**
 * 业务领域服务 — 领域的 CRUD + 表引入/移除 + 摘要列表
 */
public interface DomainService {

    /**
     * 创建业务领域
     */
    BusinessDomain createDomain(String tenantId, DomainCreateRequest request);

    /**
     * 更新业务领域
     */
    BusinessDomain updateDomain(String domainId, DomainCreateRequest request);

    /**
     * 删除业务领域及其关联表、关系、版本
     */
    void deleteDomain(String domainId);

    /**
     * 获取单个业务领域
     */
    BusinessDomain getDomain(String domainId);

    /**
     * 分页列出业务领域（支持名称搜索）
     */
    Page<BusinessDomain> listDomains(String tenantId, String keyword, Pageable pageable);

    /**
     * 列出所有业务领域（下拉框用）
     */
    List<BusinessDomain> listAllDomains(String tenantId);

    /**
     * 批量引入表到领域（幂等：已存在的跳过）
     */
    List<DomainTable> importTables(String domainId, TableImportRequest request);

    /**
     * 从领域移除单张表（同时清理关联关系）
     */
    void removeTable(String domainId, String tableId);

    /**
     * 获取领域下的所有表（含数据源信息）
     */
    List<DomainTable> getDomainTables(String domainId);

    /**
     * 获取领域总览摘要（用于下拉列表：id, name, tableCount, relationshipCount）
     */
    List<Map<String, Object>> getDomainSummaries(String tenantId);
}
