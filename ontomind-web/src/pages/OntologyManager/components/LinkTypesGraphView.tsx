/**
 * LinkTypesGraphView — 本体视图
 *
 * 使用 @antv/g6 渲染本体类（节点）和对象属性关系（边）的交互式图谱。
 * 参考 Ontology/index.tsx Protégé 精修 → 本体可视化 → 本体视图展示。
 * 支持：添加类、添加关系、右键新建关系、拖拽节点、缩放、导出。
 */
import React, { useState, useEffect, useCallback, useMemo, useRef } from 'react';
import {
  Typography, Button, Space, Modal, Form, Input, message, notification, Tag, Empty, Spin,
  Tooltip, Popconfirm, Card, Descriptions, Select, AutoComplete, Switch,
} from 'antd';
import {
  PlusOutlined, MinusOutlined, EditOutlined, DeleteOutlined,
  LinkOutlined, DownloadOutlined, RedoOutlined, ApartmentOutlined,
  FullscreenOutlined, FullscreenExitOutlined, SearchOutlined,
} from '@ant-design/icons';
import { ellipseMultiRingOffsets, type EllipseRingOffset } from '@/utils/ellipseRing';
import { cropCanvasToAspect } from '@/utils/cropCanvasToAspect';
import { prepareGraphHighResExport } from '@/utils/prepareGraphHighResExport';
import {
  getObjectTypes, getLinkTypes,
  createObjectType, updateObjectType, deleteObjectType,
  createLinkType, updateLinkType, deleteLinkType,
  updateObjectPosition, regenerateTtl,
} from '@/api/ontology';
import { syncRulesToTtl } from '@/api/rule';
import { DATA_TYPE_OPTIONS, type BusinessRule } from '@/types';

const { Title, Text } = Typography;

const NODE_COLORS = [
  '#1677ff', '#722ed1', '#13c2c2', '#eb2f96', '#fa8c16',
  '#52c41a', '#2f54eb', '#faad14', '#f5222d', '#1d39c4',
  '#9254de', '#36cfc9', '#ff85c0', '#ffc53d', '#73d13d',
];

/** 解析规则的 involvedClasses（JSON 数组字符串，元素为完整 IRI 或 :Name）为短名集合 */
function parseInvolvedShortNames(value?: string): string[] {
  if (!value) return [];
  try {
    const arr = JSON.parse(value);
    if (!Array.isArray(arr)) return [];
    return arr
      .map((iri: unknown) => {
        const s = String(iri ?? '').trim();
        if (!s) return '';
        const noColon = s.replace(/^:/, '');
        const idx = Math.max(noColon.lastIndexOf('#'), noColon.lastIndexOf('/'), noColon.lastIndexOf(':'));
        return idx >= 0 ? noColon.slice(idx + 1) : noColon;
      })
      .filter(Boolean);
  } catch {
    return [];
  }
}

/** XSD 数据类型 IRI 的短名：http://www.w3.org/2001/XMLSchema#integer → integer */
const shortDataType = (dt?: string | null): string => {
  if (!dt) return 'string';
  const value = String(dt).trim();
  if (!value) return 'string';
  if (value.startsWith('xsd:')) return value.slice(4);
  const hash = value.lastIndexOf('#');
  if (hash >= 0) return value.slice(hash + 1);
  const slash = value.lastIndexOf('/');
  return slash >= 0 ? value.slice(slash + 1) : value;
};

/** 从完整 IRI 提取本地名（供搜索结果显示） */
const shortIri = (iri: string | undefined | null): string => {
  if (!iri) return '';
  const cleaned = iri.replace(/^<\s*|\s*>$/g, '').trim();
  const idx = Math.max(cleaned.lastIndexOf('#'), cleaned.lastIndexOf('/'));
  return idx >= 0 ? cleaned.slice(idx + 1) : cleaned;
};

/** 销毁 G6 图谱实例并清理其全局副作用（document 监听 / ResizeObserver） */
const disposeGraph = (graph: any) => {
  if (!graph) return;
  if (graph.__contextMenuClickHandler) {
    document.removeEventListener('click', graph.__contextMenuClickHandler, true);
  }
  if (graph.__resizeObserver) {
    graph.__resizeObserver.disconnect();
  }
  try { graph.destroy(); } catch { /* ignore */ }
};

interface LinkTypesGraphViewProps {
  ontologyId: string;
  /** 本体模型名称（导出文件名用） */
  ontologyName?: string;
  /** 本体版本号（导出文件名用） */
  ontologyVersion?: string;
  /** 已有的词汇表数据用于初始展示，避免首屏空白等待 */
  classes?: any[];
  objectProperties?: any[];
  /** 逻辑规则（用于本体视图全局搜索） */
  rules?: BusinessRule[];
}

