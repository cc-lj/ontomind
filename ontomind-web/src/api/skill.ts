import client from './client';
import { getToken } from '@/utils/auth';
import type {
  Skill,
  CreateSkillRequest,
  ExecuteSkillRequest,
  ExecuteSkillResult,
  PageResult,
  ApiResponse,
} from '@/types';

/**
 * Skill 管理 API
 */

// ========================================
// 请求级防重入：同一 skillId 的 saveMarkdown 请求同一时刻只允许一个
// 彻底杜绝前端任何路径导致的并发保存（双击、快捷键、React重渲染等）
// ========================================
const saveMarkdownInFlight = new Map<string, Promise<Skill>>();

/**
 * 保存 Skill Markdown（防重入版）
 * 如果同一 skillId 已有保存请求在执行中，后续调用直接复用该 Promise，
 * 不会发出第二个网络请求。
 */
export async function saveSkillMarkdown(
  id: string,
  markdownContent: string,
  changeDescription?: string,
  changedBy?: string,
  createNewVersion?: boolean,
  versionId?: string | null,
): Promise<Skill> {
  const key = `save:${id}`;
  const existing = saveMarkdownInFlight.get(key);
  if (existing) {
    // 同一 skill 已有保存请求在飞，直接等它完成返回，不重复发请求
    console.warn(`[saveSkillMarkdown] 防重入拦截: skillId=${id} 已有保存请求在执行中，跳过重复调用`);
    return existing;
  }
  const body: Record<string, string> = {
    markdownContent,
    changeDescription: changeDescription || '',
    changedBy: changedBy || '',
    createNewVersion: String(createNewVersion !== false),
  };
  if (versionId) {
    body.versionId = versionId;
  }
  const promise = client.put<ApiResponse<Skill>>(`/skills/${id}/markdown`, body)
    .then(res => {
      console.log(`[saveSkillMarkdown] 完成: skillId=${id}, createNewVersion=${body.createNewVersion}`);
      return res.data;
    })
    .finally(() => {
      saveMarkdownInFlight.delete(key);
    });
  saveMarkdownInFlight.set(key, promise);
  return promise;
}

/** 获取 Skill 列表 */
export async function getSkillList(params: {
  page?: number;
  size?: number;
  keyword?: string;
  status?: string;
}): Promise<PageResult<Skill>> {
  const res = await client.get<ApiResponse<PageResult<Skill>>>('/skills', { params });
  return res.data;
}

/** 获取 Skill 详情 */
export async function getSkill(id: string): Promise<Skill> {
  const res = await client.get<ApiResponse<Skill>>(`/skills/${id}`);
  return res.data;
}

/** 创建 Skill */
export async function createSkill(data: CreateSkillRequest): Promise<Skill> {
  const res = await client.post<ApiResponse<Skill>>('/skills', data);
  return res.data;
}

/** 更新 Skill */
export async function updateSkill(id: string, data: Partial<CreateSkillRequest>): Promise<Skill> {
  const res = await client.put<ApiResponse<Skill>>(`/skills/${id}`, data);
  return res.data;
}

/** 删除 Skill */
export async function deleteSkill(id: string): Promise<void> {
  await client.delete(`/skills/${id}`);
}

/** 执行 Skill */
export async function executeSkill(data: ExecuteSkillRequest): Promise<ExecuteSkillResult> {
  const res = await client.post<ApiResponse<ExecuteSkillResult>>('/skills/execute', data);
  return res.data;
}

/** 获取 Skill 执行结果（用于轮询） */
export async function getExecutionResult(executionId: string): Promise<ExecuteSkillResult> {
  const res = await client.get<ApiResponse<ExecuteSkillResult>>(`/skills/executions/${executionId}`);
  return res.data;
}

