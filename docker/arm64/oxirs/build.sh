#!/usr/bin/env bash
# =============================================================
# Build OxiRS ARM64 (aarch64) binary via Docker buildx 交叉编译
# 并缓存到 ontomind-agent/lib/oxirs-arm64/
#
# 与 x86 版 docker/oxirs/build.sh 对称，但缓存目录独立：
#   x86   -> ontomind-agent/lib/oxirs/oxirs
#   arm64 -> ontomind-agent/lib/oxirs-arm64/oxirs
# 避免两架构二进制互相覆盖。
#
# Usage:
#   ./build.sh                    # smart: 已有缓存二进制则跳过编译
#   ./build.sh --rebuild          # 从源码重编，保留 docker 层缓存（快，增量）
#   ./build.sh --no-cache         # 全量重编（同时清 docker 层缓存，重新下载）
#   ./build.sh --skip-build       # 跳过编译，复用缓存二进制
#   ./build.sh --use-local PATH   # 用本地已编译的 arm64 二进制，跳过 Docker 编译
#   ./build.sh --skip-image-build # 只产出二进制，不打包镜像（供上层编排自建镜像）
#
# 前置条件：
#   Docker buildx 可用（Docker Desktop 默认内置；Linux 需 docker-buildx 插件）。
#   首次运行前注册 binfmt（仅当需要在本机运行 arm64 镜像时才强制；纯交叉编译不依赖 QEMU）：
#     docker run --rm --privileged multiarch/qemu-user-static --reset -p yes
#
# 编译完成后自动用 docker/arm64/build.sh --service oxirs 打包最终镜像
# （此时缓存已命中，只执行 Dockerfile.prebuilt 打包步骤，不再重复编译）。
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
LIB_DIR="$REPO_ROOT/ontomind-agent/lib/oxirs-arm64"
BUILD_IMAGE="ontomind/oxirs-builder:latest-arm64"
CACHED_BINARY="$LIB_DIR/oxirs"
PLATFORM="linux/arm64"

FORCE_REBUILD=false
DOCKER_NO_CACHE=false
SKIP_BUILD=false
SKIP_IMAGE_BUILD=false
LOCAL_BINARY=""

usage() {
    echo "Usage: $0 [OPTIONS]"
    echo ""
    echo "Options:"
    echo "  --rebuild, -r         Rebuild from source, keep docker layer cache (fast incremental)"
    echo "  --no-cache, -f        Full clean rebuild (also bust docker layer cache, re-downloads)"
    echo "  --skip-build, -s      Skip Docker build, reuse cached binary in lib/oxirs-arm64/"
    echo "  --use-local PATH, -l  Copy local pre-built binary and skip Docker build"
    echo "  --skip-image-build    Only build binary, skip image build (for orchestrators)"
    echo "  --help, -h            Show this help message"
    echo ""
    echo "Examples:"
    echo "  $0                              # Smart: skip build if cached binary exists"
    echo "  $0 --rebuild                    # Rebuild from source after editing oxirs-src"
    echo "  $0 --use-local ./target/aarch64-unknown-linux-gnu/release/oxirs"
    echo "  $0 --no-cache                   # Full clean rebuild (only when docker cache is corrupt)"
    exit 0
}

# Parse arguments
while [[ $# -gt 0 ]]; do
    case "$1" in
        --rebuild|-r)
            FORCE_REBUILD=true
            shift
            ;;
        --no-cache|-f)
            FORCE_REBUILD=true
            DOCKER_NO_CACHE=true
            shift
            ;;
        --skip-build|-s)
            SKIP_BUILD=true
            shift
            ;;
        --use-local|-l)
            if [[ $# -lt 2 ]]; then
                echo "Error: --use-local requires a PATH argument"
                exit 1
            fi
            LOCAL_BINARY="$2"
            shift 2
            ;;
        --skip-image-build)
            SKIP_IMAGE_BUILD=true
            shift
            ;;
        --help|-h)
            usage
            ;;
        *)
            echo "Error: Unknown option: $1"
            usage
            ;;
    esac
done

cd "$REPO_ROOT"

# ── 打包运行时镜像（Dockerfile.prebuilt 只 COPY 二进制）────────────────
# 二进制落盘后必须打包镜像，否则 ontomind/oxirs:latest-arm64 仍装旧二进制，
# 导出时源码新鲜度守卫会判 stale。这里统一自动执行，避免每次手工补一步。
build_image() {
    if $SKIP_IMAGE_BUILD; then
        echo ""
        echo "==> (跳过镜像打包) 二进制已就绪，镜像打包交由上层编排"
        return 0
    fi
    local NO_CACHE_FLAG=""
    if $DOCKER_NO_CACHE; then
        NO_CACHE_FLAG="--no-cache"
    fi
    echo ""
    echo "==> 打包运行时镜像 ontomind/oxirs:latest-arm64 ..."
    bash docker/arm64/build.sh --service oxirs $NO_CACHE_FLAG
    echo "==> 镜像打包完成: ontomind/oxirs:latest-arm64"
}

