import React, { createContext, useContext, useReducer, useCallback, useRef } from 'react';
import type { WorkshopApp, WorkshopPage, WorkshopWidget, WorkshopVariable, WorkshopEvent, WidgetType } from '@workshop/types';
import { WIDGET_DEFAULTS } from '@workshop/types';

// ===== State =====
interface WorkshopState {
  app: WorkshopApp | null;
  activePageId: string | null;
  activeOverlayId: string | null;
  selectedWidgetId: string | null;
  selectedSectionId: string | null;
  isDirty: boolean;
  variableValues: Record<string, unknown>;
  isPreviewMode: boolean;
  // 撤销/重做栈
  past: WorkshopApp[];
  future: WorkshopApp[];
  // 本体库数据
  ontologyInfo: { id: string; name: string; ontologyId?: string } | null;
  objectTypes: { id: string; label: string; count: number }[];
}

const initialState: WorkshopState = {
  app: null,
  activePageId: null,
  activeOverlayId: null,
  selectedWidgetId: null,
  selectedSectionId: null,
  isDirty: false,
  variableValues: {},
  isPreviewMode: false,
  past: [],
  future: [],
  ontologyInfo: null,
  objectTypes: [],
};

/** 记录操作前状态（在 reducer 中 app 变更前调用） */
function pushHistory(state: WorkshopState): { past: WorkshopApp[]; future: WorkshopApp[] } {
  if (!state.app) return { past: state.past, future: [] };
  const newPast = [...state.past, JSON.parse(JSON.stringify(state.app))];
  if (newPast.length > 50) newPast.shift();
  return { past: newPast, future: [] };
}

/** 包装 mutation：自动 push history */
function withHistory(state: WorkshopState, mutatedState: WorkshopState): WorkshopState {
  if (!state.app || state.app === mutatedState.app) return mutatedState;
  const hist = pushHistory(state);
  if (mutatedState.past === state.past && mutatedState.future === state.future) {
    return { ...mutatedState, ...hist, isDirty: true };
  }
  return { ...mutatedState, past: hist.past, future: hist.future, isDirty: true };
}

// ===== Actions =====
type WorkshopAction =
  | { type: 'LOAD_APP'; app: WorkshopApp }
  | { type: 'UPDATE_APP'; partial: Partial<WorkshopApp> }
  | { type: 'SET_ACTIVE_PAGE'; pageId: string }
  | { type: 'SET_ACTIVE_OVERLAY'; overlayId: string | null }
  | { type: 'ADD_OVERLAY'; overlay: any }
  | { type: 'DELETE_OVERLAY'; overlayId: string }
  | { type: 'ADD_PAGE'; page: WorkshopPage }
  | { type: 'UPDATE_PAGE'; pageId: string; partial: Partial<WorkshopPage> }
  | { type: 'DELETE_PAGE'; pageId: string }
  | { type: 'DUPLICATE_SECTION'; sectionId: string }
  | { type: 'ADD_SECTION'; pageId: string; section: any }
  | { type: 'UPDATE_SECTION'; sectionId: string; partial: any }
  | { type: 'DELETE_SECTION'; sectionId: string }
  | { type: 'ADD_WIDGET'; sectionId: string; widgetType: WidgetType; overlayId?: string }
  | { type: 'UPDATE_WIDGET'; widgetId: string; partial: Partial<WorkshopWidget>; overlayId?: string }
  | { type: 'DELETE_WIDGET'; widgetId: string; overlayId?: string }
  | { type: 'MOVE_WIDGET'; widgetId: string; targetSectionId: string }
  | { type: 'SELECT_WIDGET'; widgetId: string | null }
  | { type: 'SELECT_SECTION'; sectionId: string | null }
  | { type: 'ADD_VARIABLE'; variable: WorkshopVariable }
  | { type: 'UPDATE_VARIABLE'; variableId: string; partial: Partial<WorkshopVariable> }
  | { type: 'DELETE_VARIABLE'; variableId: string }
  | { type: 'SET_VARIABLE_VALUE'; variableId: string; value: unknown }
  | { type: 'MARK_CLEAN' }
  | { type: 'TOGGLE_PREVIEW' }
  | { type: 'UNDO' }
  | { type: 'REDO' }
  | { type: 'SET_ONTOLOGY'; ontologyInfo: { id: string; name: string; ontologyId?: string } | null; objectTypes: { id: string; label: string; count: number }[] };

