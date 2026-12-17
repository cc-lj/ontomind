import client from './client';
import type { Result as ApiResponse } from '@/types';

// ==================== 文件夹相关接口 ====================

export interface FolderRecord {
  id: string;
  name: string;
  path: string;
  tenantId: string;
  parentPath: string | null;
  createdAt: string;
  updatedAt: string;
}

/**
 * 获取文件夹列表
 * @param tenantId 租户ID
 * @param storageType 存储类型（可选）
 */
export async function listFolders(tenantId: string = 'default', storageType?: string): Promise<FolderRecord[]> {
  const res: any = await client.get('/folders', {
    params: { tenantId, ...(storageType ? { storageType } : {}) },
  });
  return res.data;
}

/**
 * 创建文件夹
 * @param name 文件夹名称
 * @param path 文件夹完整路径
 * @param tenantId 租户ID
 * @param storageType 存储类型（可选）
 */
export async function createFolder(name: string, path: string, tenantId: string = 'default', storageType?: string): Promise<FolderRecord> {
  const res: any = await client.post('/folders', { name, path, tenantId, ...(storageType ? { storageType } : {}) });
  return res.data;
}

/**
 * 重命名文件夹
 * @param id 文件夹ID
 * @param newName 新名称
 */
export async function renameFolder(id: string, newName: string): Promise<FolderRecord> {
  const res: any = await client.put(`/folders/${id}`, { name: newName });
  return res.data;
}

/**
 * 删除文件夹
 * @param id 文件夹ID
 */
export async function deleteFolder(id: string): Promise<void> {
  await client.delete(`/folders/${id}`);
}

/**
 * 在线编辑保存文件内容
 * @param id 文件上传记录ID
 * @param content 新的文件内容
 */
export async function updateFileContent(id: string, content: string): Promise<FileUploadRecord> {
  const res: any = await client.put(`/file-uploads/${id}/content`, content, {
    headers: { 'Content-Type': 'text/plain; charset=utf-8' },
  });
  return res.data;
}

/**
 * 重命名文件
 * @param id 文件上传记录ID
 * @param newName 新文件名
 */
export async function renameFileUpload(id: string, newName: string): Promise<FileUploadRecord> {
  const res: any = await client.put(`/file-uploads/${id}`, { name: newName });
  return res.data;
}

// ==================== 文件上传相关接口 ====================

export interface FileUploadRecord {
  id: string;
  tenantId: string;
  filename: string;
  originalFilename: string;
  fileType: string;
  fileSize: number;
  filePath: string;
  storageType: string;
  storagePath: string;
  status: string;
  createdAt: string;
  updatedAt: string;
}

/**
 * 上传文件
 * @param formData FormData对象，包含file、tenantId、storageType等字段
 * @param onProgress 上传进度回调（0-100，基于真实已上传字节数）
 */
export async function uploadFile(formData: FormData, onProgress?: (percent: number) => void): Promise<FileUploadRecord> {
  const res: any = await client.post('/file-uploads', formData, {
    onUploadProgress: (e: { loaded: number; total?: number }) => {
      if (onProgress && e.total && e.total > 0) {
        onProgress(Math.round((e.loaded / e.total) * 100));
      }
    },
  });
  return res.data;
}

/**
 * 获取文件上传记录列表
 * @param tenantId 租户ID
 * @param storageType 存储类型（可选，local/minio/s3）
 */
