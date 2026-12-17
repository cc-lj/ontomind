import { useState, useEffect, useRef, useCallback } from 'react';
import {
  Card, Input, Button, Space, Typography, Select, Tag,
  Avatar, Spin, Empty, Tooltip, message, Divider,
} from 'antd';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import rehypeRaw from 'rehype-raw';
import {
  SendOutlined, RobotOutlined, UserOutlined, DeleteOutlined,
  HistoryOutlined, PlusOutlined, CopyOutlined,
  StopOutlined, DatabaseOutlined,
  ClearOutlined, MessageOutlined, EditOutlined,
} from '@ant-design/icons';
import { listOntologyKbs } from '@/api/multiModalKnowledge';
import { copyToClipboard } from '@/utils/clipboard';
import { formatDateTime } from '@/utils/format';
import { getToken } from '@/utils/auth';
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

const { Text, Paragraph } = Typography;

interface ChatMessage {
  id: string;
  /** 稳定幂等键：新消息=客户端 uid，落库后=后端 metadata.clientId，用于 upsert 去重 */
  clientId?: string;
  role: 'user' | 'assistant';
  content: string;
  timestamp: string;
  metadata?: {
    intent?: string;
    sparql?: string;
    confidence?: number;
    durationMs?: number;
  };
}

interface ChatSession {
  id: string;
  title: string;
  messages: ChatMessage[];
  modelKey: string;
  ontologyId: string;
  createdAt: string;
  _messagesLoaded?: boolean; // 是否已从后端加载历史消息
}

const AGENT_API_BASE = '/ontomind/agent';
const STORAGE_KEY = 'ontokb_sessions';
const ACTIVE_SESSION_KEY = 'ontokb_active_session';
const ONTOLOGY_SELECTION_KEY = 'ontokb_selected_ontologies';

function parseConfig(configJson: string | null): Record<string, any> | null {
  if (!configJson) return null;
  try { return JSON.parse(configJson); } catch { return null; }
}

