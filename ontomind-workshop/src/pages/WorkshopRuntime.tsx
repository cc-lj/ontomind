import React, { useEffect, useState, useMemo } from 'react';
import { useParams } from 'react-router-dom';
import { Layout, Typography, Spin, Space, Button } from 'antd';
import WidgetRenderer from '@workshop/components/widgets/WidgetRenderer';
import { WorkshopProvider, useWorkshop } from '@workshop/store/WorkshopContext';
import { VariableProvider } from '@workshop/services/runtime/VariableContext';
import { WidgetBindingProvider } from '@workshop/components/widgets/RuntimeWidgetContext';
import VariableAutoResolver from '@workshop/components/widgets/VariableAutoResolver';
import { workshopAppApi } from '@workshop/api/index';
import { getMockApps } from '@workshop/api/mock';
import type { WorkshopApp } from '@workshop/types';

const { Header, Content } = Layout;
const { Text } = Typography;

/** 加载应用：真实 API → mock 降级，需 parse configJson */
async function loadAppBySlug(slug: string): Promise<WorkshopApp | null> {
  try {
    const res = await workshopAppApi.getBySlug(slug) as any;
    const raw = res?.data || res;
    if (raw?.id) {
      if (typeof raw.configJson === 'string' && raw.configJson.startsWith('{')) {
        try {
          const parsed = JSON.parse(raw.configJson);
          if (parsed && parsed.pages) return parsed;
        } catch { /* ignore parse error */ }
      }
      if (raw.pages) return raw;
    }
    throw new Error('API data incomplete');
  } catch {
    const apps = getMockApps();
    return apps.find(a => a.publishedSlug === slug) || null;
  }
}

