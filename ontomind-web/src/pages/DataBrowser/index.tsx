import React, { useState, useEffect, useCallback, useRef, useMemo } from 'react';
import {
  Card, Tabs, Table, Select, Space, Tag, Typography, Input, Button,
  Spin, Empty, Statistic, Row, Col, Alert, Tooltip, Modal, Popconfirm,
  message, Divider, Badge, Descriptions, Tree, List, Radio, Switch,
} from 'antd';
import {
  ApartmentOutlined, TableOutlined, SearchOutlined, CodeOutlined,
  DatabaseOutlined, InfoCircleOutlined, ReloadOutlined,
  CopyOutlined, ExpandOutlined, SafetyCertificateOutlined,
  ArrowRightOutlined, TeamOutlined, CloudServerOutlined,
  HistoryOutlined, ShareAltOutlined,
  FullscreenOutlined, FullscreenExitOutlined, MinusOutlined,
  PlusOutlined, DeleteOutlined,
} from '@ant-design/icons';
import { listInstances, listTenants } from '@/api/instantiation';
import { executeSparqlQuery, getObjectTypes, getLinkTypes, getPropertyStats, getOntologyOverviewStats, getSwrlVocabulary } from '@/api/ontology';
import client from '@/api/client';
import { getRuleInferenceStats, getRuleInferredTriples, batchTrace, getBcRuleHits, getZeroHitRules, deleteRule, deleteSwrlRuleFromTdb2 } from '@/api/rule';
import { copyToClipboard } from '@/utils/clipboard';
import { ellipseMultiRingOffsets, type EllipseRingOffset } from '@/utils/ellipseRing';
import { Network } from 'vis-network/standalone';
import SwrlDependencyGraph from '@/pages/OntologyManager/components/SwrlDependencyGraph';

const { Text } = Typography;
const { TextArea } = Input;

/** 节点颜色方案 */
const NODE_COLORS = [
  '#1677ff', '#722ed1', '#13c2c2', '#eb2f96', '#fa8c16',
  '#52c41a', '#2f54eb', '#faad14', '#f5222d', '#1d39c4',
  '#9254de', '#36cfc9', '#ff85c0', '#ffc53d', '#73d13d',
];

/** 解析 ObjectType.propertiesJson（该类挂载的数据属性列表），异常时返回空数组 */
const parseClassDataProps = (cls: any): any[] => {
  if (!cls?.propertiesJson) return [];
  try {
    const parsed = JSON.parse(cls.propertiesJson);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
};

/** 字节数 → 人类可读（B/KB/MB/GB/TB），供「空间大小」展示 */
const formatStorageSize = (bytes?: number | null): string => {
  if (!bytes || bytes <= 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let i = 0;
  let v = bytes;
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v.toFixed(v >= 100 || i === 0 ? 0 : 1)} ${units[i]}`;
};

interface InstantiatedVersion {
  id: string;
  taskId?: string;
  name: string;
  ontologyId: string;
  version?: string;
  versionName?: string;
  jenaModelName?: string;
  graphUri?: string;
  instanceId?: string;
  status?: string;
  description?: string;
  createdAt?: string;
  resultInfo?: string;
  tenantId?: string;
}

/** 按类统计后台回填轮询：间隔 3s × 200 次 ≈ 10 分钟，与后端 OVERVIEW_BACKFILL_TIMEOUT_MS 对齐。 */
const CLASS_STATS_POLL_INTERVAL_MS = 3000;
const CLASS_STATS_POLL_MAX_ATTEMPTS = 200;

/** SPARQL 查询预设模板。write=true 为 SPARQL 1.1 Update（INSERT/DELETE），会真实改写当前命名图。 */
const SPARQL_TEMPLATES: Array<{ label: string; query: string; write?: boolean }> = [
  {
    label: '所有类',
    query: `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
PREFIX owl: <http://www.w3.org/2002/07/owl#>

SELECT DISTINCT ?class ?label ?parentClass ?classType WHERE {
  ?class a owl:Class .
  FILTER(isURI(?class))
  FILTER(!STRSTARTS(STR(?class), "http://www.w3.org/2002/07/owl#"))
  FILTER(!STRSTARTS(STR(?class), "http://www.w3.org/1999/02/22-rdf-syntax-ns#"))
  FILTER(!STRSTARTS(STR(?class), "http://www.w3.org/2000/01/rdf-schema#"))
  FILTER(!STRSTARTS(STR(?class), "http://www.w3.org/2003/11/swrl#"))
  OPTIONAL { ?class rdfs:label ?label }
  OPTIONAL { ?class rdfs:subClassOf ?parentClass . FILTER(isURI(?parentClass)) FILTER(!STRSTARTS(STR(?parentClass), "http://www.w3.org/")) }
  BIND(IF(EXISTS { ?child rdfs:subClassOf ?class }, IF(BOUND(?parentClass), "中间类", "超类"), IF(BOUND(?parentClass), "继承类", "独立类")) AS ?classType)
}
ORDER BY ?class
LIMIT 500`,
  },
  {
    label: '所有实例',
    query: `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n\nSELECT ?instance ?type WHERE {\n  ?instance a ?type .\n  FILTER(!isBlank(?instance))\n  FILTER(!STRSTARTS(STR(?type), "http://www.w3.org/2003/11/swrl#"))\n  FILTER(!STRSTARTS(STR(?type), "http://www.w3.org/2002/07/owl#"))\n  FILTER(!STRSTARTS(STR(?type), "http://www.w3.org/1999/02/22-rdf-syntax-ns#"))\n  FILTER(!STRSTARTS(STR(?type), "http://www.w3.org/2000/01/rdf-schema#"))\n  FILTER(!STRSTARTS(STR(?type), "urn:ontomind:"))\n}\nLIMIT 9999`,
  },
  {
    label: '类实例统计',
    query: `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\nPREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n\nSELECT ?type ?label (COUNT(?instance) AS ?count) WHERE {\n  ?instance a ?type .\n  FILTER(!isBlank(?instance))\n  FILTER(isIRI(?type))\n  FILTER(!STRSTARTS(STR(?type), "http://www.w3.org/"))\n  FILTER(!STRSTARTS(STR(?type), "urn:ontomind:"))\n  OPTIONAL { ?type rdfs:label ?label . FILTER(LANG(?label) = '' || LANGMATCHES(LANG(?label), 'zh')) }\n}\nGROUP BY ?type ?label\nORDER BY DESC(?count)\nLIMIT 50`,
  },
  {
    label: '所有对象属性',
    query: `PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\nPREFIX owl: <http://www.w3.org/2002/07/owl#>\n\nSELECT DISTINCT ?prop ?label WHERE {\n  { ?prop a owl:ObjectProperty }\n  UNION\n  { ?s ?prop ?o . FILTER(!isLiteral(?o)) FILTER(!isBlank(?o)) FILTER(STR(?prop) != "http://www.w3.org/1999/02/22-rdf-syntax-ns#type") }\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2003/11/swrl#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2002/07/owl#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/1999/02/22-rdf-syntax-ns#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2000/01/rdf-schema#"))\n  OPTIONAL { ?prop rdfs:label ?label }\n}\nLIMIT 9999`,
  },
  {
    label: '所有数据属性',
    query: `PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\nPREFIX owl: <http://www.w3.org/2002/07/owl#>\n\nSELECT DISTINCT ?prop ?label WHERE {\n  { ?prop a owl:DatatypeProperty }\n  UNION\n  { ?s ?prop ?o . FILTER(isLiteral(?o)) FILTER(STR(?prop) != "http://www.w3.org/1999/02/22-rdf-syntax-ns#type") }\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2003/11/swrl#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2002/07/owl#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/1999/02/22-rdf-syntax-ns#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2000/01/rdf-schema#"))\n  OPTIONAL { ?prop rdfs:label ?label }\n}\nLIMIT 9999`,
  },
  {
    label: 'SWRL规则',
    query: `PREFIX swrl: <http://www.w3.org/2003/11/swrl#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>

SELECT ?rule (SAMPLE(?comment) AS ?swrlComment) (SAMPLE(COALESCE(?label, ?comment)) AS ?ruleName) WHERE {
  ?rule a swrl:Imp .
  OPTIONAL { ?rule rdfs:label ?label }
  OPTIONAL { ?rule rdfs:comment ?comment }
}
GROUP BY ?rule
LIMIT 9999`,
  },
  {
    label: 'SWRL规则详情',
    query: `PREFIX swrl: <http://www.w3.org/2003/11/swrl#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>

SELECT DISTINCT ?rule ?ruleName ?swrlComment WHERE {
  ?rule a swrl:Imp .
  OPTIONAL { ?rule rdfs:label ?label }
  OPTIONAL { ?rule rdfs:comment ?swrlComment }
  BIND(COALESCE(?label, ?swrlComment) AS ?ruleName)
}
LIMIT 9999`,
  },
  {
    label: 'SWRL规则涉及的类',
    query: `PREFIX swrl: <http://www.w3.org/2003/11/swrl#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>

SELECT DISTINCT ?rule ?ruleName ?swrlComment WHERE {
  ?rule a swrl:Imp .
  OPTIONAL { ?rule rdfs:label ?label }
  OPTIONAL { ?rule rdfs:comment ?swrlComment }
  BIND(COALESCE(?label, ?swrlComment) AS ?ruleName)
}
LIMIT 9999`,
  },
  {
    label: 'SWRL诊断',
    query: `PREFIX swrl: <http://www.w3.org/2003/11/swrl#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>

SELECT ?rule ?p ?o WHERE {
  ?rule a swrl:Imp .
  ?rule ?p ?o .
}
LIMIT 9999`,
  },
  {
    label: 'SWRL List结构',
    query: `PREFIX swrl: <http://www.w3.org/2003/11/swrl#>
PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>

SELECT ?rule ?listNode ?pred ?obj WHERE {
  ?rule a swrl:Imp .
  { ?rule swrl:body ?headNode . } UNION { ?rule swrl:head ?headNode . }
  {
    BIND(?headNode AS ?listNode)
  } UNION { ?headNode rdf:rest ?listNode }
  UNION { ?headNode rdf:rest/rdf:rest ?listNode }
  UNION { ?headNode rdf:rest/rdf:rest/rdf:rest ?listNode }
  UNION { ?headNode rdf:rest/rdf:rest/rdf:rest/rdf:rest ?listNode }
  UNION { ?headNode rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest ?listNode }
  UNION { ?headNode rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest ?listNode }
  UNION { ?headNode rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest ?listNode }
  UNION { ?headNode rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest ?listNode }
  UNION { ?headNode rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest ?listNode }
  UNION { ?headNode rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest/rdf:rest ?listNode }
  { ?listNode rdf:first ?obj . BIND("rdf:first" AS ?pred) }
  UNION
  { ?listNode rdf:rest ?obj . BIND("rdf:rest" AS ?pred) }
}
LIMIT 9999`,
  },
  {
    label: '命名个体',
    query: `PREFIX owl: <http://www.w3.org/2002/07/owl#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>

SELECT ?individual ?label ?type WHERE {
  ?individual a owl:NamedIndividual .
  OPTIONAL { ?individual rdfs:label ?label }
  OPTIONAL { ?individual a ?type . FILTER(?type != owl:NamedIndividual) FILTER(!STRSTARTS(STR(?type), "urn:ontomind:")) }
}
LIMIT 9999`,
  },
  {
    label: '三元组总数',
    query: `SELECT (COUNT(*) AS ?total) WHERE {\n  ?s ?p ?o .\n}`,
  },
  {
    label: '实例总数',
    query: `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n\nSELECT (COUNT(*) AS ?total) WHERE {\n  ?instance a ?type .\n  FILTER(!isBlank(?instance))\n  FILTER(isIRI(?type))\n  FILTER(!STRSTARTS(STR(?type), "http://www.w3.org/"))\n  FILTER(!STRSTARTS(STR(?type), "urn:ontomind:"))\n}`,
  },
  {
    label: '有实例的类总数',
    query: `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n\nSELECT (COUNT(DISTINCT ?type) AS ?total) WHERE {\n  ?instance a ?type .\n  FILTER(!isBlank(?instance))\n  FILTER(isIRI(?type))\n  FILTER(!STRSTARTS(STR(?type), "http://www.w3.org/"))\n  FILTER(!STRSTARTS(STR(?type), "urn:ontomind:"))\n}`,
  },
  {
    label: '对象属性总数',
    query: `PREFIX owl: <http://www.w3.org/2002/07/owl#>\n\nSELECT (COUNT(DISTINCT ?prop) AS ?total) WHERE {\n  ?prop a owl:ObjectProperty .\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2003/11/swrl#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2002/07/owl#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/1999/02/22-rdf-syntax-ns#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2000/01/rdf-schema#"))\n}`,
  },
  {
    label: '数据属性总数',
    query: `PREFIX owl: <http://www.w3.org/2002/07/owl#>\n\nSELECT (COUNT(DISTINCT ?prop) AS ?total) WHERE {\n  ?prop a owl:DatatypeProperty .\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2003/11/swrl#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2002/07/owl#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/1999/02/22-rdf-syntax-ns#"))\n  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/2000/01/rdf-schema#"))\n}`,
  },
  {
    label: 'SWRL规则总数',
    query: `PREFIX swrl: <http://www.w3.org/2003/11/swrl#>\n\nSELECT (COUNT(DISTINCT ?rule) AS ?total) WHERE {\n  ?rule a swrl:Imp .\n}`,
  },
  {
    label: '所有三元组',
    query: `SELECT ?s ?p ?o WHERE {\n  ?s ?p ?o .\n  FILTER(!isBlank(?s))\n}\nLIMIT 9999`,
  },
  {
    label: 'SWRL 规则溯源 — 推断三元组来源',
    query: `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n\nSELECT ?ruleName ?subject ?predicate ?object WHERE {\n  GRAPH ?g {\n    ?subject ?predicate ?object .\n  }\n  FILTER(CONTAINS(STR(?g), ":prov:rule:"))\n  BIND(STRAFTER(STR(?g), ":prov:rule:") AS ?ruleName)\n}\nLIMIT 9999`,
  },
  {
    label: 'SWRL 溯源 — 规则推断统计',
    query: `SELECT ?ruleName (COUNT(?s) AS ?inferredCount) WHERE {\n  GRAPH ?g {\n    ?s ?p ?o .\n  }\n  FILTER(CONTAINS(STR(?g), ":prov:rule:"))\n  BIND(STRAFTER(STR(?g), ":prov:rule:") AS ?ruleName)\n}\nGROUP BY ?ruleName\nORDER BY DESC(?inferredCount)`,
  },
  {
    label: 'SWRL 溯源 — 单规则推断详情',
    query: `SELECT ?subject ?predicate ?object WHERE {\n  GRAPH ?g {\n    ?subject ?predicate ?object .\n  }\n  FILTER(CONTAINS(STR(?g), ":prov:rule:你的规则名"))\n}\nLIMIT 9999`,
  },
  // ---------- SPARQL 1.1 Update（增 / 删 / 改）----------
  // 用法：先把 ex: 前缀改成你的本体命名空间，把实例/属性/字面量替换成实际值；
  // 实际的类与属性 IRI 可从上面的「所有类」「所有对象属性」「所有数据属性」模板里复制。
  // 更新自动限定在当前选中的命名图，无需写 GRAPH <...>。
  {
    label: '新增三元组（INSERT DATA）',
    write: true,
    query: `PREFIX ex: <http://example.org/your-namespace#>

# 新增实例及属性，执行后立即写入当前命名图
INSERT DATA {
  ex:instance_demo_1 a ex:YourClassName ;
    ex:yourProperty "示例值" .
}`,
  },
  {
    label: '删除三元组（DELETE DATA）',
    write: true,
    query: `PREFIX ex: <http://example.org/your-namespace#>

# 精确删除一条（或多条）已存在的三元组
DELETE DATA {
  ex:instance_demo_1 ex:yourProperty "示例值" .
}`,
  },
  {
    label: '按条件删除（DELETE WHERE）',
    write: true,
    query: `PREFIX ex: <http://example.org/your-namespace#>

# 删除所有匹配的三元组；变量模式会命中多条，谨慎执行
DELETE WHERE {
  ?s ex:yourProperty ?o .
}`,
  },
  {
    label: '修改属性值（DELETE + INSERT）',
    write: true,
    query: `PREFIX ex: <http://example.org/your-namespace#>

# 先删旧值再插新值：按条件定位，只改匹配的行
DELETE {
  ?s ex:yourProperty ?old .
}
INSERT {
  ?s ex:yourProperty "新值"
}
WHERE {
  ?s ex:yourProperty ?old .
  FILTER(STR(?old) = "旧值")
}`,
  },
  {
    label: '删除实例全部三元组',
    write: true,
    query: `# 删除某个实例作为主语的全部三元组（清理单个实例）
DELETE WHERE {
  <http://example.org/your-namespace#instance_demo_1> ?p ?o .
}`,
  },
];

/**
 * 粗判一段 SPARQL 是查询还是更新（仅用于前端提示/二次确认，最终以后端返回的 update 标志为准）。
 * 去掉注释行后按更新关键字判定：SPARQL 查询语法里不会出现 INSERT/DELETE 等关键字。
 */
function classifySparql(text: string): { isUpdate: boolean; isDestructive: boolean } {
  const body = text
    .split('\n')
    .filter(line => !line.trim().startsWith('#'))
    .join('\n');
  const isUpdate = /(^|\s)(INSERT|DELETE|LOAD|CLEAR|CREATE|DROP|COPY|MOVE|ADD|WITH)\s/i.test(body);
  const isDestructive = /(^|\s)(DELETE|CLEAR|DROP|COPY|MOVE)\s/i.test(body);
  return { isUpdate, isDestructive };
}

/** 简单的 URI 缩短（取最后一个 / 或 # 后的部分，并去除尖括号） */
function shortUri(uri: string): string {
  if (!uri) return '';
  const clean = uri.replace(/^<|>$/g, '');
  const idx = Math.max(clean.lastIndexOf('/'), clean.lastIndexOf('#'));
  if (idx > 0 && idx < clean.length - 1) return clean.substring(idx + 1);
  const lastColon = clean.lastIndexOf(':');
  if (lastColon >= 0 && lastColon < clean.length - 1) return clean.substring(lastColon + 1);
  return clean;
}

/** 判断值是否为 IRI（对象属性目标），而非字面量。
 *  后端对 URI 返回完整 IRI（http:// / urn: 等），对字面量返回词法形式；
 *  字面量里的 ':'（如 "2026-10-11T22:23:00+08:00" 的时间/时区分隔）不能被 shortenUri 误切成 "00"。 */
function isIriValue(value: string): boolean {
  if (!value) return false;
  return /^(https?|urn|mailto|file|ftp|tel):/i.test(value) || /^<.+>$/.test(value);
}

/** 鲁棒解析 involvedClasses / involvedDataProperties 为短名称数组
 *  支持格式：JSON数组字符串、逗号分隔、竖线分隔、已解析数组 */
function parseInvolvedList(v: any): string[] {
  if (!v) return [];
  if (Array.isArray(v)) return v.map((iri: string) => shortUri(iri));
  if (typeof v === 'string') {
    // 尝试 JSON 数组解析
    try {
      const arr = JSON.parse(v);
      if (Array.isArray(arr)) return arr.map((iri: string) => shortUri(iri));
    } catch { /* 非JSON，尝试其他分隔符 */ }
    // 尝试逗号分隔
    if (v.includes(',')) return v.split(',').map(s => shortUri(s.trim())).filter(Boolean);
    // 尝试竖线分隔
    if (v.includes('|')) return v.split('|').map(s => shortUri(s.trim())).filter(Boolean);
    // 尝试空格分隔
    if (v.trim().includes(' ')) return v.split(/\s+/).map(s => shortUri(s.trim())).filter(Boolean);
    // 单值
    const s = shortUri(v.trim());
    return s ? [s] : [];
  }
  return [];
}

/** 格式化 SWRL 原子表达式（处理 data:/obj:/builtin: 前缀） */
function formatSwrlAtomExpr(expr: string): string {
  if (!expr) return '';
  const separator = expr.includes(' ∧ ') ? ' ∧ ' : ', ';
  return expr.split(/ ∧ |, /).map((atom: string) => {
    if (atom.startsWith('data:')) {
      const inner = atom.replace('data:', '');
      const parenIdx = inner.indexOf('(');
      if (parenIdx > 0) {
        return shortUri(inner.substring(0, parenIdx)) + inner.substring(parenIdx) + '(data)';
      }
      return inner.split('/').pop() + '(data)';
    }
    if (atom.startsWith('obj:')) {
      const inner = atom.replace('obj:', '');
      const parenIdx = inner.indexOf('(');
      if (parenIdx > 0) {
        return shortUri(inner.substring(0, parenIdx)) + inner.substring(parenIdx) + '(obj)';
      }
      return inner.split('/').pop() + '(obj)';
    }
    if (atom.startsWith('builtin:')) {
      const inner = atom.replace('builtin:', '');
      const parenIdx = inner.indexOf('(');
      if (parenIdx > 0) {
        return shortUri(inner.substring(0, parenIdx)) + inner.substring(parenIdx);
      }
      return inner.split('/').pop() + '()';
    }
    return shortUri(atom);
  }).join(separator);
}

