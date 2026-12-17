package com.ontomind.instantiation.service;

import com.ontomind.instantiation.model.InstantiationTask;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 本体实例化服务接口
 */
public interface InstantiationService {

    // ==================== 任务查询 ====================

    List<InstantiationTask> listTasks(String tenantId);

    /**
     * 获取指定本体下所有已完成实例化的版本列表
     */
    List<InstantiationTask> listCompletedVersions(String ontologyId);

    // ==================== 数据源 ====================

    /**
     * 获取数据源关联的表列表与本体类列表
     */
    Map<String, Object> getDataSourceInfo(String datasourceId);

    /**
     * 多数据源聚合表信息：合并各数据源表并分配全局唯一 tableKey，返回 {datasources, tables, tableRowCounts}。
     */
    Map<String, Object> getDataSourceInfoMultiple(List<String> datasourceIds);

    /**
     * 多数据源轻量表摘要分页（表列表 Step1 展示用）：按字母排序 + 关键字过滤 + 分页，返回 {total, page, size, datasources, tables}。
     * 表摘要不含完整列定义（仅列数/主外键），避免大数据源 OOM。
     */
    Map<String, Object> listDataSourceTablesPaged(List<String> datasourceIds, String keyword, int page, int size);

    /**
     * 多数据源全部表的全局唯一 tableKey 列表（字母排序，供前端全选）。
     */
    List<String> listDataSourceTableKeys(List<String> datasourceIds);

    // ==================== 实例化流水线 ====================

