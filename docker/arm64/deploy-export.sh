#!/bin/bash
# =============================================================
# OntoMind ARM64 (aarch64) 镜像导出脚本
# 在 x86 构建环境上执行，导出 ARM64 镜像和配置到部署包
#
# 与 x86 版的关键区别：
#   - 导出自建 ARM64 镜像（-arm64 标签）+ 公共 ARM64 镜像
#   - 公共镜像需提前通过 PowerShell 拉取 ARM 版到本地
#
# 用法: bash docker/arm64/deploy-export.sh [输出目录]
# =============================================================

# 防 WSL 9P 陈旧读取：Windows 侧编辑、WSL 侧 /mnt/* 执行时，bash 可能持有一个旧文件描述符，
# 读到「写到一半」或缓存的旧版本。首次进入用全新 fd 重新打开并从头读一遍，绕开陈旧缓冲。
if [ "${_DEPLOY_EXPORT_REEXEC:-0}" != "1" ]; then
    export _DEPLOY_EXPORT_REEXEC=1
    exec bash "$0" "$@" || exit 1
fi

set -e

# 自检：对脚本本身做一次语法解析。若仍读到「写到一半」或缓存的旧版本文件，在这里立刻响亮失败，
# 而不是跑到后段（如压缩步骤）才报 "syntax error near unexpected token" 难定位的错。
if ! bash -n "$0"; then
    echo "错误: 脚本自身语法校验失败（疑似读到半截或缓存旧版本文件），请重新保存后再运行" >&2
    exit 1
fi

# ===== 大文件写入 /mnt/*（WSL 9P）保护 =====
# WSL 下直接一次顺序写 2~5G 大文件到 /mnt/* 会因内核脏页/内存分配失败报
# "Cannot allocate memory"（内存紧张时尤其明显，如同时跑交叉编译）。9P 目标改为
# 64MiB 分块 dd + 每块 sync + 失败重试；再失败则退回从 Windows 侧 PowerShell 拷贝
# （\\wsl.localhost\...，绕开 Linux 9P 写路径）。写后只校验文件大小（9P 上全量读回哈希太慢）。
is_9p_dir() {
    [ "$(stat -f -c %T "$1" 2>/dev/null || true)" = "v9fs" ]
}

