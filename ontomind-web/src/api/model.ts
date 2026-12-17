import client from './client';
import type {
  ModelProvider,
  CreateModelProviderRequest,
  ModelConfig,
  CreateModelConfigRequest,
  ApiResponse,
} from '@/types';

/**
 * 模型管理 API
 */

/** 获取所有模型供应商 */
export async function getProviderList(): Promise<ModelProvider[]> {
  const res = await client.get<ApiResponse<ModelProvider[]>>('/model-providers');
  return res.data;
}

/** 获取所有启用的供应商（对外提供服务） */
export async function getActiveProviders(): Promise<ModelProvider[]> {
  const res = await client.get<ApiResponse<ModelProvider[]>>('/model-providers/active');
  return res.data;
}

/** 创建模型供应商 */
export async function createProvider(data: CreateModelProviderRequest): Promise<ModelProvider> {
  const res = await client.post<ApiResponse<ModelProvider>>('/model-providers', data);
  return res.data;
}

/** 更新模型供应商 */
export async function updateProvider(id: string, data: Partial<CreateModelProviderRequest>): Promise<ModelProvider> {
  const res = await client.put<ApiResponse<ModelProvider>>(`/model-providers/${id}`, data);
  return res.data;
}

/** 删除模型供应商 */
export async function deleteProvider(id: string): Promise<void> {
  await client.delete(`/model-providers/${id}`);
}

/** 批量删除模型供应商 */
export async function batchDeleteProviders(ids: string[]): Promise<void> {
  await client.post('/model-providers/batch-delete', ids);
}

/** 测试模型供应商连接 */
export async function testProviderConnection(id: string): Promise<{ success: boolean; message: string }> {
  const res = await client.post<ApiResponse<{ success: boolean; message: string }>>(`/model-providers/${id}/test`);
  return res.data;
}

/** 获取供应商详情（含 apiKey，仅用于在线测试等需要真实 Key 的场景） */
export async function getProviderById(id: string): Promise<ModelProvider> {
  const res = await client.get<ApiResponse<ModelProvider>>(`/model-providers/${id}`);
  return res.data;
}

/** 获取供应商下的模型列表 */
export async function getProviderModels(providerId: string): Promise<ModelConfig[]> {
  const res = await client.get<ApiResponse<ModelConfig[]>>(`/model-providers/${providerId}/models`);
  return res.data;
}

/** 添加模型配置 */
export async function createModelConfig(data: CreateModelConfigRequest): Promise<ModelConfig> {
  const res = await client.post<ApiResponse<ModelConfig>>('/model-configs', data);
  return res.data;
}

/** 更新模型配置 */
export async function updateModelConfig(id: string, data: Partial<CreateModelConfigRequest>): Promise<ModelConfig> {
  const res = await client.put<ApiResponse<ModelConfig>>(`/model-configs/${id}`, data);
  return res.data;
}

/** 删除模型配置 */
export async function deleteModelConfig(id: string): Promise<void> {
  await client.delete(`/model-configs/${id}`);
}

/** 批量删除模型配置 */
export async function batchDeleteModelConfigs(ids: string[]): Promise<void> {
  await client.post('/model-configs/batch-delete', ids);
}

/** 代理 Chat Completions 请求（后端转发，避免浏览器 CORS 限制） */
export async function proxyChat(params: {
  apiUrl: string;
  apiKey: string;
  model: string;
  messages: { role: string; content: string }[];
  temperature?: number;
  max_tokens?: number;
  reasoning_effort?: string | null;
  thinkingEnabled?: boolean;
  providerType?: string;
  authScheme?: string;
  ignoreSslErrors?: boolean;
}): Promise<any> {
  const res: any = await client.post('/model-providers/proxy-chat', params);
  // res 是 Result 对象: { code, message, data }
  if (res.code && res.code !== 200) {
    throw new Error(res.message || '代理请求失败');
  }
  return res.data;
}
