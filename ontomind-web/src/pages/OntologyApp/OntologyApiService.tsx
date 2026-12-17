import { useState, useEffect } from 'react';
import {
  Card, Form, Input, Select, Button, Typography, Space, Tag, Switch,
  InputNumber, Table, message, Spin, Empty, Descriptions, Divider, Alert, Modal, Collapse, Tabs,
} from 'antd';
import {
  ApiOutlined, CopyOutlined, ReloadOutlined, CheckCircleOutlined,
  CloseCircleOutlined, PlusOutlined, DeleteOutlined, SettingOutlined,
  PlayCircleOutlined, GlobalOutlined, CodeOutlined, InfoCircleOutlined,
} from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import {
  getApiServiceConfigs, createApiServiceConfig,
  updateApiServiceConfig, deleteApiServiceConfig,
} from '@/api/apiService';
import type { ApiServiceConfig } from '@/api/apiService';
import { listInstances, listTenants } from '@/api/instantiation';
import type { Tenant } from '@/types/instantiation';
import { copyToClipboard } from '@/utils/clipboard';

const { Title, Text } = Typography;

/** 实例化版本下拉选项（含租户维度） */
interface OntologyOption {
  label: string;
  value: string;
  ontologyId?: string;
  instanceId?: string;
  tenantId?: string;
  tenantName?: string;
}

