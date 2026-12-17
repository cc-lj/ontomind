#!/bin/bash
# =============================================================
# 预拉取 ARM64 (aarch64) 公共镜像并持久化到独立 tag
# 与 amd64 版本共享同一构建机时，两架构互不覆盖
#
# 持久化 tag: ontomind-public/<name>:<version>-arm64
#
# 用法: bash docker/arm64/pull-public-images.sh
#       bash docker/arm64/pull-public-images.sh --no-cache  # 强制重新拉取
# =============================================================
set -euo pipefail

FORCE=false
while [[ $# -gt 0 ]]; do
    case "$1" in
        --no-cache|-f) FORCE=true; shift ;;
        --help|-h)
            echo "Usage: $0 [--no-cache]"
            echo "  预拉取 arm64 公共镜像，持久化到 ontomind-public/<name>:<version>-arm64"
            exit 0
            ;;
        *) shift ;;
    esac
done

PLATFORM="linux/arm64"
SUFFIX="arm64"
PREFIX="ontomind-public"
# 国内镜像源按序回退（可用 MIRRORS 环境变量覆盖，与 x86 版同款）。
# docker.m.daocloud.io 国内 CDN：实测 arm64 也走且快（大层能持续下载），首选；
# docker.1ms.run 走海外 Cloudflare：间歇 connection reset，且非 library 冷缓存大层会卡死在 ~13MB；
# docker.1panel.live 专供 minio/polaris 等非 library 命名空间，但同样冷缓存慢，仅兜底。
MIRRORS=(${MIRRORS:-docker.m.daocloud.io docker.1ms.run docker.1panel.live})

PUBLIC_IMAGES=(
    "postgres:16-alpine"
    "redis:7.4-alpine"
    "minio/minio:RELEASE.2025-09-07T16-13-09Z"
    "apache/polaris:1.5.0"
    "apache/polaris-admin-tool:1.5.0"
)

echo "============================================================"
echo " 预拉取 ARM64 公共镜像"
echo " 平台: ${PLATFORM}"
echo " 持久化: ${PREFIX}/<name>:<ver>-${SUFFIX}"
echo "============================================================"
echo ""

PULLED=0
SKIPPED=0

# 架构归一：docker inspect 的 Architecture 可能返回 aarch64 而非 arm64
arch_ok() {  # $1=实际 $2=期望 -> 0 表示匹配
    [ "$1" = "$2" ] || { [ "$2" = "arm64" ] && [ "$1" = "aarch64" ]; }
}
arch_of() { docker inspect -f '{{.Architecture}}' "$1" 2>/dev/null || echo ""; }

# 经 buildx 按平台拉取 arm64 并 --load 到目标 tag。
# `docker pull --platform` 在 containerd 快照存储（docker 29.x）下会忽略 --platform、
# 复用已缓存的 amd64 并报 "Image is up to date"（打印 index digest），导致 -arm64
# tag 交叉污染为 amd64；只有 buildx 的 BuildKit 能正确解析 --platform。
# no-op FROM（无 RUN、无需 QEMU）拉基础镜像再 --load 到目标 tag。
pull_arm64() {
    local ref="$1" target="$2"
    local ctx; ctx=$(mktemp -d)
    local ok=false
    for m in "${MIRRORS[@]}"; do
        printf 'FROM %s/%s\n' "$m" "$ref" > "$ctx/Dockerfile"
        if docker buildx build --platform "$PLATFORM" --load -t "$target" -f "$ctx/Dockerfile" "$ctx"; then
            ok=true
            break
        fi
        echo "  ⚠ 镜像源 $m 失败，尝试下一个源..."
    done
    rm -rf "$ctx"
    $ok
}

for img in "${PUBLIC_IMAGES[@]}"; do
    base="${img##*/}"                       # postgres:16-alpine
    target="${PREFIX}/${base}-${SUFFIX}"     # ontomind-public/postgres:16-alpine-arm64

    # 已存在且架构正确 → 跳过（除非 --no-cache）；被污染为 amd64 的 -arm64 tag 不视为命中
    cur=$(arch_of "$target")
    if arch_ok "$cur" "arm64" && ! $FORCE; then
        echo "  ✓ 已存在: $target (${cur})"
        SKIPPED=$((SKIPPED + 1))
        continue
    fi

    echo "  拉取 $img (${PLATFORM}) 经镜像源 ${MIRRORS[0]}（回退 ${MIRRORS[*]:1}）..."
    # 清掉被污染/不存在的 -arm64 tag，避免 buildx --load 复用旧 amd64
    docker rmi "$target" >/dev/null 2>&1 || true
    if ! pull_arm64 "$img" "$target"; then
        echo "  ✗ 拉取失败: $img (${PLATFORM})"
        exit 1
    fi

    # 校验架构（ARM64 在清单中可能显示为 arm64 或 aarch64）
    ARCH=$(arch_of "$target")
    if ! arch_ok "$ARCH" "arm64"; then
        echo "  ✗ 错误: $target 架构为 ${ARCH:-未知}，期望 arm64/aarch64"
        docker rmi "$target" 2>/dev/null || true
        exit 1
    fi
    echo "  ✓ $target (${ARCH})"
    PULLED=$((PULLED + 1))
done

# buildx --load 直达独立 tag，不再污染 plain tag；下面仍作为兜底，
# 若 plain tag 被其他途径覆盖成 arm64，切回 amd64 缓存版本，避免影响 x86 构建。
RESTORED=0
HOST_ARCH="amd64"
echo ""
echo "恢复 amd64 公共镜像 tag（避免影响 x86 构建）..."
for img in "${PUBLIC_IMAGES[@]}"; do
    base="${img##*/}"
    cached_amd64="${PREFIX}/${base}-${HOST_ARCH}"
    if docker image inspect "$cached_amd64" >/dev/null 2>&1; then
        docker tag "$cached_amd64" "$img"
        echo "  ✓ $img -> $cached_amd64"
        RESTORED=$((RESTORED + 1))
    fi
done
if [ $RESTORED -eq ${#PUBLIC_IMAGES[@]} ]; then
    echo "  ✓ 全部 amd64 公共镜像已恢复"
elif [ $RESTORED -gt 0 ]; then
    echo "  ⚠ 部分 amd64 缓存不存在（${RESTORED}/${#PUBLIC_IMAGES[@]}）"
fi

echo ""
echo "============================================================"
echo " 完成: 拉取 ${PULLED}，跳过 ${SKIPPED}"
echo "============================================================"
echo ""
echo "已持久化镜像:"
docker images --format "  {{.Repository}}:{{.Tag}}  {{.Size}}" "${PREFIX}/*" 2>/dev/null || echo "  (无)"

echo ""
echo "后续导出 ARM64 部署包将自动使用这些预拉取镜像，无需联网。"
echo "更新版本: bash $0 --no-cache"
