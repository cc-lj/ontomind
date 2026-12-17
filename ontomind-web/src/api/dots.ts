import client from './client';
import { getToken, isAdmin } from '@/utils/auth';
import type { PageResult } from '@/types';
import { getUserStats } from './user';
import { getDataSourceList } from './datasource';
import { getOntologyList } from './ontology';
import { listTenants, listPipelineTasks } from './instantiation';
import { getBuildTaskList } from './buildTask';
import { getMdpJobs } from './mdp';
import { listScheduleTasks, type AgentScheduleTaskDto } from './agentSchedule';

const AGENT_API_BASE = '/ontomind/agent';

const hermesHeaders = (extra?: Record<string, string>): Record<string, string> => {
  const token = getToken();
  const headers: Record<string, string> = { ...(extra || {}) };
  if (token) headers['Authorization'] = `Bearer ${token}`;
  return headers;
};

// ============================================================
// 健康度
// ============================================================

export interface HealthInfo {
  status: string;
  version: string;
  message: string;
  service: string;
  timestamp: string;
}

/** 平台健康状态（/api/v1/health）。失败静默，前端兜底显示「未知」。 */
export async function fetchHealth(): Promise<HealthInfo> {
  const res: any = await client.get('/health', { skipErrorToast: true } as any);
  return res?.data || res || {};
}

// ============================================================
// 系统统计（前端并行聚合已有接口，任一失败按 0 兜底）
// ============================================================

export interface JobStats {
  total: number;
  running: number;
  failed: number;
}

export interface SystemStats {
  users: number;
  onlineUsers: number;
  dataSources: number;
  ontologies: number;
  tenants: number;
  instances: number;
  files: number;
  skills: number;
  builds: JobStats;
  pipelines: JobStats;
  mdpJobs: JobStats;
}

const emptyJobStats = (): JobStats => ({ total: 0, running: 0, failed: 0 });

/** 流水线「运行中」状态集合 */
const PIPELINE_RUNNING = ['init', 'mapping_generated', 'mapping_confirmed', 'ttl_generated', 'reasoning'];

/** 本体实例统计（/instances/stats，只返回计数，不拉全量实例，避免大库把浏览器撑爆） */
export async function fetchInstanceStats(): Promise<{ tenantCount: number; totalCount: number }> {
  try {
    const res: any = await client.get('/instances/stats', { skipErrorToast: true } as any);
    const data = res?.data ?? res ?? {};
    return { tenantCount: data.tenantCount || 0, totalCount: data.totalCount || 0 };
  } catch {
    return { tenantCount: 0, totalCount: 0 };
  }
}

/**
 * 「文件」数量：统计全部文件，仅排除内部产物文件夹（决策归档/系统备份/AI生成文件）；
 * agent-chat/notebook/agent-skills 生成文件也计入。
 * 后端提供轻量计数接口，避免拉全量文件列表撑爆内存。
 */
export async function fetchFileCount(): Promise<number> {
  try {
    const res: any = await client.get('/file-uploads/count', { skipErrorToast: true } as any);
    const data = res?.data ?? res ?? {};
    return data.count || 0;
  } catch {
    return 0;
  }
}

export async function fetchSystemStats(): Promise<SystemStats> {
  const results = await Promise.allSettled([
    // /users/stats 是 admin 专属接口，非 admin 直接兜底 0，不发注定 403 的请求
    isAdmin() ? getUserStats(true) : Promise.resolve({ total: 0, online: 0, offline: 0 }),
    getDataSourceList({ page: 0, size: 1000 }),
    getOntologyList(),
    listTenants(),
    fetchInstanceStats(),
    fetchFileCount(),
    getBuildTaskList({ page: 0, size: 1, status: 'failed' }),
    getBuildTaskList({ page: 0, size: 1, status: 'running' }),
    getBuildTaskList({ page: 0, size: 1 }),
    listPipelineTasks({ page: 0, size: 500 }),
    getMdpJobs(),
    // 技能数量（Hermes 服务，8s 超时，失败记 0）
    (async (): Promise<number> => {
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), 8000);
      try {
        const r = await fetch(`${AGENT_API_BASE}/hermes/skills`, {
          signal: controller.signal,
          headers: hermesHeaders(),
        });
        if (!r.ok) return 0;
        const data = await r.json();
        return Array.isArray(data) ? data.length : 0;
      } catch {
        return 0;
      } finally {
        clearTimeout(timer);
      }
    })(),
  ]);

  const ok = <T>(r: PromiseSettledResult<T>, fallback: T): T =>
    r.status === 'fulfilled' ? r.value : fallback;

  const userStats = ok(results[0], { total: 0, online: 0, offline: 0 });
  const dsList = ok(results[1], [] as any);
  const ontologies = ok(results[2], [] as any[]);
  const tenants = ok(results[3], [] as any[]);
  // 实例总数改用 /instances/stats 计数（排除 default 系统租户），不再拉全量实例
  const instanceStats = ok(results[4], { tenantCount: 0, totalCount: 0 });
  const instances = instanceStats.totalCount;
  // 「文件」改为后端轻量计数接口（排除系统产物文件夹），不再拉全量文件
  const files = ok(results[5], 0);
  const buildsFailed = ok(results[6], { totalElements: 0 } as any);
  const buildsRunning = ok(results[7], { totalElements: 0 } as any);
  const buildsAll = ok(results[8], { totalElements: 0 } as any);
  const pipelinePage = ok(results[9], { content: [], totalElements: 0 } as any);
  const mdpRes = ok(results[10], {} as any);
  const skills = ok(results[11], 0);

  // MDP 服务用独立 axios（无响应拦截器），数据在 res.data.data
  const mdpList: any[] = Array.isArray((mdpRes as any)?.data)
    ? (mdpRes as any).data
    : ((mdpRes as any)?.data?.data || []);

  const pipelineList: any[] = pipelinePage.content || [];
  const pipelineFailed = pipelineList.filter(t => t.status === 'failed' || t.status === 'rolled_back').length;
  const pipelineRunning = pipelineList.filter(t => PIPELINE_RUNNING.includes(t.status)).length;

  return {
    users: userStats.total || 0,
    onlineUsers: userStats.online || 0,
    dataSources: Array.isArray(dsList) ? dsList.length : 0,
    ontologies: ontologies.length,
    tenants: tenants.length,
    instances,
    files,
    skills,
    builds: {
      total: buildsAll.totalElements || 0,
      running: buildsRunning.totalElements || 0,
      failed: buildsFailed.totalElements || 0,
    },
    pipelines: {
      total: pipelinePage.totalElements || 0,
      running: pipelineRunning,
      failed: pipelineFailed,
    },
    mdpJobs: {
      total: mdpList.length,
      running: mdpList.filter(j => j.status === 'running').length,
      failed: mdpList.filter(j => j.status === 'failed').length,
    },
  };
}

