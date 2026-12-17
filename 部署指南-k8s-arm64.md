# OntoMind 部署指南（Kubernetes · arm64/aarch64）

> x86 见 [部署指南-k8s.md](部署指南-k8s.md)；技术细节/主备切换/已知局限以 `deploy/k8s/README.md` 为准，本文只讲「怎么装」。
> 本文只覆盖 **k8s 部署**；arm64 镜像**构建**（QEMU/交叉编译/binfmt）见 `部署指南-arm64.md`。

## 一句话流程

构建机导出包 → 目标机解压 → `bash install.sh` 跑两遍（中间只填密钥文件）。
**manifests 已自动改好镜像名/拉取策略/registry 前缀/凭据，不用手改任何 yaml。**

## 0. 前置依赖（一次性）

`install.sh` 只告警不自动装（与 x86 相同）：

| 组件 | 安装 |
|---|---|
| CloudNativePG | `kubectl apply -f cnpg-1.x.y.yaml` |
| MinIO Operator + Tenant | 预建 `ontomind-files` / `ontomind-backups` 桶 |
| 存储类 | longhorn/块（TDB2/PG/Redis 的 RWO）+ nfs-client（notebooks RWX，可省） |

## 1. 构建机：导出包

```bash
bash docker/arm64/build.sh                         # 先构建 arm64 镜像（QEMU/binfmt 见 部署指南-arm64.md）
bash docker/arm64/deploy-export-k8s.sh             # 离线包（镜像打进 images.tar）

# 私有仓库包：arm64 build.sh 无 --registry，先手动推 9 个自建镜像再导出
#   自建镜像：server/agent/dots/web/oxirs/mcp/ray/notebook/jupyterhub，逐个 tag+push（示例取 server）
docker tag ontomind/server:latest-arm64 <url>/ontomind/server:latest-arm64
docker push <url>/ontomind/server:latest-arm64
bash docker/arm64/deploy-export-k8s.sh --registry <url>
```

产物 `ontomind-k8s-arm64-<时间戳>.tar.gz`，镜像 tag 为 `:latest-arm64`。

## 2. 目标机：安装

```bash
tar -xzf ontomind-k8s-arm64-*.tar.gz && cd ontomind-k8s-arm64-*

ctr -n k8s.io images import images.tar   # 仅离线包；只灌会调度 Pod 的 worker 节点
bash install.sh                          # ① 生成 01-secrets.yaml 模板后退出
vi deploy/01-secrets.yaml                # ② 填掉所有 CHANGE_ME_*
chmod 600 deploy/01-secrets.yaml         # ③ 明文密钥，勿删（幂等重跑仍要读）
bash install.sh                          # ④ 真正 apply + 等初始化，末尾打印就绪摘要
kubectl get pods -n ontomind             # ⑤ 应全 Running/Completed
```

> ⚠️ `agent-secret` 的 `ENCRYPTION_KEY` 生产必填（不填 server 起不来）且一旦设定**不可更改**。
> 高安全环境：落地后把 `01-secrets.yaml` 换 SealedSecrets/Vault 托管。
>
> 📝 **怎么填**：把 `CHANGE_ME_*` 连同占位符一起换成真实值，值仍写在双引号内、引号保留。
> 例：`SPRING_DATASOURCE_PASSWORD: "CHANGE_ME_DB_PASSWORD"` → `SPRING_DATASOURCE_PASSWORD: "MyDb@123"`。
> 值含 `@` 等普通字符直接写在引号内即可；值若含 `: ` 后跟空格、或以 `#` 开头，必须留在引号内（否则 YAML 解析错）。不要删引号、不要把值写到引号外、不要照抄 `CHANGE_ME_*` 就 apply。

### 2.1 server 内存上限自动适配

`install.sh` 在 apply `50-server.yaml` 前，会按目标集群节点内存自动设置 server 容器的 `limits.memory`（渲染到临时文件，不改原 manifest）。规则与单机包一致：

- 节点 `allocatable.memory` − 4Gi（≤8Gi 的小节点取 75%）：64G→约 60G、32G→约 28G；
- 多节点集群默认取 **Ready 且可调度（无 NoSchedule/NoExecute 污点）节点中最小的那个**（server 可能被调度到任一节点，按最小算才不会超卖），并打印告警；
- server 固定跑某节点时用 `SERVER_NODE=<节点名> bash install.sh`；
- 需要固定上限时用 `SERVER_MEM_LIMIT=28Gi bash install.sh`（优先于自动，不再计算）。

只替换随包默认值 `28Gi`；若已手工改过 `50-server.yaml` 的 `limits`，脚本会跳过并在日志提示。多节点/异构集群建议显式指定 `SERVER_NODE` 或 `SERVER_MEM_LIMIT`。

### 2.2 凭据加密密钥（ENCRYPTION_KEY）迁移清单（老版本升级必读）

> 本次版本新增「可逆凭据落库加密」：数据源密码、模型 API Key、知识库凭据等 5 张表的明文凭据（`tm_datasource.config_json` / `tm_knowledge_base.config_json` / `tm_model_provider.api_key` / `tm_mcp_server.headers_json` / `tm_api_service_config.auth_token`）改为 AES-256-GCM 密文落库，密钥由 `agent-secret` 的 `ENCRYPTION_KEY` 提供。**老版本存量明文会在新版本首次启动时自动原地加密（幂等、无需手工迁移）**。

三条铁律：

1. **先配密钥再启动**：`ENCRYPTION_KEY` 必须在写入 `01-secrets.yaml` 后、新版本首次 `apply` 前就位；缺失或等于开发默认值 `ontomind-dev-encryption-key` 时 server 拒绝启动。
2. **写入后永不再改**：改了之后存量密文解不开，凭据**静默**失效（不报错，最难排查）。
3. **密钥离线备份**：`01-secrets.yaml` 是明文密钥，`chmod 600` 留本地但不进镜像/包长期留存；丢密钥 = 密文永久不可解（AES-256-GCM 无恢复）。

每环境独立一把 `openssl rand -base64 32`，不能写占位 `CHANGE_ME_ENCRYPTION_KEY`。k8s 的 Secret 经 `01-secrets.yaml` 在目标机落地、`install.sh` 幂等 apply、`upgrade.sh` 只滚动重启，**不会被构建机 `.env` 顶掉**，只要不改这个文件即可。

生成并填入（三步）：

```bash
# ① 终端执行，得到一把随机密钥（每次输出都不同）
openssl rand -base64 32

# ② 把整串输出（末尾可能带一个 =，是 Base64 填充，整串保留别截断）复制下来
# ③ 粘进 deploy/01-secrets.yaml 的 agent-secret -> ENCRYPTION_KEY，替换占位 CHANGE_ME_ENCRYPTION_KEY，再 bash install.sh
```

## 3. 升级 / 切主 / 恢复

```bash
bash install.sh                       # 配置变更后先跑（幂等）
bash deploy/upgrade.sh                # 推/导入新镜像后滚动重启
NS=ontomind bash deploy/failover.sh   # 手动切主（自动切换由 server-failover 负责）
bash deploy/restore.sh                # 离线恢复
```

详见 `deploy/k8s/README.md`（主备切换、升级、已知局限、多架构）。

## 附录：源码树手工 apply

绕过导出脚本直接 `kubectl apply deploy/k8s/`（镜像分发/registry 前缀改写/凭据）见 `deploy/k8s/README.md`「镜像分发」节。
