# =============================================================
# OntoMind Multimodal - 多模知识服务 Dockerfile
# Target: Linux x86_64 + Debian Bookworm
# =============================================================

ARG PYTHON_BASE=ontomind/python-base:latest
FROM ${PYTHON_BASE}

LABEL maintainer="OntoMind Team"
LABEL description="OntoMind Platform - Multimodal Knowledge Service"
LABEL version="0.1.0"

# Base image (ontomind/python-base) already provides:
#   - Debian apt mirror (Aliyun)
#   - curl, ca-certificates, git, unzip
#   - uv (pip accelerator)

WORKDIR /app

# Copy requirements first for caching
COPY requirements.txt .

# Install Python dependencies.
RUN --mount=type=cache,id=uv-cache,target=/root/.cache/uv \
    uv pip install --system -r requirements.txt \
    -i https://mirrors.aliyun.com/pypi/simple \
    --trusted-host mirrors.aliyun.com \
    && echo "==> Stripping __pycache__ and test dirs from site-packages..." \
    && find /usr/local/lib/python3.11/site-packages -type d -name "__pycache__" -exec rm -rf {} + 2>/dev/null || true \
    && find /usr/local/lib/python3.11/site-packages -type d -name "tests" -exec rm -rf {} + 2>/dev/null || true \
    && find /usr/local/lib/python3.11/site-packages -type d -name "test" -exec rm -rf {} + 2>/dev/null || true \
    && find /usr/local/lib/python3.11/site-packages -type f -name "*.pyc" -delete 2>/dev/null || true \
    && find /usr/local/lib/python3.11/site-packages -type f -name "*.pyo" -delete 2>/dev/null || true \
    && echo "==> Cleanup complete"

# Copy source code
COPY src/ src/

# Create necessary directories and non-root user
RUN mkdir -p /app/logs && \
    groupadd -r ontomind && \
    useradd -r -g ontomind -m -d /home/ontomind ontomind && \
    chown -R ontomind:ontomind /app

USER ontomind

ENV PYTHONDONTWRITEBYTECODE=1
ENV PYTHONUNBUFFERED=1
ENV TZ=Asia/Shanghai

HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
    CMD curl -f http://localhost:8090/health || exit 1

EXPOSE 8090

CMD ["uvicorn", "src.ontomind_multimodal.main:app", \
     "--host", "0.0.0.0", \
     "--port", "8090", \
     "--timeout-keep-alive", "900"]
