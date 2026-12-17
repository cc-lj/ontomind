import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  Button, Input, Select, TreeSelect, Space, Empty, Modal, List, Typography, Segmented,
  Spin, Tooltip, Divider, Tag, Alert, message,
} from 'antd';
import {
  SendOutlined, StopOutlined, DownloadOutlined, FolderOpenOutlined,
  ClearOutlined, EditOutlined, EyeOutlined, RobotOutlined, UserOutlined,
  PaperClipOutlined, HistoryOutlined, DeleteOutlined, PlusOutlined, ProfileOutlined,
  MenuFoldOutlined, MenuUnfoldOutlined, FullscreenOutlined, FullscreenExitOutlined,
  DiffOutlined,
} from '@ant-design/icons';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import rehypeRaw from 'rehype-raw';
import rehypeHighlight from 'rehype-highlight';
import { getToken, getUsername } from '@/utils/auth';
import { getProviderList } from '@/api/model';
import { firstChatModelKey, isEmbeddingModel } from '@/utils/model';
import { uploadFile, listFolders, listAllCompletedFiles, downloadFileBlob, type FolderRecord, type FileUploadRecord } from '@/api/fileUpload';
import { listSessions, createSession as apiCreateSession, deleteSession as apiDeleteSession, getMessages, appendMessages, updateSession as apiUpdateSession, type ChatSessionDto, type ChatMessageDto } from '@/api/chatSession';
import ProfileModal from './ProfileModal';
import { createStream, updateStream, subscribeStream, getStreamState, cancelStream, completeStream, loadStreamBuffer, type StreamState } from '@/services/streamManager';
import { useChatQueue } from '@/hooks/useChatQueue';
import QueuePanel from '@/components/QueuePanel';
import QueueStatusBar from '@/components/QueueStatusBar';

const { Text } = Typography;
const { TextArea } = Input;

const AGENT_API_BASE = '/ontomind/dots';

/** dots 交互式建模的会话类型（区别于本体智能体的 hermes，历史记录独立管理） */
const CHAT_TYPE = 'ontomind_dots';
/** 记忆隔离命名空间：交互式建模 chat 的画像/长期记忆与主动值守、本体智能体隔离 */
const MEMORY_SCOPE = 'modeling';

/** 主聊天窗口渐进加载每页条数：向上滚动按游标逐页拉取更早历史，避免一次加载撑爆浏览器 */
const PAGE_SIZE = 50;
/** 主会话保留条数：前端同步截断，防止长会话消息状态/上传 payload 无界累积 OOM（更早消息仍在 DB，可向上滚动渐进加载） */
const KEEP_LIMIT = 200;

// 本体建模人设：仅在会话首条消息注入，后续轮次靠 hermes session 记忆延续
// 维度对齐 file-to-ontology-md-system-prompt.txt，主动引导用户补齐「完整」本体建模所需的所有要素
const MODELING_PERSONA =
  '你是 OntoMind 平台的本体建模助手，负责引导用户完成一份「完整」的本体建模 Markdown 文档。'
  + '请主动、循序渐进地引导用户补齐建模所需的所有维度，并在每轮对话中主动提醒用户当前还缺哪些维度，避免只产出零散的类清单。'
  + '一份完整的本体建模 Markdown 必须覆盖以下维度（缺一不可）：\n'
  + '1. 本体要素清单：类（Class，需含中文名与业务含义）、对象属性（类与类之间的关联关系，含定义域/值域）、'
  + '数据属性（每个类携带的字段）、子类关系（继承层次）、约束（数值区间/枚举/长度/必填等硬约束）。\n'
  + '2. 数据属性详细说明：为每个类单独列一张表，字段包含「字段名（技术标识）/ 中文名称 / 数据类型 / 取值范围 / 使用场景」。\n'
  + '3. 业务规则：用 IF...THEN... 自然语言表达，逐条列出、不得合并，并尽量标注规则出处。\n'
  + '4. SHACL 业务约束：把数值区间/枚举/长度/必填/正则/数据类型等硬约束逐条结构化列出。\n'
  + '交互要求：全程使用中文、Markdown 格式、层次清晰；当用户提供的信息不完整时，主动追问缺失维度'
  + '（例如「还缺对象属性 / 数据属性表 / 约束」）；最终文档末尾附一句完整性自检说明。产出的 MD 可直接作为建模说明文档保存。'
  + '注意：你的最终回答必须严格遵循下方「结构化增量补丁」输出协议，不要直接输出整篇 Markdown。';

/** 结构化增量补丁协议：每轮都注入，要求模型只输出 JSON 补丁，由前端解析后增量合入右侧目标文档 */
const PATCH_INSTRUCTION =
  '【输出协议：结构化增量补丁】\n'
  + '你必须只输出一个 JSON 对象，不要用 Markdown 代码块围栏包裹、不要任何多余文字、不要调用任何工具、不要生成/保存任何文件。JSON 结构如下：\n'
  + '{"summary":"用一句中文概述本轮对目标文档的改动","operations":[...]}\n'
  + 'operations 是一个数组，每项形如 {"op":"append|insert_after|insert_before|replace|delete","anchor":"标题行原文","text":"Markdown 正文"}：\n'
  + '  - op=replace：首选。把 anchor 标题对应的章节原位替换为 text；text 必须含该章节的标题行 + 修改后的完整内容，其中未改动的行要逐字保留原文。\n'
  + '  - op=insert_after / insert_before：仅当需要新增某小节或新内容时使用，把 text 插入到 anchor 章节之后 / 之前。\n'
  + '  - op=delete：删除 anchor 标题对应的章节（无需 text）。\n'
  + '  - op=append：仅在目标文档为空、需要一次性生成全文时使用。\n'
  + 'anchor 必须是当前目标文档中真实存在的标题行原文（不含 # 号）；text 的换行符转义为 \\n；多个 operations 按数组顺序依次应用。\n'
  + '【硬性要求：精确增量、禁止重复】\n'
  + '1. 只改用户要求的部分，其余内容一字不动；未改动内容禁止重新输出、禁止改写、禁止省略。\n'
  + '2. 尽量在现有章节内原位修改（用 replace），不要为同一主题新建重复章节；只有当用户明确要求「新增章节 / 新增一节 / 新主题」时才用 insert/append 新建章节。\n'
  + '3. 新增类→改「#### 类」列表；新增个体→改「#### 个体」列表；新增/改属性→改「#### 数据属性 / 对象属性」；新增/改规则→改「#### 规则X」或对应「### 3.x」章节；用最具体（最深）的标题做 anchor。\n'
  + '4. 禁止输出与目标文档中已有章节标题相同或内容重复的新章节；也不要创建「修订记录」章节（由系统自动维护）；若目标内容已存在且无需改动，operations 给空数组 []。\n'
  + '5. replace 的 anchor 若带编号（如「3.1 本体要素清单」），text 中的标题行也保留同一编号，避免编号漂移。\n'
  + 'summary 用一句中文概述本轮改动，供界面左侧摘要展示。';

/** 参考文件内容作为上下文时的最大字符数，防止超大文件撑爆请求体 */
const FILE_CONTEXT_MAX_CHARS = 30000;

/** 目标文档（右侧本体建模 MD）作为上下文时的最大字符数 */
const TARGET_DOC_MAX_CHARS = 40000;

/** 引导语句：提示用户可基于对话完成的能力（点击填充输入框，回车发送） */
const GUIDE_PROMPTS: { label: string; prompt: string }[] = [
  {
    label: '从零生成',
    prompt: '帮我为「供应商管理」领域生成一份完整的本体建模 Markdown（含类、对象/数据属性、业务规则、SHACL 约束）',
  },
  {
    label: '增量优化',
    prompt: '请基于我已选择的参考文件，做增量本体建模优化（在已有基础上补齐/修正，而非从零重写）',
  },
  {
    label: '完整性检查',
    prompt: '请检查我当前的本体建模 Markdown，指出缺失的维度（类/属性/约束/规则）并帮我补全',
  },
  {
    label: '补数据属性表',
    prompt: '请为每个类补全「数据属性详细说明」表：字段名 / 中文名称 / 数据类型 / 取值范围 / 使用场景',
  },
  {
    label: '补 SHACL 约束',
    prompt: '请把文档中的硬约束（数值区间/枚举/长度/必填/正则）逐条整理成 SHACL 业务约束',
  },
];

