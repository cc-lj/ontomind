# OntoMind 本体智能体 API 详情说明

> BaseUrl：`http://{内网地址}:17386/ontomind`（所有接口统一带 `/ontomind` 前缀）。

---

## 〇、认证前置（务必先读，避免踩坑）

1. **所有接口统一走「登录 token」**：先调用 `POST /api/v1/auth/login`（账号密码）拿到 token，后续所有请求都在请求头带 `Authorization: Bearer <token>`。
2. **⚠️ 不要用 `ontoagent_` 开头的「对外 API token」**：它只对 `/agent/hermes/...` 问数类接口有效，对 `/api/v1/chat-sessions` 等会话/列表接口无效（会返回 401）。对外对接请一律使用登录 token。
3. **⚠️ `model` 参数必须填「模型管理」里实际配置的 modelId**：文档示例值 `deepseek-v4-pro` 仅作示意，不保证在目标环境存在。可用取值见下方「模型列表」接口，填 `models[].modelId`。
4. 除 `POST /api/v1/auth/login` 和健康检查外，其余接口均需携带登录 token。

---

## 一、通用响应格式

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| code | 请求状态码 | 200 |
| message | 请求结果详细信息 | 操作成功 |
| data | 参照各接口关于 data 的说明 | |
| timestamp | 响应时间点 | 2026-09-28T13:11:45 |

---

## 二、状态查询

**`GET /api/v1/health`**

描述：检查 OntoMind 后台基本服务是否正常。

响应 `data`：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| status | 服务启动状态 | UP |
| timestamp | 检查时间点 | 2026-09-28T13:11:45 |
| service | 被检查服务名 | OntoMind |
| version | 软件版本 | 1.0.0 |
| message | 健康检查结论 | 运行正常 |

---

## 三、获取 Token

**`POST /api/v1/auth/login`**

描述：授予用户使用 OntoMind 权限。**这是所有后续接口的前置步骤。**

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Content-Type | 是 | 数据格式 | application/json |

Request：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| username | 是 | 用户名，需在 OntoMind 界面注册 | |
| password | 是 | 用户密码，需在 OntoMind 界面注册 | |

Response `data`：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| token | 授权 token（后续所有接口的 `Authorization: Bearer <token>` 用这个值） | |
| username | 用户名 | |
| role | 用户角色 | admin：管理员 / operator：操作员 / viewer：只读权限 |
| tenantId | 租户 ID，默认均为 "default" | 550e8400-e29b-41d4-a716-446655440000 |

---

## 四、会话管理

### 4.1 创建会话

**`POST /api/v1/chat-sessions`**

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | 授权 token | Bearer <token> |
| Content-Type | 是 | 数据格式 | application/json |

Request：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| chatType | 是 | 固定值：hermes | hermes |
| title | 是 | 会话名称 | 新会话 |
| configJson | 否 | 会话配置 json 字符串，含 sessionId 和本体实例 id 列表；默认 null，sessionId 可由请求方自建（UUID 格式） | {"hermesSessionId": null, "ontologyId": "UUID1,UUID2"} |

Response `data`：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| id | 会话 id，后续用作 session_id | 550e8400-e29b-41d4-a716-446655440000 |
| username | 会话所属用户名 | admin |
| title | 会话名称 | 查询Doris信息 |
| chatType | 固定值：hermes | hermes |
| configJson | 会话配置 json 字符串 | |
| createdAt | 会话创建时间 | |
| updatedAt | 会话更新时间 | |

### 4.2 会话列表 【本次新增】

**`GET /api/v1/chat-sessions?chatType=hermes`**

描述：获取当前用户该类型的全部会话列表，用于展示历史会话。

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | 授权 token（登录 token） | Bearer <token> |

Query：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| chatType | 是 | 会话类型 | hermes |

Response `data`：会话数组，每个元素同「4.1 创建会话」的 `data` 结构（id / username / title / chatType / configJson / createdAt / updatedAt）。

### 4.3 更新会话

**`PUT /api/v1/chat-sessions/{session_id}`**

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | 授权 token | Bearer <token> |
| Content-Type | 是 | 数据格式 | application/json |

