#!/bin/bash
# =============================================================
# Hermes CLI 安装脚本 (多源回退版)
# 安装优先级:
#   1. 备选 CDN 官方安装脚本 (res1.hermesagent.org.cn) - DNS更稳定
#   2. 腾讯 CDN 官方安装脚本 (res.hermesagent.org.cn)
#   3. Gitee 源码克隆安装
# 安装失败不退出(返回1)，由 Dockerfile 决定是否阻断构建
# =============================================================
set -e

HERMES_HOME="${HERMES_HOME:-$HOME/.hermes}"
INSTALL_DIR="${HERMES_INSTALL_DIR:-/tmp/hermes-install}"
TARGET_USER="${HERMES_TARGET_USER:-ontomind}"
TARGET_HOME="/home/$TARGET_USER"

# 安装源配置 (按优先级排列，res1 DNS 更稳定排在前面)
OFFICIAL_INSTALLERS=(
    "https://res1.hermesagent.org.cn/install.sh"
    "https://res.hermesagent.org.cn/install.sh"
)
GITEE_REPO="https://gitee.com/wuyuancunmin/hermes-agent.git"

echo "Installing Hermes CLI..."
echo "HERMES_HOME: $HERMES_HOME"
echo "TARGET_USER: $TARGET_USER"
echo "TARGET_HOME: $TARGET_HOME"
echo "INSTALL_DIR: $INSTALL_DIR"

# 检查是否已安装
if command -v hermes &> /dev/null; then
    echo "Hermes CLI already installed: $(hermes --version 2>&1 || echo 'version check failed')"
    exit 0
fi

# 创建目录
mkdir -p "$HERMES_HOME"

INSTALL_SUCCESS=false

# ============================================================
# 方法 1: 官方安装脚本 (多个 CDN，逐一尝试)
# ============================================================
for INSTALLER_URL in "${OFFICIAL_INSTALLERS[@]}"; do
    if [ "$INSTALL_SUCCESS" = "true" ]; then
        break
    fi

    CDN_NAME=$(echo "$INSTALLER_URL" | sed -E 's|https://([^/]+).*|\1|')
    echo ""
    echo "=== Method: Official installer ($CDN_NAME) ==="

    if curl -fsSL --connect-timeout 10 --max-time 120 "$INSTALLER_URL" -o /tmp/hermes-official-install.sh 2>&1; then
        chmod +x /tmp/hermes-official-install.sh
        echo "Running official installer with --skip-setup..."
        # --skip-setup 跳过交互式配置向导（Docker 构建环境无 tty）
        if bash /tmp/hermes-official-install.sh --skip-setup 2>&1; then
            # 验证 hermes 是否可用
            if command -v hermes &> /dev/null; then
                echo "Hermes installed successfully via $CDN_NAME"
                INSTALL_SUCCESS=true
            else
                echo "Installer completed but hermes not in PATH, searching..."
                HERMES_BIN=$(find / -name hermes -type f 2>/dev/null | head -1 || true)
                if [ -n "$HERMES_BIN" ]; then
                    echo "Found hermes at: $HERMES_BIN"
                    cp "$HERMES_BIN" /usr/local/bin/hermes 2>/dev/null || true
                    chmod +x /usr/local/bin/hermes 2>/dev/null || true
                    INSTALL_SUCCESS=true
                fi
            fi
        else
            echo "Official installer from $CDN_NAME failed"
        fi
        rm -f /tmp/hermes-official-install.sh
    else
        echo "Could not download installer from $CDN_NAME"
    fi
done

