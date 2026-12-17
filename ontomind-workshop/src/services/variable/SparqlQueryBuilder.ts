/**
 * SPARQL 查询构建器
 * 根据 Workshop Variable 配置构建对应的 SPARQL 查询字符串
 */
import type {
  ObjectSetVariableConfig,
  AggregateVariableConfig,
  FilterCondition,
  DerivedPropertyVariableConfig,
} from '@workshop/types';

/** 内置本体前缀，用于过滤 */
const BUILTIN_PREFIXES = [
  'http://www.w3.org/2002/07/owl#',
  'http://www.w3.org/1999/02/22-rdf-syntax-ns#',
  'http://www.w3.org/2000/01/rdf-schema#',
  'http://www.w3.org/2003/11/swrl#',
  'http://www.w3.org/2001/XMLSchema#',
];

export function isBuiltinType(uri: string): boolean {
  return BUILTIN_PREFIXES.some(p => uri.startsWith(p));
}

/** 从 URI 中提取短名称 */
export function shortenUri(uri: string): string {
  if (!uri) return 'Unknown';
  const parts = uri.split(/[#/]/);
  const short = parts[parts.length - 1];
  // 排除无意义的自动生成类名
  if (/^Class\d+$/.test(short)) return uri;
  return short;
}

/**
 * 构建对象实例查询
 * SELECT ?instance ?prop ?value WHERE { ?instance a <type> . ?instance ?prop ?value }
 */
export function buildInstanceQuery(
  config: ObjectSetVariableConfig,
  graphUri: string,
): string {
  const { objectTypeId, filters, sortBy, sortOrder, limit } = config;

  let sparql = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n`;
  sparql += `PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n`;
  sparql += `SELECT DISTINCT ?instance ?prop ?value WHERE {\n`;
  sparql += `  GRAPH <${graphUri}> {\n`;

  // 类型过滤
  if (objectTypeId.startsWith('http://') || objectTypeId.startsWith('https://')) {
    sparql += `    ?instance a <${objectTypeId}> .\n`;
  } else {
    sparql += `    ?instance a ?type .\n`;
    sparql += `    FILTER(CONTAINS(STR(?type), "${escapeSparql(objectTypeId)}"))\n`;
  }

  // 属性值
  sparql += `    ?instance ?prop ?value .\n`;
  sparql += `    FILTER(isLiteral(?value))\n`;

  // 过滤条件
  if (filters && filters.length > 0) {
    sparql += `\n    # 筛选条件\n`;
    for (const filter of filters) {
      sparql += buildFilterPattern(filter, 'instance');
    }
  }

  sparql += `  }\n`;

  // 排序
  if (sortBy) {
    const order = sortOrder === 'desc' ? 'DESC' : 'ASC';
    sparql += `  OPTIONAL { ?instance <${sortBy}> ?sortVal . }\n`;
    sparql += `}\nORDER BY ${order}(?sortVal)\n`;
  } else {
    sparql += `}\n`;
  }

  // 限制
  if (limit && limit > 0) {
    sparql += `LIMIT ${limit}\n`;
  } else {
    sparql += `LIMIT 500\n`;
  }

  return sparql;
}

/**
 * 构建聚合查询
 * SELECT (COUNT(?instance) AS ?value) WHERE { ... }
 */
export function buildAggregateQuery(
  config: AggregateVariableConfig,
  graphUri: string,
  objectTypeId: string,
): string {
  const { function: aggFunc, propertyId, sourceVariableId } = config;

  // 如果指定了 propertyId，则聚合该属性的值
  const aggExpr = propertyId && aggFunc !== 'count'
    ? `(${aggFunc.toUpperCase()}(?aggValue) AS ?value)`
    : `(COUNT(?instance) AS ?value)`;

  let sparql = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n`;
  sparql += `SELECT ${aggExpr} WHERE {\n`;
  sparql += `  GRAPH <${graphUri}> {\n`;

  if (objectTypeId.startsWith('http')) {
    sparql += `    ?instance a <${objectTypeId}> .\n`;
  } else {
    sparql += `    ?instance a ?type .\n`;
    sparql += `    FILTER(CONTAINS(STR(?type), "${escapeSparql(objectTypeId)}"))\n`;
  }

  if (propertyId && aggFunc !== 'count') {
    sparql += `    ?instance <${propertyId}> ?aggValue .\n`;
    sparql += `    FILTER(isLiteral(?aggValue))\n`;
  }

  sparql += `  }\n`;
  sparql += `}\n`;

  return sparql;
}

/**
 * 构建链接属性遍历查询
 * ?instance <linkType> ?linkedObj . ?linkedObj <linkedProperty> ?value
 */
export function buildLinkedPropertyQuery(
  instanceId: string,
  linkTypeId: string,
  linkedPropertyId: string,
  graphUri: string,
): string {
  return `
PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
SELECT ?linkedObj ?value WHERE {
  GRAPH <${graphUri}> {
    <${instanceId}> <${linkTypeId}> ?linkedObj .
    OPTIONAL { ?linkedObj <${linkedPropertyId}> ?value . }
  }
}
  `.trim();
}

/**
 * 构建存在性检查查询
 */
export function buildExistsQuery(instanceId: string, propertyId: string, value: unknown, graphUri: string): string {
  const escapedValue = typeof value === 'string'
    ? escapeSparql(value)
    : String(value);
  return `
PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
ASK WHERE {
  GRAPH <${graphUri}> {
    <${instanceId}> <${propertyId}> "${escapedValue}" .
  }
}
  `.trim();
}

/**
 * 构建 Filter 条件对应的 SPARQL 模式
 */
function buildFilterPattern(filter: FilterCondition, instanceVar: string): string {
  const { propertyId, operator, value } = filter;
  const escapedValue = typeof value === 'string' ? escapeSparql(value) : String(value);

  switch (operator) {
    case 'eq':
      return `    ?${instanceVar} <${propertyId}> ?v_${sanitizeVar(propertyId)} .\n` +
             `    FILTER(STR(?v_${sanitizeVar(propertyId)}) = "${escapedValue}")\n`;
    case 'neq':
      return `    OPTIONAL { ?${instanceVar} <${propertyId}> ?v_${sanitizeVar(propertyId)} . }\n` +
             `    FILTER(!BOUND(?v_${sanitizeVar(propertyId)}) || STR(?v_${sanitizeVar(propertyId)}) != "${escapedValue}")\n`;
    case 'contains':
      return `    ?${instanceVar} <${propertyId}> ?v_${sanitizeVar(propertyId)} .\n` +
             `    FILTER(CONTAINS(LCASE(STR(?v_${sanitizeVar(propertyId)})), LCASE("${escapedValue}")))\n`;
    case 'gt':
      return `    ?${instanceVar} <${propertyId}> ?v_${sanitizeVar(propertyId)} .\n` +
             `    FILTER(xsd:decimal(?v_${sanitizeVar(propertyId)}) > ${escapedValue})\n`;
    case 'lt':
      return `    ?${instanceVar} <${propertyId}> ?v_${sanitizeVar(propertyId)} .\n` +
             `    FILTER(xsd:decimal(?v_${sanitizeVar(propertyId)}) < ${escapedValue})\n`;
    case 'gte':
      return `    ?${instanceVar} <${propertyId}> ?v_${sanitizeVar(propertyId)} .\n` +
             `    FILTER(xsd:decimal(?v_${sanitizeVar(propertyId)}) >= ${escapedValue})\n`;
    case 'lte':
      return `    ?${instanceVar} <${propertyId}> ?v_${sanitizeVar(propertyId)} .\n` +
             `    FILTER(xsd:decimal(?v_${sanitizeVar(propertyId)}) <= ${escapedValue})\n`;
    case 'in': {
      const values = Array.isArray(value) ? value : [value];
      const escaped = values.map(v =>
        typeof v === 'string' ? `"${escapeSparql(v)}"` : String(v)
      ).join(', ');
      return `    ?${instanceVar} <${propertyId}> ?v_${sanitizeVar(propertyId)} .\n` +
             `    FILTER(STR(?v_${sanitizeVar(propertyId)}) IN (${escaped}))\n`;
    }
    default:
      return '';
  }
}

/** SPARQL 字符串转义 */
function escapeSparql(str: string): string {
  return str.replace(/\\/g, '\\\\').replace(/"/g, '\\"').replace(/\n/g, '\\n');
}

/** 变量名安全化 */
function sanitizeVar(name: string): string {
  return name.replace(/[^a-zA-Z0-9_]/g, '_').slice(0, 30);
}
