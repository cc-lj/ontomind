import React, { useState, useEffect, useRef, useCallback } from 'react';
import { Input, Button, Select, Space, Typography, Tag, Spin, Empty, Card, Divider, Tooltip, Avatar, message as antMsg, Badge } from 'antd';
import {
  SendOutlined,
  ClearOutlined,
  StopOutlined,
  DatabaseOutlined,
  ThunderboltOutlined,
  ApartmentOutlined,
  PlusOutlined,
  DeleteOutlined,
  RobotOutlined,
  UserOutlined,
  HistoryOutlined,
  MergeCellsOutlined,
  EditOutlined,
} from '@ant-design/icons';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import rehypeRaw from 'rehype-raw';

import {
  listVectorKbs,
  listGraphKbs,
  listOntologyKbs,
  streamMultimodalQuery,
  KbOption,
  KbType,
  StreamEvent,
} from '@/api/multiModalKnowledge';
import { formatDateTime } from '@/utils/format';
import { getProviderList } from '@/api/model';
import { firstChatModelKey, isEmbeddingModel } from '@/utils/model';
import type { ModelProvider } from '@/types';
import { useChatQueue } from '@/hooks/useChatQueue';
import QueueStatusBar from '@/components/QueueStatusBar';
import QueuePanel from '@/components/QueuePanel';
import {
  createStream,
  updateStream,
  subscribeStream,
  getStreamState,
  isStreamActive,
  completeStream,
  cancelStream as cancelStreamMgr,
  loadStreamBuffer,
} from '@/services/streamManager';
import {
  listSessions,
  createSession as apiCreateSession,
  deleteSession as apiDeleteSession,
  updateSession as apiUpdateSession,
  appendMessages,
  getMessages,
} from '@/api/chatSession';

/** 单次加载会话消息的上限：防止超长会话全量拉取撑爆浏览器（更早消息仍在 DB，append 不删除故不丢） */
const MSG_LOAD_LIMIT = 500;

const { TextArea } = Input;
const { Title, Text, Paragraph } = Typography;

interface ChatMessage {
  id: string;
  /** 稳定幂等键：新消息=客户端 uid，落库后=后端 metadata.clientId，用于 upsert 去重 */
  clientId?: string;
  role: 'user' | 'assistant' | 'system';
  content: string;
  timestamp: string;
  /** 当前处理阶段文本，空字符串表示无活跃处理 */
  status?: string;
  metadata?: {
    intent?: string;
    confidence?: number;
    stepsCount?: number;
    durationMs?: number;
    error?: boolean;
  };
}

const NODE_STATUS_MAP: Record<string, string> = {
  intent: '正在识别意图...',
  plan: '正在制定执行计划...',
  execute: '正在执行知识查询...',
  synthesize: '正在生成回答...',
};

interface Session {
  id: string;
  name: string;
  messages: ChatMessage[];
  vectorKbIds: string[];
  graphKbIds: string[];
  ontologyKbIds: string[];
  createdAt: string;
  _messagesLoaded?: boolean;
}

const SESSIONS_KEY = 'ontomind_multimodal_sessions';
const ONTOLOGY_SELECTION_KEY = 'multimodal_selected_ontologies';

