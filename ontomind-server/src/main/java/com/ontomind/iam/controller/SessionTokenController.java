package com.ontomind.iam.controller;

import com.ontomind.agenttoken.model.AgentApiToken;
import com.ontomind.agenttoken.service.AgentApiTokenService;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.response.Result;
import com.ontomind.iam.SessionScopeRegistry;
import com.ontomind.iam.SessionTokenService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 终端用户会话 Token 签发（供 agent 侧 terminal/execute_code 直连平台 REST 时换取身份）。
 *
 * <p>鉴权口径与 {@code CurrentSubject.resolve()} 一致：JWT 路径仅接受<b>真实 JWT 登录用户</b>
 * （principal 为 username），拒绝匿名与 internal-service/svc: 服务主体——防止 terminal
 * 在 agent 容器内伪造 {@code X-Ontomind-User} 头或 JWT 直接为任意用户铸币。</p>
 *
 * <p>例外：{@code /from-api-token} 仅对内部服务直连开放，用于「API Token 鉴权、无 JWT」路径
 * 按 token 绑定用户名铸币（token 本身即凭据，外部持有者无法直接调用）。</p>
 */
@RestController
@RequestMapping("/api/v1/agent/session-token")
@RequiredArgsConstructor
@Tag(name = "终端会话 Token", description = "为智能体代码执行工具签发短时用户身份 token")
public class SessionTokenController {

    private final SessionTokenService sessionTokenService;
    private final SessionScopeRegistry sessionScopeRegistry;
    private final AgentApiTokenService agentApiTokenService;

    @PostMapping
    @Operation(summary = "为当前登录用户签发短时会话 token（可选按数据源 ID 白名单收口，白名单登记在服务端）")
    public Result<Map<String, Object>> mint(@RequestBody(required = false) Map<String, Object> req) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String name = (auth != null && auth.isAuthenticated()) ? String.valueOf(auth.getPrincipal()) : null;
        if (name == null || "anonymousUser".equals(name)
                || "internal-service".equals(name) || name.startsWith("svc:")) {
            throw new BusinessException(401, "未认证，无法签发会话 token");
        }
        return Result.success(mintForUser(name, req));
    }

    /**
     * 本体智能体对外 API Token（ontoagent_）换取短时会话 token。
     *
     * <p>供 agent 在「API Token 鉴权、无 JWT」路径使用：agent 内部直连本接口，token 本身即凭据，
     * 后端按 token 绑定的 username 签发——替代 REST 侧不信任、因而无效的 {@code X-Ontomind-User} 头。</p>
     *
     * <p>仅内部服务直连可调：外部持 API Token 不能直接换平台会话 token（避免绕过 agent 的鉴权与审计）。</p>
     */
    @PostMapping("/from-api-token")
    @Operation(summary = "用对外 API Token 换取短时会话 token（仅内部服务直连）")
    public Result<Map<String, Object>> mintFromApiToken(@RequestBody(required = false) Map<String, Object> req) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String name = (auth != null && auth.isAuthenticated()) ? String.valueOf(auth.getPrincipal()) : null;
        boolean internal = name != null && ("internal-service".equals(name) || name.startsWith("svc:"));
        if (!internal) {
            throw new BusinessException(401, "仅内部服务可换取会话 token");
        }
        Object rawToken = req == null ? null : req.get("apiToken");
        String apiToken = rawToken == null ? "" : rawToken.toString().trim();
        if (apiToken.isEmpty()) {
            throw new BusinessException(400, "apiToken 不能为空");
        }
        // 仅接受本体智能体作用域（ontoagent_）：本接口只被 agent 的 /chat、/chat/stream 使用，
        // 而这两条路由的 require_auth 也只校验 AGENT scope。不接受 ontonb_，保持两个作用域隔离。
        AgentApiToken matched = agentApiTokenService.validateToken(apiToken, AgentApiTokenService.SCOPE_AGENT);
        if (matched == null) {
            throw new BusinessException(401, "无效的 API Token");
        }
        return Result.success(mintForUser(matched.getUsername(), req));
    }

    /** 解析数据源白名单并签发（未传 datasourceIds = v1 不限制；传入 = v2 范围化，白名单登记在服务端）。 */
    private Map<String, Object> mintForUser(String username, Map<String, Object> req) {
        Set<String> datasourceIds = null;
        Object raw = req == null ? null : req.get("datasourceIds");
        if (raw instanceof List<?> list) {
            datasourceIds = new LinkedHashSet<>();
            for (Object o : list) {
                if (o != null && !o.toString().isBlank()) {
                    datasourceIds.add(o.toString());
                }
            }
        }
        String token;
        String scopeRef = null;
        if (datasourceIds == null) {
            token = sessionTokenService.mint(username);
        } else {
            scopeRef = sessionScopeRegistry.register(datasourceIds);
            token = sessionTokenService.mintScoped(username, scopeRef);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("username", username);
        body.put("ttlSeconds", sessionTokenService.ttlSeconds());
        if (scopeRef != null) {
            body.put("scopeRef", scopeRef);
        }
        return body;
    }

    /**
     * 撤销作用域（会话结束/改选中）：使已签发的范围化 token 立即失效（服务端登记态删除）。
     * <p>token 本身是短时无状态的，但白名单登记态删除后，旧 token 的 scopeRef 解析为空 → 数据源访问
     * fail-closed 拒绝。幂等：重复/未知 scopeRef 无副作用。</p>
     */
    @PostMapping("/revoke")
    @Operation(summary = "撤销会话数据源作用域（使已签发范围化 token 立即失效）")
    public Result<Void> revoke(@RequestBody(required = false) Map<String, Object> req) {
        String scopeRef = null;
        Object raw = req == null ? null : req.get("scopeRef");
        if (raw != null && !raw.toString().isBlank()) {
            scopeRef = raw.toString();
        }
        sessionScopeRegistry.revoke(scopeRef);
        return Result.success(null);
    }

    /**
     * 固定服务主体会话 token 签发（供 A2A 自主 agent 无终端用户时换取默认数据访问身份）。
     *
     * <p>与 {@link #mint()} 互补：这里签发的是<b>固定</b>的 {@code svc:internal-service} 服务主体
     * （对应 role-org-admin，与 {@code AgentScheduleTaskExecutor} 为 Dots 签发的口径一致），
     * <b>不可指定任意用户</b>。仅内部服务直连（无 X-Real-IP，由 InternalServiceAuthFilter 注入
     * internal-service/svc: 主体）可调；真实 JWT 登录用户/匿名一律拒绝，杜绝「用户换服务身份」越权。</p>
     */
    @PostMapping("/service-token")
    @Operation(summary = "为内部服务主体签发固定服务身份会话 token（A2A/自主 agent 用）")
    public Result<Map<String, Object>> mintService() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String name = (auth != null && auth.isAuthenticated()) ? String.valueOf(auth.getPrincipal()) : null;
        boolean internal = name != null && ("internal-service".equals(name) || name.startsWith("svc:"));
        if (!internal) {
            throw new BusinessException(401, "仅内部服务可签发服务主体 token");
        }
        String token = sessionTokenService.mint("svc:internal-service");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("username", "svc:internal-service");
        body.put("ttlSeconds", sessionTokenService.ttlSeconds());
        return Result.success(body);
    }
}
