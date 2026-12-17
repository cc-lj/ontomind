package com.ontomind.modelconfig.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "tm_model_config", uniqueConstraints = {
        @UniqueConstraint(name = "uq_model_config_provider_model", columnNames = {"provider_id", "model_id"})
})
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ModelConfig {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "provider_id", nullable = false)
    private String providerId;

    @Column(name = "model_id", nullable = false)
    private String modelId;

    private String name;

    @Column(name = "max_tokens")
    private Integer maxTokens;

    @Builder.Default
    private Double temperature = 0.7;

    @Column(name = "thinking_enabled")
    @Builder.Default
    private Boolean thinkingEnabled = true;  // 默认开启，兼容旧数据

    /** 思考强度(reasoning_effort)：low/medium/high/xhigh/max（各供应商档位见 ReasoningConfigUtil）；null=跟随模型默认。仅显式设置时下发到请求体 */
    @Column(name = "reasoning_effort", length = 20)
    private String reasoningEffort;

    @Column(columnDefinition = "TEXT")
    private String capabilities;

    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
