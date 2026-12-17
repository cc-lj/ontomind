import React, { useMemo, useState, useEffect } from 'react';
import { Table, Typography, Empty, Select, Space } from 'antd';
import type { WorkshopWidget, PivotTableConfig } from '@workshop/types';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import { useOntologyData } from '@workshop/hooks/useOntologyData';

const { Text } = Typography;
interface Props { widget: WorkshopWidget; }

const PivotTableWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as PivotTableConfig;
  const { ontologyInfo, objectTypes, fetchInstances } = useOntologyData();
  const { state, dispatch } = useWorkshop();
  const [data, setData] = useState<any[]>([]);
  const [selectedType, setSelectedType] = useState((config as any)._objectTypeId || '');

  // 变量绑定：直接从 WorkshopContext 读取（兼容无 WidgetBindingProvider 场景）
  const inputVarId = config.inputVariableId || '';
  const boundData = inputVarId ? state.variableValues[inputVarId] as any : undefined;
  const hasBinding = !!inputVarId && boundData != null;

  // 确定对象类型
  const objectTypeId = useMemo(() => {
    // selectedType 优先于 config._objectTypeId，确保用户切换类型时立即生效
    if (selectedType) return selectedType;
    if ((config as any)._objectTypeId) return (config as any)._objectTypeId;
    if (objectTypes.length > 0) return objectTypes[0].id;
    return '';
  }, [config, selectedType, objectTypes]);

  // 同步初始类型到 config
  useEffect(() => {
    if (objectTypes.length > 0 && !selectedType && !(config as any)._objectTypeId) {
      const typeId = objectTypes[0].id;
      setSelectedType(typeId);
      dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { config: { ...widget.config, _objectTypeId: typeId } } as any });
    }
  }, [objectTypes]);

  // Runtime: 使用变量数据
  useEffect(() => {
    if (hasBinding && boundData?.instances) {
      setData(boundData.instances);
    }
  }, [hasBinding, boundData]);

  // Editor fallback
  useEffect(() => {
    if (hasBinding) return;
    if (!ontologyInfo) return;
    if (!objectTypeId) return;
    let cancelled = false;
    console.log('[PivotTable] 加载数据:', objectTypeId);
    fetchInstances(objectTypeId).then(r => {
      if (cancelled) return;
      console.log('[PivotTable] 数据:', r.data.length);
      setData(r.data);
    }).catch(() => {});
    return () => { cancelled = true; };
  }, [hasBinding, objectTypeId, ontologyInfo]);

  if (!ontologyInfo && !hasBinding) {
    return <Empty style={{ padding: 16 }} description="未关联本体库" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
  }

  // 透视逻辑
  const rowKeys = config.rows.length > 0
    ? config.rows.map(r => r.propertyId)
    : (data.length > 0 ? Object.keys(data[0]?.properties || {}).slice(0, 1) : ['category']);
  const colKey = config.columns[0]?.propertyId
    || (data.length > 0 ? Object.keys(data[0]?.properties || {})[1] : 'status');

  const pivoted: Record<string, Record<string, number>> = {};
  data.forEach((item: any) => {
    const rowVal = rowKeys.map(k => item.properties?.[k] || '—').join(' / ');
    const colVal = item.properties?.[colKey] || '—';
    if (!pivoted[rowVal]) pivoted[rowVal] = {};
    const existing = pivoted[rowVal][colVal] || 0;
    // 如配置了聚合方式，后面可扩展支持 sum/avg 等
    pivoted[rowVal][colVal] = existing + 1;
  });

  const colVals = [...new Set(data.map((d: any) => d.properties?.[colKey] || '—'))];
  const showRowTotals = config.showRowTotals !== false;
  const showColTotals = config.showColumnTotals !== false;

  // 计算每列合计
  const colTotalRow: Record<string, number> = {};
  if (showColTotals) {
    for (const cv of colVals) {
      colTotalRow[cv] = Object.values(pivoted).reduce((s, row) => s + (Number(row[cv]) || 0), 0);
    }
  }

  const columns = [
    { title: rowKeys.join(' / '), dataIndex: '_row', key: '_row', fixed: 'left' as const, width: 150 },
    ...colVals.map(cv => ({ title: cv, dataIndex: cv, key: cv, align: 'center' as const })),
    ...(showRowTotals ? [{ title: '合计', dataIndex: '_total', key: '_total', align: 'center' as const, width: 80 }] : []),
  ];
  const rows = Object.entries(pivoted).map(([rowLabel, cols]) => {
    const rowTotal = Object.values(cols).reduce((s, v) => s + (Number(v) || 0), 0);
    return { _row: rowLabel, _total: rowTotal, ...cols };
  });
  // 列合计行
  const summaryRow = showColTotals ? { _row: '合计', _total: Object.values(colTotalRow).reduce((s, v) => s + v, 0), ...Object.fromEntries(Object.entries(colTotalRow).map(([k, v]) => [k, v])) } : null;

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 4 }}>
        <Space>
          <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
          {hasBinding && <Text type="secondary" style={{ fontSize: 11, color: '#1677ff' }}>🔗</Text>}
        </Space>
        {!hasBinding && objectTypes.length > 0 && (
          <Select size="small" value={objectTypeId}
            onChange={(v) => {
              setSelectedType(v);
              dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { config: { ...widget.config, _objectTypeId: v } } as any });
            }}
            style={{ minWidth: 150 }}
            options={objectTypes.map(t => ({ label: `${t.label} (${t.count})`, value: t.id }))}
          />
        )}
      </div>
      <Table size="small" columns={columns} dataSource={rows} rowKey="_row"
        pagination={rows.length > 20 ? { pageSize: 20 } : false}
        scroll={{ x: 'max-content' }} style={{ marginTop: 8 }} bordered
        summary={summaryRow ? () => (
          <Table.Summary.Row>
            <Table.Summary.Cell index={0}><Text strong>合计</Text></Table.Summary.Cell>
            {colVals.map((cv, i) => (
              <Table.Summary.Cell key={cv} index={i + 1} align="center">
                <Text strong>{colTotalRow[cv] || 0}</Text>
              </Table.Summary.Cell>
            ))}
            {showRowTotals && <Table.Summary.Cell index={colVals.length + 1} align="center"><Text strong>{summaryRow._total}</Text></Table.Summary.Cell>}
          </Table.Summary.Row>
        ) : undefined}
      />
    </div>
  );
};

export default PivotTableWidget;
