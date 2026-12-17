#!/bin/sh
set -e

# Fix volume permissions - Docker volumes are root-owned by default
# This runs as root before dropping to ontomind user
# Ensure directories exist before fixing permissions (Docker volumes may be empty)
mkdir -p /app/tdb2 /app/pipeline-instance /app/storage /app/logs /app/tmp /app/redis-data /app/backups
if [ -d "/app/tdb2" ]; then
    chown -R ontomind:ontomind /app/tdb2
fi
if [ -d "/app/pipeline-instance" ]; then
    chown -R ontomind:ontomind /app/pipeline-instance
fi
if [ -d "/app/storage" ]; then
    chown -R ontomind:ontomind /app/storage
fi
if [ -d "/app/logs" ]; then
    chown -R ontomind:ontomind /app/logs
fi
if [ -d "/app/tmp" ]; then
    chown -R ontomind:ontomind /app/tmp
fi
if [ -d "/app/redis-data" ]; then
    chown -R ontomind:ontomind /app/redis-data
fi
if [ -d "/app/backups" ]; then
    chown -R ontomind:ontomind /app/backups
fi

# Docker socket group membership: 让 ontomind 用户能访问宿主 docker.sock，
# 供在线恢复流程停起 knowledge/notebook/jupyterhub 等容器使用。
# 宿主 socket 属组有两种情况：
#   - Linux 服务器：root:docker（GID 因宿主而异，如 999）
#   - Docker Desktop：root:root（GID=0）
# su-exec 会调用 initgroups() 重建补充组列表，因此必须在 /etc/group 里存在
# 与 socket GID 一致的组并包含 ontomind。GID=0 时即 root 组（已存在），直接加入。
# 无 socket 挂载时静默跳过。
if [ -S /var/run/docker.sock ]; then
    SOCK_GID=$(stat -c '%g' /var/run/docker.sock 2>/dev/null || echo "")
    if [ -n "$SOCK_GID" ]; then
        # 该 GID 若无对应组则创建 hostdocker（GID=0 时 root 组已存在，无需创建）
        if ! grep -q ":${SOCK_GID}:" /etc/group 2>/dev/null; then
            addgroup -g "$SOCK_GID" hostdocker 2>/dev/null || true
        fi
        HOST_GROUP=$(awk -F: -v gid="$SOCK_GID" '$3==gid {print $1; exit}' /etc/group 2>/dev/null)
        if [ -n "$HOST_GROUP" ]; then
            addgroup ontomind "$HOST_GROUP" 2>/dev/null || true
        fi
    fi
fi

# Drop to ontomind user and execute the real command
# su-exec: Alpine; runuser: Ubuntu/Debian (part of util-linux)
# 使用解包后的目录布局（类以普通文件加载，比嵌套 jar 快），主类直接指定
APP_CLASSPATH="/app/exploded/BOOT-INF/classes:/app/exploded/BOOT-INF/lib/*"
if command -v su-exec >/dev/null 2>&1; then
    exec su-exec ontomind java $JAVA_OPTS -cp "$APP_CLASSPATH" com.ontomind.OntoMindApplication
else
    exec runuser -u ontomind -- java $JAVA_OPTS -cp "$APP_CLASSPATH" com.ontomind.OntoMindApplication
fi
