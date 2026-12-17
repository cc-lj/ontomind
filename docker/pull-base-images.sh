#!/bin/bash
# =============================================================
# 预拉取所有 x86 基础镜像并持久化
# 解决 Docker Compose BuildKit 每次构建都从 registry 重新解析
# FROM 镜像导致国内环境网络超时的问题
#
# 用法: bash docker/pull-base-images.sh
#       bash docker/pull-base-images.sh --force   # 强制重新拉取
#
# 基础镜像由各 Dockerfile 的 FROM 指令确定，逐一硬编码确保一致性
# =============================================================
set -euo pipefail

FORCE=false
while [[ $# -gt 0 ]]; do
    case "$1" in
        --force|-f) FORCE=true; shift ;;
        --help|-h)
            echo "Usage: $0 [--force]"
            echo "  预拉取所有 x86 构建所需的基础镜像"
            echo "  拉取后 docker compose build --pull=false 即可纯本地构建"
            exit 0
            ;;
        *) shift ;;
    esac
done

PLATFORM="linux/amd64"
# 国内直连 docker.io 大层会卡死，经镜像源代理。
# docker.m.daocloud.io 是国内 CDN，冷拉实测 ~5s（debian slim 28MB）；docker.1ms.run 走海外 Cloudflare
# CDN，慢且间歇 connection reset/timeout/unexpected EOF（同量级镜像 90s 超时）。
# docker.xuanyuan.run / hlmirror.com 需注册登录；1panel.live denied；dockerproxy.net 路径不对；actima.top 证书坏。
# 故按序多源回退，任一源成功即 tag 为 docker.io/<img> 并停止。可用 MIRRORS 环境变量覆盖：
#   MIRRORS="docker.m.daocloud.io docker.1ms.run" bash pull-base-images.sh
MIRRORS=(${MIRRORS:-docker.m.daocloud.io docker.1ms.run})

# 基础镜像清单（与各 Dockerfile FROM 指令对应）
# 顺序：按依赖关系排列，python-base 的 FROM 排最前
BASE_IMAGES=(
    # Dockerfile.python-base FROM
    "python:3.11-slim-bookworm"

    # ontomind-web/Dockerfile FROM
    "node:22-alpine"
    "nginx:1.25-alpine"

    # ontomind-server/Dockerfile.deps FROM（构建 maven-deps 依赖缓存镜像）
    "maven:3.9-eclipse-temurin-17-alpine"

    # ontomind-server/Dockerfile FROM（运行时 JRE 21，RMLMapper 8.x 需 Java 21）
    "eclipse-temurin:21-jre-alpine"

    # docker/oxirs/Dockerfile.prebuilt FROM
    "ubuntu:24.04"

    # docker/oxirs/Dockerfile FROM（builder 阶段，OxiRS 编译）
    "rust:1.95-slim-bookworm"

    # ontomind-notebook/jupyterhub/Dockerfile FROM
    "jupyterhub/jupyterhub:5.4.6"
)

echo "============================================================"
echo " 预拉取 x86 基础镜像"
echo " 平台: ${PLATFORM}"
echo " 数量: ${#BASE_IMAGES[@]} 个"
echo "============================================================"
echo ""

PULLED=0
SKIPPED=0
FAILED=0

for img in "${BASE_IMAGES[@]}"; do
    echo "--- $img ---"

    # 检查是否已存在（本机 containerd 镜像存储下短名 inspect 会
    # 报 No such image，须用 docker.io/<img> 全名才可见）
    if docker image inspect "docker.io/${img}" >/dev/null 2>&1 && ! $FORCE; then
        SIZE=$(docker image inspect "docker.io/${img}" --format='{{.Size}}' 2>/dev/null)
        SIZE_MB=$((SIZE / 1024 / 1024))
        echo "  ✓ 已存在 (${SIZE_MB}MB)"
        SKIPPED=$((SKIPPED + 1))
        continue
    fi

    OK=false
    for m in "${MIRRORS[@]}"; do
        echo "  拉取中 (镜像源 ${m})..."
        if docker pull --platform "${PLATFORM}" "${m}/${img}"; then
            docker tag "${m}/${img}" "docker.io/${img}"
            SIZE=$(docker image inspect "docker.io/${img}" --format='{{.Size}}' 2>/dev/null)
            SIZE_MB=$((SIZE / 1024 / 1024))
            echo "  ✓ 完成 (${SIZE_MB}MB，源 ${m})"
            PULLED=$((PULLED + 1))
            OK=true
            break
        fi
        echo "  ✗ ${m} 拉取失败，尝试下一个源..."
    done

    if [ "$OK" = false ]; then
        echo "  ✗ 所有镜像源均失败（重跑本脚本即可只重试失败的，已成功的会跳过）"
        FAILED=$((FAILED + 1))
    fi
done

echo ""
echo "============================================================"
echo " 汇总: 拉取 ${PULLED} / 跳过 ${SKIPPED} / 失败 ${FAILED}"
echo "============================================================"

if [ $FAILED -gt 0 ]; then
    echo ""
    echo "请尝试:"
    echo "  1. 直接重跑本脚本（失败的会重试，已成功的会跳过）"
    echo "  2. 指定其它镜像源: MIRRORS=\"docker.m.daocloud.io docker.1ms.run\" bash pull-base-images.sh"
    echo "  3. 手动拉取: docker pull --platform linux/amd64 docker.m.daocloud.io/<镜像名> && docker tag docker.m.daocloud.io/<镜像名> docker.io/<镜像名>"
    exit 1
fi

echo ""
echo "所有基础镜像就绪！现在可以执行纯本地构建（无需网络）:"
echo "  docker compose -f docker/docker-compose.yml build --pull=false --parallel"
echo "  docker compose -f docker/docker-compose.yml up -d --build --pull=false"
echo ""
