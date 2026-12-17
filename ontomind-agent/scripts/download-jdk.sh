#!/usr/bin/env bash
# =============================================================
# Download Java 21 JDK tarball to lib/ directory
# Once placed in lib/, Docker build will use it directly
# (skipping the ~190MB Adoptium API download)
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
LIB_DIR="$(cd "$SCRIPT_DIR/../lib" && pwd)"

JDK_VERSION="${JDK_VERSION:-21}"
TARGET_ARCH="${JDK_ARCH:-x64}"  # x64 or aarch64
JAVA_HOME="${JAVA_HOME:-}"

if [ "$TARGET_ARCH" = "arm64" ]; then
    TARGET_ARCH="aarch64"
fi

JAR_FILE="$LIB_DIR/jdk-${JDK_VERSION}-linux-${TARGET_ARCH}.tar.gz"
DOWNLOAD_URL="https://api.adoptium.net/v3/binary/latest/${JDK_VERSION}/ga/linux/${TARGET_ARCH}/jdk/hotspot/normal/eclipse"

echo "==> Target arch: $TARGET_ARCH"
echo "==> Cache path: $JAR_FILE"

if [ -f "$JAR_FILE" ]; then
    SIZE=$(stat -c%s "$JAR_FILE" 2>/dev/null || stat -f%z "$JAR_FILE" 2>/dev/null || echo 0)
    if [ "$SIZE" -gt 100000000 ] && tar tzf "$JAR_FILE" > /dev/null 2>&1; then
        echo "==> Existing tarball is valid ($(du -sh "$JAR_FILE" | cut -f1)), skipping"
        exit 0
    fi
    echo "==> Existing tarball is corrupt, re-downloading..."
    rm -f "$JAR_FILE"
fi

echo "==> Downloading JDK $JDK_VERSION for linux/$TARGET_ARCH from Adoptium..."
curl -L --retry 3 --retry-delay 10 -o "$JAR_FILE" "$DOWNLOAD_URL"

SIZE=$(stat -c%s "$JAR_FILE" 2>/dev/null || stat -f%z "$JAR_FILE" 2>/dev/null)
echo "==> Downloaded $(du -sh "$JAR_FILE" | cut -f1) ($SIZE bytes)"

# Verify
if tar tzf "$JAR_FILE" > /dev/null 2>&1; then
    echo "==> Tarball integrity verified"
else
    echo "ERROR: Tarball integrity check failed!" >&2
    rm -f "$JAR_FILE"
    exit 1
fi

echo "==> Done. Docker build will now use local JDK tarball."
