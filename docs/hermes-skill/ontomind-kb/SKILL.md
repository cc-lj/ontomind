---
name: ontomind-kb
description: 访问 OntoMind 本体知识库，执行 SPARQL 查询、获取本体结构、搜索概念、查看实例详情
version: 1.1.0
author: OntoMind Team
tags: [知识库, SPARQL, 本体, 语义查询]
---

# OntoMind 本体知识库技能

通过 MCP (Model Context Protocol) 连接到 OntoMind Server，提供知识检索和语义查询能力。

---

## ★★★ 工具选择决策树（收到请求后必须首先执行）★★★

**这是最重要的规则，优先于所有其他说明。调用任何工具之前，先按以下逻辑判断该用哪个工具：**

```
用户问题
  │
  ├─ 包含具体实体名称（公司名/人名/产品名/项目名），
  │  且问题是"查详情/看情况/有什么信息/有哪些关联"等围绕该实体的查询
  │  → 🏆 entity_full_profile（首选，17s 全覆盖）
  │
  ├─ 涉及条件筛选/比较/排序/聚合/统计，或没有具体实体名
  │  例："营收>5亿的企业""对比A和B""Top 10""各园区统计""有哪些高企"
  │  → 📊 sparql_query（手写 SPARQL，配合表列映射完成筛选/聚合/排序）
  │
  ├─ 明显是探索本体结构（"有哪些类""属性含义""类之间的关系"）
  │  → 📐 search_concepts / describe_class / get_class_hierarchy / get_ontology_schema
  │
  ├─ 查看某个类/指标的完整字段与元数据（业务含义/计算逻辑/口径/单位等）
  │  → 📐 describe_class（一次返回，勿用 sparql_query 扫全部属性）
  │
  ├─ 询问规则（"系统有哪些规则""有哪些SWRL规则""规则列表""业务规则"）
  │  → 📐 get_ontology_schema（返回含SWRL规则列表的完整本体结构）
  │  → 如仍需查询业务规则(DB)，用 sparql_query 或说明平台前端查看
  │
  ├─ 要求删除规则（"删除规则XX""删掉XX规则""移除XX规则"）
  │  → 🗑️ delete_swrl_rule（先 get_ontology_schema 拿到规则的完整 IRI，再删除）
  │
  └─ 闲聊或完全无关
     → 💬 直接回答
```

### 快速判断口诀

| 看到这些特征 | 工具选择 |
|-------------|---------|
| "查XX公司" "XX的情况" "XX的信息" "XX有哪些产品/项目" | `entity_full_profile` |
| "哪些企业..." "对比..." "最多/最少..." "平均..." "统计..." | `sparql_query` |
| "有哪些类" "XX属性是什么" "本体结构" | 概念探索工具（search_concepts / describe_class / get_ontology_schema） |
| "有哪些规则" "规则列表" "SWRL规则" "系统有什么规则" | `get_ontology_schema` |
| "删除规则XX" "删掉XX规则" "移除XX规则" | `delete_swrl_rule` |
| "帮我推荐..." "有什么营销机会"（需要跨实体推理） | `sparql_query` |

### ⚠️ 常见误判纠正

- "查XX公司有哪些营销机会" → 营销机会通常是该实体的关联数据，`entity_full_profile` 递归展开会自然覆盖，**优先用 entity_full_profile**
- "有哪些值得关注的营销机会" → 没有指定实体，需要条件筛选/排序 → `sparql_query`
- **"系统有哪些规则" → 用户询问的是知识库中的 SWRL 规则/业务规则，不是系统操作规则。必须先调用 `get_ontology_schema` 查询本体结构（含SWRL规则列表），再告知用户规则详情。禁止直接回答"系统有语言规则、工具使用规则等"操作规则。**

---

## 可用工具

### 1. `entity_full_profile` - 实体完整画像（🏆 单实体查询首选）

**当你明确知道要查哪个实体时，这是首选工具。** 一次调用获取实体的全部属性和所有关联维度，递归展开深度 5 跳。

