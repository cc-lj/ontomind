"""
JupyterHub 配置 — 多用户隔离 JupyterLab 环境
每个用户独立 Docker 容器，基于 ontomind/notebook:latest 镜像
"""
import os
import re
import json

# 自愈：cookie_secret_file 权限被「备份恢复 / volume 重灌」弄松（world-readable）时，
# JupyterHub 会拒绝启动（"cookie_secret_file can be read or written by anybody"）
# 从而 crash-loop → 502。这里在配置加载阶段就把它收紧为 0600，避免复发。
# 文件不存在时跳过（首次启动由 JupyterHub 自己以 0600 创建）。
_COOKIE_SECRET_FILE = "/srv/jupyterhub/data/jupyterhub_cookie_secret"
if os.path.exists(_COOKIE_SECRET_FILE):
    try:
        os.chmod(_COOKIE_SECRET_FILE, 0o600)
    except Exception:
        pass

c = get_config()  # noqa

# ============================================================================
# Notebook 文件存储 — Docker named volume，按用户子目录隔离
# ============================================================================
# JupyterHub 容器内挂载路径（notebooks_data volume → /host-notebooks）
NOTEBOOKS_CONTAINER_DIR = "/host-notebooks"
# 用户容器挂载的 volume 名称
NOTEBOOKS_VOLUME = "ontomind_notebooks_data"

def _safe_username(username: str) -> str:
    """防止路径穿越攻击"""
    return re.sub(r"[^\w\-]", "_", username).strip("_") or "unknown"


async def _inject_session_token_env(spawner) -> None:
    """把登录 JWT 透传给单用户容器（ONTOMIND_JWT_TOKEN）。

    来源是 Hub 侧加密 auth_state（按用户隔离，不落共享卷）。容器内的 persona / magics
    还会经 /hub/ontomind/session-token 现取以支持续期；这里的 env 是启动即用的快路径，
    也供用户自定义代码 / 既有 magics 使用。取不到时跳过，调用方按未认证降级。
    """
    try:
        state = await spawner.user.get_auth_state() or {}
    except Exception:
        return
    token = state.get("_ontomind_token")
    if token:
        spawner.environment["ONTOMIND_JWT_TOKEN"] = token


def _default_mem_limit() -> str:
    """按宿主机总内存自适应单用户容器内存上限。

    - 显式设置 ONTOMIND_NOTEBOOK_MEM_LIMIT 时优先使用（跟 ONTOMIND_NOTEBOOK_IMAGE 一致）；
    - 否则读 /proc/meminfo（Hub 容器内看到的是宿主机物理内存，非 cgroup 限额）：
        <16G  取一半（下限 2G）——小机器别超分，否则单用户容器把宿主机一起 OOM；
        16~32G 取 8G；
        >=32G 取 16G（大机器放开，降低 persona/kernel 吃满被杀的概率）。

    注：这个限额只是「别把宿主机拖垮」的下限兜底；小机器上真正治本靠
    persona 内存卫生 + 掉线自动重启（见部署指南），不是把这里调大。
    """
    explicit = os.environ.get("ONTOMIND_NOTEBOOK_MEM_LIMIT")
    if explicit:
        return explicit
    try:
        with open("/proc/meminfo") as f:
            for line in f:
                if line.startswith("MemTotal:"):
                    total_gb = int(line.split()[1]) / (1024 * 1024)
                    break
            else:
                total_gb = 0.0
    except Exception:
        total_gb = 0.0
    if total_gb <= 0:
        return "8G"
    if total_gb < 16:
        return f"{max(int(total_gb // 2), 2)}G"
    if total_gb < 32:
        return "8G"
    return "16G"


# ============================================================================
# Spawner — 双模：compose 用 DockerSpawner，k8s 用 KubeSpawner（一套镜像两套编排，§2.2/§3.6）
# 通过 JUPYTERHUB_SPAWNER 环境变量选择，默认 "docker"（单机 compose 行为不变）。
# ============================================================================
SPAWNER = os.environ.get("JUPYTERHUB_SPAWNER", "docker")

