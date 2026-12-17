package com.ontomind.iam;

import com.ontomind.systemconfig.service.SystemConfigService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话级数据源作用域注册表（服务端权威，内存 TTL，不落库）。
 *
 * <p>背景：把「智能体会话允许访问哪些数据源」的收口从「签名 token 内嵌白名单」升级为
 * 「服务端登记白名单、token 只携带不透明引用（scopeRef）」：</p>
 *
 * <ul>
 *   <li>token 里不再出现白名单明文，服务端是作用域唯一权威；</li>
 *   <li>作用域可撤销（{@link #revoke}）——结束会话/改选中即失效，而非等 token 自然过期；</li>
 *   <li>作用域可审计——注册/拒绝都有服务端留痕。</li>
 * </ul>
 *
 * <p>TTL 由系统配置 {@code agent.chat.session-scope-ttl-seconds}（默认 43200s）驱动，登记时实时读取，
 * 改配置立即生效。内存态：进程内 ConcurrentHashMap + 过期时间戳，无需 Redis/DB。重启后旧 scopeRef
 * 失效，调用方按「未知 scopeRef → 空集（fail-closed 拒绝）」处理，绝不回退为「不限制」。</p>
 */
@Component
public class SessionScopeRegistry {

    private record Entry(Set<String> datasourceIds, long expiresAtMs) {
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final SystemConfigService configService;

    public SessionScopeRegistry(SystemConfigService configService) {
        this.configService = configService;
    }

    /** 登记数据源白名单，返回不透明 scopeRef。空集=显式「未勾选任何库」。 */
    public String register(Set<String> datasourceIds) {
        String scopeRef = UUID.randomUUID().toString();
        Set<String> scope = datasourceIds == null || datasourceIds.isEmpty()
                ? Set.of()
                : Set.copyOf(datasourceIds);
        long ttlMs = configService.getInt(
                SystemConfigService.KEY_AGENT_CHAT_SESSION_SCOPE_TTL_SECONDS,
                SystemConfigService.DEFAULT_AGENT_CHAT_SESSION_SCOPE_TTL_SECONDS) * 1000L;
        entries.put(scopeRef, new Entry(scope, System.currentTimeMillis() + ttlMs));
        return scopeRef;
    }

    /** 解析 scopeRef → 数据源白名单；未注册/已过期返回 null（调用方须 fail-closed）。 */
    public Set<String> resolve(String scopeRef) {
        if (scopeRef == null || scopeRef.isBlank()) {
            return null;
        }
        Entry e = entries.get(scopeRef);
        if (e == null) {
            return null;
        }
        if (System.currentTimeMillis() > e.expiresAtMs()) {
            entries.remove(scopeRef);
            return null;
        }
        return e.datasourceIds();
    }

    /** 撤销某作用域（会话结束/改选中）。幂等。 */
    public void revoke(String scopeRef) {
        if (scopeRef != null) {
            entries.remove(scopeRef);
        }
    }

    /**
     * 定期清理过期登记态：孤儿 scopeRef（会话结束只 revoke 最新一个，历史轮次的引用不再被 resolve）
     * 靠这里兜底移除，防止进程内 map 随对话轮次无界累积。
     */
    @Scheduled(fixedRate = 300_000)
    public void sweepExpired() {
        long now = System.currentTimeMillis();
        entries.forEach((scopeRef, entry) -> {
            if (now > entry.expiresAtMs()) {
                entries.remove(scopeRef);
            }
        });
    }
}
