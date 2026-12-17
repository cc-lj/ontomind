import React, { useState, useCallback } from 'react';
import { InputNumber, Typography } from 'antd';
import type { WorkshopWidget, NumberInputConfig } from '@workshop/types';
import { useWorkshop } from '@workshop/store/WorkshopContext';

const { Text } = Typography;
interface Props { widget: WorkshopWidget; }

const NumberInputWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as NumberInputConfig;
  const { dispatch } = useWorkshop();
  const [value, setValue] = useState<number | null>(config.defaultValue ?? null);

  const handleChange = useCallback((v: number | null) => {
    setValue(v);
    if (config.outputVariableId) {
      dispatch({ type: 'SET_VARIABLE_VALUE', variableId: config.outputVariableId, value: v });
    }
  }, [config.outputVariableId, dispatch]);

  return (
    <div>
      {config.label ? <Text strong style={{ fontSize: 14 }}>{config.label}</Text> : <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>}
      <div style={{ marginTop: 4 }}>
        <InputNumber value={value} onChange={handleChange} placeholder={config.placeholder} min={config.min} max={config.max} step={config.step || 1} suffix={config.suffix} style={{ width: '100%' }} />
      </div>
    </div>
  );
};
export default NumberInputWidget;
