import React, { useMemo, useState, useEffect, useCallback } from 'react';
import { Typography, Empty } from 'antd';
import type { WorkshopWidget, ChartConfig } from '@workshop/types';
import { useOntologyData } from '@workshop/hooks/useOntologyData';
import { useWorkshop } from '@workshop/store/WorkshopContext';

export { CHART_COLORS };
const CHART_COLORS = ['#1677ff', '#52c41a', '#faad14', '#ff4d4f', '#722ed1', '#13c2c2', '#eb2f96', '#fa8c16'];

const { Text } = Typography;
interface Props { widget: WorkshopWidget; }

const ChartWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as ChartConfig;
  const { ontologyInfo, objectTypes, fetchInstances } = useOntologyData();
  const { state } = useWorkshop();
  const [data, setData] = useState<any[]>([]);

  // 直接从 WorkshopContext 读取变量
  const inputVarId = config.inputVariableId || '';
  const boundData = inputVarId ? state.variableValues[inputVarId] as any : undefined;
  const hasBinding = !!inputVarId && boundData != null;

  // Runtime 模式：使用绑定数据
  useEffect(() => {
    if (hasBinding && boundData?.instances) {
      setData(boundData.instances.slice(0, 20));
    }
  }, [hasBinding, boundData]);

  const loadData = useCallback(async () => {
    if (hasBinding) return;
    if (!ontologyInfo) return;
    try {
      const typeId = objectTypes[0]?.id; if (!typeId) return;
      const r = await fetchInstances(typeId);
      setData(r.data.slice(0, 20));
    } catch { setData([]); }
  }, [fetchInstances, ontologyInfo, hasBinding]);

  useEffect(() => { loadData(); }, [loadData]);

  if (!ontologyInfo && !hasBinding) {
    return <Empty style={{ padding: 16 }} description="未关联本体库" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
  }

  // 自动检测数值字段和标签字段
  const sampleProps = data[0]?.properties || {};
  const allKeys = Object.keys(sampleProps);
  const numericKeys = allKeys.filter(k => !isNaN(Number(sampleProps[k])));
  const stringKeys = allKeys.filter(k => isNaN(Number(sampleProps[k])));

  const yField = config.yField || numericKeys[0] || 'count';
  const xField = config.xField || stringKeys[0] || (allKeys[0] || 'id');

  const items = data.map((d: any) => ({
    id: d.id,
    label: String(d.properties?.[xField] || d.id?.split('#').pop() || d.id),
    value: Number(d.properties?.[yField]) || 0,
    ...d.properties,
  })).slice(0, 8);

  const h = config.height || 300;

  const renderChart = () => {
    switch (config.chartType) {
      case 'bar': case 'bar-stacked': return <BarChart items={items} config={config} height={h} />;
      case 'line': case 'line-area': return <LineChart items={items} config={config} height={h} />;
      case 'pie': case 'donut': return <PieChart items={items} config={config} height={h} />;
      case 'scatter': return <ScatterChart items={items} config={config} height={h} />;
      case 'heatmap': return <HeatmapChart items={items} config={config} height={h} />;
      default: return <BarChart items={items} config={config} height={h} />;
    }
  };

  return (
    <div>
      <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
      <div style={{ marginTop: 8 }}>{renderChart()}</div>
      {config.showLegend && items.length > 0 && (
        <div style={{ display: 'flex', justifyContent: 'center', gap: 12, marginTop: 8, flexWrap: 'wrap' }}>
          {items.map((it, i) => (
            <div key={i} style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
              <div style={{ width: 8, height: 8, borderRadius: 2, background: CHART_COLORS[i % CHART_COLORS.length] }} />
              <Text style={{ fontSize: 11, color: '#999' }}>{it.label?.slice(0, 10) || `#${i + 1}`}</Text>
            </div>
          ))}
        </div>
      )}
    </div>
  );
};

// ==== SVG Chart Renderers ====
function BarChart({ items, config, height }: { items: any[]; config: ChartConfig; height: number }) {
  const values = items.map((it: any) => it.value || 0);
  const maxV = Math.max(...values, 1);
  const barW = Math.max(16, Math.min(48, (580 - items.length * 8) / items.length));
  return (
    <div style={{ height, display: 'flex', alignItems: 'flex-end', gap: 4, justifyContent: 'center', padding: '0 8px 24px', borderBottom: '1px solid #f0f0f0' }}>
      {items.map((it: any, i: number) => (
        <div key={i} style={{ flex: '0 0 auto', display: 'flex', flexDirection: 'column', alignItems: 'center', height: '100%', justifyContent: 'flex-end' }}>
          <Text style={{ fontSize: 10, color: '#666' }}>{it.value || '—'}</Text>
          <div style={{ width: barW, height: `${Math.max(5, (it.value / maxV) * 95)}%`, background: CHART_COLORS[i % CHART_COLORS.length], borderRadius: '3px 3px 0 0', minHeight: 2 }} />
          <Text style={{ fontSize: 10, color: '#999', marginTop: 4, transform: 'rotate(-30deg)', transformOrigin: 'top left' }}>{it.label?.slice(0, 12) || `#${i + 1}`}</Text>
        </div>
      ))}
    </div>
  );
}

