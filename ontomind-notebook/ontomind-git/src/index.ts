/**
 * ontomind-git — Notebook 全局 Git 同步 JupyterLab 扩展
 *
 * 在 Launcher 添加「Git 同步」项，打开全局 Git 面板：
 *   - 仓库根 = 当前用户工作区（JUPYTER_SERVER_ROOT）
 *   - 文件树跟随左侧文件浏览器的当前目录，只显示当前 Notebook 工程文件夹下的文件，
 *     支持勾选后选择性 push / pull
 * 后端为 ontomind_git jupyter-server 扩展（同源 /ontomind-git/*）。
 */
import {
  JupyterFrontEnd,
  JupyterFrontEndPlugin,
} from '@jupyterlab/application';

import { MainAreaWidget } from '@jupyterlab/apputils';

import { ILauncher } from '@jupyterlab/launcher';

import { ServerConnection } from '@jupyterlab/services';

import { URLExt } from '@jupyterlab/coreutils';

import { IDefaultFileBrowser } from '@jupyterlab/filebrowser';

import type { FileBrowser } from '@jupyterlab/filebrowser';

import { Widget } from '@lumino/widgets';

import { LabIcon } from '@jupyterlab/ui-components';

import '../style/index.css';

// ---------------------------------------------------------------------------
// Constants & types
// ---------------------------------------------------------------------------

const PLUGIN_ID = 'ontomind-git:plugin';

// GitLab 品牌 Logo，作为 Launcher「Git 同步」卡片的图标（显示在文字上方）
const GITLAB_LOGO_SVG =
  '<svg viewBox="0 0 512 512" xmlns="http://www.w3.org/2000/svg">' +
  '<path fill="#FC6D26" d="M503.5 204.6L502.8 202.8L433.1 21.02C431.7 17.45 429.2 14.43 ' +
  '425.9 12.38C423.5 10.83 420.8 9.865 417.9 9.57C415.1 9.275 412.2 9.653 409.5 10.68C406.8 ' +
  '11.7 404.4 13.34 402.4 15.46C400.5 17.58 399.1 20.13 398.3 22.9L351.3 166.9H160.8L113.7 ' +
  '22.9C112.9 20.13 111.5 17.59 109.6 15.47C107.6 13.35 105.2 11.72 102.5 10.7C99.86 9.675 ' +
  '96.98 9.295 94.12 9.587C91.26 9.878 88.51 10.83 86.08 12.38C82.84 14.43 80.33 17.45 78.92 ' +
  '21.02L9.267 202.8L8.543 204.6C-1.484 230.8-2.72 259.6 5.023 286.6C12.77 313.5 29.07 337.3 ' +
  '51.47 354.2L51.74 354.4L52.33 354.8L158.3 434.3L210.9 474L242.9 498.2C246.6 500.1 251.2 ' +
  '502.5 255.9 502.5C260.6 502.5 265.2 500.1 268.9 498.2L300.9 474L353.5 434.3L460.2 354.4L460.5 ' +
  '354.1C482.9 337.2 499.2 313.5 506.1 286.6C514.1 259.6 512.7 230.8 503.5 204.6z"/></svg>';

const gitlabIcon = new LabIcon({
  name: 'ontomind-git:gitlab',
  svgstr: GITLAB_LOGO_SVG,
});

interface ConfigResponse {
  bound: boolean;
  repoUrl?: string;
  branch?: string;
  projectPath?: string;
}

interface TreeEntry {
  path: string;
  type: 'dir' | 'file';
}

interface TreeResponse {
  entries: TreeEntry[];
}

interface StatusResponse {
  bound: boolean;
  branch?: string;
  status?: string;
  log?: string;
}

interface OpResult {
  ok: boolean;
  stdout?: string;
  stderr?: string;
  commitHash?: string;
}

interface TreeNode {
  name: string;
  path: string;
  type: 'dir' | 'file';
  children: TreeNode[];
}

// ---------------------------------------------------------------------------
// Server request helper
// ---------------------------------------------------------------------------

