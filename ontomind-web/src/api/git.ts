import client from './client';

/**
 * Notebook AI Git 连接 API
 * 后端为 ontomind-server /api/v1/git-config + /api/v1/git-info
 */

export interface GitConnectionConfig {
  username?: string;
  gitlabBaseUrl?: string;
  projectId?: string;
  projectPath?: string;
  repoUrl?: string;
  branch?: string;
  /** 保存时提交的明文 token（新值才传，编辑时不回显） */
  token?: string;
  /** 掩码后的 token（仅回显，不参与保存），如 glpat-****h8k */
  tokenMasked?: string;
  createdAt?: string;
  updatedAt?: string;
}

export interface NotebookGitInfo {
  id: string;
  username: string;
  notebookId: string;
  projectFolder: string;
  branch: string;
  lastCommitHash?: string;
  lastCommitMessage?: string;
  lastCommitTime?: string;
  lastPushTime?: string;
}

/** 当前用户已保存的 Git 连接（不含 token），未配置返回 null */
export async function getGitConfig(): Promise<GitConnectionConfig | null> {
  const res = await client.get<any>('/git-config');
  return res.data ?? null;
}

/** 保存 Git 连接（token 仅在有值时更新，留空沿用旧 token） */
export async function saveGitConfig(data: Partial<GitConnectionConfig>): Promise<GitConnectionConfig> {
  const res = await client.put<any>('/git-config', data);
  return res.data;
}

/** 获取当前用户解密后的完整 token（点击眼睛显示时按需获取） */
export async function getGitToken(): Promise<{ token: string }> {
  const res = await client.get<any>('/git-config/token');
  return res.data ?? { token: '' };
}

/** 读取 GitLab 项目列表（临时，不落库） */
export async function listGitProjects(gitlabBaseUrl: string, token: string): Promise<any[]> {
  const res = await client.post<any>('/git-config/projects', { gitlabBaseUrl, token });
  return res.data ?? [];
}

/** 读取 GitLab 分支列表（临时，不落库） */
export async function listGitBranches(gitlabBaseUrl: string, token: string, projectId: string): Promise<any[]> {
  const res = await client.post<any>('/git-config/branches', { gitlabBaseUrl, token, projectId });
  return res.data ?? [];
}

/** 当前用户全部 notebook 工程的 git 信息 */
export async function listGitInfo(): Promise<NotebookGitInfo[]> {
  const res = await client.get<any>('/git-info/list');
  return res.data ?? [];
}