# ============================================================
# 方法 2: 从 Gitee 克隆源码安装 (最后回退)
# ============================================================
if [ "$INSTALL_SUCCESS" = "false" ]; then
    echo ""
    echo "=== Method: Git clone from Gitee (fallback) ==="
    rm -rf "$INSTALL_DIR"

    # 使用 GIT_TERMINAL_PROMPT=0 避免交互式认证提示
    if GIT_TERMINAL_PROMPT=0 git clone --depth 1 "$GITEE_REPO" "$INSTALL_DIR" 2>&1; then
        echo "Successfully cloned from Gitee"
        cd "$INSTALL_DIR"

        echo "Installing with uv pip install --system..."
        uv pip install --system -e ".[all]" -i https://mirrors.aliyun.com/pypi/simple --trusted-host mirrors.aliyun.com || \
        uv pip install --system -e "." -i https://mirrors.aliyun.com/pypi/simple --trusted-host mirrors.aliyun.com || \
        pip install -e ".[all]" || pip install -e "."

        if command -v hermes &> /dev/null; then
            INSTALL_SUCCESS=true
        fi
    else
        echo "Failed to clone from Gitee (repository may be private or unreachable)"
        rm -rf "$INSTALL_DIR"
    fi
fi

# ============================================================
# 安装结果处理
# ============================================================
if [ "$INSTALL_SUCCESS" = "false" ]; then
    echo ""
    echo "ERROR: All Hermes installation methods failed."
    echo "Tried: res1.hermesagent.org.cn, res.hermesagent.org.cn, Gitee"
    echo "Alternative: manually pull docker.xuanyuan.run/nousresearch/hermes-agent:latest"
    echo "and extract hermes binary to /usr/local/bin/"
    exit 1
fi

# ============================================================
# 迁移 Hermes 到目标用户目录（Docker 环境关键步骤）
#
# Hermes 官方安装脚本的典型行为：
#   1. 克隆源码到临时目录（如 /tmp/hermes-install/）
#   2. 在临时目录下创建 venv 并用 pip install -e 安装（editable 模式）
#   3. hermes_cli 等模块通过 __editable__.pth 指向源码目录
#   4. 创建 /usr/local/bin/hermes 作为 Python 入口脚本
#   5. 可能创建符号链接 ~/.local/bin/hermes → 临时目录 venv
#
# 问题：
#   - editable 安装通过 .pth 文件指向临时源码目录
#   - 如果直接复制 venv 而不保留源码，hermes_cli 模块就找不到了
#   - 如果用 pip install --no-deps 转为正式安装，pyproject.toml 可能
#     没有声明所有子包（如 agent.transports），导致部分模块缺失
#
# 解决方案：
#   1. 复制完整源码树到目标用户持久目录
#   2. 复制 venv 到目标用户持久目录
#   3. 修复 venv 中的 editable 路径（.pth 文件），指向新的源码位置
#   4. 修复 venv 中的 shebang 路径
#   5. 创建 bash wrapper 脚本
# ============================================================
echo ""
echo "=== Migrating Hermes to target user directory ==="

# 全面搜索 hermes venv 位置
HERMES_VENV_DIR=""
SEARCH_PATHS=(
    "$INSTALL_DIR/venv"
    "$INSTALL_DIR/.venv"
    "/root/.hermes/hermes-agent/venv"
    "$HOME/.hermes/hermes-agent/venv"
    "/root/.local/share/hermes/hermes-agent/venv"
    "$HOME/.local/share/hermes/hermes-agent/venv"
)

echo "Searching for hermes venv..."
for VENV_PATH in "${SEARCH_PATHS[@]}"; do
    if [ -d "$VENV_PATH" ] && [ -f "$VENV_PATH/bin/python" ]; then
        # 验证 venv 中确实有 hermes 相关内容
        if "$VENV_PATH/bin/python" -c "import hermes_cli" 2>/dev/null || [ -f "$VENV_PATH/bin/hermes" ]; then
            HERMES_VENV_DIR="$VENV_PATH"
            echo "Found hermes venv at: $HERMES_VENV_DIR"
            break
        else
            echo "Found venv at $VENV_PATH but hermes_cli not present, continuing search..."
        fi
    fi
done

# 如果标准路径没找到，做更广泛的搜索
if [ -z "$HERMES_VENV_DIR" ]; then
    echo "Standard paths not found, doing broad search..."
    # 查找包含 hermes 可执行文件的 venv
    HERMES_VENV_DIR=$(find /tmp /root /home -path "*/venv/bin/hermes" -type f 2>/dev/null | head -1 | xargs dirname 2>/dev/null || true)
    if [ -n "$HERMES_VENV_DIR" ]; then
        HERMES_VENV_DIR=$(dirname "$HERMES_VENV_DIR")  # venv/bin -> venv
        echo "Found hermes venv via broad search at: $HERMES_VENV_DIR"
    fi