/** 导出 Skill 为 .zip 下载 */
export async function exportSkillPackage(id: string): Promise<void> {
  const baseURL = import.meta.env.VITE_API_BASE_URL || '/ontomind/api/v1';
  // 浏览器原生 <a> 下载无法携带 Authorization 头，需通过 query string 传递 token，
  // 后端 JwtAuthenticationFilter 已支持从 ?token= 兜底提取（与 backup.ts 的 downloadBackup 一致）
  const token = getToken();
  const a = document.createElement('a');
  a.href = `${baseURL}/skills/${id}/export?token=${encodeURIComponent(token || '')}`;
  a.download = `skill_${id}.zip`;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
}

/** Skill 版本历史 */
export interface SkillVersionDto {
  id: string;
  skillId: string;
  versionNumber: number;
  markdownSnapshot: string;
  changeDescription?: string;
  changedBy?: string;
  createdAt?: string;
}

export async function getSkillVersions(id: string): Promise<SkillVersionDto[]> {
  const res = await client.get<ApiResponse<SkillVersionDto[]>>(`/skills/${id}/versions`);
  return res.data;
}

/** 获取单个 Skill 版本详情 */
export async function getSkillVersion(id: string, versionId: string): Promise<SkillVersionDto> {
  const res = await client.get<ApiResponse<SkillVersionDto>>(`/skills/${id}/versions/${versionId}`);
  return res.data;
}

/** 删除 Skill 版本 */
export async function deleteSkillVersion(id: string, versionId: string): Promise<void> {
  await client.delete(`/skills/${id}/versions/${versionId}`);
}

/** Skill 版本对比 */
export async function diffSkillVersions(
  id: string,
  versionId: string,
  compareId: string,
): Promise<{
  version1: { versionNumber: number; changedBy: string; createdAt: string };
  version2: { versionNumber: number; changedBy: string; createdAt: string };
  content1: string;
  content2: string;
}> {
  const res = await client.get<ApiResponse<any>>(
    `/skills/${id}/versions/${versionId}/diff?compare=${compareId}`,
  );
  return res.data;
}

// ========================================
// Skill 附属文件管理
// ========================================

/** Skill 附属文件 DTO */
export interface SkillFileDto {
  id: string;
  skillId: string;
  fileName: string;
  fileType: string;
  /** 文件正文；列表接口返回 null，正文由 getSkillFile 按需返回 */
  content?: string | null;
  /** 是否为二进制文件（二进制内容以 Base64 编码存储在 content 中） */
  binary?: boolean;
  createdAt?: string;
  updatedAt?: string;
}

/** Skill 文件版本快照 DTO */
export interface SkillFileVersionDto {
  id: string;
  skillFileId: string;
  versionNumber: number;
  contentSnapshot: string;
  changeDescription?: string;
  changedBy?: string;
  createdAt?: string;
}

/** 获取 Skill 文件列表 */
export async function getSkillFiles(skillId: string): Promise<SkillFileDto[]> {
  const res = await client.get<ApiResponse<SkillFileDto[]>>(`/skills/${skillId}/files`);
  return res.data;
}

/** 获取单个 Skill 文件 */
export async function getSkillFile(skillId: string, fileId: string): Promise<SkillFileDto> {
  const res = await client.get<ApiResponse<SkillFileDto>>(`/skills/${skillId}/files/${fileId}`);
  return res.data;
}

/** 创建 Skill 文件（JSON body） */
export async function createSkillFile(
  skillId: string,
  data: { fileName: string; fileType?: string; content?: string },
): Promise<SkillFileDto> {
  const res = await client.post<ApiResponse<SkillFileDto>>(`/skills/${skillId}/files`, data);
  return res.data;
}

/** 上传文件到 Skill（multipart，支持上传进度回调） */
export async function uploadSkillFile(
  skillId: string,
  file: File,
  onProgress?: (percent: number) => void,
): Promise<SkillFileDto> {
  const formData = new FormData();
  formData.append('file', file);
  // 不手动设置 Content-Type：让浏览器自动带上 multipart/form-data 的 boundary 参数。
  // 手动设置（缺 boundary）会让 XHR 把 FormData 序列化成小体积字符串，
  // 导致 onUploadProgress 在真实文件字节传输前就跳到 100%（与 fileUpload 上传保持一致）。
  const res = await client.post<ApiResponse<SkillFileDto>>(
    `/skills/${skillId}/files/upload`,
    formData,
    {
      onUploadProgress: (e) => {
        if (onProgress && e.total) {
          onProgress(Math.round((e.loaded / e.total) * 100));
        }
      },
    },
  );
  return res.data;
}

