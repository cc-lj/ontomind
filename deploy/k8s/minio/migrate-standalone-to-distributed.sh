#!/usr/bin/env bash
# =============================================================
# MinIO 单机(standalone) → 分布式(distributed) 迁移脚本
#
# 原理：MinIO 不支持原地把单盘转成纠删码（元数据结构不同），
#       必须另起分布式集群，用 mc mirror 把对象搬过去，最后切流。
#
# 用法：
#   1. 先部署好目标分布式集群（见 tenant.yaml / MIGRATION.md）
#   2. 设置下方环境变量（或直接改默认值）
#   3. ./migrate-standalone-to-distributed.sh
#
# 安全设计：只读旧集群、绝不删旧数据；可重复执行（第二次起只传增量）。
# =============================================================
set -euo pipefail

# ---- 旧集群（源，standalone）----
OLD_ENDPOINT="${OLD_ENDPOINT:-http://127.0.0.1:3825}"
OLD_ACCESS_KEY="${OLD_ACCESS_KEY:-minioadmin}"
OLD_SECRET_KEY="${OLD_SECRET_KEY:-minioadmin}"

# ---- 新分布式集群（目标）----
NEW_ENDPOINT="${NEW_ENDPOINT:-http://ontomind-minio.ontomind.svc:9000}"
NEW_ACCESS_KEY="${NEW_ACCESS_KEY:-minioadmin}"
NEW_SECRET_KEY="${NEW_SECRET_KEY:-minioadmin}"

# ---- 要迁移的 bucket（空格分隔）。先 `mc ls old` 确认全部 bucket，
#      尤其 polaris 等组件可能自建了别的 bucket。----
BUCKETS="${BUCKETS:-ontomind-files}"

OLD_ALIAS="old"
NEW_ALIAS="new"

# 检查 mc
if ! command -v mc >/dev/null 2>&1; then
  echo "错误：未找到 mc（MinIO Client）。安装见 https://min.io/docs/minio/linux/reference/minio-mc.html"
  exit 1
fi

echo "==> 配置别名"
mc alias set "$OLD_ALIAS" "$OLD_ENDPOINT" "$OLD_ACCESS_KEY" "$OLD_SECRET_KEY" >/dev/null
mc alias set "$NEW_ALIAS" "$NEW_ENDPOINT" "$NEW_ACCESS_KEY" "$NEW_SECRET_KEY" >/dev/null

# 校验两端连通
echo "==> 探活"
if ! mc admin info "$OLD_ALIAS" >/dev/null 2>&1; then
  echo "错误：旧集群不可达：$OLD_ENDPOINT"
  exit 1
fi
if ! mc admin info "$NEW_ALIAS" >/dev/null 2>&1; then
  echo "错误：新集群不可达：$NEW_ENDPOINT"
  exit 1
fi
echo "    旧集群可达: $OLD_ENDPOINT"
echo "    新集群可达: $NEW_ENDPOINT"

for b in $BUCKETS; do
  echo ""
  echo "==> 迁移 bucket: $b"

  # 1. 新集群建桶
  if mc ls "$NEW_ALIAS" 2>/dev/null | grep -qE "^\[[^]]+\]\s+$b/$"; then
    echo "    新集群已存在 bucket $b，跳过建桶"
  else
    mc mb "$NEW_ALIAS/$b"
    echo "    已创建 $NEW_ALIAS/$b"
  fi

  # 旧桶若开了 versioning，新桶同步开启（注意：mirror 仍只迁 latest 版本）
  if mc version info "$OLD_ALIAS/$b" 2>/dev/null | grep -qi "enabled"; then
    mc version enable "$NEW_ALIAS/$b"
    echo "    已同步开启 versioning"
  fi

  # 2. 镜像数据：--preserve 保留元数据；重复执行只传增量（已存在且同名的对象默认跳过）
  echo "    开始镜像 $OLD_ALIAS/$b -> $NEW_ALIAS/$b ..."
  mc mirror --preserve "$OLD_ALIAS/$b" "$NEW_ALIAS/$b"

  # 3. 校验用量（两边应一致；人为比对对象数与大小）
  echo "    旧集群 $b 用量:"
  mc du --recursive "$OLD_ALIAS/$b" 2>/dev/null || true
  echo "    新集群 $b 用量:"
  mc du --recursive "$NEW_ALIAS/$b" 2>/dev/null || true
done

echo ""
echo "==> 数据迁移完成。切流步骤见 MIGRATION.md 第 3 节。"
echo "    提醒：mc mirror 不迁移 bucket policy / lifecycle / event notification / IAM 用户，"
echo "         旧集群若配置过这些，需在新集群手动重建。"
echo "    提醒：旧集群仍保持只读、不删除，留作回滚备份，确认稳定后再下线。"
