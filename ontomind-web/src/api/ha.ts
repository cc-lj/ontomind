import client from './client';
import type { ApiResponse } from '@/types';

/**
 * 主备管理（server active-passive，设计 §6.4.1）
 */

/** 主备状态（GET /ha/status） */
export interface HaStatus {
  role: string;                       // primary / standby / unknown
  active: string;                     // "true" / "false"
  /** TDB2 锁状态：key=租户目录（root 表示根目录），value=held（持有）/ stale（残留） */
  tdb2Lock: Record<string, 'held' | 'stale'>;
  ready: boolean;
  timestamp: string;
}

/** 切换历史条目（GET /ha/failover/history） */
export interface HaFailoverHistory {
  id: string;
  triggerType: string;                // MANUAL（预留 AUTO）
  triggeredBy?: string | null;
  fromRole?: string | null;
  toRole?: string | null;
  status: 'REQUESTED' | 'COMPLETED' | 'FAILED';
  requestNonce?: string | null;
  message?: string | null;
  createdAt: string;
  completedAt?: string | null;
  /** 切换耗时（秒），未完成时为 null */
  durationSeconds?: number | null;
}

/** 手动切换确认（POST /ha/failover） */
export interface HaFailoverAck {
  nonce: string;
  message: string;
  submittedAt: string;
}

/** 查询主备状态。silent=true 时轮询失败不弹全局错误（切主期间请求会短暂失败）。 */
export async function getHaStatus(silent = false): Promise<HaStatus> {
  const res = await client.get<ApiResponse<HaStatus>>('/ha/status', { skipErrorToast: silent } as any);
  return res.data;
}

/** 手动切换主备（提交后由 failover 控制器翻转，轮询 /ha/status 或 /ha/failover/history 看结果） */
export async function triggerHaFailover(): Promise<HaFailoverAck> {
  const res = await client.post<ApiResponse<HaFailoverAck>>('/ha/failover');
  return res.data;
}

/** 切换历史（最近 limit 次，按时间倒序） */
export async function getHaFailoverHistory(limit = 20, silent = false): Promise<HaFailoverHistory[]> {
  const res = await client.get<ApiResponse<HaFailoverHistory[]>>('/ha/failover/history', {
    params: { limit },
    skipErrorToast: silent,
  } as any);
  return res.data;
}
