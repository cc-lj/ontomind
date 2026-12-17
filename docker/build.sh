#!/usr/bin/env bash
# =============================================================
# OntoMind 统一构建入口（替代手动执行 dev-build.sh / rebuild.sh）
#
# 作用：
#   1. 走 COMPOSE_BAKE=true（BuildKit Bake），让 cache mount 跨构建持久化，
#      修复「每次构建都重新下载依赖」的问题。
#   2. 构建服务前先重建基础镜像（python-base / maven-deps），未变更时秒过，
#      避免基础镜像与 pom.xml / 系统依赖失同步导致全量下载。
#
# 用法（在 docker/ 目录执行）:
#   ./build.sh              # 增量构建（复用缓存）
#   ./build.sh --up         # 构建完成后 docker compose up -d
#   ./build.sh --base       # 无缓存重建基础镜像（python-base / maven-deps）
#   ./build.sh --no-cache   # 无缓存重建所有镜像（慎用，会全量重下依赖）
#   ./build.sh --dry-run    # 仅打印步骤，不执行
# =============================================================
set -euo pipefail

DOCKER_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$DOCKER_DIR/.." && pwd)"
ORIGINAL_DOCKER_DIR="$DOCKER_DIR"   # 供 --up 在原始目录启动（保证运行时 bind mount 指向 /mnt/d 数据）

# ===================================================================
# Hermes wheel 保鲜：改 hermes-ontomind.patch（tools/mcp_tool.py 定制）后须重建 wheel，
# 否则代理网关身份头 X-Ontomind-Session-Token 不生效，admin 也会报「无权访问该外部 MCP 服务」。
# Dockerfile.agent / Dockerfile.dots 都 COPY ontomind-agent/lib/hermes_agent-*.whl，
# 由 prepare-hermes.sh 从 Gitee clone + 打包装备。按 mtime 判断是否重建（patch/脚本
# 比 wheel 新，或 wheel 缺失），避免每次构建都 clone + 打 wheel（网络 + 数十秒）。
# 放在 rsync 之前：新 wheel 落回 /mnt/d 工作区持久化（下次构建不重复重建），
# 再由下方 rsync 带入原生构建目录。
# ===================================================================
_hermes_dry_run=false
case " $* " in
  *" --dry-run "*|*" -n "*) _hermes_dry_run=true ;;
esac
HERMES_PREP="$PROJECT_ROOT/ontomind-agent/scripts/prepare-hermes.sh"
HERMES_PATCH="$PROJECT_ROOT/ontomind-agent/scripts/hermes-ontomind.patch"
HERMES_WHEEL="$(ls "$PROJECT_ROOT"/ontomind-agent/lib/hermes_agent-*.whl 2>/dev/null | head -1 || true)"
_hermes_reason=""
if [ ! -f "$HERMES_PREP" ]; then
  :  # 无 prepare-hermes.sh（精简构建上下文）跳过
elif [ -z "$HERMES_WHEEL" ]; then
  _hermes_reason="wheel 缺失"
elif [ -f "$HERMES_PATCH" ] && [ "$HERMES_PATCH" -nt "$HERMES_WHEEL" ]; then
  _hermes_reason="hermes-ontomind.patch 已更新"
elif [ "$HERMES_PREP" -nt "$HERMES_WHEEL" ]; then
  _hermes_reason="prepare-hermes.sh 已更新"
fi

if [ -n "$_hermes_reason" ]; then
  echo ""
  echo "━━━ [pre] 重建 Hermes wheel（$_hermes_reason）━━━"
  if [ "$_hermes_dry_run" = true ]; then
    echo "  [DRY-RUN] (cd \"$PROJECT_ROOT/ontomind-agent\" && ./scripts/prepare-hermes.sh)"
  elif ! (cd "$PROJECT_ROOT/ontomind-agent" && ./scripts/prepare-hermes.sh); then
    echo "  ⚠ Hermes wheel 重建失败，回退使用已提交的旧 wheel（身份头修复可能未生效，请检查网络/依赖后重试）"
  fi
fi

