/**
 * RuntimeWidgetContext — 为 Widget 提供变量绑定数据
 *
 * 通过 WorkshopContext.variableValues 实现 Widget 间的数据管道：
 * - ObjectTable 点击行 → SET_VARIABLE_VALUE(variableId, record)
 * - ObjectDetail 读取 variableValues[variableId] → 自动显示
 * - 不区分编辑器和运行时，只要 WidgetBindingProvider 被挂载就生效
 */
import React, { createContext, useContext, useMemo } from 'react';
import { useWorkshop } from '@workshop/store/WorkshopContext';

interface WidgetBindingContextValue {
  variableValues: Record<string, unknown>;
}

const WidgetBindingCtx = createContext<WidgetBindingContextValue>({ variableValues: {} });

export const WidgetBindingProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const { state } = useWorkshop();
  const ctx = useMemo(() => ({
    variableValues: state.variableValues,
  }), [state.variableValues]);

  return (
    <WidgetBindingCtx.Provider value={ctx}>
      {children}
    </WidgetBindingCtx.Provider>
  );
};

/** 获取绑定到指定变量的运行时值 */
export function useWidgetBinding<T = unknown>(variableId: string): {
  value: T | undefined;
  hasBinding: boolean;
} {
  const ctx = useContext(WidgetBindingCtx);
  if (!variableId) {
    return { value: undefined, hasBinding: false };
  }
  const value = ctx.variableValues[variableId] as T | undefined;
  return { value, hasBinding: value !== undefined };
}

/** 获取多个变量的绑定数据 */
export function useWidgetBindings(variableIds: string[]): Record<string, unknown> {
  const ctx = useContext(WidgetBindingCtx);
  if (variableIds.length === 0) return {};
  const result: Record<string, unknown> = {};
  for (const id of variableIds) {
    result[id] = ctx.variableValues[id];
  }
  return result;
}

/** 是否在变量绑定上下文中 */
export function useIsRuntime(): boolean {
  try {
    useContext(WidgetBindingCtx);
    return true;
  } catch { return false; }
}
