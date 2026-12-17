#!/usr/bin/env bash
# =============================================================
# Download/compile RMLMapper JAR to lib/ directory
# Once placed in lib/, Docker build will use it directly
# (no repeated download/compile during docker build)
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
LIB_DIR="$(cd "$SCRIPT_DIR/../lib" && pwd)"
JAR_FILE="$LIB_DIR/rmlmapper.jar"

RMLMAPPER_VERSION="${RMLMAPPER_VERSION:-8.1.0}"
RMLMAPPER_BUILD="${RMLMAPPER_BUILD:-r380}"
GITHUB_URL="https://github.com/RMLio/rmlmapper-java/releases/download/v${RMLMAPPER_VERSION}/rmlmapper-${RMLMAPPER_VERSION}-${RMLMAPPER_BUILD}-all.jar"
GITEE_REPO="${GITEE_REPO:-https://gitee.com/wuyuancunmin/rmlmapper-java.git}"

echo "==> Checking for existing RMLMapper JAR at $JAR_FILE"
if [ -f "$JAR_FILE" ]; then
    SIZE=$(stat -c%s "$JAR_FILE" 2>/dev/null || stat -f%z "$JAR_FILE" 2>/dev/null || echo 0)
    if [ "$SIZE" -gt 1000000 ] && unzip -t "$JAR_FILE" > /dev/null 2>&1; then
        echo "==> Existing JAR is valid ($SIZE bytes), skipping download"
        exit 0
    fi
    echo "==> Existing JAR is corrupt or too small, re-downloading..."
    rm -f "$JAR_FILE"
fi

echo "==> Building RMLMapper ${RMLMAPPER_VERSION}-${RMLMAPPER_BUILD} from Gitee..."
TMPDIR=$(mktemp -d)
if (cd "$TMPDIR" && \
    git clone --depth 1 "$GITEE_REPO" rmlmapper-src && \
    cd rmlmapper-src && \
    mvn package -DskipTests -q -Dmaven.test.skip=true && \
    JAR_SRC=$(find target -maxdepth 1 \( -name "rmlmapper-*-all.jar" -o -name "rmlmapper-*-jar-with-dependencies.jar" \) ! -name "*-sources.jar" | head -1) && \
    cp "$JAR_SRC" "$JAR_FILE"); then
    echo "==> Built from Gitee successfully"
    rm -rf "$TMPDIR"
else
    rm -rf "$TMPDIR"
    echo "==> Gitee build failed, trying GitHub download..."
    if curl -L --fail --retry 3 --retry-delay 10 -o "$JAR_FILE" "$GITHUB_URL"; then
        echo "==> Downloaded from GitHub successfully"
    else
        echo "ERROR: Both Gitee build and GitHub download failed!" >&2
        exit 1
    fi
fi

SIZE=$(stat -c%s "$JAR_FILE" 2>/dev/null || stat -f%z "$JAR_FILE" 2>/dev/null)
echo "==> RMLMapper JAR saved to $JAR_FILE ($SIZE bytes)"

# Verify integrity
if unzip -t "$JAR_FILE" > /dev/null 2>&1; then
    echo "==> JAR integrity verified"
else
    echo "ERROR: JAR integrity check failed!" >&2
    rm -f "$JAR_FILE"
    exit 1
fi

# Quick version check
if command -v java &> /dev/null; then
    java -jar "$JAR_FILE" --version 2>&1 || true
fi

echo "==> Done. Docker build will now use this local JAR."
