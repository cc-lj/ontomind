import React, { useCallback } from 'react';
import { Typography, Empty, Button, Dropdown, Space } from 'antd';
import { PlusOutlined, CloseOutlined, UpOutlined, DownOutlined } from '@ant-design/icons';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import CanvasSection from './CanvasSection';
import WidgetRenderer from './widgets/WidgetRenderer';
import VariableAutoResolver from './widgets/VariableAutoResolver';
import type { SectionLayoutType } from '@workshop/types';

const { Text } = Typography;

const SECTION_TYPE_LABELS: Record<SectionLayoutType, string> = {
  column: '分栏', row: '行', tabs: '标签页', flow: '流式滚动', toolbar: '工具栏', loop: '循环渲染',
};

const Canvas: React.FC = () => {
  const { state, dispatch, getActivePage, selectWidget, deleteWidget } = useWorkshop();

  // 上移/下移 widget：交换在同 section 内的位置
  const moveWidget = (widgetId: string, direction: 'up' | 'down') => {
    const page = getActivePage();
    if (!page) return;
    const widget = page.widgets.find(w => w.id === widgetId);
    if (!widget) return;
    const sameSection = page.widgets.filter(w => w.sectionId === widget.sectionId);
    const idx = sameSection.findIndex(w => w.id === widgetId);
    if (idx < 0) return;
    const targetIdx = direction === 'up' ? idx - 1 : idx + 1;
    if (targetIdx < 0 || targetIdx >= sameSection.length) return;
    // 交换
    const reordered = [...page.widgets];
    const globalIdxA = reordered.findIndex(w => w.id === sameSection[idx].id);
    const globalIdxB = reordered.findIndex(w => w.id === sameSection[targetIdx].id);
    [reordered[globalIdxA], reordered[globalIdxB]] = [reordered[globalIdxB], reordered[globalIdxA]];
    dispatch({ type: 'UPDATE_PAGE', pageId: page.id, partial: { widgets: reordered } });
  };
  const activePage = getActivePage();

  const handleAddSection = useCallback((type: SectionLayoutType = 'column') => {
    if (!activePage) return;
    const newSection = {
      id: `section_${Date.now()}`, title: `${SECTION_TYPE_LABELS[type]} ${(activePage.sections?.length || 0) + 1}`,
      type, collapsible: false, defaultCollapsed: false, order: (activePage.sections?.length || 0),
    };
    dispatch({ type: 'ADD_SECTION', pageId: activePage.id, section: newSection });
  }, [activePage, dispatch]);

  const sectionMenuItems = Object.entries(SECTION_TYPE_LABELS).map(([key, label]) => ({
    key, label: `${label}布局`, onClick: () => handleAddSection(key as SectionLayoutType),
  }));

  if (!activePage) {
    return <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100%' }}><Empty description="请选择或创建页面" /></div>;
  }

  if (activePage.sections.length === 0) {
    return (
      <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100%' }}>
        <div style={{ textAlign: 'center' }}>
          <Empty description="画布为空">
            <Dropdown menu={{ items: sectionMenuItems }} trigger={['click']}>
              <Button type="primary" icon={<PlusOutlined />}>添加布局区域</Button>
            </Dropdown>
          </Empty>
        </div>
      </div>
    );
  }

  return (
    <div style={{ maxWidth: 1200, margin: '0 auto' }}>
      {/* 自动解析 Widget 绑定的 object-set 变量 */}
      <VariableAutoResolver />
      {/* Section controls bar */}
      <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'flex-end' }}>
        <Dropdown menu={{ items: sectionMenuItems }} trigger={['click']}>
          <Button size="small" icon={<PlusOutlined />}>添加区域</Button>
        </Dropdown>
      </div>

      {activePage.sections.map(section => (
        <CanvasSection key={section.id} section={section}>
          <div style={{
            minHeight: (section.type === 'toolbar' || section.type === 'row') ? 40 : 100,
            padding: (section.type === 'toolbar' || section.type === 'row') ? 4 : 8,
            background: state.selectedSectionId === section.id ? '#fffbe6' : 'transparent',
            borderRadius: 4,
            ...(section.type === 'flow' ? { maxHeight: 500, overflow: 'auto' } : {}),
          }}>
            {activePage.widgets.filter(w => w.sectionId === section.id).length === 0 ? (
              <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: (section.type === 'toolbar' || section.type === 'row') ? 32 : 80, color: '#ccc', fontSize: 13, border: '2px dashed #e8e8e8', borderRadius: 8 }}>
                点击左侧 Widget 添加到此处
              </div>
            ) : (
              <div style={{
                display: 'flex',
                flexDirection: (section.type === 'toolbar' || section.type === 'row') ? 'row' : 'column',
                gap: (section.type === 'toolbar' || section.type === 'row') ? 8 : 12,
                flexWrap: 'wrap', alignItems: (section.type === 'toolbar' || section.type === 'row') ? 'flex-start' : 'stretch',
              }}>
                {activePage.widgets.filter(w => w.sectionId === section.id).map(widget => (
                  <div key={widget.id} onClick={(e) => { e.stopPropagation(); selectWidget(widget.id); }} style={{
                    background: widget.style?.backgroundColor || '#fff',
                    borderRadius: widget.style?.borderRadius || 8,
                    border: state.selectedWidgetId === widget.id
                      ? `2px solid ${widget.style?.border || '#1677ff'}`
                      : `1px solid ${widget.style?.border || '#f0f0f0'}`,
                    padding: 12, cursor: 'pointer',
                    height: widget.style?.height ? (typeof widget.style.height === 'number' ? `${widget.style.height}px` : widget.style.height) : undefined,
                    width: widget.style?.width ? (typeof widget.style.width === 'number' ? `${widget.style.width}px` : widget.style.width) : undefined,
                    boxShadow: state.selectedWidgetId === widget.id ? '0 0 0 2px rgba(22,119,255,0.2)' : '0 1px 4px rgba(0,0,0,0.06)',
                    transition: 'all 0.2s',
                    ...(section.type === 'column' ? { width: widget.style?.width || '100%' } : {}),
                    ...(section.type === 'row' ? { flex: '1 1 300px', minWidth: 260, maxWidth: 600 } : {}),
                    ...(section.type === 'toolbar' ? { flex: '0 0 auto' } : {}),
                  }}
                    onMouseEnter={(e) => { e.stopPropagation(); (e.currentTarget as HTMLElement).dataset.hovered = '1'; e.currentTarget.style.setProperty('--btn-opacity', '1'); }}
                    onMouseLeave={(e) => { (e.currentTarget as HTMLElement).style.setProperty('--btn-opacity', '0'); }}
                  >
                    {/* Hover 时显示操作按钮组 */}
                    <div style={{
                      position: 'absolute', top: 2, right: 2, zIndex: 10,
                      opacity: 'var(--btn-opacity, 0)', transition: 'opacity 0.2s', display: 'flex', gap: 2,
                    }}>
                      <Button size="small" type="text" icon={<UpOutlined />}
                        onClick={(e) => { e.stopPropagation(); moveWidget(widget.id, 'up'); }}
                        style={{ fontSize: 10, padding: '0 4px', height: 22 }} />
                      <Button size="small" type="text" icon={<DownOutlined />}
                        onClick={(e) => { e.stopPropagation(); moveWidget(widget.id, 'down'); }}
                        style={{ fontSize: 10, padding: '0 4px', height: 22 }} />
                      <Button size="small" type="text" danger icon={<CloseOutlined />}
                        onClick={(e) => { e.stopPropagation(); deleteWidget(widget.id); }}
                        style={{ fontSize: 10, padding: '0 4px', height: 22 }} />
                    </div>
                    <WidgetRenderer widget={widget} />
                  </div>
                ))}
              </div>
            )}
          </div>
        </CanvasSection>
      ))}
    </div>
  );
};

export default Canvas;
