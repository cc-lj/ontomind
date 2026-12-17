package com.ontomind.agentschedule.model;

import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

@Entity
@Table(name = "tm_agent_user_skill")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class AgentUserSkill {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 50)
    private String username;

    @Column(name = "skill_name", nullable = false, length = 500)
    private String skillName;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(length = 100)
    private String tag;

    @Column(columnDefinition = "TEXT")
    private String prompt;

    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;
}
