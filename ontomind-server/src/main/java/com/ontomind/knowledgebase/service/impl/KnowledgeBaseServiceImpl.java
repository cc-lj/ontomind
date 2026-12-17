package com.ontomind.knowledgebase.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.knowledgebase.model.KnowledgeBase;
import com.ontomind.knowledgebase.repository.KnowledgeBaseRepository;
import com.ontomind.knowledgebase.service.KnowledgeBaseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.support.PageableExecutionUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.*;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBaseServiceImpl implements KnowledgeBaseService {

    private final KnowledgeBaseRepository repository;
    private final ObjectMapper objectMapper;

    // ─── CRUD ────────────────────────────────────────────────

    @Override
    @Transactional
    public KnowledgeBase create(KnowledgeBase kb) {
        log.info("创建知识库: name={}, category={}, backend={}", kb.getName(), kb.getCategory(), kb.getBackend());
        kb.setStatus(KnowledgeBase.ConnectionStatus.disconnected);
        validateConfig(kb);
        return repository.save(kb);
    }

    @Override
    public KnowledgeBase getById(String id) {
        return repository.findById(id)
                .orElseThrow(() -> new NotFoundException("知识库不存在: " + id));
    }

    @Override
    public List<KnowledgeBase> list(String tenantId, String category) {
        return list(tenantId, category, Pageable.unpaged(), false).getContent();
    }

    @Override
    public Page<KnowledgeBase> list(String tenantId, String category, Pageable pageable, boolean allTenants) {
        if (allTenants) {
            if (category != null && !category.isEmpty()) {
                try {
                    KnowledgeBase.Category cat = KnowledgeBase.Category.valueOf(category.toLowerCase());
                    if (pageable.isUnpaged()) {
                        List<KnowledgeBase> all = repository.findByCategory(cat);
                        return PageableExecutionUtils.getPage(all, pageable,
                                () -> repository.countByCategory(cat));
                    }
                    return repository.findByCategory(cat, pageable);
                } catch (IllegalArgumentException e) {
                    throw new BusinessException("无效的知识库类型: " + category);
                }
            }
            return repository.findAll(pageable);
        }
        if (category != null && !category.isEmpty()) {
            try {
                KnowledgeBase.Category cat = KnowledgeBase.Category.valueOf(category.toLowerCase());
                if (pageable.isUnpaged()) {
                    List<KnowledgeBase> all = repository.findByTenantIdAndCategory(tenantId, cat);
                    return PageableExecutionUtils.getPage(all, pageable,
                            () -> repository.countByTenantIdAndCategory(tenantId, cat));
                }
                return repository.findByTenantIdAndCategory(tenantId, cat, pageable);
            } catch (IllegalArgumentException e) {
                throw new BusinessException("无效的知识库类型: " + category);
            }
        }
        return repository.findByTenantId(tenantId, pageable);
    }

    @Override
    @Transactional
    public KnowledgeBase update(String id, KnowledgeBase kb) {
        KnowledgeBase existing = getById(id);
        if (kb.getName() != null) existing.setName(kb.getName());
        if (kb.getDescription() != null) existing.setDescription(kb.getDescription());
        if (kb.getConfigJson() != null) {
            // “留空则不修改”语义：incoming 中敏感字段为空时回填存量值，避免编辑回显脱敏后把凭据冲掉
            existing.setConfigJson(mergeConfigJson(existing.getConfigJson(), kb.getConfigJson()));
            existing.setStatus(KnowledgeBase.ConnectionStatus.disconnected);
            validateConfig(existing);
        }
        existing.setUpdatedAt(LocalDateTime.now());
        return repository.save(existing);
    }

    @Override
    @Transactional
    public void delete(String id) {
        if (!repository.existsById(id)) {
            throw new NotFoundException("知识库不存在: " + id);
        }
        log.info("删除知识库: id={}", id);
        repository.deleteById(id);
    }

    /** 知识库 configJson 中的敏感凭据字段名（回显脱敏 + 更新时“留空则不修改”回填） */
    private static final Set<String> SENSITIVE_KEYS = Set.of("api_key", "password", "connection_string");

    /** incoming 中敏感字段为空/缺失时回填存量值；其余按 incoming 落库。解析失败原样返回 incoming。 */
    private String mergeConfigJson(String existingJson, String incomingJson) {
        try {
            ObjectNode existing = (ObjectNode) objectMapper.readTree(existingJson);
            ObjectNode incoming = (ObjectNode) objectMapper.readTree(incomingJson);
            for (String key : SENSITIVE_KEYS) {
                if ((!incoming.has(key) || incoming.get(key).asText("").isEmpty()) && existing.has(key)) {
                    incoming.set(key, existing.get(key));
                }
            }
            return objectMapper.writeValueAsString(incoming);
        } catch (Exception e) {
            return incomingJson;
        }
    }

    @Override
    public long countAll() {
        return repository.count();
    }

    @Override
    public long countDistinctTenants() {
        return repository.countDistinctTenantIds();
    }

    // ─── 连接测试 ────────────────────────────────────────────

    @Override
    public ConnectionTestResult testConnection(String id) {
        KnowledgeBase kb = getById(id);
        long start = System.currentTimeMillis();
        try {
            JsonNode config = parseConfig(kb);
            boolean connected = false;
            String message = "";

            switch (kb.getBackend()) {
                case pinecone -> {
                    connected = testPineconeConnection(config);
                    message = connected ? "Pinecone 连接成功" : "Pinecone 连接失败";
                }
                case weaviate -> {
                    connected = testWeaviateConnection(config);
                    message = connected ? "Weaviate 连接成功" : "Weaviate 连接失败";
                }
                case qdrant -> {
                    connected = testQdrantConnection(config);
                    message = connected ? "Qdrant 连接成功" : "Qdrant 连接失败";
                }
                case milvus -> {
                    connected = testMilvusConnection(config);
                    message = connected ? "Milvus 连接成功" : "Milvus 连接失败";
                }
                case pgvector -> {
                    connected = testPgVectorConnection(config);
                    message = connected ? "PgVector 连接成功" : "PgVector 连接失败";
                }
                case neo4j -> {
                    connected = testNeo4jConnection(config);
                    message = connected ? "Neo4j 连接成功" : "Neo4j 连接失败";
                }
                case falkordb -> {
                    connected = testFalkorDbConnection(config);
                    message = connected ? "FalkorDB 连接成功" : "FalkorDB 连接失败";
                }
                case apache_age -> {
                    connected = testApacheAgeConnection(config);
                    message = connected ? "Apache AGE 连接成功" : "Apache AGE 连接失败";
                }
                case hugegraph -> {
                    connected = testHugeGraphConnection(config);
                    message = connected ? "HugeGraph 连接成功" : "HugeGraph 连接失败";
                }
                default -> throw new BusinessException("不支持的后端类型: " + kb.getBackend());
            }

            long latency = System.currentTimeMillis() - start;
            kb.setLastConnectedAt(LocalDateTime.now());
            kb.setStatus(connected ? KnowledgeBase.ConnectionStatus.connected : KnowledgeBase.ConnectionStatus.error);
            repository.save(kb);
            return new ConnectionTestResult(connected, message, latency);

        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            kb.setStatus(KnowledgeBase.ConnectionStatus.error);
            kb.setLastConnectedAt(LocalDateTime.now());
            repository.save(kb);
            log.error("连接测试失败: id={}, backend={}, error={}", id, kb.getBackend(), e.getMessage());
            return new ConnectionTestResult(false, e.getMessage(), latency);
        }
    }

    // ─── 浏览 ────────────────────────────────────────────────

    @Override
    public BrowseResult browse(String id) {
        KnowledgeBase kb = getById(id);
        try {
            JsonNode config = parseConfig(kb);
            List<String> items = new ArrayList<>();
            Map<String, Object> details = new LinkedHashMap<>();

            switch (kb.getBackend()) {
                case pinecone -> {
                    items = listPineconeIndexes(config);
                    details.put("environment", config.path("environment").asText(""));
                    details.put("backend", "pinecone");
                }
                case weaviate -> {
                    items = listWeaviateClasses(config);
                    details.put("url", config.path("url").asText(""));
                    details.put("backend", "weaviate");
                }
                case qdrant -> {
                    items = listQdrantCollections(config);
                    details.put("host", config.path("host").asText("localhost"));
                    details.put("backend", "qdrant");
                }
                case milvus -> {
                    items = listMilvusCollections(config);
                    details.put("host", config.path("host").asText("localhost"));
                    details.put("backend", "milvus");
                }
                case pgvector -> {
                    items = listPgVectorTables(config);
                    details.put("backend", "pgvector");
                }
                case neo4j -> {
                    items = listNeo4jLabels(config);
                    details.put("uri", config.path("uri").asText(""));
                    details.put("backend", "neo4j");
                }
                case falkordb -> {
                    items = List.of(config.path("graph_name").asText("default"));
                    details.put("host", config.path("host").asText("localhost"));
                    details.put("backend", "falkordb");
                }
                case apache_age -> {
                    items = listApacheAgeGraphs(config);
                    details.put("backend", "apache_age");
                }
                case hugegraph -> {
                    items = List.of(config.path("graph").asText("default"));
                    details.put("url", config.path("url").asText(""));
                    details.put("backend", "hugegraph");
                }
            }
            return new BrowseResult(items, details);
        } catch (Exception e) {
            log.error("浏览失败: id={}, error={}", id, e.getMessage());
            return new BrowseResult(List.of(), Map.of("error", e.getMessage()));
        }
    }

    // ─── Graph Schema 探测 ───────────────────────────────────

    @Override
    public KnowledgeBaseService.GraphSchemaResult probeSchema(String id) {
        KnowledgeBase kb = getById(id);
        if (kb.getCategory() != KnowledgeBase.Category.graph) {
            throw new BusinessException("仅图知识库支持 Schema 探测");
        }
        try {
            JsonNode config = parseConfig(kb);
            return switch (kb.getBackend()) {
                case neo4j -> probeNeo4jSchema(config);
                case falkordb -> probeFalkorDbSchema(config);
                case apache_age -> probeApacheAgeSchema(config);
                case hugegraph -> probeHugeGraphSchema(config);
                default -> throw new BusinessException("不支持的图数据库后端: " + kb.getBackend());
            };
        } catch (Exception e) {
            log.error("Graph Schema 探测失败: id={}, error={}", id, e.getMessage());
            throw new BusinessException("Schema 探测失败: " + e.getMessage());
        }
    }

    // ─── Neo4j Schema 探测实现 ────────────────────────────────

    private KnowledgeBaseService.GraphSchemaResult probeNeo4jSchema(JsonNode config) throws Exception {
        String uri = normalizeNeo4jUri(config.path("uri").asText());
        String user = config.path("user").asText();
        String password = config.path("password").asText();
        String httpUri = uri.replace("bolt://", "http://").replace(":7687", ":7474");
        String auth = Base64.getEncoder().encodeToString((user + ":" + password).getBytes());

        // 1. 获取 labels
        List<String> labelNames = listNeo4jLabels(config);

        // 2. 对每个 label 获取属性键和样本数据 (限制 20 个 label)
        List<KnowledgeBaseService.LabelInfo> labels = new ArrayList<>();
        int maxLabels = Math.min(labelNames.size(), 20);
        for (int i = 0; i < maxLabels; i++) {
            String labelName = labelNames.get(i);
            try {
                // 获取属性键
                String propBody = objectMapper.writeValueAsString(Map.of(
                    "statements", List.of(Map.of("statement",
                        "MATCH (n:`" + labelName.replace("`", "``") + "`) WITH n LIMIT 1 RETURN keys(n) AS propertyKeys"))
                ));
                HttpRequest propReq = HttpRequest.newBuilder(URI.create(httpUri + "/db/neo4j/tx/commit"))
                    .header("Authorization", "Basic " + auth)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(15))
                    .POST(HttpRequest.BodyPublishers.ofString(propBody))
                    .build();
                HttpResponse<String> propRes = httpClient.send(propReq, HttpResponse.BodyHandlers.ofString());
                JsonNode propJson = jsonResponse(propRes);

                List<KnowledgeBaseService.PropertyInfo> properties = new ArrayList<>();
                if (propJson.has("results") && propJson.get("results").size() > 0) {
                    JsonNode firstResult = propJson.get("results").get(0);
                    if (firstResult.has("data") && firstResult.get("data").size() > 0) {
                        JsonNode row = firstResult.get("data").get(0).get("row");
                        if (row != null && row.size() > 0 && row.get(0).isArray()) {
                            row.get(0).forEach(p -> properties.add(
                                new KnowledgeBaseService.PropertyInfo(p.asText(), "String")));
                        }
                    }
                }

                // 获取样本数据
                String sampleBody = objectMapper.writeValueAsString(Map.of(
                    "statements", List.of(Map.of("statement",
                        "MATCH (n:`" + labelName.replace("`", "``") + "`) RETURN properties(n) AS props LIMIT 5"))
                ));
                HttpRequest sampleReq = HttpRequest.newBuilder(URI.create(httpUri + "/db/neo4j/tx/commit"))
                    .header("Authorization", "Basic " + auth)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(15))
                    .POST(HttpRequest.BodyPublishers.ofString(sampleBody))
                    .build();
                HttpResponse<String> sampleRes = httpClient.send(sampleReq, HttpResponse.BodyHandlers.ofString());
                JsonNode sampleJson = jsonResponse(sampleRes);

                List<Map<String, Object>> sampleData = new ArrayList<>();
                if (sampleJson.has("results") && sampleJson.get("results").size() > 0) {
                    JsonNode firstResult = sampleJson.get("results").get(0);
                    if (firstResult.has("data")) {
                        for (JsonNode d : firstResult.get("data")) {
                            if (d.has("row") && d.get("row").size() > 0) {
                                JsonNode props = d.get("row").get(0);
                                if (props != null && props.isObject()) {
                                    Map<String, Object> sample = new LinkedHashMap<>();
                                    props.fields().forEachRemaining(f ->
                                        sample.put(f.getKey(), f.getValue().asText()));
                                    sampleData.add(sample);
                                }
                            }
                        }
                    }
                }

                labels.add(new KnowledgeBaseService.LabelInfo(labelName, properties, sampleData));
            } catch (Exception e) {
                log.warn("Neo4j label {} Schema 探测失败: {}", labelName, e.getMessage());
                labels.add(new KnowledgeBaseService.LabelInfo(labelName, List.of(), List.of()));
            }
        }

        // 3. 获取关系类型及端点标签
        List<KnowledgeBaseService.RelationshipInfo> relationships = new ArrayList<>();
        try {
            String relBody = objectMapper.writeValueAsString(Map.of(
                "statements", List.of(Map.of("statement", "CALL db.relationshipTypes()"))
            ));
            HttpRequest relReq = HttpRequest.newBuilder(URI.create(httpUri + "/db/neo4j/tx/commit"))
                .header("Authorization", "Basic " + auth)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(relBody))
                .build();
            HttpResponse<String> relRes = httpClient.send(relReq, HttpResponse.BodyHandlers.ofString());
            JsonNode relJson = jsonResponse(relRes);

            List<String> relTypes = new ArrayList<>();
            if (relJson.has("results") && relJson.get("results").size() > 0) {
                JsonNode firstResult = relJson.get("results").get(0);
                if (firstResult.has("data")) {
                    for (JsonNode d : firstResult.get("data")) {
                        if (d.has("row") && d.get("row").size() > 0) {
                            relTypes.add(d.get("row").get(0).asText());
                        }
                    }
                }
            }

            // 对每种关系类型查端点标签 (限制 15 个)
            int maxRels = Math.min(relTypes.size(), 15);
            for (int i = 0; i < maxRels; i++) {
                String relType = relTypes.get(i);
                try {
                    String endBody = objectMapper.writeValueAsString(Map.of(
                        "statements", List.of(Map.of("statement",
                            "MATCH (a)-[r:`" + relType.replace("`", "``") + "`]->(b) " +
                            "RETURN DISTINCT labels(a) AS startLabels, labels(b) AS endLabels LIMIT 5"))
                    ));
                    HttpRequest endReq = HttpRequest.newBuilder(URI.create(httpUri + "/db/neo4j/tx/commit"))
                        .header("Authorization", "Basic " + auth)
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(15))
                        .POST(HttpRequest.BodyPublishers.ofString(endBody))
                        .build();
                    HttpResponse<String> endRes = httpClient.send(endReq, HttpResponse.BodyHandlers.ofString());
                    JsonNode endJson = jsonResponse(endRes);

                    List<String> startLabelsRaw = new ArrayList<>();
                    List<String> endLabelsRaw = new ArrayList<>();
                    if (endJson.has("results") && endJson.get("results").size() > 0) {
                        JsonNode firstResult = endJson.get("results").get(0);
                        if (firstResult.has("data")) {
                            for (JsonNode d : firstResult.get("data")) {
                                if (d.has("row")) {
                                    JsonNode sl = d.get("row").get(0);
                                    JsonNode el = d.get("row").get(1);
                                    if (sl != null && sl.isArray()) sl.forEach(l -> startLabelsRaw.add(l.asText()));
                                    if (el != null && el.isArray()) el.forEach(l -> endLabelsRaw.add(l.asText()));
                                }
                            }
                        }
                    }
                    List<String> startLabels = startLabelsRaw.stream().distinct().collect(java.util.stream.Collectors.toList());
                    List<String> endLabels = endLabelsRaw.stream().distinct().collect(java.util.stream.Collectors.toList());
                    relationships.add(new KnowledgeBaseService.RelationshipInfo(relType, startLabels, endLabels));
                } catch (Exception e) {
                    log.warn("Neo4j 关系 {} 端点探测失败: {}", relType, e.getMessage());
                    relationships.add(new KnowledgeBaseService.RelationshipInfo(relType, List.of(), List.of()));
                }
            }
        } catch (Exception e) {
            log.warn("Neo4j 关系类型查询失败: {}", e.getMessage());
        }

        log.info("Neo4j Schema 探测完成: {} labels, {} relationships", labels.size(), relationships.size());
        return new KnowledgeBaseService.GraphSchemaResult(labels, relationships);
    }

    // ─── FalkorDB / Apache AGE / HugeGraph Schema (stub) ──────

    private KnowledgeBaseService.GraphSchemaResult probeFalkorDbSchema(JsonNode config) {
        // FalkorDB: 返回基础 stub
        String graphName = config.path("graph_name").asText("default");
        List<KnowledgeBaseService.LabelInfo> labels = List.of(
            new KnowledgeBaseService.LabelInfo(graphName, List.of(), List.of())
        );
        return new KnowledgeBaseService.GraphSchemaResult(labels, List.of());
    }

    private KnowledgeBaseService.GraphSchemaResult probeApacheAgeSchema(JsonNode config) {
        String graphName = config.path("graph_name").asText("");
        List<KnowledgeBaseService.LabelInfo> labels = List.of(
            new KnowledgeBaseService.LabelInfo(!graphName.isEmpty() ? graphName : "default", List.of(), List.of())
        );
        return new KnowledgeBaseService.GraphSchemaResult(labels, List.of());
    }

    private KnowledgeBaseService.GraphSchemaResult probeHugeGraphSchema(JsonNode config) {
        String graph = config.path("graph").asText("hugegraph");
        List<KnowledgeBaseService.LabelInfo> labels = List.of(
            new KnowledgeBaseService.LabelInfo(graph, List.of(), List.of())
        );
        return new KnowledgeBaseService.GraphSchemaResult(labels, List.of());
    }

    // ─── 向量搜索 ────────────────────────────────────────────

    @Override
    public SearchResult search(String id, String query, int topK) {
        KnowledgeBase kb = getById(id);
        if (kb.getCategory() != KnowledgeBase.Category.rag) {
            throw new BusinessException("仅 RAG 知识库支持向量搜索");
        }
        try {
            JsonNode config = parseConfig(kb);
            return switch (kb.getBackend()) {
                case pinecone -> searchPinecone(config, query, topK);
                case weaviate -> searchWeaviate(config, query, topK);
                case qdrant -> searchQdrant(config, query, topK);
                case pgvector -> searchPgVector(config, query, topK);
                default -> new SearchResult(List.of(), 0);
            };
        } catch (Exception e) {
            log.error("向量搜索失败: id={}, error={}", id, e.getMessage());
            throw new BusinessException("搜索失败: " + e.getMessage());
        }
    }

    // ─── 图查询 ──────────────────────────────────────────────

    @Override
    public QueryResult executeQuery(String id, String query, String language) {
        KnowledgeBase kb = getById(id);
        if (kb.getCategory() != KnowledgeBase.Category.graph) {
            throw new BusinessException("仅知识图谱库支持图查询");
        }
        try {
            JsonNode config = parseConfig(kb);
            return switch (kb.getBackend()) {
                case neo4j -> executeNeo4jQuery(config, query);
                case falkordb -> executeFalkorDbQuery(config, query);
                case apache_age -> executeApacheAgeQuery(config, query);
                case hugegraph -> executeHugeGraphQuery(config, query);
                default -> new QueryResult(List.of(), List.of(), 0);
            };
        } catch (Exception e) {
            log.error("图查询失败: id={}, error={}", id, e.getMessage());
            throw new BusinessException("查询失败: " + e.getMessage());
        }
    }

    // ─── 配置校验 ────────────────────────────────────────────

    private void validateConfig(KnowledgeBase kb) {
        try {
            JsonNode config = parseConfig(kb);
            // 基础校验：确保 JSON 可解析
            if (!config.isObject()) {
                throw new BusinessException("配置必须为 JSON 对象");
            }
        } catch (Exception e) {
            if (e instanceof BusinessException) throw e;
            throw new BusinessException("配置 JSON 解析失败: " + e.getMessage());
        }
    }

    private JsonNode parseConfig(KnowledgeBase kb) {
        try {
            return objectMapper.readTree(kb.getConfigJson());
        } catch (Exception e) {
            throw new BusinessException("配置 JSON 解析失败: " + e.getMessage());
        }
    }

    // ─── HTTP 工具方法 ───────────────────────────────────────

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private HttpRequest.Builder authorizedGet(String url, String apiKey) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json");
        if (apiKey != null && !apiKey.isEmpty()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        return builder;
    }

    private HttpRequest.Builder authorizedPost(String url, String apiKey, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body != null ? body : "{}"));
        if (apiKey != null && !apiKey.isEmpty()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        return builder;
    }

    private JsonNode jsonResponse(HttpResponse<String> response) throws Exception {
        if (response.statusCode() >= 200 && response.statusCode() < 300) {
            return objectMapper.readTree(response.body());
        }
        throw new BusinessException("HTTP " + response.statusCode() + ": " + response.body());
    }

    // ─── RAG 连接测试实现 ─────────────────────────────────────

    private boolean testPineconeConnection(JsonNode config) throws Exception {
        String apiKey = config.path("api_key").asText();
        String env = config.path("environment").asText();
        String indexName = config.path("index_name").asText();
        String url = "https://" + indexName + "-" + env + ".svc.pinecone.io/describe_index_stats";
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("Api-Key", apiKey)
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        return res.statusCode() == 200;
    }

    private boolean testWeaviateConnection(JsonNode config) throws Exception {
        String url = config.path("url").asText();
        String apiKey = config.path("api_key").asText();
        HttpRequest req = authorizedGet(url + "/v1/meta", apiKey).GET().build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        return res.statusCode() == 200;
    }

    private boolean testQdrantConnection(JsonNode config) throws Exception {
        String host = config.path("host").asText("localhost");
        int port = config.path("port").asInt(6333);
        String apiKey = config.path("api_key").asText();
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://" + host + ":" + port + "/collections"))
                .timeout(Duration.ofSeconds(10));
        if (apiKey != null && !apiKey.isEmpty()) {
            builder.header("api-key", apiKey);
        }
        HttpResponse<String> res = httpClient.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
        return res.statusCode() == 200;
    }

    private boolean testMilvusConnection(JsonNode config) throws Exception {
        String host = config.path("host").asText("localhost");
        int port = config.path("port").asInt(19530);
        HttpRequest req = HttpRequest.newBuilder(
                URI.create("http://" + host + ":" + port + "/api/v1/health"))
                .timeout(Duration.ofSeconds(10))
                .GET().build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        return res.statusCode() == 200;
    }

    private boolean testPgVectorConnection(JsonNode config) throws Exception {
        String connStr = config.path("connection_string").asText();
        try (Connection conn = DriverManager.getConnection(connStr)) {
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("SELECT 1");
                return true;
            }
        }
    }

    private boolean testNeo4jConnection(JsonNode config) throws Exception {
        String uri = normalizeNeo4jUri(config.path("uri").asText());
        String user = config.path("user").asText();
        String password = config.path("password").asText();
        // 使用 Neo4j 4.x/5.x 事务性 Cypher HTTP API 进行连接测试（/db/data/ 为 3.x 旧端点已废弃）
        String httpUri = uri.replace("bolt://", "http://")
                .replace(":7687", ":7474") + "/db/neo4j/tx/commit";
        String auth = Base64.getEncoder().encodeToString((user + ":" + password).getBytes());
        String body = objectMapper.writeValueAsString(Map.of(
                "statements", List.of(Map.of("statement", "RETURN 1"))
        ));
        HttpRequest req = HttpRequest.newBuilder(URI.create(httpUri))
                .header("Authorization", "Basic " + auth)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() == 200) {
            return true;
        }
        throw new BusinessException("HTTP " + res.statusCode() + ": " + truncateBody(res.body()));
    }

    private boolean testFalkorDbConnection(JsonNode config) throws Exception {
        // FalkorDB uses Redis protocol - simple PING test via TCP
        String host = config.path("host").asText("localhost");
        int port = config.path("port").asInt(6379);
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), 5000);
            socket.getOutputStream().write("*1\r\n$4\r\nPING\r\n".getBytes());
            socket.getOutputStream().flush();
            byte[] buf = new byte[1024];
            int read = socket.getInputStream().read(buf);
            String response = new String(buf, 0, read);
            return response.startsWith("+PONG") || response.startsWith("$2");
        }
    }

    private boolean testApacheAgeConnection(JsonNode config) throws Exception {
        String connStr = config.path("connection_string").asText();
        try (Connection conn = DriverManager.getConnection(connStr)) {
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("SELECT 1");
                return true;
            }
        }
    }

    private boolean testHugeGraphConnection(JsonNode config) throws Exception {
        String url = config.path("url").asText();
        String user = config.path("user").asText("");
        String password = config.path("password").asText("");
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create(url + "/versions"))
                .timeout(Duration.ofSeconds(10));
        if (!user.isEmpty()) {
            String auth = Base64.getEncoder().encodeToString((user + ":" + password).getBytes());
            builder.header("Authorization", "Basic " + auth);
        }
        HttpResponse<String> res = httpClient.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
        return res.statusCode() == 200;
    }

    // ─── RAG 浏览实现 ─────────────────────────────────────────

    List<String> listPineconeIndexes(JsonNode config) {
        return List.of(config.path("index_name").asText("unknown"));
    }

    List<String> listWeaviateClasses(JsonNode config) throws Exception {
        String url = config.path("url").asText();
        String apiKey = config.path("api_key").asText();
        HttpRequest req = authorizedGet(url + "/v1/schema", apiKey).GET().build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode json = jsonResponse(res);
        List<String> classes = new ArrayList<>();
        if (json.has("classes")) {
            json.get("classes").forEach(c -> classes.add(c.path("class").asText("")));
        }
        return classes;
    }

    List<String> listQdrantCollections(JsonNode config) throws Exception {
        String host = config.path("host").asText("localhost");
        int port = config.path("port").asInt(6333);
        String apiKey = config.path("api_key").asText();
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://" + host + ":" + port + "/collections"));
        if (apiKey != null && !apiKey.isEmpty()) builder.header("api-key", apiKey);
        HttpResponse<String> res = httpClient.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
        JsonNode json = jsonResponse(res);
        List<String> items = new ArrayList<>();
        if (json.has("result") && json.get("result").has("collections")) {
            json.get("result").get("collections").forEach(c -> items.add(c.path("name").asText("")));
        }
        return items;
    }

    List<String> listMilvusCollections(JsonNode config) throws Exception {
        String host = config.path("host").asText("localhost");
        int port = config.path("port").asInt(19530);
        String user = config.path("user").asText();
        String password = config.path("password").asText();
        HttpRequest req = HttpRequest.newBuilder(
                URI.create("http://" + host + ":" + port + "/api/v1/collections"))
                .header("Authorization", "Bearer " + user + ":" + password)
                .timeout(Duration.ofSeconds(10))
                .GET().build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode json = jsonResponse(res);
        List<String> items = new ArrayList<>();
        if (json.isArray()) {
            json.forEach(c -> items.add(c.asText()));
        }
        return items;
    }

    List<String> listPgVectorTables(JsonNode config) throws Exception {
        String connStr = config.path("connection_string").asText();
        try (Connection conn = DriverManager.getConnection(connStr)) {
            try (Statement stmt = conn.createStatement()) {
                ResultSet rs = stmt.executeQuery(
                    "SELECT table_schema, table_name FROM information_schema.tables WHERE table_type = 'BASE TABLE' ORDER BY table_schema, table_name");
                List<String> tables = new ArrayList<>();
                while (rs.next()) {
                    String schema = rs.getString("table_schema");
                    String tableName = rs.getString("table_name");
                    if (schema != null && !schema.equals("public") && !schema.isEmpty()) {
                        tables.add("\"" + schema + "\".\"" + tableName + "\"");
                    } else {
                        tables.add("\"" + tableName + "\"");
                    }
                }
                return tables;
            }
        }
    }

    // ─── Graph 浏览实现 ───────────────────────────────────────

    List<String> listNeo4jLabels(JsonNode config) throws Exception {
        String uri = normalizeNeo4jUri(config.path("uri").asText());
        String user = config.path("user").asText();
        String password = config.path("password").asText();
        String httpUri = uri.replace("bolt://", "http://")
                .replace(":7687", ":7474");
        String auth = Base64.getEncoder().encodeToString((user + ":" + password).getBytes());
        HttpRequest req = HttpRequest.newBuilder(URI.create(httpUri + "/db/neo4j/tx/commit"))
                .header("Authorization", "Basic " + auth)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"statements\":[{\"statement\":\"CALL db.labels()\"}]}"))
                .build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode json = jsonResponse(res);
        List<String> labels = new ArrayList<>();
        if (json.has("results")) {
            json.get("results").forEach(result -> {
                if (result.has("data")) {
                    result.get("data").forEach(row -> {
                        if (row.has("row") && row.get("row").size() > 0) {
                            labels.add(row.get("row").get(0).asText());
                        }
                    });
                }
            });
        }
        return labels;
    }

    List<String> listApacheAgeGraphs(JsonNode config) throws Exception {
        String connStr = config.path("connection_string").asText();
        try (Connection conn = DriverManager.getConnection(connStr)) {
            try (Statement stmt = conn.createStatement()) {
                ResultSet rs = stmt.executeQuery("SELECT name FROM ag_catalog.ag_graph");
                List<String> graphs = new ArrayList<>();
                while (rs.next()) graphs.add(rs.getString("name"));
                return graphs;
            }
        }
    }

    // ─── RAG 搜索实现 ─────────────────────────────────────────

    private SearchResult searchPinecone(JsonNode config, String query, int topK) throws Exception {
        String apiKey = config.path("api_key").asText();
        String env = config.path("environment").asText();
        String indexName = config.path("index_name").asText();
        String url = "https://" + indexName + "-" + env + ".svc.pinecone.io/query";
        String body = String.format(
            "{\"topK\":%d,\"includeMetadata\":true,\"vector\":%s}",
            topK, jsonArray(embeddingPlaceholder()));
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("Api-Key", apiKey)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode json = jsonResponse(res);
        List<Map<String, Object>> results = new ArrayList<>();
        if (json.has("matches")) {
            json.get("matches").forEach(m -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", m.path("id").asText(""));
                row.put("score", m.path("score").asDouble(0.0));
                if (m.has("metadata")) {
                    m.get("metadata").fields().forEachRemaining(e ->
                        row.put(e.getKey(), e.getValue().asText()));
                }
                results.add(row);
            });
        }
        return new SearchResult(results, results.size());
    }

    SearchResult searchWeaviate(JsonNode config, String query, int topK) throws Exception {
        String url = config.path("url").asText();
        String apiKey = config.path("api_key").asText();
        String className = config.path("index_name").asText();
        String graphqlBody = String.format(
            "{\"query\":\"{ Get { %s(nearText: { concepts: [\\\"%s\\\"] } limit: %d) { _additional { id distance } } } }\"}",
            className, query, topK);
        HttpRequest req = authorizedPost(url + "/v1/graphql", apiKey, graphqlBody).build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode json = jsonResponse(res);
        List<Map<String, Object>> results = new ArrayList<>();
        if (json.has("data") && json.get("data").has("Get")) {
            JsonNode items = json.get("data").get("Get").get(className);
            if (items != null && items.isArray()) {
                items.forEach(item -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", item.at("/_additional/id").asText(""));
                    row.put("distance", item.at("/_additional/distance").asDouble(0.0));
                    results.add(row);
                });
            }
        }
        return new SearchResult(results, results.size());
    }

    SearchResult searchQdrant(JsonNode config, String query, int topK) throws Exception {
        String host = config.path("host").asText("localhost");
        int port = config.path("port").asInt(6333);
        String apiKey = config.path("api_key").asText("");
        String collectionName = config.path("grpc_port").asText("default");
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://" + host + ":" + port + "/collections/" + collectionName + "/points/search"))
                .header("Content-Type", "application/json");
        if (apiKey != null && !apiKey.isEmpty()) builder.header("api-key", apiKey);
        String body = String.format("{\"vector\":%s,\"limit\":%d,\"with_payload\":true}",
                jsonArray(embeddingPlaceholder()), topK);
        HttpRequest req = builder.POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(Duration.ofSeconds(30))
                .build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode json = jsonResponse(res);
        List<Map<String, Object>> results = new ArrayList<>();
        if (json.has("result")) {
            json.get("result").forEach(p -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", p.path("id").asText(""));
                row.put("score", p.path("score").asDouble(0.0));
                if (p.has("payload")) {
                    p.get("payload").fields().forEachRemaining(e ->
                        row.put(e.getKey(), e.getValue().asText()));
                }
                results.add(row);
            });
        }
        return new SearchResult(results, results.size());
    }

    SearchResult searchPgVector(JsonNode config, String query, int topK) throws Exception {
        String connStr = config.path("connection_string").asText();
        try (Connection conn = DriverManager.getConnection(connStr)) {
            String sql = "SELECT * FROM documents ORDER BY embedding <=> ?::vector LIMIT ?";
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, "[" + embeddingPlaceholder() + "]");
                stmt.setInt(2, topK);
                ResultSet rs = stmt.executeQuery();
                List<Map<String, Object>> rows = new ArrayList<>();
                ResultSetMetaData meta = rs.getMetaData();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        if (!"embedding".equalsIgnoreCase(meta.getColumnName(i))) {
                            row.put(meta.getColumnName(i), rs.getObject(i));
                        }
                    }
                    rows.add(row);
                }
                return new SearchResult(rows, rows.size());
            }
        }
    }

    // ─── Graph 查询实现 ───────────────────────────────────────

    QueryResult executeNeo4jQuery(JsonNode config, String query) throws Exception {
        String uri = normalizeNeo4jUri(config.path("uri").asText());
        String user = config.path("user").asText();
        String password = config.path("password").asText();
        String httpUri = uri.replace("bolt://", "http://")
                .replace(":7687", ":7474");
        String auth = Base64.getEncoder().encodeToString((user + ":" + password).getBytes());
        // 将多语句脚本拆分为独立语句，每条作为 statements 数组的独立元素
        List<String> stmts = splitCypherStatements(query);
        List<Map<String, String>> statementList = new ArrayList<>();
        for (String stmt : stmts) {
            String trimmed = stmt.trim();
            if (!trimmed.isEmpty()) {
                statementList.add(Map.of("statement", trimmed));
            }
        }
        if (statementList.isEmpty()) {
            return new QueryResult(List.of(), List.of(), 0);
        }

        String body = objectMapper.writeValueAsString(Map.of(
            "statements", statementList
        ));
        HttpRequest req = HttpRequest.newBuilder(URI.create(httpUri + "/db/neo4j/tx/commit"))
                .header("Authorization", "Basic " + auth)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode json = jsonResponse(res);
        return parseNeo4jResult(json);
    }

    QueryResult executeFalkorDbQuery(JsonNode config, String query) throws Exception {
        // FalkorDB uses RedisGraph - simplified via socket
        String host = config.path("host").asText("localhost");
        int port = config.path("port").asInt(6379);
        String graphName = config.path("graph_name").asText("default");
        String cmd = buildRedisGraphCommand(graphName, query);
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), 5000);
            socket.getOutputStream().write(cmd.getBytes());
            socket.getOutputStream().flush();
            byte[] buf = new byte[65536];
            int read = socket.getInputStream().read(buf);
            String response = new String(buf, 0, read);
            return parseRedisGraphResult(response);
        }
    }

    QueryResult executeApacheAgeQuery(JsonNode config, String query) throws Exception {
        String connStr = config.path("connection_string").asText();
        String graphName = config.path("graph_name").asText("");
        try (Connection conn = DriverManager.getConnection(connStr)) {
            try (Statement stmt = conn.createStatement()) {
                String sql = !graphName.isEmpty()
                    ? "SELECT * FROM cypher('" + graphName + "', $$" + query + "$$) AS (v agtype)"
                    : "SELECT * FROM ag_catalog.cypher(NULL, $$" + query + "$$) AS (v agtype)";
                ResultSet rs = stmt.executeQuery(sql);
                return resultSetToQueryResult(rs);
            }
        }
    }

    QueryResult executeHugeGraphQuery(JsonNode config, String query) throws Exception {
        String url = config.path("url").asText();
        String graph = config.path("graph").asText("hugegraph");
        String user = config.path("user").asText("");
        String password = config.path("password").asText("");
        String gremlinEndpoint = config.path("gremlin_endpoint").asText("");
        // Use Gremlin endpoint if provided, otherwise default REST API
        String endpoint = !gremlinEndpoint.isEmpty()
            ? gremlinEndpoint
            : url + "/graphs/" + graph + "/gremlin";
        String body = objectMapper.writeValueAsString(Map.of("gremlin", query));
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (!user.isEmpty()) {
            String auth = Base64.getEncoder().encodeToString((user + ":" + password).getBytes());
            builder.header("Authorization", "Basic " + auth);
        }
        HttpResponse<String> res = httpClient.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
        try {
            JsonNode json = jsonResponse(res);
            return parseGremlinResult(json);
        } catch (Exception e) {
            // Fallback: return raw response
            List<Map<String, Object>> rows = new ArrayList<>();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("result", res.body());
            rows.add(row);
            return new QueryResult(List.of("result"), rows, 1);
        }
    }

    // ─── 结果解析工具 ─────────────────────────────────────────

    private QueryResult parseNeo4jResult(JsonNode json) {
        // 检查 Neo4j 返回的错误信息
        if (json.has("errors") && json.get("errors").size() > 0) {
            StringBuilder errMsg = new StringBuilder();
            json.get("errors").forEach(err -> {
                String code = err.has("code") ? err.get("code").asText() : "unknown";
                String msg = err.has("message") ? err.get("message").asText() : "";
                errMsg.append("[").append(code).append("] ").append(msg).append("; ");
            });
            throw new BusinessException("Neo4j 查询错误: " + errMsg.toString());
        }

        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();

        if (json.has("results") && json.get("results").size() > 0) {
            // 遍历所有 results，合并数据（多条语句可能返回多组结果）
            for (JsonNode result : json.get("results")) {
                List<String> resultCols = new ArrayList<>();
                if (result.has("columns")) {
                    result.get("columns").forEach(c -> resultCols.add(c.asText()));
                }
                if (result.has("data") && !resultCols.isEmpty()) {
                    for (JsonNode d : result.get("data")) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        if (d.has("row")) {
                            for (int i = 0; i < resultCols.size(); i++) {
                                JsonNode cell = d.get("row").get(i);
                                row.put(resultCols.get(i), cell.isTextual() ? cell.asText() : cell.toString());
                            }
                        }
                        rows.add(row);
                    }
                    // 使用最后一组有数据的列名
                    if (!resultCols.isEmpty()) {
                        columns = resultCols;
                    }
                }
            }
        }
        return new QueryResult(columns, rows, rows.size());
    }

    /**
     * 将多条分号分隔的 Cypher 语句拆分为独立语句列表。
     * 会正确处理字符串字面量（单引号/双引号）和注释（// 行注释，/* 块注释）。
     */
    private List<String> splitCypherStatements(String script) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;

        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            char next = (i + 1 < script.length()) ? script.charAt(i + 1) : '\0';

            // 处理行注释结束（换行）
            if (inLineComment) {
                current.append(c);
                if (c == '\n' || c == '\r') {
                    inLineComment = false;
                }
                continue;
            }

            // 处理块注释结束 */
            if (inBlockComment) {
                current.append(c);
                if (c == '*' && next == '/') {
                    current.append(next);
                    inBlockComment = false;
                    i++; // skip '/'
                }
                continue;
            }

            // 处理字符串转义
            if (inSingleQuote) {
                current.append(c);
                if (c == '\\' && next == '\'') {
                    current.append(next);
                    i++; // skip escaped quote
                } else if (c == '\'') {
                    inSingleQuote = false;
                }
                continue;
            }
            if (inDoubleQuote) {
                current.append(c);
                if (c == '\\' && next == '"') {
                    current.append(next);
                    i++; // skip escaped quote
                } else if (c == '"') {
                    inDoubleQuote = false;
                }
                continue;
            }

            // 检测注释和字符串开始
            if (c == '/' && next == '/') {
                inLineComment = true;
                current.append(c);
                continue;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                current.append(c);
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                current.append(c);
                continue;
            }
            if (c == '"') {
                inDoubleQuote = true;
                current.append(c);
                continue;
            }

            // 分号 = 语句分隔符
            if (c == ';') {
                statements.add(current.toString());
                current.setLength(0);
                continue;
            }

            current.append(c);
        }

        // 最后一条语句（可能没有分号结尾）
        String last = current.toString().trim();
        if (!last.isEmpty()) {
            statements.add(last);
        }

        return statements;
    }

    private QueryResult parseRedisGraphResult(String response) {
        List<Map<String, Object>> rows = new ArrayList<>();
        String[] lines = response.split("\r\n");
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith("$")) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("result", i + 1 < lines.length ? lines[i + 1] : lines[i]);
                rows.add(row);
            }
        }
        return new QueryResult(List.of("result"), rows, rows.size());
    }

    private QueryResult parseGremlinResult(JsonNode json) {
        List<String> columns = List.of("result");
        List<Map<String, Object>> rows = new ArrayList<>();
        if (json.has("data") && json.get("data").isArray()) {
            json.get("data").forEach(item -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("result", item.toString());
                rows.add(row);
            });
        }
        return new QueryResult(columns, rows, rows.size());
    }

    private QueryResult resultSetToQueryResult(ResultSet rs) throws Exception {
        ResultSetMetaData meta = rs.getMetaData();
        List<String> columns = new ArrayList<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            columns.add(meta.getColumnName(i));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (String col : columns) {
                row.put(col, rs.getObject(col));
            }
            rows.add(row);
        }
        return new QueryResult(columns, rows, rows.size());
    }

    // ─── 工具方法 ─────────────────────────────────────────────

    /**
     * 规范化 Neo4j URI：确保 URI 带有 scheme（bolt://）。
     * 用户可能输入 bare IP:port（如 123.249.107.160:7687）或完整 bolt:// URI，
     * 统一补全 scheme 后再做后续的协议/端口替换。
     */
    private String normalizeNeo4jUri(String uri) {
        if (uri == null || uri.isEmpty()) {
            return uri;
        }
        // 如果已经包含 scheme，直接返回
        if (uri.contains("://")) {
            return uri;
        }
        // 否则默认作为 Bolt URI 处理
        return "bolt://" + uri;
    }

    private String truncateBody(String body) {
        if (body == null || body.isEmpty()) {
            return "(empty)";
        }
        return body.length() > 200 ? body.substring(0, 200) + "..." : body;
    }

    private String jsonArray(String value) {
        return "[" + value + "]";
    }

    private String embeddingPlaceholder() {
        // 实际生产中需要调用 LLM embedding API 获取查询向量
        // 这里返回 384 维的占位向量 (适用于 all-MiniLM-L6-v2)
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 384; i++) {
            if (i > 0) sb.append(",");
            sb.append("0.01");
        }
        return sb.toString();
    }

    private String buildRedisGraphCommand(String graphName, String query) {
        String command = "GRAPH.QUERY " + graphName + " \"" + query + "\"";
        String[] parts = command.split(" ");
        StringBuilder sb = new StringBuilder();
        sb.append("*").append(parts.length).append("\r\n");
        for (String part : parts) {
            sb.append("$").append(part.length()).append("\r\n");
            sb.append(part).append("\r\n");
        }
        return sb.toString();
    }
}
