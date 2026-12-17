/**
 * ontomind-chat-exec — JupyterLab Chat 代码执行扩展
 *
 * 监听 Chat 面板中的代码块，注入「运行」按钮，
 * 通过当前 Notebook Kernel 执行代码并展示输出。
 */
import {
  JupyterFrontEnd,
  JupyterFrontEndPlugin,
} from '@jupyterlab/application';

import { IRenderMimeRegistry } from '@jupyterlab/rendermime';

import type { Kernel } from '@jupyterlab/services';

import '../style/index.css';

// ---------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------

const PLUGIN_ID = 'ontomind-chat-exec:plugin';
const PROCESSED_ATTR = 'data-ontomind-exec-processed';
const MAX_OUTPUT_LINES = 500;
const POLL_INTERVAL_MS = 2000;
const POLL_DURATION_MS = 300000; // 5 minutes

/** Reference to JupyterLab app, set on activation. Used for kernel lookup. */
let _jupyterApp: JupyterFrontEnd | null = null;

/** Synchronous check: get kernel from the current widget's session if available. */
function getKernelSync(): Kernel.IKernelConnection | null {
  // 1. Try the current shell widget (open notebook)
  const w = _jupyterApp?.shell.currentWidget;
  if (w) {
    const ctx = (w as any).sessionContext;
    if (ctx?.session?.kernel) {
      return ctx.session.kernel as Kernel.IKernelConnection;
    }
  }
  // 2. No direct kernel from current widget
  return null;
}

/** Extract the current notebook id (作业目录名) from the URL path.
 *
 * 工作区由网页端以 /lab/tree/{notebook_id} 打开；chat 生成的文件必须落到该
 * notebook 目录（而非工作区根目录），因此自动创建的临时 notebook/kernel 应放在
 * {notebook_id}/ 下，与后端 persona 的 notebook_id 标记落地逻辑保持一致。
 */
