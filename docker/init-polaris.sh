#!/bin/bash
# =============================================================
# Polaris 持久化 - 一次性初始化脚本（幂等，可重复执行）
#
# 职责（relational-jdbc 模式三件套，缺哪步补哪步）：
#   1) 幂等创建 polaris 独立库（正常已由 postgres 首次初始化自动建，这里兜底）
#   2) 生成 RSA 签名密钥对到 polaris_keys 卷（已存在则跳过；polaris 据此重启不失效 token）
#   3) admin-tool bootstrap 建 realm + root + service_admin（polaris_schema.entities 已存在则跳过）
#
# 用法:
#   ./init-polaris.sh                          # 主 compose（amd64）
#   ./init-polaris.sh -f arm64/docker-compose.yml   # arm64 部署
#   DB_PASSWORD=xxx ./init-polaris.sh          # 覆盖数据库密码
#
# 说明:
#   - 需先 `docker compose up -d postgres`（postgres 就绪，已建 ontomind 库）。
#   - 需能拉取 apache/polaris-admin-tool:1.5.0（或先跑 pull-public-images.sh 预拉）；RSA 密钥用宿主机 openssl 生成。
#   - 跑完后若 polaris 容器此前缺密钥，需 `docker restart ontomind-polaris` 加载持久密钥。
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

# 加载 .env（数据库密码等）
if [ -f "$SCRIPT_DIR/.env" ]; then
  set -a
  source "$SCRIPT_DIR/.env"
  set +a
fi

# 可选 compose 文件（决定 project name / 卷名前缀）：默认主 compose，arm64 部署传 -f arm64/docker-compose.yml
COMPOSE_FILE="${SCRIPT_DIR}/docker-compose.yml"
while [[ $# -gt 0 ]]; do
  case "$1" in
    -f|--compose-file) COMPOSE_FILE="${SCRIPT_DIR}/$2"; shift 2 ;;
    *) shift ;;
  esac
done
PROJECT="$(basename "$(dirname "$COMPOSE_FILE")")"   # docker 或 arm64

DB_PASSWORD="${DB_PASSWORD:-ontomind_prod_2026}"
POLARIS_REALM="${POLARIS_REALM:-POLARIS}"
POLARIS_ROOT_SECRET="${POLARIS_ROOT_SECRET:-ontomind_polaris_2026}"
ADMIN_TOOL_IMAGE="${ADMIN_TOOL_IMAGE:-apache/polaris-admin-tool:1.5.0}"

# 卷名/网络名优先从实际环境解析，找不到再按 project name 推导（主=docker，arm64=arm64）
POLARIS_KEYS_VOL="$(docker volume ls -q -f 'name=polaris_keys' | head -1)"
[ -z "$POLARIS_KEYS_VOL" ] && POLARIS_KEYS_VOL="${PROJECT}_polaris_keys"
NETWORK="$(docker inspect ontomind-postgres --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}' 2>/dev/null | head -1)"
[ -z "$NETWORK" ] && NETWORK="${PROJECT}_ontomind-net"

# ── 1. 幂等建 polaris 库 ─────────────────────────────────────
echo "[1/3] 确保 polaris 库存在..."
docker exec -i ontomind-postgres psql -U ontomind -d ontomind >/dev/null <<'SQL'
SELECT 'CREATE DATABASE polaris'
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname='polaris')
\gexec
SQL
echo "  ✓ polaris 库就绪"

# ── 2. 生成 RSA 密钥对（已存在则跳过）──────────────────────────
# 用宿主机 openssl 直接写入卷挂载点：alpine / nginx-alpine / temurin-jre-alpine 等
# 基础镜像都不含 openssl CLI（离线无法 apk add），前端镜像只有 libssl 运行时库、无 openssl 命令。
echo "[2/3] 生成 RSA 签名密钥对（若缺失）..."
KEYS_DIR="$(docker volume inspect "$POLARIS_KEYS_VOL" --format '{{.Mountpoint}}' 2>/dev/null || true)"
[ -z "$KEYS_DIR" ] && KEYS_DIR="/var/lib/docker/volumes/$POLARIS_KEYS_VOL/_data"
if [ -f "$KEYS_DIR/private.key" ] && [ -f "$KEYS_DIR/public.key" ]; then
  echo "  ✓ 密钥对已存在，跳过"
else
  command -v openssl >/dev/null 2>&1 || { echo "  ✗ 宿主机缺少 openssl，请先安装（yum/apt install openssl）后重跑" >&2; exit 1; }
  openssl genpkey -algorithm RSA -out "$KEYS_DIR/private.key" -pkeyopt rsa_keygen_bits:2048
  openssl pkey -in "$KEYS_DIR/private.key" -pubout -out "$KEYS_DIR/public.key"
  chmod 644 "$KEYS_DIR/private.key" "$KEYS_DIR/public.key"
  echo "  ✓ 密钥对已生成（$KEYS_DIR/private.key, public.key）"
fi

# ── 3. admin-tool bootstrap（realm 已存在则跳过）──────────────
echo "[3/3] bootstrap realm（若缺失）..."
if docker exec -i ontomind-postgres psql -tA -U ontomind -d polaris \
    -c "SELECT to_regclass('polaris_schema.entities') IS NOT NULL" 2>/dev/null | grep -q '^t$'; then
  echo "  ✓ realm 已 bootstrap（polaris_schema.entities 已存在），跳过"
else
  docker run --rm --network "$NETWORK" \
    -e POLARIS_PERSISTENCE_TYPE=relational-jdbc \
    -e POLARIS_PERSISTENCE_RELATIONAL_JDBC_DATABASE_TYPE=postgresql \
    -e QUARKUS_DATASOURCE_DB_KIND=postgresql \
    -e QUARKUS_DATASOURCE_JDBC_URL=jdbc:postgresql://postgres:5432/polaris \
    -e QUARKUS_DATASOURCE_USERNAME=ontomind \
    -e QUARKUS_DATASOURCE_PASSWORD="$DB_PASSWORD" \
    "$ADMIN_TOOL_IMAGE" bootstrap -r "$POLARIS_REALM" -c "$POLARIS_REALM,root,$POLARIS_ROOT_SECRET"
  echo "  ✓ realm 已 bootstrap"
fi

echo ""
echo "✅ Polaris 持久化初始化完成。"
echo "   若 polaris 容器正在运行且此前缺持久密钥，重启以加载:"
echo "   docker restart ontomind-polaris"
