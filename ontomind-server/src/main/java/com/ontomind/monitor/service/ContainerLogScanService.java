package com.ontomind.monitor.service;

import com.ontomind.monitor.model.ContainerLogAlert;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 容器日志扫描：读取平台自有容器日志，提取 ERROR 关键行生成告警实体（未入库）。
 * 由 {@code ContainerLogAlertScheduler} 每 5 分钟调用一次并落库；页面不再实时扫描。
 * <p>
 * 只监控平台自有容器（容器名以 ontomind- 开头），宿主机上的外部/无关容器（k8s、doris 等）不纳入。
 * 只有真正 error 级别的行才沉淀为告警；warning/info 不落库，仅用于「恢复」判断。
 * <p>
 * 每条告警额外生成「原因解释」（reason）：按内存溢出/磁盘不足/超时/连接被拒/权限不足等已知模式识别，
 * 匹配不到时回退为通用级别描述。
 */
@Slf4j
@Service
public class ContainerLogScanService {

    /** 每个容器回溯的日志行数（配合 {@code --since} 只截取最近窗口内的最后 N 行） */
    private static final int LOG_TAIL_LINES = 200;
    /** 扫描窗口：只读取最近 7 分钟的日志。必须大于调度周期（5 分钟）留出重叠，避免调度抖动漏行。
     *  更关键的是不能只用裸 {@code --tail} 回溯历史：低流量容器（polaris / notebook / postgres 等
     *  启动后几乎不再输出）的 ERROR 行会长久停留在 tail 窗口内，每轮都被重复命中并刷新 last_seen_at，
     *  导致告警永远无法触发「10 分钟未出现→消解」，永久停在 active（异常）不消失。 */
    private static final String SINCE_WINDOW = "7m";
    /** 每个容器最多提取的告警行数，避免单次扫描结果过大 */
    private static final int MAX_ALERTS_PER_CONTAINER = 20;

    /** 结构化级别标记（loguru 竖线分隔：`| ERROR |` / `| WARNING |`），大小写不敏感。 */
    private static final Pattern LEVEL_PIPE = Pattern.compile(
            "(?i)\\|\\s*(ERROR|FATAL|SEVERE|CRITICAL|WARNING|WARN|INFO|DEBUG|TRACE)\\s*\\|");
    /** 大写级别词（logback / 标准 logging 的 ` ERROR ` / ` INFO ` 等）；大小写敏感，
     *  避免把正文里的小写 "error"（如 "Client error '400'"）误判为 error 级别。 */
    private static final Pattern LEVEL_UPPER = Pattern.compile(
            "\\b(ERROR|FATAL|SEVERE|CRITICAL|WARNING|WARN|INFO|DEBUG|TRACE)\\b");
    /** 无级别标记的裸异常/崩溃痕迹（异常堆栈行） */
    private static final Pattern EXCEPTION_TRACE = Pattern.compile(
            "(?i)(\\bexception\\b|\\btraceback\\b|caused by|\\bpanic:)");
    /** 日志行可能携带 NUL(0x00) 等控制字符，PostgreSQL TEXT 列拒绝 0x00，落库前剥除。 */
    private static final Pattern CONTROL_CHARS = Pattern.compile("\\p{Cc}");