function getNotebookIdFromUrl(): string | null {
  const m = window.location.pathname.match(/\/tree\/([^/?#]+)/);
  return m ? decodeURIComponent(m[1]) : null;
}

/** Async: get existing kernel or auto-create one. */
async function ensureKernel(): Promise<Kernel.IKernelConnection | null> {
  // 1. Try the current widget's kernel (fast path, no reconnect)
  const existing = getKernelSync();
  if (existing) return existing;

  if (!_jupyterApp) return null;

  // 2. Try to connect to an existing kernel from any running session
  for (const s of _jupyterApp.serviceManager.sessions.running()) {
    if (s.kernel?.id) {
      try {
        const conn = await _jupyterApp.serviceManager.sessions.connectTo({ model: s });
        return conn.kernel;
      } catch { /* Connection failed, try next session */ }
    }
  }

  // 3. No existing session — auto-create a new one
  // 临时 notebook 落在当前 notebook 作业目录下，避免「运行」生成的文件落到工作区根目录
  const nbId = getNotebookIdFromUrl();
  const path = nbId ? `${nbId}/ontomind_chat_temp.ipynb` : 'ontomind_chat_temp.ipynb';
  try {
    const session = await _jupyterApp.serviceManager.sessions.startNew({
      name: 'ontomind-chat',
      type: 'notebook',
      path,
      kernel: { name: 'python3' },
    });
    return session.kernel;
  } catch (err) {
    console.warn('[OntoMind Chat Exec] auto-create kernel failed:', err);
  }

  return null;
}

// ---------------------------------------------------------------------------
// Plugin definition
// ---------------------------------------------------------------------------

const plugin: JupyterFrontEndPlugin<void> = {
  id: PLUGIN_ID,
  autoStart: true,
  requires: [IRenderMimeRegistry],
  activate: (
    _app: JupyterFrontEnd,
    rendermime: IRenderMimeRegistry
  ) => {
    // Hold app reference for auto-creating kernel when no notebook is open
    _jupyterApp = _app;
    console.log('[OntoMind Chat Exec] activated');

    // Polling fallback: periodic scan catches code blocks that the
    // MutationObserver might miss (e.g. React innerHTML streaming).
    const pollTimer = setInterval(() => {
      processNewNode(document.body, rendermime);
    }, POLL_INTERVAL_MS);
    setTimeout(() => clearInterval(pollTimer), POLL_DURATION_MS);

    // MutationObserver: catches new DOM elements and class attribute
    // changes (language-* class may be added after element creation).
    const observer = new MutationObserver((mutations) => {
      for (const mutation of mutations) {
        if (mutation.type === 'childList') {
          for (const node of mutation.addedNodes) {
            if (node instanceof HTMLElement) {
              processNewNode(node, rendermime);
            }
          }
        } else if (
          mutation.type === 'attributes' &&
          mutation.attributeName === 'class'
        ) {
          const target = mutation.target as HTMLElement;
          if (target.tagName === 'CODE') {
            const pre = target.parentElement;
            if (pre && pre.tagName === 'PRE') {
              processNewNode(pre, rendermime);
            }
          } else if (target.tagName === 'PRE') {
            processNewNode(target, rendermime);
          }
        }
      }
    });

    observer.observe(document.body, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ['class'],
    });

    // Initial scan for pre-existing chat messages
    processNewNode(document.body, rendermime);
  },
};

// ---------------------------------------------------------------------------
// DOM processing
// ---------------------------------------------------------------------------

function processNewNode(
  root: HTMLElement,
  rendermime: IRenderMimeRegistry
): void {
  const preElements = root.querySelectorAll<HTMLElement>(
    `pre:not([${PROCESSED_ATTR}])`
  );

  for (const preEl of preElements) {
    // Skip notebook cells — those are already executable
    if (preEl.closest('.jp-Notebook, .jp-Cell')) {
      continue;
    }

    const codeEl = preEl.querySelector<HTMLElement>('code');
    if (!codeEl || codeEl.hasAttribute(PROCESSED_ATTR)) {
      continue;
    }

    preEl.setAttribute(PROCESSED_ATTR, 'true');
    codeEl.setAttribute(PROCESSED_ATTR, 'true');

    enhanceCodeBlock(preEl, codeEl, rendermime);
  }
}

// ---------------------------------------------------------------------------
// Code block enhancement
// ---------------------------------------------------------------------------

function enhanceCodeBlock(
  preEl: HTMLElement,
  codeEl: HTMLElement,
  rendermime: IRenderMimeRegistry
): void {
  const code = codeEl.textContent || '';

  // ---- Build DOM ----

  const wrapper = document.createElement('div');
  wrapper.className = 'ontomind-cb';

  // Code content
  const codeBlock = preEl.cloneNode(true) as HTMLElement;
  codeBlock.className = 'ontomind-cb-code';

  // Action buttons (bottom-right corner)
  const actions = document.createElement('div');
  actions.className = 'ontomind-cb-actions';

  const runBtn = document.createElement('button');
  runBtn.className = 'ontomind-cb-act-btn run';
  runBtn.textContent = '▶';
  runBtn.title = '运行';

  const stopBtn = document.createElement('button');
  stopBtn.className = 'ontomind-cb-act-btn stop';
  stopBtn.textContent = '■';
  stopBtn.title = '停止';

  actions.appendChild(runBtn);
  actions.appendChild(stopBtn);

  // Output area
  const outputArea = document.createElement('div');
  outputArea.className = 'ontomind-cb-output';
  outputArea.style.display = 'none';

  // Assemble
  wrapper.appendChild(codeBlock);
  wrapper.appendChild(actions);
  wrapper.appendChild(outputArea);
  preEl.replaceWith(wrapper);

  // ---- State ----
  let running = false;
  let outputLineCount = 0;
  /** Track the kernel used for execution so Stop can interrupt it. */
  let activeKernel: Kernel.IKernelConnection | null = null;

  // ---- Kernel detection ----
  const updateButtonState = () => {
    const kernel = getKernelSync();
    if (running) {
      runBtn.disabled = true;
      stopBtn.classList.remove('disabled');
    } else if (!kernel) {
      runBtn.disabled = false;
      runBtn.title = '▶ 运行（将自动创建内核）';
      stopBtn.classList.add('disabled');
    } else {
      runBtn.disabled = false;
      runBtn.title = '执行代码';
      stopBtn.classList.add('disabled');
    }
  };

  updateButtonState();

  // ---- Run ----
  runBtn.addEventListener('click', async () => {
    const kernel = await ensureKernel();
    if (!kernel) {
      updateButtonState();
      return;
    }

    // Start execution
    running = true;
    outputLineCount = 0;
    activeKernel = kernel;
    runBtn.textContent = '⏳';
    stopBtn.classList.remove('disabled');
    outputArea.style.display = 'block';
    outputArea.innerHTML =
      '<div class="ontomind-cb-status running">⏳ 执行中...</div>';

    const startTime = Date.now();

    try {
      const future = kernel.requestExecute({ code });

      future.onIOPub = (msg) => {
        if (outputLineCount >= MAX_OUTPUT_LINES) return;

        switch (msg.header.msg_type) {
          case 'stream': {
            const name = (msg.content as any).name || 'stdout';
            const text = (msg.content as any).text || '';
            appendTextOutput(outputArea, text, name);
            outputLineCount += text.split('\n').length;
            break;
          }
          case 'error': {
            const traceback = (msg.content as any).traceback || [];
            const evalue = (msg.content as any).evalue || '';
            const errorText = stripAnsi(traceback.join('\n') || evalue);
            appendErrorOutput(outputArea, errorText);
            outputLineCount += errorText.split('\n').length;
            break;
          }
          case 'display_data':
          case 'execute_result': {
            appendRichOutput(outputArea, msg.content as any, rendermime);
            outputLineCount += 1;
            break;
          }
        }
      };

      future.done
        .then((reply) => {
          const elapsed = ((Date.now() - startTime) / 1000).toFixed(1);
          const status = (reply as any)?.content?.status;
          if (status === 'error') {
            updateStatus(outputArea, `✗ 执行错误 (${elapsed}s)`, 'error');
          } else if (status === 'aborted') {
            updateStatus(outputArea, `⏸ 已中断 (${elapsed}s)`, 'error');
          } else {
            updateStatus(outputArea, `✓ 完成 (${elapsed}s)`, 'done');
          }
          if (outputLineCount >= MAX_OUTPUT_LINES) {
            appendTruncatedNote(outputArea, outputLineCount);
          }
        })
        .catch((err: any) => {
          updateStatus(
            outputArea,
            err?.message === 'Kernel interrupted' ? '⏸ 已中断' : `✗ 执行错误: ${err}`,
            'error'
          );
        })
        .finally(() => {
          activeKernel = null;
          running = false;
          runBtn.textContent = '▶';
          updateButtonState();
        });
    } catch (err: any) {
      appendErrorOutput(outputArea, `执行失败: ${err.message}`);
      updateStatus(outputArea, '✗ 错误', 'error');
      activeKernel = null;
      running = false;
      runBtn.textContent = '▶';
      updateButtonState();
    }
  });

  // ---- Stop ----
  stopBtn.addEventListener('click', async () => {
    // Use the tracked activeKernel from the Run handler.
    // Fall back to sync lookup + ensureKernel in case of race conditions.
    let kernel: Kernel.IKernelConnection | null =
      activeKernel || getKernelSync();
    if (!kernel) {
      try {
        kernel = await ensureKernel();
      } catch { /* ignore */ }
    }
    if (kernel) {
      // Visual feedback: show "stopping..." immediately
      updateStatus(outputArea, '⏸ 正在中断...', 'running');
      stopBtn.classList.add('disabled');
      try {
        await kernel.interrupt();
      } catch (e) {
        // If interrupt throws (e.g. kernel already dead), still update UI
        console.warn('[OntoMind Chat Exec] interrupt error:', e);
        updateStatus(outputArea, '⏸ 内核连接已断开', 'error');
      }
    } else {
      // No kernel found — notify user
      updateStatus(outputArea, '⚠ 未找到可用的内核', 'error');
      outputArea.style.display = 'block';
    }
  });

  // Cleanup when code block is removed from DOM
  const cleanupObserver = new MutationObserver(() => {
    if (!wrapper.isConnected) {
      cleanupObserver.disconnect();
    }
  });
  cleanupObserver.observe(wrapper.parentElement || document.body, {
    childList: true,
  });
}

// ---------------------------------------------------------------------------
// Output helpers
// ---------------------------------------------------------------------------

function appendTextOutput(
  container: HTMLElement,
  text: string,
  name: string
): void {
  const div = document.createElement('pre');
  div.className = name === 'stderr' ? 'ontomind-cb-stderr' : 'ontomind-cb-stdout';
  div.textContent = stripAnsi(text);
  container.appendChild(div);
}

function appendErrorOutput(container: HTMLElement, text: string): void {
  const div = document.createElement('pre');
  div.className = 'ontomind-cb-error';
  div.textContent = stripAnsi(text);
  container.appendChild(div);
}

function appendRichOutput(
  container: HTMLElement,
  content: { data?: Record<string, any> },
  rendermime: IRenderMimeRegistry
): void {
  const data = content.data;
  if (!data || Object.keys(data).length === 0) return;

  const wrapper = document.createElement('div');
  wrapper.className = 'ontomind-cb-rich';

  // Prefer HTML (tables, styled outputs), then plain text
  const mimeType = data['text/html']
    ? 'text/html'
    : data['text/plain']
      ? 'text/plain'
      : Object.keys(data)[0];

  try {
    // For HTML, set innerHTML directly — avoids rendermime widget lifecycle issues
    if (mimeType === 'text/html') {
      const html = Array.isArray(data['text/html'])
        ? data['text/html'].join('')
        : data['text/html'];
      wrapper.innerHTML = html;
      container.appendChild(wrapper);
      return;
    }

    const model = rendermime.createModel({ data, trusted: true });
    const renderer = rendermime.createRenderer(mimeType);
    // Attach to DOM first so renderer can measure/layout properly
    container.appendChild(wrapper);
    renderer
      .renderModel(model)
      .then(() => {
        if (renderer.node) {
          wrapper.appendChild(renderer.node);
        }
      })
      .catch(() => {
        wrapper.textContent = stripAnsi(data['text/plain'] || JSON.stringify(data));
      });
  } catch {
    wrapper.textContent = stripAnsi(data['text/plain'] || JSON.stringify(data));
    container.appendChild(wrapper);
  }
}

function updateStatus(container: HTMLElement, text: string, cls: string): void {
  const status = container.querySelector('.ontomind-cb-status') as HTMLElement;
  if (status) {
    status.textContent = text;
    status.className = `ontomind-cb-status ${cls}`;
  }
}

function appendTruncatedNote(container: HTMLElement, total: number): void {
  const div = document.createElement('div');
  div.className = 'ontomind-cb-truncated';
  div.textContent = `... 输出过长已截断（显示 ${MAX_OUTPUT_LINES}/${total} 行）`;
  container.appendChild(div);
}

// ---------------------------------------------------------------------------
// Utilities
// ---------------------------------------------------------------------------

/** Strip ANSI escape codes from a string. */
function stripAnsi(text: string): string {
  // Matches CSI sequences: ESC [ ... <letter>
  // Also matches OSC sequences: ESC ] ... BEL|ST
  return text
    .replace(/\x1b\[[0-9;]*[A-Za-z]/g, '')
    .replace(/\x1b\][^\x07\x1b]*(\x07|\x1b\\)/g, '')
    .replace(/\x1b[PX^_][^\x1b]*\x1b\\/g, '');
}

// ---------------------------------------------------------------------------
// Export
// ---------------------------------------------------------------------------

export default plugin;
