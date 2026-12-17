#!/usr/bin/env bash
# =============================================================================
# check-flyway-orphans.sh —— 升级前检查 Flyway「孤儿迁移」并（可选）清理
#
# 背景：某次迁移文件在应用后被改名（V123 → V124），导致已部署库的
#       flyway_schema_history 里残留 version=123，而当前代码里没有 V123。
#       升级时 Flyway 校验报 "Detected applied migration not resolved locally: 123"，
#       并连锁 entityManagerFactory 起不来、server 不健康。
#
# 原理：孤儿 = 库里已应用、但部署镜像里不存在的版本号。
#       （库里缺的版本号是「待补跑」的正常迁移，不算孤儿，这里不会误报。）
#       另外打基线记录（type=BASELINE，baseline-version: 0 → version=0）不是真实迁移，已在查询里排除。
#
# 用法（在含 docker-compose.yml 的部署目录下运行）：
#   ./check-flyway-orphans.sh            # 只读检查，报告孤儿版本
#   ./check-flyway-orphans.sh --fix      # 检查并删除「已知安全」的孤儿（当前仅 123）
#
# 环境变量（可选覆盖）：
#   COMPOSE_CMD    compose 命令          （默认 "docker compose"）
#   SERVER_IMAGE   server 镜像名          （默认 "ontomind/server:latest"）
#   PG_SERVICE     compose 里 postgres 服务名（默认 "postgres"）
#   PG_USER        PG 用户               （默认 "ontomind"）
#   PG_DB          PG 库名               （默认 "ontomind"）
#   DB_PASSWORD    PG 密码（默认走容器内 socket trust，通常无需）
#
# 退出码：0=无孤儿（或已修复）；1=发现安全孤儿但未 --fix；2=存在未知孤儿需人工；3=环境异常
# =============================================================================
set -euo pipefail

COMPOSE_CMD="${COMPOSE_CMD:-docker compose}"
SERVER_IMAGE="${SERVER_IMAGE:-ontomind/server:latest}"
PG_SERVICE="${PG_SERVICE:-postgres}"
PG_USER="${PG_USER:-ontomind}"
PG_DB="${PG_DB:-ontomind}"

FIX_MODE=0
[[ "${1:-}" == "--fix" ]] && FIX_MODE=1

# 已知安全的孤儿版本号：删除后不会丢 schema 变更（其内容已由更高版本覆盖，或本身幂等）。
# 仅 V123（定时任务去重迁移，V123/V124 同内容幂等）。以后若再出现类似改名，先人工确认再往这里加。
SAFE_ORPHANS=("123")

log()  { printf '%s\n' "$*"; }
warn() { printf '⚠️  %s\n' "$*" >&2; }
err()  { printf '❌  %s\n' "$*" >&2; }

# 在 postgres 容器内跑一条 SQL，输出无表头、无对齐（-At）
psql_exec() {
  local sql="$1"
  local extra=()
  [[ -n "${DB_PASSWORD:-}" ]] && extra=(-e "PGPASSWORD=$DB_PASSWORD")
  $COMPOSE_CMD exec -T "${extra[@]}" "$PG_SERVICE" psql -U "$PG_USER" -d "$PG_DB" -Atc "$sql"
}

# ---- 1) 部署镜像里实际存在的迁移版本号（从镜像里读，自动适配后续新增 V125/V126...）----
if ! valid_versions=$(docker run --rm --pull never --entrypoint sh "$SERVER_IMAGE" -c \
      "ls /app/exploded/BOOT-INF/classes/db/migration/ 2>/dev/null | grep -oE '^V[0-9]+' | sed 's/^V//'"); then
  err "无法从镜像 $SERVER_IMAGE 读取迁移版本列表。请确认镜像已加载，且含 /app/exploded/BOOT-INF/classes/db/migration/。"
  exit 3
fi
[[ -z "$valid_versions" ]] && { err "镜像里没找到任何 V*.sql 迁移文件。"; exit 3; }

# ---- 2) 确保 postgres 在运行（幂等；update 流程里 postgres 已由 init_polaris 拉起）----
$COMPOSE_CMD up -d --pull never "$PG_SERVICE" >/dev/null 2>&1 || true
for _ in $(seq 1 30); do
    if $COMPOSE_CMD exec -T "$PG_SERVICE" pg_isready -U "$PG_USER" -d "$PG_DB" >/dev/null 2>&1; then
        break
    fi
    sleep 2
done

# ---- 3) 库里已应用的版本号（无 flyway_schema_history = 全新库，直接判安全）----
has_table=$(psql_exec "SELECT to_regclass('public.flyway_schema_history');")
if [[ "$has_table" != *"flyway_schema_history"* ]]; then
  log "✅ 库中尚无 flyway_schema_history（全新库），无需处理，可安全升级。"
  exit 0
fi

# 注意排除 type='BASELINE' 的打基线记录：baseline-on-migrate + baseline-version: 0 会在非空 schema
# 上写入 version=0、type=BASELINE 的标记行，它不是真实迁移，镜像里也不会有 V0 文件，须跳过。
applied_versions=$(psql_exec "SELECT version FROM flyway_schema_history WHERE version IS NOT NULL AND success = true AND type <> 'BASELINE';")

# ---- 4) 计算孤儿 = applied - valid ----
orphans=""
if [[ -n "$applied_versions" ]]; then
  orphans=$(comm -23 \
    <(printf '%s\n' "$applied_versions" | sort -u) \
    <(printf '%s\n' "$valid_versions"   | sort -u))
fi

if [[ -z "$orphans" ]]; then
  log "✅ 无孤儿迁移，可安全升级。"
  exit 0
fi

log "发现孤儿迁移版本（库里已应用、镜像里不存在）："
printf '%s\n' "$orphans" | sed 's/^/  - /'

rc=0
while IFS= read -r v; do
  [[ -z "$v" ]] && continue
  is_safe=0
  for s in "${SAFE_ORPHANS[@]}"; do [[ "$v" == "$s" ]] && is_safe=1; done

  if [[ "$is_safe" == "1" ]]; then
    if [[ "$FIX_MODE" == "1" ]]; then
      psql_exec "DELETE FROM flyway_schema_history WHERE version = '$v';" >/dev/null
      log "🧹 已删除安全孤儿 version=$v"
    else
      log "  ↳ version=$v 是已知安全孤儿，加 --fix 可自动删除"
      rc=1
    fi
  else
    warn "version=$v 是未知孤儿，禁止自动删除 —— 需人工核查它是否改过 schema（若真改过，删记录会缺列）"
    rc=2
  fi
done <<< "$orphans"

if [[ "$FIX_MODE" == "1" && "$rc" == "0" ]]; then
  log "✅ 孤儿已清理，可安全升级。"
fi
exit "$rc"
