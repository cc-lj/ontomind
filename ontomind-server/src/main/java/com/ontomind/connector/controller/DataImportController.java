package com.ontomind.connector.controller;

import com.ontomind.common.response.Result;
import com.ontomind.connector.model.DataImportJob;
import com.ontomind.connector.service.DataImportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 数据导入管理控制器（Excel/CSV → 物理数据库表）
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/data-import")
@RequiredArgsConstructor
@Tag(name = "数据导入管理", description = "文件数据导入到物理数据库表")
public class DataImportController {

    private final DataImportService dataImportService;

    @Operation(summary = "预览导入（获取推断的 schema 和样本数据）")
    @GetMapping("/preview/{fileUploadId}")
    public Result<DataImportService.ImportPreviewResult> previewImport(
            @PathVariable String fileUploadId,
            @RequestParam(required = false) String sheetName,
            @RequestParam(required = false) String configJson) {
        return Result.success(dataImportService.previewImport(fileUploadId, sheetName, configJson));
    }

    @Operation(summary = "列出数据源下已有的导入表（用于追加模式）")
    @GetMapping("/existing-tables/{datasourceId}")
    public Result<List<DataImportService.ExistingTableInfo>> listExistingTables(
            @PathVariable String datasourceId) {
        return Result.success(dataImportService.listExistingTables(datasourceId));
    }

    @Operation(summary = "列出 JDBC 数据源的 schema 列表（用于新建表选择 schema）")
    @GetMapping("/schemas/{datasourceId}")
    public Result<List<String>> listSchemas(@PathVariable String datasourceId) {
        return Result.success(dataImportService.listSchemas(datasourceId));
    }

    @Operation(summary = "预览追加模式的自动列映射", description = "按目标表列名/注释匹配 Excel 表头，返回源文件列序的映射，供前端确认后再导入")
    @GetMapping("/column-mapping/{fileUploadId}")
    public Result<List<DataImportService.ColumnMapping>> previewColumnMapping(
            @PathVariable String fileUploadId,
            @RequestParam String datasourceId,
            @RequestParam String targetTable,
            @RequestParam(required = false) String configJson) {
        return Result.success(dataImportService.previewColumnMapping(fileUploadId, datasourceId, targetTable, configJson));
    }

    @Operation(summary = "启动数据导入任务")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/start")
    public Result<DataImportJob> startImport(@RequestBody Map<String, String> body) {
        String fileUploadId = body.get("fileUploadId");
        String datasourceId = body.get("datasourceId");
        String sheetName = body.get("sheetName");
        String configJson = body.get("configJson");
        String targetTable = body.get("targetTable"); // null=创建新表, 非null=追加到已有表

        if (fileUploadId == null || fileUploadId.isEmpty()) {
            throw new com.ontomind.common.exception.BusinessException("fileUploadId 不能为空");
        }
        if (datasourceId == null || datasourceId.isEmpty()) {
            throw new com.ontomind.common.exception.BusinessException("datasourceId 不能为空");
        }

        // 预览阶段已统计的总行数，用于进度百分比显示（未传按 0=不确定兜底）
        int totalRows = 0;
        try {
            totalRows = Integer.parseInt(body.getOrDefault("totalRows", "0"));
        } catch (NumberFormatException ignored) {
            totalRows = 0;
        }

        DataImportJob job = dataImportService.startImport(fileUploadId, datasourceId, sheetName, configJson, targetTable, totalRows);
        return Result.success(job);
    }

    @Operation(summary = "批量启动数据导入任务", description = "多个文件依次导入到同一张表（创建模式首文件建表，其余追加；追加模式全部追加）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/start-batch")
    public Result<List<DataImportJob>> startBatchImport(@RequestBody Map<String, Object> body) {
        Object fileUploadIdsObj = body.get("fileUploadIds");
        if (!(fileUploadIdsObj instanceof List<?>)) {
            throw new com.ontomind.common.exception.BusinessException("fileUploadIds 不能为空");
        }
        @SuppressWarnings("unchecked")
        List<String> fileUploadIds = (List<String>) fileUploadIdsObj;
        String datasourceId = body.get("datasourceId") != null ? body.get("datasourceId").toString() : null;
        String sheetName = body.get("sheetName") != null ? body.get("sheetName").toString() : null;
        String configJson = body.get("configJson") != null ? body.get("configJson").toString() : null;
        String targetTable = body.get("targetTable") != null ? body.get("targetTable").toString() : null;

        if (datasourceId == null || datasourceId.isEmpty()) {
            throw new com.ontomind.common.exception.BusinessException("datasourceId 不能为空");
        }

        int totalRows = 0;
        Object totalRowsObj = body.get("totalRows");
        if (totalRowsObj != null) {
            try {
                totalRows = Integer.parseInt(totalRowsObj.toString());
            } catch (NumberFormatException ignored) {
                totalRows = 0;
            }
        }

        List<DataImportJob> jobs = dataImportService.startBatchImport(
                fileUploadIds, datasourceId, sheetName, configJson, targetTable, totalRows);
        return Result.success(jobs);
    }

    @Operation(summary = "查询导入任务进度")
    @GetMapping("/jobs/{jobId}")
    public Result<DataImportJob> getImportJob(@PathVariable String jobId) {
        return Result.success(dataImportService.getImportJob(jobId));
    }

    @Operation(summary = "列出导入任务（加载记录）", description = "tenantId 不传时跨租户查询；按数据源过滤时返回该数据源的全部加载记录")
    @GetMapping("/jobs")
    public Result<List<DataImportJob>> listImportJobs(
            @RequestParam(required = false) String tenantId,
            @RequestParam(required = false) String datasourceId) {
        return Result.success(dataImportService.listImportJobs(tenantId, datasourceId));
    }

    @Operation(summary = "取消导入任务")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping("/jobs/{jobId}/cancel")
    public Result<DataImportJob> cancelImport(@PathVariable String jobId) {
        return Result.success(dataImportService.cancelImport(jobId));
    }

    @Operation(summary = "删除导入任务及其物理表")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/jobs/{jobId}")
    public Result<Void> deleteImportAndTable(@PathVariable String jobId) {
        dataImportService.deleteImportAndTable(jobId);
        return Result.success();
    }

    @Operation(summary = "删除一条加载历史记录", description = "仅删除记录，不会删除已导入的物理表；仅允许删除已结束的任务")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/jobs/{jobId}/record")
    public Result<Void> deleteHistoryRecord(@PathVariable String jobId) {
        dataImportService.deleteHistoryRecord(jobId);
        return Result.success();
    }

    @Operation(summary = "检查文件是否已导入")
    @GetMapping("/check/{fileUploadId}")
    public Result<Map<String, Object>> checkFileImported(@PathVariable String fileUploadId) {
        boolean imported = dataImportService.isFileAlreadyImported(fileUploadId);
        return Result.success(Map.of("imported", imported));
    }
}