/** 需要在变更前保存历史的 action 类型 */
const HISTORY_ACTIONS = new Set([
  'UPDATE_APP', 'ADD_PAGE', 'UPDATE_PAGE', 'DELETE_PAGE',
  'ADD_SECTION', 'UPDATE_SECTION', 'DELETE_SECTION', 'DUPLICATE_SECTION',
  'ADD_WIDGET', 'UPDATE_WIDGET', 'DELETE_WIDGET', 'MOVE_WIDGET',
  'ADD_VARIABLE', 'UPDATE_VARIABLE', 'DELETE_VARIABLE',
  'ADD_OVERLAY', 'DELETE_OVERLAY',
]);

function workshopReducer(state: WorkshopState, action: WorkshopAction): WorkshopState {
  const raw = reduce(state, action);
  // 对 app 变更类 action 自动记录历史
  if (HISTORY_ACTIONS.has(action.type) && raw.app && raw.app !== state.app) {
    const hist = pushHistory(state);
    return { ...raw, past: [...new Set([...hist.past, ...raw.past])].slice(-50), future: raw.future.length ? raw.future : hist.future };
  }
  return raw;
}

function reduce(state: WorkshopState, action: WorkshopAction): WorkshopState {
  switch (action.type) {
    case 'LOAD_APP':
      return { ...state, app: action.app, activePageId: action.app.pages[0]?.id || null, isDirty: false, selectedWidgetId: null, selectedSectionId: null };

    case 'UPDATE_APP':
      return { ...state, app: state.app ? { ...state.app, ...action.partial } : null, isDirty: true };

    case 'SET_ACTIVE_PAGE':
      return { ...state, activePageId: action.pageId, selectedWidgetId: null, selectedSectionId: null };

    case 'ADD_PAGE':
      return state.app
        ? { ...state, app: { ...state.app, pages: [...state.app.pages, action.page] }, isDirty: true }
        : state;

    case 'UPDATE_PAGE':
      return state.app
        ? { ...state, app: { ...state.app, pages: state.app.pages.map(p => p.id === action.pageId ? { ...p, ...action.partial } : p) }, isDirty: true }
        : state;

    case 'DELETE_PAGE':
      return state.app
        ? { ...state, app: { ...state.app, pages: state.app.pages.filter(p => p.id !== action.pageId) }, isDirty: true }
        : state;

    case 'ADD_SECTION':
      return state.app
        ? { ...state, app: { ...state.app, pages: state.app.pages.map(p => p.id === action.pageId ? { ...p, sections: [...p.sections, action.section] } : p) }, isDirty: true }
        : state;

    case 'UPDATE_SECTION':
      return state.app
        ? { ...state, app: { ...state.app, pages: state.app.pages.map(p => ({ ...p, sections: p.sections.map(s => s.id === action.sectionId ? { ...s, ...action.partial } : s) })) }, isDirty: true }
        : state;

    case 'DELETE_SECTION':
      return state.app
        ? { ...state, app: { ...state.app, pages: state.app.pages.map(p => ({ ...p, sections: p.sections.filter(s => s.id !== action.sectionId) })), overlays: (state.app.overlays || []).map(o => ({ ...o, sections: o.sections.filter(s => s.id !== action.sectionId) })) }, isDirty: true, selectedSectionId: state.selectedSectionId === action.sectionId ? null : state.selectedSectionId }
        : state;

    case 'ADD_WIDGET': {
      const widgetId = `widget_${Date.now()}`;
      const titleMap: Record<WidgetType, string> = {
        'object-table': '对象表格', 'object-detail': '对象详情', 'metric-card': '指标卡片',
        'button-group': '按钮组', 'filter-bar': '筛选栏', 'chart': '图表',
        'action-form': '操作表单', 'markdown-text': '文本展示', 'text-input': '文本输入',
        'number-input': '数值输入', 'date-picker': '日期选择', 'switch-input': '开关',
        'enum-selector': '枚举选择器', 'string-selector': '对象选择器', 'image': '图片',
        'pivot-table': '透视表', 'tabs': '标签页', 'map': '地图', 'gantt': '甘特图',
        'graph': '关系图', 'iframe': '内嵌页面',
      };
      const newWidget: WorkshopWidget = {
        id: widgetId, type: action.widgetType, title: titleMap[action.widgetType] || action.widgetType,
        sectionId: action.sectionId, inputVariables: [], outputVariables: [],
        config: { ...WIDGET_DEFAULTS[action.widgetType] } as any, events: [],
      };
      if (action.overlayId) {
        const updatedOverlays = (state.app?.overlays || []).map(o =>
          o.id === action.overlayId ? { ...o, widgets: [...o.widgets, newWidget] } : o
        );
        return state.app ? { ...state, app: { ...state.app, overlays: updatedOverlays }, selectedWidgetId: widgetId, isDirty: true } : state;
      }
      const updatedPages = (state.app?.pages || []).map(p => ({
        ...p, widgets: p.sections.some(s => s.id === action.sectionId) ? [...p.widgets, newWidget] : p.widgets,
      }));
      return state.app ? { ...state, app: { ...state.app, pages: updatedPages }, selectedWidgetId: widgetId, isDirty: true } : state;
    }

    case 'UPDATE_WIDGET':
      return state.app
        ? {
            ...state,
            app: {
              ...state.app,
              pages: state.app.pages.map(p => ({
                ...p,
                widgets: p.widgets.map(w => w.id === action.widgetId ? { ...w, ...action.partial } : w),
              })),
            },
            isDirty: true,
          }
        : state;

    case 'DELETE_WIDGET':
      return state.app
        ? {
            ...state,
            app: {
              ...state.app,
              pages: state.app.pages.map(p => ({
                ...p,
                widgets: p.widgets.filter(w => w.id !== action.widgetId),
              })),
            },
            selectedWidgetId: state.selectedWidgetId === action.widgetId ? null : state.selectedWidgetId,
            isDirty: true,
          }
        : state;

    case 'MOVE_WIDGET':
      return state.app
        ? {
            ...state,
            app: {
              ...state.app,
              pages: state.app.pages.map(p => ({
                ...p,
                widgets: p.widgets.map(w => w.id === action.widgetId ? { ...w, sectionId: action.targetSectionId } : w),
              })),
            },
            isDirty: true,
          }
        : state;

    case 'SELECT_WIDGET':
      return { ...state, selectedWidgetId: action.widgetId, selectedSectionId: null };

    case 'SELECT_SECTION':
      return { ...state, selectedSectionId: action.sectionId, selectedWidgetId: null };

    case 'ADD_VARIABLE':
      return state.app
        ? { ...state, app: { ...state.app, variables: [...state.app.variables, action.variable] }, isDirty: true }
        : state;

    case 'UPDATE_VARIABLE':
      return state.app
        ? { ...state, app: { ...state.app, variables: state.app.variables.map(v => v.id === action.variableId ? { ...v, ...action.partial } : v) }, isDirty: true }
        : state;

    case 'DELETE_VARIABLE':
      return state.app
        ? { ...state, app: { ...state.app, variables: state.app.variables.filter(v => v.id !== action.variableId) }, isDirty: true }
        : state;

    case 'SET_VARIABLE_VALUE':
      return { ...state, variableValues: { ...state.variableValues, [action.variableId]: action.value } };

    case 'SET_ACTIVE_OVERLAY':
      return { ...state, activeOverlayId: action.overlayId };

    case 'ADD_OVERLAY':
      return state.app ? { ...state, app: { ...state.app, overlays: [...(state.app.overlays || []), action.overlay] }, isDirty: true } : state;

    case 'DELETE_OVERLAY':
      return state.app ? { ...state, app: { ...state.app, overlays: (state.app.overlays || []).filter(o => o.id !== action.overlayId) }, activeOverlayId: state.activeOverlayId === action.overlayId ? null : state.activeOverlayId, isDirty: true } : state;

    case 'DUPLICATE_SECTION': {
      if (!state.app) return state;
      const allSections = [...state.app.pages.flatMap(p => p.sections), ...(state.app.overlays || []).flatMap(o => o.sections)];
      const src = allSections.find(s => s.id === action.sectionId);
      if (!src) return state;
      const newSection = { ...src, id: `section_${Date.now()}`, title: `${src.title || '区域'} (副本)`, order: (src.order || 0) + 1 };
      const page = state.app.pages.find(p => p.sections.some(s => s.id === action.sectionId));
      if (page) {
        return { ...state, app: { ...state.app, pages: state.app.pages.map(p => p.id === page.id ? { ...p, sections: [...p.sections, newSection] } : p) }, isDirty: true };
      }
      return state;
    }

    case 'TOGGLE_PREVIEW':
      return { ...state, isPreviewMode: !state.isPreviewMode };

    case 'UNDO': {
      if (state.past.length === 0 || !state.app) return state;
      const prev = state.past[state.past.length - 1];
      const newPast = state.past.slice(0, -1);
      const newFuture = [JSON.parse(JSON.stringify(state.app)), ...state.future].slice(0, 50);
      return { ...state, app: prev, past: newPast, future: newFuture, isDirty: true };
    }

    case 'REDO': {
      if (state.future.length === 0 || !state.app) return state;
      const next = state.future[0];
      const newFuture = state.future.slice(1);
      const newPast = [...state.past, JSON.parse(JSON.stringify(state.app))].slice(-50);
      return { ...state, app: next, past: newPast, future: newFuture, isDirty: true };
    }

    case 'SET_ONTOLOGY':
      return { ...state, ontologyInfo: action.ontologyInfo, objectTypes: action.objectTypes };

    case 'MARK_CLEAN':
      return { ...state, isDirty: false };

    default:
      return state;
  }
}