fi

# 查找 hermes 源码目录
HERMES_SRC_DIR=""
# 方法1：从 venv 中的 editable .pth 文件提取源码路径
if [ -n "$HERMES_VENV_DIR" ]; then
    FINDER_PY=$(find "$HERMES_VENV_DIR/lib" -name "__editable___hermes_agent*_finder.py" 2>/dev/null | head -1)
    if [ -n "$FINDER_PY" ]; then
        # 从 MAPPING 字典中提取源码路径
        HERMES_SRC_DIR=$(grep -oP "['\"].*?hermes_cli['\"]:\s*['\"]\\K[^'\"]+" "$FINDER_PY" 2>/dev/null | head -1 || true)
        if [ -n "$HERMES_SRC_DIR" ]; then
            # 去掉末尾的 /hermes_cli，得到源码根目录
            HERMES_SRC_DIR=$(dirname "$HERMES_SRC_DIR")
            echo "Found hermes source from editable finder: $HERMES_SRC_DIR"
        fi
    fi
fi
# 方法2：从 venv 父目录推断
if [ -z "$HERMES_SRC_DIR" ] && [ -n "$HERMES_VENV_DIR" ]; then
    PARENT_DIR=$(dirname "$HERMES_VENV_DIR")
    if [ -f "$PARENT_DIR/setup.py" ] || [ -f "$PARENT_DIR/pyproject.toml" ]; then
        HERMES_SRC_DIR="$PARENT_DIR"
        echo "Found hermes source from venv parent: $HERMES_SRC_DIR"
    fi
fi
# 方法3：检查 INSTALL_DIR
if [ -z "$HERMES_SRC_DIR" ] && [ -d "$INSTALL_DIR" ] && [ -f "$INSTALL_DIR/pyproject.toml" ]; then
    HERMES_SRC_DIR="$INSTALL_DIR"
    echo "Found hermes source at INSTALL_DIR: $HERMES_SRC_DIR"
fi

echo "Hermes source directory: ${HERMES_SRC_DIR:-NOT FOUND}"
echo "Hermes venv directory: ${HERMES_VENV_DIR:-NOT FOUND}"

