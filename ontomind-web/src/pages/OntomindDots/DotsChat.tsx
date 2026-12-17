import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Button, Input, Select, Space, Spin, Switch, Tooltip, Modal, List, Checkbox, Tag, message } from 'antd';
import { SendOutlined, StopOutlined, RobotOutlined, UserOutlined, EyeOutlined, ProfileOutlined, HistoryOutlined, DeleteOutlined, MenuFoldOutlined, FullscreenOutlined, FullscreenExitOutlined, DownloadOutlined, PaperClipOutlined, FileOutlined } from '@ant-design/icons';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import rehypeRaw from 'rehype-raw';
import rehypeHighlight from 'rehype-highlight';
import { getToken } from '@/utils/auth';
import { getProviderList } from '@/api/model';
import { firstChatModelKey, isEmbeddingModel } from '@/utils/model';
import { listSessions, createSession, deleteSession, deleteSessions, getMessages, appendMessages, updateSession, type ChatSessionDto, type ChatMessageDto } from '@/api/chatSession';
import { fetchContainerAlerts, fetchAlerts, fetchSystemStats, fetchSystemResources, fetchHealth, type ContainerLogAlert, type AlertCard, type SystemStats, type SystemResources } from '@/api/dots';
import ProfileModal from './ProfileModal';
import { createStream, updateStream, subscribeStream, getStreamState, cancelStream, completeStream, loadStreamBuffer, type StreamState } from '@/services/streamManager';
import { useChatQueue } from '@/hooks/useChatQueue';
import QueuePanel from '@/components/QueuePanel';
import QueueStatusBar from '@/components/QueueStatusBar';

/** 主动值守会话类型（独立于交互式本体建模 ontomind_dots，避免历史串台） */
const CHAT_TYPE = 'ontomind_dots_watch';
/** 值守归档会话类型：主会话消息超量后，后端按批拆出的历史快照（带时间戳，只读展示） */
const ARCHIVE_CHAT_TYPE = 'ontomind_dots_watch_archive';
/** 记忆隔离命名空间：主动值守 chat 的画像/长期记忆与交互式本体建模、本体智能体隔离 */
const MEMORY_SCOPE = 'watch';
const AGENT_API_BASE = '/ontomind/dots';
/** StreamManager 流缓冲的 localStorage 主 key（仅派生 _stream_ 专用 key；值守聊天本身走服务端 DB 落库） */
const STORAGE_KEY = 'dots_watch_chat';
/** 已播报告警 id 去重（localStorage），避免每次刷新重复播报 */
const ANNOUNCED_KEY = 'dots_announced_alert_ids';
/** 主动值守推送开关（localStorage，按用户隔离），关闭后不再每 5 分钟调用大模型推送建议 */
const PROACTIVE_ENABLED_KEY = 'dots_proactive_push_enabled';
/** 输入历史（↑↓ 回显）localStorage key 与最大保留条数 */
const INPUT_HISTORY_KEY = 'dots_watch_chat_input_history';
const INPUT_HISTORY_MAX = 50;
/** 主聊天窗口渐进加载每页条数：向上滚动按游标逐页拉取更早历史，避免一次加载撑爆浏览器 */
const PAGE_SIZE = 50;

/** 主会话保留条数（与后端 WATCH_KEEP_LIMIT=200 对齐）：前端同步截断，超出部分由后端自动归档，防长时间值守消息状态无界累积 OOM */
const WATCH_KEEP = 200;

/** 主动值守助手人设：仅首条消息注入 */
const PERSONA = '你是 OntoMind 平台的主动值守助手「小智」，负责向用户汇报平台的容器日志错误告警，'
  + '并解答用户关于这些告警的疑问。当用户询问异常原因或如何修复时，应引导用户「基于源码进行问题定位」：'
  + '结合告警的容器名与日志中的类名/异常关键词，指出问题大致属于哪个服务模块（如 ontomind-server / ontomind-agent / ontomind-mcp / ontomind-web 等），'
  + '并给出可在源码中检索的关键词，帮助用户快速定位到具体代码位置。回答用中文、简洁、结构清晰。';

interface ChatMsg {
  id: string;
  /** 稳定幂等键：新消息=客户端 uid，落库后=后端 metadata.clientId，用于 upsert 去重 */
  clientId?: string;
  role: 'user' | 'assistant';
  content: string;
  status: 'thinking' | 'streaming' | 'done' | 'error' | 'cancelled';
  /** 模型思考链增量文本（thinking 事件），在「思考中」阶段展示，避免长时间无反馈 */
  thinkingContent?: string;
  /** 主动值守推送（每 5 分钟智能体主动生成的关键建议/引导） */
  proactive?: boolean;
  /** 消息时间（ISO 字符串，落库后用于每条记录下方展示年月日+精确到秒） */
  ts?: string;
  /** 本轮生成的可下载文件（如容器日志），由 done 事件 generated_files 带回 */
  generatedFiles?: GeneratedFile[];
}

/** 生成文件（与本体智能体一致的下载协议） */
interface GeneratedFile {
  name: string;
  path: string;
  size?: number;
  content_type?: string;
  object_key?: string;
}

/** 用户上传附件（发送时提示 agent 用 read_file 读取） */
interface UploadedFile {
  id: string;
  name: string;
  size: number;
  /** Agent 侧返回的对象引用（object_key 或本地路径） */
  reference?: string;
  /** 相对工作目录的本地路径（按用户隔离子目录），供 agent read_file 读取 */
  read_path?: string;
}

interface ModelOption {
  value: string;
  label: string;
}

interface AnnouncedAlert {
  id: string;
  title: string;
  container: string;
}