copy_via_windows_ps() {
    local src="$1" dst="$2" win_src win_dst
    [ -n "${WSL_DISTRO_NAME:-}" ] || return 1
    command -v powershell.exe >/dev/null 2>&1 || return 1
    command -v wslpath >/dev/null 2>&1 || return 1
    win_src=$(wslpath -w "$src" 2>/dev/null) || return 1
    win_dst=$(wslpath -w "$dst" 2>/dev/null) || return 1
    win_src=${win_src//\'/\'\'}
    win_dst=${win_dst//\'/\'\'}
    powershell.exe -NoProfile -NonInteractive -Command \
        "Copy-Item -LiteralPath '${win_src}' -Destination '${win_dst}' -Force -ErrorAction Stop" </dev/null >/dev/null 2>&1
}

copy_large_to_output() {
    local src="$1" dst="$2"
    local total offset n chunk=$((64 * 1024 * 1024)) attempt avail_bytes
    total=$(stat -c%s "$src")
    if ! is_9p_dir "$(dirname "$dst")"; then
        cp "$src" "$dst"
        return $?
    fi
    avail_bytes=$(df -Pk "$(dirname "$dst")" 2>/dev/null | awk 'NR==2 {print $4 * 1024}')
    case "$avail_bytes" in ''|*[!0-9]*) avail_bytes="" ;; esac
    if [ -n "$avail_bytes" ] && [ "$avail_bytes" -lt "$total" ]; then
        echo "错误: 输出目录剩余空间不足（需要 ${total} 字节）" >&2
        return 1
    fi
    : > "$dst" || return 1
    offset=0
    while [ "$offset" -lt "$total" ]; do
        n=$(( total - offset ))
        if [ "$n" -gt "$chunk" ]; then n=$chunk; fi
        attempt=0
        until dd if="$src" of="$dst" bs=4194304 skip="$offset" seek="$offset" count="$n" \
                  iflag=skip_bytes,count_bytes oflag=seek_bytes conv=notrunc status=none; do
            attempt=$(( attempt + 1 ))
            if [ "$attempt" -ge 5 ]; then
                echo "错误: 写入 $(basename "$dst") 失败（偏移 ${offset}，已重试 ${attempt} 次）" >&2
                return 1
            fi
            sync
            sleep 2
        done
        offset=$(( offset + n ))
        sync
    done
    [ "$(stat -c%s "$dst" 2>/dev/null || echo 0)" -eq "$total" ]
}

copy_large_to_output_with_fallback() {
    local src="$1" dst="$2" total
    total=$(stat -c%s "$src")
    if copy_large_to_output "$src" "$dst"; then
        return 0
    fi
    if is_9p_dir "$(dirname "$dst")"; then
        echo "  分块拷贝失败，尝试通过 Windows 侧 PowerShell 拷贝..." >&2
        rm -f "$dst"
        if copy_via_windows_ps "$src" "$dst" \
           && [ "$(stat -c%s "$dst" 2>/dev/null || echo 0)" -eq "$total" ]; then
            echo "  ✓ 已通过 Windows 侧完成拷贝" >&2
            return 0
        fi
    fi
    return 1
}

move_large_to_dest() {
    local src="$1" dst="$2"
    if ! is_9p_dir "$(dirname "$dst")"; then
        mv -f "$src" "$dst"
    else
        copy_large_to_output_with_fallback "$src" "$dst" && rm -f "$src"
    fi
}

OUTPUT_DIR_ARG="${1:-}"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DOCKER_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
PROJECT_ROOT="$(cd "$DOCKER_DIR/.." && pwd)"

ARM_COMPOSE_FILE="${SCRIPT_DIR}/docker-compose.yml"

if [ ! -f "$ARM_COMPOSE_FILE" ]; then
    echo "错误: 找不到 docker/arm64/docker-compose.yml"
    exit 1
fi

# 默认输出到项目目录的 arm64 子目录
DEFAULT_OUTPUT="${PROJECT_ROOT}/ontomind-deploy-arm64"
OUTPUT_DIR="${OUTPUT_DIR_ARG:-${DEFAULT_OUTPUT}}"

TIMESTAMP=$(date +%Y%m%d_%H%M%S)
PACKAGE_NAME="ontomind-deploy-arm64-${TIMESTAMP}"
PACKAGE_DIR="${OUTPUT_DIR}/${PACKAGE_NAME}"

echo "=== OntoMind ARM64 部署包导出 ==="
echo "项目根目录: ${PROJECT_ROOT}"
echo "输出目录: ${OUTPUT_DIR}"

echo ""
echo "=============================================="
echo "  导出以下 ARM64 镜像（请确保已包含最新代码）："
echo "=============================================="
echo "  1. ontomind/server       - Java 后端"
echo "  2. ontomind/agent        - Python Agent"
echo "  3. ontomind/dots         - Dots 服务（主动值守/交互式本体建模）"
echo "  4. ontomind/web     - 前端"
echo "  5. ontomind/oxirs        - OxiRS 推理引擎"
echo "  6. ontomind/notebook     - JupyterLab Notebook"
echo "  7. ontomind/mcp          - 平台公共 MCP Server"
echo "  8. ontomind/ray          - Ray Job 管理服务"
echo "  9. ontomind/jupyterhub   - JupyterHub 多用户服务"
echo "=============================================="
echo ""

# 0. 导出前只清理悬空镜像（不动构建缓存——它是下次增量构建快的根基，且 docker save 本就不含缓存层）
echo "  清理悬空镜像..."
docker image prune -f --filter "until=1h" 2>/dev/null | tail -1 | sed 's/^/    /' || true
echo ""

# 1. 创建目录结构
echo "[1/5] 创建目录结构..."
mkdir -p "${PACKAGE_DIR}/docker/nginx"

# 2. 复制配置文件
echo "[2/5] 复制配置文件..."

# 使用 ARM compose 文件作为模板，移除构建期内容（部署环境无源码）：
#   1. build: 配置块
#   2. platform: 声明（镜像已为 ARM64 架构，且 platform 需 Docker API 1.41+，
#      部分旧版 ARM64 Docker daemon 仅支持 1.39，会报错 "specify container platform"）
#   3. python-base 构建前置服务（非运行时服务，仅用于本地构建排序），其镜像不导出，
#      留在部署 compose 里会导致 `docker compose up -d --pull never` 报
#      "No such image: ontomind/python-base:latest-arm64"
#   4. 各服务 depends_on 中对 python-base 的引用（连同上方的说明注释一并去除；
#      若某服务 depends_on 仅剩该引用，则整段 depends_on 一并删除）
awk '
  function flush_pending() { if (pending != "") { printf "%s", pending; pending = "" } }
  function flush_dep() {
      if (dep_kept) { print "    depends_on:"; printf "%s", dep_buf }
      dep_kept = 0; dep_buf = ""; in_dep = 0; skip_entry = 0
  }
  /^  #/ { pending = pending $0 "\n"; next }
  /^  (python-base|maven-deps):/ { pending = ""; skip_svc = 1; next }
  /^  [a-zA-Z0-9_-]+:/           { skip_svc = 0 }
  skip_svc                       { pending = ""; next }
  /^    build:/ { in_build = 1; next }
  in_build && /^    [a-z]/ { in_build = 0 }
  in_build       { next }
  /^    platform:/ { next }
  /^    depends_on:/ { in_dep = 1; dep_buf = ""; dep_kept = 0; skip_entry = 0; next }
  in_dep {
      if ($0 ~ /^      [a-zA-Z0-9_-]+:/) {
          if ($0 ~ /^      (python-base|maven-deps):/) skip_entry = 1
          else { skip_entry = 0; dep_kept = 1; dep_buf = dep_buf $0 "\n" }
          next
      }
      if ($0 ~ /^        [a-zA-Z0-9_-]+:/) {
          if (!skip_entry) dep_buf = dep_buf $0 "\n"
          next
      }
      flush_dep()
  }
  { flush_pending(); print }
  END { flush_pending() }
' "$ARM_COMPOSE_FILE" | sed -e 's|\.\./nginx/|./nginx/|g' -e 's|\.\./init-mdp-db\.sql|./init-mdp-db.sql|g' -e 's|\.\./init-polaris-db\.sql|./init-polaris-db.sql|g' > "${PACKAGE_DIR}/docker/docker-compose.yml"

# .env 和 nginx 配置（combined.conf）与 x86 共用（架构无关）
cp "${DOCKER_DIR}/.env" "${PACKAGE_DIR}/docker/"
# 安全：绝不把构建机自身的 ENCRYPTION_KEY 带进部署包——每次导出的包内 .env 的 ENCRYPTION_KEY 一律置空，
# 由目标机 install 按「首次安装（生成新钥）/ 升级重装（沿用旧钥）」引导填入，避免多环境复用同一把密钥。
sed -i -E 's|^ENCRYPTION_KEY=.*|ENCRYPTION_KEY=|' "${PACKAGE_DIR}/docker/.env"
# JUPYTERHUB_CRYPT_KEY 同理不把构建机值带进部署包；目标机 install 由 check_jupyterhub_crypt_key 自动生成。
sed -i -E 's|^JUPYTERHUB_CRYPT_KEY=.*|JUPYTERHUB_CRYPT_KEY=|' "${PACKAGE_DIR}/docker/.env"
cp "${DOCKER_DIR}/nginx/combined.conf" "${PACKAGE_DIR}/docker/nginx/"

# SSL 证书（如有）
if [ -d "${DOCKER_DIR}/nginx/ssl" ]; then
    cp -r "${DOCKER_DIR}/nginx/ssl" "${PACKAGE_DIR}/docker/nginx/"
fi

# 数据库初始化脚本
if [ -f "${PROJECT_ROOT}/create_database.sql" ]; then
    cp "${PROJECT_ROOT}/create_database.sql" "${PACKAGE_DIR}/"
fi

# Polaris relational-jdbc 持久化三件套：init-polaris.sh（建库 + RSA 密钥 + realm bootstrap）、
# init-polaris-db.sql（postgres 首次初始化时建独立 polaris 库）、init-mdp-db.sql（mdp_ 表）。
# 必须随包分发，否则目标机 polaris 起不来（缺 polaris 库 / 密钥 / realm）。详见 init-polaris.sh。
cp "${DOCKER_DIR}/init-polaris.sh" "${PACKAGE_DIR}/docker/"
cp "${DOCKER_DIR}/init-polaris-db.sql" "${PACKAGE_DIR}/docker/"
cp "${DOCKER_DIR}/init-mdp-db.sql" "${PACKAGE_DIR}/docker/"
# 凭据修改脚本（DB/Redis/MinIO/Polaris 密码手动修改，Polaris 依赖 init-polaris.sh）
cp "${DOCKER_DIR}/rotate-credentials.sh" "${PACKAGE_DIR}/docker/"
# Flyway 孤儿迁移预检脚本（升级前查库里已应用但镜像里不存在的版本，如 V123→V124 改名残留）
cp "${DOCKER_DIR}/check-flyway-orphans.sh" "${PACKAGE_DIR}/docker/"
# TDB2 批量装载期间给 server 容器做写 IOPS 限流（避免 docker create 被拖死 → Notebook spawn 409）
cp "${DOCKER_DIR}/io-throttle.sh" "${PACKAGE_DIR}/docker/"

# 3. 导出 Docker 镜像（自建 + 公共）
echo "[3/5] 导出 Docker 镜像..."

PUBLIC_IMAGES=(
    "postgres:16-alpine"
    "redis:7.4-alpine"
    "minio/minio:RELEASE.2025-09-07T16-13-09Z"
    "apache/polaris:1.5.0"
)

# 恢复 ARM64 公共镜像（优先使用预拉取持久化 tag，避免交叉污染）
echo "  恢复 ARM64 公共镜像..."
EXPECTED_ARCH="arm64"
PREFIX="ontomind-public"
# 国内镜像源按序回退（可用 MIRRORS 环境变量覆盖，与 x86 版同款）。
# docker.m.daocloud.io 国内 CDN：实测 arm64 也走且快（大层能持续下载），首选；
# docker.1ms.run 走海外 Cloudflare：间歇 connection reset，且非 library 冷缓存大层会卡死在 ~13MB；
# docker.1panel.live 专供 minio/polaris 等非 library 命名空间，但同样冷缓存慢，仅兜底。
MIRRORS=(${MIRRORS:-docker.m.daocloud.io docker.1ms.run docker.1panel.live})

# 架构归一：docker inspect 的 Architecture 可能返回 aarch64 而非 arm64
arch_ok() {  # $1=实际 $2=期望 -> 0 表示匹配
    [ "$1" = "$2" ] || { [ "$2" = "arm64" ] && [ "$1" = "aarch64" ]; }
}
arch_of() { docker image inspect --format='{{.Architecture}}' "$1" 2>/dev/null || echo ""; }

# 经 buildx 按平台拉取 arm64 并 --load 到目标 tag。
# `docker pull --platform` 在 containerd 快照存储（docker 29.x）下会忽略 --platform、
# 复用已缓存的 amd64 并报 "Image is up to date"，导致 -arm64 tag 交叉污染为 amd64；
# 只有 buildx 的 BuildKit 能正确解析 --platform。no-op FROM（无 RUN、无需 QEMU）拉基础镜像。
pull_arm64() {
    local ref="$1" target="$2"
    local ctx; ctx=$(mktemp -d)
    local ok=false
    for m in "${MIRRORS[@]}"; do
        printf 'FROM %s/%s\n' "$m" "$ref" > "$ctx/Dockerfile"
        if docker buildx build --platform "linux/${EXPECTED_ARCH}" --load -t "$target" -f "$ctx/Dockerfile" "$ctx"; then
            ok=true
            break
        fi
        echo "    ⚠ 镜像源 $m 失败，尝试下一个源..."
    done
    rm -rf "$ctx"
    $ok
}

for img in "${PUBLIC_IMAGES[@]}"; do
    base="${img##*/}"                       # postgres:16-alpine
    cached="${PREFIX}/${base}-${EXPECTED_ARCH}"  # ontomind-public/postgres:16-alpine-arm64

    # 预拉取缓存命中且架构正确 → 直接 tag；被污染为 amd64 的 -arm64 tag 不视为命中
    if arch_ok "$(arch_of "$cached")" "${EXPECTED_ARCH}"; then
        echo "    ✓ 使用预拉取: $cached -> $img"
        docker tag "$cached" "$img"
    else
        echo "    预拉取不存在/被污染 ($cached)，经镜像源 ${MIRRORS[0]}（回退 ${MIRRORS[*]:1}）拉取 $img (linux/${EXPECTED_ARCH})..."
        # 清掉被污染/不存在的 -arm64 tag，避免 buildx --load 复用旧 amd64
        docker rmi "$cached" >/dev/null 2>&1 || true
        if ! pull_arm64 "$img" "$cached"; then
            echo "错误: 无法拉取 $img (linux/${EXPECTED_ARCH})"
            echo "  提示: 多为镜像源/网络问题，可直接重试本脚本；或先单独运行 bash docker/arm64/pull-public-images.sh 预拉取（便于离线单独重试）"
            exit 1
        fi
        docker tag "$cached" "$img"
    fi

    ARCH=$(arch_of "$img")
    if ! arch_ok "$ARCH" "${EXPECTED_ARCH}"; then
        echo "错误: $img 架构为 ${ARCH:-未知}，期望 ${EXPECTED_ARCH}/aarch64，公共镜像交叉污染！"
        exit 1
    fi
    echo "      ✓ $img (${ARCH})"
done
echo ""

CUSTOM_IMAGES=(
    "ontomind/server:latest-arm64"
    "ontomind/agent:latest-arm64"
    "ontomind/dots:latest-arm64"
    "ontomind/web:latest-arm64"
    "ontomind/oxirs:latest-arm64"
    "ontomind/notebook:latest-arm64"
    "ontomind/mcp:latest-arm64"
    "ontomind/ray:latest-arm64"
    "ontomind/jupyterhub:latest-arm64"
)

# 自建镜像缺失即致命错误：公共镜像在上一步已自动 tag 为 ARM64，若只按「EXPORT_IMAGES 是否为空」判断，
# 会因公共镜像始终存在而永远不触发，导致静默导出缺业务镜像的坏包（issue #29）。
MISSING_APP=()
for img in "${CUSTOM_IMAGES[@]}"; do
    if docker image inspect "$img" >/dev/null 2>&1; then
        echo "  ✓ 找到自建镜像: $img"
    else
        MISSING_APP+=("$img")
    fi
done
if [ ${#MISSING_APP[@]} -gt 0 ]; then
    echo ""
    echo "错误: 以下自建 ARM64 镜像缺失，请先构建再导出："
    printf '  ✗ %s\n' "${MISSING_APP[@]}"
    echo "  构建命令: bash docker/arm64/build.sh"
    exit 1
fi

# 源码新鲜度守卫：自建镜像必须不早于【其自身源码】（含未提交改动）的最新修改时间，
# 否则说明镜像很可能是用旧代码构建的（改完代码忘记重新 build.sh），直接失败避免出「旧代码」包。
# 不能拿全局最新源码 mtime 一刀切：没改代码、仅其他服务更新的镜像（构建时全层 CACHED、
# Created 时间戳不刷新）会被误判为过期，阻断导出。故按 镜像 → 源码目录 逐一对标。
# 映射与 build.sh 的构建上下文/Dockerfile COPY 保持一致；增删服务或改 COPY 时须同步这里。
declare -A IMAGE_SRC=(
    ["ontomind/server:latest-arm64"]="ontomind-server docker/arm64/server"
    ["ontomind/agent:latest-arm64"]="ontomind-agent docs/hermes-skill"
    ["ontomind/dots:latest-arm64"]="ontomind-agent docs/hermes-skill"
    ["ontomind/web:latest-arm64"]="ontomind-web ontomind-workshop"
    ["ontomind/oxirs:latest-arm64"]="ontomind-agent/lib/oxirs-src ontomind-agent/lib/oxirs-arm64 docker/arm64/oxirs/Dockerfile docker/oxirs/Dockerfile.prebuilt"
    ["ontomind/notebook:latest-arm64"]="ontomind-notebook"
    ["ontomind/mcp:latest-arm64"]="ontomind-mcp"
    ["ontomind/ray:latest-arm64"]="ontomind-ray"
    ["ontomind/jupyterhub:latest-arm64"]="ontomind-notebook/jupyterhub"
)

# 每个镜像可选的「排除目录」：这些目录虽位于 src_dirs 之下，但镜像并不 COPY。典型如
# agent/dots 通过 gRPC 调独立 oxirs 服务、不打包 lib/oxirs* 预编译二进制，也不打包
# lib/build-cache（jre/rmlmapper 供其他镜像用）。若不清除，每重建一次 oxirs 二进制就会
# 把 agent/dots 误判为 stale。排除用 git pathspec :(exclude) 在 ls-files 层直接过滤，
# 路径相对仓库根；oxirs 二进制改动的真正属主是 oxirs 镜像（见 IMAGE_SRC 已并入）。
declare -A IMAGE_SRC_EXCLUDES=(
    # agent/dots 共用 ontomind-agent/ 源码目录，但各自 Dockerfile（Dockerfile.agent vs
    # Dockerfile.dots）只属于对应镜像：改 Dockerfile.agent 不该把 dots 判 stale，反之亦然。
    ["ontomind/agent:latest-arm64"]="ontomind-agent/lib/oxirs ontomind-agent/lib/oxirs-arm64 ontomind-agent/lib/build-cache ontomind-agent/Dockerfile.dots"
    ["ontomind/dots:latest-arm64"]="ontomind-agent/lib/oxirs ontomind-agent/lib/oxirs-arm64 ontomind-agent/lib/build-cache ontomind-agent/Dockerfile.agent"
    # notebook 镜像 build context 是 ontomind-notebook/ 整目录，但 jupyterhub/ 子目录属 jupyterhub
    # 镜像（独立 context），notebook Dockerfile 并不 COPY 它。不排除则改 jupyterhub_config.py 会把
    # notebook 误判为 stale。
    ["ontomind/notebook:latest-arm64"]="ontomind-notebook/jupyterhub"
)

# 求一组源码路径（git tracked + 未被忽略的 untracked）的最新 mtime，
# 天然排除 node_modules/target 等构建产物。无结果返回空串。
src_newest_mtime() {
    local dirs="$1" excludes="$2" d e m newest=0
    local EXCLUDE_SPECS=()
    for e in $excludes; do
        EXCLUDE_SPECS+=(":(exclude)$e")
    done
    for d in $dirs; do
        m=$(
            cd "$PROJECT_ROOT" && {
                git ls-files -z -- "$d" "${EXCLUDE_SPECS[@]}" 2>/dev/null
                git ls-files --others --exclude-standard -z -- "$d" "${EXCLUDE_SPECS[@]}" 2>/dev/null
            } | xargs -0 -r stat -c '%Y' 2>/dev/null | sort -rn | head -1
        )
        [ -n "$m" ] && [ "$m" -gt "$newest" ] && newest="$m"
    done
    [ "$newest" -gt 0 ] && echo "$newest"
}

if [ "${ALLOW_STALE_IMAGES:-0}" != "1" ]; then
    echo "  源码新鲜度校验（自建镜像须不早于其自身源码改动）..."
    STALE=()
    for img in "${CUSTOM_IMAGES[@]}"; do
        CREATED=$(docker image inspect "$img" --format '{{.Created}}' 2>/dev/null || echo "")
        [ -z "$CREATED" ] && continue
        IMG_EPOCH=$(date -d "$CREATED" +%s 2>/dev/null || echo "0")
        [ "$IMG_EPOCH" = "0" ] && continue
        SRC_MTIME=$(src_newest_mtime "${IMAGE_SRC[$img]:-}" "${IMAGE_SRC_EXCLUDES[$img]:-}")
        # 映射缺失（理论上不应发生，CUSTOM_IMAGES 全量映射）时按全局兜底，宁可误报不放过
        [ -z "$SRC_MTIME" ] && SRC_MTIME=$(src_newest_mtime ".")
        if [ -n "$SRC_MTIME" ] && [ "$IMG_EPOCH" -lt "$SRC_MTIME" ]; then
            STALE+=("$img")
        fi
    done
    if [ ${#STALE[@]} -gt 0 ]; then
        echo ""
        echo "错误: 以下自建镜像比其自身源码更旧（改完代码忘记重新 build.sh）："
        printf '  ✗ %s\n' "${STALE[@]}"
        echo "  请先重新构建再导出: bash docker/arm64/build.sh"
        echo "  确认无误仍要强制导出，可设 ALLOW_STALE_IMAGES=1 重新运行。"
        exit 1
    fi
    echo "  ✓ 所有自建镜像均不早于其自身源码改动"
fi

IMAGES_TO_CHECK=("${CUSTOM_IMAGES[@]}" "${PUBLIC_IMAGES[@]}")
echo "  公共镜像已自动拉取 ARM64 版本（架构已校验）"

# 检查镜像是否存在
EXPORT_IMAGES=()
for img in "${IMAGES_TO_CHECK[@]}"; do
    if docker image inspect "$img" >/dev/null 2>&1; then
        EXPORT_IMAGES+=("$img")
        echo "  ✓ 找到镜像: $img"
    else
        echo "  ✗ 镜像不存在，跳过: $img"
    fi
done

if [ ${#EXPORT_IMAGES[@]} -eq 0 ]; then
    echo "错误: 没有找到任何 ARM64 镜像，请先执行 build.sh 构建"
    exit 1
fi

echo ""

# ⚠️  镜像大小回归守卫：检查每个自建镜像是否异常膨胀（可能引入了不必要的过程产物）
# 阈值基于 2026-09-28 实测的 arm64 构建体积 + 约 25~33% 余量；修改 Dockerfile 后请按实际同步更新。
# 注意：arm64 镜像体积与 amd64 不同（server/notebook 因内嵌 aarch64 原生库明显更大），勿照搬 x86 阈值。
declare -A SIZE_LIMITS=(
    ["ontomind/server:latest-arm64"]=$((2400 * 1024 * 1024))
    ["ontomind/agent:latest-arm64"]=$((1000 * 1024 * 1024))
    ["ontomind/dots:latest-arm64"]=$((1000 * 1024 * 1024))
    ["ontomind/web:latest-arm64"]=$((100 * 1024 * 1024))
    ["ontomind/oxirs:latest-arm64"]=$((200 * 1024 * 1024))
    ["ontomind/notebook:latest-arm64"]=$((2000 * 1024 * 1024))
    ["ontomind/mcp:latest-arm64"]=$((550 * 1024 * 1024))
    ["ontomind/ray:latest-arm64"]=$((500 * 1024 * 1024))
    ["ontomind/jupyterhub:latest-arm64"]=$((600 * 1024 * 1024))
)
SIZE_WARNING=0
echo "  镜像大小校验..."
for img in "${EXPORT_IMAGES[@]}"; do
    if [ -n "${SIZE_LIMITS[$img]:-}" ]; then
        IMG_SIZE=$(docker image inspect "$img" --format='{{.Size}}' 2>/dev/null)
        LIMIT="${SIZE_LIMITS[$img]}"
        if [ -n "$IMG_SIZE" ] && [ "$IMG_SIZE" -gt "$LIMIT" ]; then
            IMG_SIZE_MB=$((IMG_SIZE / 1024 / 1024))
            LIMIT_MB=$((LIMIT / 1024 / 1024))
            echo "  ⚠ $img: ${IMG_SIZE_MB}MB > 阈值 ${LIMIT_MB}MB — 请检查是否有意外打包的过程产物"
            SIZE_WARNING=1
        else
            IMG_SIZE_MB=$((IMG_SIZE / 1024 / 1024))
            echo "  ✓ $img: ${IMG_SIZE_MB}MB (阈值 ${LIMIT_MB}MB)"
        fi
    fi
done
if [ "$SIZE_WARNING" -eq 1 ]; then
    echo ""
    echo "  ============================================="
    echo "  ⚠ 部分镜像超过预期大小，建议排查："
    echo "    1. 检查 .dockerignore 是否正确排除 tests/website/infographic/"
    echo "    2. 检查 Dockerfile 是否残留构建工具 (如 nodejs, maven)"
    echo "    3. 检查 pip/npm 安装后是否清理了缓存和 __pycache__"
    echo "  ============================================="
fi
echo ""

echo "  导出 ${#EXPORT_IMAGES[@]} 个镜像（自建 + 公共）..."

# 检测是否在 WSL 环境
IS_WSL=0
if grep -qi microsoft /proc/version 2>/dev/null; then
    IS_WSL=1
fi

# 检查磁盘空间（至少需要 20GB 可用空间）
REQUIRED_SPACE_MB=20480
if [ $IS_WSL -eq 1 ]; then
    AVAILABLE_MB=$(df -m /tmp 2>/dev/null | awk 'NR==2 {print $4}')
else
    AVAILABLE_MB=$(df -m "${PACKAGE_DIR}" 2>/dev/null | awk 'NR==2 {print $4}')
fi
if [ -n "$AVAILABLE_MB" ] && [ "$AVAILABLE_MB" -lt "$REQUIRED_SPACE_MB" ]; then
    echo "  ⚠ 警告: 可用磁盘空间不足 (${AVAILABLE_MB}MB < ${REQUIRED_SPACE_MB}MB)，导出可能失败"
    echo "  建议清理磁盘空间后重试"
fi

# === 导出镜像 ===
# 关键：docker save 输出的 tar 不能 cat 拼接（每个都是完整归档，cat 后 docker load 只读第一个）。
# 优先用多镜像模式一次导出（共享层去重、体积最小）；失败时回退逐镜像并行 save + tar -A 合并。
# 注意：本机 docker save 大镜像可能触发 Docker Desktop gVisor 栈溢出（0xc00000fd），
#       逐镜像 save 单次传输更小，回退路径往往能绕过该阈值。
FINAL_TAR="${PACKAGE_DIR}/images.tar"
:> "$FINAL_TAR"

if [ $IS_WSL -eq 1 ]; then
    echo "  (检测到 WSL 环境，使用 /tmp 作为临时目录)"
    TMP_DIR="/tmp/ontomind-export-${TIMESTAMP}"
else
    TMP_DIR="${PACKAGE_DIR}/.tmp-export-${TIMESTAMP}"
fi

# gVisor 栈溢出（0xc00000fd）仅发生在 Docker Desktop 引擎（networkType:gvisor）；
# 原生 WSL/Linux docker 引擎的 docker save 不经过 gVisor，多镜像模式直接导出即可。
# 已移除 docker.exe 命名管道绕行（它反而会把导出重定向回 Docker Desktop 引擎）。
SAVE_DOCKER="docker"
mkdir -p "$TMP_DIR"
# 关键：docker save 直接写 ${PACKAGE_DIR}/images.tar（WSL 下即 /mnt/d/... 9P）会因大文件
# 流式写 9P 而报 "cannot allocate memory"（本次事故根因）。先写到本地 ext4（WSL 下 /tmp，
# 与下方压缩步骤同一思路），成功后再单次顺序 mv 回 /mnt/*，避开 9P 大文件写 OOM。
SAVE_TAR="${TMP_DIR}/images.tar"

TOTAL=${#EXPORT_IMAGES[@]}

echo "  导出 ${TOTAL} 个镜像（docker save 多镜像模式，共享层自动去重）..."

# docker save 多镜像模式一次导出（自动合并 manifest、共享层只存一次），是唯一能产出
# 正确多镜像 tar 的方式。旧版「并行 save + tar -A/cat 合并」已删除：tar -A 只是字节级
# 拼接、等价于 cat，docker load 读到首个归档结束标记即停、只载入第一个镜像，会静默产出
# 缺镜像的坏包直到目标机 verify_images 才报错。失败就响亮失败，绝不拼坏包。
SAVE_LOG="${TMP_DIR}/save.log"
if ${SAVE_DOCKER} save -o "${SAVE_TAR}" "${EXPORT_IMAGES[@]}" 2>"$SAVE_LOG"; then
    if ! move_large_to_dest "$SAVE_TAR" "$FINAL_TAR"; then
        echo "错误: 拷贝镜像包到 ${FINAL_TAR} 失败（9P 写入失败或磁盘空间不足）"
        echo "  已导出的镜像 tar 保留在: ${SAVE_TAR}"
        exit 1
    fi
    echo "  ✓ docker save 多镜像模式导出成功"
else
    echo "  docker save 多镜像模式失败，错误信息:"
    sed 's/^/    /' "$SAVE_LOG" 2>/dev/null || true
    rm -f "$SAVE_TAR"
    echo "错误: docker save 导出失败，已中止（不会产出缺失镜像的 images.tar）。"
    echo "  可能原因：内存不足 / 磁盘满 / docker 引擎异常。"
    echo "  建议：释放内存后重试；或 docker system prune 清理后重试。"
    exit 1
fi

# 清理临时目录
rm -rf "$TMP_DIR"

# 检查文件是否真的创建成功
if [ ! -f "$FINAL_TAR" ] || [ ! -s "$FINAL_TAR" ]; then
    echo "错误: 镜像文件未创建成功"
    exit 1
fi

IMAGE_SIZE=$(du -sh "${PACKAGE_DIR}/images.tar" 2>/dev/null | cut -f1)
echo "  镜像包大小: ${IMAGE_SIZE:-未知}"

# 3b. 恢复宿主机架构（amd64）公共镜像 tag
# ARM64 导出过程会覆盖 postgres:16-alpine 等通用 tag 为 ARM64 版本，
# 导致后续 x86 构建/启动拿到错误的架构。这里切回 amd64 缓存版本。
echo ""
echo "  [3b] 恢复 amd64 公共镜像 tag（避免影响 x86 构建）..."
HOST_ARCH="amd64"
RESTORED=0
for img in "${PUBLIC_IMAGES[@]}"; do
    base="${img##*/}"
    cached="${PREFIX}/${base}-${HOST_ARCH}"
    if docker image inspect "$cached" >/dev/null 2>&1; then
        docker tag "$cached" "$img"
        echo "    ✓ $img -> $cached"
        RESTORED=$((RESTORED + 1))
    fi
done
if [ $RESTORED -eq ${#PUBLIC_IMAGES[@]} ]; then
    echo "  ✓ 全部 amd64 公共镜像已恢复"
else
    echo "  ⚠ 部分 amd64 缓存不存在（${RESTORED}/${#PUBLIC_IMAGES[@]}），请在 x86 导出前运行: bash docker/pull-public-images.sh"
fi
echo ""

# 3c. 恢复 amd64 基础镜像 tag（python/nginx/jupyterhub/ubuntu）
# ARM64 构建（build.sh → pull-build-images.sh）会临时把基础镜像 plain tag 覆盖成 arm64；
# 若构建中断导致 build.sh 的 EXIT trap 未执行，plain tag 会残留 arm64，下次 x86 ./build.sh 报
# "no match for platform in manifest: not found"。导出是 arm64 流程最后一步，此处兜底打回 amd64。
echo "  [3c] 恢复 amd64 基础镜像 tag（避免影响 x86 构建）..."
if [ -f "$DOCKER_DIR/arm64/pull-build-images.sh" ]; then
    bash "$DOCKER_DIR/arm64/pull-build-images.sh" --restore-amd64 2>/dev/null || true
else
    echo "  ⚠ 未找到 arm64/pull-build-images.sh，跳过基础镜像恢复"
fi
echo ""

# 4. 生成部署脚本
echo "[4/5] 生成部署脚本..."

cat > "${PACKAGE_DIR}/deploy.sh" << 'DEPLOY_EOF'
#!/bin/bash
# =============================================================
# OntoMind ARM64 部署脚本
# 在目标 ARM64 Linux 服务器上执行
#
# 用法: sudo bash deploy.sh [命令]
# 命令:
#   install              - 首次安装（导入镜像 + 启动）
#   install --reuse-data - 复用已有数据卷安装
#   start                - 启动服务
#   stop                 - 停止服务
#   restart              - 重启服务
#   status               - 查看服务状态
#   logs [svc]           - 查看日志（可选指定服务名）
#   update               - 更新镜像
#   repair-docker        - 修复镜像层/数据卷权限损坏（换盘 cp -r 拷贝后非 root 容器起不来）
#   uninstall            - 卸载（删除数据）
#   uninstall --keep-data  卸载（保留数据卷）
# =============================================================

set -e

COMPOSE_DIR="$(cd "$(dirname "$0")/docker" && pwd)"
ENV_FILE="${COMPOSE_DIR}/.env"

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'

info()  { echo -e "${GREEN}[INFO]${NC} $*"; }
warn()  { echo -e "${YELLOW}[WARN]${NC} $*"; }
error() { echo -e "${RED}[ERROR]${NC} $*"; exit 1; }

# 期望导入的镜像（与 docker/arm64/deploy-export.sh 的 IMAGES 列表保持一致，缺一不可）
EXPECTED_IMAGES=(
    "ontomind/server:latest-arm64"
    "ontomind/agent:latest-arm64"
    "ontomind/dots:latest-arm64"
    "ontomind/web:latest-arm64"
    "ontomind/oxirs:latest-arm64"
    "ontomind/notebook:latest-arm64"
    "ontomind/mcp:latest-arm64"
    "ontomind/ray:latest-arm64"
    "ontomind/jupyterhub:latest-arm64"
    "postgres:16-alpine"
    "redis:7.4-alpine"
    "minio/minio:RELEASE.2025-09-07T16-13-09Z"
    "apache/polaris:1.5.0"
)

# 校验 images.tar 导入后所有期望镜像均已就位，缺一即失败（避免半更新）
verify_images() {
    info "校验镜像完整性..."
    for img in "${EXPECTED_IMAGES[@]}"; do
        local arch
        if ! arch=$(docker image inspect "$img" --format '{{.Architecture}}' 2>/dev/null) || [ -z "$arch" ]; then
            error "镜像缺失: $img（images.tar 可能不完整，请重新导出）"
        fi
        case "$arch" in
            arm64|aarch64) ;;
            *) error "镜像架构错误: $img 为 ${arch}，需为 arm64/aarch64（可能误用了 x86 镜像包）" ;;
        esac
    done
    info "镜像校验通过（${#EXPECTED_IMAGES[@]} 个，均为 arm64）"
}

check_docker() {
    if ! command -v docker &>/dev/null; then
        error "Docker 未安装，请先安装 Docker: https://docs.docker.com/engine/install/"
    fi
    if ! docker info &>/dev/null; then
        error "Docker 未运行，请先启动 Docker 服务"
    fi
    if ! docker compose version &>/dev/null; then
        error "Docker Compose V2 未安装"
    fi
    # 验证当前机器是 ARM64 架构
    local arch=$(uname -m)
    if [ "$arch" != "aarch64" ] && [ "$arch" != "arm64" ]; then
        if [ "${ARM64_FORCE:-0}" = "1" ]; then
            warn "当前机器架构为 ${arch}，已通过 ARM64_FORCE=1 强制继续"
        else
            error "当前机器架构为 ${arch}，ARM64 镜像需要 aarch64/arm64 架构；如在 x86 上测试需 QEMU 模拟，可设 ARM64_FORCE=1 强制继续"
        fi
    fi
    info "Docker 环境检查通过 (架构: ${arch})"
}

# 按宿主机物理内存自动设置 server 容器上限：仅当 docker/.env 里 SERVER_MEM_LIMIT 留空（或 auto）时启用，
# 显式填写（如 28G / 60G）则尊重用户配置不再自动。规则：MemTotal − 4G（≤8G 的小机器取 75%），
# 例如 64G→60G、32G→约 28G。通过 export 覆盖 .env 供 docker compose 插值，不改写 .env 本身。
# 注意：这只是容器上限（封顶）；真正防止把宿主机打满的是 server 内子进程堆按 MemAvailable 自动推导，
# 若同机还跑着 Doris/GitLab/K8s 等非本容器服务，仍建议手动把它调小到给它们留出余量。
resolve_mem_limits() {
    local cur total_mb reserve_mb limit_mb
    cur=$(grep -E '^SERVER_MEM_LIMIT=' "$ENV_FILE" 2>/dev/null | head -1 | cut -d= -f2- | tr -d '[:space:]' || true)
    if [ -n "$cur" ] && [ "$cur" != "auto" ] && [ "$cur" != "AUTO" ]; then
        case "$cur" in
            *[0-9]) warn "SERVER_MEM_LIMIT=${cur} 没有单位（Docker 会按字节解释，容器会立即 OOM），建议写成 ${cur}G 或 ${cur}M";;
        esac
        return 0
    fi
    [ -r /proc/meminfo ] || return 0
    total_mb=$(awk '/^MemTotal:/{print int($2/1024)}' /proc/meminfo)
    [ -n "$total_mb" ] && [ "$total_mb" -gt 0 ] 2>/dev/null || return 0
    if [ "$total_mb" -gt 8192 ]; then
        reserve_mb=4096
        limit_mb=$((total_mb - reserve_mb))
    else
        reserve_mb=$((total_mb / 4))
        limit_mb=$((total_mb - reserve_mb))
    fi
    export SERVER_MEM_LIMIT="${limit_mb}M"
    info "按宿主机内存 ${total_mb}MB 自动设置 SERVER_MEM_LIMIT=${limit_mb}M（预留 ${reserve_mb}MB）；如需固定请在 docker/.env 显式填写"
}

# 校验 ENCRYPTION_KEY：生产必填，且不能用占位符/开发默认值。与后端 CryptoConfig 对齐，另加占位拦截——
# 把「忘配 / 配成占位 / 用开发默认」从「server 起不来 / 静默坏」提前变成 install/update 前的响亮报错。
# 空值分两类引导：首次安装 → 生成新钥；已有数据卷（升级/重装）→ 必须沿用旧钥，严禁重新生成。
check_encryption_key() {
    local key
    key=$(grep -E '^ENCRYPTION_KEY=' "$ENV_FILE" 2>/dev/null | head -1 | cut -d= -f2- | xargs 2>/dev/null || true)
    if [ -z "$key" ]; then
        if docker volume ls -q 2>/dev/null | grep -Eq 'ontomind_postgres$'; then
            error "❗❗❗ ENCRYPTION_KEY 为空，且检测到已有数据卷（ontomind_postgres），这是升级/重装！\n\n  ⚠ 千万不能重新生成新钥——否则之前加密的凭据（数据源密码 / 模型 API Key 等）将永久解不开！\n\n  请把【上次安装目录】的 .env 复制过来（一并保留 DB_PASSWORD / JWT_SECRET / ENCRYPTION_KEY）：\n    cp <上次安装目录>/docker/.env ./docker/.env\n\n  再重跑本脚本。\n\n  例外：若旧版 .env 里本就没有 ENCRYPTION_KEY（首次升级到带加密的版本），应按部署指南「凭据加密迁移清单」生成新钥，而非复制。"
        else
            error "❗❗❗ ENCRYPTION_KEY 为空（首次安装）。\n\n  ① 执行下面命令生成一把密钥：\n    openssl rand -base64 32\n  ② 把整串输出（末尾可能带一个 =，是 Base64 填充，整串保留别截断）填到 docker/.env 的 ENCRYPTION_KEY= 后面\n  ③ 再重跑本脚本。\n\n  ⚠ 该密钥一旦设定不可更改，请离线备份好。"
        fi
    fi
    if [ "$key" = "ontomind-dev-encryption-key" ]; then
        error "ENCRYPTION_KEY 使用了开发默认口令，生产环境禁止：请改为 openssl rand -base64 32 生成的强随机字符串。"
    fi
    case "$key" in
        *CHANGE_ME*|*请修改*|*your_random*|*your_strong*|*example*|*placeholder*)
            error "ENCRYPTION_KEY 仍是占位符（${key}）：请替换为 openssl rand -base64 32 生成的强随机字符串。" ;;
    esac
    info "ENCRYPTION_KEY 校验通过（自定义）"
}

# 校验/自动生成 JUPYTERHUB_CRYPT_KEY：JupyterHub 5.x 开启 enable_auth_state 后必填，缺了启动即退出
# （exit 1）→ nginx 502。与 ENCRYPTION_KEY 不同，auth_state 是临时态（丢了最多让用户重新登录），
# 故空/占位符时自动 openssl rand -base64 32 生成并写回 .env，不打断安装；已有值时沿用不动。
check_jupyterhub_crypt_key() {
    local key gen
    key=$(grep -E '^JUPYTERHUB_CRYPT_KEY=' "$ENV_FILE" 2>/dev/null | head -1 | cut -d= -f2- | xargs 2>/dev/null || true)
    case "$key" in
        ""|*CHANGE_ME*|*请修改*|*your_random*|*placeholder*|*example*)
            gen=$(openssl rand -base64 32 2>/dev/null | tr -d '\n')
            if [ -z "$gen" ]; then
                warn "无法自动生成 JUPYTERHUB_CRYPT_KEY（openssl 不可用？），请手动：openssl rand -base64 32 填入 docker/.env"
                return
            fi
            if grep -qE '^JUPYTERHUB_CRYPT_KEY=' "$ENV_FILE" 2>/dev/null; then
                sed -i -E "s|^JUPYTERHUB_CRYPT_KEY=.*|JUPYTERHUB_CRYPT_KEY=${gen}|" "$ENV_FILE"
            else
                printf 'JUPYTERHUB_CRYPT_KEY=%s\n' "$gen" >> "$ENV_FILE"
            fi
            info "已自动生成 JUPYTERHUB_CRYPT_KEY 并写入 .env（auth_state 加密密钥，持久固定，请勿删除）"
            ;;
        *)
            info "JUPYTERHUB_CRYPT_KEY 已设置，沿用现值"
            ;;
    esac
}

# 清理残留的 docker load 进程（如上次 Ctrl+Z 挂起的进程）
cleanup_stale_loads() {
    local current_pid=$$
    local stale_pids=$(pgrep -f "docker load" 2>/dev/null | grep -v "$current_pid" || true)
    if [ -n "$stale_pids" ]; then
        warn "检测到残留的 docker load 进程，正在清理..."
        for pid in $stale_pids; do
            warn "  终止进程: docker load (PID: $pid)"
            kill -9 "$pid" 2>/dev/null || true
        done
    fi
}

# 脚本退出时清理当前 docker load 子进程
cleanup_on_exit() {
    local current_pid=$$
    # 杀死当前脚本启动的 docker load 子进程
    pkill -P "$current_pid" -f "docker load" 2>/dev/null || true
}
trap cleanup_on_exit EXIT INT TERM

import_images() {
    local image_tar="$(cd "$(dirname "$0")" && pwd)/images.tar"
    if [ ! -f "$image_tar" ]; then
        error "镜像文件不存在: ${image_tar}"
    fi

    # 打印镜像包构建信息（便于确认是否为最新构建的包）
    local version_file="$(cd "$(dirname "$0")" && pwd)/VERSION"
    if [ -f "$version_file" ]; then
        info "本次导入的镜像包构建信息:"
        sed 's/^/    /' "$version_file"
    else
        warn "未找到 VERSION 文件，无法确认镜像包构建时间"
    fi

    # 导入前先清理其他残留的 docker load
    cleanup_stale_loads

    local tar_size=$(du -sh "$image_tar" 2>/dev/null | cut -f1)
    info "导入 ARM64 镜像（${tar_size:-未知}，可能需要几分钟）..."
    info "进度可通过另一个终端查看: watch -n 2 'docker images | head -20'"
    docker load -i "$image_tar"
    info "镜像导入完成"
    verify_images
}

# 等待后端就绪（健康检查通过即意味着启动阶段的本地->MinIO 自动迁移已完成）
wait_for_backend() {
    local max_wait="${1:-600}"
    local elapsed=0
    info "等待后端服务就绪（含本地->MinIO 存量数据自动迁移）..."
    while [ "$elapsed" -lt "$max_wait" ]; do
        local running health
        running=$(docker inspect --format='{{.State.Running}}' ontomind-server 2>/dev/null || echo "")
        if [ "$running" = "false" ]; then
            error "后端容器已退出，请查看日志: docker logs ontomind-server"
        fi
        health=$(docker inspect --format='{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' ontomind-server 2>/dev/null || echo "")
        if [ "$health" = "healthy" ]; then
            info "后端服务已就绪"
            return 0
        fi
        sleep 5
        elapsed=$((elapsed + 5))
    done
    warn "等待后端就绪超时（${max_wait}s）。可查看迁移进度: docker logs -f ontomind-server"
    return 1
}

# 检查所有服务健康状态（update 后确认无服务起不来/不健康），仅告警不阻断
check_services_health() {
    cd "$COMPOSE_DIR"
    info "检查所有服务健康状态..."
    local bad
    bad=$(docker compose ps --format '{{.Service}}\t{{.State}}\t{{.Health}}' 2>/dev/null | \
        awk -F'\t' '$2!="running" || ($3!="" && $3!="healthy" && $3!="starting") {printf "    %-24s %-10s %s\n", $1, $2, $3}')
    if [ -n "$bad" ]; then
        warn "以下服务未处于健康状态（请查看日志）:"
        echo "$bad"
    else
        info "所有服务均处于运行/健康状态"
    fi
}

# 校验运行中的容器确实在用其 image 标签当前指向的镜像（防「update 后仍是旧镜像」）
check_images_effective() {
    cd "$COMPOSE_DIR"
    info "校验容器镜像是否为最新..."
    local svc cid img want got
    while IFS=$'\t' read -r svc cid img; do
        [ -z "$svc" ] && continue
        [ -z "$cid" ] && continue
        want=$(docker image inspect "$img" --format '{{.Id}}' 2>/dev/null || echo "")
        got=$(docker inspect "$cid" --format '{{.Image}}' 2>/dev/null || echo "")
        if [ -n "$want" ] && [ -n "$got" ] && [ "$want" != "$got" ]; then
            error "服务 ${svc} 的容器仍运行旧镜像（未使用 ${img} 的最新内容），请确认 images.tar 为最新构建"
        fi
    done < <(docker compose ps --format '{{.Service}}\t{{.ID}}\t{{.Image}}' 2>/dev/null)
    info "校验通过：所有运行容器均使用最新镜像"
}

# 检测镜像层权限损坏（换盘时用 cp -r 拷贝 docker 数据目录、未保留属主/写位的典型症状）。
# postgres 等有运行期自愈（entrypoint 启动时 chown 数据目录），但 notebook 镜像没有——
# 坏了会 crash-loop 且日志难定位，故起服务前先廉价探测已知故障签名，坏了响亮失败。
# 只测 notebook 镜像 /home/jovyan/.jupyter 属主这一个签名：Dockerfile 构建时 chown 写死为 1000，
# 若变 0 说明换盘 cp -r 把镜像层属主重置成了 root。注意两点：
#  1) polaris 的 /tmp=1755 是镜像自带、非拷贝破坏（docker-compose.yml polaris 已用 user: root 永久处理）。
#  2) 不测数据卷属主：新建命名卷默认就是 root(0) 属主，要等容器起来由 entrypoint chown 成 1000，
#     起服务前测属主必然误报「损坏」，且无法与 cp -r 破坏的旧卷区分，故数据卷交给容器运行期自愈。
check_image_perms() {
    local corrupt=0 owner
    if docker image inspect ontomind/notebook:latest >/dev/null 2>&1; then
        owner=$(docker run --rm --entrypoint sh ontomind/notebook:latest -c 'stat -c %u /home/jovyan/.jupyter' 2>/dev/null || echo "?")
        if [ "$owner" != "1000" ]; then
            warn "镜像层权限损坏：ontomind/notebook /home/jovyan/.jupyter 属主为 ${owner}（应为 1000 jovyan）"
            corrupt=1
        fi
    fi

    if [ "$corrupt" = "1" ]; then
        error "检测到 docker 镜像层权限损坏（换盘用 cp -r 拷贝 docker 数据目录、未保留属主/写位的典型症状）。\n\n  一键修复：sudo bash deploy.sh repair-docker\n  修复后重新执行 install/start。\n\n  预防：拷贝 docker 数据目录必须用 cp -a 或 rsync -aAX（保留属主/权限/ACL）。"
    fi
    info "镜像权限检查通过"
}

# 初始化 Polaris relational-jdbc 持久化（建 polaris 库 + RSA 密钥 + realm bootstrap，幂等）。
# 关键顺序：必须先于 polaris 容器启动执行。init-polaris.sh 以「polaris_schema.entities 是否存在」
# 判断 realm 是否已 bootstrap；若先起 polaris，其 Flyway 会自动建 entities 表，会被误判为已
# bootstrap 而跳过 realm 创建，导致 root 凭据缺失、MCP 访问 401。
init_polaris() {
    local ps="${COMPOSE_DIR}/init-polaris.sh"
    if [ ! -f "$ps" ]; then
        warn "未找到 init-polaris.sh，跳过 Polaris 持久化初始化（polaris 可能无法启动）"
        return 0
    fi
    info "启动 postgres 并初始化 Polaris 持久化（建库 / RSA 密钥 / realm bootstrap）..."
    cd "$COMPOSE_DIR"
    docker compose up -d --pull never postgres
    # 等 postgres 就绪（init-polaris.sh 内部用 docker exec psql，需 postgres 已可连接）
    for i in $(seq 1 30); do
        if docker exec ontomind-postgres pg_isready -U ontomind -d ontomind >/dev/null 2>&1; then
            break
        fi
        sleep 2
    done
    if bash init-polaris.sh; then
        info "Polaris 持久化初始化完成"
    else
        warn "Polaris 持久化初始化失败，可稍后手动执行: bash ${ps}"
    fi
}

do_install() {
    local reuse_data="${1:-}"
    if [ "$reuse_data" = "--reuse-data" ]; then
        info "=== OntoMind ARM64 安装（复用已有数据） ==="
    else
        info "=== OntoMind ARM64 首次安装 ==="
    fi
    check_docker
    check_encryption_key
    check_jupyterhub_crypt_key

    if [ "$reuse_data" = "--reuse-data" ]; then
        warn "复用已有数据卷：docker/.env 的 ENCRYPTION_KEY 必须与首次安装时一致，改了会导致存量凭据解不开、静默失效。"
    fi

    if [ ! -f "$ENV_FILE" ]; then
        warn ".env 文件不存在，将使用默认配置"
        warn "如需自定义密码/密钥，可先编辑 ${ENV_FILE}（不改则用包内默认值；安装后要改用 rotate-credentials.sh）"
        read -p "是否继续？(y/N) " confirm
        [[ "$confirm" != "y" && "$confirm" != "Y" ]] && exit 0
    fi

    # 导入镜像（自建 + 公共，均在 images.tar 中）
    import_images
    check_image_perms

    # 启动服务（--pull never，全部镜像从 images.tar 导入）
    info "启动服务..."
    cd "$COMPOSE_DIR"
    # 先只起 postgres 并初始化 Polaris 持久化，再全量启动（顺序见 init_polaris 说明）
    init_polaris
    flyway_preflight
    docker compose up -d --pull never

    # 等待后端就绪（含本地->MinIO 存量数据自动迁移）
    wait_for_backend 600
    do_status

    echo ""
    info "=== 安装完成 ==="
    local ip
    ip="$(hostname -I 2>/dev/null | awk '{print $1}')"
    [ -z "$ip" ] && ip="服务器IP"
    info "访问地址: http://${ip}:17386/ontomind"
    info "后端 API:  http://${ip}:17387"
    info "Agent API: http://${ip}:8002"
    info "MCP API:   http://${ip}:8101"
    info "JupyterHub: http://${ip}:23876"
    info "MinIO 控制台: http://${ip}:3826"
    info "管理命令: bash deploy.sh [start|stop|restart|status|logs|update|uninstall]"
    info "凭据修改（自己指定新密码，只改给出的组件）: cd docker && bash rotate-credentials.sh --apply --db-password <值> [--redis-password <值> --minio-root-user <值> --minio-root-password <值> --polaris-root-secret <值>]"
    info "凭据修改示例（只写要改的组件，改几个写几个，<值> 换成新密码直接写不加尖括号不加引号）: bash rotate-credentials.sh --apply --db-password MyDbPass_2026 --redis-password MyRedisPass_2026"
    warn "安全提示（重要）："
    warn "  - 数据库/Redis/MinIO/Polaris 密码直接在 .env 改只在【首次安装前】生效；安装后改 .env 会导致服务连不上。"
    warn "  - JWT_SECRET / MCP_API_KEY 可随时修改（改 JWT 会让已登录用户重新登录）。"
    warn "  - ENCRYPTION_KEY（凭据加密密钥）一旦设定不可更改；改了=存量密文解不开，凭据静默失效。"
}

do_start() {
    check_docker
    check_image_perms
    check_encryption_key
    check_jupyterhub_crypt_key
    flyway_preflight
    info "启动服务..."
    cd "$COMPOSE_DIR"
    docker compose up -d --pull never
    info "服务已启动"
}

do_stop() {
    info "停止服务..."
    cd "$COMPOSE_DIR"
    docker compose down
    info "服务已停止"
}

do_restart() {
    do_stop
    sleep 3
    do_start
}

do_status() {
    cd "$COMPOSE_DIR"
    docker compose ps
}

do_logs() {
    cd "$COMPOSE_DIR"
    local service="${1:-}"
    if [ -n "$service" ]; then
        docker compose logs -f --tail 100 "$service"
    else
        docker compose logs -f --tail 50
    fi
}

# 注意：这里曾有一个 fix_flyway_v115() 无条件 DELETE flyway_schema_history 里 version=115 的行，
# 想靠「删行让 Flyway 幂等重跑」自愈 V115 的 checksum 漂移。但库里只要已有 V116+，删 V115 会制造
# 版本断层，反而报 "Detected resolved migration not applied: 115"，比它想修的 checksum mismatch 更糟，
# 而且对 checksum 本来就正确的环境也照样乱删。已于 2026-11-08 移除。若真出现 checksum mismatch，
# 正确修法是 `flyway repair`（就地重算 checksum），不是删历史行。

# 升级前预检 Flyway「孤儿迁移」（库里已应用、但镜像里不存在的版本，如 V123→V124 改名残留）。
# 已知安全的孤儿（V123）由 check-flyway-orphans.sh --fix 自动清理；遇到未知孤儿则中止，要求人工核查。
check_flyway_orphans() {
    cd "$COMPOSE_DIR"
    local ps="${COMPOSE_DIR}/check-flyway-orphans.sh"
    if [ ! -f "$ps" ]; then
        warn "未找到 check-flyway-orphans.sh，跳过孤儿迁移预检（旧部署包无此脚本）"
        return 0
    fi
    info "升级前预检 Flyway 孤儿迁移..."
    if ! SERVER_IMAGE="ontomind/server:latest-arm64" bash "$ps" --fix; then
        error "Flyway 孤儿迁移预检未通过（详见上方输出）：存在未知孤儿版本或环境异常，禁止自动升级。请人工核查后重试。"
    fi
    info "Flyway 孤儿迁移预检通过"
}

# 启动/升级前 Flyway 预检（幂等，所有「拉起服务」的路径都先跑）
flyway_preflight() {
    check_flyway_orphans
}

do_update() {
    check_docker
    check_encryption_key
    check_jupyterhub_crypt_key
    info "更新镜像..."
    import_images
    check_image_perms
    info "先起 postgres 并初始化 Polaris 持久化（幂等）..."
    init_polaris
    flyway_preflight
    info "重启服务（--force-recreate 强制用新镜像重建所有容器）..."
    cd "$COMPOSE_DIR"
    docker compose up -d --force-recreate --pull never --remove-orphans

    # 校验容器确已运行在最新镜像上（防「update 后仍是旧镜像」）
    check_images_effective

    # 等待后端就绪（含本地->MinIO 存量数据自动迁移）
    wait_for_backend 600

    info "清理旧镜像（仅悬空镜像，保留仍被引用的镜像）..."
    docker image prune -f 2>/dev/null || true
    info "更新完成，检查服务状态..."
    do_status
    check_services_health
}

# 修复镜像层/数据卷权限损坏（换盘 cp -r 拷贝 docker 数据目录导致的非 root 容器起不来）。
# 三步：删光镜像层 + 重启 daemon 强制 GC（否则 docker load 会跳过已存在的坏层）→ 重新导入
# images.tar → 修正关键数据卷属主。数据卷不会被删除。
do_repair_docker() {
    check_docker
    local image_tar
    image_tar="$(cd "$(dirname "$0")" && pwd)/images.tar"
    [ -f "$image_tar" ] || error "未找到镜像包: ${image_tar}"

    warn "即将修复镜像层权限损坏，步骤："
    warn "  1) 停止所有容器"
    warn "  2) docker system prune -a（删光镜像层，不动数据卷）"
    warn "  3) 重启 docker daemon（强制删除被破坏的坏层）"
    warn "  4) 重新导入 images.tar"
    warn "  5) 修正 notebooks_data / jupyterhub_data 属主为 jovyan(1000)"
    read -p "确认继续？(y/N) " confirm
    [[ "$confirm" != "y" && "$confirm" != "Y" ]] && { info "已取消"; exit 0; }

    cd "$COMPOSE_DIR"
    docker compose down 2>/dev/null || true
    docker system prune -a -f
    info "重启 docker daemon（强制清理被破坏的镜像层）..."
    systemctl restart docker
    import_images
    info "修正数据卷属主（notebooks_data / jupyterhub_data -> 1000:1000）..."
    local vol vp
    for vol in $(docker volume ls --format '{{.Name}}' 2>/dev/null | grep -E '(notebooks_data|jupyterhub_data)$'); do
        vp=$(docker volume inspect "$vol" --format '{{.Mountpoint}}' 2>/dev/null || true)
        [ -z "$vp" ] && continue
        chown -R 1000:1000 "$vp" && info "  chown $vol -> 1000:1000"
    done
    info "修复完成，重新启动服务..."
    docker compose up -d --pull never
    check_image_perms
}

do_uninstall() {
    local keep_data="${1:-}"
    if [ "$keep_data" = "--keep-data" ]; then
        info "卸载容器（保留数据卷）..."
        cd "$COMPOSE_DIR"
        docker compose down
        info "已卸载，数据卷已保留"
        warn "重装提示：下次 install --reuse-data 时，docker/.env 的 ENCRYPTION_KEY 必须保持原值不变（改了会导致存量密文解不开、凭据静默失效）。"
    else
        warn "此操作将停止所有容器并删除数据卷！"
        warn "如需保留数据，请使用: bash deploy.sh uninstall --keep-data"
        read -p "确认卸载？输入 YES 继续: " confirm
        if [ "$confirm" != "YES" ]; then
            info "已取消"
            exit 0
        fi
        cd "$COMPOSE_DIR"
        docker compose down -v
        info "清理 OntoMind 自有镜像（ontomind/*，不动用户其它镜像）..."
        docker image ls --format '{{.Repository}}:{{.Tag}}' 'ontomind/*' 2>/dev/null | xargs -r -n1 docker image rm -f 2>/dev/null || true
        info "已卸载，所有容器和数据卷已删除"
        warn "数据卷已删，库内密文一并清除：下次全新 install 可重新 openssl rand -base64 32 生成新 ENCRYPTION_KEY（旧的作废）。"
    fi
}

# 自动内存档位只在「会拉起/重建容器」的命令前计算，直接 docker compose 启动时走 compose 默认 28G
case "${1:-install}" in
    install)   resolve_mem_limits; do_install "$2" ;;
    start)     resolve_mem_limits; do_start ;;
    stop)      do_stop ;;
    restart)   resolve_mem_limits; do_restart ;;
    status)    do_status ;;
    logs)      do_logs "$2" ;;
    update)    resolve_mem_limits; do_update ;;
    repair-docker) resolve_mem_limits; do_repair_docker ;;
    uninstall) do_uninstall "$2" ;;
    *)
        echo "用法: bash deploy.sh {install|start|stop|restart|status|logs|update|uninstall} [选项]"
        echo "  install              - 首次安装（导入镜像 + 启动）"
        echo "  install --reuse-data - 复用已有数据卷安装"
        echo "  start                - 启动服务"
        echo "  stop                 - 停止服务"
        echo "  restart              - 重启服务"
        echo "  status               - 查看状态"
        echo "  logs [svc]           - 查看日志（可选指定服务名）"
        echo "  update               - 更新镜像"
        echo "  repair-docker        - 修复镜像层/数据卷权限损坏（换盘 cp -r 拷贝后非 root 容器起不来）"
        echo "  uninstall            - 卸载（删除数据）"
        echo "  uninstall --keep-data  卸载（保留数据卷）"
        exit 1
        ;;
