import React, { useState, useEffect, useCallback, useMemo } from 'react';
import {
  Table, Button, Space, Tag, Switch, Modal, Form, Input, Select, Drawer, Popconfirm, message, Typography,
} from 'antd';
import { PlusOutlined, EditOutlined, DeleteOutlined, ApiOutlined, ToolOutlined, LinkOutlined } from '@ant-design/icons';
import {
  getMcpServers, getMcpServer, createMcpServer, updateMcpServer, deleteMcpServer,
  toggleMcpServer, testMcpServer, listMcpServerTools,
} from '@/api/mcpServer';
import type { McpServer, McpServerPayload, McpToolInfo } from '@/api/mcpServer';

const { Text } = Typography;

interface HeaderEntry { key: string; value: string; }

const McpServerRegistry: React.FC = () => {
  const [all, setAll] = useState<McpServer[]>([]);
  const [keyword, setKeyword] = useState('');
  const [page, setPage] = useState(0);
  const [size, setSize] = useState(10);
  const [loading, setLoading] = useState(false);

  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<McpServer | null>(null);
  const [form] = Form.useForm();
  const [headers, setHeaders] = useState<HeaderEntry[]>([]);

  const [testOpen, setTestOpen] = useState(false);
  const [testLoading, setTestLoading] = useState(false);
  const [testResult, setTestResult] = useState<any>(null);
  const [testTarget, setTestTarget] = useState<McpServer | null>(null);

  const [toolsOpen, setToolsOpen] = useState(false);
  const [tools, setTools] = useState<McpToolInfo[]>([]);
  const [toolsLoading, setToolsLoading] = useState(false);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      // 一次性拉取最多 5000 条，前端本地过滤 + 本地分页
      const res = await getMcpServers({ page: 0, size: 5000, sortBy: 'createdAt', sortDir: 'desc' });
      setAll(res.content || []);
    } catch { /* 拦截器已提示 */ }
    setLoading(false);
  }, []);

  useEffect(() => { load(); }, [load]);

  const filtered = useMemo(() => {
    const kw = keyword.trim().toLowerCase();
    if (!kw) return all;
    return all.filter(s =>
      s.name.toLowerCase().includes(kw) ||
      (s.url || '').toLowerCase().includes(kw) ||
      (s.description || '').toLowerCase().includes(kw));
  }, [all, keyword]);

  const paged = useMemo(
    () => filtered.slice(page * size, page * size + size),
    [filtered, page, size],
  );

  const openCreate = () => {
    setEditing(null);
    setHeaders([{ key: '', value: '' }]);
    form.resetFields();
    setModalOpen(true);
  };

  const openEdit = async (srv: McpServer) => {
    setEditing(srv);
    try {
      const fresh = await getMcpServer(srv.id);
      form.setFieldsValue({ name: fresh.name, type: fresh.type, url: fresh.url, description: fresh.description, parallelToolCalls: !!fresh.parallelToolCalls, forwardIdentity: !!fresh.forwardIdentity, schemaLoad: fresh.schemaLoad || 'eager' });
      const parsed = fresh.headersJson ? JSON.parse(fresh.headersJson) : {};
      const entries: HeaderEntry[] = Object.entries(parsed).map(([key, value]) => ({ key, value: String(value) }));
      setHeaders(entries.length ? entries : [{ key: '', value: '' }]);
      setModalOpen(true);
    } catch {
      message.error('加载服务详情失败，请刷新后重试');
    }
  };

  const buildHeadersJson = (): string => {
    const valid = headers.filter(h => h.key.trim());
    if (!valid.length) return '';
    const obj: Record<string, string> = {};
    valid.forEach(h => { obj[h.key.trim()] = h.value; });
    return JSON.stringify(obj);
  };

  const handleSubmit = async () => {
    const values = await form.validateFields();
    const payload: McpServerPayload = {
      name: values.name.trim(),
      type: values.type,
      url: values.url.trim(),
      description: values.description,
      headersJson: buildHeadersJson(),
      parallelToolCalls: !!values.parallelToolCalls,
      forwardIdentity: !!values.forwardIdentity,
      schemaLoad: values.schemaLoad || 'eager',
    };
    try {
      if (editing) {
        await updateMcpServer(editing.id, payload);
        message.success('已更新');
      } else {
        await createMcpServer(payload);
        message.success('已创建');
      }
      setModalOpen(false);
      load();
    } catch { /* 拦截器已提示 */ }
  };

  const handleToggle = async (srv: McpServer, checked: boolean) => {
    try {
      await toggleMcpServer(srv.id);
      load();
    } catch { /* 拦截器已提示 */ }
  };

  const handleDelete = async (srv: McpServer) => {
    try {
      await deleteMcpServer(srv.id);
      message.success('已删除');
      load();
    } catch { /* 拦截器已提示 */ }
  };

  const handleTest = async (srv: McpServer) => {
    setTestTarget(srv);
    setTestResult(null);
    setTestOpen(true);
    setTestLoading(true);
    try {
      const res = await testMcpServer(srv.id);
      setTestResult(res);
    } catch { /* 拦截器已提示 */ }
    setTestLoading(false);
  };

  const handleListTools = async (srv: McpServer) => {
    setToolsOpen(true);
    setToolsLoading(true);
    try {
      const res: any = await listMcpServerTools(srv.id);
      if (res && res.ok === false) {
        message.error(res.error || '获取工具列表失败');
        setTools([]);
      } else {
        setTools(res?.tools || []);
      }
    } catch { setTools([]); }
    setToolsLoading(false);
  };

  const columns = [
    { title: '名称', dataIndex: 'name', key: 'name', render: (v: string) => <Text strong>{v}</Text> },
    {
      title: '类型', dataIndex: 'type', key: 'type', width: 90,
      render: (v: string) => <Tag color={v === 'http' ? 'blue' : 'purple'}>{v}</Tag>,
    },
    { title: 'URL', dataIndex: 'url', key: 'url', ellipsis: true, render: (v: string) => <Text code>{v}</Text> },
    {
      title: '状态', dataIndex: 'enabled', key: 'enabled', width: 90,
      render: (v: boolean, record: McpServer) => (
        <Switch checked={v} checkedChildren="启用" unCheckedChildren="停用" onChange={(c) => handleToggle(record, c)} />
      ),
    },
    {
      title: 'Schema 加载', dataIndex: 'schemaLoad', key: 'schemaLoad', width: 120,
      render: (v: string) => v === 'lazy'
        ? <Tag color="orange">lazy 按需</Tag>
        : <Tag color="green">eager 预加载</Tag>,
    },
    {
      title: '身份透传', dataIndex: 'forwardIdentity', key: 'forwardIdentity', width: 100,
      render: (v: boolean) => v ? <Tag color="geekblue">已开启</Tag> : <Text type="secondary">关闭</Text>,
    },
    { title: '描述', dataIndex: 'description', key: 'description', ellipsis: true },
    {
      title: '操作', key: 'action', width: 260,
      render: (_: any, record: McpServer) => (
        <Space size="small">
          <Button size="small" icon={<LinkOutlined />} onClick={() => handleTest(record)}>测试</Button>
          <Button size="small" icon={<ToolOutlined />} onClick={() => handleListTools(record)}>工具</Button>
          <Button size="small" icon={<EditOutlined />} onClick={() => openEdit(record)}>编辑</Button>
          <Popconfirm title="确认删除该 MCP 服务？" onConfirm={() => handleDelete(record)} okText="删除" cancelText="取消">
            <Button size="small" danger icon={<DeleteOutlined />} />
          </Popconfirm>
        </Space>
      ),
    },
  ];

  return (
    <div>
      <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 16, flexWrap: 'wrap' }}>
        <Space wrap>
          <Input.Search
            placeholder="搜索名称 / URL / 描述"
            allowClear
            style={{ width: 280 }}
            onSearch={(v) => { setKeyword(v.trim()); setPage(0); }}
            onChange={(e) => { if (!e.target.value) { setKeyword(''); setPage(0); } }}
          />
          <Text type="secondary">服务端持久化的第三方 MCP 服务注册表，启用后由 Hermes 智能体接入</Text>
        </Space>
        <Button type="primary" icon={<PlusOutlined />} onClick={openCreate}>新建 MCP 服务</Button>
      </div>

      <Table
        rowKey="id"
        loading={loading}
        columns={columns}
        dataSource={paged.slice().sort((a: any, b: any) => String(a.name || '').localeCompare(String(b.name || '')))}
        pagination={{
          current: page + 1,
          pageSize: size,
          total: filtered.length,
          showSizeChanger: true,
          pageSizeOptions: ['10', '20', '50', '100', '200', '500', '1000', '5000'],
          showTotal: (t) => `共 ${t} 条`,
          onChange: (p, s) => { setPage(p - 1); setSize(s); },
        }}
      />

      <Modal
        title={editing ? '编辑 MCP 服务' : '新建 MCP 服务'}
        open={modalOpen}
        onOk={handleSubmit}
        onCancel={() => setModalOpen(false)}
        okText="保存"
        cancelText="取消"
        destroyOnClose
      >
        <Form form={form} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item
            name="name" label="服务名称"
            rules={[
              { required: true, message: '请输入服务名称' },
              { pattern: /^[一-鿿a-zA-Z0-9_-]+$/, message: '仅允许中文、字母、数字、下划线、中划线' },
            ]}
          >
            <Input placeholder="如 doris 或 Doris查询服务" />
          </Form.Item>
          <Form.Item name="type" label="类型" initialValue="http" rules={[{ required: true }]}>
            <Select options={[{ value: 'http', label: 'http（Streamable HTTP）' }, { value: 'sse', label: 'sse（旧式 SSE）' }]} />
          </Form.Item>
          <Form.Item name="url" label="MCP 端点地址" rules={[{ required: true, message: '请输入 URL' }]}>
            <Input placeholder="http://doris-mcp:3000/mcp" />
          </Form.Item>
          <Form.Item label="认证头（可选）">
            {headers.map((h, i) => (
              <div key={i} style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
                <Input
                  placeholder="Header 名（如 Authorization）"
                  value={h.key}
                  onChange={e => setHeaders(headers.map((x, j) => j === i ? { ...x, key: e.target.value } : x))}
                  style={{ flex: '1 1 0', minWidth: 0 }}
                />
                <Input
                  placeholder="值（如 Bearer xxx）"
                  value={h.value}
                  onChange={e => setHeaders(headers.map((x, j) => j === i ? { ...x, value: e.target.value } : x))}
                  style={{ flex: '1 1 0', minWidth: 0 }}
                />
                <Button type="text" danger style={{ flexShrink: 0 }} onClick={() => setHeaders(headers.filter((_, j) => j !== i))}>删除</Button>
              </div>
            ))}
            <Button type="dashed" block onClick={() => setHeaders([...headers, { key: '', value: '' }])}>
              添加认证头
            </Button>
          </Form.Item>
          <Form.Item
            name="parallelToolCalls"
            label="并行工具调用"
            valuePropName="checked"
            initialValue={false}
            tooltip="允许该服务的工具被 LLM 一轮并行调用，适用于只读查询类工具（如 Doris 查询），可显著减少串行往返"
          >
            <Switch checkedChildren="开启" unCheckedChildren="关闭" />
          </Form.Item>
          <Form.Item
            name="forwardIdentity"
            label="透传调用方身份"
            valuePropName="checked"
            initialValue={false}
            tooltip="开启后网关把调用方的 X-Ontomind-Session-Token / X-Ontomind-User 透传给上游 MCP，使上游回调平台 REST 时能按真实用户鉴权。仅对可信的内部 MCP（如平台自带 ontomind-mcp）开启；对第三方服务开启等于把用户凭据交给它，请谨慎"
          >
            <Switch checkedChildren="开启" unCheckedChildren="关闭" />
          </Form.Item>
          <Form.Item
            name="schemaLoad"
            label="Schema 上下文加载策略"
            initialValue="eager"
            tooltip="eager=预注入子工具/schema 到提示词（省往返、吃上下文）；lazy=只加载工具名、用到时按需发现（省上下文、多往返）"
          >
            <Select options={[
              { value: 'eager', label: 'eager（预加载描述，省往返）' },
              { value: 'lazy', label: 'lazy（按需加载描述，省上下文）' },
            ]} />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={2} />
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        title={`连接测试 - ${testTarget?.name || ''}`}
        open={testOpen}
        onCancel={() => setTestOpen(false)}
        footer={<Button onClick={() => setTestOpen(false)}>关闭</Button>}
      >
        {testLoading ? <Text>测试中...</Text> : testResult ? (
          <div>
            {testResult.ok ? (
              <div>
                <Tag color="success">连接成功</Tag>
                <div style={{ marginTop: 8 }}>协议版本：{testResult.protocolVersion}</div>
                <div>服务端：{testResult.serverInfo?.name} {testResult.serverInfo?.version}</div>
                <div>延迟：{testResult.latencyMs}ms</div>
              </div>
            ) : (
              <div>
                <Tag color="error">连接失败</Tag>
                <div style={{ marginTop: 8 }}>{testResult.error}</div>
              </div>
            )}
          </div>
        ) : null}
      </Modal>

      <Drawer
        title="工具列表"
        open={toolsOpen}
        onClose={() => setToolsOpen(false)}
        width={520}
      >
        <Table
          rowKey="name"
          loading={toolsLoading}
          dataSource={tools.slice().sort((a: any, b: any) => String(a.name || '').localeCompare(String(b.name || '')))}
          pagination={false}
          columns={[
            { title: '工具名', dataIndex: 'name', key: 'name', render: (v: string) => <Text code>{v}</Text> },
            { title: '描述', dataIndex: 'description', key: 'description', ellipsis: true },
          ]}
        />
      </Drawer>
    </div>
  );
};

export default McpServerRegistry;
