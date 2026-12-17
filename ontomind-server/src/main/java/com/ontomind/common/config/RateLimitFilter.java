package com.ontomind.common.config;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 简单速率限制过滤器（基于内存），防止暴力登录和 API 滥用。
 * 生产环境建议配合 nginx limit_req 使用。
 *
 * 限流策略：
 * - 按 IP 限流（非 IP:path），防止按端点绕过
 * - 敏感路径（登录/注册/恢复）使用独立的严格计数器
 * - 定期清理过期窗口，防止内存泄漏
 *
 * 配置项（application.yml）：
 * - rate-limit.enabled: 是否启用限流（默认 true）
 * - rate-limit.api.max-requests-per-minute: 普通 API 每 IP 每分钟上限（默认 300）
 * - rate-limit.sensitive.max-requests-per-minute: 敏感接口每 IP 每分钟上限（默认 10）
 * - rate-limit.window-ms: 限流窗口大小毫秒（默认 60000）
 * - rate-limit.cleanup-interval-ms: 过期窗口清理间隔毫秒（默认 120000）
 * - rate-limit.max-window-entries: 最大窗口数（默认 10000）
 * - rate-limit.skip-internal: 是否跳过内部服务直连请求（无 X-Real-IP 头）的限流（默认 true）
 * - rate-limit.read.max-requests-per-minute: 读请求（GET/HEAD/OPTIONS）每 IP 每分钟上限（默认 5000）。
 *   读请求独立计数且阈值更高：前端多个工作台页面会批量自动刷新，与写请求共用普通阈值会误伤正常使用。
 */
@Slf4j
@Component
public class RateLimitFilter implements Filter {

    @Value("${rate-limit.enabled:true}")
    private boolean enabled;

    /** 每个 IP 每分钟最大请求数（登录等敏感接口） */
    @Value("${rate-limit.sensitive.max-requests-per-minute:10}")
    private int sensitiveMaxRequestsPerMinute;

    /** 每个 IP 每分钟最大请求数（普通 API） */
    @Value("${rate-limit.api.max-requests-per-minute:1000}")
    private int apiMaxRequestsPerMinute;

    /** 每个 IP 每分钟最大请求数（读请求：GET/HEAD/OPTIONS） */
    @Value("${rate-limit.read.max-requests-per-minute:5000}")
    private int readMaxRequestsPerMinute;

    /** 窗口大小（毫秒） */
    @Value("${rate-limit.window-ms:60000}")
    private long windowMs;

    /** 清理间隔（毫秒）：每 2 分钟清理一次过期窗口 */
    @Value("${rate-limit.cleanup-interval-ms:120000}")
    private long cleanupIntervalMs;

    /** 最大窗口数：超过此数量强制清理，防止恶意 IP 洪水 */
    @Value("${rate-limit.max-window-entries:10000}")
    private int maxWindowEntries;

    /** 是否跳过内部服务直连请求（未经过 Nginx、无 X-Real-IP 头）的限流 */
    @Value("${rate-limit.skip-internal:true}")
    private boolean skipInternalRequests;

    /** 需要限流的敏感路径前缀 */
    private static final String[] SENSITIVE_PATHS = {
            "/api/v1/auth/login",
            "/api/v1/auth/register",
            "/api/v1/system/backup/restore",
    };

