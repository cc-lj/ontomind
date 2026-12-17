# OntoMind Notebook API 详情说明

> Notebook 代码生成 / 代码测试对外服务 API。使用**独立**的 `ontonbots_` token，与本体智能体的登录 token 是两套、互不通用。
> BaseUrl：`http://{内网地址}:17386/ontomind`

---

## 〇、认证前置（务必先读，避免踩坑）

Notebook token 不能凭空拿，**必须先用登录 token 换取**，链路如下：

1. 先 `POST /api/v1/auth/login`（账号密码）→ 拿到登录 token；
2. 用登录 token 调 `POST /api/v1/notebook/api-tokens`（请求头 `Authorization: Bearer <登录 token>`）→ 返回 `fullToken`（`ontonb_` 前缀）；
3. 后续 `/agent/notebook/chat` 等接口用 `Authorization: Bearer <ontonb_ fullToken>`（用登录 token 也可）。

> ⚠️ `ontonb_` token 与本体智能体的登录 token / `ontoagent_` token 均不通用，不要混用。

---

## 一、通用响应格式

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| code | 请求状态码 | 200 |
| message | 请求结果详细信息 | 操作成功 |
| data | 参照各接口关于 data 的说明 | |
| timestamp | 响应时间点 | 2026-09-28T13:11:45 |

---

## 二、Notebook Token 管理

### 2.1 创建 Token

**`POST /api/v1/notebook/api-tokens`**

描述：生成新的 Notebook API Token（返回一次性完整 Token，仅此一次可见）。

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | **登录 token**（先 login 拿到） | Bearer <token> |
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
| enabled | token 是否启用 | true |
| username | 用户名 | admin |
| createdAt | 创建时间 | |
| updatedAt | 更新时间 | |
| fullToken | 完整 Notebook token（后续接口用这个值） | ontonb_14e3800f009b665268414006a69358c116516dd8506e8056826965df9d1d1e8e |

### 2.2 列出 Token

**`GET /api/v1/notebook/api-tokens?page=0&size=10`**

Header：`Authorization: Bearer <登录 token>`。

Response `data`：分页对象（content / totalElements 等），content 每个元素同 2.1 的 data（不含 fullToken）。

### 2.3 启用 / 停用 Token

**`PUT /api/v1/notebook/api-tokens/{id}/toggle`**

Header：`Authorization: Bearer <登录 token>`。

### 2.4 删除 Token

**`DELETE /api/v1/notebook/api-tokens/{id}`**

Header：`Authorization: Bearer <登录 token>`。

### 2.5 查看完整 Token（复制用）

**`GET /api/v1/notebook/api-tokens/{id}/reveal`**

Header：`Authorization: Bearer <登录 token>`。

Response `data`：`{ "fullToken": "<完整 token>" }`。

---

## 三、状态查询

**`GET /agent/notebook/status`**

描述：检查 Notebook Chat 服务状态。

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | notebook token（或登录 token） | Bearer <notebook token> |

Response `data`：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| status | notebook chat 服务状态 | ok |
| service | 服务名称 | ontomind-notebook-external |
| jupyterhub | JupyterHub API 地址 | |
| token_configured | JupyterHub 服务 token 是否已配置 | true |

---

## 四、代码生成 / 测试（非流式）

**`POST /agent/notebook/chat`**

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | notebook token（或登录 token） | Bearer <notebook token> |
| Content-Type | 是 | 数据格式 | application/json |

Request：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| message | 是 | 代码生成 / 代码测试 / 代码执行 的提示词（含系统要求） | 需要实现的规则："配电变压器的额定容量不能为空"，要求：查询 doris 实现规则，最终以 json 格式显示…… |
| notebook_id | 否 | notebook 作业 id，用于文件落地目录 | |
| history | 否 | 交互历史列表（多轮） | [{"role":"user","content":"查询设备"},{"role":"assistant","content":"已生成的代码：..."}] |

Response `data`：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| reply | 本轮最终输出结果（字符串） | |
| events | 本轮代码生成 ReAct 调用记录，仅需解析最后一个响应内容 | [{"type":"message","body":"..."}] |

`events` 元素结构：

| 参数名 | 参数说明 |
|---|---|
| type | 响应内容类型，默认 message |
| body | ReAct 调用响应内容，含需解析的代码 json 体 |

`body` 内解析出的 json 体：

| 参数名 | 参数说明 | 取值样例 |
|---|---|---|
| rule | 规则内容（原始用户规则输入） | 校验设备的投运日期 |
| class | 规则对应的设备类别 | 配电变压器 |
| property | 规则校验的属性 | rate_capacity |
| rule_id | 由后端生成 | RULE_EQ_002 |
| rule_version | 由后端生成 | 20260826_V1 |
| rule_code | 生成的规则代码 | import os / def main(data_num): ... |

---

## 五、代码生成 / 测试（流式）

**`POST /agent/notebook/chat/stream`**

Header：

| 参数名 | 是否必选 | 参数说明 | 取值样例 |
|---|---|---|---|
| Authorization | 是 | notebook token（或登录 token） | Bearer <notebook token> |
| Content-Type | 是 | 数据格式（⚠️ 请求体是 JSON，填 application/json） | application/json |

Request：同 4（message / notebook_id / history）。

Response：NDJSON 流（`Content-Type: application/x-ndjson`），每行一个事件：

| 参数名 | 参数说明 |
|---|---|
| type | message：分析过程 / done：分析结果 |
| body | type=message 时存在，ReAct 调用响应内容（含代码 json 体） |
| reply | type=done 时存在，最终分析结果（含代码 json 体） |

> `body` / `reply` 内解析出的 json 体同第四节（rule / class / property / rule_id / rule_version / rule_code）。

---

## 六、Git 接口（可选）

Notebook 侧还提供代码文件的 git 管理接口（同一套 `ontonb_` token 鉴权）：

| 接口 | 用途 |
|---|---|
| `GET /agent/notebook/git/config` | 查询 git 配置 |
| `POST /agent/notebook/git/init` | 初始化 git 仓库 |
| `GET /agent/notebook/git/tree` | 文件树 |
| `GET /agent/notebook/git/status` | 变更状态 |
| `POST /agent/notebook/git/pull` | 拉取 |
| `POST /agent/notebook/git/push` | 推送 |

Header 统一：`Authorization: Bearer <notebook token>`。

---