```
entity_full_profile(ontology_id="<本体ID>", entity_name="实体名称")
```

**参数**：
- `ontology_id`（必填）：本体 ID
- `entity_name`（必填）：实体名称，支持部分匹配。如"云创科技""ICBC10001"

**返回内容**：基本信息（表格） + 所有关联维度递归展开（线索/产品/项目/评分/触达/IPO/招投标等），无需再逐维度查询。

**核心优势**：
- 数据驱动全覆盖，不依赖 LLM 判断"该查哪些维度"，不会遗漏
- 一次 SPARQL 聚合查询，典型耗时 < 20s
- 替代 3~6 次串行查询，总时间从 60s+ 降至 17s

**适用场景**：
- "查一下云创科技" "XX公司的详细情况" "XX产品有哪些信息"
- "XX公司有哪些营销机会/关联企业/项目"（关联数据自动展开）
- 任何以具体实体名为锚点的信息查询

**不适用场景**：
- 没有具体实体名的条件查询（如"营收>5亿的企业"）→ 用 `sparql_query`
- 需要跨实体比较/聚合/排序 → 用 `sparql_query`

### 2. 复杂查询（条件筛选/比较/聚合/排序）→ 用 `sparql_query`

**复杂查询按此思路手写 SPARQL**（具体表名/列名以上文注入的表列映射为准）：

- **条件筛选**："天河区有哪些国家级高新技术企业" / "日均金融资产 > 5000万的企业" → SELECT 目标类实例，WHERE 中用 FILTER 匹配条件字段
- **跨实体比较**："对比云创科技和智云数据的 IPO 进展" → 一次查两个实体的相关字段，或分别查后对比
- **聚合统计**："各园区的企业数量和平均营收" / "各类产品的融资总额" → COUNT / AVG / SUM + GROUP BY
- **排序 Top-N**："营销评分最高的 10 家企业" → ORDER BY DESC + LIMIT N
- **多跳推理**："和 A 有共同供应商的企业有哪些" → 沿对象属性多跳关联
- **开放式探索**："有哪些值得关注的 IPO 企业"（没有具体实体名） → 条件筛选 + 排序取前 N

**不适用 `sparql_query`、改用 `entity_full_profile` 的场景**：
- "查XX公司的详情/信息/情况" → `entity_full_profile`（更快更全）
- "XX有哪些营销机会/关联企业" → `entity_full_profile`（递归展开覆盖）

### 3. `list_ontologies` - 列出本体

查看知识库中所有已加载的本体：

```
list_ontologies()
```

### 4. `get_ontology_schema` - 获取完整本体结构（含SWRL规则）

获取指定本体的类、属性和**SWRL规则**列表：

```
get_ontology_schema(ontology_id="<本体ID>")
```

**返回内容**：按咨询范围返回元数据——默认返回类列表 + 属性按定义域类计数汇总 + **SWRL 规则列表**，不一次性展开全部属性明细（避免大本体返回几十万字符）。

**参数**：
- `class="类 IRI 或 标签关键字"`：只返回该类及其属性明细；
- `keyword="关键字"`：按标签/注释/IRI 过滤类、属性、规则（不区分大小写）；
- `include_properties=true`：显式展开属性明细（仅无 class/keyword 时有效，受 `mcp.schema.max-properties` 默认 200 上限约束）；
- `include_rules=false`：不返回 SWRL 规则。

查看某类具体字段首选 `describe_class(ontology_id, class, keyword=...)`（可传 keyword 按字段名/注释过滤）。

**特别说明**：当用户询问"有哪些规则""规则列表""系统有什么规则"时，优先使用此工具——它会一并返回 SWRL 规则的名称和描述。

### 4.5 `describe_class` - 紧凑类/指标详情

查看某个类（概念/指标）的标签、描述和全部属性（含 `<类IRI>__xxx` 形式的指标字典属性，如业务含义/计算逻辑/统计口径/单位/频率等）：

