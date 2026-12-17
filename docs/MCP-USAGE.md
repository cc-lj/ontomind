# MCP Server 使用指南

本文档介绍如何配置和使用 OntoMind MCP Server，让 Hermes 等智能体访问本体知识库。

## 概述

MCP (Model Context Protocol) 是一个标准化的协议，用于 AI 智能体与外部工具/数据源的交互。OntoMind MCP Server 提供了对本体知识库的访问能力。

## 架构

```
┌─────────────────┐      MCP Protocol       ┌─────────────────────┐
│  Hermes 智能体   │ ◄──────────────────────► │  OntoMind MCP Server │
│  (MCP Client)   │      HTTP / SSE          │  (MCP Server)        │
└─────────────────┘                           └──────────┬──────────┘
                                                         │
                                                         ▼
                                              ┌─────────────────────┐
                                              │  Jena TDB2 Store    │
                                              │  (本体知识库)        │
                                              └─────────────────────┘
```

## 服务器配置

### application.yml 配置

```yaml
# MCP Server 配置
mcp:
  server:
    name: ontomind-knowledge-base
    version: 1.0.0
    description: OntoMind 本体知识库 MCP Server
    protocol-version: 2024-11-05

  # 安全配置（可选）
  security:
    enabled: false          # 是否启用 API Key 认证
    api-key: ""             # API Key（启用认证时必须设置）
    header-name: X-API-Key  # API Key Header 名称
    allowed-origins:
      - "*"

  # 工具配置
  tools:
    sparql-enabled: true    # 是否启用 SPARQL 查询
    sparql-max-limit: 1000  # SPARQL 结果最大限制
    query-timeout-ms: 30000 # 查询超时时间
    disabled-tools: []      # 禁用的工具列表
```

### 启用认证

生产环境建议启用 API Key 认证：

```yaml
mcp:
  security:
    enabled: true
    api-key: ${MCP_API_KEY:your-secure-api-key}
    header-name: X-API-Key
```

## API 端点

| 端点 | 方法 | 描述 |
|------|------|------|
| `/mcp/initialize` | POST | 初始化握手 |
| `/mcp/ping` | GET | 连接检查 |
| `/mcp/health` | GET | 健康状态 |
| `/mcp/tools/list` | GET | 列出可用工具 |
| `/mcp/tools/call` | POST | 调用工具 |
| `/mcp/tools/call-stream` | POST | 流式工具调用 (SSE) |
| `/mcp/resources/list` | GET | 列出可用资源 |
| `/mcp/resources/read` | GET/POST | 读取资源内容 |

## 可用工具

### 1. sparql_query

执行 SPARQL 查询。

**参数**:
- `instance_id` (可选，优先): 本体实例 ID
- `ontology_id` (可选): 本体 ID（`instance_id` 与 `ontology_id` 至少提供一个）
- `query` (必填): SPARQL 查询语句
- `limit` (可选): 结果数量限制，默认 5000，最大 100000（可在后台「MCP服务 → 查询参数」调整）

**示例**:
```json
{
  "name": "sparql_query",
  "arguments": {
    "ontology_id": "1",
    "query": "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10",
    "limit": 10
  }
}
```

### 2. get_ontology_schema

获取本体的类和属性列表。

**参数**:
- `ontology_id` (必填): 本体 ID

### 3. search_concepts

搜索本体中的概念。

**参数**:
- `ontology_id` (必填): 本体 ID
- `keyword` (必填): 搜索关键词
- `limit` (可选): 结果数量限制

### 4. get_class_hierarchy

获取类的层次结构。

**参数**:
- `ontology_id` (必填): 本体 ID
- `class_iri` (必填): 类的 IRI

### 5. get_property_info

获取属性的详细信息。

**参数**:
- `ontology_id` (必填): 本体 ID
- `property_iri` (必填): 属性的 IRI

### 6. list_ontologies

列出所有已加载的本体。

**参数**: 无

### 7. get_individuals

获取类的实例列表。

**参数**:
- `ontology_id` (必填): 本体 ID
- `class_iri` (必填): 类的 IRI
- `offset` (可选): 偏移量，默认 0
- `limit` (可选): 结果数量，默认 20

### 8. get_individual_details

获取实例的详细信息。

**参数**:
- `ontology_id` (必填): 本体 ID
- `individual_iri` (必填): 实例的 IRI

### 9. get_statistics

获取本体的统计信息。

**参数**:
- `ontology_id` (必填): 本体 ID

### 10. entity_full_profile

获取实体的完整画像，一次调用聚合该实体的基本信息及所有关联维度详情（线索、产品、项目、评分、触达等），替代多次串行 SPARQL 查询。查询具体实体时优先使用。

**参数**:
- `ontology_id` (必填): 本体 ID
- `entity_name` (必填): 实体名称（如「云创科技」），支持部分匹配

### 11. knowledge_update

向本体知识库写入/更新知识。需提供结构化事实列表 `facts`，每项含 `subjectIri`、`predicateIri`、`objectValue`（及可选的 `objectType`、`subjectClassIri` 等）。可先用 `get_ontology_schema` 获取类/属性 IRI。

**参数**:
- `instance_id` (可选，优先): 本体实例 ID
- `ontology_id` (可选): 本体 ID（`instance_id` 与 `ontology_id` 至少提供一个）
- `facts` (必填): 结构化事实数组
- `mode` (可选): `apply`（默认，校验+写入）或 `validate`（仅校验）
- `instruction` (可选): 用户的原始更新指令（用于决策审计溯源）

### 12. shacl_validate

对本体实例数据执行 SHACL 约束校验。根据本体实例命名图（graphUri）已配置的 SHACL 形状校验实例命名图，返回不符合约束的条目（错误/警告）。

