# =============================================================
# export-images-lib.sh — k8s 导出包的镜像导出库
# 被 docker/deploy-export-k8s.sh source（k8s 部署包）。
# 职责：镜像清单 + 源码新鲜度映射 + 大小阈值 + 公共镜像恢复 + 新鲜度/大小校验 + docker save。
#
# ⚠️ 与 docker/deploy-export.sh 内联的「镜像清单 / 新鲜度映射 / 大小阈值」保持一致：
#   两处改任一镜像清单（增删服务、改 Dockerfile COPY 源、调大小阈值）时须同步，否则两套包会漂移。
#   （暂未把 deploy-export.sh 改为 source 本文件，是为避免动到已长期稳定运行的 compose 导出链路。）
#
# 前置约定（由调用方在 source 前定义）：
#   PROJECT_ROOT  项目根目录（绝对路径）
#   DOCKER_DIR    docker/ 目录（绝对路径）
#   TIMESTAMP     时间戳（用于临时目录命名）
#   PACKAGE_DIR   本次导出包的暂存目录
# 本文件只放「数据 + 通用逻辑」，compose/k8s 各自的编排层逻辑留在各自脚本里。
# =============================================================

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

# ---------- 数据：镜像清单（新增服务 / 改 Dockerfile COPY 源时同步更新） ----------

# 自建镜像（必须已通过 build.sh 构建）。缺失即致命错误——否则公共镜像在恢复阶段会被自动 tag 进来，
# 脚本会静默导出「只有基础镜像、缺全部业务镜像」的坏包，直到目标机 verify 才报错（issue #29）。
APP_IMAGES=(
    "ontomind/server:latest"
    "ontomind/agent:latest"
    "ontomind/dots:latest"
    "ontomind/web:latest"
    "ontomind/oxirs:latest"
    "ontomind/notebook:latest"
    "ontomind/mcp:latest"
    "ontomind/ray:latest"
    "ontomind/jupyterhub:latest"
)

# 公共镜像（部署环境不联网，全部须预先导出）
PUBLIC_IMAGES=(
    "postgres:16-alpine"
    "redis:7.4-alpine"
    "minio/minio:RELEASE.2025-09-07T16-13-09Z"
    "apache/polaris:1.5.0"
    "apache/polaris-admin-tool:1.5.0"
)

# 完整镜像列表（自建 + 公共）
IMAGES=(
    "${APP_IMAGES[@]}"
    "${PUBLIC_IMAGES[@]}"
)

EXPECTED_ARCH="amd64"
PREFIX="ontomind-public"
# 国内直连 docker.io 大层会卡死，经镜像源代理（可用 MIRRORS 环境变量覆盖）。
# docker.m.daocloud.io 国内 CDN，library/*（postgres/redis 等）稳定快；
# docker.1ms.run 走海外 Cloudflare，间歇 connection reset/timeout，且不代理 minio/polaris 等非 library 命名空间；
# docker.1panel.live 专供 minio/minio、apache/polaris 等非 library 命名空间，但拒绝 library/*。
MIRRORS=(${MIRRORS:-docker.m.daocloud.io docker.1ms.run docker.1panel.live})

# 源码新鲜度守卫：每个自建镜像必须不早于「它自身服务源码」（含未提交改动）的最新修改时间，
# 否则说明该镜像是用旧代码构建的（改完代码忘记重新 build.sh），直接失败避免出「旧代码」包。
# 关键：按「镜像 → 源码目录」各自比对，而非拿全局最新源码时间去比所有镜像——
# 否则改一个服务会把其余未改动服务的镜像也误判为 stale（它们的构建时间天然早于全局最新文件）。
# 目录映射与 docker-compose.yml 各服务 build.context + Dockerfile 的 COPY 源一致（部分服务 context 为
# 项目根、会 COPY 到自身目录之外，如 frontend→ontomind-workshop、agent/dots→docs/hermes-skill）。
# 用 git ls-files（tracked + 未被忽略的 untracked）求各目录最新 mtime，天然排除 node_modules/target 等构建产物。
declare -A IMG_SRC_DIRS=(
    ["ontomind/server:latest"]="ontomind-server"
    ["ontomind/agent:latest"]="ontomind-agent docs/hermes-skill"
    ["ontomind/dots:latest"]="ontomind-agent docs/hermes-skill"
    ["ontomind/web:latest"]="ontomind-web ontomind-workshop"
    ["ontomind/oxirs:latest"]="docker/oxirs/Dockerfile.prebuilt ontomind-agent/lib/oxirs"
    ["ontomind/notebook:latest"]="ontomind-notebook"
    ["ontomind/mcp:latest"]="ontomind-mcp"
    ["ontomind/ray:latest"]="ontomind-ray"
    ["ontomind/jupyterhub:latest"]="ontomind-notebook/jupyterhub"
)

