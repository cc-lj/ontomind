#!/bin/bash
# =============================================================
# server 主备手动切主（A1 手动/半自动），对应设计 §12.2「A1 最简做法」。
# 用途：验证 stale tdb.lock 清理 + TDB2 数据完整性，或紧急手动切主。
# A2 自动化见 60-failover.yaml（server-failover 控制器，逻辑与本脚本一致）。
# 用法：NS=ontomind ./failover.sh    （把当前 active 切到另一侧；再跑一次切回）
# =============================================================
set -euo pipefail
NS="${NS:-ontomind}"

# ---- 从 STS template label 反推当前主/备（谁带 active:"true" 谁就是主）----
ACTIVE=""; STANDBY=""
for sts in server-primary server-standby; do
  active=$(kubectl -n "$NS" get sts "$sts" -o jsonpath='{.spec.template.metadata.labels.active}' 2>/dev/null || true)
  if [ "$active" = "true" ]; then
    ACTIVE="$sts"
  else
    STANDBY="$sts"
  fi
done
# 兜底：首次部署尚无 active 标记时默认 primary 为 active
if [ -z "$ACTIVE" ]; then
  ACTIVE=server-primary; STANDBY=server-standby
fi
ACTIVE_ROLE=${ACTIVE#server-}
STANDBY_ROLE=${STANDBY#server-}

echo "[1/4] 停主 $ACTIVE (scale=0)"
kubectl -n "$NS" scale sts "$ACTIVE" --replicas=0

echo "[2/4] 等待 $ACTIVE pod 完全退出（RWO PVC 释放，防双写）"
for i in $(seq 1 60); do
  n=$(kubectl -n "$NS" get pods -l app=server,role="$ACTIVE_ROLE" -o name 2>/dev/null | wc -l)
  [ "$n" = "0" ] && break
  sleep 2
done
n=$(kubectl -n "$NS" get pods -l app=server,role="$ACTIVE_ROLE" -o name 2>/dev/null | wc -l)
[ "$n" != "0" ] && { echo "✗ $ACTIVE pod 未能退出"; exit 1; }

echo "[3/4] 先改模板再起备：$STANDBY 打 active、$ACTIVE 摘 active（新 pod 一出生即带正确 label）"
kubectl -n "$NS" patch sts "$STANDBY" --type=merge -p '{"spec":{"template":{"metadata":{"labels":{"active":"true"}}}}}'
kubectl -n "$NS" patch sts "$ACTIVE" --type=merge -p '{"spec":{"template":{"metadata":{"labels":{"active":null}}}}}'

echo "[4/4] 起备 $STANDBY (scale=1)，启动钩子清理 stale tdb.lock"
kubectl -n "$NS" scale sts "$STANDBY" --replicas=1
kubectl -n "$NS" rollout status sts "$STANDBY" --timeout=300s

POD=$(kubectl -n "$NS" get pods -l app=server,role="$STANDBY_ROLE" -o jsonpath='{.items[0].metadata.name}')
# 模板已改、pod 应已自带 active；此处幂等兜底（防旧副本残留无 active 标签）
kubectl -n "$NS" label pod "$POD" active=true --overwrite

echo ""
echo "✅ 切主完成：$STANDBY($POD) 已接管为 active，Service \"server\" 已指向新主。"
