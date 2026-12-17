import client from './client';
import type { ApiResponse, PageResult } from '@/types';

/**
 * 本体智能体对外服务 API Token 管理 API
 * 每个账号自管理：仅操作当前登录账号名下的 Token
 */

export interface AgentApiToken {
  id: string;
  name: string;
  keyPrefix: string;
  enabled: boolean;
  lastUsedAt: string | null;
  username: string;
  createdAt: string;
  updatedAt: string;
}

export interface AgentApiTokenCreateResult extends AgentApiToken {
  fullToken: string;
}

/** 获取当前账号的 Token 列表 */
export async function getAgentTokens(params: {
  page?: number;
  size?: number;
}): Promise<PageResult<AgentApiToken>> {
  const res = await client.get<ApiResponse<PageResult<AgentApiToken>>>('/agent/api-tokens', { params });
  return res.data;
}

/** 生成新的 API Token（返回完整 Token，仅此一次） */
export async function createAgentToken(data: { name: string }): Promise<AgentApiTokenCreateResult> {
  const res = await client.post<ApiResponse<AgentApiTokenCreateResult>>('/agent/api-tokens', data);
  return res.data;
}

/** 切换启用/停用 */
export async function toggleAgentToken(id: string): Promise<AgentApiToken> {
  const res = await client.put<ApiResponse<AgentApiToken>>(`/agent/api-tokens/${id}/toggle`);
  return res.data;
}

/** 删除 Token */
export async function deleteAgentToken(id: string): Promise<void> {
  await client.delete(`/agent/api-tokens/${id}`);
}

/** 解密并获取完整 Token（复制用） */
export async function revealAgentToken(id: string): Promise<{ fullToken: string }> {
  const res = await client.get<ApiResponse<{ fullToken: string }>>(`/agent/api-tokens/${id}/reveal`);
  return res.data;
}