# 每个镜像可选的「排除目录」：这些目录虽位于 src_dirs 之下，但镜像并不 COPY。典型如
# agent/dots 通过 gRPC 调独立 oxirs 服务、不打包 lib/oxirs* 预编译二进制，也不打包
# lib/build-cache（jre/rmlmapper 供其他镜像用）。若不清除，每重建一次 oxirs 二进制就会
# 把 agent/dots 误判为 stale。排除用 git pathspec :(exclude) 在 ls-files 层直接过滤，
# 路径相对仓库根；oxirs 二进制改动的真正属主是 oxirs 镜像（见 IMG_SRC_DIRS 已并入）。
declare -A IMG_SRC_EXCLUDES=(
    # agent/dots 共用 ontomind-agent/ 源码目录，但各自 Dockerfile（Dockerfile.agent vs
    # Dockerfile.dots）只属于对应镜像：改 Dockerfile.agent 不该把 dots 判 stale，反之亦然。
    ["ontomind/agent:latest"]="ontomind-agent/lib/oxirs ontomind-agent/lib/oxirs-arm64 ontomind-agent/lib/build-cache ontomind-agent/Dockerfile.dots"
    ["ontomind/dots:latest"]="ontomind-agent/lib/oxirs ontomind-agent/lib/oxirs-arm64 ontomind-agent/lib/build-cache ontomind-agent/Dockerfile.agent"
    # notebook 镜像 build context 是 ontomind-notebook/ 整目录，但 jupyterhub/ 子目录属 jupyterhub
    # 镜像（独立 context），notebook Dockerfile 并不 COPY 它。不排除则改 jupyterhub_config.py 会把
    # notebook 误判为 stale。
    ["ontomind/notebook:latest"]="ontomind-notebook/jupyterhub"
)

# 镜像大小阈值（MB）：超过即告警（可能引入了意外过程产物）。修改 Dockerfile 后同步更新。
declare -A SIZE_LIMITS=(
    ["ontomind/server:latest"]=$((1550 * 1024 * 1024))
    ["ontomind/agent:latest"]=$((1600 * 1024 * 1024))
    ["ontomind/dots:latest"]=$((1600 * 1024 * 1024))
    ["ontomind/web:latest"]=$((180 * 1024 * 1024))
    ["ontomind/oxirs:latest"]=$((250 * 1024 * 1024))
    ["ontomind/notebook:latest"]=$((2100 * 1024 * 1024))
    ["ontomind/mcp:latest"]=$((620 * 1024 * 1024))
    ["ontomind/ray:latest"]=$((560 * 1024 * 1024))
    ["ontomind/jupyterhub:latest"]=$((800 * 1024 * 1024))
)

