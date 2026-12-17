# OntoMind ARM64 (aarch64) 构建与部署指南

> 本指南讲**单机 Docker Compose 部署**（arm64 构建 / 导出 / 目标机部署）。**k8s 分布式部署**见
> [部署指南-k8s-arm64.md](部署指南-k8s-arm64.md)（x86 见 [部署指南-k8s.md](部署指南-k8s.md)；一套镜像、一套配置契约、两套编排）。

支持三种构建环境，`build.sh` 自动检测：
- **真实 ARM64 硬件**（国产ARM服务器，例如华为鲲鹏、昇腾）→ 原生编译，最快
- **x86 宿主机**（Windows/WSL2/Linux）+ QEMU → OxiRS 交叉编译，其他 QEMU 模拟
- **QEMU 模拟 ARM VM**（x86 上跑 ARM 虚拟机）→ 自动识别并警告，性能受限

构建产物部署到 ARM64 Linux 服务器。

## 目录

- [1. 环境准备](#1-环境准备)
- [2. 构建 ARM64 镜像](#2-构建-arm64-镜像)
- [3. Docker Compose 运行](#3-docker-compose-运行)
- [4. 导出部署包](#4-导出部署包)
- [5. 目标服务器部署](#5-目标服务器部署)
- [6. 编译策略说明](#6-编译策略说明)
- [7. 目录结构](#7-目录结构)
- [8. 常见问题](#8-常见问题)

---

## 1. 环境准备

### 1.1 前置条件

**x86 宿主机** 需要 QEMU 模拟 ARM 指令（一次性配置）：

```bash
# 安装 QEMU 用户态模拟
sudo apt update && sudo apt install -y qemu-user-static

# 注册 ARM64 到内核 binfmt_misc
docker run --rm --privileged multiarch/qemu-user-static --reset -p yes

# 验证
cat /proc/sys/fs/binfmt_misc/qemu-aarch64
```

**ARM64 宿主机** 无需 QEMU，仅需 Docker：

```bash
# 验证是 ARM64 架构
uname -m  # 应输出 aarch64

# 确保 Docker 已安装
docker version
docker compose version
```

> **检测逻辑**：`build.sh` 通过 `/proc/cpuinfo`（检查 QEMU/TCG 标志）、`uname -m`、`systemd-detect-virt` 三重判断，区分真实 ARM 硬件和 QEMU 模拟环境。检测为真实 ARM 时跳过 `--platform` 标志原生编译；检测为 QEMU 模拟时输出明确警告并使用交叉编译策略。

### 1.2 构建目录

ARM 所有构建相关文件均在 `docker/arm64/` 目录下，与 x86 完全隔离：

```
docker/arm64/
├── build.sh                   # 构建主脚本
├── build.ps1                  # PowerShell 入口（通过 WSL 调用）
├── deploy-export.sh           # 部署包导出
├── docker-compose.yml         # ARM64 运行编排
├── pull-build-images.sh       # 预拉构建用基础镜像（走镜像源，规避 buildx 直连 docker.io EOF）
├── pull-public-images.sh      # 预拉运行用公共镜像（postgres/redis/minio/polaris）
├── prepare-oxirs.sh           # 一键交叉编译 OxiRS 二进制并缓存
├── oxirs/
│   ├── Dockerfile             # OxiRS 自适应编译
│   └── build.sh               # OxiRS 独立交叉编译 + 缓存二进制（与 x86 版对称）
├── server/
│   └── Dockerfile             # Server ARM64 运行时
└── (指南见根目录 部署指南-arm64.md)
```

---

## 2. 构建 ARM64 镜像

### 2.1 方式一：WSL Bash（推荐：build.sh 统一构建）

> **推荐首选**：`docker/arm64/build.sh` 是 ARM64 统一构建入口，一条命令完成「基础镜像 → OxiRS 二进制 → Server/前端 → Python 服务」全流程，并自动处理 WSL2 原生路径加速（rsync 到 `~/`，避免 NTFS 上慢 10-20 倍）与宿主机环境检测（真实 ARM 原生编译 / x86 交叉编译 / QEMU 模拟）。生产构建请优先用本脚本，`docker compose up -d --build`（§3 方式二）仅作备选。方式二 PowerShell（`build.ps1`）只是通过 WSL 调用本脚本的 Windows 包装入口。

```bash
# 进入项目目录（替换为你的实际路径）
cd /path/to/ontomind-platform

# 全量构建所有 ARM64 镜像
bash docker/arm64/build.sh

# 仅构建指定服务
bash docker/arm64/build.sh --service oxirs      # OxiRS 推理引擎
bash docker/arm64/build.sh --service server     # Java 后端 + 前端
bash docker/arm64/build.sh --service agent      # Python 服务（全部）

# 强制重编译（保留 Docker 层缓存，增量）
bash docker/arm64/build.sh --rebuild

# 全量重编（同时清 Docker 层缓存，重新下载）
bash docker/arm64/build.sh --no-cache

# 预览构建步骤（不执行）
bash docker/arm64/build.sh --dry-run
```

> **基础镜像自动预拉**：`build.sh` 构建前会先调用 `pull-build-images.sh`，经国内镜像源（`docker.1ms.run`）把全部构建用基础镜像（python / maven / rust / node / nginx / ubuntu / jupyterhub）按目标架构预拉到本地，构建阶段再用 `--pull=false` 本地命中——规避 buildx 直连 docker.io 报 `EOF` 的问题（详见 §8.12）。镜像源可用 `MIRROR=... bash docker/arm64/build.sh` 覆盖；如需 buildx 自身在线拉取，仍可 `DOCKER_PULL=1`。

### 2.2 方式二：PowerShell

```powershell
# 进入项目目录（替换为你的实际路径）
cd X:\path\to\ontomind-platform

# 全量构建
.\docker\arm64\build.ps1

# 仅构建指定服务
.\docker\arm64\build.ps1 -Service oxirs
.\docker\arm64\build.ps1 -Service server
.\docker\arm64\build.ps1 -Service agent

# 强制重编译
.\docker\arm64\build.ps1 -NoCache

# 预览
.\docker\arm64\build.ps1 -DryRun
```

### 2.3 OxiRS 二进制获取

OxiRS 推理引擎的 ARM64 二进制 **默认从仓库直接下载**（已预编译），无需自行编译。

**方式一：下载预编译二进制（推荐）**

从项目仓库直接获取：
```
https://gitee.com/wuyuancunmin/onto-mind/tree/main/ontomind-agent/lib
```
下载 `oxirs-arm64/oxirs` 放置到 `ontomind-agent/lib/oxirs-arm64/` 即可。`build.sh` 检测到缓存文件存在后自动跳过编译，直接打包镜像。

**方式二：本地交叉编译（需要修改源码时）**

在 WSL2 中执行，纯本地操作，不需要 Docker 网络。

> **重要**：切勿在 `/mnt/...`（Windows NTFS 挂载）下编译，跨文件系统 I/O 会慢 10-20 倍。务必拷贝到 WSL 原生 ext4 文件系统（如 `~/oxirs-src`）再编译。

```bash
# 1. 清理已有编译缓存并拷贝源码到 WSL 本地 ext4（关键步骤！）
#    先删除 target/ 避免拷贝数 GB 编译缓存
rm -rf /path/to/ontomind-platform/ontomind-agent/lib/oxirs-src/target
cp -r /path/to/ontomind-platform/ontomind-agent/lib/oxirs-src ~/oxirs-src
cd ~/oxirs-src

# 2. 安装交叉工具链（仅一次）
rustup target add aarch64-unknown-linux-gnu
sudo apt install -y gcc-aarch64-linux-gnu

# 3. 编译（ext4 文件系统上跑，快 10-20 倍）
CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_LINKER=aarch64-linux-gnu-gcc \
  cargo build --release --package oxirs --target aarch64-unknown-linux-gnu

# 4. 缓存二进制（build.sh 自动复用）
mkdir -p /path/to/ontomind-platform/ontomind-agent/lib/oxirs-arm64
cp target/aarch64-unknown-linux-gnu/release/oxirs /path/to/ontomind-platform/ontomind-agent/lib/oxirs-arm64/
```

**方式三：一键脚本**

项目提供了 `docker/arm64/prepare-oxirs.sh`，自动完成拷贝、装工具链、编译、缓存全流程：

```bash
bash docker/arm64/prepare-oxirs.sh
```

> 脚本自动排除 `target/` 和 `.git/`，拷贝到 WSL 本地 ext4，编译后二进制自动缓存到 `lib/oxirs-arm64/`，后续 `build.sh` 检测到缓存自动跳过。

**方式四：Docker 交叉编译（推荐，与 x86 版对称）**

无需手动配置本地 Rust 交叉工具链，直接用 Docker buildx 交叉编译并缓存二进制：

```bash
# 1. 交叉编译并缓存二进制到 ontomind-agent/lib/oxirs-arm64/oxirs
docker/arm64/oxirs/build.sh --rebuild

# 2. 打包为最终镜像 ontomind/oxirs:latest-arm64（缓存命中，只打包不重复编译）
docker/arm64/build.sh --service oxirs
```

> `--rebuild` 强制重新编译（跳过智能缓存），但保留 Docker 层缓存，增量修改源码后只需 1-3 分钟。该脚本与 x86 版 `docker/oxirs/build.sh` 对称，缓存目录独立为 `lib/oxirs-arm64/`，不覆盖 x86 的 `lib/oxirs/`。`--no-cache` 仅用于 Docker 层缓存损坏时的全量清缓存重编。

### 2.4 产出镜像

| 镜像 | 说明 |
|------|------|
| `ontomind/python-base:latest-arm64` | Python 共享基础镜像 |
| `ontomind/oxirs:latest-arm64` | OxiRS gRPC 推理引擎 |
| `ontomind/server:latest-arm64` | Java 后端 |
| `ontomind/web:latest-arm64` | Nginx 前端 |
| `ontomind/agent:latest-arm64` | Agent 智能体服务 |
| `ontomind/knowledge:latest-arm64` | Knowledge 知识服务 |
| `ontomind/multimodal:latest-arm64` | Multimodal 多模服务（已废弃，前端已屏蔽） |
| `ontomind/mcp:latest-arm64` | MCP Server |
| `ontomind/ray:latest-arm64` | Ray Job 管理 |
| `ontomind/notebook:latest-arm64` | JupyterLab |
| `ontomind/jupyterhub:latest-arm64` | JupyterHub 多用户 |

### 2.5 编译耗时

| 组件 | x86 首次 | ARM64 首次 | 增量 |
|------|---------|-----------|------|
| python-base | 2-3 min | 1-2 min | 秒过 |
| OxiRS | 15-20 min (交叉编译) | 8-12 min (原生) | 1-3 min |
| Server + 前端 | 5-8 min | 4-6 min | 1-2 min |
| 每个 Python 服务 | 2-4 min (QEMU) | 1-2 min (原生) | 秒过 |
| **全量总计** | **~45 min** | **~25 min** | **~5 min** |

### 2.6 构建缓存说明（加速重复构建、减少重复下载）

ARM64 构建分两条路径，缓存策略不同：

- **build.sh（方式一，推荐）**：直接 `docker buildx build`，依赖 Docker BuildKit 层缓存 + cache mount 跨构建持久化。Maven 依赖（`docker/arm64/server/Dockerfile` 的 `--mount=type=cache,target=/root/.m2`）、Cargo crate 与编译产物（`docker/arm64/oxirs/Dockerfile` 的 `--mount=type=cache,target=/usr/local/cargo/registry` / `/build/oxirs/target`）、以及各 Python 服务复用的 x86 Dockerfile 里的 uv/pip/npm/apt cache mount，都会跨构建复用。OxiRS 编译后的二进制额外落到 `ontomind-agent/lib/oxirs-arm64/`，命中后直接跳过源码编译。
- **compose 内建构建（§3 方式二，不推荐）**：`docker compose -f docker/arm64/docker-compose.yml up -d --build`，各 build 服务已配置 `pull: false`（不重拉基础镜像）与 `cache_from`（复用本地已有 `ontomind/*:latest-arm64` 镜像作为层缓存源，即使 BuildKit 缓存被 prune 也不重下未变更的依赖层）。

> ⚠️ **不要随意执行 `docker system prune -a` / `docker builder prune`**：会清空上述全部构建缓存，导致下次构建全量重下依赖（Maven 1GB+、Cargo crates、pip/npm 数 GB）。需要回收磁盘时优先只清理 OntoMind 自有镜像（`ontomind/*`，见 §8.3），**不要用 `docker image prune -a`** —— 它会连本机其它项目的未使用镜像一并删掉。

---

## 3. Docker Compose 运行

ARM 有专用的 compose 文件（网络 `ontomind-arm64-net`，与 x86 完全隔离）：

```bash
# 方式一：预构建 + 启动（推荐）
bash docker/arm64/build.sh
docker compose -f docker/arm64/docker-compose.yml up -d

# 方式二：compose 内建构建（不推荐，仅本地快速调试）
docker compose -f docker/arm64/docker-compose.yml up -d --build

# 查看状态
docker compose -f docker/arm64/docker-compose.yml ps
docker compose -f docker/arm64/docker-compose.yml logs -f

# 停止
docker compose -f docker/arm64/docker-compose.yml down
```

> 方式二的 `up -d --build` 走 compose 内建构建，缓存策略与 build.sh 不同（见 §2.6）；生产/发版构建请优先用 §2.1 的 `build.sh` 预构建。

---

## 4. 导出部署包

### 4.1 执行导出

```bash
# 先构建 ARM64 镜像
bash docker/arm64/build.sh

# 导出 ARM64 部署包
bash docker/arm64/deploy-export.sh

# 指定输出目录
bash docker/arm64/deploy-export.sh /path/to/output
```

输出目录 `ontomind-deploy-arm64/`，生成压缩包 `ontomind-deploy-arm64-<timestamp>.tar.gz`。

### 4.2 部署包内容

```
ontomind-deploy-arm64-<timestamp>/
├── deploy.sh              # 部署管理脚本
├── images.tar             # 自建 ARM64 镜像（不含公共镜像）
├── create_database.sql    # 数据库初始化脚本
├── README.txt             # 说明文档
└── docker/
    ├── docker-compose.yml # ARM64 Compose 配置（已移除 build 段）
    ├── .env               # 环境变量（默认值可直接部署）
    └── nginx/
        └── combined.conf  # Nginx 反向代理配置
```

### 4.3 与 x86 导出包的关键差异

| 项目 | x86 | ARM64 |
|------|-----|-------|
| images.tar 内容 | 自建 x86 + 公共 x86 | 自建 ARM64 + 公共 ARM64 |
| 公共镜像处理 | 包含在 images.tar 中 | 包含在 images.tar 中 |
| images.tar 体积 | ~2GB | ~2.5GB |
| 部署时网络要求 | 不需要外网 | 不需要外网 |

---

## 5. 目标服务器部署

### 5.1 环境要求

- ARM64 Linux 服务器 (aarch64)
- Docker Engine 24.0+（硬性最低 20.10）
- Docker Compose V2 插件（`docker compose` 命令，非旧版 Python `docker-compose`）
- **建议起步配置（生产可用）**：**8 核 CPU / 64GB 内存 / 1TB SSD，优先 NVMe SSD**
- CPU：生产建议 **8 核起步**（空载验证 2 核即可，轻量试用 4 核）
- 内存：生产建议 **64GB 起步**；最低 6GB（空载验证）、16GB 可轻量试用——详见下方「资源规划（内存）」
- 磁盘：生产建议 **1TB SSD 起步，优先 NVMe SSD**；最低 20GB 仅够空载验证。TDB2 建散列索引是随机写，磁盘 IOPS 直接决定大库装载耗时；MinIO / 备份 / 实例化中间文件也会随使用持续增长

**资源规划（内存）**：以下为 `docker/arm64/docker-compose.yml` 各服务默认内存上限（`deploy.resources.limits.memory`）。

> 说明：`ontomind-multimodal`（多模知识问答）已废弃——前端已屏蔽该功能，不再部署、不计入资源。

| 服务 | 默认内存上限 | 说明 |
|------|-------------|------|
| nginx | 2G | `${NGINX_MEM_LIMIT:-2G}`；前端 + 反向代理 |
| ontomind-server | 28G（自动） | `.env` 的 `SERVER_MEM_LIMIT` 留空时由 `deploy.sh` 按宿主机物理内存 − 4G 自动设置（64G→60G、32G→约 28G；≤8G 取 75%），显式填写则固定；直接 `docker compose up` 时走 compose 默认 28G。主 JVM 堆自适应（`-XX:MaxRAMPercentage=25`，随上限缩放）+ tdbloader 子进程堆自适应（heap-gb 缺省 0=自动，受容器上限与宿主机 MemAvailable 双重约束）+ RMLMapper 子进程堆自适应（`-XX:MaxRAMPercentage=12.5`） |
| ontomind-agent | 5G | `${AGENT_MEM_LIMIT:-5G}`，含并发 Hermes bridge 子进程 |
| ontomind-dots | 5G | `${DOTS_MEM_LIMIT:-5G}`，与 agent 同架构 |
| postgres | 4G | `${POSTGRES_MEM_LIMIT:-4096M}` |
| redis | 2G | `${REDIS_MEM_LIMIT:-2G}`；`maxmemory 256mb` |
| oxirs | 4G | `${OXIRS_MEM_LIMIT:-4096M}`；`OXIRS_MAX_MEMORY_MB=2048` + 余量 |
| polaris | 10G | 宽松安全上限（实际数百 MB） |
| ontomind-mcp | 10G | 宽松安全上限 |
| ontomind-ray | 10G | 宽松安全上限 |
| ontomind-notebook | 10G | 宽松安全上限 |
| ontomind-jupyterhub | 10G | 宽松安全上限 |
| minio | 10G | 宽松安全上限 |
| **合计** | **约 110GB** | 其中 6×10G 为宽松安全上限（实际各数百 MB），常规满载约 50GB |

**起步建议**（按使用强度分档）：

| 档位 | 建议配置 | 适用场景 |
|------|---------|---------|
| 最低（空载验证） | 2 核 / **6GB** / 20GB SSD | 拉起所有服务做验证，不跑实例化 / 推理 / 并发对话 |
| 轻量试用 | 4 核 / **16GB** / 100GB SSD | 小数据量功能验证、单人使用 |
| **生产起步（推荐）** | **8 核 / 64GB / 1TB SSD（优先 NVMe）** | 数千万行大表实例化、TDB2 批量装载、推理、多并发对话 |
| 高并发 / 大库 | 16 核+ / 128GB+ / 2TB+ NVMe | 多租户、多任务并行、亿级三元组 |

> 64GB 机器上 `deploy.sh` 会把 server 容器上限自动设为约 60G（物理内存 − 4G），主 JVM 堆约 15G，tdbloader / compact 子进程堆再按 `MemAvailable` 推导；32GB 机器对应约 28G / 7G。

> **TDB2 装载（tdbloader）双 auto 自适应**：loader 与子进程堆都默认 `auto`，换环境零配置。
> - `loader=auto`：装载前探测磁盘随机写能力（随机写 + fsync 测等效 IOPS），慢盘自动选 `phased`、快盘自动选 `parallel`，探测失败回退 `phased`；换高 IOPS 盘后无需改配置即自动切 parallel。
> - `heap-gb=0`（auto）：先按容器上限推导 `上限 × 3/4 − 2G`，再用「宿主机 MemAvailable − 主进程最大堆 − max(3G, 容器上限×12.5%) 预留」兜底，两者取小，clamp [2,48]（28G 上限且内存空闲时约 13~19G）；读不到 cgroup 回退 8G。server 主 JVM 堆则按 `-XX:MaxRAMPercentage=25` 随上限缩放（28G → 7G）。
> - 同类自适应：compact 子进程堆同样按「容器上限 + MemAvailable」双重约束自动推导；RMLMapper 子进程堆按 `-XX:MaxRAMPercentage=12.5` 随容器缩放（28G→约 3.5g），均可显式覆盖。
> 亿级三元组（如 235M）节点表 ~3-6GB + 块缓存 ~1.8GB ≈ 6-8GB，auto 推导值在内存充足时已留足余量；内存紧张时会被压到 2G 下限（日志会告警），装载仍能完成但明显变慢。块缓存会按子进程堆的 30% 自动收缩，小堆不会被缓存挤到 OOM。
> 注意：大库装载慢的根因通常是**慢盘随机写 IOPS**（散列索引 GPOS/GOSP 随机落盘），不是内存不够；光调 heap 不解决，换快盘才治本（见 `docs/tdb2-volume-migrate-to-fast-disk.md`）。
> 若要跑 `basic` loader（内存排序、顺序写、最快），需显式 heap-gb ≥32GB（显式值跳过 MemAvailable 约束），并把 `SERVER_MEM_LIMIT` 抬到 ≥48GB（32G 子进程 + 25% 主进程堆 + 堆外余量）。
> 运行时可调项（loader / heap-gb / 超时）在「系统配置 → TDB2 批量装载」，均可显式覆盖 auto；块缓存走 env（`JENA_TDB2_BULLLOAD_BLOCK_*_CACHE_SIZE`），详见 `docs/tdb2-config-guide.md`。

> **TDB2 存储索引固定为 Jena 默认 6 个，不开放配置**：TDB2 为每条三元组建 6 个 quad 索引（GSPO/GPOS/GOSP/SPOG/POSG/OSPG）。曾尝试裁剪到 4 个以省磁盘，但 `tdb2.tdbloader` 的 phased/parallel/light 装载计划在收尾阶段硬编码按 6 个索引回放（`LoaderPlans.loaderPlanPhased`），4 索引库会在装载完 2 亿+ 数据后抛 `IllegalArgumentException: No such index: POSG`，整次实例生成失败；且建库侧 TDB2 也只接受 4/6 个（其它数量抛 `Wrong number of quad table indexes`）。因此索引集合已从系统配置中移除，统一按 Jena 默认 6 个建库，V177 迁移会删除历史上写入的 `tdb2.quad-indexes` 配置行。
> - 磁盘量级参考：2.35 亿三元组在 6 索引下实测约 **82 GiB**（≈88GB）。页面「占用空间」按**该租户 TDB2 目录实测字节 ÷ 活三元组总数**标定（不写死系数），可用 `instantiation.storage.estimated-bytes-per-triple` 显式覆盖；租户列表主显示为 `directorySizeBytes` 目录实测值（含 schema/死数据/journal），可直接与 df/du 对账。
> - **存量 4 索引租户不可原地修复**（索引建库时固化、历史数据无法补建 POSG/OSPG），批量装载前置校验会明确报错，需删除租户后重建再重新实例化。
> - 相关：`docs/tdb2-config-guide.md`、`docs/jena-tdb2-vs-oxirs-storage-evaluation.md`。

> ⚠️ `deploy.resources.limits`（`memory` / `cpus`）在 Compose V2 非 swarm 下**同样生效**——映射为容器的 `--memory` / `--cpus` cgroup 限制；仅 `deploy.resources.reservations` 与 `replicas`/`placement` 等 swarm 专属项会被忽略。故上表上限即实际生效的 cgroup 限制，起步应按其规划。内存不足时 agent/dots 会报 "bridge process exited"（cgroup OOM 杀掉 bridge），可调 `.env` 的 `AGENT_MEM_LIMIT` / `DOTS_MEM_LIMIT` / `SERVER_MEM_LIMIT`，或下调 `agent.chat.max-concurrent-chats`，详见 §8.14。
- **网络**：能访问 Docker Hub（拉取公共镜像）

> ⚠️ **Docker 版本要求**：部署包构建与编排依赖以下特性，**Docker 18.09 及更早版本无法安装**：
> - BuildKit 的 `RUN --mount=type=cache/bind`（18.09 的 BuildKit 为实验性、默认关闭，且 `--mount` 支持不完整）；
> - Compose Spec 新语法（Compose 文件无 `version:` 字段、卷 `name:` 字段、`depends_on.condition`）；
> - `docker compose` V2 插件命令（18.09 仅有旧版 Python `docker-compose`，无此命令）。
>
> `deploy.sh` 会检测 `docker compose version`，不满足将直接报错退出。请先升级到 Docker Engine ≥ 20.10（推荐 24.0+）并安装 `docker-compose-plugin`。

### 5.2 安装 Docker（如未安装）

```bash
# Ubuntu/Debian
sudo apt update
sudo apt install -y docker.io docker-compose-plugin
sudo systemctl start docker
sudo systemctl enable docker
```

> **无法用 apt 安装插件时**（内网离线 / 源里没有 `docker-compose-plugin` 包），可直接下载 Compose 插件的单二进制，手动放入 Docker CLI 插件目录：
>
> ```bash
> # 下载对应架构的 docker-compose 二进制到 /tmp（ARM64 为 linux-aarch64）
> # curl -L "https://github.com/docker/compose/releases/latest/download/docker-compose-linux-aarch64" -o /tmp/docker-compose
>
> # 安装到 Docker CLI 插件目录
> mkdir -p /usr/libexec/docker/cli-plugins
> cp /tmp/docker-compose /usr/libexec/docker/cli-plugins/docker-compose
> chmod +x /usr/libexec/docker/cli-plugins/docker-compose
> ```
>
> 验证命令（V2 的 `docker compose` 命令用空格、**不带连字符**）：
>
> ```bash
> docker compose version
> # Docker Compose version v2.36.2
> ```

### 5.3 传输并部署

```bash
# 1. 从构建机器传输到目标 ARM64 服务器
scp ontomind-deploy-arm64-*.tar.gz ontomind-deploy-arm64-*.tar.gz.sha256 user@arm-server:/opt/

# 2. 校验完整性
cd /opt
sha256sum -c ontomind-deploy-arm64-*.tar.gz.sha256

# 3. 解压
tar -xzf ontomind-deploy-arm64-*.tar.gz
cd ontomind-deploy-arm64-*

# 4. 修改配置（必须！）
vi docker/.env
```

**配置项（默认值可直接部署，如需自定义再改）**：

```bash
DB_PASSWORD=your_strong_password_here
REDIS_PASSWORD=your_redis_password_here
JWT_SECRET=your_base64_encoded_jwt_secret_here
# 凭据加密密钥（AES-256-GCM，加密数据源密码/模型 API Key 等）。首次安装可留空（install 会自动提示生成）；升级/重装须沿用旧钥，切勿重新生成。
ENCRYPTION_KEY=
CORS_ALLOWED_ORIGINS=http://localhost,http://your-domain.com
```

> **生成 `ENCRYPTION_KEY`（三步）**：
>
> ```bash
> # ① 终端执行，得到一把随机密钥（每次输出都不同）
> openssl rand -base64 32
>
> # ② 把整串输出（末尾可能带一个 =，是 Base64 填充，整串保留别截断）复制下来
> # ③ 粘到上面 ENCRYPTION_KEY= 后面，再照常执行下面的 install
> ```
>
> 每环境独立生成一把、不跨环境复用；写入后永不再改、离线备份。
>
> **新版本的导出包已把 `docker/.env` 的 `ENCRYPTION_KEY` 置空**，`install` / `update` / `start` / `restart`（凡启动服务的命令）都会在启动前检查为空时红字提示：
> - **首次安装** → 提示执行 `openssl rand -base64 32` 生成并填入 `docker/.env`；
> - **升级/重装**（检测到已有数据卷）→ 红色+感叹号提示从【上次安装目录】的 `docker/.env` 复制原 `ENCRYPTION_KEY` 过来，**严禁重新生成**（重新生成=旧密文永久解不开）。
>
> 因此首次安装可手动按三步生成，也可留空让 `install` 提示后再填。

> **重要**：`DB_PASSWORD` / `REDIS_PASSWORD` 只在 PostgreSQL/Redis 数据卷【首次初始化】时生效，务必在**首次 `install` 之前**改好；安装后再改 `.env` 不会生效，反而会让后端报 `password authentication failed` 连不上库。安装后要改库密码 / Redis / MinIO / Polaris 密码请用 §8.15 的 `rotate-credentials.sh`。

```bash
# 5. 执行安装（自动导入自建镜像 + 拉取 ARM 公共镜像）
sudo bash deploy.sh install

# 6. 验证
sudo bash deploy.sh status
```

浏览器访问：`http://服务器IP:17386/ontomind`

**主要服务端口**（默认值，可在 `docker/.env` 中修改）：

| 端口 | 服务 |
|------|------|
| 17386 | 网页（Nginx 前端入口） |
| 17387 | 后端 API |
| 8002 | Agent API |
| 8090 | 多模知识（已废弃，前端已屏蔽，不部署） |
| 8101 | MCP API |
| 23876 | JupyterHub（Notebook） |
| 3826 | MinIO 控制台 |

> 网页（17386）对外直接访问；其余服务默认通过 Nginx 反向代理对外。内部端口（PostgreSQL 34352、Redis 27379、OxiRS 63871、Polaris 8181、Ray 5389、MinIO S3 3825）仅建议内网访问。

### 5.4 日常运维

| 命令 | 说明 |
|------|------|
| `sudo bash deploy.sh start` | 启动服务 |
| `sudo bash deploy.sh stop` | 停止服务 |
| `sudo bash deploy.sh restart` | 重启服务 |
| `sudo bash deploy.sh status` | 查看状态 |
| `sudo bash deploy.sh logs` | 查看所有日志 |
| `sudo bash deploy.sh logs nginx` | 查看指定服务日志 |
| `sudo bash deploy.sh update` | 更新镜像并重启 |
| `sudo bash deploy.sh uninstall` | 卸载（删除所有数据） |
| `sudo bash deploy.sh uninstall --keep-data` | 卸载（保留数据卷） |

> **注意**：以上命令需要在部署包解压后的安装目录（`deploy.sh` 所在目录）下执行。

### 5.5 Docker 容器日志

当不方便切换目录或需要查看未纳入 `deploy.sh` 管理的容器日志时，可直接使用 Docker 原生命令（无需切换到安装目录）：

| 命令 | 说明 |
|------|------|
| `docker logs ontomind-nginx --tail 300` | 查看 Nginx 最近 300 行日志 |
| `docker logs ontomind-server --tail 300` | 查看 Java 后端最近 300 行日志 |
| `docker logs ontomind-agent --tail 300` | 查看 Python Agent 最近 300 行日志 |
| `docker logs ontomind-jupyterhub --tail 300` | 查看 JupyterHub 最近 300 行日志 |
| `docker logs ontomid-postgres --tail 300` | 查看 PostgreSQL 最近 300 行日志 |
| `docker logs ontomind-redis --tail 300` | 查看 Redis 最近 300 行日志 |
| `docker logs ontomind-oxirs --tail 300` | 查看 OxiRS 推理引擎最近 300 行日志 |
| `docker logs -f ontomind-server` | 实时跟踪 Java 后端日志 |

> **说明**：`--tail N` 控制显示最近 N 行，`-f` 实时跟踪输出。

### 5.6 版本更新

> ⚠️ **升级前两件事（老版本升级必读）**：
> 1. **先配 `ENCRYPTION_KEY`**：本次版本新增「可逆凭据落库加密」，老版本存量明文会在新版本首次启动时自动原地加密（5 张表：`tm_datasource.config_json` / `tm_knowledge_base.config_json` / `tm_model_provider.api_key` / `tm_mcp_server.headers_json` / `tm_api_service_config.auth_token`；幂等、无需手工迁移）。密钥必须**在首次启动新版本前**写入 `docker/.env`（见 §5.3），否则后端拒绝启动。每环境独立一把 `openssl rand -base64 32`，写入后**永不再改**、必须离线备份（改了/丢了 → 存量密文解不开，凭据静默失效）。
> 2. **保留目标机改过的 `.env`**：新部署包里的 `docker/.env` 是**构建机**的配置，且 `ENCRYPTION_KEY` 已被**置空**。解压到新目录直接 `update` 会用构建机值顶掉目标机改过的 `DB_PASSWORD`（报连接失败，响亮），`ENCRYPTION_KEY` 为空则 `update` 前检查会**红色+感叹号**拦下、提示你复制上一版的原钥（不会再静默失效）。平台登录 admin 密码在数据库里，`update` 不碰数据库数据，不受影响。

```bash
# 在构建机器上
bash docker/arm64/build.sh                    # 重新构建
bash docker/arm64/deploy-export.sh            # 重新导出

# 传输到服务器
scp ontomind-deploy-arm64-*.tar.gz user@arm-server:/opt/

# 在服务器上
cd /opt
tar -xzf ontomind-deploy-arm64-*.tar.gz
cd ontomind-deploy-arm64-*

# 把上一版安装目录改过的 .env 带过来（保留 DB_PASSWORD / ENCRYPTION_KEY / JWT_SECRET 等）
cp /opt/<上一版安装目录>/docker/.env ./docker/.env

sudo bash deploy.sh update                    # 重新导入镜像 + 重启
```

> 判断标准：`update` 前后 `docker/.env` 里的 `DB_PASSWORD` 与 `ENCRYPTION_KEY` 必须与目标机数据库 / 密文一致。

### 5.7 卸载

```bash
# 完全卸载（删除所有数据）
sudo bash deploy.sh uninstall

# 卸载但保留数据卷（下次安装可复用）
sudo bash deploy.sh uninstall --keep-data

# 复用数据卷重新安装
sudo bash deploy.sh install --reuse-data
```

> **数据卷默认总是保留**：`install` / `update` / `restart` 都不会清数据，只有 `uninstall`（不带 `--keep-data`）才会删除数据卷。因此 `install --reuse-data` 本质是语义标注——数据卷始终复用，除非你显式执行不带 `--keep-data` 的 `uninstall`。
>
> **ENCRYPTION_KEY 跟随数据走**：保留数据卷重装（`install --reuse-data`）必须用原 ENCRYPTION_KEY，改了=存量密文解不开、凭据静默失效；只有不带 `--keep-data` 的 `uninstall` 删库后，才需重新 `openssl rand -base64 32` 生成新 ENCRYPTION_KEY。

### 5.8 Docker 网络子网（网段冲突处理）

平台所有服务统一挂在一个名为 `ontomind-net` 的 bridge 网络下。ARM64 Compose 显式指定了网络名称，在 Docker 中的**实际名称为 `ontomind-arm64-net`**（与 x86 的 `docker_ontomind-net` 完全隔离）。

**默认子网**：Compose 已显式固定子网为 `172.30.0.0/16`（网关 `172.30.0.1`），避免 Docker 从默认地址池自动分配——若不固定，Docker 会按 `172.17/172.18/172.19…` 顺序顺延分配，可能落到与宿主机内网/VPN 冲突的网段（例如 172.19）。

配置位于部署包 `docker/docker-compose.yml` 文件末尾：

```yaml
networks:
  ontomind-net:
    name: ontomind-arm64-net
    driver: bridge
    ipam:
      config:
        - subnet: 172.30.0.0/16
          gateway: 172.30.0.1
```

**安装前调整**：若 `172.30.0.0/16` 与目标服务器内网/VPN 冲突，在**首次 `install` 之前**编辑解压后的 `docker/docker-compose.yml`，把上面的 `subnet`/`gateway` 换成不冲突的网段（如 `10.90.0.0/16`），再执行安装即可。

**已安装环境调整**：若环境已装好才发现网段冲突，改法如下（数据卷不丢，但会有短暂停机）：

```bash
cd <部署包解压目录>          # deploy.sh 所在目录

# 1. 编辑 docker/docker-compose.yml，把 subnet/gateway 换成新网段
vi docker/docker-compose.yml

# 2. 停服（deploy.sh 内部走 docker compose down，会连带删除网络）
sudo bash deploy.sh stop

# 3. 确认旧网络已删除（应无输出）；若提示仍有活动端点，手动清理
docker network ls | grep ontomind-net
docker network rm ontomind-arm64-net   # 仅当上一步仍有残留时执行

# 4. 重新拉起，新子网生效
sudo bash deploy.sh start

# 5. 验证子网已切换
docker network inspect ontomind-arm64-net | grep -A3 Subnet
```

> **注意**：`stop`/`down` 只删容器和网络，**不删数据卷**（Postgres/Redis/TDB2/MinIO 等数据都在命名卷里），所以改网段不会丢数据；切勿使用 `docker compose down -v`。

---

## 6. 编译策略说明

`build.sh` 和 Dockerfile 会根据宿主机自动选择策略：

| 服务 | x86 宿主机 | ARM64 宿主机 |
|------|-----------|-------------|
| OxiRS (Rust) | 交叉编译 `aarch64-unknown-linux-gnu`（~15 min） | **原生编译**（~10 min，无需交叉工具链） |
| Server (Java) | x86 Maven 编译 → ARM JRE | **ARM Maven 原生编译** → ARM JRE |
| 前端 (Node.js) | x86 Node 构建 → ARM Nginx | **ARM Node 原生构建** → ARM Nginx |
| Python 服务 | QEMU 模拟 pip install | **原生 pip install** |
| JupyterHub | QEMU 模拟 | **原生构建** |

> Dockerfile 使用 `BUILDPLATFORM` / `TARGETPLATFORM` 自动判断是否需安装交叉编译工具链。宿主机 = 目标平台时，直接原生编译。

### 存储隔离

| 产出 | x86 路径 | ARM64 路径 |
|------|---------|-----------|
| OxiRS 二进制缓存 | `lib/oxirs/` | `lib/oxirs-arm64/` |
| Docker 镜像标签 | `<name>:latest` | `<name>:latest-arm64` |
| Docker 网络 | `docker_ontomind-net` | `ontomind-arm64-net` |
| 部署包输出 | `ontomind-deploy/` | `ontomind-deploy-arm64/` |

---

## 7. 目录结构

```
docker/arm64/
├── build.sh                   # ARM64 构建主脚本
├── build.ps1                  # PowerShell 入口
├── deploy-export.sh           # 部署包导出
├── docker-compose.yml         # ARM64 Docker Compose
├── pull-build-images.sh       # 预拉构建用基础镜像
├── pull-public-images.sh      # 预拉运行用公共镜像
├── prepare-oxirs.sh           # 一键交叉编译 OxiRS 二进制
├── oxirs/
│   ├── Dockerfile             # OxiRS 自适应编译
│   └── build.sh               # OxiRS 独立交叉编译 + 缓存二进制（与 x86 版对称）
├── server/
│   └── Dockerfile             # Server ARM64 运行时

ontomind-agent/lib/
├── oxirs/                     # x86 OxiRS 二进制缓存
└── oxirs-arm64/               # ARM64 OxiRS 二进制缓存
```

---

## 8. 常见问题

### 8.1 确认宿主机环境类型

```bash
# 运行 build.sh 时会自动输出检测结果：
#   宿主机: aarch64 (原生 ARM64 编译)       ← 真实 ARM 硬件
#   宿主机: aarch64 (QEMU 模拟 ARM)          ← QEMU VM，性能受限
#   宿主机: x86_64 (x86 交叉编译/模拟)       ← x86 宿主机

# 也可手动检查
cat /proc/cpuinfo | grep -i "model name\|Hardware\|CPU implementer"
systemd-detect-virt 2>/dev/null  # 输出 "none" 表示物理机
```

### 8.2 "exec format error" 运行 ARM 镜像

**原因**：在 x86 机器上直接运行 ARM64 镜像，未通过 QEMU。

**解决**：确保已安装 qemu-user-static 并注册 binfmt_misc：

```bash
docker run --rm --privileged multiarch/qemu-user-static --reset -p yes
```

### 8.3 构建时 "no space left on device"

**原因**：Docker 磁盘空间不足或 WSL2 虚拟磁盘已满。

**解决**：

```bash
# 查看磁盘使用
df -h
docker system df
```

> ⚠️ `docker image prune -a` / `docker system prune -a` 会删除**所有**未被容器引用的镜像，包括与 OntoMind 无关的其它镜像，可能破坏其它项目的环境。**数据卷（`ontomind_*`：本体库、数据库、上传文件等）就是你的数据，删了不可恢复，任何情况下都不要为了腾空间去删卷。** 空间不足时只清理镜像：

```bash
# 只清理 OntoMind 自有镜像（不碰其它项目的镜像）
docker image ls --format '{{.Repository}}:{{.Tag}}' 'ontomind/*' | xargs -r -n1 docker image rm -f

# 确需彻底清理镜像（会删掉所有未使用镜像，含其它项目；请确认后执行）
docker image prune -a

# 连构建缓存一起清（牺牲下次构建速度）
docker system prune -a
```

```bash
# 检查 WSL2 虚拟磁盘
# Windows PowerShell:
wsl --shutdown
diskpart
# select vdisk file="C:\Users\<user>\AppData\Local\Packages\...\ext4.vhdx"
# compact vdisk
```

### 8.4 OxiRS 交叉编译报错 "linker not found"

**原因**：缺少 aarch64 交叉编译工具链。

**解决**：Dockerfile.arm64 已自动安装 `gcc-aarch64-linux-gnu`。如果本地交叉编译需要：

```bash
sudo apt install -y gcc-aarch64-linux-gnu
rustup target add aarch64-unknown-linux-gnu
```

### 8.5 公共镜像拉取失败

**原因**：目标 ARM 服务器无法访问 Docker Hub，或 Docker Hub 上 minio/polaris 的 ARM 版本不存在。

**解决**：

```bash
# 检查网络
ping registry-1.docker.io

# 配置 Docker Hub 镜像加速
sudo tee /etc/docker/daemon.json << 'EOF'
{
  "registry-mirrors": ["https://mirror.ccs.tencentyun.com"]
}
EOF
sudo systemctl restart docker

# 手动拉取验证
docker pull --platform linux/arm64 postgres:16-alpine
```

### 8.6 验证镜像架构

```bash
# 检查已构建镜像的架构
docker inspect ontomind/oxirs:latest-arm64 | grep Architecture
# → "Architecture": "arm64"

# 检查运行中容器的架构
docker exec ontomind-oxirs uname -m
# → aarch64
```

### 8.7 WSL2 编译卡死或内存不足

**原因**：Cargo 默认并行编译数与 CPU 核心数相同，280+ 个 crate 同时编译吃爆内存。

**解决**：限制 WSL2 资源 + 降低 Cargo 并发。

1. Windows PowerShell（管理员）创建/修改 WSL 配置文件：

```powershell
notepad "$env:USERPROFILE\.wslconfig"
```

内容：

```ini
[wsl2]
memory=8GB
processors=4
```

2. 重启 WSL：

```powershell
wsl --shutdown
wsl
```

3. 编译时限制并行数：

```bash
cd ~/oxirs-src
CARGO_BUILD_JOBS=2 \
  CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_LINKER=aarch64-linux-gnu-gcc \
  cargo build --release --package oxirs --target aarch64-unknown-linux-gnu
```

### 8.8 NTFS 上编译极慢（3 小时+不动）

**原因**：在 `/mnt/...`（Windows NTFS 挂载）下运行 `cargo build`，WSL2 跨文件系统 I/O 慢 10-20 倍。

**解决**：拷贝源码到 WSL 本地 ext4 文件系统再编译：

```bash
cp -r /path/to/ontomind-platform/ontomind-agent/lib/oxirs-src ~/oxirs-src
cd ~/oxirs-src
# 编译 ...
```

编译完再拷回二进制到项目目录。

### 8.9 proto 文件改动后编译仍报错

**原因**：`build.rs` 缺少 `rerun-if-changed` 指令，Cargo 不会因 proto 文件变更重跑 build 脚本。

**解决**：

1. 确保 `build.rs` 包含 `println!("cargo:rerun-if-changed=proto/oxirs.proto");`
2. 清理 Cargo 缓存：

```bash
rm -rf ~/oxirs-src/target
```

3. 重新拷贝源码并编译（或用 `prepare-oxirs.sh` 一键脚本）。

### 8.10 数据库连接失败（password authentication failed）

**典型报错**：

```
FATAL: password authentication failed for user "ontomind"
```

**原因**：PostgreSQL 密码只在数据卷**首次初始化**时写入；若 `.env` 的 `DB_PASSWORD` 与库内实际密码不一致（安装后又改了 `.env`、或复用了旧数据卷），后端即连不上库。

**解决**：

```bash
# 方式一（推荐，保留数据）：用脚本同时把 .env 与库密码改成一致
# <新密码> 是占位符，直接换成你的真实值（不加尖括号不加引号），例如：
#   cd docker && sudo bash rotate-credentials.sh --apply --db-password MyDbPass_2026
cd docker && sudo bash rotate-credentials.sh --apply --db-password <新密码>

# 或手动：
grep DB_PASSWORD docker/.env
docker exec ontomind-postgres psql -U ontomind -d ontomind \
  -c "ALTER USER ontomind WITH PASSWORD 'ontomind_prod_2026';"
docker restart ontomind-server

# 方式二（全新安装、无数据要保留）：删旧数据卷重来
sudo bash deploy.sh stop
docker volume rm ontomind_postgres
sudo bash deploy.sh start
```

> **注意**：`docker exec ... psql` 走容器本地 socket（trust 认证），不需要旧密码即可修改。

### 8.11 Notebook 任务启动失败：`pull access denied for ontomind/notebook`

**典型报错**：

```
spawn failed: 404 client error for http+docker://localhost/v1.39/images/create?tag=latest&fromimage=ontomind%2Fnotebook:
Not Found ("pull access denied for ontomind/notebook, repository does not exist or may require 'docker login'")
```

**原因**：JupyterHub 的 DockerSpawner 里，每个用户 Notebook 容器的镜像标签曾被写死为 `ontomind/notebook:latest`（x86 标签）。ARM64 环境实际构建/导入的是 `ontomind/notebook:latest-arm64`，于是本地找不到 `:latest`，DockerSpawner（默认 `pull_policy=ifnotpresent`）就转去 Docker Hub 拉取，而 `ontomind/notebook` 是本地自建镜像、Docker Hub 上不存在，遂返回 404。

**解决**：

```bash
# 临时修复（无需重新构建）：把已导入的 ARM64 镜像再打个 :latest 标签
docker tag ontomind/notebook:latest-arm64 ontomind/notebook:latest
```

> 已通过代码修复：`jupyterhub_config.py` 的镜像标签改为读环境变量 `ONTOMIND_NOTEBOOK_IMAGE`（默认 `ontomind/notebook:latest`），并设置 `pull_policy=never` 禁止拉取 Docker Hub；`docker/arm64/docker-compose.yml` 的 jupyterhub 服务已传入 `ONTOMIND_NOTEBOOK_IMAGE=ontomind/notebook:latest-arm64`。重新构建 + 导出部署后无需再手动打 tag。

**正式修复**（重新构建部署）：

```bash
# 构建机
bash docker/arm64/build.sh --service agent      # 重建 jupyterhub 镜像
bash docker/arm64/deploy-export.sh

# 服务器
sudo bash deploy.sh update
```

### 8.12 构建时报 "failed to resolve source metadata ... EOF"

**典型报错**：

```
ERROR [internal] load metadata for docker.io/library/python:3.11-slim-bookworm:
ERROR: failed to solve: python:3.11-slim-bookworm: failed to resolve source metadata
for docker.io/library/python:3.11-slim-bookworm: failed to copy: httpReadSeeker: failed open: EOF
```

**原因**：containerd 镜像存储下，`buildx build` 解析 `FROM` 基础镜像 metadata 时**不走** daemon 的 registry-mirrors，直连 docker.io 超时（国内网络）。

**解决**（已内置）：`build.sh` 构建前会自动预拉全部构建用基础镜像（见 §2.1），该报错通常不会再出现。若镜像源临时不可达或想手动预拉，可单独执行：

```bash
bash docker/arm64/pull-build-images.sh            # 预拉（幂等，命中缓存秒过）
bash docker/arm64/pull-build-images.sh --no-cache # 强制重拉
```

拉取走 `docker.1ms.run` 镜像源，也可 `MIRROR=... bash docker/arm64/pull-build-images.sh` 覆盖。注意：该脚本会把 arm64 运行时基础镜像临时打上 plain tag，构建结束（含中断）由 build.sh 的 `trap` 自动恢复 amd64；若中断未恢复，手动执行 `bash docker/arm64/pull-build-images.sh --restore-amd64`。

### 8.13 部署失败如何输出失败日志

**现象**：`deploy.sh install` / `update` 执行后报错或服务未正常拉起，但脚本打印的信息不足以定位问题（`deploy.sh` 后台启动时错误日志被吞掉，或只显示 `failed` 不含具体原因）。

**解决**：进入部署包的 `docker/` 目录，前台执行 `docker compose up`，即可把构建与启动阶段的完整错误日志直接打印到终端：

```bash
cd <部署包解压目录>/docker

# 前台启动，容器启动日志与报错会实时滚动输出到当前终端
docker compose up

# 若需强制重建镜像后再启动（镜像缺层/损坏时）
docker compose up --build
```

> **说明**：
> - `docker compose up`（不带 `-d`）前台运行，所有服务的构建日志、启动日志、报错堆栈会直接打印出来，`Ctrl+C` 可停止。
> - 部署包镜像已随 `images.tar` 导入，通常无需 `--build`；仅当镜像缺层/损坏时才加 `--build`。
> - 定位问题后，回看日志可用 `docker compose logs <服务名>`，容器状态用 `docker compose ps` / `docker ps -a`。

### 8.14 本体智能体报 "bridge process exited"（OOM / 原生崩溃）

**现象**：本体智能体对话中途报 `Bridge process exited (exit=-9 / 137 / -11 / 139)`，且部分环境复现、部分不报。

**原因**：`ontomind-agent`（及 `ontomind-dots` 主动值守/建模）容器内存上限旧版写死为 512M，容器内同时运行 FastAPI 主进程 + 最多 `max-concurrent-chats` 个 Hermes bridge 子进程（每个都是一个持久化 AIAgent 进程）。并发多、上下文长或生成 word/pdf 时超限，cgroup OOM killer 杀掉 bridge（SIGKILL，退出码 -9/137）。退出码 -11/139 则多为原生崩溃——ARM64 环境经 QEMU 模拟 x86 镜像、或旧版 qemu（<8.2，无 MOPS）时尤为常见（见 §8.1/§8.2）。

**解决**：
1. 在 `docker/.env` 调大 `AGENT_MEM_LIMIT` / `DOTS_MEM_LIMIT`（默认均 5G），按宿主内存改到 8G 或更大，然后重建容器：
   ```bash
   # 编辑 docker/.env
   AGENT_MEM_LIMIT=8G
   DOTS_MEM_LIMIT=8G

   # 重建生效（内存上限是容器 cgroup 限制，必须重建，运行中无法动态调整）
   docker compose up -d --force-recreate ontomind-agent ontomind-dots
   ```
2. 若内存有限、无法调大，可在平台「系统配置参数」下调 `agent.chat.max-concurrent-chats`（= 最大 bridge 数），从默认 20 降到 3~5。
3. 若退出码为 -11/139（原生崩溃），优先确认为原生 arm64 镜像 + 新版 qemu（≥8.2），而非 x86 镜像经 QEMU 模拟。

**确认**：`docker inspect ontomind-agent | grep -i oom` 出现 `"OOMKilled": true` 即为容器 OOM。

### 8.15 安装后修改各类密码（DB / Redis / MinIO / Polaris）

**背景**：`DB_PASSWORD` / `REDIS_PASSWORD` / `POLARIS_ROOT_SECRET` 都是「首卷初始化 / bootstrap」语义——只在首次安装时写进数据卷或库，安装后只改 `.env` **不会生效**（DB 还会让后端连不上库）；`MINIO_ROOT_USER` / `MINIO_ROOT_PASSWORD` 的 root 凭据只在首次启动写进数据卷（`.minio.sys/config`），改 `.env` + 重启**不生效**。要修改这些凭据，用部署包 `docker/` 里的 `rotate-credentials.sh`（同时改数据层并写回 `.env`）：

```bash
cd <部署包解压目录>/docker

# 自己指定新密码：只改给出的组件，其余不动；不加 --apply 为干跑（只打印不改）
sudo ./rotate-credentials.sh --apply --db-password <值>          # 只改 DB
sudo ./rotate-credentials.sh --apply --redis-password <值>       # 只改 Redis
sudo ./rotate-credentials.sh --apply --minio-root-user <值> --minio-root-password <值>   # 只改 MinIO（两个须同时给）
sudo ./rotate-credentials.sh --apply --polaris-root-secret <值>  # 只改 Polaris
# 多个可同时给，如 --db-password <值> --redis-password <值>

# <值> 是占位符，换成真实值直接写（不加尖括号不加引号），改几个写几个。例如只改 DB 和 Redis：
sudo ./rotate-credentials.sh --apply --db-password MyDbPass_2026 --redis-password MyRedisPass_2026
```

各组件修改机制（脚本内部已处理）：
- **DB**：`ALTER USER`（容器本地 socket trust 认证，无需旧密码）→ 全栈重启
- **Redis**：重启按新 `REDIS_PASSWORD` 生效（arm64 用 `--requirepass` 命令行参数、无 redis.conf；AOF/RDB 数据不受影响）
- **MinIO**：停容器 + 删除 `/data/.minio.sys/config/config.json`，重启按新 `MINIO_ROOT_*` 重建（对象数据不受影响）
- **Polaris**：`DROP SCHEMA polaris_schema` 后重跑 `init-polaris.sh` 重建 realm（RSA 密钥在卷里不受影响）

> **注意**：
> - 值须 URL/Shell 安全：DB/Redis/Polaris 限 `[A-Za-z0-9._-]+`；MinIO access key 限 `[A-Za-z0-9]+`（3~128 位）、secret key 限 `[A-Za-z0-9._-]{8,}`。
> - `--apply` 末尾会执行 `docker compose up -d --force-recreate` 全栈重启，各服务短暂中断。
> - 数据库连接失败（password authentication failed）的修复见 §8.10。
