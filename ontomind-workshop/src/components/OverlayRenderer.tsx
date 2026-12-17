/**
 * OverlayRenderer — 渲染当前激活的 Overlay（Drawer 或 Modal）
 * 当 activeOverlayId 不为空时，找到对应 overlay 并渲染其内容
 */
import React from 'react';
import { Drawer, Modal, Typography, Empty } from 'antd';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import WidgetRenderer from './widgets/WidgetRenderer';

const { Text } = Typography;

const OverlayRenderer: React.FC = () => {
  const { state, dispatch } = useWorkshop();
  const overlayId = state.activeOverlayId;
  if (!overlayId || !state.app) return null;

  const overlay = (state.app.overlays || []).find(o => o.id === overlayId);
  if (!overlay) return null;

  const handleClose = () => {
    dispatch({ type: 'SET_ACTIVE_OVERLAY', overlayId: null });
  };

  const overlayWidgets = overlay.widgets || [];
  const content = (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
      {overlay.sections?.map(section => {
        const sectionWidgets = overlayWidgets.filter(w => w.sectionId === section.id);
        return (
          <div key={section.id} style={{
            background: '#fff', borderRadius: 8, border: '1px solid #f0f0f0', overflow: 'hidden',
          }}>
            {section.title && (
              <div style={{ padding: '8px 16px', background: '#fafafa', borderBottom: '1px solid #f0f0f0' }}>
                <Text strong style={{ fontSize: 14 }}>{section.title}</Text>
              </div>
            )}
            <div style={{ padding: 12 }}>
              {sectionWidgets.length > 0 ? sectionWidgets.map(w => (
                <div key={w.id} style={{ marginBottom: 8, padding: 8, border: '1px solid #f0f0f0', borderRadius: 6 }}>
                  <WidgetRenderer widget={w} />
                </div>
              )) : <Text type="secondary" style={{ fontSize: 12 }}>此区域暂无 Widget</Text>}
            </div>
          </div>
        );
      })}
      {(!overlay.sections || overlay.sections.length === 0) && (
        overlayWidgets.length > 0 ? overlayWidgets.map(w => (
          <div key={w.id} style={{ padding: 8, border: '1px solid #f0f0f0', borderRadius: 6 }}>
            <WidgetRenderer widget={w} />
          </div>
        )) : <Empty description="Overlay 内容为空" image={Empty.PRESENTED_IMAGE_SIMPLE} />
      )}
    </div>
  );

  if (overlay.type === 'drawer') {
    return (
      <Drawer
        title={overlay.title || overlay.name}
        open={true}
        onClose={handleClose}
        placement={overlay.position || 'right'}
        size={overlay.size === 'large' ? 'large' : overlay.size === 'small' ? 'large' : 'default'}
        mask={overlay.backgroundBehind !== false}
        maskClosable={overlay.closeOnBackdrop !== false}
        closable={overlay.showHeader !== false}
      >
        {content}
      </Drawer>
    );
  }

  return (
    <Modal
      title={overlay.title || overlay.name}
      open={true}
      onCancel={handleClose}
      footer={null}
      maskClosable={overlay.closeOnBackdrop !== false}
      width={typeof overlay.size === 'number' ? overlay.size : overlay.size === 'large' ? 900 : overlay.size === 'small' ? 400 : 600}
    >
      {content}
    </Modal>
  );
};

export default OverlayRenderer;
