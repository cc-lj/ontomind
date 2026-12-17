package com.ontomind.common.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

/**
 * 凭据加密密钥初始化配置。
 *
 * <p>从 {@code app.encryption.key}（环境变量 ENCRYPTION_KEY）读取口令，经 SHA-256 派生 AES-256
 * 密钥后注入 {@link SecretCipher}。生产环境（{@code security.permit-all=false}）未配置或仍用开发
 * 默认口令时拒绝启动，避免「以为加密了、实则用公开默认密钥」的假安全。</p>
 */
@Slf4j
@Configuration
public class CryptoConfig {

    /** 开发/测试默认口令，仅允许在 permit-all（开发）模式下使用 */
    static final String DEV_KEY = "ontomind-dev-encryption-key";

    public CryptoConfig(
            @Value("${app.encryption.key:}") String key,
            @Value("${security.permit-all:false}") boolean permitAll) {
        if (!permitAll) {
            if (key == null || key.isBlank()) {
                throw new IllegalStateException(
                        "[安全] 生产环境未配置凭据加密密钥：请设置环境变量 ENCRYPTION_KEY 为强随机字符串。"
                                + "该密钥用于加密数据源密码/模型 API Key/知识库凭据，一旦设定不可更改（更改后存量密文无法解密）。");
            }
            if (DEV_KEY.equals(key)) {
                throw new IllegalStateException(
                        "[安全] 生产环境禁止使用默认加密密钥：请设置环境变量 ENCRYPTION_KEY 为强随机字符串。");
            }
        }
        if (key == null || key.isBlank()) {
            key = DEV_KEY;
        }
        SecretCipher.init(key);
        log.info("[安全] 凭据加密已初始化（AES-256-GCM，密钥: {}）",
                !permitAll ? "自定义" : (DEV_KEY.equals(key) ? "开发默认" : "自定义"));
    }
}
