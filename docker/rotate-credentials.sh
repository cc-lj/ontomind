#!/bin/bash
# =============================================================
# rotate-credentials.sh — 安全修改 DB / Redis / MinIO / Polaris 凭据
#
# 背景：这些凭据大多是「首卷初始化 / bootstrap 时生效」，只改 .env 不生效，
#       必须同时改数据层。本脚本按各组件机制做安全修改：
#   DB     : ALTER USER（容器本地 socket trust，无需旧密码）→ 全栈重启
#   Redis  : 删 /data/redis.conf 后重启重建（amd64；arm64 走 --requirepass 直接读新值；AOF/RDB 不受影响）
#   MinIO  : 停容器 + 删 /data/.minio.sys/config/config.json（重启按新 MINIO_ROOT_* 重建，
#            对象数据不受影响；这是改 root 凭据唯一可靠方式，只改 .env 重启不生效）
#   Polaris: DROP SCHEMA polaris_schema + 重跑 init-polaris.sh（catalog 清空，
#            页面刷新后按需重建；RSA 密钥在卷里不受影响）
#
# 用法：手动指定新密码，只改给出的组件，其余不动：
#     ./rotate-credentials.sh --apply --db-password <值>
#     ./rotate-credentials.sh --apply --redis-password <值>
#     ./rotate-credentials.sh --apply --minio-root-user <值> --minio-root-password <值>
#     ./rotate-credentials.sh --apply --polaris-root-secret <值>
#     多个可同时给；给了 --polaris-root-secret 即含 Polaris；不加 --apply 为干跑（只打印不改）。
#     例（只改 DB 和 Redis，<值> 直接换成真实值，不加尖括号不加引号）:
#         ./rotate-credentials.sh --apply --db-password MyDbPass_2026 --redis-password MyRedisPass_2026
#
# 注意:
#   - 在部署主机的 docker/ 目录执行（.env 与 docker-compose.yml 同目录），容器需已运行。
#   - --apply 末尾会 docker compose up -d --force-recreate，各服务短暂重启。
#   - 值须 URL/Shell 安全：DB/Redis/Polaris 限 [A-Za-z0-9._-]+；
#     MinIO access key 限 [A-Za-z0-9]+（3~128 位），secret key 限 [A-Za-z0-9._-]{8,}。
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

COMPOSE_FILE="$SCRIPT_DIR/docker-compose.yml"

APPLY=false
# 手动指定值（空=未指定）。只处理被指定的组件，其余不动。
M_DB=""
M_REDIS=""
M_MINIO_USER=""
M_MINIO_PASSWORD=""
M_POLARIS=""

usage() {
  cat <<'EOF'
用法（手动指定新密码，只改给出的组件）:
  ./rotate-credentials.sh --apply --db-password <值>
  ./rotate-credentials.sh --apply --redis-password <值>
  ./rotate-credentials.sh --apply --minio-root-user <值> --minio-root-password <值>
  ./rotate-credentials.sh --apply --polaris-root-secret <值>
  多个可同时给；给了 --polaris-root-secret 即含 Polaris；不加 --apply 为干跑（只打印不改）。

  例（只改 DB 和 Redis，<值> 直接换成真实值，不加尖括号不加引号）:
    ./rotate-credentials.sh --apply --db-password MyDbPass_2026 --redis-password MyRedisPass_2026

  -h|--help  打印本帮助
EOF
}

# 校验值：非空、且不以 - 开头（防止把下一个 flag 误吞成值，如 --redis-password --apply）
need_value() {
  local flag="$1" val="$2"
  if [ -z "$val" ]; then
    echo "✗ ${flag} 需要一个值（不能为空）" >&2; exit 1
  fi
  if [[ "$val" == -* ]]; then
    echo "✗ ${flag} 的值不能以 - 开头（疑似漏填值）" >&2; exit 1
  fi
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --apply)               APPLY=true; shift ;;
    --db-password)         [ $# -ge 2 ] || { echo "✗ --db-password 需要一个值" >&2; exit 1; };         need_value "--db-password" "$2";         M_DB="$2"; shift 2 ;;
    --redis-password)      [ $# -ge 2 ] || { echo "✗ --redis-password 需要一个值" >&2; exit 1; };      need_value "--redis-password" "$2";      M_REDIS="$2"; shift 2 ;;
    --minio-root-user)     [ $# -ge 2 ] || { echo "✗ --minio-root-user 需要一个值" >&2; exit 1; };     need_value "--minio-root-user" "$2";     M_MINIO_USER="$2"; shift 2 ;;
    --minio-root-password) [ $# -ge 2 ] || { echo "✗ --minio-root-password 需要一个值" >&2; exit 1; }; need_value "--minio-root-password" "$2"; M_MINIO_PASSWORD="$2"; shift 2 ;;
    --polaris-root-secret) [ $# -ge 2 ] || { echo "✗ --polaris-root-secret 需要一个值" >&2; exit 1; }; need_value "--polaris-root-secret" "$2"; M_POLARIS="$2"; shift 2 ;;
    -h|--help)             usage; exit 0 ;;
    *) echo "未知参数: $1（见 --help）" >&2; exit 1 ;;
  esac
