package com.ontomind.instantiation.controller;

import com.ontomind.common.response.Result;
import com.ontomind.instantiation.model.*;
import com.ontomind.instantiation.service.InstantiationService;
import com.ontomind.instantiation.service.PipelineSchedulerService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 本体实例化控制器
 */
@Tag(name = "本体实例化", description = "实例化流水线与数据加载")
@RestController
@RequestMapping("/api/v1/instantiation")
@RequiredArgsConstructor
public class InstantiationController {

    private final InstantiationService instantiationService;
    private final PipelineSchedulerService pipelineSchedulerService;

    // ==================== 任务查询 ====================

    @Operation(summary = "获取任务列表")
    @GetMapping("/tasks")
    public Result<List<InstantiationTask>> listTasks(
            @RequestParam(defaultValue = "default") String tenantId) {
        return Result.success(instantiationService.listTasks(tenantId));
    }

    @Operation(summary = "获取实例化任务统计（租户数、任务总数）")
    @GetMapping("/tasks/stats")
    public Result<Map<String, Long>> taskStats() {
        long tenantCount = instantiationService.countDistinctTenants();
        long totalCount = instantiationService.countAllTasks();
        return Result.success(Map.of("tenantCount", tenantCount, "totalCount", totalCount));
    }

    @Operation(summary = "获取指定本体下已完成的实例化版本列表")
    @GetMapping("/versions")
    public Result<List<InstantiationTask>> listCompletedVersions(
            @RequestParam String ontologyId) {
        return Result.success(instantiationService.listCompletedVersions(ontologyId));
    }

    // ==================== 数据源 ====================

    @Operation(summary = "获取数据源信息（表列表、行数等）")
    @GetMapping("/datasource/{datasourceId}/info")
    public Result<Map<String, Object>> getDataSourceInfo(@PathVariable String datasourceId) {
        return Result.success(instantiationService.getDataSourceInfo(datasourceId));
    }

    @Operation(summary = "多数据源聚合信息（合并各数据源表并分配全局唯一 tableKey）")
    @GetMapping("/datasources/info")
    public Result<Map<String, Object>> getDataSourceInfoMultiple(@RequestParam("ids") List<String> datasourceIds) {
        return Result.success(instantiationService.getDataSourceInfoMultiple(datasourceIds));
    }

    @Operation(summary = "多数据源轻量表摘要分页（Step1 表列表：字母排序 + 关键字过滤 + 分页，不含完整列定义）")
    @GetMapping("/datasources/tables")
    public Result<Map<String, Object>> listDataSourceTablesPaged(
            @RequestParam("ids") List<String> datasourceIds,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return Result.success(instantiationService.listDataSourceTablesPaged(datasourceIds, keyword, page, size));
    }

    @Operation(summary = "多数据源全部表全局唯一 tableKey 列表（字母排序，供前端全选）")
    @GetMapping("/datasources/table-keys")
    public Result<List<String>> listDataSourceTableKeys(@RequestParam("ids") List<String> datasourceIds) {
        return Result.success(instantiationService.listDataSourceTableKeys(datasourceIds));
    }

    // ==================== 实例化流水线 API ====================

    @Operation(summary = "流水线 Step1: 初始化流水线任务")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/init")
    public Result<Map<String, Object>> initPipeline(@RequestBody Map<String, Object> request) {
        return Result.success(instantiationService.initPipeline(request));
    }

    @Operation(summary = "获取流水线任务详情")
    @GetMapping("/pipeline/tasks/{taskId}")
    public Result<Map<String, Object>> getPipelineTask(@PathVariable String taskId) {
        return Result.success(instantiationService.getPipelineTask(taskId));
    }

    @Operation(summary = "获取流水线任务列表（tenantId为空则返回所有租户），支持分页与关键字搜索")
    @GetMapping("/pipeline/tasks")
    public Result<Map<String, Object>> listPipelineTasks(
            @RequestParam(required = false) String tenantId,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        return Result.success(instantiationService.listPipelineTasks(tenantId, keyword, page, size));
    }

