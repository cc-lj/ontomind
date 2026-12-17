import React, { useState, useCallback } from 'react';
import { Form, Input, Select, Button, Typography, message, Modal, Spin } from 'antd';
import type { WorkshopWidget, ActionFormConfig } from '@workshop/types';
import { useWidgetBinding, useIsRuntime } from './RuntimeWidgetContext';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import { workshopDataApi } from '@workshop/api/index';

const { Text } = Typography;

interface Props { widget: WorkshopWidget; }

const ActionFormWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as ActionFormConfig;
  const { state, dispatch } = useWorkshop();
  const [loading, setLoading] = useState(false);
  const [formVisible, setFormVisible] = useState(config.displayMode === 'inline');
  const [form] = Form.useForm();
  const isRuntime = useIsRuntime();

  // 获取绑定的上下文变量
  const contextVarId = config.contextVariableId || '';
  const { value: contextValue } = useWidgetBinding(contextVarId);

  const handleSubmit = useCallback(async () => {
    const values = await form.validateFields();
    setLoading(true);
    try {
      if (isRuntime && config.actionId) {
        const params = { ...values, context: contextValue || state.variableValues };
        const res = await workshopDataApi.executeAction(config.actionId, params);
        if ((res as any)?.data?.success !== false && (res as any)?.success !== false) {
          message.success(config.successMessage || (res as any)?.data?.message || '操作执行成功');
          form.resetFields();
          if (config.displayMode === 'modal') setFormVisible(false);
          // 写回后自动刷新全部变量
          for (const key of Object.keys(state.variableValues)) {
            dispatch({ type: 'SET_VARIABLE_VALUE', variableId: key, value: undefined });
          }
        } else {
          message.error((res as any)?.data?.message || '操作执行失败');
        }
      } else {
        await new Promise(resolve => setTimeout(resolve, 500));
        message.success('操作执行成功（模拟）');
        form.resetFields();
        if (config.displayMode === 'modal') setFormVisible(false);
      }
    } catch (err: any) {
      if (err?.errorFields) return; // 表单校验失败
      message.error(`操作执行失败: ${err?.message || '未知错误'}`);
    }
    setLoading(false);
  }, [form, isRuntime, config, contextValue]);

  const formContent = (
    <Form form={form} layout="vertical" size="small">
      <Form.Item name="reason" label="原因" rules={[{ required: true, message: '请输入操作原因' }]}>
        <Input.TextArea rows={2} placeholder="请输入操作原因..." />
      </Form.Item>
      <Form.Item name="severity" label="级别" rules={[{ required: true, message: '请选择级别' }]}>
        <Select options={[
          { label: 'High', value: 'high' },
          { label: 'Medium', value: 'medium' },
          { label: 'Low', value: 'low' },
        ]} />
      </Form.Item>
      <Button type="primary" onClick={handleSubmit} loading={loading} block>
        {config.submitLabel || '提交'}
      </Button>
    </Form>
  );

  return (
    <div>
      <div style={{ display: 'flex', alignItems: 'center', marginBottom: 4 }}>
        <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
        {isRuntime && <Text type="secondary" style={{ fontSize: 11, color: '#1677ff', marginLeft: 8 }}>API</Text>}
      </div>
      <div style={{ marginTop: 8 }}>
        {config.displayMode === 'inline' ? (
          formContent
        ) : (
          <>
            <Button type="primary" onClick={() => setFormVisible(true)}>
              {config.submitLabel || '打开表单'}
            </Button>
            <Modal
              title={widget.title}
              open={formVisible}
              onCancel={() => setFormVisible(false)}
              footer={null}
              destroyOnClose
            >
              <div style={{ marginTop: 16 }}>{formContent}</div>
            </Modal>
          </>
        )}
      </div>
    </div>
  );
};

export default ActionFormWidget;
