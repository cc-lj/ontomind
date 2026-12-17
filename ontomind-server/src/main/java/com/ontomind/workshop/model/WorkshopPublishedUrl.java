package com.ontomind.workshop.model;

import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

@Entity
@Table(name = "tm_workshop_published_url")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class WorkshopPublishedUrl {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    @Column(name = "app_id", nullable = false, length = 36)
    private String appId;

    @Column(nullable = false, length = 100)
    private String slug;

    @Column(name = "version_label", length = 50)
    private String versionLabel;

    @Column(nullable = false, length = 20)
    @Enumerated(EnumType.STRING)
    private UrlStatus status;

    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    public enum UrlStatus {
        ACTIVE, STOPPED
    }
}
