# OntoMind 智能本体平台

OntoMind 是一站式智能本体管理平台，覆盖本体建模、知识抽取、语义推理、智能知识问答和本体实例化的完整生命周期。平台深度融合 **LLM（大语言模型）+ 语义网技术（OWL2/RDF/SPARQL/SWRL）**，将结构化数据、非结构化文档和行业标准本体（FIBO/IOF）转化为可推理、可查询、可应用的语义知识库。

---

## 使用场景

| 场景 | 说明 |
|------|------|
| **企业知识图谱构建** | 从数据库、Excel、PDF、Word、PPT 等多源异构数据自动抽取本体模型和实例数据，形成企业级知识图谱 |
| **智能问答与语义检索** | 基于本体模型的自然语言问答（KBQA），支持 SPARQL 精确查询 + 向量语义搜索 + 图分析融合 |
| **行业标准本体落地** | 导入 FIBO（金融）、IOF（制造）等行业标准本体，结合企业数据完成实例化和定制扩展 |
| **数据治理与标准统一** | 通过 OWL2 本体定义业务术语标准，利用推理器（HermiT/Pellet）自动发现数据冲突和逻辑不一致 |
| **规则驱动的决策支持** | 定义 SWRL 业务规则，基于本体推理实现自动分类、合规校验、风险预警等智能决策 |
| **SHACL 约束校验** 🆕 | 基于 W3C SHACL 的形状约束校验，从 Markdown 提取阶段自动派生业务硬约束（数值/枚举/长度/必填/正则），模式级（TBox）+ 实例级（ABox）双插入点校验，违规看板逐条追踪 |
| **大模型幻觉抑制** | 以结构化本体三元组替代扁平文本块作为知识锚点，LLM 输出受限于 Schema 约束和关系路径，从根本上减少事实性错误 |
| **复杂任务上下文压缩** | 本体图遍历按需提取精准子图，替代全量文档检索，大幅降低 Token 消耗（可达 80% 以上），支撑多跳推理和长链关联任务 |
| **多模数据探索与预处理** 🆕 | 基于 Jupyter AI Notebook 的交互式数据分析，Schema-aware AI 辅助编码（Python/SQL/SPARQL），Ray 定时计算任务，填补数据接入与本体构建之间的探索空白 |
| **多智能体协同访问** 🆕 | 通过 A2A (Agent-to-Agent) 协议向外部 AI Agent 发布本体知识库和 MCP 工具，支持跨系统多智能体协同推理与知识共享 |
| **决策审计与溯源** 🆕 | 决策作为一等节点（QUERY/UPDATE/INFER/ACTION/TOOL），PostgreSQL 元数据 + PROV-O 溯源命名图双存储，任务流程跟踪、相似决策检索、MinIO 冷存储归档 |
| **跨会话记忆与用户画像** 🆕 | 本体智能体四层分层记忆（滚动摘要/事实萃取/用户画像/长期记忆），跨会话长期记忆经 embedding 向量检索召回，Redis 持久化可配 TTL，用户可在「我的画像」查看/纠偏/清除 |
| **主动值守与告警监控** 🆕 | 主动值守 Dots 服务「小智」7×24 值守平台：扫描容器日志/实例化流水线/多模计算任务告警并经 LLM 归类播报，实时采集系统资源（CPU/内存/磁盘/网络 IO），每 5 分钟主动推送健康建议；交互式本体建模与本体智能体进程级隔离 |
| **细粒度数据权限管控** 🆕 | 组织/组/角色/策略四层 IAM：本体类级与谓词级 DENY/ALLOW 脱敏、数据源表级/列级鉴权、外部 MCP 工具级授权，按「组织→租户→实例库」层级继承；平台超管旁路 + 会话级数据源白名单收口 |
| **多租户数据隔离** | 支持多个租户独立管理本体实例和数据源，适用于 SaaS 多客户场景 |

---

### 本体知识图谱 vs 传统向量 RAG：为什么能减少幻觉？

传统向量 RAG 依赖文本块的**语义相似度**进行检索，存在三个结构性缺陷：文本块切分导致关系断裂、语义相近不等于逻辑相关（如"保温杯"与"保温大棚"误匹配）、无法支持跨文档多跳推理。2025 年多项基准研究表明，本体知识图谱通过**结构化关系建模**从根本上弥补了这些缺陷。

| 维度 | 传统向量 RAG | 本体知识图谱 RAG |
|------|:-----------:|:---------------:|
| **检索原理** | 文本块向量相似度 | 实体关系图遍历 + SPARQL 精确查询 |
| **多跳推理** | 弱 — 孤立文本块无法关联 | 天然支持 — 沿关系边遍历至 N 跳 |
| **幻觉率** | 依赖 chunk 切分质量（基准 13.52%~18.86%） | 结构化 Schema 约束 + 类型系统（Walk&Retrieve: 12.74%） |
| **答案准确率** | Naive RAG 在技术数据上仅 43.82%，甚至低于纯 LLM（49.20%） | LightRAG（图增强）达 92.75% |
| **Token 效率** | 全量文档检索，3,000~31,000 tokens | 子图按需展开，~1,500~5,500 tokens，约 **8x 节省** |
| **可解释性** | 低 — 向量打分黑箱 | 高 — 推理路径可视化追溯 |
| **知识更新** | 需重新嵌入 | 增量图更新（LLM 提取事实 → TBox 校验 → TDB2 追加 → 增量推理），无需重索引 |
| **关系保留** | 断裂 — 引用/推导/对立等关系丢失 | 结构化保留 — Subject-Predicate-Object 三元组 |

#### 本体抑制幻觉的三大核心机制

1. **Schema 类型约束** — OWL2 本体通过 `rdfs:domain`、`rdfs:range`、`owl:Restriction` 等约束，限定了属性和类之间的合法关系组合。LLM 在生成 SPARQL 或作答时，必须遵守这些语义边界，避免了传统 RAG 中常见的"张冠李戴"式事实错误。

2. **关系路径推理** — 知识图谱天然保留了实体间有向的语义关联。从问题实体出发，沿关系边一步步遍历至答案节点，形成完整的推理链。这种透明性使得幻觉来源可定位、可调试，例如在 KBQA 中 SPARQL 查询路径可被直接审计——而向量 RAG 只能给出一个相似度分数。

3. **递进式查询策略** — OntoMind 的 KBQA Agent 实现了"精确匹配 → 模糊匹配 → Schema 浏览兜底"的递进策略：先用精确 IRI 和 `rdfs:domain` 约束查询，无结果时回退到宽松条件，最终以类统计信息兜底，确保每个结果都锚定在真实知识库数据上，严格禁止 LLM 虚构答案。

#### 典型应用：高精度领域的幻觉控制

| 领域 | 幻觉控制效果 | 来源 |
|------|-------------|------|
| **金融** | GraphRAG 减少 **6%** 幻觉，Token 消耗降低 **80%**，矛盾检测复杂度降低 **734x** | GenAIK Workshop 2025 |
| **公共卫生** | 多证据 KG 框架 MEGA-RAG 幻觉减少 **>40%**，F1 达 0.790 | PMC 2025 |
| **文化计算** | 本体增强 RAG（OB-RAG）在忠实度和答案相关性上全面超越传统 RAG | ScienceDirect 2025 |
| **通用问答** | Walk&Retrieve 零样本 KG 游走准确率 **57.08%**（传统 RAG 仅 14.73%） | SIGIR 2025 |

> **结论**：本体知识图谱通过结构化 Schema 约束、关系路径推理和递进式查询策略，在减少大模型幻觉方面相比传统向量 RAG 具有根本性优势。当前产业界最佳实践趋向于 **"图索引 + 向量索引 + 全文索引"多引擎融合架构**（如 Fusion GraphRAG），OntoMind 平台的本体智能问答（KBQA）服务正是这一架构的落地实现。

---

## 核心优势

### 1. LLM + 语义网深度融合
- **Hermes CLI 智能体**：基于 Hermes CLI 的全功能 AI 对话引擎，集成 MCP 协议、技能系统和工具调用链追踪
- **后端直连 LLM 引擎**：文件转 Markdown、本体建模（Markdown → OWL2）、实例化 RML/TTL 引擎等 AI 能力由 Java 后端直连 LLM 完成，系统 Prompt 模板统一由 `resources/prompts/` 资源文件承载、后台可维护
- LLM 负责自然语言理解、实体抽取、Schema 推断、SPARQL 生成等智能任务
- 语义网技术（OWL2/RDF/Jena）保证知识的精确性、可推理性和标准化
- 两者互补：LLM 提供灵活性，语义网提供确定性

### 2. 全生命周期覆盖
- **建模** → **抽取** → **推理** → **实例化** → **应用** → **精调** 一站式闭环
- 支持 Markdown 描述文档 → AI 自动提取 → 完整 OWL2 本体模型
- **新增**：本体管理增强精调工作台，支持对象类型/关系类型/SWRL 规则的可视化人工精调
- **🆕 本体增量更新**：Markdown 持续迭代时，将新提取的 TTL 版本与已有版本做语义对比合入，产出合并后的新 TTL 版本，支持合并前后左右对比与在线编辑

### 3. 多源异构数据集成
- 结构化数据：JDBC（MySQL/PostgreSQL/Hive/ClickHouse/Doris/StarRocks/OceanBase/Oracle/GaussDB/达梦 DM）、REST API、MQ
- 非结构化数据：PDF、Word、Excel、PPT、HTML、CSV（AI 自动转 Markdown → 本体抽取）
- RDF 标准格式：TTL（Turtle）、OWL/RDF 直接导入
- **🆕 OPC 文件兼容性增强**：WPS/流式工具生成的 docx/xlsx/pptx（data descriptor 流式 ZIP）可正常解析，自动重写为标准本地头并修复 core.xml 缺失属性

### 4. OxiRS gRPC 推理引擎 + 双 OWL 推理器 + SHACL 约束校验 + 嵌入式三员组存储
- **OxiRS gRPC (Rust)**：高性能原生规则推理引擎，6 个 RPC API（ForwardChain / BackwardChain / IncrementalUpdate / RegisterRules / RemoveRules / HealthCheck），FC+BC 双模式，RETE 网络 + 半朴素迭代，gRPC 协议协同。Java 侧 SwrlRuleClassifier 三阶段分类流水线（结构分析 → 依赖图 → FC/BC 决策），Jena GenericRuleReasoner 作为 fallback。🆕 支持内部时间预算到期返回部分结果（`partial` + `timed_out_rule_ids`，已完成规则结果照常生效、超时规则告警降级）；自连接 + builtin 规则分流到 Java SPARQL hash join 求值，避免 OxiRS 笛卡尔积中间绑定爆炸
- **HermiT**：OWL2 DL 标准推理器，与 Protégé 一致
- **Pellet**：支持 SWRL 规则推理 + 解释生成
- **🆕 Jena SHACL**：W3C SHACL 形状约束校验引擎（与现有 Jena 同源同版本），模式级（TBox）+ 实例级（ABox）双插入点校验，闭环「Markdown → 本体 → 实例化 → 校验」端到端链路
- **Jena TDB2**：嵌入式持久化三员组存储 + SPARQL 查询
- **Jena ARQ**：进程内 SPARQL 查询引擎，直接对 TDB2 Dataset 执行查询（已移除内嵌 Fuseki HTTP 端点，如需对外 HTTP 端点可启用独立 Fuseki 容器）

### 5. 灵活的实例化管道
- 5 步向导式流水线：数据源选配 → AI 映射 → 实例生成 → 预览编辑 → 加载入库
- 支持全量覆盖和增量追加两种加载模式
- 支持 Cron 定时调度，实现数据的周期性自动同步
- **🆕 RML/TTL 引擎 Java 化**：RML 映射生成、TTL 解析修正、IRI 自动对齐、字面量转义等纯逻辑从 Python 平移为 Java 工具类（RmlEngineUtils / RmlRuleGenerator / TtlIriCorrector / TtlPostProcessor），集成 rmlmapper.jar，流水线 TTL 由 DB 字段承载（original_ttl / uploaded_ttl），摆脱对 Agent 文件目录的依赖
- **🆕 双引擎实例生成 + 堆内存可配置**：Step3 实例生成支持 **SDM-RDFizer**（默认，索引 + 并行 join，大表/多 join 场景更快）与 **RMLMapper**（Java 单线程）双引擎切换，吃同一份 RML 映射规则；RMLMapper 子进程堆内存可配置（`pipeline.rmlmapper.heap`，默认 4g 原为 1g），修复大表/多 join 实例化任务 OOM，容器内存上限 3072M→16384M 配套上调
- **🆕 join 字段配对检测**：RML 规则生成时对对象属性 join 做自引用列名告警、值域匹配率检测、join 规模预警（两表行数乘积 ≥ 1 亿），疑似配错结果经日志回传 Step3 界面，指引回 Step2 修正「目标匹配列」

### 6. 本体智能问答 + 知识更新闭环
- **本体智能体（Agent KBQA）**：5 意图识别（sparql_query / concept_explain / structure_analysis / knowledge_update / general_chat）+ 渐进式 SPARQL 查询 + 图谱 BFS 扩展 + 推理链剥离流式输出
- **知识更新闭环**：LLM 事实提取 → NeSyS TBox 校验 → TDB2 增量写入 → OxiRS 增量推理，实现问答到知识图谱的完整写入闭环
- **🆕 分层记忆与用户画像**：滚动摘要 + 事实萃取 + 用户画像 + 跨会话长期记忆（embedding 向量检索召回），四层 Redis 持久化（TTL 可配）、不可用降级纯内存并自愈重连，「我的画像」可查看/纠偏/清除

### 7. MCP 标准协议 + 公共 MCP 基础设施
- **双 MCP Server 架构**：Java 内置 MCP（13 个本体知识工具，JSON-RPC + SSE）+ ontomind-mcp 公共 MCP（6 个全平台资产目录工具，FastMCP）
- 支持 API Key 双通道认证（数据库动态 Key + 环境变量静态 Key）+ 工具白名单按需暴露
- MCP 启动韧性增强：Polaris 不可用时自动降级到 Server REST API
- **外部 MCP 服务管理**：第三方 MCP 服务注册表（http/sse），CRUD + 启停 + 连接测试 + 查看工具，服务端最小 MCP 客户端双协议自动协商（2026-07-28 现代 + 2024-11-05 旧版），支持并行工具调用开关
- **🆕 外部 MCP 代理网关（deny-by-default）**：Hermes 不再直连外部 MCP，统一经 `/api/v1/mcp/servers/{serverId}/mcp` 网关按当前主体做「服务级 + 工具级」IAM 判定后再转发，堵住「agent 直连绕过工具级 DENY」的软拦截；无数据角色主体零授权默认拒绝，SSE 传输暂不支持代理
- **MCP 可观测与可调**：只读工具结果短 TTL 缓存（避免重复查询），工具查询参数（返回行数/截断/上限/缓存 TTL）后台可配置
- 可被任何 MCP 兼容的 AI Agent 客户端集成（Hermes CLI / Jupyter AI / Cursor / Claude Desktop）

### 8. A2A (Agent-to-Agent) 多智能体协同协议 🆕
- 实现 Agent-to-Agent 协议（兼容 openJiuwen），支持跨系统多智能体协同
- 动态 Agent Card 发布：MCP 工具 + 磁盘技能 + 内置智能体三源合并，支持选择性发布
- JSON-RPC 2.0 标准路由：`tasks/send` / `tasks/sendSubscribe` / `tasks/resubscribe` / `tasks/get` / `tasks/list` / `tasks/cancel`
- SSE StreamManager 流管理：支持断线重连、超时清理、任务状态追踪
- 实例化库选择性发布：将已加载数据的本体实例库暴露给外部 Agent 消费
- 前端可视化管理：Agent Card 配置、Skill 白名单勾选、实例库发布管理、远程 Agent 发现

### 9. 灵活的第三方模型接入
- 内置 5 种提供商类型（DeepSeek/Qwen/OpenAI/Zhipu/Custom）
- **自定义类型支持任意 OpenAI 兼容 API**：Ollama、vLLM、Together AI、Groq、本地私有化部署等
- 统一 `ChatOpenAI` 客户端，即插即用，无需额外适配
- 可视化模型管理：连接测试、在线对话调试、能力标签、启停控制
- 🆕 认证方式可配（`BEARER` / `RAW`）：私有化部署模型常不带 `Bearer` 前缀，可按供应商切换 `Authorization` 头格式
- 支持环境变量一键初始化默认模型

### 10. 企业级基础设施
- 多租户架构 + JWT 认证 + 粗粒度 RBAC（ADMIN / OPERATOR / VIEWER）
- **🆕 细粒度 IAM 权限**：自研 PDP + SparqlGuard + PG 策略表，主体按「组织 → 组 → 角色」继承、资源按「组织 → 租户 → 实例库」继承；支持本体类级/谓词级 DENY/ALLOW 脱敏、数据源表级/列级鉴权与列脱敏、外部 MCP 工具级授权；DENY 压过 ALLOW、默认拒绝，平台超管（`tm_user.role=ADMIN`）全线旁路
- **🆕 会话级数据源收口**：智能体会话签发范围化 token（只带不透明 `scopeRef`），服务端内存注册表保存数据源白名单并支持撤销/审计，未登记即 fail-closed 拒绝，避免智能体越权访问未勾选数据源
- 完善的备份恢复（数据库/Redis/文件/TDB2 全量+增量），🆕 备份产物直写 MinIO（组件级对象 + 清单），存量本地 zip 启动自动迁移
- Docker Compose 一键部署，全链路健康检查

### 11. 多模数据处理引擎（🆕）
- **Polaris 统一元数据管理**：Apache Polaris 驱动的数据目录，自动发现和同步全平台资产（JDBC 表、非结构化文件、本体模型），提供 RBAC 权限隔离和资产标签分类；🆕 元数据 relational-jdbc 持久化落盘（独立 polaris 库，重启不丢 catalog）+ RSA 签名密钥持久化（token 重启不失效）
- **Jupyter AI 交互式 Notebook**：iframe 嵌入 JupyterLab + Jupyter AI v3，内置 OntoMind Persona（6 个 MCP 函数调用），AI 编码辅助（NL → Python/SQL/SPARQL 代码生成），支持 Schema-aware 代码生成与错误修复
- **Ray 异构计算引擎**：Ray Data 驱动的计算任务管理，支持 Notebook 参数化执行、Cron 定时调度、任务历史与日志追踪
- **ontomind-mcp 公共 MCP Server**：自建独立 MCP Server（Port 8101），6 个标准 MCP 工具（catalog_list_namespaces / catalog_list_tables / catalog_get_table_schema / catalog_get_table_relationships / catalog_get_ontology_context / catalog_search），聚合全平台上下文，供 Jupyter AI / Hermes CLI / 外部 Agent 消费
- **数据导入引擎**：Excel/CSV/TXT 文件一键导入到 PostgreSQL 物理表，AI 自动推断列类型（STRING/BIGINT/NUMERIC/DATE/TIMESTAMP 等）、空值检测、分批写入（1000 行/批），支持新建表或追加到已有表

### 12. 本体 Action 管理
- 业务 Action 全生命周期管理：业务需求 → LLM 生成 SOP → 专家审核 → LLM 生成 Skill → 下载部署到 Agent
- 基于本体语义上下文的 LLM 自动生成标准操作流程（SOP）和可执行 Skill
- 技能自动上传到 Hermes CLI 本体智能体，实现从业务需求到 AI 执行的闭环

### 13. 决策审计与 PROV-O 溯源 🆕
- **决策一等节点**：将每次智能体决策（问答/知识更新/SWRL 推断/SOP 执行/工具调用）作为一等公民记录，PostgreSQL 存元数据（快查/审计），TDB2 命名图写 PROV-O 溯源三元组（图原生溯源）
- **任务流程跟踪**：一次智能体运行 = 一个 taskId，运行内每次工具调用 = 一个步骤决策，按时间轴还原完整执行链路
- **PROV-O 溯源图**：G6 渲染决策实体、关联实体与关系链，推理路径可审计、可追溯
- **相似决策检索 + 冷存储归档**：相似历史决策比对，按保留天数自动归档到 MinIO 冷存储并挂到「非结构化数据管理」

### 14. 主动值守 Dots 服务 🆕
- **「小智」7×24 主动值守**：独立 `ontomind-dots` 服务（进程级隔离，与本体智能体互不影响），大屏实时展示系统健康/统计与 CPU/内存/磁盘/网络 IO 资源，扫描容器日志/实例化流水线/多模计算任务告警并经 LLM 归类，每 5 分钟主动推送健康建议（可开关）
- **容器/作业告警监控**：容器日志扫描 + 作业失败扫描 + 系统资源采集，告警确认与历史告警抽屉（按类型分色展示）
- **交互式本体建模**：与本体智能体隔离的建模对话（独立技能/长期记忆卷 + 记忆命名空间隔离），支持文件上传、模型选择、画像查看
- **值守会话归档**：主会话超量自动归档历史快照 + 向上滚动游标渐进加载，防长会话状态无界累积 OOM

---

## 系统架构

```
┌──────────────────────────────────────────────────────────────────────────────────────┐
│                                    Nginx (17386)                                     │
│                    前端 SPA + 反向代理路由 + A2A /.well-known 路由                      │
└────┬────────────┬────────────┬────────────┬────────────┬────────────┬────────────┬────┘
     │            │            │            │            │            │            │
     ▼            ▼            ▼            ▼            ▼            ▼            ▼
┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐
│ontomind- │ │ontomind- │ │ontomind- │ │ontomind- │ │ontomind- │ │ontomind- │ │ontomind- │
│web (SPA) │ │server    │ │mcp 🆕    │ │notebook🆕│ │ray 🆕    │ │agent     │ │dots 🆕   │
│          │ │(17387)   │ │(8101)    │ │(8888)    │ │(8102)    │ │(8001)    │ │(8003)    │
│React+AntD│ │Spring    │ │FastAPI   │ │JupyterLab│ │FastAPI   │ │FastAPI   │ │FastAPI   │
│StreamMgr │ │Boot3     │ │公共MCP   │ │+JupyterAI│ │Ray Job   │ │BuildAgent│ │主动值守   │
│          │ │Jena TDB2 │ │Polaris   │ │          │ │调度      │ │A2A Server│ │交互建模   │
│          │ │HermiT/   │ │AutoSync  │ │          │ │          │ │Hermes CLI│ │Hermes CLI│
│          │ │Pellet    │ │          │ │          │ │          │ │          │ │          │
│          │ │Jena ARQ  │ │          │ │          │ │          │ │          │ │          │
└──────────┘ └──────────┘ └──────────┘ └──────────┘ └──────────┘ └──────────┘ └──────────┘

共享基础设施：
┌────────┐  ┌──────────┐  ┌──────────┐  ┌─────────┐  ┌──────────────────┐
│ OxiRS  │  │PostgreSQL│  │Polaris🆕 │  │ MinIO 🆕│  │ MCP Clients      │
│(50051) │  │+Redis    │  │(8181)    │  │(9000)   │  │ (Hermes/JupyterAI│
│gRPC推理│  │(基础)     │  │统一元数据 │  │S3兼容   │  │  Cursor/Claude)  │
│Rust原生│  │          │  │管理       │  │存储     │  │                  │
│FC+BC   │  │          │  │          │  │         │  │                  │
└────────┘  └──────────┘  └──────────┘  └─────────┘  └──────────────────┘
```

### 服务说明

| 服务 | 端口 | 技术栈 | 职责 |
|------|------|--------|------|
| **Nginx** | 17386 | Nginx + 静态资源 | 前端 SPA 托管，反向代理到后端和 Agent |
| **ontomind-server** | 17387 | Spring Boot 3.5 + Java 17 | 核心业务逻辑：本体 CRUD、推理、实例化管道、MCP Server（含**🆕 外部 MCP 代理网关**）、数据源管理、数据导入、**🆕 SHACL 约束校验**（形状库 + 校验引擎 + 违规看板）、**🆕 决策审计**（PROV-O 溯源 + 归档调度）、**🆕 IAM 细粒度权限**（PDP + SparqlGuard + 表/列鉴权）、系统配置 |
| **ontomind-agent** | 8001 | FastAPI + Python 3.11 | Hermes CLI 本体智能体（对话/技能/文件）、KBQA 问答、**🆕 A2A Server**（Agent Card 发布、JSON-RPC 路由、SSE 流管理） |
| **ontomind-dots** 🆕 | 8003 | FastAPI + Hermes CLI | **主动值守 / 交互式本体建模**专用对话服务，与本体智能体进程级隔离（独立技能/长期记忆卷、记忆命名空间 `watch` 隔离），仅挂 Hermes 对话路由 |
| **ontomind-mcp** 🆕 | 8101 | FastAPI + Python 3.11 + FastMCP | 平台公共 MCP Server（6 个工具），Catalog REST API（Polaris 聚合），PolarisAutoSync 元数据自动扫描同步，Notebook 模型配置代理 |
| **ontomind-notebook** 🆕 | 8888 | JupyterLab + Jupyter AI v3 + JupyterHub | 交互式 AI Notebook，OntoMind Persona（6 个 MCP function call），NL→Python/SQL/SPARQL 代码生成，PyIceberg 连接 Polaris |
| **ontomind-ray** 🆕 | 8102 | FastAPI + Python 3.11 + Ray Data | Ray Job CRUD + Cron 定时调度 + 集群状态监控 + 任务日志追踪 |
| **OxiRS** | 50051 | Rust + tonic/gRPC | 原生规则推理引擎：6 RPC（ForwardChain / BackwardChain / IncrementalUpdate / RegisterRules / RemoveRules / HealthCheck），FC+BC+增量推理，RETE 网络 + 半朴素迭代 |
| **Apache Polaris** 🆕 | 8181 | Apache Polaris 1.5+ | 统一数据目录：三层命名空间 (Catalog→Schema→Asset)，Iceberg REST API；🆕 relational-jdbc 持久化（元数据落盘独立 polaris 库，重启不丢 catalog）+ RSA 签名密钥持久化（token 重启不失效） |
| **MinIO** 🆕 | 9000/9001 | MinIO | 全平台 S3 兼容对象存储，文件/Notebook/多模数据/备份/技能/chat 生成文件已全部迁移至 MinIO（替代本地盘） |
| **PostgreSQL 16** | 5432 | PostgreSQL + Flyway | 业务数据持久化，165 个迁移脚本（V1–V167）管理 schema 版本（含 IAM 策略/授权表） |
| **Redis 7** | 6379 | Redis（allkeys-lru） | 缓存、会话、Agent 分层记忆状态持久化，AOF/RDB 持久化策略后台可配并即时下发 |
| **Jena TDB2** | 嵌入式 | Apache Jena + Pellet | 三员组持久化存储，SPARQL 查询引擎；**🆕 多租户隔离**（每租户独立 Dataset + 单写队列）+ 定时离线压缩整理（compact）回收死三元组 + **🆕 quad 索引固定 Jena 默认 6 个**（tdbloader 装载要求，不开放配置） |
| **Jena ARQ** | 进程内 | Apache Jena ARQ | SPARQL 查询引擎，直接对 TDB2 Dataset 执行（已移除内嵌 Fuseki HTTP 端点） |

### 核心技术依赖

- **语义网**：OWL API 5.1、Apache Jena 5.6（含 Jena SHACL 约束校验）、HermiT 1.3.8、Openllet 2.6.5
- **规则推理**：OxiRS v0.3.0 (Rust, gRPC) — 6 RPC API：ForwardChain（全量/增量 FC）+ BackwardChain（BC）+ IncrementalUpdate（增量）+ RegisterRules/RemoveRules（规则生命周期）+ HealthCheck。Java 侧 SwrlRuleAnalyzer（结构分析）+ RuleDependencyGraph（依赖图）+ SwrlRuleClassifier（FC/BC 分类决策），SWRL→Jena 规则转换含变量识别、内置函数参数顺序兼容
- **Agent 框架**：LangGraph 0.2+、LangChain、OpenAI SDK（兼容 DeepSeek/Qwen/Zhipu）
- **语义存储**：Jena TDB2（SPARQL 查询、Schema 探测）
- **前端可视化**：AntV G6 5.0（知识图谱）、Ant Design 5.20（UI）、Ant Design Charts（图表）
- **基础设施**：Docker Compose、Flyway 165 迁移（V1–V167）、JWT 认证、粗粒度 RBAC + 细粒度 IAM（PDP / SparqlGuard / 表列鉴权）

