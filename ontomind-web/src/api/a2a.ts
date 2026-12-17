/**
 * A2A 服务 API 封装
 *
 * 注意：A2A 端点在 Agent 服务上，通过 nginx 代理:
 *   /ontomind/agent/a2a/*       → ontomind-agent:8000/agent/a2a/*
 *   /ontomind/.well-known/agent-card.json → ontomind-agent:8000/.well-known/agent-card.json
 * 不走 Java 后端的 /ontomind/api/v1/ 前缀
 */
import client from './client';

const A2A_BASE = '/ontomind/agent/a2a';
const WELLKNOWN_BASE = '/ontomind/.well-known';

// ── 类型定义 ──

export interface A2AServerConfig {
  host?: string;
  port?: number;
  rpc_path: string;
  card_path: string;
  protocol_version: string;
  signCard: boolean;
  agent: {
    name: string;
    version: string;
    description: string;
    url: string;
    documentationUrl?: string;
    provider: {
      organization: string;
      url: string;
      contactEmail?: string;
    };
    capabilities: {
      streaming: boolean;
      pushNotifications: boolean;
      extendedAgentCard: boolean;
    };
    defaultInputModes: string[];
    defaultOutputModes: string[];
  };
  security: {
    auth_method: 'bearer' | 'apiKey' | 'oauth2';
    bearer?: { token_endpoint: string; token_ttl: number };
    apiKey?: Record<string, unknown>;
    oauth2?: Record<string, unknown>;
    allowed_callers: string[];
  };
  publishedSkills: string[];
  publishedInstanceBases: string[];
  publishedDatasources: string[];
  publishedMcpServers: string[];
}

export interface A2AClientConfig {
  id: string;
  name: string;
  enabled: boolean;
  discovery: {
    mode: 'wellknown' | 'registry' | 'paste';
    cardUrl?: string;
    registryUrl?: string;
    cardJson?: Record<string, unknown>;
  };
  auth: {
    type: 'bearer' | 'apiKey' | 'oauth2';
    bearerToken?: string;
    apiKey?: string;
    tokenUrl?: string;
    clientId?: string;
    clientSecret?: string;
    scope?: string;
  };
  capabilities: {
    allowedSkills: string[];
    verifyCardSignature: boolean;
  };
  policy: {
    streaming: boolean;
    timeoutMs: number;
    retry: number;
    contextSharing: 'none' | 'session' | 'full';
  };
}

export interface A2AConfig {
  a2a: {
    enabled: boolean;
    protocol_version: string;
    server: A2AServerConfig;
    clients: A2AClientConfig[];
    policy: {
      maxConcurrency: number;
      heartbeatSec: number;
      taskTTL: number;
    };
  };
}

export interface A2ATask {
  id: string;
  contextId: string;
  status: string;
  streamActive: boolean;
  createdAt: string;
  updatedAt: string;
  error?: string;
}

export interface RemoteAgentCard {
  card: Record<string, unknown>;
  name: string;
  description: string;
  version: string;
  skills: Array<{
    id: string;
    name: string;
    description: string;
    tags: string[];
    inputModes: string[];
    outputModes: string[];
  }>;
  securitySchemes: Record<string, unknown>;
  capabilities: Record<string, unknown>;
}

/** 本体实例化库 */
export interface InstanceBase {
  id: string;
  name: string;
  tenantId: string;
  tenantName: string;
  graphUri: string;
  ontologyId: string;
  description: string;
}

// ── 内部工具 ──

async function a2aGet<T = unknown>(path: string, params?: Record<string, unknown>): Promise<T> {
  const url = new URL(`${A2A_BASE}${path}`, window.location.origin);
  if (params) {
    Object.entries(params).forEach(([k, v]) => {
      if (v !== undefined && v !== '') url.searchParams.set(k, String(v));
    });
  }
  const resp = await fetch(url.toString());
  if (!resp.ok) {
    const detail = await resp.text();
    throw new Error(`A2A API error ${resp.status}: ${detail}`);
  }
  return resp.json();
}

async function a2aPost<T = unknown>(path: string, body?: unknown): Promise<T> {
  const resp = await fetch(`${A2A_BASE}${path}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (!resp.ok) {
    const detail = await resp.text();
    throw new Error(`A2A API error ${resp.status}: ${detail}`);
  }
  return resp.json();
}

async function a2aPut<T = unknown>(path: string, body?: unknown): Promise<T> {
  const resp = await fetch(`${A2A_BASE}${path}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (!resp.ok) {
    const detail = await resp.text();
    throw new Error(`A2A API error ${resp.status}: ${detail}`);
  }
  return resp.json();
}

// ── API 方法 ──

/** 获取完整 A2A 配置 */
export async function getA2AConfig(): Promise<A2AConfig> {
  return a2aGet<A2AConfig>('/config');
}

/** 更新 A2A 配置 */
export async function updateA2AConfig(config: A2AConfig): Promise<void> {
  await a2aPut('/config', config);
}

/** 获取 Agent Card — 走顶层 well-known 路径 */
export async function getAgentCard(preview = false): Promise<Record<string, unknown>> {
  let url = '/ontomind/.well-known/agent-card.json';
  if (preview) url += '?preview=true';
  const resp = await fetch(url);
  if (!resp.ok) throw new Error(`Agent Card fetch failed: ${resp.status}`);
  return resp.json();
}

/** 健康检查 */
export async function checkA2AHealth(): Promise<{ status: string }> {
  return a2aGet<{ status: string }>('/health');
}

/** 获取活跃 Tasks */
export async function getA2ATasks(contextId?: string, limit?: number): Promise<{ tasks: A2ATask[] }> {
  return a2aGet<{ tasks: A2ATask[] }>('/tasks', { contextId, limit });
}

/** 解析远程 Agent Card */
export async function discoverRemoteAgent(params: {
  mode: string;
  cardUrl?: string;
  registryUrl?: string;
  cardJson?: Record<string, unknown>;
}): Promise<RemoteAgentCard> {
  return a2aPost<RemoteAgentCard>('/discover', params);
}

/** 测试 JSON-RPC 端点 */
export async function testA2AEndpoint(message?: string): Promise<Record<string, unknown>> {
  return a2aPost<Record<string, unknown>>('/', {
    jsonrpc: '2.0',
    method: 'tasks/send',
    params: { message: message || 'ping' },
    id: 'test-001',
  });
}

/** 获取所有已加载的本体实例化库（管理界面使用） */
export async function getInstanceBases(): Promise<{
  instanceBases: InstanceBase[];
  publishedInstanceBases: string[];
}> {
  return a2aGet<{ instanceBases: InstanceBase[]; publishedInstanceBases: string[] }>('/instances');
}
