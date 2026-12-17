#!/usr/bin/env bash
# =============================================================
# 预拉取 ARM64 构建所需的外部基础镜像（build base images）
#
# 背景（两条坑）：
#   1. Docker Desktop containerd 镜像存储下，`docker buildx build` 的 FROM
#      解析不走 daemon registry-mirrors，直连 docker.io 报 EOF；
#   2. 即便走镜像源，buildx 的 metadata 解析用 HEAD，对【未缓存的冷镜像】
#      会 EOF（镜像源上游拉不动 docker.io 冷镜像时）。
#
# 解法（daemon 侧拉取，绕开 CLI 直连 registry）：
#   - amd64 编译阶段镜像：经镜像源 hostname `docker pull <mirror>/<img>`（原生架构）
#   - arm64 运行时镜像：经 buildx `--platform linux/arm64 --load` 拉取（BuildKit 跑在
#     docker-desktop VM 内，既够得着镜像源 CDN、又正确解析 --platform），再 tag plain。
#     两条路都不能用：`docker manifest inspect` 走 CLI 直连 registry，被镜像源重定向到
#     CloudFront CDN（cloudfront-*.mrs.1ms.run）后 TLS 握手超时；`docker pull
#     --platform` 在 containerd 下忽略 --platform 仍返回 amd64。
#
# 分类（宿主机 x86 交叉编译 arm64 时）：
#   amd64 builder —— Dockerfile 里 `--platform=$BUILDPLATFORM` 的编译阶段
#                    （maven/rust/node），BUILDPLATFORM=宿主架构=amd64
#   arm64 runtime —— 运行时阶段（无 --platform），TARGETPLATFORM=linux/arm64
#
# 持久化缓存：ontomind-build/<name>:<ver>-{amd64,arm64}
#   arm64 runtime 镜像会临时占 plain tag；构建完用 --restore-amd64 把 plain tag
#   恢复为 amd64，避免污染 x86 构建（与 pull-public-images.sh 同款逻辑）。
#
# 用法: bash docker/arm64/pull-build-images.sh
#       bash docker/arm64/pull-build-images.sh --no-cache     # 强制重拉
#       bash docker/arm64/pull-build-images.sh --restore-amd64 # 恢复 plain tag
# =============================================================
set -euo pipefail

NO_CACHE=false
RESTORE=false
SKIP_RUST=false
while [[ $# -gt 0 ]]; do
    case "$1" in
        --no-cache|-f)       NO_CACHE=true; shift ;;
        --restore-amd64|-r)  RESTORE=true; shift ;;
        --skip-rust)         SKIP_RUST=true; shift ;;
        --help|-h)
            echo "Usage: $0 [--no-cache] [--restore-amd64] [--skip-rust]"
            exit 0
            ;;
        *) shift ;;
    esac
done

PREFIX="ontomind-build"
# 镜像源（GET 可达即可；daocloud 会把大层重定向回 docker.io，不用）
MIRROR="${MIRROR:-docker.1ms.run}"
MIRROR_FALLBACK="${MIRROR_FALLBACK:-docker.1panel.live}"

# 编译阶段基础镜像（宿主机 x86 → BUILDPLATFORM=amd64，原生）
AMD64_BUILDERS=(
    "maven:3.9-eclipse-temurin-17-alpine"
    "rust:1.95-slim-bookworm"
    "node:22-alpine"
)
# 运行时基础镜像（TARGETPLATFORM=arm64）
ARM64_RUNTIME=(
    "python:3.11-slim-bookworm"
    "ubuntu:24.04"
    "nginx:1.25-alpine"
    "jupyterhub/jupyterhub:5.4.6"
)

# 架构归一：docker inspect 的 Architecture 可能返回 aarch64 而非 arm64
arch_ok() {  # $1=实际 $2=期望 -> 0 表示匹配
    [ "$1" = "$2" ] || { [ "$2" = "arm64" ] && [ "$1" = "aarch64" ]; }
}

arch_of() { docker inspect -f '{{.Architecture}}' "$1" 2>/dev/null || echo ""; }

# 拉取 amd64 编译阶段镜像（原生）。
# 经镜像源 hostname 显式拉取（服务器侧代理 docker.io），再 tag 回 plain；
# 不用短名 `docker pull $ref` 裸拉——短名走 daemon registry-mirrors，未命中时
# 直连 registry-1.docker.io 报 EOF（rust 等大层尤其明显）。与 x86 pull-base-images.sh 同款。
pull_amd64() {
    local ref="$1"
    local cur; cur=$(arch_of "$ref")
    if arch_ok "$cur" "amd64" && ! $NO_CACHE; then
        echo "  ✓ $ref 已是 amd64，跳过"
        return 0
    fi
    echo "  拉取 $ref (amd64)..."
    local ok=false
    for m in "$MIRROR" "$MIRROR_FALLBACK"; do
        if docker pull "${m}/${ref}"; then
            docker tag "${m}/${ref}" "$ref"
            docker rmi "${m}/${ref}" >/dev/null 2>&1 || true
            ok=true
            break
        fi
        echo "  ⚠ ${m} 失败，尝试下一个源..."
    done
    if ! $ok; then
        echo "  ⚠ 镜像源均失败，回退 daemon 直连..."
        docker pull "$ref"
    fi
    local final; final=$(arch_of "$ref")
    if ! arch_ok "$final" "amd64"; then
        echo "  ✗ 错误: $ref 架构为 '${final:-未知}'，期望 amd64"
        exit 1
    fi
    echo "  ✓ $ref (amd64)"
}

