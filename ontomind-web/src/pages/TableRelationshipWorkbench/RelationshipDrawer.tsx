import React, { useState, useEffect } from 'react';
import { Drawer, Form, Select, Input, InputNumber, Button, Space, Tag, message, Popconfirm, Divider } from 'antd';
import {
  createRelationship, updateRelationship, deleteRelationship,
  getRelationshipDetail,
  type DomainTable, type TableRelationship, type RelationshipDetail,
} from '@/api/tableRelationship';

const { TextArea } = Input;

interface Props {
  open: boolean;
  relationship: TableRelationship | null;
  domainId: string;
  domainTables: DomainTable[];
  onClose: () => void;
  onSaved: () => void;
  onDeleted: (id: string) => void;
}

const RELATIONSHIP_TYPES = [
  { label: '一对一 (1:1)', value: 'ONE_TO_ONE' },
  { label: '一对多 (1:N)', value: 'ONE_TO_MANY' },
  { label: '多对一 (N:1)', value: 'MANY_TO_ONE' },
  { label: '多对多 (M:N)', value: 'MANY_TO_MANY' },
];

const JOIN_TYPES = [
  { label: 'INNER JOIN', value: 'INNER_JOIN' },
  { label: 'LEFT JOIN', value: 'LEFT_JOIN' },
  { label: 'RIGHT JOIN', value: 'RIGHT_JOIN' },
  { label: 'FULL OUTER JOIN', value: 'FULL_OUTER_JOIN' },
];

const RelationshipDrawer: React.FC<Props> = ({ open, relationship, domainId, domainTables, onClose, onSaved, onDeleted }) => {
  const [form] = Form.useForm();
  const [detail, setDetail] = useState<RelationshipDetail | null>(null);
  const [saving, setSaving] = useState(false);
  const [loading, setLoading] = useState(false);
  const isNew = !relationship;

  useEffect(() => {
    if (open && relationship?.id) {
      setLoading(true);
      getRelationshipDetail(relationship.id)
        .then(setDetail)
        .catch(() => {})
        .finally(() => setLoading(false));
    } else if (open && !relationship) {
      setDetail(null);
      form.resetFields();
      // 新建时给关系类型/联接类型/置信度填默认值，与后端 DB 默认值一致，避免留空触发 NOT NULL 约束
      form.setFieldsValue({
        relationshipType: 'ONE_TO_MANY',
        joinType: 'INNER_JOIN',
        confidence: 1.0,
      });
    }
  }, [open, relationship?.id]);

  useEffect(() => {
    if (detail) {
      form.setFieldsValue({
        sourceTableId: detail.sourceTableId,
        targetTableId: detail.targetTableId,
        sourceColumns: Array.isArray(detail.sourceColumns) ? detail.sourceColumns.join(', ') : (detail.sourceColumns || ''),
        targetColumns: Array.isArray(detail.targetColumns) ? detail.targetColumns.join(', ') : (detail.targetColumns || ''),
        relationshipType: detail.relationshipType,
        joinType: detail.joinType,
        joinCondition: detail.joinCondition,
        description: detail.description,
        confidence: detail.confidence,
        semanticLabel: detail.semanticLabel,
      });
    }
  }, [detail]);

  const handleSave = async () => {
    try {
      const values = await form.validateFields();
      setSaving(true);

      const sourceCols = values.sourceColumns
        ? values.sourceColumns.split(',').map((s: string) => s.trim()).filter(Boolean)
        : [];
      const targetCols = values.targetColumns
        ? values.targetColumns.split(',').map((s: string) => s.trim()).filter(Boolean)
        : [];

      const data = {
        sourceTableId: values.sourceTableId,
        targetTableId: values.targetTableId,
        sourceColumns: sourceCols,
        targetColumns: targetCols,
        relationshipType: values.relationshipType,
        joinType: values.joinType,
        joinCondition: values.joinCondition,
        description: values.description,
        confidence: values.confidence,
        semanticLabel: values.semanticLabel,
      };

      if (isNew) {
        await createRelationship(data, domainId);
        message.success('关系已创建');
      } else if (relationship) {
        await updateRelationship(relationship.id, data);
        message.success('关系已更新');
      }
      onSaved();
    } catch (e: any) {
      if (e?.errorFields) return; // Form validation error
      message.error('保存失败: ' + (e?.message || e));
    } finally {
      setSaving(false);
    }
  };

  const handleDelete = async () => {
    if (!relationship) return;
    try {
      await deleteRelationship(relationship.id, domainId);
      message.success('关系已删除');
      onDeleted(relationship.id);
    } catch (e: any) {
      message.error('删除失败: ' + (e?.message || e));
    }
  };

  const tableOptions = domainTables.map(t => ({
    label: `${t.tableName} (${t.schemaName ? t.schemaName + '.' : ''}${t.tableName})`,
    value: t.id,
  }));

  return (
    <Drawer
      title={isNew ? '创建关系' : '编辑关系'}
      open={open}
      onClose={onClose}
      width={480}
      loading={loading}
      extra={
        !isNew && (
          <Popconfirm title="确定删除此关系？" onConfirm={handleDelete}>
            <Button danger>删除</Button>
          </Popconfirm>
        )
      }
      footer={
        <Space>
          <Button onClick={onClose}>取消</Button>
          <Button type="primary" onClick={handleSave} loading={saving}>
            {isNew ? '创建' : '保存'}
          </Button>
        </Space>
      }
    >
      {relationship && !isNew && (
        <div style={{ marginBottom: 16 }}>
          <Space>
            <Tag>{relationship.discoveryMethod}</Tag>
            <Tag color={relationship.confidence >= 0.8 ? 'green' : relationship.confidence >= 0.6 ? 'orange' : 'red'}>
              置信度: {(relationship.confidence * 100).toFixed(0)}%
            </Tag>
          </Space>
        </div>
      )}

      <Form form={form} layout="vertical" size="small">
        <Form.Item name="sourceTableId" label="源表 (Many 端)" rules={[{ required: true }]}>
          <Select options={tableOptions} showSearch optionFilterProp="label" placeholder="选择源表" />
        </Form.Item>
        <Form.Item name="targetTableId" label="目标表 (One 端)" rules={[{ required: true }]}>
          <Select options={tableOptions} showSearch optionFilterProp="label" placeholder="选择目标表" />
        </Form.Item>
        <Form.Item name="sourceColumns" label="源列（逗号分隔）" rules={[{ required: true }]}>
          <Input placeholder="customer_id, order_id" />
        </Form.Item>
        <Form.Item name="targetColumns" label="目标列（逗号分隔）" rules={[{ required: true }]}>
          <Input placeholder="id, id" />
        </Form.Item>
        <Form.Item name="relationshipType" label="关系类型">
          <Select options={RELATIONSHIP_TYPES} />
        </Form.Item>
        <Form.Item name="joinType" label="联接类型">
          <Select options={JOIN_TYPES} />
        </Form.Item>
        <Form.Item name="joinCondition" label="联接条件">
          <Input placeholder="orders.customer_id = customers.id" />
        </Form.Item>
        <Form.Item name="semanticLabel" label="语义标签">
          <Input placeholder="客户订单" />
        </Form.Item>
        <Form.Item name="description" label="描述">
          <TextArea rows={3} placeholder="描述这个关系的业务含义..." />
        </Form.Item>
        <Form.Item name="confidence" label="置信度">
          <InputNumber min={0} max={1} step={0.05} style={{ width: '100%' }} />
        </Form.Item>
      </Form>
    </Drawer>
  );
};

export default RelationshipDrawer;