**参数**:
- `instance_id` (可选，优先): 本体实例 ID（`instance_id` 与 `ontology_id` 至少提供一个）
- `ontology_id` (可选): 本体 ID（`instance_id` 优先）

**语义**:
- 形状来源：优先取该实例命名图专属形状，无则回退到该实例所属本体的派生合同（Markdown 提取闭环自动生成）。
- 未配置形状 → 返回「无约束可校验」；形状 TTL 非法 → 返回「形状非法，需先在后台修正」；实例库过大 → 返回「已跳过在线校验」。
- 校验通过 → 返回「SHACL 校验通过（无违规）」；未通过 → 返回错误/警告计数 + 逐条违规表（焦点节点 / 路径 / 严重度 / 消息）。

**示例**:
```json
{
  "name": "shacl_validate",
  "arguments": {
    "instance_id": "42"
  }
}
```

### 13. ontology_overview

快速获取本体的整体概况：三元组总数、类/对象属性/数据属性/实例数量、Top 类名（含每类实例数）及数据属性样例。走加载时预聚合，超大库也不超时。统计类问题（如"各类有多少实例""哪些类最多"）优先用本工具，替代手写 COUNT/DISTINCT/GROUP BY 的 SPARQL。

**参数**:
- `ontology_id` (必填): 本体 ID

## Hermes 配置

### 方式一：配置文件

在 Hermes 配置目录创建或编辑配置文件：

**位置**: `~/.hermes/config.yaml` 或项目配置

```yaml
mcp_servers:
  ontomind-kb:
    type: http
    url: http://localhost:17387/mcp
    description: "OntoMind 本体知识库"
    headers:
      Content-Type: application/json
      # 启用认证时添加：
      # X-API-Key: your-api-key
```

### 方式二：环境变量

```bash
export HERMES_MCP_SERVER_ONTOMIND_URL=http://localhost:17387/mcp
export HERMES_MCP_SERVER_ONTOMIND_API_KEY=your-api-key
```

### 方式三：启动参数

```bash
hermes --mcp-server ontomind-kb,http://localhost:17387/mcp
```

## 安装 Hermes Skill

将技能目录复制到 Hermes skills 目录：

```bash
# 创建技能目录
mkdir -p ~/.hermes/skills/ontomind-kb

# 复制 SKILL.md
cp docs/hermes-skill/ontomind-kb/SKILL.md ~/.hermes/skills/ontomind-kb/
```

## 测试 MCP Server

### 使用 curl 测试

```bash
# 初始化
curl -X POST http://localhost:17387/mcp/initialize \
  -H "Content-Type: application/json" \
  -d '{"protocolVersion": "2024-11-05", "clientInfo": {"name": "test", "version": "1.0"}}'

# 健康检查
curl http://localhost:17387/mcp/health

# 列出工具
curl http://localhost:17387/mcp/tools/list

# 列出本体
curl -X POST http://localhost:17387/mcp/tools/call \
  -H "Content-Type: application/json" \
  -d '{"name": "list_ontologies", "arguments": {}}'

# SPARQL 查询
curl -X POST http://localhost:17387/mcp/tools/call \
  -H "Content-Type: application/json" \
  -d '{
    "name": "sparql_query",
    "arguments": {
      "ontology_id": "1",
      "query": "SELECT * WHERE { ?s a <http://www.w3.org/2002/07/owl#Class> } LIMIT 5"
    }
  }'
```

### 启用认证时测试

```bash
curl -X POST http://localhost:17387/mcp/tools/call \
  -H "Content-Type: application/json" \
  -H "X-API-Key: your-api-key" \
  -d '{"name": "list_ontologies", "arguments": {}}'
```

## 常见问题

### Q: 本体未加载

**错误**: `本体未加载: xxx`

**解决**: 确保本体已通过 OntoMind 管理界面导入并加载到 TDB2。

### Q: SPARQL 查询返回空结果

**可能原因**:
1. 本体中确实没有匹配的数据
2. SPARQL 语法错误
3. IRI 前缀未正确使用

**解决**:
1. 使用 `get_ontology_schema` 查看本体结构
2. 检查 SPARQL 语法
3. 使用完整 IRI 或确保前缀正确

### Q: 连接超时

**解决**:
1. 检查 OntoMind Server 是否运行
2. 检查网络连接和防火墙设置
3. 增加超时时间配置

### Q: 认证失败

**错误**: `Unauthorized`

**解决**:
1. 检查 API Key 是否正确
2. 检查 Header 名称是否匹配（默认 `X-API-Key`）
3. 确认 MCP 安全配置已启用

## 性能优化建议

1. **使用 limit 限制结果数量**: 避免查询返回过多数据
2. **合理使用 SPARQL**: 复杂查询可能导致性能问题
3. **缓存本体结构**: 频繁使用时可以缓存 schema 结果
4. **分页获取实例**: 大量实例时使用 offset/limit 分页

## 安全建议

1. **生产环境启用认证**: 设置强 API Key
2. **限制 CORS 来源**: 不要使用 `*`，指定允许的来源
3. **使用 HTTPS**: 生产环境使用 SSL/TLS
4. **定期轮换 API Key**: 保持密钥安全

## 版本兼容性

| MCP 协议版本 | 支持状态 |
|-------------|---------|
| 2024-11-05 | ✅ 支持 |
| 2024-10-07 | ⚠️ 部分支持 |
| 更早版本 | ❌ 不支持 |

## 更新日志

### v1.0.0 (2024-01)
- 初始版本
- 支持 12 个核心工具
- 支持 API Key 认证
- 支持 SSE 流式响应
