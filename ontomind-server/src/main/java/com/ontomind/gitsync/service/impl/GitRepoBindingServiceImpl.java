package com.ontomind.gitsync.service.impl;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.gitsync.model.GitRepoBinding;
import com.ontomind.gitsync.repository.GitRepoBindingRepository;
import com.ontomind.gitsync.service.GitRepoBindingService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Notebook Git 仓库绑定服务实现
 * token 用 AES-128-CBC 加密（IV + 密文拼接后 Base64），密钥取 app.jwt.secret 前 16 字节，
 * 与 AgentApiTokenServiceImpl 的加解密方案保持一致。
 */
@Slf4j
@Service
public class GitRepoBindingServiceImpl implements GitRepoBindingService {

    private static final String AES_ALGORITHM = "AES/CBC/PKCS5Padding";
    private static final Base64.Encoder B64_ENCODER = Base64.getEncoder();
    private static final Base64.Decoder B64_DECODER = Base64.getDecoder();

    private final GitRepoBindingRepository repository;
    private final SecretKeySpec aesKey;

    public GitRepoBindingServiceImpl(
            GitRepoBindingRepository repository,
            @Value("${app.jwt.secret:ontomind-default-enc-key}") String encryptionSecret) {
        this.repository = repository;
        byte[] keyBytes = new byte[16];
        byte[] secretBytes = encryptionSecret.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(secretBytes, 0, keyBytes, 0, Math.min(secretBytes.length, 16));
        this.aesKey = new SecretKeySpec(keyBytes, "AES");
    }

    @Override
    public GitRepoBinding getBinding(String username, String notebookPath) {
        return repository.findByUsernameAndNotebookPath(username, notebookPath).orElse(null);
    }

    @Override
    @Transactional
    public GitRepoBinding upsert(String username, String notebookPath,
                                 String repoUrl, String branch, String token) {
        if (repoUrl == null || repoUrl.isBlank()) {
            throw new BusinessException("仓库 URL 不能为空");
        }
        GitRepoBinding binding = repository
                .findByUsernameAndNotebookPath(username, notebookPath)
                .orElseGet(() -> GitRepoBinding.builder()
                        .username(username)
                        .notebookPath(notebookPath)
                        .build());
        binding.setRepoUrl(repoUrl.trim());
        binding.setBranch((branch == null || branch.isBlank()) ? "main" : branch.trim());
        if (token != null && !token.isBlank()) {
            binding.setTokenEncrypted(encrypt(token.trim()));
        }
        return repository.save(binding);
    }

    @Override
    public String getCredential(String id, String username) {
        GitRepoBinding binding = findOwned(id, username);
        if (binding.getTokenEncrypted() == null || binding.getTokenEncrypted().isBlank()) {
            return null;
        }
        return decrypt(binding.getTokenEncrypted());
    }

    @Override
    @Transactional
    public void delete(String id, String username) {
        repository.delete(findOwned(id, username));
    }

    private GitRepoBinding findOwned(String id, String username) {
        return repository.findByIdAndUsername(id, username)
                .orElseThrow(() -> new BusinessException(404, "绑定不存在或无权操作"));
    }

    // 包级可见：便于同包测试加解密往返（本模块无 JUnit 基础设施，此可见性仅为可测性）
    String encrypt(String raw) {
        try {
            SecureRandom random = new SecureRandom();
            byte[] iv = new byte[16];
            random.nextBytes(iv);
            IvParameterSpec ivSpec = new IvParameterSpec(iv);
            Cipher cipher = Cipher.getInstance(AES_ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, ivSpec);
            byte[] encrypted = cipher.doFinal(raw.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return B64_ENCODER.encodeToString(combined);
        } catch (Exception e) {
            throw new RuntimeException("Token 加密失败", e);
        }
    }

    String decrypt(String encryptedBase64) {
        try {
            byte[] combined = B64_DECODER.decode(encryptedBase64);
            byte[] iv = new byte[16];
            byte[] encrypted = new byte[combined.length - 16];
            System.arraycopy(combined, 0, iv, 0, 16);
            System.arraycopy(combined, 16, encrypted, 0, encrypted.length);
            IvParameterSpec ivSpec = new IvParameterSpec(iv);
            Cipher cipher = Cipher.getInstance(AES_ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, aesKey, ivSpec);
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.error("Token 解密失败", e);
            return null;
        }
    }
}
