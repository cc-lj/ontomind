import client from './client';
import type {
  DataSource,
  CreateDataSourceRequest,
  PageResult,
  TableInfo,
  TableData,
  SqlQueryResult,
  ApiResponse,
} from '@/types';

/**
 * 数据源管�?API
 */

/** 获取数据源列�?*/
export async function getDataSourceList(params: {
  page?: number;
  size?: number;
  keyword?: string;
  type?: string;
}): Promise<PageResult<DataSource>> {
  const res: any = await client.get('/datasources', { params });
  return res.data;
}

/** 获取数据源详�?*/
export async function getDataSource(id: string): Promise<DataSource> {
  const res: any = await client.get(`/datasources/${id}`);
  return res.data;
}

/** 创建数据�?*/
export async function createDataSource(data: CreateDataSourceRequest): Promise<DataSource> {
  const res: any = await client.post('/datasources', data);
  return res.data;
}

/** 更新数据�?*/
export async function updateDataSource(id: string, data: Partial<CreateDataSourceRequest>): Promise<DataSource> {
  const res: any = await client.put(`/datasources/${id}`, data);
  return res.data;
}

/** 删除数据�?*/
export async function deleteDataSource(id: string): Promise<void> {
  await client.delete(`/datasources/${id}`);
}

/** 批量删除数据源 */
export async function batchDeleteDataSources(ids: string[]): Promise<void> {
  await client.post('/datasources/batch-delete', ids);
}

/** 测试数据源连�?*/
export async function testConnection(id: string): Promise<{ success: boolean; message: string }> {
  const res: any = await client.post(`/datasources/${id}/test-connection`);
  return res.data;
}

/** 发现数据源中的表 */
export async function discoverTables(id: string): Promise<TableInfo[]> {
  const res: any = await client.get(`/datasources/${id}/tables`);
  return res.data;
}

/** 获取数据源表摘要（轻量分页，仅表名/列数/主外键/注释，不含列定义） */
export async function discoverTableSummaries(
  id: string,
  params: { page?: number; size?: number; keyword?: string } = {},
): Promise<PageResult<TableInfo>> {
  const res: any = await client.get(`/datasources/${id}/tables/summary`, { params });
  return res.data;
}

/** 获取数据源全部表摘要（轻量，不含列定义，供后台富化描述/主键/外键，避免整库物化列） */
export async function discoverAllTableSummaries(id: string): Promise<TableInfo[]> {
  const res: any = await client.get(`/datasources/${id}/tables/summary-all`);
  return res.data;
}

/** 获取指定表的详细 Schema（含列注释、表级 remarks） */
export async function getTableSchema(id: string, tableName: string, schema?: string): Promise<any> {
  const res: any = await client.get(`/datasources/${id}/tables/${tableName}/schema`, { params: { schema } });
  return res.data;
}

/** 查询表数据 */
export async function queryTableData(id: string, tableName: string, schema?: string, page: number = 0, size: number = 1000, count: boolean = true): Promise<TableData> {
  const res: any = await client.get(`/datasources/${id}/tables/${tableName}/data`, { params: { schema, page, size, count } });
  return res.data;
}

/** 通过自定义 SQL 执行增改删查（SELECT / INSERT / UPDATE / DELETE，单条）；page 从 0 起，仅 SELECT 分页时传 */
export async function executeCustomSql(id: string, sql: string, page?: number, pageSize?: number): Promise<SqlQueryResult> {
  const res: any = await client.post(`/datasources/${id}/execute-sql`, { sql, page, pageSize });
  return res.data;
}

/** 获取当前用户对数据源的读写权限（供前端按只读收窄 SQL 执行窗口） */
export async function getDataSourcePermissions(id: string): Promise<{ canRead: boolean; canWrite: boolean }> {
  const res: any = await client.get(`/datasources/${id}/permissions`);
  return res.data;
}

/** 获取数据源手工主键覆盖列表 */
export async function getPkOverrides(id: string): Promise<any[]> {
  const res: any = await client.get(`/datasources/${id}/pk-overrides`);
  return res.data;
}

/** 保存某表的手工主键覆盖（多列即复合键，空数组=清除恢复自动） */
export async function savePkOverride(id: string, tableName: string, pkColumns: string[], schema?: string): Promise<any> {
  const res: any = await client.put(`/datasources/${encodeURIComponent(id)}/pk-overrides/${encodeURIComponent(tableName)}`, pkColumns, { params: { schema } });
  return res.data;
}

/** 清除某表的手工主键覆盖 */
export async function deletePkOverride(id: string, tableName: string, schema?: string): Promise<void> {
  await client.delete(`/datasources/${encodeURIComponent(id)}/pk-overrides/${encodeURIComponent(tableName)}`, { params: { schema } });
}