```
describe_class(ontology_id="<本体ID>", class="类的 IRI 或 标签关键字", keyword="可选：只返回名称/注释含该关键字的属性")
```

**优先于**用 `sparql_query` 扫 `<类> ?p ?o` 全属性；了解字段/口径时一次调用即可。

### 5. `sparql_query` - SPARQL 查询

执行 SPARQL 查询语句（**仅当前述工具均不适用时使用**）：

```
sparql_query(ontology_id="<本体ID>", query="SPARQL 查询语句")
```

示例 SPARQL：
```sparql
PREFIX owl: <http://www.w3.org/2002/07/owl#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
SELECT DISTINCT ?product ?label ?price WHERE {
  ?product a :Product .
  ?product rdfs:label ?label .
  ?product :hasPrice ?price .
}
LIMIT 20
```

### 6. `search_concepts` - 搜索概念

按关键词搜索本体中的**类（概念）**，不搜索实例个体：

```
search_concepts(ontology_id="<本体ID>", keyword="关键词")
```

⚠️ **注意**：此工具搜索类/概念（优先 `owl:Class`，对未显式声明 `owl:Class` 的类/指标有兜底匹配），不搜索实例个体。搜"云创科技"等实体名会返回空，应使用 `entity_full_profile` 或 `sparql_query`。

### 7. `get_class_hierarchy` - 类层次结构

获取指定类的父类和子类：

```
get_class_hierarchy(ontology_id="<本体ID>", class_iri="类IRI")
```

### 8. `get_property_info` - 属性信息

获取属性的定义域、值域等详情：

```
get_property_info(ontology_id="<本体ID>", property_iri="属性IRI")
```

### 9. `get_individuals` - 实例列表

获取某个类的所有实例：

```
get_individuals(ontology_id="<本体ID>", class_iri="类IRI")
```

### 10. `get_individual_details` - 实例详情

查看某个实例的所有属性值：

```
get_individual_details(ontology_id="<本体ID>", individual_iri="实例IRI")
```

### 11. `get_statistics` - 统计信息

获取本体的数据规模统计：

```
get_statistics(ontology_id="<本体ID>")
```

### 12. `delete_swrl_rule` - 删除 SWRL 规则（写操作）

从 TDB2 中删除单条 SWRL 规则定义，可选同时清除该规则推导出的推断结果：

```
delete_swrl_rule(ontology_id="<本体ID>", rule_iri="<规则完整IRI>", remove_inferred=true)
```

**参数**：
- `ontology_id` / `instance_id`（至少一个）：目标本体或实例
- `rule_iri`（必填）：规则 swrl:Imp 的完整 IRI。先用 `get_ontology_schema` 查询（返回 SWRL 规则列表，含完整 IRI）
- `remove_inferred`（可选，默认 `true`）：是否同时清除该规则推导出的推断结果；`false` 仅删规则定义、保留已推导结果

**用法**：
1. 先 `get_ontology_schema(ontology_id)` 拿到规则列表，找到目标规则的完整 IRI（如 `http://...#SWRLRule_6`）
2. 再 `delete_swrl_rule(ontology_id, rule_iri=..., remove_inferred=true)` 删除

---

## 使用示例

### 示例 1: 单实体查询（🏆 最常见，走 entity_full_profile）

```
用户: 查询云创科技股份有限公司的详细信息

Hermes:
1. 判断意图：用户输入包含具体企业名"云创科技" → 单实体查询
2. 调用 entity_full_profile(ontology_id, "云创科技")  ← 1 次调用
3. 收到全维度聚合结果（基本信息 + IPO/重大项目/营销/招投标/关联企业 全部维度已展开）
4. 直接整理格式化输出 → 不追加任何工具调用 ⛔

总工具调用：1 次，目标耗时 < 20s
```

### 示例 2: 条件筛选（走 sparql_query）