esac
DEPLOY_EOF

chmod +x "${PACKAGE_DIR}/deploy.sh" 2>/dev/null || true

# 生成构建信息（部署侧 update 时打印，便于确认镜像包是否为最新构建）
cat > "${PACKAGE_DIR}/VERSION" <<EOF
build_time=$(date '+%Y-%m-%d %H:%M:%S')
git_sha=$(git rev-parse --short HEAD 2>/dev/null || echo unknown)
arch=arm64
EOF

# 5. 生成 README
echo "[5/5] 生成说明文件..."
cat > "${PACKAGE_DIR}/README.txt" << 'README_EOF'
=============================================================
  OntoMind ARM64 (aarch64) 部署包
=============================================================

目标平台: ARM64 Linux (aarch64)
Docker 镜像: ARM64 架构

目录结构:
  deploy.sh          - 部署管理脚本
  images.tar         - Docker 镜像（自建 + 公共 ARM64）
  docker/            - ARM64 Docker Compose 配置
    docker-compose.yml   (已移除 build 段，仅保留 image + 运行配置)
    .env              - 环境变量（默认值可直接部署，如需自定义再改）
    nginx/combined.conf  - Nginx 反向代理配置

部署步骤:
  1. 传输部署包和校验文件到目标 ARM64 服务器:
     scp ontomind-deploy-arm64-*.tar.gz ontomind-deploy-arm64-*.tar.gz.sha256 user@server:/opt/

  2. 校验完整性（必须，防止传输损坏）:
     cd /opt
     sha256sum -c ontomind-deploy-arm64-*.tar.gz.sha256
     # 显示 "OK" 则校验通过，否则需重新传输

  3. 解压:
     tar -xzf ontomind-deploy-arm64-*.tar.gz
     cd ontomind-deploy-arm64-*

  4. 配置（可选，默认值可直接部署）:
     vi docker/.env          # 如需自定义密码/密钥再改；不改用默认值（密码类只在首次初始化生效）
     # 注意：DB_PASSWORD / REDIS_PASSWORD / MinIO / Polaris 凭据只在首次安装前设置生效；
     # 安装后要改，请用脚本（见下）：rotate-credentials.sh
     # ENCRYPTION_KEY：本次导出的包已把它置空。首次安装可先留空，install 会自动提示生成；
     # 升级/重装请先把【上次安装目录】的 docker/.env 拷过来沿用原值（切勿重新生成，否则旧密文解不开）。

  5. 安装:
     sudo bash deploy.sh install

  6. 验证:
     sudo bash deploy.sh status
     浏览器访问 http://服务器IP:17386/ontomind

