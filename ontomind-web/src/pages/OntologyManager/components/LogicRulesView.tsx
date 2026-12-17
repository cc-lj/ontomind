/**
 * LogicRulesView — 逻辑规则管理
 *
 * 简化设计：自然语言描述 → AI 生成 SWRL → 预览/手动修改 → 测试 → 保存
 */
import React, { useState, useCallback, useRef, useEffect, useMemo } from 'react';
import {
  Table, Tag, Button, Space, Select, Input, Typography,
  Modal, message, Popconfirm, Empty, Tooltip, Alert,
  Card, Row, Col, Spin, Checkbox, Radio,
} from 'antd';
import { useNavigate } from 'react-router-dom';
import {
  PlusOutlined, DeleteOutlined, EditOutlined, PlayCircleOutlined,
  EyeOutlined, BulbOutlined, SaveOutlined, StopOutlined,
  SearchOutlined, ReloadOutlined, ThunderboltOutlined, SyncOutlined,
  ApartmentOutlined,
} from '@ant-design/icons';
import type { BusinessRule, SwrlVocabulary } from '@/types';
import {
  createRule, updateRule, deleteRule, deleteRules, validateSwrl, validateSwrlBatch,
  syncRulesToTtl, testAdHocSwrl, generateSwrl, explainSwrl,
  getRule, getTdb2RuleSyncStatus, applyRulesToTdb2, getApplyRulesStatus, cancelApplyRules, dryRunSwrl, getDryRunStatus, dryRunSummary as dryRunSummaryApi,
  applySummary,
} from '@/api/rule';
import type { RuleApplyJobStatus, DryRunStatus, RuleRunResult } from '@/api/rule';
import { getActiveProviders } from '@/api/model';
import { firstChatModelKey, isEmbeddingModel } from '@/utils/model';
import { getTtlContent, detectSwrlCollision, rebuildSwrlSection } from '@/api/ontology';
import { getToken } from '@/utils/auth';
import type { ModelProvider } from '@/types';
import SimilarRulesView from './SimilarRulesView';
import SwrlDependencyGraph from './SwrlDependencyGraph';

const { Title, Text, Paragraph } = Typography;

// ==================== 常量 ====================

const RULE_TYPE_TAG: Record<string, { label: string; color: string }> = {
  swrl: { label: 'SWRL', color: 'geekblue' },
  SWRL: { label: 'SWRL', color: 'geekblue' },
  condition: { label: '条件', color: 'blue' },
  CONDITION: { label: '条件', color: 'blue' },
  event: { label: '事件', color: 'orange' },
  EVENT: { label: '事件', color: 'orange' },
  temporal: { label: '时序', color: 'purple' },
  TEMPORAL: { label: '时序', color: 'purple' },
  composite: { label: '复合', color: 'cyan' },
  COMPOSITE: { label: '复合', color: 'cyan' },
};

// SWRL 规则可执行性状态徽标（对应后端 classifySwrlStatus）
const SWRL_STATUS_TAG: Record<string, { label: string; color: string }> = {
  ok: { label: '可执行', color: 'green' },
  degraded: { label: '已降级', color: 'default' },
  needs_split: { label: '待拆分', color: 'orange' },
  broken: { label: '结构损坏', color: 'red' },
};

/** 将可能含多条 SWRL 规则（每条一行）的文本按行拆分为单条规则（与后端 splitSwrlRules 对齐） */
function splitSwrlRules(text: string): string[] {
  if (!text) return [];
  const rules = text
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter((l) => l && !l.startsWith('```') && !l.startsWith('#') && /->|→|=>/.test(l));
  return rules.length ? rules : [text.trim()];
}

