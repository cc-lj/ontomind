import client from './client';
import type { ApiResponse } from '@/types';

export interface AgentUserSkillDto {
  id: string;
  skillName: string;
  description?: string;
  tag?: string;
  prompt?: string;
  createdAt?: string;
}

export interface AddSkillInput {
  skillName: string;
  description?: string;
  tag?: string;
  prompt?: string;
}

/** 获取当前用户的所有技能（我的技能） */
export async function listUserSkills(): Promise<AgentUserSkillDto[]> {
  const res = await client.get<ApiResponse<AgentUserSkillDto[]>>('/agent-skills');
  return res.data;
}

/** 添加技能到"我的技能" */
export async function addUserSkill(data: AddSkillInput): Promise<AgentUserSkillDto> {
  const res = await client.post<ApiResponse<AgentUserSkillDto>>('/agent-skills', data);
  return res.data;
}

/** 从"我的技能"中移除指定技能 */
export async function removeUserSkill(skillName: string): Promise<void> {
  await client.delete(`/agent-skills/by-name/${encodeURIComponent(skillName)}`);
}