---

## Hermes CLI 本体智能体

Hermes CLI 是 OntoMind 平台的**核心 AI 对话引擎**，平台将其作为子进程集成，为用户提供自然语言驱动的本体知识问答、工具调用和技能执行能力。Hermes CLI 与 OntoMind MCP Server 深度集成，可直接调用平台的 13 个 MCP 标准工具进行知识检索与推理。

当前集成 **Hermes 0.20.x**，MCP 客户端升级至 **mcp 2.0.0**（MCP 2026-07-28 无状态协议，HTTP 栈 httpx → httpx2），与平台 MCP Server 自动协商双协议（2026-07-28 现代 + 2024-11-05 旧版）。

### 架构概览

```
用户请求 (providerId::modelId + message + skills + ontology_ids)
    │
    ▼
┌──────────────────────────────────────────────────┐
│  ontomind-agent (/agent/hermes)                  │
│  ├─ 模型解析：providerId::modelId → API 配置      │
│  ├─ 动态配置生成：写入 ~/.hermes/config.yaml       │
│  ├─ MCP 注册：hermes mcp add ontomind-kb         │
│  └─ 子进程启动：hermes chat -q "..." --yolo       │
└──────────────┬───────────────────────────────────┘
               │
               ▼
┌──────────────────────────────────────────────────┐
│  Hermes CLI (子进程)                              │
│  ├─ LLM 对话 (ChatOpenAI 统一客户端)              │
│  ├─ MCP 工具调用 (ontomind-kb)                   │
│  ├─ 技能执行 (CLI + MCP + Disk 三源合并)          │
│  └─ 文件生成 (代码/报告/配置文件)                  │
└──────────────┬───────────────────────────────────┘
               │ stdout 流式解析
               ▼
┌──────────────────────────────────────────────────┐
│  SSE 事件流 → 前端                                │
│  ├─ thinking: LLM 思考过程 (折叠显示)              │
│  ├─ trace: 工具调用链追踪 (步骤树 + 耗时统计)       │
│  ├─ content: 最终回答内容                          │
│  └─ done: 完成事件 (含生成文件列表)                 │
└──────────────────────────────────────────────────┘
```

### REST API 端点（`/agent/hermes`）

| 方法 | 路径 | 说明 |
|------|------|------|
| `POST` | `/chat` | 非流式对话 |
| `POST` | `/chat/stream` | **SSE 流式对话**（含工具调用追踪、思考过程展示） |
| `GET` | `/status` | 检查 Hermes CLI 安装状态与模型可用性 |
| `GET` | `/skills` | 获取可用技能列表（三源合并） |
| `POST` | `/skills/upload` | 上传技能文件（SKILL.md 或 .zip） |
| `DELETE` | `/skills/{name}` | 删除指定技能 |
| `GET` | `/sessions/{id}` | 获取会话历史消息 |
| `DELETE` | `/sessions/{id}` | 删除会话（联动清理分层记忆 + 画像溯源） |
| `GET` | `/profile` | 🆕 查看当前用户画像（语义偏好 + 常用本体 + 最近活跃） |
| `DELETE` | `/profile` | 🆕 清空当前用户画像（隐私清除，含跨会话片段） |
| `PUT` / `DELETE` | `/profile/preferences/{subject}` | 🆕 编辑/删除画像中的某条偏好（手动纠正记忆） |
| `POST` | `/cancel/{task_id}` | 取消正在执行的流式任务 |
| `GET` | `/tasks` | 查看运行中的任务列表 |
| `GET` | `/files` | 查看生成的文件列表 |
| `GET` | `/files/download` | 下载生成的文件 |

### 技能系统

技能从三个来源合并，模型在对话中按需调用：

| 来源 | 存储位置 | 说明 |
|------|---------|------|
| **CLI 技能** | 共享技能目录 `~/.hermes/skills/`、`~/.local/share/hermes/skills/` | 通过 `hermes skills list` 获取的共享技能（Hermes 内置 + SOP 编译产物 + 内部直连上传） |
| **MCP 工具** | — | OntoMind MCP Server 提供的 13 个标准知识库工具（SPARQL 查询、本体 schema、概念搜索、KBQA 问答、实体画像、SHACL 校验等） |
| **磁盘技能（用户上传）** | `~/.hermes/user-skills/{username_key}/`（按用户隔离；内部直连无身份回退共享目录） | 网页上传的 SKILL.md / .zip 技能包 |

#### 技能生效场景（模型何时真正拿到技能内容）

技能在上下文中以两种方式呈现，触发条件与加载内容完全不同：

| 场景 | 触发方式 | 加载内容 | 备注 |
|------|---------|---------|------|
| **显式选择（必加载）** | ① 前端选择「使用」该技能（API `skills` 参数）；② 消息中 `使用【skill_name】技能：` 语法 | **完整 SKILL.md 正文**（去 frontmatter、截断 4000 字符）+ `references/*.md`，并带「必须按技能执行、不得跳过」的强制指令 | 只要命中 `skills` 参数或消息语法即生效，即使消息正文没再写技能名；与「默认技能勾选」无关、也不查禁用名单 |
| **隐式发现（可选）** | 模型从系统提示词的 `<available_skills>` 索引看到「技能名 + 描述」后自主选择 | 技能名 + 描述（索引项） | **只扫共享目录**；用户上传到 `user-skills/` 的技能**不在此索引**，只能靠显式选择命中 |

#### 默认技能配置（系统配置参数 → 默认技能）

- 勾选列表只覆盖**共享目录技能**（Hermes 内置 + SOP 编译 + 内部直连上传），经 `agent.hermes.disabled-skills`（Dots 对应 `agent.dots.disabled-skills`）写入 Hermes `skills.disabled`（DENY 名单），**只过滤 `<available_skills>` 索引的隐式可见性**。
- 默认 `all` = 共享技能全部禁用（opt-in，管理员显式勾选启用）；`none` = 全部启用。
- **不影响显式选择**：技能名即使在禁用名单里，显式选择仍会内联其完整正文。
- 用户上传到 `user-skills/` 的技能不在该名单、不受默认禁用影响，始终可被显式调用。

#### ontomind-kb 工具开关（系统配置参数 → 系统 KB）

- `mcp.kb.disabled-tools`：ontomind-kb 内置 MCP 知识库技能的工具级开关（13 个工具），全局统一（chat 与 Dots 共用一套）。勾选=打开、取消=关闭，**默认全部打开（全选）**；存「禁用名单」（未勾选的工具），哨兵 `none`=全部启用、`all`=全部禁用。关闭的工具在 `tools/list` 不暴露、调用被拒。
- KB 本身始终加载（已取消总开关）；是否加载 KB 由「是否选择本体」决定。

#### 反思执行迭代轮数（系统配置参数 → 反思执行）

- `agent.chat.max-iterations` / `agent.dots.max-iterations`（默认 30，范围 1~500）：Hermes「思考 → 调工具 → 观察」反思执行循环的最大迭代轮数，原硬编码 `MAX_AGENT_ITERATIONS=30` 下沉为后台可调，chat 与 Dots 双命名空间独立配置。

#### 结果缓存与只读工具缓存（系统配置参数 → 结果缓存与工具缓存）

| 配置 | 默认 | 说明 |
|------|------|------|
| `agent.chat/dots.result-cache-enabled` | `true` | **结果缓存**：同「技能 + 问题」在短 TTL 内复用上次回答，跳过 LLM 推理 + 工具执行 |
| `agent.chat/dots.result-cache-ttl-seconds` | `300` | 结果缓存命中窗口（秒，默认 5 分钟），窗口内同请求直接返回上次回答 |
| `agent.chat/dots.result-cache-blocked-skills` | 空 | 结果缓存屏蔽名单（逗号分隔技能名子串），命中则每次真跑不缓存 |
| `agent.chat/dots.tool-memoization-enabled` | `true` | **只读工具结果缓存**（`read_file`/`search_files`/Doris `execute_query` 等），写文件类工具会失效缓存 |
| `agent.chat/dots.tool-memoization-ttl-seconds` | `60` | 只读工具缓存命中窗口（秒） |

- **结果缓存**命中时前端回复标注「（缓存命中：本回答复用自上次同请求结果，TTL 内未重新执行）」，SSE `done` 事件透传 `cached=true`；缓存键仅用「用户名 + scope + 模型 + 技能 + 消息」，刻意排除 `task_id`/`session_id`，有 pending 澄清请求（clarify）时不走缓存。
- **只读工具 memoization** 缓存键仅用 `(工具名, 参数)`，排除 `task_id`/`session_id`/`user_task` 等请求级字段；写文件类工具（如 `write_file`）命中即清空整个缓存，保证读缓存不读到写入后的旧值。
- 两套开关均 chat 与 Dots 双命名空间独立（`agent.chat.*` / `agent.dots.*`），后台「系统管理 → 系统配置」可实时调整，无需重启。

#### 历史遗留共享技能迁移（`migrate_legacy_skills.py`）🆕

2026-10-09「技能按用户隔离」之前的 `/skills/upload` 上传技能统一存共享目录 `~/.hermes/skills/`、MinIO 对象键为 `agent-skills/{name}/`（无用户名段），会被「默认技能」清单扫到（用户自建技能本不该在此列）。新增一次性迁移脚本把这类历史遗留技能迁到用户隔离目录：

```bash
# 在 agent 容器内执行（~ 解析为 /home/ontomind）
python scripts/migrate_legacy_skills.py --list      # 列出待迁移的历史遗留共享技能（只读）
python scripts/migrate_legacy_skills.py --dry-run   # 预演迁移动作（默认迁到 admin 用户）
python scripts/migrate_legacy_skills.py --username <平台用户名>  # 实际迁移
```

迁移三步闭环（磁盘 `shutil.move` → MinIO 先传新键再删旧键 → 后端登记改标识），同名冲突跳过、中断半成品可续跑，`--skip-registration` 可只迁磁盘 + MinIO 不动后端登记。

### 技能自我演进 🆕

本体智能体在对话中会通过 Hermes `skill_manage` 工具自动沉淀与修正技能。注意这是**启发式**行为（模型判断 + 阈值触发），并非每次对话必出：

| 动作 | 触发场景 | 结果 |
|------|---------|------|
| **create（新增）** | 模型摸索出一个非平凡的可复用流程 | 新建技能目录 `~/.hermes/skills/{name}/SKILL.md` |
| **patch/edit（修改）** | 使用已有技能时发现它过时、不完整或有错 | 就地修正原技能的 SKILL.md 或支持文件 |
| **后台自改进 review** | 回答已返回后，累计工具迭代达到阈值（默认 10 次，`background_review` 默认开启）时 fork 后台 review | 由 review 决定是否新建或修正技能 |

**自演进技能持久化 + 登记**：每次会话结束后，对比会话前后技能目录快照（mtime），把新增/变更的技能目录同步到 MinIO `agent-skills/{name}/`，并登记回「非结构化数据管理」（`tm_file_upload` 记录 + 自动补建 `/agent-skills/{name}` 目录）。因此自演进产物与网页上传的技能一样，会出现在「非结构化数据管理 → agent-skills」目录树中：新增显示为新目录，修改则更新原目录内文件。

### 分层记忆与用户画像 🆕

本体智能体在每轮对话结束后异步维护四层记忆，全部持久化到 Redis（TTL 按天可配，`agent.chat.memory.*` 后台可调），Redis 不可用时静默降级纯内存、恢复后 30s 内自愈重连：

| 层级 | 内容 | 默认 TTL |
|------|------|---------|
| **会话原始历史** | 逐条消息全文，append-only，跨进程重启稳定 | 7 天 |
| **滚动摘要** | 超过最近 max_turns 轮的旧消息折叠成摘要（≤2000 字），超长会话不再只丢旧消息 | 7 天 |
| **萃取事实** | 每轮从对话萃取结构化事实（entity/fact/decision/todo），按 (type,subject) 去重合并 | 30 天 |
| **用户画像** | 稳定偏好（preference/user_fact/goal，频次/跨会话达标才注入）+ 常用本体计数 + 冲突备查 | 90 天 |
| **长期记忆（episodic）** | 跨会话原始片段 + embedding 向量，查询时余弦相似度召回 top-k 注入提示词（默认 5 条） | 90 天 |

- **注入时机**：回合开始时把「摘要 + 已知事实 + 用户画像 + 跨会话相关记忆」拼进系统提示词；回合结束后 fire-and-forget 异步折叠/萃取/聚合，任一步失败不影响主链路
- **embedding 模型**：复用模型供应商 OpenAI 兼容 `/embeddings`，`agent.chat.memory.embedding-model` 显式指定或自动识别（capabilities 含 embedding 或模型名含 embed）
- **隐私与纠偏**：前端「我的画像」弹窗可查看/编辑/删除单条偏好或一键清空；删除会话联动清理该会话贡献的画像条目与跨会话片段

### 会话治理与数据源收口 🆕

- **选择上下文随会话切换**：新建/切换会话时清空或恢复该会话选择的本体库、数据库、外部 MCP 服务；trace 的「会话准备」附选择摘要（选中了哪些库/服务），便于定位「切错库」导致查不到数据
- **直连 REST 只认会话 token**：agent 侧数据源/KB/MCP 取数接口优先使用 `X-Ontomind-Session-Token` 转发的真实用户身份，不再接受匿名或旧式请求体租户参数；KB/MCP/数据源按主体 IAM 判定，未授权 fail-closed
- **范围化 token + 服务端白名单**：会话 token 只携带不透明 `scopeRef`，白名单由服务端 `SessionScopeRegistry` 内存登记并可撤销/审计；`/api/v1/agent/session-token` 提供签发、撤销、服务主体 token（A2A 自主任务换取并缓存兜底身份）
- **服务主体 token 透传**：内部服务（A2A / notebook / 后台任务）以固定服务主体身份调用 agent，避免「匿名 → 全拒」或「绕过 IAM」两个极端
- **per-bridge 独立 HERMES_HOME**：进程池每个 bridge 使用 `bridges/<签名>/config.yaml` 与软链技能/记忆目录，消除全局 `config.yaml` 并发覆盖导致的模型/密钥串扰；bridge 终止不删目录，启动时回收
- **execute_code 沙箱 env 穿透**：代码执行子进程继承必要环境变量（含会话 token），沙箱内脚本可正常走 `/query-sql` 网关访问授权数据源

### 流式对话特性

- **思考过程可视化**：`<thinking>` 块内容折叠显示，用户可查看 LLM 推理过程
- **工具调用追踪**：每次 MCP 工具调用的输入/输出以 TracePanel 步骤树展示，含耗时统计。**🆕 trace 事件新增 input_data/output_data 字段，LLM 调用链路更完整**
- **实时内容输出**：最终回答以 SSE 流式推送，逐字渲染
- **文件生成**：Hermes 生成的代码、报告等文件可在线预览和下载
- **🆕 生成文件 MinIO 持久化**：Hermes 生成的文件真实写入磁盘后上传至 MinIO 对象存储（`agent-chat/{sessionId}` 前缀），并登记回平台「非结构化数据管理」，MinIO 不可用时自动降级本地存储
- **🆕 长回答 Word 文档生成**：回答超过阈值（5000 字符）时自动生成 Word 文档供下载（移除前端截断），并把本次会话生成的 Excel/CSV 内容以内嵌表格写入 Word 附录，正文中的「下载 Excel 文件」引用自动移除
- **🆕 流管理增强**：asyncio.Lock 防并发初始化（避免多请求同时初始化 Hermes CLI）、MCP 注册失败缓存（Polices 不可用时不影响后续请求）、status 端点非阻塞检查
- **🆕 断线续跑与取消**：流式首帧回传 session_id，F5 刷新/切回后前端自动回退会话历史恢复断线跑完的回复；取消任务 bridge 标记 active_task_id + 排队中 cancel_check 即中止，`/cancel` 可安全 kill 运行中的 bridge

### 基础设施韧性 🆕

- **DNS 动态解析**：Nginx 变量 `proxy_pass` + Docker DNS resolver，解决 agent 容器重启后 IP 变化导致的 502 错误
- **中文友好异常**：GlobalExceptionHandler 新增 415/405/400 中文友好异常提示
- **SPARQL 智能路由**：QueryController SPARQL 端点支持 `instanceId` / `ontologyId` / `graphUri` / `taskId` 多参数智能解析

### 模型选择

对话请求通过 `providerId::modelId` 格式指定模型（如 `"provider1::deepseek-chat"`），Agent 服务自动从平台模型管理 API 获取对应提供商的 API 密钥、Base URL、认证方式（`BEARER`/`RAW`）和模型名称，构造统一的 `ChatOpenAI` 客户端调用 LLM。

---

## 功能模块与使用流程

### 1. 快速入门四步走

```
┌──────────┐    ┌──────────┐    ┌──────────┐    ┌──────────┐    ┌──────────┐
│ ① 导入   │───▶│ ② 探索   │───▶│ ③ AI提取 │───▶│ ④ 审核   │───▶│ ⑤ 问答   │
│ 文档/数据 │    │ 预处理🆕 │    │ 本体模型 │    │ 验证优化 │    │ 与应用   │
└──────────┘    └──────────┘    └──────────┘    └──────────┘    └──────────┘
```

**Step 1 — 导入文档或连接数据源**
- 上传 Markdown 行业标准文档、PDF、Word、Excel、CSV 等
- 配置 JDBC 数据源连接（MySQL/PostgreSQL/Hive/ClickHouse/Doris/StarRocks/OceanBase/Oracle/GaussDB/达梦 DM）
- 🆕 支持 Excel/CSV/TXT 文件一键导入到 PostgreSQL 物理表（AI 类型推断 + 分批写入）

**Step 2 — 数据探索与预处理** 🆕
- 在 Jupyter AI Notebook 中交互式探索数据分布、清洗脏数据、特征工程
- 基于 Polaris Catalog 浏览全平台数据资产（数据源/文件/本体）
- AI 辅助编码：自然语言 → Python/SQL/SPARQL 代码生成，Schema-aware 上下文感知
- Ray 计算任务：定时 Notebook 执行、批量数据处理

**Step 3 — AI 提取本体模型**
- 选择 LLM 模型，将文档通过 SSE 流式转换为标准 OWL2 本体
- 自动生成分类（Classes）、对象属性（Object Properties）、数据属性（Data Properties）、SWRL 规则、TTL 内容
- 🆕 **SHACL 业务约束提取**：除结构约束外，自动提取文档中「数值区间 / 枚举 / 长度 / 必填 / 正则 / 数据类型」类硬约束，输出结构化 `shaclConstraints`，供端到端实例校验
- 支持 FIBO/IOF 等行业参考本体的自动对齐
- 🆕 **增量更新**：Markdown 迭代后先用本步骤生成新 TTL 版本，再在 `/ontology` 页面通过「本体模型 TTL 增量更新」与已有版本对比合入

**Step 4 — 审核与验证**
- 在可视化图形编辑器中查看、编辑类层次和关系（Protege 风格，拖拽连线和节点）
- 运行 HermiT/Pellet 推理器验证一致性，🆕 新增 **SHACL 模式校验层**（闭世界约束，补 Pellet 表达不了的增量）
- 自动修复检测到的问题（Auto-Fix）

**Step 5 — 问答与应用**
- 实例化本体：配置数据源映射 → AI 自动映射 → 生成实例 → 预览 TTL → 加载到 Jena TDB2
- SPARQL 查询控制台
- 自然语言知识问答（KBQA Agent）
- 🆕 **SHACL 约束校验**：实例化后执行模式级/实例级约束校验，违规看板逐条追踪

---

### 2. 本体模型管理 (`/ontology`)

完整工作流：

1. **创建本体**：命名、选择行业参考（FIBO/IOF/自定义/无）、版本号
2. **Markdown AI 提取**：上传行业规范 Markdown → 选择 LLM 模型 → SSE 流式提取 → 自动生成 OWL2 本体（类/属性/规则/TTL）
3. **TTL 导入**：直接导入标准 TTL/RDF 文件
4. **可视化编辑**：
   - G6 图形渲染类层次 + 关系网络
   - 拖拽节点调整布局（位置自动持久化）
   - 右键连线绘制新关系
   - 添加/编辑/删除类和属性
5. **推理验证**：
   - HermiT 推理：一致性检查 + 分类推导
   - Pellet 推理：一致性 + SWRL 规则 + 解释生成
   - 🆕 **SHACL 模式校验层**：闭世界约束校验（按 ontology 维度取形状库，无形状配置时跳过）
   - Auto-Fix 自动修复检测到的逻辑问题
6. **导入导出**：TTL/OWL 导出、Markdown 文档导出、版本快照
7. **SPARQL 控制台**：直接在页面上编写和执行 SPARQL 查询
8. **🆕 SHACL 约束派生**：Markdown 提取结果自动派生 SHACL 形状（结构性约束确定性派生 + LLM 业务约束合并）并绑定 ontologyId，闭合「Markdown → 本体 → 实例化 → 校验」链路
9. **🆕 本体模型 TTL 增量更新**：面向 Markdown 持续迭代场景，把「新提取的 TTL 版本」合入「已有基线 TTL」，产出合并后的新版本
   - **页面内置三步使用说明**：① 自动构建本体 Markdown（入口：非结构化数据管理 · 文件自动转本体对象Markdown / 交互式本体建模 · Ontomind Dots）→ ② 自动构建本体模型 TTL（入口：Markdown 自动提取本体模型）→ ③ 本体模型 TTL 增量更新
   - **只合并两个已生成的 TTL 版本**：选择「基准版本（旧 TTL）」与「增量版本（新 TTL，已通过提取生成）」即可合入，无需再次调用大模型
   - **合并前即可左右对比**：原始 TTL 逐行差异（红色=基线独有、绿色=增量版本独有）+ 结构化对比（类/对象属性/数据属性/规则/个体的 新增 / 更新 / 一致 / 保留旧版 / 删除）
   - **语义化差异判定**：XSD 类型写法（`xsd:integer` 与完整 IRI）、`owl:unionOf` 成员顺序、SWRL 变量名/原子顺序/空白等归一后比较，避免误报“更新”
   - **在线编辑**：对比页可直接编辑基线/增量/合并后的 TTL；保存后同步写入 TTL 文件、数据库（类、属性、SWRL 规则）与 TDB2，并自动刷新对比视图
   - **合法性与约束**：合并结果复用与 Markdown 提取相同的 `save-version` 管线（类/属性/SWRL 对齐、TTL 语法修复、Jena 解析自检）；非法 TTL 中止保存并转储定位
   - **TTL 版本归档**：本地 `storage/ttl` 仍是运行源，同时按 `本体模型/<模型名>/<版本>.ttl` 归档到 MinIO；各版本 TTL 会登记为文件记录，与直接导入时上传的源 TTL 一起归入「非结构化数据管理 → 本体模型/<模型名>/」目录；启动后自动回填历史版本（`ONTOLOGY_TTL_MINIO_ARCHIVE_ENABLED` / `ONTOLOGY_TTL_MINIO_ARCHIVE_BACKFILL` 可关闭）
   - 合并成功后自动打开「基线版本 vs 合并后新版本」对比，可在线修正后再次查看
10. **🆕 多版本对比**：在模型列表勾选两个及以上版本，点击顶部「对比」按钮，左右查看原始 TTL 逐行差异与结构化差异（类/对象属性/数据属性/规则/个体）；支持在线编辑左右任一侧版本，保存后同步 TTL/DB/TDB2 并自动刷新对比

