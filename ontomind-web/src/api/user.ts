import client from './client';
import type { User, CreateUserRequest, UpdateUserRequest, UserStats, ApiResponse, PageResult } from '@/types';

/**
 * 用户管理 API
 */

/** 获取用户列表 */
export async function getUsers(params: {
  keyword?: string;
  online?: boolean;
  page?: number;
  size?: number;
  sortBy?: string;
  sortDir?: string;
}): Promise<PageResult<User>> {
  const res = await client.get<ApiResponse<PageResult<User>>>('/users', { params });
  return res.data;
}

/** 获取用户统计数据（skipErrorToast=true 时失败静默，供非 admin 页面的统计兜底，避免弹「权限不足」） */
export async function getUserStats(skipErrorToast = false): Promise<UserStats> {
  const res = await client.get<ApiResponse<UserStats>>('/users/stats', { skipErrorToast } as any);
  return res.data;
}

/** 心跳上报（后台静默，失败不弹全局错误提示；401 仍会走重登跳转） */
export async function sendHeartbeat(): Promise<void> {
  await client.post('/users/heartbeat', null, { skipErrorToast: true } as any);
}

/** 获取用户详情 */
export async function getUserById(id: string): Promise<User> {
  const res = await client.get<ApiResponse<User>>(`/users/${id}`);
  return res.data;
}

/** 创建用户 */
export async function createUser(data: CreateUserRequest): Promise<User> {
  const res = await client.post<ApiResponse<User>>('/users', data);
  return res.data;
}

/** 更新用户 */
export async function updateUser(id: string, data: UpdateUserRequest): Promise<User> {
  const res = await client.put<ApiResponse<User>>(`/users/${id}`, data);
  return res.data;
}

/** 删除用户 */
export async function deleteUser(id: string): Promise<void> {
  await client.delete(`/users/${id}`);
}

/** 批量删除用户 */
export async function batchDeleteUsers(ids: string[]): Promise<void> {
  await client.post('/users/batch-delete', ids);
}

/** 重置密码 */
export async function resetPassword(id: string, newPassword: string): Promise<void> {
  await client.put(`/users/${id}/reset-password`, { newPassword });
}
