#!/usr/bin/env bash
# =============================================================
# OntoMind Docker 磁盘回收工具（紧急/定期手动清理）
# 防止 Docker vhdx 被中间层 + 悬空镜像撑满，导致构建报 "no space left on device"
#
# 用法（在任意目录执行）:
#   bash docker/cleanup.sh             # 清理悬空镜像 + 构建缓存
#   bash docker/cleanup.sh --all       # 额外清理未被容器引用的 OntoMind 自有镜像（ontomind/*）
#   bash docker/cleanup.sh --dry-run   # 仅查看当前占用，不清理
# =============================================================
set -euo pipefail

ALL=false
DRY=false
for a in "$@"; do
  case "$a" in
    --all)      ALL=true ;;
    --dry-run|-n) DRY=true ;;
    -h|--help)  echo "用法: bash docker/cleanup.sh [--all] [--dry-run]"; exit 0 ;;
    *)          echo "未知参数: $a"; exit 1 ;;
  esac
done

echo "==== Docker 磁盘占用（清理前）===="
docker system df

if [ "$DRY" = true ]; then
  echo ""
  echo "（--dry-run：仅查看，不执行清理）"
  exit 0
fi

echo ""
echo "==> 清理悬空镜像（<none>:<none>）..."
docker image prune -f 2>/dev/null | tail -1 || true

echo "==> 清理构建缓存（中间层）..."
docker builder prune -f 2>/dev/null | tail -1 || true

if [ "$ALL" = true ]; then
  echo "==> 清理未被容器引用的 OntoMind 自有镜像（ontomind/*）..."
  # 只清理 OntoMind 自己的镜像，绝不用 `docker image prune -a`：
  # 那会连用户环境里与 OntoMind 无关的镜像一并清掉，破坏用户原有环境。
  docker image ls --format '{{.Repository}}:{{.Tag}}' 'ontomind/*' 2>/dev/null \
    | xargs -r -n1 docker image rm 2>/dev/null || true
fi

echo ""
echo "==== Docker 磁盘占用（清理后）===="
docker system df
