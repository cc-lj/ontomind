#!/usr/bin/env bash
# =============================================================================
# migrate-local-to-minio.sh — 本地存储 → MinIO 无损迁移脚本
#
# 目标：把「非结构化数据管理」里 storage_type=LOCAL 的文件迁移到 MinIO，
#       并翻转数据库 storage_type 为 MINIO，全程确保数据不丢失。
#
# 无损保障设计（按顺序）：
#   1. mc mirror 只做「增量复制」，绝不删除源本地文件、也绝不删除目标对象；
#   2. 迁移后逐条校验：每个 LOCAL 记录的 storage_path 在 MinIO 里都能找到对象，
#      存在缺失就中止，绝不碰数据库；
#   3. 校验通过后才在单个事务里翻转 DB；
#   4. 本地文件一律保留，作为最终兜底，由运维确认无误后自行删除。
#
# 用法（在 Docker 宿主机上执行）：
#   bash migrate-local-to-minio.sh           # 干跑：迁移 + 校验 + 报告，不改数据库
#   bash migrate-local-to-minio.sh --apply   # 迁移 + 校验通过后，翻转数据库
#
# 前置条件：
#   - 目标机器已安装并运行 Docker / Docker Compose
#   - OntoMind 服务（ontomind-postgres、ontomind-minio）已运行
#   - 能拉取 minio/mc 镜像（首次运行会自动 docker pull）
#
# 可复用环境变量覆盖默认值，例如：
#   MIGRATE_BUCKET=my-bucket MIGRATE_STORAGE_VOLUME=xxx bash migrate-local-to-minio.sh --apply
# =============================================================================

set -euo pipefail

# ============================ 配置区（按需覆盖） ============================
BUCKET="${MIGRATE_BUCKET:-ontomind-files}"              # MinIO 桶名（与应用配置一致）
MINIO_ENDPOINT="${MIGRATE_MINIO_ENDPOINT:-http://minio:9000}"   # MinIO 地址（Docker 内网）
MINIO_ACCESS_KEY="${MIGRATE_MINIO_ACCESS_KEY:-minioadmin}"      # 与 docker-compose 一致
MINIO_SECRET_KEY="${MIGRATE_MINIO_SECRET_KEY:-minioadmin}"      # 与 docker-compose 一致

PG_CONTAINER="${MIGRATE_PG_CONTAINER:-ontomind-postgres}"      # PostgreSQL 容器名
PG_DB="${MIGRATE_PG_DB:-ontomind}"
PG_USER="${MIGRATE_PG_USER:-ontomind}"

# 本地存储所在的 Docker 卷（默认自动探测 *ontomind_storage）
STORAGE_VOLUME="${MIGRATE_STORAGE_VOLUME:-}"
# MinIO 所在的 Docker 网络（默认自动探测 *ontomind-net）
DOCKER_NETWORK="${MIGRATE_DOCKER_NETWORK:-}"

MC_CONFIG_VOLUME="ontomind-mc-config"                  # mc 别名配置持久化卷
MC_IMAGE="minio/mc:latest"                              # mc 客户端镜像
# ============================================================================

# 是否干跑：默认只迁移+校验不改库；传 --apply 才翻转数据库
DRY_RUN=1
if [ "${1:-}" = "--apply" ]; then
    DRY_RUN=0
fi

RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; NC='\033[0m'
info()  { echo -e "${GREEN}[INFO]${NC} $*"; }
warn()  { echo -e "${YELLOW}[WARN]${NC} $*"; }
error() { echo -e "${RED}[ERROR]${NC} $*"; exit 1; }