/** 本体知识服务 - Agent 驱动的交互式多轮对话页面 */
export default function OntologyKnowledgeServicePage() {
  const [sessions, setSessions] = useState<ChatSession[]>(() => {
    try {
      const raw = localStorage.getItem(STORAGE_KEY);
      if (!raw) return [];
      const parsed = JSON.parse(raw);
      // ★ 优先从 StreamManager 专用 key 恢复流内容，再为仍为空的 assistant 添加占位文本
      if (Array.isArray(parsed)) {
        for (const s of parsed) {
          // 优先从 StreamManager 专用 key 恢复缓冲内容
          const buf = loadStreamBuffer(STORAGE_KEY, s.id);
          if (buf?.content) {
            const lastAsstIdx = (s.messages || []).map((m: any) => m.role).lastIndexOf('assistant');
            if (lastAsstIdx >= 0) {
              s.messages[lastAsstIdx] = { ...s.messages[lastAsstIdx], content: buf.content };
            }
          }
          for (const m of (s.messages || [])) {
            if (m.role === 'assistant' && !m.content) {
              // ★ 如果流仍在 StreamManager 中活跃，保留空内容让 subscribeStream 接管
              if (isStreamActive(s.id)) continue;
              m.content = '> 页面刷新，任务已中断';
            }
          }
        }
      }
      return parsed;
    } catch { return []; }
  });
  const sessionsRef = useRef(sessions);
  sessionsRef.current = sessions;
  const [activeSessionId, setActiveSessionId] = useState<string | null>(() => {
    try {
      return localStorage.getItem(ACTIVE_SESSION_KEY);
    } catch { return null; }
  });
  const [inputValue, setInputValue] = useState('');
  const [loading, setLoading] = useState(false);
  const [thinkingStep, setThinkingStep] = useState('');
  // 会话变化时持久化到 localStorage
  useEffect(() => {
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify(sessions));
    } catch { /* quota exceeded */ }
  }, [sessions]);

  // 活跃会话变化时持久化
  useEffect(() => {
    try {
      if (activeSessionId) localStorage.setItem(ACTIVE_SESSION_KEY, activeSessionId);
      else localStorage.removeItem(ACTIVE_SESSION_KEY);
    } catch { /* ignore */ }
  }, [activeSessionId]);

  // ★ 切换会话时恢复该会话的本体库选择
  useEffect(() => {
    if (!activeSessionId) return;
    const activeSession = sessionsRef.current.find(s => s.id === activeSessionId);
    if (activeSession?.ontologyId) {
      const ids = activeSession.ontologyId.split(',').filter(Boolean);
      if (ids.length > 0) {
        setSelectedOntologyIds(ids);
      }
    }
  }, [activeSessionId]);

  // ★ 组件卸载时合并 StreamManager 缓冲内容后持久化
  useEffect(() => {
    return () => {
      let sessionsToPersist = sessionsRef.current;
      // 合并 StreamManager 中仍在运行的流内容
      for (const s of sessionsToPersist) {
        const streamState = getStreamState(s.id);
        if (!streamState || !streamState.content) continue;
        const msgs = [...s.messages];
        const lastAsstIdx = msgs.map(m => m.role).lastIndexOf('assistant');
        if (lastAsstIdx >= 0) {
          msgs[lastAsstIdx] = {
            ...msgs[lastAsstIdx],
            content: streamState.content || msgs[lastAsstIdx].content,
          };
        }
        sessionsToPersist = sessionsToPersist.map(ss => ss.id === s.id ? { ...ss, messages: msgs } : ss);
      }
      // ★ 不在此处添加占位文本 — 流可能还在 StreamManager 中继续运行
      // 占位文本仅由初始加载器在确认真无内容时添加
      try { localStorage.setItem(STORAGE_KEY, JSON.stringify(sessionsToPersist)); } catch {}
    };
  }, []);

  // ★ StreamManager → React state 桥接：流式期间实时刷新 UI。
  // 抽成 useCallback 以便 executeQuery 在 createStream 后手动订阅，
  // 修复 createStream 重建流时清空 listener 导致实时 UI 不再更新的问题。
  const handleStreamState = useCallback((streamState: any) => {
    if (!streamState.content && streamState.status === 'thinking') return;
    setSessions(prev => prev.map(s => {
      if (s.id !== streamState.sessionId) return s;
      const msgs = [...s.messages];
      const lastAsstIdx = msgs.map(m => m.role).lastIndexOf('assistant');
      if (lastAsstIdx < 0) return s;
      const cur = msgs[lastAsstIdx];
      // ★ 清除初始加载器设置的占位文本（流仍在运行）
      const isPlaceholder = cur.content === '> 页面刷新，任务已中断'
        && (streamState.status === 'thinking' || streamState.status === 'streaming');
      msgs[lastAsstIdx] = {
        ...cur,
        content: isPlaceholder ? (streamState.content || '') : (streamState.content || cur.content),
      };
      return { ...s, messages: msgs };
    }));
  }, []);

  // ★ 订阅 StreamManager → React state 桥接（SPA 切换后 remount 时立即恢复流状态）
  useEffect(() => {
    if (!activeSessionId) return;
    return subscribeStream(activeSessionId, handleStreamState);
  }, [activeSessionId, handleStreamState]);

  // 从后端加载会话历史（首次加载时合并，后端优先）
  const [backendLoaded, setBackendLoaded] = useState(false);
  useEffect(() => {
    listSessions('ontokb')
      .then(async (backendSessions) => {
        if (backendSessions.length > 0) {
          // 阶段1：仅加载会话列表（不含消息），首条异步加载消息
          const mapped: ChatSession[] = backendSessions.map((dto) => ({
            id: dto.id,
            title: (dto.title && dto.title !== '新对话') ? dto.title : '新对话',
            modelKey: parseConfig(dto.configJson)?.modelKey || '',
            ontologyId: parseConfig(dto.configJson)?.ontologyId || '',
            messages: [],
            createdAt: dto.createdAt,
            _messagesLoaded: false,
          }));
          const latestSessions = sessionsRef.current;
          const backendIds = new Set(mapped.map((s) => s.id));
          // 以后端 updatedAt DESC 顺序为主，保留本地已加载的消息内容
          const merged: ChatSession[] = mapped.map((s) => {
            const local = latestSessions.find((ls) => ls.id === s.id);
            // 保留本地已有的消息：_messagesLoaded 标记 或 本地实际有消息内容
            if (local && ((local as any)._messagesLoaded || local.messages.length > 0)) {
              return { ...s, messages: local.messages, _messagesLoaded: true, ontologyId: local.ontologyId ?? s.ontologyId };
            }
            return s;
          });
          // 追加仅本地存在且未同步到后端的会话（如离线创建）
          const localOnly = latestSessions.filter((s) => !backendIds.has(s.id) && s.messages.length > 0);
          for (const ls of localOnly) {
            merged.push(ls);
          }
          setSessions(merged);
          // ★ 总是从后端加载，由 loadSessionMsgs 内部比较谁更完整
          const targetId = activeSessionId || (merged.length > 0 ? merged[0].id : null);
          if (targetId) {
            if (!activeSessionId) setActiveSessionId(targetId);
            loadSessionMsgs(targetId);
          }
        } else if (sessions.length > 0) {
          const syncResults = await Promise.allSettled(
            sessions.map((s) =>
              apiCreateSession({
                chatType: 'ontokb',
                title: s.title,
                configJson: JSON.stringify({ modelKey: s.modelKey, ontologyId: s.ontologyId }),
              }),
            ),
          );
          const updated = sessions.map((s, i) => {
            const result = syncResults[i];
            if (result.status === 'fulfilled') {
              const created = result.value;
              if (s.messages.length > 0) {
                appendMessages(created.id, s.messages.map((m) => ({
                  role: m.role,
                  content: m.content,
                  metadata: { ...(m.metadata || {}), clientId: m.clientId || m.id },
                }))).catch(() => {});
              }
              return { ...s, id: created.id };
            }
            return s;
          });
          setSessions(updated);
          try { localStorage.setItem(STORAGE_KEY, JSON.stringify(updated)); } catch { /* */ }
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
        // ★ 比较消息内容总长度：谁更完整用谁（避免后端空内容覆盖 subscribeStream 已推送的流数据）
        const localTotalLen = s.messages.reduce((sum, m) => sum + (m.content?.length || 0), 0);
        const backendTotalLen = messages.reduce((sum, m) => sum + (m.content?.length || 0), 0);
        let useMessages = backendTotalLen >= localTotalLen ? messages : s.messages;
        // ★ 检查 StreamManager 的 localStorage 缓冲区（页面刷新后恢复未完成的流内容）
        const buf = loadStreamBuffer(STORAGE_KEY, sessionId);
        if (buf && buf.content) {
          const lastAsstIdx = useMessages.map(m => m.role).lastIndexOf('assistant');
          if (lastAsstIdx >= 0) {
            const merged = [...useMessages];
            merged[lastAsstIdx] = { ...merged[lastAsstIdx], content: buf.content || merged[lastAsstIdx].content };
            useMessages = merged;
          }
        }
        // ★ 标题回填/恢复：空标题用首条消息；旧逻辑自动截断的标题(==首条消息前30字)恢复为完整100字并持久化
        const oldTruncated = !!firstUserMsg && firstUserMsg.length > 30 && s.title === firstUserMsg.slice(0, 30);
        const finalTitle = (oldTruncated || !s.title || s.title === '新对话') ? (firstUserMsg || s.title || '新对话') : s.title;
        if (oldTruncated) {
          apiUpdateSession(sessionId, { title: finalTitle }).catch(() => {});
        }
        return {
          ...s,
          messages: useMessages,
          _messagesLoaded: true,
          title: finalTitle,
        };
      }));
    } catch { /* 加载失败静默 */ }
  }, []);

  // 模型选择
  const [activeProviders, setActiveProviders] = useState<ModelProvider[]>([]);
  const [selectedModelKey, setSelectedModelKey] = useState<string>('');

  // 本体选择（多选）
  const [selectedOntologyIds, setSelectedOntologyIds] = useState<string[]>(() => {
    try {
      const raw = localStorage.getItem(ONTOLOGY_SELECTION_KEY);
      return raw ? JSON.parse(raw) : [];
    } catch { return []; }
  });

  // ★ 持久化本体库选择
  useEffect(() => {
    try {
      localStorage.setItem(ONTOLOGY_SELECTION_KEY, JSON.stringify(selectedOntologyIds));
    } catch { /* */ }
  }, [selectedOntologyIds]);

  const [ontologyOptions, setOntologyOptions] = useState<{ label: string; value: string; ontologyId?: string }[]>([]);
  const [ontologyLoading, setOntologyLoading] = useState(false);

  // 温度参数：从模型管理页面的模型配置中读取
  const effectiveTemperature = (() => {
    if (!selectedModelKey) return 0.7;
    const [providerId, modelId] = selectedModelKey.split('::');
    const provider = activeProviders.find(p => p.id === providerId);
    const model = provider?.models?.find(m => m.modelId === modelId);
    return model?.temperature ?? 0.7;
  })();

  // 流式输出 + 排队机制
  const {
    queue, isProcessing,
    submit, removeFromQueue, completeCurrent, cancelCurrent, getSignal,
  } = useChatQueue({ maxQueueSize: 10 });

  const messagesEndRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<any>(null);

  // 获取选中实例的 actualInstanceId 和 ontologyId（多选取首个）
  const selectedOpts = ontologyOptions.filter(o => selectedOntologyIds.includes(o.value));
  const actualOntologyId = selectedOpts[0]?.ontologyId || selectedOntologyIds[0] || '';
  const actualInstanceId = (selectedOpts[0] as any)?.instanceId || selectedOntologyIds[0] || '';
  const activeSession = sessions.find(s => s.id === activeSessionId);
  const loadActiveProviders = useCallback(async () => {
    try {
      const allProviders = await getProviderList();
      const active = (allProviders || []).filter(p => p.status?.toUpperCase() === 'ACTIVE');
      setActiveProviders(active);
      if (active.length > 0 && !selectedModelKey) {
        const key = firstChatModelKey(active);
        if (key) setSelectedModelKey(key);
      }
    } catch { /* silent */ }
  }, [selectedModelKey]);

  // 加载本体知识库列表（实例 + 命名图有数据；不再依赖 loaded 任务）
  const loadInstantiatedOntologies = useCallback(async () => {
    setOntologyLoading(true);
    try {
      const kbs = await listOntologyKbs();
      const options: { label: string; value: string; ontologyId?: string; instanceId?: string; tenantId?: string }[] =
        kbs.map((o) => ({
          label: o.label,
          value: o.instanceId || o.value,
          ontologyId: o.ontologyId,
          instanceId: o.instanceId,
          tenantId: o.tenantId,
        }));
      setOntologyOptions(options.sort((a, b) => a.label.localeCompare(b.label)));
    } catch (err) {
      console.error('加载知识库列表失败:', err);
    } finally {
      setOntologyLoading(false);
    }
  }, []);

  useEffect(() => {
    loadActiveProviders();
    loadInstantiatedOntologies();
  }, []);

  useEffect(() => {
    messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [activeSession?.messages]);

  // ★ 优化：选择本体/实例时预热 Schema 缓存，减少首次提问的等待时间
  useEffect(() => {
    if (selectedOntologyIds.length === 0) return;
    const instanceId = actualInstanceId;
    const ontologyId = actualOntologyId;
    if (!instanceId && !ontologyId) return;
    fetch(`${AGENT_API_BASE}/query/preload-schema`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ instanceId, ontologyId }),
    }).catch(() => { /* 预热失败不影响主流程 */ });
  }, [selectedOntologyIds, actualInstanceId, actualOntologyId]);

  // ★ 执行单条查询（抽取自 handleSend 的 SSE fetch 逻辑）
  const executeQuery = useCallback(async (content: string, taskId: string) => {
    let sessionId = activeSessionId;
    if (!sessionId) {
      sessionId = await createSession(content.slice(0, 100));
    }

    // ★ 保存当前本体库选择到会话（用于切换会话时恢复）
    setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, ontologyId: selectedOntologyIds.join(',') } : s));

    // 新增用户消息到聊天列表
    const userMsg: ChatMessage = { id: taskId, role: 'user', content, timestamp: new Date().toISOString() };
    setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, messages: [...s.messages, userMsg] } : s));

    setThinkingStep('正在分析问题...');

    // 创建占位 assistant 消息
    const assistantMsgId = `m_${Date.now() + 1}`;
    const assistantMsg: ChatMessage = {
      id: assistantMsgId,
      role: 'assistant',
      content: '',
      timestamp: new Date().toISOString(),
      metadata: {},
    };
    setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, messages: [...s.messages, assistantMsg] } : s));

    // 收集会话历史（排除排队中的消息）
    const currentSession = sessionsRef.current.find(s => s.id === sessionId);
    const chatHistory = (currentSession?.messages || [])
      .filter(m => m.content)
      .map(m => ({ role: m.role, content: m.content }));

    // ★ StreamManager: 创建模块级流，组件卸载后继续运行
    const { controller } = createStream(sessionId!, assistantMsgId, STORAGE_KEY);
    // ★ 实时驱动 UI：createStream 会重建流并清空 listener，必须在此重新订阅
    const unsubscribeLive = subscribeStream(sessionId!, handleStreamState);

    let fullContent = '';
    let metadata: any = {};

    try {
      const response = await fetch(`${AGENT_API_BASE}/query/nl-stream`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          ...(getToken() ? { Authorization: `Bearer ${getToken()}` } : {}),
        },
        body: JSON.stringify({
          question: content,
          instanceId: actualInstanceId,
          ontologyId: actualOntologyId,
          model: selectedModelKey,
          temperature: effectiveTemperature,
          messages: chatHistory,
        }),
        signal: controller.signal,
      });

      if (!response.ok) {
        throw new Error(`HTTP ${response.status}: ${response.statusText}`);
      }

      const reader = response.body?.getReader();
      if (!reader) throw new Error('No response body');

      const decoder = new TextDecoder();
      let buffer = '';

      while (true) {
        const { done, value } = await reader.read();
        if (done) break;

        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split('\n');
        buffer = lines.pop() || '';

        for (const line of lines) {
          if (!line.startsWith('data: ')) continue;
          try {
            const data = JSON.parse(line.slice(6));
            if (data.type === 'content') {
              fullContent += data.content;
              setThinkingStep('');
              updateStream(sessionId!, s => ({ ...s, content: fullContent, status: 'streaming' }));
            } else if (data.type === 'done') {
              if (data.data) metadata = data.data;
              setThinkingStep('');
              updateStream(sessionId!, s => ({ ...s, status: 'done' as const, metadata }));
              completeStream(sessionId!);
            } else if (data.type === 'error') {
              fullContent += `\n\n> 查询出错: ${data.message}`;
              setThinkingStep('');
              updateStream(sessionId!, s => ({ ...s, content: fullContent, status: 'error' as const }));
              completeStream(sessionId!);
            } else if (data.type === 'step') {
              setThinkingStep(data.message || '');
            } else if (data.type === 'step_done') {
              if (data.step === 'intent_plan' && data.success) {
                setThinkingStep(data.message || '');
              }
            }
          } catch { /* ignore parse errors */ }
        }
      }

      // 流自然结束（无 done 事件时）
      if (!metadata || Object.keys(metadata).length === 0) {
        updateStream(sessionId!, s => ({ ...s, status: 'done' as const }));
        completeStream(sessionId!);
      }

      // 更新 metadata
      setSessions(prev => prev.map(s => s.id === sessionId ? {
        ...s,
        messages: s.messages.map(m => m.id === assistantMsgId ? { ...m, metadata } : m),
      } : s));

      // 自动更新会话标题
      if (currentSession?.messages.length === 0) {
        const newTitle = content.slice(0, 100);
        setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, title: newTitle } : s));
        apiUpdateSession(sessionId, { title: newTitle }).catch((e) => { console.error('更新会话标题失败:', e); });
      }
    } catch (err: any) {
      if (err.name === 'AbortError') {
        console.log('[OntologyKB] AbortError caught — fetch was aborted for session', sessionId);
        // ★ StreamManager 已处理 abort，这里追加停止提示
        const appendStopMsg = (sessions: ChatSession[]) =>
          sessions.map(s => s.id === sessionId ? {
            ...s,
            messages: s.messages.map(m => m.id === assistantMsgId ? {
              ...m,
              content: (m.content || '') + '\n\n> 任务已停止运行',
            } : m),
          } : s);
        setSessions(prev => appendStopMsg(prev));
        try { localStorage.setItem(STORAGE_KEY, JSON.stringify(appendStopMsg(sessionsRef.current))); } catch {}
      } else {
        fullContent = `请求失败: ${err.message}\n\n请检查：\n1. Agent 服务是否已启动\n2. 是否选择了正确的模型和本体`;
        setSessions(prev => prev.map(s => s.id === sessionId ? {
          ...s,
          messages: s.messages.map(m => m.id === assistantMsgId ? { ...m, content: fullContent } : m),
        } : s));
      }
    } finally {
      unsubscribeLive();
      setThinkingStep('');
      // 流式结束后同步消息到后端
      setTimeout(() => {
        setSessions(prev => {
          const sess = prev.find(s => s.id === sessionId);
          if (sess && sess.messages.length > 0) {
            appendMessages(sess.id, sess.messages.map(m => ({
              role: m.role,
              content: m.content,
              metadata: { ...(m.metadata || {}), clientId: m.clientId || m.id },
            }))).catch(() => {});
          }
          return prev;
        });
      }, 100);
      // ★ 触发下一条排队任务
      const nextContent = completeCurrent();
      if (nextContent) executeQuery(nextContent, `q_${Date.now()}_auto`);
    }
  }, [activeSessionId, actualInstanceId, actualOntologyId, selectedModelKey, effectiveTemperature, completeCurrent, handleStreamState]);

  const handleSend = async () => {
    if (!inputValue.trim()) return;
    if (!selectedModelKey) { message.warning('请先选择大模型'); return; }
    if (selectedOntologyIds.length === 0) { message.warning('请先选择本体库'); return; }

    const result = submit(inputValue);
    if (!result.accepted) { message.warning(result.reason || '队列已满，请等待'); return; }

    const userContent = inputValue;
    setInputValue('');

    if (result.status === 'queued') {
      // 排队消息仅在 QueuePanel 中显示，不加入聊天列表
      return;
    }
    executeQuery(userContent, result.taskId);
  };

  const createSession = async (title?: string) => {
    const localId = `sess_${Date.now()}`;
    const newSession: ChatSession = {
      id: localId,
      title: title || '新对话',
      modelKey: selectedModelKey,
      ontologyId: selectedOntologyIds.join(','),
      createdAt: new Date().toISOString(),
      messages: [],
      _messagesLoaded: true,  // 新会话本地管理消息
    };
    setSessions(prev => [newSession, ...prev]);
    setActiveSessionId(localId);
    // 同步到后端，获取持久化 UUID
    try {
      const created = await apiCreateSession({
        chatType: 'ontokb',
        title: newSession.title,
        configJson: JSON.stringify({ modelKey: newSession.modelKey, ontologyId: newSession.ontologyId }),
      });
      setSessions(prev => prev.map(s => s.id === localId ? { ...s, id: created.id } : s));
      setActiveSessionId(created.id);
      return created.id;
    } catch {
      return localId;
    }
  };

  const deleteSession = (sessionId: string) => {
    setSessions(prev => prev.filter(s => s.id !== sessionId));
    if (activeSessionId === sessionId) {
      setActiveSessionId(sessions.find(s => s.id !== sessionId)?.id || null);
    }
    apiDeleteSession(sessionId).catch(() => {});
  };

  // ★ 重命名会话标题（内联编辑）
  const [editingId, setEditingId] = useState<string | null>(null);
  const [editingValue, setEditingValue] = useState('');

  const startRename = (session: ChatSession) => {
    setEditingId(session.id);
    setEditingValue(session.title);
  };

  const commitRename = () => {
    if (editingId == null) return;
    const newTitle = editingValue.trim();
    if (newTitle) {
      setSessions(prev => prev.map(s => s.id === editingId ? { ...s, title: newTitle } : s));
      apiUpdateSession(editingId, { title: newTitle }).catch((e) => { console.error('更新会话标题失败:', e); });
    }
    setEditingId(null);
  };

  const cancelRename = () => setEditingId(null);

  const clearMessages = () => {
    if (!activeSessionId) return;
    setSessions(prev => prev.map(s => s.id === activeSessionId ? { ...s, messages: [] } : s));
    message.success('对话已清空');
  };

  const handleKeyDown = (e: React.KeyboardEvent) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      handleSend();
    }
  };

  const copyMessage = (content: string) => {
    copyToClipboard(content).then(() => message.success('已复制'));
  };

  const handleStop = () => {
    // ★ StreamManager: 中止活跃流
    if (activeSessionId) cancelStreamMgr(activeSessionId);
    // 取消当前任务后，自动开始下一个排队任务
    const nextContent = cancelCurrent();
    if (nextContent) executeQuery(nextContent, `q_${Date.now()}_auto`);
  };

  return (
    <div style={{ display: 'flex', gap: 16, height: 'calc(100vh - 96px)' }}>
      {/* 左侧：会话列表 */}
      <Card
        style={{ width: 280, flexShrink: 0, display: 'flex', flexDirection: 'column' }}
        styles={{ body: { padding: 0, flex: 1, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}
      >
        <div style={{ padding: '12px 16px', borderBottom: '1px solid #f0f0f0' }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
            <Space>
              <MessageOutlined style={{ color: '#1677ff', fontSize: 16 }} />
              <Text strong>本体知识问答</Text>
            </Space>
            <Button type="primary" size="small" icon={<PlusOutlined />} onClick={() => { createSession(); }}>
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
          {sessions.length > 0 ? sessions.map(session => (
            <div
              key={session.id}
              onClick={() => { setActiveSessionId(session.id); if (!(session as any)._messagesLoaded && session.messages.length === 0) loadSessionMsgs(session.id); }}
              style={{
                padding: '10px 16px',
                cursor: 'pointer',
                background: activeSessionId === session.id ? '#f5f5f5' : 'transparent',
                borderRadius: 6,
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
              }}
            >
              <div style={{ flex: 1, minWidth: 0 }}>
                {editingId === session.id ? (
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
                  <Text ellipsis={{ tooltip: session.title }} style={{ fontSize: 13 }}>
                    {session.title}
                  </Text>
                )}
                <div style={{ marginTop: 2 }}>
                  <Text type="secondary" style={{ fontSize: 11 }}>
                    {session.messages.length} 条消息
                  </Text>
                </div>
              </div>
              <Space size={0}>
                <Tooltip title="重命名">
                  <Button type="text" size="small" icon={<EditOutlined />}
                    onClick={(e) => { e.stopPropagation(); startRename(session); }} />
                </Tooltip>
                <Tooltip title="删除">
                  <Button type="text" size="small" danger icon={<DeleteOutlined />}
                    onClick={(e) => { e.stopPropagation(); deleteSession(session.id); }} />
                </Tooltip>
              </Space>
            </div>
          )) : (
            <Empty description="暂无对话" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ marginTop: 40 }} />
          )}
        </div>
      </Card>

      {/* 右侧：对话区域 */}
      <Card
        style={{ flex: 1, display: 'flex', flexDirection: 'column', overflow: 'hidden' }}
        styles={{ body: { padding: 0, flex: 1, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}
        title={
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', width: '100%' }}>
            <Space>
              <RobotOutlined style={{ color: '#1677ff' }} />
              <span>本体知识问答</span>
            </Space>
            <Space>
              <Tooltip title="清空对话">
                <Button type="text" size="small" icon={<ClearOutlined />} onClick={clearMessages} disabled={!activeSession?.messages.length} />
              </Tooltip>
            </Space>
          </div>
        }
      >
        {/* 消息列表 */}
        <div style={{ flex: 1, overflow: 'auto', padding: '16px 24px' }}>
          {activeSession?.messages.length ? activeSession.messages.map(msg => (
            <div key={msg.id} style={{ display: 'flex', gap: 12, marginBottom: 20, justifyContent: msg.role === 'user' ? 'flex-end' : 'flex-start' }}>
              {msg.role === 'assistant' && (
                <Avatar icon={<RobotOutlined />} style={{ background: '#1677ff', flexShrink: 0 }} />
              )}
              <div style={{
                maxWidth: '70%',
                minWidth: 0,
                padding: '12px 16px',
                borderRadius: 12,
                background: msg.role === 'user' ? '#1677ff' : '#f5f5f5',
                color: msg.role === 'user' ? '#fff' : 'rgba(0,0,0,0.88)',
                position: 'relative',
                overflow: 'hidden',
                overflowWrap: 'break-word',
                wordBreak: 'break-word',
              }}>
                {/* 意图、SPARQL 标签和耗时 */}
                {msg.role === 'assistant' && (
                  <div style={{ marginBottom: 6 }}>
                    {msg.metadata?.intent && (
                      <Tag color="orange" style={{ fontSize: 11 }}>
                        {msg.metadata.intent === 'sparql_query' ? 'SPARQL 查询' :
                         msg.metadata.intent === 'concept_explain' ? '概念解释' :
                         msg.metadata.intent === 'structure_analysis' ? '结构分析' : '对话'}
                      </Tag>
                    )}
                    {msg.metadata?.sparql && (
                      <Tooltip title={msg.metadata.sparql}>
                        <Tag color="purple" style={{ fontSize: 11, cursor: 'pointer' }}>
                          查看 SPARQL
                        </Tag>
                      </Tooltip>
                    )}
                    {msg.metadata?.durationMs != null && (
                      <Tag color="green" style={{ fontSize: 11 }}>
                        耗时 {msg.metadata.durationMs >= 1000
                          ? `${(msg.metadata.durationMs / 1000).toFixed(1)}s`
                          : `${msg.metadata.durationMs}ms`}
                      </Tag>
                    )}
                  </div>
                )}
                {/* 消息内容 - 支持 Markdown 渲染 */}
                {msg.role === 'assistant' ? (
                  <div className="markdown-body" style={{ fontSize: 14, lineHeight: 1.7 }}>
                    <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw]}>{msg.content || ''}</ReactMarkdown>
                    {msg === activeSession?.messages[activeSession.messages.length - 1] && (
                      msg.content
                        ? <span className="cursor-blink">|</span>
                        : (!msg.content && msg.role === 'assistant') && <Space><Spin size="small" /><Text type="secondary" style={{ fontSize: 13 }}>正在生成回答...</Text></Space>
                    )}
                  </div>
                ) : (
                  <div style={{ whiteSpace: 'pre-wrap', fontSize: 14, lineHeight: 1.7 }}>
                    {msg.content}
                  </div>
                )}
                <div style={{
                  fontSize: 11, marginTop: 6, opacity: 0.6,
                  display: 'flex', justifyContent: 'space-between', alignItems: 'center',
                }}>
                  <span>{formatDateTime(msg.timestamp)}</span>
                  {msg.content && (
                    <Tooltip title="复制">
                      <Button type="text" size="small"
                        icon={<CopyOutlined style={{ color: msg.role === 'user' ? '#fff' : undefined, fontSize: 12 }} />}
                        onClick={() => copyMessage(msg.content)}
                        style={{ padding: 0, height: 20, minWidth: 20 }} />
                    </Tooltip>
                  )}
                </div>
              </div>
              {msg.role === 'user' && (
                <Avatar icon={<UserOutlined />} style={{ background: '#87d068', flexShrink: 0 }} />
              )}
            </div>
          )) : (
            <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', justifyContent: 'center', height: '100%' }}>
              <Empty
                image={<RobotOutlined style={{ fontSize: 48, color: '#d9d9d9' }} />}
                description={
                  <Space>
                    <span>开始新的对话</span>
                  </Space>
                }
              >
                <Paragraph type="secondary" style={{ fontSize: 12 }}>
                  基于 Agent 架构的本体知识图谱智能问答
                </Paragraph>
                <Paragraph type="secondary" style={{ fontSize: 11 }}>
                  意图识别 → 任务规划 → SPARQL 执行 → 回答生成
                </Paragraph>
              </Empty>
            </div>
          )}
          <div ref={messagesEndRef} />
        </div>

        {/* 输入区域 */}
        <div style={{ padding: '16px 24px 24px', borderTop: '1px solid #f0f0f0' }}>
          <div style={{ maxWidth: 800, margin: '0 auto' }}>
            <QueuePanel queue={queue} onRemove={removeFromQueue} />

            {/* 工具栏 - 模型+本体选择 */}
            <div style={{
              display: 'flex',
              alignItems: 'center',
              gap: 8,
              marginBottom: 8,
              padding: '0 4px',
            }}>
              {/* 本体库选择器 */}
              {ontologyOptions.length > 0 ? (
                <Select
                  mode="multiple"
                  showSearch
                  optionFilterProp="label"
                  value={selectedOntologyIds}
                  onChange={setSelectedOntologyIds}
                  style={{ minWidth: 120, maxWidth: 260 }}
                  size="small"
                  maxTagCount={1}
                  allowClear
                  bordered={false}
                  placeholder="本体库"
                  suffixIcon={null}
                  popupMatchSelectWidth={280}
                  loading={ontologyLoading}
                  notFoundContent={ontologyLoading ? <Spin size="small" /> : '暂无已加载的知识库'}
                >
                  {ontologyOptions.map(o => (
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

              <div style={{ width: 1, height: 16, background: '#e0e0e0' }} />

              {/* 模型选择器 */}
              <Select
                value={selectedModelKey || undefined}
                onChange={setSelectedModelKey}
                style={{ minWidth: 160 }}
                size="small"
                showSearch
                bordered={false}
                optionFilterProp="label"
                placeholder="选择模型"
                suffixIcon={null}
                popupMatchSelectWidth={220}
                notFoundContent={activeProviders.length === 0 ? '暂无可用模型' : '无匹配模型'}
                options={activeProviders.flatMap(p =>
                  (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                    value: `${p.id}::${m.modelId}`,
                    label: m.name,
                  })),
                ).sort((a, b) => a.label.localeCompare(b.label))}
              />

            </div>

            {/* 输入框卡片 */}
            <div style={{
              background: '#fff',
              borderRadius: 16,
              boxShadow: '0 2px 12px rgba(0, 0, 0, 0.08), 0 0 0 1px rgba(0, 0, 0, 0.04)',
              padding: '12px 16px',
              display: 'flex',
              alignItems: 'flex-end',
              gap: 12,
            }}>
              <Input.TextArea
                ref={inputRef}
                value={inputValue}
                onChange={(e) => setInputValue(e.target.value)}
                onKeyDown={handleKeyDown}
                placeholder="输入问题，基于本体知识图谱进行问答... (Enter 发送, Shift+Enter 换行)"
                autoSize={{ minRows: 1, maxRows: 6 }}
                bordered={false}
                style={{
                  flex: 1,
                  fontSize: 15,
                  lineHeight: 1.6,
                  resize: 'none',
                  padding: '4px 0',
                }}
              />
              {isProcessing && (
                <Button
                  type="text"
                  danger
                  icon={<StopOutlined style={{ fontSize: 18 }} />}
                  onClick={handleStop}
                  style={{
                    width: 36,
                    height: 36,
                    borderRadius: 8,
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                  }}
                />
              )}
              <Button
                type="primary"
                icon={<SendOutlined style={{ fontSize: 16 }} />}
                onClick={handleSend}
                disabled={!inputValue.trim() || !selectedModelKey || selectedOntologyIds.length === 0}
                style={{
                  width: 36,
                  height: 36,
                  borderRadius: 8,
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                }}
              />
            </div>
            <QueueStatusBar isProcessing={isProcessing} queueLength={queue.length} />
          </div>
        </div>
      </Card>
    </div>
  );
}
