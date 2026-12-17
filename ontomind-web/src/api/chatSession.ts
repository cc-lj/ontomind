import client from './client';
import type { ApiResponse } from '@/types';

export interface ChatSessionDto {
  id: string;
  username: string;
  title: string;
  chatType: string;
  configJson: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface ChatMessageDto {
  id: string;
  sessionId: string;
  role: string;
  content: string;
  metadataJson: string | null;
  createdAt: string;
}

export interface CreateSessionParams {
  chatType: string;
  title?: string;
  configJson?: string;
}

export interface SaveMessageInput {
  role: string;
  content: string;
  metadata?: Record<string, any>;
}

/** 获取当前用户指定类型的会话列表 */
export async function listSessions(chatType: string): Promise<ChatSessionDto[]> {
  const res = await client.get<ApiResponse<ChatSessionDto[]>>('/chat-sessions', {
    params: { chatType },
  });
  return res.data;
}

/** 创建新会话 */
export async function createSession(data: CreateSessionParams): Promise<ChatSessionDto> {
  const res = await client.post<ApiResponse<ChatSessionDto>>('/chat-sessions', data);
  return res.data;
}

/** 获取会话详情 */
export async function getSession(id: string): Promise<ChatSessionDto> {
  const res = await client.get<ApiResponse<ChatSessionDto>>(`/chat-sessions/${id}`);
  return res.data;
}

/** 更新会话（标题/配置） */
export async function updateSession(
  id: string,
  data: { title?: string; configJson?: string },
): Promise<ChatSessionDto> {
  const res = await client.put<ApiResponse<ChatSessionDto>>(`/chat-sessions/${id}`, data);
  return res.data;
}

/** 删除会话 */
export async function deleteSession(id: string): Promise<void> {
  await client.delete(`/chat-sessions/${id}`);
}

/** 批量删除会话（当前用户） */
export async function deleteSessions(ids: string[]): Promise<void> {
  await client.post('/chat-sessions/batch-delete', { ids });
}

/** 保存会话的全部消息（替换） */
export async function saveMessages(
  sessionId: string,
  messages: SaveMessageInput[],
): Promise<ChatMessageDto[]> {
  const res = await client.put<ApiResponse<ChatMessageDto[]>>(
    `/chat-sessions/${sessionId}/messages`,
    messages,
  );
  return res.data;
}

/** 获取会话的消息列表；limit 非空时只取最近 N 条（升序返回）；beforeId 非空时取「早于该消息」的 N 条（游标分页，供向上滚动渐进加载历史） */
export async function getMessages(
  sessionId: string,
  limit?: number,
  beforeId?: string,
): Promise<ChatMessageDto[]> {
  const res = await client.get<ApiResponse<ChatMessageDto[]>>(
    `/chat-sessions/${sessionId}/messages`,
    { params: { ...(limit != null ? { limit } : {}), ...(beforeId ? { beforeId } : {}) } },
  );
  return res.data;
}

/** 追加消息（后端按 metadata.clientId 幂等 upsert，主值守会话超量自动归档） */
export async function appendMessages(
  sessionId: string,
  messages: SaveMessageInput[],
): Promise<ChatMessageDto[]> {
  const res = await client.post<ApiResponse<ChatMessageDto[]>>(
    `/chat-sessions/${sessionId}/messages/append`,
    messages,
  );
  return res.data;
}
