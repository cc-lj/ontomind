/**
 * StreamManager — 模块级单例，管理 SSE 流式连接的生命周期。
 *
 * 解决问题：React 组件因 SPA 页面切换卸载后，fetch + ReadableStream 仍在运行，
 * 但 setState 回调变僵尸，导致流式 UI 冻结。StreamManager 将流状态提升到
 * 组件之外，组件只做订阅，切走不中断，切回来立即恢复。
 *
 * 架构：
 *   fetch 循环 → updateStream() → 通知所有 subscribe 的组件 + 写入 localStorage 专用 key
 *   组件 mount   → subscribeStream() → 立即拿到当前累积状态 → setSessions 驱动 UI
 *   组件 unmount → 取消订阅（不 abort！流继续跑）
 */

// ============================================================
// Types
// ============================================================

export interface StreamState {
  sessionId: string;
  assistantMsgId: string;
  content: string;
  thinkingContent: string;
  traceEvents: any[];
  status: 'thinking' | 'streaming' | 'done' | 'error' | 'cancelled';
  generatedFiles?: any[];
  taskId?: string;
  hermesSessionId?: string;
  /** 结构化补丁摘要（交互式建模：左侧气泡只展示这一句，右侧展示合入后的完整文档） */
  summary?: string;
  /** 合入后的目标文档 Markdown（交互式建模：仅在确实发生合入时非空，用于切页后恢复右侧面板） */
  mdContent?: string;
}

export type StreamListener = (state: StreamState) => void;

interface ActiveStream {
  state: StreamState;
  controller: AbortController;
  listeners: Set<StreamListener>;
  persistTimer: ReturnType<typeof setTimeout> | null;
  /** 组件主存储 key（如 hermes_sessions），StreamManager 写入 _stream_ 后缀的专用 key */
  baseStorageKey: string;
}

// ============================================================
// Module-level state
// ============================================================

const streams = new Map<string, ActiveStream>();

/** 推导 StreamManager 使用的 localStorage key */
function streamStorageKey(baseKey: string, sessionId: string): string {
  return `${baseKey}_stream_${sessionId}`;
}

// ============================================================
// Public API
// ============================================================

/**
 * 为指定会话创建一个新的流。
 * - 若该会话已有活跃流，先取消旧的
 * - 返回 AbortController（用于 fetch signal）和初始状态
 * - baseStorageKey: 组件的 localStorage 主 key（如 'hermes_sessions'），
 *   StreamManager 会用派生 key 写入流缓冲数据
 */
export function createStream(
  sessionId: string,
  assistantMsgId: string,
  baseStorageKey: string,
): { controller: AbortController; initialState: StreamState } {
  // 取消同会话的旧流
  cancelStream(sessionId);

  const controller = new AbortController();
  const state: StreamState = {
    sessionId,
    assistantMsgId,
    content: '',
    thinkingContent: '',
    traceEvents: [],
    status: 'thinking',
  };

  streams.set(sessionId, {
    state,
    controller,
    listeners: new Set(),
    persistTimer: null,
    baseStorageKey,
  });

  // 立即写入一次初始状态（后续由 updateStream 触发防抖持久化）
  writeStreamToStorage(sessionId);

  return { controller, initialState: { ...state } };
}

/**
 * 更新流状态（SSE 事件处理器中调用）。
 * updater 接收当前状态，返回新状态（immer-style）。
 * 自动通知所有订阅者 + 防抖持久化到 localStorage。
 */
export function updateStream(
  sessionId: string,
  updater: (prev: StreamState) => StreamState,
): void {
  const stream = streams.get(sessionId);
  if (!stream) return;

  stream.state = updater(stream.state);

  // 通知所有订阅者
  const { state } = stream;
  for (const listener of stream.listeners) {
    try {
      listener(state);
    } catch {
      // 订阅者的错误不应影响其他订阅者
    }
  }

  // 防抖持久化（500ms）
  schedulePersist(stream);
}

/**
 * 订阅流状态变化。立即用当前状态调用一次 listener。
 * 返回取消订阅函数。
 * 若会话没有活跃流，返回 no-op unsubscribe（listener 不会被调用）。
 */
export function subscribeStream(
  sessionId: string,
  listener: StreamListener,
): () => void {
  const stream = streams.get(sessionId);
  if (!stream) {
    // 无活跃流，返回 no-op
    return () => {};
  }

  stream.listeners.add(listener);

  // 立即推送当前状态
  try {
    listener(stream.state);
  } catch {
    // ignore
  }

  return () => {
    stream.listeners.delete(listener);
  };
}

/**
 * 获取当前流状态（不订阅）。无活跃流返回 undefined。
 */
export function getStreamState(sessionId: string): StreamState | undefined {
  return streams.get(sessionId)?.state;
}

/**
 * 检查会话是否有活跃流。
 */
