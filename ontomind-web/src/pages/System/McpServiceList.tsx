import React, { useState, useEffect, useCallback } from 'react';
import {
  Card, Tag, Select, Input, Button, Space, Divider, message, Typography, Spin, Empty, Popconfirm, Modal, Form,
} from 'antd';
import {
  CheckCircleOutlined, CloseCircleOutlined, SendOutlined, DeleteOutlined, PlusOutlined, EditOutlined, CopyOutlined, ReloadOutlined, SearchOutlined,
} from '@ant-design/icons';
import ReactMarkdown from 'react-markdown';
import { getProviderList } from '@/api/model';
import { firstChatModelKey, isEmbeddingModel } from '@/utils/model';
import { checkMcpHealth, callMcpTool, callMcpToolAdmin, getApiKeys, revealApiKey } from '@/api/mcpApiKey';
import type { ModelProvider } from '@/types';
import { copyToClipboard } from '@/utils/clipboard';

const { Text } = Typography;

// ========== 类型 ==========
interface McpServiceDef {
  key: string;
  ontologyId: string;
  name: string;
  description: string;
  mcpTool: string;
  endpoint: string;
}

interface OntologyOption {
  label: string;
  value: string;
}

// ========== 单张服务卡片 ==========
interface ApiKeyOption {
  id: string;
  name: string;
  keyPrefix: string;
  enabled: boolean;
}

