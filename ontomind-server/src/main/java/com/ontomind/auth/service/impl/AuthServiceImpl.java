package com.ontomind.auth.service.impl;

import com.ontomind.auth.model.LoginRequest;
import com.ontomind.auth.model.LoginResponse;
import com.ontomind.auth.model.RegisterRequest;
import com.ontomind.auth.model.User;
import com.ontomind.auth.repository.UserRepository;
import com.ontomind.auth.service.AuthService;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.security.JwtTokenProvider;
import com.ontomind.iam.IdentityProvisioner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 认证服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final IdentityProvisioner identityProvisioner;

    @Value("${app.default-tenant-id:default}")
    private String defaultTenantId;

    @Override
    @Transactional
    public LoginResponse login(LoginRequest request) {
        log.info("用户登录: {}", request.getUsername());

        // 大小写不敏感查找
        User user = userRepository.findByUsernameIgnoreCase(request.getUsername())
                .orElseThrow(() -> new BusinessException(401, "用户名或密码错误"));

        if (user.getStatus() != User.UserStatus.ACTIVE) {
            throw new BusinessException(403, "账号已被禁用");
        }

        if (!passwordEncoder.matches(request.getPassword(), user.getPasswordHash())) {
            throw new BusinessException(401, "用户名或密码错误");
        }

        // 更新最近登录时间
        user.setLastLoginAt(LocalDateTime.now());
        userRepository.save(user);

        String token = jwtTokenProvider.generateToken(
                user.getUsername(), user.getRole().name().toLowerCase(), user.getTenantId());

        log.info("用户登录成功: {}", user.getUsername());
        return LoginResponse.builder()
                .token(token)
                .username(user.getUsername())
                .role(user.getRole().name().toLowerCase())
                .tenantId(user.getTenantId())
                .build();
    }

    /** 公开注册允许的角色（禁止注册为管理员） */
    private static final java.util.Set<User.UserRole> PUBLIC_REGISTER_ALLOWED_ROLES =
            java.util.Set.of(
                    User.UserRole.VIEWER,
                    User.UserRole.OPERATOR
            );

    @Override
    @Transactional
    public void register(RegisterRequest request) {
        String username = request.getUsername().trim();
        log.info("用户注册: {}", username);

        // 大小写不敏感检查：防止注册 "Admin" / "ADMIN" 等变体绕过唯一性
        if (userRepository.existsByUsernameIgnoreCase(username)) {
            throw new BusinessException("用户名已存在");
        }

        if (request.getEmail() != null && userRepository.existsByEmailIgnoreCase(request.getEmail())) {
            throw new BusinessException("邮箱已被注册");
        }

        // 角色默认 OPERATOR；未传或为空时直接给操作员，公开注册仍禁止 ADMIN
        String role = request.getRole();
        User.UserRole userRole;
        if (role == null || role.trim().isEmpty()) {
            userRole = User.UserRole.OPERATOR;
        } else {
            // 转换角色字符串为枚举
            try {
                userRole = User.UserRole.valueOf(role.toUpperCase().replace(' ', '_'));
            } catch (IllegalArgumentException e) {
                throw new BusinessException("无效的角色: " + role + "，有效角色: ADMIN, OPERATOR, VIEWER");
            }

            // 公开注册不允许 ADMIN 角色
            if (!PUBLIC_REGISTER_ALLOWED_ROLES.contains(userRole)) {
                throw new BusinessException("不允许通过公开注册创建管理员账号");
            }
        }

        User user = new User();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(request.getPassword()));
        user.setEmail(request.getEmail());
        user.setRole(userRole);
        user.setTenantId(defaultTenantId);
        user.setStatus(User.UserStatus.ACTIVE);

        userRepository.save(user);
        // 公开注册：数据角色统一挂在组上，默认加入 default-group（组级读写授权）作为兜底
        identityProvisioner.provision(user, java.util.List.of(IdentityProvisioner.DEFAULT_GROUP_ID));
        log.info("用户注册成功: {}", user.getUsername());
    }
}
