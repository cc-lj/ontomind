#!/bin/bash
# =============================================================
# OntoMind k8s 升级脚本：滚动重启运行 ontomind/* 镜像的工作负载，
# 使其按 manifests 里的 imagePullPolicy 重新拉取新镜像。
#
# 升级模型：自建镜像 tag 固定为 :latest，靠 imagePullPolicy 决定拉取时机
#   - registry 包：imagePullPolicy=Always → 重启即拉新 :latest；
#   - offline 包：imagePullPolicy=IfNotPresent → 需先在各节点 ctr/docker 导入新镜像。
# 故本脚本只做「重启」，不碰镜像名/拉取策略；新镜像须在跑本脚本前已推送/导入。
#
# 用法: NS=ontomind ./upgrade.sh
# 配置变更（ConfigMap/Secret/环境变量）升级则另跑 install.sh（幂等 kubectl apply），
# 本脚本负责镜像滚动。server 主备单写，只重启当前 active 侧（standby replicas=0 无需动），
# 期间短暂停机（Spring Boot + TDB2 启动约 1-3 分钟）；零停机升级可先 failover.sh 切到备再升。
# =============================================================
set -euo pipefail

NS="${NS:-ontomind}"

# 运行 ontomind/* 镜像的无状态应用（Deployment）
DEPLOYMENTS=(agent dots mcp mcp-syncer ray ray-scheduler notebook jupyterhub web-frontend gateway)
# 运行 ontomind/* 镜像的 StatefulSet（server 主备单独处理，避免误动 standby）
STATEFULSETS=(oxirs)

command -v kubectl >/dev/null 2>&1 || { echo "未找到 kubectl"; exit 1; }

echo "=== OntoMind k8s 升级（镜像滚动重启）==="
echo "命名空间: $NS"
echo ""

# 1) 暂停 failover 控制器，避免 server 重启期间 readyReplicas 掉零触发误翻转
echo "[1/4] 暂停 failover 控制器（防 server 重启误翻转）..."
kubectl -n "$NS" scale deployment server-failover --replicas=0 >/dev/null || true

# 2) 滚动重启无状态应用 + oxirs
echo "[2/4] 滚动重启无状态应用..."
for d in "${DEPLOYMENTS[@]}"; do
  if kubectl -n "$NS" get deployment "$d" >/dev/null 2>&1; then
    kubectl -n "$NS" rollout restart deployment "$d" || true
    echo "  ✓ deployment/$d"
  fi
done
for s in "${STATEFULSETS[@]}"; do
  if kubectl -n "$NS" get statefulset "$s" >/dev/null 2>&1; then
    kubectl -n "$NS" rollout restart statefulset "$s" || true
    echo "  ✓ statefulset/$s"
  fi
done

# 3) server：只重启当前 active 侧
echo "[3/4] 重启当前 active server（standby 保持 0）..."
ACTIVE=$(kubectl -n "$NS" get sts -o jsonpath='{range .items[*]}{.metadata.name}{"\t"}{.spec.template.metadata.labels.active}{"\n"}{end}' \
  | awk -F'\t' '$2=="true"{print $1}')
[ -n "$ACTIVE" ] || ACTIVE=server-primary
echo "  active server: $ACTIVE"
kubectl -n "$NS" rollout restart statefulset "$ACTIVE"

# 4) 等 active server 就绪
echo "[4/4] 等待 $ACTIVE 就绪..."
kubectl -n "$NS" rollout status statefulset "$ACTIVE" --timeout=600s

# 5) 恢复 failover 控制器
kubectl -n "$NS" scale deployment server-failover --replicas=1 >/dev/null || true

echo ""
echo "=== 升级完成 ==="
echo "查看状态: kubectl get pods -n $NS"
echo "其余无状态应用在后台滚动，可用以下命令逐个确认："
for d in "${DEPLOYMENTS[@]}"; do
  echo "  kubectl -n $NS rollout status deployment/$d"
done
