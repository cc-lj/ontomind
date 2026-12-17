package com.ontomind.decision.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 决策上报请求（Agent 埋点 fire-and-forget 调用）。
 */
@Data
public class DecisionRecordRequest {

    private String tenantId;

    /** 实例化本体实例库 ID（未绑定本体实例的对话可为空） */
    private String instanceId;

    /** 实例库 TDB2 命名图 URI */
    private String instanceGraphUri;

    /** QUERY / INSERT / UPDATE / DELETE / INFER / ACTION */
    private String type;

    private Map<String, Object> scenario;
    private Map<String, Object> reasoning;
    private Map<String, Object> outcome;

    private BigDecimal confidence;

    private String actorType;
    private String actorId;
    private Long durationMs;

    /** 任务流程关联身份（一次智能体运行 = 一个 taskId；根决策与步骤决策共享） */
    private String taskId;

    /** MCP/工具名（步骤决策非空；根决策为空） */
    private String toolName;

    /** 步骤决策在同 taskId 下的执行顺序（从 0 起）；根决策为空 */
    private Integer stepIndex;

    /** 本次执行选用的大模型名称（模型管理中的 modelId） */
    private String model;

    /** 本次执行选用的大模型所属供应商（名称/type；缺省时后端按 model 回查填充） */
    private String provider;

    /** 决策涉及的 PROV-O 实体 */
    private List<EntityItem> entities;

    /** 决策访问的个体间关系（对象属性边），用于在溯源图中还原具体访问了哪些关系 */
    private List<RelationItem> relationships;

    /** 决策涉及的 SWRL 规则（本次操作若执行了规则推理） */
    private List<RuleItem> rules;

    @Data
    public static class EntityItem {
        private String provEntityUri;
        private String entityType;
        private String label;
        private String iri;
    }

    @Data
    public static class RelationItem {
        private String sourceIri;
        private String sourceLabel;
        /** 对象属性 IRI */
        private String predicate;
        /** 对象属性名称（可选，用于友好展示） */
        private String predicateLabel;
        private String targetIri;
        private String targetLabel;
    }

    @Data
    public static class RuleItem {
        private String name;
        private String description;
        private String iri;
    }
}
