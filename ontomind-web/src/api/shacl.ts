import client from './client';

/**
 * SHACL 约束校验 API
 */

/** SHACL 形状 */
export interface ShaclShape {
  id?: string;
  graphUri?: string;
  ontologyId?: string;
  name?: string;
  ttlContent?: string;
  version?: number;
  createdAt?: string;
  updatedAt?: string;
}

/** 单条 SHACL 违规 */
export interface ShaclViolationDto {
  focusNode?: string;
  resultPath?: string;
  message?: string;
  severity?: 'error' | 'warning';
  sourceShape?: string;
  value?: string;
}

/** SHACL 校验聚合结果 */
export interface ShaclValidationResult {
  conforms?: boolean;
  /** 是否实际配置并执行了形状校验（false = 未配置形状，按无约束跳过） */
  shapeConfigured?: boolean;
  /** 形状 TTL 非法（解析失败）而无法执行校验 */
  shapeInvalid?: boolean;
  errorCount?: number;
  warningCount?: number;
  entries?: ShaclViolationDto[];
  /** 实例库过大、在线校验被跳过（避免 OOM） */
  skipped?: boolean;
  skippedReason?: string;
}

/** 违规记录（落库版） */
export interface ShaclViolation {
  id?: string;
  ontologyId?: string;
  graphUri?: string;
  focusNode?: string;
  resultPath?: string;
  message?: string;
  severity?: string;
  sourceShape?: string;
  value?: string;
  checkedAt?: string;
}

/** 单条 SHACL 约束的自然语言说明 */
export interface ShaclConstraintRule {
  /** 目标描述（如「每个 :Person 类的实例」），无 target 时为 null */
  target?: string;
  /** 属性路径（如 :age），节点级约束时为 null */
  path?: string;
  /** 整句自然语言描述 */
  description?: string;
  /** 严重度：error / warning */
  severity?: 'error' | 'warning';
}

/** 获取 SHACL 形状（可选按 ontologyId 过滤） */
export async function listShaclShapes(ontologyId?: string): Promise<ShaclShape[]> {
  const res: any = await client.get('/shacl/shapes', {
    params: ontologyId ? { ontologyId } : undefined,
  });
  return res.data;
}

/** 获取 SHACL 形状详情 */
export async function getShaclShape(id: string): Promise<ShaclShape> {
  const res: any = await client.get(`/shacl/shapes/${id}`);
  return res.data;
}

/** 创建 SHACL 形状 */
export async function createShaclShape(data: ShaclShape): Promise<ShaclShape> {
  const res: any = await client.post('/shacl/shapes', data);
  return res.data;
}

/** 更新 SHACL 形状（版本 +1） */
export async function updateShaclShape(id: string, data: ShaclShape): Promise<ShaclShape> {
  const res: any = await client.put(`/shacl/shapes/${id}`, data);
  return res.data;
}

/** 删除 SHACL 形状 */
export async function deleteShaclShape(id: string): Promise<void> {
  await client.delete(`/shacl/shapes/${id}`);
}

/** 模式级校验（TBox，插入点 A） */
export async function shaclValidateSchema(ontologyId: string, shapesTtl?: string): Promise<ShaclValidationResult> {
  const res: any = await client.post('/shacl/validate/schema', { ontologyId, shapesTtl });
  return res.data;
}

/** 实例级校验（ABox，插入点 B2） */
export async function shaclValidateInstances(graphUri: string, ontologyId?: string): Promise<ShaclValidationResult> {
  const res: any = await client.post('/shacl/validate/instances', { graphUri, ontologyId });
  return res.data;
}

/** 小文件预校验（B1） */
export async function shaclValidateTtl(graphUri: string, ttlContent: string): Promise<ShaclValidationResult> {
  const res: any = await client.post('/shacl/validate/ttl', { graphUri, ttlContent });
  return res.data;
}

/** 违规看板查询 */
export async function listShaclViolations(params: {
  graphUri?: string;
  ontologyId?: string;
  severity?: string;
}): Promise<ShaclViolation[]> {
  const res: any = await client.get('/shacl/violations', { params });
  return res.data;
}

/** 把 SHACL 形状 TTL 翻译成自然语言约束规则说明 */
export async function explainShaclConstraints(shapesTtl: string): Promise<ShaclConstraintRule[]> {
  const res: any = await client.post('/shacl/explain', { shapesTtl });
  return res.data;
}

/** 约束关系图中的一个属性形状 */
export interface ShaclGraphProperty {
  /** 属性路径紧凑 IRI（如 :age） */
  pathIri?: string;
  /** 值类型 IRI（sh:datatype，如 xsd:integer） */
  datatypeIri?: string;
  /** 值类 IRI（sh:class，对象属性引用） */
  valueClassIri?: string;
  /** 节点类型（sh:nodeKind，如 sh:IRI） */
  nodeKind?: string;
  /** 严重度：error / warning */
  severity?: 'error' | 'warning';
  /** 除类型外的中文约束片段（如「至少有 1 个值」「值 ≥ 0」） */
  constraints?: string[];
}

/** 约束关系图中的一个类（NodeShape） */
export interface ShaclGraphClass {
  /** 目标类紧凑 IRI（如 :Person） */
  classIri?: string;
  /** 属性形状列表 */
  properties?: ShaclGraphProperty[];
}

/** 把 SHACL 形状 TTL 解析成「类 → 属性 → 约束」图结构 */
export async function explainShaclGraph(shapesTtl: string): Promise<ShaclGraphClass[]> {
  const res: any = await client.post('/shacl/explain/graph', { shapesTtl });
  return res.data;
}
