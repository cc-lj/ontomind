#!/bin/bash
# =============================================================
# OntoMind MDP 模块备份/恢复脚本
# 用法: ./backup-mdp.sh backup          # 备份
#       ./backup-mdp.sh restore <file>  # 恢复
# =============================================================
set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
BACKUP_DIR="${BACKUP_DIR:-$SCRIPT_DIR/backups}"
TIMESTAMP=$(date +%Y%m%d_%H%M%S)
BACKUP_FILE="$BACKUP_DIR/mdp_backup_${TIMESTAMP}.tar.gz"

# Fix Docker volume mount paths for Git Bash on Windows


mkdir -p "$BACKUP_DIR"

backup() {
    echo "=== MDP 模块备份 ==="
    echo "备份文件: $BACKUP_FILE"
    TMP="$BACKUP_DIR/mdp_tmp_${TIMESTAMP}"
    mkdir -p "$TMP"

    # 1. PostgreSQL MDP 表
    echo "[1/4] 备份 PG MDP 表..."
    docker exec ontomind-postgres pg_dump -U ontomind -d ontomind \
        -t 'mdp_notebook' -t 'mdp_polaris_sync_log' -t 'mdp_notebook_model_config' \
        -t 'mdp_ray_job' -t 'mdp_audit_log' \
        --data-only --column-inserts > "$TMP/mdp_pg.sql" 2>/dev/null || echo "   (PG 表为空或无数据，跳过)"

    # 2. Polaris 元数据（relational-jdbc 模式落在 postgres 的 polaris 库，非 /app/data 卷）
    echo "[2/4] 备份 Polaris 元数据..."
    docker exec ontomind-postgres pg_dump -U ontomind -d polaris \
        > "$TMP/polaris_pg.sql" 2>/dev/null || echo "   (polaris 库不存在，跳过)"

    # 3. Notebook 文件
    echo "[3/4] 备份 Notebook 文件..."
    docker run --rm -v docker_jupyter_workspace:/data:ro -v "${TMP}":/backup alpine \
        tar czf /backup/notebooks.tar.gz -C /data . 2>/dev/null || echo "   (Notebook 为空，跳过)"

    # 4. MinIO 数据
    echo "[4/4] 备份 MinIO 数据..."
    docker run --rm -v docker_minio_data:/data:ro -v "${TMP}":/backup alpine \
        tar czf /backup/minio.tar.gz -C /data . 2>/dev/null || echo "   (MinIO 为空，跳过)"

    # 打包
    tar czf "$BACKUP_FILE" -C "$TMP" .
    rm -rf "$TMP"
    echo "✅ 备份完成: $BACKUP_FILE ($(du -h "$BACKUP_FILE" | cut -f1))"
}

restore() {
    RESTORE_FILE="$1"
    if [ ! -f "$RESTORE_FILE" ]; then
        echo "❌ 文件不存在: $RESTORE_FILE"
        exit 1
    fi
    echo "=== MDP 模块恢复 ==="
    TMP="$BACKUP_DIR/mdp_restore_${TIMESTAMP}"
    mkdir -p "$TMP"
    tar xzf "$RESTORE_FILE" -C "$TMP"

    # 1. PG
    [ -f "$TMP/mdp_pg.sql" ] && {
        echo "[1/4] 恢复 PG MDP 表..."
        docker exec -i ontomind-postgres psql -U ontomind -d ontomind < "$TMP/mdp_pg.sql"
    }

    # 2. Polaris（先确保 polaris 库存在，清空旧 schema 后全量灌入 schema+data）
    # 防呆：仅当备份 dump 确实含 polaris_schema 时才 DROP+灌入。若备份是 bootstrap 之前拍的
    # （空库 / 无 schema），跳过以保留现有已 bootstrap 的元数据——否则会把活库的
    # polaris_schema.entities 抹掉，导致 polaris OAuth 500（relation does not exist）。
    if [ -s "$TMP/polaris_pg.sql" ] && grep -q 'polaris_schema' "$TMP/polaris_pg.sql"; then
        echo "[2/4] 恢复 Polaris 元数据..."
        docker exec -i ontomind-postgres psql -U ontomind -d postgres \
            -c "CREATE DATABASE polaris" 2>/dev/null || echo "   (polaris 库已存在)"
        docker exec -i ontomind-postgres psql -U ontomind -d polaris \
            -c "DROP SCHEMA IF EXISTS polaris_schema CASCADE" 2>/dev/null || true
        docker exec -i ontomind-postgres psql -U ontomind -d polaris < "$TMP/polaris_pg.sql"
    else
        echo "   (备份不含 polaris_schema，跳过恢复以保留现有元数据)"
    fi

    # 3. Notebooks
    [ -f "$TMP/notebooks.tar.gz" ] && {
        echo "[3/4] 恢复 Notebook 文件..."
        docker run --rm -v docker_jupyter_workspace:/data -v "${TMP}":/backup alpine \
            sh -c "rm -rf /data/* && tar xzf /backup/notebooks.tar.gz -C /data"
    }

    # 4. MinIO
    [ -f "$TMP/minio.tar.gz" ] && {
        echo "[4/4] 恢复 MinIO 数据..."
        docker run --rm -v docker_minio_data:/data -v "${TMP}":/backup alpine \
            sh -c "rm -rf /data/* && tar xzf /backup/minio.tar.gz -C /data"
    }

    rm -rf "$TMP"
    echo "✅ 恢复完成，请重启 MDP 模块: docker compose -f docker/docker-compose.yml up -d polaris ontomind-mcp ontomind-ray ontomind-notebook minio"
}

case "${1:-}" in
    backup)  backup ;;
    restore) restore "${2:-}" ;;
    *)
        echo "用法: $0 backup           # 备份 MDP 数据"
        echo "       $0 restore <file>   # 从备份文件恢复"
        exit 1
        ;;
esac
