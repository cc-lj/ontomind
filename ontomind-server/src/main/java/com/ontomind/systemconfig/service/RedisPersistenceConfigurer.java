package com.ontomind.systemconfig.service;

import com.ontomind.common.util.RedisCliCommandFactory;
import com.ontomind.systemconfig.event.SystemConfigUpdatedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.ontomind.systemconfig.service.SystemConfigService.DEFAULT_REDIS_PERSISTENCE_APPENDFSYNC;
import static com.ontomind.systemconfig.service.SystemConfigService.DEFAULT_REDIS_PERSISTENCE_APPENDONLY;
import static com.ontomind.systemconfig.service.SystemConfigService.DEFAULT_REDIS_PERSISTENCE_SAVE;
import static com.ontomind.systemconfig.service.SystemConfigService.KEY_REDIS_PERSISTENCE_APPENDFSYNC;
import static com.ontomind.systemconfig.service.SystemConfigService.KEY_REDIS_PERSISTENCE_APPENDONLY;
import static com.ontomind.systemconfig.service.SystemConfigService.KEY_REDIS_PERSISTENCE_SAVE;

/**
 * 把 tm_system_config 中的 Redis 持久化配置下发到 Redis 实例。
 *
 * <p>通过 redis-cli 执行 CONFIG SET 即时生效 + CONFIG REWRITE 落盘到 /data/redis.conf，
 * 使配置在 Redis 容器重启后仍保留（依赖 docker-compose 以配置文件启动 redis-server，
 * 否则 CONFIG REWRITE 会因无配置文件而失败）。best-effort：失败仅告警不抛出，
 * 配置已持久化在 DB，下次后端启动会重试。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class RedisPersistenceConfigurer {

    private final SystemConfigService configService;

    /** redis-cli 命令工厂（k8s 下经 Sentinel 解析当前主，单机直连） */
    private final RedisCliCommandFactory redisCli;

    private static final Set<String> VALID_APPENDFSYNC = Set.of("always", "everysec", "no");

    private static final Set<String> MANAGED_KEYS = Set.of(
            KEY_REDIS_PERSISTENCE_APPENDONLY,
            KEY_REDIS_PERSISTENCE_APPENDFSYNC,
            KEY_REDIS_PERSISTENCE_SAVE);

    /** 后端启动完成后下发一次（compose 已保证 redis healthy 后才启动后端） */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        apply();
    }

    /** 系统配置保存时，命中 Redis 持久化键则提交事务后立即重应用（避免在 DB 事务内跑 redis-cli 子进程） */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onConfigUpdated(SystemConfigUpdatedEvent event) {
        if (event.getChangedEntries() == null) {
            return;
        }
        boolean hit = event.getChangedEntries().keySet().stream().anyMatch(MANAGED_KEYS::contains);
        if (hit) {
            apply();
        }
    }

    /** 读取配置并下发到 Redis */
    public void apply() {
        boolean appendonly = configService.getBoolean(KEY_REDIS_PERSISTENCE_APPENDONLY, DEFAULT_REDIS_PERSISTENCE_APPENDONLY);
        String appendfsync = configService.getString(KEY_REDIS_PERSISTENCE_APPENDFSYNC, DEFAULT_REDIS_PERSISTENCE_APPENDFSYNC).trim().toLowerCase();
        String save = configService.getString(KEY_REDIS_PERSISTENCE_SAVE, DEFAULT_REDIS_PERSISTENCE_SAVE).trim();

        runCli("CONFIG", "SET", "appendonly", appendonly ? "yes" : "no");

        if (VALID_APPENDFSYNC.contains(appendfsync)) {
            runCli("CONFIG", "SET", "appendfsync", appendfsync);
        } else {
            log.warn("非法 redis.persistence.appendfsync 值 '{}'（可选 always/everysec/no），已忽略", appendfsync);
        }

        // off 或空 → 关闭 RDB 快照
        String saveArg = (save.isEmpty() || "off".equalsIgnoreCase(save)) ? "" : save;
        runCli("CONFIG", "SET", "save", saveArg);

        // 落盘到 /data/redis.conf，使 Redis 容器重启后仍保留
        runCli("CONFIG", "REWRITE");
    }

    /** 执行 redis-cli，best-effort：失败/超时仅告警 */
    private void runCli(String... args) {
        List<String> cmd = redisCli.buildCommand(args);

        String action = String.join(" ", args);
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("redis-cli {} 执行超时，已终止", action);
                return;
            }
            if (p.exitValue() != 0) {
                log.warn("redis-cli {} 失败（exit={}）: {}", action, p.exitValue(), out.toString().trim());
            }
        } catch (Exception e) {
            log.warn("redis-cli {} 执行异常: {}", action, e.getMessage());
        }
    }
}
