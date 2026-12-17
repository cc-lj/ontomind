#!/usr/bin/env bash
# =============================================================
# Build OxiRS binary via Docker and cache to ontomind-agent/lib/oxirs/
#
# Usage:
#   ./build.sh                    # smart: skip build if cached binary exists
#   ./build.sh --rebuild          # rebuild from source, keep docker layer cache (fast, incremental)
#   ./build.sh --no-cache         # full clean rebuild (also busts docker layer cache, re-downloads)
#   ./build.sh --skip-build       # skip build, reuse cached binary
#   ./build.sh --use-local PATH   # copy local binary and skip Docker build
#   ./build.sh --skip-image-build # 只产出二进制，不重建运行时镜像（供 rebuild.sh 等上层编排自建镜像）
#
# After first build, binary is saved to:
#   ../../ontomind-agent/lib/oxirs/oxirs
# 二进制落盘后自动重建运行时镜像 ontomind/oxirs:latest（Dockerfile.prebuilt 只 COPY 二进制），
# 避免导出时源码新鲜度守卫因「二进制已新、镜像未更」误判 stale。
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
LIB_DIR="$REPO_ROOT/ontomind-agent/lib/oxirs"
BUILD_IMAGE="ontomind/oxirs-builder:latest"
CACHED_BINARY="$LIB_DIR/oxirs"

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
    echo "  --skip-build, -s      Skip Docker build, reuse cached binary in lib/oxirs/"
    echo "  --use-local PATH, -l  Copy local pre-built binary and skip Docker build"
    echo "  --skip-image-build    Only build binary, skip image build (for orchestrators)"
    echo "  --help, -h            Show this help message"
    echo ""
    echo "Examples:"
    echo "  $0                              # Smart: skip build if cached binary exists"
    echo "  $0 --rebuild                    # Rebuild from source after editing oxirs-src"
    echo "  $0 --use-local ./target/release/oxirs   # Use manually compiled binary"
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

# ── 构建运行时镜像（Dockerfile.prebuilt 只 COPY 二进制）────────────────
# 二进制落盘后必须重建镜像，否则 ontomind/oxirs:latest 仍装旧二进制，
# 导出时源码新鲜度守卫会判 stale。这里统一自动执行，避免每次手工补一步。
build_image() {
    if $SKIP_IMAGE_BUILD; then
        echo ""
        echo "==> (跳过镜像构建) 二进制已就绪，镜像构建交由上层编排"
        return 0
    fi
    local NO_CACHE_FLAG=""
    if $DOCKER_NO_CACHE; then
        NO_CACHE_FLAG="--no-cache"
    fi
    echo ""
    echo "==> 构建运行时镜像 ontomind/oxirs:latest ..."
    docker compose -f docker/docker-compose.yml build $NO_CACHE_FLAG oxirs
    echo "==> 镜像构建完成: ontomind/oxirs:latest"
}

# ── Case 1: Use local pre-built binary ──
if [[ -n "$LOCAL_BINARY" ]]; then
    if [[ ! -f "$LOCAL_BINARY" ]]; then
        echo "Error: Local binary not found: $LOCAL_BINARY"
        exit 1
    fi
    echo "==> Copying local binary to lib/oxirs/..."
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

# ── Case 4: Full source build ──
echo "==> Building oxirs from source (this may take several minutes)..."
NO_CACHE_ARG=""
if $DOCKER_NO_CACHE; then
    NO_CACHE_ARG="--no-cache"
    echo "    --no-cache passed to docker build: forcing rebuild of compile layer (heavy, re-downloads)"
fi
# 记录旧二进制哈希：重建后内容未变则不 touch，避免时间戳新鲜度守卫把「重编出相同二进制」误判 stale
OLD_HASH=""
if [[ -f "$CACHED_BINARY" ]]; then
    OLD_HASH=$(sha256sum "$CACHED_BINARY" | awk '{print $1}')
fi
docker build $NO_CACHE_ARG \
    -f docker/oxirs/Dockerfile \
    -t "$BUILD_IMAGE" \
    ontomind-agent/lib/oxirs-src
echo "==> Build succeeded"

CID=$(docker create "$BUILD_IMAGE")
trap 'docker rm "$CID" > /dev/null 2>&1' EXIT

echo "==> Extracting binary to lib/oxirs/..."
mkdir -p "$LIB_DIR"
docker cp "$CID:/app/oxirs" "$CACHED_BINARY"
chmod +x "$CACHED_BINARY"
# docker cp 保留容器内 mtime；仅在二进制内容真正变化时刷成当前时间——
# 内容没变就不 touch，否则时间戳新鲜度守卫会把「重编出相同二进制」误判为 stale。
NEW_HASH=$(sha256sum "$CACHED_BINARY" | awk '{print $1}')
if [[ "$OLD_HASH" != "$NEW_HASH" ]]; then
    touch "$CACHED_BINARY"
fi

echo "==> Binary cached:"
ls -lh "$LIB_DIR/"
build_image
