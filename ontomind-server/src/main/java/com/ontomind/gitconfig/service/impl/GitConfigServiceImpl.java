package com.ontomind.gitconfig.service.impl;

import com.ontomind.gitconfig.model.GitConnection;
import com.ontomind.gitconfig.model.NotebookGitInfo;
import com.ontomind.gitconfig.repository.GitConnectionRepository;
import com.ontomind.gitconfig.repository.NotebookGitInfoRepository;
import com.ontomind.gitconfig.service.GitConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;

/**
 * Git 连接配置服务实现
 * token 用 AES-128-CBC 加密（IV + 密文拼接后 Base64），密钥取 app.jwt.secret 前 16 字节，
 * 与 AgentApiTokenServiceImpl / GitRepoBindingServiceImpl 的加解密方案保持一致。
 */
@Slf4j
@Service
public class GitConfigServiceImpl implements GitConfigService {

    private static final String AES_ALGORITHM = "AES/CBC/PKCS5Padding";
    private static final Base64.Encoder B64_ENCODER = Base64.getEncoder();
    private static final Base64.Decoder B64_DECODER = Base64.getDecoder();

    private final GitConnectionRepository connectionRepository;
    private final NotebookGitInfoRepository gitInfoRepository;
    private final SecretKeySpec aesKey;

    public GitConfigServiceImpl(
            GitConnectionRepository connectionRepository,
            NotebookGitInfoRepository gitInfoRepository,
            @Value("${app.jwt.secret:ontomind-default-enc-key}") String encryptionSecret) {
        this.connectionRepository = connectionRepository;
        this.gitInfoRepository = gitInfoRepository;
        byte[] keyBytes = new byte[16];
        byte[] secretBytes = encryptionSecret.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(secretBytes, 0, keyBytes, 0, Math.min(secretBytes.length, 16));
        this.aesKey = new SecretKeySpec(keyBytes, "AES");
    }

    @Override
    public GitConnection getConnection(String username) {
        return connectionRepository.findById(username).orElse(null);
    }

    @Override
    @Transactional
    public GitConnection saveConnection(String username, String gitlabBaseUrl, String projectId,
                                        String projectPath, String repoUrl, String branch, String token) {
        GitConnection conn = connectionRepository.findById(username)
                .orElseGet(() -> GitConnection.builder().username(username).build());
        // 所有配置参数均可选：留空时写空串，不强制必填（用户可先保存部分配置，后续补全）
        conn.setGitlabBaseUrl(gitlabBaseUrl == null ? "" : gitlabBaseUrl.trim());
        conn.setProjectId(projectId == null ? "" : projectId.trim());
        conn.setProjectPath(projectPath == null ? "" : projectPath.trim());
        conn.setRepoUrl(repoUrl == null ? "" : repoUrl.trim());
        conn.setBranch((branch == null || branch.isBlank()) ? "main" : branch.trim());
        if (token != null && !token.isBlank()) {
            conn.setTokenEncrypted(encrypt(token.trim()));
        }
        return connectionRepository.save(conn);
    }

    @Override
    @Transactional
    public void deleteConnection(String username) {
        connectionRepository.deleteById(username);
    }

    @Override
    public String getToken(String username) {
        GitConnection conn = connectionRepository.findById(username).orElse(null);
        if (conn == null || conn.getTokenEncrypted() == null || conn.getTokenEncrypted().isBlank()) {
            return null;
        }
        return decrypt(conn.getTokenEncrypted());
    }

    @Override
    public String getTokenMasked(String username) {
        String token = getToken(username);
        return token == null ? null : maskToken(token);
    }

    /** 掩码 token：保留前 6 位 + 后 4 位，中间用 * 替代，用于前端回显 */
    static String maskToken(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        if (token.length() <= 10) {
            return "****";
        }
        return token.substring(0, 6) + "****" + token.substring(token.length() - 4);
    }

    /** 截断到目标列长度，防 PG varchar 超长写库被拒（notebook 文件夹名 / commit hash 超长时静默截断）。 */
    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    @Override
    @Transactional
    public NotebookGitInfo upsertGitInfo(String username, String notebookId, String projectFolder,
                                         String branch, String commitHash, String commitMessage,
                                         LocalDateTime commitTime) {
        String nbId = truncate(notebookId, 255);
        String commit = truncate(commitHash, 64);
        String folder = truncate(projectFolder, 200);
        String branchName = truncate(branch, 100);
        NotebookGitInfo info = gitInfoRepository.findByUsernameAndNotebookId(username, nbId)
                .orElseGet(() -> NotebookGitInfo.builder()
                        .username(username)
                        .notebookId(nbId)
                        .build());
        info.setProjectFolder(folder);
        info.setBranch(branchName == null ? "main" : branchName);
        info.setLastCommitHash(commit);
        info.setLastCommitMessage(commitMessage);
        info.setLastCommitTime(commitTime);
        info.setLastPushTime(LocalDateTime.now());
        return gitInfoRepository.save(info);
    }

    @Override
    public List<NotebookGitInfo> listGitInfo(String username) {
        return gitInfoRepository.findByUsername(username);
    }

    // 包级可见：便于同包测试加解密往返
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
