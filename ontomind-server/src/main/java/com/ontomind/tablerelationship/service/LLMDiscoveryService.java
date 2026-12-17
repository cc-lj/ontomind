package com.ontomind.tablerelationship.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.common.util.LlmHttpClientFactory;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.service.DataSourceService;
import com.ontomind.modelconfig.model.ModelConfig;
import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.model.ReasoningConfigUtil;
import com.ontomind.modelconfig.repository.ModelConfigRepository;
import com.ontomind.modelconfig.repository.ModelProviderRepository;
import com.ontomind.tablerelationship.model.DomainTable;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import com.ontomind.tablerelationship.model.enums.JoinType;
import com.ontomind.tablerelationship.model.enums.RelationshipType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * LLM 语义发现服务 — 调用 LLM 分析表结构语义，发现潜在关联关系
 *
 * 将领域内所有表的 Schema 和已有的 FK/列名匹配关系作为上下文，
 * 调用 LLM 进行语义推理，返回 JSON 格式的关系列表。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LLMDiscoveryService {

    private final DataSourceService dataSourceService;
    private final ModelProviderRepository modelProviderRepository;
    private final ModelConfigRepository modelConfigRepository;
    private final ObjectMapper objectMapper;

    public static final String DISCOVERY_SYSTEM_PROMPT = """
            你是一个数据库关系分析专家。你需要分析给定的数据库表结构，并结合用户提供的业务参考资料，发现表之间可能的关联关系。

            ## 分析规则

            按以下优先级进行分析：
            1. **外键约束**：如果表结构中存在正式的外键约束，标注 confidence=1.0
            2. **列名语义匹配**：如果列名暗示了关联关系（如 *_id、*_key、*_no 等命名模式，或列名在不同表中重复出现且类型兼容），标注 confidence=0.80-0.95
            3. **业务语义推理**：基于表名、列名、注释以及用户提供的参考资料进行业务推理，标注 confidence=0.60-0.85

            ## 参考资料使用规则

            用户消息中可能包含"## 用户提供的参考资料"章节，其中有需求文档、ER图描述、代码片段、本体模型等业务上下文。请按以下规则利用：

            1. **需求文档/业务说明**：从中提取业务实体和实体间的关系描述。例如"一个客户可以有多个订单"对应 ONE_TO_MANY 关系
            2. **ER图/数据模型**：将ER图中的实体和关系映射到实际的数据库表。如果ER图中的实体名与表名不完全一致，尝试通过语义相似度匹配
            3. **代码片段**：从SQL查询、ORM模型定义、JOIN语句中提取表关联信息
            4. **本体模型/知识图谱**：将本体中的类映射到表、属性映射到列、对象属性映射到外键关系
            5. **命名规范/业务术语**：理解业务领域命名约定，辅助识别隐含的关联关系

            如果参考资料中明确描述了某对表的关联关系，请优先采用并标注较高的 confidence（≥0.85）；如果参考资料与表结构不完全一致，以表结构为准，将参考资料作为辅助判断依据。

            ## 输出格式

            对于每个发现的关系，提供如下 JSON 字段：
            - from_table: 源表名（many 端，使用表结构中的完整表名）
            - to_table: 目标表名（one 端）
            - from_columns: 源列名数组
            - to_columns: 目标列名数组
            - relationship_type: ONE_TO_ONE / ONE_TO_MANY / MANY_TO_ONE / MANY_TO_MANY
            - join_type: INNER_JOIN / LEFT_JOIN / RIGHT_JOIN / FULL_OUTER_JOIN
            - confidence: 0.0-1.0 之间的浮点数
            - reason: 发现理由（中文，如引用了参考资料请注明）
            - semantic_label: 业务语义标签（如 "客户订单"、"设备台账"、"用户档案"）

            请以纯 JSON 数组格式返回。

            ## 约束

            - 只返回真正有意义的关联关系，缺乏明确依据时不要强行猜测
            - 同一表对可以返回多条关系，只要它们的连接列不同（多角色外键，如 billing_address_id / shipping_address_id 都指向 address）
            - 不要重复「已发现的关系」章节中列出的已有「列对」（同一源列到同一目标列只算一条）
            - 表数量较多时（>20张），优先发现业务上最核心的关系
            - 🔴 **实体 vs 量测类**：先区分「实体/档案/主数据表」（行少、唯一编码标识，如 用户档案、台区档案、设备台账）与「量测/事实表」（行多、时间序列/明细，如 15分钟表码/96点、日冻结、线损、三相不平衡）。**量测/事实表之间禁止直接建关系**——它们不是独立实体，同一实体的不同时间粒度读数应在该实体下归并。
            - 🔴 **FK→PK / 唯一键铁律**：to_table（one 端）的连接列必须是主键或唯一列（表结构中标注 [PK] 或 [唯一] 的列）。若 one 端列在表中大量重复（如 fact 表里的 transformer_area_no、meter_asset_no 重复数千次），说明它不是唯一键，不得作为 to_table。关系方向固定为「多端 from_table → 一端 to_table」。
            - 🔴 **多对多禁止直接 join**：禁止输出 relationship_type=MANY_TO_MANY 的直接两表 join（会退化成笛卡尔积爆炸）。多对多由系统的桥接表识别阶段处理，你只需输出桥接表到两端实体的 MANY_TO_ONE 关系（或直接跳过）。
            """;

    /**
     * 使用 LLM 进行语义关系发现
     *
     * @param domainId           领域 ID
     * @param tables             领域中的表
     * @param existingRelations  已存在的关系（FK + 列名匹配）
     * @param providerId         模型提供商 ID
     * @param modelId            模型 ID
     * @return LLM 发现的新关系列表
     */
    public List<TableRelationship> discover(String domainId, List<DomainTable> tables,
                                            List<TableRelationship> existingRelations,
                                            Map<String, TableSchema> schemaCache,
                                            String providerId, String modelId,
                                            String contextText, String systemPrompt,
                                            SseEmitter emitter) throws Exception {
        if (tables.size() < 2) {
            log.info("领域表少于 2 张，跳过 LLM 发现");
            return Collections.emptyList();
        }

        // 1. 查找模型配置
        sendProgress(emitter, String.format("正在加载模型配置 (%s)...", modelId));
        ModelProvider provider = modelProviderRepository.findById(providerId)
                .orElseThrow(() -> new RuntimeException("模型提供商不存在: " + providerId));
        ModelConfig config = modelConfigRepository.findByProviderIdAndModelId(providerId, modelId).orElse(null);
        int maxTokens = (config != null && config.getMaxTokens() != null) ? config.getMaxTokens() : 65536;

        String apiUrl = provider.getApiUrl().trim()
                .replaceAll("^(https?://)+", "$1").replaceAll("/$", "").replaceAll("/responses$", "");
        if (!apiUrl.endsWith("/chat/completions")) {
            apiUrl = apiUrl + "/chat/completions";
        }
        String apiKey = provider.getApiKey() != null ? provider.getApiKey() : "";

        // 2. 构建 Prompt
        sendProgress(emitter, String.format("正在构建分析提示词 (%d 张表, %d 个已有关系)...",
                tables.size(), existingRelations.size()));
        String userPrompt = buildDiscoveryPrompt(tables, existingRelations, schemaCache, contextText);
        sendProgress(emitter, String.format("提示词构建完成 (%d 字符), 模型: %s, Tokens 上限: %d",
                userPrompt.length(), modelId, maxTokens));

        log.info("LLM发现: url={}, model={}, promptLen={}", apiUrl, modelId, userPrompt.length());

        // 3. 构建请求
        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content",
                systemPrompt != null && !systemPrompt.isBlank() ? systemPrompt : DISCOVERY_SYSTEM_PROMPT));
        messages.add(Map.of("role", "user", "content", userPrompt));

        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("model", modelId);
        reqBody.put("messages", messages);
        reqBody.put("max_tokens", maxTokens);
        reqBody.put("temperature", 0.1);
        // Enable streaming to see intermediate thinking/output in real-time
        reqBody.put("stream", true);

        // 思考开关 + 强度：按供应商最新能力分流（DeepSeek/Qwen 可关，GLM/Kimi 常开）
        ReasoningConfigUtil.apply(reqBody, provider.getType(),
                config == null ? null : config.getThinkingEnabled(),
                config == null ? null : config.getReasoningEffort());

        long llmStartTime = System.currentTimeMillis();
        sendProgress(emitter, "正在调用大模型进行语义分析（流式接收）...");

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .header("Content-Type", "application/json")
                .header("Authorization", ModelProvider.authHeaderValue(apiKey, provider.getAuthScheme()))
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(reqBody)))
                .timeout(Duration.ofSeconds(300))
                .build();

        // Use streaming SSE response handler（按供应商「忽略 HTTPS 证书校验」开关选择客户端）
        java.net.http.HttpResponse<java.util.stream.Stream<String>> streamResponse =
                LlmHttpClientFactory.clientFor(provider.getIgnoreSslErrors())
                        .send(request, java.net.http.HttpResponse.BodyHandlers.ofLines());

        if (streamResponse.statusCode() != 200) {
            // For streaming errors, read a few lines for error context
            StringBuilder errBody = new StringBuilder();
            try (java.util.stream.Stream<String> errLines = streamResponse.body()) {
                errLines.limit(20).forEach(errBody::append);
            }
            log.error("LLM API 返回错误: status={}, body={}", streamResponse.statusCode(), errBody);
            throw new RuntimeException("LLM API 错误(" + streamResponse.statusCode() + ")");
        }

        // 4. Parse streaming SSE response
        StringBuilder contentBuilder = new StringBuilder();
        StringBuilder reasoningBuilder = new StringBuilder();
        int chunkCount = 0;
        long lastProgressTime = llmStartTime;

        try (java.util.stream.Stream<String> lines = streamResponse.body()) {
            var iterator = lines.iterator();
            while (iterator.hasNext()) {
                String line = iterator.next();
                if (line == null) continue;
                if (!line.startsWith("data: ")) continue;
                String data = line.substring(6).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;

                try {
                    Map<String, Object> chunk = objectMapper.readValue(data,
                            new TypeReference<Map<String, Object>>() {});
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> choices = (List<Map<String, Object>>) chunk.get("choices");
                    if (choices == null || choices.isEmpty()) continue;

                    Map<String, Object> delta = (Map<String, Object>) choices.get(0).get("delta");
                    if (delta == null) continue;

                    String deltaContent = (String) delta.get("content");
                    String reasoning = (String) delta.get("reasoning_content");

                    if (reasoning != null && !reasoning.isEmpty()) {
                        reasoningBuilder.append(reasoning);
                    }
                    if (deltaContent != null && !deltaContent.isEmpty()) {
                        contentBuilder.append(deltaContent);
                        chunkCount++;
                    }
                    // Send periodic progress (every 2s) with accumulated reasoning/output
                    long now = System.currentTimeMillis();
                    if ((now - lastProgressTime) > 2000) {
                        StringBuilder progress = new StringBuilder();
                        if (reasoningBuilder.length() > 0) {
                            // Show last ~200 chars of reasoning as a preview
                            String preview = reasoningBuilder.length() > 200
                                    ? "... " + reasoningBuilder.substring(reasoningBuilder.length() - 200)
                                    : reasoningBuilder.toString();
                            progress.append("[推理 ").append(reasoningBuilder.length()).append("字符] ")
                                    .append(preview.trim());
                        }
                        if (contentBuilder.length() > 0) {
                            if (progress.length() > 0) progress.append("\n");
                            progress.append("[输出 ").append(contentBuilder.length()).append("字符] ")
                                    .append(chunkCount).append(" 片段已接收");
                        }
                        if (progress.length() > 0) {
                            sendProgress(emitter, progress.toString());
                        }
                        lastProgressTime = now;
                    }
                } catch (Exception e) {
                    // Ignore parse errors for individual SSE chunks
                }
            }
        }

        long llmElapsed = System.currentTimeMillis() - llmStartTime;
        String content = contentBuilder.toString();
        sendProgress(emitter, String.format("大模型流式响应完成 (耗时 %.1f 秒, 响应长度 %d 字符, %d 个片段)",
                llmElapsed / 1000.0, content.length(), chunkCount));

        if (content.isBlank()) {
            throw new RuntimeException("LLM 返回空 content");
        }

        log.info("LLM发现响应长度: {}, 推理长度: {}", content.length(), reasoningBuilder.length());

        // 5. 提取 JSON 数组
        sendProgress(emitter, "正在解析大模型返回的关联关系 JSON...");
        String jsonStr = extractJsonArray(content);
        if (jsonStr == null) {
            log.warn("LLM 响应中未找到 JSON 数组: {}", content.substring(0, Math.min(500, content.length())));
            return Collections.emptyList();
        }

        List<Map<String, Object>> llmRelations = objectMapper.readValue(jsonStr,
                new TypeReference<List<Map<String, Object>>>() {});

        // 6. 转换为 TableRelationship
        Map<String, DomainTable> tableNameMap = tables.stream()
                .collect(Collectors.toMap(DomainTable::getTableName, dt -> dt, (a, b) -> a));

        List<TableRelationship> results = new ArrayList<>();
        for (Map<String, Object> item : llmRelations) {
            try {
                String fromTable = (String) item.get("from_table");
                String toTable = (String) item.get("to_table");
                if (fromTable == null || toTable == null) continue;

                DomainTable source = tableNameMap.get(fromTable);
                DomainTable target = tableNameMap.get(toTable);
                if (source == null || target == null) {
                    log.debug("LLM 引用了非领域表: {} → {}", fromTable, toTable);
                    continue;
                }

                @SuppressWarnings("unchecked")
                List<String> fromCols = (List<String>) item.get("from_columns");
                @SuppressWarnings("unchecked")
                List<String> toCols = (List<String>) item.get("to_columns");
                if (fromCols == null) fromCols = List.of();
                if (toCols == null) toCols = List.of();

                double confidence = 0.6;
                Object confObj = item.get("confidence");
                if (confObj instanceof Number) {
                    confidence = ((Number) confObj).doubleValue();
                }

                String reason = (String) item.getOrDefault("reason", "LLM语义发现");
                String semanticLabel = (String) item.get("semantic_label");
                String relTypeStr = (String) item.getOrDefault("relationship_type", "ONE_TO_MANY");
                RelationshipType relType;
                try {
                    relType = RelationshipType.valueOf(relTypeStr);
                } catch (IllegalArgumentException e) {
                    relType = RelationshipType.ONE_TO_MANY;
                }

                String joinTypeStr = (String) item.getOrDefault("join_type", "INNER_JOIN");
                JoinType joinType;
                try {
                    joinType = JoinType.valueOf(joinTypeStr);
                } catch (IllegalArgumentException e) {
                    joinType = JoinType.INNER_JOIN;
                }

                // 🔴 硬校验：拦截 LLM 输出的明确非法关系，防止事实表×事实表 / 直接 N:N 笛卡尔积爆炸
                // （与确定性阶段的主键门控/唯一性门控对齐；仅拦截「确认非唯一」与「直接多对多」，未知不拦截）
                if (relType == RelationshipType.MANY_TO_MANY) {
                    log.warn("LLM 关系跳过（禁止直接多对多，桥接表由系统单独识别）: {} → {}", fromTable, toTable);
                    continue;
                }
                if (!toCols.isEmpty() && isTargetColumnNonUnique(target, toCols.get(0), schemaCache)) {
                    log.warn("LLM 关系跳过（one 端连接列被画像确认非唯一）: {} → {} ({} 重复)",
                            fromTable, toTable, toCols.get(0));
                    continue;
                }

                String joinCondition = !fromCols.isEmpty() && !toCols.isEmpty()
                        ? source.getTableName() + "." + fromCols.get(0) + " = " + target.getTableName() + "." + toCols.get(0)
                        : null;

                TableRelationship rel = TableRelationship.builder()
                        .domainId(domainId)
                        .sourceTableId(source.getId())
                        .targetTableId(target.getId())
                        .sourceColumns(objectMapper.writeValueAsString(fromCols))
                        .targetColumns(objectMapper.writeValueAsString(toCols))
                        .relationshipType(relType)
                        .joinType(joinType)
                        .joinCondition(joinCondition)
                        .description(reason)
                        .confidence(clamp(confidence, 0.5, 1.0))
                        .discoveryMethod(DiscoveryMethod.LLM_SEMANTIC)
                        .semanticLabel(semanticLabel)
                        .build();

                results.add(rel);
            } catch (Exception e) {
                log.warn("LLM 关系解析失败: {}", e.getMessage());
            }
        }

        log.info("LLM 发现 {} 个关系", results.size());
        sendProgress(emitter, String.format("LLM 语义分析完成：从 %d 个候选关系中解析出 %d 个有效关系",
                llmRelations.size(), results.size()));
        return results;
    }

    private void sendProgress(SseEmitter emitter, String msg) {
        if (emitter != null) {
            try {
                emitter.send(SseEmitter.event().name("progress").data(msg));
            } catch (IOException e) {
                log.debug("Failed to send SSE progress: {}", e.getMessage());
            }
        }
    }

    /**
     * 构建 LLM 发现 Prompt
     */
    private String buildDiscoveryPrompt(List<DomainTable> tables,
                                        List<TableRelationship> existingRelations,
                                        Map<String, TableSchema> schemaCache,
                                        String contextText) {
        StringBuilder sb = new StringBuilder();

        // 用户提供的文档/代码上下文
        if (contextText != null && !contextText.isBlank()) {
            sb.append("## 用户提供的参考资料\n\n");
            sb.append("以下文档或代码片段可能包含表关系的业务语义信息，请在分析表关系时参考：\n\n");
            sb.append(contextText).append("\n\n");
        }

        // 已存在的关系上下文
        if (!existingRelations.isEmpty()) {
            sb.append("## 已发现的关系（请勿重复发现同一列对）\n\n");
            for (TableRelationship rel : existingRelations) {
                String source = resolveTableName(rel.getSourceTableId(), tables);
                String target = resolveTableName(rel.getTargetTableId(), tables);
                List<String> sc = RelationshipMetadata.parseColumns(objectMapper, rel.getSourceColumns());
                List<String> tc = RelationshipMetadata.parseColumns(objectMapper, rel.getTargetColumns());
                String cols = "(" + String.join(",", sc) + " → " + String.join(",", tc) + ")";
                sb.append("- ").append(source).append(" → ").append(target)
                        .append(" ").append(cols)
                        .append(" [").append(rel.getDiscoveryMethod().name()).append("]")
                        .append("\n");
            }
            sb.append("\n");
        }

        // 表结构信息
        sb.append("## 需要分析的表结构\n\n");
        // 优先用调用方传入的画像缓存（含样本值/唯一性），否则现场加载（兼容旧调用）
        Map<String, TableSchema> effectiveSchemaCache = schemaCache;
        if (effectiveSchemaCache == null) {
            effectiveSchemaCache = new HashMap<>();
            for (DomainTable dt : tables) {
                try {
                    TableSchema schema = dataSourceService.getTableSchema(
                            dt.getDatasourceId(), dt.getSchemaName(), dt.getTableName());
                    effectiveSchemaCache.put(dt.getId(), schema);
                } catch (Exception e) {
                    log.warn("Failed to get schema for table {}: {}", dt.getTableName(), e.getMessage());
                }
            }
        }

        for (DomainTable dt : tables) {
            sb.append("### 表: ").append(dt.getTableName()).append("\n");
            sb.append("- Schema: ").append(dt.getSchemaName() != null ? dt.getSchemaName() : "public").append("\n");

            TableSchema schema = effectiveSchemaCache.get(dt.getId());
            if (schema != null) {
                if (schema.getRemarks() != null && !schema.getRemarks().isEmpty()) {
                    sb.append("- 注释: ").append(schema.getRemarks()).append("\n");
                }
                if (schema.getPrimaryKey() != null && !schema.getPrimaryKey().isEmpty()) {
                    sb.append("- 主键: ").append(String.join(", ", schema.getPrimaryKey())).append("\n");
                }
                if (schema.getColumns() != null) {
                    sb.append("- 列:\n");
                    for (var col : schema.getColumns()) {
                        sb.append("  - ").append(col.getName())
                                .append(" (").append(col.getType() != null ? col.getType() : "unknown").append(")");
                        if (col.getComment() != null && !col.getComment().isEmpty()) {
                            sb.append(" -- ").append(col.getComment());
                        }
                        if (col.isNullable()) {
                            sb.append(" [nullable]");
                        }
                        if (Boolean.TRUE.equals(col.getIsUnique())) {
                            sb.append(" [唯一]");
                        }
                        if (col.getSampleValues() != null && !col.getSampleValues().isEmpty()) {
                            sb.append(" [样本: ").append(String.join(", ", col.getSampleValues())).append("]");
                        }
                        sb.append("\n");
                    }
                }
                if (schema.getForeignKeys() != null && !schema.getForeignKeys().isEmpty()) {
                    sb.append("- 外键:\n");
                    for (var fk : schema.getForeignKeys()) {
                        sb.append("  - ").append(fk.getColumn())
                                .append(" → ").append(fk.getTargetTable())
                                .append(".").append(fk.getTargetColumn()).append("\n");
                    }
                }
            }
            sb.append("\n");
        }

        // 任务要求
        sb.append("## 任务\n\n");
        sb.append("请分析以上表结构，发现表之间可能的关联关系。");
        sb.append("注意不要重复「已发现的关系」中列出的关系。");
        sb.append("对于每对表，考虑列名、数据类型、业务语义等因素。\n");

        return sb.toString();
    }

    /**
     * 从 LLM 响应文本中提取 JSON 数组
     */
    private String extractJsonArray(String content) {
        // 方法1：查找 ```json ... ``` 代码块
        int jsonStart = content.indexOf("```json");
        if (jsonStart >= 0) {
            int blockStart = content.indexOf("\n", jsonStart) + 1;
            int blockEnd = content.indexOf("```", blockStart);
            if (blockEnd > blockStart) {
                return content.substring(blockStart, blockEnd).trim();
            }
        }

        // 方法2：查找 ``` ... ``` 代码块
        int codeStart = content.indexOf("```");
        if (codeStart >= 0) {
            int blockStart = content.indexOf("\n", codeStart) + 1;
            int blockEnd = content.indexOf("```", blockStart);
            if (blockEnd > blockStart) {
                return content.substring(blockStart, blockEnd).trim();
            }
        }

        // 方法3：查找第一个 [ 和最后一个 ]
        int arrStart = content.indexOf("[");
        int arrEnd = content.lastIndexOf("]");
        if (arrStart >= 0 && arrEnd > arrStart) {
            return content.substring(arrStart, arrEnd + 1);
        }

        return null;
    }

    private double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * one 端连接列是否被列级画像确认非唯一（COUNT(DISTINCT) 判重复）。
     * 仅当确认重复（isUnique == FALSE）时返回 true；未知（null，未画像/画像失败）不拦截，避免误删合法关系。
     */
    private boolean isTargetColumnNonUnique(DomainTable target, String colName,
                                            Map<String, TableSchema> schemaCache) {
        if (schemaCache == null || target == null || colName == null) {
            return false;
        }
        TableSchema schema = schemaCache.get(target.getId());
        if (schema == null || schema.getColumns() == null) {
            return false;
        }
        for (TableSchema.ColumnSchema col : schema.getColumns()) {
            if (col.getName() != null && col.getName().equalsIgnoreCase(colName)) {
                return Boolean.FALSE.equals(col.getIsUnique());
            }
        }
        return false;
    }

    private String resolveTableName(String tableId, List<DomainTable> tables) {
        return tables.stream()
                .filter(t -> t.getId().equals(tableId))
                .map(DomainTable::getTableName)
                .findFirst()
                .orElse(tableId);
    }
}
