package com.ontomind.monitor.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 系统资源监控：CPU / 内存 / 磁盘 / 网络 IO。
 * 读取 Linux 的 /proc 与 df 命令（服务运行在 Linux 容器内），任一采集失败即降级返回 null/0，不阻断整体。
 */
@Slf4j
@Service
public class SystemResourceService {

    /** 上次网络采样（时间戳 + 累计收/发字节），用于计算速率。 */
    private long lastNetSampleAt = 0L;
    private long lastNetRx = 0L;
    private long lastNetTx = 0L;

    public Map<String, Object> getResources() {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("cpu", cpuInfo());
        res.put("memory", memoryInfo());
        res.put("disk", diskInfo());
        res.put("network", networkInfo());
        return res;
    }

    /* ------------------------------ CPU ------------------------------ */

    private Map<String, Object> cpuInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            // 负载（1/5/15 分钟）
            String[] load = readFirstLine("/proc/loadavg").trim().split("\\s+");
            m.put("load1", parseDouble(load.length > 0 ? load[0] : null));
            m.put("load5", parseDouble(load.length > 1 ? load[1] : null));
            m.put("load15", parseDouble(load.length > 2 ? load[2] : null));

            // 使用率：/proc/stat 两次采样计算（两次间 sleep 200ms）
            long[] s1 = readCpuStat();
            Thread.sleep(200);
            long[] s2 = readCpuStat();
            double usage = 0.0;
            if (s1 != null && s2 != null) {
                long totalDelta = s2[0] - s1[0];
                long idleDelta = s2[1] - s1[1];
                if (totalDelta > 0) {
                    usage = Math.round((totalDelta - idleDelta) * 10000.0 / totalDelta) / 100.0;
                }
            }
            m.put("usagePercent", usage);
        } catch (Exception e) {
            log.debug("采集 CPU 信息失败: {}", e.getMessage());
        }
        return m;
    }

    /** 读取 /proc/stat 第一行 cpu 行，返回 {total, idle}（idle 含 iowait）。 */
    private long[] readCpuStat() {
        try {
            String line = readFirstLine("/proc/stat");
            if (!line.startsWith("cpu ")) {
                return null;
            }
            String[] parts = line.trim().split("\\s+");
            // parts[0]=cpu, 其后依次 user nice system idle iowait irq softirq steal ...
            long total = 0;
            long idle = 0;
            for (int i = 1; i < parts.length; i++) {
                long v = parseLong(parts[i]);
                total += v;
                if (i == 4 || i == 5) { // idle + iowait
                    idle += v;
                }
            }
            return new long[]{total, idle};
        } catch (Exception e) {
            return null;
        }
    }

    /* ------------------------------ 内存 ------------------------------ */

    private Map<String, Object> memoryInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            Map<String, Long> mem = readKeyValueFile("/proc/meminfo");
            long total = mem.getOrDefault("MemTotal", 0L) * 1024;      // kB → bytes
            long available = mem.getOrDefault("MemAvailable", 0L) * 1024;
            long used = Math.max(0, total - available);
            m.put("totalBytes", total);
            m.put("usedBytes", used);
            m.put("availableBytes", available);
            m.put("usagePercent", total > 0 ? Math.round(used * 10000.0 / total) / 100.0 : 0.0);
        } catch (Exception e) {
            log.debug("采集内存信息失败: {}", e.getMessage());
        }
        return m;
    }

    /* ------------------------------ 磁盘 ------------------------------ */

    private List<Map<String, Object>> diskInfo() {
        List<Map<String, Object>> list = new ArrayList<>();
        try {
            // -B1：块大小 = 1 字节，第二列即字节数；-P 保证每行完整不折行
            for (String line : runCommand(List.of("df", "-P", "-B1"))) {
                String[] p = line.trim().split("\\s+");
                if (p.length < 6) {
                    continue;
                }
                String fs = p[0];
                String mount = p[5];
                // 跳过伪文件系统与临时挂载，只看真实磁盘
                if (fs.equals("tmpfs") || fs.equals("devtmpfs") || mount.equals("/dev/shm")
                        || mount.equals("/proc") || mount.equals("/sys")) {
                    continue;
                }
                long total = parseLong(p[1]);
                long used = parseLong(p[2]);
                if (total <= 0) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("filesystem", fs);
                m.put("mount", mount);
                m.put("totalBytes", total);
                m.put("usedBytes", used);
                m.put("availableBytes", parseLong(p[3]));
                m.put("usagePercent", Math.round(used * 10000.0 / total) / 100.0);
                list.add(m);
            }
        } catch (Exception e) {
            log.debug("采集磁盘信息失败: {}", e.getMessage());
        }
        return list;
    }

    /* ------------------------------ 网络 IO ------------------------------ */

    private Map<String, Object> networkInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            long[] totals = readNetDev();
            long rx = totals[0];
            long tx = totals[1];
            long now = System.currentTimeMillis();
            long rxRate = 0;
            long txRate = 0;
            synchronized (this) {
                if (lastNetSampleAt > 0 && now > lastNetSampleAt) {
                    double sec = (now - lastNetSampleAt) / 1000.0;
                    rxRate = (long) ((rx - lastNetRx) / sec);
                    txRate = (long) ((tx - lastNetTx) / sec);
                }
                lastNetSampleAt = now;
                lastNetRx = rx;
                lastNetTx = tx;
            }
            m.put("rxBytes", rx);
            m.put("txBytes", tx);
            m.put("rxRate", rxRate);
            m.put("txRate", txRate);
        } catch (Exception e) {
            log.debug("采集网络信息失败: {}", e.getMessage());
        }
        return m;
    }

    /** 读取 /proc/net/dev，累计所有非 lo 接口的收/发字节，返回 {rx, tx}。 */
    private long[] readNetDev() {
        try {
            long rx = 0;
            long tx = 0;
            for (String line : Files.readAllLines(Path.of("/proc/net/dev"))) {
                int colon = line.indexOf(':');
                if (colon < 0) {
                    continue;
                }
                String iface = line.substring(0, colon).trim();
                if (iface.equals("lo")) {
                    continue;
                }
                String[] p = line.substring(colon + 1).trim().split("\\s+");
                if (p.length < 9) {
                    continue;
                }
                rx += parseLong(p[0]); // receive bytes
                tx += parseLong(p[8]); // transmit bytes
            }
            return new long[]{rx, tx};
        } catch (Exception e) {
            return new long[]{0, 0};
        }
    }

    /* ------------------------------ 工具 ------------------------------ */

    private String readFirstLine(String path) throws Exception {
        try (BufferedReader r = Files.newBufferedReader(Path.of(path), StandardCharsets.UTF_8)) {
            String line = r.readLine();
            return line == null ? "" : line;
        }
    }

    private Map<String, Long> readKeyValueFile(String path) throws Exception {
        Map<String, Long> map = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Path.of(path))) {
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String val = line.substring(colon + 1).trim().split("\\s+")[0];
            map.put(key, parseLong(val));
        }
        return map;
    }

    private List<String> runCommand(List<String> cmd) throws Exception {
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new RuntimeException("命令超时: " + String.join(" ", cmd));
        }
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                out.add(line);
            }
        }
        return out;
    }

    private long parseLong(String s) {
        if (s == null) {
            return 0L;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private double parseDouble(String s) {
        if (s == null) {
            return 0.0;
        }
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }
}