# ---------------------------------------------------------------------------
# 自动探测 Docker 卷与网络（找不到时给出明确提示）
# ---------------------------------------------------------------------------
detect_infra() {
    if [ -z "$STORAGE_VOLUME" ]; then
        STORAGE_VOLUME=$(docker volume ls --format '{{.Name}}' | grep 'ontomind_storage' | head -1 || true)
    fi
    if [ -z "$DOCKER_NETWORK" ]; then
        DOCKER_NETWORK=$(docker network ls --format '{{.Name}}' | grep 'ontomind-net' | head -1 || true)
    fi
    if [ -z "$STORAGE_VOLUME" ]; then
        error "未找到本地存储卷。请确认 OntoMind 已部署，或用 MIGRATE_STORAGE_VOLUME=卷名 显式指定。\n      可用卷：$(docker volume ls --format '{{.Name}}' | tr '\n' ' ')"
    fi
    if [ -z "$DOCKER_NETWORK" ]; then
        error "未找到 Docker 网络。请用 MIGRATE_DOCKER_NETWORK=网络名 显式指定。\n      可用网络：$(docker network ls --format '{{.Name}}' | tr '\n' ' ')"
    fi
    info "本地存储卷: ${STORAGE_VOLUME}"
    info "Docker 网络: ${DOCKER_NETWORK}"
}

# ---------------------------------------------------------------------------
# mc 客户端封装：挂载本地存储卷 + 加入 Docker 网络，统一用 myminio 别名
# ---------------------------------------------------------------------------
mc_run() {
    docker run --rm \
        -v "${MC_CONFIG_VOLUME}:/root/.mc" \
        -v "${STORAGE_VOLUME}:/data" \
        --network "${DOCKER_NETWORK}" \
        "$MC_IMAGE" "$@"
}

# psql 封装：通过容器内 unix socket 免密连接
psql_run() {
    docker exec -i "$PG_CONTAINER" psql -U "$PG_USER" -d "$PG_DB" "$@"
}

# ---------------------------------------------------------------------------
# 前置检查
# ---------------------------------------------------------------------------
preflight() {
    info "前置检查..."
    docker info >/dev/null 2>&1 || error "Docker 未运行"
    docker ps --format '{{.Names}}' | grep -q "^${PG_CONTAINER}$" || error "PostgreSQL 容器 ${PG_CONTAINER} 未运行"
    detect_infra

    # 初始化 mc 配置卷与别名
    docker volume create "$MC_CONFIG_VOLUME" >/dev/null
    docker run --rm -v "${MC_CONFIG_VOLUME}:/root/.mc" "$MC_IMAGE" \
        alias set myminio "$MINIO_ENDPOINT" "$MINIO_ACCESS_KEY" "$MINIO_SECRET_KEY" >/dev/null
    info "MinIO 别名配置完成: myminio -> ${MINIO_ENDPOINT}"

    # 确保桶存在
    mc_run mb --ignore-existing "myminio/${BUCKET}" >/dev/null 2>&1 || true
    info "桶已就绪: ${BUCKET}"
}

# ---------------------------------------------------------------------------
# 迁移前盘点
# ---------------------------------------------------------------------------
inventory() {
    info "迁移前盘点（storage_type=LOCAL）..."
    FILE_COUNT=$(psql_run -tAc "SELECT count(*) FROM tm_file_upload WHERE storage_type='LOCAL';")
    FILE_BYTES=$(psql_run -tAc "SELECT COALESCE(sum(file_size),0) FROM tm_file_upload WHERE storage_type='LOCAL';")
    FOLDER_COUNT=$(psql_run -tAc "SELECT count(*) FROM tm_folder WHERE storage_type='LOCAL';")

    printf "  - 待迁移文件记录: %s 条\n" "$FILE_COUNT"
    printf "  - 待迁移数据量:   %s 字节（约 %s MB）\n" "$FILE_BYTES" "$(( FILE_BYTES / 1024 / 1024 ))"
    printf "  - 待迁移文件夹:   %s 条\n" "$FOLDER_COUNT"

    if [ "$FILE_COUNT" -eq 0 ]; then
        info "没有 LOCAL 文件需要迁移，直接退出。"
        exit 0
    fi
}

# ---------------------------------------------------------------------------
# 执行镜像复制（增量，非破坏性）
# ---------------------------------------------------------------------------
do_mirror() {
    info "开始镜像复制（本地卷 -> MinIO 桶，增量、不删除任何文件）..."
    mc_run mirror --overwrite --preserve "/data" "myminio/${BUCKET}"
    info "镜像复制完成。"
}