// ===== Context =====
interface WorkshopContextValue {
  state: WorkshopState;
  dispatch: React.Dispatch<WorkshopAction>;
  // Convenience methods
  addWidget: (sectionId: string, widgetType: WidgetType) => void;
  updateWidget: (widgetId: string, partial: Partial<WorkshopWidget>) => void;
  deleteWidget: (widgetId: string) => void;
  selectWidget: (widgetId: string | null) => void;
  getActivePage: () => WorkshopPage | null;
  getWidget: (widgetId: string) => WorkshopWidget | undefined;
  getVariable: (variableId: string) => WorkshopVariable | undefined;
  getVariableValue: (variableId: string) => unknown;
}

const WorkshopContext = createContext<WorkshopContextValue | null>(null);

export function WorkshopProvider({ children }: { children: React.ReactNode }) {
  const [state, dispatch] = useReducer(workshopReducer, initialState);

  const addWidget = useCallback((sectionId: string, widgetType: WidgetType) => {
    dispatch({ type: 'ADD_WIDGET', sectionId, widgetType });
  }, []);

  const updateWidget = useCallback((widgetId: string, partial: Partial<WorkshopWidget>) => {
    dispatch({ type: 'UPDATE_WIDGET', widgetId, partial });
  }, []);

  const deleteWidget = useCallback((widgetId: string) => {
    dispatch({ type: 'DELETE_WIDGET', widgetId });
  }, []);

  const selectWidget = useCallback((widgetId: string | null) => {
    dispatch({ type: 'SELECT_WIDGET', widgetId });
  }, []);

  const getActivePage = useCallback(() => {
    if (!state.app || !state.activePageId) return null;
    return state.app.pages.find(p => p.id === state.activePageId) || null;
  }, [state.app, state.activePageId]);

  const getWidget = useCallback((widgetId: string) => {
    if (!state.app) return undefined;
    for (const page of state.app.pages) {
      const w = page.widgets.find(w => w.id === widgetId);
      if (w) return w;
    }
    return undefined;
  }, [state.app]);

  const getVariable = useCallback((variableId: string) => {
    return state.app?.variables.find(v => v.id === variableId) || undefined;
  }, [state.app]);

  const getVariableValue = useCallback((variableId: string) => {
    return state.variableValues[variableId];
  }, [state.variableValues]);

  return (
    <WorkshopContext.Provider value={{
      state, dispatch,
      addWidget, updateWidget, deleteWidget, selectWidget,
      getActivePage, getWidget, getVariable, getVariableValue,
    }}>
      {children}
    </WorkshopContext.Provider>
  );
}

export function useWorkshop() {
  const ctx = useContext(WorkshopContext);
  if (!ctx) throw new Error('useWorkshop must be used within WorkshopProvider');
  return ctx;
}

export { workshopReducer, initialState };
export type { WorkshopState, WorkshopAction };
