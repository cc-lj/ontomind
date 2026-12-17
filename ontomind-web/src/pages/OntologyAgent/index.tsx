import { useState, useEffect, useRef, useCallback, useMemo, memo } from 'react';
import {
  Card, Input, Button, Space, Typography, Avatar, Spin, Empty,
  Tooltip, message, Tag, Modal, Divider, Table, Form, Select,
  InputNumber, TimePicker, Popconfirm, Badge, Segmented, Row, Col,
  Upload, Checkbox, Switch,
} from 'antd';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import rehypeRaw from 'rehype-raw';
import MarkdownTable from '@/components/MarkdownTable';
import {
  SendOutlined, RobotOutlined, UserOutlined, DeleteOutlined,
  CopyOutlined, StopOutlined, ClearOutlined, PlusOutlined,
  HistoryOutlined, CheckCircleOutlined, CloseCircleOutlined,
  ToolOutlined, CalendarOutlined, EditOutlined,
  PlayCircleOutlined, CloseOutlined, ArrowLeftOutlined,
  ClockCircleOutlined, SearchOutlined, BookOutlined,
  ThunderboltOutlined, CodeOutlined, FileTextOutlined, DatabaseOutlined,
  PaperClipOutlined, FileOutlined, DownloadOutlined,
  ReloadOutlined, UploadOutlined, InboxOutlined, ApiOutlined,
  ProfileOutlined, MenuFoldOutlined, MenuUnfoldOutlined,
  MessageOutlined, PauseCircleOutlined, CaretRightOutlined,
  ShopOutlined,
} from '@ant-design/icons';
import { getUsername, getToken } from '@/utils/auth';
import { copyToClipboard } from '@/utils/clipboard';
import { formatDateTime } from '@/utils/format';
import { listOntologyKbs } from '@/api/multiModalKnowledge';
import { getProviderList } from '@/api/model';
import type { ModelProvider } from '@/types';
import { isEmbeddingModel } from '@/utils/model';
import { getDataSourceList } from '@/api/datasource';
import { getAvailableMcpServers } from '@/api/mcpServer';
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
import {
  listScheduleTasks,
  createScheduleTask as apiCreateScheduleTask,
  updateScheduleTask as apiUpdateScheduleTask,
  deleteScheduleTask as apiDeleteScheduleTask,
  runScheduleTask,
  pauseScheduleTask,
  resumeScheduleTask,
  batchDeleteScheduleTasks,
  getScheduleMessages,
  clearScheduleMessages,
  deleteScheduleMessage,
  batchDeleteScheduleMessages,
} from '@/api/agentSchedule';
import type { AgentScheduleTaskDto, ScheduleMessageDto } from '@/api/agentSchedule';
import {
  listUserSkills,
  addUserSkill as apiAddUserSkill,
  removeUserSkill as apiRemoveUserSkill,
} from '@/api/agentSkill';
import { TracePanel } from '@/components/TracePanel';
import ApiTokenPanel from './ApiTokenPanel';
import { useChatQueue } from '@/hooks/useChatQueue';
import QueueStatusBar from '@/components/QueueStatusBar';
import QueuePanel from '@/components/QueuePanel';
import {
  createStream,
  updateStream,
  subscribeStream,
  getStreamState,
  isStreamActive,
  cancelStream as cancelStreamMgr,
  completeStream,
  loadStreamBuffer,
} from '@/services/streamManager';
import dayjs from 'dayjs';
import weekday from 'dayjs/plugin/weekday';

dayjs.extend(weekday);

const { Text, Paragraph, Title } = Typography;

/** 过滤思维链中的无效内容（LLM 生成的 emoji 表情装饰、无意义拟人化输出） */
function sanitizeThinkingContent(content: string): string {
  if (!content) return content;
  // LLM 拟人化"表演"行：emoji艺术字符 + 单个英文动词 + ...
  // 例如: ಠ_ಠ cogitating... / ( ͡° ͜ʖ ͡°) pondering... / (¬_¬) brainstorming...
  const fillerVerbs = [
    'deliberating', 'formulating', 'musing', 'ruminating',
    'cogitating', 'mulling', 'computing', 'contemplating', 'reflecting', 'reasoning',
    'thinking', 'pondering', 'wondering', 'considering', 'analyzing',
    'processing', 'evaluating', 'assessing', 'weighing', 'deciding',
    'calculating', 'deducing', 'inferring', 'speculating', 'surmising',
    'conjecturing', 'meditating', 'brooding', 'dwelling',
    'brainstorming', 'synthesizing', 'composing', 'generating', 'imagining',
  ];
  const verbPattern = new RegExp(`\\b(${fillerVerbs.join('|')})\\.{3,}$`, 'i');

  // 逐行过滤：含中文的保留，以 fillerVerb... 结尾且无实质内容的剔除
  const lines = content.split('\n');
  const filtered = lines.filter((line) => {
    const trimmed = line.trim();
    if (!trimmed) return false; // 去除空行（后面统一加回单个空行）
    // 包含中文 → 真实思考内容，保留
    if (/[一-鿿]/.test(trimmed)) return true;
    // 以 fillerVerb... 结尾 → emoji 表演行，剔除
    if (verbPattern.test(trimmed)) return false;
    // 其他英文/代码内容保留
    return true;
  });

  return filtered.join('\n').trim();
}

/** 格式化文件大小（模块级纯函数，避免组件内重创建导致 memo 失效） */
function formatFileSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

interface OntologyInfo {
  id: string;
  name: string;
  description?: string;
  ontologyId?: string;
  jenaModelName?: string;
  instanceId?: string;
  tenantId?: string;
}

interface UploadedFile {
  id: string;
  name: string;
  size: number;
  /** Agent 侧返回的对象引用（object_key 或本地路径），发送时提示 agent 用 read_file 读取 */
  reference?: string;
  /** 相对工作目录的本地路径（按用户隔离子目录），供 agent read_file 读取，避免同名附件跨用户互踩 */
  read_path?: string;
}

interface TraceEvent {
  eventId: string;
  eventType: string;
  timestamp: string;
  parentId?: string;
  depth: number;
  name: string;
  status: 'pending' | 'running' | 'success' | 'failed';
  message?: string;
  data?: Record<string, any>;
  inputData?: any;
  outputData?: any;
  durationMs?: number;
  /** 结束时间戳：_end 事件合并进 _start 时保留，总耗时需用它覆盖「结果生成」等末环节时长 */
  endTimestamp?: string;
  collapsible: boolean;
  collapsed?: boolean;
  category: string;
}

interface ChatMessage {
  id: string;
  /** 稳定幂等键：新消息=客户端 uid，落库后=后端 metadata.clientId，用于 upsert 去重 */
  clientId?: string;
  role: 'user' | 'assistant' | 'system';
  content: string;
  timestamp: string;
  thinkingContent?: string; // 思维链内容
  status?: 'pending' | 'thinking' | 'streaming' | 'done' | 'cancelled' | 'error'; // 消息状态
  traceEvents?: TraceEvent[]; // 执行轨迹事件
  generatedFiles?: GeneratedFile[]; // 生成的可下载文件列表
}

interface GeneratedFile {
  name: string;
  path: string;
  size: number;
  modified: string;
  content_type: string;
}

interface ChatSession {
  id: string;
  title: string;
  messages: ChatMessage[];
  hermesSessionId?: string;
  createdAt: string;
  currentTaskId?: string; // 当前正在执行的任务ID
  _messagesLoaded?: boolean; // 是否已从后端加载历史消息（新建会话为 true）
  ontologyId?: string; // 该会话绑定的本体库 ID（逗号分隔，用于切换会话时恢复本体库选择）
  datasourceIds?: string; // 该会话勾选的数据库 ID（逗号分隔，用于切换会话时恢复虚拟库选择）
  mcpServerIds?: string; // 该会话勾选的外部 MCP 服务 ID（逗号分隔）
}

interface ScheduleTask {
  id: string;
  name: string;
  executionCount: 'single' | 'multiple';
  frequency: 'hourly' | 'daily' | 'weekly' | 'monthly';
  hourInterval?: number;
  weeklyDay?: number;
  monthlyDay?: number;
  executionTime: string;
  command?: string;
  model?: string;
  ontologyNames?: string;
  webhookUrl?: string;
  lastResult?: string;
  status: 'active' | 'paused' | 'completed' | 'running';
  nextRun: string;
  lastRun?: string;
  runCount: number;
  createdAt: string;
}

interface TaskExecutionLog {
  taskId: string;
  taskName: string;
  status: 'success' | 'failed' | 'running';
  message: string;
  executedAt: string;
}

interface Skill {
  id: string;
  name: string;
  description: string;
  tag: string;
  prompt: string;
  isMarket?: boolean;  // 保留兼容性
  source?: string;     // 技能来源：builtin / hub-installed / local / mcp_server / user
  updatedAt?: string;  // 磁盘技能 SKILL.md 修改时间（用于「最新上传优先」排序）
}

const AGENT_API_BASE = '/ontomind/agent';

// hermes 路由已启用 JWT 鉴权，fetch 需手动带 Bearer Token（axios 拦截器不覆盖裸 fetch）
const hermesHeaders = (extra?: Record<string, string>): Record<string, string> => {
  const token = getToken();
  const headers: Record<string, string> = { ...(extra || {}) };
  if (token) headers['Authorization'] = `Bearer ${token}`;
  return headers;
};
const STORAGE_KEY = 'hermes_sessions';
const ACTIVE_SESSION_KEY = 'hermes_active_session';
const SCHEDULE_STORAGE_KEY = 'hermes_schedules';
const ONTOLOGY_SELECTION_KEY = 'hermes_selected_ontologies';
const DATASOURCE_SELECTION_KEY = 'hermes_selected_datasources';
const MCP_SELECTION_KEY = 'hermes_selected_mcp_servers';
const EXECUTION_LOG_KEY = 'hermes_execution_logs';
const MY_SKILLS_KEY = 'hermes_my_skills';
const MY_SKILLS_OWNER_KEY = 'hermes_my_skills_owner';
// 技能市场「显示系统默认技能」开关，按用户名分键持久化（不同用户互不影响）
const SHOW_SYSTEM_DEFAULT_SKILLS_KEY = 'hermes_skill_market_show_system_default';
const skillVisibilityKey = (username: string) =>
  `${SHOW_SYSTEM_DEFAULT_SKILLS_KEY}:${username || 'anonymous'}`;
const INPUT_HISTORY_KEY = 'hermes_input_history';
const INPUT_HISTORY_MAX = 50; // 最多保留的历史输入条数

function parseConfig(configJson: string | null): Record<string, any> | null {
  if (!configJson) return null;
  try { return JSON.parse(configJson); } catch { return null; }
}

const WEEKDAY_OPTIONS = [
  { value: 0, label: '周日' },
  { value: 1, label: '周一' },
  { value: 2, label: '周二' },
  { value: 3, label: '周三' },
  { value: 4, label: '周四' },
  { value: 5, label: '周五' },
  { value: 6, label: '周六' },
];

const MONTHLY_DAY_OPTIONS = Array.from({ length: 31 }, (_, i) => ({ value: i + 1, label: `${i + 1}号` }));

// 技能标签列表（包含 Hermes 技能分类）
const SKILL_TAGS = ['全部', 'MCP工具', 'autonomous-ai-agents', 'creative', 'data-science', 'devops', 'email', 'gaming', 'github', 'mcp', 'media', 'mlops', 'note-taking', 'productivity', 'red-teaming', 'research', 'smart-home', 'software-development', '其他'];

// 技能市场专用分类：用户自己通过网页上传的技能（后端 source=user）
const USER_UPLOADED_TAG = '我上传的';

const isUserUploadedSkill = (skill: Skill) => skill.source === 'user';

// 系统默认技能：共享/内置技能（含 CLI 已装的 hub/local）；用户上传与 MCP 工具不算
const isSystemDefaultSkill = (skill: Skill) =>
  skill.source !== 'user' && skill.source !== 'mcp_server';

/** 模块级 Hermes 状态缓存：跨组件 mount 保持，避免每次进入页面都显示"服务不可用" */
let hermesStatusCache: { available: boolean; version?: string; error?: string } | null = null;

/**
 * 规范化原始 trace 事件并合并到现有事件数组中。
 * - _start 事件：直接追加（status='running'）
 * - _end 事件：查找匹配的 _start 并就地更新其 status/duration/message/outputData
 * - 未匹配的 _end 事件：降级追加
 * - 不截断：完整保留整条执行轨迹
 */
function mergeTraceEvent(events: TraceEvent[], raw: any): TraceEvent[] {
  const newEvent: TraceEvent = {
    eventId: raw.event_id || raw.eventId,
    eventType: raw.event_type || raw.eventType,
    timestamp: raw.timestamp,
    parentId: raw.parent_id ?? raw.parentId,
    depth: raw.depth ?? 0,
    name: raw.name,
    status: raw.status || 'running',
    message: raw.message,
    data: raw.data,
    inputData: raw.input_data ?? raw.inputData,
    outputData: raw.output_data ?? raw.outputData,
    durationMs: raw.duration_ms ?? raw.durationMs,
    collapsible: raw.collapsible ?? true,
    collapsed: raw.collapsed ?? true,
    category: raw.category || 'general',
  };

  if (newEvent.eventType && newEvent.eventType.endsWith('_end')) {
    const startType = newEvent.eventType.replace('_end', '_start');
    const idx = events.findIndex(e => e.eventType === startType && e.status === 'running');
    if (idx >= 0) {
      const updated = [...events];
      updated[idx] = {
        ...updated[idx],
        status: newEvent.status || 'success',
        durationMs: newEvent.durationMs ?? updated[idx].durationMs,
        message: newEvent.message || updated[idx].message,
        outputData: newEvent.outputData ?? updated[idx].outputData,
        // 保留结束时间戳：总耗时按「末环节结束 - 首环节开始」计算，否则会漏掉最后一段（结果生成）
        endTimestamp: newEvent.timestamp,
      };
      return updated;
    }
    // 未匹配到 _start，降级追加
  }
  return [...events, newEvent];
}

/**
 * 单条聊天消息组件（memo）：历史消息引用稳定时不重渲染，
 * Markdown 渲染用 useMemo 只在 msg.content 变化时重 parse，避免流式期间全列表反复解析。
 */
const ChatMessageItem = memo<{
  msg: ChatMessage;
  activeSessionId: string | null;
  onDownloadFile: (file: GeneratedFile) => void;
  onCopy: (content: string) => void;
}>(({ msg, activeSessionId, onDownloadFile, onCopy }) => {
  // 流式阶段降级为纯文本：避免逐 token 用 rehypeRaw 重解析整段 Markdown（O(n²)）
  const isStreaming = msg.status === 'streaming';

  // 缓存 Markdown 渲染结果：仅在内容 / 会话 / 下载回调 / 流式结束 变化时重解析
  const markdown = useMemo(() => {
    if (msg.role !== 'assistant' || !msg.content || isStreaming) return null;
    return (
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        rehypePlugins={[rehypeRaw]}
        components={{
          table: (props) => <MarkdownTable {...props} sessionId={activeSessionId} />,
          a: ({ href, children, ...props }) => {
            // 检测 Agent 文件下载链接
            if (href && (href.startsWith('/home/') || href.startsWith('/tmp/'))) {
              return (
                <a
                  onClick={(e) => {
                    e.preventDefault();
                    onDownloadFile({
                      name: href.split('/').pop() || 'file',
                      path: href,
                      size: 0,
                      modified: '',
                      content_type: '',
                    });
                  }}
                  style={{ color: '#1677ff', cursor: 'pointer', textDecoration: 'underline' }}
                >
                  {children}
                </a>
              );
            }
            return <a href={href} target="_blank" rel="noopener noreferrer" {...props}>{children}</a>;
          },
        }}
      >{msg.content || ''}</ReactMarkdown>
    );
  }, [msg.content, isStreaming, activeSessionId, onDownloadFile]);

  // 缓存思维链清洗结果：避免每次渲染产生新字符串引用击穿 TracePanel 的 memo
  const thinkingContent = useMemo(
    () => sanitizeThinkingContent(msg.thinkingContent || '') || undefined,
    [msg.thinkingContent],
  );

  return (
    <div style={{ display: 'flex', gap: 12, marginBottom: 20, justifyContent: msg.role === 'user' ? 'flex-end' : 'flex-start' }}>
      {msg.role !== 'user' && (
        <Avatar
          icon={msg.role === 'system' ? <CalendarOutlined /> : <RobotOutlined />}
          style={{ background: msg.role === 'system' ? '#faad14' : '#722ed1', flexShrink: 0 }}
        />
      )}
      <div style={{
        ...(msg.role === 'user' ? { maxWidth: '70%' } : { flex: 1 }),
        minWidth: 0, padding: '12px 16px', borderRadius: 12,
        background: msg.role === 'user' ? '#1677ff' : msg.role === 'system' ? '#fffbe6' : '#f5f5f5',
        color: msg.role === 'user' ? '#fff' : 'rgba(0,0,0,0.88)',
        border: msg.role === 'system' ? '1px solid #ffe58f' : 'none',
        overflow: 'hidden', overflowWrap: 'break-word', wordBreak: 'break-word',
      }}>
        {/* 任务状态标签 */}
        {msg.role === 'assistant' && msg.status && (
          <div style={{ marginBottom: 8 }}>
            {msg.status === 'thinking' && <Tag color="processing" icon={<Spin size="small" />}>思考中...</Tag>}
            {msg.status === 'streaming' && <Tag color="blue" icon={<Spin size="small" />}>输出中...</Tag>}
            {msg.status === 'done' && <Tag color="success" icon={<CheckCircleOutlined />}>完成</Tag>}
            {msg.status === 'cancelled' && <Tag color="warning" icon={<CloseCircleOutlined />}>已取消</Tag>}
            {msg.status === 'error' && <Tag color="error" icon={<CloseCircleOutlined />}>错误</Tag>}
          </div>
        )}

        {/* 执行轨迹（含思维链：LLM 推理详情融入对应环节） */}
        {msg.role === 'assistant' && msg.traceEvents && msg.traceEvents.length > 0 && (
          <div style={{ marginBottom: 12 }}>
            <TracePanel
              events={msg.traceEvents}
              defaultCollapsed={true}
              maxHeight={300}
              thinkingContent={thinkingContent}
            />
          </div>
        )}

        {/* 消息内容：流式阶段纯文本，完成后完整 Markdown 渲染 */}
        {msg.role === 'assistant' ? (
          msg.content ? (
            isStreaming ? (
              <div style={{ whiteSpace: 'pre-wrap', fontSize: 14, lineHeight: 1.7 }}>{msg.content}</div>
            ) : (
              <div className="markdown-body" style={{ fontSize: 14, lineHeight: 1.7 }}>
                {markdown}
              </div>
            )
          ) : null
        ) : (
          <div style={{ whiteSpace: 'pre-wrap', fontSize: 14, lineHeight: 1.7 }}>{msg.content}</div>
        )}

        {/* 生成的文件下载列表 */}
        {msg.role === 'assistant' && msg.generatedFiles && msg.generatedFiles.length > 0 && (
          <div style={{
            marginTop: 12,
            padding: '10px 12px',
            background: 'rgba(22, 119, 255, 0.06)',
            borderRadius: 8,
            borderLeft: '3px solid #1677ff',
          }}>
            <div style={{ fontWeight: 500, marginBottom: 8, color: '#1677ff', fontSize: 13 }}>
              📎 生成的文件
            </div>
            {msg.generatedFiles.map((file, idx) => (
              <div key={idx} style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                padding: '6px 8px',
                background: '#fff',
                borderRadius: 6,
                marginBottom: idx < msg.generatedFiles!.length - 1 ? 6 : 0,
                border: '1px solid #f0f0f0',
              }}>
                <Space>
                  <FileTextOutlined style={{ color: '#1677ff' }} />
                  <span style={{ fontSize: 13, fontWeight: 500 }}>{file.name}</span>
                  <span style={{ fontSize: 11, color: '#999' }}>{formatFileSize(file.size)}</span>
                </Space>
                <Button
                  type="link"
                  size="small"
                  icon={<DownloadOutlined />}
                  onClick={() => onDownloadFile(file)}
                  style={{ fontSize: 12, padding: '0 4px' }}
                >
                  下载
                </Button>
              </div>
            ))}
          </div>
        )}
        <div style={{ fontSize: 11, marginTop: 6, opacity: 0.6, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <span>{formatDateTime(msg.timestamp)}</span>
          {msg.content && (
            <Tooltip title="复制">
              <Button type="text" size="small" icon={<CopyOutlined style={{ color: msg.role === 'user' ? '#fff' : undefined, fontSize: 12 }} />}
                onClick={() => onCopy(msg.content)} style={{ padding: 0, height: 20, minWidth: 20 }} />
            </Tooltip>
          )}
        </div>
      </div>
      {msg.role === 'user' && <Avatar icon={<UserOutlined />} style={{ background: '#87d068', flexShrink: 0 }} />}
    </div>
  );
});

