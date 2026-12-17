package com.ontomind.common.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 内部服务鉴权旁路过滤器
 *
 * 内部服务（Agent / MCP / Notebook）调用 /api/v1/** 业务接口时不携带 JWT，
 * 依赖 permitAll 才能访问。给写接口加 hasAnyRole('ADMIN','OPERATOR') 后，
 * 这些内部调用会因匿名而 403。本过滤器复用 {@code McpApiKeyFilter} 的约定——
 * 未经过 Nginx 的内部直连请求不携带 X-Real-IP 头——为其注入 OPERATOR 身份，
 * 使内部服务仍可写，同时外部 VIEWER / 匿名请求仍被方法级安全拦截。
 */
@Slf4j
@Component
public class InternalServiceAuthFilter extends OncePerRequestFilter {

    @Value("${security.internal-auth-bypass:true}")
    private boolean bypassEnabled;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        // 开关关闭时不注入
        if (!bypassEnabled) {
            filterChain.doFilter(request, response);
            return;
        }

        // 已有 JWT 认证（前端登录用户）则保留真实角色，不覆盖
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getPrincipal())) {
            filterChain.doFilter(request, response);
            return;
        }

        // 内部直连（未经过 Nginx，无 X-Real-IP）→ 注入 OPERATOR 身份
        String realIp = request.getHeader("X-Real-IP");
        if (realIp == null || realIp.isBlank()) {
            // 按 X-Service-Name 区分具体服务（agent/notebook/mcp），缺省回退 internal-service
            String serviceName = request.getHeader("X-Service-Name");
            String principal = (serviceName != null && !serviceName.isBlank())
                    ? "svc:" + serviceName.trim()
                    : "internal-service";
            var operatorAuth = new UsernamePasswordAuthenticationToken(
                    principal, null,
                    List.of(new SimpleGrantedAuthority("ROLE_OPERATOR")));
            SecurityContextHolder.getContext().setAuthentication(operatorAuth);
            log.debug("内部服务直连，注入 OPERATOR 身份: {} {} {}", request.getMethod(), request.getRequestURI(), principal);
        }

        filterChain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        // MCP 端点也走内部直连旁路：agent 调 /mcp 不带 JWT，且 /mcp 不在 /api/v1/** 内，
        // 若跳过本过滤器，Spring Security 会注入 anonymousUser，CurrentSubject.resolve()
        // 把它解析为匿名，ToolAccessGuard 对 MCP 工具调用返回「未认证」——种子的 internal-service
        // 身份根本不会被查到。这里对内部直连（无 X-Real-IP）注入 internal-service OPERATOR 身份，
        // 使 CurrentSubject 按服务主体放行。
        if (path.equals("/mcp") || path.startsWith("/mcp/")) {
            return false;
        }
        // 仅作用于业务 API；跳过认证、管理、swagger、actuator 等端点
        if (!path.startsWith("/api/v1/")) {
            return true;
        }
        return path.startsWith("/api/v1/auth/");
    }
}
