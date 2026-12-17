package com.ontomind.ontology.service.reasoning;

import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TDB2 孤儿版本图清理（兜底）。
 *
 * <p>「换图不删图」每次覆盖都会生成 {@code base__v<时间戳>} 新图，旧图交给后台分批删除。正常情况下
 * 删除会暂停（而不是丢弃）直到删完；但进程重启、任务重试耗尽、历史版本遗留等场景仍可能留下
 * <b>没有任何元数据引用的活图</b>。compact 只回收「已删除」的死三元组，删不掉活图，若不清理，
 * 每次 tdbloader 都要按整库（含孤儿）建索引，越测越慢。</p>
 *
 * <p>清理判据（全部满足才删）：</p>
 * <ol>
 *   <li>图名匹配 {@code __v<数字>} 结尾（只由 {@code GraphUriUtil.nextVersionedUri} 生成）；</li>
 *   <li>不在 {@code tm_ontology_instance.graph_uri} 引用集合中；</li>
 *   <li>不在后台删除队列中（{@link ReasoningService#isGraphDeletionPending(String)}）；</li>
 *   <li>后缀时间戳早于 {@code min-age-hours}（默认 6 小时）——避免误删正在装载、尚未切指针的目标图；</li>
 *   <li>该租户没有在途批量装载、没有被 tdbloader/compact 独占、不在恢复/备份静默期。</li>
 * </ol>
 *
 * <p>删除走 {@link ReasoningService#deleteAllGraphsByUriPrefix} 的分批让出实现，遇到装载/压缩只暂停不丢弃，
 * 因此本任务可以安全地跨维护窗口运行。默认每天 02:30（在默认 03:00 compact 之前）执行一次。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class Tdb2OrphanGraphCleaner {

    /** 版本指纹：{@code __v<毫秒时间戳>} 结尾。 */
    private static final Pattern VERSIONED_GRAPH = Pattern.compile("__v(\\d+)$");

    private final Tdb2TenantManager tenantManager;
    private final ReasoningService reasoningService;
    private final OntologyInstanceRepository instanceRepository;

    private final AtomicBoolean running = new AtomicBoolean(false);

    /** 清理独立线程：删除可能因装载/压缩暂停数小时，不能占用 Spring 默认单线程调度器（会拖住 compact 定时触发）。 */
    private final ExecutorService cleanerExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tdb2-orphan-clean");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    public void shutdown() {
        cleanerExecutor.shutdownNow();
    }

    /** 是否启用定时孤儿图清理（默认开）。 */
    @Value("${jena.tdb2.orphan-clean.enabled:true}")
    private boolean enabled;

    /** 只清理后缀时间戳早于该小时数的版本图（默认 6 小时），保护正在装载、尚未切指针的目标图。 */
    @Value("${jena.tdb2.orphan-clean.min-age-hours:6}")
    private long minAgeHours;

    @Scheduled(cron = "${jena.tdb2.orphan-clean.cron:0 30 2 * * ?}")
    public void scheduledClean() {
        if (!enabled) {
            return;
        }
        // 异步执行：清理可能因装载/压缩暂停数小时，不能阻塞 Spring 调度线程（否则 03:00 compact 不会触发）
        cleanerExecutor.submit(this::clean);
    }

    /**
     * 管理员手动触发一次清理（异步，立即返回）。
     *
     * @return true=已受理；false=已有清理任务在运行
     */
    public boolean triggerAsync() {
        if (running.get()) {
            return false;
        }
        cleanerExecutor.submit(this::clean);
        return true;
    }

    /**
     * 执行一次孤儿图清理。
     *
     * @return 成功发起删除的孤儿图数量（删除本身可能因装载/压缩暂停后继续，不阻塞调用方语义）
     */
    public int clean() {
        if (!running.compareAndSet(false, true)) {
            log.info("[孤儿图清理] 已有清理任务在运行，跳过本次触发");
            return 0;
        }
        int cleaned = 0;
        try {
            Set<String> referenced = loadReferencedGraphUris();
            long cutoff = System.currentTimeMillis() - Math.max(1L, minAgeHours) * 60L * 60L * 1000L;
            log.info("[孤儿图清理] 开始：实例引用图 {} 个，仅清理早于 {} 小时的版本图", referenced.size(), minAgeHours);
            for (String tenantId : tenantManager.listTenantsOnDisk()) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                if (tenantManager.isSuspended(tenantId) || tenantManager.isRestoring()) {
                    log.info("[孤儿图清理] 跳过租户 {}（离线独占/恢复中）", tenantId);
                    continue;
                }
                if (reasoningService.isBulkLoadActive(tenantId)) {
                    log.info("[孤儿图清理] 跳过租户 {}（批量装载进行中）", tenantId);
                    continue;
                }
                Set<String> names;
                try {
                    names = reasoningService.listNamedGraphs(tenantId);
                } catch (Exception e) {
                    log.warn("[孤儿图清理] 列出租户 {} 的命名图失败，跳过：{}", tenantId, e.getMessage());
                    continue;
                }
                List<String> orphans = new ArrayList<>();
                for (String name : names) {
                    Matcher m = VERSIONED_GRAPH.matcher(name);
                    if (!m.find()) {
                        continue;
                    }
                    if (referenced.contains(name) || reasoningService.isGraphDeletionPending(name)) {
                        continue;
                    }
                    long ts;
                    try {
                        ts = Long.parseLong(m.group(1));
                    } catch (NumberFormatException e) {
                        continue;
                    }
                    // 太新的版本图可能是「正在装载、尚未切指针」的目标图，跳过
                    if (ts > cutoff) {
                        continue;
                    }
                    orphans.add(name);
                }
                if (orphans.isEmpty()) {
                    continue;
                }
                log.info("[孤儿图清理] 租户 {} 发现 {} 个孤儿版本图：{}", tenantId, orphans.size(), orphans);
                for (String orphan : orphans) {
                    if (Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    // 每个图删除前复查一次：清理期间可能有新装载/压缩开始
                    if (reasoningService.isBulkLoadActive(tenantId)
                            || tenantManager.isSuspended(tenantId)
                            || tenantManager.isRestoring()) {
                        log.info("[孤儿图清理] 租户 {} 出现装载/离线任务，停止本轮剩余清理", tenantId);
                        break;
                    }
                    try {
                        // 先打断该图在途推理（孤儿图理论上无引用，防御性处理，避免删图与其抢写锁）
                        reasoningService.cancelInFlightReasoning(orphan);
                        reasoningService.deleteAllGraphsByUriPrefix(tenantId, orphan, 300, 0);
                        cleaned++;
                        log.info("[孤儿图清理] 已删除孤儿图：tenant={}, graph={}", tenantId, orphan);
                    } catch (Exception e) {
                        log.warn("[孤儿图清理] 删除孤儿图失败（下次再试）：tenant={}, graph={}, error={}",
                                tenantId, orphan, e.getMessage());
                    }
                }
            }
            log.info("[孤儿图清理] 完成：共删除 {} 个孤儿图", cleaned);
            return cleaned;
        } finally {
            running.set(false);
        }
    }

    /** 当前所有被实例元数据引用的命名图（真实 URI，可能含 {@code __v} 后缀）。 */
    private Set<String> loadReferencedGraphUris() {
        Set<String> referenced = new HashSet<>();
        for (OntologyInstance inst : instanceRepository.findAll()) {
            if (inst.getGraphUri() != null && !inst.getGraphUri().isBlank()) {
                referenced.add(inst.getGraphUri());
            }
        }
        return referenced;
    }
}
