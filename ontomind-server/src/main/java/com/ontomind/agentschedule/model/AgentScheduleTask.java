package com.ontomind.agentschedule.model;

import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

@Entity
@Table(name = "tm_agent_schedule_task")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class AgentScheduleTask {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 50)
    private String username;

    @Column(nullable = false, length = 500)
    private String name;

    @Column(name = "execution_count", nullable = false, length = 20)
    private String executionCount;

    @Column(length = 20)
    private String frequency;

    @Column(name = "hour_interval")
    private Integer hourInterval;

    @Column(name = "weekly_day")
    private Integer weeklyDay;

    @Column(name = "monthly_day")
    private Integer monthlyDay;

    @Column(name = "execution_time", nullable = false, length = 5)
    private String executionTime;

    @Column(columnDefinition = "TEXT")
    private String command;

    @Column(length = 255)
    private String model;

    @Column(name = "ontology_names", columnDefinition = "TEXT")
    private String ontologyNames;

    @Column(name = "webhook_url", columnDefinition = "TEXT")
    private String webhookUrl;

    @Column(name = "last_result", columnDefinition = "TEXT")
    private String lastResult;

    /** 关联的专有输出会话 ID（tm_chat_session.id，chat_type = hermes_schedule）；首次执行时懒创建 */
    @Column(name = "session_id", length = 36)
    private String sessionId;

    @Column(nullable = false, length = 20)
    private String status;

    @Column(name = "next_run")
    private LocalDateTime nextRun;

    @Column(name = "last_run")
    private LocalDateTime lastRun;

    @Column(name = "run_count", nullable = false)
    private Integer runCount;

    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