# 整体 spawn 超时（含 docker create + 容器启动 + /api/status 就绪探测）。
# JupyterHub 默认 60s，宿主高负载时单是 docker create 就可能超过 60s：Hub 放弃后
# 后台线程仍会把容器建出来，留下一个无人跟踪的同名容器；之后每次 spawn 都在
# docker create 阶段撞 409 "container name already in use" → 500 Unhandled error。
# Dockerspawner.get_object() 按名字 inspect 这个半成品容器会得到 404，故不会自动清理。
# 与 DockerSpawner.http_timeout=180 配套放宽；可用环境变量覆盖，非法值/越界回退默认并 clamp [30, 3600]。
try:
    _start_timeout = int(os.environ.get("ONTOMIND_NOTEBOOK_START_TIMEOUT", "300"))
except (TypeError, ValueError):
    _start_timeout = 300
c.Spawner.start_timeout = max(30, min(_start_timeout, 3600))

# 平台内部服务地址：compose 用 docker DNS 短名，k8s 用 Service DNS 短名（server/mcp）
ONTOMIND_SERVER_URL = os.environ.get("ONTOMIND_SERVER_URL", "http://ontomind-server:17387")
ONTOMIND_MCP_URL = os.environ.get("ONTOMIND_MCP_URL", "http://ontomind-mcp:8101")

import urllib.request, json

async def _inject_default_model(spawner):
    """spawner 无关的公共逻辑：按后台默认模型配置注入用户容器环境变量。"""
    # 如果用户已通过 web 页面选择了模型，跳过默认
    if spawner.environment.get("ONTOMIND_SELECTED_MODEL"):
        return
    try:
        req = urllib.request.Request(f"{ONTOMIND_MCP_URL}/api/v1/mdp/notebooks/default-model-config")
        with urllib.request.urlopen(req, timeout=10) as resp:
            cfg = json.loads(resp.read()).get("data", {})
            api_key = cfg.get("apiKey", "")
            api_url = cfg.get("apiUrl", "")
            model_id = cfg.get("modelId", "")
            if api_key:
                spawner.environment["OPENAI_API_KEY"] = api_key
                spawner.environment["LITELLM_API_KEY"] = api_key
                spawner.environment["LITELLM_MODEL"] = model_id
                # 去掉 /chat/completions 和 /v1/chat/completions 尾部（不强制追加 /v1，DeepSeek 等无需）
                api_base = api_url.rstrip("/")
                for _suffix in ("/chat/completions", "/responses"):
                    if api_base.endswith(_suffix):
                        api_base = api_base[:-len(_suffix)]
                        break
                spawner.environment["OPENAI_API_BASE"] = api_base
                spawner.environment["LITELLM_API_BASE"] = api_base
                # 忽略 https 证书校验开关（自签名/私有证书场景），persona 据此关闭证书校验
                spawner.environment["OPENAI_SSL_VERIFY"] = "false" if cfg.get("ignoreSslErrors") else "true"
    except Exception:
        pass

async def _apply_backend_mem_limit(spawner):
    """后台系统配置 notebook.spawn.mem-limit-gb 覆盖（>0 才生效），未配置保持自适应默认。"""
    if os.environ.get("ONTOMIND_NOTEBOOK_MEM_LIMIT"):
        return
    try:
        req = urllib.request.Request(f"{ONTOMIND_SERVER_URL}/api/v1/system-configs/notebook/spawn")
        with urllib.request.urlopen(req, timeout=5) as resp:
            cfg = json.loads(resp.read()).get("data", {}) or {}
            mem_gb = cfg.get("memLimitGb")
        if isinstance(mem_gb, int) and mem_gb > 0:
            spawner.mem_limit = f"{mem_gb}G"
    except Exception:
        pass

