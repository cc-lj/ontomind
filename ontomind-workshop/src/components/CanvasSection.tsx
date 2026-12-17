import React, { useState } from 'react';
import { Typography, Space, Button, Dropdown, Tag, Switch } from 'antd';
import { MenuFoldOutlined, MenuUnfoldOutlined, DeleteOutlined, CopyOutlined, EyeOutlined, EyeInvisibleOutlined, HolderOutlined } from '@ant-design/icons';
import type { LayoutSection } from '@workshop/types';
import { useWorkshop } from '@workshop/store/WorkshopContext';

const { Text } = Typography;

interface Props { section: LayoutSection; children: React.ReactNode; }

const SECTION_TYPE_TAGS: Record<string, string> = {
  column: 'blue', row: 'green', tabs: 'purple', flow: 'cyan', toolbar: 'orange', loop: 'magenta',
};

const CanvasSection: React.FC<Props> = ({ section, children }) => {
  const { state, dispatch } = useWorkshop();
  const [collapsed, setCollapsed] = useState(section.defaultCollapsed);
  const isSelected = state.selectedSectionId === section.id;
  const isHidden = !!section.visibility;

  const handleToggleCollapse = (e: React.MouseEvent) => { e.stopPropagation(); setCollapsed(!collapsed); };
  const handleSelect = (e: React.MouseEvent) => { e.stopPropagation(); dispatch({ type: 'SELECT_SECTION', sectionId: section.id }); };
  const handleDelete = (e: React.MouseEvent) => { e.stopPropagation(); dispatch({ type: 'DELETE_SECTION', sectionId: section.id }); };
  const handleDuplicate = (e: React.MouseEvent) => { e.stopPropagation(); dispatch({ type: 'DUPLICATE_SECTION', sectionId: section.id }); };
  const handleToggleHidden = (e: React.MouseEvent) => {
    e.stopPropagation();
    dispatch({ type: 'UPDATE_SECTION', sectionId: section.id, partial: { visibility: isHidden ? undefined : { variableId: '', operator: 'eq' as const, value: '' } } });
  };

  return (
    <div onClick={handleSelect} style={{
      marginBottom: 16, background: '#fff', borderRadius: 8,
      border: isSelected ? '1px solid #faad14' : '1px solid #e8e8e8',
      boxShadow: isSelected ? '0 0 0 2px rgba(250,173,20,0.2)' : '0 1px 4px rgba(0,0,0,0.04)',
      overflow: 'hidden', opacity: isHidden ? 0.5 : 1,
    }}>
      <div style={{
        padding: '8px 16px', background: section.style?.backgroundColor || '#fafafa',
        display: 'flex', justifyContent: 'space-between', alignItems: 'center',
        borderBottom: collapsed ? 'none' : '1px solid #f0f0f0',
        borderRadius: section.style?.borderRadius,
      }}>
        <Space>
          <HolderOutlined style={{ color: '#ccc', cursor: 'grab' }} />
          <Tag color={SECTION_TYPE_TAGS[section.type] || 'default'} style={{ fontSize: 10, margin: 0 }}>
            {section.type.toUpperCase()}
          </Tag>
          <Text strong style={{ fontSize: 14 }}>{section.title}</Text>
          {isHidden && <EyeInvisibleOutlined style={{ color: '#999', fontSize: 12 }} />}
          {section.loopObjectSetVariableId && <Tag color="magenta" style={{ fontSize: 10 }}>Loop: {section.loopObjectSetVariableId.slice(-6)}</Tag>}
        </Space>
        <Space size="small">
          <Button size="small" type="text" onClick={(e) => { e.stopPropagation(); dispatch({ type: 'UNDO' }); }}
            disabled={state.past.length === 0} title="撤销 Ctrl+Z" style={{ fontSize: 11 }}>↩</Button>
          <Button size="small" type="text" onClick={(e) => { e.stopPropagation(); dispatch({ type: 'REDO' }); }}
            disabled={state.future.length === 0} title="重做 Ctrl+Y" style={{ fontSize: 11 }}>↪</Button>
          <Button size="small" type="text" icon={<EyeOutlined style={{ color: isHidden ? '#ff4d4f' : '#52c41a' }} />} onClick={handleToggleHidden} title="条件可见性" />
          <Button size="small" type="text"
            onClick={(e) => {
              e.stopPropagation();
              dispatch({ type: 'UPDATE_SECTION', sectionId: section.id, partial: { type: section.type === 'row' ? 'column' : 'row' } });
            }}
            style={{ fontSize: 11 }}
          >
            {section.type === 'row' ? '⇅ 上下' : '⇄ 左右'}
          </Button>
          {section.collapsible && (
            <Button size="small" type="text" icon={collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />} onClick={handleToggleCollapse} />
          )}
          <Button size="small" type="text" icon={<CopyOutlined />} onClick={handleDuplicate} title="复制区域" />
          <Button size="small" type="text" danger icon={<DeleteOutlined />} onClick={handleDelete} />
        </Space>
      </div>
      {!collapsed && <div style={{ padding: section.style?.padding || 12 }}>{children}</div>}
    </div>
  );
};

export default CanvasSection;
