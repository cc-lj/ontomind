ARG PYTHON_BASE=ontomind/python-base:latest
FROM ${PYTHON_BASE}

LABEL maintainer="OntoMind Team"
LABEL description="OntoMind MDP - MCP Server"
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

EXPOSE 8101

HEALTHCHECK --interval=30s --timeout=10s --retries=3 \
    CMD curl -sf http://localhost:8101/health >/dev/null && \
        curl -sf -X POST http://localhost:8101/mcp/ \
            -H 'Content-Type: application/json' \
            -H 'Accept: application/json, text/event-stream' \
            -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"healthcheck","version":"1.0"}}}' \
            >/dev/null || exit 1

CMD ["python", "main.py"]