Request：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| session_id | 是 | 会话 ID（路径参数） | f4ad7f3a-2e8d-4a01-a1ce-493e0524db4a |
| title | 否 | 会话名称 | 查询Doris信息 |
| configJson | 否 | 会话配置 json 字符串 | |

### 4.4 删除会话

**`DELETE /api/v1/chat-sessions/{session_id}`**

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | 授权 token | Bearer <token> |

Request：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| session_id | 是 | 会话 ID（路径参数） | f4ad7f3a-2e8d-4a01-a1ce-493e0524db4a |

### 4.5 获取历史会话记录

> 自动记录：调用下方「8.1 流式接口 / 8.2 非流式接口」时，**把 4.1 创建会话返回的 `id` 作为 `session_id` 传入**，后端会在每轮问答结束后自动把「用户问题 + 智能体回答」写入该会话；本接口即可读取到历史消息（同一会话归属人校验）。

**`GET /api/v1/chat-sessions/{session_id}/messages`**

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | 授权 token | Bearer <token> |

Request：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| session_id | 是 | 会话 ID（路径参数） | f4ad7f3a-2e8d-4a01-a1ce-493e0524db4a |

Response `data`：消息数组，每个元素结构：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| id | 消息 id | |
| sessionId | 所属会话 id | |
| role | 消息角色 | user / assistant |
| content | 消息内容 | |
| metadataJson | 字符串，解析后是 ReAct 调用列表（含 thinkingContent / traceEvents） | |
| createdAt | 消息创建时间 | 2026-09-28T13:11:45 |

> ⚠️ 字段名为 `createdAt`（不是 `createAt`）；`metadataJson` 解析后的 ReAct 结构见下方「Hermes 流式接口」的 traceEvents 说明。

---

## 五、模型列表 【本次新增】

**`GET /api/v1/model-providers`**（或 `GET /api/v1/model-providers/active` 只取启用的）

描述：获取可用 LLM 供应商及模型列表，供前端选择模型，避免写死模型 ID。

Header：无需鉴权。

Response `data`：供应商数组，每个元素含 `id / name / type / status / models`，其中 `models[]` 的 `modelId` 即问数接口 `model` 参数的可填值。

> `model` 参数填 `models[].modelId`，务必与实际「模型管理」配置一致。

---

## 六、本体实例列表（`ontology_names` 的可选值）【本次新增】

**`GET /api/v1/instantiation/pipeline/tasks?size=10000`**

描述：获取已加载的本体实例，用于确定问数参数 `ontology_names` 的可选值。

Header：无需鉴权。

Query：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| size | 否 | 返回条数上限 | 10000 |

Response `data`：任务/实例数组，**只取 `status=loaded` 的项**，用其 `instanceName`（或 `tenantName / instanceName`）、`instanceId`、`instanceGraphUri`。

`ontology_names` 支持三种写法：
1. 实例名 `instanceName`（如「云创科技」）；
2. `租户名 / 实例名`（如「某租户 / 云创科技」，`/` 两侧空格无所谓）；
3. 直接传 `instanceId` 或 graphUri（UUID / IRI）。

---

## 六·附、虚拟库列表（`datasource_names` / `mcp_server_names` 的可选值）【本次新增】

### 数据库列表

**`GET /api/v1/datasources`**

描述：获取平台已注册的数据源（关系型数据库），用于确定问数参数 `datasource_names` 的可选值。

Header：`Authorization: Bearer <token>`（登录 token）。

Query：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| tenantId | 否 | 租户 ID | default |
| page | 否 | 页码（从 0 开始） | 0 |
| size | 否 | 每页条数 | 1000 |

Response `data`：数据源数组，每个元素含 `name`（即 `datasource_names` 的可填值）、`id`、`type`（jdbc/rest/mq）、`configJson`（内含 `dbType`，如 doris/mysql/postgresql，密码已脱敏）。

### 外部 MCP 列表

**`GET /api/v1/mcp/servers/available`**

