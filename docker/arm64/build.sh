#!/usr/bin/env bash
# =============================================================
# OntoMind ARM64 (aarch64) 镜像构建脚本
#
# 在 Windows x86 + WSL2 + Docker 环境下编译 ARM64 版本镜像。
# 与 x86 构建脚本 (docker/rebuild.sh, docker/dev-build.sh) 完全独立。
#
# 前置条件（一次性）:
#   sudo apt update && sudo apt install -y qemu-user-static
#   docker run --rm --privileged multiarch/qemu-user-static --reset -p yes
#
# 注意：使用 Docker 默认 buildx 驱动（docker driver），
# 不需要创建额外的 builder 实例。默认驱动已支持 --platform 配合 binfmt_misc。
#
# 使用方法:
#   bash docker/arm64/build.sh                  # 全量构建所有 ARM64 镜像
#   bash docker/arm64/build.sh --rebuild        # 强制从源码重编译（保留 Docker 层缓存，增量）
#   bash docker/arm64/build.sh --no-cache       # 全量重编（同时清 Docker 层缓存，重新下载）
#   bash docker/arm64/build.sh --dry-run        # 仅显示构建步骤
#   bash docker/arm64/build.sh --service oxirs  # 仅构建 OxiRS
#   bash docker/arm64/build.sh --service server # 仅构建 Server + 前端
#   bash docker/arm64/build.sh --service agent  # 仅构建 Python 服务
#
# 构建顺序:
#   1. ARM64 基础镜像 (python-base)
#   2. OxiRS ARM64 二进制 (交叉编译 aarch64-unknown-linux-gnu)
#   3. OxiRS + Server + Nginx ARM64 镜像
#   4. Python 服务 ARM64 镜像 (agent/mcp/ray/notebook)
#
# 输出镜像标签格式: <name>:latest-arm64
# =============================================================
set -euo pipefail

FORCE=false
DOCKER_NO_CACHE=false
DRY_RUN=false
SERVICE=""

usage() {
    echo "Usage: $0 [OPTIONS]"
    echo ""
    echo "Options:"
    echo "  --rebuild, -r      强制从源码重编译（保留 Docker 层缓存，增量）"
    echo "  --no-cache, -f     全量重编（同时清 Docker 层缓存，重新下载）"
    echo "  --dry-run, -n      仅显示构建步骤，不执行"
    echo "  --service, -s NAME 仅构建指定服务: oxirs | server | agent | all"
    echo "  --help, -h         帮助信息"
    echo ""
    echo "Examples:"
    echo "  $0                              # 全量构建所有 ARM64 镜像"
    echo "  $0 --service oxirs              # 仅构建 OxiRS ARM64"
    echo "  $0 --service server             # 仅构建 Server ARM64"
    echo "  $0 --rebuild                    # 改了 oxirs-src 后重编（快，增量）"
    echo "  $0 --no-cache                   # 全量重编（仅层缓存损坏时用）"
    exit 0
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --rebuild|-r)    FORCE=true; shift ;;
        --no-cache|-f)   FORCE=true; DOCKER_NO_CACHE=true; shift ;;
        --dry-run|-n)    DRY_RUN=true; shift ;;
        --service|-s)    SERVICE="$2"; shift 2 ;;
        --help|-h)       usage ;;
        *) echo "Unknown: $1"; usage ;;
    esac
done

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"  # docker/arm64/ → docker/ → project root