> **新增**：现在可通过 [本体管理 (Ontology Manager)](#8-本体管理-ontology-manager) 获得增强的人工精调体验，包括 SWRL 规则可视化配置、对象类型/关系类型在线编辑与 TTL 双向同步等高级功能。

---

### 2+. 本体管理增强人工精调 (`/ontology-manager`)

参考 Palantir Ontology Manager 设计理念，为领域专家提供**本体对象类型、关系类型和 SWRL 逻辑规则**的可视化运维与精调工作台，实现本体模型的精细化人工管控。

#### 四位一体功能模块

```
┌──────────────┐    ┌──────────────┐    ┌──────────────┐    ┌──────────────┐
│  总览        │    │  对象类型     │    │  关系类型     │    │  逻辑规则     │
│  Discover    │    │  Object Types│    │  Link Types  │    │  Logic Rules │
└──────────────┘    └──────────────┘    └──────────────┘    └──────────────┘
```

##### 总览 (Discover)

- 统计仪表盘：对象类型数、关系类型数、逻辑规则数量
- 快捷导航卡片，一键跳转到目标管理模块
- 本体版本信息概览

##### 对象类型 (Object Types)

- **类列表浏览**：全量类表格，支持名称/标签搜索
- **关联属性查看**：选中类后展示其关联的对象属性（domain/range）和数据属性
- **关联规则展示**：展示引用该类的 SWRL 规则列表
- **在线编辑**：标签（`rdfs:label`）和描述（`rdfs:comment`）在线编辑，修改后自动同步到 TTL
- **类删除**：安全删除类及其关联属性，自动更新 TTL

##### 关系类型 (Link Types)

- **双视图切换**：表格视图 ↔ G6 交互式图谱视图
  - **表格视图**：对象属性列表，支持按名称/domain/range 搜索，在线编辑标签描述
  - **图谱视图**：使用 AntV G6 渲染本体类（节点）和对象属性关系（边）的交互式知识图谱
    - 拖拽节点自由调整布局
    - 右键连线快捷创建新关系
    - 添加/编辑/删除类和关系属性
    - 缩放、导出、刷新
- **编辑同步**：所有修改自动同步到 TTL，确保数据一致性

##### 逻辑规则 (Logic Rules)

SWRL 规则的全生命周期可视化配置管理：

| 能力 | 说明 |
|------|------|
| **AI 辅助生成** | 自然语言描述 → LLM 自动生成 SWRL 表达（支持选择任意已激活模型） |
| **可视化构建器** | VisualComposer 拖拽式 Atom 组合：类归属、对象属性、数据属性、内置函数（Builtin）、等价/不同个体 |
| **SWRL 语法校验** | 实时语法检查，基于完整词汇表（类/属性/Builtin）验证 IRI 合法性 |
| **死规则清理** | 🆕 落库前清理恒假自比较（`swrlb:notEqual`/`lessThan`/`greaterThan`）与恒真自比较（`swrlb:equal`/`lessThanOrEqual`/`greaterThanOrEqual`，同变量自比较）死规则；TTL 层兜底删除含恒假自比较的 `swrl:Imp`，覆盖 LLM 原始 TTL 直接落库路径 |
| **DL-safe 校验** | 🆕 Head 变量须在 Body 绑定（DL-safe），同变量自比较反模式告警 |
| **🆕 属性 domain 一致性校验** | 规则生成/导入时校验 body 与 head 属性原子主语类是否落在属性 domain（含子类/unionOf）内；head 跨类复用结论属性自动补齐各结论主语类的 domain 条目并持久化到 DB/TTL，提示词同步约束 |
| **规则测试** | 临时测试 SWRL 表达式（Ad-hoc），无需保存即可验证推理效果；🆕 中等/大实例库直接从 TDB2 裁剪构建规则子模型（schema + 规则相关主体，不复制整图），避免整图 OOM |
| **🆕 定位诊断** | 推理 0 命中时回传结构化诊断：对象属性断链、属性类漂移、类无实例等；预检改 ASK 走 TDB2 索引，跳过 head 属性与无实例类 |
| **🆕 单步调试** | 逐规则展示 body 每个原子的匹配数，0 命中标红；body 原子按 `rule.toString()` 字符串解析，避免 Jena `@` 简写导致 `isURI` 误判 |
| **🆕 大库自动分块** | 流式物化按 subject 分块，连通分量 union-find 放宽为「任意对象属性边」（含子属性/等价展开）；超预算分量按日期分区并保留重叠天数，块预算由三元组数 + 64MB 序列化字节双约束，仍然超限自动递归拆半 |
| **🆕 跨主体数据 join 分块** | 数据属性 join（如 `areaCode(?a,?x) ∧ areaCode(?b,?x)`）的两端主体归入同块，避免被拆散漏推；聚合目标类主体不参与跨天/逐块复制，防重复 |
| **🆕 自连接规则分流** | 自连接 + builtin 规则从 OxiRS 前向链剔除，直接交 Java SPARQL hash join 求值，避免笛卡尔积触发 max_bindings 守卫或慢 pattern；OxiRS 对自连接 + builtin 的笛卡尔积触发 max_bindings 守卫时，仍回退 Jena 单规则短超时推理，并统一按「同 S+P 保留最大值 / 字符串 head 按规则优先级」去重 |
| **🆕 命中口径统一** | 规则命中只计「新推断」（去重/规范化后的推断集），逐规则结果与最终推断集求交后再统计与写溯源，按 ruleId/head 谓词反查 DB 规则名，避免逐规则命中数大于实际写回总量或 label 漂移错归属 |
| **🆕 OxiRS 部分结果降级** | OxiRS 内部时间预算到期返回 `partial=true` + `timed_out_rule_ids`，已完成规则的推断/聚合/逐规则结果照常生效，仅对超时规则告警并点名降级 |
| **🆕 缓存复用** | TBox 派生信息与规则派生信息（只依赖规则文本 + schema、不依赖块数据）跨块/跨轮缓存复用；去重/写回热循环内的多值属性清单 60s 惰性刷新，避免逐三元组读 DB |
| **规则解释** | LLM 将 SWRL 规则翻译为自然语言，帮助领域专家理解规则含义 |
| **内置函数目录** | SwrlBuiltinCatalog — 7 大类（比较/算术/字符串/日期时间/类型检查/列表/布尔），标注 OxiRS 引擎支持级别（FULL 核心内置 / OXIRS_ONLY 扩展内置） |
| **依赖图** | 规则间依赖关系可视化，辅助理解规则链 |
| **TTL 双向同步** | DB ↔ TTL：从 TTL 提取规则入库（`sync-swrl-rules`），修改后同步回写 TTL（`sync-rules-to-ttl`） |
| **在线修改** | 规则名称、描述、SWRL 表达式、激活状态在线编辑，修改后自动同步 TTL |

##### SWRL 规则从自然语言到推理执行的全流程

```
用户输入自然语言描述（如"当一个客户同时拥有贷款账户和存款账户时，标记为综合业务客户"）
    │
    ▼
┌────────────────────────────────────────┐
│ Step 1: LLM 生成 SWRL                  │
│ /api/v1/rules/generate-swrl（去Agent）  │
│ ├ 输入: 自然语言描述 + 本体词汇表        │
│ │       (类/对象属性/数据属性)          │
│ └ 输出: SWRL 规则表达式                 │
└──────────────┬─────────────────────────┘
               │
               ▼
┌────────────────────────────────────────┐
│ Step 2: 可视化编辑 + 语法校验            │
│ ├ VisualComposer: Body(IF)/Head(THEN)  │
│ │ 拖拽式 Atom 编辑                     │
│ ├ SwrlSyntaxValidator: 语法 + IRI 校验 │
│ └ SwrlBuiltinCatalog: 内置函数参考     │
└──────────────┬─────────────────────────┘
               │
               ▼
┌────────────────────────────────────────┐
│ Step 3: 规则测试（可选）                 │
│ ├ 临时推理验证 SWRL 效果                │
│ └ 查看推断三元组 + 执行耗时             │
└──────────────┬─────────────────────────┘
               │
               ▼
┌────────────────────────────────────────┐
│ Step 4: 保存 + 同步 TTL                │
│ ├ DB 存储规则元数据                    │
│ ├ sync-rules-to-ttl: 回写 TTL 文件     │
│ └ OxiRS/Jena 推理引擎加载规则           │
└────────────────────────────────────────┘
```

##### 后端支撑

| 组件 | 技术 | 说明 |
|------|------|------|
| **RuleController** | Spring Boot REST | 规则 CRUD + 语法校验 + 依赖图 + 测试执行 + TTL 同步 + **🆕 AI 生成/解释 SWRL**（generate-swrl / explain-swrl 直连 LLM，去 Agent 服务化） |
| **SwrlBuiltinCatalog** | Java 静态目录 | 7 大类 50+ SWRL Builtin 函数签名与支持级别 |
| **SwrlSyntaxValidator** | Java 正则 + 词汇表校验 | SWRL 表达式语法解析 + IRI 合法性验证 |
| **OntologyController** | Spring Boot REST | 对象类型/关系类型 CRUD + 标签描述编辑 + TTL 重新生成 |
| **TtlSyntaxFixer** | Java 语法修复引擎 | 5 类 LLM 生成 TTL 的自动修复（RDF 集合逗号/主语逗号/角括号修正/空行压缩） |

---

### 3. 本体实例化管道 (`/instantiation/pipeline`)

5 步向导流程：

```
Step 1                Step 2              Step 3            Step 4            Step 5
┌──────────┐        ┌──────────┐        ┌──────────┐       ┌──────────┐       ┌──────────┐
│ 选择数据 │───────▶│ AI 映射  │───────▶│ 生成实例 │──────▶│ TTL 预览 │──────▶│ 加载入库 │
│ 源+本体  │        │ (SSE)    │        │ (RML)    │       │ 编辑     │       │ TDB2     │
└──────────┘        └──────────┘        └──────────┘       └──────────┘       └──────────┘
```

**三种实例化模式**：
- **DB + TTL 模式**：从数据源结合本体 TTL 定义，使用 RMLMapper 生成 RDF 实例
- **纯 DB 模式**：仅从数据源表结构自动推断映射并生成实例
- **纯 TTL 模式**：直接上传已有 TTL 实例数据加载到 Jena TDB2

**🆕 RML/TTL 引擎 Java 化**：实例化流水线的 RML 映射生成、TTL 解析与 IRI 修正、字面量转义、逆属性声明等核心逻辑从 Python `pipeline.py` 平移为 Java 工具类（`instantiation/util` 下的 RmlEngineUtils / RmlRuleGenerator / TtlIriCorrector / TtlPostProcessor，纯函数可单测），集成 `rmlmapper.jar`；流水线中间产物 TTL 由文件目录承载改为 DB 字段承载（V67 迁移新增 `original_ttl` / `uploaded_ttl`，对应原 original.ttl / uploaded.ttl / merged.ttl），实例化全链路不再依赖 Agent 服务

**🆕 多数据源支持**：任务新增 `datasource_ids` 字段（JSON 数组），实例化可同时聚合多个 JDBC 数据源的表；后端为每张表分配全局唯一 `tableKey`（表名唯一 → 表名；否则全限定名唯一 → schema.table；否则 数据源ID__全限定名）消歧，前端 Step1 支持跨数据源选表并展示数据源标签

**Step 1 — 数据源选择**：选择目标本体、数据源（JDBC/文件）、配置 Jena 模型名称

**Step 2 — AI 映射生成**：
- LLM 自动分析数据源表结构和本体模型
- SSE 流式生成表→类、字段→属性的映射关系
- 用户确认、编辑映射结果

**Step 3 — 实例生成**：
- 🆕 **双引擎切换**：默认 **SDM-RDFizer**（索引 + 并行 join，大表/多 join 更快），可切换 **RMLMapper**（Java 单线程），同一份 RML 映射规则（mapping_rules.ttl）双引擎通用
- 🆕 **join 字段配对检测**：RML 规则生成时对对象属性 join 做自引用不同列名告警、值域匹配率检测（<5% 判疑似配错 / <50% 提示偏低）、join 规模预警（两表行数乘积 ≥ 1 亿提示可能 OOM/极慢），结果经日志回传 Step3 界面，指引回 Step2 修正「目标匹配列」
- RMLMapper 引擎按映射规则生成 RDF 实例
- SSE 实时日志流展示生成进度
- 支持全量覆盖/增量追加
- 🆕 **RMLMapper 字面量转义**：导出 CSV 时把字面量中连续 `^^`（如描述字段里的代码片段或分隔线）拆成空格分隔的单个 `^`，绕过 RMLMapper 8.x 用 `str.contains("^^")` 误判类型化字面量导致的 `Invalid Literal` 报错（实例生成失败根因）

**Step 4 — TTL 预览**：在线预览生成的 Turtle 文件，支持直接编辑修正

**Step 5 — 加载入库**：将 TTL 加载到 Jena TDB2，挂载为命名图（Named Graph），可通过 Jena ARQ SPARQL 查询

**定时调度**：支持 Cron 表达式配置，实现数据的周期性自动同步

#### 默认租户/默认实例保护与实例校验 🆕

- **启动自愈种子**：`DefaultTenantInstanceBootstrap`（`@Order(0)` 先于孤儿任务清理执行）幂等补建 `default` 租户 + `default` 实例（命名图 `http://ontomind.com/instance/default`），从根上消除「default 实例被误删 → `resultInfo.instanceId='default'` 任务被判孤儿 → 实例化成功却显示『已回滚』」的误判链路；补建失败仅告警不阻断启动、下次启动重试。
- **default 防误删**：`default` 租户与 `default` 实例均不可删除；「默认实例」及默认命名图 URI 只允许建在 `default` 租户下（跨租户建同名实例会被拦截）。
- **实例校验**：实例化任务创建/更新时校验目标本体实例真实存在且归属所选租户（DB-only 模式缺实例会显式报错），前端不再硬编码兜底 `default`，而是真实加载 `default` 租户实例下拉并默认选中 `default`。
- **🆕 占用空间估算**：租户/实例列表按「三元组数 × 系数」估算占用空间（优先读 COMPLETED 任务缓存，无缓存则在线计数兜底），列表接口以 `withStorage` 参数按需加载，避免每次列表都做全图 COUNT；数据浏览器同步展示空间大小卡。
- **关联本体反查展示**：本体实例列表「关联本体」列由服务层反查 `tm_ontology` 填充**本体名称 + 版本名**（`ontologyName` / `ontologyVersionName`），不再退化为展示 `ontologyId`（UUID）。

---

### 4. 智能知识问答 (KBQA)

OntoMind 的知识问答体系分为两层：**本体知识服务**（Java 后端，负责结构化存储、推理与查询执行）和**本体智能体**（Python Agent，负责意图理解、查询规划、结果合成与知识更新）。两层通过 REST API 协作，形成完整的 KBQA 闭环。

---

#### 4.1 本体知识服务 — 底层引擎能力速览

本体知识服务是平台的**符号计算层**（Java 后端，Spring Boot + Jena），为上层 Agent 提供知识图谱的存储、推理与查询能力。

| 组件 | 技术 | 职责 |
|------|------|------|
| **三员组存储** | Jena TDB2（嵌入式） | RDF 三元组按命名图持久化，Union Default Graph 支持跨图联合查询 |
| **SPARQL 引擎** | Jena ARQ（进程内） | SELECT 查询执行，直接对 TDB2 Dataset 运行（已移除内嵌 Fuseki HTTP 端点） |
| **Pellet 推理** | Openllet (OWL 2 DL) | 前向物化所有隐含推论（类层次/属性特征/个体分类）到 TDB2，查询时零推理开销 |
| **HermiT 推理** | HermiT 1.3.8 (OWL 2 DL) | 一致性检查、不可满足类检测、隐含关系发现 |
| **🆕 SHACL 校验** | Jena SHACL | 模式级（TBox）+ 实例级（ABox）双插入点约束校验，违规看板逐条追踪，MCP `shacl_validate` 工具 |
| **OxiRS 规则推理** | OxiRS v0.3.0 (Rust, gRPC) | 6 RPC 全覆盖：FC 全量物化 + 增量推理（forwardChain, incrementalMode）、BC 查询时推导（backwardChain）、增量事实更新（IncrementalUpdate ADD/REMOVE）、规则生命周期（RegisterRules / RemoveRules）、健康检查（HealthCheck）。三阶段规则分类流水线：SwrlRuleAnalyzer（谓词/类型/扩展比）→ RuleDependencyGraph（69 边依赖图）→ SwrlRuleClassifier（FC/BC 决策）。Java 侧 Jena GenericRuleReasoner 作为 OxiRS 失败时的 fallback。推理管道含：raw 属性默认值注入、SWRL builtin 参数顺序兼容（SWRL 结果在前 / Jena 结果在后）、变量 URI 识别（/variable# 模式兜底）、同 S+P 多值去重（保留最大值） |
| **NeSyS 验证** | NeuroSymbolicVerifier | 校验 LLM 生成的 SPARQL（属性类型/domain-range/连通性/disjoint/functional）和待写入三元组事实 |
| **知识更新** | loadTtlSnippet + incrementalAdd | TTL 片段增量追加到 TDB2 → OxiRS 增量推理，避免全量重物化 |

##### SWRL 规则推理流水线

```
materializeJenaSwrlRules()
  │
  ├─ 1. 规则转换: TTL SWRL → Jena Rule + OxiRS gRPC Rule
  │     ├─ SWRL→Jena: convertSwrlToJenaRules() (reorderForJena=true)
  │     │   内置函数参数重排: SWRL(add(?r,a,b)) → Jena(sum(a,b,?r))
  │     │   变量识别: rdf:type swrl:Variable 或 /variable# 模式兜底
  │     └─ OxiRS gRPC: buildJenaRuleFromProfile() (reorderForJena=false)
  │         保持 SWRL 原生参数顺序(结果在前)
  │
  ├─ 2. FC/BC 分类: SwrlRuleClassifier 三阶段流水线
  │     ├─ SwrlRuleAnalyzer: 提取 body/head 谓词, 识别规则类型, 估算扩展比
  │     ├─ RuleDependencyGraph: 构建谓词级依赖图 (69 条边)
  │     └─ SwrlRuleClassifier: 按类型+扩展比+依赖数分类 (34 FC + 0 BC)
  │
  ├─ 3. 前置注入: 为非中间属性(raw props)注入默认值 0
  │     └─ 确保 CorporateCustomer 标志位等原始字段完整
  │
  ├─ 4. OxiRS ForwardChain (maxIterations=100, incrementalMode=false)
  │     └─ 34 条 FC 规则迭代到不动点, 产出 311 条推断
  │
  ├─ 5. 通用去重: 同 subject+predicate 多值保留最大值
  │     └─ 311 → 83 条最终推断
  │
  └─ 6. BC 规则管理: registerRules (前置 removeRules 清理旧版)
```

##### FC/BC 混合推理策略：前向物化 vs 查询时后向推导

OntoMind 实现了**前向推理（FC）+ 后向推理（BC）混合策略**：FC 规则启动时全部物化到 TDB2，查询时零推理开销；BC 规则**不物化**，而是在 SPARQL 查询时由引擎拦截并调用后向推导引擎按需计算。

**两种推理模式对比：**

```
前向推理 (Forward Chaining / FC):
  数据驱动 — 事实 → 触发规则 → 导出新事实 → 继续触发直到不动点
  例: parent(john, mary) + 规则 → ancestor(john, mary) → 写入 TDB2
  查询时: 直接从 TDB2 查，零推理延迟

后向推理 (Backward Chaining / BC):
  目标驱动 — 查询 → 匹配规则头 → 分解为子目标 → 递归证明
  例: 查 ancestor(john, ?x) → 找规则 → 证明 parent(john, ?x) → 返回结果
  查询时: 实时推导，不占用存储空间
```

**为什么不全部物化（纯 FC）？**

高膨胀规则会导致物化数据爆炸。例如一条多维度评分规则可能为每条基础事实生成数十条推断，物化后 TDB2 存储量和 FC 迭代时间都急剧增长。将这类规则标记为 BC，只在有人查询时才按需推导，可以大幅节省存储和推理时间。

**为什么不全部后向（纯 BC）？**

递归规则（如传递性 `ancestor`）、结构性规则（如 `subClassOf` 推理）如果用 BC，每次查询都需要递归证明，可能超时或产生性能问题。这类规则物化后查询就是直接查表，稳定高效。

**FC/BC 分类决策引擎 (SwrlRuleClassifier)：**

```
SwrlRuleClassifier 三阶段流水线
  │
  ├─ 阶段1: SwrlRuleAnalyzer — 结构化分析
  │     ├─ 提取 body 谓词（条件属性如 voltage_a, low_voltage_threshold）
  │     ├─ 提取 head 谓词（结论属性如 voltage_status）
  │     ├─ 识别规则类型: STRUCTURAL_CLOSURE / BUILTIN / CONDITIONAL_DERIVATION
  │     └─ 估算扩展比 (expansionRatio): head 实例数 / body 实例数
  │
  ├─ 阶段2: RuleDependencyGraph — 依赖图构建
  │     ├─ 谓词级依赖: rule A head 谓词   rule B body 谓词 → B 依赖 A
  │     └─ 计算每条规则的 dependencyCount（被多少其他规则依赖）
  │
  └─ 阶段3: 分类决策
        ├─ 结构化闭包规则（传递/对称/subClass）     → 始终 FC
        ├─ 高膨胀 builtin（expansionRatio > 5.0）   → BC（避免物化爆炸）
        ├─ 叶子规则 + 低膨胀 + 无被依赖              → BC（理想候选）
        └─ 非叶规则（dependencyCount ≥ 3）           → FC（避免级联 BC 超时）
```

**BC 规则在查询时如何工作：**

无需物化，BC 规则的数据在 SPARQL 查询时通过以下流程实时推导：

```
用户执行 SPARQL 查询（如查 totalScore）
       │
       ▼
SparqlQueryInterceptor.analyze(sparql)
       │
       ├── 三元组谓词属于 FC → 直接走 TDB2 查询（已物化）
       │
       └── 三元组谓词属于 BC → 标记为 bcPatterns
            │
            ▼
       executeSparqlWithBC()
            │
            ├── ① TDB2 查询（只查非 BC 部分，如基础数据属性）
            │
            └── ② BcQueryExecutor 调用 OxiRS gRPC backwardChain()
                 │
                 ├── 提取 TDB2 中的基础事实（如 score_a/b/c 的值）
                 ├── 构建后向推理目标（如 totalScore(?x, ?total)）
                 ├── OxiRS BackwardChainer 从目标出发反向递归证明
                 └── 返回变量绑定结果 [{x: "T-1001", total: "285"}]
                      │
                      ▼
              ③ mergeResults(TDB2结果, BC结果) → 去重合并返回用户
```

**一个完整的例子：**

假设本体中有两条 SWRL 规则：

```
规则1 (FC — 低膨胀，启动时物化):
  Transformer(?x) ^ voltage_a(?x, ?va) ^ low_voltage_threshold(?x, ?th)
  ^ swrlb:lessThan(?va, ?th) → voltage_status(?x, "低电压")
  → SwrlRuleClassifier 判定为 FC（低膨胀条件推导），物化到 TDB2

规则2 (BC — 高膨胀，查询时推导):
  score_a(?x, ?va) ^ score_b(?x, ?vb) ^ score_c(?x, ?vc)
  ^ swrlb:add(?total, ?va, ?vb, ?vc) → totalScore(?x, ?total)
  → SwrlRuleClassifier 判定为 BC（高膨胀 builtin 聚合），注册到 OxiRS BC 引擎
```

用户执行查询：
```sparql
SELECT ?x ?status ?score WHERE {
  ?x :voltage_status ?status .   ← FC 已物化，TDB2 直接返回
  ?x :totalScore ?score .        ← BC 谓词！拦截，走 backwardChain
}
```

查询执行过程：
1. `SparqlQueryInterceptor` 检测到 `:totalScore` 在 BC 谓词集合中
2. TDB2 执行直接部分得到 `[{x: "T-1001", status: "低电压"}, {x: "T-1002", status: "正常"}]`
3. `BcQueryExecutor` 从 TDB2 提取基础事实 `score_a/b/c` 值，调用 `backwardChain(goal=totalScore(?x, ?total), facts={score_a(T-1001,80), score_b(T-1001,90), score_c(T-1001,115)}, rule=规则2)`
4. OxiRS 从目标 `totalScore(?x, ?total)` 出发，合一规则2的 head，分解为 `score_a`/`score_b`/`score_c` 三个子目标，逐一匹配基础事实，计算 `swrlb:add(285, 80, 90, 115)`，返回 `{x: "T-1001", score: "285"}`
5. 合并结果：`[{x: "T-1001", status: "低电压", score: "285"}, {x: "T-1002", status: "正常", score: null}]`

**BC 后向推理的关键组件：**

| 组件 | 技术 | 职责 |
|------|------|------|
| **SwrlRuleClassifier** | Java（ReasoningService） | 三阶段流水线：结构分析 → 依赖图 → FC/BC 分类决策 |
| **SparqlQueryInterceptor** | Java | 拦截 SPARQL 查询，按谓词分离 FC/BC 三元组模式 |
| **BcQueryExecutor** | Java | 提取基础事实 → 调用 OxiRS BC gRPC → 接收变量绑定结果 |
| **BackwardChainer** | Rust（OxiRS, backward.rs） | SLD-Resolution 目标驱动证明引擎：统一（unify）→ 变量重命名 → 深度限制 → memoization 缓存 → 内置函数求值（equal/notEqual/bound/unbound/比较）|
| **BackwardChainer** | Rust（OxiRS, backward_chainer.rs） | 轻量级 Horn 子句证明引擎：DFS 目标分解 → 合一替换 → 证明树构造 → prove_all() 全解枚举 |
| **OxiRS gRPC backwardChain** | Rust（serve_grpc.rs） | 6 RPC 之一：接收 goals + 基础事实 + BC 规则 → 返回 BindingSet 结果 + proof trace |

**BC 证明树示例：**

后向推理不仅给出结果，还返回完整证明树用于解释性推理（Explainable Reasoning）：

```
目标: totalScore(T-1001, ?total)
└─ 匹配规则2 head: totalScore(?x, ?total)
   ├─ child[0]: score_a(T-1001, 80)     ← TDB2 基础事实
   ├─ child[1]: score_b(T-1001, 90)     ← TDB2 基础事实
   ├─ child[2]: score_c(T-1001, 115)    ← TDB2 基础事实
   └─ child[3]: swrlb:add(285, 80, 90, 115) ← builtin 求值
   ⇒ ?total = "285"
```

**与 KBQA 的协同：**

KBQA Agent 用户查询时，底层知识服务透明地同时利用 FC 物化数据和 BC 实时推导——用户无需关心哪些规则是 FC 还是 BC，引擎自动处理。详见 [4.2 KBQA 完整流程](#kbqa-完整流程5-意图--5-阶段) 中的 Stage 2 SPARQL 执行步骤。

---

#### 4.2 本体智能体 — 意图理解、查询规划与知识更新

本体智能体是平台的**智能编排层**，由 Python Agent（FastAPI + LLM）承载。它将用户的自然语言需求转化为对知识服务的调用序列，并对返回结果做综合理解。

##### KBQA 完整流程（5 意图 × 5 阶段）

```
用户自然语言问题
      │
      ▼
┌─────────────────────────────────────────────────────────┐
│ Stage 0: Schema 加载 (TTL 缓存 600s)                    │
│                                                          │
│  并行请求 Java 后端:                                      │
│  ├─ GET /ontologies/{id}/object-types + link-types       │
│  │   → TBox schema (classes, objectProperties,           │
│  │     datatypeProperties)                               │
│  └─ GET /ontologies/{id}/probe-schema                    │
│      → ABox 实际数据 (实际类、谓词、domain 映射、          │
│         数据属性采样值、有/无实例标记)                      │
└─────────────────────────────────────────────────────────┘
      │
      ▼
┌─────────────────────────────────────────────────────────┐
│ Stage 1: 意图解析 + 任务规划 (合并单次 LLM 调用)          │
│                                                          │
│  KBQA_INTENT_PLAN_PROMPT → 一步输出:                      │
│                                                          │
│  ┌─────────────────────┬──────────────────────────────┐ │
│  │ 意图                │ 后续路径                      │ │
│  ├─────────────────────┼──────────────────────────────┤ │
│  │ sparql_query        │ 渐进式 SPARQL 查询 + 图谱扩展 │ │
│  │ concept_explain     │ Schema 驱动的概念解释         │ │
│  │ structure_analysis  │ Schema 驱动的结构分析         │ │
│  │ knowledge_update    │ 事实提取 → 校验 → 写入 ★新增  │ │
│  │ general_chat        │ 一般对话 / 领域关键词二次修正  │ │
│  └─────────────────────┴──────────────────────────────┘ │
│                                                          │
│  二次校验: general_chat + 领域关键词匹配 → 自动修正为      │
│           sparql_query                                   │
│                                                          │
│  sparql_query 意图时同步生成渐进式查询计划:                 │
│    Step 1: 精确匹配 (类型 + 名称 + 属性 FILTER)           │
│    Step 2: 放宽条件 (去掉类型限制或最严格 FILTER)          │
│    Step 3: 兜底浏览 (只保留 rdf:type 列出所有实例)         │
└─────────────────────────────────────────────────────────┘
      │
      ├── intent = knowledge_update? ─────────────────────┐
      │                                                   │
      ├── intent = sparql_query? ──────────────┐          │
      │                                         │          │
      └── intent = concept_explain /            │          │
          structure_analysis / general_chat     │          │
                │                               │          │
                ▼                               ▼          ▼
┌──────────────────────┐  ┌───────────────────────────┐  ┌──────────────────────┐
│ Stage 2: 直接回答    │  │ Stage 2: SPARQL 查询执行    │  │ Stage 2: 知识更新 ★   │
│                      │  │                            │  │                      │
│ 基于裁剪后的 Schema  │  │ 2a. LLM 生成的 SPARQL      │  │ KBQA_KNOWLEDGE_      │
│ 文本，LLM 直接生成   │  │    ├ 本地修正 (IRI 补齐、   │  │ UPDATE_PROMPT        │
│ 概念解释或结构分析   │  │    │  禁选属性剔除、        │  │   ↓                  │
│                      │  │    │  SELECT DISTINCT)     │  │ LLM 从对话上下文 +    │
│                      │  │    ├ NeSyS 快速验证        │  │ Schema 中提取结构化   │
│                      │  │    │  (best effort)        │  │ 事实                  │
│                      │  │    └ 渐进式执行            │  │   ↓                  │
│                      │  │    │  (有结果即停止)       │  │ TBox 语义校验         │
│                      │  │                            │  │ (属性类型/domain/     │
│                      │  │ 2b. 图谱扩展               │  │  functional 冲突)     │
│                      │  │    ├ 全文搜索定位种子实体  │  │   ↓                  │
│                      │  │    └ BFS 遍历 (最多 5 跳)  │  │ TTL片段 → TDB2 写入  │
│                      │  │                            │  │   ↓                  │
│                      │  │ 2c. 兜底查询 (0 结果时)    │  │ OxiRS 增量推理       │
│                      │  │    ├ 全文字面量搜索        │  │   ↓                  │
│                      │  │    ├ 通配属性匹配          │  │ 结构化确认消息        │
│                      │  │    └ 类级枚举              │  └──────────────────────┘
│                      │  │                            │
│                      │  │ 底层的 Java 知识服务:       │
│                      │  │ → TDB2 查询 (含 FC 物化)   │
│                      │  │ → OxiRS BC 后向链 (透明)   │
│                      │  │ → 结果合并去重              │
│                      │  │                            │
│                      │  │ 2d. 低置信度兜底 (非       │
│                      │  │ sparql_query 但            │
│                      │  │ confidence < 0.7)          │
│                      │  │ → 类级别统计浏览            │
│                      └──────────────────────────────┘
│                                 │
│                                 ▼
│                      ┌──────────────────────────────┐
│                      │ Stage 3: 回答生成             │
│                      │                               │
│                      │ knowledge_update → 结构化确认  │
│                      │   "✅ 已更新 N 条三元组"       │
│                      │                               │
│                      │ sparql_query →                │
│                      │   KBQA_ANSWER_GENERATION_PROMPT│
│                      │   系统指令: 3 段式结构          │
│                      │   (直接回答→洞察→建议)         │
│                      │   流式输出 + 推理链剥离         │
│                      │                               │
│                      │ 其他意图 →                    │
│                      │   _agent_direct_answer()      │
│                      │   Schema 驱动的直接回答        │
│                      └──────────────────────────────┘
│                                 │
│                                 ▼
│                      ┌──────────────────────────────┐
│                      │ Stage 4: 完成                 │
│                      │                               │
│                      │ SSE done: {                   │
│                      │   intent,                     │
│                      │   sparqlQuery,                │
│                      │   confidence,                 │
│                      │   durationMs,                 │
│                      │   knowledgeUpdate  ★新增      │
│                      │ }                             │
│                      └──────────────────────────────┘
```

##### Schema 驱动的拓扑图展开（4 重展开策略）

> 核心突破：将"查哪些类"从 LLM 概率性决策转为**确定性图遍历算法**。

OntoMind 独创的 Schema 拓扑分析引擎通过以下 4 重策略自动展开查询范围，确保不遗漏任何关联类：

| 策略 | 触发条件 | 效果 |
|------|---------|------|
| **直接匹配** | 用户问题实体名匹配到类的标识属性值 | 精确定位目标实体的所有视图 |
| **标识属性重叠** | 两个类共享同一标识属性（如 `station_name`）但不存在继承/等价关系 | **互补查询** — 两个类都查，而非渐进放宽后 skip |
| **1-hop 对象属性链** | TDB2 中实际存在对象属性三元组连接 | 沿关系链查关联实体 |
| **BFS 遍历（最多 5 跳）** | 高级扩展 | 4 层防护（边过滤 → 出边计数 → visited 去重 → 硬顶 5 跳），0 结果安全兜底 |

**实现原理**：

```
Java 后端                                         Python Agent
─────────                                        ────────────
GET /{id}/object-property-graph                  SchemaGraphExplorer
├─ 并行探测: classes + predicates +              ├─ 构建邻接表 (class → target)
│  objectProperties + dataProperties + domain     ├─ 索引 identityOverlaps
├─ probeObjectPropertyConnections()               └─ expand_classes_for_entity()
│   → edges: [domainClass, rangeClass,            → ExpandedQueryTarget[]
│             propIri, tripleCount]
└─ probeIdentityOverlaps()                          → LLM 每个 target 独立生成
    → identityOverlaps: [{propIri, classes}]        SPARQL，全部标记 complementary
```

该机制从根本上解决了 SPARQL 查询中的类遗漏问题——此前 LLM 可能将不同粒度/维度的类（如 StationMonthly vs StationDaily）错误判定为"渐进放宽"关系，导致第二步查询因已有结果而被引擎跳过。

##### SSE 流式安全过滤

保护 Agent 输出质量的多层安全防线：

| 过滤器 | 适用场景 | 说明 |
|--------|---------|------|
| **GLM 结构化推理过滤** | Zhipu GLM 模型 | 剥离编号式章节标记（`## 一、`等）和内部推理格式 |
| **DeepSeek 推理过滤** | DeepSeek 模型 | 去除自我指涉句（如"根据查询结果"、"从数据来看"） |
| **V4 Flash 口语化过滤** | DeepSeek V4 Flash | 过滤口语化推理填充（如"嗯"、"首先我需要"） |
| **V4 Pro Prompt 泄露过滤** | DeepSeek V4 Pro | 过滤模型输出的系统 prompt 片段泄露 |
| **Banner 装饰行过滤** | Hermes CLI | 过滤启动 Banner、框线等非内容字符 |
| **ThinkFilter** | 本体提取 Agent | `<think>` 标签内推理过程实时过滤，只输出最终结果 |

##### 知识更新

KBQA 首次实现了从对话到知识图谱的**完整写入闭环**：

| 阶段 | 组件 | 说明 |
|------|------|------|
| **触发识别** | `KBQA_INTENT_PLAN_PROMPT` | LLM 从用户指令中识别 knowledge_update 意图（纠正/补充/新增语义） |
| **事实提取** | `KBQA_KNOWLEDGE_UPDATE_PROMPT` | LLM 结合对话上下文 + 本体 Schema，输出结构化三元组事实（subjectIri/predicateIri/objectValue/objectType） |
| **TBox 校验** | `NeuroSymbolicVerifier.validateTripleFacts()` | Java 后端校验属性类型、domain 匹配、functional property 冲突 |
| **写入 TDB2** | `ReasoningService.loadTtlSnippet()` | 增量追加 TTL 片段到 TDB2 命名图，触发 OxiRS 增量推理 |
| **确认反馈** | SSE stream | 结构化确认消息 + 更新前后对比，SSE done 事件含 knowledgeUpdate 字段 |

---

#### 4.3 Agent 问答 (`/ontology-agent`)

基于 Hermes CLI 的全功能 AI 对话助手（详见 [Hermes CLI 本体智能体](#hermes-cli-本体智能体)），提供：

- **流式对话**：SSE 流式推送，支持思考过程可视化（折叠展示）和逐字渲染。**🆕 StreamManager 模块级流管理，SPA 页面切换不中断、切回立即恢复**
- **工具调用追踪**：每次 MCP 工具调用的输入/输出以 TracePanel 步骤树展示，含耗时统计。**🆕 input_data/output_data 完整记录 LLM 调用参数与返回结果**
- **会话管理**：创建/切换/删除对话会话，历史消息持久化。**🆕 QueuePanel 队列面板（超 3 个排队任务可折叠）**
- **模型选择**：`providerId::modelId` 格式动态切换 LLM
- **技能系统**：CLI 内置技能 + MCP 工具 + 用户自定义技能，三源合一
- **文件生成与下载**：代码/报告/配置等生成文件可在线预览或下载。**🆕 生成文件持久化到 MinIO 并登记回非结构化数据管理**
- **🆕 对外服务 API Token**：账号级 API Token（SHA-256 哈希 + AES 加密存储），供外部系统安全调用本体智能体对外服务，Agent 侧 JWT + API Token 双重鉴权
- **🆕 取消控制**：AbortSignal 传递到 fetch 层，cancelCurrent() 真正停止网络请求，取消后自动启动下一个排队任务
- **🆕 我的画像**：用户画像弹窗查看/编辑/删除语义偏好与常用本体，一键清空（隐私清除），删除会话联动清理画像溯源
- **🆕 断线续跑**：F5 刷新/切回后自动回退 Hermes 会话历史恢复不完整回复，修复组件卸载后任务结果未落盘的问题
- **🆕 分层记忆**：滚动摘要 + 事实萃取 + 用户画像 + 跨会话长期记忆，详见 [分层记忆与用户画像](#分层记忆与用户画像-)

---

### 5. 数据源与文件管理

**结构化数据** (`/datasource`)：
- JDBC 数据源（MySQL/PostgreSQL/Hive/ClickHouse/Doris/StarRocks/OceanBase/Oracle/GaussDB/达梦 DM）
- **🆕 Oracle 数据源全链路支持**：ojdbc8 19.25 驱动（兼容 JDK 8~21，认证 Oracle 11.2/12c/18c/19c/21c），支持 SID 与服务名两种连接方式，元数据探测与表结构/主外键/列查询自动适配 Oracle 无 catalog 特性，开启 remarksReporting 读取表列注释，分页/采样用 ROWNUM 双层子查询兼容 11g
- **🆕 GaussDB / 达梦 DM 数据源支持**：GaussDB（openGauss 内核，PostgreSQL 兼容）复用 PG 驱动与通用元数据路径；达梦 DM（Oracle 兼容方言）复用 Oracle 的 ALL_* 视图探测、ROWNUM 分页、boolean→NUMBER(1) 绑定，默认端口 5236，驱动 `dm.jdbc.driver.DmDriver`
- **🆕 StarRocks / OceanBase 数据源支持**：StarRocks 走 MySQL 协议（默认端口 9030，information_schema 直查元数据、反引号、LIMIT/OFFSET）；OceanBase 使用 OceanBase Connector/J（`jdbc:oceanbase://`，默认端口 2881），支持 MySQL 模式与 Oracle 模式（Oracle 模式复用 ALL_* 数据字典、ROWNUM 分页与双引号标识符），覆盖 2026 年以来发布的 4.x/5.x 版本
- 连接测试、表发现、Schema 探测、数据分页预览（🆕 增至 1000 条）
- **🆕 SQL 操作窗口**：数据源页内置 SQL 执行窗口（原「结构化数据」页已合并），`/execute-sql` 支持单条 `SELECT / INSERT / UPDATE / DELETE / CREATE / DROP / ALTER / TRUNCATE / RENAME`；`SqlStatementGuard` 白名单校验并禁止多语句，按语句类型走 IAM READ/WRITE 鉴权，表/列级 DENY 同样生效；只读账号前端收窄为仅 SELECT，DDL 等破坏性操作二次确认；自定义 SQL 结果后端分页，避免大结果集全量缓冲
- **🆕 会话级数据源收口**：智能体/代码执行直连 REST 时只认范围化会话 token（`X-Ontomind-Session-Token`），服务端 `SessionScopeRegistry` 按 `scopeRef` 解析本次会话授权的数据源白名单（TTL `agent.chat.session-scope-ttl-seconds`，默认 12 小时，可撤销），未登记 / 过期 / 未勾选一律 fail-closed 拒绝
- **🆕 文件数据导入**：Excel/CSV/TXT → 物理表，支持 AI 类型推断 + 分批写入 + 新建表/追加双模式（详见 [5+. 文件数据导入](#5-文件数据导入excelcsv--db)）

**非结构化数据** (`/unstructured-data`)：
- 文件夹管理（支持层级、重命名、删除）
- 多格式上传与预览（PDF、Word/DOCX、Excel/XLSX、PPT/PPTX、CSV、TXT、Markdown、图片）
- 文件/文件夹实时搜索过滤
- 批量删除文件
- AI 文件转 Markdown（4 种模式）：
  - **标准模式**：常规文件 → Markdown
  - **本体抽取模式**：领域文档 → 本体结构 Markdown
  - **图本体模式**：含模板/示例的增强本体提取
  - **SQL 生成模式**：本体 Markdown → SQL DDL
- **🆕 转 Markdown LLM 下沉后端**：文件转 Markdown 的 LLM 调用由 Java 后端（FileUploadController）直连完成（SSE 流式），4 种模式的系统 Prompt 模板统一由 `resources/prompts/` 资源文件承载（file-to-ontology-md / file-to-onto-sql / file-to-onto-template / ontology-extraction），前端打开转换弹窗时按 mode 拉取默认提示词，用户仍可自定义覆盖

---

### 5+. 文件数据导入（Excel/CSV → DB）

平台支持将上传的 Excel、CSV、TXT 文件一键导入到 JDBC 数据源的物理数据库表中，实现文件数据到结构化存储的无缝流转。

**导入流程（3 步向导）：**

```
Step 1                  Step 2                  Step 3
┌──────────┐          ┌──────────┐            ┌──────────┐
│ 选择文件  │─────────▶│ 预览配置 │───────────▶│ 执行导入  │
│ +数据源   │          │ 类型映射 │            │ 进度追踪  │
└──────────┘          └──────────┘            └──────────┘
```

| 步骤 | 说明 |
|------|------|
| **Step 1 — 选择文件与数据源** | 从已上传的 Excel/CSV/TXT 文件中选择目标文件，选择目标 JDBC 数据源（支持 schema 选择），选择新建表或追加到已有表 |
| **Step 2 — 预览与配置** | AI 自动推断列类型（BIGINT / NUMERIC / DOUBLE PRECISION / DATE / TIMESTAMP / BOOLEAN / TEXT），支持手动覆盖类型、排除列、设置表名和批次大小（默认 1000 行/批） |
| **Step 3 — 执行导入** | 异步执行分批写入，实时进度追踪，支持取消操作，失败自动记录错误信息 |

**核心能力：**

| 能力 | 说明 |
|------|------|
| **智能类型推断** | 扫描前 200 列数据，自动推断列类型（整数→BIGINT、小数→NUMERIC、日期→DATE/TIMESTAMP、布尔→BOOLEAN，兜底 TEXT） |
| **空值检测** | 遍历数据样本检测 NULL 值，标记为 NULLABLE 列 |
| **多 Sheet 支持** | Excel 文件支持选择特定 Sheet 导入 |
| **双模式导入** | 新建表模式（自动建表 + 写入）和追加模式（写入到已有表，自动匹配列） |
| **分批写入** | 默认 1000 行/批，避免大文件 OOM |
| **取消支持** | 异步任务可随时取消，已写入数据不回滚（安全追加语义） |
| **REST API** | `GET /api/v1/data-import/preview/{fileId}` — 预览推断 schema；`POST /api/v1/data-import/start` — 启动导入；`GET /api/v1/data-import/job/{id}` — 查询进度 |

---

### 6. 多模数据处理（🆕 MDP）

多模数据处理模块在「业务数据集成」与「本体自动构建」之间插入**数据探索与预处理**环节，基于 Apache Polaris + Jupyter AI + Ray 三大引擎，构建从数据发现到 AI 编码到大规模计算的全流程数据处理能力。

#### 6.1 元数据管理（Polaris Catalog）

基于 Apache Polaris 的统一数据目录，自动发现和同步全平台资产：

```
Polaris Catalog (ontomind)
├── datasource_{id}/     -- 结构化数据源表（JDBC Schema 自动同步）
├── ontologies/          -- 本体模型（Model）
└── notebooks/           -- Notebook 资产
```

| 能力 | 说明 |
|------|------|
| **自动资产发现** | `PolarisAutoSyncService` 启动时全量扫描平台数据源，通过 ontomind-server REST API 获取表结构、本体列表，自动注册到 Polaris Catalog |
| **增量变更同步** | 每 30 分钟定时增量扫描，对比 Polaris 已有资产与平台当前资产，增量注册新表、清理已删除资产 |
| **实时通知触发** | ontomind-server 在创建/编辑/删除数据源/文件/本体时，异步通知 ontomind-mcp（`POST /catalog/refresh`），实现秒级 Catalog 更新 |
| **RBAC 权限隔离** | 基于 OntoMind JWT Role → Polaris 命名空间权限映射（ADMIN 全权限 / OPERATOR 数据源+文件+本体可写 / VIEWER 只读） |
| **资产标签与分类** | 支持表级标签（PII/finance 等）、业务分类（confidential/internal/public）、领域归属、负责人等元数据标注 |
| **列级元数据** | 同步 JDBC `REMARKS` 注释，支持 PII 等敏感标签标注，AI 编码时自动感知并加脱敏逻辑 |
| **Catalog REST API** | `GET /api/v1/mdp/catalog/namespaces` — 资产命名空间列表；`GET /api/v1/mdp/catalog/{ns}/tables/{name}` — 表 Schema + 采样数据；`GET /api/v1/mdp/catalog/search?q=` — 跨资产全文搜索 |
| **降级策略** | Polaris 不可用时自动回退到 ontomind-server 数据（从 JDBC 直接获取表结构），确保 Catalog 功能不中断 |

##### 🆕 多表关系发现 (Table Relationship Discovery)

新增 `catalog_get_table_relationships` MCP Tool 和 `TableRelationshipWorkbench` 前端页面，支持按业务领域获取多表关系语义上下文：

| 能力 | 说明 |
|------|------|
| **PK/FK 主外键关系** | 自动从 JDBC 元数据中提取主键（PK）和外键（FK）关系，构建表间依赖图 |
| **业务逻辑关联** | 基于字段命名约定和元数据注释，发现隐含的业务关联关系（如同一实体在不同表中的表示） |
| **语义上下文注入** | 将表关系 YAML 规范注入 LLM prompt，辅助 AI 生成准确的跨表 JOIN/merge 代码 |
| **Notebook Persona 集成** | OntoMind Persona 集成多表关系工具，在 Jupyter AI 中生成 SQL 时自动感知表间 JOIN 路径 |
| **本体提取增强** | 本体提取页面支持选择业务领域，将表关系 YAML 规范注入 LLM prompt，提升关系属性提取准确率 |
| **专用线程池** | AsyncConfig 新增 `discoveryExecutor` 专用线程池，表关系扫描不阻塞主业务流程 |
| **REST API** | SecurityConfig 开放 `/api/v1/tenants/**` 和 `/api/v1/table-relationships/**` 端点 |

#### 6.2 Jupyter AI 交互式 Notebook

JupyterLab 通过 iframe 嵌入前端，集成 Jupyter AI v3 + OntoMind Persona：

```
┌──────────────────────────────────────────────────────┐
│ OntoMind 前端                                         │
│  ┌──────────┬────────────────────┬────────────┐      │
│  │ Catalog  │  JupyterLab        │ AI Chat    │      │
│  │ 浏览器   │  (iframe 嵌入)     │ Panel      │      │
│  │          │  [Python Cell]     │ NL→代码    │      │
│  │          │  [SQL Cell]        │ 错误修复    │      │
│  │          │  [SPARQL Cell]     │ 代码解释    │      │
│  │          │  [Markdown Cell]   │            │      │
│  └──────────┴────────────────────┴────────────┘      │
└──────────────────────────────────────────────────────┘
```

**核心能力：**

| 能力 | 说明 |
|------|------|
| **AI 编码辅助** | NL → Python/SQL/SPARQL 代码生成，基于 MCP 实时获取全平台数据上下文（Schema/采样数据/本体/文件），生成的代码直接插入为 Notebook Cell |
| **Schema-aware 代码** | LLM 自动查询 Catalog（`catalog_get_table_schema`）获取精确列名和类型，生成的 SQL/Python 代码准确率远超无上下文方案 |
| **上下文感知** | AI 理解当前 Notebook 已有 Cell 内容和数据流，正确引用前序变量（如 `df = _cell_5`），避免重复加载数据 |
| **错误修复 + 解释** | Cell 执行报错后，点击「AI 分析」自动分析错误堆栈并生成修复代码；`/explain` 命令解释选定代码 |
| **OntoMind Persona** | Jupyter AI v3 自定义 Persona，通过 function calling 调用 ontomind-mcp 的 6 个 MCP 工具（catalog_list_namespaces / catalog_list_tables / catalog_get_table_schema / catalog_get_table_relationships / catalog_get_ontology_context / catalog_search），集成 PII 感知、代码工程理解、数据可视化建议、多表关系辅助 JOIN |
| **3 种魔法 Cell** | `%%sql` — 直接执行 SQL 查询；`%%sparql` — 知识图谱查询；标准 Python Cell |
| **模型选择** | 前端工具栏模型选择器 → ontomind-mcp 模型配置代理 → 复用平台已配置的 LLM（DeepSeek/Qwen/OpenAI/Zhipu/Custom），无需在 Notebook 中单独配置 API Key |
| **JupyterHub 认证** | 自定义 `ontomind_jwt_auth.py` JWT 认证器，与平台认证体系统一，用户隔离（`/notebooks/{username}/`） |

##### 🆕 Chat 工作区文件持久化

补齐「chat 中 Python 生成的文件不回写 MinIO」的 gap，让 AI Chat 面板里 `df.to_csv` / `plt.savefig` 等相对路径生成的文件可浏览、可持久化：

| 能力 | 说明 |
|------|------|
| **内核工作目录** | Persona 自动创建内核时把 cwd 设为「AI生成文件」子目录（复用已存在的 notebook 内核时，执行前临时 chdir、执行后还原），保证相对路径生成的文件落在共享卷上 |
| **增量同步** | ontomind-mcp 新增 `chat_syncer` 后台循环，周期把 `/notebooks/{username}/AI生成文件/` 增量同步到 MinIO `AI生成文件/{username}/` 前缀（本地 mtime 比对象新才上传），并登记回「非结构化数据管理」 |
| **删除联动** | 文件管理器删除 chat 文件时，server 回调 mcp `DELETE /api/v1/mdp/chat-files` 删除本地副本，闭环删除语义（否则 5s 后残留文件被重新同步回 MinIO） |
| **.chat 文件预览** | 解析 Jupyter AI 的 `.chat` 聊天记录改为 JSON 主路径（`{messages:[...]}`）+ Y-Doc 二进制兜底，兼容新版 jupyterlab-chat 落盘格式 |

##### 🆕 Notebook Git 同步

将 Notebook 目录与 Git 仓库绑定，实现版本化管理与团队协作：

| 能力 | 说明 |
|------|------|
| **Git 仓库绑定实体** | `GitRepoBinding` 实体 + CRUD（`GitRepoBindingController`），token 采用 AES 加密存储（Flyway V55 迁移） |
| **服务端扩展** | `ontomind-notebook/ontomind_git/`（jupyter-server 扩展）：`gitops.py` 实现 clone/pull/commit/push，`handlers.py` 暴露 REST handler |
| **JupyterLab 前端扩展** | `ontomind-git` 前端插件（按钮 + 弹窗），在 JupyterLab 工具栏一键绑定/同步/提交，GitLab 品牌图标作为 Launcher 卡片图标 |
| **🆕 操作结果独立展示** | 面板新增「操作结果」区，init/pull/push 结果与文件状态区分离展示，refresh 只刷新状态区不覆盖操作结果 |
| **🆕 子目录状态过滤** | `status` 支持按当前 Notebook 工程子目录过滤，路径自动转为相对该子目录，仅列出当前文件夹的变更 |
| **🆕 分支修复** | 分支名改用 `symbolic-ref --short` 读取，修复 unborn 分支（尚无提交）下 master 到 main 重命名从未生效的问题 |
| **🆕 嵌套仓库清理** | 绑定前自动清理旧「每 notebook 一个仓库」模型遗留的嵌套 `.git` 目录，避免 git add 静默跳过子文件夹导致 push 无提交 |
| **安全防护** | 检测目录已绑定其他仓库（origin 不一致报错）、`_call_server` 空 data 误判修复、扩展注册写入 `jupyter_server_config.py` |

#### 6.3 多模计算任务（Ray Job）

基于 Ray Data 的异构计算任务管理，支持 Notebook 参数化执行和定时调度：

| 能力 | 说明 |
|------|------|
| **Job CRUD** | 创建/编辑/删除 Ray 计算任务，绑定到指定 Notebook，支持自定义参数 JSON |
| **定时调度** | 支持 Cron 表达式配置周期性执行（如每日统计任务、每周报表生成），一键启停 |
| **手动触发** | 支持 Ad-hoc 即时执行，无需等待调度时间 |
| **实时进度** | 任务状态轮询（10s 间隔）：pending → running → completed/failed，进度百分比可视化 |
| **日志追踪** | 任务执行日志（stdout/stderr）在线查看，错误信息持久化 |
| **Ray 集群状态** | 单机 Ray 模式，Ray Dashboard 内嵌访问，集群节点/资源监控 |
| **REST API** | `GET/POST/PUT/DELETE /api/v1/mdp/jobs` — Job CRUD；`POST /api/v1/mdp/jobs/{id}/trigger` — 手动触发；`PUT /api/v1/mdp/jobs/{id}/schedule` — 配置调度 |

#### 6.4 ontomind-mcp — 平台公共 MCP Server

独立于 ontomind-server 内置 MCP（13 个工具）的**公共 MCP 基础设施**，自建、解耦，供任何 MCP Client 消费：

| 维度 | ontomind-server MCP (内置) | ontomind-mcp 🆕 (公共) |
|------|--------------------------|----------------------|
| **协议** | JSON-RPC + SSE（2024-11-05） | FastMCP（JSON-RPC） |
| **工具数** | 13 个 | 6 个 |
| **关注范围** | 本体知识检索与推理 | 全平台数据资产目录 |
| **消费者** | Hermes CLI、外部 Agent | Jupyter AI、Hermes CLI、外部 Agent/IDE |
| **依赖** | 与 Java 后端耦合 | 独立服务，Polaris/Server 降级运行 |

**6 个 MCP 工具：**

| 工具 | 说明 |
|------|------|
| `catalog_list_namespaces` | 列出所有资产命名空间（数据源/文件/本体分类） |
| `catalog_list_tables` | 列出指定命名空间下的所有表/资产 |
| `catalog_get_table_schema` | 获取表的完整 Schema（列名+类型+注释+标签）+ 采样数据 |
| `catalog_get_ontology_context` | 获取本体语义上下文（类/属性/规则摘要），用于 AI 生成 SPARQL 时的 Schema 约束 |
| `catalog_get_table_relationships` | 按业务领域获取多表关系语义上下文（PK/FK 主外键关系、业务逻辑关联），辅助 AI 生成跨表 JOIN/merge 代码 |
| `catalog_search` | 跨所有资产类型全文搜索 |

---

### 7. 本体 Action 管理

基于业务 Action 需求的 AI 驱动标准操作流程（SOP）生成与 Skill 部署：

| 阶段 | 说明 |
|------|------|
| **① 业务需求** | 用户用自然语言描述业务目标（如"当客户交易额超过 50 万时自动风险评估"） |
| **② LLM 生成 SOP** | LLM 结合本体语义上下文（类/属性/SWRL 规则）自动生成标准操作流程（SOP），定义执行步骤和输入输出 |
| **③ 专家审核** | 领域专家在线审核 SOP，支持编辑和状态流转（DRAFT → REVIEW → APPROVED → PUBLISHED） |
| **④ LLM 生成 Skill** | 基于审核通过的 SOP，LLM 自动生成可执行的 Hermes Skill（SKILL.md 格式），含工具调用、推理逻辑和输出模板。**🆕 SKILL 生成全链路传递 ontologyId/ontologyName，Skill 文件自动绑定源本体库信息** |
| **⑤ 下载部署到 Agent** | Skill 可直接下载或自动上传到 Hermes CLI 本体智能体，在对话中通过 `使用【skill_name】技能：` 语法调用。**🆕 上传时保留本体库绑定元数据，前端 SOP 卡片展示关联本体库 Tag** |

**🆕 SKILL 本体库绑定增强：**
- **全链路传递**：AgentLLMService → SopController → 前端，SKILL 生成时自动注入 ontologyId 和 ontologyName 元数据
- **SkillMarkdownNormalizer 增强**：列表项空格修复、license 值修复、换行符统一、推理前缀裁剪增强（YAML 验证 + 循环搜索 + CoT 关键词扩展）
- **前端可视化**：SOP 卡片显示关联本体库标签（Tag），支持按本体库维度筛选和识别

**后端支撑：**
- SOP CRUD + 状态机（DRAFT/REVIEW/APPROVED/PUBLISHED）
- LLM SOP 生成（`/agent/generate-sop`）— 自然语言 → 结构化 SOP 步骤
- LLM Skill 生成（`/agent/generate-skill-from-sop`）— SOP → SKILL.md
- 与 Hermes CLI 技能系统集成（自动上传到 `~/.hermes/skills/`）
- **🆕 技能 MinIO 持久化 + 双向同步**：技能文件持久化到 MinIO 并与「非结构化数据管理」双向同步，启动自动恢复兜底（`AgentSkillsFolderInitializer` 建目录、`minio_client.py` 上传、幂等登记回 FileUpload）

---

### 7+. SHACL 约束校验 (`/instantiation/shacl`) 🆕

基于 W3C SHACL（Shapes Constraint Language）的形状约束校验模块，闭环「Markdown → 本体 → 实例化 → 校验」端到端链路，用闭世界约束补 Pellet/OWL 开放世界推理表达不了的业务硬约束。

#### 双插入点校验

| 插入点 | 维度 | 说明 |
|------|------|------|
| **A 模式级（TBox）** | 本体模型 | 按 ontology 维度取形状库，校验本体模式本身的约束，接入一致性检查第六层 |
| **B1 小文件预校验** | 落库前 | TTL 内容落库前预校验（`validate/ttl`） |
| **B2 实例级（ABox）** | 实例命名图 | 按 graphUri 命名图维度校验实例数据（零额外堆内存），违规结果落库供看板逐条查看 |

#### 形状派生与存储

- **LLM 业务约束提取**：Markdown 提取阶段自动输出 `shaclConstraints`（数值区间 minInclusive/maxInclusive、枚举 in、长度 minLength/maxLength、必填 minCount、正则 pattern、数据类型 datatype 等），后端合并进派生形状
- **结构性约束确定性派生**：datatype/class/minCount 等结构性约束由 `ShaclShapeGenerator` 确定性生成，无需 LLM
- **形状库存储**：`tm_shacl_shape`（形状，版本化，graphUri 维度一套合同 / ontology 维度挂 ontologyId）+ `tm_shacl_violation`（违规结果，仅报告/标记不自动改数据）

#### 校验引擎与消费

- **Jena SHACL**：与现有 Jena 同源同版本，JVM 内运行，无额外服务依赖
- **🆕 超大实例库跳过守卫**：实例库三元组数超过 `shacl.instance.max-validate-triples`（默认 100 万，系统配置可调）时跳过在线校验（Jena SHACL 会把整图物化进堆，数 GB 库直接 OOM），结果透出 `skipped/skippedReason` 前端以告警展示，数据仍可浏览与 SPARQL 查询；加载管线 Step5 新增 SHACL 校验开关 + 同步/异步模式
- **违规看板**：前端「SHACL 约束校验」页面，按 graphUri / ontology / severity 过滤逐条查看
- **MCP 工具**：`shacl_validate` — 对本体实例数据执行 SHACL 校验，返回不符合约束的条目（错误/警告）
- **REST API**：`/api/v1/shacl/**` — 形状 CRUD（写接口 `@PreAuthorize` 保护）、模式级/实例级/TTL 校验、违规看板查询

---

### 8. 决策审计 (`/decision-audit`) 🆕

将**决策作为一等节点**进行全生命周期审计与溯源，实现「谁、何时、基于什么依据、做了什么决策、产生了什么结果」的完整可追溯链路，为金融/合规等强监管场景提供决策级证据链。

#### 8.1 混合存储架构

| 存储 | 内容 | 用途 |
|------|------|------|
| **PostgreSQL** | 决策元数据（type/scenario/reasoning/outcome/confidence/actor/耗时） | 快查、列表过滤、审计检索 |
| **TDB2 命名图** | PROV-O 溯源三元组（`{instanceGraphUri}:prov:decision:{id}`） | 图原生溯源、G6 可视化、关系链追溯 |

决策作用域 = **实例化后的本体实例库**（instanceId），不涉及开发态本体模型。PROV-O 写入为 best-effort，失败仅告警，绝不阻塞决策上报主链路。

#### 8.2 决策类型

| 类型 | 说明 |
|------|------|
| `QUERY` | 问答决策（KBQA / SPARQL 查询） |
| `UPDATE` | 知识更新决策（chat 写图 / 事实追加） |
| `INFER` | SWRL 规则推断决策 |
| `ACTION` | SOP/动作执行决策 |
| `TOOL` | MCP 工具调用决策（步骤级） |

#### 8.3 任务流程跟踪

一次智能体运行 = 一个 `taskId`；运行内的每次工具调用 = 一个步骤决策（`tool_name` 非空，根决策为空）。按 `created_at` 排序还原完整执行顺序，形成从「用户指令」到「每步工具调用」的完整链路。

#### 8.4 归档与冷存储

- **自动归档**：`DecisionArchiveScheduler` 定时扫描，按 `decision.audit.retention-days`（默认 30 天）把过期决策转存 MinIO 冷存储（`decision-archive/` 前缀），受 `decision.audit.archive-enabled`（默认 true）开关控制
- **手工触发归档**：`POST /api/v1/decisions/archive/run`（仅管理员），先登记历史归档对象再跑 `archiveExpired`
- **归档对象登记**：归档文件登记为 `FileUpload`（`tenantId=/决策归档`、`storageType=MINIO`），复用「非结构化数据管理」的浏览/下载/预览链路，幂等登记（`existsByStoragePath` 去重）
- **删除保护**：`FileUploadServiceImpl.deleteFileUpload()` 对 `decision-archive/` 前缀抛异常，防止从文件管理器误删审计凭据

#### 8.5 前端功能

- **决策列表**：按类型/实例库/关键词/时间范围过滤，分页排序
- **决策详情抽屉**：概览（元数据 + scenario/reasoning/outcome JSON）/ PROV-O 溯源图（G6）/ 相似历史决策 三个 Tab
- **任务流程视图**：一次运行的任务流程列表 + 根决策/步骤决策序列
- **决策审计设置**：管理员可配置保留天数、自动归档开关，footer 提供「立即归档」按钮
- **批量删除**：仅管理员（单次最多 500 条）

#### 8.6 REST API 端点

| 方法 | 路径 | 说明 |
|------|------|------|
| `POST` | `/api/v1/decisions` | 上报决策（Agent 埋点，fire-and-forget） |
| `GET` | `/api/v1/decisions` | 分页列表（类型/实例库/actor/关键词/时间过滤） |
| `GET` | `/api/v1/decisions/tasks` | 任务流程列表 |
| `GET` | `/api/v1/decisions/tasks/{taskId}` | 任务流程详情（根决策 + 步骤决策序列） |
| `GET` | `/api/v1/decisions/{id}` | 决策详情 |
| `GET` | `/api/v1/decisions/{id}/provenance` | PROV-O 溯源子图（G6 渲染） |
| `GET` | `/api/v1/decisions/{id}/similar` | 相似历史决策 |
| `POST` | `/api/v1/decisions/batch-delete` | 批量删除（仅管理员） |
| `GET` | `/api/v1/decisions/archive` | 归档决策对象列表 |
| `POST` | `/api/v1/decisions/archive/run` | 手工触发归档（仅管理员） |
| `GET` | `/api/v1/decisions/archive/download` | 下载归档决策 JSON |

---

### 9. 系统管理

**模型管理** (`/model-management`) — 支持用户配置任意第三方 LLM：

平台内置 5 种提供商类型，其中 **"自定义 (CUSTOM)"** 类型允许接入任何兼容 OpenAI API 的大模型服务。

| 提供商类型 | 说明 | 默认 API 地址 |
|-----------|------|---------------|
| **DeepSeek** | DeepSeek 官方模型 | `https://api.deepseek.com` |
| **Qwen (通义千问)** | 阿里云通义千问系列 | 用户自定义 |
| **OpenAI** | OpenAI 官方模型 | `https://api.openai.com` |
| **Zhipu (智谱 GLM)** | 智谱 AI GLM 系列 | `https://open.bigmodel.cn/api/paas/v4` |
| **Custom (自定义)** | **任意 OpenAI 兼容 API** | 用户自定义 |

**自定义第三方模型的配置方式**：

1. 进入模型管理页面，点击"添加提供商"
2. 填写配置：
   - **名称**：任意可读名称（如 `Ollama 本地模型`、`vLLM 服务`、`Together AI`）
   - **类型**：选择"自定义 (Custom)"
   - **API 地址**：OpenAI 兼容的 Base URL（如 `http://localhost:11434/v1`、`https://api.together.xyz/v1`）
   - **API 密钥**：对应服务的认证密钥
   - **认证方式**：`BEARER`（默认，`Authorization: Bearer {key}`）或 `RAW`（`Authorization: {key}`，私有化部署模型常用）
3. 添加模型：
   - **模型 ID**：API 期望的模型名称（如 `llama3:8b`、`mistral-large`、`mixtral-8x7b`）
   - **最大 Token**：按模型上下文窗口设置
   - **温度 (0~2)**：控制输出随机性
   - **能力标签**：标注模型擅长的任务（本体提取 `ontology_extraction` / 问答推理 `qa_reasoning` / 代码生成 `code_generation` / `embedding` 向量化）

> **兼容范围**：任何提供 OpenAI 兼容 API 的大模型服务均可接入，包括但不限于 Ollama、vLLM、LM Studio、Together AI、Groq、Fireworks AI、本地私有化部署等。

**模型解析流程**：

```
前端 → providerId::modelId → Agent 服务查询后端 API
  → 获取 provider.apiUrl + apiKey + model.maxTokens
  → 构造 ChatOpenAI 实例 → 调用 LLM
```

所有 LLM 调用均使用 `langchain_openai.ChatOpenAI` 统一客户端，不区分提供商类型，因此任何 OpenAI 兼容接口都能即插即用。

> **🆕 LLM 接口 URL 归一化**：统一去掉 `/responses`、`/chat/completions` 接口后缀，归一到 OpenAI 兼容 base URL。用户粘贴 Responses 端点（`…/v1/responses`）也能正常走 Chat Completions 协议，覆盖 agent（compat/hermes/inference/query）、mcp、notebook 及 server 各调用点。

**模型管理页面的其他功能**：
- 提供商/模型批量删除（含确认弹窗 + 事务保护）
- 提供商启用/禁用开关（禁用后所有关联模型不可用）
- API 连接测试（两级策略：GET /models → HTTP HEAD 探活，无 API 调用费用）
- 在线对话测试（可实时调节温度和 Token 上限，直接测试模型效果）
- API Key 安全：列表接口仅返回 `hasApiKey` 标记，详情接口排除密钥原文
- 通过环境变量 `DEFAULT_LLM_API_KEY` 可启动时自动初始化默认提供商

**对外服务 API Token** (`/ontology-agent` 面板)：
- 本体智能体对外服务的账号级 API Token，供外部系统安全调用平台对外服务接口
- 每个账号自管理：创建/启停/删除/复制，仅作用于当前登录账号
- 安全存储：数据库只存 SHA-256 哈希（校验）+ AES-128-CBC 加密副本（复制展示），不存明文
- Agent 侧鉴权：对外请求经 JWT（HS512，与后端同密钥）或 API Token（后端 SHA-256 哈希匹配）双重校验

**细粒度权限管理（IAM）** (`/system/iam`) 🆕：
- **管理对象（4 个页签）**：
  - **组织**：主体侧顶级（企业/集团），可多级；同时作为资源侧归属（组织 → 租户 → 实例库）
  - **组**：部门/团队，挂到组织下并关联角色；组成员继承组角色（「建组 + 配置角色」是核心必选链路）
  - **角色授权**：角色绑定三类数据策略（本体 / 数据库 / 外部 MCP），权限动作 `READ / WRITE / DELETE / ADMIN / EXECUTE`
  - **数据策略**：按 `本体数据策略` / `数据库数据策略` / `外部 MCP 服务` 三类切换，作用域可选「*=全部」或指定实例库/数据源/MCP 服务
- **策略语义（DENY / ALLOW 双模式）**：DENY 为拒绝名单（显式拒绝单调、永远压过 ALLOW）；ALLOW 为白名单（收窄可见/可写范围，`rdf/rdfs/owl` 结构化谓词始终可见）；资源按「组织 → 租户 → 实例库」层级继承，授权到上层向下生效
- **执行点**：
  - **SPARQL 守卫（SparqlGuard）**：读路径对业务谓词注入 `FILTER NOT EXISTS / FILTER IN`、对实例主体注入类级 EXISTS/NOT EXISTS、侧栏类列表按策略过滤；写路径静态解析 INSERT/DELETE 触及谓词，命中 DENY 即整体拒绝，变量谓词 fail-closed
  - **数据源表/列级（DatasourceGuard）**：表/数据端点校验 `checkTableRead` 并 `redactColumns` 就地剔除被禁列，列表端点过滤表名；SQL 含 UNION/CTE/子查询等无法可靠判定结构时 fail-closed 拒绝，存在列级限制时禁止 `SELECT *`（须显式列出允许列）
  - **外部 MCP 工具级**：代理网关按主体做服务级 + 工具级 DENY/ALLOW 判定后再转发
  - **平台超管旁路**：`tm_user.role=ADMIN` 在 PDP、工具守卫、可读图解析全线旁路，避免被细粒度策略锁死
- **存量自愈**：升级后存量用户自动归入「默认组」并具备组织级访问权限（V165 兜底）；新建租户回填默认组织；实例库 `graphUri` 变化时实例级授权自动重绑；`default` 租户缺失时启动器 + V166 自动补建
- **审计**：拒绝访问与授权变更写入 `iam_audit`（匿名拒绝不记防刷，审计失败不影响主流程）
- **REST API**：`/api/v1/iam/organizations|groups|identities|roles|policies/*`（管理面）；`/api/v1/agent/session-token`（会话级数据源作用域 token 签发 / 撤销 / 服务主体 token）

**用户管理** (`/system/users`)：
- 3 种角色：ADMIN、OPERATOR、VIEWER
- CRUD + 批量删除 + 密码重置 + 状态管理
- 大小写不敏感用户名/邮箱唯一性校验（防 "Admin"/"ADMIN" 变体绕过）
- 大小写不敏感用户搜索

**备份恢复** (`/system/backup`)：
- 手动/定时备份：数据库（PostgreSQL）+ Redis + 文件存储 + Jena TDB2
- 🆕 **大库备份一致性加固**：打包前先离线 compact 回收死三元组并合并 journal（减小体积 + 保证快照一致），目录拷贝夹在「静默 → compact → 拷贝 → 放行」同一窗口内，消除 resume 后用户写入重开 Dataset 导致 .jrnl/data 不一致；空间预检计入 TDB2 目录体积并在打包中持续查剩余空间防写满磁盘；每 256MB 报一次进度；备份进度 SSE 超时提到 6 小时
- 🆕 **备份直写 MinIO**：备份产物作为组件级对象（database.sql / redis.rdb / storage/ / tdb2/ + manifest.json 清单）直写 MinIO `backup/{backupId}/` 前缀，不落本地 zip；`backup.storage.type`（minio/local）可切换
- 🆕 **存量本地 zip 自动迁移**：启动时把历史 LOCAL 备份 zip 幂等迁移到 MinIO `backup/legacy/`（上传后大小校验、本地保留兜底、单条失败下次启动自动续迁），并登记到「非结构化数据管理」新增的「系统备份」目录
- 从备份记录恢复 / 从上传文件恢复 / 从本地文件恢复（下载按 storage_type 自动分流：本地文件 / MinIO 单对象 / 分组件前缀打包）
- 路径穿越防护（符号链接检测 + Zip Slip 校验）
- 批量删除备份/恢复记录
- 压缩、保留策略、备份统计仪表盘

**TDB2 存储配置**：
- **多租户隔离**：三员组存储按租户拆分为独立 Dataset（`storage/tdb2/{tenantId}/`），每租户单写队列串行化写事务，建租户即建库、删租户整目录删除（替代原逐图删除，大图极慢）
- **SPARQL 查询护栏**：服务端兜底注入 LIMIT（`sparql.query.max-results`，默认 10 万）与超时（`sparql.query.timeout-ms`，默认 30s），避免无 LIMIT 宽查询全量物化打满内存；新增数据集级全局查询接口（union default graph，跨本体实例查询）
- **流式写入批大小**：`tdb2.write.batch-size`（默认 100 万，系统配置可后台调整），控制覆盖写旧图分批删除与流式加载分批提交的单事务内存峰值
- **🆕 定时压缩整理（compact）**：TDB2 是 append-only 存储，覆盖/删除的死三元组会持续堆积；`tdb2.compact.enabled`（默认开）+ `tdb2.compact.schedule-time`（HH:mm，逗号分隔可配多个时间点，默认凌晨 3 点）每天自动离线 compact（子进程 `tdb2.tdbcompact`）回收空间，支持手动触发 + 实时进度/日志面板，压缩期间 TDB2 请求短暂排队、与备份互斥
- **compact 子进程调优**：子进程 JVM 参数 `jena.tdb2.compact.jvm-args`（默认 `-Xms256m -Xmx4g -XX:+UseG1GC`，大库重建索引按容器内存调）+ 磁盘预检余量 `jena.tdb2.compact.free-space-margin-bytes`（默认 1 GiB，压缩前判可用空间，不足自动跳过并告警，避免 mmap 写失败崩成 SIGBUS）+ 运行中磁盘看门狗 `tdb2.compact.midflight-free-space-floor-gib`（系统配置可后台调整，默认 5 GiB，压缩期间可用空间跌破此值强杀子进程中止，防止峰值叠加并发写入把盘写满到 100%）
- **quad 索引固定 Jena 默认 6 个（不开放配置）**：即 `GSPO,GPOS,GOSP,SPOG,POSG,OSPG`。不能裁剪：建库侧 TDB2 只接受 4/6 个（其它数量抛 `Wrong number of quad table indexes`，曾导致新建租户 500）；批量装载侧 `tdb2.tdbloader` 的 phased/parallel/light 计划硬编码按 6 个索引回放，4 索引库会在装载完全部数据后抛 `No such index: POSG`，整次装载白跑。只有 basic 装载器兼容任意索引集合，但需能装下全量排序的堆。存量 4 索引租户可读写但无法批量装载，且不能原地补索引，需删除重建。页面「占用空间」按「该租户 TDB2 目录实测字节 ÷ 活三元组总数」标定（实测 2.35 亿条≈82GiB）；可用 `instantiation.storage.estimated-bytes-per-triple` 显式覆盖；租户列表主显示为 `directorySizeBytes` 目录实测值，可直接与 df/du 对账。

**Redis 持久化配置** 🆕：
- **AOF 追加日志**：`redis.persistence.appendonly`（默认开）+ `redis.persistence.appendfsync`（everysec，可 always/no）
- **RDB 快照**：`redis.persistence.save`（默认 `3600 1 300 100 60 10000`，可 off 关闭）
- **即时下发 + 落盘**：`RedisPersistenceConfigurer` 在启动完成与配置保存后经 redis-cli `CONFIG SET/REWRITE` 下发并写入 `/data/redis.conf`，Redis 容器重启后仍保留；compose 改 redis.conf 启动（非命令行参数）

---

### 10. 主动值守 Dots 服务 (`/dots`)

平台新增独立「主动值守」Dots 服务（`ontomind-dots`，Port 8003），与本体智能体进程级隔离（独立技能/长期记忆卷 + 记忆命名空间 `watch` 隔离），仅挂 Hermes 对话路由，提供两大能力：

**主动值守大屏**（值守 Tab）：
- **系统健康与资源**：实时展示服务健康状态、系统统计与 CPU/内存/磁盘/网络 IO 资源，数据来自 server 端 `SystemResourceService`（读取 Linux `/proc` + `df`，任一采集失败降级返回 null/0，不阻断整体）
- **容器日志告警**：`ContainerLogScanService` 定时扫描各容器日志，经 LLM 归类为「容器日志 / 实例化流水线 / 多模计算任务」三类分色展示，告警播报（localStorage 去重防重复播报）+ 历史告警抽屉 + 告警确认
- **作业告警**：`JobAlertScanService` 扫描实例化/计算作业失败状态，聚合告警
- **主动推送**：每 5 分钟调用大模型对当前健康态势生成建议推送（按用户可开关），值守助手「小智」人设引导用户「基于源码进行问题定位」（结合容器名 + 日志中的类名/异常关键词给出可检索的定位关键词）

**交互式本体建模**（建模 Tab）：
- 与本体智能体隔离的建模对话，支持文件上传、模型选择、画像查看与编辑
- 主会话保留上限（200 条）超量自动归档历史快照（只读展示），向上滚动按游标逐页渐进加载更早历史，避免长值守会话消息状态无界累积 OOM

**日程任务服务端执行**：
- `AgentScheduleTaskExecutor` 服务端执行引擎（4 线程池并行 + DB 原子认领防重入，跨实例并发安全），独立于前端浏览器，按 `next_run` 调用本体智能体非流式接口执行任务，回写执行结果/下次执行时间，结果主动推送到 webhook，支撑「对外接口管理日程 + 结果推送外部调用方」；🆕 历史任务未配置执行模型时自动回退默认激活供应商的首个**非 embedding** 模型并回写（排除 embedding 模型避免拼出 `/v4/embeddings/chat/completions` 404）

---

## 技术栈总览

| 层级 | 技术 | 版本 |
|------|------|------|
| **前端** | React + TypeScript + Vite | 18.3 / 5.5 / 5.4 |
| **UI** | Ant Design + AntV G6 + Ant Design Charts | 5.20 / 5.0 / 2.2 |
| **后端** | Spring Boot + Java | 3.5.9 / 17 |
| **安全** | Spring Security + JWT (jjwt) + 自研 IAM（PDP / SparqlGuard） | HMAC-SHA512 |
| **数据库** | PostgreSQL + Flyway | 16 / 165 migrations（V1–V167） |
| **缓存** | Redis | 7.4 |
| **本体推理** | OWL API + HermiT + Pellet (Openllet) | 5.1.20 / 1.3.8 / 2.6.5 |
| **规则推理** | OxiRS gRPC (Rust, tonic) | v0.3.0 |
| **三员组存储** | Apache Jena TDB2 | 5.6.0 |
| **实例生成引擎** 🆕 | RMLMapper (Java) + SDM-RDFizer (Python) 双引擎 | 8.x / latest |
| **Agent 服务** | FastAPI + LangGraph + LangChain | Python 3.11 |
| **LLM** | OpenAI-compatible API（DeepSeek/Qwen/Zhipu） | - |
| **文件解析** | Apache POI + PDFBox + Mammoth + JSZip | - |
| **元数据管理** 🆕 | Apache Polaris (relational-jdbc 落盘) + PolarisAutoSync | 1.5.0+ |
| **交互式 Notebook** 🆕 | JupyterLab + Jupyter AI v3 + JupyterHub + PyIceberg | 4.x / 3.0 / 5.x / 0.7 |
| **计算引擎** 🆕 | Ray Data (单机模式) | 2.10+ |
| **MCP Server** 🆕 | FastMCP (Python) — 公共 7 工具 MCP Server (含 catalog_get_table_relationships) | 0.4+ |
| **A2A 协议** 🆕 | Agent-to-Agent (openJiuwen 兼容) — JSON-RPC 2.0 + SSE + Agent Card | 1.0.0 |
| **主动值守** 🆕 | ontomind-dots (FastAPI + Hermes CLI) — 主动值守大屏 + 容器/作业告警监控 + 交互式本体建模 | 1.0.0 |
| **前端流管理** 🆕 | StreamManager (TypeScript) — 模块级 SSE 流管理器 | - |
| **对象存储** 🆕 | MinIO (S3 兼容) | latest |
| **部署** | Docker Compose + Nginx + shell scripts | 14 容器 |

---

## 快速部署

### 环境要求

> **建议起步配置（生产可用）**：**8 核 CPU / 64GB 内存 / 1TB SSD，优先 NVMe SSD**。低于该配置可用于功能验证；数千万行大表实例化、TDB2 批量装载（散列索引随机写）与多并发推理会明显变慢。

- Linux x86_64（推荐 Ubuntu 24.04）
- Docker Engine 24.0+（硬性最低 20.10）+ Docker Compose V2 插件
- CPU：生产建议 **8 核起步**（空载验证 2 核即可）
- 内存：生产建议 **64GB 起步**；空载验证最低 6GB，轻量试用 16GB（server 容器上限会按「物理内存 − 4G」自动设置）
- 磁盘：生产建议 **1TB SSD 起步，优先 NVMe SSD**；最低 20GB 仅够空载验证（TDB2 / MinIO / 备份会随数据增长，TDB2 建索引对磁盘 IOPS 敏感）

> ⚠️ **Docker 版本要求**：项目构建依赖 BuildKit 的 `RUN --mount=type=cache/bind` 特性，编排文件使用 Compose Spec 新语法（无 `version:` 字段、卷 `name:` 字段、`depends_on.condition`），并统一使用 `docker compose`（V2 插件）命令。**Docker 18.09 及更早版本无法部署**——既没有 Compose V2 插件，BuildKit 也默认关闭且 `--mount` 支持不完整。部署前请确认 `docker compose version` 能正常输出（而非旧的 `docker-compose`）。

### 一键启动
```bash
# 1. 配置环境变量
cp docker/.env.example docker/.env
# 如需自定义，编辑 docker/.env（默认值可直接用，不改也能启动）

# 2. 启动全部服务
./restart.sh all

# 3. 访问
# http://localhost:17386/ontomind
# 默认账号: admin / admin123
```

### 常用命令
```bash
./restart.sh all         # 启动全部服务（生产模式）
./restart.sh infra       # 仅启动基础设施（PostgreSQL + Redis）
./restart.sh docker-dev  # 启动开发环境
./restart.sh stop        # 停止全部服务
./restart.sh status      # 查看服务状态
./restart.sh logs [svc]  # 查看日志
./restart.sh backup      # 手动备份
./restart.sh restore <file>  # 从备份恢复
./restart.sh build --no-cache  # 重新构建镜像
```

### 端口映射

> 所有端口均支持通过环境变量覆盖，详见 `docker/.env.example`。

| 服务 | 默认端口 | 环境变量 | 说明 |
|------|---------|----------|------|
| 前端 + 反向代理 | 17386 | `NGINX_HTTP_PORT` | Nginx，统一入口 |
| HTTPS | 8443 | `NGINX_HTTPS_PORT` | Nginx SSL |
| Java 后端 API | 17387 | `SERVER_PORT` | REST API + Swagger（`/swagger-ui.html`） |
| Python Agent + A2A 🆕 | 8001 | `KNOWLEDGE_PORT` | Hermes 本体智能体 + KBQA + A2A Server（JSON-RPC + Agent Card） |
| 公共 MCP Server 🆕 | 8101 | `MCP_PORT` | ontomind-mcp：Catalog API + MCP 工具 |
| Ray 任务管理 🆕 | 8102 | `RAY_PORT` | ontomind-ray：Job CRUD + 调度 |
| JupyterLab 🆕 | 18000 | `JUPYTERHUB_PORT` | Jupyter AI Notebook（iframe 嵌入） |
| Polaris Catalog 🆕 | 8181 | `POLARIS_PORT` | Apache Polaris 统一元数据管理 |
| MinIO S3 🆕 | 9000/9001 | `MINIO_API_PORT` / `MINIO_CONSOLE_PORT` | 对象存储（Console/API） |
| PostgreSQL | 34352 | `DB_EXTERNAL_PORT` | 业务数据库 |
| Redis | 27379 | `REDIS_EXTERNAL_PORT` | 缓存服务 |
| OxiRS gRPC | 63871 | `OXIRS_PORT` | 规则推理引擎 |
| Fuseki SPARQL（可选） | 3030 | `FUSEKI_EMBEDDED_ENABLED` | 默认关闭，按需启用独立 Fuseki 容器提供 HTTP 端点 |

### OxiRS 推理引擎编译

OxiRS 是 Rust 编写的 gRPC 推理引擎，源码位于 `ontomind-agent/lib/oxirs-src/`。修改源码后需重新编译。

**方式一：WSL2 编译（推荐）**

```bash
# 在 WSL2 中执行（需要 Rust 1.95+）
sudo apt-get install -y pkg-config libssl-dev protobuf-compiler
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh
source ~/.cargo/env

# 编译
cd /mnt/d/本体平台/ontomind-platform/ontomind-agent/lib/oxirs-src
cargo build --release -p oxirs

# 复制到 lib/ 目录供 Docker 构建使用
cp target/release/oxirs /mnt/d/本体平台/ontomind-platform/ontomind-agent/lib/oxirs/oxirs

# 回到 PowerShell 构建镜像并重启（build.sh 现会自动重建镜像，无需再手动 compose build）
cd D:\本体平台\ontomind-platform
bash docker/oxirs/build.sh --skip-build
docker compose -f docker/docker-compose.yml up -d oxirs
```

**方式二：Docker 内编译（带缓存加速）**

```bash
cd D:\本体平台\ontomind-platform\docker\oxirs

# 首次编译（~25 分钟），改了源码后增量编译（~1-3 分钟）；完成后自动重建镜像
./build.sh --rebuild

# 重启
cd ..
docker compose -f docker/docker-compose.yml up -d oxirs
```

> `--rebuild` 跳过二进制缓存强制重编译，但保留 Docker 层缓存；Docker 编译使用 `--mount=type=cache` 持久化 Cargo 缓存到宿主机，重复编译只需重编变更的 crate。`--no-cache` 仅用于 Docker 层缓存损坏时的全量清缓存重编。

**验证**

```bash
docker logs ontomind-oxirs | head -12
# 预期输出：
#   🚀 OxiRS gRPC Reasoning Server
#   Version:            0.3.0
#   Debug mode:         OFF (set OXIRS_DEBUG=1 to enable)
#   IncrementalUpdate:  incrementalUpdate RPC (ADD supported, REMOVE not yet)
```

**开启调试模式**

在 `docker/docker-compose.yml` 的 `oxirs.environment` 中添加：
```yaml
OXIRS_DEBUG: "1"
```

---

## MCP 集成

平台实现双 MCP Server 架构 + 外部 MCP 服务接入：

### 1. ontomind-server 内置 MCP（本体知识服务）

基于 [Model Context Protocol](https://spec.modelcontextprotocol.io/)（MCP 2024-11-05）的 **13 个本体知识工具**，可供任何兼容的 AI Agent 客户端使用。

| 工具 | 说明 |
|------|------|
| `sparql_query` | 执行 SPARQL 查询 |
| `get_ontology_schema` | 获取本体 Schema（类+属性） |
| `search_concepts` | 模糊搜索本体概念（仅搜索 `owl:Class`，不搜索实例实体名） |
| `get_class_hierarchy` | 获取类层次结构 |
| `get_property_info` | 获取属性详情 |
| `list_ontologies` | 枚举所有本体模型（自动过滤实例图/Pellet 中间模型，只返回已完成实例化的本体） |
| `get_individuals` | 查询个体实例列表 |
| `get_individual_details` | 查询个体详情 |
| `get_statistics` | 获取本体统计信息 |
| `entity_full_profile` | 🆕 实体完整画像：输入实体名称，一次调用聚合基本信息 + 所有关联维度详情（线索/产品/项目/评分等），替代 6-7 次串行 SPARQL，查询时间从 60-70s 降至 2-5s |
| `knowledge_update` | 🆕 知识更新（写）：向本体知识库写入/更新/删除事实，`facts` 每项含 subjectIri/predicateIri/objectValue/objectType/operation，`mode=apply`（默认）直接写入、`mode=validate` 仅校验 |
| `shacl_validate` | 🆕 对本体实例数据执行 SHACL 约束校验：根据实例命名图（graphUri）已配置的 SHACL 形状校验实例命名图，返回不符合约束的条目（错误/警告） |
| `ontology_overview` | 🆕 轻量本体概况：三元组总数、类/对象属性/数据属性/实例数量、Top 类名及每类实例数、数据属性样例，走加载时预聚合、超大库不超时，替代手写 COUNT/DISTINCT/GROUP BY 的 SPARQL |

**MCP 启动韧性增强**：
- Polaris 不可用时自动降级到 ontomind-server REST API（JDBC 直接获取表结构），确保 MCP 工具零中断
- MCP 注册失败缓存：首次注册失败后缓存结果，后续请求不再重复尝试，避免 Polaris 不可用时阻塞启动
- 端口迁移至 17387，与 Java 后端统一入口，简化部署和网络配置
- 🆕 Hermes MCP 客户端升级 mcp 2.0.0（MCP 2026-07-28 无状态协议，httpx → httpx2），自动协商双协议，兼容新旧 MCP 服务端
- 🆕 MCP 只读工具结果短 TTL 缓存（`mcp.cache.ttl-seconds`，默认 60s，0 禁用）：避免智能体在同一任务内重复执行相同查询
- 🆕 MCP 工具查询参数后台可配置：新增「系统管理 → MCP 工具配置」页面（`tm_system_config` 表），`sparql_query` 默认返回行数/硬上限/单元格截断、`get_individuals` 上限、`entity_full_profile` 关联实体上限、只读缓存 TTL 等均可在后台实时调整，无需重启

**接入方式**：
- **JSON-RPC 端点**：`POST http://localhost:17387/mcp`
- **REST 端点**：`POST http://localhost:17387/mcp/tools/call`
- **SSE 流式**：`POST http://localhost:17387/mcp/tools/call-stream`

**MCP 安全配置**（可选启用）：

可通过环境变量启用 API Key 认证：

```bash
# 启用 MCP 安全（生产环境推荐）
MCP_SECURITY_ENABLED=true
# 静态 API Key（兜底用，不配置则仅使用数据库动态 Key）
MCP_API_KEY=your-secret-key
# 工具白名单（逗号分隔，不配置则暴露全部 13 个工具）
MCP_ENABLED_TOOLS=sparql_query,get_ontology_schema
```

| 特性 | 说明 |
|------|------|
| **API Key 双通道认证** | ① 数据库动态 Key（SHA-256 哈希，平台内生成/销毁/启停）→ ② 环境变量静态 Key 兜底 |
| **工具白名单** | 配置 `MCP_ENABLED_TOOLS` 按需暴露工具子集，适用于不同场景的权限隔离 |
| **请求级限定** | 支持 URL 参数 `?ontology_id=xxx` 限定可见本体范围（多租户场景） |

> **接入提示**：所有本体共享同一个 MCP 端点 `/ontomind/mcp`（Nginx 代理），调用工具时通过 `ontology_id` 参数指定目标本体。Nginx 已配置 Streamable HTTP 支持（长连接、SSE 流式、无缓冲），读写超时设为 21600s。

### 2. ontomind-mcp 公共 MCP Server 🆕（全平台数据资产目录）

独立于 Java 后端的**公共 MCP 基础设施**（Port 8101），基于 FastMCP，自建、解耦，聚合全平台数据资产上下文，供 Jupyter AI / Hermes CLI / 外部 Agent 消费。

| 工具 | 说明 |
|------|------|
| `catalog_list_namespaces` | 列出所有资产命名空间（数据源/文件/本体分类） |
| `catalog_list_tables` | 列出指定命名空间下的所有表/资产 |
| `catalog_get_table_schema` | 获取表的完整 Schema（列名+类型+注释+标签）+ 采样数据 |
| `catalog_get_ontology_context` | 获取本体语义上下文（类/属性/规则摘要），用于 AI 生成 SPARQL 时的 Schema 约束 |
| `catalog_get_table_relationships` 🆕 | 按业务领域获取多表关系语义上下文（PK/FK 主外键关系、业务逻辑关联），辅助 AI 生成跨表 JOIN/merge 代码 |
| `catalog_search` | 跨所有资产类型全文搜索 |

**接入方式**：
- **MCP JSON-RPC**：`http://localhost:8101/mcp`（Jupyter AI / Hermes CLI / 外部 Agent）
- **Catalog REST API**：`http://localhost:8101/api/v1/mdp/*`（前端 /mdp/ 页面）

**降级能力**：Polaris 不可用时自动回退到 ontomind-server REST API，确保资产查询不中断。

### 3. 外部 MCP 服务管理 🆕（第三方 MCP 服务注册表）

在「系统管理 → MCP 服务」下新增第三个 Tab「外部 MCP 服务」，提供服务端持久化的第三方 MCP 服务注册表，将任意外部 MCP 服务接入平台，供 Hermes 智能体与 Jupyter AI 消费。

| 字段 | 说明 |
|------|------|
| `name` | 服务名，全局唯一，作为 Hermes `config.yaml` 中 `mcp_servers` 的 key |
| `type` | 传输类型：`http` / `sse` |
| `url` | MCP 端点地址 |
| `headersJson` | 认证头 JSON（如 `{"Authorization":"Bearer xxx"}`），服务端代理转发，避免泄露 |
| `enabled` | 启停开关 |
| `parallelToolCalls` | 🆕 并行工具调用开关（`parallel_tool_calls`，默认关闭） |

**能力**：
- **CRUD + 启停**：注册表全生命周期管理，`enabled` 一键启停
- **连接测试**：`POST /api/v1/mcp/servers/{id}/test` — 走服务端代理（规避 CORS 与认证头泄露）
- **查看工具**：`POST /api/v1/mcp/servers/{id}/tools` — 服务端代理拉取外部 MCP 工具列表
- **内部拉取**：`GET /api/v1/mcp/servers/enabled`（内部网络免 JWT）— ontomind-agent 拉取启用中的服务并合并进 `~/.hermes/config.yaml` 的 `mcp_servers`
- **双协议自动协商**：服务端最小 MCP 客户端（`McpClientServiceImpl`）先探测 2026-07-28 现代无状态协议（`server/discover` + `params._meta` 信封），失败自动回退旧版 2024-11-05 `initialize` 握手，兼容新旧两代 MCP 服务端
- **🆕 并行工具调用与探测**：外部 MCP 工具支持并行调用（`parallel_tool_calls` 开关），拉取工具列表时自动探测各工具支持情况
- **🆕 代理网关（deny-by-default）**：Hermes 的 `mcp_servers` 不再指向外部服务原地址，而是指向 `/api/v1/mcp/servers/{serverId}/mcp`。网关以请求携带的真实主体（`X-Ontomind-Session-Token`）做服务级 + 工具级 IAM 判定，未授权 / 已停用 / SSE 传输一律 fail-closed；无数据角色的主体默认零工具授权。`tools/list` 与 `tools/call` 均经过网关，工具级 DENY 真正生效

**数据模型**：`tm_mcp_server` 表（Flyway V52/V57 迁移），JPA 实体 `McpServer` + `McpServerRepository` + `McpServerService` + `McpClientService`

---

## A2A (Agent-to-Agent) 多智能体协同 🆕

OntoMind 实现了 **Agent-to-Agent（A2A）协议**，允许外部 AI Agent 系统通过标准 JSON-RPC 2.0 接口协同访问平台的本体知识库、MCP 工具集和实例化数据。基于 openJiuwen 兼容的 Agent Card 机制，OntoMind 可作为智能体节点接入企业级多智能体协同网络。

### 架构概览

```
外部 Agent 客户端
       │
       ▼
┌─────────────────────────────────────────────────────┐
│ Nginx — /.well-known/agent-card.json                 │
│         /ontomind/agent/a2a/ 反向代理                 │
└──────────────────────┬──────────────────────────────┘
                       │
                       ▼
┌─────────────────────────────────────────────────────┐
│ A2A Server (ontomind-agent:8001)                     │
│                                                      │
│  ┌───────────────────┐  ┌──────────────────────────┐│
│  │ Agent Card 引擎    │  │ JSON-RPC 2.0 路由        ││
│  │ ├ 动态 Skill 合成  │  │ ├ tasks/send             ││
│  │ │  (内置+MCP+     │  │ ├ tasks/sendSubscribe    ││
│  │ │   磁盘技能)     │  │ ├ tasks/resubscribe      ││
│  │ ├ 实例化库发布    │  │ ├ tasks/get              ││
│  │ ├ 安全方案声明    │  │ ├ tasks/list             ││
│  │ └ JWS 签名(规划)  │  │ └ tasks/cancel           ││
│  └───────────────────┘  └──────────┬───────────────┘│
│                                     │                │
│  ┌───────────────────┐  ┌──────────▼───────────────┐│
│  │ Task Store        │  │ StreamManager            ││
│  │ ├ 任务状态机      │  │ ├ SSE 连接池             ││
│  │ │ (working/done/  │  │ ├ 断线重连 (resubscribe) ││
│  │ │  failed/cancel) │  │ ├ 超时清理 (1h 无活动)   ││
│  │ └ 历史查询        │  │ └ 事件推送               ││
│  └───────────────────┘  └──────────────────────────┘│
│                                                      │
│  ┌───────────────────┐  ┌──────────────────────────┐│
│  │ Event Bridge      │  │ Client 发现              ││
│  │ ├ SSE 事件桥接    │  │ ├ 远程 Card 拉取         ││
│  │ └ Hermes 流对接   │  │ ├ Skill 解析             ││
│  └───────────────────┘  │ └ 安全方案提取           ││
│                         └──────────────────────────┘│
└─────────────────────────────────────────────────────┘
```

### A2A JSON-RPC 方法

| 方法 | 说明 | 模式 |
|------|------|------|
| `tasks/send` | 同步非流式调用 — 发送消息并等待完整结果 | 请求-响应 |
| `tasks/sendSubscribe` | **SSE 流式调用** — 发送消息，通过 SSE 实时接收流式回答、工具调用追踪和思考过程 | SSE Streaming |
| `tasks/resubscribe` | 断线重连 — 客户端断线后通过 taskId 重新附加到已有 SSE 流 | SSE Streaming |
| `tasks/get` | 查询单个 Task 的当前状态和结果 | 请求-响应 |
| `tasks/list` | 列出活跃 Tasks（支持按 contextId 过滤） | 请求-响应 |
| `tasks/cancel` | 取消正在执行的 Task | 请求-响应 |

### Agent Card 动态发布

Agent Card 是 A2A 协议的**自描述清单**（遵循 [RFC 8615](https://www.rfc-editor.org/rfc/rfc8615) Well-Known URI 规范），对外发布到 `/.well-known/agent-card.json`：

```json
{
  "name": "OntoMind 本体智能体",
  "description": "提供本体知识查询、构建、推理验证能力，支持多智能体协同访问",
  "url": "https://ontomind.example.com",
  "version": "1.0.0",
  "protocolVersion": "1.0.0",
  "capabilities": { "streaming": true, "pushNotifications": false },
  "skills": [...],
  "instanceBases": [...],
  "securitySchemes": { "bearerToken": { "type": "http", "scheme": "bearer" } }
}
```

**Skill 三源合并机制**：

| 来源 | 说明 | ID 前缀 |
|------|------|---------|
| **内置智能体** | Hermes CLI 驱动的本体问答能力 | `hermes-agent` |
| **MCP 工具** | 从 Java 后端 MCP Server 动态获取 13 个工具，自动转为 A2A Skill | `mcp-*` |
| **磁盘技能** | 用户上传/生成的自定义 SKILL.md 技能 | `disk-*` |

**选择性发布**：管理员通过前端管理界面勾选需要对外暴露的 Skill 白名单和实例化库，未勾选的 Skill/实例库不会出现在公开的 Agent Card 中。

### 实例化库发布 🆕

A2A Agent Card 新增 `instanceBases` 字段，对外发布已完成实例化加载的本体知识库：

- 自动从 Java 后端获取所有 `status=loaded` 的流水线任务
- 通过 `publishedInstanceBases` 配置选择性发布特定实例库
- 前端管理界面支持实例库勾选/搜索/保存
- 外部 Agent 可通过 Card 了解可用的本体实例数据范围

#### A2A 复用 chat KB 管线与运行时配置 🆕

A2A 入口不再自维护一套提示词/配置，而是复用 `hermes.py /chat` 的 KB 管线（`_build_a2a_kb_context`）：本体来源为 A2A 配置的 `publishedInstanceBases`（已发布实例库），经与 chat 一致的 `_build_mcp_aware_message` 处理；运行时参数（`disabled_toolsets` / `max_iterations` / `tool_memoization` / `disabled_skills` / KB 开关）经 `_resolve_agent_memory_config("")` 读取 `agent.chat.*` 桶（60s 缓存，失败回退默认不阻断 A2A），保证 A2A 与本体智能体 chat 的能力对齐。

### 安全认证

| 方案 | 说明 |
|------|------|
| **Bearer Token** | HTTP Authorization Bearer 头认证，支持 token endpoint 配置 |
| **API Key** | `X-API-Key` 自定义 Header 认证 |
| **OAuth 2.0** | Client Credentials 流程（规划中），支持 `ontomind:read` / `ontomind:write` 作用域 |

### 前端可视化管理

通过 **A2A 服务管理页面**（`/a2a-service-management`）提供一站式配置：

| 功能 | 说明 |
|------|------|
| **服务启停** | 一键开启/关闭 A2A 服务 |
| **Agent 身份配置** | 名称、版本、描述、公开 URL、文档链接 |
| **Skill 白名单** | 可视化勾选需要发布的 MCP 工具和磁盘技能 |
| **实例库发布管理** | 勾选需要对外暴露的已加载实例化库，支持搜索过滤 |
| **远程 Agent 发现** | 输入远程 Agent Card URL 自动解析 Skill 列表和安全方案 |
| **活跃 Task 监控** | 查看当前 SSE 流状态、Task 列表和上下文 |

### REST API 端点（`/a2a`）

| 方法 | 路径 | 说明 |
|------|------|------|
| `GET` | `/.well-known/agent-card.json` | Agent Card 发布（RFC 8615） |
| `GET` | `/a2a/.well-known/agent-card` | Agent Card 兼容路径 |
| `POST` | `/a2a/` | JSON-RPC 2.0 请求入口 |
| `GET` | `/a2a/health` | 健康检查 |
| `GET` | `/a2a/config` | 获取当前 A2A 配置 |
| `PUT` | `/a2a/config` | 更新 A2A 配置 |
| `GET` | `/a2a/instances` | 获取实例化库列表（管理界面） |
| `GET` | `/a2a/tasks` | 列出活跃 Tasks（支持 contextId 过滤） |
| `POST` | `/a2a/discover` | 远程 Agent 发现（Card 拉取 + Skill 解析） |

---

## StreamManager 前端流管理 🆕

StreamManager 是前端**模块级单例流管理器**，解决了传统 React 组件卸载后 SSE 流中断的核心痛点。

### 问题背景

在传统 React 实现中，流式对话的状态存储在组件 `useState` 中。SPA 页面切换导致组件卸载 → `setState` 回调失效 → SSE 流仍在运行但 UI 冻结。用户切回页面时无法恢复之前的对话状态。

### 架构设计

```
fetch 循环
    │
    ▼
updateStream()  ──▶  通知所有 subscribe() 的组件（实时 UI 更新）
    │
    └──────────▶  写入 localStorage（页面刷新恢复）
    
组件 mount    →  subscribeStream() → 立即获取当前累积状态
组件 unmount  →  取消订阅组件，但不 abort 流（流继续运行）
```

### 核心特性

| 特性 | 说明 |
|------|------|
| **模块级状态** | 流状态存储在 React 组件树之外的 Map 中，组件卸载不影响流的运行 |
| **SPA 切换不中断** | 用户在 KBQA / Agent 问答页面之间切换，SSE 流持续运行 |
| **切回立即恢复** | 重新进入页面时，`subscribeStream()` 立即返回当前累积的 content/thinking/traceEvents |
| **页面刷新恢复** | 流状态同步写入 localStorage 专用 key（`_stream_` 后缀），刷新后可恢复 |
| **多流并行** | 支持多个会话同时运行 SSE 流，互不干扰 |
| **QueuePanel 折叠** | 超过 3 个排队任务时，QueuePanel 可折叠，避免 UI 拥挤 |
| **AbortSignal 传递** | 取消操作通过 AbortController 传递到 fetch 层，确保 `cancelCurrent()` 真正停止请求 |

### 应用范围

StreamManager 已集成到两大知识服务页面：
- **本体智能体** (`/ontology-agent`)：Hermes CLI 对话流
- **本体知识问答** (`/ontology-app/knowledge`)：KBQA 流式问答

---

## 项目结构

```
ontomind-platform/
├── ontomind-server/         # Java 后端（Spring Boot 3.5）
│   └── src/main/java/com/ontomind/
│       ├── ontology/        # 本体管理（CRUD/推理/导入导出/知识更新写图）
│       ├── instantiation/   # 实例化管道（5步流程+调度+Java 化 RML/TTL 引擎）
│       │   └── util/ 🆕      # RmlEngineUtils / RmlRuleGenerator / TtlIriCorrector / TtlPostProcessor
│       ├── mcp/             # MCP Server（JSON-RPC+SSE+双协议+只读缓存）
│       ├── shacl/ 🆕        # SHACL 约束校验（形状库 + 校验引擎 + 违规看板 + 形状派生）
│       ├── decision/ 🆕     # 决策审计（PROV-O 溯源 + 任务流程 + MinIO 归档）
│       ├── iam/ 🆕          # 细粒度权限（PDP / SparqlGuard / DatasourceGuard / 工具守卫 / 会话作用域注册表 / 审计）
│       ├── connector/       # 数据源连接器（JDBC/REST/File，含 SQL 执行窗口 + SqlStatementGuard 白名单）
│       ├── rule/            # 业务规则/SWRL 管理
│       ├── skill/           # 技能定义与执行
│       ├── query/           # SPARQL & NL 查询
│       ├── backup/          # 备份恢复（MinIO 持久化 + 存量本地 zip 自动迁移）
│       ├── systemconfig/ 🆕 # 系统配置（MCP 工具参数/分层记忆/Redis 持久化等后台可调，含 event/ 事件 + RedisPersistenceConfigurer 下发）
│       ├── gitsync/ 🆕      # Notebook Git 仓库绑定（token AES 加密）
│       └── auth/            # 认证与用户管理
├── ontomind-agent/          # Python Agent 服务（FastAPI，Hermes 对话 + KBQA + A2A）
│   └── src/ontomind_agent/
│       ├── a2a/ 🆕          # A2A Server（Agent Card / JSON-RPC / SSE Stream / Task Store / Event Bridge / Client）
│       ├── routes/          # API 路由（inference/query/hermes）
│       ├── services/        # MinIO 客户端（minio_client.py，技能持久化）+ 后端 REST 客户端（server_client.py）
│       └── llm/             # LLM 网关 + 兼容层 + Prompt 模板
├── ontomind-mcp/ 🆕           # 平台公共 MCP Server（FastAPI + FastMCP）
│   └── src/
│       ├── mcp/server.py     # 6 个 MCP 工具定义（catalog_list_namespaces / catalog_get_table_relationships 等）
│       ├── api/catalog.py    # Catalog REST API（namespace/table/schema/search/refresh）
│       ├── api/notebook.py   # Notebook CRUD + 模型配置代理
│       ├── api/ai.py         # AI 配置接口（模型列表/providers）
│       ├── api/chat.py       # Chat 工作区删除联动回调（server 删除 chat 文件时删除本地副本）
│       ├── services/polaris_client.py   # Polaris REST API 客户端
│       ├── services/polaris_sync.py     # PolarisAutoSync 元数据自动发现引擎
│       ├── services/chat_syncer.py      # Chat 工作区增量同步（本地「AI生成文件」→ MinIO + 登记）
│       └── services/server_client.py    # ontomind-server REST API 客户端
├── ontomind-notebook/ 🆕      # Jupyter AI Notebook 容器构建
│   ├── jupyter_ai_config.py           # Jupyter AI v3 配置（MCP/Persona）
│   ├── personas/ontomind_unified_persona.py  # OntoMind Persona（6 个 function call）
│   ├── jupyterhub/jupyterhub_config.py       # JupyterHub 配置
│   ├── jupyterhub/ontomind_jwt_auth.py       # JWT 认证器
│   ├── launch_jupyter.py              # 启动脚本
│   ├── executor.py                    # Notebook 参数化执行器
│   ├── ontomind_git/ 🆕               # Git 同步 jupyter-server 扩展（clone/pull/commit/push）
│   └── ontomind-git/ 🆕               # Git 同步 JupyterLab 前端扩展（按钮+弹窗）
├── ontomind-ray/ 🆕           # Ray 计算任务管理服务（FastAPI）
│   └── src/
│       ├── api/jobs.py       # Ray Job CRUD + 调度 + 触发 + 日志
│       └── services/scheduler.py  # Cron 定时调度引擎
├── ontomind-web/            # 前端 SPA（React 18 + Ant Design 5）
│   ├── src/services/
│   │   └── streamManager.ts 🆕  # 模块级 SSE 流管理器（SPA不中断 + 刷新恢复）
│   └── src/pages/
│       ├── Dashboard/       # 仪表盘
│       ├── Ontology/        # 本体模型管理（AI 提取/可视化编辑/推理/导入导出）
│       ├── OntologyManager/ # 本体管理增强精调（对象类型/关系类型/SWRL规则）
│       │   └── components/
│       │       ├── DiscoverView.tsx      # 总览仪表盘
│       │       ├── ObjectListView.tsx    # 对象类型运维列表
│       │       ├── LinkTypesView.tsx     # 关系类型表格视图
│       │       ├── LinkTypesGraphView.tsx # 关系类型 G6 交互图谱
│       │       ├── LogicRulesView.tsx    # SWRL 规则可视化配置
│       │       ├── ActionsView.tsx       # 动作类型管理（规划中）
│       │       └── editors/VisualComposer.tsx # SWRL Atom 可视化构建器
│       │       └── atoms/AtomRow.tsx     # Atom 编辑行组件
│       ├── Instantiation/   # 实例化流水线
│       │   ├── Pipeline/    # 5 步流水线（含 Step1 多数据源选表）
│       │   └── Shacl/ 🆕    # SHACL 约束校验（形状管理 + 违规看板）
│       ├── OntologyAgent/   # Hermes CLI 对话助手（StreamManager 流管理）
│       ├── OntologyApp/     # 知识服务（KBQA，StreamManager 流管理）
│       ├── MultimodalDataProcessing/ 🆕  # 多模数据处理
│       │   ├── MdpCatalog.tsx    # 元数据管理（Polaris 目录浏览器）
│       │   ├── MdpNotebook.tsx   # Notebook AI 管理列表
│       │   ├── MdpJobs.tsx       # 多模计算任务管理
│       │   └── NotebookWizard.tsx # Notebook 创建向导
│       ├── ActionManagement/ 🆕  # 本体Action管理（SOP→Skill，本体库绑定）
│       │   ├── SopEditor.tsx     # SOP 编辑器（生成 SKILL 时绑定本体库信息）
│       │   └── flowEditors/     # 流式编辑器（SOP/Skill）
│       ├── DecisionAudit/ 🆕      # 决策审计（决策列表 + 详情抽屉 + PROV-O 溯源图 + 相似决策 + 归档设置）
│       │   └── ProvenanceGraph.tsx # PROV-O 溯源 G6 图
│       └── System/          # 系统管理
│           ├── IamManagement.tsx 🆕         # 细粒度权限（组织/组/角色授权/数据策略）
│           ├── A2aServiceManagement.tsx 🆕  # A2A服务管理（Card配置/Skill白名单/实例库发布/远程发现）
│           └── McpToolConfig.tsx 🆕         # MCP 工具查询参数后台配置
├── docker/                  # Docker Compose + Nginx 配置 + 备份脚本
│   ├── docker-compose.yml   # 生产环境编排（13 个服务）
│   ├── docker-compose.dev.yml
│   ├── docker-compose.infra.yml
│   ├── init-mdp-db.sql      # 🆕 MDP 数据库初始化
│   └── backup-mdp.sh        # 🆕 MDP 备份脚本
├── docs/
│   ├── MCP-USAGE.md                          # MCP 使用文档
│   ├── schema-driven-sparql-generation-design.md  # Schema 驱动的 SPARQL 自动生成方案
│   ├── kbqa-prompt-optimization-design.md    # KBQA 提示词优化设计方案
│   ├── unified-notebook-design.md            # 统一 Notebook 设计方案
│   ├── multimodal-data-processing-design.md  # 🆕 多模数据处理模块设计方案
│   ├── databricks-unity-catalog-open-source-components.md  # Unity Catalog 参考
│   └── hermes-skill/                         # Hermes 技能开发文档
└── restart.sh               # 服务管理脚本（启动/停止/备份/恢复/构建）
```

---

## 版本历史

- 近期更新（2026-12 中旬 · 最新）：
  - **🆕 StarRocks / OceanBase 数据源支持**：StarRocks 走 MySQL 协议（`jdbc:starrocks://` 归一化为 MySQL 驱动、默认端口 9030、information_schema 直查元数据与主键识别、反引号、LIMIT/OFFSET、建表用 OLAP 自动分桶）；OceanBase 接入 OceanBase Connector/J（`jdbc:oceanbase://`，默认端口 2881），按 `oceanbaseMode` 区分 MySQL 模式（反引号、information_schema）与 Oracle 模式（复用 ALL_* 数据字典、ROWNUM 分页、双引号标识符），覆盖 4.x/5.x；方言判断收敛到 `DbTypeUtil`，文件导入建表/类型映射/keyset 分页/元数据探测/智能体方言提示全链路同步
  - **🆕 Polaris 同步过滤新系统库**：跳过 OceanBase/StarRocks 系统 schema（`oceanbase`、`__recyclebin`、`__internal_schema`、`_statistics_*`、`starrocks_audit_db*`）
  - **🛡️ 规则属性 domain 一致性校验与自动补齐**：规则生成/导入时校验 body 与 head 属性原子主语类是否落在属性 domain 内（子类覆盖父类、unionOf 取并集），swrlRule 引用不存在类/属性或 domain 不匹配告警；SWRL head 复用跨类结论属性（如 `ruleConclusion`）时自动为各结论主语类补齐 dataProperties/objectProperties domain 条目并持久化到 DB 与 TTL（TTL 合并为 `owl:unionOf`），本体抽取提示词同步约束
  - **⚡ 推理结果口径与稳定性**：
    - OxiRS 内部时间预算到期支持部分结果（`partial` / `timed_out_rule_ids`），已完成规则推断照常生效，超时规则告警降级不再整批失败
    - 自连接 + builtin 规则分流到 Java SPARQL hash join 求值，避免 OxiRS 笛卡尔积中间绑定爆炸
    - 逐规则命中改为与去重/规范化后的最终推断集求交后统计与写溯源，修逐规则命中数远大于实际写回总量
    - 流式分块判断「整个分量可单块容纳」时跳过日期分区，避免按天硬拆致跨块 join/自连接配对丢失；规则测试/试算直接从 TDB2 裁剪规则子模型，大实例库不再整图复制进内存致 OOM
  - **🔧 本体抽取质量**：术语表/清单表概念描述必须逐字完整搬运定义列全文并带出同行其他有值列（禁止只取定义列或截断定义句）；SWRL 规则 head 结论属性 domain 覆盖要求写入提示词；规则降级边界补充「零匹配·不存在」类
- 近期更新（2026-12 上旬）：
  - **🆕 IAM 细粒度权限体系**：组织 / 组 / 角色 / 数据策略四层模型（主体按组织→组→角色继承，资源按组织→租户→实例库继承）；本体类级与谓词级 DENY/ALLOW 脱敏（SparqlGuard 注入 FILTER、侧栏类过滤、写路径谓词校验）、数据源表级/列级鉴权与列脱敏（DatasourceGuard fail-closed）、外部 MCP 工具级授权；平台超管（`tm_user.role=ADMIN`）在 PDP/工具守卫/可读图解析全线旁路；拒绝与变更写 `iam_audit`
  - **🛡️ 会话级数据源收口**：范围化会话 token 只携带不透明 `scopeRef`，服务端 `SessionScopeRegistry` 内存登记数据源白名单（TTL 可配、可撤销、定期清扫），未登记/过期/未勾选一律 fail-closed；agent 直连 REST 只认 `X-Ontomind-Session-Token`，KB/MCP/数据源按主体 IAM 判定；新增服务主体 token 签发供 A2A 自主任务换取身份
  - **🛡️ 外部 MCP 代理网关（deny-by-default）**：Hermes 外部 MCP URL 改指 `/api/v1/mcp/servers/{serverId}/mcp`，网关按真实主体做服务级 + 工具级 IAM 再转发，堵住 agent 直连绕过工具级 DENY；无数据角色默认零工具授权，停用/SSE 传输 fail-closed
  - **⚡ SWRL 跨主体数据 join 分块**：数据属性 join（如 `areaCode` 两端主体）归入同块防拆散漏推；超预算连通分量按日期分区并保留重叠天数；流式分块 union-find 从 body 对象属性放宽为任意对象属性边（含子属性/等价展开），修「试算有命中但实例化漏推」
  - **⚡ SWRL TBox / 规则派生缓存复用 + 自连接兜底去重**：只依赖规则文本 + schema 的派生信息跨块/跨轮缓存；OxiRS 自连接 + builtin 触发 max_bindings 守卫时回退 Jena 单规则短超时推理，按「同 S+P 保留最大值 / 字符串 head 按规则优先级」去重；命中口径统一只计新推断并按 ruleId 反查 DB 规则名
  - **🆕 SWRL 定位诊断 + 单步调试**：0 命中回传对象属性断链/属性类漂移/类无实例等结构化诊断；单步调试逐规则展示 body 原子匹配数、0 命中标红，预检改 ASK 走 TDB2 索引
  - **🆕 实例化生成前置校验**：Step3 生成前拿当前 SWRL 规则 body 的 (类, 数据属性) 与 Step2 映射逐项比对，点名并分类「源列缺失」「映射列在目标表不存在（RML 会静默跳过）」「推导链（依赖上游规则产出，勿手填）」「谓词 IRI 与本体声明不一致」，body 未写 ClassAtom 的原子按属性唯一 rdfs:domain 兜底推断；跳过该类/父类上纯 head 推导的属性（对象属性仍由推理侧断链预检覆盖），避免跑完一整轮推理才发现规则体断链全 0 命中
  - **🛡️ 确定性预映射不再静默丢通用属性**：无「类名/表名__列名」前缀的共享属性（dataTime/userNo/areaCode 等）按本体属性名/label 与数据源列名/注释归一匹配（不内置领域词表）；规则 body 依赖的通用属性只要有无法唯一确定映射的，`shouldUseDeterministic` 即回退 LLM 语义映射，避免采纳缺属性的映射后跳过 LLM 导致推理全 0
  - **🆕 结构化数据 SQL 操作窗口**：数据源页内置 SQL 执行窗口（合并原「结构化数据」页），`SqlStatementGuard` 白名单校验 + 禁多语句，按语句类型走 IAM READ/WRITE 鉴权，只读账号仅 SELECT、DDL 二次确认；自定义 SQL 结果后端分页
  - **🛡️ 删图/清空实例打断在途推理**：删除或清空前 `cancelInFlightReasoning`，推理锁等待超时对 WAITING 持锁线程 interrupt 并重试，防后台删旧图霸占单写线程卡死后续推理；后台删旧图加初始延迟并消费取消信号
  - **🛡️ 实例化 join 正确性**：直接执行器对象属性 join 的 hash map 由单值改 List，修 1:N 关系被坍缩成 1:1 致 SWRL 全 0 命中；复合键 NULL 保持恒不匹配语义；RML 值域复核扩至 5%~50% 档，消除时间序聚簇表顺序采样误告警
  - **⚡ 性能与稳定性**：PROV-O 写异步化防 PG 连接池打满；JDBC 按 URL 直连去 GaussDB 元数据噪音；MySQL schema 误判 `public` 修复；TDB2 装载器/堆双 auto 自适应 + 全容器内存上限可配；租户/实例列表新增占用空间估算（`withStorage` 按需加载，缓存优先、在线计数兜底）
  - **🛡️ 存量自愈**：V165 存量用户兜底默认组（组织级访问权限）+ V166 补建 `default` 租户；新建租户回填默认组织；实例库 `graphUri` 变化时实例级授权自动重绑
  - **🔧 其它**：智能体新建/切换会话清空或恢复本体库/数据库/外部 MCP 选择并在 trace 附选择摘要；`execute_code` 沙箱 env 穿透；per-bridge 独立 `HERMES_HOME` 消除全局 config 并发覆盖；Hermes wheel 保鲜重建；上传进度真实化；`displayGraphUri` 展示层剥离 `__v` 版本指纹；datetime 时区口径统一开关；arm64 构建脚本修复
- 近期更新（2026-11 中旬）：
  - **🆕 实例化 Step2 join 字段配对自动修复**：对象属性 join 按源列/目标列值域匹配率检测（采样 100 个 DISTINCT 值求交集占比），值域不匹配在洞察报告按 error（<5%，Step3 会静默跳过该关系）/warning（<50%）暴露；一键「自动修复 join 配对」在目标表中搜索与源列值域最重合的列并替换 targetMatchedColumn（单列 + 复合逐列 + N:N 改用建议主键），修复后保存成功才回写并刷新报告；RML 日志把「真实配对错误」与「两表规模偏大提示」分开汇总
  - **🛡️ SWRL 原子撞车检测与重建**：TTL 旧 SWRL 段未 strip 干净导致同一 BuiltinAtom 多份 swrl:builtin → builtin 参数串成别的规则原子、静默 0 命中/产错；新增 `swrl-collision` 检测接口 + `rebuild-swrl` 以 DB 规则为权威源重建 SWRL 段 + stripSwrlSection 无标记时按首个 swrl:Imp 兜底截断；前端规则页自动探测并弹确认框、工具栏加「重建SWRL」按钮
  - **🛡️ 单条规则执行跳过 head 重置 + builtin 重复防御**：勾选单条规则执行（fcRuleUris）跳过 head 重置，避免同名 head 属性（如 A/B/C/D/E 共用 hasGrade）被整表清成默认值、只重推选中规则致其它规则结果丢失；Jena-SWRL 遇多份 swrl:builtin 的损坏原子告警并跳过
  - **🛡️ SWRL 对象/数据属性分离校验**：变量宾语语义歧义（可能是对象属性或「数据属性+变量值」）改用对象+数据属性并集校验存在性，避免把合法的数据属性变量形式误判为对象属性不存在；字面量宾语必为数据属性、对象属性不能接字面量值
  - **🔧 中文规则名溯源不 sanitize + 规则列表列展示**：数据浏览「推断结果」直接传原始规则名（溯源图按 `{graphUri}:prov:rule:{原规则名}` 命名），中文规则名不再被 sanitize 洗成「A」致查错图返回 0；规则列表新增「涉及的类/对象属性/数据属性」三列与详情 Tag 展示（从本体页收敛到 LogicRulesView）
  - **🛡️ SWRL 规则全链路治理与唯一来源重构**：规则改为只存 DB、TTL 的 SWRL 段由后端从 DB 权威生成（消除 TTL/DB 双源漂移、重建丢 SWRL 段、原子撞车致 0 命中/产错）；结构降级 + if-else 拆分与冲突检测、SWRL 连通分量分块、自比较/未绑定误报修正；对象/数据属性分离校验（OBJECT_PROPERTY/DATA_PROPERTY 分支拆分）
  - **⚡ 超大库增量 SWRL 投影（流式分块物化）**：物化改流式按 subject 分块推理，块预算由三元组数 + 精确序列化字节双约束（撞 64MB frame 硬上限自动递归拆半/切块）；TBox 物化扩展 unionOf/oneOf/allValuesFrom/hasSelf/Functional/自反，增量投影补 body 输入类；勾选规则只喂选中前向链（FC）引擎执行；FC 归因前过滤自引用 + 30s daemon 超时防组合爆炸
  - **🆕 测试规则并结果写入TDB2 / 勾选执行**：规则「测试规则并结果写入TDB2」落库、勾选规则单独执行；推理物化多租户；OxiRS 字节预算切块（64MB frame 硬上限）
  - **🆕 预聚合统计落库 + 概览统计陈旧标记**：按类统计离线持久化到 result_info，智能体直写（knowledge_update 绕流水线）后标 statsStaleAt + 去抖重算，超大库概览不再跑全图 COUNT/DISTINCT
  - **🛡️ KB 工具级开关取代 kb-enabled 总开关**：ontomind-kb 13 个 MCP 工具拆粒度，工具开关成为唯一入口（`mcp.kb.disabled-tools` 禁用名单，`none`=全开/`all`=全关），`kb_enabled` 由 `isKbEnabled()` 从工具开关派生（禁用名单覆盖全集=关闭、全关=KB 彻底不加载）；server 端 listTools + callTool 双过滤、`sparql_query` 禁用则不注入本体查询逻辑规则
  - **🆕 模型思考强度按供应商分流 + OWL-DL 引擎可选**：思考开关/强度按供应商集中映射（DeepSeek thinking:disabled / Qwen enable_thinking:false 可关，GLM/Kimi 常开不可关），Hermes 进程池透传 max_tokens/思考配置；OWL-DL 推理引擎可选 jena/pellet；LLM 映射思考强度默认 low
  - **🆕 本体 TTL 改由后端从 JSON 生成 + axioms 公理通道**：前端不再拼 TTL，后端从 JSON 确定性生成，新增 axioms 公理通道，概念层与列层同名字段合并
  - **🆕 实例化列投影/扩展表/RML 拆分 + 分批与产物持久化**：列投影元数据化（RuleRelevantProjection）+ 扩展表支持 + RML 大规则拆分；实例化分批执行、产物持久化；映射 Excel 导入把单值属性误判为多值（false 被原样存成字符串）修复
  - **🛡️ 实例化调度异步加载 + 不默认绑 default 租户**：异步 loadToJena 被调度器当同步误报「加载失败」、异步加载存旧快照覆盖 nextScheduledRunAt 致反复执行修复（调度器轮询 jobId 到终态 + 异步路径 save 改重读 fresh）；实例化流水线不再默认绑 default 实例
  - **🛡️ Polaris 超大库同步 OOM 防护**：create_table 路径重叠检查扁平 namespace O(N²) + 15025 参数 IN 子句 + 并行 worker 撑爆共享 PG 修复（PG jit=off + 关并行 + 内存 4G + `polaris_max_tables_per_datasource` 超限跳过）
  - **⚡ 本体查询从 comment 提炼表/字段名 + 大对象列有界读取**：本体查询逻辑规则从列 comment 提炼表/字段名，LOB 大对象列有界读取防内存/传输膨胀
  - **⚡ 智能体回答/trace 截断配置化**：非流式回答截断改优先 result.response（token 经 bridge stdout 逐块传输偶发丢块）；决策审计「结果输出」不截断、中间结果与「查看流程」trace 上限统一配置化（`agent.chat/dots.tool-trace-max-chars` 默认 50000，60s 生效）
  - **⚡ 容器日志按需查询**：容器日志扫描改 --since 7m 窗口按需查询，避免低流量容器旧 ERROR 行重复命中刷新 last_seen_at 致告警永不消解
  - **🔧 其它**：SQL 方言提示、映射/数据源表在线搜索、Notebook 面板展示上限默认 100 万、中文规则名溯源覆盖、Docker 层缓存 jar 缺失、oxirs 时区、temporal 字面量规范化、本体语义规则注入
- 近期更新（2026-11 上旬）：
  - **🆕 k8s 分布式部署 + server 主备 failover**：k8s 多实例部署方案 + server 主备 failover + Redis Sentinel 主从；可逆凭据落库 AES-256-GCM 加密（ENCRYPTION_KEY 不可变更、部署三处同步）
  - **🆕 复合主键/外键实例化 + 手工主键覆盖（PK Override）**：元数据工作台表详情「编辑主键」手工指定复合键覆盖 JDBC 自动识别（稳定键 + 列存在性硬兜底回退 auto + override-stale 漂移标），复合主键/外键实例化支持，属性链持久化
  - **🆕 实例化 Step2 映射洞察分析 + 对象属性 IRI 去中文清洗**：映射分析报告（值域匹配率/多对多/N:N/缺失 IRI 洞察），对象属性 IRI 中文名清洗
  - **🛡️ 超大实例库防超时系列**：概览按类统计离线持久化、实例浏览分步查询、个体关系图渲染重试、超大库统计/规则列表防超时、力导向图稳定
  - **🛡️ 实例化 N:N 笛卡尔积防护 + 大表 keyset 流式读取**：N:N 唯一性检测三级判定（PK 短路 + DB 精确）防假阴性漏检致笛卡尔积；大表 keyset 流式读取防 OOM；数据源 schema 收敛防跨库泄漏；TDB2 删除/compact 超时调优
  - **🆕 GaussDB 接入 + Oracle 中文库**：GaussDB 接入华为官方驱动、Oracle 中文库补 orai18n、驱动 jar 入库
  - **🛡️ 决策审计 INSERT/UPDATE/DELETE 拆分 + 知识删除粒度增强**：决策审计按操作类型拆分，知识删除粒度增强，未绑定实例库的相似决策改按问题文本关键词匹配，日程任务原子认领
  - **🛡️ Flyway 孤儿迁移启动前预检**：孤儿迁移预检排除 baseline 基线记录 + arm64 补齐；移除 fix_flyway_v115 无条件删 V115 历史行致版本断层（正解 flyway repair）
  - **🛡️ 换盘权限自愈**：docker 数据目录换盘后镜像层/数据卷权限自动修复（check_image_perms + repair-docker）
  - **🔧 其它**：凭据轮换脚本按组件手动指定新值 + MinIO 轮换改清 config 重建、定时任务同名去重（V124 唯一索引 + 后端 409 + 前端防连点）
- **v1.0.0-SNAPSHOT** — 当前主分支
- 近期更新（2026-10 下旬）：
  - **🆕 关系发现 8 阶段流水线**：推断外键/桥接表/样本验证，本体表类归属修复
  - **🆕 本体类真合并与属性桥接**：类真合并 + 属性桥接，MCP 列表性能优化，图谱节点拖拽与版本列表悬浮
  - **🆕 SHACL 约束检查增强**：约束检查引擎与 UI 增强
  - **🛡️ TDB2 压缩多时间点调度 + 概览实例统计去重口径**：compact 支持多时间点调度，概览实例统计 COUNT(DISTINCT) 改 COUNT(*)+STRSTARTS 防大库超时，数据浏览器实例详情分步查询
  - **🔧 卸载/清理脚本只清 ontomind 自有镜像**：避免误删其它镜像，移除 OxiRS 未使用 known_bindings，部署指南同步
  - **⚡ 智能体运行时配置双命名空间下沉**：反思执行最大迭代轮数（`agent.chat/dots.max-iterations`，默认 30，原硬编码下沉）、系统 KB 开关（`agent.hermes/dots.kb-enabled`，默认 true）、结果缓存（同「技能+问题」短 TTL 复用上次回答，`result-cache-enabled/ttl 300s/blocked-skills`）、只读工具结果 memoization（`tool-memoization-enabled/ttl 60s`，写文件类工具失效缓存）全部落到「系统管理 → 系统配置」后台可调，chat 与 Dots 双命名空间独立；Hermes 工具集可选全集 23→25 项（补 delegation、web）
  - **🆕 默认技能禁用名单（opt-in）**：新增「系统配置参数 → 默认技能」，经 `agent.hermes/dots.disabled-skills` 写入 Hermes `skills.disabled`（DENY 名单）只过滤 `<available_skills>` 隐式可见性；哨兵 `all`=全部禁用（默认）/`none`=全部启用，显式选择不受禁用名单影响；A2A 复用 chat KB 管线并读取 `agent.chat.*` 运行时配置对齐
  - **🛡️ 默认租户/默认实例保护**：`DefaultTenantInstanceBootstrap`（`@Order(0)`）幂等补建 default 租户 + default 实例，先于孤儿清理执行，从根消除「default 实例被误删 → 实例化成功却显示『已回滚』」误判；default 租户/实例不可删除、「默认实例」仅限 default 租户；实例化任务保存/更新校验目标实例真实存在且归属租户；本体实例列表「关联本体」反查显示本体名称 + 版本名（不再显示 UUID）
  - **🧹 历史遗留技能迁移脚本**：`migrate_legacy_skills.py` 把 2026-10-09 之前的共享目录遗留技能迁到用户隔离目录（磁盘 move → MinIO 先传新键再删旧键 → 后端登记改标识），支持 `--list`/`--dry-run`/`--username`/`--skip-registration`，同名冲突跳过、中断半成品续跑
  - **⚡ 日程任务模型回退**：`AgentScheduleTaskExecutor` 对未配置执行模型的历史任务自动回退默认激活供应商首个非 embedding 模型并回写，避免缺失模型失败或拼出 `/v4/embeddings/chat/completions` 404
- 近期更新（2026-10 中旬）：
  - **🆕 主动值守 Dots 服务「小智」**：新增独立 `ontomind-dots` 服务（Port 8003，进程级隔离，仅挂 Hermes 对话路由），前端「主动值守」大屏 7×24 值守——扫描容器日志/实例化流水线/多模计算任务告警并经 LLM 归类（容器日志/流水线/多模三类分色），实时采集系统资源（CPU/内存/磁盘/网络 IO，读取 Linux `/proc` + `df`），每 5 分钟主动推送健康建议（按用户可开关）；「交互式本体建模」与本体智能体隔离（独立技能/长期记忆卷 + 记忆命名空间 `watch` 隔离）；值守主会话 200 条超量自动归档历史快照 + 向上滚动游标渐进加载，防长会话状态无界累积 OOM
  - **🛡️ 容器/作业告警监控**：新增 monitor 模块（`ContainerLogScanService` 扫描容器日志 + `ContainerLogAlertAiService` LLM 归类 + `JobAlertScanService` 作业告警 + `SystemResourceService` 系统资源 + `MonitorAlertService` 告警确认），告警播报去重、历史告警抽屉、容器/作业告警聚合
  - **⚡ 日程任务服务端执行**：`AgentScheduleTaskExecutor` 服务端执行引擎（4 线程池并行 + DB 原子认领防重入，跨实例并发安全），独立于前端浏览器，按 `next_run` 调用本体智能体非流式接口执行任务并回写结果/下次执行时间，结果主动推送 webhook，支撑「对外接口管理日程 + 结果推送外部调用方」
  - **🗄️ Polaris relational-jdbc 持久化**：Polaris 元数据从 in-memory 改 relational-jdbc 落盘到独立 polaris 库（重启不再丢 catalog），RSA 签名密钥持久化到 `polaris_keys` 卷（重启不重生成、token 不失效），新增 `init-polaris.sh` 三件套（建库 + RSA 密钥生成 + admin-tool bootstrap realm）幂等初始化，部署导出随包分发三件套
  - **⚡ 本体智能体 chat 性能优化**：ReasoningService 查询/推理路径重构优化；文件计数轻量接口（`/file-uploads/count` 排除决策归档/系统备份/AI生成文件），前端 dots 走计数接口避免拉全量文件
  - **🕐 全平台时间戳统一北京时间**：时间戳一律 naive 北京时间，LLM 日期注入防幻觉，历史 UTC 数据经迁移标记一次性 +8h（同事务防重装累加，启动探测 + restore.sh 校验 + ALLOW_TZ_DRIFT 兜底）
  - **🔧 chat 体验**：支持停止生成按钮中断 LLM 生成；修复休眠后 chat 重连失效（房间清理后 active_chats 陈旧守卫早退不重建 PersonaManager）；前端临时会话落库
  - **🔧 技能按用户隔离与自演进合流**：技能按用户隔离，自演进技能合流登记回「非结构化数据管理」，同名冲突检测改后端判定、删除权限区分本人/共享技能
  - **🔧 TTL 落盘一致性修复**：对象类型/关联类型增删改后同步落盘，修正头部替换与合并逻辑
  - **⚡ 部署导出 fail-fast**：deploy-export.sh 自建镜像校验 fail-fast，Polaris 持久化三件套随包分发与自动初始化
- 近期更新（2026-10 上旬）：
  - **🆕 本体智能体分层记忆（滚动摘要/事实萃取/用户画像/长期记忆）**：回合结束后异步折叠滚动摘要（超长会话不再只丢旧消息）、萃取结构化事实（实体/决策/待办/偏好）、聚合用户画像（稳定偏好 + 常用本体计数 + 冲突备查），跨会话长期记忆经 embedding 向量检索召回注入提示词；四层记忆全部 Redis 持久化（TTL 按天可配：历史 7 / 摘要 7 / 事实 30 / 画像 90 / 长期 90），Redis 不可用降级纯内存并 30s 自愈重连；新增 `/hermes/profile` 查看/编辑/删除画像接口与前端「我的画像」弹窗，删除会话联动清理画像溯源与跨会话片段；`litellm.aembedding` 兼容层接入模型供应商 OpenAI 兼容 `/embeddings`，embedding 模型可显式指定（`agent.chat.memory.embedding-model`）或自动识别
  - **🛡️ 租户/本体实例名唯一约束**：租户名全局唯一、本体实例名租户内唯一，入参 trim + 应用层 exists 检查 + 前端提交防抖 + DB 唯一约束兜底（V81 清理存量重复后补约束），GlobalExceptionHandler 补 DataIntegrityViolation 409
  - **⚡ 任务取消与断线续跑**：bridge 标记 active_task_id + cancel_check 排队即取消，`/cancel` 可安全 kill 运行中的 bridge；流式首帧回传 session_id，前端 F5 刷新后回退会话历史恢复断线跑完的回复，修复组件卸载后结果未落盘
  - **🔧 Redis 持久化可配置并下发**：新增 AOF/RDB 配置项（`redis.persistence.appendonly/appendfsync/save`），`RedisPersistenceConfigurer` 保存后经 redis-cli `CONFIG SET/REWRITE` 下发并落盘 `/data/redis.conf`，compose 改 redis.conf 启动
  - **🔧 模型能力标签重构**：capabilities 统一 JSON 字符串存取（TEXT 列），能力收敛为 qa_reasoning / code_generation / embedding，embedding 模型不进默认对话模型候选
  - **⚡ 构建链路优化**：server 主构建上下文瘦身（rmlmapper 191MB / rdfizer-wheels 67MB 移出，改 compose additional_contexts 命名上下文挂载）；Maven 增量编译（target/ 走 cache mount 只重编改动文件）；deps 镜像改 go-offline+resolve+generate-sources 抓闭包（弃 package 全量编译）；构建前只清理悬空镜像、不再 builder prune 清层缓存
  - **🔧 arm64 部署与镜像源**：公共镜像改 buildx 按平台拉取 + 多镜像源按序回退（daocloud 首选）防交叉污染；notebook Node.js 改 npmmirror tarball（直连 deb.nodesource 被 reset）
  - **🔧 其它**：决策归档默认开启并删除后翻页刷新；前端多选搜索（showSearch/optionFilterProp）；notebook git 接口中文 ensure_ascii=False；max_turns 默认 4→5
- 近期更新（2026-09 下旬）：
  - **🆕 TDB2 多租户拆分**：三员组存储从单库拆为每租户独立 Dataset（`storage/tdb2/{tenantId}/`），新增 Tdb2TenantManager（每租户单写队列 + 多读，杜绝跨线程 begin/end 事务错乱）与 Tdb2TenantMigration（旧库一次性幂等拆分）；ReasoningService 全部读写入口带 tenantId，getDataset/inWrite/submitWrite 统一走租户管理器；建租户即建 dataset、删租户 dropTenant 整目录删除（替代原逐图删除，大图极慢）；DecisionService / Provenance / MCP / Query / KnowledgeUpdate / SHACL 等全链路调用点同步按租户解析
  - **🆕 TDB2 离线压缩整理（compact）**：新增 tdb2compact 模块（子进程 `tdb2.tdbcompact` 离线回收死三元组 + 每日定时调度 + 手动触发/状态/进度接口），pom 引入 jena-cmds 依赖；V76 迁移新增 `tdb2.compact.enabled` / `tdb2.compact.schedule-time` 配置（执行时间支持逗号分隔配置多个时间点，每天各触发一次）；前端系统配置页接入实时进度面板（进度条 + 运行日志 + 轮询），压缩期间 TDB2 请求短暂排队、备份进行中自动跳过
  - **🛡️ SPARQL 查询护栏**：服务端兜底注入 LIMIT（`sparql.query.max-results` 默认 10 万）与超时（`sparql.query.timeout-ms` 默认 30s），避免无 LIMIT 宽查询全量物化打满内存；新增数据集级全局查询接口（union default graph，跨本体实例查询）
  - **🛡️ 超大实例库 SHACL 跳过守卫**：实例库超 `shacl.instance.max-validate-triples`（默认 100 万）直接跳过在线校验（Jena SHACL 整图物化进堆会 OOM），结果透出 `skipped/skippedReason` 前端告警展示；加载管线 Step5 新增 SHACL 校验开关 + 同步/异步模式
  - **⚡ 备份大库一致性加固**：打包前先离线 compact 回收死三元组并合并 journal，目录拷贝夹在「静默 → compact → 拷贝 → 放行」同一窗口内，消除 resume 后用户写入重开 Dataset 导致 .jrnl/data 快照不一致；空间预检计入 TDB2 体积 + 打包中持续查剩余空间、每 256MB 报进度、SSE 超时提到 6 小时；V75 迁移新增 `tdb2.write.batch-size` 流式写入批大小配置
  - **⚡ 部署包导出提速**：deploy-export.sh 用 pigz 多核压缩（回退 gzip）、压缩/校验/哈希改在 Linux /tmp 完成避免 9P 写读回大文件慢、校验只验 gzip CRC（pigz -t 并行）不再 tar -tzf 全量解压、最后一次性顺序拷贝回输出目录，README 加 sha256 校验步骤
  - **🔧 JWT 过期日志降噪**：令牌过期从 ERROR 降为 WARN 并只打印过期时间点，避免过期 token 并发请求刷屏被误判为服务故障；删除租户去 @Transactional 防拿 TDB2 写锁期间吊住 PG 连接打满连接池
- 近期更新（2026-09 中旬）：
  - **🔧 技能自演进同步登记回「非结构化数据管理」**：Hermes `skill_manage` 自演进（create 新增 / patch·edit 修改）产出的技能，会话结束后除同步 MinIO `agent-skills/{name}/` 外，补登记 `tm_file_upload` 记录并自动补建目录，使自演进技能与网页上传技能一样出现在「非结构化数据管理 → agent-skills」目录树（修复此前自演进技能只写 MinIO、UI 目录树不可见的问题）
  - **🆕 双引擎实例生成（SDM-RDFizer + RMLMapper）**：Step3 实例生成引擎可选 **SDM-RDFizer**（默认，索引 + 并行 join，大表/多 join 场景生成更快）或 **RMLMapper**（Java 单线程），同一份 RML 映射规则双引擎通用；`pipeline.sdmrdfizer.command`（默认 `python3 -m rdfizer`）可配，Docker 构建自动安装 rdfizer + pyodbc/psycopg2/pandas 依赖（安装失败不阻断，RMLMapper 不受影响）
  - **🆕 join 字段配对检测与疑似配错回传**：RML 规则生成时对对象属性 join 做三项检测——自引用不同列名告警、值域匹配率检测（<5% 判疑似配错 / <50% 提示偏低）、join 规模预警（两表行数乘积 ≥ 1 亿提示可能 OOM/极慢），结果经日志回传 Step3 界面，指引用户回 Step2 修正「目标匹配列」；RML 映射文件补齐 xsd/rdf/rdfs/owl 前缀声明（rdflib 严格解析器兼容）
  - **⚡ RMLMapper 子进程堆内存可配置化**：`pipeline.rmlmapper.heap`（默认 4g，原 1g）修复大表/多 join 实例化任务 OOM；server 容器内存上限 3072M→16384M、JVM Xmx 2048m→4096m 配套上调，`PIPELINE_RMLMAPPER_HEAP` / `PIPELINE_RMLMAPPER_CONCURRENCY` / `PIPELINE_RMLMAPPER_TIMEOUT` 均环境变量可配
  - **🔧 SWRL 恒假/恒真死规则落库前清理**：清理恒假自比较（`swrlb:notEqual`/`lessThan`/`greaterThan`）与恒真自比较（`swrlb:equal`/`lessThanOrEqual`/`greaterThanOrEqual`，同变量自比较）死规则；TTL 层兜底删除含恒假自比较的 `swrl:Imp`，覆盖 LLM 原始 TTL 直接落库路径；新增 SWRL 校验：Head 变量须在 Body 绑定（DL-safe）、同变量自比较反模式告警
  - **🔧 LLM 接口 URL 归一化兼容 Responses 端点**：统一去掉 `/responses`、`/chat/completions` 接口后缀归一到 OpenAI 兼容 base URL，用户粘贴 Responses 端点也能正常走 Chat Completions 协议（覆盖 agent compat/hermes/inference/query、mcp、multimodal、notebook 及 server 各调用点）
  - **🔧 本体提取提示词降级纪律**：无法用 SWRL 表达时 `swrlRule` 置空保留 `description`、禁写死规则，避免生成误导性规则
  - **🔧 前端列表统一排序**：数据浏览/元数据工作台/结构化数据/表关系工作台/非结构化数据等页面的列表、树节点、表格统一按名称字母序排序（作业类仍按创建时间倒序），保证展示稳定有序
  - **🔧 部署增强**：docker arm64 部署改经 docker.1ms.run 镜像源 buildx 拉取（规避 containerd 平台参数失效）、子网 172.30→172.31 避冲突；部署导出脚本移除 build 配置块与 python base/maven deps 构建前置服务及其 depends_on 引用；部署指南补充 Docker Compose 单二进制离线安装方式
- 近期更新（2026-09 上旬）：
  - **🔧 实例化流水线 RML/TTL 引擎 Java 化**：实例化流水线的 RML 映射生成、TTL 解析与 IRI 修正、字面量转义、逆属性声明等核心逻辑从 Python `pipeline.py` 平移为 Java 工具类（`instantiation/util` 下 RmlEngineUtils / RmlRuleGenerator / TtlIriCorrector / TtlPostProcessor，纯函数可单测），集成 `rmlmapper.jar`；流水线中间产物 TTL 由文件目录承载改为 DB 字段承载（V67 迁移新增 `original_ttl` / `uploaded_ttl`，对应原 original.ttl / uploaded.ttl / merged.ttl），实例化全链路摆脱对 Agent 服务依赖
  - **🔧 文件转 Markdown / 本体建模 LLM 下沉后端**：AI 文件转 Markdown 的 4 种模式（标准/本体抽取/图本体/SQL 生成）由 Java 后端 FileUploadController 直连 LLM 实现（SSE 流式），系统 Prompt 模板统一由 `resources/prompts/` 资源文件承载（file-to-ontology-md / file-to-onto-sql / file-to-onto-template / ontology-extraction），前端按 mode 拉取默认提示词并支持自定义覆盖；OntologyController 新增默认本体提取 prompt 从资源加载
  - **🔧 SWRL AI 生成/解释去 Agent 化**：SWRL 生成（generate-swrl）与自然语言解释（explain-swrl）由 Java RuleController 直连 LLM 实现（原 `/agent/generate-swrl` → `/api/v1/rules/generate-swrl`），前端规则页改走后端端点，统一去 Agent 服务化
  - **🗑️ 清理 Agent 旧流水线**：删除 ontomind-agent 的 Build Agent（agents/ Init→Plan→Execute→Verify）、orchestrator/、build_tasks.py、pipeline.py 及 knowledge 服务（knowledge_main.py、Dockerfile.knowledge / Dockerfile.legacy），Agent 精简为 Hermes 对话 + KBQA + A2A + 技能 + 文件管理
  - **🔧 会话多轮上下文持久化**：Hermes 会话历史镜像到 Redis（7 天 TTL，重启不丢，Redis 不可用静默降级纯内存）；A2A 按 context_id 维护多轮上下文（最多 4 轮、assistant 长回答截断）；conversation_history 透传 AIAgent 恢复多轮对话；支持 MEMORY.md / USER.md 持久记忆
  - **🔧 表关系版本快照修复**：最新版本实时反映领域关系总数（含手动关系），历史版本从不可变 YAML 快照重建，新增 `GET /{versionId}/relationships` 端点，修复手动关系被快照丢失与 relationshipsCount 漂移
  - **🔧 备份恢复 TDB2 文件锁释放**：恢复 TDB2 时先关闭本进程 Jena Dataset 释放文件锁，回拷后重开，避免 Windows 下文件占用导致恢复失败
  - **✅ 新增 TTL 后处理单测**：TtlPostProcessorTest 覆盖 TTL 后处理纯函数；TtlSyntaxFixer 语法修复增强；推理字面量小数→整数取整防御 Pellet 词法违规
- 近期更新（2026-08 下旬）：
  - **🆕 SHACL 约束校验全链路**：新增 `shacl` 模块（形状库 + 校验引擎 + 违规看板），引入 Jena SHACL 依赖（与现有 Jena 同源同版本）；Markdown 提取阶段 LLM 自动输出 `shaclConstraints`（数值区间/枚举/长度/必填/正则/数据类型），后端 `ShaclShapeGenerator` 确定性派生结构性约束 + 合并业务约束，闭合「Markdown → 本体 → 实例化 → 校验」端到端链路；一致性检查新增 SHACL 模式校验层；MCP 新增 `shacl_validate` 工具；前端新增「SHACL 约束校验」页面；V65 迁移新增 `tm_shacl_shape` / `tm_shacl_violation` 表
  - **🆕 实例化多数据源支持**：`tm_instantiation_task` 新增 `datasource_ids` 字段（V66 迁移，保留 `datasource_id` 兼容旧客户端），新增多数据源聚合接口合并各数据源表并分配全局唯一 `tableKey`（表名/全限定名/数据源ID 三级消歧）；前端 Step1 支持跨数据源选表、表名带 schema 前缀、数据源标签展示
  - **⚡ 数据源发现性能优化**：JDBC 整库发现（discoverTables）与表元数据增加 TTL 缓存（避免 getDataSourceInfo 反复全量扫描）；Oracle 改走 ALL_* 视图按 owner 直查命中索引（规避 "%" 模式全库扫描）；keyset 分页增加预取行数（1000）+ 查询超时（120s）；过滤 LOB 大对象列避免传输与内存膨胀
  - **🆕 Agent 长回答 Word 文档优化**：回答阈值 20000→5000 字符即自动生成 Word 供下载（移除前端截断）；本次会话生成的 Excel/CSV 内容以内嵌表格写入 Word 附录，正文「下载 Excel 文件」引用自动移除；Docker 构建改用 `UV_LINK_MODE=copy` 修复 cache mount 下硬链接断裂导致包文件 0 字节的问题
  - **🆕 备份存储 MinIO 化 + 存量自动迁移**：备份产物改为组件级对象（database.sql / redis.rdb / storage/ / tdb2/ + manifest.json 清单）直写 MinIO `backup/{backupId}/` 前缀（`backup.storage.type` 可切回 local）；启动时 `BackupZipToMinioMigrationRunner` 把历史 LOCAL 备份 zip 幂等迁移到 `backup/legacy/`（上传后大小校验、本地保留兜底、单条失败下次启动自动续迁），并登记到「非结构化数据管理」新增的「系统备份」目录（`BackupFolderInitializer`）；备份下载按 storage_type 分流（本地文件 / MinIO 单对象 / 分组件前缀打包）；V63 迁移新增 storage_type/storage_path 字段
  - **🆕 Chat 工作区文件持久化 + 删除联动**：Notebook Persona 把 chat 内核工作目录设为「AI生成文件」子目录（复用内核时执行前临时 chdir），相对路径生成的文件落共享卷；ontomind-mcp 新增 `chat_syncer` 后台循环把 `/notebooks/{username}/AI生成文件/` 增量同步到 MinIO `AI生成文件/{username}/` 并登记回「非结构化数据管理」；文件管理器删除 chat 文件时 server 回调 mcp 删除本地副本闭环删除语义；`.chat` 文件预览改为 JSON 主路径 + Y-Doc 二进制兜底
  - **🔧 实例化 RMLMapper 字面量转义**：`_sanitize_rml_literal` 把字面量中连续 `^^`（如描述里的代码片段 / 分隔线）拆成空格分隔的单个 `^`，绕过 RMLMapper 8.x 用 `str.contains("^^")` 误判类型化字面量导致的 `Invalid Literal` 报错（实例生成失败根因）
  - **⚡ 大 TTL 加载与预览性能优化**：`ReasoningService` 改为流式解析 TTL 直接写入 TDB2（不再构造内存 Model，整数→小数兜底下沉到 sink 逐条处理）；实例化 TTL 预览/加载改 DB 优先（避免 23MB 的 Agent HTTP round-trip，RestTemplate 补连接/读取超时）；`TtlSyntaxFixer` 合并 XSD 类型与中文 IRI 的正则为单遍匹配（O(n²)→O(n)），>8MB TTL 跳过空白行压缩；Step4 预览分页 50000→2000 行
  - **🔧 基础设施韧性**：`RateLimitFilter` 新增 `skip-internal`（无 X-Real-IP 的内部直连请求不参与 IP 限流，避免 Agent/MCP/Notebook 批量 fan-out 误触 429）；`OxiRSConfig` keepAliveTimeout 120s→660s（规避长 forwardChain 期间单线程 tokio 无法应答 keepalive 导致的误判断连）；OxiRS 构建镜像 Rust 1.89→1.95
  - **📚 部署文档**：`部署指南.md` / `部署指南-arm64.md` 明确 Docker Engine ≥ 20.10（推荐 24.0+）+ Compose V2 插件要求，`deploy.sh` 检测 `docker compose version` 不满足直接报错退出
- 近期更新（2026-08 下旬）：
  - **🆕 Oracle 数据源全链路支持**：ojdbc8 19.25 驱动接入，数据源表单新增 Oracle 选项与 SID/服务名连接开关；元数据探测、表结构/主外键/列查询自动适配 Oracle 无 catalog 特性（schema 即用户名，置空 catalog 避免列出 SYS/SYSTEM 海量系统表）；连接后开启 remarksReporting 读取表列注释；数据导入补充 Oracle 类型映射（boolean→NUMBER(1) 绑定 1/0、string→VARCHAR2、无 BOOLEAN 列）；分页/采样用 ROWNUM 双层子查询兼容 11g（不支持 OFFSET/FETCH）
  - **🔧 OPC 文件兼容性修复**：DocxSafeOpener 改用 ZipSecureFile（读中央目录）兼容 WPS/流式工具生成的 data descriptor 流式 ZIP，重写为标准本地头（正确的 size/crc）规避 JDK 9+ ZipInputStream 的 invalid entry size 报错，顺带修复 core.xml 缺失 xsi:type 属性
  - **🔧 Notebook Git 面板增强**：新增 GitLab 品牌图标、操作结果独立展示区；status 支持按子目录过滤路径；分支名改用 symbolic-ref 修复 unborn 分支 master 到 main 从未生效；绑定前自动清理旧模型遗留的嵌套 .git 目录；log 增加涉及文件列表
  - **🔧 关系发现对话框校验**：模型与版本改为必填，未选择模型或版本为空时禁用开始按钮并给出提示
  - **🔧 实例生成日志区域复用**：日志渲染逻辑抽取复用，失败阶段保留执行日志便于定位，RDF实例文案统一为 RDF文件
  - **🆕 决策审计与 PROV-O 溯源**：决策作为一等节点，PostgreSQL 元数据 + TDB2 PROV-O 命名图双存储；5 类决策（QUERY/UPDATE/INFER/ACTION/TOOL）；任务流程跟踪（一次运行 = 一个 taskId，每次工具调用 = 一个步骤决策）；PROV-O 溯源图（G6）+ 相似决策检索；MinIO 冷存储归档（`decision.audit.retention-days` 默认 30 天，自动 + 手工触发），归档对象挂到「非结构化数据管理」`/决策归档` 文件夹并防误删
  - **🆕 chat 知识更新写图能力**：`KnowledgeUpdateService` + 多模 LangGraph `update` 节点，从对话直接提取结构化事实写入 TDB2 并触发增量推理，同步上报决策审计
  - **🆕 Notebook Git 同步**：`GitRepoBinding` 实体与 CRUD（token AES 加密），jupyter-server 服务端扩展（`ontomind_git`：clone/pull/commit/push）+ JupyterLab 前端扩展（按钮+弹窗），支持目录已绑定检测与 origin 一致性校验
  - **🆕 MCP 工具查询参数后台可配置**：新增系统配置模块（`tm_system_config` 表 + `SystemConfigService` + 「系统管理 → MCP 工具配置」页面），`sparql_query` 返回行数/单元格截断、`get_individuals` 上限、`entity_full_profile` 关联实体上限等可后台实时调整
  - **🆕 MCP 只读工具短 TTL 缓存**：`mcp.cache.ttl-seconds`（默认 60s，0 禁用），避免智能体同任务内重复执行相同查询
  - **🆕 外部 MCP 并行调用与探测**：`tm_mcp_server` 新增 `parallel_tool_calls` 开关（V57 迁移），外部 MCP 工具并行调用 + 拉取时自动探测
  - **🆕 技能 MinIO 持久化 + 双向同步**：技能文件持久化到 MinIO 并与「非结构化数据管理」双向同步，启动自动恢复兜底（`AgentSkillsFolderInitializer` 建目录 + 幂等登记）
  - **🔧 本体 TTL 主键/映射增强**：本体 TTL 主键识别与映射增强，提升实例化与本体管理的准确性
  - **🔧 SOP→SKILL 生成提示词优化**：核心动作强制执行 + 触发条件放宽，修复技能核心动作未执行、SKILL.md `description` 字段被正则破坏、本体实例名→ID 解析失败导致技能查询空结果
- 近期更新（2026-08）：
  - **🆕 Hermes 智能体升级 + 生成文件 MinIO 持久化**：Hermes 0.18.2 → 0.20.2，MCP SDK 1.x → 2.0.0（MCP 2026-07-28 无状态协议，httpx → httpx2）；Agent 对话生成文件真实落盘后持久化到 MinIO（agent-chat 前缀）并登记回非结构化数据管理；新增「文件必须真实落盘」系统指令消除生成文件幻觉
  - **🔐 模型供应商认证方式**：新增 `auth_scheme`（BEARER / RAW），支持私有化部署模型不带 Bearer 前缀的 Authorization 头（V54 迁移）
  - **🆕 对外服务 API Token**：本体智能体对外服务账号级 API Token（SHA-256 哈希校验 + AES 加密存储，V53 迁移），Agent 侧 JWT + API Token 双重鉴权
  - **🔧 Skill 二进制文件支持**：二进制文件 Base64 编码存储 + 下载还原，避免数据库 TEXT 列拒绝 NUL 字节
  - **🔧 本体库绑定改为实例名**：SOP/Skill/Agent 从 `ontologyId` 切换为 `ontology_name`（本体实例名）绑定，Agent 自动解析实例名 → instanceId
  - **🔧 基础设施升级**：Apache Jena 4.10 → 5.6.0（适配 `Query.getQueryType()` → `queryType()` API 变更，补齐 commons-lang3 3.19.0 / commons-codec 1.19.0）；Spring Boot 3.2.5 → 3.5.9（springdoc 2.5.0 → 2.8.13）；移除内嵌 Fuseki（`FUSEKI_EMBEDDED_ENABLED` 默认关闭，SPARQL 改由 Jena ARQ 进程内直接对 TDB2 执行）；补齐 Flyway PostgreSQL 依赖（Flyway 10+ 模块拆分）
  - **🆕 外部 MCP 服务管理**：「系统管理 → MCP 服务」新增「外部 MCP 服务」Tab，第三方 MCP 服务注册表（name / type http\|sse / url / headersJson / enabled），CRUD + 启停 + 连接测试 + 查看工具；ontomind-agent 拉取启用服务合并进 Hermes `config.yaml` 的 `mcp_servers`；服务端最小 MCP 客户端升级双协议自动协商（2026-07-28 现代 `server/discover` + 2024-11-05 旧版 `initialize`）
  - **🗄️ 文件存储全量迁移 MinIO**：本地盘文件存储全部迁移至 MinIO（`LocalToMinioMigrationRunner` + `docker/migrate-local-to-minio.sh`），MinIO 成为全平台统一 S3 兼容对象存储
  - **🔧 数据接入修复**：修复 Doris / Hive / ClickHouse 导入数据与元数据访问问题（类型映射 + DDL 生成适配）；新增 `InternalServiceAuthFilter` 内部服务鉴权；修复 skill 下载与 trace 跟踪问题
  - **🆕 A2A (Agent-to-Agent) 多智能体协同协议**：实现 openJiuwen 兼容的 Agent-to-Agent 协议，支持跨系统多智能体协同访问平台知识库
    - **Agent Card 动态发布**：MCP 工具 + 磁盘技能 + 内置智能体三源合并，选择性发布 Skill 白名单和实例化库
    - **JSON-RPC 2.0 完整路由**：tasks/send / tasks/sendSubscribe / tasks/resubscribe / tasks/get / tasks/list / tasks/cancel
    - **SSE StreamManager 流管理**：连接池管理、断线重连（resubscribe）、超时清理（1h 无活动）、任务状态追踪
    - **实例化库发布**：Agent Card 新增 instanceBases 字段，对外发布已完成实例化加载的本体知识库，支持选择性发布
    - **前端可视化管理**：A2A 服务管理页面（服务启停、身份配置、Skill 白名单勾选、实例库发布管理、远程 Agent 发现）
    - **安全认证**：Bearer Token / API Key / OAuth 2.0 多方案支持
  - **🆕 StreamManager 前端流管理器**：模块级单例流管理，SSE 流状态提升到 React 组件树之外，SPA 页面切换不中断、切回立即恢复、页面刷新恢复，已集成到三大知识服务页面（Agent 问答 / KBQA / 多模问答）
  - **🆕 多表关系发现**：catalog_get_table_relationships MCP Tool + TableRelationshipWorkbench 页面，PK/FK 主外键关系 + 业务逻辑关联自动发现，Notebook Persona 集成生成跨表 JOIN/merge 代码，本体提取注入表关系 YAML 提升关系属性准确率，discoveryExecutor 专用线程池
  - **🆕 SKILL 本体库绑定**：SKILL 生成全链路传递 ontologyId/ontologyName，SkillMarkdownNormalizer 增强（列表项空格修复、license 值修复、换行符统一、推理前缀裁剪增强），前端 SOP 卡片显示关联本体库 Tag
  - **🆕 SWRL 规则提取三阶段强化**：阶段0 扫描 MD 盘点所有制度文档逐文档统计规则数 → 阶段1 逐文档提取规则每完成一个文档汇报进度 → 阶段2 汇总校验输出 JSON，swrlRule 支持简化格式（后端自动展开完整 SWRL），去重防碰撞规则（常量值必须包含业务区分信息），导入时校验同本体下版本号唯一性
  - **🆕 元数据 PK/FK 增强**：JDBC 元数据提取主键（PK）和外键（FK）关系，增强 Polaris Catalog 表结构元数据
  - **🔧 MCP 启动韧性增强**：Polaris 不可用时自动降级到 Server REST API，MCP 注册失败缓存，端口迁移至 17387 统一入口
  - **🔧 DNS 动态解析**：Nginx 变量 proxy_pass + Docker DNS resolver，解决 agent 容器重启后 502 问题
  - **🔧 推理类型验证扩展**：覆盖完整 OWL2 48 类型映射
  - **🔧 多值字段支持**：RML 管道新增 isMultiValued / valueSeparator / customSeparator / collectionType 字段，支持 rdf:List 链表 TTL 生成，多值列展平预处理
  - **🔧 健壮性改进**：GlobalExceptionHandler 新增 415/405/400 中文友好异常提示；SPARQL 端点支持 instanceId/ontologyId/graphUri/taskId 智能解析；hermes.py asyncio.Lock 防并发初始化
- 近期更新（2026-07）：
  - **🔐 安全加固**：RateLimitFilter 全局限流（按 IP + 定时清理）；JWT 默认密钥启动检测；用户名/邮箱大小写不敏感认证（防变体绕过）；公开注册禁止 ADMIN 角色；路径穿越防护（符号链接检测 + Zip Slip 校验）；SQL 注入纵深防御（表名校验覆盖全部 DDL/DML）；异常信息脱敏返回 errorId；API Key 列表/详情接口排除密钥
  - **🗑️ 批量删除（8 模块）**：用户/备份/数据源/文件上传/知识库/模型供应商/模型配置/MCP API Key 全部支持批量删除；统一 RBAC 权限 + 事务保护
  - **🔍 非结构化数据文件搜索**：面包屑区域新增搜索框，支持文件夹名 + 文件名实时过滤
  - **⚡ 性能优化**：DataImport 事务拆分（长耗时文件解析不占连接池）；追加模式列解析移至事务外；testConnection 免费 HTTP HEAD 探活；McpApiKey 批量删除 N+1→2 查询
  - **🔧 配置增强**：HikariCP 全部参数环境变量化；Docker 全部端口环境变量可配；MinIO/JWT 凭证外部化
- 近期更新（2026-06 下旬）：
  - **🆕 多模数据处理引擎（Polaris + Jupyter AI + Ray）**：全新独立模块「多模数据处理」，填补「数据接入」与「本体构建」之间的数据探索与预处理空白
    - **Apache Polaris 统一元数据管理**：自动部署零配置，PolarisAutoSync 引擎启动时全量扫描平台资产（数据源表/本体/知识库）并注册到 Polaris Catalog；增量变更秒级同步（ontomind-server 实时通知 + 30 分钟兜底定时扫描）；对标 Databricks Unity Catalog 的 RBAC 权限隔离（5 角色→Polaris ACL）、资产标签分类（PII/domain/owner）、列级元数据增强（JDBC REMARKS + PII 标签），AI 编码时自动感知数据敏感级别
    - **ontomind-mcp 公共 MCP Server**：自建独立服务（Port 8101），6 个标准 MCP 工具（catalog_list_namespaces / catalog_list_tables / catalog_get_table_schema / catalog_get_table_relationships / catalog_get_ontology_context / catalog_search），聚合全平台数据资产上下文，Polaris 不可用时自动降级到 ontomind-server REST API
    - **Jupyter AI 交互式 Notebook**：JupyterLab 嵌入前端 + Jupyter AI v3 + OntoMind Unified Persona（6 个 MCP function call），AI 编码辅助（NL→Python/SQL/SPARQL 代码生成 + Schema-aware 上下文 + Cell 变量依赖感知），3 种魔法 Cell（%%sql/%%sparql/Python），模型选择复用平台 LLM 配置，JupyterHub JWT 认证
    - **Ray 异构计算引擎**：Ray Data 驱动的计算任务管理（Job CRUD + Cron 定时调度 + 手动触发 + 进度追踪 + 日志管理），单机 Ray 模式
  - **🆕 文件数据导入（Excel/CSV → DB）**：AI 自动类型推断（扫描前 200 列智能推断 BIGINT/NUMERIC/DATE/TIMESTAMP/BOOLEAN/TEXT）+ 空值检测 + 分批写入（1000 行/批）+ 新建表/追加双模式 + 取消支持 + 多 Sheet 支持
  - **🆕 本体 Action 管理**：业务需求 → LLM 生成 SOP → 专家审核 → LLM 生成 Skill → 下载部署 Agent 全生命周期管理，SOP 状态机（DRAFT→REVIEW→APPROVED→PUBLISHED），技能自动上传 Hermes CLI
  - **实例化增强**：选择部分表映射能力增强准确率；互逆对象属性自动声明（inverseOf）；Skill 生成保存提示词增强
  - **结构化数据预览增强**：数据预览数量从默认调整到 1000 条；PG 备注信息（REMARKS）显示
  - **知识更新增强**：实体解析优化、属性 IRI 标准化、旧值自动覆盖与显式删除
- 近期更新（2026-06 上旬）：
  - **KBQA Schema 驱动拓扑图展开**：新增强大的 SchemaGraphExplorer 基于对象属性拓扑图自动展开查询范围——标识属性重叠检测（identityOverlaps，如 StationMonthly/StationDaily 共享 station_name）→ 互补查询而非渐进放宽 → 1-hop 对象属性链展开 → BFS 遍历（5 层防护）。从根源上消除 LLM 主观判断类间关系导致的类遗漏问题，将"查哪些类"从概率性 LLM 决策转为确定性图遍历
  - **SSE 流式安全过滤**：多模服务按节点过滤 SSE 流（只暴露 synthesize 节点输出，屏蔽内部节点过程）；Agent 端 4 类推理链泄露剥离（GLM 编号式章节 / DeepSeek 自我指涉 / V4 Flash 口语化推理 / V4 Pro prompt 泄露），Banner 和装饰行自动过滤
  - **SPARQL 生成质量优化**：每类选取 2-3 个最有价值属性、CONTAINS 模糊匹配、OPTIONAL 多属性绑定；后处理管线（系统前缀剥离 → 禁止属性剔除 → label 修正 → DISTINCT 注入）；3 次重试 + 智能提取；schema 元数据诊断日志
  - **知识查询深度增强**：KBQA 回答从表面数据罗列升级为关系驱动的因果分析 + 经验判断 + 关联溯源，利用本体关系链追溯根本原因而非仅给出数值
  - **规则推理增强赋值能力**：完善规则推理对计算/聚合/条件赋值等场景的支持，增强本体知识查询 chat 返回深度
  - **本体提取质量强化**：Prompt 重构（反过度分析/SWRL 标准模式库/TTL 结构输出铁律/拼音→英文命名/文档参考来源标记）；TtlSyntaxFixer 兼容 `var:` 前缀 SWRL 变量、自动检测前缀类型
  - **属性管理 + MCP 工具完善**：对象类型/关系类型属性面板增强；MCP 工具输入输出标准化；TDB2 数据标注（✅⚠️）用于 LLM 区分有/无实例属性
  - **非结构化文件在线编辑**：文档管理模块支持文件在线编辑保存；流水线实例化 Step4 合成 TTL 在线编辑能力增强
  - **实例化流水线增强**：Step1 主键检测从表级细化为列级；外键字段兼容；保存 TTL 后同步 Agent 端预览；数据预览实时刷新
  - **前端体验优化**：全链路中文标签增强；链路拓扑图可视化优化；知识问答服务交互改进
  - **Docker 性能优化**：镜像体积优化（消除 build-cache COPY 层残留、排除 oxirs-src/target 构建上下文）；增量编译缓存持久化；knowledge 服务精简依赖移除 langgraph/langchain/celery（~350MB）；多模服务 PyTorch 从 CUDA 版切换到 CPU-only（~2.5GB→~200MB）

---

## License

Apache License 2.0 
