#!/usr/bin/env bash
# =============================================================
# Clone hermes-agent source, build a wheel, and cache to lib/
# Docker build installs from the pre-built wheel (fast, no
# source compilation needed).
#
# Usage:
#   ./scripts/prepare-hermes.sh
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
LIB_DIR="$(cd "$SCRIPT_DIR/../lib" && pwd)"
GITEE_REPO="${HERMES_GITEE_REPO:-https://gitee.com/wuyuancunmin/hermes-agent.git}"

# ---- Step 1: 获取 hermes-agent 源码（持久缓存 + 增量 fetch，避免每次全量 clone）----
# 本地 vendored 副本 src/hermes-agent-main 是 gitignored 的过期镜像、非源头；真正源头是
# Gitee fork（干净上游）+ 本仓库 hermes-ontomind.patch。故用 ~/.cache 下的浅克隆做持久缓存：
# 首次 clone，之后 fetch --depth 1 增量更新（无变更秒过）；fetch 失败（离线）沿用本地缓存。
# 构建在缓存 clone 出的临时工作区进行，缓存本身不打补丁、不被污染。
HERMES_CACHE_DIR="${HERMES_CACHE_DIR:-$HOME/.cache/ontomind/hermes-agent}"
CACHE_GIT="$HERMES_CACHE_DIR/hermes-agent"

if [ -d "$CACHE_GIT/.git" ]; then
  echo "==> 更新 Hermes 缓存（fetch --depth 1，无变更秒过）..."
  if git -C "$CACHE_GIT" fetch --depth 1 origin 2>/dev/null; then
    git -C "$CACHE_GIT" reset --hard FETCH_HEAD
  else
    echo "  ⚠ fetch 失败（可能离线），沿用本地缓存 $CACHE_GIT"
  fi
else
  echo "==> 首次 clone hermes-agent（缓存到 $CACHE_GIT）..."
  rm -rf "$CACHE_GIT"   # 清理可能残留的半成品目录（上次 clone 中断）
  mkdir -p "$HERMES_CACHE_DIR"
  git clone --depth 1 "$GITEE_REPO" "$CACHE_GIT"
fi

# 从缓存 clone 出临时工作区（本地 hardlink clone，秒级、零网络），后续 apply patch + build 都在此进行。
WORK_DIR=$(mktemp -d)
trap "rm -rf '$WORK_DIR'" EXIT
git clone --quiet "$CACHE_GIT" "$WORK_DIR/hermes-agent"

# ---- Step 1.5: Apply OntoMind-specific patches (versioned in this repo, not upstream) ----
# 上游 hermes-agent 不维护 OntoMind 定制（X-Ontomind-Task-Id / X-Ontomind-User / X-Ontomind-Session-Token
# 逐调用头注入，供 agent bridge 按轮次转发 task_id、终端用户身份与会话 token）。定制以补丁形式
# 随 OntoMind 项目版本化，构建时合入，避免向 hermes-agent 上游推代码。补丁不匹配即中止，不产出坏 wheel。
ONT_PATCH="$SCRIPT_DIR/hermes-ontomind.patch"
if [ -f "$ONT_PATCH" ]; then
    echo "==> Applying OntoMind patches (task-id + user + session-token header forwarding)..."
    (cd "$WORK_DIR/hermes-agent" && git apply "$ONT_PATCH") || {
        echo "ERROR: 应用 OntoMind 补丁失败（上游 hermes-agent 结构变化，需重新生成补丁）" >&2
        exit 1
    }
else
    echo "WARNING: $ONT_PATCH 不存在，跳过 OntoMind 定制（task-id/user/session-token 头转发不生效）"
fi

# Clean unnecessary files to keep source lean
rm -rf "$WORK_DIR/hermes-agent/.git" \
       "$WORK_DIR/hermes-agent/venv" \
       "$WORK_DIR/hermes-agent/website" \
       "$WORK_DIR/hermes-agent/tests" \
       # optional-skills kept for Hermes 0.16+ official skill restore

# ---- Step 2: Build wheel ----
# hermes >= 0.20.x removed wheel/sdist support via a setup.py guard that raises
# unless HERMES_NIX_BUILD=1 (official distribution is now shell installer / Docker
# image / Nix). OntoMind's offline Docker build still needs a cached wheel, so we
# set the flag to permit the build. The resulting wheel ships code only (no
# locales/skills/web_dist/tui_dist) — the same as the prior 0.18.2 wheel; bundled
# optional-skills are copied separately in Step 3.
export HERMES_NIX_BUILD=1
echo "==> Building hermes wheel..."
cd "$WORK_DIR/hermes-agent"

# Use host Python, fall back to pip wheel
if command -v python3 &> /dev/null; then
    python3 -m pip install --no-cache-dir build \
        -i https://mirrors.aliyun.com/pypi/simple \
        --trusted-host mirrors.aliyun.com 2>/dev/null || true
    if python3 -m build --wheel --no-isolation 2>/dev/null; then
        # Find the project wheel (not dependency wheels like annotated_types, typing_extensions, etc.)
        WHEEL=$(ls dist/hermes_agent-*.whl dist/hermes_cli-*.whl 2>/dev/null | head -1) || true
    fi
fi

# Fallback: use pip wheel directly
if [ -z "${WHEEL:-}" ] || [ ! -f "${WHEEL:-}" ]; then
    echo "==> build failed, falling back to pip wheel..."
    pip3 install --no-cache-dir wheel \
        -i https://mirrors.aliyun.com/pypi/simple \
        --trusted-host mirrors.aliyun.com 2>/dev/null || true
    # Build only the project wheel (--no-deps avoids pulling dependency wheels into dist)
    pip3 wheel --no-cache-dir --no-deps -w dist . 2>/dev/null || {
        echo "ERROR: Failed to build hermes wheel. Ensure python3 and pip3 are available." >&2
        exit 1
    }
    WHEEL=$(ls dist/*.whl 2>/dev/null | head -1) || true
fi

if [ -z "${WHEEL:-}" ] || [ ! -f "${WHEEL:-}" ]; then
    echo "ERROR: No wheel found in dist/" >&2
    exit 1
fi

echo "==> Found wheel: $(basename "$WHEEL")"

# ---- Step 3: Cache wheel and optional-skills to lib/ ----
mkdir -p "$LIB_DIR"
rm -f "$LIB_DIR"/hermes_agent-*.whl "$LIB_DIR"/annotated_*.whl "$LIB_DIR"/typing_*.whl
cp "$WHEEL" "$LIB_DIR/"
echo "==> Wheel cached: $(du -sh "$LIB_DIR/$(basename "$WHEEL")" | cut -f1)"

# Preserve optional-skills for Docker build
# Hermes 0.16+ expects optional-skills/ under site-packages/ for repair-official
if [ -d "$WORK_DIR/hermes-agent/optional-skills" ]; then
    rm -rf "$LIB_DIR/optional-skills"
    cp -a "$WORK_DIR/hermes-agent/optional-skills" "$LIB_DIR/optional-skills"
    SKILL_COUNT=$(find "$LIB_DIR/optional-skills" -maxdepth 1 -type d | wc -l)
    echo "==> Optional skills preserved: ~$((SKILL_COUNT - 1)) entries"
fi

# Print version info for verification
WHEEL_VERSION=$(echo "$(basename "$WHEEL")" | grep -oP 'hermes_agent-\K[0-9.]+')
echo "==> Hermes Agent version: $WHEEL_VERSION"

rm -rf "$WORK_DIR"
trap - EXIT
echo "==> Done. Docker build will install from pre-built wheel."
