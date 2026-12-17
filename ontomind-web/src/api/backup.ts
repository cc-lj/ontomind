import client from './client';
import { getToken } from '@/utils/auth';

// 备份配置类型
export interface BackupConfig {
  id: string;
  targetDirectory: string;
  scheduledEnabled: boolean;
  scheduleFrequency: 'DAILY' | 'WEEKLY' | 'MONTHLY' | 'MANUAL';
  scheduleTime: string;
  scheduleDayOfWeek: number;
  scheduleDayOfMonth: number;
  scheduleTimes?: string;
  retentionDays: number;
  compressEnabled: boolean;
  includeDatabase: boolean;
  includeRedis: boolean;
  includeStorage: boolean;
  includeTdb2: boolean;
  createdAt: string;
  updatedAt: string;
}

// 备份记录类型
export interface BackupRecord {
  id: string;
  type: 'MANUAL' | 'SCHEDULED';
  status: 'RUNNING' | 'SUCCESS' | 'FAILED' | 'PARTIAL' | 'CANCELLED';
  fileName: string;
  filePath: string;
  storageType?: 'LOCAL' | 'MINIO';
  fileSize: number;
  databaseSuccess: boolean;
  redisSuccess: boolean;
  storageSuccess: boolean;
  tdb2Success: boolean;
  durationMs: number;
  errorMessage: string;
  executedBy: string;
  startTime: string;
  endTime: string;
}

// 恢复记录类型
export interface RestoreRecord {
  id: string;
  source: 'BACKUP_RECORD' | 'UPLOAD_FILE' | 'LOCAL_FILE';
  status: 'RUNNING' | 'SUCCESS' | 'FAILED' | 'PARTIAL';
  backupRecordId: string;
  sourceFileName: string;
  sourceFilePath: string;
  databaseSuccess: boolean;
  redisSuccess: boolean;
  storageSuccess: boolean;
  tdb2Success: boolean;
  durationMs: number;
  errorMessage: string;
  executedBy: string;
  startTime: string;
  endTime: string;
}

// 备份统计类型
export interface BackupStats {
  totalBackups: number;
  successCount: number;
  failedCount: number;
  totalSizeBytes: number;
  totalSizeReadable: string;
  lastBackupTime: string;
  lastBackupStatus: string;
  scheduledEnabled: boolean;
  nextBackupTime: string;
  storageType?: 'LOCAL' | 'MINIO';
}

// 备份配置请求
export interface BackupConfigRequest {
  scheduledEnabled: boolean;
  scheduleFrequency: string;
  scheduleTime: string;
  scheduleDayOfWeek: number;
  scheduleDayOfMonth: number;
  scheduleTimes?: string;
  retentionDays: number;
  includeDatabase: boolean;
  includeRedis: boolean;
  includeStorage: boolean;
  includeTdb2: boolean;
}

// 获取备份配置
export const getBackupConfig = async (): Promise<BackupConfig | null> => {
  const res = await client.get('/system/backup/config');
  return res.data;
};

// 保存备份配置
export const saveBackupConfig = async (config: BackupConfigRequest): Promise<BackupConfig> => {
  const res = await client.post('/system/backup/config', config);
  return res.data;
};

// 执行手动备份（异步，返回 backupId）
export const executeBackup = async (): Promise<{ backupId: string }> => {
  const res: any = await client.post('/system/backup/execute');
  return { backupId: res?.data?.backupId || res?.backupId };
};

// 取消正在执行的备份任务（返回是否成功发出取消请求）
export const cancelBackup = async (backupId: string): Promise<boolean> => {
  const res: any = await client.post(`/system/backup/cancel/${backupId}`);
  return res?.data ?? false;
};

// 获取备份统计
export const getBackupStats = async (): Promise<BackupStats> => {
  const res = await client.get('/system/backup/stats');
  return res.data;
};

// 获取备份记录列表
export const getBackupRecords = async (
  page: number = 0,
  size: number = 10
): Promise<{ content: BackupRecord[]; totalElements: number; totalPages: number }> => {
  const res = await client.get('/system/backup/records', {
    params: { page, size },
  });
  return res.data;
};