const ServiceCard: React.FC<{
  service: McpServiceDef;
  ontologyOptions: OntologyOption[];
  onDelete: (id: string) => void;
  activeProviders: ModelProvider[];
  apiKeys: ApiKeyOption[];
  healthStatus: 'loading' | 'up' | 'down';
}> = ({ service, ontologyOptions, onDelete, activeProviders, apiKeys, healthStatus }) => {
  // 模型选择（模型列表 / API Key 列表 / 健康状态由父组件一次性加载后下发，避免每张卡片重复请求）
  const [selectedModelKey, setSelectedModelKey] = useState<string>('');

  // 可在线编辑的端点地址
  const [endpoint, setEndpoint] = useState(service.endpoint);

  // 可编辑的服务名称
  const [serviceName, setServiceName] = useState(service.name);
  const [editingName, setEditingName] = useState(false);

  // 可编辑的描述
  const [description, setDescription] = useState(service.description);

  // 关联本体（可切换）
  const [selectedOntologyId, setSelectedOntologyId] = useState(service.ontologyId);

  // MCP API Key（用户可选择已有 key 或手动输入，持久化到 localStorage）
  const storageKey = `mcp_apikey_${service.key}`;
  const [selectedKeyId, setSelectedKeyId] = useState<string>('');
  const [manualApiKey, setManualApiKey] = useState<string>(() => {
    try { return localStorage.getItem(storageKey) || ''; } catch { return ''; }
  });

  // 实际使用的 API Key
  const effectiveApiKey = manualApiKey || '';

  // 保存 API Key 到 localStorage
  const persistApiKey = useCallback((key: string) => {
    setManualApiKey(key);
    try {
      if (key) localStorage.setItem(storageKey, key);
      else localStorage.removeItem(storageKey);
    } catch { /* silent */ }
  }, [storageKey]);

  // 选择已有 key 时 reveal 完整 key
  const handleSelectKey = useCallback(async (id: string) => {
    setSelectedKeyId(id);
    if (!id) {
      persistApiKey('');
      return;
    }
    try {
      const res = await revealApiKey(id);
      persistApiKey(res?.fullKey || '');
    } catch {
      message.error('获取 API Key 失败');
      persistApiKey('');
    }
  }, [persistApiKey]);

  // 测试
  const [testQuestion, setTestQuestion] = useState('');
  const [testResult, setTestResult] = useState<string>('');
  const [testLoading, setTestLoading] = useState(false);

  // 父组件下发 activeProviders 后，为尚未选择模型的卡片补齐默认模型
  useEffect(() => {
    if (activeProviders.length > 0 && !selectedModelKey) {
      const key = firstChatModelKey(activeProviders);
      if (key) setSelectedModelKey(key);
    }
  }, [activeProviders]); // eslint-disable-line react-hooks/exhaustive-deps

  // ---- 测试 ----
  const handleTest = async () => {
    if (!testQuestion.trim()) { message.warning('请输入查询'); return; }
    if (!effectiveApiKey) { message.warning('请先在连接配置中选择或输入 API Key'); return; }

    setTestLoading(true);
    setTestResult('');
    try {
      const args: Record<string, any> = {
        query: testQuestion.trim(),
        ontology_id: selectedOntologyId,
      };
      const resp = await callMcpTool('sparql_query', args, effectiveApiKey);
      if (resp?.error || resp?.result?.error) {
        setTestResult(`**错误**: ${resp?.result?.content?.[0]?.text || resp?.error?.message || resp?.error || '未知错误'}`);
      } else {
        const text = resp?.result?.content?.[0]?.text || '无返回内容';
        setTestResult(text);
      }
    } catch (e: any) {
      setTestResult(`**请求失败**: ${e.message}`);
    } finally {
      setTestLoading(false);
    }
  };

  return (
    <Card
      styles={{ body: { padding: 12 } }}
      title={
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <Space>
            {editingName ? (
              <Input
                size="small"
                value={serviceName}
                onChange={e => setServiceName(e.target.value)}
                onBlur={() => setEditingName(false)}
                onPressEnter={() => setEditingName(false)}
                autoFocus
                style={{ width: 180 }}
              />
            ) : (
              <>
                <span style={{ fontSize: 15, fontWeight: 600 }}>{serviceName}</span>
                <Button
                  type="text"
                  size="small"
                  icon={<EditOutlined />}
                  onClick={() => setEditingName(true)}
                  style={{ color: '#999' }}
                />
              </>
            )}
            {healthStatus === 'loading' ? (
              <Tag>检查中...</Tag>
            ) : healthStatus === 'up' ? (
              <Tag icon={<CheckCircleOutlined />} color="success">正常</Tag>
            ) : (
              <Tag icon={<CloseCircleOutlined />} color="error">异常</Tag>
            )}
          </Space>
          <Popconfirm
            title="确定要移除该 MCP 服务？"
            description="本体数据不会被删除，刷新页面后恢复。"
            onConfirm={() => onDelete(service.key)}
            okText="移除"
            cancelText="取消"
          >
            <Button type="text" size="small" danger icon={<DeleteOutlined />} />
          </Popconfirm>
        </div>
      }
    >
      {/* 配置信息 */}
      <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
        <div>
          <Text strong style={{ fontSize: 12 }}>关联本体</Text>
          <div style={{ marginTop: 2 }}>
            <Select
              value={selectedOntologyId || undefined}
              onChange={setSelectedOntologyId}
              style={{ width: '100%' }}
              size="small"
              showSearch
              optionFilterProp="label"
              placeholder="选择本体库"
              notFoundContent="暂无可用本体"
              options={ontologyOptions}
            />
          </div>
        </div>

        <div>
          <Text strong style={{ fontSize: 12 }}>配置模型</Text>
          <div style={{ marginTop: 2 }}>
            <Select
              value={selectedModelKey || undefined}
              onChange={setSelectedModelKey}
              style={{ width: '100%' }}
              size="small"
              showSearch
              optionFilterProp="label"
              placeholder="选择模型"
              notFoundContent={activeProviders.length === 0 ? '暂无可用模型' : '无匹配模型'}
              options={activeProviders.flatMap(p =>
                (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                  value: `${p.id}::${m.modelId}`,
                  label: m.name,
                })),
              ).sort((a, b) => a.label.localeCompare(b.label))}
            />
          </div>
        </div>

        <div>
          <Text strong style={{ fontSize: 12 }}>连接配置</Text>

          {/* API Key 选择器 */}
          <div style={{ marginTop: 4, display: 'flex', gap: 6 }}>
            <Select
              size="small"
              placeholder="选择已创建的 API Key"
              value={selectedKeyId || undefined}
              onChange={handleSelectKey}
              style={{ flex: 1 }}
              allowClear
              options={apiKeys.map(k => ({
                value: k.id,
                label: `${k.name} (${k.keyPrefix}...)`,
              })).sort((a, b) => a.label.localeCompare(b.label))}
              notFoundContent="暂无 API Key，可手动输入"
            />
          </div>
          <Input
            size="small"
            placeholder="或手动输入 API Key"
            value={manualApiKey}
            onChange={e => { persistApiKey(e.target.value); setSelectedKeyId(''); }}
            style={{ marginTop: 4 }}
          />

          {/* 生成的配置 JSON */}
          <div style={{ marginTop: 4, position: 'relative' }}>
            <Button
              type="text"
              size="small"
              icon={<CopyOutlined />}
              style={{ position: 'absolute', top: 2, right: 2, color: '#999', zIndex: 1 }}
              onClick={() => {
                const scopedUrl = selectedOntologyId ? `${endpoint}?ontology_id=${selectedOntologyId}` : endpoint;
                const keyVal = effectiveApiKey || '替换为你的 API Key';
                const config = `{\n  "mcpServers": {\n    "${serviceName || 'ontomind-kb'}": {\n      "type": "http",\n      "url": "${scopedUrl}",\n      "headers": {\n        "X-API-Key": "${keyVal}"\n      }\n    }\n  }\n}`;
                copyToClipboard(config).then(() => message.success('已复制'));
              }}
            />
            <pre style={{
              fontSize: 11,
              background: '#f6f8fa',
              padding: '6px 8px',
              borderRadius: 4,
              overflow: 'auto',
              margin: 0,
              maxHeight: 120,
            }}>
{`{
  "mcpServers": {
    "${serviceName || 'ontomind-kb'}": {
      "type": "http",
      "url": "${selectedOntologyId ? `${endpoint}?ontology_id=${selectedOntologyId}` : endpoint}",
      "headers": {
        "X-API-Key": "${effectiveApiKey ? effectiveApiKey.substring(0, 14) + '...' : '替换为你的 API Key'}"
      }
    }
  }
}`}
            </pre>
          </div>
        </div>


        <div>
          <Text strong style={{ fontSize: 12 }}>描述</Text>
          <div style={{ marginTop: 2 }}>
            <Input.TextArea
              value={description}
              onChange={e => setDescription(e.target.value)}
              size="small"
              autoSize={{ minRows: 1, maxRows: 3 }}
            />
          </div>
        </div>
      </div>

      <Divider style={{ margin: '10px 0' }} />

      {/* 在线测试 */}
      <Text strong style={{ fontSize: 13 }}>在线测试</Text>

      <div style={{ marginTop: 6, display: 'flex', gap: 6 }}>
        <Input.TextArea
          value={testQuestion}
          onChange={e => setTestQuestion(e.target.value)}
          placeholder="输入 SPARQL 查询..."
          autoSize={{ minRows: 1, maxRows: 3 }}
          style={{ flex: 1 }}
          onPressEnter={(e) => {
            if (!e.shiftKey) { e.preventDefault(); handleTest(); }
          }}
        />
        <Button
          type="primary"
          icon={<SendOutlined />}
          loading={testLoading}
          onClick={handleTest}
          size="small"
        >
          发送
        </Button>
      </div>

      {/* 测试结果 */}
      {testLoading && (
        <div style={{ marginTop: 10, textAlign: 'center' }}>
          <Spin tip="正在推理..." />
        </div>
      )}
      {testResult && !testLoading && (
        <Card
          size="small"
          style={{ marginTop: 10, background: '#fafafa' }}
          styles={{ body: { padding: 10, maxHeight: 260, overflow: 'auto' } }}
        >
          <div style={{ fontSize: 13 }}>
            <ReactMarkdown>{testResult}</ReactMarkdown>
          </div>
        </Card>
      )}

    </Card>
  );
};