function LineChart({ items, config, height }: { items: any[]; config: ChartConfig; height: number }) {
  const maxV = Math.max(...items.map((it: any) => it.value || 0), 1);
  const pts = items.map((it: any, i: number) => ({
    x: 40 + (i / Math.max(items.length - 1, 1)) * (580 - 80),
    y: height - 30 - ((it.value / maxV) * (height - 60)),
    v: it.value, label: it.label || '',
  }));
  const pathD = pts.map((p, i) => `${i === 0 ? 'M' : 'L'} ${p.x} ${p.y}`).join(' ');
  const isArea = config.chartType === 'line-area';
  return (
    <svg width="100%" height={height} viewBox={`0 0 620 ${height}`} style={{ maxWidth: '100%' }}>
      <line x1="40" y1={height - 30} x2="580" y2={height - 30} stroke="#f0f0f0" strokeWidth="1" /><line x1="40" y1="10" x2="40" y2={height - 30} stroke="#f0f0f0" strokeWidth="1" />
      {isArea && <path d={`M ${pts[0].x} ${height - 30} L ${pathD} L ${pts[pts.length - 1].x} ${height - 30} Z`} fill="url(#grad)" opacity={0.15} />}
      <defs><linearGradient id="grad" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stopColor="#1677ff" /><stop offset="100%" stopColor="#1677ff" stopOpacity="0" /></linearGradient></defs>
      <path d={pathD} fill="none" stroke="#1677ff" strokeWidth="2.5" strokeLinecap="round" />
      {pts.map((p, i) => (<g key={i}><circle cx={p.x} cy={p.y} r="4" fill="#fff" stroke="#1677ff" strokeWidth="2" /><text x={p.x} y={p.y - 10} textAnchor="middle" fontSize="9" fill="#666">{p.v}</text></g>))}
    </svg>
  );
}

function PieChart({ items, config, height }: { items: any[]; config: ChartConfig; height: number }) {
  const total = items.reduce((s: number, it: any) => s + (it.value || 0), 0) || 1;
  const cx = 300, cy = height / 2, r = Math.min(cy, 150) - 20;
  const isDonut = config.chartType === 'donut';
  let cum = 0;
  const slices = items.map((it: any, i: number) => { const pct = (it.value || 0) / total; const start = cum; cum += pct; return { ...it, pct, start, end: cum, color: CHART_COLORS[i % CHART_COLORS.length] }; });
  const arcPath = (sa: number, ea: number) => {
    const sr = (sa * 360 - 90) * Math.PI / 180, er = (ea * 360 - 90) * Math.PI / 180;
    const x1 = cx + r * Math.cos(sr), y1 = cy + r * Math.sin(sr), x2 = cx + r * Math.cos(er), y2 = cy + r * Math.sin(er);
    const large = ea - sa > 0.5 ? 1 : 0, ir = isDonut ? r * 0.55 : 0;
    if (isDonut) { const ix1 = cx + ir * Math.cos(sr), iy1 = cy + ir * Math.sin(sr), ix2 = cx + ir * Math.cos(er), iy2 = cy + ir * Math.sin(er); return `M ${x1} ${y1} A ${r} ${r} 0 ${large} 1 ${x2} ${y2} L ${ix2} ${iy2} A ${ir} ${ir} 0 ${large} 0 ${ix1} ${iy1} Z`; }
    return `M ${cx} ${cy} L ${x1} ${y1} A ${r} ${r} 0 ${large} 1 ${x2} ${y2} Z`;
  };
  return (<div style={{ textAlign: 'center', height }}><svg width="100%" height={height} viewBox={`0 0 600 ${height}`}>{slices.map((s, i) => (<path key={i} d={arcPath(s.start, s.end)} fill={s.color} opacity={0.85} stroke="#fff" strokeWidth="1.5" />))}{isDonut && <text x={cx} y={cy} textAnchor="middle" dominantBaseline="middle" fontSize="20" fontWeight="bold" fill="#333">{total.toFixed(0)}</text>}</svg></div>);
}

function ScatterChart({ items, config, height }: { items: any[]; config: ChartConfig; height: number }) {
  const maxV = Math.max(...items.map((it: any) => it.value || 0), 1);
  return (<svg width="100%" height={height} viewBox={`0 0 600 ${height}`} style={{ maxWidth: '100%' }}><line x1="50" y1={height - 30} x2="550" y2={height - 30} stroke="#f0f0f0" /><line x1="50" y1="10" x2="50" y2={height - 30} stroke="#f0f0f0" />{items.map((it: any, i: number) => (<circle key={i} cx={50 + (i / Math.max(items.length - 1, 1)) * 500} cy={height - 30 - ((it.value || 0) / maxV) * (height - 50)} r={4 + (it.value / maxV) * 6} fill={CHART_COLORS[i % CHART_COLORS.length]} opacity={0.7} />))}</svg>);
}

function HeatmapChart({ items, config, height }: { items: any[]; config: ChartConfig; height: number }) {
  const rows = 4, cols = 8;
  return (<div style={{ display: 'grid', gridTemplateColumns: `repeat(${cols}, 1fr)`, gap: 2, height, padding: 4, background: '#f5f5f5', borderRadius: 8 }}>{Array.from({ length: rows * cols }, (_, i) => { const v = Math.random(); return (<div key={i} style={{ background: `rgba(22, 119, 255, ${0.15 + v * 0.85})`, borderRadius: 3, display: 'flex', alignItems: 'center', justifyContent: 'center', minHeight: 20 }}><Text style={{ fontSize: 9, color: v > 0.5 ? '#fff' : '#666' }}>{(v * 100).toFixed(0)}</Text></div>); })}</div>);
}

export default ChartWidget;
