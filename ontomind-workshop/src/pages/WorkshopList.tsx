import React, { useState, useMemo, useEffect } from 'react';
import { Card, Button, Input, Select, Modal, Form, Empty, Typography, Space, Tag, Popconfirm, Spin, message } from 'antd';
import {
  PlusOutlined, DeleteOutlined, EditOutlined, CopyOutlined,
  RocketOutlined, SearchOutlined, ToolOutlined,
} from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import { getMockApps, getMockApp, createMockApp, deleteMockApp, publishMockApp, updateMockApp } from '@workshop/api/mock';
import { workshopAppApi } from '@workshop/api/index';
import type { WorkshopApp } from '@workshop/types';

// 本地已删除 ID 追踪：防止 API 删除失败导致刷新后数据"复活"
const DELETED_IDS_KEY = 'ontomind_workshop_deleted_ids';

function getDeletedIds(): Set<string> {
  try {
    const stored = localStorage.getItem(DELETED_IDS_KEY);
    return new Set(stored ? JSON.parse(stored) : []);
  } catch { return new Set(); }
}

function addDeletedId(id: string) {
  const ids = getDeletedIds();
  ids.add(id);
  localStorage.setItem(DELETED_IDS_KEY, JSON.stringify([...ids]));
}

function removeDeletedId(id: string) {
  const ids = getDeletedIds();
  ids.delete(id);
  localStorage.setItem(DELETED_IDS_KEY, JSON.stringify([...ids]));
}

// 尝试真实 API，失败则降级到 mock
async function fetchApps(): Promise<WorkshopApp[]> {
  // localStorage 为主（反映用户的增删操作），API 数据仅补充本地没有的
  const localApps = getMockApps();
  const localIds = new Set(localApps.map(a => a.id));
  const localNames = new Set(localApps.map(a => a.name));
  const deletedIds = getDeletedIds();
  try {
    const res = await workshopAppApi.list({ pageSize: 100 });
    const apiContent = (res.data?.content || []) as any[];
    // 按 ID 去重 + 按名称去重（避免 API 同步时 ID 不一致导致的同名重复）
    // 同时过滤掉本地已删除的 ID（防止 API 删除失败后数据复活）
    const apiOnly = apiContent.filter((a: any) =>
      !localIds.has(a.id) && !localNames.has(a.name) && !deletedIds.has(a.id)
    );
    return [...localApps, ...apiOnly] as WorkshopApp[];
  } catch {
    return localApps;
  }
}

const { Text, Paragraph } = Typography;

interface OntologyInfo {
  id: string;
  name: string;
  description?: string;
  ontologyId?: string;
  instanceId?: string;
  tenantId?: string;
  jenaModelName?: string;
}

const ICON_MAP: Record<string, string> = {
  flight: '✈️', supplier: '📦', equipment: '🔧', app: '📱',
};