# ---------------------------------------------------------------------------
# 校验：每个 LOCAL 记录的 key 必须能在 MinIO 中找到对应对象
# ---------------------------------------------------------------------------
verify() {
    info "校验：比对数据库 LOCAL 记录与 MinIO 实际对象..."
    local expected actual missing
    expected=$(mktemp); actual=$(mktemp); missing=$(mktemp)

    # 期望对象 key：来自数据库（兜底 storage_path 为空时用 file_path）
    psql_run -tAc \
        "SELECT COALESCE(NULLIF(storage_path,''), file_path) FROM tm_file_upload WHERE storage_type='LOCAL';" \
        | sed 's/[[:space:]]*$//' | sed '/^$/d' | sort -u > "$expected"

    # 实际对象 key：来自 MinIO 桶
    mc_run ls --recursive "myminio/${BUCKET}" | awk '{print $NF}' | sort -u > "$actual"

    # 缺失 = 期望 - 实际
    comm -23 "$expected" "$actual" > "$missing"

    local exp_cnt act_cnt miss_cnt
    exp_cnt=$(wc -l < "$expected")
    act_cnt=$(wc -l < "$actual")
    miss_cnt=$(wc -l < "$missing")

    printf "  - 数据库 LOCAL key 数: %s\n" "$exp_cnt"
    printf "  - MinIO 桶对象总数:    %s\n" "$act_cnt"
    printf "  - 缺失对象数:          %s\n" "$miss_cnt"

    if [ "$miss_cnt" -gt 0 ]; then
        error "有 ${miss_cnt} 个本地文件未成功迁移到 MinIO，已中止且不修改数据库。前 20 个缺失：\n$(head -20 "$missing")"
    fi

    info "校验通过：所有 LOCAL 文件均已在 MinIO 中。"
    rm -f "$expected" "$actual" "$missing"
}

# ---------------------------------------------------------------------------
# 翻转数据库（单事务）
# ---------------------------------------------------------------------------
flip_db() {
    if [ "$DRY_RUN" -eq 1 ]; then
        warn "干跑模式：不修改数据库。"
        warn "确认无误后，用「bash migrate-local-to-minio.sh --apply」正式翻转 storage_type。"
        return
    fi
    info "翻转数据库 storage_type：LOCAL -> MINIO（单事务）..."
    psql_run -v ON_ERROR_STOP=1 <<'SQL'
BEGIN;
UPDATE tm_file_upload SET storage_type = 'MINIO' WHERE storage_type = 'LOCAL';
UPDATE tm_folder      SET storage_type = 'MINIO' WHERE storage_type = 'LOCAL';
COMMIT;
SQL
    info "数据库翻转完成。"
}

# ---------------------------------------------------------------------------
# 迁移后盘点 + 报告
# ---------------------------------------------------------------------------
report() {
    info "迁移后盘点..."
    local remain_files remain_folders
    remain_files=$(psql_run -tAc "SELECT count(*) FROM tm_file_upload WHERE storage_type='LOCAL';")
    remain_folders=$(psql_run -tAc "SELECT count(*) FROM tm_folder WHERE storage_type='LOCAL';")
    printf "  - 剩余 LOCAL 文件记录: %s 条\n" "$remain_files"
    printf "  - 剩余 LOCAL 文件夹:   %s 条\n" "$remain_folders"
    echo ""
    info "=== 迁移完成 ==="
    info "本地文件已保留未删除，作为兜底备份；确认线上正常后再清理。"
}

# ===========================================================================
# 主流程
# ===========================================================================
main() {
    echo ""
    info "===== 本地存储 -> MinIO 无损迁移 ====="
    if [ "$DRY_RUN" -eq 1 ]; then
        warn "当前为「干跑模式」，不会修改数据库。"
    else
        warn "当前为「执行模式」，校验通过后将翻转数据库 storage_type。"
    fi
    echo ""

    preflight
    inventory
    do_mirror
    verify
    flip_db
    report
}

main "$@"
