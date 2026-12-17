package com.ontomind.instantiation.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

/**
 * 实例化任务实体
 */
@Data
@Entity
@Table(name = "tm_instantiation_task")
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class InstantiationTask {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "tenant_id", nullable = false)
    private String tenantId;

    @Column(nullable = false, length = 200)
    private String name;

    /**
     * 本体实例化版本号，如 "1.0.0", "1.1.0", "2.0.0"
     */
    @Column(length = 50)
    private String version;

    /**
     * 加载模式: OVERWRITE(全量覆盖) / APPEND(增量追加)
     */
    @Column(name = "load_mode", length = 20)
    @Enumerated(EnumType.STRING)
    private LoadMode loadMode;

    /**
     * Jena TDB2 中对应的命名图名称，如 "inst_{taskId}_v1"。存的是实例 graph_uri（含 __v 指纹），
     * 与 tm_ontology_instance.graph_uri 同宽 500，避免历史叠加值/长实例名保存失败。
     */
    @Column(name = "jena_model_name", length = 5000)
    private String jenaModelName;

    @Column(name = "ontology_id", nullable = false)
    private String ontologyId;

    @Column(name = "datasource_id")
    private String datasourceId;

    /**
     * 多数据源 ID 列表 JSON（["ds-id-1","ds-id-2",...]）。
     * 实例化支持跨多个数据库连接；datasource_id 保留为首个数据源以兼容旧客户端。
     */
    @Column(name = "datasource_ids", columnDefinition = "TEXT")
    private String datasourceIds;

    /**
     * 表→类映射配置 JSON
     * 格式: [{"tableName":"t_company","classIri":"http://...#Company","classLabel":"公司"},...]
     */
    @Column(name = "table_class_mapping", columnDefinition = "TEXT")
    private String tableClassMapping;

    /**
     * 字段→属性映射配置 JSON
     * 格式: [{"tableName":"t_company","classIri":"...","mappings":[
     *   {"column":"id","propertyIri":"...","propertyLabel":"标识","dataType":"string",
     *    "transformRule":"direct","confidence":0.95,"status":"suggested"}]}]
     */
    @Column(name = "field_property_mapping", columnDefinition = "TEXT")
    private String fieldPropertyMapping;

    /**
     * 推理配置 JSON
     * 格式: {"reasoningMode":"full|incremental|consistency_only",
     *        "onFailure":"block|warn|ignore"}
     */
    @Column(name = "reasoning_config", columnDefinition = "TEXT")
    private String reasoningConfig;

    /**
     * 预览信息 JSON（对象属性映射存储于此）
     * 格式: {"totalRows":1000,"estimatedIndividuals":500,"estimatedTriples":3000,
     *        "estimatedDataSize":"2.5MB","estimatedDuration":"30s"}
     */
    @Column(name = "preview_info", columnDefinition = "TEXT")
    private String previewInfo;

    /**
     * Step2 AI 映射过滤/纠正汇总 JSON（供「映射洞察」报告展示）。
     * 格式: {"removed":[{"reason":"class-ownership-ambiguous","className":"...","propertyIri":"...","tableName":"...","column":"..."}],
     *        "corrected":[...],"counts":{"removed":3,"corrected":2},"byReason":{"class-ownership-ambiguous":2,...}}
     */
    @Column(name = "mapping_filter_report", columnDefinition = "TEXT")
    private String mappingFilterReport;

    /**
     * 跨表关联键配置 JSON（同一类的数据属性跨多张表时，指定主表↔扩展表的关联键列）。
     * 格式: [{"className":"公司","tableName":"company_contact","joinKeyColumn":"company_id","mainKeyColumn":""}]
     * 其中 tableName 为扩展表（非该类主表），joinKeyColumn 为扩展表里与主表主语键对齐的列，
     * mainKeyColumn 为可选的主表键列（留空则用主表主键/手工主键覆盖）。
     */
    @Column(name = "table_join_keys", columnDefinition = "TEXT")
    private String tableJoinKeys;

    /**
     * TTL内容备份（合并后的最终 TTL，对应知识服务的 merged.ttl）
     */
    @Column(name = "ttl_backup", columnDefinition = "TEXT")
    private String ttlBackup;

    /**
     * TTL 最近一次人工编辑/替换时间（Step4 编辑审计，墙上时间）。
     */
    @Column(name = "ttl_edited_at")
    private LocalDateTime ttlEditedAt;

    /**
     * 本体 TTL（平台导出的本体 schema，对应知识服务的 original.ttl）。
     * db_ttl / db_only / ttl_only 模式 Step1 保存时由 fetchOntologyTtlForPipeline 写入。
     */
    @Column(name = "original_ttl", columnDefinition = "TEXT")
    private String originalTtl;

    /**
     * 用户上传的 TTL（仅 ttl_only 模式，对应知识服务的 uploaded.ttl）。
     */
    @Column(name = "uploaded_ttl", columnDefinition = "TEXT")
    private String uploadedTtl;

    /**
     * 执行结果 JSON
     * 格式: {"loadedRows":500,"generatedIndividuals":250,"generatedTriples":1500,
     *        "skippedRows":2,"errorCount":0,"durationMs":5000}
     */
    @Column(name = "result_info", columnDefinition = "TEXT")
    private String resultInfo;

    /**
     * 错误日志 JSON
     * 格式: [{"rowIndex":10,"tableName":"t_company","error":"字段类型不匹配","detail":"..."},...]
     */
    @Column(name = "error_log", columnDefinition = "TEXT")
    private String errorLog;

    /**
     * 执行日志 JSON（定时调度/立即执行 每次运行的摘要记录）
     * 格式: [{"id":"uuid","startedAt":"...","finishedAt":"...","status":"SUCCESS|FAILED",
     *         "summary":"生成3,245条三元组","triplesCount":3245,"errorMessage":null}]
     */
    @Column(name = "execution_logs", columnDefinition = "TEXT")
    private String executionLogs;

    /**
     * 时间过滤配置 JSON
     * 格式: {"enabled":true,"timeRange":{"mode":"sinceLastRun|relative","value":"24h"},
     *        "columnDetection":{"mode":"regex|exact","patterns":["..."],"fallbackColumns":["..."]},
     *        "tableFilter":{"includeAll":true,"specificTables":[]}}
     */
    @Column(name = "time_filter_config", columnDefinition = "TEXT")
    private String timeFilterConfig;

    @Column(length = 50)
    @Enumerated(EnumType.STRING)
    private TaskStatus status;

    @Column(name = "step", nullable = false)
    @Enumerated(EnumType.STRING)
    private TaskStep currentStep;

    @Column(length = 500)
    private String description;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    // ==================== 定时调度字段 ====================

    @Column(name = "schedule_enabled")
    private Boolean scheduleEnabled;

    @Column(name = "schedule_cron", length = 100)
    private String scheduleCron;

    @Column(name = "last_scheduled_run_at")
    private LocalDateTime lastScheduledRunAt;

    @Column(name = "next_scheduled_run_at")
    private LocalDateTime nextScheduledRunAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
        if (status == null) status = TaskStatus.DRAFT;
        if (currentStep == null) currentStep = TaskStep.DATA_SOURCE_SELECT;
        if (tenantId == null) tenantId = "default";
        if (version == null) version = "1.0.0";
        if (loadMode == null) loadMode = LoadMode.OVERWRITE;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public enum TaskStatus {
        DRAFT,          // 草稿
        MAPPING,        // 映射配置中
        PREVIEWING,     // 预览中
        LOADING,        // 加载中
        REASONING,      // 推理中
        COMPLETED,      // 完成
        FAILED,         // 失败
        ROLLED_BACK     // 已回滚
    }

    public enum TaskStep {
        DATA_SOURCE_SELECT,   // 第一步：数据源选择
        DATA_MAPPING,         // 第二步：数据映射配置
        DATA_LOADING          // 第三步：数据加载
    }

    public enum LoadMode {
        OVERWRITE,   // 全量覆盖
        APPEND       // 增量追加
    }
}
