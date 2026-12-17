package com.ontomind.knowledgebase.service;

import com.ontomind.knowledgebase.model.KnowledgeBase;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;

public interface KnowledgeBaseService {

    KnowledgeBase create(KnowledgeBase knowledgeBase);

    KnowledgeBase getById(String id);

    List<KnowledgeBase> list(String tenantId, String category);

    Page<KnowledgeBase> list(String tenantId, String category, Pageable pageable, boolean allTenants);

    KnowledgeBase update(String id, KnowledgeBase knowledgeBase);

    void delete(String id);

    ConnectionTestResult testConnection(String id);

    BrowseResult browse(String id);

    SearchResult search(String id, String query, int topK);

    QueryResult executeQuery(String id, String query, String language);

    long countAll();

    long countDistinctTenants();

    record ConnectionTestResult(boolean success, String message, long latencyMs) {}

    record BrowseResult(List<String> items, Map<String, Object> details) {}

    record SearchResult(List<Map<String, Object>> results, int total) {}

    record QueryResult(List<String> columns, List<Map<String, Object>> rows, int total) {}

    // Graph Schema DTOs
    record PropertyInfo(String name, String type) {}
    record LabelInfo(String name, List<PropertyInfo> properties, List<Map<String, Object>> sampleData) {}
    record RelationshipInfo(String type, List<String> startLabels, List<String> endLabels) {}
    record GraphSchemaResult(List<LabelInfo> labels, List<RelationshipInfo> relationships) {}

    /** 探测图知识库完整 Schema（标签、属性、关系、样本数据）。用于 LLM 生成 Cypher。 */
    GraphSchemaResult probeSchema(String id);
}