// ============================================================
// 日志告警（平台级共享）
//   - 系统类：各 docker 容器/镜像日志中的关键告警（ERROR/WARN/Exception）
//   - 作业类：本体构建 / 实例化流水线 / 多模计算任务执行异常
// ============================================================

export interface AlertCard {
  id: string;
  source: 'pipeline' | 'mdp';
  sourceLabel: string;
  title: string;
  detail: string;
  severity: 'error' | 'warning';
  time: string;
  link: string;
}

/** 系统类告警：单个 docker 容器/镜像的关键日志行 */
export interface ContainerLogAlert {
  container: string;
  image: string;
  lines: {
    id?: string;
    level: 'error' | 'warning';
    status?: 'active' | 'resolved';
    message: string;
    reason?: string;
    /** AI 分析：一句话告警标题 */
    aiTitle?: string;
    /** AI 分析：告警描述与影响 */
    aiSummary?: string;
    /** AI 分析：处理建议 */
    aiSuggestion?: string;
    time?: string;
  }[];
}

/** 系统类告警：读取各 docker 容器日志中的关键行（/api/v1/monitor/container-alerts） */
export async function fetchContainerAlerts(): Promise<ContainerLogAlert[]> {
  try {
    const res: any = await client.get('/monitor/container-alerts', { skipErrorToast: true } as any);
    const data = res?.data ?? res;
    return Array.isArray(data) ? data : [];
  } catch {
    return [];
  }
}

export interface ContainerAlertCounts {
  activeCount: number;
  resolvedCount: number;
}

/** 系统类告警总数（active/resolved，不截断），供「发现异常/已消解」展示准确数字 */
export async function fetchContainerAlertCounts(): Promise<ContainerAlertCounts> {
  try {
    const res: any = await client.get('/monitor/container-alerts/count', { skipErrorToast: true } as any);
    const data = res?.data ?? res ?? {};
    return { activeCount: data.activeCount || 0, resolvedCount: data.resolvedCount || 0 };
  } catch {
    return { activeCount: 0, resolvedCount: 0 };
  }
}

// ============================================================
// 系统资源监控（CPU / 内存 / 磁盘 / 网络 IO，平台级共享）
// ============================================================

export interface SystemResources {
  cpu?: { load1?: number; load5?: number; load15?: number; usagePercent?: number };
  memory?: { totalBytes?: number; usedBytes?: number; availableBytes?: number; usagePercent?: number };
  disk?: { filesystem?: string; mount?: string; totalBytes?: number; usedBytes?: number; availableBytes?: number; usagePercent?: number }[];
  network?: { rxBytes?: number; txBytes?: number; rxRate?: number; txRate?: number };
}

/** 系统资源监控（/api/v1/monitor/system-resources）。失败静默，前端兜底隐藏该区块。 */
export async function fetchSystemResources(): Promise<SystemResources | null> {
  try {
    const res: any = await client.get('/monitor/system-resources', { skipErrorToast: true } as any);
    const data = res?.data ?? res;
    return data && typeof data === 'object' ? (data as SystemResources) : null;
  } catch {
    return null;
  }
}

