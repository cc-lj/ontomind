package com.ontomind.decision.model;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 决策审计主实体 — 决策作为一等节点。
 * <p>
 * 作用域为实例化后的本体实例库（instanceId / instanceGraphUri）。
 * scenario / reasoning / outcome 为结构化 JSON 字符串（由 DecisionService 序列化）。
 */
@Entity
@Table(name = "tm_decision")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Decision {

    /** 决策类型 */
    public static final String TYPE_QUERY = "QUERY";     // KBQA 问答
    public static final String TYPE_INSERT = "INSERT";   // 知识新增写入（add）
    public static final String TYPE_UPDATE = "UPDATE";   // 知识修正写入（correct）
    public static final String TYPE_DELETE = "DELETE";   // 知识删除（delete）
    public static final String TYPE_INFER = "INFER";     // SWRL 推断
    public static final String TYPE_ACTION = "ACTION";   // SOP/Skill 执行
    public static final String TYPE_TOOL = "TOOL";       // 任务流程内的单次工具调用（步骤决策）

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "tenant_id", length = 36)
    private String tenantId;

    /** 实例化本体实例库 ID（未绑定本体实例的对话为空） */
    @Column(name = "instance_id", length = 36)
    private String instanceId;

    /** 实例库对应的 TDB2 命名图 URI */
    @Column(name = "instance_graph_uri", length = 5000)
    private String instanceGraphUri;

    @Column(nullable = false, length = 20)
    private String type;

    @Column(columnDefinition = "TEXT")
    private String scenario;

    @Column(columnDefinition = "TEXT")
    private String reasoning;

    @Column(columnDefinition = "TEXT")
    private String outcome;

    /** 置信度 0~1 */
    @Column(precision = 5, scale = 4)
    private BigDecimal confidence;

    @Column(name = "actor_type", length = 20)
    private String actorType;

    @Column(name = "actor_id", length = 100)
    private String actorId;

    @Column(name = "duration_ms")
    private Long durationMs;

    /** PROV-O 溯源命名图 URI */
    @Column(name = "decision_graph_uri", length = 5000)
    private String decisionGraphUri;

    /** 任务流程关联身份（一次智能体运行 = 一个 taskId） */
    @Column(name = "task_id", length = 255)
    private String taskId;

    /** MCP/工具名（步骤决策非空；根决策为空） */
    @Column(name = "tool_name", length = 255)
    private String toolName;

    /** 步骤决策在同 taskId 下的执行顺序（从 0 起）；根决策为空，排序时回退 created_at */
    @Column(name = "step_index")
    private Integer stepIndex;

    /** 本次执行选用的大模型名称（模型管理中的 modelId） */
    @Column(length = 255)
    private String model;

    /** 本次执行选用的大模型所属供应商（名称，回退 type；由 DecisionService 按 model 回查填充） */
    @Column(length = 255)
    private String provider;

    /** 同 taskId 下的步骤决策数（列表展示用，非持久化，由 DecisionService 聚合填充） */
    @Transient
    private Integer stepCount;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
