/**
 * 领域卡片列表页 — 卡片方式管理业务领域
 * 参考 ActionManagement/index.tsx 的卡片网格模式
 */
import React, { useState, useEffect, useMemo } from 'react';
import {
  Button, Input, Space, Typography, message, Modal,
  Tag, Popconfirm, Card, Empty, Spin, Form, Row, Col,
} from 'antd';
import {
  PlusOutlined, DeleteOutlined, EditOutlined,
  ApartmentOutlined, SearchOutlined, TableOutlined, LinkOutlined,
} from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import {
  getDomainSummaries, createDomain, updateDomain, deleteDomain,
  type DomainSummary,
} from '@/api/tableRelationship';

const { Title, Text } = Typography;
const { TextArea } = Input;

const DomainCardList: React.FC = () => {
  const navigate = useNavigate();

  // Domain list
  const [domains, setDomains] = useState<DomainSummary[]>([]);
  const [loading, setLoading] = useState(false);
  const [searchText, setSearchText] = useState('');

  // Create modal
  const [createModalOpen, setCreateModalOpen] = useState(false);
  const [createForm] = Form.useForm();
  const [creating, setCreating] = useState(false);

  // Edit modal
  const [editModalOpen, setEditModalOpen] = useState(false);
  const [editForm] = Form.useForm();
  const [updating, setUpdating] = useState(false);
  const [editingId, setEditingId] = useState<string | null>(null);

  useEffect(() => { loadDomains(); }, []);

  const loadDomains = async () => {
    setLoading(true);
    try {
      const result = await getDomainSummaries('default');
      setDomains(Array.isArray(result) ? result : []);
    } catch {
      setDomains([]);
    } finally {
      setLoading(false);
    }
  };

  // Create
  const handleCreate = async () => {
    try {
      const values = await createForm.validateFields();
      setCreating(true);
      await createDomain('default', { name: values.name, description: values.description || '' });
      message.success('领域创建成功');
      setCreateModalOpen(false);
      createForm.resetFields();
      loadDomains();
    } catch {
      // validation failed
    } finally {
      setCreating(false);
    }
  };

  // Open edit modal (stop card click propagation)
  const handleOpenEdit = (d: DomainSummary, e: React.MouseEvent) => {
    e.stopPropagation();
    setEditingId(d.id);
    editForm.setFieldsValue({ name: d.name, description: d.description || '' });
    setEditModalOpen(true);
  };

  const handleUpdate = async () => {
    if (!editingId) return;
    try {
      const values = await editForm.validateFields();
      setUpdating(true);
      await updateDomain(editingId, { name: values.name, description: values.description || '' });
      message.success('领域已更新');
      setEditModalOpen(false);
      editForm.resetFields();
      setEditingId(null);
      loadDomains();
    } catch {
      // validation failed
    } finally {
      setUpdating(false);
    }
  };

  // Delete
  const handleDelete = async (id: string) => {
    try {
      await deleteDomain(id);
      message.success('领域已删除');
      loadDomains();
    } catch (e: any) {
      message.error('删除失败: ' + (e?.message || e));
    }
  };

  // Search filter
  const filteredDomains = useMemo(() =>
    domains.filter(d =>
      !searchText ||
      d.name.includes(searchText) ||
      (d.description && d.description.includes(searchText)),
    ), [domains, searchText]);

  // Format date
  const formatDate = (dateStr?: string) => {
    if (!dateStr) return '';
    const d = new Date(dateStr);
    return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
  };

  return (
    <div style={{ minHeight: 'calc(100vh - 84px)', display: 'flex', flexDirection: 'column', marginTop: -12 }}>
      {/* Header */}
      <div style={{
        padding: '0 24px 4px',
        borderBottom: '1px solid #f0f0f0',
        background: '#fafafa',
      }}>
        <Title level={4} style={{ margin: 0 }}>多表关系发现</Title>
        <div style={{ marginTop: 4 }}>
          <Text type="secondary">
            管理业务领域，每个领域包含数据库表和表间关系。选择或创建领域后进入工作空间，进行关系自动发现和分析。
          </Text>
        </div>
      </div>

      {/* Card Grid Area */}
      <div style={{ flex: 1, overflow: 'auto', padding: '20px 24px' }}>
        {/* Toolbar: search + create */}
        <div style={{
          marginBottom: 16, display: 'flex', gap: 12, flexWrap: 'wrap',
          alignItems: 'center', justifyContent: 'space-between',
        }}>
          <Space>
            <Input
              placeholder="搜索领域..."
              prefix={<SearchOutlined />}
              allowClear
              style={{ width: 200 }}
              value={searchText}
              onChange={e => setSearchText(e.target.value)}
            />
            <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreateModalOpen(true)}>
              新建领域
            </Button>
          </Space>
          <Text type="secondary">
            {searchText
              ? `共 ${filteredDomains.length} / ${domains.length} 个领域`
              : `共 ${domains.length} 个领域`}
          </Text>
        </div>

        {/* Cards */}
        <Spin spinning={loading}>
          {filteredDomains.length === 0 && !loading ? (
            <Empty
              description="暂无领域，点击上方按钮创建"
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              style={{ marginTop: 80 }}
            />
          ) : (
            <Row gutter={[16, 16]}>
              {filteredDomains.slice().sort((a, b) =>
                new Date(b.createdAt || 0).getTime() - new Date(a.createdAt || 0).getTime()).map(d => (
                <Col key={d.id} xs={24} sm={12} md={8} lg={6} xl={6}>
                  <Card
                    hoverable
                    style={{ height: '100%', display: 'flex', flexDirection: 'column', overflow: 'hidden' }}
                    styles={{ body: { flex: 1, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}
                    onClick={() => navigate(`/mdp/table-relationships/${d.id}`)}
                  >
                    <div style={{ flex: 1, overflow: 'hidden' }}>
                      <Card.Meta
                        title={
                          <Space style={{ maxWidth: '100%' }}>
                            <ApartmentOutlined style={{ color: '#1677ff', flexShrink: 0 }} />
                            <Text strong ellipsis={{ tooltip: d.name }}>{d.name}</Text>
                          </Space>
                        }
                        description={
                          <div style={{ overflow: 'hidden' }}>
                            <div style={{
                              marginBottom: 8, minHeight: 36, color: '#666',
                              fontSize: 13, wordBreak: 'break-word', overflowWrap: 'break-word',
                            }}>
                              {d.description
                                ? d.description.length > 80
                                  ? d.description.substring(0, 80) + '...'
                                  : d.description
                                : '暂无描述'}
                            </div>
                            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }} onClick={e => e.stopPropagation()}>
                              <Tag icon={<TableOutlined />} color="blue" style={{ margin: 0, fontSize: 11 }}>
                                {d.tableCount ?? 0} 张表
                              </Tag>
                              <Tag icon={<LinkOutlined />} color="green" style={{ margin: 0, fontSize: 11 }}>
                                {d.relationshipCount ?? 0} 个关系
                              </Tag>
                            </div>
                            {d.updatedAt && (
                              <div style={{ marginTop: 8, fontSize: 11, color: '#bbb' }}>
                                更新: {formatDate(d.updatedAt)}
                              </div>
                            )}
                          </div>
                        }
                      />
                    </div>
                    {/* Bottom action buttons */}
                    <div
                      style={{
                        display: 'flex', justifyContent: 'flex-end', gap: 4,
                        marginTop: 12, paddingTop: 8, borderTop: '1px solid #f0f0f0', flexShrink: 0,
                      }}
                      onClick={e => e.stopPropagation()}
                    >
                      <Button size="small" type="text" icon={<EditOutlined />}
                        onClick={e => handleOpenEdit(d, e)}>
                        编辑
                      </Button>
                      <Popconfirm
                        title="确定删除此领域？"
                        description="删除后领域内的表和关系将无法恢复。"
                        onConfirm={() => handleDelete(d.id)}
                        okText="确定"
                        cancelText="取消"
                      >
                        <Button size="small" type="text" danger icon={<DeleteOutlined />}>
                          删除
                        </Button>
                      </Popconfirm>
                    </div>
                  </Card>
                </Col>
              ))}
            </Row>
          )}
        </Spin>
      </div>

      {/* Create Modal */}
      <Modal
        title="新建领域"
        open={createModalOpen}
        onOk={handleCreate}
        onCancel={() => { setCreateModalOpen(false); createForm.resetFields(); }}
        confirmLoading={creating}
        okText="创建"
        cancelText="取消"
        destroyOnClose
      >
        <Form form={createForm} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item label="领域名称" name="name" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="例如：电商业务域" maxLength={255} />
          </Form.Item>
          <Form.Item label="描述" name="description">
            <TextArea placeholder="描述该领域的业务范围..." rows={3} />
          </Form.Item>
        </Form>
      </Modal>

      {/* Edit Modal */}
      <Modal
        title="编辑领域"
        open={editModalOpen}
        onOk={handleUpdate}
        onCancel={() => {
          setEditModalOpen(false);
          editForm.resetFields();
          setEditingId(null);
        }}
        confirmLoading={updating}
        okText="保存"
        cancelText="取消"
        destroyOnClose
      >
        <Form form={editForm} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item label="领域名称" name="name" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="例如：电商业务域" maxLength={255} />
          </Form.Item>
          <Form.Item label="描述" name="description">
            <TextArea placeholder="描述该领域的业务范围..." rows={3} />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default DomainCardList;
