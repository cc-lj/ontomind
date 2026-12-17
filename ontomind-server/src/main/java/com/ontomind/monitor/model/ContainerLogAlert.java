package com.ontomind.monitor.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * 容器日志告警（系统类告警）：定时扫描各 docker 容器日志，把 ERROR 关键行沉淀为告警记录。
 * Dots 主动值守「日志告警·系统类」直接查本表，避免每次页面轮询都实时扫描 docker 日志。
 */
@Data
@Entity
@Table(name = "tm_container_log_alert")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ContainerLogAlert {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    /** 容器名 */
    @Column(nullable = false, length = 255)
    private String container;

    /** 镜像名 */
    @Column(length = 500)
    private String image;

    /** 日志级别：error */
    @Column(nullable = false, length = 20)
    private String level;

    /** 告警状态：active=异常 / resolved=已恢复正常（错误消除后由扫描任务自动置为 resolved） */
    @Column(nullable = false, length = 20)
    private String status;

    /** 原始日志行 */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String message;

    /** 告警原因解释（扫描时按模式生成，如内存溢出/磁盘不足/超时/连接被拒等） */
    @Column(columnDefinition = "TEXT")
    private String reason;

    /** AI 分析：一句话告警标题 */
    @Column(name = "ai_title", length = 500)
    private String aiTitle;

    /** AI 分析：告警描述与影响 */
    @Column(name = "ai_summary", columnDefinition = "TEXT")
    private String aiSummary;

    /** AI 分析：处理建议 */
    @Column(name = "ai_suggestion", columnDefinition = "TEXT")
    private String aiSuggestion;

    /** AI 分析完成时间（NULL 表示尚未分析） */
    @Column(name = "ai_analyzed_at")
    private LocalDateTime aiAnalyzedAt;

    /** container+message 的 MD5，用于去重 */
    @Column(name = "message_hash", nullable = false, length = 64)
    private String messageHash;

    @Column(name = "first_seen_at", nullable = false)
    private LocalDateTime firstSeenAt;

    @Column(name = "last_seen_at", nullable = false)
    private LocalDateTime lastSeenAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /** 手工恢复标记：true 表示用户已手动确认恢复，扫描器不再强制置回 active */
    @Column(name = "manually_resolved", nullable = false)
    private boolean manuallyResolved = false;

    /** 软删除标记：true 表示用户已删除该告警，扫描器跳过重建（唯一索引仍占用该键抑制重新出现） */
    @Column(name = "deleted", nullable = false)
    private boolean deleted = false;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        if (firstSeenAt == null) firstSeenAt = createdAt;
        if (lastSeenAt == null) lastSeenAt = createdAt;
        if (status == null) status = "active";
    }
}
