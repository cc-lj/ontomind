package com.ontomind.decision.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.decision.dto.DecisionRecordRequest;
import com.ontomind.decision.model.Decision;
import com.ontomind.decision.model.DecisionEntity;
import com.ontomind.decision.model.DecisionLink;
import com.ontomind.decision.repository.DecisionEntityRepository;
import com.ontomind.decision.repository.DecisionLinkRepository;
import com.ontomind.decision.repository.DecisionRepository;
import com.ontomind.connector.storage.MinioStorageStrategy;
import com.ontomind.connector.model.Folder;
import com.ontomind.connector.repository.FileUploadRepository;
import com.ontomind.connector.repository.FolderRepository;
import com.ontomind.connector.service.FileUploadService;
import com.ontomind.modelconfig.model.ModelConfig;
import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.repository.ModelConfigRepository;
import com.ontomind.modelconfig.repository.ModelProviderRepository;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.ReadWrite;
import org.apache.jena.rdf.model.*;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFFormat;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 决策审计服务 — 混合存储：PostgreSQL 存决策元数据，TDB2 命名图写 PROV-O 溯源三元组。
 * <p>
 * PROV-O 命名图约定（与 {@code ProvenanceService} 的 {@code :prov:rule:} 同源）：
 * {@code {instanceGraphUri}:prov:decision:{decisionId}}。
 * PROV-O 写入为 best-effort，失败仅告警，绝不阻塞决策上报主链路。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DecisionService {

    private static final String NS_PROV = "http://www.w3.org/ns/prov#";
    private static final String NS_OMD = "http://ontomind.ai/prov#";
    private static final String NS_DECISION = "http://ontomind.ai/decision/";
    private static final String GRAPH_SUFFIX = ":prov:decision:";

    /** 中文停用字：含这些单字的 n-gram 不参与相似度匹配（虚词/高频问词） */
    private static final Set<Character> STOP_CHARS = Set.of(
            '的', '了', '是', '有', '在', '和', '与', '及', '或', '我', '你', '他', '她', '它', '们', '这', '那',
            '给', '查', '多', '少', '台', '个', '年', '近', '最', '要', '会', '能', '可', '不', '没', '问', '请', '帮',
            '一', '下', '把', '被', '对', '向', '从', '到', '等', '就', '都', '也', '还', '再', '更', '很', '啊', '呢', '吗', '吧');

    /** 连续字母数字 token（如 110kva / doris） */
    private static final Pattern ALNUM_PATTERN = Pattern.compile("[a-z0-9]+");

    private final DecisionRepository decisionRepository;
    private final DecisionEntityRepository decisionEntityRepository;
    private final DecisionLinkRepository decisionLinkRepository;
    private final ObjectMapper objectMapper;
    private final ReasoningService reasoningService;
    private final MinioStorageStrategy minioStorageStrategy;
    private final PlatformTransactionManager transactionManager;
    private final FileUploadService fileUploadService;
    private final FileUploadRepository fileUploadRepository;
    private final FolderRepository folderRepository;
    private final ModelConfigRepository modelConfigRepository;
    private final ModelProviderRepository modelProviderRepository;

    /**
     * PROV-O 命名图写入专用线程池（best-effort）。
     * 背景：TDB2 只允许单写事务，实例化/SWRL 物化持有写锁期间，若在请求线程同步写 PROV-O
     * 会阻塞在 ds.begin(WRITE)；而 Spring 是在 afterCommit 回调执行完之后才归还 PG 连接
     * （连接释放发生在 cleanupAfterCompletion，晚于 triggerAfterCommit），导致 PG 连接被吊住、
     * 打满 Hikari 池（表现：登录/列表全部 500，日志反复 Connection is not available）。
     * 改为提交到后台线程池：请求线程立即提交事务归还连接，PROV-O 写不占用 PG 连接。
     */
    private static final java.util.concurrent.ExecutorService PROV_EXECUTOR =
            java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "decision-prov-async");
                t.setDaemon(true);
                return t;
            });

    /**
     * 记录一个决策：写 PostgreSQL 元数据 + 实体，best-effort 写 PROV-O 命名图。
     */
    @Transactional
    public Decision record(DecisionRecordRequest req) {
        Decision d = decisionRepository.save(Decision.builder()
                .tenantId(req.getTenantId())
                .instanceId(req.getInstanceId())
                .instanceGraphUri(req.getInstanceGraphUri())
                .type(req.getType())
                .scenario(toJson(req.getScenario()))
                .reasoning(toJson(req.getReasoning()))
                .outcome(toJson(req.getOutcome()))
                .confidence(req.getConfidence())
                .actorType(req.getActorType())
                .actorId(req.getActorId())
                .durationMs(req.getDurationMs())
                .taskId(truncate(req.getTaskId(), 255))
                .toolName(truncate(req.getToolName(), 255))
                .stepIndex(req.getStepIndex())
                .model(truncate(req.getModel(), 255))
                .provider(truncate(resolveProvider(req.getProvider(), req.getModel()), 255))
                .build());

        // 回填 PROV-O 命名图 URI（依赖生成后的 id）；未绑定实例库时无命名图，保持 null
        if (req.getInstanceGraphUri() != null && !req.getInstanceGraphUri().isBlank()) {
            d.setDecisionGraphUri(req.getInstanceGraphUri() + GRAPH_SUFFIX + d.getId());
        }
        d = decisionRepository.save(d);

        if (req.getEntities() != null) {
            for (var e : req.getEntities()) {
                decisionEntityRepository.save(DecisionEntity.builder()
                        .decisionId(d.getId())
                        .provEntityUri(e.getProvEntityUri())
                        .entityType(e.getEntityType())
                        .label(e.getLabel())
                        .iri(e.getIri())
                        .build());
            }
        }

        // PROV-O 命名图写入移出 PG 事务：TDB2 只允许单写事务，若实例化 loadToJena 等正持有写锁，
        // record 会阻塞在 ds.begin(WRITE)，期间 PG 连接被 @Transactional 吊住超过 30s，
        // 触发 Hikari 连接泄漏、打满连接池（表现为登录 500）。改为提交事务后异步写 PROV-O：
        // afterCommit 里同步写仍会阻塞在 TDB2 单写锁上（Spring 在 afterCommit 之后才归还 PG 连接），
        // 只有彻底异步化才能让请求线程立即还连接。
        final Decision saved = d;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    PROV_EXECUTOR.execute(() -> writeProvGraph(saved, req));
                }
            });
        } else {
            // 非事务上下文（直接调用）：退化为后台写入
            PROV_EXECUTOR.execute(() -> writeProvGraph(saved, req));
        }
        return d;
    }

    /** 分页列表（支持类型/实例库/actor/关键词/时间范围过滤） */
    public Page<Decision> list(String type, String instanceId, String actorId, String keyword,
                               LocalDateTime from, LocalDateTime to, Pageable pageable) {
        Specification<Decision> spec = (root, query, cb) -> {
            List<Predicate> preds = new ArrayList<>();
            if (type != null && !type.isBlank()) {
                preds.add(cb.equal(root.get("type"), type));
            } else {
                // 未指定类型时排除步骤决策（TOOL 仅在「任务流程」视图展示），避免淹没主列表
                preds.add(cb.notEqual(root.get("type"), Decision.TYPE_TOOL));
            }
            if (instanceId != null && !instanceId.isBlank()) preds.add(cb.equal(root.get("instanceId"), instanceId));
            if (actorId != null && !actorId.isBlank()) preds.add(cb.equal(root.get("actorId"), actorId));
            if (keyword != null && !keyword.isBlank()) {
                String kw = "%" + keyword + "%";
                preds.add(cb.or(
                        cb.like(root.get("scenario"), kw),
                        cb.like(root.get("reasoning"), kw),
                        cb.like(root.get("outcome"), kw)));
            }
            if (from != null) preds.add(cb.greaterThanOrEqualTo(root.get("createdAt"), from));
            if (to != null) preds.add(cb.lessThanOrEqualTo(root.get("createdAt"), to));
            return cb.and(preds.toArray(new Predicate[0]));
        };
        Page<Decision> page = decisionRepository.findAll(spec, pageable);
        fillStepCounts(page.getContent());
        return page;
    }

    /** 批量补充步骤数：同 taskId 下的步骤决策（tool_name 非空）数量 */
    private void fillStepCounts(List<Decision> decisions) {
        List<String> taskIds = decisions.stream()
                .map(Decision::getTaskId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<String, Long> counts = new HashMap<>();
        if (!taskIds.isEmpty()) {
            for (Object[] row : decisionRepository.countStepsByTaskIds(taskIds)) {
                counts.put((String) row[0], ((Number) row[1]).longValue());
            }
        }
        for (Decision d : decisions) {
            d.setStepCount(d.getTaskId() == null ? 0
                    : (int) counts.getOrDefault(d.getTaskId(), 0L).longValue());
        }
    }

    public Decision get(String id) {
        return decisionRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("决策不存在: " + id));
    }

    /** 详情：决策元数据 + 关联实体 */
    public Map<String, Object> getDetail(String id) {
        Decision d = get(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("decision", d);
        result.put("entities", decisionEntityRepository.findByDecisionId(id));
        return result;
    }

    /** 相似历史决策：同类型 + 同实例库；未绑定实例库时按问题文本关键词匹配 */
    public List<Decision> getSimilar(String id) {
        Decision d = get(id);
        if (d.getInstanceId() == null || d.getInstanceId().isBlank()) {
            return findSimilarByContent(d);
        }
        return decisionRepository.findTop10ByTypeAndInstanceIdAndIdNotOrderByCreatedAtDesc(
                d.getType(), d.getInstanceId(), id);
    }

    /**
     * 未绑定实例库的决策（如普通问答）没有「同实例库」这个强相似信号，
     * 若仍按「同类型 + 同实例库 + 最近 10 条」取，会把所有用户的最近问答都算作相似（查天气 vs 查变压器）。
     * 改为抽取当前决策的问题文本关键词，对同类型候选按关键词命中数排序取前 10。
     */
    private List<Decision> findSimilarByContent(Decision d) {
        Set<String> queryTerms = tokenize(extractQuestionText(d.getScenario()));
        if (queryTerms.isEmpty()) {
            return List.of();
        }
        // 候选池限最近 500 条同类型，避免对审计大表全量扫描（「相似」本身偏重近期）。
        List<Decision> candidates = decisionRepository.findTop500ByTypeAndIdNotOrderByCreatedAtDesc(
                d.getType(), d.getId());
        List<Map.Entry<Decision, Integer>> scored = new ArrayList<>();
        for (Decision c : candidates) {
            int hit = overlap(queryTerms, tokenize(extractQuestionText(c.getScenario())));
            if (hit > 0) {
                scored.add(Map.entry(c, hit));
            }
        }
        scored.sort((a, b) -> {
            int cmp = Integer.compare(b.getValue(), a.getValue());
            if (cmp != 0) return cmp;
            return Comparator.comparing(Decision::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                    .compare(a.getKey(), b.getKey());
        });
        List<Decision> result = new ArrayList<>();
        for (int i = 0; i < Math.min(10, scored.size()); i++) {
            result.add(scored.get(i).getKey());
        }
        return result;
    }

    /** 从 scenario JSON 中抽取问题/指令文本（与前端 extractQuestion 的键对齐） */
    private String extractQuestionText(String scenarioJson) {
        if (scenarioJson == null || scenarioJson.isBlank()) return "";
        try {
            Object parsed = objectMapper.readValue(scenarioJson, Object.class);
            if (parsed instanceof Map<?, ?> m) {
                for (String key : List.of("question", "updateInstruction", "instruction", "message", "input")) {
                    Object v = m.get(key);
                    if (v instanceof String s && !s.isBlank()) return s;
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 场景（如纯文本），整体作为文本参与匹配
        }
        return scenarioJson;
    }

    /** 轻量分词：抽取连续字母数字 token + CJK 2/3-gram，过滤含停用字的项 */
    private Set<String> tokenize(String text) {
        Set<String> terms = new LinkedHashSet<>();
        if (text == null || text.isBlank()) return terms;
        String lower = text.toLowerCase();
        Matcher m = ALNUM_PATTERN.matcher(lower);
        while (m.find()) {
            String t = m.group();
            if (t.length() >= 2 && !t.chars().allMatch(Character::isDigit)) {
                terms.add(t);
            }
        }
        for (int len : new int[]{2, 3}) {
            for (int i = 0; i + len <= text.length(); i++) {
                String gram = text.substring(i, i + len);
                if (isHan(gram) && !containsStop(gram)) {
                    terms.add(gram);
                }
            }
        }
        return terms;
    }

    private boolean isHan(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.UnicodeScript.of(s.charAt(i)) != Character.UnicodeScript.HAN) return false;
        }
        return true;
    }

    private boolean containsStop(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (STOP_CHARS.contains(s.charAt(i))) return true;
        }
        return false;
    }

    private int overlap(Set<String> a, Set<String> b) {
        int count = 0;
        for (String t : a) {
            if (b.contains(t)) count++;
        }
        return count;
    }

    // ============================================================
    //  任务流程跟踪
    // ============================================================

    /** 任务流程列表：一次智能体运行 = 一个任务，按开始时间倒序 */
    public List<Map<String, Object>> listTasks(String instanceId, String actorId) {
        List<Object[]> rows = decisionRepository.listTaskSummaries(
                instanceId == null || instanceId.isBlank() ? null : instanceId,
                actorId == null || actorId.isBlank() ? null : actorId);
        List<Map<String, Object>> tasks = new ArrayList<>(rows.size());
        for (Object[] r : rows) {
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("taskId", r[0]);
            task.put("rootDecisionId", r[1]);
            task.put("type", r[2]);
            task.put("instanceId", r[3]);
            task.put("actorId", r[4]);
            task.put("scenario", r[5] == null ? null : safeParse(r[5].toString()));
            task.put("startedAt", toIso(r[6]));
            task.put("endedAt", toIso(r[7]));
            task.put("stepCount", r[8]);
            task.put("model", r[9]);
            task.put("provider", r[10]);
            tasks.add(task);
        }
        return tasks;
    }

    /** 任务流程详情：根决策 + 按执行顺序排列的步骤决策 */
    public Map<String, Object> getTaskFlow(String taskId) {
        List<Decision> all = decisionRepository.findByTaskIdOrderByCreatedAtAsc(taskId);
        // 根决策：toolName 为空者；步骤决策：toolName 非空
        Decision root = all.stream()
                .filter(d -> d.getToolName() == null || d.getToolName().isBlank())
                .findFirst()
                .orElse(null);
        // 步骤决策按 stepIndex 升序还原执行顺序（并发上报时 created_at 不可靠）；
        // stepIndex 缺失的旧数据回退 created_at，保证不丢失历史步骤的相对顺序。
        List<Decision> steps = all.stream()
                .filter(d -> d.getToolName() != null && !d.getToolName().isBlank())
                .sorted(Comparator
                        .comparing(Decision::getStepIndex, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Decision::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", taskId);
        result.put("root", root);
        result.put("steps", steps);
        return result;
    }

    /** 安全解析 JSON 字符串为 Map（解析失败回退原始字符串） */
    private Object safeParse(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            return json;
        }
    }

    /** 原生查询返回的 SQL 时间戳 → ISO 字符串（前端 dayjs 直接解析） */
    private String toIso(Object ts) {
        if (ts == null) return null;
        if (ts instanceof java.sql.Timestamp t) return t.toLocalDateTime().toString();
        return ts.toString();
    }

    /** 读取 PROV-O 命名图，转为 G6 可渲染的 nodes/edges */
    public Map<String, Object> getProvenance(String id) {
        Decision d = get(id);
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        try {
            Dataset ds = reasoningService.getDataset(d.getTenantId());
            if (ds != null && d.getDecisionGraphUri() != null) {
                ds.begin(ReadWrite.READ);
                try {
                    if (ds.containsNamedModel(d.getDecisionGraphUri())) {
                        buildGraph(ds.getNamedModel(d.getDecisionGraphUri()), nodes, edges);
                    }
                } finally {
                    ds.end();
                }
            }
        } catch (Exception e) {
            log.warn("[Decision] PROV-O 读取失败: {}", e.getMessage());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("decisionId", id);
        result.put("graphUri", d.getDecisionGraphUri());
        result.put("nodes", nodes);
        result.put("edges", edges);
        return result;
    }

    // ============================================================
    //  删除 / 归档
    // ============================================================

    /** 批量删除决策：删关联实体 + 链接 + 决策本体，事务提交后再 best-effort 清理 TDB2 PROV-O 命名图 */
    @Transactional
    public int delete(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        List<Decision> decisions = decisionRepository.findAllById(ids);
        decisionEntityRepository.deleteByDecisionIdIn(ids);
        decisionLinkRepository.deleteBySourceDecisionIdIn(ids);
        decisionLinkRepository.deleteByTargetDecisionIdIn(ids);
        decisionRepository.deleteAllById(ids);

        // PROV-O 命名图须在 JDBC 事务提交成功后再删：若事务回滚，PG 记录已恢复而命名图被删则不一致。
        List<Decision> provDecisions = decisions.stream()
                .filter(d -> d.getDecisionGraphUri() != null && !d.getDecisionGraphUri().isBlank())
                .toList();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    PROV_EXECUTOR.execute(() -> {
                        for (Decision d : provDecisions) {
                            removeProvGraph(d.getTenantId(), d.getDecisionGraphUri());
                        }
                    });
                }
            });
        } else {
            // 非事务上下文（直接调用）：退化为后台删除
            PROV_EXECUTOR.execute(() -> {
                for (Decision d : provDecisions) {
                    removeProvGraph(d.getTenantId(), d.getDecisionGraphUri());
                }
            });
        }
        return decisions.size();
    }

    /**
     * 归档早于 cutoff 的决策到 MinIO（冷存储），上传成功后才删 PG/TDB2 热数据。
     * 供定时任务按保留期调用。
     */
    public int archiveExpired(LocalDateTime cutoff, int batchSize) {
        return archiveLoop(pageable -> decisionRepository.findByCreatedAtBefore(cutoff, pageable), batchSize);
    }

    /**
     * 归档全部决策（无视保留期），供手工「立即归档」把热存储整体转存到冷存储。
     */
    public int archiveAll(int batchSize) {
        return archiveLoop(pageable -> decisionRepository.findAll(pageable).getContent(), batchSize);
    }

    /**
     * 归档循环骨架：分批取数 → 逐条先上传 MinIO、成功后单条独立事务删除热数据。
     * 幂等：MinIO 不可用或单条失败则保留热数据待下轮重试，绝不丢数据。
     * <p>
     * 注意：不在方法级加 {@link Transactional}——上传 MinIO 走网络、单轮可能耗时数分钟，
     * 长事务会长期占用连接；且 Postgres 事务一旦有语句失败即进入 aborted 状态，
     * 逐条吞异常后继续发 SQL 会全部静默失败。改为「单条删除独立提交」：
     * 每条归档的 PG 删除用 {@link TransactionTemplate} 包裹，失败只影响该条。
     */
    private int archiveLoop(Function<Pageable, List<Decision>> fetcher, int batchSize) {
        if (!minioStorageStrategy.isAvailable()) {
            log.warn("[Decision] MinIO 不可用，跳过本轮归档");
            return 0;
        }
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        int archived = 0;
        Pageable pageable = PageRequest.of(0, batchSize, Sort.by("createdAt").ascending());
        // 单轮执行预算：上限 30 分钟，避免海量积压时长时间占用 @Scheduled 单线程调度器，
        // 剩余数据留待下一轮 cron 继续处理。
        final long deadline = System.currentTimeMillis() + 30L * 60 * 1000;
        while (true) {
            if (System.currentTimeMillis() > deadline) {
                log.warn("[Decision] 归档达单轮时长上限(30min)，本轮暂停，剩余待下轮继续");
                break;
            }
            List<Decision> batch = fetcher.apply(pageable);
            if (batch.isEmpty()) {
                break;
            }
            boolean anyArchived = false;
            for (Decision d : batch) {
                try {
                    // 先归档到 MinIO（无事务，成功后才进入删除）
                    archiveOne(d);
                    // 单条独立事务删除热数据：4 个 delete 原子提交，失败只回滚本条
                    tx.executeWithoutResult(status -> deleteDecisionRows(d.getId()));
                    PROV_EXECUTOR.execute(() -> removeProvGraph(d.getTenantId(), d.getDecisionGraphUri()));
                    archived++;
                    anyArchived = true;
                } catch (Exception e) {
                    log.warn("[Decision] 归档失败，保留热数据待下轮重试: {} - {}", d.getId(), e.getMessage());
                }
            }
            if (!anyArchived) {
                break; // 整批失败（MinIO 异常），避免死循环
            }
        }
        return archived;
    }

    private void deleteDecisionRows(String id) {
        decisionEntityRepository.deleteByDecisionIdIn(List.of(id));
        decisionLinkRepository.deleteBySourceDecisionIdIn(List.of(id));
        decisionLinkRepository.deleteByTargetDecisionIdIn(List.of(id));
        decisionRepository.deleteById(id);
    }

    /** 序列化决策（元数据 + 实体 + 链接 + PROV-O TTL）并上传 MinIO */
    private void archiveOne(Decision d) throws Exception {
        Map<String, Object> archive = new LinkedHashMap<>();
        archive.put("archiveVersion", 1);
        archive.put("decision", d);
        archive.put("entities", decisionEntityRepository.findByDecisionId(d.getId()));
        List<DecisionLink> links = new ArrayList<>();
        links.addAll(decisionLinkRepository.findBySourceDecisionIdIn(List.of(d.getId())));
        links.addAll(decisionLinkRepository.findByTargetDecisionIdIn(List.of(d.getId())));
        archive.put("links", links);
        archive.put("provGraphTtl", readProvGraphTtl(d.getTenantId(), d.getDecisionGraphUri()));
        archive.put("archivedAt", LocalDateTime.now().toString());

        byte[] bytes = objectMapper.writeValueAsBytes(archive);
        String key = buildArchiveKey(d);
        try (ByteArrayInputStream in = new ByteArrayInputStream(bytes)) {
            minioStorageStrategy.uploadFromStream(key, in, bytes.length, "application/json");
        }
        registerArchivedFile(key, bytes.length);
        log.info("[Decision] 归档到 MinIO: {} ({} bytes)", key, bytes.length);
    }

    private String buildArchiveKey(Decision d) {
        LocalDateTime t = d.getCreatedAt() != null ? d.getCreatedAt() : LocalDateTime.now();
        return String.format("decision-archive/%04d/%02d/%s.json", t.getYear(), t.getMonthValue(), d.getId());
    }

    /** 归档对象前缀（冷存储根目录） */
    private static final String ARCHIVE_PREFIX = "decision-archive/";

    /** 归档对象在「非结构化数据管理」中挂载的虚拟文件夹路径 */
    private static final String ARCHIVE_FOLDER_PATH = "/决策归档";

    /**
     * 列出 MinIO 冷存储中的归档决策对象（供「非结构化数据管理」直接浏览，免登录 MinIO 控制台）。
     * 返回的对象按键逆序（新的年份/月份在前）。
     */
    public List<Map<String, Object>> listArchivedDecisions() {
        try {
            List<Map<String, Object>> items = minioStorageStrategy.listObjects(ARCHIVE_PREFIX);
            items.sort(Comparator.comparing(m -> String.valueOf(m.get("key")), Comparator.reverseOrder()));
            return items;
        } catch (com.ontomind.connector.storage.StorageException e) {
            throw new com.ontomind.common.exception.BusinessException("读取归档决策列表失败: " + e.getMessage());
        }
    }

    /**
     * 读取归档决策 JSON 字节（供前端下载）。
     * 仅允许读取 {@code decision-archive/} 前缀下的对象，防止路径穿越访问桶内其他对象。
     */
    public byte[] readArchivedDecision(String key) {
        if (key == null || key.isBlank() || !key.startsWith(ARCHIVE_PREFIX)
                || key.contains("..")) {
            throw new com.ontomind.common.exception.BusinessException("非法的归档对象键");
        }
        try (InputStream in = minioStorageStrategy.getFileInputStream(key)) {
            return in.readAllBytes();
        } catch (com.ontomind.connector.storage.StorageException e) {
            throw new com.ontomind.common.exception.NotFoundException("归档对象不存在或读取失败: " + key);
        } catch (Exception e) {
            throw new com.ontomind.common.exception.BusinessException("读取归档对象失败: " + e.getMessage());
        }
    }

    /**
     * 手工触发一次归档：先把 MinIO 中已有的归档对象登记进「非结构化数据管理」，
     * 再把热存储中的全部决策（含最新）转存到冷存储。
     * <p>
     * 注意：手工「立即归档」不受「自动归档」开关（{@code decision.audit.archive-enabled}）约束——
     * 该开关仅控制定时任务；用户主动点击归档应始终把现有决策整体转存。
     *
     * @return 本轮实际归档的决策条数
     */
    public int triggerArchive() {
        ensureArchiveFolder();
        ensureArchivedFilesRegistered();
        int archived = archiveAll(500);
        log.info("[Decision] 手工归档完成：归档 {} 条", archived);
        return archived;
    }

    /**
     * 确保「决策归档」虚拟文件夹存在于「非结构化数据管理」根目录（幂等）。
     * 即使当前没有任何归档对象，目录也要默认出现，便于用户理解归档入口。
     */
    public void ensureArchiveFolder() {
        if (folderRepository.existsByPath(ARCHIVE_FOLDER_PATH)) {
            return;
        }
        folderRepository.save(Folder.builder()
                .name("决策归档")
                .path(ARCHIVE_FOLDER_PATH)
                .tenantId("default")
                .parentPath(null)
                .storageType(Folder.StorageType.MINIO)
                .build());
        log.info("[Decision] 自动创建归档目录: {}", ARCHIVE_FOLDER_PATH);
    }

    /**
     * 扫描 MinIO 冷存储，把尚未登记为文件记录的归档对象补登记到「非结构化数据管理」
     * （tenantId = /决策归档）。幂等：已登记的存储路径跳过。用于首次上线时把历史归档对象纳入目录。
     */
    private void ensureArchivedFilesRegistered() {
        try {
            List<Map<String, Object>> items = minioStorageStrategy.listObjects(ARCHIVE_PREFIX);
            int registered = 0;
            for (Map<String, Object> item : items) {
                String key = String.valueOf(item.get("key"));
                long size = item.get("size") instanceof Number n ? n.longValue() : 0L;
                if (fileUploadRepository.existsByStoragePath(key)) {
                    continue;
                }
                registerArchivedFile(key, size);
                registered++;
            }
            if (registered > 0) {
                log.info("[Decision] 已把 {} 个历史归档对象登记到「非结构化数据管理」", registered);
            }
        } catch (com.ontomind.connector.storage.StorageException e) {
            log.warn("[Decision] 同步历史归档对象登记失败: {}", e.getMessage());
        }
    }

    /** 登记单个归档对象为文件记录（tenantId = /决策归档），使其出现在归档目录中 */
    private void registerArchivedFile(String key, long size) {
        // 幂等：同一存储路径只登记一次，避免重复归档（如热数据删除失败后下轮重试）产生重复记录
        if (fileUploadRepository.existsByStoragePath(key)) {
            return;
        }
        String filename = key.substring(key.lastIndexOf('/') + 1);
        try {
            fileUploadService.registerFile(filename, "JSON", size, "MINIO", key, ARCHIVE_FOLDER_PATH);
        } catch (Exception e) {
            log.warn("[Decision] 归档对象登记失败，跳过: {} - {}", key, e.getMessage());
        }
    }

    /** 读取 PROV-O 命名图为 TTL 字符串（无图或失败返回 null） */
    private String readProvGraphTtl(String tenantId, String graphUri) {
        if (graphUri == null || graphUri.isBlank()) return null;
        try {
            Dataset ds = reasoningService.getDataset(tenantId);
            if (ds == null) return null;
            StringWriter sw = new StringWriter();
            ds.begin(ReadWrite.READ);
            try {
                if (ds.containsNamedModel(graphUri)) {
                    RDFDataMgr.write(sw, ds.getNamedModel(graphUri), RDFFormat.TURTLE);
                }
            } finally {
                ds.end();
            }
            return sw.toString();
        } catch (Exception e) {
            log.warn("[Decision] PROV-O 读取失败: {}", e.getMessage());
            return null;
        }
    }

    /** best-effort 删除 TDB2 PROV-O 命名图 */
    private void removeProvGraph(String tenantId, String graphUri) {
        if (graphUri == null || graphUri.isBlank()) return;
        try {
            reasoningService.inWrite(tenantId, ds -> {
                if (ds.containsNamedModel(graphUri)) {
                    ds.removeNamedModel(graphUri);
                    log.info("[Decision] PROV-O 命名图已删除: {}", graphUri);
                }
                return null;
            });
        } catch (Exception e) {
            log.warn("[Decision] PROV-O 命名图删除失败（PG 记录不受影响）: {}", e.getMessage());
        }
    }

    // ============================================================
    //  PROV-O 写入
    // ============================================================

    private void writeProvGraph(Decision d, DecisionRecordRequest req) {
        if (d.getInstanceGraphUri() == null || d.getInstanceGraphUri().isBlank()) return;
        try {
            String decisionIri = NS_DECISION + d.getId();
            Model m = ModelFactory.createDefaultModel();
            m.setNsPrefix("prov", NS_PROV);
            m.setNsPrefix("omd", NS_OMD);

            Resource dec = m.createResource(decisionIri);
            dec.addProperty(RDF.type, m.createResource(NS_PROV + "Entity"));
            dec.addProperty(RDF.type, m.createResource(NS_OMD + "Decision"));
            addLiteral(dec, m, RDFS.label.getURI(), "决策·" + typeLabel(d.getType()));
            addLiteral(dec, m, NS_OMD + "scenario", toJson(req.getScenario()));
            addLiteral(dec, m, NS_OMD + "reasoning", toJson(req.getReasoning()));
            addLiteral(dec, m, NS_OMD + "outcome", toJson(req.getOutcome()));
            addLiteral(dec, m, NS_OMD + "decisionType", d.getType());
            addLiteral(dec, m, NS_OMD + "model", d.getModel());
            addLiteral(dec, m, NS_OMD + "provider", d.getProvider());
            if (d.getConfidence() != null) {
                dec.addLiteral(m.createProperty(NS_OMD + "confidence"), d.getConfidence());
            }
            if (d.getCreatedAt() != null) {
                addLiteral(dec, m, NS_PROV + "generatedAtTime", d.getCreatedAt().toString());
            }

            // Activity
            Resource activity = m.createResource(NS_DECISION + d.getId() + "/activity");
            activity.addProperty(RDF.type, m.createResource(NS_PROV + "Activity"));
            addLiteral(activity, m, RDFS.label.getURI(), activityLabel(d.getType()));
            addLiteral(activity, m, NS_OMD + "decisionType", d.getType());
            dec.addProperty(m.createProperty(NS_PROV + "wasGeneratedBy"), activity);

            // Agent
            if (d.getActorType() != null || d.getActorId() != null) {
                Resource agent = m.createResource(NS_DECISION + d.getId() + "/agent");
                agent.addProperty(RDF.type, m.createResource(NS_PROV + "Agent"));
                addLiteral(agent, m, RDFS.label.getURI(), "执行者·" + agentName(d.getActorId(), d.getActorType()));
                addLiteral(agent, m, NS_OMD + "actorType", d.getActorType());
                addLiteral(agent, m, NS_OMD + "actorId", d.getActorId());
                dec.addProperty(m.createProperty(NS_PROV + "wasAttributedTo"), agent);
            }

            // Entities（决策访问/派生的知识实体个体）
            if (req.getEntities() != null) {
                for (var e : req.getEntities()) {
                    if (e.getProvEntityUri() == null || e.getProvEntityUri().isBlank()) continue;
                    Resource ent = m.createResource(e.getProvEntityUri());
                    ent.addProperty(RDF.type, m.createResource(NS_PROV + "Entity"));
                    addLiteral(ent, m, RDFS.label.getURI(), e.getLabel());
                    dec.addProperty(m.createProperty(NS_PROV + "wasDerivedFrom"), ent);
                }
            }

            // Relationships（个体间对象属性边）：A --谓词--> B，还原本次查询实际访问的关系
            if (req.getRelationships() != null) {
                for (var rel : req.getRelationships()) {
                    if (rel.getSourceIri() == null || rel.getSourceIri().isBlank()) continue;
                    if (rel.getTargetIri() == null || rel.getTargetIri().isBlank()) continue;
                    Resource src = m.createResource(rel.getSourceIri());
                    src.addProperty(RDF.type, m.createResource(NS_PROV + "Entity"));
                    addLiteral(src, m, RDFS.label.getURI(), rel.getSourceLabel());
                    Resource tgt = m.createResource(rel.getTargetIri());
                    tgt.addProperty(RDF.type, m.createResource(NS_PROV + "Entity"));
                    addLiteral(tgt, m, RDFS.label.getURI(), rel.getTargetLabel());
                    if (rel.getPredicate() != null && !rel.getPredicate().isBlank()) {
                        src.addProperty(m.createProperty(rel.getPredicate()), tgt);
                    }
                    dec.addProperty(m.createProperty(NS_PROV + "wasDerivedFrom"), src);
                    dec.addProperty(m.createProperty(NS_PROV + "wasDerivedFrom"), tgt);
                }
            }

            // Rules（本次操作执行的 SWRL 规则）
            if (req.getRules() != null) {
                int idx = 0;
                for (var rule : req.getRules()) {
                    if (rule == null) continue;
                    Resource r = m.createResource(ruleIri(d, rule, idx++));
                    r.addProperty(RDF.type, m.createResource(NS_PROV + "Entity"));
                    r.addProperty(RDF.type, m.createResource(NS_OMD + "Rule"));
                    addLiteral(r, m, RDFS.label.getURI(), rule.getName());
                    addLiteral(r, m, NS_OMD + "ruleDescription", rule.getDescription());
                    dec.addProperty(m.createProperty(NS_PROV + "wasDerivedFrom"), r);
                }
            }

            reasoningService.inWrite(d.getTenantId(), ds -> {
                ds.replaceNamedModel(d.getDecisionGraphUri(), m);
                log.info("[Decision] PROV-O 写入: {} 三元组 → {}", m.size(), d.getDecisionGraphUri());
                return null;
            });
        } catch (Exception e) {
            log.warn("[Decision] PROV-O 写入失败（PG 记录不受影响）: {}", e.getMessage());
        }
    }

    // ============================================================
    //  内部辅助
    // ============================================================

    private void buildGraph(Model m, List<Map<String, Object>> nodes, List<Map<String, Object>> edges) {
        Map<String, Map<String, Object>> nodeMap = new LinkedHashMap<>();
        for (Statement stmt : m.listStatements().toList()) {
            Resource s = stmt.getSubject();
            RDFNode o = stmt.getObject();
            addNode(s, m, nodeMap);
            // 跳过 rdf:type 三元组：它们仅用于节点分类，不应渲染成「type」边与类节点（避免图噪声）
            if (RDF.type.getURI().equals(stmt.getPredicate().getURI())) {
                continue;
            }
            if (o.isResource() && o.asResource().isURIResource() && s.isURIResource()) {
                addNode(o.asResource(), m, nodeMap);
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("source", s.getURI());
                edge.put("target", o.asResource().getURI());
                edge.put("label", localName(stmt.getPredicate().getURI()));
                edges.add(edge);
            }
        }
        nodes.addAll(nodeMap.values());
    }

    private void addNode(Resource r, Model m, Map<String, Map<String, Object>> nodeMap) {
        String id = r.isURIResource() ? r.getURI() : r.getId().getLabelString();
        if (id == null || nodeMap.containsKey(id)) return;
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", id);
        String type = nodeType(r, m);
        node.put("type", type);
        String label = null;
        if (r.isURIResource() && m.contains(r, RDFS.label)) {
            label = m.getProperty(r, RDFS.label).getString();
        }
        if (label == null || label.isBlank()) {
            label = r.isURIResource() ? localName(r.getURI()) : id;
        }
        // 兜底：旧数据 / 无 rdfs:label 时，用中文类型名替代英文 localName（activity/agent/entity 等）
        if (label == null || label.isBlank() || isTypeLocalName(label, type)) {
            label = typeFallbackLabel(type);
        }
        node.put("label", label);
        nodeMap.put(id, node);
    }

    private String nodeType(Resource r, Model m) {
        if (m.contains(r, RDF.type, m.createResource(NS_OMD + "Decision"))) return "Decision";
        if (m.contains(r, RDF.type, m.createResource(NS_OMD + "Rule"))) return "Rule";
        if (m.contains(r, RDF.type, m.createResource(NS_PROV + "Activity"))) return "Activity";
        if (m.contains(r, RDF.type, m.createResource(NS_PROV + "Agent"))) return "Agent";
        if (m.contains(r, RDF.type, m.createResource(NS_PROV + "Entity"))) return "Entity";
        return "Node";
    }

    /** label 是否仍是英文 localName（如 activity/agent/entity/decision），需要替换为中文 */
    private boolean isTypeLocalName(String label, String type) {
        if (label == null) return true;
        String lower = label.toLowerCase();
        return switch (type) {
            case "Activity" -> lower.equals("activity");
            case "Agent" -> lower.equals("agent");
            case "Decision" -> lower.equals("decision");
            case "Entity" -> lower.equals("entity");
            case "Rule" -> lower.equals("rule");
            default -> lower.equals("node");
        };
    }

    /** 按节点类型返回中文兜底 label */
    private String typeFallbackLabel(String type) {
        return switch (type) {
            case "Activity" -> "活动";
            case "Agent" -> "执行者";
            case "Decision" -> "决策";
            case "Entity" -> "实体";
            case "Rule" -> "规则";
            default -> "节点";
        };
    }

    private String typeLabel(String type) {
        if (type == null) return "未知";
        return switch (type) {
            case "QUERY" -> "查询";
            case "INSERT" -> "新增";
            case "UPDATE" -> "修正";
            case "DELETE" -> "删除";
            case "INFER" -> "推理";
            case "ACTION" -> "执行";
            case "TOOL" -> "工具调用";
            default -> type;
        };
    }

    private String activityLabel(String type) {
        return switch (type == null ? "" : type) {
            case "QUERY" -> "查询活动";
            case "INSERT" -> "新增活动";
            case "UPDATE" -> "修正活动";
            case "DELETE" -> "删除活动";
            case "INFER" -> "规则推理活动";
            case "ACTION" -> "技能执行活动";
            case "TOOL" -> "工具调用活动";
            default -> "活动";
        };
    }

    private String agentName(String actorId, String actorType) {
        if (actorId != null && !actorId.isBlank()) return actorId;
        if (actorType != null && !actorType.isBlank()) return actorType;
        return "agent";
    }

    private String ruleIri(Decision d, DecisionRecordRequest.RuleItem rule, int idx) {
        if (rule.getIri() != null && !rule.getIri().isBlank()) return rule.getIri();
        return NS_DECISION + d.getId() + "/rule/" + idx;
    }

    private String localName(String uri) {
        if (uri == null) return "";
        int idx = Math.max(uri.lastIndexOf('#'), uri.lastIndexOf('/'));
        return idx >= 0 ? uri.substring(idx + 1) : uri;
    }

    private void addLiteral(Resource r, Model m, String propertyUri, String value) {
        if (value == null || value.isBlank()) return;
        r.addLiteral(m.createProperty(propertyUri), value);
    }

    private String toJson(Object o) {
        if (o == null) return null;
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return String.valueOf(o);
        }
    }

    /** 截断到目标列长度，防 PG varchar 超长写库被拒（超长值静默截断，保决策上报主链路不阻断）。 */
    private String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * 解析大模型供应商：优先用 Agent 显式上报的 provider，否则按 model（modelId）回查
     * ModelConfig → ModelProvider，取供应商名称（名称缺失回退 type）。
     * 回查为 best-effort，失败或查不到返回 null，绝不阻塞决策上报主链路。
     */
    private String resolveProvider(String reqProvider, String model) {
        if (reqProvider != null && !reqProvider.isBlank()) {
            return reqProvider;
        }
        if (model == null || model.isBlank()) {
            return null;
        }
        try {
            List<ModelConfig> configs = modelConfigRepository.findByModelIdOrderByCreatedAtAsc(model);
            if (configs.isEmpty()) {
                return null;
            }
            // modelId 可能被多个供应商复用：优先 ACTIVE 供应商，其次最早创建的那条
            ModelConfig chosen = configs.stream()
                    .filter(c -> modelProviderRepository.findById(c.getProviderId())
                            .map(p -> p.getStatus() == ModelProvider.ProviderStatus.ACTIVE)
                            .orElse(false))
                    .findFirst()
                    .orElse(configs.get(0));
            return modelProviderRepository.findById(chosen.getProviderId())
                    .map(p -> (p.getName() != null && !p.getName().isBlank())
                            ? p.getName()
                            : String.valueOf(p.getType()))
                    .orElse(null);
        } catch (Exception e) {
            log.debug("[Decision] 供应商回查失败（忽略）: {}", e.getMessage());
            return null;
        }
    }
}
