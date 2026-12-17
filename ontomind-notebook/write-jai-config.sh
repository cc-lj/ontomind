#!/bin/bash
# ============================================================
# JupyterHub Single-User 启动脚本
# 1. 修复文件权限（named volume 初始为 root）
# 2. 设置 root_dir 隔离用户可见范围
# 3. 配置 Jupyter AI 模型
# 4. 创建 jupyter_ystore.db 父目录（jupyterlab-chat YDoc 协作必需）
# ============================================================

# === 时区兜底（镜像侧） ===
# Hub 已通过 spawner.environment 注入 TZ=Asia/Shanghai，这里是第二道保险：
# 自建/多镜像场景若沿用了旧 hub 配置（无 TZ）或直接覆盖 CMD，仍能拿到北京时间。
# 若镜像本身没装 tzdata，glibc 会静默回退 UTC——显式告警，避免再次出现日志慢 8 小时。
export TZ="${TZ:-Asia/Shanghai}"
TZ_FILE="/usr/share/zoneinfo/${TZ#:}"
if [ ! -f "$TZ_FILE" ]; then
    echo ">> [write-jai-config] WARNING: TZ=${TZ} 但 ${TZ_FILE} 不存在（镜像缺 tzdata），时间戳将回退 UTC" >&2
fi

# 修复权限：只在首次需要时 chown，避免每次 spawn 都递归扫描
USERNAME="${JUPYTERHUB_USER:-default}"
USER_DIR="/home/jovyan/work/${USERNAME}"
WORK_OWNER=$(stat -c '%u' /home/jovyan/work 2>/dev/null || echo "0")
if [ "$WORK_OWNER" != "1000" ] && [ -d /home/jovyan/work ]; then
    sudo -n chown 1000:100 /home/jovyan/work 2>/dev/null || true
fi
if [ ! -d "$USER_DIR" ]; then
    sudo -n mkdir -p "$USER_DIR" 2>/dev/null || true
fi
DIR_OWNER=$(stat -c '%u' "$USER_DIR" 2>/dev/null || echo "0")
if [ "$DIR_OWNER" != "1000" ]; then
    sudo -n chown -R 1000:100 "$USER_DIR" 2>/dev/null || true
fi

# === 创建 jupyter_ystore.db 的父目录（jupyterlab-chat YDoc 协作必需） ===
# c.SQLiteYStore.db_path = "/home/jovyan/.local/share/jupyter/jupyter_ystore.db"
# 如果该目录不存在或无写权限，pycrdt 报 "unable to open database file" 导致 chat 房间初始化失败
JUPYTER_DATA_DIR="/home/jovyan/.local/share/jupyter"
sudo -n mkdir -p "$JUPYTER_DATA_DIR" 2>/dev/null || mkdir -p "$JUPYTER_DATA_DIR" 2>/dev/null || true
JUPYTER_DATA_OWNER=$(stat -c '%u' "$JUPYTER_DATA_DIR" 2>/dev/null || echo "0")
if [ "$JUPYTER_DATA_OWNER" != "1000" ]; then
    sudo -n chown -R 1000:100 "$JUPYTER_DATA_DIR" 2>/dev/null || true
fi

# 设置 root_dir：覆盖配置文件中上一次的 root_dir 设置
# 注意：不能用 >> 追加，否则每次 spawn 都会新增一行导致文件无限膨胀
mkdir -p /home/jovyan/.jupyter
# 如果已有旧配置，先移除旧的 root_dir 行
if [ -f /home/jovyan/.jupyter/jupyter_lab_config.py ]; then
    sed -i "/^c\.ServerApp\.root_dir = /d" /home/jovyan/.jupyter/jupyter_lab_config.py 2>/dev/null || true
fi
cat >> /home/jovyan/.jupyter/jupyter_lab_config.py << PYEOF

# Per-user isolation: restrict file browser to user's own subdirectory
c.ServerApp.root_dir = '${USER_DIR}'
PYEOF

# 导出 JUPYTER_SERVER_ROOT，供 Persona 解析附件相对路径
export JUPYTER_SERVER_ROOT="${USER_DIR}"

# PersonaManager 只从 root_dir 子树内搜索 .jupyter/personas/，不会向上穿透 root_dir
# 因此在用户工作目录下创建 personas 子目录
mkdir -p "${USER_DIR}/.jupyter/personas"
if [ -f /opt/conda/etc/jupyter/personas/ontomind_persona.py ]; then
    cp /opt/conda/etc/jupyter/personas/ontomind_persona.py "${USER_DIR}/.jupyter/personas/ontomind_persona.py"
