import client from './client';
import type { ApiResponse } from '@/types';

export interface IamOrganization {
  id: string;
  name: string;
  description?: string;
  groupNames?: string[];
}

export interface IamRole {
  id: string;
  name: string;
  description?: string;
  isBuiltin?: boolean;
  permissions?: string;
  policyNames?: string[];
}

export interface IamPolicy {
  id: string;
  name: string;
  scopeType: string;
  scopeId: string;
  effect: string;
  action: string;
  resourceType: string;
  resourcePattern: string;
  classPattern?: string;
  conditionJson?: string;
  priority?: number;
  isBuiltin?: boolean;
}

export interface IamIdentity {
  id: string;
  source: string;
  externalId?: string;
  localUserId?: string;
  displayName?: string;
}

export interface IamGroup {
  id: string;
  name: string;
  description?: string;
  organizationId: string;
  roleNames?: string[];
}

// ===== 组织 =====
export async function listOrganizations(): Promise<IamOrganization[]> {
  const res = await client.get<ApiResponse<IamOrganization[]>>('/iam/organizations');
  return res.data;
}
export async function createOrganization(data: Partial<IamOrganization>): Promise<IamOrganization> {
  const res = await client.post<ApiResponse<IamOrganization>>('/iam/organizations', data);
  return res.data;
}
export async function updateOrganization(id: string, data: Partial<IamOrganization>): Promise<IamOrganization> {
  const res = await client.put<ApiResponse<IamOrganization>>(`/iam/organizations/${id}`, data);
  return res.data;
}
export async function deleteOrganization(id: string): Promise<void> {
  await client.delete(`/iam/organizations/${id}`);
}
export async function batchDeleteOrganizations(ids: string[]): Promise<void> {
  await client.post('/iam/organizations/batch-delete', ids);
}
export async function setOrganizationGroups(id: string, groupIds: string[]): Promise<void> {
  await client.put(`/iam/organizations/${id}/groups`, { groupIds });
}

// ===== 角色 =====
export async function listRoles(): Promise<IamRole[]> {
  const res = await client.get<ApiResponse<IamRole[]>>('/iam/roles');
  return res.data;
}
export async function createRole(data: Partial<IamRole>): Promise<IamRole> {
  const res = await client.post<ApiResponse<IamRole>>('/iam/roles', data);
  return res.data;
}
export async function updateRole(id: string, data: Partial<IamRole>): Promise<IamRole> {
  const res = await client.put<ApiResponse<IamRole>>(`/iam/roles/${id}`, data);
  return res.data;
}
export async function deleteRole(id: string): Promise<void> {
  await client.delete(`/iam/roles/${id}`);
}
export async function batchDeleteRoles(ids: string[]): Promise<void> {
  await client.post('/iam/roles/batch-delete', ids);
}

// ===== 身份 / 组（授权选择器下拉） =====
export async function listIdentities(): Promise<IamIdentity[]> {
  const res = await client.get<ApiResponse<IamIdentity[]>>('/iam/identities');
  return res.data;
}
export async function listGroups(): Promise<IamGroup[]> {
  const res = await client.get<ApiResponse<IamGroup[]>>('/iam/groups/all');
  return res.data;
}
export async function createGroup(data: Partial<IamGroup>): Promise<IamGroup> {
  const res = await client.post<ApiResponse<IamGroup>>('/iam/groups', data);
  return res.data;
}
export async function updateGroup(id: string, data: Partial<IamGroup>): Promise<IamGroup> {
  const res = await client.put<ApiResponse<IamGroup>>(`/iam/groups/${id}`, data);
  return res.data;
}
export async function deleteGroup(id: string): Promise<void> {
  await client.delete(`/iam/groups/${id}`);
}
export async function batchDeleteGroups(ids: string[]): Promise<void> {
  await client.post('/iam/groups/batch-delete', ids);
}
export async function listGroupMembers(groupId: string): Promise<IamIdentity[]> {
  const res = await client.get<ApiResponse<IamIdentity[]>>(`/iam/groups/${groupId}/members`);
  return res.data;
}
export async function addGroupMember(groupId: string, userId: string): Promise<void> {
  await client.post(`/iam/groups/${groupId}/members`, { userId });
}
export async function removeGroupMember(groupId: string, userId: string): Promise<void> {
  await client.delete(`/iam/groups/${groupId}/members/${userId}`);
}
export async function listGroupRoles(groupId: string): Promise<IamRole[]> {
  const res = await client.get<ApiResponse<IamRole[]>>(`/iam/groups/${groupId}/roles`);
  return res.data;
}
export async function setGroupRoles(groupId: string, roleIds: string[]): Promise<void> {
  await client.put(`/iam/groups/${groupId}/roles`, { roleIds });
}

// ===== 数据策略 =====
export async function listPolicies(): Promise<IamPolicy[]> {
  const res = await client.get<ApiResponse<IamPolicy[]>>('/iam/policies');
  return res.data;
}
export async function createPolicy(data: Partial<IamPolicy>): Promise<IamPolicy> {
  const res = await client.post<ApiResponse<IamPolicy>>('/iam/policies', data);
  return res.data;
}
export async function updatePolicy(id: string, data: Partial<IamPolicy>): Promise<IamPolicy> {
  const res = await client.put<ApiResponse<IamPolicy>>(`/iam/policies/${id}`, data);
  return res.data;
}
export async function deletePolicy(id: string): Promise<void> {
  await client.delete(`/iam/policies/${id}`);
}
export async function batchDeletePolicies(ids: string[]): Promise<void> {
  await client.post('/iam/policies/batch-delete', ids);
}
export async function listRolePolicies(roleId: string): Promise<IamPolicy[]> {
  const res = await client.get<ApiResponse<IamPolicy[]>>(`/iam/roles/${roleId}/policies`);
  return res.data;
}
export async function setRolePolicies(roleId: string, policyIds: string[]): Promise<void> {
  await client.put(`/iam/roles/${roleId}/policies`, { policyIds });
}
