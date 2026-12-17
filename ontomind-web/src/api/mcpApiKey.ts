import client from './client';
import type { ApiResponse, PageResult } from '@/types';

/**
 * MCP API Key 管理 API
 */

export interface McpApiKey {
  id: string;
  name: string;
  keyPrefix: string;
  enabled: boolean;
  lastUsedAt: string | null;
  createdBy: string;
  createdAt: string;
}

export interface McpApiKeyCreateResult extends McpApiKey {
  fullKey: string;
}

/** 获取 API Key 列表 */
export async function getApiKeys(params: {
  page?: number;
  size?: number;
  sortBy?: string;
  sortDir?: string;
}): Promise<PageResult<McpApiKey>> {
  const res = await client.get<ApiResponse<PageResult<McpApiKey>>>('/mcp/api-keys', { params });
  return res.data;
}

/** 生成新的 API Key（返回完整 Key，仅此一次） */
export async function createApiKey(data: { name: string }): Promise<McpApiKeyCreateResult> {
  const res = await client.post<ApiResponse<McpApiKeyCreateResult>>('/mcp/api-keys', data);
  return res.data;
}

/** 切换启用/停用 */
export async function toggleApiKey(id: string): Promise<McpApiKey> {
  const res = await client.put<ApiResponse<McpApiKey>>(`/mcp/api-keys/${id}/toggle`);
  return res.data;
}

/** 解密并获取完整 Key（管理员复制） */
export async function revealApiKey(id: string): Promise<{ fullKey: string }> {
  const res = await client.get<ApiResponse<{ fullKey: string }>>(`/mcp/api-keys/${id}/reveal`);
  return res.data;
}

/** 删除 API Key */
export async function deleteApiKey(id: string): Promise<void> {
  await client.delete(`/mcp/api-keys/${id}`);
}

/** 批量删除 API Key */
export async function batchDeleteApiKeys(ids: string[]): Promise<{
  total: number;
  deleted: number;
  failed: number;
  errors: { id: string; error: string }[];
}> {
  const res: any = await client.delete('/mcp/api-keys/batch', { data: ids });
  return res.data;
}

// ========== MCP 服务通用工具 ==========

/** MCP 健康检查（不经过 /api/v1 前缀，用 fetch 直连） */
export async function checkMcpHealth(): Promise<{ status: string; protocolVersion: string; serverName: string }> {
  const resp = await fetch('/ontomind/mcp/health');
  if (!resp.ok) throw new Error(`Health check failed: ${resp.status}`);
  return resp.json();
}

/** MCP 工具调用（走 /mcp JSON-RPC 端点，需传 API Key 认证） */
export async function callMcpTool(
  name: string,
  args: Record<string, any>,
  apiKey?: string,
): Promise<any> {
  // 与远端 workbuddy 等外部工具走同一个 /mcp 端点，保持测试一致性
  const headers: Record<string, string> = { 'Content-Type': 'application/json' };
  if (apiKey) {
    headers['X-API-Key'] = apiKey;
  }
  const controller = new AbortController();
  const timeoutId = setTimeout(() => controller.abort(), 120_000);
  try {
    const resp = await fetch('/ontomind/mcp', {
      method: 'POST',
      headers,
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: Date.now(),
        method: 'tools/call',
        params: { name, arguments: args },
      }),
      signal: controller.signal,
    });
    if (!resp.ok) {
      const errText = await resp.text().catch(() => '');
      throw new Error(`MCP 调用失败 (${resp.status}): ${errText}`);
    }
    return await resp.json();
  } catch (e: any) {
    if (e.name === 'AbortError') {
      throw new Error('MCP 调用超时（120秒）');
    }
    throw e;
  } finally {
    clearTimeout(timeoutId);
  }
}

/** MCP 工具调用（管理端接口，通过 JWT 鉴权，用于页面初始化加载本体列表等场景） */
export async function callMcpToolAdmin(
  name: string,
  args: Record<string, any>,
): Promise<any> {
  // 通过管理端接口调用，绕过 McpApiKeyFilter，使用 JWT 鉴权
  // 仅用于管理页面内部操作（如加载本体列表），在线测试用 callMcpTool 走 /mcp
  const res: any = await client.post('/mcp/api-keys/test-tool', { name, arguments: args });
  const toolResponse = res?.data || res;
  return {
    result: {
      content: toolResponse?.content || [{ text: '无返回内容' }],
      error: toolResponse?.error ? toolResponse?.content?.[0]?.text : undefined,
    },
  };
}
