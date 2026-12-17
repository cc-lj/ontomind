/**
 * Step2DataMappingFlowView — 数据属性映射可视化视图
 *
 * 使用 @antv/g6 dagre LR 布局，展示 4 列流图：
 * [本体类] → [数据属性] → [DB列] → [数据库表]
 *
 * 每个类连接多个属性，每个属性连接一个 DB 列，多个 DB 列汇聚到同一个表。
 * 属性→列连线按置信度分色：绿(≥8) / 金(5-7) / 红(<5) / 灰(0)
 * 共享同一 state，表格编辑后自动同步刷新。
 */
import React, { useState, useEffect, useCallback, useRef } from 'react';
import { Empty, Button, Typography } from 'antd';
import { PlusOutlined, MinusOutlined } from '@ant-design/icons';
import type { DataPropertyMapping } from '@/types/instantiation';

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

/** 与映射表一致：只有 true / "true" / "1" / "yes" 算多值。 */
function asMultiValued(v: unknown): boolean {
  if (typeof v === 'boolean') return v;
  if (typeof v === 'number') return v === 1;
  if (typeof v === 'string') {
    const s = v.trim().toLowerCase();
    return s === 'true' || s === '1' || s === 'yes';
  }
  return false;
}

interface Props {
  dataMappings: DataPropertyMapping[];
  classTableMap: Record<string, string>;
}