# ── Case 1: Use local pre-built binary ──
if [[ -n "$LOCAL_BINARY" ]]; then
    if [[ ! -f "$LOCAL_BINARY" ]]; then
        echo "Error: Local binary not found: $LOCAL_BINARY"
        exit 1
    fi
    echo "==> Copying local binary to lib/oxirs-arm64/..."
    mkdir -p "$LIB_DIR"
    cp "$LOCAL_BINARY" "$CACHED_BINARY"
    chmod +x "$CACHED_BINARY"
    echo "==> Binary cached:"
    ls -lh "$CACHED_BINARY"
    build_image
    exit 0
fi

# ── Case 2: Skip build and verify cached binary ──
if $SKIP_BUILD; then
    if [[ ! -f "$CACHED_BINARY" ]]; then
        echo "Error: No cached binary found at $CACHED_BINARY"
        echo "  Run '$0 --rebuild' to build from source, or"
        echo "  Run '$0 --use-local PATH' to provide a pre-built binary."
        exit 1
    fi
    echo "==> Using cached binary (skipping build):"
    ls -lh "$CACHED_BINARY"
    build_image
    exit 0
fi

# ── Case 3: Smart cache — skip build if binary already exists ──
if [[ -f "$CACHED_BINARY" ]] && ! $FORCE_REBUILD; then
    echo "==> Cached binary found, skipping source build:"
    ls -lh "$CACHED_BINARY"
    echo "    Use --rebuild to rebuild (keeps docker cache); --no-cache for a full clean rebuild."
    build_image
    exit 0
fi

# ── Case 4: Full cross-compile build ──
# QEMU binfmt_misc 预检（x86 交叉编译 arm64 时必需）：运行时 stage 的 RUN 要执行 arm64
# 的 /bin/sh，依赖内核 binfmt_misc 交给 QEMU 模拟。WSL/Docker 重启会清空注册，未注册时报
# "exec /bin/sh: exec format error"。每次强制重注册（~2s），优先挂宿主机 qemu(>=8.2 支持
# FEAT_MOPS) 覆盖镜像内置旧版 qemu 7.2（否则 ubuntu:24.04 的 python3.12 会段错误）。
if [ "$(uname -m)" = "x86_64" ] || [ "$(uname -m)" = "amd64" ]; then
    echo "==> 注册 QEMU binfmt_misc（arm64 运行时 RUN 依赖）..."
    if [ -x /usr/bin/qemu-aarch64-static ]; then
        docker run --rm --privileged \
            -v /usr/bin/qemu-aarch64-static:/usr/bin/qemu-aarch64-static:ro \
            multiarch/qemu-user-static --reset -p yes >/tmp/qemu-binfmt.log 2>&1 \
            || { echo "  ✗ binfmt 注册失败:"; tail -5 /tmp/qemu-binfmt.log; exit 1; }
        echo "  ✓ binfmt 注册完成（宿主机 qemu）"
    else
        echo "  ⚠ 宿主机未装 qemu-user-static，回退镜像内置 qemu（7.2 可能不支持 MOPS）"
        docker run --rm --privileged multiarch/qemu-user-static --reset -p yes >/tmp/qemu-binfmt.log 2>&1 \
            || { echo "  ✗ binfmt 注册失败:"; tail -5 /tmp/qemu-binfmt.log; exit 1; }
        echo "  ✓ binfmt 注册完成（镜像内置 qemu）"
    fi
fi
echo "==> 交叉编译 oxirs ARM64 二进制 (aarch64-unknown-linux-gnu) ..."
echo "    （首次 ~15min，后续走 Docker 层缓存 ~1-3min）"
NO_CACHE_ARG=""
if $DOCKER_NO_CACHE; then
    NO_CACHE_ARG="--no-cache"
    echo "    --no-cache 已传递到 docker buildx：强制重跑编译层（重，重新下载）"
fi
# 记录旧二进制哈希：重建后内容未变则不 touch，避免时间戳新鲜度守卫把「重编出相同二进制」误判 stale
OLD_HASH=""
if [[ -f "$CACHED_BINARY" ]]; then
    OLD_HASH=$(sha256sum "$CACHED_BINARY" | awk '{print $1}')
fi
docker buildx build --platform "$PLATFORM" --load $NO_CACHE_ARG \
    -f docker/arm64/oxirs/Dockerfile \
    -t "$BUILD_IMAGE" \
    ontomind-agent/lib/oxirs-src
echo "==> Build succeeded"

CID=$(docker create "$BUILD_IMAGE")
trap 'docker rm "$CID" > /dev/null 2>&1' EXIT

echo "==> 提取二进制到 lib/oxirs-arm64/ ..."
mkdir -p "$LIB_DIR"
docker cp "$CID:/app/oxirs" "$CACHED_BINARY"
chmod +x "$CACHED_BINARY"
# docker cp 保留容器内 mtime；仅在二进制内容真正变化时刷成当前时间——
# 内容没变就不 touch，否则时间戳新鲜度守卫会把「重编出相同二进制」误判为 stale。
NEW_HASH=$(sha256sum "$CACHED_BINARY" | awk '{print $1}')
if [[ "$OLD_HASH" != "$NEW_HASH" ]]; then
    touch "$CACHED_BINARY"
fi

echo "==> 二进制已缓存:"
ls -lh "$LIB_DIR/"
build_image
