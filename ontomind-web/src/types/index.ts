/** API 统一响应 */
export interface Result<T> {
  code: number;
  message: string;
  data: T;
  timestamp: string;
}

/** 兼容别名 */
export type ApiResponse<T = any> = Result<T>;

/** 分页结果 */
export interface PageResult<T> {
  content: T[];
  totalElements: number;
  totalPages: number;
  number: number;
  size: number;
}

/** 数据源 */
export interface DataSource {
  id: string;
  tenantId: string;
  name: string;
  type: 'jdbc' | 'rest' | 'mq';
  configJson: string;
  hasPassword?: boolean;
  status: 'connected' | 'disconnected' | 'error';
  lastConnectedAt?: string;
  createdAt: string;
  updatedAt: string;
}

/** 本体 */
export interface Ontology {
  id: string;
  tenantId: string;
  name: string;
  description: string;
  version: string;
  versionName?: string;
  industryOntology: 'fibo' | 'iof' | 'custom' | 'none';
  status: 'draft' | 'active' | 'deprecated' | 'PUBLISHED';
  classCount: number;
  propertyCount: number;
  iriPrefix?: string;
  ttlPath?: string;
  ttlContent?: string;
  extractedAt?: string;
  instantiated?: boolean;
  createdAt: string;
  updatedAt: string;
  /** SWRL 规则 domain 一致性校验告警（保存响应回传） */
  warnings?: string[];
}

export interface CreateOntologyRequest {
  name: string;
  description?: string;
  industryOntology?: 'fibo' | 'iof' | 'custom' | 'none';
}

/** 对象类型 */
export interface ObjectType {
  id: string;
  ontologyId: string;
  iri: string;
  label: string;
  parentIri?: string;
  description?: string;
  properties?: ObjectProperty[];
  propertiesJson?: string;
  positionJson?: string;
  createdAt: string;
}

export interface CreateObjectTypeRequest {
  ontologyId: string;
  iri: string;
  label: string;
  parentIri?: string;
  description?: string;
}

/** 对象属性 */
export interface ObjectProperty {
  id?: string;
  iri: string;
  label: string;
  dataType: string;
  description?: string;
  required?: boolean;
  multivalued?: boolean;
}

/** 链接类型 */
export interface LinkType {
  id: string;
  ontologyId: string;
  iri: string;
  label: string;
  sourceType?: string;
  targetType?: string;
  domain?: string;
  range?: string;
  description?: string;
  properties?: ObjectProperty[];
  createdAt: string;
}

export interface CreateLinkTypeRequest {
  ontologyId: string;
  iri: string;
  label: string;
  sourceType: string;
  targetType: string;
  domain?: string;
  range?: string;
  description?: string;
}

/** 本体提取结果（LLM 从 Markdown 提取） */
export interface OntologyExtractionResult {
  name: string;
  description: string;
  classes: ExtractedClass[];
  objectProperties: ExtractedProperty[];
  dataProperties: ExtractedProperty[];
  /** LLM 提取的个体实例（owl:NamedIndividual） */
  individuals?: ExtractedIndividual[];
  rules: ExtractedRule[];
  /** 后端从 JSON 生成的 TTL（LLM 输出空字符串，保存/预览时由后端填充） */
  ttlContent: string;
  /** 额外 OWL 公理（每项一行完整 Turtle，如 owl:Restriction / owl:disjointWith / propertyChain） */
  axioms?: string[];
  /** 概念类 ↔ 数据表对齐声明（含表结构输入时由 LLM 输出，后端据此融合两层） */
  alignments?: Array<{ classIri: string; tableName: string; relation: string }>;
  /** LLM 提取的 SHACL 业务约束（数值/枚举/长度/必填等，可选） */
  shaclConstraints?: ShaclConstraint[];
}

/** SHACL 业务约束（提取阶段由 LLM 生成，后端合并进派生形状） */
export interface ShaclConstraint {
  /** 属性 IRI，prop:xxx 形式，对应 dataProperties/objectProperties 已声明的 IRI */
  path: string;
  minCount?: number;
  maxCount?: number;
  minInclusive?: number;
  maxInclusive?: number;
  minExclusive?: number;
  maxExclusive?: number;
  minLength?: number;
  maxLength?: number;
  pattern?: string;
  in?: (string | number)[];
  datatype?: string;
  class?: string;
  message?: string;
}

