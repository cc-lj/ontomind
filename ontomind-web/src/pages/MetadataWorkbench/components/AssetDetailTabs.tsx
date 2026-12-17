import { useState, useMemo } from 'react';
import { Tabs, Empty, Spin, Typography, Breadcrumb, Space, Button, Tag, Popconfirm, message } from 'antd';
import {
  AppstoreOutlined,
  TableOutlined,
  EyeOutlined,
  InfoCircleOutlined,
  EditOutlined,
  DeleteOutlined,
  ReloadOutlined,
  HomeOutlined,
} from '@ant-design/icons';
import AssetOverview from './AssetOverview';
import AssetColumns from './AssetColumns';
import AssetDataPreview from './AssetDataPreview';
import AssetProperties from './AssetProperties';
import SchemaSummaryPanel from './SchemaSummaryPanel';
import type { UnifiedDetail, SchemaSummary } from '../types';
import { decodeAssetKey, decodeSchemaKey, buildBreadcrumb } from '../utils';

const { Text } = Typography;

interface AssetDetailTabsProps {
  detail: UnifiedDetail | null;
  schemaSummary: SchemaSummary | null;
  loading: boolean;
  selectedKey: string | null;
  onRefresh: () => void;
  onUpdateDescription?: (desc: string) => Promise<void>;
  onDelete?: () => Promise<boolean>;
  onBreadcrumbClick?: (key: string | null) => void;
}

export default function AssetDetailTabs({
  detail, schemaSummary, loading, selectedKey,
  onRefresh, onUpdateDescription, onDelete, onBreadcrumbClick,
}: AssetDetailTabsProps) {
  const [activeKey, setActiveKey] = useState('overview');

  /* ---- 面包屑 ---- */
  const breadcrumb = useMemo(() => {
    if (selectedKey && detail) {
      const key = decodeAssetKey(selectedKey);
      return buildBreadcrumb(key, { source: detail.asset.source, catalogId: detail.asset.catalogName, schemaId: detail.asset.schemaName!, schemaName: detail.asset.schemaName });
    }
    if (selectedKey) {
      const parsed = decodeSchemaKey(selectedKey);
      if (parsed) {
        return buildBreadcrumb(null, { source: parsed.source, catalogId: parsed.catalogId, schemaId: parsed.schemaId, schemaName: schemaSummary?.name || parsed.schemaId });
      }
    }
    return [];
  }, [selectedKey, detail, schemaSummary]);

  /* ---- Loading ---- */
  if (loading) {
    return (
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'center', height: 300 }}>
        <Spin tip="加载中..." />
      </div>
    );
  }

  /* ---- Schema 汇总面板 ---- */
  if (schemaSummary) {
    return (
      <div>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 12 }}>
          <Breadcrumb
            items={[
              { title: <><HomeOutlined /> 资产目录</>, onClick: () => onBreadcrumbClick?.(null) },
              ...breadcrumb.map(b => ({ title: b.label })),
            ]}
          />
          <ReloadOutlined onClick={onRefresh} style={{ cursor: 'pointer' }} />
        </div>
        <SchemaSummaryPanel summary={schemaSummary} onAssetClick={(key) => onBreadcrumbClick?.(key)} />
      </div>
    );
  }

  /* ---- 空状态 ---- */
  if (!detail) {
    return (
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'center', height: 300 }}>
        <Empty description="请从左侧资产树选择一项资产查看详情">
          <Typography.Text type="secondary">
            点击资产名称或双击节点可查看详情；点击 Schema 节点查看汇总
          </Typography.Text>
        </Empty>
      </div>
    );
  }

  /* ---- 资产详情头部 ---- */
  const assetTypeLabel =
    detail.asset.type === 'table' ? '表' :
    detail.asset.type === 'object_type' ? '对象类型' :
    detail.asset.type === 'link_type' ? '链接类型' :
    detail.asset.type === 'rule' ? '规则' :
    detail.asset.type === 'knowledge_base' ? '知识库' :
    detail.asset.type === 'file' ? '文件' : detail.asset.type;

  const tabItems = [
    {
      key: 'overview',
      label: <span><AppstoreOutlined /> 概览</span>,
      children: <AssetOverview detail={detail} loading={false} onUpdateDescription={onUpdateDescription} />,
    },
    {
      key: 'columns',
      label: <span><TableOutlined /> 列信息</span>,
      children: <AssetColumns columns={detail.columns} loading={false} />,
    },
    {
      key: 'preview',
      label: <span><EyeOutlined /> 数据预览</span>,
      children: <AssetDataPreview sampleData={detail.sampleData} loading={false} />,
    },
    {
      key: 'properties',
      label: <span><InfoCircleOutlined /> 详情属性</span>,
      children: <AssetProperties properties={detail.properties} loading={false} />,
    },
  ];

  return (
    <div>
      {/* 头部：面包屑 + 操作按钮 */}
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', marginBottom: 12 }}>
        <div>
          <Breadcrumb
            style={{ marginBottom: 4 }}
            items={[
              { title: <><HomeOutlined /> 资产目录</>, onClick: () => onBreadcrumbClick?.(null) },
              ...breadcrumb.map(b => ({ title: b.label })),
            ]}
          />
          <Space style={{ marginTop: 4 }}>
            <Text strong style={{ fontSize: 16 }}>{detail.asset.name}</Text>
            <Tag color="blue">{assetTypeLabel}</Tag>
            <Text type="secondary">
              {detail.asset.schemaName && `@ ${detail.asset.schemaName}`}
            </Text>
          </Space>
        </div>
        <Space>
          <Button size="small" icon={<ReloadOutlined />} onClick={onRefresh}>刷新</Button>
          {onDelete && (
            <Popconfirm
              title="确认删除"
              description="确定要删除该资产吗？此操作不可撤销。"
              onConfirm={async () => {
                const ok = await onDelete();
                if (ok) onBreadcrumbClick?.(null);
              }}
              okText="删除"
              cancelText="取消"
              okButtonProps={{ danger: true }}
            >
              <Button size="small" danger icon={<DeleteOutlined />}>删除</Button>
            </Popconfirm>
          )}
        </Space>
      </div>

      {/* Tab 详情 */}
      <Tabs activeKey={activeKey} onChange={setActiveKey} type="card" size="small" items={tabItems} />
    </div>
  );
}
