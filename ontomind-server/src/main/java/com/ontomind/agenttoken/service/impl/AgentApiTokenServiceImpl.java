package com.ontomind.agenttoken.service.impl;

import com.ontomind.agenttoken.model.AgentApiToken;
import com.ontomind.agenttoken.repository.AgentApiTokenRepository;
import com.ontomind.agenttoken.service.AgentApiTokenService;
import com.ontomind.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 本体智能体对外服务 API Token 管理服务实现
 * 与 MCP API Key 同款安全策略：哈希(SHA-256)用于校验查找，加密(AES-128-CBC)用于本人复制展示
 */
@Slf4j
@Service
public class AgentApiTokenServiceImpl implements AgentApiTokenService {

    private static final String TOKEN_PREFIX_AGENT = "ontoagent_";
    private static final String TOKEN_PREFIX_NOTEBOOK = "ontonb_";
    private static final int RANDOM_BYTES = 32;
    private static final String AES_ALGORITHM = "AES/CBC/PKCS5Padding";
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder B64_ENCODER = Base64.getEncoder();
    private static final Base64.Decoder B64_DECODER = Base64.getDecoder();

    private final AgentApiTokenRepository tokenRepository;
    private final SecretKeySpec aesKey;

    public AgentApiTokenServiceImpl(
            AgentApiTokenRepository tokenRepository,
            @Value("${app.jwt.secret:ontomind-default-enc-key}") String encryptionSecret) {
        this.tokenRepository = tokenRepository;
        // 从 JWT Secret 派生 AES Key（取前 16 字节作为 AES-128 密钥），与 MCP API Key 一致
        byte[] keyBytes = new byte[16];
        byte[] secretBytes = encryptionSecret.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(secretBytes, 0, keyBytes, 0, Math.min(secretBytes.length, 16));
        this.aesKey = new SecretKeySpec(keyBytes, "AES");
    }

    @Override
    public Page<AgentApiToken> getTokens(String username, String scope, Pageable pageable) {
        return tokenRepository.findByUsernameAndScopeOrderByCreatedAtDesc(username, scope, pageable);
    }

    @Override
    @Transactional
    public CreateTokenResult createToken(String name, String username, String scope) {
        if (name == null || name.isBlank()) {
            throw new BusinessException("名称不能为空");
        }

        String rawToken = generateRawToken(scope);
        String keyHash = hashToken(rawToken);
        String encryptedToken = encryptToken(rawToken);
        String keyPrefix = rawToken.substring(0, Math.min(rawToken.length(), 14)) + "...";

        AgentApiToken token = AgentApiToken.builder()
                .name(name.trim())
                .keyHash(keyHash)
                .keyPrefix(keyPrefix)
                .encryptedKey(encryptedToken)
                .enabled(true)
                .username(username)
                .scope(scope)
                .build();

        AgentApiToken saved = tokenRepository.save(token);
        log.info("对外服务 API Token 已创建: id={}, name={}, username={}, scope={}", saved.getId(), name, username, scope);

        return new CreateTokenResult(saved, rawToken);
    }

    @Override
    @Transactional
    public AgentApiToken toggleToken(String id, String username) {
        AgentApiToken token = findOwnedToken(id, username);
        token.setEnabled(!token.getEnabled());
        AgentApiToken saved = tokenRepository.save(token);
        log.info("对外服务 API Token 状态切换: id={}, enabled={}", id, saved.getEnabled());
        return saved;
    }

    @Override
    @Transactional
    public void deleteToken(String id, String username) {
        AgentApiToken token = findOwnedToken(id, username);
        tokenRepository.delete(token);
        log.info("对外服务 API Token 已删除: id={}", id);
    }

    @Override
    public String revealToken(String id, String username) {
        AgentApiToken token = findOwnedToken(id, username);
        if (token.getEncryptedKey() == null || token.getEncryptedKey().isBlank()) {
            return null;
        }
        return decryptToken(token.getEncryptedKey());
    }

    @Override
    @Transactional
    public AgentApiToken validateToken(String providedToken, String scope) {
        if (providedToken == null || providedToken.isBlank()) {
            return null;
        }

        String hash = hashToken(providedToken);
        AgentApiToken token = tokenRepository.findByEnabledTrueAndKeyHashAndScope(hash, scope).orElse(null);

        if (token != null) {
            try {
                token.setLastUsedAt(LocalDateTime.now());
                tokenRepository.save(token);
            } catch (Exception e) {
                log.warn("更新 API Token 使用时间失败: id={}", token.getId(), e);
            }
        }

        return token;
    }

    private AgentApiToken findOwnedToken(String id, String username) {
        return tokenRepository.findByIdAndUsername(id, username)
                .orElseThrow(() -> new BusinessException(404, "Token 不存在或无权操作"));
    }

    private String hashToken(String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 算法不可用", e);
        }
    }

    private String encryptToken(String rawToken) {
        try {
            SecureRandom random = new SecureRandom();
            byte[] iv = new byte[16];
            random.nextBytes(iv);
            IvParameterSpec ivSpec = new IvParameterSpec(iv);

            Cipher cipher = Cipher.getInstance(AES_ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, ivSpec);
            byte[] encrypted = cipher.doFinal(rawToken.getBytes(StandardCharsets.UTF_8));

            // 返回 IV + 密文 的 Base64 编码
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return B64_ENCODER.encodeToString(combined);
        } catch (Exception e) {
            throw new RuntimeException("Token 加密失败", e);
        }
    }

    private String decryptToken(String encryptedBase64) {
        try {
            byte[] combined = B64_DECODER.decode(encryptedBase64);

            byte[] iv = new byte[16];
            byte[] encrypted = new byte[combined.length - 16];
            System.arraycopy(combined, 0, iv, 0, 16);
            System.arraycopy(combined, 16, encrypted, 0, encrypted.length);

            IvParameterSpec ivSpec = new IvParameterSpec(iv);
            Cipher cipher = Cipher.getInstance(AES_ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, aesKey, ivSpec);
            byte[] decrypted = cipher.doFinal(encrypted);
            return new String(decrypted, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.error("Token 解密失败", e);
            return null;
        }
    }

    /**
     * 生成新 Token: scope 前缀 + 32 字节随机十六进制
     */
    private String generateRawToken(String scope) {
        SecureRandom random = new SecureRandom();
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        return tokenPrefix(scope) + HEX.formatHex(bytes);
    }

    /**
     * 作用域 → Token 前缀（AGENT=ontoagent_，NOTEBOOK=ontonb_）
     */
    private String tokenPrefix(String scope) {
        return SCOPE_NOTEBOOK.equals(scope) ? TOKEN_PREFIX_NOTEBOOK : TOKEN_PREFIX_AGENT;
    }
}
