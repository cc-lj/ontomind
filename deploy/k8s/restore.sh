#!/bin/bash
# =============================================================
# OntoMind k8s 离线数据恢复脚本（停应用服务 → 恢复 → 起服务）
#
# 背景：TDB2（Jena 三元组）与 notebooks/jupyterhub 由运行中的服务持有文件锁，
#       Web UI 的在线恢复无法安全覆盖它们；完整恢复必须离线进行：先停掉相关
#       应用服务，再恢复文件，最后重启服务（见 docker/restore.sh 同源说明）。
#
# 用法:
#   ./restore.sh <backup.zip>
#
#   备份来源：Web UI「备份恢复管理」在 k8s 下备份产物写 MinIO（backup/{backupId}.zip），
#   从页面「下载」得到 zip 后传回本机执行本脚本；也可用 mc 拉取：
#     mc alias set ontomind http://<minio>:9000 <ak> <sk>
#     mc cp ontomind/ontomind-files/backup/<backupId>.zip ./backup.zip
#
# 说明:
#   - minio-storage（对象存储）无需停服，本脚本不处理，仍由 Web UI「数据恢复」在线恢复。
#   - 恢复 PostgreSQL 后校验时区迁移标记（mdp_schema_migrations），防启动迁移重复 +8h；
#     确认无需理会时用 ALLOW_TZ_DRIFT=1 强行继续（同 docker/restore.sh）。
#   - 前置：本机已装 kubectl 且能访问目标集群；默认命名空间 ontomind（NAMESPACE 覆盖）。
# =============================================================
set -euo pipefail

NAMESPACE="${NAMESPACE:-ontomind}"

# 应用侧服务（停止/重启）；数据存储 postgres/redis/minio/oxirs/polaris 保持运行。
# server-failover 控制器须最先停、最后起，否则它会在 server-primary 缩容时触发翻转，
# 与恢复过程互相打架。
APP_STS=(server-primary server-standby)
APP_DEPLOY=(server-failover agent dots mcp mcp-syncer ray ray-scheduler notebook jupyterhub web-frontend gateway)

# 辅助镜像（PVC 回拷用）：目录组件用 server 镜像（含 ontomind 用户，chown 回写所有权），
# Redis 用其自身镜像（含 redis 用户），PG 用 postgres 镜像（含 psql）。
SERVER_IMAGE="${SERVER_IMAGE:-ontomind/server:latest}"
REDIS_IMAGE="${REDIS_IMAGE:-redis:7.4-alpine}"
PG_IMAGE="${PG_IMAGE:-postgres:16-alpine}"