    Map<String, Object> initPipeline(Map<String, Object> request);
    Map<String, Object> getPipelineTask(String taskId);
    /** 分页查询流水线任务列表（支持关键字搜索），返回 {content, totalElements, totalPages, number, size} */
    Map<String, Object> listPipelineTasks(String tenantId, String keyword, int page, int size);
    void deletePipelineTask(String taskId);
    Map<String, Object> batchDeletePipelineTasks(List<String> taskIds);
    Map<String, Object> updatePipelineTask(String taskId, Map<String, Object> updates);
    Map<String, String> getPipelinePromptTemplate(String taskId);
    Map<String, Object> generatePipelineMapping(Map<String, Object> request);
    SseEmitter generatePipelineMappingStream(String taskId, String providerId, String modelId, String systemPrompt);
    Map<String, Object> savePipelineMapping(String taskId, Map<String, Object> mapping);
    /**
     * 对 Step2 映射结果做洞察分析：检测类 IRI 缺失/无法解析（会退化为 Class0/Class1/Class2 占位类名）、
     * 属性 IRI 缺失/编造、列缺失/不在匹配表、低置信度、重复映射，以及对象属性的多对多(N:N)笛卡尔积风险。
     * 返回 {summary, issues} 供前端在 Step2 底部展示修复指引。
     */
    Map<String, Object> analyzePipelineMapping(String taskId, Map<String, Object> mapping);
    /**
     * 自动修复对象属性 join 字段配对：对值域匹配率低（源列/目标列不在同一 ID 域）的对象属性映射，
     * 在目标表中搜索与源列值域最重合的列并替换 targetMatchedColumn。返回 {objectPropertyMappings, fixes, fixedCount}。
     */
    Map<String, Object> autoFixPipelineMapping(String taskId, Map<String, Object> mapping);
    Map<String, Object> triggerPipelineGenerate(Map<String, Object> request);
    Map<String, Object> getPipelineGenerateStatus(String jobId);
    SseEmitter streamPipelineGenerate(String jobId);
    Map<String, Object> getTtlPreview(String fileId, int offset, int limit);
    /** TTL 就绪状态/编辑能力探测（Step4 编辑模式、Step5 加载闸门共用）。 */
    Map<String, Object> getTtlInfo(String taskId);
    /** 在线编辑用：拉取当前 TTL 全文；超过在线编辑上限时抛 TTL_TOO_LARGE。 */
    Map<String, Object> getTtlFullContent(String fileId);
    /** 保存在线编辑内容：写回预览/加载实际读取的同一份工件，并做版本校验。 */
    Map<String, Object> saveTtlPreview(String fileId, String content, String expectedVersion);
    /** 下载→编辑→上传替换：流式落盘、可选语法校验、原子替换。 */
    Map<String, Object> replaceTtlFile(String taskId, org.springframework.web.multipart.MultipartFile file,
                                       String expectedVersion);
    void downloadPipelineTtl(String fileId, jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException;
    Map<String, Object> getRmlReport(String taskId);
    void downloadRmlReport(String taskId, String type, jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException;
    Map<String, Object> loadToJena(Map<String, Object> request);
    Map<String, Object> getPipelineLoadStatus(String jobId);
    SseEmitter streamPipelineLoad(String jobId);
    /** 停止生成（Step3）/ 加载（Step5）作业：标记取消并销毁在跑子进程，作业状态置为 cancelled。 */
    Map<String, Object> cancelPipelineJob(String jobId);
    Map<String, Object> uploadPipelineTtl(Map<String, Object> request);
    Map<String, Object> fetchOntologyTtlForPipeline(Map<String, Object> request);
    Map<String, Object> mergePipelineTtl(Map<String, Object> request);
    Map<String, Object> executePipelineSparql(String taskId, String query);

    /**
     * 清理存量脏数据：删除本体命名图中、谓词不在本体已声明属性集合内的游离三元组
     * （历史版本「LLM 凭空造属性」写入的 :表名__列名 / :列名 未声明谓词）。
     * dryRun=true 只统计不删除；dryRun=false 才真正执行 DELETE WHERE。
     */
    Map<String, Object> cleanupOrphanProperties(String ontologyId, boolean dryRun);

    // ==================== 统计 ====================

    long countAllTasks();

    long countDistinctTenants();

    // ==================== 映射导入/导出 ====================

    /**
     * 导出映射结果为 Excel 文件（数据属性 + 对象属性两个工作簿）
     */
    void exportMapping(String taskId, HttpServletResponse response) throws IOException;

    /**
     * 从 Excel 文件导入映射结果，返回导入统计。
     *
     * @param strictRuleBodyCheck true 时若导入映射缺少 SWRL 规则 body 依赖的 (类, 数据属性) 则拒绝导入；
     *                            false 时仅在返回值 ruleBodyCoverage 中告警
     */
    Map<String, Object> importMapping(String taskId, MultipartFile file, boolean strictRuleBodyCheck) throws IOException;

    // ==================== 定时调度 ====================

    Map<String, Object> updatePipelineSchedule(String taskId, Map<String, Object> body);
    Map<String, Object> getPipelineSchedule(String taskId);

    // ==================== 实例删除联动 ====================

    /**
     * 回滚关联到指定命名图的所有流水线任务：实例库被删除后，其加载任务置为 ROLLED_BACK 并清除
     * instanceId / jenaModelName 引用，避免聊天/数据浏览下拉出现「未命名实例」孤儿项。
     *
     * @return 回滚的任务数
     */
    int rollbackTasksForGraphUri(String graphUri);

    /**
     * 回滚 result_info.instanceId 指向指定实例的任务（含从未加载、jena_model_name 为空的草稿任务）。
     * 实例删除联动：只按 jena_model_name 回滚会漏掉这些任务，留下悬空 instanceId，
     * 之后执行会回退到 base/兜底命名图或跨租户装载。
     *
     * @return 回滚的任务数
     */
    int rollbackTasksForInstanceId(String instanceId);

    /**
     * 重置关联到指定命名图的流水线任务的概览统计缓存为 0：实例库被「清空数据」后，其任务仍为 COMPLETED，
     * 但命名图已空，resultInfo 里持久化的 triplesCount/instanceCount/classCount 已陈旧，需置 0 才能让
     * 「知识库管理-概览」的实例总数正确归零（置 null 会让前端回退到 scoped SPARQL，而空图查询失败显示 "-"）。
     *
     * @return 重置统计的任务数
     */
    int resetOverviewStatsForGraphUri(String graphUri);

    /**
     * 实例「清空数据」采用「换图不删图」后：把关联到旧命名图的流水线任务的 jenaModelName 重绑到新命名图，
     * 并重置概览统计为 0（任务保持 COMPLETED、与新（空）命名图同身份）。否则旧图后台删除后，
     * 任务仍指向已删命名图，沦为孤儿，「知识库管理-概览」经 instanceId → graphUri 反查不到 COMPLETED 任务，
     * 只能在线兜底计算空图；且 MCP/聊天/数据浏览按 jenaModelName 反查会命中已删旧图。
     *
     * @return 重绑的任务数
     */
    int rebindTasksToGraphUriAndResetStats(String oldGraphUri, String newGraphUri);

    /**
     * 清理孤儿加载任务：扫描所有已完成（COMPLETED）任务，凡其 resultInfo.instanceId 指向的实例已不存在，
     * 则回滚之（幂等，启动时自愈）。
     *
     * @return 清理的任务数
     */
    int cleanupOrphanedLoadedTasks();

    /**
     * 收尾孤儿异步作业：把 tm_pipeline_async_job 中仍处于非终态的作业（Step3 生成 / Step5 加载）
     * 统一置 failed，并把失败原因写库；同时把仍停在 LOADING 的关联任务置 FAILED。
     * <p>作业状态原本只在内存，服务重启后内存态丢失，查询接口会永远返回 processing；
     * 启动时调用本方法（幂等），前端/调度器可立即拿到明确终态。</p>
     *
     * @return 收尾的作业数
     */
    int cleanupOrphanedAsyncJobs();
}