# 拉取 arm64 运行时镜像（daemon 侧 --platform 拉取；持久化到 ontomind-build/*-arm64 再 tag plain）
pull_arm64() {
    local ref="$1"
    local name="${ref%:*}" ver="${ref#*:}"
    local amd64_cache="${PREFIX}/${name}:${ver}-amd64"
    local arm64_cache="${PREFIX}/${name}:${ver}-arm64"

    local cur; cur=$(arch_of "$ref")

    # 1) arm64 持久化缓存命中 → 直接 tag plain（最快，不重拉）
    local carch; carch=$(arch_of "$arm64_cache")
    if arch_ok "$carch" "arm64" && ! $NO_CACHE; then
        if ! arch_ok "$cur" "arm64"; then
            docker tag "$arm64_cache" "$ref"
        fi
        echo "  ✓ $ref -> arm64（缓存命中）"
        return 0
    fi

    # 2) plain 已是 arm64（上次构建后未恢复）→ 补齐持久化缓存 + 跳过
    if arch_ok "$cur" "arm64" && ! $NO_CACHE; then
        docker tag "$ref" "$arm64_cache"
        echo "  ✓ $ref 已是 arm64，补齐 ${arm64_cache} 缓存"
        return 0
    fi

    # 3) plain 是 amd64 → 先快照 amd64 到缓存（供 --restore-amd64 恢复）
    if [ "$cur" = "amd64" ] && ! docker image inspect "$amd64_cache" >/dev/null 2>&1; then
        docker tag "$ref" "$amd64_cache"
        echo "    快照 amd64: $ref -> $amd64_cache"
    fi

    # 4) 经 buildx 按平台拉取并 --load 进本地 daemon。
    #    三条路都堵：`docker manifest inspect` 走 CLI 直连 registry，被镜像源重定向到
    #    CloudFront CDN（cloudfront-*.mrs.1ms.run）后 TLS 握手超时；`docker pull
    #    --platform` 在 containerd 下忽略 --platform 仍返回 amd64；短名 pull 直连
    #    docker.io EOF。只有 buildx 的 BuildKit（跑在 docker-desktop VM 内）既够得着
    #    镜像源 CDN、又正确解析 --platform。用 no-op FROM（无 RUN、无需 QEMU）拉
    #    arm64 基础镜像再 --load 到本地 plain tag。
    echo "  拉取 $ref (arm64, buildx --load)..."
    local ctx; ctx=$(mktemp -d)
    printf 'FROM %s\n' "${MIRROR}/${ref}" > "$ctx/Dockerfile"
    docker buildx build --platform linux/arm64 --load -t "$ref" -f "$ctx/Dockerfile" "$ctx"
    rm -rf "$ctx"
    docker tag "$ref" "$arm64_cache"

    local final; final=$(arch_of "$ref")
    if ! arch_ok "$final" "arm64"; then
        echo "  ✗ 错误: $ref 架构为 '${final:-未知}'，期望 arm64"
        exit 1
    fi
    echo "  ✓ $ref (arm64)"
}

# 恢复 amd64 plain tag（构建结束或中断后调用，避免污染 x86 构建）
restore_amd64() {
    echo ""
    echo "恢复 amd64 build 基础镜像 plain tag（避免影响 x86 构建）..."
    local restored=0
    for ref in "${ARM64_RUNTIME[@]}"; do
        local name="${ref%:*}" ver="${ref#*:}"
        local cache="${PREFIX}/${name}:${ver}-amd64"
        if docker image inspect "$cache" >/dev/null 2>&1; then
            docker tag "$cache" "$ref"
            echo "  ✓ ${ref} -> ${cache}"
            restored=$((restored + 1))
        fi
    done
    echo "  恢复 ${restored}/${#ARM64_RUNTIME[@]}"
}

if $RESTORE; then
    restore_amd64
    exit 0
fi

echo "============================================================"
echo " 预拉取 ARM64 构建基础镜像（GET 路径）"
echo " 镜像源: ${MIRROR}（回退 ${MIRROR_FALLBACK}）"
echo "============================================================"
echo ""

echo "── amd64 编译阶段基础镜像（BUILDPLATFORM）──"
for ref in "${AMD64_BUILDERS[@]}"; do
    if $SKIP_RUST && [[ "$ref" == rust:* ]]; then
        echo "  - 跳过 $ref（oxirs ARM64 二进制已缓存，无需交叉编译）"
        continue
    fi
    pull_amd64 "$ref"
done

echo ""
echo "── arm64 运行时基础镜像（TARGETPLATFORM）──"
for ref in "${ARM64_RUNTIME[@]}"; do
    pull_arm64 "$ref"
done

echo ""
echo "============================================================"
echo " 完成。构建结束后自动 --restore-amd64（build.sh 已挂 trap）。"
echo " 手动恢复: bash docker/arm64/pull-build-images.sh --restore-amd64"
echo "============================================================"
