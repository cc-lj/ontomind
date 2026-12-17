import client from './client';
import type { ApiResponse, PageResult } from '@/types';

/**
 * 外部 MCP 服务管理 API
 */

export interface McpServer {
  id: string;
  name: string;
  type: 'http' | 'sse';
  url: string;
  headersJson: string;
  description: string;
  enabled: boolean;
  parallelToolCalls: boolean;
  /** 是否把调用方身份头透传给上游 MCP（仅可信内部服务开启） */
  forwardIdentity: boolean;
  schemaLoad: 'eager' | 'lazy';
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface McpServerPayload {
  name: string;
  type: 'http' | 'sse';
  url: string;
  headersJson?: string;
  description?: string;
  enabled?: boolean;
  parallelToolCalls?: boolean;
  forwardIdentity?: boolean;
  schemaLoad?: 'eager' | 'lazy';
}

export interface McpTestResult {
  ok: boolean;
  protocolVersion?: string;
  serverInfo?: { name: string; version: string };
  latencyMs?: number;
  error?: string;
}

export interface McpToolInfo {
  name: string;
  description: string;
  inputSchema: Record<string, any>;
}

/** 分页列表 */
export async function getMcpServers(params: {
  page?: number;
  size?: number;
  sortBy?: string;
  sortDir?: string;
}): Promise<PageResult<McpServer>> {
  const res = await client.get<ApiResponse<PageResult<McpServer>>>('/mcp/servers', { params });
  return res.data;
}

/** 「虚拟库 → 外部 MCP」下拉选择器列表项（无密钥字段，登录用户可调） */
export interface AvailableMcpServer {
  id: string;
  name: string;
  type: string;
  schemaLoad: 'eager' | 'lazy';
}

/** 获取启用中且当前用户有权限的外部 MCP 服务精简列表（供 chat 下拉选择器） */
export async function getAvailableMcpServers(): Promise<AvailableMcpServer[]> {
  const res = await client.get<ApiResponse<AvailableMcpServer[]>>('/mcp/servers/available');
  return res.data;
}

/** 详情（完整 headersJson，编辑用） */
export async function getMcpServer(id: string): Promise<McpServer> {
  const res = await client.get<ApiResponse<McpServer>>(`/mcp/servers/${id}`);
  return res.data;
}

/** 创建 */
export async function createMcpServer(data: McpServerPayload): Promise<McpServer> {
  const res = await client.post<ApiResponse<McpServer>>('/mcp/servers', data);
  return res.data;
}

/** 更新 */
export async function updateMcpServer(id: string, data: McpServerPayload): Promise<McpServer> {
  const res = await client.put<ApiResponse<McpServer>>(`/mcp/servers/${id}`, data);
  return res.data;
}

/** 删除 */
export async function deleteMcpServer(id: string): Promise<void> {
  await client.delete(`/mcp/servers/${id}`);
}

/** 启用/停用 */
export async function toggleMcpServer(id: string): Promise<McpServer> {
  const res = await client.put<ApiResponse<McpServer>>(`/mcp/servers/${id}/toggle`);
  return res.data;
}

/** 连接测试 */
export async function testMcpServer(id: string): Promise<McpTestResult> {
  const res = await client.post<ApiResponse<McpTestResult>>(`/mcp/servers/${id}/test`);
  return res.data;
}

/** 查看工具列表 */
export async function listMcpServerTools(id: string): Promise<{ tools: McpToolInfo[] }> {
  const res = await client.post<ApiResponse<{ tools: McpToolInfo[] }>>(`/mcp/servers/${id}/tools`);
  return res.data;
}
