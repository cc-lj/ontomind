package com.ontomind.monitor.service;

import com.ontomind.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 容器日志按需查询：供 Agent（Dots 值守等）经平台网关拉取某个容器某个时间段的日志，
 * 落成文件后在聊天界面下载。与 {@code ContainerLogScanService} 的区别在于：
 * 本服务是「按需、指定容器 + 指定时间窗口」的查询，而不是每 5 分钟的告警扫描。
 * <p>
 * 底层在 server 容器内执行 docker CLI（server 挂载了宿主 /var/run/docker.sock），
 * 全部经 {@link ProcessBuilder} 以参数数组方式调用（不走 shell），从根上杜绝命令注入；
 * 容器名 / since / until 仍做白名单字符校验，防止传入非法 flag 或超长参数。
 */
@Slf4j
@Service
public class ContainerLogQueryService {

    /** 容器名白名单：docker 合法容器名（字母数字开头，后接字母数字 . _ -），最长 255。 */
    private static final Pattern CONTAINER_NAME = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,255}$");

    /**
     * since / until 白名单：仅允许 docker logs 认识的时长（如 2h、30m）或时间戳
     * （ISO-8601 / RFC3339 / 纯数字 unix 秒），并限制总长，杜绝 shell 元字符与非法 flag。
     */
    private static final Pattern TIME_WINDOW = Pattern.compile(
            "^(\\d+[smhd])+|\\d{1,13}|\\d{4}-\\d{2}-\\d{2}[T\\s]\\d{2}:\\d{2}(:\\d{2})?(Z|[+-]\\d{2}:?\\d{2})?$");

    /**
     * 裸时间戳（ISO 日期时间，但无 Z / ±hh:mm 时区后缀）：docker logs 对无时区时间戳的解析语义不确定
     * （可能按容器本地时区、也可能按 UTC），统一补 +08:00（北京时间）避免 8 小时偏移。
     */
    private static final Pattern BARE_TIMESTAMP = Pattern.compile(
            "^\\d{4}-\\d{2}-\\d{2}[T\\s]\\d{2}:\\d{2}(:\\d{2})?$");

    private static final int MAX_TAIL = 10000;

    /** 列出运行中容器：每项 {name, image, status}。 */
    public List<Map<String, String>> listContainers() {
        String output = run(List.of("docker", "ps", "--format", "{{.Names}}\t{{.Image}}\t{{.Status}}"),
                "列出容器失败（docker 不可用？）");
        List<Map<String, String>> result = new ArrayList<>();
        for (String line : output.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            String[] parts = t.split("\t", 3);
            if (parts.length < 1 || parts[0].isBlank()) {
                continue;
            }
            Map<String, String> item = new LinkedHashMap<>();
            item.put("name", parts[0].trim());
            item.put("image", parts.length > 1 ? parts[1].trim() : "");
            item.put("status", parts.length > 2 ? parts[2].trim() : "");
            result.add(item);
        }
        return result;
    }

    /** 查询指定容器某个时间段的日志，返回 {container, since, until, tail, logs}。 */
    public Map<String, Object> getContainerLogs(String container, String since, String until, Integer tail) {
        if (container == null || !CONTAINER_NAME.matcher(container.trim()).matches()) {
            throw new BusinessException("非法容器名：" + container);
        }
        container = container.trim();

        since = normalizeWindow(since);
        until = normalizeWindow(until);

        int tailN = tail == null ? 500 : Math.max(1, Math.min(tail, MAX_TAIL));

        List<String> cmd = new ArrayList<>(List.of("docker", "logs", "--tail", String.valueOf(tailN)));
        if (since != null) {
            cmd.add("--since");
            cmd.add(since);
        }
        if (until != null) {
            cmd.add("--until");
            cmd.add(until);
        }
        cmd.add(container);

        String logs = run(cmd, "读取容器 " + container + " 日志失败（可能正在重启/已停止）");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("container", container);
        result.put("since", since);
        result.put("until", until);
        result.put("tail", tailN);
        result.put("logs", logs);
        return result;
    }

    /** 校验并裁剪 since/until；null/空返回 null（不加对应 flag）。裸时间戳（无时区）统一补 +08:00 北京时间，杜绝 docker 按 UTC 解析的 8 小时偏移。 */
    private String normalizeWindow(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        if (v.length() > 64 || !TIME_WINDOW.matcher(v).matches()) {
            throw new BusinessException("非法时间窗口：" + value);
        }
        // 裸时间戳（如 2026-11-28T12:48:00，无 Z / ±hh:mm）→ 明确按北京时间 +08:00 解释
        if (BARE_TIMESTAMP.matcher(v).matches()) {
            v = v + "+08:00";
        }
        return v;
    }

    /** 执行命令并返回 stdout（stderr 已合并），超时或非零退出抛异常。 */
    private String run(List<String> cmd, String errorMsg) {
        try {
            Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            boolean finished = process.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new BusinessException("命令超时: " + String.join(" ", cmd));
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String out = reader.lines().collect(Collectors.joining("\n"));
                if (process.exitValue() != 0) {
                    throw new BusinessException(errorMsg);
                }
                return out;
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("{}: {}", errorMsg, e.getMessage());
            throw new BusinessException(errorMsg);
        }
    }
}
