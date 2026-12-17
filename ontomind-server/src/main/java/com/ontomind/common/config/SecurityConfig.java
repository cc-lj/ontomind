package com.ontomind.common.config;

import com.ontomind.common.security.InternalServiceAuthFilter;
import com.ontomind.common.security.JwtAuthenticationFilter;
import com.ontomind.mcp.security.McpApiKeyFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

/**
 * Spring Security 配置
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final InternalServiceAuthFilter internalServiceAuthFilter;
    private final RateLimitFilter rateLimitFilter;
    private final McpApiKeyFilter mcpApiKeyFilter;

    @Value("${security.permit-all:false}")
    private boolean permitAll;

    /**
     * 密码编码器
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * 安全过滤链配置
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOriginPatterns(List.of("*"));
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                // 启用 CORS
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                // 禁用 CSRF（REST API 使用 JWT 认证）
                .csrf(AbstractHttpConfigurer::disable)
                // 禁用 Session（无状态认证）
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // 授权规则
                .authorizeHttpRequests(auth -> {
                    if (permitAll) {
                        // 开发模式：放行所有请求
                        auth.anyRequest().permitAll();
                    } else {
                        auth
                                // 放行公开接口
                                .requestMatchers(
                                        "/error",       // Tomcat error dispatch 路径，避免 sendError 触发的错误转发被 Security 拦截返回 403
                                        "/api/v1/auth/**",
                                        "/swagger-ui/**",
                                        "/swagger-ui.html",
                                        "/v3/api-docs/**",
                                        "/actuator/health",
                                        "/api/v1/health",
                                        "/api/v1/file-uploads",
                                        "/api/v1/file-uploads/**",
                                        // 文件夹管理接口（供 Notebook AI / MCP 查询非结构化数据目录结构）
                                        "/api/v1/folders",
                                        "/api/v1/folders/**",
                                        // 模型配置接口（供 Agent 服务调用获取 API Key）
                                        "/api/v1/model-providers/**",
                                        "/api/v1/model-configs/**",
                                        // 外部 MCP 服务启用列表（供 Agent 内部拉取，免 JWT）
                                        "/api/v1/mcp/servers/enabled",
                                        // 外部 MCP 服务通用探测（供 Agent 拉取域工具 discover 结果注入提示词，免 JWT）
                                        "/api/v1/mcp/servers/*/probe",
                                        // MCP 端点（供 Hermes 等智能体调用）
                                        "/mcp/**",
                                        // 本体管理接口（Markdown 导入等）
                                        "/api/v1/ontologies/**",
                                        // 业务规则管理接口（SWRL 规则 CRUD）
                                        "/api/v1/rules/**",
                                        // 本体API服务配置接口
                                        "/api/v1/api-service-configs/**",
                                        // 多知识库接口（供 Agent 内部调用）
                                        "/api/v1/multi-kb/**",
                                        // 知识库列表接口（供 Agent 查询已实例化的知识库）
                                        "/api/v1/knowledge-bases/**",
                                        // 实例化任务接口（供 Agent 查询任务列表）
                                        "/api/v1/instantiation/**",
                                        // 本体实例管理接口（命名图 CRUD）
                                        "/api/v1/instances/**",
                                        // SHACL 形状/校验/违规看板接口（读接口公开，写接口由方法级 @PreAuthorize 保护）
                                        "/api/v1/shacl/**",
                                        // 租户接口（供 Agent 内部调用映射 tenantId → name）
                                        "/api/v1/tenants/**",
                                        // 数据源管理接口（供 Agent 内部调用读取数据库表数据）
                                        "/api/v1/datasources/**",
                                        // 多表关系发现（表关系语义构建工作台）
                                        "/api/v1/table-relationships/**",
                                        // 本体查询 API（对外暴露的 SPARQL / NL 查询接口）
                                        "/api/v1/query/**",
                                        // SWRL 规则溯源查询
                                        "/api/v1/provenance/**",
                                        // 备份/恢复 SSE 流式进度（避免 SseEmitter 内部异步 dispatch 被 Security 拦截报 AccessDenied）
                                        "/api/v1/system/backup/restore/stream/**",
                                        "/api/v1/system/backup/stream/**"
                                ).permitAll()
                                // 决策审计：仅放行 POST 上报（Agent 内部 fire-and-forget），
                                // 列表/详情/任务流程/批量删除均需认证（批量删除另要求 ADMIN 角色）
                                .requestMatchers(HttpMethod.POST, "/api/v1/decisions").permitAll()
                                // 其他请求需认证
                                .anyRequest().authenticated();
                    }
                })
                // 添加速率限制过滤器（在 JWT 过滤器之前执行）
                .addFilterBefore(rateLimitFilter, UsernamePasswordAuthenticationFilter.class)
                // 添加 JWT 过滤器
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                // 添加内部服务鉴权旁路过滤器（在 JWT 之后，为无 X-Real-IP 的内部直连注入 OPERATOR）
                .addFilterBefore(internalServiceAuthFilter, UsernamePasswordAuthenticationFilter.class)
                // MCP API Key 认证（在内部服务旁路之后：内部直连经 internal-service 主体或
                // 无 X-Real-IP 放行；外部经 Nginx 带 X-Real-IP 的 /mcp 调用须校验 API Key）
                .addFilterBefore(mcpApiKeyFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
