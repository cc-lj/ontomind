import { MainAreaWidget } from '@jupyterlab/apputils';
import { ILauncher } from '@jupyterlab/launcher';
import { ServerConnection } from '@jupyterlab/services';
import { URLExt } from '@jupyterlab/coreutils';
import { IDefaultFileBrowser } from '@jupyterlab/filebrowser';
import { Widget } from '@lumino/widgets';
import '../style/index.css';
// ---------------------------------------------------------------------------
// Constants & types
// ---------------------------------------------------------------------------
const PLUGIN_ID = 'ontomind-git:plugin';
// ---------------------------------------------------------------------------
// Server request helper
// ---------------------------------------------------------------------------
async function api(path, query, init) {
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
        }
        catch {
            // 非 JSON 错误体，保留原文
        }
        throw new Error(msg);
    }
    return (await resp.json());
}
function buildTree(entries) {
    const roots = [];
    const map = new Map();
    for (const e of entries) {
        const segments = e.path.split('/').filter(Boolean);
        let parent = null;
        let parentPath = '';
        for (let i = 0; i < segments.length; i++) {
            const seg = segments[i];
            const full = parentPath ? `${parentPath}/${seg}` : seg;
            const isLeaf = i === segments.length - 1;
            const type = isLeaf ? e.type : 'dir';
            let node = map.get(full);
            if (!node) {
                node = { name: seg, path: full, type, children: [] };
                map.set(full, node);
                if (parent) {
                    parent.children.push(node);
                }
                else {
                    roots.push(node);
                }
            }
            else if (isLeaf) {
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
    constructor(browser) {
        super();
        this.browser = browser;
        this._pathChangedSlot = null;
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
    dispose() {
        if (this._pathChangedSlot) {
            this.browser.model.pathChanged.disconnect(this._pathChangedSlot);
            this._pathChangedSlot = null;
        }
        super.dispose();
    }
    /** 左侧文件浏览器当前目录（相对用户工作区根，无首尾斜杠）；根目录返回 '' */
    currentFolder() {
        const p = this.browser.model.path || '';
        return p.replace(/^\/+|\/+$/g, '');
    }
    makeButton(label, onClick, kind = 'normal') {
        const b = document.createElement('button');
        b.className = `ontomind-git-btn${kind === 'primary' ? ' primary' : ''}`;
        b.textContent = label;
        b.addEventListener('click', () => void onClick());
        return b;
    }
    async refresh() {
        const folder = this.currentFolder();
        this.statusHost.textContent = '加载中...';
        try {
            const [config, status] = await Promise.all([
                api('config'),
                api('status'),
            ]);
            if (config.bound) {
                this.infoHost.innerHTML = `分支 <b>${config.branch || '-'}</b> · ${config.repoUrl || ''}`
                    + (folder ? ` · 目录 <b>${folder}</b>` : '');
            }
            else {
                this.infoHost.innerHTML = '<span class="ontomind-git-warn">未配置 Git 连接，请先在 Notebook AI 首页配置</span>';
            }
            if (folder) {
                const tree = await api('tree', { path: folder });
                this.renderTree(tree.entries || []);
            }
            else {
                this.treeHost.textContent = '请在左侧文件浏览器进入某个 Notebook 工程文件夹';
            }
            if (status.bound) {
                this.statusHost.innerHTML = '';
                this.appendStatusBlock('变更', status.status || '无未提交变更');
                this.appendStatusBlock('最近提交', status.log || '');
            }
            else {
                this.statusHost.textContent = '本地仓库未初始化，点击「初始化」建立连接';
            }
        }
        catch (e) {
            this.statusHost.textContent = `加载失败: ${e.message}`;
        }
    }
    renderTree(entries) {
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
    renderNode(node) {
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
                body.querySelectorAll('input[type=checkbox]')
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
    selectedPaths() {
        const checked = [];
        this.treeHost.querySelectorAll('input[type=checkbox]')
            .forEach((cb) => { if (cb.checked) {
            checked.push(cb.dataset.path || '');
        } });
        // 去重：若某目录已被选中，去掉其下的子路径
        return checked.filter((p) => !checked.some((q) => q !== p && q !== '' && p.startsWith(q + '/')));
    }
    appendStatusBlock(title, content) {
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
    async doInit() {
        await this.runOp('init', null, '初始化完成');
    }
    async doPull() {
        await this.runOp('pull', null, '拉取完成');
    }
    async doPush() {
        const folder = this.currentFolder();
        const rel = this.selectedPaths();
        if (rel.length === 0) {
            this.statusHost.textContent = '请先勾选要推送的文件或目录';
            return;
        }
        // 面板展示的是相对当前目录的路径，push 需还原为相对仓库根的全路径
        const paths = rel.map((p) => (folder ? `${folder}/${p}` : p));
        await this.runOp('push', { paths }, '推送完成');
    }
    async runOp(op, body, doneMsg) {
        this.statusHost.textContent = `${op} 执行中...`;
        try {
            const r = await api(op, undefined, {
                method: 'POST',
                body: body ? JSON.stringify(body) : undefined,
            });
            const text = r.ok
                ? `${doneMsg}${r.commitHash ? ` · commit ${r.commitHash.slice(0, 12)}` : ''}\n${r.stdout || ''}`
                : `操作失败:\n${r.stderr || r.stdout || ''}`;
            const pre = document.createElement('pre');
            pre.textContent = text;
            this.statusHost.innerHTML = '';
            this.statusHost.appendChild(pre);
            await this.refresh();
        }
        catch (e) {
            this.statusHost.textContent = `操作失败: ${e.message}`;
        }
    }
}
// ---------------------------------------------------------------------------
// Plugin definition
// ---------------------------------------------------------------------------
const plugin = {
    id: PLUGIN_ID,
    autoStart: true,
    requires: [ILauncher, IDefaultFileBrowser],
    activate: (app, launcher, browser) => {
        const command = 'ontomind-git:open';
        app.commands.addCommand(command, {
            label: 'Git 同步',
            caption: 'Git 同步（选择性 push / pull 当前 Notebook 工程文件夹的文件）',
            execute: async () => {
                // 复用已打开的实例
                for (const w of app.shell.widgets('main')) {
                    if (w.id === 'ontomind-git-panel') {
                        app.shell.activateById(w.id);
                        await w.content.refresh();
                        return;
                    }
                }
                const panel = new GitPanel(browser);
                const widget = new MainAreaWidget({ content: panel });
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
