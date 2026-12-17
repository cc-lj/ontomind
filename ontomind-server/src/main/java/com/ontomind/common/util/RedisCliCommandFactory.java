package com.ontomind.common.util;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 统一构造 redis-cli 命令并解析「当前主节点」地址，供 server 侧直接调 redis-cli 的
 * 备份（--rdb）、持久化配置下发（CONFIG SET/REWRITE）、恢复重载（DEBUG RELOAD / BGREWRITEAOF）
 * 三处复用。
 *
 * <p>单机 compose 直连 {@code spring.data.redis.host}；k8s 主从 + Sentinel 下，redis-cli 必须
 * 打到「当前主」而非固定 {@code redis} Service——原生 Sentinel 不会自更新 Service selector，
 * 切换后 {@code redis} 仍指向旧主（已降为只读副本），对旧主跑 --rdb / CONFIG SET 会失败或读到
 * 陈旧数据。设了 {@code REDIS_SENTINELS} + {@code REDIS_MASTER_NAME} 时，先经 Sentinel
 * {@code get-master-addr-by-name} 解析当前 master 地址，再针对该地址构造 redis-cli；
 * 解析失败（Sentinel 不可达）回退直连，行为退化为单机模式，不抛异常。</p>
 */
@Slf4j
@Component
public class RedisCliCommandFactory {

    @Value("${spring.data.redis.host:localhost}")
    private String redisHost;

    @Value("${spring.data.redis.port:6379}")
    private String redisPort;

    @Value("${spring.data.redis.password:}")
    private String redisPassword;

    /** Sentinel 端点（逗号分隔 host:port），未配置则走单机直连 */
    @Value("${REDIS_SENTINELS:}")
    private String redisSentinels;

    /** Sentinel 监控的主节点名 */
    @Value("${REDIS_MASTER_NAME:}")
    private String redisMasterName;

    /**
     * 构造 redis-cli 命令（含 -h/-p 与可选 -a），指向经 Sentinel 解析出的当前 master。
     * 仅当密码非空才传 -a，避免空密码导致后续参数（如 --rdb）被误解析为密码。
     */
    public List<String> buildCommand(String... subCommand) {
        String[] target = resolveMaster();
        List<String> cmd = new ArrayList<>();
        cmd.add("redis-cli");
        cmd.add("-h");
        cmd.add(target[0]);
        cmd.add("-p");
        cmd.add(target[1]);
        if (redisPassword != null && !redisPassword.isBlank()) {
            cmd.add("-a");
            cmd.add(redisPassword);
        }
        cmd.addAll(Arrays.asList(subCommand));
        return cmd;
    }

    /** 解析当前 Redis 主节点 [host, port]；Sentinel 配置了就经 Sentinel 解析，否则直连 */
    private String[] resolveMaster() {
        List<String[]> sentinels = parseSentinels();
        if (!sentinels.isEmpty()) {
            String[] resolved = queryMasterFromSentinels(sentinels);
            if (resolved != null) {
                return resolved;
            }
            log.warn("Sentinel 解析当前 Redis master 失败，回退直连 {}:{}", redisHost, redisPort);
        }
        return new String[]{redisHost, redisPort};
    }

    /** 解析 REDIS_SENTINELS（逗号分隔 host:port）→ [[host, port], ...]，缺配置/缺主名返回空 */
    private List<String[]> parseSentinels() {
        List<String[]> eps = new ArrayList<>();
        if (redisSentinels == null || redisSentinels.isBlank()
                || redisMasterName == null || redisMasterName.isBlank()) {
            return eps;
        }
        for (String item : redisSentinels.split(",")) {
            item = item.trim();
            if (item.isEmpty()) {
                continue;
            }
            int idx = item.lastIndexOf(':');
            if (idx <= 0 || idx == item.length() - 1) {
                log.warn("忽略非法 REDIS_SENTINELS 项: {}", item);
                continue;
            }
            eps.add(new String[]{item.substring(0, idx), item.substring(idx + 1)});
        }
        return eps;
    }

    /** 依次问各 Sentinel 节点，返回第一个能给出 master 地址的应答（[host, port]），全失败返回 null */
    private String[] queryMasterFromSentinels(List<String[]> sentinels) {
        for (String[] ep : sentinels) {
            try {
                List<String> cmd = new ArrayList<>();
                cmd.add("redis-cli");
                cmd.add("-h");
                cmd.add(ep[0]);
                cmd.add("-p");
                cmd.add(ep[1]);
                // Sentinel 自身未设 requirepass（sentinel.conf 只对 master 配 auth-pass），无需 -a
                cmd.add("SENTINEL");
                cmd.add("get-master-addr-by-name");
                cmd.add(redisMasterName);

                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                StringBuilder out = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        out.append(line).append('\n');
                    }
                }
                if (!p.waitFor(5, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    continue;
                }
                // 正常应答两行：host / port（如切换中会返回空行，解析不到即尝试下一个 Sentinel）
                String[] lines = out.toString().trim().split("\n");
                if (p.exitValue() == 0 && lines.length >= 2
                        && !lines[0].isBlank() && !lines[1].isBlank()) {
                    return new String[]{lines[0].trim(), lines[1].trim()};
                }
            } catch (Exception e) {
                log.warn("查询 Sentinel {}:{} 当前 master 失败: {}", ep[0], ep[1], e.getMessage());
            }
        }
        return null;
    }
}
