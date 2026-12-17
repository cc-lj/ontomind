import React, { useCallback } from 'react';
import { DatePicker, Typography } from 'antd';
import dayjs from 'dayjs';
import type { WorkshopWidget, DatePickerConfig } from '@workshop/types';
import { useWorkshop } from '@workshop/store/WorkshopContext';

const { Text } = Typography;
const { RangePicker } = DatePicker;
interface Props { widget: WorkshopWidget; }

const DatePickerWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as DatePickerConfig;
  const { dispatch } = useWorkshop();

  const handleChange = useCallback((_: any, dateStr: string | string[]) => {
    if (config.outputVariableId) {
      dispatch({ type: 'SET_VARIABLE_VALUE', variableId: config.outputVariableId, value: dateStr });
    }
  }, [config.outputVariableId, dispatch]);

  const renderPicker = () => {
    if (config.pickerType === 'range') {
      return <RangePicker onChange={handleChange} style={{ width: '100%' }} placeholder={['开始日期', '结束日期']} />;
    }
    return <DatePicker onChange={handleChange} picker={config.pickerType} style={{ width: '100%' }} placeholder={config.placeholder || '请选择'} />;
  };

  return (
    <div>
      {config.label ? <Text strong style={{ fontSize: 14 }}>{config.label}</Text> : <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>}
      <div style={{ marginTop: 4 }}>{renderPicker()}</div>
    </div>
  );
};
export default DatePickerWidget;
