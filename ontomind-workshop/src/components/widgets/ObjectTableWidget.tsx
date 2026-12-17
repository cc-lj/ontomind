import React, { useMemo, useState, useEffect } from 'react';
import { Table, Typography, Empty, Button, Select, Space } from 'antd';
import type { WorkshopWidget, ObjectTableConfig } from '@workshop/types';
import { useOntologyData } from '@workshop/hooks/useOntologyData';
import { useWorkshop } from '@workshop/store/WorkshopContext';

const { Text } = Typography;

interface Props { widget: WorkshopWidget; }

const ObjectTableWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as ObjectTableConfig;
  const { ontologyInfo, objectTypes, loading: ontLoading, fetchInstances } = useOntologyData();
  const { state, dispatch } = useWorkshop();

  const inputVarId = config.inputVariableId || '';
  const boundData = inputVarId ? state.variableValues[inputVarId] as any : undefined;
  const hasBinding = !!inputVarId && boundData != null;
  const [instances, setInstances] = useState<any[]>([]);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(false);
  const [selectedType, setSelectedType] = useState((config as any)._objectTypeId || '');
  const [selectedRowKey, setSelectedRowKey] = useState<string | undefined>();

  // 确定对象类型
  const objectTypeId = useMemo(() => {
    if (selectedType) return selectedType;
    const fromConfig = (config as any)._objectTypeId;
    if (fromConfig) return fromConfig;
    if (objectTypes.length > 0) return objectTypes[0].id;
    return '';
  }, [config, selectedType, objectTypes]);

  // 同步初始对象类型
  useEffect(() => {
    if (objectTypes.length > 0 && !selectedType) {
      const fromConfig = (config as any)._objectTypeId;
      const typeId = fromConfig || objectTypes[0].id;
      setSelectedType(typeId);
      // 同步到 config，使变量快速创建能获取正确的 objectTypeId
      if (!fromConfig) {
        dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { config: { ...widget.config, _objectTypeId: typeId } } as any });
      }
    }
  }, [objectTypes]);

  // Runtime 模式：直接使用绑定的变量数据
  useEffect(() => {
    if (hasBinding && boundData) {
      setInstances(boundData.instances || []);
      setTotal(boundData.total || 0);
      setLoading(false);
    }
  }, [hasBinding, boundData]);

  // 编辑器模式：ontologyInfo 通过 useMemo 已稳定，直接放 deps
  useEffect(() => {
    if (hasBinding) return;
    if (!ontologyInfo || !objectTypeId) return;
    let cancelled = false;
    setLoading(true);
    console.log('[ObjectTable] 加载数据:', { objectTypeId, ontologyId: ontologyInfo?.ontologyId });
    fetchInstances(objectTypeId).then(result => {
      if (cancelled) return;
      console.log('[ObjectTable] 数据返回:', { count: result.data.length, total: result.total });
      setInstances(result.data);
      setTotal(result.total);
      setLoading(false);
    }).catch((err: any) => {
      if (cancelled) return;
      console.error('[ObjectTable] 加载失败:', err?.message);
      setInstances([]); setTotal(0);
      setLoading(false);
    });
    return () => { cancelled = true; };
  }, [objectTypeId, hasBinding, ontologyInfo]);

  // 从实例数据自动推断列
  const columns = useMemo(() => {
    if (config.columns?.length > 0) {
      return config.columns.map(col => ({
        title: col.label,
        dataIndex: col.propertyId,
        key: col.propertyId,
        width: col.width,
        sorter: col.sortable ? (a: any, b: any) =>
          String(a.properties?.[col.propertyId] || '').localeCompare(String(b.properties?.[col.propertyId] || '')) : undefined,
        render: (_: any, record: any) => {
          const val = record.properties?.[col.propertyId];
          if (val == null) return <span style={{ color: '#ccc' }}>—</span>;
          return String(val);
        },
      }));
    }
    // 自动推断
    if (instances.length > 0) {
      const first = instances[0].properties || {};
      const keys = Object.keys(first).slice(0, 8);
      return keys.map(k => ({
        title: k, dataIndex: k, key: k, ellipsis: true,
        render: (_: any, record: any) => {
          const v = record.properties?.[k];
          if (v == null) return <span style={{ color: '#ccc' }}>—</span>;
          return String(v);
        },
      }));
    }
    return [{ title: 'ID', dataIndex: 'id', key: 'id', ellipsis: true, render: (_: any, r: any) => String(r.id) }];
  }, [config.columns, instances]);

  if (!ontologyInfo && !hasBinding) {
    return <Empty style={{ padding: 16 }} description="未关联本体库" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
  }

  if (!objectTypeId && !hasBinding) {
    return <Empty style={{ padding: 16 }} description="本体库中未检测到对象类型" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
  }

  const currentTypeLabel = objectTypes.find(t => t.id === objectTypeId)?.label || objectTypeId;
  const displayLoading = hasBinding ? false : (loading || ontLoading);
  const showTypeSelector = objectTypes.length > 1 && !hasBinding;

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
        <Space>
          <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
          {ontologyInfo && <Text type="secondary" style={{ fontSize: 11 }}>{ontologyInfo.name}</Text>}
          {hasBinding && <Text type="secondary" style={{ fontSize: 11, color: '#1677ff' }}>🔗 变量绑定</Text>}
        </Space>
        <Space size={8}>
          {showTypeSelector && (
            <Select size="small" value={objectTypeId}
              onChange={(v) => {
                setSelectedType(v);
              }}
              style={{ minWidth: 150 }}
              options={objectTypes.map(t => ({ label: `${t.label} (${t.count})`, value: t.id }))}
            />
          )}
        </Space>
      </div>
      <Table size="small" columns={columns} dataSource={instances} rowKey="id"
        loading={displayLoading}
        pagination={{
          pageSize: config.pageSize || 20, total,
          showSizeChanger: true,
          showTotal: (t: number) => `共 ${t} 条`,
        }}
        scroll={{ x: 'max-content' }}
        locale={{ emptyText: instances.length === 0 && !displayLoading ? '暂无数据' : '...' }}
        rowSelection={config.rowSelection !== 'none' ? {
          type: config.rowSelection === 'multiple' ? 'checkbox' : 'radio',
          selectedRowKeys: selectedRowKey ? [selectedRowKey] : [],
          onChange: (keys) => setSelectedRowKey(keys[0] as string),
        } : undefined}
        onRow={(record) => ({
          onClick: () => {
            setSelectedRowKey(record.id);
            // 将选中对象写入 outputVariable，联动 ObjectDetail 等下游 widget
            if (config.outputVariableId) {
              dispatch({ type: 'SET_VARIABLE_VALUE', variableId: config.outputVariableId, value: record });
            }
          },
          style: { cursor: 'pointer' },
        })}
      />
    </div>
  );
};

export default ObjectTableWidget;
