import client from './client';
import type { KnowledgeBase } from '@/types';

/** 获取知识库列表 */
export async function getKnowledgeBaseList(params?: {
  page?: number;
  size?: number;
  category?: string;
  keyword?: string;
}): Promise<KnowledgeBase[]> {
  const merged = { size: 10000, ...params };
  const res: any = await client.get('/knowledge-bases', { params: merged });
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/** 获取知识库详情 */
export async function getKnowledgeBase(id: string): Promise<KnowledgeBase> {
  const res: any = await client.get(`/knowledge-bases/${id}`);
  return res.data;
}

/** 创建知识库 */
export async function createKnowledgeBase(data: {
  name: string;
  description?: string;
  category: string;
  backend: string;
  configJson: string;
}): Promise<KnowledgeBase> {
  const res: any = await client.post('/knowledge-bases', data);
  return res.data;
}

/** 更新知识库 */
export async function updateKnowledgeBase(
  id: string,
  data: {
    name?: string;
    description?: string;
    configJson?: string;
  },
): Promise<KnowledgeBase> {
  const res: any = await client.put(`/knowledge-bases/${id}`, data);
  return res.data;
}

/** 删除知识库 */
export async function deleteKnowledgeBase(id: string): Promise<void> {
  await client.delete(`/knowledge-bases/${id}`);
}

/** 批量删除知识库 */
export async function batchDeleteKnowledgeBases(ids: string[]): Promise<void> {
  await client.post('/knowledge-bases/batch-delete', ids);
}

/** 测试知识库连接 */
export async function testKnowledgeBaseConnection(
  id: string,
): Promise<{ success: boolean; message: string }> {
  const res: any = await client.post(`/knowledge-bases/${id}/test-connection`);
  return res.data;
}

/** 浏览知识库索引/图列表（RAG: 索引列表, Graph: 图列表） */
export async function browseKnowledgeBase(
  id: string,
): Promise<{ items: string[]; details?: any }> {
  const res: any = await client.get(`/knowledge-bases/${id}/browse`);
  return res.data;
}

/** RAG: 向量相似性搜索 */
export async function searchVectors(
  id: string,
  query: string,
  topK?: number,
): Promise<{ results: any[]; total: number }> {
  const res: any = await client.post(`/knowledge-bases/${id}/search`, {
    query,
    topK: topK || 10,
  });
  return res.data;
}

/** Graph: 执行图查询（Cypher / Gremlin） */
export async function executeGraphQuery(
  id: string,
  query: string,
  language?: string,
): Promise<{ columns: string[]; rows: any[]; total: number }> {
  const res: any = await client.post(`/knowledge-bases/${id}/query`, {
    query,
    language: language || 'cypher',
  });
  return res.data;
}
