import client from './client';
import { getToken } from '@/utils/auth';
import type { TimeFilterConfig } from '@/types/instantiation';

/**
 * 本体实例化 API
 */

/** 获取数据源信息（表列表、行数等） */
export async function getDataSourceInfo(datasourceId: string): Promise<any> {
  const res: any = await client.get(`/instantiation/datasource/${datasourceId}/info`);
  return res.data;
}

/** 获取多数据源聚合信息（合并各数据源表并分配全局唯一 tableKey） */
export async function getDataSourceInfoMultiple(datasourceIds: string[]): Promise<any> {
  const res: any = await client.get('/instantiation/datasources/info', {
    params: { ids: datasourceIds.join(',') },
  });
  return res.data;
}

/** 获取多数据源轻量表摘要分页（Step1 表列表：字母排序 + 关键字过滤 + 分页，不含完整列定义） */
export async function listDataSourceTablesPaged(
  datasourceIds: string[],
  params: { keyword?: string; page?: number; size?: number },
): Promise<{ total: number; page: number; size: number; datasources: any[]; tables: any[] }> {
  const res: any = await client.get('/instantiation/datasources/tables', {
    params: { ids: datasourceIds.join(','), ...params },
  });
  return res.data;
}

/** 获取多数据源全部表的全局唯一 tableKey 列表（字母排序，供前端全选） */
export async function listDataSourceTableKeys(datasourceIds: string[]): Promise<string[]> {
  const res: any = await client.get('/instantiation/datasources/table-keys', {
    params: { ids: datasourceIds.join(',') },
  });
  return res.data || [];
}

/** 获取任务列表 */
export async function listTasks(tenantId: string = 'default'): Promise<any[]> {
  const res: any = await client.get('/instantiation/tasks', { params: { tenantId } });
  return res.data || [];
}

/** 获取指定本体下已完成的实例化版本列表 */
export async function listCompletedVersions(ontologyId: string): Promise<any[]> {
  const res: any = await client.get('/instantiation/versions', { params: { ontologyId } });
  return res.data || [];
}

// ==================== 实例化流水线 API ====================

/** Step1: 初始化流水线任务（上传TTL + 选择数据源） */
export async function initPipeline(data: {
  ttlContent?: string;
  mode: string;
  ontologyId?: string;
  datasourceId?: string;
  datasourceIds?: string[];
  selectedTables?: string[];
  name: string;
  description?: string;
  tenantId?: string;
  instanceId?: string;
}): Promise<any> {
  const res: any = await client.post('/instantiation/pipeline/init', data);
  return res.data;
}

/** 获取流水线任务详情 */
export async function getPipelineTask(taskId: string): Promise<any> {
  const res: any = await client.get(`/instantiation/pipeline/tasks/${taskId}`);
  return res.data;
}

/** 获取流水线任务列表（分页，支持关键字搜索，不传tenantId则返回所有租户） */
export async function listPipelineTasks(params?: {
  tenantId?: string;
  keyword?: string;
  page?: number;
  size?: number;
}): Promise<{ content: any[]; totalElements: number; totalPages: number; number: number; size: number }> {
  const res: any = await client.get('/instantiation/pipeline/tasks', { params });
  // 兼容旧格式（数组）和新格式（分页对象）
  if (Array.isArray(res.data)) {
    return { content: res.data, totalElements: res.data.length, totalPages: 1, number: 0, size: res.data.length };
  }
  return res.data;
}

/** 删除流水线任务 */
export async function deletePipelineTask(taskId: string): Promise<void> {
  await client.delete(`/instantiation/pipeline/tasks/${taskId}`);
}

/** 批量删除流水线任务 */
export async function batchDeletePipelineTasks(taskIds: string[]): Promise<{
  total: number;
  deleted: number;
  failed: number;
  errors: { taskId: string; error: string }[];
}> {
  const res: any = await client.delete('/instantiation/pipeline/tasks/batch', {
    data: taskIds,
  });
  return res.data;
}

/** Step2: 生成映射（调用LLM） */
export async function generateMapping(data: {
  taskId: string;
  modelId: string;
  systemPrompt: string;
}): Promise<any> {
  const res: any = await client.post('/instantiation/pipeline/mapping/generate', data);
  return res.data;
}