/** 运行时内容（含变量引擎 + 事件系统） */
const RuntimeInner: React.FC<{ app: WorkshopApp }> = ({ app }) => {
  const { dispatch } = useWorkshop();
  const [activePageId, setActivePageId] = useState<string | null>(null);

  useEffect(() => {
    dispatch({ type: 'LOAD_APP', app });
    setActivePageId(app.pages[0]?.id || null);

    if (app.ontologyModelId) {
      resolveOntologyForRuntime(app.ontologyModelId).then(info => {
        if (info) dispatch({ type: 'SET_ONTOLOGY', ontologyInfo: info.ontologyInfo, objectTypes: info.objectTypes });
      });
    }
  }, [app, dispatch]);

  async function resolveOntologyForRuntime(modelId: string) {
    try {
      const { listPipelineTasks } = await import('@/api/instantiation');
      const { executeSparqlQuery } = await import('@/api/ontology');
      const tasksResult = await listPipelineTasks({ size: 10000 });
      const tasks = Array.isArray(tasksResult) ? tasksResult : (tasksResult?.content || []);
      const loaded = tasks.filter((t: any) => t.status === 'COMPLETED' || t.status === 'loaded');
      const match = loaded.find((t: any) => (t.instanceId || t.id) === modelId || t.id === modelId);
      if (!match) return null;
      const ontologyId = match.instanceId || match.ontologyId || match.id;
      const sparql = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#> SELECT ?type ?label (COUNT(?instance) AS ?count) WHERE { ?instance a ?type . FILTER(!isBlank(?instance)) OPTIONAL { ?type rdfs:label ?label . FILTER(LANG(?label) = '' || LANGMATCHES(LANG(?label), 'zh')) } } GROUP BY ?type ?label ORDER BY DESC(?count) LIMIT 50`;
      const result = await executeSparqlQuery(ontologyId, sparql);
      const bindings = result?.bindings || [];
      const BUILTIN = ['http://www.w3.org/2002/07/owl#', 'http://www.w3.org/1999/02/22-rdf-syntax-ns#', 'http://www.w3.org/2000/01/rdf-schema#', 'http://www.w3.org/2003/11/swrl#', 'http://www.w3.org/2001/XMLSchema#'];
      const objectTypes = bindings.filter((b: any) => { const tv = b.type || ''; return tv && !BUILTIN.some(p => tv.startsWith(p)); }).map((b: any) => ({ id: b.type || '', label: b.label || b.type?.split('#').pop()?.split('/').pop() || 'Unknown', count: parseInt(b.count || '0', 10) }));
      return { ontologyInfo: { id: match.instanceId || match.id, name: `${match.tenantName || ''} / ${match.instanceName || '未命名实例'}`, ontologyId }, objectTypes };
    } catch (e: any) {
      console.error('[Runtime] 本体解析失败:', e?.message);
      return null;
    }
  }

  const activePage = useMemo(() => {
    if (!app || !activePageId) return null;
    return app.pages.find(p => p.id === activePageId) || null;
  }, [app, activePageId]);

  const isDark = app.theme === 'dark';
  const ontologyModelId = app.ontologyModelId || '';

  return (
    <VariableProvider ontologyModelId={ontologyModelId}>
      <Layout style={{ height: '100vh', background: isDark ? '#141414' : '#f0f2f5' }}>
        <Header style={{
          height: 48, lineHeight: '48px',
          background: isDark ? '#1f1f1f' : '#0a2540',
          padding: '0 16px',
          display: 'flex', alignItems: 'center', justifyContent: 'space-between',
        }}>
          <Text style={{ color: '#fff', fontWeight: 600, fontSize: 15 }}>{app.name}</Text>
          <Space>
            {app.pages.map(page => (
              <Button
                key={page.id}
                size="small"
                ghost={!isDark}
                type={activePageId === page.id ? 'primary' : 'default'}
                onClick={() => setActivePageId(page.id)}
              >
                {page.title}
              </Button>
            ))}
          </Space>
        </Header>

        <Content style={{
          padding: 24,
          background: isDark ? '#141414' : '#f0f2f5',
          overflow: 'auto',
        }}>
          <div style={{ maxWidth: 1200, margin: '0 auto' }}>
            <WidgetBindingProvider>
              <VariableAutoResolver />
              {activePage?.sections.map(section => {
              const sectionWidgets = activePage.widgets.filter(w => w.sectionId === section.id);
              return (
                <div key={section.id} style={{
                  marginBottom: 16,
                  background: isDark ? '#1f1f1f' : '#fff',
                  borderRadius: 8,
                  border: isDark ? '1px solid #303030' : '1px solid #e8e8e8',
                }}>
                  {section.title && (
                    <div style={{
                      padding: '8px 16px',
                      background: isDark ? '#262626' : '#fafafa',
                      borderBottom: isDark ? '1px solid #303030' : '1px solid #f0f0f0',
                    }}>
                      <Text strong style={{ fontSize: 14, color: isDark ? '#e8e8e8' : '#333' }}>
                        {section.title}
                      </Text>
                    </div>
                  )}
                  <div style={{ padding: 16 }}>
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                      {sectionWidgets.map(widget => (
                        <div key={widget.id} style={{
                          background: widget.style?.backgroundColor || (isDark ? '#262626' : '#fff'),
                          borderRadius: widget.style?.borderRadius || 8,
                          border: `1px solid ${widget.style?.border || (isDark ? '#303030' : '#f0f0f0')}`,
                          padding: 12,
                          height: widget.style?.height || undefined,
                          width: widget.style?.width || undefined,
                        }}>
                          <WidgetRenderer widget={widget} />
                        </div>
                      ))}
                      {sectionWidgets.length === 0 && (
                        <Text type="secondary" style={{ textAlign: 'center', padding: 24, display: 'block' }}>
                          暂无内容
                        </Text>
                      )}
                    </div>
                  </div>
                </div>
              );
            })}

            {(!activePage?.sections || activePage.sections.length === 0) && (
              <div style={{ textAlign: 'center', padding: 60, color: '#999' }}>
                页面为空 — 请在编辑器中添加布局区域和 Widget
              </div>
            )}
            </WidgetBindingProvider>
          </div>
        </Content>
      </Layout>
    </VariableProvider>
  );
};

/** WorkshopRuntime 入口：加载应用 + 提供 WorkshopProvider */
const WorkshopRuntime: React.FC = () => {
  const { appSlug } = useParams<{ appSlug: string }>();
  const [app, setApp] = useState<WorkshopApp | null>(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    if (!appSlug) return;
    loadAppBySlug(appSlug).then(found => {
      if (found) {
        if (!found.pages || !Array.isArray(found.pages) || found.pages.length === 0) {
          found.pages = [{ id: 'page_default', title: '页面 1', order: 0,
            sections: [{ id: 'section_default', title: '默认区域', type: 'column' as const, collapsible: false, defaultCollapsed: false, order: 0 }],
            widgets: [], layout: { cols: 12, rowHeight: 30, layouts: {} },
          }];
        }
      }
      setApp(found);
      setLoading(false);
    });
  }, [appSlug]);

  if (loading) {
    return (
      <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100vh' }}>
        <Spin size="large" />
      </div>
    );
  }

  if (!app) {
    return (
      <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100vh', flexDirection: 'column', gap: 16 }}>
        <Text type="secondary" style={{ fontSize: 18 }}>应用未找到</Text>
        <Text type="secondary">slug: {appSlug}</Text>
      </div>
    );
  }

  return (
    <WorkshopProvider>
      <RuntimeInner app={app} />
    </WorkshopProvider>
  );
};

export default WorkshopRuntime;
