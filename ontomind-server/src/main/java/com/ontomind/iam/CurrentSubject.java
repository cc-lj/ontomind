package com.ontomind.iam;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.auth.model.User;
import com.ontomind.auth.repository.UserRepository;
import com.ontomind.iam.model.IamIdentity;
import com.ontomind.iam.repository.IamIdentityRepository;
import com.ontomind.mcp.model.McpRequestContext;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Map;
import java.util.Set;

/**
 * 从 SecurityContext 解析归一化 Subject。
 * <p>规则：无请求上下文（后台线程/异步推理）→ 内部服务（service-internal）；
 * internal-service → 解析服务主体身份（fail-closed：无身份则匿名）；
 * 真实 JWT 用户 → 查 iam_identity；匿名/查无身份 → 匿名（fail-closed）。</p>
 */
@Component
@RequiredArgsConstructor
public class CurrentSubject {

    private static final String INTERNAL_SERVICE = "internal-service";
    private static final String SERVICE_SOURCE = "service";
    private static final String SVC_PREFIX = "svc:";
    private static final String ANONYMOUS = "anonymousUser";

    private final UserRepository userRepository;
    private final IamIdentityRepository identityRepository;
    private final ObjectMapper objectMapper;
    private final GrantCache cache;
    private final ObjectProvider<McpRequestContext> mcpRequestContextProvider;
    private final SessionTokenService sessionTokenService;
    private final SessionScopeRegistry sessionScopeRegistry;