# ===================================================================
# Hermes wheel 保鲜：改 hermes-ontomind.patch（tools/mcp_tool.py 定制）后须重建 wheel，
# 否则代理网关身份头 X-Ontomind-Session-Token 不生效，admin 也会报「无权访问该外部 MCP 服务」。
# Dockerfile.agent / Dockerfile.dots 都 COPY ontomind-agent/lib/hermes_agent-*.whl，由
# prepare-hermes.sh 从 Gitee fork（本地缓存）clone + 打包装备。按 mtime 判断是否重建，
# 放在 rsync 之前：新 wheel 落回 /mnt/d 工作区持久化，再由下方 rsync 带入原生构建目录。
# ===================================================================
HERMES_PREP="$REPO_ROOT/ontomind-agent/scripts/prepare-hermes.sh"
HERMES_PATCH="$REPO_ROOT/ontomind-agent/scripts/hermes-ontomind.patch"
HERMES_WHEEL="$(ls "$REPO_ROOT"/ontomind-agent/lib/hermes_agent-*.whl 2>/dev/null | head -1 || true)"
_hermes_reason=""
if [ ! -f "$HERMES_PREP" ]; then
  :  # 无 prepare-hermes.sh（精简构建上下文）跳过
elif $FORCE; then
  _hermes_reason="--rebuild 强制"
elif [ -z "$HERMES_WHEEL" ]; then
  _hermes_reason="wheel 缺失"
elif [ -f "$HERMES_PATCH" ] && [ "$HERMES_PATCH" -nt "$HERMES_WHEEL" ]; then
  _hermes_reason="hermes-ontomind.patch 已更新"
elif [ "$HERMES_PREP" -nt "$HERMES_WHEEL" ]; then
  _hermes_reason="prepare-hermes.sh 已更新"
fi

if [ -n "$_hermes_reason" ]; then
  echo ""
  echo "━━━ [pre] 重建 Hermes wheel（$_hermes_reason）━━━"
  if $DRY_RUN; then
    echo "  [DRY-RUN] (cd \"$REPO_ROOT/ontomind-agent\" && ./scripts/prepare-hermes.sh)"
  elif ! (cd "$REPO_ROOT/ontomind-agent" && ./scripts/prepare-hermes.sh); then
    echo "  ⚠ Hermes wheel 重建失败，回退使用已提交的旧 wheel（身份头修复可能未生效，请检查网络/依赖后重试）"
  fi
fi

