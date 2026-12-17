"""固化 JupyterLab 配置（替代运行时的 echo >> 追加）"""
import json, os

cfg_dir = '/home/jovyan/.jupyter'
os.makedirs(cfg_dir, exist_ok=True)

with open(f'{cfg_dir}/jupyter_lab_config.py', 'w') as f:
    f.write('''import sys
sys.path.insert(0, "/home/jovyan/.jupyter")
c.ServerApp.password = ""
c.ServerApp.allow_origin = "*"
c.ServerApp.allow_origin_pat = ".*"
c.ServerApp.disable_check_xsrf = True
c.ServerApp.root_dir = "/home/jovyan/work"
c.ServerApp.open_browser = False
c.ServerApp.trust_xheaders = True
c.ServerApp.tornado_settings = {"headers": {"X-Frame-Options": "ALLOWALL"}}
c.LabServerApp.workspaces_dir = "/tmp/jupyterlab-workspaces"
c.LabApp.collaborative = False

# === jupyter-collaboration 5.0.x SQLite YStore 配置 ===
# 配置项是 SQLiteYStore.db_path（文件路径，不是目录），
# 默认值 .jupyter_ystore.db（相对路径，在 CWD 下创建）。
#
# jupyter_server_ydoc 3.0.2 已修复历史 bug：YDocExtension 实例化 YStore 时
#   partial(self.ystore_class, config=self.config) 传入了 config，
#   因此 c.SQLiteYStore.db_path 配置项现在真正生效。
#   此处写绝对路径，避免 CWD 不可写时报 "unable to open database file"。
c.SQLiteYStore.db_path = "/home/jovyan/.local/share/jupyter/jupyter_ystore.db"

# === PersonaManager 配置 ===
# 设置 OntoMind 为默认 persona（替代默认的 Jupyternaut）
# persona ID 格式: jupyter-ai-personas::<module>::<class>
c.PersonaManager.default_persona_id = "jupyter-ai-personas::ontomind_persona::OntoMindUnifiedPersona"

# === Git 同步 + chat 导出的服务端扩展 ===
c.ServerApp.jpserver_extensions = {"ontomind_git": True, "ontomind_chat": True}
''')

# === Git 同步服务端扩展：写入 jupyter_server_config.py ===
# 关键：多用户链路走 jupyterhub-singleuser（JupyterHub 5.x），底层是 jupyter_server.ServerApp，
# 只读 jupyter_server_config.py，不读 jupyter_lab_config.py。
# 若只在 jupyter_lab_config.py 里注册 jpserver_extensions，扩展永远不会被加载 → /ontomind-git/* 404。
# 这里单独写一份 server 配置（含 sys.path 注入 + 扩展注册），两种启动方式都覆盖：
#   - jupyter lab（LabApp）：读 jupyter_lab_config.py + jupyter_server_config.py
#   - jupyterhub-singleuser（ServerApp）：只读 jupyter_server_config.py
with open(f'{cfg_dir}/jupyter_server_config.py', 'w') as f:
    f.write('''import sys
sys.path.insert(0, "/home/jovyan/.jupyter")

# === 多用户链路（jupyterhub-singleuser / ServerApp）只读本文件，不读 jupyter_lab_config.py ===
# 以下 ServerApp 代理/安全相关配置必须写在这里才生效（jupyter_lab_config.py 里的会被忽略）。
# 缺失会导致经 Hub 反向代理访问时：workspace/设置等 PUT 请求因 XSRF token 不匹配被 403 拒绝，
# 浏览器控制台刷「Fetch 加载失败：PUT /api/workspaces、/api/settings」。

# 关掉 XSRF 校验（经 Hub proxy 转发时 XSRF token 无法正确回传，导致 PUT 被 403）
c.ServerApp.disable_check_xsrf = True

# 允许跨域 + 信任代理头（Hub proxy 转发 + X-Forwarded-*）
c.ServerApp.allow_origin = "*"
c.ServerApp.allow_origin_pat = ".*"
c.ServerApp.trust_xheaders = True

# 允许 iframe 内嵌（供平台前端内嵌 Notebook 场景）
c.ServerApp.tornado_settings = {"headers": {"X-Frame-Options": "ALLOWALL"}}

# Git 同步服务端扩展（/ontomind-git/*）+ chat 导出扩展（/ontomind-chat/*）
c.ServerApp.jpserver_extensions = {"ontomind_git": True, "ontomind_chat": True}

# PersonaManager 默认 persona（多用户链路走 jupyterhub-singleuser 只读本文件）
# persona ID 格式: jupyter-ai-personas::<module>::<class>
c.PersonaManager.default_persona_id = "jupyter-ai-personas::ontomind_persona::OntoMindUnifiedPersona"

# === YDoc 协作持久化（chat 历史）===
# 多用户链路只读本文件，SQLiteYStore / BaseFileIdManager 配置必须写在这里才生效
# （jupyter_lab_config.py 里的会被忽略）。
# 默认指向容器内 .local/share/jupyter（易失）；write-jai-config.sh 启动时按每用户
# 目录覆盖为共享卷上的持久路径（${USER_DIR}/.jupyter/...），保证历史 chat 跨容器
# 重启可重新打开（否则 ystore.db 随 DockerSpawner.remove=True 丢失，重开 .chat 报
# "Failed to initialize the document"）。两者必须一起持久化，避免「ystore 在、
# file_id 映射丢」导致 "No path found for file ID"。
# 注：file_id 映射的配置段是 BaseFileIdManager（jupyter_server_fileid 0.9.3 里
#   没有 FileIdManager 这个类，实际类是 ArbitraryFileIdManager/LocalFileIdManager，
#   traitlets 沿 MRO 读 BaseFileIdManager 段，写该段对任意子类都生效）。
c.SQLiteYStore.db_path = "/home/jovyan/.local/share/jupyter/jupyter_ystore.db"
c.BaseFileIdManager.db_path = "/home/jovyan/.local/share/jupyter/file_id_manager.db"
''')