const uid = (): string => `c_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;

const readAnnounced = (): Set<string> => {
  try {
    const raw = localStorage.getItem(ANNOUNCED_KEY);
    const arr = raw ? JSON.parse(raw) : [];
    return new Set(Array.isArray(arr) ? arr : []);
  } catch {
    return new Set();
  }
};

const writeAnnounced = (ids: string[]): void => {
  try {
    localStorage.setItem(ANNOUNCED_KEY, JSON.stringify(ids.slice(-500)));
  } catch { /* ignore */ }
};

/** 年月日 + 精确到秒（如 2026-10-13 22:15:33），支持 ISO 字符串或毫秒时间戳 */
const formatTs = (ts?: string | number): string => {
  if (ts === undefined || ts === null || ts === '') return '';
  const d = new Date(ts);
  if (isNaN(d.getTime())) return '';
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
};

/** 触发浏览器下载生成文件（走 Dots 服务的 /hermes/files/download，带 JWT） */
const downloadGeneratedFile = (file: GeneratedFile): void => {
  const a = document.createElement('a');
  a.href = `${AGENT_API_BASE}/hermes/files/download?path=${encodeURIComponent(file.path)}&token=${encodeURIComponent(getToken() || '')}`;
  a.download = file.name;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
};

/** 把后端消息 DTO 映射为前端 ChatMsg（读 metadata 还原 proactive/ts/clientId/status） */
const mapMessageDto = (m: ChatMessageDto): ChatMsg => {
  let meta: any = {};
  try { if (m.metadataJson) meta = JSON.parse(m.metadataJson); } catch { /* ignore */ }
  return {
    id: m.id || uid(),
    clientId: meta.clientId || m.id,
    role: (m.role === 'user' ? 'user' : 'assistant'),
    content: m.content,
    status: (meta.status as ChatMsg['status']) || 'done',
    proactive: !!meta.proactive,
    ts: meta.ts || m.createdAt,
    generatedFiles: meta.generatedFiles || [],
  };
};

/** 思考链展示：默认折叠（160px 内滚动 + 展开/收起），流式思考避免长时间无反馈又不占屏 */
const ThinkingBubble = ({ thinkingContent }: { thinkingContent?: string }) => {
  const [expanded, setExpanded] = useState(false);
  const text = thinkingContent || '';
  const long = text.length > 300;
  const shown = expanded || !long ? text : `${text.slice(0, 300)}…`;
  return (
    <div>
      <span className="dots-typing">思考中…</span>
      {text && (
        <div style={{ fontSize: 12, color: 'rgba(0,0,0,0.45)', whiteSpace: 'pre-wrap', marginTop: 4 }}>
          <div style={{ maxHeight: expanded ? 'none' : 160, overflowY: expanded ? 'visible' : 'auto' }}>{shown}</div>
          {long && (
            <Button type="link" size="small" style={{ padding: 0, fontSize: 12 }} onClick={() => setExpanded(v => !v)}>
              {expanded ? '收起' : '展开全部'}
            </Button>
          )}
        </div>
      )}
    </div>
  );
};

/** 单条消息气泡：memo 化，仅流式中的那一条（content/status/thinking 变化）触发 re-render，其余已完成消息跳过 */
const MessageBubble = React.memo(function MessageBubble({ m }: { m: ChatMsg }) {
  return (
    <div className={`dots-msg dots-msg-${m.role}`}>
      <span className="dots-msg-avatar">{m.role === 'user' ? <UserOutlined /> : <RobotOutlined />}</span>
      <div className="dots-msg-bubble">
        {m.proactive && m.role === 'assistant' && (
          <div className="dots-msg-proactive">🔔 值守推送</div>
        )}
        {m.status === 'thinking' && !m.content ? (
          <ThinkingBubble thinkingContent={m.thinkingContent} />
        ) : (
          <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw, rehypeHighlight]}>{m.content}</ReactMarkdown>
        )}
        {m.generatedFiles && m.generatedFiles.length > 0 && (
          <div style={{ marginTop: 8, display: 'flex', flexDirection: 'column', gap: 4 }}>
            {m.generatedFiles.map((f, i) => (
              <Button
                key={f.path || `${f.name}_${i}`}
                size="small"
                type="link"
                icon={<DownloadOutlined />}
                style={{ textAlign: 'left', padding: 0 }}
                onClick={() => downloadGeneratedFile(f)}
              >
                📄 {f.name}
              </Button>
            ))}
          </div>
        )}
        {m.ts && <div className="dots-msg-time">{formatTs(m.ts)}</div>}
      </div>
    </div>
  );
});

const DotsChat: React.FC<{ onFocusAlert: (id: string) => void; chatFull: boolean; onToggleFull: () => void; onCollapse: () => void }> = ({ onFocusAlert, chatFull, onToggleFull, onCollapse }) => {
  const [messages, setMessages] = useState<ChatMsg[]>([]);
  const [announcement, setAnnouncement] = useState<{ alerts: AnnouncedAlert[]; ts: number } | null>(null);
  const [input, setInput] = useState('');
  const [modelKey, setModelKey] = useState<string | undefined>();
  const [modelOptions, setModelOptions] = useState<ModelOption[]>([]);
  const [sessionId, setSessionId] = useState<string | undefined>(); // hermes 会话
  const [loading, setLoading] = useState(true);
  const [profileOpen, setProfileOpen] = useState(false);
  // 主动值守推送开关（默认开，按用户 localStorage 隔离）
  const [proactiveEnabled, setProactiveEnabled] = useState<boolean>(() => {
    try { const v = localStorage.getItem(PROACTIVE_ENABLED_KEY); return v === null ? true : v === 'true'; } catch { return true; }
  });
  // 历史归档管理（后端归档会话，chatType=ontomind_dots_watch_archive，按用户隔离）
  const [historyVisible, setHistoryVisible] = useState(false);
  const [sessionList, setSessionList] = useState<ChatSessionDto[]>([]);
  const [historyLoading, setHistoryLoading] = useState(false);
  const [selectedIds, setSelectedIds] = useState<string[]>([]);
  // 归档只读查看（弹窗内展示该归档的完整消息，不替换主窗口）
  const [viewingArchive, setViewingArchive] = useState<ChatSessionDto | null>(null);
  const [archiveMessages, setArchiveMessages] = useState<ChatMsg[]>([]);
  const [archiveLoading, setArchiveLoading] = useState(false);

  const scrollRef = useRef<HTMLDivElement>(null);
  const sessionRef = useRef<string | undefined>(undefined);
  const dbSessionIdRef = useRef<string | null>(null);
  const messagesRef = useRef<ChatMsg[]>([]);
  messagesRef.current = messages;
  // 向上滚动渐进加载更早历史
  const [hasMore, setHasMore] = useState(false);
  const loadingOlderRef = useRef(false);
  const scrollHeightBeforeRef = useRef(0);
  const pendingScrollRestoreRef = useRef(false);
  const didInitScrollRef = useRef(false);
  // 后端取消任务用（X-Task-Id），停止生成时调用 /hermes/cancel/{taskId}
  const taskIdRef = useRef<string | null>(null);
  // 当前后端 chat 会话 id（作 StreamManager 的流 key + 订阅 effect 依赖）
  const [dbSessionId, setDbSessionId] = useState<string | null>(null);
  // 已上传附件（发送后清空），上传走 /hermes/files/upload 落到 agent-dots 目录
  const [uploadedFiles, setUploadedFiles] = useState<UploadedFile[]>([]);
  const fileInputRef = useRef<HTMLInputElement>(null);

  // 输入历史（上下箭头回显）：惰性从 localStorage 恢复跨刷新历史
  const inputHistoryRef = useRef<string[] | null>(null);
  if (inputHistoryRef.current === null) {
    let restored: string[] = [];
    try {
      const raw = localStorage.getItem(INPUT_HISTORY_KEY);
      const parsed = raw ? JSON.parse(raw) : null;
      if (Array.isArray(parsed)) restored = parsed.filter((x): x is string => typeof x === 'string').slice(-INPUT_HISTORY_MAX);
    } catch { restored = []; }
    inputHistoryRef.current = restored;
  }
  const historyIndexRef = useRef(-1);
  const historyDraftRef = useRef(''); // 开始回显前正在编辑但未发送的草稿

  const persistInputHistory = () => {
    try {
      localStorage.setItem(INPUT_HISTORY_KEY, JSON.stringify(inputHistoryRef.current ?? []));
    } catch { /* quota exceeded */ }
  };

  // ★ 排队机制（与本体智能体一致：同一会话任务排队，正在执行时新消息进队列）
  const {
    queue, isProcessing,
    submit, removeFromQueue, completeCurrent, cancelCurrent,
  } = useChatQueue({ maxQueueSize: 10 });

  // ★ StreamManager → React state 桥接：SPA 切页后 remount 时，订阅当前会话的活跃流并立即恢复 UI
  const handleStreamState = useCallback((state: StreamState) => {
    const assistantMsgId = state.assistantMsgId;
    setMessages(prev => prev.map(m => m.id === assistantMsgId ? {
      ...m,
      content: state.content,
      thinkingContent: state.thinkingContent,
      status: state.status,
      generatedFiles: state.generatedFiles,
    } : m));
  }, []);

  useEffect(() => {
    if (!dbSessionId) return;
    return subscribeStream(dbSessionId, handleStreamState);
  }, [dbSessionId, handleStreamState]);

  // 模型 + 历史会话初始化
  useEffect(() => {
    (async () => {
      try {
        const providers = await getProviderList();
        const active = (providers || []).filter(p => p.status?.toUpperCase() === 'ACTIVE' && p.hasApiKey);
        const opts: ModelOption[] = [];
        for (const p of active) {
          for (const m of (p.models || []).filter(m => !isEmbeddingModel(m))) {
            opts.push({ value: `${p.id}::${m.modelId}`, label: `${p.name} / ${m.name || m.modelId}` });
          }
        }
        setModelOptions(opts);
        setModelKey(firstChatModelKey(active) || opts[0]?.value);
      } catch { /* ignore */ }
      try {
        const sessions = await listSessions(CHAT_TYPE);
        const session = sessions[0];
        if (session) {
          dbSessionIdRef.current = session.id;
          setDbSessionId(session.id);
          const msgs = await getMessages(session.id, PAGE_SIZE);
          const mapped: ChatMsg[] = msgs.map(mapMessageDto);
          setHasMore(msgs.length >= PAGE_SIZE);
          // ★ 恢复未完成的流缓冲（F5 刷新后模块级流已清空，但 _stream_ 缓冲还留着部分内容）
          const buf = loadStreamBuffer(STORAGE_KEY, session.id);
          if (buf && buf.content) {
            const idx = mapped.map(m => m.role).lastIndexOf('assistant');
            if (idx >= 0) {
              mapped[idx] = { ...mapped[idx], content: buf.content || mapped[idx].content, status: (buf.status as ChatMsg['status']) || mapped[idx].status };
            }
          }
          setMessages(mapped);
          try {
            const cfg = JSON.parse(session.configJson || '{}');
            if (cfg.hermesSessionId) {
              sessionRef.current = cfg.hermesSessionId;
              setSessionId(cfg.hermesSessionId);
            }
          } catch { /* ignore */ }
        }
      } catch { /* ignore */ }
      setLoading(false);
    })();
  }, []);

  // 主动播报：轮询告警，播报「尚未播报过」的新错误（id 去重）
  useEffect(() => {
    let cancelled = false;
    const run = async () => {
      let alerts: AnnouncedAlert[] = [];
      try {
        alerts = collectActive(await fetchContainerAlerts());
      } catch { /* ignore */ }
      if (cancelled) return;
      if (alerts.length === 0) {
        setAnnouncement(null);
      } else {
        const seen = readAnnounced();
        const fresh = alerts.filter((a) => !seen.has(a.id));
        if (fresh.length > 0) {
          setAnnouncement({ alerts: fresh, ts: Date.now() });
          writeAnnounced(alerts.map((a) => a.id));
        }
      }
    };
    run();
    const timer = setInterval(run, 60000);
    return () => {
      cancelled = true;
      clearInterval(timer);
    };
  }, []);

  // 新消息到达时若已在底部则跟随滚动（用户向上翻历史时不打扰）
  useEffect(() => {
    const el = scrollRef.current;
    if (!el) return;
    const nearBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 60;
    if (nearBottom) el.scrollTop = el.scrollHeight;
  }, [messages, announcement, isProcessing]);

  // 初始加载完成后滚到底部展示最新一条
  useEffect(() => {
    if (!loading && !didInitScrollRef.current && messages.length > 0) {
      didInitScrollRef.current = true;
      const el = scrollRef.current;
      if (el) el.scrollTop = el.scrollHeight;
    }
  }, [loading, messages.length]);

  // 主动推送开关持久化（按用户 localStorage 隔离，默认开）
  useEffect(() => {
    try { localStorage.setItem(PROACTIVE_ENABLED_KEY, String(proactiveEnabled)); } catch { /* ignore */ }
  }, [proactiveEnabled]);

  // 向上滚动渐进加载更早历史：取当前最旧一条之前的一页，前置合并，并保持滚动位置不跳
  const loadOlder = useCallback(async () => {
    if (loadingOlderRef.current || !dbSessionIdRef.current) return;
    const oldest = messagesRef.current[0];
    if (!oldest) return;
    loadingOlderRef.current = true;
    const el = scrollRef.current;
    scrollHeightBeforeRef.current = el ? el.scrollHeight : 0;
    pendingScrollRestoreRef.current = true;
    try {
      const older = await getMessages(dbSessionIdRef.current, PAGE_SIZE, oldest.id);
      const mapped = older.map(mapMessageDto);
      if (mapped.length === 0) {
        setHasMore(false);
        pendingScrollRestoreRef.current = false;
        return;
      }
      messagesRef.current = [...mapped, ...messagesRef.current];
      setMessages((prev) => [...mapped, ...prev]);
      if (older.length < PAGE_SIZE) setHasMore(false);
    } catch {
      setHasMore(false);
      pendingScrollRestoreRef.current = false;
    } finally {
      loadingOlderRef.current = false;
    }
  }, []);

  const handleScroll = useCallback(() => {
    const el = scrollRef.current;
    if (el && el.scrollTop <= 20 && hasMore) loadOlder();
  }, [hasMore, loadOlder]);

  // 前置历史后回填滚动位置，避免视口跳动
  useLayoutEffect(() => {
    if (pendingScrollRestoreRef.current && scrollRef.current) {
      const el = scrollRef.current;
      el.scrollTop = el.scrollHeight - scrollHeightBeforeRef.current;
      pendingScrollRestoreRef.current = false;
    }
  }, [messages]);

  const persist = useCallback(async () => {
    let msgs = messagesRef.current;
    if (msgs.length === 0) return;
    // 主会话只保留最近 WATCH_KEEP 条（更早的已由后端自动归档）。前端同步截断，双保险：
    // 1) 长时间值守下 messages 状态/每次落库 payload 都被封顶，避免前端 ReactMarkdown 全量渲染 + 全量上传撑爆浏览器；
    // 2) 不把已归档的旧消息再发回主会话，否则后端会按 clientId 当作新消息重新插入，造成「归档复活 / 重复归档」。
    if (msgs.length > WATCH_KEEP) {
      msgs = msgs.slice(msgs.length - WATCH_KEEP);
      messagesRef.current = msgs;
      setMessages(msgs);
    }
    // clientId 让后端按消息幂等 upsert（追加而非全量替换）；主会话超量时后端自动归档历史
    const payload = msgs.map((m) => ({ role: m.role, content: m.content, metadata: { status: m.status, proactive: !!m.proactive, ts: m.ts, clientId: m.clientId || m.id, generatedFiles: m.generatedFiles || [] } }));
    try {
      if (!dbSessionIdRef.current) {
        const created = await createSession({ chatType: CHAT_TYPE, title: (msgs[0]?.content || '值守对话').slice(0, 60) });
        dbSessionIdRef.current = created.id;
        setDbSessionId(created.id);
      }
      await appendMessages(dbSessionIdRef.current, payload);
    } catch { /* 落库失败不阻断聊天 */ }
  }, []);

  // ★ F5 刷新 / 切回兜底：最后一条 assistant 回复不完整（空/thinking/streaming）时，
  // 回退到 agent 侧会话历史 GET /hermes/sessions/{hermesSessionId} 恢复完整回复。
  // 后端「断线续跑」会把跑完的回复写入 agent 会话，前端这里兜底回读。
  const recoverIncompleteReplyFromHermes = useCallback(async () => {
    const sid = sessionRef.current;
    if (!sid) return;
    for (let attempt = 0; attempt < 5; attempt++) {
      if (attempt > 0) await new Promise(r => setTimeout(r, 2000));
      try {
        const res = await fetch(`${AGENT_API_BASE}/hermes/sessions/${encodeURIComponent(sid)}`, {
          headers: { ...(getToken() ? { Authorization: `Bearer ${getToken()}` } : {}) },
        });
        if (!res.ok) return;
        const data = await res.json();
        const agentMsgs: any[] = data?.messages || [];
        const lastMsg = agentMsgs[agentMsgs.length - 1];
        // 只有「最后一条是 assistant」才说明当前回合已跑完（后端断线续跑已落库）；
        // 若最后一条还是 user，说明本轮回复尚未生成，等待重试，避免误拿上一轮回复。
        if (!lastMsg || lastMsg.role !== 'assistant') continue;
        const recoveredContent: string = lastMsg.content;
        if (!recoveredContent) continue;
        const base = messagesRef.current;
        const idx = base.map(m => m.role).lastIndexOf('assistant');
        if (idx < 0) return;
        const cur = base[idx].content || '';
        const incomplete = !cur || base[idx].status === 'thinking' || base[idx].status === 'streaming';
        if (!incomplete) return;
        const merged = [...base];
        merged[idx] = { ...merged[idx], content: recoveredContent, status: 'done' as const };
        messagesRef.current = merged;
        setMessages(merged);
        await persist();
        return;
      } catch { /* 单次回退失败，继续重试 */ }
    }
  }, [persist]);

  // 会话 hermes id 就绪（初始加载 / 打开历史会话）后，兜底恢复不完整回复
  useEffect(() => {
    if (!sessionId || loading) return;
    recoverIncompleteReplyFromHermes();
  }, [sessionId, loading, recoverIncompleteReplyFromHermes]);

  // ★ 执行单条查询：SSE 流经 StreamManager（模块级），组件卸载不中断、切回立即恢复；finally 触发排队
  const executeQuery = useCallback(async (content: string, taskId: string, displayContent?: string) => {
    if (!modelKey) return;

    // 首次发消息时先建后端会话（作 StreamManager 流 key + 历史记录管理）
    if (!dbSessionIdRef.current) {
      try {
        const created = await createSession({ chatType: CHAT_TYPE, title: content.slice(0, 60) });
        dbSessionIdRef.current = created.id;
        setDbSessionId(created.id);
      } catch { /* 建会话失败不阻断聊天 */ }
    }
    const sessionKey = dbSessionIdRef.current!;

    const assistantId = uid();
    setMessages((prev) => [
      ...prev,
      { id: uid(), role: 'user', content: displayContent || content, status: 'done', ts: new Date().toISOString() },
      { id: assistantId, role: 'assistant', content: '', status: 'thinking', ts: new Date().toISOString() },
    ]);

    const isFirst = !sessionRef.current && messagesRef.current.filter((m) => m.role === 'user').length === 0;
    const finalMessage = isFirst ? `${PERSONA}\n\n用户：${content}` : content;

    // ★ StreamManager：创建模块级流，组件卸载后继续运行
    const { controller } = createStream(sessionKey, assistantId, STORAGE_KEY);
    const unsubscribeLive = subscribeStream(sessionKey, handleStreamState);

    try {
      const headers: Record<string, string> = { 'Content-Type': 'application/json' };
      const token = getToken();
      if (token) headers['Authorization'] = `Bearer ${token}`;

      const res = await fetch(`${AGENT_API_BASE}/hermes/chat/stream`, {
        method: 'POST',
        headers,
        signal: controller.signal,
        body: JSON.stringify({ message: finalMessage, session_id: sessionRef.current || undefined, model: modelKey, scope: MEMORY_SCOPE }),
      });
      if (!res.ok) {
        const err = await res.json().catch(() => ({}));
        throw new Error((err as any)?.detail || `HTTP ${res.status}`);
      }

      const streamTaskId = res.headers.get('X-Task-Id');
      if (streamTaskId) taskIdRef.current = streamTaskId;

      const reader = res.body?.getReader();
      const decoder = new TextDecoder();
      let buffer = '';
      let hermesSessionId: string | null = null;
      let streamedContent = '';

      if (reader) {
        while (true) {
          const { done, value } = await reader.read();
          buffer += decoder.decode(value, { stream: !done });
          const lines = buffer.split('\n');
          buffer = lines.pop() || '';
          for (const line of lines) {
            if (!line.trim()) continue;
            try {
              const event = JSON.parse(line);
              switch (event.type) {
                case 'thinking':
                  updateStream(sessionKey, s => ({ ...s, thinkingContent: (s.thinkingContent || '') + (event.content || ''), status: 'thinking' as const }));
                  break;
                case 'content':
                  if (event.status === 'response_complete') {
                    updateStream(sessionKey, s => ({ ...s, content: event.content || s.content, status: 'done' as const }));
                  } else {
                    streamedContent += event.content || '';
                    updateStream(sessionKey, s => ({ ...s, content: streamedContent, status: 'streaming' as const }));
                  }
                  break;
                case 'session_id':
                  hermesSessionId = event.session_id;
                  break;
                case 'done':
                  updateStream(sessionKey, s => ({ ...s, content: event.content || s.content, status: 'done' as const, generatedFiles: event.generated_files || undefined }));
                  completeStream(sessionKey);
                  if (hermesSessionId || event.session_id) {
                    sessionRef.current = hermesSessionId || event.session_id;
                    setSessionId(hermesSessionId || event.session_id);
                  }
                  break;
                case 'cancelled':
                  updateStream(sessionKey, s => ({ ...s, content: s.content || '任务已取消', status: 'cancelled' as const }));
                  completeStream(sessionKey);
                  break;
                case 'error':
                  updateStream(sessionKey, s => ({ ...s, content: `错误：${event.message || '未知错误'}`, status: 'error' as const }));
                  completeStream(sessionKey);
                  break;
              }
            } catch { /* 忽略无法解析的行 */ }
          }
          await new Promise(r => setTimeout(r, 0));
          if (done) break;
        }
      }
    } catch (err: any) {
      if (err?.name === 'AbortError') {
        updateStream(sessionKey, s => ({ ...s, content: s.content || '（已停止）', status: 'cancelled' as const }));
      } else {
        updateStream(sessionKey, s => ({ ...s, content: `请求失败：${err?.message || err}（智能体服务可能未启动）`, status: 'error' as const }));
      }
    } finally {
      unsubscribeLive();
      taskIdRef.current = null;

      // ★ 关键修复：组件卸载后 setMessages 是 no-op，改用 StreamManager 状态 + messagesRef 拼出最终消息落库，
      // 无论组件是否已卸载，切页期间跑完的任务都能把结果写入服务端 DB。
      const finalState = getStreamState(sessionKey);
      const base = messagesRef.current;
      const finalMsgs = base.map(m => m.id === assistantId ? {
        ...m,
        content: finalState?.content || m.content,
        thinkingContent: finalState?.thinkingContent || m.thinkingContent,
        status: (finalState?.status || m.status) as ChatMsg['status'],
        generatedFiles: finalState?.generatedFiles || m.generatedFiles,
      } : m);
      messagesRef.current = finalMsgs;
      setMessages(finalMsgs);

      // 落库保存（含 hermes 会话 id 记入 configJson，便于历史恢复延续对话）
      try {
        const sid = sessionRef.current;
        if (dbSessionIdRef.current && sid) {
          await updateSession(dbSessionIdRef.current, { configJson: JSON.stringify({ hermesSessionId: sid }) });
        }
      } catch { /* ignore */ }
      await persist();

      // ★ 触发下一条排队任务
      const nextContent = completeCurrent();
      if (nextContent) executeQuery(nextContent, `q_${Date.now()}_auto`);
    }
  }, [modelKey, handleStreamState, persist, completeCurrent]);

  // 上传附件：POST /hermes/files/upload（scope=watch 落到 agent-dots 目录），agent 用 read_file 回读
  const handleFileUpload = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const files = e.target.files;
    if (!files || files.length === 0) return;
    for (const file of Array.from(files)) {
      try {
        const formData = new FormData();
        formData.append('file', file);
        formData.append('scope', MEMORY_SCOPE);
        if (sessionRef.current) formData.append('session_id', sessionRef.current);

        const token = getToken();
        const res = await fetch(`${AGENT_API_BASE}/hermes/files/upload`, {
          method: 'POST',
          // multipart 的 boundary 由浏览器自动生成，勿手动设置 Content-Type
          headers: { ...(token ? { Authorization: `Bearer ${token}` } : {}) },
          body: formData,
        });
        if (!res.ok) {
          const err = await res.json().catch(() => ({}));
          throw new Error((err as any)?.detail || `上传失败 HTTP ${res.status}`);
        }
        const data = await res.json();
        setUploadedFiles(prev => [...prev, {
          id: `file_${Date.now()}_${Math.random().toString(36).slice(2)}`,
          name: (data as any).name || file.name,
          size: file.size,
          reference: (data as any).object_key || (data as any).path || file.name,
          read_path: (data as any).read_path || file.name,
        }]);
        message.success(`文件 "${file.name}" 已上传`);
      } catch (error: any) {
        message.error(`文件 "${file.name}" 上传失败: ${error?.message || error}`);
      }
    }
    // 清空 input 以允许再次上传相同文件
    if (fileInputRef.current) fileInputRef.current.value = '';
  };

  const handleRemoveFile = (fileId: string) => {
    setUploadedFiles(prev => prev.filter(f => f.id !== fileId));
  };

  // 构建包含附件引用的完整消息：附件已上传到 Agent，由 Agent 用 read_file 读取
  const buildMessageWithFiles = (originalMessage: string): string => {
    if (uploadedFiles.length === 0) return originalMessage;
    const fileList = uploadedFiles.map(f => {
      const p = f.read_path || f.name;
      return `- ${f.name}（read_file 相对路径: ${p}）`;
    }).join('\n');
    return `${originalMessage}\n\n📎 用户上传了以下附件文件（已保存到工作目录，请用 read_file 读取并处理）：\n${fileList}`;
  };

  const handleSend = useCallback(() => {
    const raw = input.trim();
    if (!raw || !modelKey) return;
    const content = buildMessageWithFiles(raw);
    const displayContent = uploadedFiles.length > 0
      ? `${raw}\n\n📎 已上传文件: ${uploadedFiles.map(f => f.name).join(', ')}`
      : raw;
    const result = submit(content);
    if (!result.accepted) { message.warning(result.reason || '队列已满，请等待'); return; }
    setInput('');
    setUploadedFiles([]);
    // ★ 记录输入历史（去重：连续相同内容只记一次，上限 INPUT_HISTORY_MAX），并重置回显指针
    const hist = inputHistoryRef.current!;
    const lastHistory = hist[hist.length - 1];
    if (raw !== lastHistory) {
      hist.push(raw);
      if (hist.length > INPUT_HISTORY_MAX) hist.splice(0, hist.length - INPUT_HISTORY_MAX);
      persistInputHistory();
    }
    historyIndexRef.current = -1;
    if (result.status === 'queued') return; // 排队消息仅在 QueuePanel 展示
    executeQuery(content, result.taskId, displayContent);
  }, [input, modelKey, submit, executeQuery, uploadedFiles]);

  // ★ 上下箭头回显历史输入（Enter 发送仍走 onPressEnter，此处只处理 ↑↓）
  const handleInputKeyDown = useCallback((e: React.KeyboardEvent) => {
    if (e.nativeEvent.isComposing) return; // IME 组合输入（拼音候选）不拦截
    const hist = inputHistoryRef.current!;
    if (e.key === 'ArrowUp') {
      if (hist.length === 0) return;
      e.preventDefault();
      if (historyIndexRef.current === -1) {
        historyDraftRef.current = input; // 缓存未发送草稿
        historyIndexRef.current = hist.length - 1; // 最近一条
      } else if (historyIndexRef.current > 0) {
        historyIndexRef.current -= 1;
      } else {
        return; // 已到最旧一条
      }
      setInput(hist[historyIndexRef.current]);
    } else if (e.key === 'ArrowDown') {
      if (historyIndexRef.current === -1) return; // 未在回显状态
      e.preventDefault();
      if (historyIndexRef.current < hist.length - 1) {
        historyIndexRef.current += 1;
        setInput(hist[historyIndexRef.current]);
      } else {
        // 越过最新一条 → 回到草稿
        historyIndexRef.current = -1;
        setInput(historyDraftRef.current);
      }
    }
  }, [input]);

  const stopStreaming = useCallback(async () => {
    const taskId = taskIdRef.current;
    if (taskId) {
      try {
        await fetch(`${AGENT_API_BASE}/hermes/cancel/${taskId}`, { method: 'POST', headers: { ...(getToken() ? { Authorization: `Bearer ${getToken()}` } : {}) } });
      } catch { /* ignore */ }
    }
    if (dbSessionIdRef.current) cancelStream(dbSessionIdRef.current);
    const nextContent = cancelCurrent();
    taskIdRef.current = null;
    if (nextContent) executeQuery(nextContent, `q_${Date.now()}_auto`);
  }, [cancelCurrent, executeQuery]);

  const proactiveInFlightRef = useRef(false);
  const pushProactiveRef = useRef<() => void>(() => {});

  // 主动值守：每 5 分钟生成一条智能体关键建议/引导推送到对话（系统提示不落用户消息、不萃取画像）
  const pushProactive = useCallback(async () => {
    if (!proactiveEnabled || isProcessing || proactiveInFlightRef.current || !modelKey) return;
    proactiveInFlightRef.current = true;
    let assistantId: string | null = null;
    try {
      const snapshot = await gatherMonitorSnapshot();
      const prompt = buildProactivePrompt(snapshot);
      if (!prompt) return;

      // 首次推送前先建后端会话（作 StreamManager 流 key；与聊天共用同一 db 会话）
      if (!dbSessionIdRef.current) {
        try {
          const created = await createSession({ chatType: CHAT_TYPE, title: '值守播报' });
          dbSessionIdRef.current = created.id;
          setDbSessionId(created.id);
        } catch { /* 建会话失败不阻断推送 */ }
      }
      const sessionKey = dbSessionIdRef.current!;

      assistantId = uid();
      setMessages((prev) => [...prev, { id: assistantId!, role: 'assistant', content: '', status: 'thinking', proactive: true, ts: new Date().toISOString() }]);

      // ★ StreamManager：与聊天一致，组件卸载后继续运行，切回立即恢复
      const { controller } = createStream(sessionKey, assistantId, STORAGE_KEY);
      const unsubscribeLive = subscribeStream(sessionKey, handleStreamState);

      try {
        const headers: Record<string, string> = { 'Content-Type': 'application/json' };
        const token = getToken();
        if (token) headers['Authorization'] = `Bearer ${token}`;

        const res = await fetch(`${AGENT_API_BASE}/hermes/chat/stream`, {
          method: 'POST',
          headers,
          signal: controller.signal,
          body: JSON.stringify({ message: prompt, session_id: sessionRef.current || undefined, model: modelKey, scope: MEMORY_SCOPE, proactive: true }),
        });
        if (!res.ok) {
          const err = await res.json().catch(() => ({}));
          throw new Error((err as any)?.detail || `HTTP ${res.status}`);
        }

        const reader = res.body?.getReader();
        const decoder = new TextDecoder();
        let buffer = '';
        let hermesSessionId: string | null = null;
        let streamedContent = '';

        if (reader) {
          while (true) {
            const { done, value } = await reader.read();
            buffer += decoder.decode(value, { stream: !done });
            const lines = buffer.split('\n');
            buffer = lines.pop() || '';
            for (const line of lines) {
              if (!line.trim()) continue;
              try {
                const event = JSON.parse(line);
                switch (event.type) {
                  case 'thinking':
                    updateStream(sessionKey, s => ({ ...s, thinkingContent: (s.thinkingContent || '') + (event.content || ''), status: 'thinking' as const }));
                    break;
                  case 'content':
                    if (event.status === 'response_complete') {
                      updateStream(sessionKey, s => ({ ...s, content: event.content || s.content, status: 'done' as const }));
                    } else {
                      streamedContent += event.content || '';
                      updateStream(sessionKey, s => ({ ...s, content: streamedContent, status: 'streaming' as const }));
                    }
                    break;
                  case 'session_id':
                    hermesSessionId = event.session_id;
                    break;
                  case 'done':
                    updateStream(sessionKey, s => ({ ...s, content: event.content || s.content, status: 'done' as const, generatedFiles: event.generated_files || undefined }));
                    completeStream(sessionKey);
                    if (hermesSessionId || event.session_id) {
                      sessionRef.current = hermesSessionId || event.session_id;
                      setSessionId(hermesSessionId || event.session_id);
                    }
                    break;
                  case 'cancelled':
                    updateStream(sessionKey, s => ({ ...s, content: s.content || '任务已取消', status: 'cancelled' as const }));
                    completeStream(sessionKey);
                    break;
                  case 'error':
                    updateStream(sessionKey, s => ({ ...s, content: `错误：${event.message || '未知错误'}`, status: 'error' as const }));
                    completeStream(sessionKey);
                    break;
                }
              } catch { /* 忽略无法解析的行 */ }
            }
            await new Promise(r => setTimeout(r, 0));
            if (done) break;
          }
        }
      } catch (err: any) {
        if (err?.name === 'AbortError') {
          updateStream(sessionKey, s => ({ ...s, content: s.content || '（已停止）', status: 'cancelled' as const }));
        } else {
          updateStream(sessionKey, s => ({ ...s, content: `请求失败：${err?.message || err}`, status: 'error' as const }));
        }
      } finally {
        unsubscribeLive();

        // ★ 关键修复：组件卸载后 setMessages 是 no-op，改用 StreamManager 状态 + messagesRef 拼出最终消息落库；
        // 只有拿到完整回复（done + 非空）才保存，否则静默移除占位、下个周期重试。
        const finalState = getStreamState(sessionKey);
        if (finalState?.status === 'done' && finalState.content) {
          const base = messagesRef.current;
          const finalMsgs = base.map(m => m.id === assistantId ? {
            ...m,
            content: finalState.content,
            thinkingContent: finalState.thinkingContent || m.thinkingContent,
            status: 'done' as const,
            generatedFiles: finalState.generatedFiles || m.generatedFiles,
          } : m);
          messagesRef.current = finalMsgs;
          setMessages(finalMsgs);
          await persist();
        } else {
          setMessages((prev) => prev.filter((m) => m.id !== assistantId));
          messagesRef.current = messagesRef.current.filter((m) => m.id !== assistantId);
        }
      }
    } catch {
      // 主动推送失败静默：移除占位，下个周期重试
      if (assistantId) {
        setMessages((prev) => prev.filter((m) => m.id !== assistantId));
        messagesRef.current = messagesRef.current.filter((m) => m.id !== assistantId);
      }
    } finally {
      proactiveInFlightRef.current = false;
    }
  }, [proactiveEnabled, isProcessing, modelKey, handleStreamState, persist]);
  pushProactiveRef.current = pushProactive;

  // 每 5 分钟触发一次主动值守推送（用 ref 保持定时器稳定，避免 streaming/model 变化重置周期）
  useEffect(() => {
    const timer = setInterval(() => { pushProactiveRef.current(); }, 5 * 60 * 1000);
    return () => clearInterval(timer);
  }, []);

  // ============ 历史归档管理 ============

  const loadHistory = useCallback(async () => {
    setHistoryLoading(true);
    try {
      const list = await listSessions(ARCHIVE_CHAT_TYPE);
      setSessionList(list || []);
    } catch {
      setSessionList([]);
    } finally {
      setHistoryLoading(false);
    }
  }, []);

  const openHistory = useCallback(() => {
    setSelectedIds([]);
    setHistoryVisible(true);
    loadHistory();
  }, [loadHistory]);

  // 打开归档：只读弹窗展示该归档的完整消息（不替换主窗口、不触碰 hermes 会话）
  const openArchiveView = useCallback(async (dto: ChatSessionDto) => {
    setViewingArchive(dto);
    setArchiveLoading(true);
    try {
      const msgs = await getMessages(dto.id);
      setArchiveMessages(msgs.map(mapMessageDto));
    } catch {
      setArchiveMessages([]);
    } finally {
      setArchiveLoading(false);
    }
  }, []);

  const closeArchiveView = useCallback(() => {
    setViewingArchive(null);
    setArchiveMessages([]);
  }, []);

  const deleteArchiveSession = useCallback((dto: ChatSessionDto) => {
    Modal.confirm({
      title: '删除归档',
      content: `确定删除归档「${dto.title}」吗？删除后不可恢复。`,
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteSession(dto.id);
          setSessionList((prev) => prev.filter((s) => s.id !== dto.id));
          if (viewingArchive?.id === dto.id) closeArchiveView();
          message.success('已删除');
        } catch (e: any) {
          message.error(e?.message || '删除失败');
        }
      },
    });
  }, [viewingArchive, closeArchiveView]);

  const batchDeleteSelected = useCallback(() => {
    if (selectedIds.length === 0) return;
    Modal.confirm({
      title: '批量删除归档',
      content: `确定删除选中的 ${selectedIds.length} 个归档吗？删除后不可恢复。`,
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteSessions(selectedIds);
          setSessionList((prev) => prev.filter((s) => !selectedIds.includes(s.id)));
          if (viewingArchive && selectedIds.includes(viewingArchive.id)) closeArchiveView();
          setSelectedIds([]);
          message.success(`已删除 ${selectedIds.length} 个归档`);
        } catch (e: any) {
          message.error(e?.message || '批量删除失败');
        }
      },
    });
  }, [selectedIds, sessionList, viewingArchive, closeArchiveView]);

  return (
    <div className="dots-chat">
      <div className="dots-chat-head">
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
          <Space size={4}>
            <span className="dots-chat-title"><RobotOutlined /> 小智 · 值守助手</span>
            <Tooltip title="我的画像">
              <Button type="text" size="small" icon={<ProfileOutlined />} onClick={() => setProfileOpen(true)} />
            </Tooltip>
          </Space>
          <Space size={4}>
            <Tooltip title="主动推送（每 5 分钟调用大模型生成值守建议，关闭可省 token）">
              <span style={{ fontSize: 12, color: 'rgba(0,0,0,0.45)' }}>主动推送</span>
            </Tooltip>
            <Switch size="small" checked={proactiveEnabled} onChange={setProactiveEnabled} />
            <Tooltip title="历史记录">
              <Button type="text" size="small" icon={<HistoryOutlined />} onClick={openHistory} />
            </Tooltip>
            <Tooltip title="收起值守助手">
              <Button type="text" size="small" icon={<MenuFoldOutlined />} onClick={onCollapse} />
            </Tooltip>
            <Tooltip title={chatFull ? '还原宽度' : '平铺到右侧整个页面'}>
              <Button type="text" size="small" icon={chatFull ? <FullscreenExitOutlined /> : <FullscreenOutlined />} onClick={onToggleFull} />
            </Tooltip>
          </Space>
        </div>
        <Select
          size="small"
          style={{ width: '100%', marginTop: 8 }}
          value={modelKey}
          onChange={setModelKey}
          options={modelOptions}
          placeholder="请选择对话模型"
          showSearch
          optionFilterProp="label"
        />
      </div>

      <div className="dots-chat-body" ref={scrollRef} onScroll={handleScroll}>
        {loading ? (
          <div style={{ textAlign: 'center', padding: 24 }}><Spin size="small" /></div>
        ) : null}

        {/* 主动播报：新发现告警 + 查看详情 */}
        {announcement && announcement.alerts.length > 0 && (
          <div className="dots-announce">
            <div className="dots-announce-head">
              <RobotOutlined /> 小智
              <span style={{ marginLeft: 'auto', fontSize: 11, color: 'rgba(0,0,0,0.35)', fontWeight: 400 }}>
                {formatTs(announcement.ts)}
              </span>
            </div>
            <div className="dots-announce-text">
              本轮发现 <b>{announcement.alerts.length}</b> 条错误告警，需要查看详情吗？
            </div>
            <div className="dots-announce-list">
              {announcement.alerts.map((a) => (
                <div key={a.id} className="dots-announce-item">
                  <span className="dots-announce-dot" />
                  <span className="dots-announce-name">
                    {a.title}
                    <span className="dots-announce-container">（{a.container}）</span>
                  </span>
                  <Button size="small" type="link" icon={<EyeOutlined />} onClick={() => onFocusAlert(a.id)}>
                    详情
                  </Button>
                </div>
              ))}
            </div>
          </div>
        )}

        {/* 对话记录 */}
        {messages.map((m) => (
          <MessageBubble key={m.id} m={m} />
        ))}

        {!announcement && messages.length === 0 && !loading && (
          <div className="dots-chat-empty">小智正在值守，发现异常会主动汇报。</div>
        )}
      </div>

      <QueuePanel queue={queue} onRemove={removeFromQueue} />
      <div className="dots-chat-input">
        {/* 文件上传按钮（隐藏 input，点击触发选择） */}
        <Tooltip title="上传文件">
          <Button
            type="text"
            icon={<PaperClipOutlined style={{ fontSize: 18 }} />}
            onClick={() => fileInputRef.current?.click()}
            style={{ color: '#666', padding: '4px 8px' }}
          />
        </Tooltip>
        <input
          ref={fileInputRef}
          type="file"
          multiple
          accept=".txt,.md,.json,.csv,.xml,.html,.css,.js,.ts,.py,.java,.sql,.yaml,.yml,.log,.ini,.conf,.pdf,.doc,.docx,.xls,.xlsx,.ppt,.pptx"
          style={{ display: 'none' }}
          onChange={handleFileUpload}
        />
        {/* 已上传文件标签 */}
        {uploadedFiles.length > 0 && (
          <>
            <div style={{ width: 1, height: 16, background: '#e0e0e0' }} />
            {uploadedFiles.map(file => (
              <Tag
                key={file.id}
                closable
                onClose={(e) => { e.preventDefault(); handleRemoveFile(file.id); }}
                style={{ margin: 0 }}
              >
                <FileOutlined style={{ marginRight: 4 }} />
                {file.name.length > 15 ? file.name.slice(0, 15) + '...' : file.name}
              </Tag>
            ))}
          </>
        )}
        <Input.TextArea
          value={input}
          onChange={(e) => { historyIndexRef.current = -1; setInput(e.target.value); }}
          onKeyDown={handleInputKeyDown}
          placeholder={modelKey ? '向小智提问…（↑↓ 回显历史输入）' : '未配置对话模型'}
          autoSize={{ minRows: 1, maxRows: 4 }}
          disabled={!modelKey}
          onPressEnter={(e) => {
            if (e.nativeEvent.isComposing) return; // IME 组合输入确认候选不发送
            if (!e.shiftKey) {
              e.preventDefault();
              handleSend();
            }
          }}
        />
        {isProcessing ? (
          <Button icon={<StopOutlined />} onClick={stopStreaming}>停止</Button>
        ) : (
          <Button type="primary" icon={<SendOutlined />} onClick={handleSend} disabled={!modelKey || !input.trim()}>
            发送
          </Button>
        )}
      </div>
      <QueueStatusBar isProcessing={isProcessing} queueLength={queue.length} />
      {/* 历史归档 Modal（带时间戳的归档会话，点击只读弹窗查看） */}
      <Modal
        title="历史记录"
        open={historyVisible}
        onCancel={() => { setHistoryVisible(false); setSelectedIds([]); }}
        width={560}
        footer={[
          <Button
            key="batch"
            danger
            icon={<DeleteOutlined />}
            disabled={selectedIds.length === 0}
            onClick={batchDeleteSelected}
          >
            批量删除{selectedIds.length > 0 ? `（${selectedIds.length}）` : ''}
          </Button>,
          <Button key="close" type="primary" onClick={() => { setHistoryVisible(false); setSelectedIds([]); }}>
            关闭
          </Button>,
        ]}
      >
        <List
          size="small"
          loading={historyLoading}
          bordered
          style={{ maxHeight: 360, overflowY: 'auto' }}
          dataSource={sessionList}
          locale={{ emptyText: '暂无历史记录' }}
          renderItem={(s) => (
            <List.Item
              style={{ cursor: 'pointer' }}
              onClick={() => openArchiveView(s)}
              actions={[
                <Button key="open" type="link" size="small" onClick={(e) => { e.stopPropagation(); openArchiveView(s); }}>查看</Button>,
                <Button key="del" type="text" size="small" danger icon={<DeleteOutlined />} onClick={(e) => { e.stopPropagation(); deleteArchiveSession(s); }} />,
              ]}
            >
              <Checkbox
                checked={selectedIds.includes(s.id)}
                onClick={(e) => e.stopPropagation()}
                onChange={(e) => {
                  const v = e.target.checked;
                  setSelectedIds((prev) => (v ? Array.from(new Set([...prev, s.id])) : prev.filter((id) => id !== s.id)));
                }}
                style={{ marginRight: 8 }}
              />
              <List.Item.Meta
                title={s.title || '值守归档'}
                description={<span style={{ fontSize: 12, color: 'rgba(0,0,0,0.45)' }}>{formatTs(s.updatedAt || s.createdAt)}</span>}
              />
            </List.Item>
          )}
        />
      </Modal>

      {/* 归档只读查看 Modal */}
      <Modal
        title={`归档 · ${viewingArchive?.title || ''}`}
        open={!!viewingArchive}
        onCancel={closeArchiveView}
        width={720}
        footer={[<Button key="close" type="primary" onClick={closeArchiveView}>关闭</Button>]}
      >
        <div style={{ maxHeight: '60vh', overflowY: 'auto', minHeight: 120 }}>
          {archiveLoading ? (
            <div style={{ textAlign: 'center', padding: 24 }}><Spin size="small" /></div>
          ) : archiveMessages.map((m) => (
            <MessageBubble key={m.id} m={m} />
          ))}
          {!archiveLoading && archiveMessages.length === 0 && (
            <div style={{ textAlign: 'center', color: 'rgba(0,0,0,0.45)', padding: 16 }}>该归档无消息</div>
          )}
        </div>
      </Modal>
      <ProfileModal open={profileOpen} onClose={() => setProfileOpen(false)} scope={MEMORY_SCOPE} />
    </div>
  );
};

interface MonitorSnapshot {
  health: string;
  stats: SystemStats | null;
  resources: SystemResources | null;
  containerAlerts: ContainerLogAlert[];
  jobAlerts: AlertCard[];
}

/** 拉取右侧主动监控面板的数据快照（任一失败静默兜底） */
async function gatherMonitorSnapshot(): Promise<MonitorSnapshot> {
  const [health, stats, resources, containerAlerts, jobAlerts] = await Promise.allSettled([
    fetchHealth(),
    fetchSystemStats(),
    fetchSystemResources(),
    fetchContainerAlerts(),
    fetchAlerts(),
  ]);
  return {
    health: (health.status === 'fulfilled' && health.value?.status) ? health.value.status : 'unknown',
    stats: stats.status === 'fulfilled' ? stats.value : null,
    resources: resources.status === 'fulfilled' ? resources.value : null,
    containerAlerts: containerAlerts.status === 'fulfilled' ? containerAlerts.value : [],
    jobAlerts: jobAlerts.status === 'fulfilled' ? jobAlerts.value : [],
  };
}

/** 依据监控快照生成主动值守推送的提示词（有异常给处理建议，无异常给提问/任务引导） */
function buildProactivePrompt(snap: MonitorSnapshot): string {
  const activeLines = snap.containerAlerts
    .flatMap((c) => c.lines.filter((l) => l.status !== 'resolved').map((l) => ({ ...l, container: c.container })));
  const hasEvents = activeLines.length > 0 || snap.jobAlerts.length > 0;

  const s = snap.stats;
  const r = snap.resources;
  const cpu = r?.cpu?.usagePercent;
  const mem = r?.memory?.usagePercent;
  const disk = r?.disk?.length ? Math.max(...r.disk.map((d) => d.usagePercent ?? 0)) : undefined;

  const lines: string[] = [];
  lines.push(`- 平台健康：${snap.health}`);
  if (s) {
    lines.push(`- 概览：用户 ${s.users}（在线 ${s.onlineUsers}）、数据源 ${s.dataSources}、本体 ${s.ontologies}、实例 ${s.instances}、文件 ${s.files}、技能 ${s.skills}`);
    lines.push(`- 作业：流水线 总${s.pipelines.total}/运行${s.pipelines.running}/失败${s.pipelines.failed}；多模 总${s.mdpJobs.total}/运行${s.mdpJobs.running}/失败${s.mdpJobs.failed}`);
  }
  if (cpu != null || mem != null || disk != null) {
    const parts: string[] = [];
    if (cpu != null) parts.push(`CPU ${cpu.toFixed(0)}%`);
    if (mem != null) parts.push(`内存 ${mem.toFixed(0)}%`);
    if (disk != null) parts.push(`磁盘 ${disk.toFixed(0)}%`);
    lines.push(`- 资源：${parts.join('、')}`);
  }
  if (activeLines.length > 0) {
    lines.push(`- 容器日志告警（active）${activeLines.length} 条：`);
    for (const l of activeLines.slice(0, 5)) {
      lines.push(`  - [${l.container}] ${l.aiTitle || l.message.slice(0, 80)}`);
      if (l.aiSummary) lines.push(`    影响：${l.aiSummary.slice(0, 120)}`);
    }
  }
  if (snap.jobAlerts.length > 0) {
    lines.push(`- 作业异常 ${snap.jobAlerts.length} 条：`);
    for (const a of snap.jobAlerts.slice(0, 5)) {
      lines.push(`  - [${a.sourceLabel}] ${a.title}${a.detail ? `（${a.detail.slice(0, 80)}）` : ''}`);
    }
  }

  const task = hasEvents
    ? '当前存在异常，请给出针对性的关键处理建议：先判断影响面与优先级，再给出下一步动作；'
      + '并引导用户「基于源码进行问题定位」——依据容器名与日志里的类名/异常关键词，指出错误大致属于哪个服务模块'
      + '（如 ontomind-server / ontomind-agent / ontomind-mcp / ontomind-web 等），'
      + '给出可在源码中检索的精确关键词（类名、方法名、异常类型或日志片段），帮助用户快速定位到具体代码位置。'
    : '当前平台运行正常，请给出一条引导用户提问或推进任务的方向（例如建议关注某个模块、发起一次建模/实例化任务，或值得排查的方向），让值守更有价值。';

  return '你是 OntoMind 平台的主动值守助手「小智」。请基于下面这份当前平台监控快照独立思考，给出一条关键建议或提议，直接推送给用户。\n\n'
    + '【监控快照】\n' + lines.join('\n') + '\n\n'
    + `【要求】${task}\n`
    + '- 用中文，简洁（150 字以内），可用 Markdown 列表。\n'
    + '- 不要寒暄，不要复述快照原文，给出的是你思考后的关键建议/提议。';
}

/** 汇总当前活跃的容器错误告警，供主动播报使用。 */
function collectActive(containerAlerts: ContainerLogAlert[]): AnnouncedAlert[] {
  const list: AnnouncedAlert[] = [];
  for (const c of containerAlerts) {
    for (const l of c.lines) {
      if (l.status === 'resolved' || !l.id) continue;
      list.push({
        id: l.id,
        title: l.aiTitle || l.message.slice(0, 80),
        container: c.container,
      });
    }
  }
  return list;
}

export default DotsChat;