# ===================================================================
# WSL2 /mnt/ 加速：将项目 rsync 到原生 Linux 文件系统
# /mnt/d 通过 9P 协议访问 Windows NTFS，Docker 构建上下文扫描极慢（3MB→695s）
# rsync 到 ~/ 后构建上下文仅需 3-5s
# ===================================================================
if [[ "$REPO_ROOT" == /mnt/* ]] && [[ "${SKIP_RSYNC:-0}" != "1" ]]; then
    NATIVE_ROOT="$HOME/ontomind-platform-jena-arm64"
    echo ""
    echo "  ⚡ 检测到项目位于 Windows 驱动器 ($REPO_ROOT)"
    echo "  ⚡ rsync 到 WSL2 原生文件系统 ($NATIVE_ROOT) 以加速 Docker 构建..."

    if [[ ! -d "$NATIVE_ROOT" ]] || [[ "${FORCE_RSYNC:-0}" = "1" ]]; then
        mkdir -p "$NATIVE_ROOT"
        rsync -a --progress \
            --exclude '.git' \
            --exclude '**/target/' \
            --exclude '**/node_modules/' \
            --exclude '**/dist/' \
            --exclude '**/build/' \
            --exclude '**/__pycache__/' \
            --exclude '**/*.pyc' \
            --exclude '**/*.class' \
            --exclude 'ontomind-deploy/' \
            --exclude 'ontomind-deploy-arm64/' \
            --exclude '/storage/' \
            --exclude 'logs/' \
            --exclude 'uploads/' \
            --exclude 'docker/data/' \
            --exclude 'docker/data-dev/' \
            "$REPO_ROOT/" \
            "$NATIVE_ROOT/"
        echo "  ✓ rsync 完成"
    else
        # 增量同步：只复制变更文件，比全量 rsync 快
        echo "  → 已有缓存，增量同步..."
        rsync -a --progress --delete \
            --exclude '.git' \
            --exclude '**/target/' \
            --exclude '**/node_modules/' \
            --exclude '**/dist/' \
            --exclude '**/build/' \
            --exclude '**/__pycache__/' \
            --exclude '**/*.pyc' \
            --exclude '**/*.class' \
            --exclude 'ontomind-deploy/' \
            --exclude 'ontomind-deploy-arm64/' \
            --exclude '/storage/' \
            --exclude 'logs/' \
            --exclude 'uploads/' \
            --exclude 'docker/data/' \
            --exclude 'docker/data-dev/' \
            "$REPO_ROOT/" \
            "$NATIVE_ROOT/"
        echo "  ✓ 增量同步完成"
    fi

    # 切换到原生路径
    REPO_ROOT="$NATIVE_ROOT"
    echo "  → 构建目录: $REPO_ROOT"
    echo ""
fi

LIB_DIR="$REPO_ROOT/ontomind-agent/lib"
OXIRS_CACHE="$LIB_DIR/oxirs-arm64"  # 独立于 x86 的缓存目录 (lib/oxirs/)

PLATFORM="linux/arm64"

# ===================================================================
# 宿主机环境检测
# ===================================================================
HOST_ARCH=$(uname -m)
IS_REAL_ARM=false   # 真正的 ARM 硬件（或 KVM 加速 VM）
IS_QEMU_ARM=false   # QEMU 模拟的 ARM（慢，应交叉编译）
IS_X86=false        # x86 宿主机

# 检测是否在 QEMU 模拟环境中（/proc/cpuinfo 含 "QEMU" 或模型为通用虚拟 CPU）
check_qemu() {
    if [ -f /proc/cpuinfo ] && grep -qi "qemu\|TCG" /proc/cpuinfo 2>/dev/null; then
        return 0
    fi
    # virt-what / systemd-detect-virt 备选
    if command -v systemd-detect-virt >/dev/null 2>&1; then
        local virt=$(systemd-detect-virt 2>/dev/null || true)
        if [ "$virt" = "qemu" ] || [ "$virt" = "oracle" ]; then
            return 0
        fi
    fi
    return 1
}

case "$HOST_ARCH" in
    aarch64|arm64|armv8*)
        if check_qemu; then
            IS_QEMU_ARM=true
        else
            IS_REAL_ARM=true
        fi
        ;;
    x86_64|amd64)
        IS_X86=true
        ;;
    *)
        echo "警告: 未知架构 $HOST_ARCH，假定为 x86 交叉编译"
        IS_X86=true
        ;;
esac

# 构建模式标签
if $IS_REAL_ARM; then
    BUILD_MODE="原生 ARM64 编译"
elif $IS_QEMU_ARM; then
    BUILD_MODE="QEMU 模拟 ARM（建议用交叉编译加速）"
else
    BUILD_MODE="x86 交叉编译/模拟"
fi

