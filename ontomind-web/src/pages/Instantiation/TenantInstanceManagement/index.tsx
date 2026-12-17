import React, { useState, useEffect, useCallback } from 'react';
import {
  Table, Button, Space, Modal, Form, Input, Select, Tag, message, Popconfirm, Tabs, Typography, Alert, Tooltip,
} from 'antd';
import {
  PlusOutlined, ReloadOutlined, ExclamationCircleOutlined, DeleteOutlined,
} from '@ant-design/icons';
import {
  listTenants, createTenant, updateTenant, deleteTenant,
  listInstances, listInstancesByTenant, createInstance, updateInstance, deleteInstance, clearInstanceData,
} from '@/api/instantiation';
import { getOntologyList } from '@/api/ontology';
import type { Tenant, OntologyInstance } from '@/types/instantiation';
import type { Ontology } from '@/types';
import { displayGraphUri } from '@/utils/format';

const { Title } = Typography;

/** 字节数 → 人类可读（B/KB/MB/GB/TB），供「占用空间」列展示 */
const formatSize = (bytes?: number): string => {
  if (!bytes || bytes <= 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let i = 0;
  let v = bytes;
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v.toFixed(v >= 100 || i === 0 ? 0 : 1)} ${units[i]}`;
};

/** 数字千分位（三元组数展示用） */
const formatNumber = (n?: number): string => {
  if (!n || n <= 0) return '0';
  return n.toLocaleString('zh-CN');
};

const TenantInstanceManagement: React.FC = () => {
  const [activeTab, setActiveTab] = useState('tenants');

  // ==================== 租户管理 ====================
  const [tenants, setTenants] = useState<Tenant[]>([]);
  const [tenantLoading, setTenantLoading] = useState(false);
  const [tenantModalOpen, setTenantModalOpen] = useState(false);
  const [editingTenant, setEditingTenant] = useState<Tenant | null>(null);
  const [tenantForm] = Form.useForm();
  const [tenantSearch, setTenantSearch] = useState('');
  const [tenantSubmitting, setTenantSubmitting] = useState(false);
  const [selectedTenantRowKeys, setSelectedTenantRowKeys] = useState<React.Key[]>([]);

  const fetchTenants = useCallback(async () => {
    setTenantLoading(true);
    try {
      const data = await listTenants(true);
      setTenants(data || []);
    } catch { /* handled */ }
    setTenantLoading(false);
  }, []);

  useEffect(() => { fetchTenants(); setSelectedTenantRowKeys([]); }, [fetchTenants]);

  const handleAddTenant = () => {
    setEditingTenant(null);
    tenantForm.resetFields();
    setTenantModalOpen(true);
  };

  const handleEditTenant = (record: Tenant) => {
    setEditingTenant(record);
    tenantForm.setFieldsValue({ name: record.name, description: record.description });
    setTenantModalOpen(true);
  };

  const handleTenantModalOk = async () => {
    if (tenantSubmitting) return;
    try {
      const values = await tenantForm.validateFields();
      setTenantSubmitting(true);
      if (editingTenant) {
        await updateTenant(editingTenant.id, values);
        message.success('租户更新成功');
        setTenantModalOpen(false);
        fetchTenants();
      } else {
        const created = await createTenant(values);
        setTenantModalOpen(false);
        // 先刷新租户列表，确保「去创建本体实例」弹窗的租户下拉已包含新租户
        await fetchTenants();
        // 新建租户后提示创建本体实例库（实例化流水线必须有实例作为加载目标）
        Modal.success({
          title: '租户创建成功',
          content: `租户「${created?.name || values.name}」已创建。请为该租户创建至少一个本体实例库，才能用于实例化流水线。`,
          okText: '去创建本体实例',
          onOk: () => {
            setActiveTab('instances');
            setFilterTenantId(created?.id);
            instanceForm.resetFields();
            setEditingInstance(null);
            instanceForm.setFieldsValue({ tenantId: created?.id });
            setInstanceModalOpen(true);
          },
        });
      }
    } catch { /* form validation */ }
    finally {
      setTenantSubmitting(false);
    }
  };

  const handleDeleteTenant = (id: string) => {
    Modal.confirm({
      title: '确认删除此租户？',
      icon: <ExclamationCircleOutlined />,
      content: (
        <div>
          <p>删除租户后将<strong style={{ color: 'red' }}>同时删除该租户下的所有本体实例及其实例化数据</strong>，此操作不可恢复，请谨慎操作！</p>
        </div>
      ),
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        await deleteTenant(id);
        message.success('租户已删除');
        fetchTenants();
      },
    });
  };

  const handleBatchDeleteTenants = () => {
    if (selectedTenantRowKeys.length === 0) {
      message.warning('请先勾选要删除的租户');
      return;
    }
    Modal.confirm({
      title: '确认批量删除',
      icon: <ExclamationCircleOutlined />,
      content: `已选择 ${selectedTenantRowKeys.length} 个租户，删除后将同时删除其下的所有本体实例及实例化数据，此操作不可恢复。确认删除吗？`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        const results = await Promise.allSettled(selectedTenantRowKeys.map((id) => deleteTenant(id as string)));
        const failed = results.filter((r) => r.status === 'rejected').length;
        const success = results.filter((r) => r.status === 'fulfilled').length;
        if (failed > 0) {
          message.warning(`删除完成：成功 ${success} 个，失败 ${failed} 个`);
        } else {
          message.success(`已成功删除 ${success} 个租户`);
        }
        setSelectedTenantRowKeys([]);
        fetchTenants();
      },
    });
  };

  const tenantColumns = [
    { title: '名称', dataIndex: 'name', key: 'name', width: 200 },
    { title: '描述', dataIndex: 'description', key: 'description', ellipsis: true, render: (v: string) => v || '-' },
    {
      title: '占用空间', dataIndex: 'directorySizeBytes', key: 'directorySizeBytes', width: 130,
      render: (_v: number, record: Tenant) => {
        const hasActual = record.directorySizeBytes != null && record.directorySizeBytes > 0;
        return (
          <Tooltip
            title={`实测：该租户 TDB2 目录磁盘占用 ${hasActual ? formatSize(record.directorySizeBytes) : '未统计'}（含本体 schema/溯源图、journal 与待清理旧版本图）；`
              + `${formatNumber(record.instanceCount)} 个实例。实例页「≈」按「该租户目录实测字节 ÷ 活三元组总数」标定，合计约等于此实测值。`}
          >
            <span>{hasActual ? formatSize(record.directorySizeBytes) : `≈ ${formatSize(record.storageSizeBytes)}`}</span>
          </Tooltip>
        );
      },
    },
    {
      title: '创建时间', dataIndex: 'createdAt', key: 'createdAt', width: 180,
      render: (v: string) => v ? new Date(v).toLocaleString('zh-CN') : '-',
    },
    {
      title: '操作', key: 'action', width: 180,
      render: (_: any, record: Tenant) => {
        const isDefault = record.id === 'default';
        return (
          <Space size="small">
            <Button type="link" size="small" onClick={() => handleEditTenant(record)}>编辑</Button>
            {isDefault ? (
              <Tooltip title="系统默认租户不可删除">
                <Button type="link" size="small" danger disabled>删除</Button>
              </Tooltip>
            ) : (
              <Button type="link" size="small" danger onClick={() => handleDeleteTenant(record.id)}>删除</Button>
            )}
          </Space>
        );
      },
    },
  ];

  // ==================== 本体实例管理 ====================
  const [instances, setInstances] = useState<OntologyInstance[]>([]);
  const [instanceLoading, setInstanceLoading] = useState(false);
  const [instanceModalOpen, setInstanceModalOpen] = useState(false);
  const [editingInstance, setEditingInstance] = useState<OntologyInstance | null>(null);
  const [filterTenantId, setFilterTenantId] = useState<string | undefined>();
  const [instanceSearch, setInstanceSearch] = useState('');
  const [selectedInstanceRowKeys, setSelectedInstanceRowKeys] = useState<React.Key[]>([]);
  const [instanceForm] = Form.useForm();
  const [instanceSubmitting, setInstanceSubmitting] = useState(false);
  const [ontologies, setOntologies] = useState<Ontology[]>([]);

  // 加载可选本体列表（用于关联本体ID下拉）
  useEffect(() => {
    getOntologyList().then(setOntologies).catch(() => setOntologies([]));
  }, []);

  // 自动生成命名图URI：租户名称 + 实例名称（graph_uri 全局唯一，租户名唯一性已由后端校验）
  const autoGenerateGraphUri = useCallback(() => {
    // 编辑时不自动重写 URI：改名会悄悄改掉命名图，导致 TDB2 数据对不上（编辑时 URI 由用户手动改）
    if (editingInstance) return;
    const tenantId = instanceForm.getFieldValue('tenantId');
    const name = instanceForm.getFieldValue('name');
    if (tenantId && name) {
      const tenant = tenants.find((x) => x.id === tenantId);
      const tenantSlug = (tenant?.name || tenantId).trim().replace(/\s+/g, '-').replace(/[^a-zA-Z0-9一-龥\-_]/g, '');
      const slug = name.trim().replace(/\s+/g, '-').replace(/[^a-zA-Z0-9一-龥\-_]/g, '');
      instanceForm.setFieldsValue({ graphUri: `http://ontomind.com/instance/${tenantSlug}/${slug}` });
    }
  }, [instanceForm, tenants, editingInstance]);

  const fetchInstances = useCallback(async () => {
    setInstanceLoading(true);
    try {
      const data = filterTenantId ? await listInstancesByTenant(filterTenantId, true) : await listInstances(true);
      setInstances(data || []);
    } catch { /* handled */ }
    setInstanceLoading(false);
  }, [filterTenantId]);

  useEffect(() => { fetchInstances(); setSelectedInstanceRowKeys([]); }, [fetchInstances]);

  const handleAddInstance = () => {
    setEditingInstance(null);
    instanceForm.resetFields();
    setInstanceModalOpen(true);
  };

  const handleEditInstance = (record: OntologyInstance) => {
    setEditingInstance(record);
    instanceForm.setFieldsValue({
      tenantId: record.tenantId,
      name: record.name,
      graphUri: record.graphUri,
      ontologyId: record.ontologyId,
      description: record.description,
    });
    setInstanceModalOpen(true);
  };

  const handleInstanceModalOk = async () => {
    if (instanceSubmitting) return;
    try {
      const values = await instanceForm.validateFields();
      setInstanceSubmitting(true);
      if (editingInstance) {
        await updateInstance(editingInstance.id, values);
        message.success('本体实例更新成功');
      } else {
        await createInstance(values);
        message.success('本体实例创建成功');
      }
      setInstanceModalOpen(false);
      fetchInstances();
    } catch { /* form validation */ }
    finally {
      setInstanceSubmitting(false);
    }
  };

  const handleDeleteInstance = (id: string) => {
    Modal.confirm({
      title: '确认删除此本体实例？',
      icon: <ExclamationCircleOutlined />,
      content: (
        <div>
          <p>删除实例后将<strong style={{ color: 'red' }}>同时删除该实例下的所有已实例化数据</strong>，此操作不可恢复，请谨慎操作！</p>
        </div>
      ),
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        await deleteInstance(id);
        message.success('本体实例已删除');
        fetchInstances();
      },
    });
  };

  const handleBatchDeleteInstances = () => {
    if (selectedInstanceRowKeys.length === 0) {
      message.warning('请先勾选要删除的本体实例');
      return;
    }
    Modal.confirm({
      title: '确认批量删除',
      icon: <ExclamationCircleOutlined />,
      content: `已选择 ${selectedInstanceRowKeys.length} 个本体实例，删除后将同时删除其实例化数据，此操作不可恢复。确认删除吗？`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        const results = await Promise.allSettled(selectedInstanceRowKeys.map((id) => deleteInstance(id as string)));
        const failed = results.filter((r) => r.status === 'rejected').length;
        const success = results.filter((r) => r.status === 'fulfilled').length;
        if (failed > 0) {
          message.warning(`删除完成：成功 ${success} 个，失败 ${failed} 个`);
        } else {
          message.success(`已成功删除 ${success} 个实例`);
        }
        setSelectedInstanceRowKeys([]);
        fetchInstances();
      },
    });
  };

  const handleClearInstanceData = async (id: string) => {
    await clearInstanceData(id);
    message.success('实例数据已清空');
    fetchInstances();
  };

  const instanceColumns = [
    { title: '名称', dataIndex: 'name', key: 'name', width: 160 },
    {
      title: '所属租户', dataIndex: 'tenantId', key: 'tenantId', width: 120,
      render: (tenantId: string) => {
        const t = tenants.find((x) => x.id === tenantId);
        return <Tag color="blue">{t?.name || tenantId}</Tag>;
      },
    },
    {
      title: '关联本体', dataIndex: 'ontologyId', key: 'ontologyId', width: 140,
      render: (_ontologyId: string, record: OntologyInstance) => {
        // 优先用后端反查返回的本体名称，避免退化为展示 ontologyId（UUID）
        if (record.ontologyName) {
          return <span>{record.ontologyName}{record.ontologyVersionName ? ` (${record.ontologyVersionName})` : ''}</span>;
        }
        if (!record.ontologyId) return <span style={{ color: '#999' }}>-</span>;
        const o = ontologies.find((x) => x.id === record.ontologyId);
        return o ? <span>{o.name}{o.versionName ? ` (${o.versionName})` : ''}</span> : <span style={{ color: '#999' }}>本体已删除</span>;
      },
    },
    {
      title: '命名图URI', dataIndex: 'graphUri', key: 'graphUri', ellipsis: true,
      render: (v: string) => <Tag color="geekblue" style={{ fontSize: 11 }}>{displayGraphUri(v)}</Tag>,
    },
    {
      title: '占用空间', dataIndex: 'storageSizeBytes', key: 'storageSizeBytes', width: 130,
      render: (_v: number, record: OntologyInstance) => {
        if (record.storageSizeBytes == null) {
          return <span style={{ color: '#999' }}>-</span>;
        }
        return (
          <Tooltip
            title={`约 ${formatNumber(record.tripleCount)} 条活三元组 × 该租户实测标定系数（目录实测字节 ÷ 租户活三元组总数；`
              + `同一数据集各命名图共享字典/索引，无法按图精确 du）。无法实测时显示「-」，不臆造。`}
          >
            <span>≈ {formatSize(record.storageSizeBytes)}</span>
          </Tooltip>
        );
      },
    },
    { title: '描述', dataIndex: 'description', key: 'description', ellipsis: true, render: (v: string) => v || '-' },
    {
      title: '创建时间', dataIndex: 'createdAt', key: 'createdAt', width: 180,
      render: (v: string) => v ? new Date(v).toLocaleString('zh-CN') : '-',
    },
    {
      title: '操作', key: 'action', width: 280,
      render: (_: any, record: OntologyInstance) => {
        const isDefault = record.id === 'default';
        return (
          <Space size="small">
            <Button type="link" size="small" onClick={() => handleEditInstance(record)}>编辑</Button>
            <Popconfirm
              title="确定清空此实例的数据？"
              description="此操作将清除该实例下的所有已实例化数据，但不会删除实例本身。此操作不可恢复，请谨慎操作！"
              onConfirm={() => handleClearInstanceData(record.id)}
              okText="确定清空"
              cancelText="取消"
              okButtonProps={{ danger: true }}
            >
              <Button type="link" size="small" danger>清空数据</Button>
            </Popconfirm>
            {isDefault ? (
              <Tooltip title="系统默认实例不可删除">
                <Button type="link" size="small" danger disabled>删除</Button>
              </Tooltip>
            ) : (
              <Button type="link" size="small" danger onClick={() => handleDeleteInstance(record.id)}>删除</Button>
            )}
          </Space>
        );
      },
    },
  ];

  const tabItems = [
    {
      key: 'tenants',
      label: '租户管理',
      children: (
        <div>
          <Alert
            type="info"
            showIcon
            style={{ marginBottom: 16 }}
            message="租户对应一个独立的语义知识库（TDB2 dataset）"
            description={
              <ul style={{ margin: 0, paddingLeft: 16 }}>
                <li>一个租户 = 一个 dataset：租户之间<strong>物理隔离</strong>（独立存储目录、独立写线程），可各自并发写入、互不干扰。</li>
                <li>一个 dataset 支持多个本体实例（即多个命名图）：实例之间<strong>逻辑隔离、物理资源共享</strong>；因共享同一 dataset，单个 dataset 内为「单写多读」。</li>
                <li>建议：数据相关性大、需跨实例联合查询的场景，放在同一租户；需并发写入的场景，拆到不同租户。</li>
              </ul>
            }
          />
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
            <Title level={4} style={{ margin: 0 }}>租户管理</Title>
            <Space>
              <Button danger icon={<DeleteOutlined />} onClick={handleBatchDeleteTenants}>
                批量删除{selectedTenantRowKeys.length > 0 ? ` (${selectedTenantRowKeys.length})` : ''}
              </Button>
              <Input.Search
                placeholder="搜索租户名称..."
                allowClear
                value={tenantSearch}
                onChange={(e) => setTenantSearch(e.target.value)}
                onSearch={(v) => setTenantSearch(v)}
                style={{ width: 220 }}
              />
              <Button type="primary" icon={<PlusOutlined />} onClick={handleAddTenant}>新增租户</Button>
              <Button icon={<ReloadOutlined />} onClick={fetchTenants}>刷新</Button>
            </Space>
          </div>
          <Table rowKey="id" columns={tenantColumns}
            rowSelection={{
              selectedRowKeys: selectedTenantRowKeys,
              onChange: (keys) => setSelectedTenantRowKeys(keys),
              getCheckboxProps: (record: Tenant) => ({ disabled: record.id === 'default' }),
            }}
            dataSource={tenants.filter(t => {
              const kw = tenantSearch.trim().toLowerCase();
              return !kw || (t.name || '').toLowerCase().includes(kw) || (t.description || '').toLowerCase().includes(kw);
            })} loading={tenantLoading}
            pagination={{ defaultPageSize: 10, showSizeChanger: true, showTotal: (t) => `共 ${t} 条` }} />
        </div>
      ),
    },
    {
      key: 'instances',
      label: '本体实例管理',
      children: (
        <div>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
            <Space>
              <Title level={4} style={{ margin: 0 }}>本体实例管理</Title>
              <Select
                showSearch
                optionFilterProp="label"
                placeholder="按租户筛选"
                value={filterTenantId}
                onChange={setFilterTenantId}
                allowClear
                style={{ width: 200 }}
              >
                {tenants.map((t) => (
                  <Select.Option key={t.id} value={t.id} label={t.name}>{t.name}</Select.Option>
                ))}
              </Select>
              <Input.Search
                placeholder="搜索实例名称/URI..."
                allowClear
                value={instanceSearch}
                onChange={(e) => setInstanceSearch(e.target.value)}
                onSearch={(v) => setInstanceSearch(v)}
                style={{ width: 220 }}
              />
            </Space>
            <Space>
              <Button danger icon={<DeleteOutlined />} onClick={handleBatchDeleteInstances}>
                批量删除{selectedInstanceRowKeys.length > 0 ? ` (${selectedInstanceRowKeys.length})` : ''}
              </Button>
              <Button type="primary" icon={<PlusOutlined />} onClick={handleAddInstance}>新增本体实例</Button>
              <Button icon={<ReloadOutlined />} onClick={fetchInstances}>刷新</Button>
            </Space>
          </div>
          <Table rowKey="id" columns={instanceColumns}
            rowSelection={{
              selectedRowKeys: selectedInstanceRowKeys,
              onChange: (keys) => setSelectedInstanceRowKeys(keys),
              getCheckboxProps: (record: OntologyInstance) => ({ disabled: record.id === 'default' }),
            }}
            dataSource={instances.filter(inst => {
              const kw = instanceSearch.trim().toLowerCase();
              return !kw || (inst.name || '').toLowerCase().includes(kw) || (inst.graphUri || '').toLowerCase().includes(kw) || (inst.description || '').toLowerCase().includes(kw);
            })} loading={instanceLoading}
            pagination={{ defaultPageSize: 10, showSizeChanger: true, showTotal: (t) => `共 ${t} 条` }} />
        </div>
      ),
    },
  ];

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
        <Title level={4} style={{ margin: 0 }}>租户与实例管理</Title>
      </div>
      <Tabs activeKey={activeTab} onChange={(key) => { setActiveTab(key); setSelectedTenantRowKeys([]); setSelectedInstanceRowKeys([]); }} items={tabItems} />

      {/* 租户 Modal */}
      <Modal
        title={editingTenant ? '编辑租户' : '新增租户'}
        open={tenantModalOpen}
        onOk={handleTenantModalOk}
        onCancel={() => setTenantModalOpen(false)}
        confirmLoading={tenantSubmitting}
        destroyOnClose
      >
        <Form form={tenantForm} layout="vertical" preserve={false}>
          <Form.Item name="name" label="租户名称" rules={[{ required: true, message: '请输入租户名称' }]}>
            <Input placeholder="请输入租户名称" maxLength={50} />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea placeholder="可选，租户描述信息" rows={3} maxLength={200} />
          </Form.Item>
        </Form>
      </Modal>

      {/* 本体实例 Modal */}
      <Modal
        title={editingInstance ? '编辑本体实例' : '新增本体实例'}
        open={instanceModalOpen}
        onOk={handleInstanceModalOk}
        onCancel={() => setInstanceModalOpen(false)}
        confirmLoading={instanceSubmitting}
        destroyOnClose
        width={560}
      >
        <Form form={instanceForm} layout="vertical" preserve={false} onValuesChange={(changedValues) => {
          if ('name' in changedValues || 'tenantId' in changedValues) {
            autoGenerateGraphUri();
          }
        }}>
          <Form.Item name="tenantId" label="所属租户" rules={[{ required: true, message: '请选择所属租户' }]}>
            <Select
              placeholder="请选择租户"
              showSearch
              optionFilterProp="label"
              disabled={!!editingInstance}
              onChange={(value) => {
                if (value === 'default') {
                  Modal.warning({
                    title: '请勿使用默认租户创建实例',
                    content: (
                      <div>
                        <p>默认租户是系统共享租户，所有用户的存储空间都落在同一目录下，容易与他人数据冲突、互相覆盖。</p>
                        <p>建议先到「租户管理」页新建一个专属租户，再为该租户创建本体实例。</p>
                      </div>
                    ),
                    okText: '我知道了',
                  });
                }
              }}
            >
              {tenants.map((t) => (
                <Select.Option key={t.id} value={t.id} label={t.name}>{t.name}</Select.Option>
              ))}
            </Select>
          </Form.Item>
          <Form.Item name="name" label="实例名称" rules={[{ required: true, message: '请输入实例名称' }]}>
            <Input placeholder="请输入实例名称" maxLength={50} />
          </Form.Item>
          <Form.Item name="graphUri" label="命名图URI" rules={[{ required: true, message: '请输入命名图URI' }, { type: 'url', message: '请输入合法的URI' }]}
            tooltip="根据实例名称自动生成，可手动修改">
            <Input placeholder="如 http://ontomind.com/instance/my-instance" />
          </Form.Item>
          <Form.Item name="ontologyId" label="关联本体" tooltip="选择该实例关联的本体模型" rules={[{ required: true, message: '请选择关联本体' }]}>
            <Select placeholder="请选择关联本体" showSearch optionFilterProp="label">
              {ontologies.map((o) => (
                <Select.Option key={o.id} value={o.id} label={o.name}>
                  {o.name}{o.versionName ? ` (${o.versionName})` : ''}
                </Select.Option>
              ))}
            </Select>
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea placeholder="可选，实例描述" rows={3} maxLength={200} />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default TenantInstanceManagement;