export interface ExtractedClass {
  iri: string;
  label: string;
  parentIri?: string;
  description?: string;
}

/** 提取的个体实例（owl:NamedIndividual） */
export interface ExtractedIndividual {
  iri: string;
  label: string;
  type?: string | string[];
}

export interface ExtractedProperty {
  iri: string;
  label: string;
  domain?: string;
  range?: string;
  description?: string;
  isMultiValued?: boolean;
  valueSeparator?: string;
  customSeparator?: string;
  collectionType?: 'multi' | 'rdf_list';
}

/** 数据属性值域 (Range) 可选的数据类型列表（OWL 2 完整 48 类型 + rdf:List） */
export const DATA_TYPE_OPTIONS = [
  // 字符串族 (8)
  { label: 'xsd:string（字符串）', value: 'xsd:string' },
  { label: 'xsd:normalizedString（规范化字符串）', value: 'xsd:normalizedString' },
  { label: 'xsd:token（令牌）', value: 'xsd:token' },
  { label: 'rdf:langString（语言字符串）', value: 'rdf:langString' },
  { label: 'rdf:PlainLiteral（纯文本）', value: 'rdf:PlainLiteral' },
  { label: 'rdf:XMLLiteral（XML文本）', value: 'rdf:XMLLiteral' },
  { label: 'rdfs:Literal（字面量）', value: 'rdfs:Literal' },
  { label: 'rdf:List（列表）', value: 'rdf:List' },
  { label: 'xsd:language（语言）', value: 'xsd:language' },
  // 数值族 (19)
  { label: 'xsd:decimal（十进制）', value: 'xsd:decimal' },
  { label: 'xsd:integer（整数）', value: 'xsd:integer' },
  { label: 'xsd:int（整型）', value: 'xsd:int' },
  { label: 'xsd:long（长整型）', value: 'xsd:long' },
  { label: 'xsd:short（短整型）', value: 'xsd:short' },
  { label: 'xsd:byte（字节）', value: 'xsd:byte' },
  { label: 'xsd:nonNegativeInteger（非负整数）', value: 'xsd:nonNegativeInteger' },
  { label: 'xsd:positiveInteger（正整数）', value: 'xsd:positiveInteger' },
  { label: 'xsd:nonPositiveInteger（非正整数）', value: 'xsd:nonPositiveInteger' },
  { label: 'xsd:negativeInteger（负整数）', value: 'xsd:negativeInteger' },
  { label: 'xsd:unsignedInt（无符号整型）', value: 'xsd:unsignedInt' },
  { label: 'xsd:unsignedLong（无符号长整型）', value: 'xsd:unsignedLong' },
  { label: 'xsd:unsignedShort（无符号短整型）', value: 'xsd:unsignedShort' },
  { label: 'xsd:unsignedByte（无符号字节）', value: 'xsd:unsignedByte' },
  { label: 'xsd:float（浮点数）', value: 'xsd:float' },
  { label: 'xsd:double（双精度）', value: 'xsd:double' },
  { label: 'owl:real（实数）', value: 'owl:real' },
  { label: 'owl:rational（有理数）', value: 'owl:rational' },
  { label: 'xsd:anyAtomicType（任意原子类型）', value: 'xsd:anyAtomicType' },
  // 日期时间族 (13)
  { label: 'xsd:dateTime（日期时间）', value: 'xsd:dateTime' },
  { label: 'xsd:dateTimeStamp（时间戳）', value: 'xsd:dateTimeStamp' },
  { label: 'xsd:date（日期）', value: 'xsd:date' },
  { label: 'xsd:time（时间）', value: 'xsd:time' },
  { label: 'xsd:gYear（年）', value: 'xsd:gYear' },
  { label: 'xsd:gYearMonth（年月）', value: 'xsd:gYearMonth' },
  { label: 'xsd:gMonth（月）', value: 'xsd:gMonth' },
  { label: 'xsd:gMonthDay（月日）', value: 'xsd:gMonthDay' },
  { label: 'xsd:gDay（日）', value: 'xsd:gDay' },
  { label: 'xsd:duration（持续时间）', value: 'xsd:duration' },
  { label: 'xsd:yearMonthDuration（年月持续时间）', value: 'xsd:yearMonthDuration' },
  { label: 'xsd:dayTimeDuration（日时持续时间）', value: 'xsd:dayTimeDuration' },
  { label: 'xsd:boolean（布尔）', value: 'xsd:boolean' },
  // 二进制/URI/XML杂项 (8)
  { label: 'xsd:hexBinary（十六进制）', value: 'xsd:hexBinary' },
  { label: 'xsd:base64Binary（Base64）', value: 'xsd:base64Binary' },
  { label: 'xsd:anyURI（URI）', value: 'xsd:anyURI' },
  { label: 'xsd:Name（名称）', value: 'xsd:Name' },
  { label: 'xsd:NCName（NC名称）', value: 'xsd:NCName' },
  { label: 'xsd:NMTOKEN（NM令牌）', value: 'xsd:NMTOKEN' },
  { label: 'xsd:NMTOKENS（NM令牌列表）', value: 'xsd:NMTOKENS' },
  { label: 'xsd:QName（限定名）', value: 'xsd:QName' },
];