# ---------- 通用逻辑：完整镜像管线（缺检 → 新鲜度 → 公共恢复 → 大小 → save） ----------
# 导出完成后 EXPORT_IMAGES 全局数组 = 实际导出的镜像名（供调用方报告）。
# 参数 $1：目标 tar 路径。
export_build_images_tar() {
    local FINAL_TAR="$1"

    # 1) 自建镜像缺失即致命错误（fail-fast，先于公共镜像拉取，避免白拉基础镜像后再失败）
    local MISSING_APP=()
    local img
    for img in "${APP_IMAGES[@]}"; do
        if docker image inspect "$img" >/dev/null 2>&1; then
            echo "  ✓ 找到自建镜像: $img"
        else
            MISSING_APP+=("$img")
        fi
    done
    if [ ${#MISSING_APP[@]} -gt 0 ]; then
        echo ""
        echo "错误: 以下自建镜像缺失，请先构建再导出："
        printf '  ✗ %s\n' "${MISSING_APP[@]}"
        echo "  构建命令: bash docker/build.sh    （ARM64: bash docker/arm64/build.sh）"
        exit 1
    fi

    # 2) 源码新鲜度守卫
    if [ "${ALLOW_STALE_IMAGES:-0}" != "1" ]; then
        echo "  源码新鲜度校验（各镜像须不早于其自身服务源码改动）..."
        local STALE=()
        for img in "${APP_IMAGES[@]}"; do
            local src_dirs="${IMG_SRC_DIRS[$img]:-}"
            [ -z "$src_dirs" ] && continue
            local EXCLUDE_SPECS=()
            local e
            for e in ${IMG_SRC_EXCLUDES[$img]:-}; do
                EXCLUDE_SPECS+=(":(exclude)$e")
            done
            local newest_mtime
            newest_mtime=$(
                cd "$PROJECT_ROOT" && {
                    for d in $src_dirs; do
                        git ls-files -z -- "$d" "${EXCLUDE_SPECS[@]}" 2>/dev/null
                        git ls-files --others --exclude-standard -z -- "$d" "${EXCLUDE_SPECS[@]}" 2>/dev/null
                    done
                } | xargs -0 -r stat -c '%Y' 2>/dev/null | sort -rn | head -1
            )
            [ -z "$newest_mtime" ] && continue
            local CREATED IMG_EPOCH
            CREATED=$(docker image inspect "$img" --format '{{.Created}}' 2>/dev/null || echo "")
            [ -z "$CREATED" ] && continue
            IMG_EPOCH=$(date -d "$CREATED" +%s 2>/dev/null || echo "0")
            if [ "$IMG_EPOCH" -lt "$newest_mtime" ]; then
                STALE+=("$img")
            fi
        done
        if [ ${#STALE[@]} -gt 0 ]; then
            echo ""
            echo "错误: 以下自建镜像比其自身服务源码更旧（可能是用旧代码构建的，忘记重新构建）："
            printf '  ✗ %s\n' "${STALE[@]}"
            echo "  请先重新构建再导出: bash docker/build.sh"
            echo "  确认无误仍要强制导出，可设 ALLOW_STALE_IMAGES=1 重新运行。"
            exit 1
        fi
        echo "  ✓ 所有自建镜像均不早于其自身服务源码改动"
    fi

    # 3) 恢复 amd64 公共镜像（优先使用预拉取持久化 tag，避免交叉污染）
    echo "[恢复公共镜像] 恢复 amd64 公共镜像..."
    local base cached RESOLVED ARCH
    for img in "${PUBLIC_IMAGES[@]}"; do
        base="${img##*/}"                                  # postgres:16-alpine
        cached="${PREFIX}/${base}-${EXPECTED_ARCH}"        # ontomind-public/postgres:16-alpine-amd64
        if docker image inspect "$cached" >/dev/null 2>&1; then
            echo "  ✓ 使用预拉取: $cached -> $img"
            docker tag "$cached" "$img"
        else
            echo "  预拉取不存在 ($cached)，经镜像源拉取 $img (linux/${EXPECTED_ARCH})..."
            RESOLVED=""
            local m
            for m in "${MIRRORS[@]}"; do
                if docker pull --platform "linux/${EXPECTED_ARCH}" "${m}/${img}"; then
                    RESOLVED="${m}/${img}"
                    break
                fi
                echo "  ⚠ ${m} 无此镜像或拉取失败，尝试下一个源..."
            done
            if [ -z "$RESOLVED" ]; then
                echo "错误: 无法拉取 $img (linux/${EXPECTED_ARCH})，所有镜像源均失败"
                echo "  提示: 先运行 bash docker/pull-public-images.sh 预拉取以加速"
                exit 1
            fi
            docker tag "$RESOLVED" "$cached"
            docker tag "$RESOLVED" "$img"
        fi
        ARCH=$(docker image inspect --format='{{.Architecture}}' "$img" 2>/dev/null)
        if [ "$ARCH" != "${EXPECTED_ARCH}" ]; then
            echo "错误: $img 架构为 ${ARCH}，期望 ${EXPECTED_ARCH}，公共镜像交叉污染！"
            exit 1
        fi
        echo "    ✓ $img (${ARCH})"
    done
    echo ""

    # 4) 导出前只清理悬空镜像（不动 BuildKit 构建缓存，见原 deploy-export.sh 说明）
    echo "  清理悬空镜像..."
    docker image prune -f --filter "until=1h" 2>/dev/null | tail -1 | sed 's/^/    /' || true

    # 5) 收集实际可导出的镜像
    EXPORT_IMAGES=()
    for img in "${IMAGES[@]}"; do
        if docker image inspect "$img" >/dev/null 2>&1; then
            EXPORT_IMAGES+=("$img")
            echo "  ✓ 找到镜像: $img"
        else
            echo "  ✗ 镜像不存在，跳过: $img"
        fi
    done

    # 6) 大小回归守卫
    local SIZE_WARNING=0
    echo ""
    echo "  镜像大小校验..."
    for img in "${EXPORT_IMAGES[@]}"; do
        if [ -n "${SIZE_LIMITS[$img]:-}" ]; then
            local IMG_SIZE LIMIT IMG_SIZE_MB LIMIT_MB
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

    if [ ${#EXPORT_IMAGES[@]} -eq 0 ]; then
        echo "错误: 没有找到任何镜像，请先构建镜像"
        exit 1
    fi

    echo "  导出 ${#EXPORT_IMAGES[@]} 个镜像..."

    # 检测是否在 WSL 环境
    local IS_WSL=0
    if grep -qi microsoft /proc/version 2>/dev/null; then
        IS_WSL=1
    fi

    # 检查磁盘空间（至少需要 20GB 可用空间）
    local REQUIRED_SPACE_MB=20480 AVAILABLE_MB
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
    # ⚠️  docker save 输出的 tar 不能用 cat 拼接（每个 save 是完整归档，cat 后 load 只读第一个）。
    # 正确：docker save 多镜像模式一次导出（自动合并 manifest、共享层只存一次）。
    :> "$FINAL_TAR"
    local TMP_DIR
    if [ $IS_WSL -eq 1 ]; then
        echo "  (检测到 WSL 环境，使用 /tmp 作为临时目录)"
        TMP_DIR="/tmp/ontomind-export-${TIMESTAMP}"
    else
        TMP_DIR="${PACKAGE_DIR}/.tmp-export-${TIMESTAMP}"
    fi

    # gVisor 栈溢出（0xc00000fd）仅发生在 Docker Desktop 引擎；原生 WSL/Linux docker 引擎的
    # docker save 不经过 gVisor，多镜像模式直接导出即可。已移除 docker.exe 命名管道绕行。
    local SAVE_DOCKER="docker"
    mkdir -p "$TMP_DIR"
    # 关键：docker save 直接写 ${PACKAGE_DIR}/images.tar（WSL 下即 /mnt/d/... 9P）会因大文件
    # 流式写 9P 而报 "cannot allocate memory"。先写本地 ext4（WSL 下 /tmp），成功后单次顺序
    # mv 回 /mnt/*，避开 9P 大文件写 OOM。
    local SAVE_TAR="${TMP_DIR}/images.tar"
    local TOTAL=${#EXPORT_IMAGES[@]}
    local SAVE_LOG="${TMP_DIR}/save.log"

    echo "  导出 ${TOTAL} 个镜像（docker save 多镜像模式，共享层自动去重）..."
    # docker save 多镜像模式是唯一能产出正确多镜像 tar 的方式。旧版「并行 save + tar -A/cat
    # 合并」已删除：tar -A 只是字节级拼接、等价于 cat，docker load 读到首个归档结束标记即停、
    # 只载入第一个镜像，会静默产出缺镜像的坏包直到目标机 verify 才报错。失败就响亮失败。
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
        exit 1
    fi

    rm -rf "$TMP_DIR"

    if [ ! -f "$FINAL_TAR" ] || [ ! -s "$FINAL_TAR" ]; then
        echo "错误: 镜像文件未创建成功"
        exit 1
    fi
}
