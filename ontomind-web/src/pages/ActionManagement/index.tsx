/**
 * 本体Action管理 — 主页面
 * 顶部：开发流程步骤条 + 工具栏（搜索/新建）
 * 主体：Action 卡片网格，每张卡片右下角有编辑/删除按钮
 */
import React, { useState, useEffect, useMemo } from 'react';
import {
  Button, Input, Space, Typography, message, Modal,
  Tag, Popconfirm, Card, Empty, Spin, Form, Steps, Row, Col, Select,
} from 'antd';
import {
  PlusOutlined, DeleteOutlined, EditOutlined,
  FileTextOutlined, SearchOutlined,
} from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import {
  listSops, createSop, deleteSop, updateSop,
} from '@/api/sop';
import type { SopDto } from '@/api/sop';
import { listOntologyKbs } from '@/api/multiModalKnowledge';

const { Title, Text } = Typography;
const { TextArea } = Input;

/** Action 开发流程步骤 */
const stepItems = [
  { title: '业务需求' },
  { title: 'LLM生成SOP' },
  { title: '专家审核' },
  { title: 'LLM生成Skill' },
  { title: '下载部署Agent' },
];

const ActionManagement: React.FC = () => {
  const navigate = useNavigate();

  // SOP 列表
  const [sops, setSops] = useState<SopDto[]>([]);
  const [totalCount, setTotalCount] = useState(0);
  const [loading, setLoading] = useState(false);
  const [searchText, setSearchText] = useState('');

  // 创建弹窗
  const [createModalOpen, setCreateModalOpen] = useState(false);
  const [createForm] = Form.useForm();
  const [creating, setCreating] = useState(false);

  // 编辑弹窗
  const [editModalOpen, setEditModalOpen] = useState(false);
  const [editForm] = Form.useForm();
  const [updating, setUpdating] = useState(false);
  const [editingId, setEditingId] = useState<string | null>(null);

  // 本体知识库列表（实例 + 命名图有数据；不再依赖 loaded 任务）
  const [ontologyOptions, setOntologyOptions] = useState<{ label: string; value: string }[]>([]);

  useEffect(() => {
    loadSops();
    loadOntologyOptions();
  }, []);

  const loadOntologyOptions = async () => {
    try {
      const kbs = await listOntologyKbs();
      // value 直接存本体实例名（「租户名 / 实例名」），与 SOP/Skill 的 ontologyId 字段语义一致
      const options = kbs.map((o) => ({ label: o.label, value: o.label }));
      setOntologyOptions(options.sort((a, b) => a.label.localeCompare(b.label)));
    } catch { /* ignore */ }
  };

  const loadSops = async () => {
    setLoading(true);
    try {
      const result = await listSops();
      setSops(result.items);
      setTotalCount(result.total);
    } catch {
      setSops([]);
      setTotalCount(0);
    } finally {
      setLoading(false);
    }
  };

  const handleCreate = async () => {
    try {
      const values = await createForm.validateFields();
      setCreating(true);
      await createSop({
        name: values.name,
        description: values.description,
        ontologyId: values.ontologyId || '',
        status: 'DRAFT',
      });
      message.success('Action 创建成功');
      setCreateModalOpen(false);
      createForm.resetFields();
      loadSops();
    } catch {
      // 校验失败
    } finally {
      setCreating(false);
    }
  };

  const handleDelete = async (id: string) => {
    try {
      await deleteSop(id);
      message.success('Action 已删除');
      loadSops();
    } catch {
      message.error('删除失败');
    }
  };

  const handleOpenEdit = (sop: SopDto, e: React.MouseEvent) => {
    e.stopPropagation();
    setEditingId(sop.id);
    editForm.setFieldsValue({
      name: sop.name,
      description: sop.description || '',
      ontologyId: (sop as any).ontologyId || undefined,
    });
    setEditModalOpen(true);
  };

  const handleUpdate = async () => {
    if (!editingId) return;
    try {
      const values = await editForm.validateFields();
      setUpdating(true);
      await updateSop(editingId, {
        name: values.name,
        description: values.description,
        ontologyId: values.ontologyId || '',
      });
      message.success('Action 已更新');
      setEditModalOpen(false);
      editForm.resetFields();
      setEditingId(null);
      loadSops();
    } catch {
      // 校验失败
    } finally {
      setUpdating(false);
    }
  };

  const filteredSops = useMemo(() => sops.filter(
    (s) =>
      !searchText ||
      s.name.includes(searchText) ||
      (s.description && s.description.includes(searchText)),
  ).sort((a, b) =>
    new Date(b.createdAt || 0).getTime() - new Date(a.createdAt || 0).getTime()), [sops, searchText]);

  // ontologyId 字段现在直接存本体实例名（「租户名 / 实例名」），直接返回即可
  const getOntologyDisplayName = (ontologyId?: string): string | null => {
    if (!ontologyId) return null;
    return ontologyId;
  };

  return (
    <div style={{ minHeight: 'calc(100vh - 84px)', display: 'flex', flexDirection: 'column', marginTop: -12 }}>
      {/* 顶部：标题 + 开发流程 + 说明 */}
      <div style={{
        padding: '0 24px 4px',
        borderBottom: '1px solid #f0f0f0',
        background: '#fafafa',
      }}>
        <Title level={4} style={{ margin: 0 }}>本体Action管理</Title>
        <Steps size="small" current={-1} items={stepItems} style={{ maxWidth: 900, margin: '8px auto 0' }} />
        <div style={{ marginTop: 4, textAlign: 'center' }}>
          <Text type="secondary">
            选择或创建一个 Action 开始编辑，每个 Action 包含业务 SOP 和 Skill，使用 WHEN/THEN 格式描述流程，生成后供 Agent 调用
          </Text>
        </div>
      </div>

      {/* 卡片网格区域 */}
      <div style={{ flex: 1, overflow: 'auto', padding: '20px 24px' }}>
        {/* 工具栏：搜索 + 新建 */}
        <div style={{ marginBottom: 16, display: 'flex', gap: 12, flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between' }}>
          <Space>
            <Input
              placeholder="搜索 Action"
              prefix={<SearchOutlined />}
              allowClear
              style={{ width: 200 }}
              value={searchText}
              onChange={(e) => setSearchText(e.target.value)}
            />
            <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreateModalOpen(true)}>
              新建 Action
            </Button>
          </Space>
          <Text type="secondary">
            {searchText
              ? `共 ${filteredSops.length} / ${totalCount} 个 Action`
              : `共 ${totalCount} 个 Action`}
          </Text>
        </div>

        {/* Action 卡片网格 */}
        <Spin spinning={loading}>
          {filteredSops.length === 0 ? (
            <Empty
              description="暂无 Action，点击上方按钮创建"
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              style={{ marginTop: 80 }}
            />
          ) : (
            <Row gutter={[16, 16]}>
              {filteredSops.map((sop) => (
                <Col key={sop.id} xs={24} sm={12} md={8} lg={6} xl={6}>
                  <Card
                    hoverable
                    style={{ height: '100%', display: 'flex', flexDirection: 'column', overflow: 'hidden' }}
                    styles={{ body: { flex: 1, display: 'flex', flexDirection: 'column', overflow: 'hidden' } }}
                    onClick={() => navigate(`/action-management/${sop.id}`)}
                  >
                    <div style={{ flex: 1, overflow: 'hidden' }}>
                      <Card.Meta
                        title={
                          <div style={{ overflow: 'hidden' }}>
                            <Space style={{ maxWidth: '100%' }}>
                              <FileTextOutlined style={{ color: '#722ed1', flexShrink: 0 }} />
                              <Text strong ellipsis={{ tooltip: sop.name }}>{sop.name}</Text>
                            </Space>
                            {getOntologyDisplayName((sop as any).ontologyId) && (
                              <div style={{ marginTop: 2 }}>
                                <Tag
                                  color="blue"
                                  style={{ fontSize: 11, maxWidth: '100%', margin: 0 }}
                                >
                                  <Text ellipsis={{ tooltip: getOntologyDisplayName((sop as any).ontologyId)! }}
                                    style={{ fontSize: 11, maxWidth: 160 }}>
                                    📘 {getOntologyDisplayName((sop as any).ontologyId)}
                                  </Text>
                                </Tag>
                              </div>
                            )}
                          </div>
                        }
                        description={
                          <div style={{ overflow: 'hidden' }}>
                            <div style={{
                              marginBottom: 8,
                              minHeight: 40,
                              color: '#666',
                              fontSize: 13,
                              wordBreak: 'break-word',
                              overflowWrap: 'break-word',
                            }}>
                              {sop.description
                                ? sop.description.length > 80
                                  ? sop.description.substring(0, 80) + '...'
                                  : sop.description
                                : '暂无描述'}
                            </div>
                            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }} onClick={(e) => e.stopPropagation()}>
                              <Tag
                                style={{ fontSize: 11, cursor: 'pointer', margin: 0 }}
                                onClick={() => navigate(`/action-management/${sop.id}?tab=requirement`)}
                              >📝 需求</Tag>
                              <Tag
                                style={{ fontSize: 11, cursor: 'pointer', margin: 0 }}
                                onClick={() => navigate(`/action-management/${sop.id}?tab=sop`)}
                              >📋 SOP</Tag>
                              <Tag
                                style={{ fontSize: 11, cursor: 'pointer', margin: 0 }}
                                onClick={() => navigate(`/action-management/${sop.id}?tab=skill`)}
                              >⚡ Skill</Tag>
                            </div>
                          </div>
                        }
                      />
                    </div>
                    {/* 右下角编辑/删除按钮 */}
                    <div
                      style={{ display: 'flex', justifyContent: 'flex-end', gap: 4, marginTop: 12, paddingTop: 8, borderTop: '1px solid #f0f0f0', flexShrink: 0 }}
                      onClick={(e) => e.stopPropagation()}
                    >
                      <Button
                        size="small"
                        type="text"
                        icon={<EditOutlined />}
                        onClick={(e) => handleOpenEdit(sop, e)}
                      >
                        编辑
                      </Button>
                      <Popconfirm
                        title="确定删除此 Action？"
                        onConfirm={() => handleDelete(sop.id)}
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

      {/* 创建 Action 弹窗 */}
      <Modal
        title="新建 Action"
        open={createModalOpen}
        onOk={handleCreate}
        onCancel={() => setCreateModalOpen(false)}
        confirmLoading={creating}
        okText="创建"
        cancelText="取消"
      >
        <Form form={createForm} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item label="Action 名称" name="name" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如：供应商风险管控" />
          </Form.Item>
          <Form.Item label="描述" name="description">
            <TextArea placeholder="Action 功能描述" rows={2} />
          </Form.Item>
          <Form.Item label="关联本体库" name="ontologyId" rules={[{ required: true, message: '请选择关联的本体知识库实例' }]}>
            <Select placeholder="选择本体知识库实例..." showSearch allowClear
              optionFilterProp="label"
              options={ontologyOptions}
              notFoundContent={<span style={{ fontSize: 12, color: '#999' }}>暂无已实例化的本体库，请先在实例化流水线中加载数据</span>}
            />
          </Form.Item>
        </Form>
      </Modal>

      {/* 编辑 Action 弹窗 */}
      <Modal
        title="编辑 Action"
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
      >
        <Form form={editForm} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item label="Action 名称" name="name" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如：供应商风险管控" />
          </Form.Item>
          <Form.Item label="描述" name="description">
            <TextArea placeholder="Action 功能描述" rows={2} />
          </Form.Item>
          <Form.Item label="关联本体库" name="ontologyId" rules={[{ required: true, message: '请选择关联的本体知识库实例' }]}>
            <Select placeholder="选择本体知识库实例..." showSearch allowClear
              optionFilterProp="label"
              options={ontologyOptions}
            />
          </Form.Item>
        </Form>
      </Modal>

    </div>
  );
};

export default ActionManagement;
