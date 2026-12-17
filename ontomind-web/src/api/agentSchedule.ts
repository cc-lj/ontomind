import client from './client';
import type { ApiResponse } from '@/types';

export interface AgentScheduleTaskDto {
  id: string;
  username: string;
  name: string;
  executionCount: 'single' | 'multiple';
  frequency?: 'hourly' | 'daily' | 'weekly' | 'monthly';
  hourInterval?: number;
  weeklyDay?: number;
  monthlyDay?: number;
  executionTime: string;
  command?: string;
  model?: string;
  ontologyNames?: string;
  webhookUrl?: string;
  lastResult?: string;
  sessionId?: string;
  status: 'active' | 'paused' | 'completed' | 'running';
  runCount: number;
  nextRun?: string;
  lastRun?: string;
  createdAt: string;
  updatedAt?: string;
}

export interface CreateScheduleTaskInput {
  name: string;
  executionCount: 'single' | 'multiple';
  frequency?: 'hourly' | 'daily' | 'weekly' | 'monthly';
  hourInterval?: number;
  weeklyDay?: number;
  monthlyDay?: number;
  executionTime: string;
  command?: string;
  model?: string;
  ontologyNames?: string;
  webhookUrl?: string;
  status?: string;
  nextRun?: string;
}

export interface UpdateScheduleTaskInput {
  name?: string;
  executionCount?: 'single' | 'multiple';
  frequency?: 'hourly' | 'daily' | 'weekly' | 'monthly';
  hourInterval?: number;
  weeklyDay?: number;
  monthlyDay?: number;
  executionTime?: string;
  command?: string;
  model?: string;
  ontologyNames?: string;
  webhookUrl?: string;
  status?: string;
  nextRun?: string;
  lastRun?: string;
  runCount?: number;
}

/** 获取当前用户所有定时任务 */
export async function listScheduleTasks(): Promise<AgentScheduleTaskDto[]> {
  const res = await client.get<ApiResponse<AgentScheduleTaskDto[]>>('/agent-schedules');
  return res.data;
}

/** 创建定时任务 */
export async function createScheduleTask(data: CreateScheduleTaskInput): Promise<AgentScheduleTaskDto> {
  const res = await client.post<ApiResponse<AgentScheduleTaskDto>>('/agent-schedules', data);
  return res.data;
}

/** 更新定时任务 */
export async function updateScheduleTask(id: string, data: UpdateScheduleTaskInput): Promise<AgentScheduleTaskDto> {
  const res = await client.put<ApiResponse<AgentScheduleTaskDto>>(`/agent-schedules/${id}`, data);
  return res.data;
}

/** 删除定时任务 */
export async function deleteScheduleTask(id: string): Promise<void> {
  await client.delete(`/agent-schedules/${id}`);
}

/** 立即执行定时任务（服务端执行，结果异步推送 webhook） */
export async function runScheduleTask(id: string): Promise<void> {
  await client.post(`/agent-schedules/${id}/run`);
}

/** 停止定时任务（置为 paused，不再按计划执行） */
export async function pauseScheduleTask(id: string): Promise<AgentScheduleTaskDto> {
  const res = await client.post<ApiResponse<AgentScheduleTaskDto>>(`/agent-schedules/${id}/pause`);
  return res.data;
}

/** 启动定时任务（置为 active 并重算下次执行时间） */
export async function resumeScheduleTask(id: string): Promise<AgentScheduleTaskDto> {
  const res = await client.post<ApiResponse<AgentScheduleTaskDto>>(`/agent-schedules/${id}/resume`);
  return res.data;
}

/** 批量删除定时任务（服务端按用户名隔离 + 级联清理输出会话） */
export async function batchDeleteScheduleTasks(ids: string[]): Promise<void> {
  await client.post('/agent-schedules/batch-delete', { ids });
}

/** 定时任务输出窗口的消息（执行指令 + 执行结果，按时间升序） */
export interface ScheduleMessageDto {
  id: string;
  role: string;
  content: string;
  createdAt?: string;
}

/** 获取定时任务专有输出窗口的执行对话 */
export async function getScheduleMessages(id: string): Promise<ScheduleMessageDto[]> {
  const res = await client.get<ApiResponse<ScheduleMessageDto[]>>(`/agent-schedules/${id}/messages`);
  return res.data;
}

/** 清空任务输出历史（删除输出会话全部消息，保留会话本身） */
export async function clearScheduleMessages(id: string): Promise<void> {
  await client.delete(`/agent-schedules/${id}/messages`);
}

/** 删除任务输出窗口的单条执行记录 */
export async function deleteScheduleMessage(id: string, messageId: string): Promise<void> {
  await client.delete(`/agent-schedules/${id}/messages/${messageId}`);
}

/** 批量删除任务输出窗口中选中的多条执行记录 */
export async function batchDeleteScheduleMessages(id: string, messageIds: string[]): Promise<void> {
  await client.post(`/agent-schedules/${id}/messages/batch-delete`, { ids: messageIds });
}
