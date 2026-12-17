/**
 * ProvenanceGraph — PROV-O 溯源子图
 *
 * 渲染单个决策的 PROV-O 溯源：Decision → Activity / Agent / Entity（wasDerivedFrom 等）。
 * 使用 @antv/g6 只读渲染，无编辑能力。
 */
import React, { useEffect, useRef } from 'react';
import { Empty, Spin } from 'antd';
import type { KbOption } from '@/api/multiModalKnowledge';

export interface ProvNode {
  id: string;
  type: string;
  label: string;
}

export interface ProvEdge {
  source: string;
  target: string;
  label: string;
}

const TYPE_COLORS: Record<string, string> = {
  Decision: '#1677ff',
  Activity: '#722ed1',
  Agent: '#13c2c2',
  Entity: '#52c41a',
  Rule: '#fa8c16',
  Node: '#999999',
};

const TYPE_LABELS: Record<string, string> = {
  Decision: '决策',
  Activity: '活动',
  Agent: '执行者',
  Entity: '实体',
  Rule: '规则',
  Node: '节点',
};

/** 各类型节点的通俗解释（悬停提示） */
const TYPE_EXPLAIN: Record<string, string> = {
  Decision: '一次问答 / 更新 / 推理 / 技能执行的决策记录',
  Activity: '执行的动作（查询、写入、规则推理等）',
  Agent: '发起该决策的执行者（用户或智能体）',
  Entity: '本次操作访问或派生的知识实体个体 / 数据',
  Rule: '本次操作执行的 SWRL 规则',
  Node: '其他节点',
};

/** PROV-O 标准谓词的通俗解释 */
const EDGE_LABELS: Record<string, string> = {
  wasGeneratedBy: '由…产生',
  wasDerivedFrom: '派生自 / 访问',
  wasAttributedTo: '归因于',
  wasAssociatedWith: '关联',
  wasInformedBy: '获知自',
  used: '使用了',
  generated: '产生了',
};

const localName = (uri: string): string => {
  if (!uri) return '';
  const i = Math.max(uri.lastIndexOf('#'), uri.lastIndexOf('/'));
  return i >= 0 ? uri.slice(i + 1) : uri;
};

const shortLabel = (s: string): string => {
  const n = localName(s || '');
  return n.length > 24 ? n.slice(0, 24) + '…' : n;
};

/** 旧数据无 label 时，按节点类型给中文兜底（而非展示 activity/agent 等英文 localName） */
const fallbackLabel = (type: string, raw: string): string => {
  if (!raw) return TYPE_LABELS[type] || '节点';
  const lower = raw.toLowerCase();
  if (['activity', 'agent', 'entity', 'decision', 'rule', 'node'].includes(lower)) {
    return TYPE_LABELS[type] || TYPE_LABELS.Node;
  }
  return raw;
};

/** 边谓词翻译：PROV-O 标准谓词 → 中文；其余（对象属性）保留原名 */
const translateEdgeLabel = (raw: string): string => {
  const local = localName(raw || '');
  return EDGE_LABELS[local] || local;
};

interface Props {
  nodes: ProvNode[];
  edges: ProvEdge[];
  loading?: boolean;
  instances?: KbOption[];
}