# ===================================================================
# WSL2 /mnt/ 加速：将项目 rsync 到原生 Linux 文件系统
# /mnt/d 通过 9P 协议访问 Windows NTFS，构建上下文扫描慢；且 cache mount 在 9P 上下文下
# 持久化不稳定。rsync 到原生 ext4 后：上下文扫描极快、bake 的 cache mount 能稳定跨构建持久化。
# x86 构建已固定走 WSL，故只要项目在 /mnt/* 下就 rsync（与 arm64 构建一致，互用独立目录）。
# ===================================================================
if [[ "$PROJECT_ROOT" == /mnt/* ]] && [[ "${SKIP_RSYNC:-0}" != "1" ]]; then
    NATIVE_ROOT="$HOME/ontomind-platform-jena-x86"
    echo ""
    echo "  ⚡ 检测到项目位于 Windows 驱动器 ($PROJECT_ROOT)"
    echo "  ⚡ rsync 到 WSL2 原生文件系统 ($NATIVE_ROOT) 以加速 Docker 构建..."
    mkdir -p "$NATIVE_ROOT"
    rsync -a --delete \
        --exclude '.git' \
        --exclude '**/target/' \
        --exclude '**/node_modules/' \
        --exclude '**/dist/' \
        --exclude '**/build/' \
        --exclude '**/__pycache__/' \
        --exclude '**/*.pyc' \
        --exclude '**/*.class' \
        --exclude 'ontomind-deploy/' \
        --exclude 'ontomind-deploy-arm64/' \
        --exclude '/storage/' \
        --exclude 'logs/' \
        --exclude 'uploads/' \
        --exclude 'docker/data/' \
        --exclude 'docker/data-dev/' \
        "$PROJECT_ROOT/" \
        "$NATIVE_ROOT/"
    echo "  ✓ rsync 完成"
    PROJECT_ROOT="$NATIVE_ROOT"
    DOCKER_DIR="$NATIVE_ROOT/docker"
    echo "  → 构建目录: $DOCKER_DIR"
    echo ""
fi

cd "$DOCKER_DIR"

# 关键开关：Compose 默认构建路径 cache mount 不跨命令持久化，bake 路径才稳定。
# x86 现固定走 WSL 构建（Linux，无 Windows bake 盘符解析 bug），故始终启用 bake。
# 若误在 Windows(Git Bash) 运行，则退回经典路径（能构建，代价是 cache mount 不持久化）。
case "$(uname -s 2>/dev/null || echo Windows_NT)" in
  MINGW*|MSYS*|CYGWIN*|Windows_NT)
    export COMPOSE_BAKE=false ;;
  *)
    export COMPOSE_BAKE=true ;;
esac

FORCE_BASE=false
NO_CACHE=false
DO_UP=false
DRY_RUN=false
REGISTRY=""

