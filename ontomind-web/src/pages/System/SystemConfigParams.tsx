import React, { useState, useEffect, useCallback, useMemo, useRef } from 'react';
import { Card, Form, Input, InputNumber, Switch, Button, Space, Spin, message, Typography, Modal, Progress, Tag, Select, Checkbox, Collapse, Layout, Menu, Empty, Table } from 'antd';
import { SaveOutlined, PlayCircleOutlined, SearchOutlined, UndoOutlined, ReloadOutlined } from '@ant-design/icons';
import { getSystemConfigs, updateSystemConfigs, runTdb2Compact, getTdb2CompactStatus, getTdb2BulkLoadAutoValues } from '@/api/systemConfig';
import type { Tdb2CompactStatus, Tdb2BulkLoadAutoValues } from '@/api/systemConfig';
import { runRetentionArchive } from '@/api/decisionAudit';
import { getToken } from '@/utils/auth';

const { Text } = Typography;
const { Sider, Content } = Layout;

interface FieldDef {
  key: string;
  label: string;
  description: string;
  type: 'number' | 'boolean' | 'string' | 'select' | 'multiSelect' | 'multiTime' | 'defaultSkills';
  min?: number;
  max?: number;
  /** 数字输入的步长/小数位（比例类配置用，缺省整数） */
  step?: number;
  precision?: number;
  defaultText?: string;
  defaultValue?: boolean;
  options?: { value: string; label: string }[];
}

interface SectionDef {
  group: string;
  title: string;
  intro: string;
  fields: FieldDef[];
  /** 可选的说明表格（列标题 + 行），渲染在 intro 与配置项之间，用于指导选择。 */
  table?: { columns: string[]; rows: string[][] };
  archiveAction?: boolean;
  compactAction?: boolean;
}

// Hermes / Dots 可选工具集全集（25 项，勾选=启用）。两套配置共用同一份选项列表，
// 但各自独立存储、独立生效；核心工具集 file/memory/skills/clarify/todo 始终开启、不在列表内。
const TOOLSET_OPTIONS: { value: string; label: string }[] = [
  { value: 'bfl', label: 'bfl — 图像生成模型（BFL）' },
  { value: 'browser', label: 'browser — 浏览器' },
  { value: 'browser-cdp', label: 'browser-cdp — 浏览器 CDP' },
  { value: 'browser-use', label: 'browser-use — 浏览器自动化' },
  { value: 'code_execution', label: 'code_execution — 代码沙箱执行' },
  { value: 'computer_use', label: 'computer_use — 桌面控制' },
  { value: 'cronjob', label: 'cronjob — 自建定时任务' },
  { value: 'delegation', label: 'delegation — 委派子任务' },
  { value: 'desktop_ui', label: 'desktop_ui — 桌面 UI' },
  { value: 'discord', label: 'discord — Discord' },
  { value: 'discord_admin', label: 'discord_admin — Discord 管理' },
  { value: 'feishu_doc', label: 'feishu_doc — 飞书文档' },
  { value: 'feishu_drive', label: 'feishu_drive — 飞书云盘' },
  { value: 'homeassistant', label: 'homeassistant — 智能家居' },
  { value: 'image_gen', label: 'image_gen — 图片生成' },
  { value: 'kanban', label: 'kanban — 看板' },
  { value: 'project', label: 'project — 项目管理' },
  { value: 'session_search', label: 'session_search — 历史会话搜索' },
  { value: 'terminal', label: 'terminal — 终端（运行 python/bash）' },
  { value: 'tts', label: 'tts — 语音合成' },
  { value: 'video', label: 'video — 视频' },
  { value: 'video_gen', label: 'video_gen — 视频生成' },
  { value: 'vision', label: 'vision — 视觉识别' },
  { value: 'web', label: 'web — 网页搜索' },
  { value: 'x_search', label: 'x_search — X/站外搜索' },
];

// 本体智能体（agent 容器）hermes 路由已启用 JWT 鉴权，裸 fetch 需手动带 Bearer Token
const AGENT_API_BASE = '/ontomind/agent';
const hermesHeaders = (extra?: Record<string, string>): Record<string, string> => {
  const token = getToken();
  const headers: Record<string, string> = { ...(extra || {}) };
  if (token) headers['Authorization'] = `Bearer ${token}`;
  return headers;
};

// 执行时间（multiTime）可选时间点：00:00~23:30 每 30 分钟一个，tags 模式仍可手输任意 HH:mm
const TIME_OPTIONS: { value: string; label: string }[] = (() => {
  const opts: { value: string; label: string }[] = [];
  for (let h = 0; h < 24; h++) {
    for (const m of [0, 30]) {
      const v = `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}`;
      opts.push({ value: v, label: v });
    }
  }
  return opts;
})();

// 「系统默认技能」配置键：存储值为「禁用名单」（逗号分隔），勾选=启用、取消勾选=禁用
const DEFAULT_SKILLS_KEY = 'agent.hermes.disabled-skills';
// Dots（主动值守 + 交互式建模）独立于本体智能体的默认技能禁用名单，语义与 DEFAULT_SKILLS_KEY 一致
const DOTS_SKILLS_KEY = 'agent.dots.disabled-skills';
// ontomind-kb MCP 工具开关（禁用名单，全局统一——本体智能体与 Dots 共用）。勾选=打开，取消=关闭。
const KB_TOOLS_KEY = 'mcp.kb.disabled-tools';
// ontomind-kb 全部工具全集（17 个，与后端 McpToolService.TOOLS / SystemConfigService.KB_TOOL_ALL 对齐）
const KB_TOOL_OPTIONS: { value: string; label: string }[] = [
  { value: 'sparql_query', label: 'sparql_query — SPARQL 查询（直接检索）' },
  { value: 'get_ontology_schema', label: 'get_ontology_schema — 本体结构（类/属性/规则）' },
  { value: 'search_concepts', label: 'search_concepts — 概念搜索（按关键词找类）' },
  { value: 'describe_class', label: 'describe_class — 紧凑类/指标详情（定义+全部属性）' },
  { value: 'get_class_hierarchy', label: 'get_class_hierarchy — 类层级（父子关系）' },
  { value: 'get_property_info', label: 'get_property_info — 属性信息（定义域/值域）' },
  { value: 'list_ontologies', label: 'list_ontologies — 列出可用本体' },
  { value: 'get_individuals', label: 'get_individuals — 列某类全部实例' },
  { value: 'get_individual_details', label: 'get_individual_details — 实例属性详情' },
  { value: 'get_statistics', label: 'get_statistics — 实例/类/属性统计' },
  { value: 'entity_full_profile', label: 'entity_full_profile — 实体完整画像' },
  { value: 'knowledge_update', label: 'knowledge_update — 知识写入（写事实）' },
  { value: 'shacl_validate', label: 'shacl_validate — SHACL 数据校验' },
  { value: 'ontology_overview', label: 'ontology_overview — 本体概览（整体规模）' },
  { value: 'delete_swrl_rule', label: 'delete_swrl_rule — 删除 SWRL 规则（写工具）' },
  { value: 'datasource_query', label: 'datasource_query — 关系型数据源查询（表/列级权限）' },
  { value: 'list_datasources', label: 'list_datasources — 列出关系型数据源' },
];
// 默认技能「禁用名单」的哨兵值：all=全部禁用（默认）、none=全部启用（与后端 DISABLED_SKILLS_ALL/NONE_SENTINEL 对齐）
const DISABLED_SKILLS_ALL_SENTINEL = 'all';
const DISABLED_SKILLS_NONE_SENTINEL = 'none';

// 高层分组：把相关的子类（Section）归到同一分组下展示，顺序即左侧导航与正文的展示顺序
const GROUPS = [
  'Notebook AI 分析',
  '本体智能体（Hermes）',
  'Dots（主动值守 + 建模）',
  '系统工具&Skills',
  'MCP配置',
  '多表关系发现',
  '数据导入',
  '本体实例化',
  'SHACL约束检查',
  '本体推理配置',
  'OxiRS 分批与日期分区',
  '本体库TDB2存储配置',
  'Redis缓存配置',
  '决策审计配置',
];

