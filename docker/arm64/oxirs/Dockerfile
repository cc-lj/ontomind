# OxiRS Reasoning Engine — ARM64 (aarch64) Image
#
# 自适应编译策略：
#   宿主机 x86 → 交叉编译 aarch64-unknown-linux-gnu（~15 min）
#   宿主机 ARM → 原生编译（~10 min，无需交叉工具链）
#
# Usage:
#   docker buildx build --platform linux/arm64 -f docker/arm64/oxirs/Dockerfile
#     -t ontomind/oxirs:latest-arm64 --load .
#
# 安装说明: https://gitee.com/wuyuancunmin/oxirs

# ---- Stage 1: 自适应编译 ----
#   --platform=$BUILDPLATFORM 强制 builder 在宿主机平台运行
#   x86 宿主机 → x86 Rust 原生 + 交叉编译到 aarch64（快）
#   ARM 宿主机 → ARM Rust 原生编译（快）
FROM --platform=$BUILDPLATFORM rust:1.95-slim-bookworm AS builder

ARG TARGETPLATFORM
ARG BUILDPLATFORM

WORKDIR /build

# 替换 Debian 源为阿里云镜像（国内环境加速）
RUN sed -i 's|deb.debian.org|mirrors.aliyun.com|g' /etc/apt/sources.list.d/debian.sources \
    && sed -i 's|security.debian.org|mirrors.aliyun.com|g' /etc/apt/sources.list.d/debian.sources

# 基本依赖 + 仅在交叉编译时安装目标平台的交叉工具链
RUN apt-get update && apt-get install -y --no-install-recommends \
    git pkg-config libssl-dev protobuf-compiler \
    && rm -rf /var/lib/apt/lists/* \
    && if [ "$BUILDPLATFORM" != "$TARGETPLATFORM" ]; then \
         echo "==> 检测到交叉编译: $BUILDPLATFORM → $TARGETPLATFORM"; \
         case "$TARGETPLATFORM" in \
           linux/arm64) \
             echo "    安装 aarch64 交叉编译工具链..."; \
             apt-get update && apt-get install -y --no-install-recommends gcc-aarch64-linux-gnu libc6-dev-arm64-cross \
             && rustup target add aarch64-unknown-linux-gnu \
             && rm -rf /var/lib/apt/lists/* ;; \
           linux/amd64) \
             echo "    安装 x86_64 交叉编译工具链..."; \
             apt-get update && apt-get install -y --no-install-recommends gcc-x86-64-linux-gnu \
             && rustup target add x86_64-unknown-linux-gnu \
             && rm -rf /var/lib/apt/lists/* ;; \
         esac; \
       else \
         echo "==> 原生编译: $BUILDPLATFORM （无需交叉工具链）"; \
       fi

# oxirs 源码
COPY . /build/oxirs/
WORKDIR /build/oxirs

# 配置 Cargo 国内镜像源（中科大）
RUN mkdir -p /usr/local/cargo && \
    echo '[source.crates-io]' > /usr/local/cargo/config.toml && \
    echo 'replace-with = "ustc"' >> /usr/local/cargo/config.toml && \
    echo '[source.ustc]' >> /usr/local/cargo/config.toml && \
    echo 'registry = "sparse+https://mirrors.ustc.edu.cn/crates.io-index/"' >> /usr/local/cargo/config.toml

# 降低编译内存
ENV CARGO_PROFILE_RELEASE_LTO="off"
ENV CARGO_PROFILE_RELEASE_CODEGEN_UNITS=4

# 编译：交叉编译时需要 --target，原生编译直接用默认 target
# 先创建输出目录，否则下方 cp 会因 /build/output/bin/ 不存在而失败
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    --mount=type=cache,target=/build/oxirs/target \
    mkdir -p /build/output/bin && \
    if [ "$BUILDPLATFORM" != "$TARGETPLATFORM" ]; then \
      echo "==> 交叉编译: $BUILDPLATFORM → $TARGETPLATFORM"; \
      case "$TARGETPLATFORM" in \
        linux/arm64) \
          export CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_LINKER=aarch64-linux-gnu-gcc; \
          export CC_aarch64_unknown_linux_gnu=aarch64-linux-gnu-gcc; \
          export BINDGEN_EXTRA_CLANG_ARGS_aarch64_unknown_linux_gnu="--sysroot=/usr/aarch64-linux-gnu"; \
          cargo build --release --package oxirs --target aarch64-unknown-linux-gnu && \
          cp target/aarch64-unknown-linux-gnu/release/oxirs /build/output/bin/ ;; \
        linux/amd64) \
          export CARGO_TARGET_X86_64_UNKNOWN_LINUX_GNU_LINKER=x86_64-linux-gnu-gcc; \
          cargo build --release --package oxirs --target x86_64-unknown-linux-gnu && \
          cp target/x86_64-unknown-linux-gnu/release/oxirs /build/output/bin/ ;; \
        *) \
          cargo build --release --package oxirs && \
          cp target/release/oxirs /build/output/bin/ ;; \
      esac; \
    else \
      echo "==> 原生编译: $BUILDPLATFORM"; \
      cargo build --release --package oxirs && \
      cp target/release/oxirs /build/output/bin/; \
    fi

# ---- Stage 2: 运行时 ----
FROM ubuntu:24.04

# 替换 Ubuntu 源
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
COPY --from=builder /build/output/bin/ /app/

# 二进制须在 USER 切换前以 root 设置执行权限与属主，否则非 root 用户无法执行
RUN chmod +x /app/oxirs && chown oxirs:oxirs /app/oxirs

EXPOSE 50051
USER oxirs

ENTRYPOINT ["/app/oxirs"]
CMD ["serve-grpc", "--port", "50051", "--host", "0.0.0.0"]
