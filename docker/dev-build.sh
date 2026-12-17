#!/bin/bash
# =============================================================
# OntoMind 开发环境一键构建 & 启动
# 解决基础镜像每次从 Docker Hub 缓慢下载的问题
# 用法: bash docker/dev-build.sh
# =============================================================
set -e

cd "$(dirname "$0")"

# x86 固定走 WSL 构建：启用 bake，让 cache mount（uv/npm/pip/apt 依赖缓存）跨构建持久化，
# 避免二次构建重新全量下载依赖（compose 默认构建路径 cache mount 不跨命令持久化）。
export COMPOSE_BAKE=true

# 0. 构建前清理悬空镜像（不动 BuildKit 构建缓存——层缓存是增量构建快的关键，清了会全量重编）。
docker image prune -f --filter "until=24h" 2>/dev/null | tail -1 | sed 's/^/    /' || true

# 1. 确保基础镜像已缓存（避免构建时从 Docker Hub 缓慢下载）
echo "[1/4] 确保基础镜像已缓存..."
docker pull ubuntu:24.04 2>/dev/null || true
# 以下镜像通常不变，拉取一次即可；若已存在则秒过
docker pull postgres:16-alpine 2>/dev/null || true
docker pull redis:7.4-alpine 2>/dev/null || true
echo "  基础镜像就绪"

# 2. 构建基础依赖镜像（若未变更则使用缓存，秒过）
echo "[2/4] 构建基础依赖镜像..."
docker build -t ontomind/python-base:latest -f Dockerfile.python-base .. 2>/dev/null || true
# 注意：不能吞掉 maven-deps 的构建失败（否则依赖缓存不完整会导致后续 server 构建 404）
docker build -t ontomind/maven-deps:latest -f ../ontomind-server/Dockerfile.deps ../ontomind-server

# 3. 构建服务镜像（--pull=false 跳过远端镜像检查，仅用本地缓存）
echo "[3/4] 构建服务镜像（跳过远端检查）..."
# 暂存 RMLMapper JAR（若已有本地构建产物，避免 server 构建时从 GitHub 重新下载 191MB）
if [ -f ontomind-agent/lib/build-cache/rmlmapper.jar ]; then
    mkdir -p ontomind-server/rmlmapper
    cp ontomind-agent/lib/build-cache/rmlmapper.jar ontomind-server/rmlmapper/rmlmapper.jar
    echo "  [RMLMapper] 已暂存本地 jar 到 ontomind-server/rmlmapper/"
fi
docker compose build --pull=false

# 4. 启动服务
echo "[4/4] 启动服务..."
docker compose up -d

echo ""
echo "构建完成，服务启动中..."