/** 格式化 epoch 毫秒为 HH:mm:ss（本地时区） */
function formatLogTime(ts?: number): string {
  if (!ts) return '';
  const d = new Date(ts);
  const p = (n: number) => String(n).padStart(2, '0');
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

/** 把 (level, message) 日志拆成 server / oxirs 两段（含 "OxiRS" 字样的归为 OxiRS 引擎日志）。 */
function segmentLogs(logs?: Array<{ level: string; message: string }>) {
  const server: Array<{ level: string; message: string }> = [];
  const oxirs: Array<{ level: string; message: string }> = [];
  (logs || []).forEach((l) => {
    if ((l.message || '').includes('OxiRS')) oxirs.push(l);
    else server.push(l);
  });
  return { server, oxirs };
}

/** 分段日志渲染（Server / OxiRS 两段），供 dry-run 结果与执行过程复用。 */
function SegmentedLogs({ logs, maxHeight = 220 }: { logs?: Array<{ level: string; message: string }>; maxHeight?: number }) {
  if (!logs || logs.length === 0) return null;
  const { server, oxirs } = segmentLogs(logs);
  const line = (l: { level: string; message: string }) =>
    l.level === 'error' ? '✘ ' : l.level === 'warn' ? '⚠ ' : '· ';
  const color = (l: { level: string; message: string }) =>
    l.level === 'error' ? '#f48771' : l.level === 'warn' ? '#e5c07b' : '#d4d4d4';
  return (
    <div style={{ maxHeight, overflow: 'auto', background: '#1e1e1e', color: '#d4d4d4', borderRadius: 4, padding: 8, fontSize: 11, fontFamily: 'monospace', lineHeight: 1.7, whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
      {server.length > 0 && <div style={{ color: '#569cd6', fontWeight: 600 }}>── Server 日志 ──</div>}
      {server.map((l, i) => <div key={'s' + i} style={{ color: color(l) }}>{line(l)}{l.message}</div>)}
      {oxirs.length > 0 && <div style={{ color: '#569cd6', fontWeight: 600, marginTop: 4 }}>── OxiRS 日志 ──</div>}
      {oxirs.map((l, i) => <div key={'o' + i} style={{ color: color(l) }}>{line(l)}{l.message}</div>)}
    </div>
  );
}

/** 顶部规则名列表 + 每条规则成功/失败标签（dry-run 用 matched、写入 TDB2 用 inferred 判定）。
 *  命中条数（hit）只反映「命中了多少数据」，不反映「规则是否执行成功」：
 *  - 规则执行无异常 → 标「成功」（0 命中也是成功，仅提示未命中，避免误导用户以为是执行失败）
 *  - 只有规则真正报错（error 有值）→ 标「失败」
 *  results 为空时（选择实例阶段）用 ruleNames 展示规则名并标「待执行」。 */
function RuleResultsBlock({ ruleNames, results }: { ruleNames?: string[]; results?: RuleRunResult[] }) {
  const names = (results && results.length > 0)
    ? results.map(r => r.ruleName)
    : (ruleNames || []);
  if (names.length === 0) return null;
  const byName = new Map((results || []).map(r => [r.ruleName, r]));
  return (
    <div style={{ border: '1px solid #f0f0f0', borderRadius: 6, padding: 8, marginBottom: 12 }}>
      <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 6 }}>
        测试规则（{names.length} 条）：
      </Text>
      {names.map((name, i) => {
        const r = byName.get(name);
        const hit = r ? (r.matched ?? r.inferred ?? 0) : undefined;
        const error = r?.error;
        let tag: React.ReactNode;
        if (hit === undefined) {
          tag = <Tag style={{ fontSize: 11, margin: 0 }}>待执行</Tag>;
        } else if (error) {
          tag = (
            <Tooltip title={error}>
              <Tag color="error" style={{ fontSize: 11, margin: 0 }}>失败</Tag>
            </Tooltip>
          );
        } else {
          tag = (
            <Tooltip title={hit > 0 ? `命中 ${hit} 条` : '本次未产生新推断（可能已归属其它规则，或无匹配数据）'}>
              <Tag color="success" style={{ fontSize: 11, margin: 0 }}>
                {hit > 0 ? `成功 · ${hit} 条` : '成功 · 0 条'}
              </Tag>
            </Tooltip>
          );
        }
        return (
          <div key={i} style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', padding: '2px 0' }}>
            <Text style={{ fontSize: 13 }}>{name}</Text>
            {tag}
          </div>
        );
      })}
    </div>
  );
}

/**
 * 由规则写入/物化任务快照构造日志行（幂等：每次轮询整体重建，避免去重/时序 bug）。
 * 日志内容完全来自后端任务状态：起止时间、逐实例合入/推断结果、Server/OxiRS 分段日志、最终总结。
 */
function buildApplyLogs(st: RuleApplyJobStatus): string[] {
  const logs: string[] = [];
  const started = formatLogTime(st.startedAt);
  const total = st.total || 0;
  if (started) {
    logs.push(`[${started}] 已提交规则写入任务，共 ${total} 个实例图`);
  } else {
    logs.push(`已提交规则写入任务，共 ${total} 个实例图`);
  }

  const results = st.results || [];
  for (const r of results) {
    const name = r.instanceName || r.graphUri || r.instanceId || '未知实例';
    if (r.status === 'processing') {
      logs.push(`⏳ 正在处理：${name}`);
    } else if (r.error) {
      logs.push(`✘ ${name}：失败 — ${r.error}`);
    } else {
      logs.push(`✔ ${name}：合入 ${r.ruleCount ?? 0} 条规则，SWRL 推断 ${r.inferred ?? 0} 条`);
    }
    const { server, oxirs } = segmentLogs(r.logs);
    if (server.length) {
      logs.push(`  ── Server 日志 ──`);
      server.forEach((l) => logs.push(`    ${l.level === 'error' ? '✘' : l.level === 'warn' ? '⚠' : '·'} ${l.message}`));
    }
    if (oxirs.length) {
      logs.push(`  ── OxiRS 日志 ──`);
      oxirs.forEach((l) => logs.push(`    ${l.level === 'error' ? '✘' : l.level === 'warn' ? '⚠' : '·'} ${l.message}`));
    }
  }

  if (st.status === 'processing') {
    // 进行中的实例已在 results 里以「⏳ 正在处理：X」逐行展示，这里不再重复实例名
    logs.push(`⏳ 进度：${st.done ?? 0}/${total}`);
  } else if (st.status === 'completed') {
    const finished = formatLogTime(st.finishedAt);
    const failed = results.filter(r => r.error).length;
    logs.push(`── 总结 ──`);
    logs.push(`完成：共 ${total} 个实例图，成功 ${total - failed} 个，失败 ${failed} 个，SWRL 推断 ${st.inferredTotal ?? 0} 条${finished ? `（${finished}）` : ''}`);
    logs.push(`实际写回（去重后）：${st.writtenTotal ?? 0} 条`);
  } else if (st.status === 'failed') {
    logs.push(`✘ 任务失败：${st.message || '未知错误'}`);
  } else if (st.status === 'cancelled') {
    logs.push(`── 总结 ──`);
    logs.push(`⏹ ${st.message || '任务已由用户取消'}`);
  }

  return logs;
}

/** 渲染规则涉及的类/对象属性/数据属性 Tag 列表（JSON 数组字符串）。 */
function renderInvolvedTags(json: string | undefined | null, color: string) {
  if (!json) return <Text type="secondary" style={{ fontSize: 11 }}>-</Text>;
  try {
    const arr = typeof json === 'string' ? JSON.parse(json) : json;
    if (Array.isArray(arr) && arr.length > 0) {
      return (
        <span>
          {arr.map((p: string, i: number) => (
            <Tag key={i} color={color} style={{ fontSize: 11, marginBottom: 2 }}>
              {p.split('#').pop() || p.split('/').pop() || p}
            </Tag>
          ))}
        </span>
      );
    }
    return <Text type="secondary" style={{ fontSize: 11 }}>-</Text>;
  } catch {
    return <Text type="secondary" style={{ fontSize: 11 }}>{json}</Text>;
  }
}

/** 规则测试结果单元格：无结果空着；命中/推导/推断用绿色标签展示最近一次测试结果。 */
function renderRuleTestCell(rule: BusinessRule, kind: 'dryrun' | 'apply') {
  if (kind === 'dryrun') {
    if (rule.dryRunMatched == null) return <span />;
    const matched = rule.dryRunMatched;
    const derived = rule.dryRunDerived ?? 0;
    return (
      <Tooltip title={`命中 ${matched} 条 · 新推导 ${derived} 条`}>
        <Tag color="success" style={{ fontSize: 11, margin: 0 }}>{`命中${matched}·推导${derived}`}</Tag>
      </Tooltip>
    );
  }
  if (rule.applyInferred == null) return <span />;
  return (
    <Tooltip title={`SWRL 推断 ${rule.applyInferred} 条`}>
      <Tag color="success" style={{ fontSize: 11, margin: 0 }}>{`推断${rule.applyInferred}`}</Tag>
    </Tooltip>
  );
}

// ==================== 主组件 ====================

interface LogicRulesViewProps {
  ontologyId: string;
  vocabulary: SwrlVocabulary | null;
  rules: BusinessRule[];
  onRulesChange: (rules: BusinessRule[]) => void;
}

const LogicRulesView: React.FC<LogicRulesViewProps> = ({
  ontologyId, vocabulary, rules, onRulesChange,
}) => {
  const navigate = useNavigate();
  const classes = vocabulary?.classes || [];
  const objectProperties = vocabulary?.objectProperties || [];
  const dataProperties = vocabulary?.dataProperties || [];

  // 选中规则
  const [selectedRule, setSelectedRule] = useState<BusinessRule | null>(null);
  const [isNew, setIsNew] = useState(false);

  // 新建规则表单
  const [newRuleName, setNewRuleName] = useState('');
  const [newRuleType, setNewRuleType] = useState<string>('swrl');

  // 模型选择
  const [providers, setProviders] = useState<ModelProvider[]>([]);
  const [selectedModelKey, setSelectedModelKey] = useState<string>('');

  // 分页
  const [pageSize, setPageSize] = useState(12);

  // 搜索
  const [searchText, setSearchText] = useState('');

  const allRules = rules;
  const filteredRules = useMemo(() => {
    const list = searchText
      ? allRules.filter((r) => {
          const s = searchText.toLowerCase();
          if (r.name?.toLowerCase().includes(s)) return true;
          if (r.description?.toLowerCase().includes(s)) return true;
          if (r.swrlRule?.toLowerCase().includes(s)) return true;
          if (r.type?.toLowerCase().includes(s)) return true;
          return false;
        })
      : allRules;
    // 按规则名称排序，相同名字的排在一起
    return [...list].sort((a, b) => (a.name || '').localeCompare(b.name || '', 'zh'));
  }, [allRules, searchText]);

  // 加载可用模型
  React.useEffect(() => {
    getActiveProviders().then((list) => {
      const active = (list || []).filter((p: any) => p.status?.toUpperCase?.() === 'ACTIVE' || p.status === 'active');
      setProviders(active);
      if (active.length > 0 && !selectedModelKey) {
        const key = firstChatModelKey(active);
        if (key) setSelectedModelKey(key);
      }
    }).catch(() => {});
  }, []);

  // 检测 SWRL 原子撞车（同一 BuiltinAtom 多份 swrl:builtin）：非自动重建，弹确认框由用户决定
  React.useEffect(() => {
    if (!ontologyId) return;
    let cancelled = false;
    detectSwrlCollision(ontologyId).then((r) => {
      if (cancelled || !r?.hasCollision) return;
      const n = r.atoms?.length ?? 0;
      Modal.confirm({
        title: '检测到 SWRL 原子撞车',
        content: `TTL 中存在 ${n} 个 BuiltinAtom 被重复声明（旧 SWRL 段未清干净），会导致这些规则 0 命中或产错结果。是否以数据库规则为准重建 SWRL 段？`,
        okText: '重建 SWRL 段',
        cancelText: '取消',
        onOk: async () => {
          try {
            await rebuildSwrlSection(ontologyId);
            message.success('SWRL 段已重建');
            const { getRulesByOntology } = await import('@/api/rule');
            const updated = (await getRulesByOntology(ontologyId)) || [];
            onRulesChange(updated);
          } catch (e: any) {
            message.error('重建 SWRL 段失败: ' + (e?.message || '未知错误'));
          }
        },
      });
    }).catch(() => {});
    return () => { cancelled = true; };
  }, [ontologyId]);

  // 自动补全后状态刷新：存在「待补全」规则（无表达式或无变量模式）时，轮询拉取规则，
  // 覆盖「本体自动构建 save 后触发的后端异步补全」场景（该场景无 SSE 通道可回调到前端）。
  const pendingPollAttempts = useRef(0);
  React.useEffect(() => {
    const isPending = (r: BusinessRule) => {
      const swrl = r.swrlRule || '';
      return !swrl.trim() || !swrl.includes('(?');
    };
    if (!rules.some(isPending)) {
      pendingPollAttempts.current = 0;
      return;
    }
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const MAX_ATTEMPTS = 30; // 10s × 30 ≈ 5 分钟，超时停止避免空转
    const poll = async () => {
      if (cancelled) return;
      try {
        const { getRulesByOntology } = await import('@/api/rule');
        const updated = (await getRulesByOntology(ontologyId)) || [];
        if (cancelled) return;
        // 仅当规则列表的 swrlRule 实际变化（补全推进）时才刷新，避免无谓重渲染
        const changed = updated.length !== rules.length
          || rules.some((r) => {
              const n = updated.find((u) => u.id === r.id);
              return !n || n.swrlRule !== r.swrlRule;
            });
        if (changed) {
          onRulesChange(updated);
          // 若仍有待补全规则，effect 会因 rules 变化重跑继续轮询；否则自然停止
        }
        if (++pendingPollAttempts.current >= MAX_ATTEMPTS) return;
      } catch {
        if (++pendingPollAttempts.current >= MAX_ATTEMPTS) return;
      }
      timer = setTimeout(poll, 10000);
    };
    timer = setTimeout(poll, 10000);
    return () => {
      cancelled = true;
      if (timer) clearTimeout(timer);
    };
  }, [ontologyId, rules, onRulesChange]);

  // 自然语言 → SWRL
  const [description, setDescription] = useState('');
  const [swrlText, setSwrlText] = useState('');
  const [generating, setGenerating] = useState(false);

  // 保存
  const [saving, setSaving] = useState(false);

  // 测试规则并结果写入TDB2：仅对已实例化的本体有意义（未实例化只有 TTL 模型，无需合入）
  const [tdb2Status, setTdb2Status] = useState<{
    instantiated: boolean;
    instanceCount: number;
    graphs: Array<{ instanceId: string; instanceName: string; graphUri: string; tenantId?: string }>;
  } | null>(null);
  const [applyingTdb2, setApplyingTdb2] = useState(false);
  // 取消合入任务中（用户点了「停止」到后台真正停下来之间）
  const [cancellingApply, setCancellingApply] = useState(false);
  // 新增/修改规则后的「规则写入 + SWRL 物化」执行过程（逐实例图进度）
  const [applyJob, setApplyJob] = useState<RuleApplyJobStatus | null>(null);
  const applyPollTimer = useRef<number | null>(null);
  // 轮询上限（2.5s × 720 ≈ 30 分钟）：超过后停止轮询但任务仍在后台继续
  const applyPollAttempts = useRef(0);
  const APPLY_POLL_MAX = 720;
  // 实例选择弹窗：默认不选实例，由用户自行勾选（全选/清空快捷链接辅助）
  const [applyModalOpen, setApplyModalOpen] = useState(false);
  const [selectedInstanceIds, setSelectedInstanceIds] = useState<string[]>([]);
  // 勾选的规则子集（勾选规则执行：1 条=单条执行，多条=批量执行）
  const [selectedRuleIds, setSelectedRuleIds] = useState<string[]>([]);
  // 勾选规则的名称列表（供弹窗顶部展示，结果返回前显示「待执行」）
  const selectedRuleNames = (rules || []).filter(r => selectedRuleIds.includes(r.id)).map(r => r.name || '未命名规则');
  // 执行日志（融合在同一个弹窗内，选择实例后在其下方逐行打印）
  const [applyLogs, setApplyLogs] = useState<string[]>([]);
  const applyLogEndRef = useRef<HTMLDivElement>(null);
  // 写库弹窗 AI 分析
  const [applySummaryModelKey, setApplySummaryModelKey] = useState('');
  const [applySummaryText, setApplySummaryText] = useState('');
  const [applySummarizing, setApplySummarizing] = useState(false);

  const refreshTdb2Status = useCallback(async () => {
    try {
      const status = await getTdb2RuleSyncStatus(ontologyId);
      setTdb2Status(status || null);
      return status;
    } catch {
      setTdb2Status(null);
      return null;
    }
  }, [ontologyId]);

  // 静默刷新规则列表（测试完成后回填最近一次测试结果，不弹提示、不置 loading）
  const refreshRuleList = useCallback(async () => {
    try {
      const { getRulesByOntology } = await import('@/api/rule');
      const updated = await getRulesByOntology(ontologyId);
      onRulesChange(updated || []);
    } catch { /* 刷新失败不阻塞测试完成提示 */ }
  }, [ontologyId, onRulesChange]);

  useEffect(() => {
    refreshTdb2Status();
  }, [refreshTdb2Status]);

  // 组件销毁时停止轮询，避免后台 setState
  useEffect(() => () => {
    if (applyPollTimer.current) window.clearTimeout(applyPollTimer.current);
    if (dryRunPollTimer.current) window.clearTimeout(dryRunPollTimer.current);
  }, []);

  // 日志弹窗自动滚动到底部
  useEffect(() => {
    applyLogEndRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  }, [applyLogs]);

  const pollApplyJob = useCallback((jobId: string) => {
    if (applyPollTimer.current) window.clearTimeout(applyPollTimer.current);
    applyPollAttempts.current = 0;
    const tick = async () => {
      try {
        const st = await getApplyRulesStatus(ontologyId, jobId);
        setApplyJob(st);
        setApplyLogs(buildApplyLogs(st));
        if (st.status === 'completed') {
          setApplyingTdb2(false);
          // 后端已持久化最近一次「测试并写入TDB2」结果，立即刷新列表回填新列
          void refreshRuleList();
          const failed = (st.results || []).filter(r => r.error);
          if (failed.length) {
            message.warning(
              `规则已合入，但 ${failed.length} 个实例图失败：${failed[0].instanceName || failed[0].graphUri}`
            );
          } else {
            message.success(`规则已合入 ${st.total} 个实例图，SWRL 推断 ${st.inferredTotal ?? 0} 条`);
          }
          // 通知规则浏览/溯源页刷新：规则执行后 provenance（FC/BC 命中、推断三元组）已变化
          window.dispatchEvent(new CustomEvent('swrl-rules-changed'));
          return;
        }
        if (st.status === 'failed') {
          setApplyingTdb2(false);
          message.error(st.message || '规则写入失败');
          return;
        }
        if (st.status === 'cancelled') {
          setApplyingTdb2(false);
          message.info(st.message || '任务已取消');
          return;
        }
      } catch {
        // 任务过期 / 服务重启：停止轮询，别让按钮一直转
        setApplyingTdb2(false);
        return;
      }
      if (++applyPollAttempts.current >= APPLY_POLL_MAX) {
        // 大库物化可能超过 30 分钟：停止前端轮询，但后台任务仍在继续，
        // 用户可稍后通过 SPARQL 查看推断结果，或再次点击按钮重新挂到任务上。
        setApplyingTdb2(false);
        message.info('规则物化仍在后台执行，可稍后查看推断结果或再次点击「测试规则并结果写入TDB2」查看进度');
        return;
      }
      applyPollTimer.current = window.setTimeout(tick, 2500);
    };
    applyPollTimer.current = window.setTimeout(tick, 1200);
  }, [ontologyId, refreshRuleList]);

  /** 规则集变化后提示用户：已实例化时必须点「测试规则并结果写入TDB2」才会作用到已有实例数据。 */
  const hintApplyToTdb2 = useCallback(async (action: string) => {
    const status = await getTdb2RuleSyncStatus(ontologyId).catch(() => null);
    setTdb2Status(status || null);
    if (status?.instantiated && status.instanceCount > 0) {
      message.info({
        key: 'rule-apply-hint',
        content: `${action}。该本体已实例化（${status.instanceCount} 个实例图），需勾选规则后点「测试规则并结果写入TDB2」才会作用到已有实例数据。`,
        duration: 6,
      });
    }
  }, [ontologyId]);

  /** 把勾选的规则写入已实例化的命名图，并在后台按新规则重跑 SWRL 物化。 */
  const runApplyRules = useCallback(async (instanceIds?: string[], ruleIds?: string[]) => {
    setApplyingTdb2(true);
    setApplyJob(null);
    setApplySummaryText('');
    try {
      const res = await applyRulesToTdb2(ontologyId, instanceIds, ruleIds);
      const jobId = res?.jobId;
      if (!jobId) {
        setApplyingTdb2(false);
        message.success(`已提交合入（${res?.instanceCount ?? 0} 个实例图）`);
        return;
      }
      setApplyJob({
        ...res,
        status: 'processing',
        total: res.instanceCount ?? res.total ?? 0,
        done: res.done ?? 0,
      });
      // 打开执行日志弹窗，展示逐实例的合入/推断日志
      setApplyLogs(buildApplyLogs({
        ...res,
        status: 'processing',
        total: res.instanceCount ?? res.total ?? 0,
        done: res.done ?? 0,
        startedAt: res.startedAt ?? Date.now(),
        results: res.results ?? [],
      }));
      pollApplyJob(jobId);
    } catch (e: any) {
      setApplyingTdb2(false);
      message.error(e?.message || '写入 TDB2 失败');
    }
  }, [ontologyId, pollApplyJob]);

  // 停止「测试规则并结果写入TDB2」后台任务
  const handleCancelApply = useCallback(async () => {
    if (!applyJob?.jobId) return;
    setCancellingApply(true);
    try {
      await cancelApplyRules(ontologyId, applyJob.jobId);
    } catch (e: any) {
      message.error(e?.message || '取消失败');
    } finally {
      setCancellingApply(false);
    }
  }, [ontologyId, applyJob]);

  // 打开实例选择弹窗：默认不选实例，由用户自行勾选，执行对象 = 勾选的规则子集
  const handleOpenApplyModal = () => {
    setSelectedInstanceIds([]);
    setApplyModalOpen(true);
  };

  // 确认合入：按选中的实例 + 勾选的规则集执行（保持弹窗打开，日志在下方展示）
  const handleConfirmApply = () => {
    void runApplyRules(
      selectedInstanceIds.length ? selectedInstanceIds : undefined,
      selectedRuleIds,
    );
  };

  // 拆分多规则（needs_split 行一键拆分）
  const [splittingId, setSplittingId] = useState<string | null>(null);

  // 相似规则查找视图
  const [showSimilarView, setShowSimilarView] = useState(false);

  // SWRL 执行依赖 DAG 图弹窗
  const [depGraphOpen, setDepGraphOpen] = useState(false);

  // 手工刷新规则状态
  const [refreshing, setRefreshing] = useState(false);
  // 批量删除中
  const [batchDeleting, setBatchDeleting] = useState(false);
  const [rebuildingSwrl, setRebuildingSwrl] = useState(false);
  const [dryRunningSwrl, setDryRunningSwrl] = useState(false);
  // dry-run 后台任务状态（含流式日志）；dryRunResult 存最终结果
  const [dryRunJob, setDryRunJob] = useState<DryRunStatus | null>(null);
  const dryRunPollTimer = useRef<number | null>(null);
  const dryRunCancelled = useRef(false);
  const [dryRunResult, setDryRunResult] = useState<any>(null);
  const [dryRunModalOpen, setDryRunModalOpen] = useState(false);
  const [dryRunSummary, setDryRunSummary] = useState('');
  const [dryRunSummarizing, setDryRunSummarizing] = useState(false);
  const [dryRunModelKey, setDryRunModelKey] = useState('');
  const [selectedDryRunInstanceId, setSelectedDryRunInstanceId] = useState<string>('');

  // SWRL 补全
  const [showFillSwrlModal, setShowFillSwrlModal] = useState(false);
  const [fillSwrlKey, setFillSwrlKey] = useState('');
  const [fillingSwrl, setFillingSwrl] = useState(false);
  const [fillProgressLogs, setFillProgressLogs] = useState<string[]>([]);
  const progressLogsEndRef = useRef<HTMLDivElement>(null);

  // SWRL 解释
  const [explanation, setExplanation] = useState('');
  const [explaining, setExplaining] = useState(false);

  // 修复「结构损坏」规则：AI 按描述重新生成合法 SWRL，预览后覆盖
  const [repairModalOpen, setRepairModalOpen] = useState(false);
  const [repairingRule, setRepairingRule] = useState<BusinessRule | null>(null);
  const [repairModelKey, setRepairModelKey] = useState('');
  const [repairSwrl, setRepairSwrl] = useState('');
  const [repairValidation, setRepairValidation] = useState<any>(null);
  const [repairGenerating, setRepairGenerating] = useState(false);
  const [repairSaving, setRepairSaving] = useState(false);

  // AbortController 用于取消进行中的生成/解释请求
  const abortRef = useRef<AbortController | null>(null);

  // 组件卸载时取消进行中的请求
  useEffect(() => {
    return () => {
      abortRef.current?.abort();
    };
  }, []);

  const handleExplain = async () => {
    if (!swrlText.trim()) { message.warning('请先生成或输入 SWRL'); return; }
    // 取消上一次未完成的请求
    abortRef.current?.abort();
    const controller = new AbortController();
    abortRef.current = controller;
    setExplaining(true);
    setExplanation('');
    try {
      // 解释时包含中文 label 和 TTL 上下文
      let ttlContent = '';
      try { ttlContent = await getTtlContent(ontologyId); } catch {}
      const vocab = {
        classes: classes.map((c) => ({
          name: c.shortName, label: c.label, description: (c as any).description,
          objectProperties: objectProperties.filter((p) => p.domain && (p.domain.includes(c.shortName) || p.domain === c.iri))
            .map((p) => ({ name: p.shortName, label: p.label, range: p.range?.split('#')?.pop() || p.range?.split('/')?.pop() })),
          dataProperties: dataProperties.filter((p) => p.domain && (p.domain.includes(c.shortName) || p.domain === c.iri))
            .map((p) => ({ name: p.shortName, label: p.label, datatype: p.datatype?.split('#')?.pop() || p.datatype })),
        })),
        ttlContent,
      };
      const [providerId, modelId] = selectedModelKey ? selectedModelKey.split('::') : ['', ''];
      const result = await explainSwrl(swrlText.trim(), vocab, providerId, modelId, controller.signal);
      setExplanation(result.explanation || '');
    } catch (e: any) {
      if (e?.name === 'AbortError') return; // 用户取消，不提示错误
      message.error(e?.message || '解释失败');
    } finally {
      setExplaining(false);
      abortRef.current = null;
    }
  };

  // 左侧面板宽度（可拖拽调整）
  const [leftPanelWidth, setLeftPanelWidth] = useState(380);
  const [dragging, setDragging] = useState(false);
  const startXRef = useRef(0);
  const startWidthRef = useRef(380);

  const handleMouseDown = useCallback((e: React.MouseEvent) => {
    e.preventDefault();
    setDragging(true);
    startXRef.current = e.clientX;
    startWidthRef.current = leftPanelWidth;
  }, [leftPanelWidth]);

  useEffect(() => {
    if (!dragging) return;
    const handleMouseMove = (e: MouseEvent) => {
      const delta = e.clientX - startXRef.current;
      const newWidth = Math.max(280, Math.min(600, startWidthRef.current + delta));
      setLeftPanelWidth(newWidth);
    };
    const handleMouseUp = () => {
      setDragging(false);
    };
    window.addEventListener('mousemove', handleMouseMove);
    window.addEventListener('mouseup', handleMouseUp);
    return () => {
      window.removeEventListener('mousemove', handleMouseMove);
      window.removeEventListener('mouseup', handleMouseUp);
    };
  }, [dragging]);

  // 测试
  const [testing, setTesting] = useState(false);
  const [testResult, setTestResult] = useState<any>(null);
  const [testModalOpen, setTestModalOpen] = useState(false);

  // ---- 手工刷新规则状态 ----
  const handleRefreshRules = useCallback(async () => {
    if (refreshing) return;
    setRefreshing(true);
    try {
      const { getRulesByOntology } = await import('@/api/rule');
      const updated = await getRulesByOntology(ontologyId);
      onRulesChange(updated || []);
      message.success('规则状态已刷新');
    } catch (e: any) {
      message.error(e?.message || '刷新失败');
    } finally {
      setRefreshing(false);
    }
  }, [refreshing, ontologyId, onRulesChange]);

  // 手工重建 SWRL 段（以 DB 规则为权威源，清除撞车旧原子）
  const handleRebuildSwrl = useCallback(() => {
    Modal.confirm({
      title: '重建 SWRL 段',
      content: '将以数据库中的规则文本为权威源重新生成 TTL 的 SWRL 段，清除撞车的旧原子（可修复规则 0 命中/产错的问题）。是否继续？',
      okText: '重建',
      cancelText: '取消',
      onOk: async () => {
        setRebuildingSwrl(true);
        try {
          const res = await rebuildSwrlSection(ontologyId);
          if (res?.rebuilt) {
            message.success(`SWRL 段已重建，剩余撞车 ${res.remainingCollision ?? 0} 个`);
          } else {
            message.info(res?.message || '无 SWRL 规则可重建');
          }
          const { getRulesByOntology } = await import('@/api/rule');
          const updated = (await getRulesByOntology(ontologyId)) || [];
          onRulesChange(updated);
        } catch (e: any) {
          message.error('重建失败: ' + (e?.message || '未知错误'));
        } finally {
          setRebuildingSwrl(false);
        }
      },
    });
  }, [ontologyId, onRulesChange]);

  // Dry-run 轮询：拉取后台任务状态，流式刷新日志，终态回填结果
  const pollDryRun = useCallback((jobId: string) => {
    if (dryRunPollTimer.current) window.clearTimeout(dryRunPollTimer.current);
    const tick = async () => {
      if (dryRunCancelled.current) { setDryRunningSwrl(false); return; }
      try {
        const st = await getDryRunStatus(ontologyId, jobId);
        setDryRunJob(st);
        if (st.status === 'completed') {
          setDryRunningSwrl(false);
          setDryRunResult(st);
          // 后端已持久化最近一次「仅测试规则」结果，立即刷新列表回填新列
          void refreshRuleList();
          return;
        }
        if (st.status === 'failed') {
          setDryRunningSwrl(false);
          message.error(st.message || 'dry-run 失败');
          return;
        }
      } catch {
        setDryRunningSwrl(false);
        return;
      }
      dryRunPollTimer.current = window.setTimeout(tick, 500);
    };
    dryRunPollTimer.current = window.setTimeout(tick, 500);
  }, [ontologyId, refreshRuleList]);

  // Dry-run：打开同一个弹窗（先选实例库，确认后在其下方展示结果/日志）
  const handleDryRunSwrl = useCallback(() => {
    if (!selectedRuleIds.length) { message.warning('请先勾选要 dry-run 的规则'); return; }
    const graphs = tdb2Status?.graphs || [];
    if (!graphs.length) { message.warning('该本体尚未实例化，没有可试算的实例库'); return; }
    // 默认选中第一个实例库，用户可切换
    setSelectedDryRunInstanceId(graphs[0].instanceId || '');
    setDryRunResult(null);
    setDryRunSummary('');
    setDryRunJob(null);
    setDryRunModalOpen(true);
  }, [selectedRuleIds, tdb2Status?.graphs]);

  // 确认 dry-run：按选中的实例库执行（弹窗保持打开，结果在下方展示）
  const handleConfirmDryRun = useCallback(async () => {
    setDryRunningSwrl(true);
    setDryRunResult(null);
    setDryRunSummary('');
    dryRunCancelled.current = false;
    setDryRunJob({ status: 'processing', jobId: '', logs: [] } as DryRunStatus);
    try {
      const res = await dryRunSwrl(ontologyId, selectedRuleIds, selectedDryRunInstanceId || undefined);
      if (!res?.jobId) {
        setDryRunningSwrl(false);
        message.error('提交 dry-run 失败');
        return;
      }
      pollDryRun(res.jobId);
    } catch (e: any) {
      setDryRunningSwrl(false);
      message.error('dry-run 失败: ' + (e?.message || '未知错误'));
    }
  }, [ontologyId, selectedRuleIds, selectedDryRunInstanceId, pollDryRun]);

  // 停止 dry-run（仅测试规则执行中）：停止轮询，后台只读任务继续但结果不再展示
  const handleCancelDryRun = useCallback((silent = false) => {
    dryRunCancelled.current = true;
    if (dryRunPollTimer.current) window.clearTimeout(dryRunPollTimer.current);
    setDryRunningSwrl(false);
    setDryRunJob(null);
    if (!silent) {
      setDryRunModalOpen(false);
      message.info('已停止 dry-run 测试');
    }
  }, []);

  // AI 分析 dry-run 结果（给出命中说明 + 根因 + 建议）
  const handleDryRunSummary = useCallback(async () => {
    if (!dryRunModelKey) { message.warning('请先选择 AI 模型'); return; }
    const [pid, mid] = dryRunModelKey.split('::');
    const selectedSwrl = rules
      .filter(r => selectedRuleIds.includes(r.id))
      .map(r => r.swrlRule).filter(Boolean).join('\n');
    setDryRunSummarizing(true);
    try {
      const res = await dryRunSummaryApi(selectedSwrl, dryRunResult, pid, mid);
      setDryRunSummary(res?.summary || '');
    } catch (e: any) {
      message.error('AI 分析失败: ' + (e?.message || '未知错误'));
    } finally {
      setDryRunSummarizing(false);
    }
  }, [dryRunModelKey, dryRunResult, selectedRuleIds, rules]);

  // AI 分析测试规则并结果写入TDB2 结果（逐实例命中/不命中根因）
  const handleApplySummary = useCallback(async () => {
    if (!applySummaryModelKey) { message.warning('请先选择 AI 模型'); return; }
    const results = applyJob?.results || [];
    if (!results.length) { message.warning('暂无合入结果可分析'); return; }
    const [pid, mid] = applySummaryModelKey.split('::');
    setApplySummarizing(true);
    setApplySummaryText('');
    try {
      const res = await applySummary(results, pid, mid);
      setApplySummaryText(res?.summary || '');
    } catch (e: any) {
      message.error('AI 分析失败: ' + (e?.message || '未知错误'));
    } finally {
      setApplySummarizing(false);
    }
  }, [applySummaryModelKey, applyJob]);

  // ---- 选择规则 ----
  const handleSelectRule = useCallback(async (rule: BusinessRule | null, createNew: boolean) => {
    if (createNew) {
      setIsNew(true);
      setSelectedRule(null);
      setNewRuleName('');
      setNewRuleType('swrl');
      setDescription('');
      setSwrlText('');
      setExplanation('');
      return;
    }
    setIsNew(false);
    // 列表接口返回的是摘要数据，不含 swrlRule 等大字段，需要调用详情接口获取完整数据
    if (rule?.id) {
      try {
        const fullRule = await getRule(rule.id);
        setSelectedRule(fullRule);
        setNewRuleName(fullRule?.name || '');
        setSwrlText(fullRule?.swrlRule || '');
        setDescription(fullRule?.description || '');
      } catch {
        // 详情加载失败时降级使用列表数据
        setSelectedRule(rule);
        setNewRuleName(rule?.name || '');
        setSwrlText(rule?.swrlRule || '');
        setDescription(rule?.description || '');
      }
    } else {
      setSelectedRule(rule);
      setNewRuleName(rule?.name || '');
      setSwrlText(rule?.swrlRule || '');
      setDescription(rule?.description || '');
    }
    setExplanation('');
  }, []);

  // 依赖图点击节点 → 关闭弹窗并选中该规则（跳转到右侧规则编辑器）
  const handleGraphSelectRule = useCallback((node: { id: string }) => {
    const rule = rules.find((r) => r.id === node.id);
    setDepGraphOpen(false);
    if (rule) void handleSelectRule(rule, false);
  }, [rules, handleSelectRule]);

  // ---- AI 生成 SWRL ----
  // 构建 SWRL 生成/修复用的结构化词汇表：每个类含其对象/数据属性，只传英文 IRI 名称，另附 TTL 参考上下文
  const buildGenerateVocab = useCallback(async () => {
    const vocabClasses = classes.map((c) => {
      const className = c.shortName;
      const objProps = objectProperties
        .filter((p) => p.domain && (p.domain.includes(className) || p.domain === c.iri))
        .map((p) => ({ name: p.shortName, range: p.range?.split('#')?.pop() || p.range?.split('/')?.pop(), description: (p as any).description }));
      const dataProps = dataProperties
        .filter((p) => p.domain && (p.domain.includes(className) || p.domain === c.iri))
        .map((p) => ({ name: p.shortName, datatype: p.datatype?.split('#')?.pop() || p.datatype, description: (p as any).description, isMultiValued: (p as any).isMultiValued }));
      return { name: className, description: (c as any).description, objectProperties: objProps, dataProperties: dataProps };
    });
    let ttlContent = '';
    try { ttlContent = await getTtlContent(ontologyId); } catch {}
    return { classes: vocabClasses, ttlContent };
  }, [classes, objectProperties, dataProperties, ontologyId]);

  const handleGenerate = async () => {
    if (!description.trim()) {
      message.warning('请先输入业务规则的文字描述');
      return;
    }
    // 取消上一次未完成的请求
    abortRef.current?.abort();
    const controller = new AbortController();
    abortRef.current = controller;
    setGenerating(true);
    try {
      const vocab = await buildGenerateVocab();
      const [providerId, modelId] = selectedModelKey ? selectedModelKey.split('::') : ['', ''];
      const result = await generateSwrl(description.trim(), vocab, providerId, modelId, ontologyId, controller.signal);
      setSwrlText(result.swrl || '');
      if (result.testPassed === false) {
        // 生成即自检未通过（引用了本体中不存在的类/属性、或无法展开成可执行规则），
        // 直接入库会静默 0 推断，这里必须明确提示用户修正后再保存
        const errs = result.validation?.errors || [];
        message.error('SWRL 已生成但未通过自检：' + (errs.slice(0, 3).join('；') || '请检查规则内容'));
      } else {
        message.success('SWRL 已生成并通过自检，请检查内容后保存');
      }
    } catch (e: any) {
      if (e?.name === 'AbortError') return; // 用户取消，不提示错误
      message.error(e?.message || 'AI 生成失败，请检查模型配置');
    } finally {
      setGenerating(false);
      abortRef.current = null;
    }
  };

  // ---- 保存 ----
  const handleSave = async () => {
    const finalSwrl = swrlText.trim();
    if (!finalSwrl) {
      message.warning('请先生成或输入 SWRL 表达式');
      return;
    }

    // ★ 支持 if-else（否则）语义被拆成多条规则：按行拆分为单条，逐条校验/入库。
    //   一条 BusinessRule 只能承载一个 body -> head。
    const rules = splitSwrlRules(swrlText);
    if (!rules.length) {
      message.warning('请先生成或输入 SWRL 表达式');
      return;
    }
    const isUpdate = !isNew && !!selectedRule;
    // 仅当 SWRL 内容实际变化时才提示「尚未作用到实例数据」，避免只改描述也反复提示；
    // 更新时生成/输入多条（if-else 拆分）也会新增规则，同样视为内容变化。
    const swrlChanged = isUpdate
      ? (selectedRule?.swrlRule || '').trim() !== rules[0].trim() || rules.length > 1
      : true;

    // 校验：多条规则走批量校验（逐条语法 + 跨规则语义冲突检测），单条走原校验
    try {
      if (rules.length > 1) {
        const vr = await validateSwrlBatch(rules, ontologyId);
        if (vr.errors?.length) {
          message.error(vr.errors.map((e: any) => e.ruleIndex ? `规则#${e.ruleIndex}: ${e.message}` : e.message).join('; '));
          return;
        }
        if (vr.conflicts?.length) {
          message.error(vr.conflicts.join('; '));
          return;
        }
        if (vr.warnings?.length) {
          message.warning(vr.warnings.map((w: any) => w.ruleIndex ? `规则#${w.ruleIndex}: ${w.message}` : w.message).join('; '));
        }
      } else {
        const vr = await validateSwrl(rules[0], ontologyId);
        if (!vr.valid) {
          message.error(vr.errors.map((e: any) => e.message).join('; '));
          return;
        }
        if (vr.warnings.length > 0) {
          message.warning(vr.warnings.map((w: any) => w.message).join('; '));
        }
      }
    } catch {}

    setSaving(true);
    try {
      const baseName = isUpdate
        ? (selectedRule?.name || newRuleName || '未命名规则')
        : (newRuleName || '未命名规则');
      const ruleDescription = description.trim() || (selectedRule?.description || '');

      // 保存后要刷新右侧详情面板，先记录本次保存（新建/更新）对应规则 id
      let savedRuleId: string | null = null;

      if (isUpdate) {
        // 更新：首条规则写回当前选中规则；若生成/输入了多条（if-else 拆分），
        // 其余条作为新规则逐条入库（名称加序号后缀），与「新建」路径保持一致，不再拒绝保存。
        const firstPayload = {
          ontologyId,
          name: baseName,
          description: ruleDescription,
          type: (selectedRule?.type || 'swrl') as any,
          conditionJson: selectedRule?.conditionJson || '{}',
          actionJson: selectedRule?.actionJson || '{}',
          swrlRule: rules[0],
          source: '人工',
          confidence: 1.0,
        };
        await updateRule(selectedRule!.id, firstPayload as any);
        savedRuleId = selectedRule!.id;
        for (let i = 1; i < rules.length; i++) {
          const extraPayload = {
            ontologyId,
            name: `${baseName} (${i + 1})`,
            description: ruleDescription,
            type: (selectedRule?.type || 'swrl') as any,
            conditionJson: selectedRule?.conditionJson || '{}',
            actionJson: selectedRule?.actionJson || '{}',
            swrlRule: rules[i],
            source: '人工',
            confidence: 1.0,
          };
          await createRule(extraPayload as any);
        }
        await syncRulesToTtl(ontologyId);
        message.success(rules.length > 1
          ? `规则已更新，并新增 ${rules.length - 1} 条规则`
          : '规则更新成功');
      } else {
        // 新建：多条规则逐条入库（名称加序号后缀避免重名）
        let created: any = null;
        for (let i = 0; i < rules.length; i++) {
          const payload = {
            ontologyId,
            name: rules.length > 1 && i > 0 ? `${baseName} (${i + 1})` : baseName,
            description: ruleDescription,
            type: (newRuleType || 'swrl') as any,
            conditionJson: selectedRule?.conditionJson || '{}',
            actionJson: selectedRule?.actionJson || '{}',
            swrlRule: rules[i],
            source: '人工',
            confidence: 1.0,
          };
          created = await createRule(payload as any);
        }
        await syncRulesToTtl(ontologyId);
        message.success(rules.length > 1 ? `已创建 ${rules.length} 条规则` : '规则创建成功');
        if (rules.length === 1) {
          setSelectedRule(created);
          savedRuleId = created?.id ?? null;
        }
        setIsNew(false);
      }

      const { getRulesByOntology } = await import('@/api/rule');
      const updated = await getRulesByOntology(ontologyId);
      onRulesChange(updated || []);

      // ★ 同步刷新右侧详情面板：重新拉取该规则详情（含按最新 swrlRule 推导的 involvedObjectProperties），
      //   让底部「涉及的类/对象属性/数据属性」与保存后的表达式保持一致。
      if (savedRuleId) {
        try {
          const fresh = await getRule(savedRuleId);
          setSelectedRule(fresh);
          setSwrlText(fresh?.swrlRule || '');
          setDescription(fresh?.description || '');
          setNewRuleName(fresh?.name || '');
        } catch { /* 详情刷新失败不阻塞保存完成提示 */ }
      }

      // ★ 保存只写 TTL 文件；是否写入 TDB2 由用户勾选规则后点「测试规则并结果写入TDB2」决定。
      //   已实例化时按钮才可见；大库 SWRL 物化很耗资源，不做保存即自动执行。
      //   这里只刷新实例化状态，并提示用户「新规则尚未作用到实例数据」。
      if (swrlChanged) {
        await hintApplyToTdb2('规则已保存，尚未作用到实例数据');
      } else {
        await refreshTdb2Status();
      }
    } catch (e: any) {
      // axios 拦截器已显示后端错误消息，此处只处理非 HTTP 异常
      if (!e?.response) {
        message.error(e?.message || '保存失败');
      }
    } finally {
      setSaving(false);
    }
  };

  // ---- 删除 ----
  const handleDelete = async (id: string) => {
    let alreadyGone = false;
    try {
      await deleteRule(id);
    } catch (e: any) {
      // 如果后端返回 404（规则可能已被其他操作删除），静默处理并刷新列表
      const status = e?.response?.status;
      const is404 = status === 404 || e?.message?.includes('未找到');
      if (!is404) {
        message.error(e?.message || '删除失败');
        return; // 真正的失败：保留勾选与编辑态，便于重试
      }
      alreadyGone = true;
      message.info('该规则已不存在，将刷新列表');
    }
    try {
      await syncRulesToTtl(ontologyId);
      if (!alreadyGone) message.success('规则已删除');
    } catch { /* axios 拦截器已提示；规则已删，继续刷新列表 */ }
    setSelectedRuleIds(prev => prev.filter(k => k !== id));
    if (selectedRule?.id === id) {
      setSelectedRule(null); setIsNew(false); setSwrlText(''); setDescription(''); setExplanation('');
    }
    try {
      const { getRulesByOntology } = await import('@/api/rule');
      onRulesChange((await getRulesByOntology(ontologyId)) || []);
    } catch { /* 刷新失败不阻塞删除结果提示 */ }
    // 已实例化：删除只同步了 TTL/本体图，实例图里的旧规则需要「测试规则并结果写入TDB2」才会清掉
    void hintApplyToTdb2('规则已删除，实例图中的旧规则尚未移除');
  };

  // ---- 批量删除（勾选多条规则一次删除，仅同步一次 TTL） ----
  const handleBatchDelete = async () => {
    const ids = [...selectedRuleIds];
    if (!ids.length || batchDeleting) return;
    setBatchDeleting(true);
    let deleted = 0;
    let succeeded = false;
    try {
      const res = await deleteRules(ids);
      succeeded = true;
      deleted = res?.deleted ?? ids.length;
      await syncRulesToTtl(ontologyId);
      const missing = res?.notFound?.length || 0;
      const failed = res?.failed?.length || 0;
      if (failed > 0) {
        message.error(`已删除 ${deleted} 条规则，${failed} 条删除失败`);
      } else if (missing > 0) {
        message.warning(`已删除 ${deleted} 条规则，${missing} 条已不存在`);
      } else {
        message.success(`已删除 ${deleted} 条规则`);
      }
    } catch (e: any) {
      if (!e?.response) message.error(e?.message || '批量删除失败');
    } finally {
      setBatchDeleting(false);
    }
    // 请求失败时保留勾选，便于用户重试
    if (!succeeded) return;
    if (selectedRule && ids.includes(selectedRule.id)) {
      setSelectedRule(null); setIsNew(false); setSwrlText(''); setDescription(''); setExplanation('');
    }
    setSelectedRuleIds([]);
    try {
      const { getRulesByOntology } = await import('@/api/rule');
      onRulesChange((await getRulesByOntology(ontologyId)) || []);
    } catch { /* 刷新失败不阻塞删除结果提示 */ }
    if (deleted > 0) {
      // 已实例化：删除只同步了 TTL/本体图，实例图里的旧规则需要「测试规则并结果写入TDB2」才会清掉
      void hintApplyToTdb2('规则已删除，实例图中的旧规则尚未移除');
    }
  };

  // ---- 拆分多规则（needs_split 行） ----
  const handleSplitRule = async (r: BusinessRule) => {
    const parts = splitSwrlRules(r.swrlRule || '');
    if (parts.length <= 1) { message.warning('该规则无需拆分'); return; }
    setSplittingId(r.id);
    const createdIds: string[] = [];
    try {
      const baseName = r.name || '未命名规则';
      for (let i = 0; i < parts.length; i++) {
        const created = await createRule({
          ontologyId,
          name: i > 0 ? `${baseName} (${i + 1})` : baseName,
          description: r.description,
          type: 'swrl',
          conditionJson: r.conditionJson || '{}',
          actionJson: r.actionJson || '{}',
          swrlRule: parts[i],
          source: r.source || '人工',
          confidence: r.confidence ?? 1.0,
        } as any);
        createdIds.push(created.id);
      }
      // 全部创建成功后才删原行，避免「半拆」留下残缺状态
      await deleteRule(r.id);
      await syncRulesToTtl(ontologyId);
      message.success(`已拆分为 ${parts.length} 条规则`);
      const { getRulesByOntology } = await import('@/api/rule');
      onRulesChange((await getRulesByOntology(ontologyId)) || []);
      void hintApplyToTdb2('规则已拆分，实例图仍在使用拆分前的规则');
    } catch (e: any) {
      // 失败回滚已创建的新行，保留原行（可重试）
      for (const id of createdIds) {
        try { await deleteRule(id); } catch {}
      }
      if (!e?.response) message.error(e?.message || '拆分失败');
    } finally {
      setSplittingId(null);
    }
  };

  // ---- 修复「结构损坏」规则（AI 按描述重新生成合法 SWRL，预览后覆盖） ----
  const handleGenerateRepair = useCallback(async (rule?: BusinessRule, modelKey?: string) => {
    const target = rule || repairingRule;
    if (!target) return;
    const desc = (target.description || '').trim();
    if (!desc) {
      message.warning('该规则没有描述，无法自动生成修复，请先在编辑器里补写描述或手动修改表达式');
      return;
    }
    const key = modelKey ?? repairModelKey ?? selectedModelKey ?? '';
    setRepairGenerating(true);
    setRepairValidation(null);
    try {
      const vocab = await buildGenerateVocab();
      const [providerId, modelId] = key ? key.split('::') : ['', ''];
      const result = await generateSwrl(desc, vocab, providerId, modelId, ontologyId);
      setRepairSwrl(result.swrl || '');
      setRepairValidation(result.validation);
      if (result.testPassed === false) {
        const errs = result.validation?.errors || [];
        message.error('已生成但未通过自检：' + (errs.slice(0, 3).join('；') || '请检查生成结果'));
      } else {
        message.success('已生成修复后的 SWRL，请预览后应用');
      }
    } catch (e: any) {
      message.error(e?.message || '生成修复失败，请检查模型配置');
    } finally {
      setRepairGenerating(false);
    }
  }, [repairingRule, repairModelKey, selectedModelKey, ontologyId, buildGenerateVocab]);

  const handleOpenRepair = useCallback((r: BusinessRule) => {
    const initialModel = selectedModelKey || '';
    setRepairingRule(r);
    setRepairSwrl('');
    setRepairValidation(null);
    setRepairModelKey(initialModel);
    setRepairModalOpen(true);
    // 有描述时打开即自动生成一次，省一步
    if ((r.description || '').trim()) {
      void handleGenerateRepair(r, initialModel);
    }
  }, [selectedModelKey, handleGenerateRepair]);

  const handleApplyRepair = useCallback(async () => {
    if (!repairingRule) return;
    const finalSwrl = repairSwrl.trim();
    if (!finalSwrl) { message.warning('请先生成修复后的 SWRL'); return; }
    try {
      const vr = await validateSwrl(finalSwrl, ontologyId);
      if (!vr.valid) {
        message.error(vr.errors.map((e: any) => e.message).join('; '));
        return;
      }
      if (vr.warnings.length > 0) {
        message.warning(vr.warnings.map((w: any) => w.message).join('; '));
      }
    } catch { /* 校验失败不阻塞保存 */ }
    setRepairSaving(true);
    try {
      await updateRule(repairingRule.id, {
        ontologyId,
        name: repairingRule.name,
        description: repairingRule.description,
        type: (repairingRule.type || 'swrl') as any,
        conditionJson: repairingRule.conditionJson || '{}',
        actionJson: repairingRule.actionJson || '{}',
        swrlRule: finalSwrl,
        source: '人工',
        confidence: 1.0,
      } as any);
      await syncRulesToTtl(ontologyId);
      message.success('规则已修复');
      setRepairModalOpen(false);
      setRepairingRule(null);
      setRepairSwrl('');
      await refreshRuleList();
      void hintApplyToTdb2('规则已修复，尚未作用到实例数据');
    } catch (e: any) {
      if (!e?.response) message.error(e?.message || '修复保存失败');
    } finally {
      setRepairSaving(false);
    }
  }, [repairingRule, repairSwrl, ontologyId, refreshRuleList, hintApplyToTdb2]);

  // ---- 测试 ----
  const handleTest = async () => {
    const rules = splitSwrlRules(swrlText);
    if (!rules.length) { message.warning('请先生成或输入 SWRL'); return; }
    // 已实例化：优先在实例图上测试（规则针对的是实例数据，只测 TBox 会恒为 0 推断）
    const testInstanceId = tdb2Status?.instantiated ? tdb2Status.graphs?.[0]?.instanceId : undefined;
    setTesting(true);
    try {
      if (rules.length === 1) {
        setTestResult(await testAdHocSwrl(rules[0], ontologyId, testInstanceId));
      } else {
        // ★ 多条规则（if-else 拆分）逐条测试后聚合展示
        const results: any[] = [];
        for (const rule of rules) {
          results.push(await testAdHocSwrl(rule, ontologyId, testInstanceId));
        }
        const merged: any = {
          success: results.every((r: any) => r?.success),
          inferredCount: results.reduce((s: number, r: any) => s + (r?.inferredCount || 0), 0),
          inputTriplesUsed: results[0]?.inputTriplesUsed ?? 0,
          executionTimeMs: results.reduce((s: number, r: any) => s + (r?.executionTimeMs || 0), 0),
          ruleCount: rules.length,
          dataSource: results[0]?.dataSource,
          inferredTriples: results.flatMap((r: any, i: number) =>
            (r?.inferredTriples || []).map((t: any) => ({ ...t, ruleIndex: i + 1 }))),
        };
        const errs = results.filter((r: any) => !r?.success).map((r: any) => r?.error).filter(Boolean);
        if (errs.length) merged.error = errs.join('; ');
        setTestResult(merged);
      }
      setTestModalOpen(true);
    } catch (e: any) { message.error(e?.message || '测试失败'); }
    finally { setTesting(false); }
  };

  // ==================== 渲染 ====================

  const ruleColumns = [
    { title: '规则名称', dataIndex: 'name', key: 'name', width: 120, ellipsis: true,
      // 名称列超长会被省略号截断，悬停显示完整名称（由 antd Table 的 ellipsis 负责截断）
      render: (n: string) => (
        <Tooltip title={n || '未命名'} placement="topLeft">
          <Text strong>{n || '未命名'}</Text>
        </Tooltip>
      )},
    { title: '类型', dataIndex: 'type', key: 'type', width: 60,
      render: (t: string) => <Tag color={RULE_TYPE_TAG[t]?.color} style={{ fontSize: 11 }}>{RULE_TYPE_TAG[t]?.label || t}</Tag> },
    { title: '状态', dataIndex: 'swrlStatus', key: 'swrlStatus', width: 76,
      render: (s: string, r: BusinessRule) => {
        if ((r.type || '').toLowerCase() !== 'swrl') return <Tag style={{ fontSize: 11 }}>—</Tag>;
        const conf = SWRL_STATUS_TAG[s];
        if (!conf) return <Tag color="default" style={{ fontSize: 11 }}>—</Tag>;
        const tag = <Tag color={conf.color} style={{ fontSize: 11 }}>{conf.label}</Tag>;
        // 待拆分 / 结构损坏时悬停显示具体原因
        if (r.swrlStatusReason) {
          // 结构损坏：附加「操作列可一键修复」引导
          const tip = r.swrlStatus === 'broken'
            ? `${r.swrlStatusReason}。可在操作列点「修复」，用 AI 按规则描述重新生成合法 SWRL。`
            : r.swrlStatusReason;
          return <Tooltip title={tip}>{tag}</Tooltip>;
        }
        return tag;
      }},
    { title: '仅测试规则', key: 'dryRunResult', width: 108,
      render: (_: any, r: BusinessRule) => renderRuleTestCell(r, 'dryrun') },
    { title: '测试并写入TDB2', key: 'applyResult', width: 116,
      render: (_: any, r: BusinessRule) => renderRuleTestCell(r, 'apply') },
    { title: 'SWRL 描述', key: 'content', ellipsis: true, width: 180,
      render: (_: any, r: BusinessRule) => {
        // 优先显示描述，其次规则名称，最后才截取 SWRL 表达式
        const preview = r.description || r.name || r.swrlRule?.substring(0, 80) || '';
        return (
          <Tooltip title={r.description || r.swrlRule || r.name}>
            <Text style={{ fontSize: 11 }} ellipsis>{preview || '-'}</Text>
          </Tooltip>
        );
      }},
    { title: '涉及的类', dataIndex: 'involvedClasses', key: 'involvedClasses', width: 130,
      render: (v: string) => renderInvolvedTags(v, 'blue') },
    { title: '涉及的数据属性', dataIndex: 'involvedDataProperties', key: 'involvedDataProperties', width: 130,
      render: (v: string) => renderInvolvedTags(v, 'green') },
    { title: '涉及的对象属性(关系)', dataIndex: 'involvedObjectProperties', key: 'involvedObjectProperties', width: 130,
      render: (v: string) => renderInvolvedTags(v, 'orange') },
    { title: '断链风险', dataIndex: 'brokenObjProps', key: 'brokenObjProps', width: 90,
      render: (_: any, r: BusinessRule) => {
        const broken = r.brokenObjProps || [];
        if (broken.length === 0) return <Tag style={{ fontSize: 11, margin: 0 }}>—</Tag>;
        return (
          <Tooltip title={`对象属性 ${broken.join('、')} 在实例化流水线 Step2 映射里断链（0 三元组），该规则会 0 命中。建议回「实例化流水线 Step2」修改 join 键或改用数据属性 join。`}>
            <Tag color="error" style={{ fontSize: 11, margin: 0 }}>断链×{broken.length}</Tag>
          </Tooltip>
        );
      }},
    { title: '操作', key: 'action', width: 90,
      render: (_: any, r: BusinessRule) => (
        <Space size={0}>
          {r.swrlStatus === 'needs_split' && (
            <Button type="link" size="small" loading={splittingId === r.id}
              onClick={(e) => { e.stopPropagation(); handleSplitRule(r); }}>
              拆分
            </Button>
          )}
          {r.swrlStatus === 'broken' && (
            <Button type="link" size="small"
              onClick={(e) => { e.stopPropagation(); handleOpenRepair(r); }}>
              修复
            </Button>
          )}
          <Popconfirm title="确定删除此规则?" onConfirm={(e) => { e?.stopPropagation(); handleDelete(r.id); }}
            onCancel={(e) => e?.stopPropagation()}>
            <Button type="link" size="small" danger icon={<DeleteOutlined />}
              onClick={(e) => e.stopPropagation()} />
          </Popconfirm>
        </Space>
      )},
  ];

  // 相似规则视图切换
  if (showSimilarView) {
    return (
      <SimilarRulesView
        ontologyId={ontologyId}
        rules={rules}
        vocabulary={vocabulary}
        onRulesChange={onRulesChange}
        onClose={() => setShowSimilarView(false)}
      />
    );
  }

  return (
    <div style={{ padding: 24 }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
        <Title level={4} style={{ margin: 0 }}>逻辑规则管理</Title>
        <Space>
          <Button icon={<SearchOutlined />} onClick={() => setShowSimilarView(true)}>
            查找相似规则
          </Button>
          <Button icon={<ApartmentOutlined />} onClick={() => setDepGraphOpen(true)}>
            依赖图
          </Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={() => handleSelectRule(null, true)}>
            新建规则
          </Button>
          <Button icon={<BulbOutlined />} onClick={() => setShowFillSwrlModal(true)}>AI 补全 SWRL</Button>
          <Button icon={<SyncOutlined />} loading={rebuildingSwrl} onClick={handleRebuildSwrl}>重建 SWRL 段</Button>
          <Button icon={<ReloadOutlined />} loading={refreshing} onClick={handleRefreshRules}>刷新</Button>
          {selectedRuleIds.length > 0 && (
            <Popconfirm
              title={`确定删除选中的 ${selectedRuleIds.length} 条规则?`}
              description="删除后会同步到本体 TTL；已实例化的数据需重新「测试规则并结果写入TDB2」才会移除实例图中的旧规则。"
              okText="删除"
              okButtonProps={{ danger: true }}
              onConfirm={handleBatchDelete}
            >
              <Button danger icon={<DeleteOutlined />} loading={batchDeleting}>
                批量删除({selectedRuleIds.length})
              </Button>
            </Popconfirm>
          )}
          {tdb2Status?.instantiated && (
            <>
              {dryRunningSwrl ? (
                <Button danger icon={<StopOutlined />} onClick={() => handleCancelDryRun()}>
                  停止测试
                </Button>
              ) : (
                <Button type="primary" icon={<EyeOutlined />}
                  disabled={selectedRuleIds.length === 0}
                  onClick={handleDryRunSwrl}>
                  仅测试规则({selectedRuleIds.length}条)
                </Button>
              )}
              <Button type="primary" danger icon={<ThunderboltOutlined />} loading={applyingTdb2}
                disabled={selectedRuleIds.length === 0}
                onClick={handleOpenApplyModal}>
                测试规则并结果写入TDB2({selectedRuleIds.length}条)
              </Button>
            </>
          )}
          <Modal title={fillingSwrl ? "SWRL 补全进度" : "补全 SWRL 表达式"} open={showFillSwrlModal}
            onCancel={() => { if (!fillingSwrl) { setShowFillSwrlModal(false); setFillProgressLogs([]); } }}
            width={fillingSwrl ? 600 : 520}
            footer={fillingSwrl ? [
              <Button key="close" onClick={() => { setShowFillSwrlModal(false); setFillingSwrl(false); setFillProgressLogs([]); }}>关闭</Button>,
            ] : [
              <Button key="cancel" onClick={() => setShowFillSwrlModal(false)}>取消</Button>,
              <Button key="start" type="primary" icon={<BulbOutlined />}
                onClick={async () => {
                  setFillingSwrl(true);
                  setFillProgressLogs([]);
                  try {
                    const [pid, mid] = fillSwrlKey ? fillSwrlKey.split('::') : ['', ''];
                    const baseURL = (import.meta as any).env?.VITE_API_BASE_URL || '/ontomind/api/v1';
                    const url = `${baseURL}/ontologies/${ontologyId}/fill-swrl?providerId=${pid}&modelId=${mid}`;
                    const token = getToken();
                    const response = await fetch(url, {
                      method: 'POST',
                      headers: { 'Authorization': token ? `Bearer ${token}` : '', 'Accept': 'text/event-stream' },
                    });
                    if (!response.ok) {
                      const errText = await response.text();
                      let errMsg = `HTTP ${response.status}`;
                      try { const errJson = JSON.parse(errText); errMsg = errJson.message || errMsg; } catch {}
                      throw new Error(errMsg);
                    }
                    const reader = response.body!.getReader();
                    const decoder = new TextDecoder();
                    let buffer = '';
                    while (true) {
                      const { done, value } = await reader.read();
                      if (done) break;
                      buffer += decoder.decode(value, { stream: true });
                      const lines = buffer.split('\n');
                      buffer = lines.pop() || '';
                      for (const line of lines) {
                        if (line.startsWith('data:')) {
                          const data = line.slice(5).trim();
                          setFillProgressLogs(prev => [...prev, data]);
                          // 检查事件类型
                        }
                      }
                    }
                    // ★ 补全完成后重新拉取规则列表，同步刷新列表中的 SWRL 表达式/状态
                    try {
                      const { getRulesByOntology } = await import('@/api/rule');
                      const updated = await getRulesByOntology(ontologyId);
                      onRulesChange(updated || []);
                    } catch { /* 刷新失败不阻塞完成提示 */ }
                    message.success('SWRL补全完成，规则状态已刷新');
                  } catch (e: any) {
                    if (e?.name !== 'AbortError') {
                      message.error(e?.message || '启动失败');
                    }
                  }
                }}
              >开始补全</Button>
            ]}
          >
            {!fillingSwrl ? (
              <>
                <div style={{ marginBottom: 12 }}>
                  <Text>选择用于生成 SWRL 表达式的 AI 模型：</Text>
                </div>
                <Select style={{ width: '100%' }} placeholder="选择模型（默认自动检测）"
                  value={fillSwrlKey || undefined} allowClear
                  onChange={(v) => setFillSwrlKey(v || '')}
                  options={providers.flatMap((p: any) => (p.models || []).filter((m: any) => !isEmbeddingModel(m)).map((m: any) => ({
                    label: `${p.name} / ${m.modelName || m.modelId}`,
                    value: `${p.id}::${m.modelId}`,
                  })))} />
                <div style={{ marginTop: 12 }}>
                  <Text type="secondary">不选模型则自动使用系统默认。每批 50 条，自动分批处理防止超时和输出截断。</Text>
                </div>
              </>
            ) : (
              <div style={{
                maxHeight: 400, overflow: 'auto', background: '#1e1e1e', color: '#d4d4d4',
                borderRadius: 6, padding: 12, fontFamily: 'Consolas, Monaco, monospace', fontSize: 12,
                lineHeight: 1.8,
              }}>
                {fillProgressLogs.length === 0 && (
                  <div style={{ color: '#888' }}>正在连接...</div>
                )}
                {fillProgressLogs.map((log, i) => (
                  <div key={i} style={{
                    color: log.includes('错误') || log.includes('异常') ? '#f48771'
                         : log.includes('跳过') ? '#e5a05a'
                         : log.includes('退化') ? '#e5a05a'
                         : log.includes('警告') ? '#e5c07b'
                         : log.includes('完成') ? '#89d185'
                         : '#d4d4d4',
                    fontWeight: (log.includes('跳过') || log.includes('退化')) ? 600 : 400,
                  }}>
                    {log}
                  </div>
                ))}
                <div ref={progressLogsEndRef} />
              </div>
            )}
          </Modal>
        </Space>
      </div>

      <SwrlDependencyGraph ontologyId={ontologyId} open={depGraphOpen} onClose={() => setDepGraphOpen(false)} onSelectRule={handleGraphSelectRule} />

      <div style={{ display: 'flex', height: 'calc(100vh - 240px)' }}>
        {/* 左侧：规则列表 */}
        <div style={{ width: leftPanelWidth, flexShrink: 0, overflow: 'auto', paddingRight: 8 }}>
          <Input prefix={<SearchOutlined />} placeholder="搜索规则..." value={searchText}
            onChange={(e) => setSearchText(e.target.value)} allowClear style={{ marginBottom: 12, width: 320 }} />
          {filteredRules.length === 0 && allRules.length === 0 ? (
            <Empty description="暂无逻辑规则" style={{ marginTop: 40 }}>
              <Button type="primary" onClick={() => handleSelectRule(null, true)}>创建第一条规则</Button>
            </Empty>
          ) : (
            <Table size="small" dataSource={filteredRules} columns={ruleColumns} rowKey="id"
              rowSelection={{
                selectedRowKeys: selectedRuleIds,
                onChange: (keys) => setSelectedRuleIds(keys as string[]),
                preserveSelectedRowKeys: true,
              }}
              pagination={{ pageSize, size: 'small' as const, showSizeChanger: true, showTotal: (t: number) => `共 ${t} 条`, pageSizeOptions: ['10', '20', '50', '100'] }}
              onChange={(p) => setPageSize(p.pageSize ?? 12)}
              onRow={(record) => ({ onClick: () => handleSelectRule(record, false),
                style: { cursor: 'pointer', background: selectedRule?.id === record.id ? '#e6f4ff' : undefined } })}
            />
          )}
        </div>

        {/* 拖拽分隔条 */}
        <div
          onMouseDown={handleMouseDown}
          style={{
            width: 6, flexShrink: 0, cursor: 'col-resize',
            background: dragging ? '#1677ff' : '#f0f0f0',
            transition: dragging ? 'none' : 'background 0.2s',
            borderLeft: '1px solid #e8e8e8', borderRight: '1px solid #e8e8e8',
            userSelect: 'none',
          }}
          onMouseEnter={(e) => { if (!dragging) (e.target as HTMLElement).style.background = '#d9d9d9'; }}
          onMouseLeave={(e) => { if (!dragging) (e.target as HTMLElement).style.background = '#f0f0f0'; }}
        />

        {/* 右侧：规则编辑器 */}
        <div style={{ flex: 1, overflow: 'auto', paddingLeft: 8 }}>
          {!selectedRule && !isNew ? (
            <Empty description="选择左侧规则或点击「新建规则」开始编辑" style={{ marginTop: 80 }} />
          ) : (
            <div>
              {/* 规则名称 + 类型 + 描述 */}
              <Card size="small" style={{ marginBottom: 12 }}>
                <Row gutter={12}>
                  <Col flex="auto">
                    <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 2 }}>规则名称</Text>
                    <Input placeholder="如：成年人分类" style={{ fontWeight: 500 }}
                      value={isNew ? newRuleName : (selectedRule?.name || '')}
                      onChange={(e) => isNew ? setNewRuleName(e.target.value) : setSelectedRule((p: any) => p ? { ...p, name: e.target.value } : null)} />
                  </Col>
                  <Col flex="110px">
                    <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 2 }}>类型</Text>
                    <Select style={{ width: '100%' }}
                      value={isNew ? newRuleType : (selectedRule?.type || 'swrl')}
                      onChange={(v) => isNew ? setNewRuleType(v) : setSelectedRule((p: any) => p ? { ...p, type: v } : null)}
                      options={[{ label: 'SWRL', value: 'swrl' }, { label: '条件', value: 'condition' }, { label: '事件', value: 'event' }, { label: '时序', value: 'temporal' }, { label: '复合', value: 'composite' }]} />
                  </Col>
                </Row>
                <Row style={{ marginTop: 8 }}>
                  <Col flex="auto">
                    <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 2 }}>规则描述（将随自然语言描述一同保存）</Text>
                    <Input placeholder="简要描述该规则的业务含义..."
                      value={description}
                      onChange={(e) => setDescription(e.target.value)} />
                  </Col>
                </Row>
              </Card>

              {/* 自然语言描述 → AI 生成 */}
              <Card size="small" title={<span><BulbOutlined style={{ color: '#faad14', marginRight: 6 }} />自然语言描述</span>} style={{ marginBottom: 12 }}>
                <Input.TextArea rows={3}
                  value={description}
                  onChange={(e) => setDescription(e.target.value)}
                  placeholder="用自然语言描述你的业务规则，例如：&#10;年龄大于18岁且收入大于50000的人标记为VIP客户&#10;订单金额大于10000的订单标记为大额订单"
                  disabled={generating}
                  style={{ marginBottom: 8 }} />
                <Row gutter={12} align="middle" style={{ marginBottom: 8 }}>
                  <Col flex="auto">
                    <Select
                      style={{ width: '100%' }}
                      placeholder="选择生成模型（默认使用系统配置）"
                      value={selectedModelKey || undefined}
                      onChange={setSelectedModelKey}
                      allowClear
                      showSearch
                      optionFilterProp="label"
                      options={providers.flatMap((p: any) =>
                        (p.models || []).filter((m: any) => !isEmbeddingModel(m)).map((m: any) => ({
                          label: `${p.name} / ${m.modelName || m.modelId}`,
                          value: `${p.id}::${m.modelId}`,
                        }))
                      )}
                    />
                  </Col>
                  <Col>
                    {generating ? (
                      <Button danger icon={<StopOutlined />} onClick={() => abortRef.current?.abort()}>
                        停止生成
                      </Button>
                    ) : (
                      <Button type="primary" icon={<BulbOutlined />} onClick={handleGenerate}>
                        生成 SWRL
                      </Button>
                    )}
                  </Col>
                </Row>
                <Text type="secondary" style={{ fontSize: 12 }}>
                  AI 会根据本体的类和属性自动生成 SWRL 表达式。可选择不同模型获得更好的生成效果。
                </Text>
              </Card>

              {/* SWRL 结果预览 + 手动编辑 */}
              <Card size="small" title={<span><EyeOutlined style={{ marginRight: 6 }} />生成的 SWRL 规则</span>}
                extra={<Button size="small" icon={<PlayCircleOutlined />} onClick={handleTest} loading={testing}>测试</Button>}
                style={{ marginBottom: 12 }}>
                <Input.TextArea rows={5}
                  value={swrlText}
                  onChange={(e) => setSwrlText(e.target.value)}
                  placeholder="SWRL 表达式将在此显示，生成后也可以手动修改..."
                  style={{ fontFamily: 'monospace', fontSize: 13 }} />
                <div style={{ marginTop: 8, fontSize: 12 }}>
                  <div><Text type="secondary">涉及的类：</Text>{renderInvolvedTags(selectedRule?.involvedClasses, 'blue')}</div>
                  <div><Text type="secondary">涉及的对象属性：</Text>{renderInvolvedTags(selectedRule?.involvedObjectProperties, 'orange')}</div>
                  <div><Text type="secondary">涉及的数据属性：</Text>{renderInvolvedTags(selectedRule?.involvedDataProperties, 'green')}</div>
                </div>
                <div style={{ marginTop: 8 }}>
                  <Space wrap>
                    <Select
                      size="small"
                      style={{ width: 260 }}
                      placeholder="选择模型"
                      value={selectedModelKey || undefined}
                      onChange={setSelectedModelKey}
                      allowClear
                      options={providers.flatMap((p: any) =>
                        (p.models || []).filter((m: any) => !isEmbeddingModel(m)).map((m: any) => ({
                          label: `${p.name} / ${m.modelName || m.modelId}`,
                          value: `${p.id}::${m.modelId}`,
                        }))
                      )}
                    />
                    <Button size="small" icon={<BulbOutlined />} onClick={handleExplain} loading={explaining} disabled={!swrlText.trim()}>
                      解释 SWRL
                    </Button>
                  </Space>
                </div>
                {explaining && (
                  <div style={{ textAlign: 'center', marginTop: 8 }}>
                    <Button size="small" danger icon={<StopOutlined />} onClick={() => abortRef.current?.abort()}>
                      停止解释
                    </Button>
                  </div>
                )}
                {explanation && (
                  <Alert
                    type="info"
                    message="规则解释 (IF-THEN)"
                    description={
                      <pre style={{ whiteSpace: 'pre-wrap', fontFamily: 'inherit', margin: 0, fontSize: 13 }}>
                        {explanation}
                      </pre>
                    }
                    style={{ marginTop: 8 }}
                    showIcon
                  />
                )}
              </Card>

              {/* 保存 + 操作 */}
              <Card size="small">
                {applyingTdb2 && (
                  <Alert
                    type="info"
                    showIcon
                    message={`正在进行规则物化：合入实例图并重跑 SWRL 推理（${applyJob?.done ?? 0}/${applyJob?.total ?? tdb2Status?.instanceCount ?? 0}）`}
                    description={applyJob?.currentInstanceName
                      ? `当前实例：${applyJob.currentInstanceName}`
                      : '正在准备实例图...'}
                    style={{ marginBottom: 12 }}
                  />
                )}
                {!applyingTdb2 && applyJob?.status === 'completed' && (
                  <Alert
                    type={(applyJob.results || []).some(r => r.error) ? 'warning' : 'success'}
                    showIcon
                    closable
                    onClose={() => setApplyJob(null)}
                    message={`规则物化完成：${applyJob.total} 个实例图，SWRL 推断 ${applyJob.inferredTotal ?? 0} 条`}
                    description={(applyJob.results || []).some(r => r.error) ? (
                      <div>
                        {(applyJob.results || []).filter(r => r.error).slice(0, 5).map((r, i) => (
                          <div key={i}>{r.instanceName || r.graphUri}：{r.error}</div>
                        ))}
                      </div>
                    ) : undefined}
                    style={{ marginBottom: 12 }}
                  />
                )}
                {!applyingTdb2 && tdb2Status?.instantiated && (
                  <Alert
                    type="info"
                    showIcon
                    style={{ marginBottom: 12 }}
                    message={`该本体已实例化（${tdb2Status.instanceCount} 个实例图）`}
                    description={
                      <div style={{ fontSize: 12 }}>
                        <div>新增 / 修改 / 删除规则后，在左侧列表勾选规则。点「仅测试规则」只读试算命中（不落库）；点「测试规则并结果写入TDB2」会把选中的 SWRL 规则本身合入所选实例图，并重跑 SWRL 推理，将规则与推理结果（推断三元组）一并写入 TDB2（不改动实例原始数据）。勾选 1 条即单条执行，勾选多条即批量执行。</div>
                        <div>
                          若要完整批量执行（重新抽取数据 + 应用规则），可直接到
                          <a onClick={() => navigate('/instantiation/pipeline')} style={{ margin: '0 4px' }}>实例化流水线</a>
                          重新执行该实例化任务。
                        </div>
                      </div>
                    }
                  />
                )}
                <div style={{ textAlign: 'right' }}>
                  <Space>
                    <Button type="primary" icon={<SaveOutlined />} onClick={handleSave} loading={saving}>保存规则</Button>
                    {selectedRule && !isNew && (
                      <Popconfirm title="确定删除此规则?" onConfirm={() => handleDelete(selectedRule.id)}>
                        <Button danger icon={<DeleteOutlined />}>删除</Button>
                      </Popconfirm>
                    )}
                  </Space>
                </div>
              </Card>
            </div>
          )}
        </div>
      </div>

      {/* 测试规则并结果写入TDB2（选择实例库 + 执行日志 融合） */}
      <Modal
        title="测试规则并结果写入TDB2"
        open={applyModalOpen}
        onCancel={() => { if (!applyingTdb2) { setApplyModalOpen(false); setApplyJob(null); setApplyLogs([]); } }}
        footer={null}
        width={640}
        maskClosable={false}
      >
        {/* 顶部：规则名 + 成功/失败 */}
        <RuleResultsBlock ruleNames={selectedRuleNames} results={applyJob?.ruleResults} />

        {!applyJob ? (
          <div>
            <div style={{ marginBottom: 8 }}>
              <Space>
                <a onClick={() => setSelectedInstanceIds((tdb2Status?.graphs || []).map(g => g.instanceId).filter(Boolean))}>全选</a>
                <a onClick={() => setSelectedInstanceIds([])}>清空</a>
                <Text type="secondary" style={{ fontSize: 12 }}>已选 {selectedInstanceIds.length} / {tdb2Status?.graphs?.length ?? 0}</Text>
              </Space>
            </div>
            <div style={{ maxHeight: 260, overflow: 'auto' }}>
              {(tdb2Status?.graphs || []).map(g => (
                <div key={g.instanceId} style={{ padding: '6px 0', borderBottom: '1px solid #f0f0f0' }}>
                  <Checkbox
                    checked={selectedInstanceIds.includes(g.instanceId)}
                    onChange={(e) => {
                      setSelectedInstanceIds(prev =>
                        e.target.checked
                          ? (prev.includes(g.instanceId) ? prev : [...prev, g.instanceId])
                          : prev.filter(id => id !== g.instanceId)
                      );
                    }}
                  >
                    <Text>{g.instanceName || g.graphUri}</Text>
                    <Text type="secondary" style={{ fontSize: 12, marginLeft: 8 }}>租户：{g.tenantId || 'default'}</Text>
                  </Checkbox>
                </div>
              ))}
            </div>
            <div style={{ marginTop: 8 }}>
              <Text type="secondary" style={{ fontSize: 12 }}>
                将把选中的 {selectedRuleIds.length} 条规则定义合入所选实例图并重跑 SWRL 推理（<b>会写入 TDB2</b>，不改动实例数据）；未选中的规则保持不动。未勾选的实例会保留旧规则。
              </Text>
            </div>
            <div style={{ marginTop: 12, textAlign: 'right' }}>
              <Button onClick={() => setApplyModalOpen(false)} style={{ marginRight: 8 }}>取消</Button>
              <Button type="primary" danger icon={<ThunderboltOutlined />}
                disabled={selectedInstanceIds.length === 0} loading={applyingTdb2}
                onClick={handleConfirmApply}>
                测试规则并结果写入TDB2
              </Button>
            </div>
          </div>
        ) : (
          <div>
            <div style={{
              maxHeight: 360, overflow: 'auto', background: '#1e1e1e', color: '#d4d4d4',
              borderRadius: 6, padding: 12, fontFamily: 'Consolas, Monaco, monospace', fontSize: 12,
              lineHeight: 1.8, whiteSpace: 'pre-wrap', wordBreak: 'break-all',
            }}>
              {applyLogs.length === 0 && (
                <div style={{ color: '#888' }}>正在连接...</div>
              )}
              {applyLogs.map((log, i) => {
                const isSection = log.trim().startsWith('──');
                const color = isSection
                  ? '#569cd6'
                  : log.includes('✘') ? '#f48771'
                  : log.includes('⚠') || log.includes('⏳') || log.includes('⏹') ? '#e5c07b'
                  : log.includes('✔') || log.includes('完成') ? '#89d185'
                  : '#d4d4d4';
                return (
                  <div key={i} style={{ color, fontWeight: isSection ? 600 : undefined }}>
                    {log}
                  </div>
                );
              })}
              <div ref={applyLogEndRef} />
            </div>

            {/* 结构化定位诊断 + 单步调试（逐实例） */}
            {(applyJob?.results || []).some((r: any) => (r.diagnostics?.length > 0) || (r.ruleDebug?.length > 0)) && (
              <div style={{ marginTop: 12, borderTop: '1px solid #f0f0f0', paddingTop: 8 }}>
                <Text strong style={{ fontSize: 12, display: 'block', marginBottom: 4 }}>定位诊断与单步调试：</Text>
                {(applyJob?.results || []).map((r: any, ri: number) => (
                  (r.diagnostics?.length > 0 || r.ruleDebug?.length > 0) ? (
                    <div key={ri} style={{ marginBottom: 8 }}>
                      <Text strong style={{ fontSize: 12 }}>实例：{r.instanceName || r.graphUri}</Text>
                      {(r.diagnostics || []).map((d: any, di: number) => (
                        <Alert key={di} type="warning" showIcon style={{ margin: '4px 0', padding: '4px 12px' }}
                          message={<Text style={{ fontSize: 12, fontWeight: 600 }}>{d.type}</Text>}
                          description={<div style={{ fontSize: 12 }}><div>{d.message}</div>{d.suggestion && <div style={{ color: '#52c41a', marginTop: 2 }}>💡 建议：{d.suggestion}</div>}</div>} />
                      ))}
                      {(r.ruleDebug || []).map((rd: any, rdi: number) => (
                        <div key={rdi} style={{ margin: '4px 0', border: '1px solid #f0f0f0', borderRadius: 4, padding: 6 }}>
                          <Text strong style={{ fontSize: 12 }}>{rd.ruleName}</Text>
                          <div style={{ maxHeight: 140, overflow: 'auto', fontSize: 11, fontFamily: 'monospace', marginTop: 2 }}>
                            {(rd.steps || []).map((s: any, si: number) => (
                              <div key={si} style={{ padding: '1px 0', color: s.matchCount === 0 ? '#cf1322' : (s.matchCount == null || s.matchCount < 0 ? '#999' : '#333') }}>
                                [{s.type}] {s.atom}{s.matchCount != null && s.matchCount >= 0 ? ` → 匹配 ${s.matchCount} 条` : ''}
                                {s.matchCount === 0 && s.suggestion && <div style={{ color: '#52c41a', paddingLeft: 12 }}>💡 {s.suggestion}</div>}
                              </div>
                            ))}
                          </div>
                        </div>
                      ))}
                    </div>
                  ) : null
                ))}
              </div>
            )}

            {applyJob?.status === 'processing' && (
              <div style={{ marginTop: 8 }}>
                <Spin size="small" />
                <Text type="secondary" style={{ fontSize: 12, marginLeft: 8 }}>
                  任务执行中，日志实时更新（{applyJob?.done ?? 0}/{applyJob?.total ?? 0}）
                </Text>
              </div>
            )}
            {applyJob?.status === 'completed' && (
              <div style={{ borderTop: '1px solid #f0f0f0', marginTop: 12, paddingTop: 12 }}>
                <Space wrap>
                  <Select
                    size="small"
                    style={{ width: 300 }}
                    placeholder="选择 AI 模型（分析命中/不命中根因）"
                    value={applySummaryModelKey || undefined}
                    onChange={setApplySummaryModelKey}
                    allowClear
                    options={providers.flatMap((p: any) =>
                      (p.models || []).filter((m: any) => !isEmbeddingModel(m)).map((m: any) => ({
                        label: `${p.name} / ${m.modelName || m.modelId}`,
                        value: `${p.id}::${m.modelId}`,
                      }))
                    )}
                  />
                  <Button size="small" type="primary" icon={<BulbOutlined />} loading={applySummarizing}
                    onClick={handleApplySummary}>
                    AI 分析
                  </Button>
                </Space>
                {applySummaryText && (
                  <Alert type="success" style={{ marginTop: 12 }} message="AI 分析结果"
                    description={<pre style={{ whiteSpace: 'pre-wrap', fontFamily: 'inherit', margin: 0, fontSize: 13, maxHeight: 260, overflow: 'auto' }}>{applySummaryText}</pre>} />
                )}
              </div>
            )}
            <div style={{ marginTop: 12, textAlign: 'right' }}>
              {applyJob?.status === 'processing' && (
                <Button danger icon={<StopOutlined />} loading={cancellingApply}
                  onClick={handleCancelApply} style={{ marginRight: 8 }}>
                  停止
                </Button>
              )}
              <Button type="primary" onClick={() => { setApplyModalOpen(false); setApplyJob(null); setApplyLogs([]); }}>关闭</Button>
            </div>
          </div>
        )}
      </Modal>

      {/* 仅测试（dry-run，选择实例库 + 结果 融合） */}
      <Modal
        title="仅测试规则（只读，未写入 TDB2）"
        open={dryRunModalOpen}
        onCancel={() => { if (!dryRunningSwrl) { setDryRunModalOpen(false); setDryRunSummary(''); } }}
        footer={null}
        width={720}
        maskClosable={false}
      >
        {/* 顶部：规则名 + 成功/失败 */}
        <RuleResultsBlock ruleNames={selectedRuleNames} results={dryRunResult?.ruleResults} />

        {!dryRunningSwrl && !dryRunResult ? (
          /* 开始前：选择实例库 */
          <div>
            <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 8 }}>
              选择要对哪个实例库做只读试算（不写 TDB2、不修改任何数据）：
            </Text>
            <div style={{ maxHeight: 260, overflow: 'auto' }}>
              {(tdb2Status?.graphs || []).map(g => (
                <div key={g.instanceId} style={{ padding: '6px 0', borderBottom: '1px solid #f0f0f0' }}>
                  <Radio
                    checked={selectedDryRunInstanceId === g.instanceId}
                    onChange={() => setSelectedDryRunInstanceId(g.instanceId || '')}
                  >
                    <Text>{g.instanceName || g.graphUri}</Text>
                    <Text type="secondary" style={{ fontSize: 12, marginLeft: 8 }}>租户：{g.tenantId || 'default'}</Text>
                  </Radio>
                </div>
              ))}
            </div>
            <div style={{ marginTop: 12, textAlign: 'right' }}>
              <Button onClick={() => setDryRunModalOpen(false)} style={{ marginRight: 8 }}>取消</Button>
              <Button type="primary" disabled={!selectedDryRunInstanceId} onClick={handleConfirmDryRun}>开始试算</Button>
            </div>
          </div>
        ) : dryRunResult ? (
          <div>
            <Alert type="info" style={{ marginBottom: 12 }}
              message="只读试算：跑规则看命中，不写入 TDB2、不修改任何数据" />
            <Row gutter={16} style={{ marginBottom: 12 }}>
              <Col span={8}>
                <div style={{ textAlign: 'center', padding: 10, background: '#f6ffed', borderRadius: 4 }}>
                  <div style={{ fontSize: 22, fontWeight: 600, color: '#52c41a' }}>{dryRunResult.matched ?? 0}</div>
                  <Text type="secondary" style={{ fontSize: 12 }}>命中实例</Text>
                </div>
              </Col>
              <Col span={8}>
                <div style={{ textAlign: 'center', padding: 10, background: '#e6f7ff', borderRadius: 4 }}>
                  <div style={{ fontSize: 22, fontWeight: 600, color: '#1890ff' }}>{dryRunResult.derived ?? 0}</div>
                  <Text type="secondary" style={{ fontSize: 12 }}>新推导</Text>
                </div>
              </Col>
              <Col span={8}>
                <div style={{ textAlign: 'center', padding: 10, background: '#fff7e6', borderRadius: 4 }}>
                  <div style={{ fontSize: 22, fontWeight: 600, color: '#fa8c16' }}>{dryRunResult.alreadyKnown ?? 0}</div>
                  <Text type="secondary" style={{ fontSize: 12 }}>已存在（不重复推导）</Text>
                </div>
              </Col>
            </Row>

            {dryRunResult.diagnosis ? (
              <Alert type={(dryRunResult.matched ?? 0) === 0 ? 'warning' : 'info'} style={{ marginBottom: 12 }}
                message="系统诊断" description={dryRunResult.diagnosis} />
            ) : null}

            {(dryRunResult.diagnostics?.length > 0) && (
              <div style={{ marginBottom: 12 }}>
                <Text strong style={{ fontSize: 12, display: 'block', marginBottom: 4 }}>定位诊断（{dryRunResult.diagnostics.length} 条）：</Text>
                {dryRunResult.diagnostics.map((d: any, i: number) => (
                  <Alert key={i} type="warning" showIcon style={{ marginBottom: 4, padding: '4px 12px' }}
                    message={<Text style={{ fontSize: 12, fontWeight: 600 }}>{d.type}</Text>}
                    description={<div style={{ fontSize: 12 }}><div>{d.message}</div>{d.suggestion && <div style={{ color: '#52c41a', marginTop: 2 }}>💡 建议：{d.suggestion}</div>}</div>} />
                ))}
              </div>
            )}

            {(dryRunResult.ruleDebug?.length > 0) && (
              <div style={{ marginBottom: 12 }}>
                <Text strong style={{ fontSize: 12, display: 'block', marginBottom: 4 }}>单步调试（逐规则 body 原子匹配数，红色 = 0 命中）：</Text>
                {dryRunResult.ruleDebug.map((rd: any, ri: number) => (
                  <div key={ri} style={{ marginBottom: 8, border: '1px solid #f0f0f0', borderRadius: 4, padding: 8 }}>
                    <Text strong style={{ fontSize: 12 }}>{rd.ruleName}</Text>
                    <div style={{ maxHeight: 160, overflow: 'auto', fontSize: 11, fontFamily: 'monospace', marginTop: 4 }}>
                      {rd.steps?.map((s: any, si: number) => (
                        <div key={si} style={{ padding: '2px 0', color: s.matchCount === 0 ? '#cf1322' : (s.matchCount == null || s.matchCount < 0 ? '#999' : '#333') }}>
                          [{s.type}] {s.atom}{s.matchCount != null && s.matchCount >= 0 ? ` → 匹配 ${s.matchCount} 条` : ''}
                          {s.matchCount === 0 && s.suggestion && <div style={{ color: '#52c41a', paddingLeft: 12 }}>💡 {s.suggestion}</div>}
                        </div>
                      ))}
                    </div>
                  </div>
                ))}
              </div>
            )}

            {(dryRunResult.matchedSubjects?.length > 0) && (
              <div style={{ marginBottom: 12, fontSize: 12 }}>
                <Text type="secondary">命中实例：</Text>
                {dryRunResult.matchedSubjects.map((s: any, i: number) => (
                  <Tag key={i} style={{ fontSize: 11, marginBottom: 2 }}>{s?.name || (s?.uri || s).split('/').pop() || (s?.uri || s).split('#').pop() || s?.uri || s}</Tag>
                ))}
              </div>
            )}

            {(dryRunResult.inferredTriples?.length > 0) && (
              <div style={{ marginBottom: 12 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>新推导三元组（{dryRunResult.inferredTriples.length} 条）：</Text>
                <div style={{ maxHeight: 160, overflow: 'auto', background: '#fafafa', borderRadius: 4, padding: 8, fontSize: 11, fontFamily: 'monospace' }}>
                  {dryRunResult.inferredTriples.map((t: any, i: number) => (
                    <div key={i}>{t.subjectName || (t.subject.split('/').pop() || t.subject.split('#').pop() || t.subject)} — {(t.predicate.split('#').pop() || t.predicate)} — {t.object}</div>
                  ))}
                </div>
              </div>
            )}

            {(dryRunResult.logs?.length > 0) && (
              <div style={{ marginBottom: 12 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>执行日志（分段）：</Text>
                <SegmentedLogs logs={dryRunResult.logs} maxHeight={220} />
              </div>
            )}

            {/* AI 根因分析 */}
            <div style={{ borderTop: '1px solid #f0f0f0', paddingTop: 12 }}>
              <Space wrap>
                <Select
                  size="small"
                  style={{ width: 300 }}
                  placeholder="选择 AI 模型（用于根因分析与建议）"
                  value={dryRunModelKey || undefined}
                  onChange={setDryRunModelKey}
                  allowClear
                  options={providers.flatMap((p: any) =>
                    (p.models || []).filter((m: any) => !isEmbeddingModel(m)).map((m: any) => ({
                      label: `${p.name} / ${m.modelName || m.modelId}`,
                      value: `${p.id}::${m.modelId}`,
                    }))
                  )}
                />
                <Button size="small" type="primary" icon={<BulbOutlined />} loading={dryRunSummarizing}
                  onClick={handleDryRunSummary}>
                  AI 分析
                </Button>
              </Space>
              {dryRunSummary && (
                <Alert type="success" style={{ marginTop: 12 }} message="AI 分析结果"
                  description={<pre style={{ whiteSpace: 'pre-wrap', fontFamily: 'inherit', margin: 0, fontSize: 13 }}>{dryRunSummary}</pre>} />
              )}
            </div>
          </div>
        ) : dryRunJob?.status === 'processing' ? (
          <div>
            <Alert type="info" style={{ marginBottom: 12 }}
              message="只读试算执行中，日志实时输出..." />
            <div style={{ marginBottom: 8 }}>
              <Spin size="small" />
              <Text type="secondary" style={{ fontSize: 12, marginLeft: 8 }}>执行中，正在推理规则命中情况...</Text>
            </div>
            <SegmentedLogs logs={dryRunJob?.logs} maxHeight={320} />
            <div style={{ marginTop: 12, textAlign: 'right' }}>
              <Button danger icon={<StopOutlined />} onClick={() => handleCancelDryRun()}>停止测试</Button>
            </div>
          </div>
        ) : <Spin />}
      </Modal>

      {/* 测试结果弹窗 */}
      <Modal title="SWRL 规则测试结果" open={testModalOpen} onCancel={() => setTestModalOpen(false)} footer={null} width={700}>
        {testResult ? (
          <div>
            <Row gutter={16} style={{ marginBottom: 16 }}>
              <Col span={6}><div style={{ textAlign: 'center', padding: 8, background: '#f6ffed', borderRadius: 4 }}>
                <div style={{ fontSize: 24, fontWeight: 600, color: '#52c41a' }}>{testResult.inferredCount}</div><Text type="secondary">推断三元组</Text></div></Col>
              <Col span={6}><div style={{ textAlign: 'center', padding: 8, background: '#e6f4ff', borderRadius: 4 }}>
                <div style={{ fontSize: 24, fontWeight: 600, color: '#1677ff' }}>{testResult.inputTriplesUsed}</div><Text type="secondary">输入三元组</Text></div></Col>
              <Col span={6}><div style={{ textAlign: 'center', padding: 8, background: '#fff7e6', borderRadius: 4 }}>
                <div style={{ fontSize: 24, fontWeight: 600, color: '#fa8c16' }}>{testResult.executionTimeMs}ms</div><Text type="secondary">耗时</Text></div></Col>
              <Col span={6}><div style={{ textAlign: 'center', padding: 8, background: testResult.success ? '#f6ffed' : '#fff2f0', borderRadius: 4 }}>
                <Tag color={testResult.success ? 'green' : 'red'}>{testResult.success ? '成功' : '失败'}</Tag><div><Text type="secondary">状态</Text></div></div></Col>
            </Row>
            {testResult.dataSource && (
              <div style={{ marginBottom: 12 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>测试数据源：{testResult.dataSource}</Text>
              </div>
            )}
            {testResult.error && <Alert type="error" message={testResult.error} style={{ marginBottom: 12 }} />}
            {testResult.inferredTriples?.length > 0 && (
              <div>
                <Text strong style={{ marginBottom: 8, display: 'block' }}>推断出的新三元组 ({testResult.inferredTriples.length} 条):</Text>
                <div style={{ maxHeight: 300, overflow: 'auto' }}>
                  <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 12 }}>
                    <thead><tr style={{ background: '#fafafa' }}>
                      {testResult.ruleCount > 1 && <th style={{ padding: '4px 8px', border: '1px solid #f0f0f0' }}>规则</th>}
                      <th style={{ padding: '4px 8px', border: '1px solid #f0f0f0' }}>Subject</th>
                      <th style={{ padding: '4px 8px', border: '1px solid #f0f0f0' }}>Predicate</th>
                      <th style={{ padding: '4px 8px', border: '1px solid #f0f0f0' }}>Object</th>
                    </tr></thead>
                    <tbody>
                      {testResult.inferredTriples.map((t: any, i: number) => (
                        <tr key={i}>{testResult.ruleCount > 1 && <td style={{ padding: '2px 8px', border: '1px solid #f0f0f0' }}><Tag style={{ fontSize: 10 }}>#{t.ruleIndex}</Tag></td>}
                          <td style={{ padding: '2px 8px', border: '1px solid #f0f0f0', fontFamily: 'monospace', maxWidth: 200, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                          <Tooltip title={t.subject}>{t.subject.split('#').pop() || t.subject.split('/').pop()}</Tooltip></td>
                          <td style={{ padding: '2px 8px', border: '1px solid #f0f0f0', fontFamily: 'monospace' }}>
                            <Tooltip title={t.predicate}>{t.predicate.split('#').pop() || t.predicate.split('/').pop()}</Tooltip></td>
                          <td style={{ padding: '2px 8px', border: '1px solid #f0f0f0', fontFamily: 'monospace' }}>
                            <Tooltip title={t.object}>{t.object.split('#').pop() || t.object.split('/').pop()}</Tooltip></td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            )}
            {testResult.inferredCount === 0 && testResult.success && (
              <Alert type="info" message="未推断出新三元组。可能 Body 条件未匹配到实例。" />
            )}
          </div>
        ) : <Spin tip="测试执行中..." />}
      </Modal>

      {/* 修复「结构损坏」规则：AI 按描述重新生成合法 SWRL，预览后覆盖 */}
      <Modal
        title="修复结构损坏的规则"
        open={repairModalOpen}
        onCancel={() => { if (!repairSaving && !repairGenerating) { setRepairModalOpen(false); setRepairingRule(null); } }}
        width={640}
        maskClosable={false}
        footer={[
          <Button key="cancel" onClick={() => setRepairModalOpen(false)} disabled={repairSaving || repairGenerating}>取消</Button>,
          <Button key="apply" type="primary" icon={<SaveOutlined />} loading={repairSaving}
            disabled={!repairSwrl.trim() || repairGenerating}
            onClick={handleApplyRepair}>
            应用修复
          </Button>,
        ]}
      >
        {repairingRule && (
          <div>
            <Text strong>{repairingRule.name}</Text>
            <div style={{ marginTop: 8 }}>
              <Text type="secondary" style={{ fontSize: 12 }}>当前损坏的 SWRL：</Text>
              <div style={{ background: '#fff2f0', border: '1px solid #ffccc7', borderRadius: 4, padding: 8, fontFamily: 'monospace', fontSize: 12, marginTop: 4, whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
                {repairingRule.swrlRule || '(空)'}
              </div>
            </div>
            {repairingRule.description?.trim() ? (
              <div style={{ marginTop: 8 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>规则描述（AI 据此重新生成）：</Text>
                <div style={{ fontSize: 12, marginTop: 4 }}>{repairingRule.description}</div>
              </div>
            ) : (
              <Alert type="warning" showIcon style={{ marginTop: 12 }}
                message="该规则没有描述，AI 无法据此生成"
                description="请先在规则编辑器里补写「规则描述」再回来点「生成修复」，或直接在编辑器里手动修改 SWRL 表达式。" />
            )}
            <div style={{ marginTop: 12 }}>
              <Space wrap>
                <Select size="small" style={{ width: 300 }} placeholder="选择生成模型（默认系统配置）"
                  value={repairModelKey || undefined} allowClear
                  onChange={(v) => setRepairModelKey(v || '')}
                  options={providers.flatMap((p: any) => (p.models || []).filter((m: any) => !isEmbeddingModel(m)).map((m: any) => ({
                    label: `${p.name} / ${m.modelName || m.modelId}`,
                    value: `${p.id}::${m.modelId}`,
                  })))} />
                <Button size="small" type="primary" icon={<BulbOutlined />} loading={repairGenerating}
                  onClick={() => handleGenerateRepair()}>
                  {repairSwrl ? '重新生成' : '生成修复'}
                </Button>
              </Space>
            </div>
            {repairSwrl && (
              <div style={{ marginTop: 12 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>修复后的 SWRL（可手动微调）：</Text>
                <Input.TextArea rows={4} value={repairSwrl} onChange={(e) => setRepairSwrl(e.target.value)}
                  style={{ fontFamily: 'monospace', fontSize: 12, marginTop: 4 }} />
                {repairValidation?.passed === false && (
                  <Alert type="warning" showIcon style={{ marginTop: 8 }}
                    message="生成结果未通过自检"
                    description={(repairValidation.errors || []).slice(0, 5).join('；')} />
                )}
              </div>
            )}
          </div>
        )}
      </Modal>
    </div>
  );
};

export default LogicRulesView;