usage() {
  cat <<'EOF'
用法: ./build.sh [选项]

  （无参数）        增量构建（复用缓存）
  --up              构建完成后 docker compose up -d
  --base            无缓存重建基础镜像（python-base / maven-deps）
  --no-cache        无缓存重建所有镜像（慎用，会全量重下依赖）
  --registry <url>  构建完成后把 ontomind/* 镜像重打 tag 并推送到私有仓库（k8s 分发）
  --dry-run, -n     仅打印步骤，不执行
  -h, --help        显示帮助
EOF
  exit 0
}

while [ $# -gt 0 ]; do
  case "$1" in
    --base)       FORCE_BASE=true ;;
    --no-cache)   NO_CACHE=true ;;
    --up)         DO_UP=true ;;
    --registry)   REGISTRY="${2:-}"; [ -n "$REGISTRY" ] || { echo "错误: --registry 需要 <url>"; usage; }; shift ;;
    --dry-run|-n) DRY_RUN=true ;;
    -h|--help)    usage ;;
    *) echo "未知参数: $1"; usage ;;
  esac
  shift
done

run() { echo "  \$ $*"; [ "$DRY_RUN" = true ] || "$@"; }

# 把 compose 定义的全部 ontomind/* 镜像重打 tag 并推送到私有仓库（k8s 分发）。
# 只推 ontomind/ 前缀的自建镜像；外部镜像（postgres/redis/minio/polaris 等）由
# pull-public-images.sh 另行搬运，不在 compose 里重复推。
# 注：当前只推本机架构；混合架构集群需 buildx 出 manifest list（后续单独做，见 docs §8）。
push_to_registry() {
  local reg="${1%/}"   # 去尾斜杠
  echo "    目标仓库: $reg"
  local images
  images=$(docker compose config --images 2>/dev/null | sort -u)
  for img in $images; do
    case "$img" in
      ontomind/*)
        run docker tag "$img" "$reg/$img"
        run docker push "$reg/$img"
        ;;
      *) echo "  ⏭ 跳过外部镜像: $img" ;;
    esac
  done
}

# 构建基础镜像。$4="always" 表示总是构建（不跳过），用于 maven-deps 这类需与 pom.xml
# 同步的镜像——Docker 层缓存按内容寻址，pom.xml 未变时 COPY/RUN 层全命中（秒过），
# 变了才重跑 go-offline+package 下增量，故 always 代价极低且不会漏重建。
build_base() {
  local img="$1" file="$2" ctx="$3" mode="${4:-}"
  # 镜像已存在且未强制重建 → 跳过，避免 BuildKit 去 registry 解析本地私有基础镜像（会 403）
  if [ "$mode" != always ] && docker image inspect "$img" >/dev/null 2>&1 && [ "$FORCE_BASE" != true ]; then
    echo "  ✓ 基础镜像已存在，跳过构建: $img"
    return 0
  fi
  if [ "$FORCE_BASE" = true ]; then
    run docker build --no-cache -t "$img" -f "$file" "$ctx"
  else
    run docker build -t "$img" -f "$file" "$ctx"
  fi
}

echo "============================================================"
echo " OntoMind 统一构建"
echo " COMPOSE_BAKE=$COMPOSE_BAKE | 强制无缓存: base=$FORCE_BASE all=$NO_CACHE"
echo "============================================================"
echo ""

# ---- 0/3: 构建前回收磁盘（仅清理悬空镜像，不动 BuildKit 构建缓存）----
# 构建缓存（含层缓存与 cache mount，如 maven/uv/npm 依赖）正是增量构建快的关键，绝不能每次构建前清理：
# `docker builder prune` 会清掉层缓存，导致「改一点代码也要全量重编 + 重新下载依赖」。
# 这里只清理悬空镜像（untagged），不影响 layer 缓存。缓存膨胀需手动清理时用 docker/cleanup.sh。
if [ "$DRY_RUN" != true ]; then
  echo "━━━ 0/3: 构建前回收悬空镜像 ━━━"
  docker image prune -f --filter "until=24h" 2>/dev/null | tail -1 | sed 's/^/    /' || true
  echo ""
fi

# ---- 前置校验：knowledge 构建所需的 build-cache（JRE/JDK tarball）----
BC_DIR="../ontomind-agent/lib/build-cache"
if [ -d "$BC_DIR" ] && ( ls "$BC_DIR"/jre-*.tar.gz >/dev/null 2>&1 || ls "$BC_DIR"/jdk-*.tar.gz >/dev/null 2>&1 ); then
  echo "[pre] build-cache 就绪（JRE/JDK 已缓存）"
else
  echo "[pre] ⚠ 未找到 build-cache 的 JRE/JDK tarball，knowledge 构建将联网下载 JDK 21"
  echo "[pre]   可先预缓存: bash ../ontomind-agent/scripts/download-jdk.sh"
fi

echo ""
echo "━━━ 1/3: 基础镜像（未变更时走缓存，秒过）━━━"
build_base ontomind/python-base:latest Dockerfile.python-base .

# maven-deps 的 /root/.m2 依赖闭包必须与 pom.xml 同步：pom.xml 变更（升级/新增依赖）后，
# 旧镜像缺新依赖，server 离线编译（mvn -o）会直接失败。故这里用 always 模式总是 docker build
# ——不依赖 mtime 猜 pom 是否变更，交给 Docker 内容寻址层缓存判断：pom 未变则秒过，
# pom 变了则自动重跑 go-offline+package 只下增量。这样在下方 compose 并行构建前，
# maven-deps 镜像已与当前 pom.xml 同步，ontomind-server 离线编译能命中全部依赖。
build_base ontomind/maven-deps:latest ../ontomind-server/Dockerfile.deps ../ontomind-server always

echo ""
echo "━━━ 2/3: 服务镜像（docker compose build）━━━"
if [ "$NO_CACHE" = true ]; then
  run docker compose build --pull=false --no-cache
else
  run docker compose build --pull=false
fi

echo ""
if [ -n "$REGISTRY" ]; then
  echo "━━━ 3/3: 推送镜像到私有仓库（k8s 分发）━━━"
  push_to_registry "$REGISTRY"
fi

echo ""
if [ "$DO_UP" = true ]; then
  echo "━━━ 启动服务（回到原始目录执行，保证运行时数据卷指向 /mnt/d）━━━"
  cd "$ORIGINAL_DOCKER_DIR"
  run docker compose up -d
else
  echo "━━━ 跳过启动（加 --up 或手动在原始目录 docker compose up -d）━━━"
fi

echo ""
echo "构建完成。"
