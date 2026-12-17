#!/bin/bash
# ============================================================
# JupyterHub Single-User 启动脚本
# 1. 修复用户子目录权限（named volume 上 chown 生效）
# 2. 从 ontomind-mcp / 用户选择读取模型配置 → 注入 LiteLLM
# 3. 设置 root_dir 限制可见范围
# ============================================================
# 注意：不用 set -e，模型配置失败不影响 jupyterhub-singleuser 启动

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

# 设置 root_dir：覆盖配置文件中上一次的 root_dir 设置
mkdir -p /home/jovyan/.jupyter
if [ -f /home/jovyan/.jupyter/jupyter_lab_config.py ]; then
    sed -i "/^c\.ServerApp\.root_dir = /d" /home/jovyan/.jupyter/jupyter_lab_config.py 2>/dev/null || true
fi
cat >> /home/jovyan/.jupyter/jupyter_lab_config.py << PYEOF

# Per-user isolation: restrict file browser to user's own subdirectory
c.ServerApp.root_dir = '${USER_DIR}'
PYEOF

# 导出 JUPYTER_SERVER_ROOT，供 Persona 解析附件相对路径
export JUPYTER_SERVER_ROOT="${USER_DIR}"

# PersonaManager 只从 root_dir 子树的 .jupyter/personas/ 加载
# 始终覆盖确保升级镜像后 persona 文件是最新版本
mkdir -p "${USER_DIR}/.jupyter/personas"
if [ -f /opt/conda/etc/jupyter/personas/ontomind_persona.py ]; then
    cp /opt/conda/etc/jupyter/personas/ontomind_persona.py "${USER_DIR}/.jupyter/personas/ontomind_persona.py"
fi
if [ -f /opt/conda/etc/jupyter/personas/ontomind_avatar.svg ]; then
    cp /opt/conda/etc/jupyter/personas/ontomind_avatar.svg "${USER_DIR}/.jupyter/personas/ontomind_avatar.svg"
fi

# 确保 MCP 配置文件存在（容器 spawn 时可能丢失）
mkdir -p /home/jovyan/.jupyter /home/jovyan/.jupyter/personas
if [ ! -f /home/jovyan/.jupyter/mcp_settings.json ] && [ -f /opt/conda/etc/jupyter/mcp_settings.json ]; then
    cp /opt/conda/etc/jupyter/mcp_settings.json /home/jovyan/.jupyter/mcp_settings.json
fi
# 从 skeleton 恢复 persona 文件（基础镜像的 startup 可能重置 ~/.jupyter）
if [ ! -f /home/jovyan/.jupyter/personas/ontomind_persona.py ] && [ -f /opt/conda/etc/jupyter/personas/ontomind_persona.py ]; then
    cp /opt/conda/etc/jupyter/personas/ontomind_persona.py /home/jovyan/.jupyter/personas/ontomind_persona.py
fi

# 检查是否有用户指定的模型（通过 JupyterHub spawner env 传入）
if [ -n "$ONTOMIND_SELECTED_MODEL" ]; then
    # 格式: providerId::apiUrl::apiKey::modelId::ignoreSslErrors(1/0，第5字段可选)
    API_URL=$(echo "$ONTOMIND_SELECTED_MODEL" | awk -F'::' '{print $2}')
    API_KEY=$(echo "$ONTOMIND_SELECTED_MODEL" | awk -F'::' '{print $3}')
    MODEL_ID=$(echo "$ONTOMIND_SELECTED_MODEL" | awk -F'::' '{print $4}')
    IGNORE_SSL=$(echo "$ONTOMIND_SELECTED_MODEL" | awk -F'::' '{print $5}')
fi

# 如果用户未指定模型，从 ontomind-mcp 获取默认配置
if [ -z "$API_KEY" ]; then
    MODEL_CONFIG_URL="${JUPYTER_AI_MODEL_CONFIG_ENDPOINT:-http://ontomind-mcp:8101/api/v1/mdp/notebooks/default-model-config}"
    if MODEL_JSON=$(curl -sS --connect-timeout 5 --max-time 10 "$MODEL_CONFIG_URL" 2>/dev/null); then
        API_URL=$(echo "$MODEL_JSON" | python3 -c "import sys,json; d=json.load(sys.stdin).get('data',{}); print(d.get('apiUrl',''))" 2>/dev/null || true)
        API_KEY=$(echo "$MODEL_JSON" | python3 -c "import sys,json; d=json.load(sys.stdin).get('data',{}); print(d.get('apiKey',''))" 2>/dev/null || true)
        MODEL_ID=$(echo "$MODEL_JSON" | python3 -c "import sys,json; d=json.load(sys.stdin).get('data',{}); print(d.get('modelId',''))" 2>/dev/null || true)
        IGNORE_SSL=$(echo "$MODEL_JSON" | python3 -c "import sys,json; d=json.load(sys.stdin).get('data',{}); print('1' if d.get('ignoreSslErrors') else '0')" 2>/dev/null || echo "0")
    fi
