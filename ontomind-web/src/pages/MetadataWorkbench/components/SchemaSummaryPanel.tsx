import { Card, Statistic, Row, Col, Table, Tag, Typography, Tabs, Space } from 'antd';
import {
  TableOutlined,
  ControlOutlined,
  LinkOutlined,
  ThunderboltOutlined,
  FileOutlined,
} from '@ant-design/icons';
import React from 'react';
import type { SchemaSummary, SchemaAssetGroup, AssetType } from '../types';

const { Text } = Typography;

const TYPE_ICONS: Record<string, React.ReactNode> = {
  table: React.createElement(TableOutlined),
  object_type: React.createElement(ControlOutlined),
  link_type: React.createElement(LinkOutlined),
  rule: React.createElement(ThunderboltOutlined),
  file: React.createElement(FileOutlined),
};

const TYPE_COLORS: Record<string, string> = {
  table: 'blue',
  object_type: 'purple',
  link_type: 'cyan',
  rule: 'orange',
  file: 'green',
};

interface SchemaSummaryPanelProps {
  summary: SchemaSummary;
  onAssetClick: (key: string) => void;
}

export default function SchemaSummaryPanel({ summary, onAssetClick }: SchemaSummaryPanelProps) {
  if (summary.groups.length === 0) {
    return (
      <Card size="small">
        <Text type="secondary">该 Schema 下暂无资产</Text>
      </Card>
    );
  }

  // 只有一个分组时直接展示表格
  if (summary.groups.length === 1) {
    const group = summary.groups[0];
    return (
      <div>
        <Row gutter={16} style={{ marginBottom: 16 }}>
          <Col span={8}>
            <Card size="small">
              <Statistic title="资产总数" value={summary.totalCount} prefix={TYPE_ICONS[group.type]} />
            </Card>
          </Col>
          <Col span={8}>
            <Card size="small">
              <Statistic title="资产类型" value={group.label} />
            </Card>
          </Col>
        </Row>
        <Card size="small" title={`${group.label}列表 (${group.count})`}>
          <Table
            dataSource={group.assets.map((a, i) => ({ ...a, _key: i }))}
            rowKey="_key"
            size="small"
            pagination={false}
            columns={[
              {
                title: '名称', dataIndex: 'name', key: 'name', width: 200, ellipsis: true,
                render: (name: string) => (
                  <a onClick={() => onAssetClick(group.assets.find(a => a.name === name)?.key || '')}>
                    {name}
                  </a>
                ),
              },
              {
                title: '描述', dataIndex: 'remarks', key: 'remarks', ellipsis: true, width: 200,
                render: (v: string) => v ? <Text style={{ fontSize: 13 }}>{v}</Text> : <Text type="secondary" style={{ fontSize: 12 }}>—</Text>,
              },
              {
                title: '主键', dataIndex: 'primaryKey', key: 'primaryKey', width: 150,
                render: (pk: string[]) => pk && pk.length > 0
                  ? <Space size={4}>{pk.map((k, i) => <Tag key={i} color="blue" style={{ fontSize: 11 }}>{k}</Tag>)}</Space>
                  : <Text type="secondary" style={{ fontSize: 12 }}>—</Text>,
              },
              {
                title: '外键', dataIndex: 'foreignKeys', key: 'foreignKeys', width: 250,
                render: (fks: any[]) => fks && fks.length > 0
                  ? <Space size={4} wrap>{fks.map((fk, i) => <Tag key={i} color="green" style={{ fontSize: 11 }}>{fk.column} → {fk.targetTable}.{fk.targetColumn}</Tag>)}</Space>
                  : <Text type="secondary" style={{ fontSize: 12 }}>—</Text>,
              },
            ]}
          />
        </Card>
      </div>
    );
  }

  // 多个分组时使用 Tabs
  const tabItems = summary.groups.map((group: SchemaAssetGroup) => ({
    key: group.type,
    label: <span>{TYPE_ICONS[group.type] || null} {group.label} ({group.count})</span>,
    children: (
      <Table
        dataSource={group.assets.map((a, i) => ({ ...a, _key: i }))}
        rowKey="_key"
        size="small"
        pagination={false}
        columns={[
          {
            title: '名称', dataIndex: 'name', key: 'name', width: 200, ellipsis: true,
            render: (name: string) => (
              <a onClick={() => {
                const asset = group.assets.find(a => a.name === name);
                if (asset) onAssetClick(asset.key);
              }}>
                {name}
              </a>
            ),
          },
          {
            title: '描述', dataIndex: 'remarks', key: 'remarks', ellipsis: true, width: 200,
            render: (v: string) => v ? <Text style={{ fontSize: 13 }}>{v}</Text> : <Text type="secondary" style={{ fontSize: 12 }}>—</Text>,
          },
          {
            title: '主键', dataIndex: 'primaryKey', key: 'primaryKey', width: 150,
            render: (pk: string[]) => pk && pk.length > 0
              ? <Space size={4}>{pk.map((k, i) => <Tag key={i} color="blue" style={{ fontSize: 11 }}>{k}</Tag>)}</Space>
              : <Text type="secondary" style={{ fontSize: 12 }}>—</Text>,
          },
          {
            title: '外键', dataIndex: 'foreignKeys', key: 'foreignKeys', width: 250,
            render: (fks: any[]) => fks && fks.length > 0
              ? <Space size={4} wrap>{fks.map((fk, i) => <Tag key={i} color="green" style={{ fontSize: 11 }}>{fk.column} → {fk.targetTable}.{fk.targetColumn}</Tag>)}</Space>
              : <Text type="secondary" style={{ fontSize: 12 }}>—</Text>,
          },
        ]}
      />
    ),
  }));

  return (
    <div>
      <Row gutter={16} style={{ marginBottom: 16 }}>
        <Col span={6}>
          <Card size="small">
            <Statistic title="资产总数" value={summary.totalCount} />
          </Card>
        </Col>
        <Col span={6}>
          <Card size="small">
            <Statistic title="分组数" value={summary.groups.length} />
          </Card>
        </Col>
      </Row>
      <Card size="small" styles={{ body: { padding: 0 } }}>
        <Tabs
          size="small"
          type="card"
          items={tabItems}
          style={{ marginTop: 0 }}
          tabBarStyle={{ marginBottom: 0, paddingLeft: 16, paddingTop: 8 }}
        />
      </Card>
    </div>
  );
}
