import { Tree, Card, Spin, Empty, Dropdown, Typography } from 'antd';
import type { MenuProps } from 'antd';
import {
  MoreOutlined,
  EyeOutlined,
  EditOutlined,
  DeleteOutlined,
} from '@ant-design/icons';
import React from 'react';
import SearchBar from './SearchBar';
import type { AssetTreeNode } from '../types';
import { isSchemaKey, isCatalogKey } from '../utils';

const { Text } = Typography;

interface AssetTreeProps {
  treeData: AssetTreeNode[];
  loading: boolean;
  selectedKey: string | null;
  onSelect: (key: string) => void;
  onTreeSearch: (keyword: string) => void;
  onSearchSelect: (key: string) => void;
  onDelete?: (key: string) => void;
}

/** 自定义 tree 节点标题：名称 + hover 三点菜单 */
function renderTitle(
  node: AssetTreeNode,
  selectedKey: string | null,
  onSelect: (key: string) => void,
  onDelete?: (key: string) => void,
): React.ReactNode {
  const isLeaf = node.isLeaf && !isSchemaKey(node.key as string) && !isCatalogKey(node.key as string);
  const isSchema = isSchemaKey(node.key as string);

  const menuItems: MenuProps['items'] = [
    {
      key: 'view',
      icon: React.createElement(EyeOutlined),
      label: '查看详情',
      onClick: () => onSelect(node.key as string),
    },
  ];

  if (isLeaf && node.deletable && onDelete) {
    menuItems.push({ type: 'divider' });
    menuItems.push({
      key: 'delete',
      icon: React.createElement(DeleteOutlined),
      label: '删除',
      danger: true,
      onClick: () => onDelete(node.key as string),
    });
  }

  return (
    <div
      style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', width: '100%', paddingRight: 4 }}
      onDoubleClick={() => {
        if (isLeaf || isSchema) onSelect(node.key as string);
      }}
    >
      <Text
        ellipsis={{ tooltip: String(node.title) }}
        style={{ flex: 1, fontSize: 13, color: node.key === selectedKey ? '#1677ff' : undefined }}
      >
        {node.title as string}
      </Text>
      {(isLeaf || isSchema) && (
        <Dropdown menu={{ items: menuItems }} trigger={['click']} placement="bottomRight">
          <MoreOutlined
            style={{ fontSize: 14, color: '#999', cursor: 'pointer', padding: '2px 4px', flexShrink: 0 }}
            onClick={e => e.stopPropagation()}
          />
        </Dropdown>
      )}
    </div>
  );
}

export default function AssetTree({
  treeData, loading, selectedKey, onSelect, onTreeSearch, onSearchSelect, onDelete,
}: AssetTreeProps) {
  /** 递归为每个节点注入自定义 title */
  const enhanceTree = (nodes: AssetTreeNode[]): any[] =>
    nodes.map(node => ({
      ...node,
      title: renderTitle(node, selectedKey, onSelect, onDelete),
      children: node.children ? enhanceTree(node.children as AssetTreeNode[]) : undefined,
    }));

  const displayTree = enhanceTree(treeData);

  return (
    <Card
      size="small"
      title="资产目录"
      styles={{ body: { padding: 12, maxHeight: 'calc(100vh - 200px)', overflow: 'auto' } }}
    >
      <SearchBar onSelect={onSearchSelect} onTreeSearch={onTreeSearch} />

      {loading ? (
        <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>
      ) : displayTree.length === 0 ? (
        <Empty description="暂无资产" image={Empty.PRESENTED_IMAGE_SIMPLE} />
      ) : (
        <Tree
          treeData={displayTree}
          selectedKeys={selectedKey ? [selectedKey] : []}
          onSelect={(_keys, info) => {
            const node = info.node as any;
            // 点击标题文字时选中（三点菜单点击已 stopPropagation）
            if ((node.isLeaf || node.selectable) && node.key) {
              onSelect(node.key as string);
            }
          }}
          showIcon
          defaultExpandAll
          style={{ background: 'transparent' }}
          blockNode
        />
      )}
    </Card>
  );
}
