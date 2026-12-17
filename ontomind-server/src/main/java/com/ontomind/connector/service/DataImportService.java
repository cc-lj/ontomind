package com.ontomind.connector.service;

import com.ontomind.connector.model.DataImportJob;
import com.ontomind.connector.model.TableSchema;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 数据导入服务接口（Excel/CSV → 物理数据库表）
 */
public interface DataImportService {

    /**
     * 导入预览结果
     */
    record ImportPreviewResult(
            TableSchema schema,
            List<List<String>> sampleData,
            int totalRows,
            int totalColumns,
            String sheetName
    ) {}

    /**
     * 已有表的简要信息
     */
    record ExistingTableInfo(
            String tableName,      // 如 "fd_a1b2c3d4_Sheet1"
            String schema,          // "fd"
            int columnCount,
            List<String> columnNames
    ) {}

    /**
     * 追加模式自动列映射的单列结果（供前端确认后再导入）
     */
    record ColumnMapping(
            String sourceColumn,   // Excel 表头（可能为中文）
            String targetColumn,   // 目标表物理列名（英文）；未匹配时为 null
            String targetComment,  // 目标列注释（中文）；无注释时为 null
            boolean matched,       // 是否按名称/注释命中（false = 按位置兜底或未匹配）
            String matchType       // "name" | "comment" | "position" | "unmatched"
    ) {}

    /**
     * 预览导入（获取推断的 schema 和样本数据）
     */
    ImportPreviewResult previewImport(String fileUploadId, String sheetName, String configJson);

    /**
     * 启动异步数据导入任务
     * @param targetTable 目标表全名（如 "fd.fd_xxx_Sheet1"），null 表示自动创建新表
     * @param totalRows 预览阶段已统计的总行数（用于进度百分比显示，避免导入时再读一遍文件统计）
     */
    DataImportJob startImport(String fileUploadId, String datasourceId, String sheetName,
                              String configJson, String targetTable, int totalRows);

    /**
     * 批量启动导入任务：将多个文件依次导入到同一张物理表。
     * <p>
     * 语义：
     * <ul>
     *   <li>追加模式（configJson.importMode=append）：所有文件依次追加到 {@code targetTable}；</li>
     *   <li>创建模式：第一个文件建表并导入，其余文件依次追加到该新表（结构以第一个文件为准）。</li>
     * </ul>
     * 返回每个文件对应的独立任务（按传入顺序），便于前端逐文件展示进度/错误。
     *
     * @param totalRows 第一个文件的预览总行数（用于该任务进度百分比，其余任务按不确定处理）
     */
    List<DataImportJob> startBatchImport(List<String> fileUploadIds, String datasourceId, String sheetName,
                                         String configJson, String targetTable, int totalRows);

    /**
     * 列出数据源下已有的导入表（用于追加模式选择目标表）
     */
    List<ExistingTableInfo> listExistingTables(String datasourceId);

    /**
     * 列出 JDBC 数据源的可用 schema（用于新建表选择 schema）
     */
    List<String> listSchemas(String datasourceId);

    /**
     * 预览追加模式的自动列映射（按目标列名/注释匹配 Excel 表头），
     * 返回源文件列序的映射列表，供前端展示让用户确认后再触发导入。
     *
     * @param configJson 导入侧覆盖配置（hasHeader 等），可为 null
     */
    List<ColumnMapping> previewColumnMapping(String fileUploadId, String datasourceId, String targetTable, String configJson);

    /**
     * 获取导入任务详情
     */
    DataImportJob getImportJob(String jobId);

    /**
     * 列出导入任务
     */
    List<DataImportJob> listImportJobs(String tenantId, String datasourceId);

    /**
     * 取消正在运行的导入任务
     */
    DataImportJob cancelImport(String jobId);

    /**
     * 删除导入任务及其物理表
     */
    void deleteImportAndTable(String jobId);

    /**
     * 只删除一条加载历史记录（不影响已导入的物理表）。
     * 仅允许删除已结束（成功/失败/已取消）的任务。
     */
    void deleteHistoryRecord(String jobId);

    /**
     * 清理创建时间早于 cutoff 的已结束加载历史记录。
     *
     * @return 删除的记录数
     */
    int cleanupHistory(LocalDateTime cutoff);

    /**
     * 检查文件是否已经导入过
     */
    boolean isFileAlreadyImported(String fileUploadId);
}
