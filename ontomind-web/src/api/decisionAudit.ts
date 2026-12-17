import client from './client';
import type { ApiResponse, PageResult } from '@/types';

/**
 * 决策审计 API — 决策一等节点 + PROV-O 溯源
 */

export type DecisionType = 'QUERY' | 'INSERT' | 'UPDATE' | 'DELETE' | 'INFER' | 'ACTION' | 'TOOL';

/** 决策元数据（scenario/reasoning/outcome 为 JSON 字符串） */
export interface Decision {
  id: string;
  tenantId: string;
  instanceId: string;
  instanceGraphUri: string;
  type: DecisionType;
  scenario: string;
  reasoning: string;
  outcome: string;
  confidence: number;
  actorType: string;
  actorId: string;
  durationMs: number;
  decisionGraphUri: string;
  taskId: string;
  toolName: string;
  /** 步骤决策在同 taskId 下的执行顺序（从 0 起）；根决策为空 */
  stepIndex?: number;
  /** 本次执行选用的大模型名称（模型管理中的 modelId） */
  model?: string;
  /** 本次执行选用的大模型所属供应商（名称，回退 type） */
  provider?: string;
  createdAt: string;
  /** 同 taskId 下的步骤决策数（列表接口聚合返回，非持久化字段） */
  stepCount?: number;
}

/** 决策涉及的 PROV-O 实体 */
export interface DecisionEntity {
  id: string;
  decisionId: string;
  provEntityUri: string;
  entityType: string;
  label: string;
  iri: string;
}

export interface DecisionDetail {
  decision: Decision;
  entities: DecisionEntity[];
}

export interface ProvNode {
  id: string;
  type: string;
  label: string;
}

export interface ProvEdge {
  source: string;
  target: string;
  label: string;
}

export interface ProvenanceGraph {
  decisionId: string;
  graphUri: string;
  nodes: ProvNode[];
  edges: ProvEdge[];
}

export interface ListDecisionParams {
  page?: number;
  size?: number;
  sortBy?: string;
  sortDir?: string;
  type?: string;
  instanceId?: string;
  actorId?: string;
  keyword?: string;
  from?: string;
  to?: string;
}

/** 任务流程汇总（一次智能体运行 = 一个任务） */
export interface DecisionTask {
  taskId: string;
  rootDecisionId: string;
  type: string;
  instanceId: string;
  actorId: string;
  scenario: Record<string, any> | null;
  startedAt: string;
  endedAt: string;
  stepCount: number;
  /** 根决策选用的大模型名称（modelId） */
  model?: string;
  /** 根决策选用的大模型所属供应商 */
  provider?: string;
}

/** 任务流程详情：根决策 + 按执行顺序排列的步骤决策 */
export interface DecisionTaskFlow {
  taskId: string;
  root: Decision | null;
  steps: Decision[];
}

export interface ListTaskParams {
  instanceId?: string;
  actorId?: string;
}

/** 分页列表 */
export async function listDecisions(params: ListDecisionParams): Promise<PageResult<Decision>> {
  const res = await client.get<ApiResponse<PageResult<Decision>>>('/decisions', { params });
  return res.data;
}

/** 任务流程列表 */
export async function listDecisionTasks(params: ListTaskParams = {}): Promise<DecisionTask[]> {
  const res = await client.get<ApiResponse<DecisionTask[]>>('/decisions/tasks', { params });
  return res.data;
}

/** 任务流程详情 */
export async function getDecisionTaskFlow(taskId: string): Promise<DecisionTaskFlow> {
  const res = await client.get<ApiResponse<DecisionTaskFlow>>(`/decisions/tasks/${taskId}`);
  return res.data;
}

/** 详情（决策元数据 + 关联实体） */
export async function getDecisionDetail(id: string): Promise<DecisionDetail> {
  const res = await client.get<ApiResponse<DecisionDetail>>(`/decisions/${id}`);
  return res.data;
}

/** PROV-O 溯源子图（G6 渲染） */
export async function getDecisionProvenance(id: string): Promise<ProvenanceGraph> {
  const res = await client.get<ApiResponse<ProvenanceGraph>>(`/decisions/${id}/provenance`);
  return res.data;
}

/** 相似历史决策 */
export async function getSimilarDecisions(id: string): Promise<Decision[]> {
  const res = await client.get<ApiResponse<Decision[]>>(`/decisions/${id}/similar`);
  return res.data;
}

/** 批量删除决策（返回实际删除条数，与后端 decisions.size() 对齐） */
export async function batchDeleteDecisions(ids: string[]): Promise<number> {
  const res = await client.post<ApiResponse<number>>('/decisions/batch-delete', ids);
  return res.data;
}

/** 归档决策对象（MinIO 冷存储） */
export interface DecisionArchiveItem {
  key: string;
  size: number;
  lastModified: string | null;
  etag: string | null;
}

/** 列出归档决策对象（供「非结构化数据管理」浏览） */
export async function listArchivedDecisions(): Promise<DecisionArchiveItem[]> {
  const res = await client.get<ApiResponse<DecisionArchiveItem[]>>('/decisions/archive');
  return res.data;
}

/** 下载单个归档决策 JSON（返回 Blob） */
export async function downloadArchivedDecision(key: string): Promise<Blob> {
  const data = await client.get('/decisions/archive/download', {
    params: { key },
    responseType: 'blob',
  });
  return data as Blob;
}

/** 手工触发决策归档（仅管理员），返回本轮归档条数 */
export async function runDecisionArchive(): Promise<number> {
  const res = await client.post<ApiResponse<number>>('/decisions/archive/run');
  return res.data;
}

/** 按保留期立即执行归档（尊重 retention-days / archive-enabled），返回归档条数 */
export async function runRetentionArchive(): Promise<number> {
  const res = await client.post<ApiResponse<number>>('/decisions/archive/run-retention');
  return res.data;
}
