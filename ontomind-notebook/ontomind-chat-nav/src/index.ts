/**
 * ontomind-chat-nav — JupyterLab Chat「历史提问」目录扩展
 *
 * 在 jupyterlab-chat 0.23.2 的聊天面板注入一个浮动「历史提问」按钮，
 * 点开列出当前会话的所有用户提问（不含 AI 的长答案/代码），点击即滚动定位并高亮。
 *
 * 纯 DOM 注入 + MutationObserver（与 ontomind-chat-exec 同一范式），
 * 不依赖 jupyterlab-chat 的 JS API；锚点已从 0.23.2 wheel 逐字反解确认：
 *   - 聊天主面板: .jp-lab-chat-main-panel（Lumino DocumentWidget 节点，非 React
 *     管理，注入子节点不会被重渲染抹掉；按钮 top 偏移避开其顶部工具栏）
 *   - 消息: .jp-chat-message（用户消息带 marginLeft:25%/10%，AI 消息为 0）
 *   - 正文: .jp-chat-rendered-message / 时间: .jp-chat-message-time
 */
import { JupyterFrontEndPlugin } from '@jupyterlab/application';

import '../style/index.css';

const PLUGIN_ID = 'ontomind-chat-nav:plugin';
const PANEL_SELECTOR = '.jp-lab-chat-main-panel';
const MESSAGE_SELECTOR = '.jp-chat-message';
const RENDERED_SELECTOR = '.jp-chat-rendered-message';
const TIME_SELECTOR = '.jp-chat-message-time';
const NAV_MARK = 'data-ontomind-nav';
const HIGHLIGHT_CLASS = 'ontomind-nav-highlight';
const SNIPPET_MAX = 60;
const HIGHLIGHT_MS = 1500;

// ---- 输入历史（↑↓ 回显）----
// 原始输入原文只能从「发送瞬间」的输入框拿到：渲染后的 DOM 会被 markdown 渲染器剥掉
// 格式（**加粗**→加粗、[text](url)→text），无法还原原文。故在 Enter 发送时（capture 阶段
// 早于 jupyterlab-chat 清空输入框）捕获原文并持久化；该房间未捕获的历史存量回退到 DOM
// 渲染文本兜底。按聊天房间隔离：localStorage key = 前缀 + 房间标识。
const INPUT_HISTORY_PREFIX = 'ontomind_chat_input_history:';
const INPUT_HISTORY_MAX = 50;

let historyIndex = -1; // -1 = 未在回显状态
let activeHistory: string[] = []; // 本次导航的历史快照
let historyDraft = ''; // 开始回显前正在编辑但未发送的草稿
let currentRoomKey = ''; // 当前聊天房间标识（per-session key）
let rawHistory: string[] = []; // 当前房间的原始输入原文（跨刷新保留）

function loadHistory(key: string): string[] {
  try {
    const raw = localStorage.getItem(INPUT_HISTORY_PREFIX + key);
    const parsed = raw ? JSON.parse(raw) : null;
    return Array.isArray(parsed)
      ? parsed.filter((x): x is string => typeof x === 'string').slice(-INPUT_HISTORY_MAX)
      : [];
  } catch {
    return [];
  }
}

function persistHistory(): void {
  if (!currentRoomKey) return;
  try {
    localStorage.setItem(
      INPUT_HISTORY_PREFIX + currentRoomKey,
      JSON.stringify(rawHistory.slice(-INPUT_HISTORY_MAX))
    );
  } catch {
    /* quota exceeded */
  }
}

/** 发送瞬间捕获原始输入原文（跳过空/纯空白，去重连续相同 + 上限裁剪 + 落盘） */
function recordRaw(value: string): void {
  if (!value || !value.trim()) return;
  if (rawHistory[rawHistory.length - 1] === value) return;
  rawHistory.push(value);
  if (rawHistory.length > INPUT_HISTORY_MAX) rawHistory.splice(0, rawHistory.length - INPUT_HISTORY_MAX);
  persistHistory();
}

/** djb2 字符串哈希（转 36 进制，短且稳定） */
function hashString(s: string): string {
  let h = 5381;
  for (let i = 0; i < s.length; i++) {
    h = ((h << 5) + h + s.charCodeAt(i)) >>> 0;
  }
  return h.toString(36);
}