const LinkTypesGraphView: React.FC<LinkTypesGraphViewProps> = ({
  ontologyId,
  ontologyName,
  ontologyVersion,
  classes: initialClasses,
  objectProperties: initialProperties,
  rules,
}) => {
  // ---- 数据状态 ----
  const [graphClasses, setGraphClasses] = useState<any[]>(initialClasses || []);
  const [graphProperties, setGraphProperties] = useState<any[]>(initialProperties || []);
  const [loading, setLoading] = useState(false);

  // ---- 图谱状态 ----
  const graphRef = useRef<HTMLDivElement>(null);
  const graphFullscreenWrapRef = useRef<HTMLDivElement>(null);
  const graphInstRef = useRef<any>(null);
  // 渲染代际令牌：异步 renderGraph 期间若组件卸载或再次渲染，旧代际据此放弃并清理，避免泄漏
  const renderGenRef = useRef(0);
  const [selectedNode, setSelectedNode] = useState<any>(null);
  const [selectedEdge, setSelectedEdge] = useState<any>(null);
  // 点击数据属性圆圈节点时记录该属性（右侧展示属性详情，selectedNode 同步设为所属类以便复用 CRUD）
  const [selectedDataProp, setSelectedDataProp] = useState<any>(null);
  // 是否在类节点周围展示数据属性圆圈（射线连接）
  const [showDataProps, setShowDataProps] = useState(false);
  const [graphZoom, setGraphZoom] = useState(1);
  const [edgeCreating, setEdgeCreating] = useState(false);
  const [contextMenuNode, setContextMenuNode] = useState<any>(null);
  const [isFullscreen, setIsFullscreen] = useState(false);

  // ref 版本避免闭包问题
  const edgeCreatingRef = useRef(false);
  const contextMenuNodeRef = useRef<any>(null);
  const selectedNodeRef = useRef<any>(null);
  const selectedEdgeRef = useRef<any>(null);
  useEffect(() => { edgeCreatingRef.current = edgeCreating; }, [edgeCreating]);
  useEffect(() => { contextMenuNodeRef.current = contextMenuNode; }, [contextMenuNode]);
  useEffect(() => { selectedNodeRef.current = selectedNode; }, [selectedNode]);
  useEffect(() => { selectedEdgeRef.current = selectedEdge; }, [selectedEdge]);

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

  // ---- 全局搜索（对象类 / 对象关系 / 数据属性 / 规则） ----
  const [searchText, setSearchText] = useState('');
  const [ruleDetail, setRuleDetail] = useState<BusinessRule | null>(null);

  const searchResults = useMemo(() => {
    const s = searchText.trim().toLowerCase();
    if (!s) {
      return {
        classes: [] as any[],
        properties: [] as any[],
        dataProps: [] as Array<{ prop: any; owner: any }>,
        rules: [] as BusinessRule[],
      };
    }
    const match = (...fields: Array<string | undefined | null>) =>
      fields.some((f) => f && String(f).toLowerCase().includes(s));

    const classes = graphClasses.filter((c: any) =>
      match(c.label, c.iri, c.shortName, c.description));
    const properties = graphProperties.filter((p: any) =>
      match(p.label, p.iri, p.shortName, p.sourceType, p.domain, p.targetType, p.range, p.description));

    // 数据属性嵌套在类的 propertiesJson 中
    const dataProps: Array<{ prop: any; owner: any }> = [];
    graphClasses.forEach((c: any) => {
      let list: any[] = [];
      try {
        const raw = c.propertiesJson;
        list = typeof raw === 'string' ? JSON.parse(raw) : (Array.isArray(raw) ? raw : []);
      } catch { list = []; }
      list.forEach((prop: any) => {
        if (match(prop.label, prop.iri, prop.range, prop.description)) {
          dataProps.push({ prop, owner: c });
        }
      });
    });

    const rulesMatched = (rules || []).filter((r: BusinessRule) =>
      match(r.name, r.description, r.swrlRule, r.involvedClasses, r.conditionJson, r.actionJson));

    return { classes, properties, dataProps, rules: rulesMatched };
  }, [searchText, graphClasses, graphProperties, rules]);

  const searchOptions = useMemo(() => {
    if (!searchText.trim()) return [];
    const MAX = 30;
    const renderOpt = (type: string, color: string, title: string, sub?: string) => (
      <div style={{ display: 'flex', alignItems: 'center', gap: 8, overflow: 'hidden' }}>
        <Tag color={color} style={{ margin: 0, fontSize: 10, flexShrink: 0 }}>{type}</Tag>
        <span style={{ flex: 1, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{title || '(未命名)'}</span>
        {sub ? <Text type="secondary" style={{ fontSize: 11, flexShrink: 0 }}>{sub}</Text> : null}
      </div>
    );
    const opts: any[] = [];
    if (searchResults.classes.length) {
      opts.push({
        label: `对象类（${searchResults.classes.length}）`,
        options: searchResults.classes.slice(0, MAX).map((c: any, i: number) => ({
          value: `class:${i}`,
          label: renderOpt('类', 'blue', c.label || c.shortName || shortIri(c.iri), shortIri(c.iri)),
        })),
      });
    }
    if (searchResults.properties.length) {
      opts.push({
        label: `对象属性(关系)（${searchResults.properties.length}）`,
        options: searchResults.properties.slice(0, MAX).map((p: any, i: number) => ({
          value: `prop:${i}`,
          label: renderOpt('关系', 'purple', p.label || p.shortName || shortIri(p.iri), shortIri(p.iri)),
        })),
      });
    }
    if (searchResults.dataProps.length) {
      opts.push({
        label: `数据属性（${searchResults.dataProps.length}）`,
        options: searchResults.dataProps.slice(0, MAX).map((d, i: number) => ({
          value: `data:${i}`,
          label: renderOpt('数据属性', 'cyan', d.prop.label || shortIri(d.prop.iri), shortIri(d.prop.iri)),
        })),
      });
    }
    if (searchResults.rules.length) {
      opts.push({
        label: `规则（${searchResults.rules.length}）`,
        options: searchResults.rules.slice(0, MAX).map((r: BusinessRule, i: number) => ({
          value: `rule:${i}`,
          label: renderOpt('规则', 'geekblue', r.name, r.type ? String(r.type).toUpperCase() : ''),
        })),
      });
    }
    return opts;
  }, [searchText, searchResults]);

  // 聚焦图谱元素（居中并高亮）
  const focusOnGraph = useCallback((id: string) => {
    const graph = graphInstRef.current;
    if (!graph || !id) return;
    try { graph.setElementState(id, 'selected', true); } catch { /* ignore */ }
    try {
      if (typeof graph.focusElement === 'function') graph.focusElement(id, { animation: true });
      else if (typeof graph.focusItem === 'function') graph.focusItem(id, true);
    } catch { /* ignore */ }
  }, []);

  const selectClass = useCallback((cls: any) => {
    const idx = graphClasses.findIndex((c: any) => (c.iri || c.id) === (cls.iri || cls.id));
    const colorIdx = idx >= 0 ? idx : 0;
    setSelectedNode({ ...cls, colorIndex: colorIdx, color: NODE_COLORS[colorIdx % NODE_COLORS.length] });
    setSelectedEdge(null);
    setSelectedDataProp(null);
    focusOnGraph(cls.iri || cls.id);
  }, [graphClasses, focusOnGraph]);

  const selectProperty = useCallback((p: any) => {
    setSelectedEdge(p);
    setSelectedNode(null);
    setSelectedDataProp(null);
    const sourceId = p.sourceType || p.domain;
    const sourceNode = graphClasses.find((c: any) => c.iri === sourceId || c.id === sourceId || c.label === sourceId);
    if (sourceNode) focusOnGraph(sourceNode.iri || sourceNode.id);
  }, [graphClasses, focusOnGraph]);

  const handleSearchSelect = useCallback((value: string) => {
    const idx = value.lastIndexOf(':');
    const type = idx >= 0 ? value.slice(0, idx) : value;
    const i = idx >= 0 ? parseInt(value.slice(idx + 1), 10) : -1;
    if (type === 'class') {
      const cls = searchResults.classes[i];
      if (cls) selectClass(cls);
    } else if (type === 'prop') {
      const p = searchResults.properties[i];
      if (p) selectProperty(p);
    } else if (type === 'data') {
      const d = searchResults.dataProps[i];
      if (d) selectClass(d.owner);
    } else if (type === 'rule') {
      const r = searchResults.rules[i];
      if (r) setRuleDetail(r);
    }
    setSearchText('');
  }, [searchResults, selectClass, selectProperty]);

  // ---- 模态框状态 ----
  const [addClassModalVisible, setAddClassModalVisible] = useState(false);
  const [editClassModalVisible, setEditClassModalVisible] = useState(false);
  const [addLinkModalVisible, setAddLinkModalVisible] = useState(false);
  const [editLinkModalVisible, setEditLinkModalVisible] = useState(false);
  const [createEdgeModalVisible, setCreateEdgeModalVisible] = useState(false);
  const [addDataPropModalVisible, setAddDataPropModalVisible] = useState(false);
  const [editDataPropModalVisible, setEditDataPropModalVisible] = useState(false);
  const [editingDataProp, setEditingDataProp] = useState<any>(null);
  const [edgeDraft, setEdgeDraft] = useState<{ sourceId: string; targetId: string } | null>(null);
  const [saving, setSaving] = useState(false);

  // ---- 表单 ----
  const [classForm] = Form.useForm();
  const [linkForm] = Form.useForm();
  const [createEdgeForm] = Form.useForm();
  const [editEdgeForm] = Form.useForm();
  const [dataPropForm] = Form.useForm();
  const [editDataPropForm] = Form.useForm();

  // ---- 数据加载 ----
  const loadData = useCallback(async () => {
    if (!ontologyId) return;
    setLoading(true);
    const prevNodeIri = selectedNodeRef.current?.iri || selectedNodeRef.current?.id || null;
    const prevEdgeId = selectedEdgeRef.current?.id || null;
    try {
      const [classes, properties] = await Promise.all([
        getObjectTypes(ontologyId),
        getLinkTypes(ontologyId),
      ]);
      setGraphClasses(classes || []);
      setGraphProperties(properties || []);
      // 恢复选中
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
        setSelectedEdge(foundEdge || null);
      }
    } catch (e: any) {
      message.error('加载图谱数据失败: ' + (e?.message || '未知错误'));
    } finally {
      setLoading(false);
    }
  }, [ontologyId]);

  useEffect(() => {
    // 如果已有初始数据就直接用（快速首屏展示）
    if (initialClasses && initialClasses.length > 0) {
      setGraphClasses(initialClasses);
    }
    if (initialProperties && initialProperties.length > 0) {
      setGraphProperties(initialProperties);
    }
  }, [initialClasses, initialProperties]);

  // 组件挂载时静默加载完整数据（含 parentIri，用于渲染继承边）
  // 不触发 loading spinner，避免覆盖首屏已有的初始图谱
  useEffect(() => {
    if (!ontologyId) return;
    const silentLoad = async () => {
      try {
        const [classes, properties] = await Promise.all([
          getObjectTypes(ontologyId),
          getLinkTypes(ontologyId),
        ]);
        if (classes?.length > 0 || properties?.length > 0) {
          setGraphClasses(classes || []);
          setGraphProperties(properties || []);
        }
      } catch {
        // 静默失败：初始数据已展示，加载失败不影响使用
      }
    };
    silentLoad();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [ontologyId]);

  // ---- 图谱渲染 ----
  const renderGraph = useCallback(async () => {
    if (!graphRef.current) return;

    const gen = ++renderGenRef.current;

    // 清理旧图谱
    disposeGraph(graphInstRef.current);
    graphInstRef.current = null;
    // 彻底清理容器 DOM 中的残留 canvas 元素，防止重影
    if (graphRef.current) {
      graphRef.current.innerHTML = '';
    }

    if (graphClasses.length === 0 && graphProperties.length === 0) return;

    try {
      const { Graph: G6Graph } = await import('@antv/g6');
      // 等待动态导入期间组件可能已卸载或再次渲染
      if (gen !== renderGenRef.current) return;

      const classColorMap: Record<string, string> = {};
      graphClasses.forEach((cls: any, i: number) => {
        classColorMap[cls.iri || cls.id] = NODE_COLORS[i % NODE_COLORS.length];
      });

      // 数据属性解析 / 尺寸估算（用于圆圈节点的宽度与环绕半径）
      const parseClassDataProps = (cls: any): any[] => {
        try {
          const raw = cls?.propertiesJson;
          if (!raw) return [];
          const parsed = typeof raw === 'string' ? JSON.parse(raw) : raw;
          return Array.isArray(parsed) ? parsed : [];
        } catch {
          return [];
        }
      };
      const dataPropLabelOf = (p: any): string => p?.label || (p?.iri ? shortIri(p.iri) : '');
      // 气泡内显示的文字（超过 12 字符截断），宽度按实际显示文字估算，避免长标签把圈撑大
      const displayDataPropLabelOf = (p: any): string => {
        const label = dataPropLabelOf(p);
        return label.length > 12 ? `${label.slice(0, 11)}…` : label;
      };
      const estimateDataPropWidth = (label: string): number => {
        let width = 0;
        for (const ch of label) width += ch.charCodeAt(0) > 255 ? 9 : 5.4;
        return Math.min(150, Math.max(42, width + 12));
      };
      const DATA_PROP_BUBBLE_HEIGHT = 22;
      const classesWithDataProps = showDataProps
        ? graphClasses.filter((c: any) => parseClassDataProps(c).length > 0)
        : [];
      // 每个类的数据属性环绕布局：一圈放不下时自动扩成两圈/三圈，气泡平铺避免重叠压字
      const dataPropLayouts = new Map<string, EllipseRingOffset[]>();
      classesWithDataProps.forEach((cls: any) => {
        const props = parseClassDataProps(cls);
        const classIndex = graphClasses.indexOf(cls);
        const classId = cls.iri || cls.id || `class-${classIndex}`;
        const maxHalfWidth = props.reduce(
          (max: number, p: any) => Math.max(max, estimateDataPropWidth(displayDataPropLabelOf(p)) / 2),
          21,
        );
        // 类方框半宽 60；内圈让气泡落在方框外侧（留 12px 余量），
        // 各圈保持 3:5 纵横比，兼顾射线角度均匀与纵向紧凑
        const baseRx = Math.max(88, 60 + maxHalfWidth + 12);
        dataPropLayouts.set(
          classId,
          ellipseMultiRingOffsets(
            props.map((p: any) => ({
              width: estimateDataPropWidth(displayDataPropLabelOf(p)),
              height: DATA_PROP_BUBBLE_HEIGHT,
            })),
            { rx: baseRx, ry: baseRx * 0.6, gap: 6 },
          ),
        );
      });
      // 打开数据属性时，按气泡相对类方框的实际外扩量计算 dagre 间距：
      // 刚好不重叠 + 小间隙即可，避免按全局最大半径再额外加余量导致整体过于松散
      let maxBubbleTop = 0;
      let maxBubbleBottom = 0;
      let maxBubbleLeft = 0;
      let maxBubbleRight = 0;
      if (showDataProps) {
        classesWithDataProps.forEach((cls: any) => {
          const props = parseClassDataProps(cls);
          const classIndex = graphClasses.indexOf(cls);
          const classId = cls.iri || cls.id || `class-${classIndex}`;
          const offsets = dataPropLayouts.get(classId) || [];
          props.forEach((p: any, idx: number) => {
            const offset = offsets[idx];
            if (!offset) return;
            const w = estimateDataPropWidth(displayDataPropLabelOf(p));
            const h = DATA_PROP_BUBBLE_HEIGHT;
            // 气泡相对类节点方框（半宽 60、半高 20）的外扩距离
            maxBubbleRight = Math.max(maxBubbleRight, offset.dx + w / 2 - 60);
            maxBubbleLeft = Math.max(maxBubbleLeft, -offset.dx + w / 2 - 60);
            maxBubbleTop = Math.max(maxBubbleTop, -offset.dy + h / 2 - 20);
            maxBubbleBottom = Math.max(maxBubbleBottom, offset.dy + h / 2 - 20);
          });
        });
      }
      const dataPropNodeIds = new Set<string>();
      // 类节点 id -> 其数据属性圆圈相对类中心的偏移，用于拖动类节点时同步移动属性圆圈
      const dataPropOffsets = new Map<string, Array<{ id: string; dx: number; dy: number }>>();

      // 构建节点：圆角方框（方框宽 120、高 40，圆角 10）
      const nodes: any[] = graphClasses.map((cls: any, i: number) => {
        const label = cls.label || cls.iri?.split('/').pop() || `Class${i}`;
        // 方框宽度有限，超长类名截断（完整名称仍保留在 data.label / 右侧详情 / 悬停提示里）
        const labelText = label.length > 16 ? `${label.slice(0, 15)}…` : label;
        const color = NODE_COLORS[i % NODE_COLORS.length];
        const isRoot = !cls.parentIri;
        return {
          id: cls.iri || cls.id || `class-${i}`,
          label,
          data: { ...cls, colorIndex: i, color },
          style: {
            size: [120, 40],
            radius: 10,
            fill: '#fff',
            stroke: color,
            lineWidth: isRoot ? 2 : 1.5,
            shadowColor: 'rgba(0,0,0,0.08)',
            shadowBlur: 6,
            labelText,
            labelFill: '#1a1a1a',
            labelFontSize: 12,
            labelFontWeight: 500,
            labelPlacement: 'center' as const,
            labelWordWrap: true,
            labelMaxWidth: 108,
            labelLineHeight: 14,
          },
          type: 'rect',
        };
      });

      // IRI 本地名提取：从完整URI / 前缀名 / 尖括号形式中提取纯本地名
      const extractLocalName = (iri: string | undefined | null): string => {
        if (!iri) return '';
        let cleaned = iri.replace(/^<\s*|\s*>$/g, '').trim();
        cleaned = cleaned.replace(/^[^:]*:/, '');
        const hashIdx = cleaned.lastIndexOf('#');
        const slashIdx = cleaned.lastIndexOf('/');
        const startIdx = Math.max(hashIdx, slashIdx);
        return startIdx >= 0 ? cleaned.substring(startIdx + 1) : cleaned;
      };

      const iriMatches = (iriA: string | undefined | null, iriB: string | undefined | null): boolean => {
        if (!iriA || !iriB) return false;
        if (iriA === iriB) return true;
        const localA = extractLocalName(iriA);
        const localB = extractLocalName(iriB);
        return localA !== '' && localA === localB;
      };

      // 构建边
      const edges: any[] = [];

      // 1) 对象属性边（实线）
      graphProperties.forEach((prop: any, i: number) => {
        const sourceLabel = prop.sourceType || prop.domain;
        const targetLabel = prop.targetType || prop.range;
        if (!sourceLabel || !targetLabel) return;

        const sourceNode = graphClasses.find((c: any) =>
          c.label === sourceLabel || iriMatches(c.iri, sourceLabel) || c.id === sourceLabel);
        const targetNode = graphClasses.find((c: any) =>
          c.label === targetLabel || iriMatches(c.iri, targetLabel) || c.id === targetLabel);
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
            lineWidth: 1.5,
            opacity: 0.7,
            endArrow: true,
            endArrowFill: edgeColor,
            endArrowSize: 6,
            labelText: prop.label || prop.iri?.split('/').pop() || '',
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

      // 2) 继承边（虚线）—— 使父子类关系可视化，与 Protégé 视图一致
      graphClasses.forEach((cls: any, i: number) => {
        if (!cls.parentIri) return;
        const parentNode = graphClasses.find((c: any) =>
          iriMatches(c.iri, cls.parentIri) || c.label === cls.parentIri);
        if (!parentNode) return;
        if ((parentNode.iri || parentNode.id) === (cls.iri || cls.id)) return;

        edges.push({
          id: `inherit-${i}`,
          // 父类 -> 子类：配合 dagre rankdir=LR 让父类排在左侧；
          // 箭头画在 source（父类）端，语义上仍是「子类 subClassOf 父类」
          source: parentNode.iri || parentNode.id,
          target: cls.iri || cls.id,
          label: '',
          data: { isInherit: true, childLabel: cls.label, parentLabel: parentNode.label },
          // 同上：不被全局 edge.style 覆盖，否则 endArrow:false 失效，父类/子类两端各出现一个箭头
          __internal_override__: false,
          style: {
            stroke: '#888',
            lineWidth: 1.2,
            lineDash: [6, 4],
            opacity: 0.6,
            endArrow: false,
            startArrow: true,
            startArrowSize: 10,
            startArrowFill: '#fff',
            startArrowStroke: '#888',
            labelText: '',
          },
        });
      });

      const container = graphRef.current;
      if (!container) return;

      const scrollContainer = container.parentElement;
      const containerWidth = scrollContainer?.offsetWidth || 800;
      const containerHeight = scrollContainer?.offsetHeight || 650;

      container.style.visibility = 'hidden';

      const hasInherit = graphClasses.some((c: any) => c.parentIri);
      const defaultNodesep = hasInherit ? 50 : 60;
      const defaultRanksep = hasInherit ? 110 : 130;

      const graph: any = new G6Graph({
        container,
        width: containerWidth,
        height: containerHeight,
        autoFit: 'view',
        // 限制滚轮缩放区间，避免缩小到底时文字变得不可见
        zoomRange: [0.2, 3],
        animation: false,
        data: { nodes, edges },
        layout: {
          type: 'dagre',
          // 从左到右展示：父类/定义域在左，子类/值域在右
          rankdir: 'LR',
          // 打开数据属性时按气泡实际外扩量计算同排/层间距，刚好不重叠且不过度留白
          nodesep: showDataProps
            ? Math.max(defaultNodesep, Math.ceil(maxBubbleTop + maxBubbleBottom + 10))
            : defaultNodesep,
          ranksep: showDataProps
            ? Math.max(defaultRanksep, Math.ceil(maxBubbleLeft + maxBubbleRight + 16))
            : defaultRanksep,
          preventOverlap: true,
          animate: false,
        },
        node: {
          style: {
            labelText: (d: any) => d.label || d.data?.label || '',
            labelPlacement: 'center',
            cursor: 'move',
          },
          state: {
            selected: { lineWidth: 3, shadowBlur: 12, shadowColor: 'rgba(22,119,255,0.4)' },
            hover: { lineWidth: 3, shadowBlur: 12, shadowColor: 'rgba(22,119,255,0.3)' },
          },
        },
        edge: {
          type: 'quadratic',
          style: { endArrow: true, cursor: 'pointer' },
          state: {
            selected: { lineWidth: 3, stroke: '#1677ff' },
            hover: { lineWidth: 2, stroke: '#1677ff' },
          },
        },
        behaviors: [
          'drag-canvas',
          { type: 'zoom-canvas', sensitivity: 2, trigger: 'wheel' },
          { type: 'drag-element', key: 'drag-element', enable: (evt: any) => evt.targetType === 'node' },
          'click-select',
          {
            type: 'create-edge',
            key: 'create-edge',
            trigger: 'click',
            style: { stroke: '#1677ff', lineWidth: 2, lineDash: [6, 4], endArrow: true },
            enable: (evt: any) => {
              if (!edgeCreatingRef.current || !contextMenuNodeRef.current) return false;
              if (evt.targetType !== 'node') return false;
              // 数据属性圆圈不能作为对象关系的起点/终点
              if (dataPropNodeIds.has(evt.target?.id)) return false;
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
              if (contextMenuNodeRef.current?.id) {
                graph.setElementState(contextMenuNodeRef.current.id, 'selected', false);
              }
              setEdgeDraft({ sourceId, targetId });
              setCreateEdgeModalVisible(true);
              setEdgeCreating(false);
              setContextMenuNode(null);

              const sourceNode = graphClasses.find((c: any) => c.iri === sourceId || c.id === sourceId);
              const targetNode = graphClasses.find((c: any) => c.iri === targetId || c.id === targetId);
              const sLabel = sourceNode?.label || '';
              const tLabel = targetNode?.label || '';
              const cleanLabel = (l: string) => (l || '').replace(/[^a-zA-Z0-9一-鿿]/g, '');

              createEdgeForm.setFieldsValue({
                label: tLabel ? `has${tLabel}` : 'hasRelation',
                iri: `http://ontomind.org/ontology/${ontologyId}#${cleanLabel(sLabel)}To${cleanLabel(tLabel)}`,
                description: sLabel && tLabel ? `${sLabel} 到 ${tLabel} 的关系` : '',
              });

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
              const item = items[0];

              if (targetType === 'edge') {
                const d = item.data || {};
                const result: string[] = [];
                // 继承边：显示父子类关系
                if (d.isInherit) {
                  result.push('<span style="color:#888;font-style:italic">继承关系 (subClassOf)</span>');
                  if (d.childLabel) result.push(`<span style="color:#555">子类: ${d.childLabel}</span>`);
                  if (d.parentLabel) result.push(`<span style="color:#555">父类: ${d.parentLabel}</span>`);
                  return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">${result.join('<br/>')}</div>`;
                }
                if (d.label) result.push(`<b>${d.label}</b>`);
                if (d.sourceType && d.targetType) result.push(`<span style="color:#888">${d.sourceType} → ${d.targetType}</span>`);
                if (d.iri) result.push(`<span style="color:#999">IRI: ${d.iri}</span>`);
                if (d.description) result.push(d.description);
                if (result.length === 0) result.push('<span style="color:#888">对象属性关系</span>');
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">${result.join('<br/>')}</div>`;
              }

              if (targetType === 'node') {
                const d = item.data || {};
                const result: string[] = [];
                if (d.isDataProp) {
                  const p = d.prop || {};
                  const propLabel = p.label || shortIri(p.iri) || '数据属性';
                  result.push(`<b>${propLabel}</b>`);
                  if (p.iri) result.push(`<span style="color:#999">IRI: ${p.iri}</span>`);
                  if (p.range) result.push(`<span style="color:#888">类型: ${shortDataType(p.range)}</span>`);
                  const ownerLabel = d.owner?.label || shortIri(d.owner?.iri);
                  if (ownerLabel) result.push(`<span style="color:#888">所属类: ${ownerLabel}</span>`);
                  return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">${result.join('<br/>')}</div>`;
                }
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
          {
            type: 'contextmenu',
            key: 'contextmenu',
            trigger: 'contextmenu',
            offset: [0, 0],
            getContent: (evt: any) => {
              const { targetType } = evt;
              if (targetType !== 'node') return '';
              const nodeId = evt.target?.id || '';
              // 数据属性圆圈不支持右键新建关系
              if (dataPropNodeIds.has(nodeId)) return '';
              return `<ul class="g6-contextmenu-ul" style="list-style:none;padding:4px 0;margin:0;min-width:100px;">
                <li class="g6-contextmenu-li" value="add-edge" data-node-id="${nodeId}" style="padding:8px 12px;cursor:pointer;font-size:13px;">+ 新建关系</li>
              </ul>`;
            },
          },
        ],
      });

      // 右键菜单点击处理
      const handleContextMenuClick = (evt: MouseEvent) => {
        const target = evt.target as HTMLElement;
        const value = target?.getAttribute?.('value');
        const nodeId = target?.getAttribute?.('data-node-id');
        if (value === 'add-edge' && nodeId) {
          evt.preventDefault();
          evt.stopPropagation();
          edgeCreatingRef.current = true;
          contextMenuNodeRef.current = { id: nodeId };
          setEdgeCreating(true);
          setContextMenuNode({ id: nodeId });
          try { graph.setElementState(nodeId, 'selected', true); } catch {}
          try { graph.emit('node:click', { targetType: 'node', target: { id: nodeId } }); } catch {}
        }
      };
      document.addEventListener('click', handleContextMenuClick, true);
      (graph as any).__contextMenuClickHandler = handleContextMenuClick;

      // 画布点击：取消连线模式、取消选中
      graph.on('canvas:click', () => {
        if (edgeCreatingRef.current) {
          if (contextMenuNodeRef.current?.id) {
            graph.setElementState(contextMenuNodeRef.current.id, 'selected', false);
          }
          setEdgeCreating(false);
          setContextMenuNode(null);
        }
        setSelectedNode(null);
        setSelectedEdge(null);
        setSelectedDataProp(null);
      });

      await graph.render();
      // 渲染期间组件可能已卸载或再次渲染：丢弃这张图，避免与新一轮渲染冲突或泄漏
      if (gen !== renderGenRef.current) {
        disposeGraph(graph);
        return;
      }
      container.style.visibility = 'visible';

      // ---- 数据属性圆圈：不参与 dagre 分层，渲染后按类节点坐标环形排布（射线连接） ----
      if (showDataProps && classesWithDataProps.length > 0) {
        const dpNodes: any[] = [];
        const dpEdges: any[] = [];
        classesWithDataProps.forEach((cls: any) => {
          const classIndex = graphClasses.indexOf(cls);
          const classId = cls.iri || cls.id || `class-${classIndex}`;
          let center: any;
          try { center = graph.getElementPosition(classId); } catch { return; }
          const cx = Array.isArray(center) ? center[0] : center?.x;
          const cy = Array.isArray(center) ? center[1] : center?.y;
          if (typeof cx !== 'number' || typeof cy !== 'number') return;
          const props = parseClassDataProps(cls);
          const ring = dataPropLayouts.get(classId) || [];
          props.forEach((prop: any, i: number) => {
            const label = dataPropLabelOf(prop) || `属性${i + 1}`;
            const nodeId = `dp::${classId}::${i}`;
            const offset = ring[i] || { dx: 0, dy: 0 };
            const dx = offset.dx;
            const dy = offset.dy;
            const offsets = dataPropOffsets.get(classId) || [];
            offsets.push({ id: nodeId, dx, dy });
            dataPropOffsets.set(classId, offsets);
            const displayLabel = label.length > 12 ? `${label.slice(0, 11)}…` : label;
            dpNodes.push({
              id: nodeId,
              type: 'ellipse',
              // 顶层 label 必填：全局 node.style.labelText 函数读取 d.label，缺省会导致圆圈不显示文字
              label: displayLabel,
              data: { isDataProp: true, prop, label: displayLabel, owner: cls },
              style: {
                x: cx + dx,
                y: cy + dy,
                size: [estimateDataPropWidth(displayLabel), 22],
                fill: '#f6ffed',
                stroke: '#52c41a',
                lineWidth: 1,
                lineDash: [4, 3],
                labelText: displayLabel,
                labelFill: '#389e0d',
                labelFontSize: 9,
                labelPlacement: 'center' as const,
              },
            });
            dataPropNodeIds.add(nodeId);
            dpEdges.push({
              id: `dp-edge-${classId}-${i}`,
              source: classId,
              target: nodeId,
              type: 'line',
              // G6 v5 默认让全局 options.edge 的 type/style 覆盖逐条边配置（见 runtime/element.js
              // isOverridable 分支），不标记的话数据属性射线会变成全局 quadratic 曲线且带箭头。
              // 标记为不可覆盖后，本条边完全使用自身 type/style：直线射线、无箭头。
              __internal_override__: false,
              style: {
                stroke: '#8c8c8c',
                lineWidth: 1,
                lineDash: [4, 3],
                opacity: 0.6,
                endArrow: false,
              },
            });
          });
        });
        if (dpNodes.length > 0) {
          graph.addNodeData(dpNodes);
          graph.addEdgeData(dpEdges);
          await graph.draw();
          if (gen !== renderGenRef.current) {
            disposeGraph(graph);
            return;
          }
          try { await graph.fitView(40); } catch { /* ignore */ }
        }
      }

      // 监听容器尺寸变化（全屏切换 / 详情面板开合 / 窗口缩放），保持画布与容器一致，
      // 避免画布与可视区域错位产生右侧/底部大片空白
      let resizeObserver: ResizeObserver | null = null;
      if (typeof ResizeObserver !== 'undefined' && scrollContainer) {
        resizeObserver = new ResizeObserver(() => {
          try {
            const width = scrollContainer.offsetWidth;
            const height = scrollContainer.offsetHeight;
            if (width > 0 && height > 0) {
              graph.setSize(width, height);
            }
          } catch { /* ignore */ }
        });
        resizeObserver.observe(scrollContainer);
      }
      (graph as any).__resizeObserver = resizeObserver;

      graph.on('wheel', (evt: any) => {
        setGraphZoom(graph.getZoom());
      });

      // 选中数据属性圆圈：右侧展示属性详情，同时把所属类设为 selectedNode 以复用数据属性 CRUD
      const applyDataPropSelection = (data: any) => {
        const ownerCls = data.owner || null;
        if (ownerCls) {
          const idx = graphClasses.findIndex((c: any) => (c.iri || c.id) === (ownerCls.iri || ownerCls.id));
          const colorIdx = idx >= 0 ? idx : 0;
          setSelectedNode({ ...ownerCls, colorIndex: colorIdx, color: NODE_COLORS[colorIdx % NODE_COLORS.length] });
        } else {
          setSelectedNode(null);
        }
        setSelectedDataProp({ prop: data.prop, owner: ownerCls });
        setSelectedEdge(null);
      };

      // 单击节点：数据属性圆圈 → 右侧属性详情；类节点 → 右侧类详情
      graph.on('node:click', (evt: any) => {
        const nodeId = evt.target?.id || evt.itemId;
        const nodeData = graph.getNodeData(nodeId);
        if (nodeData?.data?.isDataProp) {
          applyDataPropSelection(nodeData.data);
          return;
        }
        if (nodeData?.data) {
          setSelectedNode(nodeData.data);
          setSelectedDataProp(null);
          setSelectedEdge(null);
        }
      });

      // 双击节点 → 编辑
      graph.on('node:dblclick', (evt: any) => {
        const nodeId = evt.target?.id || evt.itemId;
        const nodeData = graph.getNodeData(nodeId);
        // 数据属性圆圈双击：仅切换到属性详情，不进入类编辑
        if (nodeData?.data?.isDataProp) {
          applyDataPropSelection(nodeData.data);
          return;
        }
        if (nodeData?.data) {
          setSelectedNode(nodeData.data);
          setSelectedDataProp(null);
          setSelectedEdge(null);
          classForm.setFieldsValue({
            iri: nodeData.data.iri || '',
            label: nodeData.data.label || '',
            parentIri: nodeData.data.parentIri || '',
            description: nodeData.data.description || '',
          });
          setEditClassModalVisible(true);
        }
      });

      // 双击边 → 编辑（继承边跳过）
      graph.on('edge:dblclick', (evt: any) => {
        const edgeId = evt.target?.id || evt.itemId;
        if (!edgeId) return;
        const edgeData = graph.getEdgeData(edgeId);
        // 继承边不可编辑，双击跳转到父类节点（继承边方向已改为 父类 -> 子类，父类在 source 端）
        if (edgeData?.data?.isInherit) {
          const parentNode = graphClasses.find((c: any) =>
            (c.iri || c.id) === edgeData.source);
          if (parentNode) {
            setSelectedNode(parentNode);
            setSelectedEdge(null);
            setSelectedDataProp(null);
          }
          return;
        }
        if (edgeData?.data && edgeData.data.id) {
          setSelectedEdge(edgeData.data);
          setSelectedNode(null);
          setSelectedDataProp(null);
          editEdgeForm.setFieldsValue({
            label: edgeData.data.label || '',
            iri: edgeData.data.iri || '',
            sourceType: edgeData.data.sourceType || edgeData.data.domain || '',
            targetType: edgeData.data.targetType || edgeData.data.range || '',
            description: edgeData.data.description || '',
          });
          setEditLinkModalVisible(true);
        }
      });

      // 节点拖拽结束 → 保存位置（G6 v5 的坐标存在 style.x/style.y 上）
      // 拖动过程中按相同位移实时联动属性圆圈，避免松手前圆圈与类脱节
      // 与内置 drag-element 行为一样使用 translateElementBy，确保画布逐帧刷新
      graph.on('node:drag', (evt: any) => {
        const nodeId = evt.target?.id || evt.itemId;
        const offsets = dataPropOffsets.get(nodeId);
        if (!offsets || offsets.length === 0) return;
        const zoom = graph.getZoom() || 1;
        const dx = (evt.dx || 0) / zoom;
        const dy = (evt.dy || 0) / zoom;
        if (!dx && !dy) return;
        const translateMap: Record<string, [number, number]> = {};
        offsets.forEach((o) => { translateMap[o.id] = [dx, dy]; });
        graph.translateElementBy(translateMap, false);
      });

      graph.on('node:dragend', async (evt: any) => {
        const nodeId = evt.target?.id || evt.itemId;
        const nodeData = graph.getNodeData(nodeId);
        // 拖动类节点时，让其数据属性圆圈跟随移动（保持射线状相对位置）
        const offsets = dataPropOffsets.get(nodeId);
        if (offsets && offsets.length > 0) {
          const cx = nodeData?.style?.x ?? 0;
          const cy = nodeData?.style?.y ?? 0;
          graph.updateNodeData(offsets.map((o) => ({ id: o.id, style: { x: cx + o.dx, y: cy + o.dy } })));
          await graph.draw();
        }
        // 数据属性圆圈节点不持久化位置
        if (nodeData?.data?.id && !nodeData.data.isDataProp && ontologyId) {
          const pos = {
            x: nodeData.style?.x ?? nodeData.data?.x ?? 0,
            y: nodeData.style?.y ?? nodeData.data?.y ?? 0,
          };
          try {
            await updateObjectPosition(ontologyId, nodeData.data.id, pos);
          } catch { /* ignore */ }
        }
      });

      graphInstRef.current = graph;
    } catch (e) {
      console.error('G6 初始化失败:', e);
    }
  }, [graphClasses, graphProperties, ontologyId, classForm, createEdgeForm, editEdgeForm, showDataProps]);

  // 当数据加载后渲染图谱
  useEffect(() => {
    if (graphClasses.length >= 0 || graphProperties.length >= 0) {
      renderGraph();
    }
    return () => {
      // 使任何进行中的异步 renderGraph 失效，避免卸载后仍把新图挂回 ref
      renderGenRef.current++;
      disposeGraph(graphInstRef.current);
      graphInstRef.current = null;
      // 彻底清理容器 DOM 中的残留 canvas 元素，防止重影
      if (graphRef.current) {
        graphRef.current.innerHTML = '';
      }
    };
  }, [graphClasses, graphProperties, renderGraph]);

  // 选中变化时调整画布大小
  useEffect(() => {
    const timer = setTimeout(() => {
      const graph = graphInstRef.current;
      const container = graphRef.current;
      if (graph && container) {
        const scrollContainer = container.parentElement;
        if (scrollContainer) {
          graph.setSize(scrollContainer.offsetWidth, scrollContainer.offsetHeight);
        }
      }
    }, 100);
    return () => clearTimeout(timer);
  }, [selectedNode, selectedEdge, selectedDataProp]);

  // ---- 全屏切换 ----
  useEffect(() => {
    const handleFullscreenChange = () => {
      const isFs = !!document.fullscreenElement;
      setIsFullscreen(isFs);
      // 延迟调整画布大小，等全屏过渡完成
      setTimeout(() => {
        const graph = graphInstRef.current;
        const container = graphRef.current;
        if (graph && container) {
          const wrapper = container.parentElement;
          if (wrapper) {
            graph.setSize(wrapper.offsetWidth, wrapper.offsetHeight);
          }
          graph.fitView(40);
        }
      }, 200);
    };
    document.addEventListener('fullscreenchange', handleFullscreenChange);
    return () => document.removeEventListener('fullscreenchange', handleFullscreenChange);
  }, []);

  const handleToggleFullscreen = useCallback(() => {
    const el = graphFullscreenWrapRef.current;
    if (!el) return;
    if (document.fullscreenElement) {
      document.exitFullscreen();
    } else {
      el.requestFullscreen();
    }
  }, []);

  // ---- 缩放控制 ----
  const handleZoomIn = () => {
    const graph = graphInstRef.current;
    if (!graph) return;
    graph.zoomTo(Math.min(graph.getZoom() * 1.2, 3));
    setGraphZoom(graph.getZoom());
  };
  const handleZoomOut = () => {
    const graph = graphInstRef.current;
    if (!graph) return;
    graph.zoomTo(Math.max(graph.getZoom() / 1.2, 0.2));
    setGraphZoom(graph.getZoom());
  };
  const handleZoomReset = () => {
    const graph = graphInstRef.current;
    if (!graph) return;
    graph.zoomTo(1);
    graph.fitView(40);
    setGraphZoom(graph.getZoom());
  };

  const refreshAfterChange = async () => {
    try {
      await regenerateTtl(ontologyId);
      await syncRulesToTtl(ontologyId);
    } catch { /* ignore */ }
    await loadData();
  };

  // ---- 添加类 ----
  const handleAddClass = () => {
    classForm.resetFields();
    classForm.setFieldsValue({ iri: 'http://ontomind.org/ontology#' });
    setAddClassModalVisible(true);
  };
  const handleSaveAddClass = async () => {
    try {
      const values = await classForm.validateFields();
      setSaving(true);
      await createObjectType(ontologyId, values);
      message.success('类创建成功');
      setAddClassModalVisible(false);
      await refreshAfterChange();
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('创建失败: ' + (e?.message || '未知错误'));
    } finally {
      setSaving(false);
    }
  };

  // ---- 编辑类 ----
  const handleSaveEditClass = async () => {
    if (!selectedNode?.id) return;
    const nodeId = selectedNode.id;
    const oldValues = { iri: selectedNode.iri, label: selectedNode.label || '', parentIri: selectedNode.parentIri || '', description: selectedNode.description || '' };
    try {
      const values = await classForm.validateFields();
      setSaving(true);
      await updateObjectType(ontologyId, nodeId, values);
      message.success('类更新成功');
      setEditClassModalVisible(false);
      await refreshAfterChange();
      pushUndo(`编辑「${oldValues.label || oldValues.iri?.split('/').pop() || '未命名'}」`, async () => {
        await updateObjectType(ontologyId, nodeId, oldValues);
        await loadData();
      }, async () => {
        await updateObjectType(ontologyId, nodeId, values);
        await loadData();
      });
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('更新失败: ' + (e?.message || '未知错误'));
    } finally {
      setSaving(false);
    }
  };
  const handleDeleteClass = async () => {
    if (!selectedNode?.id) return;
    const backup = { ...selectedNode };
    try {
      await deleteObjectType(ontologyId, selectedNode.id);
      message.success('类已删除');
      setSelectedNode(null);
      await refreshAfterChange();
      pushUndo(`删除「${backup.label || backup.iri?.split('/').pop() || '未命名'}」`, async () => {
        await createObjectType(ontologyId, { iri: backup.iri, label: backup.label || '', parentIri: backup.parentIri, description: backup.description, propertiesJson: backup.propertiesJson });
        await loadData();
      }, async () => {
        await deleteObjectType(ontologyId, backup.id);
        await loadData();
      });
    } catch (e: any) {
      message.error('删除失败: ' + (e?.message || '未知错误'));
    }
  };

  // ---- 添加关系（手动弹窗） ----
  const handleAddLink = () => {
    linkForm.resetFields();
    linkForm.setFieldsValue({ iri: `http://ontomind.org/ontology/${ontologyId}#` });
    setAddLinkModalVisible(true);
  };
  const handleSaveAddLink = async () => {
    try {
      const values = await linkForm.validateFields();
      setSaving(true);
      await createLinkType(ontologyId, values);
      message.success('关系创建成功');
      setAddLinkModalVisible(false);
      await refreshAfterChange();
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('创建失败: ' + (e?.message || '未知错误'));
    } finally {
      setSaving(false);
    }
  };

  // ---- 从画布连线创建关系 ----
  const handleSaveCreateEdge = async () => {
    if (!edgeDraft) return;
    try {
      const values = await createEdgeForm.validateFields();
      setSaving(true);
      await createLinkType(ontologyId, {
        ...values,
        sourceType: edgeDraft.sourceId,
        targetType: edgeDraft.targetId,
      });
      message.success('关系创建成功');
      setCreateEdgeModalVisible(false);
      setEdgeDraft(null);
      await refreshAfterChange();
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('创建失败: ' + (e?.message || '未知错误'));
    } finally {
      setSaving(false);
    }
  };

  // ---- 编辑关系（双击边） ----
  const handleSaveEditEdge = async () => {
    if (!selectedEdge?.id) return;
    const edgeId = selectedEdge.id;
    const oldValues = { iri: selectedEdge.iri, label: selectedEdge.label || '', sourceType: selectedEdge.sourceType || selectedEdge.domain || '', targetType: selectedEdge.targetType || selectedEdge.range || '', description: selectedEdge.description || '' };
    try {
      const values = await editEdgeForm.validateFields();
      setSaving(true);
      await updateLinkType(ontologyId, edgeId, values);
      message.success('关系更新成功');
      setEditLinkModalVisible(false);
      setSelectedEdge(null);
      await refreshAfterChange();
      pushUndo(`编辑「${oldValues.label || oldValues.iri?.split('/').pop() || '未命名'}」`, async () => {
        await updateLinkType(ontologyId, edgeId, oldValues);
        await loadData();
      }, async () => {
        await updateLinkType(ontologyId, edgeId, values);
        await loadData();
      });
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('更新失败: ' + (e?.message || '未知错误'));
    } finally {
      setSaving(false);
    }
  };
  const handleDeleteEdge = async () => {
    if (!selectedEdge?.id) return;
    const backup = { ...selectedEdge };
    try {
      await deleteLinkType(ontologyId, selectedEdge.id);
      message.success('关系已删除');
      setSelectedEdge(null);
      await refreshAfterChange();
      pushUndo(`删除「${backup.label || backup.iri?.split('/').pop() || '未命名'}」`, async () => {
        await createLinkType(ontologyId, { iri: backup.iri, label: backup.label || '', sourceType: backup.sourceType || backup.domain || '', targetType: backup.targetType || backup.range || '', description: backup.description || '' });
        await loadData();
      }, async () => {
        await deleteLinkType(ontologyId, backup.id);
        await loadData();
      });
    } catch (e: any) {
      message.error('删除失败: ' + (e?.message || '未知错误'));
    }
  };

  // ---- 数据属性 CRUD ----
  const handleAddDataProperty = () => {
    if (!selectedNode?.id) return;
    dataPropForm.resetFields();
    dataPropForm.setFieldsValue({ range: 'xsd:string' });
    setAddDataPropModalVisible(true);
  };

  const handleSaveAddDataProperty = async () => {
    if (!selectedNode?.id) return;
    try {
      const values = await dataPropForm.validateFields();
      setSaving(true);
      let existingProps: any[] = [];
      if (selectedNode.propertiesJson) {
        try {
          existingProps = typeof selectedNode.propertiesJson === 'string'
            ? JSON.parse(selectedNode.propertiesJson)
            : [...(selectedNode.propertiesJson || [])];
        } catch { /* ignore */ }
      }
      const newProp = {
        iri: values.iri,
        label: values.label,
        range: values.range || 'xsd:string',
        description: values.description || '',
      };
      existingProps.push(newProp);
      await updateObjectType(ontologyId, selectedNode.id, {
        propertiesJson: JSON.stringify(existingProps),
      });
      message.success('数据属性添加成功');
      setAddDataPropModalVisible(false);
      // 更新本地 selectedNode 以立即反映变化
      setSelectedNode({ ...selectedNode, propertiesJson: JSON.stringify(existingProps) });
      await refreshAfterChange();
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('添加失败: ' + (e.message || '未知错误'));
    } finally {
      setSaving(false);
    }
  };

  const handleEditDataProperty = (prop: any) => {
    setEditingDataProp(prop);
    editDataPropForm.setFieldsValue({
      iri: prop.iri || '',
      label: prop.label || '',
      range: prop.range || 'xsd:string',
      description: prop.description || '',
    });
    setEditDataPropModalVisible(true);
  };

  const handleSaveEditDataProperty = async () => {
    if (!selectedNode?.id || !editingDataProp) return;
    try {
      const values = await editDataPropForm.validateFields();
      setSaving(true);
      let existingProps: any[] = [];
      if (selectedNode.propertiesJson) {
        try {
          existingProps = typeof selectedNode.propertiesJson === 'string'
            ? JSON.parse(selectedNode.propertiesJson)
            : [...(selectedNode.propertiesJson || [])];
        } catch { /* ignore */ }
      }
      const targetIri = editingDataProp.iri;
      const idx = existingProps.findIndex((p: any) => p.iri === targetIri);
      if (idx >= 0) {
        existingProps[idx] = {
          iri: values.iri,
          label: values.label,
          range: values.range || 'xsd:string',
          description: values.description || '',
        };
      }
      await updateObjectType(ontologyId, selectedNode.id, {
        propertiesJson: JSON.stringify(existingProps),
      });
      message.success('数据属性更新成功');
      setEditDataPropModalVisible(false);
      const oldProps = [...existingProps.slice(0, idx), { iri: editingDataProp.iri, label: editingDataProp.label || '', range: editingDataProp.range || 'xsd:string', description: editingDataProp.description || '' }, ...existingProps.slice(idx + 1)];
      const newProps = existingProps;
      setEditingDataProp(null);
      setSelectedNode({ ...selectedNode, propertiesJson: JSON.stringify(existingProps) });
      // 右侧正在展示该数据属性时同步刷新内容
      if (selectedDataProp && (selectedDataProp.prop?.iri || '') === (targetIri || '')) {
        setSelectedDataProp({
          ...selectedDataProp,
          prop: {
            ...existingProps[idx],
            iri: values.iri,
            label: values.label,
            range: values.range || 'xsd:string',
            description: values.description || '',
          },
        });
      }
      await refreshAfterChange();
      pushUndo(`编辑「${values.label || editingDataProp.label || '未命名'}」`, async () => {
        await updateObjectType(ontologyId, selectedNode.id, { propertiesJson: JSON.stringify(oldProps) });
        await loadData();
      }, async () => {
        await updateObjectType(ontologyId, selectedNode.id, { propertiesJson: JSON.stringify(newProps) });
        await loadData();
      });
    } catch (e: any) {
      if (e.errorFields) return;
      message.error('更新失败: ' + (e.message || '未知错误'));
    } finally {
      setSaving(false);
    }
  };

  const handleDeleteDataProperty = async (prop: any) => {
    if (!selectedNode?.id) return;
    const backup = { ...prop };
    try {
      setSaving(true);
      let existingProps: any[] = [];
      if (selectedNode.propertiesJson) {
        try {
          existingProps = typeof selectedNode.propertiesJson === 'string'
            ? JSON.parse(selectedNode.propertiesJson)
            : [...(selectedNode.propertiesJson || [])];
        } catch { /* ignore */ }
      }
      const targetIri = prop.iri;
      const filteredProps = existingProps.filter((p: any) => p.iri !== targetIri);
      await updateObjectType(ontologyId, selectedNode.id, {
        propertiesJson: JSON.stringify(filteredProps),
      });
      message.success('数据属性已删除');
      setSelectedNode({ ...selectedNode, propertiesJson: JSON.stringify(filteredProps) });
      // 右侧正在展示被删除的数据属性时收起详情
      if (selectedDataProp && (selectedDataProp.prop?.iri || '') === (targetIri || '')) {
        setSelectedDataProp(null);
      }
      await refreshAfterChange();
      pushUndo(`删除「${backup.label || backup.iri?.split('/').pop() || '未命名'}」`, async () => {
        await updateObjectType(ontologyId, selectedNode.id, {
          propertiesJson: JSON.stringify(existingProps),
        });
        await loadData();
      }, async () => {
        await updateObjectType(ontologyId, selectedNode.id, {
          propertiesJson: JSON.stringify(filteredProps),
        });
        await loadData();
      });
    } catch (e: any) {
      message.error('删除失败: ' + (e.message || '未知错误'));
    } finally {
      setSaving(false);
    }
  };

  // ---- 导出图谱为 JPEG ----
  const handleExportGraph = useCallback(async () => {
    const graph = graphInstRef.current;
    const container = graphRef.current;
    if (!graph || !container) {
      message.warning('请先加载图谱');
      return;
    }
    try {
      message.loading({ content: '正在导出本体视图...', key: 'exportGraph' });
      // 按内容实际尺寸以固定物理分辨率重绘（不跟随当前 zoom），避免大图默认缩放 20% 时导出模糊
      const prep = await prepareGraphHighResExport(graph);
      const EXPORT_SCALE = prep.scale;

      try {
        const canvasList = container.querySelectorAll('canvas');
        if (!canvasList || canvasList.length === 0) {
          message.error({ content: '未找到画布元素', key: 'exportGraph' });
          return;
        }
        // G6 v5 多层画布（background/main/label/transient 各一张），需全部按序叠加；
        // 画布本身透明，JPEG 无 alpha 通道会把透明底渲染成黑色，先铺一层白底再合成导出
        let mainCanvas = canvasList[0] as HTMLCanvasElement;
        let maxArea = 0;
        canvasList.forEach((c: Element) => {
          const hc = c as HTMLCanvasElement;
          const area = hc.width * hc.height;
          if (area > maxArea) { maxArea = area; mainCanvas = hc; }
        });
        const baseCanvas = document.createElement('canvas');
        baseCanvas.width = mainCanvas.width;
        baseCanvas.height = mainCanvas.height;
        const baseCtx = baseCanvas.getContext('2d');
        if (!baseCtx) {
          message.error({ content: '导出失败: 无法创建离屏画布', key: 'exportGraph' });
          return;
        }
        baseCtx.fillStyle = '#ffffff';
        baseCtx.fillRect(0, 0, baseCanvas.width, baseCanvas.height);
        canvasList.forEach((c: Element) => {
          try { baseCtx.drawImage(c as HTMLCanvasElement, 0, 0); } catch { /* ignore */ }
        });
        // 按内容包围盒裁剪并统一为 4:3 画幅（白底），避免横向/纵向留白过多
        const outCanvas = cropCanvasToAspect(baseCanvas, 4 / 3, 40 * EXPORT_SCALE);
        const ctx = outCanvas.getContext('2d');
        if (!ctx) {
          message.error({ content: '导出失败: 无法创建离屏画布', key: 'exportGraph' });
          return;
        }
        // 绘制图例（与页面图例一致）：常规至少 10px（主体字号 12px 的 10/12）；大图按最终画幅短边自适应放大，避免整图缩略查看时图例过小
        const legendBaseFont = Math.max(
          10 * EXPORT_SCALE,
          Math.min(outCanvas.width, outCanvas.height) * 0.016,
        );
        const legendScale = legendBaseFont / 12;
        ctx.save();
        ctx.scale(legendScale, legendScale);
        const legendItems: Array<{ label: string; draw: (x: number, cy: number) => void }> = [
          {
            label: '继承（子类 → 父类）',
            draw: (x, cy) => {
              ctx.beginPath();
              ctx.setLineDash([4, 3]);
              ctx.moveTo(x, cy);
              ctx.lineTo(x + 32, cy);
              ctx.strokeStyle = '#888';
              ctx.lineWidth = 1.5;
              ctx.stroke();
              ctx.setLineDash([]);
              ctx.beginPath();
              ctx.moveTo(x + 32, cy - 4);
              ctx.lineTo(x + 40, cy);
              ctx.lineTo(x + 32, cy + 4);
              ctx.closePath();
              ctx.fillStyle = '#888';
              ctx.fill();
            },
          },
          {
            label: '对象属性（定义域 → 值域）',
            draw: (x, cy) => {
              const segs: Array<[number, number, string]> = [[0, 11, '#1677ff'], [11, 22, '#722ed1'], [22, 32, '#fa8c16']];
              ctx.lineWidth = 1.5;
              segs.forEach(([x1, x2, color]) => {
                ctx.beginPath();
                ctx.moveTo(x + x1, cy);
                ctx.lineTo(x + x2, cy);
                ctx.strokeStyle = color;
                ctx.stroke();
              });
              ctx.beginPath();
              ctx.moveTo(x + 32, cy - 4);
              ctx.lineTo(x + 40, cy);
              ctx.lineTo(x + 32, cy + 4);
              ctx.closePath();
              ctx.fillStyle = '#fa8c16';
              ctx.fill();
            },
          },
          ...(showDataProps ? [{
            label: '数据属性（圆圈，射线连接）',
            draw: (x: number, cy: number) => {
              ctx.beginPath();
              ctx.setLineDash([4, 3]);
              ctx.moveTo(x, cy);
              ctx.lineTo(x + 24, cy);
              ctx.strokeStyle = '#8c8c8c';
              ctx.lineWidth = 1.5;
              ctx.stroke();
              ctx.setLineDash([]);
              ctx.beginPath();
              ctx.arc(x + 32, cy, 6, 0, Math.PI * 2);
              ctx.fillStyle = '#f6ffed';
              ctx.fill();
              ctx.strokeStyle = '#52c41a';
              ctx.lineWidth = 1;
              ctx.stroke();
            },
          }] : []),
          {
            label: '类（根类边框加粗）',
            draw: (x, cy) => {
              const rx = x; const ry = cy - 7; const w = 32; const h = 14; const r = 4;
              ctx.beginPath();
              ctx.moveTo(rx + r, ry);
              ctx.lineTo(rx + w - r, ry);
              ctx.arcTo(rx + w, ry, rx + w, ry + r, r);
              ctx.lineTo(rx + w, ry + h - r);
              ctx.arcTo(rx + w, ry + h, rx + w - r, ry + h, r);
              ctx.lineTo(rx + r, ry + h);
              ctx.arcTo(rx, ry + h, rx, ry + h - r, r);
              ctx.lineTo(rx, ry + r);
              ctx.arcTo(rx, ry, rx + r, ry, r);
              ctx.closePath();
              ctx.fillStyle = '#ffffff';
              ctx.fill();
              ctx.strokeStyle = '#1677ff';
              ctx.lineWidth = 1.5;
              ctx.stroke();
            },
          },
        ];
        const rowH = 22;
        const boxPadding = 10;
        const boxW = 230;
        const boxH = legendItems.length * rowH + boxPadding * 2 - 2;
        const legendBoxX = outCanvas.width / legendScale - boxW - 16;
        const legendBoxY = 16;
        // 图例底板（圆角矩形）
        ctx.beginPath();
        const br = 6;
        ctx.moveTo(legendBoxX + br, legendBoxY);
        ctx.lineTo(legendBoxX + boxW - br, legendBoxY);
        ctx.arcTo(legendBoxX + boxW, legendBoxY, legendBoxX + boxW, legendBoxY + br, br);
        ctx.lineTo(legendBoxX + boxW, legendBoxY + boxH - br);
        ctx.arcTo(legendBoxX + boxW, legendBoxY + boxH, legendBoxX + boxW - br, legendBoxY + boxH, br);
        ctx.lineTo(legendBoxX + br, legendBoxY + boxH);
        ctx.arcTo(legendBoxX, legendBoxY + boxH, legendBoxX, legendBoxY + boxH - br, br);
        ctx.lineTo(legendBoxX, legendBoxY + br);
        ctx.arcTo(legendBoxX, legendBoxY, legendBoxX + br, legendBoxY, br);
        ctx.closePath();
        ctx.fillStyle = 'rgba(255,255,255,0.95)';
        ctx.fill();
        ctx.strokeStyle = '#e0e0e0';
        ctx.lineWidth = 1;
        ctx.stroke();
        ctx.font = '12px Arial, sans-serif';
        ctx.textBaseline = 'middle';
        legendItems.forEach((item, i) => {
          const cy = legendBoxY + boxPadding + i * rowH + (rowH - 2) / 2;
          item.draw(legendBoxX + boxPadding, cy);
          ctx.fillStyle = '#595959';
          ctx.fillText(item.label, legendBoxX + boxPadding + 48, cy);
        });
        ctx.restore();
        const dataURL = outCanvas.toDataURL('image/jpeg', 0.98);
        const link = document.createElement('a');
        const safePart = (s: string) => s.replace(/[\\/:*?"<>|]/g, '_').trim();
        const fileBase = [ontologyName, ontologyVersion].filter(Boolean).map((s) => safePart(String(s))).join('-');
        link.download = fileBase ? `${fileBase}-本体视图.jpg` : `ontology-relation-view-${ontologyId}.jpg`;
        link.href = dataURL;
        link.click();
        message.success({ content: '导出成功', key: 'exportGraph' });
      } finally {
        await prep.restore();
      }
    } catch (e: any) {
      message.error({ content: '导出失败: ' + (e?.message || '未知错误'), key: 'exportGraph' });
    }
  }, [ontologyId, ontologyName, ontologyVersion, showDataProps]);

  // ---- 可选择的类列表（用于创建关系表单） ----
  // 把对象属性的 domain/range IRI 解析成类名称（优先类 label，取不到再退回 IRI 本地名）
  const classNameOf = (ref: string | null | undefined): string => {
    if (!ref) return '';
    const found = graphClasses.find((c: any) =>
      c.iri === ref || c.id === ref || c.label === ref || (c.iri && shortIri(c.iri) === shortIri(ref)));
    return found?.label || shortIri(ref);
  };

  // 当前选中类的关联规则（与「对象类型」页同口径：involvedClasses / SWRL 文本 / 中文 label）
  const selectedClassRules: BusinessRule[] = (() => {
    if (!selectedNode?.iri) return [];
    const shortName = shortIri(selectedNode.iri);
    const label = selectedNode.label || '';
    return (rules || []).filter((r: BusinessRule) => {
      if (parseInvolvedShortNames(r.involvedClasses).some((n) => n === shortName)) return true;
      if (r.swrlRule && r.swrlRule.includes(shortName)) return true;
      if (label.length >= 2) {
        const haystack = [r.name, r.description, r.swrlRule].filter(Boolean).join(' ');
        if (haystack.includes(label)) return true;
      }
      return false;
    });
  })();

  // 当前选中类的数据属性与出向对象属性（与 Schema 浏览详情口径一致）
  const selectedClassDataProps: any[] = (() => {
    const raw = selectedNode?.propertiesJson;
    if (!raw) return [];
    try {
      const parsed = typeof raw === 'string' ? JSON.parse(raw) : raw;
      return Array.isArray(parsed) ? parsed : [];
    } catch {
      return [];
    }
  })();

  const outgoingObjectProps: any[] = (() => {
    if (!selectedNode?.iri && !selectedNode?.label) return [];
    const matches = (ref: any) => {
      if (!ref) return false;
      return ref === selectedNode.iri || ref === selectedNode.id || ref === selectedNode.label
        || (selectedNode.iri && shortIri(ref) === shortIri(selectedNode.iri));
    };
    return graphProperties.filter((p: any) => matches(p.sourceType || p.domain));
  })();

  const { ruleBody, ruleHead, ruleOther, ruleDegraded } = (() => {
    const shortName = selectedNode?.iri ? shortIri(selectedNode.iri) : '';
    const body: BusinessRule[] = [];
    const head: BusinessRule[] = [];
    const other: BusinessRule[] = [];
    const degraded: BusinessRule[] = [];
    selectedClassRules.forEach((r) => {
      const parts = (r.swrlRule || '').split('->');
      if (parts.length > 1) {
        const inBody = parts[0]?.includes(shortName) ?? false;
        const inHead = parts[1]?.includes(shortName) ?? false;
        if (inBody) body.push(r);
        if (inHead) head.push(r);
        if (!inBody && !inHead) other.push(r);
      } else {
        degraded.push(r);
      }
    });
    return { ruleBody: body, ruleHead: head, ruleOther: other, ruleDegraded: degraded };
  })();

  const classOptions = graphClasses.map((c: any) => ({
    label: c.label || c.iri?.split('/').pop() || c.iri,
    value: c.iri || c.label,
  }));

  // ---- 渲染 ----
  return (
    <div style={{ padding: '0 24px 24px' }}>
      {/* 标题栏 */}
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 12, flexWrap: 'wrap', gap: 8 }}>
        <Title level={4} style={{ margin: 0 }}>本体视图</Title>
        <Space wrap>
          <Button icon={<RedoOutlined />} onClick={loadData} loading={loading}>刷新数据</Button>
          <Space size={4}>
            <Switch
              size="small"
              checked={showDataProps}
              onChange={(checked) => {
                setShowDataProps(checked);
                // 关闭后数据属性圆圈不再绘制，同步收起右侧属性详情
                if (!checked) setSelectedDataProp(null);
              }}
            />
            <Text style={{ fontSize: 12 }}>显示数据属性</Text>
          </Space>
          <Button icon={<PlusOutlined />} type="primary" onClick={handleAddClass}>添加对象类</Button>
          <Button icon={<PlusOutlined />} onClick={handleAddLink}>添加关系</Button>
          <Button icon={<DownloadOutlined />} onClick={handleExportGraph} disabled={graphClasses.length === 0}>导出视图</Button>
          <Button
            icon={isFullscreen ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
            onClick={handleToggleFullscreen}
            disabled={graphClasses.length === 0}
          >
            {isFullscreen ? '退出全屏' : '全屏展示'}
          </Button>
        </Space>
      </div>

      {/* 全局搜索框：搜索对象类、对象关系、数据属性、规则 */}
      <div style={{ marginBottom: 12 }}>
        <AutoComplete
          value={searchText}
          onChange={setSearchText}
          onSelect={handleSearchSelect}
          options={searchOptions}
          filterOption={false}
          style={{ width: 520, maxWidth: '100%' }}
          popupMatchSelectWidth={560}
          notFoundContent={searchText.trim() ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="无匹配结果" /> : null}
        >
          <Input prefix={<SearchOutlined />} placeholder="搜索对象类、对象关系、数据属性、规则..." allowClear />
        </AutoComplete>
      </div>

      <Spin spinning={loading}>
        {graphClasses.length === 0 && graphProperties.length === 0 ? (
          <Empty description="暂无数据，请先添加对象类和关系" image={Empty.PRESENTED_IMAGE_SIMPLE}>
            <Space>
              <Button type="primary" icon={<PlusOutlined />} onClick={handleAddClass}>添加对象类</Button>
              <Button icon={<PlusOutlined />} onClick={handleAddLink}>添加关系</Button>
            </Space>
          </Empty>
        ) : (
          <div ref={graphFullscreenWrapRef} style={{ display: 'flex', gap: 16, background: isFullscreen ? '#fafafa' : 'transparent', padding: isFullscreen ? 16 : 0, height: isFullscreen ? '100vh' : 'auto' }}>
            {/* 图谱画布区域 */}
            <div style={{ flex: selectedNode || selectedEdge || selectedDataProp ? (isFullscreen ? 1 : '0 0 66%') : 1, minWidth: 0, display: 'flex', flexDirection: 'column' }}>
              <div style={{ position: 'relative', flex: 1 }}>
                {/* 图例：与「本体知识库 → Schema 浏览」保持一致 */}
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
                  {showDataProps && (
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
                  <Button size="small" onClick={handleZoomReset}>重置</Button>
                </div>
                {/* 连线模式提示条 */}
                {edgeCreating && contextMenuNode && (
                  <div style={{
                    position: 'absolute', top: 8, left: '50%', transform: 'translateX(-50%)',
                    zIndex: 100, background: '#1677ff', color: '#fff',
                    padding: '6px 16px', borderRadius: 4, fontSize: 13,
                    display: 'flex', alignItems: 'center', gap: 8,
                    boxShadow: '0 2px 6px rgba(22,119,255,0.3)',
                  }}>
                    <LinkOutlined />
                    <span>连线模式：请点击目标节点以创建关系</span>
                    <Button size="small" type="text" style={{ color: '#fff', marginLeft: 8 }}
                      onClick={() => {
                        if (graphInstRef.current && contextMenuNode?.id) {
                          try { graphInstRef.current.setElementState(contextMenuNode.id, 'selected', false); } catch {}
                        }
                        setEdgeCreating(false);
                        setContextMenuNode(null);
                      }}>
                      取消
                    </Button>
                  </div>
                )}
                {/* 画布容器 */}
                <div style={{
                  width: '100%', height: isFullscreen ? 'calc(100vh - 32px)' : 600, border: '1px solid #f0f0f0',
                  borderRadius: 8, background: '#fafafa', overflow: 'hidden',
                }}>
                  <div ref={graphRef} style={{ width: '100%', height: '100%' }} />
                </div>
              </div>
              {/* 提示（全屏时隐藏，避免占用画布高度导致布局错位） */}
              {!isFullscreen && (
                <div style={{ marginTop: 8 }}>
                  <Text type="secondary" style={{ fontSize: 11 }}>
                    💡 右键节点新建关系 | 双击节点/边进行编辑 | 拖拽节点调整位置 | 滚轮缩放 | 空白处拖拽平移
                  </Text>
                </div>
              )}
            </div>

            {/* 详情面板 */}
            {(selectedNode || selectedEdge || selectedDataProp) && (
              <div style={{ flex: '0 0 380px', maxHeight: isFullscreen ? 'calc(100vh - 32px)' : 600, overflow: 'auto' }}>
                {undoStackRef.current.length > 0 && (
                  <div style={{ marginBottom: 8, display: 'flex', gap: 6, alignItems: 'center' }}>
                    <Button size="small" icon={<EditOutlined />} onClick={handleUndoLast}>撤销 ({undoStackRef.current.length})</Button>
                    {redoStackRef.current.length > 0 && (
                      <Button size="small" onClick={handleRedoLast}>恢复 ({redoStackRef.current.length})</Button>
                    )}
                  </div>
                )}
                {/* 数据属性圆圈详情 */}
                {selectedDataProp && (() => {
                  const prop = selectedDataProp.prop || {};
                  const owner = selectedDataProp.owner;
                  const label = prop.label || shortIri(prop.iri) || '未命名';
                  return (
                    <Card
                      size="small"
                      title={
                        <Space>
                          <Tag color="cyan">数据属性</Tag>
                          <span>{label}</span>
                        </Space>
                      }
                      extra={
                        <Space>
                          <Button size="small" type="link" icon={<EditOutlined />}
                            onClick={() => handleEditDataProperty(prop)}>编辑</Button>
                          <Popconfirm
                            title={`确认删除数据属性「${label}」？`}
                            getPopupContainer={modalGetContainer}
                            onConfirm={() => handleDeleteDataProperty(prop)}
                            okText="删除"
                            cancelText="取消"
                          >
                            <Button size="small" type="link" danger icon={<DeleteOutlined />}>删除</Button>
                          </Popconfirm>
                        </Space>
                      }
                    >
                      <Descriptions size="small" column={1}>
                        <Descriptions.Item label="所属类">
                          {owner?.label || shortIri(owner?.iri) || '-'}
                        </Descriptions.Item>
                        <Descriptions.Item label="IRI">
                          {prop.iri ? (
                            <Tooltip title={prop.iri}>
                              <Text copyable style={{ fontSize: 12, maxWidth: 200, display: 'inline-block', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                                {prop.iri}
                              </Text>
                            </Tooltip>
                          ) : '-'}
                        </Descriptions.Item>
                        <Descriptions.Item label="数据类型">
                          <Tag color="blue">{shortDataType(prop.range)}</Tag>
                        </Descriptions.Item>
                        {prop.description && (
                          <Descriptions.Item label="描述">{prop.description}</Descriptions.Item>
                        )}
                        <Descriptions.Item label="多值">
                          {prop.isMultiValued ? '是' : '否'}
                        </Descriptions.Item>
                      </Descriptions>
                    </Card>
                  );
                })()}
                {!selectedDataProp && selectedNode && (<>
                  <Card size="small"
                    title={<span>类详情 - {selectedNode.label || shortIri(selectedNode.iri) || '未命名类'}</span>}
                    extra={
                      <Space>
                        <Button size="small" type="link" icon={<EditOutlined />}
                          onClick={() => {
                            classForm.setFieldsValue({
                              iri: selectedNode.iri || '',
                              label: selectedNode.label || '',
                              parentIri: selectedNode.parentIri || '',
                              description: selectedNode.description || '',
                            });
                            setEditClassModalVisible(true);
                          }}>编辑</Button>
                        <Popconfirm title="确认删除该类？关联的关系也将被删除" onConfirm={handleDeleteClass} okText="删除" cancelText="取消" getPopupContainer={modalGetContainer}>
                          <Button size="small" type="link" danger icon={<DeleteOutlined />}>删除</Button>
                        </Popconfirm>
                      </Space>
                    }>
                    <Descriptions size="small" column={1} bordered>
                      <Descriptions.Item label="类名">
                        {selectedNode.label || shortIri(selectedNode.iri) || '-'}
                      </Descriptions.Item>
                      <Descriptions.Item label="IRI">
                        {selectedNode.iri ? (
                          <Text copyable style={{ fontSize: 11, wordBreak: 'break-all' }}>
                            {selectedNode.iri}
                          </Text>
                        ) : '-'}
                      </Descriptions.Item>
                      <Descriptions.Item label="父类">
                        {selectedNode.parentIri
                          ? <Text style={{ fontSize: 12 }}>{classNameOf(selectedNode.parentIri)}</Text>
                          : <Text type="secondary">无（根类）</Text>}
                      </Descriptions.Item>
                      <Descriptions.Item label="描述">{selectedNode.description || '-'}</Descriptions.Item>
                      <Descriptions.Item label="属性数">
                        <Space size={8}>
                          <Tag color="green">对象 {outgoingObjectProps.length}</Tag>
                          <Tag color="cyan">数据 {selectedClassDataProps.length}</Tag>
                        </Space>
                      </Descriptions.Item>
                    </Descriptions>
                  </Card>
                  {/* 对象属性（出向，与 Schema 浏览详情口径一致） */}
                  <Card
                    size="small"
                    title={
                      <Space>
                        <LinkOutlined />
                        <span>对象属性 ({outgoingObjectProps.length})</span>
                      </Space>
                    }
                  >
                    {outgoingObjectProps.length === 0 ? (
                      <Empty description="无对象属性" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ margin: '8px 0' }} />
                    ) : (
                      <div style={{ maxHeight: 280, overflow: 'auto' }}>
                        {outgoingObjectProps.map((p: any, idx: number) => {
                          const targetLabel = p.targetType || p.range || '';
                          return (
                            <div
                              key={p.id || p.iri || idx}
                              style={{
                                padding: '8px 0',
                                borderBottom: idx < outgoingObjectProps.length - 1 ? '1px solid #f0f0f0' : 'none',
                              }}
                            >
                              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 8 }}>
                                <div style={{ flex: 1, minWidth: 0 }}>
                                  <div style={{ fontWeight: 500, fontSize: 13, marginBottom: 2 }}>
                                    <Tooltip title={p.iri}>
                                      <span>{p.label || shortIri(p.iri) || '未命名'}</span>
                                    </Tooltip>
                                    {targetLabel && (
                                      <Tag color="green" style={{ marginLeft: 6, fontSize: 10 }}>
                                        {classNameOf(targetLabel)}
                                      </Tag>
                                    )}
                                  </div>
                                  {p.description && (
                                    <div style={{ fontSize: 11, color: '#999' }}>{p.description}</div>
                                  )}
                                </div>
                                <Space size={4} style={{ flexShrink: 0 }}>
                                  <Button
                                    size="small"
                                    type="link"
                                    icon={<EditOutlined />}
                                    onClick={() => {
                                      setSelectedEdge(p);
                                      editEdgeForm.setFieldsValue({
                                        label: p.label || '',
                                        iri: p.iri || '',
                                        sourceType: p.sourceType || p.domain || '',
                                        targetType: p.targetType || p.range || '',
                                        description: p.description || '',
                                      });
                                      setEditLinkModalVisible(true);
                                    }}
                                  />
                                  <Popconfirm
                                    title={`确认删除对象属性「${p.label || shortIri(p.iri) || '未命名'}」？`}
                                    getPopupContainer={modalGetContainer}
                                    onConfirm={() => {
                                      const backup = { ...p };
                                      deleteLinkType(ontologyId, p.id).then(() => {
                                        message.success('对象属性已删除');
                                        refreshAfterChange();
                                        if (selectedEdge?.id === p.id) setSelectedEdge(null);
                                        pushUndo(`删除「${backup.label || shortIri(backup.iri) || '未命名'}」`, async () => {
                                          await createLinkType(ontologyId, { iri: backup.iri, label: backup.label || '', sourceType: backup.sourceType || backup.domain || '', targetType: backup.targetType || backup.range || '', description: backup.description || '' });
                                          await loadData();
                                        }, async () => {
                                          await deleteLinkType(ontologyId, p.id);
                                          await loadData();
                                        });
                                      }).catch((e: any) => message.error('删除失败: ' + (e?.message || '未知错误')));
                                    }}
                                    okText="删除"
                                    cancelText="取消"
                                  >
                                    <Button size="small" type="link" danger icon={<DeleteOutlined />} />
                                  </Popconfirm>
                                </Space>
                              </div>
                            </div>
                          );
                        })}
                      </div>
                    )}
                  </Card>
                  {/* 数据属性（与 Schema 浏览详情一致：只展示属性名与数据类型） */}
                  <Card
                    size="small"
                    title={<span>数据属性 ({selectedClassDataProps.length})</span>}
                    extra={
                      <Button size="small" type="primary" icon={<PlusOutlined />} onClick={handleAddDataProperty}>
                        添加
                      </Button>
                    }
                  >
                    {selectedClassDataProps.length === 0 ? (
                      <Empty
                        image={Empty.PRESENTED_IMAGE_SIMPLE}
                        description="无数据属性"
                        style={{ margin: '8px 0' }}
                      >
                        <Button size="small" type="primary" icon={<PlusOutlined />} onClick={handleAddDataProperty}>
                          添加数据属性
                        </Button>
                      </Empty>
                    ) : (
                      <div style={{ maxHeight: 360, overflow: 'auto' }}>
                        {selectedClassDataProps.map((prop: any, idx: number) => (
                          <div
                            key={prop.iri || idx}
                            style={{
                              padding: '8px 0',
                              borderBottom: idx < selectedClassDataProps.length - 1 ? '1px solid #f0f0f0' : 'none',
                            }}
                          >
                            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 8 }}>
                              <div style={{ flex: 1, minWidth: 0 }}>
                                <div style={{ fontWeight: 500, fontSize: 13, marginBottom: 2 }}>
                                  <Tooltip title={prop.iri}>
                                    <span>{prop.label || shortIri(prop.iri) || '未命名'}</span>
                                  </Tooltip>
                                  <Tag color="blue" style={{ marginLeft: 6, fontSize: 10 }}>
                                    {shortDataType(prop.range)}
                                  </Tag>
                                </div>
                                {prop.description && (
                                  <div style={{ fontSize: 11, color: '#999' }}>{prop.description}</div>
                                )}
                              </div>
                              <Space size={4} style={{ flexShrink: 0 }}>
                                <Button
                                  size="small"
                                  type="link"
                                  icon={<EditOutlined />}
                                  onClick={() => handleEditDataProperty(prop)}
                                />
                                <Popconfirm
                                  title={`确认删除数据属性「${prop.label || shortIri(prop.iri) || '未命名'}」？`}
                                  getPopupContainer={modalGetContainer}
                                  onConfirm={() => handleDeleteDataProperty(prop)}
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
                  {/* 关联规则：与「对象类型」页右侧详情同口径（involvedClasses / SWRL 文本 / 中文 label） */}
                  <Card
                    size="small"
                    title={
                      <Space>
                        <span>关联规则</span>
                        <Tag style={{ marginLeft: 4 }}>{selectedClassRules.length}</Tag>
                      </Space>
                    }
                  >
                    {selectedClassRules.length === 0 ? (
                      <Empty description="暂无关联规则" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ margin: '8px 0' }} />
                    ) : (
                      <div style={{ maxHeight: 360, overflow: 'auto' }}>
                        {[
                          { key: 'body', label: '作为输入', list: ruleBody },
                          { key: 'head', label: '作为输出', list: ruleHead },
                          { key: 'other', label: '其他关联', list: ruleOther },
                          { key: 'degraded', label: '降级规则（SWRL 无法表达）', list: ruleDegraded },
                        ].filter((group) => group.list.length > 0).map((group) => (
                          <div key={group.key} style={{ marginBottom: 10 }}>
                            <Text type="secondary" style={{ fontSize: 12 }}>
                              {group.label} ({group.list.length})
                            </Text>
                            {group.list.map((r: BusinessRule) => (
                              <div key={r.id || r.name} style={{ padding: '6px 0', borderBottom: '1px solid #f5f5f5' }}>
                                <div style={{ display: 'flex', justifyContent: 'space-between', gap: 8, alignItems: 'center' }}>
                                  <Text strong style={{ fontSize: 12 }} ellipsis={{ tooltip: r.name }}>
                                    {r.name || '未命名'}
                                  </Text>
                                  <Tag color={r.status === 'active' ? 'green' : 'default'} style={{ fontSize: 10, margin: 0 }}>
                                    {r.status || '-'}
                                  </Tag>
                                </div>
                                <Tooltip title={r.swrlRule || r.description || ''}>
                                  <div style={{ fontSize: 11, color: '#888', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                                    {(r.swrlRule || r.description || '').slice(0, 100) || '-'}
                                  </div>
                                </Tooltip>
                              </div>
                            ))}
                          </div>
                        ))}
                      </div>
                    )}
                  </Card>
                </>)}
                {selectedEdge && (
                  <Card size="small"
                    title={
                      <Space>
                        <LinkOutlined />
                        <span>{selectedEdge.label || '未命名关系'}</span>
                        <span style={{ fontSize: 12, color: '#888' }}>对象属性</span>
                      </Space>
                    }
                    extra={
                      <Space>
                        <Button size="small" type="link" icon={<EditOutlined />}
                          onClick={() => {
                            editEdgeForm.setFieldsValue({
                              label: selectedEdge.label || '', iri: selectedEdge.iri || '',
                              sourceType: selectedEdge.sourceType || selectedEdge.domain || '',
                              targetType: selectedEdge.targetType || selectedEdge.range || '',
                              description: selectedEdge.description || '',
                            });
                            setEditLinkModalVisible(true);
                          }}>编辑</Button>
                        <Popconfirm title="确认删除该关系？" onConfirm={handleDeleteEdge} okText="删除" cancelText="取消" getPopupContainer={modalGetContainer}>
                          <Button size="small" type="link" danger icon={<DeleteOutlined />}>删除</Button>
                        </Popconfirm>
                      </Space>
                    }>
                    <Descriptions size="small" column={1}>
                      <Descriptions.Item label="IRI">
                        <Tooltip title={selectedEdge.iri}>
                          <Text copyable style={{ fontSize: 12, maxWidth: 200, display: 'inline-block', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                            {selectedEdge.iri}
                          </Text>
                        </Tooltip>
                      </Descriptions.Item>
                      <Descriptions.Item label="名称">{selectedEdge.label || '-'}</Descriptions.Item>
                      <Descriptions.Item label="定义域 (Domain)">
                        <Tooltip title={selectedEdge.sourceType || selectedEdge.domain}>
                          {selectedEdge.sourceType || selectedEdge.domain || '-'}
                        </Tooltip>
                      </Descriptions.Item>
                      <Descriptions.Item label="值域 (Range)">
                        <Tooltip title={selectedEdge.targetType || selectedEdge.range}>
                          {selectedEdge.targetType || selectedEdge.range || '-'}
                        </Tooltip>
                      </Descriptions.Item>
                      <Descriptions.Item label="描述">{selectedEdge.description || '-'}</Descriptions.Item>
                    </Descriptions>
                  </Card>
                )}
              </div>
            )}
          </div>
        )}
      </Spin>

      {/* ---- 模态框 ---- */}

      {/* 添加类 */}
      <Modal title="添加对象类" open={addClassModalVisible} getContainer={modalGetContainer} onOk={handleSaveAddClass}
        onCancel={() => setAddClassModalVisible(false)} confirmLoading={saving} okText="创建" cancelText="取消">
        <Form form={classForm} layout="vertical">
          <Form.Item name="iri" label="类 IRI" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="http://ontomind.org/ontology#ClassName" />
          </Form.Item>
          <Form.Item name="label" label="中文标签" rules={[{ required: true, message: '请输入中文标签' }]}>
            <Input placeholder="如：订单" />
          </Form.Item>
          <Form.Item name="parentIri" label="父类 IRI（可选）">
            <Select placeholder="选择父类（可选）" allowClear showSearch optionFilterProp="label"
              options={classOptions} />
          </Form.Item>
          <Form.Item name="description" label="备注描述">
            <Input.TextArea rows={2} placeholder="描述该类的业务含义..." />
          </Form.Item>
        </Form>
      </Modal>

      {/* 编辑类 */}
      <Modal title="编辑类" open={editClassModalVisible} getContainer={modalGetContainer} onOk={handleSaveEditClass}
        onCancel={() => setEditClassModalVisible(false)} confirmLoading={saving} okText="保存" cancelText="取消">
        <Form form={classForm} layout="vertical">
          <Form.Item name="iri" label="类 IRI">
            <Input />
          </Form.Item>
          <Form.Item name="label" label="中文标签" rules={[{ required: true, message: '请输入中文标签' }]}>
            <Input placeholder="如：订单" />
          </Form.Item>
          <Form.Item name="parentIri" label="父类 IRI（可选）">
            <Select placeholder="选择父类（可选）" allowClear showSearch optionFilterProp="label"
              options={classOptions.filter(o => o.value !== selectedNode?.iri)} />
          </Form.Item>
          <Form.Item name="description" label="备注描述">
            <Input.TextArea rows={2} placeholder="描述该类的业务含义..." />
          </Form.Item>
        </Form>
      </Modal>

      {/* 添加关系（手动弹窗） */}
      <Modal title="添加关系（对象属性）" open={addLinkModalVisible} getContainer={modalGetContainer} onOk={handleSaveAddLink}
        onCancel={() => setAddLinkModalVisible(false)} confirmLoading={saving} okText="创建" cancelText="取消"
        width={560}>
        <Form form={linkForm} layout="vertical">
          <Form.Item name="iri" label="关系 IRI" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="http://ontomind.org/ontology#hasRelation" />
          </Form.Item>
          <Form.Item name="label" label="中文标签" rules={[{ required: true, message: '请输入中文标签' }]}>
            <Input placeholder="如：拥有订单" />
          </Form.Item>
          <Form.Item name="sourceType" label="定义域 Domain（源类）" rules={[{ required: true, message: '请选择源类' }]}>
            <Select placeholder="选择源类" showSearch optionFilterProp="label" options={classOptions} />
          </Form.Item>
          <Form.Item name="targetType" label="值域 Range（目标类）" rules={[{ required: true, message: '请选择目标类' }]}>
            <Select placeholder="选择目标类" showSearch optionFilterProp="label" options={classOptions} />
          </Form.Item>
          <Form.Item name="description" label="备注描述">
            <Input.TextArea rows={2} placeholder="描述该关系的业务含义..." />
          </Form.Item>
        </Form>
      </Modal>

      {/* 编辑关系（双击边弹窗） */}
      <Modal title="编辑关系" open={editLinkModalVisible} getContainer={modalGetContainer} onOk={handleSaveEditEdge}
        onCancel={() => setEditLinkModalVisible(false)} confirmLoading={saving} okText="保存" cancelText="取消"
        width={560}>
        <Form form={editEdgeForm} layout="vertical">
          <Form.Item name="iri" label="关系 IRI">
            <Input />
          </Form.Item>
          <Form.Item name="label" label="中文标签" rules={[{ required: true, message: '请输入中文标签' }]}>
            <Input placeholder="如：拥有订单" />
          </Form.Item>
          <Form.Item name="sourceType" label="定义域 Domain（源类）" rules={[{ required: true, message: '请选择源类' }]}>
            <Select placeholder="选择源类" showSearch optionFilterProp="label" options={classOptions} />
          </Form.Item>
          <Form.Item name="targetType" label="值域 Range（目标类）" rules={[{ required: true, message: '请选择目标类' }]}>
            <Select placeholder="选择目标类" showSearch optionFilterProp="label" options={classOptions} />
          </Form.Item>
          <Form.Item name="description" label="备注描述">
            <Input.TextArea rows={2} placeholder="描述该关系的业务含义..." />
          </Form.Item>
        </Form>
      </Modal>

      {/* 从画布连线创建关系 */}
      <Modal title="创建新关系" open={createEdgeModalVisible} getContainer={modalGetContainer} onOk={handleSaveCreateEdge}
        onCancel={() => { setCreateEdgeModalVisible(false); setEdgeDraft(null); }}
        confirmLoading={saving} okText="创建" cancelText="取消" width={560}>
        {edgeDraft && (
          <div style={{ marginBottom: 16, padding: '8px 12px', background: '#f5f5f5', borderRadius: 6 }}>
            <Text type="secondary" style={{ fontSize: 12 }}>
              源节点: <Text strong>{edgeDraft.sourceId}</Text> → 目标节点: <Text strong>{edgeDraft.targetId}</Text>
            </Text>
          </div>
        )}
        <Form form={createEdgeForm} layout="vertical">
          <Form.Item name="iri" label="关系 IRI" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="http://ontomind.org/ontology#hasRelation" />
          </Form.Item>
          <Form.Item name="label" label="中文标签" rules={[{ required: true, message: '请输入中文标签' }]}>
            <Input placeholder="如：拥有" />
          </Form.Item>
          <Form.Item name="description" label="备注描述">
            <Input.TextArea rows={2} placeholder="描述该关系的业务含义..." />
          </Form.Item>
        </Form>
      </Modal>

      {/* 添加数据属性 */}
      <Modal
        title="添加数据属性（DatatypeProperty）"
        open={addDataPropModalVisible}
        getContainer={modalGetContainer}
        onOk={handleSaveAddDataProperty}
        onCancel={() => setAddDataPropModalVisible(false)}
        confirmLoading={saving}
        okText="创建"
        cancelText="取消"
      >
        <Form form={dataPropForm} layout="vertical">
          <Form.Item name="iri" label="属性 IRI" rules={[{ required: true, message: '请输入 IRI' }]}>
            <Input placeholder="http://ontomind.org/ontology#hasName" />
          </Form.Item>
          <Form.Item name="label" label="中文标签" rules={[{ required: true, message: '请输入中文标签' }]}>
            <Input placeholder="如：拥有名称" />
          </Form.Item>
          <Form.Item name="range" label="数据类型 Range">
            <Select
              placeholder="选择数据类型"
              allowClear
              options={DATA_TYPE_OPTIONS}
            />
          </Form.Item>
          <Form.Item name="description" label="备注描述">
            <Input.TextArea rows={2} placeholder="描述该数据属性的业务含义..." />
          </Form.Item>
        </Form>
      </Modal>

      {/* 编辑数据属性 */}
      <Modal
        title="编辑数据属性（DatatypeProperty）"
        open={editDataPropModalVisible}
        getContainer={modalGetContainer}
        onOk={handleSaveEditDataProperty}
        onCancel={() => {
          setEditDataPropModalVisible(false);
          setEditingDataProp(null);
        }}
        confirmLoading={saving}
        okText="保存"
        cancelText="取消"
      >
        <Form form={editDataPropForm} layout="vertical">
          <Form.Item name="iri" label="属性 IRI">
            <Input />
          </Form.Item>
          <Form.Item name="label" label="中文标签" rules={[{ required: true, message: '请输入中文标签' }]}>
            <Input placeholder="如：拥有名称" />
          </Form.Item>
          <Form.Item name="range" label="数据类型 Range">
            <Select
              placeholder="选择数据类型"
              allowClear
              options={DATA_TYPE_OPTIONS}
            />
          </Form.Item>
          <Form.Item name="description" label="备注描述">
            <Input.TextArea rows={2} placeholder="描述该数据属性的业务含义..." />
          </Form.Item>
        </Form>
      </Modal>

      {/* 规则详情（搜索命中规则后弹出） */}
      <Modal
        title="规则详情"
        open={!!ruleDetail}
        onCancel={() => setRuleDetail(null)}
        footer={null}
        width={640}
        getContainer={modalGetContainer}
      >
        {ruleDetail && (
          <Descriptions size="small" column={1} bordered>
            <Descriptions.Item label="名称">{ruleDetail.name || '-'}</Descriptions.Item>
            <Descriptions.Item label="类型">
              <Tag color="geekblue">{String(ruleDetail.type || 'swrl').toUpperCase()}</Tag>
            </Descriptions.Item>
            <Descriptions.Item label="优先级">
              <Tag color={ruleDetail.priority === 'critical' ? 'red' : ruleDetail.priority === 'high' ? 'orange' : ruleDetail.priority === 'medium' ? 'blue' : 'default'}>
                {ruleDetail.priority || '-'}
              </Tag>
            </Descriptions.Item>
            <Descriptions.Item label="状态">{ruleDetail.status || '-'}</Descriptions.Item>
            <Descriptions.Item label="描述">{ruleDetail.description || '-'}</Descriptions.Item>
            {ruleDetail.involvedClasses && (
              <Descriptions.Item label="涉及类">{ruleDetail.involvedClasses}</Descriptions.Item>
            )}
            {ruleDetail.swrlRule && (
              <Descriptions.Item label="SWRL 规则">
                <pre style={{ margin: 0, whiteSpace: 'pre-wrap', wordBreak: 'break-all', fontSize: 12 }}>{ruleDetail.swrlRule}</pre>
              </Descriptions.Item>
            )}
            {ruleDetail.conditionJson && (
              <Descriptions.Item label="条件">{ruleDetail.conditionJson}</Descriptions.Item>
            )}
            {ruleDetail.actionJson && (
              <Descriptions.Item label="动作">{ruleDetail.actionJson}</Descriptions.Item>
            )}
          </Descriptions>
        )}
      </Modal>
    </div>
  );
};

export default LinkTypesGraphView;
