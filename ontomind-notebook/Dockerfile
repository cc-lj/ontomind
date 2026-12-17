# =============================================================
# OntoMind MDP - JupyterLab Notebook AI
# Target: python:3.11-slim-bookworm (pip-only, no conda overhead)
# =============================================================
# Size optimization: switched from jupyter/minimal-notebook (~1.5GB
# base with full conda) to python:3.11-slim (~130MB base).
# JupyterLab + Jupyter AI v3 + Chat are installed via pip only.
# =============================================================

ARG PYTHON_BASE=ontomind/python-base:latest

# =============================================================
# Stage 1: Builder —— Node.js 仅存在于本阶段
# =============================================================
# Node.js 只用于：1) npm 编译 ontomind-chat-exec / ontomind-git 两个自定义扩展；
# 2) jupyter lab build 预编译前端资产。两者产物都落在 /usr/local/share/jupyter。
# Node.js 装在 /usr/bin、/usr/lib（tarball 解压，与 apt 位置一致），最终阶段只 COPY /usr/local，天然不含 nodejs。
# （此前单阶段里 nodejs 装在一层、后面 apt-get remove 只加白名单，~180MB 层数据仍残留在镜像。）
FROM ${PYTHON_BASE} AS builder

# 构建期禁用 .pyc（pip/patch/pre-warm import 阶段都不生成字节码）
ENV PYTHONDONTWRITEBYTECODE=1

# ---- Node.js（构建时依赖，最终镜像不含） ----
# NodeSource apt 源（deb.nodesource.com）国内直连会被 reset（curl 拉签名 key 报
# "Connection reset by peer"），改为从 npmmirror 二进制镜像直下 node v20 官方
# tarball（含 node+npm），与下方 .npmrc 的 npmmirror 源一致，国内稳定。
# 解压到 /usr（bin/lib），与 apt 安装位置一致——最终阶段只 COPY /usr/local，
# 天然不含 nodejs，不增大最终镜像。
# 校验 node/npm 装上（避免坏缓存层静默通过），并打印版本便于排查
RUN --mount=type=cache,id=node-dl,target=/root/.cache/node \
    NODE_VERSION=20.19.5 && \
    case "$(dpkg --print-architecture)" in \
        amd64) NODE_ARCH=x64 ;; \
        arm64) NODE_ARCH=arm64 ;; \
        *) echo "ERROR: unsupported arch $(dpkg --print-architecture)" >&2; exit 1 ;; \
    esac && \
    curl -fsSL "https://registry.npmmirror.com/-/binary/node/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-${NODE_ARCH}.tar.gz" \
        -o "/root/.cache/node/node-${NODE_ARCH}-${NODE_VERSION}.tar.gz" && \
    tar -xzf "/root/.cache/node/node-${NODE_ARCH}-${NODE_VERSION}.tar.gz" -C /usr --strip-components=1 && \
    node --version && npm --version

