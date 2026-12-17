import React from 'react';
import { Button, Select, Input, Space, Typography, Divider, Empty, Tag, message } from 'antd';
import { PlusOutlined, ThunderboltOutlined, DeleteOutlined } from '@ant-design/icons';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import type { WorkshopEvent, TriggerType, EventEffect } from '@workshop/types';

const { Text } = Typography;

interface Props {
  widgetId: string;
}

const triggerOptions: { label: string; value: TriggerType }[] = [
  { label: '点击 (On Click)', value: 'on-click' },
  { label: '变量变化 (On Change)', value: 'on-change' },
  { label: '页面加载 (On Load)', value: 'on-load' },
  { label: '定时器 (On Timer)', value: 'on-timer' },
  { label: 'Layer 切换', value: 'on-layer-toggle' },
  { label: '行选中 (On Row Select)', value: 'on-row-select' },
  { label: 'Overlay 打开', value: 'on-overlay-open' },
  { label: 'Overlay 关闭', value: 'on-overlay-close' },
  { label: '数据陈旧 (On Data Stale)', value: 'on-data-stale' },
  { label: '拖放 (On Drop)', value: 'on-drop' },
  { label: '应用打开', value: 'on-app-open' },
  { label: '应用关闭', value: 'on-app-close' },
];

// 只列出当前运行时已实现的效果
const effectTypeOptions = [
  { label: '📝 设置变量 (Set Variable)', value: 'set-variable' },
  { label: '🔔 显示通知 (Show Notification)', value: 'show-notification' },
  { label: '🔄 刷新变量 (Refresh Variable)', value: 'refresh-variable' },
  { label: '🔁 刷新全部 (Refresh All)', value: 'refresh-all' },
  { label: '🔮 执行 SWRL 规则', value: 'execute-swrl' },
  { label: '⚡ 执行 Action', value: 'execute-action' },
  { label: '🧭 导航跳转 (Navigate)', value: 'navigate' },
  { label: '🎨 切换主题 (Switch Theme)', value: 'switch-theme' },
  { label: '📋 复制到剪贴板 (Copy)', value: 'copy-to-clipboard' },
];

