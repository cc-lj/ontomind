package com.ontomind.ontology.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.*;

/**
 * 本体知识库概览统计的持久化与刷新。
 * <p>
 * 统计值（三元组数 / 实例数 / 类数 / 按类实例统计）离线存在 {@code tm_instantiation_task.result_info}，
 * 「实例数据浏览」与 MCP {@code ontology_overview} 都读这份缓存，避免超大实例库在线 COUNT 超时。
 * 因此凡是绕过实例化流水线直接改写实例命名图的入口（Hermes 的 {@code knowledge_update}、
 * KBQA 的 {@code /apply-update}），都必须在写入成功后调用 {@link #onGraphMutated}：
 * 先把缓存标记为陈旧（前端据此不展示旧值并轮询），再后台重算回写。
 * <p>
 * 重算去抖 + 同任务串行：一次对话里连续多次写只触发一轮重算，避免对超大库反复全图扫描。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OverviewStatsService {

    /** resultInfo 中的陈旧标记键：写入变更后置位，重算成功回写时清除。 */
    public static final String KEY_STALE_AT = "statsStaleAt";

    /** 后台重算 COUNT 查询的硬超时（毫秒），足够 2 亿级实例库全扫 rdf:type 索引 */
    private static final long BACKFILL_TIMEOUT_MS = 600_000L;

    /** 写入驱动的重算去抖窗口（秒）：窗口内的连续写入合并为一次重算 */
    private static final long REFRESH_DEBOUNCE_SECONDS = 15L;

    /** 陈旧状态下前端轮询触发的重试冷却（毫秒），避免失败后每 3s 重扫一次大库 */
    private static final long RETRY_COOLDOWN_MS = 60_000L;

    private final ReasoningService reasoningService;
    private final InstantiationTaskRepository instantiationTaskRepository;
    private final OntologyInstanceRepository instanceRepository;
    private final ObjectMapper objectMapper;

    /**
     * 三元组数 → 磁盘占用估算系数（字节/三元组）。
     * TDB2 同一 dataset 的各命名图共享字典与四元组索引，无法按图精确分离磁盘字节，
     * 故实例级「占用空间」统一用「三元组数 × 该系数」给出近似量级。
     * <p>默认 0 = 自动：用该租户 TDB2 目录字节 ÷ 活三元组总数实测标定（不写死系数）；
     * 显式配置 &gt;0 时以配置值覆盖。实测标定不可得（目录/三元组缺失）时返回 null，
     * 前端展示「-」，不臆造数值。</p>
     */
    @Value("${instantiation.storage.estimated-bytes-per-triple:0}")
    private long estimatedBytesPerTriple;

    /**
     * 租户目录实测字节的短缓存（tenantId → [bytes, 采样时刻]）。
     * <p>DataBrowser 的 /overview-stats 每 3s 轮询一次，若每次都 Files.walk 大目录会白耗 IO；
     * 目录大小是展示口径，60s 陈旧可接受（真实值另由租户列表的 directorySizeBytes 刷新）。</p>
     */
    private final Map<String, long[]> tenantDirBytesCache = new ConcurrentHashMap<>();
    private static final long TENANT_DIR_BYTES_TTL_MS = 60_000L;

    /** 去抖调度（单线程足够：只做延时投递） */
    private final ScheduledExecutorService debounceScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r);
        t.setName("overview-stats-debounce");
        t.setDaemon(true);
        return t;
    });

    /** 重算执行池：与去抖分离，避免长 COUNT 阻塞投递；同任务由 inFlight 串行 */
    private final ExecutorService refreshExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r);
        t.setName("overview-stats-refresh");
        t.setDaemon(true);
        return t;
    });

    /** 正在重算的任务 ID */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    /** 重算期间又收到「强制重算」请求的任务 ID（当前轮结束后再跑一轮） */
    private final Set<String> pendingForce = ConcurrentHashMap.newKeySet();
    /** 已投递但尚未执行的任务 ID → 定时句柄（用于去抖重置） */
    private final Map<String, ScheduledFuture<?>> scheduled = new ConcurrentHashMap<>();
    /** 每个任务最近一次重算尝试时间（用于陈旧状态下的重试冷却） */
    private final Map<String, Long> lastAttemptAt = new ConcurrentHashMap<>();

    @PreDestroy
    public void destroy() {
        debounceScheduler.shutdownNow();
        refreshExecutor.shutdownNow();
    }

    // ==================== 对外入口 ====================

    /**
     * 实例命名图发生写入后调用：标记统计陈旧 + 去抖触发后台重算。
     * 找不到 COMPLETED 任务（存量种子库 / 无实例化任务）时无需处理——此类库 /overview-stats 在线实时计算。
     */
    public void onGraphMutated(String graphUri, String tenantId) {
        if (graphUri == null || graphUri.isBlank()) {
            return;
        }
        try {
            Optional<InstantiationTask> taskOpt = findCompletedTaskByGraph(graphUri);
            if (taskOpt.isEmpty()) {
                return;
            }
            InstantiationTask task = taskOpt.get();
            // 以任务实际绑定的命名图为准：onGraphMutated 可能经「graphUri → 实例 → ontologyId」兜底命中任务，
            // 此时入参 graphUri 与任务 jenaModelName 可能不一致，用错图会重算出空统计
            String modelName = (task.getJenaModelName() != null && !task.getJenaModelName().isBlank())
                    ? task.getJenaModelName() : graphUri;
            markStale(task.getId());
            refreshAsync(task.getId(), tenantId == null || tenantId.isBlank() ? "default" : tenantId, modelName);
            log.info("实例数据已变更，触发概览统计重算: task={}, graph={}", task.getId(), modelName);
        } catch (Exception e) {
            log.warn("触发概览统计重算失败（忽略）: graph={}, error={}", graphUri, e.getMessage());
        }
    }

    /** 仅补算缺失字段（老实例首次打开概览时使用），不重算已有值。 */
    public void backfillMissingAsync(String taskId, String tenantId, String modelName) {
        if (taskId == null) {
            return;
        }
        scheduleRun(taskId, tenantId, modelName, 0L);
    }

    /** 强制重算全部统计（去抖）。 */
    public void refreshAsync(String taskId, String tenantId, String modelName) {
        if (taskId == null) {
            return;
        }
        pendingForce.add(taskId);
        scheduleRun(taskId, tenantId, modelName, REFRESH_DEBOUNCE_SECONDS);
    }

    /**
     * 手动「刷新」按钮触发：强制重算全部统计（含按类统计），并先标记陈旧让前端隐藏旧值 + 轮询新值。
     * 与 {@link #onGraphMutated} 的区别：调用方已拿到 taskId，无需按命名图反查任务。
     */
    public void forceRefreshAsync(String taskId, String tenantId, String modelName) {
        if (taskId == null) {
            return;
        }
        markStale(taskId);
        refreshAsync(taskId, tenantId == null || tenantId.isBlank() ? "default" : tenantId, modelName);
    }

    /**
     * 陈旧状态下被前端轮询再次命中时调用：按冷却时间补一次重算，
     * 用于上一轮重算失败后的自愈（避免每 3s 轮询都去扫一遍大库）。
     */
    public void requestRefreshIfIdle(String taskId, String tenantId, String modelName) {
        if (taskId == null) {
            return;
        }
        Long last = lastAttemptAt.get(taskId);
        if (last != null && System.currentTimeMillis() - last < RETRY_COOLDOWN_MS) {
            return;
        }
        if (inFlight.contains(taskId) || scheduled.containsKey(taskId)) {
            return;
        }
        refreshAsync(taskId, tenantId, modelName);
    }

    /** resultInfo 是否带有陈旧标记。 */
    public boolean isStale(Map<String, Object> resultInfo) {
        return resultInfo != null && resultInfo.get(KEY_STALE_AT) != null;
    }

    /** 陈旧标记置位时间（epoch 毫秒），无标记返回 null。 */
    public Long staleAt(Map<String, Object> resultInfo) {
        return toLong(resultInfo == null ? null : resultInfo.get(KEY_STALE_AT));
    }

    /**
     * 按命名图查最近一条 COMPLETED 任务持久化的「三元组总数」（result_info.triplesCount，加载时离线统计）。
     * <p>用于「本体实例管理」列表展示占用空间：读缓存避免对超大实例库在线 COUNT 全扫超时。
     * 只按 jenaModelName == graphUri 精确匹配——不能用 {@link #findCompletedTaskByGraph} 的
     * 「实例→ontologyId」兜底，否则同名本体下另一个实例的任务会被误当成本图的任务，读错三元组数。
     * 找不到任务 / 无值返回 null，调用方据此决定是否在线兜底计数。</p>
     */
    public Long getCachedTripleCount(String graphUri) {
        if (graphUri == null || graphUri.isBlank()) {
            return null;
        }
        Optional<InstantiationTask> taskOpt = latestCompleted(instantiationTaskRepository.findByJenaModelName(graphUri));
        if (taskOpt.isEmpty()) {
            return null;
        }
        return toLong(parseResultInfo(taskOpt.get()).get("triplesCount"));
    }

    /**
     * 单图估算磁盘字节：显式配置优先；否则按该租户目录实测字节 ÷ 租户活三元组总数标定。
     * 无法实测时返回 null（前端展示「-」），不按写死系数臆造。
     */
    public Long estimateStorageBytes(Long triples, String tenantId) {
        if (triples == null) {
            return null;
        }
        if (triples == 0L) {
            return 0L;
        }
        long totalTriples = sumTenantTriples(tenantId);
        // 无 COMPLETED 任务的存量库：sumTenantTriples 拿不到分母，退化为按当前图自身标定
        // （单图租户即精确；多图租户会偏大，但优于直接显示「-」）
        if (totalTriples <= 0) {
            totalTriples = triples;
        }
        long perTriple = resolveBytesPerTriple(tenantId, totalTriples);
        return perTriple > 0 ? triples * perTriple : null;
    }

    /**
     * 为一批实例回填活三元组数与磁盘估算（实例列表统一入口）。
     * <p>按租户分组：每三元组字节 = 显式配置，或「该租户 TDB2 目录实测字节 ÷ 租户活三元组总数」。
     * 这样各实例估算之和 ≈ 该租户实测目录大小，不再依赖写死系数；目录/三元组缺失的租户留 null。</p>
     */
    public void enrichStorageEstimates(List<OntologyInstance> instances) {
        if (instances == null || instances.isEmpty()) {
            return;
        }
        // 1) 取每个实例活三元组数（有 COMPLETED 任务读缓存，否则在线计数兜底）
        for (OntologyInstance instance : instances) {
            Long triples = getCachedTripleCount(instance.getGraphUri());
            if (triples == null) {
                triples = reasoningService.countNamedGraphTriples(instance.getTenantId(), instance.getGraphUri());
            }
            instance.setTripleCount(triples);
        }
        // 2) 按租户汇总活三元组
        Map<String, Long> totalByTenant = new HashMap<>();
        for (OntologyInstance instance : instances) {
            Long triples = instance.getTripleCount();
            if (instance.getTenantId() != null && triples != null && triples > 0) {
                totalByTenant.merge(instance.getTenantId(), triples, Long::sum);
            }
        }
        // 3) 每租户标定系数
        Map<String, Long> perTripleByTenant = new HashMap<>();
        totalByTenant.forEach((tenantId, total) -> {
            long perTriple = resolveBytesPerTriple(tenantId, total);
            if (perTriple > 0) {
                perTripleByTenant.put(tenantId, perTriple);
            }
        });
        // 4) 回填；无可用系数的留 null
        for (OntologyInstance instance : instances) {
            Long perTriple = instance.getTenantId() == null ? null : perTripleByTenant.get(instance.getTenantId());
            Long triples = instance.getTripleCount();
            instance.setStorageSizeBytes(triples != null && perTriple != null ? triples * perTriple : null);
        }
    }

    /** 该租户所有实例的活三元组总数（实测标定的分母）；按实例缓存计数，取不到的不计。 */
    private long sumTenantTriples(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return 0L;
        }
        long total = 0L;
        for (OntologyInstance instance : instanceRepository.findByTenantId(tenantId)) {
            Long triples = getCachedTripleCount(instance.getGraphUri());
            if (triples != null && triples > 0) {
                total += triples;
            }
        }
        return total;
    }

    /**
     * 每三元组字节：显式配置优先；否则用该租户 TDB2 目录实测字节 ÷ 活三元组总数标定。
     * 目录不存在 / 三元组未知时返回 -1（不写死默认系数）。
     */
    private long resolveBytesPerTriple(String tenantId, long totalTriples) {
        if (estimatedBytesPerTriple > 0) {
            return estimatedBytesPerTriple;
        }
        if (tenantId == null || tenantId.isBlank() || totalTriples <= 0) {
            return -1L;
        }
        try {
            long dirBytes = measuredTenantDirBytes(tenantId);
            return dirBytes > 0 ? Math.max(1L, dirBytes / totalTriples) : -1L;
        } catch (Exception e) {
            log.debug("[存储估算] 实测标定失败 tenant={}: {}", tenantId, e.getMessage());
            return -1L;
        }
    }

    /** 租户目录实测字节（60s 缓存）；遍历大目录昂贵，列表/轮询复用。 */
    private long measuredTenantDirBytes(String tenantId) {
        long now = System.currentTimeMillis();
        long[] cached = tenantDirBytesCache.get(tenantId);
        if (cached != null && now - cached[1] < TENANT_DIR_BYTES_TTL_MS) {
            return cached[0];
        }
        long bytes = reasoningService.getTenantStorageSizeBytes(tenantId);
        // 只缓存有效值：0 多为目录尚未建好/瞬时读取失败，缓存会把刚装载完的租户估算卡在「-」最多 60s
        if (bytes > 0) {
            tenantDirBytesCache.put(tenantId, new long[]{bytes, now});
        }
        return bytes;
    }

    // ==================== resultInfo 解析（供 Controller 复用） ====================

    /** 解析任务 resultInfo JSON 为 Map，失败返回空 Map（不阻断概览）。 */
    public Map<String, Object> parseResultInfo(InstantiationTask task) {
        if (task.getResultInfo() == null || task.getResultInfo().isBlank()) {
            return Map.of();
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> ri = objectMapper.readValue(task.getResultInfo(), Map.class);
            return ri;
        } catch (Exception e) {
            log.warn("解析任务 {} resultInfo 失败: {}", task.getId(), e.getMessage());
            return Map.of();
        }
    }

    /** 解析 resultInfo 中的 classStats（按类实例统计列表），键缺失返回 null（区别于空列表）。 */
    public List<Map<String, String>> parseClassStats(Map<String, Object> ri) {
        Object v = ri.get("classStats");
        if (v instanceof List<?> list) {
            List<Map<String, String>> out = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, String> row = new LinkedHashMap<>();
                    m.forEach((k, val) -> row.put(String.valueOf(k), val == null ? null : String.valueOf(val)));
                    out.add(row);
                }
            }
            return out;
        }
        return null;
    }

    public static Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static Integer toInt(Object v) {
        Long l = toLong(v);
        return l == null ? null : l.intValue();
    }

    // ==================== 调度 ====================

    /**
     * 投递一次重算。同一任务已有定时任务时重置延时（去抖）；
     * 本轮重算完成后若期间又收到强制请求，会在 runner 里再跑一轮。
     */
    private void scheduleRun(String taskId, String tenantId, String modelName, long delaySeconds) {
        ScheduledFuture<?> future;
        ScheduledFuture<?> prev;
        synchronized (this) {
            prev = scheduled.get(taskId);
            future = debounceScheduler.schedule(() -> {
                scheduled.remove(taskId);
                startRun(taskId, tenantId, modelName);
            }, delaySeconds, TimeUnit.SECONDS);
            scheduled.put(taskId, future);
        }
        if (prev != null) {
            prev.cancel(false);
        }
    }

    private void startRun(String taskId, String tenantId, String modelName) {
        synchronized (this) {
            if (!inFlight.add(taskId)) {
                // 正在跑：runner 收尾时会检查 pendingForce 再跑一轮（仅强制请求会置位）
                return;
            }
        }
        refreshExecutor.execute(() -> runLoop(taskId, tenantId, modelName));
    }

    private void runLoop(String taskId, String tenantId, String modelName) {
        try {
            while (true) {
                boolean force;
                synchronized (this) {
                    force = pendingForce.remove(taskId);
                }
                lastAttemptAt.put(taskId, System.currentTimeMillis());
                try {
                    runOnce(taskId, tenantId, modelName, force);
                } catch (Exception e) {
                    log.warn("概览统计重算失败: task={}, error={}", taskId, e.getMessage());
                }
                synchronized (this) {
                    if (!pendingForce.contains(taskId)) {
                        inFlight.remove(taskId);
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            synchronized (this) {
                inFlight.remove(taskId);
            }
            log.warn("概览统计重算线程异常: task={}, error={}", taskId, t.getMessage());
        }
    }

    // ==================== 重算 ====================

    private void runOnce(String taskId, String tenantId, String modelName, boolean force) {
        InstantiationTask task = instantiationTaskRepository.findById(taskId).orElse(null);
        if (task == null) {
            return;
        }
        // 仅TTL模式（无数据源）：用户 TTL 可能给同一实例声明多个业务 rdf:type，实例总数须按去重实例计数
        // （COUNT(DISTINCT)，仅TTL小图代价可忽略，且单行聚合不受服务端 LIMIT 兜底截断）；数据库模式
        // （RML 每实例单业务类型）按三元组 COUNT(*) 即可——42M 大库上 COUNT(DISTINCT) 会聚合超时。
        boolean isTtlOnly = task.getDatasourceId() == null || task.getDatasourceId().isBlank();

        // 非强制模式只补缺失字段：大库上全图 COUNT(*) 与聚合都是重活，避免因冗余全图扫描拖到超时
        // 导致按类统计永远回填不上（历史事故根因）。强制模式（实例数据变更）才全量重算。
        Map<String, Object> existing = parseResultInfo(task);
        Long triplesCount = toLong(existing.get("triplesCount"));
        Long instanceCount = toLong(existing.get("instanceCount"));
        Long classCount = toLong(existing.get("classCount"));
        List<Map<String, String>> classStats = parseClassStats(existing);

        if (force || triplesCount == null) {
            triplesCount = queryCount(tenantId, modelName, "SELECT (COUNT(*) AS ?total) WHERE {\n  ?s ?p ?o .\n}", BACKFILL_TIMEOUT_MS);
        }
        if (force || instanceCount == null) {
            String instanceQuery;
            if (isTtlOnly) {
                instanceQuery = "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n\n"
                        + "SELECT (COUNT(DISTINCT ?instance) AS ?total) WHERE {\n  ?instance a ?type .\n"
                        + "  FILTER(!isBlank(?instance))\n  FILTER(isIRI(?type))\n"
                        + "  FILTER(!STRSTARTS(STR(?type), \"http://www.w3.org/\"))\n"
                        + "  FILTER(!STRSTARTS(STR(?type), \"urn:ontomind:\"))\n}";
            } else {
                instanceQuery = "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n\n"
                        + "SELECT (COUNT(*) AS ?total) WHERE {\n  ?instance a ?type .\n"
                        + "  FILTER(!isBlank(?instance))\n  FILTER(isIRI(?type))\n"
                        + "  FILTER(!STRSTARTS(STR(?type), \"http://www.w3.org/\"))\n"
                        + "  FILTER(!STRSTARTS(STR(?type), \"urn:ontomind:\"))\n}";
            }
            instanceCount = queryCount(tenantId, modelName, instanceQuery, BACKFILL_TIMEOUT_MS);
        }
        // 按类统计（DISTINCT 类型 + 逐类 COUNT，避开 GROUP BY）同时得到去重类数。
        // 这是「实例数据浏览」侧栏的数据源，必须离线持久化——在线 30s 护栏下超大实例库必超时。
        if (force || classStats == null) {
            classStats = queryClassStats(tenantId, modelName, BACKFILL_TIMEOUT_MS);
        }
        if (force || classCount == null) {
            if (classStats != null) {
                classCount = (long) classStats.size();
            } else {
                // 按类统计失败时回退到 DISTINCT 计类数（大库上同样可能超时，仅兜底）
                classCount = queryRowCount(tenantId, modelName,
                        "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n\n"
                        + "SELECT DISTINCT ?type WHERE {\n  ?instance a ?type .\n"
                        + "  FILTER(!isBlank(?instance))\n  FILTER(isIRI(?type))\n"
                        + "  FILTER(!STRSTARTS(STR(?type), \"http://www.w3.org/\"))\n"
                        + "  FILTER(!STRSTARTS(STR(?type), \"urn:ontomind:\"))\n}",
                        BACKFILL_TIMEOUT_MS);
            }
        }
        if (triplesCount == null && instanceCount == null && classCount == null && classStats == null) {
            log.warn("概览统计回填：全部统计均失败，task={}", taskId);
            return;
        }

        // 重新取任务（用本线程自己的实体，避免跨线程 JPA 状态问题）。
        // 上述四个统计量在上面的 if 块里被重新赋值，非 effectively final，无法直接被 lambda 捕获，
        // 这里先落成 effectively final 的本地副本再进 lambda。
        final Long finalTriplesCount = triplesCount;
        final Long finalInstanceCount = instanceCount;
        final Long finalClassCount = classCount;
        final List<Map<String, String>> finalClassStats = classStats;
        // 强制重算的核心两件（实例数 + 按类统计）必须拿到，否则保留陈旧标记让前端继续轮询重试
        final boolean coreComplete = finalInstanceCount != null && finalClassStats != null;
        instantiationTaskRepository.findById(taskId).ifPresent(t -> {
            Map<String, Object> mutable = new LinkedHashMap<>(parseResultInfo(t));
            if (finalTriplesCount != null) mutable.put("triplesCount", finalTriplesCount);
            if (finalInstanceCount != null) mutable.put("instanceCount", finalInstanceCount);
            if (finalClassCount != null) mutable.put("classCount", finalClassCount);
            if (finalClassStats != null) mutable.put("classStats", finalClassStats);
            // 非强制回填 / 强制重算且核心统计齐全 / 期间又有新写入待重算 → 才清除陈旧标记
            if (!force || (coreComplete && !pendingForce.contains(taskId))) {
                mutable.remove(KEY_STALE_AT);
            }
            try {
                t.setResultInfo(objectMapper.writeValueAsString(mutable));
                instantiationTaskRepository.save(t);
                log.info("概览统计回填完成: task={}, force={}, triplesCount={}, instanceCount={}, classCount={}, classStats={}",
                        taskId, force, finalTriplesCount, finalInstanceCount, finalClassCount,
                        finalClassStats == null ? 0 : finalClassStats.size());
            } catch (Exception e) {
                log.warn("概览统计回写失败: task={}, error={}", taskId, e.getMessage());
            }
        });
    }

    /** 给任务 resultInfo 打陈旧标记（已有标记则保留首次置位时间，供前端安全阀判断）。 */
    private void markStale(String taskId) {
        try {
            instantiationTaskRepository.findById(taskId).ifPresent(t -> {
                Map<String, Object> mutable = new LinkedHashMap<>(parseResultInfo(t));
                if (mutable.get(KEY_STALE_AT) != null) {
                    return;
                }
                mutable.put(KEY_STALE_AT, System.currentTimeMillis());
                try {
                    t.setResultInfo(objectMapper.writeValueAsString(mutable));
                    instantiationTaskRepository.save(t);
                } catch (Exception e) {
                    log.warn("概览统计陈旧标记写入失败: task={}, error={}", taskId, e.getMessage());
                }
            });
        } catch (Exception e) {
            log.warn("概览统计陈旧标记失败: task={}, error={}", taskId, e.getMessage());
        }
    }

    /** 按命名图找最新的 COMPLETED 实例化任务；找不到时沿 graphUri → 实例 → ontologyId 兜底。 */
    private Optional<InstantiationTask> findCompletedTaskByGraph(String graphUri) {
        Optional<InstantiationTask> byJena = latestCompleted(instantiationTaskRepository.findByJenaModelName(graphUri));
        if (byJena.isPresent()) {
            return byJena;
        }
        try {
            Optional<OntologyInstance> inst = instanceRepository.findByGraphUri(graphUri);
            if (inst.isPresent() && inst.get().getOntologyId() != null) {
                return latestCompleted(instantiationTaskRepository.findByOntologyId(inst.get().getOntologyId()));
            }
        } catch (Exception e) {
            log.warn("按命名图反查实例失败: graph={}, error={}", graphUri, e.getMessage());
        }
        return Optional.empty();
    }

    private Optional<InstantiationTask> latestCompleted(List<InstantiationTask> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return Optional.empty();
        }
        return tasks.stream()
                .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                .max(Comparator.comparing(InstantiationTask::getVersion,
                        Comparator.nullsLast(Comparator.reverseOrder())));
    }

    // ==================== SPARQL 统计 ====================

    /** 执行单条 COUNT 查询并解析 ?total，失败返回 null（无 COMPLETED 任务的存量库在线兜底也用此方法）。 */
    public Long queryCount(String tenantId, String modelName, String query, long timeoutMs) {
        try {
            ReasoningService.SparqlQueryResult r =
                    reasoningService.executeSparqlQuery(tenantId, modelName, query, timeoutMs);
            if (r.isSuccess() && r.getResults() != null && !r.getResults().isEmpty()) {
                return toLong(r.getResults().get(0).get("total"));
            }
            log.warn("概览统计 COUNT 查询失败: model={}, error={}", modelName, r.getErrorMessage());
        } catch (Exception e) {
            log.warn("概览统计 COUNT 查询异常: model={}, error={}", modelName, e.getMessage());
        }
        return null;
    }

    /** 执行去重查询并返回行数，失败返回 null。 */
    private Long queryRowCount(String tenantId, String modelName, String query, long timeoutMs) {
        try {
            ReasoningService.SparqlQueryResult r =
                    reasoningService.executeSparqlQuery(tenantId, modelName, query, timeoutMs);
            if (r.isSuccess() && r.getResults() != null) {
                return (long) r.getResults().size();
            }
            log.warn("概览统计去重查询失败: model={}, error={}", modelName, r.getErrorMessage());
        } catch (Exception e) {
            log.warn("概览统计去重查询异常: model={}, error={}", modelName, e.getMessage());
        }
        return null;
    }

    /**
     * 执行按类实例统计，返回 [{type, label, count}]，失败返回 null。
     * 超大实例库（数百万实例）上 GROUP BY ?type 会让 Jena 全量物化聚合行，触发硬超时 abort 或内存打满，
     * 导致「实例数据浏览」侧栏永久为空。改为两步完全避开 GROUP BY：
     *   1) SELECT DISTINCT ?type 拿有实例的类（走 rdf:type 索引，与类数统计同路径，已验证可秒级返回）；
     *   2) 对每个类单独 COUNT(*)（流式计数，与实例总数 COUNT 同路径，不受聚合物化影响）。
     * 标签用一条 VALUES 查询补取（无聚合）。超时由调用方指定（后台回填用长超时，在线兜底用短超时）。
     */
    public List<Map<String, String>> queryClassStats(String tenantId, String modelName, long timeoutMs) {
        String distinctQuery = "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n\n"
                + "SELECT DISTINCT ?type WHERE {\n  ?instance a ?type .\n"
                + "  FILTER(!isBlank(?instance))\n"
                + "  FILTER(isIRI(?type))\n"
                + "  FILTER(!STRSTARTS(STR(?type), \"http://www.w3.org/\"))\n"
                + "  FILTER(!STRSTARTS(STR(?type), \"urn:ontomind:\"))\n}";
        try {
            ReasoningService.SparqlQueryResult distinctResult =
                    reasoningService.executeSparqlQuery(tenantId, modelName, distinctQuery, timeoutMs);
            if (!distinctResult.isSuccess() || distinctResult.getResults() == null) {
                log.warn("概览统计按类统计查询失败(DISTINCT类型): model={}, error={}", modelName, distinctResult.getErrorMessage());
                return null;
            }

            List<Map<String, String>> out = new ArrayList<>();
            for (Map<String, String> row : distinctResult.getResults()) {
                String type = row.get("type");
                if (type == null || type.isBlank()) continue;
                String cleanType = type.replaceAll("^<|>$", "");
                String countQuery = "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n\n"
                        + "SELECT (COUNT(*) AS ?total) WHERE {\n  ?instance a <" + cleanType + "> .\n"
                        + "  FILTER(!isBlank(?instance))\n}";
                Long count = queryCount(tenantId, modelName, countQuery, timeoutMs);
                Map<String, String> entry = new LinkedHashMap<>();
                entry.put("type", cleanType);
                entry.put("count", count == null ? "0" : String.valueOf(count));
                entry.put("label", "");
                out.add(entry);
            }

            // 标签：单条 VALUES 查询（无聚合）补取中文标签，避免再逐类查询
            if (!out.isEmpty()) {
                StringBuilder values = new StringBuilder();
                for (Map<String, String> e : out) {
                    values.append('<').append(e.get("type")).append("> ");
                }
                String labelQuery = "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n\n"
                        + "SELECT ?type ?label WHERE {\n  VALUES ?type { " + values + " }\n"
                        + "  ?type rdfs:label ?label .\n"
                        + "  FILTER(LANG(?label) = \"\" || LANGMATCHES(LANG(?label), \"zh\"))\n}";
                ReasoningService.SparqlQueryResult labelResult =
                        reasoningService.executeSparqlQuery(tenantId, modelName, labelQuery, timeoutMs);
                if (labelResult != null && labelResult.isSuccess() && labelResult.getResults() != null) {
                    Map<String, String> labelMap = new HashMap<>();
                    for (Map<String, String> r : labelResult.getResults()) {
                        if (r.get("type") != null && r.get("label") != null) {
                            labelMap.put(r.get("type"), r.get("label"));
                        }
                    }
                    for (Map<String, String> e : out) {
                        String lb = labelMap.get(e.get("type"));
                        if (lb != null) e.put("label", lb);
                    }
                }
            }

            // 按实例数降序，与前端在线 SPARQL_TEMPLATES[2] 的 ORDER BY DESC(?count) 口径一致
            out.sort((a, b) -> Long.compare(
                    Long.parseLong(b.getOrDefault("count", "0")),
                    Long.parseLong(a.getOrDefault("count", "0"))));
            return out;
        } catch (Exception e) {
            log.warn("概览统计按类统计查询异常: model={}, error={}", modelName, e.getMessage());
            return null;
        }
    }
}
