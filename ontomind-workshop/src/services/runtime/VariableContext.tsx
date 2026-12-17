/**
 * VariableContext — React 集成层
 * 将 VariableEngine 与 WorkshopContext 桥接
 * - 引擎初始化时解析所有变量
 * - 变量值变化时 dispatch SET_VARIABLE_VALUE 到 WorkshopContext
 * - 提供 useResolvedVariable Hook
 */
import React, { createContext, useContext, useEffect, useRef, useCallback, useMemo } from 'react';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import { VariableEngine } from '../variable/VariableEngine';
import type { SparqlQueryResult } from '../variable/VariableResolver';
import { workshopDataApi } from '@workshop/api/index';
import { WidgetBindingProvider } from '@workshop/components/widgets/RuntimeWidgetContext';

// ===== Types =====

interface VariableContextValue {
  engine: VariableEngine | null;
  /** 获取变量值 */
  getValue: (varId: string) => unknown;
  /** 手动设置变量值 */
  setValue: (varId: string, value: unknown) => void;
  /** 刷新变量 */
  refreshVariable: (varId: string) => Promise<void>;
  /** 刷新全部 */
  refreshAll: () => Promise<void>;
  isReady: boolean;
}

const VariableContextObj = createContext<VariableContextValue>({
  engine: null,
  getValue: () => undefined,
  setValue: () => {},
  refreshVariable: async () => {},
  refreshAll: async () => {},
  isReady: false,
});

// ===== Provider =====

export const VariableProvider: React.FC<{
  ontologyModelId: string;
  graphUri?: string;
  children: React.ReactNode;
}> = ({ ontologyModelId, graphUri, children }) => {
  const { state, dispatch } = useWorkshop();
  const engineRef = useRef<VariableEngine | null>(null);
  const [isReady, setIsReady] = React.useState(false);

  // 创建 SPARQL 执行函数
  const executeSparql = useCallback(
    async (modelId: string, query: string): Promise<SparqlQueryResult> => {
      const res = await workshopDataApi.executeSparql(modelId, query);
      return res.data;
    },
    [],
  );

  // 获取 Widget 状态
  const getWidgetState = useCallback((widgetId: string) => {
    // 从 app config 中无法直接获取 Widget 运行时状态
    // Widget 组件需要自己通过某些方式报告状态
    // 目前返回 null，由 Widget 组件通过 setValue 写入
    return null;
  }, []);

  // 初始化/重建引擎
  useEffect(() => {
    if (!state.app || !ontologyModelId) return;

    const resolvedGraphUri = graphUri || ontologyModelId;
    const engine = new VariableEngine(
      state.app,
      ontologyModelId,
      resolvedGraphUri,
      executeSparql,
      getWidgetState,
    );

    // 订阅变量变化 → dispatch 到 WorkshopContext
    const unsub = engine.onChange((varId, value) => {
      dispatch({ type: 'SET_VARIABLE_VALUE', variableId: varId, value });
    });

    engineRef.current = engine;

    // 初始化解析
    engine.resolveVariables(state.app.variables)
      .then(() => setIsReady(true))
      .catch(err => console.error('[VariableProvider] Init failed:', err));

    return () => {
      unsub();
      engine.destroy();
      engineRef.current = null;
      setIsReady(false);
    };
  }, [state.app?.id, ontologyModelId, graphUri]);

  const getValue = useCallback((varId: string) => {
    return engineRef.current?.getValue(varId) ?? state.variableValues[varId];
  }, [state.variableValues]);

  const setValue = useCallback((varId: string, value: unknown) => {
    engineRef.current?.setVariableValue(varId, value);
  }, []);

  const refreshVariable = useCallback(async (varId: string) => {
    await engineRef.current?.refreshVariable(varId, state.app || undefined);
  }, [state.app]);

  const refreshAll = useCallback(async () => {
    if (!state.app) return;
    await engineRef.current?.refreshAll(state.app);
  }, [state.app]);

  const ctxValue = useMemo(() => ({
    engine: engineRef.current,
    getValue,
    setValue,
    refreshVariable,
    refreshAll,
    isReady,
  }), [getValue, setValue, refreshVariable, refreshAll, isReady]);

  return (
    <VariableContextObj.Provider value={ctxValue}>
      <WidgetBindingProvider>
        {children}
      </WidgetBindingProvider>
    </VariableContextObj.Provider>
  );
};

// ===== Hooks =====

export function useVariableEngine(): VariableContextValue {
  return useContext(VariableContextObj);
}

/**
 * Widget 组件使用此 Hook 获取绑定变量的值
 * 当变量值变化时自动触发 re-render
 */
export function useResolvedVariable(varId: string): {
  value: unknown;
  status: 'idle' | 'resolved' | 'error';
  isResolved: boolean;
} {
  const { state } = useWorkshop();
  const { engine } = useVariableEngine();

  const value = state.variableValues[varId];
  const status = engine?.getStatus(varId) || 'idle';

  return {
    value,
    status: status as 'idle' | 'resolved' | 'error',
    isResolved: status === 'resolved',
  };
}