    public Subject resolve() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            // 无请求上下文（后台线程）→ 视为内部服务（解析其身份）
            return resolveServiceIdentity(INTERNAL_SERVICE);
        }
        Object principal = auth.getPrincipal();
        if (principal == null) {
            return Subject.anonymousSubject();
        }
        String name = String.valueOf(principal);
        if (ANONYMOUS.equals(name)) {
            return Subject.anonymousSubject();
        }
        boolean internalService = INTERNAL_SERVICE.equals(name) || name.startsWith(SVC_PREFIX);
        if (internalService) {
            // agent 直连 /mcp 时，InternalServiceAuthFilter 注入服务主体身份；若 bridge 同时通过
            // X-Ontomind-User 头转发了真实终端用户，则按该用户解析（使 IAM 细粒度授权对
            // 「用户经智能体调用工具」生效）。转发身份查无此人时 fail-closed 为匿名，绝不回退服务主体越权。
            String forwarded = resolveForwardedUsername();
            if (forwarded != null) {
                if (forwarded.startsWith(SVC_PREFIX)) {
                    // 服务主体会话 token（Dots/值守等自主任务由服务端调度器签发）：解析为对应服务主体
                    // （如 role-org-admin），使自主 agent 的 terminal 也能按服务主体读数据，而非匿名。
                    return resolveServiceIdentity(forwarded.substring(SVC_PREFIX.length()));
                }
                return cache.getUserSubject(forwarded, () -> userRepository.findByUsernameIgnoreCase(forwarded)
                        .flatMap(u -> identityRepository.findById(u.getId())
                                .map(i -> Subject.user(i.getId(), i.getDisplayName() != null ? i.getDisplayName() : forwarded,
                                        parseAttributes(i), u.getRole() == User.UserRole.ADMIN)))
                        .orElse(Subject.anonymousSubject()));
            }
            // 内部 HTTP 直连（agent 的 terminal/execute code 经 REST 回退取数）未转发 X-Ontomind-User
            // → fail-closed 匿名，堵住「代码执行回退经 internal-auth-bypass 以服务主体越权读数据」的横向越权。
            // 后台线程（无 SecurityContext，auth==null）不进入此分支，仍按 internal-service 放行
            // （概览重算/推理物化/知识写入等内部任务需要）。
            return Subject.anonymousSubject();
        }
        // 真实用户：username → 缓存归一化 Subject（id + 属性，供 ABAC）
        return cache.getUserSubject(name, () -> userRepository.findByUsernameIgnoreCase(name)
                .flatMap(u -> identityRepository.findById(u.getId())
                        .map(i -> Subject.user(i.getId(), i.getDisplayName() != null ? i.getDisplayName() : name,
                                parseAttributes(i), u.getRole() == User.UserRole.ADMIN)))
                .orElse(Subject.anonymousSubject()));
    }

    /** 读取 MCP 请求转发的终端用户 username；非请求上下文（ObjectProvider 解析失败）或未转发返回 null。 */
    private String resolveForwardedUsername() {
        try {
            McpRequestContext ctx = mcpRequestContextProvider.getIfAvailable();
            if (ctx != null && ctx.getUsername() != null && !ctx.getUsername().isBlank()) {
                return ctx.getUsername();
            }
        } catch (Exception ignored) {
            // 后台线程无请求作用域，忽略
        }
        // REST 直连路径（agent 的 terminal/execute code 经 /api/v1/** 取数）：
        // 仅按服务端签发的会话 token（X-Ontomind-Session-Token）解析身份——token 密钥服务端独占，
        // terminal 无法伪造，是「用户经智能体」代码执行的身份唯一权威来源。
        // 不再信任 X-Ontomind-User 头（LLM 可随意伪造任意用户名横向越权）；token 缺失或校验失败
        // 一律 fail-closed 返回 null → 上层 resolve() 解析为匿名。MCP 路径的身份经 McpRequestContext
        // 单独处理（McpJsonRpcController 读 X-Ontomind-User + X-API-Key 鉴权），不受本方法影响。
        try {
            ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attrs != null) {
                HttpServletRequest req = attrs.getRequest();
                String sessionToken = req.getHeader("X-Ontomind-Session-Token");
                if (sessionToken != null && !sessionToken.isBlank()) {
                    return sessionTokenService.resolve(sessionToken.trim());
                }
            }
        } catch (Exception ignored) {
            // 非 servlet 请求上下文（如消息驱动），忽略
        }
        return null;
    }

    /**
     * 当前请求的数据源收口范围（会话级 IAM 收口到 dataSourceId）。
     * <p>读取请求头 {@code X-Ontomind-Session-Token}，解析 v2 范围化 token 携带的 scopeRef，再从服务端
     * 作用域注册表（{@link SessionScopeRegistry}）解析数据源白名单：
     * <ul>
     *   <li>null：无范围化 token（前端 JWT、v1 服务 token、无请求上下文）→ 不限制；</li>
     *   <li>空集：scopeRef 未知/已撤销/已过期，或显式「未勾选任何库」→ 禁止访问任何数据源（fail-closed）；</li>
     *   <li>非空：仅允许访问这些数据源 ID。</li>
     * </ul>
     * 供数据源访问层（DatasourceGuard / DataSourceController / McpToolService）强制收口。</p>
     */
    public Set<String> resolveDatasourceScope() {
        try {
            ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attrs != null) {
                HttpServletRequest req = attrs.getRequest();
                String sessionToken = req.getHeader("X-Ontomind-Session-Token");
                if (sessionToken != null && !sessionToken.isBlank()) {
                    SessionTokenService.ResolvedToken r = sessionTokenService.resolveToken(sessionToken.trim());
                    if (r != null) {
                        String scopeRef = r.scopeRef();
                        if (scopeRef == null) {
                            return null; // v1：不限制
                        }
                        // 作用域登记态删除/过期/未知 → fail-closed 空集，绝不回退「不限制」
                        Set<String> scope = sessionScopeRegistry.resolve(scopeRef);
                        return scope == null ? Set.of() : scope;
                    }
                }
            }
        } catch (Exception ignored) {
            // 非 servlet 请求上下文（后台线程），无收口范围
        }
        return null;
    }

    private Subject resolveServiceIdentity(String externalId) {
        return identityRepository.findBySourceAndExternalId(SERVICE_SOURCE, externalId)
                .map(i -> Subject.service(i.getId(), i.getDisplayName() != null ? i.getDisplayName() : "内部服务"))
                .orElse(Subject.anonymousSubject());
    }

    private Map<String, Object> parseAttributes(IamIdentity identity) {
        if (identity.getAttributesJson() == null || identity.getAttributesJson().isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(identity.getAttributesJson(), new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            return Map.of();
        }
    }
}