async function api<T>(path: string, query?: Record<string, string>, init?: RequestInit): Promise<T> {
  const settings = ServerConnection.makeSettings();
  let url = URLExt.join(settings.baseUrl, 'ontomind-git', path);
  if (query) {
    const qs = Object.entries(query)
      .map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(v)}`)
      .join('&');
    url += `?${qs}`;
  }
  const headers = new Headers(init?.headers);
  if (init?.body && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json');
  }
  const resp = await ServerConnection.makeRequest(url, { ...init, headers }, settings);
  if (!resp.ok) {
    const text = await resp.text();
    let msg = text || resp.statusText;
    try {
      // tornado APIHandler 错误体形如 {"message": ...}，提取可读信息
      const j = JSON.parse(text);
      msg = j.message || j.reason || text || resp.statusText;
    } catch {
      // 非 JSON 错误体，保留原文
    }
    throw new Error(msg);
  }
  return (await resp.json()) as T;
}

function buildTree(entries: TreeEntry[]): TreeNode[] {
  const roots: TreeNode[] = [];
  const map = new Map<string, TreeNode>();
  for (const e of entries) {
    const segments = e.path.split('/').filter(Boolean);
    let parent: TreeNode | null = null;
    let parentPath = '';
    for (let i = 0; i < segments.length; i++) {
      const seg = segments[i];
      const full = parentPath ? `${parentPath}/${seg}` : seg;
      const isLeaf = i === segments.length - 1;
      const type: 'dir' | 'file' = isLeaf ? e.type : 'dir';
      let node = map.get(full);
      if (!node) {
        node = { name: seg, path: full, type, children: [] };
        map.set(full, node);
        if (parent) {
          parent.children.push(node);
        } else {
          roots.push(node);
        }
      } else if (isLeaf) {
        node.type = e.type;
      }
      parent = node;
      parentPath = full;
    }
  }
  return roots;
}

// ---------------------------------------------------------------------------
// Git panel widget
// ---------------------------------------------------------------------------

class GitPanel extends Widget {
  private treeHost: HTMLElement;
  private statusHost: HTMLElement;
  private infoHost: HTMLElement;
  private resultHost: HTMLElement;
  private msgInput: HTMLTextAreaElement;
  private _pathChangedSlot: (() => void) | null = null;

  constructor(private browser: FileBrowser) {
    super();
    this.addClass('ontomind-git-panel');

    const root = document.createElement('div');
    root.className = 'ontomind-git-root';

    // 信息栏 + 操作按钮
    const bar = document.createElement('div');
    bar.className = 'ontomind-git-bar';
    this.infoHost = document.createElement('div');
    this.infoHost.className = 'ontomind-git-info';
    bar.appendChild(this.infoHost);

    const actions = document.createElement('div');
    actions.className = 'ontomind-git-actions';
    actions.appendChild(this.makeButton('初始化', () => this.doInit()));
    actions.appendChild(this.makeButton('拉取', () => this.doPull()));
    actions.appendChild(this.makeButton('推送选中', () => this.doPush(), 'primary'));
    actions.appendChild(this.makeButton('刷新', () => this.refresh()));
    bar.appendChild(actions);
    root.appendChild(bar);

    // 操作结果（init/pull/push 的结果；refresh 只刷新状态区、不覆盖这里）
    const resultLabel = document.createElement('div');
    resultLabel.className = 'ontomind-git-section';
    resultLabel.textContent = '操作结果';
    this.resultHost = document.createElement('div');
    this.resultHost.className = 'ontomind-git-result';
    root.appendChild(resultLabel);
    root.appendChild(this.resultHost);

    // 提交说明输入（push 时作为 commit message，可选）
    const msgWrap = document.createElement('div');
    msgWrap.className = 'ontomind-git-msg-wrap';
    const msgLabel = document.createElement('div');
    msgLabel.className = 'ontomind-git-section';
    msgLabel.textContent = '提交说明（可选）';
    this.msgInput = document.createElement('textarea');
    this.msgInput.className = 'ontomind-git-msg-input';
    this.msgInput.rows = 2;
    this.msgInput.placeholder = '留空则自动使用「用户名 提交于 时间」';
    msgWrap.appendChild(msgLabel);
    msgWrap.appendChild(this.msgInput);
    root.appendChild(msgWrap);

    // 文件树
    const treeLabel = document.createElement('div');
    treeLabel.className = 'ontomind-git-section';
    treeLabel.textContent = '当前目录文件（勾选后推送）';
    root.appendChild(treeLabel);
    this.treeHost = document.createElement('div');
    this.treeHost.className = 'ontomind-git-tree';
    root.appendChild(this.treeHost);

    // 状态 / 日志
    const statusLabel = document.createElement('div');
    statusLabel.className = 'ontomind-git-section';
    statusLabel.textContent = '状态 / 最近提交';
    root.appendChild(statusLabel);
    this.statusHost = document.createElement('div');
    this.statusHost.className = 'ontomind-git-status';
    root.appendChild(this.statusHost);

    this.node.appendChild(root);
    // 跟随左侧文件浏览器的当前目录，用户导航时自动刷新文件树
    this._pathChangedSlot = () => { void this.refresh(); };
    this.browser.model.pathChanged.connect(this._pathChangedSlot);
    void this.refresh();
  }

  dispose(): void {
    if (this._pathChangedSlot) {
      this.browser.model.pathChanged.disconnect(this._pathChangedSlot);
      this._pathChangedSlot = null;
    }
    super.dispose();
  }

  /** 左侧文件浏览器当前目录（相对用户工作区根，无首尾斜杠）；根目录返回 '' */
  private currentFolder(): string {
    const p = this.browser.model.path || '';
    return p.replace(/^\/+|\/+$/g, '');
  }

  private makeButton(label: string, onClick: () => void, kind: 'normal' | 'primary' = 'normal'): HTMLButtonElement {
    const b = document.createElement('button');
    b.className = `ontomind-git-btn${kind === 'primary' ? ' primary' : ''}`;
    b.textContent = label;
    b.addEventListener('click', () => void onClick());
    return b;
  }

  async refresh(): Promise<void> {
    const folder = this.currentFolder();
    this.statusHost.textContent = '加载中...';
    try {
      const [config, status] = await Promise.all([
        api<ConfigResponse>('config'),
        api<StatusResponse>('status', folder ? { path: folder } : undefined),
      ]);
      if (config.bound) {
        this.infoHost.innerHTML = `分支 <b>${config.branch || '-'}</b> · ${config.repoUrl || ''}`
          + (folder ? ` · 目录 <b>${folder}</b>` : '');
      } else {
        this.infoHost.innerHTML = '<span class="ontomind-git-warn">未配置 Git 连接，请先在 Notebook AI 首页配置</span>';
      }
      if (folder) {
        const tree = await api<TreeResponse>('tree', { path: folder });
        this.renderTree(tree.entries || []);
      } else {
        this.treeHost.textContent = '请在左侧文件浏览器进入某个 Notebook 工程文件夹';
      }
      if (status.bound) {
        this.statusHost.innerHTML = '';
        this.appendStatusBlock('变更', status.status || '无未提交变更');
        this.appendStatusBlock('最近提交', status.log || '');
      } else {
        this.statusHost.textContent = '本地仓库未初始化，点击「初始化」建立连接';
      }
    } catch (e) {
      this.statusHost.textContent = `加载失败: ${(e as Error).message}`;
    }
  }

  private renderTree(entries: TreeEntry[]): void {
    this.treeHost.innerHTML = '';
    if (entries.length === 0) {
      this.treeHost.textContent = '工作区暂无文件';
      return;
    }
    const roots = buildTree(entries);
    for (const n of roots) {
      this.treeHost.appendChild(this.renderNode(n));
    }
  }

  private renderNode(node: TreeNode): HTMLElement {
    const row = document.createElement('div');
    row.className = `ontomind-git-node ${node.type}`;

    const indent = document.createElement('span');
    indent.className = 'ontomind-git-indent';
    indent.style.paddingLeft = `${(node.path.split('/').length - 1) * 16}px`;
    row.appendChild(indent);

    const cb = document.createElement('input');
    cb.type = 'checkbox';
    cb.dataset.path = node.path;
    row.appendChild(cb);

    if (node.type === 'dir') {
      const toggle = document.createElement('span');
      toggle.className = 'ontomind-git-toggle';
      toggle.textContent = '▾';
      const body = document.createElement('div');
      body.className = 'ontomind-git-children';
      for (const child of node.children) {
        body.appendChild(this.renderNode(child));
      }
      const label = document.createElement('span');
      label.className = 'ontomind-git-label dir';
      label.textContent = node.name;
      toggle.addEventListener('click', () => {
        const collapsed = body.style.display === 'none';
        body.style.display = collapsed ? '' : 'none';
        toggle.textContent = collapsed ? '▾' : '▸';
      });
      cb.addEventListener('change', () => {
        body.querySelectorAll<HTMLInputElement>('input[type=checkbox]')
          .forEach((c) => { c.checked = cb.checked; });
      });
      row.appendChild(toggle);
      row.appendChild(label);
      const wrapper = document.createElement('div');
      wrapper.appendChild(row);
      wrapper.appendChild(body);
      return wrapper;
    }

    const label = document.createElement('span');
    label.className = 'ontomind-git-label file';
    label.textContent = node.name;
    row.appendChild(label);
    return row;
  }

  private selectedPaths(): string[] {
    const checked: string[] = [];
    this.treeHost.querySelectorAll<HTMLInputElement>('input[type=checkbox]')
      .forEach((cb) => { if (cb.checked) { checked.push(cb.dataset.path || ''); } });
    // 去重：若某目录已被选中，去掉其下的子路径
    return checked.filter((p) => !checked.some(
      (q) => q !== p && q !== '' && p.startsWith(q + '/')
    ));
  }

  private appendStatusBlock(title: string, content: string): void {
    const wrap = document.createElement('div');
    wrap.className = 'ontomind-git-status-block';
    const h = document.createElement('div');
    h.className = 'ontomind-git-status-title';
    h.textContent = title;
    const pre = document.createElement('pre');
    pre.textContent = content || '-';
    wrap.appendChild(h);
    wrap.appendChild(pre);
    this.statusHost.appendChild(wrap);
  }

  private async doInit(): Promise<void> {
    await this.runOp('init', null, '初始化完成');
  }

  private async doPull(): Promise<void> {
    await this.runOp('pull', null, '拉取完成');
  }

  private async doPush(): Promise<void> {
    const folder = this.currentFolder();
    const rel = this.selectedPaths();
    if (rel.length === 0) {
      this.resultHost.textContent = '请先勾选要推送的文件或目录';
      return;
    }
    // 面板展示的是相对当前目录的路径，push 需还原为相对仓库根的全路径
    const paths = rel.map((p) => (folder ? `${folder}/${p}` : p));
    const message = this.msgInput.value.trim();
    await this.runOp('push', { paths, message: message || undefined }, '推送完成');
  }

  private async runOp(op: string, body: Record<string, unknown> | null, doneMsg: string): Promise<void> {
    this.resultHost.textContent = `${op} 执行中...`;
    try {
      const r = await api<OpResult>(op, undefined, {
        method: 'POST',
        body: body ? JSON.stringify(body) : undefined,
      });
      const text = r.ok
        ? `${doneMsg}${r.commitHash ? ` · commit ${r.commitHash.slice(0, 12)}` : ''}\n${r.stdout || ''}`
        : `操作失败:\n${r.stderr || r.stdout || ''}`;
      this.resultHost.textContent = text;
      await this.refresh();
    } catch (e) {
      this.resultHost.textContent = `操作失败: ${(e as Error).message}`;
    }
  }
}

// ---------------------------------------------------------------------------
// Plugin definition
// ---------------------------------------------------------------------------

const plugin: JupyterFrontEndPlugin<void> = {
  id: PLUGIN_ID,
  autoStart: true,
  requires: [ILauncher, IDefaultFileBrowser],
  activate: (app: JupyterFrontEnd, launcher: ILauncher, browser: FileBrowser) => {
    const command = 'ontomind-git:open';

    app.commands.addCommand(command, {
      label: 'Git 同步',
      caption: 'Git 同步（选择性 push / pull 当前 Notebook 工程文件夹的文件）',
      icon: gitlabIcon,
      execute: async () => {
        // 复用已打开的实例
        for (const w of app.shell.widgets('main')) {
          if (w.id === 'ontomind-git-panel') {
            app.shell.activateById(w.id);
            await (w as MainAreaWidget<GitPanel>).content.refresh();
            return;
          }
        }
        const panel = new GitPanel(browser);
        const widget = new MainAreaWidget<GitPanel>({ content: panel });
        widget.id = 'ontomind-git-panel';
        widget.title.label = 'Git 同步';
        widget.title.closable = true;
        app.shell.add(widget, 'main');
        app.shell.activateById(widget.id);
      },
    });

    launcher.add({ command, category: 'Other', rank: 0 });

    console.log('[OntoMind Git] activated');
  },
};

export default plugin;
