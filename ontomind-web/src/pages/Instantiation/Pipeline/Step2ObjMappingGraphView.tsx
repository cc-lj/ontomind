/**
 * Step2ObjMappingGraphView — 对象属性映射可视化视图
 *
 * 使用 @antv/g6 dagre TB 布局，展示类之间的对象属性关系：
 * 节点 = 本体类，边 = 对象属性（含匹配外键列）
 *
 * 边按置信度分色：绿(≥8) / 金(5-7) / 红(<5) / 灰(0)
 * 共享同一 state，表格编辑后自动同步刷新。
 */
import React, { useState, useEffect, useCallback, useRef } from 'react';
import { Empty, Button, Typography } from 'antd';
import { PlusOutlined, MinusOutlined } from '@ant-design/icons';
import type { ObjectPropertyMappingItem } from '@/types/instantiation';

const { Text } = Typography;

const NODE_COLORS = [
  '#1677ff', '#722ed1', '#13c2c2', '#eb2f96', '#fa8c16',
  '#52c41a', '#2f54eb', '#faad14', '#f5222d', '#1d39c4',
  '#9254de', '#36cfc9', '#ff85c0', '#ffc53d', '#73d13d',
];

function confidenceEdgeColor(confidence: number): string {
  if (confidence >= 8) return '#52c41a';
  if (confidence >= 5) return '#faad14';
  if (confidence > 0) return '#f5222d';
  return '#bfbfbf';
}

function confidenceLabel(confidence: number): string {
  if (confidence >= 8) return '高';
  if (confidence >= 5) return '中';
  if (confidence > 0) return '低';
  return '无';
}

interface Props {
  objMappings: ObjectPropertyMappingItem[];
}

