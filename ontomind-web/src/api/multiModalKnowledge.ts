/**
 * 多模知识服务 API 客户端
 *
 * 流式对话使用 fetch + ReadableStream (SSE)
 * 知识库类型: vector(向量库) / graph(图库) / ontology(本体实例)
 */
import { listInstances, listTenants } from './instantiation';

const AGENT_API = '/ontomind/agent';

export type KbType = 'vector' | 'graph' | 'ontology';

export interface KbOption {
  label: string;
  value: string;
  ontologyId?: string;
  taskId?: string;
  instanceId?: string;
  tenantId?: string;
  kbType: KbType;
  /** 知识库分类：rag=向量知识库, graph=知识图谱库 */
  category?: 'rag' | 'graph';
  /** 后端类型：pinecone/weaviate/qdrant/milvus/pgvector/neo4j/falkordb/apache_age/hugegraph */
  backend?: string;
  /** 连接状态：connected/disconnected/error */
  status?: string;
}

export interface StreamEvent {
  type: 'node_start' | 'node_complete' | 'token' | 'progress' | 'answer' | 'done' | 'error';
  node?: string;
  content?: string;
  summary?: Record<string, any>;
  payload?: Record<string, any>;
  message?: string;
  session_id?: string;
  durationMs?: number;
  intent?: string;
}

/** 获取向量库列表（RAG 知识库，来自知识库管理配置） */
export async function listVectorKbs(): Promise<KbOption[]> {
  try {
    const response = await fetch(`${AGENT_API}/multimodal/kb-list/vector`);
    if (!response.ok) return [];
    const data = await response.json();
    return (data || []).map((kb: any) => ({
      label: kb.name || kb.id || '未命名向量库',
      value: kb.id,
      kbType: 'vector' as KbType,
      category: kb.category || 'rag',
      backend: kb.backend,
      status: kb.status,
    }));
  } catch {
    return [];
  }
}

/** 获取图库列表（知识图谱库，来自知识库管理配置） */
export async function listGraphKbs(): Promise<KbOption[]> {
  try {
    const response = await fetch(`${AGENT_API}/multimodal/kb-list/graph`);
    if (!response.ok) return [];
    const data = await response.json();
    return (data || []).map((kb: any) => ({
      label: kb.name || kb.id || '未命名图库',
      value: kb.id,
      kbType: 'graph' as KbType,
      category: kb.category || 'graph',
      backend: kb.backend,
      status: kb.status,
    }));
  } catch {
    return [];
  }
}

/**
 * 获取本体库列表 — 以「实例 + 命名图有数据」为准，不再依赖是否还有 COMPLETED 任务。
 * 作业改绑/删除后实例数据仍在，也必须出现在智能体/动作管理的知识库下拉中。
 */
export async function listOntologyKbs(): Promise<KbOption[]> {
  try {
    // 租户名解析失败不影响列表本身：退回用 tenantId 展示
    const [instances, tenants] = await Promise.all([listInstances(true), listTenants().catch(() => [])]);
    const tenantNameOf = (id: string) =>
      (tenants || []).find((t: any) => t.id === id)?.name || id;
    return (instances || [])
      .filter((i: any) => i.tripleCount == null || Number(i.tripleCount) > 0)
      .map((i: any) => ({
        label: `${tenantNameOf(i.tenantId)} / ${i.name || '未命名实例'}`,
        value: i.id,
        ontologyId: i.graphUri || i.ontologyId,
        instanceId: i.id,
        tenantId: i.tenantId,
        kbType: 'ontology' as KbType,
      }))
      .sort((a, b) => a.label.localeCompare(b.label));
  } catch {
    return [];
  }
}

/** 获取可用的已实例化知识库列表（兼容旧接口） */
export async function listAvailableKbs(): Promise<KbOption[]> {
  return listOntologyKbs();
}

/** SSE 流式多模查询 */
export function streamMultimodalQuery(
  query: string,
  vectorKbIds: string[],
  graphKbIds: string[],
  ontologyKbIds: string[],
  sessionId: string,
  model: string,
  onEvent: (event: StreamEvent) => void,
  onError: (error: Error) => void,
  onDone: (sessionId: string) => void,
): AbortController {
  const controller = new AbortController();

  // 分离出 instance_ids（新版UUID格式）vs ontology_kb_ids（旧版jenaModelName格式）
  const instanceIds = ontologyKbIds.filter(id => !id.includes('://') && id.length >= 32);
  const legacyOntologyIds = ontologyKbIds.filter(id => id.includes('://') || id.length < 32);

  fetch(`${AGENT_API}/multimodal/stream`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      query,
      vector_kb_ids: vectorKbIds,
      graph_kb_ids: graphKbIds,
      ontology_kb_ids: legacyOntologyIds,
      instance_ids: instanceIds,
      session_id: sessionId,
      model,
    }),
    signal: controller.signal,
  })
    .then(async (response) => {
      if (!response.ok) {
        throw new Error(`HTTP ${response.status}: ${response.statusText}`);
      }
      const reader = response.body?.getReader();
      if (!reader) {
        throw new Error('Response body is not readable');
      }
      const decoder = new TextDecoder();
      let buffer = '';

      while (true) {
        const { done, value } = await reader.read();
        if (done) break;

        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split('\n');
        buffer = lines.pop() || '';

        for (const line of lines) {
          if (line.startsWith(':') || line.trim() === '') continue; // 跳过 SSE 注释和空行
          if (line.startsWith('data: ')) {
            const jsonStr = line.slice(6);
            try {
              const event: StreamEvent = JSON.parse(jsonStr);
              onEvent(event);
              if (event.type === 'done') {
                onDone(event.session_id || sessionId);
              }
            } catch {
              // 跳过无法解析的行
            }
          }
        }
      }
    })
    .catch((err) => {
      if (err.name === 'AbortError') {
        console.log('[MultiModal] AbortError caught — fetch was aborted');
      } else {
        onError(err);
      }
    });

  return controller;
}
