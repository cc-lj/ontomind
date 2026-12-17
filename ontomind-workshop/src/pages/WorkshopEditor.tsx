import React, { useEffect, useState, useMemo, useRef, useCallback } from 'react';
import { useParams, useNavigate } from 'react-router-dom';
import { Layout, Button, Space, Typography, Spin, message, Dropdown } from 'antd';
import {
  ArrowLeftOutlined, SaveOutlined, EyeOutlined, SendOutlined,
  PlusOutlined,
} from '@ant-design/icons';
import { getMockApp, getMockApps, updateMockApp } from '@workshop/api/mock';
import { WorkshopProvider, useWorkshop } from '@workshop/store/WorkshopContext';
import WidgetPanel from '@workshop/components/WidgetPanel';
import Canvas from '@workshop/components/Canvas';
import OverlayRenderer from '@workshop/components/OverlayRenderer';

/** 确保应用已同步到服务器：遇到 404 时先创建再重试 */
async function ensureAppOnServer(appId: string, appData: any, apiCall: () => Promise<any>): Promise<any> {
  try {
    return await apiCall();
  } catch (e: any) {
    if (e?.response?.status === 404 || e?.status === 404) {
      const { workshopAppApi } = await import('@workshop/api/index');
      const appJson = JSON.stringify(appData);
      await workshopAppApi.create({ ...appData, configJson: appJson } as any);
      return await apiCall();
    }
    throw e;
  }
}
import { WidgetBindingProvider } from '@workshop/components/widgets/RuntimeWidgetContext';
import PropertyPanel from '@workshop/components/PropertyPanel';
import VariableBar from '@workshop/components/VariableBar';
import VersionDialog from '@workshop/components/VersionDialog';
import type { WorkshopApp } from '@workshop/types';

const { Header, Sider, Content } = Layout;

