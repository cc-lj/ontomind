/**
 * 逻辑规则管理 API 模块
 * 提供 SWRL 规则 CRUD、词汇表查询、语法校验、测试执行等接口
 */
import client from './client';
import type {
  BusinessRule,
  CreateRuleRequest,
  SwrlVocabulary,
  SwrlValidationResult,
  RuleDependencyGraph,
  SimilarRulePair,
  MergeRuleRequest,
} from '@/types';

// ==================== 规则 CRUD ====================

/** 获取指定本体的所有规则 */
export async function getRulesByOntology(ontologyId: string): Promise<BusinessRule[]> {
  // ★ 使用大 page size 确保一次获取所有规则（后端默认 size=20 会截断）
  const res: any = await client.get(`/rules/ontology/${ontologyId}?size=1000`);
  // 兼容新旧格式：新格式为 {content, totalElements, ...}, 旧格式为数组
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/** 获取单条规则详情 */
export async function getRule(id: string): Promise<BusinessRule> {
  const res: any = await client.get(`/rules/${id}`);
  return res.data;
}

/** 创建规则 */
export async function createRule(data: CreateRuleRequest): Promise<BusinessRule> {
  const res: any = await client.post('/rules', data);
  return res.data;
}

/** 更新规则 */
export async function updateRule(id: string, data: Partial<CreateRuleRequest>): Promise<BusinessRule> {
  const res: any = await client.put(`/rules/${id}`, data);
  return res.data;
}

/** 删除规则 */
export async function deleteRule(id: string): Promise<void> {
  await client.delete(`/rules/${id}`);
}

/** 批量删除规则（不存在的 ID 会跳过并在 notFound 中返回，删除异常的在 failed 中返回） */
export async function deleteRules(ids: string[]): Promise<{ deleted: number; notFound: string[]; failed: string[] }> {
  const res: any = await client.post('/rules/batch-delete', { ids });
  return res.data ?? { deleted: ids.length, notFound: [], failed: [] };
}

/** 激活规则 */
export async function activateRule(id: string): Promise<BusinessRule> {
  const res: any = await client.post(`/rules/${id}/activate`);
  return res.data;
}

/** 停用规则 */
export async function deactivateRule(id: string): Promise<BusinessRule> {
  const res: any = await client.post(`/rules/${id}/deactivate`);
  return res.data;
}

/** 统计 SWRL 规则数量 */
export async function countSwrlRules(): Promise<number> {
  const res: any = await client.get('/rules/swrl-count');
  return res.data ?? 0;
}

// ==================== SWRL 词汇表 ====================

/** 获取 SWRL 规则构建所需的完整词汇表 */
export async function getSwrlVocabulary(ontologyId: string): Promise<SwrlVocabulary> {
  const res: any = await client.get(`/ontologies/${ontologyId}/swrl-vocabulary`);
  return res.data;
}

// ==================== SWRL 语法校验 ====================

/** 校验 SWRL 表达式 */
export async function validateSwrl(
  swrlRule: string,
  ontologyId?: string
): Promise<SwrlValidationResult> {
  const res: any = await client.post('/rules/validate-swrl', { swrlRule, ontologyId });
  return res.data;
}

/** 批量校验多条 SWRL 表达式（逐条语法校验 + 跨规则语义冲突检测，用于 if-else 拆分场景） */
export async function validateSwrlBatch(
  swrlRules: string[],
  ontologyId?: string
): Promise<SwrlValidationResult> {
  const res: any = await client.post('/rules/validate-swrl', { swrlRules, ontologyId });
  return res.data;
}

// ==================== TTL 同步 ====================

/** 将数据库中的规则同步到 TTL 文件（同时返回本体是否已实例化，决定是否展示「写入 TDB2」按钮） */
export async function syncRulesToTtl(ontologyId: string): Promise<{
  instantiated?: boolean;
  instanceCount?: number;
  graphs?: Array<{ instanceId: string; instanceName: string; tenantId: string; graphUri: string }>;
}> {
  const res: any = await client.post(`/ontologies/${ontologyId}/sync-rules-to-ttl`);
  return res.data;
}

/** 查询本体是否已实例化（只有已实例化才需要把测试规则并结果写入TDB2 并重新推理） */
export async function getTdb2RuleSyncStatus(ontologyId: string): Promise<{
  instantiated: boolean;
  instanceCount: number;
  graphs: Array<{ instanceId: string; instanceName: string; tenantId: string; graphUri: string }>;
}> {
  const res: any = await client.get(`/ontologies/${ontologyId}/tdb2-rule-sync-status`);
  return res.data;
}

/** 逐规则执行结果（顶部展示每条规则成功/失败）。
 *  error 有值 = 该规则真正执行异常 → 标「失败」；无 error 时即使命中 0 条也标「成功」。 */
export interface RuleRunResult {
  ruleName: string;
  matched?: number;
  derived?: number;
  inferred?: number;
  error?: string;
}

/** 测试规则并结果写入TDB2 的后台任务状态（新增规则物化执行过程） */
export interface RuleApplyJobStatus {
  jobId: string;
  ontologyId?: string;
  status: 'processing' | 'completed' | 'failed' | 'cancelled';
  total: number;
  done: number;
  ruleCount?: number;
  inferredTotal?: number;
  /** 去重后实际写回 TDB2 的推断三元组总数（与 inferredTotal「命中之和」口径不同） */
  writtenTotal?: number;
  currentInstanceName?: string;
  currentGraphUri?: string;
  message?: string;
  alreadyRunning?: boolean;
  startedAt?: number;
  finishedAt?: number;
  ruleResults?: RuleRunResult[];
  results?: Array<{
    instanceId?: string;
    instanceName?: string;
    graphUri?: string;
    status?: 'processing' | 'completed' | 'failed';
    ruleCount?: number;
    inferred?: number;
    error?: string;
    logs?: Array<{ level: string; message: string }>;
    /** 结构化定位诊断 + 单步调试（与 dry-run 同结构） */
    diagnostics?: Array<{ type: string; message: string; suggestion?: string }>;
    ruleDebug?: Array<{ ruleName: string; steps: Array<{ atom: string; type: string; matchCount: number; suggestion?: string }> }>;
  }>;
}

/** 把最新规则写入实例命名图（不动实例数据），后台触发 SWRL 物化（大库走增量投影）。
 *  @param instanceIds 要合入的实例 ID 集合；空/缺省 = 全部实例图
 *  @param ruleIds 要执行的规则 ID 集合；空/缺省 = 全部规则（勾选规则执行时传选中规则 ID） */
export async function applyRulesToTdb2(ontologyId: string, instanceIds?: string[], ruleIds?: string[]): Promise<RuleApplyJobStatus & {
  status: string;
  instanceCount: number;
  graphs: Array<{ instanceId: string; instanceName: string; tenantId: string; graphUri: string }>;
}> {
  const res: any = await client.post(`/ontologies/${ontologyId}/apply-rules-to-tdb2`, { instanceIds, ruleIds });
  return res.data;
}

/** 轮询规则写入/物化执行进度 */
export async function getApplyRulesStatus(ontologyId: string, jobId: string): Promise<RuleApplyJobStatus> {
  const res: any = await client.get(`/ontologies/${ontologyId}/apply-rules-to-tdb2/status/${jobId}`);
  return res.data;
}

/** 取消测试规则并结果写入TDB2 后台任务 */
export async function cancelApplyRules(ontologyId: string, jobId: string): Promise<any> {
  const res: any = await client.post(`/ontologies/${ontologyId}/apply-rules-to-tdb2/cancel/${jobId}`);
  return res.data;
}

/** Dry-run 任务状态：命中/新推导/已存在计数 + 命中实例/推导三元组/诊断 + 分段日志 */
export interface DryRunStatus {
  jobId: string;
  ontologyId?: string;
  graphUri?: string;
  status: 'processing' | 'completed' | 'failed';
  matched?: number;
  derived?: number;
  alreadyKnown?: number;
  rules?: number;
  matchedSubjects?: Array<{ uri?: string; name?: string }>;
  inferredTriples?: Array<{ subject: string; subjectName?: string; predicate: string; object: string }>;
  diagnosis?: string;
  /** 结构化定位诊断（对象属性断链/属性类漂移/类无实例） */
  diagnostics?: Array<{ type: string; message: string; suggestion?: string }>;
  /** 单步调试：逐规则 body 原子匹配数（matchCount=0 即断点，-1 表示 builtin/无法计数） */
  ruleDebug?: Array<{ ruleName: string; steps: Array<{ atom: string; type: string; matchCount: number; suggestion?: string }> }>;
  message?: string;
  startedAt?: number;
  finishedAt?: number;
  ruleResults?: RuleRunResult[];
  logs?: Array<{ level: string; message: string }>;
}

/** 提交 Dry-run 选中规则任务（后台执行，返回 jobId）。instanceId 可选，指定要试算的实例库（缺省=第一个实例） */
export async function dryRunSwrl(ontologyId: string, ruleIds: string[], instanceId?: string): Promise<{ jobId: string; status: string }> {
  const res: any = await client.post(`/ontologies/${ontologyId}/dry-run-swrl`, { ruleIds, instanceId });
  return res.data;
}

/** 轮询 Dry-run 执行进度（命中/新推导/已存在 + 流式日志） */
export async function getDryRunStatus(ontologyId: string, jobId: string): Promise<DryRunStatus> {
  const res: any = await client.get(`/ontologies/${ontologyId}/dry-run-swrl/status/${jobId}`);
  return res.data;
}

/** AI 分析规则 dry-run 结果（给出命中说明 + 根因 + 建议） */
export async function dryRunSummary(swrl: string, dryRun: any, providerId: string, modelId: string): Promise<{ summary: string }> {
  // 后端返回裸 Map<String,String>（非 Result 包装），client 响应拦截器已解包 response.data，故直接返回 res
  const res: any = await client.post('/rules/dry-run-summary', { swrl, dryRun, providerId, modelId });
  return res;
}

/** AI 分析测试规则并结果写入TDB2 结果（逐实例合入规则数/推断条数/日志 → 命中/不命中根因） */
export async function applySummary(
  results: Array<{ instanceName?: string; ruleCount?: number; inferred?: number; error?: string; logs?: Array<{ level: string; message: string }> }>,
  providerId: string,
  modelId: string,
): Promise<{ summary: string }> {
  // 后端返回裸 Map<String,String>（非 Result 包装），client 响应拦截器已解包 response.data，故直接返回 res
  const res: any = await client.post('/rules/apply-summary', { results, providerId, modelId });
  return res;
}

/** 从 TTL 文件提取规则到数据库 */
export async function syncSwrlRules(ontologyId: string): Promise<{ syncedCount: number; deletedCount: number }> {
  const res: any = await client.post(`/ontologies/${ontologyId}/sync-swrl-rules`);
  return res.data;
}

/** 从 TDB2 删除单条 SWRL 规则（按 swrl:Imp 完整 IRI）。removeInferred=true 时同时清除该规则推导的推断结果 */
export async function deleteSwrlRuleFromTdb2(
  ontologyId: string,
  ruleIri: string,
  removeInferred: boolean = false
): Promise<{ ruleIri: string; removedTriples: number; graphsAffected: number; removeInferred: boolean }> {
  const res: any = await client.post(`/ontologies/${ontologyId}/delete-swrl-rule`, { ruleIri, removeInferred });
  return res.data;
}

// ==================== 依赖图（后端就绪后启用） ====================

/** 获取规则依赖图 */
export async function getRuleDependencyGraph(ontologyId: string): Promise<RuleDependencyGraph> {
  const res: any = await client.get(`/rules/ontology/${ontologyId}/dependency-graph`);
  return res.data;
}

// ==================== 相似规则查找与合并 ====================

/** 查找相似规则对（结构 + LLM 语义综合评分，可选指定模型） */
export async function findSimilarRules(
  ontologyId: string,
  threshold: number = 0.6,
  model?: string
): Promise<SimilarRulePair[]> {
  const res: any = await client.get(
    `/rules/ontology/${ontologyId}/similar`,
    { params: { threshold, model } }
  );
  return res.data || [];
}

/** 合并规则 */
export async function mergeRules(data: MergeRuleRequest): Promise<BusinessRule> {
  const res: any = await client.post('/rules/merge', data);
  return res.data;
}

// ==================== 规则测试 ====================

/** 测试已保存的规则 */
export async function testRule(ruleId: string): Promise<{
  success: boolean;
  inferredTriples: { subject: string; predicate: string; object: string }[];
  inferredCount: number;
  inputTriplesUsed: number;
  executionTimeMs: number;
  error?: string;
}> {
  const res: any = await client.post(`/rules/${ruleId}/test`);
  return res.data;
}

// ==================== AI 生成 SWRL ====================

/** 使用 LLM 根据自然语言描述生成 SWRL 规则；if-else 语义会产生多条规则（swrls） */
export async function generateSwrl(
  description: string,
  vocabulary: { classes: any[]; properties?: any[]; ttlContent?: string },
  providerId?: string,
  modelId?: string,
  ontologyId?: string,
  signal?: AbortSignal
): Promise<{
  swrl: string;
  swrls?: string[];
  /** 生成即自检是否通过（结构/SWRL 安全性 + 类属性存在性 + Jena 可解析） */
  testPassed?: boolean;
  validation?: { passed?: boolean; errors?: string[]; rules?: any[] };
}> {
  const res = await fetch('/ontomind/api/v1/rules/generate-swrl', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      description, vocabulary, providerId: providerId || '', modelId: modelId || '',
      ontologyId: ontologyId || '',
    }),
    signal,
  });
  if (!res.ok) {
    let msg = `SWRL 生成失败: ${res.status}`;
    try { const err = await res.json(); if (err?.message) msg = err.message; } catch {}
    throw new Error(msg);
  }
  return res.json();
}

