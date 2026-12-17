import React, { useEffect, useState, useMemo, useCallback } from 'react';
import { useParams, useNavigate } from 'react-router-dom';
import { Layout, Button, Typography, Spin, Space } from 'antd';
import { ArrowLeftOutlined, EditOutlined, SendOutlined } from '@ant-design/icons';
import { getMockApp, getMockApps } from '@workshop/api/mock';
import { WorkshopProvider, useWorkshop } from '@workshop/store/WorkshopContext';
import { WidgetBindingProvider } from '@workshop/components/widgets/RuntimeWidgetContext';
import WidgetRenderer from '@workshop/components/widgets/WidgetRenderer';
import type { WorkshopApp } from '@workshop/types';

const { Header, Content } = Layout;
const { Text } = Typography;

const WorkshopPreview: React.FC = () => {
  const { appId } = useParams<{ appId: string }>();
  const navigate = useNavigate();
  const [app, setApp] = useState<WorkshopApp | null>(null);
  const [loading, setLoading] = useState(true);
  const [activePageId, setActivePageId] = useState<string | null>(null);

  useEffect(() => {
    if (!appId) return;
    (async () => {
      let data: WorkshopApp | null = getMockApp(appId);
      if (!data) {
        const allLocal = getMockApps();
        data = allLocal.find(a => a.pages?.length > 0) || null;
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
      // 标准化：确保 pages/widgets/variables 等字段存在
      if (data) {
        if (!data.pages || !Array.isArray(data.pages) || data.pages.length === 0) {
          data.pages = [{
            id: 'page_default', title: '页面 1', order: 0,
            sections: [{ id: 'section_default', title: '默认区域', type: 'column' as const, collapsible: false, defaultCollapsed: false, order: 0 }],
            widgets: [], layout: { cols: 12, rowHeight: 30, layouts: {} },
          }];
        }
        if (!data.variables) data.variables = [];
        if (!data.layers) data.layers = [];
        if (!data.overlays) data.overlays = [];
        if (!data.events) data.events = [];
      }
      setApp(data);
      if (data?.pages?.[0]?.id) setActivePageId(data.pages[0].id);
      setLoading(false);
    })();
  }, [appId]);

  const activePage = useMemo(() => {
    if (!app || !activePageId) return null;
    return app.pages.find(p => p.id === activePageId) || null;
  }, [app, activePageId]);

  if (loading) {
    return <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100vh' }}><Spin size="large" /></div>;
  }

  if (!app) {
    return <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100vh' }}>应用不存在</div>;
  }

  return (
    <WorkshopProvider>
    <PreviewContent app={app} activePageId={activePageId} setActivePageId={setActivePageId} appId={appId!} navigate={navigate} />
    </WorkshopProvider>
  );
};

const PreviewContent: React.FC<{
  app: WorkshopApp; activePageId: string | null; setActivePageId: (id: string) => void;
  appId: string; navigate: ReturnType<typeof useNavigate>;
}> = ({ app, activePageId, setActivePageId, appId, navigate }) => {
  // Dispatch LOAD_APP + resolve ontology to populate WorkshopContext
  const { dispatch } = useWorkshop();
  useEffect(() => {
    dispatch({ type: 'LOAD_APP', app });
    // 解析本体信息
    if (app.ontologyModelId) {
      import('@/api/instantiation').then(({ listPipelineTasks }) =>
        import('@/api/ontology').then(({ executeSparqlQuery }) =>
          listPipelineTasks({ size: 10000 }).then((tasksResult: any) => {
            const tasks = Array.isArray(tasksResult) ? tasksResult : (tasksResult?.content || []);
            const loaded = tasks.filter((t: any) => t.status === 'COMPLETED' || t.status === 'loaded');
            const match = loaded.find((t: any) => (t.instanceId || t.id) === app.ontologyModelId || t.id === app.ontologyModelId);
            if (!match) return;
            const ontologyId = match.instanceId || match.ontologyId || match.id;
            const sparql = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#> SELECT ?type ?label (COUNT(?instance) AS ?count) WHERE { ?instance a ?type . FILTER(!isBlank(?instance)) OPTIONAL { ?type rdfs:label ?label . FILTER(LANG(?label) = '' || LANGMATCHES(LANG(?label), 'zh')) } } GROUP BY ?type ?label ORDER BY DESC(?count) LIMIT 50`;
            executeSparqlQuery(ontologyId, sparql).then((result: any) => {
              const bindings = result?.bindings || [];
              const BUILTIN = ['http://www.w3.org/2002/07/owl#', 'http://www.w3.org/1999/02/22-rdf-syntax-ns#', 'http://www.w3.org/2000/01/rdf-schema#', 'http://www.w3.org/2003/11/swrl#', 'http://www.w3.org/2001/XMLSchema#'];
              const objectTypes = bindings.filter((b: any) => { const tv = b.type || ''; return tv && !BUILTIN.some(p => tv.startsWith(p)); }).map((b: any) => ({ id: b.type || '', label: b.label || b.type?.split('#').pop()?.split('/').pop() || 'Unknown', count: parseInt(b.count || '0', 10) }));
              dispatch({ type: 'SET_ONTOLOGY', ontologyInfo: { id: match.instanceId || match.id, name: `${match.tenantName || ''} / ${match.instanceName || '未命名实例'}`, ontologyId }, objectTypes });
            });
          })
        )
      );
    }
  }, [app, dispatch]);

  const activePage = useMemo(() => {
    if (!activePageId) return null;
    return app.pages.find(p => p.id === activePageId) || null;
  }, [app, activePageId]);

  return (
    <Layout style={{ height: '100vh' }}>
      <Header style={{
        height: 48, lineHeight: '48px', background: '#0a2540', padding: '0 16px',
        display: 'flex', alignItems: 'center', justifyContent: 'space-between',
      }}>
        <Space>
          <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => navigate(`/workshop/app/${appId}`)} style={{ color: '#fff' }}>
            返回编辑
          </Button>
          <Text style={{ color: '#fff', fontWeight: 600 }}>预览: {app.name}</Text>
        </Space>
        <Space>
          {(app.pages || []).map(page => (
            <Button
              key={page.id}
              size="small"
              ghost
              type={activePageId === page.id ? 'primary' : 'default'}
              onClick={() => setActivePageId(page.id)}
            >
              {page.title}
            </Button>
          ))}
        </Space>
      </Header>

      <Content style={{ padding: 24, background: '#f0f2f5', overflow: 'auto' }}>
        <WidgetBindingProvider>
        <div style={{ maxWidth: 1200, margin: '0 auto' }}>
          {activePage?.sections.map(section => {
            const sectionWidgets = activePage.widgets.filter(w => w.sectionId === section.id);
            return (
              <div key={section.id} style={{
                marginBottom: 16, background: '#fff', borderRadius: 8,
                border: '1px solid #e8e8e8', overflow: 'hidden',
              }}>
                {section.title && (
                  <div style={{ padding: '8px 16px', background: '#fafafa', borderBottom: '1px solid #f0f0f0' }}>
                    <Text strong style={{ fontSize: 14 }}>{section.title}</Text>
                  </div>
                )}
                <div style={{ padding: 16 }}>
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                    {sectionWidgets.map(widget => (
                      <div key={widget.id} style={{
                        background: widget.style?.backgroundColor || '#fff', borderRadius: widget.style?.borderRadius || 8,
                        border: `1px solid ${widget.style?.border || '#f0f0f0'}`, padding: 12,
                        height: widget.style?.height ? (typeof widget.style.height === 'number' ? `${widget.style.height}px` : widget.style.height) : undefined,
                        width: widget.style?.width ? (typeof widget.style.width === 'number' ? `${widget.style.width}px` : widget.style.width) : undefined,
                        boxShadow: '0 1px 4px rgba(0,0,0,0.06)',
                      }}>
                        <WidgetRenderer widget={widget} />
                      </div>
                    ))}
                    {sectionWidgets.length === 0 && (
                      <Text type="secondary" style={{ textAlign: 'center', padding: 24, display: 'block' }}>
                        此区域暂无 Widget
                      </Text>
                    )}
                  </div>
                </div>
              </div>
            );
          })}

          {(!activePage?.sections || activePage.sections.length === 0) && (
            <div style={{ textAlign: 'center', padding: 60, color: '#999' }}>
              页面为空
            </div>
          )}
        </div>
        </WidgetBindingProvider>
      </Content>
    </Layout>
  );
};

export default WorkshopPreview;