# ===================================================================
# QEMU binfmt_misc 预检（x86 交叉编译 arm64 时必需）
# x86 上 `docker buildx build --platform linux/arm64` 的 RUN 步骤要执行 arm64
# 的 /bin/sh，依赖内核 binfmt_misc 把 arm64 二进制交给 QEMU 模拟。两个坑：
#   1. WSL/Docker 重启会清空 binfmt_misc 注册（F 固定位只撑到内核重启前），
#      未注册时 RUN 报 "exec /bin/sh: exec format error"；
#   2. multiarch/qemu-user-static:latest 停留在 qemu 7.2（2023 停更），7.2 不
#      支持 FEAT_MOPS，会让 ubuntu:24.04(glibc2.39) 的 python3.12 段错误
#      (SIGSEGV, status -11)。故优先挂载宿主机 qemu-user-static(>=8.2 支持
#      MOPS) 覆盖镜像内旧版。
# 每次构建都强制重注册（开销 ~2s），确保 binfmt 一定指向正确版本，而非只在
# 缺失时才注册（缺失检测漏掉"已注册但版本过旧"的情形）。
# ===================================================================
if $IS_X86 && ! $DRY_RUN; then
    echo ""
    echo "  → 注册 QEMU binfmt_misc（x86 交叉编译 arm64 的 RUN 依赖）..."
    if [ -x /usr/bin/qemu-aarch64-static ]; then
        # 宿主机 qemu 8.2+ 支持 FEAT_MOPS，覆盖镜像内旧版 qemu 7.2
        if docker run --rm --privileged \
            -v /usr/bin/qemu-aarch64-static:/usr/bin/qemu-aarch64-static:ro \
            multiarch/qemu-user-static --reset -p yes >/tmp/qemu-binfmt.log 2>&1; then
            echo "  ✓ QEMU binfmt_misc 注册完成（宿主机 qemu）"
        else
            echo "  ✗ 注册失败，日志如下，请手动执行后重试:"
            tail -5 /tmp/qemu-binfmt.log
            echo "     docker run --rm --privileged -v /usr/bin/qemu-aarch64-static:/usr/bin/qemu-aarch64-static:ro multiarch/qemu-user-static --reset -p yes"
            exit 1
        fi
    else
        echo "  ⚠ 宿主机未装 qemu-user-static，回退镜像内置 qemu（7.2 不支持 MOPS，python3.12 可能段错误）"
        if docker run --rm --privileged multiarch/qemu-user-static --reset -p yes >/tmp/qemu-binfmt.log 2>&1; then
            echo "  ✓ QEMU binfmt_misc 注册完成（镜像内置 qemu）"
        else
            echo "  ✗ 注册失败，日志如下，请手动执行后重试:"
            tail -5 /tmp/qemu-binfmt.log
            echo "     sudo apt update && sudo apt install -y qemu-user-static"
            echo "     docker run --rm --privileged -v /usr/bin/qemu-aarch64-static:/usr/bin/qemu-aarch64-static:ro multiarch/qemu-user-static --reset -p yes"
            exit 1
        fi
    fi
    echo ""
fi

# 镜像名称映射（ARM64 变体）
PYTHON_BASE_ARM="ontomind/python-base:latest-arm64"
OXIRS_IMAGE="ontomind/oxirs:latest-arm64"
SERVER_IMAGE="ontomind/server:latest-arm64"
FRONTEND_IMAGE="ontomind/web:latest-arm64"
AGENT_IMAGE="ontomind/agent:latest-arm64"
DOTS_IMAGE="ontomind/dots:latest-arm64"
MCP_IMAGE="ontomind/mcp:latest-arm64"
RAY_IMAGE="ontomind/ray:latest-arm64"
NOTEBOOK_IMAGE="ontomind/notebook:latest-arm64"
JUPYTERHUB_IMAGE="ontomind/jupyterhub:latest-arm64"
# BuildKit 构建参数，传递给 Python 服务的 Dockerfile
PYTHON_BASE_ARG="PYTHON_BASE=$PYTHON_BASE_ARM"

# buildx 基础参数
#   真正 ARM：无需 --platform（Docker 原生编译，最快）
#   QEMU 模拟 ARM / x86：--platform linux/arm64（OxiRS 走交叉编译）
if $IS_REAL_ARM; then
    BUILDX_BASE="docker buildx build"
elif $IS_QEMU_ARM; then
    echo ""
    echo "  ⚠ 检测到 QEMU 模拟 ARM 环境，性能受限"
    echo "    OxiRS (Rust) 将使用交叉编译替代模拟编译 (~15min vs ~45min)"
    echo ""
    BUILDX_BASE="docker buildx build --platform $PLATFORM"
else
    BUILDX_BASE="docker buildx build --platform $PLATFORM"
fi
if $DOCKER_NO_CACHE; then
    BUILDX_BASE="$BUILDX_BASE --no-cache"
fi
# 默认不拉取（国内网络不稳定时可避免超时），设 DOCKER_PULL=1 恢复拉取
if [ "${DOCKER_PULL:-0}" != "1" ]; then
    BUILDX_BASE="$BUILDX_BASE --pull=false"
fi

cd "$REPO_ROOT"

START_TIME=$(date +%s)

