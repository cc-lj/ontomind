# MinIO 单机 → 分布式 迁移手册

目标：把现有单机 standalone MinIO（`docker/docker-compose.yml` 里的 `minio` 服务）替换为
k8s 上的分布式纠删码集群，且应用层尽量无感。

## 0. 前置准备

1. 安装 MinIO Operator：
   ```bash
   helm repo add minio-operator https://operator.min.io
   helm install minio-operator minio-operator/operator \
     -n minio-operator --create-namespace
   ```
2. 确认集群有可用的 StorageClass（`kubectl get sc`），把 `tenant.yaml` 里的
   `storageClassName: standard` 改成实际值。
3. 本机装好 `mc`（MinIO Client），且能同时访问旧、新两个端点。
4. 改 `tenant.yaml` 里的根账号凭据（默认 `minioadmin`），生产务必换强凭据。

## 1. 部署新分布式集群

```bash
kubectl apply -f deploy/k8s/minio/tenant.yaml
kubectl -n ontomind get tenant           # 等待 READY
kubectl -n ontomind get pods             # 4 个 ontomind-minio-pool-0-*
```

校验纠删码模式已生效（能看到 Erasure set / EC 信息）：

```bash
kubectl -n ontomind port-forward svc/ontomind-minio 9000:9000 &
mc alias set new http://127.0.0.1:9000 minioadmin minioadmin
mc admin info new
```

## 2. 迁移数据

先确认旧集群里到底有哪些 bucket（polaris 等组件可能自建了别的桶）：

```bash
mc alias set old http://旧minio:3825 minioadmin minioadmin
mc ls old
```

然后跑脚本（可重复执行，增量）：

```bash
OLD_ENDPOINT=http://旧minio:3825 \
NEW_ENDPOINT=http://127.0.0.1:9000 \
BUCKETS="ontomind-files 其它bucket" \
./deploy/k8s/minio/migrate-standalone-to-distributed.sh
```

## 3. 切流 checklist

迁移完成后，把以下所有指向 MinIO 的配置从旧端点改到新端点
（k8s 里是 ConfigMap/Secret，compose 里是 `.env`）。**一项都不能漏**，否则那个服务还在写旧集群：

| 服务 | 环境变量 | 新值示例 |
|---|---|---|
| server | `FILE_STORAGE_MINIO_ENDPOINT` / `_ACCESS_KEY` / `_SECRET_KEY` / `_BUCKET` | `http://ontomind-minio.ontomind.svc:9000` |
| agent | `AGENT_MINIO_ENDPOINT` / `_ACCESS_KEY` / `_SECRET_KEY` / `_BUCKET` / `_PREFIX` | 同上 |
| dots | `AGENT_MINIO_ENDPOINT`（同 agent 那组） | 同上 |
| mcp | `MCP_MINIO_ENDPOINT` / `_ACCESS_KEY` / `_SECRET_KEY` / `_BUCKET` | 同上 |
| ray | `RAY_MINIO_ENDPOINT` / `_ACCESS_KEY` / `_SECRET_KEY` / `_BUCKET` | 同上 |
| polaris | `AWS_ENDPOINT_URL_S3` / `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` | `http://ontomind-minio.ontomind.svc:9000` |

切流步骤：

1. **停写**：`kubectl rollout restart` 或短暂停掉写 MinIO 的服务（agent/dots/mcp/ray/server），
   避免切流瞬间有新对象写进旧集群。
2. **收敛**：再跑一次迁移脚本（增量，几秒到几分钟），确保两边一致。
3. **改配置**：更新上表所有 env（ConfigMap/Secret + Secret 里的凭据）。
4. **重启生效**：`kubectl -n ontomind rollout restart deployment/ontomind-agent ...`（各服务）。
5. **验证**：上传一个测试对象 → 在应用「非结构化数据管理」里能看到；查旧集群不再增长。
6. **观察**：跑 N 天，确认无误后下线旧实例（旧实例全程只读留作回滚）。

## 4. 回滚

把上表 env 改回旧端点，重启服务即可。旧集群数据未删、全程只读，所以回滚无损。

## 5. 注意事项

- **`mc mirror` 不迁移**：bucket policy、lifecycle 规则、event notification、IAM 用户/策略。
  本项目通常只有默认私有 bucket，影响小；若旧集群配过，需手动在新集群重建。
- **历史版本**：mirror 只迁每个对象的 latest 版本；如开了 versioning 且要全版本，
  需用站点复制 `mc admin replicate add`（要求目标集群且开 versioning）。
- **容量**：分布式 EC 默认一半盘是校验盘，8 盘 EC:4 可用 ≈ 总盘容量一半，规划时按旧数据量 × 2 预留。
- **扩 pool**：老数据不自动重平衡，扩的是未来容量，起步规格别太小。
- **不建议原地转**：standalone 无法直接变分布式，本手册的"新建 + mirror + 切流"是官方路径。