// ===== Inner Editor Component (consumes WorkshopContext) =====
const EditorInner: React.FC = () => {
  const { state, dispatch } = useWorkshop();
  const navigate = useNavigate();
  const [saving, setSaving] = useState(false);
  const [versionOpen, setVersionOpen] = useState(false);
  const [versions, setVersions] = useState<{ id: string; versionNumber: number; changeDescription: string }[]>([]);
  const [versionRefresh, setVersionRefresh] = useState(0);
  const [selectedVersionLabel, setSelectedVersionLabel] = useState<string>('');
  const { appId } = useParams<{ appId: string }>();

  // 刷新版本列表
  const refreshVersions = useCallback(() => setVersionRefresh(v => v + 1), []);

  // Ctrl+Z 撤销 / Ctrl+Y 重做
  useEffect(() => {
    const handler = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key === 'z' && !e.shiftKey) {
        e.preventDefault();
        dispatch({ type: 'UNDO' });
      } else if ((e.ctrlKey || e.metaKey) && (e.key === 'y' || (e.key === 'z' && e.shiftKey))) {
        e.preventDefault();
        dispatch({ type: 'REDO' });
      }
    };
    window.addEventListener('keydown', handler);
    return () => window.removeEventListener('keydown', handler);
  }, [dispatch]);

  // Ctrl+Z / Ctrl+Y 撤销/重做快捷键
  useEffect(() => {
    const handler = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key === 'z' && !e.shiftKey) {
        e.preventDefault();
        dispatch({ type: 'UNDO' });
      } else if ((e.ctrlKey || e.metaKey) && (e.key === 'y' || (e.key === 'z' && e.shiftKey))) {
        e.preventDefault();
        dispatch({ type: 'REDO' });
      }
    };
    window.addEventListener('keydown', handler);
    return () => window.removeEventListener('keydown', handler);
  }, [dispatch]);

  // 自动保存：每 30 秒检查一次，有未保存改动时自动存（只依赖 isDirty，避免频繁重建定时器）
  const stateAppRef = useRef(state.app);
  stateAppRef.current = state.app;
  useEffect(() => {
    if (!state.isDirty) return;
    const timer = setInterval(() => {
      const app = stateAppRef.current;
      if (app) {
        updateMockApp(app.id, app);
        console.log('[Workshop] 自动保存完成');
      }
    }, 30000);
    return () => clearInterval(timer);
  }, [state.isDirty]);

  // 加载版本列表（版本对话框操作后 + 首次加载时刷新）
  useEffect(() => {
    if (!state.app?.id) return;
    import('@workshop/api/index').then(({ workshopAppApi }) => {
      workshopAppApi.getVersions(state.app!.id).then((res: any) => {
        setVersions(res?.data || []);
      }).catch(() => {});
    });
  }, [state.app?.id, versionRefresh]);

  const activePage = useMemo(() => {
    if (!state.app || !state.activePageId) return null;
    return state.app.pages.find(p => p.id === state.activePageId) || null;
  }, [state.app, state.activePageId]);

  const handleSave = async () => {
    if (!state.app) { message.warning('无应用数据可保存'); return; }
    setSaving(true);
    try {
      // 先尝试更新，找不到则直接写 localStorage（保持原 ID 不变）
      let result = updateMockApp(state.app.id, state.app);
      if (!result) {
        // 在 localStorage 中未找到，直接用 state.app 的完整数据覆盖写入
        const STORAGE_KEY = 'ontomind_workshop_apps';
        try {
          const stored = localStorage.getItem(STORAGE_KEY);
          let apps = stored ? JSON.parse(stored) : [];
          if (!Array.isArray(apps)) apps = [];
          const idx = apps.findIndex((a: any) => a.id === state.app!.id);
          if (idx >= 0) {
            apps[idx] = { ...apps[idx], ...state.app, updatedAt: new Date().toISOString() };
          } else {
            apps.unshift(state.app);
          }
          localStorage.setItem(STORAGE_KEY, JSON.stringify(apps));
        } catch { message.error('保存失败：localStorage 写入异常'); }
      }
      dispatch({ type: 'MARK_CLEAN' });
      message.success('应用已保存到本地');
      // 后台同步到 API（含完整 app JSON，不自动创建版本）
      try {
        const { workshopAppApi } = await import('@workshop/api/index');
        const appJson = JSON.stringify(state.app);
        try {
          await workshopAppApi.update(state.app.id, { ...state.app, configJson: appJson } as any);
        } catch (e: any) {
          // PUT 404 → 应用未同步到服务器，先创建再更新
          if (e?.response?.status === 404 || e?.status === 404) {
            await workshopAppApi.create({ ...state.app, configJson: appJson } as any);
            await workshopAppApi.update(state.app.id, { ...state.app, configJson: appJson } as any);
          }
        }
      } catch {}
    } catch (err: any) {
      console.error('[Workshop] Save failed:', err);
      message.error(`保存失败: ${err?.message || '未知错误'}`);
    }
    setSaving(false);
  };

  const handlePreview = () => {
    if (!state.app) return;
    window.open(`/ontomind/workshop/app/${state.app.id}/preview`, '_blank');
  };

  const handlePublish = () => {
    if (!state.app) return;
    navigate(`/workshop/app/${state.app.id}/publish`);
  };

  const handleAddPage = () => {
    const newPage = {
      id: `page_${Date.now()}`,
      title: `页面 ${(state.app?.pages.length || 0) + 1}`,
      sections: [{ id: `section_${Date.now()}`, title: '默认区域', type: 'column' as const, collapsible: false, defaultCollapsed: false, order: 0 }],
      widgets: [],
      layout: { cols: 12, rowHeight: 30, layouts: {} },
      order: (state.app?.pages.length || 0),
    };
    dispatch({ type: 'ADD_PAGE', page: newPage });
    dispatch({ type: 'SET_ACTIVE_PAGE', pageId: newPage.id });
  };

  const handleAddOverlay = (type: 'drawer' | 'modal') => {
    const newOverlay = {
      id: `overlay_${Date.now()}`,
      name: `${type === 'drawer' ? '侧滑面板' : '弹窗'} ${(state.app?.overlays?.length || 0) + 1}`,
      type,
      title: type === 'drawer' ? '侧滑面板' : '弹窗',
      showHeader: true,
      closeOnBackdrop: true,
      backgroundBehind: true,
      position: 'right' as const,
      size: 'medium' as const,
      sections: [{ id: `section_${Date.now()}`, title: '默认区域', type: 'column' as const, collapsible: false, defaultCollapsed: false, order: 0 }],
      widgets: [],
    };
    dispatch({ type: 'ADD_OVERLAY', overlay: newOverlay });
  };

  const overlayItems = (state.app?.overlays || []).map(o => ({
    key: o.id, label: o.name,
    onClick: () => dispatch({ type: 'SET_ACTIVE_OVERLAY', overlayId: o.id }),
  }));

  const pageMenuItems = state.app?.pages.map(p => ({
    key: p.id,
    label: p.title,
    onClick: () => dispatch({ type: 'SET_ACTIVE_PAGE', pageId: p.id }),
  })) || [];

  return (
    <Layout style={{ height: '100vh', overflow: 'hidden' }}>
      {/* Toolbar */}
      <Header style={{
        height: 48, lineHeight: '48px', background: '#0a2540', padding: '0 16px',
        display: 'flex', alignItems: 'center', justifyContent: 'space-between',
      }}>
        <Space>
          <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => navigate('/workshop')} style={{ color: '#fff' }}>
            返回
          </Button>
          <Typography.Text style={{ color: '#fff', fontWeight: 600 }}>
            {state.app?.name || '未命名应用'}
          </Typography.Text>
          <Dropdown menu={{
            items: [
              { key: 'current', label: <span>当前（最新）</span>, onClick: () => setSelectedVersionLabel('') },
              ...versions.map(v => ({
                key: v.id,
                label: <span>v{v.versionNumber}{v.changeDescription ? ` — ${v.changeDescription}` : ''}</span>,
                onClick: () => {
                  setSelectedVersionLabel(`v${v.versionNumber}`);
                  import('@workshop/api/index').then(({ workshopAppApi }) => {
                    workshopAppApi.getVersion(state.app!.id, v.id).then((res: any) => {
                      if (res?.data?.configSnapshot) {
                        try {
                          const restored = JSON.parse(res.data.configSnapshot);
                          dispatch({ type: 'LOAD_APP', app: restored });
                          message.info(`已切换到 v${v.versionNumber}。保存以持久化此版本。`);
                        } catch { message.error('版本数据解析失败'); }
                      }
                    });
                  });
                },
              })),
              ...(versions.length === 0 ? [{ key: 'empty', label: <span style={{ color: '#999' }}>暂无历史版本</span>, disabled: true }] : []),
              { type: 'divider' as const },
              { key: 'save-now', label: '💾 保存当前', onClick: () => handleSave() },
              { key: 'save-new', label: '📦 保存为新版本...', onClick: () => setVersionOpen(true) },
              { key: 'manage', label: '📋 管理所有版本...', onClick: () => setVersionOpen(true) },
            ],
          }} trigger={['click']}>
            <Button size="small" ghost style={{ fontSize: 11 }}>{selectedVersionLabel || `v${versions[0]?.versionNumber || 1}`} ▼</Button>
          </Dropdown>
          {state.isDirty && <Typography.Text style={{ color: '#faad14', fontSize: 12 }}>● 未保存</Typography.Text>}
          <Button size="small" ghost icon={<SaveOutlined />} onClick={handleSave} loading={saving} style={{ marginLeft: 4 }}>
            保存
          </Button>
          <Button size="small" ghost style={{ fontSize: 11 }} onClick={() => { if (state.app) window.open(`/ontomind/workshop/app/${state.app.id}/swrl`, '_blank'); }}>
            📐 SWRL
          </Button>
        </Space>
        <Space>
          <Dropdown menu={{ items: pageMenuItems }} trigger={['click']}>
            <Button size="small" ghost>
              {activePage?.title || '选择页面'} ▼
            </Button>
          </Dropdown>
          <Button size="small" ghost icon={<PlusOutlined />} onClick={handleAddPage}>页面</Button>
          <Dropdown menu={{ items: [
            { key: 'drawer', label: '侧滑面板 (Drawer)', onClick: () => handleAddOverlay('drawer') },
            { key: 'modal', label: '弹窗 (Modal)', onClick: () => handleAddOverlay('modal') },
          ]}} trigger={['click']}>
            <Button size="small" ghost>+ Overlay ▼</Button>
          </Dropdown>
          {overlayItems.length > 0 && (
            <Dropdown menu={{ items: overlayItems }} trigger={['click']}>
              <Button size="small" ghost>
                Overlay: {state.app?.overlays?.find(o => o.id === state.activeOverlayId)?.name || '选择'} ▼
              </Button>
            </Dropdown>
          )}
          <Button size="small" ghost onClick={() => dispatch({ type: 'UNDO' })} title="撤销 Ctrl+Z"
            disabled={state.past.length === 0}>↩</Button>
          <Button size="small" ghost onClick={() => dispatch({ type: 'REDO' })} title="重做 Ctrl+Y"
            disabled={state.future.length === 0}>↪</Button>
          <Button size="small" ghost icon={<EyeOutlined />} onClick={handlePreview}>预览</Button>
          <Button size="small" type="primary" icon={<SendOutlined />} onClick={handlePublish}>发布</Button>
        </Space>
      </Header>

      {/* 3-Column Body */}
      <Layout style={{ flex: 1, overflow: 'hidden' }}>
        {/* Left Panel: Widget Palette + Layers */}
        <Sider width={280} style={{ background: '#fafafa', borderRight: '1px solid #f0f0f0', overflow: 'auto' }}>
          <WidgetPanel />
        </Sider>

        {/* Center: Canvas（WidgetBindingProvider 包裹使变量联动在编辑器中也生效） */}
        <Content style={{ overflow: 'auto', background: '#f0f2f5', padding: 16 }}>
          <WidgetBindingProvider>
            <Canvas />
          </WidgetBindingProvider>
        </Content>

        {/* Right Panel: Property Config */}
        <Sider width={320} style={{ background: '#fafafa', borderLeft: '1px solid #f0f0f0', overflow: 'auto' }}>
          <PropertyPanel />
        </Sider>
      </Layout>

      {/* Overlay 渲染层 */}
      <OverlayRenderer />

      {/* Bottom Bar: Variables */}
      <div style={{ height: 40, background: '#fafafa', borderTop: '1px solid #e8e8e8', padding: '0 16px', display: 'flex', alignItems: 'center' }}>
        <VariableBar />
      </div>

      {/* Version Management Dialog */}
      <VersionDialog open={versionOpen} onClose={() => setVersionOpen(false)}
        appId={state.app?.id || ''}
        configJson={JSON.stringify({ ...state.app, variableValues: undefined })}
        onChange={refreshVersions}
        onRestored={(configJson) => {
          try {
            const restored = JSON.parse(configJson);
            dispatch({ type: 'LOAD_APP', app: restored });
            message.success('版本已恢复，请保存以持久化');
          } catch { message.error('版本数据解析失败'); }
        }} />
    </Layout>
  );
};

