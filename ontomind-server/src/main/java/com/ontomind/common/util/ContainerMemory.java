package com.ontomind.common.util;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 容器 cgroup 内存上限读取与子进程堆推导。
 *
 * <p>供 tdbloader / compact 等「跑在 server 容器内、随容器内存自动缩放」的离线子进程共用同一套推导逻辑。
 * 子进程堆取「容器上限推导值」与「当前真实可用内存推导值」的较小者。</p>
 *
 * <p>只用 cgroup 上限推导是不够的：容器 memory limit 常常被配成大于宿主机物理内存
 * （例如 30G 的机器上把 server 容器上限配成 32G）；同一台宿主机还跑着 Doris / GitLab / K8s 等非本容器进程。
 * 此时按 cgroup 上限给子进程 3/4 堆（30G+ → 20G+），叠加主进程 25% 堆后会把宿主机物理内存打满，
 * 触发全局内存回收（kswapd 抖动），页面与接口会长时间转圈。因此再用 /proc/meminfo 的 MemAvailable 兜一层。</p>
 */
public final class ContainerMemory {

    private ContainerMemory() {
    }

    private static final long GIB = 1024L * 1024L * 1024L;

    /** 自动推导堆的 clamp 区间（GB）。 */
    private static final long MIN_HEAP_GB = 2;
    private static final long MAX_HEAP_GB = 48;

    /** 读不到任何内存信息时的兜底堆（GB）。 */
    private static final int FALLBACK_HEAP_GB = 8;

    /** 自动推导时「主进程堆之外」预留的固定下限（字节）：直接内存/元空间 1G + JVM 自身与操作系统页缓存余量 2G。 */
    private static final long RESERVE_FLOOR_BYTES = 3L * GIB;

    /** 同容器内可能并发的其它 JVM 子进程预留比例：RMLMapper 按 -XX:MaxRAMPercentage=12.5 运行，
     *  可能与 tdbloader 同时存在；按容器上限的 12.5% 预留，避免多个子进程叠加把容器/宿主机打满。 */
    private static final double CONCURRENT_SUBPROCESS_RATIO = 0.125;

    /** 自动推导时「主进程堆之外」应预留的余量（字节）= max(固定下限 3G, 容器上限 × 12.5%)。
     *  容器上限读不到（非容器环境）时用固定下限。 */
    public static long childReserveBytes() {
        long limit = limitBytes();
        if (limit <= 0) {
            return RESERVE_FLOOR_BYTES;
        }
        return Math.max(RESERVE_FLOOR_BYTES, (long) (limit * CONCURRENT_SUBPROCESS_RATIO));
    }

    /** 读取容器 cgroup 内存上限（字节）；非容器环境或读不到返回 -1。 */
    public static long limitBytes() {
        Long v2 = read("/sys/fs/cgroup/memory.max");
        if (v2 != null) {
            return v2;
        }
        Long v1 = read("/sys/fs/cgroup/memory/memory.limit_in_bytes");
        return v1 != null ? v1 : -1L;
    }

    /** 读取 /proc/meminfo 的 MemAvailable（字节）；读不到返回 -1。
     *  MemAvailable 已把可回收页缓存算作可用，是「此刻宿主/容器真能匀出来多少」的口径。 */
    public static long availableBytes() {
        try {
            List<String> lines = Files.readAllLines(Path.of("/proc/meminfo"));
            for (String line : lines) {
                if (line.startsWith("MemAvailable:")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) {
                        return Long.parseLong(parts[1]) * 1024L;
                    }
                }
            }
        } catch (Exception e) {
            // /proc 不可读（非 Linux）时交给调用方回退到 cgroup 推导
        }
        return -1L;
    }

    /**
     * 按「容器上限」与「当前可用内存」双重约束推导子进程最大堆（GB）。
     *
     * <p>可用内存口径：{@code MemAvailable − 主进程最大堆 − 预留(max(3G, 容器上限×12.5%))}。
     * 预留主进程最大堆（{@link Runtime#maxMemory()}）而不是当前已用堆，是为了给加载期间的主进程留出增长空间；
     * 额外按容器上限 12.5% 预留，给可能并发的其它子进程（如 RMLMapper）留余量。
     * 宁可子进程少拿几 G 走磁盘排序，也不要反过来把主进程和其它容器挤进内存回收。</p>
     */
    public static int deriveChildHeapGb() {
        int cgroupGb = deriveFromCgroup();
        long avail = availableBytes();
        if (avail <= 0) {
            return cgroupGb;
        }
        long budget = avail - Runtime.getRuntime().maxMemory() - childReserveBytes();
        if (budget <= 0) {
            return (int) MIN_HEAP_GB;
        }
        long availGb = budget / GIB;
        return (int) Math.max(MIN_HEAP_GB, Math.min(cgroupGb, availGb));
    }

    /** 仅按容器 cgroup 上限推导的堆（GB）：上限 × 3/4 − 2G，clamp [2,48]；读不到回退 8G。
     *  供需要「只看容器上限、再用显式节点预算/预留修正」的调用方使用（如批量装载的 node-budget-gb）。 */
    public static int cgroupDerivedHeapGb() {
        return deriveFromCgroup();
    }

    /** 仅按 cgroup 上限推导：上限 × 3/4 − 2G，clamp [2,48]；读不到回退 8G。 */
    private static int deriveFromCgroup() {
        long bytes = limitBytes();
        if (bytes <= 0) {
            return FALLBACK_HEAP_GB;
        }
        long gb = bytes / GIB;
        long derived = Math.min(MAX_HEAP_GB, Math.max(MIN_HEAP_GB, gb * 3 / 4 - 2));
        return (int) derived;
    }

    /** 读单个 cgroup 内存文件；内容为 "max"/空/非正数/超 1PB（视为无限制）时返回 null。 */
    private static Long read(String path) {
        try {
            String raw = Files.readString(Path.of(path)).trim();
            if (raw.isEmpty() || raw.equals("max")) {
                return null;
            }
            long v = Long.parseLong(raw);
            if (v <= 0 || v > (1L << 50)) {
                return null;
            }
            return v;
        } catch (Exception e) {
            return null;
        }
    }
}