/** 提取聊天面板内所有「用户」消息（与 rebuildList 同款判据：marginLeft > 0） */
function getUserMessages(panel: HTMLElement): HTMLElement[] {
  return Array.from(panel.querySelectorAll<HTMLElement>(MESSAGE_SELECTOR))
    .filter((m) => parseFloat(getComputedStyle(m).marginLeft) > 0);
}

/** 取消息完整正文（不截断），用于输入历史回显兜底（区别于目录用的 getQuestionText 截断） */
function getFullMessageText(msg: HTMLElement): string {
  const rendered = msg.querySelector<HTMLElement>(RENDERED_SELECTOR);
  return ((rendered ? rendered.textContent : msg.textContent) || '').trim();
}

/** 从当前输入框所属聊天面板推导历史输入（渲染文本兜底，按时间正序，末尾为最近一条） */
function getDomHistory(el: HTMLTextAreaElement): string[] {
  const panel = el.closest<HTMLElement>(PANEL_SELECTOR);
  if (!panel) return [];
  return getUserMessages(panel)
    .map(getFullMessageText)
    .filter((s): s is string => !!s);
}

/** 取回显历史：优先原始原文（有捕获时），为空才退回 DOM 渲染文本 */
function getHistory(el: HTMLTextAreaElement): string[] {
  return rawHistory.length > 0 ? rawHistory : getDomHistory(el);
}

/** 从 URL 提取当前 .chat 文件路径（房间稳定标识）。
 *  形如 /lab/tree/<notebook_id>/untitled1.chat → 返回 <notebook_id>/untitled1.chat。
 *  .chat 文件路径跨刷新不变，是比内容哈希更精确可靠的 per-session key。 */