// 获取备份记录详情
export const getBackupRecord = async (id: string): Promise<BackupRecord> => {
  const res = await client.get(`/system/backup/records/${id}`);
  return res.data;
};

// 删除备份记录
export const deleteBackupRecord = async (id: string): Promise<void> => {
  await client.delete(`/system/backup/records/${id}`);
};

// 批量删除备份记录
export const batchDeleteBackupRecords = async (ids: string[]): Promise<void> => {
  await client.post('/system/backup/records/batch-delete', ids);
};

// 获取可用备份列表
export const getAvailableBackups = async (): Promise<BackupRecord[]> => {
  const res = await client.get('/system/backup/available');
  return res.data;
};

// 从已有备份恢复（异步，返回 restoreId）
export const restoreFromBackup = async (backupId: string): Promise<{ restoreId: string }> => {
  const res: any = await client.post(`/system/backup/restore/${backupId}`);
  // 拦截器返回 response.data，需再取 data 拿到实际内容
  return { restoreId: res?.data?.restoreId || res?.restoreId };
};

// SSE 流式订阅恢复进度
export interface RestoreLogEvent {
  level: 'info' | 'warn' | 'error';
  message: string;
  timestamp: string;
}
export interface RestoreProgressEvent {
  percent: number;
  completed: number;
  total: number;
}
export interface RestoreDoneEvent {
  status: 'success' | 'partial' | 'failed' | 'cancelled';
  progress: number;
}

export const streamRestoreProgress = (
  restoreId: string,
  onLog: (event: RestoreLogEvent) => void,
  onProgress: (event: RestoreProgressEvent) => void,
  onDone: (event: RestoreDoneEvent) => void,
  onError: (error: string) => void,
): AbortController => {
  const controller = new AbortController();
  const baseURL = '/ontomind/api/v1';
  const token = getToken();

  (async () => {
    try {
      const url = `${baseURL}/system/backup/restore/stream/${restoreId}`;
      const response = await fetch(url, {
        headers: token ? { Authorization: `Bearer ${token}` } : {},
        signal: controller.signal,
      });

      if (!response.ok) {
        onError(`HTTP ${response.status}`);
        return;
      }

      const reader = response.body?.getReader();
      if (!reader) { onError('无法读取响应流'); return; }

      const decoder = new TextDecoder();
      let buffer = '';
      let currentEvent = '';
      let currentDataLines: string[] = [];

      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split('\n');
        buffer = lines.pop() || '';
        for (const line of lines) {
          if (line.startsWith('event:')) {
            currentEvent = line.substring(6).trim();
            currentDataLines = [];
          } else if (line.startsWith('data:')) {
            currentDataLines.push(line.substring(5).trimStart());
          } else if (line === '' && currentEvent) {
            const data = currentDataLines.join('\n');
            try {
              const parsed = JSON.parse(data);
              switch (currentEvent) {
                case 'log': onLog(parsed as RestoreLogEvent); break;
                case 'progress': onProgress(parsed as RestoreProgressEvent); break;
                case 'done': onDone(parsed as RestoreDoneEvent); return;
              }
            } catch { /* skip parse errors */ }
            currentEvent = '';
            currentDataLines = [];
          }
        }
      }
    } catch (err: any) {
      if (err.name !== 'AbortError') {
        onError(err.message || '流式连接断开');
      }
    }
  })();

  return controller;
};