fi

# 注入环境变量
if [ -n "$API_KEY" ] && [ -n "$API_URL" ]; then
    # LiteLLM 会自动追加 /chat/completions，去掉 API URL 尾部重复部分
    API_BASE="$API_URL"
    API_BASE="${API_BASE%/chat/completions}"
    API_BASE="${API_BASE%/v1/chat/completions}"

    export OPENAI_API_KEY="$API_KEY"
    export OPENAI_API_BASE="$API_BASE"
    export LITELLM_API_KEY="$API_KEY"
    export LITELLM_API_BASE="$API_BASE"
    export LITELLM_MODEL="${MODEL_ID:-}"
    if [ "$IGNORE_SSL" = "1" ] || [ "$IGNORE_SSL" = "true" ]; then
        export OPENAI_SSL_VERIFY="false"
    else
        export OPENAI_SSL_VERIFY="true"
    fi
    echo ">> [JupyterHub] Model: ${LITELLM_MODEL} @ ${API_BASE}" >&2

    # 写入 Jupyter AI 配置文件
    JAI_DIR="/home/jovyan/.local/share/jupyter/jupyter_ai"
    mkdir -p "$JAI_DIR"
    MODEL_FULL="openai/${LITELLM_MODEL}"
    cat > "$JAI_DIR/config.json" << JAIEOF
{
    "model_provider_id": "$MODEL_FULL",
    "embeddings_provider_id": null,
    "completions_model_provider_id": null,
    "api_keys": {},
    "send_with_shift_enter": false,
    "default_persona": "OntoMind",
    "fields": {
        "$MODEL_FULL": {
            "model_id": "${LITELLM_MODEL}",
            "api_base": "$API_BASE"
        }
    },
    "embeddings_fields": {},
    "completions_fields": {}
}
JAIEOF
    echo ">> [JupyterHub] Config written: $MODEL_FULL @ $API_BASE" >&2
else
    echo ">> [JupyterHub] WARNING: No model config available" >&2
fi

echo ">> [JupyterHub] User: ${JUPYTERHUB_USER:-default}" >&2

# === 持久化 chat 协作状态到共享卷（每用户目录） ===
# 根因：chat 历史是 YDoc CRDT 文档，`.chat` 文件本身挂在 notebooks_data 卷上能持久，
# 但 SQLiteYStore（ystore.db）与 jupyter_server_fileid 的 file_id 映射默认落在
# 容器可写层，随 DockerSpawner.remove=True 一起丢失 → 重进后打开历史 chat 报
# "Failed to initialize the document"。两者一起落到共享卷的每用户目录，跨重启存活；
# 只持久化其一会出现「ystore 在、file_id 映射丢」→ "No path found for file ID"。
YSTORE_DIR="${USER_DIR}/.jupyter"
mkdir -p "$YSTORE_DIR"
YSTORE_OWNER=$(stat -c '%u' "$YSTORE_DIR" 2>/dev/null || echo "0")
if [ "$YSTORE_OWNER" != "1000" ]; then
    sudo -n chown -R 1000:100 "$YSTORE_DIR" 2>/dev/null || true
fi

# 多用户链路 jupyterhub-singleuser 只读 jupyter_server_config.py；先删旧行再追加。
if [ -f /home/jovyan/.jupyter/jupyter_server_config.py ]; then
    sed -i "/^c\.SQLiteYStore\.db_path = /d" /home/jovyan/.jupyter/jupyter_server_config.py 2>/dev/null || true
    sed -i "/^c\.BaseFileIdManager\.db_path = /d" /home/jovyan/.jupyter/jupyter_server_config.py 2>/dev/null || true
fi
cat >> /home/jovyan/.jupyter/jupyter_server_config.py << PYEOF

# Per-user YDoc chat persistence（写到共享卷，跨容器重启存活）
c.SQLiteYStore.db_path = '${YSTORE_DIR}/jupyter_ystore.db'
c.BaseFileIdManager.db_path = '${YSTORE_DIR}/file_id_manager.db'
PYEOF

# === 改变工作目录到 jovyan 家目录 ===
# pycrdt SQLiteYStore 默认相对路径 .jupyter_ystore.db，CWD=/ 下创建失败
cd /home/jovyan

exec jupyterhub-singleuser "$@" --ServerApp.root_dir="${USER_DIR}"
