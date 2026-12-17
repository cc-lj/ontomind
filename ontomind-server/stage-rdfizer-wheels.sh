#!/usr/bin/env bash
# =============================================================
# 暂存 SDM-RDFizer 及其依赖的 wheel 到 rdfizer-wheels/，
# 供两个 Dockerfile 构建时用 --find-links 离线安装，避免每次构建从 PyPI 重新下载：
#   - ontomind-server/Dockerfile          （x86  运行时 eclipse-temurin:21-jre-alpine）
#   - docker/arm64/server/Dockerfile      （arm64 运行时 ubuntu:24.04）
#
# 关键：不能直接在宿主机执行 `pip download rdfizer`——那样会下成当前平台（如 Windows）
# 的轮子，Linux 容器用不了。必须用 pip 交叉下载（--platform + --only-binary=:all:）
# 分别拉取两个目标平台的轮子：
#   - x86  运行时：Alpine Python 3.14  → musllinux cp314
#   - arm64 运行时：Ubuntu 24.04 Python 3.12 → manylinux_2_17 aarch64
#
# rdfizer 本身是 py3-none-any 纯 Python 轮子，平台无关；平台相关的是其依赖
# （pyodbc / psycopg2 / pandas / numpy / mysql-connector-python 等）。
#
# 用法（任意平台，仅需本地 pip + 网络）:
#   bash ontomind-server/stage-rdfizer-wheels.sh
#
# 产物：ontomind-server/rdfizer-wheels/*.whl
#   —— 两个平台的轮子混放在同一目录，构建时 pip 会自动挑选与容器匹配的轮子。
#
# 环境变量可覆盖镜像源：
#   PYPI_INDEX_URL（默认阿里云镜像）、PYPI_TRUSTED_HOST（默认 mirrors.aliyun.com）
# =============================================================
set -euo pipefail

WHEELS_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/rdfizer-wheels" && pwd)"
PIP="${PIP:-pip}"
INDEX_URL="${PYPI_INDEX_URL:-https://mirrors.aliyun.com/pypi/simple/}"
TRUSTED_HOST="${PYPI_TRUSTED_HOST:-mirrors.aliyun.com}"

mkdir -p "$WHEELS_DIR"
# 每次重建，先清掉旧轮子，避免残留过时版本
find "$WHEELS_DIR" -name '*.whl' -delete

download() {
  local platform="$1" pyver="$2" abi="$3" label="$4"
  echo "==> 下载 ${label} 轮子（platform=${platform} python=${pyver} abi=${abi}+abi3）"
  "$PIP" download rdfizer -d "$WHEELS_DIR" \
    --only-binary=:all: \
    --platform "$platform" \
    --python-version "$pyver" \
    --implementation cp \
    --abi "$abi" --abi abi3 \
    --index-url "$INDEX_URL" --trusted-host "$TRUSTED_HOST"
}

download musllinux_1_2_x86_64    314 cp314 "x86   alpine（musllinux cp314）"
download manylinux_2_17_aarch64  312 cp312 "arm64 ubuntu（manylinux aarch64 cp312）"

echo ""
echo "==> 完成，共 $(find "$WHEELS_DIR" -name '*.whl' | wc -l) 个 wheel："
ls -la "$WHEELS_DIR"
