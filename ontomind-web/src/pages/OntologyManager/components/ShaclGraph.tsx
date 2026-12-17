/**
 * ShaclGraph — SHACL 约束关系图（UML 类图）
 *
 * 把「类 → 属性 → 约束」的图结构渲染成 UML 类图：每个 NodeShape 一个类盒子
 * （类名 + 属性行 + 约束标签），sh:class 引用与 rdfs:subClassOf 继承画成边。
 * 只读渲染，无编辑能力。中文标签优先取本体词汇表（rdfs:label），缺省回退短 IRI。
 */
import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Button, Empty, Space, Spin, message, Typography } from 'antd';
import {
  ReloadOutlined, ZoomInOutlined, ZoomOutOutlined, FullscreenOutlined, FullscreenExitOutlined,
} from '@ant-design/icons';
import { explainShaclGraph, type ShaclGraphClass, type ShaclGraphProperty } from '@/api/shacl';
import { getObjectTypes, getSwrlVocabulary } from '@/api/ontology';

const { Text } = Typography;

const NODE_COLORS = [
  '#1677ff', '#722ed1', '#13c2c2', '#eb2f96', '#fa8c16',
  '#52c41a', '#2f54eb', '#faad14', '#f5222d', '#1d39c4',
];

/** xsd 类型 → 中文 */
const DATATYPE_LABELS: Record<string, string> = {
  'xsd:string': '字符串',
  'xsd:integer': '整数',
  'xsd:int': '整数',
  'xsd:long': '长整数',
  'xsd:short': '短整数',
  'xsd:byte': '字节',
  'xsd:decimal': '小数',
  'xsd:double': '双精度小数',
  'xsd:float': '浮点数',
  'xsd:boolean': '布尔',
  'xsd:date': '日期',
  'xsd:dateTime': '日期时间',
  'xsd:time': '时间',
  'xsd:anyURI': 'URI',
};

/** sh:nodeKind → 中文 */
const NODE_KIND_LABELS: Record<string, string> = {
  'sh:IRI': 'IRI',
  'sh:Literal': '字面量',
  'sh:BlankNode': '空白节点',
  'sh:BlankNodeOrIRI': '空白节点或 IRI',
  'sh:BlankNodeOrLiteral': '空白节点或字面量',
  'sh:IRIOrLiteral': 'IRI 或字面量',
};

/** 从紧凑/完整 IRI 提取本地名（去掉前缀、尖括号、命名空间） */
const localName = (iri?: string | null): string => {
  if (!iri) return '';
  let s = iri.replace(/^<\s*|\s*>$/g, '').trim();
  s = s.replace(/^[^:]*:/, ''); // 去掉 ":" 前缀形式（:Person / prop:age / sh:IRI / xsd:string）
  const idx = Math.max(s.lastIndexOf('#'), s.lastIndexOf('/'));
  return idx >= 0 ? s.slice(idx + 1) : s;
};

interface ShaclGraphProps {
  ontologyId: string;
  shapesTtl: string;
  /** 变化时强制重新拉取并渲染（由父组件在形状加载/保存后自增） */
  refreshKey?: number;
}

interface Vocab {
  classes: any[];
  objectProperties: any[];
  dataProperties: any[];
}

/** 销毁 G6 实例并清理副作用 */
const disposeGraph = (graph: any) => {
  if (!graph) return;
  if (graph.__resizeObserver) graph.__resizeObserver.disconnect();
  try { graph.destroy(); } catch { /* ignore */ }
};

