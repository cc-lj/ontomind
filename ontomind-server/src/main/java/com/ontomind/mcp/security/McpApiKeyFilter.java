package com.ontomind.mcp.security;

import com.ontomind.mcp.service.McpApiKeyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * MCP API Key 认证过滤器
 * 为 MCP 端点提供 API Key 认证，支持：
 * ① 静态环境变量配置（MCP_API_KEY，兜底）
 * ② 数据库动态 Key 管理（平台内生成/销毁/启停）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class McpApiKeyFilter extends OncePerRequestFilter {

    private final McpApiKeyService apiKeyService;

    @Value("${mcp.security.enabled:false}")
    private boolean securityEnabled;

    @Value("${mcp.security.api-key:}")
    private String staticApiKey;

    @Value("${mcp.security.header-name:X-API-Key}")
    private String headerName;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        // 如果安全功能未启用，直接放行
        if (!securityEnabled) {
            filterChain.doFilter(request, response);
            return;
        }

        // 如果未配置静态 API Key 且数据库中没有任何 key，自动放行
        // 避免 MCP_API_KEY 为空时所有内部服务请求被 401 拦截
        if (staticApiKey == null || staticApiKey.isBlank()) {
            try {
                long keyCount = apiKeyService.getApiKeys(PageRequest.of(0, 1)).getTotalElements();
                if (keyCount == 0) {
                    filterChain.doFilter(request, response);
                    return;
                }
            } catch (Exception e) {
                // 数据库不可用时降级放行
                filterChain.doFilter(request, response);
                return;
            }
        }

        // JWT 已认证的平台用户（前端页面内调用）直接放行，无需 API Key
        var auth = org.springframework.security.core.context.SecurityContextHolder
                .getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getPrincipal())) {
            filterChain.doFilter(request, response);
            return;
        }

        // 内部直连请求放行（Agent 等内部服务直连，不经过 Nginx 代理）
        // 无 X-Real-IP header 说明未经过 Nginx，是内部服务间直连，无需 API Key
        String realIp = request.getHeader("X-Real-IP");
        if (realIp == null || realIp.isBlank()) {
            filterChain.doFilter(request, response);
            return;
        }

        // 获取请求中的 API Key
        String providedKey = request.getHeader(headerName);

        // 也支持查询参数方式传递
        if (providedKey == null) {
            providedKey = request.getParameter("api_key");
        }

        // 未提供 Key
        if (providedKey == null || providedKey.isBlank()) {
            log.warn("MCP API Key 缺失: remoteAddr={}", request.getRemoteAddr());
            sendUnauthorized(response, "Missing API Key");
            return;
        }

        // ① 优先匹配静态环境变量（兜底）
        if (staticApiKey != null && !staticApiKey.isBlank()) {
            if (providedKey.equals(staticApiKey)) {
                log.debug("MCP API Key 验证通过（静态配置）");
                filterChain.doFilter(request, response);
                return;
            }
            // 静态 Key 不匹配，继续尝试数据库
        }

        // ② 查数据库进行 SHA-256 匹配
        try {
            var matchedKey = apiKeyService.validateApiKey(providedKey);
            if (matchedKey != null) {
                log.debug("MCP API Key 验证通过: name={}, id={}", matchedKey.getName(), matchedKey.getId());
                filterChain.doFilter(request, response);
                return;
            }
        } catch (Exception e) {
            // 数据库可能未就绪，如果配置了静态 Key 且已匹配则不会走到这里
            log.warn("MCP API Key 数据库查询失败: {}", e.getMessage());
        }

        // ③ 都没有匹配 → 401
        log.warn("MCP API Key 验证失败: remoteAddr={}", request.getRemoteAddr());
        sendUnauthorized(response, "Invalid API Key");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // 只对 /mcp 及 /mcp/** 路径进行过滤，但放行健康检查
        String path = request.getRequestURI();
        if (path.equals("/mcp/health")) {
            return true;  // 健康检查不需要 API Key
        }
        return !path.equals("/mcp") && !path.startsWith("/mcp/");
    }

    private void sendUnauthorized(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"error\":\"Unauthorized\",\"message\":\"" + message + "\"}");
    }

    /**
     * 判断是否为内部 Docker 网络请求
     * Docker 默认网段：172.16.0.0/12（172.16.x.x ~ 172.31.x.x）
     * 以及 localhost（127.0.0.1）
     */
    private boolean isInternalDockerNetwork(String addr) {
        if (addr == null) return false;
        // localhost
        if ("127.0.0.1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr)) return true;
        // Docker 网段 172.16.0.0/12
        if (addr.startsWith("172.")) {
            try {
                int second = Integer.parseInt(addr.split("\\.")[1]);
                return second >= 16 && second <= 31;
            } catch (Exception e) {
                return false;
            }
        }
        // Docker 自定义 bridge 网段 192.168.0.0/16
        if (addr.startsWith("192.168.")) return true;
        // 私有网络 10.0.0.0/8
        if (addr.startsWith("10.")) return true;
        return false;
    }
}