# ============================================================================
# 多镜像选择（多用户并发开启不同 notebook 镜像）
#   通过 ONTOMIND_NOTEBOOK_IMAGES 注入 JSON 对象 {显示名: 镜像}，未设置时回落单一镜像
#   ONTOMIND_NOTEBOOK_IMAGE（行为不变）。compose 走 allowed_images、k8s 走 profile_list。
# ============================================================================
def _notebook_images():
    """解析 ONTOMIND_NOTEBOOK_IMAGES（JSON {label: image} 或 [{label, image}, ...]）。

    返回 [(label, image), ...]；未配置或解析失败返回空列表（回落单一镜像）。
    """
    raw = os.environ.get("ONTOMIND_NOTEBOOK_IMAGES")
    if not raw:
        return []
    try:
        obj = json.loads(raw)
    except Exception:
        return []
    if isinstance(obj, dict):
        return [(str(k), str(v)) for k, v in obj.items() if v]
    if isinstance(obj, list):
        return [
            (str(it.get("label")), str(it["image"]))
            for it in obj
            if isinstance(it, dict) and it.get("label") and it.get("image")
        ]
    return []


# ============================================================================
# 按用户名/角色自动指定镜像（多用户并发开不同镜像的核心，替代手工下拉选择）
#   ONTOMIND_NOTEBOOK_USER_IMAGES = {"用户名": "镜像"}  精确用户名匹配（优先级最高）
#   ONTOMIND_NOTEBOOK_ROLE_IMAGES = {"角色": "镜像"}    JWT role 声明匹配（ADMIN/OPERATOR/USER）
#   在 pre_spawn_hook 里解析并覆盖 spawner.image（晚于 profile_list，故覆盖交互式默认）；
#   未命中保持原样（回落 profile_list 默认 / ONTOMIND_NOTEBOOK_IMAGE）。
# ============================================================================
def _json_str_map(env_name: str) -> dict:
    """解析 JSON 对象 {str: str}，未配置/非法返回空 dict。"""
    raw = os.environ.get(env_name)
    if not raw:
        return {}
    try:
        obj = json.loads(raw)
    except Exception:
        return {}
    if isinstance(obj, dict):
        return {str(k): str(v) for k, v in obj.items() if v}
    return {}


def _notebook_user_images() -> dict:
    return _json_str_map("ONTOMIND_NOTEBOOK_USER_IMAGES")


def _notebook_role_images() -> dict:
    return _json_str_map("ONTOMIND_NOTEBOOK_ROLE_IMAGES")


async def _apply_auto_image(spawner) -> None:
    """按用户名/角色自动指定镜像，命中则覆盖 spawner.image（未命中保持原样）。"""
    user_images = _notebook_user_images()
    role_images = _notebook_role_images()
    if not user_images and not role_images:
        return

    username = spawner.user.name
    if user_images and username in user_images:
        spawner.image = user_images[username]
        return

    if role_images:
        role = None
        auth_state = getattr(spawner, "auth_state", None)
        if isinstance(auth_state, dict):
            role = auth_state.get("role")
        if not role:
            try:
                auth_state = await spawner.user.get_auth_state()
            except Exception:
                auth_state = None
            if isinstance(auth_state, dict):
                role = auth_state.get("role")
        if role and role in role_images:
            spawner.image = role_images[role]