export async function listFileUploads(tenantId: string = 'default', storageType?: string): Promise<FileUploadRecord[]> {
  const res: any = await client.get('/file-uploads', {
    params: { tenantId, size: 10000, ...(storageType ? { storageType } : {}) },
  });
  // 兼容新旧格式：新格式为 {content, totalElements, ...}, 旧格式为数组
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/** 获取所有已完成的文件（跨文件夹），可按存储类型过滤 */
export async function listAllCompletedFiles(storageType?: string): Promise<FileUploadRecord[]> {
  const res: any = await client.get('/file-uploads/all-completed', {
    params: { ...(storageType ? { storageType } : {}) },
  });
  if (Array.isArray(res.data)) return res.data;
  return res.data?.content || [];
}

/**
 * 获取单个文件上传记录详情（含完整字段：originalFilename/fileSize/storageType/createdAt/tenantId）
 * @param id 文件上传记录ID
 */
export async function getFileUpload(id: string): Promise<FileUploadRecord> {
  const res: any = await client.get(`/file-uploads/${id}`);
  return res.data;
}

/**
 * 删除文件上传记录
 * @param id 文件上传记录ID
 */
export async function deleteFileUpload(id: string): Promise<void> {
  await client.delete(`/file-uploads/${id}`);
}

/**
 * 批量删除文件上传记录
 * @param ids 文件上传记录ID列表
 */
export async function batchDeleteFileUploads(ids: string[]): Promise<void> {
  await client.post('/file-uploads/batch-delete', ids);
}

/**
 * 获取文件下载URL
 * @param id 文件上传记录ID
 * @param expiresInSeconds URL有效期（秒）
 */
export async function getFileDownloadUrl(id: string, expiresInSeconds: number = 3600): Promise<string> {
  const res: any = await client.get(`/file-uploads/${id}/download-url`, {
    params: { expiresInSeconds },
  });
  return res.data;
}

/**
 * 获取文件预览URL
 * @param id 文件上传记录ID
 */
export async function getFilePreviewUrl(id: string): Promise<string | null> {
  const res: any = await client.get(`/file-uploads/${id}/preview-url`);
  return res.data;
}

/**
 * 预览文件内容（文�?CSV等）
 * @param id 文件上传记录ID
 * @param limit 限制行数
 */
export async function previewFileContent(id: string, limit: number = 10): Promise<string[][]> {
  const res: any = await client.get(`/file-uploads/${id}/preview`, {
    params: { limit },
  });
  return res.data;
}

/**
 * 解析文件并生成虚拟表
 * @param id 文件上传记录ID
 */
export async function parseFileAndCreateVirtualTable(id: string): Promise<any> {
  const res: any = await client.post(`/file-uploads/${id}/parse`);
  return res.data;
}

/**
 * �����ļ������ƹ���Ӧ��������ֱ�ӻ�ȡ Blob ��������Ԥ����
 * @param id �ļ��ϴ���¼ID
 */
export async function downloadFileBlob(id: string): Promise<Blob> {
  // 使用 client 实例以携带 JWT 认证 token（避免 403）
  const data = await client.get(`/file-uploads/${id}/download`, {
    responseType: 'blob',
  });
  return data as Blob;
}

/** ��ʽ���ļ�ת��Ϊ Markdown��SSE�� */
export async function fileToMarkdownStream(
  fileIds: string[], // 支持多个文件ID
  providerId: string,
  modelId: string,
  systemPrompt: string,
  mode: string,
  onChunk: (content: string) => void,
  onDone: (markdown: string, truncated?: boolean) => void,
  onError: (error: string) => void,
  signal?: AbortSignal,
  refTemplateFileId?: string,
  refExampleFileId?: string,
): Promise<void> {
  const baseURL = '/ontomind/api/v1';
  const { default: client } = await import('./client');
  const token = (await import('@/utils/auth')).getToken();

  const params = new URLSearchParams();
  // 将多个文件ID用逗号分隔传递
  params.append('fileIds', fileIds.join(','));
  if (providerId) params.append('providerId', providerId);
  if (modelId) params.append('modelId', modelId);
  if (mode) params.append('mode', mode);
  if (refTemplateFileId) params.append('refTemplateFileId', refTemplateFileId);
  if (refExampleFileId) params.append('refExampleFileId', refExampleFileId);

  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
  };
  if (token) headers['Authorization'] = `Bearer ${token}`;

  // ����û�вο��ļ�ʱ���� body �д� systemPrompt����������ݴ��䵼�� 431 ����
  // ���вο��ļ�ʱ���ɺ�����ж�ȡ�ļ����ݣ�body ֻ�������� systemPrompt
  const body = (systemPrompt && !refTemplateFileId) ? JSON.stringify({ systemPrompt }) : undefined;

  const res = await fetch(`${baseURL}/file-uploads/convert-to-markdown-stream?${params.toString()}`, {
    method: 'POST',
    headers,
    body,
    signal,
  });

  if (!res.ok) {
    const errText = await res.text().catch(() => '');
    onError(`HTTP ${res.status}: ${errText}`);
    return;
  }

  const reader = res.body!.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let fullContent = '';
  let doneReceived = false;
  let warningReceived = false;
  let warningMessage = '';
  let truncatedReceived = false;

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;

    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split('\n');
    buffer = lines.pop() || '';

    for (const line of lines) {
      if (line.startsWith(':') || line.trim() === '') continue; // 跳过 SSE 注释和空行
      if (line.startsWith('data:')) {
        const jsonStr = line.slice(5).trim();
        try {
          const data = JSON.parse(jsonStr);
          if (data.error) {
            onError(data.message || 'ת��ʧ��');
            return;
          }
          if (data.warning) {
            warningReceived = true;
            warningMessage = data.message || '������ܲ�����';
          }
          if (data.done) {
            doneReceived = true;
            truncatedReceived = !!data.truncated;
            onDone(data.markdown || fullContent, !!data.truncated || warningReceived);
            return;
          }
          if (data.content) {
            fullContent += data.content;
            onChunk(data.content);
          }
        } catch {
          // ���Խ�������
        }
      }
    }
  }

  // ���� buffer ����
  if (buffer.trim().startsWith('data:')) {
    const jsonStr = buffer.trim().slice(5).trim();
    try {
      const data = JSON.parse(jsonStr);
      if (data.error) { onError(data.message || 'ת��ʧ��'); return; }
      if (data.warning) { warningReceived = true; warningMessage = data.message || '������ܲ�����'; }
      if (data.done) { onDone(data.markdown || fullContent); return; }
      if (data.content) { fullContent += data.content; onChunk(data.content); }
    } catch { /* ignore */ }
  }

  if (!doneReceived && fullContent) {
    onDone(fullContent);
  } else if (!doneReceived) {
    onError('格式转换异常结束，未收到结束信号');
  }
}

