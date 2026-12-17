#!/usr/bin/env bash
# =============================================================
# 准备 OxiRS ARM64 编译环境
# 从项目目录拷贝源码到 WSL 本地 ext4 文件系统，排除 target/
# 然后在 ext4 上交叉编译，最后缓存二进制到项目目录
#
# 用法:
#   bash docker/arm64/prepare-oxirs.sh
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
SRC_DIR="$REPO_ROOT/ontomind-agent/lib/oxirs-src"
CACHE_DIR="$REPO_ROOT/ontomind-agent/lib/oxirs-arm64"
WSL_BUILD_DIR="$HOME/oxirs-src"

echo "=== OxiRS ARM64 本地编译 ==="
echo "源码: $SRC_DIR"
echo "构建目录: $WSL_BUILD_DIR"

# 1. 拷贝源码到 WSL 本地 ext4（排除 target/）
echo "[1/4] 拷贝源码到 WSL 本地文件系统（排除 target/）..."
if [ -d "$WSL_BUILD_DIR" ]; then
    echo "  已有构建目录，仅同步变更文件..."
    rsync -a --delete --exclude='target/' --exclude='.git/' "$SRC_DIR/" "$WSL_BUILD_DIR/" 2>/dev/null || {
        echo "  rsync 不可用，使用 find 过滤拷贝..."
        cd "$SRC_DIR" && find . -maxdepth 1 -not -name 'target' -not -name '.git' -print0 | xargs -0 -I{} cp -a {} "$WSL_BUILD_DIR/{}"
    }
else
    echo "  首次拷贝（排除 target/ .git/）..."
    mkdir -p "$WSL_BUILD_DIR"
    (cd "$SRC_DIR" && find . -maxdepth 1 -not -name 'target' -not -name '.git' -print0 | xargs -0 -I{} cp -a {} "$WSL_BUILD_DIR/{}")
fi
echo "  完成"

# 2. 确保交叉工具链
echo "[2/4] 检查交叉工具链..."
rustup target add aarch64-unknown-linux-gnu 2>/dev/null || true
if ! command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
    echo "  安装 gcc-aarch64-linux-gnu..."
    sudo apt install -y gcc-aarch64-linux-gnu
fi
if ! command -v protoc >/dev/null 2>&1; then
    echo "  安装 protobuf-compiler..."
    sudo apt install -y protobuf-compiler
fi
echo "  完成"

# 3. 编译
echo "[3/4] 交叉编译 OxiRS (aarch64-unknown-linux-gnu)..."
cd "$WSL_BUILD_DIR"
CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_LINKER=aarch64-linux-gnu-gcc \
    cargo build --release --package oxirs --target aarch64-unknown-linux-gnu

# 4. 缓存二进制
echo "[4/4] 缓存 ARM64 二进制..."
mkdir -p "$CACHE_DIR"
cp target/aarch64-unknown-linux-gnu/release/oxirs "$CACHE_DIR/"
echo "  二进制已缓存: $CACHE_DIR/oxirs"
ls -lh "$CACHE_DIR/oxirs"

echo ""
echo "=== 完成 ==="
echo "后续构建将跳过 OxiRS 编译，直接使用缓存二进制"
echo "  全量构建: bash docker/arm64/build.sh"
