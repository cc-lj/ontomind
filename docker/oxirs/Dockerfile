# OxiRS Reasoning Engine Docker Image
# 安装说明: https://gitee.com/wuyuancunmin/oxirs

FROM rust:1.95-slim-bookworm AS builder

WORKDIR /build

# 替换 Debian 源为阿里云镜像（国内环境加速）
RUN sed -i 's|deb.debian.org|mirrors.aliyun.com|g' /etc/apt/sources.list.d/debian.sources \
    && sed -i 's|security.debian.org|mirrors.aliyun.com|g' /etc/apt/sources.list.d/debian.sources

# 安装构建依赖
RUN apt-get update && apt-get install -y --no-install-recommends \
    git pkg-config libssl-dev protobuf-compiler \
    && rm -rf /var/lib/apt/lists/*

# oxirs 源码从本地目录复制
COPY . /build/oxirs/

WORKDIR /build/oxirs

# 配置 Cargo 国内镜像源（中科大）
RUN mkdir -p /usr/local/cargo && \
    echo '[source.crates-io]' > /usr/local/cargo/config.toml && \
    echo 'replace-with = "ustc"' >> /usr/local/cargo/config.toml && \
    echo '[source.ustc]' >> /usr/local/cargo/config.toml && \
    echo 'registry = "sparse+https://mirrors.ustc.edu.cn/crates.io-index/"' >> /usr/local/cargo/config.toml

# 编译 oxirs CLI（--package oxirs 只编译目标包，跳过 workspace 中有兼容性问题的 crate）
# 临时禁用 LTO 降低编译内存（Docker 内存受限时 OOM killer 会杀 rustc 进程）
# --mount=type=cache 持久化 Cargo 缓存到宿主机，增量编译：首次 ~25min，后续 ~1-3min
ENV CARGO_PROFILE_RELEASE_LTO="off"
ENV CARGO_PROFILE_RELEASE_CODEGEN_UNITS=4
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    --mount=type=cache,target=/build/oxirs/target \
    cargo build --release --package oxirs && \
    mkdir -p /build/output/bin && \
    cp target/release/oxirs /build/output/bin/

# ---- Runtime ----
FROM ubuntu:24.04

# 替换 Ubuntu 源为阿里云镜像（国内环境加速）
RUN sed -i 's|archive.ubuntu.com|mirrors.aliyun.com|g' /etc/apt/sources.list.d/ubuntu.sources \
    && sed -i 's|security.ubuntu.com|mirrors.aliyun.com|g' /etc/apt/sources.list.d/ubuntu.sources

RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    ca-certificates libssl3 netcat-openbsd tzdata \
    && rm -rf /var/lib/apt/lists/* \
    && ln -snf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
    && echo "Asia/Shanghai" > /etc/timezone \
    && groupadd -r oxirs && useradd -r -g oxirs oxirs

ENV TZ=Asia/Shanghai

WORKDIR /app
# --chown/--chmod 在 COPY 时直接落属主与执行位，避免事后 chmod/chown 触发 copy-up 重复存二进制
COPY --from=builder --chown=oxirs:oxirs --chmod=+x /build/output/bin/ /app/

# 默认端口 50051 (gRPC)
EXPOSE 50051

USER oxirs

# 启动 OxiRS gRPC 推理服务
ENTRYPOINT ["/app/oxirs"]
CMD ["serve-grpc", "--port", "50051", "--host", "0.0.0.0"]