const WorkshopList: React.FC = () => {
  const navigate = useNavigate();
  const [apps, setApps] = useState<WorkshopApp[]>([]);
  const [appsLoading, setAppsLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [createOpen, setCreateOpen] = useState(false);
  const [editApp, setEditApp] = useState<WorkshopApp | null>(null);
  const [form] = Form.useForm();
  const [ontologies, setOntologies] = useState<OntologyInfo[]>([]);
  const [ontologiesLoading, setOntologiesLoading] = useState(false);

  // 获取本体知识库列表
  useEffect(() => {
    const fetchOntologies = async () => {
      setOntologiesLoading(true);
      try {
        // 尝试调用 pipeline API 获取已加载的知识库列表
        const { listPipelineTasks } = await import('@/api/instantiation');
        const tasksResult = await listPipelineTasks({ size: 10000 });
        const tasks = Array.isArray(tasksResult) ? tasksResult : (tasksResult?.content || []);
        const loadedTasks = tasks.filter((t: any) => t.status === 'COMPLETED' || t.status === 'loaded');
        const seen = new Set<string>();
        const list: OntologyInfo[] = [];
        for (const t of loadedTasks) {
          const key = t.instanceId || t.id;
          if (seen.has(key)) continue;
          seen.add(key);
          list.push({
            id: t.instanceId || t.id,
            name: `${t.tenantName || ''} / ${t.instanceName || '未命名实例'}`,
            description: t.description,
            ontologyId: t.instanceGraphUri || t.ontologyId,
            instanceId: t.instanceId || t.id,
            tenantId: t.tenantId,
            jenaModelName: t.instanceGraphUri || t.jenaModelName,
          });
        }
        setOntologies(list);
      } catch {
        // 降级：使用 mock 数据
        setOntologies([
          { id: 'aviation-001', name: '航空 / 航班延误本体', description: 'Aviation Ontology for Flight Delay' },
          { id: 'supply-chain-001', name: '供应链 / 供应商风险本体', description: 'Supply Chain Risk Ontology' },
          { id: 'equipment-001', name: '设备管理 / 巡检本体', description: 'Equipment Maintenance Ontology' },
        ]);
      } finally {
        setOntologiesLoading(false);
      }
    };
    fetchOntologies();
  }, []);

  // 加载 Workshop 应用列表（真实 API + mock 降级）
  useEffect(() => {
    fetchApps().then(data => {
      setApps(data);
      setAppsLoading(false);
    });
  }, []);

  const filtered = useMemo(() => {
    let list = apps;
    if (search) {
      const s = search.toLowerCase();
      list = apps.filter(a => a.name.toLowerCase().includes(s) || a.description.toLowerCase().includes(s));
    }
    // 作业类：按创建时间倒序（最新在前）
    return list.slice().sort((a, b) =>
      new Date(b.createdAt || 0).getTime() - new Date(a.createdAt || 0).getTime());
  }, [apps, search]);

  const handleCreate = () => {
    setEditApp(null);
    form.resetFields();
    setCreateOpen(true);
  };

  // 当 editApp 变化时同步表单值（解决 destroyOnClose 时序问题）
  useEffect(() => {
    if (createOpen && editApp) {
      form.setFieldsValue({
        name: editApp.name,
        description: editApp.description,
        ontologyModelId: editApp.ontologyModelId || undefined,
      });
    }
  }, [createOpen, editApp, form]);

  const handleCreateOk = async () => {
    const values = await form.validateFields();
    if (editApp) {
      updateMockApp(editApp.id, { name: values.name, description: values.description, ontologyModelId: values.ontologyModelId || '' });
      try {
        const existing = getMockApp(editApp.id);
        const configJson = existing ? JSON.stringify(existing) : '';
        await workshopAppApi.update(editApp.id, { name: values.name, description: values.description, ontologyModelId: values.ontologyModelId, configJson } as any);
      } catch {}
      refreshApps();
    } else {
      const app = createMockApp(values);
      // 同步到 API：把 pages/widgets/variables 序列化到 configJson，否则后端只存空壳
      const appForApi = { ...app, configJson: JSON.stringify(app) };
      let apiId = app.id;
      try {
        const res = await workshopAppApi.create(appForApi as any) as any;
        if (res?.data?.id) {
          apiId = res.data.id;
          updateMockApp(app.id, { id: apiId } as any);
        }
      } catch (e: any) {
        console.warn('[Workshop] API创建失败:', e?.message || e);
        message.warning('服务器同步失败，版本管理与发布功能暂不可用');
      }
      refreshApps();
      setCreateOpen(false);
      navigate(`/workshop/app/${apiId}`);
      return;
    }
    setEditApp(null);
    setCreateOpen(false);
  };

  const handleEdit = (app: WorkshopApp) => {
    setEditApp(app);
    setCreateOpen(true);
  };

  const refreshApps = () => { fetchApps().then(setApps); };

  const handleDelete = async (id: string) => {
    // 记录已删除 ID，防止刷新时 API 数据"复活"
    addDeletedId(id);
    deleteMockApp(id);
    // 从当前 React 状态过滤，而非从模块级 getMockApps() 读取
    // getMockApps() 可能不包含 API 加载的应用，会导致全部消失
    setApps(prev => prev.filter(a => a.id !== id));
    try {
      await workshopAppApi.delete(id);
      // API 删除成功，清除追踪记录（可选，保留也无害）
      removeDeletedId(id);
    } catch (e: any) {
      console.warn('[Workshop] API删除失败:', e?.message || e);
      message.warning('本地已删除，但服务器同步失败，刷新后不会恢复');
    }
  };

  const handlePublish = async (id: string) => {
    publishMockApp(id);
    refreshApps();
    try {
      await workshopAppApi.publish(id);
    } catch (e: any) {
      // 404 → 应用未同步到服务器，尝试先创建
      if (e?.response?.status === 404 || e?.status === 404) {
        try {
          const app = getMockApp(id);
          if (app) {
            const appJson = JSON.stringify(app);
            await workshopAppApi.create({ ...app, configJson: appJson } as any);
            await workshopAppApi.publish(id);
            return;
          }
        } catch {}
      }
      console.warn('[Workshop] API发布失败:', e?.message || e);
    }
  };

  const handleEnterEditor = (appId: string) => {
    navigate(`/workshop/app/${appId}`);
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: '100%' }}>
      {/* Header */}
      <div style={{ background: '#fff', padding: '16px 24px', borderBottom: '1px solid #f0f0f0', display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
        <Space>
          <ToolOutlined style={{ fontSize: 24, color: '#1677ff' }} />
          <Typography.Title level={4} style={{ margin: 0 }}>Workshop — 本体应用构建</Typography.Title>
        </Space>
      </div>

      {/* Toolbar */}
      <div style={{ padding: '16px 24px', display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <Input
          placeholder="搜索应用..."
          prefix={<SearchOutlined />}
          value={search}
          onChange={e => setSearch(e.target.value)}
          style={{ width: 320 }}
          allowClear
        />
        <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>
          创建应用
        </Button>
      </div>

      {/* App grid */}
      <div style={{ flex: 1, padding: '0 24px 24px', overflow: 'auto' }}>
        {filtered.length === 0 ? (
          <Empty description="暂无应用" style={{ marginTop: 120 }}>
            <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>创建第一个应用</Button>
          </Empty>
        ) : (
          <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(320px, 1fr))', gap: 16 }}>
            {filtered.map(app => (
              <Card
                key={app.id}
                hoverable
                style={{ cursor: 'default' }}
                onClick={() => handleEnterEditor(app.id)}
                title={
                  <Space>
                    <span style={{ fontSize: 20 }}>{ICON_MAP[app.icon] || '📱'}</span>
                    <Text strong>{app.name}</Text>
                    {app.status === 'published' && <Tag color="green">已发布</Tag>}
                    {app.status === 'draft' && <Tag color="default">草稿</Tag>}
                  </Space>
                }
                extra={
                  <Space onClick={e => e.stopPropagation()}>
                    <Button size="small" type="text" icon={<EditOutlined />} onClick={() => handleEdit(app)} />
                    {app.status !== 'published' && (
                      <Button size="small" type="text" icon={<RocketOutlined />} onClick={() => handlePublish(app.id)} title="发布" />
                    )}
                    <Popconfirm title="确定删除？" onConfirm={() => handleDelete(app.id)}>
                      <Button size="small" type="text" danger icon={<DeleteOutlined />} />
                    </Popconfirm>
                  </Space>
                }
              >
                <Paragraph type="secondary" ellipsis={{ rows: 2 }} style={{ marginBottom: 8 }}>
                  {app.description || '暂无描述'}
                </Paragraph>
                <div style={{ display: 'flex', justifyContent: 'space-between', color: '#999', fontSize: 12 }}>
                  <span>关联本体库: {ontologies.find(o => o.id === app.ontologyModelId)?.name || app.ontologyModelId || '—'}</span>
                  <span>更新: {new Date(app.updatedAt).toLocaleDateString('zh-CN')}</span>
                </div>
              </Card>
            ))}
          </div>
        )}
      </div>

      {/* Create/Edit Modal */}
      <Modal
        title={editApp ? '编辑应用' : '创建应用'}
        open={createOpen}
        onOk={handleCreateOk}
        onCancel={() => { setCreateOpen(false); setEditApp(null); }}
        destroyOnClose
      >
        <Form form={form} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item name="name" label="应用名称" rules={[{ required: true, message: '请输入应用名称' }]}>
            <Input placeholder="如：航班延误处置工作台" />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={3} placeholder="描述应用的用途..." />
          </Form.Item>
          <Form.Item name="ontologyModelId" label="关联本体库">
            <Select
              placeholder="选择本体知识库..."
              loading={ontologiesLoading}
              showSearch
              optionFilterProp="label"
              allowClear
              options={ontologies.map(o => ({
                label: o.name,
                value: o.id,
              }))}
            />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default WorkshopList;
