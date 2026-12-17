package com.ontomind.tablerelationship.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.service.DataSourceService;
import com.ontomind.tablerelationship.dto.DiscoveryProgress;
import com.ontomind.tablerelationship.model.DomainTable;
import com.ontomind.tablerelationship.model.DomainVersion;
import com.ontomind.tablerelationship.model.TableRelationship;
import com.ontomind.tablerelationship.model.enums.DiscoveryMethod;
import com.ontomind.tablerelationship.model.enums.VersionTriggerType;
import com.ontomind.tablerelationship.repository.DomainTableRepository;
import com.ontomind.tablerelationship.repository.DomainVersionRepository;
import com.ontomind.tablerelationship.repository.TableRelationshipRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 关系发现引擎 — 协调 FK 发现、列名匹配、未声明 FK 推断、桥接表检测、LLM 语义发现、样本值验证。
 *
 * 执行流程：
 * 1. FK 发现（confidence=1.0，多角色列对粒度）
 * 2. 列名匹配发现（confidence 0.7-0.85，主键门控）
 * 3. 列级画像采样（sampleValues + isUnique，后续步骤的数据基座）
 * 4. 未声明外键推断（命名约定 + 唯一性门控，confidence=0.75）
 * 5. 桥接表检测（合成多对多关系，confidence=0.8）
 * 6. LLM 语义发现（列对去重，提示词含样本/唯一性证据）
 * 7. 样本值 join 验证（把猜测变成验证，抬升置信度）
 * 8. 默认 join 角色选择（确定性兜底 + 可选 LLM）
 * 9. 合并去重持久化并创建版本快照
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DiscoveryEngine {

    private final DomainTableRepository domainTableRepository;
    private final TableRelationshipRepository relationshipRepository;
    private final DomainVersionRepository versionRepository;
    private final ForeignKeyDiscovery fkDiscovery;
    private final ColumnMatchDiscovery columnMatchDiscovery;
    private final LLMDiscoveryService llmDiscoveryService;
    private final YamlSpecService yamlSpecService;
    private final DataSourceService dataSourceService;
    private final ColumnProfileService columnProfileService;
    private final UndeclaredFkDiscovery undeclaredFkDiscovery;
    private final BridgeTableDiscovery bridgeTableDiscovery;
    private final JoinVerificationService joinVerificationService;
    private final DefaultJoinSelector defaultJoinSelector;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Self-proxy to ensure @Async and @Transactional are intercepted by Spring AOP */
    @Lazy
    @Autowired
    private DiscoveryEngine self;

    /** 进度缓存：taskId → DiscoveryProgress */
    private final ConcurrentHashMap<String, DiscoveryProgress> progressMap = new ConcurrentHashMap<>();

    /**
     * 触发异步发现
     *
     * @param domainId   领域 ID
     * @param providerId LLM 模型提供商 ID（null = 仅规则发现）
     * @param modelId    LLM 模型 ID（null = 仅规则发现）
     * @return 任务 ID（用于轮询进度）
     */
    public String triggerDiscovery(String domainId, String providerId, String modelId) {
        String taskId = UUID.randomUUID().toString().substring(0, 8);

        DiscoveryProgress progress = DiscoveryProgress.builder()
                .taskId(taskId)
                .status("PENDING")
                .progress("准备开始发现...")
                .build();
        progressMap.put(taskId, progress);

        // 触发异步执行（通过 self-proxy 确保 @Async 生效）
        self.executeDiscoveryAsync(taskId, domainId, providerId, modelId);

        return taskId;
    }

    /**
     * 获取发现任务进度
     */
    public DiscoveryProgress getProgress(String taskId) {
        return progressMap.getOrDefault(taskId,
                DiscoveryProgress.builder()
                        .taskId(taskId)
                        .status("NOT_FOUND")
                        .progress("任务不存在或已过期")
                        .build());
    }

    /**
     * 触发 SSE 流式发现
     */
    public void triggerDiscoveryStream(String domainId, String providerId, String modelId,
                                       String versionLabel, String contextText, String systemPrompt,
                                       SseEmitter emitter) {
        self.executeDiscoveryStreamAsync(domainId, providerId, modelId, versionLabel, contextText, systemPrompt, emitter);
    }

    /**
     * 异步执行 SSE 流式发现
     */
    @Async("discoveryExecutor")
    public void executeDiscoveryStreamAsync(String domainId, String providerId, String modelId,
                                            String versionLabel, String contextText, String systemPrompt,
                                            SseEmitter emitter) {
        try {
            List<DomainTable> tables = domainTableRepository.findByDomainId(domainId);
            if (tables.isEmpty()) {
                sendSse(emitter, "error", "领域中没有表，请先引入表");
                emitter.complete();
                return;
            }
            sendSse(emitter, "progress", String.format("已加载 %d 张表，开始关系发现流程", tables.size()));

            DiscoveryOutcome outcome = runDiscoveryPipeline(domainId, tables, providerId, modelId,
                    contextText, systemPrompt, emitter, msg -> sendSse(emitter, "progress", msg));
            Map<String, Object> summary = new LinkedHashMap<>(outcome.counts());
            String changeSummary = "自动发现 " + outcome.relationships().size() + " 个关系";
            DomainVersion version = yamlSpecService.createVersionSnapshot(domainId,
                    VersionTriggerType.AUTO_DISCOVER, changeSummary, null, versionLabel);
            String versionId = version.getId();

            self.saveDiscoveryResults(domainId, outcome.relationships(), versionId);
            yamlSpecService.refreshVersionSnapshot(versionId);

            summary.put("versionId", versionId);
            summary.put("versionLabel", version.getVersionLabel());

            sendSse(emitter, "done", objectMapper.writeValueAsString(summary));
            emitter.complete();
        } catch (Exception e) {
            log.error("SSE发现任务失败: domainId={}", domainId, e);
            sendSse(emitter, "error", e.getMessage());
            try {
                emitter.complete();
            } catch (IllegalStateException ignored) {
                // emitter 已关闭，忽略
            }
        }
    }

    /**
     * 异步执行发现流程
     */
    @Async("discoveryExecutor")
    public void executeDiscoveryAsync(String taskId, String domainId, String providerId, String modelId) {
        try {
            updateProgress(taskId, "RUNNING", "正在加载领域表列表...");

            List<DomainTable> tables = domainTableRepository.findByDomainId(domainId);
            if (tables.isEmpty()) {
                updateProgress(taskId, "FAILED", null);
                progressMap.get(taskId).setError("领域中没有表，请先引入表");
                return;
            }

            DiscoveryOutcome outcome = runDiscoveryPipeline(domainId, tables, providerId, modelId,
                    null, null, null, (String msg) -> updateProgress(taskId, "RUNNING", msg));

            updateProgress(taskId, "RUNNING", "正在保存发现结果...");
            DomainVersion version = yamlSpecService.createVersionSnapshot(domainId,
                    VersionTriggerType.AUTO_DISCOVER,
                    "自动发现 " + outcome.relationships().size() + " 个关系", null, null);
            String versionId = version.getId();

            self.saveDiscoveryResults(domainId, outcome.relationships(), versionId);
            yamlSpecService.refreshVersionSnapshot(versionId);

            updateProgress(taskId, "COMPLETED", "发现完成: " + outcome.relationships().size() + " 个关系");
            progressMap.get(taskId).setRelationships(outcome.relationships());
            log.info("发现任务 {} 完成: {} 个关系", taskId, outcome.relationships().size());
        } catch (Exception e) {
            log.error("发现任务 {} 失败", taskId, e);
            updateProgress(taskId, "FAILED", null);
            progressMap.get(taskId).setError(e.getMessage());
        }
    }

    // ==================== 核心发现管线（SSE 与轮询共用） ====================

    private DiscoveryOutcome runDiscoveryPipeline(String domainId, List<DomainTable> tables,
                                                  String providerId, String modelId,
                                                  String contextText, String systemPrompt,
                                                  SseEmitter emitter, ProgressSink sink) throws Exception {
        List<TableRelationship> allDiscovered = new ArrayList<>();
        Map<String, Object> counts = new LinkedHashMap<>();
        boolean hasLlm = providerId != null && modelId != null && !modelId.isBlank();
        // 8 个阶段（无 LLM 为 7）：FK / 列名匹配 / 画像 / 推断FK / 桥接 / LLM / 样本验证 / 默认join
        int totalSteps = hasLlm ? 8 : 7;
        int step = 0;

        // ===== Step 1: FK Discovery =====
        step++;
        sink.report(String.format("步骤 %d/%d: 正在进行外键发现...", step, totalSteps));
        int fkCount = 0;
        try {
            List<TableRelationship> fkRels = fkDiscovery.discover(domainId, tables);
            allDiscovered.addAll(fkRels);
            fkCount = fkRels.size();
            sink.report(String.format("外键发现完成: %d 个 FK 关系", fkCount));
        } catch (Exception e) {
            sink.report("外键发现异常: " + e.getMessage());
        }
        counts.put("fkCount", fkCount);

        // ===== Step 2: Column Match Discovery =====
        step++;
        sink.report(String.format("步骤 %d/%d: 正在进行列名匹配发现...", step, totalSteps));
        Set<String> existingPairs = new HashSet<>();
        for (TableRelationship rel : allDiscovered) {
            existingPairs.add(rel.getSourceTableId() + ":" + rel.getTargetTableId());
            existingPairs.add(rel.getTargetTableId() + ":" + rel.getSourceTableId());
        }
        int colCount = 0;
        try {
            List<TableRelationship> colRels = columnMatchDiscovery.discover(domainId, tables, existingPairs);
            allDiscovered.addAll(colRels);
            colCount = colRels.size();
            sink.report(String.format("列名匹配发现完成: %d 个列名匹配关系", colCount));
        } catch (Exception e) {
            sink.report("列名匹配发现异常: " + e.getMessage());
        }
        counts.put("colCount", colCount);

        // ===== Step 3: 列级画像采样 =====
        step++;
        sink.report(String.format("步骤 %d/%d: 正在采样列值画像（样本值 + 唯一性）...", step, totalSteps));
        Map<String, TableSchema> schemaCache = loadSchemas(tables);
        for (DomainTable dt : tables) {
            TableSchema s = schemaCache.get(dt.getId());
            if (s != null) {
                columnProfileService.profile(dt, s);
            }
        }

        // ===== Step 4: 未声明外键推断 =====
        step++;
        sink.report(String.format("步骤 %d/%d: 正在进行未声明外键推断...", step, totalSteps));
        int inferredCount = 0;
        try {
            List<TableRelationship> inferredRels = undeclaredFkDiscovery.discover(
                    domainId, tables, schemaCache, allDiscovered);
            allDiscovered.addAll(inferredRels);
            inferredCount = inferredRels.size();
            sink.report(String.format("未声明外键推断完成: %d 个关系", inferredCount));
        } catch (Exception e) {
            sink.report("未声明外键推断异常: " + e.getMessage());
        }
        counts.put("inferredFkCount", inferredCount);

        // ===== Step 5: 桥接表检测 =====
        step++;
        sink.report(String.format("步骤 %d/%d: 正在进行桥接表检测...", step, totalSteps));
        int bridgeCount = 0;
        try {
            // 桥接表检测只看 FK 角色（声明 FK + 推断 FK），避免列名匹配/LLM 结果干扰「纯 FK 桥接」判定
            List<TableRelationship> fkLikeRels = new ArrayList<>();
            for (TableRelationship r : allDiscovered) {
                if (r.getDiscoveryMethod() == DiscoveryMethod.FOREIGN_KEY
                        || r.getDiscoveryMethod() == DiscoveryMethod.INFERRED_FK) {
                    fkLikeRels.add(r);
                }
            }
            List<TableRelationship> bridgeRels = bridgeTableDiscovery.discover(
                    domainId, tables, schemaCache, fkLikeRels, allDiscovered);
            allDiscovered.addAll(bridgeRels);
            bridgeCount = bridgeRels.size();
            sink.report(String.format("桥接表检测完成: %d 个多对多关系", bridgeCount));
        } catch (Exception e) {
            sink.report("桥接表检测异常: " + e.getMessage());
        }
        counts.put("bridgeCount", bridgeCount);

        // ===== Step 6: LLM Semantic Discovery =====
        int llmCount = 0;
        if (hasLlm && tables.size() >= 2) {
            step++;
            sink.report(String.format("步骤 %d/%d: 正在进行 LLM 语义发现（可能需要 1-3 分钟）...", step, totalSteps));
            try {
                List<TableRelationship> llmRels = llmDiscoveryService.discover(
                        domainId, tables, allDiscovered, schemaCache, providerId, modelId,
                        contextText, systemPrompt, emitter);
                // LLM 结果按「列对」去重，保留多角色
                Set<String> existingColumnPairs = buildColumnPairSet(allDiscovered);
                List<TableRelationship> newLlmRels = new ArrayList<>();
                for (TableRelationship rel : llmRels) {
                    if (existingColumnPairs.add(RelationshipMetadata.columnPairKey(objectMapper, rel))) {
                        newLlmRels.add(rel);
                    }
                }
                allDiscovered.addAll(newLlmRels);
                llmCount = newLlmRels.size();
                sink.report(String.format("LLM 语义发现完成: %d 个候选, %d 个新关系", llmRels.size(), llmCount));
            } catch (Exception e) {
                sink.report("LLM 语义发现异常: " + e.getMessage());
            }
        }
        counts.put("llmCount", llmCount);

        // ===== Step 7: 样本值 join 验证 =====
        step++;
        sink.report(String.format("步骤 %d/%d: 正在进行样本值 join 验证...", step, totalSteps));
        int verifiedCount = joinVerificationService.verify(tables, schemaCache, allDiscovered);
        counts.put("verifiedCount", verifiedCount);
        sink.report(String.format("样本值验证完成: %d 条关系命中", verifiedCount));

        // ===== Step 8: 默认 join 角色选择 =====
        step++;
        sink.report(String.format("步骤 %d/%d: 正在进行默认 join 角色选择...", step, totalSteps));
        Map<String, DomainTable> tablesById = new HashMap<>();
        for (DomainTable dt : tables) {
            tablesById.put(dt.getId(), dt);
        }
        defaultJoinSelector.refineDefaultJoins(allDiscovered, providerId, modelId, tablesById);

        counts.put("totalCount", allDiscovered.size());
        return new DiscoveryOutcome(allDiscovered, counts);
    }

    private Map<String, TableSchema> loadSchemas(List<DomainTable> tables) {
        Map<String, TableSchema> cache = new HashMap<>();
        for (DomainTable dt : tables) {
            try {
                TableSchema schema = dataSourceService.getTableSchema(
                        dt.getDatasourceId(), dt.getSchemaName(), dt.getTableName());
                if (schema != null) {
                    cache.put(dt.getId(), schema);
                }
            } catch (Exception e) {
                log.warn("加载表结构失败 {}: {}", dt.getTableName(), e.getMessage());
            }
        }
        return cache;
    }

    private Set<String> buildColumnPairSet(List<TableRelationship> relationships) {
        Set<String> keys = new HashSet<>();
        for (TableRelationship r : relationships) {
            keys.add(RelationshipMetadata.columnPairKey(objectMapper, r));
        }
        return keys;
    }

    // ==================== 持久化 ====================

    /**
     * 持久化发现结果（覆盖现有规则发现的关系，保留手动创建的关系）
     */
    @Transactional
    public void saveDiscoveryResults(String domainId, List<TableRelationship> discovered, String versionId) {
        if (discovered.isEmpty()) return;

        // 获取现有关系
        List<TableRelationship> existingRels = relationshipRepository.findByDomainId(domainId);

        // 构建现有关系「列对」索引：同一表对的不同外键列是不同角色，按列对区分而非表对，
        // 避免 billing_address_id / shipping_address_id 这类多角色关系在重跑发现时被压成一条
        Map<String, TableRelationship> existingByColumnPair = new HashMap<>();
        for (TableRelationship rel : existingRels) {
            // 保护手动创建的关系不被覆盖
            if (rel.getDiscoveryMethod() == DiscoveryMethod.MANUAL) {
                continue;
            }
            existingByColumnPair.put(RelationshipMetadata.columnPairKey(objectMapper, rel), rel);
        }

        int newCount = 0;
        int updateCount = 0;

        for (TableRelationship newRel : discovered) {
            TableRelationship existing = existingByColumnPair.get(
                    RelationshipMetadata.columnPairKey(objectMapper, newRel));

            if (existing != null) {
                // 更新现有关系（保留更高的置信度）
                if (newRel.getConfidence() > existing.getConfidence()) {
                    existing.setConfidence(newRel.getConfidence());
                }
                // 保留更精确的方法
                if (discoveryMethodPriority(newRel.getDiscoveryMethod()) < discoveryMethodPriority(existing.getDiscoveryMethod())) {
                    existing.setDiscoveryMethod(newRel.getDiscoveryMethod());
                    existing.setDescription(newRel.getDescription());
                }
                // 更新列信息（如果新的更完整）
                if (newRel.getSourceColumns() != null && (existing.getSourceColumns() == null || existing.getSourceColumns().equals("[]"))) {
                    existing.setSourceColumns(newRel.getSourceColumns());
                }
                if (newRel.getTargetColumns() != null && (existing.getTargetColumns() == null || existing.getTargetColumns().equals("[]"))) {
                    existing.setTargetColumns(newRel.getTargetColumns());
                }
                // 同步默认 join 角色标记（多角色发现时可能变化）
                RelationshipMetadata.setDefaultJoin(objectMapper, existing,
                        RelationshipMetadata.isDefaultJoin(objectMapper, newRel));
                // 同步验证标记（样本值验证结果）
                if (RelationshipMetadata.isSampleVerified(objectMapper, newRel)) {
                    RelationshipMetadata.setSampleVerified(objectMapper, existing,
                            RelationshipMetadata.matchedSamples(objectMapper, newRel));
                }
                // Populate version_id
                existing.setVersionId(versionId);
                relationshipRepository.save(existing);
                updateCount++;
            } else {
                newRel.setVersionId(versionId);
                relationshipRepository.save(newRel);
                newCount++;
            }
        }

        log.info("发现结果已保存: {} 新增, {} 更新, versionId={}", newCount, updateCount, versionId);
    }

    private int discoveryMethodPriority(DiscoveryMethod method) {
        return switch (method) {
            case FOREIGN_KEY -> 1;   // 最高优先级：声明外键
            case INFERRED_FK -> 2;   // 推断外键（命名 + 唯一性门控）
            case BRIDGE -> 3;        // 桥接表合成的多对多
            case COLUMN_MATCH -> 4;
            case LLM_SEMANTIC -> 5;
            case MANUAL -> 0;        // 手动不参与优先级比较
        };
    }

    // ==================== 辅助 ====================

    private void sendSse(SseEmitter emitter, String event, String data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data));
        } catch (IOException | IllegalStateException e) {
            // 客户端已断开或 emitter 已关闭：静默忽略，不中断发现流程（结果仍会落库）。
            // 注意：emitter.send() 在 emitter 已 complete 时抛 IllegalStateException（非 IOException），
            // 若只 catch IOException 会穿透到外层把整条流水线打断。
            log.debug("SSE 发送失败(客户端已断开): event={}, error={}", event, e.getMessage());
        }
    }

    private void updateProgress(String taskId, String status, String progress) {
        DiscoveryProgress p = progressMap.get(taskId);
        if (p != null) {
            p.setStatus(status);
            p.setProgress(progress);
        }
    }

    @FunctionalInterface
    private interface ProgressSink {
        void report(String message);
    }

    private record DiscoveryOutcome(List<TableRelationship> relationships, Map<String, Object> counts) {}
}