if SPAWNER == "kubernetes":
    # ---- k8s：KubeSpawner 每用户一个 pod，落 ontomind 命名空间，挂共享 RWX notebooks-data ----
    # 存储模型与 compose 一致（共享卷 + 每用户子目录）。不用每用户 PVC：notebook 侧 MinIO「双写」
    # 尚未实现，notebook→MinIO 持久化全靠 mcp 同步器扫 /notebooks 共享卷；若用户 pod 落 jupyter-users
    # + 每用户 PVC，mcp 同步器看不到文件，持久化链路断裂。故用户 pod 与 mcp 同命名空间共享 notebooks-data。
    c.JupyterHub.spawner_class = "kubespawner.KubeSpawner"
    c.KubeSpawner.namespace = os.environ.get("JUPYTERHUB_USER_NAMESPACE", "ontomind")
    c.KubeSpawner.image = os.environ.get(
        "ONTOMIND_NOTEBOOK_IMAGE", "ontomind/notebook:latest"
    )
    # 多镜像 profile 选择（§3.6）：ONTOMIND_NOTEBOOK_IMAGES 有值时生成 profile_list，
    # 用户 spawn 时下拉选择镜像；首项标记 default（回落旧单一镜像行为）。
    _images = _notebook_images()
    if _images:
        c.KubeSpawner.profile_list = [
            {
                "display_name": label,
                "slug": f"nb-{i}",
                "kubespawner_override": {"image": image},
                **({"default": True} if i == 0 else {}),
            }
            for i, (label, image) in enumerate(_images)
        ]
    # 镜像由本地构建离线导入，禁止向远端仓库拉取
    c.KubeSpawner.pull_policy = os.environ.get("ONTOMIND_NOTEBOOK_PULL_POLICY", "Never")
    # 私有仓库拉取凭据（registry 分发模式）：设为 k8s Secret 名（dockerconfigjson）。
    # 空/未设 = 不挂凭据（离线导入或公开仓库）；compose DockerSpawner 分支无此概念。
    c.KubeSpawner.image_pull_secret = os.environ.get("ONTOMIND_NOTEBOOK_PULL_SECRET") or None
    c.KubeSpawner.cmd = ["/opt/ontomind/write-jai-config.sh"]
    # TZ 显式下发：多镜像 profile_list 下用户可能选非默认镜像，镜像内未必固化时区；
    # 镜像若缺 tzdata 该项无副作用（回退 UTC），有 tzdata 则统一北京时间。
    c.KubeSpawner.environment = {"GRANT_SUDO": "yes", "TZ": "Asia/Shanghai"}
    # 挂共享 RWX notebooks-data 卷（与 mcp 同步器 /notebooks 同源，保 notebook→MinIO 持久化）
    c.KubeSpawner.volumes = [
        {"name": "notebooks", "persistentVolumeClaim": {"claimName": "notebooks-data"}}
    ]
    c.KubeSpawner.volume_mounts = [
        {"name": "notebooks", "mountPath": "/home/jovyan/work"}
    ]
    # 资源限制（与 DockerSpawner 对齐）
    c.KubeSpawner.cpu_limit = 2
    c.KubeSpawner.mem_limit = _default_mem_limit()

    async def pre_spawn_hook(spawner):
        username = _safe_username(spawner.user.name)
        # 确保用户子目录存在 + chown（共享 RWX 卷，与 DockerSpawner 分支一致）
        container_user_dir = os.path.join(NOTEBOOKS_CONTAINER_DIR, username)
        os.makedirs(container_user_dir, exist_ok=True)
        try:
            os.chown(container_user_dir, 1000, 100)
        except Exception:
            pass
        # 通过 notebook_dir 限制可见范围到本用户子目录
        spawner.notebook_dir = os.path.join("/home/jovyan/work", username)
        spawner.environment["JUPYTERHUB_USER"] = username
        await _inject_session_token_env(spawner)
        await _apply_auto_image(spawner)
        await _apply_backend_mem_limit(spawner)
        await _inject_default_model(spawner)

    c.Spawner.pre_spawn_hook = pre_spawn_hook
