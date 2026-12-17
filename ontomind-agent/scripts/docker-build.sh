#!/usr/bin/env bash
# =============================================================
# Build ontomind-agent image and cache build artifacts locally
#
# Usage:
#   ./scripts/docker-build.sh              # build + cache
#   ./scripts/docker-build.sh --no-cache   # force rebuild
#
# After first build, artifacts are saved to lib/:
#   - jdk-21-linux-*.tar.gz  (Java 21 JDK tarball)
#   - rmlmapper.jar          (RMLMapper pre-built JAR)
#   - hermes_agent-*.whl     (Hermes Agent pre-built wheel)
# Subsequent builds use local copies and skip download/compile.
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
LIB_DIR="$PROJECT_DIR/lib"
IMAGE_NAME="ontomind/agent:latest"

cd "$PROJECT_DIR"

# =============================================================
# Prepare lib/build-cache/ staging directory for Docker COPY.
# JDK tarball is required; RMLMapper JAR is optional (will be
# built from Gitee source inside Docker if missing).
# =============================================================
echo "==> Preparing build cache..."
mkdir -p "$LIB_DIR/build-cache"
cp "$LIB_DIR"/jdk-*.tar.gz "$LIB_DIR/build-cache/" 2>/dev/null || true
cp "$LIB_DIR/rmlmapper.jar" "$LIB_DIR/build-cache/" 2>/dev/null || true
# Count files in build-cache (excluding .gitkeep)
CACHE_COUNT=$(find "$LIB_DIR/build-cache" -type f ! -name '.gitkeep' | wc -l)
echo "==> Build cache prepared ($CACHE_COUNT files)"

echo "==> Building ontomind-agent image..."
docker build \
    -f "$PROJECT_DIR/Dockerfile" \
    -t "$IMAGE_NAME" \
    "$@" \
    "$PROJECT_DIR/.."

echo "==> Build succeeded"
CID=$(docker create "$IMAGE_NAME")
trap "docker rm '$CID' > /dev/null 2>&1" EXIT

# Cache Java 21 JDK tarball
JDK_ARCH=$(docker run --rm --entrypoint sh "$IMAGE_NAME" -c 'if [ "$(dpkg --print-architecture)" = "arm64" ]; then echo aarch64; else echo x64; fi' 2>/dev/null || echo "x64")
JDK_FILE="$LIB_DIR/jdk-21-linux-${JDK_ARCH}.tar.gz"
if [ -f "$JDK_FILE" ]; then
    echo "==> JDK tarball already cached, skipping extraction"
else
    echo "==> Creating JDK tarball from image..."
    docker run --rm --entrypoint tar "$IMAGE_NAME" czf - -C /opt/java . > "$JDK_FILE"
    echo "==> JDK tarball saved ($(du -sh "$JDK_FILE" | cut -f1))"
fi

# Cache RMLMapper JAR
JAR_FILE="$LIB_DIR/rmlmapper.jar"
if [ -f "$JAR_FILE" ]; then
    echo "==> RMLMapper JAR already cached, skipping extraction"
else
    echo "==> Extracting RMLMapper JAR to lib/rmlmapper.jar..."
    docker cp "$CID:/opt/rmlmapper/rmlmapper.jar" "$JAR_FILE"
    echo "==> RMLMapper JAR saved ($(du -sh "$JAR_FILE" | cut -f1))"
fi

# Cache Hermes wheel
HERMES_WHEEL=$(ls "$LIB_DIR"/hermes_agent-*.whl 2>/dev/null | head -1)
if [ -n "$HERMES_WHEEL" ] && [ -f "$HERMES_WHEEL" ]; then
    echo "==> Hermes wheel already cached, skipping extraction"
else
    echo "==> Building hermes wheel from image..."
    CID2=$(docker create "$IMAGE_NAME")
    docker cp "$CID2:/home/ontomind/.hermes/hermes-agent/src/." "$LIB_DIR/hermes-src/"
    docker rm "$CID2" > /dev/null 2>&1
    cd "$LIB_DIR/hermes-src"
    pip3 install --no-cache-dir wheel build -q 2>/dev/null || true
    python3 -m build --wheel --no-isolation -q 2>/dev/null || pip3 wheel --no-cache-dir -w "$LIB_DIR" . 2>/dev/null
    cd "$PROJECT_DIR"
    rm -rf "$LIB_DIR/hermes-src"
    HERMES_WHEEL=$(ls "$LIB_DIR"/hermes_agent-*.whl 2>/dev/null | head -1)
    if [ -n "$HERMES_WHEEL" ]; then
        echo "==> Hermes wheel saved ($(du -sh "$HERMES_WHEEL" | cut -f1))"
    else
        echo "==> WARNING: Failed to build hermes wheel"
    fi
fi