if [ "$TARGET_USER" != "root" ] && [ -d "$TARGET_HOME" ]; then
    TARGET_HERMES_DIR="$TARGET_HOME/.hermes"
    TARGET_VENV_DIR="$TARGET_HERMES_DIR/hermes-agent/venv"
    TARGET_SRC_DIR="$TARGET_HERMES_DIR/hermes-agent/src"

    # 步骤1：复制源码树到目标目录
    if [ -n "$HERMES_SRC_DIR" ] && [ -d "$HERMES_SRC_DIR" ]; then
        echo "Copying hermes source tree from $HERMES_SRC_DIR to $TARGET_SRC_DIR"
        mkdir -p "$TARGET_HERMES_DIR/hermes-agent"
        cp -a "$HERMES_SRC_DIR" "$TARGET_SRC_DIR" 2>/dev/null || cp -r "$HERMES_SRC_DIR" "$TARGET_SRC_DIR"
        echo "Source tree copied to $TARGET_SRC_DIR"
    else
        echo "WARNING: Could not find hermes source tree to copy"
    fi

    # 步骤2：复制 venv 到目标目录
    if [ -n "$HERMES_VENV_DIR" ] && [ -d "$HERMES_VENV_DIR" ]; then
        echo "Copying hermes venv from $HERMES_VENV_DIR to $TARGET_VENV_DIR"
        mkdir -p "$TARGET_HERMES_DIR/hermes-agent"
        cp -a "$HERMES_VENV_DIR" "$TARGET_HERMES_DIR/hermes-agent/" 2>/dev/null || cp -r "$HERMES_VENV_DIR" "$TARGET_HERMES_DIR/hermes-agent/"
        echo "Venv copied to $TARGET_VENV_DIR"
    else
        echo "WARNING: Could not find hermes venv to copy"
    fi

    # 步骤3：修复 venv 中的 editable 路径
    if [ -d "$TARGET_VENV_DIR" ]; then
        # 修复 editable finder 中的源码路径
        FINDER_PY=$(find "$TARGET_VENV_DIR/lib" -name "__editable___hermes_agent*_finder.py" 2>/dev/null | head -1)
        if [ -n "$FINDER_PY" ]; then
            echo "Fixing editable paths in $FINDER_PY"
            # 将所有指向旧源码路径的引用替换为新路径
            # 常见旧路径：/tmp/hermes-install/, /root/.hermes/hermes-agent/ 等
            OLD_PATHS=("/tmp/hermes-install" "/root/.hermes/hermes-agent/src" "/root/.hermes/hermes-agent")
            for OLD_PATH in "${OLD_PATHS[@]}"; do
                sed -i "s|$OLD_PATH/|$TARGET_SRC_DIR/|g" "$FINDER_PY"
            done
            echo "Fixed editable source paths to $TARGET_SRC_DIR"
        fi

        # 修复 venv 中的 shebang 路径
        if [ -d "$TARGET_VENV_DIR/bin" ]; then
            find "$TARGET_VENV_DIR/bin" -type f -exec sed -i "1s|^#!.*python.*|#!$TARGET_VENV_DIR/bin/python3|" {} \; 2>/dev/null || true
            echo "Fixed shebang lines in venv/bin scripts"
        fi

        # 修复 pyvenv.cfg 中的路径
        if [ -f "$TARGET_VENV_DIR/pyvenv.cfg" ]; then
            # 更新 command 行（仅影响日志，不影响功能）
            sed -i "s|command = .*|command = $TARGET_VENV_DIR/bin/python3 -m venv $TARGET_VENV_DIR|" "$TARGET_VENV_DIR/pyvenv.cfg" 2>/dev/null || true
        fi

        # 验证 hermes_cli 可用
        if "$TARGET_VENV_DIR/bin/python" -c "import hermes_cli; print('hermes_cli import OK')" 2>/dev/null; then
            echo "hermes_cli module verified in target venv"
        else
            echo "WARNING: hermes_cli not available in target venv"
        fi

        # 验证关键子模块
        if "$TARGET_VENV_DIR/bin/python" -c "from agent.transports import ACPTransport; print('agent.transports OK')" 2>/dev/null; then
            echo "agent.transports module verified"
        else
            echo "WARNING: agent.transports module not available (may cause runtime errors)"
        fi
    fi

    # 步骤4：复制 .hermes 下的其他配置文件（从源 hermes 配置目录）
    for HERMES_CONFIG_SRC in "/root/.hermes" "$HOME/.hermes"; do
        if [ -d "$HERMES_CONFIG_SRC" ] && [ "$HERMES_CONFIG_SRC" != "$TARGET_HERMES_DIR" ]; then
            # 复制 skills、sessions、memories 等（跳过 hermes-agent 和 .env 已存在的情况）
            for ITEM in skills sessions memories hooks cron audio_cache image_cache logs pairing; do
                if [ -d "$HERMES_CONFIG_SRC/$ITEM" ] && [ ! -d "$TARGET_HERMES_DIR/$ITEM" ]; then
                    cp -a "$HERMES_CONFIG_SRC/$ITEM" "$TARGET_HERMES_DIR/" 2>/dev/null || true
                fi
            done
            # 复制 .env 文件
            if [ -f "$HERMES_CONFIG_SRC/.env" ] && [ ! -f "$TARGET_HERMES_DIR/.env" ]; then
                cp "$HERMES_CONFIG_SRC/.env" "$TARGET_HERMES_DIR/" 2>/dev/null || true
            fi
        fi
    done

    # 步骤5：设置所有权
    chown -R "$TARGET_USER:$TARGET_USER" "$TARGET_HERMES_DIR"

    # 步骤6：在 /usr/local/bin 创建 hermes bash 包装脚本
    cat > /usr/local/bin/hermes << HERMES_WRAPPER
