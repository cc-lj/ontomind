import React, { useState, useCallback } from 'react';
import { Input, Typography } from 'antd';
import type { WorkshopWidget, TextInputConfig } from '@workshop/types';
import { useWorkshop } from '@workshop/store/WorkshopContext';

const { Text } = Typography;
interface Props { widget: WorkshopWidget; }

const TextInputWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as TextInputConfig;
  const { dispatch } = useWorkshop();
  const [value, setValue] = useState(config.defaultValue || '');

  const handleChange = useCallback((e: React.ChangeEvent<HTMLTextAreaElement | HTMLInputElement>) => {
    const newVal = e.target.value;
    setValue(newVal);
    // 写入输出变量
    if (config.outputVariableId) {
      dispatch({ type: 'SET_VARIABLE_VALUE', variableId: config.outputVariableId, value: newVal });
    }
  }, [config.outputVariableId, dispatch]);

  return (
    <div>
      {config.label ? <Text strong style={{ fontSize: 14 }}>{config.label}</Text> : <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>}
      <div style={{ marginTop: 4 }}>
        {config.multiline ? (
          <Input.TextArea value={value} onChange={handleChange} placeholder={config.placeholder} maxLength={config.maxLength} rows={config.rows || 3} />
        ) : (
          <Input value={value} onChange={handleChange} placeholder={config.placeholder} maxLength={config.maxLength} />
        )}
      </div>
    </div>
  );
};
export default TextInputWidget;
