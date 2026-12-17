import { useState } from 'react';
import { Card, Statistic, Row, Col, Tag, Typography, Spin, Empty, Descriptions, Button, Input, Space } from 'antd';
import {
  TableOutlined,
  UserOutlined,
  SafetyCertificateOutlined,
  ClockCircleOutlined,
  EditOutlined,
  CheckOutlined,
  CloseOutlined,
} from '@ant-design/icons';
import type { UnifiedDetail } from '../types';

const { Text, Paragraph } = Typography;
const { TextArea } = Input;

const CLASSIFICATION_COLORS: Record<string, string> = {
  public: 'green', internal: 'blue', confidential: 'orange', restricted: 'red',
};

interface AssetOverviewProps {
  detail: UnifiedDetail | null;
  loading: boolean;
  onUpdateDescription?: (desc: string) => Promise<void>;
}

export default function AssetOverview({ detail, loading, onUpdateDescription }: AssetOverviewProps) {
  const [editing, setEditing] = useState(false);
  const [editValue, setEditValue] = useState('');
  const [saving, setSaving] = useState(false);

  if (loading) return <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>;
  if (!detail) return <Empty description="请从左侧资产树选择一项资产" />;

  const { statistics, tags, classification, domain, owner, description, properties } = detail;

  const handleStartEdit = () => {
    setEditValue(description || '');
    setEditing(true);
  };

  const handleSave = async () => {
    if (!onUpdateDescription) return;
    setSaving(true);
    try {
      await onUpdateDescription(editValue);
      setEditing(false);
    } catch { /* error handled in hook */ }
    finally { setSaving(false); }
  };

  const handleCancel = () => {
    setEditing(false);
    setEditValue('');
  };

  return (
    <div>
      {/* 统计卡片 */}
      <Row gutter={16} style={{ marginBottom: 16 }}>
        {statistics.columnCount !== undefined && (
          <Col span={6}>
            <Card size="small">
              <Statistic title="列数" value={statistics.columnCount} prefix={<TableOutlined />} />
            </Card>
          </Col>
        )}
        {statistics.rowCount !== undefined && (
          <Col span={6}>
            <Card size="small">
              <Statistic title="数据行数" value={statistics.rowCount} prefix={<TableOutlined />} />
            </Card>
          </Col>
        )}
        {statistics.objectTypeCount !== undefined && (
          <Col span={6}>
            <Card size="small">
              <Statistic title="对象类型" value={statistics.objectTypeCount} prefix={<TableOutlined />} />
            </Card>
          </Col>
        )}
        {statistics.instanceCount !== undefined && (
          <Col span={6}>
            <Card size="small">
              <Statistic title="实例数" value={statistics.instanceCount} prefix={<TableOutlined />} />
            </Card>
          </Col>
        )}
      </Row>

      {/* 标签与分类 */}
      <Card size="small" title="标签与分类" style={{ marginBottom: 16 }}>
        {classification && (
          <div style={{ marginBottom: 8 }}>
            <Text strong><SafetyCertificateOutlined /> 分级：</Text>
            <Tag color={CLASSIFICATION_COLORS[classification] || 'default'}>{classification}</Tag>
          </div>
        )}
        {domain && (
          <div style={{ marginBottom: 8 }}>
            <Text strong>领域：</Text>
            <Tag color="green">{domain}</Tag>
          </div>
        )}
        {owner && (
          <div style={{ marginBottom: 8 }}>
            <Text strong><UserOutlined /> 负责人：</Text>
            <Text>{owner}</Text>
          </div>
        )}
        {tags.length > 0 && (
          <div>
            <Text strong>标签：</Text>
            <span style={{ marginLeft: 8 }}>
              {tags.map((t, i) => <Tag key={i} color="blue">{t}</Tag>)}
            </span>
          </div>
        )}
        {!classification && !domain && !owner && tags.length === 0 && (
          <Empty description="暂无标签信息" image={Empty.PRESENTED_IMAGE_SIMPLE} />
        )}
      </Card>

      {/* 描述（可编辑） */}
      <Card
        size="small"
        title="描述"
        style={{ marginBottom: 16 }}
        extra={
          onUpdateDescription && !editing ? (
            <Button size="small" type="text" icon={<EditOutlined />} onClick={handleStartEdit}>
              编辑
            </Button>
          ) : null
        }
      >
        {editing ? (
          <div>
            <TextArea
              value={editValue}
              onChange={e => setEditValue(e.target.value)}
              rows={3}
              placeholder="输入资产描述..."
              style={{ marginBottom: 8 }}
            />
            <Space>
              <Button size="small" type="primary" icon={<CheckOutlined />} loading={saving} onClick={handleSave}>
                保存
              </Button>
              <Button size="small" icon={<CloseOutlined />} onClick={handleCancel}>
                取消
              </Button>
            </Space>
          </div>
        ) : (
          <Paragraph style={{ marginBottom: 0 }}>
            {description || <Text type="secondary">暂无描述，点击右侧编辑按钮添加</Text>}
          </Paragraph>
        )}
      </Card>

      {/* 基础属性 */}
      {properties.length > 0 && (
        <Card size="small" title="基础属性">
          <Descriptions size="small" column={2} bordered>
            {properties.filter(p => !['tags', 'classification', 'domain', 'owner', 'description'].includes(p.key)).slice(0, 12).map(p => (
              <Descriptions.Item key={p.key} label={p.key}>{p.value}</Descriptions.Item>
            ))}
          </Descriptions>
        </Card>
      )}

      {/* 时间信息 */}
      {(statistics.createdAt || statistics.updatedAt) && (
        <Card size="small" title="时间信息" style={{ marginTop: 16 }}>
          {statistics.createdAt && (
            <div style={{ marginBottom: 4 }}>
              <ClockCircleOutlined /> <Text type="secondary">创建：{statistics.createdAt}</Text>
            </div>
          )}
          {statistics.updatedAt && (
            <div>
              <ClockCircleOutlined /> <Text type="secondary">更新：{statistics.updatedAt}</Text>
            </div>
          )}
        </Card>
      )}
    </div>
  );
}