function getChatPathFromUrl(): string | null {
  const m = window.location.pathname.match(/\/tree\/(.+\.chat)(?:[/?#]|$)/i);
  if (!m) return null;
  try {
    return decodeURIComponent(m[1]);
  } catch {
    return m[1];
  }
}

/**
 * 推导当前聊天房间的稳定标识（per-session key），按优先级：
 *  1) URL 里的 .chat 文件路径（最精确稳定，如 /lab/tree/<nb>/untitled1.chat）。
 *  2) 沿输入框向上找显式房间标识：data-room-id / data-chat-id / data-path / data-room / data-chat。
 *  3) 首条用户消息「正文 + 服务端时间戳」的哈希（跨刷新稳定；不同房间几乎不碰撞）。
 *  4) 兜底 'global'（无 URL、无消息的新建房间；发出首条消息后自动收敛）。
 */
function getRoomKey(el: HTMLTextAreaElement): string {
  // 1) URL 中的 .chat 路径
  const chatPath = getChatPathFromUrl();
  if (chatPath) return chatPath;
  // 2) 显式房间标识
  let node: HTMLElement | null = el;
  while (node && node !== document.body) {
    const d = node.dataset;
    const id = d.roomId || d.chatId || d.path || d.room || d.chat;
    if (id) return id;
    node = node.parentElement;
  }
  // 3) 首条用户消息 内容 + 时间戳 哈希
  const panel = el.closest<HTMLElement>(PANEL_SELECTOR);
  if (panel) {
    const msgs = getUserMessages(panel);
    if (msgs.length > 0) {
      const first = msgs[0];
      const time = (first.querySelector<HTMLElement>(TIME_SELECTOR)?.textContent || '').trim();
      return hashString(getFullMessageText(first) + '\u0000' + time);
    }
  }
  // 4) 兜底
  return 'global';
}

/** 切换当前房间（切换时重置导航态并重载该房间的历史）。
 *  缓存按「输入框元素 + URL 路径」双因子：任一变化即重算（切 tab 会换输入框元素，切 URL 也会
 *  触发），同一输入框内连续按键则跳过，避免每次击键跑 querySelectorAll/getComputedStyle。 */
let lastInputEl: HTMLTextAreaElement | null = null;
let lastUrlPath = '';

function ensureRoomKey(el: HTMLTextAreaElement): void {
  const urlPath = getChatPathFromUrl() || '';
  if (el === lastInputEl && urlPath === lastUrlPath) return;
  lastInputEl = el;
  lastUrlPath = urlPath;
  const key = getRoomKey(el);
  if (key !== currentRoomKey) {
    currentRoomKey = key;
    rawHistory = loadHistory(key);
    historyIndex = -1;
    activeHistory = [];
    historyDraft = '';
  }
}

/** 判断事件目标是否为聊天输入框（textarea.jp-chat-input，兜底聊天面板内 textarea） */
function isChatInput(target: EventTarget | null): target is HTMLTextAreaElement {
  if (!(target instanceof HTMLTextAreaElement)) return false;
  if (target.classList.contains('jp-chat-input')) return true;
  return !!target.closest(PANEL_SELECTOR);
}

/** 以 React 受控组件能感知的方式写回 textarea 值（原生 setter + input 事件触发 model 同步） */
function setTextAreaValue(el: HTMLTextAreaElement, value: string): void {
  const setter = Object.getOwnPropertyDescriptor(
    window.HTMLTextAreaElement.prototype,
    'value'
  )?.set;
  if (setter) setter.call(el, value);
  else el.value = value;
  el.dispatchEvent(new Event('input', { bubbles: true }));
  // 光标移到末尾
  try {
    el.setSelectionRange(value.length, value.length);
  } catch {
    /* textarea 未聚焦等场景忽略 */
  }
}

/** ↑↓ 回显历史输入（capture 阶段，早于 jupyterlab-chat 自身的 onKeyDown） */
function onInputKeyDown(e: KeyboardEvent): void {
  const el = e.target;
  if (!isChatInput(el)) return;
  if (e.isComposing) return; // IME 组合输入（拼音候选）不拦截
  ensureRoomKey(el); // 先按当前房间装载历史（切换房间时重置）

  if (e.key === 'ArrowUp') {
    // 首次 ↑ 时取历史快照；导航过程中沿用快照，避免逐条重扫/受新消息干扰
    if (historyIndex === -1) {
      const hist = getHistory(el);
      if (hist.length === 0) return;
      e.preventDefault();
      historyDraft = el.value; // 缓存未发送草稿
      activeHistory = hist; // 固化本次导航快照
      historyIndex = activeHistory.length - 1; // 最近一条
    } else if (historyIndex > 0) {
      e.preventDefault();
      historyIndex -= 1;
    } else {
      return; // 已到最旧一条
    }
    setTextAreaValue(el, activeHistory[historyIndex]);
  } else if (e.key === 'ArrowDown') {
    if (historyIndex === -1) return; // 未在回显状态
    e.preventDefault();
    if (historyIndex < activeHistory.length - 1) {
      historyIndex += 1;
      setTextAreaValue(el, activeHistory[historyIndex]);
    } else {
      // 越过最新一条 → 回到草稿
      historyIndex = -1;
      setTextAreaValue(el, historyDraft);
    }
  } else if (e.key === 'Enter') {
    // 发送瞬间捕获原文（不拦截 Enter，交由 jupyterlab-chat 自身发送/清空）。
    // Shift+Enter 换行不捕获；IME 组合输入的确认 Enter 已被上面的 isComposing 挡掉。
    if (!e.shiftKey) {
      recordRaw(el.value);
      // 发送后重置回显态：下次 ↑ 从全新草稿开始（否则会沿用上次 ↑↓ 的陈旧 index）
      historyIndex = -1;
      activeHistory = [];
      historyDraft = '';
    }
  }
}

const plugin: JupyterFrontEndPlugin<void> = {
  id: PLUGIN_ID,
  autoStart: true,
  activate: () => {
    // 首次扫描已存在的面板
    processNewNode(document.body);

    // 输入历史：↑↓ 回显（capture 阶段注册，早于 React 冒泡处理，且不受重渲染影响）
    document.addEventListener('keydown', onInputKeyDown, true);

    // MutationObserver：捕获后续打开 / 重渲染的聊天面板
    const observer = new MutationObserver((mutations) => {
      for (const m of mutations) {
        if (m.type === 'childList') {
          for (const node of m.addedNodes) {
            if (node instanceof HTMLElement) {
              processNewNode(node);
            }
          }
        }
      }
    });
    observer.observe(document.body, { childList: true, subtree: true });

    // 兜底轮询：React innerHTML 流式渲染可能漏过 observer
    window.setInterval(() => processNewNode(document.body), 3000);

    // 点击面板外任意处，关闭已展开的目录
    document.addEventListener('click', (e) => {
      const target = e.target as HTMLElement | null;
      const nav = target ? (target.closest('.ontomind-nav') as HTMLElement | null) : null;
      document
        .querySelectorAll<HTMLElement>('.ontomind-nav-list')
        .forEach((list) => {
          if (list.style.display !== 'none' && (!nav || !nav.contains(list))) {
            list.style.display = 'none';
          }
        });
    });
  },
};

function processNewNode(root: HTMLElement): void {
  if (root.matches && root.matches(PANEL_SELECTOR)) {
    injectNav(root);
  }
  root.querySelectorAll<HTMLElement>(PANEL_SELECTOR).forEach(injectNav);
}

function injectNav(panel: HTMLElement): void {
  if (panel.querySelector(`[${NAV_MARK}]`)) return;
  if (!panel.isConnected) return;

  // 让绝对定位的按钮/目录以该面板为锚
  if (getComputedStyle(panel).position === 'static') {
    panel.style.position = 'relative';
  }

  const container = document.createElement('div');
  container.className = 'ontomind-nav';
  container.setAttribute(NAV_MARK, '');

  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'ontomind-nav-btn';
  btn.title = '历史提问';
  btn.textContent = '☰ 历史提问';

  const list = document.createElement('div');
  list.className = 'ontomind-nav-list';
  list.style.display = 'none';

  btn.addEventListener('click', (e) => {
    e.stopPropagation();
    if (list.style.display !== 'none') {
      list.style.display = 'none';
    } else {
      rebuildList(panel, list);
      list.style.display = 'block';
    }
  });

  container.appendChild(btn);
  container.appendChild(list);
  panel.appendChild(container);
}

function rebuildList(panel: HTMLElement, list: HTMLElement): void {
  list.textContent = '';
  const messages = getUserMessages(panel);

  if (messages.length === 0) {
    const empty = document.createElement('div');
    empty.className = 'ontomind-nav-empty';
    empty.textContent = '暂无提问';
    list.appendChild(empty);
    return;
  }

  messages.forEach((msg, i) => {
    const item = document.createElement('button');
    item.type = 'button';
    item.className = 'ontomind-nav-item';

    const idx = document.createElement('span');
    idx.className = 'ontomind-nav-idx';
    idx.textContent = String(i + 1);

    const text = document.createElement('span');
    text.className = 'ontomind-nav-text';
    text.textContent = getQuestionText(msg);

    item.appendChild(idx);
    item.appendChild(text);

    const time = getTimeText(msg);
    if (time) {
      const t = document.createElement('span');
      t.className = 'ontomind-nav-time';
      t.textContent = time;
      item.appendChild(t);
    }

    item.addEventListener('click', (e) => {
      e.stopPropagation();
      msg.scrollIntoView({ behavior: 'smooth', block: 'start' });
      msg.classList.add(HIGHLIGHT_CLASS);
      window.setTimeout(
        () => msg.classList.remove(HIGHLIGHT_CLASS),
        HIGHLIGHT_MS
      );
      list.style.display = 'none';
    });

    list.appendChild(item);
  });
}

function getQuestionText(msg: HTMLElement): string {
  const rendered = msg.querySelector<HTMLElement>(RENDERED_SELECTOR);
  const raw = (rendered ? rendered.textContent : msg.textContent) || '';
  const s = raw.replace(/\s+/g, ' ').trim();
  return s.length > SNIPPET_MAX
    ? s.slice(0, SNIPPET_MAX) + '…'
    : s || '(无文字)';
}

function getTimeText(msg: HTMLElement): string {
  const t = msg.querySelector<HTMLElement>(TIME_SELECTOR);
  return t ? (t.textContent || '').trim() : '';
}

export default plugin;
