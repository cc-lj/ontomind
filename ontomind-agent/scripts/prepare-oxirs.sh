#!/usr/bin/env bash
# =============================================================
# Clone oxirs source, build the binary, and cache it to lib/oxirs/
# Once populated, docker-compose will use Dockerfile.prebuilt
# (skipping the ~15min cargo build from source)
#
# The source is cloned to a temp directory and cleaned up after
# build — only the compiled binary persists in lib/oxirs/.
#
# Usage:
#   ./scripts/prepare-oxirs.sh
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
LIB_DIR="$(cd "$SCRIPT_DIR/../lib" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
BIN_DIR="$LIB_DIR/oxirs"
GITEE_REPO="${OXIRS_GITEE_REPO:-https://gitee.com/wuyuancunmin/oxirs.git}"

if ! command -v docker &> /dev/null; then
    echo "ERROR: Docker is required to build oxirs binary" >&2
    exit 1
fi

# ---- Step 1: Clone source to temp directory ----
WORK_DIR=$(mktemp -d)
trap "rm -rf '$WORK_DIR'" EXIT

echo "==> Cloning oxirs from Gitee..."
git clone --depth 1 "$GITEE_REPO" "$WORK_DIR/oxirs-src"
rm -rf "$WORK_DIR/oxirs-src/.git" "$WORK_DIR/oxirs-src/target" 2>/dev/null || true
echo "==> Source size: $(du -sh "$WORK_DIR/oxirs-src" | cut -f1)"

# ---- Step 2: Build binary via Docker in temp context ----
echo "==> Building oxirs binary from source (this will take a few minutes)..."
# docker/oxirs/Dockerfile 已改用 `COPY . /build/oxirs/`，故直接以源码目录为 context 构建
cp "$PROJECT_DIR/docker/oxirs/Dockerfile" "$WORK_DIR/oxirs-src/Dockerfile"

docker build -t ontomind/oxirs:tmp-build "$WORK_DIR/oxirs-src"

# ---- Step 3: Extract binary ----
echo "==> Extracting oxirs binary from image..."
CID=$(docker create ontomind/oxirs:tmp-build)
trap "docker rm '$CID' > /dev/null 2>&1; rm -rf '$WORK_DIR'" EXIT

rm -rf "$BIN_DIR"
mkdir -p "$BIN_DIR"
docker cp "$CID:/app/." "$BIN_DIR/"
docker rm "$CID"
rm -rf "$WORK_DIR"
trap - EXIT

docker rmi ontomind/oxirs:tmp-build > /dev/null 2>&1 || true

echo "==> Pre-built binary: $(du -sh "$BIN_DIR" | cut -f1)"
ls -lh "$BIN_DIR/"
echo "==> Done. Docker build will use pre-built binary from lib/oxirs/"
