/**
 * useWidgetEvents — 让 Widget 事件配置真正生效
 *
 * 在 WidgetRenderer 中对每个 Widget 调用一次，
 * 根据 widget.events 注册触发器并执行 effects。
 *
 * 当前支持的 trigger：
 *   on-click → DOM click 事件
 *   on-load  → 组件挂载时自动触发
 *
 * 当前支持的 effect：
 *   set-variable    → 通过 dispatch(SET_VARIABLE_VALUE) 写入变量
 *   show-notification → message.info/success/error/warning
 *   navigate        → 导航到目标页面
 */
import { useEffect, useRef, useCallback } from 'react';
import { message, Modal, Typography, Descriptions } from 'antd';
import { useNavigate } from 'react-router-dom';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import type { WorkshopWidget } from '@workshop/types';

export function useWidgetEvents(widget: WorkshopWidget, domRef: React.RefObject<HTMLElement | null>) {
  const { state, dispatch } = useWorkshop();
  const navigate = useNavigate();
  const events = widget.events || [];
  const handledRef = useRef<Set<string>>(new Set());

  // 执行单个 effect
  const executeEffect = useCallback(async (effect: any) => {
    switch (effect.type) {
      case 'set-variable':
        if (effect.variableId) {
          dispatch({ type: 'SET_VARIABLE_VALUE', variableId: effect.variableId, value: effect.value });
        }
        break;

      case 'execute-action': {
        if (!effect.actionId) break;
        try {
          const { workshopDataApi } = await import('@workshop/api/index');
          const res = await workshopDataApi.executeAction(effect.actionId, { context: state.variableValues });
          const data = (res as any)?.data;
          if (data?.success !== false && (res as any)?.success !== false) {
            const agentResult = data?.agentResult;
            if (agentResult && agentResult.length > 10) {
              Modal.info({
                title: `🤖 智能体执行: ${data?.actionName || ''}`,
                width: 600,
                content: <div style={{ marginTop: 12, maxHeight: 400, overflow: 'auto', whiteSpace: 'pre-wrap', fontSize: 13, background: '#f6f8fa', padding: 12, borderRadius: 6 }}>
                  {agentResult}
                </div>,
              });
            } else {
              message.success(data?.message || '操作执行成功');
            }
            for (const key of Object.keys(state.variableValues)) {
              dispatch({ type: 'SET_VARIABLE_VALUE', variableId: key, value: undefined });
            }
          } else {
            message.error(data?.message || '操作执行失败');
          }
        } catch { message.error('Action 执行失败'); }
        break;
      }

      case 'navigate':
        if (effect.value) navigate(effect.value);
        break;

      case 'show-notification':
        switch (effect.notificationType) {
          case 'success': message.success(effect.message || ''); break;
          case 'error':   message.error(effect.message || '');   break;
          case 'warning': message.warning(effect.message || ''); break;
          case 'info':
          default:        message.info(effect.message || '');
        }
        break;

      case 'copy-to-clipboard':
        if (effect.variableId) {
          const val = state.variableValues[effect.variableId];
          try {
            await navigator.clipboard.writeText(typeof val === 'string' ? val : JSON.stringify(val));
            message.success('已复制到剪贴板');
          } catch { message.error('复制失败'); }
        }
        break;

      case 'refresh-variable':
        if (effect.variableId) {
          // 清空变量值，触发 VariableAutoResolver 重新解析
          dispatch({ type: 'SET_VARIABLE_VALUE', variableId: effect.variableId, value: undefined });
        }
        break;

      case 'refresh-all':
        // 清空所有变量值
        for (const key of Object.keys(state.variableValues)) {
          dispatch({ type: 'SET_VARIABLE_VALUE', variableId: key, value: undefined });
        }
        break;

      case 'execute-swrl': {
        if (!effect.ruleIds || effect.ruleIds.length === 0) break;
        try {
          const { workshopDataApi } = await import('@workshop/api/index');
          const ontologyId = state.ontologyInfo?.ontologyId || state.app?.ontologyModelId;
          if (!ontologyId) { message.error('未关联本体库'); break; }
          const res = await workshopDataApi.executeSwrl(ontologyId, effect.ruleIds) as any;
          const data = (res as any)?.data;
          if (data?.success) {
            // BC 推理结果对话框
            Modal.info({
              title: '🔮 SWRL 推理结果',
              width: 500,
              content: (
                <div style={{ marginTop: 16 }}>
                  <Descriptions size="small" column={1} bordered>
                    <Descriptions.Item label="应用规则数">{data.appliedRules} / {data.totalRules}</Descriptions.Item>
                    <Descriptions.Item label="推断三元组">{data.inferredTriples ?? 'N/A'}</Descriptions.Item>
                    {data.ruleNames && (<Descriptions.Item label="规则列表">{data.ruleNames?.join?.('、') || String(data.ruleNames)}</Descriptions.Item>)}
                  </Descriptions>
                  <div style={{ marginTop: 12, padding: 8, background: '#f6ffed', borderRadius: 4 }}>
                    <Typography.Text style={{ fontSize: 12, color: '#52c41a' }}>{data.message}</Typography.Text>
                  </div>
                </div>
              ),
            });
            for (const key of Object.keys(state.variableValues)) {
              dispatch({ type: 'SET_VARIABLE_VALUE', variableId: key, value: undefined });
            }
          } else {
            message.error(data?.message || 'SWRL 规则执行失败');
          }
        } catch { message.error('SWRL 规则执行失败'); }
        break;
      }

      case 'open-overlay':
        if (effect.overlayId) {
          dispatch({ type: 'SET_ACTIVE_OVERLAY', overlayId: effect.overlayId });
        }
        break;

      case 'close-overlay':
        dispatch({ type: 'SET_ACTIVE_OVERLAY', overlayId: null });
        break;

      case 'switch-theme':
        if (effect.theme) {
          dispatch({ type: 'UPDATE_APP', partial: { theme: effect.theme } });
        }
        break;

      default:
        // unsupported effect in editor mode
        break;
    }
  }, [dispatch, navigate, state.variableValues]);

  // 执行事件的所有 effects
  const executeEvent = useCallback((evt: any) => {
    if (!evt.effects || evt.effects.length === 0) return;
    // 按 order 排序后依次执行
    const sorted = [...evt.effects].sort((a: any, b: any) => (a.order || 0) - (b.order || 0));
    sorted.forEach(effect => executeEffect(effect));
  }, [executeEffect]);

  // 注册触发器
  useEffect(() => {
    const el = domRef.current;
    if (!el || events.length === 0) return;

    const cleanupFns: (() => void)[] = [];

    for (const evt of events) {
      switch (evt.trigger.type) {
        case 'on-click': {
          const handler = (_e: MouseEvent) => {
            executeEvent(evt);
          };
          el.addEventListener('click', handler);
          cleanupFns.push(() => el.removeEventListener('click', handler));
          break;
        }

        case 'on-load': {
          setTimeout(() => executeEvent(evt), 100);
          break;
        }

        default:
          break;
      }
    }

    return () => { cleanupFns.forEach(fn => fn()); handledRef.current.clear(); };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [events, widget.id, executeEvent]);
}