/** 本体API服务配置页面 */
export default function OntologyApiServicePage() {
  const [configs, setConfigs] = useState<ApiServiceConfig[]>([]);
  const [loading, setLoading] = useState(false);
  const [modalOpen, setModalOpen] = useState(false);
  const [editingConfig, setEditingConfig] = useState<ApiServiceConfig | null>(null);
  const [testModalOpen, setTestModalOpen] = useState(false);
  const [testConfig, setTestConfig] = useState<ApiServiceConfig | null>(null);
  const [testQuery, setTestQuery] = useState('');
  const [testResult, setTestResult] = useState<string | null>(null);
  const [testLoading, setTestLoading] = useState(false);
  const [ontologyOptions, setOntologyOptions] = useState<OntologyOption[]>([]);
  const [ontologyLoading, setOntologyLoading] = useState(false);
  const [tenants, setTenants] = useState<Tenant[]>([]);
  const [selectedTenantId, setSelectedTenantId] = useState<string | undefined>(undefined);
  const [usageModalOpen, setUsageModalOpen] = useState(false);
  const [usageConfig, setUsageConfig] = useState<ApiServiceConfig | null>(null);
  const [form] = Form.useForm();

  useEffect(() => {
    loadConfigs();
    loadInstantiatedOntologies();
  }, []);

  /** 加载本体实例列表（租户+实例版本） */
  const loadInstantiatedOntologies = async () => {
    setOntologyLoading(true);
    try {
      const [instances, tenantList] = await Promise.all([listInstances(), listTenants()]);
      setTenants(tenantList || []);
      const tenantMap = new Map((tenantList || []).map((t: Tenant) => [t.id, t.name]));
      const options: OntologyOption[] = (instances || []).map((inst: any) => {
        const tenantName = tenantMap.get(inst.tenantId) || inst.tenantId || '';
        return {
          label: `${inst.name || '未命名实例'}${tenantName ? ` [${tenantName}]` : ''}`,
          value: inst.id,
          ontologyId: inst.ontologyId,
          instanceId: inst.id,
          tenantId: inst.tenantId,
          tenantName,
        };
      });
      setOntologyOptions(options);
    } catch (err) {
      console.error('加载实例列表失败:', err);
    } finally {
      setOntologyLoading(false);
    }
  };

  /** 根据所选租户过滤实例下拉选项 */
  const filteredOntologyOptions = selectedTenantId
    ? ontologyOptions.filter((o) => o.tenantId === selectedTenantId)
    : ontologyOptions;

  /** 根据 instanceId 反查所属租户（编辑时后端可能存的是默认 tenantId） */
  const resolveTenantId = (instanceId: string): string | undefined => {
    const opt = ontologyOptions.find((o) => o.value === instanceId);
    return opt?.tenantId;
  };

  /** 根据 instanceId 或 ontologyId 获取实例名称 */
  const getOntologyName = (id: string): string => {
    const opt = ontologyOptions.find(o => o.value === id);
    if (opt) return opt.label;
    const opt2 = ontologyOptions.find(o => o.ontologyId === id);
    return opt2 ? opt2.label : id;
  };

  const loadConfigs = async () => {
    setLoading(true);
    try {
      const data = await getApiServiceConfigs();
      setConfigs(data);
    } catch (err) {
      console.error('加载API服务配置失败:', err);
      message.error('加载API服务配置失败');
    } finally {
      setLoading(false);
    }
  };

  const handleSave = async () => {
    try {
      const values = await form.validateFields();
      if (editingConfig) {
        const updated = await updateApiServiceConfig(editingConfig.id, values);
        setConfigs(prev => prev.map(c => c.id === editingConfig.id ? { ...c, ...updated, ontologyName: getOntologyName(updated.ontologyId || '') } : c));
        message.success('更新成功');
      } else {
        const created = await createApiServiceConfig(values);
        setConfigs(prev => [...prev, { ...created, ontologyName: getOntologyName(created.ontologyId || '') }]);
        message.success('创建成功');
      }
      setModalOpen(false);
      setEditingConfig(null);
      form.resetFields();
    } catch (err: any) {
      if (err?.errorFields) return; // 表单校验错误
      console.error('保存失败:', err);
      message.error('保存失败');
    }
  };

  const handleDelete = async (id: string) => {
    try {
      await deleteApiServiceConfig(id);
      setConfigs(prev => prev.filter(c => c.id !== id));
      message.success('删除成功');
    } catch (err) {
      console.error('删除失败:', err);
      message.error('删除失败');
    }
  };

  /** 新建服务：重置表单与租户过滤 */
  const openCreateModal = () => {
    setEditingConfig(null);
    setSelectedTenantId(undefined);
    form.resetFields();
    form.setFieldsValue({ timeout: 30, maxQueryLimit: 1000, enabled: true });
    setModalOpen(true);
  };

  /** 编辑服务：按实例反查所属租户，保证下拉正确过滤 */
  const openEditModal = (record: ApiServiceConfig) => {
    setEditingConfig(record);
    const tenantId = resolveTenantId(record.ontologyId || '') || record.tenantId;
    setSelectedTenantId(tenantId);
    form.resetFields();
    form.setFieldsValue({ ...record, tenantId });
    setModalOpen(true);
  };

  const getDefaultTestQuery = (config: ApiServiceConfig): string => {
    if (config.apiType === 'sparql') {
      return 'SELECT ?instance ?type WHERE {\n'
        + '  ?instance a ?type .\n'
        + '  FILTER(!isBlank(?instance))\n'
        + '}\n'
        + 'LIMIT 10';
    }
    return '';
  };

  const handleTest = (config: ApiServiceConfig) => {
    setTestConfig(config);
    setTestQuery(getDefaultTestQuery(config));
    setTestResult(null);
    setTestModalOpen(true);
  };

  const executeTestQuery = async () => {
    if (!testQuery.trim()) {
      message.warning('请输入查询内容');
      return;
    }
    if (!testConfig) return;
    setTestLoading(true);
    setTestResult(null);
    try {
      const url = testConfig.baseUrl.replace(/\/+$/, '');
      const headers: Record<string, string> = { 'Content-Type': 'application/json', Accept: 'application/json' };
      if (testConfig.authEnabled && testConfig.authToken) {
        headers.Authorization = `Bearer ${testConfig.authToken}`;
      }
      const body: Record<string, string> = { query: testQuery };
      if (testConfig.ontologyId) {
        body.ontologyId = testConfig.ontologyId;
      }
      const resp = await fetch(url, {
        method: 'POST',
        headers,
        body: JSON.stringify(body),
      });
      if (!resp.ok) {
        const text = await resp.text().catch(() => '');
        let errMsg = `HTTP ${resp.status}`;
        try {
          const errJson = JSON.parse(text);
          errMsg = errJson.message || errJson.error || errMsg;
        } catch { /* 非 JSON 响应 */ }
        setTestResult(JSON.stringify({ status: resp.status, error: errMsg, url }, null, 2));
        return;
      }
      const data = await resp.json();
      setTestResult(JSON.stringify(data, null, 2));
    } catch (err: any) {
      setTestResult(`查询失败: ${err.message}`);
    } finally {
      setTestLoading(false);
    }
  };

  const columns: ColumnsType<ApiServiceConfig> = [
    {
      title: '服务名称',
      dataIndex: 'name',
      key: 'name',
      render: (name: string) => (
        <Space><ApiOutlined style={{ color: '#1677ff' }} /><Text strong>{name}</Text></Space>
      ),
    },
    {
      title: '关联本体实例化版本',
      dataIndex: 'ontologyName',
      key: 'ontologyName',
      width: 180,
      ellipsis: true,
      render: (name: string | undefined, record: ApiServiceConfig) => (
        <Tag color="geekblue">{name || getOntologyName(record.ontologyId || '')}</Tag>
      ),
    },
    {
      title: 'API 类型',
      dataIndex: 'apiType',
      key: 'apiType',
      width: 120,
      render: (v: string) => {
        const colorMap: Record<string, string> = { sparql: 'blue', rest: 'green', graphql: 'purple' };
        const labelMap: Record<string, string> = { sparql: 'SPARQL', rest: 'REST', graphql: 'GraphQL' };
        return <Tag color={colorMap[v]}>{labelMap[v] || v}</Tag>;
      },
    },
    {
      title: 'API 地址',
      dataIndex: 'baseUrl',
      key: 'baseUrl',
      ellipsis: true,
      render: (url: string) => <Text code style={{ fontSize: 12 }}>{url}</Text>,
    },
    {
      title: '状态',
      key: 'enabled',
      width: 80,
      render: (_, record) => record.enabled
        ? <Tag icon={<CheckCircleOutlined />} color="success">启用</Tag>
        : <Tag icon={<CloseCircleOutlined />} color="default">停用</Tag>,
    },
    {
      title: '查询上限',
      dataIndex: 'maxQueryLimit',
      key: 'maxQueryLimit',
      width: 100,
      align: 'center',
    },
    {
      title: '超时(秒)',
      dataIndex: 'timeout',
      key: 'timeout',
      width: 90,
      align: 'center',
    },
    {
      title: '操作',
      key: 'actions',
      width: 220,
      render: (_, record) => (
        <Space size="small">
          <Button type="link" size="small" icon={<PlayCircleOutlined />} onClick={() => handleTest(record)}>测试</Button>
          <Button type="link" size="small" icon={<CodeOutlined />} onClick={() => { setUsageConfig(record); setUsageModalOpen(true); }}>示例</Button>
          <Button type="link" size="small" icon={<SettingOutlined />} onClick={() => openEditModal(record)}>编辑</Button>
          <Button type="link" size="small" danger icon={<DeleteOutlined />} onClick={() => handleDelete(record.id)}>删除</Button>
        </Space>
      ),
    },
  ];

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
        <div>
          <Title level={4} style={{ margin: 0 }}>本体 API 服务</Title>
          <Text type="secondary">配置和管理本体 API 服务端点，支持 SPARQL / REST / GraphQL 接口对外提供服务</Text>
        </div>
        <Button type="primary" icon={<PlusOutlined />} onClick={openCreateModal}>
          新建服务
        </Button>
      </div>

      <Alert
        style={{ marginBottom: 16 }}
        type="info"
        showIcon
        icon={<GlobalOutlined />}
        message="本体 API 服务允许外部系统通过标准化接口查询本体知识图谱，可配置访问地址、认证方式和查询限制。"
      />

      {/* API 使用说明 */}
      <Collapse
        style={{ marginBottom: 16 }}
        items={[{
          key: 'usage',
          label: <Space><CodeOutlined /><Text strong>API 调用示例（点击展开）</Text></Space>,
          children: (
            <div>
              <Text>所有配置的 API 端点均为 <Text code>POST</Text> 请求，请求体为 JSON 格式。以下是一个完整的调用示例：</Text>
              <Tabs
                defaultActiveKey="curl"
                items={[
                  {
                    key: 'curl',
                    label: 'cURL',
                    children: (
                      <pre style={{
                        background: '#1e1e1e', color: '#d4d4d4', padding: 16, borderRadius: 6,
                        fontSize: 13, fontFamily: 'Consolas, Monaco, monospace', overflow: 'auto',
                        lineHeight: 1.6,
                      }}>
{`curl -X POST \\
  "http://<host>:<port>/ontomind/api/v1/query/<jenaModelName>" \\
  -H "Content-Type: application/json" \\
  -d '{
    "query": "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10",
    "ontologyId": "<本体实例ID>"
  }'`}
                      </pre>
                    ),
                  },
                  {
                    key: 'python',
                    label: 'Python',
                    children: (
                      <pre style={{
                        background: '#1e1e1e', color: '#d4d4d4', padding: 16, borderRadius: 6,
                        fontSize: 13, fontFamily: 'Consolas, Monaco, monospace', overflow: 'auto',
                        lineHeight: 1.6,
                      }}>
{`import requests

url = "http://<host>:<port>/ontomind/api/v1/query/<jenaModelName>"
headers = {"Content-Type": "application/json"}
body = {
    "query": "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10",
    "ontologyId": "<本体实例ID>"
}

resp = requests.post(url, json=body, headers=headers)
data = resp.json()
print(data)`}
                      </pre>
                    ),
                  },
                  {
                    key: 'javascript',
                    label: 'JavaScript',
                    children: (
                      <pre style={{
                        background: '#1e1e1e', color: '#d4d4d4', padding: 16, borderRadius: 6,
                        fontSize: 13, fontFamily: 'Consolas, Monaco, monospace', overflow: 'auto',
                        lineHeight: 1.6,
                      }}>
{`const url = "http://<host>:<port>/ontomind/api/v1/query/<jenaModelName>";
const body = {
  query: "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10",
  ontologyId: "<本体实例ID>"
};

const resp = await fetch(url, {
  method: "POST",
  headers: { "Content-Type": "application/json" },
  body: JSON.stringify(body)
});
const data = await resp.json();
console.log(data);`}
                      </pre>
                    ),
                  },
                ]}
              />
              <Divider style={{ margin: '12px 0' }} />
              <Text strong>请求参数说明：</Text>
              <ul style={{ marginTop: 8, paddingLeft: 20 }}>
                <li><Text code>query</Text> — SPARQL 查询语句（必填）</li>
                <li><Text code>ontologyId</Text> — 本体实例 ID（选填，路径中已包含时可省略）</li>
              </ul>
              <Text strong>响应格式：</Text>
              <pre style={{
                background: '#f5f5f5', padding: 12, borderRadius: 6, fontSize: 12,
                fontFamily: 'Consolas, Monaco, monospace', overflow: 'auto', marginTop: 8,
                border: '1px solid #e8e8e8',
              }}>
{`{
  "code": 200,
  "message": "操作成功",
  "data": {
    "ontologyId": "inst_xxx_v1.0.0",
    "queryType": "sparql",
    "status": "success",
    "variables": ["s", "p", "o"],
    "bindings": [
      { "s": "...", "p": "...", "o": "..." },
      ...
    ],
    "totalCount": 10
  },
  "timestamp": "2026-05-08T10:30:00"
}`}
              </pre>
              <Divider style={{ margin: '12px 0' }} />
              <Text type="secondary">
                <InfoCircleOutlined style={{ marginRight: 4 }} />
                如果该 API 服务开启了认证，需要在请求头中添加 <Text code>Authorization: Bearer {'<token>'}</Text>
              </Text>
            </div>
          ),
        }]}
      />

      <Card>
        <Table columns={columns} dataSource={configs} rowKey="id" loading={loading}
          locale={{ emptyText: <Empty description="暂无 API 服务配置" /> }}
        />
      </Card>

      {/* 新建/编辑服务 Modal */}
      <Modal title={editingConfig ? '编辑 API 服务' : '新建 API 服务'} open={modalOpen} onOk={handleSave}
        onCancel={() => { setModalOpen(false); setEditingConfig(null); form.resetFields(); }} width={560} okText="保存" cancelText="取消">
        <Form form={form} layout="vertical" style={{ marginTop: 16 }}
          onValuesChange={(changed) => {
            if ('tenantId' in changed) {
              setSelectedTenantId(changed.tenantId);
              // 切换租户后清空原实例关联及其派生字段，避免串租户
              form.setFieldsValue({ ontologyId: undefined, name: undefined, baseUrl: undefined });
            }
          }}>
          <Form.Item name="tenantId" label="所属租户" rules={[{ required: true, message: '请选择所属租户' }]}>
            <Select
              placeholder="请选择租户"
              showSearch
              optionFilterProp="label"
              options={tenants.map((t) => ({ label: t.name, value: t.id }))}
            />
          </Form.Item>
          <Form.Item name="ontologyId" label="关联本体实例化版本" rules={[{ required: true, message: '请选择关联本体实例化版本' }]}>
            <Select
              placeholder={selectedTenantId ? '选择已完成的实例化版本' : '请先选择租户'}
              showSearch
              optionFilterProp="label"
              loading={ontologyLoading}
              disabled={!selectedTenantId}
              notFoundContent={ontologyLoading ? <Spin size="small" /> : (selectedTenantId ? '该租户下暂无可用的实例化版本' : '请先选择租户')}
              options={selectedTenantId ? filteredOntologyOptions : []}
              onChange={(value) => {
                const opt = ontologyOptions.find(o => o.value === value);
                if (opt) {
                  // 自动填充服务名称和API地址（包含实例名和版本号）
                  const namePrefix = opt.label.replace(/\s*\[.*?\]\s*/g, '').trim();
                  const versionMatch = opt.label.match(/v(\d+\.\d+\.\d+)/);
                  const versionStr = versionMatch ? versionMatch[1] : '';
                  const dynamicBaseUrl = window.location.origin + '/ontomind/api/v1/query/' + encodeURIComponent(value);
                  if (!editingConfig && !form.getFieldValue('name')) {
                    form.setFieldsValue({
                      name: namePrefix + (versionStr ? ` v${versionStr}` : '') + ' SPARQL 服务',
                      baseUrl: dynamicBaseUrl,
                      apiType: 'sparql',
                    });
                  }
                  if (!form.getFieldValue('baseUrl')) {
                    form.setFieldsValue({ baseUrl: dynamicBaseUrl });
                  }
                }
              }}
            />
          </Form.Item>
          <Form.Item name="name" label="服务名称" rules={[{ required: true, message: '请输入服务名称' }]}>
            <Input placeholder="如：信贷风控本体 SPARQL 服务" />
          </Form.Item>
          <Form.Item name="apiType" label="API 类型" rules={[{ required: true }]}>
            <Select options={[
              { label: 'SPARQL Endpoint', value: 'sparql' },
              { label: 'REST API', value: 'rest' },
              { label: 'GraphQL', value: 'graphql' },
            ]} />
          </Form.Item>
          <Form.Item name="baseUrl" label="API 地址" tooltip="查询端点地址，包含实例名和版本号（如 inst_xxx_v1.0.0），选择本体实例化版本后自动生成"
            rules={[{ required: true, message: '请输入 API 地址' }]}>
            <Input placeholder="选择本体实例化版本后自动生成" />
          </Form.Item>
          <Form.Item name="enabled" label="启用状态" valuePropName="checked">
            <Switch checkedChildren="启用" unCheckedChildren="停用" />
          </Form.Item>
          <Form.Item name="authEnabled" label="启用认证" valuePropName="checked">
            <Switch checkedChildren="是" unCheckedChildren="否" />
          </Form.Item>
          <Form.Item noStyle shouldUpdate={(prev, cur) => prev.authEnabled !== cur.authEnabled}>
            {({ getFieldValue }) => getFieldValue('authEnabled') ? (
              <Form.Item name="authToken" label="认证 Token">
                <Input.Password placeholder={editingConfig?.hasAuthToken ? '已设置，留空则不修改' : 'Bearer token 或 API Key'} />
              </Form.Item>
            ) : null}
          </Form.Item>
          <Space size="large">
            <Form.Item name="maxQueryLimit" label="查询结果上限">
              <InputNumber min={1} max={100000} style={{ width: 140 }} />
            </Form.Item>
            <Form.Item name="timeout" label="超时时间(秒)">
              <InputNumber min={1} max={300} style={{ width: 140 }} />
            </Form.Item>
          </Space>
        </Form>
      </Modal>

      {/* 测试 Modal */}
      <Modal title={testConfig ? `测试 API - ${testConfig.name}` : '测试 API'} open={testModalOpen}
        onCancel={() => { setTestModalOpen(false); setTestResult(null); }} width={720} footer={null}>
        {testConfig && (
          <div>
            <Descriptions size="small" column={2} style={{ marginBottom: 16 }}>
              <Descriptions.Item label="API 类型"><Tag>{testConfig.apiType.toUpperCase()}</Tag></Descriptions.Item>
              <Descriptions.Item label="地址"><Text code style={{ fontSize: 11 }}>{testConfig.baseUrl}</Text></Descriptions.Item>
              <Descriptions.Item label="超时">{testConfig.timeout}s</Descriptions.Item>
              <Descriptions.Item label="查询上限">{testConfig.maxQueryLimit}</Descriptions.Item>
            </Descriptions>
            <Divider style={{ margin: '12px 0' }} />
            {testConfig.apiType === 'sparql' && (
              <>
                <Text strong>SPARQL 查询</Text>
                <div style={{ marginTop: 8, marginBottom: 12 }}>
                  <Input.TextArea
                    value={testQuery}
                    onChange={(e) => setTestQuery(e.target.value)}
                    placeholder={'SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10'}
                    rows={5}
                    style={{ fontFamily: 'monospace', fontSize: 13 }}
                  />
                </div>
              </>
            )}
            {testConfig.apiType === 'rest' && (
              <>
                <Text strong>REST 路径</Text>
                <div style={{ marginTop: 8, marginBottom: 12 }}>
                  <Input placeholder="/api/classes" value={testQuery} onChange={(e) => setTestQuery(e.target.value)} />
                </div>
              </>
            )}
            {testConfig.apiType === 'graphql' && (
              <>
                <Text strong>GraphQL 查询</Text>
                <div style={{ marginTop: 8, marginBottom: 12 }}>
                  <Input.TextArea
                    value={testQuery}
                    onChange={(e) => setTestQuery(e.target.value)}
                    placeholder={'{ classes { name properties { name } } }'}
                    rows={5}
                    style={{ fontFamily: 'monospace', fontSize: 13 }}
                  />
                </div>
              </>
            )}
            <Space>
              <Button type="primary" icon={<PlayCircleOutlined />} loading={testLoading} onClick={executeTestQuery}>执行查询</Button>
              <Button icon={<ReloadOutlined />} onClick={() => { setTestResult(null); setTestQuery(''); }}>清空</Button>
            </Space>
            {testLoading && (
              <div style={{ textAlign: 'center', padding: 24 }}>
                <Spin />
                <div style={{ marginTop: 8 }}><Text type="secondary">正在执行查询...</Text></div>
              </div>
            )}
            {testResult && !testLoading && (
              <div style={{ marginTop: 16 }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
                  <Text strong>查询结果</Text>
                  <Button type="text" size="small" icon={<CopyOutlined />} onClick={() => { copyToClipboard(testResult!); message.success('已复制'); }}>复制</Button>
                </div>
                <pre style={{ background: '#f5f5f5', padding: 12, borderRadius: 6, maxHeight: 300, overflow: 'auto', fontFamily: 'monospace', fontSize: 12, border: '1px solid #e8e8e8' }}>
                  {testResult}
                </pre>
              </div>
            )}
          </div>
        )}
      </Modal>

      {/* API 使用示例 Modal */}
      <Modal
        title={<Space><CodeOutlined />API 调用示例 - {usageConfig?.name}</Space>}
        open={usageModalOpen}
        onCancel={() => { setUsageModalOpen(false); setUsageConfig(null); }}
        width={720}
        footer={null}
      >
        {usageConfig && (
          <div>
            <Descriptions size="small" column={2} style={{ marginBottom: 16 }}>
              <Descriptions.Item label="API 地址">
                <Text code copyable style={{ fontSize: 12 }}>{usageConfig.baseUrl}</Text>
              </Descriptions.Item>
              <Descriptions.Item label="请求方式">
                <Tag color="blue">POST</Tag>
              </Descriptions.Item>
              <Descriptions.Item label="Content-Type">
                <Text code>application/json</Text>
              </Descriptions.Item>
              {usageConfig.authEnabled && (
                <Descriptions.Item label="认证方式">
                  <Tag color="orange">Bearer Token</Tag>
                </Descriptions.Item>
              )}
            </Descriptions>

            <Tabs
              defaultActiveKey="curl"
              items={[
                {
                  key: 'curl',
                  label: 'cURL',
                  children: (
                    <pre style={{
                      background: '#1e1e1e', color: '#d4d4d4', padding: 16, borderRadius: 6,
                      fontSize: 13, fontFamily: 'Consolas, Monaco, monospace', overflow: 'auto',
                      lineHeight: 1.6,
                    }}>
{`curl -X POST \\
  "${usageConfig.baseUrl}" \\
  -H "Content-Type: application/json"${usageConfig.authEnabled ? ` \\
  -H "Authorization: Bearer <your_token>"` : ''} \\
  -d '{
    "query": "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10"${usageConfig.ontologyId ? `,
    "ontologyId": "${usageConfig.ontologyId}"` : ''}
  }'`}
                    </pre>
                  ),
                },
                {
                  key: 'python',
                  label: 'Python',
                  children: (
                    <pre style={{
                      background: '#1e1e1e', color: '#d4d4d4', padding: 16, borderRadius: 6,
                      fontSize: 13, fontFamily: 'Consolas, Monaco, monospace', overflow: 'auto',
                      lineHeight: 1.6,
                    }}>
{`import requests

url = "${usageConfig.baseUrl}"
headers = {
    "Content-Type": "application/json"${usageConfig.authEnabled ? `,
    "Authorization": "Bearer <your_token>"` : ''}
}
body = {
    "query": "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10"${usageConfig.ontologyId ? `,
    "ontologyId": "${usageConfig.ontologyId}"` : ''}
}

resp = requests.post(url, json=body, headers=headers)
data = resp.json()
print(data)`}
                    </pre>
                  ),
                },
                {
                  key: 'javascript',
                  label: 'JavaScript',
                  children: (
                    <pre style={{
                      background: '#1e1e1e', color: '#d4d4d4', padding: 16, borderRadius: 6,
                      fontSize: 13, fontFamily: 'Consolas, Monaco, monospace', overflow: 'auto',
                      lineHeight: 1.6,
                    }}>
{`const url = "${usageConfig.baseUrl}";
const body = {
  query: "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10"${usageConfig.ontologyId ? `,
  ontologyId: "${usageConfig.ontologyId}"` : ''}
};
const headers = {
  "Content-Type": "application/json"${usageConfig.authEnabled ? `,
  "Authorization": "Bearer <your_token>"` : ''}
};

const resp = await fetch(url, {
  method: "POST",
  headers,
  body: JSON.stringify(body)
});
const data = await resp.json();
console.log(data);`}
                    </pre>
                  ),
                },
              ]}
            />

            <Alert
              style={{ marginTop: 12 }}
              type="info"
              showIcon
              message="提示：在 API 列表的「测试」按钮可直接在线调试，无需手动编写代码。"
            />
          </div>
        )}
      </Modal>
    </div>
  );
}
