import React, { useCallback } from 'react';
import { Select, Typography } from 'antd';
import type { WorkshopWidget, EnumSelectorConfig } from '@workshop/types';
import { useWorkshop } from '@workshop/store/WorkshopContext';

const { Text } = Typography;
interface Props { widget: WorkshopWidget; }

const EnumSelectorWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as EnumSelectorConfig;
  const { dispatch } = useWorkshop();
  const [value, setValue] = React.useState<unknown>(config.defaultValue);

  const handleChange = useCallback((v: unknown) => {
    setValue(v);
    if (config.outputVariableId) {
      dispatch({ type: 'SET_VARIABLE_VALUE', variableId: config.outputVariableId, value: v });
    }
  }, [config.outputVariableId, dispatch]);

  const options = config.options.map(opt => ({ label: opt.label, value: opt.value as string }));

  return (
    <div>
      {config.label ? <Text strong style={{ fontSize: 14 }}>{config.label}</Text> : <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>}
      <div style={{ marginTop: 4 }}>
        <Select value={value} onChange={handleChange} placeholder={config.placeholder || '请选择...'} options={options}
          allowClear={config.allowClear} mode={config.multiple ? 'multiple' : undefined}
          showSearch={config.searchable} style={{ width: '100%' }} optionFilterProp="label" />
      </div>
    </div>
  );
};
export default EnumSelectorWidget;
