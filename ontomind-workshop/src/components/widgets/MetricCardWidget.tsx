import React, { useState, useEffect, useCallback } from 'react';
import { Statistic, Card, Typography, Empty, Space } from 'antd';
import { ArrowUpOutlined, ArrowDownOutlined } from '@ant-design/icons';
import type { WorkshopWidget, MetricCardConfig } from '@workshop/types';
import { useOntologyData } from '@workshop/hooks/useOntologyData';
import { useWorkshop } from '@workshop/store/WorkshopContext';

const { Text } = Typography;

interface Props { widget: WorkshopWidget; }

/** 格式化数值 */
function formatValue(value: number | null, fmt: string, decimalPlaces?: number): string | number {
  if (value == null) return '—';
  const dp = decimalPlaces ?? 0;
  switch (fmt) {
    case 'percentage': return `${value.toFixed(dp)}%`;
    case 'duration': return `${value.toFixed(dp)} 分钟`;
    case 'decimal': return value.toFixed(dp);
    case 'currency': return `¥${value.toFixed(dp)}`;
    default: return value % 1 === 0 ? value : value.toFixed(dp);
  }
}

const MetricCardWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as MetricCardConfig;
  const { ontologyInfo, objectTypes, fetchAggregate } = useOntologyData();
  const { state } = useWorkshop();

  // 直接从 WorkshopContext 读取变量（兼容无 WidgetBindingProvider 场景）
  const inputVarId = config.inputVariableId || '';
  const boundValue: any = inputVarId ? state.variableValues[inputVarId] : undefined;
  const hasBinding = !!inputVarId && boundValue != null;

  const [value, setValue] = useState<number | null>(null);
  const [loading, setLoading] = useState(false);

  // Runtime 模式：使用变量绑定值
  useEffect(() => {
    if (hasBinding && boundValue !== undefined && boundValue !== null) {
      if (typeof boundValue === 'number') {
        setValue(boundValue);  // aggregate 变量直接是数字
      } else if (typeof boundValue === 'object' && (boundValue as any).total !== undefined) {
        setValue((boundValue as any).total as number);  // object-set 变量取 total
      } else if (typeof boundValue === 'object' && (boundValue as any).id !== undefined) {
        setValue(null);  // selected-object 不适用，显示空
      } else {
        setValue(Object.keys(boundValue).length);
      }
    }
  }, [hasBinding, boundValue]);

  // 编辑器模式：直接查询
  const loadData = useCallback(async () => {
    if (hasBinding) return;
    if (!ontologyInfo) return;
    setLoading(true);
    try {
      const typeId = objectTypes[0]?.id;
      if (!typeId) { setValue(0); setLoading(false); return; }
      const result = await fetchAggregate(typeId, config.aggregateFunction || 'count');
      setValue(result.value);
    } catch { setValue(0); }
    setLoading(false);
  }, [fetchAggregate, config.aggregateFunction, ontologyInfo, hasBinding]);

  useEffect(() => { loadData(); }, [loadData]);

  if (!ontologyInfo && !hasBinding) {
    return <Empty style={{ padding: 16 }} description="未关联本体库" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
  }

  const fmt = config.format || 'number';
  const boundIsObject = hasBinding && typeof boundValue === 'object' && (boundValue as any)?.id;
  const formatted = boundIsObject ? '↗ 非数值' : formatValue(value, fmt, config.decimalPlaces);
  const trend = config.trend;
  const trendIcon = trend === 'up' ? <ArrowUpOutlined /> : trend === 'down' ? <ArrowDownOutlined /> : null;
  const trendColor = trend === 'up' ? '#cf1322' : trend === 'down' ? '#3f8600' : '#1677ff';
  const displaySuffix = config.suffix || '';

  return (
    <div>
      <div style={{ display: 'flex', alignItems: 'center', marginBottom: 4 }}>
        <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
        {hasBinding && <Text type="secondary" style={{ fontSize: 11, color: '#1677ff', marginLeft: 8 }}>🔗</Text>}
      </div>
      <Card size="small" style={{ minWidth: 140 }} loading={loading && !hasBinding}>
        <Statistic
          title={boundIsObject ? '⚠ 请绑定数值型变量' : (config.prefix || '值')}
          value={formatted}
          suffix={displaySuffix}
          prefix={trendIcon}
          valueStyle={{ color: boundIsObject ? '#faad14' : trendColor, fontSize: 24 }}
        />
        {boundIsObject && <Text type="secondary" style={{ fontSize: 10 }}>当前绑定的是对象，请改为 object-set 或 aggregate 变量</Text>}
        {config.showSparkline && (
          <div style={{ marginTop: 8, height: 30, background: '#f0f5ff', borderRadius: 4, display: 'flex', alignItems: 'flex-end', padding: '2px 4px' }}>
            {Array.from({ length: 12 }, (_, i) => (
              <div key={i} style={{
                flex: 1, margin: '0 1px',
                height: `${20 + Math.random() * 60}%`,
                background: '#1677ff', borderRadius: 2, opacity: 0.6,
              }} />
            ))}
          </div>
        )}
      </Card>
    </div>
  );
};

export default MetricCardWidget;
