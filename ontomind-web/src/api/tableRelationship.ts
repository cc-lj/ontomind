import client from './client';

// ====== Types ======

export interface BusinessDomain {
  id: string;
  tenantId: string;
  name: string;
  description?: string;
  currentVersionId?: string;
  createdAt: string;
  updatedAt: string;
}

export interface DomainSummary {
  id: string;
  name: string;
  description?: string;
  tableCount: number;
  relationshipCount: number;
  dsNames?: string[];
  currentVersionId?: string;
  createdAt: string;
  updatedAt: string;
}

export interface DomainTable {
  id: string;
  domainId: string;
  datasourceId: string;
  schemaName?: string;
  tableName: string;
}

export interface TableRelationship {
  id: string;
  domainId: string;
  versionId?: string;
  sourceTableId: string;
  targetTableId: string;
  sourceColumns: string; // JSON string
  targetColumns: string; // JSON string
  relationshipType: 'ONE_TO_ONE' | 'ONE_TO_MANY' | 'MANY_TO_ONE' | 'MANY_TO_MANY';
  joinType: 'INNER_JOIN' | 'LEFT_JOIN' | 'RIGHT_JOIN' | 'FULL_OUTER_JOIN';
  joinCondition?: string;
  description?: string;
  confidence: number;
  discoveryMethod: 'FOREIGN_KEY' | 'COLUMN_MATCH' | 'LLM_SEMANTIC' | 'MANUAL';
  semanticLabel?: string;
  metadataJson?: string;
  createdAt: string;
  updatedAt: string;
}

export interface RelationshipDetail extends TableRelationship {
  sourceTableName?: string;
  sourceSchemaName?: string;
  sourceDatasourceId?: string;
  targetTableName?: string;
  targetSchemaName?: string;
  targetDatasourceId?: string;
  sourceColumnsParsed?: string[];
  targetColumnsParsed?: string[];
}

export interface DomainVersion {
  id: string;
  domainId: string;
  versionLabel: string;
  versionNumber: number;
  triggerType: 'AUTO_DISCOVER' | 'MANUAL_SAVE' | 'YAML_IMPORT' | 'ROLLBACK';
  changeSummary?: string;
  yamlFullSnapshot?: string;
  relationshipsCount: number;
  createdAt: string;
  createdBy?: string;
}

export interface VersionDiffResult {
  versionA: { id: string; label: string };
  versionB: { id: string; label: string };
  diff: {
    added: TableRelationship[];
    removed: TableRelationship[];
    modified: { before: TableRelationship; after: TableRelationship }[];
  };
}

export interface YamlImportResult {
  imported: number;
  updated: number;
  skipped: number;
  errors: string[];
}

export interface DiscoveryProgress {
  taskId: string;
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED';
  progress?: string;
  relationships?: TableRelationship[];
  error?: string;
}

// ====== Domain CRUD ======

export async function createDomain(tenantId: string, data: { name: string; description?: string }) {
  const res: any = await client.post('/table-relationships/domains', data, { params: { tenantId } });
  return res.data;
}

export async function updateDomain(domainId: string, data: { name: string; description?: string }) {
  const res: any = await client.put(`/table-relationships/domains/${domainId}`, data);
  return res.data;
}

export async function deleteDomain(domainId: string) {
  const res: any = await client.delete(`/table-relationships/domains/${domainId}`);
  return res.data;
}

export async function getDomain(domainId: string): Promise<BusinessDomain> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}`);
  return res.data;
}

export async function listDomains(params: {
  tenantId?: string;
  keyword?: string;
  page?: number;
  size?: number;
}) {
  const res: any = await client.get('/table-relationships/domains', { params });
  return res.data;
}

export async function getDomainSummaries(tenantId: string = 'default'): Promise<DomainSummary[]> {
  const res: any = await client.get('/table-relationships/domains/summary', { params: { tenantId } });
  return res.data;
}

// ====== Table Import / Remove ======

export async function importTables(domainId: string, tables: { datasourceId: string; schemaName?: string; tableName: string }[]) {
  const res: any = await client.post(`/table-relationships/domains/${domainId}/tables`, { tables });
  return res.data;
}

export async function removeTable(domainId: string, tableId: string) {
  const res: any = await client.delete(`/table-relationships/domains/${domainId}/tables/${tableId}`);
  return res.data;
}

export async function getDomainTables(domainId: string): Promise<DomainTable[]> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}/tables`);
  return res.data;
}

// ====== Relationships ======