    @Operation(summary = "删除流水线任务")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/pipeline/tasks/{taskId}")
    public Result<Void> deletePipelineTask(@PathVariable String taskId) {
        instantiationService.deletePipelineTask(taskId);
        return Result.success(null);
    }

    @Operation(summary = "批量删除流水线任务")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/pipeline/tasks/batch")
    public Result<Map<String, Object>> batchDeletePipelineTasks(
            @RequestBody List<String> taskIds) {
        return Result.success(instantiationService.batchDeletePipelineTasks(taskIds));
    }

    @Operation(summary = "更新流水线任务")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/pipeline/tasks/{taskId}")
    public Result<Map<String, Object>> updatePipelineTask(
            @PathVariable String taskId, @RequestBody Map<String, Object> updates) {
        return Result.success(instantiationService.updatePipelineTask(taskId, updates));
    }

    @Operation(summary = "流水线 Step2: 获取默认系统提示词模板")
    @GetMapping("/pipeline/prompt-template/{taskId}")
    public Result<Map<String, String>> getPipelinePromptTemplate(@PathVariable String taskId) {
        return Result.success(instantiationService.getPipelinePromptTemplate(taskId));
    }

    @Operation(summary = "流水线 Step2: 生成映射（调用LLM，同步）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/mapping/generate")
    public Result<Map<String, Object>> generatePipelineMapping(@RequestBody Map<String, Object> request) {
        return Result.success(instantiationService.generatePipelineMapping(request));
    }

    @Operation(summary = "流水线 Step2: 流式生成映射（调用LLM，SSE）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping(value = "/pipeline/mapping/generate-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter generatePipelineMappingStream(
            @RequestParam String taskId,
            @RequestParam(required = false) String providerId,
            @RequestParam(required = false) String modelId,
            @RequestBody(required = false) Map<String, String> body) {
        String systemPrompt = (body != null) ? body.get("systemPrompt") : null;
        return instantiationService.generatePipelineMappingStream(taskId, providerId, modelId, systemPrompt);
    }

    @Operation(summary = "流水线 Step2: 保存映射确认")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/pipeline/mapping/{taskId}")
    public Result<Map<String, Object>> savePipelineMapping(
            @PathVariable String taskId, @RequestBody Map<String, Object> mapping) {
        return Result.success(instantiationService.savePipelineMapping(taskId, mapping));
    }

    @Operation(summary = "流水线 Step2: 映射结果洞察分析（类IRI缺失/多对多N:N风险等修复指引）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/mapping/{taskId}/analyze")
    public Result<Map<String, Object>> analyzePipelineMapping(
            @PathVariable String taskId, @RequestBody Map<String, Object> mapping) {
        return Result.success(instantiationService.analyzePipelineMapping(taskId, mapping));
    }

    @Operation(summary = "流水线 Step2: 自动修复对象属性 join 字段配对")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/mapping/{taskId}/auto-fix")
    public Result<Map<String, Object>> autoFixPipelineMapping(
            @PathVariable String taskId, @RequestBody Map<String, Object> mapping) {
        return Result.success(instantiationService.autoFixPipelineMapping(taskId, mapping));
    }

    @Operation(summary = "流水线 Step2: 导出映射为Excel")
    @GetMapping("/pipeline/mapping/{taskId}/export")
    public void exportPipelineMapping(
            @PathVariable String taskId, HttpServletResponse response) throws IOException {
        instantiationService.exportMapping(taskId, response);
    }

    @Operation(summary = "流水线 Step2: 从Excel导入映射")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/mapping/{taskId}/import")
    public Result<Map<String, Object>> importPipelineMapping(
            @PathVariable String taskId, @RequestParam("file") MultipartFile file,
            @RequestParam(value = "strictRuleBodyCheck", defaultValue = "false") boolean strictRuleBodyCheck)
            throws IOException {
        return Result.success(instantiationService.importMapping(taskId, file, strictRuleBodyCheck));
    }

    @Operation(summary = "流水线 Step1: 上传TTL文件内容到Agent")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/ttl-upload")
    public Result<Map<String, Object>> uploadPipelineTtl(@RequestBody Map<String, Object> request) {
        return Result.success(instantiationService.uploadPipelineTtl(request));
    }

    @Operation(summary = "流水线 Step1: 获取本体TTL并写入Agent临时目录")
    @PostMapping("/pipeline/ttl-fetch-ontology")
    public Result<Map<String, Object>> fetchOntologyTtlForPipeline(@RequestBody Map<String, Object> request) {
        return Result.success(instantiationService.fetchOntologyTtlForPipeline(request));
    }

    @Operation(summary = "流水线 Step1: 合并本体TTL与用户上传TTL（仅TTL模式）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/ttl-merge")
    public Result<Map<String, Object>> mergePipelineTtl(@RequestBody Map<String, Object> request) {
        return Result.success(instantiationService.mergePipelineTtl(request));
    }

    @Operation(summary = "流水线 Step3: 触发实例生成")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/generate")
    public Result<Map<String, Object>> triggerPipelineGenerate(@RequestBody Map<String, Object> request) {
        return Result.success(instantiationService.triggerPipelineGenerate(request));
    }

    @Operation(summary = "流水线 Step3: 查询生成状态")
    @GetMapping("/pipeline/generate/status/{jobId}")
    public Result<Map<String, Object>> getPipelineGenerateStatus(@PathVariable String jobId) {
        return Result.success(instantiationService.getPipelineGenerateStatus(jobId));
    }

    @Operation(summary = "流水线 Step3: SSE流式输出生成日志")
    @GetMapping(value = "/pipeline/generate/stream/{jobId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamPipelineGenerate(@PathVariable String jobId) {
        return instantiationService.streamPipelineGenerate(jobId);
    }

    @Operation(summary = "流水线 Step4: 获取TTL预览")
    @GetMapping("/pipeline/preview/{fileId}")
    public Result<Map<String, Object>> getTtlPreview(
            @PathVariable String fileId,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "500") int limit) {
        return Result.success(instantiationService.getTtlPreview(fileId, offset, limit));
    }