echo "============================================================"
echo " OntoMind ARM64 (aarch64) 镜像构建"
echo " 时间: $(date '+%Y-%m-%d %H:%M:%S')"
echo " 目标平台: $PLATFORM"
echo " 宿主机: $HOST_ARCH ($BUILD_MODE)"
echo " 强制重编译: $FORCE"
if [[ -n "$SERVICE" ]]; then
    echo " 指定服务: $SERVICE"
fi
echo "============================================================"
echo ""

# ─── 辅助函数 ───

dry_or_exec() {
    if $DRY_RUN; then
        echo "  [DRY-RUN] $*"
    else
        echo "  > $*"
        eval "$@"
    fi
}

build_step_header() {
    echo ""
    echo "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
    echo " $1"
    echo "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
}

# ===================================================================
# Step 1: ARM64 基础镜像
# ===================================================================
build_python_base() {
    build_step_header "Step 1/4: ARM64 基础镜像 (python-base)"

    # python-base Dockerfile 纯基于 python:3.11-slim-bookworm（官方多架构）
    # 直接用 --platform 即可产出 ARM64 版本
    dry_or_exec $BUILDX_BASE \
        --load \
        -f docker/Dockerfile.python-base \
        -t "$PYTHON_BASE_ARM" \
        .
    echo "  -> $PYTHON_BASE_ARM"
}

# ===================================================================
# Step 2: OxiRS ARM64 二进制（交叉编译）
# ===================================================================
build_oxirs() {
    build_step_header "Step 2/4: OxiRS ARM64 二进制 (交叉编译)"

    if $DRY_RUN; then
        echo "  [DRY-RUN] Build OxiRS ARM64 binary via docker/arm64/oxirs/Dockerfile"
        echo "  [DRY-RUN] Package via docker/oxirs/Dockerfile.prebuilt"
        return
    fi

    # 智能缓存：已有 ARM64 二进制则直接打包，跳过源码编译
    if [[ -f "$OXIRS_CACHE/oxirs" ]] && ! $FORCE; then
        echo "  [2a] ARM64 二进制缓存命中，跳过源码编译"
        echo "  -> 缓存位置: $OXIRS_CACHE"
        ls -lh "$OXIRS_CACHE/oxirs"
        echo "  使用 --rebuild 强制重编译（保留 Docker 层缓存）；--no-cache 全量清缓存"
        echo ""
    else
        # 2a: 交叉编译 OxiRS ARM64 二进制（x86 宿主机原生编译 → aarch64 target）
        echo "  [2a] 交叉编译 OxiRS (aarch64-unknown-linux-gnu) ..."
        $BUILDX_BASE \
            --load \
            -f docker/arm64/oxirs/Dockerfile \
            -t ontomind/oxirs-builder:tmp-arm64 \
            ontomind-agent/lib/oxirs-src

        # 2b: 提取二进制到 ARM 专用缓存目录
        echo "  [2b] 提取 ARM64 二进制到缓存目录 ..."
        CID=$(docker create ontomind/oxirs-builder:tmp-arm64)
        mkdir -p "$OXIRS_CACHE"
        OLD_HASH=""
        if [[ -f "$OXIRS_CACHE/oxirs" ]]; then
            OLD_HASH=$(sha256sum "$OXIRS_CACHE/oxirs" | awk '{print $1}')
        fi
        docker cp "$CID:/app/." "$OXIRS_CACHE/"
        docker rm "$CID" > /dev/null 2>&1
        docker rmi ontomind/oxirs-builder:tmp-arm64 > /dev/null 2>&1 || true
        chmod +x "$OXIRS_CACHE/oxirs" 2>/dev/null || true
        # docker cp 保留容器内 mtime；仅在内容真正变化时刷成当前时间，避免时间戳新鲜度守卫误判 stale
        NEW_HASH=$(sha256sum "$OXIRS_CACHE/oxirs" | awk '{print $1}')
        if [[ "$OLD_HASH" != "$NEW_HASH" ]]; then
            touch "$OXIRS_CACHE/oxirs" 2>/dev/null || true
        fi

        echo "  -> ARM64 二进制已缓存: $OXIRS_CACHE"
        ls -lh "$OXIRS_CACHE/"
    fi  # 结束智能缓存判断

    # 2c: 打包 ARM64 OxiRS 运行时镜像
    # 通过 OXIRS_BIN_DIR 指定 ARM 独立缓存目录，避免覆盖 x86 二进制
    echo "  [2c] 打包 ARM64 OxiRS 运行时镜像 ..."
    $BUILDX_BASE \
        --load \
        -f docker/oxirs/Dockerfile.prebuilt \
        --build-arg "OXIRS_BIN_DIR=ontomind-agent/lib/oxirs-arm64" \
        -t "$OXIRS_IMAGE" \
        .
    echo "  -> $OXIRS_IMAGE"
}

