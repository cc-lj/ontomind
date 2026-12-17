package com.ontomind.tdb2compact;

import com.ontomind.backup.service.BackupService;
import com.ontomind.common.util.ContainerMemory;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.ontology.service.reasoning.Tdb2TenantManager;
import com.ontomind.ontology.service.reasoning.Tdb2TenantMigration;
import com.ontomind.systemconfig.service.SystemConfigService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * TDB2 压缩整理（compact）服务。
 *
 * <p>TDB2 的 compact 本质是离线的：会重写整库文件、需独占存储（无读者也无写者），
 * 因此流程为「逐库暂停（只关当前压缩的租户、定向 expel 释放文件锁）→ 跑 {@code tdb2.tdbcompact} 子进程
 * → 放行（懒加载重开）」。子进程隔离内存，避免 60G 级压缩在主 JVM 内 OOM。</p>
 *
 * <p>定时/手动压缩逐租户暂停，复用 {@link Tdb2TenantManager#trySuspendTenant(String)} / {@link Tdb2TenantManager#resumeTenant(String)}
 * （只动目标租户自己的连接，其它租户不受影响）；仅迁移前遗留的单库布局才回退 {@code suspendAll()}。
 * 压缩是逻辑无操作（不改图内容），放行时<b>不</b>走 {@code ReasoningService.resumeTdb2AfterRestore()} 里的物化重扫。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class Tdb2CompactService {

    private final Tdb2TenantManager tenantManager;
    private final BackupService backupService;
    private final SystemConfigService systemConfigService;
    /** 判断推理是否在途：compact 要 suspend 租户，必须避开推理窗口（否则会打断在途推理）。 */
    private final ReasoningService reasoningService;

    /** tdb2.tdbcompact 用的 java 可执行文件（空 = 用当前 JVM 的 java.home） */
    @Value("${jena.tdb2.compact.java-home:}")
    private String compactJavaHome;

    /** tdb2.tdbcompact 的 classpath（Docker 下指向解包后的 BOOT-INF/lib 与 classes） */
    @Value("${jena.tdb2.compact.classpath:/app/exploded/BOOT-INF/lib/*:/app/exploded/BOOT-INF/classes}")
    private String compactClasspath;

    /** tdb2.tdbcompact 子进程额外 JVM 参数（堆由 buildTdbcompactCommand 按容器 cgroup 上限自动推导，此处不再写死 -Xmx） */
    @Value("${jena.tdb2.compact.jvm-args:-Xms256m -XX:+UseG1GC}")
    private String compactJvmArgs;

    /** 单个存储位置 compact 的最长等待时间（分钟，默认 360） */
    @Value("${jena.tdb2.compact.timeout-minutes:360}")
    private long compactTimeoutMinutes;

    /** compact 磁盘预检余量：可用空间须 ≥ 需压缩量 + 此余量才放行（默认 1 GiB，防 mmap 页对齐/并发写入）。 */
    @Value("${jena.tdb2.compact.free-space-margin-bytes:1073741824}")
    private long freeSpaceMarginBytes;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tdb2-compact");
        t.setDaemon(true);
        return t;
    });

    /** 当前计划窗口已补跑次数；定时/手动触发时重置。 */
    private final AtomicInteger loadSkipRetryAttempts = new AtomicInteger();
    /** 是否已有一个待执行的补跑任务，避免重复排队。 */
    private final AtomicBoolean loadSkipRetryPending = new AtomicBoolean(false);
    /** 待执行的补跑句柄：新的定时/手动触发已受理时取消它，避免补跑与手动压缩重复跑两轮。 */
    private volatile ScheduledFuture<?> loadSkipRetryFuture;
    /** 补跑调度器（独立守护线程，不受 compact 单线程执行器占用影响）。 */
    private final ScheduledExecutorService retryExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "tdb2-compact-retry");
        t.setDaemon(true);
        return t;
    });

    private volatile CompactStatus status = new CompactStatus();

    /** 实时日志环形缓冲（子进程输出 + 关键进度），供前端轮询展示，最多保留最近 500 行 */
    private final Deque<String> logBuffer = new ArrayDeque<>();
    private static final int MAX_LOG_LINES = 500;

    /** 压缩期间心跳日志间隔（tdbcompact 静默运行，定时打「运行中」避免看起来像卡死）。 */
    private static final long HEARTBEAT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
    /** 子进程存活轮询间隔（主线程不阻塞在 readLine 上，据此实现真超时强杀）。 */
    private static final long POLL_INTERVAL_MS = 1000L;

    @PreDestroy
    public void shutdown() {
        retryExecutor.shutdownNow();
        executor.shutdownNow();
    }

    private void clearLogs() {
        synchronized (logBuffer) {
            logBuffer.clear();
        }
    }

    private void appendLog(String line) {
        if (line == null) {
            return;
        }
        synchronized (logBuffer) {
            logBuffer.addLast(line);
            while (logBuffer.size() > MAX_LOG_LINES) {
                logBuffer.removeFirst();
            }
        }
    }

    private List<String> snapshotLogs() {
        synchronized (logBuffer) {
            return new ArrayList<>(logBuffer);
        }
    }

    /**
     * 触发压缩整理（异步，非阻塞）。手动按钮与定时调度共用同一入口。
     */
    public CompactTriggerResult triggerCompact() {
        // 定时/手动触发 = 新的计划窗口：仅在受理成功时重置补跑预算、取消待执行补跑。
        // 重置必须在提交 doCompact 之前完成，避免 doCompact 已开始跳过并累加次数后才被清零。
        if (!running.compareAndSet(false, true)) {
            return new CompactTriggerResult(false, "已有压缩整理任务进行中");
        }
        loadSkipRetryAttempts.set(0);
        cancelPendingRetry();
        executor.submit(this::doCompact);
        return new CompactTriggerResult(true, null);
    }

    /** 取消待执行的补跑（新的压缩已受理时调用），避免同一计划窗口内压缩两轮。 */
    private void cancelPendingRetry() {
        ScheduledFuture<?> f = loadSkipRetryFuture;
        if (f != null && !f.isDone() && f.cancel(false)) {
            loadSkipRetryFuture = null;
            loadSkipRetryPending.set(false);
            log.info("[TDB2压缩] 已取消待执行的自动补跑（新的压缩已受理）");
        }
    }

    /** 受理一次压缩（不再重置补跑预算，供补跑复用）。 */
    private CompactTriggerResult submitCompactRun() {
        if (!running.compareAndSet(false, true)) {
            return new CompactTriggerResult(false, "已有压缩整理任务进行中");
        }
        executor.submit(this::doCompact);
        return new CompactTriggerResult(true, null);
    }

    /** 查询当前状态与上次结果（附带实时日志快照）。 */
    public CompactStatus getStatus() {
        CompactStatus s = status;
        s.setLogs(snapshotLogs());
        return s;
    }

    /** 备份拷贝回调：在数据集静默期内执行，抛受检异常由调用方（备份流程）统一处理。 */
    @FunctionalInterface
    public interface CopyAction {
        void run() throws Exception;
    }

    /**
     * 供备份流程在打包 TDB2 前调用：在「静默 → compact → 拷贝 → 放行」的同一窗口内完成。
     * 与旧 {@code compactBeforeBackup()}（suspend→compact→resume 后由调用方直拷）相比，
     * 本方法把目录拷贝夹在 compact 之后、resume 之前执行——拷贝发生在全部 Dataset 已关闭、
     * 且新访问被 {@link Tdb2TenantManager#suspendAll()} 阻塞的静默窗口内，消除
     * 「resume 后用户写入重开 Dataset 写 journal → 直拷目录抓到不一致 .jrnl/data」的残留风险。
     *
     * <p>compact 是逻辑无操作（不改图内容），复用 suspend/resume 的静默机制即可，不走物化重扫。</p>
     *
     * @param copyAction 拷贝回调（遍历 /app/tdb2 写入 zip）；其异常（含取消信号、IO）原样向上传播
     */
    public void compactAndCopyWhileSuspended(CopyAction copyAction) throws Exception {
        // 等待进行中的 compact 结束（复用旧 compactBeforeBackup 的互斥语义）
        while (running.get()) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("等待进行中的 TDB2 压缩被中断", e);
            }
        }
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("已有 TDB2 压缩任务进行中，无法执行备份前压缩");
        }
        // 必须在 running 归零之后判断：批量装载（tdbloader）正独占某租户时，suspendAll 关不掉
        // 子进程，紧接着的目录拷贝会与装载写入交叉，得到不一致的备份。宁可让本次备份失败重试。
        if (tenantManager.hasSuspendedTenants()) {
            running.set(false);
            throw new IllegalStateException("批量装载进行中，暂不能备份 TDB2（目录被 tdbloader 独占），请在装载结束后重试");
        }
        // 推理物化在途：备份前压缩会 suspendAll（关闭全部 Dataset、shutdown 租户写线程），
        // 在推理中途执行会打断在途推理。备份失败可重试，打断推理不可逆，宁可直接拒绝。
        if (reasoningService.hasInFlightReasoning()) {
            running.set(false);
            throw new IllegalStateException("推理物化进行中，暂不能备份 TDB2（压缩需暂停全部租户，会打断在途推理），请稍后重试");
        }
        long start = System.currentTimeMillis();
        try {
            List<Path> targets = enumerateTargets();
            long before = sumSize(targets);
            log.info("[TDB2压缩] 开始: 位置={}, 压缩前={}", targets, formatSize(before));

            // 复查：枚举目录 + 统计大小可能耗时数秒，期间可能有推理启动；仍在推理则放弃本次备份
            if (reasoningService.hasInFlightReasoning()) {
                throw new IllegalStateException("推理物化进行中，暂不能备份 TDB2（压缩需暂停全部租户，会打断在途推理），请稍后重试");
            }
            tenantManager.suspendAll();
            List<String> failed = new ArrayList<>();
            try {
                for (Path t : targets) {
                    try {
                        runTdbcompact(t);
                    } catch (Exception e) {
                        // 单个库失败不中断整体：记录失败继续，避免一个坏目录拖垮全部租户的 compact
                        log.error("[TDB2压缩] 单个库 compact 失败（继续下一个）: {} - {}", t, e.getMessage());
                        failed.add(t.getFileName() + ": " + e.getMessage());
                    }
                }
                // 静默期内执行拷贝：此时全部 Dataset 已关闭、新访问被阻塞，快照一致
                copyAction.run();
            } finally {
                tenantManager.resumeAll();
            }

            long after = sumSize(targets);
            long cost = System.currentTimeMillis() - start;
            if (failed.isEmpty()) {
                log.info("[TDB2压缩] 完成: 位置={}, 压缩前={}, 压缩后={}, 回收={}, 耗时={}ms",
                        targets, formatSize(before), formatSize(after),
                        formatReclaimed(before - after), cost);
            } else {
                log.warn("[TDB2压缩] 完成（部分库失败）: 位置={}, 压缩前={}, 压缩后={}, 回收={}, 耗时={}ms, 失败={}",
                        targets, formatSize(before), formatSize(after),
                        formatReclaimed(before - after), cost, String.join("; ", failed));
            }
        } finally {
            running.set(false);
        }
    }

    /** 定时/手动触发的异步 compact 入口（遇备份运行则跳过）。 */
    private void doCompact() {
        try {
            doCompactInternal(true);
        } finally {
            running.set(false);
        }
    }

    /**
     * 因批量装载 / 推理物化在途跳过压缩后安排延迟补跑：间隔与最大次数走系统配置
     * {@code tdb2.compact.retry-delay-minutes}（默认 30）与 {@code tdb2.compact.retry-max-attempts}（默认 8，约 4 小时）；
     * 持续占用更久则放弃本轮，等下一次定时触发（触发时重置次数）。补跑仍走 {@link #submitCompactRun()}，
     * 与手动/定时触发互斥；若补跑时条件仍不满足，doCompactInternal 会再次跳过并重新排队。
     *
     * @param reason 跳过原因（写入日志，便于运维判断是哪类任务占着）
     */
    private void scheduleRetryAfterSkip(String reason) {
        final long delayMinutes = compactRetryDelayMinutes();
        final int maxAttempts = compactRetryMaxAttempts();
        int attempt = loadSkipRetryAttempts.incrementAndGet();
        if (attempt > maxAttempts) {
            String msg = reason + "，补跑已达上限 " + maxAttempts
                    + " 次（约 " + (delayMinutes * maxAttempts / 60) + " 小时），本次不再自动压缩";
            log.warn("[TDB2压缩] {}", msg);
            appendLog("[补跑] " + msg);
            return;
        }
        if (!loadSkipRetryPending.compareAndSet(false, true)) {
            // 已有一次待执行的补跑，避免多次跳过重复排队
            return;
        }
        String msg = reason + "，自动补跑压缩：" + delayMinutes + " 分钟后重试（第 "
                + attempt + "/" + maxAttempts + " 次）";
        log.info("[TDB2压缩] {}", msg);
        appendLog("[补跑] " + msg);
        loadSkipRetryFuture = retryExecutor.schedule(() -> {
            loadSkipRetryFuture = null;
            loadSkipRetryPending.set(false);
            CompactTriggerResult r = submitCompactRun();
            if (!r.isAccepted()) {
                // 补跑时已受理的压缩在跑（手动/定时/备份前压缩）：压缩目标已在进行，
                // 且这些路径在自身跳过时会安排各自的补跑；本次补跑直接让位，
                // 不再排队——否则手动压缩结束后会再重复压一遍大库。
                log.info("[TDB2压缩] 补跑时已有压缩任务在跑（{}），本次补跑让位", r.getReason());
            }
        }, delayMinutes, TimeUnit.MINUTES);
    }

    /** 补跑间隔（分钟，系统配置 {@code tdb2.compact.retry-delay-minutes}，默认 30，clamp [5,1440]）。 */
    private long compactRetryDelayMinutes() {
        int v = systemConfigService.getInt(SystemConfigService.KEY_TDB2_COMPACT_RETRY_DELAY_MINUTES,
                SystemConfigService.DEFAULT_TDB2_COMPACT_RETRY_DELAY_MINUTES);
        return Math.max(5, Math.min(1440, v));
    }

    /** 单次计划窗口最大补跑次数（系统配置 {@code tdb2.compact.retry-max-attempts}，默认 8，clamp [1,48]）。 */
    private int compactRetryMaxAttempts() {
        int v = systemConfigService.getInt(SystemConfigService.KEY_TDB2_COMPACT_RETRY_MAX_ATTEMPTS,
                SystemConfigService.DEFAULT_TDB2_COMPACT_RETRY_MAX_ATTEMPTS);
        return Math.max(1, Math.min(48, v));
    }

    /**
     * 执行 compact 核心流程；{@code skipIfBackupRunning} 为 true 时（定时/手动触发）遇备份运行则跳过，
     * 为 false 时（备份前主动压缩）不跳过。
     */
    private void doCompactInternal(boolean skipIfBackupRunning) {
        long start = System.currentTimeMillis();
        clearLogs();
        CompactStatus s = new CompactStatus();
        s.setRunning(true);
        s.setLastStartedAt(LocalDateTime.now());
        s.setCurrentStep("准备压缩");
        s.setCurrentTargetIndex(0);
        s.setTotalTargets(0);
        status = s;
        try {
            if (skipIfBackupRunning && backupService.isBackupRunning()) {
                s.setEverRun(true);
                s.setLastSuccess(false);
                s.setSkippedReason("备份进行中，跳过本次压缩");
                s.setCurrentStep("已跳过（备份进行中）");
                log.info("[TDB2压缩] 备份进行中，跳过本次压缩");
                appendLog("[跳过] 备份进行中，跳过本次压缩");
                return;
            }

            // 批量装载（tdbloader）正在独占租户：整轮跳过。
            // 装载的索引回放本就吃满磁盘 IOPS，此时 compact 再抢盘会把装载拖慢数倍；
            // 更关键的是避免与装载窗口交叉（装载方 suspend/resume 期间 compact 也去动同一租户）。
            if (tenantManager.hasSuspendedTenants()) {
                s.setEverRun(true);
                s.setLastSuccess(false);
                s.setSkippedReason("批量装载进行中，跳过本次压缩");
                s.setCurrentStep("已跳过（批量装载进行中）");
                log.info("[TDB2压缩] 批量装载进行中，跳过本次压缩");
                appendLog("[跳过] 批量装载进行中，跳过本次压缩");
                // 装载通常会持续几十分钟到数小时：不把当天的压缩直接作废，延迟补跑（有次数上限）
                scheduleRetryAfterSkip("批量装载进行中");
                return;
            }

            List<Path> targets = enumerateTargets();
            s.setTargets(targets.stream().map(Path::toString).collect(Collectors.toList()));
            s.setTotalTargets(targets.size());
            long before = sumSize(targets);
            s.setSizeBeforeBytes(before);
            log.info("[TDB2压缩] 开始: 位置={}, 压缩前={}", s.getTargets(), formatSize(before));
            appendLog("[开始] 待压缩位置 " + targets.size() + " 个，压缩前合计 " + formatSize(before));

            // 逐库顺序压缩，峰值额外占用 = 最大单库新副本 ≤ 最大单库旧大小，按最大单库判（比总量更精确、少误跳过）
            if (!hasEnoughFreeSpace(largestTargetSize(targets))) {
                s.setEverRun(true);
                s.setLastSuccess(false);
                s.setSkippedReason("磁盘可用空间不足，跳过本次压缩");
                s.setCurrentStep("已跳过（磁盘空间不足）");
                appendLog("[跳过] 磁盘可用空间不足，跳过本次压缩");
                return;
            }

            // 逐库暂停 + 压缩：只暂停「当前正在压缩」的租户，其它租户不受影响、继续正常读写。
            // 旧的 suspendAll() 会全局 TDB2.closedown()，把其它租户的 TransactionCoordinator 一并 shutdown，
            // 无谓扩大影响面；改为 trySuspendTenant（定向 TDBInternal.expel 释放单个租户 tdb.lock）。
            // 仅迁移前遗留的「单库挂在 basePath 根目录」布局才回退全量暂停（无租户概念）。
            List<String> failed = new ArrayList<>();
            int idx = 0;
            int processed = 0;
            int busySkipped = 0;
            for (Path t : targets) {
                idx++;
                String tenantId = t.equals(tenantManager.getBasePath()) ? null : t.getFileName().toString();
                // 推理按租户粒度让路：只跳过正在推理的租户，其余租户照常压缩
                // （compact 要 suspend 租户、关闭 Dataset，在推理中途执行会打断在途任务）。
                // tenantId==null 是迁移前遗留的单库布局，没有租户维度，退回全局判断。
                boolean reasoningBusy = tenantId != null
                        ? reasoningService.hasInFlightReasoning(tenantId)
                        : reasoningService.hasInFlightReasoning();
                if (reasoningBusy) {
                    busySkipped++;
                    String msg = "[" + idx + "/" + targets.size() + "] 跳过 " + t.getFileName()
                            + "：推理物化进行中，下次压缩再处理";
                    appendLog(msg);
                    log.info("[TDB2压缩] {}", msg);
                    continue;
                }
                // 抢占式暂停：装载（tdbloader）正在独占该租户时抢占失败 → 跳过本库。
                // 绝不能像旧实现那样「无条件 suspend 再无条件 resume」——中途开始的装载会被 compact 收尾的
                // resume 提前解除独占，装载窗口内 Dataset 被重开去抢 tdb.lock（写操作超时/tdbcompact held by process）。
                if (tenantId != null && !tenantManager.trySuspendTenant(tenantId)) {
                    busySkipped++;
                    String msg = "[" + idx + "/" + targets.size() + "] 跳过 " + t.getFileName()
                            + "：正在批量装载，下次压缩再处理";
                    appendLog(msg);
                    log.info("[TDB2压缩] {}", msg);
                    continue;
                }
                // 抢占成功后的所有可能抛异常的动作都放进 try：sumSize 走 Files.walk 可能抛
                // UncheckedIOException，若在 try 之外抛出，finally 的 resume 不执行，租户会永久停在
                // 「被独占」——之后 compact 永远跳过、批量装载永远等待，直到重启。
                try {
                    processed++;
                    long tBefore = sumSize(List.of(t));
                    s.setCurrentTargetIndex(idx);
                    s.setCurrentTarget(tenantId != null ? tenantId : t.getFileName().toString());
                    s.setCurrentStep("正在压缩 " + idx + "/" + targets.size() + "：" + t.getFileName());
                    appendLog("[" + idx + "/" + targets.size() + "] 开始压缩 " + t + "，压缩前 " + formatSize(tBefore));
                    log.info("[TDB2压缩] [{}/{}] 开始压缩 {}，压缩前 {}", idx, targets.size(), t, formatSize(tBefore));
                    if (tenantId == null) {
                        tenantManager.suspendAll();
                    }
                    runTdbcompact(t, tBefore);
                    long tAfter = sumSize(List.of(t));
                    appendLog("[" + idx + "/" + targets.size() + "] 完成 " + t.getFileName()
                            + "，压缩后 " + formatSize(tAfter) + "，回收 " + formatReclaimed(tBefore - tAfter));
                    log.info("[TDB2压缩] [{}/{}] 完成 {}，压缩后 {}，回收 {}",
                            idx, targets.size(), t.getFileName(), formatSize(tAfter), formatReclaimed(tBefore - tAfter));
                } catch (Exception e) {
                    // 单个库失败不中断整体：记录失败继续下一个，避免一个坏目录拖垮全部租户的 compact
                    log.error("[TDB2压缩] 单个库 compact 失败（继续下一个）: {} - {}", t, e.getMessage());
                    String msg = t.getFileName() + ": " + e.getMessage();
                    failed.add(msg);
                    appendLog("[" + idx + "/" + targets.size() + "] 失败 " + msg);
                } finally {
                    if (tenantId != null) {
                        tenantManager.resumeTenant(tenantId);
                    } else {
                        tenantManager.resumeAll();
                    }
                }
            }

            // 全部租户都被批量装载/推理占用：本轮没有实际压缩，按「跳过」处理并安排补跑（避免当天作废）
            if (processed == 0 && busySkipped > 0) {
                s.setEverRun(true);
                s.setLastSuccess(false);
                s.setSkippedReason("待压缩租户均被批量装载/推理物化占用，跳过本次压缩");
                s.setCurrentStep("已跳过（待压缩租户被占用）");
                log.info("[TDB2压缩] 待压缩租户均被批量装载/推理物化占用，跳过本次压缩");
                appendLog("[跳过] 待压缩租户均被批量装载/推理物化占用，跳过本次压缩");
                scheduleRetryAfterSkip("待压缩租户均被占用");
                return;
            }
            if (busySkipped > 0) {
                // 部分租户被占用、其余已完成：不整轮补跑（补跑会重复压缩已完成的库），跳过的租户留待下次定时压缩
                String msg = busySkipped + " 个租户因批量装载/推理物化跳过，其余租户已完成；跳过的租户留待下次定时压缩";
                log.info("[TDB2压缩] {}", msg);
                appendLog("[跳过] " + msg);
            }

            long after = sumSize(targets);
            s.setSizeAfterBytes(after);
            s.setEverRun(true);
            if (failed.isEmpty()) {
                s.setLastSuccess(true);
                long cost = System.currentTimeMillis() - start;
                s.setCurrentStep("压缩完成");
                log.info("[TDB2压缩] 完成: 位置={}, 压缩前={}, 压缩后={}, 回收={}, 耗时={}ms",
                        s.getTargets(), formatSize(before), formatSize(after),
                        formatReclaimed(before - after), cost);
                appendLog("[完成] 压缩后合计 " + formatSize(after) + "，回收 " + formatReclaimed(before - after)
                        + "，耗时 " + cost + "ms");
            } else {
                s.setLastSuccess(false);
                s.setLastError("部分库 compact 失败（" + failed.size() + "/" + targets.size() + "）: " + String.join("; ", failed));
                s.setCurrentStep("部分失败");
                log.warn("[TDB2压缩] 部分库 compact 失败: {}", s.getLastError());
                appendLog("[结束] 部分库失败（" + failed.size() + "/" + targets.size() + "）");
            }
        } catch (Exception e) {
            s.setEverRun(true);
            s.setLastSuccess(false);
            s.setLastError(e.getMessage());
            s.setCurrentStep("压缩异常");
            log.error("[TDB2压缩] 失败: {}", e.getMessage(), e);
            appendLog("[异常] " + e.getMessage());
        } finally {
            s.setLastDurationMs(System.currentTimeMillis() - start);
            s.setLastFinishedAt(LocalDateTime.now());
            s.setRunning(false);
            s.setLogs(snapshotLogs());
            status = s;
        }
    }

    /** TDB2 数据目录名模式：container 下按版本号递增的 Data-NNNN 子目录（如 Data-0001）。 */
    private static final Pattern DATA_DIR = Pattern.compile("Data-\\d+");

    /**
     * 枚举需要压缩的存储位置（TDB2 container），自动识别两种布局：
     * <ul>
     *   <li>迁移后（多租户）：每租户一个 container {@code basePath/{tenantId}/}；</li>
     *   <li>迁移前（单库）：basePath 本身就是 container。</li>
     * </ul>
     * <p>container 的判定依据是「目录下存在 Data-NNNN 子目录」，与 {@code DatabaseOps.findStorageLocation}
     * 的扫描规则一致。不能按文件名判定——TDB2 的节点表/索引（{@code nodes.dat}、{@code nodes.idn} 及
     * GSPO/SPOG 等三元组索引）都分布在 Data-NNNN 分段子目录内，container 根目录下没有稳定的数据文件可判。
     * 旧代码判 {@code nodeTable.dat} 是 TDB1 遗留的错误文件名，永远判不到而误判为 false，一路落到兜底
     * {@code basePath}，多租户场景就会把父目录当库去 compact。</p>
     */
    private List<Path> enumerateTargets() {
        List<Path> targets = new ArrayList<>();
        Path base = tenantManager.getBasePath();
        // 迁移后：每个租户子目录若为 container 则纳入。
        for (String tenant : tenantManager.listTenantsOnDisk()) {
            Path p = base.resolve(tenant);
            if (isTdb2Container(p)) {
                targets.add(p);
            } else {
                log.info("[TDB2压缩] 跳过非 TDB2 container 目录: {}", p);
            }
        }
        // 迁移前（无迁移标记）：basePath 本身若为 container（其下直接有 Data-NNNN）则纳入。
        // 迁移后（标记存在）不压 basePath：即便其下遗留 Data-NNNN（历史归档 bug 残留的死段），
        // 压父目录会让 compact 把整个 /app/tdb2 当库压，产生锁冲突（held by process 1）与压缩后体积不减反增。
        if (!Files.exists(base.resolve(Tdb2TenantMigration.MARKER)) && isTdb2Container(base)) {
            targets.add(base);
        }
        return targets;
    }

    /** 判断目录是否为 TDB2 container（其下存在 Data-NNNN 子目录）。 */
    private boolean isTdb2Container(Path dir) {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.anyMatch(p -> Files.isDirectory(p) && DATA_DIR.matcher(p.getFileName().toString()).matches());
        } catch (IOException e) {
            log.warn("[TDB2压缩] 扫描目录失败 {}: {}", dir, e.getMessage());
            return false;
        }
    }

    /** 统计一组目录的总字节数（仅常规文件，stat 不读内容）。 */
    private long sumSize(List<Path> targets) {
        long total = 0;
        for (Path t : targets) {
            if (!Files.isDirectory(t)) {
                continue;
            }
            try (Stream<Path> stream = Files.walk(t)) {
                total += stream.filter(Files::isRegularFile).mapToLong(p -> {
                    try {
                        return Files.size(p);
                    } catch (IOException e) {
                        return 0L;
                    }
                }).sum();
            } catch (IOException e) {
                log.warn("[TDB2压缩] 统计大小失败 {}: {}", t, e.getMessage());
            }
        }
        return total;
    }

    /** 目标列表中最大单库的字节数（compact 逐库顺序执行，峰值额外占用取决于最大单库而非总量）。 */
    private long largestTargetSize(List<Path> targets) {
        long max = 0;
        for (Path t : targets) {
            max = Math.max(max, sumSize(List.of(t)));
        }
        return max;
    }

    /**
     * 磁盘空间预检：compact 是「先写全新副本、再删旧 Data-NNNN」，且逐库顺序执行，
     * 峰值额外占用 = 最大单库的新副本 ≤ 最大单库旧大小，故按「需压缩量 + 余量」判。
     * 可用空间不足时返回 false（调用方跳过并告警），避免 tdbcompact 跑到一半因 mmap 写不进去
     * 崩成 {@code InternalError: a fault occurred in an unsafe memory access operation}（SIGBUS）。
     */
    private boolean hasEnoughFreeSpace(long requiredBytes) {
        long usable;
        try {
            usable = Files.getFileStore(tenantManager.getBasePath()).getUsableSpace();
        } catch (IOException e) {
            // 预检拿不到可用空间时放行，交给 tdbcompact 自己去撞（不因预检本身失败而阻塞压缩）
            log.warn("[TDB2压缩] 磁盘空间预检失败（放行压缩）: {}", e.getMessage());
            return true;
        }
        if (usable <= 0) {
            // 文件系统未报告可用空间（0 或负），视为未知，放行
            log.warn("[TDB2压缩] 磁盘可用空间未知（getUsableSpace={}），放行压缩", usable);
            return true;
        }
        // 新副本只会 ≤ 旧数据（compact 只删死三元组不增），故 required = 需压缩量 + 余量即为充分条件。
        // 余量取 max(预检余量, 看门狗下限)：确保峰值过后剩余空间仍 ≥ 看门狗下限，否则压到一半会被看门狗立即中止，
        // 与其「开始后即中止」，不如预检阶段直接跳过。
        long floorBytes = resolveMidflightFloorBytes();
        long margin = Math.max(freeSpaceMarginBytes, floorBytes);
        long required = requiredBytes + margin;
        if (usable < required) {
            log.warn("[TDB2压缩] 磁盘可用空间不足，跳过压缩: 可用 {} < 需要 {}（需压缩 {} + 余量 {}）",
                    formatSize(usable), formatSize(required), formatSize(requiredBytes), formatSize(margin));
            return false;
        }
        return true;
    }

    /** 返回目录所在文件系统的可用空间（字节）；取不到时返回 -1（调用方据此跳过检查）。 */
    private long usableSpaceOf(Path dir) {
        try {
            return Files.getFileStore(dir).getUsableSpace();
        } catch (IOException e) {
            return -1L;
        }
    }

    /** 解析运行中磁盘看门狗安全下限（字节）：读系统配置（单位 GiB，默认 5），换算成字节。 */
    private long resolveMidflightFloorBytes() {
        int gib = systemConfigService.getInt(
                SystemConfigService.KEY_TDB2_COMPACT_MIDFLIGHT_FREE_SPACE_FLOOR_GIB,
                SystemConfigService.DEFAULT_TDB2_COMPACT_MIDFLIGHT_FREE_SPACE_FLOOR_GIB);
        return gib * 1024L * 1024L * 1024L;
    }

    /** 派生 java 子进程跑 {@code tdb2.tdbcompact --loc <dir>}，捕获输出、心跳日志、真超时强杀、非 0 退出抛异常（附输出）。 */
    private void runTdbcompact(Path dir) throws Exception {
        runTdbcompact(dir, sumSize(List.of(dir)));
    }

    /**
     * @param sizeStart 压缩前基线（字节），子进程新副本增长量据此计算；由调用方（主循环）算好，
     *                  避免重复全量 walk 目录，并保证「压缩前」展示值与心跳基线一致。
     */
    private void runTdbcompact(Path dir, long sizeStart) throws Exception {
        if (!Files.isDirectory(dir)) {
            log.info("[TDB2压缩] 跳过不存在的目录: {}", dir);
            return;
        }
        long floorBytes = resolveMidflightFloorBytes();
        List<String> cmd = buildTdbcompactCommand(dir);
        log.info("[TDB2压缩] 执行: {}", String.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();

        // stdout 放独立线程 drain：主线程用轮询 isAlive() 实现真超时，避免「阻塞在 readLine 上、waitFor(timeout) 永远到不了」。
        // tdbcompact 本身静默（只在最后打印 Compacted in Xs），故另加心跳日志，防止大库长时间无输出被误判卡死。
        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    output.append(line).append('\n');
                    if (!line.isBlank()) {
                        appendLog("    " + line);
                    }
                }
            } catch (IOException e) {
                // 进程被杀或流关闭时忽略，退出码在主线程统一判定
            }
        }, "tdbcompact-stdout-" + dir.getFileName());
        reader.setDaemon(true);
        reader.start();

        long timeoutMillis = TimeUnit.MINUTES.toMillis(compactTimeoutMinutes);
        long startNanos = System.nanoTime();
        long nextHeartbeatNanos = startNanos + HEARTBEAT_INTERVAL_NANOS;
        while (process.isAlive()) {
            long nowNanos = System.nanoTime();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(nowNanos - startNanos);
            if (elapsedMillis > timeoutMillis) {
                process.destroyForcibly();
                throw new RuntimeException("tdb2.tdbcompact 超时（>" + compactTimeoutMinutes + " 分钟）: " + dir);
            }
            // 运行中磁盘看门狗：compact 峰值叠加并发写入（其它容器/备份）可能把盘写满，可用空间跌破下限即中止，
            // 宁可留下未完成的新 Data-NNNN 段（旧段仍是活库，数据不受损），也不让磁盘到 100% 拖垮 Postgres 等其它服务。
            long usable = usableSpaceOf(dir);
            if (usable > 0 && usable < floorBytes) {
                process.destroyForcibly();
                throw new RuntimeException("压缩运行中磁盘可用空间不足（可用 " + formatSize(usable) + " < 安全下限 "
                        + formatSize(floorBytes) + "），已中止压缩防止把盘写满: " + dir);
            }
            if (nowNanos >= nextHeartbeatNanos) {
                long grown = -1;
                try {
                    grown = sumSize(List.of(dir)) - sizeStart;
                } catch (RuntimeException e) {
                    // 压缩收尾删旧 Data-NNNN 时扫描可能撞上文件被删，忽略本次进度
                }
                String line = grown >= 0
                        ? String.format("    运行中，已耗时 %s，目录已增长 %s", formatDuration(elapsedMillis), formatSize(grown))
                        : String.format("    运行中，已耗时 %s", formatDuration(elapsedMillis));
                appendLog(line);
                log.info("[TDB2压缩] {} {}", dir, line.strip());
                nextHeartbeatNanos = nowNanos + HEARTBEAT_INTERVAL_NANOS;
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        process.waitFor();   // 已退出，立即返回并拿到退出码
        reader.join(10_000); // 等 stdout drain 完，确保 output 完整再判退出码/输出

        if (process.exitValue() != 0) {
            // 带上子进程输出，避免只看到「退出码 1」却看不到真实原因（如非法 TDB2 库/classpath 缺失）
            String out = output.length() > 0 ? output.toString().strip() : "(无输出)";
            throw new RuntimeException("tdb2.tdbcompact 退出码 " + process.exitValue() + ": " + dir + "，输出: " + out);
        }
        if (output.length() > 0) {
            log.info("[TDB2压缩] {} 输出: {}", dir, output.toString().strip());
        }
    }

    /** 组装 tdbcompact 子进程命令：java [jvmArgs] -cp <cp> tdb2.tdbcompact --loc <dir> --deleteOld。 */
    private List<String> buildTdbcompactCommand(Path dir) {
        // --deleteOld：TDB2 的 compact 本质是「把活三元组复制到新 Data-NNNN 目录并切换」，旧 Data-NNNN 默认保留。
        // 不传 --deleteOld 会留下旧目录，sumSize 把新旧一并计入 → 出现「压缩后体积不减反增」。
        List<String> cmd = new ArrayList<>();
        cmd.add(resolveJavaBin());
        if (compactJvmArgs != null && !compactJvmArgs.isBlank()) {
            Stream.of(compactJvmArgs.trim().split("\\s+"))
                    .filter(s -> !s.isEmpty())
                    .forEach(cmd::add);
        }
        // 堆按「容器 cgroup 上限 + 当前 MemAvailable」自动推导（与 tdbloader 同一套逻辑），追加 -Xmx 覆盖 jvm-args 里可能的 -Xmx
        int heapGb = ContainerMemory.deriveChildHeapGb();
        log.info("[TDB2压缩] 子进程堆自动推导 → -Xmx{}g（容器上限 {}，当前 MemAvailable {}，预留 {}）",
                heapGb, ContainerMemory.limitBytes(), ContainerMemory.availableBytes(),
                ContainerMemory.childReserveBytes());
        cmd.add("-Xmx" + heapGb + "g");
        cmd.add("-cp");
        cmd.add(compactClasspath);
        cmd.add("tdb2.tdbcompact");
        cmd.add("--loc");
        cmd.add(dir.toString());
        cmd.add("--deleteOld");
        return cmd;
    }

    private String resolveJavaBin() {
        if (compactJavaHome != null && !compactJavaHome.isBlank()) {
            return Paths.get(compactJavaHome, "bin", "java").toString();
        }
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isBlank()) {
            Path p = Paths.get(javaHome, "bin", "java");
            if (Files.exists(p)) {
                return p.toString();
            }
        }
        return "java";
    }

    private String formatSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format("%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format("%.1f MB", mb);
        }
        return String.format("%.2f GB", mb / 1024.0);
    }

    /** 回收量展示：compact 的新 Data-NNNN 段可能比旧段大几字节（文件头/元数据差异），负值按无回收展示，避免日志出现「回收 -6 B」误导。 */
    private String formatReclaimed(long reclaimedBytes) {
        if (reclaimedBytes <= 0) {
            return "无回收";
        }
        return formatSize(reclaimedBytes);
    }

    /** 毫秒时长 → 人类可读（用于心跳日志）。 */
    private String formatDuration(long millis) {
        long s = millis / 1000;
        if (s < 60) {
            return s + "s";
        }
        long m = s / 60;
        if (m < 60) {
            return m + "m" + (s % 60) + "s";
        }
        return (m / 60) + "h" + (m % 60) + "m";
    }
}