# ---- Install Jupyter + AI stack (pip-only, no conda) ----
# jupyter-ai[jupyternaut] v3 pulls: jupyterlab, jupyter-server, litellm, openai, etc.
# jupyterlab-chat: AI Chat side panel
# papermill + fastapi + uvicorn: executor service
# pandas + matplotlib: core data analysis (kept for AI persona generated code)
# pyiceberg: Apache Iceberg table format (Polaris catalog)
# plotly + seaborn: 交互式可视化与统计图表（构建时预装，避免用户手动安装）
# jupyterhub: provides jupyterhub-singleuser command for JupyterHub integration
# 作业开发常用库（P0 必备）:
#   - pyarrow: Parquet/Arrow 格式读写，pyiceberg 内存格式依赖
#   - openpyxl: Excel 读写，业务用户必备
#   - python-docx: Word 报告生成（docx），预装避免运行时 pip 下载
#   - jupyterlab-doc-reader-extension: 工作区双击 .docx/.doc/.pptx/.ppt/.rtf
#     直接在 JupyterLab 内转 PDF 预览（否则二进制被当 UTF-8 文本打开报
#     "File load Error: ... is not UTF-8 encoded"）。纯 py3-none-any 预编译轮子，
#     无需 jupyter lab build，自动拉 python-pptx/reportlab/pillow。
#   - fpdf2: PDF 报告生成（配合 fonts-wqy-microhei 中文字体）
#   - scipy: 科学计算（统计/优化/线性代数）
#   - scikit-learn: 机器学习基础（分类/回归/聚类）
#   - ipywidgets: 交互控件（滑块、进度条、按钮）
# ⚠️  jupyter-ai[jupyternaut] 会拉入 jupyter-server-documents (0.3.3),
#   该包与 JupyterHub 5.x 认证不兼容导致 /api/collaboration/room/* 403。
#   必须在 install 后显式卸载，用 jupyter-collaboration + pycrdt 替代。
# ⚠️  chat 面板依赖 YDoc 协作栈做文档持久化——必须安装 jupyter-collaboration
#   系列包并配置 SQLiteYStore.db_path，否则 pycrdt SQLite 报
#   "unable to open database file" 导致 chat 房间初始化失败。
RUN --mount=type=cache,id=uv-cache,target=/root/.cache/uv \
    uv pip install --system \
    -i https://mirrors.aliyun.com/pypi/simple \
    --trusted-host mirrors.aliyun.com \
    "jupyterlab==4.6.3" \
    "jupyter-ai[jupyternaut]==3.1.3" \
    "jupyterlab-chat==0.23.2" \
    "litellm==1.98.0" \
    "jupyter-collaboration==5.0.2" \
    "jupyter-collaboration-ui==3.0.2" \
    "jupyter-docprovider==3.0.2" \
    "jupyter-server-ydoc==3.0.2" \
    "jupyter-ydoc==4.1.1" \
    "jupyter_server_fileid==0.9.3" \
    "jupyterlab-doc-reader-extension==1.1.12" \
    sqlalchemy \
    openai \
    pandas \
    matplotlib \
    pyiceberg \
    plotly \
    papermill \
    fastapi \
    uvicorn \
    pyarrow \
    openpyxl \
    python-docx \
    fpdf2 \
    scipy \
    seaborn \
    scikit-learn \
    ipywidgets \
    jupysql \
    pymysql \
    psycopg2-binary \
    clickhouse-connect \
    pyhive \
    thrift && \
    uv pip install --system \
    -i https://mirrors.aliyun.com/pypi/simple \
    --trusted-host mirrors.aliyun.com \
    jupyterhub==5.4.6 && \
    # ⚠️  卸载 jupyter-ai[jupyternaut] 传递拉入的 jupyter-server-documents (0.3.3)：
    # 该包与 JupyterHub 5.x OAuth2 认证不兼容，导致 /api/collaboration/room/* 返回 403，
    # 使 jupyterlab-chat 0.23.2 的 YDoc 聊天房间初始化失败。
    # 改用已安装的稳定版 jupyter-collaboration==5.0.2 + jupyter_server_fileid==0.9.3
    # 提供相同的 /api/collaboration/room/* 和 /api/fileid/index 端点。
    pip uninstall -y jupyter-server-documents 2>/dev/null || true

# ---- npm 镜像源（中国网络加速，与 pip 的 tsinghua 镜像对应）----
# npm install / jupyter lab build 内部 npm 统一走 npmmirror，避免直连 registry.npmjs.org 超时
COPY .npmrc /root/.npmrc

