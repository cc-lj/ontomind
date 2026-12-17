import client from './client';
import type { ApiResponse, PageResult } from '@/types';

/**
 * Notebook chat/git 对外服务 API Token 管理 API
 * 每个账号自管理：仅操作当前登录账号名下的 Token（scope=NOTEBOOK，与本体智能体 ontoagent_ 隔离）
 */

export interface NotebookApiToken {
  id: string;
  name: string;
  keyPrefix: string;
  enabled: boolean;
  lastUsedAt: string | null;
  username: string;
  createdAt: string;
  updatedAt: string;
}

export interface NotebookApiTokenCreateResult extends NotebookApiToken {
  fullToken: string;
}

/** 获取当前账号的 Notebook Token 列表 */
export async function getNotebookTokens(params: {
  page?: number;
  size?: number;
}): Promise<PageResult<NotebookApiToken>> {
  const res = await client.get<ApiResponse<PageResult<NotebookApiToken>>>('/notebook/api-tokens', { params });
  return res.data;
}

/** 生成新的 Notebook API Token（返回完整 Token，仅此一次） */
export async function createNotebookToken(data: { name: string }): Promise<NotebookApiTokenCreateResult> {
  const res = await client.post<ApiResponse<NotebookApiTokenCreateResult>>('/notebook/api-tokens', data);
  return res.data;
}

/** 切换启用/停用 */
export async function toggleNotebookToken(id: string): Promise<NotebookApiToken> {
  const res = await client.put<ApiResponse<NotebookApiToken>>(`/notebook/api-tokens/${id}/toggle`);
  return res.data;
}

/** 删除 Token */
export async function deleteNotebookToken(id: string): Promise<void> {
  await client.delete(`/notebook/api-tokens/${id}`);
}

/** 解密并获取完整 Token（复制用） */
export async function revealNotebookToken(id: string): Promise<{ fullToken: string }> {
  const res = await client.get<ApiResponse<{ fullToken: string }>>(`/notebook/api-tokens/${id}/reveal`);
  return res.data;
}
