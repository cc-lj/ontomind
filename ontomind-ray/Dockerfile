ARG PYTHON_BASE=ontomind/python-base:latest
FROM ${PYTHON_BASE}

LABEL maintainer="OntoMind Team"
LABEL description="OntoMind MDP - Ray Job Service"
LABEL version="1.0.0"

# Base image (ontomind/python-base) already provides:
#   - Debian apt mirror (Aliyun)
#   - curl, ca-certificates, git, unzip

WORKDIR /app

COPY requirements.txt .
RUN --mount=type=cache,id=uv-cache,target=/root/.cache/uv \
    uv pip install --system -i https://mirrors.aliyun.com/pypi/simple --trusted-host mirrors.aliyun.com -r requirements.txt \
    && echo "==> Cleaning __pycache__ and test dirs from site-packages..." \
    && find /usr/local/lib/python3.11/site-packages -type d -name "__pycache__" -exec rm -rf {} + 2>/dev/null || true \
    && find /usr/local/lib/python3.11/site-packages -type d -name "tests" -exec rm -rf {} + 2>/dev/null || true \
    && find /usr/local/lib/python3.11/site-packages -type d -name "test" -exec rm -rf {} + 2>/dev/null || true \
    && find /usr/local/lib/python3.11/site-packages -type f -name "*.pyc" -delete 2>/dev/null || true \
    && find /usr/local/lib/python3.11/site-packages -type f -name "*.pyo" -delete 2>/dev/null || true \
    && echo "==> Cleanup complete"

COPY main.py .
COPY src/ src/

EXPOSE 8102

HEALTHCHECK --interval=30s --timeout=5s --retries=3 \
    CMD curl -f http://localhost:8102/health || exit 1

CMD ["python", "main.py"]
