/**
 * 事件分发器 (Event Dispatcher)
 * 管理 Workshop 事件的注册、触发、条件求值、效果链执行
 *
 * 设计模式：
 * - 事件注册：每个 source (app/widget) 注册其事件列表
 * - 触发分发：source 调用 fire(triggerType, sourceId, payload)
 * - 条件求值：检查 event.condition (variableId op value)
 * - 效果链：按 event.order 顺序执行 effects
 */
import type { WorkshopEvent, TriggerType, EventCondition, WorkshopApp } from '@workshop/types';
import { executeEffect } from './EffectExecutor';
import type { EffectContext } from './EffectExecutor';

type TriggerSource = 'app' | 'widget' | 'overlay';

interface EventRegistration {
  sourceId: string;
  source: TriggerSource;
  events: WorkshopEvent[];
}

interface EventPayload {
  [key: string]: unknown;
}

export class EventDispatcher {
  // 按 triggerType → sourceId → events 组织
  private registry = new Map<TriggerType, Map<string, WorkshopEvent[]>>();
  private context: EffectContext;
  private timers: ReturnType<typeof setInterval>[] = [];
  private variableWatchers: (() => void)[] = [];

  constructor(context: EffectContext) {
    this.context = context;
  }

  /** 注册一个 source 的所有事件 */
  register(sourceId: string, source: TriggerSource, events: WorkshopEvent[]): void {
    if (!events || events.length === 0) return;

    // 按 triggerType 分组注册
    for (const event of events) {
      const triggerType = event.trigger.type;
      if (!this.registry.has(triggerType)) {
        this.registry.set(triggerType, new Map());
      }
      const sourceMap = this.registry.get(triggerType)!;
      const existing = sourceMap.get(sourceId) || [];
      sourceMap.set(sourceId, [...existing, event]);
    }
  }

  /** 取消注册一个 source 的所有事件 */
  unregister(sourceId: string): void {
    for (const [, sourceMap] of this.registry) {
      sourceMap.delete(sourceId);
    }
  }

  /** 手动触发一个事件类型（来自 DOM 事件或代码触发） */
  async fire(triggerType: TriggerType, sourceId: string, payload?: EventPayload): Promise<void> {
    const sourceMap = this.registry.get(triggerType);
    if (!sourceMap) return;

    const events = sourceMap.get(sourceId);
    if (!events || events.length === 0) return;

    // 按 order 排序执行
    const sorted = [...events].sort((a, b) => (a.order || 0) - (b.order || 0));

    for (const event of sorted) {
      // 检查条件
      if (event.condition && !this.evaluateCondition(event.condition)) {
        continue;
      }

      // 执行效果链（顺序执行）
      for (const effect of event.effects) {
        try {
          await executeEffect(effect, this.context);
        } catch (err) {
          console.error(`[EventDispatcher] Effect execution failed for event ${event.id}:`, err);
        }
      }
    }
  }

  /** 启动自动触发器（定时器、变量监听、生命周期） */
  startAutoTriggers(app: WorkshopApp): void {
    // 1. on-load / on-app-open
    this.fireAppLifecycle(app);

    // 2. on-timer triggers
    this.setupTimers(app);

    // 3. on-change (variable watch) triggers
    this.setupVariableWatchers(app);
  }

  /** 停止所有自动触发器 */
  stopAutoTriggers(): void {
    for (const timer of this.timers) {
      clearInterval(timer);
    }
    this.timers = [];
    for (const unwatch of this.variableWatchers) {
      unwatch();
    }
    this.variableWatchers = [];
  }

  /** 销毁 */
  destroy(): void {
    this.stopAutoTriggers();
    this.registry.clear();
  }

  // ===== Private =====

  private evaluateCondition(condition: EventCondition): boolean {
    const { variableId, operator, value } = condition;
    const currentValue = this.context.getVariableValue(variableId);

    switch (operator) {
      case 'eq':
        return currentValue === value;
      case 'neq':
        return currentValue !== value;
      case 'gt':
        return Number(currentValue) > Number(value);
      case 'lt':
        return Number(currentValue) < Number(value);
      case 'contains':
        return String(currentValue || '').includes(String(value || ''));
      case 'empty':
        return currentValue == null || currentValue === '' ||
               (Array.isArray(currentValue) && currentValue.length === 0);
      case 'not-empty':
        return currentValue != null && currentValue !== '' &&
               (!Array.isArray(currentValue) || currentValue.length > 0);
      default:
        return true;
    }
  }

  private fireAppLifecycle(app: WorkshopApp): void {
    // 触发 app 级别和所有 widget 的 on-load / on-app-open 事件
    const lifecycleTypes: TriggerType[] = ['on-load', 'on-app-open'];

    for (const triggerType of lifecycleTypes) {
      const sourceMap = this.registry.get(triggerType);
      if (!sourceMap) continue;

      for (const [sourceId, events] of sourceMap) {
        for (const event of events) {
          if (event.condition && !this.evaluateCondition(event.condition)) continue;
          // 微任务延迟执行，确保 DOM 就绪
          Promise.resolve().then(async () => {
            for (const effect of event.effects) {
              try {
                await executeEffect(effect, this.context);
              } catch (err) {
                console.error(`[EventDispatcher] Lifecycle effect error:`, err);
              }
            }
          });
        }
      }
    }
  }

  private setupTimers(app: WorkshopApp): void {
    // 扫描所有 on-timer 事件并设置定时器
    for (const [, sourceMap] of this.registry) {
      for (const [, events] of sourceMap) {
        for (const event of events) {
          if (event.trigger.type !== 'on-timer') continue;
          const interval = (event.trigger.config?.interval as number) || 60;
          const timer = setInterval(async () => {
            if (event.condition && !this.evaluateCondition(event.condition)) return;
            for (const effect of event.effects) {
              try {
                await executeEffect(effect, this.context);
              } catch (err) {
                console.error('[EventDispatcher] Timer effect error:', err);
              }
            }
          }, interval * 1000);
          this.timers.push(timer);
        }
      }
    }
  }

  private setupVariableWatchers(app: WorkshopApp): void {
    // on-change 监听由 VariableEngine.onChange 提供，此处注册占位
    // 实际的变量监听在 VariableContext 中与引擎集成
  }
}