/** 使用 LLM 解释 SWRL 规则的含义 */
export async function explainSwrl(
  swrl: string,
  vocabulary: { classes: any[] },
  providerId?: string,
  modelId?: string,
  signal?: AbortSignal
): Promise<{ explanation: string }> {
  const res = await fetch('/ontomind/api/v1/rules/explain-swrl', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ swrl, vocabulary, providerId: providerId || '', modelId: modelId || '' }),
    signal,
  });
  if (!res.ok) {
    let msg = `SWRL 解释失败: ${res.status}`;
    try { const err = await res.json(); if (err?.message) msg = err.message; } catch {}
    throw new Error(msg);
  }
  return res.json();
}

/** 临时测试 SWRL 表达式（无需保存） */
export async function testAdHocSwrl(
  swrlRule: string,
  ontologyId: string,
  instanceId?: string
): Promise<any> {
  const res: any = await client.post('/rules/test-swrl', { swrlRule, ontologyId, instanceId });
  return res.data;
}

// ==================== SWRL 溯源 API ====================

/** 获取本体所有规则的推断统计 */
export async function getRuleInferenceStats(ontologyId: string): Promise<{
  stats: Record<string, number>;
  totalInferred: number;
}> {
  const res: any = await client.get('/provenance/rule-stats', { params: { ontologyId } });
  return res.data;
}