    private final ConcurrentHashMap<String, RateWindow> windows = new ConcurrentHashMap<>();
    private final ScheduledExecutorService cleanupExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "rate-limit-cleanup");
        t.setDaemon(true);
        return t;
    });

    private static class RateWindow {
        final long windowStartMs;
        final AtomicInteger counter = new AtomicInteger(0);

        RateWindow(long windowStartMs) {
            this.windowStartMs = windowStartMs;
        }

        boolean isExpired(long now, long windowMs) {
            return now - windowStartMs > windowMs;
        }
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        // 限流开关：关闭时直接放行
        if (!enabled) {
            chain.doFilter(request, response);
            return;
        }

        if (!(request instanceof HttpServletRequest httpRequest)
                || !(response instanceof HttpServletResponse httpResponse)) {
            chain.doFilter(request, response);
            return;
        }

        // 内部服务直连（Agent/MCP/Notebook 不经 Nginx，无 X-Real-IP 头）不参与 IP 限流，
        // 与 InternalServiceAuthFilter 的「无 X-Real-IP 即内部直连」约定保持一致。
        // 否则内部服务的批量 fan-out 请求会被归到容器 IP 上，误触 429 并刷屏。
        if (skipInternalRequests && isInternalDirectRequest(httpRequest)) {
            chain.doFilter(request, response);
            return;
        }

        String path = httpRequest.getRequestURI();
        String clientIp = getClientIp(httpRequest);

        // 确定限流 key 和阈值：
        // - 敏感路径使用独立的严格计数器 (IP + 路径前缀)
        // - 读请求（GET/HEAD/OPTIONS）使用独立的高阈值计数器 (IP:read)，
        //   避免前端工作台批量自动刷新的只读请求被普通阈值误伤
        // - 普通写 API 使用全局 IP 计数器（防止按端点绕过）
        int maxRequests = apiMaxRequestsPerMinute;
        String rateKey = clientIp; // 默认：按 IP 全局限流

        boolean isRead = isReadRequest(httpRequest.getMethod());

        // 敏感路径仅对写操作（POST）限流：登录/注册/恢复都是 POST；
        // GET 的 SSE 进度流、恢复记录列表等长连接/只读请求不应被前缀误伤触发 429
        boolean isSensitiveWrite = "POST".equalsIgnoreCase(httpRequest.getMethod());
        if (isSensitiveWrite) {
            for (String sensitive : SENSITIVE_PATHS) {
                if (path.startsWith(sensitive)) {
                    maxRequests = sensitiveMaxRequestsPerMinute;
                    rateKey = clientIp + ":" + sensitive; // 敏感路径独立计数
                    break;
                }
            }
        }

        // 读请求独立计数，使用更高的阈值（默认 5000/分钟），不挤占写请求配额
        if (isRead) {
            maxRequests = readMaxRequestsPerMinute;
            rateKey = clientIp + ":read";
        }

        // 容量保护：超过上限时强制清理过期条目
        if (windows.size() > maxWindowEntries) {
            cleanupExpiredWindows();
        }

        long now = System.currentTimeMillis();
        RateWindow window = windows.compute(rateKey, (k, existing) -> {
            if (existing == null || existing.isExpired(now, windowMs)) {
                return new RateWindow(now);
            }
            return existing;
        });

        int count = window.counter.incrementAndGet();

        if (count > maxRequests) {
            log.warn("速率限制触发: ip={}, path={}, count={}, max={}, key={}",
                    clientIp, path, count, maxRequests, rateKey);
            httpResponse.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            httpResponse.setContentType("application/json;charset=UTF-8");
            httpResponse.getWriter().write(
                    "{\"code\":429,\"message\":\"请求过于频繁，请稍后重试\"}");
            return;
        }

        chain.doFilter(request, response);
    }

    @Override
    public void init(FilterConfig filterConfig) {
        if (!enabled) {
            log.info("RateLimitFilter 已禁用（rate-limit.enabled=false）");
            return;
        }
        // 启动定时清理任务
        cleanupExecutor.scheduleWithFixedDelay(
                this::cleanupExpiredWindows,
                cleanupIntervalMs,
                cleanupIntervalMs,
                TimeUnit.MILLISECONDS
        );
        log.info("RateLimitFilter 已初始化，写API阈值: {}次/分钟，读API阈值: {}次/分钟，敏感阈值: {}次/分钟，清理间隔: {}ms，最大窗口数: {}",
                apiMaxRequestsPerMinute, readMaxRequestsPerMinute, sensitiveMaxRequestsPerMinute, cleanupIntervalMs, maxWindowEntries);
    }

    @Override
    public void destroy() {
        cleanupExecutor.shutdown();
        try {
            if (!cleanupExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                cleanupExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            cleanupExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        windows.clear();
    }

    /** 清理所有过期的限流窗口，防止内存泄漏 */
    private void cleanupExpiredWindows() {
        long now = System.currentTimeMillis();
        int removed = 0;
        Iterator<Map.Entry<String, RateWindow>> it = windows.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, RateWindow> entry = it.next();
            if (entry.getValue().isExpired(now, windowMs)) {
                it.remove();
                removed++;
            }
        }
        if (removed > 0) {
            log.debug("RateLimitFilter 清理了 {} 个过期窗口，剩余 {} 个", removed, windows.size());
        }
    }

    /** 判断是否为内部服务直连：未经过 Nginx 转发（无 X-Real-IP 头）。
     *  与 {@link com.ontomind.common.security.InternalServiceAuthFilter} 的约定保持一致。 */
    private boolean isInternalDirectRequest(HttpServletRequest request) {
        String realIp = request.getHeader("X-Real-IP");
        return realIp == null || realIp.isBlank();
    }

    /** 判断是否为只读请求（GET/HEAD/OPTIONS） */
    private boolean isReadRequest(String method) {
        return "GET".equalsIgnoreCase(method)
                || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method);
    }

    /** 获取客户端真实 IP（处理代理/nginx 转发） */
    private String getClientIp(HttpServletRequest request) {
        String xForwardedFor = request.getHeader("X-Forwarded-For");
        if (xForwardedFor != null && !xForwardedFor.isBlank()) {
            return xForwardedFor.split(",")[0].trim();
        }
        String xRealIp = request.getHeader("X-Real-IP");
        if (xRealIp != null && !xRealIp.isBlank()) {
            return xRealIp.trim();
        }
        return request.getRemoteAddr();
    }
}
