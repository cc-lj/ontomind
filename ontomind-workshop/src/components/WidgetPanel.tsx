import React from 'react';
import { Typography, Button, Space, Divider, Switch, Tag, Empty } from 'antd';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import { WIDGET_META } from '@workshop/types';
import type { WidgetType } from '@workshop/types';
import * as Icons from '@ant-design/icons';

const { Text } = Typography;

const iconMap: Record<string, React.ReactNode> = {
  TableOutlined: <Icons.TableOutlined />,
  ProfileOutlined: <Icons.ProfileOutlined />,
  DashboardOutlined: <Icons.DashboardOutlined />,
  FilterOutlined: <Icons.FilterOutlined />,
  BarChartOutlined: <Icons.BarChartOutlined />,
  SwapOutlined: <Icons.SwapOutlined />,
  FormOutlined: <Icons.FormOutlined />,
  FileTextOutlined: <Icons.FileTextOutlined />,
};

const WidgetPanel: React.FC = () => {
  const { state, dispatch, addWidget, getActivePage } = useWorkshop();
  const activePage = getActivePage();
  const activeOverlay = state.activeOverlayId
    ? (state.app?.overlays || []).find(o => o.id === state.activeOverlayId)
    : null;
  const targetSections = activeOverlay?.sections || activePage?.sections || [];
  const isOverlayMode = !!activeOverlay;

  const handleAddWidget = (widgetType: WidgetType) => {
    const targetSectionId = state.selectedSectionId || targetSections[0]?.id;
    if (!targetSectionId) return;
    if (isOverlayMode) {
      dispatch({ type: 'ADD_WIDGET', sectionId: targetSectionId, widgetType, overlayId: activeOverlay!.id });
    } else {
      if (!activePage) return;
      addWidget(targetSectionId, widgetType);
    }
  };

  const handleAddSection = () => {
    const newSection = {
      id: `section_${Date.now()}`,
      title: `区域 ${(targetSections.length || 0) + 1}`,
      type: 'column' as const,
      collapsible: false,
      defaultCollapsed: false,
      order: targetSections.length,
    };
    if (isOverlayMode) {
      // Update the active overlay's sections
      const updatedOverlays = (state.app?.overlays || []).map(o =>
        o.id === activeOverlay!.id ? { ...o, sections: [...(o.sections || []), newSection] } : o
      );
      dispatch({ type: 'UPDATE_APP', partial: { overlays: updatedOverlays } as any });
    } else if (activePage) {
      dispatch({ type: 'ADD_SECTION', pageId: activePage.id, section: newSection });
    }
  };

  const categories = [
    { key: 'data', label: '数据组件' },
    { key: 'display', label: '展示组件' },
    { key: 'action', label: '操作组件' },
  ];

  return (
    <div style={{ padding: 12, height: '100%', display: 'flex', flexDirection: 'column' }}>
      {/* Pages */}
      <Text strong style={{ fontSize: 12, color: '#999', marginBottom: 4 }}>页面</Text>
      <div style={{ marginBottom: 8 }}>
        {state.app?.pages.map(page => (
          <div
            key={page.id}
            onClick={() => dispatch({ type: 'SET_ACTIVE_PAGE', pageId: page.id })}
            style={{
              padding: '6px 12px', borderRadius: 6, cursor: 'pointer', marginBottom: 2,
              background: state.activePageId === page.id ? '#e6f4ff' : 'transparent',
              border: state.activePageId === page.id ? '1px solid #1677ff' : '1px solid transparent',
              display: 'flex', justifyContent: 'space-between', alignItems: 'center',
            }}
          >
            <Space size={4}>
              <Text style={{ fontSize: 13 }}>{page.title}</Text>
              <Text type="secondary" style={{ fontSize: 11 }}>{page.widgets.length} 组件</Text>
            </Space>
            {state.app!.pages.length > 1 && (
              <Button size="small" type="text" danger icon={<Icons.DeleteOutlined style={{ fontSize: 11 }} />}
                onClick={(e) => {
                  e.stopPropagation();
                  if (confirm('确定删除页面及其所有 Widget？')) {
                    dispatch({ type: 'DELETE_PAGE', pageId: page.id });
                  }
                }}
              />
            )}
          </div>
        ))}
      </div>

      <Divider style={{ margin: '8px 0' }} />

      {/* Sections */}
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 4 }}>
        <Text strong style={{ fontSize: 12, color: '#999' }}>布局区域</Text>
        <Button size="small" type="link" onClick={handleAddSection} style={{ fontSize: 12 }}>+ 添加</Button>
      </div>
      <div style={{ marginBottom: 8 }}>
        {targetSections.map(section => (
          <div
            key={section.id}
            onClick={() => dispatch({ type: 'SELECT_SECTION', sectionId: section.id })}
            style={{
              padding: '6px 12px', borderRadius: 6, cursor: 'pointer', marginBottom: 2,
              background: state.selectedSectionId === section.id ? '#fff7e6' : 'transparent',
              border: state.selectedSectionId === section.id ? '1px solid #faad14' : '1px solid transparent',
              display: 'flex', justifyContent: 'space-between', alignItems: 'center',
            }}
          >
            <Text style={{ fontSize: 13 }}>{section.title || `区域 ${section.order + 1}`}</Text>
            <Space size={2}>
              <Button size="small" type="text" icon={<Icons.CopyOutlined style={{ fontSize: 11 }} />}
                onClick={(e) => { e.stopPropagation(); dispatch({ type: 'DUPLICATE_SECTION', sectionId: section.id }); }} />
              <Button size="small" type="text" danger icon={<Icons.DeleteOutlined style={{ fontSize: 11 }} />}
                onClick={(e) => { e.stopPropagation(); dispatch({ type: 'DELETE_SECTION', sectionId: section.id }); }} />
            </Space>
          </div>
        ))}
        {(!activePage?.sections || activePage.sections.length === 0) && (
          <Text type="secondary" style={{ fontSize: 12 }}>点击"+ 添加"创建布局区域</Text>
        )}
      </div>

      <Divider style={{ margin: '8px 0' }} />

      {/* Widget Palette */}
      <Text strong style={{ fontSize: 12, color: '#999', marginBottom: 8 }}>Widget 组件</Text>
      <div style={{ flex: 1, overflow: 'auto' }}>
        {categories.map(cat => (
          <div key={cat.key} style={{ marginBottom: 8 }}>
            <Text type="secondary" style={{ fontSize: 11 }}>{cat.label}</Text>
            <div style={{ display: 'flex', flexDirection: 'column', gap: 4, marginTop: 4 }}>
              {WIDGET_META.filter(w => w.category === cat.key).map(widget => (
                <div
                  key={widget.type}
                  onClick={() => handleAddWidget(widget.type)}
                  style={{
                    padding: '8px 12px', borderRadius: 6, cursor: 'pointer',
                    background: '#fff', border: '1px solid #f0f0f0',
                    display: 'flex', alignItems: 'center', gap: 8,
                    transition: 'all 0.2s',
                  }}
                  onMouseEnter={e => { (e.currentTarget as HTMLElement).style.borderColor = '#1677ff'; (e.currentTarget as HTMLElement).style.boxShadow = '0 2px 8px rgba(22,119,255,0.15)'; }}
                  onMouseLeave={e => { (e.currentTarget as HTMLElement).style.borderColor = '#f0f0f0'; (e.currentTarget as HTMLElement).style.boxShadow = 'none'; }}
                >
                  <span style={{ color: '#1677ff', fontSize: 16 }}>{iconMap[widget.icon]}</span>
                  <div>
                    <Text style={{ fontSize: 13 }}>{widget.label}</Text>
                    <br />
                    <Text type="secondary" style={{ fontSize: 11 }}>{widget.description}</Text>
                  </div>
                </div>
              ))}
            </div>
          </div>
        ))}
      </div>

      <Divider style={{ margin: '8px 0' }} />

      {/* Layers */}
      <Text strong style={{ fontSize: 12, color: '#999', marginBottom: 4 }}>Layers 场景层</Text>
      <div>
        {(state.app?.layers || []).map(layer => (
          <div key={layer.id} style={{ display: 'flex', alignItems: 'center', gap: 8, padding: '4px 0' }}>
            <Switch size="small" checked={layer.enabled} />
            <span style={{ width: 8, height: 8, borderRadius: '50%', background: layer.color, display: 'inline-block' }} />
            <Text style={{ fontSize: 13 }}>{layer.name}</Text>
            <Tag style={{ fontSize: 10 }}>{layer.sourceType}</Tag>
          </div>
        ))}
        {(!state.app?.layers || state.app.layers.length === 0) && (
          <Empty description="暂无场景层" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ fontSize: 12 }} />
        )}
      </div>
    </div>
  );
};

export default WidgetPanel;
