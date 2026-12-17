import React, { useState, useCallback } from 'react';
import { Button, Space, Typography, message, Modal, Tag } from 'antd';
import type { WorkshopWidget, ButtonGroupConfig } from '@workshop/types';
import { useWidgetBinding, useIsRuntime } from './RuntimeWidgetContext';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import { workshopDataApi } from '@workshop/api/index';
import * as Icons from '@ant-design/icons';

const { Text } = Typography;

const iconMap: Record<string, React.ReactNode> = {
  CheckOutlined: <Icons.CheckOutlined />, CloseOutlined: <Icons.CloseOutlined />,
  EditOutlined: <Icons.EditOutlined />, DeleteOutlined: <Icons.DeleteOutlined />,
  SendOutlined: <Icons.SendOutlined />, RocketOutlined: <Icons.RocketOutlined />,
  WarningOutlined: <Icons.WarningOutlined />, ReloadOutlined: <Icons.ReloadOutlined />,
};

interface Props { widget: WorkshopWidget; }

const ButtonGroupWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as ButtonGroupConfig;
  const { state, dispatch } = useWorkshop();
  const [loading, setLoading] = useState<string | null>(null);
  const [dropHover, setDropHover] = useState(false);
  const isRuntime = useIsRuntime();

  // 获取绑定的上下文变量（用于 Action 参数映射）
  const contextVarId = config.contextVariableId || '';
  const { value: contextValue } = useWidgetBinding(contextVarId);

  const executeAction = useCallback(async (btn: (typeof config.buttons)[0]) => {
    setLoading(btn.actionId);
    try {
      if (isRuntime && btn.actionId) {
        const params = contextValue ? { context: contextValue } : { context: state.variableValues };
        const res = await workshopDataApi.executeAction(btn.actionId, params);
        if ((res as any)?.data?.success !== false && (res as any)?.success !== false) {
          message.success((res as any)?.data?.message || `操作"${btn.label}"执行成功`);
          // 写回后自动刷新全部变量
          for (const key of Object.keys(state.variableValues)) {
            dispatch({ type: 'SET_VARIABLE_VALUE', variableId: key, value: undefined });
          }
        } else {
          message.error((res as any)?.data?.message || `操作"${btn.label}"执行失败`);
        }
      } else {
        await new Promise(resolve => setTimeout(resolve, 500));
        message.success(`操作"${btn.label}"执行成功（模拟）`);
      }
    } catch (err: any) {
      console.error('[ButtonGroup] Action execution failed:', err);
      message.error(`操作"${btn.label}"执行失败: ${err?.message || '网络错误'}`);
    }
    setLoading(null);
  }, [isRuntime, contextValue, dispatch, state.variableValues]);

  const handleClick = useCallback(async (btn: (typeof config.buttons)[0]) => {
    if (btn.confirmationRequired) {
      Modal.confirm({
        title: '确认操作',
        content: btn.confirmationText || `确定执行"${btn.label}"？`,
        onOk: () => executeAction(btn),
      });
    } else {
      await executeAction(btn);
    }
  }, [executeAction]);

  const buttons = config.buttons;

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
        <Space size={4}>
          {isRuntime && <Tag color="blue" style={{ fontSize: 10 }}>API</Tag>}
          {config.isDropZone && (
            <Tag color={dropHover ? 'green' : 'default'} style={{ fontSize: 10 }}>
              {dropHover ? '释放以执行' : '拖入对象'}
            </Tag>
          )}
        </Space>
      </div>
      <div
        style={{ marginTop: 8 }}
        onDragOver={e => { e.preventDefault(); setDropHover(true); }}
        onDragLeave={() => setDropHover(false)}
        onDrop={e => { e.preventDefault(); setDropHover(false); }}
      >
        {!buttons || buttons.length === 0 ? (
          <Text type="secondary" style={{ fontSize: 12 }}>请在事件面板中配置按钮操作</Text>
        ) : (
        <Space direction={config.layout === 'vertical' ? 'vertical' : 'horizontal'} wrap>
          {buttons.map((btn, idx) => (
            <Button
              key={idx}
              type={btn.style === 'primary' || btn.style === 'danger' ? 'primary' : btn.style === 'link' ? 'link' : 'default'}
              danger={btn.style === 'danger'}
              loading={loading === btn.actionId}
              onClick={() => handleClick(btn)}
              icon={btn.icon ? iconMap[btn.icon] : undefined}
              size={config.size || 'middle'}
            >
              {btn.label}
            </Button>
          ))}
        </Space>
        )}
      </div>
    </div>
  );
};

export default ButtonGroupWidget;
