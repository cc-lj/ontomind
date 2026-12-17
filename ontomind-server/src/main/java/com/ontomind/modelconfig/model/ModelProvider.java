package com.ontomind.modelconfig.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "tm_model_provider")
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ModelProvider {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private ProviderType type;

    @Column(nullable = false)
    private String apiUrl;

    @Convert(converter = com.ontomind.common.security.EncryptedAttributeConverter.class)
    @Column(name = "api_key", columnDefinition = "TEXT")
    private String apiKey;

    /** 认证方式：BEARER（默认，Authorization: Bearer {key}）/ RAW（Authorization: {key}，私有化部署模型常用） */
    @Enumerated(EnumType.STRING)
    @Column(name = "auth_scheme", length = 20)
    @Builder.Default
    private AuthScheme authScheme = AuthScheme.BEARER;

    /** 是否忽略 HTTPS 证书校验（私有化部署自签名证书用），默认 false 保持安全校验 */
    @Column(name = "ignore_ssl_errors")
    @Builder.Default
    private Boolean ignoreSslErrors = Boolean.FALSE;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    @Builder.Default
    private ProviderStatus status = ProviderStatus.ACTIVE;

    @Transient
    private java.util.List<com.ontomind.modelconfig.model.ModelConfig> models;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public enum ProviderType {
        DEEPSEEK, QWEN, OPENAI, ZHIPU, KIMI, OLLAMA, CUSTOM;

        @com.fasterxml.jackson.annotation.JsonCreator
        public static ProviderType fromValue(String value) {
            if (value == null || value.isBlank()) {
                return CUSTOM;
            }
            return ProviderType.valueOf(value.trim().toUpperCase());
        }
    }

    public enum ProviderStatus {
        ACTIVE, INACTIVE;

        @com.fasterxml.jackson.annotation.JsonCreator
        public static ProviderStatus fromValue(String value) {
            if (value == null || value.isBlank()) {
                return ACTIVE;
            }
            return ProviderStatus.valueOf(value.trim().toUpperCase());
        }
    }

    public enum AuthScheme {
        BEARER, RAW;

        @com.fasterxml.jackson.annotation.JsonCreator
        public static AuthScheme fromValue(String value) {
            if (value == null || value.isBlank()) {
                return BEARER;
            }
            return AuthScheme.valueOf(value.trim().toUpperCase());
        }
    }

    /** 计算 Authorization 请求头的值：RAW 认证方式直接返回 apiKey，否则加 Bearer 前缀 */
    public String authHeaderValue() {
        return authHeaderValue(this.apiKey, this.authScheme);
    }

    public static String authHeaderValue(String apiKey, AuthScheme scheme) {
        if (apiKey == null) {
            return null;
        }
        return AuthScheme.RAW.equals(scheme) ? apiKey : "Bearer " + apiKey;
    }
}