/** 获取后端统一管理的默认文件转Markdown系统提示词（按 mode 返回对应内置提示词：standard/ontology/onto_template/onto_sql） */
export async function fetchDefaultFileToMarkdownPrompt(mode?: string): Promise<string> {
  const q = mode ? `?mode=${encodeURIComponent(mode)}` : '';
  const res = await fetch(`/ontomind/api/v1/file-uploads/file-to-markdown-default-prompt${q}`);
  const data = await res.json();
  return data.prompt || '';
}

/** PDF转Word – SSE流式预览 + 最终生成.docx下载 */
export async function convertPdfToWordStream(
  fileIds: string[],
  providerId: string,
  modelId: string,
  ocrMode: string,
  onChunk: (content: string) => void,
  onProgress: (progress: number, page: number, totalPages: number, status?: string, statusText?: string) => void,
  onDone: (textLength: number, outputFilename: string, sessionId?: string) => void,
  onError: (error: string) => void,
  signal?: AbortSignal,
  onWarning?: (message: string) => void,
): Promise<void> {
  const baseURL = '/ontomind/api/v1';
  const { default: client } = await import('./client');
  const token = (await import('@/utils/auth')).getToken();

  const params = new URLSearchParams();
  params.append('fileIds', fileIds.join(','));
  if (providerId) params.append('providerId', providerId);
  if (modelId) params.append('modelId', modelId);
  params.append('ocrMode', ocrMode || 'auto');

  const headers: Record<string, string> = {};
  if (token) headers['Authorization'] = `Bearer ${token}`;

  const res = await fetch(`${baseURL}/file-uploads/convert-pdf-to-word-stream?${params.toString()}`, {
    method: 'POST',
    headers,
    signal,
  });

  if (!res.ok) {
    const errText = await res.text().catch(() => '');
    onError(`HTTP ${res.status}: ${errText}`);
    return;
  }

  const reader = res.body!.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let fullContent = '';

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;

    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split('\n');
    buffer = lines.pop() || '';

    for (const line of lines) {
      if (line.startsWith(':') || line.trim() === '') continue;
      if (line.startsWith('data:')) {
        const jsonStr = line.slice(5).trim();
        try {
          const data = JSON.parse(jsonStr);
          if (data.error) {
            onError(data.message || 'PDF转Word失败');
            return;
          }
          if (data.done) {
            onDone(data.textLength || fullContent.length, data.outputFilename || 'converted_转Word.docx', data.sessionId);
            return;
          }
          if (data.warning) {
            onWarning?.(data.message || '文本提取可能不完整');
          }
          if (data.content) {
            fullContent += data.content;
            onChunk(data.content);
          }
          if (data.progress !== undefined) {
            onProgress(data.progress, data.page || 0, data.totalPages || 0, data.status, data.statusText);
          }
        } catch { /* ignore parse errors */ }
      }
    }
  }

  // 处理 buffer 中剩余数据
  if (buffer.trim().startsWith('data:')) {
    const jsonStr = buffer.trim().slice(5).trim();
    try {
      const data = JSON.parse(jsonStr);
      if (data.error) { onError(data.message || 'PDF转Word失败'); return; }
      if (data.warning) { onWarning?.(data.message || '文本提取可能不完整'); }
      if (data.done) { onDone(data.textLength || fullContent.length, data.outputFilename || 'converted_转Word.docx', data.sessionId); return; }
    } catch { /* ignore */ }
  }
}

/** 将流式预览文本生成为 .docx，自动保存到源PDF所在目录（版本号递增），返回保存后的文件信息 */
export async function generatePdfWordAndSave(
  textContent: string,
  outputFilename: string,
  sourceFileId?: string,
  sessionId?: string,
): Promise<{ id: string; filename: string; tenantId: string }> {
  const baseURL = '/ontomind/api/v1';
  const token = (await import('@/utils/auth')).getToken();

  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
  };
  if (token) headers['Authorization'] = `Bearer ${token}`;

  const res = await fetch(`${baseURL}/file-uploads/convert-pdf-to-word/generate`, {
    method: 'POST',
    headers,
    body: JSON.stringify({ textContent, outputFilename, fileId: sourceFileId || '', sessionId: sessionId || '' }),
  });

  if (!res.ok) {
    throw new Error(`生成Word失败: HTTP ${res.status}`);
  }

  const data = await res.json();
  // 后端返回 Result<Map> 格式：{ code: 200, data: { id, filename, tenantId } }
  if (data.code && data.code !== 200) {
    throw new Error(data.message || '生成Word失败');
  }
  return data.data || data;
}