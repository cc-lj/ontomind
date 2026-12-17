#!/usr/bin/env bash
# =============================================================
# OntoMind 服务镜像构建脚本
# 仅重建变更的 OxiRS + Server 镜像（无需全量重 build）
#
# 使用方法:
#   chmod +x docker/rebuild.sh
#   ./docker/rebuild.sh              # 默认：增量构建（使用缓存）
#   ./docker/rebuild.sh --force      # 强制从源码重编译 OxiRS（保留 docker 层缓存，增量）
#   ./docker/rebuild.sh --dry-run    # 仅显示构建步骤，不执行
#
# 构建顺序:
#   1. OxiRS Rust 二进制 (docker/oxirs/build.sh)
#   2. OxiRS 镜像 (Dockerfile.prebuilt)
#   3. Maven 依赖镜像 (Dockerfile.deps，pom.xml 未变则秒过)
#   4. Server 镜像 (Dockerfile)
#
# 构建完成后，OxiRS 二进制缓存到 ontomind-agent/lib/oxirs/
# 下次构建跳过 Rust 编译，直接 COPY 二进制到镜像
# =============================================================
set -euo pipefail

FORCE=false
DRY_RUN=false

usage() {
    echo "Usage: $0 [OPTIONS]"
    echo ""
    echo "Options:"
    echo "  --force, -f    强制从源码重编译 OxiRS（忽略缓存）"
    echo "  --dry-run, -n  仅显示构建步骤，不执行"
    echo "  --help, -h     帮助信息"
    exit 0
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --force|-f)   FORCE=true; shift ;;
        --dry-run|-n) DRY_RUN=true; shift ;;
        --help|-h)    usage ;;
        *) echo "Unknown: $1"; usage ;;
    esac
done

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$REPO_ROOT"

START_TIME=$(date +%s)

echo "============================================================"
echo " OntoMind 服务镜像构建"
echo " 时间: $(date '+%Y-%m-%d %H:%M:%S')"
echo " 强制重编译: $FORCE"
echo "============================================================"
echo ""

# ---- Step 0: 构建前回收磁盘（仅清理悬空镜像，不动 BuildKit 构建缓存）----
# 构建缓存（含层缓存与 cache mount）是增量构建快的关键，绝不每次构建前清理，否则层缓存被清空。
# 缓存膨胀需手动清理时用 docker/cleanup.sh。
if $DRY_RUN; then
  echo "  [DRY-RUN] docker image prune -f --filter \"until=24h\""
else
  docker image prune -f --filter "until=24h" 2>/dev/null | tail -1 | sed 's/^/    /' || true
fi
echo ""

# ===================================================================
# Step 1: OxiRS Rust 二进制
# ===================================================================
echo "━━━ Step 1/4: OxiRS Rust 二进制 ━━━"
OXIRS_BUILD_ARGS="--skip-image-build"  # 镜像构建由 Step 2 统一执行，避免 build.sh 内重复构建
if $FORCE; then
    OXIRS_BUILD_ARGS="$OXIRS_BUILD_ARGS --rebuild"
fi

if $DRY_RUN; then
    echo "  [DRY-RUN] docker/oxirs/build.sh $OXIRS_BUILD_ARGS"
else
    bash docker/oxirs/build.sh $OXIRS_BUILD_ARGS
fi
echo ""

# ===================================================================
# Step 2: OxiRS Docker 镜像
# ===================================================================
echo "━━━ Step 2/4: OxiRS 镜像 (ontomind/oxirs:latest) ━━━"
if $DRY_RUN; then
    echo "  [DRY-RUN] docker build -t ontomind/oxirs:latest -f docker/oxirs/Dockerfile.prebuilt ."
else
    docker build -t ontomind/oxirs:latest -f docker/oxirs/Dockerfile.prebuilt .
fi
echo ""

# ===================================================================
# Step 3: Maven 依赖镜像 (缓存层)
# ===================================================================
echo "━━━ Step 3/4: Maven 依赖镜像 (ontomind/maven-deps:latest) ━━━"
if $DRY_RUN; then
    echo "  [DRY-RUN] docker build -t ontomind/maven-deps:latest -f ontomind-server/Dockerfile.deps ontomind-server"
else
    docker build -t ontomind/maven-deps:latest -f ontomind-server/Dockerfile.deps ontomind-server
fi
echo ""

# ===================================================================
# Step 4: Server Java 镜像
# ===================================================================
echo "━━━ Step 4/4: Server 镜像 (ontomind/server:latest) ━━━"
# 暂存 RMLMapper JAR（若已有本地构建产物，避免 server 构建时从 GitHub 重新下载 191MB）
if [ -f ontomind-agent/lib/build-cache/rmlmapper.jar ]; then
    mkdir -p ontomind-server/rmlmapper
    cp ontomind-agent/lib/build-cache/rmlmapper.jar ontomind-server/rmlmapper/rmlmapper.jar
    echo "  [RMLMapper] 已暂存本地 jar 到 ontomind-server/rmlmapper/"
else
    echo "  [RMLMapper] 未找到本地 jar，server 构建时将尝试从 GitHub 下载"
fi
if $DRY_RUN; then
    echo "  [DRY-RUN] docker build -t ontomind/server:latest --build-context rmlmapper=ontomind-server/rmlmapper --build-context rdfizer-wheels=ontomind-server/rdfizer-wheels -f ontomind-server/Dockerfile ontomind-server"
else
    docker build -t ontomind/server:latest \
        --build-context rmlmapper=ontomind-server/rmlmapper \
        --build-context rdfizer-wheels=ontomind-server/rdfizer-wheels \
        -f ontomind-server/Dockerfile ontomind-server
fi
echo ""

# ===================================================================
# 完成
# ===================================================================
ELAPSED=$(( $(date +%s) - START_TIME ))
echo "============================================================"
echo " 构建完成! 耗时: ${ELAPSED}s"
echo "============================================================"
echo ""
echo "镜像列表:"
docker images ontomind/oxirs:latest ontomind/maven-deps:latest ontomind/server:latest \
    --format "  {{.Repository}}:{{.Tag}}  {{.Size}}  {{.CreatedAt}}"
echo ""
echo "下一步:"
echo "  cd docker"
echo "  docker compose up -d --force-recreate ontomind-oxirs ontomind-server"
echo ""
echo "如果只改配置不改代码，以后只需:"
echo "  docker compose up -d"
echo "不需要重新 build。"