/** 字节数人性化显示 */
export function formatBytes(bytes?: number): string {
  if (!bytes || bytes <= 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
  let i = 0;
  let v = bytes;
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v.toFixed(v >= 100 || i === 0 ? 0 : 1)} ${units[i]}`;
}

export async function fetchAlerts(): Promise<AlertCard[]> {
  const alerts: AlertCard[] = [];

  const [pipelines, mdp] = await Promise.allSettled([
    listPipelineTasks({ page: 0, size: 100 }),
    getMdpJobs(),
  ]);

  if (pipelines.status === 'fulfilled') {
    for (const t of pipelines.value?.content || []) {
      if (t.status !== 'failed' && t.status !== 'rolled_back') continue;
      const lastLog = [...(t.executionLogs || [])].reverse().find(l => l?.errorMessage);
      alerts.push({
        id: `pipeline_${t.id}`,
        source: 'pipeline',
        sourceLabel: '实例化流水线',
        title: t.name || t.id,
        detail: lastLog?.errorMessage || '流水线任务执行失败',
        severity: 'error',
        time: t.updatedAt || t.createdAt || '',
        link: '/instantiation/pipeline',
      });
    }
  }

  if (mdp.status === 'fulfilled') {
    const res = mdp.value as any;
    const list: any[] = Array.isArray(res?.data)
      ? res.data
      : (res?.data?.data || []);
    for (const j of list) {
      if (j.status !== 'failed') continue;
      alerts.push({
        id: `mdp_${j.id}`,
        source: 'mdp',
        sourceLabel: '多模计算任务',
        title: j.name || j.id,
        detail: '多模计算任务执行失败',
        severity: 'error',
        time: j.created_at || '',
        link: '/mdp/jobs',
      });
    }
  }

  return alerts.sort((a, b) => new Date(b.time || 0).getTime() - new Date(a.time || 0).getTime());
}

// ============================================================
// 历史日志告警（统一接口 /api/v1/monitor/alerts：容器 + 作业类）
// ============================================================

export interface AlertHistoryItem {
  id: string;
  category: 'container' | 'build' | 'pipeline';
  name: string;
  description: string;
  logDetail: string;
  suggestion: string;
  status: 'active' | 'resolved';
  sourceId: string;
  link: string | null;
  occurredAt: string;
}

export interface AlertTrendPoint {
  date: string;
  count: number;
}

/** 历史告警分页列表（容器 + 构建/流水线合并，支持分类/状态/关键字过滤） */
export async function fetchAlertHistory(params: {
  page?: number;
  size?: number;
  status?: string;
  category?: string;
  keyword?: string;
}): Promise<PageResult<AlertHistoryItem>> {
  const empty: PageResult<AlertHistoryItem> = {
    content: [], totalElements: 0, totalPages: 0, number: params.page || 0, size: params.size || 20,
  };
  try {
    const res: any = await client.get('/monitor/alerts/history', { params, skipErrorToast: true } as any);
    const data = res?.data ?? res;
    return data && typeof data === 'object' ? (data as PageResult<AlertHistoryItem>) : empty;
  } catch {
    return empty;
  }
}

/** 每日告警数趋势（近 N 天，后端零填充） */
export async function fetchAlertTrend(days = 30): Promise<AlertTrendPoint[]> {
  try {
    const res: any = await client.get('/monitor/alerts/trend', { params: { days }, skipErrorToast: true } as any);
    const data = res?.data ?? res;
    return Array.isArray(data) ? data : [];
  } catch {
    return [];
  }
}

/** 删除告警（软删除，扫描器不再重建） */
export async function deleteAlert(category: string, id: string): Promise<void> {
  await client.delete(`/monitor/alerts/${category}/${id}`);
}

/** 手工恢复（置为已恢复并打上手工恢复标记） */
export async function resolveAlert(category: string, id: string): Promise<void> {
  await client.put(`/monitor/alerts/${category}/${id}/resolve`);
}

// ============================================================
// 待办提醒（个人定时任务，按用户隔离）
// ============================================================

export interface ScheduleTodo {
  id: string;
  name: string;
  status: AgentScheduleTaskDto['status'];
  /** 已到点（nextRun 已过期但未执行） */
  overdue: boolean;
  nextRun?: string;
  lastRun?: string;
}

/** 我的定时任务待办（来自 /agent-schedules，后端已按 username 隔离） */
export async function fetchScheduleTodos(): Promise<ScheduleTodo[]> {
  let tasks: AgentScheduleTaskDto[] = [];
  try {
    tasks = await listScheduleTasks();
  } catch {
    tasks = [];
  }
  const now = Date.now();
  return tasks
    .map(t => ({
      id: t.id,
      name: t.name,
      status: t.status,
      overdue: !!t.nextRun && new Date(t.nextRun).getTime() < now && t.status !== 'completed' && t.status !== 'paused',
      nextRun: t.nextRun,
      lastRun: t.lastRun,
    }))
    .sort((a, b) => {
      // 已到点优先，再按下次执行时间
      if (a.overdue !== b.overdue) return a.overdue ? -1 : 1;
      return new Date(a.nextRun || 0).getTime() - new Date(b.nextRun || 0).getTime();
    });
}

/** 定时任务数（用于「周期统计任务」区块） */
export async function fetchScheduleCount(): Promise<number> {
  try {
    const tasks = await listScheduleTasks();
    return tasks.length;
  } catch {
    return 0;
  }
}
