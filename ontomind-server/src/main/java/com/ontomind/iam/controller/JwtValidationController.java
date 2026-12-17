package com.ontomind.iam.controller;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.response.Result;
import com.ontomind.common.security.JwtTokenProvider;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JWT 校验（供 agent 侧 require_auth 委托验签）。
 *
 * <p>背景：agent 原本在本地用共享 JWT_SECRET 验签，但 terminal/execute_code 与 agent 同容器，
 * 能经 {@code /proc/<pid>/environ} 读到 JWT_SECRET 自签任意用户 JWT 横向越权。为彻底消除该向量，
 * 把 JWT_SECRET 从 agent 容器移除，改由本端点（仅服务端持有 JWT_SECRET）集中验签并回传 claims。</p>
 *
 * <p>本端点只做「验签 + 回传 claims」，不铸币、不授权，且仅内部直连（无 X-Real-IP，由
 * InternalServiceAuthFilter 注入 OPERATOR）可达；即便 terminal 调用，也只会拿到与入参 JWT 等价的
 * claims（而 terminal 无 JWT_SECRET 已无法伪造他人 JWT），无越权价值。</p>
 */
@RestController
@RequestMapping("/api/v1/agent")
@RequiredArgsConstructor
@Tag(name = "JWT 校验", description = "供智能体委托服务端集中验签 JWT")
public class JwtValidationController {

    private final JwtTokenProvider jwtTokenProvider;

    @PostMapping("/validate-jwt")
    @Operation(summary = "校验 JWT 并回传 claims（内部接口）")
    public Result<Map<String, Object>> validateJwt(@RequestBody Map<String, String> request) {
        String token = request == null ? null : request.get("token");
        if (token == null || token.isBlank()) {
            throw new BusinessException(401, "缺少 token");
        }
        try {
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("sub", jwtTokenProvider.getUsernameFromToken(token));
            claims.put("role", jwtTokenProvider.getRoleFromToken(token));
            claims.put("tenantId", jwtTokenProvider.getTenantIdFromToken(token));
            return Result.success(claims);
        } catch (Exception e) {
            // getUsernameFromToken/getRoleFromToken 对无效/过期/签名错误抛 BusinessException(默认 500)，
            // 统一归一为 401（无效凭据），避免 agent 侧把「JWT 无效」误判为服务端 500 故障。
            throw new BusinessException(401, "无效的 JWT");
        }
    }
}