BACKUP_FILE="${1:-}"
if [ -z "$BACKUP_FILE" ] || [ ! -f "$BACKUP_FILE" ]; then
  echo "用法: ./restore.sh <backup.zip>"
  echo ""
  echo "可用备份:"
  ls -lh ./backups/*.zip 2>/dev/null || echo "  (无；请先从 Web UI 下载备份 zip，或用 mc 从 MinIO 拉取)"
  exit 1
fi

# ── PG 凭据不落脚本：由 PG 辅助 pod 经 secretKeyRef 注入 PGPASSWORD ──
PG_USER="ontomind"
PG_DB="ontomind"
PG_SVC="postgres-rw"   # CNPG 读写端点，始终指向主库

# ── 解压备份到临时目录 ──────────────────────────────────────────
command -v unzip >/dev/null 2>&1 || { echo "缺少 unzip，请先安装"; exit 1; }
RESTORE_DIR="$(mktemp -d)"
unzip -q -o "$BACKUP_FILE" -d "$RESTORE_DIR"

# 备份若含单一顶层目录，内容在其下（与 docker/restore.sh 对齐）
SRC="$RESTORE_DIR"
if [ ! -f "$SRC/database.sql" ] && [ ! -d "$SRC/tdb2" ] && [ ! -d "$SRC/storage" ]; then
  FIRST_SUB=$(find "$RESTORE_DIR" -mindepth 1 -maxdepth 1 -type d | head -1)
  [ -n "$FIRST_SUB" ] && SRC="$FIRST_SUB"
fi

echo "=========================================="
echo "OntoMind k8s 离线数据恢复"
echo "备份文件: $BACKUP_FILE"
echo "命名空间: $NAMESPACE"
echo "=========================================="

# ── 应用服务缩容（记录原始副本数，供恢复）────────────────────────
STOPPED=()   # "kind name replicas"
scale_to_zero() {
  local kind="$1" name="$2"
  local replicas
  replicas="$(kubectl -n "$NAMESPACE" get "$kind" "$name" -o jsonpath='{.spec.replicas}' 2>/dev/null || echo 1)"
  if [ "$(kubectl -n "$NAMESPACE" get "$kind" "$name" -o name 2>/dev/null | wc -l)" -gt 0 ]; then
    kubectl -n "$NAMESPACE" scale "$kind" "$name" --replicas=0 >/dev/null
    STOPPED+=("$kind $name $replicas")
  fi
}
restore_replicas() {
  for entry in "${STOPPED[@]}"; do
    read -r kind name replicas <<<"$entry"
    kubectl -n "$NAMESPACE" scale "$kind" "$name" --replicas="$replicas" >/dev/null 2>&1 || true
  done
  STOPPED=()
}

stop_app() {
  # server-failover 最先停（避免它在 server-primary 缩容时翻转）
  scale_to_zero deployment server-failover
  for s in "${APP_STS[@]}"; do scale_to_zero statefulset "$s"; done
  for d in "${APP_DEPLOY[@]}"; do
    [ "$d" = "server-failover" ] && continue
    scale_to_zero deployment "$d"
  done
}
restart_app() { restore_replicas; }

# 异常退出兜底：确保停掉的应用服务被重新拉起（时区校验拦下时除外）
SKIP_RESTART=0
trap 'rm -rf "$RESTORE_DIR"; kubectl -n "$NAMESPACE" delete pod "$PG_POD" --ignore-not-found --wait=false >/dev/null 2>&1 || true; if [ "$SKIP_RESTART" != "1" ] && [ "${#STOPPED[@]}" -gt 0 ]; then restart_app; fi' EXIT

# ── PG 辅助 pod（postgres-rw 始终指向主库，无需探知主 pod 名）────
PG_POD="ontomind-restore-pg"
start_pg_helper() {
  # 幂等：先清掉可能残留的同名 pod（上次时区校验拦下退出时遗留）
  kubectl -n "$NAMESPACE" delete pod "$PG_POD" --ignore-not-found --wait=false >/dev/null 2>&1 || true
  cat <<EOF | kubectl -n "$NAMESPACE" apply -f - >/dev/null
apiVersion: v1
kind: Pod
metadata:
  name: ${PG_POD}
  namespace: ${NAMESPACE}
  labels: { app: ontomind-restore-helper }
spec:
  restartPolicy: Never
  containers:
    - name: psql
      image: ${PG_IMAGE}
      command: ["sh", "-c", "sleep 3600"]
      env:
        - name: PGPASSWORD
          valueFrom:
            secretKeyRef: { name: db-secret, key: password }
EOF
  kubectl -n "$NAMESPACE" wait --for=condition=Ready "pod/${PG_POD}" --timeout=120s >/dev/null
}
stop_pg_helper() {
  kubectl -n "$NAMESPACE" delete pod "$PG_POD" --wait=false >/dev/null 2>&1 || true
}
psql_exec() {
  # $@ = psql 参数；stdin 为 SQL 内容（psql 默认从 stdin 读）
  kubectl -n "$NAMESPACE" exec -i "$PG_POD" -- psql -h "$PG_SVC" -p 5432 -U "$PG_USER" -d "$PG_DB" "$@"
}
psql_ro() {
  # 单语句查询，-tAq -F '|' 便于 shell 解析（与 docker/restore.sh 一致）
  psql_exec -tAq -F '|' -v ON_ERROR_STOP=1 -c "$1"
}

# ── PVC 回拷辅助（把本地目录内容经 stdin tar 回写到指定 PVC /data）─
restore_pvc_dir() {
  local pvc="$1" src_dir="$2" label="$3" image="$4" chown_target="${5:-}"
  local pod="restore-$(echo "$pvc" | tr '._' '--')-$$"
  cat <<EOF | kubectl -n "$NAMESPACE" apply -f - >/dev/null
apiVersion: v1
kind: Pod
metadata:
  name: ${pod}
  namespace: ${NAMESPACE}
  labels: { app: ontomind-restore-helper }
spec:
  restartPolicy: Never
  containers:
    - name: helper
      image: ${image}
      command: ["sh", "-c", "sleep 3600"]
      volumeMounts:
        - name: data
          mountPath: /data
  volumes:
    - name: data
      persistentVolumeClaim:
        claimName: ${pvc}
EOF
  kubectl -n "$NAMESPACE" wait --for=condition=Ready "pod/${pod}" --timeout=120s >/dev/null
  local chown_cmd=""
  [ -n "$chown_target" ] && chown_cmd="chown -R ${chown_target} /data 2>/dev/null || true;"
  tar -C "$src_dir" -cf - . | kubectl -n "$NAMESPACE" exec -i "$pod" -- sh -c \
    "find /data -mindepth 1 -delete 2>/dev/null; tar -xf - -C /data; ${chown_cmd} true"
  kubectl -n "$NAMESPACE" delete pod "$pod" --wait=false >/dev/null 2>&1 || true
  echo "  ✓ [$label] 已恢复（PVC ${pvc}）"
}

# ── 时区迁移标记校验（与 docker/restore.sh 判定一致）────────────
TZ_MARKERS=(
  "fix_tz_utc_to_cn_mcp_v1|mdp_notebook|greatest(created_at, updated_at)|UPDATE mdp_notebook SET created_at = created_at + interval '8 hours', updated_at = updated_at + interval '8 hours'"
  "fix_tz_utc_to_cn_mcp_v1|mdp_notebook_model_config|updated_at|UPDATE mdp_notebook_model_config SET updated_at = updated_at + interval '8 hours'"
  "fix_tz_utc_to_cn_mcp_v1|mdp_polaris_sync_log|last_synced_at|UPDATE mdp_polaris_sync_log SET last_synced_at = last_synced_at + interval '8 hours'"
  "fix_tz_utc_to_cn_ray_v1|mdp_ray_job|greatest(created_at, updated_at, started_at, completed_at)|UPDATE mdp_ray_job SET created_at = created_at + interval '8 hours', updated_at = updated_at + interval '8 hours', started_at = started_at + interval '8 hours', completed_at = completed_at + interval '8 hours'"
)

verify_tz_migration_marker() {
  local now_cn spec marker table probe update_sql row latest verdict
  local drift_tables=() drift_markers=() migrate_tables=() migrate_sqls=()

  if ! now_cn=$(psql_ro "SELECT now() at time zone 'Asia/Shanghai'"); then
    echo "  ⚠ 无法查询 PostgreSQL，跳过时区迁移标记校验"
    return 0
  fi

  if [ "$(psql_ro "SELECT to_regclass('public.mdp_schema_migrations') IS NOT NULL")" != "t" ]; then
    echo "  ℹ 该备份不含 mdp_schema_migrations（标记表为较新版本引入），启动时自动 +8h，无需处理"
    return 0
  fi

  for spec in "${TZ_MARKERS[@]}"; do
    IFS='|' read -r marker table probe update_sql <<<"$spec"
    if [ "$(psql_ro "SELECT 1 FROM mdp_schema_migrations WHERE id = '$marker'")" = "1" ]; then
      continue
    fi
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
    echo "  ℹ 以下表缺少迁移标记但数据仍是 UTC，启动时会 +8h（正常）"
    printf '    - %s\n' "${migrate_tables[@]}"
    return 0
  fi
  if [ "${#drift_markers[@]}" -eq 0 ]; then
    return 0
  fi

  echo ""
  echo "  ✗ 时区校验未通过（当前北京时间 $now_cn）：以下表数据已是北京时间，却缺迁移标记"
  printf '    - %s\n' "${drift_tables[@]}"
  echo "      缺失标记: ${drift_markers[*]}"
  echo "  处理（重新跑本脚本或手动起服务后）即可恢复："
  echo "   A) 数据已是北京时间 → 补写标记，让启动迁移跳过："
  for m in "${drift_markers[@]}"; do
    echo "      kubectl -n $NAMESPACE exec -i $PG_POD -- psql -h $PG_SVC -U $PG_USER -d $PG_DB -c \\"
    echo "        \"INSERT INTO mdp_schema_migrations (id, applied_at) VALUES ('$m', now() at time zone 'Asia/Shanghai') ON CONFLICT DO NOTHING\""
  done
  if [ "${#migrate_tables[@]}" -gt 0 ]; then
    echo "   B) 若下面这些表其实仍是 UTC，补标记会让它们漏掉 +8h，需手工补："
    printf '    - %s\n' "${migrate_tables[@]}"
  fi

  if [ "${ALLOW_TZ_DRIFT:-0}" = "1" ]; then
    echo "  ⚠ ALLOW_TZ_DRIFT=1：跳过该校验继续恢复（服务启动时可能再 +8h）"
    return 0
  fi

  echo "  ======================================================"
  echo "  ⚠ 已停止的应用服务【不会自动重启】，以免启动迁移重复偏移"
  if [ "${#STOPPED[@]}" -gt 0 ]; then
    echo "    处理完毕后手动拉起，或重跑: ALLOW_TZ_DRIFT=1 ./restore.sh <备份文件>"
  fi
  echo "  ======================================================"
  SKIP_RESTART=1
  exit 1
}

# ── 开始恢复 ──────────────────────────────────────────────────
echo ""
echo "[1/7] 停止应用服务（释放 TDB2 / notebooks / jupyterhub 文件锁）..."
stop_app
echo "  ✓ 已停止: ${STOPPED[*]:-（无运行中的应用服务）}"

echo ""
echo "[2/7] 恢复 PostgreSQL 数据库..."
start_pg_helper
if [ -f "$SRC/database.sql" ]; then
  psql_exec -q -v ON_ERROR_STOP=1 -c "DROP SCHEMA public CASCADE; CREATE SCHEMA public;"
  grep -v '^SET transaction_timeout' "$SRC/database.sql" | psql_exec -q -v ON_ERROR_STOP=1
  echo "  ✓ 数据库恢复完成"
  echo ""
  echo "[3/7] 校验时区迁移标记（防启动迁移重复 +8h）..."
  verify_tz_migration_marker
  echo "  ✓ 时区迁移标记校验通过"
else
  echo "  ⚠ 未找到 database.sql"
fi
stop_pg_helper

echo ""
echo "[4/7] 恢复 Redis 数据..."
if [ -f "$SRC/redis.rdb" ]; then
  # redis-master PVC 名来自 volumeClaimTemplates data → data-redis-master-0
  scale_to_zero statefulset redis-master
  scale_to_zero statefulset redis-replica
  REDIS_POD="restore-redis-$$"
  cat <<EOF | kubectl -n "$NAMESPACE" apply -f - >/dev/null
apiVersion: v1
kind: Pod
metadata:
  name: ${REDIS_POD}
  namespace: ${NAMESPACE}
  labels: { app: ontomind-restore-helper }
spec:
  restartPolicy: Never
  containers:
    - name: helper
      image: ${REDIS_IMAGE}
      command: ["sh", "-c", "sleep 3600"]
      volumeMounts:
        - name: data
          mountPath: /data
  volumes:
    - name: data
      persistentVolumeClaim:
        claimName: data-redis-master-0
EOF
  kubectl -n "$NAMESPACE" wait --for=condition=Ready "pod/${REDIS_POD}" --timeout=120s >/dev/null
  # 清空 /data（移除旧 appendonly.aof，避免旧 AOF 覆盖新 RDB），放入新 RDB 为 dump.rdb
  tar -C "$SRC" -cf - redis.rdb | kubectl -n "$NAMESPACE" exec -i "$REDIS_POD" -- sh -c \
    'find /data -mindepth 1 -delete 2>/dev/null; tar -xf - -C /data; mv /data/redis.rdb /data/dump.rdb; chown -R redis:redis /data'
  kubectl -n "$NAMESPACE" delete pod "$REDIS_POD" --wait=false >/dev/null 2>&1 || true
  # 恢复 redis 副本数（记录在 STOPPED 里，由 restart_app 统一拉起）
  echo "  ✓ Redis 恢复完成"
else
  echo "  ⚠ 未找到 redis.rdb"
fi

echo ""
echo "[5/7] 恢复文件存储（server-storage，本地后端对象）..."
if [ -d "$SRC/storage" ]; then
  restore_pvc_dir server-storage "$SRC/storage" "storage" "$SERVER_IMAGE" "ontomind:ontomind"
else
  echo "  ⚠ 未找到 storage/"
fi

echo ""
echo "[6/7] 恢复 TDB2 三元组（离线，安全）..."
if [ -d "$SRC/tdb2" ]; then
  restore_pvc_dir server-tdb2 "$SRC/tdb2" "tdb2" "$SERVER_IMAGE" "ontomind:ontomind"
else
  echo "  ⚠ 未找到 tdb2/"
fi

echo ""
echo "[7/7] 恢复工作区目录（notebooks / jupyterhub）..."
if [ -d "$SRC/notebooks" ]; then
  restore_pvc_dir notebooks-data "$SRC/notebooks" "notebooks" "$SERVER_IMAGE" "ontomind:ontomind"
else
  echo "  ⚠ 未找到 notebooks/"
fi
if [ -d "$SRC/jupyterhub" ]; then
  restore_pvc_dir jupyterhub-data "$SRC/jupyterhub" "jupyterhub" "$SERVER_IMAGE" "ontomind:ontomind"
else
  echo "  ⚠ 未找到 jupyterhub/"
fi

if [ -d "$SRC/minio-storage" ]; then
  echo "  ⚠ 备份含 minio-storage（对象存储）。该组件无需停服，请通过 Web UI「数据恢复」在线恢复（minio 保持运行）。"
fi

echo ""
echo "=========================================="
echo "数据恢复完成，正在重启应用服务..."
restart_app
echo ""
echo "完成！server 将重建 TDB2 缓存并重跑 Flyway 迁移（补新列/新表）。"
echo "=========================================="