描述：获取启用中且当前用户有权限访问的外部 MCP 服务，用于确定问数参数 `mcp_server_names` 的可选值。**只有在此列表中的服务才能被勾选挂载进上下文**（未激活/无权限的不返回）。

Header：`Authorization: Bearer <token>`（登录 token）。

Response `data`：服务数组，每个元素含 `name`（即 `mcp_server_names` 的可填值）、`id`、`type`（http/sse）、`schemaLoad`（eager/lazy）。不返回 URL / headersJson 等密钥字段。

> 语义：外部 MCP 服务需先在平台「MCP 服务管理」启用（激活），激活后才出现在本列表；只有经 `mcp_server_names` 勾选后才会挂载进 Hermes 上下文，未勾选的即便已激活也不加载。

---

## 七、技能列表（`skills` 的可选值）【本次新增】

**`GET /agent/hermes/skills`**

描述：获取 Hermes 技能列表（合并 CLI 已装技能 + MCP 工具 + 磁盘技能，按用户隔离）。

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | 授权 token（登录 token 或对外 API token 均可） | Bearer <token> |

Response `data`：技能数组，每个元素的 `name` 字段即问数参数 `skills` 的可填值。

| 字段 | 说明 |
|---|---|
| name | 技能标识，即问数参数 `skills` 的可填值 |
| category | 技能分类（用户上传技能取 SKILL.md 的 category，缺省为「其他」） |
| source | 来源：`builtin`（共享/内置）、`user`（当前用户上传）、`mcp_server`、`hub-installed`、`local` 等 |
| description | 技能描述 |
| updated_at | SKILL.md 修改时间（北京时间 ISO 字符串），仅磁盘技能有值，用于「最新上传优先」排序 |

---

## 八、Hermes 对话

### 8.1 流式接口

**`POST /agent/hermes/chat/stream`**

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | 授权 token | Bearer <token> |
| Content-Type | 是 | 数据格式 | application/json |

Request：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| message | 是 | 用户问题 + 系统内置提示词 | 用户问题：有多少台变压器？…… |
| model | 是 | 模型 ID，必须与「模型管理」配置一致（见「模型列表」接口） | deepseek-chat |
| ontology_names | 否 | 本体实例名列表（见「本体实例列表」接口） | ["某租户/云创科技"] |
| session_id | 否 | 多轮会话标识（不传则新建会话）。**要能通过 4.5 读到历史消息，这里必须传 4.1 创建会话返回的 `id`** | 2026-09-28-12e81e2b92c9 |
| skills | 否 | 技能列表（见「技能列表」接口） | ["data-item-validation_v1_0_0"] |
| datasource_names | 否 | 本会话勾选的数据库（数据源**名称**）列表，见「数据库列表」接口。**空数组=显式不查库（仅收口到勾选的库）**；不传=不收口（保持旧行为，可查全部已注册数据源） | ["云创生产库"] |
| mcp_server_names | 否 | 本会话勾选的外部 MCP 服务**名称**列表，见「外部 MCP 列表」接口。**空数组=不挂载任何外部 MCP（精准控制上下文）**；不传=挂载全部启用中的外部 MCP（旧行为） | ["doris-mcp"] |

Response Header：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| X-Task-Id | 本轮对话任务 id（用于取消接口） | 4cc6dacf-30cf-47e9-a067-1bf4905c07f2 |
| Content-Type | 响应数据格式 | application/x-ndjson |

Response：NDJSON 流，每行一个事件，核心字段：

| 参数名 | 参数说明 |
|---|---|
| type | trace：调用过程 / content：LLM 结果 / done：结束 |
| event | type=trace 时存在，ReAct 调用详情 |
| content | type=content 时存在，本轮最终输出（**完整正文，无截断**）；type=done 时同样携带，值与 content 事件一致，供只读 done 的调用方兜底 |
| session_id | type=done 时存在，会话 id |
| task_id | type=done 时存在，任务 id |

