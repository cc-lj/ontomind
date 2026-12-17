import axios from 'axios';
import { getToken } from '@/utils/auth';

const mdpClient = axios.create({ baseURL: '/mdp/api', timeout: 10000 });
mdpClient.interceptors.request.use((config) => {
  const token = getToken();
  if (token) config.headers.Authorization = `Bearer ${token}`;
  return config;
});

// ---- Catalog ----
export const getMdpNamespaces = () => mdpClient.get('/catalog/namespaces');
export const getMdpTables = (ns: string) => mdpClient.get(`/catalog/${ns}/tables`);
export const getMdpTableDetail = (ns: string, table: string, propertiesOnly: boolean = false) =>
  mdpClient.get(`/catalog/${ns}/tables/${table}`, { params: propertiesOnly ? { properties_only: true } : undefined });
export const searchMdpAssets = (q: string) => mdpClient.get(`/catalog/search?q=${encodeURIComponent(q)}`);
export const updateMdpTags = (ns: string, table: string, data: any) => mdpClient.put(`/catalog/${ns}/tables/${table}/tags`, data);
export const refreshMdpCatalog = () => mdpClient.post('/catalog/refresh');

// ---- Notebooks ----
export const getMdpNotebooks = () => mdpClient.get('/notebooks');
export const createMdpNotebook = (data: any) => mdpClient.post('/notebooks', data);
export const getMdpNotebookDetail = (id: string) => mdpClient.get(`/notebooks/${id}`);
export const updateMdpNotebook = (id: string, data: any) => mdpClient.put(`/notebooks/${id}`, data);
export const deleteMdpNotebook = (id: string) => mdpClient.delete(`/notebooks/${id}`);
export const deleteMdpNotebooks = (ids: string[]) => mdpClient.post('/notebooks/batch-delete', { ids });
export const updateMdpNotebookModel = (id: string, providerId: string, modelId: string) =>
  mdpClient.put(`/notebooks/${id}/model`, { providerId, modelId });
export const getMdpNotebookFiles = (id: string) => mdpClient.get(`/notebooks/${id}/files`);

// ---- Ray Jobs ----
const jobsClient = axios.create({ baseURL: '/mdp/api/jobs', timeout: 10000 });
jobsClient.interceptors.request.use((config) => {
  const token = getToken();
  if (token) config.headers.Authorization = `Bearer ${token}`;
  return config;
});

export const getMdpJobs = () => jobsClient.get('');
export const createMdpJob = (data: any) => jobsClient.post('', data);
export const getMdpJobDetail = (id: string) => jobsClient.get(`/${id}`);
export const cancelMdpJob = (id: string) => jobsClient.post(`/${id}/cancel`);
export const deleteMdpJob = (id: string) => jobsClient.delete(`/${id}`);
export const deleteMdpJobs = (ids: string[]) => jobsClient.post('/batch-delete', { ids });
export const updateMdpJob = (id: string, data: any) => jobsClient.put(`/${id}`, data);
export const setMdpJobSchedule = (id: string, data: any) => jobsClient.put(`/${id}/schedule`, data);
export const removeMdpJobSchedule = (id: string) => jobsClient.delete(`/${id}/schedule`);
export const triggerMdpJob = (id: string) => jobsClient.post(`/${id}/trigger`);

// ---- Audit (Phase 3) ----
export const getMdpAuditLogs = (params?: any) => mdpClient.get('/audit-logs', { params });
