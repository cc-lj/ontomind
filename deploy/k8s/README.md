# OntoMind k8s 分布式部署（deploy/k8s）

> 与单机 compose 双模并存：**一套镜像、一套配置契约、两套编排**（见
> [deployment-architecture-design.md](../../docs/deployment-architecture-design.md) v2.4）。
> 配置契约唯一来源 [DEPLOY.md](../../docs/DEPLOY.md)。本目录是 k8s 编排层，compose 在 `docker/`。

> **安装指导书**：面向部署的完整流程（镜像分发 registry/离线 + registry 前缀改写 + 拉取凭据 +
> apply + 初始化）见 [部署指南-k8s.md](../../部署指南-k8s.md)（arm64 见 [部署指南-k8s-arm64.md](../../部署指南-k8s-arm64.md)）；
> 本 README 侧重编排清单与局限的精确说明。

## 文件清单（按 apply 顺序）

| 文件 | 内容 |
|---|---|
| `00-namespace.yaml` | 命名空间 `ontomind`（`jupyter-users` 预留、暂未使用） |
| `01-configmap.yaml` | 非敏感配置 `ontomind-config`（服务地址/端点/开关） |
| `01-secrets.example.yaml` | **样例**（值全占位），生产走 Sealed Secrets |
| `02-storage.yaml` | PVC 分档（TDB2/存储/oxirs/notebooks/jupyterhub/记忆） |
| `10-postgres.yaml` | CNPG 主从 + init SQL ConfigMap + 一次性 init Job |
| `20-redis.yaml` | Redis 主从 + Sentinel（1 主 2 从 + 3 Sentinel） |
| `30-oxirs.yaml` | OxiRS 单副本 StatefulSet |
| `40-polaris.yaml` | Polaris 无状态 Deployment + bootstrap Job |
| `50-server.yaml` | server 主备（2 StatefulSet 共用 RWO PVC + Service 选主） |
| `60-failover.yaml` | 自动 failover 控制器 + RBAC |
| `70/71-agent/dots.yaml` | 本体智能体 / Dots（均多副本，状态已 Redis 化） |
| `72-mcp.yaml` / `73-mcp-syncer.yaml` | MCP Server（多副本，同步器关）/ 同步器（单副本去重） |
| `74-ray.yaml` / `74-ray-scheduler.yaml` | Ray 作业管理 CRUD（多副本）/ 定时调度器（单副本去重） |
| `75-notebook.yaml` | JupyterLab 批量引擎 |
| `76-jupyterhub.yaml` | JupyterHub（KubeSpawner + RBAC） |
| `80-web.yaml` / `81-gateway.yaml` | Web 静态 / 网关 LB |
| `90-ingress.yaml` | 接入层 Ingress（网关模型 / 直连模型二选一） |
| `failover.sh` | server 主备**手动**切主（A1） |
| `restore.sh` | 离线数据恢复（停应用服务 → 恢复 PG/Redis/TDB2/storage → 起服务） |
| `upgrade.sh` | 升级：滚动重启 ontomind/* 应用镜像（server 只重启 active 侧） |

## 前置依赖（Operator / CRD / 存储）

1. **CloudNativePG**：`kubectl apply -f https://github.com/cloudnative-pg/cloudnative-pg/releases/.../cnpg-1.x.y.yaml`
2. **nginx-ingress-controller**（云上 Ingress 模型）或跳过（用 `gateway` Deployment）。
3. **存储类**：按 §12.5 分档矩阵备好 `longhorn`（TDB2/PG/Redis，可跨节点重挂载块存储）与
   `nfs-client`（notebooks RWX；无 RWX 时可省 notebooks-data PVC，改走 notebook 直接读写 MinIO）。
4. **MinIO**：`deploy/k8s` 不含 MinIO 清单（Operator + Tenant 或裸 StatefulSet），需预建：
   - `ontomind-files` 桶（业务对象）、`ontomind-backups` 桶（CNPG barman 备份目标）；
   - 提供 `minio-secret` 里的 ACCESS/SECRET。
5. **Sealed Secrets / External Secrets**：敏感项不落明文（`01-secrets.example.yaml` 仅样例）。

## 部署步骤

```bash
NS=ontomind
# 1) 命名空间
kubectl apply -f 00-namespace.yaml

# 2) 敏感配置：从样例生成真实 Secret（生产用 Sealed Secrets 替换明文）
cp 01-secrets.example.yaml 01-secrets.yaml   # 改掉所有 CHANGE_ME_*（值保留在双引号内、引号保留）
# 例：SPRING_DATASOURCE_PASSWORD: "CHANGE_ME_DB_PASSWORD" → SPRING_DATASOURCE_PASSWORD: "MyDb@123"
kubectl apply -f 01-secrets.yaml -n "$NS"

# 3) 非敏感配置 + 存储
kubectl apply -f 01-configmap.yaml -n "$NS"
kubectl apply -f 02-storage.yaml -n "$NS"

# 4) nginx 配置 ConfigMap（web.conf / gateway.conf 从源文件生成）
kubectl create configmap web-conf --from-file=../docker/nginx/web.conf -n "$NS"
kubectl create configmap gateway-conf --from-file=../docker/nginx/gateway.conf -n "$NS"

# 5) 基础设施：PG → Redis → OxiRS → Polaris
kubectl apply -f 10-postgres.yaml -n "$NS"     # CNPG 拉起 1 主 2 从
kubectl apply -f 20-redis.yaml -n "$NS"
kubectl apply -f 30-oxirs.yaml -n "$NS"
kubectl apply -f 40-polaris.yaml -n "$NS"

# 6) 应用层
kubectl apply -f 50-server.yaml -n "$NS"
kubectl apply -f 60-failover.yaml -n "$NS"
kubectl apply -f 70-agent.yaml -f 71-dots.yaml -n "$NS"
kubectl apply -f 72-mcp.yaml -f 73-mcp-syncer.yaml -n "$NS"
kubectl apply -f 74-ray.yaml -f 74-ray-scheduler.yaml -f 75-notebook.yaml -f 76-jupyterhub.yaml -n "$NS"
kubectl apply -f 80-web.yaml -f 81-gateway.yaml -n "$NS"
kubectl apply -f 90-ingress.yaml -n "$NS"

# 7) 一次性初始化（幂等，可重复跑）
kubectl wait --for=condition=Ready pod -l app=server,active=true -n "$NS" --timeout=600s
#   - postgres-init Job：建 polaris 库 + mdp_ 表（Flyway tm_ 表由 server 启动迁移）
#   - polaris-bootstrap Job：admin-tool bootstrap 建 realm + root
kubectl wait --for=condition=Complete job/postgres-init -n "$NS" --timeout=300s
kubectl wait --for=condition=Complete job/polaris-bootstrap -n "$NS" --timeout=300s
```

> `postgres-init` 与 `polaris-bootstrap` Job 都在 manifest apply 时随 `10/40` 一并创建，步骤 7 只是等待其完成。

> **不想手工 apply？** `bash docker/deploy-export-k8s.sh [--registry <url>]` 一键导出带 `install.sh` 的部署包
> （镜像名 / 拉取策略已按分发模式改写好），见 [部署指南-k8s.md](../../部署指南-k8s.md) §1
> （arm64 见 [部署指南-k8s-arm64.md](../../部署指南-k8s-arm64.md)）。

## 主备切换

- **自动（A2）**：`server-failover` 控制器监控当前 active 的 `readyReplicas`，连续 30s 未就绪自动翻转。
  控制器每轮从 STS template 的 `active`/`role` label 反推当前主备（重启后不丢状态），并用
  `coordination.k8s.io` Lease 选主，防滚动升级期间双控制器并发切主。
- **手动（A1，Web UI / API）**：系统管理 → 主备管理页点「切换为主备」，或
  `POST /api/v1/ha/failover`（需登录）→ server 写 ConfigMap 信号 → 控制器翻转；历史见
  `GET /api/v1/ha/failover/history`。
- **手动（A1，脚本兜底）**：`NS=ontomind ./failover.sh`（跳过 server/控制器，直接 kubectl 翻转；
  验证 stale `tdb.lock` 清理 + TDB2 数据完整性）。

切主关键：standby 启动时 `Tdb2TenantManager.cleanupStaleLocks()`（`@PostConstruct`）遍历所有租户目录
（含 `default`）安全清 `tdb.lock`（`FileChannel.tryLock()` 判 stale，有活进程持有则跳过），再打开 TDB2。

## 升级

自建镜像 tag 固定 `:latest`，靠 `imagePullPolicy` 决定拉取时机（registry 包 `Always` / offline 包 `IfNotPresent`），
`kubectl apply` 因 tag 未变不会触发滚动。升级 = 推/导入新镜像 + `bash deploy/upgrade.sh` 滚动重启：
`upgrade.sh` 暂停 failover 控制器 → 滚动重启 agent/dots/mcp/mcp-syncer/ray/notebook/jupyterhub/web-frontend/gateway/oxirs
→ 只重启当前 active server（standby 保持 0）→ 等就绪 → 恢复 failover 控制器。server 主备单写，升级期间短暂停机
（约 1–3 分钟）；零停机升级可先 `failover.sh` 切到备再升。有 ConfigMap/Secret/env 变更时先重跑 `install.sh`（幂等 apply）。

## 已知局限 / 未落地项（诚实清单）

1. **server 侧 Redis 主从切换**：server 运行时不用 Redis（无 RedisTemplate 调用点），`SPRING_DATA_REDIS_HOST=redis`
   只喂给 `redis-cli` 子进程做备份（`--rdb`）与持久化配置下发（`CONFIG SET/REWRITE`，best-effort 失败仅告警）。
   Redis 主从切换不会断 server 的「连接」（本无长连接）；健康检查已排除 Redis
   （`management.health.redis.enabled=false`），server 就绪不随 Redis failover 抖动。agent/dots/mcp 已走 Sentinel 客户端；
   server 侧 `redis-cli` 也已由 `RedisCliCommandFactory` 每次经 Sentinel 解析当前主（`REDIS_SENTINELS` + `REDIS_MASTER_NAME`），
   切换后备份/下发打到新主而非旧只读副本；Sentinel 不可达时回退直连 `redis`（退化路径，切换期间可能短暂失败一次）。
2. **主备管理 UI / `/api/v1/ha/*` REST**（§6.4.1）：`GET /api/v1/ha/status`（读 Downward API label 文件
   `role`/`active` + TDB2 锁探测 + 就绪）、`POST /api/v1/ha/failover`（手动切换）、
   `GET /api/v1/ha/failover/history`（切换历史，落 PG 跨主备共享）均已实现，见 `HaController` + `HaFailoverService`。
   触发链路：server 写历史 REQUESTED → 写 ConfigMap `ha-failover-request`（server 对 k8s 的唯一触点，
   专用 SA `server` + 最小 RBAC 只 get/patch/update 单个 ConfigMap）→ failover 控制器 poll 到 nonce 后翻转 →
   新主启动补 COMPLETED。切主动作（scale / patch label / Lease）仍在控制器手里，server 无 k8s 写权限，
   故设计 §6.4.1 的「server 不直连 k8s API」放宽为「只写一个信号 ConfigMap」（控制器是 bash 无 REST，加 HTTP
   sidecar / psql 成本更高，见 §6.4.1）。**未在真实集群验证**。
3. **备份/恢复 k8s 化**（§12.3）：**备份侧已改**——文件对象走 MinIO 整桶列举 + 本地 `/app/storage`，TDB2 走
   `compactAndCopyWhileSuspended` 离线 compact+拷贝，Redis 走 `redis-cli --rdb`，PG 走 `pg_dump`；产物统一写 MinIO
   `backup/{id}.zip`（`storageType=MINIO`）。**恢复侧**仍 compose 耦合（docker 命令 + `REDIS_DATA_PATH` 共享卷），
   k8s 走 `deploy/k8s/restore.sh` 离线恢复（停应用服务 → psql 灌 PG + 时区标记校验 → 回写 TDB2/Redis/storage/notebooks/jupyterhub
   PVC → 重启，Flyway 补迁移）；`minio-storage` 对象无需停服，仍由 Web UI 在线恢复。CNPG `barmanObjectStore`（§6.1）
   作 PG 连续备份兜底（当前只配 WAL 归档、未配 `scheduledBackup` 定期基础备份，PITR 需另建 `ScheduledBackup`；
   `pg_dump` 逻辑备份仍是主 PG 恢复路径）。**未在真实集群验证**。
4. **JupyterHub KubeSpawner**（已实现，待集群验证）：`jupyterhub_config.py` 已按 `JUPYTERHUB_SPAWNER` 双模
   （compose DockerSpawner / k8s KubeSpawner），Dockerfile 增装 kubespawner。k8s 用户 pod 落 `ontomind`、共享
   `notebooks-data` RWX 卷（与 mcp 同步器同源），存储模型与 compose 一致；**不用每用户 PVC**——notebook 侧「MinIO
   双写」尚未实现，每用户 PVC（落 `jupyter-users`）会让 mcp 同步器看不到用户文件、断 notebook→MinIO 持久化链路
   （已改设计 §12.4/§12.5）。私有仓库拉取凭据已接线（`ONTOMIND_NOTEBOOK_PULL_SECRET` env →
   `c.KubeSpawner.image_pull_secret`，registry 导出包自动设为 `registry-secret`）。**多镜像**：`ONTOMIND_NOTEBOOK_IMAGES`
   （JSON `{显示名: 镜像}`）驱动 `profile_list`（compose 走 `allowed_images`），用户 spawn 时下拉选镜像、多用户并发开
   不同 notebook 镜像；未设置回落单一 `ONTOMIND_NOTEBOOK_IMAGE`。**未在真实集群验证**，且
   RWX（nfs-client）上 uid 1000 写权限 / root-squash / hub 预建子目录 chown 需部署时核对。
5. **gateway.conf 会话粘滞**：开源 nginx 无 `sticky`，用 `map $http_cookie + hash consistent` 模拟，前提是应用/网关
   先种名为 `session` 的 cookie；云上走 ingress 的 `affinity: cookie`（自动种 cookie，无需改应用）。
6. **fsGroup=999**：agent/dots 的 `ontomind` 系统用户 GID 需在部署时核对（`useradd -r` 分配的 GID），
   PVC 归属以镜像实际 GID 为准。
6b. **agent/dots 多副本**：`70/71` 均 replicas=3、记忆卷 `agent/dots-memories` 转 RWX（nfs-client）。会话/取消/A2A TaskStore
   已 Redis 化、并发限流为每副本语义（总并发=副本×`max-concurrent-chats`），无本 pod 调度器（schedule 由 Java 后端触发回连），
   故多副本无重复推送/选主需求。注意 `HERMES_HOME` 非 per-user，`MEMORY.md`/`USER.md` 是全局文件，多副本并发写有竞态
   （低写频低风险，目标态迁 Redis/MinIO）。
6c. **ray 拆分**：`74-ray.yaml` CRUD 已 replicas=3 并关调度器（`RAY_SCHEDULER_ENABLED=false`）；定时调度器拆到
   `74-ray-scheduler.yaml` 单副本（`=true` + 30s 重载 DB 收敛 CRUD 改动），避免进程内 APScheduler 多副本重复触发同一 cron。
   真正的 Ray head（GCS）在 notebook 服务内，本服务无 GCS。CRUD 改 cron 后最多 30s 被 scheduler 拾取（`RAY_SCHEDULER_RESYNC_SECONDS`）。
7. **failover 控制器**（已加固）：已改为每轮按 STS template 的 `active`/`role` label 反推主备（重启不误 failback）
   + Lease 选主（防双控）。剩余假设：`HOLDER` 用 pod 名作租约持有者、Lease 抢占依赖 GNU `date -d`（bitnami/kubectl
   已具备）。控制器镜像 `bitnami/kubectl:1.28` 与集群 kubectl 版本可不同，仅用 REST API 无碍。

## 多架构镜像

混合架构集群须 manifest list 或分 arch tag（规避历史 arch 污染坑）。构建/推送走
`docker/build.sh --registry <私有仓库>`（§8），agent/dots/web/server/mcp/ray/notebook/jupyterhub/oxirs 用同一批 tag。
镜像分发（registry / 离线 import）与 registry 前缀改写、拉取凭据的手工步骤见下文「镜像分发」。

## 镜像分发（手工：registry / 离线 import）

> 这是「不用导出脚本、在源码树直接 apply」时的手工步骤。推荐做法仍是
> `bash docker/deploy-export-k8s.sh [--registry <url>]` 一键导出（见 [部署指南-k8s.md](../../部署指南-k8s.md)，
> arm64 见 [部署指南-k8s-arm64.md](../../部署指南-k8s-arm64.md)），
> 以下内容已由导出脚本自动完成，仅供理解或改脚本时参考。

自建镜像 `ontomind/*` 共 **9 个**：`server`/`agent`/`dots`/`web`/`oxirs`/`mcp`/`ray`/`notebook`/`jupyterhub`
（`web` 同时被 web 静态与网关两个 Deployment 使用）。公共镜像：`postgres:16-alpine`、`redis:7.4-alpine`、
`apache/polaris:1.5.0`、`apache/polaris-admin-tool:1.5.0`、`minio/minio:RELEASE.2025-09-07T16-13-09Z`、
`bitnami/kubectl:1.28`。

### 方式 A：私有镜像仓库

```bash
bash docker/build.sh --registry <registry-host>   # 构建并推送到私有仓库，tag 为 <registry>/ontomind/*:latest
```

然后把 manifests 里的镜像名从裸 `ontomind/*` 改写为 `<registry>/ontomind/*`（见下「registry 前缀改写」），
再配上拉取凭据（见下「私有仓库拉取凭据」）。

### 方式 B：离线 / air-gapped（无仓库，直接灌节点）

```bash
# 0) 预拉公共镜像（postgres/redis/polaris/minio）到构建机，避免离线时联网
bash docker/pull-public-images.sh

# 1) 构建机导出全部镜像（自建 + 公共）
docker save \
  ontomind/server ontomind/agent ontomind/dots ontomind/web \
  ontomind/oxirs ontomind/mcp ontomind/ray ontomind/notebook ontomind/jupyterhub \
  postgres:16-alpine redis:7.4-alpine \
  apache/polaris:1.5.0 apache/polaris-admin-tool:1.5.0 \
  minio/minio:RELEASE.2025-09-07T16-13-09Z bitnami/kubectl:1.28 \
  -o ontomind-images.tar

# 2) scp 到每个节点并导入
ctr -n k8s.io images import ontomind-images.tar   # containerd
# docker load -i ontomind-images.tar               # docker 运行时

# 3) 自建镜像 imagePullPolicy 从 Always 改成 IfNotPresent
sed -i 's#imagePullPolicy: Always#imagePullPolicy: IfNotPresent#g' deploy/k8s/*.yaml
```

> `bitnami/kubectl:1.28`（failover 控制器镜像，k8s 专属）已纳入 `pull-public-images.sh` 预拉清单；
> 离线导出时 `deploy-export-k8s.sh` 也会经镜像源自动补拉，无需再手工 `docker pull`。

### registry 前缀改写（关键坑）

manifests 里写的是裸 `ontomind/server:latest`（等价 `docker.io/ontomind/server`），而
`build.sh --registry` 产出的是 `<registry>/ontomind/server:latest`。**两者对不上，必须改写**。两种改法：

**kustomize `images:` 转换器**（不污染源文件、可重复执行）：

```yaml
# deploy/k8s/kustomization.yaml（新建）
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources:
  - 00-namespace.yaml
  - 01-configmap.yaml
  - 02-storage.yaml
  - 10-postgres.yaml
  - 20-redis.yaml
  - 30-oxirs.yaml
  - 40-polaris.yaml
  - 50-server.yaml
  - 60-failover.yaml
  - 70-agent.yaml
  - 71-dots.yaml
  - 72-mcp.yaml
  - 73-mcp-syncer.yaml
  - 74-ray.yaml
  - 74-ray-scheduler.yaml
  - 75-notebook.yaml
  - 76-jupyterhub.yaml
  - 80-web.yaml
  - 81-gateway.yaml
  - 90-ingress.yaml
images:
  - name: ontomind/server
    newName: <registry>/ontomind/server
  # ... 其余 8 个同理（agent/dots/web/oxirs/mcp/ray/notebook/jupyterhub）
```

然后 `kubectl apply -k deploy/k8s/`。

**sed 全局替换**（改源文件，一次性）：

```bash
sed -i 's#image: ontomind/#image: <registry>/ontomind/#g' deploy/k8s/*.yaml
# notebook 镜像经 env 变量传给 KubeSpawner，kustomize 不会改 env 变量，单独改：
sed -i 's#value: "ontomind/notebook:latest"#value: "<registry>/ontomind/notebook:latest"#' deploy/k8s/76-jupyterhub.yaml
```

> ⚠️ 坑：`76-jupyterhub.yaml` 里的 notebook 镜像是 env 变量 `ONTOMIND_NOTEBOOK_IMAGE`（KubeSpawner 按它拉用户 pod），
> 不是 `image:` 字段。kustomize 的 `images:` 转换器**不会**改写 env 变量，两种改法都要单独处理这一处。
> 多镜像 `ONTOMIND_NOTEBOOK_IMAGES`（JSON 对象）同理：registry 模式下每个镜像须自带 `<registry>/` 前缀，
> 导出脚本只改写单一默认镜像这一处，不改写 JSON 里的自定义镜像。

### 私有仓库拉取凭据

manifests 未内置 `imagePullSecrets`，二选一：

```bash
# 给 ontomind 命名空间 default ServiceAccount 挂上（推荐，一次生效全部 Pod）
kubectl patch serviceaccount default -n ontomind \
  -p '{"imagePullSecrets":[{"name":"registry-secret"}]}'
```

或给每个 Deployment/StatefulSet 加 `spec.template.spec.imagePullSecrets`。
`registry-secret`（`kubernetes.io/dockerconfigjson`）从 `01-secrets.example.yaml` 生成，填真实仓库地址 / 账号。