主要服务端口（默认值，可在 docker/.env 中修改）:
  网页        17386
  后端 API    17387
  Agent API   8002
  MCP API     8101
  JupyterHub  23876
  MinIO 控制台 3826

常用命令:
  sudo bash deploy.sh install                 # 首次安装（导入镜像 + 启动）
  sudo bash deploy.sh install --reuse-data    # 复用已有数据卷安装（数据卷默认总是保留，此参数仅语义标注）
  sudo bash deploy.sh start       # 启动
  sudo bash deploy.sh stop        # 停止
  sudo bash deploy.sh restart     # 重启
  sudo bash deploy.sh status      # 状态
  sudo bash deploy.sh logs        # 查看日志
  cd docker && sudo bash rotate-credentials.sh --apply --db-password <值> [--redis-password <值> --minio-root-user <值> --minio-root-password <值> --polaris-root-secret <值>]   # 自己指定某组件新密码（只改给出的组件）
  # <值> 是占位符，换成真实值直接写（不加尖括号不加引号），改几个写几个。例：
  #   cd docker && sudo bash rotate-credentials.sh --apply --db-password MyDbPass_2026 --redis-password MyRedisPass_2026

更新版本:
  # 解压新包后，先保留上一版改过的 docker/.env（尤其 DB_PASSWORD / ENCRYPTION_KEY），再 update
  sudo bash deploy.sh update     # 重新导入 images.tar + 重启