// 后台可配置参数（与后端 tm_system_config 的 key 对齐，保存后立即生效、无需重启服务）
const SECTIONS: SectionDef[] = [
  {
    group: 'Notebook AI 分析',
    title: 'Notebook AI 对话',
    intro: 'Notebook 聊天助手（AI 分析）的运行参数。保存后约 60 秒内生效。',
    fields: [
      {
        key: 'notebook.chat.max-tool-iterations',
        label: '工具调用回合上限',
        description: '单次对话最多进行的模型工具调用回合数，避免长链路分析失控（默认 50）',
        type: 'number',
        min: 1,
        max: 500,
        defaultText: '50',
      },
      {
        key: 'notebook.osql.default-limit',
        label: '%osql 默认返回行数',
        description: 'Notebook AI 对话中 %%osql / %osql 未显式指定 -l 时默认返回的行数上限（默认 1000）',
        type: 'number',
        min: 1,
        max: 100000,
        defaultText: '1000',
      },
      {
        key: 'notebook.osql.max-limit',
        label: '%osql 返回行数硬上限',
        description: '%%osql / %osql 返回行数的硬上限，显式 -l 也受此钳制，防止内核 OOM（默认 100000）',
        type: 'number',
        min: 1,
        max: 200000,
        defaultText: '100000',
      },
      {
        key: 'notebook.chat.exec-output-max-chars',
        label: '执行结果回灌上限(字符)',
        description: 'execute_user_code 执行结果回灌给模型的最大字符数，超长截断（默认 20000）',
        type: 'number',
        min: 1000,
        max: 200000,
        defaultText: '20000',
      },
      {
        key: 'notebook.chat.tool-output-max-chars',
        label: '工具结果回灌上限(字符)',
        description: '工具结果（含代码）回灌给模型的最大字符数，须 ≥ 执行结果回灌上限（默认 40000）',
        type: 'number',
        min: 1000,
        max: 500000,
        defaultText: '40000',
      },
      {
        key: 'notebook.chat.display-output-max-chars',
        label: '面板展示上限(字符)',
        description: '执行结果在聊天面板展示的最大字符数，超长截断（默认 1000000）',
        type: 'number',
        min: 500,
        max: 10000000,
        defaultText: '1000000',
      },
      {
        key: 'notebook.chat.max-code-retries',
        label: '代码执行失败重试次数',
        description: '生成代码执行失败后，最多重新生成的次数（默认 2，原硬编码 1）',
        type: 'number',
        min: 0,
        max: 10,
        defaultText: '2',
      },
      {
        key: 'notebook.chat.kernel-cache-ttl',
        label: '内核缓存空闲存活(秒)',
        description: 'AI 分析内核缓存空闲多少秒后自动清理，越大越少 kill/recreate（默认 600，原硬编码 300）',
        type: 'number',
        min: 30,
        max: 3600,
        defaultText: '600',
      },
      {
        key: 'notebook.chat.known-context-enabled',
        label: '启用会话结构缓存',
        description: '开启后，本会话成功获取过的表 schema / 领域关系会压缩缓存，并在后续追问时注入系统提示直接复用，减少重复调用 catalog 工具（默认开启）。只缓存完整结果，用户要求刷新或查询报「表/列不存在」时失效。环境变量 ONTOMIND_KNOWN_CTX_* 显式设置时优先，不受本页控制',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'notebook.chat.known-context-ttl-seconds',
        label: '结构缓存存活(秒)',
        description: '已获取的 schema/关系在会话缓存中的存活秒数，过期自动剔除（默认 1800 = 30 分钟）',
        type: 'number',
        min: 60,
        max: 86400,
        defaultText: '1800',
      },
      {
        key: 'notebook.chat.known-context-max-tables',
        label: '结构缓存最多表数',
        description: '单会话最多缓存多少张表的结构，超出按最近使用淘汰（默认 25）',
        type: 'number',
        min: 1,
        max: 200,
        defaultText: '25',
      },
      {
        key: 'notebook.chat.known-context-max-domains',
        label: '结构缓存最多领域数',
        description: '单会话最多缓存多少个领域关系，超出按最近使用淘汰（默认 8）',
        type: 'number',
        min: 1,
        max: 100,
        defaultText: '8',
      },
      {
        key: 'notebook.chat.known-context-max-chars',
        label: '结构缓存注入上限(字符)',
        description: '注入系统提示的已获取结构块最大字符数，超出整条跳过、绝不截断列/关系（默认 8000）',
        type: 'number',
        min: 1000,
        max: 50000,
        defaultText: '8000',
      },
      {
        key: 'notebook.spawn.mem-limit-gb',
        label: '单用户容器内存上限(GB)',
        description: 'Notebook 单用户容器内存上限，0 或留空 = 按宿主机内存自适应；仅对新打开的容器生效（Docker 无法调整运行中容器的内存限额）',
        type: 'number',
        min: 0,
        max: 128,
        defaultText: '0',
      },
    ],
  },
  {
    group: '本体智能体（Hermes）',
    title: '本体智能体对话记忆',
    intro: '本体智能体 chat 多轮对话的上下文记忆规模（最近 N 轮、历史总字符预算、单条回答截断）。',
    fields: [
      {
        key: 'agent.chat.memory.max-turns',
        label: '记忆轮次',
        description: '带入上下文的最近对话轮数，user+assistant 各算一轮（默认 5）',
        type: 'number',
        min: 1,
        max: 50,
        defaultText: '5',
      },
      {
        key: 'agent.chat.memory.max-total-chars',
        label: '历史总字符上限',
        description: '全部历史消息内容合计字符预算，超出丢弃最老消息（默认 96000）',
        type: 'number',
        min: 1000,
        max: 2000000,
        defaultText: '96000',
      },
      {
        key: 'agent.chat.memory.max-single-chars',
        label: '单条回答字符上限',
        description: '单条助手回答超过该长度即截断，防止一条独占预算（默认 64000）',
        type: 'number',
        min: 1000,
        max: 2000000,
        defaultText: '64000',
      },
      {
        key: 'agent.chat.memory.summary-enabled',
        label: '滚动摘要开关',
        description: '把超过「记忆轮次」的旧对话折叠成摘要注入系统提示词，超长会话不再只靠丢弃旧消息（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.chat.memory.summary-max-chars',
        label: '摘要文本上限',
        description: '滚动摘要合并后的最大字符数，超长截断（默认 2000）',
        type: 'number',
        min: 200,
        max: 20000,
        defaultText: '2000',
      },
      {
        key: 'agent.chat.memory.facts-enabled',
        label: '对话事实萃取开关',
        description: '每轮结束后从对话萃取结构化事实（实体/决策/待办/偏好），供后续追问回读（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.chat.memory.profile-enabled',
        label: '用户行为画像开关',
        description: '按用户累计常用本体/输出偏好/追问习惯，个性化后续回答（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.chat.memory.redis-history-ttl-days',
        label: '会话历史保留天数',
        description: 'Redis 中会话原始历史的过期天数，最后一次活跃后开始计时（默认 7）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '7',
      },
      {
        key: 'agent.chat.memory.redis-summary-ttl-days',
        label: '滚动摘要保留天数',
        description: 'Redis 中滚动摘要的过期天数（默认 7，与原始历史同生命周期）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '7',
      },
      {
        key: 'agent.chat.memory.redis-facts-ttl-days',
        label: '萃取事实保留天数',
        description: 'Redis 中结构化事实的过期天数（默认 30）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '30',
      },
      {
        key: 'agent.chat.memory.redis-profile-ttl-days',
        label: '用户画像保留天数',
        description: 'Redis 中用户画像的过期天数（默认 90）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '90',
      },
      {
        key: 'agent.chat.memory.episodic-enabled',
        label: '长期记忆（跨会话）开关',
        description: '跨会话原始片段向量检索开关；召回的相关片段注入提示词（不全量注入）。未配置 embedding 模型时自动识别模型管理中带 embedding 能力标签或名称含 embed 的模型（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.chat.memory.episodic-top-k',
        label: '长期记忆召回条数',
        description: '每轮从跨会话片段中向量检索召回的条数（默认 5）',
        type: 'number',
        min: 1,
        max: 50,
        defaultText: '5',
      },
      {
        key: 'agent.chat.memory.embedding-model',
        label: 'Embedding 模型名',
        description: '复用模型供应商的 OpenAI 兼容 /embeddings 接口；留空则自动识别模型管理中带 embedding 能力标签或名称含 embed/embedding 的模型',
        type: 'string',
        defaultText: '',
      },
      {
        key: 'agent.chat.memory.redis-episodic-ttl-days',
        label: '跨会话片段保留天数',
        description: 'Redis 中跨会话片段（长期记忆）的过期天数（默认 90）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '90',
      },
    ],
  },
  {
    group: '本体智能体（Hermes）',
    title: '本体智能体结果缓存与工具缓存',
    intro: '本体智能体 chat 的「结果缓存」与「只读工具结果 memoization」两层缓存开关及命中窗口。结果缓存：同「技能+问题」在窗口内直接复用上次回答，跳过 LLM 推理+工具执行；工具 memoization：read_file/search_files/Doris execute_query 等只读工具在窗口内直接复用上次结果，写文件类工具会自动失效缓存。',
    fields: [
      {
        key: 'agent.chat.result-cache-enabled',
        label: '结果缓存开关',
        description: '同「技能+问题」在 TTL 内复用上次回答，跳过 LLM 推理+工具执行（默认开）；关闭则每次都真跑',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.chat.result-cache-ttl-seconds',
        label: '结果缓存命中窗口（秒）',
        description: '结果缓存命中的时间窗口，窗口内同请求直接返回上次回答（默认 300=5 分钟）',
        type: 'number',
        min: 1,
        max: 86400,
        defaultText: '300',
      },
      {
        key: 'agent.chat.result-cache-blocked-skills',
        label: '结果缓存屏蔽名单',
        description: '逗号分隔技能名子串，命中任一技能则本次真跑、不读也不写缓存（默认空=不屏蔽）；例如填入会写库/有时效的技能',
        type: 'string',
        defaultText: '',
      },
      {
        key: 'agent.chat.tool-memoization-enabled',
        label: '只读工具结果缓存开关',
        description: '只读工具（read_file/search_files/execute_query/doris_query）结果在 TTL 内复用，写文件类工具（write_file/patch）触发时清空缓存（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.chat.tool-memoization-ttl-seconds',
        label: '工具结果缓存命中窗口（秒）',
        description: '只读工具结果缓存命中的时间窗口（默认 300）',
        type: 'number',
        min: 1,
        max: 86400,
        defaultText: '300',
      },
      {
        key: 'agent.chat.tool-memoization-max-result-chars',
        label: '工具结果缓存单条大小上限（字符）',
        description: '只读工具结果单条超过该字符数则不缓存，防止 Doris 大明细查询（如 LIMIT 10000 的 SELECT *）把几 MB 字符串塞进进程内缓存撑爆内存（默认 50000）',
        type: 'number',
        min: 1000,
        max: 10000000,
        defaultText: '50000',
      },
      {
        key: 'agent.chat.tool-trace-max-chars',
        label: '工具中间结果/结果生成截断上限（字符）',
        description: '决策审计「中间结果」与「查看流程」trace 里工具入参/结果、最终回答的展示字符上限（默认 50000）；超过仍截断。建议 ≤ 500000：过大会让单条决策 JSON 膨胀到几 MB、拖慢上报与前端渲染。改后最多 60 秒生效',
        type: 'number',
        min: 1000,
        max: 500000,
        defaultText: '50000',
      },
      {
        key: 'agent.chat.tool-result-max-chars',
        label: '单条工具结果返回上限（字符）',
        description: '返回给模型的单条工具结果超过该字符数时，完整内容落盘（~/.hermes/tool-results/），模型仅收到头部+文件指针，避免大表/大 SPARQL dump 每轮重发撑大上下文、拖慢单轮 LLM（默认 12000）',
        type: 'number',
        min: 1000,
        max: 1000000,
        defaultText: '12000',
      },
      {
        key: 'agent.chat.data-source-query-limit',
        label: '外部数据源明细查询 LIMIT',
        description: '查询外部数据源（Doris/MySQL 经 MCP 暴露）明细时的默认 LIMIT 行数，注入提示词约束智能体用 ORDER BY + LIMIT + COUNT 报真实总数，防止百万行明细搬进上下文（默认 10000）',
        type: 'number',
        min: 1,
        max: 100000,
        defaultText: '10000',
      },
      {
        key: 'agent.chat.direct-db-access-enabled',
        label: '直接访问数据库开关',
        description: '是否允许智能体在 chat 过程中在脚本里查库：开启=脚本可经平台网关接口 /query-sql 查库（凭据由平台持有，禁止 create_engine 硬编凭据直连）；关闭=只能经 MCP 工具（如 doris_query）访问，脚本里禁止查库（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.chat.session-scope-ttl-seconds',
        label: '会话数据源作用域 TTL（秒）',
        description: '智能体勾选数据库后，服务端登记的「会话数据源白名单」存活时长（默认 43200=12 小时）。每次对话轮次重新铸范围化 token 并刷新登记；登记态过期/删除后旧 token 对数据源访问立即失效（fail-closed 拒绝）。调小可更快释放残留登记态，但过小可能打断超长单轮任务（范围 60~86400）',
        type: 'number',
        min: 60,
        max: 86400,
        defaultText: '43200',
      },
    ],
  },
  {
    group: '本体智能体（Hermes）',
    title: '本体智能体对话并发',
    intro: '本体智能体 chat 同时进行对话的上限（Hermes 进程池 bridge 数）。超出上限的新对话会排队等待空闲引擎。',
    fields: [
      {
        key: 'agent.chat.max-concurrent-chats',
        label: '最大并发对话数',
        description: '同时进行对话的上限，每个对话占用一个持久化智能体子进程（首次约 2~6 秒冷启动），超出排队等待（范围 1~100）。默认 20 并发配套 5G 容器内存；调大并发前须同步调大内存——改 docker/.env 的 AGENT_MEM_LIMIT（默认 5G）后执行 docker compose up -d --force-recreate ontomind-agent 重建容器，否则会被 cgroup OOM 杀掉子进程（对话报 bridge process exited）。内存估算 ≈ 200MB × 并发数 + 主进程 213MB + 峰值余量',
        type: 'number',
        min: 1,
        max: 100,
        defaultText: '20',
      },
    ],
  },
  {
    group: '本体智能体（Hermes）',
    title: '对话引擎空闲回收',
    intro: 'Hermes 进程池 bridge（持久化智能体子进程）空闲超过该时长后会被后台周期回收。回收后下次对话重新冷启动（约 2~6 秒）；调小可更快释放内存、更快重建卡死/熔断的子进程，调大可提高复用、减少冷启动。',
    fields: [
      {
        key: 'agent.chat.max-idle-seconds',
        label: '空闲回收秒数',
        description: 'bridge 空闲（未被占用）超过该秒数即被回收（默认 600 = 10 分钟，范围 30~86400）',
        type: 'number',
        min: 30,
        max: 86400,
        defaultText: '600',
      },
    ],
  },
  {
    group: '本体智能体（Hermes）',
    title: '熔断与重试',
    intro: '供应商单次无响应约 180s（Hermes 内置）；连续无响应 N 次即熔断，静默回收 bridge 并冷却一段时间后自动走全新进程重试（不向用户抛英文报错）；重试仍失败才给一句友好提示。',
    fields: [
      {
        key: 'agent.chat.stale-giveup-attempts',
        label: '熔断前无响应次数',
        description: '连续无响应多少次即熔断（默认 1 = 约 180s 后熔断；原 Hermes 默认 5 = 约 15 分钟，范围 1~10）',
        type: 'number',
        min: 1,
        max: 10,
        defaultText: '1',
      },
      {
        key: 'agent.chat.stale-giveup-cooldown-seconds',
        label: '冷却重试秒数',
        description: '熔断后到下一次真实重试的冷却时长（默认 60 = 1 分钟，范围 5~3600）',
        type: 'number',
        min: 5,
        max: 3600,
        defaultText: '60',
      },
    ],
  },
  {
    group: '本体智能体（Hermes）',
    title: '本体实例图谱扩展',
    intro: '本体智能体查询本体实例库时的两层图谱扩展深度：① 实例多跳——从种子实体沿对象属性关系链逐跳遍历关联实体；② 类展开——确定查询范围时从种子类沿对象属性链展开相关类。深度越大能串起更远的关联，但耗时与结果规模也随之增大。',
    fields: [
      {
        key: 'agent.chat.graph-max-hops',
        label: '图谱多跳扩展最大跳数',
        description: '图谱关系扩展（BFS）的最大跳数，默认 5 跳，最大可到 10 跳；第 6~10 跳每跳结果收敛到 10 条，防止深层扩散撑爆结果集',
        type: 'number',
        min: 1,
        max: 10,
        defaultText: '5',
      },
      {
        key: 'agent.chat.graph-class-expand-depth',
        label: '类展开深度',
        description: '确定查询范围时从种子类沿对象属性关系链展开相关类的 BFS 深度，默认 5 层，最大可到 10 层；深度越大纳入越远跳的关联类，查询范围随之扩大',
        type: 'number',
        min: 1,
        max: 10,
        defaultText: '5',
      },
    ],
  },
  {
    group: 'Dots（主动值守 + 建模）',
    title: 'Dots 对话并发',
    intro: 'Dots（主动值守 + 交互式建模）共用一套独立并发上限，在共享 Hermes 进程池之上再限一层，不与本体智能体并发互相挤占。',
    fields: [
      {
        key: 'agent.dots.max-concurrent-chats',
        label: '最大并发对话数',
        description: 'Dots 同时进行对话的上限，独立于本体智能体并发；实际仍受全局 Hermes 进程池上限（agent.chat.max-concurrent-chats）约束（范围 1~100）。默认 20 并发配套 5G 容器内存；调大并发前须同步调大内存——改 docker/.env 的 DOTS_MEM_LIMIT（默认 5G）后执行 docker compose up -d --force-recreate ontomind-dots 重建容器，否则会被 cgroup OOM 杀掉子进程（对话报 bridge process exited）。内存估算 ≈ 200MB × 并发数 + 主进程 213MB + 峰值余量',
        type: 'number',
        min: 1,
        max: 100,
        defaultText: '20',
      },
    ],
  },
  {
    group: 'Dots（主动值守 + 建模）',
    title: 'Dots 对话记忆',
    intro: 'Dots（主动值守 watch + 交互式建模 modeling）多轮对话的上下文记忆规模与各类开关/TTL，逐项独立于本体智能体，默认值与本体智能体一致。',
    fields: [
      {
        key: 'agent.dots.memory.max-turns',
        label: '记忆轮次',
        description: '带入上下文的最近对话轮数，user+assistant 各算一轮（默认 5）',
        type: 'number',
        min: 1,
        max: 50,
        defaultText: '5',
      },
      {
        key: 'agent.dots.memory.max-total-chars',
        label: '历史总字符上限',
        description: '全部历史消息内容合计字符预算，超出丢弃最老消息（默认 96000）',
        type: 'number',
        min: 1000,
        max: 2000000,
        defaultText: '96000',
      },
      {
        key: 'agent.dots.memory.max-single-chars',
        label: '单条回答字符上限',
        description: '单条助手回答超过该长度即截断，防止一条独占预算（默认 64000）',
        type: 'number',
        min: 1000,
        max: 2000000,
        defaultText: '64000',
      },
      {
        key: 'agent.dots.memory.summary-enabled',
        label: '滚动摘要开关',
        description: '把超过「记忆轮次」的旧对话折叠成摘要注入系统提示词，超长会话不再只靠丢弃旧消息（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.dots.memory.summary-max-chars',
        label: '摘要文本上限',
        description: '滚动摘要合并后的最大字符数，超长截断（默认 2000）',
        type: 'number',
        min: 200,
        max: 20000,
        defaultText: '2000',
      },
      {
        key: 'agent.dots.memory.facts-enabled',
        label: '对话事实萃取开关',
        description: '每轮结束后从对话萃取结构化事实（实体/决策/待办/偏好），供后续追问回读（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.dots.memory.profile-enabled',
        label: '用户行为画像开关',
        description: '按用户累计常用本体/输出偏好/追问习惯，个性化后续回答（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.dots.memory.redis-history-ttl-days',
        label: '会话历史保留天数',
        description: 'Redis 中会话原始历史的过期天数，最后一次活跃后开始计时（默认 7）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '7',
      },
      {
        key: 'agent.dots.memory.redis-summary-ttl-days',
        label: '滚动摘要保留天数',
        description: 'Redis 中滚动摘要的过期天数（默认 7，与原始历史同生命周期）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '7',
      },
      {
        key: 'agent.dots.memory.redis-facts-ttl-days',
        label: '萃取事实保留天数',
        description: 'Redis 中结构化事实的过期天数（默认 30）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '30',
      },
      {
        key: 'agent.dots.memory.redis-profile-ttl-days',
        label: '用户画像保留天数',
        description: 'Redis 中用户画像的过期天数（默认 90）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '90',
      },
      {
        key: 'agent.dots.memory.episodic-enabled',
        label: '长期记忆（跨会话）开关',
        description: '跨会话原始片段向量检索开关；召回的相关片段注入提示词（不全量注入）。未配置 embedding 模型时自动识别模型管理中带 embedding 能力标签或名称含 embed 的模型（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.dots.memory.episodic-top-k',
        label: '长期记忆召回条数',
        description: '每轮从跨会话片段中向量检索召回的条数（默认 5）',
        type: 'number',
        min: 1,
        max: 50,
        defaultText: '5',
      },
      {
        key: 'agent.dots.memory.embedding-model',
        label: 'Embedding 模型名',
        description: '复用模型供应商的 OpenAI 兼容 /embeddings 接口；留空则自动识别模型管理中带 embedding 能力标签或名称含 embed/embedding 的模型',
        type: 'string',
        defaultText: '',
      },
      {
        key: 'agent.dots.memory.redis-episodic-ttl-days',
        label: '跨会话片段保留天数',
        description: 'Redis 中跨会话片段（长期记忆）的过期天数（默认 90）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '90',
      },
    ],
  },
  {
    group: 'Dots（主动值守 + 建模）',
    title: 'Dots 结果缓存与工具缓存',
    intro: 'Dots（主动值守 watch + 交互式建模 modeling）的「结果缓存」与「只读工具结果 memoization」两层缓存开关及命中窗口，逐项独立于本体智能体，默认值与本体智能体一致。',
    fields: [
      {
        key: 'agent.dots.result-cache-enabled',
        label: '结果缓存开关',
        description: '同「技能+问题」在 TTL 内复用上次回答，跳过 LLM 推理+工具执行（默认开）；关闭则每次都真跑',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.dots.result-cache-ttl-seconds',
        label: '结果缓存命中窗口（秒）',
        description: '结果缓存命中的时间窗口，窗口内同请求直接返回上次回答（默认 300=5 分钟）',
        type: 'number',
        min: 1,
        max: 86400,
        defaultText: '300',
      },
      {
        key: 'agent.dots.result-cache-blocked-skills',
        label: '结果缓存屏蔽名单',
        description: '逗号分隔技能名子串，命中任一技能则本次真跑、不读也不写缓存（默认空=不屏蔽）',
        type: 'string',
        defaultText: '',
      },
      {
        key: 'agent.dots.tool-memoization-enabled',
        label: '只读工具结果缓存开关',
        description: '只读工具（read_file/search_files/execute_query/doris_query）结果在 TTL 内复用，写文件类工具（write_file/patch）触发时清空缓存（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'agent.dots.tool-memoization-ttl-seconds',
        label: '工具结果缓存命中窗口（秒）',
        description: '只读工具结果缓存命中的时间窗口（默认 300）',
        type: 'number',
        min: 1,
        max: 86400,
        defaultText: '300',
      },
      {
        key: 'agent.dots.tool-memoization-max-result-chars',
        label: '工具结果缓存单条大小上限（字符）',
        description: 'Dots 只读工具结果单条超过该字符数则不缓存，防止 Doris 大明细查询把几 MB 字符串塞进进程内缓存撑爆内存（默认 50000）',
        type: 'number',
        min: 1000,
        max: 10000000,
        defaultText: '50000',
      },
      {
        key: 'agent.dots.tool-trace-max-chars',
        label: '工具中间结果/结果生成截断上限（字符）',
        description: 'Dots 决策审计「中间结果」与「查看流程」trace 里工具入参/结果、最终回答的展示字符上限（默认 50000）；超过仍截断。建议 ≤ 500000：过大会让单条决策 JSON 膨胀到几 MB、拖慢上报与前端渲染。改后最多 60 秒生效',
        type: 'number',
        min: 1000,
        max: 500000,
        defaultText: '50000',
      },
      {
        key: 'agent.dots.tool-result-max-chars',
        label: '单条工具结果返回上限（字符）',
        description: 'Dots 返回给模型的单条工具结果超过该字符数时，完整内容落盘，模型仅收到头部+文件指针，避免大结果撑大上下文（默认 12000）',
        type: 'number',
        min: 1000,
        max: 1000000,
        defaultText: '12000',
      },
      {
        key: 'agent.dots.data-source-query-limit',
        label: '外部数据源明细查询 LIMIT',
        description: 'Dots（主动值守/建模）查询外部数据源（Doris/MySQL 经 MCP 暴露）明细时的默认 LIMIT 行数，注入提示词约束智能体用 ORDER BY + LIMIT + COUNT 报真实总数，防止百万行明细搬进上下文（默认 10000）',
        type: 'number',
        min: 1,
        max: 100000,
        defaultText: '10000',
      },
      {
        key: 'agent.dots.direct-db-access-enabled',
        label: '直接访问数据库开关',
        description: 'Dots（主动值守/建模）是否允许在交互中直接访问第三方数据库（Doris/MySQL）：开启=可直连；关闭=只能经 MCP 工具（如 doris_query）访问，禁止在脚本里直连数据库（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
    ],
  },
  {
    group: '本体智能体（Hermes）',
    title: '本体智能体执行超时',
    intro: '本体智能体 Hermes 单次对话/技能执行的超时上限，超时即中止（覆盖同步 CLI、流式输出、进程池与桥进程）。',
    fields: [
      {
        key: 'agent.chat.hermes-timeout-seconds',
        label: '执行超时(秒)',
        description: '本体智能体单次对话/技能执行的超时秒数，超时中止并返回错误（默认 3600 = 60 分钟）',
        type: 'number',
        min: 60,
        max: 86400,
        defaultText: '3600',
      },
    ],
  },
  {
    group: 'Dots（主动值守 + 建模）',
    title: 'Dots 执行超时',
    intro: 'Dots（主动值守 + 交互式建模）Hermes 单次对话/技能执行的超时上限，超时即中止（覆盖同步 CLI、流式输出、进程池与桥进程）。',
    fields: [
      {
        key: 'agent.dots.hermes-timeout-seconds',
        label: '执行超时(秒)',
        description: 'Dots（主动值守+交互式建模）单次对话执行的超时秒数，独立于本体智能体（默认 3600 = 60 分钟）',
        type: 'number',
        min: 60,
        max: 86400,
        defaultText: '3600',
      },
    ],
  },
  {
    group: '本体智能体（Hermes）',
    title: '本体智能体反思执行迭代',
    intro: '本体智能体 Hermes「思考→调工具→观察」反思执行循环的最大迭代轮数，超限即收口（覆盖进程池与同步 CLI 路径）。',
    fields: [
      {
        key: 'agent.chat.max-iterations',
        label: '最大迭代轮数',
        description: '本体智能体单次对话中「思考→调工具→观察」循环的最大轮数，超限强制收口（默认 30，范围 1~500）',
        type: 'number',
        min: 1,
        max: 500,
        defaultText: '30',
      },
      {
        key: 'agent.chat.default-reasoning-effort',
        label: '默认思考强度（模型未配置时）',
        description: '模型管理页未显式设置思考强度时使用：low/medium/high/max；none/off=关闭思考，auto=跟随模型/供应商默认（默认 low）。降低可加快每轮 LLM 思考耗时',
        type: 'string',
        defaultText: 'low',
      },
    ],
  },
  {
    group: 'Dots（主动值守 + 建模）',
    title: 'Dots 反思执行迭代',
    intro: 'Dots（主动值守 + 交互式建模）Hermes「思考→调工具→观察」反思执行循环的最大迭代轮数，超限即收口（覆盖进程池与同步 CLI 路径）。',
    fields: [
      {
        key: 'agent.dots.max-iterations',
        label: '最大迭代轮数',
        description: 'Dots（主动值守+交互式建模）单次对话中「思考→调工具→观察」循环的最大轮数，独立于本体智能体（默认 30，范围 1~500）',
        type: 'number',
        min: 1,
        max: 500,
        defaultText: '30',
      },
      {
        key: 'agent.dots.default-reasoning-effort',
        label: '默认思考强度（模型未配置时）',
        description: 'Dots 模型管理页未显式设置思考强度时使用：low/medium/high/max；none/off=关闭思考，auto=跟随模型/供应商默认（默认 low）',
        type: 'string',
        defaultText: 'low',
      },
    ],
  },
  {
    group: '系统工具&Skills',
    title: '工具集',
    intro: '本体智能体（Hermes）与 Dots（主动值守 watch + 交互式建模 modeling）的可选工具集开关，两者相互独立、可分别调整。勾选=启用，未勾选=禁用；file/memory/skills/clarify/todo 这 5 个核心工具集始终开启、不在列表内。保存后最多 60 秒生效，无需重启服务（运行中的引擎在下次对话时重建）。',
    fields: [
      {
        key: 'agent.hermes.enabled-toolsets',
        label: 'Hermes 启用工具集（本体智能体）',
        description: '勾选即启用该可选工具集，未勾选即禁用。默认启用 terminal / code_execution / x_search，其余 22 项禁用',
        type: 'multiSelect',
        defaultText: 'terminal,code_execution,x_search',
        options: TOOLSET_OPTIONS,
      },
      {
        key: 'agent.dots.enabled-toolsets',
        label: 'Dots 启用工具集（主动值守 / 建模）',
        description: '勾选即启用该可选工具集，未勾选即禁用。独立于 Hermes，默认启用 terminal / code_execution / x_search，其余 22 项禁用',
        type: 'multiSelect',
        defaultText: 'terminal,code_execution,x_search',
        options: TOOLSET_OPTIONS,
      },
    ],
  },
  {
    group: '系统工具&Skills',
    title: 'ontomind-kb本体知识库技能',
    intro: 'ontomind-kb（内置 MCP 知识库技能）已取消总开关、始终加载；此处只按工具粒度控制开放哪些内置工具（共 14 个）。勾选=打开，取消=关闭；默认全部打开。关闭后 LLM 看不到也调不到该工具（tools/list 不暴露 + 调用被拒）。全局统一，本体智能体与 Dots 共用一套开关，保存后立即生效。',
    fields: [
      {
        key: KB_TOOLS_KEY,
        label: 'ontomind-kb 工具开关（本体智能体 / Dots 共用）',
        description: '勾选=打开该工具，取消勾选=关闭。默认全部打开；关闭后 LLM 看不到也调不到该工具（tools/list 不暴露 + 调用被拒）。全局统一，本体智能体与 Dots 共用一套开关。保存后立即生效。',
        type: 'multiSelect',
        defaultText: KB_TOOL_OPTIONS.map((o) => o.value).join(','),
        options: KB_TOOL_OPTIONS,
      },
    ],
  },
  {
    group: '系统工具&Skills',
    title: '本体智能体Hermes默认技能',
    intro: '本体智能体（Hermes）与 Dots（主动值守 watch + 交互式建模 modeling）自带默认技能的开关，两者相互独立、可分别调整。默认全部禁用，勾选即启用对应技能（写入 Hermes skills.disabled，按技能 name 匹配，同名技能的所有版本一并禁用）。ontomind-kb（内置本体知识库技能）、MCP 工具与用户自建技能不在此列。列表随 Hermes 安装的技能动态变化；保存后最多 60 秒生效，运行中的引擎在下次对话时重建。',
    fields: [
      {
        key: DEFAULT_SKILLS_KEY,
        label: 'Hermes 默认技能（本体智能体）',
        description: '勾选=启用，取消勾选=禁用。默认全部禁用，无需重启服务',
        type: 'defaultSkills',
      },
      {
        key: DOTS_SKILLS_KEY,
        label: 'Dots 默认技能（主动值守 / 建模）',
        description: '独立于本体智能体。勾选=启用，取消勾选=禁用。默认全部禁用，无需重启服务',
        type: 'defaultSkills',
      },
    ],
  },
  {
    group: 'MCP配置',
    title: 'MCP 工具查询',
    intro: '本体知识库 MCP 工具的返回行数、截断、聚合与缓存参数。',
    fields: [
      {
        key: 'mcp.sparql.default-limit',
        label: 'sparql_query 默认返回行数',
        description: '智能体调用 sparql_query 未传 limit 时，默认返回的行数（默认 5000）',
        type: 'number',
        min: 1,
        max: 100000,
        defaultText: '5000',
      },
      {
        key: 'mcp.sparql.max-limit',
        label: 'sparql_query 硬上限',
        description: '单次 SPARQL 查询返回行数的最大上限（默认 100000）',
        type: 'number',
        min: 1,
        max: 200000,
        defaultText: '100000',
      },
      {
        key: 'mcp.sparql.cell-truncate',
        label: '单元格值截断长度',
        description: '结果单元格文本超过该长度时截断，字符数（默认 1000）',
        type: 'number',
        min: 10,
        max: 2000,
        defaultText: '1000',
      },
      {
        key: 'mcp.sparql.aggregate-enabled',
        label: '聚合查询开关',
        description: '是否支持聚合查询（COUNT/SUM/AVG/MIN/MAX/GROUP BY 等）。默认开（true）=聚合在线正常执行；关闭（false）=服务端拦截聚合，改用加载时预聚合统计直接回答（防超大库在线超时/OOM，但 SUM 等值聚合会被答成全局计数而非真实求和）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'mcp.individuals.max-limit',
        label: 'get_individuals 硬上限',
        description: '实例列表单次返回数量的最大上限（默认 1000）',
        type: 'number',
        min: 1,
        max: 10000,
        defaultText: '1000',
      },
      {
        key: 'mcp.entity-profile.max-entities',
        label: 'entity_full_profile 关联实体上限',
        description: '实体完整画像递归展开关联实体的总量上限（默认 500）',
        type: 'number',
        min: 1,
        max: 1000,
        defaultText: '500',
      },
      {
        key: 'mcp.cache.ttl-seconds',
        label: 'MCP 查询结果缓存 TTL（秒）',
        description: 'MCP 工具查询结果的缓存有效期，0 表示不缓存（默认 300）',
        type: 'number',
        min: 0,
        max: 3600,
        defaultText: '300',
      },
    ],
  },
  {
    group: '多表关系发现',
    title: '表关系发现（列名匹配）',
    intro: '列名匹配发现器排除「通用列」的规则：命中即不作关联键。维度键（zone_no/org_name 等）不在此列，交由主键门控判定。',
    fields: [
      {
        key: 'discovery.column-match.generic-columns',
        label: '通用列名黑名单',
        description: '逗号分隔的小写列名，永不作关联键（如 seq、data_date、status 等）。id/name 可能是合法外键，不在此列，交由主键门控判定',
        type: 'string',
        defaultText: 'description,created_at,updated_at,create_time,update_time,status,type,remark,note,comment,memo,seq,sn,serial,idx,order_no,sort_no,data_date,date,day,month,year,period,stat_date,stat_time,biz_date,hour,minute',
      },
      {
        key: 'discovery.column-match.generic-column-patterns',
        label: '通用列名正则',
        description: '逗号分隔的正则（整串匹配），匹配即排除，如 time_?[0-9]+ 覆盖 time_00~time_23。注意正则里不能出现逗号（量词 {m,n} 的逗号会与分隔逗号冲突），用 + 代替 {1,2}',
        type: 'string',
        defaultText: 'time_?[0-9]+',
      },
    ],
  },
  {
    group: '数据导入',
    title: 'Doris 数据导入',
    intro: 'Doris 数据源导入的 Stream Load 加速参数（关闭后回退 JDBC 批量 INSERT）。',
    fields: [
      {
        key: 'doris.stream-load.enabled',
        label: 'Stream Load 加速开关',
        description: '开启后 Doris 数据源导入走 Stream Load（HTTP 直传，远快于 JDBC）；关闭则回退 JDBC 批量 INSERT',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'doris.stream-load.http-port',
        label: 'Stream Load HTTP 端口',
        description: 'Stream Load 上传使用的 HTTP 端口。默认 8030（FE HTTP 端口，走 FE→307→BE 两跳）；若应用够不到 FE 的内部地址（如 docker 端口映射），可填 BE 的 HTTP 端口 8040 直连 BE、绕过 FE。数据源 configJson 单独配置的 httpPort 会覆盖此全局值',
        type: 'number',
        min: 1,
        max: 65535,
        defaultText: '8030',
      },
      {
        key: 'doris.stream-load.chunk-mb',
        label: '分块大小（MB）',
        description: '单次 HTTP 上传的分块字节数阈值，超过即触发一次上传（默认 20）',
        type: 'number',
        min: 1,
        max: 100,
        defaultText: '20',
      },
    ],
  },
  {
    group: '数据导入',
    title: '加载记录保留',
    intro: '结构化数据管理 → 数据加载的历史记录保留策略：系统每天凌晨 3:50 自动清理超过保留天数的已结束记录（成功/失败/已取消），不会删除已导入的数据表。',
    fields: [
      {
        key: 'data.import.history-retention-days',
        label: '加载记录保留天数',
        description: '加载历史记录创建后保留超过该天数即自动清理（默认 30 天）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '30',
      },
    ],
  },
  {
    group: '本体实例化',
    title: '增量抽取时间列白名单',
    intro: '本体实例化增量抽取（timeRange）识别「更新时间列」的白名单：列名命中才做增量过滤，否则该表退化为全量抽取。遥测/量测表的时间列（data_time/time/ymd/rq/sj 等）不在默认名单时在此追加，使时间窗口过滤真正生效。',
    fields: [
      {
        key: 'instantiation.update-time-columns',
        label: '更新时间列白名单',
        description: '逗号分隔的小写列名，命中即作为增量过滤的时间列。默认含 update/modified 风格列名，并已追加量测表常用时间列 data_time、collect_time；检测到多个命中列时取表中排在前面的那一列',
        type: 'string',
        defaultText: 'updated_at,update_time,modified_at,modify_time,last_modified,last_modified_at,gmt_modified,gmt_updated,data_time,collect_time',
      },
    ],
  },
  {
    group: '本体实例化',
    title: '整表抽取批处理',
    intro: '实例化整表读取 + CSV 导出阶段，有主键表按 keyset 游标分批抽取（无主键表走流式扫描，不受此参数影响）。',
    fields: [
      {
        key: 'instantiation.keyset.batch-rows',
        label: 'keyset 分页单批行数',
        description: '有主键表 keyset 分页单批行数，批越大往返越少、单批内存越高（默认 100000）',
        type: 'number',
        min: 1000,
        max: 500000,
        defaultText: '100000',
      },
    ],
  },
  {
    group: '本体实例化',
    title: 'Step2 AI 映射数据样例',
    intro: 'AI 自动映射构造提示词时会给选中表附带数据样例（用于判断 dataType 与跨表关联键）。选表很多时逐表采样会让「点击生成 → 首个输出」等待很久；这里限制最多采样表数与每表行数，未采样的表仍保留完整 schema。',
    fields: [
      {
        key: 'instantiation.mapping.sample-tables-max',
        label: '最多采样表数',
        description: 'Step2 AI 映射提示词最多附带多少张表的数据样例（默认 40），超出部分仅提供表结构',
        type: 'number',
        min: 1,
        max: 500,
        defaultText: '40',
      },
      {
        key: 'instantiation.mapping.sample-rows',
        label: '每表样例行数',
        description: '每张采样表附带的数据样例行数（默认 20）',
        type: 'number',
        min: 1,
        max: 100,
        defaultText: '20',
      },
    ],
  },
  {
    group: '本体实例化',
    title: 'Step3 生成引擎执行超时',
    intro: '实例化 Step3 生成引擎（SDM-RDFizer / RMLMapper）子进程执行超时上限。按「每个分片」单独计时：调大只是让每个分片白等更久；卡死根因通常是多对多(N:N)笛卡尔积 join，应先回 Step2 修正「目标匹配列」或交由系统自动跳过，而非放大超时。',
    fields: [
      {
        key: 'pipeline.rmlmapper.timeout',
        label: '子进程执行超时(秒)',
        description: 'SDM-RDFizer/RMLMapper 每个分片子进程的执行超时秒数，超时即中止并报错（默认 3600 = 1 小时，范围 60~86400）',
        type: 'number',
        min: 60,
        max: 86400,
        defaultText: '3600',
      },
    ],
  },
  {
    group: '本体实例化',
    title: '生成引擎并发数',
    intro: '实例化 pipeline（整表读取 + CSV 导出 + 生成引擎子进程）同时运行的最大任务数。单任务峰值内存 ≈ server 堆内几百 MB~1GB + 1 个 RMLMapper/SDM-RDFizer 子进程（默认 -Xmx4g）。并发越高吞吐越大，但内存线性叠加，调大前必须确认容器内存足够。',
    fields: [
      {
        key: 'pipeline.rmlmapper.concurrency',
        label: '最大并发任务数',
        description: '同时运行的生成任务数（默认 2，范围 1~50，保存后立即生效）。内存关系：容器内存需 ≥ 理论峰值 + 10~20% 非堆/系统余量，理论峰值 = server JVM 堆(compose 默认 8g) + 并发数 × 子进程堆(4g)。参考：并发1≈14g、并发2≈18g、并发4≈26g、并发8≈42g；并发越高内存线性叠加（并发 50 理论峰值达 208g），内存不足会 OOM，此时应调回 1 恢复串行',
        type: 'number',
        min: 1,
        max: 50,
        defaultText: '2',
      },
    ],
  },
  {
    group: '本体提取合并',
    title: '数据属性 label 去重合并',
    intro: '本体提取后处理：概念层（MD）与表结构列层对同一业务字段用词不同（如「台区编号」vs「台区编码」）时，按同义后缀归一化后合并为一条数据属性，避免重复属性导致实例化丢列。',
    fields: [
      {
        key: 'ontology.merge.label-synonym-groups',
        label: '同义后缀组',
        description: '分号分隔组、组内逗号分隔，组内后缀视为同一字段后缀，归一化到组内首个 token。例「编号,编码」使「台区编号」「台区编码」归并为一条；「名称,名字」同理。留空则关闭同义归一化、仅精确 label 合并',
        type: 'string',
        defaultText: '编号,编码;名称,名字',
      },
      {
        key: 'ontology.merge.label-redundant-suffixes',
        label: '冗余限定后缀',
        description: '合并前先剥离的冗余限定后缀（逗号分隔）。例「全称」使「台区名称全称」归一化为「台区名称」。留空则不剥离',
        type: 'string',
        defaultText: '全称',
      },
    ],
  },
  {
    group: 'SHACL约束检查',
    title: 'SHACL 校验',
    intro: 'SHACL 约束校验相关参数。',
    fields: [
      {
        key: 'shacl.instance.b1.max-chars',
        label: '实例 b1 校验最大字符数',
        description: 'SHACL 实例校验时单个值允许的最大字符数（默认 5000000）',
        type: 'number',
        min: 1000,
        max: 50000000,
        defaultText: '5000000',
      },
      {
        key: 'shacl.instance.max-validate-triples',
        label: '实例级校验三元组数上限',
        description: '实例库三元组数超过该值时跳过在线 SHACL 校验（Jena SHACL 会整图物化进堆，超大库直接 OOM；数据仍可浏览与 SPARQL 查询），默认 1000000',
        type: 'number',
        min: 10000,
        max: 50000000,
        defaultText: '1000000',
      },
    ],
  },
  {
    group: '本体推理配置',
    title: 'SWRL 规则推理物化',
    intro: 'Pellet/SWRL 规则前向链推理的模型规模上限。实例库三元组数未超该值则整图读进堆内存做完整推理；超过则改走「规则相关投影」的增量推理（只加载目标类实例 + 规则体/头涉及的属性三元组），避免把整库读进堆内存 OOM。',
    fields: [
      {
        key: 'reasoning.max-materialize-triples',
        label: '推理物化模型规模上限',
        description: '实例库三元组数超过该值即改走规则相关投影的增量推理（默认 3000000）。增量投影路径按 40 万/批推理，内存显著低于全量；调大须保证 JVM 堆足够：内存 Model 单份约 0.5~1KB/三元组，推理流水线含基础模型 + 溯源快照 + 推断结果 + gRPC 转换等多份副本，100 万三元组峰值约 1.5~5GB。\n建议上限（按 JVM 堆）：\n4 GB → ~100 万\n8 GB → ~300 万（默认）\n16 GB → ~500 万\n32 GB → ~1000 万',
        type: 'number',
        min: 100000,
        max: 50000000,
        defaultText: '3000000',
      },
      {
        key: 'reasoning.max-projection-hops',
        label: '跨主语对象属性链扩展跳数',
        description: '增量推理投影中跨主语对象属性 join 的最大扩展跳数（默认 1）。0=只投目标实例不扩展邻居；1=覆盖 ?x p ?y 且读 ?y 数据的一跳 join；2=覆盖两跳链，以此类推。每多一跳会多一次全库流式扫描，1.5 亿级库跳数过大会明显变慢，上限 5',
        type: 'number',
        min: 0,
        max: 5,
        defaultText: '1',
      },
      {
        key: 'reasoning.oxirs-max-bindings-per-rule',
        label: 'OxiRS 单规则中间绑定数上限',
        description: 'OxiRS 前向链推理中单条 SWRL 规则匹配过程中的最大绑定组合数，超过即跳过该规则防止笛卡尔积 OOM（默认 10000000）。正常大聚合规则被误跳过时可调大；自连接规则（同类型绑定到多个变量，如 ?a ?b 同型且 notEqual）应靠 BC 惰性求值规避，而非放大此值',
        type: 'number',
        min: 100000,
        max: 200000000,
        defaultText: '10000000',
      },
      {
        key: 'oxirs.fc.forward-chain-deadline-seconds',
        label: 'OxiRS 前向链单次请求超时（秒）',
        description: '单次发给 OxiRS 的前向链 gRPC 请求最长等待时间（默认 900，范围 60–3600）。百万级三元组的大块推理可能超过默认值；超时后会自动按主体拆半重试一次，仍超时则整块兜底 Jena（极慢，通常推不出结果）。修改后推理锁等待超时自动取「本值 + 120 秒」，避免锁先于 gRPC deadline 释放打断在途推理',
        type: 'number',
        min: 60,
        max: 3600,
        defaultText: '900',
      },
      {
        key: 'reasoning.swrl-max-iterations',
        label: 'OxiRS 前向链迭代上限',
        description: 'OxiRS 前向链推理的迭代轮数上限（默认 10）。实际发送给 OxiRS 的 max_iter 取该值与 FC 规则依赖链深度（r1 后件属性被 r2 前件消费算一层依赖）的较大者：链式规则比配置更深时自动抬升，避免欠推导；OxiRS 到 fixpoint 会自动提前收敛，收敛库多留余量不增加轮次，仅兜底依赖图看不见的链',
        type: 'number',
        min: 1,
        max: 100,
        defaultText: '10',
      },
      {
        key: 'reasoning.swrl-multi-valued-properties',
        label: 'SWRL 多值属性清单',
        description: '逗号分隔的属性 IRI 或短名，命中该清单的数据属性在推理写回时保留 SWRL 规则推导出的全部值（不按「数值留最大 / 字符串留最高优先级」坍缩为单值，也不注入默认 0）。用于一个主体对应多个值的场景（如多个标签、多个关联设备、多个诊断结论）。留空则维持单值语义（现状）。属性 IRI 可写完整 IRI，也可只写短名（# 或 / 之后的部分），如「hasTag」',
        type: 'string',
        defaultText: '',
      },
    ],
  },
  {
    group: '本体库TDB2存储配置',
    title: 'TDB2 存储写入',
    intro: '本体实例数据 TDB2 持久化的写入批处理参数（覆盖写旧图的分批删除与流式加载共用）。',
    fields: [
      {
        key: 'tdb2.write.batch-size',
        label: '单批写入三元组数',
        description: 'TDB2 流式写入每批提交的三元组数（默认 1000000）。调小可降低单事务内存峰值，但会增多事务次数；调大可减少提交开销但增加单事务内存占用',
        type: 'number',
        min: 10000,
        max: 5000000,
        defaultText: '1000000',
      },
    ],
  },
  {
    group: '本体库TDB2存储配置',
    title: '时间字面量时区',
    intro: '无时区 datetime 是否补北京时间 +08:00（默认关）。控制实例化加载、SWRL 推理写回、OWL 导入、TTL 文本修复四处的时间字面量口径。',
    fields: [
      {
        key: 'tdb2.datetime.append-beijing-offset',
        label: 'datetime 补北京时间 +08:00',
        description: '开启后，无时区的 xsd:dateTime / xsd:dateTimeStamp 字面量统一补 +08:00（北京时间）；关闭则全程 naive（无时区）裸存，实例化/规则/查询口径一致。默认关闭。注意：只影响之后新加载/写回的数据，存量已带 +08:00 的旧数据需重新加载实例才会按新口径覆盖',
        type: 'boolean',
        defaultValue: false,
      },
    ],
  },
  {
    group: '本体库TDB2存储配置',
    title: 'TDB2 批量装载（tdbloader）',
    intro: '超大实例文件（数千万~上亿三元组）走 tdb2.tdbloader 离线批量装载（排序 + 自底向上建索引）。总超时防止大库未完成被误杀；输出停滞阈值用于区分「慢但仍在推进」与「真卡死」。',
    fields: [
      {
        key: 'tdb2.bulk-load.enabled',
        label: '启用离线批量装载',
        description: '开关（默认开）。开启时超大实例文件走 tdb2.tdbloader 离线批量装载（排序 + 自底向上建索引）；关闭则退回逐条流式写入，仅用于对比/排障，大库会慢一个数量级。保存后下一次装载生效',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'tdb2.bulk-load.timeout-minutes',
        label: '单次装载总超时（分钟）',
        description: 'tdb2.tdbloader 单次批量装载的总超时分钟数（默认 720 = 12 小时，范围 10~10080）。157M 三元组量级 Data+Index 两阶段全程可超 6h，Index 尾部建索引越建越慢，调大防止大库被误杀',
        type: 'number',
        min: 10,
        max: 10080,
        defaultText: '720',
      },
      {
        key: 'tdb2.bulk-load.stall-timeout-minutes',
        label: '输出停滞阈值（分钟）',
        description: '超过该时长无任何 stdout 输出即判卡死强杀（默认 60，范围 5~720）。心跳只能看到子进程「活着」，此阈值用 last-output 时间做二次判据，区分「慢」与「真卡死」',
        type: 'number',
        min: 5,
        max: 720,
        defaultText: '60',
      },
      {
        key: 'tdb2.bulk-load.loader',
        label: '装载器类型',
        description: 'auto（默认）= 先判断内存：本次子进程堆能装下 basic 的内存排序（按 basic-bytes-per-triple 估算，默认 128 B/三元组，235M≈28G）时选 basic（最快，顺序建索引）；否则探测磁盘随机写能力，慢盘选 phased、快盘选 parallel（探测失败回退 phased）。basic = 内存排序后顺序建索引，不受随机写 IOPS 拖累但吃堆，堆不足会自动回退 phased 重试一次；phased = 回放一次一棵树、独占缓存与 IOPS，慢盘稳；parallel = 无回放但三棵树抢同一块盘 IOPS，慢盘退化更狠（仅快盘可用）',
        type: 'select',
        defaultText: 'auto',
        options: [
          { value: 'auto', label: 'auto（自动探测磁盘，默认）' },
          { value: 'phased', label: 'phased（串行回放，慢盘稳）' },
          { value: 'parallel', label: 'parallel（并发构建，快盘可用）' },
          { value: 'basic', label: 'basic（内存排序）' },
          { value: 'sequential', label: 'sequential（顺序构建）' },
          { value: 'light', label: 'light（轻量）' },
        ],
      },
      {
        key: 'tdb2.bulk-load.basic-bytes-per-triple',
        label: 'basic 判定系数（字节/三元组）',
        description: 'auto 判断能否用 basic 内存排序时的经验堆占用（默认 128，范围 64~256）。235M 三元组 ×128B ≈ 28G；调低更积极选 basic（更快），但堆不足会 OOM，随后自动回退 phased 重试一次（先失败再重跑，耗时增加）。Jena 官方经验约 146（235M≈32G）；实际占用取决于唯一节点数/字面量长度，可按实测调',
        type: 'number',
        min: 64,
        max: 256,
        defaultText: '128',
      },
      {
        key: 'tdb2.bulk-load.heap-gb',
        label: '装载器子进程最大堆（GB，0=自动）',
        description: 'tdb2.tdbloader 子进程的最大堆内存（0=自动：取「容器上限×3/4−2G」与「MemAvailable−主进程堆−预留」的较小者，clamp [2,48]）。注意：本项只是「单次上限」，不是预算来源——实际授予 = min(本值, 容器 cgroup 单次堆上限, 节点预算 − 生成预留 − 小任务车道预留)，因此仅填 48 并不一定能拿到 48G，右侧会显示「空闲时预计授予」。要让大堆真正可用请同时设置 node-budget-gb。对任何装载器生效；basic 内存排序、parallel 并发构建都吃堆（不足 OOM），basic 235M 按默认判定系数约需 ~28GB（官方经验 ~32GB）。64G 机器想稳定跑 basic：优先设 node-budget-gb≈40（会跳过 MemAvailable 推导）',
        type: 'number',
        min: 0,
        max: 64,
        defaultText: '0',
      },
      {
        key: 'tdb2.bulk-load.max-concurrent',
        label: '批量装载并发上限',
        description: '节点级并发上限（默认 2，范围 1~8）。不同租户可并行装载，同租户始终串行（TDB2 单写者 + tdb.lock）。槽位按「大任务车道 1 个 + 小任务车道 N−1 个」分配；并发装载共享节点内存预算，预算不足排队（可取消），不会各自按 MemAvailable 抢导致整机 OOM。设 1 即串行（可选，不是默认）',
        type: 'number',
        min: 1,
        max: 8,
        defaultText: '2',
      },
      {
        key: 'tdb2.bulk-load.small-job-heap-gb',
        label: '小任务车道堆上限（GB）',
        description: '估算 basic 需要堆 ≤ 本值（默认 4，范围 2~64）的装载走小任务车道，可与大任务并行、不被 6 小时大装载堵死；大装载拿节点剩余预算，但不能挤占该上限以下的空间',
        type: 'number',
        min: 2,
        max: 64,
        defaultText: '4',
      },
      {
        key: 'tdb2.bulk-load.node-budget-gb',
        label: '节点装载堆预算（GB，0=自动）',
        description: '本节点所有并发装载子进程可用的堆总量（GB，0=自动，范围 0~256）。专用大内存机器可显式设置（如 64G 物理机设 48 左右，其中约 8G 为并发生成预留、装载器净得约 40G；单次堆还受容器上限×3/4−2 约束，60G 容器约 43G 封顶），跳过 MemAvailable 推导、把内存尽量分给装载；会先扣除「并发生成预留」gen-reserve-gb，必须保证「节点预算 + 主进程堆 + 其它容器」不超过物理内存',
        type: 'number',
        min: 0,
        max: 256,
        defaultText: '0',
      },
      {
        key: 'tdb2.bulk-load.memory-reserve-gb',
        label: '自动预算预留（GB，0=自动）',
        description: '自动推导节点装载预算时，预留给主进程增长 + OS 的内存（GB，0=自动=主进程最大堆 + max(3G, 容器上限×12.5%)，范围 0~128）。按容器上限 12.5% 预留是给可能并发的 RMLMapper 等子进程留余量；专用机器可调小（如 64G 设 8~10）以释放更多内存给装载；设置后会替代上述自动口径。node-budget-gb>0 时本项不生效',
        type: 'number',
        min: 0,
        max: 128,
        defaultText: '0',
      },
      {
        key: 'tdb2.bulk-load.gen-reserve-gb',
        label: '并发生成预留（GB，0=自动）',
        description: '显式 node-budget-gb 时，从节点装载预算中扣除的「并发生成/compact 预留」（GB，0=自动=max(3G, 容器上限×12.5%)，范围 0~128）。装载期间若有 RMLMapper 生成任务并发，预留内存可避免它们 OOM；pipeline.rmlmapper.concurrency>1 或显式调大 RML 子进程堆时应显式设置（如 2×RML 堆）。自动预算路径已内置同口径预留，本项不生效；0=自动不可关闭，要尽量少留设 1',
        type: 'number',
        min: 0,
        max: 128,
        defaultText: '0',
      },
      {
        key: 'tdb2.bulk-load.iops-threshold',
        label: '快慢盘探测阈值（等效 IOPS）',
        description: 'auto 装载器判快慢盘的阈值（默认 15000，范围 1000~200000）。探测值低于此判慢盘选 phased、高于判快盘选 parallel。本探测口径带 fsync（非 fio 的 O_DIRECT），数值偏小；调低更偏向 parallel、调高更偏向 phased',
        type: 'number',
        min: 1000,
        max: 200000,
        defaultText: '15000',
      },
      {
        key: 'tdb2.bulk-load.io-throttle-ratio',
        label: '装载写 IOPS 占比（有 Notebook 时）',
        description: '宿主机 docker/io-throttle.sh 读取：存在 jupyter-* 用户容器时，ontomind-server 写 IOPS 上限 = 磁盘写 IOPS × 本比例（默认 0.7，范围 0.1~1.0）。剩余部分留给 Docker create / 容器启动 / Postgres / MinIO，避免 Notebook 打开卡超时。修改后脚本下次 apply/watch 生效',
        type: 'number',
        min: 0.1,
        max: 1,
        step: 0.05,
        precision: 2,
        defaultText: '0.7',
      },
      {
        key: 'tdb2.bulk-load.io-throttle-ratio-idle',
        label: '装载写 IOPS 占比（无 Notebook 时）',
        description: '没有 jupyter-* 用户容器时使用（默认 0.9，范围 0.1~1.0）：装载可占盘 90%，其余留给 Docker create 等。不建议设 1.0——装载占满 100% 时 create 会被拖过 60s，留下同名孤儿容器。注意：关闭浏览器不会停用户容器（shutdown_on_logout=False），要真正进入空闲需在 Hub 里停止服务器或让容器退出；脚本 watch 模式会每几秒自动在 0.7/0.9 之间切换',
        type: 'number',
        min: 0.1,
        max: 1,
        step: 0.05,
        precision: 2,
        defaultText: '0.9',
      },
    ],
  },
  {
    group: '本体库TDB2存储配置',
    title: 'TDB2 压缩整理Compact',
    intro: 'TDB2 是 append-only 存储，覆盖/删除的历史死三元组会一直堆积，需定期 compact 回收。compact 为离线操作，执行期间 TDB2 请求会短暂排队。',
    compactAction: true,
    fields: [
      {
        key: 'tdb2.compact.enabled',
        label: '定时压缩整理开关',
        description: '开启后按下方执行时间每天自动压缩整理一次（默认凌晨 3 点低峰）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'tdb2.compact.schedule-time',
        label: '执行时间（HH:mm，可多个）',
        description: '每天自动压缩整理的执行时间，24 小时制，支持添加多个时间点（逗号分隔，默认 03:00）',
        type: 'multiTime',
        defaultText: '03:00',
      },
      {
        key: 'tdb2.compact.midflight-free-space-floor-gib',
        label: '运行中磁盘安全下限（GiB）',
        description: '压缩期间可用空间跌破此值即强杀子进程中止，防止峰值叠加并发写入把盘写满到 100%（默认 5 GiB）',
        type: 'number',
        min: 1,
        max: 1024,
        defaultText: '5',
      },
      {
        key: 'tdb2.compact.retry-delay-minutes',
        label: '跳过补跑间隔（分钟）',
        description: '定时压缩因批量装载/推理物化占用而跳过时，不再作废当天，而是延迟该分钟数后自动补跑（默认 30）',
        type: 'number',
        min: 5,
        max: 1440,
        defaultText: '30',
      },
      {
        key: 'tdb2.compact.retry-max-attempts',
        label: '单轮最多补跑次数',
        description: '一次计划窗口内最多补跑次数（默认 8，约 间隔×8）；超过则放弃本轮，等下一次定时压缩。装载/推理持续更久时按需调大',
        type: 'number',
        min: 1,
        max: 48,
        defaultText: '8',
      },
      {
        key: 'tdb2.delete.pause-during-load',
        label: '装载期间暂停旧图删除',
        description: '开启后批量/流式装载全程（含 NT 生成）不执行旧图后台删除，单次装载的磁盘 IO 干扰最小；关闭（默认）则利用 NT 生成窗口并行清理，减少下一轮 tdbloader 的整库索引量。注意：tdbloader 窗口租户被独占，无论开关如何本进程都无法删除，删除只会在 NT 生成窗口或装载结束后执行',
        type: 'boolean',
        defaultValue: false,
      },
    ],
  },
  {
    group: '决策审计配置',
    title: '决策审计',
    intro: '决策审计的归档与保留策略。',
    archiveAction: true,
    fields: [
      {
        key: 'decision.audit.archive-enabled',
        label: '自动归档开关',
        description: '开启后平台定时将过期决策自动归档到非结构化数据管理',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'decision.audit.retention-days',
        label: '归档保留天数',
        description: '决策记录保留超过该天数后自动归档（默认 30）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '30',
      },
    ],
  },
  {
    group: 'Dots（主动值守 + 建模）',
    title: '系统监控告警',
    intro: 'Dots 主动值守「日志告警·系统类」的 AI 分析与历史数据保留策略：容器日志告警每 5 分钟扫描落库，超期自动清理。',
    fields: [
      {
        key: 'monitor.container-alert.ai-analysis-enabled',
        label: '容器日志告警 AI 分析开关',
        description: '开启后扫描到新的 ERROR 容器日志告警会自动调用大模型生成标题/摘要/建议；关闭则不再主动消耗 token，仅保留原始日志告警（默认开）',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'monitor.container-alert.retention-days',
        label: '告警保留天数',
        description: '容器日志告警历史数据保留超过该天数后自动清理（默认 30 天，最多 1 个月）',
        type: 'number',
        min: 1,
        max: 30,
        defaultText: '30',
      },
    ],
  },
  {
    group: 'Dots（主动值守 + 建模）',
    title: '聊天会话历史',
    intro: '聊天会话历史（含主动值守、交互式本体建模、本体智能体）的自动清理保留策略：系统每天凌晨 3:30 定时清理超期会话及其消息。',
    fields: [
      {
        key: 'chat.session.retention-days',
        label: '会话保留天数',
        description: '聊天会话及消息更新后保留超过该天数即自动清理（默认 30 天）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '30',
      },
    ],
  },
  {
    group: '本体智能体（Hermes）',
    title: '日程任务输出历史',
    intro: '本体智能体日程（定时任务）「任务输出窗口」的历史记录保留策略：系统每天凌晨 3:40 逐条清理超过保留天数的输出消息，保留会话与日程本身。',
    fields: [
      {
        key: 'agent.schedule.output-retention-days',
        label: '输出历史保留天数',
        description: '任务输出窗口的历史消息保留超过该天数后自动清理（默认 30 天）',
        type: 'number',
        min: 1,
        max: 3650,
        defaultText: '30',
      },
    ],
  },
  {
    group: 'Redis缓存配置',
    title: 'Redis 持久化',
    intro: 'Redis 实例的持久化策略（AOF 追加日志 + RDB 快照）。保存后立即下发到 Redis 并写入 /data/redis.conf，Redis 容器重启后仍保留。',
    fields: [
      {
        key: 'redis.persistence.appendonly',
        label: 'AOF 持久化开关',
        description: 'AOF（Append Only File）每秒追加写命令，重启后优先据此恢复（默认开）。关闭后仅靠 RDB 快照，重启可能丢失两次快照间的写入',
        type: 'boolean',
        defaultValue: true,
      },
      {
        key: 'redis.persistence.appendfsync',
        label: 'AOF 刷盘频率',
        description: 'always = 每次写同步刷盘（最安全、最慢）；everysec = 每秒刷盘（默认，最多丢 1 秒）；no = 交给操作系统（最快、可能丢更多）',
        type: 'select',
        defaultText: 'everysec',
        options: [
          { value: 'always', label: 'always（每次写同步）' },
          { value: 'everysec', label: 'everysec（每秒，默认）' },
          { value: 'no', label: 'no（交给操作系统）' },
        ],
      },
      {
        key: 'redis.persistence.save',
        label: 'RDB 快照触发点',
        description: '「秒 写次数」多组空格分隔，如 3600 1 300 100 60 10000 表示 1 小时 1 次写 / 5 分钟 100 次写 / 1 分钟 10000 次写时快照；填 off 关闭快照',
        type: 'string',
        defaultText: '3600 1 300 100 60 10000',
      },
    ],
  },
  {
    group: 'OxiRS 分批与日期分区',
    title: 'OxiRS 分批与日期分区',
    intro: 'OxiRS 单批请求上限与 SWRL 日期分区参数，运行时保存即生效（OxiRS 端 frame/内存仍需重启 OxiRS 容器）。',
    fields: [
      {
        key: 'oxirs.batch.max-triples-per-batch',
        label: '单批三元组上限',
        description: '单批发给 OxiRS 的最大三元组数（默认 3000000）。须 ≤ OxiRS 端 OXIRS_MAX_BASE_TRIPLES（当前 4000000），并保证引擎内存足够',
        type: 'number',
        min: 100000,
        max: 10000000,
        defaultText: '3000000',
      },
      {
        key: 'oxirs.batch.max-block-bytes',
        label: '单批字节预算（字节）',
        description: '单批请求的序列化字节预算（默认 1073741824 = 1GB）。实际有效预算 = min(本值, OxiRS frame - 1/8 余量) ≈ 896MB；OxiRS MAX_MESSAGE_BYTES 已提升到 1GB',
        type: 'number',
        min: 16777216,
        max: 2000000000,
        defaultText: '1073741824',
      },
      {
        key: 'reasoning.swrl.date-key-patterns',
        label: '日期键谓词匹配模式',
        description: '本地名包含任一 pattern（逗号分隔，大小写不敏感）即视为日期属性，用于超预算分量按天分区。默认 date,time',
        type: 'string',
        defaultText: 'date,time',
      },
      {
        key: 'reasoning.swrl.date-key-properties',
        label: '显式日期键属性',
        description: '额外指定日期属性（逗号分隔，完整 URI 或本地名）。用于 statDay/rq 这类本地名不含 date/time 的列',
        type: 'string',
        defaultText: '',
      },
      {
        key: 'reasoning.swrl.date-block-overlap-days',
        label: '日期分区重叠天数',
        description: '块边界保留最近 N 天作为重叠（默认 1），支持 D 与 D+N 规则；规则里的 dateAdd 常量会自动探测并取较大值',
        type: 'number',
        min: 0,
        max: 31,
        defaultText: '1',
      },
      {
        key: 'reasoning.swrl.max-overlap-days',
        label: '自动探测窗口上限（天）',
        description: '规则 dateAdd/dateDiff 自动探测出的跨天窗口上限（默认 31），防止超大窗口把重叠数据撑爆',
        type: 'number',
        min: 1,
        max: 3660,
        defaultText: '31',
      },
      {
        key: 'reasoning.swrl.max-days-per-subject',
        label: '多日期主体最多复制天数',
        description: '同一主体带多个日期时最多复制进几个日期组（默认 31），防止跨年维表被复制成海量块',
        type: 'number',
        min: 1,
        max: 3660,
        defaultText: '31',
      },
      {
        key: 'reasoning.swrl.no-date-context-max-bytes',
        label: '无日期上下文字节上限',
        description: '日期分区时无日期主体作为本地上下文复制进每个日块的字节上限（默认 4194304 = 4MB），超限改为独立分组',
        type: 'number',
        min: 0,
        max: 1073741824,
        defaultText: '4194304',
      },
      {
        key: 'reasoning.swrl.global-context-max-bytes',
        label: '全局引用上下文字节上限',
        description: '孤立主体（全局引用）复制进每个块的字节上限（默认 8388608 = 8MB），超限改为独立分组',
        type: 'number',
        min: 0,
        max: 1073741824,
        defaultText: '8388608',
      },
      {
        key: 'reasoning.swrl.dimension-class-max-instances',
        label: '维表类实例数阈值',
        description: '规则 body 引用、且非 head 目标类、实例数不超过此值的类视为维表（默认 2000），其无日期实例始终随每个日块复制；0=关闭',
        type: 'number',
        min: 0,
        max: 100000,
        defaultText: '2000',
      },
      {
        key: 'reasoning.swrl.dimension-context-max-bytes',
        label: '维表上下文复制预算',
        description: '维表实例随每个日块复制的字节上限（默认 33554432 = 32MB），超限退化为独立分组',
        type: 'number',
        min: 0,
        max: 1073741824,
        defaultText: '33554432',
      },
      {
        key: 'reasoning.swrl.exclude-aggregate-subjects-from-date-replication',
        label: '聚合目标类主体不跨天复制',
        description: '开启时聚合规则目标类主体不参与多日期/本地上下文复制，避免聚合头在多块各算一次后被求和（默认开启）',
        type: 'boolean',
        defaultValue: true,
      },
    ],
  },
];

function formatBytes(bytes: number): string {
  if (!bytes) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let i = 0;
  let v = bytes;
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v.toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
}

// 搜索命中高亮：仅高亮首个命中片段（忽略大小写）
function highlight(text: string, query: string): React.ReactNode {
  const q = query.trim();
  if (!q) return text;
  const idx = text.toLowerCase().indexOf(q.toLowerCase());
  if (idx < 0) return text;
  return (
    <>
      {text.slice(0, idx)}
      <mark style={{ background: '#ffe58f', padding: 0 }}>{text.slice(idx, idx + q.length)}</mark>
      {text.slice(idx + q.length)}
    </>
  );
}

// 计算字段的「出厂默认值」，供「回退默认」一键恢复
function fieldDefault(f: FieldDef): number | boolean | string | string[] | undefined {
  switch (f.type) {
    case 'boolean':
      return f.defaultValue ?? false;
    case 'multiSelect':
      return (f.defaultText ?? '').split(',').map((s) => s.trim()).filter(Boolean);
    case 'multiTime':
      return (f.defaultText ?? '').split(',').map((s) => s.trim()).filter(Boolean);
    case 'defaultSkills':
      return []; // 全部禁用
    case 'number':
      return f.defaultText != null && f.defaultText !== '' ? Number(f.defaultText) : undefined;
    case 'string':
    case 'select':
      return f.defaultText ?? '';
    default:
      return undefined;
  }
}

const SystemConfigParams: React.FC = () => {
  const [form] = Form.useForm();
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [archiving, setArchiving] = useState(false);
  const [compacting, setCompacting] = useState(false);
  const [compactStatus, setCompactStatus] = useState<Tdb2CompactStatus | null>(null);
  const [compactLogOpen, setCompactLogOpen] = useState(false);
  const [liveStatus, setLiveStatus] = useState<Tdb2CompactStatus | null>(null);
  const [defaultSkills, setDefaultSkills] = useState<{ value: string; label: string; category: string }[]>([]);
  const [checkedSkillsByKey, setCheckedSkillsByKey] = useState<Record<string, string[]>>({});
  const pollTimerRef = useRef<number | null>(null);
  const logRef = useRef<HTMLDivElement | null>(null);
  const [query, setQuery] = useState('');
  const [activeSection, setActiveSection] = useState<string>('');
  // TDB2 批量装载「0=自动」参数的当前环境估算值（只读展示）
  const [bulkAuto, setBulkAuto] = useState<Tdb2BulkLoadAutoValues | null>(null);
  const [bulkAutoLoading, setBulkAutoLoading] = useState(false);
  const [bulkAutoAt, setBulkAutoAt] = useState<Date | null>(null);

  /** 重新拉取「0=自动」参数的当前环境估算值（页面加载、保存后、点「刷新估算」时调用）。 */
  const refreshBulkAuto = useCallback(async () => {
    setBulkAutoLoading(true);
    try {
      setBulkAuto(await getTdb2BulkLoadAutoValues());
      setBulkAutoAt(new Date());
    } catch {
      // 旧后端/接口不可用时静默降级，不影响配置加载与保存
      setBulkAuto(null);
      setBulkAutoAt(null);
    } finally {
      setBulkAutoLoading(false);
    }
  }, []);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      // 拉取系统默认技能全集（供「系统默认技能」动态勾选，非静态选项）
      let skillsList: { value: string; label: string; category: string }[] = [];
      try {
        const resp = await fetch(`${AGENT_API_BASE}/hermes/default-skills`, { headers: hermesHeaders() });
        if (resp.ok) {
          const data = await resp.json();
          skillsList = (Array.isArray(data) ? data : [])
            .map((s: any) => {
              const name = String(s?.name ?? '').trim();
              if (!name) return null;
              const desc = String(s?.description ?? '').trim();
              const category = String(s?.category ?? '').trim();
              return { value: name, label: desc ? `${name} — ${desc}` : name, category };
            })
            .filter((s): s is { value: string; label: string; category: string } => s !== null);
        }
      } catch { /* agent 不可达时降级为空列表，不影响其它配置加载 */ }
      setDefaultSkills(skillsList);

      const list = await getSystemConfigs();
      // 「0=自动」参数的当前环境估算值（只读；失败不影响配置加载与保存）
      await refreshBulkAuto();
      const map: Record<string, string> = {};
      list.forEach((c) => { map[c.configKey] = c.configValue; });
      const values: Record<string, number | boolean | string | string[] | undefined> = {};
      SECTIONS.forEach((s) => s.fields.forEach((f) => {
        const raw = map[f.key];
        if (f.type === 'boolean') {
          // 布尔字段：未配置时回退到后端默认值，避免 Switch 空值被误存为 false
          values[f.key] = (raw == null || raw === '') ? (f.defaultValue ?? false) : (raw === 'true');
        } else if (f.type === 'string' || f.type === 'select') {
          // 字符串/下拉字段：未配置时回退到后端默认文本
          values[f.key] = (raw == null || raw === '') ? (f.defaultText ?? '') : raw;
        } else if (f.type === 'multiSelect' && f.key === KB_TOOLS_KEY) {
          // KB 工具开关：勾选=打开；存储值为禁用名单（取反）。哨兵 none=全部启用（默认）、all=全部禁用。
          const all = KB_TOOL_OPTIONS.map((o) => o.value);
          const rawTrim = (raw ?? '').trim();
          if (raw == null || rawTrim === '' || rawTrim === DISABLED_SKILLS_NONE_SENTINEL) {
            values[f.key] = [...all];      // 未配置 / 空 / none = 全部启用
          } else if (rawTrim === DISABLED_SKILLS_ALL_SENTINEL) {
            values[f.key] = [];            // all = 全部禁用
          } else {
            const disabled = rawTrim.split(',').map((s) => s.trim()).filter(Boolean);
            values[f.key] = all.filter((n) => !disabled.includes(n));
          }
        } else if (f.type === 'multiSelect') {
          // 多选字段：逗号分隔，none 哨兵 = 空（全不启用）
          const def = (f.defaultText ?? '').split(',').map((s) => s.trim()).filter(Boolean);
          if (raw == null || raw === '') values[f.key] = def;
          else if (raw.trim() === 'none') values[f.key] = [];
          else values[f.key] = raw.split(',').map((s) => s.trim()).filter(Boolean);
        } else if (f.type === 'multiTime') {
          // 执行时间列表：逗号分隔 HH:mm，未配置回退默认值
          const def = (f.defaultText ?? '').split(',').map((s) => s.trim()).filter(Boolean);
          if (raw == null || raw === '') values[f.key] = def;
          else values[f.key] = raw.split(',').map((s) => s.trim()).filter(Boolean);
        } else if (f.type === 'defaultSkills') {
          // 勾选=启用；存储值为禁用名单（逗号分隔），哨兵 all=全部禁用（默认）、none=全部启用
          // Hermes 与 Dots 各自独立一套（按 f.key 区分），共用同一份技能全集 skillsList。
          const full = skillsList.map((s) => s.value);
          const rawTrim = (raw ?? '').trim();
          let checked: string[];
          if (raw == null || rawTrim === '' || rawTrim === DISABLED_SKILLS_ALL_SENTINEL) {
            checked = [];            // 未配置 / 空 / all = 全部禁用（与后端 getString 空值回退默认 all 对齐）
          } else if (rawTrim === DISABLED_SKILLS_NONE_SENTINEL) {
            checked = [...full];      // none = 全部启用
          } else {
            const disabled = rawTrim.split(',').map((s) => s.trim()).filter(Boolean);
            checked = full.filter((n) => !disabled.includes(n));
          }
          setCheckedSkillsByKey((prev) => ({ ...prev, [f.key]: checked }));
        } else if (raw == null || raw === '') {
          values[f.key] = undefined;
        } else {
          const n = Number(raw);
          values[f.key] = Number.isNaN(n) ? undefined : n;
        }
      }));
      form.setFieldsValue(values);
    } catch { /* 拦截器已提示 */ }
    setLoading(false);
  }, [form, refreshBulkAuto]);

  useEffect(() => { load(); }, [load]);

  /** 「0=自动」参数的自动值：直接显示在输入框右侧 addon（页面加载/刷新估算时快照）。 */
  const bulkAutoAddon = (key: string): React.ReactNode => {
    const v = bulkAuto;
    if (!v) return undefined;
    switch (key) {
      case 'tdb2.bulk-load.heap-gb': {
        const effective = v.effectiveSingleLoadHeapGb ?? v.autoSingleLoadHeapGb;
        if (effective == null) return undefined;
        return v.estimatedGrantGb != null
          ? `单次上限 ≈ -Xmx${effective}g，空闲时大任务预计授予 ≈ -Xmx${v.estimatedGrantGb}g`
          : `单次上限 ≈ -Xmx${effective}g`;
      }
      case 'tdb2.bulk-load.node-budget-gb':
        return v.autoNodeBudgetGb != null ? `自动 ≈ ${v.autoNodeBudgetGb}G` : undefined;
      case 'tdb2.bulk-load.memory-reserve-gb':
        return v.autoMemoryReserveGb != null ? `自动 ≈ ${v.autoMemoryReserveGb}G` : undefined;
      case 'tdb2.bulk-load.gen-reserve-gb':
        return v.autoGenReserveGb != null ? `自动 ≈ ${v.autoGenReserveGb}G` : undefined;
      default:
        return undefined;
    }
  };

  /** 「0=自动」参数的上下文说明（具体自动值在输入框右侧 addon 展示，避免重复）。 */
  const bulkLoadAutoHint = (key: string): string => {
    const v = bulkAuto;
    if (!v) return '';
    const genReserve = v.autoGenReserveGb ?? '?';
    switch (key) {
      case 'tdb2.bulk-load.heap-gb':
        return `当前环境：容器上限 ${v.containerLimitGb ?? '?'}G，可用内存 ${v.memAvailableGb ?? '?'}G，cgroup 单次堆上限 ${v.cgroupMaxHeapGb ?? '?'}G；生效上限还受 node-budget-gb 约束，实际以装载日志为准`;
      case 'tdb2.bulk-load.node-budget-gb':
        return `自动预算 = 可用内存 − 主进程最大堆 ${v.mainHeapMaxGb ?? '?'}G − 生成预留 ${genReserve}G；实际以装载日志为准`;
      case 'tdb2.bulk-load.memory-reserve-gb':
        return `自动预留 = 主进程最大堆 ${v.mainHeapMaxGb ?? '?'}G + 生成预留 ${genReserve}G`;
      case 'tdb2.bulk-load.gen-reserve-gb':
        return `自动生成预留 = max(3G, 容器上限×12.5%) = ${genReserve}G`;
      default:
        return '';
    }
  };

  const refreshCompactStatus = useCallback(async () => {
    try {
      setCompactStatus(await getTdb2CompactStatus());
    } catch { /* 拦截器已提示 */ }
  }, []);

  useEffect(() => { refreshCompactStatus(); }, [refreshCompactStatus]);

  const stopPolling = useCallback(() => {
    if (pollTimerRef.current != null) {
      window.clearInterval(pollTimerRef.current);
      pollTimerRef.current = null;
    }
  }, []);

  const pollCompact = useCallback(async () => {
    try {
      const s = await getTdb2CompactStatus();
      setLiveStatus(s);
      if (!s.running) {
        stopPolling();
      }
    } catch { /* 拦截器已提示 */ }
  }, [stopPolling]);

  const startPolling = useCallback(() => {
    stopPolling();
    pollTimerRef.current = window.setInterval(pollCompact, 1500);
  }, [pollCompact, stopPolling]);

  // 卸载时清理轮询定时器
  useEffect(() => () => stopPolling(), [stopPolling]);

  // 日志更新时自动滚动到底部
  useEffect(() => {
    if (logRef.current) {
      logRef.current.scrollTop = logRef.current.scrollHeight;
    }
  }, [liveStatus?.logs]);

  const handleCloseCompactLog = useCallback(() => {
    stopPolling();
    setCompactLogOpen(false);
    refreshCompactStatus();
  }, [stopPolling, refreshCompactStatus]);

  const handleSave = async () => {
    try {
      const values = await form.validateFields();
      setSaving(true);
      const entries: Record<string, string> = {};
      Object.entries(values).forEach(([k, v]) => {
        // 空值不写入，保持后端默认值，避免把 undefined 序列化成 "undefined"
        if (v === undefined || v === null || v === '') return;
        // 多选：逗号串存储；全不勾选用 none 哨兵（区别于未配置回退默认值）
        if (Array.isArray(v)) {
          entries[k] = v.length === 0 ? 'none' : v.join(',');
          return;
        }
        entries[k] = String(v);
      });
      // KB 工具开关：勾选=打开，存储值=禁用名单（取反）。哨兵 none=全部启用、all=全部禁用。
      // 覆盖通用循环里把勾选值（启用集）直接 join 成的 CSV，改为存「未勾选」的禁用名单。
      {
        const kbArr = (Array.isArray(values[KB_TOOLS_KEY]) ? values[KB_TOOLS_KEY] : []) as string[];
        const all = KB_TOOL_OPTIONS.map((o) => o.value);
        const disabled = all.filter((n) => !kbArr.includes(n));
        if (disabled.length === 0) {
          entries[KB_TOOLS_KEY] = DISABLED_SKILLS_NONE_SENTINEL;   // 全部启用
        } else if (disabled.length === all.length) {
          entries[KB_TOOLS_KEY] = DISABLED_SKILLS_ALL_SENTINEL;    // 全部禁用
        } else {
          entries[KB_TOOLS_KEY] = disabled.join(',');
        }
      }
      // 系统默认技能：勾选=启用，存储值=禁用名单（取反）。哨兵 all=全部禁用、none=全部启用。
      // Hermes 与 Dots 各一个字段（key 不同，独立保存）；agent 不可达导致技能全集为空时跳过写入，避免误清空已保存的禁用名单。
      if (defaultSkills.length > 0) {
        SECTIONS.forEach((s) => s.fields.forEach((f) => {
          if (f.type !== 'defaultSkills') return;
          const enabled = new Set(checkedSkillsByKey[f.key] ?? []);
          const disabled = defaultSkills.map((sk) => sk.value).filter((n) => !enabled.has(n));
          if (disabled.length === 0) {
            entries[f.key] = DISABLED_SKILLS_NONE_SENTINEL;          // 全部启用
          } else if (disabled.length === defaultSkills.length) {
            entries[f.key] = DISABLED_SKILLS_ALL_SENTINEL;           // 全部禁用
          } else {
            entries[f.key] = disabled.join(',');
          }
        }));
      }
      // 执行时间列表：覆盖通用循环里空数组写成的 'none' 哨兵——空列表应回退后端默认而非存 'none'
      SECTIONS.forEach((s) => s.fields.forEach((f) => {
        if (f.type !== 'multiTime') return;
        const arr = (Array.isArray(values[f.key]) ? values[f.key] : []) as string[];
        if (arr.length > 0) {
          entries[f.key] = arr.join(',');
        } else {
          delete entries[f.key];
        }
      }));
      await updateSystemConfigs(entries);
      message.success('已保存，立即生效，无需重启服务');
      load();
    } catch { /* 校验失败或拦截器已提示 */ }
    setSaving(false);
  };

  const handleArchive = () => {
    Modal.confirm({
      title: '立即按保留期归档',
      content: '将超过保留期天数的决策转存到冷存储（MinIO），并从热存储列表移除。确定执行吗？',
      okText: '执行归档',
      cancelText: '取消',
      onOk: async () => {
        setArchiving(true);
        try {
          const n = await runRetentionArchive();
          if (n > 0) {
            message.success(`归档完成，共归档 ${n} 条决策`);
          } else {
            message.info('本次无需要归档的决策（可能没有超过保留期的记录，或自动归档开关已关闭）');
          }
        } catch { /* 拦截器已提示 */ }
        setArchiving(false);
      },
    });
  };

  const handleCompact = () => {
    Modal.confirm({
      title: '立即压缩整理 TDB2',
      content: '将离线回收 TDB2 存储中的死三元组，压缩期间 TDB2 相关请求会短暂排队，且与备份互斥。确定执行吗？',
      okText: '执行压缩',
      cancelText: '取消',
      onOk: async () => {
        setCompacting(true);
        try {
          const r = await runTdb2Compact();
          if (r.accepted) {
            message.success('压缩整理已开始');
          } else {
            // 已有任务进行中：仍打开日志面板实时查看进度
            message.info(r.reason || '已有压缩任务进行中');
          }
          setLiveStatus(null);
          setCompactLogOpen(true);
          startPolling();
          pollCompact();
        } catch { /* 拦截器已提示 */ }
        setCompacting(false);
      },
    });
  };

  const resetFieldToDefault = useCallback((f: FieldDef) => {
    if (f.type === 'defaultSkills') {
      setCheckedSkillsByKey((p) => ({ ...p, [f.key]: [] }));
      return;
    }
    form.setFieldsValue({ [f.key]: fieldDefault(f) });
  }, [form]);

  const resetSectionToDefault = useCallback((section: SectionDef) => {
    section.fields.forEach((f) => resetFieldToDefault(f));
  }, [resetFieldToDefault]);

  const handleUndo = useCallback(() => {
    Modal.confirm({
      title: '撤销未保存的修改',
      content: '将丢弃当前所有未保存的修改，重新加载已保存的配置。确定继续吗？',
      okText: '撤销',
      cancelText: '取消',
      onOk: async () => {
        await load();
        refreshCompactStatus();
      },
    });
  }, [load, refreshCompactStatus]);

  const q = query.trim().toLowerCase();
  const filteredSections = useMemo(() => {
    if (!q) {
      return SECTIONS.map((section, idx) => ({ section, idx, fields: section.fields }));
    }
    const out: { section: SectionDef; idx: number; fields: FieldDef[] }[] = [];
    SECTIONS.forEach((section, idx) => {
      const titleHit = section.title.toLowerCase().includes(q);
      const introHit = section.intro.toLowerCase().includes(q);
      const matched = section.fields.filter((f) =>
        f.label.toLowerCase().includes(q) ||
        f.key.toLowerCase().includes(q) ||
        f.description.toLowerCase().includes(q));
      if (titleHit || introHit) {
        out.push({ section, idx, fields: section.fields });
      } else if (matched.length > 0) {
        out.push({ section, idx, fields: matched });
      }
    });
    return out;
  }, [q]);

  // 按 GROUPS 顺序把命中的子类归组，过滤掉空组
  const groupedSections = useMemo(() => {
    const byGroup = new Map<string, { section: SectionDef; idx: number; fields: FieldDef[] }[]>();
    for (const item of filteredSections) {
      const list = byGroup.get(item.section.group) ?? [];
      list.push(item);
      byGroup.set(item.section.group, list);
    }
    return GROUPS.map((g) => ({ group: g, items: byGroup.get(g) ?? [] }))
      .filter((g) => g.items.length > 0);
  }, [filteredSections]);

  const navItems = useMemo(() => groupedSections.map(({ group, items }) => ({
    key: `grp-${group}`,
    label: (
      <span style={{ display: 'inline-flex', justifyContent: 'space-between', width: '100%', paddingRight: 8 }}>
        <span>{highlight(group, query)}</span>
        <span style={{ color: '#bfbfbf', fontSize: 12 }}>{items.length}</span>
      </span>
    ),
    children: items.map(({ section, idx, fields }) => ({
      key: `sec-${idx}`,
      label: (
        <span style={{ display: 'inline-flex', justifyContent: 'space-between', width: '100%', paddingRight: 8 }}>
          <span>{highlight(section.title, query)}</span>
          <span style={{ color: '#bfbfbf', fontSize: 12 }}>{fields.length}</span>
        </span>
      ),
    })),
  })), [groupedSections, query]);

  const scrollToSection = useCallback((idx: number) => {
    setActiveSection(`sec-${idx}`);
    document.getElementById(`config-section-${idx}`)?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  }, []);

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: 'calc(100vh - 96px)' }}>
      <div style={{ display: 'flex', alignItems: 'center', marginBottom: 16 }}>
        <div>
          <Typography.Title level={4} style={{ margin: 0 }}>系统配置参数</Typography.Title>
          <Typography.Text type="secondary" style={{ fontSize: 13 }}>
            集中管理平台级后台可配置参数，保存后立即生效，无需重启服务
          </Typography.Text>
        </div>
      </div>

      <div style={{ padding: '8px 0 12px', marginBottom: 12, borderBottom: '1px solid #f0f0f0' }}>
        <Space style={{ display: 'flex', justifyContent: 'space-between', flexWrap: 'wrap', gap: 12, width: '100%' }}>
          <Input
            allowClear
            prefix={<SearchOutlined style={{ color: '#bfbfbf' }} />}
            placeholder="搜索配置项（名称 / 键 / 说明）"
            style={{ width: 340 }}
            value={query}
            onChange={(e) => setQuery(e.target.value)}
          />
          <Space>
            <Button icon={<UndoOutlined />} onClick={handleUndo}>撤销修改</Button>
            <Button type="primary" icon={<SaveOutlined />} loading={saving} onClick={handleSave}>保存全部配置</Button>
          </Space>
        </Space>
      </div>

      <Layout style={{ flex: 1, minHeight: 0, background: 'transparent' }}>
        <Sider
          width={248}
          theme="light"
          style={{ background: 'transparent', marginRight: 16 }}
          breakpoint="lg"
          collapsedWidth={0}
        >
          <div style={{ height: '100%', overflowY: 'auto' }}>
            <Text type="secondary" style={{ fontSize: 12, display: 'block', margin: '0 0 8px 12px' }}>
              分组导航（{groupedSections.length}）
            </Text>
            <Menu
              mode="inline"
              defaultOpenKeys={GROUPS.map((g) => `grp-${g}`)}
              selectedKeys={activeSection ? [activeSection] : []}
              items={navItems}
              onClick={({ key }) => scrollToSection(Number(key.replace('sec-', '')))}
            />
          </div>
        </Sider>

        <Content style={{ overflow: 'auto' }}>
          {loading ? (
            <Card><div style={{ textAlign: 'center', padding: 40 }}><Spin /></div></Card>
          ) : filteredSections.length === 0 ? (
            <Card><Empty description="未找到匹配的配置项" style={{ padding: 40 }} /></Card>
          ) : (
            <Form form={form} layout="vertical">
              {groupedSections.map(({ group, items }) => (
                <div key={group} style={{ marginBottom: 8 }}>
                  <div style={{ display: 'flex', alignItems: 'baseline', gap: 8, margin: '4px 0 12px', paddingBottom: 8, borderBottom: '2px solid #f0f0f0' }}>
                    <Typography.Title level={5} style={{ margin: 0 }}>{highlight(group, query)}</Typography.Title>
                    <Text type="secondary" style={{ fontSize: 13 }}>{items.length} 项</Text>
                  </div>
                  {items.map(({ section, idx, fields }) => (
                    <Card
                      key={section.title}
                      id={`config-section-${idx}`}
                      title={<span>{highlight(section.title, query)}</span>}
                      extra={
                        <Space>
                          {section.title === 'TDB2 批量装载（tdbloader）' && (
                            <Button
                              size="small"
                              icon={<ReloadOutlined />}
                              loading={bulkAutoLoading}
                              onClick={refreshBulkAuto}
                              title="重新读取当前容器/可用内存，刷新自动值估算"
                            >
                              刷新估算{bulkAutoAt ? `（${bulkAutoAt.toLocaleTimeString()}）` : ''}
                            </Button>
                          )}
                          <Button type="link" size="small" onClick={() => resetSectionToDefault(section)}>本节回退默认</Button>
                        </Space>
                      }
                      style={{ marginBottom: 16, scrollMarginTop: 56 }}
                    >
                      <Text type="secondary" style={{ display: 'block', marginBottom: 16 }}>
                        {highlight(section.intro, query)}
                      </Text>
                      {section.table && (
                        <Table
                          size="small"
                          bordered
                          pagination={false}
                          style={{ marginBottom: 16 }}
                          rowKey="key"
                          columns={section.table.columns.map((title, ci) => ({
                            title,
                            key: String(ci),
                            render: (_: any, row: any) => row.cells[ci],
                          }))}
                          dataSource={section.table.rows.map((cells, i) => ({ key: i, cells }))}
                        />
                      )}
                      {fields.map((f) => (
                    <Form.Item
                      key={f.key}
                      name={f.type === 'defaultSkills' ? undefined : f.key}
                      label={
                        <span>
                          {highlight(f.label, query)}
                          <Button
                            type="link"
                            size="small"
                            style={{ padding: 0, marginLeft: 8 }}
                            onClick={(e) => { e.preventDefault(); e.stopPropagation(); resetFieldToDefault(f); }}
                          >
                            回退默认
                          </Button>
                        </span>
                      }
                      extra={<span style={{ whiteSpace: 'pre-line' }}>
                        {highlight(f.description, query)}
                        {bulkLoadAutoHint(f.key) ? `\n${bulkLoadAutoHint(f.key)}` : ''}
                      </span>}
                      valuePropName={f.type === 'boolean' ? 'checked' : 'value'}
                    >
                    {f.type === 'boolean' ? (
                      <Switch />
                    ) : f.type === 'string' ? (
                      <Input.TextArea
                        style={{ maxWidth: 720 }}
                        autoSize={{ minRows: 1, maxRows: 5 }}
                        placeholder={f.defaultText}
                      />
                    ) : f.type === 'select' ? (
                      <Select
                        style={{ width: 240 }}
                        options={f.options}
                        placeholder={f.defaultText}
                      />
                    ) : f.type === 'multiSelect' ? (
                      <Select
                        mode="multiple"
                        allowClear
                        style={{ minWidth: 520 }}
                        options={f.options}
                        placeholder={f.defaultText}
                      />
                    ) : f.type === 'multiTime' ? (
                      <Select
                        mode="tags"
                        allowClear
                        style={{ minWidth: 360 }}
                        options={TIME_OPTIONS}
                        placeholder="选择或输入时间（如 03:00），可添加多个"
                      />
                    ) : f.type === 'defaultSkills' ? (
                      (() => {
                        const checkedSkills = checkedSkillsByKey[f.key] ?? [];
                        const setChecked = (next: string[]) => setCheckedSkillsByKey((p) => ({ ...p, [f.key]: next }));
                        return (
                          <div>
                            <Space style={{ marginBottom: 8 }}>
                              <Button size="small" onClick={() => setChecked(defaultSkills.map((s) => s.value))}>全选</Button>
                              <Button size="small" onClick={() => setChecked([])}>全不选</Button>
                              <Button size="small" onClick={() => {
                                const all = defaultSkills.map((s) => s.value);
                                setChecked(all.filter((n) => !checkedSkills.includes(n)));
                              }}>反选</Button>
                              <Text type="secondary" style={{ fontSize: 12 }}>已选 {checkedSkills.length} / {defaultSkills.length}</Text>
                            </Space>
                            <div style={{ maxHeight: 480, overflowY: 'auto', padding: '8px 12px', border: '1px solid #d9d9d9', borderRadius: 6, background: '#fafafa' }}>
                              {(() => {
                                const groups: Record<string, { value: string; label: string }[]> = {};
                                for (const s of defaultSkills) {
                                  const cat = s.category || '其他';
                                  if (!groups[cat]) groups[cat] = [];
                                  groups[cat].push({ value: s.value, label: s.label });
                                }
                                const entries = Object.entries(groups);
                                return (
                                  <Collapse
                                    size="small"
                                    ghost
                                    defaultActiveKey={entries.map(([cat]) => cat)}
                                    items={entries.map(([cat, items]) => {
                                      const groupValue = checkedSkills.filter((n) => items.some((i) => i.value === n));
                                      return {
                                        key: cat,
                                        label: (
                                          <Text strong>
                                            {cat}
                                            <Text type="secondary" style={{ marginLeft: 8, fontWeight: 'normal' }}>
                                              {groupValue.length}/{items.length}
                                            </Text>
                                          </Text>
                                        ),
                                        children: (
                                          <Checkbox.Group
                                            style={{ display: 'flex', flexDirection: 'column', gap: 4 }}
                                            value={groupValue}
                                            onChange={(vals) => {
                                              const others = checkedSkills.filter((n) => !items.some((i) => i.value === n));
                                              setChecked([...others, ...(vals as string[])]);
                                            }}
                                            options={items}
                                          />
                                        ),
                                      };
                                    })}
                                  />
                                );
                              })()}
                            </div>
                          </div>
                        );
                      })()
                    ) : (
                      <InputNumber
                        style={{ width: 240 }}
                        min={f.min ?? 1}
                        max={f.max}
                        step={f.step ?? 1}
                        precision={f.precision}
                        placeholder={f.defaultText}
                        addonAfter={bulkAutoAddon(f.key)}
                      />
                    )}
                  </Form.Item>
                ))}
                {section.archiveAction && (
                  <div style={{ marginTop: 4 }}>
                    <Space>
                      <Button icon={<PlayCircleOutlined />} loading={archiving} onClick={handleArchive}>
                        立即按保留期归档
                      </Button>
                      <Text type="secondary">等价于每天凌晨 3 点的定时归档，尊重上方保留天数与开关设置</Text>
                    </Space>
                  </div>
                )}
                {section.compactAction && (
                  <div style={{ marginTop: 4 }}>
                    <Space>
                      <Button icon={<PlayCircleOutlined />} loading={compacting} onClick={handleCompact}>
                        立即压缩整理
                      </Button>
                      <Text type="secondary">等价于每天到点时的定时压缩，执行期间 TDB2 请求短暂排队</Text>
                    </Space>
                    {compactStatus && (compactStatus.running || compactStatus.everRun) && (
                      <div style={{ marginTop: 8 }}>
                        <Text type="secondary">
                          上次结果：
                          {compactStatus.running
                            ? '压缩整理进行中…'
                            : compactStatus.lastSuccess
                              ? `成功（${formatBytes(compactStatus.sizeBeforeBytes)} → ${formatBytes(compactStatus.sizeAfterBytes)}，耗时 ${(compactStatus.lastDurationMs / 1000).toFixed(1)}s）`
                              : `失败/跳过：${compactStatus.lastError || compactStatus.skippedReason || '未知'}`}
                        </Text>
                      </div>
                    )}
                  </div>
                )}
                    </Card>
                  ))}
                </div>
              ))}
            </Form>
          )}
        </Content>
      </Layout>
      <Modal
        title="TDB2 压缩整理进度与日志"
        open={compactLogOpen}
        onCancel={handleCloseCompactLog}
        footer={<Button type="primary" onClick={handleCloseCompactLog}>关闭</Button>}
        width={760}
        maskClosable={false}
        keyboard={false}
      >
        {liveStatus ? (
          <div>
            <Space direction="vertical" size={8} style={{ width: '100%' }}>
              <div>
                {liveStatus.running ? (
                  <Tag color="processing">进行中</Tag>
                ) : liveStatus.lastSuccess ? (
                  <Tag color="success">已完成</Tag>
                ) : (
                  <Tag color="error">失败/跳过</Tag>
                )}
                <Text type="secondary" style={{ marginLeft: 8 }}>
                  {liveStatus.currentStep || (liveStatus.running ? '准备中…' : '')}
                </Text>
              </div>
              {(liveStatus.totalTargets ?? 0) > 0 && (
                <Progress
                  percent={Math.round(((liveStatus.currentTargetIndex ?? 0) / liveStatus.totalTargets!) * 100)}
                  format={() => `${liveStatus.currentTargetIndex ?? 0}/${liveStatus.totalTargets}`}
                />
              )}
              {!liveStatus.running && liveStatus.everRun && (
                <Text type="secondary">
                  {liveStatus.lastSuccess
                    ? `成功：${formatBytes(liveStatus.sizeBeforeBytes)} → ${formatBytes(liveStatus.sizeAfterBytes)}，耗时 ${(liveStatus.lastDurationMs / 1000).toFixed(1)}s`
                    : `失败/跳过：${liveStatus.lastError || liveStatus.skippedReason || '未知'}`}
                </Text>
              )}
            </Space>

            <Text strong style={{ display: 'block', marginTop: 16, marginBottom: 4, fontSize: 12 }}>
              运行日志
            </Text>
            <div
              ref={logRef}
              style={{
                background: '#1e1e1e',
                color: '#d4d4d4',
                fontFamily: 'Consolas, Monaco, "Courier New", monospace',
                fontSize: 12,
                lineHeight: 1.6,
                padding: 12,
                height: 320,
                overflowY: 'auto',
                whiteSpace: 'pre-wrap',
                wordBreak: 'break-all',
                borderRadius: 4,
              }}
            >
              {(liveStatus.logs && liveStatus.logs.length > 0
                ? liveStatus.logs.join('\n')
                : liveStatus.running
                  ? '…'
                  : '（无日志）')}
            </div>
          </div>
        ) : (
          <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>
        )}
      </Modal>
    </div>
  );
};

export default SystemConfigParams;