interface ChatMessage {
  id: string;
  /** 稳定幂等键：新消息=客户端 uid，落库后=后端 metadata.clientId，用于 upsert 去重 */
  clientId?: string;
  role: 'user' | 'assistant';
  content: string;
  thinkingContent?: string;
  status: 'thinking' | 'streaming' | 'done' | 'error' | 'cancelled';
  generatedFiles?: { name: string; path: string; size: number; content_type?: string }[];
  /** 结构化补丁的摘要（左侧气泡只展示这一句，右侧展示合入后的完整文档） */
  summary?: string;
  /** 消息时间（ISO 字符串，落库后用于每条记录下方展示年月日+精确到秒） */
  ts?: string;
}

interface ModelOption {
  value: string;
  label: string;
}

const uid = (): string => `m_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;

/** 把后端消息 DTO 映射为前端 ChatMessage（读 metadata 还原 thinking/generatedFiles/summary/ts/clientId） */
const mapMessageDto = (m: ChatMessageDto): ChatMessage => {
  let meta: any = {};
  try { if (m.metadataJson) meta = JSON.parse(m.metadataJson); } catch { /* ignore */ }
  return {
    id: m.id || uid(),
    clientId: meta.clientId || m.id,
    role: (m.role === 'user' ? 'user' : 'assistant'),
    content: m.content,
    thinkingContent: meta.thinkingContent,
    status: (meta.status as ChatMessage['status']) || 'done',
    generatedFiles: meta.generatedFiles || undefined,
    summary: meta.summary || undefined,
    ts: meta.ts || m.createdAt,
  };
};

/** 用户文件夹命名空间（tenantId 前缀）。特殊字符用户名的 sanitize，保证可作路径前缀。 */
const getUserNamespace = (): string => {
  const u = (getUsername() || 'default').trim();
  return u.replace(/[\/\\\s]/g, '_');
};

/** 系统自动生成（非用户上传）的文件夹前缀：agent 聊天产物 / 技能文件 / 决策归档。
 *  参考文件与目标文档下拉框剔除它们，避免全量渲染拖慢 + 污染选择列表；Dots 建模结果（用户自己的产物）保留。 */
const SYSTEM_FILE_FOLDERS = ['/agent-chat/', '/agent-skills/', '/决策归档'];
const isUserFile = (f: FileUploadRecord): boolean =>
  !SYSTEM_FILE_FOLDERS.some((p) => (f.tenantId || '').startsWith(p));

const defaultFilename = (): string => {
  const d = new Date();
  const pad = (n: number) => String(n).padStart(2, '0');
  return `本体建模_${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}_${pad(d.getHours())}${pad(d.getMinutes())}.md`;
};

const formatFileSize = (bytes?: number): string => {
  if (!bytes || bytes <= 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB'];
  let i = 0;
  let v = bytes;
  while (v >= 1024 && i < units.length - 1) { v /= 1024; i++; }
  return `${v.toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
};

