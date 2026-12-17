# =============================================================
# OntoMind Build Cache Image (已废弃，保留作为参考)
#
# 历史用途：
#   此 Dockerfile 原用于构建 ontomind/build-cache:latest 镜像，
#   供 Dockerfile.knowledge 多阶段构建引用（FROM ontomind/build-cache:latest AS build-cache）。
#
# 当前状态：
#   Dockerfile.knowledge 已改为直接 bind mount 本地目录：
#     --mount=type=bind,source=ontomind-agent/lib/build-cache,target=/tmp/bc
#   不再需要构建此镜像。
#
# 保留原因：
#   - 目录下的 jre-21-linux-x64.tar.gz 和 rmlmapper.jar 仍被 Dockerfile.knowledge 使用
#   - 此 Dockerfile 作为目录用途的文档说明保留
#
# 如需恢复 build-cache 镜像模式（例如需要在不同机器间共享缓存）：
#   docker build -t ontomind/build-cache:latest -f ontomind-agent/lib/build-cache/Dockerfile ontomind-agent/lib/build-cache
# =============================================================

FROM alpine:3.21
# 仅打包 JRE + RMLMapper（JDK 暂不需要，节省 ~200MB）
# JRE 优先策略在 Dockerfile.knowledge 中已处理：JRE → JDK → 在线下载
COPY jre-*.tar.gz rmlmapper.jar /bc/