// ========== 服务列表（动态从本体库生成） ==========
const McpServiceList: React.FC = () => {
  const [services, setServices] = useState<McpServiceDef[]>([]);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [deletedIds, setDeletedIds] = useState<Set<string>>(new Set());
  const [ontologyOptions, setOntologyOptions] = useState<OntologyOption[]>([]);
  const [searchText, setSearchText] = useState('');

  // 共享数据：模型列表 / API Key 列表 / 健康状态。父组件各加载一次并下发给所有卡片，
  // 避免每张 ServiceCard 挂载时各自重复请求（N 张卡片 → 3N 个请求）。
  const [activeProviders, setActiveProviders] = useState<ModelProvider[]>([]);
  const [apiKeys, setApiKeys] = useState<ApiKeyOption[]>([]);
  const [healthStatus, setHealthStatus] = useState<'loading' | 'up' | 'down'>('loading');

  const loadSharedData = useCallback(async () => {
    const [providersRes, keysRes, healthRes] = await Promise.allSettled([
      getProviderList(),
      getApiKeys({ page: 0, size: 50, sortBy: 'createdAt', sortDir: 'desc' }),
      checkMcpHealth(),
    ]);
    if (providersRes.status === 'fulfilled') {
      setActiveProviders((providersRes.value || []).filter(p => p.status?.toUpperCase() === 'ACTIVE'));
    }
    if (keysRes.status === 'fulfilled') {
      const page = keysRes.value as any;
      setApiKeys((page?.content || page?.records || []).filter((k: any) => k.enabled));
    }
    if (healthRes.status === 'fulfilled') {
      setHealthStatus((healthRes.value as any)?.status === 'UP' ? 'up' : 'down');
    } else {
      setHealthStatus('down');
    }
  }, []);

  // 新建服务
  const [createModalOpen, setCreateModalOpen] = useState(false);
  const [createForm] = Form.useForm();

  const handleDelete = (id: string) => {
    setDeletedIds(prev => new Set(prev).add(id));
    message.success('已移除该服务卡片');
  };

  const handleCreate = () => {
    createForm.validateFields().then(values => {
      const newService: McpServiceDef = {
        key: `custom-${Date.now()}`,
        ontologyId: values.ontologyId || '',
        name: values.name.trim(),
        description: values.description || '自定义 MCP 服务',
        mcpTool: values.mcpTool || 'sparql_query',
        endpoint: values.endpoint || `${window.location.origin}/ontomind/mcp`,
      };
      setServices(prev => [...prev, newService]);
      setCreateModalOpen(false);
      createForm.resetFields();
      message.success('MCP 服务已创建');
    }).catch(() => {});
  };

  const visibleServices = services.filter(svc => !deletedIds.has(svc.key));

  const filteredServices = visibleServices.filter(
    (svc) =>
      !searchText ||
      svc.name.includes(searchText) ||
      svc.description.includes(searchText),
  );

  const fetchOntologies = useCallback(async () => {
    try {
      // 页面初始化加载本体列表用管理端接口（JWT 鉴权），不依赖 API Key
      const resp = await callMcpToolAdmin('list_ontologies', {});
      if (resp?.error) {
        setLoading(false);
        return;
      }
      const text = resp?.result?.content?.[0]?.text || '';
      // 解析 Markdown 表格: | 本体 ID | 名称 | 三元组数量 |
      const lines = text.split('\n');
      const svcList: McpServiceDef[] = [];
      const ontOpts: OntologyOption[] = [];
      for (const line of lines) {
        const parts = line.split('|').map((s: string) => s.trim());
        if (parts.length >= 3 && parts[1] && !parts[1].includes('---') && parts[1] !== '本体 ID') {
          const ontologyId = parts[1];
          const ontologyName = parts[2];
          if (ontologyId && ontologyId.length > 2 && !ontologyId.startsWith('>')) {
            const displayName = ontologyName || ontologyId;
            ontOpts.push({ label: displayName, value: ontologyId });
            svcList.push({
              key: ontologyId,
              ontologyId,
              name: displayName,
              description: displayName,
              mcpTool: 'sparql_query',
              endpoint: `${window.location.origin}/ontomind/mcp`,
            });
          }
        }
      }
      setOntologyOptions(ontOpts.sort((a, b) => a.label.localeCompare(b.label)));
      setServices(svcList);
      setDeletedIds(new Set()); // 每次拉取都清除已移除标记，确保与本体列表同步
    } catch { /* silent */ }
    setLoading(false);
  }, []);

  const handleRefresh = useCallback(async () => {
    setRefreshing(true);
    await fetchOntologies();
    setRefreshing(false);
    message.success('已刷新');
  }, [fetchOntologies]);

  useEffect(() => {
    fetchOntologies();
    loadSharedData();
  }, [fetchOntologies, loadSharedData]);

  // 监听本体变更事件（创建、导入、删除），自动刷新列表
  useEffect(() => {
    const handleOntologyChanged = () => {
      fetchOntologies();
    };
    window.addEventListener('ontology-changed', handleOntologyChanged);
    return () => window.removeEventListener('ontology-changed', handleOntologyChanged);
  }, [fetchOntologies]);

  const renderContent = () => {
    if (loading) {
      return (
        <div style={{ textAlign: 'center', padding: 60 }}>
          <Spin tip="正在加载本体服务..." />
        </div>
      );
    }

    if (filteredServices.length === 0) {
      return (
        <Empty
          description={
            searchText
              ? '未找到匹配的服务'
              : services.length === 0
                ? '暂无已加载的本体，请先通过本体管理功能导入本体数据，或手动创建 MCP 服务'
                : '所有服务卡片已被移除，刷新页面可恢复'
          }
          style={{ padding: 40 }}
        />
      );
    }

    return (
      <div
        style={{
          display: 'grid',
          gridTemplateColumns: 'repeat(auto-fill, minmax(380px, 1fr))',
          gap: 16,
        }}
      >
        {filteredServices.slice().sort((a, b) => String(a.name || '').localeCompare(String(b.name || ''))).map(svc => (
          <ServiceCard
            key={svc.key}
            service={svc}
            ontologyOptions={ontologyOptions}
            onDelete={handleDelete}
            activeProviders={activeProviders}
            apiKeys={apiKeys}
            healthStatus={healthStatus}
          />
        ))}
      </div>
    );
  };

  return (
    <div>
      <div style={{ marginBottom: 16, display: 'flex', gap: 12, flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between' }}>
        <Space>
          <Input
            placeholder="搜索 MCP 服务"
            prefix={<SearchOutlined />}
            allowClear
            style={{ width: 200 }}
            value={searchText}
            onChange={(e) => setSearchText(e.target.value)}
          />
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreateModalOpen(true)}>
            新建 MCP 服务
          </Button>
          <Button icon={<ReloadOutlined spin={refreshing} />} onClick={handleRefresh} loading={refreshing}>
            刷新
          </Button>
        </Space>
        <Text type="secondary">
          {searchText
            ? `共 ${filteredServices.length} / ${visibleServices.length} 个服务`
            : `共 ${visibleServices.length} 个服务`}
        </Text>
      </div>

      {renderContent()}

      <Modal
        title="新建 MCP 服务"
        open={createModalOpen}
        onOk={handleCreate}
        onCancel={() => { setCreateModalOpen(false); createForm.resetFields(); }}
        okText="创建"
        cancelText="取消"
        destroyOnClose
      >
        <Form form={createForm} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item name="name" label="服务名称" rules={[{ required: true, message: '请输入服务名称' }]}>
            <Input placeholder="例如：产品知识问答" />
          </Form.Item>
          <Form.Item name="ontologyId" label="关联本体">
            <Select
              showSearch
              optionFilterProp="label"
              placeholder="选择本体库"
              notFoundContent="暂无可用本体"
              options={ontologyOptions}
              allowClear
            />
          </Form.Item>
          <Form.Item name="endpoint" label="连接地址" initialValue={`${window.location.origin}/ontomind/mcp`}>
            <Input placeholder="MCP 端点地址" />
          </Form.Item>
          <Form.Item name="mcpTool" label="MCP 工具" initialValue="sparql_query">
            <Select
              options={[
                { value: 'sparql_query', label: 'sparql_query - SPARQL 查询' },
                { value: 'search_concepts', label: 'search_concepts - 概念搜索' },
                { value: 'get_ontology_schema', label: 'get_ontology_schema - 本体结构' },
              ]}
            />
          </Form.Item>
          <Form.Item name="description" label="描述" initialValue="执行 SPARQL 查询，从本体知识库中检索数据。">
            <Input.TextArea rows={2} />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default McpServiceList;
