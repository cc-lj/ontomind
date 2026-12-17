package com.ontomind.ha.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 主备切换历史（设计 §6.4.1「切换历史」），落 PG 跨主备共享。
 *
 * <p>状态机：REQUESTED（server 收到手动切换请求）→ COMPLETED（新主启动补记）/ FAILED（信号失败或超时）。
 * 自动 failover 由控制器独立翻转、无 PG 写入，暂不入表。</p>
 */
@Entity
@Table(name = "tm_ha_failover_history")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HaFailoverHistory {

    /** 触发类型 */
    public static final String TRIGGER_MANUAL = "MANUAL";
    public static final String TRIGGER_AUTO = "AUTO";

    /** 状态 */
    public static final String STATUS_REQUESTED = "REQUESTED";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "trigger_type", nullable = false, length = 16)
    private String triggerType;

    @Column(name = "triggered_by", length = 128)
    private String triggeredBy;

    @Column(name = "from_role", length = 16)
    private String fromRole;

    @Column(name = "to_role", length = 16)
    private String toRole;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(name = "request_nonce", length = 64)
    private String requestNonce;

    @Column(length = 512)
    private String message;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }

    /** 切换耗时（秒），供列表展示；未完成时返回 null。 */
    @Transient
    public Long getDurationSeconds() {
        if (createdAt == null || completedAt == null) {
            return null;
        }
        return Duration.between(createdAt, completedAt).toSeconds();
    }
}