```
用户: 广州天河区有哪些国家级高新技术企业，日均金融资产超过 5000 万？

Hermes:
1. 判断意图：条件筛选 + 没有具体实体名 → sparql_query
2. 按表列映射手写 SPARQL：SELECT 企业实例，FILTER 匹配「园区=天河区」且「日均金融资产>5000万」
3. 一次查询返回结果，整理格式化输出

总工具调用：1 次
```

### 示例 3: 跨实体比较（走 sparql_query）

```
用户: 对比云创科技和智云数据的 IPO 进展和营收规模

Hermes:
1. 判断意图：跨实体比较 → sparql_query（entity_full_profile 只能一次查一个实体）
2. 手写 SPARQL：一次查两个实体的 IPO/营收字段，或分别查后对比
3. 输出对比分析

总工具调用：1~2 次
```

### 示例 4: 探索本体结构（走概念探索）

```
用户: 有哪些与"订单"相关的概念？

Hermes:
1. 判断意图：探索本体结构（不含具体实体名，问的是"概念"）
2. 调用 search_concepts(ontology_id, keyword="订单")
3. 展示匹配的类及其描述
```

### 示例 5: 统计聚合（走 sparql_query）

```
用户: 各园区分别有多少家企业？平均金融资产是多少？

Hermes:
1. 判断意图：聚合统计 → sparql_query
2. 手写 SPARQL：COUNT + AVG + GROUP BY 园区
3. 输出统计表格
```

### 示例 6: 查询具体实体（走 entity_full_profile）

```
用户: 查询云创科技股份有限公司的详细信息和营销机会

Hermes:
1. 判断意图：查询具体实体完整画像 → entity_full_profile
2. entity_full_profile(ontology_id, "云创科技")  ← 1 次调用
3. 返回完整基本信息 + 营销机会 + IPO + 项目 + 关联企业 全部维度
```

---

## ⛔ 绝对禁止：使用 curl/wget 探测 MCP Server

**严禁使用任何终端命令（curl、wget、python requests 等）去探测或访问 MCP Server！**

所有工具**必须且只能**通过 MCP 协议直接调用。

- ❌ 绝对不要执行 `curl http://...` 或任何类似命令
- ❌ 绝对不要尝试用终端工具检测 MCP Server 是否运行
- ✅ 正确方式：直接调用 MCP 工具，Hermes 会自动处理连接
- ✅ 如果 MCP 工具调用返回错误，直接将错误信息转达给用户

**原因**：MCP Server 运行在独立的 Docker 容器中，终端命令中的 `localhost` 无法访问其他容器。

---

## ⚠️ 获取当前选中的本体 ID

用户在平台前端选择了本体后，系统会通过环境变量传递本体 ID。

### 获取方式

```bash
# 获取用户选中的本体 ID（可能有多个，逗号分隔）
echo $ONTOMIND_ONTOLOGY_IDS

# 获取第一个本体 ID
echo $ONTOMIND_ONTOLOGY_ID
```

### 使用规则

- **优先使用环境变量**：直接用 `$ONTOMIND_ONTOLOGY_IDS` 中的第一个 ID 作为 `ontology_id`，不要猜测或调用 `list_ontologies`
- **多本体场景**：取逗号分隔的第一个 ID
- **环境变量为空时**：才调用 `list_ontologies` 列出所有可用本体
- **绝对不要**：用 Python 代码读取配置文件或调 REST API 去找本体 ID

---

## 注意事项

1. **查询限制**: SPARQL 查询结果最多返回 1000 条
2. **只读操作**: 所有工具都是只读的，不会修改知识库
3. **IRI 格式**: 类和属性的 IRI 可以使用完整 URI 或前缀形式（如 `owl:Class`）
4. **本体 ID**: 需要确保本体已加载到知识库中

## 错误处理

- **本体未加载**: 提示用户先导入本体数据
- **查询语法错误**: 检查 SPARQL 语法并建议修正
- **空结果**: 
  - 检查是否错误使用了 `search_concepts`（它只查类不查实例）
  - 尝试放宽查询条件或检查本体结构
- **MCP 工具调用失败**: 直接将错误信息转达给用户，**绝对不要用 curl 探测**