const ShaclGraph: React.FC<ShaclGraphProps> = ({ ontologyId, shapesTtl, refreshKey = 0 }) => {
  const graphRef = useRef<HTMLDivElement>(null);
  const fullscreenWrapRef = useRef<HTMLDivElement>(null);
  const graphInstRef = useRef<any>(null);
  const renderGenRef = useRef(0);

  const [loading, setLoading] = useState(false);
  const [empty, setEmpty] = useState(false);
  const [graphData, setGraphData] = useState<ShaclGraphClass[]>([]);
  const [vocab, setVocab] = useState<Vocab>({ classes: [], objectProperties: [], dataProperties: [] });
  const [isFullscreen, setIsFullscreen] = useState(false);

  // 用 ref 保存最新 shapesTtl，供「刷新」读取，避免每次编辑都重新拉取
  const shapesTtlRef = useRef(shapesTtl);
  shapesTtlRef.current = shapesTtl;

  // ---- 标签解析（依赖 vocab 状态）----
  const classLabel = useCallback((iri?: string | null): string => {
    if (!iri) return '';
    const ln = localName(iri);
    const found = vocab.classes.find(
      (c: any) => localName(c.iri) === ln || c.label === ln || c.iri === iri,
    );
    return found?.label || ln;
  }, [vocab]);

  const propLabel = useCallback((iri?: string | null): string => {
    if (!iri) return '';
    const ln = localName(iri);
    const all = [...vocab.objectProperties, ...vocab.dataProperties];
    const found = all.find(
      (p: any) => localName(p.iri) === ln || p.iri === iri || p.shortName === ln,
    );
    return found?.label || ln;
  }, [vocab]);

  const datatypeLabel = useCallback((iri?: string | null): string => {
    if (!iri) return '';
    return DATATYPE_LABELS[iri] || localName(iri);
  }, []);

  const typeText = useCallback((p: ShaclGraphProperty): string => {
    if (p.valueClassIri) return classLabel(p.valueClassIri);
    if (p.datatypeIri) return datatypeLabel(p.datatypeIri);
    if (p.nodeKind) return NODE_KIND_LABELS[p.nodeKind] || localName(p.nodeKind);
    return '';
  }, [classLabel, datatypeLabel]);

  // ---- 数据加载 ----
  const loadData = useCallback(async () => {
    const ttl = shapesTtlRef.current;
    if (!ontologyId || !ttl?.trim()) {
      setGraphData([]);
      setEmpty(false);
      return;
    }
    setLoading(true);
    try {
      // 图结构是核心，先取；类/属性中文标签是增强信息，失败不阻断（回退短 IRI）
      const graph = await explainShaclGraph(ttl);
      const classes = (graph || []).filter((c) => c.classIri);
      setGraphData(classes);
      setEmpty(classes.length === 0);

      let objectTypes: any[] = [];
      let v: any = { classes: [], objectProperties: [], dataProperties: [] };
      try {
        [objectTypes, v] = await Promise.all([
          getObjectTypes(ontologyId),
          getSwrlVocabulary(ontologyId),
        ]);
      } catch { /* 标签获取失败，回退短 IRI */ }
      setVocab({
        classes: (objectTypes && objectTypes.length > 0 ? objectTypes : (v?.classes || [])),
        objectProperties: v?.objectProperties || [],
        dataProperties: v?.dataProperties || [],
      });
    } catch (e: any) {
      message.error('加载约束关系图失败: ' + (e?.message || e));
      setGraphData([]);
      setEmpty(false);
    } finally {
      setLoading(false);
    }
  }, [ontologyId]);

  useEffect(() => {
    loadData();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [ontologyId, refreshKey, loadData]);

  // ---- 渲染 ----
  const renderGraph = useCallback(async () => {
    if (!graphRef.current) return;
    const gen = ++renderGenRef.current;

    disposeGraph(graphInstRef.current);
    graphInstRef.current = null;
    if (graphRef.current) graphRef.current.innerHTML = '';

    const classes = graphData;
    if (!classes || classes.length === 0) return;

    try {
      const { Graph: G6Graph } = await import('@antv/g6');
      if (gen !== renderGenRef.current) return;

      // 类盒子 HTML：标题（中文标签 + 灰字 IRI）+ 属性行（属性名 + 类型 + 约束标签）
      const buildBoxHtml = (cls: ShaclGraphClass, color: string): string => {
        const title = classLabel(cls.classIri);
        const rows = (cls.properties || []).map((p) => {
          const name = propLabel(p.pathIri);
          const t = typeText(p);
          const tags = (p.constraints || []).map((c) =>
            `<span style="display:inline-block;margin:2px 3px 0 0;padding:0 6px;font-size:11px;line-height:18px;border-radius:3px;background:#f0f5ff;color:#1d39c4;border:1px solid #d6e4ff;white-space:nowrap;">${c}</span>`).join('');
          return `<div style="padding:5px 12px;border-top:1px solid #f0f0f0;font-size:12px;">
            <div style="display:flex;align-items:center;gap:6px;white-space:nowrap;">
              <span style="font-weight:600;color:#1a1a1a;">${name}</span>
              ${t ? `<span style="color:#888;">· ${t}</span>` : ''}
            </div>
            ${tags ? `<div>${tags}</div>` : ''}
          </div>`;
        }).join('');
        const iriText = localName(cls.classIri) !== title ? cls.classIri : '';
        return `<div style="width:100%;height:100%;background:#fff;border-radius:8px;overflow:hidden;box-shadow:0 2px 8px rgba(0,0,0,0.08);border:1.5px solid ${color};box-sizing:border-box;">
          <div style="background:${color};color:#fff;padding:7px 12px;font-size:13px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">
            ${title}
            ${iriText ? `<span style="font-weight:400;opacity:0.8;font-size:11px;margin-left:6px;">${iriText}</span>` : ''}
          </div>
          <div>${rows}</div>
        </div>`;
      };

      // 节点 id 集合（用于补充 sh:class 引用的「幽灵类」与继承边判断）
      const nodeIds = new Set<string>(classes.map((c) => c.classIri!));

      // 先收集 valueClassIri 引用，缺失者补幽灵节点
      const ghostSet = new Set<string>();
      classes.forEach((c) => (c.properties || []).forEach((p) => {
        if (p.valueClassIri && !nodeIds.has(p.valueClassIri)) ghostSet.add(p.valueClassIri);
      }));

      const allClasses: { iri: string; properties: ShaclGraphProperty[] }[] = [
        ...classes.map((c) => ({ iri: c.classIri!, properties: c.properties || [] })),
        ...[...ghostSet].map((iri) => ({ iri, properties: [] })),
      ];
      const allNodeIds = new Set(allClasses.map((c) => c.iri));

      // 类盒子高度：标题 40 + 每属性行约 50（含标签）或 32 + 底部余量
      const boxHeight = (props: ShaclGraphProperty[]) => {
        const rows = props.reduce((s, p) => s + ((p.constraints && p.constraints.length) ? 50 : 32), 0);
        return 40 + rows + 6;
      };

      const nodes: any[] = allClasses.map((c, i) => {
        const color = NODE_COLORS[i % NODE_COLORS.length];
        const h = boxHeight(c.properties);
        const html = buildBoxHtml({ classIri: c.iri, properties: c.properties }, color);
        return {
          id: c.iri,
          data: { ...c, colorIndex: i, color, html, boxHeight: h },
          type: 'html',
          style: {
            size: [280, h],
            dx: -140,
            dy: -h / 2,
            // G6 v5 的 HTML 节点 innerHTML 只接受 string | HTMLElement，传函数会被 appendChild 抛错导致整图空白
            innerHTML: html,
          },
        };
      });

      // 边：sh:class（实线）+ 继承（虚线）
      const edges: any[] = [];
      allClasses.forEach((c) => {
        c.properties.forEach((p) => {
          if (!p.valueClassIri || !allNodeIds.has(p.valueClassIri)) return;
          edges.push({
            id: `${c.iri}--${p.pathIri}-->${p.valueClassIri}`,
            source: c.iri,
            target: p.valueClassIri,
            data: { kind: 'class', pathIri: p.pathIri, sourceIri: c.iri, targetIri: p.valueClassIri },
            style: {
              stroke: '#1677ff', lineWidth: 1.4, opacity: 0.75,
              endArrow: true, endArrowFill: '#1677ff', endArrowSize: 7,
              labelText: propLabel(p.pathIri),
              labelFill: '#555', labelFontSize: 10, labelAutoRotate: true,
              labelBackground: true, labelBackgroundFill: '#fff', labelBackgroundOpacity: 0.95,
              labelPadding: [2, 5, 2, 5], labelBackgroundRadius: 3,
            },
          });
        });
      });

      // 继承边：仅在已有节点之间（本体类父子关系）
      vocab.classes.forEach((oc: any) => {
        if (!oc.parentIri) return;
        const child = allClasses.find((c) => localName(c.iri) === localName(oc.iri));
        const parent = allClasses.find((c) => localName(c.iri) === localName(oc.parentIri));
        if (!child || !parent || child.iri === parent.iri) return;
        edges.push({
          id: `inherit:${child.iri}->${parent.iri}`,
          source: child.iri,
          target: parent.iri,
          data: { kind: 'inherit', childIri: child.iri, parentIri: parent.iri },
          style: {
            stroke: '#888', lineWidth: 1.2, lineDash: [6, 4], opacity: 0.6,
            endArrow: true, endArrowSize: 10, endArrowFill: '#fff', endArrowStroke: '#888',
            labelText: '',
          },
        });
      });

      const container = graphRef.current;
      const scrollContainer = container.parentElement;
      const containerWidth = scrollContainer?.offsetWidth || 900;
      const containerHeight = scrollContainer?.offsetHeight || 560;

      container.style.visibility = 'hidden';

      const graph: any = new G6Graph({
        container,
        width: containerWidth,
        height: containerHeight,
        autoFit: 'view',
        zoomRange: [0.2, 3],
        animation: false,
        data: { nodes, edges },
        layout: {
          type: 'dagre', rankdir: 'TB',
          nodesep: 60, ranksep: 80, preventOverlap: true, animate: false,
        },
        node: {
          type: 'html',
          style: { cursor: 'move' },
          state: {
            selected: { shadowBlur: 14, shadowColor: 'rgba(22,119,255,0.5)' },
            hover: { shadowBlur: 14, shadowColor: 'rgba(22,119,255,0.35)' },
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
                if (d.kind === 'inherit') {
                  return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">
                    <span style="color:#888;font-style:italic">继承关系 (subClassOf)</span><br/>
                    <span style="color:#555">子类: ${classLabel(d.childIri)}</span><br/>
                    <span style="color:#555">父类: ${classLabel(d.parentIri)}</span>
                  </div>`;
                }
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">
                  <b>${propLabel(d.pathIri)}</b><br/>
                  <span style="color:#888">${classLabel(d.sourceIri)} → ${classLabel(d.targetIri)}</span>
                </div>`;
              }
              if (targetType === 'node') {
                const d = item.data || {};
                const rows = (d.properties || []).map((p: ShaclGraphProperty) =>
                  `<span style="color:#333">${propLabel(p.pathIri)}${typeText(p) ? ' · ' + typeText(p) : ''}</span>`).join('<br/>');
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">
                  <b>${classLabel(d.iri)}</b><br/>
                  <span style="color:#999">${d.iri}</span><br/>
                  ${rows || '<span style="color:#888">（无属性形状）</span>'}
                </div>`;
              }
              return '';
            },
          },
        ],
      });

      await graph.render();
      if (gen !== renderGenRef.current) { disposeGraph(graph); return; }
      container.style.visibility = 'visible';

      let resizeObserver: ResizeObserver | null = null;
      if (typeof ResizeObserver !== 'undefined' && scrollContainer) {
        resizeObserver = new ResizeObserver(() => {
          try {
            const w = scrollContainer.offsetWidth;
            const h = scrollContainer.offsetHeight;
            if (w > 0 && h > 0) graph.setSize(w, h);
          } catch { /* ignore */ }
        });
        resizeObserver.observe(scrollContainer);
      }
      (graph as any).__resizeObserver = resizeObserver;

      graphInstRef.current = graph;
    } catch (e) {
      console.error('SHACL 关系图初始化失败:', e);
    }
  }, [graphData, vocab, classLabel, propLabel, typeText]);

  useEffect(() => {
    renderGraph();
    return () => {
      renderGenRef.current++;
      disposeGraph(graphInstRef.current);
      graphInstRef.current = null;
      if (graphRef.current) graphRef.current.innerHTML = '';
    };
  }, [renderGraph]);

  // 全屏
  useEffect(() => {
    const onFsChange = () => {
      const fs = !!document.fullscreenElement;
      setIsFullscreen(fs);
      setTimeout(() => {
        const graph = graphInstRef.current;
        const container = graphRef.current;
        if (graph && container) {
          const w = container.parentElement?.offsetWidth;
          const h = container.parentElement?.offsetHeight;
          if (w && h) graph.setSize(w, h);
          graph.fitView(40);
        }
      }, 200);
    };
    document.addEventListener('fullscreenchange', onFsChange);
    return () => document.removeEventListener('fullscreenchange', onFsChange);
  }, []);

  const handleZoomIn = () => {
    const g = graphInstRef.current; if (!g) return;
    g.zoomTo(Math.min(g.getZoom() * 1.2, 3));
  };
  const handleZoomOut = () => {
    const g = graphInstRef.current; if (!g) return;
    g.zoomTo(Math.max(g.getZoom() / 1.2, 0.2));
  };
  const handleZoomReset = () => {
    const g = graphInstRef.current; if (!g) return;
    g.zoomTo(1); g.fitView(40);
  };
  const handleFullscreen = () => {
    const el = fullscreenWrapRef.current; if (!el) return;
    if (document.fullscreenElement) document.exitFullscreen(); else el.requestFullscreen();
  };

  return (
    <div ref={fullscreenWrapRef} style={{ background: isFullscreen ? '#fafafa' : 'transparent', padding: isFullscreen ? 16 : 0, height: isFullscreen ? '100vh' : 'auto' }}>
      <div style={{ marginBottom: 8, display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
        <Text type="secondary" style={{ fontSize: 12 }}>
          每个类盒子 = 一个 SHACL NodeShape；实线 = sh:class 对象属性引用；虚线 = 继承关系
        </Text>
        <Space size={4}>
          <Button size="small" icon={<ReloadOutlined />} loading={loading} onClick={loadData}>刷新</Button>
          <Button size="small" icon={<ZoomInOutlined />} onClick={handleZoomIn} title="放大" />
          <Button size="small" icon={<ZoomOutOutlined />} onClick={handleZoomOut} title="缩小" />
          <Button size="small" onClick={handleZoomReset}>重置</Button>
          <Button size="small" icon={isFullscreen ? <FullscreenExitOutlined /> : <FullscreenOutlined />} onClick={handleFullscreen} title={isFullscreen ? '退出全屏' : '全屏'} />
        </Space>
      </div>
      <div style={{ position: 'relative', width: '100%', height: isFullscreen ? 'calc(100vh - 60px)' : 560, border: '1px solid #f0f0f0', borderRadius: 8, background: '#fafafa', overflow: 'hidden' }}>
        {loading && (
          <div style={{ position: 'absolute', inset: 0, zIndex: 5, display: 'flex', alignItems: 'center', justifyContent: 'center', background: 'rgba(250,250,250,0.6)' }}>
            <Spin tip="正在生成关系图..." />
          </div>
        )}
        {!loading && empty && (
          <div style={{ position: 'absolute', inset: 0, zIndex: 5, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="当前形状 TTL 无 sh:targetClass 目标类，无法绘制类图" />
          </div>
        )}
        <div ref={graphRef} style={{ width: '100%', height: '100%' }} />
      </div>
    </div>
  );
};

export default ShaclGraph;