export async function createRelationship(data: {
  sourceTableId: string;
  targetTableId: string;
  sourceColumns: string[];
  targetColumns: string[];
  relationshipType?: string;
  joinType?: string;
  joinCondition?: string;
  description?: string;
  confidence?: number;
  semanticLabel?: string;
  businessRule?: string;
}, domainId: string): Promise<TableRelationship> {
  const res: any = await client.post('/table-relationships/relationships', data, { params: { domainId } });
  return res.data;
}

export async function updateRelationship(relationshipId: string, data: any): Promise<TableRelationship> {
  const res: any = await client.put(`/table-relationships/relationships/${relationshipId}`, data);
  return res.data;
}

export async function deleteRelationship(relationshipId: string, domainId: string) {
  const res: any = await client.delete(`/table-relationships/relationships/${relationshipId}`, { params: { domainId } });
  return res.data;
}

export async function getRelationshipDetail(relationshipId: string): Promise<RelationshipDetail> {
  const res: any = await client.get(`/table-relationships/relationships/${relationshipId}`);
  return res.data;
}

export async function listRelationships(params: {
  domainId: string;
  page?: number;
  size?: number;
  method?: string;
  minConfidence?: number;
}) {
  const res: any = await client.get('/table-relationships/relationships', { params });
  return res.data;
}

export async function getDomainRelationships(domainId: string): Promise<TableRelationship[]> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}/relationships`);
  return res.data;
}

export async function batchConfirmRelationships(relationshipIds: string[], domainId: string) {
  const res: any = await client.post('/table-relationships/relationships/batch/confirm', { relationshipIds, domainId });
  return res.data;
}

export async function batchDeleteRelationships(relationshipIds: string[], domainId: string) {
  const res: any = await client.post('/table-relationships/relationships/batch/delete', { relationshipIds, domainId });
  return res.data;
}

// ====== Discovery ======

export async function triggerDiscovery(domainId: string, providerId?: string, modelId?: string): Promise<{ taskId: string }> {
  const res: any = await client.post(`/table-relationships/domains/${domainId}/discover`, { providerId, modelId });
  return res.data;
}

export async function getDiscoveryProgress(domainId: string, taskId: string): Promise<DiscoveryProgress> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}/discover/${taskId}`);
  return res.data;
}

// ====== Export / Import ======

export function getYamlExportUrl(domainId: string): string {
  return `/ontomind/api/v1/table-relationships/domains/${domainId}/export/yaml`;
}

export function getOkfExportUrl(domainId: string): string {
  const ts = new Date().toISOString().replace(/[:.]/g, '').slice(0, 14);
  return `/ontomind/api/v1/table-relationships/domains/${domainId}/export/md`;
}

export async function importYaml(domainId: string, file: File): Promise<YamlImportResult> {
  const formData = new FormData();
  formData.append('file', file);
  const res: any = await client.post(`/table-relationships/domains/${domainId}/import/yaml`, formData, {
    headers: { 'Content-Type': 'multipart/form-data' },
  });
  return res.data;
}

export async function importYamlText(domainId: string, yamlContent: string): Promise<YamlImportResult> {
  const res: any = await client.post(`/table-relationships/domains/${domainId}/import/yaml-text`, { yamlContent });
  return res.data;
}

export async function validateYaml(yamlContent: string): Promise<string[]> {
  const res: any = await client.post('/table-relationships/domains/validate/yaml', { yamlContent });
  return res.data;
}

// ====== Versions ======

export async function listVersions(domainId: string): Promise<DomainVersion[]> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}/versions`);
  return res.data;
}

export async function getVersionDetail(domainId: string, versionId: string): Promise<DomainVersion> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}/versions/${versionId}`);
  return res.data;
}

export async function getVersionRelationships(domainId: string, versionId: string): Promise<TableRelationship[]> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}/versions/${versionId}/relationships`);
  return res.data;
}

export async function rollbackVersion(domainId: string, versionId: string): Promise<DomainVersion> {
  const res: any = await client.post(`/table-relationships/domains/${domainId}/versions/${versionId}/rollback`);
  return res.data;
}

export async function deleteVersion(domainId: string, versionId: string) {
  const res: any = await client.delete(`/table-relationships/domains/${domainId}/versions/${versionId}`);
  return res.data;
}

export async function diffVersions(domainId: string, versionIdA: string, versionIdB: string): Promise<VersionDiffResult> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}/versions/diff`, {
    params: { versionIdA, versionIdB },
  });
  return res.data;
}

