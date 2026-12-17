package com.ontomind.chat.model;

import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

@Entity
@Table(name = "tm_chat_session")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class ChatSession {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 50)
    private String username;

    @Column(length = 500)
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(name = "chat_type", nullable = false, length = 50)
    private ChatType chatType;

    @Column(name = "config_json", columnDefinition = "TEXT")
    private String configJson;

    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    public enum ChatType {
        ontokb,
        multimodal,
        hermes,
        hermes_schedule,
        ontomind_dots,
        ontomind_dots_watch,
        ontomind_dots_watch_archive
    }
}
