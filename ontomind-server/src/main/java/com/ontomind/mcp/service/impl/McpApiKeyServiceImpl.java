package com.ontomind.mcp.service.impl;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.mcp.model.McpApiKey;
import com.ontomind.mcp.repository.McpApiKeyRepository;
import com.ontomind.mcp.service.McpApiKeyService;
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
 * MCP API Key 管理服务实现
 * 哈希(SHA-256)用于校验查找，加密(AES-128-CBC)用于管理员恢复复制
 */
@Slf4j
@Service
public class McpApiKeyServiceImpl implements McpApiKeyService {

    private static final String KEY_PREFIX = "ontomind_";
    private static final int RANDOM_BYTES = 32;
    private static final String AES_ALGORITHM = "AES/CBC/PKCS5Padding";
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder B64_ENCODER = Base64.getEncoder();
    private static final Base64.Decoder B64_DECODER = Base64.getDecoder();

    private final McpApiKeyRepository apiKeyRepository;
    private final SecretKeySpec aesKey;

    public McpApiKeyServiceImpl(
            McpApiKeyRepository apiKeyRepository,
            @Value("${app.jwt.secret:ontomind-default-enc-key}") String encryptionSecret) {
        this.apiKeyRepository = apiKeyRepository;
        // 从 JWT Secret 派生 AES Key（取前 16 字节作为 AES-128 密钥）
        byte[] keyBytes = new byte[16];
        byte[] secretBytes = encryptionSecret.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(secretBytes, 0, keyBytes, 0, Math.min(secretBytes.length, 16));
        this.aesKey = new SecretKeySpec(keyBytes, "AES");
    }

    @Override
    public Page<McpApiKey> getApiKeys(Pageable pageable) {
        return apiKeyRepository.findAll(pageable);
    }

    @Override
    @Transactional
    public CreateApiKeyResult createApiKey(String name, String createdBy) {
        if (name == null || name.isBlank()) {
            throw new BusinessException("名称不能为空");
        }

        // 生成随机 Key
        String rawKey = generateRawKey();
        String keyHash = hashKey(rawKey);
        String encryptedKey = encryptKey(rawKey);
        String keyPrefix = rawKey.substring(0, Math.min(rawKey.length(), 14)) + "...";

        McpApiKey apiKey = McpApiKey.builder()
                .name(name.trim())
                .keyHash(keyHash)
                .keyPrefix(keyPrefix)
                .encryptedKey(encryptedKey)
                .enabled(true)
                .createdBy(createdBy)
                .build();

        McpApiKey saved = apiKeyRepository.save(apiKey);
        log.info("MCP API Key 已创建: id={}, name={}", saved.getId(), name);

        return new CreateApiKeyResult(saved, rawKey);
    }

    @Override
    @Transactional
    public McpApiKey toggleApiKey(String id) {
        McpApiKey apiKey = apiKeyRepository.findById(id)
                .orElseThrow(() -> new BusinessException("API Key 不存在"));
        apiKey.setEnabled(!apiKey.getEnabled());
        McpApiKey saved = apiKeyRepository.save(apiKey);
        log.info("MCP API Key 状态切换: id={}, enabled={}", id, saved.getEnabled());
        return saved;
    }

    @Override
    @Transactional
    public void deleteApiKey(String id) {
        if (!apiKeyRepository.existsById(id)) {
            throw new BusinessException("API Key 不存在");
        }
        apiKeyRepository.deleteById(id);
        log.info("MCP API Key 已删除: id={}", id);
    }

    @Override
    @Transactional
    public java.util.Map<String, Object> batchDeleteApiKeys(java.util.List<String> ids) {
        int total = ids.size();
        int deleted = 0;
        int failed = 0;
        java.util.List<java.util.Map<String, String>> errors = new java.util.ArrayList<>();

        // 批量查询存在的 ID（2 次查询替代 N*2 次）
        java.util.Set<String> existingIds = new java.util.HashSet<>(
                apiKeyRepository.findAllById(ids).stream()
                        .map(com.ontomind.mcp.model.McpApiKey::getId)
                        .toList());

        // 对不存在的 ID 提前报错
        for (String id : ids) {
            if (!existingIds.contains(id)) {
                failed++;
                errors.add(java.util.Map.of("id", id, "error", "API Key 不存在"));
            }
        }

        // 批量删除存在的 ID（1 次 DELETE IN (...) 替代 N 次 DELETE）
        if (!existingIds.isEmpty()) {
            try {
                apiKeyRepository.deleteAllById(existingIds);
                deleted = existingIds.size();
                log.info("MCP API Key 批量删除完成: deleted={}", deleted);
            } catch (Exception e) {
                log.error("批量删除 MCP API Key 失败", e);
                // 批量删除失败则回退到逐条删除以区分具体失败项
                for (String id : existingIds) {
                    try {
                        apiKeyRepository.deleteById(id);
                        deleted++;
                    } catch (Exception ex) {
                        failed++;
                        errors.add(java.util.Map.of("id", id, "error",
                                ex.getMessage() != null ? ex.getMessage() : "未知错误"));
                    }
                }
            }
        }

        return java.util.Map.of("total", total, "deleted", deleted, "failed", failed, "errors", errors);
    }

    @Override
    @Transactional
    public McpApiKey validateApiKey(String providedKey) {
        if (providedKey == null || providedKey.isBlank()) {
            return null;
        }

        String hash = hashKey(providedKey);
        McpApiKey apiKey = apiKeyRepository.findByEnabledTrueAndKeyHash(hash).orElse(null);

        if (apiKey != null) {
            try {
                apiKey.setLastUsedAt(LocalDateTime.now());
                apiKeyRepository.save(apiKey);
            } catch (Exception e) {
                log.warn("更新 API Key 使用时间失败: id={}", apiKey.getId(), e);
            }
        }

        return apiKey;
    }

    @Override
    public String revealApiKey(String id) {
        McpApiKey apiKey = apiKeyRepository.findById(id)
                .orElseThrow(() -> new BusinessException("API Key 不存在"));
        if (apiKey.getEncryptedKey() == null || apiKey.getEncryptedKey().isBlank()) {
            return null;
        }
        return decryptKey(apiKey.getEncryptedKey());
    }

    public String hashKey(String rawKey) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(rawKey.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 算法不可用", e);
        }
    }

    @Override
    public String encryptKey(String rawKey) {
        try {
            // 生成随机 IV
            SecureRandom random = new SecureRandom();
            byte[] iv = new byte[16];
            random.nextBytes(iv);
            IvParameterSpec ivSpec = new IvParameterSpec(iv);

            Cipher cipher = Cipher.getInstance(AES_ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, ivSpec);
            byte[] encrypted = cipher.doFinal(rawKey.getBytes(StandardCharsets.UTF_8));

            // 返回 IV + 密文 的 Base64 编码
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return B64_ENCODER.encodeToString(combined);
        } catch (Exception e) {
            throw new RuntimeException("API Key 加密失败", e);
        }
    }

    private String decryptKey(String encryptedBase64) {
        try {
            byte[] combined = B64_DECODER.decode(encryptedBase64);

            // 前 16 字节为 IV，剩余为密文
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
            log.error("API Key 解密失败", e);
            return null;
        }
    }

    /**
     * 生成新 Key: "ontomind_" + 32 字节随机十六进制
     */
    private String generateRawKey() {
        SecureRandom random = new SecureRandom();
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        return KEY_PREFIX + HEX.formatHex(bytes);
    }
}
