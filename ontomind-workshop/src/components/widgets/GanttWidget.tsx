import React, { useMemo, useState, useEffect, useCallback } from 'react';
import { Typography, Empty, Tag } from 'antd';
import type { WorkshopWidget, GanttConfig } from '@workshop/types';
import { useOntologyData } from '@workshop/hooks/useOntologyData';

const { Text } = Typography;

interface Props { widget: WorkshopWidget; }

const GanttWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as GanttConfig;
  const { ontologyInfo, objectTypes, fetchInstances } = useOntologyData();
  const [items, setItems] = useState<any[]>([]);

  const loadData = useCallback(async () => {
    if (!ontologyInfo) return;
    try {
      const r = await fetchInstances(objectTypes[0]?.id || '');
      setItems(r.data.slice(0, 8).map((item: any, i: number) => ({
        id: item.id, label: item.properties?.flightNo || item.id,
        start: Math.floor(Math.random() * 40),
        duration: (Number(item.properties?.delayMinutes) || 30) > 120 ? 60 : (Number(item.properties?.delayMinutes) || 30) > 60 ? 40 : 20,
        color: (Number(item.properties?.delayMinutes) || 0) > 60 ? '#ff4d4f' : (Number(item.properties?.delayMinutes) || 0) > 30 ? '#faad14' : '#52c41a',
        status: item.properties?.status || 'pending',
      })));
    } catch { setItems([]); }
  }, [fetchInstances, ontologyInfo]);
  useEffect(() => { loadData(); }, [loadData]);

  if (!ontologyInfo) return <Empty style={{ padding: 16 }} description="未关联本体库" image={Empty.PRESENTED_IMAGE_SIMPLE} />;

  return (
    <div>
      <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
      <div style={{ marginTop: 8, border: '1px solid #f0f0f0', borderRadius: 8, overflow: 'auto', maxHeight: config.height || 300 }}>
        <div style={{ minWidth: 600, padding: 8 }}>
          <div style={{ display: 'flex', borderBottom: '1px solid #f0f0f0', paddingBottom: 4, marginBottom: 4 }}>
            <div style={{ width: 120, flexShrink: 0 }} />
            {Array.from({ length: 10 }, (_, i) => (<div key={i} style={{ flex: 1, textAlign: 'center' }}><Text style={{ fontSize: 10, color: '#999' }}>D{i + 1}</Text></div>))}
          </div>
          {items.map(item => (
            <div key={item.id} style={{ display: 'flex', alignItems: 'center', marginBottom: 4, height: 32 }}>
              <div style={{ width: 120, flexShrink: 0 }}><Text style={{ fontSize: 12 }}>{item.label}</Text></div>
              <div style={{ flex: 1, display: 'flex', position: 'relative', height: 24 }}>
                <div style={{ marginLeft: `${(item.start / 100) * 100}%`, width: `${(item.duration / 100) * 100}%`, background: item.color, borderRadius: 4, height: '100%', minWidth: 20 }} />
              </div>
            </div>
          ))}
        </div>
      </div>
    </div>
  );
};

export default GanttWidget;