const ProvenanceGraph: React.FC<Props> = ({ nodes, edges, loading, instances }) => {
  const containerRef = useRef<HTMLDivElement>(null);
  const graphRef = useRef<any>(null);

  useEffect(() => {
    const container = containerRef.current;
    if (!container || loading) return;

    // 清理旧图
    if (graphRef.current) {
      graphRef.current.destroy();
      graphRef.current = null;
    }
    container.innerHTML = '';

    if (!nodes.length && !edges.length) return;

    let disposed = false;

    (async () => {
      const { Graph } = await import('@antv/g6');
      if (disposed || !containerRef.current) return;

      // 实例库节点：以 graphUri 匹配，把 UUID 标签替换为实例名称（兼容历史数据）
      const nameByUri = new Map<string, string>();
      (instances || []).forEach((k) => {
        if (k.ontologyId) nameByUri.set(k.ontologyId, k.label);
      });
      const resolveLabel = (n: ProvNode): string =>
        nameByUri.get(n.id) || n.label || fallbackLabel(n.type, shortLabel(n.id));

      const gNodes = nodes.map((n) => {
        const label = resolveLabel(n);
        return {
          id: n.id,
          data: { ...n, label },
          type: 'circle',
          style: {
            fill: '#fff',
            stroke: TYPE_COLORS[n.type] || TYPE_COLORS.Node,
            lineWidth: 2,
            labelText: label,
            labelFill: '#1a1a1a',
            labelFontSize: 11,
            labelFontWeight: 500,
            labelPlacement: 'center' as const,
            size: n.type === 'Decision' ? 56 : 40,
          },
        };
      });

      const gEdges = edges.map((e, i) => ({
        id: `e-${i}`,
        source: e.source,
        target: e.target,
        label: translateEdgeLabel(e.label),
        style: {
          stroke: '#999',
          lineWidth: 1.2,
          opacity: 0.8,
          endArrow: true,
          endArrowSize: 8,
          endArrowFill: '#999',
          labelText: translateEdgeLabel(e.label),
          labelFill: '#888',
          labelFontSize: 10,
          labelAutoRotate: true,
          labelBackground: true,
          labelBackgroundFill: '#fff',
          labelBackgroundOpacity: 0.9,
          labelPadding: [2, 4, 2, 4],
          labelBackgroundRadius: 3,
        },
      }));

      const graph: any = new Graph({
        container,
        width: container.offsetWidth || 800,
        height: container.offsetHeight || 480,
        autoFit: 'view',
        animation: false,
        data: { nodes: gNodes, edges: gEdges },
        layout: {
          type: 'dagre',
          rankdir: 'LR',
          nodesep: 40,
          ranksep: 80,
          preventOverlap: true,
          animate: false,
        },
        node: {
          style: {
            labelText: (d: any) => d.data?.label || '',
            cursor: 'pointer',
          },
          state: {
            hover: { lineWidth: 3, shadowBlur: 12, shadowColor: 'rgba(22,119,255,0.3)' },
          },
        },
        edge: {
          type: 'quadratic',
          style: { endArrow: true },
        },
        behaviors: [
          'drag-canvas',
          { type: 'zoom-canvas', sensitivity: 2, trigger: 'wheel' },
          'hover-activate',
        ],
        plugins: [
          {
            type: 'tooltip',
            key: 'tooltip',
            getContent: (evt: any, items: any[]) => {
              if (!items || items.length === 0) return '';
              const item = items[0];
              const d = item.data || {};
              const label = d.label || item.label || '';
              const type = d.type || '';
              const id = d.id || '';
              const explain = TYPE_EXPLAIN[type] || '';
              return `<div style="padding:8px 12px;font-size:12px;line-height:1.8">
                <b>${label}</b><br/>
                <span style="color:#888">${TYPE_LABELS[type] || type}${explain ? ' — ' + explain : ''}</span><br/>
                <span style="color:#bbb;font-size:10px;word-break:break-all">${id}</span>
              </div>`;
            },
          },
        ],
      });

      await graph.render();
      if (disposed) {
        graph.destroy();
        return;
      }
      graphRef.current = graph;
    })().catch((e) => console.error('PROV-O 图谱渲染失败:', e));

    return () => {
      disposed = true;
      if (graphRef.current) {
        graphRef.current.destroy();
        graphRef.current = null;
      }
    };
  }, [nodes, edges, loading, instances]);

  if (loading) {
    return <Spin style={{ display: 'block', margin: '40px auto' }} />;
  }
  if (!nodes.length && !edges.length) {
    return (
      <Empty
        description="暂无溯源数据（该决策未写入 PROV-O 命名图，或实例库 graphUri 缺失）"
        image={Empty.PRESENTED_IMAGE_SIMPLE}
      />
    );
  }

  const legend = ['Decision', 'Activity', 'Agent', 'Entity', 'Rule'];

  return (
    <div style={{ position: 'relative' }}>
      {/* 图例 */}
      <div style={{
        position: 'absolute', top: 8, right: 8, zIndex: 10,
        background: 'rgba(255,255,255,0.92)', borderRadius: 6,
        padding: '6px 12px', fontSize: 12, display: 'flex', gap: 12, alignItems: 'center',
        boxShadow: '0 1px 4px rgba(0,0,0,0.1)',
      }}>
        {legend.map((t) => (
          <span key={t} style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
            <svg width="12" height="12"><circle cx="6" cy="6" r="5" fill="#fff" stroke={TYPE_COLORS[t]} strokeWidth="2" /></svg>
            <span style={{ color: '#555' }}>{TYPE_LABELS[t]}</span>
          </span>
        ))}
      </div>
      <div ref={containerRef} style={{
        width: '100%', height: 480, border: '1px solid #f0f0f0',
        borderRadius: 8, background: '#fafafa', overflow: 'hidden',
      }} />
    </div>
  );
};

export default ProvenanceGraph;