function generateId(): string {
  return `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
}

// 后端使用 UUID，前端 generateId() 生成 timestamp-random 格式，据此判断是否已持久化
function isLocalId(id: string): boolean {
  return !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id);
}

function parseConfig(configJson: string | null): Record<string, any> | null {
  if (!configJson) return null;
  try { return JSON.parse(configJson); } catch { return null; }
}

export default function MultiModalKnowledgeService() {
  // 向量库
  const [vectorKbOptions, setVectorKbOptions] = useState<KbOption[]>([]);
  const [vectorKbLoading, setVectorKbLoading] = useState(false);
  const [selectedVectorKbIds, setSelectedVectorKbIds] = useState<string[]>([]);

  // 图库
  const [graphKbOptions, setGraphKbOptions] = useState<KbOption[]>([]);
  const [graphKbLoading, setGraphKbLoading] = useState(false);
  const [selectedGraphKbIds, setSelectedGraphKbIds] = useState<string[]>([]);

  // 本体库
  const [ontologyKbOptions, setOntologyKbOptions] = useState<KbOption[]>([]);
  const [ontologyKbLoading, setOntologyKbLoading] = useState(false);
  const [selectedOntologyKbIds, setSelectedOntologyKbIds] = useState<string[]>(() => {
    try {
      const raw = localStorage.getItem(ONTOLOGY_SELECTION_KEY);
      return raw ? JSON.parse(raw) : [];
    } catch { return []; }
  });

  // 模型选择
  const [activeProviders, setActiveProviders] = useState<ModelProvider[]>([]);
  const [selectedModelKey, setSelectedModelKey] = useState<string>('');

  // 会话
  const [sessions, setSessions] = useState<Session[]>([]);
  const [activeSessionId, setActiveSessionId] = useState<string>('');

  const sessionsRef = useRef(sessions);
  sessionsRef.current = sessions;
  const persistTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  // ★ 持久化 sessionsRef 到 localStorage，合并 StreamManager 缓冲内容
  const persistNow = () => {
    if (persistTimerRef.current) { clearTimeout(persistTimerRef.current); persistTimerRef.current = null; }
    let sessionsToPersist = sessionsRef.current;
    // 合并 StreamManager 中仍在运行的流内容
    for (const s of sessionsToPersist) {
      const streamState = getStreamState(s.id);
      if (!streamState || !streamState.content) continue;
      const msgs = [...s.messages];
      const last = msgs[msgs.length - 1];
      if (last && last.role === 'assistant') {
        msgs[msgs.length - 1] = { ...last, content: streamState.content || last.content };
      }
      sessionsToPersist = sessionsToPersist.map(ss => ss.id === s.id ? { ...ss, messages: msgs } : ss);
    }
    try { localStorage.setItem(SESSIONS_KEY, JSON.stringify(sessionsToPersist)); } catch {}
  };

  // 输入
  const [inputValue, setInputValue] = useState('');
  const [loading, setLoading] = useState(false);

  const {
    queue, isProcessing,
    submit, removeFromQueue, completeCurrent, cancelCurrent,
  } = useChatQueue({ maxQueueSize: 10 });

  const messagesEndRef = useRef<HTMLDivElement>(null);
  const abortRef = useRef<AbortController | null>(null);

  useEffect(() => {
    loadAllKbs();
    loadSessions();
    loadActiveProviders();
  }, []);

  // ★ 组件卸载时应急持久化，不再 abort 流 — StreamManager 管理生命周期
  useEffect(() => {
    return () => {
      persistNow();
    };
  }, []);

  // ★ 订阅 StreamManager → React state 桥接
  useEffect(() => {
    if (!activeSessionId) return;
    const unsub = subscribeStream(activeSessionId, (streamState) => {
      if (!streamState.content && streamState.status === 'thinking') return;
      setSessions(prev => prev.map(s => {
        if (s.id !== streamState.sessionId) return s;
        const msgs = [...s.messages];
        const last = msgs[msgs.length - 1];
        if (!last || last.role !== 'assistant') return s;
        // 同步 content（流式输出）和 status
        if (streamState.content) last.content = streamState.content;
        if (streamState.status === 'done') last.status = '';
        else if (streamState.status === 'error') last.metadata = { ...last.metadata, error: true };
        return { ...s, messages: msgs };
      }));
    });
    return unsub;
  }, [activeSessionId]);

  // ★ 持久化本体库选择
  useEffect(() => {
    try {
      localStorage.setItem(ONTOLOGY_SELECTION_KEY, JSON.stringify(selectedOntologyKbIds));
    } catch { /* */ }
  }, [selectedOntologyKbIds]);

  // ★ 切换会话时恢复该会话的本体库选择
  useEffect(() => {
    if (!activeSessionId) return;
    const s = sessionsRef.current.find(s => s.id === activeSessionId);
    if (s?.ontologyKbIds?.length) {
      setSelectedOntologyKbIds(s.ontologyKbIds);
    }
  }, [activeSessionId]);

  const activeSession = sessions.find((s) => s.id === activeSessionId);

  useEffect(() => {
    messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [activeSession?.messages]);

  const loadAllKbs = useCallback(async () => {
    setVectorKbLoading(true);
    setGraphKbLoading(true);
    setOntologyKbLoading(true);
    try {
      const [vectorKbs, graphKbs, ontologyKbs] = await Promise.all([
        listVectorKbs(),
        listGraphKbs(),
        listOntologyKbs(),
      ]);
      setVectorKbOptions(vectorKbs.slice().sort((a, b) => a.label.localeCompare(b.label)));
      setGraphKbOptions(graphKbs.slice().sort((a, b) => a.label.localeCompare(b.label)));
      setOntologyKbOptions(ontologyKbs.slice().sort((a, b) => a.label.localeCompare(b.label)));
    } catch (err) {
      console.error('加载知识库列表失败:', err);
    } finally {
      setVectorKbLoading(false);
      setGraphKbLoading(false);
      setOntologyKbLoading(false);
    }
  }, []);

  const loadActiveProviders = useCallback(async () => {
    try {
      const allProviders = await getProviderList();
      const active = (allProviders || []).filter(
        (p) => p.status?.toUpperCase() === 'ACTIVE',
      );
      setActiveProviders(active);
      if (active.length > 0 && !selectedModelKey) {
        const key = firstChatModelKey(active);
        if (key) setSelectedModelKey(key);
      }
    } catch {
      /* silent */
    }
  }, [selectedModelKey]);

  // 从后端加载会话历史
  const [backendLoaded, setBackendLoaded] = useState(false);
  useEffect(() => {
    listSessions('multimodal')
      .then(async (backendSessions) => {
        if (backendSessions.length > 0) {
          // 阶段1：仅加载会话列表（不含消息），首条异步加载消息
          const mapped: Session[] = backendSessions.map((dto) => {
            const config = parseConfig(dto.configJson);
            const isDefaultTitle = !dto.title || dto.title === '新对话' || /^会话\s*\d*$/.test(dto.title);
            return {
              id: dto.id,
              name: !isDefaultTitle ? dto.title : (dto.title || '新对话'),
              messages: [],
              vectorKbIds: config?.vectorKbIds || [],
              graphKbIds: config?.graphKbIds || [],
              ontologyKbIds: config?.ontologyKbIds || [],
              createdAt: dto.createdAt,
              _messagesLoaded: false,
            };
          });
          // 获取最新会话（优先 sessionsRef，回退 localStorage 防竞态）
          const latestSessions = sessionsRef.current.length > 0
            ? sessionsRef.current
            : (() => { try { const raw = localStorage.getItem(SESSIONS_KEY); return raw ? JSON.parse(raw) : []; } catch { return []; } })();
          const backendIds = new Set(mapped.map((s) => s.id));
          // 以后端 updatedAt DESC 顺序为主，保留本地已加载的消息内容
          const merged: any[] = mapped.map((s) => {
            const local = latestSessions.find((ls: any) => ls.id === s.id);
            if (local && ((local as any)._messagesLoaded || local.messages?.length > 0)) {
              return { ...s, messages: local.messages, _messagesLoaded: true };
            }
            return s;
          });
          // 追加仅本地存在且未同步到后端的会话（如离线创建）
          const localOnly = latestSessions.filter((s: any) => !backendIds.has(s.id) && !mapped.find((m) => m.id === s.id));
          for (const ls of localOnly) {
            merged.push(ls);
          }
          setSessions(merged);
          // ★ 总是从后端加载，由 loadSessionMsgs 内部比较谁更完整
          const targetForLoad = activeSessionId
            ? merged.find(s => s.id === activeSessionId)
            : (merged.length > 0 ? merged[0] : null);
          if (targetForLoad) {
            if (!activeSessionId) setActiveSessionId(targetForLoad.id);
            loadSessionMsgs(targetForLoad.id);
          }
        } else if (sessionsRef.current.length > 0) {
          const latestSessions = sessionsRef.current;
          const syncResults = await Promise.allSettled(
            latestSessions.map((s) =>
              apiCreateSession({
                chatType: 'multimodal',
                title: s.name,
                configJson: JSON.stringify({
                  vectorKbIds: s.vectorKbIds,
                  graphKbIds: s.graphKbIds,
                  ontologyKbIds: s.ontologyKbIds,
                }),
              }),
            ),
          );
          const updated = latestSessions.map((s, i) => {
            const result = syncResults[i];
            if (result.status === 'fulfilled') {
              return { ...s, id: result.value.id };
            }
            return s;
          });
          setSessions(updated);
          saveSessions(updated);
          if (!activeSessionId && updated.length > 0) {
            setActiveSessionId(updated[0].id);
          }
        }
      })
      .catch(() => {})
      .finally(() => setBackendLoaded(true));
  }, []);

  /** 阶段2：按需加载指定会话的消息 */
  const loadSessionMsgs = useCallback(async (sessionId: string) => {
    try {
      const msgs = await getMessages(sessionId, MSG_LOAD_LIMIT);
      const messages: ChatMessage[] = msgs.map((m) => {
        const metadata = m.metadataJson ? JSON.parse(m.metadataJson) : undefined;
        return {
          id: m.id,
          clientId: metadata?.clientId || m.id,
          role: m.role as 'user' | 'assistant',
          content: m.content,
          timestamp: m.createdAt,
          metadata,
        };
      });
      const firstUserMsg = messages.find(m => m.role === 'user')?.content?.slice(0, 100);
      setSessions(prev => prev.map(s => {
        if (s.id !== sessionId) return s;
        const isDefaultTitle = !s.name || s.name === '新对话' || /^会话\s*\d*$/.test(s.name);
        // ★ 旧逻辑自动截断的标题(==首条消息前30字)恢复为完整100字并持久化
        const oldTruncated = !!firstUserMsg && firstUserMsg.length > 30 && s.name === firstUserMsg.slice(0, 30);
        // ★ 比较消息数量：后端更完整则用后端，否则保留本地
        const useMessages = messages.length >= s.messages.length ? messages : s.messages;
        const finalName = (!isDefaultTitle && !oldTruncated) ? s.name : (firstUserMsg || s.name || '新对话');
        if (oldTruncated) {
          apiUpdateSession(sessionId, { title: finalName }).catch(() => {});
        }
        return {
          ...s,
          messages: useMessages,
          _messagesLoaded: true,
          name: finalName,
        };
      }));
    } catch { /* 加载失败静默 */ }
  }, []);

  const loadSessions = () => {
    try {
      const raw = localStorage.getItem(SESSIONS_KEY);
      if (raw) {
        const parsed = JSON.parse(raw);
        // ★ 优先从 StreamManager 专用 key 恢复流内容，再为仍为空的 assistant 添加占位
        if (Array.isArray(parsed)) {
          for (const s of parsed) {
            const buf = loadStreamBuffer(SESSIONS_KEY, s.id);
            if (buf?.content) {
              const msgs = s.messages || [];
              const last = msgs[msgs.length - 1];
              if (last && last.role === 'assistant') {
                last.content = buf.content;
              }
            }
            for (const m of s.messages || []) {
              if (m.role === 'assistant' && !m.content) {
                // ★ 如果流仍在 StreamManager 中活跃，保留空内容让 subscribeStream 接管
                if (isStreamActive(s.id)) continue;
                m.status = '';
                m.content = '> 页面刷新，任务已中断';
              }
            }
          }
        }
        setSessions(parsed);
      }
    } catch {
      /* ignore */
    }
  };

  /** 持久化会话到 state + localStorage。
   *  @param onlyId 仅替换此 ID 的 session，其他全部保留 prev 版本（防止覆盖并发 SSE 更新）。
   *                不传则用 full 模式：按 messages.length 保留更多消息的版本。 */
  const saveSessions = (updated: Session[], onlyId?: string) => {
    setSessions(prev => {
      let merged: Session[];
      if (onlyId) {
        const target = updated.find(s => s.id === onlyId);
        merged = prev.map(ps => ps.id === onlyId ? (target || ps) : ps);
        if (target && !prev.find(ps => ps.id === onlyId)) merged.unshift(target);
      } else {
        const updatedMap = new Map(updated.map(s => [s.id, s]));
        merged = prev.map(ps => {
          const us = updatedMap.get(ps.id);
          if (!us) return ps;
          if (ps.messages.length > us.messages.length) return ps;
          return us;
        });
        for (const s of updated) {
          if (!prev.find(ps => ps.id === s.id)) merged.push(s);
        }
      }
      try { localStorage.setItem(SESSIONS_KEY, JSON.stringify(merged)); } catch {}
      return merged;
    });
  };

  const newSession = async () => {
    const tempName = `会话 ${sessions.length + 1}`;
    const localId = generateId();
    const session: Session = {
      id: localId,
      name: tempName,
      messages: [],
      vectorKbIds: selectedVectorKbIds,
      graphKbIds: selectedGraphKbIds,
      ontologyKbIds: selectedOntologyKbIds,
      createdAt: new Date().toISOString(),
      _messagesLoaded: true,
    };
    saveSessions([session, ...sessions], localId);
    setActiveSessionId(localId);
    try {
      const created = await apiCreateSession({
        chatType: 'multimodal',
        title: tempName,
        configJson: JSON.stringify({
          vectorKbIds: session.vectorKbIds,
          graphKbIds: session.graphKbIds,
          ontologyKbIds: session.ontologyKbIds,
        }),
      });
      setSessions(prev => {
        const updated = prev.map(s => s.id === localId ? { ...s, id: created.id } : s);
        localStorage.setItem(SESSIONS_KEY, JSON.stringify(updated));
        return updated;
      });
      if (activeSessionId === localId) {
        setActiveSessionId(created.id);
      }
    } catch {
      // 后端不可用时仍可使用本地会话
    }
  };

  const deleteSession = (id: string) => {
    setSessions(prev => {
      const next = prev.filter(s => s.id !== id);
      try { localStorage.setItem(SESSIONS_KEY, JSON.stringify(next)); } catch {}
      return next;
    });
    setActiveSessionId(prev => {
      if (prev !== id) return prev;
      const latest = sessionsRef.current.filter(s => s.id !== id);
      return latest.length > 0 ? latest[0].id : '';
    });
    apiDeleteSession(id).catch(() => {});
  };

  // ★ 重命名会话标题（内联编辑）
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editingValue, setEditingValue] = useState('');

  const startRename = (session: Session) => {
    setEditingId(session.id);
    setEditingValue(session.name);
  };

  const commitRename = () => {
    if (editingId == null) return;
    const newName = editingValue.trim();
    if (newName) {
      setSessions(prev => {
        const updated = prev.map(s => s.id === editingId ? { ...s, name: newName } : s);
        try { localStorage.setItem(SESSIONS_KEY, JSON.stringify(updated)); } catch {}
        return updated;
      });
      apiUpdateSession(editingId, { title: newName }).catch((e) => { console.error('更新多模会话标题失败:', e); });
    }
    setEditingId(null);
  };

  const cancelRename = () => setEditingId(null);

  // ★ 执行单条查询（从 handleSend 提取的核心查询逻辑）
  const executeQuery = useCallback(async (content: string, taskId: string) => {
    let sessionId = activeSessionId;
    let currentSessions = [...sessionsRef.current];
    let currentSession = currentSessions.find((s) => s.id === sessionId);

    // 确保会话已在后端持久化
    if (!currentSession || isLocalId(sessionId)) {
      const tempName = currentSession?.name || `会话 ${sessionsRef.current.length + 1}`;
      try {
        const created = await apiCreateSession({
          chatType: 'multimodal',
          title: tempName,
          configJson: JSON.stringify({
            vectorKbIds: currentSession?.vectorKbIds || selectedVectorKbIds,
            graphKbIds: currentSession?.graphKbIds || selectedGraphKbIds,
            ontologyKbIds: currentSession?.ontologyKbIds || selectedOntologyKbIds,
          }),
        });
        sessionId = created.id;
      } catch {
        sessionId = sessionId || generateId();
      }
      currentSession = {
        id: sessionId,
        name: tempName,
        messages: currentSession?.messages || [],
        vectorKbIds: selectedVectorKbIds,
        graphKbIds: selectedGraphKbIds,
        ontologyKbIds: selectedOntologyKbIds,
        createdAt: new Date().toISOString(),
      };
      currentSessions = [currentSession, ...currentSessions.filter(s => s.id !== sessionId)];
    }

    // 新增用户消息到聊天列表
    currentSession.messages = [...currentSession.messages, {
      id: `m_${Date.now()}`, role: 'user' as const, content, timestamp: new Date().toISOString()
    }];
    const isFirstMessage = currentSession.messages.length <= 1;
    currentSession.vectorKbIds = selectedVectorKbIds;
    currentSession.graphKbIds = selectedGraphKbIds;
    currentSession.ontologyKbIds = selectedOntologyKbIds;
    saveSessions(currentSessions, sessionId);
    setActiveSessionId(sessionId);

    const assistantMsgId = `m_${Date.now() + 1}`;
    const assistantMsg: ChatMessage = { id: assistantMsgId, role: 'assistant', content: '', timestamp: new Date().toISOString() };
    saveSessions(
      currentSessions.map((s) => s.id === sessionId ? { ...s, messages: [...s.messages, assistantMsg] } : s),
      sessionId,
    );

    // ★ StreamManager: 创建模块级流，组件卸载后继续运行
    const { controller } = createStream(sessionId, assistantMsgId, SESSIONS_KEY);

    const onEvent = (event: StreamEvent) => {
      // ★ 同步流内容到 StreamManager（组件卸载后继续接收更新）
      if (event.type === 'token') {
        updateStream(sessionId, s => ({ ...s, content: (s.content || '') + (event.content || '') }));
      } else if (event.type === 'answer') {
        updateStream(sessionId, s => ({ ...s, content: s.content || event.content || '' }));
      } else if (event.type === 'error') {
        updateStream(sessionId, s => ({ ...s, status: 'error' as const }));
        completeStream(sessionId);
      } else if (event.type === 'done') {
        updateStream(sessionId, s => ({ ...s, status: 'done' as const }));
        completeStream(sessionId);
      }

      // React UI state 更新（组件在线时）
      setSessions((prev) =>
        prev.map((s) => {
          if (s.id !== sessionId) return s;
          const msgs = [...s.messages];
          const last = msgs[msgs.length - 1];
          if (!last || last.role !== 'assistant') return s;
          if (event.type === 'node_start') {
            last.status = NODE_STATUS_MAP[event.node || ''] || `正在处理: ${event.node}`;
          } else if (event.type === 'token') {
            last.content += event.content || ''; last.status = '';
          } else if (event.type === 'answer') {
            if (!last.content && event.content) last.content = event.content;
            last.status = '';
          } else if (event.type === 'node_complete') {
            if (event.node === 'intent') last.metadata = { ...last.metadata, intent: event.summary?.intent, confidence: event.summary?.confidence };
            else if (event.node === 'plan') last.metadata = { ...last.metadata, stepsCount: event.summary?.steps_count };
          } else if (event.type === 'error') {
            last.content += `\n\n> 请求出错: ${event.message}`;
            last.metadata = { ...last.metadata, error: true }; last.status = '';
          } else if (event.type === 'done') {
            if (event.durationMs != null) last.metadata = { ...last.metadata, durationMs: event.durationMs };
            if (event.intent) last.metadata = { ...last.metadata, intent: last.metadata?.intent || event.intent };
          }
          return { ...s, messages: msgs };
        }),
      );
      // ★ StreamManager 自行防抖持久化，此处不再调用 persistNow
    };

    const onError = (error: Error) => {
      setSessions((prev) =>
        prev.map((s) => {
          if (s.id !== sessionId) return s;
          const msgs = [...s.messages]; const last = msgs[msgs.length - 1];
          if (last && last.role === 'assistant') { last.content += `\n\n> 请求出错: ${error.message}`; last.metadata = { ...last.metadata, error: true }; }
          return { ...s, messages: msgs };
        }),
      );
      // ★ 立即持久化，防止组件卸载时 React 丢弃状态更新
      persistNow();
      // ★ 失败后触发下一条排队任务
      const nextContent = completeCurrent();
      if (nextContent) executeQuery(nextContent, `q_${Date.now()}_auto`);
    };

    const onDone = () => {
      if (isFirstMessage) {
        const newTitle = content.slice(0, 100);
        setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, name: newTitle } : s));
        apiUpdateSession(sessionId, { title: newTitle }).catch((e) => { console.error('更新多模会话标题失败:', e); });
      }
      setSessions((prev) => {
        const updated = prev.map((s) => {
          if (s.id !== sessionId) return s;
          const msgs = [...s.messages]; const last = msgs[msgs.length - 1];
          if (last && last.role === 'assistant') last.status = '';
          return { ...s, messages: msgs };
        });
        const sess = updated.find((s) => s.id === sessionId);
        if (sess && sess.messages.length > 0) {
          appendMessages(sess.id, sess.messages.map((m) => ({
            role: m.role, content: m.content, metadata: { ...(m.metadata || {}), clientId: m.clientId || m.id },
          }))).catch(() => {});
        }
        return updated;
      });
      // ★ 立即持久化
      persistNow();
      // ★ 完成后触发下一条排队任务
      const nextContent = completeCurrent();
      if (nextContent) executeQuery(nextContent, `q_${Date.now()}_auto`);
    };

    abortRef.current = streamMultimodalQuery(
      content, selectedVectorKbIds, selectedGraphKbIds, selectedOntologyKbIds,
      sessionId, selectedModelKey, onEvent, onError, onDone,
    );
  }, [activeSessionId, selectedVectorKbIds, selectedGraphKbIds, selectedOntologyKbIds, selectedModelKey, completeCurrent]);

  const handleSend = async () => {
    if (!inputValue.trim()) return;
    if (!selectedModelKey) { antMsg.warning('请先选择大模型'); return; }

    const result = submit(inputValue);
    if (!result.accepted) { antMsg.warning(result.reason || '队列已满，请等待'); return; }

    const userContent = inputValue;
    setInputValue('');

    if (result.status === 'queued') {
      // 排队消息仅在 QueuePanel 中显示
      return;
    }
    executeQuery(userContent, result.taskId);
  };

  const handleCancel = () => {
    abortRef.current?.abort();
    // ★ StreamManager: 同步取消状态
    if (activeSessionId) cancelStreamMgr(activeSessionId);
    // 标记最后一条助手消息为已取消
    setSessions((prev) => {
      const updated = prev.map((s) => {
        if (s.id !== activeSessionId) return s;
        const msgs = [...s.messages];
        const last = msgs[msgs.length - 1];
        if (last && last.role === 'assistant') {
          last.status = ''; // 清除进行中状态，防止显示「正在生成回答...」
          if (!last.content) last.content = '> 用户取消了本次请求';
          last.metadata = { ...last.metadata, error: true };
        }
        return { ...s, messages: msgs };
      });
      // ★ 立即持久化到 localStorage
      try { localStorage.setItem(SESSIONS_KEY, JSON.stringify(updated)); } catch {}
      return updated;
    });
    // ★ 取消当前任务后，自动开始下一个排队任务
    const nextContent = cancelCurrent();
    if (nextContent) executeQuery(nextContent, `q_${Date.now()}_auto`);
  };

  const intentColorMap: Record<string, string> = {
    sparql_query: 'blue',
    semantic_search: 'green',
    graph_analytics: 'purple',
    knowledge_fusion: 'orange',
    general_chat: 'default',
  };
  const intentLabelMap: Record<string, string> = {
    sparql_query: 'SPARQL 查询',
    semantic_search: '语义搜索',
    graph_analytics: '图分析',
    knowledge_fusion: '知识融合',
    general_chat: '通用对话',
  };

  return (
    <div style={{ display: 'flex', gap: 16, height: 'calc(100vh - 96px)' }}>
      {/* ========== 左侧面板：会话历史 ========== */}
      <Card
        style={{ width: 280, flexShrink: 0, display: 'flex', flexDirection: 'column' }}
        styles={{ body: { padding: 0, flex: 1, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}
      >
        <div style={{ padding: '12px 16px', borderBottom: '1px solid #f0f0f0' }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
            <Space>
              <MergeCellsOutlined style={{ color: '#1677ff', fontSize: 16 }} />
              <Text strong>多模知识服务</Text>
            </Space>
            <Button type="primary" size="small" icon={<PlusOutlined />} onClick={newSession}>
              新建对话
            </Button>
          </div>
        </div>

        <Divider style={{ margin: 0 }} />

        <div style={{ padding: '12px 16px', display: 'flex', alignItems: 'center', gap: 8, background: '#fafafa' }}>
          <HistoryOutlined style={{ color: '#666' }} />
          <Text strong style={{ fontSize: 14 }}>对话历史</Text>
        </div>

        <div style={{ flex: 1, overflow: 'auto', padding: '8px 0' }}>
          {sessions.length > 0 ? (
            sessions.map((s) => (
              <div
                key={s.id}
                onClick={() => { setActiveSessionId(s.id); if (!(s as any)._messagesLoaded && s.messages.length === 0) loadSessionMsgs(s.id); }}
                style={{
                  padding: '10px 16px',
                  cursor: 'pointer',
                  background: activeSessionId === s.id ? '#f5f5f5' : 'transparent',
                  borderRadius: 6,
                  display: 'flex',
                  justifyContent: 'space-between',
                  alignItems: 'center',
                }}
              >
                <div style={{ flex: 1, minWidth: 0 }}>
                  {editingId === s.id ? (
                    <Input
                      autoFocus
                      size="small"
                      value={editingValue}
                      onChange={(e) => setEditingValue(e.target.value)}
                      onPressEnter={commitRename}
                      onKeyDown={(e) => { if (e.key === 'Escape') cancelRename(); }}
                      onBlur={commitRename}
                      maxLength={200}
                      style={{ fontSize: 13 }}
                    />
                  ) : (
                    <Text ellipsis={{ tooltip: s.name }} style={{ fontSize: 13 }}>
                      {s.name}
                    </Text>
                  )}
                  <div style={{ marginTop: 2 }}>
                    <Text type="secondary" style={{ fontSize: 11 }}>
                      {s.messages.length} 条消息
                    </Text>
                    {(s.vectorKbIds.length > 0 ||
                      s.graphKbIds.length > 0 ||
                      s.ontologyKbIds.length > 0) && (
                      <Text type="secondary" style={{ fontSize: 11 }}>
                        {' · '}
                        {[
                          s.vectorKbIds.length > 0 && `${s.vectorKbIds.length}向量`,
                          s.graphKbIds.length > 0 && `${s.graphKbIds.length}图`,
                          s.ontologyKbIds.length > 0 && `${s.ontologyKbIds.length}本体`,
                        ]
                          .filter(Boolean)
                          .join(' ')}
                      </Text>
                    )}
                  </div>
                </div>
                <Space size={0}>
                  <Tooltip title="重命名">
                    <Button
                      type="text"
                      size="small"
                      icon={<EditOutlined />}
                      onClick={(e) => {
                        e.stopPropagation();
                        startRename(s);
                      }}
                    />
                  </Tooltip>
                  <Tooltip title="删除">
                    <Button
                      type="text"
                      size="small"
                      danger
                      icon={<DeleteOutlined />}
                      onClick={(e) => {
                        e.stopPropagation();
                        deleteSession(s.id);
                      }}
                    />
                  </Tooltip>
                </Space>
              </div>
            ))
          ) : (
            <Empty
              description="暂无对话"
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              style={{ marginTop: 40 }}
            />
          )}
        </div>
      </Card>

      {/* ========== 右侧对话区 ========== */}
      <Card
        style={{ flex: 1, display: 'flex', flexDirection: 'column', overflow: 'hidden' }}
        styles={{ body: { padding: 0, flex: 1, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}
        title={
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', width: '100%' }}>
            <Space>
              <MergeCellsOutlined style={{ color: '#1677ff' }} />
              <span>多模知识服务</span>

            </Space>
            <Tooltip title="清空对话">
              <Button
                type="text"
                size="small"
                icon={<ClearOutlined />}
                onClick={() => {
                  if (activeSession) {
                    saveSessions(
                      sessions.map((s) =>
                        s.id === activeSession.id ? { ...s, messages: [] } : s,
                      ),
                      activeSession.id,
                    );
                  }
                }}
                disabled={!activeSession?.messages.length}
              />
            </Tooltip>
          </div>
        }
      >
        {/* 消息列表 */}
        <div style={{ flex: 1, overflow: 'auto', padding: '16px 24px' }}>
          {!activeSession || activeSession.messages.length === 0 ? (
            <div
              style={{
                display: 'flex',
                flexDirection: 'column',
                alignItems: 'center',
                justifyContent: 'center',
                height: '100%',
              }}
            >
              <Empty
                image={
                  <MergeCellsOutlined style={{ fontSize: 48, color: '#d9d9d9' }} />
                }
                description={<span>开始新的对话</span>}
              >
                <Paragraph type="secondary" style={{ fontSize: 12 }}>
                  基于 LangGraph + Jena 的多模知识融合查询
                </Paragraph>
                <Paragraph type="secondary" style={{ fontSize: 11 }}>
                  向量检索 · 图分析 · 本体推理
                </Paragraph>
              </Empty>
            </div>
          ) : (
            activeSession.messages.map((msg, idx) => (
              <div
                key={idx}
                style={{
                  display: 'flex',
                  gap: 12,
                  marginBottom: 20,
                  justifyContent: msg.role === 'user' ? 'flex-end' : 'flex-start',
                }}
              >
                {msg.role !== 'user' && (
                  <Avatar
                    icon={msg.role === 'system' ? <ThunderboltOutlined /> : <RobotOutlined />}
                    style={{
                      background: msg.role === 'system' ? '#faad14' : '#722ed1',
                      flexShrink: 0,
                    }}
                  />
                )}
                <div
                  style={{
                    maxWidth: '70%',
                    minWidth: 0,
                    padding: '12px 16px',
                    borderRadius: 12,
                    background:
                      msg.role === 'user'
                        ? '#1677ff'
                        : msg.role === 'system'
                          ? '#fffbe6'
                          : '#f5f5f5',
                    color: msg.role === 'user' ? '#fff' : 'rgba(0,0,0,0.88)',
                    border: msg.role === 'system' ? '1px solid #ffe58f' : 'none',
                    overflow: 'hidden',
                    overflowWrap: 'break-word',
                    wordBreak: 'break-word',
                  }}
                >
                  {msg.role === 'assistant' && (msg.metadata?.intent || msg.metadata?.durationMs != null) && (
                    <div style={{ marginBottom: 6 }}>
                      {msg.metadata.intent && (
                        <Tag color={intentColorMap[msg.metadata.intent] || 'default'}>
                          {intentLabelMap[msg.metadata.intent] || msg.metadata.intent}
                        </Tag>
                      )}
                      {msg.metadata.confidence != null && (
                        <Tag>置信度: {(msg.metadata.confidence * 100).toFixed(0)}%</Tag>
                      )}
                      {msg.metadata.stepsCount != null && (
                        <Tag>{msg.metadata.stepsCount} 步计划</Tag>
                      )}
                      {msg.metadata.durationMs != null && (
                        <Tag color="green" style={{ fontSize: 11 }}>
                          耗时 {msg.metadata.durationMs >= 1000
                            ? `${(msg.metadata.durationMs / 1000).toFixed(1)}s`
                            : `${msg.metadata.durationMs}ms`}
                        </Tag>
                      )}
                      {msg.metadata.error && <Tag color="red">出错</Tag>}
                    </div>
                  )}

                  {msg.content ? (
                    <div
                      style={{ fontSize: 14, lineHeight: 1.7 }}
                      className="markdown-body"
                    >
                      {msg.role === 'user' ? (
                        <div style={{ whiteSpace: 'pre-wrap' }}>{msg.content}</div>
                      ) : (
                        <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw]}>
                          {msg.content}
                        </ReactMarkdown>
                      )}
                    </div>
                  ) : msg.status && msg.role !== 'user' ? (
                    <Space>
                      <Spin size="small" />
                      <Text type="secondary">{msg.status}</Text>
                    </Space>
                  ) : msg.role !== 'user' ? (
                    <Space>
                      <Spin size="small" />
                      <Text type="secondary">正在分析...</Text>
                    </Space>
                  ) : null}
                  {/* 时间戳 */}
                  <div style={{
                    fontSize: 11, marginTop: 6, opacity: 0.6,
                    display: 'flex', justifyContent: 'space-between', alignItems: 'center',
                  }}>
                    <span>{formatDateTime(msg.timestamp)}</span>
                  </div>
                </div>
                {msg.role === 'user' && (
                  <Avatar
                    icon={<UserOutlined />}
                    style={{ background: '#87d068', flexShrink: 0 }}
                  />
                )}
              </div>
            ))
          )}
          <div ref={messagesEndRef} />
        </div>

        {/* 输入区域 — 参考本体智能体设计 */}
        <div
          style={{
            padding: '16px 24px 24px',
            background:
              'linear-gradient(to top, #ffffff 0%, #ffffff 80%, transparent 100%)',
          }}
        >
          <div
            style={{
              maxWidth: 800,
              margin: '0 auto',
            }}
          >
            <QueuePanel queue={queue} onRemove={removeFromQueue} />

            {/* 选择器栏 — 输入框上方 */}
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: 8,
                marginBottom: 8,
                padding: '0 4px',
              }}
            >
              {/* 本体库选择器 */}
              {ontologyKbOptions.length > 0 ? (
                <Select
                  mode="multiple"
                  showSearch
                  optionFilterProp="label"
                  value={selectedOntologyKbIds}
                  onChange={setSelectedOntologyKbIds}
                  style={{ minWidth: 120, maxWidth: 220 }}
                  placeholder="本体库"
                  size="small"
                  maxTagCount={1}
                  allowClear
                  bordered={false}
                  suffixIcon={null}
                  popupMatchSelectWidth={280}
                >
                  {ontologyKbOptions.map((o) => (
                    <Select.Option key={o.value} value={o.value} label={o.label}>
                      {o.label}
                    </Select.Option>
                  ))}
                </Select>
              ) : (
                <Tooltip title="暂无本体库">
                  <Button
                    type="text"
                    size="small"
                    style={{ color: '#999', padding: '0 8px' }}
                  >
                    <DatabaseOutlined style={{ marginRight: 4 }} />
                    本体库
                  </Button>
                </Tooltip>
              )}

              {/* 图库选择器 */}
              {graphKbOptions.length > 0 ? (
                <Select
                  mode="multiple"
                  showSearch
                  optionFilterProp="label"
                  value={selectedGraphKbIds}
                  onChange={setSelectedGraphKbIds}
                  style={{ minWidth: 110, maxWidth: 200 }}
                  placeholder="图库"
                  size="small"
                  maxTagCount={1}
                  allowClear
                  bordered={false}
                  suffixIcon={null}
                  popupMatchSelectWidth={280}
                >
                  {graphKbOptions.map((o) => (
                    <Select.Option key={o.value} value={o.value} label={o.label}>
                      <Space>
                        <Badge
                          status={
                            o.status === 'connected' ? 'success' :
                            o.status === 'error' ? 'error' : 'default'
                          }
                          title={o.status}
                        />
                        <span>{o.label}</span>
                        {o.backend && (
                          <Tag style={{ fontSize: 10, lineHeight: '16px' }}>{o.backend}</Tag>
                        )}
                      </Space>
                    </Select.Option>
                  ))}
                </Select>
              ) : (
                <Tooltip title="请在「知识库管理」中配置知识图谱库">
                  <Button
                    type="text"
                    size="small"
                    style={{ color: '#999', padding: '0 8px' }}
                  >
                    <ApartmentOutlined style={{ marginRight: 4 }} />
                    图库
                  </Button>
                </Tooltip>
              )}

              {/* 向量库选择器 */}
              {vectorKbOptions.length > 0 ? (
                <Select
                  mode="multiple"
                  showSearch
                  optionFilterProp="label"
                  value={selectedVectorKbIds}
                  onChange={setSelectedVectorKbIds}
                  style={{ minWidth: 110, maxWidth: 200 }}
                  placeholder="向量库"
                  size="small"
                  maxTagCount={1}
                  allowClear
                  bordered={false}
                  suffixIcon={null}
                  popupMatchSelectWidth={280}
                >
                  {vectorKbOptions.map((o) => (
                    <Select.Option key={o.value} value={o.value} label={o.label}>
                      <Space>
                        <Badge
                          status={
                            o.status === 'connected' ? 'success' :
                            o.status === 'error' ? 'error' : 'default'
                          }
                          title={o.status}
                        />
                        <span>{o.label}</span>
                        {o.backend && (
                          <Tag style={{ fontSize: 10, lineHeight: '16px' }}>{o.backend}</Tag>
                        )}
                      </Space>
                    </Select.Option>
                  ))}
                </Select>
              ) : (
                <Tooltip title="请在「知识库管理」中配置 RAG 知识库">
                  <Button
                    type="text"
                    size="small"
                    style={{ color: '#999', padding: '0 8px' }}
                  >
                    <ThunderboltOutlined style={{ marginRight: 4 }} />
                    向量库
                  </Button>
                </Tooltip>
              )}

              {/* 分隔线 */}
              <div style={{ width: 1, height: 16, background: '#e0e0e0' }} />

              {/* 模型选择器 */}
              {activeProviders.length > 0 ? (
                <Select
                  value={selectedModelKey || undefined}
                  onChange={setSelectedModelKey}
                  style={{ minWidth: 140 }}
                  size="small"
                  showSearch
                  bordered={false}
                  optionFilterProp="label"
                  placeholder="选择模型"
                  suffixIcon={null}
                  popupMatchSelectWidth={220}
                >
                  {activeProviders
                    .flatMap((p) =>
                      (p.models || []).filter(m => !isEmbeddingModel(m)).map((m) => ({
                        value: `${p.id}::${m.modelId}`,
                        label: `${m.name}`,
                      })),
                    )
                    .sort((a, b) => a.label.localeCompare(b.label))
                    .map((opt) => (
                      <Select.Option key={opt.value} value={opt.value} label={opt.label}>
                        {opt.label}
                      </Select.Option>
                    ))}
                </Select>
              ) : (
                <Tooltip title="请先配置模型">
                  <Button
                    type="text"
                    size="small"
                    style={{ color: '#999', padding: '0 8px' }}
                  >
                    <ThunderboltOutlined style={{ marginRight: 4 }} />
                    模型
                  </Button>
                </Tooltip>
              )}
            </div>

            {/* 输入框卡片 */}
            <div
              style={{
                background: '#fff',
                borderRadius: 16,
                boxShadow:
                  '0 2px 12px rgba(0, 0, 0, 0.08), 0 0 0 1px rgba(0, 0, 0, 0.04)',
                padding: '12px 16px',
                display: 'flex',
                alignItems: 'flex-end',
                gap: 12,
              }}
            >
              <TextArea
                value={inputValue}
                onChange={(e) => setInputValue(e.target.value)}
                onPressEnter={(e) => {
                  if (!e.shiftKey) {
                    e.preventDefault();
                    handleSend();
                  }
                }}
                placeholder="输入问题，按 Enter 发送，Shift+Enter 换行"
                autoSize={{ minRows: 1, maxRows: 4 }}
                variant="borderless"
                style={{ flex: 1, padding: 0 }}
              />
              {isProcessing && (
                <Button danger onClick={handleCancel} icon={<StopOutlined />}>
                  暂停
                </Button>
              )}
              <Button
                type="primary"
                onClick={handleSend}
                disabled={!inputValue.trim()}
                icon={<SendOutlined />}
                style={{ borderRadius: 8 }}
              />
            </div>

            <QueueStatusBar isProcessing={isProcessing} queueLength={queue.length} />

            <div
              style={{
                marginTop: 6,
                fontSize: 11,
                color: '#999',
                textAlign: 'center',
              }}
            >
              基于 LangGraph + Jena · 多模知识融合查询
            </div>
          </div>
        </div>
      </Card>
    </div>
  );
}
