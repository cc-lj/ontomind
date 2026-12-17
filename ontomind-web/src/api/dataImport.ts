import client from './client';

/** 导入任务 */
export interface ImportJob {
  id: string;
  tenantId: string;
  fileUploadId: string;
  datasourceId: string;
  virtualTableId?: string;
  physicalTableName: string;
  sheetName?: string;
  totalRows: number;
  importedRows: number;
  batchSize: number;
  progressPercent: number;
  status: 'PENDING' | 'PROCESSING' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  errorMessage?: string;
  schemaJson?: string;
  configJson?: string;
  startedAt?: string;
  completedAt?: string;
  createdAt: string;
  updatedAt: string;
}

/** 已有表信息（用于追加模式选择目标表） */
export interface ExistingTableInfo {
  tableName: string;
  schema: string;
  columnCount: number;
  columnNames: string[];
}

/** 追加模式自动列映射的单列结果（供确认后导入） */
export interface ColumnMapping {
  sourceColumn: string;      // Excel 表头（可能为中文）
  targetColumn: string | null; // 目标表物理列名（英文）；未匹配时为 null
  targetComment?: string | null; // 目标列注释（中文）
  matched: boolean;          // 是否按名称/注释命中（false = 按位置兜底或未匹配）
  matchType: 'name' | 'comment' | 'position' | 'unmatched';
}

/** 导入预览结果 */
export interface ImportPreviewResult {
  schema: {
    tableName: string;
    schema?: string;
    columns: Array<{
      name: string;
      type: string;
      nullable: boolean;
      comment?: string;
    }>;
    primaryKey?: string[];
    foreignKeys?: any[];
    virtualTableId?: string;
  };
  sampleData: string[][];
  totalRows: number;
  totalColumns: number;
  sheetName: string;
}

/**
 * 数据导入 API（Excel/CSV → 物理数据库表）
 */

/** 预览导入（获取推断的 schema 和样本数据） */
export async function previewImport(
  fileUploadId: string,
  sheetName?: string,
  configJson?: string,
): Promise<ImportPreviewResult> {
  const res: any = await client.get(`/data-import/preview/${fileUploadId}`, {
    params: { sheetName, configJson },
  });
  return res.data;
}

/** 列出数据源下已有的导入表（用于追加模式） */
export async function listExistingTables(
  datasourceId: string,
): Promise<ExistingTableInfo[]> {
  const res: any = await client.get(`/data-import/existing-tables/${datasourceId}`);
  return res.data;
}

/** 列出 JDBC 数据源的 schema 列表 */
export async function listSchemas(datasourceId: string): Promise<string[]> {
  const res: any = await client.get(`/data-import/schemas/${datasourceId}`);
  return res.data;
}

/** 预览追加模式的自动列映射（供用户确认后再导入） */
export async function previewColumnMapping(
  fileUploadId: string,
  datasourceId: string,
  targetTable: string,
  configJson?: string,
): Promise<ColumnMapping[]> {
  const res: any = await client.get(`/data-import/column-mapping/${fileUploadId}`, {
    params: { datasourceId, targetTable, configJson },
  });
  return res.data;
}

/** 启动导入任务 */
export async function startImport(params: {
  fileUploadId: string;
  datasourceId: string;
  sheetName?: string;
  configJson?: string;
  targetTable?: string; // null=创建新表, 指定=追加到已有表
  totalRows?: number; // 预览阶段已统计的总行数，用于进度百分比显示
}): Promise<ImportJob> {
  const res: any = await client.post('/data-import/start', params);
  return res.data;
}

/** 批量启动导入任务（多文件依次导入到同一张表） */
export async function startBatchImport(params: {
  fileUploadIds: string[];
  datasourceId: string;
  sheetName?: string;
  configJson?: string;
  targetTable?: string; // 追加模式：目标表；创建模式：可传 "schema.自定义表名"，留空则由后端按首文件名生成
  totalRows?: number; // 首文件预览总行数，用于该任务进度百分比显示
}): Promise<ImportJob[]> {
  const res: any = await client.post('/data-import/start-batch', params);
  return res.data;
}

/** 查询导入任务进度 */
export async function getImportJob(jobId: string): Promise<ImportJob> {
  const res: any = await client.get(`/data-import/jobs/${jobId}`);
  return res.data;
}

/** 列出导入任务（加载记录）。不传 tenantId 时跨租户查询 */
export async function listImportJobs(params?: {
  tenantId?: string;
  datasourceId?: string;
}): Promise<ImportJob[]> {
  const res: any = await client.get('/data-import/jobs', { params });
  return res.data;
}

/** 取消导入任务 */
export async function cancelImport(jobId: string): Promise<ImportJob> {
  const res: any = await client.post(`/data-import/jobs/${jobId}/cancel`);
  return res.data;
}

/** 删除导入任务及其物理表 */
export async function deleteImportAndTable(jobId: string): Promise<void> {
  await client.delete(`/data-import/jobs/${jobId}`);
}

/** 删除一条加载历史记录（仅删记录，不删除已导入的物理表） */
export async function deleteImportRecord(jobId: string): Promise<void> {
  await client.delete(`/data-import/jobs/${jobId}/record`);
}

/** 检查文件是否已导入 */
export async function checkFileImported(
  fileUploadId: string,
): Promise<{ imported: boolean }> {
  const res: any = await client.get(`/data-import/check/${fileUploadId}`);
  return res.data;
}
