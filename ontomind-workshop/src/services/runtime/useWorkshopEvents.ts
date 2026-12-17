/**
 * useWorkshopEvents — React Hook
 * 在 Widget 组件中集成事件系统：
 * - 注册 widget 事件
 * - 提供 fire 方法供 DOM 事件处理使用
 * - 自动清理
 */
import { useEffect, useRef, useCallback } from 'react';
import type { WorkshopWidget, WorkshopEvent, TriggerType, WorkshopApp } from '@workshop/types';
import { EventDispatcher } from '../events/EventDispatcher';
import type { EffectContext } from '../events/EffectExecutor';

interface UseWorkshopEventsOptions {
  /** 事件分发器实例 */
  dispatcher: EventDispatcher | null;
  /** 当前 widget */
  widget?: WorkshopWidget;
  /** App 配置 */
  app?: WorkshopApp | null;
  /** 是否启用（默认 true） */
  enabled?: boolean;
}

interface UseWorkshopEventsReturn {
  /** 触发事件 */
  fire: (triggerType: TriggerType, payload?: Record<string, unknown>) => void;
  /** 注册 widget 的 DOM 事件 ref callback */
  registerDomRef: (element: HTMLElement | null) => void;
}

export function useWorkshopEvents(options: UseWorkshopEventsOptions): UseWorkshopEventsReturn {
  const { dispatcher, widget, app, enabled = true } = options;
  const domRef = useRef<HTMLElement | null>(null);

  // 注册 widget 事件
  useEffect(() => {
    if (!dispatcher || !widget || !enabled) return;
    if (widget.events.length === 0) return;

    const sourceId = widget.id;
    dispatcher.register(sourceId, 'widget', widget.events);

    return () => {
      dispatcher.unregister(sourceId);
    };
  }, [dispatcher, widget?.id, widget?.events, enabled]);

  // 注册 app 事件
  useEffect(() => {
    if (!dispatcher || !app || !enabled) return;
    dispatcher.register('app', 'app', app.events || []);

    // 启动自动触发器
    dispatcher.startAutoTriggers(app);

    return () => {
      dispatcher.stopAutoTriggers();
    };
  }, [dispatcher, app?.id, enabled]);

  const fire = useCallback(
    (triggerType: TriggerType, payload?: Record<string, unknown>) => {
      if (!dispatcher || !widget) return;
      dispatcher.fire(triggerType, widget.id, payload);
    },
    [dispatcher, widget?.id],
  );

  const registerDomRef = useCallback(
    (element: HTMLElement | null) => {
      domRef.current = element;
      if (element && widget && dispatcher && widget.events.length > 0) {
        // 绑定 DOM 事件
        const clickEvents = widget.events.filter(e =>
          e.trigger.type === 'on-click' || e.trigger.type === 'on-row-select',
        );
        if (clickEvents.length > 0) {
          element.addEventListener('click', () => {
            dispatcher.fire('on-click', widget.id);
          });
        }
      }
    },
    [dispatcher, widget?.id, widget?.events],
  );

  return { fire, registerDomRef };
}

/**
 * 构建 EffectContext（由 WorkshopRuntime 使用）
 */
export function createEffectContext(
  getVariableValue: (varId: string) => unknown,
  setVariableValue: (varId: string, value: unknown) => void,
  refreshVariable: (varId: string) => Promise<void>,
  refreshAll: () => Promise<void>,
  navigate: (path: string) => void,
  dispatch: React.Dispatch<any>,
): EffectContext {
  return {
    getVariableValue,
    setVariableValue,
    refreshVariable,
    refreshAll,
    navigate,
    openOverlay: (overlayId) => {
      dispatch({ type: 'SET_ACTIVE_OVERLAY', overlayId });
    },
    closeOverlay: (_overlayId) => {
      dispatch({ type: 'SET_ACTIVE_OVERLAY', overlayId: null });
    },
    toggleLayer: (layerId) => {
      // Layer toggle 通过 UPDATE_APP 实现
      console.log('[EventContext] toggleLayer:', layerId);
    },
    switchTheme: (theme) => {
      dispatch({ type: 'UPDATE_APP', partial: { theme } });
    },
    switchLayout: (layoutId) => {
      console.log('[EventContext] switchLayout:', layoutId);
    },
    openApp: (appSlug) => {
      window.open(`/ontomind/workshop/run/${appSlug}`, '_blank');
    },
    closeApp: () => {
      window.close();
    },
    sendToAip: (agentId, prompt) => {
      // 发送到 Agent 分析
      console.log('[EventContext] sendToAip:', agentId, prompt);
    },
  };
}
