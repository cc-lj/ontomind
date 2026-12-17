package com.ontomind.monitor.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * 作业类告警：本体构建 / 实例化流水线执行失败沉淀为告警记录。
 * 由 {@code JobAlertScheduler} 每 5 分钟扫描 tm_build_task / tm_instantiation_task 的失败任务 upsert，
 * 供 Dots 主动值守「日志告警」面板的「查看历史」抽屉统一查询。多模 MDP 预留 category='mdp'。
 */
@Data
@Entity
@Table(name = "tm_job_alert")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class JobAlert {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    /** 告警分类：build=本体构建 / pipeline=实例化流水线 / mdp=多模计算（预留） */
    @Column(nullable = false, length = 20)
    private String category;

    /** 告警名称（任务名） */
    @Column(length = 500)
    private String name;

    /** 告警说明 */
    @Column(columnDefinition = "TEXT")
    private String description;

    /** 日志详情（失败信息） */
    @Column(name = "log_detail", columnDefinition = "TEXT")
    private String logDetail;

    /** 消除建议 */
    @Column(columnDefinition = "TEXT")
    private String suggestion;

    /** 告警状态：active=异常 / resolved=已恢复（手工） */
    @Column(nullable = false, length = 20)
    private String status;

    /** 源任务 id（tm_build_task.id / tm_instantiation_task.id） */
    @Column(name = "source_id", nullable = false, length = 255)
    private String sourceId;

    /** 前端跳转路径 */
    @Column(length = 255)
    private String link;

    /** 手工恢复标记：true 表示用户已手动确认恢复，扫描器不再强制置回 active */
    @Column(name = "manually_resolved", nullable = false)
    private boolean manuallyResolved = false;

    /** 软删除标记：true 表示用户已删除该告警，扫描器跳过重建（唯一索引仍占用该键抑制重新出现） */
    @Column(name = "deleted", nullable = false)
    private boolean deleted = false;

    /** 首次失败时间（每日趋势按此统计） */
    @Column(name = "occurred_at")
    private LocalDateTime occurredAt;

    /** 最近一次扫描发现该任务仍失败的时间 */
    @Column(name = "last_seen_at")
    private LocalDateTime lastSeenAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        if (status == null) status = "active";
        if (lastSeenAt == null) lastSeenAt = createdAt;
    }
}