ws_dir = f'{cfg_dir}/lab/user-settings/@jupyterlab/workspaces-extension'
os.makedirs(ws_dir, exist_ok=True)
with open(f'{ws_dir}/plugin.jupyterlab-settings', 'w') as f:
    json.dump({'autoRestore': False}, f)

# jupyter_ystore.db 的父目录（必须在 chown 前创建，Dockerfile 后续统一 chown 到 jovyan）
os.makedirs('/home/jovyan/.local/share/jupyter', exist_ok=True)

# === 自动加载 jupysql (%%sql magic) ===
# jupysql 提供 %%sql cell magic，需要在每个 kernel 启动时 %load_ext sql
# 通过 IPython startup 脚本自动加载，用户无需手动执行
#
# ⚠️  关键：startup 脚本是普通 .py 文件，不能直接写 %load_ext（% 不是有效 Python 语法）
#   必须用 IPython.get_ipython().run_line_magic('load_ext', 'sql') 包装
#   或用 ipython.magic() 上下文管理器（需要 IPython 8.0+）
startup_dir = '/home/jovyan/.ipython/profile_default/startup'
os.makedirs(startup_dir, exist_ok=True)
with open(f'{startup_dir}/01-jupysql.py', 'w') as f:
    f.write('''# 自动加载 jupysql %%sql magic（通过 IPython API 而非 %magic 语法）
try:
    from IPython import get_ipython
    ip = get_ipython()
    if ip is not None:
        ip.run_line_magic("load_ext", "sql")
except Exception as e:
    print(f"[jupysql] load failed: {e}")
''')

# === matplotlib 中文字体自动配置 ===
# 解决 Linux 容器默认 DejaVu Sans 字体不含中文字形，导致图表中文/负号显示为方框的问题。
# 通过 IPython startup 脚本在 kernel 启动时自动设置 rcParams，
# 用户代码即使不写 plt.rcParams 也能正常显示中文。
# 字体优先级：WenQuanYi Micro Hei（容器已装 fonts-wqy-microhei）> Noto Sans CJK SC > SimHei（Windows）> DejaVu Sans（兜底）
# 注：WenQuanYi Micro Hei 无 bold 字重，fontweight='bold' 会触发 findfont 警告（仅提示，文字仍正常显示），
#     已通过 logging 将 font_manager 日志级别提到 ERROR 来静默该警告。
with open(f'{startup_dir}/02-matplotlib-font.py', 'w') as f:
    f.write('''# matplotlib 中文字体 + 负号自动配置
try:
    import matplotlib
    import logging
    logging.getLogger('matplotlib.font_manager').setLevel(logging.ERROR)
    matplotlib.rcParams['font.sans-serif'] = ['WenQuanYi Micro Hei', 'Noto Sans CJK SC', 'SimHei', 'DejaVu Sans']
    matplotlib.rcParams['axes.unicode_minus'] = False  # 解决负号显示为方块
except Exception as e:
    print(f"[matplotlib font] config failed: {e}")
''')

# 禁用前端协作扩展（jupyterlab-chat 0.23.2 内置 YDoc 通信已足够，
# 不需要前端的 @jupyter/collaboration-extension 轮询文档协作房间）
labconfig_dir = f'{cfg_dir}/labconfig'
os.makedirs(labconfig_dir, exist_ok=True)
with open(f'{labconfig_dir}/page_config.json', 'w') as f:
    json.dump({'disabledExtensions': {'@jupyter/collaboration-extension': True}}, f)

print('JupyterLab config written')