export default function OntologyAgentPage() {
  // 当前登录身份：技能市场按用户隔离，缓存与请求都要跟随该身份
  const currentUsername = getUsername() || '';
  const prevUsernameRef = useRef<string | null>(null);

  const [sessions, setSessions] = useState<ChatSession[]>(() => {
    try {
      const raw = localStorage.getItem(STORAGE_KEY);
      if (!raw) return [];
      // 保护：如果数据过大（>2MB），直接清空旧数据（防止JSON.parse OOM）
      if (raw.length > 2 * 1024 * 1024) {
        console.warn('Session data too large, clearing...');
        localStorage.removeItem(STORAGE_KEY);
        return [];
      }
      const parsed = JSON.parse(raw);
      // 限制每个 session 的消息数量，截断过长内容
      if (Array.isArray(parsed)) {
        for (const s of parsed) {
          if (s.messages && s.messages.length > 20) {
            s.messages = s.messages.slice(-10);
          }
          // 完整展示消息内容（不再截断），thinking 链仍做上限保护防止内存暴涨
          for (const m of s.messages || []) {
            if (m.thinkingContent && m.thinkingContent.length > 2000) {
              m.thinkingContent = m.thinkingContent.slice(0, 2000) + '\n...(已截断)';
            }
            // 清理页面刷新后遗留的进行中状态 — 但如果 StreamManager 中仍有活跃流则保留
            if (m.role === 'assistant' && (m.status === 'thinking' || m.status === 'streaming') && !isStreamActive(s.id)) {
              m.status = undefined;
            }
          }
          // ★ 优先从 StreamManager 专用 key 恢复流内容，再为仍为空的 assistant 添加占位文本
          for (const m of s.messages) {
            if (m.role === 'assistant' && !m.content) {
              // 检查 StreamManager 专用 key 是否有缓冲内容
              const buf = loadStreamBuffer(STORAGE_KEY, s.id);
              if (buf?.content) {
                m.content = buf.content;
                if (buf.thinkingContent) m.thinkingContent = buf.thinkingContent;
                if (buf.traceEvents?.length) m.traceEvents = buf.traceEvents;
                // ★ 如果内容不是取消占位文本，说明任务实际已完成，修正状态为 done
                if (buf.status === 'cancelled' && buf.content !== '任务已取消' && buf.content !== '任务已停止运行') {
                  m.status = 'done';
                } else if (buf.status) {
                  m.status = buf.status;
                }
              } else if (isStreamActive(s.id)) {
                // 流仍在运行中（thinking 阶段尚无文本），保留空内容让 subscribeStream 接管
                continue;
              } else {
                m.content = '> 页面刷新，任务已中断';
              }
            }
          }
        }
      }
      return parsed;
    } catch {
      localStorage.removeItem(STORAGE_KEY);
      return [];
    }
  });
  const [activeSessionId, setActiveSessionId] = useState<string | null>(() => {
    try { return localStorage.getItem(ACTIVE_SESSION_KEY); }
    catch { return null; }
  });
  const [inputValue, setInputValue] = useState('');
  const [loading, setLoading] = useState(false);
  const [hermesStatus, setHermesStatus] = useState<{ available: boolean; version?: string; error?: string } | null>(hermesStatusCache);
  const [currentTaskId, setCurrentTaskId] = useState<string | null>(null); // 当前任务ID
  const [taskStatus, setTaskStatus] = useState<'idle' | 'thinking' | 'streaming' | 'cancelling'>('idle'); // 任务状态

  // 本体相关状态
  const [ontologies, setOntologies] = useState<OntologyInfo[]>([]);
  const [selectedOntologyIds, setSelectedOntologyIds] = useState<string[]>(() => {
    try {
      const raw = localStorage.getItem(ONTOLOGY_SELECTION_KEY);
      return raw ? JSON.parse(raw) : [];
    } catch { return []; }
  });

  // 虚拟库：数据库（注册数据源）与外部 MCP 服务选择（勾选才进上下文）
  const [selectedDatasourceIds, setSelectedDatasourceIds] = useState<string[]>(() => {
    try {
      const raw = localStorage.getItem(DATASOURCE_SELECTION_KEY);
      return raw ? JSON.parse(raw) : [];
    } catch { return []; }
  });
  const [selectedMcpServerIds, setSelectedMcpServerIds] = useState<string[]>(() => {
    try {
      const raw = localStorage.getItem(MCP_SELECTION_KEY);
      return raw ? JSON.parse(raw) : [];
    } catch { return []; }
  });
  const [datasources, setDatasources] = useState<{ id: string; name: string; type: string }[]>([]);
  const [availableMcpServers, setAvailableMcpServers] = useState<{ id: string; name: string; type: string; schemaLoad: string }[]>([]);

  // 模型选择状态
  const [activeProviders, setActiveProviders] = useState<ModelProvider[]>([]);
  const [selectedModelKey, setSelectedModelKey] = useState<string>('');

  // 文件上传状态
  const [uploadedFiles, setUploadedFiles] = useState<UploadedFile[]>([]);
  const fileInputRef = useRef<HTMLInputElement>(null);

  // 功能模态框状态
  // 右侧面板模式
  const [rightPanelMode, setRightPanelMode] = useState<'chat' | 'schedule' | 'skill' | 'api'>('chat');

  // 左侧面板收缩状态（收起后右侧对话区获得更大展示空间）
  const [leftCollapsed, setLeftCollapsed] = useState(false);

  // 日程管理状态
  const [scheduleTasks, setScheduleTasks] = useState<ScheduleTask[]>(() => {
    try {
      const raw = localStorage.getItem(SCHEDULE_STORAGE_KEY);
      return raw ? JSON.parse(raw) : [];
    } catch { return []; }
  });
  const [executionLogs, setExecutionLogs] = useState<TaskExecutionLog[]>(() => {
    try {
      const raw = localStorage.getItem(EXECUTION_LOG_KEY);
      return raw ? JSON.parse(raw) : [];
    } catch { return []; }
  });
  const [scheduleModalOpen, setScheduleModalOpen] = useState(false);
  const [editingTask, setEditingTask] = useState<ScheduleTask | null>(null);
  const [scheduleSaving, setScheduleSaving] = useState(false);
  const [scheduleForm] = Form.useForm();
  // 日程自己的本体知识库选择（与聊天区 selectedOntologyIds 相互独立）
  const [scheduleOntologyIds, setScheduleOntologyIds] = useState<string[]>([]);
  // 日程批量删除选中项 + 专有输出窗口
  const [selectedScheduleIds, setSelectedScheduleIds] = useState<React.Key[]>([]);
  const [scheduleOutputTask, setScheduleOutputTask] = useState<ScheduleTask | null>(null);
  const [scheduleOutputMessages, setScheduleOutputMessages] = useState<ScheduleMessageDto[]>([]);
  const [scheduleOutputLoading, setScheduleOutputLoading] = useState(false);
  const [selectedOutputMessageIds, setSelectedOutputMessageIds] = useState<React.Key[]>([]);

  // 技能管理状态
  const [mySkills, setMySkills] = useState<Skill[]>(() => {
    try {
      // 本地缓存按用户隔离：共用浏览器切换账号后，不能让后一位用户看到前一位用户的「我的技能」
      if (localStorage.getItem(MY_SKILLS_OWNER_KEY) !== currentUsername) return [];
      const raw = localStorage.getItem(MY_SKILLS_KEY);
      return raw ? JSON.parse(raw) : [];
    } catch { return []; }
  });
  const [skillSearchValue, setSkillSearchValue] = useState('');
  const [skillFilter, setSkillFilter] = useState('全部');
  const [skillTab, setSkillTab] = useState<'my' | 'hermes'>('my');
  // 是否展示系统默认技能（默认开启）；按用户持久化，切换账号后读取各自的配置
  const [showSystemDefaultSkills, setShowSystemDefaultSkills] = useState<boolean>(() => {
    try {
      const raw = localStorage.getItem(skillVisibilityKey(currentUsername));
      return raw === null ? true : raw !== '0';
    } catch { return true; }
  });
  const [hermesSkills, setHermesSkills] = useState<Skill[]>([]);
  const [skillsLoading, setSkillsLoading] = useState(false);
  const [importModalOpen, setImportModalOpen] = useState(false);
  const [importSkillName, setImportSkillName] = useState('');
  const [importFileList, setImportFileList] = useState<any[]>([]);
  const [importUploading, setImportUploading] = useState(false);
  const [conflictModalOpen, setConflictModalOpen] = useState(false);
  const [conflictSkillName, setConflictSkillName] = useState('');
  const [conflictFormData, setConflictFormData] = useState<FormData | null>(null);
  const [profileModalOpen, setProfileModalOpen] = useState(false);
  const [profileData, setProfileData] = useState<any>(null);
  const [profileLoading, setProfileLoading] = useState(false);
  const [editPref, setEditPref] = useState<any>(null);
  const [editPrefValue, setEditPrefValue] = useState('');

  const frequency = Form.useWatch('frequency', scheduleForm);
  const executionCount = Form.useWatch('executionCount', scheduleForm);

  const messagesEndRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<any>(null);

  // 输入历史（上下箭头回显）：historyRef 存已发送内容，index 指向当前回显位置，-1 表示未在回显状态
  const inputHistoryRef = useRef<string[] | null>(null);
  if (inputHistoryRef.current === null) {
    // 惰性初始化：从 localStorage 恢复跨刷新历史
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

  // 持久化输入历史到 localStorage（跨页面刷新保留）
  const persistInputHistory = () => {
    try {
      localStorage.setItem(INPUT_HISTORY_KEY, JSON.stringify(inputHistoryRef.current ?? []));
    } catch { /* quota exceeded */ }
  };

  // 用 ref 存储 sessions 的最新值，供异步回调读取最新 sessions，避免 stale closure
  const sessionsRef = useRef(sessions);
  sessionsRef.current = sessions;

  const activeSession = sessions.find(s => s.id === activeSessionId);

  // 持久化（节流，避免流式输出时频繁写入 localStorage）
  const persistTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const isStreamingRef = useRef(false); // 流式输出中不写 localStorage
  const [persistTick, setPersistTick] = useState(0); // 流结束后强制触发一次持久化

  // 可直接调用的 localStorage 持久化函数（不依赖 React state，卸载时也能写入）
  const persistSessionsToStorage = (sess: ChatSession[]) => {
    try {
      const trimmed = sess.map(s => ({
        ...s,
        messages: s.messages.slice(-10).map(m => ({
          ...m,
          content: m.content,
          thinkingContent: m.thinkingContent && m.thinkingContent.length > 1000 ? m.thinkingContent.slice(0, 1000) + '\n...(已截断)' : m.thinkingContent,
          traceEvents: m.traceEvents,
        })),
      }));
      const data = JSON.stringify(trimmed);
      if (data.length > 2 * 1024 * 1024) {
        console.warn('Session data too large for localStorage, discarding...');
        const minimal = sess.map(s => ({
          ...s,
          messages: s.messages.slice(-3).map(m => ({
            ...m,
            content: m.content && m.content.length > 1000 ? m.content.slice(0, 1000) + '\n...(已截断)' : m.content,
            thinkingContent: undefined,
            traceEvents: undefined,
          })),
        }));
        localStorage.setItem(STORAGE_KEY, JSON.stringify(minimal));
      } else {
        localStorage.setItem(STORAGE_KEY, data);
      }
    } catch (e) { /* quota exceeded */ }
  };

  // ★ 流式缓冲区持久化（读取 StreamManager 状态，组件卸载时安全）
  const flushAndPersist = () => {
    let sessionsToPersist = sessionsRef.current;
    console.log('[OntologyAgent] flushAndPersist called, sessions:', sessionsToPersist.length);

    // 从 StreamManager 获取活跃流的最新内容
    for (const s of sessionsToPersist) {
      const streamState = getStreamState(s.id);
      // ★ 即使没有 content，只要还有 thinking/trace 就合并（避免丢失进行中的流状态）
      if (!streamState) continue;
      if (!streamState.content && !streamState.thinkingContent && streamState.traceEvents.length === 0) continue;
      // 找到最后一条 assistant 消息合并
      const msgs = [...s.messages];
      const lastAsstIdx = msgs.map(m => m.role).lastIndexOf('assistant');
      if (lastAsstIdx >= 0) {
        msgs[lastAsstIdx] = {
          ...msgs[lastAsstIdx],
          content: streamState.content || msgs[lastAsstIdx].content,
          thinkingContent: (streamState.thinkingContent?.length || 0) > 5000 ? streamState.thinkingContent!.slice(0, 5000) : streamState.thinkingContent,
          traceEvents: streamState.traceEvents,
          status: streamState.status,
          generatedFiles: streamState.generatedFiles,
        };
      }
      sessionsToPersist = sessionsToPersist.map(ss => ss.id === s.id ? { ...ss, messages: msgs } : ss);
    }

    // 清理 streaming/thinking 状态（不添加占位 — 流可能仍在运行）
    for (const s of sessionsToPersist) {
      for (const m of s.messages) {
        if (m.role === 'assistant' && (m.status === 'thinking' || m.status === 'streaming')) {
          m.status = undefined;
        }
      }
    }

    persistSessionsToStorage(sessionsToPersist);
  };

  useEffect(() => {
    // 流式输出中不写 localStorage（防止 OOM）
    if (isStreamingRef.current) return;
    if (persistTimerRef.current) clearTimeout(persistTimerRef.current);
    persistTimerRef.current = setTimeout(() => {
      persistSessionsToStorage(sessions);
    }, 2000); // 2秒防抖，降低写入频率
    return () => {
      if (persistTimerRef.current) clearTimeout(persistTimerRef.current);
    };
  }, [sessions, persistTick]);

  useEffect(() => {
    try {
      if (activeSessionId) localStorage.setItem(ACTIVE_SESSION_KEY, activeSessionId);
      else localStorage.removeItem(ACTIVE_SESSION_KEY);
    } catch { /* */ }
  }, [activeSessionId]);

  // ★ 持久化本体库选择
  useEffect(() => {
    try {
      localStorage.setItem(ONTOLOGY_SELECTION_KEY, JSON.stringify(selectedOntologyIds));
    } catch { /* */ }
  }, [selectedOntologyIds]);

  // ★ 持久化虚拟库选择（数据库 + 外部 MCP）
  useEffect(() => {
    try {
      localStorage.setItem(DATASOURCE_SELECTION_KEY, JSON.stringify(selectedDatasourceIds));
    } catch { /* */ }
  }, [selectedDatasourceIds]);
  useEffect(() => {
    try {
      localStorage.setItem(MCP_SELECTION_KEY, JSON.stringify(selectedMcpServerIds));
    } catch { /* */ }
  }, [selectedMcpServerIds]);

  // ★ 切换会话时恢复该会话的本体库/数据库/外部 MCP 选择；未绑定的会话清空选择。
  //   用 lastRestoredSessionRef 只在 activeSessionId 真正变化时「恢复/清空」；列表异步加载触发
  //   本 effect 时直接返回（陈旧 UUID 过滤由下方「清洗陈旧选择」两个 effect 负责），
  //   避免列表加载误清空用户刚手动勾选的选择。
  const lastRestoredSessionRef = useRef<string | null>(null);
  useEffect(() => {
    if (!activeSessionId) {
      // 无活动会话：从「有会话」切到「无会话」（如删除最后一个会话）时清空选择，避免残留上一会话的
      // 本体库/虚拟库。初始加载时 ref 也是 null，故不会误清（保留 localStorage 里的粘性选择）。
      if (lastRestoredSessionRef.current !== null) {
        setSelectedOntologyIds([]);
        setSelectedDatasourceIds([]);
        setSelectedMcpServerIds([]);
      }
      lastRestoredSessionRef.current = null;
      return;
    }
    if (lastRestoredSessionRef.current === activeSessionId) return;
    lastRestoredSessionRef.current = activeSessionId;
    const activeSession = sessionsRef.current.find(s => s.id === activeSessionId);
    const ontoIds = activeSession?.ontologyId ? activeSession.ontologyId.split(',').filter(Boolean) : [];
    const dsIds = activeSession?.datasourceIds ? activeSession.datasourceIds.split(',').filter(Boolean) : [];
    const mcpIds = activeSession?.mcpServerIds ? activeSession.mcpServerIds.split(',').filter(Boolean) : [];
    // 列表已加载时顺带过滤陈旧 UUID；未加载则保留原值，交给下方清洗 effect 兜底
    setSelectedOntologyIds(ontologies.length > 0 ? ontoIds.filter(id => ontologies.some(o => o.id === id)) : ontoIds);
    setSelectedDatasourceIds(datasources.length > 0 ? dsIds.filter(id => datasources.some(d => d.id === id)) : dsIds);
    setSelectedMcpServerIds(availableMcpServers.length > 0 ? mcpIds.filter(id => availableMcpServers.some(m => m.id === id)) : mcpIds);
  }, [activeSessionId, ontologies, datasources, availableMcpServers]);

  // ★ 组件卸载时持久化到 localStorage（不 abort — StreamManager 管理流生命周期）
  useEffect(() => {
    return () => {
      flushAndPersist();
    };
  }, []);

  // ★ StreamManager → React state 桥接：流式期间实时刷新 UI（内容/思维链/执行轨迹）。
  // 抽成 useCallback 以便 executeQuery 等在 createStream 后手动订阅，
  // 修复 createStream 重建流时清空 listener 导致实时 UI 不再更新的问题。
  const handleStreamState = useCallback((streamState: any) => {
    if (!streamState.content && !streamState.thinkingContent && streamState.status === 'thinking') return; // 尚无内容，跳过
    setSessions(prev => prev.map(s => {
      if (s.id !== streamState.sessionId) return s;
      const msgs = [...s.messages];
      // 找到最后一条 assistant 消息（不依赖 ID）
      const lastAsstIdx = msgs.map(m => m.role).lastIndexOf('assistant');
      if (lastAsstIdx < 0) return s;
      const cur = msgs[lastAsstIdx];
      // ★ 防止重复更新：initial loader 可能已从 loadStreamBuffer 恢复了内容，
      // subscribeStream 只应在流中有"更多"数据时才覆盖（避免同内容 re-render 造成闪烁）
      const curContentLen = (cur.content || '').length;
      const streamContentLen = (streamState.content || '').length;
      const curTraceCount = (cur.traceEvents || ([] as any[])).length;
      const streamTraceCount = streamState.traceEvents.length;
      const curThinkingLen = (cur.thinkingContent || '').length;
      const streamThinkingLen = (streamState.thinkingContent || '').length;

      // ★ 检测 cur.content 是否为初始加载器设置的占位文本（流仍在运行，内容应恢复为空）
      const isPlaceholder = cur.content === '> 页面刷新，任务已中断'
        && (streamState.status === 'thinking' || streamState.status === 'streaming');

      // ★ 当 trace 事件数量相同但状态变化时（_end 合并到 _start），也需要更新
      const curTraceEvents = (cur.traceEvents || []) as any[];
      const traceStatusChanged = streamTraceCount === curTraceCount &&
        streamTraceCount > 0 &&
        streamState.traceEvents.some((e: any, i: number) => e.status !== curTraceEvents[i]?.status);

      // 只有流中数据确实更新了才写入，否则保留已恢复的内容
      const genFilesChanged = (streamState.generatedFiles?.length || 0) !== (cur.generatedFiles?.length || 0);
      const needsUpdate = isPlaceholder ||
        streamContentLen > curContentLen ||
        streamTraceCount > curTraceCount ||
        traceStatusChanged ||
        streamThinkingLen > curThinkingLen ||
        genFilesChanged ||
        streamState.status !== (cur.status || (curContentLen > 0 && !isPlaceholder ? 'done' : 'thinking'));

      if (!needsUpdate) return s; // 无新数据，跳过避免重复渲染

      msgs[lastAsstIdx] = {
        ...cur,
        content: isPlaceholder ? (streamState.content || '') : (streamContentLen > curContentLen ? streamState.content : cur.content),
        thinkingContent: streamThinkingLen > curThinkingLen ? streamState.thinkingContent : cur.thinkingContent,
        // ★ 状态变化（_end 合并）时也要同步最新 traceEvents，否则会一直卡在 running
        traceEvents: (streamTraceCount > curTraceCount || traceStatusChanged) ? [...streamState.traceEvents] : (cur.traceEvents as any),
        status: streamState.status as any,
        generatedFiles: streamState.generatedFiles || (cur as any).generatedFiles,
      };
      return { ...s, messages: msgs };
    }));
    // 同步 taskStatus
    if (streamState.status === 'thinking') setTaskStatus('thinking');
    else if (streamState.status === 'streaming') setTaskStatus('streaming');
    else if (streamState.status === 'done' || streamState.status === 'error' || streamState.status === 'cancelled') {
      setTaskStatus('idle');
    }
  }, []);

  // ★ 订阅 StreamManager → React state 桥接（SPA 切换后 remount 时立即恢复流状态）
  useEffect(() => {
    if (!activeSessionId) return;
    return subscribeStream(activeSessionId, handleStreamState);
  }, [activeSessionId, handleStreamState]);

  // ★ 排队机制
  const {
    queue, isProcessing,
    submit, removeFromQueue, completeCurrent, cancelCurrent, getSignal,
  } = useChatQueue({ maxQueueSize: 10 });

  // 从后端加载会话历史
  const [backendLoaded, setBackendLoaded] = useState(false);
  useEffect(() => {
    listSessions('hermes')
      .then(async (backendSessions) => {
        // 后端为准：会话列表只以后端数据渲染，不再把 localStorage 里遗留的会话反向补写/重建。
        // 否则在命令行/终端删除会话后，浏览器本地残留会在刷新时重新创建会话（数据复活）。
        const latestSessions = sessionsRef.current;
        const mapped: ChatSession[] = backendSessions.map((dto) => {
          const config = parseConfig(dto.configJson);
          const local = latestSessions.find((ls) => ls.id === dto.id);
          const hasLocalMessages = !!local && ((local as any)._messagesLoaded || local.messages.length > 0);
          return {
            id: dto.id,
            title: (dto.title && dto.title !== '新对话') ? dto.title : '新对话',
            // 仅对后端仍存在的会话保留本地消息内容（只读富化，不做任何重建）
            messages: hasLocalMessages ? local!.messages : [],
            hermesSessionId: config?.hermesSessionId,
            ontologyId: local?.ontologyId ?? config?.ontologyId,
            datasourceIds: local?.datasourceIds ?? config?.datasourceIds,
            mcpServerIds: local?.mcpServerIds ?? config?.mcpServerIds,
            createdAt: dto.createdAt,
            _messagesLoaded: hasLocalMessages,
          };
        });
        setSessions(mapped);
        // 用后端权威列表覆盖 localStorage，清掉已删除的会话，避免下次刷新再次闪现
        persistSessionsToStorage(mapped);
        // ★ 总是从后端加载活跃会话消息，由 loadSessionMessages 内部比较谁更完整
        // 页面切换后后端可能已生成完整响应，localStorage 只有中断前的部分内容
        const targetId = (activeSessionId && mapped.some((s) => s.id === activeSessionId))
          ? activeSessionId
          : (mapped.length > 0 ? mapped[0].id : null);
        if (targetId) {
          if (!activeSessionId) setActiveSessionId(targetId);
          loadSessionMessages(targetId);
        } else {
          setActiveSessionId(null);
        }
      })
      .catch(() => {})
      .finally(() => setBackendLoaded(true));
  }, []);

  /** 阶段2.5：F5 刷新/切回后，若最后一条 assistant 回复不完整（空/占位/仍在流式），
   *  回退到 agent 侧会话历史 GET /hermes/sessions/{hermesSessionId} 恢复完整回复。
   *  后端「断线续跑」会把跑完的回复写入 agent 会话，前端这里兜底回读。 */
  const recoverIncompleteReplyFromHermes = useCallback(async (sessionId: string) => {
    // 最多重试 5 次、每次间隔 2s，桥接「刷新回来时后端断线续跑任务尚未完成」的窗口
    for (let attempt = 0; attempt < 5; attempt++) {
      if (attempt > 0) await new Promise(r => setTimeout(r, 2000));
      try {
        const sess = sessionsRef.current.find(s => s.id === sessionId);
        if (!sess?.hermesSessionId) return;
        const lastAsstIdx = sess.messages.map(m => m.role).lastIndexOf('assistant');
        if (lastAsstIdx < 0) return;
        const lastAsst = sess.messages[lastAsstIdx];
        const curContent = lastAsst.content || '';
        const incomplete = !curContent
          || curContent.includes('任务已中断')
          || lastAsst.status === 'thinking'
          || lastAsst.status === 'streaming';
        if (!incomplete) return; // 已经完整，无需回退

        const res = await fetch(`${AGENT_API_BASE}/hermes/sessions/${encodeURIComponent(sess.hermesSessionId)}`, { headers: hermesHeaders() });
        if (!res.ok) return;
        const data = await res.json();
        const agentMsgs: any[] = data?.messages || [];
        const lastMsg = agentMsgs[agentMsgs.length - 1];
        // 只有「最后一条是 assistant」才说明当前回合已跑完（后端断线续跑已落库）；
        // 若最后一条还是 user，说明本轮回复尚未生成，等待重试，避免误拿上一轮的回复。
        if (!lastMsg || lastMsg.role !== 'assistant') continue;
        const recoveredContent = lastMsg.content;
        if (!recoveredContent) continue;

        const merged = sess.messages.map((m, i) => i === lastAsstIdx
          ? { ...m, content: recoveredContent, status: 'done' as const }
          : m);
        // UI 恢复（用 prev 做函数式更新，避免覆盖 loadSessionMessages 的合并结果）
        setSessions(prev => prev.map(s => {
          if (s.id !== sessionId) return s;
          const msgs = [...s.messages];
          const idx = msgs.map(m => m.role).lastIndexOf('assistant');
          if (idx < 0) return s;
          msgs[idx] = { ...msgs[idx], content: recoveredContent, status: 'done' as const };
          return { ...s, messages: msgs };
        }));
        // 落盘：服务端 DB + 主 localStorage，避免下次再触发回退
        appendMessages(sessionId, merged.map(m => ({
          role: m.role,
          content: m.content,
          metadata: { timestamp: m.timestamp, thinkingContent: m.thinkingContent, status: m.status, traceEvents: m.traceEvents, generatedFiles: m.generatedFiles, clientId: m.clientId || m.id },
        }))).catch(() => {});
        persistSessionsToStorage(sessionsRef.current.map(s => s.id === sessionId ? { ...s, messages: merged } : s));
        return;
      } catch { /* 单次回退失败，继续重试 */ }
    }
  }, []);

  /** 阶段2：点击/选中某条会话时按需加载消息 */
  const loadSessionMessages = useCallback(async (sessionId: string) => {
    try {
      const msgs = await getMessages(sessionId, MSG_LOAD_LIMIT);
      const messages: ChatMessage[] = msgs.map((m) => {
        let metadata: any = {};
        try { if (m.metadataJson) metadata = JSON.parse(m.metadataJson); } catch {}
        return {
          id: m.id,
          clientId: metadata.clientId || m.id,
          role: m.role as 'user' | 'assistant' | 'system',
          content: m.content,
          timestamp: m.createdAt,
          thinkingContent: metadata.thinkingContent,
          status: metadata.status || 'done',
          traceEvents: metadata.traceEvents || [],
          generatedFiles: metadata.generatedFiles || [],
        };
      });
      // 标题回填：若标题为空，用第一条用户消息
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
          // 找到最后一条 assistant 消息（不依赖 ID，因为后端返回的是数据库 UUID）
          const lastAsstIdx = useMessages.map(m => m.role).lastIndexOf('assistant');
          if (lastAsstIdx >= 0) {
            const merged = [...useMessages];
            merged[lastAsstIdx] = {
              ...merged[lastAsstIdx],
              content: buf.content || merged[lastAsstIdx].content,
              thinkingContent: buf.thinkingContent || (merged[lastAsstIdx] as any).thinkingContent,
              traceEvents: buf.traceEvents || (merged[lastAsstIdx] as any).traceEvents,
              status: (buf.status || merged[lastAsstIdx].status) as any,
              generatedFiles: buf.generatedFiles || (merged[lastAsstIdx] as any).generatedFiles,
            };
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
    // ★ F5 刷新/切回后回退恢复完整回复（fire-and-forget，内部自带重试）
    void recoverIncompleteReplyFromHermes(sessionId);
  }, [recoverIncompleteReplyFromHermes]);

  useEffect(() => {
    // 流式输出时不频繁滚动，使用定时器节流
    const timer = setTimeout(() => {
      messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
    }, 300);
    return () => clearTimeout(timer);
  }, [activeSession?.messages?.length, activeSession?.messages?.[activeSession?.messages?.length - 1]?.status]);

  useEffect(() => {
    // ★ 若有缓存（已成功获取过状态），后台静默刷新，不先置为 null
    // 避免每次进入页面都闪现"服务不可用"
    let cancelled = false;
    fetch(`${AGENT_API_BASE}/hermes/status`, { headers: hermesHeaders() })
      .then(r => r.json())
      .then(data => {
        if (cancelled) return;
        hermesStatusCache = data;
        setHermesStatus(data);
      })
      .catch(() => {
        if (cancelled) return;
        // 仅当从未成功获取过状态时才显示错误
        const fallback: any = { available: false, error: '服务连接失败' };
        if (!hermesStatusCache) {
          hermesStatusCache = fallback;
          setHermesStatus(fallback);
        }
        // 若已有缓存，保持缓存状态不变（后台刷新失败不影响 UI）
      });
    return () => { cancelled = true; };
  }, []);

  // 获取 Hermes 技能列表
  const refreshHermesSkills = async () => {
    setSkillsLoading(true);
    // 快照请求发起时的身份：请求期间切换账号时丢弃旧响应，避免把他人技能写进当前列表
    const requestedUsername = getUsername() || '';
    try {
      const controller = new AbortController();
      const timeoutId = setTimeout(() => controller.abort(), 30000);
      const response = await fetch(`${AGENT_API_BASE}/hermes/skills`, {
        signal: controller.signal,
        headers: hermesHeaders(),
      });
      clearTimeout(timeoutId);
      if (response.ok) {
        const data = await response.json();
        if ((getUsername() || '') !== requestedUsername) return; // 身份已切换，丢弃过期响应
        const skills: Skill[] = data.map((s: any) => ({
          id: `hermes_${s.name}`,
          name: s.name,
          description: s.description || `${s.category || '其他'} 技能`,
          tag: s.category || '其他',
          prompt: `使用 Hermes ${s.name} 技能执行任务`,
          isMarket: false,
          source: s.source || 'builtin',
          updatedAt: s.updated_at || undefined,
        }));
        setHermesSkills(skills);
      } else {
        const errorText = await response.text().catch(() => '未知错误');
        message.error(`获取技能市场列表失败: ${response.status} ${errorText}`);
      }
    } catch (error: any) {
      if (error?.name === 'AbortError') {
        message.error('获取技能市场列表超时，请稍后重试');
      } else {
        console.error('获取技能市场列表失败:', error);
        message.error('获取技能市场列表失败，请检查服务连接');
      }
    } finally {
      setSkillsLoading(false);
    }
  };

  useEffect(() => {
    // 身份变化时先清空，避免请求返回前短暂看到上一位用户的上传技能
    setHermesSkills([]);
    refreshHermesSkills();
  }, [currentUsername]);

  // 切换用户时读取该用户自己的「显示系统默认技能」配置
  useEffect(() => {
    try {
      const raw = localStorage.getItem(skillVisibilityKey(currentUsername));
      setShowSystemDefaultSkills(raw === null ? true : raw !== '0');
    } catch {
      setShowSystemDefaultSkills(true);
    }
  }, [currentUsername]);

  // 获取本体知识库列表（实例 + 命名图有数据；不再依赖 loaded 任务）
  useEffect(() => {
    const fetchOntologies = async () => {
      try {
        const options = await listOntologyKbs();
        const list: OntologyInfo[] = options.map((o) => ({
          id: o.instanceId || o.value,
          name: o.label,
          ontologyId: o.ontologyId,
          instanceId: o.instanceId,
          tenantId: o.tenantId,
          jenaModelName: o.ontologyId,
        }));
        console.log(`获取本体知识库列表: ${list.length} 个`);
        setOntologies(list);
      } catch (error) {
        console.error('获取知识库列表失败:', error);
      }
    };
    fetchOntologies();
  }, []);

  // 获取虚拟库下拉选项：注册数据库（数据源）+ 启用中的外部 MCP 服务
  useEffect(() => {
    const fetchVirtualLib = async () => {
      try {
        const dsRes: any = await getDataSourceList({ page: 0, size: 1000 });
        const dsList = Array.isArray(dsRes) ? dsRes : (dsRes?.content || []);
        setDatasources(dsList.map((d: any) => ({ id: d.id, name: d.name || d.id, type: d.type })));
      } catch (error) {
        console.error('获取数据库列表失败:', error);
      }
      try {
        const mcpList = await getAvailableMcpServers();
        setAvailableMcpServers((mcpList || []).map(s => ({ id: s.id, name: s.name, type: s.type, schemaLoad: s.schemaLoad })));
      } catch (error) {
        console.error('获取外部 MCP 列表失败:', error);
      }
    };
    fetchVirtualLib();
  }, []);

  // ★ 清洗陈旧的本体库选择：重新部署后实例 UUID 可能变化，localStorage/会话里残留的旧 UUID
  //   在 options 里查不到，导致 antd 回退显示原始 UUID（而非名称）。列表加载后按当前值过滤掉。
  useEffect(() => {
    if (ontologies.length === 0) return;
    setSelectedOntologyIds(prev => {
      const valid = prev.filter(id => ontologies.some(o => o.id === id));
      return valid.length === prev.length ? prev : valid;
    });
    setScheduleOntologyIds(prev => {
      const valid = prev.filter(id => ontologies.some(o => o.id === id));
      return valid.length === prev.length ? prev : valid;
    });
  }, [ontologies]);

  // ★ 清洗陈旧的虚拟库选择：数据源/MCP 服务删除后 UUID 失效，按当前选项过滤掉
  useEffect(() => {
    if (datasources.length > 0) {
      setSelectedDatasourceIds(prev => {
        const valid = prev.filter(id => datasources.some(d => d.id === id));
        return valid.length === prev.length ? prev : valid;
      });
    }
    if (availableMcpServers.length > 0) {
      setSelectedMcpServerIds(prev => {
        const valid = prev.filter(id => availableMcpServers.some(m => m.id === id));
        return valid.length === prev.length ? prev : valid;
      });
    }
  }, [datasources, availableMcpServers]);

  // 获取可用的模型列表
  useEffect(() => {
    const loadActiveProviders = async () => {
      try {
        const allProviders = await getProviderList();
        // 仅保留「已启用且已配置 API Key」的 provider，避免未配置（如占位/空 Key）的供应商被选中
        const active = (allProviders || []).filter(
          p => p.status?.toUpperCase() === 'ACTIVE' && p.hasApiKey
        );
        setActiveProviders(active);
        // 默认选中第一个有「非 embedding」模型的 provider 的第一个对话模型（跳过 embedding 模型，避免被误当对话模型）
        if (active.length > 0 && !selectedModelKey) {
          for (const p of active) {
            const chatModel = (p.models || []).find(m => !isEmbeddingModel(m));
            if (chatModel) {
              setSelectedModelKey(`${p.id}::${chatModel.modelId}`);
              break;
            }
          }
        }
      } catch (error) {
        console.error('获取模型列表失败:', error);
      }
    };
    loadActiveProviders();
  }, []);

  useEffect(() => {
    try { localStorage.setItem(SCHEDULE_STORAGE_KEY, JSON.stringify(scheduleTasks)); } catch { /* */ }
  }, [scheduleTasks]);

  // 从后端同步定时任务（日程），解决 localStorage 在重建部署后丢失的问题

  // DTO 转本地 ScheduleTask 格式
  const dtoToScheduleTask = (dto: AgentScheduleTaskDto): ScheduleTask => ({
    id: dto.id,
    name: dto.name,
    executionCount: dto.executionCount,
    frequency: dto.frequency || 'daily',
    hourInterval: dto.hourInterval,
    weeklyDay: dto.weeklyDay,
    monthlyDay: dto.monthlyDay,
    executionTime: dto.executionTime,
    command: dto.command,
    model: dto.model,
    ontologyNames: dto.ontologyNames,
    webhookUrl: dto.webhookUrl,
    lastResult: dto.lastResult,
    status: dto.status,
    nextRun: dto.nextRun || '',
    lastRun: dto.lastRun,
    runCount: dto.runCount,
    createdAt: dto.createdAt,
  });

  // 说明：日程的执行状态（status/runCount/lastRun/nextRun/lastResult）完全由服务端调度器/执行器负责，
  // 前端不再回写这些字段，避免轮询刷新与手动「立即执行」的回写竞态覆盖服务端刚计算的 nextRun。

  useEffect(() => {
    try { localStorage.setItem(EXECUTION_LOG_KEY, JSON.stringify(executionLogs)); } catch { /* */ }
  }, [executionLogs]);

  useEffect(() => {
    // 身份切换的同一轮渲染里不要用旧列表覆盖新用户的本地缓存
    if (prevUsernameRef.current !== null && prevUsernameRef.current !== currentUsername) return;
    try {
      localStorage.setItem(MY_SKILLS_OWNER_KEY, currentUsername);
      localStorage.setItem(MY_SKILLS_KEY, JSON.stringify(mySkills));
    } catch { /* */ }
  }, [mySkills, currentUsername]);

  // 从后端同步用户技能（我的技能），后端为准，解决 localStorage 在重建部署后丢失的问题
  const [backendSkillsLoaded, setBackendSkillsLoaded] = useState(false);
  useEffect(() => {
    // 同一页面内切换用户：先清空上一位用户的「我的技能」，等待后端按新身份回填
    if (prevUsernameRef.current !== null && prevUsernameRef.current !== currentUsername) {
      setMySkills([]);
    }
    prevUsernameRef.current = currentUsername;
    setBackendSkillsLoaded(false);
    const requestedUsername = currentUsername;
    listUserSkills()
      .then((backendSkills) => {
        // 请求期间切换账号时丢弃过期响应，避免把上一位用户的「我的技能」写到当前用户
        if ((getUsername() || '') !== requestedUsername) return;
        // 后端为准：「我的技能」以后端数据渲染，不再把 localStorage 遗留技能反向补写回后端。
        // 否则在命令行/接口删除技能后，浏览器本地残留会在刷新时重新加回后端（解除失败）。
        const backendAsLocal: Skill[] = backendSkills.map((dto) => ({
          id: `hermes_${dto.skillName}`,
          name: dto.skillName,
          description: dto.description || '',
          tag: dto.tag || '其他',
          prompt: dto.prompt || '',
          isMarket: false,
        }));
        setMySkills(backendAsLocal);
      })
      .catch(() => {})
      .finally(() => setBackendSkillsLoaded(true));
  }, [currentUsername]);

  useEffect(() => {
    listScheduleTasks()
      .then((backendTasks) => {
        // 后端为准：日程以后端数据渲染，不再把 localStorage 遗留日程反向补写回后端
        setScheduleTasks(backendTasks.map(dtoToScheduleTask));
      })
      .catch(() => {});
  }, []);

  // 定时任务由服务端调度执行（浏览器关闭后仍运行），前端仅定时轮询后端刷新执行状态
  useEffect(() => {
    const pollSchedules = () => {
      listScheduleTasks()
        .then((backendTasks) => {
          // 以后端为准：后端执行器会正确反映 running → active 的过渡，并已带「卡在 running 自动恢复」，
          // 前端不再保留本地 running 状态，避免手动「立即执行」后状态永久停在「运行中」。
          setScheduleTasks(backendTasks.map(dtoToScheduleTask));
        })
        .catch(() => {});
    };
    const interval = setInterval(pollSchedules, 30000);
    return () => clearInterval(interval);
  }, []);

  // 日程管理函数
  const handleOpenSchedule = () => {
    setRightPanelMode('schedule');
  };

  const handleOpenApi = () => {
    setRightPanelMode('api');
  };

  const handleOpenProfile = async () => {
    setProfileModalOpen(true);
    setProfileLoading(true);
    try {
      const res = await fetch(`${AGENT_API_BASE}/hermes/profile`, { headers: hermesHeaders() });
      const data = await res.json();
      if (!res.ok) throw new Error(data?.detail || '加载画像失败');
      setProfileData(data);
    } catch (e: any) {
      message.error(e?.message || '加载画像失败');
    } finally {
      setProfileLoading(false);
    }
  };

  const handleDeleteProfilePreference = async (subject: string) => {
    try {
      const res = await fetch(`${AGENT_API_BASE}/hermes/profile/preferences/${encodeURIComponent(subject)}`, { method: 'DELETE', headers: hermesHeaders() });
      const data = await res.json();
      if (!res.ok) throw new Error(data?.detail || '删除失败');
      message.success('已删除该条画像');
      setProfileData((prev: any) => prev ? { ...prev, preferences: (prev.preferences || []).filter((p: any) => p.subject !== subject) } : prev);
    } catch (e: any) {
      message.error(e?.message || '删除失败');
    }
  };

  const handleClearProfile = async () => {
    try {
      const res = await fetch(`${AGENT_API_BASE}/hermes/profile`, { method: 'DELETE', headers: hermesHeaders() });
      const data = await res.json();
      if (!res.ok) throw new Error(data?.detail || '清空失败');
      message.success('画像已清空');
      setProfileData((prev: any) => prev ? { ...prev, preferences: [], top_ontologies: {} } : prev);
    } catch (e: any) {
      message.error(e?.message || '清空失败');
    }
  };

  const handleOpenEditPref = (r: any) => {
    setEditPref(r);
    setEditPrefValue(r?.value ?? '');
  };

  const handleSaveProfilePreference = async () => {
    if (!editPref) return;
    const v = (editPrefValue ?? '').trim();
    if (!v) {
      message.warning('画像内容不能为空');
      return;
    }
    try {
      const res = await fetch(`${AGENT_API_BASE}/hermes/profile/preferences/${encodeURIComponent(editPref.subject)}`, {
        method: 'PUT',
        headers: hermesHeaders({ 'Content-Type': 'application/json' }),
        body: JSON.stringify({ type: editPref.type, value: v }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(data?.detail || '保存失败');
      message.success('画像已更新');
      setEditPref(null);
      setProfileData((prev: any) => prev ? {
        ...prev,
        preferences: (prev.preferences || []).map((p: any) =>
          p.type === editPref.type && p.subject === editPref.subject ? { ...p, value: v, conflicts: undefined, conflict: undefined } : p),
      } : prev);
    } catch (e: any) {
      message.error(e?.message || '保存失败');
    }
  };

  const handleBackToChat = () => {
    setRightPanelMode('chat');
  };

  const handleCreateSchedule = () => {
    setEditingTask(null);
    scheduleForm.resetFields();
    scheduleForm.setFieldsValue({
      executionCount: 'multiple',
      frequency: 'daily',
      executionTime: dayjs('09:00', 'HH:mm'),
      model: selectedModelKey || undefined,
    });
    setScheduleOntologyIds([]);
    setScheduleModalOpen(true);
  };

  const handleEditSchedule = (task: ScheduleTask) => {
    setEditingTask(task);
    scheduleForm.setFieldsValue({
      name: task.name,
      executionCount: task.executionCount,
      frequency: task.frequency,
      hourInterval: task.hourInterval,
      weeklyDay: task.weeklyDay,
      monthlyDay: task.monthlyDay,
      executionTime: dayjs(task.executionTime, 'HH:mm'),
      command: task.command,
      model: task.model,
    });
    const rawOntologyIds = task.ontologyNames
      ? task.ontologyNames.split(',').map(s => s.trim()).filter(Boolean)
      : [];
    // 过滤陈旧 UUID：ontologies 未加载时保留原值（由列表加载后的清洗 effect 兜底），避免误清空
    setScheduleOntologyIds(
      ontologies.length > 0 ? rawOntologyIds.filter(id => ontologies.some(o => o.id === id)) : rawOntologyIds
    );
    setScheduleModalOpen(true);
  };

  const generateRuleDescription = (task: ScheduleTask): string => {
    switch (task.frequency) {
      case 'hourly':
        return `每隔 ${task.hourInterval || 1} 小时执行一次`;
      case 'daily':
        return '每天执行一次';
      case 'weekly':
        const dayName = WEEKDAY_OPTIONS.find(d => d.value === task.weeklyDay)?.label || '周一';
        return `每${dayName}执行一次`;
      case 'monthly':
        return `每月 ${task.monthlyDay || 1} 号执行一次`;
      default:
        return '未知规则';
    }
  };

  // 后端按 naive 北京时间存储 LocalDateTime；这里必须产出本地时间字符串（不带 Z/时区），
  // 否则 toISOString() 会把北京时间转成 UTC，服务端调度会提前 8 小时触发。
  const toLocalNaive = (d: Date): string => {
    const p = (n: number) => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}T${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
  };

  const calculateNextRun = (task: Partial<ScheduleTask>): string => {
    const now = new Date();
    const time = task.executionTime || '09:00';
    const [hours, minutes] = time.split(':').map(Number);

    const next = new Date();
    next.setHours(hours, minutes, 0, 0);

    switch (task.frequency) {
      case 'hourly':
        const interval = task.hourInterval || 1;
        next.setTime(now.getTime() + interval * 60 * 60 * 1000);
        break;
      case 'daily':
        if (next <= now) next.setDate(next.getDate() + 1);
        break;
      case 'weekly':
        const targetDay = task.weeklyDay ?? 1;
        const currentDay = now.getDay();
        const daysUntil = (targetDay - currentDay + 7) % 7 || 7;
        next.setDate(now.getDate() + daysUntil);
        break;
      case 'monthly':
        const targetDate = task.monthlyDay || 1;
        next.setDate(targetDate);
        if (next <= now) next.setMonth(next.getMonth() + 1);
        break;
    }

    return toLocalNaive(next);
  };

  const handleSaveSchedule = async () => {
    try {
      const values = await scheduleForm.validateFields();
      const executionTime = values.executionTime?.format('HH:mm') || '09:00';

      const taskData: Partial<ScheduleTask> = {
        name: values.name,
        executionCount: values.executionCount,
        frequency: values.frequency,
        hourInterval: values.frequency === 'hourly' ? values.hourInterval : undefined,
        weeklyDay: values.frequency === 'weekly' ? values.weeklyDay : undefined,
        monthlyDay: values.frequency === 'monthly' ? values.monthlyDay : undefined,
        executionTime,
        command: values.command,
        model: values.model ?? selectedModelKey,
        ontologyNames: scheduleOntologyIds.length > 0 ? scheduleOntologyIds.join(',') : '',
        webhookUrl: values.webhookUrl,
      };

      setScheduleSaving(true);
      try {
        if (editingTask) {
          // 暂停任务不重算/重写下次运行时间，避免「已暂停」任务编辑后再次冒出未来 nextRun
          const isPaused = editingTask.status === 'paused';
          const updated = await apiUpdateScheduleTask(editingTask.id, {
            ...taskData,
            ...(isPaused ? {} : { nextRun: calculateNextRun({ ...editingTask, ...taskData }) }),
          });
          setScheduleTasks(prev => prev.map(t => t.id === editingTask.id ? dtoToScheduleTask(updated) : t));
          message.success('日程已更新');
        } else {
          const nextRun = calculateNextRun(taskData);
          const created = await apiCreateScheduleTask({
            ...taskData,
            executionCount: values.executionCount,
            frequency: values.frequency,
            executionTime,
            status: 'active',
            nextRun,
          } as any);
          setScheduleTasks(prev => [dtoToScheduleTask(created), ...prev]);
          message.success('日程已创建');
        }
        setScheduleModalOpen(false);
      } catch (e) {
        // 后端错误（含同名冲突 409）已由拦截器统一 toast；这里不再吞错、不伪造本地任务，
        // 保持弹窗打开让用户修改后重试，从根上避免连点/重复提交产生同名任务。
      } finally {
        setScheduleSaving(false);
      }
    } catch (error) {
      // 表单校验失败：antd 已在字段下方提示，无需额外处理
    }
  };

  const handleExecuteNow = async (task: ScheduleTask) => {
    // 立即执行改走服务端调度器（POST /agent-schedules/{id}/run）：
    // 服务端执行器用任务已配置的 model 非流式调用 agent，并把「执行指令 + 执行结果」
    // 落库到该任务的专有输出会话（chat_type=hermes_schedule），展示在「输出」窗口，
    // 而不是主聊天区。执行是异步的，打开输出窗口后靠 30s 轮询带出最新结果。
    if (!task.model) {
      message.warning('该任务未配置执行模型，请编辑任务并重新保存');
      return;
    }
    try {
      await runScheduleTask(task.id);
    } catch {
      return; // 错误已由拦截器统一提示
    }
    message.success('已触发执行，结果将在任务输出窗口中展示');
    setScheduleTasks(prev => prev.map(t => t.id === task.id ? { ...t, status: 'running' } : t));
    handleOpenScheduleOutput(task);
  };

  const handleDeleteTask = async (taskId: string) => {
    // 先请求后端删除，成功后再从列表移除，失败保持列表不变并让拦截器提示，
    // 避免「后端删除失败但前端已乐观移除 + 静默吞错」造成假删除、任务实际还在跑。
    try {
      await apiDeleteScheduleTask(taskId);
    } catch {
      return; // 错误已由拦截器统一提示
    }
    setScheduleTasks(prev => prev.filter(t => t.id !== taskId));
    message.success('任务已删除');
  };

  const handleBatchDeleteSchedules = async () => {
    if (selectedScheduleIds.length === 0) return;
    const ids = selectedScheduleIds.map(String);
    try {
      await batchDeleteScheduleTasks(ids);
      message.success(`已删除 ${ids.length} 条任务`);
      setSelectedScheduleIds([]);
      setScheduleTasks(prev => prev.filter(t => !ids.includes(t.id)));
    } catch { /* 拦截器已提示 */ }
  };

  // 停止/启动日程：active → paused（停止），paused → active（启动，后端按当前时间重算下次执行）
  const handleToggleSchedule = async (task: ScheduleTask) => {
    try {
      const updated = task.status === 'active'
        ? await pauseScheduleTask(task.id)
        : await resumeScheduleTask(task.id);
      setScheduleTasks(prev => prev.map(t => t.id === task.id ? dtoToScheduleTask(updated) : t));
      message.success(task.status === 'active' ? '日程已停止' : '日程已启动');
    } catch { /* 拦截器已提示 */ }
  };

  // 定时任务专有输出窗口
  const loadScheduleOutput = useCallback(async (taskId: string) => {
    setScheduleOutputLoading(true);
    try {
      setScheduleOutputMessages(await getScheduleMessages(taskId));
    } catch {
      setScheduleOutputMessages([]);
    } finally {
      setScheduleOutputLoading(false);
    }
  }, []);

  const handleOpenScheduleOutput = (task: ScheduleTask) => {
    setScheduleOutputTask(task);
    setScheduleOutputMessages([]);
    setSelectedOutputMessageIds([]);
    loadScheduleOutput(task.id);
  };

  const handleCloseScheduleOutput = () => {
    setScheduleOutputTask(null);
    setScheduleOutputMessages([]);
    setSelectedOutputMessageIds([]);
  };

  // 清空当前任务的输出历史（删除输出会话全部消息，保留会话本身）
  const handleClearScheduleOutput = async () => {
    if (!scheduleOutputTask) return;
    try {
      await clearScheduleMessages(scheduleOutputTask.id);
      setScheduleOutputMessages([]);
      setSelectedOutputMessageIds([]);
      message.success('已清空输出历史');
    } catch { /* 拦截器已提示 */ }
  };

  // 删除输出窗口中的单条执行记录
  const handleDeleteScheduleMessage = async (messageId: string) => {
    if (!scheduleOutputTask) return;
    try {
      await deleteScheduleMessage(scheduleOutputTask.id, messageId);
      setScheduleOutputMessages(prev => prev.filter(m => m.id !== messageId));
      setSelectedOutputMessageIds(prev => prev.filter(id => id !== messageId));
      message.success('已删除该条记录');
    } catch { /* 拦截器已提示 */ }
  };

  // 输出窗口多选：勾选/取消单条执行记录
  const toggleOutputMessageSelection = (messageId: string, checked: boolean) => {
    setSelectedOutputMessageIds(prev =>
      checked ? (prev.includes(messageId) ? prev : [...prev, messageId])
              : prev.filter(id => id !== messageId));
  };

  // 全选 / 全取消当前已加载的输出历史
  const toggleSelectAllOutput = () => {
    const allSelected = scheduleOutputMessages.length > 0
      && scheduleOutputMessages.every(m => selectedOutputMessageIds.includes(m.id));
    setSelectedOutputMessageIds(allSelected ? [] : scheduleOutputMessages.map(m => m.id));
  };

  // 批量删除选中的输出历史记录
  const handleBatchDeleteOutput = async () => {
    if (!scheduleOutputTask || selectedOutputMessageIds.length === 0) return;
    const ids = selectedOutputMessageIds.map(String);
    const count = ids.length;
    try {
      await batchDeleteScheduleMessages(scheduleOutputTask.id, ids);
      setScheduleOutputMessages(prev => prev.filter(m => !selectedOutputMessageIds.includes(m.id)));
      setSelectedOutputMessageIds([]);
      message.success(`已删除 ${count} 条记录`);
    } catch { /* 拦截器已提示 */ }
  };

  // 输出窗口打开期间每 30s 轮询，任务执行后自动刷新
  useEffect(() => {
    if (!scheduleOutputTask) return;
    const taskId = scheduleOutputTask.id;
    const interval = setInterval(() => loadScheduleOutput(taskId), 30000);
    return () => clearInterval(interval);
  }, [scheduleOutputTask, loadScheduleOutput]);

  // 技能管理函数
  const handleOpenSkill = () => {
    setRightPanelMode('skill');
  };

  // 是否展示系统默认技能：纯前端展示过滤，不改后台数据；配置按用户持久化
  const handleToggleSystemDefaultSkills = (checked: boolean) => {
    setShowSystemDefaultSkills(checked);
    try {
      localStorage.setItem(skillVisibilityKey(currentUsername), checked ? '1' : '0');
    } catch { /* */ }
  };

  // 添加技能到我的技能
  const handleAddSkill = (skill: Skill) => {
    if (mySkills.find(s => s.id === skill.id)) {
      message.info('该技能已在您的技能列表中');
      return;
    }
    setMySkills(prev => [...prev, { ...skill, isMarket: false }]);
    // 同步到后端持久化
    apiAddUserSkill({
      skillName: skill.name,
      description: skill.description,
      tag: skill.tag,
      prompt: skill.prompt,
    }).catch(() => {});
    message.success(`已添加技能：${skill.name}`);
  };

  // 使用技能（我的技能板块）
  const handleUseSkill = (skill: Skill) => {
    // 切换到聊天模式
    setRightPanelMode('chat');

    // 确保有活动会话：无会话时新建一个干净会话（不继承上一会话的本体库/虚拟库选择）
    if (!activeSessionId) {
      createSession(skill.name, true);
    }

    // 构建简洁的技能使用消息（仅显示技能名称，智能体通过hermes调用skill执行）
    const skillMessage = `使用【${skill.name}】技能：`;

    // 设置输入框内容
    setInputValue(skillMessage);

    // 聚焦输入框
    setTimeout(() => {
      inputRef.current?.focus();
    }, 100);

    message.success(`已加载技能：${skill.name}`);
  };

  const handleRemoveMySkill = (skillId: string) => {
    const skill = mySkills.find(s => s.id === skillId);
    setMySkills(prev => prev.filter(s => s.id !== skillId));
    if (skill) {
      apiRemoveUserSkill(skill.name).catch(() => {});
    }
    message.success('已从我的技能中移除');
  };

  // 技能市场删除后级联清理「我的技能」：避免「我的技能」残留一条指向已删技能的失效记录
  const cascadeRemoveMySkill = (skillName: string) => {
    const target = mySkills.find(s => s.name === skillName || s.id === `hermes_${skillName}`);
    if (!target) return;
    setMySkills(prev => prev.filter(s => s.id !== target.id));
    apiRemoveUserSkill(target.name).catch(() => {});
  };

  // 删除 Hermes 技能
  const handleDeleteHermesSkill = async (skill: Skill) => {
    const skillName = skill.id.startsWith('hermes_') ? skill.id.slice(7) : skill.name;
    try {
      const response = await fetch(`${AGENT_API_BASE}/hermes/skills/${encodeURIComponent(skillName)}`, {
        method: 'DELETE',
        headers: hermesHeaders(),
      });
      if (response.ok) {
        message.success(`已删除技能：${skill.name}`);
        cascadeRemoveMySkill(skill.name);
        refreshHermesSkills();
      } else {
        const errorData = await response.json().catch(() => null);
        message.error(errorData?.detail || '删除技能失败');
      }
    } catch (error: any) {
      console.error('删除技能失败:', error);
      message.error('删除技能失败，请检查服务连接');
    }
  };

  // 执行上传（由 handleImportSkill 或冲突对话框调用）
  const doUploadSkill = async (formData: FormData) => {
    setImportUploading(true);
    try {
      const response = await fetch(`${AGENT_API_BASE}/hermes/skills/upload`, {
        method: 'POST',
        headers: hermesHeaders(),
        body: formData,
      });

      if (response.ok) {
        const data = await response.json();
        message.success(data.message || '技能安装成功');
        if (data.skills) {
          const skills: Skill[] = data.skills.map((s: any) => ({
            id: `hermes_${s.name}`,
            name: s.name,
            description: s.description || `${s.category || '其他'} 技能`,
            tag: s.category || '其他',
            prompt: `使用 Hermes ${s.name} 技能执行任务`,
            isMarket: false,
            source: s.source || 'builtin',
            updatedAt: s.updated_at || undefined,
          }));
          setHermesSkills(skills);
        } else {
          await refreshHermesSkills();
        }
        // 重置筛选/搜索，否则新技能可能被当前分类或旧搜索词过滤掉，看起来像「上传后搜不到」
        setSkillTab('hermes');
        setSkillFilter('全部');
        setSkillSearchValue('');
        setImportModalOpen(false);
        setImportSkillName('');
        setImportFileList([]);
      } else {
        const errorData = await response.json().catch(() => ({}));
        message.error(errorData.detail || '技能上传失败');
      }
    } catch (error) {
      message.error('技能上传失败，请检查网络连接');
      console.error('上传技能失败:', error);
    } finally {
      setImportUploading(false);
    }
  };

  // 导入本地技能
  const handleImportSkill = async () => {
    if (!importSkillName.trim()) {
      message.warning('请输入技能名称');
      return;
    }
    if (importFileList.length === 0) {
      message.warning('请选择要上传的文件');
      return;
    }

    // 构建 FormData
    const formData = new FormData();
    formData.append('skill_name', importSkillName.trim());
    const uploadFile = importFileList[0];
    formData.append('file', uploadFile.originFileObj || uploadFile);

    // 检查是否存在同名技能冲突：以后端为准（仅判定「当前用户自己」技能目录下的精确同名，
    // 共享/内置技能同名不算冲突，避免首次上传因共享技能同名被误判为冲突）。
    try {
      const checkRes = await fetch(
        `${AGENT_API_BASE}/hermes/skills/check-conflict?skill_name=${encodeURIComponent(importSkillName.trim())}`,
        { headers: hermesHeaders() },
      );
      if (checkRes.ok) {
        const data = await checkRes.json();
        if (data.conflict) {
          // 同名冲突：弹出对话框让用户选择
          setConflictSkillName(importSkillName.trim());
          setConflictFormData(formData);
          setConflictModalOpen(true);
          return;
        }
      } else {
        console.warn('检查技能冲突失败，按无冲突处理:', checkRes.status);
      }
    } catch (error) {
      console.warn('检查技能冲突失败，按无冲突处理:', error);
    }

    // 无冲突，直接上传（默认 overwrite）
    await doUploadSkill(formData);
  };

  // 获取指定标签下的技能数量
  const getSkillCountByTag = (tag: string, skills: Skill[]): number => {
    if (tag === '全部') return skills.length;
    if (tag === USER_UPLOADED_TAG) return skills.filter(isUserUploadedSkill).length;
    // 自己上传的技能统一归到「我上传的」，不再计入「其他」
    if (tag === '其他') return skills.filter(s => !isUserUploadedSkill(s) && !SKILL_TAGS.slice(1, -1).includes(s.tag)).length;
    return skills.filter(s => s.tag === tag).length;
  };

  // 过滤技能
  const getFilteredSkills = (skills: Skill[]) => {
    const query = skillSearchValue.trim().toLowerCase();
    // 版本号里的点/下划线/横线常混用（如上传名 v1.0.0 → 目录名 v1_0_0），归一化后再匹配
    const normalize = (s: string) => s.toLowerCase().replace(/[\s._-]+/g, '');
    const normalizedQuery = normalize(query);
    return skills.filter(skill => {
      const matchesSearch = !query
        || skill.name.toLowerCase().includes(query)
        || skill.description.toLowerCase().includes(query)
        || (!!normalizedQuery && normalize(skill.name).includes(normalizedQuery));
      const matchesTag = skillFilter === '全部'
        || (skillFilter === USER_UPLOADED_TAG && isUserUploadedSkill(skill))
        || skill.tag === skillFilter
        || (skillFilter === '其他' && !isUserUploadedSkill(skill) && !SKILL_TAGS.slice(1, -1).includes(skill.tag));
      return matchesSearch && matchesTag;
    });
  };

  // 从消息中解析技能
  const parseSkillsFromMessage = (msg: string): { cleanedMessage: string; skills: string[] } => {
    const pattern = /使用【([^】]+)】技能[：:]/;
    const match = msg.match(pattern);
    if (match) {
      const skillsStr = match[1];
      const skills = skillsStr.split(',').map(s => s.trim()).filter(s => s);
      const cleanedMessage = msg.replace(pattern, '').trim();
      return { cleanedMessage, skills };
    }
    return { cleanedMessage: msg, skills: [] };
  };

  // 文件上传处理
  const handleFileUpload = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const files = e.target.files;
    if (!files || files.length === 0) return;

    for (const file of Array.from(files)) {
      try {
        const formData = new FormData();
        formData.append('file', file);
        if (activeSessionId) formData.append('session_id', activeSessionId);

        const res = await fetch(`${AGENT_API_BASE}/hermes/files/upload`, {
          method: 'POST',
          // multipart 的 boundary 由浏览器自动生成，勿手动设置 Content-Type
          headers: hermesHeaders(),
          body: formData,
        });
        if (!res.ok) {
          const err = await res.json().catch(() => ({}));
          throw new Error((err as any).detail || `上传失败 HTTP ${res.status}`);
        }
        const data = await res.json();
        const uploadedFile: UploadedFile = {
          id: `file_${Date.now()}_${Math.random().toString(36).slice(2)}`,
          name: (data as any).name || file.name,
          size: file.size,
          reference: (data as any).object_key || (data as any).path || file.name,
          read_path: (data as any).read_path || file.name,
        };
        setUploadedFiles(prev => [...prev, uploadedFile]);
        message.success(`文件 "${file.name}" 已上传`);
      } catch (error: any) {
        message.error(`文件 "${file.name}" 上传失败: ${error?.message || error}`);
      }
    }
    // 清空 input 以允许再次上传相同文件
    if (fileInputRef.current) {
      fileInputRef.current.value = '';
    }
  };

  // 移除已上传文件
  const handleRemoveFile = (fileId: string) => {
    setUploadedFiles(prev => prev.filter(f => f.id !== fileId));
    message.success('文件已移除');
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

  // ★ 本地临时会话 id(sess_...) → 后端创建 Promise，去重并发创建，避免重复落库
  const pendingCreateRef = useRef<Map<string, Promise<string>>>(new Map());

  // 将本地临时会话落库为后端会话，返回真实 UUID（幂等：并发/重复调用复用同一 Promise）
  const persistSessionToBackend = useCallback(async (localId: string, sessOverride?: ChatSession): Promise<string> => {
    if (!localId.startsWith('sess_')) return localId;
    const inflight = pendingCreateRef.current.get(localId);
    if (inflight) return inflight;
    const sess = sessOverride || sessionsRef.current.find(s => s.id === localId);
    if (!sess) return localId;
    const p = (async () => {
      try {
        const created = await apiCreateSession({
          chatType: 'hermes',
          title: sess.title,
          configJson: JSON.stringify({ hermesSessionId: sess.hermesSessionId, ontologyId: sess.ontologyId, datasourceIds: sess.datasourceIds, mcpServerIds: sess.mcpServerIds }),
        });
        setSessions(prev => prev.map(s => s.id === localId ? { ...s, id: created.id } : s));
        setActiveSessionId(prev => (prev === localId ? created.id : prev));
        return created.id;
      } catch {
        // 后端创建失败时保留本地 id，保证聊天流程不被阻断
        return localId;
      }
    })();
    pendingCreateRef.current.set(localId, p);
    void p.finally(() => {
      if (pendingCreateRef.current.get(localId) === p) pendingCreateRef.current.delete(localId);
    });
    return p;
  }, []);

  // ★ 执行单条查询（从 handleSend 提取的完整 SSE 处理逻辑）
  const executeQuery = useCallback(async (content: string, taskId: string, displayMessage: string, fullMessage: string, skills: string[]) => {
    let sessionId = activeSessionId;
    if (sessionId && !sessions.find(s => s.id === sessionId)) { sessionId = null; setActiveSessionId(null); }
    // ★ 重命名前先捕获上一轮会话状态（hermesSessionId / 是否已有消息），
    // 避免 persistSessionToBackend 把 sess_ 临时 id 换成后端 UUID 后 sessionsRef 找不到旧记录
    const currentSession = sessionId ? sessionsRef.current.find(s => s.id === sessionId) : undefined;
    if (!sessionId) {
      sessionId = await createSession(content.slice(0, 100));
    } else {
      // ★ 当前会话仍是本地临时 id(sess_...) 时，先落库为后端 UUID，避免 finally 里 saveMessages 404
      sessionId = await persistSessionToBackend(sessionId);
    }
    const isUsingSkill = skills.length > 0;

    // ★ 保存当前本体库/虚拟库选择到会话（用于切换会话时恢复）
    setSessions(prev => prev.map(s => s.id === sessionId ? {
      ...s,
      ontologyId: selectedOntologyIds.join(',') || undefined,
      datasourceIds: selectedDatasourceIds.join(',') || undefined,
      mcpServerIds: selectedMcpServerIds.join(',') || undefined,
    } : s));

    // 新增用户消息到聊天列表
    const userMsg: ChatMessage = { id: taskId, role: 'user', content: displayMessage, timestamp: new Date().toISOString() };
    setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, messages: [...s.messages, userMsg] } : s));

    setLoading(true);
    setTaskStatus('thinking');

    const assistantMsgId = `m_${Date.now() + 1}`;
    const assistantMsg: ChatMessage = { id: assistantMsgId, role: 'assistant', content: '', timestamp: new Date().toISOString(), status: 'thinking', thinkingContent: '' };
    setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, messages: [...s.messages, assistantMsg] } : s));

    // ★ StreamManager: 创建模块级流，组件卸载后继续运行
    const { controller } = createStream(sessionId!, assistantMsgId, STORAGE_KEY);
    // ★ 实时驱动 UI：createStream 会重建流并清空 listener，必须在此重新订阅
    const unsubscribeLive = subscribeStream(sessionId!, handleStreamState);

    // hermesSessionId 声明在 try 外：AbortError（用户停止）等 catch 分支也需要落它，
    // 否则首条消息被停止后「继续」会因拿不到 session_id 而开新会话丢上下文。
    let hermesSessionId: string | null = null;

    try {
      isStreamingRef.current = true;
      const response = await fetch(`${AGENT_API_BASE}/hermes/chat/stream`, {
        method: 'POST', headers: hermesHeaders({ 'Content-Type': 'application/json' }),
        signal: controller.signal,
        body: JSON.stringify({
          message: fullMessage,
          session_id: currentSession?.hermesSessionId || undefined,
          skills: isUsingSkill ? skills : undefined,
          ontology_names: selectedOntologyIds.length > 0 ? selectedOntologyIds : undefined,
          model: selectedModelKey || undefined,
          // 名称用于 trace「会话准备」展示；ID 用于精确范围收口（名字可重名/改名，ID 稳定）
          datasource_names: selectedDatasourceIds.map(id => datasources.find(d => d.id === id)?.name).filter(Boolean),
          datasource_ids: selectedDatasourceIds,
          mcp_server_names: selectedMcpServerIds.map(id => availableMcpServers.find(m => m.id === id)?.name).filter(Boolean),
        }),
      });

      if (!response.ok) { const err = await response.json().catch(() => ({})); throw new Error(err.detail || `HTTP ${response.status}`); }

      const taskIdFromHeader = response.headers.get('X-Task-Id');
      if (taskIdFromHeader) setCurrentTaskId(taskIdFromHeader);

      const reader = response.body?.getReader();
      const decoder = new TextDecoder();
      let buffer = '';

      if (reader) {
        while (true) {
          const { done, value } = await reader.read();
          if (done) {
            buffer += decoder.decode();
            if (buffer && !buffer.endsWith('\n')) buffer += '\n';
          } else {
            buffer += decoder.decode(value, { stream: true });
          }
          const lines = buffer.split('\n'); buffer = lines.pop() || '';
          const MAX_LINES_PER_BATCH = 20;
          let processedLines = lines;
          if (lines.length > MAX_LINES_PER_BATCH && !done) { processedLines = lines.slice(0, MAX_LINES_PER_BATCH); buffer = lines.slice(MAX_LINES_PER_BATCH).join('\n') + '\n' + buffer; }
          for (const line of processedLines) {
            if (!line.trim()) continue;
            try {
              const event = JSON.parse(line);
              switch (event.type) {
                case 'thinking': setTaskStatus('thinking'); updateStream(sessionId!, s => ({ ...s, thinkingContent: (s.thinkingContent || '') + (event.content || '') + '\n', status: 'thinking' })); break;
                case 'content': setTaskStatus('streaming'); if (event.status === 'response_complete') { updateStream(sessionId!, s => ({ ...s, content: event.content ?? s.content, status: 'done' as const })); } else { updateStream(sessionId!, s => ({ ...s, content: (s.content || '') + (event.content || ''), status: 'streaming' as const })); } break;
                case 'session_id': hermesSessionId = event.session_id; break;
                case 'trace': if (event.event) { updateStream(sessionId!, s => ({ ...s, traceEvents: mergeTraceEvent(s.traceEvents, event.event), status: 'streaming' })); } break;
                case 'cancelled':
                  updateStream(sessionId!, s => ({ ...s, content: '任务已取消', status: 'cancelled' as const }));
                  completeStream(sessionId!);
                  // 与 error/done 一致：取消时也落 hermesSessionId，避免首条消息被取消后「继续」开新会话
                  setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, hermesSessionId: hermesSessionId || s.hermesSessionId, messages: s.messages.map(m => m.id === assistantMsgId ? { ...m, status: 'cancelled' as const, content: '任务已取消', traceEvents: m.traceEvents?.map((e: any) => ({ ...e, status: e.status === 'running' ? 'cancelled' : e.status })) } : m) } : s));
                  setTaskStatus('idle'); setCurrentTaskId(null);
                  break;
                case 'done':
                  updateStream(sessionId!, s => ({ ...s, content: event.content || s.content, status: 'done' as const, generatedFiles: event.generated_files || undefined }));
                  completeStream(sessionId!);
                  setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, hermesSessionId: hermesSessionId || event.session_id || s.hermesSessionId, currentTaskId: undefined, messages: s.messages.map(m => m.id === assistantMsgId ? { ...m, content: event.content || m.content, status: 'done' as const, generatedFiles: event.generated_files || undefined, traceEvents: m.traceEvents?.map((e: any) => ({ ...e, status: e.status === 'running' ? 'success' : e.status })) } : m) } : s));
                  setTaskStatus('idle'); setCurrentTaskId(null);
                  break;
                case 'error':
                  updateStream(sessionId!, s => ({ ...s, content: `错误: ${event.message}`, status: 'error' as const }));
                  completeStream(sessionId!);
                  // 与 done 分支一致：错误时也要落 hermesSessionId，否则首条消息就网关异常时
                  // 「继续」会因拿不到 session_id 而开新会话，丢失被中断任务的上下文。
                  setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, hermesSessionId: hermesSessionId || s.hermesSessionId, messages: s.messages.map(m => m.id === assistantMsgId ? { ...m, status: 'error' as const, content: `错误: ${event.message}`, traceEvents: m.traceEvents?.map((e: any) => ({ ...e, status: e.status === 'running' ? 'failed' : e.status })) } : m) } : s));
                  setTaskStatus('idle'); setCurrentTaskId(null);
                  break;
              }
            } catch (parseError) { console.warn('SSE 解析错误:', parseError, line); }
          }
          await new Promise(r => setTimeout(r, 0));
          if (done) break;
        }
      }
      isStreamingRef.current = false;
      if (!currentSession?.messages?.length) {
        const newTitle = content.slice(0, 100);
        setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, title: newTitle } : s));
        apiUpdateSession(sessionId, { title: newTitle }).catch((e) => { console.error('更新Agent会话标题失败:', e); });
      }
    } catch (err: any) {
      isStreamingRef.current = false;
      if (err.name === 'AbortError') {
        console.log('[OntologyAgent] AbortError caught — fetch was aborted for session', sessionId);
        // 用户主动停止，提示友好，并清理残留的 running 状态 trace
        // ★ 同时写入 StreamManager 状态，保证 finally 里能从 getStreamState 读到最终结果
        updateStream(sessionId!, s => ({ ...s, content: '任务已停止运行', status: 'cancelled' as const }));
        // 与 error/cancelled/done 一致：用户停止也落 hermesSessionId，延续会话，
        // 后端断线续跑会在 _sessions 里补上完整回复，落库后刷新/「继续」都能接上。
        setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, hermesSessionId: hermesSessionId || s.hermesSessionId, messages: s.messages.map(m => m.id === assistantMsgId ? {
          ...m, status: 'cancelled', content: '任务已停止运行',
          traceEvents: m.traceEvents?.map((e: any) => ({
            ...e, status: e.status === 'running' ? 'cancelled' : e.status,
          })),
        } : m) } : s));
      } else {
        const errMsg = `请求失败: ${err.message}\n\n请检查：\n1. Agent 服务是否已启动\n2. Hermes 是否已安装并可用`;
        setSessions(prev => prev.map(s => s.id === sessionId ? { ...s, hermesSessionId: hermesSessionId || s.hermesSessionId, messages: s.messages.map(m => m.id === assistantMsgId ? { ...m, status: 'error', content: errMsg } : m) } : s));
      }
      setTaskStatus('idle'); setCurrentTaskId(null);
    } finally {
      unsubscribeLive();
      isStreamingRef.current = false;
      setLoading(false);
      inputRef.current?.focus();

      // ★ 关键修复：组件卸载后 setSessions 是 no-op（updater 不会执行），
      // 之前把 saveMessages 包在 setSessions 里，导致切页期间跑完的任务结果
      // 不会写入服务端 DB，切回来超过 30s 后只剩「页面刷新，任务已中断」占位。
      // 改为直接读 sessionsRef + StreamManager 状态拼出最终消息并持久化，
      // 无论组件是否已卸载，都能把结果落盘（服务端 DB + 主 localStorage）。
      const finalStreamState = getStreamState(sessionId!);
      const finalSess = sessionsRef.current.find(s => s.id === sessionId);
      if (finalSess && finalSess.messages.length > 0 && finalStreamState) {
        const finalMsgs = finalSess.messages.map(m => {
          if (m.id !== assistantMsgId) return m;
          return {
            ...m,
            content: finalStreamState.content || m.content,
            thinkingContent: finalStreamState.thinkingContent || m.thinkingContent,
            status: finalStreamState.status as any,
            traceEvents: finalStreamState.traceEvents,
            generatedFiles: finalStreamState.generatedFiles,
          };
        });
        // 1) 服务端 DB（loadSessionMessages 切回后回读）
        appendMessages(sessionId!, finalMsgs.map(m => ({
          role: m.role,
          content: m.content,
          metadata: { timestamp: m.timestamp, thinkingContent: m.thinkingContent, status: m.status, traceEvents: m.traceEvents, generatedFiles: m.generatedFiles, clientId: m.clientId || m.id },
        }))).catch(() => {});
        // 2) 主 localStorage（组件初始化时直接恢复）
        persistSessionsToStorage(sessionsRef.current.map(s => s.id === sessionId ? { ...s, messages: finalMsgs } : s));
      }

      // ★ 触发下一条排队任务
      const nextContent = completeCurrent();
      if (nextContent) executeQuery(nextContent, `q_${Date.now()}_auto`, nextContent, nextContent, []);
    }
  }, [activeSessionId, selectedOntologyIds, selectedDatasourceIds, selectedMcpServerIds, datasources, availableMcpServers, selectedModelKey, completeCurrent, getSignal, handleStreamState]);

  const handleSend = async () => {
    if (!inputValue.trim()) return;
    if (!selectedModelKey) { message.warning('请先选择模型'); return; }

    const result = submit(inputValue);
    if (!result.accepted) { message.warning(result.reason || '队列已满，请等待'); return; }

    const userContent = inputValue;
    const { cleanedMessage, skills } = parseSkillsFromMessage(userContent);
    const fullMessage = buildMessageWithFiles(userContent);
    const displayMessage = uploadedFiles.length > 0
      ? `${userContent}\n\n📎 已上传文件: ${uploadedFiles.map(f => f.name).join(', ')}`
      : userContent;

    setInputValue('');
    setUploadedFiles([]);
    // ★ 记录输入历史（去重：连续相同内容只记一次，上限 INPUT_HISTORY_MAX），并重置回显指针
    const hist = inputHistoryRef.current!;
    const lastHistory = hist[hist.length - 1];
    if (userContent !== lastHistory) {
      hist.push(userContent);
      if (hist.length > INPUT_HISTORY_MAX) hist.splice(0, hist.length - INPUT_HISTORY_MAX);
      persistInputHistory();
    }
    historyIndexRef.current = -1;

    if (result.status === 'queued') {
      // 排队消息仅在 QueuePanel 中显示
      return;
    }
    executeQuery(userContent, result.taskId, displayMessage, fullMessage, skills);
  };

  // 取消任务
  const handleCancelTask = async () => {
    if (!currentTaskId) return;
    setTaskStatus('cancelling');
    try {
      await fetch(`${AGENT_API_BASE}/hermes/cancel/${currentTaskId}`, { method: 'POST', headers: hermesHeaders() });
    } catch (error) { console.error('取消任务失败:', error); }
    // ★ StreamManager: 中止活跃流
    if (activeSessionId) cancelStreamMgr(activeSessionId);
    // ★ 取消当前任务后，自动开始下一个排队任务
    const nextContent = cancelCurrent();
    setCurrentTaskId(null);
    setTaskStatus('idle');
    if (nextContent) executeQuery(nextContent, `q_${Date.now()}_auto`, nextContent, nextContent, []);
  };

  const createSession = async (title?: string, clearSelection = false) => {
    const localId = `sess_${Date.now()}`;
    const newSession: ChatSession = {
      id: localId, title: title || '新对话', createdAt: new Date().toISOString(), messages: [],
      _messagesLoaded: true,  // 新会话本地管理消息，无需从后端加载
      // clearSelection=true 时新会话不继承上一个会话的本体库/数据库/外部 MCP 选择（干净起点），
      // 避免「新建会话仅勾选数据库」时仍带着旧会话的本体库去查（切错库）。
      ontologyId: clearSelection ? undefined : (selectedOntologyIds.length > 0 ? selectedOntologyIds.join(',') : undefined),
      datasourceIds: clearSelection ? undefined : (selectedDatasourceIds.length > 0 ? selectedDatasourceIds.join(',') : undefined),
      mcpServerIds: clearSelection ? undefined : (selectedMcpServerIds.length > 0 ? selectedMcpServerIds.join(',') : undefined),
    };
    if (clearSelection) {
      setSelectedOntologyIds([]);
      setSelectedDatasourceIds([]);
      setSelectedMcpServerIds([]);
    }
    setSessions(prev => [newSession, ...prev]);
    setActiveSessionId(localId);
    // ★ 落库为后端会话（幂等），返回真实 UUID；失败时保留本地 id 保证聊天流程不中断
    return persistSessionToBackend(localId, newSession);
  };

  const deleteSession = (sessionId: string) => {
    const target = sessions.find(s => s.id === sessionId);
    setSessions(prev => prev.filter(s => s.id !== sessionId));
    if (activeSessionId === sessionId) setActiveSessionId(sessions.find(s => s.id !== sessionId)?.id || null);
    apiDeleteSession(sessionId).catch(() => {});
    // 联动清理 agent 侧分层记忆（原始历史 + 摘要 + 萃取事实 + 画像溯源）
    if (target?.hermesSessionId) {
      fetch(`${AGENT_API_BASE}/hermes/sessions/${encodeURIComponent(target.hermesSessionId)}`, { method: 'DELETE', headers: hermesHeaders() }).catch(() => {});
    }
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
      apiUpdateSession(editingId, { title: newTitle }).catch((e) => { console.error('更新Agent会话标题失败:', e); });
    }
    setEditingId(null);
  };

  const cancelRename = () => setEditingId(null);

  const clearMessages = () => {
    if (!activeSessionId) return;
    setSessions(prev => prev.map(s => s.id === activeSessionId ? { ...s, messages: [], hermesSessionId: undefined } : s));
    message.success('对话已清空');
  };

  const handleKeyDown = (e: React.KeyboardEvent) => {
    // ★ IME 组合输入中（拼音候选/联想）不拦截任何按键，避免 ↑↓ 打断输入法候选选择
    if (e.nativeEvent.isComposing) return;
    if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); handleSend(); return; }

    // ★ 上下箭头回显历史输入（仅在未回显时缓存当前草稿）
    const hist = inputHistoryRef.current!;
    if (e.key === 'ArrowUp') {
      if (hist.length === 0) return;
      e.preventDefault();
      if (historyIndexRef.current === -1) {
        historyDraftRef.current = inputValue; // 缓存未发送草稿
        historyIndexRef.current = hist.length - 1; // 最近一条
      } else if (historyIndexRef.current > 0) {
        historyIndexRef.current -= 1;
      } else {
        return; // 已到最旧一条
      }
      setInputValue(hist[historyIndexRef.current]);
    } else if (e.key === 'ArrowDown') {
      if (historyIndexRef.current === -1) return; // 未在回显状态
      e.preventDefault();
      if (historyIndexRef.current < hist.length - 1) {
        historyIndexRef.current += 1;
        setInputValue(hist[historyIndexRef.current]);
      } else {
        // 越过最新一条 → 回到草稿
        historyIndexRef.current = -1;
        setInputValue(historyDraftRef.current);
      }
    }
  };

  const copyMessage = useCallback((content: string) => {
    copyToClipboard(content).then(() => message.success('已复制'));
  }, []);

  // 下载生成的文件（直接走浏览器原生下载，避免 blob: URL 安全扫描）
  const handleDownloadFile = useCallback((file: GeneratedFile) => {
    const a = document.createElement('a');
    a.href = `${AGENT_API_BASE}/hermes/files/download?path=${encodeURIComponent(file.path)}&token=${encodeURIComponent(getToken() || '')}`;
    a.download = file.name;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    message.success(`文件 ${file.name} 下载成功`);
  }, []);

  const username = currentUsername || '用户';

  // 获取技能标签颜色
  const getTagColor = (tag: string): string => {
    const colors: Record<string, string> = {
      // OntoMind 平台分类
      'MCP工具': 'gold',
      '本体建模': 'purple',
      '查询构建': 'blue',
      '数据集成': 'green',
      '可视化': 'cyan',
      '对话交互': 'orange',
      '文本处理': 'magenta',
      '开发工具': 'geekblue',
      '数据分析': 'volcano',
      // Hermes 技能分类
      'autonomous-ai-agents': 'purple',
      'creative': 'magenta',
      'data-science': 'blue',
      'devops': 'green',
      'email': 'cyan',
      'gaming': 'orange',
      'github': 'geekblue',
      'leisure': 'lime',
      'mcp': 'gold',
      'media': 'pink',
      'mlops': 'volcano',
      'note-taking': 'cyan',
      'productivity': 'green',
      'red-teaming': 'red',
      'research': 'blue',
      'smart-home': 'cyan',
      'software-development': 'geekblue',
    };
    // 空分类或未知分类返回 default
    if (!tag || tag.trim() === '') return 'default';
    return colors[tag] || 'default';
  };

  // 渲染聊天面板内容
  const renderChatContent = () => (
    <>
      <div style={{ flex: 1, minHeight: 0, overflow: 'auto', padding: '16px 24px' }}>
        {activeSession?.messages.length ? activeSession.messages.map(msg => (
          <ChatMessageItem key={msg.id} msg={msg} activeSessionId={activeSessionId} onDownloadFile={handleDownloadFile} onCopy={copyMessage} />
        )) : (
          <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', justifyContent: 'center', height: '100%' }}>
            <Empty image={<RobotOutlined style={{ fontSize: 48, color: '#d9d9d9' }} />} description={<span>开始新的对话</span>}>
              <Paragraph type="secondary" style={{ fontSize: 12 }}>基于 Hermes 引擎的本体智能体对话</Paragraph>
              <Paragraph type="secondary" style={{ fontSize: 11 }}>自然语言交互 · 上下文记忆 · 工具调用</Paragraph>
            </Empty>
          </div>
        )}
        <div ref={messagesEndRef} />
      </div>

      {/* 输入区域 - DeepSeek 风格 */}
      <div style={{
        padding: '16px 24px 24px',
        background: 'linear-gradient(to top, #ffffff 0%, #ffffff 80%, transparent 100%)',
      }}>
        {/* 居中的输入卡片 */}
        <div style={{
          maxWidth: 800,
          margin: '0 auto',
        }}>
          <QueuePanel queue={queue} onRemove={removeFromQueue} />

          {/* 悬浮功能栏 - 输入框上方 */}
          <div style={{
            display: 'flex',
            alignItems: 'center',
            gap: 8,
            marginBottom: 8,
            padding: '0 4px',
          }}>
            {/* 文件上传按钮 */}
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

            {/* 分隔线 */}
            <div style={{ width: 1, height: 16, background: '#e0e0e0' }} />

            {/* 模型选择器（左侧） */}
            {activeProviders.length > 0 ? (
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
              >
                {activeProviders.flatMap(p =>
                  (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                    value: `${p.id}::${m.modelId}`,
                    label: `${m.name} · ${p.name}`,
                  }))
                ).sort((a, b) => a.label.localeCompare(b.label)).map(opt => (
                  <Select.Option key={opt.value} value={opt.value} label={opt.label}>
                    {opt.label}
                  </Select.Option>
                ))}
              </Select>
            ) : (
              <Tooltip title="请先配置模型">
                <Button type="text" size="small" style={{ color: '#999', padding: '0 8px' }}>
                  <ThunderboltOutlined style={{ marginRight: 4 }} />
                  模型
                </Button>
              </Tooltip>
            )}

            {/* 本体库选择器 */}
            {ontologies.length > 0 ? (
              <Select
                mode="multiple"
                showSearch
                optionFilterProp="label"
                value={selectedOntologyIds}
                onChange={setSelectedOntologyIds}
                style={{ minWidth: 120, maxWidth: 300 }}
                placeholder="本体库"
                size="small"
                maxTagCount={1}
                allowClear
                bordered={false}
                suffixIcon={null}
                popupMatchSelectWidth={300}
              >
                {ontologies.slice().sort((a: any, b: any) => String(a.name || '').localeCompare(String(b.name || ''))).map(o => (
                  <Select.Option key={o.id} value={o.id} label={o.name}>
                    {o.name}
                  </Select.Option>
                ))}
              </Select>
            ) : (
              <Tooltip title='暂无已加载的本体知识库'>
                <Button type="text" size="small" style={{ color: '#999', padding: '0 8px' }}>
                  <DatabaseOutlined style={{ marginRight: 4 }} />
                  本体库
                </Button>
              </Tooltip>
            )}

            {/* 虚拟库分组：数据库 + 外部 MCP（勾选才进上下文） */}
            <div style={{
              display: 'flex', alignItems: 'center', gap: 2,
              padding: '2px 8px', borderRadius: 8,
              border: '1px solid #e0e0e0', background: '#fafafa',
            }}>
              <span style={{ fontSize: 12, color: '#999', marginRight: 4, flexShrink: 0 }}>虚拟库</span>
              {/* 数据库选择器 */}
              {datasources.length > 0 ? (
                <Select
                  mode="multiple"
                  showSearch
                  optionFilterProp="label"
                  value={selectedDatasourceIds}
                  onChange={setSelectedDatasourceIds}
                  style={{ minWidth: 110, maxWidth: 200 }}
                  placeholder="数据库"
                  size="small"
                  maxTagCount={1}
                  allowClear
                  bordered={false}
                  suffixIcon={null}
                  popupMatchSelectWidth={240}
                >
                  {datasources.slice().sort((a, b) => String(a.name || '').localeCompare(String(b.name || ''))).map(ds => (
                    <Select.Option key={ds.id} value={ds.id} label={ds.name}>
                      {ds.name}
                    </Select.Option>
                  ))}
                </Select>
              ) : (
                <Tooltip title="暂无已注册的数据库">
                  <Button type="text" size="small" style={{ color: '#999', padding: '0 8px' }}>
                    数据库
                  </Button>
                </Tooltip>
              )}
              <div style={{ width: 1, height: 14, background: '#e0e0e0', flexShrink: 0 }} />
              {/* 外部 MCP 选择器 */}
              {availableMcpServers.length > 0 ? (
                <Select
                  mode="multiple"
                  showSearch
                  optionFilterProp="label"
                  value={selectedMcpServerIds}
                  onChange={setSelectedMcpServerIds}
                  style={{ minWidth: 110, maxWidth: 200 }}
                  placeholder="外部MCP"
                  size="small"
                  maxTagCount={1}
                  allowClear
                  bordered={false}
                  suffixIcon={null}
                  popupMatchSelectWidth={240}
                >
                  {availableMcpServers.slice().sort((a, b) => String(a.name || '').localeCompare(String(b.name || ''))).map(s => (
                    <Select.Option key={s.id} value={s.id} label={s.name}>
                      {s.name}
                    </Select.Option>
                  ))}
                </Select>
              ) : (
                <Tooltip title="暂无已启用的外部 MCP 服务">
                  <Button type="text" size="small" style={{ color: '#999', padding: '0 8px' }}>
                    外部MCP
                  </Button>
                </Tooltip>
              )}
            </div>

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
            transition: 'box-shadow 0.2s',
          }}>
            <Input.TextArea
              ref={inputRef}
              value={inputValue}
              onChange={(e) => { historyIndexRef.current = -1; setInputValue(e.target.value); }}
              onKeyDown={handleKeyDown}
              placeholder="输入消息，Enter 发送，Shift+Enter 换行，↑↓ 回显历史输入"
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
                onClick={handleCancelTask}
                loading={taskStatus === 'cancelling'}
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
              disabled={!inputValue.trim()}
              style={{
                width: 36,
                height: 36,
                borderRadius: 8,
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                background: inputValue.trim() ? '#1677ff' : '#d9d9d9',
                borderColor: inputValue.trim() ? '#1677ff' : '#d9d9d9',
              }}
            />
          </div>

          <QueueStatusBar isProcessing={isProcessing} queueLength={queue.length} />

          {/* 底部提示 */}
          <div style={{
            textAlign: 'center',
            marginTop: 8,
            color: '#999',
            fontSize: 11
          }}>
            本体智能体基于 Hermes 引擎，支持自然语言交互、上下文记忆与工具调用
          </div>
        </div>
      </div>
    </>
  );

  // 渲染日程面板内容
  const renderScheduleContent = () => {
    const scheduleColumns = [
      {
        title: '任务名称',
        dataIndex: 'name',
        key: 'name',
        width: 180,
        render: (name: string, record: ScheduleTask) => (
          <Space>
            {record.status === 'running' && <Badge status="processing" />}
            {record.status === 'active' && <Badge status="success" />}
            {record.status === 'paused' && <Badge status="warning" />}
            <Text>{name}</Text>
          </Space>
        ),
      },
      {
        title: '执行次数',
        dataIndex: 'executionCount',
        key: 'executionCount',
        width: 80,
        render: (count: string) => <Tag color={count === 'single' ? 'orange' : 'blue'}>{count === 'single' ? '单次' : '多次'}</Tag>,
      },
      {
        title: '执行规则',
        key: 'rule',
        width: 180,
        render: (_: any, record: ScheduleTask) => (
          <Space direction="vertical" size={0}>
            <Text type="secondary" style={{ fontSize: 12 }}>{generateRuleDescription(record)}</Text>
            <Text style={{ fontSize: 12 }}>执行时间: {record.executionTime}</Text>
          </Space>
        ),
      },
      {
        title: '下次运行',
        dataIndex: 'nextRun',
        key: 'nextRun',
        width: 140,
        render: (nextRun: string) => (nextRun ? dayjs(nextRun).format('MM-DD HH:mm') : '—'),
      },
      {
        title: '状态',
        dataIndex: 'status',
        key: 'status',
        width: 80,
        render: (status: string) => {
          const config: Record<string, { color: string; text: string }> = {
            active: { color: 'success', text: '已启动' },
            paused: { color: 'warning', text: '已暂停' },
            running: { color: 'processing', text: '运行中' },
            completed: { color: 'default', text: '已完成' },
          };
          const c = config[status] || { color: 'default', text: status };
          return <Tag color={c.color}>{c.text}</Tag>;
        },
      },
      {
        title: '操作',
        key: 'action',
        width: 300,
        render: (_: any, record: ScheduleTask) => (
          <Space size="small" wrap>
            <Button type="link" size="small" icon={<EditOutlined />} onClick={() => handleEditSchedule(record)}>编辑</Button>
            {record.status === 'active' ? (
              <Popconfirm title="确定停止该日程吗？停止后不再按计划自动执行。" onConfirm={() => handleToggleSchedule(record)} okText="停止" cancelText="取消">
                <Button type="link" size="small" danger icon={<PauseCircleOutlined />}>停止</Button>
              </Popconfirm>
            ) : record.status === 'paused' ? (
              <Button type="link" size="small" icon={<CaretRightOutlined />} onClick={() => handleToggleSchedule(record)}>启动</Button>
            ) : null}
            <Button type="link" size="small" icon={<PlayCircleOutlined />} onClick={() => handleExecuteNow(record)}>执行</Button>
            <Button type="link" size="small" icon={<MessageOutlined />} onClick={() => handleOpenScheduleOutput(record)}>输出</Button>
            <Popconfirm title="确定删除此任务吗？" onConfirm={() => handleDeleteTask(record.id)} okText="确定" cancelText="取消">
              <Button type="link" size="small" danger icon={<DeleteOutlined />}>删除</Button>
            </Popconfirm>
          </Space>
        ),
      },
    ];

    // 选中任务后，展示其专有输出 chat 窗口
    if (scheduleOutputTask) {
      const allOutputSelected = scheduleOutputMessages.length > 0
        && scheduleOutputMessages.every(m => selectedOutputMessageIds.includes(m.id));
      const someOutputSelected = selectedOutputMessageIds.length > 0 && !allOutputSelected;
      return (
        <div style={{ padding: 24, flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column' }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
            <Space>
              <Button type="text" icon={<ArrowLeftOutlined />} onClick={handleCloseScheduleOutput} />
              <Title level={4} style={{ margin: 0 }}>任务输出 · {scheduleOutputTask.name}</Title>
            </Space>
            <Space>
              <Checkbox
                indeterminate={someOutputSelected}
                checked={allOutputSelected}
                onChange={toggleSelectAllOutput}
                disabled={scheduleOutputMessages.length === 0}
              >全选</Checkbox>
              <Popconfirm
                title={`确定删除选中的 ${selectedOutputMessageIds.length} 条记录吗？`}
                onConfirm={handleBatchDeleteOutput}
                okText="确定" cancelText="取消"
                disabled={selectedOutputMessageIds.length === 0}
              >
                <Button danger icon={<DeleteOutlined />} disabled={selectedOutputMessageIds.length === 0}>
                  批量删除{selectedOutputMessageIds.length > 0 ? `(${selectedOutputMessageIds.length})` : ''}
                </Button>
              </Popconfirm>
              <Popconfirm title="确定清空该任务的输出历史吗？" onConfirm={handleClearScheduleOutput} okText="清空" cancelText="取消">
                <Button danger icon={<ClearOutlined />}>清空历史</Button>
              </Popconfirm>
              <Button icon={<ReloadOutlined spin={scheduleOutputLoading} />} onClick={() => loadScheduleOutput(scheduleOutputTask.id)}>刷新</Button>
            </Space>
          </div>
          <div style={{ flex: 1, overflow: 'auto' }}>
            {scheduleOutputMessages.length === 0 && !scheduleOutputLoading ? (
              <Empty description="暂无执行记录" image={Empty.PRESENTED_IMAGE_SIMPLE} />
            ) : (
              scheduleOutputMessages.map((m) => (
                <div key={m.id} style={{ display: 'flex', alignItems: 'flex-start', justifyContent: m.role === 'user' ? 'flex-end' : 'flex-start', marginBottom: 16 }}>
                  <Checkbox
                    checked={selectedOutputMessageIds.includes(m.id)}
                    onChange={(e) => toggleOutputMessageSelection(m.id, e.target.checked)}
                    style={{ margin: '10px 8px 0 0', flexShrink: 0 }}
                  />
                  <div style={{
                    maxWidth: '78%',
                    padding: '10px 14px',
                    borderRadius: 8,
                    background: m.role === 'user' ? '#e6f4ff' : '#f6f8fa',
                    border: '1px solid ' + (m.role === 'user' ? '#91caff' : '#e5e7eb'),
                  }}>
                    <div style={{ fontSize: 12, color: '#8c8c8c', marginBottom: 6, display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                      <span>{m.role === 'user' ? '执行指令' : '执行结果'} · {m.createdAt ? dayjs(m.createdAt).format('MM-DD HH:mm:ss') : ''}</span>
                      <Popconfirm title="确定删除这条记录吗？" onConfirm={() => handleDeleteScheduleMessage(m.id)} okText="确定" cancelText="取消">
                        <Button type="text" size="small" danger icon={<DeleteOutlined />} />
                      </Popconfirm>
                    </div>
                    <div style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-word', fontSize: 13, lineHeight: 1.7 }}>{m.content}</div>
                  </div>
                </div>
              ))
            )}
          </div>
        </div>
      );
    }

    return (
      <div style={{ padding: 24, flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column' }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 24 }}>
          <Space>
            <Button type="text" icon={<ArrowLeftOutlined />} onClick={handleBackToChat} />
            <Title level={4} style={{ margin: 0 }}>我的日程</Title>
          </Space>
          <Space>
            <Popconfirm
              title={`确定删除选中的 ${selectedScheduleIds.length} 条任务吗？`}
              onConfirm={handleBatchDeleteSchedules}
              okText="确定" cancelText="取消"
              disabled={selectedScheduleIds.length === 0}
            >
              <Button danger icon={<DeleteOutlined />} disabled={selectedScheduleIds.length === 0}>
                批量删除{selectedScheduleIds.length > 0 ? `(${selectedScheduleIds.length})` : ''}
              </Button>
            </Popconfirm>
            <Button type="primary" icon={<PlusOutlined />} onClick={handleCreateSchedule}>新建日程</Button>
          </Space>
        </div>
        <div style={{ flex: 1, overflow: 'auto' }}>
          <Table
            dataSource={scheduleTasks.slice().sort((a: any, b: any) =>
              new Date(b.createdAt || 0).getTime() - new Date(a.createdAt || 0).getTime())}
            columns={scheduleColumns}
            rowKey="id"
            rowSelection={{
              selectedRowKeys: selectedScheduleIds,
              onChange: (keys) => setSelectedScheduleIds(keys),
            }}
            pagination={{ defaultPageSize: 10, showSizeChanger: true, showTotal: (total) => `共 ${total} 条` }}
            locale={{ emptyText: <Empty description="暂无日程任务" image={Empty.PRESENTED_IMAGE_SIMPLE} /> }}
          />
        </div>
      </div>
    );
  };

  // 渲染技能面板内容
  const renderSkillContent = () => {
    const isMarketTab = skillTab === 'hermes';
    // 「我的技能」只有后端存的 tag，没有 source：从技能市场按名称补全来源，
    // 这样自己上传的技能在「我的技能」里也能归到「我上传的」而不是「其他」
    const marketById = new Map(hermesSkills.map(s => [s.id, s]));
    const mySkillsWithSource: Skill[] = mySkills.map(s => {
      if (s.source) return s;
      const market = marketById.get(s.id) || hermesSkills.find(m => m.name === s.name);
      return market?.source ? { ...s, source: market.source, updatedAt: s.updatedAt || market.updatedAt } : s;
    });
    const skills = isMarketTab ? hermesSkills : mySkillsWithSource;
    // 关闭「显示系统默认技能」时仅做页面展示过滤：隐藏 Hermes 自带的共享技能，
    // 保留 MCP 工具和「我上传的」；后台数据、实际可用技能不受影响
    const visibleSkills = isMarketTab && !showSystemDefaultSkills
      ? skills.filter(s => !isSystemDefaultSkill(s))
      : skills;
    const filteredSkills = getFilteredSkills(visibleSkills);
    const hiddenSystemCount = isMarketTab && !showSystemDefaultSkills
      ? skills.filter(isSystemDefaultSkill).length
      : 0;
    // 两个 Tab 都增加「我上传的」归类：我的技能里也要能按上传来源筛选
    const tagOptions = ['全部', USER_UPLOADED_TAG, ...SKILL_TAGS.slice(1)];

    return (
      <div style={{ padding: 24, flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column' }}>
        {/* 标题区域 */}
        <div style={{ display: 'flex', alignItems: 'center', marginBottom: 16 }}>
          <Button type="text" icon={<ArrowLeftOutlined />} onClick={handleBackToChat} />
          <Title level={4} style={{ margin: 0 }}>技能中心</Title>
        </div>

        {/* Tab 切换 */}
        <div style={{ marginBottom: 16 }}>
          <Segmented
            value={skillTab}
            onChange={(v) => {
              setSkillTab(v as 'my' | 'hermes');
              // 切换时重置筛选，避免把上一个 Tab 的分类条件带到另一个 Tab
              setSkillFilter('全部');
            }}
            options={[
              { value: 'my', label: <Space><BookOutlined />我的技能</Space> },
              { value: 'hermes', label: <Space><ShopOutlined />技能市场</Space> },
            ]}
            block
          />
        </div>
        {isMarketTab && (
          <Text type="secondary" style={{ fontSize: 12, marginTop: -8, marginBottom: 16, display: 'block' }}>
            技能市场仅用于管理已安装技能（刷新、导入、删除）；使用技能请先添加到「我的技能」。用户上传的技能仅自己可见。
          </Text>
        )}

        {/* 搜索框 + 操作按钮 */}
        <div style={{ display: 'flex', gap: 8, marginBottom: 16 }}>
          <Input
            placeholder="搜索技能..."
            prefix={<SearchOutlined />}
            value={skillSearchValue}
            onChange={(e) => setSkillSearchValue(e.target.value)}
            allowClear
            style={{ flex: 1 }}
          />
          {skillTab === 'hermes' && (
            <>
              <Tooltip title="关闭后页面仅展示 MCP 工具和自己上传的技能（不影响后台数据）">
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6, whiteSpace: 'nowrap', fontSize: 12, color: 'rgba(0,0,0,.65)', height: 32 }}>
                  <Switch size="small" checked={showSystemDefaultSkills} onChange={handleToggleSystemDefaultSkills} />
                  显示系统默认技能
                </span>
              </Tooltip>
              <Tooltip title="刷新技能列表">
                <Button
                  icon={<ReloadOutlined spin={skillsLoading} />}
                  onClick={refreshHermesSkills}
                  loading={skillsLoading}
                />
              </Tooltip>
              <Tooltip title="导入本地技能">
                <Button
                  icon={<UploadOutlined />}
                  onClick={() => setImportModalOpen(true)}
                />
              </Tooltip>
            </>
          )}
        </div>

        {/* 筛选标签（带数量） */}
        <div style={{ marginBottom: 16, display: 'flex', flexWrap: 'wrap', gap: 8 }}>
          {tagOptions.map(tag => (
            <Tag
              key={tag}
              color={skillFilter === tag ? 'blue' : (tag === USER_UPLOADED_TAG ? 'green' : 'default')}
              style={{ cursor: 'pointer', padding: '2px 8px' }}
              onClick={() => setSkillFilter(tag)}
            >
              {tag}({getSkillCountByTag(tag, visibleSkills)})
            </Tag>
          ))}
        </div>

        {/* 技能卡片列表 */}
        <div style={{ flex: 1, overflow: 'auto' }}>
          {filteredSkills.length > 0 ? (
            <Row gutter={[16, 16]}>
              {filteredSkills.slice().sort((a: any, b: any) => {
                // 技能市场：我上传的排最前，且最新上传的排第一；其余保持按名称字母序
                if (isMarketTab) {
                  const aMine = isUserUploadedSkill(a) ? 1 : 0;
                  const bMine = isUserUploadedSkill(b) ? 1 : 0;
                  if (aMine !== bMine) return bMine - aMine;
                  if (aMine && bMine) {
                    const ta = a.updatedAt ? Date.parse(a.updatedAt) : 0;
                    const tb = b.updatedAt ? Date.parse(b.updatedAt) : 0;
                    if (ta !== tb) return tb - ta;
                  }
                }
                return String(a.name || '').localeCompare(String(b.name || ''));
              }).map(skill => (
                <Col key={skill.id} xs={24} sm={12} md={12} lg={8}>
                  <Card
                    size="small"
                    hoverable
                    style={{ height: '100%', display: 'flex', flexDirection: 'column' }}
                    styles={{ body: { padding: 16, flex: 1, display: 'flex', flexDirection: 'column' } }}
                  >
                    <div style={{ display: 'flex', flexDirection: 'column', flex: 1, gap: 12, width: '100%' }}>
                      <Space size={4} wrap>
                        {/* 自己上传的技能归「我上传的」，不再显示「其他」标签 */}
                        {!(isUserUploadedSkill(skill) && (!skill.tag || skill.tag === '其他')) && (
                          <Tag color={getTagColor(skill.tag)}>{skill.tag}</Tag>
                        )}
                        {isUserUploadedSkill(skill) && <Tag color="green">我上传</Tag>}
                      </Space>
                      <Text strong style={{ fontSize: 15, display: 'block', lineHeight: 1.4, whiteSpace: 'normal', wordBreak: 'break-word', overflowWrap: 'anywhere' }}>{skill.name}</Text>
                      <Paragraph
                        type="secondary"
                        style={{ fontSize: 12, marginBottom: 0, minHeight: 40, lineHeight: '18px' }}
                        ellipsis={{ rows: 3, expandable: true, symbol: '展开' }}
                      >
                        {skill.description}
                      </Paragraph>
                      <Space style={{ width: '100%', marginTop: 'auto' }}>
                        {skillTab === 'my' ? (
                          <>
                            <Button
                              type="primary"
                              icon={<ThunderboltOutlined />}
                              onClick={() => handleUseSkill(skill)}
                              style={{ flex: 1 }}
                            >
                              使用
                            </Button>
                            <Popconfirm title="确定移除此技能吗？" onConfirm={() => handleRemoveMySkill(skill.id)} okText="确定" cancelText="取消">
                              <Button danger icon={<DeleteOutlined />} />
                            </Popconfirm>
                          </>
                        ) : (
                          <Space style={{ width: '100%' }}>
                            <Button
                              type={mySkills.find(s => s.id === skill.id) ? 'default' : 'primary'}
                              icon={<PlusOutlined />}
                              onClick={() => handleAddSkill(skill)}
                              style={{ flex: 1 }}
                              disabled={!!mySkills.find(s => s.id === skill.id)}
                            >
                              {mySkills.find(s => s.id === skill.id) ? '已添加' : '添加'}
                            </Button>
                            <Popconfirm
                              title="确定删除此技能吗？"
                              description="删除后将无法恢复，是否继续？"
                              onConfirm={() => handleDeleteHermesSkill(skill)}
                              okText="确认删除"
                              cancelText="取消"
                              okButtonProps={{ danger: true }}
                            >
                              <Button danger icon={<DeleteOutlined />} />
                            </Popconfirm>
                          </Space>
                        )}
                      </Space>
                    </div>
                  </Card>
                </Col>
              ))}
            </Row>
          ) : (
            <Empty
              description={
                skillTab === 'my'
                  ? (skillFilter === USER_UPLOADED_TAG
                      ? '我的技能中暂无自己上传的技能'
                      : '暂无我的技能，请从技能市场添加')
                  : skillFilter === USER_UPLOADED_TAG
                    ? '暂无我上传的技能，可点击右上角「导入」上传'
                    : hiddenSystemCount > 0
                      ? `已隐藏 ${hiddenSystemCount} 个系统默认技能，可打开「显示系统默认技能」查看`
                      : '没有找到匹配的技能'
              }
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              style={{ marginTop: 60 }}
            />
          )}
        </div>

        {/* 导入技能弹窗 */}
        <Modal
          title="导入本地技能"
          open={importModalOpen}
          onCancel={() => {
            setImportModalOpen(false);
            setImportSkillName('');
            setImportFileList([]);
          }}
          onOk={handleImportSkill}
          okText="安装"
          cancelText="取消"
          confirmLoading={importUploading}
          okButtonProps={{ disabled: !importSkillName.trim() || importFileList.length === 0 }}
        >
          <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
            <div>
              <Text strong style={{ display: 'block', marginBottom: 8 }}>技能名称</Text>
              <Input
                placeholder="请输入技能名称，如 my-custom-skill"
                value={importSkillName}
                onChange={(e) => setImportSkillName(e.target.value)}
                allowClear
              />
            </div>
            <div>
              <Text strong style={{ display: 'block', marginBottom: 8 }}>技能文件</Text>
              <Upload.Dragger
                accept=".md,.zip"
                maxCount={1}
                fileList={importFileList}
                beforeUpload={(file) => {
                  const isMd = file.name.toLowerCase().endsWith('.md');
                  const isZip = file.name.toLowerCase().endsWith('.zip');
                  if (!isMd && !isZip) {
                    message.error('仅支持上传 SKILL.md 文件或 .zip 技能包');
                    return Upload.LIST_IGNORE;
                  }
                  // 自动填充文件名（去除扩展名）到技能名称
                  const nameWithoutExt = file.name.replace(/\.(md|zip)$/i, '');
                  setImportSkillName(nameWithoutExt);
                  setImportFileList([file]);
                  // 标准文件名 SKILL.md 不建议直接当技能名（会显示成「SKILL」，按真实技能名搜索不到）：
                  // 读取文件内 frontmatter 的 name 作为默认名称，用户仍可手动修改。
                  if (isMd && /^skill(\.md)?$/i.test(nameWithoutExt)) {
                    const reader = new FileReader();
                    reader.onload = () => {
                      const text = String(reader.result || '').replace(/^\uFEFF/, '');
                      const fm = text.match(/^---\s*\r?\n([\s\S]*?)\r?\n---/);
                      const nameLine = fm && fm[1].match(/^name:\s*(.+)$/m);
                      const embeddedName = nameLine?.[1]?.trim().replace(/^['"]|['"]$/g, '');
                      if (embeddedName) setImportSkillName(embeddedName);
                    };
                    reader.readAsText(file);
                  }
                  return false;
                }}
                onRemove={() => {
                  setImportFileList([]);
                  setImportSkillName('');
                }}
              >
                <p className="ant-upload-drag-icon">
                  <InboxOutlined />
                </p>
                <p className="ant-upload-text">点击或拖拽上传 SKILL.md 或 .zip 技能包</p>
                <p className="ant-upload-hint">
                  单个 SKILL.md 文件将直接保存到技能目录；.zip 包将自动解压安装
                </p>
              </Upload.Dragger>
            </div>
          </div>
        </Modal>

        {/* 同名技能冲突提示弹窗 */}
        <Modal
          title="同名技能冲突"
          open={conflictModalOpen}
          onCancel={() => {
            setConflictModalOpen(false);
            setConflictFormData(null);
          }}
          footer={null}
          destroyOnClose
        >
          <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
            <div style={{ padding: '12px 16px', background: '#fff7e6', borderRadius: 8, border: '1px solid #ffd591' }}>
              <Text>
                技能 <Text strong>"{conflictSkillName}"</Text> 已经存在，请选择处理方式：
              </Text>
            </div>
            <Space direction="vertical" style={{ width: '100%' }}>
              <Button
                type="primary"
                block
                onClick={() => {
                  if (!conflictFormData) return;
                  conflictFormData.append('conflict_resolution', 'overwrite');
                  setConflictModalOpen(false);
                  setConflictFormData(null);
                  doUploadSkill(conflictFormData);
                }}
              >
                覆盖安装 — 清理旧文件后安装新文件
              </Button>
              <Button
                block
                onClick={() => {
                  if (!conflictFormData) return;
                  conflictFormData.append('conflict_resolution', 'rename');
                  setConflictModalOpen(false);
                  setConflictFormData(null);
                  doUploadSkill(conflictFormData);
                }}
              >
                新增版本 — 保留旧版本，自动递增版本号（如 v2、v3）
              </Button>
            </Space>
          </div>
        </Modal>
      </div>
    );
  };

  return (
    <div style={{ display: 'flex', gap: 16, height: 'calc(100vh - 96px)' }}>
      {/* 左侧面板 */}
      {leftCollapsed ? (
        <div style={{ width: 44, flexShrink: 0, display: 'flex', flexDirection: 'column', alignItems: 'center', paddingTop: 12, gap: 12 }}>
          <Tooltip title="展开侧边栏" placement="right">
            <Button type="text" icon={<MenuUnfoldOutlined />} onClick={() => setLeftCollapsed(false)} />
          </Tooltip>
        </div>
      ) : (
      <Card style={{ width: 280, flexShrink: 0, minHeight: 0, display: 'flex', flexDirection: 'column' }}
        styles={{ body: { padding: 0, flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}>
        <div style={{ padding: '12px 16px', borderBottom: '1px solid #f0f0f0' }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 8 }}>
            <Space>
              <Avatar icon={<UserOutlined />} size="small" style={{ background: '#1677ff' }} />
              <Text strong>{username}</Text>
              <Tooltip title="查看/管理我的画像">
                <Button type="text" size="small" icon={<ProfileOutlined />} onClick={handleOpenProfile} />
              </Tooltip>
            </Space>
            <Space size={4}>
              <Button type="primary" size="small" icon={<PlusOutlined />} onClick={() => { setRightPanelMode('chat'); createSession(undefined, true); }}>新建对话</Button>
              <Tooltip title="收起侧边栏">
                <Button type="text" size="small" icon={<MenuFoldOutlined />} onClick={() => setLeftCollapsed(true)} />
              </Tooltip>
            </Space>
          </div>
          <div style={{ display: 'flex', gap: 8 }}>
            <Button size="small" icon={<ToolOutlined />} onClick={handleOpenSkill} style={{ flex: 1 }} type={rightPanelMode === 'skill' ? 'primary' : 'default'}>技能</Button>
            <Button size="small" icon={<CalendarOutlined />} onClick={handleOpenSchedule} style={{ flex: 1 }} type={rightPanelMode === 'schedule' ? 'primary' : 'default'}>日程</Button>
            <Button size="small" icon={<ApiOutlined />} onClick={handleOpenApi} style={{ flex: 1 }} type={rightPanelMode === 'api' ? 'primary' : 'default'}>API详情</Button>
          </div>
        </div>

        <Divider style={{ margin: 0 }} />

        <div style={{ padding: '12px 16px', display: 'flex', alignItems: 'center', gap: 8, background: '#fafafa' }}>
          <HistoryOutlined style={{ color: '#666' }} />
          <Text strong style={{ fontSize: 14 }}>对话历史</Text>
        </div>

        <div style={{ flex: 1, minHeight: 0, overflow: 'auto', padding: '8px 0' }}>
          {sessions.length > 0 ? sessions.map(session => (
            <div key={session.id} onClick={() => { setActiveSessionId(session.id); setRightPanelMode('chat'); if (!(session as any)._messagesLoaded && session.messages.length === 0) loadSessionMessages(session.id); }}
              style={{ padding: '10px 16px', cursor: 'pointer', borderRadius: 6, background: activeSessionId === session.id ? '#f5f5f5' : 'transparent', display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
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
                  <Text ellipsis={{ tooltip: session.title }} style={{ fontSize: 13 }}>{session.title}</Text>
                )}
                <div style={{ marginTop: 2 }}><Text type="secondary" style={{ fontSize: 11 }}>{session.messages.length} 条消息</Text></div>
              </div>
              <Space size={0}>
                <Tooltip title="重命名">
                  <Button type="text" size="small" icon={<EditOutlined />} onClick={(e) => { e.stopPropagation(); startRename(session); }} />
                </Tooltip>
                <Tooltip title="删除">
                  <Button type="text" size="small" danger icon={<DeleteOutlined />} onClick={(e) => { e.stopPropagation(); deleteSession(session.id); }} />
                </Tooltip>
              </Space>
            </div>
          )) : <Empty description="暂无对话" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ marginTop: 40 }} />}
        </div>
      </Card>
      )}

      {/* 右侧面板 */}
      <Card style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', overflow: 'hidden' }}
        styles={{ body: { padding: 0, flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}
        title={rightPanelMode === 'chat' ? (
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', width: '100%' }}>
            <Space>
              <RobotOutlined style={{ color: '#1677ff' }} />
              <span>本体智能体</span>
              {hermesStatus === null && <Tag icon={<Spin size="small" />} color="default" style={{ fontSize: 11 }}>检测中...</Tag>}
              {hermesStatus?.available && <Tag icon={<CheckCircleOutlined />} color="success" style={{ fontSize: 11 }}>Hermes 已就绪</Tag>}
              {hermesStatus && !hermesStatus.available && <Tooltip title={hermesStatus?.error || '请检查模型配置'}><Tag icon={<CloseCircleOutlined />} color="error" style={{ fontSize: 11, cursor: 'help' }}>服务不可用</Tag></Tooltip>}
            </Space>
            <Tooltip title="清空对话">
              <Button type="text" size="small" icon={<ClearOutlined />} onClick={clearMessages} disabled={!activeSession?.messages.length} />
            </Tooltip>
          </div>
        ) : null}
      >
        {rightPanelMode === 'chat' && renderChatContent()}
        {rightPanelMode === 'schedule' && renderScheduleContent()}
        {rightPanelMode === 'skill' && renderSkillContent()}
        {rightPanelMode === 'api' && <ApiTokenPanel />}
      </Card>

      {/* 用户画像模态框 */}
      <Modal
        title={<Space><ProfileOutlined />我的画像</Space>}
        open={profileModalOpen}
        onCancel={() => setProfileModalOpen(false)}
        footer={[
          <Popconfirm key="clear" title="清空全部画像？此操作不可恢复" onConfirm={handleClearProfile} okText="清空" cancelText="取消">
            <Button danger disabled={!profileData?.preferences?.length && !Object.keys(profileData?.top_ontologies || {}).length}>清空画像</Button>
          </Popconfirm>,
          <Button key="close" type="primary" onClick={() => setProfileModalOpen(false)}>关闭</Button>,
        ]}
        width={880}
      >
        <Spin spinning={profileLoading}>
          {!profileData ? (
            <Empty description="暂无画像" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ margin: '24px 0' }} />
          ) : (
            <>
              <Table
                size="small"
                rowKey={(r: any) => `${r.type}:${r.subject}`}
                dataSource={profileData.preferences || []}
                pagination={false}
                locale={{ emptyText: '暂无画像偏好（多轮对话中会自动萃取累积）' }}
                columns={[
                  { title: '主题', dataIndex: 'subject', ellipsis: true },
                  {
                    title: '画像内容', dataIndex: 'value', width: 260,
                    render: (v: any) => v ? (
                      <Tooltip title={String(v)}>
                        <span style={{ display: 'inline-block', maxWidth: '100%', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{String(v)}</span>
                      </Tooltip>
                    ) : <Text type="secondary">-</Text>,
                  },
                  { title: '类型', dataIndex: 'type', width: 80, render: (t: string) => ({ preference: <Tag color="blue">偏好</Tag>, user_fact: <Tag color="green">用户事实</Tag>, goal: <Tag color="purple">目标</Tag> } as any)[t] || <Tag>事实</Tag> },
                  { title: '置信度', dataIndex: 'confidence', width: 84, render: (c: any) => c == null ? '-' : `${(Number(c) * 100).toFixed(0)}%` },
                  { title: '出现', dataIndex: 'count', width: 56 },
                  {
                    title: '冲突', dataIndex: 'conflicts', width: 56,
                    render: (cs: any) => {
                      const list = Array.isArray(cs) ? cs.filter(Boolean) : [];
                      if (!list.length) return <Text type="secondary">无</Text>;
                      const tip = list.map((c: any) => `被覆盖「${c.value}」（置信度 ${c.confidence != null ? `${(Number(c.confidence) * 100).toFixed(0)}%` : '-'}）`).join('；');
                      return (
                        <Tooltip title={`同一主题后来萃取出不同值：${tip}`}>
                          <Tag color="orange">{list.length} 条</Tag>
                        </Tooltip>
                      );
                    },
                  },
                  {
                    title: '操作', width: 104,
                    render: (_: any, r: any) => (
                      <Space size={0}>
                        <Tooltip title="修改画像内容">
                          <Button type="text" size="small" icon={<EditOutlined />} onClick={() => handleOpenEditPref(r)} />
                        </Tooltip>
                        <Popconfirm title="删除此条画像？" onConfirm={() => handleDeleteProfilePreference(r.subject)} okText="删除" cancelText="取消">
                          <Button type="text" size="small" danger icon={<DeleteOutlined />} />
                        </Popconfirm>
                      </Space>
                    ),
                  },
                ]}
              />
              {Object.keys(profileData.top_ontologies || {}).length > 0 && <Divider style={{ margin: '12px 0' }} />}
              {Object.keys(profileData.top_ontologies || {}).length > 0 && (
                <Space wrap>
                  <Text type="secondary">常用本体：</Text>
                  {Object.entries(profileData.top_ontologies || {}).sort((a: any, b: any) => b[1] - a[1]).map(([oid, cnt]: any) => (
                    <Tag key={oid} color="geekblue">{oid}（{cnt}次）</Tag>
                  ))}
                </Space>
              )}
            </>
          )}
        </Spin>
      </Modal>

      {/* 编辑画像内容模态框 */}
      <Modal
        title="修改画像内容"
        open={!!editPref}
        onCancel={() => setEditPref(null)}
        onOk={handleSaveProfilePreference}
        okText="保存"
        cancelText="取消"
        width={520}
      >
        <Form layout="vertical" style={{ marginTop: 8 }}>
          <Form.Item label="主题">
            <Input value={editPref?.subject ?? ''} disabled />
          </Form.Item>
          <Form.Item label="画像内容">
            <Input.TextArea
              rows={3}
              value={editPrefValue}
              onChange={(e) => setEditPrefValue(e.target.value)}
              placeholder="输入画像内容"
            />
          </Form.Item>
        </Form>
      </Modal>

      {/* 新建/编辑日程模态框 */}
      <Modal
        title={<Space><CalendarOutlined />{editingTask ? '编辑日程' : '新建日程'}</Space>}
        open={scheduleModalOpen}
        onCancel={() => setScheduleModalOpen(false)}
        onOk={handleSaveSchedule}
        confirmLoading={scheduleSaving}
        okText="保存"
        cancelText="取消"
        width={550}
      >
        <Form form={scheduleForm} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item name="name" label="任务名称" rules={[{ required: true, message: '请输入任务名称' }]}>
            <Input placeholder="请输入任务名称，如：每日数据同步" />
          </Form.Item>

          <Form.Item name="command" label="任务详情" extra="示例：每天早上9点自动从数据源同步最新的产品数据，并更新本体知识库中的产品实体和关系。">
            <Input.TextArea rows={4} placeholder="请描述任务的具体内容和目标，如：同步数据、更新本体、生成报告等..." />
          </Form.Item>

          <Form.Item label="本体知识库" extra="任务执行时使用的本体知识库（与聊天区选择相互独立，留空则不限定）。">
            <Select
              mode="multiple"
              showSearch
              optionFilterProp="label"
              allowClear
              placeholder="请选择本体知识库（可多选，留空不限）"
              value={scheduleOntologyIds}
              onChange={setScheduleOntologyIds}
              disabled={ontologies.length === 0}
              notFoundContent="暂无已加载的本体知识库"
              options={ontologies.slice().sort((a, b) => String(a.name || '').localeCompare(String(b.name || ''))).map(o => ({
                value: o.id,
                label: o.name,
              }))}
            />
          </Form.Item>

          <Form.Item
            name="model"
            label="执行模型"
            rules={[{ required: true, message: '请选择执行模型' }]}
            extra="定时任务由服务端调度执行时使用的模型（与聊天区所选模型相互独立）。"
          >
            <Select
              showSearch
              optionFilterProp="label"
              placeholder="请选择执行模型"
              options={activeProviders.flatMap(p =>
                (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                  value: `${p.id}::${m.modelId}`,
                  label: `${m.name} · ${p.name}`,
                }))
              ).sort((a, b) => a.label.localeCompare(b.label))}
            />
          </Form.Item>

          <Form.Item name="webhookUrl" label="结果推送地址（Webhook）" extra="任务执行完成后，后端会把执行结果 POST 到该地址，留空则不推送。">
            <Input placeholder="https://your-server.com/webhook" />
          </Form.Item>

          <Form.Item name="executionCount" label="执行次数" rules={[{ required: true }]} initialValue="multiple">
            <Select options={[
              { value: 'multiple', label: '多次' },
              { value: 'single', label: '单次' },
            ]} />
          </Form.Item>

          {executionCount === 'multiple' && (
            <>
              <Form.Item name="frequency" label="执行规则" rules={[{ required: true }]} initialValue="daily">
                <Select options={[
                  { value: 'hourly', label: '每小时' },
                  { value: 'daily', label: '每天' },
                  { value: 'weekly', label: '每周' },
                  { value: 'monthly', label: '每月' },
                ]} />
              </Form.Item>

              {frequency === 'hourly' && (
                <Form.Item label="执行规则" required>
                  <Space>
                    <Text>每隔</Text>
                    <Form.Item name="hourInterval" noStyle rules={[{ required: true, message: '请输入小时数' }]}>
                      <InputNumber min={1} max={24} style={{ width: 80 }} placeholder="1" />
                    </Form.Item>
                    <Text>小时执行一次</Text>
                  </Space>
                </Form.Item>
              )}

              {frequency === 'daily' && (
                <Form.Item label="执行规则">
                  <Text type="secondary">每天执行一次</Text>
                </Form.Item>
              )}

              {frequency === 'weekly' && (
                <Form.Item label="执行规则" required>
                  <Space>
                    <Text>每</Text>
                    <Form.Item name="weeklyDay" noStyle rules={[{ required: true, message: '请选择星期几' }]}>
                      <Select style={{ width: 100 }} options={WEEKDAY_OPTIONS} placeholder="选择" />
                    </Form.Item>
                    <Text>执行一次</Text>
                  </Space>
                </Form.Item>
              )}

              {frequency === 'monthly' && (
                <Form.Item label="执行规则" required>
                  <Space>
                    <Text>每月</Text>
                    <Form.Item name="monthlyDay" noStyle rules={[{ required: true, message: '请选择日期' }]}>
                      <Select style={{ width: 100 }} options={MONTHLY_DAY_OPTIONS} placeholder="选择" />
                    </Form.Item>
                    <Text>执行一次</Text>
                  </Space>
                </Form.Item>
              )}

              <Form.Item name="executionTime" label="执行时间" rules={[{ required: true, message: '请选择执行时间' }]}>
                <TimePicker format="HH:mm" style={{ width: '100%' }} placeholder="选择执行时间" />
              </Form.Item>
            </>
          )}

          {executionCount === 'single' && (
            <Form.Item name="executionTime" label="执行时间" rules={[{ required: true, message: '请选择执行时间' }]}>
              <TimePicker format="HH:mm" style={{ width: '100%' }} placeholder="选择执行时间" />
            </Form.Item>
          )}
        </Form>
      </Modal>
    </div>
  );
}