// SSE 流式订阅备份进度（复用恢复的事件类型）
export const streamBackupProgress = (
  backupId: string,
  onLog: (event: RestoreLogEvent) => void,
  onProgress: (event: RestoreProgressEvent) => void,
  onDone: (event: RestoreDoneEvent) => void,
  onError: (error: string) => void,
): AbortController => {
  const controller = new AbortController();
  const baseURL = import.meta.env.VITE_API_BASE_URL || '/ontomind/api/v1';
  const token = getToken();

  (async () => {
    try {
      const url = `${baseURL}/system/backup/stream/${backupId}`;
      const response = await fetch(url, {
        headers: token ? { Authorization: `Bearer ${token}` } : {},
        signal: controller.signal,
      });

      if (!response.ok) {
        onError(`HTTP ${response.status}`);
        return;
      }

      const reader = response.body?.getReader();
      if (!reader) { onError('无法读取响应流'); return; }

      const decoder = new TextDecoder();
      let buffer = '';
      let currentEvent = '';
      let currentDataLines: string[] = [];

      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split('\n');
        buffer = lines.pop() || '';
        for (const line of lines) {
          if (line.startsWith('event:')) {
            currentEvent = line.substring(6).trim();
            currentDataLines = [];
          } else if (line.startsWith('data:')) {
            currentDataLines.push(line.substring(5).trimStart());
          } else if (line === '' && currentEvent) {
            const data = currentDataLines.join('\n');
            try {
              const parsed = JSON.parse(data);
              switch (currentEvent) {
                case 'log': onLog(parsed as RestoreLogEvent); break;
                case 'progress': onProgress(parsed as RestoreProgressEvent); break;
                case 'done': onDone(parsed as RestoreDoneEvent); return;
              }
            } catch { /* skip parse errors */ }
            currentEvent = '';
            currentDataLines = [];
          }
        }
      }
    } catch (err: any) {
      if (err.name !== 'AbortError') {
        onError(err.message || '流式连接断开');
      }
    }
  })();

  return controller;
};

// 从上传文件恢复（异步，返回 restoreId）
// onUploadProgress：上传进度回调（0-100），用于在进度弹窗内展示「上传文件」阶段；
// signal：可中断上传（用户点击「取消」时）。
export const restoreFromUpload = async (
  file: File,
  onUploadProgress?: (percent: number) => void,
  signal?: AbortSignal,
): Promise<{ restoreId: string }> => {
  const formData = new FormData();
  formData.append('file', file);
  const res: any = await client.post('/system/backup/restore/upload', formData, {
    headers: { 'Content-Type': 'multipart/form-data' },
    signal,
    // 上传阶段的取消/失败由调用方在进度弹窗内统一提示，这里跳过全局错误 toast
    skipErrorToast: true,
    onUploadProgress: (e: any) => {
      if (onUploadProgress && e.total) {
        onUploadProgress(Math.round((e.loaded / e.total) * 100));
      }
    },
  } as any);
  return { restoreId: res?.data?.restoreId || res?.restoreId };
};

// 从本地备份文件恢复（异步，返回 restoreId）
export const restoreFromLocal = async (filePath: string): Promise<{ restoreId: string }> => {
  const res: any = await client.post('/system/backup/restore/local', null, {
    params: { filePath },
  });
  return { restoreId: res?.data?.restoreId || res?.restoreId };
};

// 获取恢复记录列表
export const getRestoreRecords = async (
  page: number = 0,
  size: number = 10
): Promise<{ content: RestoreRecord[]; totalElements: number; totalPages: number }> => {
  const res = await client.get('/system/backup/restore/records', {
    params: { page, size },
  });
  return res.data;
};

// 获取本地备份目录下的可用文件
export const getLocalBackupFiles = async (): Promise<string[]> => {
  const res = await client.get('/system/backup/local-files');
  return res.data;
};

// 删除恢复记录
export const deleteRestoreRecord = async (id: string): Promise<void> => {
  await client.delete(`/system/backup/restore/records/${id}`);
};

// 批量删除恢复记录
export const batchDeleteRestoreRecords = async (ids: string[]): Promise<void> => {
  await client.post('/system/backup/restore/records/batch-delete', ids);
};

// 下载备份文件（带认证）
// 与非结构化数据管理的大文件下载策略一致：
// 直接走浏览器原生下载，通过 query string 传递 token，
// 不经过 fetch() + Blob 避免大文件全部加载到内存导致标签页崩溃
export const downloadBackup = async (id: string, fileName: string): Promise<void> => {
  const baseURL = import.meta.env.VITE_API_BASE_URL || '/ontomind/api/v1';
  const token = getToken();
  const url = `${baseURL}/system/backup/download/${id}?token=${encodeURIComponent(token || '')}`;
  const link = document.createElement('a');
  link.href = url;
  link.download = fileName;
  document.body.appendChild(link);
  link.click();
  document.body.removeChild(link);
};
