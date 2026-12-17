import { useState, useEffect, useCallback, useMemo, useRef } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Typography,
  Button,
  Space,
  Modal,
  message,
  notification,
  Card,
  Tag,
  Select,
  TreeSelect,
  Input,
  Empty,
  Tooltip,
  Alert,
  Spin,
  Popconfirm,
  Descriptions,
  Tabs,
  Steps,
  Divider,
  Table,
  Form,
  Row,
  Col,
  Upload,
  Collapse,
  Statistic,
  List,
  Checkbox,
  Segmented,
  Slider,
  Pagination,
} from 'antd';
import {
  ApartmentOutlined,
  ThunderboltOutlined,
  CopyOutlined,
  DeleteOutlined,
  CodeOutlined,
  EditOutlined,
  FileTextOutlined,
  RightOutlined,
  HistoryOutlined,
  ExportOutlined,
  UnorderedListOutlined,
  PauseCircleOutlined,
  RedoOutlined,
  SaveOutlined,
  CheckCircleOutlined,
  CloseCircleOutlined,
  WarningOutlined,
  SafetyCertificateOutlined,
  ApiOutlined,
  DownloadOutlined,
  NodeIndexOutlined,
  LinkOutlined,
  PlusOutlined,
  MinusOutlined,
  UploadOutlined,
  ExperimentOutlined,
  TableOutlined,
  ArrowRightOutlined,
  ToolOutlined,
  DatabaseOutlined,
  UserOutlined,
  BlockOutlined,
  FileMarkdownOutlined,
  FullscreenOutlined,
  FullscreenExitOutlined,
  DiffOutlined,
  InfoCircleOutlined,
} from '@ant-design/icons';
import type { OntologyExtractionResult, ModelProvider } from '@/types';
import { DATA_TYPE_OPTIONS } from '@/types';
import { getProviderList } from '@/api/model';
import { firstChatModelKey, isEmbeddingModel } from '@/utils/model';
import { listAllCompletedFiles, uploadFile } from '@/api/fileUpload';
import type { FileUploadRecord } from '@/api/fileUpload';
import {
  importFromMarkdownStream,
  getTtlContent,
  updateTtlContent,
  renameOntologyVersion,
  regenerateTtl,
  deleteOntology,
  batchDeleteOntologies,
  getAllOntologyVersions,
  saveOntologyVersion,
  importTtlFile,
  getObjectTypes,
  getLinkTypes,
  createObjectType,
  updateObjectType,
  deleteObjectType,
  createLinkType,
  updateLinkType,
  deleteLinkType,
  updateObjectPosition,
  validateOntology,
  autoFixOntology,
  hermitReason,
  pelletReason,
  executeSparqlQuery,
  getRulesByOntology,
  syncSwrlRules,
  syncRulesToTtl,
  getIndividuals,
  createRule,
  updateRule,
  deleteRule,
  activateRule,
  deactivateRule,
  fetchDefaultOntologyExtractionPrompt,
} from '@/api/ontology';
import { getDomainSummaries, getLatestRelationshipsSummary, getNotebookContext } from '@/api/tableRelationship';
import { copyToClipboard } from '@/utils/clipboard';
import { cropCanvasToAspect } from '@/utils/cropCanvasToAspect';
import { prepareGraphHighResExport } from '@/utils/prepareGraphHighResExport';

const { Title, Text } = Typography;

/** 从完整URI / 前缀名 / 尖括号形式中提取纯本地名 */
const extractLocalName = (iri: string | undefined | null): string => {
  if (!iri) return '';
  let cleaned = iri.replace(/^<\s*|\s*>$/g, '').trim();
  cleaned = cleaned.replace(/^[^:]*:/, '');
  const hashIdx = cleaned.lastIndexOf('#');
  const slashIdx = cleaned.lastIndexOf('/');
  const startIdx = Math.max(hashIdx, slashIdx);
  return startIdx >= 0 ? cleaned.substring(startIdx + 1) : cleaned;
};

/** 比较两个 IRI 是否指向同一实体（容忍命名空间前缀差异） */
const iriMatches = (iriA: string | undefined | null, iriB: string | undefined | null): boolean => {
  if (!iriA || !iriB) return false;
  if (iriA === iriB) return true;
  const localA = extractLocalName(iriA);
  const localB = extractLocalName(iriB);
  return localA !== '' && localA === localB;
};

interface OntologyVersion {
  id: string;
  version: string;
  versionName: string;
  name: string;
  description: string;
  status: string;
  classCount: number;
  propertyCount: number;
  ttlPath: string | null;
  instantiated: boolean;
  createdAt: string;
  updatedAt: string;
  current: boolean;
  ruleCount?: number;
  individualCount?: number;
  objectPropertyCount?: number;
  dataPropertyCount?: number;
  sourceMdFileName?: string;
  sourceMdFileId?: string;
  sourceModelName?: string;
  mergeSource?: string;
  ttlGeneratedAt?: string;
  domainId?: string;
  domainName?: string;
}

// ===== 增量更新：新提取结果 ∪ 基准版本内容 =====

interface MergeStat {
  added: number;      // 新增
  updated: number;    // 更新（同 IRI 内容有变化）
  unchanged: number;  // 一致（同 IRI 内容未变）
  kept: number;       // 旧版本独有、本次保留
}

interface MergeChange {
  action: '新增' | '更新';
  name: string;
}

interface MergeSummary {
  baseLabel: string;
  incomingLabel: string;
  /** 增量版本中不可执行、已回退保留基线版本的规则名 */
  ruleFallbacks: string[];
  classes: MergeStat;
  objectProperties: MergeStat;
  dataProperties: MergeStat;
  rules: MergeStat;
  individuals: MergeStat;
  changes: MergeChange[];
}

const emptyMergeStat = (): MergeStat => ({ added: 0, updated: 0, unchanged: 0, kept: 0 });

/** 合并键：按本地名归一，容忍 :A / ns#A / <ns#A> 等写法差异 */
const mergeKeyOf = (iri: unknown): string => extractLocalName(String(iri ?? '')).toLowerCase();

const parseJsonArraySafe = (v: unknown): any[] => {
  if (Array.isArray(v)) return v;
  if (typeof v === 'string' && v.trim()) {
    try {
      const arr = JSON.parse(v);
      return Array.isArray(arr) ? arr : [];
    } catch {
      return [];
    }
  }
  return [];
};

const mergeDisplayName = (item: any): string =>
  String(item?.label || item?.name || item?.iri || '').replace(/^:/, '');

/** 数据属性展示名带上所属类，避免同名属性（不同 domain）在对比列表里看起来重复 */
const dataPropDisplayName = (p: any): string => {
  const name = mergeDisplayName(p);
  const dom = domainDisplayName(p?.domain);
  return dom ? `${name} · ${dom}` : name;
};

/**
 * 生成 TTL 时只接受 :Local / 带前缀名 / <IRI>：
 * - 裸 HTTP IRI → 用 <> 包裹，避免拼进 TTL 变成非法语句；
 * - 裸本地名 → 补默认前缀 :；
 * - owl:unionOf 等类表达式原样交给后端处理。
 */
const normalizeIriRef = (v: unknown): string | undefined => {
  const s = String(v ?? '').trim();
  if (!s) return undefined;
  const bare = s.startsWith('<') && s.endsWith('>') ? s.slice(1, -1).trim() : s;
  // ★ 已知本体命名空间统一还原为前缀形式：DB 经 TTL 同步后会存完整 URI，
  //   而 SWRL 规则、对齐校验器都按 :Name / prop:Name 比对，必须保持一致。
  if (/^https?:\/\/ontomind\.org\/ontology#/i.test(bare)) {
    return ':' + bare.replace(/^https?:\/\/ontomind\.org\/ontology#/i, '');
  }
  if (/^https?:\/\/data2ontology\.local\/vocab\//i.test(bare)) {
    return 'prop:' + bare.replace(/^https?:\/\/data2ontology\.local\/vocab\//i, '');
  }
  if (/^https?:\/\/data2ontology\.local\/ontology\//i.test(bare)) {
    return ':' + bare.replace(/^https?:\/\/data2ontology\.local\/ontology\//i, '');
  }
  if (/^https?:\/\//i.test(bare)) return `<${bare}>`;
  if (/^\[/.test(s) || /\bowl:(unionOf|intersectionOf|oneOf|complementOf)\b/.test(s)) return s;
  // 用去括号后的 bare 判断前缀，兼容 DB 中可能残留的 <:Name> 写法
  if (bare.startsWith(':') || /^[A-Za-z_][\w.-]*:/.test(bare)) return bare;
  return ':' + bare;
};

const XSD_LOCAL_TYPES = new Set([
  'string', 'boolean', 'decimal', 'integer', 'int', 'long', 'short', 'byte',
  'double', 'float', 'date', 'dateTime', 'time', 'duration', 'anyURI',
  'nonNegativeInteger', 'positiveInteger', 'negativeInteger', 'nonPositiveInteger',
  'unsignedInt', 'unsignedLong', 'unsignedShort', 'unsignedByte',
  'gYear', 'gYearMonth', 'gMonth', 'gMonthDay', 'gDay',
]);

/**
 * 数据属性 range 规范化（同时用于生成与对比口径统一）：
 * - XSD 完整 IRI / 裸类型名 / xsd: 前缀 → 统一为 xsd:local；
 * - 其他完整 IRI → <> 包裹；其他前缀原样。
 */
const normalizeDataRange = (v: unknown): string | undefined => {
  const s = String(v ?? '').trim();
  if (!s) return undefined;
  const xsdFull = s.match(/^<*\s*https?:\/\/www\.w3\.org\/2001\/XMLSchema#([^>\s]+)\s*>?$/i);
  if (xsdFull) return `xsd:${xsdFull[1]}`;
  if (s.startsWith('<') && s.endsWith('>')) return s;
  if (/^https?:\/\//i.test(s)) return `<${s}>`;
  if (/^xsd:/i.test(s)) return `xsd:${s.slice(4)}`;
  if (/^[A-Za-z_][\w.-]*:/.test(s)) return s;
  if (/^\[/.test(s) || /\bowl:(unionOf|intersectionOf|oneOf|complementOf)\b/.test(s)) return s;
  return XSD_LOCAL_TYPES.has(s) ? `xsd:${s}` : ':' + s;
};

/**
 * 类表达式归一（用于合并键）：owl:unionOf/intersectionOf 成员按本地名排序，
 * 避免成员顺序不同（:TotalScore :AverageScore vs :AverageScore :TotalScore）被误判为不同项。
 */
const domainKeyOf = (v: unknown): string => {
  const s = String(v ?? '').trim();
  const m = s.match(/owl:(?:unionOf|intersectionOf)\s*\(([^)]*)\)/);
  if (m) {
    const members = m[1].split(/[\s,]+/).map(x => x.trim()).filter(Boolean).map(mergeKeyOf).filter(Boolean).sort();
    return `set:${members.join('|')}`;
  }
  return mergeKeyOf(s);
};

/** 类表达式展示名：union/intersection 成员用 / 连接 */
const domainDisplayName = (v: unknown): string => {
  const s = String(v ?? '').trim();
  if (!s) return '';
  const m = s.match(/owl:(?:unionOf|intersectionOf)\s*\(([^)]*)\)/);
  const members = m ? m[1].split(/[\s,]+/).map(x => x.trim()).filter(Boolean) : [s];
  return members.map(x => extractLocalName(x)).filter(Boolean).join('/');
};

/** 按顶层分隔符切分（忽略括号内的分隔符），用于拆分 SWRL body 原子 */
const splitTopLevel = (s: string, sep: string): string[] => {
  const out: string[] = [];
  let depth = 0;
  let quote: string | null = null;
  let cur = '';
  for (const ch of s) {
    if (quote) {
      cur += ch;
      if (ch === quote) quote = null;
      continue;
    }
    if (ch === '"' || ch === "'") { quote = ch; cur += ch; continue; }
    if (ch === '(') depth++;
    else if (ch === ')') depth--;
    if (ch === sep && depth === 0) {
      if (cur.trim()) out.push(cur.trim());
      cur = '';
      continue;
    }
    cur += ch;
  }
  if (cur.trim()) out.push(cur.trim());
  return out;
};

/**
 * SWRL 表达式语义规范化（仅用于「是否更新」判定）：
 * - 箭头/var: 前缀统一、变量按首次出现重命名；
 * - 压缩空白与括号逗号；
 * - body 原子排序（合取顺序不影响语义）。
 */
const normalizeSwrlExpr = (v: unknown): string => {
  let s = String(v ?? '').trim();
  if (!s) return '';
  s = s.replace(/→|=>/g, '->').replace(/\bvar:/g, '?');
  const varMap = new Map<string, string>();
  s = s.replace(/\?([A-Za-z_]\w*)/g, (_m, name: string) => {
    if (!varMap.has(name)) varMap.set(name, `v${varMap.size + 1}`);
    return `?${varMap.get(name)}`;
  });
  s = s.replace(/\s+/g, ' ').replace(/\s*([(),])\s*/g, '$1').trim();
  const arrow = s.indexOf('->');
  if (arrow < 0) return s;
  const bodyAtoms = splitTopLevel(s.slice(0, arrow), '^').sort();
  return `${bodyAtoms.join('^')}->${s.slice(arrow + 2).trim()}`;
};

/** 过滤无法安全重建的 SWRL 表达式（元数据桩/无 head/括号不平衡），交由后端生成合法桩 */
const sanitizeSwrlRuleText = (v: unknown): string | undefined => {
  const s = String(v ?? '').trim();
  if (!s) return undefined;
  if (/^\[待编写/.test(s)) return undefined;
  if (!/(->|→|=>)/.test(s)) return undefined;
  let depth = 0;
  for (const ch of s) {
    if (ch === '(') depth++;
    else if (ch === ')') { depth--; if (depth < 0) return undefined; }
  }
  return depth === 0 ? s : undefined;
};

/** range 为 XSD 的 LinkType 属于数据属性（与后端统计口径一致） */
const isXsdRange = (v: unknown): boolean =>
  /xsd:|XMLSchema#/i.test(String(v ?? '').trim());

/**
 * 按业务键合并两个集合：
 * - 新结果有、旧版本无 → 新增
 * - 两边都有：内容不同 → 以新结果为准（更新）；内容相同 → 一致
 * - 旧版本独有 → 保留
 * 返回值保持「旧版本在前、新增在后」的顺序，便于生成稳定 TTL。
 */
function mergeByKey<T extends Record<string, any>>(
  oldItems: T[],
  newItems: T[],
  keyOf: (item: T) => string,
  signatureOf: (item: T) => string,
  displayOf: (item: T) => string,
): { items: T[]; stat: MergeStat; changes: MergeChange[] } {
  const stat = emptyMergeStat();
  const changes: MergeChange[] = [];
  const map = new Map<string, { item: T; fromNew: boolean }>();

  oldItems.forEach(item => {
    const key = keyOf(item);
    if (key) map.set(key, { item, fromNew: false });
  });

  newItems.forEach(item => {
    const key = keyOf(item);
    if (!key) return;
    const existing = map.get(key);
    if (!existing) {
      stat.added++;
      map.set(key, { item, fromNew: true });
      changes.push({ action: '新增', name: displayOf(item) });
    } else if (signatureOf(existing.item) !== signatureOf(item)) {
      stat.updated++;
      map.set(key, { item, fromNew: true });
      changes.push({ action: '更新', name: displayOf(item) });
    } else {
      stat.unchanged++;
      map.set(key, { item, fromNew: true });
    }
  });

  map.forEach(v => { if (!v.fromNew) stat.kept++; });
  return { items: [...map.values()].map(v => v.item), stat, changes };
}

/** 基准版本 DB 记录（对象类型/关联类型/规则）→ 与提取结果一致的合并输入结构 */
function baseVersionMergeInput(oldClasses: any[], oldLinks: any[], oldRules: any[]) {
  const classes = oldClasses
    .map(c => {
      const iri = normalizeIriRef(c?.iri);
      if (!iri) return null;
      return {
        iri,
        label: c.label || extractLocalName(c.iri),
        parentIri: normalizeIriRef(c.parentIri),
        description: c.description || undefined,
      };
    })
    .filter((c): c is NonNullable<typeof c> => c != null);

  const dataProperties: any[] = [];
  const dataPropSeen = new Set<string>();
  const pushDataProp = (p: any) => {
    const iri = normalizeIriRef(p?.iri);
    if (!iri) return;
    const item = {
      iri,
      label: p.label || extractLocalName(iri),
      // range 可能是裸类型名或完整 XSD IRI，统一规范化避免拼进 TTL 变成非法语句
      range: normalizeDataRange(p.range) || 'xsd:string',
      description: p.description || '',
      domain: normalizeIriRef(p.domain) || '',
    };
    const key = `${mergeKeyOf(item.iri)}|${domainKeyOf(item.domain)}`;
    if (dataPropSeen.has(key)) return;
    dataPropSeen.add(key);
    dataProperties.push(item);
  };
  // 数据属性来源①：ObjectType.propertiesJson
  oldClasses.forEach(c => {
    parseJsonArraySafe(c.propertiesJson).forEach((p: any) => pushDataProp({ ...p, domain: p?.domain || c.iri }));
  });

  const objectProperties: any[] = [];
  oldLinks.forEach(l => {
    const iri = normalizeIriRef(l?.iri);
    if (!iri) return;
    if (isXsdRange(l.targetType)) {
      // 来源②：range 为 XSD 的 LinkType 也是数据属性
      pushDataProp({
        iri,
        label: l.label,
        range: l.targetType,
        description: l.description,
        domain: l.sourceType,
      });
      return;
    }
    const domain = normalizeIriRef(l.sourceType);
    const range = normalizeIriRef(l.targetType);
    objectProperties.push({
      iri,
      label: l.label || extractLocalName(iri),
      domain,
      range,
      sourceType: domain,
      targetType: range,
      description: l.description || undefined,
      propertyChain: l.propertyChain || undefined,
    });
  });

  const rules = oldRules
    .filter(r => r?.name || r?.swrlRule)
    .map(r => ({
      name: r.name,
      description: r.description || undefined,
      type: r.type || 'SWRL',
      priority: r.priority || 'MEDIUM',
      status: r.status || 'DRAFT',
      confidence: typeof r.confidence === 'number' ? r.confidence : 1,
      swrlRule: sanitizeSwrlRuleText(r.swrlRule),
      conditionJson: r.conditionJson || undefined,
      involvedClasses: parseJsonArraySafe(r.involvedClasses),
      involvedDataProperties: parseJsonArraySafe(r.involvedDataProperties),
      source: r.source || undefined,
    }));

  return { classes, objectProperties, dataProperties, rules };
}

/**
 * 从基准版本 TTL 中提取无法由结构化字段表达、需要原样保留的完整公理语句
 * （类/属性对齐桥接、hasKey、属性链、inverseOf、disjointWith 等）。
 * 仅收完整单行语句，避免把多行声明的续行截成非法 Turtle。
 */
const CARRIED_AXIOM_PATTERN = /(owl:equivalentClass|owl:equivalentProperty|owl:hasKey|owl:propertyChainAxiom|owl:inverseOf|owl:disjointWith|owl:AllDisjointClasses|owl:complementOf)/;
// 重建后的 TTL 只会声明标准前缀；带入含自定义前缀的语句会变成非法 Turtle
// 仅允许重建 TTL 会声明的前缀（: / prop / rdf / rdfs / owl / xsd / swrl / swrlb）与完整 IRI
const CARRIED_AXIOM_PREFIXES = new Set(['', 'prop', 'owl', 'rdf', 'rdfs', 'xsd', 'swrl', 'swrlb', 'http', 'https']);
function extractCarriedAxioms(ttl: string): string[] {
  if (!ttl) return [];
  const out: string[] = [];
  for (const raw of ttl.split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith('#') || line.startsWith('@')) continue;
    if (!CARRIED_AXIOM_PATTERN.test(line)) continue;
    if (!line.endsWith('.')) continue;                    // 只保留完整单行语句
    if (/^[;,]/.test(line)) continue;                     // 续行
    const tokens = line.split(/\s+/);
    if (tokens.length < 3) continue;                      // 缺主语/谓语/宾语
    if (/^(owl|rdf|rdfs|xsd):/.test(tokens[0])) continue; // 以谓语开头的续行
    const prefixes = [...line.matchAll(/([A-Za-z][\w.-]*|):/g)].map(m => m[1]);
    if (prefixes.some(p => !CARRIED_AXIOM_PREFIXES.has(p))) continue;
    out.push(line);
  }
  return [...new Set(out)];
}

const mergeStatText = (s: MergeStat) => `新增 ${s.added} · 更新 ${s.updated} · 一致 ${s.unchanged} · 保留旧版 ${s.kept}`;

// ===== 合并前后左右对比 =====

type MergeStatus = '新增' | '更新' | '一致' | '保留' | '删除';

interface CompareEntry {
  name: string;
  status: MergeStatus;
}

interface CompareSection {
  key: string;
  title: string;
  left: CompareEntry[];   // 基线版本视角
  right: CompareEntry[];  // 合并后新版本视角
}

const MERGE_STATUS_COLOR: Record<MergeStatus, string | undefined> = {
  新增: 'green',
  更新: 'gold',
  一致: undefined,
  保留: 'blue',
  删除: 'red',
};

/**
 * 生成一个类别的左右对比条目：左=基线，右=合并结果。
 * - baseItems/incomingItems 用于判定「保留旧版」；
 * - mergedItems 是实际展示的合并结果（合并前为预测结果，合并后为真实版本内容），
 *   状态按「基线 vs 合并结果」比较，因而合并后在线编辑（新增/修改/删除）也能正确反映。
 */
function buildCompareSection<T extends Record<string, any>>(
  title: string,
  baseItems: T[],
  incomingItems: T[],
  mergedItems: T[],
  keyOf: (item: T) => string,
  signatureOf: (item: T) => string,
  displayOf: (item: T) => string,
): CompareSection {
  const baseByKey = new Map<string, T>();
  baseItems.forEach(i => { const k = keyOf(i); if (k) baseByKey.set(k, i); });
  const incomingByKey = new Map<string, T>();
  incomingItems.forEach(i => { const k = keyOf(i); if (k) incomingByKey.set(k, i); });
  const mergedByKey = new Map<string, T>();
  mergedItems.forEach(i => { const k = keyOf(i); if (k) mergedByKey.set(k, i); });

  const left: CompareEntry[] = [];
  baseItems.forEach(o => {
    const k = keyOf(o);
    if (!k) return;
    const merged = mergedByKey.get(k);
    if (!merged) left.push({ name: displayOf(o), status: '删除' });
    else if (!incomingByKey.has(k)) left.push({ name: displayOf(o), status: '保留' });
    else left.push({ name: displayOf(o), status: signatureOf(o) !== signatureOf(merged) ? '更新' : '一致' });
  });

  const right: CompareEntry[] = mergedItems.map(m => {
    const k = keyOf(m);
    const base = baseByKey.get(k);
    if (!base) return { name: displayOf(m), status: '新增' as MergeStatus };
    if (!incomingByKey.has(k)) return { name: displayOf(m), status: '保留' as MergeStatus };
    return { name: displayOf(m), status: (signatureOf(base) !== signatureOf(m) ? '更新' : '一致') as MergeStatus };
  });

  return { key: title, title, left, right };
}

/** 渲染一列对比条目（left=基线版本，right=合并后新版本） */
/** 规则是否可执行：聚合内置（sum/avg/mean/min/max）的被聚合值必须由 body 的类/属性原子绑定 */
const isRuleExecutable = (v: unknown): boolean => {
  const s = sanitizeSwrlRuleText(v);
  if (!s) return false;
  const arrow = s.search(/->|→|=>/);
  if (arrow < 0) return false;
  const atoms = splitTopLevel(s.slice(0, arrow), '^');
  const bound = new Set<string>();
  for (const atom of atoms) {
    const m = atom.match(/^([\w:.-]+)\s*\(([^)]*)\)$/);
    if (!m) continue;
    if (/^(swrlb|swrl|swrlx):/i.test(m[1])) continue;
    for (const arg of m[2].split(',')) {
      const t = arg.trim();
      if (t.startsWith('?')) bound.add(t.slice(1));
    }
  }
  for (const atom of atoms) {
    const m = atom.match(/^swrlb:(sum|avg|mean|min|max)\s*\(([^)]*)\)$/i);
    if (!m) continue;
    const args = m[2].split(',').map(a => a.trim());
    if (args.length < 2) continue;
    const valueVar = args[1];
    if (valueVar.startsWith('?') && !bound.has(valueVar.slice(1))) return false;
  }
  return true;
};

/**
 * 增量版本规则不可执行（如聚合值未绑定）而基线同名规则可执行时，回退保留基线规则，
 * 避免「新版本优先」把原本可用的规则降级为 0 命中。
 */
const filterExecutableIncomingRules = (
  baseRules: any[],
  incomingRules: any[],
  keyOf: (r: any) => string,
  nameOf: (r: any) => string,
): { items: any[]; fallbacks: string[] } => {
  const baseByKey = new Map<string, any>();
  baseRules.forEach(r => { const k = keyOf(r); if (k) baseByKey.set(k, r); });
  const fallbacks: string[] = [];
  const items = incomingRules.filter(r => {
    const k = keyOf(r);
    const base = k ? baseByKey.get(k) : undefined;
    if (base && !isRuleExecutable(r?.swrlRule) && isRuleExecutable(base?.swrlRule)) {
      fallbacks.push(nameOf(base));
      return false;
    }
    return true;
  });
  return { items, fallbacks };
};

/** 各类合并键/签名（合并与左右对比共用同一口径） */
function createMergeSpecs() {
  const classKey = (c: any) => mergeKeyOf(c?.iri) || mergeKeyOf(c?.label);
  // 「是否更新」只看语义定义（标签/父类/domain/range 等），description 文案变化不计入，
  // 避免 LLM 每次提取的措辞差异被误报为更新；合并时仍采用增量版本的描述。
  const classSig = (c: any) => JSON.stringify([c?.label || '', mergeKeyOf(c?.parentIri)]);
  const objKey = (p: any) => `${mergeKeyOf(p?.iri)}|${domainKeyOf(p?.domain || p?.sourceType)}|${domainKeyOf(p?.range || p?.targetType)}`;
  const objSig = (p: any) => JSON.stringify([p?.label || '', domainKeyOf(p?.domain || p?.sourceType), domainKeyOf(p?.range || p?.targetType), p?.propertyChain || '']);
  const dataKey = (p: any) => `${mergeKeyOf(p?.iri)}|${domainKeyOf(p?.domain)}`;
  const dataSig = (p: any) => JSON.stringify([p?.label || '', normalizeDataRange(p?.range) || '']);
  const ruleKey = (r: any) => String(r?.name || '').trim().toLowerCase() || `swrl:${String(r?.swrlRule || '').replace(/\s+/g, '')}`;
  // 规则「是否更新」按语义判定：优先比较规范化后的 SWRL 表达式；
  // 无 SWRL 表达式时才比较描述/类型/优先级/条件，避免变量名、空格、元数据差异造成误报。
  const ruleSig = (r: any) => {
    const expr = normalizeSwrlExpr(r?.swrlRule);
    if (expr) return `swrl:${expr}`;
    return `meta:${JSON.stringify([r?.description || '', r?.type || '', r?.priority || '', r?.conditionJson || ''])}`;
  };
  const ruleName = (r: any) => String(r?.name || r?.swrlRule || '未命名规则');
  const indivKey = (i: any) => mergeKeyOf(i?.iri);
  const indivSig = (i: any) => JSON.stringify([i?.label || '', i?.type || '', i?.dataProperties || {}]);
  const indivName = (i: any) => String(i?.label || i?.iri || '未命名个体');
  return { classKey, classSig, objKey, objSig, dataKey, dataSig, ruleKey, ruleSig, ruleName, indivKey, indivSig, indivName };
}

/** 由基线/增量/合并结果三份输入生成五个分区的左右对比 */
function buildAllCompareSections(baseInput: any, incomingInput: any, mergedInput: any): CompareSection[] {
  const s = createMergeSpecs();
  return [
    buildCompareSection('类', baseInput.classes || [], incomingInput.classes || [], mergedInput.classes || [], s.classKey, s.classSig, mergeDisplayName),
    buildCompareSection('对象属性', baseInput.objectProperties || [], incomingInput.objectProperties || [], mergedInput.objectProperties || [], s.objKey, s.objSig, mergeDisplayName),
    buildCompareSection('数据属性', baseInput.dataProperties || [], incomingInput.dataProperties || [], mergedInput.dataProperties || [], s.dataKey, s.dataSig, dataPropDisplayName),
    buildCompareSection('规则', baseInput.rules || [], incomingInput.rules || [], mergedInput.rules || [], s.ruleKey, s.ruleSig, s.ruleName),
    buildCompareSection('个体', baseInput.individuals || [], incomingInput.individuals || [], mergedInput.individuals || [], s.indivKey, s.indivSig, s.indivName),
  ];
}

const renderCompareColumn = (sections: CompareSection[], side: 'left' | 'right', onlyDiff: boolean) => (
  <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
    {sections.map(sec => {
      const all = side === 'left' ? sec.left : sec.right;
      const items = onlyDiff ? all.filter(it => it.status !== '一致') : all;
      return (
        <div key={sec.key}>
          <div style={{ fontSize: 12, fontWeight: 600, marginBottom: 4 }}>
            {sec.title}
            <Text type="secondary" style={{ fontWeight: 'normal', marginLeft: 8 }}>
              {items.length} / {all.length}
            </Text>
          </div>
          {items.length === 0 ? (
            <Text type="secondary" style={{ fontSize: 12 }}>无差异</Text>
          ) : (
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }}>
              {items.map((it, i) => (
                <Tag
                  key={`${sec.key}-${side}-${i}`}
                  color={MERGE_STATUS_COLOR[it.status]}
                  title={it.status}
                  style={{ marginInlineEnd: 0 }}
                >
                  {it.name}
                </Tag>
              ))}
            </div>
          )}
        </div>
      );
    })}
  </div>
);

// ===== 原始 TTL 左右对比 =====

interface TtlDiffLine {
  line: string;
  changed: boolean;
}

interface TtlDiffData {
  base: TtlDiffLine[];
  merged: TtlDiffLine[];
  added: number;
  removed: number;
}

/** 行级差异：以另一侧的行多重集合为基准，标出本侧独有的行（O(n)） */
function buildTtlDiff(baseTtl: string, mergedTtl: string): TtlDiffData {
  const splitLines = (s: string) => (s || '').split(/\r?\n/);
  const countOf = (lines: string[]) => {
    const m = new Map<string, number>();
    lines.forEach(l => m.set(l, (m.get(l) || 0) + 1));
    return m;
  };
  const baseLines = splitLines(baseTtl);
  const mergedLines = splitLines(mergedTtl);

  const mergedCounts = countOf(mergedLines);
  const baseMarks = baseLines.map(line => {
    const left = mergedCounts.get(line) || 0;
    if (left > 0) { mergedCounts.set(line, left - 1); return false; }
    return true;
  });

  const baseCounts = countOf(baseLines);
  const mergedMarks = mergedLines.map(line => {
    const left = baseCounts.get(line) || 0;
    if (left > 0) { baseCounts.set(line, left - 1); return false; }
    return true;
  });

  return {
    base: baseLines.map((line, i) => ({ line, changed: baseMarks[i] })),
    merged: mergedLines.map((line, i) => ({ line, changed: mergedMarks[i] })),
    added: mergedMarks.filter(Boolean).length,
    removed: baseMarks.filter(Boolean).length,
  };
}

const renderTtlColumn = (lines: TtlDiffLine[], kind: 'removed' | 'added') => (
  <div style={{ fontFamily: 'Consolas, Monaco, "Courier New", monospace', fontSize: 12, lineHeight: '18px' }}>
    {lines.map((l, i) => (
      <div
        key={i}
        style={{
          display: 'flex',
          background: l.changed ? (kind === 'removed' ? '#fff1f0' : '#f6ffed') : undefined,
          color: l.changed ? (kind === 'removed' ? '#cf1322' : '#389e0d') : '#595959',
          whiteSpace: 'pre-wrap',
          wordBreak: 'break-all',
        }}
      >
        <span style={{ width: 44, flexShrink: 0, textAlign: 'right', paddingRight: 10, color: '#bfbfbf', userSelect: 'none' }}>
          {i + 1}
        </span>
        <span style={{ flex: 1 }}>{l.line || ' '}</span>
      </div>
    ))}
  </div>
);

/** 增量合并统计展示（预览与保存结果共用） */
const renderMergeSummary = (summary: MergeSummary) => (
  <div>
    <div style={{ fontSize: 12 }}>
      <Text type="secondary">基准版本：</Text>{summary.baseLabel}
      <Text type="secondary" style={{ marginLeft: 16 }}>增量版本：</Text>{summary.incomingLabel}
    </div>
    <div style={{ marginTop: 8, display: 'flex', flexDirection: 'column', gap: 6, fontSize: 13 }}>
      <div><Tag color="blue">类</Tag>{mergeStatText(summary.classes)}</div>
      <div><Tag color="geekblue">对象属性</Tag>{mergeStatText(summary.objectProperties)}</div>
      <div><Tag color="purple">数据属性</Tag>{mergeStatText(summary.dataProperties)}</div>
      <div><Tag color="orange">规则</Tag>{mergeStatText(summary.rules)}</div>
      <div><Tag color="cyan">个体</Tag>{mergeStatText(summary.individuals)}</div>
    </div>
    {summary.ruleFallbacks.length > 0 && (
      <div style={{ marginTop: 8, fontSize: 12, color: '#d46b08', lineHeight: '18px' }}>
        增量版本中以下规则不可执行（如聚合值未绑定），已保留基线规则：
        {summary.ruleFallbacks.join('、')}
      </div>
    )}
    {summary.changes.length > 0 && (
      <details style={{ marginTop: 10 }}>
        <summary style={{ cursor: 'pointer', fontSize: 12, color: '#8c8c8c', userSelect: 'none' }}>
          变更明细（共 {summary.changes.length} 项，最多展示前 50 项）
        </summary>
        <div style={{ maxHeight: 240, overflow: 'auto', marginTop: 6, fontSize: 12, lineHeight: '22px' }}>
          {summary.changes.slice(0, 50).map((c, i) => (
            <div key={i}>
              <Tag color={c.action === '新增' ? 'green' : 'gold'} style={{ fontSize: 11 }}>{c.action}</Tag>
              {c.name}
            </div>
          ))}
        </div>
      </details>
    )}
  </div>
);

const NODE_COLORS = [
  '#1677ff', '#722ed1', '#13c2c2', '#eb2f96', '#fa8c16',
  '#52c41a', '#2f54eb', '#faad14', '#f5222d', '#1d39c4',
  '#9254de', '#36cfc9', '#ff85c0', '#ffc53d', '#73d13d',
];

const VERSION_NAME_PATTERN = /^[\u4e00-\u9fa5a-zA-Z0-9_ \-]{1,50}$/;

const OntologyPage: React.FC = () => {
  const navigate = useNavigate();
  // 模型选择
  const [activeProviders, setActiveProviders] = useState<ModelProvider[]>([]);
  const [selectedModelKey, setSelectedModelKey] = useState<string>('');

  // 提取对话框
  const [extractModalVisible, setExtractModalVisible] = useState(false);
  const [extractPhase, setExtractPhase] = useState<'config' | 'extracting' | 'paused' | 'done'>('config');
  // 增量更新：把两个已生成的 TTL 版本（基准/增量）对比合入为新版本
  const [incrModalVisible, setIncrModalVisible] = useState(false);
  const [incrBaseId, setIncrBaseId] = useState<string>('');
  const [incrNewId, setIncrNewId] = useState<string>('');
  const [incrVersionName, setIncrVersionName] = useState('');
  const [incrSummary, setIncrSummary] = useState<MergeSummary | null>(null);
  const [incrPayload, setIncrPayload] = useState<any | null>(null);
  const [incrPreparing, setIncrPreparing] = useState(false);
  const [incrSaving, setIncrSaving] = useState(false);
  // 合并前后左右对比
  const [incrCompare, setIncrCompare] = useState<CompareSection[] | null>(null);
  const [incrCompareVisible, setIncrCompareVisible] = useState(false);
  const [incrCompareMergedLabel, setIncrCompareMergedLabel] = useState('');
  const [incrCompareOnlyDiff, setIncrCompareOnlyDiff] = useState(true);
  const [incrCompareTab, setIncrCompareTab] = useState<'ttl' | 'structured'>('ttl');
  // 对比阶段：preview=合并前两个版本 TTL 对比；merged=合并后基线 vs 合并结果
  const [incrCompareStage, setIncrCompareStage] = useState<'preview' | 'merged'>('preview');
  // 原始 TTL 对比：左=基线 TTL；右=增量版本 TTL（合并前）或合并后新版本 TTL（合并后）
  const [incrBaseTtl, setIncrBaseTtl] = useState('');
  const [incrTtlCompare, setIncrTtlCompare] = useState<{ base: string; merged: string } | null>(null);
  // 对比页在线编辑：记录从哪个对比栏发起，保存后刷新对比
  const [incrEditTarget, setIncrEditTarget] = useState<{ side: 'base' | 'right'; versionId: string } | null>(null);
  const [incrMergedVersionId, setIncrMergedVersionId] = useState<string>('');

  // 列表多选版本对比
  const [listCompareVisible, setListCompareVisible] = useState(false);
  const [listCompareLeftId, setListCompareLeftId] = useState('');
  const [listCompareRightId, setListCompareRightId] = useState('');
  const [listCompareSections, setListCompareSections] = useState<CompareSection[] | null>(null);
  const [listCompareTtls, setListCompareTtls] = useState<{ left: string; right: string } | null>(null);
  const [listComparePreparing, setListComparePreparing] = useState(false);
  const [listCompareTab, setListCompareTab] = useState<'ttl' | 'structured'>('ttl');
  const [listCompareOnlyDiff, setListCompareOnlyDiff] = useState(true);
  const [listCompareEditTarget, setListCompareEditTarget] = useState<{ side: 'left' | 'right'; versionId: string } | null>(null);
  const listCompareSeqRef = useRef(0);
  // 合并预览请求序号：快速切换版本时丢弃过期结果
  const incrMergeSeqRef = useRef(0);
  // 顶部使用说明折叠状态
  const [guideCollapsed, setGuideCollapsed] = useState(false);
  const [mdFileList, setMdFileList] = useState<FileUploadRecord[]>([]);
  const [mdFileLoading, setMdFileLoading] = useState(false);
  const [selectedFileId, setSelectedFileId] = useState<string>('');
  const [systemPrompt, setSystemPrompt] = useState<string>('');
  const [showPromptEditor, setShowPromptEditor] = useState<boolean>(false);
  // 表关系规范（多表关系发现 YAML 注入）
  const [domainList, setDomainList] = useState<any[]>([]);
  const [selectedDomainId, setSelectedDomainId] = useState<string>('');
  const [yamlSpec, setYamlSpec] = useState<string>('');
  const [domainColumnContext, setDomainColumnContext] = useState<string>('');

  // 将 mdFileList 按 tenantId 分组构建 TreeSelect 树形数据（文件统一存储在 MinIO）
  const buildMdFileTreeData = useCallback((files: FileUploadRecord[]) => {
    const buildTenantGroup = (fileList: FileUploadRecord[]) => {
      const folderMap = new Map<string, { title: string; value: string; key: string; selectable: boolean; children: any[] }>();
      fileList.forEach(f => {
        const folderKey = f.tenantId && f.tenantId !== 'default' ? f.tenantId : 'default';
        const folderLabel = f.tenantId && f.tenantId !== 'default' ? f.tenantId : '根目录';
        if (!folderMap.has(folderKey)) {
          folderMap.set(folderKey, {
            title: folderLabel,
            value: `__folder_${folderKey}`,
            key: `__folder_${folderKey}`,
            selectable: false,
            children: [],
          });
        }
        folderMap.get(folderKey)!.children.push({
          title: `${f.originalFilename} (${(f.fileSize / 1024).toFixed(1)} KB)`,
          value: f.id,
          key: f.id,
        });
      });
      if (folderMap.size === 1 && folderMap.has('default')) {
        return folderMap.get('default')!.children;
      }
      const nodes: any[] = [];
      folderMap.forEach(node => nodes.push(node));
      nodes.sort((a, b) => (a.key === '__folder_default' ? -1 : b.key === '__folder_default' ? 1 : 0));
      return nodes;
    };

    return buildTenantGroup(files);
  }, []);

  // 流式输出
  const [streamContent, setStreamContent] = useState('');
  const [extractStatus, setExtractStatus] = useState<string>('');
  const [reasoningStream, setReasoningStream] = useState('');
  const [elapsedSec, setElapsedSec] = useState(0);
  const [extractProvider, setExtractProvider] = useState('');
  const [extractModelId, setExtractModelId] = useState('');
  const streamEndRef = useRef<HTMLDivElement>(null);
  const abortControllerRef = useRef<AbortController | null>(null);

  // 提取结果
  const [extractionResult, setExtractionResult] = useState<OntologyExtractionResult | null>(null);

  // TTL文件导入对话框
  const [importTtlModalVisible, setImportTtlModalVisible] = useState(false);
  const [importTtlName, setImportTtlName] = useState('');
  const [importTtlVersionName, setImportTtlVersionName] = useState('');
  const [ttlUploadFile, setTtlUploadFile] = useState<File | null>(null);
  const [importTtlLoading, setImportTtlLoading] = useState(false);

  // 保存：本体名称 & 版本名称
  const [ontologyName, setOntologyName] = useState('');
  const [versionName, setVersionName] = useState('');
  const [saving, setSaving] = useState(false);

  // 所有本体版本列表
  const [allVersions, setAllVersions] = useState<OntologyVersion[]>([]);
  const [allVersionsLoading, setAllVersionsLoading] = useState(false);
  const [searchText, setSearchText] = useState('');
  const [selectedVersionId, setSelectedVersionId] = useState<string>('');
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);

  // 本体列表客户端分页
  const [ontologyGroupsPerPage, setOntologyGroupsPerPage] = useState(10);
  const [ontologyListPage, setOntologyListPage] = useState(1);

  // TTL 查看
  const [ttlContent, setTtlContent] = useState('');
  const [ttlVisible, setTtlVisible] = useState(false);
  const [ttlLoading, setTtlLoading] = useState(false);

  // TTL 在线编辑
  const [editTtlVisible, setEditTtlVisible] = useState(false);
  const [editTtlContent, setEditTtlContent] = useState('');
  const [editTtlId, setEditTtlId] = useState('');
  const [editTtlLoading, setEditTtlLoading] = useState(false);
  const [editTtlSaving, setEditTtlSaving] = useState(false);

  // 重命名
  const [renameVisible, setRenameVisible] = useState(false);
  const [renameId, setRenameId] = useState('');
  const [renameName, setRenameName] = useState('');
  const [renameVersionName, setRenameVersionName] = useState('');
  const [renameSaving, setRenameSaving] = useState(false);

  // 提取模型查看
  const [extractModelVisible, setExtractModelVisible] = useState(false);
  const [extractModelLoading, setExtractModelLoading] = useState(false);
  const [extractModelClasses, setExtractModelClasses] = useState<any[]>([]);
  const [extractModelObjProps, setExtractModelObjProps] = useState<any[]>([]);
  const [extractModelDataProps, setExtractModelDataProps] = useState<any[]>([]);

  // 本体模型列表面板宽度（默认占 60%，右侧可视化 40%；窄屏时右侧至少保留 360px）
  const [leftPanelWidth, setLeftPanelWidth] = useState<number | string>('min(60%, calc(100% - 366px))');
  const [leftDragging, setLeftDragging] = useState(false);
  const leftPanelRef = useRef<HTMLDivElement>(null);
  const dragStartXRef = useRef(0);
  const dragStartWidthRef = useRef(0);

  const handlePanelMouseDown = useCallback((e: React.MouseEvent) => {
    e.preventDefault();
    setLeftDragging(true);
    dragStartXRef.current = e.clientX;
    dragStartWidthRef.current = leftPanelRef.current?.offsetWidth ?? 620;
  }, []);

  useEffect(() => {
    if (!leftDragging) return;
    const handleMouseMove = (e: MouseEvent) => {
      const delta = e.clientX - dragStartXRef.current;
      const parentWidth = leftPanelRef.current?.parentElement?.offsetWidth ?? window.innerWidth;
      // 右侧可视化至少保留 360px，避免被完全挤没
      const maxWidth = Math.max(400, parentWidth - 360);
      const newWidth = Math.max(360, Math.min(maxWidth, dragStartWidthRef.current + delta));
      setLeftPanelWidth(newWidth);
    };
    const handleMouseUp = () => {
      setLeftDragging(false);
    };
    window.addEventListener('mousemove', handleMouseMove);
    window.addEventListener('mouseup', handleMouseUp);
    return () => {
      window.removeEventListener('mousemove', handleMouseMove);
      window.removeEventListener('mouseup', handleMouseUp);
    };
  }, [leftDragging]);
  const [extractModelRules, setExtractModelRules] = useState<any[]>([]);
  const [extractModelIndividuals, setExtractModelIndividuals] = useState<any[]>([]);
  const [extractModelName, setExtractModelName] = useState('');

  // 图可视化
  const graphContainerRef = useRef<HTMLDivElement>(null);
  const browseFullscreenWrapRef = useRef<HTMLDivElement>(null);
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const graphRef = useRef<any>(null);
  const graphResizeObserverRef = useRef<ResizeObserver | null>(null);
  // 渲染序号：异步渲染期间若有更新的请求，旧请求自行放弃，避免多张图/多个监听并存
  const graphRenderSeqRef = useRef(0);
  const [browseClasses, setBrowseClasses] = useState<any[]>([]);
  const [browseProperties, setBrowseProperties] = useState<any[]>([]);
  const [graphLoading, setGraphLoading] = useState(false);
  const [browseViewMode, setBrowseViewMode] = useState<'graph' | 'mindmap'>('graph');
  const [isBrowseFullscreen, setIsBrowseFullscreen] = useState(false);

  // TTL 校验 & 推理验证
  const [validateModalVisible, setValidateModalVisible] = useState(false);
  const [validateTarget, setValidateTarget] = useState<{ id: string; name: string; version: string; versionName: string } | null>(null);
  const [validateActiveTab, setValidateActiveTab] = useState<string>('validate');
  const [validateLoading, setValidateLoading] = useState(false);
  const [validateResult, setValidateResult] = useState<any>(null);
  const [autoFixModalVisible, setAutoFixModalVisible] = useState(false);
  const [autoFixLoading, setAutoFixLoading] = useState(false);
  const [selectedFixIndices, setSelectedFixIndices] = useState<number[]>([]);
  const [selectedWarningIndices, setSelectedWarningIndices] = useState<number[]>([]);
  const [hermitResult, setHermitResult] = useState<any>(null);
  const [hermitLoading, setHermitLoading] = useState(false);
  const [pelletResult, setPelletResult] = useState<any>(null);
  const [pelletLoading, setPelletLoading] = useState(false);

  // Protégé 可视化精修
  const protegeGraphRef = useRef<HTMLDivElement>(null);
  const protegeFullscreenWrapRef = useRef<HTMLDivElement>(null);
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const protegeGraphInstRef = useRef<any>(null);
  const [protegeClasses, setProtegeClasses] = useState<any[]>([]);
  const [protegeProperties, setProtegeProperties] = useState<any[]>([]);
  const [protegeLoading, setProtegeLoading] = useState(false);
  const [selectedNode, setSelectedNode] = useState<any>(null);
  const [selectedEdge, setSelectedEdge] = useState<any>(null);
  const [protegeViewMode, setProtegeViewMode] = useState<'graph' | 'mindmap'>('graph');
  const [isProtegeFullscreen, setIsProtegeFullscreen] = useState(false);
  const [graphZoom, setGraphZoom] = useState(1); // 画布缩放比例
  const [protegeActiveTab, setProtegeActiveTab] = useState<string>('graph');
  const [editClassModalVisible, setEditClassModalVisible] = useState(false);
  const [editLinkModalVisible, setEditLinkModalVisible] = useState(false);
  const [addClassModalVisible, setAddClassModalVisible] = useState(false);
  // 拖拽创建关系 Modal
  const [createEdgeModalVisible, setCreateEdgeModalVisible] = useState(false);
  const [edgeDraft, setEdgeDraft] = useState<{ sourceId: string; targetId: string } | null>(null);
  const [createEdgeForm] = Form.useForm();
  const [createEdgeSubmitting, setCreateEdgeSubmitting] = useState(false);
  // 双击编辑关系 Modal
  const [dblclickEditEdgeModalVisible, setDblclickEditEdgeModalVisible] = useState(false);
  const [dblclickSelectedEdge, setDblclickSelectedEdge] = useState<any>(null);
  const [dblclickEditEdgeForm] = Form.useForm();
  const [dblclickEditEdgeSubmitting, setDblclickEditEdgeSubmitting] = useState(false);
  const [addLinkModalVisible, setAddLinkModalVisible] = useState(false);
  const [editClassSaving, setEditClassSaving] = useState(false);
  const [editLinkSaving, setEditLinkSaving] = useState(false);
  const [protegeSaving, setProtegeSaving] = useState(false);
  // 业务规则管理
  const [protegeRules, setProtegeRules] = useState<any[]>([]);
  const [protegeIndividuals, setProtegeIndividuals] = useState<any[]>([]);
  const [rulesLoading, setRulesLoading] = useState(false);
  const [addRuleModalVisible, setAddRuleModalVisible] = useState(false);
  const [editRuleModalVisible, setEditRuleModalVisible] = useState(false);
  const [selectedRule, setSelectedRule] = useState<any>(null);
  const [ruleSaving, setRuleSaving] = useState(false);
  const [ruleForm] = Form.useForm();
  const [form] = Form.useForm();
  const [linkForm] = Form.useForm();
  const [dataPropForm] = Form.useForm();
  const [addDataPropModalVisible, setAddDataPropModalVisible] = useState(false);
  const [dataPropSaving, setDataPropSaving] = useState(false);
  const [editDataPropModalVisible, setEditDataPropModalVisible] = useState(false);
  const [editingDataProp, setEditingDataProp] = useState<any>(null);
  const [editingDataPropClassId, setEditingDataPropClassId] = useState<string>('');
  // 继承类(subClassOf)管理
  const [subClassForm] = Form.useForm();
  const [addSubClassModalVisible, setAddSubClassModalVisible] = useState(false);
  const [editingSubClassRecord, setEditingSubClassRecord] = useState<any>(null);
  const [subClassSaving, setSubClassSaving] = useState(false);
  // 右键菜单 - 添加关系连线
  const [contextMenuNode, setContextMenuNode] = useState<any>(null);
  const [contextMenuPosition, setContextMenuPosition] = useState<{ x: number; y: number } | null>(null);
  const [contextMenuVisible, setContextMenuVisible] = useState(false);
  const [edgeCreating, setEdgeCreating] = useState(false); // 是否正在创建连线状态

  // 使用 ref 存储这些状态，避免触发 renderProtegeGraph 重新渲染
  const edgeCreatingRef = useRef(false);
  const contextMenuNodeRef = useRef<any>(null);
  // 保持最新选中值供异步回调读取
  const selectedNodeRef = useRef<any>(null);
  const selectedEdgeRef = useRef<any>(null);
  // 同步 state 和 ref
  useEffect(() => {
    edgeCreatingRef.current = edgeCreating;
  }, [edgeCreating]);

  useEffect(() => {
    contextMenuNodeRef.current = contextMenuNode;
  }, [contextMenuNode]);

  useEffect(() => { selectedNodeRef.current = selectedNode; }, [selectedNode]);
  useEffect(() => { selectedEdgeRef.current = selectedEdge; }, [selectedEdge]);

  // Modal 全屏容器适配：全屏时弹窗渲染到全屏元素内，避免被遮挡
  const modalGetContainer = useCallback(() => (document.fullscreenElement || document.body) as HTMLElement, []);

  // 撤销栈（右侧面板内展示）
  const undoStackRef = useRef<Array<{ label: string; undoFn: () => Promise<void>; redoFn: () => Promise<void> }>>([]);
  const redoStackRef = useRef<Array<{ label: string; undoFn: () => Promise<void>; redoFn: () => Promise<void> }>>([]);
  const [, setUndoTick] = useState(0);
  const pushUndo = useCallback((label: string, undoFn: () => Promise<void>, redoFn: () => Promise<void>) => {
    undoStackRef.current.push({ label, undoFn, redoFn });
    redoStackRef.current = [];
    setUndoTick(t => t + 1);
  }, []);
  const handleUndoLast = useCallback(async () => {
    const item = undoStackRef.current.pop();
    if (!item) return;
    await item.undoFn();
    redoStackRef.current.push(item);
    setUndoTick(t => t + 1);
  }, []);
  const handleRedoLast = useCallback(async () => {
    const item = redoStackRef.current.pop();
    if (!item) return;
    await item.redoFn();
    undoStackRef.current.push(item);
    setUndoTick(t => t + 1);
  }, []);

  // ---- 全屏切换（browse & Protégé 共用监听） ----
  useEffect(() => {
    const handleFullscreenChange = () => {
      const fsEl = document.fullscreenElement;
      const isFs = !!fsEl;
      // browse 全屏
      setIsBrowseFullscreen(isFs && fsEl === browseFullscreenWrapRef.current);
      // Protégé 全屏
      setIsProtegeFullscreen(isFs && fsEl === protegeFullscreenWrapRef.current);

      setTimeout(() => {
        // 调整 browse 图谱
        if (fsEl === browseFullscreenWrapRef.current && graphRef.current) {
          const container = graphContainerRef.current;
          if (container) {
            const wrapper = container.parentElement;
            if (wrapper) {
              // 与 ResizeObserver 保持一致，用 client 尺寸排除边框
              graphRef.current.setSize(wrapper.clientWidth, wrapper.clientHeight);
            }
            graphRef.current.fitView(40);
          }
        }
        // 调整 Protégé 图谱
        if (fsEl === protegeFullscreenWrapRef.current && protegeGraphInstRef.current) {
          const container = protegeGraphRef.current;
          if (container) {
            const wrapper = container.parentElement;
            if (wrapper) {
              protegeGraphInstRef.current.setSize(wrapper.offsetWidth, wrapper.offsetHeight);
            }
            protegeGraphInstRef.current.fitView(40);
          }
        }
      }, 200);
    };
    document.addEventListener('fullscreenchange', handleFullscreenChange);
    return () => document.removeEventListener('fullscreenchange', handleFullscreenChange);
  }, []);

  const handleBrowseToggleFullscreen = useCallback(() => {
    const el = browseFullscreenWrapRef.current;
    if (!el) return;
    if (document.fullscreenElement) {
      document.exitFullscreen();
    } else {
      el.requestFullscreen();
    }
  }, []);

  const handleProtegeToggleFullscreen = useCallback(() => {
    const el = protegeFullscreenWrapRef.current;
    if (!el) return;
    if (document.fullscreenElement) {
      document.exitFullscreen();
    } else {
      el.requestFullscreen();
    }
  }, []);

  const loadActiveProviders = useCallback(async () => {
    try {
      const allProviders = await getProviderList();
      const active = (allProviders || []).filter(p => p.status?.toUpperCase() === 'ACTIVE');
      setActiveProviders(active);
      if (active.length > 0 && !selectedModelKey) {
        const key = firstChatModelKey(active);
        if (key) setSelectedModelKey(key);
      }
    } catch { /* silent */ }
  }, [selectedModelKey]);

  useEffect(() => { loadActiveProviders(); }, [loadActiveProviders]);

  // 页面加载时获取所有本体版本
  const loadAllVersions = useCallback(async () => {
    setAllVersionsLoading(true);
    try {
      const data = await getAllOntologyVersions();
      setAllVersions(data || []);
    } catch {
      setAllVersions([]);
    } finally {
      setAllVersionsLoading(false);
    }
  }, []);

  useEffect(() => { loadAllVersions(); }, [loadAllVersions]);

  /**
   * 统一的本体版本保存入口：新建提取（Markdown自动提取本体模型）与增量合并共用。
   *
   * 落库前处理全部在后端 save-version 中统一完成（两条路径同一套代码）：
   * 类/属性确定性对齐、SWRL 原子对齐与结构校验、对象属性 IRI 去中文、
   * TTL 语法修复（TtlSyntaxFixer）、Jena 解析自检与失败回退全量重建、
   * 派生 SHACL 形状等，保证合并结果同样符合 TTL 规范与合法性要求。
   *
   * 这里统一落库后的行为：成功提示、SWRL domain 告警、刷新版本列表、选中新版本，
   * 避免两条路径各自实现导致后续修改不同步。
   */
  const persistOntologyVersion = useCallback(async (
    payload: Parameters<typeof saveOntologyVersion>[0],
    opts?: { successTitle?: string },
  ) => {
    const saved = await saveOntologyVersion(payload);
    message.success(`${opts?.successTitle || '本体模型保存成功'}，版本 ${saved.versionName}`);
    // ★ 展示 SWRL domain 一致性校验告警（后端保存响应回传）
    if (saved?.warnings?.length) {
      Modal.warning({
        title: `SWRL 规则 domain 校验发现 ${saved.warnings.length} 处告警`,
        width: 640,
        content: (
          <ul style={{ paddingLeft: 18, margin: 0, maxHeight: 360, overflow: 'auto' }}>
            {saved.warnings.map((w: string, i: number) => (
              <li key={i} style={{ marginBottom: 6, wordBreak: 'break-all' }}>{w}</li>
            ))}
          </ul>
        ),
      });
    }
    setSelectedVersionId(saved.id);
    await loadAllVersions();
    return saved;
  }, [loadAllVersions]);

  // 清理 G6 graph
  useEffect(() => {
    return () => {
      if (graphResizeObserverRef.current) {
        graphResizeObserverRef.current.disconnect();
        graphResizeObserverRef.current = null;
      }
      if (graphRef.current) {
        graphRef.current.destroy();
        graphRef.current = null;
      }
      // 彻底清理容器 DOM 中的残留 canvas 元素，防止重影
      if (graphContainerRef.current) {
        graphContainerRef.current.innerHTML = '';
      }
    };
  }, []);

  // 自动滚动到底部
  useEffect(() => {
    if (streamEndRef.current) {
      streamEndRef.current.scrollIntoView({ behavior: 'instant' });
    }
  }, [streamContent]);

  // ===== Markdown自动提取本体模型 =====
  // 打开提取对话框时加载领域/文件/默认提示词（新建与增量共用）
  const loadExtractResources = useCallback(async () => {
    // 加载领域列表（供表关系规范选择）
    try {
      const domains = await getDomainSummaries('default');
      setDomainList(Array.isArray(domains) ? domains : []);
    } catch { setDomainList([]); }
    // 加载已上传的文件列表，仅展示 .md / .markdown 文件
    setMdFileLoading(true);
    try {
      const files = await listAllCompletedFiles();
      setMdFileList((files || []).filter(f => {
        const name = (f.originalFilename || '').toLowerCase();
        return name.endsWith('.md') || name.endsWith('.markdown');
      }));
    } catch {
      setMdFileList([]);
    } finally {
      setMdFileLoading(false);
    }
    // 从后端获取默认提示词
    try {
      const defaultPrompt = await fetchDefaultOntologyExtractionPrompt();
      if (defaultPrompt) setSystemPrompt(defaultPrompt);
    } catch { setSystemPrompt(''); /* 获取失败使用空字符串，后端自动fallback */ }
  }, []);

  const handleOpenExtractModal = async () => {
    setExtractModalVisible(true);
    setExtractPhase('config');
    setStreamContent('');
    setReasoningStream('');
    setExtractionResult(null);
    setSelectedFileId('');
    setSystemPrompt('');  // 先置空，后端获取后再填充
    setShowPromptEditor(false);
    setOntologyName('');
    setVersionName('');
    setSelectedDomainId('');
    setYamlSpec('');
    await loadExtractResources();
  };

  // ===== 增量更新：两个已生成 TTL 版本对比合入 =====
  const handleOpenIncrementalModal = () => {
    if (allVersions.length < 2) {
      message.warning('至少需要两个本体版本：请先用「Markdown自动提取本体模型」生成待合入的新版本 TTL');
      return;
    }
    const base = allVersions.find(v => v.id === selectedVersionId) || allVersions[0];
    const incoming = allVersions.find(v => v.id !== base?.id && (!base || v.name === base.name))
      || allVersions.find(v => v.id !== base?.id);
    setIncrBaseId(base?.id || '');
    setIncrNewId(incoming?.id || '');
    setIncrVersionName('');
    setIncrSummary(null);
    setIncrPayload(null);
    setIncrPreparing(false);
    setIncrCompare(null);
    setIncrCompareVisible(false);
    setIncrCompareMergedLabel('');
    setIncrCompareOnlyDiff(true);
    setIncrCompareTab('ttl');
    setIncrCompareStage('preview');
    setIncrBaseTtl('');
    setIncrTtlCompare(null);
    setIncrEditTarget(null);
    setIncrMergedVersionId('');
    setIncrModalVisible(true);
  };

  const closeIncrementalModal = useCallback(() => {
    // 关闭时作废在途的预览请求
    incrMergeSeqRef.current++;
    setIncrModalVisible(false);
  }, []);

  // 读取一个版本的 TTL 对应结构化内容（DB 记录 → 合并输入）
  const loadVersionMergeInput = useCallback(async (versionId: string) => {
    const [classes, links, rules, individualRows, ttl] = await Promise.all([
      getObjectTypes(versionId),
      getLinkTypes(versionId),
      getRulesByOntology(versionId),
      // 个体读取受 IAM 读授权约束，失败时按空集处理（不影响其余内容合并）
      getIndividuals(versionId).catch(() => []),
      getTtlContent(versionId).catch(() => ''),
    ]);
    const input = baseVersionMergeInput(classes || [], links || [], rules || []);
    const individuals = (individualRows || []).flatMap((i: any) => {
      const iri = normalizeIriRef(i?.iri);
      if (!iri) return [];
      const dataProperties: Record<string, string> = {};
      (Array.isArray(i?.dataPropertyValues) ? i.dataPropertyValues : []).forEach((dp: any) => {
        const propIri = normalizeIriRef(dp?.property);
        if (propIri && dp?.value != null && dp.value !== '') dataProperties[propIri] = String(dp.value);
      });
      return [{ iri, label: i?.label, type: normalizeIriRef(i?.classIri), dataProperties }];
    });
    return { ...input, individuals, ttl: String(ttl || '') };
  }, []);

  // 两个版本对比合入，生成预览与保存载荷
  const prepareIncrementalMerge = useCallback(async (baseId: string, incomingId: string) => {
    const seq = ++incrMergeSeqRef.current;
    if (!baseId || !incomingId || baseId === incomingId) {
      setIncrSummary(null);
      setIncrPayload(null);
      setIncrCompare(null);
      setIncrPreparing(false);
      return;
    }
    const base = allVersions.find(v => v.id === baseId);
    const incoming = allVersions.find(v => v.id === incomingId);
    if (!base || !incoming) { message.error('版本不存在，请重新选择'); return; }
    setIncrPreparing(true);
    setIncrSummary(null);
    setIncrPayload(null);
    setIncrCompare(null);
    setIncrTtlCompare(null);
    try {
      const [baseInput, incomingInput] = await Promise.all([
        loadVersionMergeInput(baseId),
        loadVersionMergeInput(incomingId),
      ]);
      // 已被更新的选择取代，丢弃本次结果
      if (seq !== incrMergeSeqRef.current) return;

      // 各类合并键/签名（合并与左右对比共用同一口径）
      const { classKey, classSig, objKey, objSig, dataKey, dataSig, ruleKey, ruleSig, ruleName, indivKey, indivSig, indivName } = createMergeSpecs();

      const classMerge = mergeByKey(baseInput.classes, incomingInput.classes, classKey, classSig, mergeDisplayName);
      const objMerge = mergeByKey(baseInput.objectProperties, incomingInput.objectProperties, objKey, objSig, mergeDisplayName);
      const dataMerge = mergeByKey(baseInput.dataProperties, incomingInput.dataProperties, dataKey, dataSig, mergeDisplayName);
      // ★ 增量版本规则不可执行时回退基线同名规则（避免新版本把可用规则降级）
      const { items: incomingRulesForMerge, fallbacks: ruleFallbacks } =
        filterExecutableIncomingRules(baseInput.rules, incomingInput.rules, ruleKey, ruleName);
      const ruleMerge = mergeByKey(baseInput.rules, incomingRulesForMerge, ruleKey, ruleSig, ruleName);
      const indivMerge = mergeByKey(baseInput.individuals, incomingInput.individuals, indivKey, indivSig, indivName);

      // 记录基线 TTL；合并前即可做「基线版本 vs 增量版本」两个 TTL 的左右对比
      setIncrBaseTtl(baseInput.ttl);
      setIncrCompareStage('preview');
      setIncrTtlCompare({ base: baseInput.ttl, merged: incomingInput.ttl });
      setIncrCompareMergedLabel(`${incoming.name} · ${incoming.versionName || incoming.version || ''}`);

      // 左右对比数据：左=基线版本，右=合并后新版本（合并前为预测结果）
      // 规则使用过滤后的增量列表，被回退的规则会显示为「保留旧版」
      setIncrCompare(buildAllCompareSections(baseInput, { ...incomingInput, rules: incomingRulesForMerge }, {
        classes: classMerge.items,
        objectProperties: objMerge.items,
        dataProperties: dataMerge.items,
        rules: ruleMerge.items,
        individuals: indivMerge.items,
      }));

      setIncrPayload({
        classes: classMerge.items,
        objectProperties: objMerge.items,
        dataProperties: dataMerge.items,
        rules: ruleMerge.items,
        individuals: indivMerge.items,
        // 增量版本 TTL 作为原始 TTL 传入：后端重建时用于保留 SWRL 段/属性链
        ttlContent: incomingInput.ttl,
        alignments: [],
        shaclConstraints: [],
        // 两个版本 TTL 中的对齐桥接/hasKey/属性链等公理原样带入，避免重建时丢失
        axioms: [...new Set([
          ...extractCarriedAxioms(baseInput.ttl),
          ...extractCarriedAxioms(incomingInput.ttl),
        ])],
      });
      setIncrSummary({
        baseLabel: `${base.name} · ${base.versionName || base.version || ''}`,
        incomingLabel: `${incoming.name} · ${incoming.versionName || incoming.version || ''}`,
        ruleFallbacks,
        classes: classMerge.stat,
        objectProperties: objMerge.stat,
        dataProperties: dataMerge.stat,
        rules: ruleMerge.stat,
        individuals: indivMerge.stat,
        changes: [...classMerge.changes, ...objMerge.changes, ...dataMerge.changes, ...ruleMerge.changes, ...indivMerge.changes],
      });
    } catch (e: any) {
      if (seq === incrMergeSeqRef.current) {
        message.error('增量合并准备失败: ' + (e?.message || '未知错误'));
      }
    } finally {
      if (seq === incrMergeSeqRef.current) {
        setIncrPreparing(false);
      }
    }
  }, [allVersions, loadVersionMergeInput]);

  // 合并后刷新对比：以真实合并版本内容为准（在线编辑后也走这里）
  const refreshMergedCompare = useCallback(async (baseId: string, incomingId: string, mergedId: string) => {
    if (!baseId || !incomingId || !mergedId) return;
    try {
      const [baseInput, incomingInput, mergedInput] = await Promise.all([
        loadVersionMergeInput(baseId),
        loadVersionMergeInput(incomingId),
        loadVersionMergeInput(mergedId),
      ]);
      const specs = createMergeSpecs();
      const { items: incomingRulesForCompare } = filterExecutableIncomingRules(
        baseInput.rules, incomingInput.rules, specs.ruleKey, specs.ruleName);
      setIncrBaseTtl(baseInput.ttl);
      setIncrTtlCompare({ base: baseInput.ttl, merged: mergedInput.ttl });
      setIncrCompare(buildAllCompareSections(
        baseInput,
        { ...incomingInput, rules: incomingRulesForCompare },
        mergedInput,
      ));
      setIncrCompareStage('merged');
    } catch (e: any) {
      // 刷新失败时清空对比，避免展示与合并版本不一致的旧内容
      setIncrTtlCompare(null);
      setIncrCompare(null);
      message.error('刷新合并后对比失败: ' + (e?.message || '未知错误'));
    }
  }, [loadVersionMergeInput]);

  // ===== 列表多选版本对比（不涉及合并，仅左右对比 + 在线编辑） =====
  const listCompareCandidates = useMemo(() => {
    const ids = (selectedRowKeys as string[]).filter(id => allVersions.some(v => v.id === id));
    return allVersions.filter(v => ids.includes(v.id));
  }, [selectedRowKeys, allVersions]);

  const prepareListCompare = useCallback(async (leftId: string, rightId: string) => {
    const seq = ++listCompareSeqRef.current;
    if (!leftId || !rightId || leftId === rightId) {
      setListCompareSections(null);
      setListCompareTtls(null);
      setListComparePreparing(false);
      return;
    }
    setListComparePreparing(true);
    try {
      const [leftInput, rightInput] = await Promise.all([
        loadVersionMergeInput(leftId),
        loadVersionMergeInput(rightId),
      ]);
      if (seq !== listCompareSeqRef.current) return;
      setListCompareTtls({ left: leftInput.ttl, right: rightInput.ttl });
      // incoming 与 merged 都传右侧：状态即为「右侧新增 / 更新 / 一致 / 左侧删除」
      setListCompareSections(buildAllCompareSections(leftInput, rightInput, rightInput));
    } catch (e: any) {
      if (seq === listCompareSeqRef.current) {
        message.error('加载版本对比失败: ' + (e?.message || '未知错误'));
        setListCompareSections(null);
        setListCompareTtls(null);
      }
    } finally {
      if (seq === listCompareSeqRef.current) {
        setListComparePreparing(false);
      }
    }
  }, [loadVersionMergeInput]);

  const handleOpenListCompare = () => {
    if (listCompareCandidates.length < 2) {
      message.warning('请先勾选至少两个版本');
      return;
    }
    setListCompareLeftId(listCompareCandidates[0].id);
    setListCompareRightId(listCompareCandidates[1].id);
    setListCompareSections(null);
    setListCompareTtls(null);
    setListCompareTab('ttl');
    setListCompareOnlyDiff(true);
    setListCompareEditTarget(null);
    setListCompareVisible(true);
  };

  useEffect(() => {
    if (!listCompareVisible) return;
    if (!listCompareLeftId || !listCompareRightId || listCompareLeftId === listCompareRightId) {
      listCompareSeqRef.current++;
      setListCompareSections(null);
      setListCompareTtls(null);
      setListComparePreparing(false);
      return;
    }
    void prepareListCompare(listCompareLeftId, listCompareRightId);
  }, [listCompareVisible, listCompareLeftId, listCompareRightId, prepareListCompare]);

  const listCompareDiff = useMemo(
    () => (listCompareTtls ? buildTtlDiff(listCompareTtls.left, listCompareTtls.right) : null),
    [listCompareTtls],
  );

  const listCompareVersionLabel = (id: string) => {
    const v = allVersions.find(x => x.id === id);
    return v ? `${v.name} · ${v.versionName || v.version}` : '';
  };

  // 版本选择变化时自动计算合并预览（保存过程中跳过，避免刷新版本列表后覆盖对比结果）
  useEffect(() => {
    if (!incrModalVisible || incrSaving) return;
    if (!incrBaseId || !incrNewId || incrBaseId === incrNewId) {
      incrMergeSeqRef.current++;
      setIncrSummary(null);
      setIncrPayload(null);
      setIncrCompare(null);
      setIncrTtlCompare(null);
      setIncrBaseTtl('');
      setIncrCompareStage('preview');
      setIncrCompareMergedLabel('');
      setIncrPreparing(false);
      return;
    }
    void prepareIncrementalMerge(incrBaseId, incrNewId);
  }, [incrModalVisible, incrSaving, incrBaseId, incrNewId, prepareIncrementalMerge]);

  // 保存合并后的新版本
  const handleSaveIncrementalMerge = async () => {
    const base = allVersions.find(v => v.id === incrBaseId);
    const incoming = allVersions.find(v => v.id === incrNewId);
    if (!base || !incoming) { message.error('请选择基准版本和增量版本'); return; }
    if (!incrPayload) { message.warning('合并预览尚未就绪，请稍候'); return; }
    if (!incrVersionName.trim()) { message.warning('请输入合并后的新版本号名称'); return; }
    if (!VERSION_NAME_PATTERN.test(incrVersionName.trim())) {
      message.warning('版本名称仅支持中英文/数字/空格/下划线/短横线，且不超过50个字符');
      return;
    }
    if (allVersions.some(v => v.name === base.name && v.versionName === incrVersionName.trim())) {
      message.warning('该版本号已存在，请更换');
      return;
    }
    setIncrSaving(true);
    try {
      const saved = await persistOntologyVersion({
        ...incrPayload,
        // 合并后无任何属性时清空 TTL，迫使后端按合并后的 JSON 全量重建
        ttlContent: (incrPayload.objectProperties?.length || incrPayload.dataProperties?.length)
          ? incrPayload.ttlContent
          : '',
        name: base.name,
        versionName: incrVersionName.trim(),
        description: incoming.description || base.description || '',
        sourceMdFileName: incoming.sourceMdFileName || base.sourceMdFileName,
        sourceMdFileId: incoming.sourceMdFileId || base.sourceMdFileId,
        sourceModelName: incoming.sourceModelName || base.sourceModelName,
        // 标记本次合并涉及的两个 TTL 版本，版本列表「数据源」列展示
        mergeSource: `基线 ${base.name} · ${base.versionName || base.version} ｜ 增量 ${incoming.name} · ${incoming.versionName || incoming.version}`,
        domainId: incoming.domainId || base.domainId || '',
      }, { successTitle: '增量合并完成' });
      closeIncrementalModal();
      // 合并后展示左右对比：左=基线版本，右=合并后新版本（默认原始 TTL 对比）
      setIncrCompareStage('merged');
      setIncrMergedVersionId(saved.id);
      setIncrCompareMergedLabel(`${saved.name} · ${saved.versionName || saved.version || ''}`);
      await refreshMergedCompare(incrBaseId, incrNewId, saved.id);
      setIncrCompareTab('ttl');
      setIncrCompareVisible(true);
    } catch (e: any) {
      message.error('增量合并保存失败: ' + (e?.message || '未知错误'));
    } finally {
      setIncrSaving(false);
    }
  };

  // 选择业务领域后加载对应的关系规范 + 表列数据
  const handleDomainChange = async (domainId: string) => {
    setSelectedDomainId(domainId);
    if (!domainId) {
      setYamlSpec('');
      setDomainColumnContext('');
      return;
    }
    try {
      // 并行获取关系摘要和表列级数据
      const [summary, notebookCtx] = await Promise.all([
        getLatestRelationshipsSummary(domainId),
        getNotebookContext(domainId).catch(() => null),
      ]);

      // 构建关系 YAML：优先用 notebookCtx.relationships（含表名 + 解析后的列），
      // 语义标签 semanticLabel 从 summary（latest/relationships-summary）按 id 补齐。
      // 原实现直接用 summary，但 latest/relationships-summary 只返回 sourceTableId/targetTableId
      // （UUID）且不含 sourceColumns/targetColumns，导致 from_table/to_table 退化为 UUID、列恒为空。
      const rels = notebookCtx?.relationships;
      const summaryById = new Map<string, any>();
      (summary || []).forEach((s: any) => summaryById.set(s.id, s));
      if (rels && rels.length > 0) {
        const lines: string[] = [];
        lines.push(`version: "0.2.0.dev0"`);
        lines.push(`relationships:`);
        for (const r of rels) {
          const s = summaryById.get(r.id) || {};
          lines.push(`  - name: "${s.name || s.semanticLabel || r.id}"`);
          lines.push(`    from_table: "${r.fromTable || s.sourceTableId}"`);
          lines.push(`    to_table: "${r.toTable || s.targetTableId}"`);
          lines.push(`    join_type: "${r.joinType || 'INNER_JOIN'}"`);
          if (r.joinCondition) lines.push(`    join_condition: "${r.joinCondition}"`);
          lines.push(`    cardinality: "${r.relationshipType || 'ONE_TO_MANY'}"`);
          lines.push(`    confidence: ${r.confidence || 0}`);
          if (r.discoveryMethod) lines.push(`    discovery_method: "${r.discoveryMethod}"`);
          if (s.semanticLabel) lines.push(`    semantic_label: "${s.semanticLabel}"`);
          if (r.description) lines.push(`    description: "${r.description}"`);
          lines.push(`    source_columns: ${JSON.stringify(Array.isArray(r.fromColumns) ? r.fromColumns : [])}`);
          lines.push(`    target_columns: ${JSON.stringify(Array.isArray(r.toColumns) ? r.toColumns : [])}`);
        }
        setYamlSpec(lines.join('\n'));
      } else {
        setYamlSpec('');
      }

      // 提取表列级 LLM 上下文（预格式化文本）
      if (notebookCtx && notebookCtx.llmContext) {
        setDomainColumnContext(notebookCtx.llmContext);
        const tableCount = notebookCtx.tableCount || 0;
        const relCount = notebookCtx.relationshipCount || 0;
        message.success(`已加载领域语义 (${tableCount}表, ${relCount}关系)`);
      } else {
        setDomainColumnContext('');
      }
    } catch {
      setYamlSpec('');
      setDomainColumnContext('');
    }
  };

  const handleStartExtraction = async () => {
    if (!selectedFileId && !selectedDomainId) { message.warning('请选择要转换的Markdown文件或选择业务领域（多表语义关系）'); return; }
    if (!selectedModelKey) { message.warning('请先选择提取模型'); return; }
    if (!ontologyName.trim()) { message.warning('请定义本体模型名称'); return; }
    if (!versionName.trim()) { message.warning('请定义本体模型版本号名称'); return; }
    if (!VERSION_NAME_PATTERN.test(versionName.trim())) {
      message.warning('版本名称仅支持中英文/数字/空格/下划线/短横线，且不超过50个字符');
      return;
    }

    // ★ 检查版本号是否重复：同一本体名称下，versionName 必须唯一
    const versionExists = allVersions.some(
      v => v.name === ontologyName.trim() && v.versionName === versionName.trim()
    );
    if (versionExists) {
      message.warning('输入的版本号重复，请更换后再试');
      return;
    }

    setExtractPhase('extracting');
    setStreamContent('');
    setReasoningStream('');
    setExtractStatus('');
    setExtractionResult(null);

    try {
      const [providerId, modelId] = selectedModelKey.split('::');
      // ★ 保存提取时使用的 provider/model，传给 saveVersion
      setExtractProvider(providerId);
      setExtractModelId(modelId);

      const abortController = new AbortController();
      abortControllerRef.current = abortController;

      // 组装最终 prompt：列命名指令 > 关系 YAML 指令 > 基础 systemPrompt
      let finalPrompt = systemPrompt.trim();

      // 1) 如果选择了业务领域且有表列数据，优先注入列命名指令（优先级最高）
      if (domainColumnContext) {
        finalPrompt += '\n\n## 🚨 数据库表列名映射（属性 IRI 命名基准）——优先级最高\n\n'
          + '以下是从业务领域数据库中提取的实际表结构，包含每个表的列名、数据类型和注释。\n'
          + '你必须严格遵守以下列名到属性 IRI 的命名规则，**这比 Markdown 文档中的任何命名都更优先**。\n\n'
          + '### 🚨🚨 铁律零：逐列生成数据属性（最高优先级，违反即错误！）\n'
          + '- 表结构定义中每个表的每一列 → **必须**生成一个对应的 owl:DatatypeProperty\n'
          + '- **列总数 = 数据属性总数。少一列就是错误！**\n'
          + '- 即使 Markdown 文档中完全没有提到某列，也必须根据表结构定义生成该列对应的数据属性\n'
          + '- 每个数据属性必须指定其所属的 Class（domain），即该列所在的表对应的 OWL Class\n'
          + '- 如果多个表中有同名列（如各表都有 `id`），每个表的该列都要生成独立的数据属性，用不同 IRI 区分\n'
          + '- 输出前自检：count(dataProperties) ≥ 表结构定义中所有列的总数\n\n'
          + '### 铁律：数据库列名优先\n'
          + '- 每条 owl:DatatypeProperty 的 IRI 局部名称 **必须** 以对应的数据库列名为基础\n'
          + '- 转换规则：数据库 snake_case 列名 → camelCase IRI 局部名称\n'
          + '  例：`account_no` → `:accountNo`\n'
          + '  例：`customer_name` → `:customerName`\n'
          + '  例：`created_time` → `:createdTime`\n'
          + '  例：`is_active` → `:isActive`\n'
          + '- 如果 Markdown 文档中某属性的语义与某个数据库列一致，**必须**使用该列名生成 IRI\n'
          + '- **数据库列名优先级最高**：Markdown 中已有的英文名如果与列名不一致，以列名为准并覆盖\n'
          + '- 如果 Markdown 中属性仅有中文名、无英文名，查找同语义的数据库列名作为 IRI 基准\n'
          + '- 列注释（-- 后的文本）如存在，作为属性的 rdfs:comment\n'
          + '- 列类型映射到 rdfs:range XSD 类型：varchar/text/char/clob/nvarchar → xsd:string，integer/bigint/smallint/tinyint/int → xsd:integer，decimal/numeric/number/double/float/real → xsd:decimal，timestamp/datetime → xsd:dateTime，date → xsd:date，boolean/bit → xsd:boolean\n\n'
          + '### 对象属性命名\n'
          + '- 对象属性 IRI 反映关系语义（如 `:hasAccount`、`:belongsToDepartment`）\n'
          + '- 当关系对应数据库外键时，以外键列所在表名或目标表名为基准\n\n'
          + '--- 表结构定义 ---\n' + domainColumnContext + '\n--- 表结构结束 ---';
      }

      // 2) 如果有关系 YAML，追加关系规范指令（保留现有逻辑）
      if (yamlSpec) {
        finalPrompt += '\n\n## 已知表关系规范（OSSIE YAML v0.2.0）—— OWL 2 语义增强\n\n'
          + '以下是从多表关系发现引擎中提取的已知表关系定义。你**必须**逐条处理，每条关系都必须有一个对应的 owl:ObjectProperty。\n\n'
          + '## 🚨 铁律：零遗漏\n'
          + '- YAML中有N条relationships → 输出的 objectProperties 数组长度必须 ≥ N\n'
          + '- 每条表关系至少生成一个 ObjectProperty，FOREIGN_KEY 发现的关系绝对不可省略\n'
          + '- 即使 Markdown 文档中完全没提到某个关系，也必须根据表关系数据生成\n'
          + '- 发现方法为 FOREIGN_KEY 的关系置信度最高，必须全部包含\n\n'
          + '### 1. 🚨 ObjectProperty IRI 命名规则（确定性单一规则，禁止同义摇摆）\n'
          + '**命名优先级链（严格按序，命中即用，禁止二选一）：**\n'
          + '  ① `semantic_label` 字段 → 逐字作为 IRI 局部名（如 `"hasCustomer"` → `:hasCustomer`）\n'
          + '  ② 从 FK 列名机械推导 → 去掉表名前缀和 `_id` 后缀，转 PascalCase，前加 `has`：\n'
          + '     - `department_id` → `:hasDepartment`\n'
          + '     - `customer_id` → `:hasCustomer`\n'
          + '     - `parent_id`（自引用） → `:hasParent`\n'
          + '     - 禁止在 `hasX`/`belongsToX`/`relatesToX` 之间二选一，一律 `:hasX`\n'
          + '  ③ 从 `from_columns[0]` 推导（同②规则，去表前缀去 `_id` 后转 PascalCase 加 `has`）\n'
          + '  ④ `description` 字段中已有的英文对象属性名 → 逐字复用（禁止提取关键词再造词）\n'
          + '  ⑤ 最后备选：`name` 字段 → 逐字复用；`name` 为空才用 from/to 表名拼 `:relFromTo`（禁止拼音）\n'
          + '- **禁止使用** `:rel_` 前缀或纯表名拼接（如 `:rel_A_B`）——这是机械命名，缺乏语义\n'
          + '- **禁止使用**中文拼音或拼音缩写作为 IRI（如 `:gongSi`、`:fdCompany`）\n'
          + '- 🔴 **确定性铁律**：同一份 YAML 多次生成，同一条关系必须得到同一个对象属性 IRI。IRI 只能来自上述权威来源（semantic_label / FK 列名 / description 已有英文名 / name），禁止自由翻译中文关系名，禁止在 has/belongsTo/relatesTo 之间摇摆。\n\n'
          + '### 2. ObjectProperty 与 Markdown 已有属性的合并增强\n'
          + '当 Markdown 文档中已经描述了某个类间关系时：\n'
          + '- **IRI 保留优先**：如果 MD 中的属性 IRI 已经有语义化的英文名，优先保留，但用表关系数据补充以下内容\n'
          + '- **domain/range 校验**：以表关系的 from_table/to_table 对应的 OWL Class 为准。\n'
          + '  如果 MD 的 domain/range 与表关系不一致 → 以表关系为准纠正\n'
          + '- **cardinality 增强**：根据 relationship_type 补充 owl:FunctionalProperty 等基数约束\n'
          + '- **FK 溯源补充**：在 rdfs:comment 中追加实际的外键列信息\n'
          + '  格式：`"MD描述。| DB外键: {from_table}.{from_columns} → {to_table}.{to_columns} | 发现方法: {discovery_method}"`\n'
          + '- **inverseOf 补全**：为反向关系自动声明 owl:inverseOf\n'
          + '- **AI上下文融合**：description 字段内容融入 rdfs:comment；semantic_label 作为 skos:altLabel\n\n'
          + '### 2b. 🚨 合并铁律（MD属性 vs DB关系 — 冲突时严格按此优先级）\n'
          + '- **匹配判定**：semanticLabel精确匹配 > domain+range表名匹配 > FK列名推导 > label关键词\n'
          + '- **IRI命名**：MD语义化英文名优先保留；DB的semanticLabel作为skos:altLabel（保留双方名字）\n'
          + '- **domain/range**：DB外键的from_table/to_table > MD描述（外键是结构性铁证，不可被MD文本覆盖）\n'
          + '- **cardinality**：DB的relationship_type > MD推断\n'
          + '- **冲突铁律**：当MD描述的domain/range与DB外键不一致时，**无条件以DB为准纠正**\n'
          + '- **MD有DB无**：保留MD属性，设低confidence(≤0.5)，标注"[未匹配DB关系]"\n'
          + '- **DB有MD无**：FOREIGN_KEY关系**必须生成**ObjectProperty（不可省略）；LLM_SEMANTIC关系confidence≥0.8时生成\n\n'
          + '### 3. 基数约束与 OWL 特征（从 relationship_type 生成）\n'
          + '- **1:1 关系** → ObjectProperty 声明为 owl:FunctionalProperty + owl:InverseFunctionalProperty\n'
          + '- **1:N 关系** → from→to 方向声明 owl:FunctionalProperty（N侧的每个个体只关联1个目标）\n'
          + '- **N:1 关系** → to→from 方向（反向）声明 owl:FunctionalProperty\n'
          + '- **M:N 关系** → 两端均不设 FunctionalProperty\n'
          + '- 基数限制写入 JSON `axioms` 数组（每项一行完整 Turtle，以 `.` 结尾），如 `:Class rdfs:subClassOf [ a owl:Restriction ; owl:onProperty :rel ; owl:maxQualifiedCardinality "1"^^xsd:nonNegativeInteger ] .`；**不要写进 ttlContent**（ttlContent 由后端生成）\n\n'
          + '### 4. hasKey（从 datasets[].primary_key 生成）⭐\n'
          + '- 如果表有 primary_key（单列/多列联合），为对应的 OWL Class 声明 owl:hasKey\n'
          + '- 语法：`:ClassName owl:hasKey ( :col1 :col2 ) .`\n\n'
          + '### 5. 数据类型精确映射（从 datasets[].fields[].datatype 生成）\n'
          + '- varchar/text/char/clob → xsd:string | integer/bigint/smallint/tinyint → xsd:integer\n'
          + '- decimal/numeric/number/double/float → xsd:decimal | timestamp/datetime → xsd:dateTime\n'
          + '- date → xsd:date | boolean/bit → xsd:boolean\n\n'
          + '### 6. 连接列映射与子属性层次\n'
          + '- from_columns 和 to_columns 中的 FK 列 → 生成对应的 DataProperty，通过 rdfs:subPropertyOf 关联到 ObjectProperty\n'
          + '- 多个关系共享相同 from/to 表但对齐不同列 → 声明通用父属性 + 子属性层次\n\n'
          + '### 7. 发现方法与置信度\n'
          + '- discovery_method = FOREIGN_KEY → confidence ≥ 0.95（最高置信度，必须包含）\n'
          + '- discovery_method = LLM_SEMANTIC → confidence 0.7-0.9\n'
          + '- discovery_method = COLUMN_MATCH → confidence 0.5-0.7\n'
          + '- discovery_method = MANUAL → confidence 按给定值\n'
          + '- 在 rdfs:comment 中标注发现方法和置信度：`"[FK发现|置信度0.95] " + 描述`\n\n'
          + '### 8. 跨数据集一致性\n'
          + '- 相同语义的 DataProperty 在不同 Class 间保持一致的 IRI 和 rdfs:range\n'
          + '- 不同 domain 的同名列（如各表的 `id`）用不同 IRI 区分\n'
          + '- 利用 hasKey 而非 owl:sameAs 建立跨数据集实体链接\n\n'
          + '### 9. 🚨 对象属性 domain/range 必填铁律（模式B最易漏，违反即生成裸声明）\n'
          + '- 每条表关系生成的 owl:ObjectProperty **必须同时**写出 rdfs:domain 和 rdfs:range，禁止留空\n'
          + '- domain = from_table 对应的 OWL Class，range = to_table 对应的 OWL Class（写全 JSON 的 domain/range 即可，ttlContent 由后端生成）\n'
          + '- 禁止把所有关系都归到同一个 domain（如全部 domain=:DayLineLoss）——按每条关系的 from_table/to_table 各自归位\n'
          + '- 若 from_table/to_table 与已生成类无法对应，也必须从「表结构定义」里查得对应类，绝不写裸 `:xxx a owl:ObjectProperty ;`\n\n'
          + '--- YAML BEGIN ---\n' + yamlSpec + '\n--- YAML END ---';
      }

      // 直接传递 fileId，由后端读取文件内容（与文件转Markdown相同的方式）
      await importFromMarkdownStream(
        selectedFileId || '',
        providerId || '',
        modelId || '',
        finalPrompt,
        selectedDomainId || '',
        (content: string) => { setStreamContent(prev => prev + content); },
        (result: OntologyExtractionResult) => {
          const safeResult: OntologyExtractionResult = {
            name: result?.name || '',
            description: result?.description || '',
            classes: Array.isArray(result?.classes) ? result.classes : [],
            objectProperties: Array.isArray(result?.objectProperties) ? result.objectProperties : [],
            dataProperties: Array.isArray(result?.dataProperties) ? result.dataProperties : [],
            individuals: Array.isArray(result?.individuals) ? result.individuals : [],
            rules: Array.isArray(result?.rules) ? result.rules : [],
            ttlContent: result?.ttlContent || '',
            // ★ 以下字段此前在 safeResult 里被丢弃：alignments 丢失会导致概念层/表结构层无法融合，
            //   shaclConstraints 丢失会导致业务约束不生效，axioms 丢失会导致 OWL 公理丢失。
            alignments: Array.isArray(result?.alignments) ? result.alignments : [],
            shaclConstraints: Array.isArray(result?.shaclConstraints) ? result.shaclConstraints : [],
            axioms: Array.isArray(result?.axioms) ? result.axioms : [],
          };
          setExtractionResult(safeResult);
          setExtractPhase('done');
          message.success('本体模型自动提取完成');
        },
        (error: string) => {
          message.error('本体提取失败: ' + error);
          setExtractPhase('paused');
        },
        abortController.signal,
        (status: string) => { setExtractStatus(status); },
        (warning: string) => { console.warn(`提取警告: ${warning}`); },
        (reasoning: string) => { setReasoningStream(prev => prev + reasoning); },
      );
    } catch (error: any) {
      if (error.name !== 'AbortError') {
        message.error('本体提取失败: ' + (error.message || '未知错误'));
        setExtractPhase('paused');
      }
    } finally {
      abortControllerRef.current = null;
    }
  };

  const handlePauseExtraction = () => {
    if (abortControllerRef.current) {
      abortControllerRef.current.abort();
      setExtractPhase('paused');
      message.info('已暂停提取');
    }
  };

  const handleRetryExtraction = () => {
    handleStartExtraction();
  };

  const handleSaveResult = async () => {
    if (!extractionResult) return;
    setSaving(true);
    try {
      // 查找源 MD 文件名
      const srcFile = mdFileList.find(f => f.id === selectedFileId);
      const sourceMdFileName = srcFile?.originalFilename || '';
      // 查找模型名称
      let sourceModelName = '';
      if (selectedModelKey) {
        const [pId, mId] = selectedModelKey.split('::');
        const provider = activeProviders.find(p => p.id === pId);
        const model = provider?.models?.find(m => m.modelId === mId);
        sourceModelName = model ? `${model.name} · ${provider?.name || ''}` : '';
      }
      await persistOntologyVersion({
        name: ontologyName.trim(),
        versionName: versionName.trim(),
        description: extractionResult.description || '',
        classes: extractionResult.classes || [],
        objectProperties: extractionResult.objectProperties || [],
        dataProperties: extractionResult.dataProperties || [],
        individuals: extractionResult.individuals || [],
        rules: extractionResult.rules || [],
        ttlContent: extractionResult.ttlContent || '',
        sourceMdFileName,
        sourceMdFileId: selectedFileId,
        sourceModelName,
        providerId: extractProvider,
        modelId: extractModelId,
        domainId: selectedDomainId || '',
        shaclConstraints: extractionResult.shaclConstraints || [],
        alignments: extractionResult.alignments || [],
        axioms: extractionResult.axioms || [],
      }, { successTitle: '本体模型保存成功' });
      setExtractModalVisible(false);
      setExtractionResult(null);
      setStreamContent('');
      setSelectedFileId('');
      setSystemPrompt('');
      setShowPromptEditor(false);
    } catch (error: any) {
      message.error('保存失败: ' + (error.message || '未知错误'));
    } finally {
      setSaving(false);
    }
  };

  // ===== TTL文件直接导入 =====
  const handleOpenImportTtlModal = () => {
    setImportTtlModalVisible(true);
    setImportTtlName('');
    setImportTtlVersionName('');
    setTtlUploadFile(null);
  };

  const handleImportTtl = async () => {
    if (!importTtlName.trim()) { message.warning('请输入本体模型名称'); return; }
    if (!ttlUploadFile) { message.warning('请选择要导入的TTL文件'); return; }
    if (!importTtlVersionName.trim()) { message.warning('请输入版本号名称'); return; }
    if (!VERSION_NAME_PATTERN.test(importTtlVersionName.trim())) {
      message.warning('版本名称仅支持中英文/数字/空格/下划线/短横线，且不超过50个字符');
      return;
    }

    setImportTtlLoading(true);
    try {
      // 先上传文件到文件管理系统（统一存储在 MinIO）
      const formData = new FormData();
      formData.append('file', ttlUploadFile);
      const currentStorageType = 'minio';
      formData.append('configJson', JSON.stringify({ storageType: currentStorageType }));
      let uploaded: FileUploadRecord;
      try {
        uploaded = await uploadFile(formData);
      } catch (e: any) {
        throw new Error('文件上传失败: ' + (e?.message || '未知错误'));
      }

      // 再调用导入接口
      let saved: any;
      try {
        saved = await importTtlFile(uploaded.id, importTtlName.trim(), importTtlVersionName.trim());
      } catch (e: any) {
        throw new Error('本体解析导入失败: ' + (e?.message || '未知错误'));
      }

      message.success(`TTL本体模型导入成功，版本 ${saved.versionName}`);
      setImportTtlModalVisible(false);
      setSelectedVersionId(saved.id);
      await loadAllVersions();
    } catch (error: any) {
      message.error(error.message || '未知错误');
    } finally {
      setImportTtlLoading(false);
    }
  };

  // ===== TTL 查看 =====
  const handleViewTtl = async (ontologyId: string) => {
    setTtlContent('');
    setTtlVisible(true);
    setTtlLoading(true);
    try {
      const content = await getTtlContent(ontologyId);
      setTtlContent(content || '暂无 TTL 内容');
    } catch {
      setTtlContent('加载失败');
    } finally {
      setTtlLoading(false);
    }
  };

  // ===== TTL 在线编辑 =====
  const handleEditTtl = async (ontologyId: string) => {
    setEditTtlId(ontologyId);
    setEditTtlContent('');
    setEditTtlVisible(true);
    setEditTtlLoading(true);
    try {
      const content = await getTtlContent(ontologyId);
      setEditTtlContent(content || '');
    } catch {
      setEditTtlContent('');
      message.error('加载TTL内容失败');
    } finally {
      setEditTtlLoading(false);
    }
  };

  const handleSaveEditTtl = async () => {
    if (!editTtlId) return;
    setEditTtlSaving(true);
    try {
      await updateTtlContent(editTtlId, editTtlContent);
      message.success('TTL文件保存成功');
      setEditTtlVisible(false);
      // 如果当前选中的版本就是编辑的版本，刷新图可视化
      if (selectedVersionId === editTtlId) {
        loadGraphData(editTtlId);
      }
      await loadAllVersions();
      // 从增量对比页发起的编辑：保存后刷新对比
      if (incrEditTarget) {
        const stage = incrCompareStage;
        setIncrEditTarget(null);
        if (stage === 'merged') {
          // 合并后阶段：按真实合并版本内容刷新原始 TTL 与结构化对比
          await refreshMergedCompare(incrBaseId, incrNewId, incrMergedVersionId);
        } else if (incrBaseId && incrNewId) {
          // 合并前阶段：重新计算预览（TTL 对比 + 结构化 + 保存载荷）
          void prepareIncrementalMerge(incrBaseId, incrNewId);
        }
      }
      // 从列表版本对比页发起的编辑：保存后重新加载两侧对比
      if (listCompareEditTarget) {
        setListCompareEditTarget(null);
        void prepareListCompare(listCompareLeftId, listCompareRightId);
      }
    } catch (e: any) {
      // 展示后端合法性校验/同步失败的具体原因
      message.error(e?.message || 'TTL文件保存失败');
    } finally {
      setEditTtlSaving(false);
    }
  };

  // ===== TTL 导出 =====
  const handleExportTtl = (ontologyId: string, name: string, versionName: string, systemVersion?: string) => {
    const displayVersion = versionName || systemVersion || '1.0.0';
    const filename = `${name || 'ontology'}_${displayVersion}.ttl`;
    const a = document.createElement('a');
    a.href = `/ontomind/api/v1/ontologies/${ontologyId}/export`;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    message.success('本体模型TTL导出成功');
  };

  // ===== MD 导出 =====
  const handleExportMd = (ontologyId: string, name: string, versionName: string, systemVersion?: string) => {
    const displayVersion = versionName || systemVersion || '1.0.0';
    const filename = `${name || 'ontology'}_${displayVersion}.md`;
    const a = document.createElement('a');
    a.href = `/ontomind/api/v1/ontologies/${ontologyId}/export-markdown`;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    message.success('本体模型 MD 文档导出成功');
  };

  // ===== 重命名 =====
  const handleOpenRename = (ver: OntologyVersion) => {
    setRenameId(ver.id);
    setRenameName(ver.name || '');
    setRenameVersionName(ver.versionName || '');
    setRenameVisible(true);
  };

  const handleSaveRename = async () => {
    if (!renameId) return;
    setRenameSaving(true);
    try {
      await renameOntologyVersion(renameId, {
        name: renameName.trim(),
        versionName: renameVersionName.trim(),
      });
      message.success('重命名成功');
      setRenameVisible(false);
      await loadAllVersions();
      if (selectedVersionId === renameId) {
        setSelectedVersionId(renameId);
      }
    } catch (e: any) {
      message.error('重命名失败: ' + (e.message || '未知错误'));
    } finally {
      setRenameSaving(false);
    }
  };

  // ===== 提取模型查看 =====
  const handleViewExtractModel = async (ontologyId: string, name: string) => {
    setExtractModelVisible(true);
    setExtractModelName(name);
    setExtractModelLoading(true);
    setExtractModelClasses([]);
    setExtractModelObjProps([]);
    setExtractModelDataProps([]);
    setExtractModelRules([]);
    setExtractModelIndividuals([]);
    try {
      const [classes, linkTypes, rules, individuals] = await Promise.all([
        getObjectTypes(ontologyId),
        getLinkTypes(ontologyId),
        getRulesByOntology(ontologyId),
        getIndividuals(ontologyId),
      ]);
      const objProps = (linkTypes || []).filter((lt: any) => {
        return lt.sourceType || lt.targetType;
      });
      const dataProps = (linkTypes || []).filter((lt: any) => {
        return !lt.sourceType && !lt.targetType;
      });
      setExtractModelClasses(classes || []);
      setExtractModelObjProps(objProps);
      setExtractModelDataProps(dataProps);
      setExtractModelRules(rules || []);
      setExtractModelIndividuals(individuals || []);
    } catch (e: any) {
      message.error('加载提取模型失败: ' + (e.message || '未知错误'));
    } finally {
      setExtractModelLoading(false);
    }
  };

  // ===== TTL 校验 & 推理验证 =====

  // 获取某层校验的 Steps 状态
  const getLayerStatus = (result: any, layerIdx: number): 'finish' | 'error' | 'wait' | 'process' => {
    if (!Array.isArray(result.layers) || result.layers.length <= layerIdx) return 'wait';
    const layer = result.layers[layerIdx];
    if (layer.passed) return 'finish';
    return 'error';
  };

  const handleOpenValidate = (ver: OntologyVersion) => {
    setValidateTarget({ id: ver.id, name: ver.name, version: ver.version, versionName: ver.versionName });
    setValidateResult(null);
    setAutoFixModalVisible(false);
    setSelectedFixIndices([]);
    setHermitResult(null);
    setPelletResult(null);
    setValidateActiveTab('validate');
    setProtegeActiveTab('graph');
    setValidateModalVisible(true);
  };

  // ===== Protégé 可视化精修 =====
  const loadProtegeData = useCallback(async (options?: { skipTtlSync?: boolean }) => {
    if (!validateTarget) return;
    setProtegeLoading(true);
    // 记住当前选中的节点/边，加载完数据后恢复（用 ref 避免闭包过期）
    const prevNodeIri = selectedNodeRef.current?.iri || selectedNodeRef.current?.id || null;
    const prevEdgeId = selectedEdgeRef.current?.id || null;
    try {
      const [classes, properties] = await Promise.all([
        getObjectTypes(validateTarget.id),
        getLinkTypes(validateTarget.id),
      ]);
      setProtegeClasses(classes || []);
      setProtegeProperties(properties || []);
      // 恢复选中：从新数据中查找同一节点
      if (prevNodeIri) {
        const found = (classes || []).find((c: any) => c.iri === prevNodeIri || c.id === prevNodeIri);
        if (found) {
          const colorIdx = (classes || []).findIndex((c: any) => c.iri === found.iri || c.id === found.id);
          setSelectedNode({ ...found, colorIndex: colorIdx >= 0 ? colorIdx : 0, color: NODE_COLORS[(colorIdx >= 0 ? colorIdx : 0) % NODE_COLORS.length] });
        } else {
          setSelectedNode(null);
        }
      }
      if (prevEdgeId) {
        const foundEdge = (properties || []).find((p: any) => p.id === prevEdgeId);
        if (foundEdge) setSelectedEdge(foundEdge);
        else setSelectedEdge(null);
      }
    } catch (e: any) {
      message.error('加载本体数据失败: ' + (e.message || '未知错误'));
    } finally {
      setProtegeLoading(false);
    }
    // 加载规则列表（仅在首次打开或手动刷新时从 TTL 同步到 DB）
    try {
      setRulesLoading(true);
      // ★ syncSwrlRules 已禁用：saveVersion 已保存完整规则，重复同步会丢失 JSON 回退规则
      const rules = await getRulesByOntology(validateTarget.id);
      setProtegeRules(rules || []);
    } catch {
      setProtegeRules([]);
    } finally {
      setRulesLoading(false);
    }
    // 加载个体（Named Individuals）通过 SPARQL 查询
    try {
      const individualsResult = await executeSparqlQuery(validateTarget.id,
        `PREFIX owl: <http://www.w3.org/2002/07/owl#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
SELECT ?individual ?label ?type WHERE {
  ?individual a owl:NamedIndividual .
  OPTIONAL { ?individual rdfs:label ?label }
  OPTIONAL { ?individual rdf:type ?type . FILTER(?type != owl:NamedIndividual) }
}`);
      const bindings = individualsResult?.bindings || [];
      // 合并同一个体可能有的多个 type
      const individualMap = new Map<string, any>();
      for (const row of bindings) {
        const iri = row.individual || '';
        if (!iri) continue;
        if (!individualMap.has(iri)) {
          individualMap.set(iri, { iri, label: row.label || '', types: [] });
        }
        if (row.type && !individualMap.get(iri)!.types.includes(row.type)) {
          individualMap.get(iri)!.types.push(row.type);
        }
      }
      setProtegeIndividuals(Array.from(individualMap.values()));
    } catch {
      setProtegeIndividuals([]);
    }
    // ★ 精修改动只写 DB（tm_object_type / tm_link_type），不会实时落盘 TTL 文件；
    //    因此在每次精修数据加载（增删改后的刷新）后，把 DB 精修数据同步回 TTL 文件，
    //    否则「下载 TTL / 实例化 / Pellet 推理」读磁盘 TTL 会拿到精修前的旧内容。
    //    skipTtlSync 用于：① 初始打开（避免多余写盘）；② 规则编辑路径（已单独 syncRulesToTtl）。
    if (!options?.skipTtlSync) {
      try {
        await regenerateTtl(validateTarget.id);
        await syncRulesToTtl(validateTarget.id).catch(() => {});
      } catch (e: any) {
        // 同步失败不阻断数据加载；下载 TTL 已由后端导出接口以 DB 为权威兜底
        console.warn('[Protege] 同步 TTL 文件失败:', e?.message || e);
      }
    }
  }, [validateTarget]);

  const renderProtegeGraph = useCallback(async () => {
    if (!protegeGraphRef.current) return;
    if (protegeGraphInstRef.current) {
      // 清理事件监听器
      const oldGraph = protegeGraphInstRef.current;
      if (oldGraph.__contextMenuClickHandler) {
        document.removeEventListener('click', oldGraph.__contextMenuClickHandler, true);
      }
      oldGraph.destroy();
      protegeGraphInstRef.current = null;
    }
    // 彻底清理容器 DOM 中的残留 canvas 元素，防止重影
    if (protegeGraphRef.current) {
      protegeGraphRef.current.innerHTML = '';
    }
    if (protegeClasses.length === 0 && protegeProperties.length === 0) return;

    try {
      const { Graph: G6Graph } = await import('@antv/g6');
      const hasInheritance = protegeClasses.some((c: any) => c.parentIri);

      // 构建颜色映射（不同对象类型使用不同颜色）
      const classColorMap: Record<string, string> = {};
      protegeClasses.forEach((cls: any, i: number) => {
        classColorMap[cls.iri || cls.id] = NODE_COLORS[i % NODE_COLORS.length];
      });

      const isMindmap = protegeViewMode === 'mindmap';

      // 构建节点 — 圆形节点
      const nodes: any[] = protegeClasses.map((cls: any, i: number) => {
        const label = cls.label || cls.iri?.split('/').pop() || `Class${i}`;
        const color = NODE_COLORS[i % NODE_COLORS.length];
        const isRoot = !cls.parentIri;

        if (isMindmap) {
          // 思维导图模式：圆形，节点内嵌标签
          const nodeSize = isRoot ? 56 : 40;
          return {
            id: cls.iri || cls.id || `class-${i}`,
            label,
            data: { ...cls, colorIndex: i, color },
            style: {
              fill: '#fff',
              stroke: color,
              lineWidth: 2.5,
              shadowColor: 'rgba(0,0,0,0.08)',
              shadowBlur: 8,
              labelText: label,
              labelFill: '#333',
              labelFontSize: isRoot ? 12 : 11,
              labelFontWeight: 'normal',
              labelLineHeight: 14,
              labelWordWrap: true,
              size: nodeSize,
            },
            type: 'circle',
          };
        }

        // 图形模式：圆形，标签居中
        const nodeSize = isRoot ? 50 : 36;
        return {
          id: cls.iri || cls.id || `class-${i}`,
          label,
          data: { ...cls, colorIndex: i, color },
          style: {
            fill: '#fff',
            stroke: color,
            lineWidth: isRoot ? 2.5 : 1.5,
            shadowColor: 'rgba(0,0,0,0.08)',
            shadowBlur: 6,
            labelText: label,
            labelFill: '#1a1a1a',
            labelFontSize: isRoot ? 14 : 12,
            labelFontWeight: isRoot ? 700 : 500,
            labelPlacement: 'center' as const,
            size: nodeSize,
          },
          type: 'circle',
        };
      });

      // 构建边：对象属性 + 继承关系
      const edges: any[] = [];
      protegeProperties.forEach((prop: any, i: number) => {
        const sourceLabel = prop.sourceType || prop.domain;
        const targetLabel = prop.targetType || prop.range;
        if (!sourceLabel || !targetLabel) return;
        const sourceNode = protegeClasses.find((c: any) =>
          c.label === sourceLabel || iriMatches(c.iri, sourceLabel)
        );
        const targetNode = protegeClasses.find((c: any) =>
          c.label === targetLabel || iriMatches(c.iri, targetLabel)
        );
        if (!sourceNode || !targetNode) return;
        const edgeColor = classColorMap[sourceNode.iri || sourceNode.id] || '#666';
        edges.push({
          id: `edge-${i}-${prop.id || i}`,
          source: sourceNode.iri || sourceNode.id,
          target: targetNode.iri || targetNode.id,
          label: prop.label || prop.iri?.split('/').pop() || '',
          data: { ...prop },
          style: {
            stroke: edgeColor,
            lineWidth: isMindmap ? 1 : 1.5,
            opacity: isMindmap ? 0.4 : 0.7,
            endArrow: true,
            endArrowFill: edgeColor,
            endArrowSize: 6,
            labelText: isMindmap ? '' : (prop.label || prop.iri?.split('/').pop() || ''),
            labelFill: '#555',
            labelFontSize: 10,
            labelAutoRotate: true,
            labelBackground: true,
            labelBackgroundFill: '#fff',
            labelBackgroundOpacity: 0.95,
            labelPadding: [2, 6, 2, 6],
            labelBackgroundRadius: 3,
          },
        });
      });

      // 继承边
      protegeClasses.forEach((cls: any, i: number) => {
        if (cls.parentIri) {
          const parentNode = protegeClasses.find((c: any) => iriMatches(c.iri, cls.parentIri) || c.label === cls.parentIri);
          if (parentNode && (parentNode.iri || parentNode.id) !== (cls.iri || cls.id)) {
            if (isMindmap) {
              // 思维导图模式：有机曲线连接
              const childColor = NODE_COLORS[i % NODE_COLORS.length];
              edges.push({
                id: `inherit-${i}`,
                source: parentNode.iri || parentNode.id,
                target: cls.iri || cls.id,
                data: { isInherit: true },
                type: 'cubic-horizontal',
                style: {
                  stroke: childColor,
                  lineWidth: 2,
                  opacity: 0.6,
                  endArrow: false,
                },
              });
            } else {
              edges.push({
                id: `inherit-${i}`,
                source: cls.iri || cls.id,
                target: parentNode.iri || parentNode.id,
                data: { isInherit: true },
                type: 'line',
                style: {
                  stroke: '#888',
                  lineWidth: 1.2,
                  lineDash: [6, 4],
                  opacity: 0.6,
                  endArrow: true,
                  endArrowSize: 10,
                  endArrowFill: '#fff',
                  endArrowStroke: '#888',
                  labelText: '',
                },
              });
            }
          }
        }
      });


      const container = protegeGraphRef.current;
      if (!container) return;

      // 获取外层滚动容器
      const scrollContainer = container.parentElement;
      const containerWidth = scrollContainer?.offsetWidth || 800;
      const containerHeight = scrollContainer?.offsetHeight || 650;

      // 根据视图模式选择布局
      let layoutConfig: any;
      if (isMindmap) {
        // 思维导图：DAG 从左到右的层次布局
        if (hasInheritance) {
          layoutConfig = {
            type: 'dagre',
            rankdir: 'LR',
            nodesep: 50,
            ranksep: 65,
            preventOverlap: true,
          };
        } else {
          layoutConfig = {
            type: 'dagre',
            rankdir: 'LR',
            nodesep: 100,
            ranksep: 165,
            preventOverlap: true,
          };
        }
      } else {
        // 本体视图：DAG 从上到下的层次布局，体现思维链
        if (hasInheritance) {
          // 有继承关系：层次布局
          layoutConfig = {
            type: 'dagre',
            rankdir: 'TB',
            nodesep: 40,
            ranksep: 55,
            preventOverlap: true,
            align: 'UL',
          };
        } else {
          // 无继承关系：dagre DAG 布局，大间距保证边线长
          layoutConfig = {
            type: 'dagre',
            rankdir: 'TB',
            nodesep: 100,
            ranksep: 165,
            preventOverlap: true,
          };
        }
      }
      layoutConfig.animate = false;

            // 计算初始画布尺寸，确保足够大以容纳所有节点
      const minCanvasSize = 600;
      const nodeSizeFactor = isMindmap ? 80 : 70;
      const estimatedSize = Math.max(minCanvasSize, Math.sqrt(protegeClasses.length) * nodeSizeFactor * 2);
      const initialWidth = Math.max(containerWidth, estimatedSize);
      const initialHeight = Math.max(containerHeight, estimatedSize);

      // 渲染前隐藏画布，避免布局计算过程中的视觉跳动
      container.style.visibility = 'hidden';

      const graph: any = new G6Graph({
        container,
        width: initialWidth,
        height: initialHeight,
        autoFit: 'view',
        animation: false,
        data: { nodes, edges },
        layout: layoutConfig,
        node: {
          style: {
            labelText: (d: any) => d.label || '',
            labelPlacement: 'center',
            cursor: 'move',
          },
          state: {
            selected: { lineWidth: 3, shadowBlur: 12, shadowColor: 'rgba(22,119,255,0.4)' },
            hover: { lineWidth: 3, shadowBlur: 12, shadowColor: 'rgba(22,119,255,0.3)' },
          },
        },
        edge: {
          type: isMindmap ? 'cubic-horizontal' : 'quadratic',
          style: { endArrow: true, cursor: 'pointer' },
          state: {
            selected: { lineWidth: 3, stroke: '#1677ff' },
            hover: { lineWidth: 2, stroke: '#1677ff' },
          },
        },
        behaviors: [
          'drag-canvas',
          {
            type: 'zoom-canvas',
            sensitivity: 2,
            trigger: 'wheel',
          },
          {
            type: 'drag-element',
            key: 'drag-element',
            enable: (evt: any) => evt.targetType === 'node',
          },
          'click-select',
          {
            type: 'create-edge',
            key: 'create-edge',
            trigger: 'click',
            style: {
              stroke: '#1677ff',
              lineWidth: 2,
              lineDash: [6, 4],
              endArrow: true,
            },
            enable: (evt: any) => {
              if (!edgeCreatingRef.current || !contextMenuNodeRef.current) return false;
              if (evt.targetType !== 'node') return false;
              return true;
            },
            onCreate: (edgeData: any) => {
              if (!contextMenuNodeRef.current) return undefined;
              if (edgeData.source !== contextMenuNodeRef.current.id) return undefined;
              return edgeData;
            },
            onFinish: (edgeData: any) => {
              const sourceId = edgeData.source;
              const targetId = edgeData.target;

              // 清除源节点的选中状态
              if (contextMenuNodeRef.current?.id) {
                graph.setElementState(contextMenuNodeRef.current.id, 'selected', false);
              }

              setEdgeDraft({ sourceId, targetId });
              setCreateEdgeModalVisible(true);
              setEdgeCreating(false);
              setContextMenuNode(null);

              // 基于关联的两个类自动推导默认值
              const sourceNode = protegeClasses.find((c: any) => c.iri === sourceId || c.id === sourceId);
              const targetNode = protegeClasses.find((c: any) => c.iri === targetId || c.id === targetId);

              const sourceLabel = sourceNode?.label || '';
              const targetLabel = targetNode?.label || '';
              const cleanLabel = (label: string) => (label || '').replace(/[^a-zA-Z0-9一-鿿]/g, '');

              const autoLabel = targetLabel ? `has${targetLabel}` : 'hasRelation';
              const autoIri = `http://ontomind.org/ontology/${validateTarget?.id}#${cleanLabel(sourceLabel)}To${cleanLabel(targetLabel)}`;
              const autoDescription = sourceLabel && targetLabel ? `${sourceLabel} 到 ${targetLabel} 的关系` : '';

              createEdgeForm.setFieldsValue({
                label: autoLabel,
                iri: autoIri,
                description: autoDescription,
              });

              // 删除临时创建的边
              setTimeout(() => {
                if (edgeData.id) graph.deleteData(edgeData.id);
              }, 100);
            },
          },
        ],
        plugins: [
          {
            type: 'tooltip',
            key: 'tooltip',
            enterable: true,
            getContent: (evt: any, items: any[]) => {
              const { targetType } = evt;
              if (!items || items.length === 0) return '';

              const item = items[0]; // 获取元素数据

              // 边的tooltip
              if (targetType === 'edge') {
                const edgeId = item.id || '';

                if (edgeId.startsWith('inherit-')) {
                  // 继承线
                  const result: string[] = ['<b style="color:#888">继承关系</b>'];
                  const sourceId = item.source;
                  const targetId = item.target;
                  const sourceClass = protegeClasses.find((c: any) => c.iri === sourceId || c.id === sourceId);
                  const targetClass = protegeClasses.find((c: any) => c.iri === targetId || c.id === targetId);
                  const sourceLabel = sourceClass?.label || sourceId?.split('/').pop() || '';
                  const targetLabel = targetClass?.label || targetId?.split('/').pop() || '';
                  result.push(`<span>${sourceLabel} 继承自 ${targetLabel}</span>`);
                  return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">${result.join('<br/>')}</div>`;
                }

                // 对象属性关系线
                const d = item.data || {};
                const result: string[] = [];
                // 显示关系名称
                if (d.label) {
                  result.push(`<b>${d.label}</b>`);
                }
                // 显示定义域→值域
                if (d.sourceType && d.targetType) {
                  result.push(`<span style="color:#888">${d.sourceType} → ${d.targetType}</span>`);
                }
                // 显示IRI
                if (d.iri) {
                  result.push(`<span style="color:#999">IRI: ${d.iri}</span>`);
                }
                // 显示描述
                if (d.description) {
                  result.push(d.description);
                }
                // 如果没有任何信息，显示默认
                if (result.length === 0) {
                  result.push('<span style="color:#888">对象属性关系</span>');
                }
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">${result.join('<br/>')}</div>`;
              }

              // 节点tooltip
              if (targetType === 'node') {
                const d = item.data || {};
                const result: string[] = [];
                // 显示类名称
                const label = d.label || item.label;
                if (label) {
                  result.push(`<b>${label}</b>`);
                }
                // 显示IRI
                if (d.iri) {
                  result.push(`<span style="color:#999">IRI: ${d.iri}</span>`);
                }
                // 显示描述
                if (d.description) {
                  result.push(d.description);
                }
                if (result.length === 0) {
                  result.push('<span style="color:#888">对象类型</span>');
                }
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">${result.join('<br/>')}</div>`;
              }

              return '';
            },
          },
          {
            type: 'contextmenu',
            key: 'contextmenu',
            trigger: 'contextmenu',
            offset: [0, 0],
            getContent: (evt: any) => {
              const { targetType } = evt;
              if (targetType !== 'node') return '';
              const nodeId = evt.target?.id || '';
              return `<ul class="g6-contextmenu-ul" style="list-style:none;padding:4px 0;margin:0;min-width:100px;">
                <li class="g6-contextmenu-li" value="add-edge" data-node-id="${nodeId}" style="padding:8px 12px;cursor:pointer;font-size:13px;">+新建关系</li>
              </ul>`;
            },
            onOpenChange: (open: boolean) => {
              setContextMenuVisible(open);
            },
          },
        ],
      });

      // 右键菜单点击处理 - 使用 document 事件委托
      const handleContextMenuClick = (evt: MouseEvent) => {
        const target = evt.target as HTMLElement;
        const value = target?.getAttribute?.('value');
        const nodeId = target?.getAttribute?.('data-node-id');
        if (value === 'add-edge' && nodeId) {
          evt.preventDefault();
          evt.stopPropagation();
          // 立即设置 ref 确保 create-edge 行为的 enable 能通过
          edgeCreatingRef.current = true;
          contextMenuNodeRef.current = { id: nodeId };
          setEdgeCreating(true);
          setContextMenuNode({ id: nodeId });
          try {
            graph.setElementState(nodeId, 'selected', true);
          } catch {}
          // 立即触发 create-edge 行为的第一阶段：从源节点引出引导线
          try {
            graph.emit('node:click', {
              targetType: 'node',
              target: { id: nodeId },
            });
          } catch {}
        }
      };

      document.addEventListener('click', handleContextMenuClick, true);

      // 保存事件处理器引用，用于清理
      (graph as any).__contextMenuClickHandler = handleContextMenuClick;

      // 画布点击取消连线创建模式
      graph.on('canvas:click', () => {
        if (edgeCreatingRef.current) {
          // 取消源节点的选中状态
          if (contextMenuNodeRef.current?.id) {
            graph.setElementState(contextMenuNodeRef.current.id, 'selected', false);
          }
          setEdgeCreating(false);
          setContextMenuNode(null);
        }
        setSelectedNode(null);
        setSelectedEdge(null);
      });

      // 监听布局完成后确保内容完整可见并居中（节点拖拽后重新布局时触发）
      graph.on('afterlayout', () => {
        try {
          if (scrollContainer) {
            graph.setSize(scrollContainer.offsetWidth, scrollContainer.offsetHeight);
          }
        } catch { /* ignore */ }
      });

      await graph.render();

      // 渲染完成后显示画布
      container.style.visibility = 'visible';

      // 监听鼠标滚轮缩放事件，同步更新状态
      graph.on('wheel', (evt: any) => {
        const zoom = graph.getZoom();
        setGraphZoom(zoom);
      });

      // 单击节点 - 仅选中，不弹编辑框
      graph.on('node:click', (evt: any) => {
        const nodeId = evt.target?.id || evt.itemId;
        const nodeData = graph.getNodeData(nodeId);
        if (nodeData?.data) {
          setSelectedNode(nodeData.data);
          setSelectedEdge(null);
        }
      });

      // 单击边 - 在右侧面板显示对象属性详情（继承线不处理）
      graph.on('edge:click', (evt: any) => {
        const edgeId = evt.target?.id || evt.itemId;
        if (!edgeId) return;

        // 继承边（ID 以 inherit- 开头）不处理
        if (edgeId.startsWith('inherit-')) {
          return;
        }

        const edgeData = graph.getEdgeData(edgeId);
        if (edgeData?.data && edgeData.data.id) {
          setSelectedEdge(edgeData.data);
          setSelectedNode(null);
        }
      });

      // 双击节点 - 弹出对象编辑框
      graph.on('node:dblclick', (evt: any) => {
        const nodeId = evt.target?.id || evt.itemId;
        const nodeData = graph.getNodeData(nodeId);
        if (nodeData?.data) {
          setSelectedNode(nodeData.data);
          setSelectedEdge(null);
          // 打开编辑类对话框
          form.setFieldsValue({
            iri: nodeData.data.iri || '',
            label: nodeData.data.label || '',
            parentIri: nodeData.data.parentIri || '',
            description: nodeData.data.description || '',
          });
          setEditClassModalVisible(true);
        }
      });

      // 双击边 - 显示关系编辑框（继承线不处理）
      graph.on('edge:dblclick', (evt: any) => {
        const edgeId = evt.target?.id || evt.itemId;
        if (!edgeId) return;

        // 继承边（ID 以 inherit- 开头）不处理
        if (edgeId.startsWith('inherit-')) {
          return;
        }

        const edgeData = graph.getEdgeData(edgeId);
        if (edgeData?.data && edgeData.data.id) {
          setSelectedEdge(edgeData.data);
          setSelectedNode(null);
          dblclickEditEdgeForm.setFieldsValue({
            label: edgeData.data.label,
            iri: edgeData.data.iri,
            description: edgeData.data.description,
          });
          setDblclickEditEdgeModalVisible(true);
        }
      });

      // 节点拖拽结束 - 保存位置到后端
      graph.on('node:dragend', async (evt: any) => {
        const nodeId = evt.target?.id || evt.itemId;
        const nodeData = graph.getNodeData(nodeId);
        if (nodeData && validateTarget) {
          // 使用数据库 id 而不是 IRI
          const dbId = nodeData.data?.id;
          if (!dbId) return;

          // 获取节点位置
          const position = { x: nodeData.data?.x || 0, y: nodeData.data?.y || 0 };

          try {
            await updateObjectPosition(validateTarget.id, dbId, position);
            message.success('位置已保存');
          } catch (e) {
            console.error('保存位置失败', e);
          }
        }
      });

      protegeGraphInstRef.current = graph;
    } catch (e) {
      console.error('G6 初始化失败:', e);
    }
  }, [protegeClasses, protegeProperties, protegeViewMode, validateTarget, createEdgeForm, dblclickEditEdgeForm, form]);

  useEffect(() => {
    if (validateTarget && protegeClasses.length >= 0) {
      renderProtegeGraph();
    }
    return () => {
      if (protegeGraphInstRef.current) {
        protegeGraphInstRef.current.destroy();
        protegeGraphInstRef.current = null;
      }
      // 彻底清理容器 DOM 中的残留 canvas 元素，防止重影
      if (protegeGraphRef.current) {
        protegeGraphRef.current.innerHTML = '';
      }
    };
  }, [validateTarget, protegeClasses, protegeProperties, renderProtegeGraph, protegeViewMode]);

  // 当详情面板显示/隐藏导致 Col 宽度变化时，调整 G6 画布大小
  useEffect(() => {
    const timer = setTimeout(() => {
      const graph = protegeGraphInstRef.current;
      const container = protegeGraphRef.current;
      if (graph && container) {
        const scrollContainer = container.parentElement;
        if (scrollContainer) {
          graph.setSize(scrollContainer.offsetWidth, scrollContainer.offsetHeight);
        }
      }
    }, 100);
    return () => clearTimeout(timer);
  }, [selectedNode, selectedEdge]);

  // 画布缩放控制
  const handleZoomIn = useCallback(() => {
    const graph = protegeGraphInstRef.current;
    if (!graph) return;
    const currentZoom = graph.getZoom();
    const newZoom = Math.min(currentZoom * 1.2, 3);
    graph.zoomTo(newZoom);
    setGraphZoom(newZoom);
  }, []);

  const handleZoomOut = useCallback(() => {
    const graph = protegeGraphInstRef.current;
    if (!graph) return;
    const currentZoom = graph.getZoom();
    const newZoom = Math.max(currentZoom / 1.2, 0.3);
    graph.zoomTo(newZoom);
    setGraphZoom(newZoom);
  }, []);

  const handleZoomReset = useCallback(() => {
    const graph = protegeGraphInstRef.current;
    if (!graph) return;
    graph.zoomTo(1);
    graph.fitView(20);
    setGraphZoom(1);
  }, []);

  // 编辑类
  // node 参数显式传入被点击的类，避免 setSelectedNode(record) 异步更新导致读取到旧的 selectedNode（类名错位）
  const handleEditClass = (node?: any) => {
    const target = node || selectedNode;
    if (!target) return;
    form.setFieldsValue({
      iri: target.iri || '',
      label: target.label || '',
      parentIri: target.parentIri || '',
      description: target.description || '',
    });
    setEditClassModalVisible(true);
  };

  const handleDeleteClass = async () => {
    if (!validateTarget || !selectedNode) return;
    const backup = { ...selectedNode };
    try {
      await deleteObjectType(validateTarget.id, selectedNode.id);
      message.success('对象类型已删除');
      setSelectedNode(null);
      await loadProtegeData();
      pushUndo(`删除「${backup.label || backup.iri?.split('/').pop() || '未命名'}」`, async () => {
        await createObjectType(validateTarget.id, { iri: backup.iri, label: backup.label || '', parentIri: backup.parentIri, description: backup.description, propertiesJson: backup.propertiesJson });
        await loadProtegeData();
      }, async () => {
        await deleteObjectType(validateTarget.id, backup.id);
        await loadProtegeData();
      });
    } catch (e: any) {
      message.error('删除失败: ' + (e.message || '未知错误'));
    }
  };

  const handleDeleteClassById = async (id: string) => {
    if (!validateTarget) return;
    try {
      await deleteObjectType(validateTarget.id, id);
      message.success('对象类型已删除');
      await loadProtegeData();
    } catch (e: any) {
      message.error('删除失败: ' + (e.message || '未知错误'));
    }
  };

  // 拖拽创建关系
  const handleCreateEdge = async () => {
    if (!validateTarget || !edgeDraft) return;
    try {
      const values = await createEdgeForm.validateFields();
      setCreateEdgeSubmitting(true);
      const sourceNode = protegeClasses.find((c: any) => c.iri === edgeDraft.sourceId);
      const targetNode = protegeClasses.find((c: any) => c.iri === edgeDraft.targetId);

      await createLinkType(validateTarget.id, {
        iri: values.iri,
        label: values.label,
        sourceType: sourceNode?.label || edgeDraft.sourceId,
        targetType: targetNode?.label || edgeDraft.targetId,
        description: values.description,
      });

      message.success('关系创建成功');
      setCreateEdgeModalVisible(false);
      createEdgeForm.resetFields();
      setEdgeDraft(null);
      await loadProtegeData();
    } catch (e: any) {
      message.error('创建失败: ' + (e.message || '未知错误'));
    } finally {
      setCreateEdgeSubmitting(false);
    }
  };

  // 双击编辑关系
  const handleDblclickEditEdge = async () => {
    if (!validateTarget || !dblclickSelectedEdge) return;
    try {
      const values = await dblclickEditEdgeForm.validateFields();
      setDblclickEditEdgeSubmitting(true);

      await updateLinkType(validateTarget.id, dblclickSelectedEdge.id, {
        label: values.label,
        iri: values.iri,
        description: values.description,
      });

      message.success('关系已更新');
      setDblclickEditEdgeModalVisible(false);
      await loadProtegeData();
    } catch (e: any) {
      message.error('更新失败: ' + (e.message || '未知错误'));
    } finally {
      setDblclickEditEdgeSubmitting(false);
    }
  };

  const handleSaveEditClass = async () => {
    if (!validateTarget || !selectedNode) return;
    const oldValues = { iri: selectedNode.iri, label: selectedNode.label, parentIri: selectedNode.parentIri || '', description: selectedNode.description || '' };
    try {
      const values = await form.validateFields();
      setEditClassSaving(true);
      await updateObjectType(validateTarget.id, selectedNode.id, values);
      message.success('对象类型更新成功');
      setEditClassModalVisible(false);
      await loadProtegeData();
      pushUndo(`编辑「${oldValues.label || oldValues.iri?.split('/').pop() || '未命名'}」`, async () => {
        await updateObjectType(validateTarget.id, selectedNode.id, oldValues);
        await loadProtegeData();
      }, async () => {
        await updateObjectType(validateTarget.id, selectedNode.id, values);
        await loadProtegeData();
      });
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('更新失败: ' + (e.message || '未知错误'));
    } finally {
      setEditClassSaving(false);
    }
  };

  // 类层次表格列定义
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const buildClassColumns = (classList: any[]): any => {
    const columns = [
      {
        title: '父类', key: 'parent', width: 180,
        render: (_: any, record: any) => {
          const pKey = record.parentIri || '__top__';
          if (pKey === '__top__') return <Tag color="gold">顶级类</Tag>;
          const parent = classList.find((c: any) => c.iri === pKey || c.label === pKey);
          const colorIdx = parent ? classList.indexOf(parent) : 0;
          return <Tag color={NODE_COLORS[Math.max(0, colorIdx) % NODE_COLORS.length]}>{parent?.label || pKey?.split('/').pop() || '-'}</Tag>;
        },
      },
      {
        title: '子类', dataIndex: 'label', key: 'label', width: 160,
        render: (text: string, record: any) => (
          <Tag color={NODE_COLORS[classList.indexOf(record) % NODE_COLORS.length]}>{text || '-'}</Tag>
        ),
      },
      {
        title: 'IRI', dataIndex: 'iri', key: 'iri', ellipsis: true, width: 200,
        render: (text: string) => <Tooltip title={text}><Text copyable style={{ fontSize: 12 }}>{text}</Text></Tooltip>,
      },
      {
        title: '描述', dataIndex: 'description', key: 'description', ellipsis: true,
        render: (text: string) => <Text type="secondary" style={{ fontSize: 12 }}>{text || '-'}</Text>,
      },
      {
        title: '操作', key: 'actions', width: 140,
        render: (_: any, record: any) => (
          <Space size="small">
            <Button size="small" type="link" onClick={() => { setSelectedNode(record); handleEditClass(record); }}>编辑</Button>
            <Popconfirm title={`确认删除类「${record.label}」？`} onConfirm={() => handleDeleteClassById(record.id)} okText="删除" cancelText="取消">
              <Button size="small" type="link" danger>删除</Button>
            </Popconfirm>
          </Space>
        ),
      },
    ];
    return { columns, dataSource: classList };
  };

  // 添加类
  const handleAddClass = () => {
    form.resetFields();
    if (validateTarget) {
      form.setFieldsValue({ iri: `http://example.org/ontology#NewClass` });
    }
    setAddClassModalVisible(true);
  };

  const handleSaveAddClass = async () => {
    if (!validateTarget) return;
    try {
      const values = await form.validateFields();
      setEditClassSaving(true);
      await createObjectType(validateTarget.id, values);
      message.success('对象类型创建成功');
      setAddClassModalVisible(false);
      await loadProtegeData();
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('创建失败: ' + (e.message || '未知错误'));
    } finally {
      setEditClassSaving(false);
    }
  };

  // 编辑关系
  // edge 参数显式传入被点击的关系，避免 setSelectedEdge(record) 异步更新导致读取到旧的 selectedEdge（关系数组下标取值错误）
  const handleEditLink = (edge?: any) => {
    const target = edge || selectedEdge;
    if (!target) return;
    linkForm.setFieldsValue({
      iri: target.iri || '',
      label: target.label || '',
      sourceType: target.sourceType || '',
      targetType: target.targetType || '',
      description: target.description || '',
    });
    setEditLinkModalVisible(true);
  };

  const handleSaveEditLink = async () => {
    if (!validateTarget || !selectedEdge) return;
    const oldValues = { iri: selectedEdge.iri, label: selectedEdge.label || '', sourceType: selectedEdge.sourceType || selectedEdge.domain || '', targetType: selectedEdge.targetType || selectedEdge.range || '', description: selectedEdge.description || '' };
    try {
      const values = await linkForm.validateFields();
      setEditLinkSaving(true);
      await updateLinkType(validateTarget.id, selectedEdge.id, values);
      message.success('关系更新成功');
      setEditLinkModalVisible(false);
      await loadProtegeData();
      pushUndo(`编辑「${oldValues.label || oldValues.iri?.split('/').pop() || '未命名'}」`, async () => {
        await updateLinkType(validateTarget.id, selectedEdge.id, oldValues);
        await loadProtegeData();
      }, async () => {
        await updateLinkType(validateTarget.id, selectedEdge.id, values);
        await loadProtegeData();
      });
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('更新失败: ' + (e.message || '未知错误'));
    } finally {
      setEditLinkSaving(false);
    }
  };

  const handleDeleteLink = async () => {
    if (!validateTarget || !selectedEdge) return;
    const backup = { ...selectedEdge };
    try {
      await deleteLinkType(validateTarget.id, selectedEdge.id);
      message.success('关系已删除');
      setSelectedEdge(null);
      await loadProtegeData();
      pushUndo(`删除「${backup.label || backup.iri?.split('/').pop() || '未命名'}」`, async () => {
        await createLinkType(validateTarget.id, { iri: backup.iri, label: backup.label || '', sourceType: backup.sourceType || backup.domain || '', targetType: backup.targetType || backup.range || '', description: backup.description || '' });
        await loadProtegeData();
      }, async () => {
        await deleteLinkType(validateTarget.id, backup.id);
        await loadProtegeData();
      });
    } catch (e: any) {
      message.error('删除失败: ' + (e.message || '未知错误'));
    }
  };

  const handleDeleteLinkById = async (id: string) => {
    if (!validateTarget) return;
    const backup = protegeProperties.find((p: any) => p.id === id);
    try {
      await deleteLinkType(validateTarget.id, id);
      message.success('关系已删除');
      await loadProtegeData();
      if (backup) {
        pushUndo(`删除「${backup.label || backup.iri?.split('/').pop() || '未命名'}」`, async () => {
          await createLinkType(validateTarget.id, { iri: backup.iri, label: backup.label || '', sourceType: backup.sourceType || backup.domain || '', targetType: backup.targetType || backup.range || '', description: backup.description || '' });
          await loadProtegeData();
        }, async () => {
          await deleteLinkType(validateTarget.id, id);
          await loadProtegeData();
        });
      }
    } catch (e: any) {
      message.error('删除失败: ' + (e.message || '未知错误'));
    }
  };

  // 添加关系
  const handleAddLink = () => {
    linkForm.resetFields();
    setAddLinkModalVisible(true);
  };

  const handleSaveAddLink = async () => {
    if (!validateTarget) return;
    try {
      const values = await linkForm.validateFields();
      setEditLinkSaving(true);
      await createLinkType(validateTarget.id, values);
      message.success('关系创建成功');
      setAddLinkModalVisible(false);
      await loadProtegeData();
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('创建失败: ' + (e.message || '未知错误'));
    } finally {
      setEditLinkSaving(false);
    }
  };

  // 导出本体视图为JPG图片（白色背景，包含图例，裁剪空白）
  const handleExportProtegeGraph = useCallback(async () => {
    const graph = protegeGraphInstRef.current;
    const container = protegeGraphRef.current;
    if (!graph || !container) {
      message.warning('请先加载本体视图');
      return;
    }

    try {
      message.loading({ content: '正在导出本体视图...', key: 'exportGraph' });

      // 按内容实际尺寸以固定物理分辨率重绘（不跟随当前 zoom），避免大图默认缩放 20% 时导出模糊
      const prep = await prepareGraphHighResExport(graph);
      const EXPORT_SCALE = prep.scale;

      try {
      // 获取G6渲染的canvas
      const canvasList = container.querySelectorAll('canvas');
      if (!canvasList || canvasList.length === 0) {
        message.error('无法获取画布元素');
        return;
      }

      // 找到主canvas（通常是最大的那个）
      let mainCanvas: HTMLCanvasElement | null = null;
      let maxArea = 0;
      for (const canvas of canvasList) {
        const htmlCanvas = canvas as HTMLCanvasElement;
        const area = htmlCanvas.width * htmlCanvas.height;
        if (area > maxArea) {
          maxArea = area;
          mainCanvas = htmlCanvas;
        }
      }

      if (!mainCanvas) {
        message.error('无法获取主画布');
        return;
      }

      // 获取原始canvas尺寸
      const origWidth = mainCanvas.width;
      const origHeight = mainCanvas.height;

      // 创建合成用 canvas（白底 + 全部 G6 画布层）
      const baseCanvas = document.createElement('canvas');
      const baseCtx = baseCanvas.getContext('2d');
      if (!baseCtx) {
        message.error('无法创建导出画布');
        return;
      }
      baseCanvas.width = origWidth;
      baseCanvas.height = origHeight;
      baseCtx.fillStyle = '#ffffff';
      baseCtx.fillRect(0, 0, baseCanvas.width, baseCanvas.height);
      canvasList.forEach((canvas: Element) => {
        const htmlCanvas = canvas as HTMLCanvasElement;
        try {
          baseCtx.drawImage(htmlCanvas, 0, 0);
        } catch { /* ignore */ }
      });

      // 按内容包围盒裁剪并统一为 4:3 画幅（白底），避免横向/纵向留白过多
      const exportCanvas = cropCanvasToAspect(baseCanvas, 4 / 3, 40 * EXPORT_SCALE);
      const exportCtx = exportCanvas.getContext('2d');
      if (!exportCtx) {
        message.error('无法创建导出画布');
        return;
      }

      // 绘制图例：常规至少 10px（主体字号 12px 的 10/12）；大图按最终画幅短边自适应放大，避免整图缩略查看时图例过小
      const legendBaseFont = Math.max(
        10 * EXPORT_SCALE,
        Math.min(exportCanvas.width, exportCanvas.height) * 0.016,
      );
      const legendScale = legendBaseFont / 12;
      exportCtx.save();
      exportCtx.scale(legendScale, legendScale);
      const legendY = 20;
      const legendX = exportCanvas.width / legendScale - 250;
      exportCtx.fillStyle = 'rgba(255,255,255,0.95)';
      exportCtx.strokeStyle = '#e0e0e0';
      exportCtx.lineWidth = 1;
      // 绘制圆角矩形（兼容性写法）
      const legendWidth = 240;
      const legendHeight = 40;
      const radius = 6;
      exportCtx.beginPath();
      exportCtx.moveTo(legendX - 10 + radius, legendY - 10);
      exportCtx.lineTo(legendX - 10 + legendWidth - radius, legendY - 10);
      exportCtx.arcTo(legendX - 10 + legendWidth, legendY - 10, legendX - 10 + legendWidth, legendY - 10 + radius, radius);
      exportCtx.lineTo(legendX - 10 + legendWidth, legendY - 10 + legendHeight - radius);
      exportCtx.arcTo(legendX - 10 + legendWidth, legendY - 10 + legendHeight, legendX - 10 + legendWidth - radius, legendY - 10 + legendHeight, radius);
      exportCtx.lineTo(legendX - 10 + radius, legendY - 10 + legendHeight);
      exportCtx.arcTo(legendX - 10, legendY - 10 + legendHeight, legendX - 10, legendY - 10 + legendHeight - radius, radius);
      exportCtx.lineTo(legendX - 10, legendY - 10 + radius);
      exportCtx.arcTo(legendX - 10, legendY - 10, legendX - 10 + radius, legendY - 10, radius);
      exportCtx.closePath();
      exportCtx.fill();
      exportCtx.stroke();

      exportCtx.font = '12px Arial';
      exportCtx.fillStyle = '#555';
      exportCtx.textBaseline = 'middle';

      // 对象图例
      exportCtx.beginPath();
      exportCtx.arc(legendX + 7, legendY + 10, 6, 0, Math.PI * 2);
      exportCtx.fillStyle = '#ffffff';
      exportCtx.fill();
      exportCtx.strokeStyle = '#1677ff';
      exportCtx.lineWidth = 2;
      exportCtx.stroke();
      exportCtx.fillStyle = '#555';
      exportCtx.fillText('对象', legendX + 20, legendY + 10);

      // 对象关系图例
      const lineX1 = legendX + 70;
      const lineX2 = legendX + 95;
      exportCtx.beginPath();
      exportCtx.moveTo(lineX1, legendY + 10);
      exportCtx.lineTo(lineX2 - 5, legendY + 10);
      exportCtx.strokeStyle = '#666';
      exportCtx.lineWidth = 1.5;
      exportCtx.stroke();
      // 箭头
      exportCtx.beginPath();
      exportCtx.moveTo(lineX2, legendY + 10);
      exportCtx.lineTo(lineX2 - 6, legendY + 6);
      exportCtx.lineTo(lineX2 - 6, legendY + 14);
      exportCtx.closePath();
      exportCtx.fillStyle = '#666';
      exportCtx.fill();
      exportCtx.fillStyle = '#555';
      exportCtx.fillText('对象关系', lineX2 + 5, legendY + 10);

      // 继承图例
      const dashX1 = legendX + 165;
      const dashX2 = legendX + 190;
      exportCtx.beginPath();
      exportCtx.setLineDash([4, 3]);
      exportCtx.moveTo(dashX1, legendY + 10);
      exportCtx.lineTo(dashX2, legendY + 10);
      exportCtx.strokeStyle = '#888';
      exportCtx.lineWidth = 1.2;
      exportCtx.stroke();
      exportCtx.setLineDash([]);
      exportCtx.fillStyle = '#555';
      exportCtx.fillText('继承', dashX2 + 5, legendY + 10);
      exportCtx.restore();

      // 导出为JPG
      const dataUrl = exportCanvas.toDataURL('image/jpeg', 0.98);

      // 创建下载链接
      const link = document.createElement('a');
      const safePart = (s: string) => s.replace(/[\\/:*?"<>|]/g, '_').trim();
      const fileBase = [validateTarget?.name, validateTarget?.versionName || validateTarget?.version]
        .filter(Boolean).map((s) => safePart(String(s))).join('-');
      link.download = `${fileBase || '本体'}-本体视图.jpg`;
      link.href = dataUrl;
      document.body.appendChild(link);
      link.click();
      document.body.removeChild(link);

      message.success({ content: '导出成功', key: 'exportGraph' });
      } finally {
        await prep.restore();
      }
    } catch (e: any) {
      console.error('导出失败:', e);
      message.error({ content: '导出失败: ' + (e.message || '未知错误'), key: 'exportGraph' });
    }
  }, [validateTarget]);

  // 导出思维导图为JPG图片（白色背景，包含图例）
  const handleExportProtegeMindmap = useCallback(async () => {
    const graph = protegeGraphInstRef.current;
    const container = protegeGraphRef.current;
    if (!graph || !container) {
      message.warning('请先加载本体视图');
      return;
    }

    try {
      message.loading({ content: '正在导出思维导图...', key: 'exportMindmap' });

      // 切换到思维导图模式
      const originalMode = protegeViewMode;
      setProtegeViewMode('mindmap');

      // 等待重新渲染
      await new Promise(resolve => setTimeout(resolve, 300));

      // 重新获取graph实例（可能已经更新）
      const currentGraph = protegeGraphInstRef.current;

      // 按内容实际尺寸以固定物理分辨率重绘（不跟随当前 zoom），避免大图默认缩放 20% 时导出模糊
      const prep = currentGraph ? await prepareGraphHighResExport(currentGraph) : null;
      const EXPORT_SCALE = prep?.scale ?? (3 * ((typeof window !== 'undefined' && window.devicePixelRatio) || 1));

      try {
      // 获取G6渲染的canvas
      const canvasList = container.querySelectorAll('canvas');
      if (!canvasList || canvasList.length === 0) {
        message.error('无法获取画布元素');
        return;
      }

      // 找到主canvas（通常是最大的那个）
      let mainCanvas: HTMLCanvasElement | null = null;
      let maxArea = 0;
      for (const canvas of canvasList) {
        const htmlCanvas = canvas as HTMLCanvasElement;
        const area = htmlCanvas.width * htmlCanvas.height;
        if (area > maxArea) {
          maxArea = area;
          mainCanvas = htmlCanvas;
        }
      }

      if (!mainCanvas) {
        message.error('无法获取主画布');
        return;
      }

      // 获取原始canvas尺寸
      const origWidth = mainCanvas.width;
      const origHeight = mainCanvas.height;

      // 创建合成用 canvas（白底 + 全部 G6 画布层）
      const baseCanvas = document.createElement('canvas');
      const baseCtx = baseCanvas.getContext('2d');
      if (!baseCtx) {
        message.error('无法创建导出画布');
        return;
      }
      baseCanvas.width = origWidth;
      baseCanvas.height = origHeight;
      baseCtx.fillStyle = '#ffffff';
      baseCtx.fillRect(0, 0, baseCanvas.width, baseCanvas.height);
      canvasList.forEach((canvas: Element) => {
        const htmlCanvas = canvas as HTMLCanvasElement;
        try {
          baseCtx.drawImage(htmlCanvas, 0, 0);
        } catch { /* ignore */ }
      });

      // 按内容包围盒裁剪并统一为 4:3 画幅（白底），避免横向/纵向留白过多
      const exportCanvas = cropCanvasToAspect(baseCanvas, 4 / 3, 40 * EXPORT_SCALE);
      const exportCtx = exportCanvas.getContext('2d');
      if (!exportCtx) {
        message.error('无法创建导出画布');
        return;
      }

      // 绘制图例：常规至少 10px（主体字号 12px 的 10/12）；大图按最终画幅短边自适应放大，避免整图缩略查看时图例过小
      const legendBaseFont = Math.max(
        10 * EXPORT_SCALE,
        Math.min(exportCanvas.width, exportCanvas.height) * 0.016,
      );
      const legendScale = legendBaseFont / 12;
      exportCtx.save();
      exportCtx.scale(legendScale, legendScale);
      const legendY = 20;
      const legendX = exportCanvas.width / legendScale - 250;
      exportCtx.fillStyle = 'rgba(255,255,255,0.95)';
      exportCtx.strokeStyle = '#e0e0e0';
      exportCtx.lineWidth = 1;
      // 绘制圆角矩形（兼容性写法）
      const legendWidth = 240;
      const legendHeight = 40;
      const radius = 6;
      exportCtx.beginPath();
      exportCtx.moveTo(legendX - 10 + radius, legendY - 10);
      exportCtx.lineTo(legendX - 10 + legendWidth - radius, legendY - 10);
      exportCtx.arcTo(legendX - 10 + legendWidth, legendY - 10, legendX - 10 + legendWidth, legendY - 10 + radius, radius);
      exportCtx.lineTo(legendX - 10 + legendWidth, legendY - 10 + legendHeight - radius);
      exportCtx.arcTo(legendX - 10 + legendWidth, legendY - 10 + legendHeight, legendX - 10 + legendWidth - radius, legendY - 10 + legendHeight, radius);
      exportCtx.lineTo(legendX - 10 + radius, legendY - 10 + legendHeight);
      exportCtx.arcTo(legendX - 10, legendY - 10 + legendHeight, legendX - 10, legendY - 10 + legendHeight - radius, radius);
      exportCtx.lineTo(legendX - 10, legendY - 10 + radius);
      exportCtx.arcTo(legendX - 10, legendY - 10, legendX - 10 + radius, legendY - 10, radius);
      exportCtx.closePath();
      exportCtx.fill();
      exportCtx.stroke();

      exportCtx.font = '12px Arial';
      exportCtx.fillStyle = '#555';
      exportCtx.textBaseline = 'middle';

      // 对象图例
      exportCtx.beginPath();
      exportCtx.arc(legendX + 7, legendY + 10, 6, 0, Math.PI * 2);
      exportCtx.fillStyle = '#ffffff';
      exportCtx.fill();
      exportCtx.strokeStyle = '#1677ff';
      exportCtx.lineWidth = 2;
      exportCtx.stroke();
      exportCtx.fillStyle = '#555';
      exportCtx.fillText('对象', legendX + 20, legendY + 10);

      // 对象关系图例
      const lineX1 = legendX + 70;
      const lineX2 = legendX + 95;
      exportCtx.beginPath();
      exportCtx.moveTo(lineX1, legendY + 10);
      exportCtx.lineTo(lineX2 - 5, legendY + 10);
      exportCtx.strokeStyle = '#666';
      exportCtx.lineWidth = 1.5;
      exportCtx.stroke();
      // 箭头
      exportCtx.beginPath();
      exportCtx.moveTo(lineX2, legendY + 10);
      exportCtx.lineTo(lineX2 - 6, legendY + 6);
      exportCtx.lineTo(lineX2 - 6, legendY + 14);
      exportCtx.closePath();
      exportCtx.fillStyle = '#666';
      exportCtx.fill();
      exportCtx.fillStyle = '#555';
      exportCtx.fillText('对象关系', lineX2 + 5, legendY + 10);

      // 继承图例
      const dashX1 = legendX + 165;
      const dashX2 = legendX + 190;
      exportCtx.beginPath();
      exportCtx.setLineDash([4, 3]);
      exportCtx.moveTo(dashX1, legendY + 10);
      exportCtx.lineTo(dashX2, legendY + 10);
      exportCtx.strokeStyle = '#888';
      exportCtx.lineWidth = 1.2;
      exportCtx.stroke();
      exportCtx.setLineDash([]);
      exportCtx.fillStyle = '#555';
      exportCtx.fillText('继承', dashX2 + 5, legendY + 10);
      exportCtx.restore();

      // 导出为JPG
      const dataUrl = exportCanvas.toDataURL('image/jpeg', 0.98);

      // 创建下载链接
      const link = document.createElement('a');
      const safePart2 = (s: string) => s.replace(/[\\/:*?"<>|]/g, '_').trim();
      const fileBase2 = [validateTarget?.name, validateTarget?.versionName || validateTarget?.version]
        .filter(Boolean).map((s) => safePart2(String(s))).join('-');
      link.download = `${fileBase2 || '本体'}-思维导图.jpg`;
      link.href = dataUrl;
      document.body.appendChild(link);
      link.click();
      document.body.removeChild(link);

      message.success({ content: '导出成功', key: 'exportMindmap' });
      } finally {
        if (prep) await prep.restore();
        // 恢复原来的视图模式
        if (originalMode !== 'mindmap') {
          setProtegeViewMode(originalMode);
        }
      }
    } catch (e: any) {
      console.error('导出失败:', e);
      message.error({ content: '导出失败: ' + (e.message || '未知错误'), key: 'exportMindmap' });
    }
  }, [protegeViewMode, validateTarget]);

  // ===== 业务规则 CRUD =====
  const handleAddRule = () => {
    ruleForm.resetFields();
    ruleForm.setFieldsValue({
      ontologyId: validateTarget?.id,
      type: 'CONDITION',
      priority: 'MEDIUM',
      confidence: 1.0,
      source: '人工',
      status: 'DRAFT',
    });
    setAddRuleModalVisible(true);
  };

  const handleSaveAddRule = async () => {
    if (!validateTarget) return;
    try {
      const values = await ruleForm.validateFields();
      setRuleSaving(true);
      await createRule({ ...values, ontologyId: validateTarget.id });
      await syncRulesToTtl(validateTarget.id).catch(() => {});
      message.success('规则创建成功');
      setAddRuleModalVisible(false);
      await loadProtegeData({ skipTtlSync: true });
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('创建失败: ' + (e.message || '未知错误'));
    } finally {
      setRuleSaving(false);
    }
  };

  // ===== 数据属性添加 =====
  const handleAddDataProperty = (classId?: string) => {
    dataPropForm.resetFields();
    dataPropForm.setFieldsValue({ range: 'xsd:string', domainClassId: classId || undefined });
    setAddDataPropModalVisible(true);
  };

  const handleSaveAddDataProperty = async () => {
    if (!validateTarget) return;
    try {
      const values = await dataPropForm.validateFields();
      const classId = values.domainClassId;
      const selectedClass = protegeClasses.find((c: any) => c.id === classId || c.iri === classId);
      if (!selectedClass) {
        message.error('未找到对应的类');
        return;
      }
      setDataPropSaving(true);

      // Parse existing propertiesJson and append new entry
      let existingProps: any[] = [];
      if (selectedClass.propertiesJson) {
        try {
          existingProps = typeof selectedClass.propertiesJson === 'string'
            ? JSON.parse(selectedClass.propertiesJson)
            : [...(selectedClass.propertiesJson || [])];
        } catch { /* ignore */ }
      }
      const newProp = {
        iri: values.iri,
        label: values.label,
        range: values.range || 'xsd:string',
        description: values.description || '',
        domain: selectedClass.iri || '',
      };
      existingProps.push(newProp);
      await updateObjectType(validateTarget.id, selectedClass.id, {
        propertiesJson: JSON.stringify(existingProps),
      });
      message.success('数据属性添加成功');
      setAddDataPropModalVisible(false);
      await loadProtegeData();
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('添加失败: ' + (e.message || '未知错误'));
    } finally {
      setDataPropSaving(false);
    }
  };

  // ===== 数据属性编辑 =====
  const handleEditDataProperty = (prop: any, classId: string) => {
    setEditingDataProp(prop);
    setEditingDataPropClassId(classId);
    dataPropForm.setFieldsValue({
      domainClassId: classId,
      iri: prop.iri || '',
      label: prop.label || '',
      range: prop.range || 'xsd:string',
      description: prop.description || '',
    });
    setEditDataPropModalVisible(true);
  };

  const handleSaveEditDataProperty = async () => {
    if (!validateTarget || !editingDataProp) return;
    try {
      const values = await dataPropForm.validateFields();
      const classId = editingDataPropClassId;
      const selectedClass = protegeClasses.find((c: any) => c.id === classId || c.iri === classId);
      if (!selectedClass) {
        message.error('未找到对应的类');
        return;
      }
      setDataPropSaving(true);

      // Parse existing propertiesJson
      let existingProps: any[] = [];
      if (selectedClass.propertiesJson) {
        try {
          existingProps = typeof selectedClass.propertiesJson === 'string'
            ? JSON.parse(selectedClass.propertiesJson)
            : [...(selectedClass.propertiesJson || [])];
        } catch { /* ignore */ }
      }

      // Find and update the target property (match by iri since that's the stable identifier)
      const targetIri = editingDataProp.iri;
      const idx = existingProps.findIndex((p: any) => p.iri === targetIri);
      if (idx >= 0) {
        existingProps[idx] = {
          // 保留 domain 等既有字段，避免精修后导出 TTL 丢失 rdfs:domain 声明
          ...existingProps[idx],
          iri: values.iri,
          label: values.label,
          range: values.range || 'xsd:string',
          description: values.description || '',
        };
      }
      await updateObjectType(validateTarget.id, selectedClass.id, {
        propertiesJson: JSON.stringify(existingProps),
      });
      message.success('数据属性更新成功');
      setEditDataPropModalVisible(false);
      setEditingDataProp(null);
      setEditingDataPropClassId('');
      await loadProtegeData();
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('更新失败: ' + (e.message || '未知错误'));
    } finally {
      setDataPropSaving(false);
    }
  };

  const handleDeleteDataProperty = async (prop: any, classId: string) => {
    if (!validateTarget) return;
    const backup = { ...prop };
    try {
      const selectedClass = protegeClasses.find((c: any) => c.id === classId || c.iri === classId);
      if (!selectedClass) {
        message.error('未找到对应的类');
        return;
      }
      setDataPropSaving(true);

      // Parse existing propertiesJson
      let existingProps: any[] = [];
      if (selectedClass.propertiesJson) {
        try {
          existingProps = typeof selectedClass.propertiesJson === 'string'
            ? JSON.parse(selectedClass.propertiesJson)
            : [...(selectedClass.propertiesJson || [])];
        } catch { /* ignore */ }
      }

      // Remove the target property
      const targetIri = prop.iri;
      const filteredProps = existingProps.filter((p: any) => p.iri !== targetIri);
      await updateObjectType(validateTarget.id, selectedClass.id, {
        propertiesJson: JSON.stringify(filteredProps),
      });
      message.success('数据属性已删除');
      await loadProtegeData();
      pushUndo(`删除「${backup.label || backup.iri?.split('/').pop() || '未命名'}」`, async () => {
        await updateObjectType(validateTarget.id, classId, {
          propertiesJson: JSON.stringify(existingProps),
        });
        await loadProtegeData();
      }, async () => {
        await updateObjectType(validateTarget.id, classId, {
          propertiesJson: JSON.stringify(filteredProps),
        });
        await loadProtegeData();
      });
    } catch (e: any) {
      message.error('删除失败: ' + (e.message || '未知错误'));
    } finally {
      setDataPropSaving(false);
    }
  };

  // ===== 继承类(subClassOf)管理 =====
  const handleAddSubClassOf = () => {
    setEditingSubClassRecord(null);
    subClassForm.resetFields();
    setAddSubClassModalVisible(true);
  };

  const handleEditSubClassOf = (record: any) => {
    setEditingSubClassRecord(record);
    subClassForm.setFieldsValue({
      childIri: record.childIri || record.childId,
      parentIri: record.parentIri || '',
    });
    setAddSubClassModalVisible(true);
  };

  const handleSaveAddSubClassOf = async () => {
    if (!validateTarget) return;
    try {
      const values = await subClassForm.validateFields();
      const childIri = values.childIri;
      const parentIri = values.parentIri;
      if (!parentIri) {
        message.warning('请选择父类');
        return;
      }
      const selectedClass = protegeClasses.find((c: any) => c.iri === childIri || c.id === childIri);
      if (!selectedClass) {
        message.error('未找到对应的子类');
        return;
      }
      // 编辑模式：跳过"已有父类"的确认（用户正在主动修改）
      if (!editingSubClassRecord && selectedClass.parentIri && selectedClass.parentIri !== parentIri) {
        // 已经有父类，确认是否覆盖
        try {
          await new Promise<void>((resolve, reject) => {
            Modal.confirm({
              title: '确认修改继承关系',
              content: `该类已继承自 "${protegeClasses.find((c: any) => iriMatches(c.iri, selectedClass.parentIri))?.label || selectedClass.parentIri}"，是否修改为新的父类？`,
              okText: '确认修改',
              cancelText: '取消',
              onOk: () => resolve(),
              onCancel: () => reject(new Error('cancel')),
            });
          });
        } catch { return; }
      }
      setSubClassSaving(true);
      await updateObjectType(validateTarget.id, selectedClass.id, { parentIri });
      message.success(editingSubClassRecord ? '继承关系更新成功' : '继承关系添加成功');
      setAddSubClassModalVisible(false);
      setEditingSubClassRecord(null);
      await loadProtegeData();
    } catch (e: any) {
      if (e.errorFields) return;
      if (e.message === 'cancel') return;
      message.error((editingSubClassRecord ? '更新' : '添加') + '失败: ' + (e.message || '未知错误'));
    } finally {
      setSubClassSaving(false);
    }
  };

  const handleDeleteSubClassOf = async (record: any) => {
    if (!validateTarget) return;
    try {
      const selectedClass = protegeClasses.find((c: any) => c.iri === record.childIri || c.id === record.childIri);
      if (!selectedClass) {
        message.error('未找到对应的类');
        return;
      }
      await new Promise<void>((resolve, reject) => {
        Modal.confirm({
          title: '确认删除继承关系',
          content: `确定要删除 "${record.childLabel}" 到 "${record.parentLabel}" 的继承关系吗？`,
          okText: '确认删除',
          cancelText: '取消',
          okButtonProps: { danger: true },
          onOk: () => resolve(),
          onCancel: () => reject(new Error('cancel')),
        });
      });
      await updateObjectType(validateTarget.id, selectedClass.id, { parentIri: '' });
      message.success('继承关系已删除');
      await loadProtegeData();
    } catch (e: any) {
      if (e.message === 'cancel') return;
      message.error('删除失败: ' + (e.message || '未知错误'));
    }
  };

  const handleEditRule = (rule: any) => {
    setSelectedRule(rule);
    ruleForm.setFieldsValue({
      name: rule.name || '',
      description: rule.description || '',
      type: rule.type || 'CONDITION',
      priority: rule.priority || 'MEDIUM',
      conditionJson: rule.conditionJson || '',
      actionJson: rule.actionJson || '',
      swrlRule: rule.swrlRule || '',
      source: rule.source || '人工',
      confidence: rule.confidence ?? 1.0,
    });
    setEditRuleModalVisible(true);
  };

  const handleSaveEditRule = async () => {
    if (!selectedRule || !validateTarget) return;
    try {
      const values = await ruleForm.validateFields();
      setRuleSaving(true);
      await updateRule(selectedRule.id, values);
      await syncRulesToTtl(validateTarget.id).catch(() => {});
      message.success('规则更新成功');
      setEditRuleModalVisible(false);
      setSelectedRule(null);
      await loadProtegeData({ skipTtlSync: true });
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('更新失败: ' + (e.message || '未知错误'));
    } finally {
      setRuleSaving(false);
    }
  };

  const handleDeleteRule = async (id: string) => {
    if (!validateTarget) return;
    try {
      await deleteRule(id);
      await syncRulesToTtl(validateTarget.id).catch(() => {});
      message.success('规则已删除');
      await loadProtegeData({ skipTtlSync: true });
    } catch (e: any) {
      message.error('删除失败: ' + (e.message || '未知错误'));
    }
  };

  const handleToggleRuleStatus = async (rule: any) => {
    if (!validateTarget) return;
    try {
      if (rule.status === 'ACTIVE') {
        await deactivateRule(rule.id);
      } else {
        await activateRule(rule.id);
      }
      await syncRulesToTtl(validateTarget.id).catch(() => {});
      message.success(rule.status === 'ACTIVE' ? '规则已停用' : '规则已激活');
      await loadProtegeData({ skipTtlSync: true });
    } catch (e: any) {
      message.error('操作失败: ' + (e.message || '未知错误'));
    }
  };

  const handleRunValidate = async () => {
    if (!validateTarget) return;
    setValidateLoading(true);
    setValidateResult(null);
    try {
      const result = await validateOntology(validateTarget.id);
      setValidateResult(result);
    } catch (e: any) {
      message.error('校验失败: ' + (e.message || '未知错误'));
    } finally {
      setValidateLoading(false);
    }
  };

  const handleHermitReason = async () => {
    if (!validateTarget) return;
    setHermitLoading(true);
    setHermitResult(null);
    try {
      const result = await hermitReason(validateTarget.id);
      if (!result) {
        setHermitResult({ error: true, message: '后端返回数据为空' });
        message.error('Pellet 推理失败: 后端返回数据为空');
        return;
      }
      // 确保 result 是对象而不是字符串
      if (typeof result === 'string') {
        setHermitResult({ error: true, message: result });
        return;
      }
      console.log('[Pellet] 推理结果:', result);
      setHermitResult(result);
    } catch (e: any) {
      setHermitResult({ error: true, message: e.message || '推理失败' });
      message.error('Pellet 推理失败: ' + (e.message || '未知错误'));
    } finally {
      setHermitLoading(false);
    }
  };

  const handlePelletReason = async () => {
    if (!validateTarget) return;
    setPelletLoading(true);
    setPelletResult(null);
    try {
      const result = await pelletReason(validateTarget.id);
      if (!result) {
        setPelletResult({ error: true, message: '后端返回数据为空' });
        message.error('Pellet 推理失败: 后端返回数据为空');
        return;
      }
      if (typeof result === 'string') {
        setPelletResult({ error: true, message: result });
        return;
      }
      console.log('[Pellet] 推理结果:', result);
      setPelletResult(result);
    } catch (e: any) {
      setPelletResult({ error: true, message: e.message || '推理失败' });
      message.error('Pellet 推理失败: ' + (e.message || '未知错误'));
    } finally {
      setPelletLoading(false);
    }
  };


  const handleExportForProtege = () => {
    if (!validateTarget) return;
    const filename = `${validateTarget.name || 'ontology'}_${validateTarget.versionName || validateTarget.version}.ttl`;
    const a = document.createElement('a');
    a.href = `/ontomind/api/v1/ontologies/${validateTarget.id}/export`;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    message.success('TTL 文件已导出，可直接用 Protégé 打开进行精修');
  };

  const handleSaveTtl = async () => {
    if (!validateTarget) return;
    setProtegeSaving(true);
    try {
      await regenerateTtl(validateTarget.id);
      message.success('TTL 文件已从当前精修数据重新生成并保存');
    } catch (e: any) {
      message.error('保存 TTL 失败: ' + (e.message || '未知错误'));
    } finally {
      setProtegeSaving(false);
    }
  };

  // ===== 删除本体 =====
  const handleDelete = async (version: OntologyVersion) => {
    try {
      await deleteOntology(version.id);
      message.success('删除成功');
      if (selectedVersionId === version.id) {
        setSelectedVersionId('');
      }
      await loadAllVersions();
    } catch {
      // 错误消息已由 axios 拦截器统一展示，此处仅做静默处理
    }
  };

  const handleBatchDelete = () => {
    if (selectedRowKeys.length === 0) {
      message.warning('请先勾选要删除的本体版本');
      return;
    }
    Modal.confirm({
      title: '确认批量删除',
      content: `已选择 ${selectedRowKeys.length} 个本体版本，删除后将移除版本相关的类、属性、规则等数据，确认删除吗？`,
      okText: '确认删除',
      cancelText: '取消',
      okButtonProps: { danger: true },
      onOk: async () => {
        try {
          const result = await batchDeleteOntologies(selectedRowKeys as string[]);
          if (result.failed > 0) {
            message.warning(`删除完成：成功 ${result.deleted} 个，失败 ${result.failed} 个`);
          } else {
            message.success(`已成功删除 ${result.deleted} 个版本`);
          }
          setSelectedRowKeys([]);
          if (selectedVersionId && selectedRowKeys.includes(selectedVersionId)) {
            setSelectedVersionId('');
          }
          await loadAllVersions();
        } catch {
          // 错误消息已由 axios 拦截器统一展示
        }
      },
    });
  };

  // ===== 图谱可视化 =====
  const renderGraphViz = useCallback(async (classes: any[], properties: any[]) => {
    const seq = ++graphRenderSeqRef.current;
    if (!graphContainerRef.current) return;
    if (graphResizeObserverRef.current) {
      graphResizeObserverRef.current.disconnect();
      graphResizeObserverRef.current = null;
    }
    if (graphRef.current) {
      graphRef.current.destroy();
      graphRef.current = null;
    }
    // 彻底清理容器 DOM 中的残留 canvas 元素，防止重影
    if (graphContainerRef.current) {
      graphContainerRef.current.innerHTML = '';
    }
    if (classes.length === 0 && properties.length === 0) return;

    try {
      const { Graph: G6Graph } = await import('@antv/g6');
      // 动态加载期间又发起了新的渲染，本次直接放弃
      if (seq !== graphRenderSeqRef.current) return;
      const hasInheritance = classes.some((c: any) => c.parentIri);

      const classColorMap: Record<string, string> = {};
      classes.forEach((cls: any, i: number) => {
        classColorMap[cls.iri || cls.id] = NODE_COLORS[i % NODE_COLORS.length];
      });

      const isMindmap = browseViewMode === 'mindmap';

      // 构建节点
      const nodes: any[] = classes.map((cls: any, i: number) => {
        const label = cls.label || cls.iri?.split('/').pop() || `Class${i}`;
        const color = NODE_COLORS[i % NODE_COLORS.length];
        const isRoot = !cls.parentIri;

        if (isMindmap) {
          const nodeSize = isRoot ? 56 : 40;
          return {
            id: cls.iri || cls.id || `class-${i}`,
            label,
            data: { ...cls, colorIndex: i, color },
            style: {
              fill: '#fff',
              stroke: color,
              lineWidth: 2.5,
              shadowColor: 'rgba(0,0,0,0.08)',
              shadowBlur: 8,
              labelText: label,
              labelFill: '#333',
              labelFontSize: isRoot ? 12 : 11,
              labelFontWeight: 'normal',
              labelLineHeight: 14,
              labelWordWrap: true,
              size: nodeSize,
            },
            type: 'circle',
          };
        }

        // 图形模式
        const nodeSize = isRoot ? 50 : 36;
        return {
          id: cls.iri || cls.id || `class-${i}`,
          label,
          data: { ...cls, colorIndex: i },
          style: {
            fill: '#fff',
            stroke: color,
            lineWidth: isRoot ? 2.5 : 1.5,
            shadowColor: 'rgba(0,0,0,0.08)',
            shadowBlur: 6,
            labelText: label,
            labelFill: '#1a1a1a',
            labelFontSize: isRoot ? 14 : 12,
            labelFontWeight: isRoot ? 700 : 500,
            labelPlacement: 'center' as const,
            size: nodeSize,
          },
          type: 'circle',
        };
      });

      // 构建边：对象属性 + 继承关系
      const edges: any[] = [];

      properties.forEach((prop: any, i: number) => {
        const sourceLabel = prop.sourceType || prop.domain;
        const targetLabel = prop.targetType || prop.range;
        if (!sourceLabel || !targetLabel) return;
        const sourceNode = classes.find((c: any) =>
          c.label === sourceLabel || iriMatches(c.iri, sourceLabel)
        );
        const targetNode = classes.find((c: any) =>
          c.label === targetLabel || iriMatches(c.iri, targetLabel)
        );
        if (!sourceNode || !targetNode) return;
        const edgeColor = classColorMap[sourceNode.iri || sourceNode.id] || '#666';
        edges.push({
          id: `edge-${i}-${prop.id || i}`,
          source: sourceNode.iri || sourceNode.id,
          target: targetNode.iri || targetNode.id,
          label: prop.label || prop.iri?.split('/').pop() || '',
          data: { ...prop },
          style: {
            stroke: edgeColor,
            lineWidth: isMindmap ? 1 : 1.5,
            opacity: isMindmap ? 0.4 : 0.7,
            endArrow: true,
            endArrowFill: edgeColor,
            endArrowSize: 6,
            labelText: isMindmap ? '' : (prop.label || prop.iri?.split('/').pop() || ''),
            labelFill: '#555',
            labelFontSize: 10,
            labelAutoRotate: true,
            labelBackground: true,
            labelBackgroundFill: '#fff',
            labelBackgroundOpacity: 0.95,
            labelPadding: [2, 6, 2, 6],
            labelBackgroundRadius: 3,
          },
        });
      });

      // 继承边
      classes.forEach((cls: any, i: number) => {
        if (cls.parentIri) {
          const parentNode = classes.find((c: any) => iriMatches(c.iri, cls.parentIri) || c.label === cls.parentIri);
          if (parentNode && (parentNode.iri || parentNode.id) !== (cls.iri || cls.id)) {
            if (isMindmap) {
              const childColor = NODE_COLORS[i % NODE_COLORS.length];
              edges.push({
                id: `inherit-${i}`,
                source: parentNode.iri || parentNode.id,
                target: cls.iri || cls.id,
                data: { isInherit: true },
                type: 'cubic-horizontal',
                style: {
                  stroke: childColor,
                  lineWidth: 2,
                  opacity: 0.6,
                  endArrow: false,
                },
              });
            } else {
              edges.push({
                id: `inherit-${i}`,
                source: cls.iri || cls.id,
                target: parentNode.iri || parentNode.id,
                data: { isInherit: true },
                type: 'line',
                style: {
                  stroke: '#888',
                  lineWidth: 1.2,
                  lineDash: [6, 4],
                  opacity: 0.6,
                  endArrow: true,
                  endArrowSize: 10,
                  endArrowFill: '#fff',
                  endArrowStroke: '#888',
                  labelText: '',
                },
              });
            }
          }
        }
      });


      const container = graphContainerRef.current;
      if (!container) return;

      let layoutConfig: any;
      if (isMindmap) {
        if (hasInheritance) {
          layoutConfig = {
            type: 'dagre',
            rankdir: 'LR',
            nodesep: 50,
            ranksep: 65,
            preventOverlap: true,
          };
        } else {
          layoutConfig = {
            type: 'dagre',
            rankdir: 'LR',
            nodesep: 100,
            ranksep: 165,
            preventOverlap: true,
          };
        }
      } else {
        layoutConfig = hasInheritance
          ? { type: 'dagre', rankdir: 'TB', nodesep: 40, ranksep: 55, preventOverlap: true }
          : { type: 'dagre', rankdir: 'TB', nodesep: 100, ranksep: 165, preventOverlap: true };
      }
      layoutConfig.animate = false;

      // 获取外层滚动容器（用 client 尺寸，排除边框/滚动条，避免画布比容器大 2px）
      const scrollContainer = container.parentElement;
      const containerWidth = scrollContainer?.clientWidth || 800;
      const containerHeight = scrollContainer?.clientHeight || 600;

      // 画布尺寸始终与可视容器一致，整体内容通过 fitView 缩放到视口内，
      // 避免画布撑大后内容溢出到右侧、需要横向拖动才能看到
      const initialWidth = containerWidth;
      const initialHeight = containerHeight;

      // 渲染前隐藏画布，避免布局计算过程中的视觉跳动
      container.style.visibility = 'hidden';

      // 初始画布尺寸设为容器尺寸
      const graph: any = new G6Graph({
        container,
        width: initialWidth,
        height: initialHeight,
        autoFit: 'view',
        animation: false,
        data: { nodes, edges },
        layout: layoutConfig,
        node: {
          style: {
            labelText: (d: any) => d.label || '',
            labelPlacement: 'center',
            cursor: 'move',
          },
          state: {
            selected: { lineWidth: 3, shadowBlur: 12, shadowColor: 'rgba(22,119,255,0.4)' },
            hover: { lineWidth: 3, shadowBlur: 12, shadowColor: 'rgba(22,119,255,0.3)' },
          },
        },
        edge: {
          type: isMindmap ? 'cubic-horizontal' : 'quadratic',
          style: { endArrow: true, cursor: 'pointer' },
          state: {
            selected: { lineWidth: 3, stroke: '#1677ff' },
            hover: { lineWidth: 2, stroke: '#1677ff' },
          },
        },
        behaviors: [
          'drag-canvas',
          'zoom-canvas',
          {
            type: 'drag-element',
            key: 'drag-element',
            enable: (evt: any) => evt.targetType === 'node',
          },
          'click-select',
        ],
        plugins: [
          {
            type: 'tooltip',
            key: 'tooltip',
            enterable: true,
            getContent: (evt: any, items: any[]) => {
              const { targetType } = evt;
              if (!items || items.length === 0) return '';

              const item = items[0];

              // 边的tooltip
              if (targetType === 'edge') {
                const edgeId = item.id || '';

                if (edgeId.startsWith('inherit-')) {
                  // 继承线
                  const result: string[] = ['<b style="color:#888">继承关系</b>'];
                  const sourceId = item.source;
                  const targetId = item.target;
                  const sourceClass = classes.find((c: any) => c.iri === sourceId || c.id === sourceId);
                  const targetClass = classes.find((c: any) => c.iri === targetId || c.id === targetId);
                  const sourceLabel = sourceClass?.label || sourceId?.split('/').pop() || '';
                  const targetLabel = targetClass?.label || targetId?.split('/').pop() || '';
                  result.push(`<span>${sourceLabel} 继承自 ${targetLabel}</span>`);
                  return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">${result.join('<br/>')}</div>`;
                }

                // 对象属性关系线
                const d = item.data || {};
                const result: string[] = [];
                if (d.label) result.push(`<b>${d.label}</b>`);
                if (d.sourceType && d.targetType) result.push(`<span style="color:#888">${d.sourceType} → ${d.targetType}</span>`);
                if (d.iri) result.push(`<span style="color:#999">IRI: ${d.iri}</span>`);
                if (d.description) result.push(d.description);
                if (result.length === 0) result.push('<span style="color:#888">对象属性关系</span>');
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">${result.join('<br/>')}</div>`;
              }

              // 节点tooltip
              if (targetType === 'node') {
                const d = item.data || {};
                const result: string[] = [];
                const label = d.label || item.label;
                if (label) result.push(`<b>${label}</b>`);
                if (d.iri) result.push(`<span style="color:#999">IRI: ${d.iri}</span>`);
                if (d.description) result.push(d.description);
                if (result.length === 0) result.push('<span style="color:#888">对象类型</span>');
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">${result.join('<br/>')}</div>`;
              }

              return '';
            },
          },
        ],
      });

      await graph.render();

      // 渲染期间又发起了新的渲染：销毁本次实例，避免与新图/新监听并存
      if (seq !== graphRenderSeqRef.current) {
        graph.destroy();
        return;
      }

      // 渲染完成后显示画布
      container.style.visibility = 'visible';

      // 渲染后把整张图缩放到视口内，保证内容默认完整可见
      const fitToViewport = () => {
        try {
          graph.fitView(40);
        } catch { /* ignore */ }
      };

      // 首屏立即适配一次（布局完成事件可能早于监听注册）
      fitToViewport();

      // 监听布局完成后重新适配（节点拖拽后重新布局时）
      graph.on('afterlayout', fitToViewport);

      // 容器尺寸变化（拖拽分隔条、折叠侧边栏等）时同步画布并保持整体可见
      if (scrollContainer) {
        const ro = new ResizeObserver(() => {
          try {
            graph.setSize(scrollContainer.clientWidth, scrollContainer.clientHeight);
            graph.fitView(40);
          } catch { /* ignore */ }
        });
        ro.observe(scrollContainer);
        graphResizeObserverRef.current = ro;
      }

      graphRef.current = graph;
    } catch (e) {
      // 被新渲染取代导致的异常不重复报错
      if (seq === graphRenderSeqRef.current) {
        console.error('G6 初始化失败:', e);
      }
    }
  }, [browseViewMode]);

  const loadGraphData = useCallback(async (ontologyId: string) => {
    if (!ontologyId) return;
    setGraphLoading(true);
    try {
      const [classes, properties] = await Promise.all([
        getObjectTypes(ontologyId),
        getLinkTypes(ontologyId),
      ]);
      setBrowseClasses(classes || []);
      setBrowseProperties(properties || []);
      // 不在此处直接调用 renderGraphViz，因为 graphLoading=true 时画布 DOM 被卸载
      // 由下方 useEffect 在 browseClasses 更新且画布挂载后触发渲染
    } catch (e: any) {
      console.error('加载本体数据失败:', e);
      message.error('加载本体数据失败');
    } finally {
      setGraphLoading(false);
    }
  }, []);

  useEffect(() => {
    if (selectedVersionId) {
      loadGraphData(selectedVersionId);
    }
  }, [selectedVersionId, loadGraphData]);

  // 数据加载完成或切换视图模式时重新渲染（此时 graphLoading=false，画布已挂载）
  useEffect(() => {
    if (browseClasses.length > 0 && graphContainerRef.current) {
      renderGraphViz(browseClasses, browseProperties);
    }
  }, [browseClasses, browseViewMode, renderGraphViz]);

  // 按名称分组版本（支持搜索过滤）
  const groupedVersions: Record<string, OntologyVersion[]> = {};
  allVersions.forEach(v => {
    if (!groupedVersions[v.name]) groupedVersions[v.name] = [];
    groupedVersions[v.name].push(v);
  });
  const allOntologyNames = Object.keys(groupedVersions).sort();
  // 搜索过滤：按本体名称、描述、版本名匹配
  const filteredNames = allOntologyNames.filter(name => {
    if (!searchText.trim()) return true;
    const kw = searchText.toLowerCase().trim();
    const group = groupedVersions[name];
    return name.toLowerCase().includes(kw) ||
      group.some(v =>
        (v.description && v.description.toLowerCase().includes(kw)) ||
        (v.versionName && v.versionName.toLowerCase().includes(kw)) ||
        (v.sourceModelName && v.sourceModelName.toLowerCase().includes(kw))
      );
  });
  const ontologyNames = filteredNames;
  // 搜索时，组内也过滤匹配的版本
  const filteredGroupedVersions: Record<string, OntologyVersion[]> = {};
  if (searchText.trim()) {
    const kw = searchText.toLowerCase().trim();
    filteredNames.forEach(name => {
      const group = groupedVersions[name];
      filteredGroupedVersions[name] = group.filter(v =>
        name.toLowerCase().includes(kw) ||
        (v.description && v.description.toLowerCase().includes(kw)) ||
        (v.versionName && v.versionName.toLowerCase().includes(kw)) ||
        (v.sourceModelName && v.sourceModelName.toLowerCase().includes(kw))
      );
    });
  }

  // 客户端分页：每页显示 N 个本体组
  const totalPages = Math.ceil(ontologyNames.length / ontologyGroupsPerPage);
  const safePage = Math.min(ontologyListPage, Math.max(1, totalPages));
  const startIdx = (safePage - 1) * ontologyGroupsPerPage;
  const pagedNames = ontologyNames.slice(startIdx, startIdx + ontologyGroupsPerPage);

  const selectedVersion = allVersions.find(v => v.id === selectedVersionId);
  // 原始 TTL 对比数据（保存后才有两侧 TTL；按引用缓存，避免无关渲染重复计算）
  const incrTtlDiff = useMemo(
    () => (incrTtlCompare ? buildTtlDiff(incrTtlCompare.base, incrTtlCompare.merged) : null),
    [incrTtlCompare],
  );

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: 'calc(100vh - 88px)', marginTop: -12 }}>
      <div style={{ flexShrink: 0 }}>
      <Title level={4} style={{ marginBottom: 4 }}>本体自动构建</Title>
      <Text type="secondary" style={{ marginBottom: 0, display: 'block' }}>
        支持 Markdown 自动提取本体模型（W3C OWL2），多版本管理和本体可视化。
      </Text>

      {/* 使用说明 */}
      <Card size="small" style={{ marginTop: 8 }} styles={{ body: { padding: '10px 16px' } }}>
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12, flexWrap: 'wrap' }}>
          <Space size={8}>
            <InfoCircleOutlined style={{ color: '#1677ff' }} />
            <Text strong>使用说明</Text>
          </Space>
          <Button type="link" size="small" onClick={() => setGuideCollapsed(v => !v)}>
            {guideCollapsed ? '展开' : '收起'}
          </Button>
        </div>
        {!guideCollapsed && (
          <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(300px, 1fr))', gap: 12, marginTop: 8 }}>
            {[
              {
                title: '自动构建本体 Markdown',
                color: '#1677ff',
                entries: (
                  <>
                    <Button
                      type="link"
                      size="small"
                      style={{ padding: 0, height: 22, textAlign: 'left' }}
                      icon={<ArrowRightOutlined />}
                      onClick={() => navigate('/unstructured-data')}
                    >
                      非结构化数据管理 · 文件自动转本体对象Markdown
                    </Button>
                    <div style={{ fontSize: 11, color: '#8c8c8c', lineHeight: '16px', paddingLeft: 18, marginBottom: 2 }}>
                      适合全量多文档一次性生产
                    </div>
                    <Button
                      type="link"
                      size="small"
                      style={{ padding: 0, height: 22, textAlign: 'left' }}
                      icon={<ArrowRightOutlined />}
                      onClick={() => navigate('/ontomind-dots')}
                    >
                      交互式本体建模 · Ontomind Dots
                    </Button>
                    <div style={{ fontSize: 11, color: '#8c8c8c', lineHeight: '16px', paddingLeft: 18 }}>
                      适合交互式增量修改 Markdown
                    </div>
                  </>
                ),
              },
              {
                title: '自动构建本体模型 TTL',
                color: '#52c41a',
                entries: (
                  <Button
                    type="link"
                    size="small"
                    style={{ padding: 0, height: 22, textAlign: 'left' }}
                    icon={<ThunderboltOutlined />}
                    onClick={handleOpenExtractModal}
                  >
                    Markdown自动提取本体模型
                  </Button>
                ),
              },
              {
                title: '本体模型TTL增量更新',
                color: '#fa8c16',
                entries: (
                  <Tooltip
                    title={allVersions.length < 2 ? '至少需要两个版本：请先用「Markdown自动提取本体模型」生成待合入的新版本 TTL' : undefined}
                  >
                    <span>
                      <Button
                        type="link"
                        size="small"
                        style={{ padding: 0, height: 22, textAlign: 'left' }}
                        icon={<DiffOutlined />}
                        disabled={allVersions.length < 2}
                        onClick={handleOpenIncrementalModal}
                      >
                        本体模型TTL增量更新 · 选择两个 TTL 版本对比合入
                      </Button>
                    </span>
                  </Tooltip>
                ),
              },
            ].map((s, i) => (
              <div
                key={i}
                style={{
                  display: 'flex', gap: 10, padding: '8px 12px',
                  background: '#fafafa', border: '1px solid #f0f0f0', borderRadius: 8,
                }}
              >
                <span style={{
                  width: 22, height: 22, borderRadius: '50%', flexShrink: 0,
                  background: s.color, color: '#fff', fontSize: 12, fontWeight: 600,
                  display: 'flex', alignItems: 'center', justifyContent: 'center',
                }}>
                  {i + 1}
                </span>
                <div style={{ minWidth: 0, display: 'flex', flexDirection: 'column' }}>
                  <div style={{ fontSize: 13, fontWeight: 600, color: '#1f1f1f' }}>{s.title}</div>
                  <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-start', marginTop: 2 }}>
                    {s.entries}
                  </div>
                </div>
              </div>
            ))}
          </div>
        )}
      </Card>

      {/* Markdown自动提取本体模型 */}
      <Card size="small" style={{ marginTop: 8 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 16, flexWrap: 'wrap' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <ThunderboltOutlined style={{ color: '#1677ff', fontSize: 16 }} />
            <Text strong style={{ whiteSpace: 'nowrap' }}>本体提取:</Text>
          </div>
          <Button
            type="primary"
            icon={<ThunderboltOutlined />}
            onClick={handleOpenExtractModal}
          >
            Markdown自动提取本体模型
          </Button>
          <Button
            icon={<PlusOutlined />}
            onClick={handleOpenImportTtlModal}
          >
            直接导入TTL本体文件
          </Button>
          <Tooltip title={allVersions.length < 2
            ? '至少需要两个版本：请先用「Markdown自动提取本体模型」生成待合入的新版本 TTL'
            : '选择基准版本与增量版本两个 TTL，对比合入为新版本'}>
            <span>
              <Button
                icon={<DiffOutlined />}
                disabled={allVersions.length < 2}
                onClick={handleOpenIncrementalModal}
              >
                本体模型TTL增量更新
              </Button>
            </span>
          </Tooltip>
        </div>
      </Card>

      {/* Markdown自动提取本体模型对话框 */}
      <Modal
        open={extractModalVisible}
        title={
          <Space>
            <ThunderboltOutlined />
            <span>Markdown自动提取本体模型</span>
            {extractPhase === 'extracting' && <Tag color="processing">提取中...</Tag>}
            {extractPhase === 'done' && <Tag color="success">提取完成</Tag>}
            {extractPhase === 'paused' && <Tag color="warning">已暂停</Tag>}
          </Space>
        }
        width="80%"
        maskClosable={false}
        onCancel={() => {
          if (extractPhase === 'extracting') {
            Modal.confirm({
              title: '确认关闭？',
              content: '提取正在进行中，关闭后当前进度将丢失。',
              onOk: () => {
                if (abortControllerRef.current) abortControllerRef.current.abort();
                setExtractModalVisible(false);
              },
            });
          } else {
            setExtractModalVisible(false);
          }
        }}
        footer={
          <Space>
            {extractPhase === 'config' && (
              <>
                <Button onClick={() => setExtractModalVisible(false)}>取消</Button>
                <Button
                  type="primary"
                  icon={<ThunderboltOutlined />}
                  loading={mdFileLoading}
                  disabled={(!selectedFileId && !selectedDomainId) || !selectedModelKey || !ontologyName.trim() || !versionName.trim()}
                  onClick={handleStartExtraction}
                >
                  开始提取
                </Button>
              </>
            )}
            {extractPhase === 'extracting' && (
              <Button
                danger
                icon={<PauseCircleOutlined />}
                onClick={handlePauseExtraction}
              >
                暂停
              </Button>
            )}
            {extractPhase === 'paused' && (
              <>
                <Button onClick={() => setExtractModalVisible(false)}>关闭</Button>
                <Button
                  type="primary"
                  icon={<RedoOutlined />}
                  onClick={handleRetryExtraction}
                >
                  重新提取
                </Button>
              </>
            )}
            {extractPhase === 'done' && (
              <>
                <Button onClick={() => setExtractModalVisible(false)}>取消</Button>
                <Button
                  type="primary"
                  icon={<SaveOutlined />}
                  loading={saving}
                  onClick={handleSaveResult}
                >
                  保存为TTL文件
                </Button>
              </>
            )}
          </Space>
        }
      >
        <Space direction="vertical" style={{ width: '100%' }} size={16}>
          {/* 配置区域：文件选择、模型选择、本体名称、版本名称 */}
          <Card size="small" styles={{ body: { background: '#fafafa' } }}>
            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 16 }}>
              <div>
                <Text strong>选择要转换的Markdown文件 <Text type="secondary" style={{ fontSize: 12 }}>(可选，留空则按领域多表语义关系构建)</Text></Text>
                <TreeSelect
                  style={{ width: '100%', marginTop: 4 }}
                  placeholder="从非结构化数据管理中选择Markdown文件"
                  value={selectedFileId || undefined}
                  onChange={setSelectedFileId}
                  loading={mdFileLoading}
                  disabled={extractPhase === 'extracting'}
                  showSearch
                  treeNodeFilterProp="title"
                  notFoundContent={mdFileLoading ? '加载中...' : mdFileList.length === 0 ? '暂无Markdown文件，请先在非结构化数据管理中上传' : '无匹配文件'}
                  treeData={buildMdFileTreeData(mdFileList)}
                  allowClear
                  popupClassName="md-file-select-popup"
                />
              </div>
              <div>
                <Text strong>选择提取模型 <span style={{ color: '#ff4d4f' }}>*</span></Text>
                <Select
                  style={{ width: '100%', marginTop: 4 }}
                  placeholder="选择用于本体提取的 AI 模型"
                  value={selectedModelKey || undefined}
                  onChange={setSelectedModelKey}
                  disabled={extractPhase === 'extracting'}
                  allowClear
                  showSearch
                  optionFilterProp="label"
                  notFoundContent={activeProviders.length === 0 ? '暂无可用模型，请先在模型管理中配置' : '无匹配模型'}
                  options={activeProviders.flatMap(p =>
                    (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                      value: `${p.id}::${m.modelId}`,
                      label: `${m.name} · ${p.name}`,
                    })),
                  )}
                />
              </div>
              <div>
                <Text strong>选择领域多表关系语义 <Text type="secondary" style={{ fontSize: 12 }}>(可选)</Text></Text>
                <Select
                  style={{ width: '100%', marginTop: 4 }}
                  placeholder="选择领域，增强OWL 2对象属性与hasKey语义"
                  value={selectedDomainId || undefined}
                  onChange={handleDomainChange}
                  allowClear
                  showSearch
                  optionFilterProp="label"
                  disabled={extractPhase === 'extracting'}
                  notFoundContent={domainList.length === 0 ? '暂无业务领域，请先在多表关系发现中创建' : '无匹配领域'}
                  options={domainList.map((d: any) => ({
                    value: d.id,
                    label: `${d.name} (${d.tableCount}表, ${d.relationshipCount}关系)`,
                  }))}
                />
                {yamlSpec && (
                  <Text type="success" style={{ fontSize: 11, display: 'block', marginTop: 2 }}>
                    已加载关系语义 ({domainList.find((d: any) => d.id === selectedDomainId)?.relationshipCount || 0} 个关系)
                  </Text>
                )}
              </div>
              <div>
                <Text strong>本体模型名称 <span style={{ color: '#ff4d4f' }}>*</span></Text>
                <Input
                  style={{ marginTop: 4 }}
                  placeholder="定义本体模型名称（相同名称的版本将归为一组）"
                  value={ontologyName}
                  onChange={e => setOntologyName(e.target.value)}
                  disabled={extractPhase === 'extracting'}
                />
              </div>
              <div>
                <Text strong>版本号名称 <span style={{ color: '#ff4d4f' }}>*</span></Text>
                <Input
                  style={{ marginTop: 4 }}
                  placeholder="定义版本号名称，支持中英文/数字/空格/_/-"
                  value={versionName}
                  onChange={e => setVersionName(e.target.value)}
                  maxLength={50}
                  disabled={extractPhase === 'extracting'}
                  status={versionName && !VERSION_NAME_PATTERN.test(versionName) ? 'error' : undefined}
                />
                {versionName && !VERSION_NAME_PATTERN.test(versionName) && (
                  <Text type="danger" style={{ fontSize: 12 }}>版本名称仅支持中英文/数字/空格/_/-，且不超过50个字符</Text>
                )}
              </div>
            </div>
            {/* 自定义提示词区域 */}
            <div style={{ marginTop: 12 }}>
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                <Text strong>系统提示词 (System Prompt)</Text>
                <Button
                  type="link"
                  size="small"
                  onClick={() => setShowPromptEditor(!showPromptEditor)}
                  disabled={extractPhase === 'extracting'}
                >
                  {showPromptEditor ? '收起' : '展开编辑'}
                </Button>
              </div>
              {showPromptEditor ? (
                <Input.TextArea
                  style={{ marginTop: 4 }}
                  rows={4}
                  value={systemPrompt}
                  onChange={e => setSystemPrompt(e.target.value)}
                  disabled={extractPhase === 'extracting'}
                  placeholder="输入自定义系统提示词，将作为大模型 system prompt 的一部分"
                />
              ) : (
                <div
                  style={{
                    marginTop: 4,
                    padding: '8px 12px',
                    background: '#fff',
                    border: '1px solid #d9d9d9',
                    borderRadius: 6,
                    color: '#666',
                    fontSize: 13,
                    cursor: 'pointer',
                    whiteSpace: 'nowrap',
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                  }}
                  onClick={() => setShowPromptEditor(true)}
                >
                  {systemPrompt || '点击展开编辑提示词'}
                </div>
              )}
              {showPromptEditor && (
                <Button
                  size="small"
                  style={{ marginTop: 4 }}
                  onClick={async () => {
                    try {
                      const defaultPrompt = await fetchDefaultOntologyExtractionPrompt();
                      if (defaultPrompt) setSystemPrompt(defaultPrompt);
                    } catch { setSystemPrompt(''); }
                  }}
                  disabled={extractPhase === 'extracting'}
                >
                  恢复默认
                </Button>
              )}
            </div>
          </Card>

          {/* 初始提示 */}
          {extractPhase === 'config' && (
            <Alert
              type="info"
              showIcon
              message="选择要转换的Markdown文件（或仅选择业务领域按多表语义关系构建），定义本体模型名称和版本号，选择AI提取模型后，点击「开始提取」按钮。系统将调用大模型生成符合W3C标准的RDF/OWL本体模型文件。"
            />
          )}

          {/* 流式输出区域 */}
          {(extractPhase === 'extracting' || extractPhase === 'done' || extractPhase === 'paused') && (
            <div>
              <div style={{ marginBottom: 8, display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                <Text strong>AI模型转换结果</Text>
                {extractPhase === 'done' && extractionResult && (
                  <Tag color="success" style={{ fontSize: 12 }}>
                    提取完成: {(extractionResult.classes || []).length} 个本体类, {(extractionResult.objectProperties || []).length} 个对象属性, {(extractionResult.dataProperties || []).length} 个数据属性, {(extractionResult.rules || []).length} 条规则
                  </Tag>
                )}
                {extractPhase === 'paused' && (
                  <Tag color="warning" style={{ fontSize: 12 }}>提取已暂停</Tag>
                )}
              </div>
              {extractPhase === 'extracting' && extractStatus && (
                <div style={{
                  background: '#e6f7ff',
                  border: '1px solid #91d5ff',
                  borderRadius: 6,
                  padding: '6px 12px',
                  marginBottom: 8,
                  fontSize: 13,
                  color: '#1677ff',
                }}>
                  {extractStatus}
                </div>
              )}
              {extractPhase === 'extracting' && !extractStatus && (
                <div style={{
                  background: '#f6ffed',
                  border: '1px solid #b7eb8f',
                  borderRadius: 6,
                  padding: '6px 12px',
                  marginBottom: 8,
                  fontSize: 13,
                  color: '#52c41a',
                }}>
                  AI 模型正在生成本体模型内容...
                </div>
              )}
              {reasoningStream && (
                <details style={{ marginBottom: 8 }}>
                  <summary style={{ cursor: 'pointer', fontSize: 13, color: '#8c8c8c', userSelect: 'none' }}>
                    💭 AI 思考过程（{reasoningStream.length} 字符）
                  </summary>
                  <div style={{
                    background: '#fafafa',
                    border: '1px solid #f0f0f0',
                    borderRadius: 6,
                    padding: '8px 12px',
                    marginTop: 4,
                    fontSize: 12,
                    color: '#8c8c8c',
                    maxHeight: '30vh',
                    overflow: 'auto',
                    fontFamily: 'Consolas, Monaco, "Courier New", monospace',
                    whiteSpace: 'pre-wrap',
                    wordBreak: 'break-all',
                    lineHeight: 1.6,
                  }}>
                    {reasoningStream}
                  </div>
                </details>
              )}
              <div style={{
                background: '#1e1e1e',
                color: '#d4d4d4',
                padding: 16,
                borderRadius: 8,
                fontSize: 13,
                lineHeight: 1.7,
                maxHeight: '50vh',
                overflow: 'auto',
                fontFamily: 'Consolas, Monaco, "Courier New", monospace',
                whiteSpace: 'pre-wrap',
                wordBreak: 'break-all',
              }}>
                {streamContent || <span style={{ color: '#888' }}>等待 AI 模型响应...</span>}
                {extractPhase === 'extracting' && <span style={{ borderRight: '2px solid #1677ff', marginLeft: 2 }}>&nbsp;</span>}
                <div ref={streamEndRef} />
              </div>
            </div>
          )}
        </Space>
      </Modal>

      {/* 增量更新对话框：两个已生成的 TTL 版本对比合入 */}
      <Modal
        open={incrModalVisible}
        title={
          <Space>
            <DiffOutlined />
            <span>本体模型TTL增量更新（两个 TTL 版本对比合入）</span>
          </Space>
        }
        width={760}
        onCancel={closeIncrementalModal}
        footer={
          <Space>
            <Button onClick={closeIncrementalModal}>取消</Button>
            <Button
              icon={<DiffOutlined />}
              disabled={!incrCompare}
              onClick={() => {
                // 合并前直接对比两个源版本 TTL（右侧为增量版本）
                setIncrCompareTab('ttl');
                setIncrCompareVisible(true);
              }}
            >
              左右对比
            </Button>
            <Button
              type="primary"
              icon={<SaveOutlined />}
              loading={incrSaving}
              disabled={incrPreparing || !incrPayload || !incrVersionName.trim()}
              onClick={handleSaveIncrementalMerge}
            >
              合入并保存为新版本
            </Button>
          </Space>
        }
      >
        <Space direction="vertical" style={{ width: '100%' }} size={16}>
          <Alert
            type="info"
            showIcon
            message="请先用「Markdown自动提取本体模型」生成待合入的新版本 TTL，再在此选择基准版本与增量版本进行对比合入。合并规则：新增内容追加，同 IRI 内容以增量版本为准，基准版本独有内容保留。"
          />
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 16 }}>
            <div>
              <Text strong>基准版本（旧 TTL） <span style={{ color: '#ff4d4f' }}>*</span></Text>
              <Select
                style={{ width: '100%', marginTop: 4 }}
                placeholder="选择基准版本"
                value={incrBaseId || undefined}
                onChange={setIncrBaseId}
                showSearch
                optionFilterProp="label"
                options={allVersions
                  .filter(v => v.id !== incrNewId)
                  .map(v => ({ value: v.id, label: `${v.name} · ${v.versionName || v.version}${v.current ? '（最新）' : ''}` }))}
              />
            </div>
            <div>
              <Text strong>增量版本（新 TTL） <span style={{ color: '#ff4d4f' }}>*</span></Text>
              <Select
                style={{ width: '100%', marginTop: 4 }}
                placeholder="选择由「Markdown自动提取本体模型」生成的版本"
                value={incrNewId || undefined}
                onChange={setIncrNewId}
                showSearch
                optionFilterProp="label"
                options={allVersions
                  .filter(v => v.id !== incrBaseId)
                  .map(v => ({ value: v.id, label: `${v.name} · ${v.versionName || v.version}${v.current ? '（最新）' : ''}` }))}
              />
            </div>
          </div>

          {/* 两个版本概况 */}
          {(() => {
            const b = allVersions.find(v => v.id === incrBaseId);
            const n = allVersions.find(v => v.id === incrNewId);
            if (!b || !n) return null;
            return (
              <>
                {b.name !== n.name && (
                  <Alert
                    type="warning"
                    showIcon
                    message={`两个版本的本体名称不同（${b.name} / ${n.name}），合并结果将保存到「${b.name}」下`}
                  />
                )}
                <Descriptions size="small" bordered column={2} styles={{ label: { width: 90 } }}>
                  <Descriptions.Item label="基准版本">{b.name} · {b.versionName || b.version}</Descriptions.Item>
                  <Descriptions.Item label="增量版本">{n.name} · {n.versionName || n.version}</Descriptions.Item>
                  <Descriptions.Item label="基准内容">
                    {b.classCount || 0} 类 · {b.objectPropertyCount ?? 0} 对象属性 · {b.dataPropertyCount ?? 0} 数据属性 · {b.ruleCount ?? 0} 规则
                  </Descriptions.Item>
                  <Descriptions.Item label="增量内容">
                    {n.classCount || 0} 类 · {n.objectPropertyCount ?? 0} 对象属性 · {n.dataPropertyCount ?? 0} 数据属性 · {n.ruleCount ?? 0} 规则
                  </Descriptions.Item>
                </Descriptions>
              </>
            );
          })()}

          <div>
            <Text strong>合并后的新版本号名称 <span style={{ color: '#ff4d4f' }}>*</span></Text>
            <Input
              style={{ marginTop: 4 }}
              placeholder={`例如：${(allVersions.find(v => v.id === incrNewId)?.versionName || 'v2.0')}-合并`}
              value={incrVersionName}
              onChange={e => setIncrVersionName(e.target.value)}
              maxLength={50}
              status={incrVersionName && !VERSION_NAME_PATTERN.test(incrVersionName) ? 'error' : undefined}
            />
            {incrVersionName && !VERSION_NAME_PATTERN.test(incrVersionName) && (
              <Text type="danger" style={{ fontSize: 12 }}>版本名称仅支持中英文/数字/空格/_/-，且不超过50个字符</Text>
            )}
          </div>

          {incrPreparing ? (
            <Alert type="info" showIcon message="正在对比两个 TTL 版本并计算合并差异..." />
          ) : incrSummary ? (
            <Alert
              type="success"
              showIcon
              message="增量合并预览（基准版本 ∪ 增量版本）"
              description={renderMergeSummary(incrSummary)}
            />
          ) : (
            <Alert type="warning" showIcon message="请选择两个不同的版本以生成合并预览" />
          )}
        </Space>
      </Modal>

      {/* 增量合并前后左右对比 */}
      <Modal
        open={incrCompareVisible}
        width="92%"
        title={
          <Space>
            <DiffOutlined />
            <span>增量合并对比（左：基线版本 / 右：{incrCompareStage === 'preview' ? '增量版本' : '合并后新版本'}）</span>
          </Space>
        }
        onCancel={() => setIncrCompareVisible(false)}
        footer={<Button onClick={() => setIncrCompareVisible(false)}>关闭</Button>}
        styles={{ body: { paddingTop: 8 } }}
      >
        <Space direction="vertical" size={12} style={{ width: '100%' }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12, flexWrap: 'wrap' }}>
            <Space size={12} wrap>
              <Segmented
                size="small"
                value={incrCompareTab}
                onChange={v => setIncrCompareTab(v as 'ttl' | 'structured')}
                options={[
                  { label: '原始 TTL 对比', value: 'ttl' },
                  { label: '结构化对比', value: 'structured' },
                ]}
              />
              {incrCompareTab === 'structured' ? (
                <Space size={6}>
                  <Tag color="green">新增</Tag>
                  <Tag color="gold">更新</Tag>
                  <Tag>一致</Tag>
                  <Tag color="blue">保留旧版</Tag>
                  <Tag color="red">删除</Tag>
                </Space>
              ) : incrTtlDiff ? (
                <Space size={6}>
                  <Tag color="green">
                    {incrCompareStage === 'preview' ? '增量版本独有' : '合并后新增'} {incrTtlDiff.added} 行
                  </Tag>
                  <Tag color="red">基线独有 {incrTtlDiff.removed} 行</Tag>
                </Space>
              ) : null}
            </Space>
            <Space size={8} wrap>
              <Button
                size="small"
                icon={<EditOutlined />}
                disabled={!(incrCompareStage === 'preview' ? incrNewId : incrMergedVersionId)}
                onClick={() => {
                  const id = incrCompareStage === 'preview' ? incrNewId : incrMergedVersionId;
                  if (!id) { message.warning('未找到可编辑的版本'); return; }
                  setIncrEditTarget({ side: 'right', versionId: id });
                  void handleEditTtl(id);
                }}
              >
                {incrCompareStage === 'preview' ? '编辑增量版本' : '编辑合并版本'}
              </Button>
              {incrCompareTab === 'structured' && (
                <Checkbox
                  checked={incrCompareOnlyDiff}
                  onChange={e => setIncrCompareOnlyDiff(e.target.checked)}
                >
                  仅显示差异（隐藏「一致」）
                </Checkbox>
              )}
            </Space>
          </div>

          {incrCompareTab === 'ttl' ? (
            !incrCompareVisible ? null : incrTtlDiff ? (
              <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 16 }}>
                <Card
                  size="small"
                  title={
                    <Space>
                      <span>基线版本 TTL</span>
                      <Text type="secondary" style={{ fontSize: 12 }}>{incrSummary?.baseLabel || ''}</Text>
                    </Space>
                  }
                  extra={
                    <Tooltip title="在线编辑基线版本（会修改基线版本的 TTL、类/属性与 TDB2）">
                      <Button
                        size="small"
                        type="text"
                        icon={<EditOutlined />}
                        disabled={!incrBaseId}
                        onClick={() => {
                          setIncrEditTarget({ side: 'base', versionId: incrBaseId });
                          void handleEditTtl(incrBaseId);
                        }}
                      >
                        在线编辑
                      </Button>
                    </Tooltip>
                  }
                  styles={{ body: { maxHeight: '62vh', overflow: 'auto', padding: 8 } }}
                >
                  {renderTtlColumn(incrTtlDiff.base, 'removed')}
                </Card>
                <Card
                  size="small"
                  title={
                    <Space>
                      <span>{incrCompareStage === 'preview' ? '增量版本 TTL' : '合并后新版本 TTL'}</span>
                      <Text type="secondary" style={{ fontSize: 12 }}>{incrCompareMergedLabel}</Text>
                    </Space>
                  }
                  extra={
                    <Tooltip title={incrCompareStage === 'merged'
                      ? '在线编辑合并版本（同步 TTL/类/属性/TDB2，并刷新原始 TTL 与结构化对比）'
                      : '在线编辑增量版本（保存后同步 TTL/类/属性/TDB2，并重新计算合并预览）'}>
                      <Button
                        size="small"
                        type="text"
                        icon={<EditOutlined />}
                        disabled={!(incrCompareStage === 'preview' ? incrNewId : incrMergedVersionId)}
                        onClick={() => {
                          const id = incrCompareStage === 'preview' ? incrNewId : incrMergedVersionId;
                          if (!id) { message.warning('未找到可编辑的版本'); return; }
                          setIncrEditTarget({ side: 'right', versionId: id });
                          void handleEditTtl(id);
                        }}
                      >
                        在线编辑
                      </Button>
                    </Tooltip>
                  }
                  styles={{ body: { maxHeight: '62vh', overflow: 'auto', padding: 8 } }}
                >
                  {renderTtlColumn(incrTtlDiff.merged, 'added')}
                </Card>
              </div>
            ) : (
              <Alert
                type="info"
                showIcon
                message="未读取到版本 TTL，暂时无法做原始 TTL 对比；可切换到「结构化对比」查看差异。"
              />
            )
          ) : (
            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 16 }}>
              <Card
                size="small"
                title={
                  <Space>
                    <span>基线版本</span>
                    <Text type="secondary" style={{ fontSize: 12 }}>{incrSummary?.baseLabel || ''}</Text>
                  </Space>
                }
                styles={{ body: { maxHeight: '62vh', overflow: 'auto' } }}
              >
                {incrCompare
                  ? renderCompareColumn(incrCompare, 'left', incrCompareOnlyDiff)
                  : <Empty description="暂无对比数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />}
              </Card>
              <Card
                size="small"
                title={
                  <Space>
                    <span>{incrCompareStage === 'preview' ? '合并后新版本（预览）' : '合并后新版本'}</span>
                    <Text type="secondary" style={{ fontSize: 12 }}>{incrCompareMergedLabel}</Text>
                  </Space>
                }
                styles={{ body: { maxHeight: '62vh', overflow: 'auto' } }}
              >
                {incrCompare
                  ? renderCompareColumn(incrCompare, 'right', incrCompareOnlyDiff)
                  : <Empty description="暂无对比数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />}
              </Card>
            </div>
          )}
        </Space>
      </Modal>

      {/* 列表多选版本对比（左右对比 + 在线编辑） */}
      <Modal
        open={listCompareVisible}
        width="92%"
        title={
          <Space>
            <DiffOutlined />
            <span>版本对比（左：基线版本 / 右：对比版本）</span>
          </Space>
        }
        onCancel={() => setListCompareVisible(false)}
        footer={<Button onClick={() => setListCompareVisible(false)}>关闭</Button>}
        styles={{ body: { paddingTop: 8 } }}
      >
        <Space direction="vertical" size={12} style={{ width: '100%' }}>
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 16 }}>
            <div>
              <Text strong>左侧版本</Text>
              <Select
                style={{ width: '100%', marginTop: 4 }}
                value={listCompareLeftId || undefined}
                onChange={setListCompareLeftId}
                showSearch
                optionFilterProp="label"
                placeholder="选择左侧版本"
                options={listCompareCandidates
                  .filter(v => v.id !== listCompareRightId)
                  .map(v => ({ value: v.id, label: `${v.name} · ${v.versionName || v.version}${v.current ? '（最新）' : ''}` }))}
              />
            </div>
            <div>
              <Text strong>右侧版本</Text>
              <Select
                style={{ width: '100%', marginTop: 4 }}
                value={listCompareRightId || undefined}
                onChange={setListCompareRightId}
                showSearch
                optionFilterProp="label"
                placeholder="选择右侧版本"
                options={listCompareCandidates
                  .filter(v => v.id !== listCompareLeftId)
                  .map(v => ({ value: v.id, label: `${v.name} · ${v.versionName || v.version}${v.current ? '（最新）' : ''}` }))}
              />
            </div>
          </div>

          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 12, flexWrap: 'wrap' }}>
            <Space size={12} wrap>
              <Segmented
                size="small"
                value={listCompareTab}
                onChange={v => setListCompareTab(v as 'ttl' | 'structured')}
                options={[
                  { label: '原始 TTL 对比', value: 'ttl' },
                  { label: '结构化对比', value: 'structured' },
                ]}
              />
              {listCompareTab === 'structured' ? (
                <Space size={6}>
                  <Tag color="green">右侧新增</Tag>
                  <Tag color="gold">更新</Tag>
                  <Tag>一致</Tag>
                  <Tag color="red">左侧独有/删除</Tag>
                </Space>
              ) : listCompareDiff ? (
                <Space size={6}>
                  <Tag color="green">右侧独有 {listCompareDiff.added} 行</Tag>
                  <Tag color="red">左侧独有 {listCompareDiff.removed} 行</Tag>
                </Space>
              ) : null}
            </Space>
            <Space size={8} wrap>
              <Button
                size="small"
                icon={<EditOutlined />}
                disabled={!listCompareLeftId}
                onClick={() => {
                  setListCompareEditTarget({ side: 'left', versionId: listCompareLeftId });
                  void handleEditTtl(listCompareLeftId);
                }}
              >
                编辑左侧版本
              </Button>
              <Button
                size="small"
                icon={<EditOutlined />}
                disabled={!listCompareRightId}
                onClick={() => {
                  setListCompareEditTarget({ side: 'right', versionId: listCompareRightId });
                  void handleEditTtl(listCompareRightId);
                }}
              >
                编辑右侧版本
              </Button>
              {listCompareTab === 'structured' && (
                <Checkbox
                  checked={listCompareOnlyDiff}
                  onChange={e => setListCompareOnlyDiff(e.target.checked)}
                >
                  仅显示差异（隐藏「一致」）
                </Checkbox>
              )}
            </Space>
          </div>

          {listComparePreparing ? (
            <Alert type="info" showIcon message="正在加载两个版本并计算差异..." />
          ) : listCompareTab === 'ttl' ? (
            listCompareDiff ? (
              <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 16 }}>
                <Card
                  size="small"
                  title={
                    <Space>
                      <span>左侧版本 TTL</span>
                      <Text type="secondary" style={{ fontSize: 12 }}>{listCompareVersionLabel(listCompareLeftId)}</Text>
                    </Space>
                  }
                  styles={{ body: { maxHeight: '62vh', overflow: 'auto', padding: 8 } }}
                >
                  {renderTtlColumn(listCompareDiff.base, 'removed')}
                </Card>
                <Card
                  size="small"
                  title={
                    <Space>
                      <span>右侧版本 TTL</span>
                      <Text type="secondary" style={{ fontSize: 12 }}>{listCompareVersionLabel(listCompareRightId)}</Text>
                    </Space>
                  }
                  styles={{ body: { maxHeight: '62vh', overflow: 'auto', padding: 8 } }}
                >
                  {renderTtlColumn(listCompareDiff.merged, 'added')}
                </Card>
              </div>
            ) : (
              <Alert type="info" showIcon message="未读取到版本 TTL，暂时无法进行原始 TTL 对比。" />
            )
          ) : (
            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 16 }}>
              <Card
                size="small"
                title={
                  <Space>
                    <span>左侧版本</span>
                    <Text type="secondary" style={{ fontSize: 12 }}>{listCompareVersionLabel(listCompareLeftId)}</Text>
                  </Space>
                }
                styles={{ body: { maxHeight: '62vh', overflow: 'auto' } }}
              >
                {listCompareSections
                  ? renderCompareColumn(listCompareSections, 'left', listCompareOnlyDiff)
                  : <Empty description="暂无对比数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />}
              </Card>
              <Card
                size="small"
                title={
                  <Space>
                    <span>右侧版本</span>
                    <Text type="secondary" style={{ fontSize: 12 }}>{listCompareVersionLabel(listCompareRightId)}</Text>
                  </Space>
                }
                styles={{ body: { maxHeight: '62vh', overflow: 'auto' } }}
              >
                {listCompareSections
                  ? renderCompareColumn(listCompareSections, 'right', listCompareOnlyDiff)
                  : <Empty description="暂无对比数据" image={Empty.PRESENTED_IMAGE_SIMPLE} />}
              </Card>
            </div>
          )}
        </Space>
      </Modal>

      {/* 直接导入TTL本体文件对话框 */}
      <Modal
        open={importTtlModalVisible}
        title={
          <Space>
            <PlusOutlined />
            <span>直接导入TTL本体文件</span>
          </Space>
        }
        width={560}
        maskClosable={false}
        onCancel={() => setImportTtlModalVisible(false)}
        footer={
          <Space>
            <Button onClick={() => setImportTtlModalVisible(false)}>取消</Button>
            <Button
              type="primary"
              icon={<PlusOutlined />}
              loading={importTtlLoading}
              disabled={!importTtlName.trim() || !ttlUploadFile || !importTtlVersionName.trim()}
              onClick={handleImportTtl}
            >
              导入
            </Button>
          </Space>
        }
      >
        <Space direction="vertical" style={{ width: '100%' }} size={16}>
          <Alert
            type="info"
            showIcon
            message="支持上传 .ttl 格式的本体文件，系统将自动解析并创建本体模型记录。"
          />
          <div>
            <Text strong>本体模型名称 <span style={{ color: '#ff4d4f' }}>*</span></Text>
            <Input
              style={{ marginTop: 4 }}
              placeholder="输入本体模型名称（相同名称的版本将归为一组）"
              value={importTtlName}
              onChange={e => setImportTtlName(e.target.value)}
            />
          </div>
          <div>
            <Text strong>版本号名称 <span style={{ color: '#ff4d4f' }}>*</span></Text>
            <Input
              style={{ marginTop: 4 }}
              placeholder="输入版本号名称，支持中英文/数字/空格/_/-"
              value={importTtlVersionName}
              onChange={e => setImportTtlVersionName(e.target.value)}
              maxLength={50}
              status={importTtlVersionName && !VERSION_NAME_PATTERN.test(importTtlVersionName) ? 'error' : undefined}
            />
            {importTtlVersionName && !VERSION_NAME_PATTERN.test(importTtlVersionName) && (
              <Text type="danger" style={{ fontSize: 12 }}>版本名称仅支持中英文/数字/空格/_/-，且不超过50个字符</Text>
            )}
          </div>
          <div>
            <Text strong>选择TTL文件 <span style={{ color: '#ff4d4f' }}>*</span></Text>
            <div style={{ marginTop: 4 }}>
              <Upload
                accept=".ttl"
                maxCount={1}
                beforeUpload={(file) => {
                  if (!file.name.toLowerCase().endsWith('.ttl')) {
                    message.error('仅支持 .ttl 格式文件');
                    return Upload.LIST_IGNORE;
                  }
                  setTtlUploadFile(file);
                  return false; // 阻止自动上传
                }}
                onRemove={() => setTtlUploadFile(null)}
                fileList={ttlUploadFile ? [{
                  uid: '-1',
                  name: ttlUploadFile.name,
                  size: ttlUploadFile.size,
                  status: 'done' as const,
                }] : []}
              >
                <Button icon={<UploadOutlined />}>选择文件</Button>
              </Upload>
            </div>
          </div>
        </Space>
      </Modal>
      </div>

      {/* ===== 本体模型多版本管理：左右布局 ===== */}
      <div style={{ display: 'flex', marginTop: 8, flex: 1, minHeight: 0 }}>
        {/* 左侧：本体模型列表 */}
        <div ref={leftPanelRef} style={{ width: leftPanelWidth, maxWidth: '75%', flexShrink: 0, display: 'flex', flexDirection: 'column', overflow: 'auto' }}>
        <Card
          title={
            <Space>
              <HistoryOutlined />
              <span>本体模型列表</span>
              <Tag>{ontologyNames.length} 个本体</Tag>
            </Space>
          }
          extra={
            <Space size={8}>
              <Tooltip title={listCompareCandidates.length < 2 ? '请先勾选至少两个版本' : '左右对比所选版本 TTL，并支持在线编辑'}>
                <span>
                  <Button
                    icon={<DiffOutlined />}
                    size="small"
                    disabled={listCompareCandidates.length < 2}
                    onClick={handleOpenListCompare}
                  >
                    对比{listCompareCandidates.length >= 2 ? ` (${listCompareCandidates.length})` : ''}
                  </Button>
                </span>
              </Tooltip>
              <Button danger icon={<DeleteOutlined />} size="small" onClick={handleBatchDelete}>
                批量删除{selectedRowKeys.length > 0 ? ` (${selectedRowKeys.length})` : ''}
              </Button>
            </Space>
          }
          size="small"
          style={{ display: 'flex', flexDirection: 'column', flex: 1 }}
          styles={{ body: { padding: 0, flex: 1, overflow: 'auto' } }}
        >
          {allVersionsLoading ? (
            <div style={{ textAlign: 'center', padding: 40 }}><Spin tip="加载中..."><div style={{ padding: 20 }}>加载中...</div></Spin></div>
          ) : (
            <>
              {/* 搜索框 */}
              <div style={{ padding: '8px 12px', borderBottom: '1px solid #f0f0f0', position: 'sticky', top: 0, background: '#fff', zIndex: 1 }}>
                <Input.Search
                  placeholder="搜索本体名称、描述、版本..."
                  allowClear
                  value={searchText}
                  onChange={e => { setSearchText(e.target.value); setOntologyListPage(1); }}
                  onSearch={val => { setSearchText(val); setOntologyListPage(1); }}
                  size="small"
                />
              </div>
              {ontologyNames.length === 0 ? (
            <Empty
              description={searchText.trim() ? `未找到匹配 "${searchText}" 的本体` : '暂无本体模型'}
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              style={{ marginTop: 40 }}
            />
          ) : (
            <>
            <div style={{ padding: '4px 0' }}>
              {pagedNames.map(name => {
                const group = searchText.trim() ? filteredGroupedVersions[name] : groupedVersions[name];
                return (
                  <div key={name} style={{ borderBottom: '1px solid #f5f5f5', paddingBottom: 8 }}>
                    {/* 本体名称标题 */}
                    <div style={{
                      padding: '8px 16px',
                      background: '#fafbfc',
                      fontWeight: 600,
                      fontSize: 13,
                      display: 'flex',
                      alignItems: 'center',
                      gap: 8,
                    }}>
                      <FileTextOutlined style={{ color: '#1677ff' }} />
                      <span style={{ flex: 1, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                        {name}
                      </span>
                      <Tag style={{ fontSize: 11 }}>{group.length} 个版本</Tag>
                    </div>
                    {/* 版本表格 */}
                    <Table
                      dataSource={group}
                      rowKey="id"
                      size="small"
                      showHeader={false}
                      pagination={false}
                      rowSelection={{
                        selectedRowKeys,
                        onChange: (keys) => {
                          // 合并跨表格的选择：保留其他表格已选项，加上当前表格的选项
                          setSelectedRowKeys(prev => {
                            const thisTableKeys = new Set(group.map(v => v.id));
                            const otherKeys = prev.filter(k => !thisTableKeys.has(k as string));
                            return [...new Set([...otherKeys, ...keys])];
                          });
                        },
                      }}
                      rowClassName={(r: OntologyVersion) => selectedVersionId === r.id ? 'ant-table-row-selected' : ''}
                      onRow={(r: OntologyVersion) => ({
                        onClick: () => setSelectedVersionId(r.id),
                        style: { cursor: 'pointer' },
                      })}
                      columns={[
                        {
                          title: '版本号',
                          render: (_: any, r: OntologyVersion) => (
                            <Space size={4}>
                              {r.versionName && <Tag color={r.current ? 'success' : 'default'} style={{ fontSize: 11, margin: 0 }}>{r.versionName}</Tag>}
                              {r.current && <span style={{ color: '#52c41a', fontSize: 11 }}>最新</span>}
                            </Space>
                          ),
                        },
                        {
                          title: '摘要',
                          render: (_: any, r: OntologyVersion) => (
                            <Tooltip title={`${r.classCount || 0} 类 · ${r.objectPropertyCount ?? 0} 对象属性 · ${r.dataPropertyCount ?? 0} 数据属性 · ${r.ruleCount ?? 0} 规则 · ${r.individualCount ?? 0} 个体`}>
                              <div style={{
                                fontSize: 12, color: '#666',
                                display: '-webkit-box',
                                WebkitLineClamp: 2,
                                WebkitBoxOrient: 'vertical',
                                overflow: 'hidden',
                                lineHeight: '20px',
                                maxHeight: 40,
                              }}>
                                {r.classCount || 0}类 · {r.objectPropertyCount ?? 0}对象 · {r.dataPropertyCount ?? 0}数据 · {r.ruleCount ?? 0}规则 · {r.individualCount ?? 0}个体
                              </div>
                            </Tooltip>
                          ),
                        },
                        {
                          title: '生成时间',
                          render: (_: any, r: OntologyVersion) => {
                            if (r.ttlGeneratedAt) {
                              const formatted = r.ttlGeneratedAt.replace('T', ' ').substring(0, 19);
                              return (
                                <Tooltip title={formatted}>
                                  <span style={{ fontSize: 12, color: '#666' }}>
                                    {formatted}
                                  </span>
                                </Tooltip>
                              );
                            }
                            return <span style={{ fontSize: 12, color: '#bbb' }}>-</span>;
                          },
                        },
                        {
                          title: '数据源',
                          render: (_: any, r: OntologyVersion) => {
                            const wrapStyle = {
                              fontSize: 12,
                              wordBreak: 'break-all' as const,
                              whiteSpace: 'normal' as const,
                              lineHeight: '20px',
                            };
                            const hasMd = !!r.sourceMdFileName;
                            const hasDomain = !!r.domainName;
                            const hasMerge = !!r.mergeSource;
                            if (!hasMd && !hasDomain && !hasMerge) {
                              return <span style={{ fontSize: 12, color: '#bbb' }}>-</span>;
                            }
                            // 悬浮提示：展示 Markdown 源、多表语义源与增量合并来源的完整信息
                            const tipParts: string[] = [];
                            if (hasMd) tipParts.push(`源文件：${r.sourceMdFileName}`);
                            if (hasDomain) tipParts.push(`多表关系：${r.domainName}`);
                            if (hasMerge) tipParts.push(`增量合并：${r.mergeSource}`);
                            return (
                              <Tooltip
                                title={
                                  <div style={{ whiteSpace: 'pre-line', wordBreak: 'break-all' }}>
                                    {tipParts.join('\n')}
                                  </div>
                                }
                              >
                                <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>
                                  {hasMd && (r.sourceMdFileId ? (
                                    // MD文件：显示为下载链接（可多行换行）
                                    <a
                                      style={wrapStyle}
                                      onClick={e => e.stopPropagation()}
                                      href={`/ontomind/api/v1/file-uploads/${r.sourceMdFileId}/download`}
                                      download={r.sourceMdFileName}
                                    >
                                      {r.sourceMdFileName}
                                    </a>
                                  ) : (
                                    // TTL文件：显示为纯文本文件名（可多行换行）
                                    <span style={wrapStyle}>
                                      {r.sourceMdFileName}
                                    </span>
                                  ))}
                                  {hasDomain && (
                                    <span style={{ fontSize: 12, color: '#666', wordBreak: 'break-all' }}>
                                      <Tag color="geekblue" style={{ fontSize: 11, marginRight: 4 }}>多表关系</Tag>
                                      {r.domainName}
                                    </span>
                                  )}
                                  {hasMerge && (
                                    <span style={{ fontSize: 12, color: '#666', wordBreak: 'break-all', lineHeight: '20px' }}>
                                      <Tag color="orange" style={{ fontSize: 11, marginRight: 4 }}>增量合并</Tag>
                                      {r.mergeSource}
                                    </span>
                                  )}
                                </div>
                              </Tooltip>
                            );
                          },
                        },
                        {
                          title: '关联大模型',
                          render: (_: any, r: OntologyVersion) => {
                            const modelName = r.sourceModelName || '';
                            if (!modelName) {
                              return <span style={{ fontSize: 12, color: '#bbb' }}>-</span>;
                            }
                            // 悬浮提示：展示完整模型名（一行显示不全时多行换行 + 悬浮看全）
                            return (
                              <Tooltip
                                title={<div style={{ whiteSpace: 'pre-line', wordBreak: 'break-all' }}>{modelName}</div>}
                              >
                                <span style={{
                                  fontSize: 12,
                                  color: '#666',
                                  wordBreak: 'break-all',
                                  whiteSpace: 'normal',
                                  lineHeight: '20px',
                                }}>
                                  {modelName}
                                </span>
                              </Tooltip>
                            );
                          },
                        },
                        {
                          title: '操作',
                          render: (_: any, r: OntologyVersion) => (
                            <Space size={0} wrap>
                              <Tooltip title="查看 TTL"><Button size="small" type="text" icon={<CodeOutlined style={{ fontSize: 12 }} />} onClick={e => { e.stopPropagation(); handleViewTtl(r.id); }} /></Tooltip>
                              <Tooltip title="编辑 TTL"><Button size="small" type="text" icon={<EditOutlined style={{ fontSize: 12 }} />} onClick={e => { e.stopPropagation(); handleEditTtl(r.id); }} /></Tooltip>
                              <Tooltip title="导出 TTL"><Button size="small" type="text" icon={<ExportOutlined style={{ fontSize: 12 }} />} onClick={e => { e.stopPropagation(); handleExportTtl(r.id, r.name, r.versionName, r.version); }} /></Tooltip>
                              <Tooltip title="校验 & 推理"><Button size="small" type="text" style={{ color: '#fa8c16' }} icon={<SafetyCertificateOutlined style={{ fontSize: 12 }} />} onClick={e => { e.stopPropagation(); handleOpenValidate(r); }} /></Tooltip>
                              <Tooltip title="重命名"><Button size="small" type="text" style={{ fontSize: 11, color: '#666' }} onClick={e => { e.stopPropagation(); handleOpenRename(r); }}>重命名</Button></Tooltip>
                              <Popconfirm title="确认删除此版本？" onConfirm={e => { e?.stopPropagation(); handleDelete(r); }}>
                                <Button size="small" type="text" danger icon={<DeleteOutlined style={{ fontSize: 12 }} />} onClick={e => e.stopPropagation()} />
                              </Popconfirm>
                            </Space>
                          ),
                        },
                      ]}
                    />
                  </div>
                );
              })}
            </div>
            {ontologyNames.length > ontologyGroupsPerPage && (
              <div style={{ padding: '8px 12px', textAlign: 'center', borderTop: '1px solid #f0f0f0' }}>
                <Pagination
                  size="small"
                  current={safePage}
                  pageSize={ontologyGroupsPerPage}
                  total={ontologyNames.length}
                  onChange={(page) => setOntologyListPage(page)}
                  onShowSizeChange={(_current, size) => { setOntologyGroupsPerPage(size); setOntologyListPage(1); }}
                  showSizeChanger={true}
                  showTotal={(total) => `共 ${total} 个本体`}
                  pageSizeOptions={['5', '10', '20']}
                />
              </div>
            )}
            </>
          )}
            </>
          )}
        </Card>
        </div>

        {/* 拖拽分隔条 */}
        <div
          onMouseDown={handlePanelMouseDown}
          style={{
            width: 6, flexShrink: 0, cursor: 'col-resize',
            background: leftDragging ? '#1677ff' : '#f0f0f0',
            transition: leftDragging ? 'none' : 'background 0.2s',
            borderLeft: '1px solid #e8e8e8', borderRight: '1px solid #e8e8e8',
            userSelect: 'none', alignSelf: 'stretch',
          }}
          onMouseEnter={(e) => { if (!leftDragging) (e.target as HTMLElement).style.background = '#d9d9d9'; }}
          onMouseLeave={(e) => { if (!leftDragging) (e.target as HTMLElement).style.background = '#f0f0f0'; }}
        />

        {/* 右侧：本体可视化 */}
        <Card
          title={
            <Space>
              <ApartmentOutlined />
              <span>本体模型可视化</span>
              {selectedVersion && (
                <>
                  <Tag color="blue">{selectedVersion.name}</Tag>
                  {selectedVersion.versionName && <Tag>{selectedVersion.versionName}</Tag>}
                </>
              )}
            </Space>
          }
          extra={
            browseClasses.length > 0 ? (
              <Space>
                <Segmented
                  size="small"
                  value={browseViewMode}
                  onChange={(v) => setBrowseViewMode(v as 'graph' | 'mindmap')}
                  options={[
                    { label: '本体视图', value: 'graph' },
                    { label: '思维导图', value: 'mindmap' },
                  ]}
                />
                <Button
                  size="small"
                  icon={isBrowseFullscreen ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
                  onClick={handleBrowseToggleFullscreen}
                >
                  {isBrowseFullscreen ? '退出全屏' : '全屏展示'}
                </Button>
              </Space>
            ) : undefined
          }
          size="small"
          style={{ flex: 1, minWidth: 0, paddingLeft: 8 }}
          styles={{ body: { padding: 12, position: 'relative', minWidth: 0 } }}
        >
          {!selectedVersionId ? (
            <div style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'center',
              height: '100%',
              minHeight: 520,
            }}>
              <Empty
                description={
                  <span>
                    请从左侧选择一个本体模型版本<br />
                    <Text type="secondary" style={{ fontSize: 12 }}>或导入 Markdown 文件提取新的本体模型</Text>
                  </span>
                }
              >
                <Space>
                  <UnorderedListOutlined style={{ fontSize: 40, color: '#d9d9d9' }} />
                </Space>
              </Empty>
            </div>
          ) : graphLoading ? (
            <div style={{ textAlign: 'center', padding: 80 }}><Spin tip="加载本体数据..." size="large"><div style={{ padding: 20 }}>加载本体数据...</div></Spin></div>
          ) : browseClasses.length === 0 ? (
            <Empty description="该版本暂无本体数据" style={{ marginTop: 60 }} />
          ) : (
            <>
              <div ref={browseFullscreenWrapRef} style={{
                position: 'relative',
                display: 'flex',
                flexDirection: 'column',
                height: isBrowseFullscreen ? 'calc(100vh - 32px)' : 600,
                background: isBrowseFullscreen ? '#fafafa' : 'transparent',
                padding: isBrowseFullscreen ? 16 : 0,
              }}>
                {/* 图例：独立一行，不遮挡画布内容 */}
                <div style={{ flexShrink: 0, height: 32, display: 'flex', justifyContent: 'flex-end', alignItems: 'center' }}>
                  <div style={{
                    background: 'rgba(255,255,255,0.92)', borderRadius: 6,
                    padding: '4px 12px', fontSize: 12, display: 'flex', gap: 14, alignItems: 'center',
                    boxShadow: '0 1px 4px rgba(0,0,0,0.1)',
                  }}>
                    <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                      <svg width="14" height="14"><circle cx="7" cy="7" r="6" fill="#fff" stroke="#1677ff" strokeWidth="2" /></svg>
                      <span style={{ color: '#555' }}>对象</span>
                    </span>
                    <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                      <svg width="22" height="14"><line x1="2" y1="7" x2="20" y2="7" stroke="#666" strokeWidth="1.5" /><polygon points="18,4 22,7 18,10" fill="#666" /></svg>
                      <span style={{ color: '#555' }}>对象关系</span>
                    </span>
                    <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                      <svg width="22" height="14"><line x1="2" y1="7" x2="20" y2="7" stroke="#888" strokeWidth="1.2" strokeDasharray="4,3" /></svg>
                      <span style={{ color: '#555' }}>继承</span>
                    </span>
                  </div>
                </div>
                <div
                  style={{
                    width: '100%',
                    flex: 1,
                    minHeight: 0,
                    border: '1px solid #f0f0f0',
                    borderRadius: 8,
                    background: 'linear-gradient(145deg, #f8f9fb 0%, #eef1f5 50%, #e8ecf1 100%)',
                    position: 'relative',
                    overflow: 'auto',
                  }}
                >
                  <div
                    ref={graphContainerRef}
                    id="ontology-graph-container-inner"
                    style={{
                      width: '100%',
                      height: '100%',
                    }}
                  />
                </div>
              </div>
              <div style={{ marginTop: 10, display: 'flex', gap: 24, color: '#666', fontSize: 12, alignItems: 'center' }}>
                <Text type="secondary">
                  {selectedVersion?.classCount || 0} 类 · {selectedVersion?.objectPropertyCount ?? 0} 对象属性 · {selectedVersion?.dataPropertyCount ?? 0} 数据属性 · {selectedVersion?.ruleCount ?? 0} 规则 · {selectedVersion?.individualCount ?? 0} 个体
                </Text>
                {selectedVersion?.versionName && <Text type="secondary">版本: {selectedVersion.versionName}</Text>}
                <Text type="secondary" style={{ fontStyle: 'italic', color: '#999' }}>
                  {browseViewMode === 'mindmap' ? '思维导图' : (browseClasses.some((c: any) => c.parentIri) ? '树形布局(继承)' : '力导向布局')}
                </Text>
              </div>
            </>
          )}
        </Card>
      </div>

      {/* TTL 校验 & 推理验证 Modal */}
      <Modal
        open={validateModalVisible}
        title={
          <Space>
            <SafetyCertificateOutlined />
            <span>TTL 校验 & 推理验证</span>
            {validateTarget && (
              <Tag color="blue">{validateTarget.name} {validateTarget.versionName}</Tag>
            )}
          </Space>
        }
        width="85%"
        onCancel={() => setValidateModalVisible(false)}
        footer={[
          <Button key="close" onClick={() => setValidateModalVisible(false)}>关闭</Button>,
        ]}
      >
        {validateTarget && (
          <Tabs
            activeKey={validateActiveTab}
            onChange={(key) => {
              setValidateActiveTab(key);
              if (key === 'protege') {
                setProtegeActiveTab('graph');
                loadProtegeData({ skipTtlSync: true });
              }
            }}
            items={[
              {
                key: 'validate',
                label: (
                  <span>
                    <SafetyCertificateOutlined />
                    六层校验
                  </span>
                ),
                children: (
                  <div>
                    <div style={{ marginBottom: 16 }}>
                      <Alert
                        type="info"
                        showIcon
                        message="基于 OntologyConsistencyChecker 进行六层校验：基础结构、逻辑一致性、Pellet语义推理、IRI唯一性、循环继承检测、SHACL模式校验"
                        style={{ marginBottom: 12 }}
                      />
                      <Button
                        type="primary"
                        icon={<SafetyCertificateOutlined />}
                        loading={validateLoading}
                        onClick={handleRunValidate}
                      >
                        执行校验
                      </Button>
                    </div>

                    {validateLoading && (
                      <div style={{ textAlign: 'center', padding: 40 }}>
                        <Spin size="large" tip="正在执行六层校验..." />
                      </div>
                    )}

                    {validateResult && !validateLoading && (
                      <div>
                        {/* 六层校验流程图 */}
                        <Steps
                          size="small"
                          current={Array.isArray(validateResult.layers) ? validateResult.layers.filter((l: any) => l.passed).length : (validateResult.valid ? 6 : -1)}
                          status={validateResult.valid ? 'finish' : 'error'}
                          items={[
                            { title: '基础结构', description: '名称、标签、IRI完整性', status: getLayerStatus(validateResult, 0) },
                            { title: '逻辑一致性', description: '定义域/值域有效性', status: getLayerStatus(validateResult, 1) },
                            { title: 'Pellet语义推理', description: 'OWL 2 DL 完整一致性检查', status: getLayerStatus(validateResult, 2) },
                            { title: 'IRI唯一性', description: '检测重复IRI', status: getLayerStatus(validateResult, 3) },
                            { title: '循环继承', description: '检测循环依赖', status: getLayerStatus(validateResult, 4) },
                            { title: 'SHACL模式校验', description: '本体约束检查', status: getLayerStatus(validateResult, 5) },
                          ]}
                          style={{ marginBottom: 16 }}
                        />

                        {/* 校验结果概览 */}
                        <Descriptions bordered size="small" column={2} style={{ marginBottom: 16 }}>
                          <Descriptions.Item label="本体名称">{validateResult.ontologyName}</Descriptions.Item>
                          <Descriptions.Item label="校验结果">
                            {validateResult.valid ? (
                              <Tag color="success" icon={<CheckCircleOutlined />}>通过</Tag>
                            ) : (
                              <Tag color="error" icon={<CloseCircleOutlined />}>未通过</Tag>
                            )}
                          </Descriptions.Item>
                          <Descriptions.Item label="检查时间">{validateResult.checkedAt ? new Date(validateResult.checkedAt).toLocaleString() : '-'}</Descriptions.Item>
                          <Descriptions.Item label="本体规模">{validateResult.classCount || 0} 类 / {validateResult.propertyCount || 0} 属性</Descriptions.Item>
                          <Descriptions.Item label="错误">{(validateResult.errors || []).length} 项</Descriptions.Item>
                          <Descriptions.Item label="警告">{(validateResult.warnings || []).length} 项</Descriptions.Item>
                        </Descriptions>

                        {/* 分层详细检查结果 */}
                        <div style={{ fontWeight: 600, marginBottom: 8, fontSize: 14 }}>各层检查详情</div>
                        {Array.isArray(validateResult.layers) && validateResult.layers.map((layer: any, layerIdx: number) => (
                          <Card
                            key={layerIdx}
                            size="small"
                            style={{ marginBottom: 12 }}
                            title={
                              <Space>
                                {layer.passed ? (
                                  <CheckCircleOutlined style={{ color: '#52c41a' }} />
                                ) : (
                                  <CloseCircleOutlined style={{ color: '#ff4d4f' }} />
                                )}
                                <span style={{ fontWeight: 600 }}>第{layerIdx + 1}层：{layer.name}</span>
                              </Space>
                            }
                            extra={
                              <Space>
                                {Array.isArray(layer.errors) && layer.errors.length > 0 && (
                                  <Tag color="error">{layer.errors.length} 错误</Tag>
                                )}
                                {Array.isArray(layer.warnings) && layer.warnings.length > 0 && (
                                  <Tag color="warning">{layer.warnings.length} 警告</Tag>
                                )}
                                {!layer.errors?.length && !layer.warnings?.length && (
                                  <Tag color="success">全部通过</Tag>
                                )}
                              </Space>
                            }
                          >
                            <div style={{ color: '#666', marginBottom: 8, fontSize: 13 }}>{layer.description}</div>

                            {/* 详细检查项 */}
                            {Array.isArray(layer.details) && layer.details.length > 0 && (
                              <div style={{ marginBottom: (layer.errors?.length || layer.warnings?.length) ? 12 : 0 }}>
                                <div style={{ fontSize: 12, color: '#999', marginBottom: 4, fontWeight: 600 }}>检查详情：</div>
                                {layer.details.map((detail: string, dIdx: number) => (
                                  <div key={dIdx} style={{
                                    padding: '3px 8px',
                                    marginBottom: 2,
                                    fontSize: 12,
                                    color: '#333',
                                    background: detail.includes('✗') || detail.includes('失败') ? '#fff2f0' : '#f6f8fa',
                                    borderRadius: 3,
                                    lineHeight: '22px',
                                  }}>
                                    {detail.includes('✓') ? <CheckCircleOutlined style={{ color: '#52c41a', marginRight: 6, fontSize: 11 }} /> : null}
                                    {detail.includes('✗') ? <CloseCircleOutlined style={{ color: '#ff4d4f', marginRight: 6, fontSize: 11 }} /> : null}
                                    {!detail.includes('✓') && !detail.includes('✗') ? <span style={{ color: '#1890ff', marginRight: 6 }}>•</span> : null}
                                    {detail}
                                  </div>
                                ))}
                              </div>
                            )}

                            {/* 本层错误 */}
                            {Array.isArray(layer.errors) && layer.errors.length > 0 && (
                              <div style={{ marginBottom: 8 }}>
                                <div style={{ fontSize: 12, color: '#999', marginBottom: 4, fontWeight: 600 }}>错误：</div>
                                {layer.errors.map((err: string, eIdx: number) => (
                                  <div key={eIdx} style={{
                                    padding: '5px 10px',
                                    marginBottom: 3,
                                    background: '#fff2f0',
                                    border: '1px solid #ffccc7',
                                    borderRadius: 4,
                                    fontSize: 12,
                                    color: '#cf1322',
                                  }}>
                                    <CloseCircleOutlined style={{ marginRight: 6 }} />{err}
                                  </div>
                                ))}
                              </div>
                            )}

                            {/* 本层警告 */}
                            {Array.isArray(layer.warnings) && layer.warnings.length > 0 && (
                              <div>
                                <div style={{ fontSize: 12, color: '#999', marginBottom: 4, fontWeight: 600 }}>警告：</div>
                                {layer.warnings.map((warn: string, wIdx: number) => (
                                  <div key={wIdx} style={{
                                    padding: '5px 10px',
                                    marginBottom: 3,
                                    background: '#fff7e6',
                                    border: '1px solid #ffe58f',
                                    borderRadius: 4,
                                    fontSize: 12,
                                    color: '#ad6800',
                                  }}>
                                    <WarningOutlined style={{ marginRight: 6 }} />{warn}
                                  </div>
                                ))}
                              </div>
                            )}
                          </Card>
                        ))}

                        {/* 汇总 */}
                        {validateResult.valid && (!validateResult.errors || validateResult.errors.length === 0) && (!validateResult.warnings || validateResult.warnings.length === 0) && (
                          <Alert type="success" showIcon message="TTL 校验通过，本体结构完整、逻辑一致。" />
                        )}
                        {!validateResult.valid && Array.isArray(validateResult.errors) && validateResult.errors.length > 0 && (
                          <div>
                            <Alert type="error" showIcon
                              message={`校验未通过，共 ${validateResult.errors.length} 个错误需要修复。`}
                              style={{ marginBottom: 12 }} />
                            <Card size="small" title={<span><CloseCircleOutlined style={{ color: '#ff4d4f', marginRight: 6 }} />错误清单与修复建议</span>}
                              extra={
                                <Button
                                  type="primary"
                                  icon={<ToolOutlined />}
                                  onClick={() => {
                                    setSelectedFixIndices(validateResult.errors.map((_: any, i: number) => i));
                                    setSelectedWarningIndices([]);
                                    setAutoFixModalVisible(true);
                                  }}
                                >
                                  自动修复
                                </Button>
                              }
                              style={{ marginBottom: 12 }}>
                              <List
                                size="small"
                                dataSource={validateResult.errors}
                                renderItem={(err: string, idx: number) => {
                                  const parts = err.split('→');
                                  return (
                                    <List.Item style={{ padding: '8px 12px', borderBottom: '1px solid #f0f0f0' }}>
                                      <div style={{ width: '100%' }}>
                                        <div style={{ display: 'flex', alignItems: 'flex-start', gap: 8 }}>
                                          <Tag color="error" style={{ flexShrink: 0, marginTop: 2 }}>#{idx + 1}</Tag>
                                          <div style={{ flex: 1 }}>
                                            <div style={{ color: '#cf1322', fontWeight: 500, fontSize: 13, marginBottom: parts.length > 1 ? 4 : 0 }}>
                                              {parts[0].trim()}
                                            </div>
                                            {parts.length > 1 && (
                                              <div style={{
                                                background: '#f6ffed',
                                                border: '1px solid #b7eb8f',
                                                borderRadius: 4,
                                                padding: '4px 10px',
                                                fontSize: 12,
                                                color: '#389e0d',
                                              }}>
                                                修复建议: {parts.slice(1).join('→').trim()}
                                              </div>
                                            )}
                                          </div>
                                        </div>
                                      </div>
                                    </List.Item>
                                  );
                                }}
                              />
                            </Card>
                          </div>
                        )}

                        {/* 警告清单与修复建议 */}
                        {Array.isArray(validateResult.warnings) && validateResult.warnings.length > 0 && (
                          <div style={{ marginTop: 12 }}>
                            <Alert type="warning" showIcon
                              message={`共 ${validateResult.warnings.length} 个警告，建议处理以优化本体结构。`}
                              style={{ marginBottom: 12 }} />
                            <Card size="small" title={<span><WarningOutlined style={{ color: '#faad14', marginRight: 6 }} />警告清单与修复建议</span>}
                              extra={
                                <Button
                                  type="primary"
                                  ghost
                                  icon={<ToolOutlined />}
                                  onClick={() => {
                                    setSelectedFixIndices([]);
                                    setSelectedWarningIndices(validateResult.warnings.map((_: any, i: number) => i));
                                    setAutoFixModalVisible(true);
                                  }}
                                >
                                  处理警告
                                </Button>
                              }
                              style={{ marginBottom: 12 }}>
                              <List
                                size="small"
                                dataSource={validateResult.warnings}
                                renderItem={(warn: string, idx: number) => {
                                  const parts = warn.split('→');
                                  return (
                                    <List.Item style={{ padding: '8px 12px', borderBottom: '1px solid #f0f0f0' }}>
                                      <div style={{ width: '100%' }}>
                                        <div style={{ display: 'flex', alignItems: 'flex-start', gap: 8 }}>
                                          <Tag color="warning" style={{ flexShrink: 0, marginTop: 2 }}>#{idx + 1}</Tag>
                                          <div style={{ flex: 1 }}>
                                            <div style={{ color: '#ad6800', fontWeight: 500, fontSize: 13, marginBottom: parts.length > 1 ? 4 : 0 }}>
                                              {parts[0].trim()}
                                            </div>
                                            {parts.length > 1 && (
                                              <div style={{
                                                background: '#fffbe6',
                                                border: '1px solid #ffe58f',
                                                borderRadius: 4,
                                                padding: '4px 10px',
                                                fontSize: 12,
                                                color: '#d48806',
                                              }}>
                                                修复建议: {parts.slice(1).join('→').trim()}
                                              </div>
                                            )}
                                          </div>
                                        </div>
                                      </div>
                                    </List.Item>
                                  );
                                }}
                              />
                            </Card>
                          </div>
                        )}

                        {/* 自动修复 Modal */}
                        <Modal
                          title={<span><ToolOutlined style={{ marginRight: 8 }} />自动修复 - 选择要修复的项目</span>}
                          open={autoFixModalVisible}
                          onCancel={() => setAutoFixModalVisible(false)}
                          onOk={async () => {
                            if (selectedFixIndices.length === 0 && selectedWarningIndices.length === 0) {
                              message.warning('请至少选择一个要修复的项目');
                              return;
                            }
                            if (!validateTarget) return;
                            setAutoFixLoading(true);
                            try {
                              const result = await autoFixOntology(validateTarget.id, selectedFixIndices, selectedWarningIndices);
                              if (result.fixed) {
                                message.success(`自动修复完成！成功修复 ${result.fixCount} 项，跳过 ${result.skippedCount} 项`);
                                // 更新校验结果为修复后的结果
                                if (result.afterValidation) {
                                  setValidateResult(result.afterValidation);
                                }
                                if (result.fixDetails && result.fixDetails.length > 0) {
                                  Modal.success({
                                    title: '自动修复结果',
                                    width: 560,
                                    content: (
                                      <div>
                                        <p style={{ marginBottom: 8, color: '#52c41a', fontWeight: 600 }}>
                                          成功修复 {result.fixCount} 项：
                                        </p>
                                        <ul style={{ marginBottom: 12, paddingLeft: 20 }}>
                                          {result.fixDetails.map((d: string, i: number) => (
                                            <li key={i} style={{ fontSize: 13, marginBottom: 4, color: '#389e0d' }}>{d}</li>
                                          ))}
                                        </ul>
                                        {result.skippedCount > 0 && (
                                          <>
                                            {result.skippedErrors && result.skippedErrors.length > 0 && (
                                              <>
                                                <p style={{ marginBottom: 8, color: '#faad14', fontWeight: 600 }}>
                                                  跳过 {result.skippedErrors.length} 个错误（需手动修复）：
                                                </p>
                                                <ul style={{ paddingLeft: 20 }}>
                                                  {result.skippedErrors.map((e: string, i: number) => (
                                                    <li key={i} style={{ fontSize: 13, marginBottom: 4, color: '#cf1322' }}>{e}</li>
                                                  ))}
                                                </ul>
                                              </>
                                            )}
                                            {result.skippedWarnings && result.skippedWarnings.length > 0 && (
                                              <>
                                                <p style={{ marginBottom: 8, color: '#faad14', fontWeight: 600 }}>
                                                  跳过 {result.skippedWarnings.length} 个警告（需手动处理）：
                                                </p>
                                                <ul style={{ paddingLeft: 20 }}>
                                                  {result.skippedWarnings.map((w: string, i: number) => (
                                                    <li key={i} style={{ fontSize: 13, marginBottom: 4, color: '#ad6800' }}>{w}</li>
                                                  ))}
                                                </ul>
                                              </>
                                            )}
                                          </>
                                        )}
                                        {result.afterValidation && result.afterValidation.valid && (
                                          <Alert type="success" showIcon message="修复后重新校验通过，本体结构完整、逻辑一致。" style={{ marginTop: 12 }} />
                                        )}
                                        {result.afterValidation && !result.afterValidation.valid && (
                                          <Alert type="warning" showIcon
                                            message={`修复后仍有 ${result.afterValidation.errors?.length || 0} 个错误，建议再次尝试自动修复或手动处理。`}
                                            style={{ marginTop: 12 }} />
                                        )}
                                      </div>
                                    ),
                                  });
                                }
                                setAutoFixModalVisible(false);
                              } else {
                                message.info(result.message || '没有需要修复的内容');
                              }
                            } catch (e: any) {
                              message.error('自动修复失败: ' + (e.message || '未知错误'));
                            } finally {
                              setAutoFixLoading(false);
                            }
                          }}
                          confirmLoading={autoFixLoading}
                          okText="执行修复"
                          cancelText="取消"
                          width={720}
                        >
                          {/* 错误选择区域 */}
                          {validateResult?.errors && validateResult.errors.length > 0 && (
                            <div style={{ marginBottom: 16 }}>
                              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
                                <span style={{ fontSize: 13, fontWeight: 600, color: '#cf1322' }}>
                                  <CloseCircleOutlined style={{ marginRight: 4 }} />
                                  错误 ({validateResult.errors.length} 项)，已选 <b>{selectedFixIndices.length}</b> 项
                                </span>
                                <Space size={8}>
                                  <Button size="small" onClick={() => setSelectedFixIndices(validateResult?.errors?.map((_: any, i: number) => i) || [])}>全选</Button>
                                  <Button size="small" onClick={() => setSelectedFixIndices([])}>清空</Button>
                                </Space>
                              </div>
                              <div style={{ maxHeight: 200, overflowY: 'auto', border: '1px solid #ffccc7', borderRadius: 6, padding: 8 }}>
                                <Checkbox.Group
                                  value={selectedFixIndices}
                                  onChange={(vals) => setSelectedFixIndices(vals as number[])}
                                  style={{ width: '100%' }}
                                >
                                  {validateResult.errors.map((err: string, idx: number) => {
                                    const parts = err.split('→');
                                    return (
                                      <div key={idx} style={{
                                        padding: '6px 10px',
                                        marginBottom: 4,
                                        border: selectedFixIndices.includes(idx) ? '1px solid #1677ff' : '1px solid #f0f0f0',
                                        borderRadius: 4,
                                        background: selectedFixIndices.includes(idx) ? '#f0f5ff' : '#fff',
                                        transition: 'all 0.2s',
                                      }}>
                                        <Checkbox value={idx} style={{ width: '100%' }}>
                                          <div style={{ display: 'inline-block', verticalAlign: 'top', marginLeft: 8 }}>
                                            <div style={{ color: '#cf1322', fontWeight: 500, fontSize: 12 }}>
                                              <Tag color="error" style={{ marginRight: 4, fontSize: 11 }}>#{idx + 1}</Tag>
                                              {parts[0].trim()}
                                            </div>
                                            {parts.length > 1 && (
                                              <div style={{ fontSize: 11, color: '#389e0d', marginTop: 2 }}>
                                                修复建议: {parts.slice(1).join('→').trim()}
                                              </div>
                                            )}
                                          </div>
                                        </Checkbox>
                                      </div>
                                    );
                                  })}
                                </Checkbox.Group>
                              </div>
                            </div>
                          )}

                          {/* 警告选择区域 */}
                          {validateResult?.warnings && validateResult.warnings.length > 0 && (
                            <div>
                              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
                                <span style={{ fontSize: 13, fontWeight: 600, color: '#ad6800' }}>
                                  <WarningOutlined style={{ marginRight: 4 }} />
                                  警告 ({validateResult.warnings.length} 项)，已选 <b>{selectedWarningIndices.length}</b> 项
                                </span>
                                <Space size={8}>
                                  <Button size="small" onClick={() => setSelectedWarningIndices(validateResult?.warnings?.map((_: any, i: number) => i) || [])}>全选</Button>
                                  <Button size="small" onClick={() => setSelectedWarningIndices([])}>清空</Button>
                                </Space>
                              </div>
                              <div style={{ maxHeight: 200, overflowY: 'auto', border: '1px solid #ffe58f', borderRadius: 6, padding: 8 }}>
                                <Checkbox.Group
                                  value={selectedWarningIndices}
                                  onChange={(vals) => setSelectedWarningIndices(vals as number[])}
                                  style={{ width: '100%' }}
                                >
                                  {validateResult.warnings.map((warn: string, idx: number) => {
                                    const parts = warn.split('→');
                                    return (
                                      <div key={idx} style={{
                                        padding: '6px 10px',
                                        marginBottom: 4,
                                        border: selectedWarningIndices.includes(idx) ? '1px solid #faad14' : '1px solid #f0f0f0',
                                        borderRadius: 4,
                                        background: selectedWarningIndices.includes(idx) ? '#fffbe6' : '#fff',
                                        transition: 'all 0.2s',
                                      }}>
                                        <Checkbox value={idx} style={{ width: '100%' }}>
                                          <div style={{ display: 'inline-block', verticalAlign: 'top', marginLeft: 8 }}>
                                            <div style={{ color: '#ad6800', fontWeight: 500, fontSize: 12 }}>
                                              <Tag color="warning" style={{ marginRight: 4, fontSize: 11 }}>#{idx + 1}</Tag>
                                              {parts[0].trim()}
                                            </div>
                                            {parts.length > 1 && (
                                              <div style={{ fontSize: 11, color: '#d48806', marginTop: 2 }}>
                                                修复建议: {parts.slice(1).join('→').trim()}
                                              </div>
                                            )}
                                          </div>
                                        </Checkbox>
                                      </div>
                                    );
                                  })}
                                </Checkbox.Group>
                              </div>
                            </div>
                          )}
                        </Modal>
                      </div>
                    )}
                  </div>
                ),
              },
              {
                key: 'pellet',
                label: (
                  <span>
                    <ExperimentOutlined />
                    Pellet 推理验证
                  </span>
                ),
                children: (
                  <div>
                    <Alert
                      type="info"
                      showIcon
                      message="使用 Pellet OWL 2 DL 推理器进行完整语义推理：一致性检查、分类、发现隐含关系"
                      style={{ marginBottom: 12 }}
                    />

                    <Space style={{ marginBottom: 16 }}>
                      <Button
                        type="primary"
                        icon={<ExperimentOutlined />}
                        loading={pelletLoading}
                        onClick={handlePelletReason}
                      >
                        执行 Pellet 推理
                      </Button>
                    </Space>

                    {pelletLoading && (
                      <div style={{ textAlign: 'center', padding: 20 }}><Spin tip="Pellet 推理中，可能需要数秒..."><div style={{ padding: 20 }}>Pellet 推理中，可能需要数秒...</div></Spin></div>
                    )}

                    {pelletResult && !pelletLoading && (
                      <div>
                        {pelletResult.error ? (
                          <Alert type="error" showIcon message="推理失败" description={pelletResult.message} />
                        ) : (
                          <>
                            <Descriptions size="small" bordered column={4} style={{ marginBottom: 16 }}>
                              <Descriptions.Item label="一致性">{pelletResult.consistent ? <Tag color="success">一致</Tag> : <Tag color="error">不一致</Tag>}</Descriptions.Item>
                              <Descriptions.Item label="推理器">{String(pelletResult.reasonerName ?? '-')} {String(pelletResult.reasonerVersion ?? '-')}</Descriptions.Item>
                              <Descriptions.Item label="推理耗时">{String(pelletResult.preparationTimeMs ?? '-')}ms</Descriptions.Item>
                              <Descriptions.Item label="公理总数">{String(pelletResult.totalAxioms ?? '-')}</Descriptions.Item>
                              <Descriptions.Item label="类总数">{String(pelletResult.totalClasses ?? '-')}</Descriptions.Item>
                              <Descriptions.Item label="对象属性">{String(pelletResult.totalObjectProperties ?? '-')}</Descriptions.Item>
                              <Descriptions.Item label="数据属性">{String(pelletResult.totalDatatypeProperties ?? '-')}</Descriptions.Item>
                              <Descriptions.Item label="个体总数">{String(pelletResult.totalIndividuals ?? 0)}</Descriptions.Item>
                            </Descriptions>

                            <Card size="small" title={<Space><SafetyCertificateOutlined style={{ color: '#f5222d' }} /><span>能力1：本体一致性检测</span></Space>} style={{ marginBottom: 12 }}>
                              <div style={{ color: '#666', marginBottom: 8, fontSize: 12 }}>检测本体中是否存在逻辑矛盾，如不可满足类、互斥冲突等</div>
                              {Array.isArray(pelletResult.inconsistencies) && pelletResult.inconsistencies.length > 0 ? (
                                pelletResult.inconsistencies.map((item: any, idx: number) => (
                                  <Alert key={idx} type="error" showIcon message={String(item)} style={{ marginBottom: 4 }} />
                                ))
                              ) : (
                                <Alert type="success" showIcon message="本体一致，未检测到逻辑矛盾" />
                              )}
                              {Array.isArray(pelletResult.unsatisfiableClasses) && pelletResult.unsatisfiableClasses.length > 0 && (
                                <div style={{ marginTop: 8 }}>
                                  <Text type="danger" strong>不可满足类（等同于 owl:Nothing）：</Text>
                                  <ul style={{ margin: '4px 0 0', paddingLeft: 20 }}>
                                    {pelletResult.unsatisfiableClasses.map((cls: any, idx: number) => (
                                      <li key={idx}><Text code>{String(cls)}</Text></li>
                                    ))}
                                  </ul>
                                </div>
                              )}
                              {pelletResult.equivalentClasses && typeof pelletResult.equivalentClasses === 'object' && Object.keys(pelletResult.equivalentClasses).length > 0 && (
                                <div style={{ marginTop: 8 }}>
                                  <Text strong>推断等价类：</Text>
                                  {Object.entries(pelletResult.equivalentClasses).map(([cls, equivs]: [string, any], idx: number) => (
                                    <div key={idx} style={{ padding: '2px 8px', fontSize: 12, color: '#1890ff' }}>
                                      <Tag>{cls}</Tag> 等价于 <Tag color="blue">{Array.isArray(equivs) ? equivs.join('、') : String(equivs)}</Tag>
                                    </div>
                                  ))}
                                </div>
                              )}
                              {pelletResult.disjointClasses && typeof pelletResult.disjointClasses === 'object' && Object.keys(pelletResult.disjointClasses).length > 0 && (
                                <div style={{ marginTop: 8 }}>
                                  <Text strong style={{ color: '#fa8c16' }}>互斥类关系：</Text>
                                  {Object.entries(pelletResult.disjointClasses).map(([cls, disjoints]: [string, any], idx: number) => (
                                    <div key={idx} style={{ padding: '2px 8px', fontSize: 12, color: '#fa8c16' }}>
                                      <Tag>{cls}</Tag> 互斥于 <Tag color="orange">{Array.isArray(disjoints) ? disjoints.join('、') : String(disjoints)}</Tag>
                                    </div>
                                  ))}
                                </div>
                              )}
                            </Card>

                            <Card size="small" title={<Space><ApartmentOutlined style={{ color: '#722ed1' }} /><span>能力2：类层级关系推理</span></Space>} style={{ marginBottom: 12 }}>
                              <div style={{ color: '#666', marginBottom: 8, fontSize: 12 }}>自动推断并完善概念之间的继承关系，发现隐含的父类和子类</div>
                              {pelletResult.inferredHierarchy && typeof pelletResult.inferredHierarchy === 'object' && Object.keys(pelletResult.inferredHierarchy).length > 0 ? (
                                <div style={{ marginBottom: 8 }}>
                                  <Text strong>推断子类层次：</Text>
                                  <Table
                                    size="small" bordered pagination={{ defaultPageSize: 5 }}
                                    dataSource={Object.entries(pelletResult.inferredHierarchy).map(([parent, children]: [string, any], idx: number) => ({
                                      key: idx, parent, inferredChildren: Array.isArray(children) ? children.join('、') : String(children ?? ''),
                                    }))}
                                    columns={[
                                      { title: '父类', dataIndex: 'parent', key: 'parent', width: 200 },
                                      { title: '推断子类', dataIndex: 'inferredChildren', key: 'inferredChildren' },
                                    ]}
                                  />
                                </div>
                              ) : (
                                <div style={{ marginBottom: 8 }}><Empty description="无推断的子类层次" image={Empty.PRESENTED_IMAGE_SIMPLE} /></div>
                              )}
                              {pelletResult.inferredSuperClasses && typeof pelletResult.inferredSuperClasses === 'object' && Object.keys(pelletResult.inferredSuperClasses).length > 0 ? (
                                <div>
                                  <Text strong>推断超类层次（隐含父类）：</Text>
                                  <Table
                                    size="small" bordered pagination={{ defaultPageSize: 5 }}
                                    dataSource={Object.entries(pelletResult.inferredSuperClasses).map(([cls, supers]: [string, any], idx: number) => ({
                                      key: idx, className: cls, superClassNames: Array.isArray(supers) ? supers.join('、') : String(supers ?? ''),
                                    }))}
                                    columns={[
                                      { title: '类', dataIndex: 'className', key: 'className', width: 200 },
                                      { title: '推断超类', dataIndex: 'superClassNames', key: 'superClassNames' },
                                    ]}
                                  />
                                </div>
                              ) : null}
                            </Card>

                            <Card size="small" title={<Space><NodeIndexOutlined style={{ color: '#13c2c2' }} /><span>能力3：实例归属判断</span></Space>} style={{ marginBottom: 12 }}>
                              <div style={{ color: '#666', marginBottom: 8, fontSize: 12 }}>判断个体是否属于特定概念，自动补全隐含的类型归属</div>
                              {(pelletResult.totalIndividuals ?? 0) === 0 ? (
                                <Empty description="当前本体未定义任何个体（Named Individual），如需实例推理请在 TTL 中声明个体" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                              ) : (
                                <>
                                  {pelletResult.inferredIndividualTypes && typeof pelletResult.inferredIndividualTypes === 'object' && Object.keys(pelletResult.inferredIndividualTypes).length > 0 ? (
                                    <div style={{ marginBottom: 8 }}>
                                      <Text strong>个体类型归属推断：</Text>
                                      <Table
                                        size="small" bordered pagination={{ defaultPageSize: 5 }}
                                        dataSource={Object.entries(pelletResult.inferredIndividualTypes).map(([individual, types]: [string, any], idx: number) => ({
                                          key: idx, individual, typeNames: Array.isArray(types) ? types.join('、') : String(types ?? ''),
                                        }))}
                                        columns={[
                                          { title: '个体', dataIndex: 'individual', key: 'individual', width: 200 },
                                          { title: '推断归属类型', dataIndex: 'typeNames', key: 'typeNames' },
                                        ]}
                                      />
                                    </div>
                                  ) : null}
                                  {pelletResult.classInstances && typeof pelletResult.classInstances === 'object' && Object.keys(pelletResult.classInstances).length > 0 ? (
                                    <div>
                                      <Text strong>各类实例分布：</Text>
                                      <Table
                                        size="small" bordered pagination={{ defaultPageSize: 5 }}
                                        dataSource={Object.entries(pelletResult.classInstances).map(([cls, instances]: [string, any], idx: number) => ({
                                          key: idx, className: cls, instanceNames: Array.isArray(instances) ? instances.join('、') : String(instances ?? ''),
                                        }))}
                                        columns={[
                                          { title: '类', dataIndex: 'className', key: 'className', width: 200 },
                                          { title: '包含实例', dataIndex: 'instanceNames', key: 'instanceNames' },
                                        ]}
                                      />
                                    </div>
                                  ) : null}
                                </>
                              )}
                            </Card>

                            <Card size="small" title={<Space><LinkOutlined style={{ color: '#eb2f96' }} /><span>能力4：属性与关系推导</span></Space>} style={{ marginBottom: 12 }}>
                              <div style={{ color: '#666', marginBottom: 8, fontSize: 12 }}>推导属性特征（传递性、对称性等）、逆属性关系、等价属性</div>
                              {pelletResult.propertyCharacteristics && typeof pelletResult.propertyCharacteristics === 'object' && Object.keys(pelletResult.propertyCharacteristics).length > 0 ? (
                                <div style={{ marginBottom: 8 }}>
                                  <Text strong>属性特征推导：</Text>
                                  {Object.entries(pelletResult.propertyCharacteristics).map(([prop, chars]: [string, any], idx: number) => (
                                    <div key={idx} style={{ padding: '2px 8px', fontSize: 12 }}>
                                      <Tag color="magenta">{prop}</Tag>
                                      {Array.isArray(chars) ? chars.map((c: string, ci: number) => (
                                        <Tag key={ci} style={{ fontSize: 11 }}>{c}</Tag>
                                      )) : <Tag style={{ fontSize: 11 }}>{String(chars)}</Tag>}
                                    </div>
                                  ))}
                                </div>
                              ) : (
                                <div style={{ marginBottom: 8 }}><Text type="secondary" style={{ fontSize: 12 }}>未推断出额外的属性特征</Text></div>
                              )}
                              {pelletResult.inverseProperties && typeof pelletResult.inverseProperties === 'object' && Object.keys(pelletResult.inverseProperties).length > 0 ? (
                                <div style={{ marginBottom: 8 }}>
                                  <Text strong>逆属性关系：</Text>
                                  <Table
                                    size="small" bordered pagination={{ defaultPageSize: 5 }}
                                    dataSource={Object.entries(pelletResult.inverseProperties).map(([prop, inverse]: [string, any], idx: number) => ({
                                      key: idx, property: prop, inverseProperty: String(inverse ?? ''),
                                    }))}
                                    columns={[
                                      { title: '属性', dataIndex: 'property', key: 'property', width: 200 },
                                      { title: '逆属性', dataIndex: 'inverseProperty', key: 'inverseProperty' },
                                    ]}
                                  />
                                </div>
                              ) : null}
                              {pelletResult.equivalentProperties && typeof pelletResult.equivalentProperties === 'object' && Object.keys(pelletResult.equivalentProperties).length > 0 ? (
                                <div style={{ marginBottom: 8 }}>
                                  <Text strong>等价属性：</Text>
                                  {Object.entries(pelletResult.equivalentProperties).map(([prop, equivs]: [string, any], idx: number) => (
                                    <div key={idx} style={{ padding: '2px 8px', fontSize: 12 }}>
                                      <Tag color="magenta">{prop}</Tag> 等价于 <Tag color="volcano">{Array.isArray(equivs) ? equivs.join('、') : String(equivs)}</Tag>
                                    </div>
                                  ))}
                                </div>
                              ) : null}
                              {pelletResult.inferredPropertyHierarchy && typeof pelletResult.inferredPropertyHierarchy === 'object' && Object.keys(pelletResult.inferredPropertyHierarchy).length > 0 ? (
                                <div>
                                  <Text strong>隐含属性层次：</Text>
                                  <Table
                                    size="small" bordered pagination={{ defaultPageSize: 5 }}
                                    scroll={{ y: 300 }}
                                    dataSource={Object.entries(pelletResult.inferredPropertyHierarchy).map(([parent, children]: [string, any], idx: number) => ({
                                      key: idx, parent, inferredChildren: Array.isArray(children) ? children.join('、') : String(children ?? ''),
                                    }))}
                                    columns={[
                                      { title: '父属性', dataIndex: 'parent', key: 'parent', width: 200 },
                                      { title: '推断子属性', dataIndex: 'inferredChildren', key: 'inferredChildren' },
                                    ]}
                                  />
                                </div>
                              ) : (
                                <div><Empty description="无推断的属性层次关系" image={Empty.PRESENTED_IMAGE_SIMPLE} /></div>
                              )}
                            </Card>

                            {/* ========== 能力5: 数据属性推导 ========== */}
                            <Card size="small" title={<Space><DatabaseOutlined style={{ color: '#52c41a' }} /><span>能力5：数据属性推导</span></Space>} style={{ marginBottom: 12 }}>
                              <div style={{ color: '#666', marginBottom: 8, fontSize: 12 }}>推导数据属性层次关系和数据属性所属类</div>
                              {pelletResult.inferredDataPropertyHierarchy && typeof pelletResult.inferredDataPropertyHierarchy === 'object' && Object.keys(pelletResult.inferredDataPropertyHierarchy).length > 0 ? (
                                <div style={{ marginBottom: 8 }}>
                                  <Text strong>数据属性层次：</Text>
                                  <Table
                                    size="small" bordered pagination={{ defaultPageSize: 5 }}
                                    dataSource={Object.entries(pelletResult.inferredDataPropertyHierarchy).map(([parent, children]: [string, any], idx: number) => ({
                                      key: idx, parent, inferredChildren: Array.isArray(children) ? children.join('、') : String(children ?? ''),
                                    }))}
                                    columns={[
                                      { title: '父数据属性', dataIndex: 'parent', key: 'parent', width: 200 },
                                      { title: '推断子数据属性', dataIndex: 'inferredChildren', key: 'inferredChildren' },
                                    ]}
                                  />
                                </div>
                              ) : (
                                <div style={{ marginBottom: 8 }}><Text type="secondary" style={{ fontSize: 12 }}>未推断出数据属性层次关系</Text></div>
                              )}
                              {pelletResult.dataPropertyDomains && typeof pelletResult.dataPropertyDomains === 'object' && Object.keys(pelletResult.dataPropertyDomains).length > 0 ? (
                                <div>
                                  <Text strong>数据属性定义域：</Text>
                                  <Table
                                    size="small" bordered pagination={{ defaultPageSize: 5 }}
                                    dataSource={Object.entries(pelletResult.dataPropertyDomains).map(([dp, domains]: [string, any], idx: number) => ({
                                      key: idx, dataProperty: dp, domainClasses: Array.isArray(domains) ? domains.join('、') : String(domains ?? ''),
                                    }))}
                                    columns={[
                                      { title: '数据属性', dataIndex: 'dataProperty', key: 'dataProperty', width: 200 },
                                      { title: '定义域类', dataIndex: 'domainClasses', key: 'domainClasses' },
                                    ]}
                                  />
                                </div>
                              ) : null}
                            </Card>

                            {/* ========== 能力6: SWRL 规则推导 ========== */}
                            <Card size="small" title={<Space><ThunderboltOutlined style={{ color: '#722ed1' }} /><span>能力6：SWRL 规则推导</span></Space>} style={{ marginBottom: 12 }}>
                              <div style={{ color: '#666', marginBottom: 8, fontSize: 12 }}>检查本体中的 SWRL 规则定义和推导结果</div>
                              {pelletResult.swrlRuleResults && Array.isArray(pelletResult.swrlRuleResults) && pelletResult.swrlRuleResults.length > 0 ? (
                                pelletResult.swrlRuleResults.map((item: any, idx: number) => (
                                  <Alert key={idx} type={String(item).includes('未定义') ? 'warning' : 'info'} showIcon message={String(item)} style={{ marginBottom: 4 }} />
                                ))
                              ) : (
                                <Alert type="warning" showIcon message="当前本体未定义 SWRL 规则，如需规则推理请在 TTL 中声明 SWRL 规则" />
                              )}
                            </Card>
                          </>
                        )}
                      </div>
                    )}
                  </div>
                ),
              },
              {
                key: 'protege',
                label: (
                  <span>
                    <NodeIndexOutlined />
                    Protégé 精修
                  </span>
                ),
                children: (
                  <div>
                    <Alert
                      type="info"
                      showIcon
                      message="Protégé 风格本体精修 — 通过类层次、对象属性、业务规则和可视化图形管理本体模型"
                      style={{ marginBottom: 12 }}
                    />
                    <Space style={{ marginBottom: 12 }}>
                      <Button icon={<RedoOutlined />} onClick={() => loadProtegeData()}>刷新数据</Button>
                      <Button type="primary" icon={<SaveOutlined />} loading={protegeSaving} onClick={handleSaveTtl}>保存 TTL</Button>
                      <Button icon={<DownloadOutlined />} onClick={handleExportForProtege}>导出 TTL</Button>
                    </Space>

                    <Tabs
                      activeKey={protegeActiveTab}
                      onChange={(key) => {
                        setProtegeActiveTab(key);
                        if (key === 'graph') {
                          // 切换到可视化时，延迟渲染确保 DOM 已挂载
                          setTimeout(() => renderProtegeGraph(), 100);
                        }
                      }}
                      type="card"
                      size="small"
                      items={[
                        {
                          key: 'classes',
                          label: <span><ApartmentOutlined /> 类层次（对象实体）</span>,
                          children: (
                            <div>
                              <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'space-between' }}>
                                <Text type="secondary">管理本体的 OWL 类层次结构，支持添加、编辑、删除类及其继承关系</Text>
                                <Button size="small" type="primary" icon={<PlusOutlined />} onClick={handleAddClass}>添加类（对象）</Button>
                              </div>
                              {(() => {
                                const { columns, dataSource } = buildClassColumns(protegeClasses);
                                return (
                                  <>
                                    <div style={{ marginBottom: 8 }}>
                                      <Text type="secondary" style={{ fontSize: 12 }}>共 <Text strong>{protegeClasses.length}</Text> 个类</Text>
                                    </div>
                                    <Table
                                      size="small"
                                      bordered
                                      dataSource={dataSource}
                                      rowKey="id"
                                      pagination={{ size: 'small', showSizeChanger: true, defaultPageSize: 20, pageSizeOptions: ['10', '20', '50', '100'], showTotal: (total) => `共 ${total} 条` }}
                                      scroll={{ y: 420 }}
                                      columns={columns}
                                    />
                                  </>
                                );
                              })()}
                            </div>
                          ),
                        },
                        {
                          key: 'properties',
                          label: <span><LinkOutlined /> 对象属性关系（Link）</span>,
                          children: (
                            <div>
                              <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'space-between' }}>
                                <Text type="secondary">管理本体的 OWL 对象属性，定义类与类之间的关系</Text>
                                <Button size="small" type="primary" icon={<PlusOutlined />} onClick={handleAddLink}>添加对象属性关系</Button>
                              </div>

                              {/* 关系统计概览 */}
                              {protegeProperties.length > 0 && (
                                <Card size="small" style={{ marginBottom: 12 }} title={<Text strong style={{ fontSize: 13 }}>关系连接概览</Text>}>
                                  <Row gutter={16}>
                                    <Col span={6}>
                                      <Statistic title="关系总数" value={protegeProperties.length} valueStyle={{ fontSize: 20, color: '#1677ff' }} />
                                    </Col>
                                    <Col span={6}>
                                      <Statistic
                                        title="起始类数"
                                        value={new Set(protegeProperties.map((p: any) => p.sourceType).filter(Boolean)).size}
                                        valueStyle={{ fontSize: 20, color: '#52c41a' }}
                                      />
                                    </Col>
                                    <Col span={6}>
                                      <Statistic
                                        title="目标类数"
                                        value={new Set(protegeProperties.map((p: any) => p.targetType).filter(Boolean)).size}
                                        valueStyle={{ fontSize: 20, color: '#fa8c16' }}
                                      />
                                    </Col>
                                    <Col span={6}>
                                      <Statistic
                                        title="涉及类总数"
                                        value={new Set([...protegeProperties.map((p: any) => p.sourceType), ...protegeProperties.map((p: any) => p.targetType)].filter(Boolean)).size}
                                        valueStyle={{ fontSize: 20, color: '#722ed1' }}
                                      />
                                    </Col>
                                  </Row>
                                </Card>
                              )}

                              {/* 按起始类分组的关系视图 */}
                              {protegeProperties.length > 0 && (() => {
                                const groupedBySource: Record<string, any[]> = {};
                                protegeProperties.forEach((prop: any) => {
                                  const src = prop.sourceType || '未指定';
                                  if (!groupedBySource[src]) groupedBySource[src] = [];
                                  groupedBySource[src].push(prop);
                                });
                                return (
                                  <Collapse
                                    size="small"
                                    defaultActiveKey={Object.keys(groupedBySource).slice(0, 5)}
                                    style={{ marginBottom: 12 }}
                                    items={Object.entries(groupedBySource).map(([sourceIri, rels]: [string, any[]], idx: number) => {
                                      const srcClass = protegeClasses.find((c: any) => c.iri === sourceIri || c.label === sourceIri);
                                      const srcLabel = srcClass?.label || sourceIri?.split('/').pop() || sourceIri;
                                      const outDegree = rels.length;
                                      const inDegree = protegeProperties.filter((p: any) => p.targetType === sourceIri).length;
                                      return {
                                        key: `group-${idx}`,
                                        label: (
                                          <Space>
                                            <Tag color={NODE_COLORS[protegeClasses.indexOf(srcClass) % NODE_COLORS.length]}>{srcLabel}</Tag>
                                            <Text type="secondary" style={{ fontSize: 11 }}>出度: {outDegree}</Text>
                                            <Text type="secondary" style={{ fontSize: 11 }}>入度: {inDegree}</Text>
                                          </Space>
                                        ),
                                        children: (
                                          <Table
                                            size="small"
                                            bordered
                                            dataSource={rels.map((r: any, rIdx: number) => ({
                                              ...r,
                                              _rKey: `${sourceIri}-${rIdx}`,
                                            }))}
                                            rowKey="_rKey"
                                            pagination={{ size: 'small', showSizeChanger: false, defaultPageSize: 10, showTotal: (total) => `共 ${total} 条` }}
                                            columns={[
                                              {
                                                title: '起始类', dataIndex: 'sourceType', key: 'src', width: 160,
                                                render: (text: string) => {
                                                  const c = protegeClasses.find((cls: any) => cls.iri === text || cls.label === text);
                                                  const label = c ? c.label : (text || '-');
                                                  return c
                                                    ? <Tooltip title={label}><Tag color={NODE_COLORS[protegeClasses.indexOf(c) % NODE_COLORS.length]}>{label}</Tag></Tooltip>
                                                    : <Tooltip title={label}><Text style={{ fontSize: 12 }}>{label}</Text></Tooltip>;
                                                },
                                              },
                                              {
                                                title: '关系', key: 'relation', width: 234,
                                                render: (_: any, record: any) => (
                                                  <Tooltip title={record.label || '-'}>
                                                    <Space>
                                                      <ArrowRightOutlined style={{ color: '#1677ff' }} />
                                                      <Tag color="purple">{record.label || '-'}</Tag>
                                                    </Space>
                                                  </Tooltip>
                                                ),
                                              },
                                              {
                                                title: '目标类', dataIndex: 'targetType', key: 'tgt', width: 160,
                                                render: (text: string) => {
                                                  const c = protegeClasses.find((cls: any) => cls.iri === text || cls.label === text);
                                                  const label = c ? c.label : (text || '-');
                                                  return c
                                                    ? <Tooltip title={label}><Tag color={NODE_COLORS[protegeClasses.indexOf(c) % NODE_COLORS.length]}>{label}</Tag></Tooltip>
                                                    : <Tooltip title={label}><Text style={{ fontSize: 12 }}>{label}</Text></Tooltip>;
                                                },
                                              },
                                              {
                                                title: 'IRI', dataIndex: 'iri', key: 'iri', width: 120, ellipsis: true,
                                                render: (text: string) => <Tooltip title={text}><Text copyable style={{ fontSize: 11 }}>{text}</Text></Tooltip>,
                                              },
                                              {
                                                title: '描述', dataIndex: 'description', key: 'desc', ellipsis: true,
                                                render: (text: string) => <Tooltip title={text || '-'}><Text type="secondary" style={{ fontSize: 11 }}>{text || '-'}</Text></Tooltip>,
                                              },
                                              {
                                                title: '操作', key: 'actions', width: 140,
                                                render: (_: any, record: any) => (
                                                  <Space size="small">
                                                    <Button size="small" type="link" onClick={() => { setSelectedEdge(record); handleEditLink(record); }}>编辑</Button>
                                                    <Popconfirm title={`确认删除关系「${record.label}」？`} onConfirm={() => handleDeleteLinkById(record.id)} okText="删除" cancelText="取消">
                                                      <Button size="small" type="link" danger>删除</Button>
                                                    </Popconfirm>
                                                  </Space>
                                                ),
                                              },
                                            ]}
                                          />
                                        ),
                                      };
                                    })}
                                  />
                                );
                              })()}

                            </div>
                          ),
                        },
                        {
                          key: 'dataProperties',
                          label: <span><DatabaseOutlined /> 数据属性 (DatatypeProperty)</span>,
                          children: (
                            <div>
                              <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'space-between' }}>
                                <Text type="secondary">管理本体的 OWL 数据属性（DatatypeProperty），定义类到 XML Schema 数据类型的属性</Text>
                                <Button size="small" type="primary" icon={<PlusOutlined />} onClick={() => handleAddDataProperty()}>添加数据属性</Button>
                              </div>
                              {(() => {
                                const groupedByDomain: Record<string, { cls: any; props: any[] }> = {};
                                (protegeClasses || []).forEach((cls: any) => {
                                  if (cls.propertiesJson) {
                                    try {
                                      const props = typeof cls.propertiesJson === 'string' ? JSON.parse(cls.propertiesJson) : cls.propertiesJson;
                                      if (props && props.length > 0) {
                                        groupedByDomain[cls.id] = { cls, props };
                                      }
                                    } catch { /* ignore */ }
                                  }
                                });
                                const domainKeys = Object.keys(groupedByDomain);
                                if (domainKeys.length === 0) {
                                  return <Empty description="暂无数据属性" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
                                }
                                const totalProps = domainKeys.reduce((sum, k) => sum + groupedByDomain[k].props.length, 0);
                                return (
                                  <>
                                    <div style={{ marginBottom: 8 }}>
                                      <Text type="secondary" style={{ fontSize: 12 }}>共 <Text strong>{domainKeys.length}</Text> 个类，<Text strong>{totalProps}</Text> 个数据属性</Text>
                                    </div>
                                    <Collapse
                                      size="small"
                                      defaultActiveKey={domainKeys.slice(0, 5)}
                                      items={domainKeys.map((classId, idx) => {
                                        const { cls, props } = groupedByDomain[classId];
                                        const colorIdx = protegeClasses.indexOf(cls);
                                        return {
                                          key: classId,
                                          label: (
                                            <Space>
                                              <Tag color={NODE_COLORS[colorIdx % NODE_COLORS.length]}>{cls.label || cls.iri?.split('/').pop()}</Tag>
                                              <Text type="secondary" style={{ fontSize: 11 }}>{props.length} 个属性</Text>
                                            </Space>
                                          ),
                                          children: (
                                            <Table
                                              size="small"
                                              bordered
                                              dataSource={props.map((p: any, pIdx: number) => ({ ...p, _key: `${classId}-${pIdx}` }))}
                                              rowKey="_key"
                                              pagination={false}
                                              columns={[
                                                {
                                                  title: '属性名称', dataIndex: 'label', key: 'label', width: 160,
                                                  render: (text: string) => <Tag color="cyan">{text || '-'}</Tag>,
                                                },
                                                {
                                                  title: 'IRI', dataIndex: 'iri', key: 'iri', ellipsis: true, width: 200,
                                                  render: (text: string) => <Tooltip title={text}><Text copyable style={{ fontSize: 12 }}>{text}</Text></Tooltip>,
                                                },
                                                {
                                                  title: '值域 (Range)', dataIndex: 'range', key: 'range', width: 140,
                                                  render: (text: string) => {
                                                    if (!text) return <Tag>xsd:string</Tag>;
                                                    return <Tag color="volcano">{text.replace(/^xsd:/, 'xsd:')}</Tag>;
                                                  },
                                                },
                                                {
                                                  title: '描述', dataIndex: 'description', key: 'desc', ellipsis: true,
                                                  render: (text: string) => <Text type="secondary" style={{ fontSize: 12 }}>{text || '-'}</Text>,
                                                },
                                                {
                                                  title: '操作', key: 'actions', width: 140,
                                                  render: (_: any, record: any) => (
                                                    <Space size="small">
                                                      <Button size="small" type="link" onClick={() => handleEditDataProperty(record, classId)}>编辑</Button>
                                                      <Popconfirm title={`确认删除数据属性「${record.label}」？`} onConfirm={() => handleDeleteDataProperty(record, classId)} okText="删除" cancelText="取消">
                                                        <Button size="small" type="link" danger>删除</Button>
                                                      </Popconfirm>
                                                    </Space>
                                                  ),
                                                },
                                              ]}
                                            />
                                          ),
                                        };
                                      })}
                                    />
                                  </>
                                );
                              })()}
                            </div>
                          ),
                        },
                        {
                          key: 'subClassOf',
                          label: <span><ApartmentOutlined /> 继承类 (subClassOf)</span>,
                          children: (
                            <div>
                              <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'space-between' }}>
                                <Text type="secondary">管理本体的 OWL 类继承关系（rdfs:subClassOf），定义类之间的父子层级结构</Text>
                                <Button size="small" type="primary" icon={<PlusOutlined />} onClick={handleAddSubClassOf}>添加继承关系</Button>
                              </div>
                              {(() => {
                                // 从 protegeClasses 中提取所有有 parentIri 的继承关系
                                const subClassOfList = (protegeClasses || [])
                                  .filter((cls: any) => cls.parentIri)
                                  .map((cls: any) => {
                                    const parent = protegeClasses.find((c: any) => iriMatches(c.iri, cls.parentIri));
                                    return {
                                      key: cls.id,
                                      childId: cls.id,
                                      childIri: cls.iri,
                                      childLabel: cls.label || cls.iri?.split('/').pop() || '-',
                                      parentId: parent?.id || '',
                                      parentIri: cls.parentIri,
                                      parentLabel: parent?.label || cls.parentIri?.split('/').pop() || '-',
                                      childDescription: cls.description || '',
                                      parentDescription: parent?.description || '',
                                    };
                                  });
                                if (subClassOfList.length === 0) {
                                  return <Empty description="暂无继承关系" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
                                }
                                return (
                                  <>
                                    <div style={{ marginBottom: 8 }}>
                                      <Text type="secondary" style={{ fontSize: 12 }}>共 <Text strong>{subClassOfList.length}</Text> 条继承关系 (rdfs:subClassOf)</Text>
                                    </div>
                                    <Table
                                      size="small"
                                      bordered
                                      dataSource={subClassOfList}
                                      rowKey="key"
                                      pagination={{ size: 'small', showSizeChanger: false, defaultPageSize: 10, showTotal: (total) => `共 ${total} 条` }}
                                      scroll={{ y: 420 }}
                                      columns={[
                                        {
                                          title: '序号', key: 'index', width: 60, align: 'center',
                                          render: (_: any, __: any, index: number) => index + 1,
                                        },
                                        {
                                          title: '子类 (SubClass)', key: 'child', width: 180,
                                          render: (_: any, record: any) => {
                                            const colorIdx = protegeClasses.findIndex((c: any) => c.iri === record.childIri);
                                            return (
                                              <Tooltip title={record.childDescription || record.childIri}>
                                                <Tag color={NODE_COLORS[colorIdx % NODE_COLORS.length]}>{record.childLabel}</Tag>
                                              </Tooltip>
                                            );
                                          },
                                        },
                                        {
                                          title: 'IRI', key: 'childIri', width: 200, ellipsis: true,
                                          render: (_: any, record: any) => (
                                            <Tooltip title={record.childIri}><Text copyable style={{ fontSize: 12 }}>{record.childIri}</Text></Tooltip>
                                          ),
                                        },
                                        {
                                          title: '继承关系', key: 'relation', width: 100, align: 'center',
                                          render: () => (
                                            <Space>
                                              <ArrowRightOutlined style={{ color: '#722ed1' }} />
                                              <Text strong style={{ color: '#722ed1', fontSize: 12 }}>rdfs:subClassOf</Text>
                                            </Space>
                                          ),
                                        },
                                        {
                                          title: '父类 (SuperClass)', key: 'parent', width: 180,
                                          render: (_: any, record: any) => {
                                            const colorIdx = protegeClasses.findIndex((c: any) => c.iri === record.parentIri);
                                            return (
                                              <Tooltip title={record.parentDescription || record.parentIri}>
                                                <Tag color={NODE_COLORS[colorIdx % NODE_COLORS.length]}>{record.parentLabel}</Tag>
                                              </Tooltip>
                                            );
                                          },
                                        },
                                        {
                                          title: '父类 IRI', key: 'parentIri', ellipsis: true,
                                          render: (_: any, record: any) => (
                                            <Tooltip title={record.parentIri}><Text copyable style={{ fontSize: 12 }}>{record.parentIri}</Text></Tooltip>
                                          ),
                                        },
                                        {
                                          title: '操作', key: 'actions', width: 140,
                                          render: (_: any, record: any) => (
                                            <Space size="small">
                                              <Button size="small" type="link" onClick={() => handleEditSubClassOf(record)}>编辑</Button>
                                              <Popconfirm title={`确认删除继承关系「${record.childLabel} → ${record.parentLabel}」？`} onConfirm={() => handleDeleteSubClassOf(record)} okText="删除" cancelText="取消">
                                                <Button size="small" type="link" danger>删除</Button>
                                              </Popconfirm>
                                            </Space>
                                          ),
                                        },
                                      ]}
                                    />
                                  </>
                                );
                              })()}
                            </div>
                          ),
                        },
                        {
                          key: 'rules',
                          label: <span><ThunderboltOutlined /> 业务规则 (Rule)</span>,
                          children: (
                            <div>
                              <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'space-between' }}>
                                <Text type="secondary">管理本体的业务规则，包括条件规则、事件规则、时序规则和组合规则</Text>
                                <Button size="small" type="primary" icon={<PlusOutlined />} onClick={handleAddRule}>添加规则</Button>
                              </div>
                              <Table
                                size="small"
                                bordered
                                loading={rulesLoading}
                                dataSource={protegeRules}
                                rowKey="id"
                                pagination={{ size: 'small', showSizeChanger: true, defaultPageSize: 20, pageSizeOptions: ['10', '20', '50', '100', '200'], showTotal: (total) => `共 ${total} 条` }}
                                scroll={{ y: 420, x: 1472 }}
                                columns={[
                                  {
                                    title: '规则名称', dataIndex: 'name', key: 'name', width: 150,
                                    render: (text: string) => <Text strong>{text || '-'}</Text>,
                                  },
                                  {
                                    title: '描述', dataIndex: 'description', key: 'description', width: 120, ellipsis: true,
                                    render: (text: string) => text ? <Text style={{ fontSize: 12 }}>{text}</Text> : <Text type="secondary" style={{ fontSize: 12 }}>-</Text>,
                                  },
                                  {
                                    title: '类型', dataIndex: 'type', key: 'type', width: 80,
                                    render: (text: string) => {
                                      const map: Record<string, { label: string; color: string }> = {
                                        CONDITION: { label: '条件规则', color: 'blue' },
                                        EVENT: { label: '事件规则', color: 'orange' },
                                        TEMPORAL: { label: '时序规则', color: 'purple' },
                                        COMPOSITE: { label: '组合规则', color: 'cyan' },
                                        SWRL: { label: 'SWRL规则', color: 'geekblue' },
                                      };
                                      const info = map[text] || { label: text, color: 'default' };
                                      return <Tag color={info.color}>{info.label}</Tag>;
                                    },
                                  },
                                  {
                                    title: '优先级', dataIndex: 'priority', key: 'priority', width: 64,
                                    render: (text: string) => {
                                      const map: Record<string, { label: string; color: string }> = {
                                        CRITICAL: { label: '严重', color: 'red' },
                                        HIGH: { label: '高', color: 'orange' },
                                        MEDIUM: { label: '中', color: 'blue' },
                                        LOW: { label: '低', color: 'default' },
                                      };
                                      const info = map[text] || { label: text, color: 'default' };
                                      return <Tag color={info.color}>{info.label}</Tag>;
                                    },
                                  },
                                  {
                                    title: '状态', dataIndex: 'status', key: 'status', width: 64,
                                    render: (text: string, record: any) => {
                                      const map: Record<string, { label: string; color: string }> = {
                                        DRAFT: { label: '草稿', color: 'default' },
                                        ACTIVE: { label: '已激活', color: 'success' },
                                        DEPRECATED: { label: '已弃用', color: 'error' },
                                      };
                                      const info = map[text] || { label: text, color: 'default' };
                                      return (
                                        <Tag
                                          color={info.color}
                                          style={{ cursor: 'pointer' }}
                                          onClick={() => handleToggleRuleStatus(record)}
                                        >
                                          {info.label}
                                        </Tag>
                                      );
                                    },
                                  },
                                  {
                                    title: '置信度', dataIndex: 'confidence', key: 'confidence', width: 56,
                                    render: (val: number) => val != null ? <Text style={{ fontSize: 12 }}>{(val * 100).toFixed(0)}%</Text> : '-',
                                  },
                                  {
                                    title: 'SWRL 规则', dataIndex: 'swrlRule', key: 'swrlRule', ellipsis: true, width: 360,
                                    render: (text: string) => {
                                      if (!text) return <Text type="secondary" style={{ fontSize: 12 }}>-</Text>;
                                      return (
                                        <Tooltip
                                          title={
                                            <pre style={{ margin: 0, fontSize: 11, maxHeight: 300, overflow: 'auto', whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
                                              {text}
                                            </pre>
                                          }
                                        >
                                          <Text code copyable={{ text }} style={{ fontSize: 11 }}>
                                            {text.length > 80 ? text.substring(0, 80) + '...' : text}
                                          </Text>
                                        </Tooltip>
                                      );
                                    },
                                  },
                                  {
                                    title: '涉及的类', dataIndex: 'involvedClasses', key: 'involvedClasses', width: 150,
                                    render: (text: string) => {
                                      if (!text) return <Text type="secondary" style={{ fontSize: 12 }}>-</Text>;
                                      try {
                                        const arr = typeof text === 'string' ? JSON.parse(text) : text;
                                        if (Array.isArray(arr) && arr.length > 0) {
                                          return <span>{arr.map((c: string, i: number) => <Tag key={i} color="blue" style={{ fontSize: 11, marginBottom: 2 }}>{c.split('#').pop() || c.split('/').pop() || c}</Tag>)}</span>;
                                        }
                                        return <Text type="secondary" style={{ fontSize: 12 }}>-</Text>;
                                      } catch { return <Text type="secondary" style={{ fontSize: 12 }}>{text}</Text>; }
                                    },
                                  },
                                  {
                                    title: '涉及的数据属性', dataIndex: 'involvedDataProperties', key: 'involvedDataProperties', width: 150,
                                    render: (text: string) => {
                                      if (!text) return <Text type="secondary" style={{ fontSize: 12 }}>-</Text>;
                                      try {
                                        const arr = typeof text === 'string' ? JSON.parse(text) : text;
                                        if (Array.isArray(arr) && arr.length > 0) {
                                          return <span>{arr.map((p: string, i: number) => <Tag key={i} color="green" style={{ fontSize: 11, marginBottom: 2 }}>{p.split('#').pop() || p.split('/').pop() || p}</Tag>)}</span>;
                                        }
                                        return <Text type="secondary" style={{ fontSize: 12 }}>-</Text>;
                                      } catch { return <Text type="secondary" style={{ fontSize: 12 }}>{text}</Text>; }
                                    },
                                  },
                                  {
                                    title: '条件', dataIndex: 'conditionJson', key: 'conditionJson', ellipsis: true, width: 150,
                                    render: (text: string) => {
                                      if (!text) return <Text type="secondary" style={{ fontSize: 12 }}>-</Text>;
                                      try {
                                        const obj = JSON.parse(text);
                                        return <Tooltip title={JSON.stringify(obj, null, 2)}><Text style={{ fontSize: 12 }} ellipsis>{{ ...obj, _preview: '点击查看' }.toString()}</Text></Tooltip>;
                                      } catch {
                                        return <Text type="secondary" style={{ fontSize: 12 }} ellipsis>{text}</Text>;
                                      }
                                    },
                                  },
                                  {
                                    title: '操作', key: 'actions', width: 128,
                                    render: (_: any, record: any) => (
                                      <Space size="small">
                                        <Button size="small" type="link" onClick={() => handleEditRule(record)}>编辑</Button>
                                        <Button size="small" type="link" onClick={() => handleToggleRuleStatus(record)}>
                                          {record.status === 'ACTIVE' ? '停用' : '激活'}
                                        </Button>
                                        <Popconfirm title={`确认删除规则「${record.name}」？`} onConfirm={() => handleDeleteRule(record.id)} okText="删除" cancelText="取消">
                                          <Button size="small" type="link" danger>删除</Button>
                                        </Popconfirm>
                                      </Space>
                                    ),
                                  },
                                ]}
                              />
                            </div>
                          ),
                        },
                        {
                          key: 'individuals',
                          label: <span><UserOutlined /> 个体 (Individual)</span>,
                          children: (
                            <div>
                              <div style={{ marginBottom: 12 }}>
                                <Text type="secondary">管理本体的 OWL 命名个体（Named Individual），个体是类的具体实例</Text>
                              </div>
                              <div style={{ marginBottom: 8 }}>
                                <Text type="secondary" style={{ fontSize: 12 }}>共 <Text strong>{protegeIndividuals.length}</Text> 个个体</Text>
                              </div>
                              {protegeIndividuals.length > 0 ? (
                                <Table
                                  size="small"
                                  bordered
                                  dataSource={protegeIndividuals.map((ind: any, idx: number) => ({ ...ind, key: idx }))}
                                  pagination={{ size: 'small', showSizeChanger: false, defaultPageSize: 20, showTotal: (total) => `共 ${total} 条` }}
                                  scroll={{ y: 420 }}
                                  columns={[
                                    {
                                      title: 'IRI', dataIndex: 'iri', key: 'iri', ellipsis: true,
                                      render: (text: string) => <Text code style={{ fontSize: 11 }}>{text}</Text>,
                                    },
                                    {
                                      title: '标签', dataIndex: 'label', key: 'label', width: 150,
                                      render: (text: string) => <Text strong>{text || '-'}</Text>,
                                    },
                                    {
                                      title: '所属类', dataIndex: 'types', key: 'types', width: 250,
                                      render: (types: string[]) => {
                                        if (!types || types.length === 0) return <Text type="secondary">-</Text>;
                                        return <span>{types.map((t: string, i: number) => <Tag key={i} color="blue" style={{ fontSize: 11, marginBottom: 2 }}>{t.split('#').pop() || t.split('/').pop() || t}</Tag>)}</span>;
                                      },
                                    },
                                  ]}
                                />
                              ) : (
                                <Empty description="当前本体未定义任何个体（Named Individual），可通过 Markdown 自动提取或编辑 TTL 文件添加个体" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                              )}
                            </div>
                          ),
                        },
                        {
                          key: 'graph',
                          label: <span><TableOutlined /> 本体可视化</span>,
                          children: (
                            <div>
                              <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                                <Text type="secondary">
                                  以{protegeViewMode === 'mindmap' ? '思维导图' : '图形'}方式浏览本体模型的类层次结构和对象属性关系（点击节点/边查看详情）
                                </Text>
                                <Space>
                                  <Segmented
                                    size="small"
                                    value={protegeViewMode}
                                    onChange={(v) => setProtegeViewMode(v as 'graph' | 'mindmap')}
                                    options={[
                                      { label: <span><TableOutlined /> 本体视图</span>, value: 'graph' },
                                      { label: <span><ApartmentOutlined /> 思维导图</span>, value: 'mindmap' },
                                    ]}
                                  />
                                  <Button
                                    size="small"
                                    icon={<DownloadOutlined />}
                                    onClick={handleExportProtegeGraph}
                                    disabled={protegeClasses.length === 0}
                                  >
                                    导出本体视图
                                  </Button>
                                  <Button
                                    size="small"
                                    icon={<DownloadOutlined />}
                                    onClick={handleExportProtegeMindmap}
                                    disabled={protegeClasses.length === 0}
                                  >
                                    导出思维导图
                                  </Button>
                                  <Button size="small" icon={<PlusOutlined />} onClick={handleAddClass}>添加类</Button>
                                  <Button size="small" icon={<PlusOutlined />} onClick={handleAddLink}>添加关系</Button>
                                  <Button
                                    size="small"
                                    icon={isProtegeFullscreen ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
                                    onClick={handleProtegeToggleFullscreen}
                                    disabled={protegeClasses.length === 0}
                                  >
                                    {isProtegeFullscreen ? '退出全屏' : '全屏展示'}
                                  </Button>
                                </Space>
                              </div>
                              <Spin spinning={protegeLoading}>
                                <div ref={protegeFullscreenWrapRef} style={isProtegeFullscreen ? { background: '#fafafa', padding: 16, height: '100vh', overflow: 'auto' } : undefined}>
                                <Row gutter={16}>
                                  <Col span={selectedNode || selectedEdge ? 16 : 24}>
                                    <div style={{ position: 'relative' }}>
                                      {/* 图例 */}
                                      <div style={{
                                        position: 'absolute', top: 8, right: 8, zIndex: 10,
                                        background: 'rgba(255,255,255,0.92)', borderRadius: 6,
                                        padding: '6px 12px', fontSize: 12, display: 'flex', gap: 14, alignItems: 'center',
                                        boxShadow: '0 1px 4px rgba(0,0,0,0.1)',
                                      }}>
                                        <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                                          <svg width="14" height="14"><circle cx="7" cy="7" r="6" fill="#fff" stroke="#1677ff" strokeWidth="2" /></svg>
                                          <span style={{ color: '#555' }}>对象</span>
                                        </span>
                                        <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                                          <svg width="22" height="14"><line x1="2" y1="7" x2="20" y2="7" stroke="#666" strokeWidth="1.5" /><polygon points="18,4 22,7 18,10" fill="#666" /></svg>
                                          <span style={{ color: '#555' }}>对象关系</span>
                                        </span>
                                        <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                                          <svg width="22" height="14"><line x1="2" y1="7" x2="20" y2="7" stroke="#888" strokeWidth="1.2" strokeDasharray="4,3" /></svg>
                                          <span style={{ color: '#555' }}>继承</span>
                                        </span>
                                      </div>
                                      {/* 缩放控制 */}
                                      <div style={{
                                        position: 'absolute', bottom: 12, right: 12, zIndex: 10,
                                        background: 'rgba(255,255,255,0.92)', borderRadius: 6,
                                        padding: '4px 8px', display: 'flex', gap: 4, alignItems: 'center',
                                        boxShadow: '0 1px 4px rgba(0,0,0,0.1)',
                                      }}>
                                        <Button size="small" icon={<PlusOutlined />} onClick={handleZoomIn} title="放大" />
                                        <Text style={{ fontSize: 12, minWidth: 40, textAlign: 'center' }}>{Math.round(graphZoom * 100)}%</Text>
                                        <Button size="small" icon={<MinusOutlined />} onClick={handleZoomOut} title="缩小" />
                                        <Button size="small" onClick={handleZoomReset} title="重置">重置</Button>
                                      </div>
                                      {/* 画布容器 - 使用 overflow:hidden 依赖 G6 内置拖拽和缩放 */}
                                      <div
                                        style={{
                                          position: 'relative',
                                          width: '100%', height: isProtegeFullscreen ? 'calc(100vh - 32px)' : 650, border: '1px solid #f0f0f0',
                                          borderRadius: 8, background: '#fafafa', overflow: 'hidden',
                                        }}
                                      >
                                        {/* 连线模式提示条 */}
                                        {edgeCreating && contextMenuNode && (
                                          <div style={{
                                            position: 'absolute',
                                            top: 8,
                                            left: '50%',
                                            transform: 'translateX(-50%)',
                                            zIndex: 100,
                                            background: '#1677ff',
                                            color: '#fff',
                                            padding: '6px 16px',
                                            borderRadius: 4,
                                            fontSize: 13,
                                            display: 'flex',
                                            alignItems: 'center',
                                            gap: 8,
                                            boxShadow: '0 2px 6px rgba(22,119,255,0.3)',
                                          }}>
                                            <LinkOutlined />
                                            <span>
                                              连线模式：请点击目标节点以创建关系
                                            </span>
                                            <Button
                                              size="small"
                                              type="text"
                                              style={{ color: '#fff', marginLeft: 8 }}
                                              onClick={() => {
                                                // 清除源节点的选中状态
                                                if (protegeGraphInstRef.current && contextMenuNode?.id) {
                                                  try {
                                                    protegeGraphInstRef.current.setElementState(contextMenuNode.id, 'selected', false);
                                                  } catch {}
                                                }
                                                setEdgeCreating(false);
                                                setContextMenuNode(null);
                                              }}
                                            >
                                              取消
                                            </Button>
                                          </div>
                                        )}
                                        <div
                                          ref={protegeGraphRef}
                                          id="protege-graph-container-inner"
                                          style={{
                                            width: '100%',
                                            height: '100%',
                                          }}
                                        />
                                      </div>
                                    </div>
                                  </Col>
                                  {(selectedNode || selectedEdge) && (
                                    <Col span={8} style={isProtegeFullscreen ? { maxHeight: 'calc(100vh - 32px)', overflow: 'auto' } : undefined}>
                                      {undoStackRef.current.length > 0 && (
                                        <div style={{ marginBottom: 8, display: 'flex', gap: 6, alignItems: 'center' }}>
                                          <Button size="small" icon={<EditOutlined />} onClick={handleUndoLast}>撤销 ({undoStackRef.current.length})</Button>
                                          {redoStackRef.current.length > 0 && (
                                            <Button size="small" onClick={handleRedoLast}>恢复 ({redoStackRef.current.length})</Button>
                                          )}
                                        </div>
                                      )}
                                      {selectedNode && <>
                                        <Card
                                          size="small"
                                          title={
                                            <Space>
                                              <Tag color={selectedNode.color || NODE_COLORS[selectedNode.colorIndex % NODE_COLORS.length]}>
                                                {selectedNode.label || '未命名类'}
                                              </Tag>
                                              <span style={{ fontSize: 12, color: '#888' }}>对象类型</span>
                                            </Space>
                                          }
                                          extra={
                                            <Space>
                                              <Button size="small" type="link" icon={<EditOutlined />} onClick={() => handleEditClass(selectedNode)}>编辑</Button>
                                              <Popconfirm title="确认删除该对象类型？" onConfirm={handleDeleteClass} okText="删除" cancelText="取消" getPopupContainer={modalGetContainer}>
                                                <Button size="small" type="link" danger icon={<DeleteOutlined />}>删除</Button>
                                              </Popconfirm>
                                            </Space>
                                          }
                                          style={{ marginBottom: 12 }}
                                        >
                                          <Descriptions size="small" column={1}>
                                            <Descriptions.Item label="IRI">
                                              <Tooltip title={selectedNode.iri}>
                                                <Text copyable style={{ fontSize: 12, maxWidth: 180, display: 'inline-block', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                                                  {selectedNode.iri}
                                                </Text>
                                              </Tooltip>
                                            </Descriptions.Item>
                                            <Descriptions.Item label="名称">{selectedNode.label || '-'}</Descriptions.Item>
                                            {selectedNode.parentIri && (
                                              <Descriptions.Item label="父类">
                                                <Tooltip title={selectedNode.parentIri}>
                                                  <Text style={{ fontSize: 12 }}>{selectedNode.parentIri?.split('/').pop()}</Text>
                                                </Tooltip>
                                              </Descriptions.Item>
                                            )}
                                            <Descriptions.Item label="描述">{selectedNode.description || '-'}</Descriptions.Item>
                                          </Descriptions>
                                        </Card>
                                        {/* 对象属性列表 */}
                                        {(() => {
                                          const relatedLinks = protegeProperties.filter((p: any) => {
                                            const src = p.sourceType || p.domain || '';
                                            const tgt = p.targetType || p.range || '';
                                            const nodeIri = selectedNode.iri || '';
                                            if (!nodeIri) return false;
                                            const iriMatch = (a: string, b: string) => {
                                              if (a === b) return true;
                                              const extract = (s: string) => {
                                                const cleaned = s.replace(/^<\s*|\s*>$/g, '').trim().replace(/^[^:]*:/, '');
                                                const h = cleaned.lastIndexOf('#');
                                                const sl = cleaned.lastIndexOf('/');
                                                return h >= 0 ? cleaned.substring(h + 1) : (sl >= 0 ? cleaned.substring(sl + 1) : cleaned);
                                              };
                                              const la = extract(a), lb = extract(b);
                                              return la !== '' && la === lb;
                                            };
                                            return iriMatch(src, nodeIri) || iriMatch(tgt, nodeIri);
                                          });
                                          if (relatedLinks.length === 0) return null;
                                          return (
                                            <Card
                                              size="small"
                                              title={<Space><LinkOutlined /><span>对象属性</span><Tag style={{ marginLeft: 4 }}>{relatedLinks.length}</Tag></Space>}
                                              style={{ marginBottom: 12 }}
                                            >
                                              <div style={{ maxHeight: 200, overflow: 'auto' }}>
                                                {relatedLinks.map((link: any, idx: number) => {
                                                  const srcLabel = protegeClasses.find((c: any) => (c.iri || c.id) === (link.sourceType || link.domain))?.label || link.sourceType?.split('/').pop() || link.domain?.split('/').pop() || '?';
                                                  const tgtLabel = protegeClasses.find((c: any) => (c.iri || c.id) === (link.targetType || link.range))?.label || link.targetType?.split('/').pop() || link.range?.split('/').pop() || '?';
                                                  const isOutgoing = (link.sourceType || link.domain || '') === selectedNode.iri ||
                                                    (() => { const a = (link.sourceType || link.domain || '').replace(/^<\s*|\s*>$/g, '').trim(); const b = (selectedNode.iri || '').replace(/^<\s*|\s*>$/g, '').trim(); return a && b && (a === b || a.endsWith('#' + b.split('#').pop()!) || a.endsWith('/' + b.split('/').pop()!)); })();
                                                  return (
                                                    <div key={link.id || link.iri || idx}
                                                      style={{ padding: '6px 0', borderBottom: idx < relatedLinks.length - 1 ? '1px solid #f0f0f0' : 'none' }}
                                                    >
                                                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start' }}>
                                                        <div style={{ flex: 1, minWidth: 0, cursor: 'pointer' }}
                                                          onClick={() => { setSelectedEdge(link); setSelectedNode(null); }}>
                                                          <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                                                            <Tag color={isOutgoing ? 'green' : 'orange'} style={{ fontSize: 10, lineHeight: '16px', margin: 0 }}>
                                                              {isOutgoing ? '出' : '入'}
                                                            </Tag>
                                                            <span style={{ fontSize: 13, fontWeight: 500 }}>{link.label || link.iri?.split('/').pop() || '未命名'}</span>
                                                          </div>
                                                          <div style={{ fontSize: 11, color: '#888', marginTop: 2 }}>
                                                            {isOutgoing ? `${srcLabel || '?'} → ${tgtLabel || '?'}` : `${srcLabel || '?'} → ${tgtLabel || '?'}`}
                                                          </div>
                                                        </div>
                                                        <Space size={4} style={{ flexShrink: 0, marginLeft: 8 }}>
                                                          <Button size="small" type="link" icon={<EditOutlined />}
                                                            onClick={() => {
                                                              setSelectedEdge(link);
                                                              linkForm.setFieldsValue({
                                                                iri: link.iri || '',
                                                                label: link.label || '',
                                                                sourceType: link.sourceType || link.domain || '',
                                                                targetType: link.targetType || link.range || '',
                                                                description: link.description || '',
                                                              });
                                                              setEditLinkModalVisible(true);
                                                            }} />
                                                          <Popconfirm title={`确认删除关系「${link.label || link.iri?.split('/').pop() || '未命名'}」？`}
                                                            getPopupContainer={modalGetContainer}
                                                            onConfirm={() => {
                                                              if (link.id) handleDeleteLinkById(link.id);
                                                            }} okText="删除" cancelText="取消">
                                                            <Button size="small" type="link" danger icon={<DeleteOutlined />} />
                                                          </Popconfirm>
                                                        </Space>
                                                      </div>
                                                    </div>
                                                  );
                                                })}
                                              </div>
                                            </Card>
                                          );
                                        })()}
                                        {/* 数据属性列表 */}
                                        {(() => {
                                          let dataProps: any[] = [];
                                          try {
                                            const raw = selectedNode.propertiesJson;
                                            dataProps = typeof raw === 'string' ? JSON.parse(raw) : (Array.isArray(raw) ? raw : []);
                                          } catch (e) { dataProps = []; }
                                          const propCount = dataProps.length;
                                          return (
                                            <Card
                                              size="small"
                                              title={
                                                <Space>
                                                  <span>数据属性</span>
                                                  <Tag style={{ marginLeft: 4 }}>{propCount}</Tag>
                                                </Space>
                                              }
                                              extra={
                                                <Button
                                                  size="small"
                                                  type="primary"
                                                  icon={<PlusOutlined />}
                                                  onClick={() => handleAddDataProperty(selectedNode.id)}
                                                >
                                                  添加
                                                </Button>
                                              }
                                            >
                                              {dataProps.length === 0 ? (
                                                <Empty
                                                  image={Empty.PRESENTED_IMAGE_SIMPLE}
                                                  description="暂无数据属性"
                                                  style={{ margin: '8px 0' }}
                                                >
                                                  <Button
                                                    size="small"
                                                    type="primary"
                                                    icon={<PlusOutlined />}
                                                    onClick={() => handleAddDataProperty(selectedNode.id)}
                                                  >
                                                    添加数据属性
                                                  </Button>
                                                </Empty>
                                              ) : (
                                                <div style={{ maxHeight: 360, overflow: 'auto' }}>
                                                  {dataProps.map((prop: any, idx: number) => (
                                                    <div
                                                      key={prop.iri || idx}
                                                      style={{
                                                        padding: '8px 0',
                                                        borderBottom: idx < dataProps.length - 1 ? '1px solid #f0f0f0' : 'none',
                                                      }}
                                                    >
                                                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start' }}>
                                                        <div style={{ flex: 1, minWidth: 0 }}>
                                                          <div style={{ fontWeight: 500, fontSize: 13, marginBottom: 2 }}>
                                                            {prop.label || prop.iri?.split('/').pop() || prop.iri?.split('#').pop() || '未命名'}
                                                          </div>
                                                          <div style={{ fontSize: 11, color: '#888', lineHeight: 1.6 }}>
                                                            <Tooltip title={prop.iri}>
                                                              <Text
                                                                copyable
                                                                style={{ fontSize: 11, maxWidth: 160, display: 'inline-block', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', verticalAlign: 'middle' }}
                                                              >
                                                                {prop.iri || '-'}
                                                              </Text>
                                                            </Tooltip>
                                                            {prop.range && (
                                                              <Tag color="blue" style={{ marginLeft: 6, fontSize: 10 }}>
                                                                {prop.range.replace('xsd:', '')}
                                                              </Tag>
                                                            )}
                                                          </div>
                                                          {prop.description && (
                                                            <div style={{ fontSize: 11, color: '#999', marginTop: 2 }}>
                                                              {prop.description}
                                                            </div>
                                                          )}
                                                        </div>
                                                        <Space size={4} style={{ flexShrink: 0, marginLeft: 8 }}>
                                                          <Button
                                                            size="small"
                                                            type="link"
                                                            icon={<EditOutlined />}
                                                            onClick={() => handleEditDataProperty(prop, selectedNode.id)}
                                                          />
                                                          <Popconfirm
                                                            title={`确认删除数据属性「${prop.label || prop.iri?.split('/').pop() || '未命名'}」？`}
                                                            getPopupContainer={modalGetContainer}
                                                            onConfirm={() => handleDeleteDataProperty(prop, selectedNode.id)}
                                                            okText="删除"
                                                            cancelText="取消"
                                                          >
                                                            <Button size="small" type="link" danger icon={<DeleteOutlined />} />
                                                          </Popconfirm>
                                                        </Space>
                                                      </div>
                                                    </div>
                                                  ))}
                                                </div>
                                              )}
                                            </Card>
                                          );
                                        })()}
                                      </>}
                                      {selectedEdge && (
                                        <Card
                                          size="small"
                                          title={
                                            <Space>
                                              <LinkOutlined />
                                              <span>{selectedEdge.label || '未命名关系'}</span>
                                              <span style={{ fontSize: 12, color: '#888' }}>对象属性</span>
                                            </Space>
                                          }
                                          extra={
                                            <Space>
                                              <Button size="small" type="link" icon={<EditOutlined />} onClick={() => handleEditLink()}>编辑</Button>
                                              <Popconfirm title="确认删除该关系？" onConfirm={handleDeleteLink} okText="删除" cancelText="取消" getPopupContainer={modalGetContainer}>
                                                <Button size="small" type="link" danger icon={<DeleteOutlined />}>删除</Button>
                                              </Popconfirm>
                                            </Space>
                                          }
                                          style={{ marginBottom: 12 }}
                                        >
                                          <Descriptions size="small" column={1}>
                                            <Descriptions.Item label="IRI">
                                              <Tooltip title={selectedEdge.iri}>
                                                <Text copyable style={{ fontSize: 12, maxWidth: 180, display: 'inline-block', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                                                  {selectedEdge.iri}
                                                </Text>
                                              </Tooltip>
                                            </Descriptions.Item>
                                            <Descriptions.Item label="名称">{selectedEdge.label || '-'}</Descriptions.Item>
                                            <Descriptions.Item label="定义域">{selectedEdge.sourceType || '-'}</Descriptions.Item>
                                            <Descriptions.Item label="值域">{selectedEdge.targetType || '-'}</Descriptions.Item>
                                            <Descriptions.Item label="描述">{selectedEdge.description || '-'}</Descriptions.Item>
                                          </Descriptions>
                                        </Card>
                                      )}
                                    </Col>
                                  )}
                                </Row>
                                </div>
                              </Spin>
                            </div>
                          ),
                        },
                      ]}
                    />
                  </div>
                ),
              }
            ]}
          />
        )}
      </Modal>

      {/* 重命名 Modal */}
      <Modal
        open={renameVisible}
        title="重命名版本"
        getContainer={modalGetContainer}
        onCancel={() => setRenameVisible(false)}
        onOk={handleSaveRename}
        confirmLoading={renameSaving}
        destroyOnClose
      >
        <Space direction="vertical" style={{ width: '100%' }} size={12}>
          <div>
            <Text strong style={{ fontSize: 13 }}>本体模型名称</Text>
            <Input
              style={{ marginTop: 4 }}
              placeholder="本体模型名称（相同名称的版本归为一组）"
              value={renameName}
              onChange={e => setRenameName(e.target.value)}
              maxLength={100}
            />
          </div>
          <div>
            <Text strong style={{ fontSize: 13 }}>版本号名称</Text>
            <Input
              style={{ marginTop: 4 }}
              placeholder="版本号名称"
              value={renameVersionName}
              onChange={e => setRenameVersionName(e.target.value)}
              maxLength={50}
            />
          </div>
        </Space>
      </Modal>

      {/* TTL 查看 Modal */}
      <Modal
        open={ttlVisible}
        title="TTL 内容"
        width="80%"
        onCancel={() => { setTtlVisible(false); setTtlContent(''); }}
        footer={[
          <Button key="close" onClick={() => { setTtlVisible(false); setTtlContent(''); }}>关闭</Button>,
          <Button key="copy" icon={<CopyOutlined />} onClick={() => { copyToClipboard(ttlContent); message.success('已复制'); }}>复制</Button>,
        ]}
      >
        {ttlLoading ? <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div> : (
          <pre style={{
            background: '#1e1e1e', color: '#d4d4d4', padding: 16, borderRadius: 8,
            fontSize: 12, lineHeight: 1.6, maxHeight: '60vh', overflow: 'auto',
            fontFamily: 'Consolas, Monaco, "Courier New", monospace',
          }}>
            {ttlContent}
          </pre>
        )}
      </Modal>

      {/* TTL 在线编辑 Modal */}
      <Modal
        open={editTtlVisible}
        title={
          <Space>
            <EditOutlined />
            <span>在线编辑 TTL 文件</span>
          </Space>
        }
        width="80%"
        maskClosable={false}
        onCancel={() => { if (!editTtlSaving) { setEditTtlVisible(false); setEditTtlContent(''); setIncrEditTarget(null); setListCompareEditTarget(null); } }}
        footer={[
          <Button key="cancel" onClick={() => { setEditTtlVisible(false); setEditTtlContent(''); setIncrEditTarget(null); setListCompareEditTarget(null); }} disabled={editTtlSaving}>取消</Button>,
          <Button key="save" type="primary" icon={<SaveOutlined />} loading={editTtlSaving} onClick={handleSaveEditTtl}>
            保存
          </Button>,
        ]}
      >
        {editTtlLoading ? <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div> : (
          <Input.TextArea
            value={editTtlContent}
            onChange={e => setEditTtlContent(e.target.value)}
            style={{
              fontFamily: 'Consolas, Monaco, "Courier New", monospace',
              fontSize: 13,
              lineHeight: 1.6,
            }}
            autoSize={{ minRows: 20, maxRows: 35 }}
            placeholder="TTL 文件内容"
          />
        )}
      </Modal>

      {/* 提取模型查看 Modal */}
      <Modal
        open={extractModelVisible}
        title={
          <Space>
            <BlockOutlined />
            <span>提取模型</span>
            {extractModelName && <Tag color="blue">{extractModelName}</Tag>}
          </Space>
        }
        width="80%"
        onCancel={() => { setExtractModelVisible(false); }}
        footer={[
          <Button key="close" onClick={() => { setExtractModelVisible(false); }}>关闭</Button>,
        ]}
      >
        {extractModelLoading ? (
          <div style={{ textAlign: 'center', padding: 60 }}><Spin size="large" tip="加载模型数据..."><div style={{ padding: 20 }}>加载模型数据...</div></Spin></div>
        ) : (
          <Tabs
            defaultActiveKey="classes"
            items={[
              {
                key: 'classes',
                label: <span>类 ({extractModelClasses.length})</span>,
                children: extractModelClasses.length === 0 ? (
                  <Empty description="暂无类定义" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                ) : (
                  <Table
                    dataSource={extractModelClasses}
                    rowKey={(r: any) => r.id || r.iri}
                    size="small"
                    pagination={{ defaultPageSize: 20, size: 'small' }}
                    columns={[
                      { title: 'IRI', dataIndex: 'iri', key: 'iri', ellipsis: true, width: 200 },
                      { title: '标签', dataIndex: 'label', key: 'label', width: 120 },
                      { title: '父类', dataIndex: 'parentIri', key: 'parentIri', ellipsis: true, width: 200, render: (v: string) => v || '-' },
                      { title: '描述', dataIndex: 'description', key: 'description', ellipsis: true, render: (v: string) => v || '-' },
                    ]}
                  />
                ),
              },
              {
                key: 'objProps',
                label: <span>对象属性 ({extractModelObjProps.length})</span>,
                children: extractModelObjProps.length === 0 ? (
                  <Empty description="暂无对象属性" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                ) : (
                  <Table
                    dataSource={extractModelObjProps}
                    rowKey={(r: any) => r.id || r.iri}
                    size="small"
                    pagination={{ defaultPageSize: 20, size: 'small' }}
                    columns={[
                      { title: 'IRI', dataIndex: 'iri', key: 'iri', ellipsis: true, width: 200 },
                      { title: '标签', dataIndex: 'label', key: 'label', width: 120 },
                      { title: 'Domain', dataIndex: 'sourceType', key: 'sourceType', ellipsis: true, width: 180, render: (v: string) => v || '-' },
                      { title: 'Range', dataIndex: 'targetType', key: 'targetType', ellipsis: true, width: 180, render: (v: string) => v || '-' },
                      { title: '描述', dataIndex: 'description', key: 'description', ellipsis: true, render: (v: string) => v || '-' },
                    ]}
                  />
                ),
              },
              {
                key: 'dataProps',
                label: <span>数据属性 ({extractModelDataProps.length})</span>,
                children: extractModelDataProps.length === 0 ? (
                  <Empty description="暂无数据属性" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                ) : (
                  <Table
                    dataSource={extractModelDataProps}
                    rowKey={(r: any) => r.id || r.iri}
                    size="small"
                    pagination={{ defaultPageSize: 20, size: 'small' }}
                    columns={[
                      { title: 'IRI', dataIndex: 'iri', key: 'iri', ellipsis: true, width: 200 },
                      { title: '标签', dataIndex: 'label', key: 'label', width: 120 },
                      { title: 'Domain', dataIndex: 'sourceType', key: 'sourceType', ellipsis: true, width: 180, render: (v: string) => v || '-' },
                      { title: 'Range', dataIndex: 'targetType', key: 'targetType', ellipsis: true, width: 180, render: (v: string) => v || '-' },
                      { title: '描述', dataIndex: 'description', key: 'description', ellipsis: true, render: (v: string) => v || '-' },
                    ]}
                  />
                ),
              },
              {
                key: 'rules',
                label: <span>规则 ({extractModelRules.length})</span>,
                children: extractModelRules.length === 0 ? (
                  <Empty description="暂无业务规则" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                ) : (
                  <Table
                    dataSource={extractModelRules}
                    rowKey={(r: any) => r.id}
                    size="small"
                    pagination={{ defaultPageSize: 20, size: 'small' }}
                    columns={[
                      { title: '名称', dataIndex: 'name', key: 'name', width: 140 },
                      { title: '描述', dataIndex: 'description', key: 'description', width: 160, ellipsis: true, render: (v: string) => v || '-' },
                      { title: '类型', dataIndex: 'type', key: 'type', width: 80, render: (v: string) => <Tag>{v}</Tag> },
                      { title: '条件', dataIndex: 'conditionJson', key: 'conditionJson', ellipsis: true, width: 200, render: (v: string) => v || '-' },
                      { title: '动作', dataIndex: 'actionJson', key: 'actionJson', ellipsis: true, width: 200, render: (v: string) => v || '-' },
                      { title: 'SWRL', dataIndex: 'swrlRule', key: 'swrlRule', ellipsis: true, width: 300, render: (v: string) => v ? <code style={{ fontSize: 11 }}>{v}</code> : '-' },
                    ]}
                  />
                ),
              },
              {
                key: 'individuals',
                label: <span>个体 ({extractModelIndividuals.length})</span>,
                children: extractModelIndividuals.length === 0 ? (
                  <Empty description="暂无个体实例" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                ) : (
                  <Table
                    dataSource={extractModelIndividuals}
                    rowKey={(r: any) => r.iri}
                    size="small"
                    pagination={{ defaultPageSize: 20, size: 'small' }}
                    columns={[
                      { title: 'IRI', dataIndex: 'iri', key: 'iri', ellipsis: true, width: 180 },
                      { title: '标签', dataIndex: 'label', key: 'label', width: 120 },
                      { title: '所属类', dataIndex: 'classIri', key: 'classIri', ellipsis: true, width: 180, render: (v: string) => v || '-' },
                      { title: '属性值', dataIndex: 'dataPropertyValues', key: 'dataPropertyValues', width: 300, render: (vals: any[]) => {
                        if (!vals || vals.length === 0) return '-';
                        return (
                          <Space size={2} wrap>
                            {vals.map((dp: any, i: number) => (
                              <Tag key={i} style={{ fontSize: 11 }}>{dp.property}={dp.value}</Tag>
                            ))}
                          </Space>
                        );
                      }},
                    ]}
                  />
                ),
              },
            ]}
          />
        )}
      </Modal>

      {/* 编辑对象类型 Modal */}
      <Modal
        getContainer={modalGetContainer}
        open={editClassModalVisible}
        title="编辑对象类型"
        onCancel={() => setEditClassModalVisible(false)}
        onOk={handleSaveEditClass}
        confirmLoading={editClassSaving}
        destroyOnClose
      >
        <Form form={form} layout="vertical">
          <Form.Item name="iri" label="IRI" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="http://example.org/ontology#ClassName" />
          </Form.Item>
          <Form.Item name="label" label="名称（标签）" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="类名称" />
          </Form.Item>
          <Form.Item name="parentIri" label="父类 IRI">
            <Select
              allowClear
              placeholder="选择父类（留空表示顶级类）"
              options={protegeClasses
                .filter((c: any) => c.iri !== selectedNode?.iri && c.id !== selectedNode?.id)
                .map((c: any) => ({ label: c.label || c.iri?.split('/').pop(), value: c.iri || c.id }))
              }
            />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={3} placeholder="类的描述信息" />
          </Form.Item>
        </Form>
      </Modal>

      {/* 添加对象类型 Modal */}
      <Modal
        getContainer={modalGetContainer}
        open={addClassModalVisible}
        title="添加对象类型"
        onCancel={() => setAddClassModalVisible(false)}
        onOk={handleSaveAddClass}
        confirmLoading={editClassSaving}
        destroyOnClose
      >
        <Form form={form} layout="vertical">
          <Form.Item name="iri" label="IRI" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="http://example.org/ontology#NewClass" />
          </Form.Item>
          <Form.Item name="label" label="名称（标签）" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="类名称" />
          </Form.Item>
          <Form.Item name="parentIri" label="父类 IRI">
            <Select
              allowClear
              placeholder="选择父类（留空表示顶级类）"
              options={protegeClasses.map((c: any) => ({
                label: c.label || c.iri?.split('/').pop(),
                value: c.iri || c.id,
              }))}
            />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={3} placeholder="类的描述信息" />
          </Form.Item>
        </Form>
      </Modal>

      {/* 编辑关系 Modal */}
      <Modal
        getContainer={modalGetContainer}
        open={editLinkModalVisible}
        title="编辑对象属性（关系）"
        onCancel={() => setEditLinkModalVisible(false)}
        onOk={handleSaveEditLink}
        confirmLoading={editLinkSaving}
        destroyOnClose
      >
        <Form form={linkForm} layout="vertical">
          <Form.Item name="iri" label="IRI" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="http://example.org/ontology#hasRelation" />
          </Form.Item>
          <Form.Item name="label" label="名称（标签）" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="关系名称" />
          </Form.Item>
          <Form.Item name="sourceType" label="定义域（Domain）" rules={[{ required: true, message: '请选择定义域' }]}>
            <Select
              placeholder="选择起始类"
              options={protegeClasses.map((c: any) => ({
                label: c.label || c.iri?.split('/').pop(),
                value: c.iri || c.id,
              }))}
            />
          </Form.Item>
          <Form.Item name="targetType" label="值域（Range）" rules={[{ required: true, message: '请选择值域' }]}>
            <Select
              placeholder="选择目标类"
              options={protegeClasses.map((c: any) => ({
                label: c.label || c.iri?.split('/').pop(),
                value: c.iri || c.id,
              }))}
            />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={3} placeholder="关系的描述信息" />
          </Form.Item>
        </Form>
      </Modal>

      {/* 添加关系 Modal */}
      <Modal
        getContainer={modalGetContainer}
        open={addLinkModalVisible}
        title="添加对象属性（关系）"
        onCancel={() => setAddLinkModalVisible(false)}
        onOk={handleSaveAddLink}
        confirmLoading={editLinkSaving}
        destroyOnClose
      >
        <Form form={linkForm} layout="vertical">
          <Form.Item name="iri" label="IRI" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="http://example.org/ontology#newRelation" />
          </Form.Item>
          <Form.Item name="label" label="名称（标签）" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="关系名称" />
          </Form.Item>
          <Form.Item name="sourceType" label="定义域（Domain）" rules={[{ required: true, message: '请选择定义域' }]}>
            <Select
              placeholder="选择起始类"
              options={protegeClasses.map((c: any) => ({
                label: c.label || c.iri?.split('/').pop(),
                value: c.iri || c.id,
              }))}
            />
          </Form.Item>
          <Form.Item name="targetType" label="值域（Range）" rules={[{ required: true, message: '请选择值域' }]}>
            <Select
              placeholder="选择目标类"
              options={protegeClasses.map((c: any) => ({
                label: c.label || c.iri?.split('/').pop(),
                value: c.iri || c.id,
              }))}
            />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={3} placeholder="关系的描述信息" />
          </Form.Item>
        </Form>
      </Modal>

      {/* 添加数据属性 Modal */}
      <Modal
        getContainer={modalGetContainer}
        open={addDataPropModalVisible}
        title="添加数据属性（DatatypeProperty）"
        onCancel={() => { setAddDataPropModalVisible(false); dataPropForm.resetFields(); }}
        onOk={handleSaveAddDataProperty}
        confirmLoading={dataPropSaving}
      >
        <Form form={dataPropForm} layout="vertical">
          <Form.Item name="domainClassId" label="定义域（Domain）— 所属类" rules={[{ required: true, message: '请选择所属类' }]}>
            <Select
              placeholder="选择该数据属性所属的类"
              showSearch
              optionFilterProp="label"
              options={protegeClasses.map((c: any) => ({
                label: c.label || c.iri?.split('/').pop(),
                value: c.id,
              }))}
            />
          </Form.Item>
          <Form.Item name="iri" label="IRI" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="http://example.org/ontology#hasName" />
          </Form.Item>
          <Form.Item name="label" label="属性名称" rules={[{ required: true, message: '请输入属性名称' }]}>
            <Input placeholder="如：名称、年龄、编号" />
          </Form.Item>
          <Form.Item name="range" label="值域（Range）— 数据类型" rules={[{ required: true, message: '请选择数据类型' }]}>
            <Select
              placeholder="选择 XML Schema 数据类型"
              options={DATA_TYPE_OPTIONS}
            />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={3} placeholder="属性的描述信息" />
          </Form.Item>
        </Form>
      </Modal>

      {/* 编辑数据属性 Modal */}
      <Modal
        getContainer={modalGetContainer}
        open={editDataPropModalVisible}
        title="编辑数据属性（DatatypeProperty）"
        onCancel={() => { setEditDataPropModalVisible(false); setEditingDataProp(null); setEditingDataPropClassId(''); dataPropForm.resetFields(); }}
        onOk={handleSaveEditDataProperty}
        confirmLoading={dataPropSaving}
      >
        <Form form={dataPropForm} layout="vertical">
          <Form.Item name="domainClassId" label="定义域（Domain）— 所属类">
            <Select
              disabled
              placeholder="选择该数据属性所属的类"
              options={protegeClasses.map((c: any) => ({
                label: c.label || c.iri?.split('/').pop(),
                value: c.id,
              }))}
            />
          </Form.Item>
          <Form.Item name="iri" label="IRI" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="http://example.org/ontology#hasName" />
          </Form.Item>
          <Form.Item name="label" label="属性名称" rules={[{ required: true, message: '请输入属性名称' }]}>
            <Input placeholder="如：名称、年龄、编号" />
          </Form.Item>
          <Form.Item name="range" label="值域（Range）— 数据类型" rules={[{ required: true, message: '请选择数据类型' }]}>
            <Select
              placeholder="选择 XML Schema 数据类型"
              options={DATA_TYPE_OPTIONS}
            />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={3} placeholder="属性的描述信息" />
          </Form.Item>
        </Form>
      </Modal>

      {/* 添加/编辑继承关系(subClassOf) Modal */}
      <Modal
        open={addSubClassModalVisible}
        title={editingSubClassRecord ? '编辑继承关系（rdfs:subClassOf）' : '添加继承关系（rdfs:subClassOf）'}
        onCancel={() => { setAddSubClassModalVisible(false); setEditingSubClassRecord(null); }}
        onOk={handleSaveAddSubClassOf}
        confirmLoading={subClassSaving}
        destroyOnClose
      >
        <Form form={subClassForm} layout="vertical">
          <Form.Item name="childIri" label="子类（SubClass）" rules={[{ required: true, message: '请选择子类' }]}>
            <Select
              disabled={!!editingSubClassRecord}
              placeholder="选择需要添加继承关系的子类"
              showSearch
              optionFilterProp="label"
              options={protegeClasses.map((c: any) => ({
                label: c.label || c.iri?.split('/').pop(),
                value: c.iri || c.id,
              }))}
            />
          </Form.Item>
          <Form.Item name="parentIri" label="父类（SuperClass）" rules={[{ required: true, message: '请选择父类' }]}>
            <Select
              placeholder="选择要继承的父类"
              showSearch
              optionFilterProp="label"
              options={protegeClasses.map((c: any) => ({
                label: c.label || c.iri?.split('/').pop(),
                value: c.iri || c.id,
              }))}
            />
          </Form.Item>
        </Form>
        <div style={{ background: '#f6f6f6', borderRadius: 6, padding: '8px 12px', marginTop: 8 }}>
          <Text type="secondary" style={{ fontSize: 12 }}>
            <strong>OWL 2 说明：</strong>在 OWL 2 中，rdfs:subClassOf 声明子类与父类之间的继承关系。
            子类自动继承父类的所有属性和约束。继承关系必须是严格的层次结构（无循环继承）。
          </Text>
        </div>
      </Modal>

      {/* 添加业务规则 Modal */}
      <Modal
        open={addRuleModalVisible}
        title="添加业务规则"
        onCancel={() => setAddRuleModalVisible(false)}
        onOk={handleSaveAddRule}
        confirmLoading={ruleSaving}
        width={680}
        destroyOnClose
      >
        <Form form={ruleForm} layout="vertical">
          <Form.Item name="name" label="规则名称" rules={[{ required: true, message: '请输入规则名称' }]}>
            <Input placeholder="例：高价值客户识别规则" />
          </Form.Item>
          <Form.Item name="description" label="规则描述">
            <Input.TextArea rows={2} placeholder="简要描述该规则的业务含义..." style={{ fontSize: 12 }} />
          </Form.Item>
          <Row gutter={12}>
            <Col span={12}>
              <Form.Item name="type" label="规则类型" rules={[{ required: true }]}>
                <Select
                  options={[
                    { label: '条件规则', value: 'CONDITION' },
                    { label: '事件规则', value: 'EVENT' },
                    { label: '时序规则', value: 'TEMPORAL' },
                    { label: '组合规则', value: 'COMPOSITE' },
                    { label: 'SWRL 语义规则', value: 'SWRL' },
                  ]}
                />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="priority" label="优先级">
                <Select
                  options={[
                    { label: '严重', value: 'CRITICAL' },
                    { label: '高', value: 'HIGH' },
                    { label: '中', value: 'MEDIUM' },
                    { label: '低', value: 'LOW' },
                  ]}
                />
              </Form.Item>
            </Col>
          </Row>
          <Form.Item name="swrlRule" label="SWRL 规则表达式">
            <Input.TextArea
              rows={5}
              placeholder={'例：Person(?x) ^ hasAge(?x, ?age) ^ swrlb:greaterThan(?age, 18) -> Adult(?x)\n\n' +
                '语法：Body(?var1) ^ Body(?var2) ... -> Head(?var1)'}
              style={{ fontFamily: 'Consolas, Monaco, "Courier New", monospace', fontSize: 12 }}
            />
          </Form.Item>
          <Form.Item name="conditionJson" label="条件 (JSON)">
            <Input.TextArea rows={3} placeholder='例：{"field": "客户等级", "operator": "==", "value": "VIP"}' style={{ fontFamily: 'monospace', fontSize: 12 }} />
          </Form.Item>
          <Form.Item name="actionJson" label="动作 (JSON)">
            <Input.TextArea rows={3} placeholder='例：{"action": "推荐产品", "params": {"category": "高端理财"}}' style={{ fontFamily: 'monospace', fontSize: 12 }} />
          </Form.Item>
          <Row gutter={12}>
            <Col span={12}>
              <Form.Item name="confidence" label="置信度">
                <Input type="number" step="0.1" min="0" max="1" placeholder="0.0 ~ 1.0" />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="source" label="来源">
                <Select
                  options={[
                    { label: '人工', value: '人工' },
                    { label: '自动提取', value: '自动提取' },
                  ]}
                />
              </Form.Item>
            </Col>
          </Row>
        </Form>
      </Modal>

      {/* 编辑业务规则 Modal */}
      <Modal
        open={editRuleModalVisible}
        title="编辑业务规则"
        onCancel={() => { setEditRuleModalVisible(false); setSelectedRule(null); }}
        onOk={handleSaveEditRule}
        confirmLoading={ruleSaving}
        width={680}
        destroyOnClose
      >
        <Form form={ruleForm} layout="vertical">
          <Form.Item name="name" label="规则名称" rules={[{ required: true, message: '请输入规则名称' }]}>
            <Input placeholder="例：高价值客户识别规则" />
          </Form.Item>
          <Form.Item name="description" label="规则描述">
            <Input.TextArea rows={2} placeholder="简要描述该规则的业务含义..." style={{ fontSize: 12 }} />
          </Form.Item>
          <Row gutter={12}>
            <Col span={12}>
              <Form.Item name="type" label="规则类型" rules={[{ required: true }]}>
                <Select
                  options={[
                    { label: '条件规则', value: 'CONDITION' },
                    { label: '事件规则', value: 'EVENT' },
                    { label: '时序规则', value: 'TEMPORAL' },
                    { label: '组合规则', value: 'COMPOSITE' },
                    { label: 'SWRL 语义规则', value: 'SWRL' },
                  ]}
                />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="priority" label="优先级">
                <Select
                  options={[
                    { label: '严重', value: 'CRITICAL' },
                    { label: '高', value: 'HIGH' },
                    { label: '中', value: 'MEDIUM' },
                    { label: '低', value: 'LOW' },
                  ]}
                />
              </Form.Item>
            </Col>
          </Row>
          <Form.Item name="swrlRule" label="SWRL 规则表达式">
            <Input.TextArea
              rows={5}
              placeholder={'例：Person(?x) ^ hasAge(?x, ?age) ^ swrlb:greaterThan(?age, 18) -> Adult(?x)\n\n' +
                '语法：Body(?var1) ^ Body(?var2) ... -> Head(?var1)'}
              style={{ fontFamily: 'Consolas, Monaco, "Courier New", monospace', fontSize: 12 }}
            />
          </Form.Item>
          <Form.Item name="conditionJson" label="条件 (JSON)">
            <Input.TextArea rows={3} placeholder='例：{"field": "客户等级", "operator": "==", "value": "VIP"}' style={{ fontFamily: 'monospace', fontSize: 12 }} />
          </Form.Item>
          <Form.Item name="actionJson" label="动作 (JSON)">
            <Input.TextArea rows={3} placeholder='例：{"action": "推荐产品", "params": {"category": "高端理财"}}' style={{ fontFamily: 'monospace', fontSize: 12 }} />
          </Form.Item>
          <Row gutter={12}>
            <Col span={12}>
              <Form.Item name="confidence" label="置信度">
                <Input type="number" step="0.1" min="0" max="1" placeholder="0.0 ~ 1.0" />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="source" label="来源">
                <Select
                  options={[
                    { label: '人工', value: '人工' },
                    { label: '自动提取', value: '自动提取' },
                  ]}
                />
              </Form.Item>
            </Col>
          </Row>
        </Form>
      </Modal>

      {/* 拖拽创建关系 Modal */}
      <Modal
        getContainer={modalGetContainer}
        title="创建关系"
        open={createEdgeModalVisible}
        onOk={handleCreateEdge}
        onCancel={() => {
          setCreateEdgeModalVisible(false);
          createEdgeForm.resetFields();
          setEdgeDraft(null);
        }}
        confirmLoading={createEdgeSubmitting}
        okText="创建"
        cancelText="取消"
      >
        <Form form={createEdgeForm} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item label="关系名称" name="label" rules={[{ required: true, message: '请输入关系名称' }]}>
            <Input placeholder="如：hasAccount" />
          </Form.Item>
          <Form.Item label="IRI" name="iri" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="自动生成，可修改" />
          </Form.Item>
          <Form.Item label="描述" name="description">
            <Input.TextArea placeholder="关系描述（可选）" rows={2} />
          </Form.Item>
          {edgeDraft && (
            <Alert
              type="info"
              message={`从 ${protegeClasses.find((c: any) => c.iri === edgeDraft.sourceId)?.label || edgeDraft.sourceId} 到 ${protegeClasses.find((c: any) => c.iri === edgeDraft.targetId)?.label || edgeDraft.targetId}`}
              style={{ marginBottom: 16 }}
            />
          )}
        </Form>
      </Modal>

      {/* 双击编辑关系 Modal */}
      <Modal
        getContainer={modalGetContainer}
        title="编辑关系"
        open={dblclickEditEdgeModalVisible}
        onOk={handleDblclickEditEdge}
        onCancel={() => setDblclickEditEdgeModalVisible(false)}
        confirmLoading={dblclickEditEdgeSubmitting}
        okText="保存"
        cancelText="取消"
      >
        <Form form={dblclickEditEdgeForm} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item label="关系名称" name="label" rules={[{ required: true, message: '请输入关系名称' }]}>
            <Input />
          </Form.Item>
          <Form.Item label="IRI" name="iri" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input />
          </Form.Item>
          <Form.Item label="描述" name="description">
            <Input.TextArea rows={2} />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default OntologyPage;