const Step2DataMappingFlowView: React.FC<Props> = React.memo(({ dataMappings, classTableMap }) => {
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
    // 清空容器内所有残留 DOM（旧的 canvas 元素等）
    if (graphRef.current) {
      graphRef.current.innerHTML = '';
    }

    if (!dataMappings || dataMappings.length === 0) return;
    if (!classTableMap) return;

    console.log('[FlowView] classTableMap:', JSON.stringify(classTableMap));
    console.log('[FlowView] mappings count:', dataMappings.length);

    try {
      const { Graph: G6Graph } = await import('@antv/g6');

      // ---- 收集唯一实体 ----
      const uniqueClasses = new Map<string, { name: string; iri: string; color: string }>();
      const uniqueTables = new Set<string>();

      dataMappings.forEach((m) => {
        if (!uniqueClasses.has(m.className)) {
          uniqueClasses.set(m.className, {
            name: m.className,
            iri: m.classIri || '',
            color: NODE_COLORS[uniqueClasses.size % NODE_COLORS.length],
          });
        }
        const tableName = classTableMap[m.className];
        if (tableName) uniqueTables.add(tableName);
      });

      const tableIdMap = new Map<string, string>();
      let tableIdx = 0;
      uniqueTables.forEach((t) => {
        tableIdMap.set(t, `table-${tableIdx++}`);
      });

      // ---- 构建节点和边 ----
      const nodes: any[] = [];
      const edges: any[] = [];

      // 列1: 类节点（circle，粗边框，大号）
      uniqueClasses.forEach((cls, className) => {
        nodes.push({
          id: `class-${className}`,
          data: { ...cls, nodeType: 'class' },
          type: 'circle',
          style: {
            fill: '#fff',
            stroke: cls.color,
            lineWidth: 3,
            shadowColor: 'rgba(0,0,0,0.1)',
            shadowBlur: 8,
            size: 48,
            labelText: cls.name,
            labelFill: '#1a1a1a',
            labelFontSize: 13,
            labelFontWeight: 600,
            labelPlacement: 'center',
          },
        });
      });

      // 列2/列3: 属性节点 & DB列节点，以及关联边
      dataMappings.forEach((m, i) => {
        const clsColor = uniqueClasses.get(m.className)?.color || '#1677ff';
        const propId = `prop-${i}`;
        const colId = `col-${i}`;

        // 属性节点（列2：circle，浅色填充）
        const propLocalName = m.propertyIri?.split('#').pop() || m.propertyIri || '';
        nodes.push({
          id: propId,
          data: { ...m, nodeType: 'property' },
          type: 'circle',
          style: {
            fill: '#f6ffed',
            stroke: clsColor,
            lineWidth: 1.5,
            size: 36,
            labelText: m.propertyLabel || propLocalName,
            labelFill: '#333',
            labelFontSize: 11,
            labelPlacement: 'center',
          },
        });

        // DB列节点（列3：diamond，暖橙色调，与本体侧蓝/绿区分）
        const hasColumn = !!m.column;
        const colLabel = hasColumn ? m.column : '—';
        nodes.push({
          id: colId,
          data: { ...m, nodeType: 'column' },
          type: 'diamond',
          style: {
            fill: hasColumn ? '#fffbe6' : '#fafafa',
            stroke: hasColumn ? '#d4a017' : '#d9d9d9',
            lineWidth: 1.4,
            size: 30,
            labelText: colLabel,
            labelFill: hasColumn ? '#8c6a00' : '#bbb',
            labelFontSize: 10,
            labelPlacement: 'bottom',
            labelOffsetY: 5,
          },
        });

        // 边：类 → 属性（灰色细实线）
        edges.push({
          id: `edge-cp-${i}`,
          source: `class-${m.className}`,
          target: propId,
          data: { edgeType: 'class-to-property' },
          style: {
            stroke: '#c0c0c0',
            lineWidth: 1,
            opacity: 0.55,
          },
        });

        // 边：属性 → 列（核心映射，按置信度着色）
        const edgeColor = confidenceEdgeColor(m.confidence);
        edges.push({
          id: `edge-pc-${i}`,
          source: propId,
          target: colId,
          data: {
            edgeType: 'property-to-column',
            confidence: m.confidence,
            reason: m.reason,
            transformRule: m.transformRule,
            dataType: m.dataType,
            columnType: m.columnType,
            columnComment: m.columnComment,
            isMultiValued: m.isMultiValued,
            valueSeparator: m.valueSeparator,
            collectionType: m.collectionType,
          },
          style: {
            stroke: edgeColor,
            lineWidth: hasColumn ? (m.confidence >= 8 ? 2.2 : 1.5) : 1,
            opacity: hasColumn ? 0.85 : 0.35,
          },
        });

        // 边：列 → 表（灰色虚线，多个列汇聚到同一张表）
        const tableName = classTableMap[m.className];
        if (tableName) {
          const tableId = tableIdMap.get(tableName);
          if (tableId) {
            edges.push({
              id: `edge-ct-${i}`,
              source: colId,
              target: tableId,
              data: { edgeType: 'column-to-table', tableName },
              style: {
                stroke: '#b0b0b0',
                lineWidth: 1,
                lineDash: [5, 3],
                opacity: 0.55,
              },
            });
          }
        }
      });

      // 列4: 表节点（rect，宽体矩形）
      tableIdMap.forEach((id, tableName) => {
        // 估算属于该表的列数量，用于调整尺寸
        const colCount = dataMappings.filter((m) => classTableMap[m.className] === tableName).length;
        const labelWidth = Math.max(120, tableName.length * 11 + 45);
        nodes.push({
          id,
          data: { tableName, colCount, nodeType: 'table' },
          type: 'rect',
          style: {
            fill: '#f9f0ff',
            stroke: '#722ed1',
            lineWidth: 2,
            size: [labelWidth, 40],
            radius: 8,
            labelText: tableName,
            labelFill: '#531dab',
            labelFontSize: 12,
            labelFontWeight: 600,
            labelPlacement: 'center',
            shadowColor: 'rgba(114,46,209,0.12)',
            shadowBlur: 6,
          },
        });
      });

      // ---- 初始化 G6 ----
      const container = graphRef.current;
      const scrollParent = container.parentElement;
      const cw = scrollParent?.offsetWidth || 900;
      const ch = scrollParent?.offsetHeight || 600;
      // 为 LR 布局留足宽度，按总节点数估算
      const estW = Math.max(cw, nodes.length * 35 + 500);
      const estH = Math.max(ch, uniqueClasses.size * 200 + 120);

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
          nodesep: 35,
          ranksep: 160,
          preventOverlap: true,
          animate: false,
        },
        node: {
          style: { cursor: 'pointer' },
          state: {
            hover: { lineWidth: 3, shadowBlur: 10, shadowColor: 'rgba(22,119,255,0.25)' },
          },
        },
        edge: {
          type: 'line',
          style: { cursor: 'pointer' },
          state: {
            hover: { lineWidth: 3 },
          },
        },
        behaviors: [
          'drag-canvas',
          { type: 'zoom-canvas', sensitivity: 2, trigger: 'wheel' },
        ],
        plugins: [
          {
            type: 'tooltip',
            key: 'flow-tooltip',
            enterable: true,
            getContent: (evt: any, items: any[]) => {
              if (!items || items.length === 0) return '';
              const item = items[0];
              const { targetType } = evt;

              if (targetType === 'edge') {
                const d = item.data || {};
                if (d.edgeType === 'property-to-column') {
                  const parts: string[] = [];
                  parts.push(`<b>置信度: ${d.confidence}/10 (${confidenceLabel(d.confidence)})</b>`);
                  if (d.reason) parts.push(`<span style="color:#888">理由: ${d.reason}</span>`);
                  if (d.transformRule) parts.push(`<span style="color:#888">转换: ${d.transformRule}</span>`);
                  if (d.dataType) parts.push(`<span style="color:#888">XSD: ${d.dataType}</span>`);
                  if (d.columnType) parts.push(`<span style="color:#888">列类型: ${d.columnType}</span>`);
                  if (asMultiValued(d.isMultiValued)) {
                    const sepLabel = d.valueSeparator === 'json_array' ? 'JSON数组'
                      : d.valueSeparator === 'semicolon' ? '分号'
                      : d.valueSeparator === 'pipe' ? '竖线'
                      : d.valueSeparator || '逗号';
                    const listLabel = d.collectionType === 'rdf_list' ? ' — 有序列表' : '';
                    parts.push(`<span style="color:#1677ff">多值属性 (${sepLabel}分隔)${listLabel}</span>`);
                  }
                  if (d.columnComment) parts.push(`<span style="color:#999;font-size:11px">备注: ${d.columnComment}</span>`);
                  return `<div style="padding:8px 12px;font-size:12px;line-height:1.8;max-width:260px">${parts.join('<br/>')}</div>`;
                }
                if (d.edgeType === 'column-to-table') {
                  return `<div style="padding:6px 10px;font-size:12px;line-height:1.6">列属于表 <b>${d.tableName}</b></div>`;
                }
                return '';
              }

              if (targetType === 'node') {
                const d = item.data || {};
                if (d.nodeType === 'class') {
                  return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">
                    <b>${d.name}</b><br/><span style="color:#999">IRI: ${d.iri || '—'}</span>
                  </div>`;
                }
                if (d.nodeType === 'property') {
                  const ln = d.propertyIri?.split('#').pop() || '';
                  return `<div style="padding:8px 12px;font-size:12px;line-height:1.8;max-width:280px">
                    <b>${d.propertyLabel || ln}</b><br/>
                    <span style="color:#999">IRI: ${d.propertyIri || '—'}</span><br/>
                    <span style="color:#999">类型: ${d.dataType || '—'}</span>
                  </div>`;
                }
                if (d.nodeType === 'column') {
                  return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">
                    <b>${d.column || '无匹配'}</b><br/>
                    ${d.columnType ? `<span style="color:#999">列类型: ${d.columnType}</span><br/>` : ''}
                    ${d.columnComment ? `<span style="color:#999;font-size:11px">备注: ${d.columnComment}</span>` : ''}
                  </div>`;
                }
                if (d.nodeType === 'table') {
                  return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">
                    <b>${d.tableName}</b><br/>
                    <span style="color:#999">数据库表 · 关联 ${d.colCount || 0} 列</span>
                  </div>`;
                }
                return '';
              }
              return '';
            },
          },
        ],
      });

      // wheel 同步缩放比例（用于 UI 控件显示）
      graph.on('wheel', () => {
        try { setGraphZoom(graph.getZoom()); } catch { /* ignore */ }
      });

      // 后布局调整画布尺寸到容器大小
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

      // 初始缩放值
      try { setGraphZoom(graph.getZoom()); } catch { /* ignore */ }
    } catch (e) {
      console.error('DataMappingFlowView G6 初始化失败:', e);
    }
  }, [dataMappings, classTableMap]);

  useEffect(() => {
    renderGraph();
    return () => {
      if (graphInstRef.current) {
        try { graphInstRef.current.destroy(); } catch { /* ignore */ }
        graphInstRef.current = null;
      }
      // 清空容器 DOM，防止卸载后 canvas 残留
      if (graphRef.current) {
        graphRef.current.innerHTML = '';
      }
    };
  }, [renderGraph]);

  // 响应容器大小变化重设画布
  useEffect(() => {
    const timer = setTimeout(() => {
      const graph = graphInstRef.current;
      const container = graphRef.current;
      if (graph && container) {
        const sp = container.parentElement;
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

  if (dataMappings.length === 0) {
    return <Empty description="暂无数据属性映射" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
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
          <svg width="14" height="14"><circle cx="7" cy="7" r="6" fill="#fff" stroke="#1677ff" strokeWidth="2.5" /></svg>
          类
        </span>
        <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
          <svg width="14" height="14"><circle cx="7" cy="7" r="6" fill="#f6ffed" stroke="#1677ff" strokeWidth="1.2" /></svg>
          属性
        </span>
        <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
          <svg width="14" height="14"><polygon points="7,1 14,7 7,13 0,7" fill="#fffbe6" stroke="#d4a017" strokeWidth="1" /></svg>
          DB列
        </span>
        <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
          <svg width="14" height="14"><rect x="1" y="2" width="12" height="10" rx="2" fill="#f9f0ff" stroke="#722ed1" strokeWidth="1.5" /></svg>
          DB表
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
          💡 属性→列连线颜色表示映射置信度 | 滚轮缩放 | 拖拽平移 | Hover 查看详情 | 右下角按钮缩放/重置
        </span>
      </div>
    </div>
  );
});

export default Step2DataMappingFlowView;
