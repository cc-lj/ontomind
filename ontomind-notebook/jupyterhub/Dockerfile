FROM jupyterhub/jupyterhub:5.4.6

LABEL maintainer="OntoMind Team"
LABEL description="OntoMind JupyterHub — Multi-user JupyterLab with DockerSpawner"

# 时区：与其它镜像统一为北京时间；否则 Hub 自身日志为 UTC，比北京时间慢 8 小时。
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends tzdata && \
    ln -snf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime && \
    echo "Asia/Shanghai" > /etc/timezone && \
    rm -rf /var/lib/apt/lists/*
ENV TZ=Asia/Shanghai

# ⚠️  SIZE: Use pip cache mount + cleanup __pycache__/tests to avoid bloat
RUN --mount=type=cache,id=pip-cache,target=/root/.cache/pip \
    pip install docker dockerspawner jupyterhub-kubespawner pyjwt && \
    python -c "import jwt, docker, dockerspawner, kubespawner" && \
    find /usr/local/lib -type d -name "__pycache__" -exec rm -rf {} + 2>/dev/null || true && \
    find /usr/local/lib -type d -name "tests" -exec rm -rf {} + 2>/dev/null || true && \
    find /usr/local/lib -type d -name "test" -exec rm -rf {} + 2>/dev/null || true

COPY jupyterhub_config.py /srv/jupyterhub/jupyterhub_config.py
COPY ontomind_jwt_auth.py /srv/jupyterhub/ontomind_jwt_auth.py

CMD ["jupyterhub", "-f", "/srv/jupyterhub/jupyterhub_config.py"]
