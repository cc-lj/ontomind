import React, { useMemo, useState, useEffect, useCallback } from 'react';
import { Typography, Empty, Tag } from 'antd';
import type { WorkshopWidget, GraphConfig } from '@workshop/types';
import { useOntologyData } from '@workshop/hooks/useOntologyData';

const { Text } = Typography;

interface Props { widget: WorkshopWidget; }

const GraphWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as GraphConfig;
  const { ontologyInfo, objectTypes, fetchInstances } = useOntologyData();
  const [nodes, setNodes] = useState<any[]>([]);

  const loadData = useCallback(async () => {
    if (!ontologyInfo) return;
    try {
      const r = await fetchInstances(objectTypes[0]?.id || '');
      setNodes(r.data.slice(0, 10).map((item: any) => ({
        id: item.id,
        label: item.properties?.flightNo || item.id,
        color: String(item.properties?.urgency) === 'High' ? '#ff4d4f' : String(item.properties?.urgency) === 'Medium' ? '#faad14' : '#52c41a',
        size: Math.max(6, Math.min(16, (Number(item.properties?.delayMinutes) || 30) / 10)),
      })));
    } catch { setNodes([]); }
  }, [fetchInstances, ontologyInfo]);
  useEffect(() => { loadData(); }, [loadData]);

  if (!ontologyInfo) return <Empty style={{ padding: 16 }} description="未关联本体库" image={Empty.PRESENTED_IMAGE_SIMPLE} />;

  const h = config.height || 300;

  return (
    <div>
      <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
      <div style={{ marginTop: 8, height: h, border: '1px solid #f0f0f0', borderRadius: 8, position: 'relative', background: '#fafafa', overflow: 'hidden' }}>
        <svg width="100%" height={h} viewBox={`0 0 800 ${h}`}>
          {Array.from({ length: 15 }, (_, i) => { const a = nodes[Math.floor(Math.random() * nodes.length)]; const b = nodes[Math.floor(Math.random() * nodes.length)]; if (!a || !b || a.id === b.id) return null; return (<line key={i} x1={100 + ((parseInt(String(a.id).slice(-2), 36) || 10) * 5)} y1={50 + ((parseInt(String(a.id).slice(-1), 36) || 5) * 20)} x2={100 + ((parseInt(String(b.id).slice(-2), 36) || 10) * 5)} y2={50 + ((parseInt(String(b.id).slice(-1), 36) || 5) * 20)} stroke="#d9d9d9" strokeWidth="1" />); }).filter(Boolean)}
          {nodes.map(node => { const cx = 100 + ((parseInt(String(node.id).slice(-2), 36) || 10) * 5); const cy = 50 + ((parseInt(String(node.id).slice(-1), 36) || 5) * 20); return (<g key={node.id}><circle cx={cx} cy={cy} r={node.size} fill={node.color} opacity={0.8} stroke="#fff" strokeWidth="1.5" /><text x={cx} y={cy + node.size + 12} textAnchor="middle" fontSize="10" fill="#666">{node.label}</text></g>); })}
        </svg>
      </div>
    </div>
  );
};

export default GraphWidget;