const EventConfigPanel: React.FC<Props> = ({ widgetId }) => {
  const { state, dispatch, getWidget } = useWorkshop();
  const widget = getWidget(widgetId);
  const events = widget?.events || [];
  const [actionOptions, setActionOptions] = React.useState<{ label: string; value: string; desc: string; status: string }[]>([]);
  const [swrlRuleOptions, setSwrlRuleOptions] = React.useState<{ label: string; value: string }[]>([]);

  // 每次事件变更后自动保存到 localStorage（避免用户忘记点保存而丢失）
  const dispatchAndSave = React.useCallback((action: any) => {
    dispatch(action);
    // 异步自动保存（不阻塞 UI）
    setTimeout(() => {
      const STORAGE_KEY = 'ontomind_workshop_apps';
      try {
        const stored = localStorage.getItem(STORAGE_KEY);
        let apps = stored ? JSON.parse(stored) : [];
        if (!Array.isArray(apps)) apps = [];
        const currentApp = state.app;
        if (!currentApp) return;
        // 需要从 reducer 的最终状态获取，这里用 setTimeout 延迟确保 reducer 已执行
        const idx = apps.findIndex((a: any) => a.id === currentApp.id);
        if (idx >= 0) {
          apps[idx] = { ...apps[idx], ...currentApp, updatedAt: new Date().toISOString() };
        } else {
          apps.unshift(currentApp);
        }
        localStorage.setItem(STORAGE_KEY, JSON.stringify(apps));
      } catch {}
    }, 200);
  }, [state.app]);

  // 变量下拉选项
  const varOptions = (state.app?.variables || []).map(v => ({
    label: `${v.name} [${v.type}]`,
    value: v.id,
  }));

  // 加载可用 Action 列表（来自 SOP 管理页）
  React.useEffect(() => {
    const ontologyId = state.ontologyInfo?.ontologyId || state.app?.ontologyModelId;
    console.log('[EventConfig] 加载Action列表, ontologyId:', ontologyId);
    if (!ontologyId) {
      console.log('[EventConfig] 无 ontologyId，跳过');
      setActionOptions([]);
      return;
    }
    import('@workshop/api/index').then(({ workshopDataApi }) => {
      workshopDataApi.getActions(ontologyId).then((res: any) => {
        const list = res?.data || res || [];
        const actions = Array.isArray(list) ? list : [];
        console.log('[EventConfig] Action列表:', actions.length, actions.map((a: any) => a.name));
        setActionOptions(actions.map((a: any) => ({
          label: a.name,
          value: a.id,
          desc: a.description || '',
          status: a.status || 'DRAFT',
        })));
      }).catch((err: any) => {
        console.error('[EventConfig] 获取Action失败:', err?.message || err);
        setActionOptions([]);
      });
    });

    // 加载 SWRL 规则：从数据库 BusinessRule 表查询（用户手动定义的，非 TDB2 已执行的）
    if (ontologyId) {
      import('@/api/rule').then(({ getRulesByOntology }) => {
        getRulesByOntology(ontologyId).then((rules: any) => {
          const swrlRules = (Array.isArray(rules) ? rules : (rules?.content || []))
            .filter((r: any) => r.type === 'swrl' && r.swrlRule);
          console.log('[EventConfig] DB SWRL规则:', swrlRules.length, swrlRules.map((r: any) => r.name));
          setSwrlRuleOptions(swrlRules.map((r: any) => ({
            label: r.name,
            value: r.id,
          })));
        }).catch(() => setSwrlRuleOptions([]));
      });
    }
  }, [state.ontologyInfo?.ontologyId, state.app?.ontologyModelId]);

  const handleAddEvent = () => {
    const newEvent: WorkshopEvent = {
      id: `evt_${Date.now()}`,
      trigger: { type: 'on-click' },
      effects: [],
    };
    const updatedEvents = [...events, newEvent];
    dispatch({ type: 'UPDATE_WIDGET', widgetId, partial: { events: updatedEvents } });
  };

  const handleUpdateTrigger = (eventId: string, trigger: Partial<WorkshopEvent['trigger']>) => {
    const updated = events.map(e => e.id === eventId ? { ...e, trigger: { ...e.trigger, ...trigger } } : e);
    dispatch({ type: 'UPDATE_WIDGET', widgetId, partial: { events: updated } });
  };

  const handleAddEffect = (eventId: string) => {
    const newEffect: EventEffect = { type: 'set-variable', variableId: '', value: '' };
    const updated = events.map(e => e.id === eventId ? { ...e, effects: [...e.effects, newEffect] } : e);
    dispatch({ type: 'UPDATE_WIDGET', widgetId, partial: { events: updated } });
  };

  const handleRemoveEffect = (eventId: string, effectIdx: number) => {
    const updated = events.map(e => e.id === eventId ? { ...e, effects: e.effects.filter((_, i) => i !== effectIdx) } : e);
    dispatch({ type: 'UPDATE_WIDGET', widgetId, partial: { events: updated } });
  };

  const handleDeleteEvent = (eventId: string) => {
    dispatch({ type: 'UPDATE_WIDGET', widgetId, partial: { events: events.filter(e => e.id !== eventId) } });
  };

  // 保存事件配置到 localStorage
  const saveEvents = () => {
    if (!state.app) return;
    const STORAGE_KEY = 'ontomind_workshop_apps';
    try {
      const stored = localStorage.getItem(STORAGE_KEY);
      let apps = stored ? JSON.parse(stored) : [];
      if (!Array.isArray(apps)) apps = [];
      const idx = apps.findIndex((a: any) => a.id === state.app!.id);
      if (idx >= 0) {
        apps[idx] = { ...apps[idx], pages: state.app.pages, variables: state.app.variables, events: state.app.events, layers: state.app.layers, overlays: state.app.overlays, updatedAt: new Date().toISOString() };
      } else {
        apps.unshift(state.app);
      }
      localStorage.setItem(STORAGE_KEY, JSON.stringify(apps));
      message.success('事件配置已保存');
    } catch { message.error('保存失败'); }
  };

  // 更新某个 effect 的字段
  const updateEffectField = (eventId: string, effectIdx: number, partial: Record<string, unknown>) => {
    const updated = events.map(e => {
      if (e.id !== eventId) return e;
      const newEffects = [...e.effects];
      newEffects[effectIdx] = { ...newEffects[effectIdx], ...partial } as any;
      return { ...e, effects: newEffects };
    });
    dispatch({ type: 'UPDATE_WIDGET', widgetId, partial: { events: updated } });
  };

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
        <Text strong style={{ fontSize: 12, color: '#999' }}>事件列表</Text>
        <Space size={4}>
          <Button size="small" type="primary" onClick={saveEvents} style={{ fontSize: 11 }}>保存事件</Button>
          <Button size="small" type="link" icon={<PlusOutlined />} onClick={handleAddEvent} style={{ fontSize: 12 }}>添加事件</Button>
        </Space>
      </div>

      {events.length === 0 ? (
        <Empty description="暂无事件配置" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ fontSize: 12 }} />
      ) : (
        events.map((event) => (
          <div key={event.id} style={{
            marginBottom: 12, padding: 12, background: '#fff',
            border: '1px solid #f0f0f0', borderRadius: 8,
          }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
              <Space size={4}>
                <ThunderboltOutlined style={{ color: '#faad14', fontSize: 12 }} />
                <Text strong style={{ fontSize: 12 }}>事件</Text>
              </Space>
              <Button size="small" type="text" danger icon={<DeleteOutlined />} onClick={() => handleDeleteEvent(event.id)} />
            </div>

            {/* Trigger */}
            <div style={{ marginBottom: 8 }}>
              <Text type="secondary" style={{ fontSize: 11 }}>触发器 (Trigger)</Text>
              <Select
                size="small"
                value={event.trigger.type}
                onChange={v => handleUpdateTrigger(event.id, { type: v })}
                options={triggerOptions}
                style={{ width: '100%', marginTop: 4 }}
              />
              {event.trigger.type === 'on-timer' && (
                <Input
                  size="small"
                  type="number"
                  placeholder="间隔秒数"
                  value={String(event.trigger.config?.interval || '')}
                  onChange={e => handleUpdateTrigger(event.id, { config: { interval: Number(e.target.value) } })}
                  style={{ marginTop: 4 }}
                />
              )}
              {event.trigger.type === 'on-change' && (
                <Input
                  size="small"
                  placeholder="变量 ID"
                  value={event.trigger.sourceId || ''}
                  onChange={e => handleUpdateTrigger(event.id, { sourceId: e.target.value })}
                  style={{ marginTop: 4 }}
                />
              )}
            </div>

            {/* Effects */}
            <div>
              <Text type="secondary" style={{ fontSize: 11 }}>效果 (Effects)</Text>
              {event.effects.map((effect, idx) => (
                <div key={idx} style={{ marginTop: 4, padding: '6px 8px', background: '#fafafa', borderRadius: 4 }}>
                  <Space direction="vertical" size={4} style={{ width: '100%' }}>
                    <Select
                      size="small"
                      value={effect.type}
                      onChange={v => {
                        const updated = events.map(e => {
                          if (e.id !== event.id) return e;
                          const newEffects = [...e.effects];
                          // 切换类型时保留已有字段
                          newEffects[idx] = { ...newEffects[idx], type: v } as any;
                          return { ...e, effects: newEffects };
                        });
                        dispatch({ type: 'UPDATE_WIDGET', widgetId, partial: { events: updated } });
                      }}
                      options={effectTypeOptions}
                      style={{ width: '100%' }}
                    />
                    {(effect.type === 'set-variable' || effect.type === 'refresh-variable') && (
                      <Select size="small" placeholder="选择变量..."
                        value={(effect as any).variableId || undefined}
                        onChange={v => updateEffectField(event.id, idx, { variableId: v })}
                        style={{ width: '100%' }}
                        options={varOptions}
                        dropdownRender={menu => varOptions.length === 0
                          ? <div style={{ padding: 8 }}><Text type="secondary" style={{ fontSize: 12 }}>暂无变量，请先在底部变量栏创建</Text></div>
                          : menu}
                      />
                    )}
                    {effect.type === 'set-variable' && (
                      <Input size="small" placeholder="要设置的值"
                        value={(effect as any).value || ''}
                        onChange={e => updateEffectField(event.id, idx, { value: e.target.value })} />
                    )}
                    {effect.type === 'execute-action' && (
                      <Space direction="vertical" size={4} style={{ width: '100%' }}>
                        <Select size="small" placeholder="选择要执行的 Action..."
                          value={(effect as any).actionId || undefined}
                          onChange={v => updateEffectField(event.id, idx, { actionId: v })}
                          style={{ width: '100%' }}
                          options={actionOptions.map(a => ({
                            label: a.label,
                            value: a.value,
                            title: a.desc,
                          }))}
                          optionRender={opt => (
                            <>
                              <Text style={{ fontSize: 12 }}>{opt.label}</Text>
                              {actionOptions.find(a => a.value === opt.value)?.desc && (
                                <><br /><Text type="secondary" style={{ fontSize: 10 }}>{actionOptions.find(a => a.value === opt.value)!.desc}</Text></>
                              )}
                            </>
                          )}
                          dropdownRender={menu => actionOptions.length === 0
                            ? <div style={{ padding: 8 }}>
                              <Text type="secondary" style={{ fontSize: 12 }}>暂无 Action。请在 </Text>
                              <a href="/ontomind/action-management" target="_blank" style={{ fontSize: 12 }}>本体Action管理</a>
                              <Text type="secondary" style={{ fontSize: 12 }}> 中创建 SOP。</Text>
                              <br /><Text type="secondary" style={{ fontSize: 10 }}>创建时需将 SOP 关联到当前本体库。</Text>
                            </div>
                            : menu}
                          notFoundContent={<div style={{ padding: 8 }}>
                            <Text type="secondary" style={{ fontSize: 12 }}>暂无匹配的 Action</Text>
                            <br /><a href="/ontomind/action-management" target="_blank" style={{ fontSize: 12 }}>前往创建 →</a>
                          </div>}
                        />
                        {(effect as any).actionId && (
                          <>
                            {actionOptions.find(a => a.value === (effect as any).actionId)?.desc && (
                              <Text type="secondary" style={{ fontSize: 10 }}>📋 {actionOptions.find(a => a.value === (effect as any).actionId)!.desc}</Text>
                            )}
                            <Text type="secondary" style={{ fontSize: 10 }}>💡 执行后自动刷新全部变量，无需手动加刷新效果。</Text>
                          </>
                        )}
                      </Space>
                    )}
                    {effect.type === 'navigate' && (
                      <Input size="small" placeholder="目标路径"
                        value={(effect as any).value || ''}
                        onChange={e => updateEffectField(event.id, idx, { value: e.target.value })} />
                    )}
                    {effect.type === 'show-notification' && (
                      <Space direction="vertical" size={4} style={{ width: '100%' }}>
                        <Input size="small" placeholder="通知消息内容"
                          value={(effect as any).message || ''}
                          onChange={e => updateEffectField(event.id, idx, { message: e.target.value })} />
                        <Select size="small" placeholder="类型" style={{ width: '100%' }}
                          value={(effect as any).notificationType || 'info'}
                          onChange={v => updateEffectField(event.id, idx, { notificationType: v })}
                          options={[
                            { label: '✅ 成功', value: 'success' },
                            { label: '❌ 错误', value: 'error' },
                            { label: '⚠️ 警告', value: 'warning' },
                            { label: 'ℹ️ 信息', value: 'info' },
                          ]} />
                      </Space>
                    )}
                    {effect.type === 'copy-to-clipboard' && (
                      <Select size="small" placeholder="选择要复制的变量..."
                        value={(effect as any).variableId || undefined}
                        onChange={v => updateEffectField(event.id, idx, { variableId: v })}
                        style={{ width: '100%' }}
                        options={varOptions} />
                    )}
                    {effect.type === 'switch-theme' && (
                      <Select size="small" placeholder="主题" style={{ width: '100%' }}
                        value={(effect as any).theme || 'light'}
                        onChange={v => updateEffectField(event.id, idx, { theme: v })}
                        options={[{ label: '☀️ 亮色', value: 'light' }, { label: '🌙 暗色', value: 'dark' }]} />
                    )}
                    {effect.type === 'execute-swrl' && (
                      <Space direction="vertical" size={4} style={{ width: '100%' }}>
                        <Select size="small" mode="multiple" placeholder="选择要执行的 SWRL 规则..."
                          value={(effect as any).ruleIds || []}
                          onChange={v => updateEffectField(event.id, idx, { ruleIds: v })}
                          style={{ width: '100%' }}
                          options={swrlRuleOptions}
                          dropdownRender={menu => swrlRuleOptions.length === 0
                            ? <div style={{ padding: 8 }}>
                              <Text type="secondary" style={{ fontSize: 12 }}>暂无 SWRL 规则</Text>
                              <br /><Text type="secondary" style={{ fontSize: 10 }}>请在 Workshop 顶部菜单 📐 SWRL 中定义规则。</Text>
                            </div>
                            : menu}
                        />
                        <Text type="secondary" style={{ fontSize: 10 }}>💡 执行后自动刷新全部变量</Text>
                      </Space>
                    )}
                    <Button
                      size="small" type="text" danger
                      icon={<DeleteOutlined />}
                      onClick={() => handleRemoveEffect(event.id, idx)}
                      style={{ alignSelf: 'flex-end', fontSize: 11 }}
                    >
                      移除
                    </Button>
                  </Space>
                </div>
              ))}
              <Button
                size="small" type="dashed" icon={<PlusOutlined />}
                onClick={() => handleAddEffect(event.id)}
                style={{ width: '100%', marginTop: 4, fontSize: 11 }}
              >
                添加效果
              </Button>
            </div>
          </div>
        ))
      )}
    </div>
  );
};

export default EventConfigPanel;
