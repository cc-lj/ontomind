package com.ontomind.common.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 可逆凭据加密工具（AES-256-GCM）。
 *
 * <p>用于数据源连接密码、模型 API Key、知识库凭据、外部 MCP 认证头等「系统需要取回明文
 * 去连接外部服务」的凭据落库加密。与登录密码（BCrypt 单向哈希）不同，这类凭据必须可逆，
 * 因此用带认证的 AES-256-GCM 加密，密钥由 {@link CryptoConfig} 在启动时从
 * {@code app.encryption.key}（环境变量 ENCRYPTION_KEY）注入。</p>
 *
 * <p>密文格式：{@code enc:v1:<Base64(nonce(12B) || ciphertext+tag)>}。带版本前缀便于区分
 * 存量明文：无前缀的一律视为历史明文，读取时原样返回，下次落库时惰性加密。</p>
 */
public final class SecretCipher {

    private static final Logger log = LoggerFactory.getLogger(SecretCipher.class);

    private static final String PREFIX = "enc:v1:";
    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int GCM_NONCE_LEN = 12;
    private static final int GCM_TAG_LEN_BITS = 128;

    private static volatile SecretKeySpec KEY;

    private SecretCipher() {
    }

    /** 由 {@link CryptoConfig} 在启动时调用一次：把口令经 SHA-256 派生为 32 字节 AES-256 密钥 */
    public static void init(String passphrase) {
        if (passphrase == null) {
            passphrase = "";
        }
        try {
            byte[] keyBytes = MessageDigest.getInstance("SHA-256")
                    .digest(passphrase.getBytes(StandardCharsets.UTF_8));
            KEY = new SecretKeySpec(keyBytes, "AES");
        } catch (Exception e) {
            throw new IllegalStateException("初始化凭据加密密钥失败（SHA-256 不可用）", e);
        }
    }

    public static boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    /** 加密明文；空值/已加密值原样返回（幂等） */
    public static String encrypt(String plain) {
        if (plain == null || plain.isEmpty() || isEncrypted(plain)) {
            return plain;
        }
        try {
            byte[] nonce = new byte[GCM_NONCE_LEN];
            new SecureRandom().nextBytes(nonce);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, KEY, new GCMParameterSpec(GCM_TAG_LEN_BITS, nonce));
            byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[nonce.length + ct.length];
            System.arraycopy(nonce, 0, out, 0, nonce.length);
            System.arraycopy(ct, 0, out, nonce.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("凭据加密失败", e);
        }
    }

    /**
     * 解密：无 {@code enc:v1:} 前缀的存量明文原样返回（惰性迁移）；解密失败（多为更换了
     * ENCRYPTION_KEY 或数据损坏）不抛异常，记录 error 日志后返回原始密文，避免整条读链路崩溃。
     */
    public static String decrypt(String stored) {
        if (stored == null || stored.isEmpty() || !isEncrypted(stored)) {
            return stored;
        }
        try {
            byte[] all = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            byte[] nonce = new byte[GCM_NONCE_LEN];
            byte[] ct = new byte[all.length - GCM_NONCE_LEN];
            System.arraycopy(all, 0, nonce, 0, nonce.length);
            System.arraycopy(all, nonce.length, ct, 0, ct.length);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, KEY, new GCMParameterSpec(GCM_TAG_LEN_BITS, nonce));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.error("[安全] 凭据解密失败（疑似 ENCRYPTION_KEY 与入库时不一致或数据损坏），返回原始密文", e);
            return stored;
        }
    }
}
