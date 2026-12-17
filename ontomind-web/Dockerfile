# =============================================================
# OntoMind Web - Frontend Dockerfile
# Multi-stage build: npm build -> Nginx serve
# Target: Linux x86_64 + Ubuntu 24.04
# =============================================================

# ---- Stage 1: Node.js Build ----
# 用 BUILDPLATFORM（构建宿主机，x86 上即 amd64）原生跑 npm install / npm run build，
# 避免 ARM64 构建时拉 arm64 node 走 QEMU 模拟（Vite 构建从 20+ 分钟降到几分钟）。
# Vite 产物是平台无关的静态 JS/CSS/HTML，用 amd64 打包与 arm64 打包结果一致，安全。
# 在真 ARM 机器上 BUILDPLATFORM == TARGETPLATFORM，本行等价于无 --platform，无副作用。
FROM --platform=$BUILDPLATFORM node:22-alpine AS builder

WORKDIR /build

# Copy package files first for caching
# Note: build context is the project root (ontomind-platform/), so paths are relative to that
COPY ontomind-web/package.json ontomind-web/package-lock.json* ./

# Install dependencies with npm cache mount (offline-capable after first build)
# --mount=type=cache persists npm tarballs across builds, even when package.json changes
# Retry loop + raised fetch retries: cdn.npmmirror.com intermittently ETIMEDOUTs on a
# single tarball; the cache mount makes each retry resume from where the last stopped.
RUN --mount=type=cache,id=npm-cache,target=/root/.npm \
    for i in 1 2 3; do \
        npm install --registry=https://registry.npmmirror.com --prefer-offline \
            --fetch-retries=5 --fetch-retry-mintimeout=10000 --fetch-retry-maxtimeout=60000 --fetch-timeout=300000 \
            && exit 0; \
        echo "  npm install attempt $i failed (network/timeout), retrying..."; \
        sleep 5; \
    done; \
    exit 1

# Copy ontomind-web source
COPY ontomind-web/ .

# Copy ontomind-workshop source (needed for @workshop alias in vite.config.ts)
COPY ontomind-workshop/ /ontomind-workshop/

# Create symlink so workshop files can resolve dependencies (antd, react, etc.)
# from ontomind-web's node_modules, since npm install only ran for ontomind-web
RUN ln -sf /build/node_modules /ontomind-workshop/node_modules

# Build arguments for environment variables (optional)
ARG VITE_API_BASE_URL=/ontomind/api/v1
ARG VITE_AGENT_URL=/ontomind/agent

ENV VITE_API_BASE_URL=${VITE_API_BASE_URL}
ENV VITE_AGENT_URL=${VITE_AGENT_URL}

# Increase Node.js heap limit to avoid OOM during Vite build (5392+ modules)
ENV NODE_OPTIONS=--max-old-space-size=4096
RUN npm run build

# ---- Stage 2: Nginx Runtime ----
FROM nginx:1.25-alpine

LABEL maintainer="OntoMind Team"
LABEL description="OntoMind Platform - Frontend"
LABEL version="1.0.0"

# Use Aliyun mirror for faster apk downloads
RUN sed -i 's|dl-cdn.alpinelinux.org|mirrors.aliyun.com|g' /etc/apk/repositories && \
    apk add --no-cache curl

# Copy built assets
COPY --from=builder /build/dist /usr/share/nginx/html

# Create non-root user setup
RUN chown -R nginx:nginx /usr/share/nginx/html && \
    chown -R nginx:nginx /var/cache/nginx && \
    chown -R nginx:nginx /var/log/nginx && \
    touch /var/run/nginx.pid && \
    chown -R nginx:nginx /var/run/nginx.pid

# Health Check
HEALTHCHECK --interval=30s --timeout=5s --retries=3 \
    CMD curl -f http://localhost/health || exit 1

EXPOSE 80

CMD ["nginx", "-g", "daemon off;"]