else:
    # ---- compose：DockerSpawner（默认，行为不变）----
    c.JupyterHub.spawner_class = "dockerspawner.DockerSpawner"
    # Notebook 镜像标签可配置：x86 为 ontomind/notebook:latest，
    # ARM64 部署为 ontomind/notebook:latest-arm64（见 docker/arm64/docker-compose.yml）。
    # 均为本地构建镜像（随 images.tar 导入），并非 Docker Hub 上的公共镜像。
    c.DockerSpawner.image = os.environ.get(
        "ONTOMIND_NOTEBOOK_IMAGE", "ontomind/notebook:latest"
    )
    # 多镜像选择：DockerSpawner 无 profile_list，用 allowed_images（label→image 下拉）
    _images = _notebook_images()
    if _images:
        c.DockerSpawner.allowed_images = dict(_images)
    # 镜像由本地构建并离线导入，禁止向 Docker Hub 拉取（否则离线/私有镜像会 404）
    c.DockerSpawner.pull_policy = "never"
    c.DockerSpawner.network_name = os.environ.get(
        "ONTOMIND_NETWORK", "docker_ontomind-net"
    )
    c.DockerSpawner.remove = True
    c.DockerSpawner.use_internal_ip = True
    c.DockerSpawner.http_timeout = 180  # Jupyter AI v3 扩展加载较慢

    # spawn 前：创建用户目录 + 调用默认模型配置
    async def pre_spawn_hook(spawner):
        username = _safe_username(spawner.user.name)

        # (1) 确保用户子目录存在 + chown（named volume 支持 Linux 权限）
        container_user_dir = os.path.join(NOTEBOOKS_CONTAINER_DIR, username)
        os.makedirs(container_user_dir, exist_ok=True)
        try:
            os.chown(container_user_dir, 1000, 100)
        except Exception:
            pass

        # (2) 用户容器挂载完整 named volume，通过 notebook_dir 限制可见范围
        spawner.volumes[NOTEBOOKS_VOLUME] = "/home/jovyan/work"
        spawner.notebook_dir = os.path.join("/home/jovyan/work", username)

        # (3) 传递用户名给容器，用于权限修复
        spawner.environment["JUPYTERHUB_USER"] = username
        await _inject_session_token_env(spawner)
        await _apply_auto_image(spawner)

        # (4) 单用户容器内存上限：Docker 只在 create 容器那一刻读 mem_limit，故在 spawn 前定好。
        #     优先级：ONTOMIND_NOTEBOOK_MEM_LIMIT(env) > 后台系统配置 notebook.spawn.mem-limit-gb > 自适应。
        await _apply_backend_mem_limit(spawner)

        await _inject_default_model(spawner)

    c.Spawner.pre_spawn_hook = pre_spawn_hook

    # 关键：覆盖镜像 CMD，确保用 jupyterhub-singleuser 启动
    # 它会自动处理 Hub API、版本协商、base_url 等
    # 写 Jupyter AI 配置 → 启动 jupyterhub-singleuser
    c.DockerSpawner.cmd = ["/opt/ontomind/write-jai-config.sh"]

    # 用户卷在 pre_spawn_hook 中动态设置（完整 named volume + root_dir 限制）
    c.DockerSpawner.volumes = {}

    # 传递平台内部服务地址（JUPYTERHUB_USER / JUPYTER_ROOT_DIR 在 pre_spawn_hook 设置）
    # TZ 显式下发：allowed_images 可能选非默认镜像，镜像内未必固化时区（详见上方 KubeSpawner 分支）
    c.DockerSpawner.environment = {
        "GRANT_SUDO": "yes",
        "TZ": "Asia/Shanghai",
    }

    # 资源限制（每个用户容器）
    # 内存：8G 会把单用户 server + kernel + pycrdt + persona 全塞一个 cgroup，
    #   persona 生成代码在 kernel 里跑大 pandas/pyarrow/pyiceberg 时极易击穿 → OOM 杀
    #   掉 jupyterhub-singleuser → chat 前端 302 死循环「jupyter 不可用」（2026-09-29 事故）。
    #   按宿主机内存自适应（见 _default_mem_limit），避免小内存机器被硬编码 16G 拖垮。
    c.DockerSpawner.mem_limit = _default_mem_limit()
    c.DockerSpawner.cpu_limit = 2

# 注意：不要用 Docker restart_policy（on-failure）做 OOM 兜底 —— 它与上面 remove=True
# 冲突：remove=True 让 dockerspawner 在 create 容器时设置 AutoRemove，而 Docker 引擎禁止
# AutoRemove 与 restart_policy 并存，create 会直接 409/400 → spawn 失败（"Unhandled error
# starting server"）。OOM 兜底改由 agent façade 的 ensure-server（幂等 spawn + 就绪轮询）
# 处理，而非容器内 restart。若确需容器级重启，须先 remove=False（代价是 stop 后残留容器）。