> ⚠️ **取完整正文以 `type=content` 事件的 `content` 字段为准**（`done.content` 与其一致，仅作兜底）。正文以**单行 NDJSON** 返回，调用方须逐行累加读取、勿对单行长度设上限（如 `bufio.Scanner` 默认 64KB、`readline(size)`、固定缓冲等），否则长回答会被截断。

traceEvents 元素结构（`metadataJson` 与流式 event 通用）：

| 参数名 | 参数说明 |
|---|---|
| eventId | 本次 ReAct Id |
| parentId | 父 ReAct Id（trace_tool 中为 trace_tool_group 的 eventId） |
| eventType | 调用类型：trace_orchestrate_step_start / trace_llm_invoke_start / trace_tool_group / trace_tool / trace_llm_output_start |
| timestamp | 调用时间戳 |
| depth | 调用深度（trace_tool 一般为 1，其余为 0） |
| name | 调用名称（一般指工具名） |
| status | 调用结果（success 等） |
| data | 工具调用输入提示词与输出结果 |
| inputData | 输入提示词 |
| outputData | 输出结果 |
| message | 结果前 120 字符 |
| durationMs | 耗时 |
| collapsible / collapsed | UI 折叠标记 |
| category | 对象类型：tool / llm / orchestrate |

> ⚠️ 字段命名混用（`eventId/parentId/eventType` 驼峰，与 `inputData/outputData/durationMs` 一致为驼峰），历史版本可能存在 `event_id/parent_id/event_type` 下划线写法，以实际返回为准。

### 8.2 非流式接口

**`POST /agent/hermes/chat`**

Header 与 Request 同 8.1。

Response `data`：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| reply | 本轮对话最终输出结果 | |
| session_id | 本轮对话归属的会话 id | 2026-09-28-12e81e2b92c9 |

### 8.3 取消对话

**`POST /agent/hermes/cancel/{task_id}`**

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | 授权 token | Bearer <token> |
| Content-Type | 是 | 数据格式 | application/json |

Request：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| task_id | 是 | 本轮对话任务 id（取自流式响应的 `X-Task-Id`） | 4cc6dacf-30cf-47e9-a067-1bf4905c07f2 |

Response `data`：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| ok | 是否取消成功 | true |
| message | 取消成功提示 | 任务已取消 |
| task_id | 任务 id | 4cc6dacf-30cf-47e9-a067-1bf4905c07f2 |

---

## 九、Notebook 代码生成（可选，独立 token）

说明：Notebook 相关接口使用**独立**的 `ontonb_` token，与本体智能体的登录 token 是两套、互不通用，仅代码生成/测试场景使用。

### 9.0 认证前置（同样先 login）

Notebook token 不能凭空拿，**必须先用登录 token 换取**，链路如下：

1. 先 `POST /api/v1/auth/login`（账号密码）→ 拿到登录 token；
2. 用登录 token 调 `POST /api/v1/notebook/api-tokens`（请求头 `Authorization: Bearer <登录 token>`）→ 返回 `fullToken`（`ontonb_` 前缀）；
3. 后续 `/agent/notebook/chat` 等接口用 `Authorization: Bearer <ontonb_ fullToken>`（或用登录 token 也可）。

### 9.1 创建 Notebook token

**`POST /api/v1/notebook/api-tokens`**

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | 登录 token（先 login 拿到的） | Bearer <token> |
| Content-Type | 是 | 数据格式 | application/json |

Request：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| name | 是 | token 名称 | 自定义 |

Response `data`：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| id | token id | UUID |
| name | token 名称 | 自定义 |
| keyPrefix | fullToken 前缀 | ontonb_14e3800… |
| enabled | 是否启用 | true |
| username | 用户名 | admin |
| createdAt / updatedAt | 创建/更新时间 | |
| fullToken | 完整 Notebook token（后续接口用这个值） | ontonb_14e3800f… |

### 9.2 其余 Notebook 接口

- `POST /agent/notebook/chat`（非流式代码生成/测试）
- `POST /agent/notebook/chat/stream`（流式代码生成/测试）
- `GET /agent/notebook/status`（查询状态）

Header 用 `Authorization: Bearer <notebook token>`（`ontonb_` 前缀，或登录 token 也可）。

---