注意事项:
  - 目标服务器必须是 ARM64 架构 (aarch64)
  - DB_PASSWORD / REDIS_PASSWORD / MinIO 凭据只在数据卷【首次初始化】时生效，如要自定义，请在首次安装前改好
  - 安装后自己指定某组件密码: cd docker && sudo bash rotate-credentials.sh --apply --db-password <值> --redis-password <值> --minio-root-user <值> --minio-root-password <值> --polaris-root-secret <值>（只改给出的组件，其余不动）
  - JWT_SECRET / MCP_API_KEY 可随时修改（改 JWT 会使已登录用户重新登录）
  - ENCRYPTION_KEY 生产必填且一旦设定不可更改，升级/重装（保留数据卷）时须保留原值、每环境独立、离线备份；删库重装才需重新 openssl rand -base64 32 生成
  - images.tar 包含所有镜像（自建 + 公共），部署无需外网
  - 数据卷默认总是保留（install/update/restart 都不会清数据）；只有 uninstall（不带 --keep-data）才会删除数据卷
README_EOF

# 打包并压缩。优先 pigz（多核并行，产物为标准 .gz，目标端普通 gzip 即可解压），无 pigz 回退 gzip。
COMPRESS_PROG="gzip"
if command -v pigz >/dev/null 2>&1; then
    COMPRESS_PROG="pigz"