# 禁用 IPv6（用户容器；FastMCP/uvicorn 绑定 ::1 会导致 crash）。
# ⚠️ 不要在这里或 compose 里注入内核 sysctl `net.ipv6.conf.all.disable_ipv6`：
#   在没有 IPv6 的主机（内核 ipv6.disable=1 / 未加载 ipv6 模块）上，
#   runc 会因 /proc/sys/net/ipv6/conf/all/disable_ipv6 不存在而报
#   "unsafe procfs ... no such file or directory"，容器直接创建失败。
#   改为依赖 notebook 镜像里 fix_ipv6.py 固化的 sitecustomize.py（把
#   socket.getaddrinfo 的 family=0 强制为 AF_INET），从 Python 层禁用 IPv6，跨主机可移植。

# ============================================================================
# Authenticator — 对接 ontomind JWT，无缝 SSO（无需二次登录）
# ============================================================================
import sys
sys.path.insert(0, "/srv/jupyterhub")
from ontomind_jwt_auth import OntoMindJwtAuthenticator  # noqa: E402

c.JupyterHub.authenticator_class = OntoMindJwtAuthenticator
c.Authenticator.allow_all = True
# 注：单用户 notebook 现取平台 JWT 的 /ontomind/session-token 由 OntoMindJwtAuthenticator
# .get_handlers() 一并注册（Hub 路由前缀下 → /hub/ontomind/session-token）

# ============================================================================
# Network — Hub 对外和对内地址
# ============================================================================
c.JupyterHub.hub_ip = "0.0.0.0"
c.JupyterHub.hub_port = 8081
c.JupyterHub.bind_url = "http://0.0.0.0:8000/jupyter/"
# 用户 pod / spawner 回连 Hub 的地址：compose 直连 hub API 8081（docker 网络内短名），
# k8s 下用户 pod 与 Hub 同在 ontomind 命名空间，用 Service 短名（jupyterhub）即可。
c.JupyterHub.hub_connect_url = os.environ.get(
    "JUPYTERHUB_HUB_CONNECT_URL", "http://ontomind-jupyterhub:8081/jupyter/"
)

# ============================================================================
# Collaboration / Chat 支持
# 允许 WebSocket 连接（跨域 cookie 设置）
# ============================================================================
# JupyterHub 5.x 不再支持 cookie_options 配置项（改为通过 tornado_settings 设置）
c.JupyterHub.tornado_settings = {
    "cookie_options": {"SameSite": "Lax"},
    "headers": {"X-Frame-Options": "ALLOWALL"},
}

# ============================================================================
# 空闲回收
# ============================================================================
c.JupyterHub.shutdown_on_logout = False
# c.JupyterHub.shutdown_no_activity_timeout = 3600  # 暂时禁用，调试中

# ============================================================================
# 对外服务 API 后端访问 token（notebook chat/git façade 经此调 Hub REST）
# ============================================================================
# ontomind-agent 的 notebook_external 路由用该 service token：
#   - POST /hub/api/users/{username}/server  （ensure server，幂等 spawn）
#   - POST /hub/api/users/{username}/tokens  （mint 每用户 token）
#   - GET  /hub/api/users/{username}         （就绪轮询）
_BACKEND_TOKEN = os.environ.get("JUPYTERHUB_BACKEND_TOKEN", "")
if _BACKEND_TOKEN:
    c.JupyterHub.services = [
        {"name": "backend-api", "api_token": _BACKEND_TOKEN}
    ]
    c.JupyterHub.load_roles = [
        {
            "name": "backend-api-role",
            "services": ["backend-api"],
            "scopes": [
                "admin:users",       # mint 每用户 token
                "admin:servers",     # ensure server（spawn）
                "tokens",
                "list:users",
                "read:users",        # 就绪轮询 GET /users/{name}
                "users:activity",
            ],
        }
    ]

# ============================================================================
# 数据持久化（Hub 数据库 + cookie secret）
# ============================================================================
c.JupyterHub.db_url = "sqlite:////srv/jupyterhub/data/jupyterhub.sqlite"
c.JupyterHub.cookie_secret_file = _COOKIE_SECRET_FILE
