import React, { useMemo, useState, useEffect, useCallback } from 'react';
import { Typography, Empty, Tag } from 'antd';
import { EnvironmentOutlined } from '@ant-design/icons';
import type { WorkshopWidget, MapConfig } from '@workshop/types';
import { useOntologyData } from '@workshop/hooks/useOntologyData';

const { Text } = Typography;

interface Props { widget: WorkshopWidget; }

const MapWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as MapConfig;
  const { ontologyInfo, objectTypes, fetchInstances } = useOntologyData();
  const [points, setPoints] = useState<any[]>([]);

  const loadData = useCallback(async () => {
    if (!ontologyInfo) return;
    try {
      const r = await fetchInstances(objectTypes[0]?.id || '');
      setPoints(r.data.slice(0, 10).map((item: any, i: number) => ({
        x: 150 + (i * 60 + Math.random() * 100) % 500,
        y: 60 + (i * 30 + Math.random() * 60) % 200,
        label: item.properties?.flightNo || item.id,
        delay: Number(item.properties?.delayMinutes) || 0,
      })));
    } catch { setPoints([]); }
  }, [fetchInstances, ontologyInfo]);
  useEffect(() => { loadData(); }, [loadData]);

  if (!ontologyInfo) return <Empty style={{ padding: 16 }} description="未关联本体库" image={Empty.PRESENTED_IMAGE_SIMPLE} />;

  return (
    <div>
      <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
      <div style={{ marginTop: 8, height: config.height || 300, background: '#e8f4f8', border: '1px solid #d9d9d9', borderRadius: 8, position: 'relative', overflow: 'hidden' }}>
        <svg width="100%" height="100%" viewBox="0 0 800 300" style={{ opacity: 0.3, position: 'absolute' }}>
          {Array.from({ length: 20 }, (_, i) => (<circle key={i} cx={Math.random() * 800} cy={Math.random() * 300} r={Math.random() * 3 + 1} fill="#1890ff" />))}
        </svg>
        {points.map((p, i) => (
          <div key={i} style={{ position: 'absolute', left: p.x, top: p.y, display: 'flex', flexDirection: 'column', alignItems: 'center' }}>
            <EnvironmentOutlined style={{ fontSize: 24, color: p.delay > 60 ? '#ff4d4f' : p.delay > 30 ? '#faad14' : '#52c41a' }} />
            <Tag color="blue" style={{ marginTop: 2, fontSize: 10 }}>{p.label}</Tag>
          </div>
        ))}
        <div style={{ position: 'absolute', bottom: 8, right: 8, background: 'rgba(255,255,255,0.9)', padding: '4px 8px', borderRadius: 4, fontSize: 11 }}>
          <Text type="secondary">{ontologyInfo.name} · {points.length} 条</Text>
        </div>
      </div>
    </div>
  );
};

export default MapWidget;