fi

# 在 Linux 文件系统（/tmp）上完成压缩/校验/哈希，避免在 /mnt/*（9P）上「写后立即读回」大文件。
WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/ontomind-pkg-XXXXXX")"
KEEP_WORK_DIR=0
cleanup_work_dir() {
    if [ "${KEEP_WORK_DIR}" = "1" ]; then
        echo "  （已保留临时目录 ${WORK_DIR}，可手工取回压缩包，无需重新打包）"
    else
        rm -rf "${WORK_DIR}"
    fi
}
trap cleanup_work_dir EXIT

echo ""
echo "压缩部署包（${COMPRESS_PROG}）..."

# 清理可能存在的旧文件
rm -f "${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz" "${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz.sha256"

cd "$WORK_DIR"
if ! tar --use-compress-program="${COMPRESS_PROG}" -C "${OUTPUT_DIR}" -cf "${PACKAGE_NAME}.tar.gz" "${PACKAGE_NAME}"; then
    echo "错误: 压缩失败"
    exit 1
fi
PACKAGE_SIZE=$(du -sh "${PACKAGE_NAME}.tar.gz" | cut -f1)

# 完整性校验：只验 gzip 流 CRC（pigz -t 多核并行），不再 tar -tzf 全量解压列目录
echo "验证压缩包完整性..."
if ! ${COMPRESS_PROG} -t "${PACKAGE_NAME}.tar.gz" > /dev/null 2>&1; then
    echo "错误: 压缩包完整性校验失败"
    exit 1