const formatTime = (iso?: string): string => {
  if (!iso) return '—';
  const d = new Date(iso);
  if (isNaN(d.getTime())) return '—';
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

/** 年月日 + 精确到秒（如 2026-10-13 22:15:33） */
const formatTimestamp = (ts?: string): string => {
  if (!ts) return '';
  const d = new Date(ts);
  if (isNaN(d.getTime())) return '';
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
};

/** 从模型输出中提取第一个平衡的 JSON 对象（容忍模型在 JSON 前后多输出文字或围栏） */
const extractJsonObject = (text: string): string | null => {
  if (!text) return null;
  let t = text.trim();
  const fence = t.match(/```(?:json)?\s*([\s\S]*?)```/i);
  if (fence) t = fence[1].trim();
  const start = t.indexOf('{');
  if (start < 0) return null;
  let depth = 0;
  let inStr = false;
  let esc = false;
  for (let i = start; i < t.length; i++) {
    const c = t[i];
    if (inStr) {
      if (esc) esc = false;
      else if (c === '\\') esc = true;
      else if (c === '"') inStr = false;
      continue;
    }
    if (c === '"') inStr = true;
    else if (c === '{') depth++;
    else if (c === '}') { depth--; if (depth === 0) return t.slice(start, i + 1); }
  }
  return null;
};

interface PatchOp { op: string; anchor?: string; text?: string; }
interface PatchResult { summary?: string; operations?: PatchOp[]; }

/** 解析模型输出为结构化补丁；失败返回 null（回退为普通 Markdown 展示） */
const parsePatch = (text: string): PatchResult | null => {
  const json = extractJsonObject(text);
  if (!json) return null;
  try {
    const obj = JSON.parse(json);
    if (obj && typeof obj === 'object') {
      return {
        summary: typeof obj.summary === 'string' ? obj.summary : undefined,
        operations: Array.isArray(obj.operations) ? obj.operations : undefined,
      };
    }
    return null;
  } catch { return null; }
};

/** 按标题行切分 Markdown，返回每个章节的标题、层级与起止行号（标题文本不含 # 号）。
 *  层级感知：一个标题的章节范围向下延伸到下一个「同级或更浅」的标题之前，子标题（更深的 #）不打断父章节。
 *  这样 replace/delete 对「### 3.1」这类父标题操作时，能整体覆盖其下「#### 类/个体/…」子标题，
 *  避免只替换标题行、旧子章节残留导致内容重复。 */
const splitSections = (md: string): { heading: string; level: number; start: number; end: number }[] => {
  const lines = md.split('\n');
  const headings: { heading: string; level: number; line: number }[] = [];
  for (let idx = 0; idx < lines.length; idx++) {
    const m = lines[idx].match(/^(#{1,6})\s+(.*)$/);
    if (m) headings.push({ heading: m[2].trim(), level: m[1].length, line: idx });
  }
  return headings.map((h, i) => {
    let end = lines.length - 1;
    for (let j = i + 1; j < headings.length; j++) {
      if (headings[j].level <= h.level) { end = headings[j].line - 1; break; }
    }
    return { heading: h.heading, level: h.level, start: h.line, end };
  });
};

/** 去掉标题开头的章节编号前缀（如「3.1 」「3.2.1 」「1、」等），用于 anchor 与标题的归一化比较 */
const stripHeadingNumber = (s: string): string =>
  s.replace(/^(?:\d+(?:\.\d+)*[\s.、．\-–]*)+/, '').trim();

/** 在章节列表中定位 anchor：精确匹配 → 去编号前缀精确匹配 → 标题以 anchor 结尾的后缀匹配 → 包含匹配。
 *  先去编号再比较，可处理模型带/不带「3.2 」这类编号前缀；后缀匹配排在包含匹配之前，
 *  避免「数据属性详细说明」被更短的「数据属性」子标题抢先误命中。 */
const findSection = (
  sections: ReturnType<typeof splitSections>,
  anchor: string,
): ReturnType<typeof splitSections>[number] | undefined => {
  const a = anchor.trim();
  if (!a) return undefined;
  const exact = sections.find(s => s.heading === a);
  if (exact) return exact;
  const aNorm = stripHeadingNumber(a);
  if (aNorm) {
    const norm = sections.find(s => stripHeadingNumber(s.heading) === aNorm);
    if (norm) return norm;
    const suffix = sections
      .filter(s => s.heading.endsWith(aNorm))
      .sort((x, y) => y.heading.length - x.heading.length)[0];
    if (suffix) return suffix;
  }
  return sections.find(s => s.heading.includes(a) || a.includes(s.heading));
};

/** 修订记录段标题（文档末尾，由前端确定性维护，LLM 不可见/不可改，避免模型改写造成重复或丢失） */
const REVISION_HEADING = '修订记录';

interface RevisionEntry { time: string; author: string; reason: string; }

/** 定位文档中「修订记录」标题行，找不到返回 -1。
 *  取「最后一个」匹配：前端维护的修订段永远追加在文末，若用户正文里另有一个「修订记录」章节，
 *  取末次可确保只剥掉系统维护的那段，不误伤用户正文。 */
const findRevisionHeadingLine = (md: string): number => {
  const lines = md.split('\n');
  let found = -1;
  for (let i = 0; i < lines.length; i++) {
    const m = lines[i].match(/^#{1,6}\s+(.*)$/);
    if (m && m[1].trim() === REVISION_HEADING) found = i;
  }
  return found;
};

/** 从文档末尾拆出修订记录段：body 为正文（不含修订记录），entries 为已解析的历史条目 */
const splitRevision = (md: string): { body: string; entries: RevisionEntry[] } => {
  const lines = md.split('\n');
  const idx = findRevisionHeadingLine(md);
  if (idx < 0) return { body: md, entries: [] };
  const body = lines.slice(0, idx).join('\n').replace(/\n+$/, '');
  const entries: RevisionEntry[] = [];
  for (const line of lines.slice(idx + 1)) {
    const t = line.trim();
    if (!t.startsWith('|')) continue;
    const cells = t.replace(/^\|/, '').replace(/\|$/, '').split('|').map(c => c.trim());
    if (cells.length < 3) continue;
    const [time, author, ...reasonParts] = cells;
    // 跳过表头「日期」与分隔行「---」
    if (time === '日期' || /^-{3,}$/.test(time)) continue;
    entries.push({ time, author, reason: reasonParts.join('|') });
  }
  return { body, entries };
};

/** 渲染修订记录段（最新一条在最上） */
const buildRevisionSection = (entries: RevisionEntry[]): string => {
  const rows = entries.map(e => `| ${e.time} | ${e.author} | ${e.reason} |`).join('\n');
  return `## ${REVISION_HEADING}\n\n| 日期 | 作者 | 修改原因 |\n| --- | --- | --- |\n${rows}`;
};

/** 追加一条修订记录并重建文档末尾的修订记录段 */
const appendRevision = (md: string, entry: RevisionEntry): string => {
  const { body, entries } = splitRevision(md);
  const section = buildRevisionSection([entry, ...entries]);
  return body ? `${body}\n\n${section}` : section;
};

const applyOne = (md: string, op: PatchOp): string => {
  const text = op.text ?? '';
  if (op.op === 'append') {
    const base = md.replace(/\n+$/, '');
    if (!base) return text;
    return base + '\n' + text;
  }
  const anchor = (op.anchor || '').trim();
  if (!anchor) return md;
  const lines = md.split('\n');
  const sections = splitSections(md);
  const sec = findSection(sections, anchor);
  if (!sec) {
    // 找不到锚点：降级为追加/前置，保证不丢内容
    return op.op === 'insert_before'
      ? text + '\n' + md.replace(/^\n+/, '')
      : md.replace(/\n+$/, '') + '\n' + text;
  }
  switch (op.op) {
    case 'delete':
      lines.splice(sec.start, sec.end - sec.start + 1);
      return lines.join('\n');
    case 'replace':
      lines.splice(sec.start, sec.end - sec.start + 1, ...text.split('\n'));
      return lines.join('\n');
    case 'insert_after':
      lines.splice(sec.end + 1, 0, ...text.split('\n'));
      return lines.join('\n');
    case 'insert_before':
      lines.splice(sec.start, 0, ...text.split('\n'));
      return lines.join('\n');
    default:
      return md;
  }
};

/** 依次应用结构化补丁操作，返回合入后的完整 Markdown */
const applyOperations = (md: string, ops: PatchOp[]): string => {
  let result = md;
  for (const op of ops || []) result = applyOne(result, op);
  return result;
};

type DiffLineType = 'same' | 'add' | 'del' | 'mod-old' | 'mod-new';
interface MdDiffLine { type: DiffLineType; text: string; }

/** 逐行底色样式：新增绿、删除红、修改黄（修改/删除的旧行加删除线） */
const DIFF_LINE_STYLE: Record<DiffLineType, { bg: string; border: string; strike: boolean }> = {
  same: { bg: 'transparent', border: 'transparent', strike: false },
  add: { bg: '#e6ffec', border: '#2da44e', strike: false },
  del: { bg: '#ffebe9', border: '#cf222e', strike: true },
  'mod-old': { bg: '#fff8c5', border: '#d4a72c', strike: true },
  'mod-new': { bg: '#fff8c5', border: '#d4a72c', strike: false },
};

/** 行级 LCS diff（文档过大时降级为空数组，跳过标色） */
const computeRawDiff = (before: string, after: string): { type: 'same' | 'add' | 'del'; text: string }[] => {
  const a = before.split('\n');
  const b = after.split('\n');
  const n = a.length, m = b.length;
  if (n > 2000 || m > 2000) return [];
  const dp: number[][] = Array.from({ length: n + 1 }, () => new Array(m + 1).fill(0));
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      dp[i][j] = a[i] === b[j] ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
    }
  }
  const out: { type: 'same' | 'add' | 'del'; text: string }[] = [];
  let i = 0, j = 0;
  while (i < n && j < m) {
    if (a[i] === b[j]) { out.push({ type: 'same', text: a[i] }); i++; j++; }
    else if (dp[i + 1][j] >= dp[i][j + 1]) { out.push({ type: 'del', text: a[i] }); i++; }
    else { out.push({ type: 'add', text: b[j] }); j++; }
  }
  while (i < n) { out.push({ type: 'del', text: a[i] }); i++; }
  while (j < m) { out.push({ type: 'add', text: b[j] }); j++; }
  return out;
};

/** 把行级 diff 转成带「修改」语义的行列表：同一变更块内既有删除又有新增即视为修改 */
const buildDiffLines = (raw: { type: 'same' | 'add' | 'del'; text: string }[]): MdDiffLine[] => {
  const out: MdDiffLine[] = [];
  let i = 0;
  while (i < raw.length) {
    if (raw[i].type === 'same') {
      out.push({ type: 'same', text: raw[i].text });
      i++;
      continue;
    }
    const run: { type: 'add' | 'del'; text: string }[] = [];
    while (i < raw.length && raw[i].type !== 'same') { run.push({ type: raw[i].type as 'add' | 'del', text: raw[i].text }); i++; }
    const hasDel = run.some(r => r.type === 'del');
    const hasAdd = run.some(r => r.type === 'add');
    for (const r of run) {
      out.push(r.type === 'del'
        ? { type: hasAdd ? 'mod-old' : 'del', text: r.text }
        : { type: hasDel ? 'mod-new' : 'add', text: r.text });
    }
  }
  return out;
};

const ModelingTab: React.FC = () => {
  const ns = getUserNamespace();
  // Dots 建模结果统一保存到 MinIO 根目录下的「Dots/<用户名>」文件夹（按用户隔离，且在非结构化数据管理可见）
  const dotsBase = `/Dots/${ns}`;
  const storageKey = `ontomind_dots_modeling_${ns}`;

  // 模型选择
  const [modelOptions, setModelOptions] = useState<ModelOption[]>([]);
  const [modelKey, setModelKey] = useState<string>('');

  // 会话状态
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [input, setInput] = useState('');
  const [sessionId, setSessionId] = useState<string | null>(null);

  // MD 预览
  const [mdContent, setMdContent] = useState('');
  const [mdMode, setMdMode] = useState<'preview' | 'diff' | 'edit'>('preview');
  // 最近一轮补丁的行级改动（新增/修改/删除），用于「改动」视图逐行底色标识
  const [mdDiff, setMdDiff] = useState<MdDiffLine[] | null>(null);

  // 保存到文件夹
  const [saveVisible, setSaveVisible] = useState(false);
  const [folders, setFolders] = useState<FolderRecord[]>([]);
  const [foldersLoading, setFoldersLoading] = useState(false);
  const [selectedPrefix, setSelectedPrefix] = useState<string>('');
  const [subfolder, setSubfolder] = useState('');
  const [targetFilename, setTargetFilename] = useState(defaultFilename());
  const [saving, setSaving] = useState(false);

  // 历史记录（后端会话管理，chatType=ontomind_dots，按用户隔离）
  const [dbSessionId, setDbSessionId] = useState<string | null>(null);
  const [historyVisible, setHistoryVisible] = useState(false);
  const [sessionList, setSessionList] = useState<ChatSessionDto[]>([]);
  const [historyLoading, setHistoryLoading] = useState(false);
  // 我的画像（与主动值守一致：小图标触发弹窗，不再占用独立面板）
  const [profileOpen, setProfileOpen] = useState(false);
  // 对话面板折叠（折叠后 MD 预览向右侧铺开）
  const [chatCollapsed, setChatCollapsed] = useState(false);
  // 平铺：对话面板铺满右侧整个页面（隐藏 MD 预览），再次点击还原到当前宽度
  const [chatFull, setChatFull] = useState(false);
  // 参考文件（多选文件作为上下文，用于增量本体建模优化）
  const [fileList, setFileList] = useState<FileUploadRecord[]>([]);
  const [selectedFiles, setSelectedFiles] = useState<{ record: FileUploadRecord; content: string }[]>([]);
  // 目标文档：右侧面板要修改的本体建模 Markdown（可从平台已有 .md 文件载入，或新建空白）
  const [targetDocId, setTargetDocId] = useState<string | null>(null);

  const taskIdRef = useRef<string | null>(null);
  const sessionRef = useRef<string | null>(null);
  const messagesRef = useRef<ChatMessage[]>([]);
  const mdRef = useRef('');
  const dbSessionIdRef = useRef<string | null>(null);
  const persistRef = useRef('');
  const scrollRef = useRef<HTMLDivElement>(null);
  // 向上滚动渐进加载更早历史
  const [hasMore, setHasMore] = useState(false);
  const loadingOlderRef = useRef(false);
  const scrollHeightBeforeRef = useRef(0);
  const pendingScrollRestoreRef = useRef(false);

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
      summary: state.summary,
      generatedFiles: state.generatedFiles,
    } : m));
    // 合入完成时同步右侧目标文档（SPA 切页后 remount 也能恢复最新 MD；仅在实际合入时非空）
    if (state.status === 'done' && state.mdContent) {
      setMdContent(state.mdContent);
      mdRef.current = state.mdContent;
    }
  }, []);

  // 订阅当前 db 会话的活跃流（dbSessionId 变化时重新订阅）
  useEffect(() => {
    if (!dbSessionId) return;
    return subscribeStream(dbSessionId, handleStreamState);
  }, [dbSessionId, handleStreamState]);

  // 从 localStorage 恢复（按用户隔离）
  useEffect(() => {
    try {
      const raw = localStorage.getItem(storageKey);
      if (raw) {
        const saved = JSON.parse(raw);
        if (Array.isArray(saved.messages)) {
          // F5 刷新导致流中断：把残留的 thinking/streaming 助手消息标记为已停止，避免卡在「思考中」
          const normalized = saved.messages.map((m: ChatMessage) =>
            m.role === 'assistant' && (m.status === 'thinking' || m.status === 'streaming')
              ? { ...m, status: 'cancelled' as const, content: m.content || '（生成已停止）' }
              : m
          );
          setMessages(normalized);
        }
        if (typeof saved.mdContent === 'string') setMdContent(saved.mdContent);
        if (typeof saved.sessionId === 'string') {
          setSessionId(saved.sessionId);
          sessionRef.current = saved.sessionId;
        }
        if (typeof saved.dbSessionId === 'string') {
          setDbSessionId(saved.dbSessionId);
          dbSessionIdRef.current = saved.dbSessionId;
        }
      }
    } catch { /* ignore */ }
  }, [storageKey]);

  useEffect(() => { messagesRef.current = messages; }, [messages]);
  useEffect(() => { mdRef.current = mdContent; }, [mdContent]);

  // 持久化（当前会话快照，仅作快速恢复；历史列表始终以后端为准）
  useEffect(() => {
    try {
      localStorage.setItem(storageKey, JSON.stringify({ messages, mdContent, sessionId, dbSessionId }));
    } catch { /* ignore */ }
  }, [storageKey, messages, mdContent, sessionId, dbSessionId]);

  // 模型列表
  useEffect(() => {
    const load = async () => {
      try {
        const all = await getProviderList();
        const active = (all || []).filter(p => p.status?.toUpperCase() === 'ACTIVE' && p.hasApiKey);
        const opts: ModelOption[] = [];
        for (const p of active) {
          for (const m of (p.models || []).filter(m => !isEmbeddingModel(m))) {
            opts.push({ value: `${p.id}::${m.modelId}`, label: `${p.name} / ${m.name || m.modelId}` });
          }
        }
        setModelOptions(opts);
        if (opts.length > 0 && !modelKey) setModelKey(firstChatModelKey(active) || opts[0].value);
      } catch { /* ignore */ }
    };
    load();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // 预加载参考文件列表（用于多选下拉框，剔除 agent-chat/技能/决策归档等系统产物，避免全量渲染拖慢）
  useEffect(() => {
    listAllCompletedFiles()
      .then(list => setFileList((list || []).filter(isUserFile)))
      .catch(() => setFileList([]));
  }, []);

  // 加载历史会话列表（后端为准，chatType=ontomind_dots）
  const loadHistory = useCallback(async () => {
    setHistoryLoading(true);
    try {
      const list = await listSessions(CHAT_TYPE);
      setSessionList(list || []);
    } catch {
      setSessionList([]);
    } finally {
      setHistoryLoading(false);
    }
  }, []);

  useEffect(() => { loadHistory(); }, [loadHistory]);

  // 会话停止流式后把消息落库（历史记录可跨会话查看/删除）
  // 注意：并发落库会触发后端 delete+insert 竞态（ObjectOptimisticLockingException），
  // 这里串行化 + 跳过空列表（避免刷新时用空消息误清空历史）。
  const saveInFlightRef = useRef(false);
  const saveDirtyRef = useRef(false);
  const flushPersist = useCallback(async () => {
    if (saveInFlightRef.current) { saveDirtyRef.current = true; return; }
    const sid = dbSessionIdRef.current;
    if (!sid) return;
    // 主会话只保留最近 KEEP_LIMIT 条：前端同步截断，防止长会话消息状态/上传 payload 无界累积 OOM；
    // 更早消息仍在后端 DB（upsert 不删除），可通过向上滚动渐进加载，故不会丢历史。
    let msgs = messagesRef.current;
    if (msgs.length > KEEP_LIMIT) {
      msgs = msgs.slice(msgs.length - KEEP_LIMIT);
      messagesRef.current = msgs;
      setMessages(msgs);
    }
    const payload = msgs
      .filter(m => m.role === 'user' || m.role === 'assistant')
      .map(m => ({
        role: m.role,
        content: m.content || '',
        metadata: { status: m.status, thinkingContent: (m.thinkingContent || '').slice(0, 2000), generatedFiles: m.generatedFiles || [], ts: m.ts, summary: m.summary, clientId: m.clientId || m.id },
      }));
    if (payload.length === 0) return; // 空列表不落库，避免清空历史
    saveInFlightRef.current = true;
    try {
      await appendMessages(sid, payload);
    } catch { /* ignore */ }
    finally {
      saveInFlightRef.current = false;
      if (saveDirtyRef.current) { saveDirtyRef.current = false; flushPersist(); }
    }
  }, []);

  useEffect(() => {
    if (isProcessing) return;
    const sid = dbSessionIdRef.current;
    if (!sid) return;
    const snapshot = JSON.stringify(messages.map(m => [m.role, m.content, m.status]));
    if (snapshot === persistRef.current) return;
    persistRef.current = snapshot;
    flushPersist();
  }, [messages, isProcessing, flushPersist]);

  // 新消息到达时若已在底部则跟随滚动（用户向上翻历史时不打扰）
  useEffect(() => {
    const el = scrollRef.current;
    if (!el) return;
    const nearBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 60;
    if (nearBottom) el.scrollTop = el.scrollHeight;
  }, [messages, isProcessing]);

  // 切换会话（新建/打开历史）后滚到底部展示最新
  useEffect(() => {
    const el = scrollRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [dbSessionId]);

  // ★ 执行单条查询：SSE 流经 StreamManager（模块级），组件卸载不中断、切回立即恢复；finally 触发排队
  const executeQuery = useCallback(async (content: string, taskId: string) => {
    if (!modelKey) return;

    // 新会话：首次发消息时先在后端建会话（作 StreamManager 流 key + 历史记录管理）
    if (!dbSessionIdRef.current) {
      try {
        const created = await apiCreateSession({ chatType: CHAT_TYPE, title: content.slice(0, 60) });
        dbSessionIdRef.current = created.id;
        setDbSessionId(created.id);
        persistRef.current = ''; // 重置去重快照，确保新会话首条消息落库
      } catch { /* 建会话失败不阻断聊天，历史记录后续可补 */ }
    }
    const sessionKey = dbSessionIdRef.current!;

    const assistantId = uid();
    setMessages(prev => [
      ...prev,
      { id: uid(), role: 'user', content, status: 'done', ts: new Date().toISOString() },
      { id: assistantId, role: 'assistant', content: '', status: 'thinking', ts: new Date().toISOString() },
    ]);

    // 参考文件上下文（增量文件本体建模，支持多文件）
    let fileCtx = '';
    if (selectedFiles.length > 0) {
      fileCtx = selectedFiles
        .map(f => `【参考文件：${f.record.originalFilename || f.record.filename}】\n`
          + '以下是该文件的内容，请基于它做「增量」本体建模优化（在已有基础上补齐/修正，而非从零重写）：\n'
          + '```\n' + (f.content || '') + '\n```')
        .join('\n\n') + '\n\n';
    }

    // 目标文档上下文：把右侧当前本体建模 MD 作为本轮要增量修改的对象（空 = 从零新建）
    // 修订记录段由前端维护、LLM 不可见，这里剥掉后再作上下文，避免模型改写造成重复或丢失
    const curMd = splitRevision(mdRef.current).body.trim();
    let targetDocCtx = '';
    if (curMd) {
      const capped = curMd.length > TARGET_DOC_MAX_CHARS ? curMd.slice(0, TARGET_DOC_MAX_CHARS) + '\n...（目标文档过长，其余部分省略）' : curMd;
      targetDocCtx = '【当前目标文档（需增量修改的本体建模 Markdown，请基于它产出补丁而非重写全文）】\n```markdown\n' + capped + '\n```\n\n';
    } else {
      targetDocCtx = '【当前目标文档为空：表示从零新建，请用 op=append 一次性生成完整文档】\n\n';
    }

    const isFirst = !sessionRef.current && messagesRef.current.length === 0;
    const finalMessage = isFirst
      ? `${MODELING_PERSONA}\n\n${targetDocCtx}${fileCtx}${PATCH_INSTRUCTION}\n\n用户需求：${content}`
      : `${targetDocCtx}${fileCtx}${PATCH_INSTRUCTION}\n\n用户需求：${content}`;

    // ★ StreamManager：创建模块级流，组件卸载后继续运行
    const { controller } = createStream(sessionKey, assistantId, storageKey);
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
      let finalContent = '';
      let streamedContent = '';

      if (reader) {
        while (true) {
          const { done, value } = await reader.read();
          if (done) {
            buffer += decoder.decode();
            if (buffer && !buffer.endsWith('\n')) buffer += '\n';
          } else {
            buffer += decoder.decode(value, { stream: true });
          }
          const lines = buffer.split('\n');
          buffer = lines.pop() || '';

          for (const line of lines) {
            if (!line.trim()) continue;
            try {
              const event = JSON.parse(line);
              switch (event.type) {
                case 'thinking':
                  updateStream(sessionKey, s => ({
                    ...s,
                    status: 'thinking' as const,
                    thinkingContent: (s.thinkingContent || '') + (event.content || '') + '\n',
                  }));
                  break;
                case 'content':
                  if (event.status === 'response_complete') {
                    finalContent = event.content || '';
                  } else {
                    streamedContent += event.content || '';
                  }
                  // 补丁模式下不把原始 JSON 逐字刷进气泡，统一在 done 时解析合入
                  updateStream(sessionKey, s => ({ ...s, status: 'streaming' as const }));
                  break;
                case 'session_id':
                  hermesSessionId = event.session_id;
                  break;
                case 'done': {
                  const doneContent = finalContent || event.content || streamedContent || '';
                  if (hermesSessionId || event.session_id) {
                    const sid = hermesSessionId || event.session_id;
                    sessionRef.current = sid;
                    setSessionId(sid);
                    // 把 hermes session id 记到会话 configJson，便于历史恢复后延续同一 agent 会话
                    if (dbSessionIdRef.current) {
                      apiUpdateSession(dbSessionIdRef.current, { configJson: JSON.stringify({ hermesSessionId: sid }) }).catch(() => {});
                    }
                  }
                  // 只保留 Markdown 产物，忽略 ttl/py 等代码文件
                  const mdFiles = (event.generated_files || []).filter((f: any) => /\.md$/i.test(f.name || ''));
                  // 解析结构化增量补丁：成功则把 operations 合入右侧目标文档，左侧只展示 summary
                  const patch = parsePatch(doneContent);
                  let merged = '';
                  let mergedMd: string | undefined;
                  let summary: string | undefined;
                  if (patch && Array.isArray(patch.operations) && patch.operations.length > 0) {
                    const beforeFull = mdRef.current;
                    const beforeBody = splitRevision(beforeFull).body;
                    let merged = applyOperations(beforeBody, patch.operations);
                    // 有实际改动才追加一条修订记录（日期/作者/修改原因），否则保持原文
                    if (merged !== beforeBody) {
                      const reasonRaw = (content || '').replace(/\s*\n+\s*/g, ' ').trim();
                      const reason = reasonRaw.length > 120 ? reasonRaw.slice(0, 120) + '…' : reasonRaw;
                      merged = appendRevision(merged, {
                        time: formatTimestamp(new Date().toISOString()),
                        author: getUsername() || 'default',
                        reason,
                      });
                    } else {
                      merged = beforeFull;
                    }
                    mergedMd = merged;
                    summary = patch.summary;
                    setMdContent(merged);
                    // 计算行级 diff 并切到「改动」视图，逐行底色标识新增/修改/删除
                    setMdDiff(buildDiffLines(computeRawDiff(beforeFull, merged)));
                    setMdMode('diff');
                  } else if (patch && typeof patch.summary === 'string') {
                    // 只有说明、无操作：不合并，仅展示摘要
                    summary = patch.summary;
                  }
                  // 持久化 content 存「合入后的完整文档」；解析失败则回退到模型原文
                  updateStream(sessionKey, s => ({
                    ...s,
                    content: merged || doneContent,
                    summary,
                    mdContent: mergedMd,
                    status: 'done' as const,
                    generatedFiles: mdFiles.length > 0 ? mdFiles : undefined,
                  }));
                  completeStream(sessionKey);
                  break;
                }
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
      taskIdRef.current = null;

      // ★ 关键修复：组件卸载后 setMessages 是 no-op，改用 StreamManager 状态 + messagesRef 拼出最终消息，
      // 并把合入后的目标文档同步到 mdRef + 主 localStorage，确保切页期间跑完的任务不丢结果。
      const finalState = getStreamState(sessionKey);
      if (finalState) {
        const base = messagesRef.current;
        const finalMsgs = base.map(m => m.id === assistantId ? {
          ...m,
          content: finalState.content || m.content,
          thinkingContent: finalState.thinkingContent || m.thinkingContent,
          status: finalState.status as ChatMessage['status'],
          generatedFiles: finalState.generatedFiles,
          summary: finalState.summary,
        } : m);
        messagesRef.current = finalMsgs;
        setMessages(finalMsgs);
        mdRef.current = finalState.mdContent || mdRef.current;
        try {
          localStorage.setItem(storageKey, JSON.stringify({
            messages: finalMsgs,
            mdContent: mdRef.current,
            sessionId: sessionRef.current,
            dbSessionId: dbSessionIdRef.current,
          }));
        } catch { /* ignore */ }
        persistRef.current = '';
        flushPersist();
      }

      // ★ 触发下一条排队任务
      const nextContent = completeCurrent();
      if (nextContent) executeQuery(nextContent, `q_${Date.now()}_auto`);
    }
  }, [modelKey, selectedFiles, handleStreamState, flushPersist, completeCurrent]);

  const handleSend = useCallback((raw: string) => {
    const content = raw.trim();
    if (!content) return;
    if (!modelKey) { message.warning('请先选择模型'); return; }
    const result = submit(content);
    if (!result.accepted) { message.warning(result.reason || '队列已满，请等待'); return; }
    setInput('');
    if (result.status === 'queued') return; // 排队消息仅在 QueuePanel 展示
    executeQuery(content, result.taskId);
  }, [modelKey, submit, executeQuery]);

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

  const clearSession = useCallback(() => {
    if (isProcessing) return;
    setMessages([]);
    setHasMore(false);
    setMdContent('');
    setSessionId(null);
    sessionRef.current = null;
    setDbSessionId(null);
    dbSessionIdRef.current = null;
    persistRef.current = '';
    setSelectedFiles([]);
    setTargetDocId(null);
    setMdDiff(null);
    setMdMode('preview');
  }, []);

  // ============ 历史记录管理 ============

  const openHistory = useCallback(() => {
    setHistoryVisible(true);
    loadHistory();
  }, [loadHistory]);

  const loadHistorySession = useCallback(async (dto: ChatSessionDto) => {
    try {
      // 只取最近 PAGE_SIZE 条（其余向上滚动渐进加载），避免长会话全量拉取撑爆浏览器
      const msgs = await getMessages(dto.id, PAGE_SIZE);
      let config: any = {};
      try { if (dto.configJson) config = JSON.parse(dto.configJson); } catch { /* ignore */ }
      const hermesSid = config.hermesSessionId || undefined;
      const mapped: ChatMessage[] = msgs.map(mapMessageDto);
      setHasMore(msgs.length >= PAGE_SIZE);
      setMessages(mapped);
      setSessionId(hermesSid || null);
      sessionRef.current = hermesSid || null;
      setDbSessionId(dto.id);
      dbSessionIdRef.current = dto.id;
      persistRef.current = ''; // 允许下次改动时重新落库
      // MD 预览恢复到最近一条 assistant 回复
      const lastAssistant = [...mapped].reverse().find(m => m.role === 'assistant' && m.content);
      setMdContent(lastAssistant?.content || '');
      setMdDiff(null);
      setMdMode('preview');
      setHistoryVisible(false);
      message.success(`已打开会话「${dto.title || '新对话'}」`);
    } catch (e: any) {
      message.error(e?.message || '加载历史会话失败');
    }
  }, []);

  const deleteHistorySession = useCallback((dto: ChatSessionDto) => {
    Modal.confirm({
      title: '删除历史会话',
      content: `确定删除会话「${dto.title || '新对话'}」吗？删除后不可恢复。`,
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          // 联动清理 agent 侧分层记忆（hermes session）
          let config: any = {};
          try { if (dto.configJson) config = JSON.parse(dto.configJson); } catch { /* ignore */ }
          if (config.hermesSessionId) {
            fetch(`${AGENT_API_BASE}/hermes/sessions/${encodeURIComponent(config.hermesSessionId)}?scope=${MEMORY_SCOPE}`, {
              method: 'DELETE',
              headers: { ...(getToken() ? { Authorization: `Bearer ${getToken()}` } : {}) },
            }).catch(() => {});
          }
          await apiDeleteSession(dto.id);
          setSessionList(prev => prev.filter(s => s.id !== dto.id));
          // 删除的是当前会话则重置
          if (dbSessionIdRef.current === dto.id) {
            clearSession();
          }
          message.success('已删除');
        } catch (e: any) {
          message.error(e?.message || '删除失败');
        }
      },
    });
  }, [clearSession]);

  // ============ 向上滚动渐进加载更早历史 ============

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
      setMessages(prev => [...mapped, ...prev]);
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

  // ============ 参考文件（多选文件作为上下文） ============

  /** 把已上传文件按 tenantId 分组，供 TreeSelect 多选下拉展示（同「非结构化数据管理」选择源文件模式）；可传 filter 仅保留部分文件（如仅 .md） */
  const buildFileTree = useCallback((files: FileUploadRecord[], filter?: (f: FileUploadRecord) => boolean): any[] => {
    const list = filter ? files.filter(filter) : files;
    if (!list || list.length === 0) return [];
    const folderMap = new Map<string, { title: string; value: string; key: string; selectable: boolean; children: any[] }>();
    list.forEach(f => {
      const folderKey = f.tenantId && f.tenantId !== 'default' ? f.tenantId : 'default';
      const folderLabel = f.tenantId && f.tenantId !== 'default' ? f.tenantId : '根目录';
      if (!folderMap.has(folderKey)) {
        folderMap.set(folderKey, { title: folderLabel, value: `__folder_${folderKey}`, key: `__folder_${folderKey}`, selectable: false, children: [] });
      }
      folderMap.get(folderKey)!.children.push({
        title: `${f.originalFilename || f.filename} (${formatFileSize(f.fileSize)})`,
        value: f.id,
        key: f.id,
      });
    });
    folderMap.forEach(node => node.children.sort((a, b) => String(a.title).localeCompare(String(b.title))));
    if (folderMap.size === 1 && folderMap.has('default')) return folderMap.get('default')!.children;
    const root: any[] = [];
    folderMap.forEach(node => root.push(node));
    root.sort((a, b) => {
      const aDef = a.key === '__folder_default' ? 0 : 1;
      const bDef = b.key === '__folder_default' ? 0 : 1;
      if (aDef !== bDef) return aDef - bDef;
      return String(a.title).localeCompare(String(b.title));
    });
    return root;
  }, []);

  /** 多选文件变更：先同步更新选中项（TreeSelect 立即回显），再异步补拉各文件内容作为上下文 */
  const handlePickFiles = useCallback(async (ids: string[]) => {
    const idList = Array.isArray(ids) ? ids : [];
    if (idList.length === 0) {
      setSelectedFiles([]);
      return;
    }
    const records = idList.map(id => fileList.find(f => f.id === id)).filter((r): r is FileUploadRecord => !!r);
    setSelectedFiles(records.map(record => ({ record, content: '' })));
    let failed = 0;
    const loaded = await Promise.all(records.map(async (record) => {
      try {
        const blob = await downloadFileBlob(record.id);
        const text = await blob.text();
        return { record, content: text.slice(0, FILE_CONTEXT_MAX_CHARS) };
      } catch {
        failed += 1;
        return { record, content: '' };
      }
    }));
    setSelectedFiles(loaded);
    if (failed > 0) message.warning(`已选择 ${loaded.length} 个文件，其中 ${failed} 个读取失败（仅支持文本类文件）`);
  }, [fileList]);

  const clearSelectedFiles = useCallback(() => {
    setSelectedFiles([]);
  }, []);

  /** 选择右侧目标文档：从平台已有 .md 文件载入内容，或新建空白 */
  const handlePickTarget = useCallback(async (id: string) => {
    if (!id || id === '__blank__') {
      setTargetDocId(null);
      setMdContent('');
      setMdDiff(null);
      setMdMode('preview');
      return;
    }
    try {
      const blob = await downloadFileBlob(id);
      const text = await blob.text();
      setTargetDocId(id);
      setMdContent(text);
      setMdDiff(null);
      setMdMode('preview');
    } catch {
      message.error('目标文档读取失败');
    }
  }, []);

  const downloadMd = useCallback(() => {
    if (!mdContent.trim()) { message.warning('没有可下载的 Markdown 内容'); return; }
    const blob = new Blob([mdContent], { type: 'text/markdown;charset=utf-8' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = targetFilename || defaultFilename();
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    URL.revokeObjectURL(a.href);
  }, [mdContent, targetFilename]);

  const loadFolders = useCallback(async () => {
    setFoldersLoading(true);
    try {
      // 文件夹记录统一挂在 tenantId="default" 下，这里只取「Dots/<用户名>」子树下的子文件夹
      const all = await listFolders('default');
      const list = (all || []).filter(f => f.path === dotsBase || f.path.startsWith(`${dotsBase}/`));
      setFolders(list);
    } catch {
      setFolders([]);
    } finally {
      setFoldersLoading(false);
    }
  }, [dotsBase]);

  const openSave = useCallback(() => {
    if (!mdContent.trim()) { message.warning('Markdown 内容为空，请先在右侧生成或编辑内容'); return; }
    setSelectedPrefix(dotsBase);
    setSubfolder('');
    setTargetFilename(defaultFilename());
    setSaveVisible(true);
    loadFolders();
  }, [mdContent, dotsBase, loadFolders]);

  const handleSave = useCallback(async () => {
    if (!mdContent.trim()) { message.warning('Markdown 内容为空'); return; }
    const filename = (targetFilename.trim() || defaultFilename()).endsWith('.md')
      ? targetFilename.trim() : `${targetFilename.trim() || '本体建模'}.md`;
    const sub = subfolder.trim().replace(/^\/+|\/+$/g, '');
    const prefix = sub ? `${dotsBase}/${sub}` : (selectedPrefix || dotsBase);
    setSaving(true);
    try {
      const blob = new Blob([mdContent], { type: 'text/markdown;charset=utf-8' });
      const formData = new FormData();
      formData.append('file', blob, filename);
      formData.append('tenantId', prefix);
      await uploadFile(formData);
      message.success(`已保存到文件夹「${prefix}」`);
      setSaveVisible(false);
    } catch (e: any) {
      message.error(e?.message || '保存失败');
    } finally {
      setSaving(false);
    }
  }, [mdContent, targetFilename, subfolder, selectedPrefix, dotsBase]);

  // 参考文件下拉框树（剔除系统产物后按文件夹分组，memo 避免每次渲染重算）
  const referenceFileTree = useMemo(() => buildFileTree(fileList), [fileList, buildFileTree]);

  // 右侧「目标文档」下拉：仅平台已有的 .md 文件（按文件夹分组，同参考文件下拉框），供选择后作为增量修改对象
  const mdFileTree = useMemo(() => {
    const tree = buildFileTree(fileList, f => /\.(md|markdown)$/i.test(f.originalFilename || f.filename || ''));
    return [{ title: '＋ 新建空白文档', value: '__blank__', key: '__blank__' }, ...tree];
  }, [fileList, buildFileTree]);

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 12, flex: 1, minHeight: 0 }}>
      {/* 工具栏 */}
      <div style={{ display: 'flex', alignItems: 'center', gap: 12, flexWrap: 'wrap' }}>
        <Text strong>模型：</Text>
        <Select
          style={{ minWidth: 260 }}
          value={modelKey || undefined}
          onChange={setModelKey}
          options={modelOptions}
          placeholder="请选择对话模型"
          showSearch
          optionFilterProp="label"
        />
        <PaperClipOutlined style={{ color: 'rgba(0,0,0,0.45)' }} />
        <Text type="secondary" style={{ whiteSpace: 'nowrap' }}>参考文件：</Text>
        <TreeSelect
          style={{ flex: 1, minWidth: 300, maxWidth: 640 }}
          placeholder="选择平台已上传的文件作为上下文（含子文件夹，可多选）"
          value={selectedFiles.map(f => f.record.id)}
          onChange={(v) => handlePickFiles(Array.isArray(v) ? v : (v ? [v] : []))}
          showSearch
          treeNodeFilterProp="title"
          treeData={referenceFileTree}
          multiple
          treeCheckable
          showCheckedStrategy={TreeSelect.SHOW_CHILD}
          listHeight={320}
          treeDefaultExpandAll
        />
        {selectedFiles.length > 0 && (
          <Button size="small" type="link" onClick={clearSelectedFiles}>清除</Button>
        )}
        <Space style={{ marginLeft: 'auto' }}>
          <Tooltip title="历史记录管理">
            <Button icon={<HistoryOutlined />} onClick={openHistory}>
              历史
            </Button>
          </Tooltip>
          <Tooltip title="新建会话">
            <Button icon={<PlusOutlined />} onClick={clearSession} disabled={isProcessing}>
              新会话
            </Button>
          </Tooltip>
          <Button icon={<FolderOpenOutlined />} onClick={openSave} disabled={!mdContent.trim()}>
            保存到文件夹
          </Button>
          <Button icon={<DownloadOutlined />} onClick={downloadMd} disabled={!mdContent.trim()}>
            下载 MD
          </Button>
        </Space>
      </div>

      {/* 已选参考文件提示 */}
      {selectedFiles.length > 0 && (
        <Alert
          type="info"
          showIcon
          closable
          onClose={clearSelectedFiles}
          style={{ marginTop: -4 }}
          message={
            <span>
              已选择 {selectedFiles.length} 个参考文件：
              {selectedFiles.map((f, i) => (
                <Text key={f.record.id} strong>
                  {i > 0 && '、'}{f.record.originalFilename || f.record.filename}
                </Text>
              ))}
              <Text type="secondary" style={{ marginLeft: 8, fontSize: 12 }}>
                （后续对话将基于这些文件做增量本体建模优化）
              </Text>
            </span>
          }
        />
      )}

      <div style={{ display: 'flex', gap: 12, flex: 1, minHeight: 0 }}>
        {/* 左：Chat 面板（支持折叠，折叠后 MD 预览向右侧铺开；平铺则铺满整个页面隐藏 MD 预览） */}
        {chatCollapsed && !chatFull ? (
          <div style={{ flex: '0 0 44px', minWidth: 44, display: 'flex', flexDirection: 'column', alignItems: 'center', border: '1px solid #f0f0f0', borderRadius: 8, paddingTop: 10 }}>
            <Tooltip title="展开对话面板">
              <Button type="text" icon={<MenuUnfoldOutlined />} onClick={() => setChatCollapsed(false)} />
            </Tooltip>
          </div>
        ) : (
        <div style={{ flex: chatFull ? '1 1 100%' : '1 1 360px', minWidth: 340, display: 'flex', flexDirection: 'column', border: '1px solid #f0f0f0', borderRadius: 8, overflow: 'hidden' }}>
          <div style={{ padding: '10px 14px', borderBottom: '1px solid #f0f0f0', display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
            <span style={{ fontWeight: 600 }}>
              <RobotOutlined style={{ marginRight: 6 }} />与 Dots 小智 对话（生成/增强本体建模 MD）
            </span>
            <Space size={0}>
              <Tooltip title="我的画像">
                <Button type="text" size="small" icon={<ProfileOutlined />} onClick={() => setProfileOpen(true)} />
              </Tooltip>
              {!chatFull && (
                <Tooltip title="收起对话面板">
                  <Button type="text" size="small" icon={<MenuFoldOutlined />} onClick={() => setChatCollapsed(true)} />
                </Tooltip>
              )}
              <Tooltip title={chatFull ? '还原宽度' : '平铺到右侧整个页面'}>
                <Button
                  type="text"
                  size="small"
                  icon={chatFull ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
                  onClick={() => { setChatFull(v => !v); setChatCollapsed(false); }}
                />
              </Tooltip>
            </Space>
          </div>
          <div ref={scrollRef} onScroll={handleScroll} style={{ flex: 1, overflowY: 'auto', padding: 12, background: '#fafafa', minHeight: 260 }}>
            {messages.length === 0 && (
              <div style={{ marginTop: 20 }}>
                <div style={{ fontSize: 13, lineHeight: 1.9, color: '#555' }}>
                  <Text strong>我可以帮你：</Text>
                  <ul style={{ margin: '6px 0 10px', paddingLeft: 18 }}>
                    <li>从零生成一份<b>完整</b>的本体建模 Markdown（类 / 属性 / 约束 / 规则 / SHACL）</li>
                    <li>基于「选择文件」引用的已有文档做<b>增量优化</b>，自动补齐缺失维度</li>
                    <li>检查文档<b>完整性</b>，补全数据属性表与业务约束</li>
                    <li>在右侧选择目标 .md 文件，或直接描述需求从零生成，我会增量合入右侧文档</li>
                  </ul>
                  点击下方引导语句快速开始，或直接描述你的建模需求：
                </div>
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginTop: 4 }}>
                  {GUIDE_PROMPTS.map(g => (
                    <Tag
                      key={g.label}
                      color="blue"
                      title={g.prompt}
                      style={{ cursor: 'pointer', padding: '4px 10px', fontSize: 12 }}
                      onClick={() => setInput(g.prompt)}
                    >
                      {g.label}
                    </Tag>
                  ))}
                </div>
              </div>
            )}
            {messages.map(m => (
              <div key={m.id} style={{ marginBottom: 16, display: 'flex', flexDirection: 'column', alignItems: m.role === 'user' ? 'flex-end' : 'flex-start' }}>
                <div style={{ display: 'flex', alignItems: 'center', gap: 6, marginBottom: 4 }}>
                  {m.role === 'user' ? <UserOutlined /> : <RobotOutlined style={{ color: '#1677ff' }} />}
                  <Text type="secondary" style={{ fontSize: 12 }}>{m.role === 'user' ? '我' : 'Dots 小智'}</Text>
                  {m.status === 'thinking' && <Spin size="small" />}
                </div>
                <div
                  style={{
                    maxWidth: '100%',
                    padding: '10px 12px',
                    borderRadius: 8,
                    background: m.role === 'user' ? '#e6f4ff' : '#fff',
                    border: '1px solid #f0f0f0',
                    whiteSpace: m.role === 'user' ? 'pre-wrap' : 'normal',
                  }}
                >
                  {m.role === 'assistant' ? (
                    <>
                      {m.thinkingContent && m.status === 'thinking' && (
                        <div style={{ color: '#999', fontSize: 12, whiteSpace: 'pre-wrap', marginBottom: 8, maxHeight: 140, overflowY: 'auto' }}>
                          {m.thinkingContent}
                        </div>
                      )}
                      {m.summary ? (
                        <div>
                          <div style={{ whiteSpace: 'pre-wrap', fontSize: 13, lineHeight: 1.7 }}>{m.summary}</div>
                          {m.status === 'done' && (
                            <div style={{ marginTop: 6 }}>
                              <Tag color="green" style={{ fontSize: 11 }}>已合入右侧文档</Tag>
                            </div>
                          )}
                        </div>
                      ) : m.content ? (
                        <div className="markdown-body" style={{ fontSize: 13, lineHeight: 1.7 }}>
                          <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw, rehypeHighlight]}>{m.content}</ReactMarkdown>
                        </div>
                      ) : m.status === 'streaming' ? (
                        <Text type="secondary">正在生成改动…</Text>
                      ) : m.status !== 'thinking' ? (
                        <Text type="secondary">（无内容）</Text>
                      ) : null}
                      {m.generatedFiles && m.generatedFiles.length > 0 && (
                        <div style={{ marginTop: 8 }}>
                          <Divider style={{ margin: '8px 0' }} />
                          <Text type="secondary" style={{ fontSize: 12 }}>已生成文件：</Text>
                          <div style={{ marginTop: 4 }}>
                            {m.generatedFiles.map((f, i) => (
                              <Tag key={i} style={{ marginBottom: 4 }}>
                                <a
                                  href={`${AGENT_API_BASE}/hermes/files/download?path=${encodeURIComponent(f.path)}&token=${encodeURIComponent(getToken() || '')}`}
                                  download
                                >
                                  {f.name}
                                </a>
                              </Tag>
                            ))}
                          </div>
                        </div>
                      )}
                      {m.status === 'done' && m.content && !m.summary && (
                        <div style={{ marginTop: 8, textAlign: 'right' }}>
                          <Button size="small" type="link" icon={<EditOutlined />} onClick={() => setMdContent(m.content)}>
                            载入预览
                          </Button>
                        </div>
                      )}
                    </>
                  ) : (
                    m.content
                  )}
                </div>
                {m.ts && (
                  <div style={{ fontSize: 11, color: 'rgba(0,0,0,0.35)', marginTop: 4 }}>{formatTimestamp(m.ts)}</div>
                )}
              </div>
            ))}
          </div>
          <div style={{ padding: 12, borderTop: '1px solid #f0f0f0', background: '#fff' }}>
            <QueuePanel queue={queue} onRemove={removeFromQueue} />
            <TextArea
              value={input}
              onChange={e => setInput(e.target.value)}
              autoSize={{ minRows: 2, maxRows: 5 }}
              placeholder="描述你的建模需求，按 Enter 发送（Shift+Enter 换行）"
              onPressEnter={(e) => {
                if (!e.shiftKey) {
                  e.preventDefault();
                  handleSend(input);
                }
              }}
            />
            <QueueStatusBar isProcessing={isProcessing} queueLength={queue.length} />
            <div style={{ display: 'flex', justifyContent: 'flex-end', marginTop: 8, gap: 8 }}>
              {isProcessing ? (
                <Button danger icon={<StopOutlined />} onClick={stopStreaming}>停止生成</Button>
              ) : (
                <Button type="primary" icon={<SendOutlined />} onClick={() => handleSend(input)} disabled={!input.trim()}>
                  发送
                </Button>
              )}
            </div>
          </div>
        </div>
        )}

        {/* 右：MD 预览/编辑（平铺时隐藏，让对话面板占满整个页面） */}
        {!chatFull && (
        <div style={{ flex: '1 1 420px', minWidth: 340, display: 'flex', flexDirection: 'column', border: '1px solid #f0f0f0', borderRadius: 8, overflow: 'hidden' }}>
          <div style={{ padding: '10px 14px', borderBottom: '1px solid #f0f0f0', display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
            <span style={{ fontWeight: 600, whiteSpace: 'nowrap' }}>目标文档</span>
            <TreeSelect
              size="small"
              style={{ minWidth: 180, flex: 1, maxWidth: 300 }}
              value={targetDocId ?? '__blank__'}
              onChange={(v) => handlePickTarget(v as string)}
              placeholder="选择要修改的 .md 文件"
              treeData={mdFileTree}
              showSearch
              treeNodeFilterProp="title"
              treeDefaultExpandAll
              listHeight={280}
            />
            <Segmented
              size="small"
              value={mdMode}
              onChange={(v) => setMdMode(v as 'preview' | 'diff' | 'edit')}
              options={[
                { value: 'preview', label: '预览', icon: <EyeOutlined /> },
                { value: 'diff', label: '改动', icon: <DiffOutlined /> },
                { value: 'edit', label: '编辑', icon: <EditOutlined /> },
              ]}
            />
          </div>
          <div style={{ flex: 1, overflow: 'auto', minHeight: 260, padding: 12 }}>
            {mdMode === 'edit' ? (
              <TextArea
                value={mdContent}
                onChange={e => { setMdContent(e.target.value); setMdDiff(null); }}
                autoSize={{ minRows: 10 }}
                style={{ fontFamily: 'monospace', fontSize: 13 }}
                placeholder="在这里编辑目标本体建模 Markdown，或从上方选择目标 .md 文件载入"
              />
            ) : mdMode === 'diff' ? (
              mdDiff && mdDiff.length > 0 ? (
                <div style={{ fontSize: 13, lineHeight: 1.8, fontFamily: 'SFMono-Regular, Consolas, "Liberation Mono", Menlo, monospace' }}>
                  <div style={{ display: 'flex', gap: 16, marginBottom: 8, fontSize: 12, flexWrap: 'wrap' }}>
                    <span><span style={{ display: 'inline-block', width: 10, height: 10, background: '#e6ffec', border: '1px solid #2da44e', borderRadius: 2, marginRight: 4 }} />新增</span>
                    <span><span style={{ display: 'inline-block', width: 10, height: 10, background: '#fff8c5', border: '1px solid #d4a72c', borderRadius: 2, marginRight: 4 }} />修改</span>
                    <span><span style={{ display: 'inline-block', width: 10, height: 10, background: '#ffebe9', border: '1px solid #cf222e', borderRadius: 2, marginRight: 4 }} />删除</span>
                  </div>
                  {mdDiff.map((ln, i) => (
                    <div
                      key={i}
                      style={{
                        background: DIFF_LINE_STYLE[ln.type].bg,
                        borderLeft: DIFF_LINE_STYLE[ln.type].border === 'transparent' ? undefined : `3px solid ${DIFF_LINE_STYLE[ln.type].border}`,
                        padding: DIFF_LINE_STYLE[ln.type].bg === 'transparent' ? 0 : '1px 8px',
                        margin: DIFF_LINE_STYLE[ln.type].bg === 'transparent' ? 0 : '1px 0',
                        borderRadius: 3,
                        textDecoration: DIFF_LINE_STYLE[ln.type].strike ? 'line-through' : undefined,
                        opacity: DIFF_LINE_STYLE[ln.type].strike ? 0.72 : undefined,
                        whiteSpace: 'pre-wrap',
                        wordBreak: 'break-word',
                      }}
                    >
                      {ln.text || ' '}
                    </div>
                  ))}
                </div>
              ) : (
                <Empty description="暂无改动：发送一轮对话并合入后，这里会逐行高亮新增 / 修改 / 删除" style={{ marginTop: 60 }} />
              )
            ) : mdContent ? (
              <div className="markdown-body" style={{ fontSize: 14, lineHeight: 1.7 }}>
                <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw, rehypeHighlight]}>{mdContent}</ReactMarkdown>
              </div>
            ) : (
              <Empty description="暂无内容，可在上方选择目标 .md 文件，或新建空白后在左侧与 Dots 小智 对话生成" style={{ marginTop: 60 }} />
            )}
          </div>
        </div>
        )}
      </div>

      {/* 保存到文件夹 Modal */}
      <Modal
        title="保存到文件夹"
        open={saveVisible}
        onCancel={() => setSaveVisible(false)}
        onOk={handleSave}
        okText="保存"
        confirmLoading={saving}
        width={520}
      >
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 12 }}
          message={`文件将保存到 MinIO 文件夹「Dots/${ns}」下（按用户隔离），并登记到非结构化数据管理。`}
        />
        <div style={{ marginBottom: 8 }}>
          <Text strong>子文件夹（可选，留空保存到「Dots/{ns}」根目录）</Text>
        </div>
        <Input
          placeholder={`例如：本体建模（将在「Dots/${ns}」下创建子文件夹）`}
          value={subfolder}
          onChange={e => setSubfolder(e.target.value)}
          allowClear
        />
        <List
          size="small"
          loading={foldersLoading}
          bordered
          style={{ maxHeight: 200, overflowY: 'auto', marginTop: 12 }}
          dataSource={[{ name: `根目录（Dots/${ns}）`, prefix: dotsBase }, ...folders.map(f => ({ name: f.name, prefix: f.path }))]}
          renderItem={(item) => (
            <List.Item
              onClick={() => { setSelectedPrefix(item.prefix); setSubfolder(''); }}
              style={{
                cursor: 'pointer',
                background: (!subfolder && selectedPrefix === item.prefix) ? '#e6f4ff' : undefined,
              }}
            >
              <Space>
                <FolderOpenOutlined style={{ color: '#1677ff' }} />
                <span>{item.name}</span>
                <Text type="secondary" style={{ fontSize: 12 }}>{item.prefix}</Text>
              </Space>
            </List.Item>
          )}
        />
        <div style={{ marginTop: 12 }}>
          <Text strong>文件名</Text>
        </div>
        <Input
          value={targetFilename}
          onChange={e => setTargetFilename(e.target.value)}
          addonAfter=".md 结尾"
        />
      </Modal>

      {/* 历史记录 Modal */}
      <Modal
        title="历史记录"
        open={historyVisible}
        onCancel={() => setHistoryVisible(false)}
        width={560}
        footer={[
          <Button key="new" icon={<PlusOutlined />} onClick={() => { setHistoryVisible(false); clearSession(); }}>
            新建会话
          </Button>,
          <Button key="close" type="primary" onClick={() => setHistoryVisible(false)}>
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
              onClick={() => loadHistorySession(s)}
              actions={[
                <Button key="open" type="link" size="small" onClick={(e) => { e.stopPropagation(); loadHistorySession(s); }}>打开</Button>,
                <Button key="del" type="text" size="small" danger icon={<DeleteOutlined />} onClick={(e) => { e.stopPropagation(); deleteHistorySession(s); }} />,
              ]}
            >
              <List.Item.Meta
                title={<Text>{s.title || '新对话'}</Text>}
                description={<Text type="secondary" style={{ fontSize: 12 }}>{formatTime(s.updatedAt || s.createdAt)}</Text>}
              />
            </List.Item>
          )}
        />
      </Modal>

      {/* 我的画像（小图标触发，与主动值守一致） */}
      <ProfileModal open={profileOpen} onClose={() => setProfileOpen(false)} scope={MEMORY_SCOPE} />
    </div>
  );
};

export default ModelingTab;
