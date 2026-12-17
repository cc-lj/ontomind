import React, { useState, useCallback } from 'react';
import { Select, Input, InputNumber, Space, Typography, Collapse, Button, message } from 'antd';
import { SearchOutlined, FilterOutlined, PlusOutlined, ClearOutlined } from '@ant-design/icons';
import type { WorkshopWidget, FilterBarConfig, FilterField } from '@workshop/types';
import { useWorkshop } from '@workshop/store/WorkshopContext';

const { Text } = Typography;
const { Panel } = Collapse;

interface Props { widget: WorkshopWidget; }

const FilterBarWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as FilterBarConfig;
  const { state } = useWorkshop();

  const inputVarId = config.inputVariableId || '';
  const sourceData = inputVarId ? state.variableValues[inputVarId] as any : undefined;

  const [searchText, setSearchText] = useState('');
  const [filterValues, setFilterValues] = useState<Record<string, unknown>>({});
  const [filteredInstances, setFilteredInstances] = useState<any[]>([]);

  // 应用筛选
  const applyFilters = useCallback(() => {
    if (!sourceData?.instances) {
      message.info('暂无数据可筛选');
      return;
    }

    let result = [...sourceData.instances];

    // 文本搜索
    if (searchText) {
      const kw = searchText.toLowerCase();
      result = result.filter(inst =>
        Object.values(inst.properties || {}).some(v =>
          String(v).toLowerCase().includes(kw),
        ),
      );
    }

    // 字段筛选
    for (const [propertyId, val] of Object.entries(filterValues)) {
      if (val == null || val === '') continue;
      result = result.filter(inst => {
        const propVal = inst.properties?.[propertyId];
        if (propVal == null) return false;
        return String(propVal).toLowerCase().includes(String(val).toLowerCase());
      });
    }

    setFilteredInstances(result);
    message.success(`筛选结果: ${result.length} 条`);
  }, [sourceData, searchText, filterValues]);

  // 清除筛选
  const clearFilters = useCallback(() => {
    setSearchText('');
    setFilterValues({});
    setFilteredInstances([]);
  }, []);

  const filters = config.filters || [];

  const updateFilterValue = (propertyId: string, value: unknown) => {
    setFilterValues(prev => ({ ...prev, [propertyId]: value }));
  };

  const renderFilterControl = (filter: FilterField) => {
    const val = filterValues[filter.propertyId];
    switch (filter.type) {
      case 'select':
      case 'enum':
      case 'multi-select':
        return (
          <Select size="small" style={{ minWidth: 120 }} placeholder={filter.label}
            value={val as string} onChange={v => updateFilterValue(filter.propertyId, v)}
            options={filter.options} allowClear mode={filter.type === 'multi-select' ? 'multiple' : undefined} />
        );
      case 'number-range':
        return (
          <Space size={4}>
            <InputNumber size="small" style={{ width: 80 }} placeholder="最小"
              value={val ? (val as [number, number])[0] : undefined}
              onChange={v => updateFilterValue(filter.propertyId, [v, (val as [number,number])?.[1]])} />
            <Text>—</Text>
            <InputNumber size="small" style={{ width: 80 }} placeholder="最大"
              value={val ? (val as [number, number])[1] : undefined}
              onChange={v => updateFilterValue(filter.propertyId, [(val as [number,number])?.[0], v])} />
          </Space>
        );
      case 'date-range':
        return <Input size="small" style={{ width: 200 }} placeholder={`${filter.label} — 日期范围`} />;
      default:
        return (
          <Input size="small" style={{ width: 140 }} placeholder={filter.label}
            value={val as string} onChange={e => updateFilterValue(filter.propertyId, e.target.value)}
            allowClear />
        );
    }
  };

  const content = (
    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
      {config.searchEnabled !== false && (
        <Input placeholder={config.searchPlaceholder || '关键字搜索...'} prefix={<SearchOutlined />}
          value={searchText} onChange={e => setSearchText(e.target.value)} style={{ width: 200 }} size="small" allowClear
          onPressEnter={applyFilters} />
      )}
      {filters.map((filter, idx) => (
        <Space key={idx} size={4}>
          <Text type="secondary" style={{ fontSize: 12 }}>{filter.label}:</Text>
          {renderFilterControl(filter)}
        </Space>
      ))}
      <Space size={4}>
        <Button size="small" type="primary" icon={<FilterOutlined />} onClick={applyFilters}>筛选</Button>
        <Button size="small" icon={<ClearOutlined />} onClick={clearFilters}>清除</Button>
        {config.allowUserAddFilter !== false && (
          <Button size="small" type="dashed" icon={<PlusOutlined />}>添加</Button>
        )}
      </Space>
      {filteredInstances.length > 0 && (
        <Text type="secondary" style={{ fontSize: 12 }}>
          已筛选 {filteredInstances.length} / {sourceData?.total || 0} 条
        </Text>
      )}
    </div>
  );

  if (config.collapsible) {
    return (
      <Collapse ghost size="small">
        <Panel header={<Text strong style={{ fontSize: 14 }}>{widget.title}</Text>} key="f">
          {content}
        </Panel>
      </Collapse>
    );
  }

  return (
    <div>
      <div style={{ display: 'flex', alignItems: 'center', marginBottom: 4 }}>
        <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
        {inputVarId && <Text type="secondary" style={{ fontSize: 11, color: '#1677ff', marginLeft: 8 }}>🔗</Text>}
      </div>
      <div style={{ marginTop: 8 }}>{content}</div>
    </div>
  );
};

export default FilterBarWidget;
