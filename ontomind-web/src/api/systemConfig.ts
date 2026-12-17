import client from './client';
import type { ApiResponse } from '@/types';

/**
 * 系统配置（后台可编辑的 key-value 参数）
 */

export interface SystemConfigItem {
  configKey: string;
  configValue: string;
  description?: string;
  updatedAt?: string;
}

/** 获取全部配置项 */
export async function getSystemConfigs(): Promise<SystemConfigItem[]> {
  const res = await client.get<ApiResponse<SystemConfigItem[]>>('/system-configs');
  return res.data;
}

/** 批量保存配置项（key -> value） */
export async function updateSystemConfigs(entries: Record<string, string>): Promise<void> {
  await client.put('/system-configs', entries);
}

/** TDB2 压缩整理状态与上次结果 */
export interface Tdb2CompactStatus {
  running: boolean;
  everRun: boolean;
  lastStartedAt?: string;
  lastFinishedAt?: string;
  lastSuccess: boolean;
  lastError?: string;
  skippedReason?: string;
  lastDurationMs: number;
  sizeBeforeBytes: number;
  sizeAfterBytes: number;
  targets?: string[];
  logs?: string[];
  currentStep?: string;
  currentTargetIndex?: number;
  totalTargets?: number;
  currentTarget?: string;
}

/** 手动触发 TDB2 压缩整理（异步，返回是否受理） */
export async function runTdb2Compact(): Promise<{ accepted: boolean; reason?: string }> {
  const res = await client.post<ApiResponse<{ accepted: boolean; reason?: string }>>('/system/tdb2/compact');
  return res.data;
}

/** 查询 TDB2 压缩整理状态与上次结果 */
export async function getTdb2CompactStatus(): Promise<Tdb2CompactStatus> {
  const res = await client.get<ApiResponse<Tdb2CompactStatus>>('/system/tdb2/compact/status');
  return res.data;
}

/** 批量装载「0=自动」参数在当前宿主机/容器下的估算值（只读快照，供系统配置页展示） */
export interface Tdb2BulkLoadAutoValues {
  containerLimitGb?: number;
  cgroupMaxHeapGb?: number;
  memAvailableGb?: number;
  mainHeapMaxGb?: number;
  autoSingleLoadHeapGb?: number;
  effectiveSingleLoadHeapGb?: number;
  /** 空闲时大任务车道实际预计授予的堆（已扣小任务车道预留），最接近装载日志里的 -Xmx */
  estimatedGrantGb?: number;
  autoNodeBudgetGb?: number;
  autoGenReserveGb?: number;
  autoMemoryReserveGb?: number;
  basicBytesPerTriple?: number;
}

export async function getTdb2BulkLoadAutoValues(): Promise<Tdb2BulkLoadAutoValues> {
  const res = await client.get<ApiResponse<Tdb2BulkLoadAutoValues>>('/system/tdb2/bulk-load/auto-values');
  return res.data;
}