# ===================================================================
# Step 3: Server + 前端镜像
# ===================================================================
build_server() {
    build_step_header "Step 3/4: Server + 前端 ARM64 镜像"

    # 3a: Server — x86 Maven 编译 JAR + ARM64 JRE 运行时
    # Dockerfile 自包含 Maven 依赖下载和编译，无需外部 maven-deps 镜像
    # rmlmapper / rdfizer-wheels 已从主构建上下文移除（ontomind-server/.dockerignore 排除大件），
    # 改由 --build-context 命名上下文提供（与 x86 compose additional_contexts 同义）。
    echo "  [3a] 构建 Server ARM64 镜像 ..."
    dry_or_exec $BUILDX_BASE \
        --load \
        --build-context rmlmapper=ontomind-server/rmlmapper \
        --build-context rdfizer-wheels=ontomind-server/rdfizer-wheels \
        -f docker/arm64/server/Dockerfile \
        -t "$SERVER_IMAGE" \
        ontomind-server
    echo "  -> $SERVER_IMAGE"

    # 3b: 前端 Nginx — Node.js 编译 + ARM64 Nginx 运行时
    echo "  [3b] 构建前端 ARM64 镜像 ..."
    dry_or_exec $BUILDX_BASE \
        --load \
        -f ontomind-web/Dockerfile \
        -t "$FRONTEND_IMAGE" \
        .
    echo "  -> $FRONTEND_IMAGE"
}

# ===================================================================
# Step 4: Python 服务镜像
# ===================================================================
build_python_services() {
    build_step_header "Step 4/4: Python 服务 ARM64 镜像"

    # 4a: Agent Service (Hermes)
    echo "  [4a] Agent Service ..."
    dry_or_exec $BUILDX_BASE \
        --load \
        -f ontomind-agent/Dockerfile.agent \
        --build-arg "$PYTHON_BASE_ARG" \
        -t "$AGENT_IMAGE" \
        .
    echo "  -> $AGENT_IMAGE"

    # 4c: MCP Server
    echo "  [4c] MCP Server ..."
    dry_or_exec $BUILDX_BASE \
        --load \
        -f ontomind-mcp/Dockerfile \
        --build-arg "$PYTHON_BASE_ARG" \
        -t "$MCP_IMAGE" \
        ontomind-mcp
    echo "  -> $MCP_IMAGE"

    # 4d: Ray Service
    echo "  [4d] Ray Service ..."
    dry_or_exec $BUILDX_BASE \
        --load \
        -f ontomind-ray/Dockerfile \
        --build-arg "$PYTHON_BASE_ARG" \
        -t "$RAY_IMAGE" \
        ontomind-ray
    echo "  -> $RAY_IMAGE"

    # 4e: Notebook (JupyterLab)
    echo "  [4e] Notebook Service ..."
    dry_or_exec $BUILDX_BASE \
        --load \
        -f ontomind-notebook/Dockerfile \
        --build-arg "$PYTHON_BASE_ARG" \
        -t "$NOTEBOOK_IMAGE" \
        ontomind-notebook
    echo "  -> $NOTEBOOK_IMAGE"

    # 4f: JupyterHub (多架构官方镜像，无需 ARG)
    echo "  [4f] JupyterHub ..."
    dry_or_exec $BUILDX_BASE \
        --load \
        -f ontomind-notebook/jupyterhub/Dockerfile \
        -t "$JUPYTERHUB_IMAGE" \
        ontomind-notebook/jupyterhub
    echo "  -> $JUPYTERHUB_IMAGE"

    # 4g: Dots Service (主动值守/交互式本体建模，独立于 Agent 的 Hermes 进程)
    echo "  [4g] Dots Service ..."
    dry_or_exec $BUILDX_BASE \
        --load \
        -f ontomind-agent/Dockerfile.dots \
        --build-arg "$PYTHON_BASE_ARG" \
        -t "$DOTS_IMAGE" \
        .
    echo "  -> $DOTS_IMAGE"
}

