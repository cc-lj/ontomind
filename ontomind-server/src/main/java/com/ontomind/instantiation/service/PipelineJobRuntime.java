package com.ontomind.instantiation.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 流水线异步作业的节点/实例标识 + 心跳 + 失联收尾（多活/主备安全）。
 *
 * <p>作业状态只在内存（step5JobStatus）。单 active 时启动清理可以无条件把非终态作业置失败；
 * 多活时会误杀其它节点仍在跑的作业。这里给作业账本加 owner 与心跳：</p>
 * <ul>
 *   <li>{@code owner_node}：主机名 / K8s Pod 名（{@code PIPELINE_JOB_NODE_ID} 优先，其次 {@code HOSTNAME}）；</li>
 *   <li>{@code owner_instance}：本进程实例 UUID（重启即变化）；</li>
 *   <li>{@code heartbeat_at}：运行期间每 {@code pipeline.job.heartbeat-interval-ms}（默认 30s）续租。</li>
 * </ul>
 * <p>收尾规则：本机上一进程的作业立即失败；任意节点心跳超过
 * {@code pipeline.job.stale-seconds}（默认 300s）判失败；其它节点心跳正常的作业保持执行中。</p>
 *
 * <p>心跳/收尾使用独立守护线程（不占用 Spring 全局 @Scheduled 单线程调度器），
 * 避免备份/清理等长任务把心跳阻塞超过失联阈值导致误判。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PipelineJobRuntime {

    /** 非终态状态集合（与 InstantiationServiceImpl 口径一致）。 */
    private static final String NON_TERMINAL = "'pending','processing','queued','running'";

    /** 节点标识：K8s 下 HOSTNAME 即 Pod 名；非容器取本机 hostname。 */
    private static final String NODE_ID = resolveNodeId();

    /** 本进程实例 ID：每次启动都不同，用于区分「本机上一进程」与「其它节点」。 */
    private static final String INSTANCE_ID = UUID.randomUUID().toString();

    private final JdbcTemplate jdbcTemplate;

    /** 心跳超过该秒数未更新即判 owner 失联（默认 300s = 10 个心跳周期）。 */
    @Value("${pipeline.job.stale-seconds:300}")
    private long staleSeconds;

    @Value("${pipeline.job.heartbeat-interval-ms:30000}")
    private long heartbeatIntervalMs;

    @Value("${pipeline.job.reap-interval-ms:60000}")
    private long reapIntervalMs;

    /** 独立守护调度器：心跳与失联收尾不依赖 Spring 全局单线程调度器。 */
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "pipeline-job-runtime");
        t.setDaemon(true);
        return t;
    });

    /** 最近一次心跳更新失败时刻：DB 抖动/短暂不可用期间暂缓失联收尾，避免把仍存活的作业误判。 */
    private volatile long lastHeartbeatFailureAt = 0L;

    @PostConstruct
    void init() {
        // 配置兜底：心跳间隔至少 5s、失联阈值至少 60s 且不小于 3 个心跳周期
        heartbeatIntervalMs = Math.max(5_000L, heartbeatIntervalMs);
        reapIntervalMs = Math.max(10_000L, reapIntervalMs);
        staleSeconds = Math.max(60L, Math.max(staleSeconds, (heartbeatIntervalMs * 3 / 1000)));
        log.info("[PipelineJob] 作业归属标识: node={}, instance={}, 心跳间隔={}ms, 失联阈值={}s",
                NODE_ID, INSTANCE_ID, heartbeatIntervalMs, staleSeconds);
        scheduler.scheduleWithFixedDelay(this::safeHeartbeat, 0L, heartbeatIntervalMs, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(this::safeReapStale, reapIntervalMs, reapIntervalMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }

    public String nodeId() {
        return NODE_ID;
    }

    public String instanceId() {
        return INSTANCE_ID;
    }

    public long staleSeconds() {
        return staleSeconds;
    }

    /** 心跳是否已过期（null 视为过期）。 */
    public boolean isHeartbeatStale(Timestamp heartbeatAt) {
        return heartbeatAt == null
                || heartbeatAt.getTime() < System.currentTimeMillis() - staleSeconds * 1000L;
    }

    private void safeHeartbeat() {
        try {
            heartbeat();
            lastHeartbeatFailureAt = 0L;
        } catch (Throwable t) {
            lastHeartbeatFailureAt = System.currentTimeMillis();
            log.warn("[PipelineJob] 心跳执行异常（下个周期重试）: {}", t.getMessage());
        }
    }

    private void safeReapStale() {
        try {
            reapStaleJobs();
        } catch (Throwable t) {
            log.warn("[PipelineJob] 失联收尾执行异常（下个周期重试）: {}", t.getMessage());
        }
    }

    /** 续心跳：只更新本实例拥有的**非终态**作业（多活下其它节点的行不动）。 */
    public void heartbeat() {
        jdbcTemplate.update(
                "UPDATE tm_pipeline_async_job SET heartbeat_at = CURRENT_TIMESTAMP " +
                        "WHERE owner_instance = ? AND status IN (" + NON_TERMINAL + ")",
                INSTANCE_ID);
    }

    /** 收尾心跳超时的作业（owner 节点失联）：置 failed 并把仍 LOADING 的任务置 FAILED。 */
    public void reapStaleJobs() {
        // DB 抖动/短暂不可用后，各节点心跳可能一起断档；在恢复后的一个失联窗口内不做收尾，
        // 等本节点心跳先恢复（safeHeartbeat 会清标记），避免把仍存活的作业误判为 owner 失联。
        long failureAt = lastHeartbeatFailureAt;
        if (failureAt > 0 && System.currentTimeMillis() - failureAt < staleSeconds * 1000L) {
            log.debug("[PipelineJob] 最近心跳失败，本轮暂缓失联收尾");
            return;
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT job_id, task_id, owner_node, owner_instance, heartbeat_at FROM tm_pipeline_async_job " +
                        "WHERE status IN (" + NON_TERMINAL + ") AND heartbeat_at IS NOT NULL " +
                        "AND heartbeat_at < CURRENT_TIMESTAMP - make_interval(secs => CAST(? AS double precision))",
                staleSeconds);
        if (rows.isEmpty()) {
            return;
        }
        Set<String> taskIds = new LinkedHashSet<>();
        int cleaned = 0;
        for (Map<String, Object> row : rows) {
            String jobId = String.valueOf(row.get("job_id"));
            String msg = "作业心跳超时（owner 节点失联，最后心跳 " + row.get("heartbeat_at") + "），已判失败";
            int n = jdbcTemplate.update(
                    "UPDATE tm_pipeline_async_job SET status='failed', error_message=?, " +
                            "updated_at=CURRENT_TIMESTAMP, finished_at=CURRENT_TIMESTAMP " +
                            "WHERE job_id=? AND status IN (" + NON_TERMINAL + ")",
                    msg, jobId);
            if (n > 0) {
                cleaned++;
                Object taskId = row.get("task_id");
                if (taskId != null) {
                    taskIds.add(String.valueOf(taskId));
                }
                log.warn("[PipelineJob] 作业 {} 心跳超时（owner={}/{}），已标记失败",
                        jobId, row.get("owner_node"), row.get("owner_instance"));
            }
        }
        markTasksFailed(taskIds, "作业心跳超时（owner 节点失联），已判失败");
        if (cleaned > 0) {
            log.warn("[PipelineJob] 本轮收尾 {} 个心跳超时作业", cleaned);
        }
    }

    /** 把仍停在 LOADING 的任务置 FAILED（幂等，供启动清理与心跳收尾共用）。 */
    public void markTasksFailed(Set<String> taskIds, String reason) {
        for (String taskId : taskIds) {
            try {
                jdbcTemplate.update(
                        "UPDATE tm_instantiation_task SET status='FAILED', error_log=? " +
                                "WHERE id=? AND status='LOADING'",
                        reason, taskId);
            } catch (Exception e) {
                log.warn("[PipelineJob] 任务 {} 状态回写失败: {}", taskId, e.getMessage());
            }
        }
    }

    private static String resolveNodeId() {
        // 优先显式覆盖（compose 下容器 hostname 每次重建都会变，可设 PIPELINE_JOB_NODE_ID 为宿主机名）；
        // K8s StatefulSet 下 HOSTNAME 即 Pod 名，重启保持不变，可直接用于「本机上一进程」判定。
        String host = System.getenv("PIPELINE_JOB_NODE_ID");
        if (host == null || host.isBlank()) {
            host = System.getenv("HOSTNAME");
        }
        if (host == null || host.isBlank()) {
            try {
                host = java.net.InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                host = "unknown-host";
            }
        }
        return host.length() > 120 ? host.substring(0, 120) : host;
    }
}
