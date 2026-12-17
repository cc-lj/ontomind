import React, { useRef, useEffect, useCallback } from 'react';
import { Button, Space, Tooltip } from 'antd';
import {
  FullscreenOutlined, FullscreenExitOutlined,
  PlusOutlined, MinusOutlined,
} from '@ant-design/icons';
import { Network } from 'vis-network/standalone';
import type { DomainTable, TableRelationship } from '@/api/tableRelationship';

interface Props {
  tables: DomainTable[];
  relationships: TableRelationship[];
  onEdgeClick: (rel: TableRelationship) => void;
  fullscreen: boolean;
  onToggleFullscreen: () => void;
}

const NODE_COLORS = [
  '#1677ff', '#722ed1', '#13c2c2', '#eb2f96', '#fa8c16',
  '#52c41a', '#2f54eb', '#faad14', '#f5222d', '#1d39c4',
];

const EDGE_STYLES: Record<string, { dashes: boolean | number[]; color: string }> = {
  FOREIGN_KEY: { dashes: false, color: '#52c41a' },
  COLUMN_MATCH: { dashes: false, color: '#1890ff' },
  LLM_SEMANTIC: { dashes: true, color: '#faad14' },
  MANUAL: { dashes: [5, 5], color: '#d9d9d9' },
};

function safeDestroyNetwork(ref: React.MutableRefObject<any>) {
  try {
    if (ref.current) {
      ref.current.destroy();
      ref.current = null;
    }
  } catch {}
}

