import React, { useState, useEffect, useCallback } from 'react';
import {
  Table, Button, Input, Space, Modal, Form, Tag, message, Popconfirm, Typography,
} from 'antd';
import {
  PlusOutlined, ReloadOutlined, CopyOutlined, DeleteOutlined,
} from '@ant-design/icons';
import { getApiKeys, createApiKey, toggleApiKey, deleteApiKey, batchDeleteApiKeys, revealApiKey } from '@/api/mcpApiKey';
import type { McpApiKey } from '@/api/mcpApiKey';
import { copyToClipboard } from '@/utils/clipboard';

const { Text, Paragraph } = Typography;

const McpApiKeyManagement: React.FC = () => {
  const [data, setData] = useState<McpApiKey[]>([]);
  const [loading, setLoading] = useState(false);
  const [pagination, setPagination] = useState({ current: 1, pageSize: 10, total: 0 });
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
  const [createModalVisible, setCreateModalVisible] = useState(false);
  const [resultModalVisible, setResultModalVisible] = useState(false);
  const [newKeyData, setNewKeyData] = useState<{ fullKey: string; name: string } | null>(null);
  const [form] = Form.useForm();

  const pageSizeRef = React.useRef(pagination.pageSize);

  const fetchData = useCallback(async (page: number, size: number) => {
    setLoading(true);
    try {
      const result = await getApiKeys({
        page, size,
        sortBy: 'createdAt',
        sortDir: 'desc',
      });
      setData(result.content);
      setPagination({ current: result.number + 1, pageSize: result.size, total: result.totalElements });
    } catch {
      // 错误已在拦截器中处理
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    fetchData(0, pageSizeRef.current);
  }, [fetchData]);

  const handleTableChange = (pag: any) => {
    fetchData(pag.current - 1, pag.pageSize);
  };

  const handleCreate = () => {
    form.resetFields();
    setCreateModalVisible(true);
  };

  const handleCreateOk = async () => {
    try {
      const values = await form.validateFields();
      const result = await createApiKey({ name: values.name });
      message.success('API Key 已生成');
      setCreateModalVisible(false);
      // 展示一次性完整 Key
      setNewKeyData({ fullKey: result.fullKey, name: result.name });
      setResultModalVisible(true);
      fetchData(0, pagination.pageSize);
    } catch {
      // 表单验证失败/网络错误
    }
  };

  const handleToggle = async (record: McpApiKey) => {
    try {
      await toggleApiKey(record.id);
      message.success(record.enabled ? '已停用' : '已启用');
      fetchData(pagination.current - 1, pagination.pageSize);
    } catch {
      // 错误已在拦截器中处理
    }
  };

  const handleDelete = async (id: string) => {
    try {
      await deleteApiKey(id);
      message.success('API Key 已删除');
      setSelectedRowKeys(prev => prev.filter(k => k !== id));
      fetchData(pagination.current - 1, pagination.pageSize);
    } catch {
      // 错误已在拦截器中处理
    }
  };

  const handleBatchDelete = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `已选择 ${selectedRowKeys.length} 个 API Key，删除后使用该 Key 的客户端将立即失效。确认删除吗？`,
      okText: '确认删除',
      cancelText: '取消',
      okButtonProps: { danger: true },
      onOk: async () => {
        try {
          const result = await batchDeleteApiKeys(selectedRowKeys as string[]);
          if (result.failed > 0) {
            message.warning(`删除完成：成功 ${result.deleted} 个，失败 ${result.failed} 个`);
          } else {
            message.success(`已成功删除 ${result.deleted} 个 API Key`);
          }
          setSelectedRowKeys([]);
          fetchData(0, pagination.pageSize);
        } catch {
          // 错误已在拦截器中处理
        }
      },
    });
  };

  const handleCopy = async (record: McpApiKey) => {
    try {
      const result = await revealApiKey(record.id);
      setNewKeyData({ fullKey: result.fullKey, name: record.name });
      setResultModalVisible(true);
    } catch {
      message.error('获取 Key 失败');
    }
  };

  const copyKey = () => {
    if (newKeyData?.fullKey) {
      copyToClipboard(newKeyData.fullKey).then(() => {
        message.success('已复制到剪贴板');
      });
    }
  };

  const columns = [
    {
      title: '名称', dataIndex: 'name', key: 'name', width: 200,
    },
    {
      title: 'Key 前缀', dataIndex: 'keyPrefix', key: 'keyPrefix', width: 200,
      render: (v: string) => <Text code>{v}</Text>,
    },
    {
      title: '状态', dataIndex: 'enabled', key: 'enabled', width: 80,
      render: (v: boolean) => v
        ? <Tag color="green">启用</Tag>
        : <Tag color="red">停用</Tag>,
    },
    {
      title: '最近使用', dataIndex: 'lastUsedAt', key: 'lastUsedAt', width: 170,
      render: (v: string | null) => v ? new Date(v).toLocaleString() : <Text type="secondary">从未使用</Text>,
    },
    {
      title: '创建人', dataIndex: 'createdBy', key: 'createdBy', width: 120,
    },
    {
      title: '创建时间', dataIndex: 'createdAt', key: 'createdAt', width: 170,
      render: (v: string) => new Date(v).toLocaleString(),
    },
    {
      title: '操作', key: 'action', width: 250,
      render: (_: any, record: McpApiKey) => (
        <Space size="small">
          <Button type="link" size="small" onClick={() => handleCopy(record)}>复制</Button>
          <Popconfirm
            title={record.enabled ? '确定停用该 Key？' : '确定启用该 Key？'}
            onConfirm={() => handleToggle(record)}
          >
            <Button type="link" size="small">
              {record.enabled ? '停用' : '启用'}
            </Button>
          </Popconfirm>
          <Popconfirm
            title="确定删除该 Key？删除后使用该 Key 的客户端将立即失效。"
            onConfirm={() => handleDelete(record.id)}
          >
            <Button type="link" size="small" danger>删除</Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  return (
    <div>
      <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'space-between' }}>
        <Space>
          <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>
            生成新 Key
          </Button>
          {selectedRowKeys.length > 0 && (
            <Button danger icon={<DeleteOutlined />} onClick={handleBatchDelete}>
              批量删除 ({selectedRowKeys.length})
            </Button>
          )}
          <Button icon={<ReloadOutlined />} onClick={() => fetchData(0, pagination.pageSize)}>
            刷新
          </Button>
        </Space>
      </div>

      <Table
        rowKey="id"
        columns={columns}
        dataSource={data.slice().sort((a: any, b: any) => String(a.name || '').localeCompare(String(b.name || '')))}
        loading={loading}
        rowSelection={{
          selectedRowKeys,
          onChange: (keys) => setSelectedRowKeys(keys),
        }}
        pagination={{
          ...pagination,
          showSizeChanger: true,
          showTotal: (total: number) => `共 ${total} 条`,
        }}
        onChange={handleTableChange}
      />

      {/* 生成 Key 弹窗（输入名称） */}
      <Modal
        title="生成新 API Key"
        open={createModalVisible}
        onOk={handleCreateOk}
        onCancel={() => setCreateModalVisible(false)}
        okText="生成"
        cancelText="取消"
      >
        <Form form={form} layout="vertical">
          <Form.Item
            name="name"
            label="名称"
            rules={[{ required: true, message: '请输入名称标识' }]}
          >
            <Input placeholder="如 Claude Desktop、Cursor IDE" maxLength={100} />
          </Form.Item>
        </Form>
      </Modal>

      {/* 展示完整 Key（仅一次） */}
      <Modal
        title="API Key"
        open={resultModalVisible}
        onCancel={() => {
          setResultModalVisible(false);
          setNewKeyData(null);
        }}
        footer={[
          <Button key="done" type="primary" onClick={() => {
            setResultModalVisible(false);
            setNewKeyData(null);
          }}>
            我已保存
          </Button>,
        ]}
      >
        <div style={{ background: '#fff7e6', padding: 16, borderRadius: 8, marginBottom: 16 }}>
          <Text strong style={{ color: '#fa8c16' }}>
            ⚠️ 请立即保存此 Key，关闭弹窗后将无法再次查看！
          </Text>
        </div>
        <Paragraph>
          <Text strong>名称：</Text>
          {newKeyData?.name}
        </Paragraph>
        <Paragraph>
          <Text strong>完整 Key：</Text>
        </Paragraph>
        <Input.TextArea
          value={newKeyData?.fullKey || ''}
          readOnly
          rows={2}
          style={{ fontFamily: 'monospace', marginBottom: 12 }}
        />
        <Button icon={<CopyOutlined />} onClick={copyKey}>
          复制到剪贴板
        </Button>
      </Modal>
    </div>
  );
};

export default McpApiKeyManagement;