fi
# 复制 avatar.svg 到用户目录（persona 文件通过 _ONTOMIND_AVATAR_PATH 引用同目录的 svg）
if [ -f /opt/conda/etc/jupyter/personas/ontomind_avatar.svg ]; then
    cp /opt/conda/etc/jupyter/personas/ontomind_avatar.svg "${USER_DIR}/.jupyter/personas/ontomind_avatar.svg"
fi

# 从共享卷文件读取用户选择的模型（格式: providerId::apiUrl::apiKey::modelId）
# JupyterHub auth handler 写入 /host-notebooks/<user>/.model_config
# 用户容器挂载同一卷到 /home/jovyan/work → 文件位于 $USER_DIR/../.model_config
MODEL_CONFIG_FILE="${USER_DIR}/.model_config"
if [ -f "$MODEL_CONFIG_FILE" ]; then
    # 通过 stdin 传给 Python 解析，避免 export 丢失问题
    # 格式: providerId::apiUrl::apiKey::modelId::ignoreSslErrors(1/0，第5字段可选)
    parse_result=$(python3 -c "
import sys
raw = sys.stdin.read().strip()
parts = raw.split('::')
if len(parts) >= 4:
    url = parts[1]
    key = parts[2]
    mid = parts[3]
    ignore = parts[4] if len(parts) >= 5 else '0'
    if url and key and mid:
        sys.stdout.write(f'{url}\n{key}\n{mid}\n{ignore}')
" < "$MODEL_CONFIG_FILE" 2>/dev/null)
    if [ -n "$parse_result" ]; then
        API_URL=$(echo "$parse_result" | sed -n '1p')
        API_KEY=$(echo "$parse_result" | sed -n '2p')
        MODEL_ID=$(echo "$parse_result" | sed -n '3p')
        IGNORE_SSL=$(echo "$parse_result" | sed -n '4p')
        B="${API_URL}"; B="${B%/chat/completions}"; B="${B%/v1/chat/completions}"
        export OPENAI_API_KEY="$API_KEY"; export OPENAI_API_BASE="$B"
        export LITELLM_API_KEY="$API_KEY"; export LITELLM_API_BASE="$B"
        export LITELLM_MODEL="$MODEL_ID"
        if [ "$IGNORE_SSL" = "1" ] || [ "$IGNORE_SSL" = "true" ]; then
            export OPENAI_SSL_VERIFY="false"
        else
            export OPENAI_SSL_VERIFY="true"
        fi
    fi
fi

# === 兜底：如果还没有 API Key，从 ontomind-mcp 获取默认模型配置 ===
if [ -z "$OPENAI_API_KEY" ] && [ -z "$LITELLM_API_KEY" ]; then
    MODEL_CONFIG_URL="${JUPYTER_AI_MODEL_CONFIG_ENDPOINT:-http://ontomind-mcp:8101/api/v1/mdp/notebooks/default-model-config}"
    if MODEL_JSON=$(curl -sS --connect-timeout 5 --max-time 10 "$MODEL_CONFIG_URL" 2>/dev/null); then
        API_URL=$(echo "$MODEL_JSON" | python3 -c "import sys,json; d=json.load(sys.stdin).get('data',{}); print(d.get('apiUrl',''))" 2>/dev/null || true)
        API_KEY=$(echo "$MODEL_JSON" | python3 -c "import sys,json; d=json.load(sys.stdin).get('data',{}); print(d.get('apiKey',''))" 2>/dev/null || true)
        MODEL_ID=$(echo "$MODEL_JSON" | python3 -c "import sys,json; d=json.load(sys.stdin).get('data',{}); print(d.get('modelId',''))" 2>/dev/null || true)
        IGNORE_SSL=$(echo "$MODEL_JSON" | python3 -c "import sys,json; d=json.load(sys.stdin).get('data',{}); print('1' if d.get('ignoreSslErrors') else '0')" 2>/dev/null || echo "0")
        if [ -n "$API_KEY" ] && [ -n "$API_URL" ]; then
            B="${API_URL}"; B="${B%/chat/completions}"; B="${B%/v1/chat/completions}"
            export OPENAI_API_KEY="$API_KEY"; export OPENAI_API_BASE="$B"
            export LITELLM_API_KEY="$API_KEY"; export LITELLM_API_BASE="$B"
            export LITELLM_MODEL="$MODEL_ID"
            if [ "$IGNORE_SSL" = "1" ] || [ "$IGNORE_SSL" = "true" ]; then
                export OPENAI_SSL_VERIFY="false"
            else
                export OPENAI_SSL_VERIFY="true"
            fi
            echo ">> [write-jai-config] Fallback: loaded default model ${MODEL_ID} from ontomind-mcp" >&2
        fi
    else
        echo ">> [write-jai-config] WARNING: Cannot reach ontomind-mcp for default model, no API key configured" >&2
    fi
fi

# 模型配置优先级：用户选择(.model_config) > 容器env(ontomind-mcp API) > 空（无可用模型）
# 不再硬编码特定模型，默认模型由平台模型管理中的"第一个"决定
MODEL="${LITELLM_MODEL:-}"
BASE="${OPENAI_API_BASE:-}"
JAI_DIR="/home/jovyan/.local/share/jupyter/jupyter_ai"
mkdir -p "$JAI_DIR"

if [ -n "$MODEL" ]; then
cat > "$JAI_DIR/config.json" << EOF
{
    "model_provider_id": "openai/${MODEL}",
    "embeddings_provider_id": null,
    "completions_model_provider_id": null,
    "api_keys": {},
    "send_with_shift_enter": false,
    "default_persona": "OntoMind",
    "fields": {
        "openai/${MODEL}": {
            "model_id": "${MODEL}",
            "api_base": "${BASE}"
        }
    },
    "embeddings_fields": {},
    "completions_fields": {}
}
EOF
    echo ">> Jupyter AI: openai/${MODEL} @ ${BASE}" >&2
else
    echo ">> Jupyter AI: WARNING - No model configured, AI chat will not work" >&2
fi
echo ">> User: ${USERNAME}, RootDir: ${USER_DIR}" >&2

# === 持久化 chat 协作状态到共享卷（每用户目录） ===
# 根因：chat 历史是 YDoc CRDT 文档，`.chat` 文件本身挂在 notebooks_data 卷上能持久，
# 但 SQLiteYStore（ystore.db）与 jupyter_server_fileid 的 file_id 映射默认落在
# /home/jovyan/.local/share/jupyter（容器可写层），随 DockerSpawner.remove=True
# 在容器销毁时一起丢失 → 重进后打开历史 chat 报 "Failed to initialize the document"。
# 这里把两者都落到 ${USER_DIR}/.jupyter/（共享卷上的每用户目录，与
# .jupyter/personas 一致），跨容器重启存活。
# ⚠️ 两者必须一起持久化：只持久化 ystore 而丢 file_id 映射，会复现
#    "No path found for file ID"（ystore 在、file_id 映射丢的分裂脑）。
#    同时不再删除 text:chat:* 旧 room —— 那是历史遗留 workaround，现在会主动抹掉历史。
YSTORE_DIR="${USER_DIR}/.jupyter"
mkdir -p "$YSTORE_DIR"
YSTORE_OWNER=$(stat -c '%u' "$YSTORE_DIR" 2>/dev/null || echo "0")
if [ "$YSTORE_OWNER" != "1000" ]; then
    sudo -n chown -R 1000:100 "$YSTORE_DIR" 2>/dev/null || true
fi

# 多用户链路 jupyterhub-singleuser 只读 jupyter_server_config.py；先删旧行再追加，
# 避免每次 spawn 无限膨胀（与 root_dir 处理一致）。
if [ -f /home/jovyan/.jupyter/jupyter_server_config.py ]; then
    sed -i "/^c\.SQLiteYStore\.db_path = /d" /home/jovyan/.jupyter/jupyter_server_config.py 2>/dev/null || true
    sed -i "/^c\.BaseFileIdManager\.db_path = /d" /home/jovyan/.jupyter/jupyter_server_config.py 2>/dev/null || true
fi
cat >> /home/jovyan/.jupyter/jupyter_server_config.py << PYEOF

# Per-user YDoc chat persistence（写到共享卷，跨容器重启存活）
c.SQLiteYStore.db_path = '${YSTORE_DIR}/jupyter_ystore.db'
c.BaseFileIdManager.db_path = '${YSTORE_DIR}/file_id_manager.db'
PYEOF

# === Jupyter AI 的 MCP 配置（per-user） ===
# 1) 镜像内置的 /home/jovyan/.jupyter/mcp_settings.json 不在 Jupyter AI 的查找路径内
#    （find_dot_dir 从 chat 目录向上找到 <user>/.jupyter 即停），这里补到用户目录；
# 2) ontomind-mcp 的 catalog_* 工具会回调平台 REST，IAM 需要真实用户身份，故带 Authorization；
# 3) 含 token 的真实文件写容器私有 HOME，共享卷只放 symlink —— 用户卷所有容器同 uid 挂载，
#    直接落盘会被同卷其它用户读到并冒充。
MCP_SERVER_URL="${ONTOMIND_MCP_URL:-http://ontomind-mcp:8101/mcp}"
MCP_PRIVATE_FILE="/home/jovyan/.mcp_settings.json"
MCP_LINK_FILE="${USER_DIR}/.jupyter/mcp_settings.json"
write_mcp_settings() {
    python3 - "$MCP_SERVER_URL" "${1:-}" "$MCP_PRIVATE_FILE" <<'PY' 2>/dev/null || return 1
import json, os, sys
url, token, path = sys.argv[1], sys.argv[2], sys.argv[3]
server = {"type": "http", "name": "ontomind-mcp", "url": url,
          "headers": [{"name": "Authorization", "value": f"Bearer {token}"}]}
# 内容未变则跳过重写（后台续期每 5 分钟跑一次，避免无谓的原子替换写盘）
try:
    with open(path, encoding="utf-8") as f:
        if json.load(f).get("mcp_servers") == [server]:
            sys.exit(0)
except Exception:
    pass
tmp = path + ".tmp"
with open(tmp, "w", encoding="utf-8") as f:
    json.dump({"mcp_servers": [server]}, f, ensure_ascii=False)
os.chmod(tmp, 0o600)
try:  # 脚本可能以 root 运行；chown 给 notebook 用户，保证 jovyan 进程可读
    os.chown(tmp, 1000, 100)
except Exception:
    pass
os.replace(tmp, path)
PY
}
link_mcp_settings() {
    ln -sfn "$MCP_PRIVATE_FILE" "$MCP_LINK_FILE" 2>/dev/null || true
}
# 无 token 时不启用 MCP（否则目录工具会以匿名身份返回残缺数据）；等后台续期拿到 token 再挂
if [ -n "${ONTOMIND_JWT_TOKEN:-}" ] && write_mcp_settings "$ONTOMIND_JWT_TOKEN"; then
    link_mcp_settings
fi

# token 续期：Jupyter AI 每次回复都重读 mcp_settings.json；后台定期向 Hub 现取最新 JWT，
# 用户重新进入 JupyterLab（auth_state 刷新）后无需重启容器即可生效。
if [ -n "${JUPYTERHUB_API_URL:-}" ] && [ -n "${JUPYTERHUB_API_TOKEN:-}" ]; then
    (
        HUB_ROOT="${JUPYTERHUB_API_URL%/}"
        HUB_ROOT="${HUB_ROOT%/api}"
        while sleep 300; do
            NEW_TOKEN=$(python3 - "$HUB_ROOT/ontomind/session-token" "$JUPYTERHUB_API_TOKEN" <<'PY' 2>/dev/null
import json, sys, urllib.request
url, api_token = sys.argv[1], sys.argv[2]
req = urllib.request.Request(url, headers={"Authorization": f"token {api_token}"})
try:
    with urllib.request.urlopen(req, timeout=10) as r:
        print(json.loads(r.read().decode()).get("token", ""))
except Exception:
    pass
PY
)
            if [ -n "$NEW_TOKEN" ]; then
                write_mcp_settings "$NEW_TOKEN" || true
                link_mcp_settings
            fi
        done
    ) >/dev/null 2>&1 &
fi

# === 改变工作目录到 jovyan 家目录 ===
# jupyterhub-singleuser 默认 CWD=/（root 拥有，jovyan 无写权限）。
# 作为双保险：即使 c.SQLiteYStore.db_path 配置因故不生效（回退到相对默认值），
# 也确保默认 .jupyter_ystore.db 能在可写的 /home/jovyan 下创建。
cd /home/jovyan

exec jupyterhub-singleuser "$@" --ServerApp.root_dir="${USER_DIR}"