#!/bin/bash
# Hermes CLI wrapper - runs with target user's venv and source
HERMES_VENV="$TARGET_VENV_DIR"
HERMES_SRC="$TARGET_SRC_DIR"
export HERMES_HOME="$TARGET_HERMES_DIR"
if [ -d "\$HERMES_VENV" ] && [ -f "\$HERMES_VENV/bin/python" ]; then
    exec "\$HERMES_VENV/bin/python" -m hermes_cli.main "\$@"
else
    echo "ERROR: Hermes venv not found at \$HERMES_VENV"
    exit 1
fi
HERMES_WRAPPER
    chmod +x /usr/local/bin/hermes
    echo "Created hermes wrapper at /usr/local/bin/hermes"

    # 修复 ~/.local/bin/hermes 符号链接（如果存在且指向错误路径）
    LOCAL_BIN_HERMES="$TARGET_HOME/.local/bin/hermes"
    if [ -L "$LOCAL_BIN_HERMES" ] || [ -f "$LOCAL_BIN_HERMES" ]; then
        rm -f "$LOCAL_BIN_HERMES"
        ln -s /usr/local/bin/hermes "$LOCAL_BIN_HERMES"
        chown -h "$TARGET_USER:$TARGET_USER" "$LOCAL_BIN_HERMES" 2>/dev/null || true
        echo "Fixed ~/.local/bin/hermes symlink"
    fi

    # 确保目标用户的 .local/bin 存在
    mkdir -p "$TARGET_HOME/.local/bin"
    chown -R "$TARGET_USER:$TARGET_USER" "$TARGET_HOME/.local"

    # 清理 root 下的安装目录（节省空间）
    rm -rf /root/.hermes/hermes-agent /root/.local/bin/hermes 2>/dev/null || true
    echo "Cleaned up root hermes installation"
fi

# 如果没有找到 venv 结构（可能是 pip install --system 方式安装）
if [ -z "$HERMES_VENV_DIR" ]; then
    echo "No venv structure found, checking if hermes_cli is installed system-wide..."

    # 检查 hermes_cli 是否在系统 Python 中可用
    if python3 -c "import hermes_cli" 2>/dev/null; then
        echo "hermes_cli is available in system Python"
        # /usr/local/bin/hermes 的 Python 入口脚本应该能正常工作
        # 只需确保它对所有用户可执行
        chmod +x /usr/local/bin/hermes 2>/dev/null || true
    else
        echo "WARNING: hermes_cli not found in system Python either!"
        echo "Hermes CLI will likely not work. Attempting fallback..."

        # 回退：尝试直接用 pip 安装到系统
        if [ -d "$INSTALL_DIR" ]; then
            echo "Trying to install from $INSTALL_DIR with pip..."
            cd "$INSTALL_DIR"
            pip install --no-cache-dir -e ".[all]" -i https://mirrors.aliyun.com/pypi/simple --trusted-host mirrors.aliyun.com 2>/dev/null || \
            pip install --no-cache-dir -e "." -i https://mirrors.aliyun.com/pypi/simple --trusted-host mirrors.aliyun.com 2>/dev/null || \
            echo "Fallback pip install also failed"
        fi
    fi
fi

# 清理安装目录（在迁移完成之后）
# 注意：源码树已复制到目标目录，安全删除
rm -rf "$INSTALL_DIR"

# 确保 /usr/local/bin/hermes 对所有用户可执行
chmod +x /usr/local/bin/hermes 2>/dev/null || true

# 验证安装
echo ""
echo "=== Verifying Hermes installation ==="
hermes --version 2>&1 || {
    echo "ERROR: hermes --version failed"
    echo "Searching for hermes binary and venv..."
    find / -name hermes -type f 2>/dev/null || true
    find / -path "*/venv/bin/python" -type f 2>/dev/null | head -5 || true
    echo ""
    echo "Checking /usr/local/bin/hermes content:"
    cat /usr/local/bin/hermes 2>/dev/null || true
    exit 1
}

echo "Hermes CLI installed successfully!"