const Step2ObjMappingGraphView: React.FC<Props> = React.memo(({ objMappings }) => {
  const graphRef = useRef<HTMLDivElement>(null);
  const graphInstRef = useRef<any>(null);
  const [graphZoom, setGraphZoom] = useState(1);

  const renderGraph = useCallback(async () => {
    if (!graphRef.current) return;

    // 彻底清理旧图谱：先 destroy 实例，再清空容器 DOM（防止 canvas 残留重影）
    if (graphInstRef.current) {
      try { graphInstRef.current.destroy(); } catch { /* ignore */ }
      graphInstRef.current = null;
    }
    if (graphRef.current) {
      graphRef.current.innerHTML = '';
    }

    if (objMappings.length === 0) return;

    try {
      const { Graph: G6Graph } = await import('@antv/g6');

      // ---- 收集唯一类 ----
      const classMap = new Map<string, { label: string; iri: string; color: string }>();
      objMappings.forEach((m) => {
        if (!classMap.has(m.className)) {
          classMap.set(m.className, {
            label: m.className,
            iri: m.classIri || '',
            color: NODE_COLORS[classMap.size % NODE_COLORS.length],
          });
        }
        if (m.targetClassLabel && !classMap.has(m.targetClassLabel)) {
          classMap.set(m.targetClassLabel, {
            label: m.targetClassLabel,
            iri: m.targetClassIri || '',
            color: NODE_COLORS[classMap.size % NODE_COLORS.length],
          });
        }
      });

      // ---- 构建节点 ----
      const nodes: any[] = [];
      classMap.forEach((cls) => {
        nodes.push({
          id: cls.label,
          data: { ...cls, nodeType: 'class' },
          type: 'circle',
          style: {
            fill: '#fff',
            stroke: cls.color,
            lineWidth: 2,
            shadowColor: 'rgba(0,0,0,0.06)',
            shadowBlur: 5,
            size: 40,
            labelText: cls.label,
            labelFill: '#1a1a1a',
            labelFontSize: 12,
            labelFontWeight: 500,
            labelPlacement: 'center',
          },
        });
      });

      // ---- 构建边 ----
      const edges: any[] = [];
      objMappings.forEach((m, i) => {
        if (!m.className || !m.targetClassLabel) return;
        if (!classMap.has(m.className) || !classMap.has(m.targetClassLabel)) return;

        const edgeColor = confidenceEdgeColor(m.confidence);
        const propLocalName = m.objectPropertyIri?.split('#').pop() || m.objectPropertyIri || '';
        const srcCol = m.sourceMatchedColumn || m.matchedColumn;
        const tgtCol = m.targetMatchedColumn || '';
        const joinInfo = srcCol ? (tgtCol ? `${srcCol}=${tgtCol}` : srcCol) : '';
        const edgeLabel = joinInfo
          ? `${m.objectPropertyLabel || propLocalName} (${joinInfo})`
          : (m.objectPropertyLabel || propLocalName);

        edges.push({
          id: `obj-edge-${i}`,
          source: m.className,
          target: m.targetClassLabel,
          data: { ...m, edgeType: 'object-property', edgeLabel },
          style: {
            stroke: edgeColor,
            lineWidth: m.confidence >= 8 ? 2.2 : 1.5,
            opacity: 0.8,
            endArrow: true,
            endArrowFill: edgeColor,
            endArrowSize: 8,
            labelText: edgeLabel,
            labelFill: '#555',
            labelFontSize: 10,
            labelAutoRotate: true,
            labelBackground: true,
            labelBackgroundFill: '#fff',
            labelBackgroundOpacity: 0.92,
            labelPadding: [2, 6, 2, 6],
            labelBackgroundRadius: 3,
          },
        });
      });

      // ---- 容器尺寸 ----
      const container = graphRef.current;
      const scrollParent = container.parentElement;
      const cw = scrollParent?.offsetWidth || 900;
      const ch = scrollParent?.offsetHeight || 600;
      const estW = Math.max(cw, Math.sqrt(classMap.size) * 100 * 2);
      const estH = Math.max(ch, Math.sqrt(classMap.size) * 100 * 2);

      container.style.visibility = 'hidden';

      const graph = new G6Graph({
        container,
        width: estW,
        height: estH,
        autoFit: 'view',
        animation: false,
        data: { nodes, edges },
        layout: {
          type: 'dagre',
          rankdir: 'LR',
          nodesep: 100,
          ranksep: 160,
          preventOverlap: true,
          animate: false,
        },
        node: {
          style: { cursor: 'pointer' },
          state: {
            selected: { lineWidth: 3, shadowBlur: 12, shadowColor: 'rgba(22,119,255,0.4)' },
            hover: { lineWidth: 3, shadowBlur: 12, shadowColor: 'rgba(22,119,255,0.3)' },
          },
        },
        edge: {
          type: 'line',
          style: { endArrow: true, cursor: 'pointer' },
          state: {
            selected: { lineWidth: 3, stroke: '#1677ff' },
            hover: { lineWidth: 2.5, stroke: '#1677ff' },
          },
        },
        behaviors: [
          'drag-canvas',
          { type: 'zoom-canvas', sensitivity: 2, trigger: 'wheel' },
          'click-select',
        ],
        plugins: [
          {
            type: 'tooltip',
            key: 'obj-graph-tooltip',
            enterable: true,
            getContent: (evt: any, items: any[]) => {
              if (!items || items.length === 0) return '';
              const item = items[0];
              const { targetType } = evt;

              if (targetType === 'edge') {
                const d = item.data || {};
                const parts: string[] = [];
                if (d.objectPropertyLabel) parts.push(`<b>${d.objectPropertyLabel}</b>`);
                if (d.objectPropertyIri) parts.push(`<span style="color:#999">IRI: ${d.objectPropertyIri}</span>`);
                if (d.sourceTableName || d.sourceMatchedColumn || d.matchedColumn) {
                  const srcCol = d.sourceMatchedColumn || d.matchedColumn || '';
                  const srcInfo = d.sourceTableName ? `${d.sourceTableName}.${srcCol}` : srcCol;
                  parts.push(`<span style="color:#1677ff">源: ${srcInfo}</span>`);
                }
                if (d.targetTableName || d.targetMatchedColumn) {
                  const tgtCol = d.targetMatchedColumn || '';
                  const tgtInfo = d.targetTableName ? `${d.targetTableName}.${tgtCol}` : tgtCol;
                  parts.push(`<span style="color:#722ed1">目标: ${tgtInfo}</span>`);
                }
                parts.push(`<b>置信度: ${d.confidence}/10 (${confidenceLabel(d.confidence)})</b>`);
                if (d.reason) parts.push(`<span style="color:#888">理由: ${d.reason}</span>`);
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8;max-width:320px">${parts.join('<br/>')}</div>`;
              }

              if (targetType === 'node') {
                const d = item.data || {};
                return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">
                  <b>${d.label || ''}</b><br/>
                  <span style="color:#999">IRI: ${d.iri || '—'}</span>
                </div>`;
              }

              return '';
            },
          },
        ],
      });

      // wheel 同步缩放比例
      graph.on('wheel', () => {
        try { setGraphZoom(graph.getZoom()); } catch { /* ignore */ }
      });

      graph.on('afterlayout', () => {
        try {
          if (scrollParent) {
            graph.setSize(scrollParent.offsetWidth, scrollParent.offsetHeight);
          }
        } catch { /* ignore */ }
      });

      await graph.render();
      container.style.visibility = 'visible';
      graphInstRef.current = graph;

      try { setGraphZoom(graph.getZoom()); } catch { /* ignore */ }
    } catch (e) {
      console.error('ObjMappingGraphView G6 初始化失败:', e);
    }
  }, [objMappings]);

  useEffect(() => {
    renderGraph();
    return () => {
      if (graphInstRef.current) {
        try { graphInstRef.current.destroy(); } catch { /* ignore */ }
        graphInstRef.current = null;
      }
      if (graphRef.current) {
        graphRef.current.innerHTML = '';
      }
    };
  }, [renderGraph]);

  useEffect(() => {
    const timer = setTimeout(() => {
      const graph = graphInstRef.current;
      const container = graphRef.current;
      if (graph && container) {
        const sp = container?.parentElement;
        if (sp) {
          try { graph.setSize(sp.offsetWidth, sp.offsetHeight); } catch { /* ignore */ }
        }
      }
    }, 150);
    return () => clearTimeout(timer);
  }, []);

  // ---- 缩放控制 ----
  const handleZoomIn = () => {
    const graph = graphInstRef.current;
    if (!graph) return;
    const newZoom = Math.min(graph.getZoom() * 1.25, 3);
    graph.zoomTo(newZoom);
    setGraphZoom(newZoom);
  };
  const handleZoomOut = () => {
    const graph = graphInstRef.current;
    if (!graph) return;
    const newZoom = Math.max(graph.getZoom() / 1.25, 0.1);
    graph.zoomTo(newZoom);
    setGraphZoom(newZoom);
  };
  const handleZoomReset = () => {
    const graph = graphInstRef.current;
    if (!graph) return;
    graph.zoomTo(1);
    graph.fitView(40);
    setGraphZoom(graph.getZoom());
  };

  if (objMappings.length === 0) {
    return <Empty description="暂无对象属性映射" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
  }

  return (
    <div>
      {/* 图例 */}
      <div style={{
        display: 'flex', gap: 16, marginBottom: 12, flexWrap: 'wrap', alignItems: 'center',
        fontSize: 12, color: '#666',
      }}>
        <span style={{ fontWeight: 500 }}>图例：</span>
        <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
          <svg width="14" height="14"><circle cx="7" cy="7" r="6" fill="#fff" stroke="#1677ff" strokeWidth="2" /></svg>
          本体类
        </span>
        <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
          <svg width="22" height="14"><line x1="2" y1="7" x2="18" y2="7" stroke="#1677ff" strokeWidth="1.5" /><polygon points="16,4 20,7 16,10" fill="#1677ff" /></svg>
          对象属性
        </span>
        <span style={{ color: '#bbb' }}>|</span>
        <span>置信度：</span>
        <span style={{ color: '#52c41a', fontWeight: 500 }}>高(≥8)</span>
        <span style={{ color: '#faad14', fontWeight: 500 }}>中(5-7)</span>
        <span style={{ color: '#f5222d', fontWeight: 500 }}>低(&lt;5)</span>
        <span style={{ color: '#bfbfbf', fontWeight: 500 }}>无(0)</span>
      </div>

      {/* 画布容器 */}
      <div style={{ position: 'relative' }}>
        <div style={{
          width: '100%', height: 550, border: '1px solid #f0f0f0',
          borderRadius: 8, background: '#fafafa', overflow: 'hidden',
        }}>
          <div ref={graphRef} style={{ width: '100%', height: '100%' }} />
        </div>

        {/* 缩放控制栏 */}
        <div style={{
          position: 'absolute', bottom: 12, right: 12, zIndex: 10,
          background: 'rgba(255,255,255,0.92)', borderRadius: 6,
          padding: '4px 8px', display: 'flex', gap: 4, alignItems: 'center',
          boxShadow: '0 1px 6px rgba(0,0,0,0.12)',
        }}>
          <Button size="small" icon={<MinusOutlined />} onClick={handleZoomOut} title="缩小" />
          <Text style={{ fontSize: 12, minWidth: 40, textAlign: 'center', userSelect: 'none' }}>
            {Math.round(graphZoom * 100)}%
          </Text>
          <Button size="small" icon={<PlusOutlined />} onClick={handleZoomIn} title="放大" />
          <Button size="small" onClick={handleZoomReset} style={{ fontSize: 12 }}>重置</Button>
        </div>
      </div>

      <div style={{ marginTop: 8 }}>
        <span style={{ fontSize: 11, color: '#999' }}>
          💡 边标签格式：属性名（外键列）| 边颜色表示置信度 | 滚轮缩放 | 拖拽平移 | Hover 查看详情 | 右下角按钮缩放/重置
        </span>
      </div>
    </div>
  );
});

export default Step2ObjMappingGraphView;