done

# ---- 判断本次处理哪些组件（须至少指定一个）----
DO_DB=false; DO_REDIS=false; DO_MINIO=false; DO_POLARIS=false
[ -n "$M_DB" ]    && DO_DB=true
[ -n "$M_REDIS" ] && DO_REDIS=true
if [ -n "$M_MINIO_USER" ] || [ -n "$M_MINIO_PASSWORD" ]; then
  if [ -z "$M_MINIO_USER" ] || [ -z "$M_MINIO_PASSWORD" ]; then
    echo "✗ MinIO 需同时给出 --minio-root-user 与 --minio-root-password" >&2; exit 1
  fi
  DO_MINIO=true
fi
[ -n "$M_POLARIS" ] && DO_POLARIS=true

if ! $DO_DB && ! $DO_REDIS && ! $DO_MINIO && ! $DO_POLARIS; then
  echo "✗ 请至少指定一个组件的新值（见 --help）" >&2; exit 1
fi

# .env 与 compose 同目录解析（与 docker compose 的 .env 查找规则一致）
ENV_FILE="$(dirname "$COMPOSE_FILE")/.env"
[ -f "$ENV_FILE" ]     || { echo "✗ 找不到 $ENV_FILE，请在部署目录执行" >&2; exit 1; }
[ -f "$COMPOSE_FILE" ] || { echo "✗ 找不到 $COMPOSE_FILE" >&2; exit 1; }

# ---- 校验各组件新值 ----
DB_RX='^[A-Za-z0-9._-]+$'
MINIO_USER_RX='^[A-Za-z0-9]+$'
MINIO_PASSWORD_RX='^[A-Za-z0-9._-]{8,}$'

NEW_DB_PASSWORD=""; NEW_REDIS_PASSWORD=""; NEW_MINIO_ROOT_USER=""; NEW_MINIO_ROOT_PASSWORD=""; NEW_POLARIS_ROOT_SECRET=""

if $DO_DB; then
  NEW_DB_PASSWORD="$M_DB"
  [[ "$NEW_DB_PASSWORD" =~ $DB_RX ]] || { echo "✗ DB 密码仅支持字母/数字/下划线/点/连字符" >&2; exit 1; }
fi
if $DO_REDIS; then
  NEW_REDIS_PASSWORD="$M_REDIS"
  [[ "$NEW_REDIS_PASSWORD" =~ $DB_RX ]] || { echo "✗ Redis 密码仅支持字母/数字/下划线/点/连字符" >&2; exit 1; }
fi
if $DO_MINIO; then
  NEW_MINIO_ROOT_USER="$M_MINIO_USER"; NEW_MINIO_ROOT_PASSWORD="$M_MINIO_PASSWORD"
  [[ "$NEW_MINIO_ROOT_USER" =~ $MINIO_USER_RX ]] || { echo "✗ MinIO access key 仅支持字母/数字（3~128 位）" >&2; exit 1; }
  [[ "$NEW_MINIO_ROOT_PASSWORD" =~ $MINIO_PASSWORD_RX ]] || { echo "✗ MinIO secret key 至少 8 位，仅支持字母/数字/下划线/点/连字符" >&2; exit 1; }
fi
if $DO_POLARIS; then
  NEW_POLARIS_ROOT_SECRET="$M_POLARIS"
  [[ "$NEW_POLARIS_ROOT_SECRET" =~ $DB_RX ]] || { echo "✗ Polaris secret 仅支持字母/数字/下划线/点/连字符" >&2; exit 1; }
fi

echo "=============================================="
echo "凭据修改计划（$([ "$APPLY" = true ] && echo 执行 || echo 干跑)）"
echo "=============================================="
if $DO_DB;      then echo "  DB_PASSWORD         -> ${NEW_DB_PASSWORD}"; fi
if $DO_REDIS;   then echo "  REDIS_PASSWORD      -> ${NEW_REDIS_PASSWORD}"; fi
if $DO_MINIO;   then echo "  MINIO_ROOT_USER     -> ${NEW_MINIO_ROOT_USER}"; fi
if $DO_MINIO;   then echo "  MINIO_ROOT_PASSWORD -> ${NEW_MINIO_ROOT_PASSWORD}"; fi
if $DO_POLARIS; then
  echo "  POLARIS_ROOT_SECRET -> ${NEW_POLARIS_ROOT_SECRET}"
  echo "  ⚠️  将清空 polaris catalog（DROP SCHEMA），页面刷新后按需重建"
fi
echo "----------------------------------------------"

if ! $APPLY; then
  echo "干跑完成，未改动任何东西。确认后用 --apply 实际执行。"
  exit 0
fi