export interface ExtractedRule {
  name: string;
  condition: string;
  action: string;
  swrlRule?: string;
  involvedClasses?: string[];
  involvedDataProperties?: string[];
  involvedObjectProperties?: string[];
  description?: string;
}

/** SPARQL 查询结果 */
export interface SparqlQueryResult {
  variables: string[];
  bindings: Record<string, { type: string; value: string }>[];
}

/** 验证报告 */
export interface ValidationReport {
  valid: boolean;
  status?: string;
  ontologyId?: string;
  validatedAt?: string;
  errors: ValidationIssue[];
  warnings: ValidationIssue[];
}

export interface ValidationIssue {
  type: string;
  message: string;
  source?: string;
  element?: string;
  rule?: string;
}

/** 模型供应商 */
export interface ModelProvider {
  id: string;
  name: string;
  type: 'deepseek' | 'qwen' | 'openai' | 'zhipu' | 'kimi' | 'custom';
  apiUrl: string;
  apiKey: string;
  hasApiKey?: boolean; // 列表接口不返回 apiKey，用此字段标记是否已配置
  authScheme: 'BEARER' | 'RAW'; // 认证方式：BEARER（Authorization: Bearer {key}）/ RAW（Authorization: {key}，私有化部署模型常用）
  ignoreSslErrors?: boolean; // 是否忽略 HTTPS 证书校验（私有化部署自签名证书用）
  status: 'active' | 'inactive';
  models: ModelConfig[];
  createdAt: string;
  updatedAt: string;
}

export interface CreateModelProviderRequest {
  name: string;
  type: 'deepseek' | 'qwen' | 'openai' | 'zhipu' | 'kimi' | 'custom';
  apiUrl: string;
  apiKey: string;
  authScheme?: 'BEARER' | 'RAW'; // 认证方式，默认 BEARER
  ignoreSslErrors?: boolean; // 是否忽略 HTTPS 证书校验
}

/** 模型配置 */
export interface ModelConfig {
  id: string;
  providerId: string;
  modelId: string;
  name: string;
  maxTokens: number;
  temperature: number;
  thinkingEnabled: boolean;  // 深度思考模式开关，默认开启
  reasoningEffort?: string | null;  // 思考强度(reasoning_effort)：low/medium/high/max，null=跟随模型默认
  capabilities: string[];
  createdAt: string;
}

export interface CreateModelConfigRequest {
  providerId: string;
  modelId: string;
  name: string;
  maxTokens?: number;
  temperature?: number;
  /** 深度思考模式开关，默认开启 */
  thinkingEnabled?: boolean;
  /** 思考强度(reasoning_effort)：low/medium/high/xhigh/max，空串表示清除（跟随模型默认） */
  reasoningEffort?: string | null;
  /** 后端 ModelConfig.capabilities 是 TEXT 列存 JSON 数组字符串，这里发送 JSON 字符串（如 '["embedding"]'） */
  capabilities?: string;
}