/** 下载 Skill 文件（原生 <a> 直连；二进制文件由后端 Base64 解码返回原始字节） */
export function downloadSkillFile(skillId: string, fileId: string, fileName: string): void {
  const token = getToken();
  const url = `/ontomind/api/v1/skills/${skillId}/files/${fileId}/download?token=${encodeURIComponent(token || '')}`;
  const link = document.createElement('a');
  link.href = url;
  link.download = fileName;
  document.body.appendChild(link);
  link.click();
  document.body.removeChild(link);
}

/** 更新 Skill 文件内容 */
export async function updateSkillFileContent(
  skillId: string,
  fileId: string,
  content: string,
  changeDescription?: string,
  changedBy?: string,
  createNewVersion?: boolean,
  versionId?: string | null,
): Promise<SkillFileDto> {
  const body: Record<string, string> = {
    content,
    changeDescription: changeDescription || '',
    changedBy: changedBy || '',
    createNewVersion: String(createNewVersion !== false),
  };
  if (versionId) {
    body.versionId = versionId;
  }
  const res = await client.put<ApiResponse<SkillFileDto>>(`/skills/${skillId}/files/${fileId}/content`, body);
  return res.data;
}

/** 重命名 Skill 文件 */
export async function renameSkillFile(
  skillId: string,
  fileId: string,
  newName: string,
): Promise<SkillFileDto> {
  const res = await client.put<ApiResponse<SkillFileDto>>(`/skills/${skillId}/files/${fileId}/rename`, {
    newName,
  });
  return res.data;
}

/** 删除 Skill 文件 */
export async function deleteSkillFile(skillId: string, fileId: string): Promise<void> {
  await client.delete(`/skills/${skillId}/files/${fileId}`);
}

/** 获取 Skill 文件版本历史 */
export async function getSkillFileVersions(
  skillId: string,
  fileId: string,
): Promise<SkillFileVersionDto[]> {
  const res = await client.get<ApiResponse<SkillFileVersionDto[]>>(
    `/skills/${skillId}/files/${fileId}/versions`,
  );
  return res.data;
}

/** 获取单个 Skill 文件版本详情 */
export async function getSkillFileVersion(
  skillId: string,
  fileId: string,
  versionId: string,
): Promise<SkillFileVersionDto> {
  const res = await client.get<ApiResponse<SkillFileVersionDto>>(
    `/skills/${skillId}/files/${fileId}/versions/${versionId}`,
  );
  return res.data;
}

/** 删除 Skill 文件版本 */
export async function deleteSkillFileVersion(
  skillId: string,
  fileId: string,
  versionId: string,
): Promise<void> {
  await client.delete(`/skills/${skillId}/files/${fileId}/versions/${versionId}`);
}

/** Skill 版本文件快照 DTO（含 fileName/fileType，用于版本切换时还原文件列表） */
export interface SkillVersionFileDto {
  id: string;
  skillFileId: string;
  skillVersionId: string;
  versionNumber: number;
  contentSnapshot: string;
  fileName: string;
  fileType: string;
  changeDescription?: string;
  changedBy?: string;
  createdAt?: string;
}

/** 获取指定 Skill 版本下的文件列表（用于版本切换） */
export async function getSkillVersionFiles(
  skillId: string,
  versionId: string,
): Promise<SkillVersionFileDto[]> {
  const res = await client.get<ApiResponse<SkillVersionFileDto[]>>(
    `/skills/${skillId}/versions/${versionId}/files`,
  );
  return res.data;
}
