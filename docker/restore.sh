#!/bin/bash
# =============================================================
# OntoMind 离线数据恢复脚本（停服务 → 恢复 → 起服务）
#
# 背景：TDB2（Jena 三元组）与 notebooks/jupyterhub（JupyterHub）由运行中的
#       服务持有文件锁，Web UI 的在线恢复无法安全覆盖它们——强写会导致
#       「先清空再拷贝失败」的数据损坏（丢数据）。因此完整恢复必须离线进行：
#       先停掉相关应用服务，再恢复文件，最后重启服务。
#
# 用法:
#   ./restore.sh <backup.zip | backup.tar.gz>
#
#   支持两种备份格式:
#     - .zip    ：Web UI「数据恢复」导出的备份（backup_YYYYMMDD_HHMMSS.zip）
#     - .tar.gz ：脚本 ./backup.sh 生成的备份
#
# 说明:
#   - minio-storage（对象存储）无需停服，本脚本不处理，仍由 Web UI 在线恢复。
#   - 需要宿主机已安装 unzip（处理 .zip）与 docker。
#   - 恢复 PostgreSQL 后会校验时区迁移标记（mdp_schema_migrations）：若备份里的数据
#     已是北京时间、却缺少标记行，启动时的 UTC→北京时间迁移会再 +8h（不可逆），
#     此时脚本会停下并提示处理办法。确认无需理会时用 ALLOW_TZ_DRIFT=1 强行继续。
# =============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

# 加载 .env（数据库 / Redis / MinIO 密码等）
if [ -f "$SCRIPT_DIR/.env" ]; then
  set -a
  source "$SCRIPT_DIR/.env"
  set +a
fi

# 回拷辅助容器：目录组件用应用镜像（含 ontomind 用户，chown 回写所有权）；Redis 用其自身镜像。

# 需要停掉的「应用服务」（数据存储 postgres / redis / minio / oxirs / polaris 保持运行）
APP_SERVICES=(ontomind-nginx ontomind-server ontomind-agent ontomind-mcp ontomind-ray ontomind-notebook ontomind-jupyterhub)