# ---- Build ontomind-chat-exec JupyterLab extension ----
# 为 Chat 面板中的代码块增加「运行」按钮，通过当前 Notebook Kernel 执行代码
COPY ontomind-chat-exec/ /tmp/ontomind-chat-exec/
RUN --mount=type=cache,id=npm-cache,target=/root/.npm \
    cd /tmp/ontomind-chat-exec \
    && npm install \
    && npm run build \
    && mkdir -p /usr/local/share/jupyter/labextensions/ontomind-chat-exec/static /usr/local/share/jupyter/labextensions/ontomind-chat-exec/lib \
    && cp -r lib/* /usr/local/share/jupyter/labextensions/ontomind-chat-exec/lib/ \
    && cp static/static/* /usr/local/share/jupyter/labextensions/ontomind-chat-exec/static/ \
    && cp static/package.json /usr/local/share/jupyter/labextensions/ontomind-chat-exec/package.json \
    && rm -rf /tmp/ontomind-chat-exec

# ---- Build ontomind-chat-nav JupyterLab extension ----
# 在 Chat 面板加「历史提问」目录按钮：列出所有用户提问，点击滚动定位并高亮
# ⚠️ npmmirror 对 JupyterLab 4.6.7 存在同步缺口（@jupyterlab/ui-components 停在 4.6.6），
#   ^ 浮动会把 @jupyterlab/application 浮到 4.6.7 → 依赖 ui-components@^4.6.7 → ETARGET。
#   已用 package.json 的 overrides + package-lock.json 把 @jupyterlab/@lumino 整棵树锁到
#   4.6.1 快照（与 chat-exec/git 的 lockfile 一致）。勿删 lockfile、勿把版本改回 ^ 浮动。
COPY ontomind-chat-nav/ /tmp/ontomind-chat-nav/
RUN --mount=type=cache,id=npm-cache,target=/root/.npm \
    cd /tmp/ontomind-chat-nav \
    && npm install \
    && npm run build \
    && mkdir -p /usr/local/share/jupyter/labextensions/ontomind-chat-nav/static /usr/local/share/jupyter/labextensions/ontomind-chat-nav/lib \
    && cp -r lib/* /usr/local/share/jupyter/labextensions/ontomind-chat-nav/lib/ \
    && cp static/static/* /usr/local/share/jupyter/labextensions/ontomind-chat-nav/static/ \
    && cp static/package.json /usr/local/share/jupyter/labextensions/ontomind-chat-nav/package.json \
    && rm -rf /tmp/ontomind-chat-nav

# ---- Build ontomind-git JupyterLab extension ----
# 在 Notebook 工具栏加「Git」按钮，同步当前 notebook 到私有 Git 仓库
COPY ontomind-git/ /tmp/ontomind-git/
RUN --mount=type=cache,id=npm-cache,target=/root/.npm \
    cd /tmp/ontomind-git \
    && npm install \
    && npm run build \
    && mkdir -p /usr/local/share/jupyter/labextensions/ontomind-git/static /usr/local/share/jupyter/labextensions/ontomind-git/lib \
    && cp -r lib/* /usr/local/share/jupyter/labextensions/ontomind-git/lib/ \
    && cp static/static/* /usr/local/share/jupyter/labextensions/ontomind-git/static/ \
    && cp static/package.json /usr/local/share/jupyter/labextensions/ontomind-git/package.json \
    && rm -rf /tmp/ontomind-git

# ---- 清理 source maps（运行时不需要，节省 ~30-50MB）----
# ⚠️  不再执行 `jupyter lab build`：两个自定义扩展(chat-exec/git)已通过
# `npm run build`（内部跑 `jupyter labextension build`）产出 federated prebuilt 资产，
# JupyterLab 4 直接从 /usr/local/share/jupyter/labextensions/ 加载，无需整包重建。
# 整包 build 在 x86 上用 QEMU 模拟 arm64 下 webpack 单线程要跑 ~35min，是构建耗时主因。
# 不再需要卸载 Node.js：整个 builder 阶段都会被丢弃，nodejs 不会进入最终镜像。
RUN find /usr/local/share/jupyter/lab -name "*.js.map" -delete 2>/dev/null || true && \
    find /usr/local/share/jupyter/lab -name "*.css.map" -delete 2>/dev/null || true

# ---- Patches（修改 /usr/local/share/jupyter/labextensions 下的前端资产）----
# 这些 patch 必须紧跟 jupyter lab build 之后（build 会重建前端资产），
# 且在 builder 阶段运行（产物落在 /usr/local，会随 COPY 进入最终镜像）。

# Patch jupyterlab-chat 附件选择器：锁定到当前 notebook 目录
COPY patch_chat_filepicker.py /tmp/patch_chat_filepicker.py
RUN python3 /tmp/patch_chat_filepicker.py; rm /tmp/patch_chat_filepicker.py

# Patch jupyterlab-chat Launcher 卡片排序：让 Chat 排到 Other 分类第一位
COPY patch_chat_launcher_rank.py /tmp/patch_chat_launcher_rank.py
RUN python3 /tmp/patch_chat_launcher_rank.py; rm /tmp/patch_chat_launcher_rank.py

# Patch jupyterlab-chat 用户消息头像：在「我」的消息右侧显示用户图标
COPY patch_chat_user_avatar.py /tmp/patch_chat_user_avatar.py
RUN python3 /tmp/patch_chat_user_avatar.py; rm /tmp/patch_chat_user_avatar.py

# Patch jupysql-plugin 首次进入 _onSettingsChanged 空指针崩溃
COPY patch_jupysql_settings.py /tmp/patch_jupysql_settings.py
RUN python3 /tmp/patch_jupysql_settings.py; rm /tmp/patch_jupysql_settings.py

# Patch docprovider 文档加载超时：5s → 30s（慢网络误弹「加载太久」对话框）
COPY patch_loading_timeout.py /tmp/patch_loading_timeout.py
RUN python3 /tmp/patch_loading_timeout.py; rm /tmp/patch_loading_timeout.py

# Patch jupyter_ai_persona_manager 心跳：修复 chat 底部 persona 选择器消失
# （24s 心跳 vs 30s 超时只留 6s 余量 + `get_local_state() or {}` 冲空槽位）
# 三层防御：心跳提速 + setter 整块写状态/15s 定时重发 + awareness join 重连重发
COPY patch_persona_heartbeat.py /tmp/patch_persona_heartbeat.py
RUN python3 /tmp/patch_persona_heartbeat.py; rm /tmp/patch_persona_heartbeat.py

# Patch jupyterlab_chat.ychat：修复升级后历史 .chat 打开即被清空的 bug
# （_set_timestamp 的 pop 后 insert 下标未随左移修正 → Index out of range；
#   pycrdt 异常仍 commit → 消息被 pop 后永久丢失；
#   raw_time 缺失默认 True → 旧版落盘消息（无 raw_time 字段）被二次重打时间戳触发崩溃）
COPY patch_chat_set_timestamp.py /tmp/patch_chat_set_timestamp.py
RUN python3 /tmp/patch_chat_set_timestamp.py; rm /tmp/patch_chat_set_timestamp.py

# Patch jupyter_ai_router + jupyter_ai_persona_manager：修复休眠后 chat 重连失效
# （房间被清理后 active_chats 陈旧守卫让 connect_chat 早退：新消息不路由、
#   PersonaManager 不重建 → 底部 persona 选择器消失；旧 manager 心跳仍对已 stop
#   的房间广播 → "Cannot broadcast server awareness: YRoom not started" 刷屏）
COPY patch_chat_reconnect.py /tmp/patch_chat_reconnect.py
RUN python3 /tmp/patch_chat_reconnect.py; rm /tmp/patch_chat_reconnect.py

# 构建期 smoke test：一次性 import 所有 jupyter_ai 系列扩展（失败不阻断构建）
RUN python3 -c "import jupyter_ai, jupyter_ai_chat_commands, jupyter_ai_jupyternaut, jupyter_ai_litellm, jupyter_ai_acp_client, jupyter_ai_persona_manager, jupyter_ai_router, jupyter_ai_tools, jupyter_server_mcp, jupyterlab_doc_reader_extension" 2>/dev/null || true


# =============================================================
# Stage 2: Final —— 运行时镜像（不含 Node.js）
# =============================================================
FROM ${PYTHON_BASE}

LABEL maintainer="OntoMind Team"
LABEL description="OntoMind MDP - JupyterLab Notebook AI"
LABEL version="2.0.0"

# ---- System dependencies (runtime only) ----
# Base image (ontomind/python-base) already provides: curl, ca-certificates, git, unzip
# sudo: JupyterHub singleuser permission fixup
# fonts-wqy-microhei: 文泉驿微米黑 (~5MB)，解决 matplotlib 图表中文显示为方框
#   （DejaVu Sans 默认不含中文字形；SimHei 是 Windows 字体，Linux 容器中不存在）
#   （替代 fonts-noto-cjk ~80MB）
# tzdata: python:3.11-slim 基础镜像不保证带时区库，缺了 TZ=Asia/Shanghai 会静默回退 UTC，
#   Jupyter 日志/内核时间戳比北京时间慢 8 小时（其它镜像都已固化 Asia/Shanghai，这里补齐）
RUN --mount=type=cache,id=apt-cache,target=/var/cache/apt,sharing=locked \
    --mount=type=cache,id=apt-lib2,target=/var/lib/apt,sharing=locked \
    apt-get update && \
    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends sudo fonts-wqy-microhei tzdata \
    && ln -snf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
    && echo "Asia/Shanghai" > /etc/timezone \
    && rm -rf /var/lib/apt/lists/* \
    && apt-get clean

ENV TZ=Asia/Shanghai

# ---- Create jovyan user (compatible with jupyter/minimal-notebook) ----
# JupyterHub spawns containers as UID 1000
RUN useradd -m -s /bin/bash -u 1000 -G users jovyan && \
    echo "jovyan ALL=(ALL) NOPASSWD:ALL" > /etc/sudoers.d/jovyan && \
    mkdir -p /home/jovyan/work && chown -R jovyan:jovyan /home/jovyan

# ---- Copy 构建产物：pip 包 + 已编译的 JupyterLab 前端资产 ----
# 只 COPY /usr/local —— Node.js 装在 /usr/bin、/usr/lib，天然不会带进最终镜像
COPY --from=builder /usr/local /usr/local

# 固化 sitecustomize.py（禁用 IPv6：FastMCP/uvicorn 绑定 ::1 崩溃）
COPY fix_ipv6.py /tmp/fix_ipv6.py
RUN python3 /tmp/fix_ipv6.py && rm /tmp/fix_ipv6.py

# ---- Jupyter AI v3 MCP configuration ----
# Also copy to skeleton dir for JupyterHub singleuser startup recovery
COPY mcp_settings.json /home/jovyan/.jupyter/mcp_settings.json
RUN mkdir -p /opt/conda/etc/jupyter && \
    cp /home/jovyan/.jupyter/mcp_settings.json /opt/conda/etc/jupyter/mcp_settings.json

# ---- Custom AI Persona ----
# PersonaManager loads from root_dir/.jupyter/personas/
# Skeleton at /opt/conda/etc/jupyter/personas/ for start-singleuser.sh restore
RUN mkdir -p /home/jovyan/work/.jupyter/personas \
             /home/jovyan/.jupyter/personas \
             /opt/conda/etc/jupyter/personas
COPY personas/ontomind_unified_persona.py /home/jovyan/work/.jupyter/personas/ontomind_persona.py
COPY personas/ontomind_avatar.svg /home/jovyan/work/.jupyter/personas/ontomind_avatar.svg
RUN cp /home/jovyan/work/.jupyter/personas/ontomind_persona.py /home/jovyan/.jupyter/personas/ontomind_persona.py && \
    cp /home/jovyan/work/.jupyter/personas/ontomind_persona.py /opt/conda/etc/jupyter/personas/ontomind_persona.py && \
    cp /home/jovyan/work/.jupyter/personas/ontomind_avatar.svg /home/jovyan/.jupyter/personas/ontomind_avatar.svg && \
    cp /home/jovyan/work/.jupyter/personas/ontomind_avatar.svg /opt/conda/etc/jupyter/personas/ontomind_avatar.svg

# ---- v2 compatibility config (Legacy, for Web panel AiChatPanel) ----
COPY jupyter_ai_config.py /home/jovyan/.jupyter/jupyter_ai_config.py

# ---- OntoMind custom magics (%%sparql via MCP) ----
# 提供 %%sparql cell magic，通过 MCP Server 查询本体知识图谱
COPY ontomind_magics.py /home/jovyan/.jupyter/ontomind_magics.py
# 注册到 IPython 启动时自动加载（无需用户手动 %load_ext）
RUN mkdir -p /home/jovyan/.ipython/profile_default/startup && \
    echo "try:" > /home/jovyan/.ipython/profile_default/startup/00-ontomind-magics.py && \
    echo "    import sys" >> /home/jovyan/.ipython/profile_default/startup/00-ontomind-magics.py && \
    echo "    sys.path.insert(0, '/home/jovyan/.jupyter')" >> /home/jovyan/.ipython/profile_default/startup/00-ontomind-magics.py && \
    echo "    import ontomind_magics" >> /home/jovyan/.ipython/profile_default/startup/00-ontomind-magics.py && \
    echo "except Exception as e:" >> /home/jovyan/.ipython/profile_default/startup/00-ontomind-magics.py && \
    echo "    print(f'[OntoMind magics] load failed: {e}')" >> /home/jovyan/.ipython/profile_default/startup/00-ontomind-magics.py && \
    cp -r /home/jovyan/.ipython /opt/conda/etc/ipython 2>/dev/null || true

# ---- Git 同步服务端扩展 ----
# jupyter-server 扩展，把 notebook 双向同步到私有 Git 仓库
# 放在 /home/jovyan/.jupyter/，jupyter_lab_config.py 里 sys.path 已注入该目录
RUN mkdir -p /home/jovyan/.jupyter/ontomind_git
COPY ontomind_git/__init__.py /home/jovyan/.jupyter/ontomind_git/__init__.py
COPY ontomind_git/gitops.py /home/jovyan/.jupyter/ontomind_git/gitops.py
COPY ontomind_git/handlers.py /home/jovyan/.jupyter/ontomind_git/handlers.py

# ---- Chat 导出服务端扩展 ----
# 把 OntoMindUnifiedPersona 的 chat 能力导出为 /ontomind-chat/* REST（供外部 API façade 代理）
RUN mkdir -p /home/jovyan/.jupyter/ontomind_chat
COPY ontomind_chat/__init__.py /home/jovyan/.jupyter/ontomind_chat/__init__.py
COPY ontomind_chat/runner.py /home/jovyan/.jupyter/ontomind_chat/runner.py
COPY ontomind_chat/handlers.py /home/jovyan/.jupyter/ontomind_chat/handlers.py

# ---- JupyterLab runtime config ----
COPY setup_jupyter_config.py /tmp/setup_jupyter_config.py
RUN python3 /tmp/setup_jupyter_config.py && rm /tmp/setup_jupyter_config.py

# ---- Environment variables ----
ENV JUPYTER_AI_MCP_SERVERS='[{"name":"ontomind-mcp","url":"http://ontomind-mcp:8101/mcp"}]'
ENV PYICEBERG_CATALOG__ONTOMIND__URI=http://ontomind-polaris:8181/api/catalog/v1
ENV JUPYTER_AI_MODEL_CONFIG_URL=http://ontomind-mcp:8101/api/v1/mdp/notebooks/{notebook_id}/model-config
ENV LITELLM_MODEL=deepseek-chat
ENV PYTHONDONTWRITEBYTECODE=1
ENV PYTHONUNBUFFERED=1

# ---- Startup scripts (in /opt/ontomind/, not /home/jovyan/) ----
USER root
RUN mkdir -p /opt/ontomind

COPY executor.py /opt/ontomind/executor.py
COPY start.sh /opt/ontomind/start.sh
COPY launch_jupyter.py /opt/ontomind/launch_jupyter.py
COPY start-singleuser.sh /opt/ontomind/start-singleuser.sh
COPY write-jai-config.sh /opt/ontomind/write-jai-config.sh
RUN chmod +x /opt/ontomind/start.sh /opt/ontomind/launch_jupyter.py \
    /opt/ontomind/start-singleuser.sh /opt/ontomind/write-jai-config.sh

# Ensure jovyan owns home and scripts
RUN chown -R jovyan:jovyan /home/jovyan /opt/ontomind /tmp/jupyterlab-workspaces 2>/dev/null || true

USER jovyan

EXPOSE 8888 8899
CMD ["/opt/ontomind/start.sh"]