export default function DataBrowserPage() {
  const [ontologies, setOntologies] = useState<InstantiatedVersion[]>([]);
  const [selectedOntologyId, setSelectedOntologyId] = useState<string>('');
  const [loading, setLoading] = useState(false);

  // 租户列表
  const [tenants, setTenants] = useState<any[]>([]);

  // 按租户分组的已完成任务: { tenantId: { name: [versions] } }
  const [groupedTasks, setGroupedTasks] = useState<Record<string, Record<string, InstantiatedVersion[]>>>({});

  // 左侧列表搜索
  const [searchKeyword, setSearchKeyword] = useState('');

  // 元数据
  const [metadataLoading, setMetadataLoading] = useState(false);
  const [classStats, setClassStats] = useState<any[]>([]);
  // 按类统计尚未持久化（后台回填中），用于给「实例数据浏览」空列表一个可理解的提示而非「暂无数据」
  const [classStatsBackfilling, setClassStatsBackfilling] = useState(false);
  // 按类统计后台回填轮询句柄/次数：进入页面自动拉取，避免用户手动点「刷新」
  const classStatsPollTimerRef = useRef<number | null>(null);
  const classStatsPollAttemptsRef = useRef<number>(0);
  // 当前选中本体的最新值镜像（供异步轮询回调读取，避免闭包捕获到切换前的旧值）
  const selectedOntologyIdRef = useRef<string>('');
  // 类标签/短名 → 完整 IRI 映射（来自 TDB2 owl:Class 声明，用于解析无实例类或短名类的 IRI）
  const [classIriMap, setClassIriMap] = useState<Map<string, string>>(new Map());
  const [tripleCount, setTripleCount] = useState<number | null>(null);
  const [storageSizeBytes, setStorageSizeBytes] = useState<number | null>(null);
  const [instanceCount, setInstanceCount] = useState<number | null>(null);
  const [classCount, setClassCount] = useState<number | null>(null);
  const [objectPropertyCount, setObjectPropertyCount] = useState<number | null>(null);
  const [dataPropertyCount, setDataPropertyCount] = useState<number | null>(null);

  // Schema 图可视化
  const [schemaClasses, setSchemaClasses] = useState<any[]>([]);
  const [schemaProperties, setSchemaProperties] = useState<any[]>([]);
  const [schemaLoading, setSchemaLoading] = useState(false);
  const [activeMainTab, setActiveMainTab] = useState<string>('metadata');
  const [viewMode, setViewMode] = useState<'graph' | 'tree'>('graph');
  // 图形可视化：节点内是否展示该类挂载的数据属性（开关控制）
  const [showClassDataProps, setShowClassDataProps] = useState(false);
  const [isIndividualFullscreen, setIsIndividualFullscreen] = useState(false);
  const [isSchemaFullscreen, setIsSchemaFullscreen] = useState(false);
  const [schemaGraphZoom, setSchemaGraphZoom] = useState(1);
  const [individualGraphZoom, setIndividualGraphZoom] = useState(1);
  // 图形模式下被点击选中的类（右侧展示类详情、对象属性与数据属性）
  const [selectedSchemaClass, setSelectedSchemaClass] = useState<any>(null);
  // 图形模式下被点击选中的数据属性叶节点（右侧展示属性详情）
  const [selectedSchemaDataProp, setSelectedSchemaDataProp] = useState<{
    prop: any;
    ownerCls: any;
    label: string;
  } | null>(null);
  const graphContainerRef = useRef<HTMLDivElement>(null);
  const graphRef = useRef<any>(null);
  // 记录右侧详情面板是否展开，用于在展开/收起时重新适配图形视图
  const schemaPanelOpenRef = useRef(false);
  const schemaFullscreenWrapRef = useRef<HTMLDivElement>(null);
  const individualFullscreenWrapRef = useRef<HTMLDivElement>(null);

  // SPARQL
  const [sparqlQuery, setSparqlQuery] = useState(SPARQL_TEMPLATES[0].query);
  const [sparqlResult, setSparqlResult] = useState<any>(null);
  const [sparqlLoading, setSparqlLoading] = useState(false);

  // 实例浏览
  const [selectedClass, setSelectedClass] = useState<string>('');
  // 已对当前本体执行过「默认选中实例数最多的类」的标记（按本体维度，而非依赖 selectedClass 闭包）。
  // 切换本体时 selectedClass 仍是上一个本体的值（setState 异步），若用 !selectedClass 判会漏掉自动选中。
  const autoSelectedOntologyRef = useRef<string | null>(null);
  const [instanceData, setInstanceData] = useState<any[]>([]);
  const [instanceColumns, setInstanceColumns] = useState<any[]>([]);
  const [instanceLoading, setInstanceLoading] = useState(false);

  // SWRL 规则浏览
  const [rulesLoading, setRulesLoading] = useState(false);
  const [rulesData, setRulesData] = useState<any[]>([]);
  const [swrlSparqlRules, setSwrlSparqlRules] = useState<any[]>([]);
  const [swrlDetailRules, setSwrlDetailRules] = useState<any[]>([]);
  const [swrlStats, setSwrlStats] = useState({ dbSwrlCount: 0, tdb2SwrlCount: 0 });
  const [ruleTotalCount, setRuleTotalCount] = useState<number | null>(null);
  const [swrlDetailLoading, setSwrlDetailLoading] = useState(false);
  const [swrlActiveCard, setSwrlActiveCard] = useState<string | null>(null); // 'tdb2' | 'db' | null
  const [rulesSearch, setRulesSearch] = useState('');
  const [swrlSearch, setSwrlSearch] = useState('');

  // SWRL 推断溯源（仅对已实例化的库有意义）
  const [inferenceStats, setInferenceStats] = useState<Record<string, number>>({});
  const [ruleNameMap, setRuleNameMap] = useState<Record<string, string>>({}); // sanitized → DB name
  const [inferenceStatsLoaded, setInferenceStatsLoaded] = useState(false);
  const [bcRuleHits, setBcRuleHits] = useState<Record<string, number>>({});
  // 「执行了但 0 命中」的规则名清单（prov:zero-hit）
  const [zeroHitRules, setZeroHitRules] = useState<string[]>([]);
  // SWRL 执行依赖图弹窗（规则浏览 tab）
  const [execDagOpen, setExecDagOpen] = useState(false);
  const [inferModalOpen, setInferModalOpen] = useState(false);
  const [inferModalRule, setInferModalRule] = useState('');
  const [inferModalTriples, setInferModalTriples] = useState<Array<{subject: string; predicate: string; object: string}>>([]);
  const [inferModalLoading, setInferModalLoading] = useState(false);

  const handleShowRuleInferred = async (ruleName: string) => {
    setInferModalRule(ruleName);
    setInferModalTriples([]);
    setInferModalLoading(true);
    setInferModalOpen(true);
    try {
      // 直接传原始规则名：后端溯源图按 {graphUri}:prov:rule:{原规则名} 命名，
      // 中文规则名（如「成绩等级A」）不能被 sanitize 洗成「A」，否则查错图返回 0。
      const data = await getRuleInferredTriples(getProvGraphUri(), ruleName);
      setInferModalTriples(data?.triples || []);
    } catch (e: any) {
      message.error(e?.message || '加载推断结果失败');
    } finally {
      setInferModalLoading(false);
    }
  };

  // 删除 DB 中的业务规则（仅删除规则定义，不影响 TDB2 中已写入的规则与推断结果）
  const handleDeleteBusinessRule = async (ruleId: string, ruleName: string) => {
    try {
      await deleteRule(ruleId);
      message.success(`业务规则「${ruleName || '未命名'}」已删除`);
      await loadRulesData();
    } catch (e: any) {
      message.error(e?.message || '删除业务规则失败');
    }
  };

  // TDB2 SWRL 规则删除：弹窗让用户选择「是否同时清除推导结果」
  const [swrlDeleteTarget, setSwrlDeleteTarget] = useState<{ ruleIri: string; label: string } | null>(null);
  const [swrlDeleteRemoveInferred, setSwrlDeleteRemoveInferred] = useState(true);
  const [swrlDeleting, setSwrlDeleting] = useState(false);

  const handleDeleteSwrlRule = async () => {
    if (!swrlDeleteTarget) return;
    const { ruleIri, label } = swrlDeleteTarget;
    setSwrlDeleting(true);
    try {
      const inst = ontologies.find(o => o.id === selectedOntologyId);
      const ontologyId = inst?.ontologyId || selectedOntologyId;
      const name = label || ruleIri.split('#').pop() || ruleIri.split('/').pop() || '未命名';
      await deleteSwrlRuleFromTdb2(ontologyId, ruleIri, swrlDeleteRemoveInferred);
      message.success(swrlDeleteRemoveInferred
        ? `已删除规则「${name}」及其推导结果`
        : `已删除规则「${name}」（推断结果保留）`);
      setSwrlDeleteTarget(null);
      await loadRulesData();
    } catch (e: any) {
      message.error(e?.message || '删除 SWRL 规则失败');
    } finally {
      setSwrlDeleting(false);
    }
  };

  // 数据属性（Schema Tab 中展示）
  const [dataProperties, setDataProperties] = useState<any[]>([]);
  const [dataPropertiesLoading, setDataPropertiesLoading] = useState(false);

  // 个体关系图
  const [graphRelations, setGraphRelations] = useState<any[]>([]);
  const [graphDataLoading, setGraphDataLoading] = useState(false);
  const [graphPage, setGraphPage] = useState(0);
  const [hasMoreGraph, setHasMoreGraph] = useState(false);
  const [graphClassFilter, setGraphClassFilter] = useState<string[]>([]);
  const [graphPropFilter, setGraphPropFilter] = useState<string[]>([]);
  const [graphLayoutType, setGraphLayoutType] = useState<'force' | 'dagre'>('force');
  const [selectedIndividual, setSelectedIndividual] = useState<string | null>(null);
  const [individualDetail, setIndividualDetail] = useState<any[]>([]);
  const [individualDataProperties, setIndividualDataProperties] = useState<any[]>([]);
  const [individualObjectProperties, setIndividualObjectProperties] = useState<any[]>([]);
  const [individualDetailLoading, setIndividualDetailLoading] = useState(false);
  const individualGraphContainerRef = useRef<HTMLDivElement>(null);
  const individualGraphRef = useRef<any>(null);
  const individualGraphRenderEpoch = useRef<number>(0);

  // 个体搜索
  const [graphSearchKeyword, setGraphSearchKeyword] = useState('');
  const [graphIsSearchMode, setGraphIsSearchMode] = useState(false);
  const [graphSearchLoading, setGraphSearchLoading] = useState(false);
  const [graphSearchRelations, setGraphSearchRelations] = useState<any[]>([]);
  const [graphSearchHighlightNodes, setGraphSearchHighlightNodes] = useState<Set<string>>(new Set());
  // 独立节点列表（搜索匹配但无对象属性关系的个体 IRI）
  const [searchStandaloneIndividuals, setSearchStandaloneIndividuals] = useState<string[]>([]);

  // 个体关系图性能优化
  const [graphMaxNodes, setGraphMaxNodes] = useState<number>(300);
  const [graphHideLeafNodes, setGraphHideLeafNodes] = useState(false);
  const [graphRenderedStats, setGraphRenderedStats] = useState<{ nodes: number; edges: number; totalNodes: number; totalEdges: number }>({ nodes: 0, edges: 0, totalNodes: 0, totalEdges: 0 });
  const [graphRenderVersion, setGraphRenderVersion] = useState(0);
  const [graphDebugInfo, setGraphDebugInfo] = useState<string>('');

  const GRAPH_PAGE_SIZE = 2000;

  /** 安全销毁 vis-network 实例。
   *  vis-network 的 destroy() 会调用 container.removeChild(canvas)，
   *  若 React 条件渲染已先一步移除容器 div，则会抛出 NotFoundError。
   *  同时 vis-network 内部 requestAnimationFrame 循环在 DOM 被移除后
   *  也可能抛出同样的错误，因此调用方应在改变触发容器卸载的 state 前，
   *  先调用本函数并随后清空容器的 innerHTML。 */
  const safeDestroyNetwork = (networkRef: React.MutableRefObject<any>) => {
    if (!networkRef.current) return;
    try {
      networkRef.current.destroy();
    } catch {
      // 容器 DOM 已被 React 移除时，忽略 removeChild 错误
    } finally {
      networkRef.current = null;
    }
  };

  const selectedOntology = ontologies.find(o => o.id === selectedOntologyId);
  // 业务本体 id（依赖图接口按业务本体查询规则，而非实例 id）
  const businessOntologyId = selectedOntology?.ontologyId || selectedOntologyId;
  // 执行依赖图命中统计：memoize 避免每次渲染新建对象，导致依赖图随无关重渲染反复重建
  const swrlExecStats = useMemo(
    () => ({ fcHits: inferenceStats, bcHits: bcRuleHits, zeroHit: zeroHitRules }),
    [inferenceStats, bcRuleHits, zeroHitRules],
  );

  /** 获取当前选中实例的 TDB2 命名图标识（instanceId 优先，支持 OntologyController 自动解析） */
  const getJenaModelName = (): string => {
    const inst = ontologies.find(o => o.id === selectedOntologyId);
    return inst?.instanceId || inst?.jenaModelName || inst?.ontologyId || selectedOntologyId;
  };

  /** 获取溯源用的 graphUri（完整 IRI，如 http://ontomind.com/instance/学生成绩库1） */
  const getProvGraphUri = (): string => {
    const inst = ontologies.find(o => o.id === selectedOntologyId);
    return inst?.jenaModelName || inst?.graphUri || '';
  };

  // 加载所有租户的本体实例列表：以「实例 + 命名图有数据」为准，不再依赖是否还有 COMPLETED 任务。
  // 作业改绑/删除后实例数据仍在，也必须出现在知识库列表（旧实现用 loaded 任务过滤会把它们藏掉）。
  const loadOntologies = useCallback(async () => {
    setLoading(true);
    try {
      // 租户名解析失败不影响列表本身：退回用 tenantId 展示
      const allTenants = await listTenants().catch(() => []);
      // withStorage=true：后端回填 tripleCount（有 COMPLETED 任务时读缓存，否则在线计数）。
      const instances = await listInstances(true);
      const withData = (instances || []).filter((inst: any) => {
        // tripleCount 为 null 表示计数超时/失败：fail-open 保留，避免统计失败把实例藏掉
        if (inst.tripleCount == null) return true;
        return Number(inst.tripleCount) > 0;
      });
      const usedTenantIds = new Set(withData.map((i: any) => i.tenantId).filter(Boolean));
      // 只保留仍有数据的实例所属租户，按名称字母序排序
      const filteredTenants = (allTenants || [])
        .filter((t: any) => usedTenantIds.has(t.id))
        .sort((a: any, b: any) => String(a.name || '').localeCompare(String(b.name || '')));
      setTenants(filteredTenants);

      const allInstances: InstantiatedVersion[] = withData.map((inst: any) => ({
        id: inst.id,
        instanceId: inst.id,
        taskId: inst.id,
        name: inst.name || '未命名实例',
        ontologyId: inst.ontologyId,
        jenaModelName: inst.graphUri || inst.id,
        status: 'COMPLETED',
        description: inst.description,
        createdAt: inst.createdAt,
        tenantId: inst.tenantId,
      }));

      setOntologies(allInstances);

      // 按租户→名称分组：租户名、实例名按字母序，版本按创建时间倒序（作业类按创建时间）
      const grouped: Record<string, Record<string, InstantiatedVersion[]>> = {};
      allInstances.forEach((t) => {
        const tid = t.tenantId || 'default';
        if (!grouped[tid]) grouped[tid] = {};
        if (!grouped[tid][t.name]) grouped[tid][t.name] = [];
        grouped[tid][t.name].push(t);
      });
      const tenantNameOf = (tid: string) => filteredTenants.find((t: any) => t.id === tid)?.name || tid;
      const sortedGrouped: Record<string, Record<string, InstantiatedVersion[]>> = {};
      Object.keys(grouped)
        .sort((a, b) => tenantNameOf(a).localeCompare(tenantNameOf(b)))
        .forEach((tid) => {
          const nameMap = grouped[tid];
          const sortedNameMap: Record<string, InstantiatedVersion[]> = {};
          Object.keys(nameMap)
            .sort((a, b) => a.localeCompare(b))
            .forEach((name) => {
              sortedNameMap[name] = nameMap[name].slice().sort((a, b) =>
                new Date(b.createdAt || 0).getTime() - new Date(a.createdAt || 0).getTime());
            });
          sortedGrouped[tid] = sortedNameMap;
        });
      setGroupedTasks(sortedGrouped);

      if (allInstances.length > 0 && !selectedOntologyId) {
        setSelectedOntologyId(allInstances[0].id);
      }
    } catch (err) {
      console.error('加载实例化版本列表失败:', err);
    } finally {
      setLoading(false);
    }
  }, [selectedOntologyId]);

  useEffect(() => {
    loadOntologies();
  }, []);

  // 监听页面可见性变化，从其他页面返回时自动刷新列表
  useEffect(() => {
    const handleVisibilityChange = () => {
      if (document.visibilityState === 'visible') {
        loadOntologies();
      }
    };
    document.addEventListener('visibilitychange', handleVisibilityChange);
    return () => document.removeEventListener('visibilitychange', handleVisibilityChange);
  }, [loadOntologies]);

  // 全屏切换监听
  useEffect(() => {
    const handleFullscreenChange = () => {
      const isFs = !!document.fullscreenElement;
      if (!isFs) {
        setIsIndividualFullscreen(false);
        setIsSchemaFullscreen(false);
        // 退出全屏后延迟重绘，等待 DOM 恢复
        setTimeout(() => {
          setGraphRenderVersion(v => v + 1);
        }, 200);
      }
    };
    document.addEventListener('fullscreenchange', handleFullscreenChange);
    return () => document.removeEventListener('fullscreenchange', handleFullscreenChange);
  }, []);

  // 全屏切换 handler
  const handleToggleIndividualFullscreen = () => {
    const el = individualFullscreenWrapRef.current;
    if (!el) return;
    if (document.fullscreenElement) {
      document.exitFullscreen();
    } else {
      el.requestFullscreen();
      setIsIndividualFullscreen(true);
    }
  };

  const handleToggleSchemaFullscreen = () => {
    const el = schemaFullscreenWrapRef.current;
    if (!el) return;
    if (document.fullscreenElement) {
      document.exitFullscreen();
    } else {
      el.requestFullscreen();
      setIsSchemaFullscreen(true);
    }
  };

  // Schema 图缩放控制（vis-network）
  const handleSchemaZoomIn = () => {
    const g = graphRef.current;
    if (!g) return;
    const scale = g.getScale();
    const newScale = Math.min(scale * 1.2, 3);
    g.moveTo({ scale: newScale });
    setSchemaGraphZoom(newScale);
  };
  const handleSchemaZoomOut = () => {
    const g = graphRef.current;
    if (!g) return;
    const scale = g.getScale();
    const newScale = Math.max(scale / 1.2, 0.1);
    g.moveTo({ scale: newScale });
    setSchemaGraphZoom(newScale);
  };
  const handleSchemaZoomReset = () => {
    const g = graphRef.current;
    if (!g) return;
    g.fit({ animation: { duration: 400, easingFunction: 'easeInOutQuad' } });
    setSchemaGraphZoom(1);
  };

  // 个体关系图缩放控制（vis-network）
  const handleIndividualZoomIn = () => {
    const g = individualGraphRef.current;
    if (!g) return;
    const scale = g.getScale();
    const newScale = Math.min(scale * 1.2, 3);
    g.moveTo({ scale: newScale });
    setIndividualGraphZoom(newScale);
  };
  const handleIndividualZoomOut = () => {
    const g = individualGraphRef.current;
    if (!g) return;
    const scale = g.getScale();
    const newScale = Math.max(scale / 1.2, 0.1);
    g.moveTo({ scale: newScale });
    setIndividualGraphZoom(newScale);
  };
  const handleIndividualZoomReset = () => {
    const g = individualGraphRef.current;
    if (!g) return;
    g.fit({ animation: { duration: 400, easingFunction: 'easeInOutQuad' } });
    setIndividualGraphZoom(1);
  };

  // 选择本体后清空旧数据并加载新数据
  useEffect(() => {
    if (!selectedOntologyId) return;
    selectedOntologyIdRef.current = selectedOntologyId;
    // 清空右侧所有旧数据，避免切换时残留上一次的内容
    setMetadataLoading(false);
    setClassStats([]);
    setClassStatsBackfilling(false);
    setClassIriMap(new Map());
    setTripleCount(null);
    setStorageSizeBytes(null);
    setInstanceCount(null);
    setClassCount(null);
    setObjectPropertyCount(null);
    setDataPropertyCount(null);
    setSchemaClasses([]);
    setSchemaProperties([]);
    setSchemaLoading(false);
    setViewMode('graph');
    setSelectedSchemaClass(null);
    setSelectedSchemaDataProp(null);
    setSparqlQuery(SPARQL_TEMPLATES[0].query);
    setSparqlResult(null);
    setSparqlLoading(false);
    setSelectedClass('');
    // 切换本体后重置自动选中标记，令新本体重新默认选中实例数最多的类
    autoSelectedOntologyRef.current = null;
    setInstanceData([]);
    setInstanceColumns([]);
    setInstanceLoading(false);
    setRulesLoading(false);
    setRulesData([]);
    setSwrlSparqlRules([]);
    setSwrlDetailRules([]);
    setSwrlStats({ dbSwrlCount: 0, tdb2SwrlCount: 0 });
    setRuleTotalCount(null);
    setSwrlDetailLoading(false);
    setSwrlActiveCard(null);
    setDataProperties([]);
    setDataPropertiesLoading(false);
    setGraphRelations([]);
    setGraphDataLoading(false);
    setGraphPage(0);
    setHasMoreGraph(false);
    setGraphClassFilter([]);
    setGraphPropFilter([]);
    setSelectedIndividual(null);
    setIndividualDetail([]);
    setIndividualDataProperties([]);
    setIndividualObjectProperties([]);
    setIndividualDetailLoading(false);
    setGraphSearchKeyword('');
    setGraphIsSearchMode(false);
    setGraphSearchLoading(false);
    setGraphSearchRelations([]);
    setGraphSearchHighlightNodes(new Set());
    setSearchStandaloneIndividuals([]);
    setGraphRenderedStats({ nodes: 0, edges: 0, totalNodes: 0, totalEdges: 0 });
    setGraphDebugInfo('');
    // 销毁旧的图实例
    safeDestroyNetwork(graphRef);
    safeDestroyNetwork(individualGraphRef);
    // 切换本体时终止上一次可能仍在进行的按类统计轮询
    clearClassStatsPolling();
    // 加载新数据
    loadMetadata();
    loadSchemaData();
    loadRulesData();
    loadDataProperties();
    loadIndividualRelations(0);
    // 组件卸载 / 再次切换本体时清理轮询定时器
    return () => clearClassStatsPolling();
  }, [selectedOntologyId]);

  const clearClassStatsPolling = () => {
    if (classStatsPollTimerRef.current != null) {
      window.clearInterval(classStatsPollTimerRef.current);
      classStatsPollTimerRef.current = null;
    }
    classStatsPollAttemptsRef.current = 0;
  };

  // 超大实例库首次进入「实例数据浏览」时，按类统计可能仍在后台回填（classStats == null）。
  // 一进入页面就轮询 overview-stats，回填完成即自动填表 + 默认选中实例数最多的类，无需手动点「刷新」。
  const startClassStatsPolling = (modelName: string, ontologyId: string) => {
    clearClassStatsPolling();
    classStatsPollAttemptsRef.current = 0;
    classStatsPollTimerRef.current = window.setInterval(async () => {
      classStatsPollAttemptsRef.current += 1;
      // 本体已切换或超过最大轮询次数（≈后端 OVERVIEW_BACKFILL_TIMEOUT_MS）→ 停止
      if (selectedOntologyIdRef.current !== ontologyId || classStatsPollAttemptsRef.current > CLASS_STATS_POLL_MAX_ATTEMPTS) {
        clearClassStatsPolling();
        return;
      }
      const stats = await getOntologyOverviewStats(modelName).catch(() => null);
      // await 之后本体可能又切换了，再判一次，避免把旧本体的统计写到新本体
      if (selectedOntologyIdRef.current !== ontologyId) {
        clearClassStatsPolling();
        return;
      }
      // 三项计数可能在任务刚转 COMPLETED / 回填刚落库时由 resultInfo 补齐；逐次轮询一并落地，
      // 避免初始 COUNT 回退（超大库 30s 硬超时）失败后三张计数卡片永久为空、只有按类统计被补上。
      if (stats?.triplesCount != null) setTripleCount(Number(stats.triplesCount));
      if (stats?.instanceCount != null) setInstanceCount(Number(stats.instanceCount));
      if (stats?.classCount != null) setClassCount(Number(stats.classCount));
      // 回填完成即停止：classStats 由 null 变为数组（含空数组——零实例的库回填后就是 []，
      // 不能再按 length > 0 判断，否则会一直轮询到超时且空态永远显示「回填中」）。
      if (stats?.classStats != null && Array.isArray(stats.classStats)) {
        clearClassStatsPolling();
        setClassStats(stats.classStats);
        setClassStatsBackfilling(false);
        if (stats.classCount != null) setClassCount(Number(stats.classCount));
        else setClassCount(stats.classStats.length);
        // 默认选中实例数最多的类（已按 count 降序持久化），仅当确有实例时；按本体维度只自动选中一次
        if (stats.classStats.length > 0 && autoSelectedOntologyRef.current !== ontologyId) {
          loadInstancesForClass(stats.classStats[0].type);
          autoSelectedOntologyRef.current = ontologyId;
        }
      }
    }, CLASS_STATS_POLL_INTERVAL_MS);
  };

  const loadMetadata = async (force = false) => {
    setMetadataLoading(true);
    try {
      const modelName = getJenaModelName();
      // 概览三项统计优先读加载时持久化的值（超大实例库在线 COUNT 会超时），缺失字段回退 SPARQL。
      // force=true（手动「刷新」）时后端强制重算并返回 classStats=null，走下方轮询分支等新值。
      const overviewStats = await getOntologyOverviewStats(modelName, force).catch(() => null);

      // 概览对象存在但按类统计缺失 → 正在后台回填（首次打开超大库时为空列表给出可理解的提示）
      setClassStatsBackfilling(overviewStats != null && overviewStats.classStats == null);

      // 有持久化值时先落地三项计数
      if (overviewStats?.triplesCount != null) setTripleCount(Number(overviewStats.triplesCount));
      if (overviewStats?.storageSizeBytes != null) setStorageSizeBytes(Number(overviewStats.storageSizeBytes));
      if (overviewStats?.instanceCount != null) setInstanceCount(Number(overviewStats.instanceCount));
      if (overviewStats?.classCount != null) setClassCount(Number(overviewStats.classCount));

      // 所有类（schema 级小查询）+ 缺失字段的 COUNT 回退并行。
      // [2]（类实例统计，超大库 GROUP BY 同样超时）单独异步加载，不阻塞概览三项卡片——
      // 否则超大实例库每次打开概览都要等 [2] 的 30s 超时才渲染
      const [allClassesResult, tripleResult, instanceCountResult, classCountResult] = await Promise.all([
        executeSparqlQuery(modelName, SPARQL_TEMPLATES[0].query).catch(() => null),
        overviewStats?.triplesCount != null
          ? Promise.resolve(null)
          : executeSparqlQuery(modelName, SPARQL_TEMPLATES[11].query).catch(() => null),
        overviewStats?.instanceCount != null
          ? Promise.resolve(null)
          : executeSparqlQuery(modelName, SPARQL_TEMPLATES[12].query).catch(() => null),
        // 「有实例的类」在线 COUNT(DISTINCT ?type) 兜底：无 COMPLETED 任务的存量库（如默认实例）没有可持久化统计，
        // /overview-stats 无法回填，只能在线算；超大库该查询会触发 30s 硬超时护栏优雅失败为 null，卡片显示「-」。
        overviewStats?.classCount != null
          ? Promise.resolve(null)
          : executeSparqlQuery(modelName, SPARQL_TEMPLATES[13].query).catch(() => null),
      ]);

      // 构建类标签/短名 → 完整 IRI 映射（覆盖 owl:Class 声明，含无实例的类）
      if (allClassesResult?.success && allClassesResult?.bindings) {
        const map = new Map<string, string>();
        allClassesResult.bindings.forEach((b: any) => {
          const clsIri = b.class;
          if (!clsIri) return;
          const short = shortenUri(clsIri);
          if (short) map.set(short, clsIri);
          if (b.label) map.set(b.label, clsIri);
        });
        setClassIriMap(map);
      }

      if (overviewStats?.triplesCount == null && tripleResult?.success && tripleResult?.bindings?.[0]?.total) {
        setTripleCount(Number(tripleResult.bindings[0].total));
      }
      if (overviewStats?.instanceCount == null && instanceCountResult?.success && instanceCountResult?.bindings?.[0]?.total) {
        setInstanceCount(Number(instanceCountResult.bindings[0].total));
      }
      if (overviewStats?.classCount == null && classCountResult?.success && classCountResult?.bindings?.[0]?.total) {
        setClassCount(Number(classCountResult.bindings[0].total));
      }

      // 按类实例统计：优先读加载时持久化的值（超大实例库在线 GROUP BY + ORDER BY 会超时，
      // 导致「实例数据浏览」侧栏永久为空），缺失才回退在线 SPARQL_TEMPLATES[2]。
      const persistedClassStats = overviewStats?.classStats;
      // 接口正常但按类统计为空（刚被智能体 knowledge_update 写入、后端标记陈旧并在后台重算）：
      // 先清掉上次加载的旧表，避免继续展示写入前的类实例数；新值由轮询/在线兜底回填。
      if (overviewStats != null && persistedClassStats == null) {
        setClassStats([]);
      }
      if (persistedClassStats != null && Array.isArray(persistedClassStats)) {
        setClassStats(persistedClassStats);
        // 有实例的类：持久化精确值优先，缺失回退到按类统计行数
        if (overviewStats?.classCount == null) {
          setClassCount(persistedClassStats.length);
        }
        // 默认选中实例数最多的类（已按 count 降序持久化）；按本体维度只自动选中一次，
        // 后续「刷新」不再抢占用户手动选择
        if (persistedClassStats.length > 0 && autoSelectedOntologyRef.current !== selectedOntologyId) {
          loadInstancesForClass(persistedClassStats[0].type);
          autoSelectedOntologyRef.current = selectedOntologyId;
        }
      } else if (overviewStats == null || overviewStats.classStats != null) {
        // 仅当 overview-stats 接口本身失败（网络/服务异常）才回退在线 [2]。
        executeSparqlQuery(modelName, SPARQL_TEMPLATES[2].query)
          .catch(() => null)
          .then((statsResult) => {
            if (statsResult?.success && statsResult?.bindings) {
              setClassStats(statsResult.bindings);
              // 有实例的类：持久化值（精确去重类数）优先；缺失时回退到类实例统计行数（GROUP BY 有 LIMIT 50 截断）
              if (overviewStats?.classCount == null) {
                setClassCount(statsResult.bindings.length);
              }
              // 默认选中实例数最多的类（按本体维度只自动选中一次）
              if (statsResult.bindings.length > 0 && autoSelectedOntologyRef.current !== selectedOntologyId) {
                loadInstancesForClass(statsResult.bindings[0].type);
                autoSelectedOntologyRef.current = selectedOntologyId;
              }
            }
          });
      } else {
        // classStats == null 但接口正常，分两种情况：
        // 1) classCount 也为 null → 无 COMPLETED 任务的存量库（如默认实例），/overview-stats 没有可回填的任务，
        //    在线 [2] 兜底立即出数据（此类库很小，GROUP BY 不会超时/OOM）；同时仍启动轮询兜底（幂等无害）。
        // 2) classCount 有值但 classStats 缺失 → 大库按类统计仍在后台回填，在线 GROUP BY 会超时/OOM，
        //    只轮询等待回填，不跑在线 [2]。
        if (overviewStats?.classCount == null) {
          executeSparqlQuery(modelName, SPARQL_TEMPLATES[2].query)
            .catch(() => null)
            .then((statsResult) => {
              if (statsResult?.success && statsResult?.bindings) {
                setClassStats(statsResult.bindings);
                setClassStatsBackfilling(false);
                // 默认选中实例数最多的类（按本体维度只自动选中一次）
                if (statsResult.bindings.length > 0 && autoSelectedOntologyRef.current !== selectedOntologyId) {
                  loadInstancesForClass(statsResult.bindings[0].type);
                  autoSelectedOntologyRef.current = selectedOntologyId;
                }
              }
            });
        }
        startClassStatsPolling(modelName, selectedOntologyId);
      }
    } catch (err) {
      console.error('加载元数据失败:', err);
    } finally {
      setMetadataLoading(false);
    }
  };

  const loadSchemaData = async () => {
    setSchemaLoading(true);
    try {
      const inst = ontologies.find(o => o.id === selectedOntologyId);
      const ontologyId = inst?.ontologyId || selectedOntologyId;

      // ---- 从 API 加载类和对��属性 ----
      let classes: any[] = [];
      let properties: any[] = [];
      let needSparqlFallback = false;

      try {
        const [apiClasses, apiProperties] = await Promise.all([
          getObjectTypes(ontologyId).catch(() => []),
          getLinkTypes(ontologyId).catch(() => []),
        ]);
        classes = apiClasses || [];
        properties = apiProperties || [];

        // 检查属性是否缺少 domain/range（sourceType/targetType）
        // 如果属性为空，或者有属性但缺少 domain/range，都需要 SPARQL 回退
        const hasValidDomainRange = properties.length > 0 &&
          properties.some((p: any) => (p.sourceType || p.domain) && (p.targetType || p.range));
        if (!hasValidDomainRange) {
          if (properties.length === 0) {
            console.warn('API 未返回对象属性，尝试从 TDB2 SPARQL 查询...');
          } else {
            console.warn('API 返回的对象属性缺少 domain/range，尝试从 TDB2 SPARQL 补充...');
          }
          needSparqlFallback = true;
        }
      } catch {
        console.warn('本体 Schema API 失败，尝试从 TDB2 SPARQL 查询...');
        needSparqlFallback = true;
      }

      // ---- SPARQL 回退：加载类或属性 ----
      if (needSparqlFallback) {
        try {
          const modelName = getJenaModelName();

          // 回退加载类
          if (classes.length === 0) {
            const classResult = await executeSparqlQuery(modelName, SPARQL_TEMPLATES[0].query);
            if (classResult?.success && classResult?.bindings) {
              classes = classResult.bindings.map((b: any) => ({
                iri: b.class || '',
                label: b.label || shortenUri(b.class || ''),
                parentIri: b.parentClass || '',
              }));
            }
          }

          // 回退加载对象属性（含 domain/range）
          const propQuery = `PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
PREFIX owl: <http://www.w3.org/2002/07/owl#>

SELECT DISTINCT ?prop ?label ?domain ?range WHERE {
  { ?prop a owl:ObjectProperty }
  UNION
  { ?s ?prop ?o . FILTER(isURI(?o)) FILTER(?prop != rdf:type) }
  OPTIONAL { ?prop rdfs:label ?label }
  OPTIONAL { ?prop rdfs:domain ?domain }
  OPTIONAL { ?prop rdfs:range ?range }
}
LIMIT 9999`;
          const propResult = await executeSparqlQuery(modelName, propQuery);
          if (propResult?.success && propResult?.bindings) {
            properties = propResult.bindings
              .filter((b: any) => b.prop)
              .map((b: any) => ({
                iri: b.prop || '',
                label: b.label || shortenUri(b.prop || ''),
                sourceType: b.domain || '',
                targetType: b.range || '',
                domain: b.domain || '',
                range: b.range || '',
              }));
          }

          // 如果 SPARQL rdfs:domain/rdfs:range 也为空，从实例数据推断
          const stillMissingDomainRange = properties.length > 0 &&
            !properties.some((p: any) => (p.sourceType || p.domain) && (p.targetType || p.range));
          if (stillMissingDomainRange || properties.length === 0) {
            const inferQuery = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
PREFIX owl: <http://www.w3.org/2002/07/owl#>

SELECT DISTINCT ?prop ?domainClass ?rangeClass ?label WHERE {
  ?s ?prop ?o .
  FILTER(isURI(?s) && isURI(?o))
  FILTER(?prop != rdf:type)
  FILTER(!STRSTARTS(STR(?prop), "http://www.w3.org/"))
  ?s a ?domainClass .
  ?o a ?rangeClass .
  FILTER(?domainClass != owl:NamedIndividual)
  FILTER(?rangeClass != owl:NamedIndividual)
  OPTIONAL { ?prop rdfs:label ?label }
}
LIMIT 9999`;
            const inferResult = await executeSparqlQuery(modelName, inferQuery);
            if (inferResult?.success && inferResult?.bindings && inferResult.bindings.length > 0) {
              // 合并同一属性的多个 domain/range
              const propMap = new Map<string, any>();
              inferResult.bindings.forEach((b: any) => {
                if (!b.prop) return;
                const key = b.prop;
                if (!propMap.has(key)) {
                  propMap.set(key, {
                    iri: b.prop,
                    label: b.label || shortenUri(b.prop),
                    sourceType: b.domainClass || '',
                    targetType: b.rangeClass || '',
                    domain: b.domainClass || '',
                    range: b.rangeClass || '',
                  });
                }
              });
              if (propMap.size > 0) {
                properties = Array.from(propMap.values());
              }
            }
          }
        } catch (e) {
          console.warn('SPARQL Schema 回退失败:', e);
        }
      }

      const sortByLabel = (arr: any[]) => arr.slice().sort((a: any, b: any) =>
        String(a.label || a.iri || '').localeCompare(String(b.label || b.iri || '')));
      setSchemaClasses(sortByLabel(classes));
      setSchemaProperties(sortByLabel(properties));
    } catch (err) {
      console.error('加载 Schema 失败:', err);
      setSchemaClasses([]);
      setSchemaProperties([]);
    } finally {
      setSchemaLoading(false);
    }
  };

  // 加载 SWRL 规则数据
  const loadRulesData = async () => {
    if (!selectedOntologyId) return;
    setRulesLoading(true);
    try {
      const modelName = getJenaModelName();
      const inst = ontologies.find(o => o.id === selectedOntologyId);
      // 并行从 DB 和 SPARQL 查询规则（本体可能已删除，catch 异常）
      // SPARQL_TEMPLATES: 5=SWRL规则列表, 16=SWRL规则总数
      // 业务规则 API 用 totalElements 精确计数（不受 ?size=1000 限制）
      const ontologyId = inst?.ontologyId || selectedOntologyId;
      const [dbRulesResult, sparqlResult, swrlCountResult] = await Promise.all([
        client.get(`/rules/ontology/${ontologyId}?size=1000`).catch(() => ({ data: { content: [], totalElements: 0 } })),
        executeSparqlQuery(modelName, SPARQL_TEMPLATES[5].query).catch(() => null),
        executeSparqlQuery(modelName, SPARQL_TEMPLATES[16].query).catch(() => null),
      ]);
      const dbRules: any[] = Array.isArray(dbRulesResult.data)
        ? dbRulesResult.data
        : (dbRulesResult.data?.content || []);
      const dbRuleTotalCount: number = Array.isArray(dbRulesResult.data)
        ? dbRulesResult.data.length
        : (dbRulesResult.data?.totalElements || 0);
      setRulesData(dbRules.slice().sort((a: any, b: any) =>
        String(a.name || '').localeCompare(String(b.name || ''))));
      setRuleTotalCount(dbRuleTotalCount);
      // Build sanitized → DB name mapping for provenance display.
      // batchTrace 返回的图后缀按 \p{L}\p{N}_ sanitize（保留中文），须用同口径（Unicode 优先）建键，
      // 否则含特殊字符的中文规则名反查不到 DB 原始名，SWRL来源 列会显示带下划线的 sanitize 名。
      const sanitizeUnicode = (n: string) => (n || '').replace(/[^\p{L}\p{N}_]/gu, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
      const sanitizeAscii = (n: string) => (n || '').replace(/[^a-zA-Z0-9_]/g, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
      const nm: Record<string, string> = {};
      (dbRules || []).forEach((r: any) => {
        if (r.name) {
          nm[sanitizeUnicode(r.name)] = r.name;
          nm[sanitizeAscii(r.name)] = r.name;
        }
      });
      setRuleNameMap(nm);
      if (sparqlResult?.success && sparqlResult?.bindings) {
        setSwrlSparqlRules(sparqlResult.bindings.slice().sort((a: any, b: any) =>
          shortUri(a.rule || '').localeCompare(shortUri(b.rule || ''), undefined, { numeric: true, sensitivity: 'base' })));
      } else {
        setSwrlSparqlRules([]);
      }

      // 计算 SWRL 统计（使用 COUNT 查询精确计数）
      const dbSwrlCount = (dbRules || []).filter((r: any) => r.type === 'SWRL' || r.swrlRule).length;
      const tdb2SwrlCount = (swrlCountResult?.success && swrlCountResult?.bindings?.[0]?.total)
        ? Number(swrlCountResult.bindings[0].total) : 0;
      setSwrlStats({ dbSwrlCount, tdb2SwrlCount });

      // 加载推断统计（仅对已实例化的库有意义）
      try {
        const stats = await getRuleInferenceStats(getProvGraphUri());
        setInferenceStats(stats?.stats || {});
        setInferenceStatsLoaded(true);
      } catch {
        setInferenceStats({});
        setInferenceStatsLoaded(true);
      }
      // 加载 BC（反向链）规则命中统计（chat sparql_query 触发）
      try {
        const bc = await getBcRuleHits(getProvGraphUri());
        setBcRuleHits(bc?.hits || {});
      } catch {
        setBcRuleHits({});
      }
      // 加载「执行了但 0 命中」的规则清单（prov:zero-hit）
      try {
        const zh = await getZeroHitRules(getProvGraphUri());
        setZeroHitRules(zh?.rules || []);
      } catch {
        setZeroHitRules([]);
      }
    } catch (err) {
      console.error('加载规则数据失败:', err);
      setRulesData([]);
      setSwrlSparqlRules([]);
    } finally {
      setRulesLoading(false);
    }
  };

  // 规则执行（测试规则并结果写入TDB2）后，溯源/命中结果会变化：监听 LogicRulesView 派发的全局事件，刷新规则浏览数据
  const loadRulesDataRef = useRef<() => void>(() => {});
  useEffect(() => { loadRulesDataRef.current = loadRulesData; }, [loadRulesData]);
  useEffect(() => {
    const onRulesChanged = () => { loadRulesDataRef.current(); };
    window.addEventListener('swrl-rules-changed', onRulesChanged);
    return () => window.removeEventListener('swrl-rules-changed', onRulesChanged);
  }, []);

  // 加载 SWRL 规则详情（包含 body/head 原子）
  const loadSwrlDetails = async () => {
    if (!selectedOntologyId) return;
    setSwrlDetailLoading(true);
    try {
      const modelName = getJenaModelName();
      const result = await executeSparqlQuery(modelName, SPARQL_TEMPLATES[6].query);
      if (result?.success && result?.bindings) {
        setSwrlDetailRules(result.bindings);
      } else {
        setSwrlDetailRules([]);
      }
    } catch {
      setSwrlDetailRules([]);
    } finally {
      setSwrlDetailLoading(false);
    }
  };

  // 加载数据属性（对象属性列表已由 loadSchemaData 从 DB link-types 提供，见「对象属性」卡片）
  const loadDataProperties = async () => {
    if (!selectedOntologyId) return;
    setDataPropertiesLoading(true);
    try {
      const inst = ontologies.find(o => o.id === selectedOntologyId);
      const ontologyId = inst?.ontologyId || selectedOntologyId;
      // 超大实例库（9M 三元组）上「所有数据属性」SPARQL 全表扫（UNION + FILTER(isLiteral) + DISTINCT）
      // 必触发 30s 硬超时 → 列表恒空。改为从 DB 词汇表（LinkType + ObjectType.propertiesJson）读数据属性列表，
      // 与 /property-stats 的 countDataPropertiesFromDb 同源、口径一致，不再依赖在线全图扫描。
      const [vocabulary, propertyStats] = await Promise.all([
        getSwrlVocabulary(ontologyId).catch(() => null),
        getPropertyStats(ontologyId).catch(() => null),
      ]);
      const sortByProp = (arr: any[]) => arr.slice().sort((a: any, b: any) =>
        String(a.label || a.prop || a.iri || '').localeCompare(String(b.label || b.prop || b.iri || '')));
      // 对齐旧 SPARQL 结果的字段名（prop=IRI, label=标签），「数据属性」卡片按 p.prop 渲染
      setDataProperties(sortByProp((vocabulary?.dataProperties || []).map((p: any) => ({
        prop: p.iri,
        label: p.label,
      }))));
      // 对象属性/数据属性计数统一走后端统计，避免前端重复实现导致口径漂移
      setObjectPropertyCount(propertyStats?.objectPropertyCount ?? 0);
      setDataPropertyCount(propertyStats?.dataPropertyCount ?? 0);
    } catch {
      setDataProperties([]);
    } finally {
      setDataPropertiesLoading(false);
    }
  };

  // 加载个体关系图数据
  const loadIndividualRelations = async (page: number = 0) => {
    if (!selectedOntologyId) return;
    setGraphDataLoading(true);
    try {
      const modelName = getJenaModelName();
      const offset = page * GRAPH_PAGE_SIZE;
      const query = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>

SELECT ?subject ?subjectClass ?predicate ?object ?objectClass WHERE {
  ?subject ?predicate ?object .
  OPTIONAL { ?subject a ?subjectClass }
  OPTIONAL { ?object a ?objectClass }
  FILTER(isURI(?subject) && isURI(?object))
  FILTER(?predicate != rdf:type)
  FILTER(!STRSTARTS(STR(?predicate), "http://www.w3.org/"))
  # 推理器内部元数据（urn:x-hp-jena:rubrik/ 的 xsdBase/xsdRange）不是实例关系，历史数据里可能残留
  FILTER(!STRSTARTS(STR(?predicate), "urn:x-hp-jena:"))
}
LIMIT ${GRAPH_PAGE_SIZE}
OFFSET ${offset}`;
      const result = await executeSparqlQuery(modelName, query);
      if (result?.success && result?.bindings) {
        if (page === 0) {
          setGraphRelations(result.bindings);
        } else {
          setGraphRelations(prev => [...prev, ...result.bindings]);
        }
        setGraphPage(page);
        setHasMoreGraph(result.bindings.length >= GRAPH_PAGE_SIZE);
        if (page === 0) setGraphRenderVersion(v => v + 1);
      } else {
        if (page === 0) { setGraphRelations([]); setGraphRenderVersion(v => v + 1); }
        setHasMoreGraph(false);
      }
    } catch (err) {
      console.error('加载个体关系失败:', err);
      if (page === 0) { setGraphRelations([]); setGraphRenderVersion(v => v + 1); }
    } finally {
      setGraphDataLoading(false);
    }
  };

  // 加载个体详情（区分数据属性和对象属性）
  const loadIndividualDetail = async (individualIri: string) => {
    setIndividualDetailLoading(true);
    setSelectedIndividual(individualIri);
    try {
      const modelName = getJenaModelName();
      const query = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>

SELECT ?property ?propertyLabel ?value (isLiteral(?value) AS ?isDataProp) WHERE {
  <${individualIri}> ?property ?value .
  FILTER(?property != rdf:type)
  OPTIONAL { ?property rdfs:label ?propertyLabel . FILTER(LANG(?propertyLabel) = '' || LANGMATCHES(LANG(?propertyLabel), 'zh')) }
}
LIMIT 9999`;
      const result = await executeSparqlQuery(modelName, query);
      if (result?.success && result?.bindings) {
        const allProps = result.bindings;
        setIndividualDetail(allProps);
        // 区分数据属性（字面量值）和对象属性（IRI 值）
        const dataProps = allProps.filter((r: any) => r.isDataProp !== 'false' && r.isDataProp !== false);
        const objProps = allProps.filter((r: any) => r.isDataProp === 'false' || r.isDataProp === false);
        setIndividualDataProperties(dataProps);
        setIndividualObjectProperties(objProps);
      } else {
        setIndividualDetail([]);
        setIndividualDataProperties([]);
        setIndividualObjectProperties([]);
      }
    } catch (err) {
      console.error('加载个体详情失败:', err);
      setIndividualDetail([]);
      setIndividualDataProperties([]);
      setIndividualObjectProperties([]);
    } finally {
      setIndividualDetailLoading(false);
    }
  };

  // 搜索个体：根据关键字查找个体及其关联个体
  // 分两步：1) 搜索任意属性值匹配关键字的个体（含所有字面量数据属性，不限于 rdfs:label）
  //         2) 查找这些个体的对象属性关系（用于关系图渲染）
  // 与原实现的区别：
  //   a) 步骤1 搜索所有 isLiteral 属性值，而非仅 rdfs:label + IRI
  //   b) 步骤2 将 ?object a ?objectClass 改为 OPTIONAL（部分个体可能缺 rdf:type）
  const searchIndividuals = async (keyword: string) => {
    if (!keyword.trim() || !selectedOntologyId) return;
    // 在 React 可能移除容器 div 之前，主动销毁旧 vis-network 实例并清空 DOM
    safeDestroyNetwork(individualGraphRef);
    if (individualGraphContainerRef.current) {
      individualGraphContainerRef.current.innerHTML = '';
    }
    setGraphSearchLoading(true);
    setGraphIsSearchMode(true);
    setGraphSearchKeyword(keyword);
    setSearchStandaloneIndividuals([]); // 新搜索时清空独立节点
    const kw = keyword.trim();
    const kwLower = kw.toLowerCase();
    // 转义 REGEX 特殊字符
    const escapedKw = kw.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    let matchedIris: string[] = [];
    try {
      const modelName = getJenaModelName();

      // 步骤1：搜索任意属性值匹配关键字的个体
      // 搜索范围：任意字面量数据属性值 + IRI 字符串（不再仅限于 rdfs:label）
      const matchQuery = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>

SELECT DISTINCT ?individual WHERE {
  ?individual ?prop ?value .
  FILTER(isURI(?individual))
  FILTER(
    (isLiteral(?value) && REGEX(STR(?value), "${escapedKw}")) ||
    REGEX(STR(?individual), "${escapedKw}")
  )
}
LIMIT 9999`;
      console.log('[searchIndividuals] 步骤1: 搜索匹配个体, keyword=', kw);
      const matchResult = await executeSparqlQuery(modelName, matchQuery);
      console.log('[searchIndividuals] 步骤1结果:', {
        success: matchResult?.success,
        bindingsCount: matchResult?.bindings?.length,
        sampleIRIs: (matchResult?.bindings || []).slice(0, 5).map((r: any) => r.individual),
      });
      matchedIris = (matchResult?.bindings || [])
        .map((r: any) => r.individual)
        .filter(Boolean);

      if (matchedIris.length === 0) {
        console.log('[searchIndividuals] 步骤1: 未找到任何匹配个体');
        setGraphSearchRelations([]);
        setGraphSearchHighlightNodes(new Set());
        message.info(`未找到匹配 "${keyword}" 的个体`);
        setGraphSearchLoading(false);
        return;
      }

      console.log(`[searchIndividuals] 步骤1: 找到 ${matchedIris.length} 个匹配个体`);

      // 步骤2：查询这些个体的对象属性关系
      // 限制最多 100 个 IRI 构建 VALUES 子句，避免查询字符串过长
      const maxValuesIris = matchedIris.slice(0, 100);
      const iriValues = maxValuesIris
        .map(iri => `<${iri.replace(/^<|>$/g, '')}>`)
        .join(' ');
      // 使用 UNION 替代 FILTER(?subject = ?matchNode || ?object = ?matchNode)
      // TDB2 能通过 SPO/POS 索引直接定位，避免全表扫描
      const relQuery = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>

SELECT ?subject ?subjectClass ?predicate ?object ?objectClass ?sLabel ?oLabel WHERE {
  {
    VALUES ?subject { ${iriValues} }
    ?subject ?predicate ?object .
    FILTER(isURI(?object))
  } UNION {
    VALUES ?object { ${iriValues} }
    ?subject ?predicate ?object .
    FILTER(isURI(?subject))
  }
  OPTIONAL { ?subject a ?subjectClass }
  OPTIONAL { ?object a ?objectClass }
  FILTER(?predicate != rdf:type)
  FILTER(!STRSTARTS(STR(?predicate), "http://www.w3.org/"))
  FILTER(!STRSTARTS(STR(?predicate), "urn:x-hp-jena:"))
  OPTIONAL { ?subject rdfs:label ?sLabel }
  OPTIONAL { ?object rdfs:label ?oLabel }
}
LIMIT 2000`;
      console.log('[searchIndividuals] 步骤2: 查询关系, VALUES IRI数=', maxValuesIris.length);

      const result = await executeSparqlQuery(modelName, relQuery);
      console.log('[searchIndividuals] 步骤2结果:', {
        success: result?.success,
        bindingsCount: result?.bindings?.length,
        error: result?.error,
      });

      if (result?.success && result?.bindings && result.bindings.length > 0) {
        const bindings = result.bindings;
        setGraphSearchRelations(bindings);
        // 计算匹配关键字的节点（高亮节点）
        const iriSet = new Set(matchedIris);
        const highlightNodes = new Set<string>();
        bindings.forEach((r: any) => {
          const subj = r.subject || '';
          const obj = r.object || '';
          const sLabel = r.sLabel || '';
          const oLabel = r.oLabel || '';
          if (iriSet.has(subj) || (sLabel && sLabel.toLowerCase().includes(kwLower))) {
            highlightNodes.add(subj);
          }
          if (iriSet.has(obj) || (oLabel && oLabel.toLowerCase().includes(kwLower))) {
            highlightNodes.add(obj);
          }
        });
        setGraphSearchHighlightNodes(highlightNodes);
        setGraphRenderVersion(v => v + 1);
      } else {
        // 匹配个体存在，但无对象属性关系（独立个体或仅有数据属性）
        // 使用 HTML/CSS 可视化渲染独立节点，不走图渲染
        console.log('[searchIndividuals] 匹配个体无对象属性关系，展示独立节点列表');
        const displayIris = matchedIris.slice(0, 50);
        setGraphSearchRelations([]);
        setGraphSearchHighlightNodes(new Set(displayIris));
        setSearchStandaloneIndividuals(displayIris);
        if (matchedIris.length > 50) {
          message.info(`找到 ${matchedIris.length} 个匹配个体（含无关系数据的独立节点），已显示前 50 个`);
        } else {
          message.info(`找到 ${matchedIris.length} 个匹配个体，均无对象属性关系，已显示为独立节点`);
        }
      }
    } catch (err) {
      console.error('[searchIndividuals] 搜索失败:', err);
      setGraphSearchRelations([]);
      // 步骤2失败时，使用步骤1已匹配的IRI展示为独立节点，避免"0节点0边"的空白结果
      if (matchedIris.length > 0) {
        const displayIris = matchedIris.slice(0, 50);
        setGraphSearchHighlightNodes(new Set(displayIris));
        setSearchStandaloneIndividuals(displayIris);
        message.warning(`搜索 "${keyword}" 时关系查询失败，已展示 ${displayIris.length} 个匹配个体为独立节点`);
      } else {
        setGraphSearchHighlightNodes(new Set());
        message.error(`搜索 "${keyword}" 失败，请检查网络或重试`);
      }
    } finally {
      setGraphSearchLoading(false);
    }
  };

  // 清除搜索
  const clearSearch = () => {
    // 在 React 可能移除容器 div 之前，主动销毁旧 vis-network 实例并清空 DOM
    safeDestroyNetwork(individualGraphRef);
    if (individualGraphContainerRef.current) {
      individualGraphContainerRef.current.innerHTML = '';
    }
    setGraphIsSearchMode(false);
    setGraphSearchKeyword('');
    setGraphSearchRelations([]);
    setGraphSearchHighlightNodes(new Set());
    setSearchStandaloneIndividuals([]);
    setGraphRenderVersion(v => v + 1);
  };

  // 加载某个类的所有实例及其属性
  const loadInstancesForClass = async (classIri: string | undefined) => {
    if (!classIri) {
      setSelectedClass('');
      setInstanceData([]);
      setInstanceColumns([]);
      return;
    }
    setSelectedClass(classIri);
    setInstanceLoading(true);
    try {
      // 确保 IRI 不带多余尖括号
      const cleanIri = classIri.replace(/^<|>$/g, '');
      const modelName = getJenaModelName();

      // 分两步查询，保证「实例详情」行数与「按类统计」COUNT 口径一致：
      // 1) 权威实例清单（与该类统计 COUNT 一致：非空白节点 + 该类 rdf:type），
      //    实例行数由此清单决定，不受属性条数/LIMIT 影响；
      // 2) 属性三元组（排除 rdf:type）只用于填充单元格，LIMIT 仅防超大属性集，
      //    截断只影响部分属性值，不会丢实例行。
      // LIMIT 防超大类（如百万级实例的类）结果集过大导致 SPARQL 30s 超时/浏览器 OOM；
      // 该上限只影响「实例详情」表显示条数，不影响侧栏按类统计 COUNT。
      // 注意：不能用 SELECT DISTINCT——TDB2 三元组本身无重复，`?instance a <class>` 每个实例恰好一条，
      // DISTINCT 会让 Jena 在应用 LIMIT 前先把该类的全部实例（可能数百万）物化去重，必触发 30s 硬超时；
      // 去掉 DISTINCT 后 LIMIT 直接流式截断，走 rdf:type 索引秒级返回前 10000 条。
      const listQuery = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>

SELECT ?instance WHERE {
  ?instance a <${cleanIri}> .
  FILTER(!isBlank(?instance))
}
LIMIT 10000`;
      const propQuery = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>

SELECT ?instance ?property ?value WHERE {
  ?instance a <${cleanIri}> .
  ?instance ?property ?value .
  FILTER(?property != rdf:type)
}
LIMIT 50000`;
      const [listResult, propResult] = await Promise.all([
        executeSparqlQuery(modelName, listQuery).catch(() => null),
        executeSparqlQuery(modelName, propQuery).catch(() => null),
      ]);

      const instanceIris: string[] = (listResult?.success && listResult?.bindings)
        ? listResult.bindings.map((r: any) => r.instance).filter(Boolean)
        : [];
      const propBindings: any[] = (propResult?.success && propResult?.bindings)
        ? propResult.bindings
        : [];

      if (instanceIris.length === 0) {
        if (listResult?.success) {
          setInstanceColumns([]);
          setInstanceData([]);
        } else {
          message.error(`查询失败: ${listResult?.error || listResult?.message || '未知错误'}`);
          setInstanceColumns([]);
          setInstanceData([]);
        }
        return;
      }

      // 实例清单触顶（LIMIT 10000）时提示截断，避免用户误以为该类只有这么多实例
      if (instanceIris.length >= 10000) {
        message.info('该类实例超过 10000 条，详情表仅显示前 10000 条（侧栏统计为精确总数）');
      }

      // 将属性三元组转换为表格形式：行=实例，列=属性。
      // 以完整 IRI 为键（避免同名短名合并丢实例），_instance 保留完整 IRI 供溯源匹配。
      const instanceMap = new Map<string, Record<string, string>>();
      const allProps = new Set<string>();
      const propIriMap = new Map<string, string>(); // shortName → full IRI
      for (const iri of instanceIris) {
        instanceMap.set(iri, { '_instance': iri });
      }
      for (const row of propBindings) {
        if (!row.instance || !instanceMap.has(row.instance)) continue;
        if (row.property && row.value != null) {
          const propShort = shortenUri(row.property) || row.property;
          const propIri = row.property; // full IRI for provenance matching
          propIriMap.set(propShort, propIri);
          const value = isIriValue(row.value) ? shortenUri(row.value) : row.value;
          allProps.add(propShort);
          const existing = instanceMap.get(row.instance)![propShort];
          instanceMap.get(row.instance)![propShort] = existing ? existing + ', ' + value : value;
        }
      }
      const propsArr = Array.from(allProps).filter(p => p);
      const dataRows: Array<Record<string, string>> = Array.from(instanceMap.values()).map((props) => ({
        key: props._instance,
        _instance: props._instance,
        ...props,
      }));

      setInstanceColumns([
        { title: '实例', dataIndex: '_instance', key: '_instance', ellipsis: true, width: 200,
          render: (v: string) => <Tooltip title={v}><Text copyable style={{ fontSize: 12 }}>{shortenUri(v)}</Text></Tooltip> },
        ...propsArr.map(p => ({
          title: p, dataIndex: p, key: p, ellipsis: true, width: 160,
          render: (v: string) => v != null ? <Tooltip title={v}><Text style={{ fontSize: 12 }}>{v}</Text></Tooltip> : <Text type="secondary">-</Text>,
        })),
        { title: 'SWRL来源', key: '_prov', width: 150, ellipsis: true,
          render: (_: any, row: any) => (
            row._prov ? <Tooltip title={row._prov}><Tag color="purple" style={{ fontSize: 11 }}>{row._prov}</Tag></Tooltip>
            : <Text type="secondary" style={{ fontSize: 11 }}>-</Text>
          )},
      ]);
      setInstanceData(dataRows);

      // 批量溯源：异步加载每个属性值的规则来源
      (async () => {
        const graphUri = getProvGraphUri();
        if (!graphUri) return;
        const batchTriples: Array<{ subject: string; predicate: string; object: string }> = [];
        for (const row of dataRows) {
          const inst = row._instance;
          for (const propKey of propsArr) {
            const val = row[propKey];
            if (val != null && val !== '-') {
              const fullPred = propIriMap.get(propKey) || propKey; // use full IRI for matching
              batchTriples.push({ subject: inst, predicate: fullPred, object: String(val) });
            }
          }
        }
        if (batchTriples.length === 0) return;
        // Cap to prevent OOM on large datasets
        const capped = batchTriples.slice(0, 1000);
        try {
          const provResp = await batchTrace(graphUri, capped);
          const trace = provResp?.trace || {};
          // Build per-row provenance summary
          const updated = dataRows.map(row => {
            const inst = row._instance;
            const rules = new Set<string>();
            for (const propKey of propsArr) {
              const val = row[propKey];
              if (val != null && val !== '-') {
                const fullPred = propIriMap.get(propKey) || propKey;
                const key = inst + '|' + fullPred + '|' + String(val);
                const rs = trace[key];
                if (rs && rs.length > 0) rs.forEach((r: string) => rules.add(ruleNameMap[r] || r));
              }
            }
            return { ...row, _prov: rules.size > 0 ? Array.from(rules).join(', ') : '' };
          });
          setInstanceData(updated);
        } catch { /* provenance load failed, show data without prov column */ }
      })();
    } catch (err) {
      message.error('加载实例数据失败');
      console.error(err);
      setInstanceColumns([]);
      setInstanceData([]);
    } finally {
      setInstanceLoading(false);
    }
  };

  // SPARQL 查询
  const runSparql = async () => {
    if (!selectedOntologyId || !sparqlQuery.trim()) return;
    setSparqlLoading(true);
    setSparqlResult(null);
    try {
      const modelName = getJenaModelName();
      const result = await executeSparqlQuery(modelName, sparqlQuery);
      setSparqlResult(result);
      if (result?.update && result?.success) {
        message.success(result.message || 'SPARQL 更新执行成功');
      }
    } catch (err: any) {
      setSparqlResult({ error: true, message: err.message });
    } finally {
      setSparqlLoading(false);
    }
  };

  const handleRunSparql = async () => {
    if (!selectedOntologyId || !sparqlQuery.trim()) return;
    // 更新语句会真实改写命名图且不可撤销：DELETE/CLEAR/DROP 类先二次确认
    const { isDestructive } = classifySparql(sparqlQuery);
    if (isDestructive) {
      Modal.confirm({
        title: '确认执行删除/修改语句？',
        content: '这是 SPARQL 更新语句，会直接改写当前命名图中已存在的数据，且执行后无法撤销。',
        okText: '执行',
        okButtonProps: { danger: true },
        cancelText: '取消',
        onOk: runSparql,
      });
      return;
    }
    await runSparql();
  };

  // 图渲染：Schema 浏览 Tab 激活、图形可视化子 Tab 激活且有类数据时渲染；
  // 延迟到 DOM 布局完成后执行，避免 Tab 首次激活时容器尺寸尚未就绪导致图形空白。
  useEffect(() => {
    if (activeMainTab !== 'schema' || viewMode !== 'graph' || schemaClasses.length === 0) return;
    const timer = setTimeout(() => renderSchemaGraph(), 0);
    return () => {
      clearTimeout(timer);
      safeDestroyNetwork(graphRef);
    };
  }, [activeMainTab, viewMode, schemaClasses, schemaProperties, showClassDataProps]);

  // 右侧详情面板展开/收起会改变图容器宽度；vis-network 只监听 window resize，
  // 这里在选中项或全屏状态变化后手动同步画布尺寸，面板刚展开/收起时重新适配视图。
  useEffect(() => {
    if (activeMainTab !== 'schema' || viewMode !== 'graph') return;
    const panelOpen = !!(selectedSchemaClass || selectedSchemaDataProp);
    const panelChanged = schemaPanelOpenRef.current !== panelOpen;
    schemaPanelOpenRef.current = panelOpen;
    const timer = setTimeout(() => {
      const network = graphRef.current;
      if (!network) return;
      try {
        network.setSize('100%', '100%');
        if (panelChanged) {
          network.fit({ animation: { duration: 300, easingFunction: 'easeInOutQuad' } });
        } else {
          network.redraw();
        }
      } catch { /* ignore */ }
    }, 60);
    return () => clearTimeout(timer);
  }, [activeMainTab, viewMode, selectedSchemaClass, selectedSchemaDataProp]);

  // 全屏切换同样会改变容器高度，切换后重新同步尺寸并适配视图
  useEffect(() => {
    if (activeMainTab !== 'schema' || viewMode !== 'graph') return;
    const timer = setTimeout(() => {
      const network = graphRef.current;
      if (!network) return;
      try {
        network.setSize('100%', '100%');
        network.fit({ animation: { duration: 300, easingFunction: 'easeInOutQuad' } });
      } catch { /* ignore */ }
    }, 60);
    return () => clearTimeout(timer);
  }, [isSchemaFullscreen]);

  /**
   * Schema 图分层布局：父类/定义域在左，子类/值域在右，从左到右逐层展开。
   * 同层节点纵向对齐并整体居中，再用重心法多轮排序减少连线交叉，
   * 避免力导向布局散乱排布、上下位置对不齐。
   */
  const computeSchemaLayout = (
    items: Array<{ id: string; label: string }>,
    edges: Array<{ from: string; to: string; isInherit?: boolean }>,
    spacing?: { gapX?: number; gapY?: number },
  ): Map<string, { x: number; y: number }> => {
    const ids = items.map((it) => it.id);
    const idSet = new Set(ids);
    const labelOf = new Map(items.map((it) => [it.id, it.label] as [string, string]));

    // 所有约束统一成 u -> v（要求 level[v] >= level[u] + 1）：
    // 继承边存储方向为 子类 -> 父类，这里反转为 父类 -> 子类；对象属性本就是从定义域到值域。
    // 对象属性也参与分层，保证所有连线整体从左往右流动，而不是在继承层内竖直穿行。
    const constraints = edges
      .filter((e) => idSet.has(e.from) && idSet.has(e.to) && e.from !== e.to)
      .map((e) => (e.isInherit ? { from: e.to, to: e.from } : { from: e.from, to: e.to }));
    const outgoing = new Map<string, string[]>();
    ids.forEach((id) => outgoing.set(id, []));
    constraints.forEach(({ from, to }) => outgoing.get(from)!.push(to));

    // Tarjan 强连通分量：环（互相引用的属性/循环继承）缩点后按 DAG 处理，避免分层死循环
    let visitIndex = 0;
    const stack: string[] = [];
    const onStack = new Set<string>();
    const indexOf = new Map<string, number>();
    const lowOf = new Map<string, number>();
    const compOf = new Map<string, number>();
    const components: string[][] = [];
    const strongConnect = (v: string) => {
      indexOf.set(v, visitIndex);
      lowOf.set(v, visitIndex);
      visitIndex++;
      stack.push(v);
      onStack.add(v);
      outgoing.get(v)!.forEach((w) => {
        if (!indexOf.has(w)) {
          strongConnect(w);
          lowOf.set(v, Math.min(lowOf.get(v)!, lowOf.get(w)!));
        } else if (onStack.has(w)) {
          lowOf.set(v, Math.min(lowOf.get(v)!, indexOf.get(w)!));
        }
      });
      if (lowOf.get(v) === indexOf.get(v)) {
        const comp: string[] = [];
        let w: string;
        do {
          w = stack.pop() as string;
          onStack.delete(w);
          compOf.set(w, components.length);
          comp.push(w);
        } while (w !== v);
        components.push(comp);
      }
    };
    ids.forEach((id) => { if (!indexOf.has(id)) strongConnect(id); });

    // 缩点 DAG：拓扑排序 + 最长路径分层
    const compOut = new Map<number, Set<number>>();
    const indegree = new Map<number, number>();
    components.forEach((_, i) => { compOut.set(i, new Set()); indegree.set(i, 0); });
    constraints.forEach(({ from, to }) => {
      const a = compOf.get(from) as number;
      const b = compOf.get(to) as number;
      if (a === b || compOut.get(a)!.has(b)) return;
      compOut.get(a)!.add(b);
      indegree.set(b, (indegree.get(b) || 0) + 1);
    });
    const compLevel = new Map<number, number>();
    components.forEach((_, i) => compLevel.set(i, 0));
    const queue = components.map((_, i) => i).filter((i) => (indegree.get(i) || 0) === 0);
    while (queue.length > 0) {
      const c = queue.shift() as number;
      compOut.get(c)!.forEach((next) => {
        compLevel.set(next, Math.max(compLevel.get(next) || 0, (compLevel.get(c) || 0) + 1));
        indegree.set(next, (indegree.get(next) || 0) - 1);
        if (indegree.get(next) === 0) queue.push(next);
      });
    }
    const levels = new Map<string, number>();
    ids.forEach((id) => levels.set(id, compLevel.get(compOf.get(id) as number) || 0));

    // 按层分组，层内先按标签排序（保证每次渲染顺序稳定）
    const byLevel = new Map<number, string[]>();
    ids.forEach((id) => {
      const level = levels.get(id) || 0;
      if (!byLevel.has(level)) byLevel.set(level, []);
      byLevel.get(level)!.push(id);
    });
    byLevel.forEach((arr) => arr.sort((a, b) => (labelOf.get(a) || a).localeCompare(labelOf.get(b) || b)));
    const levelOrder = Array.from(byLevel.keys()).sort((a, b) => a - b);

    const neighbors = new Map<string, string[]>();
    ids.forEach((id) => neighbors.set(id, []));
    edges.forEach((e) => {
      if (!idSet.has(e.from) || !idSet.has(e.to) || e.from === e.to) return;
      neighbors.get(e.from)!.push(e.to);
      neighbors.get(e.to)!.push(e.from);
    });

    // 重心法排序：交替自上而下、自下而上扫描，用相邻层邻居的平均位置重排当前层，减少交叉
    const positionOf = new Map<string, number>();
    byLevel.forEach((arr) => arr.forEach((id, idx) => positionOf.set(id, idx)));
    for (let sweep = 0; sweep < 4; sweep++) {
      const downward = sweep % 2 === 0;
      const visitLevels = downward ? levelOrder : levelOrder.slice().reverse();
      visitLevels.forEach((level) => {
        const adjacent = byLevel.get(downward ? level - 1 : level + 1);
        if (!adjacent || adjacent.length === 0) return;
        const arr = byLevel.get(level)!;
        const barycenter = new Map<string, number>();
        const adjacentSet = new Set(adjacent);
        arr.forEach((id) => {
          const refs = neighbors.get(id)!.filter((n) => adjacentSet.has(n));
          barycenter.set(
            id,
            refs.length > 0
              ? refs.reduce((sum, n) => sum + (positionOf.get(n) ?? 0), 0) / refs.length
              : positionOf.get(id) ?? 0,
          );
        });
        arr.sort((a, b) =>
          ((barycenter.get(a) as number) - (barycenter.get(b) as number))
          || (labelOf.get(a) || a).localeCompare(labelOf.get(b) || b));
        arr.forEach((id, idx) => positionOf.set(id, idx));
      });
    }

    // 层级映射到 x 轴（从左到右），同层节点沿 y 轴居中排布，保证上下对齐
    const LEVEL_GAP_X = spacing?.gapX ?? 260;
    const NODE_GAP_Y = spacing?.gapY ?? 84;
    const levelRank = new Map<number, number>();
    levelOrder.forEach((level, idx) => levelRank.set(level, idx));
    const positions = new Map<string, { x: number; y: number }>();
    levelOrder.forEach((level) => {
      const arr = byLevel.get(level)!;
      arr.forEach((id, idx) => {
        positions.set(id, {
          x: (levelRank.get(level) || 0) * LEVEL_GAP_X,
          y: (idx - (arr.length - 1) / 2) * NODE_GAP_Y,
        });
      });
    });
    return positions;
  };

  const renderSchemaGraph = (retry: number = 0) => {
    const container = graphContainerRef.current;
    if (!container || schemaClasses.length === 0) return;

    // 容器尚未完成布局（尺寸为 0）时延迟重试，避免渲染出空白图
    if ((container.offsetWidth === 0 || container.offsetHeight === 0) && retry < 10) {
      setTimeout(() => renderSchemaGraph(retry + 1), 100);
      return;
    }

    try {
      safeDestroyNetwork(graphRef);

      const classColorMap: Record<string, string> = {};
      const nodeEntries = schemaClasses.map((cls: any, i: number) => ({
        cls,
        id: cls.iri || cls.id || `class-${i}`,
        color: NODE_COLORS[i % NODE_COLORS.length],
      }));
      nodeEntries.forEach(({ id, color }) => { classColorMap[id] = color; });

      const edges: any[] = [];

      // 对象属性边（定义域 -> 值域）
      schemaProperties.forEach((prop: any, i: number) => {
        const sourceRef = prop.sourceType || prop.domain;
        const targetRef = prop.targetType || prop.range;
        if (!sourceRef || !targetRef) return;
        const source = nodeEntries.find(({ cls }) => cls.iri === sourceRef || cls.label === sourceRef);
        const target = nodeEntries.find(({ cls }) => cls.iri === targetRef || cls.label === targetRef);
        if (!source || !target || source.id === target.id) return;
        const edgeColor = classColorMap[source.id] || '#666';
        edges.push({
          id: `edge-${i}`,
          from: source.id,
          to: target.id,
          label: prop.label || prop.iri?.split('/').pop() || '',
          data: prop,
          color: { color: edgeColor, opacity: 0.7 },
          arrows: { to: { enabled: true } },
          // 关闭 vis-network 的 dynamic 平滑：该类边会在创建时缓存一个不可见的贝塞尔控制点，
          // 节点被拖动后控制点不会跟随，连线会甩出一直不消失的弧线（拖尾）。
          smooth: { enabled: false },
          font: { color: '#555', size: 10, background: '#fff', strokeWidth: 0, align: 'middle' },
        });
      });

      // 继承边（子类 -> 父类；布局上父类在左、子类在右）
      nodeEntries.forEach(({ cls, id }, i) => {
        if (!cls.parentIri) return;
        const parent = nodeEntries.find(({ cls: c }) => c.iri === cls.parentIri || c.label === cls.parentIri);
        if (!parent || parent.id === id) return;
        edges.push({
          id: `inherit-${i}`,
          from: id,
          to: parent.id,
          data: { isInherit: true },
          color: { color: '#888', opacity: 0.6 },
          arrows: { to: { enabled: true } },
          dashes: true,
          smooth: { enabled: false },
        });
      });

      // 数据属性开关：每个数据属性作为一个叶子节点，用虚线连到所属类（关闭时不生成）
      const dataPropEntries = showClassDataProps
        ? nodeEntries.flatMap(({ cls, id: classId }) =>
            parseClassDataProps(cls).map((p: any, i: number) => {
              const label = typeof p === 'string'
                ? p
                : (p?.label || (p?.iri ? shortenUri(p.iri) : '') || `属性${i + 1}`);
              return { id: `dp:${classId}:${i}`, classId, prop: p, label };
            }),
          )
        : [];
      dataPropEntries.forEach((entry, i) => {
        edges.push({
          id: `data-prop-${i}`,
          from: entry.classId,
          to: entry.id,
          data: { isDataProp: true },
          color: { color: '#8c8c8c', opacity: 0.55 },
          arrows: { to: { enabled: false } },
          dashes: [4, 3],
          smooth: { enabled: false },
        });
      });

      // 类节点仍按继承/对象属性分层；数据属性节点不参与分层，改为围绕所属类呈放射状排布
      const classEdges = edges.filter((e) => !e.data?.isDataProp);
      const displayLabelOf = (cls: any) => cls.label || shortenUri(cls.iri || '');
      const estimateClassHalfWidth = (cls: any) => {
        const label = displayLabelOf(cls);
        const fontSize = cls.parentIri ? 12 : 14;
        // 中文按字号宽度、ASCII 按 0.6 倍估算，与节点截断后的实际宽度接近
        let textWidth = 0;
        for (const ch of label) textWidth += ch.charCodeAt(0) > 255 ? fontSize : fontSize * 0.6;
        return Math.min(110, (textWidth + 28) / 2);
      };
      // 数据属性气泡尺寸估算：与节点标签截断口径一致（超过 10 字符截为 9 字符 + 省略号）。
      // vis-network 椭圆节点宽度≈文字宽度（实测 "属性名称1" 约 50px、高 18px），只需留少量余量，
      // 估得过宽会让环绕半径和圈间距虚增，排列显得松散。
      const displayPropLabel = (label: string) => (label.length > 10 ? `${label.slice(0, 9)}…` : label);
      const estimatePropWidth = (label: string) => {
        let textWidth = 0;
        for (const ch of displayPropLabel(label)) textWidth += ch.charCodeAt(0) > 255 ? 9 : 5.4;
        return Math.min(120, Math.max(40, textWidth + 6));
      };
      const PROP_BUBBLE_HEIGHT = 20;

      // 每个类的数据属性环绕布局：一圈放不下时自动扩成两圈/三圈，气泡平铺避免重叠压字
      const propLayoutByClass = new Map<string, { offsets: EllipseRingOffset[]; maxDx: number; maxDy: number }>();
      if (showClassDataProps) {
        nodeEntries.forEach(({ cls, id: classId }) => {
          const props = dataPropEntries.filter((dp) => dp.classId === classId);
          if (props.length === 0) return;
          // 内圈横向让气泡落在类方框外侧；各圈保持 3:5 纵横比，
          // 在射线角度均匀与纵向紧凑之间取折中
          const baseRx = Math.max(70, estimateClassHalfWidth(cls) + 52);
          const offsets = ellipseMultiRingOffsets(
            props.map((dp) => ({ width: estimatePropWidth(dp.label), height: PROP_BUBBLE_HEIGHT })),
            { rx: baseRx, ry: baseRx * 0.6, gap: 6 },
          );
          const maxDx = offsets.reduce((max, o) => Math.max(max, Math.abs(o.dx)), 0);
          const maxDy = offsets.reduce((max, o) => Math.max(max, Math.abs(o.dy)), 0);
          propLayoutByClass.set(classId, { offsets, maxDx, maxDy });
        });
      }
      const maxPropRadius = Array.from(propLayoutByClass.values())
        .reduce((max, layout) => Math.max(max, layout.maxDx), 0);
      const maxPropRadiusY = Array.from(propLayoutByClass.values())
        .reduce((max, layout) => Math.max(max, layout.maxDy), 0);

      const positions = computeSchemaLayout(
        nodeEntries.map(({ cls, id }) => ({
          id,
          label: displayLabelOf(cls) || id,
        })),
        classEdges.map((e) => ({ from: e.from, to: e.to, isInherit: !!e.data?.isInherit })),
        showClassDataProps
          ? {
            // 同列行距至少容纳上下两个完整射线环，避免相邻类的属性圆圈重叠
            gapX: Math.max(320, maxPropRadius + 190),
            gapY: Math.max(84, 2 * maxPropRadiusY + 40),
          }
          : undefined,
      );

      // 数据属性节点位置：以类节点为圆心均匀分布（单属性放在正右方），形成射线状
      const propPositions = new Map<string, { x: number; y: number }>();
      // 类节点 id -> 属性圆圈相对类中心的偏移；拖动类时据此联动属性圆圈
      const dpChildrenByClass = new Map<string, Array<{ id: string; dx: number; dy: number }>>();
      if (showClassDataProps) {
        nodeEntries.forEach(({ id: classId }) => {
          const props = dataPropEntries.filter((dp) => dp.classId === classId);
          const center = positions.get(classId);
          const layout = propLayoutByClass.get(classId);
          if (!center || !layout || props.length === 0) return;
          const ring = layout.offsets;
          props.forEach((dp, i) => {
            const offset = ring[i] || { dx: 0, dy: 0 };
            propPositions.set(dp.id, { x: center.x + offset.dx, y: center.y + offset.dy });
            const offsets = dpChildrenByClass.get(classId) || [];
            offsets.push({ id: dp.id, dx: offset.dx, dy: offset.dy });
            dpChildrenByClass.set(classId, offsets);
          });
        });
      }

      // 仍落在同一列的边（如 SCC 内的互相引用/循环继承）：改成向侧面弯的曲线，避免竖直穿过整列节点
      edges.forEach((edge) => {
        const fromPos = positions.get(edge.from);
        const toPos = positions.get(edge.to);
        if (fromPos && toPos && fromPos.x === toPos.x) {
          edge.smooth = { enabled: true, type: 'curvedCW', roundness: 0.5 };
        }
      });

      const nodes = [
        ...nodeEntries.map(({ cls, id, color }, i) => {
          const fullLabel = cls.label || shortenUri(cls.iri || '') || `Class${i}`;
          // 方框节点宽度有限，超长类名截断，完整名称悬停查看
          const shortLabel = fullLabel.length > 16 ? `${fullLabel.slice(0, 15)}…` : fullLabel;
          const isRoot = !cls.parentIri;
          const pos = positions.get(id);
          return {
            id,
            label: shortLabel,
            title: fullLabel,
            data: { ...cls, color },
            color: {
              // 白底描边方框 + 圆角，替代原椭圆/圆圈样式
              background: '#ffffff',
              border: color,
              hover: { background: '#f5faff', border: color },
              highlight: { background: '#e6f4ff', border: color },
            },
            borderWidth: isRoot ? 2 : 1.5,
            shape: 'box',
            shapeProperties: { borderRadius: 12 },
            margin: { top: 8, bottom: 8, left: 14, right: 14 },
            widthConstraint: { minimum: 88, maximum: 220 },
            font: {
              color: '#1a1a1a',
              size: isRoot ? 14 : 12,
              face: '"PingFang SC", "Microsoft YaHei", system-ui, -apple-system, "Segoe UI", sans-serif',
            },
            x: pos?.x ?? 0,
            y: pos?.y ?? 0,
          };
        }),
        // 数据属性节点：围绕类节点呈圆形/椭圆气泡，浅绿底 + 绿色描边
        ...dataPropEntries.map(({ id, label, classId }) => {
          const pos = propPositions.get(id);
          const shortLabel = label.length > 10 ? `${label.slice(0, 9)}…` : label;
          const owner = nodeEntries.find(({ id: cid }) => cid === classId)?.cls;
          return {
            id,
            label: shortLabel,
            title: `${label}\n所属类：${owner?.label || classId}`,
            data: { isDataProp: true, classId },
            color: {
              background: '#f6ffed',
              border: '#52c41a',
              hover: { background: '#ebfbdd', border: '#52c41a' },
              highlight: { background: '#d9f7be', border: '#52c41a' },
            },
            borderWidth: 1,
            shape: 'ellipse',
            font: {
              color: '#389e0d',
              size: 9,
              face: '"PingFang SC", "Microsoft YaHei", system-ui, -apple-system, "Segoe UI", sans-serif',
            },
            x: pos?.x ?? 0,
            y: pos?.y ?? 0,
          };
        }),
      ];

      if (container) container.style.visibility = 'hidden';

      const network = new Network(container, { nodes, edges }, {
        // 节点坐标由分层布局给定，关闭初始布局与物理引擎，保证渲染稳定、不漂移不散乱
        layout: { improvedLayout: false, randomSeed: 1 },
        physics: false,
        interaction: { dragNodes: true, dragView: true, zoomView: true, hover: true, tooltipDelay: 200 },
      });

      if (container) container.style.visibility = 'visible';
      try { network.fit({ animation: { duration: 400, easingFunction: 'easeInOutQuad' } }); } catch { /* ignore */ }

      network.on('zoom', () => { setSchemaGraphZoom(network.getScale()); });
      // 拖动类节点时，数据属性圆圈跟随类移动（保持射线状相对位置）。
      // 直接改节点坐标而不逐个子节点调用 moveNode：vis-network 的 moveNode 会为每个节点
      // 单独排一次重绘（setTimeout），属性多时拖动明显卡顿；拖动本身触发的重绘即可覆盖新坐标。
      const setNodePosition = (nodeId: string, x: number, y: number) => {
        const node = (network as any).body?.nodes?.[nodeId];
        if (node) {
          node.x = x;
          node.y = y;
        } else {
          network.moveNode(nodeId, x, y);
        }
      };
      // 拖动事件回调发生在类节点应用位移之前，直接读 getPositions 会永远慢一帧；
      // 改用鼠标指针在画布坐标下的增量，与类节点本次位移完全一致，属性圆圈不会滞后拖尾。
      let lastDragPointer: { x: number; y: number } | null = null;
      network.on('dragStart', () => { lastDragPointer = null; });
      network.on('dragging', (params: any) => {
        const draggedIds: string[] = params.nodes || [];
        const pointer = params.pointer?.canvas;
        if (!pointer || draggedIds.length === 0 || dpChildrenByClass.size === 0) return;
        if (!lastDragPointer) {
          lastDragPointer = { x: pointer.x, y: pointer.y };
          return;
        }
        const dx = pointer.x - lastDragPointer.x;
        const dy = pointer.y - lastDragPointer.y;
        lastDragPointer = { x: pointer.x, y: pointer.y };
        if (!dx && !dy) return;
        // 多选拖动时属性圆圈自身也可能被选中（会被 vis-network 一并移动），避免重复位移
        const draggedSet = new Set(draggedIds);
        draggedIds.forEach((id) => {
          const children = dpChildrenByClass.get(id);
          if (!children) return;
          const movable = children.filter((c) => !draggedSet.has(c.id));
          if (movable.length === 0) return;
          const childPositions = network.getPositions(movable.map((c) => c.id));
          movable.forEach((child) => {
            const pos = childPositions[child.id];
            if (pos) setNodePosition(child.id, pos.x + dx, pos.y + dy);
          });
        });
      });
      // 松手后按类节点最终位置对齐一次，消除浮点误差累积
      network.on('dragEnd', (params: any) => {
        lastDragPointer = null;
        const draggedIds: string[] = params.nodes || [];
        if (draggedIds.length === 0 || dpChildrenByClass.size === 0) return;
        const currentPositions = network.getPositions(draggedIds);
        const draggedSet = new Set(draggedIds);
        draggedIds.forEach((id) => {
          const children = dpChildrenByClass.get(id);
          const pos = currentPositions[id];
          if (!children || !pos) return;
          children.forEach((child) => {
            if (draggedSet.has(child.id)) return;
            setNodePosition(child.id, pos.x + child.dx, pos.y + child.dy);
          });
        });
      });
      // 点击类节点 → 右侧类详情；点击数据属性叶节点 → 右侧属性详情；点击空白处取消选择
      network.on('click', (params: any) => {
        if (params.nodes && params.nodes.length > 0) {
          const nodeId = params.nodes[0];
          const dataProp = dataPropEntries.find(({ id }) => id === nodeId);
          if (dataProp) {
            const ownerCls = nodeEntries.find(({ id }) => id === dataProp.classId)?.cls || null;
            setSelectedSchemaDataProp({ prop: dataProp.prop, ownerCls, label: dataProp.label });
            setSelectedSchemaClass(null);
            setSelectedClass('');
            setInstanceData([]);
            setInstanceColumns([]);
            return;
          }
          const cls = nodeEntries.find(({ id }) => id === nodeId)?.cls;
          if (cls) {
            setSelectedSchemaDataProp(null);
            setSelectedSchemaClass(cls);
            handleClassClick(cls);
          }
        } else {
          setSelectedSchemaClass(null);
          setSelectedSchemaDataProp(null);
          setSelectedClass('');
          setInstanceData([]);
          setInstanceColumns([]);
        }
      });
      graphRef.current = network;
    } catch (e) {
      console.error('Schema 图渲染失败:', e);
    }
  };

  // 根据类/属性过滤个体关系数据（搜索模式下使用搜索结果）
  // 注意：独立节点（_standalone）不受类/属性过滤影响，始终保留
  const filteredRelations = useMemo(() => {
    const base = graphIsSearchMode ? graphSearchRelations : graphRelations;
    let filtered = base;
    if (graphClassFilter.length > 0) {
      filtered = filtered.filter((r: any) =>
        r._standalone || graphClassFilter.includes(r.subjectClass) || graphClassFilter.includes(r.objectClass)
      );
    }
    if (graphPropFilter.length > 0) {
      filtered = filtered.filter((r: any) => r._standalone || graphPropFilter.includes(r.predicate));
    }
    return filtered;
  }, [graphRelations, graphSearchRelations, graphIsSearchMode, graphClassFilter, graphPropFilter]);

  // 从 graphRelations 提取唯一的类和属性用于过滤选项
  const availableClasses = useMemo(() => {
    const source = graphIsSearchMode ? graphSearchRelations : graphRelations;
    const classSet = new Map<string, { iri: string; count: number }>();
    source.forEach((r: any) => {
      if (r.subjectClass) {
        const existing = classSet.get(r.subjectClass);
        if (existing) existing.count++; else classSet.set(r.subjectClass, { iri: r.subjectClass, count: 1 });
      }
      if (r.objectClass) {
        const existing = classSet.get(r.objectClass);
        if (existing) existing.count++; else classSet.set(r.objectClass, { iri: r.objectClass, count: 1 });
      }
    });
    return Array.from(classSet.values()).sort((a, b) => b.count - a.count);
  }, [graphRelations, graphSearchRelations, graphIsSearchMode]);

  const availableProperties = useMemo(() => {
    const source = graphIsSearchMode ? graphSearchRelations : graphRelations;
    const propMap = new Map<string, { iri: string; count: number }>();
    source.forEach((r: any) => {
      if (r.predicate) {
        const existing = propMap.get(r.predicate);
        if (existing) existing.count++; else propMap.set(r.predicate, { iri: r.predicate, count: 1 });
      }
    });
    return Array.from(propMap.values()).sort((a, b) => b.count - a.count);
  }, [graphRelations, graphSearchRelations, graphIsSearchMode]);

  const nodeMapSize = (relations: any[]): number => {
    const nodes = new Set<string>();
    relations.forEach((r: any) => {
      if (r.subject) nodes.add(r.subject);
      if (r.object) nodes.add(r.object);
    });
    return nodes.size;
  };

  // 渲染个体关系图
  const renderIndividualGraph = async (epoch: number, retry: number = 0) => {
    const container = individualGraphContainerRef.current;
    console.log('[个体关系图] renderIndividualGraph 开始 epoch:', epoch, 'retry:', retry, 'container:', !!container, 'filteredRelations:', filteredRelations.length, 'container size:', container?.offsetWidth, 'x', container?.offsetHeight);
    if (!container || filteredRelations.length === 0) return;

    // 容器尚未完成布局（尺寸为 0）时延迟重试，避免渲染出空白图（对齐 Schema 图的重试策略）
    if (container.offsetWidth === 0 || container.offsetHeight === 0) {
      if (retry < 10) {
        console.log('[个体关系图] 容器尺寸为 0，延迟重试', retry + 1);
        setTimeout(() => renderIndividualGraph(epoch, retry + 1), 100);
        return;
      }
      console.log('[个体关系图] 容器尺寸仍为 0，重试 10 次后放弃渲染');
      return;
    }

    try {
      if (individualGraphRenderEpoch.current !== epoch) { console.log('[个体关系图] epoch 过期(导入后)'); return; }

      // 清理旧图
      safeDestroyNetwork(individualGraphRef);

      // 边去重：同一 (subject, predicate, object) 只保留一条
      const edgeKeySet = new Set<string>();
      const uniqueRelations: any[] = [];
      filteredRelations.forEach((row: any) => {
        const key = `${row.subject}|${row.predicate}|${row.object}`;
        if (!edgeKeySet.has(key)) {
          edgeKeySet.add(key);
          uniqueRelations.push(row);
        }
      });
      console.log('[个体关系图] 去重前:', filteredRelations.length, '去重后:', uniqueRelations.length);

      // 分离真实边和独立节点（_standalone 行的个体没有关联边）
      const standaloneIds = new Set<string>();
      const realRelations: any[] = [];
      uniqueRelations.forEach((row: any) => {
        if (row._standalone) {
          standaloneIds.add(row.subject);
        } else {
          realRelations.push(row);
        }
      });

      // 构建节点映射并计算节点的度
      const nodeMap = new Map<string, { iri: string; classIri: string; label: string; color: string; degree: number }>();
      const classSet = new Set<string>();
      const nodeDegree = new Map<string, number>();
      const nodeBestClass = new Map<string, string>();

      realRelations.forEach((row: any) => {
        if (row.subjectClass) classSet.add(row.subjectClass);
        if (row.objectClass) classSet.add(row.objectClass);
        nodeDegree.set(row.subject, (nodeDegree.get(row.subject) || 0) + 1);
        nodeDegree.set(row.object, (nodeDegree.get(row.object) || 0) + 1);
        if (row.subjectClass && !row.subjectClass.includes('NamedIndividual')) {
          if (!nodeBestClass.has(row.subject)) nodeBestClass.set(row.subject, row.subjectClass);
        } else if (row.subjectClass && !nodeBestClass.has(row.subject)) {
          nodeBestClass.set(row.subject, row.subjectClass);
        }
        if (row.objectClass && !row.objectClass.includes('NamedIndividual')) {
          if (!nodeBestClass.has(row.object)) nodeBestClass.set(row.object, row.objectClass);
        } else if (row.objectClass && !nodeBestClass.has(row.object)) {
          nodeBestClass.set(row.object, row.objectClass);
        }
      });

      const classList = Array.from(classSet);
      const classColorMap: Record<string, string> = {};
      classList.forEach((cls, i) => {
        classColorMap[cls] = NODE_COLORS[i % NODE_COLORS.length];
      });

      realRelations.forEach((row: any) => {
        if (row.subject && !nodeMap.has(row.subject)) {
          const cls = nodeBestClass.get(row.subject) || row.subjectClass || '';
          nodeMap.set(row.subject, {
            iri: row.subject,
            classIri: cls,
            label: truncateLabel(shortenUri(row.subject)),
            color: classColorMap[cls] || '#1677ff',
            degree: nodeDegree.get(row.subject) || 0,
          });
        }
        if (row.object && !nodeMap.has(row.object)) {
          const cls = nodeBestClass.get(row.object) || row.objectClass || '';
          nodeMap.set(row.object, {
            iri: row.object,
            classIri: cls,
            label: truncateLabel(shortenUri(row.object)),
            color: classColorMap[cls] || '#1677ff',
            degree: nodeDegree.get(row.object) || 0,
          });
        }
      });

      standaloneIds.forEach((iri) => {
        if (!nodeMap.has(iri)) {
          nodeMap.set(iri, {
            iri,
            classIri: '',
            label: truncateLabel(shortenUri(iri)),
            color: '#1677ff',
            degree: 0,
          });
        }
      });

      const totalNodes = nodeMap.size;
      const totalEdges = realRelations.length;

      let visibleNodeIds = new Set(Array.from(nodeMap.keys()));

      if (graphHideLeafNodes) {
        const nonLeafIds = new Set<string>();
        nodeMap.forEach((n, id) => {
          if (n.degree >= 2 || standaloneIds.has(id)) nonLeafIds.add(id);
        });
        if (nonLeafIds.size >= 2) {
          visibleNodeIds = nonLeafIds;
        }
      }

      const maxNodes = graphMaxNodes <= 0 ? Infinity : graphMaxNodes;
      if (visibleNodeIds.size > maxNodes) {
        const standaloneVisible = new Set<string>();
        const otherIds: string[] = [];
        visibleNodeIds.forEach((id) => {
          if (standaloneIds.has(id)) {
            standaloneVisible.add(id);
          } else {
            otherIds.push(id);
          }
        });
        const remaining = maxNodes - standaloneVisible.size;
        if (remaining > 0) {
          const sorted = otherIds.sort((a, b) => {
            return (nodeMap.get(b)?.degree || 0) - (nodeMap.get(a)?.degree || 0);
          });
          sorted.slice(0, remaining).forEach((id) => standaloneVisible.add(id));
        }
        visibleNodeIds = standaloneVisible;
      }

      const visibleEdges = realRelations
        .map((row: any, i: number) => ({ row, i }))
        .filter(({ row }) => visibleNodeIds.has(row.subject) && visibleNodeIds.has(row.object));

      const edges = visibleEdges.map(({ row, i }) => {
        const predLabel = shortenUri(row.predicate);
        return {
          id: `irel-${i}`,
          from: row.subject,
          to: row.object,
          label: predLabel,
          data: row,
          color: { color: '#91caff', opacity: 0.7 },
          arrows: { to: { enabled: true } },
          font: { color: '#555', size: 9, background: '#fff', strokeWidth: 0, align: 'middle' },
          width: 1.2,
        };
      });

      const isHighlightNode = (iri: string) => graphIsSearchMode && graphSearchHighlightNodes.has(iri);

      const isLargeGraph = visibleNodeIds.size > 200;
      const visibleNodeArr = Array.from(visibleNodeIds);
      const nodes = visibleNodeArr.map((id) => {
        const n = nodeMap.get(id)!;
        const highlighted = isHighlightNode(n.iri);
        return {
          id: n.iri,
          label: n.label,
          data: { ...n, highlighted },
          color: { background: highlighted ? '#fa8c16' : n.color, border: highlighted ? '#faad14' : n.color },
          borderWidth: highlighted ? 4 : 2,
          font: { color: '#fff', size: highlighted ? 12 : isLargeGraph ? 8 : 10, background: highlighted ? '#fa8c16' : n.color },
          shape: 'dot',
          size: highlighted ? 36 : isLargeGraph ? 22 : 28,
        };
      });

      const isDagre = graphLayoutType === 'dagre';

      // 等待浏览器完成布局，确保容器有正确尺寸
      await new Promise<void>(resolve => requestAnimationFrame(() => resolve()));
      if (individualGraphRenderEpoch.current !== epoch) { console.log('[个体关系图] epoch 过期(rAF后)'); return; }

      console.log('[个体关系图] after rAF container size:', container.offsetWidth, 'x', container.offsetHeight,
        'nodes:', nodes.length, 'edges:', edges.length);

      // 二次确认容器尺寸
      if (container.offsetWidth === 0 || container.offsetHeight === 0) {
        console.log('[个体关系图] rAF后容器尺寸为0，放弃渲染');
        return;
      }

      const network = new Network(container, { nodes, edges }, {
        layout: isDagre
          ? { hierarchical: { direction: 'UD', sortMethod: 'directed', nodeSpacing: 120, levelSeparation: 150 } }
          : undefined,
        physics: isDagre ? false : {
          solver: 'forceAtlas2Based',
          forceAtlas2Based: { gravitationalConstant: -40, centralGravity: 0.005, springLength: 150, springConstant: 0.04 },
          stabilization: { iterations: 100 },
        },
        interaction: { dragNodes: true, dragView: true, zoomView: true, hover: true },
      });

      network.on('click', (params: any) => {
        if (params.nodes.length > 0) {
          const nodeId = params.nodes[0];
          const n = nodeMap.get(nodeId as string);
          if (n?.iri) {
            loadIndividualDetail(n.iri);
          }
        }
      });

      network.on('zoom', () => { setIndividualGraphZoom(network.getScale()); });

      // 同 Schema 图：解除 dagre(hierarchical) 布局对节点 fixed.y 的锁定，恢复上下自由拖拽
      if (isDagre) {
        const body = (network as any).body;
        if (body?.nodes) {
          Object.values(body.nodes).forEach((node: any) => {
            if (node?.options?.fixed) {
              node.options.fixed.x = false;
              node.options.fixed.y = false;
            }
          });
        }
      }

      if (individualGraphRenderEpoch.current !== epoch) { console.log('[个体关系图] epoch 过期(render后)'); return; }
      console.log('[个体关系图] 渲染完成');
      try { network.fit({ animation: { duration: 400, easingFunction: 'easeInOutQuad' } }); } catch { /* ignore */ }
      individualGraphRef.current = network;

      // 非 dagre 分支用 forceAtlas2 力导向散开节点，稳定结束后同样关闭 physics 避免持续漂移/旋转
      if (!isDagre) {
        network.once('stabilizationIterationsDone', () => {
          try {
            network.setOptions({ physics: false });
            network.fit({ animation: { duration: 400, easingFunction: 'easeInOutQuad' } });
          } catch { /* ignore */ }
        });
      }

      setGraphRenderedStats({ nodes: visibleNodeIds.size, edges: visibleEdges.length, totalNodes, totalEdges });
      console.log('[个体关系图] 渲染完成, 节点:', visibleNodeIds.size, '边:', visibleEdges.length);
    } catch (e: any) {
      const errMsg = e?.message || e?.toString() || '未知错误';
      console.error('个体关系图渲染失败:', e);
      // 渲染失败时，从 filteredRelations 计算实际节点/边数并更新统计
      const nodeSet = new Set<string>();
      const edgeSet = new Set<string>();
      filteredRelations.forEach((r: any) => {
        if (r._standalone) { nodeSet.add(r.subject); return; }
        if (r.subject) nodeSet.add(r.subject);
        if (r.object) nodeSet.add(r.object);
        edgeSet.add(`${r.subject}|${r.predicate}|${r.object}`);
      });
      setGraphRenderedStats({ nodes: nodeSet.size, edges: edgeSet.size, totalNodes: nodeSet.size, totalEdges: edgeSet.size });
      // 如果是搜索模式且渲染失败，回退显示独立节点
      if (graphIsSearchMode) {
        const fallbackIris: string[] = Array.from(nodeSet);
        if (fallbackIris.length > 0) {
          setGraphSearchHighlightNodes(new Set(fallbackIris));
          setSearchStandaloneIndividuals(fallbackIris.slice(0, 50));
          message.warning(`图形渲染失败: ${errMsg}，已切换为独立节点展示`, 8);
        }
      }
    }
  };

  // 个体关系图渲染
  useEffect(() => {
    if (activeMainTab !== 'individual-graph') return;
    if (filteredRelations.length === 0) return;
    // 递增 epoch，使之前正在进行的异步渲染作废
    individualGraphRenderEpoch.current += 1;
    const currentEpoch = individualGraphRenderEpoch.current;
    const container = individualGraphContainerRef.current;
    console.log('[个体关系图 useEffect] 触发渲染, epoch:', currentEpoch, 'container:', !!container, 'filteredRelations:', filteredRelations.length, 'container size:', container?.offsetWidth, 'x', container?.offsetHeight);
    // 延迟到 DOM 布局完成后执行，避免 Tab 首次激活时容器尺寸尚未就绪导致图形空白（对齐 Schema 图）
    const timer = setTimeout(() => renderIndividualGraph(currentEpoch), 0);
    return () => {
      clearTimeout(timer);
      safeDestroyNetwork(individualGraphRef);
    };
  }, [filteredRelations, graphLayoutType, graphIsSearchMode, graphSearchHighlightNodes, graphMaxNodes, graphHideLeafNodes, graphRenderVersion, activeMainTab]);

  // 独立节点（HTML 可视化）的统计更新
  useEffect(() => {
    const count = searchStandaloneIndividuals.length;
    if (count > 0) {
      setGraphRenderedStats({ nodes: count, edges: 0, totalNodes: count, totalEdges: 0 });
    }
  }, [searchStandaloneIndividuals]);

  // 关系数据统计兜底：无论图渲染是否成功，filteredRelations 变化时同步更新 stats
  // 避免因容器尺寸为0、渲染失败等导致 stats 卡在 "0节点 0条边"
  useEffect(() => {
    if (filteredRelations.length === 0) return;
    const nodeSet = new Set<string>();
    const edgeSet = new Set<string>();
    filteredRelations.forEach((r: any) => {
      if (r._standalone) { nodeSet.add(r.subject); return; }
      if (r.subject) nodeSet.add(r.subject);
      if (r.object) nodeSet.add(r.object);
      edgeSet.add(`${r.subject}|${r.predicate}|${r.object}`);
    });
    setGraphRenderedStats({ nodes: nodeSet.size, edges: edgeSet.size, totalNodes: nodeSet.size, totalEdges: edgeSet.size });
  }, [filteredRelations]);

  const shortenUri = (uri: string): string => {
    if (!uri) return '';
    // 移除尖括号
    const clean = uri.replace(/^<|>$/g, '');
    // 解码 URL 编码字符（如 %E5%B9%BF → 广）
    let decoded = clean;
    try { decoded = decodeURIComponent(clean); } catch { /* 解码失败则使用原始值 */ }
    // 内部 skolem IRI（urn:ontomind:bnid:N 等）对用户不可读，统一显示为「内部节点」，防裸数字漏出
    if (decoded.startsWith('urn:ontomind:')) return '（内部节点）';
    const lastSlash = decoded.lastIndexOf('/');
    const lastHash = decoded.lastIndexOf('#');
    const idx = Math.max(lastSlash, lastHash);
    if (idx > 0 && idx < decoded.length - 1) {
      return decoded.substring(idx + 1);
    }
    // 处理前缀:本地名 形式（如 "prefix:LocalName" 或 ":LocalName"）
    const lastColon = decoded.lastIndexOf(':');
    if (lastColon >= 0 && lastColon < decoded.length - 1) {
      return decoded.substring(lastColon + 1);
    }
    return decoded;
  };

  // 截断过长标签，用于关系图节点显示
  const truncateLabel = (label: string, maxLen: number = 18): string => {
    if (!label || label.length <= maxLen) return label;
    return label.substring(0, maxLen) + '...';
  };

  // 从 DB 规则的 involvedClasses 推导涉及的类（classNames=短名, classIris=完整IRI）
  // SPARQL 的 rdf:rest*/rdf:first 在 TDB2 上既慢又串规则，已不再从 SPARQL 读取涉及类
  const extractInvolvedClasses = (involvedClasses: any, schemaClasses: any[]): { classNames: string[]; classIris: string[] } => {
    let classNames: string[] = [];
    let classIris: string[] = [];
    try {
      const parsed = typeof involvedClasses === 'string' ? JSON.parse(involvedClasses) : (Array.isArray(involvedClasses) ? involvedClasses : []);
      const classLabelMap: Record<string, string> = {};
      (schemaClasses || []).forEach((cls: any) => { if (cls.iri && cls.label) classLabelMap[cls.iri] = cls.label; });
      classNames = parsed.map((iri: string) => classLabelMap[iri] || shortenUri(iri));
      classIris = parsed;
    } catch { /* ignore parse error */ }
    return { classNames, classIris };
  };

  // 解析类的有效 IRI：优先使用 node.iri（如果是完整 HTTP URL），
  // 否则从 classStats（TDB2 统计结果）中通过多种策略匹配
  const resolveClassIri = (iri: string | undefined, label: string): string | null => {
    // iri 为空时仍尝试用 label 解析（部分类在 tm_object_type 中 iri 为空/短名，但 label 可匹配 TDB2）
    if (!iri && !label) return null;
    // 移除尖括号（部分数据源可能包裹 < >）
    const cleanIri = iri ? iri.replace(/^<|>$/g, '') : '';
    // 1. 如果清理后的 IRI 是完整的 HTTP(S) URL，直接使用
    if (cleanIri.startsWith('http://') || cleanIri.startsWith('https://')) {
      return cleanIri;
    }
    // 2. 在 classStats 中多策略匹配
    const shortIri = cleanIri ? shortenUri(cleanIri) : '';
    const matched = classStats.find((s: any) => {
      const statIri = s.type;
      const statShort = shortenUri(statIri);
      const statLabel = s.label;
      // 2a. 类标签匹配统计中的短名称或中文标签（rdfs:label）
      if (label) {
        if (statShort === label) return true;
        if (statLabel && statLabel === label) return true;
      }
      // 2b. 类IRI短名称匹配（如 ElectricCustomer === ElectricCustomer）
      if (shortIri) {
        if (statShort === shortIri) return true;
        if (statLabel && statLabel === shortIri) return true;
      }
      // 2c. 完整 IRI 直接相等
      if (cleanIri && statIri === cleanIri) return true;
      // 2d. 不区分大小写短名称匹配
      if (shortIri && statShort.toLowerCase() === shortIri.toLowerCase()) return true;
      return false;
    });
    if (matched?.type) return matched.type;
    // 3. 从 owl:Class 声明映射（含无实例的类）按短名或标签匹配
    if (shortIri && classIriMap.has(shortIri)) return classIriMap.get(shortIri)!;
    if (label && classIriMap.has(label)) return classIriMap.get(label)!;
    return null;
  };

  // 按 rdfs:label 异步解析类 IRI（兜底：同步解析失败且类有 label 时使用）
  const resolveClassIriByLabel = async (label: string): Promise<string | null> => {
    if (!selectedOntologyId || !label) return null;
    try {
      const modelName = getJenaModelName();
      const escaped = label.replace(/\\/g, '\\\\').replace(/"/g, '\\"');
      const query = `PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
SELECT DISTINCT ?class WHERE {
  ?class rdfs:label "${escaped}" .
  FILTER(isURI(?class))
  FILTER(!STRSTARTS(STR(?class), "http://www.w3.org/"))
}
LIMIT 5`;
      const result = await executeSparqlQuery(modelName, query);
      if (result?.success && result?.bindings?.length > 0) {
        return result.bindings[0].class || null;
      }
    } catch { /* 忽略查询失败 */ }
    return null;
  };

  // 统一的类点击处理：先同步解析 IRI，失败则按 label 异步兜底，再加载实例数据
  const handleClassClick = async (cls: any) => {
    const label = cls?.label || '';
    const actualIri = resolveClassIri(cls?.iri, label);
    if (actualIri) {
      loadInstancesForClass(actualIri);
      return;
    }
    if (label) {
      const resolved = await resolveClassIriByLabel(label);
      if (resolved) {
        loadInstancesForClass(resolved);
        return;
      }
    }
    message.warning(`类 "${label || shortenUri(cls?.iri || '')}" 缺少有效的 IRI，无法查询实例数据`);
  };

  // 构建类继承树
  const buildClassTree = (classes: any[]): any[] => {
    const map = new Map<string, any>();
    const roots: any[] = [];

    classes.forEach((cls: any, i: number) => {
      const key = cls.iri || cls.id || `class-${i}`;
      map.set(key, { ...cls, key, children: [] as any[] });
    });

    classes.forEach((cls: any, i: number) => {
      const key = cls.iri || cls.id || `class-${i}`;
      const node = map.get(key)!;
      if (cls.parentIri && map.has(cls.parentIri)) {
        map.get(cls.parentIri)!.children.push(node);
      } else {
        roots.push(node);
      }
    });

    return roots;
  };

  const renderTreeNodes = (nodes: any[]): React.ReactNode => {
    return nodes.map((node, idx) => {
      const actualIri = resolveClassIri(node.iri, node.label);

      return (
        <div key={node.key || idx} style={{ marginBottom: 4 }}>
          <div
            style={{
              padding: '6px 12px',
              borderRadius: 6,
              background: actualIri ? '#fafafa' : '#f5f5f5',
              border: '1px solid #e8e8e8',
              cursor: actualIri ? 'pointer' : 'not-allowed',
              display: 'inline-flex',
              alignItems: 'center',
              gap: 6,
              transition: 'all 0.2s',
              opacity: actualIri ? 1 : 0.6,
            }}
            onClick={() => handleClassClick(node)}
          >
            <div style={{
              width: 10, height: 10, borderRadius: '50%',
              background: NODE_COLORS[(schemaClasses.findIndex((c: any) =>
                (c.iri || c.id) === (node.iri || node.id)
              )) % NODE_COLORS.length] || '#1677ff',
            }} />
            <Text strong style={{ fontSize: 13 }}>{node.label || shortenUri(node.iri || '')}</Text>
            {node.description && (
              <Tooltip title={node.description}>
                <InfoCircleOutlined style={{ color: '#999', fontSize: 11 }} />
              </Tooltip>
            )}
          </div>
          {node.children && node.children.length > 0 && (
            <div style={{ marginLeft: 24, borderLeft: '1px dashed #d9d9d9', paddingLeft: 12 }}>
              {renderTreeNodes(node.children)}
            </div>
          )}
        </div>
      );
    });
  };

  const classTree = buildClassTree(schemaClasses);

  // 图形模式下选中类的对象属性（以该类为 domain/source）
  const selectedClassObjectProps = useMemo(() => {
    if (!selectedSchemaClass) return [];
    return schemaProperties.filter((p: any) =>
      (p.sourceType || p.domain) === selectedSchemaClass.iri ||
      (p.sourceType || p.domain) === selectedSchemaClass.label
    );
  }, [selectedSchemaClass, schemaProperties]);

  // 图形模式下选中类的数据属性（来自 ObjectType 的 propertiesJson）
  const selectedClassDataProps = useMemo(
    () => parseClassDataProps(selectedSchemaClass),
    [selectedSchemaClass],
  );

  // 图形模式右侧详情面板：类详情（对象属性 + 数据属性）或数据属性详情
  const renderSchemaNodeDetail = () => {
    if (selectedSchemaDataProp) {
      const { prop, ownerCls, label } = selectedSchemaDataProp;
      const iri = typeof prop === 'object' ? prop?.iri : '';
      const dataType = typeof prop === 'object' ? (prop?.range || prop?.dataType || '') : '';
      const description = typeof prop === 'object' ? prop?.description : '';
      return (
        <Card
          size="small"
          title={<span><TableOutlined /> 数据属性详情</span>}
          extra={<Button size="small" onClick={() => setSelectedSchemaDataProp(null)}>关闭</Button>}
        >
          <Descriptions size="small" column={1} bordered>
            <Descriptions.Item label="属性名"><Text strong>{label}</Text></Descriptions.Item>
            <Descriptions.Item label="IRI">
              {iri ? <Text copyable style={{ fontSize: 11 }}>{iri}</Text> : <Text type="secondary">-</Text>}
            </Descriptions.Item>
            <Descriptions.Item label="数据类型">
              {dataType ? <Tag color="cyan">{shortenUri(dataType)}</Tag> : <Text type="secondary">-</Text>}
            </Descriptions.Item>
            <Descriptions.Item label="所属类">
              {ownerCls ? (
                <Button
                  type="link"
                  size="small"
                  style={{ padding: 0 }}
                  onClick={() => {
                    setSelectedSchemaDataProp(null);
                    setSelectedSchemaClass(ownerCls);
                    handleClassClick(ownerCls);
                  }}
                >
                  {ownerCls.label || shortenUri(ownerCls.iri || '')}
                </Button>
              ) : <Text type="secondary">-</Text>}
            </Descriptions.Item>
            {description && <Descriptions.Item label="描述">{description}</Descriptions.Item>}
            <Descriptions.Item label="多值">
              {typeof prop === 'object' && prop?.isMultiValued ? '是' : '否'}
            </Descriptions.Item>
          </Descriptions>
        </Card>
      );
    }
    if (!selectedSchemaClass) return null;
    const clsLabel = selectedSchemaClass.label || shortenUri(selectedSchemaClass.iri || '');
    return (
      <>
        <Card
          size="small"
          title={<span><ApartmentOutlined /> 类详情 - {clsLabel}</span>}
          extra={<Button size="small" onClick={() => setSelectedSchemaClass(null)}>关闭</Button>}
        >
          <Descriptions size="small" column={1} bordered>
            <Descriptions.Item label="类名"><Text strong>{clsLabel}</Text></Descriptions.Item>
            <Descriptions.Item label="IRI">
              {selectedSchemaClass.iri
                ? <Text copyable style={{ fontSize: 11 }}>{selectedSchemaClass.iri}</Text>
                : <Text type="secondary">-</Text>}
            </Descriptions.Item>
            <Descriptions.Item label="父类">
              {selectedSchemaClass.parentIri
                ? <Text style={{ fontSize: 12 }}>{shortenUri(selectedSchemaClass.parentIri)}</Text>
                : <Text type="secondary">无（根类）</Text>}
            </Descriptions.Item>
            {selectedSchemaClass.description && (
              <Descriptions.Item label="描述">{selectedSchemaClass.description}</Descriptions.Item>
            )}
            <Descriptions.Item label="属性数">
              <Space size={8}>
                <Tag color="green">对象 {selectedClassObjectProps.length}</Tag>
                <Tag color="cyan">数据 {selectedClassDataProps.length}</Tag>
              </Space>
            </Descriptions.Item>
          </Descriptions>
        </Card>

        <Card size="small" title={<span><ExpandOutlined /> 对象属性 ({selectedClassObjectProps.length})</span>}>
          {selectedClassObjectProps.length > 0 ? (
            <Table
              size="small"
              bordered
              dataSource={selectedClassObjectProps.map((p: any, i: number) => ({
                key: p.id || i,
                name: p.label || shortenUri(p.iri || ''),
                iri: p.iri,
                target: p.targetType || p.range || '',
              }))}
              columns={[
                {
                  title: '属性名',
                  dataIndex: 'name',
                  ellipsis: true,
                  render: (v: string, record: any) => (
                    <Tooltip title={record.iri}><Text strong>{v}</Text></Tooltip>
                  ),
                },
                {
                  title: '目标类',
                  dataIndex: 'target',
                  width: 110,
                  render: (v: string) => v ? <Tag color="green">{shortenUri(v)}</Tag> : <Text type="secondary">-</Text>,
                },
              ]}
              pagination={{ defaultPageSize: 5, size: 'small', showSizeChanger: false }}
            />
          ) : (
            <Empty description="无对象属性" image={Empty.PRESENTED_IMAGE_SIMPLE} />
          )}
        </Card>

        <Card size="small" title={<span><TableOutlined /> 数据属性 ({selectedClassDataProps.length})</span>}>
          {selectedClassDataProps.length > 0 ? (
            <Table
              size="small"
              bordered
              dataSource={selectedClassDataProps.map((p: any, i: number) => ({
                key: i,
                name: p.label || shortenUri(p.iri || ''),
                iri: p.iri || '',
                dataType: p.dataType || p.range || '',
              }))}
              columns={[
                {
                  title: '属性名',
                  dataIndex: 'name',
                  ellipsis: true,
                  render: (v: string, record: any) => (
                    <Tooltip title={record.iri}><Text strong>{v}</Text></Tooltip>
                  ),
                },
                {
                  title: '数据类型',
                  dataIndex: 'dataType',
                  width: 110,
                  render: (v: string) => v ? <Tag color="cyan">{shortenUri(v)}</Tag> : <Text type="secondary">-</Text>,
                },
              ]}
              pagination={{ defaultPageSize: 5, size: 'small', showSizeChanger: false }}
            />
          ) : (
            <Empty description="无数据属性" image={Empty.PRESENTED_IMAGE_SIMPLE} />
          )}
        </Card>
      </>
    );
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: 'calc(100vh - 88px)', marginTop: -12 }}>
      <div style={{ marginBottom: 8, flexShrink: 0 }}>
        <Text style={{ fontSize: 20, fontWeight: 600 }}><DatabaseOutlined /> 本体知识库管理</Text>
      </div>

      {/* 主体区域：左侧租户-实例-版本树 + 右侧详情 */}
      <div style={{ display: 'flex', gap: 16, flex: 1, minHeight: 0 }}>
        {/* 左侧：租户→实例→版本 选择面板 */}
        <div style={{ width: 200, flexShrink: 0, display: 'flex', flexDirection: 'column', overflow: 'auto' }}>
        <Card
          size="small"
          title={
            <Space>
              <TeamOutlined />
              <span>本体知识库列表</span>
            </Space>
          }
          extra={
            <Button size="small" icon={<ReloadOutlined />} onClick={loadOntologies} loading={loading} />
          }
          style={{ display: 'flex', flexDirection: 'column' }}
          styles={{ body: { padding: 8, flex: 1 } }}
        >
          <Input.Search
            placeholder="搜索租户/实例/版本..."
            allowClear
            size="small"
            value={searchKeyword}
            onChange={(e) => setSearchKeyword(e.target.value)}
            onSearch={(v) => setSearchKeyword(v)}
            style={{ marginBottom: 8 }}
          />
          {loading ? (
            <div style={{ textAlign: 'center', padding: 40 }}><Spin size="small" /></div>
          ) : Object.keys(groupedTasks).length === 0 ? (
            <Empty description="暂无已完成的实例化版本" image={Empty.PRESENTED_IMAGE_SIMPLE} />
          ) : (
            (() => {
              const kw = searchKeyword.trim().toLowerCase();
              const filtered = kw
                ? Object.entries(groupedTasks).reduce((acc, [tenantId, nameMap]) => {
                    const tenant = tenants.find(t => t.id === tenantId);
                    const tenantName = (tenant?.name || tenantId).toLowerCase();
                    const tenantMatch = tenantName.includes(kw);
                    const filteredNames: Record<string, InstantiatedVersion[]> = {};
                    Object.entries(nameMap).forEach(([name, versions]) => {
                      const nameMatch = name.toLowerCase().includes(kw);
                      const filteredVersions = versions.filter(v =>
                        (v.versionName || '').toLowerCase().includes(kw) ||
                        (v.name || '').toLowerCase().includes(kw) ||
                        (v.version != null ? String(v.version) : '').includes(kw)
                      );
                      if (tenantMatch || nameMatch || filteredVersions.length > 0) {
                        filteredNames[name] = tenantMatch || nameMatch ? versions : filteredVersions;
                      }
                    });
                    if (Object.keys(filteredNames).length > 0) {
                      acc[tenantId] = filteredNames;
                    }
                    return acc;
                  }, {} as Record<string, Record<string, InstantiatedVersion[]>>)
                : groupedTasks;
              if (kw && Object.keys(filtered).length === 0) {
                return <Empty description={`未找到匹配 "${searchKeyword}" 的知识库`} image={Empty.PRESENTED_IMAGE_SIMPLE} />;
              }
              return Object.entries(filtered).map(([tenantId, nameMap]) => {
              const tenant = tenants.find(t => t.id === tenantId);
              const tenantName = tenant?.name || tenantId;
              const nameEntries = Object.entries(nameMap);
              return (
                <div key={tenantId} style={{ marginBottom: 12 }}>
                  {/* 租户标题 */}
                  <div style={{
                    display: 'flex', alignItems: 'center', gap: 6,
                    padding: '6px 8px', background: '#f0f5ff', borderRadius: 6,
                    marginBottom: 6, fontWeight: 600, fontSize: 13,
                  }}>
                    <CloudServerOutlined style={{ color: '#1677ff', fontSize: 14 }} />
                    <span style={{ flex: 1 }}>{tenantName}</span>
                    <Tag style={{ fontSize: 10, margin: 0 }}>{nameEntries.length} 实例</Tag>
                  </div>
                  {/* 实例名称 → 版本列表 */}
                  {nameEntries.map(([name, versions]) => (
                    <div key={name} style={{ marginBottom: 4, marginLeft: 4 }}>
                      <div
                        onClick={() => {
                          if (versions.length > 0) {
                            setSelectedOntologyId(versions[0].id);
                          }
                        }}
                        style={{
                          fontSize: 12, fontWeight: 500, color: '#555',
                          padding: '2px 8px', display: 'flex', alignItems: 'center', gap: 4,
                          cursor: 'pointer', borderRadius: 4,
                          background: versions.some(v => v.id === selectedOntologyId) ? '#f5f5f5' : 'transparent',
                        }}
                      >
                        <HistoryOutlined style={{ fontSize: 11 }} />
                        <span style={{ flex: 1, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                          {name}
                        </span>
                      </div>
                      {/* 版本列表 */}
                      {versions.map((v) => (
                        <div
                          key={v.id}
                          onClick={() => { setSelectedOntologyId(v.id); }}
                          style={{
                            marginLeft: 16, marginBottom: 2, padding: '4px 8px',
                            borderRadius: 4, cursor: 'pointer', fontSize: 12,
                            display: 'flex', alignItems: 'center', gap: 6,
                            background: selectedOntologyId === v.id ? '#f5f5f5' : 'transparent',
                            transition: 'all 0.15s',
                          }}
                        >
                          {v.version != null && (
                            <Tag color="default" style={{ fontSize: 10, margin: 0, lineHeight: '16px' }}>
                              v{v.version}
                            </Tag>
                          )}
                          <span style={{ flex: 1, color: '#666', fontSize: 11, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                            {v.versionName || ''}
                          </span>
                        </div>
                      ))}
                    </div>
                  ))}
                </div>
              );
            })
            })()
          )}
        </Card>
        </div>

        {/* 右侧：详情面板 */}
        <div style={{ flex: 1, minWidth: 0 }}>
          {!selectedOntologyId ? (
            <Card size="small">
              <Empty description={
                <span>
                  请从左侧选择一个本体实例化版本<br />
                  <Text type="secondary" style={{ fontSize: 12 }}>按 租户 → 实例名称 → 版本 选择要浏览的知识库</Text>
                </span>
              } />
            </Card>
          ) : (
            <>
              {/* 知识库名称标题 */}
              <div style={{ marginBottom: 16 }}>
                <Text style={{ fontSize: 20, fontWeight: 600 }}>
                  {selectedOntology?.name || '知识库'}
                </Text>
                {selectedOntology?.tenantId && (
                  <Tag style={{ marginLeft: 8 }} color="blue">
                    {tenants.find(t => t.id === selectedOntology.tenantId)?.name || selectedOntology.tenantId}
                  </Tag>
                )}
                {selectedOntology?.version != null && (
                  <Tag style={{ marginLeft: 4 }}>v{selectedOntology.version}</Tag>
                )}
              </div>
              <Tabs
              activeKey={activeMainTab}
              onChange={setActiveMainTab}
              type="card"
              items={[
            {
              key: 'metadata',
              label: <span><InfoCircleOutlined /> 本体知识库概览</span>,
              children: (
                <div>
                  {metadataLoading ? (
                    <div style={{ textAlign: 'center', padding: 60 }}><Spin size="large" tip="加载中..." /></div>
                  ) : (
                    <>
                      <Row gutter={16} style={{ marginBottom: 24 }}>
                        <Col span={3}>
                          <Card size="small">
                            <Statistic title="三元组总数" value={tripleCount ?? '-'} prefix={<DatabaseOutlined style={{ fontSize: 12 }} />} valueStyle={{ fontSize: 18 }} />
                          </Card>
                        </Col>
                        <Col span={3}>
                          <Card size="small">
                            <Statistic title="空间大小" value={storageSizeBytes == null ? '-' : formatStorageSize(storageSizeBytes)} prefix={<CloudServerOutlined style={{ fontSize: 12 }} />} valueStyle={{ fontSize: 18 }} />
                          </Card>
                        </Col>
                        <Col span={3}>
                          <Card size="small">
                            <Statistic title="实例总数" value={instanceCount ?? '-'} prefix={<TableOutlined style={{ fontSize: 12 }} />} valueStyle={{ fontSize: 18 }} />
                          </Card>
                        </Col>
                        <Col span={3}>
                          <Card size="small">
                            <Statistic title="有实例的类" value={classCount ?? '-'} prefix={<ApartmentOutlined style={{ fontSize: 12 }} />} valueStyle={{ fontSize: 18 }} />
                          </Card>
                        </Col>
                        <Col span={3}>
                          <Card size="small">
                            <Statistic title="对象属性" value={objectPropertyCount ?? '-'} prefix={<ExpandOutlined style={{ fontSize: 12 }} />} valueStyle={{ fontSize: 18 }} />
                          </Card>
                        </Col>
                        <Col span={3}>
                          <Card size="small">
                            <Statistic title="数据属性" value={dataPropertyCount ?? '-'} prefix={<TableOutlined style={{ fontSize: 12 }} />} valueStyle={{ fontSize: 18 }} />
                          </Card>
                        </Col>
                        <Col span={3}>
                          <Card size="small">
                            <Statistic title="SWRL规则" value={swrlStats.tdb2SwrlCount} prefix={<SafetyCertificateOutlined style={{ fontSize: 12 }} />} valueStyle={{ color: '#722ed1', fontSize: 18 }} />
                          </Card>
                        </Col>
                        <Col span={3}>
                          <Card size="small">
                            <Statistic title="业务规则(DB)" value={ruleTotalCount ?? '-'} prefix={<SafetyCertificateOutlined style={{ fontSize: 12 }} />} valueStyle={{ color: '#1677ff', fontSize: 18 }} />
                          </Card>
                        </Col>
                      </Row>

                      <Card
                        title={<span><TableOutlined /> 类实例统计</span>}
                        size="small"
                        extra={<Button size="small" icon={<ReloadOutlined />} onClick={() => loadMetadata(true)} loading={metadataLoading}>刷新</Button>}
                      >
                        <Table
                          size="small"
                          bordered
                          dataSource={classStats.map((r: any, i: number) => ({
                            key: i,
                            className: shortenUri(r.type),
                            label: r.label || '',
                            count: Number(r.count),
                            iri: r.type,
                          }))}
                          columns={[
                            {
                              title: '序号', width: 60,
                              render: (_: any, __: any, idx: number) => idx + 1,
                            },
                            {
                              title: '类名称', dataIndex: 'className', key: 'className',
                              render: (v: string) => <Text strong>{v}</Text>,
                            },
                            {
                              title: '中文标签', dataIndex: 'label', key: 'label', width: 160,
                              render: (v: string) => v ? <Tag color="blue">{v}</Tag> : <Text type="secondary">-</Text>,
                            },
                            {
                              title: '实例数量', dataIndex: 'count', key: 'count',
                              width: 120,
                              sorter: (a: any, b: any) => a.count - b.count,
                              render: (v: number) => <Text strong style={{ color: '#1677ff' }}>{v}</Text>,
                            },
                            {
                              title: '类 IRI', dataIndex: 'iri', key: 'iri',
                              ellipsis: true,
                              render: (v: string) => <Tooltip title={v}><Text type="secondary" style={{ fontSize: 11 }}>{shortenUri(v)}</Text></Tooltip>,
                            },
                          ]}
                          pagination={{ defaultPageSize: 20, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'] }}
                        />
                      </Card>

                      {/* SWRL 规则概览 */}
                      <Card
                        title={<span><SafetyCertificateOutlined /> SWRL 规则概览</span>}
                        size="small"
                        style={{ marginTop: 16 }}
                        extra={<Button size="small" icon={<ReloadOutlined />} onClick={loadRulesData} loading={rulesLoading}>刷新</Button>}
                      >
                        <Row gutter={16} align="middle" style={{ marginBottom: 16 }}>
                          {/* 左侧：DB 规则 */}
                          <Col span={9}>
                            <Card
                              size="small"
                              hoverable
                              style={{
                                textAlign: 'center', background: swrlActiveCard === 'db' ? '#bae7ff' : '#e6f7ff',
                                borderColor: swrlActiveCard === 'db' ? '#1677ff' : '#91d5ff',
                                cursor: 'pointer',
                              }}
                              onClick={() => setSwrlActiveCard(swrlActiveCard === 'db' ? null : 'db')}
                            >
                              <Statistic
                                title="DB 中 SWRL 类型规则"
                                value={swrlStats.dbSwrlCount}
                                prefix={<DatabaseOutlined />}
                                valueStyle={{ color: '#1677ff' }}
                              />
                              <Text type="secondary" style={{ fontSize: 11 }}>点击查看详情</Text>
                            </Card>
                          </Col>
                          {/* 中间：流转箭头 */}
                          <Col span={6} style={{ textAlign: 'center' }}>
                            <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 4 }}>
                              <Text type="secondary" style={{ fontSize: 11 }}>TTL导出 → 实例化加载</Text>
                              <ArrowRightOutlined style={{ fontSize: 28, color: '#8c8c8c' }} />
                            </div>
                          </Col>
                          {/* 右侧：TDB2 规则 */}
                          <Col span={9}>
                            <Card
                              size="small"
                              hoverable
                              style={{
                                textAlign: 'center', background: swrlActiveCard === 'tdb2' ? '#efdbff' : '#f9f0ff',
                                borderColor: swrlActiveCard === 'tdb2' ? '#722ed1' : '#d3adf7',
                                cursor: 'pointer',
                              }}
                              onClick={() => setSwrlActiveCard(swrlActiveCard === 'tdb2' ? null : 'tdb2')}
                            >
                              <Statistic
                                title="TDB2 中 SWRL 规则"
                                value={swrlStats.tdb2SwrlCount}
                                prefix={<SafetyCertificateOutlined />}
                                valueStyle={{ color: '#722ed1' }}
                              />
                              <Text type="secondary" style={{ fontSize: 11 }}>点击查看详情</Text>
                            </Card>
                          </Col>
                        </Row>

                        {/* 点击卡片后展示的详情列表 */}
                        {swrlActiveCard === 'tdb2' && (
                          <Card size="small" title="TDB2 中的 SWRL 规则列表" style={{ marginBottom: 12 }}>
                            {swrlSparqlRules.length > 0 ? (
                              <Table
                                size="small" bordered
                                dataSource={swrlSparqlRules.map((r: any, i: number) => {
                                  const label = r.ruleName || r.label || '';
                                  // Match DB rule by name (sanitized) or rule IRI
                                  const sanitize = (n: string) => n.replace(/[^a-zA-Z0-9一-鿿]/g, '').trim();
                                  const ruleIriSuffix = (r.rule || '').split('#').pop() || (r.rule || '').split('/').pop() || '';
                                  const dbRule = rulesData.find((db: any) =>
                                    db.name === label ||
                                    sanitize(db.name || '') === sanitize(label) ||
                                    db.name === ruleIriSuffix
                                  );
                                  // bodyExpr/headExpr from SPARQL are UNRELIABLE on TDB2 (rdf:rest*/rdf:first bug causes cross-rule contamination)
                                  // Prioritize DB expression, fallback to rdfs:comment
                                  const swrlExpr = dbRule?.swrlRule || r.swrlComment || '';
                                  // Data / object properties from DB rule
                                  const dataPropNames = parseInvolvedList(dbRule?.involvedDataProperties);
                                  const objPropNames = parseInvolvedList(dbRule?.involvedObjectProperties);
                                  const { classNames, classIris } = extractInvolvedClasses(dbRule?.involvedClasses, schemaClasses);
                                  return { key: i, rule: r.rule || '', label, swrlExpr, classNames, classIris, dataPropNames, objPropNames };
                                })}
                                columns={[
                                  { title: '序号', width: 50, render: (_: any, __: any, idx: number) => idx + 1 },
                                  { title: '规则名称', dataIndex: 'label', width: 180,
                                    render: (v: string, record: any) => {
                                      const ruleIri = record.rule || '';
                                      const display = v || ruleIri.split('#').pop() || ruleIri.split('/').pop() || '(未命名)';
                                      return <Tooltip title={ruleIri}><Text strong>{display}</Text></Tooltip>;
                                    },
                                  },
                                  { title: '前向推理命中(FC)', key: 'inferred', width: 105, align: 'center' as const,
                                    render: (_: any, record: any) => {
                                      const label = record.label || '';
                                      const sanitizeUnicode = (n: string) => (n || '').replace(/[^\p{L}\p{N}_]/gu, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                      const sanitizeAscii = (n: string) => (n || '').replace(/[^a-zA-Z0-9_]/g, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                      const count = inferenceStats[label] ?? inferenceStats[sanitizeUnicode(label)] ?? inferenceStats[sanitizeAscii(label)] ?? null;
                                      if (!inferenceStatsLoaded) return <Text type="secondary" style={{ fontSize: 11 }}>...</Text>;
                                      if (!count) return <Text type="secondary" style={{ fontSize: 11 }}>-</Text>;
                                      return <Button type="link" size="small" style={{ fontSize: 11, padding: 0 }}
                                        onClick={(e) => { e.stopPropagation(); handleShowRuleInferred(label); }}>{count} 条</Button>;
                                    },
                                  },
                                  { title: '后向推理命中(BC)', key: 'bcHits', width: 105, align: 'center' as const,
                                    render: (_: any, record: any) => {
                                      const label = record.label || '';
                                      const sanitizeUnicode = (n: string) => (n || '').replace(/[^\p{L}\p{N}_]/gu, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                      const bcCount = bcRuleHits[label] ?? bcRuleHits[sanitizeUnicode(label)] ?? null;
                                      return bcCount ? <Tag color="purple" style={{ fontSize: 11 }}>{bcCount}</Tag> : <Text type="secondary" style={{ fontSize: 11 }}>-</Text>;
                                    },
                                  },
                                  { title: '规则 IRI', dataIndex: 'rule', width: 140, ellipsis: true,
                                    render: (v: string) => <Tooltip title={v}><Text copyable style={{ fontSize: 11 }}>{shortenUri(v)}</Text></Tooltip>,
                                  },
                                  { title: 'SWRL 表达式', dataIndex: 'swrlExpr', width: 500,
                                    render: (v: string) => v ? <Tooltip title={v}><Text style={{ fontSize: 12 }}>{v}</Text></Tooltip> : <Text type="secondary">-</Text>,
                                  },
                                  { title: '涉及的类', dataIndex: 'classNames', width: 180,
                                    render: (v: string[]) => v && v.length > 0 ? <Space size={4} wrap>{v.map((c: string, i: number) => <Tag key={i} color="blue">{c}</Tag>)}</Space> : <Text type="secondary">-</Text>,
                                  },
                                  { title: '涉及的数据属性', dataIndex: 'dataPropNames', width: 200,
                                    render: (v: string[]) => v && v.length > 0 ? <Space size={4} wrap>{v.map((p: string, i: number) => <Tag key={i} color="cyan">{p}</Tag>)}</Space> : <Text type="secondary">-</Text>,
                                  },
                                  { title: '涉及的对象属性(关系)', dataIndex: 'objPropNames', width: 200,
                                    render: (v: string[]) => v && v.length > 0 ? <Space size={4} wrap>{v.map((p: string, i: number) => <Tag key={i} color="orange">{p}</Tag>)}</Space> : <Text type="secondary">-</Text>,
                                  },
                                ]}
                                scroll={{ x: 'max-content' }}
                                pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50'] }}
                              />
                            ) : <Empty description="暂无 TDB2 中的 SWRL 规则" image={Empty.PRESENTED_IMAGE_SIMPLE} />}
                          </Card>
                        )}

                        {swrlActiveCard === 'db' && (
                          <Card size="small" title="DB 中的 SWRL 类型规则列表" style={{ marginBottom: 12 }}>
                            {(() => {
                              const swrlDbRules = (rulesData || []).filter((r: any) => r.type === 'SWRL' || r.swrlRule);
                              return swrlDbRules.length > 0 ? (
                                <Table
                                  size="small" bordered
                                  dataSource={swrlDbRules.map((r: any, i: number) => {
                                    let classNames: string[] = [];
                                    let classIris: string[] = [];
                                    // 构建 IRI -> label 映射（从 schemaClasses 获取中文名称）
                                    const classLabelMap: Record<string, string> = {};
                                    (schemaClasses || []).forEach((cls: any) => {
                                      if (cls.iri && cls.label) classLabelMap[cls.iri] = cls.label;
                                    });
                                    try {
                                      const parsed = typeof r.involvedClasses === 'string' ? JSON.parse(r.involvedClasses) : (Array.isArray(r.involvedClasses) ? r.involvedClasses : []);
                                      classNames = parsed.map((iri: string) => classLabelMap[iri] || shortenUri(iri));
                                      classIris = parsed;
                                    } catch { /* ignore parse error */ }
                                    return { key: i, name: r.name || '', swrlRule: r.swrlRule || '', classNames, classIris };
                                  })}
                                  columns={[
                                    { title: '序号', width: 60, render: (_: any, __: any, idx: number) => idx + 1 },
                                    { title: '规则名称', dataIndex: 'name', width: 180, render: (v: string) => <Text strong>{v || '(未命名)'}</Text> },
                                    { title: 'SWRL 表达式', dataIndex: 'swrlRule', ellipsis: true,
                                      render: (v: string) => v ? <Tooltip title={v}><Text style={{ fontSize: 12 }}>{v}</Text></Tooltip> : <Text type="secondary">-</Text>,
                                    },
                                    { title: '涉及的类', dataIndex: 'classNames', width: 180,
                                      render: (v: string[]) => v && v.length > 0 ? v.map((c: string, i: number) => <Tag key={i} color="blue">{c}</Tag>) : <Text type="secondary">-</Text>,
                                    },
                                    { title: '类 IRI', dataIndex: 'classIris',
                                      render: (v: string[]) => v && v.length > 0 ? v.map((iri: string, i: number) => <Tooltip key={i} title={iri}><Tag><Text copyable style={{ fontSize: 11 }}>{shortenUri(iri)}</Text></Tag></Tooltip>) : <Text type="secondary">-</Text>,
                                    },
                                  ]}
                                  pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条` }}
                                />
                              ) : <Empty description="暂无 DB 中的 SWRL 类型规则" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
                            })()}
                          </Card>
                        )}
                      </Card>
                    </>
                  )}
                </div>
              ),
            },
            {
              key: 'schema',
              label: <span><ApartmentOutlined /> Schema 浏览</span>,
              children: (
                <div>
                  {schemaLoading ? (
                    <div style={{ textAlign: 'center', padding: 60 }}><Spin size="large" tip="加载中..." /></div>
                  ) : schemaClasses.length === 0 ? (
                    <Empty description="未找到 Schema 数据" />
                  ) : (
                    <>
                      <Tabs
                        activeKey={viewMode}
                        onChange={(key) => setViewMode(key as 'graph' | 'tree')}
                        items={[
                          { key: 'graph', label: <span><ShareAltOutlined /> 图形可视化</span> },
                          { key: 'tree', label: <span><ApartmentOutlined /> 树形结构</span> },
                        ]}
                      />
                      <Space style={{ marginBottom: 16 }}>
                        <Tag color="blue">{schemaClasses.length} 个类</Tag>
                        <Tag color="purple">{schemaProperties.length} 个属性</Tag>
                        <Button size="small" icon={<ReloadOutlined />} onClick={loadSchemaData}>刷新</Button>
                        {viewMode === 'graph' && (
                          <Space size={4}>
                            <Switch
                              size="small"
                              checked={showClassDataProps}
                              onChange={(checked) => {
                                setShowClassDataProps(checked);
                                // 关闭后数据属性叶节点消失，同步清掉右侧属性详情
                                if (!checked) setSelectedSchemaDataProp(null);
                              }}
                            />
                            <Text style={{ fontSize: 12 }}>显示数据属性</Text>
                          </Space>
                        )}
                        <Button
                          size="small"
                          icon={isSchemaFullscreen ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
                          onClick={handleToggleSchemaFullscreen}
                          disabled={viewMode !== 'graph' || schemaClasses.length === 0}
                        >
                          {isSchemaFullscreen ? '退出全屏' : '全屏展示'}
                        </Button>
                      </Space>

                      {viewMode === 'tree' ? (
                        <>
                          <div style={{ display: 'flex', gap: 24 }}>
                            {/* 类层次结构（左侧） */}
                            <Card
                              title={<span><ApartmentOutlined /> 类层次结构 <Text type="secondary" style={{ fontSize: 12, fontWeight: 'normal' }}>（点击类名可查看其实例数据）</Text></span>}
                              size="small"
                              style={{ flex: 1, minWidth: 0, minHeight: 400, maxHeight: 600, overflow: 'auto' }}
                            >
                              {classTree.length > 0 ? (
                                renderTreeNodes(classTree)
                              ) : (
                                schemaClasses.map((cls: any, i: number) => {
                                  const actualIri = resolveClassIri(cls.iri, cls.label);

                                  return (
                                  <div key={cls.iri || i} style={{ marginBottom: 4 }}>
                                    <div
                                      style={{
                                        padding: '6px 12px', borderRadius: 6,
                                        background: actualIri ? '#fafafa' : '#f5f5f5',
                                        border: '1px solid #e8e8e8',
                                        cursor: actualIri ? 'pointer' : 'not-allowed',
                                        display: 'inline-flex', alignItems: 'center', gap: 6,
                                        opacity: actualIri ? 1 : 0.6,
                                      }}
                                      onClick={() => handleClassClick(cls)}
                                    >
                                      <div style={{
                                        width: 10, height: 10, borderRadius: '50%',
                                        background: NODE_COLORS[i % NODE_COLORS.length],
                                      }} />
                                      <Text strong style={{ fontSize: 13 }}>{cls.label || shortenUri(cls.iri || '')}</Text>
                                      {cls.description && (
                                        <Tooltip title={cls.description}>
                                          <InfoCircleOutlined style={{ color: '#999', fontSize: 11 }} />
                                        </Tooltip>
                                      )}
                                    </div>
                                  </div>
                                );})
                              )}
                            </Card>

                            {/* 实例数据（右侧） */}
                            {selectedClass ? (
                              <Card
                                title={<span><TableOutlined /> 实例数据 - {shortenUri(selectedClass)}</span>}
                                size="small"
                                style={{ flex: 1, minWidth: 0, minHeight: 400, overflow: 'auto' }}
                                extra={
                                  <Button size="small" onClick={() => { setSelectedClass(''); setInstanceData([]); setInstanceColumns([]); }}>
                                    关闭
                                  </Button>
                                }
                              >
                                {instanceLoading ? (
                                  <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>
                                ) : instanceData.length > 0 ? (
                                  <Table
                                    size="small"
                                    bordered
                                    dataSource={instanceData}
                                    columns={instanceColumns}
                                    pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50'] }}
                                    scroll={{ x: 'max-content', y: 400 }}
                                  />
                                ) : (
                                  <Empty description="该类暂无实例数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                                )}
                              </Card>
                            ) : (
                              <Card
                                title={<span><TableOutlined /> 实例数据</span>}
                                size="small"
                                style={{ flex: 1, minWidth: 0, minHeight: 400, overflow: 'auto' }}
                              >
                                <Empty description="点击左侧类名可查看实例数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                              </Card>
                            )}
                          </div>

                          {/* 对象属性（下方） */}
                          <Card
                            title={<span><ExpandOutlined /> 对象属性</span>}
                            size="small"
                            style={{ marginTop: 16 }}
                          >
                            {schemaProperties.length > 0 ? (
                              <Table
                                size="small"
                                bordered
                                dataSource={schemaProperties.map((p: any, i: number) => ({
                                  key: p.id || i,
                                  name: p.label || shortenUri(p.iri || ''),
                                  iri: p.iri,
                                  source: p.sourceType || p.domain || '',
                                  target: p.targetType || p.range || '',
                                  description: p.description,
                                }))}
                                columns={[
                                  { title: '属性名', dataIndex: 'name', render: (v: string) => <Text strong>{v}</Text> },
                                  { title: '源类', dataIndex: 'source', render: (v: string) => <Tag color="blue">{shortenUri(v)}</Tag> },
                                  { title: '目标类', dataIndex: 'target', render: (v: string) => <Tag color="green">{shortenUri(v)}</Tag> },
                                ]}
                                pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50'] }}
                              />
                            ) : (
                              <Empty description="无对象属性" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                            )}
                          </Card>

                          {/* 数据属性 */}
                          <Card
                            title={<span><TableOutlined /> 数据属性</span>}
                            size="small"
                            style={{ marginTop: 16 }}
                            extra={<Button size="small" icon={<ReloadOutlined />} onClick={loadDataProperties} loading={dataPropertiesLoading}>刷新</Button>}
                          >
                            {dataProperties.length > 0 ? (
                              <Table
                                size="small"
                                bordered
                                dataSource={dataProperties.map((p: any, i: number) => ({
                                  key: i,
                                  name: shortenUri(p.prop || ''),
                                  iri: p.prop || '',
                                  label: p.label || '',
                                }))}
                                columns={[
                                  { title: '属性名', dataIndex: 'name', render: (v: string) => <Text strong>{v}</Text> },
                                  { title: '标签', dataIndex: 'label', render: (v: string) => v ? <Tag color="cyan">{v}</Tag> : <Text type="secondary">-</Text> },
                                  { title: 'IRI', dataIndex: 'iri', ellipsis: true, render: (v: string) => <Tooltip title={v}><Text style={{ fontSize: 11 }} copyable>{v}</Text></Tooltip> },
                                ]}
                                pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50'] }}
                              />
                            ) : (
                              <Empty description="无数据属性" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                            )}
                          </Card>

                          {/* SWRL 规则 */}
                          <Card
                            title={<span><SafetyCertificateOutlined /> SWRL 规则</span>}
                            size="small"
                            style={{ marginTop: 16 }}
                            extra={<Button size="small" icon={<ReloadOutlined />} onClick={loadRulesData} loading={rulesLoading}>刷新</Button>}
                          >
                            {swrlSparqlRules.length > 0 ? (
                              <Table
                                size="small"
                                bordered
                                dataSource={swrlSparqlRules.map((r: any, i: number) => {
                                  const label = r.ruleName || r.label || '';
                                  // Match DB rule by name (sanitized) or rule IRI
                                  const sanitize = (n: string) => n.replace(/[^a-zA-Z0-9一-鿿]/g, '').trim();
                                  const ruleIriSuffix = (r.rule || '').split('#').pop() || (r.rule || '').split('/').pop() || '';
                                  const dbRule = rulesData.find((db: any) =>
                                    db.name === label ||
                                    sanitize(db.name || '') === sanitize(label) ||
                                    db.name === ruleIriSuffix
                                  );
                                  // bodyExpr/headExpr from SPARQL are UNRELIABLE on TDB2 (rdf:rest*/rdf:first bug causes cross-rule contamination)
                                  const swrlExpr = dbRule?.swrlRule || r.swrlComment || '';
                                  const dataPropNames = parseInvolvedList(dbRule?.involvedDataProperties);
                                  const objPropNames = parseInvolvedList(dbRule?.involvedObjectProperties);
                                  const { classNames, classIris } = extractInvolvedClasses(dbRule?.involvedClasses, schemaClasses);
                                  return { key: i, rule: r.rule || '', label, swrlExpr, classNames, classIris, dataPropNames, objPropNames };
                                })}
                                columns={[
                                  { title: '序号', width: 60, render: (_: any, __: any, idx: number) => idx + 1 },
                                  { title: '规则名称', dataIndex: 'label', width: 220,
                                    render: (v: string, record: any) => {
                                      const ruleIri = record.rule || '';
                                      const display = v || ruleIri.split('#').pop() || ruleIri.split('/').pop() || '(未命名)';
                                      return <Tooltip title={ruleIri}><Text strong>{display}</Text></Tooltip>;
                                    },
                                  },
                                  { title: '前向推理命中(FC)', key: 'inferred', width: 105, align: 'center' as const,
                                    render: (_: any, record: any) => {
                                      const label = record.label || '';
                                      const sanitizeUnicode = (n: string) => (n || '').replace(/[^\p{L}\p{N}_]/gu, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                      const sanitizeAscii = (n: string) => (n || '').replace(/[^a-zA-Z0-9_]/g, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                      const count = inferenceStats[label] ?? inferenceStats[sanitizeUnicode(label)] ?? inferenceStats[sanitizeAscii(label)] ?? null;
                                      if (!inferenceStatsLoaded) return <Text type="secondary" style={{ fontSize: 11 }}>...</Text>;
                                      if (!count) return <Text type="secondary" style={{ fontSize: 11 }}>-</Text>;
                                      return <Button type="link" size="small" style={{ fontSize: 11, padding: 0 }}
                                        onClick={(e) => { e.stopPropagation(); handleShowRuleInferred(label); }}>{count} 条</Button>;
                                    },
                                  },
                                  { title: '后向推理命中(BC)', key: 'bcHits', width: 105, align: 'center' as const,
                                    render: (_: any, record: any) => {
                                      const label = record.label || '';
                                      const sanitizeUnicode = (n: string) => (n || '').replace(/[^\p{L}\p{N}_]/gu, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                      const bcCount = bcRuleHits[label] ?? bcRuleHits[sanitizeUnicode(label)] ?? null;
                                      return bcCount ? <Tag color="purple" style={{ fontSize: 11 }}>{bcCount}</Tag> : <Text type="secondary" style={{ fontSize: 11 }}>-</Text>;
                                    },
                                  },
                                  { title: '规则 IRI', dataIndex: 'rule', width: 160, ellipsis: true,
                                    render: (v: string) => <Tooltip title={v}><Text copyable style={{ fontSize: 11 }}>{shortenUri(v)}</Text></Tooltip>,
                                  },
                                  { title: 'SWRL 表达式', dataIndex: 'swrlExpr', width: 500,
                                    render: (v: string) => v ? <Tooltip title={v}><Text style={{ fontSize: 12 }}>{v}</Text></Tooltip> : <Text type="secondary">-</Text>,
                                  },
                                  { title: '涉及的类', dataIndex: 'classNames', width: 180,
                                    render: (v: string[]) => v && v.length > 0 ? <Space size={4} wrap>{v.map((c: string, i: number) => <Tag key={i} color="blue">{c}</Tag>)}</Space> : <Text type="secondary">-</Text>,
                                  },
                                  { title: '涉及的数据属性', dataIndex: 'dataPropNames', width: 200,
                                    render: (v: string[]) => v && v.length > 0 ? <Space size={4} wrap>{v.map((p: string, i: number) => <Tag key={i} color="cyan">{p}</Tag>)}</Space> : <Text type="secondary">-</Text>,
                                  },
                                  { title: '涉及的对象属性(关系)', dataIndex: 'objPropNames', width: 200,
                                    render: (v: string[]) => v && v.length > 0 ? <Space size={4} wrap>{v.map((p: string, i: number) => <Tag key={i} color="orange">{p}</Tag>)}</Space> : <Text type="secondary">-</Text>,
                                  },
                                ]}
                                scroll={{ x: 'max-content' }}
                                pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条` }}
                              />
                            ) : (
                              <Empty description="暂无 SWRL 规则 (swrl:Imp)" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                            )}
                          </Card>
                        </>
                      ) : (
                        <div ref={schemaFullscreenWrapRef} style={{ background: isSchemaFullscreen ? '#fafafa' : 'transparent', padding: isSchemaFullscreen ? 16 : 0, height: isSchemaFullscreen ? '100vh' : 'auto', display: 'flex', flexDirection: 'column' }}>
                          <div style={{ display: 'flex', gap: 16, flex: 1, minHeight: 0 }}>
                          <div style={{ position: 'relative', flex: 1, minWidth: 0 }}>
                            {/* 缩放控制 */}
                            <div style={{
                              position: 'absolute', bottom: 12, right: 12, zIndex: 10,
                              background: 'rgba(255,255,255,0.92)', borderRadius: 6,
                              padding: '4px 8px', display: 'flex', gap: 4, alignItems: 'center',
                              boxShadow: '0 1px 4px rgba(0,0,0,0.1)',
                            }}>
                              <Button size="small" icon={<PlusOutlined />} onClick={handleSchemaZoomIn} title="放大" />
                              <Text style={{ fontSize: 12, minWidth: 40, textAlign: 'center' }}>{Math.round(schemaGraphZoom * 100)}%</Text>
                              <Button size="small" icon={<MinusOutlined />} onClick={handleSchemaZoomOut} title="缩小" />
                              <Button size="small" onClick={handleSchemaZoomReset}>重置</Button>
                            </div>
                            <Card
                              title={<span>Schema 图形可视化</span>}
                              size="small"
                              style={{ height: isSchemaFullscreen ? '100%' : 600 }}
                              styles={{ body: { height: 'calc(100% - 57px)' } }}
                            >
                              <div style={{ position: 'relative', width: '100%', height: '100%' }}>
                                {/* 图例：放在 Card body 内，避免遮挡标题栏 */}
                                <div style={{
                                  position: 'absolute', top: 8, left: 8, zIndex: 10,
                                  background: 'rgba(255,255,255,0.92)', borderRadius: 6,
                                  padding: '8px 10px', display: 'flex', flexDirection: 'column', gap: 6,
                                  fontSize: 12, color: '#595959',
                                  boxShadow: '0 1px 4px rgba(0,0,0,0.1)', pointerEvents: 'none',
                                }}>
                                  <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                    <svg width="46" height="10" style={{ flex: 'none' }}>
                                      <line x1="0" y1="5" x2="38" y2="5" stroke="#888" strokeWidth="1.5" strokeDasharray="4 3" />
                                      <polygon points="38,1.5 46,5 38,8.5" fill="#888" />
                                    </svg>
                                    <span>继承（子类 → 父类）</span>
                                  </div>
                                  <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                    <svg width="46" height="10" style={{ flex: 'none' }}>
                                      <line x1="0" y1="5" x2="13" y2="5" stroke="#1677ff" strokeWidth="1.5" />
                                      <line x1="13" y1="5" x2="26" y2="5" stroke="#722ed1" strokeWidth="1.5" />
                                      <line x1="26" y1="5" x2="38" y2="5" stroke="#fa8c16" strokeWidth="1.5" />
                                      <polygon points="38,1.5 46,5 38,8.5" fill="#fa8c16" />
                                    </svg>
                                    <span>对象属性（定义域 → 值域）</span>
                                  </div>
                                  {showClassDataProps && (
                                    <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                      <svg width="46" height="14" style={{ flex: 'none' }}>
                                        <line x1="0" y1="7" x2="24" y2="7" stroke="#8c8c8c" strokeWidth="1.5" strokeDasharray="4 3" />
                                        <circle cx="31" cy="7" r="7" fill="#f6ffed" stroke="#52c41a" strokeWidth="1" />
                                      </svg>
                                      <span>数据属性（圆圈，射线连接）</span>
                                    </div>
                                  )}
                                  <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                                    <span style={{
                                      flex: 'none', width: 34, height: 14,
                                      border: '1.5px solid #1677ff', borderRadius: 5, background: '#fff',
                                    }} />
                                    <span>类（根类边框加粗）</span>
                                  </div>
                                </div>
                                <div ref={graphContainerRef} style={{ width: '100%', height: '100%' }} />
                              </div>
                            </Card>
                          </div>
                          {/* 右侧详情面板：点击类节点或数据属性叶节点后展示 */}
                          {(selectedSchemaClass || selectedSchemaDataProp) && (
                            <div style={{
                              width: 380, flex: 'none',
                              height: isSchemaFullscreen ? '100%' : 600,
                              overflow: 'auto',
                              display: 'flex', flexDirection: 'column', gap: 12,
                            }}>
                              {renderSchemaNodeDetail()}
                            </div>
                          )}
                          </div>
                        </div>
                      )}

                      {/* 图形模式下的实例数据详情 */}
                      {viewMode === 'graph' && selectedClass && (
                        <Card
                          title={<span><TableOutlined /> 实例数据 - {shortenUri(selectedClass)}</span>}
                          size="small"
                          style={{ marginTop: 16 }}
                        >
                          {instanceLoading ? (
                            <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>
                          ) : instanceData.length > 0 ? (
                            <Table
                              size="small"
                              bordered
                              dataSource={instanceData}
                              columns={instanceColumns}
                              pagination={{ defaultPageSize: 20, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'] }}
                              scroll={{ x: 'max-content', y: 400 }}
                            />
                          ) : (
                            <Empty description="该类暂无实例数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                          )}
                        </Card>
                      )}
                    </>
                  )}
                </div>
              ),
            },
            {
              key: 'individual-graph',
              label: <span><ShareAltOutlined /> 个体关系图</span>,
              children: (
                <div>
                  {/* 控制栏 */}
                  <Card size="small" style={{ marginBottom: 16 }}>
                    <Space wrap size="small">
                      <Text strong style={{ fontSize: 12 }}>搜索个体：</Text>
                      <Input.Search
                        placeholder="输入关键字查找个体"
                        allowClear
                        size="small"
                        style={{ width: 260 }}
                        value={graphSearchKeyword}
                        onChange={(e) => {
                          const v = e.target.value;
                          setGraphSearchKeyword(v);
                          if (!v) clearSearch();
                        }}
                        onSearch={(val) => {
                          if (val.trim()) searchIndividuals(val);
                          else clearSearch();
                        }}
                        loading={graphSearchLoading}
                        enterButton={<><SearchOutlined /> 搜索</>}
                      />
                      {graphIsSearchMode && (
                        <Button size="small" onClick={clearSearch}>清除搜索</Button>
                      )}
                      {graphIsSearchMode && graphSearchHighlightNodes.size > 0 && (
                        <Tag color="orange">{graphSearchHighlightNodes.size} 个匹配个体</Tag>
                      )}
                      <Divider type="vertical" />
                      <Text strong style={{ fontSize: 12 }}>类过滤：</Text>
                      <Select
                        mode="multiple"
                        optionFilterProp="label"
                        allowClear
                        size="small"
                        placeholder="按类筛选"
                        style={{ minWidth: 200, maxWidth: 400 }}
                        value={graphClassFilter}
                        onChange={(vals) => { setGraphClassFilter(vals); setGraphPage(0); }}
                        options={availableClasses.map((c) => ({
                          value: c.iri,
                          label: `${shortenUri(c.iri)} (${c.count})`,
                        }))}
                        maxTagCount={3}
                      />
                      <Divider type="vertical" />
                      <Text strong style={{ fontSize: 12 }}>属性过滤：</Text>
                      <Select
                        mode="multiple"
                        optionFilterProp="label"
                        allowClear
                        size="small"
                        placeholder="按属性筛选"
                        style={{ minWidth: 200, maxWidth: 400 }}
                        value={graphPropFilter}
                        onChange={(vals) => { setGraphPropFilter(vals); setGraphPage(0); }}
                        options={availableProperties.map((p) => ({
                          value: p.iri,
                          label: `${shortenUri(p.iri)} (${p.count})`,
                        }))}
                        maxTagCount={3}
                      />
                      <Divider type="vertical" />
                      <Text strong style={{ fontSize: 12 }}>节点上限：</Text>
                      <Select
                        size="small"
                        value={graphMaxNodes}
                        onChange={(v) => setGraphMaxNodes(v)}
                        style={{ width: 100 }}
                        options={[
                          { value: 100, label: '100' },
                          { value: 300, label: '300' },
                          { value: 500, label: '500' },
                          { value: 1000, label: '1000' },
                          { value: 0, label: '全部' },
                        ]}
                      />
                      <Divider type="vertical" />
                      <Text strong style={{ fontSize: 12 }}>叶子节点：</Text>
                      <Button
                        size="small"
                        type={graphHideLeafNodes ? 'primary' : 'default'}
                        onClick={() => setGraphHideLeafNodes(!graphHideLeafNodes)}
                        style={{ fontSize: 11 }}
                      >
                        {graphHideLeafNodes ? '已隐藏' : '显示'}
                      </Button>
                      <Divider type="vertical" />
                      <Text strong style={{ fontSize: 12 }}>布局：</Text>
                      <Select
                        size="small"
                        value={graphLayoutType}
                        onChange={setGraphLayoutType}
                        style={{ width: 100 }}
                        options={[
                          { value: 'force', label: '力导向' },
                          { value: 'dagre', label: '层级图' },
                        ]}
                      />
                      <Divider type="vertical" />
                      <Tooltip title={`数据总计: ${graphRenderedStats.totalNodes} 节点 / ${graphRenderedStats.totalEdges} 边`}>
                        <Tag color="blue">{graphRenderedStats.nodes} 节点</Tag>
                      </Tooltip>
                      <Tag color="green">{graphRenderedStats.edges} 条边</Tag>
                      {graphRenderedStats.totalNodes > graphRenderedStats.nodes && (
                        <Tag color="warning" style={{ fontSize: 11 }}>
                          已截断 ({graphRenderedStats.nodes}/{graphRenderedStats.totalNodes})
                        </Tag>
                      )}
                      {!graphIsSearchMode && (
                        <Button size="small" icon={<ReloadOutlined />} onClick={() => loadIndividualRelations(0)} loading={graphDataLoading}>
                          刷新
                        </Button>
                      )}
                      {!graphIsSearchMode && hasMoreGraph && (
                        <Button size="small" icon={<ExpandOutlined />} onClick={() => loadIndividualRelations(graphPage + 1)} loading={graphDataLoading}>
                          加载更多
                        </Button>
                      )}
                      <Button
                        size="small"
                        icon={isIndividualFullscreen ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
                        onClick={handleToggleIndividualFullscreen}
                      >
                        {isIndividualFullscreen ? '退出全屏' : '全屏展示'}
                      </Button>
                    </Space>
                  </Card>

                  {/* 全屏容器包裹图 + 详情面板 */}
                  <div ref={individualFullscreenWrapRef} style={{ background: isIndividualFullscreen ? '#fafafa' : 'transparent', padding: isIndividualFullscreen ? 16 : 0, height: isIndividualFullscreen ? '100vh' : 'auto', display: 'flex', flexDirection: 'column' }}>
                    <div style={{ display: 'flex', gap: isIndividualFullscreen && selectedIndividual ? 16 : 0, flex: 1, minHeight: 0 }}>
                      {/* 图 / 独立节点列表 */}
                      <Card
                        size="small"
                        style={{ flex: isIndividualFullscreen && selectedIndividual ? 1 : 'auto', height: isIndividualFullscreen ? '100%' : 600, marginBottom: isIndividualFullscreen ? 0 : 16, minWidth: 0 }}
                        styles={{ body: { height: 'calc(100% - 57px)', padding: 0 } }}
                      >
                        <div style={{ position: 'relative', width: '100%', height: '100%' }}>
                        {((graphDataLoading || graphSearchLoading) && filteredRelations.length === 0 && searchStandaloneIndividuals.length === 0) ? (
                          <div style={{ textAlign: 'center', padding: 60 }}><Spin size="large" tip="加载关系图..." /></div>
                        ) : (!graphIsSearchMode && graphRelations.length === 0 && searchStandaloneIndividuals.length === 0) ? (
                          <Empty description="该知识库暂无个体关系数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                        ) : searchStandaloneIndividuals.length > 0 ? (
                          <div
                            id="standalone-html-graph"
                            style={{
                              position: 'relative',
                              width: '100%',
                              height: '100%',
                              minHeight: 500,
                              overflow: 'hidden',
                              background: '#fafafa',
                            }}
                          >
                            {searchStandaloneIndividuals.map((iri: string, i: number) => {
                              const total = searchStandaloneIndividuals.length;
                              const radiusPct = 35;
                              const cxPct = 50;
                              const cyPct = 50;
                              const angle = (2 * Math.PI * i) / total - Math.PI / 2;
                              const xPct = cxPct + radiusPct * Math.cos(angle);
                              const yPct = cyPct + radiusPct * Math.sin(angle);
                              const label = shortenUri(iri);
                              return (
                                <div
                                  key={iri}
                                  title={iri}
                                  onClick={() => loadIndividualDetail(iri)}
                                  style={{
                                    position: 'absolute',
                                    left: `${xPct}%`,
                                    top: `${yPct}%`,
                                    transform: 'translate(-50%, -50%)',
                                    width: 72,
                                    height: 72,
                                    borderRadius: '50%',
                                    background: 'linear-gradient(135deg, #1677ff 0%, #4096ff 100%)',
                                    display: 'flex',
                                    alignItems: 'center',
                                    justifyContent: 'center',
                                    cursor: 'pointer',
                                    boxShadow: '0 4px 16px rgba(22,119,255,0.45)',
                                    transition: 'transform 0.2s, box-shadow 0.2s',
                                    border: '3px solid #fff',
                                  }}
                                  onMouseEnter={(e) => {
                                    e.currentTarget.style.transform = 'translate(-50%, -50%) scale(1.15)';
                                    e.currentTarget.style.boxShadow = '0 6px 24px rgba(22,119,255,0.65)';
                                  }}
                                  onMouseLeave={(e) => {
                                    e.currentTarget.style.transform = 'translate(-50%, -50%) scale(1)';
                                    e.currentTarget.style.boxShadow = '0 4px 16px rgba(22,119,255,0.45)';
                                  }}
                                >
                                  <span
                                    style={{
                                      color: '#fff',
                                      fontSize: 10,
                                      fontWeight: 600,
                                      textAlign: 'center',
                                      lineHeight: 1.2,
                                      padding: '0 6px',
                                      overflow: 'hidden',
                                      textOverflow: 'ellipsis',
                                      display: '-webkit-box',
                                      WebkitLineClamp: 2,
                                      WebkitBoxOrient: 'vertical',
                                      wordBreak: 'break-all',
                                    }}
                                  >
                                    {label}
                                  </span>
                                </div>
                              );
                            })}
                          </div>
                        ) : filteredRelations.length === 0 ? (
                          <Empty description={graphIsSearchMode ? '未找到匹配的个体' : '当前过滤条件下无匹配数据'} image={Empty.PRESENTED_IMAGE_SIMPLE} />
                        ) : (
                          <div
                            key={`individual-graph-${graphIsSearchMode ? 's' : 'b'}-${graphRenderVersion}`}
                            ref={individualGraphContainerRef}
                            style={{ width: '100%', height: '100%', minHeight: 500 }}
                          />
                        )}
                        {/* 缩放控制 */}
                        <div style={{
                          position: 'absolute', bottom: 12, right: 12, zIndex: 10,
                          background: 'rgba(255,255,255,0.92)', borderRadius: 6,
                          padding: '4px 8px', display: 'flex', gap: 4, alignItems: 'center',
                          boxShadow: '0 1px 4px rgba(0,0,0,0.1)',
                        }}>
                          <Button size="small" icon={<PlusOutlined />} onClick={handleIndividualZoomIn} title="放大" />
                          <Text style={{ fontSize: 12, minWidth: 40, textAlign: 'center' }}>{Math.round(individualGraphZoom * 100)}%</Text>
                          <Button size="small" icon={<MinusOutlined />} onClick={handleIndividualZoomOut} title="缩小" />
                          <Button size="small" onClick={handleIndividualZoomReset}>重置</Button>
                        </div>
                        </div>
                      </Card>

                      {/* 全屏模式下的侧边属性详情面板 */}
                      {isIndividualFullscreen && selectedIndividual && (
                        <div style={{ flex: '0 0 400px', maxHeight: 'calc(100vh - 32px)', overflow: 'auto', minWidth: 0 }}>
                          <Card
                            size="small"
                            title={<span><InfoCircleOutlined /> 个体详情 - <Text type="warning">{shortenUri(selectedIndividual)}</Text></span>}
                            extra={
                              <Button size="small" onClick={() => { setSelectedIndividual(null); setIndividualDetail([]); setIndividualDataProperties([]); setIndividualObjectProperties([]); }}>
                                关闭
                              </Button>
                            }
                          >
                            {individualDetailLoading ? (
                              <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>
                            ) : individualDetail.length === 0 ? (
                              <Empty description="该个体无属性数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                            ) : (
                              <>
                                {/* 数据属性 */}
                                <Card
                                  size="small"
                                  title={<span><DatabaseOutlined /> 数据属性 (Data Properties)</span>}
                                  style={{ borderColor: '#1677ff', marginBottom: 12 }}
                                  styles={{ body: { padding: 0 } }}
                                >
                                  {individualDataProperties.length === 0 ? (
                                    <Empty description="无数据属性" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ padding: 20 }} />
                                  ) : (
                                    <Table
                                      size="small"
                                      bordered
                                      dataSource={individualDataProperties.map((r: any, i: number) => ({
                                        key: i,
                                        property: shortenUri(r.property),
                                        label: r.propertyLabel || '',
                                        value: r.value || '',
                                        propertyIri: r.property,
                                      }))}
                                      columns={[
                                        {
                                          title: '属性', dataIndex: 'property', key: 'property', width: '40%',
                                          render: (v: string, rec: any) => (
                                            <Tooltip title={rec.propertyIri}>
                                              <div><Text strong style={{ fontSize: 11 }}>{v}</Text>
                                              {rec.label && <div><Tag color="cyan" style={{ fontSize: 10, marginTop: 2 }}>{rec.label}</Tag></div>}</div>
                                            </Tooltip>
                                          ),
                                        },
                                        {
                                          title: '属性值', dataIndex: 'value', key: 'value', width: '60%',
                                          render: (v: string) => (
                                            <Tooltip title={v}><Text style={{ fontSize: 11 }}>{v.length > 60 ? v.substring(0, 60) + '...' : v}</Text></Tooltip>
                                          ),
                                        },
                                      ]}
                                      pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50'] }}
                                      scroll={{ y: 250 }}
                                    />
                                  )}
                                </Card>
                                {/* 对象属性 */}
                                <Card
                                  size="small"
                                  title={<span><ShareAltOutlined /> 对象属性 (Object Properties)</span>}
                                  style={{ borderColor: '#52c41a' }}
                                  styles={{ body: { padding: 0 } }}
                                >
                                  {individualObjectProperties.length === 0 ? (
                                    <Empty description="无对象属性" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ padding: 20 }} />
                                  ) : (
                                    <Table
                                      size="small"
                                      bordered
                                      dataSource={individualObjectProperties.map((r: any, i: number) => ({
                                        key: i,
                                        property: shortenUri(r.property),
                                        label: r.propertyLabel || '',
                                        value: shortenUri(r.value),
                                        propertyIri: r.property,
                                        valueIri: r.value,
                                      }))}
                                      columns={[
                                        {
                                          title: '属性', dataIndex: 'property', key: 'property', width: '40%',
                                          render: (v: string, rec: any) => (
                                            <Tooltip title={rec.propertyIri}>
                                              <div><Text strong style={{ fontSize: 11, color: '#52c41a' }}>{v}</Text>
                                              {rec.label && <div><Tag color="cyan" style={{ fontSize: 10, marginTop: 2 }}>{rec.label}</Tag></div>}</div>
                                            </Tooltip>
                                          ),
                                        },
                                        {
                                          title: '关联个体', dataIndex: 'value', key: 'value', width: '60%',
                                          render: (v: string, rec: any) => (
                                            <Tooltip title={rec.valueIri}>
                                              <Text style={{ fontSize: 11, color: '#1677ff', cursor: 'pointer' }}
                                                onClick={() => loadIndividualDetail(rec.valueIri)}>
                                                {v}
                                              </Text>
                                            </Tooltip>
                                          ),
                                        },
                                      ]}
                                      pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50'] }}
                                      scroll={{ y: 250 }}
                                    />
                                  )}
                                </Card>
                              </>
                            )}
                          </Card>
                        </div>
                      )}
                    </div>

                    {/* 非全屏模式下的底部详情表 */}
                    {!isIndividualFullscreen && selectedIndividual && (
                      <Card
                        size="small"
                        style={{ marginTop: 16 }}
                        title={<span><InfoCircleOutlined /> 个体详情 - <Text type="warning">{shortenUri(selectedIndividual)}</Text></span>}
                        extra={
                          <Button size="small" onClick={() => { setSelectedIndividual(null); setIndividualDetail([]); setIndividualDataProperties([]); setIndividualObjectProperties([]); }}>
                            关闭
                          </Button>
                        }
                      >
                        {individualDetailLoading ? (
                          <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>
                        ) : individualDetail.length === 0 ? (
                          <Empty description="该个体无属性数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                        ) : (
                          <Row gutter={16}>
                            {/* 数据属性 */}
                            <Col span={12}>
                              <Card
                                size="small"
                                title={<span><DatabaseOutlined /> 数据属性 (Data Properties)</span>}
                                style={{ borderColor: '#1677ff' }}
                                styles={{ body: { padding: 0 } }}
                              >
                                {individualDataProperties.length === 0 ? (
                                  <Empty description="无数据属性" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ padding: 20 }} />
                                ) : (
                                  <Table
                                    size="small"
                                    bordered
                                    dataSource={individualDataProperties.map((r: any, i: number) => ({
                                      key: i,
                                      property: shortenUri(r.property),
                                      label: r.propertyLabel || '',
                                      value: r.value || '',
                                      propertyIri: r.property,
                                    }))}
                                    columns={[
                                      {
                                        title: '属性', dataIndex: 'property', key: 'property', width: '35%',
                                        render: (v: string, rec: any) => (
                                          <Tooltip title={rec.propertyIri}>
                                            <div><Text strong style={{ fontSize: 11 }}>{v}</Text>
                                            {rec.label && <div><Tag color="cyan" style={{ fontSize: 10, marginTop: 2 }}>{rec.label}</Tag></div>}</div>
                                          </Tooltip>
                                        ),
                                      },
                                      {
                                        title: '属性值', dataIndex: 'value', key: 'value', width: '65%',
                                        render: (v: string) => (
                                          <Tooltip title={v}><Text style={{ fontSize: 11 }}>{v.length > 80 ? v.substring(0, 80) + '...' : v}</Text></Tooltip>
                                        ),
                                      },
                                    ]}
                                    pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'] }}
                                    scroll={{ y: 300 }}
                                  />
                                )}
                              </Card>
                            </Col>
                            {/* 对象属性 */}
                            <Col span={12}>
                              <Card
                                size="small"
                                title={<span><ShareAltOutlined /> 对象属性 (Object Properties)</span>}
                                style={{ borderColor: '#52c41a' }}
                                styles={{ body: { padding: 0 } }}
                              >
                                {individualObjectProperties.length === 0 ? (
                                  <Empty description="无对象属性" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ padding: 20 }} />
                                ) : (
                                  <Table
                                    size="small"
                                    bordered
                                    dataSource={individualObjectProperties.map((r: any, i: number) => ({
                                      key: i,
                                      property: shortenUri(r.property),
                                      label: r.propertyLabel || '',
                                      value: shortenUri(r.value),
                                      propertyIri: r.property,
                                      valueIri: r.value,
                                    }))}
                                    columns={[
                                      {
                                        title: '属性', dataIndex: 'property', key: 'property', width: '35%',
                                        render: (v: string, rec: any) => (
                                          <Tooltip title={rec.propertyIri}>
                                            <div><Text strong style={{ fontSize: 11, color: '#52c41a' }}>{v}</Text>
                                            {rec.label && <div><Tag color="cyan" style={{ fontSize: 10, marginTop: 2 }}>{rec.label}</Tag></div>}</div>
                                          </Tooltip>
                                        ),
                                      },
                                      {
                                        title: '关联个体', dataIndex: 'value', key: 'value', width: '65%',
                                        render: (v: string, rec: any) => (
                                          <Tooltip title={rec.valueIri}>
                                            <Text style={{ fontSize: 11, color: '#1677ff', cursor: 'pointer' }}
                                              onClick={() => loadIndividualDetail(rec.valueIri)}>
                                              {v}
                                            </Text>
                                          </Tooltip>
                                        ),
                                      },
                                    ]}
                                    pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'] }}
                                    scroll={{ y: 300 }}
                                  />
                                )}
                              </Card>
                            </Col>
                          </Row>
                        )}
                      </Card>
                    )}
                  </div>
                </div>
              ),
            },
            {
              key: 'sparql',
              label: <span><CodeOutlined /> SPARQL 查询 / 更新</span>,
              children: (
                <div>
                  <Alert
                    type="info"
                    showIcon
                    message="交互式 SPARQL 查询面板 - 查询/更新均自动限定在当前选中的租户与实例（对应各自 TDB2 命名图），无需手动指定 GRAPH"
                    description="支持 SPARQL 1.1 查询与更新（INSERT DATA / DELETE DATA / DELETE WHERE / DELETE-INSERT WHERE）。更新语句会直接改写当前命名图，执行前务必确认目标 IRI；可将上面的「所有类 / 所有对象属性 / 所有数据属性」查询结果中的 IRI 复制到更新语句里使用。"
                    style={{ marginBottom: 12 }}
                  />

                  <Space wrap style={{ marginBottom: 12 }}>
                    <Text type="secondary" style={{ fontSize: 12 }}>快速模板：</Text>
                    {SPARQL_TEMPLATES.map(t => (
                      <Tag
                        key={t.label}
                        color={t.write ? 'orange' : 'blue'}
                        style={{ cursor: 'pointer' }}
                        onClick={() => setSparqlQuery(t.query)}
                      >
                        {t.write ? '✎ ' : ''}{t.label}
                      </Tag>
                    ))}
                  </Space>

                  <TextArea
                    value={sparqlQuery}
                    onChange={e => setSparqlQuery(e.target.value)}
                    placeholder="输入 SPARQL 查询或更新语句，例如：SELECT * WHERE { ?s ?p ?o } LIMIT 25 / INSERT DATA { <IRI> <IRI> &quot;值&quot; }"
                    style={{
                      fontFamily: 'Consolas, Monaco, "Courier New", monospace',
                      fontSize: 13,
                      marginBottom: 12,
                    }}
                    autoSize={{ minRows: 8, maxRows: 16 }}
                  />

                  <Space style={{ marginBottom: 16 }}>
                    <Button
                      type="primary"
                      icon={<SearchOutlined />}
                      loading={sparqlLoading}
                      onClick={handleRunSparql}
                    >
                      执行
                    </Button>
                    <Button
                      icon={<CopyOutlined />}
                      onClick={() => {
                        copyToClipboard(sparqlQuery).then(() => message.success('已复制'));
                      }}
                    >
                      复制语句
                    </Button>
                    <Button onClick={() => { setSparqlQuery(''); setSparqlResult(null); }}>清空</Button>
                  </Space>

                  {sparqlLoading && (
                    <div style={{ textAlign: 'center', padding: 40 }}><Spin tip="查询中..." /></div>
                  )}

                  {sparqlResult && !sparqlLoading && (
                    <div>
                      {sparqlResult.update ? (
                        sparqlResult.success ? (
                          <Alert
                            type="success"
                            showIcon
                            message="SPARQL 更新执行成功"
                            description={`${sparqlResult.message || ''}（数据已提交，可重新执行查询模板验证结果）`}
                          />
                        ) : (
                          <Alert
                            type="error"
                            showIcon
                            message="SPARQL 更新执行失败"
                            description={sparqlResult.message || sparqlResult.error}
                          />
                        )
                      ) : sparqlResult.error ? (
                        <Alert type="error" showIcon message="查询失败" description={sparqlResult.message || sparqlResult.error} />
                      ) : sparqlResult.variables && sparqlResult.variables.length > 0 ? (
                        <>
                          <Space style={{ marginBottom: 8 }}>
                            <Text type="secondary" style={{ fontSize: 12 }}>
                              返回 {sparqlResult.bindings?.length || 0} 条结果，{sparqlResult.variables.length} 个变量
                            </Text>
                          </Space>
                          <Table
                            size="small"
                            bordered
                            dataSource={(sparqlResult.bindings || []).map((row: any, idx: number) => {
                              const processed: any = { _key: idx };
                              sparqlResult.variables.forEach((v: string) => {
                                processed[v] = row[v] || '';
                              });
                              return processed;
                            })}
                            columns={sparqlResult.variables.map((v: string) => {
                              // 对 classType 列做特殊渲染，标记超类/继承类/中间类/独立类
                              if (v === 'classType') {
                                return {
                                  title: '类类型',
                                  dataIndex: v,
                                  key: v,
                                  width: 120,
                                  render: (val: string) => {
                                    const typeMap: Record<string, { color: string; label: string }> = {
                                      '超类': { color: 'gold', label: '超类 (Top Class)' },
                                      '中间类': { color: 'blue', label: '中间类 (Middle)' },
                                      '继承类': { color: 'green', label: '继承类 (Sub)' },
                                      '独立类': { color: 'default', label: '独立类 (Standalone)' },
                                    };
                                    const info = typeMap[val] || { color: 'default', label: val };
                                    return <Tag color={info.color}>{info.label}</Tag>;
                                  },
                                };
                              }
                              // 对 parentClass 列显示短名称
                              if (v === 'parentClass') {
                                return {
                                  title: '父类',
                                  dataIndex: v,
                                  key: v,
                                  ellipsis: true,
                                  width: 220,
                                  render: (val: string) => val ? (
                                    <Tooltip title={val}><Tag color="orange">{shortenUri(val)}</Tag></Tooltip>
                                  ) : <Text type="secondary">-</Text>,
                                };
                              }
                              // 对 class 列显示可复制的短名称
                              if (v === 'class') {
                                return {
                                  title: '类 IRI',
                                  dataIndex: v,
                                  key: v,
                                  ellipsis: true,
                                  width: 280,
                                  render: (val: string) => (
                                    <Tooltip title={val}>
                                      <Text copyable style={{ fontSize: 12, wordBreak: 'break-all' }}>{shortenUri(val)}</Text>
                                    </Tooltip>
                                  ),
                                };
                              }
                              return {
                                title: v,
                                dataIndex: v,
                                key: v,
                                ellipsis: true,
                                width: 220,
                                render: (val: string) => (
                                  <Tooltip title={val}>
                                    <Text style={{ fontSize: 12, wordBreak: 'break-all' }}>{isIriValue(val) ? shortenUri(val) : val}</Text>
                                  </Tooltip>
                                ),
                              };
                            })}
                            rowKey="_key"
                            scroll={{ x: 'max-content' }}
                            pagination={{ defaultPageSize: 50, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['20', '50', '100', '200'] }}
                          />
                        </>
                      ) : (
                        <Empty description="查询无结果" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                      )}
                    </div>
                  )}
                </div>
              ),
            },
            {
              key: 'rules',
              label: <span><SafetyCertificateOutlined /> 规则浏览</span>,
              children: (
                <div>
                  <Space style={{ marginBottom: 16 }}>
                    <Button icon={<ReloadOutlined />} onClick={loadRulesData} loading={rulesLoading}>刷新规则</Button>
                    <Button icon={<ApartmentOutlined />} onClick={() => setExecDagOpen(true)}>执行依赖图</Button>
                    <Tag color="blue">{rulesData.length} 条业务规则</Tag>
                    <Tag color="purple">{swrlSparqlRules.length} 条 SWRL 规则 (TDB2)</Tag>
                    <Tag color="green">{swrlStats.dbSwrlCount} 条 SWRL 规则 (DB)</Tag>
                  </Space>

                  {rulesLoading ? (
                    <div style={{ textAlign: 'center', padding: 40 }}><Spin tip="加载规则中..." /></div>
                  ) : (
                    <>
                      {/* DB 规则表格 */}
                      <Card
                        title={<span><SafetyCertificateOutlined /> 业务规则列表</span>}
                        size="small"
                        style={{ marginBottom: 16 }}
                      >
                        <Input.Search
                          placeholder="搜索规则名或SWRL表达式..."
                          allowClear
                          size="small"
                          style={{ marginBottom: 8, maxWidth: 400 }}
                          value={rulesSearch}
                          onChange={(e) => setRulesSearch(e.target.value)}
                        />
                        {rulesData.length > 0 ? (
                          <Table
                            size="small"
                            bordered
                            dataSource={rulesData
                              .filter((r: any) => {
                                if (!rulesSearch) return true;
                                const kw = rulesSearch.toLowerCase();
                                return (r.name || '').toLowerCase().includes(kw)
                                  || (r.swrlRule || '').toLowerCase().includes(kw);
                              })
                              .map((r: any, i: number) => ({
                              key: r.id || i,
                              id: r.id || '',
                              name: r.name || '',
                              type: r.type || '',
                              priority: r.priority || '',
                              swrlRule: r.swrlRule || '',
                              involvedClasses: r.involvedClasses || '',
                              involvedDataProperties: r.involvedDataProperties || '',
                              involvedObjectProperties: r.involvedObjectProperties || '',
                              status: r.status || '',
                            }))}
                            columns={[
                              { title: '序号', width: 60,
                                render: (_: any, __: any, idx: number) => idx + 1,
                              },
                              { title: '规则名称', dataIndex: 'name', key: 'name', width: 180,
                                render: (v: string) => <Text strong>{v}</Text>,
                              },
                              { title: '前向推理命中(FC)', key: 'inferred', width: 105, align: 'center' as const,
                                render: (_: any, r: any) => {
                                  // 后端溯源图名按 \p{L}\p{N}_ sanitize（保留中文），前端须用同口径回退匹配；
                                  // 旧实现只做 ASCII 消毒，含特殊字符（冒号/括号/空格/比较符等）的中文规则名会被洗成不同键，FC 命中恒为「-」。
                                  const sanitizeUnicode = (n: string) => (n || '').replace(/[^\p{L}\p{N}_]/gu, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                  const sanitizeAscii = (n: string) => (n || '').replace(/[^a-zA-Z0-9_]/g, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                  const count = inferenceStats[r.name] ?? inferenceStats[sanitizeUnicode(r.name)] ?? inferenceStats[sanitizeAscii(r.name)] ?? null;
                                  if (!inferenceStatsLoaded) return <Text type="secondary" style={{ fontSize: 11 }}>...</Text>;
                                  if (!count) return <Text type="secondary" style={{ fontSize: 11 }}>-</Text>;
                                  return (
                                    <Button type="link" size="small" style={{ fontSize: 11, padding: 0 }}
                                      onClick={(e) => { e.stopPropagation(); handleShowRuleInferred(r.name); }}>
                                      {count} 条
                                    </Button>
                                  );
                                },
                              },
                              { title: '后向推理命中(BC)', key: 'bcHits', width: 105, align: 'center' as const,
                                render: (_: any, r: any) => {
                                  // 后端 BC 命中键按 \p{L}\p{N} sanitize（保留中文），前端同样用 Unicode 属性转义做回退匹配
                                  const sanitizeUnicode = (n: string) => (n || '').replace(/[^\p{L}\p{N}_]/gu, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                  const bcCount = bcRuleHits[r.name] ?? bcRuleHits[sanitizeUnicode(r.name)] ?? null;
                                  return bcCount ? <Tag color="purple" style={{ fontSize: 11 }}>{bcCount}</Tag> : <Text type="secondary" style={{ fontSize: 11 }}>-</Text>;
                                },
                              },
                              { title: 'SWRL 表达式', dataIndex: 'swrlRule', key: 'swrlRule', width: 500,
                                render: (v: string) => v ? (
                                  <Tooltip title={v}>
                                    <Text code style={{ fontSize: 11, wordBreak: 'break-all', whiteSpace: 'pre-wrap' }}>{v.length > 120 ? v.substring(0, 120) + '...' : v}</Text>
                                  </Tooltip>
                                ) : <Text type="secondary">-</Text>,
                              },
                              { title: '涉及的类', dataIndex: 'involvedClasses', key: 'involvedClasses', width: 180,
                                render: (v: any) => {
                                  if (!v) return <Text type="secondary">-</Text>;
                                  const classLabelMap: Record<string, string> = {};
                                  (schemaClasses || []).forEach((cls: any) => {
                                    if (cls.iri && cls.label) classLabelMap[cls.iri] = cls.label;
                                  });
                                  let arr: any[] = [];
                                  if (typeof v === 'string') {
                                    try { arr = JSON.parse(v); } catch { return <Text style={{ fontSize: 11 }}>{v}</Text>; }
                                  } else if (Array.isArray(v)) {
                                    arr = v;
                                  } else {
                                    return <Text style={{ fontSize: 11 }}>{String(v)}</Text>;
                                  }
                                  if (!Array.isArray(arr) || arr.length === 0) return <Text type="secondary">-</Text>;
                                  return <Space size={4} wrap>{arr.map((iri: string) => {
                                    const label = classLabelMap[iri];
                                    return <Tag key={iri} color="blue">{label || shortUri(iri)}</Tag>;
                                  })}</Space>;
                                },
                              },
                              { title: '涉及的数据属性', dataIndex: 'involvedDataProperties', key: 'involvedDataProperties', width: 180,
                                render: (v: any) => {
                                  const arr = parseInvolvedList(v);
                                  if (arr.length === 0) return <Text type="secondary">-</Text>;
                                  return <Space size={4} wrap>{arr.map((name: string, i: number) => <Tag key={i} color="cyan">{name}</Tag>)}</Space>;
                                },
                              },
                              { title: '涉及的对象属性(关系)', dataIndex: 'involvedObjectProperties', key: 'involvedObjectProperties', width: 180,
                                render: (v: any) => {
                                  const arr = parseInvolvedList(v);
                                  if (arr.length === 0) return <Text type="secondary">-</Text>;
                                  return <Space size={4} wrap>{arr.map((name: string, i: number) => <Tag key={i} color="orange">{name}</Tag>)}</Space>;
                                },
                              },
                              { title: '操作', key: 'action', width: 90, fixed: 'right' as const,
                                render: (_: any, record: any) => (
                                  <Popconfirm
                                    title={`确认删除业务规则「${record.name}」？`}
                                    description="仅删除规则定义，TDB2 中已写入的规则与推断结果不受影响。"
                                    okText="删除" cancelText="取消"
                                    onConfirm={() => handleDeleteBusinessRule(record.id, record.name)}
                                  >
                                    <Button type="link" size="small" danger icon={<DeleteOutlined />} disabled={!record.id}>删除</Button>
                                  </Popconfirm>
                                ),
                              },
                            ]}
                            pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50'] }}
                            scroll={{ x: 'max-content' }}
                          />
                        ) : (
                          <Empty description="暂无业务规则" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                        )}
                      </Card>

                      {/* TDB2 中的 SWRL 规则 */}
                      <Card
                        title={<span><CodeOutlined /> TDB2 中的 SWRL 规则 (SPARQL 查询)</span>}
                        size="small"
                        style={{ marginBottom: 16 }}
                      >
                        <Input.Search
                          placeholder="搜索规则名、IRI 或 SWRL 表达式..."
                          allowClear
                          size="small"
                          style={{ marginBottom: 8, maxWidth: 400 }}
                          value={swrlSearch}
                          onChange={(e) => setSwrlSearch(e.target.value)}
                        />
                        {swrlSparqlRules.length > 0 ? (
                          <Table
                            size="small"
                            bordered
                            dataSource={swrlSparqlRules.map((r: any, i: number) => {
                              const label = r.ruleName || r.label || '';
                              // Match DB rule by name (sanitized) or rule IRI
                              const sanitize = (n: string) => n.replace(/[^a-zA-Z0-9一-鿿]/g, '').trim();
                              const ruleIriSuffix = (r.rule || '').split('#').pop() || (r.rule || '').split('/').pop() || '';
                              const dbRule = rulesData.find((db: any) =>
                                db.name === label ||
                                sanitize(db.name || '') === sanitize(label) ||
                                db.name === ruleIriSuffix
                              );
                              // bodyExpr/headExpr from SPARQL are UNRELIABLE on TDB2 (rdf:rest*/rdf:first bug causes cross-rule contamination)
                              const swrlExpr = dbRule?.swrlRule || r.swrlComment || '';
                              // Data / object properties from DB rule
                              const dataPropNames = parseInvolvedList(dbRule?.involvedDataProperties);
                              const objPropNames = parseInvolvedList(dbRule?.involvedObjectProperties);
                              const { classNames, classIris } = extractInvolvedClasses(dbRule?.involvedClasses, schemaClasses);
                              return { key: i, rule: r.rule || '', label, swrlExpr, classNames, classIris, dataPropNames, objPropNames };
                            }).filter((row: any) => {
                              if (!swrlSearch) return true;
                              const kw = swrlSearch.toLowerCase();
                              return (row.label || '').toLowerCase().includes(kw)
                                || (row.rule || '').toLowerCase().includes(kw)
                                || (row.swrlExpr || '').toLowerCase().includes(kw)
                                || (row.classNames || []).some((c: string) => (c || '').toLowerCase().includes(kw))
                                || (row.classIris || []).some((c: string) => (c || '').toLowerCase().includes(kw))
                                || (row.dataPropNames || []).some((p: string) => (p || '').toLowerCase().includes(kw))
                                || (row.objPropNames || []).some((p: string) => (p || '').toLowerCase().includes(kw));
                            })}
                            columns={[
                              { title: '序号', width: 50, render: (_: any, __: any, idx: number) => idx + 1 },
                              { title: '规则名称', dataIndex: 'label', width: 180,
                                render: (v: string, record: any) => {
                                  const ruleIri = record.rule || '';
                                  const display = v || ruleIri.split('#').pop() || ruleIri.split('/').pop() || '(未命名)';
                                  return <Tooltip title={ruleIri}><Text strong>{display}</Text></Tooltip>;
                                },
                              },
                              { title: '前向推理命中(FC)', key: 'inferred', width: 105, align: 'center' as const,
                                render: (_: any, record: any) => {
                                  const label = record.label || '';
                                  const sanitizeUnicode = (n: string) => (n || '').replace(/[^\p{L}\p{N}_]/gu, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                  const sanitizeAscii = (n: string) => (n || '').replace(/[^a-zA-Z0-9_]/g, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                  const count = inferenceStats[label] ?? inferenceStats[sanitizeUnicode(label)] ?? inferenceStats[sanitizeAscii(label)] ?? null;
                                  if (!inferenceStatsLoaded) return <Text type="secondary" style={{ fontSize: 11 }}>...</Text>;
                                  if (!count) return <Text type="secondary" style={{ fontSize: 11 }}>-</Text>;
                                  return <Button type="link" size="small" style={{ fontSize: 11, padding: 0 }}
                                    onClick={(e) => { e.stopPropagation(); handleShowRuleInferred(label); }}>{count} 条</Button>;
                                },
                              },
                              { title: '后向推理命中(BC)', key: 'bcHits', width: 105, align: 'center' as const,
                                render: (_: any, record: any) => {
                                  const label = record.label || '';
                                  const sanitizeUnicode = (n: string) => (n || '').replace(/[^\p{L}\p{N}_]/gu, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
                                  const bcCount = bcRuleHits[label] ?? bcRuleHits[sanitizeUnicode(label)] ?? null;
                                  return bcCount ? <Tag color="purple" style={{ fontSize: 11 }}>{bcCount}</Tag> : <Text type="secondary" style={{ fontSize: 11 }}>-</Text>;
                                },
                              },
                              { title: '规则 IRI', dataIndex: 'rule', width: 140, ellipsis: true,
                                render: (v: string) => <Tooltip title={v}><Text copyable style={{ fontSize: 11 }}>{shortenUri(v)}</Text></Tooltip>,
                              },
                              { title: 'SWRL 表达式', dataIndex: 'swrlExpr', width: 500,
                                render: (v: string) => v ? <Tooltip title={v}><Text style={{ fontSize: 12 }}>{v}</Text></Tooltip> : <Text type="secondary">-</Text>,
                              },
                              { title: '涉及的类', dataIndex: 'classNames', width: 180,
                                render: (v: string[]) => v && v.length > 0 ? <Space size={4} wrap>{v.map((c: string, i: number) => <Tag key={i} color="blue">{c}</Tag>)}</Space> : <Text type="secondary">-</Text>,
                              },
                              { title: '涉及的数据属性', dataIndex: 'dataPropNames', width: 200,
                                render: (v: string[]) => v && v.length > 0 ? <Space size={4} wrap>{v.map((p: string, i: number) => <Tag key={i} color="cyan">{p}</Tag>)}</Space> : <Text type="secondary">-</Text>,
                              },
                              { title: '涉及的对象属性(关系)', dataIndex: 'objPropNames', width: 200,
                                render: (v: string[]) => v && v.length > 0 ? <Space size={4} wrap>{v.map((p: string, i: number) => <Tag key={i} color="orange">{p}</Tag>)}</Space> : <Text type="secondary">-</Text>,
                              },
                              { title: '操作', key: 'action', width: 90, fixed: 'right' as const,
                                render: (_: any, record: any) => (
                                  <Button type="link" size="small" danger icon={<DeleteOutlined />} disabled={!record.rule}
                                    onClick={() => { setSwrlDeleteTarget({ ruleIri: record.rule, label: record.label }); setSwrlDeleteRemoveInferred(true); }}>
                                    删除
                                  </Button>
                                ),
                              },
                            ]}
                            scroll={{ x: 'max-content' }}
                            pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'] }}
                          />
                        ) : (
                          <Empty description="TDB2 中暂无 SWRL 规则声明 (swrl:Imp)" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                        )}
                      </Card>

                    </>
                  )}
                </div>
              ),
            },
            {
              key: 'instances',
              label: <span><TableOutlined /> 实例数据浏览</span>,
              children: (
                <div>
                  {/* 按类统计实例数量 */}
                  <Card
                    title={<span><ApartmentOutlined /> 按类统计实例数量</span>}
                    size="small"
                    extra={<Button size="small" icon={<ReloadOutlined />} onClick={() => loadMetadata(true)} loading={metadataLoading}>刷新</Button>}
                    style={{ marginBottom: 16 }}
                  >
                    {classStats.length > 0 ? (
                      <Table
                        size="small"
                        bordered
                        dataSource={classStats.map((r: any, i: number) => ({
                          key: i,
                          className: shortenUri(r.type),
                          label: r.label || '',
                          count: Number(r.count),
                          iri: r.type,
                        }))}
                        columns={[
                          {
                            title: '序号', width: 60,
                            render: (_: any, __: any, idx: number) => idx + 1,
                          },
                          {
                            title: '类名称', dataIndex: 'className', key: 'className',
                            render: (v: string) => <Text strong>{v}</Text>,
                          },
                          {
                            title: '中文标签', dataIndex: 'label', key: 'label', width: 160,
                            render: (v: string) => v ? <Tag color="blue">{v}</Tag> : <Text type="secondary">-</Text>,
                          },
                          {
                            title: '实例数量', dataIndex: 'count', key: 'count',
                            width: 120, sorter: (a: any, b: any) => a.count - b.count,
                            render: (v: number) => <Text strong style={{ color: '#1677ff' }}>{v}</Text>,
                          },
                          {
                            title: '类 IRI', dataIndex: 'iri',
                            ellipsis: true,
                            render: (v: string) => <Tooltip title={v}><Text type="secondary" style={{ fontSize: 11 }}>{shortenUri(v)}</Text></Tooltip>,
                          },
                        ]}
                        pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 个类`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50'] }}
                        onRow={(record) => ({
                          style: { cursor: 'pointer' },
                          onClick: () => loadInstancesForClass(record.iri),
                        })}
                        rowClassName={(record) => record.iri === selectedClass ? 'ant-table-row-selected' : ''}
                      />
                    ) : (
                      <Empty
                        description={classStatsBackfilling ? '按类统计正在后台回填，完成后将自动展示' : '暂无实例统计数据'}
                        image={Empty.PRESENTED_IMAGE_SIMPLE}
                      />
                    )}
                  </Card>

                  {/* 选中类的详细实例数据 */}
                  {selectedClass ? (
                    <Card
                      title={<span><TableOutlined /> 实例详情 - {shortenUri(selectedClass)}</span>}
                      size="small"
                      extra={
                        <Button size="small" onClick={() => { setSelectedClass(''); setInstanceData([]); setInstanceColumns([]); }}>
                          关闭
                        </Button>
                      }
                    >
                      {instanceLoading ? (
                        <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>
                      ) : instanceData.length > 0 ? (
                        <Table
                          size="small"
                          bordered
                          dataSource={instanceData}
                          columns={instanceColumns}
                          pagination={{ defaultPageSize: 20, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'] }}
                          scroll={{ x: 'max-content', y: 500 }}
                          title={() => (
                            <Space>
                              <Text strong>{shortenUri(selectedClass)}</Text>
                              <Tag color="blue">{instanceData.length} 条实例</Tag>
                            </Space>
                          )}
                        />
                      ) : (
                        <Empty description="该类暂无实例数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                      )}
                    </Card>
                  ) : null}
                </div>
              ),
            },
          ]}
        />
            </>
      )}
        </div>
      </div>
      {/* SWRL 推断溯源 Modal */}
      <Modal
        title={`规则推断结果 — ${inferModalRule}`}
        open={inferModalOpen}
        onCancel={() => setInferModalOpen(false)}
        footer={null}
        width={700}
      >
        {inferModalLoading ? <Spin tip="加载中..." /> : (
          <div>
            <Text type="secondary" style={{ marginBottom: 8, display: 'block' }}>
              共 {inferModalTriples.length} 条推断三元组
            </Text>
            {inferModalTriples.length > 0 ? (
              <Table
                size="small"
                dataSource={inferModalTriples.map((t, i) => ({ ...t, key: i }))}
                columns={[
                  { title: 'Subject', dataIndex: 'subject', key: 'subject', ellipsis: true,
                    render: (v: string) => {
                      const short = shortUri(v);
                      try { return <Tooltip title={v}><Text style={{ fontSize: 11 }} ellipsis>{decodeURIComponent(short)}</Text></Tooltip>; } catch { return <Tooltip title={v}><Text style={{ fontSize: 11 }} ellipsis>{short}</Text></Tooltip>; }
                    }},
                  { title: 'Predicate', dataIndex: 'predicate', key: 'predicate', ellipsis: true,
                    render: (v: string) => <Tooltip title={v}><Text style={{ fontSize: 11 }} ellipsis>{shortUri(v)}</Text></Tooltip> },
                  { title: 'Object', dataIndex: 'object', key: 'object', ellipsis: true,
                    render: (v: string) => {
                      const clean = (v || '').replace(/\^\^.*$/, '');
                      const display = isIriValue(clean) ? shortUri(clean) : clean;
                      try { return <Tooltip title={v}><Text style={{ fontSize: 11 }} ellipsis>{decodeURIComponent(display)}</Text></Tooltip>; } catch { return <Tooltip title={v}><Text style={{ fontSize: 11 }} ellipsis>{display}</Text></Tooltip>; }
                    }},
                ]}
                scroll={{ x: 'max-content' }}
                pagination={{ defaultPageSize: 20, size: 'small', showTotal: (t: any) => `共 ${t} 条` }}
              />
            ) : (
              <Alert type="info" message="该规则未产出推断三元组（请先执行实例化 Step5）" />
            )}
          </div>
        )}
      </Modal>

      {/* SWRL 执行依赖图（规则浏览 tab，节点按命中与否着色） */}
      <SwrlDependencyGraph
        ontologyId={businessOntologyId}
        open={execDagOpen}
        onClose={() => setExecDagOpen(false)}
        execution={swrlExecStats}
        onSelectRule={(node) => {
          setExecDagOpen(false);
          void handleShowRuleInferred(node.label);
        }}
      />

      {/* 删除 SWRL 规则（选择是否同时清除推导结果） */}
      <Modal
        title="删除 SWRL 规则"
        open={!!swrlDeleteTarget}
        onCancel={() => setSwrlDeleteTarget(null)}
        onOk={handleDeleteSwrlRule}
        okText="确认删除"
        cancelText="取消"
        okButtonProps={{ danger: true }}
        confirmLoading={swrlDeleting}
      >
        <p style={{ marginBottom: 12 }}>
          确认删除规则「<Text strong>{swrlDeleteTarget?.label || swrlDeleteTarget?.ruleIri}</Text>」？
        </p>
        <Radio.Group
          value={swrlDeleteRemoveInferred}
          onChange={(e) => setSwrlDeleteRemoveInferred(e.target.value)}
        >
          <Space direction="vertical">
            <Radio value={true}>删除规则定义，并清除该规则推导出的结果（推荐）</Radio>
            <Radio value={false}>仅删除规则定义，保留已推导出的结果</Radio>
          </Space>
        </Radio.Group>
      </Modal>
    </div>
  );
}