    @Operation(summary = "流水线 Step4: 获取TTL全文（在线编辑用，超上限返回 TTL_TOO_LARGE）")
    @GetMapping("/pipeline/preview/{fileId}/full")
    public Result<Map<String, Object>> getTtlFullContent(@PathVariable String fileId) {
        return Result.success(instantiationService.getTtlFullContent(fileId));
    }

    @Operation(summary = "流水线 Step4/5: TTL 就绪状态与编辑能力")
    @GetMapping("/pipeline/{taskId}/ttl-info")
    public Result<Map<String, Object>> getTtlInfo(@PathVariable String taskId) {
        return Result.success(instantiationService.getTtlInfo(taskId));
    }

    @Operation(summary = "流水线 Step4: 上传替换 TTL（大文件，下载→编辑→上传）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/{taskId}/ttl/replace")
    public Result<Map<String, Object>> replaceTtlFile(
            @PathVariable String taskId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "expectedVersion", required = false) String expectedVersion) throws IOException {
        return Result.success(instantiationService.replaceTtlFile(taskId, file, expectedVersion));
    }

    @Operation(summary = "流水线 Step4: 下载完整TTL文件")
    @GetMapping("/pipeline/preview/{fileId}/download")
    public void downloadPipelineTtl(@PathVariable String fileId, jakarta.servlet.http.HttpServletResponse response) throws IOException {
        instantiationService.downloadPipelineTtl(fileId, response);
    }

    @Operation(summary = "流水线 Step3: 获取 RML 映射报告（持久化，刷新后可读）")
    @GetMapping("/pipeline/{taskId}/rml-report")
    public Result<Map<String, Object>> getRmlReport(@PathVariable String taskId) {
        return Result.success(instantiationService.getRmlReport(taskId));
    }

    @Operation(summary = "流水线 Step3: 下载 RML 映射报告（type=ttl 原始映射 / type=json 结构化报告）")
    @GetMapping("/pipeline/{taskId}/rml-report/download")
    public void downloadRmlReport(@PathVariable String taskId,
            @RequestParam(defaultValue = "ttl") String type,
            jakarta.servlet.http.HttpServletResponse response) throws IOException {
        instantiationService.downloadRmlReport(taskId, type, response);
    }

    @Operation(summary = "流水线 Step4: 保存用户编辑后的TTL")
    @PutMapping("/pipeline/preview/{fileId}")
    public Result<Map<String, Object>> saveTtlPreview(
            @PathVariable String fileId, @RequestBody Map<String, String> body) {
        return Result.success(instantiationService.saveTtlPreview(
                fileId, body.get("content"), body.get("expectedVersion")));
    }

    @Operation(summary = "流水线 Step5: 加载到Jena TDB2")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/load")
    public Result<Map<String, Object>> loadToJena(@RequestBody Map<String, Object> request) {
        return Result.success(instantiationService.loadToJena(request));
    }

    @Operation(summary = "流水线 Step5: 查询加载状态")
    @GetMapping("/pipeline/load/status/{jobId}")
    public Result<Map<String, Object>> getLoadStatus(@PathVariable String jobId) {
        return Result.success(instantiationService.getPipelineLoadStatus(jobId));
    }

    @Operation(summary = "流水线 Step5: SSE流式输出加载日志")
    @GetMapping(value = "/pipeline/load/stream/{jobId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamPipelineLoad(@PathVariable String jobId) {
        return instantiationService.streamPipelineLoad(jobId);
    }

    @Operation(summary = "停止流水线生成/加载作业（Step3/Step5/一步到位通用）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/job/cancel/{jobId}")
    public Result<Map<String, Object>> cancelPipelineJob(@PathVariable String jobId) {
        return Result.success(instantiationService.cancelPipelineJob(jobId));
    }

    @Operation(summary = "流水线 SPARQL查询代理")
    @PostMapping("/pipeline/sparql/{taskId}")
    public Result<Map<String, Object>> executePipelineSparql(
            @PathVariable String taskId, @RequestBody Map<String, String> body) {
        return Result.success(instantiationService.executePipelineSparql(taskId, body.get("query")));
    }

    @Operation(summary = "清理存量脏数据: 删除本体命名图中未声明的游离谓词三元组（dryRun=true 仅报告）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/ontology/{ontologyId}/cleanup-orphans")
    public Result<Map<String, Object>> cleanupOrphanProperties(
            @PathVariable String ontologyId,
            @RequestParam(defaultValue = "true") boolean dryRun) {
        return Result.success(instantiationService.cleanupOrphanProperties(ontologyId, dryRun));
    }

    // ==================== 定时调度 ====================

    @Operation(summary = "流水线定时调度: 配置/更新调度")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/pipeline/tasks/{taskId}/schedule")
    public Result<Map<String, Object>> updatePipelineSchedule(
            @PathVariable String taskId, @RequestBody Map<String, Object> body) {
        return Result.success(instantiationService.updatePipelineSchedule(taskId, body));
    }

    @Operation(summary = "流水线定时调度: 查询调度状态")
    @GetMapping("/pipeline/tasks/{taskId}/schedule")
    public Result<Map<String, Object>> getPipelineSchedule(@PathVariable String taskId) {
        return Result.success(instantiationService.getPipelineSchedule(taskId));
    }

    @Operation(summary = "流水线定时调度: 立即执行一次（测试用）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/pipeline/tasks/{taskId}/run-now")
    public Result<Map<String, Object>> runNow(@PathVariable String taskId) {
        boolean triggered = pipelineSchedulerService.triggerRunNow(taskId);
        if (triggered) {
            return Result.success(Map.of("message", "已触发立即执行，任务将在后台静默运行"));
        }
        return Result.success(Map.of("message", "任务正在执行中，请等待当前执行完成后再试"));
    }
}