/** 获取某条规则的推断三元组列表 */
export async function getRuleInferredTriples(
  ontologyId: string,
  ruleName: string,
): Promise<{ triples: Array<{ subject: string; predicate: string; object: string }>; count: number }> {
  const res: any = await client.get('/provenance/rule-triples', { params: { ontologyId, ruleName } });
  return res.data;
}

/** 获取 BC（反向链）规则命中统计（chat sparql_query 触发，持久化于 prov:bc-hits） */
export async function getBcRuleHits(
  ontologyId: string,
): Promise<{ hits: Record<string, number> }> {
  const res: any = await client.get('/provenance/bc-rule-hits', { params: { ontologyId } });
  return res.data;
}

/** 获取「执行了但 0 命中」的规则名清单（FC 物化时被发送执行但 body 未匹配到数据，持久化于 prov:zero-hit） */
export async function getZeroHitRules(ontologyId: string): Promise<{ rules: string[] }> {
  const res: any = await client.get('/provenance/zero-hit-rules', { params: { ontologyId } });
  return res.data;
}

/** 批量三元组溯源 */
export async function batchTrace(
  ontologyId: string,
  triples: Array<{ subject: string; predicate: string; object: string }>,
): Promise<{ trace: Record<string, string[]> }> {
  const res: any = await client.post('/provenance/batch-trace', { ontologyId, triples });
  return res.data;
}
