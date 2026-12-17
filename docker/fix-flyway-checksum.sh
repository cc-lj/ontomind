#!/usr/bin/env bash
# 修复 Flyway checksum 漂移：删除指定版本的历史行，让 Flyway 用当前迁移文件重跑。
# 仅适用于「幂等迁移」或「后续有新迁移会纠正数据」的场景；纯新增语句的已应用迁移勿用（见注释）。
#
# 用法：
#   ./fix-flyway-checksum.sh           # 默认处理 V151
#   ./fix-flyway-checksum.sh 152       # 处理指定版本
#
# 注意：
#   - 删除历史行后，Flyway 会「重新执行」该版本的 SQL。因此该迁移必须可重跑（幂等，如
#     ALTER TABLE ... IF NOT EXISTS / INSERT ... ON CONFLICT DO NOTHING）。
#   - 若迁移里有「新增语句」且已应用过，重跑不会凭空补齐已有数据，此时应另起新版本迁移来回填，
#     而不是删历史行重跑。本脚本仅用于「种子/幂等」类迁移的 checksum 修复。

set -euo pipefail

VERSION="${1:-151}"
CONTAINER="${2:-ontomind-postgres}"
DB_USER="${DB_USER:-ontomind}"
DB_NAME="${DB_NAME:-ontomind}"

# 切到脚本所在目录，确保 docker compose 能找到 compose 文件
cd "$(dirname "$0")"

echo "==> 目标容器: ${CONTAINER}，库: ${DB_NAME}，版本: V${VERSION}"

# 确认容器在运行
if ! docker compose ps --format '{{.Name}}' | grep -q "^${CONTAINER}$"; then
  echo "!! 容器 ${CONTAINER} 未在运行，请先 docker compose up -d" >&2
  exit 1
fi

# 查记录是否存在
EXISTS=$(docker compose exec -T "$CONTAINER" psql -U "$DB_USER" -d "$DB_NAME" -tAc \
  "SELECT count(*) FROM flyway_schema_history WHERE version = '${VERSION}';" 2>/dev/null || echo "err")

if [ "$EXISTS" = "err" ]; then
  echo "!! 查询失败，请检查容器名/库名/用户名（可用 DB_USER/DB_NAME 环境变量覆盖）" >&2
  exit 1
fi

if [ "$EXISTS" = "0" ]; then
  echo "    未找到 version=${VERSION} 的历史记录，无需删除。"
  exit 0
fi

docker compose exec -T "$CONTAINER" psql -U "$DB_USER" -d "$DB_NAME" -c \
  "DELETE FROM flyway_schema_history WHERE version = '${VERSION}';"

echo ""
echo "==> 已删除 V${VERSION} 的历史记录。"
echo "    重启服务后，Flyway 会重新执行 V${VERSION}（幂等安全），并继续执行后续新迁移。"