// ===== Editor Wrapper (loads app data) =====
const WorkshopEditor: React.FC = () => {
  const { appId } = useParams<{ appId: string }>();
  const [app, setApp] = useState<WorkshopApp | null>(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    if (!appId) return;
    (async () => {
      let data: WorkshopApp | null = getMockApp(appId);
      if (!data) {
        const allLocal = getMockApps();
        data = allLocal.find(a => a.id === appId) || allLocal.find(a => a.pages?.length > 0) || null;
      }
      if (!data) {
        try {
          const { workshopAppApi } = await import('@workshop/api/index');
          const res = await workshopAppApi.get(appId) as any;
          const raw = res?.data || res;
          if (raw?.id) {
            if (typeof raw.configJson === 'string' && raw.configJson.startsWith('{')) {
              try { data = JSON.parse(raw.configJson); } catch { data = raw; }
            } else {
              data = raw;
            }
          }
        } catch {}
      }

      if (data) {
        const normalized = { ...data };
        if (!normalized.pages || normalized.pages.length === 0) {
          normalized.pages = [{
            id: 'page_default', title: '页面 1',
            sections: [{ id: 'section_default', title: '默认区域', type: 'column' as const, collapsible: false, defaultCollapsed: false, order: 0 }],
            widgets: [], layout: { cols: 12, rowHeight: 30, layouts: {} }, order: 0,
          }];
        }
        if (!normalized.variables) normalized.variables = [];
        if (!normalized.layers) normalized.layers = [];
        if (!normalized.overlays) normalized.overlays = [];
        setApp(normalized);
      }
      setLoading(false);
    })();
  }, [appId]);

  if (loading) {
    return <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100vh' }}><Spin size="large" /></div>;
  }

  if (!app) {
    return <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100vh' }}>应用不存在</div>;
  }

  return (
    <WorkshopProvider>
      <EditorMount app={app} />
    </WorkshopProvider>
  );
};