    /**
     * 扫描所有平台自有容器日志，返回 error 告警行与「已恢复」容器集合（含 content hash 与原因解释，未持久化）。
     * <p>
     * 返回 {@code null} 表示本轮扫描失败（docker 不可用 / 无法列出容器），
     * 调用方应跳过落库与「告警消解」，避免把暂时读不到日志误判成告警已消除。
     */
    public ScanResult scan() {
        LocalDateTime now = LocalDateTime.now();
        List<String[]> containers;
        try {
            containers = listContainers();
        } catch (Exception e) {
            log.warn("扫描容器列表失败（docker 不可用？），本轮跳过: {}", e.getMessage());
            return null;
        }

        List<ContainerLogAlert> alerts = new ArrayList<>();
        Set<String> recoveredContainers = new HashSet<>();
        for (String[] c : containers) {
            String name = c[0];
            String image = c[1];
            String logText;
            try {
                logText = runCommand(List.of("docker", "logs", "--since", SINCE_WINDOW,
                        "--tail", String.valueOf(LOG_TAIL_LINES), name));
            } catch (Exception e) {
                // 单容器读取失败（可能正在重启/已停止）只跳过该容器，不影响其它容器
                log.warn("读取容器 {} 日志失败，跳过: {}", name, e.getMessage());
                continue;
            }
            int alertCount = 0;
            boolean sawError = false;
            boolean sawInfoOrWarn = false;
            // 连续 error 行聚合分组：一个功能失效产生的一串连续 error（含堆栈续行）合并成一条告警
            List<String> burst = new ArrayList<>();
            for (String line : logText.split("\n")) {
                String trimmed = stripControlChars(line.trim());
                if (trimmed.isEmpty()) {
                    continue;
                }
                String level = classifyLevel(trimmed);
                if ("error".equals(level)) {
                    sawError = true;
                    burst.add(trimmed);
                } else if (level != null) { // warning / info：日志上下文分隔符，先关闭当前 error 分组
                    sawInfoOrWarn = true;
                    alertCount = flushBurst(burst, name, image, now, alerts, alertCount);
                } else if (isContinuationLine(trimmed) && !burst.isEmpty()) {
                    // 无级别标记的堆栈续行（at ... / File "..." 等），归入当前 error 分组
                    burst.add(trimmed);
                }
                // 其它无级别行忽略，不打断当前分组
            }
            // 收尾：容器最后一段 error 分组
            flushBurst(burst, name, image, now, alerts, alertCount);
            // 恢复信号：本窗口出现 INFO/WARNING 且无 error，视为该容器已恢复正常运行
            if (!sawError && sawInfoOrWarn) {
                recoveredContainers.add(name);
            }
        }
        return new ScanResult(alerts, recoveredContainers);
    }

    /** 单轮扫描结果：error 告警列表 + 「已恢复」容器集合（本窗口有 INFO/WARNING 且无 error）。 */
    public static class ScanResult {
        private final List<ContainerLogAlert> alerts;
        private final Set<String> recoveredContainers;

        public ScanResult(List<ContainerLogAlert> alerts, Set<String> recoveredContainers) {
            this.alerts = alerts;
            this.recoveredContainers = recoveredContainers;
        }

        public List<ContainerLogAlert> getAlerts() {
            return alerts;
        }

        public Set<String> getRecoveredContainers() {
            return recoveredContainers;
        }
    }