fi
echo "  ✓ 压缩包完整性校验通过"

# SHA256（在 Linux 文件系统上，速度快）
echo "生成 SHA256 校验文件..."
sha256sum "${PACKAGE_NAME}.tar.gz" > "${PACKAGE_NAME}.tar.gz.sha256"
echo "  ✓ SHA256: $(cut -d' ' -f1 "${PACKAGE_NAME}.tar.gz.sha256")"

# 拷贝回输出目录（9P 上分块同步写，失败退回 Windows 侧拷贝）
echo "拷贝部署包到输出目录..."
if ! copy_large_to_output_with_fallback "${PACKAGE_NAME}.tar.gz" "${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz"; then
    rm -f "${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz"
    KEEP_WORK_DIR=1
    echo "错误: 拷贝部署包到输出目录失败（输出目录可能磁盘空间不足或 9P 内存受限）" >&2
    echo "  压缩包已生成，保留在: ${WORK_DIR}/${PACKAGE_NAME}.tar.gz" >&2
    if [ -n "${WSL_DISTRO_NAME:-}" ] && command -v wslpath >/dev/null 2>&1; then
        win_src=$(wslpath -w "${WORK_DIR}/${PACKAGE_NAME}.tar.gz" 2>/dev/null || true)
        [ -n "$win_src" ] && echo "  也可以直接从 Windows 侧拷贝: ${win_src}" >&2
    fi
    exit 1
