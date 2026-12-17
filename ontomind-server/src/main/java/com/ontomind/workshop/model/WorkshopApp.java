package com.ontomind.workshop.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import jakarta.persistence.*;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * Workshop 应用实体
 * 存储应用的完整配置（pages/widgets/variables/events 序列化为 configJson）
 */
@Entity
@Table(name = "tm_workshop_app")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class WorkshopApp {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    // 前端会把整份 WorkshopApp（含 mock 生成的 id、ISO-8601 时间戳）原样 POST 回来，
    // 这些字段应由服务端生成/维护：反序列化时忽略，避免客户端 id 冲突及
    // LocalDateTime 无法解析带 'Z' 的 ISO 时间串导致 400。
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private String id;

    /** 应用名称 */
    @Column(nullable = false, length = 200)
    private String name;

    /** 描述 */
    @Column(columnDefinition = "TEXT")
    private String description;

    /** 图标标识（emoji 或 icon key） */
    @Column(length = 50)
    private String icon;

    /** 关联本体实例 ID（对应 OntologyInstance.id） */
    @Column(name = "ontology_model_id", length = 100)
    private String ontologyModelId;

    /**
     * 完整 WorkshopApp JSON 配置
     * 包含：pages, sections, widgets, variables, events, layers, overlays
     */
    @Column(name = "config_json", columnDefinition = "TEXT")
    private String configJson;

    /** 主题 */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private AppTheme theme = AppTheme.LIGHT;

    /** 发布状态 */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private AppStatus status = AppStatus.DRAFT;

    /** 发布短链标识（公开访问用） */
    @Column(name = "published_slug", length = 200)
    private String publishedSlug;

    /** 创建人 */
    @Column(name = "created_by", length = 100)
    private String createdBy;

    @CreatedDate
    @Column(name = "created_at", updatable = false)
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private LocalDateTime updatedAt;

    /**
     * 主题枚举
     */
    public enum AppTheme {
        LIGHT,
        DARK;

        /** 序列化为小写以对齐前端 WorkshopApp.theme: 'light' | 'dark' */
        @JsonValue
        public String toValue() {
            return name().toLowerCase();
        }

        /** 反序列化兼容大小写（前端历史代码有 'light' 也有 'LIGHT'） */
        @JsonCreator
        public static AppTheme fromValue(String value) {
            return AppTheme.valueOf(value.toUpperCase());
        }
    }

    /**
     * 状态枚举
     */
    public enum AppStatus {
        DRAFT,
        PUBLISHED;

        /** 序列化为小写以对齐前端 WorkshopApp.status: 'draft' | 'published' */
        @JsonValue
        public String toValue() {
            return name().toLowerCase();
        }

        /** 反序列化兼容大小写（前端历史代码有 'draft' 也有 'PUBLISHED'） */
        @JsonCreator
        public static AppStatus fromValue(String value) {
            return AppStatus.valueOf(value.toUpperCase());
        }
    }
}
