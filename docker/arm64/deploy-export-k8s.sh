#!/bin/bash
# =============================================================
# OntoMind ARM64 (aarch64) k8s 部署包导出脚本
# 与 docker/deploy-export-k8s.sh（amd64 k8s 包）并列，导出「k8s 分布式」arm64 部署包：
#   images.tar + 已处理好的 manifests + 一键 install.sh + README。
#
# 与 amd64 版的关键区别（自建镜像/公共镜像全走 arm64）：
#   - 自建镜像用 -arm64 标签（ontomind/*:latest-arm64）
#   - 公共镜像经 buildx 按平台拉取 arm64（docker pull --platform 在 containerd 下会被忽略）
#   - 输出到独立目录 ontomind-k8s-deploy-arm64（包名 ontomind-k8s-arm64-<ts>），
#     与 amd64 的 ontomind-k8s-deploy 分离，避免两架构包互相覆盖
#   - manifests 里 ontomind/*:latest 改写为 :latest-arm64
#
# 用法:
#   bash docker/arm64/deploy-export-k8s.sh [输出目录]                 # 离线包（镜像灌节点）
#   bash docker/arm64/deploy-export-k8s.sh --registry <url> [输出目录] # 私有仓库包
#
# 前置：先 bash docker/arm64/build.sh 构建 arm64 镜像（registry 模式需手动推送，
#       arm64 build.sh 暂未支持 --registry）。
# =============================================================

set -e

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

# ---------- 参数解析 ----------
REGISTRY=""
OUTPUT_ARG=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --registry)
            REGISTRY="${2:-}"; [ -n "$REGISTRY" ] || { echo "错误: --registry 需要 <url>"; exit 1; }
            shift 2 ;;
        --help|-h)
            sed -n '2,22p' "$0"; exit 0 ;;
        *)
            OUTPUT_ARG="$1"; shift ;;
    esac
done
REGISTRY="${REGISTRY%/}"

# ---------- 定位项目根 / docker 目录 / k8s 源 ----------
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"          # docker/arm64/
DOCKER_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"            # docker/
PROJECT_ROOT="$(cd "$DOCKER_DIR/.." && pwd)"          # 项目根

K8S_SRC="${PROJECT_ROOT}/deploy/k8s"
[ -d "$K8S_SRC" ] || { echo "错误: 找不到 deploy/k8s/ 目录"; exit 1; }
[ -f "${DOCKER_DIR}/docker-compose.yml" ] || { echo "错误: 找不到 docker/docker-compose.yml"; exit 1; }

# 默认输出到项目目录的 arm64 子目录（与 amd64 的 ontomind-k8s-deploy 分离）
DEFAULT_OUTPUT="${PROJECT_ROOT}/ontomind-k8s-deploy-arm64"
OUTPUT_DIR="${OUTPUT_ARG:-${DEFAULT_OUTPUT}}"
TIMESTAMP=$(date +%Y%m%d_%H%M%S)
PACKAGE_NAME="ontomind-k8s-arm64-${TIMESTAMP}"
PACKAGE_DIR="${OUTPUT_DIR}/${PACKAGE_NAME}"

MODE="offline"
[ -n "$REGISTRY" ] && MODE="registry"

echo "=== OntoMind ARM64 k8s 部署包导出 ==="
echo "项目根目录: ${PROJECT_ROOT}"
echo "输出目录:   ${OUTPUT_DIR}"
echo "分发模式:   ${MODE} $([ -n "$REGISTRY" ] && echo "→ ${REGISTRY}")"
echo ""

# ---------- 1. 目录结构 ----------
echo "[1/6] 创建目录结构..."
mkdir -p "${PACKAGE_DIR}/deploy/nginx"
mkdir -p "${PACKAGE_DIR}/deploy/minio"

# ---------- 2. 导出镜像（arm64） ----------
# 架构归一：docker inspect 的 Architecture 可能返回 aarch64 而非 arm64
arch_ok() { [ "$1" = "$2" ] || { [ "$2" = "arm64" ] && [ "$1" = "aarch64" ]; }; }
arch_of() { docker image inspect --format='{{.Architecture}}' "$1" 2>/dev/null || echo ""; }

EXPECTED_ARCH="arm64"
PREFIX="ontomind-public"
MIRRORS=(${MIRRORS:-docker.m.daocloud.io docker.1ms.run docker.1panel.live})

# 经 buildx 按平台拉取 arm64 并 --load 到目标 tag（no-op FROM 无需 QEMU）。
# `docker pull --platform` 在 containerd 快照存储下会忽略 --platform、复用 amd64 缓存，
# 导致 -arm64 tag 交叉污染；只有 buildx 的 BuildKit 能正确解析 --platform。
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

