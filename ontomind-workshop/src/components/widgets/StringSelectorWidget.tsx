import React, { useMemo, useState, useEffect, useCallback } from 'react';
import { Select, Typography, Empty } from 'antd';
import { useOntologyData } from '@workshop/hooks/useOntologyData';
import { useWidgetBinding } from './RuntimeWidgetContext';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import type { WorkshopWidget, StringSelectorConfig } from '@workshop/types';

const { Text } = Typography;
interface Props { widget: WorkshopWidget; }

const StringSelectorWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as StringSelectorConfig;
  const { ontologyInfo, objectTypes, fetchInstances } = useOntologyData();
  const { dispatch } = useWorkshop();
  const [options, setOptions] = useState<{ label: string; value: string }[]>([]);
  const [value, setValue] = useState<unknown>(config.defaultValue);

  // Runtime: 从变量绑定获取选项数据
  const inputVarId = config.inputVariableId || '';
  const { value: boundData, hasBinding } = useWidgetBinding<{ instances: any[] }>(inputVarId);

  // Runtime 模式：从绑定的 ObjectSet 构建选项
  useEffect(() => {
    if (hasBinding && boundData?.instances) {
      const displayProp = config.displayPropertyId || Object.keys(boundData.instances[0]?.properties || {})[0];
      setOptions(boundData.instances.map(item => ({
        label: String(item.properties?.[displayProp] || item.id),
        value: item.id,
      })));
    }
  }, [hasBinding, boundData, config.displayPropertyId]);

  // 编辑器模式：直接查询
  const loadOptions = useCallback(async () => {
    if (hasBinding) return;
    if (!ontologyInfo) return;
    try {
      const r = await fetchInstances(objectTypes[0]?.id || '');
      const displayProp = config.displayPropertyId || 'flightNo';
      setOptions(r.data.map(item => ({
        label: String(item.properties?.[displayProp] || item.id),
        value: item.id,
      })));
    } catch { setOptions([]); }
  }, [fetchInstances, config.displayPropertyId, ontologyInfo, hasBinding]);
  useEffect(() => { loadOptions(); }, [loadOptions]);

  const handleChange = useCallback((v: unknown) => {
    setValue(v);
    // 写入输出变量
    if (config.outputVariableId) {
      const selectedInstance = boundData?.instances?.find((i: any) => i.id === v);
      dispatch({ type: 'SET_VARIABLE_VALUE', variableId: config.outputVariableId, value: selectedInstance || v });
    }
  }, [config.outputVariableId, boundData, dispatch]);

  if (!ontologyInfo && !hasBinding) return <Empty style={{ padding: 16 }} description="未关联本体库" image={Empty.PRESENTED_IMAGE_SIMPLE} />;

  return (
    <div>
      {config.label ? <Text strong style={{ fontSize: 14 }}>{config.label}</Text> : <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>}
      <div style={{ marginTop: 4 }}>
        <Select value={value} onChange={handleChange} placeholder={config.placeholder || '请选择...'} options={options}
          allowClear={config.allowClear} showSearch={config.searchable} style={{ width: '100%' }} optionFilterProp="label" />
      </div>
    </div>
  );
};
export default StringSelectorWidget;
