import client from './client';
import type { WorkshopApp } from '@workshop/types';

// ===== Workshop App CRUD =====
export const workshopAppApi = {
  list: (params?: { search?: string; page?: number; pageSize?: number }) =>
    client.get('/workshop/apps', { params }) as Promise<{ code: number; message: string; data: { content: any[]; totalElements: number; totalPages: number } }>,

  get: (id: string) =>
    client.get(`/workshop/apps/${id}`) as Promise<{ code: number; message: string; data: WorkshopApp }>,

  getBySlug: (slug: string) =>
    client.get(`/workshop/apps/slug/${slug}`) as Promise<{ code: number; message: string; data: WorkshopApp }>,

  create: (data: Partial<WorkshopApp>) =>
    client.post('/workshop/apps', data) as Promise<{ code: number; message: string; data: WorkshopApp }>,

  update: (id: string, data: Partial<WorkshopApp>) =>
    client.put(`/workshop/apps/${id}`, data) as Promise<{ code: number; message: string; data: WorkshopApp }>,

  delete: (id: string) =>
    client.delete(`/workshop/apps/${id}`) as Promise<{ code: number; message: string }>,

  publish: (id: string) =>
    client.post(`/workshop/apps/${id}/publish`) as Promise<{ code: number; message: string; data: { slug: string; status: string } }>,

  getPublishedUrls: (id: string) =>
    client.get(`/workshop/apps/${id}/published-urls`) as Promise<{ code: number; data: { id: string; slug: string; versionLabel: string; status: string; createdAt: string }[] }>,

  updatePublishedUrlStatus: (appId: string, urlId: string, status: string) =>
    client.put(`/workshop/apps/${appId}/published-urls/${urlId}/status`, { status }) as Promise<{ code: number }>,

  deletePublishedUrl: (appId: string, urlId: string) =>
    client.delete(`/workshop/apps/${appId}/published-urls/${urlId}`) as Promise<{ code: number }>,

  clone: (id: string) =>
    client.post(`/workshop/apps/${id}/clone`) as Promise<{ code: number; message: string; data: WorkshopApp }>,

  // 版本管理
  saveVersion: (id: string, configSnapshot: string, changeDescription?: string, createNewVersion?: boolean) =>
    client.post(`/workshop/apps/${id}/versions`, { configSnapshot, changeDescription, createNewVersion: createNewVersion !== false }) as Promise<{ code: number; message: string; data: WorkshopApp }>,

  getVersions: (id: string) =>
    client.get(`/workshop/apps/${id}/versions`) as Promise<{ code: number; message: string; data: { id: string; versionNumber: number; changeDescription: string; changedBy: string; createdAt: string }[] }>,

  getVersion: (id: string, versionId: string) =>
    client.get(`/workshop/apps/${id}/versions/${versionId}`) as Promise<{ code: number; message: string; data: any }>,

  restoreVersion: (id: string, versionId: string) =>
    client.post(`/workshop/apps/${id}/versions/${versionId}/restore`) as Promise<{ code: number; message: string; data: WorkshopApp }>,

  deleteVersion: (id: string, versionId: string) =>
    client.delete(`/workshop/apps/${id}/versions/${versionId}`) as Promise<{ code: number; message: string }>,
};

// ===== Workshop Runtime Data API =====
export const workshopDataApi = {
  /** 执行 SPARQL 查询 */
  executeSparql: (ontologyModelId: string, query: string) =>
    client.post('/workshop/data/sparql', { ontologyModelId, query }) as Promise<{
      code: number; message: string;
      data: { variables: string[]; bindings: Record<string, string>[]; totalCount: number; success: boolean; error?: string };
    }>,

  /** 执行聚合查询 */
  aggregate: (params: { ontologyModelId: string; objectTypeId: string; function: string; propertyId?: string; filters?: any[] }) =>
    client.post('/workshop/data/aggregate', params) as Promise<{ code: number; message: string; data: { value: number; success: boolean } }>,

  /** 获取对象类型列表 */
  getObjectTypes: (ontologyModelId: string) =>
    client.get(`/workshop/data/object-types/${ontologyModelId}`) as Promise<{
      code: number; message: string;
      data: { id: string; label: string; count: number }[];
    }>,

  /** 获取 Link Types */
  getLinkTypes: (ontologyModelId: string) =>
    client.get(`/workshop/data/link-types/${ontologyModelId}`) as Promise<{
      code: number; message: string;
      data: { id: string; name: string; sourceTypeId: string; targetTypeId: string }[];
    }>,

  /** 获取可用 Action 列表 */
  executeSwrl: (ontologyModelId: string, ruleIds: string[]) =>
    client.post('/workshop/data/swrl/execute', { ontologyModelId, ruleIds }) as Promise<{
      code: number; message: string;
      data: { success: boolean; appliedRules: number; totalRules: number; ruleNames: string[]; message: string };
    }>,

  getActions: (ontologyModelId: string) =>
    client.get(`/workshop/data/actions/${ontologyModelId}`) as Promise<{
      code: number; message: string;
      data: { id: string; name: string; description: string; status: string }[];
    }>,

  /** 执行 Action（写回） */
  executeAction: (actionId: string, params: Record<string, unknown>) =>
    client.post(`/workshop/data/actions/${actionId}/execute`, params) as Promise<{
      code: number; message: string; data: { success: boolean; message?: string };
    }>,
};

// Backward compatibility aliases (for gradual migration)
export const workshopApi = workshopAppApi;
export const dataApi = {
  getInstances: (objectTypeId: string, _params?: Record<string, unknown>) => {
    // Deprecated: use Variable Resolution Engine instead
    throw new Error('dataApi.getInstances is deprecated. Use Variable Resolution Engine via useResolvedVariable() instead.');
  },
  getInstance: (_objectTypeId: string, _instanceId: string) => {
    throw new Error('dataApi.getInstance is deprecated. Use Variable Resolution Engine instead.');
  },
  aggregate: (_objectTypeId: string, _params: any) => {
    throw new Error('dataApi.aggregate is deprecated. Use workshopDataApi.aggregate() instead.');
  },
  getObjectTypes: () => {
    throw new Error('dataApi.getObjectTypes is deprecated. Use workshopDataApi.getObjectTypes() instead.');
  },
  getActions: () => {
    throw new Error('dataApi.getActions is deprecated. Use workshopDataApi.getActions() instead.');
  },
  executeAction: (_actionId: string, _params: Record<string, unknown>) => {
    throw new Error('dataApi.executeAction is deprecated. Use workshopDataApi.executeAction() instead.');
  },
  getLinkTypes: () => {
    throw new Error('dataApi.getLinkTypes is deprecated. Use workshopDataApi.getLinkTypes() instead.');
  },
};
