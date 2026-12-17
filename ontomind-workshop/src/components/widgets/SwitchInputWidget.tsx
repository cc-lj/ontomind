import React, { useCallback } from 'react';
import { Switch, Typography, Space } from 'antd';
import type { WorkshopWidget, SwitchInputConfig } from '@workshop/types';
import { useWorkshop } from '@workshop/store/WorkshopContext';

const { Text } = Typography;
interface Props { widget: WorkshopWidget; }

const SwitchInputWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as SwitchInputConfig;
  const { dispatch } = useWorkshop();
  const [checked, setChecked] = React.useState(config.defaultValue || false);

  const handleChange = useCallback((v: boolean) => {
    setChecked(v);
    if (config.outputVariableId) {
      dispatch({ type: 'SET_VARIABLE_VALUE', variableId: config.outputVariableId, value: v });
    }
  }, [config.outputVariableId, dispatch]);

  return (
    <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
      <Space>
        {config.uncheckedLabel && <Text style={{ fontSize: 13, color: checked ? '#999' : '#333' }}>{config.uncheckedLabel}</Text>}
        <Switch checked={checked} onChange={handleChange} />
        {config.checkedLabel && <Text style={{ fontSize: 13, color: checked ? '#333' : '#999' }}>{config.checkedLabel}</Text>}
      </Space>
      {config.label && <Text strong style={{ fontSize: 14 }}>{config.label}</Text>}
    </div>
  );
};
export default SwitchInputWidget;