fi
cp "${PACKAGE_NAME}.tar.gz.sha256" "${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz.sha256"

# 清理旧版本，只保留当前打包
echo ""
echo "清理旧部署包..."
find "${OUTPUT_DIR}" -maxdepth 1 -type d -name "ontomind-deploy-arm64-*" ! -name "${PACKAGE_NAME}" -exec rm -rf {} + 2>/dev/null || true
find "${OUTPUT_DIR}" -maxdepth 1 -type f -name "ontomind-deploy-arm64-*.tar.gz*" ! -name "${PACKAGE_NAME}.tar.gz*" -delete 2>/dev/null || true
echo "  ✓ 已清理旧版本"

echo ""
echo "=== 导出完成 ==="
echo "部署包: ${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz"
echo "大小: ${PACKAGE_SIZE}"
echo ""
echo "传输到目标 ARM64 服务器:"
echo "  scp ${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz ${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz.sha256 user@arm-server:/opt/"
echo ""
echo "在目标服务器上执行:"
echo "  cd /opt"
echo "  sha256sum -c ${PACKAGE_NAME}.tar.gz.sha256   # 校验完整性"
echo "  tar -xzf ${PACKAGE_NAME}.tar.gz"
echo "  cd ${PACKAGE_NAME}"
echo "  vi docker/.env   # 如需自定义密码/密钥再改（不改用默认值；安装后要改用 rotate-credentials.sh，见 README）"
echo "  sudo bash deploy.sh install"