    /** 列出运行中容器：每项 {0}=容器名, {1}=镜像名。只保留平台自有容器（ontomind- 前缀）。 */
    private List<String[]> listContainers() throws Exception {
        String output = runCommand(List.of("docker", "ps", "--format", "{{.Names}}|{{.Image}}"));
        List<String[]> containers = new ArrayList<>();
        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\\|", 2);
            if (parts.length == 2 && !parts[0].isBlank()) {
                String name = parts[0].trim();
                // 只监控平台自有容器（compose 统一以 ontomind- 命名），
                // 排除宿主机上的外部/无关容器（k8s 的 k8s_*、doris 的 doris-* 等）
                if (isOntomindContainer(name)) {
                    containers.add(new String[]{name, parts[1].trim()});
                }
            }
        }
        return containers;
    }

    /** 是否平台自有容器：容器名以 ontomind- 开头（compose container_name 约定）。 */
    private boolean isOntomindContainer(String name) {
        return name.toLowerCase(Locale.ROOT).startsWith("ontomind-");
    }

    /** 剥除控制字符（含 NUL 0x00），避免 PostgreSQL TEXT 列拒绝落库。 */
    private String stripControlChars(String s) {
        return CONTROL_CHARS.matcher(s).replaceAll("");
    }

    /** 识别日志级别：error / warning / info / null（无法判定）。只有 error 才沉淀为告警；
     *  warning/info 仅用于「恢复」判断，不落库。 */
    private String classifyLevel(String line) {
        Matcher pipe = LEVEL_PIPE.matcher(line);
        if (pipe.find()) {
            return normalizeLevel(pipe.group(1));
        }
        Matcher upper = LEVEL_UPPER.matcher(line);
        if (upper.find()) {
            return normalizeLevel(upper.group(1));
        }
        if (EXCEPTION_TRACE.matcher(line).find()) {
            return "error";
        }
        return null;
    }

    /** 归一化级别词：ERROR/FATAL/SEVERE/CRITICAL → error；WARNING/WARN → warning；其余 → info。 */
    private String normalizeLevel(String raw) {
        String s = raw.toUpperCase(Locale.ROOT);
        if ("ERROR".equals(s) || "FATAL".equals(s) || "SEVERE".equals(s) || "CRITICAL".equals(s)) {
            return "error";
        }
        if ("WARNING".equals(s) || "WARN".equals(s)) {
            return "warning";
        }
        return "info";
    }

    /** 按已知模式生成告警原因解释，匹配不到时回退为通用级别描述（仅处理 ERROR 级）。 */
    private String buildReason(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        if (lower.contains("outofmemory") || lower.contains("out of memory") || lower.contains("java heap space")) {
            return "内存溢出（OOM），进程可用内存不足";
        }
        if (lower.contains("no space left on device") || lower.contains("disk full")) {
            return "磁盘空间不足，写入失败";
        }
        if (lower.contains("timed out") || lower.contains("timeout")) {
            return "操作超时，服务响应过慢或下游不可达";
        }
        if (lower.contains("connection refused") || lower.contains("connect exception")) {
            return "连接被拒绝，目标服务未启动或端口不通";
        }
        if (lower.contains("permission denied") || lower.contains("access denied")) {
            return "权限不足，访问被拒绝";
        }
        return lower.contains("exception") || lower.contains("traceback") || lower.contains("caused by")
                ? "捕获到异常，程序执行出错"
                : "出现 ERROR 级日志";
    }

    /** 是否异常堆栈续行：无级别标记，但属于上一条 error 的堆栈帧，应归入同一告警分组。 */
    private boolean isContinuationLine(String line) {
        String t = line.trim();
        return t.startsWith("at ")
                || t.startsWith("File \"")
                || t.startsWith("Caused by:")
                || t.startsWith("caused by:")
                || t.startsWith("Traceback")
                || (t.startsWith("... ") && t.endsWith(" more"));
    }

    /** 把当前 error 分组（连续多行）合并成一条告警落进列表；受 {@code MAX_ALERTS_PER_CONTAINER} 上限约束，返回更新后的条数。 */
    private int flushBurst(List<String> burst, String name, String image, LocalDateTime now,
                           List<ContainerLogAlert> alerts, int alertCount) {
        if (burst.isEmpty()) {
            return alertCount;
        }
        if (alertCount < MAX_ALERTS_PER_CONTAINER) {
            String joined = String.join("\n", burst);
            alerts.add(ContainerLogAlert.builder()
                    .container(name)
                    .image(image)
                    .level("error")
                    .status("active")
                    .message(joined)
                    .reason(buildReason(joined))
                    .messageHash(md5(name + "|" + joined))
                    .firstSeenAt(now)
                    .lastSeenAt(now)
                    .build());
            alertCount++;
        }
        burst.clear();
        return alertCount;
    }

    /** 执行命令行并返回合并后的 stdout/stderr，超时或非零退出时抛异常。 */
    private String runCommand(List<String> cmd) throws Exception {
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        boolean finished = process.waitFor(15, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new RuntimeException("命令超时: " + String.join(" ", cmd));
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.joining("\n"));
        }
    }

    /** 计算字符串的 MD5 十六进制（32 位小写），用于去重。 */
    private String md5(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            // MD5 算法必然存在，理论上不会走到这里
            return Integer.toHexString(input.hashCode());
        }
    }
}