export async function getVersionYamlContent(domainId: string, versionId: string): Promise<string> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}/versions/${versionId}/yaml-content`);
  return res.data?.yamlContent || '';
}

export function getVersionYamlDownloadUrl(domainId: string, versionId: string): string {
  return `/ontomind/api/v1/table-relationships/domains/${domainId}/versions/${versionId}/export/yaml`;
}

export function getVersionOkfDownloadUrl(domainId: string, versionId: string): string {
  return `/ontomind/api/v1/table-relationships/domains/${domainId}/versions/${versionId}/export/md`;
}

export async function getLatestRelationshipsSummary(domainId: string): Promise<any[]> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}/versions/latest/relationships-summary`);
  return res.data;
}

/** Notebook AI 代码生成上下文（表结构 + 关系 + 主键 + LLM友好文本） */
export interface NotebookContext {
  domainId: string;
  tableCount: number;
  relationshipCount: number;
  tables: Array<{
    tableId: string;
    tableName: string;
    schemaName?: string;
    datasourceId: string;
    primaryKey?: string[];
    columns?: Array<{ name: string; type: string; comment?: string }>;
    schemaError?: string;
  }>;
  relationships: Array<{
    id: string;
    fromTable: string;
    toTable: string;
    fromTableId: string;
    toTableId: string;
    relationshipType?: string;
    joinType?: string;
    joinCondition?: string;
    fromColumns?: string[];
    toColumns?: string[];
    confidence?: number;
    discoveryMethod?: string;
    description?: string;
  }>;
  llmContext: string;
}

export async function getNotebookContext(domainId: string): Promise<NotebookContext> {
  const res: any = await client.get(`/table-relationships/domains/${domainId}/notebook-context`);
  return res.data;
}

// ====== Model Providers (reuse existing) ======
export { getProviderList } from './model';

/** 获取后端统一管理的默认 LLM 关系发现系统提示词 */
export async function fetchDefaultDiscoveryPrompt(): Promise<string> {
  const res: any = await client.get('/table-relationships/domains/discovery-default-prompt');
  return res?.data?.prompt || '';
}

// ====== SSE Stream Discovery ======

export interface StreamDiscoveryParams {
  domainId: string;
  providerId?: string;
  modelId?: string;
  versionLabel?: string;
  contextText?: string;
  systemPrompt?: string;
}

/**
 * SSE 流式关系发现
 * @param onProgress - 接收每一步的进度文本
 * @param onDone - 完成时回调，携带汇总结果 JSON
 * @param onError - 错误时回调
 * @param signal - AbortSignal 用于取消
 */
export async function streamDiscovery(
  params: StreamDiscoveryParams,
  onProgress: (msg: string) => void,
  onDone: (result: { fkCount: number; colCount: number; inferredFkCount: number; bridgeCount: number; llmCount: number; totalCount: number; versionId: string; versionLabel: string }) => void,
  onError: (error: string) => void,
  signal?: AbortSignal,
): Promise<void> {
  const baseURL = '/ontomind/api/v1';
  const token = (await import('@/utils/auth')).getToken();

  const url = `${baseURL}/table-relationships/domains/${params.domainId}/discover-stream`;
  const response = await fetch(url, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify({
      providerId: params.providerId || null,
      modelId: params.modelId || null,
      versionLabel: params.versionLabel || null,
      contextText: params.contextText || null,
      systemPrompt: params.systemPrompt || null,
    }),
    signal,
  });

  if (!response.ok) {
    onError(`HTTP ${response.status}`);
    return;
  }

  const reader = response.body?.getReader();
  if (!reader) { onError('无法读取响应流'); return; }

  const decoder = new TextDecoder();
  let buffer = '';
  let currentEvent = '';
  let currentDataLines: string[] = [];

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split('\n');
    buffer = lines.pop() || '';
    for (const line of lines) {
      if (line.startsWith('event:')) {
        currentEvent = line.substring(6).trim();
        currentDataLines = [];
      } else if (line.startsWith('data:')) {
        currentDataLines.push(line.substring(5).trimStart());
      } else if (line === '' && currentEvent) {
        const data = currentDataLines.join('\n');
        if (currentEvent === 'error') {
          onError(data || '未知错误');
          return;
        }
        if (currentEvent === 'done') {
          try {
            const result = JSON.parse(data.trim());
            onDone(result);
          } catch {
            onDone({ fkCount: 0, colCount: 0, inferredFkCount: 0, bridgeCount: 0, llmCount: 0, totalCount: 0, versionId: '', versionLabel: '' });
          }
          return;
        }
        if (currentEvent === 'progress' && data) {
          onProgress(data);
        }
        currentEvent = '';
        currentDataLines = [];
      }
    }
  }
}