const RelationshipCanvas: React.FC<Props> = ({ tables, relationships, onEdgeClick, fullscreen, onToggleFullscreen }) => {
  const containerRef = useRef<HTMLDivElement>(null);
  const networkRef = useRef<any>(null);
  const tableMapRef = useRef<Map<string, DomainTable>>(new Map());

  // Build table map
  useEffect(() => {
    const map = new Map<string, DomainTable>();
    tables.forEach(t => map.set(t.id, t));
    tableMapRef.current = map;
  }, [tables]);

  // Build and render vis-network
  const render = useCallback(() => {
    if (!containerRef.current || tables.length === 0) return;

    safeDestroyNetwork(networkRef);

    const tableMap = tableMapRef.current;

    // Nodes
    const nodes = tables.map((t, i) => ({
      id: t.id,
      label: t.tableName,
      title: `${t.schemaName ? t.schemaName + '.' : ''}${t.tableName}`,
      color: NODE_COLORS[i % NODE_COLORS.length],
      shape: 'dot',
      size: 20 + Math.min(20, (t.tableName?.length || 5) * 2),
      font: { size: 12, color: '#333' },
    }));

    // Edges
    const edges = relationships.map(r => {
      const style = EDGE_STYLES[r.discoveryMethod] || EDGE_STYLES.MANUAL;
      const label = r.semanticLabel || r.joinCondition || '';
      return {
        id: r.id,
        from: r.sourceTableId,
        to: r.targetTableId,
        label: label.length > 30 ? label.substring(0, 30) + '...' : label,
        title: `<b>${r.semanticLabel || '关系'}</b><br/>${r.joinCondition || ''}<br/>${r.discoveryMethod} (${(r.confidence * 100).toFixed(0)}%)`,
        arrows: 'to',
        dashes: style.dashes,
        color: { color: style.color, opacity: r.confidence < 0.7 ? 0.4 : 0.8 },
        width: Math.max(1, r.confidence * 3),
        font: { size: 10, color: '#666', background: 'white' },
      };
    });

    const container = containerRef.current;
    const network = new Network(container, { nodes, edges }, {
      physics: {
        solver: 'forceAtlas2Based',
        forceAtlas2Based: {
          gravitationalConstant: -50,
          centralGravity: 0.005,
          springLength: 400,
          springConstant: 0.04,
        },
        stabilization: { iterations: 100 },
      },
      interaction: {
        hover: true,
        tooltipDelay: 200,
        zoomView: true,
        dragView: true,
        dragNodes: true,
      },
      edges: {
        smooth: { type: 'continuous' } as any,
      },
    });

    network.on('selectEdge', (params: any) => {
      const edgeId = params.edges?.[0];
      if (edgeId) {
        const rel = relationships.find(r => r.id === edgeId);
        if (rel) onEdgeClick(rel);
      }
    });

    network.on('doubleClick', (params: any) => {
      if (params.nodes?.length > 0) {
        network.focus(params.nodes[0], { scale: 1.5, animation: true });
      }
    });

    // forceAtlas2 力导向在 stabilization 结束后仍会持续给节点加加速度导致整图不停漂移/旋转，
    // 稳定完成后关闭 physics 让图静止；拖拽/缩放仍由 interaction.dragNodes/dragView/zoomView 负责。
    network.once('stabilizationIterationsDone', () => {
      try {
        network.setOptions({ physics: false });
        network.fit({ animation: { duration: 400, easingFunction: 'easeInOutQuad' } });
      } catch { /* ignore */ }
    });

    networkRef.current = network;
  }, [tables, relationships, onEdgeClick]);

  useEffect(() => {
    render();
    // 视口变化后只 redraw 不会重新居中，节点可能跑出可视区，防抖后 fit() 重新适配；
    // 不重建 network，避免力导向布局被重置造成抖动。
    // 只有容器尺寸真的变了才 fit：否则任意一次窗口 resize（例如开/关 DevTools）都会
    // 把用户手动缩放/平移的视角重置回全图。
    let resizeTimer: ReturnType<typeof setTimeout> | null = null;
    const lastSize = { width: 0, height: 0 };
    const container = containerRef.current;
    if (container) {
      lastSize.width = container.clientWidth;
      lastSize.height = container.clientHeight;
    }
    const handleResize = () => {
      if (resizeTimer) clearTimeout(resizeTimer);
      resizeTimer = setTimeout(() => {
        const network = networkRef.current;
        const el = containerRef.current;
        if (!network || !el) return;
        try {
          network.redraw();
          if (el.clientWidth !== lastSize.width || el.clientHeight !== lastSize.height) {
            lastSize.width = el.clientWidth;
            lastSize.height = el.clientHeight;
            network.fit({ animation: { duration: 200, easingFunction: 'easeInOutQuad' } });
          }
        } catch { /* ignore */ }
      }, 150);
    };
    window.addEventListener('resize', handleResize);
    return () => {
      window.removeEventListener('resize', handleResize);
      if (resizeTimer) clearTimeout(resizeTimer);
      safeDestroyNetwork(networkRef);
    };
  }, [render]);

  // Fullscreen
  useEffect(() => {
    const handleFsChange = () => {
      if (!document.fullscreenElement && fullscreen) {
        // Exited fullscreen externally
      }
    };
    document.addEventListener('fullscreenchange', handleFsChange);
    return () => document.removeEventListener('fullscreenchange', handleFsChange);
  }, [fullscreen]);

  const handleZoomIn = () => {
    if (networkRef.current) {
      const scale = networkRef.current.getScale();
      networkRef.current.moveTo({ scale: scale * 1.3 });
    }
  };

  const handleZoomOut = () => {
    if (networkRef.current) {
      const scale = networkRef.current.getScale();
      networkRef.current.moveTo({ scale: scale / 1.3 });
    }
  };

  const handleReset = () => {
    if (networkRef.current) {
      networkRef.current.fit({ animation: true });
    }
  };

  const handleFullscreen = () => {
    if (fullscreen) {
      document.exitFullscreen?.();
      onToggleFullscreen();
    } else {
      containerRef.current?.requestFullscreen?.();
      onToggleFullscreen();
    }
  };

  return (
    <div className="relationship-canvas-container" style={{ width: '100%', height: '100%', position: 'relative' }}>
      <div ref={containerRef} style={{ width: '100%', height: '100%', background: '#fff' }} />

      {/* Canvas Toolbar */}
      <div style={{
        position: 'absolute',
        top: 8,
        right: 8,
        zIndex: 10,
        background: 'rgba(255,255,255,0.9)',
        borderRadius: 4,
        padding: '2px',
        boxShadow: '0 2px 8px rgba(0,0,0,0.1)',
      }}>
        <Space direction="vertical" size={2}>
          <Tooltip title="放大"><Button type="text" size="small" icon={<PlusOutlined />} onClick={handleZoomIn} /></Tooltip>
          <Tooltip title="缩小"><Button type="text" size="small" icon={<MinusOutlined />} onClick={handleZoomOut} /></Tooltip>
          <Tooltip title="重置"><Button type="text" size="small" icon={<span>⊙</span>} onClick={handleReset} /></Tooltip>
          <Tooltip title={fullscreen ? '退出全屏' : '全屏'}>
            <Button
              type="text"
              size="small"
              icon={fullscreen ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
              onClick={handleFullscreen}
            />
          </Tooltip>
        </Space>
      </div>

      {tables.length === 0 && (
        <div style={{
          position: 'absolute', top: '50%', left: '50%',
          transform: 'translate(-50%, -50%)', color: '#999',
        }}>
          暂无数据，请在左侧面板引入数据源
        </div>
      )}

      {/* Fullscreen backdrop override */}
      <style>{`
        .relationship-canvas-container:fullscreen,
        .relationship-canvas-container:-webkit-full-screen {
          background: #fff;
        }
      `}</style>
    </div>
  );
};

export default RelationshipCanvas;