/** 业务规则 */
export interface BusinessRule {
  id: string;
  ontologyId: string;
  name: string;
  description?: string;
  type: 'condition' | 'event' | 'temporal' | 'composite' | 'swrl';
  priority: 'critical' | 'high' | 'medium' | 'low';
  conditionJson: string;
  actionJson: string;
  swrlRule?: string;
  involvedClasses?: string;
  involvedDataProperties?: string;
  involvedObjectProperties?: string;
  /** 断链风险：本规则引用的、在 Step2 映射里断链的对象属性本地名列表（空=无断链风险） */
  brokenObjProps?: string[];
  /** 最近一次「仅测试规则(dry-run)」命中数（null=未测试） */
  dryRunMatched?: number | null;
  /** 最近一次「仅测试规则(dry-run)」新推导数（null=未测试） */
  dryRunDerived?: number | null;
  /** 最近一次「测试并写入TDB2」SWRL 推断数（null=未测试，跨实例累加） */
  applyInferred?: number | null;
  source?: string;
  confidence: number;
  status: 'draft' | 'active' | 'deprecated';
  /** SWRL 规则可执行性状态（列表接口计算）：ok=可执行 / degraded=已降级 / needs_split=含多行规则待拆分 / broken=结构损坏 */
  swrlStatus?: 'ok' | 'degraded' | 'needs_split' | 'broken';
  /** 非 ok 时的具体原因（如「含否定(not/¬)」「含多行规则(if-else)，需拆分」），ok 时为 null */
  swrlStatusReason?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface CreateRuleRequest {
  ontologyId: string;
  name: string;
  description?: string;
  type: 'condition' | 'event' | 'temporal' | 'composite' | 'swrl';
  priority: 'critical' | 'high' | 'medium' | 'low';
  conditionJson: string;
  actionJson: string;
  swrlRule?: string;
  involvedClasses?: string;
  involvedDataProperties?: string;
  source?: string;
  confidence?: number;
}

/** SWRL 词汇表（供规则构建器使用） */
export interface SwrlVocabulary {
  classes: SwrlVocabItem[];
  objectProperties: SwrlVocabItem[];
  dataProperties: SwrlVocabItem[];
  builtins: SwrlBuiltinCategory[];
}

export interface SwrlVocabItem {
  id?: string;
  iri: string;
  label: string;
  shortName: string;
  domain?: string;
  range?: string;
  datatype?: string;
  description?: string;
}

export interface SwrlBuiltinCategory {
  category: string;
  label: string;
  icon: string;
  functions: SwrlBuiltinFunction[];
}

export interface SwrlBuiltinFunction {
  iri: string;
  prefix: string;
  shortName: string;
  displayName: string;
  description: string;
  argCount: number;
  argLabels: string[];
  category: string;
  categoryLabel: string;
  support: 'FULL' | 'OXIRS_ONLY';
  usageExample: string;
}

/** SWRL Atom（可视化构建器的数据结构） */
export type SwrlAtomType = 'CLASS' | 'OBJECT_PROPERTY' | 'DATA_PROPERTY' | 'BUILTIN' | 'SAME_AS' | 'DIFFERENT_FROM';

export interface SwrlAtom {
  id: string;
  type: SwrlAtomType;
  className?: string;
  propertyName?: string;
  builtinName?: string;
  /** 内置函数命名空间前缀（swrlb / swrlx），序列化时据此还原，默认 swrlb */
  builtinPrefix?: string;
  variable1?: string;
  variable2?: string;
  variable2Type?: 'VARIABLE' | 'LITERAL';
  dataType?: string;
  args?: SwrlBuiltinArg[];
}

export interface SwrlBuiltinArg {
  type: 'VARIABLE' | 'LITERAL';
  value: string;
  dataType?: string;
}

/** SWRL 校验结果 */
export interface SwrlValidationResult {
  valid: boolean;
  errors: SwrlValidationIssue[];
  warnings: SwrlValidationIssue[];
  parsedAtoms?: {
    body: any[];
    head: any[];
  };
  variables?: string[];
  /** 批量校验时的跨规则语义冲突描述（if-else 拆分产物区间重叠等） */
  conflicts?: string[];
}

export interface SwrlValidationIssue {
  type: string;
  message: string;
  position?: number;
}

/** 规则模板 */
export interface RuleTemplate {
  key: string;
  name: string;
  description: string;
  category: string;
  body: SwrlAtom[];
  head: SwrlAtom[];
  variables: string[];
  swrlTemplate: string;
}

/** 规则依赖图 */
export interface RuleDependencyGraph {
  nodes: {
    id: string;
    label: string;
    type: string;
    status: string;
    fcBc: string;
    /** SWRL 表达式原文（悬停展示） */
    swrl?: string;
    /** 规则描述（悬停展示） */
    description?: string;
    /** 执行层深度：无依赖=1，依赖链越深值越大 */
    depth?: number;
  }[];
  /** 依赖边：from=生产者规则，to=消费者规则（箭头方向 = 执行顺序） */
  edges: { from: string; to: string; label: string }[];
  fcCount: number;
  bcCount: number;
}

// ==================== 相似规则查找与合并 ====================

/** 相似规则对 */
export interface SimilarRulePair {
  rule1: BusinessRule;
  rule2: BusinessRule;
  similarityScore: number;
  headSimilarity: number;
  bodySimilarity: number;
  /** 语义相似度得分（LLM 评估），仅当启用语义分析时有值 */
  semanticScore?: number;
  /** 语义相似度解释文本 */
  semanticExplanation?: string;
  commonAtoms: string[];
  diffAtoms: AtomDiffEntry[];
  rule1ParsedBody: Record<string, any>[];
  rule1ParsedHead: Record<string, any>[];
  rule2ParsedBody: Record<string, any>[];
  rule2ParsedHead: Record<string, any>[];
}

/** Atom 差异条目 */
export interface AtomDiffEntry {
  signature: string;
  status: 'MATCH' | 'ONLY_IN_RULE1' | 'ONLY_IN_RULE2';
  side: 'body' | 'head';
  atom: Record<string, any>;
}

/** 合并规则请求 */
export interface MergeRuleRequest {
  ruleId1: string;
  ruleId2: string;
  mergedRule: CreateRuleRequest;
}

/** Skill 步骤 */
export interface SkillStep {
  id?: string;
  name: string;
  description?: string;
  retryCount?: number;
  timeout?: number;
  dependencies?: string[];
  agentConfig?: { model?: string; promptTemplate?: string };
  status?: string;
  duration?: number;
  error?: string;
}

/** Skill */
export interface Skill {
  id: string;
  ontologyId?: string;
  name: string;
  description?: string;
  version?: string;
  markdownContent?: string;
  inputSchema?: Record<string, any>;
  outputSchema?: Record<string, any>;
  steps?: SkillStep[];
  stepCount?: number;
  executionMode: string;
  status: string;
  createdAt?: string;
  updatedAt?: string;
}

/** 构建任务 */
export interface BuildTask {
  id: string;
  ontologyId: string;
  name: string;
  status: string;
  ontologyName?: string;
  dataSourceIds: string[];
  documentIds?: string[];
  currentPhase: AgentPhase;
  progress?: number;
  steps: BuildStep[];
  error?: string;
  options: BuildOptions;
  startedAt?: string;
  completedAt?: string;
  createdAt: string;
}

/** 表信息 */
export interface TableInfo {
  tableName: string;
  schema?: string;
  remarks?: string;
  /** 列数量（轻量表摘要返回；全量发现路径不返回） */
  columnCount?: number;
  columns?: Array<{ name: string; type: string; nullable?: boolean; comment?: string }>;
  primaryKey?: string[];
  foreignKeys?: Array<{ column: string; targetTable: string; targetColumn: string }>;
}

/** 表数据 */
export interface TableData {
  rows: Record<string, any>[];
  total: number;
  columns: string[];
}

/** 自定义 SQL 执行结果：查询返回 rows/columns，写语句返回 affectedRows，DDL 两者皆空 */
export interface SqlQueryResult {
  rows: Record<string, any>[];
  columns: string[];
  /** 写语句（INSERT/UPDATE/DELETE）影响的行数；查询/DDL 为 null */
  affectedRows?: number | null;
  /** 语句类型：SELECT / INSERT / UPDATE / DELETE / DDL */
  kind?: string;
  /** SELECT 后端分页时的总行数（COUNT）；全量查询为 null/undefined */
  total?: number | null;
  /** SELECT 后端分页时「是否还有下一页」（COUNT 失败降级时据此继续翻页） */
  hasMore?: boolean | null;
}

/** 用户信息 */
export interface User {
  id: string;
  username: string;
  email?: string;
  role: string;
  tenantId?: string;
  dataRoleIds?: string[];
  groupIds?: string[];
  status: string;
  createdAt?: string;
  updatedAt?: string;
  lastActiveAt?: string;
  lastLoginAt?: string;
  online?: boolean;
}

/** 用户统计数据 */
export interface UserStats {
  total: number;
  online: number;
  offline: number;
}

export interface CreateUserRequest {
  username: string;
  password: string;
  email?: string;
  role: string;
  tenantId?: string;
  groupIds?: string[];
}

export interface UpdateUserRequest {
  email?: string;
  role?: string;
  status?: string;
  tenantId?: string;
  groupIds?: string[];
}

export interface ResetPasswordRequest {
  newPassword: string;
}

/** 知识库管理 */

export type KnowledgeBaseCategory = 'rag' | 'graph';

export type RagBackend = 'pinecone' | 'weaviate' | 'qdrant' | 'milvus' | 'pgvector';
export type GraphBackend = 'neo4j' | 'falkordb' | 'apache_age' | 'hugegraph';
export type KnowledgeBaseBackend = RagBackend | GraphBackend;

export interface KnowledgeBase {
  id: string;
  tenantId: string;
  name: string;
  description?: string;
  category: KnowledgeBaseCategory;
  backend: KnowledgeBaseBackend;
  configJson: string;
  hasCredentials?: boolean;
  status: 'connected' | 'disconnected' | 'error';
  lastConnectedAt?: string;
  createdAt: string;
  updatedAt: string;
}

export interface PineconeConfig {
  environment: string;
  api_key: string;
  index_name: string;
}

export interface WeaviateConfig {
  url: string;
  api_key: string;
  index_name: string;
}

export interface QdrantConfig {
  host: string;
  port: number;
  grpc_port?: number;
  api_key?: string;
}

export interface MilvusConfig {
  host: string;
  port: number;
  user?: string;
  password?: string;
}

export interface PgVectorConfig {
  connection_string: string;
}

export interface Neo4jConfig {
  uri: string;
  user: string;
  password: string;
}

export interface FalkorDBConfig {
  host: string;
  port: number;
  graph_name: string;
  username?: string;
  password?: string;
}

export interface ApacheAgeConfig {
  connection_string: string;
  graph_name?: string;
}

export interface HugeGraphConfig {
  url: string;
  graph: string;
  user?: string;
  password?: string;
  gremlin_endpoint?: string;
}

export type KnowledgeBaseConfig =
  | PineconeConfig
  | WeaviateConfig
  | QdrantConfig
  | MilvusConfig
  | PgVectorConfig
  | Neo4jConfig
  | FalkorDBConfig
  | ApacheAgeConfig
  | HugeGraphConfig;

// ==================== 认证 ====================

export interface LoginRequest {
  username: string;
  password: string;
}

export interface LoginResponse {
  token: string;
  role?: string;
}

export interface RegisterRequest {
  username: string;
  password: string;
  email?: string;
  role?: string;
}

/** 当前登录用户信息（后端 /auth/me 返回） */
export type UserInfo = User;

// ==================== 构建中心 ====================

/** Agent 构建四阶段 */
export type AgentPhase = 'INIT' | 'PLAN' | 'EXECUTE' | 'VERIFY';

/** 构建步骤 */
export interface BuildStep {
  id?: string;
  phase: AgentPhase;
  name: string;
  description?: string;
  status: string;
  output?: string;
  error?: string;
  duration?: number;
  startedAt?: string;
  completedAt?: string;
}

/** 构建选项 */
export interface BuildOptions {
  enableLLM?: boolean;
  autoVerify?: boolean;
  incremental?: boolean;
  industryTemplate?: string;
  model?: string;
}

export interface CreateBuildTaskRequest {
  name: string;
  ontologyId: string;
  dataSourceIds: string[];
  documentIds?: string[];
  options: BuildOptions;
}

// ==================== 数据源 ====================

export interface CreateDataSourceRequest {
  name: string;
  type: 'jdbc' | 'rest' | 'mq';
  configJson: string;
  password?: string;
}

// ==================== 自然语言查询 ====================

export interface QueryResult {
  columns: string[];
  rows: Record<string, unknown>[];
  total: number;
}

export interface NLQueryRequest {
  query: string;
  ontologyId?: string;
}

export interface NLQueryResponse {
  id: string;
  query: string;
  sparql: string;
  answer?: string;
  results?: QueryResult;
  duration?: number;
  createdAt?: string;
}

// ==================== Skill ====================

export interface CreateSkillRequest {
  name: string;
  description?: string;
  inputSchema?: Record<string, any>;
  outputSchema?: Record<string, any>;
  steps?: SkillStep[];
  executionMode?: string;
}

export interface ExecuteSkillRequest {
  skillId: string;
  inputs: Record<string, any>;
}

export interface ExecuteSkillResult {
  status: string;
  executionId?: string;
  duration?: number;
  steps: SkillStep[];
  outputs?: any;
  error?: string;
}
