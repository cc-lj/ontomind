package com.ontomind.ontology.service.reasoning;

import org.apache.jena.dboe.base.file.Location;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.ReadWrite;
import org.apache.jena.tdb2.TDB2;
import org.apache.jena.tdb2.TDB2Factory;
import org.apache.jena.tdb2.params.StoreParams;
import org.apache.jena.tdb2.params.StoreParamsCodec;
import org.apache.jena.tdb2.sys.TDBInternal;
import com.ontomind.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 多租户 TDB2 数据集管理器。
 *
 * <p>取代 ReasoningService 中原来的单例 {@code volatile Dataset tdb2Dataset}，
 * 按租户拆分为独立 Dataset：{@code storage/tdb2/{tenantId}/}。每个租户的 Dataset
 * 拥有一个专用的单写线程（{@link TenantDataset#writer}），所有写操作统一提交到该线程
 * 串行执行——TDB2 是 MRSW 单写者模型且事务状态线程绑定，把「begin→写→commit/abort→end」
 * 收敛到同一线程，从根上消除跨线程交叉 begin/end 导致的
 * {@code Write transaction with no commit() or abort() before end()} 事务错乱。</p>
 *
 * <p>读写语义：
 * <ul>
 *   <li>读：直接 {@link #getDataset(String)} 拿 Dataset 后 {@code begin(READ)}（MRSW 多读）；</li>
 *   <li>写：{@link #submitWrite(String, Callable)} 提交到租户写线程串行执行；</li>
 *   <li>简写：{@link #inWrite(String, Function)} 自动包裹 begin/commit/abort/end。</li>
 * </ul>
 */
@Component
public class Tdb2TenantManager {

    private static final Logger log = LoggerFactory.getLogger(Tdb2TenantManager.class);

    /** 系统默认租户 ID，历史数据/未绑定租户的数据统一落到该租户 */
    public static final String DEFAULT_TENANT = "default";

    /** TDB2 分段数据目录名模式（Data-NNNN），属存储段而非租户目录，扫描租户时须排除。 */
    private static final Pattern DATA_DIR = Pattern.compile("Data-\\d+");

    /** 数据集根目录（如 ./storage/tdb2），每个租户在此下建独立子目录 */
    private final Path basePath;

    /** tenantId → 租户数据集（懒加载，首次访问时打开） */
    private final Map<String, TenantDataset> tenants = new ConcurrentHashMap<>();

    /** 正在删除中的租户：删除期间阻止 getTenant 经 computeIfAbsent 重开，避免目录被重建出僵尸租户。 */
    private final Set<String> dropping = ConcurrentHashMap.newKeySet();

    /** 正在被离线工具（tdbloader）独占的租户：暂停期间阻止 getTenant 重开，其它租户不受影响。 */
    private final Set<String> suspended = ConcurrentHashMap.newKeySet();

    /** 恢复期间协调：suspend 后阻塞新访问，resume 后放行（复刻原单例 tdb2RestoreMonitor 语义） */
    private final Object restoreMonitor = new Object();
    private volatile boolean restoring = false;

    /**
     * 新建/自愈租户数据集时写入的 quad 索引集合：固定 Jena 默认 6 个。
     * <p>不能裁剪：建库侧 {@code TDB2StorageBuilder.buildQuadTable} 只接受 4/6 个；批量装载侧
     * {@code tdb2.tdbloader} 的 phased/parallel/light 计划硬编码按这 6 个索引回放，缺 POSG/OSPG
     * 会在装载完数据后抛 {@code No such index: POSG}。</p>
     */
    private static final String[] QUAD_INDEXES_DEFAULT = {"GSPO", "GPOS", "GOSP", "SPOG", "POSG", "OSPG"};

    public Tdb2TenantManager(@Value("${jena.tdb2.storage-path:./storage/tdb2}") String baseStoragePath) {
        this.basePath = Paths.get(baseStoragePath);
    }

    /**
     * 启动清理 stale {@code tdb.lock}（切主/崩溃后残留的文件锁，P1 主备关键）。
     *
     * <p>Jena TDB2 的 tdb.lock 是 JVM 文件锁：进程崩溃时 OS 释放锁，但 tdb.lock 标记文件残留，
     * 下次 {@code connectDataset} 报「held by process N」拒绝打开。主备方案下 standby 启动
     * （primary 已 scale=0）须先清掉这些 stale 锁再打开任何租户。按租户遍历（含 default），
     * 不是只清根目录（§6.4 约束）。</p>
     *
     * <p>安全判据：用 {@link FileChannel#tryLock()} 探测——能拿到排它锁说明无活进程持有
     * （stale，可删）；拿不到（返回 null / OverlappingFileLockException）说明有活进程持有，
     * 跳过不删，避免误删正在写库的 primary 的锁。</p>
     */
    @PostConstruct
    public void cleanupStaleLocks() {
        // 启动时本 JVM 连接缓存为空，closedown 是保险性的 no-op；复用 suspendAll 的强制清缓存经验。
        TDB2.closedown();
        Set<Path> lockCandidates = new LinkedHashSet<>();
        lockCandidates.add(basePath.resolve("tdb.lock"));   // 兜底：旧单库直接挂在根目录的锁
        for (String tenantId : listTenantsOnDisk()) {
            lockCandidates.add(basePath.resolve(tenantId).resolve("tdb.lock"));
        }
        for (Path lockFile : lockCandidates) {
            if (!Files.isRegularFile(lockFile)) {
                continue;
            }
            if (isStaleLock(lockFile)) {
                try {
                    Files.deleteIfExists(lockFile);
                    log.info("已清理 stale TDB2 锁: {}", lockFile);
                } catch (IOException e) {
                    log.warn("清理 stale TDB2 锁失败（将尝试继续打开）: {} — {}", lockFile, e.getMessage());
                }
            } else {
                log.warn("tdb.lock 被活进程持有，跳过清理（可能仍有 writer 存活）: {}", lockFile);
            }
        }
    }

    /** 探测 tdb.lock 是否 stale：tryLock 成功=无活进程持有（stale），失败/异常=有活进程持有。 */
    private boolean isStaleLock(Path lockFile) {
        try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
            try (FileLock ignored = ch.tryLock()) {
                return ignored != null;   // 拿到排它锁 → 无活持有者 → stale
            }
        } catch (OverlappingFileLockException e) {
            return false;   // 本 JVM 已持有 → 有活持有者
        } catch (IOException e) {
            // 打开失败（权限/被删等）→ 不确定，保守视为有持有者，跳过
            log.warn("探测 tdb.lock 失败: {} — {}", lockFile, e.getMessage());
            return false;
        }
    }

    /** 数据集根目录路径（迁移组件判断旧单库数据所在位置用） */
    public Path getBasePath() {
        return basePath;
    }

    /**
     * 指定租户的 TDB2 存储目录（供离线 tdb2.tdbloader 子进程 {@code --loc} 使用）。
     * 目录不存在时由子进程创建；tenantId 经 {@link #sanitize} 消毒，杜绝路径穿越。
     */
    public Path getTenantPath(String tenantId) {
        return basePath.resolve(sanitize(tenantId));
    }

    /** 单个租户的数据集封装：Dataset + 专用单写线程 + 存储路径 */
    static final class TenantDataset {
        final String tenantId;
        final Path path;
        final Dataset dataset;
        final ExecutorService writer;

        TenantDataset(String tenantId, Path path, Dataset dataset, ExecutorService writer) {
            this.tenantId = tenantId;
            this.path = path;
            this.dataset = dataset;
            this.writer = writer;
        }
    }

    // ==================== 访问 ====================

    /**
     * 获取指定租户的 Dataset（懒加载：不存在则创建目录并打开）。
     * 返回的 Dataset 仅供 READ 或由 {@link #submitWrite} 内部使用，
     * 调用方不要直接在其上做写事务。
     */
    public Dataset getDataset(String tenantId) {
        return getTenant(tenantId).dataset;
    }

    /** 列出当前已打开（或已创建）的租户 ID */
    public Set<String> listTenantIds() {
        return Set.copyOf(tenants.keySet());
    }

    /**
     * 列出磁盘上已存在的租户目录（用于启动时遍历各租户恢复推理状态）。
     * 排除归档目录 {@code .legacy-backup-*} 与标记文件，只返回合法的租户子目录名。
     */
    public Set<String> listTenantsOnDisk() {
        if (!Files.isDirectory(basePath)) {
            return Set.of();
        }
        try (var stream = Files.list(basePath)) {
            return stream
                    .filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> !name.startsWith(".legacy-backup-"))
                    .filter(name -> !name.startsWith("."))
                    .filter(name -> !DATA_DIR.matcher(name).matches())
                    .collect(java.util.stream.Collectors.toSet());
        } catch (IOException e) {
            log.warn("扫描租户目录失败: {}", e.getMessage());
            return Set.of();
        }
    }

    /**
     * 只读探测各租户（含根目录兜底）的 {@code tdb.lock} 状态，供 HA 状态接口展示。
     *
     * <p>绝不删除、绝不打开 Dataset——只用 {@link #isStaleLock(Path)} 的 tryLock 探测：
     * 「stale」= 无活进程持有（切主前可安全清理）；「held」= 有活进程持有（本 JVM 或他人正在写库）。
     * 本 JVM 已持有锁时 tryLock 抛 {@code OverlappingFileLockException}，被 isStaleLock 归为 held。</p>
     *
     * @return 键为租户 ID（根目录锁记作 "root"），值为 {@code "stale"} 或 {@code "held"}；无锁文件则不出现。
     */
    public Map<String, String> probeLockStatus() {
        Map<String, String> status = new LinkedHashMap<>();
        Set<Path> lockFiles = new LinkedHashSet<>();
        lockFiles.add(basePath.resolve("tdb.lock"));
        for (String tenantId : listTenantsOnDisk()) {
            lockFiles.add(basePath.resolve(tenantId).resolve("tdb.lock"));
        }
        for (Path lockFile : lockFiles) {
            if (!Files.isRegularFile(lockFile)) {
                continue;
            }
            String key = lockFile.getParent().equals(basePath)
                    ? "root"
                    : lockFile.getParent().getFileName().toString();
            status.put(key, isStaleLock(lockFile) ? "stale" : "held");
        }
        return status;
    }

    // ==================== 写队列（方案4） ====================

    /**
     * 将写任务提交到租户的单写线程串行执行，调用方阻塞等待结果。
     * task 内自行完成 begin/commit/abort/end 的完整事务生命周期（全部在同一写线程上）。
     */
    public <T> T submitWrite(String tenantId, Callable<T> task) {
        TenantDataset td = getTenant(tenantId);
        Future<T> future = td.writer.submit(task);
        return await(tenantId, future, 0);
    }

    /**
     * 带超时的写任务提交：与 {@link #submitWrite(String, Callable)} 相同，但在 {@code timeoutSeconds} 秒内
     * 未拿到结果即抛 {@link IllegalStateException}，避免删除/清空等操作在单写队列或 MRSW 写锁上无限期阻塞。
     * <p>
     * 超时后任务仍在写线程后台继续（单写线程串行、TDB2 事务不中断，故不 cancel 任务），
     * 调用方拿到异常即可快速失败并提示用户稍后重试；后续重试会因数据已被后台清空而快速命中空图跳过。
     */
    public <T> T submitWrite(String tenantId, Callable<T> task, long timeoutSeconds) {
        TenantDataset td = getTenant(tenantId);
        Future<T> future = td.writer.submit(task);
        return await(tenantId, future, timeoutSeconds);
    }

    /** 等待写任务结果；timeoutSeconds<=0 表示无限等待（保持旧 submitWrite 语义）。 */
    private <T> T await(String tenantId, Future<T> future, long timeoutSeconds) {
        try {
            return timeoutSeconds <= 0 ? future.get() : future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IllegalStateException("租户 " + tenantId + " 的 TDB2 写操作超时（" + timeoutSeconds + "s），"
                    + "可能正被其他写/读事务占用写锁，请稍后重试", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("租户 " + tenantId + " 写操作失败: " + cause.getMessage(), cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("租户 " + tenantId + " 写操作被中断", e);
        }
    }

    /**
     * 在租户 Dataset 的单个写事务中执行 body，自动处理 begin/commit/abort/end。
     * 适用于单事务内完成的写操作；需要中途分批提交的批量写（如超大 TTL 流式加载）
     * 请用 {@link #submitWrite} 自行管理多个事务。
     */
    public <T> T inWrite(String tenantId, Function<Dataset, T> body) {
        return inWrite(tenantId, body, 0);
    }

    /**
     * 带超时的单写事务：与 {@link #inWrite(String, Function)} 相同，但 {@code timeoutSeconds} 秒内
     * 未拿到结果即抛 {@link IllegalStateException}。用于「本应毫秒级完成」的元数据小写（如 Pellet 物化标记），
     * 避免写锁被长读事务占住时在 MRSW 写锁上无限期阻塞、并连带吊住持有推理锁的调用线程。
     * timeoutSeconds&lt;=0 表示无限等待（保持旧 inWrite 语义）。
     */
    public <T> T inWrite(String tenantId, Function<Dataset, T> body, long timeoutSeconds) {
        return submitWrite(tenantId, () -> {
            Dataset ds = getDataset(tenantId);
            ds.begin(ReadWrite.WRITE);
            try {
                T result = body.apply(ds);
                ds.commit();
                return result;
            } finally {
                quietAbortAndEnd(ds, "inWrite");
            }
        }, timeoutSeconds);
    }

    /**
     * 安全收尾一个可能处于未提交/未回滚状态的写事务（供 inWrite 的 finally 使用）。
     * <p>
     * abort()/end() 本身也可能抛异常（典型如磁盘满写不进 abort 记录），若放任其抛出，
     * 会把真正的根因（如 {@code No space left on device}）替换成
     * {@code Write transaction with no commit() or abort() before end() - forced abort}
     * 的误导信息。故这里只记日志、绝不回吞原始异常。
     */
    private void quietAbortAndEnd(Dataset ds, String ctx) {
        try {
            if (ds.isInTransaction()) {
                ds.abort();
            }
        } catch (RuntimeException abortEx) {
            log.warn("[{}] TDB2事务abort失败(忽略): {}", ctx, abortEx.getMessage());
        }
        try {
            ds.end();
        } catch (RuntimeException endEx) {
            log.warn("[{}] TDB2事务end失败(忽略): {}", ctx, endEx.getMessage());
        }
    }

    // ==================== 租户生命周期 ====================

    /** 新建租户：创建目录并打开 Dataset（对应「新建租户 = 建 dataset」）。幂等。 */
    public void createTenant(String tenantId) {
        getTenant(tenantId);
        log.info("TDB2 租户数据集已创建: {} (路径 {})", tenantId, getTenant(tenantId).path);
    }

    /** 删除租户：关闭并移除 Dataset，删除磁盘目录（不保证幂等，调用前应确保已清理图数据）。 */
    public void dropTenant(String tenantId) {
        String id = sanitize(tenantId);
        // 标记「删除中」：getTenant 命中即抛，避免删除窗口内并发访问经 computeIfAbsent 重开目录。
        dropping.add(id);
        try {
            TenantDataset td = tenants.remove(id);
            if (td != null) {
                expelTenantConnection(td);
                closeTenant(td);
            }
            deleteRecursively(basePath.resolve(id));
            log.info("TDB2 租户数据集已删除: {}", id);
        } finally {
            dropping.remove(id);
        }
    }

    /**
     * 只释放<b>被删租户自己</b>的 TDB 连接（关 TransactionCoordinator + 释放 tdb.lock 与文件句柄），
     * 让后续 {@code deleteRecursively} 能真正回收磁盘。
     *
     * <p>旧实现在此处调用全局 {@link TDB2#closedown()}，它经 {@code StoreConnection.internalReset()}
     * 对<b>所有</b>缓存的 location 逐一执行 {@code DatasetGraphTDB.shutdown()}——其中包含仍留在
     * {@code tenants} 缓存里的其它租户。那些租户的 Dataset 还挂在 map 上，但底层 TransactionCoordinator
     * 已被 shutdown，下一次 {@code begin()} 就抛「TransactionCoordinator has been shutdown」，
     * 且因 {@link #getTenant} 走 {@code computeIfAbsent}（命中缓存不会重开）而永远不自愈，直到重启。
     * 故这里改为按 DatasetGraph 定向 {@code TDBInternal.expel(dsg, true)}，只动当前租户。</p>
     *
     * <p>用 force=true：删租户是管理操作，租户数据即将整体删除，允许对在途读事务强制关闭
     * （其查询失败可接受），换取文件句柄确定释放、目录可删；非 force 在 {@code countActive()>0}
     * 时会抛 {@code TransactionException} 留下句柄残留。</p>
     */
    private void expelTenantConnection(TenantDataset td) {
        try {
            TDBInternal.expel(td.dataset.asDatasetGraph(), true);
        } catch (Exception e) {
            // expel 失败仅记告警：目录已从 tenants 移除，不再有新访问，最多残留文件句柄待 GC/重启回收，
            // 绝不因此拖垮删除流程，更不影响其它租户。
            log.warn("expel 租户 {} 的 TDB 连接失败（目录删除可能残留文件句柄）: {}", td.tenantId, e.getMessage());
        }
    }

    // ==================== 恢复协调（备份/恢复用） ====================

    /** 恢复前暂停全部租户：关闭所有 Dataset 释放文件锁，阻塞新访问。 */
    public void suspendAll() {
        synchronized (restoreMonitor) {
            restoring = true;
        }
        // 给在途毫秒级事务 2s 裕量自然结束，再统一关闭，避免关闭瞬间有线程在 begin 上踩到已关闭的 Dataset
        try {
            Thread.sleep(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (TenantDataset td : tenants.values()) {
            closeTenant(td);
        }
        tenants.clear();
        // Dataset.close() 在 Jena 5.x 经 DatasetGraphSwitchable 不会 expel 底层 DatabaseConnection，
        // 导致 tdb.lock 残留、compact 子进程报「held by process」。这里强制清空 TDB2 全局连接缓存、
        // 释放全部文件锁；compact/恢复完成后租户按需懒加载重开。
        TDB2.closedown();
    }

    /** 恢复完成后放行访问（各租户 Dataset 按需懒加载重开）。 */
    public void resumeAll() {
        synchronized (restoreMonitor) {
            restoring = false;
            restoreMonitor.notifyAll();
        }
    }

    /**
     * 抢占并暂停<b>单个</b>租户：关闭其 Dataset 并定向 expel 底层连接（释放 tdb.lock 与文件句柄），
     * 供离线 tdb2.tdbloader / tdb2.tdbcompact 子进程独占该租户目录。其它租户完全不受影响，继续正常读写。
     *
     * <p>与 {@link #suspendAll()}（全量 + {@code TDB2.closedown()}）不同：这里只动目标租户自己的连接，
     * 走 {@link #expelTenantConnection} 的 {@code TDBInternal.expel(dsg, true)} 定向释放，
     * 绝不触碰其它租户的 TransactionCoordinator（见 [[tdb2-global-closedown-breaks-other-tenants]]）。</p>
     *
     * <p>先加 {@code suspended} 标记再 remove：阻止 {@code getTenant} 经 {@code computeIfAbsent} 重开目录，
     * 避免暂停窗口内并发访问重新打开 Dataset、重新抢到文件锁与子进程冲突。</p>
     *
     * <p>关键语义：抢占失败时<b>不</b>关闭 Dataset、<b>不</b>改动任何状态，调用方据此跳过或等待。
     * 旧实现无条件 {@code suspended.add}，compact 在装载期间重复调用不会报错，而它收尾时的
     * {@link #resumeTenant(String)} 会把装载方的 suspended 标记一并清掉，导致装载窗口内 Dataset 被重新打开、
     * 与 tdbloader 抢 tdb.lock。改为「先抢占成功才暂停、释放方必须是自己抢到的」后，两个离线工具自然互斥。</p>
     *
     * @return true=已成功暂停（调用方持有独占权，须负责 resume）；false=已被其它离线任务占用
     */
    public boolean trySuspendTenant(String tenantId) {
        String id = sanitize(tenantId);
        if (!suspended.add(id)) {
            return false;
        }
        TenantDataset td = tenants.remove(id);
        if (td != null) {
            expelTenantConnection(td);
            closeTenant(td);
        }
        log.info("TDB2 租户数据集已暂停（供离线批量装载/压缩独占）: {}", id);
        return true;
    }

    /** 该租户是否正被离线工具（tdbloader/compact）独占。 */
    public boolean isSuspended(String tenantId) {
        return suspended.contains(sanitize(tenantId));
    }

    /** 是否有租户正被离线工具独占（供定时 compact 避开批量装载窗口）。 */
    public boolean hasSuspendedTenants() {
        return !suspended.isEmpty();
    }

    /** 是否处于全量恢复/备份静默期（suspendAll 之后、resumeAll 之前），此时新访问在 getTenant 阻塞。 */
    public boolean isRestoring() {
        return restoring;
    }

    /** 放行单个租户（后续访问按需懒加载重开）。 */
    public void resumeTenant(String tenantId) {
        String id = sanitize(tenantId);
        suspended.remove(id);
        log.info("TDB2 租户数据集已放行: {}", id);
    }

    /** 关闭全部租户 Dataset 与写线程（@PreDestroy 用）。 */
    public void closeAll() {
        for (TenantDataset td : tenants.values()) {
            closeTenant(td);
        }
        tenants.clear();
    }

    // ==================== 内部 ====================

    private TenantDataset getTenant(String tenantId) {
        String id = sanitize(tenantId);
        synchronized (restoreMonitor) {
            while (restoring) {
                try {
                    restoreMonitor.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("TDB2 恢复中被中断", e);
                }
            }
        }
        if (dropping.contains(id)) {
            throw new IllegalStateException("租户 " + id + " 正在删除中，暂不可访问");
        }
        if (suspended.contains(id)) {
            throw new IllegalStateException("租户 " + id + " 数据正在离线批量装载中，暂不可访问，请稍后重试");
        }
        return tenants.computeIfAbsent(id, this::openTenant);
    }

    /**
     * 确保租户目录的 TDB2 存储参数（{@code tdb.cfg}）已写入。
     * <p>只在 {@code tdb.cfg} 不存在或 quad 索引集合非法时写入；已有合法库保持原索引集合
     * （TDB2 建库时固定，改索引必须重建）。供新建租户与 tdbloader 装载前调用。</p>
     */
    public void ensureStoreParams(String tenantId) {
        ensureStoreParams(basePath.resolve(sanitize(tenantId)));
    }

    private void ensureStoreParams(Path tenantDir) {
        Path cfg = tenantDir.resolve("tdb.cfg");
        if (Files.exists(cfg)) {
            // 自愈旧版本写下的非法 tdb.cfg：历史上默认值 GSPO,GPOS,GOSP（3 个）不是 Jena 合法布局，
            // TDB2 QuadTable 只接受 4/6 个，打开会抛 "Wrong number of quad table indexes"
            // （表现为新建租户 500）。这种库 Jena 从未成功打开过，重写 cfg 不会造成索引缺历史数据；
            // 失败建库可能已留下 Data-*，重写后 Jena 会补齐缺失的 quad 索引。
            try {
                StoreParams existing = StoreParamsCodec.read(Location.create(tenantDir.toString()));
                String[] q = existing == null ? null : existing.getQuadIndexes();
                int n = q == null ? 0 : q.length;
                if (n == 6) {
                    // 合法：已有库索引建库时固化，保持原样（改索引会让未选中的索引停止更新）。
                    return;
                }
                if (n == 4) {
                    if (hasDataSegments(tenantDir)) {
                        // 曾被「可裁剪」版本建成的 4 索引库且已有数据：TDB2 能正常读写，但 tdb2.tdbloader 会失败，
                        // 且已写入的数据无法补建 POSG/OSPG（改 cfg 会得到空的新索引、查询漏数据），不能在这里重写；
                        // 只告警，由批量装载前置校验给出明确错误。
                        log.warn("[TDB2] 租户数据集为 4 个 quad 索引，可读写但不支持 tdb2.tdbloader 批量装载，"
                                + "如遇装载失败需重建租户: {}", tenantDir);
                        return;
                    }
                    // 空目录（还没装载过数据）可以安全改成 6 索引。
                    log.warn("[TDB2] 空租户目录的 quad 索引为 4 个，按 Jena 默认 6 个重写: {}", cfg);
                } else {
                    log.warn("[TDB2] tdb.cfg 的 quad 索引数非法（{} 个），按 Jena 默认 6 个重写: {}", n, cfg);
                }
            } catch (Exception e) {
                if (hasDataSegments(tenantDir)) {
                    // cfg 不可读但已有数据段：索引集合未知，不能补写成新默认值。
                    log.info("[TDB2] 目录已有数据段但 tdb.cfg 不可读，保持默认索引不补写: {}", tenantDir);
                    return;
                }
                log.warn("[TDB2] 读取 tdb.cfg 失败，按 Jena 默认 6 个重写: {}, {}", cfg, e.getMessage());
            }
        } else if (hasDataSegments(tenantDir)) {
            // 已有 TDB2 数据段（Data-*）但缺 tdb.cfg：旧库索引集合未知，不能补写成新默认值——
            // 否则未选中的索引会停止更新、后续若改回 6 个会读到陈旧数据。保持 Jena 默认即可。
            log.info("[TDB2] 目录已有数据段但缺 tdb.cfg，保持默认索引不补写: {}", tenantDir);
            return;
        }
        try {
            Files.createDirectories(tenantDir);
            String[] indexes = QUAD_INDEXES_DEFAULT;
            StoreParams params = StoreParams.builder(StoreParams.getDftStoreParams())
                    .quadIndexes(indexes)
                    .build();
            StoreParamsCodec.write(Location.create(tenantDir.toString()), params);
            log.info("[TDB2] 租户存储参数已写入: {} (quadIndexes={})", cfg, String.join(",", indexes));
        } catch (Exception e) {
            // 写失败不阻断打开：TDB2 会按默认 6 索引创建
            log.warn("[TDB2] 写入 tdb.cfg 失败（将使用 Jena 默认索引）: {}, {}", cfg, e.getMessage());
        }
    }

    /**
     * tdbloader 前置校验：phased/parallel/light 三种装载计划硬编码按 6 个 quad 索引回放
     * （GPOS/GOSP + SPOG/POSG/OSPG），非 6 索引库会在<b>装载完全部数据之后</b>才抛
     * {@code IllegalArgumentException: No such index: POSG}，整次装载白跑。这里提前明确失败，
     * 并把修复方式写进错误信息。
     */
    public void assertBulkLoadCompatible(String tenantId) {
        String id = sanitize(tenantId);
        Path cfg = basePath.resolve(id).resolve("tdb.cfg");
        if (!Files.exists(cfg)) {
            return;
        }
        String[] quadIndexes;
        try {
            StoreParams p = StoreParamsCodec.read(Location.create(cfg.getParent().toString()));
            quadIndexes = p == null ? null : p.getQuadIndexes();
        } catch (Exception e) {
            log.warn("[TDB2] 读取 tdb.cfg 失败，跳过批量装载索引兼容性校验: {}, {}", cfg, e.getMessage());
            return;
        }
        if (quadIndexes == null || quadIndexes.length == 0 || quadIndexes.length == 6) {
            return;
        }
        throw new BusinessException("租户 " + id + " 的 TDB2 数据集使用 " + quadIndexes.length
                + " 个 quad 索引（" + String.join(",", quadIndexes)
                + "），而 tdb2.tdbloader 只支持 Jena 默认的 6 个（GPOS/GOSP/SPOG/POSG/OSPG 必须齐全），"
                + "批量装载会在收尾阶段失败。该租户数据集建库时索引已固化、无法原地补齐，"
                + "请删除该租户后重新创建，再重新执行实例生成（大库会用 6 索引重新装载）");
    }

    /** 目录下是否已有 TDB2 数据段（Data-NNNN）。 */
    private boolean hasDataSegments(Path tenantDir) {
        if (!Files.isDirectory(tenantDir)) {
            return false;
        }
        try (java.util.stream.Stream<Path> files = Files.list(tenantDir)) {
            return files.anyMatch(p -> p.getFileName().toString().startsWith("Data-"));
        } catch (Exception e) {
            return false;
        }
    }


    private TenantDataset openTenant(String tenantId) {
        Path path = basePath.resolve(tenantId);
        try {
            Files.createDirectories(path);
        } catch (IOException e) {
            throw new RuntimeException("创建租户 TDB2 目录失败: " + path, e);
        }
        ensureStoreParams(path);
        Dataset ds = TDB2Factory.connectDataset(path.toString());
        // 启用 union default graph，让直接查默认图的 SPARQL 能命中所有命名图
        ds.getContext().set(TDB2.symUnionDefaultGraph, true);
        ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "tdb2-writer-" + tenantId);
            t.setDaemon(true);
            return t;
        });
        log.info("TDB2 租户数据集已打开: {} (路径 {})", tenantId, path);
        return new TenantDataset(tenantId, path, ds, writer);
    }

    private void closeTenant(TenantDataset td) {
        if (td.writer != null) {
            td.writer.shutdownNow();
        }
        if (td.dataset != null) {
            try {
                td.dataset.close();
            } catch (Exception e) {
                log.warn("关闭租户 {} 的 TDB2 Dataset 异常（忽略）: {}", td.tenantId, e.getMessage());
            }
        }
    }

    private void deleteRecursively(Path path) {
        if (!Files.exists(path)) {
            return;
        }
        try (var stream = Files.walk(path)) {
            stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("删除 {} 失败: {}", p, e.getMessage());
                }
            });
        } catch (IOException e) {
            log.warn("删除租户目录 {} 失败: {}", path, e.getMessage());
        }
    }

    /**
     * 租户 ID 消毒：只允许字母数字、下划线、点、连字符（UUID / "default" 均合法），
     * 拒绝路径分隔符与「..」，防路径穿越。非法时抛异常而非静默降级。
     */
    static String sanitize(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return DEFAULT_TENANT;
        }
        String id = tenantId.trim();
        if (!id.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("非法租户ID: " + tenantId);
        }
        return id;
    }
}
