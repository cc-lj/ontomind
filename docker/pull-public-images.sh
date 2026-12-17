#!/bin/bash
# =============================================================
# 预拉取 amd64 公共镜像并持久化到独立 tag
# 与 ARM64 版本共享同一构建机时，两架构互不覆盖
#
# 持久化 tag: ontomind-public/<name>:<version>-amd64
#
# 用法: bash docker/pull-public-images.sh
#       bash docker/pull-public-images.sh --no-cache  # 强制重新拉取
# =============================================================
set -euo pipefail

FORCE=false
while [[ $# -gt 0 ]]; do
    case "$1" in
        --no-cache|-f) FORCE=true; shift ;;
        --help|-h)
            echo "Usage: $0 [--no-cache]"
            echo "  预拉取 amd64 公共镜像，持久化到 ontomind-public/<name>:<version>-amd64"
            exit 0
            ;;
        *) shift ;;
    esac
done

PLATFORM="linux/amd64"
SUFFIX="amd64"
PREFIX="ontomind-public"
# 国内直连 docker.io 大层会卡死，经镜像源代理（可用 MIRRORS 环境变量覆盖）。
# docker.m.daocloud.io 国内 CDN，library/*（postgres/redis 等）稳定快；
# docker.1ms.run 走海外 Cloudflare，间歇 connection reset/timeout，且不代理 minio/polaris 等非 library 命名空间；
# docker.1panel.live 专供 minio/minio、apache/polaris 等非 library 命名空间，但拒绝 library/*。
MIRRORS=(${MIRRORS:-docker.m.daocloud.io docker.1ms.run docker.1panel.live})

PUBLIC_IMAGES=(
    "postgres:16-alpine"
    "redis:7.4-alpine"
    "minio/minio:RELEASE.2025-09-07T16-13-09Z"
    "apache/polaris:1.5.0"
    "apache/polaris-admin-tool:1.5.0"
    # k8s 专属：failover 控制器镜像（compose 单机包无此组件，仅 deploy-export-k8s.sh 使用）
    "bitnami/kubectl:1.28"
)

echo "============================================================"
echo " 预拉取 amd64 公共镜像"
echo " 平台: ${PLATFORM}"
echo " 持久化: ${PREFIX}/<name>:<ver>-${SUFFIX}"
echo "============================================================"
echo ""

PULLED=0
SKIPPED=0

for img in "${PUBLIC_IMAGES[@]}"; do
    base="${img##*/}"                       # postgres:16-alpine
    target="${PREFIX}/${base}-${SUFFIX}"     # ontomind-public/postgres:16-alpine-amd64

    # 检查是否已存在（除非 --no-cache）
    if docker image inspect "$target" >/dev/null 2>&1 && ! $FORCE; then
        ARCH=$(docker inspect -f '{{.Architecture}}' "$target" 2>/dev/null)
        echo "  ✓ 已存在: $target (${ARCH})"
        SKIPPED=$((SKIPPED + 1))
        continue
    fi

    echo "  拉取 $img (${PLATFORM})..."
    RESOLVED=""
    for m in "${MIRRORS[@]}"; do
        if docker pull --platform "${PLATFORM}" "${m}/${img}"; then
            RESOLVED="${m}/${img}"
            break
        fi
        echo "  ⚠ ${m} 无此镜像或拉取失败，尝试下一个源..."
    done
    if [ -z "$RESOLVED" ]; then
        echo "  ✗ 拉取失败: $img (${PLATFORM})，所有镜像源均失败"
        exit 1
    fi

    echo "  持久化: $img -> $target / plain tag"
    docker tag "$RESOLVED" "$target"
    docker tag "$RESOLVED" "$img"

    # 校验架构
    ARCH=$(docker inspect -f '{{.Architecture}}' "$target" 2>/dev/null)
    if [ "$ARCH" != "amd64" ]; then
        echo "  ✗ 错误: $target 架构为 ${ARCH}，期望 amd64"
        docker rmi "$target" 2>/dev/null || true
        exit 1
    fi
    echo "  ✓ $target (${ARCH})"
    PULLED=$((PULLED + 1))
done

echo ""
echo "============================================================"
echo " 完成: 拉取 ${PULLED}，跳过 ${SKIPPED}"
echo "============================================================"
echo ""
echo "已持久化镜像:"
docker images --format "  {{.Repository}}:{{.Tag}}  {{.Size}}" "${PREFIX}/*" 2>/dev/null || echo "  (无)"

echo ""
echo "后续导出 amd64 部署包将自动使用这些预拉取镜像，无需联网。"
echo "更新版本: bash $0 --no-cache"