# 公共镜像（部署环境不联网，全部须预先导出为 arm64）
PUBLIC_IMAGES=(
    "postgres:16-alpine"
    "redis:7.4-alpine"
    "minio/minio:RELEASE.2025-09-07T16-13-09Z"
    "apache/polaris:1.5.0"
    "apache/polaris-admin-tool:1.5.0"
    "bitnami/kubectl:1.28"   # k8s 专属：failover 控制器镜像
)

# 自建镜像（必须已通过 docker/arm64/build.sh 构建为 :latest-arm64）
APP_IMAGES=(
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

if [ "$MODE" = "offline" ]; then
    echo "[2/6] 导出镜像（arm64，这可能需要几分钟）..."

    # 1) 自建镜像缺失即致命错误（先于公共镜像拉取，避免白拉基础镜像后失败）
    MISSING_APP=()
    for img in "${APP_IMAGES[@]}"; do
        if docker image inspect "$img" >/dev/null 2>&1; then
            echo "  ✓ 找到自建镜像: $img"
        else
            MISSING_APP+=("$img")
        fi
    done
    if [ ${#MISSING_APP[@]} -gt 0 ]; then
        echo ""
        echo "错误: 以下自建 arm64 镜像缺失，请先构建再导出："
        printf '  ✗ %s\n' "${MISSING_APP[@]}"
        echo "  构建命令: bash docker/arm64/build.sh"
        exit 1
    fi

    # 2) 源码新鲜度守卫（arm64 镜像须不早于其自身源码，含未提交改动）
    if [ "${ALLOW_STALE_IMAGES:-0}" != "1" ]; then
        declare -A IMG_SRC_DIRS=(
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
        declare -A IMG_SRC_EXCLUDES=(
            ["ontomind/agent:latest-arm64"]="ontomind-agent/lib/oxirs ontomind-agent/lib/oxirs-arm64 ontomind-agent/lib/build-cache ontomind-agent/Dockerfile.dots"
            ["ontomind/dots:latest-arm64"]="ontomind-agent/lib/oxirs ontomind-agent/lib/oxirs-arm64 ontomind-agent/lib/build-cache ontomind-agent/Dockerfile.agent"
            ["ontomind/notebook:latest-arm64"]="ontomind-notebook/jupyterhub"
        )
        echo "  源码新鲜度校验（各镜像须不早于其自身服务源码改动）..."
        STALE=()
        for img in "${APP_IMAGES[@]}"; do
            CREATED=$(docker image inspect "$img" --format '{{.Created}}' 2>/dev/null || echo "")
            [ -z "$CREATED" ] && continue
            IMG_EPOCH=$(date -d "$CREATED" +%s 2>/dev/null || echo "0")
            [ "$IMG_EPOCH" = "0" ] && continue
            EXCLUDE_SPECS=()
            for e in ${IMG_SRC_EXCLUDES[$img]:-}; do EXCLUDE_SPECS+=(":(exclude)$e"); done
            NEWEST=$(
                cd "$PROJECT_ROOT" && {
                    for d in ${IMG_SRC_DIRS[$img]:-}; do
                        git ls-files -z -- "$d" "${EXCLUDE_SPECS[@]}" 2>/dev/null
                        git ls-files --others --exclude-standard -z -- "$d" "${EXCLUDE_SPECS[@]}" 2>/dev/null
                    done
                } | xargs -0 -r stat -c '%Y' 2>/dev/null | sort -rn | head -1
            )
            [ -z "$NEWEST" ] && NEWEST=$(
                cd "$PROJECT_ROOT" && {
                    git ls-files -z 2>/dev/null
                    git ls-files --others --exclude-standard -z 2>/dev/null
                } | xargs -0 -r stat -c '%Y' 2>/dev/null | sort -rn | head -1
            )
            if [ -n "$NEWEST" ] && [ "$IMG_EPOCH" -lt "$NEWEST" ]; then
                STALE+=("$img")
            fi
        done
        if [ ${#STALE[@]} -gt 0 ]; then
            echo ""
            echo "错误: 以下自建镜像比其自身服务源码更旧（改完代码忘记重新 build.sh）："
            printf '  ✗ %s\n' "${STALE[@]}"
            echo "  请先重新构建再导出: bash docker/arm64/build.sh"
            echo "  确认无误仍要强制导出，可设 ALLOW_STALE_IMAGES=1 重新运行。"
            exit 1
        fi
        echo "  ✓ 所有自建镜像均不早于其自身源码改动"
    fi

    # 3) 恢复 arm64 公共镜像（优先预拉取持久化 tag，避免交叉污染）
    echo "  恢复 arm64 公共镜像..."
    for img in "${PUBLIC_IMAGES[@]}"; do
        base="${img##*/}"                                # kubectl:1.28
        cached="${PREFIX}/${base}-${EXPECTED_ARCH}"      # ontomind-public/kubectl:1.28-arm64
        if arch_ok "$(arch_of "$cached")" "${EXPECTED_ARCH}"; then
            echo "    ✓ 使用预拉取: $cached -> $img"
            docker tag "$cached" "$img"
        else
            echo "    预拉取不存在/被污染 ($cached)，经镜像源 ${MIRRORS[0]}（回退 ${MIRRORS[*]:1}）拉取 $img (linux/${EXPECTED_ARCH})..."
            docker rmi "$cached" >/dev/null 2>&1 || true
            if ! pull_arm64 "$img" "$cached"; then
                echo "错误: 无法拉取 $img (linux/${EXPECTED_ARCH})，所有镜像源均失败"
                echo "  提示: 可先运行 bash docker/arm64/pull-public-images.sh 预拉取（便于离线单独重试）"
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

    # 4) 清理悬空镜像（不动 BuildKit 构建缓存）
    docker image prune -f --filter "until=1h" 2>/dev/null | tail -1 | sed 's/^/    /' || true

    # 5) 收集可导出镜像（自建 + 公共）
    EXPORT_IMAGES=()
    for img in "${APP_IMAGES[@]}" "${PUBLIC_IMAGES[@]}"; do
        if docker image inspect "$img" >/dev/null 2>&1; then
            EXPORT_IMAGES+=("$img")
        else
            echo "  ✗ 镜像不存在，跳过: $img"
        fi
    done
    if [ ${#EXPORT_IMAGES[@]} -eq 0 ]; then
        echo "错误: 没有找到任何 arm64 镜像，请先执行 bash docker/arm64/build.sh"
        exit 1
    fi

    # 6) 大小回归守卫（arm64 体积与 amd64 不同，勿照搬 x86 阈值）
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
                echo "  ⚠ $img: $((IMG_SIZE / 1024 / 1024))MB > 阈值 $((LIMIT / 1024 / 1024))MB — 请检查是否有意外打包的过程产物"
                SIZE_WARNING=1
            else
                echo "  ✓ $img: $((IMG_SIZE / 1024 / 1024))MB (阈值 $((LIMIT / 1024 / 1024))MB)"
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

    # 7) 导出镜像（docker save 多镜像模式，共享层自动去重）
    FINAL_TAR="${PACKAGE_DIR}/images.tar"
    :> "$FINAL_TAR"
    if grep -qi microsoft /proc/version 2>/dev/null; then
        echo "  (检测到 WSL 环境，使用 /tmp 作为临时目录)"
        TMP_DIR="/tmp/ontomind-export-${TIMESTAMP}"
    else
        TMP_DIR="${PACKAGE_DIR}/.tmp-export-${TIMESTAMP}"
    fi
    mkdir -p "$TMP_DIR"
    SAVE_DOCKER="docker"
    # 关键：docker save 直接写 ${PACKAGE_DIR}/images.tar（WSL 下即 /mnt/d/... 9P）会因大文件
    # 流式写 9P 而报 "cannot allocate memory"。先写本地 ext4（WSL 下 /tmp），成功后单次顺序
    # mv 回 /mnt/*，避开 9P 大文件写 OOM。
    SAVE_TAR="${TMP_DIR}/images.tar"
    TOTAL=${#EXPORT_IMAGES[@]}
    SAVE_LOG="${TMP_DIR}/save.log"

    echo "  导出 ${TOTAL} 个镜像（docker save 多镜像模式）..."
    # docker save 多镜像模式是唯一能产出正确多镜像 tar 的方式。旧版「并行 save + tar -A/cat
    # 合并」已删除：tar -A 只是字节级拼接、等价于 cat，docker load 读到首个归档结束标记即停、
    # 只载入第一个镜像，会静默产出缺镜像的坏包直到目标机 verify 才报错。失败就响亮失败。
    if ${SAVE_DOCKER} save -o "$SAVE_TAR" "${EXPORT_IMAGES[@]}" 2>"$SAVE_LOG"; then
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
        exit 1
    fi
    rm -rf "$TMP_DIR"
    if [ ! -f "$FINAL_TAR" ] || [ ! -s "$FINAL_TAR" ]; then
        echo "错误: 镜像文件未创建成功"
        exit 1
    fi
    IMAGE_SIZE=$(du -sh "${FINAL_TAR}" 2>/dev/null | cut -f1)
    echo "  镜像包大小: ${IMAGE_SIZE:-未知}"
else
    echo "[2/6] 跳过镜像导出（registry 模式：镜像从仓库拉取，请确认已手动推送 arm64 镜像到 ${REGISTRY}，arm64 build.sh 暂未支持 --registry）"
fi

# 2b. 恢复宿主机架构（amd64）公共镜像 + 基础镜像 tag
# arm64 导出会覆盖 postgres:16-alpine 等公共镜像 plain tag 为 arm64；build.sh 亦可能把基础镜像
# plain tag 残留为 arm64。这里统一切回 amd64 缓存，避免下次 x86 构建/启动拿到错误架构。
echo ""
echo "  [2b] 恢复 amd64 公共镜像 + 基础镜像 tag（避免影响 x86 构建）..."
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
if [ -f "$DOCKER_DIR/arm64/pull-build-images.sh" ]; then
    bash "$DOCKER_DIR/arm64/pull-build-images.sh" --restore-amd64 2>/dev/null || true
else
    echo "  ⚠ 未找到 arm64/pull-build-images.sh，跳过基础镜像恢复"
fi
echo ""

# ---------- 3. 复制 manifests 并改写 ----------
echo "[3/6] 复制 k8s manifests 并按 ${MODE} 模式改写..."
cp "${K8S_SRC}"/*.yaml "${PACKAGE_DIR}/deploy/"
cp "${K8S_SRC}"/failover.sh "${PACKAGE_DIR}/deploy/"
cp "${K8S_SRC}"/restore.sh  "${PACKAGE_DIR}/deploy/"
cp "${K8S_SRC}"/upgrade.sh  "${PACKAGE_DIR}/deploy/"
cp -r "${K8S_SRC}"/minio/. "${PACKAGE_DIR}/deploy/minio/" 2>/dev/null || true
cp "${DOCKER_DIR}/nginx/web.conf"     "${PACKAGE_DIR}/deploy/nginx/"
cp "${DOCKER_DIR}/nginx/gateway.conf" "${PACKAGE_DIR}/deploy/nginx/"

# ① arm64 专属：自建镜像标签 :latest -> :latest-arm64（公共镜像 postgres/redis/... 不受影响）
find "${PACKAGE_DIR}/deploy" -name '*.yaml' -exec sed -i 's#\(image: ontomind/[^ ]*\):latest#\1:latest-arm64#g' {} +
# notebook 镜像经 env 变量传给 KubeSpawner，非 image: 字段，单独改写
sed -i 's#value: "ontomind/notebook:latest"#value: "ontomind/notebook:latest-arm64"#' "${PACKAGE_DIR}/deploy/76-jupyterhub.yaml"

if [ "$MODE" = "registry" ]; then
    # ② 自建镜像名改写：image: ontomind/xxx:latest-arm64 -> image: <registry>/ontomind/xxx:latest-arm64
    find "${PACKAGE_DIR}/deploy" -name '*.yaml' -exec sed -i "s#image: ontomind/#image: ${REGISTRY}/ontomind/#g" {} +
    sed -i "s#value: \"ontomind/notebook:latest-arm64\"#value: \"${REGISTRY}/ontomind/notebook:latest-arm64\"#" "${PACKAGE_DIR}/deploy/76-jupyterhub.yaml"
    # ③ notebook 用户 pod 改为从仓库拉取（离线包保持 Never）
    sed -i 's/value: "Never"/value: "Always"/' "${PACKAGE_DIR}/deploy/76-jupyterhub.yaml"
    # ④ notebook 用户 pod 拉私有仓库镜像的凭据 Secret 名（离线包留空）
    sed -i '/- name: ONTOMIND_NOTEBOOK_PULL_SECRET/{n;s/value: ""/value: "registry-secret"/;}' "${PACKAGE_DIR}/deploy/76-jupyterhub.yaml"
    # ⑤ registry-secret 的仓库地址改写（凭据留 CHANGE_ME，安装时填）
    sed -i "s#CHANGE_ME_REGISTRY#${REGISTRY}#g" "${PACKAGE_DIR}/deploy/01-secrets.example.yaml"
else
    # 离线包：自建镜像 imagePullPolicy Always -> IfNotPresent（公共镜像本就是 IfNotPresent，不受影响）
    find "${PACKAGE_DIR}/deploy" -name '*.yaml' -exec sed -i 's/imagePullPolicy: Always/imagePullPolicy: IfNotPresent/g' {} +
fi

# 记录分发模式，install.sh 据此决定是否挂拉取凭据
echo "$MODE" > "${PACKAGE_DIR}/deploy/EXPORT_MODE"

# ---------- 4. 生成 install.sh ----------
echo "[4/6] 生成 install.sh..."
cat > "${PACKAGE_DIR}/install.sh" << 'INSTALL_EOF'
#!/bin/bash
# =============================================================
# OntoMind k8s 安装脚本（在能访问目标集群的机器上执行）
# 用法: bash install.sh
# 首次运行会生成 deploy/01-secrets.yaml，请先编辑 CHANGE_ME_* 再重跑。
# =============================================================
set -e
NS=ontomind
DIR="$(cd "$(dirname "$0")" && pwd)"
DEPLOY="$DIR/deploy"

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'
info(){ echo -e "${GREEN}[INFO]${NC} $*"; }
warn(){ echo -e "${YELLOW}[WARN]${NC} $*"; }
error(){ echo -e "${RED}[ERROR]${NC} $*"; exit 1; }

# server 内存上限：默认按节点 allocatable 自动推导（只替换随包默认 28Gi，已手工改过则不覆盖）。
# 覆盖方式：SERVER_MEM_LIMIT=28Gi bash install.sh；多节点可用 SERVER_NODE=<节点名> 指定节点。
SERVER_YAML="$DEPLOY/50-server.yaml"
RENDERED_TMP=""
cleanup_tmp(){ if [ -n "$RENDERED_TMP" ]; then rm -f "$RENDERED_TMP"; fi; }
trap cleanup_tmp EXIT

MODE="offline"
[ -f "$DEPLOY/EXPORT_MODE" ] && MODE="$(head -1 "$DEPLOY/EXPORT_MODE")"

# 1) 前置检查
command -v kubectl >/dev/null 2>&1 || error "未找到 kubectl，请先安装并配置 kubeconfig"
kubectl cluster-info >/dev/null 2>&1 || error "无法连接 k8s 集群"

# 2) 前置依赖告警（不阻断，只提醒）
kubectl get crd clusters.postgresql.cnpg.io >/dev/null 2>&1 && info "✓ CloudNativePG 已安装" \
    || warn "⚠ 未检测到 CloudNativePG（postgres 起不来），先: kubectl apply -f cnpg-1.x.y.yaml"
kubectl get crd tenants.minio.min.io >/dev/null 2>&1 && info "✓ MinIO Operator 已安装" \
    || warn "⚠ 未检测到 MinIO Operator（需预建 ontomind-files / ontomind-backups 桶，参考 deploy/minio/tenant.yaml）"

# 3) 敏感配置：首次生成、后续校验
if [ ! -f "$DEPLOY/01-secrets.yaml" ]; then
    cp "$DEPLOY/01-secrets.example.yaml" "$DEPLOY/01-secrets.yaml"
    warn "已生成 deploy/01-secrets.yaml，请编辑把 CHANGE_ME_* 全部改成真实值后重跑本脚本"
    warn "填写方法：值写在双引号内、引号保留，例如 SPRING_DATASOURCE_PASSWORD: \"CHANGE_ME_DB_PASSWORD\" 改成 \"MyDb@123\""
    exit 0
fi
if grep -q 'CHANGE_ME_' "$DEPLOY/01-secrets.yaml"; then
    error "deploy/01-secrets.yaml 仍含 CHANGE_ME_ 占位符，请编辑后再重跑"
fi

info "=== OntoMind k8s 安装开始（模式: ${MODE}）==="

# 4) 基础资源
kubectl apply -f "$DEPLOY/00-namespace.yaml"
kubectl apply -f "$DEPLOY/01-secrets.yaml" -n "$NS"
kubectl apply -f "$DEPLOY/01-configmap.yaml" -n "$NS"
kubectl apply -f "$DEPLOY/02-storage.yaml" -n "$NS"

# 5) nginx 配置 ConfigMap（幂等）
kubectl create configmap web-conf     --from-file="$DEPLOY/nginx/web.conf"     -n "$NS" --dry-run=client -o yaml | kubectl apply -f -
kubectl create configmap gateway-conf --from-file="$DEPLOY/nginx/gateway.conf" -n "$NS" --dry-run=client -o yaml | kubectl apply -f -

# 6) 私有仓库拉取凭据（仅 registry 包）
if [ "$MODE" = "registry" ]; then
    info "给 default / jupyterhub ServiceAccount 挂 registry-secret 拉取凭据..."
    kubectl patch serviceaccount default    -n "$NS" -p '{"imagePullSecrets":[{"name":"registry-secret"}]}' || true
    kubectl patch serviceaccount jupyterhub -n "$NS" -p '{"imagePullSecrets":[{"name":"registry-secret"}]}' || true
fi

# 7) 基础设施：PG → Redis → OxiRS → Polaris
kubectl apply -f "$DEPLOY/10-postgres.yaml" -n "$NS"
kubectl apply -f "$DEPLOY/20-redis.yaml" -n "$NS"
kubectl apply -f "$DEPLOY/30-oxirs.yaml" -n "$NS"
kubectl apply -f "$DEPLOY/40-polaris.yaml" -n "$NS"

# 8) 应用层
# ---- server 内存上限自动适配 ----
# k8s 内存量（Ki/Mi/Gi/…）→ Mi
k8s_mem_to_mi() {
    local v="$1"
    case "$v" in
        *Ki) echo $(( ${v%Ki} / 1024 ));;
        *Mi) echo $(( ${v%Mi} ));;
        *Gi) echo $(( ${v%Gi} * 1024 ));;
        *Ti) echo $(( ${v%Ti} * 1024 * 1024 ));;
        *K)  echo $(( ${v%K} * 1000 / 1048576 ));;
        *M)  echo $(( ${v%M} * 1000000 / 1048576 ));;
        *G)  echo $(( ${v%G} * 1000000000 / 1048576 ));;
        *)   echo $(( v / 1048576 ));;
    esac
}

# 计算并渲染 50-server.yaml（不改原文件）：显式 SERVER_MEM_LIMIT 优先；否则取指定节点
# （SERVER_NODE）或 Ready 节点中最小的 allocatable.memory − 4Gi（≤8Gi 取 75%）。
# 与单机包同一口径：64G→约 60G、32G→约 28G；多节点按最小节点是为了 pod 落在任一节点都不会超卖。
resolve_server_mem_limit() {
    local yaml="$DEPLOY/50-server.yaml"
    local node_count=0 total_mi=0 limit_mi=0 node_mem="" mi=0 name="" taints=""
    local explicit_limit=""
    [ -f "$yaml" ] || return 0

    explicit_limit="${SERVER_MEM_LIMIT//[[:space:]]/}"
    if [ -n "$explicit_limit" ] && [ "$explicit_limit" != "auto" ] && [ "$explicit_limit" != "AUTO" ]; then
        case "$explicit_limit" in
            *[!0-9KMGTPEi]*) error "SERVER_MEM_LIMIT 格式不支持: $explicit_limit（示例 28Gi / 28672Mi）";;
        esac
        case "$explicit_limit" in
            *[0-9]) error "SERVER_MEM_LIMIT 缺少单位: $explicit_limit（Kubernetes 无单位按字节计），请写成 28Gi / 28672Mi";;
        esac
        RENDERED_TMP="$(mktemp)"
        sed -E "s/limits: \{ memory: [^}]+ \}/limits: { memory: ${explicit_limit} }/g" "$yaml" > "$RENDERED_TMP"
        grep -Fq "limits: { memory: ${explicit_limit} }" "$RENDERED_TMP" \
            || warn "50-server.yaml 未找到可替换的 limits 行，SERVER_MEM_LIMIT 可能未生效"
        SERVER_YAML="$RENDERED_TMP"
        info "server 内存上限使用显式配置: ${explicit_limit}"
        return 0
    fi

    grep -q 'limits: { memory: 28Gi }' "$yaml" || {
        info "server 内存上限已是自定义值（非随包默认 28Gi），跳过自动设置"
        return 0
    }

    if [ -n "${SERVER_NODE:-}" ]; then
        node_mem=$(kubectl get node "$SERVER_NODE" -o jsonpath='{.status.allocatable.memory}' 2>/dev/null || true)
        if [ -z "$node_mem" ]; then
            warn "读不到节点 $SERVER_NODE 的 allocatable 内存，保持默认 28Gi"
            return 0
        fi
        total_mi=$(k8s_mem_to_mi "$node_mem")
        info "按指定节点 $SERVER_NODE 的 allocatable 内存（${node_mem}）设置 server 上限"
    else
        while read -r name; do
            [ -n "$name" ] || continue
            # 跳过带 NoSchedule/NoExecute 污点的节点（server 无 toleration，调度不到这些节点）
            taints=$(kubectl get node "$name" -o jsonpath='{range .spec.taints[*]}{.effect}{"\n"}{end}' 2>/dev/null || true)
            case "$taints" in
                *NoSchedule*|*NoExecute*) continue;;
            esac
            node_count=$((node_count + 1))
            node_mem=$(kubectl get node "$name" -o jsonpath='{.status.allocatable.memory}' 2>/dev/null || true)
            if [ -z "$node_mem" ]; then continue; fi
            mi=$(k8s_mem_to_mi "$node_mem")
            if [ "$total_mi" -eq 0 ] || [ "$mi" -lt "$total_mi" ]; then
                total_mi=$mi
            fi
        done < <(kubectl get nodes --no-headers 2>/dev/null | awk '$2=="Ready"{print $1}')
    fi
    if [ "$total_mi" -le 0 ]; then
        warn "未读取到可调度节点（Ready 且无 NoSchedule/NoExecute 污点）的 allocatable 内存，保持默认 28Gi"
        return 0
    fi

    if [ "$total_mi" -gt 8192 ]; then
        limit_mi=$((total_mi - 4096))
    else
        limit_mi=$((total_mi * 3 / 4))
    fi
    RENDERED_TMP="$(mktemp)"
    sed -E "s/limits: \{ memory: 28Gi \}/limits: { memory: ${limit_mi}Mi }/g" "$yaml" > "$RENDERED_TMP"
    SERVER_YAML="$RENDERED_TMP"
    info "按节点 allocatable 内存 ${total_mi}Mi 自动设置 server 内存上限 ${limit_mi}Mi（预留 4096Mi）；如需固定: SERVER_MEM_LIMIT=<size> bash install.sh"
    if [ "$node_count" -gt 1 ]; then
        warn "检测到 ${node_count} 个 Ready 节点，已按其中最小的节点计算；若 server 固定跑某节点，请用 SERVER_NODE=<节点名>"
    fi
    return 0
}

resolve_server_mem_limit
kubectl apply -f "$SERVER_YAML" -n "$NS"
kubectl apply -f "$DEPLOY/60-failover.yaml" -n "$NS"
kubectl apply -f "$DEPLOY/70-agent.yaml" -f "$DEPLOY/71-dots.yaml" -n "$NS"
kubectl apply -f "$DEPLOY/72-mcp.yaml" -f "$DEPLOY/73-mcp-syncer.yaml" -n "$NS"
kubectl apply -f "$DEPLOY/74-ray.yaml" -f "$DEPLOY/74-ray-scheduler.yaml" -f "$DEPLOY/75-notebook.yaml" -f "$DEPLOY/76-jupyterhub.yaml" -n "$NS"
kubectl apply -f "$DEPLOY/80-web.yaml" -f "$DEPLOY/81-gateway.yaml" -n "$NS"
kubectl apply -f "$DEPLOY/90-ingress.yaml" -n "$NS"

# 9) 等待就绪 + 一次性初始化 Job
info "等待 server 就绪 + 初始化 Job（幂等，可重跑）..."
kubectl wait --for=condition=Ready pod -l app=server,active=true -n "$NS" --timeout=600s \
    || warn "server 未在 600s 内就绪，请检查: kubectl get pods -n $NS"
kubectl wait --for=condition=Complete job/postgres-init -n "$NS" --timeout=300s \
    || warn "postgres-init 未完成"
kubectl wait --for=condition=Complete job/polaris-bootstrap -n "$NS" --timeout=300s \
    || warn "polaris-bootstrap 未完成"

# 10) 就绪摘要（非阻断）：尽早暴露镜像未导入(ImagePullBackOff) / 密钥错误(CrashLoopBackOff)
sleep 10
if kubectl -n "$NS" get pods --no-headers 2>/dev/null | grep -vE "Running|Completed" >/dev/null 2>&1; then
    warn "以下 pod 未 Running/Completed，常见原因：镜像未导入(ImagePullBackOff) / 密钥错误(CrashLoopBackOff)"
    kubectl -n "$NS" get pods 2>/dev/null | grep -vE "Running|Completed" || true
else
    info "✓ 全部 pod 已 Running/Completed"
fi

info "=== 安装完成 ==="
info "查看状态:   kubectl get pods -n $NS"
info "手动切主:   NS=$NS bash $DEPLOY/failover.sh   （自动切换由 server-failover 控制器负责）"
INSTALL_EOF
chmod +x "${PACKAGE_DIR}/install.sh" 2>/dev/null || true

# ---------- 5. 生成 VERSION + README ----------
echo "[5/6] 生成 VERSION + README..."
cat > "${PACKAGE_DIR}/VERSION" <<EOF
build_time=$(date '+%Y-%m-%d %H:%M:%S')
git_sha=$(git rev-parse --short HEAD 2>/dev/null || echo unknown)
arch=arm64
mode=${MODE}
registry=${REGISTRY:-<无，离线>}
EOF

cat > "${PACKAGE_DIR}/README.txt" << 'README_EOF'
=============================================================
  OntoMind ARM64 k8s 部署包
=============================================================

目录结构:
  install.sh         - k8s 一键安装脚本
  images.tar         - 镜像包（仅 offline 包；registry 包不含，镜像从仓库拉取）
  deploy/            - 已处理好的 k8s manifests（镜像名/拉取策略已按分发模式改写）
    *.yaml           - CNPG / Redis / Polaris / server 主备 / agent / mcp / ... / ingress
    01-secrets.example.yaml - 敏感配置模板（首次安装自动复制为 01-secrets.yaml）
    nginx/           - web.conf / gateway.conf（install.sh 自动生成 ConfigMap）
    minio/           - MinIO Tenant 参考清单（MinIO Operator 为前置依赖）
    failover.sh      - server 主备手动切主
    restore.sh       - 离线数据恢复（停应用服务 → 恢复 → 起服务）
    upgrade.sh       - 升级（滚动重启 ontomind/* 应用镜像）
  VERSION            - 本包构建信息（时间 / git / 分发模式）

部署前置（集群级，install.sh 只告警不安装）:
  1. CloudNativePG:  kubectl apply -f cnpg-1.x.y.yaml
  2. MinIO Operator + Tenant（预建 ontomind-files / ontomind-backups 桶）
  3. 存储类：longhorn/块存储（TDB2/PG/Redis RWO）+ nfs-client（notebooks RWX）

安装步骤（在能访问集群的机器上）:
  1. 解压:  tar -xzf ontomind-k8s-arm64-*.tar.gz && cd ontomind-k8s-arm64-*
  2. 首跑:  bash install.sh        # 生成 deploy/01-secrets.yaml 后退出
  3. 填密:  vi deploy/01-secrets.yaml   # 改掉所有 CHANGE_ME_*（值保留在双引号内、引号保留）
     例: SPRING_DATASOURCE_PASSWORD: "CHANGE_ME_DB_PASSWORD"  →  SPRING_DATASOURCE_PASSWORD: "MyDb@123"
  4. 安装:  bash install.sh        # 应用全部 manifests 并等待初始化
  5. 验证:  kubectl get pods -n ontomind

升级（新版本发布后）:
  1. 推新镜像（registry 包）或导入各节点（offline 包）
  2. 应用新配置（如有 ConfigMap/Secret/环境变量变更）:  bash install.sh
  3. 滚动重启拉新镜像:  bash deploy/upgrade.sh

分发模式说明:
  - registry 包：镜像名已改写为私有仓库；部署前需手动推送 arm64 镜像到仓库
    （arm64 build.sh 暂未支持 --registry，需 docker tag + docker push 逐镜像推送）；
    install.sh 会自动给 default/jupyterhub SA 挂 registry-secret。
    registry-secret 的账号密码在 01-secrets.yaml 里填（或用 kubectl create secret
    docker-registry registry-secret --docker-server=<url> --docker-username=... --docker-password=...）。
  - offline 包：镜像全在 images.tar，需先导入各节点容器运行时再安装：
      # containerd:  ctr -n k8s.io images import images.tar
      # docker:      docker load -i images.tar
    manifests 的 imagePullPolicy 已改为 IfNotPresent。

已知局限（详见 deploy/k8s/README.md「已知局限」）:
  - JupyterHub KubeSpawner 未在真实集群验证（RWX uid 1000 写权限 / root-squash 需核对）。
  - 主备切主 / restore.sh / upgrade.sh / Sentinel 均未在真实集群验证。
README_EOF

# ---------- 6. 压缩 + 校验 + 回拷 ----------
echo "[6/6] 压缩部署包..."
COMPRESS_PROG="gzip"
if command -v pigz >/dev/null 2>&1; then COMPRESS_PROG="pigz"; fi

WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/ontomind-k8s-pkg-XXXXXX")"
KEEP_WORK_DIR=0
cleanup_work_dir() {
    if [ "${KEEP_WORK_DIR}" = "1" ]; then
        echo "  （已保留临时目录 ${WORK_DIR}，可手工取回压缩包，无需重新打包）"
    else
        rm -rf "${WORK_DIR}"
    fi
}
trap cleanup_work_dir EXIT

rm -f "${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz" "${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz.sha256"

cd "$WORK_DIR"
if ! tar --use-compress-program="${COMPRESS_PROG}" -C "${OUTPUT_DIR}" -cf "${PACKAGE_NAME}.tar.gz" "${PACKAGE_NAME}"; then
    echo "错误: 压缩失败"; exit 1
fi
PACKAGE_SIZE=$(du -sh "${PACKAGE_NAME}.tar.gz" | cut -f1)

if ! ${COMPRESS_PROG} -t "${PACKAGE_NAME}.tar.gz" >/dev/null 2>&1; then
    echo "错误: 压缩包完整性校验失败"; exit 1
fi
sha256sum "${PACKAGE_NAME}.tar.gz" > "${PACKAGE_NAME}.tar.gz.sha256"
echo "  ✓ SHA256: $(cut -d' ' -f1 "${PACKAGE_NAME}.tar.gz.sha256")"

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

# 清理旧版本，只保留当前打包（目录 + tar.gz + sha256 一并清）。
# -mindepth 1 防删输出目录本身：输出目录名「ontomind-k8s-deploy-arm64」与包名「ontomind-k8s-arm64-*」
#   前缀不同本不撞，但保留守卫以杜绝同类 find 起点误匹配的坑（amd64 版曾因此删掉整个输出目录）。
echo ""
echo "清理旧部署包..."
find "${OUTPUT_DIR}" -mindepth 1 -maxdepth 1 -type d -name "ontomind-k8s-arm64-*" ! -name "${PACKAGE_NAME}" -exec rm -rf {} + 2>/dev/null || true
find "${OUTPUT_DIR}" -maxdepth 1 -type f -name "ontomind-k8s-arm64-*.tar.gz*" ! -name "${PACKAGE_NAME}.tar.gz*" -delete 2>/dev/null || true
echo "  ✓ 已清理旧版本"

echo ""
echo "=== 导出完成 ==="
echo "部署包: ${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz"
echo "校验文件: ${OUTPUT_DIR}/${PACKAGE_NAME}.tar.gz.sha256"
echo "大小: ${PACKAGE_SIZE}"
echo ""
echo "k8s 目标机安装:"
echo "  tar -xzf ${PACKAGE_NAME}.tar.gz && cd ${PACKAGE_NAME}"
echo "  bash install.sh"