// Component to dispatch LOAD_APP + resolve ontology once
const EditorMount: React.FC<{ app: WorkshopApp }> = ({ app }) => {
  const { dispatch } = useWorkshop();
  useEffect(() => {
    dispatch({ type: 'LOAD_APP', app });
    // 一次性解析本体库信息（避免每个Widget重复调用listPipelineTasks）
    if (app.ontologyModelId) {
      resolveOntology(app.ontologyModelId).then(info => {
        dispatch({ type: 'SET_ONTOLOGY', ontologyInfo: info.ontologyInfo, objectTypes: info.objectTypes });
      });
    }
  }, [app, dispatch]);
  return <EditorInner />;
};

// 解析本体（只调用一次）
async function resolveOntology(modelId: string) {
  try {
    const { listPipelineTasks } = await import('@/api/instantiation');
    const { executeSparqlQuery } = await import('@/api/ontology');
    const tasksResult = await listPipelineTasks({ size: 10000 });
    const tasks = Array.isArray(tasksResult) ? tasksResult : (tasksResult?.content || []);
    const loaded = tasks.filter((t: any) => t.status === 'COMPLETED' || t.status === 'loaded');

    const match = loaded.find((t: any) =>
      (t.instanceId || t.id) === modelId || t.id === modelId
    );
    if (!match) {
      console.warn(`[Workshop] 未匹配本体实例 modelId="${modelId}"`, loaded.map((t: any) => t.instanceId || t.id).slice(0,5));
      return { ontologyInfo: null, objectTypes: [] };
    }

    const ontologyId = match.instanceId || match.ontologyId || match.id;
    const ontologyInfo = {
      id: match.instanceId || match.id,
      name: `${match.tenantName || ''} / ${match.instanceName || '未命名实例'}`,
      ontologyId,
    };

    const sparql = `
      PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
      PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
      SELECT ?type ?label (COUNT(?instance) AS ?count) WHERE {
        ?instance a ?type . FILTER(!isBlank(?instance))
        OPTIONAL { ?type rdfs:label ?label . FILTER(LANG(?label) = '' || LANGMATCHES(LANG(?label), 'zh')) }
      } GROUP BY ?type ?label ORDER BY DESC(?count) LIMIT 50
    `;
    const result = await executeSparqlQuery(ontologyId, sparql);
    const bindings = result?.bindings || [];

    const BUILTIN = ['http://www.w3.org/2002/07/owl#', 'http://www.w3.org/1999/02/22-rdf-syntax-ns#', 'http://www.w3.org/2000/01/rdf-schema#', 'http://www.w3.org/2003/11/swrl#', 'http://www.w3.org/2001/XMLSchema#'];
    const objectTypes = bindings
      .filter((b: any) => {
        const typeVal = b.type || '';
        if (!typeVal) return false;
        if (BUILTIN.some(p => typeVal.startsWith(p))) return false;
        return true;
      })
      .map((b: any) => ({
        id: b.type || '',
        label: b.label || b.type?.split('#').pop()?.split('/').pop() || 'Unknown',
        count: parseInt(b.count || '0', 10),
      }));

    return { ontologyInfo, objectTypes };
  } catch (err: any) {
    console.error('[Workshop] 解析本体失败:', err?.message || err);
    return { ontologyInfo: null, objectTypes: [] };
  }
}

export default WorkshopEditor;
