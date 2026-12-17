import client from './client';
import type { ApiResponse } from '@/types';

export interface SopDto {
  id: string;
  ontologyId?: string;
  name: string;
  description?: string;
  requirement?: string;
  markdownContent?: string;
  skillId?: string;
  status: 'DRAFT' | 'ACTIVE' | 'DEPRECATED';
  createdAt?: string;
  updatedAt?: string;
}

export interface SopVersionDto {
  id: string;
  sopId: string;
  versionNumber: number;
  markdownSnapshot: string;
  changeDescription?: string;
  changedBy?: string;
  createdAt?: string;
}

export interface SopRequirementVersionDto {
  id: string;
  sopId: string;
  versionNumber: number;
  requirement: string;
  changeDescription?: string;
  changedBy?: string;
  createdAt?: string;
}

export interface GenerateSopInput {
  requirement: string;
  ontologyId?: string;
  name?: string;
}

export interface GenerateSkillResult {
  skillId: string;
  skillName: string;
  markdown: string;
  success: boolean;
}

/** 获取 SOP 列表 */
export async function listSops(): Promise<{ items: SopDto[]; total: number }> {
  // 使用大 size 获取全量数据
  const res: any = await client.get('/sops', { params: { size: 9999 } });
  // 兼容新旧格式：新格式为 {content, totalElements, ...}, 旧格式为数组
  const payload = res?.data ?? res;
  if (Array.isArray(payload)) return { items: payload, total: payload.length };
  return {
    items: payload?.content || [],
    total: payload?.totalElements ?? payload?.content?.length ?? 0,
  };
}

/** 获取 SOP 详情 */
export async function getSop(id: string): Promise<SopDto> {
  const res = await client.get<ApiResponse<SopDto>>(`/sops/${id}`);
  return res.data;
}

/** 创建 SOP */
export async function createSop(data: Partial<SopDto>): Promise<SopDto> {
  const res = await client.post<ApiResponse<SopDto>>('/sops', data);
  return res.data;
}

/** 更新 SOP */
export async function updateSop(id: string, data: Partial<SopDto>): Promise<SopDto> {
  const res = await client.put<ApiResponse<SopDto>>(`/sops/${id}`, data);
  return res.data;
}

/** 删除 SOP */
export async function deleteSop(id: string): Promise<void> {
  await client.delete(`/sops/${id}`);
}

/** 保存业务需求描述 */
export async function saveSopRequirement(
  id: string,
  requirement: string,
  changeDescription?: string,
  changedBy?: string,
  createNewVersion?: boolean,
  versionId?: string | null,
): Promise<SopDto> {
  const body: Record<string, string> = {
    requirement,
    changeDescription: changeDescription || '',
    changedBy: changedBy || '',
    createNewVersion: String(createNewVersion !== false),
  };
  if (versionId) {
    body.versionId = versionId;
  }
  const res = await client.put<ApiResponse<SopDto>>(`/sops/${id}/requirement`, body);
  return res.data;
}

/** 获取业务需求版本历史 */
export async function getRequirementVersions(id: string): Promise<SopRequirementVersionDto[]> {
  const res = await client.get<ApiResponse<SopRequirementVersionDto[]>>(`/sops/${id}/requirement-versions`);
  return res.data;
}

/** 获取指定版本的业务需求 */
export async function getRequirementVersion(id: string, versionId: string): Promise<SopRequirementVersionDto> {
  const res = await client.get<ApiResponse<SopRequirementVersionDto>>(`/sops/${id}/requirement-versions/${versionId}`);
  return res.data;
}

/** 删除业务需求版本 */
export async function deleteRequirementVersion(id: string, versionId: string): Promise<void> {
  await client.delete(`/sops/${id}/requirement-versions/${versionId}`);
}

/** 获取指定 SOP 版本详情 */
export async function getSopVersion(id: string, versionId: string): Promise<SopVersionDto> {
  const res = await client.get<ApiResponse<SopVersionDto>>(`/sops/${id}/versions/${versionId}`);
  return res.data;
}

/** 删除 SOP 版本 */
export async function deleteSopVersion(id: string, versionId: string): Promise<void> {
  await client.delete(`/sops/${id}/versions/${versionId}`);
}

/** 保存 SOP Markdown */
export async function saveSopMarkdown(
  id: string,
  markdownContent: string,
  changeDescription?: string,
  changedBy?: string,
  createNewVersion?: boolean,
  versionId?: string | null,
): Promise<SopDto> {
  const body: Record<string, string> = {
    markdownContent,
    changeDescription: changeDescription || '',
    changedBy: changedBy || '',
    createNewVersion: String(createNewVersion !== false),
  };
  if (versionId) {
    body.versionId = versionId;
  }
  const res = await client.put<ApiResponse<SopDto>>(`/sops/${id}/markdown`, body);
  return res.data;
}

/** LLM 生成 SOP */
export async function generateSop(input: GenerateSopInput): Promise<{ markdown: string; success: boolean }> {
  const res = await client.post<ApiResponse<{ markdown: string; success: boolean }>>('/sops/generate', input);
  return res.data;
}