BACKUP_FILE="${1:-}"
if [ -z "$BACKUP_FILE" ] || [ ! -f "$BACKUP_FILE" ]; then
  echo "用法: ./restore.sh <backup.zip | backup.tar.gz>"
  echo ""
  echo "可用备份:"
  ls -lh ./backups/*.zip ./backups/*.tar.gz 2>/dev/null || echo "  (无)"
  exit 1
fi

# 解压到临时目录
RESTORE_DIR=$(mktemp -d)
case "$BACKUP_FILE" in
  *.zip)
    command -v unzip >/dev/null 2>&1 || { echo "缺少 unzip，请先安装: sudo apt-get install -y unzip"; exit 1; }
    unzip -q -o "$BACKUP_FILE" -d "$RESTORE_DIR" ;;
  *.tar.gz|*.tgz)
    tar -xzf "$BACKUP_FILE" -C "$RESTORE_DIR" ;;
  *)
    echo "不支持的文件格式（仅支持 .zip / .tar.gz）: $BACKUP_FILE"
    exit 1 ;;
esac

# 脚本备份（tar.gz）含单一顶层时间戳目录时，内容在其下
SRC="$RESTORE_DIR"
if [ ! -f "$SRC/database.sql" ] && [ ! -d "$SRC/tdb2" ] && [ ! -d "$SRC/storage" ]; then
  FIRST_SUB=$(find "$RESTORE_DIR" -mindepth 1 -maxdepth 1 -type d | head -1)
  [ -n "$FIRST_SUB" ] && SRC="$FIRST_SUB"
fi

echo "=========================================="
echo "OntoMind 离线数据恢复"
echo "备份文件: $BACKUP_FILE"
echo "=========================================="

# 解析容器内挂载路径对应的数据卷名（容器停止后 inspect 仍可用）
resolve_volume() {
  local container="$1" mount_path="$2"
  docker inspect "$container" --format "{{range .Mounts}}{{if eq .Destination \"$mount_path\"}}{{.Name}}{{end}}{{end}}" 2>/dev/null
}

# 清空数据卷并回拷目录内容（tdb2 / notebooks / jupyterhub / storage 等目录组件）
restore_volume_dir() {
  local container="$1" mount_path="$2" src_dir="$3" label="$4"
  local vol
  vol="$(resolve_volume "$container" "$mount_path")"
  if [ -z "$vol" ]; then
    echo "  ⚠ [$label] 无法解析数据卷 $mount_path，跳过"
    return 1
  fi
  # 通过 stdin 流式回写（避免宿主路径在 Windows Docker Desktop 下挂载失效），
  # 以 root 清空后 chown 回 ontomind 用户，保证容器内 ontomind 可读写。
  tar -C "$src_dir" -cf - . | docker run --rm -i --user 0:0 --entrypoint sh ontomind/server:latest \
    -c 'find /data -mindepth 1 -delete 2>/dev/null; tar -xf - -C /data; chown -R ontomind:ontomind /data'
  echo "  ✓ [$label] 已恢复"
}

# 记录已停止的服务，供异常退出时兜底重启
STOPPED=()
SKIP_RESTART=0   # 时区校验拦下时置 1：不能重启服务（启动迁移会重复偏移）
stop_app() {
  for c in "${APP_SERVICES[@]}"; do
    if docker ps -q -f "name=^/${c}$" | grep -q .; then
      docker stop "$c" >/dev/null && STOPPED+=("$c")
    fi
  done
}
restart_app() {
  for c in "${STOPPED[@]}"; do
    docker start "$c" >/dev/null 2>&1 || true
  done
}

# ── 时区迁移标记校验 ──────────────────────────────────────────
# ontomind-mcp / ontomind-ray 启动时会把历史时间戳按 UTC → 北京时间 +8h 迁移一次，
# 并写 mdp_schema_migrations 标记行去重。整库 pg_dump 的备份自带标记表，恢复后是
# 自洽的；但手工拼的备份（只 dump 数据表、没带标记表）会出现「数据已是北京时间、
# 标记却缺失」，服务一启动就再 +8h，且新标记一写就再也纠不回来。故启动前先校验。
#
# 判定与 database.py 的 _detect_already_cn 一致：UTC 存储时最新时间戳必然 ≤
# 此刻 - 8h，故「最新值 > 此刻 - 8h + 2h 时钟余量（即此刻 - 6h）」的表只可能是
# 已经是北京时间。表闲置超过 6h 时两种状态数值重叠、无法区分，按「会迁移」放行。
TZ_MARKERS=(
  "fix_tz_utc_to_cn_mcp_v1|mdp_notebook|greatest(created_at, updated_at)|UPDATE mdp_notebook SET created_at = created_at + interval '8 hours', updated_at = updated_at + interval '8 hours'"
  "fix_tz_utc_to_cn_mcp_v1|mdp_notebook_model_config|updated_at|UPDATE mdp_notebook_model_config SET updated_at = updated_at + interval '8 hours'"
  "fix_tz_utc_to_cn_mcp_v1|mdp_polaris_sync_log|last_synced_at|UPDATE mdp_polaris_sync_log SET last_synced_at = last_synced_at + interval '8 hours'"
  "fix_tz_utc_to_cn_ray_v1|mdp_ray_job|greatest(created_at, updated_at, started_at, completed_at)|UPDATE mdp_ray_job SET created_at = created_at + interval '8 hours', updated_at = updated_at + interval '8 hours', started_at = started_at + interval '8 hours', completed_at = completed_at + interval '8 hours'"
)

psql_ro() {
  docker exec -i ontomind-postgres psql -tAq -F '|' -U ontomind -d ontomind \
    -v ON_ERROR_STOP=1 -c "$1"
}

verify_tz_migration_marker() {
  local now_cn spec marker table probe update_sql row latest verdict
  local drift_tables=() drift_markers=() migrate_tables=() migrate_sqls=()

  if ! now_cn=$(psql_ro "SELECT now() at time zone 'Asia/Shanghai'"); then
    echo "  ⚠ 无法查询 PostgreSQL，跳过时区迁移标记校验"
    return 0
  fi

  if [ "$(psql_ro "SELECT to_regclass('public.mdp_schema_migrations') IS NOT NULL")" != "t" ]; then
    echo "  ℹ 该备份不含 mdp_schema_migrations（标记表为较新版本引入）"
    echo "    数据是迁移前的 UTC 时间戳，应用启动时会自动 +8h 转为北京时间，无需处理"
    return 0
  fi

  for spec in "${TZ_MARKERS[@]}"; do
    IFS='|' read -r marker table probe update_sql <<<"$spec"
    if [ "$(psql_ro "SELECT 1 FROM mdp_schema_migrations WHERE id = '$marker'")" = "1" ]; then
      continue
    fi
    # 表可能还没被创建过（对应服务从未启动），此时无需处理
    if [ "$(psql_ro "SELECT to_regclass('public.$table') IS NOT NULL")" != "t" ]; then
      continue
    fi
    row=$(psql_ro "SELECT coalesce(max($probe)::text, '(空表)'),
                           CASE WHEN max($probe) > ((now() at time zone 'Asia/Shanghai') - interval '6 hours')
                                THEN 'drift' ELSE 'migrate' END
                    FROM $table")
    IFS='|' read -r latest verdict <<<"$row"
    if [ "$verdict" = "drift" ]; then
      drift_tables+=("$table（最新 $latest）")
      case " ${drift_markers[*]-} " in
        *" $marker "*) ;;
        *) drift_markers+=("$marker") ;;
      esac
    else
      migrate_tables+=("$table（最新 $latest）")
      migrate_sqls+=("$update_sql")
    fi
  done

  if [ "${#migrate_tables[@]}" -gt 0 ] && [ "${#drift_markers[@]}" -eq 0 ]; then
    echo "  ℹ 以下表缺少迁移标记，但数据仍是迁移前的 UTC 时间戳，启动时会 +8h（正常）"
    printf '    - %s\n' "${migrate_tables[@]}"
    return 0
  fi
  if [ "${#drift_markers[@]}" -eq 0 ]; then
    return 0
  fi

  echo ""
  echo "  ✗ 时区校验未通过（当前北京时间 $now_cn）：以下表的数据已是北京时间，却缺少迁移标记"
  printf '    - %s\n' "${drift_tables[@]}"
  echo "      缺失标记: ${drift_markers[*]}"
  echo ""
  echo "  这通常是备份只 dump 了数据表、没带 mdp_schema_migrations 所致。"
  echo "  处理完（重新跑本脚本或手动起服务）后即可恢复："
  echo ""
  echo "   A) 确认数据已是北京时间（多数情况）→ 补写标记，让启动迁移跳过："
  for m in "${drift_markers[@]}"; do
    echo "      docker exec -i ontomind-postgres psql -U ontomind -d ontomind -c \\"
    echo "        \"INSERT INTO mdp_schema_migrations (id, applied_at) VALUES ('$m', now() at time zone 'Asia/Shanghai') ON CONFLICT DO NOTHING\""
  done
  if [ "${#migrate_tables[@]}" -gt 0 ]; then
    echo ""
    echo "   B) 若下面这些表其实仍是 UTC（不是北京时间），补标记会让它们漏掉 +8h，需手工补："
    printf '    - %s\n' "${migrate_tables[@]}"
    for s in "${migrate_sqls[@]}"; do
      echo "      docker exec -i ontomind-postgres psql -U ontomind -d ontomind -c \"$s\""
    done
  fi

  if [ "${ALLOW_TZ_DRIFT:-0}" = "1" ]; then
    echo ""
    echo "  ⚠ ALLOW_TZ_DRIFT=1：按你的要求跳过该校验继续恢复（服务启动时可能再 +8h）"
    return 0
  fi

  echo ""
  echo "  ======================================================"
  echo "  ⚠ 已停止的应用服务【不会自动重启】，以免启动迁移重复偏移"
  if [ "${#STOPPED[@]}" -gt 0 ]; then
    echo "    处理完毕后手动拉起: docker start ${STOPPED[*]}"
  fi
  echo "    确认无需处理可重跑: ALLOW_TZ_DRIFT=1 ./restore.sh <备份文件>"
  echo "  ======================================================"
  SKIP_RESTART=1
  exit 1
}

# ── IAM 服务主体种子兜底补种 ─────────────────────────────────
# restore 先 DROP SCHEMA public 再灌整库 dump。若备份早于 V143（IAM 表尚未建）则跳过，
# 交给重启后 Flyway（V143→V157）建表 + 补种；若备份已含 IAM 表但种子行缺失（restore /
# 手工删行导致），这里幂等补回，避免 agent 调 MCP 工具时 CurrentSubject 解析不到
# internal-service 而报「未认证」。与 V157__backfill_service_principal_seed.sql 保持同款 SQL。
backfill_iam_service_seed() {
  if [ "$(psql_ro "SELECT to_regclass('public.iam_identity') IS NOT NULL")" != "t" ]; then
    echo "  ℹ iam_identity 表不存在（备份早于 IAM 迁移），跳过补种，重启后 Flyway 会建表+补种"
    return 0
  fi
  if docker exec -i ontomind-postgres psql -q -U ontomind -d ontomind -v ON_ERROR_STOP=1 <<'SQL'
INSERT INTO iam_identity (id, source, external_id, display_name) VALUES
  ('service-internal', 'service', 'internal-service', '内部服务'),
  ('service-agent',    'service', 'agent',           '本体智能体'),
  ('service-notebook', 'service', 'notebook',        'Notebook'),
  ('service-mcp',      'service', 'mcp',             'MCP 工具')
ON CONFLICT DO NOTHING;

INSERT INTO iam_role_assignment (id, subject_type, subject_id, role_id, scope_type, scope_id, effect) VALUES
  ('svc-internal-org-admin', 'SERVICE', 'service-internal', 'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW'),
  ('svc-agent-org-admin',    'SERVICE', 'service-agent',    'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW'),
  ('svc-notebook-org-admin', 'SERVICE', 'service-notebook', 'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW'),
  ('svc-mcp-org-admin',      'SERVICE', 'service-mcp',      'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW')
ON CONFLICT DO NOTHING;
SQL
  then
    echo "  ✓ IAM 服务主体种子已兜底补种（幂等：缺失补回 / 已存在跳过）"
  else
    echo "  ⚠ IAM 服务主体种子补种失败，重启后请确认 Flyway V157 是否已补（或手工补种）"
  fi
}

# 异常退出兜底：确保停掉的服务被重新拉起（时区校验拦下时除外）
trap 'rm -rf "$RESTORE_DIR"; if [ "$SKIP_RESTART" != "1" ] && [ "${#STOPPED[@]}" -gt 0 ]; then restart_app; fi' EXIT

echo ""
echo "[1/7] 停止应用服务（释放 TDB2 / notebooks / jupyterhub 文件锁）..."
stop_app

echo ""
echo "[2/7] 恢复 PostgreSQL 数据库..."
if [ -f "$SRC/database.sql" ]; then
  docker exec -i ontomind-postgres psql -q -U ontomind -d ontomind -v ON_ERROR_STOP=1 \
    -c "DROP SCHEMA public CASCADE; CREATE SCHEMA public;"
  # 过滤掉高版本 pg_dump 特有的 SET transaction_timeout，兼容低版本 PostgreSQL
  grep -v '^SET transaction_timeout' "$SRC/database.sql" | \
    docker exec -i ontomind-postgres psql -q -U ontomind -d ontomind -v ON_ERROR_STOP=1
  echo "  ✓ 数据库恢复完成"
  echo ""
  echo "  · IAM 服务主体种子兜底补种..."
  backfill_iam_service_seed
  echo ""
  echo "[3/7] 校验时区迁移标记（防启动迁移重复 +8h）..."
  verify_tz_migration_marker
  echo "  ✓ 时区迁移标记校验通过"
else
  echo "  ⚠ 未找到 database.sql"
fi

echo ""
echo "[4/7] 恢复 Redis 数据..."
if [ -f "$SRC/redis.rdb" ]; then
  REDIS_STOPPED=0
  if docker ps -q -f "name=^/ontomind-redis$" | grep -q .; then
    docker stop ontomind-redis >/dev/null
    REDIS_STOPPED=1
  fi
  vol_redis="$(resolve_volume ontomind-redis /data)"
  if [ -n "$vol_redis" ]; then
    # 清空 /data（移除可能存在的 appendonly.aof，避免旧 AOF 覆盖新 RDB）后放入新 RDB，
    # 同样用 stdin 流式写入避免 Windows 宿主路径挂载问题，并 chown 回 redis 用户。
    REDIS_IMAGE="$(docker inspect ontomind-redis --format '{{.Config.Image}}' 2>/dev/null)"
    [ -z "$REDIS_IMAGE" ] && REDIS_IMAGE="redis:7.4-alpine"
    tar -C "$SRC" -cf - redis.rdb | docker run --rm -i --user 0:0 --entrypoint sh "$REDIS_IMAGE" \
      -c 'find /data -mindepth 1 -delete 2>/dev/null; tar -xf - -C /data; mv /data/redis.rdb /data/dump.rdb; chown -R redis:redis /data'
    echo "  ✓ Redis 恢复完成"
  else
    echo "  ⚠ 无法解析 Redis 数据卷，跳过"
  fi
  [ "$REDIS_STOPPED" = "1" ] && docker start ontomind-redis >/dev/null
else
  echo "  ⚠ 未找到 redis.rdb"
fi

echo ""
echo "[5/7] 恢复文件存储（storage）..."
if [ -d "$SRC/storage" ]; then
  restore_volume_dir ontomind-server /app/storage "$SRC/storage" "storage"
else
  echo "  ⚠ 未找到 storage/"
fi

echo ""
echo "[6/7] 恢复 TDB2 三元组（离线，安全）..."
if [ -d "$SRC/tdb2" ]; then
  restore_volume_dir ontomind-server /app/tdb2 "$SRC/tdb2" "tdb2"
else
  echo "  ⚠ 未找到 tdb2/"
fi

echo ""
echo "[7/7] 恢复工作区目录（notebooks / jupyterhub）..."
if [ -d "$SRC/notebooks" ]; then
  restore_volume_dir ontomind-server /app/notebooks "$SRC/notebooks" "notebooks"
else
  echo "  ⚠ 未找到 notebooks/"
fi
if [ -d "$SRC/jupyterhub" ]; then
  restore_volume_dir ontomind-server /app/jupyterhub "$SRC/jupyterhub" "jupyterhub"
else
  echo "  ⚠ 未找到 jupyterhub/"
fi

if [ -d "$SRC/minio-storage" ]; then
  echo "  ⚠ 备份含 minio-storage（对象存储）。该组件无需停服，请通过 Web UI「数据恢复」在线恢复（minio 服务保持运行）。"
fi

echo ""
echo "=========================================="
echo "数据恢复完成，正在重启应用服务..."
restart_app
STOPPED=()
echo ""
echo "完成！Jena/Fuseki 与 JupyterHub 将重新加载已恢复的数据。"
echo "=========================================="