# ---- 容器存在性检查（只检查本次涉及的组件所依赖的容器）----
if $DO_DB || $DO_POLARIS; then
  docker inspect --format='{{.State.Running}}' ontomind-postgres 2>/dev/null | grep -q true \
    || { echo "✗ 容器 ontomind-postgres 未运行，请先启动服务" >&2; exit 1; }
fi
if $DO_REDIS; then
  docker inspect --format='{{.State.Running}}' ontomind-redis 2>/dev/null | grep -q true \
    || { echo "✗ 容器 ontomind-redis 未运行，请先启动服务" >&2; exit 1; }
fi

# ---- 更新 .env 辅助函数 ----
set_env() {
  local k="$1" v="$2"
  if grep -qE "^${k}=" "$ENV_FILE"; then
    sed -i "s|^${k}=.*|${k}=${v}|" "$ENV_FILE"
  else
    echo "${k}=${v}" >> "$ENV_FILE"
  fi
}

# ---- 1) DB：ALTER USER（本地 socket trust，无需旧密码）----
if $DO_DB; then
  echo "[DB] 修改数据库密码..."
  docker exec ontomind-postgres psql -U ontomind -d ontomind \
    -c "ALTER USER ontomind WITH PASSWORD '${NEW_DB_PASSWORD}';" >/dev/null
fi

# ---- 2) Redis：删 conf 让重启重建 ----
if $DO_REDIS; then
  echo "[Redis] 清除旧密码配置（amd64=删 redis.conf；arm64=重启读新 --requirepass）..."
  docker exec ontomind-redis rm -f /data/redis.conf
fi

# ---- 3) 写回 .env ----
echo "[env] 更新 .env ..."
if $DO_DB;      then set_env DB_PASSWORD "$NEW_DB_PASSWORD"; fi
if $DO_REDIS;   then set_env REDIS_PASSWORD "$NEW_REDIS_PASSWORD"; fi
if $DO_MINIO;   then set_env MINIO_ROOT_USER "$NEW_MINIO_ROOT_USER"; set_env MINIO_ROOT_PASSWORD "$NEW_MINIO_ROOT_PASSWORD"; fi
if $DO_POLARIS; then set_env POLARIS_ROOT_SECRET "$NEW_POLARIS_ROOT_SECRET"; fi

# ---- 4) MinIO：停容器 + 清 config（使新 root 凭据在重启时重建）----
# root 凭据只在首次启动写进 /data/.minio.sys/config/config.json，之后改 .env 重启不生效；
# 故必须删掉 config.json 让 MinIO 按新 MINIO_ROOT_* 重建（对象数据在 .minio.sys 之外，不受影响）。
if $DO_MINIO; then
  echo "[MinIO] 停止并清除旧 root 凭据（/data/.minio.sys/config/config.json）..."
  if docker inspect ontomind-minio >/dev/null 2>&1; then
    docker compose -f "$COMPOSE_FILE" stop minio >/dev/null
    docker run --rm --volumes-from ontomind-minio --entrypoint sh postgres:16-alpine \
      -c 'rm -f /data/.minio.sys/config/config.json'
  fi
fi

# ---- 5) Polaris：清库 + 重建（须在重启前完成，避免 polaris 空 schema 启动）----
if $DO_POLARIS; then
  echo "[Polaris] 清空 catalog（DROP SCHEMA）并重跑 bootstrap..."
  docker exec -i ontomind-postgres psql -U ontomind -d polaris \
    -c "DROP SCHEMA IF EXISTS polaris_schema CASCADE;" >/dev/null
  ./init-polaris.sh
fi

# ---- 6) 重启全栈（让所有服务用新凭据重连；polaris 以重建后的 catalog 启动）----
echo "[restart] 全栈重启使新凭据生效..."
docker compose -f "$COMPOSE_FILE" up -d --force-recreate --pull never

echo ""
echo "✅ 凭据修改完成。本次改动的新值（仅本次回显，请自行记录）:"
if $DO_DB;      then echo "   DB_PASSWORD         = ${NEW_DB_PASSWORD}"; fi
if $DO_REDIS;   then echo "   REDIS_PASSWORD      = ${NEW_REDIS_PASSWORD}"; fi
if $DO_MINIO;   then echo "   MINIO_ROOT_USER     = ${NEW_MINIO_ROOT_USER}"; echo "   MINIO_ROOT_PASSWORD = ${NEW_MINIO_ROOT_PASSWORD}"; fi
if $DO_POLARIS; then echo "   POLARIS_ROOT_SECRET = ${NEW_POLARIS_ROOT_SECRET}"; echo "⚠️  Polaris catalog 已重建，页面刷新后会按需重建表。"; fi

if $DO_MINIO; then
  echo ""
  echo "⚠️  MinIO 提醒：已清 config 并按新 root 凭据重建，请登录 MinIO 控制台或用 mc 验证新凭据；对象数据不受影响。"
fi