export function isStreamActive(sessionId: string): boolean {
  return streams.has(sessionId);
}

/**
 * 取消/中止流（用户点击停止按钮时调用）。
 * - AbortController.abort() → fetch 抛出 AbortError
 * - 通知订阅者状态变为 cancelled
 * - 清理 localStorage 中的流缓冲 key
 * - 延迟移除内部状态（给订阅者一点时间处理）
 */
export function cancelStream(sessionId: string): void {
  const stream = streams.get(sessionId);
  if (!stream) return;

  // 中止 fetch
  try {
    stream.controller.abort();
  } catch {
    // ignore
  }

  // 清理持久化定时器
  if (stream.persistTimer) {
    clearTimeout(stream.persistTimer);
    stream.persistTimer = null;
  }

  // 通知订阅者
  const cancelledState: StreamState = {
    ...stream.state,
    status: 'cancelled' as const,
  };
  for (const listener of stream.listeners) {
    try {
      listener(cancelledState);
    } catch {
      // ignore
    }
  }

  // 清理 localStorage 专用 key
  removeStreamFromStorage(stream.baseStorageKey, sessionId);

  // 延迟移除，给 finally 块一点时间
  // ★ 若期间 createStream 已为同一会话重建了新流，则不要误删新流
  const cancelledStream = stream;
  setTimeout(() => {
    if (streams.get(sessionId) === cancelledStream) {
      streams.delete(sessionId);
    }
  }, 100);
}

/**
 * 流正常结束。清理内部状态和 localStorage 专用 key。
 * 注意：不 abort，因为流已经自然结束。
 */
export function completeStream(sessionId: string): void {
  const stream = streams.get(sessionId);
  if (!stream) return;

  // 清理持久化定时器
  if (stream.persistTimer) {
    clearTimeout(stream.persistTimer);
    stream.persistTimer = null;
  }

  // 做最后一次持久化
  writeStreamToStorage(sessionId);

  // 延迟清理内部状态，但保留 localStorage 流缓冲（_stream_ key）：
  // 流缓冲是「切页/刷新后恢复最终回复」的最后一道保障，永久保留，
  // 直到下一次 createStream 用新状态覆盖它（cancelStream 也会清理）。
  // 延迟 30s 再删除 streams 条目，给订阅者足够时间处理完最后状态。
  const completedStream = stream;
  setTimeout(() => {
    // ★ 若期间 createStream 已为同一会话重建了新流（新一轮对话），不要误删新流，
    // 否则会把正在流式输出的第二轮会话从 streams 里删掉，导致后续 SSE 更新全部丢失
    // （表现为「第二次没有结果输出，第三次又正常」）。与 cancelStream 的防护保持一致。
    if (streams.get(sessionId) === completedStream) {
      streams.delete(sessionId);
    }
  }, 30000);
}

// ============================================================
// Internal helpers
// ============================================================

function schedulePersist(stream: ActiveStream): void {
  if (stream.persistTimer) {
    clearTimeout(stream.persistTimer);
  }
  stream.persistTimer = setTimeout(() => {
    stream.persistTimer = null;
    writeStreamToStorage(stream.state.sessionId);
  }, 500);
}

/** 将流缓冲写入 localStorage 专用 key */
function writeStreamToStorage(sessionId: string): void {
  const stream = streams.get(sessionId);
  if (!stream) return;

  const key = streamStorageKey(stream.baseStorageKey, sessionId);
  const { state } = stream;
  try {
    const data = JSON.stringify({
      assistantMsgId: state.assistantMsgId,
      content: state.content,
      thinkingContent: (state.thinkingContent?.length || 0) > 5000
        ? state.thinkingContent!.slice(0, 5000) + '\n...(已截断)'
        : state.thinkingContent,
      traceEvents: state.traceEvents,
      status: state.status,
      generatedFiles: state.generatedFiles,
      summary: state.summary,
    });
    localStorage.setItem(key, data);
  } catch {
    // quota exceeded 等，静默
  }
}

function removeStreamFromStorage(baseKey: string, sessionId: string): void {
  const key = streamStorageKey(baseKey, sessionId);
  try {
    localStorage.removeItem(key);
  } catch {
    // ignore
  }
}

/**
 * 从 localStorage 专用 key 读取流缓冲数据。
 * 组件初始化时调用，用于恢复未完成的流内容。
 * 返回 undefined 表示没有缓冲数据。
 */
export function loadStreamBuffer(
  baseStorageKey: string,
  sessionId: string,
): {
  assistantMsgId: string;
  content: string;
  thinkingContent?: string;
  traceEvents?: any[];
  status: string;
  generatedFiles?: any[];
  summary?: string;
} | undefined {
  const key = streamStorageKey(baseStorageKey, sessionId);
  try {
    const raw = localStorage.getItem(key);
    if (!raw) return undefined;
    return JSON.parse(raw);
  } catch {
    return undefined;
  }
}