/** Step2: 流式生成映射（SSE），支持实时输出 */
export function createPipelineMappingSSE(
  taskId: string,
  params: { providerId?: string; modelId?: string; systemPrompt?: string },
  handlers: {
    onEvent: (event: string, data: any) => void;
    onError: (error: any) => void;
    onComplete: () => void;
  },
): { close: () => void } {
  const abortController = new AbortController();
  const baseUrl = '/ontomind/api/v1';
  const query = new URLSearchParams({ taskId });
  if (params.providerId) query.append('providerId', params.providerId);
  if (params.modelId) query.append('modelId', params.modelId);
  const url = `${baseUrl}/instantiation/pipeline/mapping/generate-stream?${query.toString()}`;

  const bodyParts: Record<string, string> = {};
  if (params.systemPrompt) bodyParts.systemPrompt = params.systemPrompt;
  const body = Object.keys(bodyParts).length > 0 ? JSON.stringify(bodyParts) : undefined;

  let streamFinished = false;

  fetch(url, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${getToken()}`,
      Accept: 'text/event-stream',
      ...(body ? { 'Content-Type': 'application/json' } : {}),
    },
    body,
    signal: abortController.signal,
  }).then(async (response) => {
    if (!response.ok) {
      handlers.onError(new Error(`HTTP ${response.status}`));
      return;
    }
    const reader = response.body!.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let eventName = '';
    let dataLines: string[] = [];
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split('\n');
        buffer = lines.pop() || '';
        for (const line of lines) {
          if (line.startsWith('event:')) {
            eventName = line.substring(6).trim();
          } else if (line.startsWith('data:')) {
            dataLines.push(line.substring(5).trim());
          } else if (line === '' && dataLines.length > 0) {
            const dataStr = dataLines.join('\n');
            if (eventName === 'done' || eventName === 'result') streamFinished = true;
            try {
              handlers.onEvent(eventName, JSON.parse(dataStr));
            } catch {
              handlers.onEvent(eventName, dataStr);
            }
            eventName = '';
            dataLines = [];
          }
        }
      }
      if (dataLines.length > 0) {
        if (eventName === 'done' || eventName === 'result') streamFinished = true;
        const dataStr = dataLines.join('\n');
        try {
          handlers.onEvent(eventName, JSON.parse(dataStr));
        } catch {
          handlers.onEvent(eventName, dataStr);
        }
      }
      streamFinished = true;
      handlers.onComplete();
    } catch (streamErr: any) {
      if (streamFinished && streamErr?.message === 'network error') {
        handlers.onComplete();
      } else if (!streamFinished) {
        handlers.onError(streamErr);
      } else {
        handlers.onError(streamErr);
      }
    }
  }).catch((e: any) => {
    if (e.name !== 'AbortError' && !streamFinished) {
      handlers.onError(e);
    }
  });

  return {
    close: () => abortController.abort(),
  };
}

/** Step2: 获取默认系统提示词模板 */
export async function getDefaultSystemPrompt(taskId: string): Promise<any> {
  const res: any = await client.get(`/instantiation/pipeline/prompt-template/${taskId}`);
  return res.data;
}

/** Step2: 保存映射确认 */
export async function saveMappingConfirm(taskId: string, mapping: {
  dataPropertyMappings: any[];
  objectPropertyMappings: any[];
  tableJoinKeys?: any[];
}): Promise<any> {
  const res: any = await client.put(`/instantiation/pipeline/mapping/${taskId}`, mapping);
  return res.data;
}

/** Step2: 映射结果洞察分析（类IRI缺失/多对多N:N风险等修复指引） */
export async function analyzeMapping(taskId: string, mapping: {
  dataPropertyMappings: any[];
  objectPropertyMappings: any[];
  tableJoinKeys?: any[];
}): Promise<MappingAnalysisReport> {
  const res: any = await client.post(`/instantiation/pipeline/mapping/${taskId}/analyze`, mapping);
  return res.data;
}

/** Step2: 单独保存跨表关联键（后端按字段部分更新，不会覆盖数据/对象属性映射） */
export async function saveTableJoinKeys(taskId: string, tableJoinKeys: any[]): Promise<any> {
  const res: any = await client.put(`/instantiation/pipeline/mapping/${taskId}`, { tableJoinKeys });
  return res.data;
}

/** Step2: 自动修复对象属性 join 字段配对（值域不匹配的目标列 → 目标表中值域最重合的列） */
export async function autoFixMapping(taskId: string, mapping: {
  dataPropertyMappings: any[];
  objectPropertyMappings: any[];
}): Promise<AutoFixResult> {
  const res: any = await client.post(`/instantiation/pipeline/mapping/${taskId}/auto-fix`, mapping);
  return res.data;
}

export interface AutoFixItem {
  className: string;
  targetClassLabel: string;
  sourceColumn: string;
  from: string;
  to: string;
  ratio?: number;
}

export interface AutoFixResult {
  dataPropertyMappings: any[];
  /** 数据属性侧修正/剔除/去重的行数（编造属性、SWRL 推导属性、类归属、时间类型） */
  dataFixedCount?: number;
  objectPropertyMappings: any[];
  fixes: AutoFixItem[];
  fixedCount: number;
}

export interface MappingIssueRef {
  /** 问题对应的定位目标：data=数据属性映射行，object=对象属性映射行，
   *  data_join_key=数据属性跨表关联键卡片 */
  table: 'data' | 'object' | 'data_join_key';
  /** 定位到映射表行时的行号（table=data/object 时有效） */
  index?: number;
}

export interface MappingIssue {
  severity: 'error' | 'warning' | 'info';
  code: string;
  title: string;
  detail: string;
  suggestion: string;
  items: string[];
  /** 与 items 一一对应，用于点击定位到具体映射行；无定位目标的条目为 null 占位（保持与 items 下标对齐） */
  refs?: (MappingIssueRef | null)[];
}

/** Step2 AI 映射清理/纠正明细（洞察报告汇总用） */
export interface MappingFilterItem {
  reason: string;
  className?: string;
  classIri?: string;
  propertyIri?: string;
  propertyLabel?: string;
  tableName?: string;
  column?: string;
  detail?: string;
  from?: string;
  to?: string;
}

export interface MappingFilterSummary {
  generatedAt?: string;
  removed?: MappingFilterItem[];
  corrected?: MappingFilterItem[];
  counts?: { removed?: number; corrected?: number };
  byReason?: Record<string, number>;
}

export interface MappingAnalysisReport {
  summary: {
    dataPropertyCount: number;
    objectPropertyCount: number;
    classCount: number;
    issueCount: number;
    errorCount: number;
    warningCount: number;
    infoCount: number;
  };
  issues: MappingIssue[];
  /** 生成/自动修复阶段被剔除或修正的映射汇总 */
  filterSummary?: MappingFilterSummary;
}

/** Step2: 导出映射为 Excel 文件（直接下载，避免浏览器安全扫描） */
export async function exportMappingExcel(taskId: string): Promise<void> {
  const baseUrl = import.meta.env.VITE_API_BASE_URL || '/ontomind/api/v1';
  // 浏览器原生 <a> 下载无法携带 Authorization 头，需通过 query string 传递 token，
  // 后端 JwtAuthenticationFilter 已支持从 ?token= 兜底提取（与 backup.ts / skill.ts 一致）
  const token = getToken();
  const a = document.createElement('a');
  a.href = `${baseUrl}/instantiation/pipeline/mapping/${taskId}/export?token=${encodeURIComponent(token || '')}`;
  a.download = `mapping_${taskId}.xlsx`;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
}

/** 导入时的规则 body 覆盖校验结果（缺失即相关规则必然 0 命中） */
export interface RuleBodyCoverage {
  checked: boolean;
  missingCount: number;
  missingClassCount: number;
  iriMismatchCount: number;
  items: Array<{ classKey: string; className: string; missing: Record<string, string> }>;
  hint: string;
}

/** Step2: 从 Excel 文件导入映射。strictRuleBodyCheck=true 时缺规则依赖属性直接拒绝导入 */
export async function importMappingExcel(taskId: string, file: File, strictRuleBodyCheck = false): Promise<{
  saved: boolean;
  dataPropertyCount: number;
  objectPropertyCount: number;
  joinKeyCount?: number;
  /** 导入时自动补齐的跨表关联键条数 */
  joinKeyAutoFilledCount?: number;
  autoFilledCount?: number;
  ruleBodyCoverage?: RuleBodyCoverage;
}> {
  const baseUrl = '/ontomind/api/v1';
  const url = `${baseUrl}/instantiation/pipeline/mapping/${taskId}/import`;
  const formData = new FormData();
  formData.append('file', file);
  formData.append('strictRuleBodyCheck', String(strictRuleBodyCheck));
  const response = await fetch(url, {
    method: 'POST',
    headers: { Authorization: `Bearer ${getToken()}` },
    body: formData,
  });
  if (!response.ok) {
    const text = await response.text();
    throw new Error(`导入失败: ${text || `HTTP ${response.status}`}`);
  }
  const json = await response.json();
  return json.data || json;
}

/** Step3: 触发生成实例 */
export async function triggerGenerate(data: {
  taskId: string;
  engine?: string;
  skipMerge?: boolean;
  directLoad?: boolean;
  overwrite?: boolean;
  shaclEnabled?: boolean;
  shaclMode?: 'sync' | 'async';
}): Promise<any> {
  const res: any = await client.post('/instantiation/pipeline/generate', data);
  return res.data;
}

/** Step3: 查询生成状态 */
export async function getGenerateStatus(jobId: string): Promise<any> {
  const res: any = await client.get(`/instantiation/pipeline/generate/status/${jobId}`);
  return res.data;
}

/** Step3: 获取持久化的 RML 映射报告（刷新后仍可读） */
export async function getRmlReport(taskId: string): Promise<{ hasReport: boolean; rmlReport?: any; rmlContent?: string; rmlMarkdown?: string }> {
  const res: any = await client.get(`/instantiation/pipeline/${taskId}/rml-report`);
  return res.data;
}

/** Step3: 下载 RML 映射报告（type=ttl 原始映射 / type=md Markdown / type=json 结构化报告） */
export function downloadRmlReport(taskId: string, type: 'ttl' | 'md' | 'json' = 'ttl'): void {
  const baseUrl = import.meta.env.VITE_API_BASE_URL || '/ontomind/api/v1';
  const token = getToken();
  const a = document.createElement('a');
  a.href = `${baseUrl}/instantiation/pipeline/${taskId}/rml-report/download?type=${type}&token=${encodeURIComponent(token || '')}`;
  a.download = type === 'ttl' ? `rml_mapping_${taskId}.ttl` : type === 'md' ? `rml_report_${taskId}.md` : `rml_report_${taskId}.json`;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
}

/** Step3: SSE 流式输出实例生成日志 */
export function streamGenerateLogs(
  jobId: string,
  handlers: {
    onLog: (log: { timestamp: number; level: string; message: string }) => void;
    onDone: (result: { status: string; progress: number; error?: string }) => void;
    onError: (error: any) => void;
  },
): { close: () => void } {
  const abortController = new AbortController();
  const baseUrl = '/ontomind/api/v1';
  const url = `${baseUrl}/instantiation/pipeline/generate/stream/${jobId}`;

  let streamFinished = false;

  fetch(url, {
    method: 'GET',
    headers: {
      Authorization: `Bearer ${getToken()}`,
      Accept: 'text/event-stream',
    },
    signal: abortController.signal,
  }).then(async (response) => {
    if (!response.ok) {
      handlers.onError(new Error(`HTTP ${response.status}`));
      return;
    }
    const reader = response.body!.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let eventName = '';
    let dataLines: string[] = [];

    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split('\n');
        buffer = lines.pop() || '';
        for (const line of lines) {
          if (line.startsWith('event:')) {
            eventName = line.substring(6).trim();
          } else if (line.startsWith('data:')) {
            dataLines.push(line.substring(5).trim());
          } else if (line === '' && dataLines.length > 0) {
            const dataStr = dataLines.join('\n');
            try {
              const parsed = JSON.parse(dataStr);
              if (eventName === 'log') {
                handlers.onLog(parsed);
              } else if (eventName === 'done') {
                streamFinished = true;
                handlers.onDone(parsed);
              }
            } catch {
              // ignore unparseable
            }
            eventName = '';
            dataLines = [];
          }
        }
      }
      if (dataLines.length > 0) {
        const dataStr = dataLines.join('\n');
        try {
          const parsed = JSON.parse(dataStr);
          if (eventName === 'done') {
            streamFinished = true;
            handlers.onDone(parsed);
          }
        } catch { /* ignore */ }
      }
      handlers.onError(new Error('SSE stream ended unexpectedly'));
    } catch (streamErr: any) {
      if (streamFinished && streamErr?.message === 'network error') {
        // normal close after done
      } else if (!streamFinished) {
        handlers.onError(streamErr);
      }
    }
  }).catch((e: any) => {
    if (e.name !== 'AbortError' && !streamFinished) {
      handlers.onError(e);
    }
  });

  return { close: () => abortController.abort() };
}

/** Step4: 获取TTL预览 */
/** TTL 工件来源：磁盘合并文件 / 磁盘实例文件+DB header / 仅 TTL 模式的 DB / 未就绪 */
export type TtlSource = 'disk_merged' | 'disk_instances' | 'db' | 'none';
/** 编辑模式：在线全文编辑 / 下载后上传替换 / 仅预览下载 */
export type TtlEditMode = 'full' | 'replace' | 'none';

/** Step1 输入来源明细（与后端 merge / 执行加载同一判定） */
export interface TtlInputStatus {
  mode: 'ttl_only' | 'database';
  /** 实际数据源：作业关联的本体模型 TTL / 用户上传补充 TTL / 历史合并产物 */
  source: 'ontology' | 'uploaded' | 'saved' | 'none';
  hasOntologyModel: boolean;
  /** 作业已选择本体（original_ttl 可能尚未拉取） */
  ontologySelected: boolean;
  hasUploadedInstanceTtl: boolean;
  /** 上传内容只有类/属性（旧字段，等价于 source=uploaded 且 !hasInstanceData） */
  uploadedIsModelOnly: boolean;
  /** 已有可复用的保存产物（Step4 修改过 / 磁盘 merged.ttl / 含实例的 ttlBackup） */
  hasSavedTtl: boolean;
  /** Step4 有手工修改（上传新文件并合并会覆盖它） */
  ttlEdited: boolean;
  /** 数据源是否含实例个体；false 时加载后实例数为 0（仅提示，不拦截） */
  hasInstanceData: boolean;
  ready: boolean;
  reason: string;
}

/** TTL 就绪状态与编辑能力（Step4 编辑入口、Step5 加载闸门共用） */
export interface TtlInfo {
  ready: boolean;
  source: TtlSource;
  editMode: TtlEditMode;
  editable: boolean;
  totalBytes: number;
  version: string;
  /** 映射已变更、当前仍是上次生成结果 */
  stale: boolean;
  /** 实例生成进行中（此时禁止编辑/加载） */
  busy: boolean;
  /** 是否可加载：ready 之外还包含「无工件但可从 TDB2 反导」的存量/一键执行任务 */
  loadable?: boolean;
  readyReason: string;
  editedAt?: string;
  inlineEditMaxBytes?: number;
  replaceUploadMaxBytes?: number;
  /** Step1 输入来源明细（仅 ttl-info 返回） */
  ttlInput?: TtlInputStatus;
}

export interface TtlPreviewData extends TtlInfo {
  fileId: string;
  content: string;
  totalLines: number;
}

export async function getTtlPreview(fileId: string, offset: number = 0, limit: number = 50000): Promise<TtlPreviewData> {
  const res: any = await client.get(`/instantiation/pipeline/preview/${fileId}`, {
    params: { offset, limit },
  });
  return res.data;
}

/** Step4/5: TTL 就绪状态与编辑能力 */
export async function getTtlInfo(taskId: string): Promise<TtlInfo> {
  const res: any = await client.get(`/instantiation/pipeline/${taskId}/ttl-info`);
  return res.data;
}

/** Step4: 在线编辑用全文（超过在线编辑上限时后端返回 TTL_TOO_LARGE） */
export async function getTtlFullContent(fileId: string): Promise<TtlPreviewData> {
  const res: any = await client.get(`/instantiation/pipeline/preview/${fileId}/full`);
  return res.data;
}

/** Step4: 保存在线编辑后的TTL（expectedVersion 防多标签页/生成并发覆盖） */
export async function saveTtlContent(fileId: string, content: string, expectedVersion?: string): Promise<TtlInfo & { saved: boolean }> {
  const res: any = await client.put(`/instantiation/pipeline/preview/${fileId}`, { content, expectedVersion });
  return res.data;
}

/** Step4: 大文件下载→编辑→上传替换 */
export async function replaceTtlFile(taskId: string, file: File, expectedVersion?: string): Promise<TtlInfo & { saved: boolean }> {
  const form = new FormData();
  form.append('file', file);
  if (expectedVersion) form.append('expectedVersion', expectedVersion);
  // 不手动设置 Content-Type：浏览器/axios 需要自行追加 multipart boundary
  const res: any = await client.post(`/instantiation/pipeline/${taskId}/ttl/replace`, form);
  return res.data;
}

/** Step5: 加载到Jena TDB2 */
export async function loadToJena(data: {
  taskId: string;
  overwrite: boolean;
  fusekiBaseUrl?: string;
  shaclEnabled?: boolean;
  shaclMode?: 'sync' | 'async';
  /** 手动加载是否落执行日志（调度器路径不传，避免重复记录） */
  recordExecutionLog?: boolean;
}): Promise<any> {
  const res: any = await client.post('/instantiation/pipeline/load', data);
  return res.data;
}

/** Step5: 查询加载状态 */
export async function getLoadStatus(jobId: string): Promise<any> {
  const res: any = await client.get(`/instantiation/pipeline/load/status/${jobId}`);
  return res.data;
}

/** 停止生成/加载作业（Step3 生成、Step5 加载、一步到位通用） */
export async function cancelPipelineJob(jobId: string): Promise<{ cancelled: boolean; status?: string }> {
  const res: any = await client.post(`/instantiation/pipeline/job/cancel/${jobId}`);
  return res.data;
}

/** Step5: SSE流式获取加载日志 */
export function streamLoadLogs(
  jobId: string,
  handlers: {
    onLog: (log: { timestamp: number; level: string; message: string }) => void;
    onDone: (result: { status: string; progress: number; error?: string }) => void;
    onError: (error: any) => void;
  },
): { close: () => void } {
  const abortController = new AbortController();
  const baseUrl = '/ontomind/api/v1';
  const url = `${baseUrl}/instantiation/pipeline/load/stream/${jobId}`;

  let streamFinished = false;

  fetch(url, {
    method: 'GET',
    headers: {
      Authorization: `Bearer ${getToken()}`,
      Accept: 'text/event-stream',
    },
    signal: abortController.signal,
  }).then(async (response) => {
    if (!response.ok) {
      handlers.onError(new Error(`HTTP ${response.status}`));
      return;
    }
    const reader = response.body!.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let eventName = '';
    let dataLines: string[] = [];

    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split('\n');
        buffer = lines.pop() || '';
        for (const line of lines) {
          if (line.startsWith('event:')) {
            eventName = line.substring(6).trim();
          } else if (line.startsWith('data:')) {
            dataLines.push(line.substring(5).trim());
          } else if (line === '' && dataLines.length > 0) {
            const dataStr = dataLines.join('\n');
            try {
              const parsed = JSON.parse(dataStr);
              if (eventName === 'log') {
                handlers.onLog(parsed);
              } else if (eventName === 'done') {
                streamFinished = true;
                handlers.onDone(parsed);
              }
            } catch {
              // ignore unparseable
            }
            eventName = '';
            dataLines = [];
          }
        }
      }
      if (dataLines.length > 0) {
        const dataStr = dataLines.join('\n');
        try {
          const parsed = JSON.parse(dataStr);
          if (eventName === 'done') {
            streamFinished = true;
            handlers.onDone(parsed);
          }
        } catch { /* ignore */ }
      }
      if (!streamFinished) {
        handlers.onError(new Error('SSE stream ended unexpectedly'));
      }
    } catch (streamErr: any) {
      if (streamFinished && streamErr?.message === 'network error') {
        // normal close after done
      } else if (!streamFinished) {
        handlers.onError(streamErr);
      }
    }
  }).catch((e: any) => {
    if (e.name !== 'AbortError' && !streamFinished) {
      handlers.onError(e);
    }
  });

  return { close: () => abortController.abort() };
}

/** SPARQL 查询代理 */
export async function executeSparqlQuery(taskId: string, query: string): Promise<any> {
  const res: any = await client.post(`/instantiation/pipeline/sparql/${taskId}`, { query });
  return res.data;
}

/** 更新流水线任务 */
export async function updatePipelineTask(taskId: string, data: any): Promise<any> {
  const res: any = await client.put(`/instantiation/pipeline/tasks/${taskId}`, data);
  return res.data;
}

// ==================== 定时调度 ====================

/** 配置/更新流水线定时调度（含时间过滤配置） */
export async function updatePipelineSchedule(
  taskId: string,
  data: {
    scheduleEnabled: boolean;
    scheduleCron: string;
    timeFilterConfig?: TimeFilterConfig;
  },
): Promise<any> {
  const res: any = await client.put(`/instantiation/pipeline/tasks/${taskId}/schedule`, data);
  return res.data;
}

/** 查询流水线定时调度状态 */
export async function getPipelineSchedule(taskId: string): Promise<any> {
  const res: any = await client.get(`/instantiation/pipeline/tasks/${taskId}/schedule`);
  return res.data;
}

/** 立即执行一次流水线任务（测试定时调度） */
export async function triggerRunNow(taskId: string): Promise<any> {
  const res: any = await client.post(`/instantiation/pipeline/tasks/${taskId}/run-now`);
  return res.data;
}

// ==================== 流水线 TTL 上传 ====================

/** 上传TTL内容到Agent临时目录 */
export async function uploadPipelineTtl(taskId: string, content: string, targetFilename?: string): Promise<any> {
  const res: any = await client.post('/instantiation/pipeline/ttl-upload', {
    task_id: taskId,
    content,
    target_filename: targetFilename || 'original.ttl',
  });
  return res.data;
}

/** 从平台获取本体TTL并写入Agent临时目录 */
export async function fetchOntologyTtlForPipeline(taskId: string, ontologyId: string): Promise<any> {
  const res: any = await client.post('/instantiation/pipeline/ttl-fetch-ontology', {
    task_id: taskId,
    ontology_id: ontologyId,
  });
  return res.data;
}

/** 合并本体TTL和用户上传TTL（仅TTL模式） */
export async function mergePipelineTtl(taskId: string): Promise<any> {
  const res: any = await client.post('/instantiation/pipeline/ttl-merge', {
    task_id: taskId,
  });
  return res.data;
}

// ==================== 租户管理 API ====================

/** 获取租户列表 */
export async function listTenants(withStorage: boolean = false): Promise<any[]> {
  const res: any = await client.get('/tenants', { params: { withStorage } });
  // 兼容新旧格式
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/** 获取租户详情 */
export async function getTenant(id: string): Promise<any> {
  const res: any = await client.get(`/tenants/${id}`);
  return res.data;
}

/** 创建租户 */
export async function createTenant(data: {
  name: string;
  description?: string;
}): Promise<any> {
  const res: any = await client.post('/tenants', data);
  return res.data;
}

/** 更新租户 */
export async function updateTenant(id: string, data: any): Promise<any> {
  const res: any = await client.put(`/tenants/${id}`, data);
  return res.data;
}

/** 删除租户 */
export async function deleteTenant(id: string): Promise<void> {
  await client.delete(`/tenants/${id}`);
}

// ==================== 本体实例管理 API ====================

/** 获取所有本体实例 */
export async function listInstances(withStorage: boolean = false): Promise<any[]> {
  const res: any = await client.get('/instances', { params: { withStorage } });
  // 兼容新旧格式
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/** 获取指定租户下的本体实例列表 */
export async function listInstancesByTenant(tenantId: string, withStorage: boolean = false): Promise<any[]> {
  const res: any = await client.get(`/instances/tenant/${tenantId}`, { params: { withStorage } });
  // 兼容新旧格式
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/** 获取本体实例详情 */
export async function getInstance(id: string): Promise<any> {
  const res: any = await client.get(`/instances/${id}`);
  return res.data;
}

/** 创建本体实例 */
export async function createInstance(data: {
  tenantId: string;
  name: string;
  graphUri: string;
  ontologyId?: string;
  description?: string;
}): Promise<any> {
  const res: any = await client.post('/instances', data);
  return res.data;
}

/** 更新本体实例 */
export async function updateInstance(id: string, data: any): Promise<any> {
  const res: any = await client.put(`/instances/${id}`, data);
  return res.data;
}

/** 删除本体实例 */
export async function deleteInstance(id: string): Promise<void> {
  await client.delete(`/instances/${id}`);
}

/** 清空本体实例数据（保留实例记录，仅清除命名图数据） */
export async function clearInstanceData(id: string): Promise<void> {
  await client.delete(`/instances/${id}/data`);
}
