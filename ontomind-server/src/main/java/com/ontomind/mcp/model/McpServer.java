package com.ontomind.mcp.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * 外部 MCP 服务注册表实体
 * 服务端持久化的第三方 MCP 服务配置，供 Hermes 接入
 */
@Entity
@Table(name = "tm_mcp_server")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class McpServer {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(length = 36)
    private String id;

    /** 服务名，作为 config.yaml mcp_servers 的 key，全局唯一 */
    @Column(nullable = false, length = 100, unique = true)
    private String name;

    /** 传输类型: http | sse */
    @Column(nullable = false, length = 16)
    private String type;

    /** MCP 端点地址 */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String url;

    /** 认证头等，JSON 对象字符串，如 {"Authorization":"Bearer xxx"} */
    @Convert(converter = com.ontomind.common.security.EncryptedAttributeConverter.class)
    @Column(name = "headers_json", columnDefinition = "TEXT")
    private String headersJson;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(nullable = false)
    @Builder.Default
    private Boolean enabled = true;

    /** 是否允许该服务的工具被 LLM 并行调用（映射 Hermes supports_parallel_tool_calls，只读查询类工具可开） */
    @Column(name = "parallel_tool_calls", nullable = false)
    @Builder.Default
    private Boolean parallelToolCalls = false;

    /** 是否把调用方身份头（X-Ontomind-Session-Token / X-Ontomind-User）透传给上游 MCP。
     *  仅对可信内部服务开启（如平台自带 ontomind-mcp，其工具会回调平台 REST）；
     *  对第三方服务开启等于把用户凭据交给它，默认关闭。 */
    @Column(name = "forward_identity", nullable = false)
    @Builder.Default
    private Boolean forwardIdentity = false;

    /** Schema 上下文加载策略：eager=预注入子工具/schema 到提示词（省往返、吃上下文）；lazy=只保留域工具名，用到时按需 discover（省上下文、多往返） */
    @Column(name = "schema_load", nullable = false, length = 16)
    @Builder.Default
    private String schemaLoad = "eager";

    @Column(name = "created_by", length = 50)
    private String createdBy;

    @CreatedDate
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