# ===================================================================
# 主流程
# ===================================================================

# 预拉取外部基础镜像：buildx 的 FROM 解析不走 daemon registry-mirrors
# （containerd 存储），直连 docker.io 报 "failed to resolve source metadata ... EOF"。
# 预拉到本地 plain tag 后，下方 --pull=false 在本地命中即可，不再连 docker.io。
# 构建结束（含中断）时恢复 amd64 plain tag，避免污染 x86 构建。
if ! $DRY_RUN; then
    # 先挂 trap 再拉取：即便 pull-build-images.sh 因某个镜像拉取失败（set -e 立即退出）
    # 而中断，plain tag 也一定会在 shell 退出时被恢复为 amd64。若 trap 挂在拉取之后，
    # 拉取失败会先触发 build.sh 的 set -e 退出、trap 尚未注册 → plain tag 永久残留 arm64，
    # 污染后续 x86 构建（报 "no match for platform in manifest"）。
    trap 'bash "$REPO_ROOT/docker/arm64/pull-build-images.sh" --restore-amd64 2>/dev/null || true' EXIT

    # rust 仅用于 oxirs 交叉编译 builder；若 ARM64 二进制已缓存，build_oxirs 走
    # [2a] 缓存命中跳过源码编译，无需 rust，直接跳过拉取（避免国内大层反复重试卡死）。
    SKIP_RUST_FLAG=""
    if [[ -f "$OXIRS_CACHE/oxirs" ]] && ! $FORCE; then
        SKIP_RUST_FLAG="--skip-rust"
    fi
    bash "$REPO_ROOT/docker/arm64/pull-build-images.sh" $SKIP_RUST_FLAG
fi

case "${SERVICE:-all}" in
    all)
        build_python_base
        build_oxirs
        build_server
        build_python_services
        ;;
    oxirs)
        build_oxirs
        ;;
    server)
        build_server
        ;;
    agent)
        build_python_base
        build_python_services
        ;;
    *)
        echo "Error: Unknown service '$SERVICE'. Valid: oxirs | server | agent | all"
        exit 1
        ;;
esac

# ===================================================================
# 完成
# ===================================================================
ELAPSED=$(( $(date +%s) - START_TIME ))
echo ""
echo "============================================================"
echo " ARM64 镜像构建完成! 耗时: ${ELAPSED}s ($(( ELAPSED / 60 ))min)"
echo "============================================================"
echo ""
echo "ARM64 镜像列表:"
docker images --format "  {{.Repository}}:{{.Tag}}  {{.Size}}  {{.CreatedAt}}" \
    | grep -E '\-arm64|ontomind' || echo "  (构建完成后可见)"
echo ""
echo "验证架构:"
echo "  docker inspect $OXIRS_IMAGE | grep Architecture"
echo "  docker inspect $SERVER_IMAGE | grep Architecture"
echo ""
echo "导出 ARM64 部署包:"
echo "  bash docker/arm64/deploy-export.sh"
echo ""
echo "x86 构建（互不影响）:"
echo "  bash docker/rebuild.sh"
echo "  bash docker/dev-build.sh"