/** LLM 生成 SOP → SKILL.md，可选传入 markdownContent 跳过 LLM 调用 */
export async function generateSkillFromSop(
  id: string,
  markdownContent?: string,
  changedBy?: string,
  ontologyName?: string,
): Promise<GenerateSkillResult> {
  const res = await client.post<ApiResponse<GenerateSkillResult>>(`/sops/${id}/compile`, {
    markdownContent: markdownContent || '',
    changedBy: changedBy || '',
    ontologyName: ontologyName || '',
  });
  return res.data;
}

/** 合流自演进技能：将用户在 Agent 对话中自演进的 SKILL.md 回写为共享 Skill 的新版本快照
 *  @param changedBy 操作人（谁执行合流）
 *  @param sourceUser 原作者（被合流副本的归属人，管理员代合流他人副本时保留）
 */
export async function mergeSkillFromSop(
  id: string,
  markdownContent: string,
  changedBy?: string,
  sourceUser?: string,
): Promise<{ skillId: string; skillName: string; changedBy: string; success: boolean }> {
  const res = await client.post<ApiResponse<{ skillId: string; skillName: string; changedBy: string; success: boolean }>>(
    `/sops/${id}/merge-skill`,
    {
      markdownContent: markdownContent || '',
      changedBy: changedBy || '',
      sourceUser: sourceUser || '',
    },
  );
  return res.data;
}

/** 获取 SOP 版本历史 */
export async function getSopVersions(id: string): Promise<SopVersionDto[]> {
  const res = await client.get<ApiResponse<SopVersionDto[]>>(`/sops/${id}/versions`);
  return res.data;
}

/** 获取默认提示词 */
export async function getDefaultPrompt(): Promise<{
  sopGeneratePrompt: string;
  skillGeneratePrompt: string;
}> {
  const res = await client.get<ApiResponse<{
    sopGeneratePrompt: string;
    skillGeneratePrompt: string;
  }>>('/sops/default-prompt');
  return res.data;
}

/** SSE 流式生成 SOP */
export async function generateSopStream(
  requirement: string,
  name: string | undefined,
  ontologyName: string | undefined,
  systemPrompt: string,
  model: string,
  onToken: (content: string) => void,
  onDone: () => void,
  onError: (error: string) => void,
  signal?: AbortSignal,
): Promise<void> {
  const baseURL = '/ontomind/api/v1';
  const token = (await import('@/utils/auth')).getToken();

  const url = `${baseURL}/sops/generate/stream`;
  const response = await fetch(url, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify({
      requirement,
      name: name || '',
      ontologyName: ontologyName || '',
      systemPrompt,
      model: model || '',
    }),
    signal,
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
  let currentDataLines: string[] = [];  // 累积同一事件的多行 data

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
        // 累积 data 行，等事件结束时一起处理
        currentDataLines.push(line.substring(5).trimStart());
      } else if (line === '' && currentEvent) {
        // 空行 = SSE 事件边界，flush 累积的 data
        const data = currentDataLines.join('\n');
        if (currentEvent === 'error') {
          try {
            const err = JSON.parse(data.trim());
            onError(err.message || '未知错误');
          } catch { onError(data.trim() || '流式输出错误'); }
          return;
        }
        if (currentEvent === 'done' || data.trim() === '{}') {
          onDone();
          return;
        }
        if (currentEvent === 'token' && data) {
          onToken(data);
        }
        currentEvent = '';
        currentDataLines = [];
      }
    }
  }
  onDone();
}

/** SSE 流式生成 SKILL.md */
export async function generateSkillStream(
  sopId: string,
  systemPrompt: string,
  model: string,
  ontologyName: string,
  onToken: (content: string) => void,
  onDone: () => void,
  onError: (error: string) => void,
  signal?: AbortSignal,
): Promise<void> {
  const baseURL = '/ontomind/api/v1';
  const token = (await import('@/utils/auth')).getToken();

  const url = `${baseURL}/sops/${sopId}/compile/stream`;
  const response = await fetch(url, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify({
      systemPrompt,
      model: model || '',
      ontologyName: ontologyName || '',
    }),
    signal,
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
  let currentDataLines: string[] = [];  // 累积同一事件的多行 data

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
        // 累积 data 行，等事件结束时一起处理
        currentDataLines.push(line.substring(5).trimStart());
      } else if (line === '' && currentEvent) {
        // 空行 = SSE 事件边界，flush 累积的 data
        const data = currentDataLines.join('\n');
        if (currentEvent === 'error') {
          try {
            const err = JSON.parse(data.trim());
            onError(err.message || '未知错误');
          } catch { onError(data.trim() || '流式输出错误'); }
          return;
        }
        if (currentEvent === 'done' || data.trim() === '{}') {
          onDone();
          return;
        }
        if (currentEvent === 'token' && data) {
          onToken(data);
        }
        currentEvent = '';
        currentDataLines = [];
      }
    }
  }
  onDone();
}

/** 版本对比 */
export async function diffSopVersions(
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
    `/sops/${id}/versions/${versionId}/diff?compare=${compareId}`,
  );
  return res.data;
}
