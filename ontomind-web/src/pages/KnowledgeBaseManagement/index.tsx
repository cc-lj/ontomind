import { useState, useEffect, useCallback } from 'react';
import {
  Layout,
  Card,
  List,
  Table,
  Tag,
  Button,
  Spin,
  message,
  Typography,
  Space,
  Modal,
  Form,
  Input,
  Select,
  Tabs,
  Empty,
  Checkbox,
} from 'antd';
import type { CheckboxChangeEvent } from 'antd/es/checkbox';
import {
  BookOutlined,
  DatabaseOutlined,
  ApartmentOutlined,
  ThunderboltOutlined,
  SearchOutlined,
  PlusOutlined,
  DeleteOutlined,
  LinkOutlined,
  SettingOutlined,
  EyeOutlined,
  EyeInvisibleOutlined,
  CodeOutlined,
  TableOutlined,
} from '@ant-design/icons';
import {
  getKnowledgeBaseList,
  getKnowledgeBase,
  createKnowledgeBase,
  updateKnowledgeBase,
  deleteKnowledgeBase,
  batchDeleteKnowledgeBases,
  testKnowledgeBaseConnection,
  browseKnowledgeBase,
  searchVectors,
  executeGraphQuery,
} from '@/api/knowledgeBase';
import type { KnowledgeBase } from '@/types';

const { Sider, Content } = Layout;
const { Title, Text, Paragraph } = Typography;
const { TextArea } = Input;

// RAG 后端参数定义
const RAG_BACKENDS: Record<
  string,
  { label: string; fields: { name: string; label: string; required?: boolean; type?: string; sensitive?: boolean }[] }
> = {
  pinecone: {
    label: 'Pinecone',
    fields: [
      { name: 'environment', label: 'Environment', required: true },
      { name: 'api_key', label: 'API Key', required: true, sensitive: true },
      { name: 'index_name', label: 'Index Name', required: true },
    ],
  },
  weaviate: {
    label: 'Weaviate',
    fields: [
      { name: 'url', label: 'URL', required: true },
      { name: 'api_key', label: 'API Key', required: true, sensitive: true },
      { name: 'index_name', label: 'Index Name', required: true },
    ],
  },
  qdrant: {
    label: 'Qdrant',
    fields: [
      { name: 'host', label: 'Host', required: true },
      { name: 'port', label: 'Port', required: true, type: 'number' },
      { name: 'grpc_port', label: 'gRPC Port', type: 'number' },
      { name: 'api_key', label: 'API Key', sensitive: true },
    ],
  },
  milvus: {
    label: 'Milvus',
    fields: [
      { name: 'host', label: 'Host', required: true },
      { name: 'port', label: 'Port', required: true, type: 'number' },
      { name: 'user', label: 'User' },
      { name: 'password', label: 'Password', sensitive: true },
    ],
  },
  pgvector: {
    label: 'PgVector',
    fields: [
      { name: 'connection_string', label: 'Connection String', required: true, sensitive: true },
    ],
  },
};

// 图库后端参数定义
const GRAPH_BACKENDS: Record<
  string,
  { label: string; fields: { name: string; label: string; required?: boolean; type?: string; sensitive?: boolean }[] }
> = {
  neo4j: {
    label: 'Neo4j',
    fields: [
      { name: 'uri', label: 'URI (Bolt)', required: true },
      { name: 'user', label: 'User', required: true },
      { name: 'password', label: 'Password', required: true, sensitive: true },
    ],
  },
  falkordb: {
    label: 'FalkorDB',
    fields: [
      { name: 'host', label: 'Host', required: true },
      { name: 'port', label: 'Port', required: true, type: 'number' },
      { name: 'graph_name', label: 'Graph Name', required: true },
      { name: 'username', label: 'Username' },
      { name: 'password', label: 'Password', sensitive: true },
    ],
  },
  apache_age: {
    label: 'Apache AGE',
    fields: [
      { name: 'connection_string', label: 'Connection String', required: true, sensitive: true },
      { name: 'graph_name', label: 'Graph Name' },
    ],
  },
  hugegraph: {
    label: 'HugeGraph',
    fields: [
      { name: 'url', label: 'URL (RESTful API)', required: true },
      { name: 'graph', label: 'Graph Name', required: true },
      { name: 'user', label: 'User' },
      { name: 'password', label: 'Password', sensitive: true },
      { name: 'gremlin_endpoint', label: 'Gremlin Endpoint' },
    ],
  },
};

const KnowledgeBaseManagement: React.FC = () => {
  const [activeTab, setActiveTab] = useState<'rag' | 'graph'>('rag');
  const [knowledgeBases, setKnowledgeBases] = useState<KnowledgeBase[]>([]);
  const [selectedKb, setSelectedKb] = useState<KnowledgeBase | null>(null);
  const [loadingKbs, setLoadingKbs] = useState(false);

  // 连接测试
  const [testingConnection, setTestingConnection] = useState(false);
  const [testResult, setTestResult] = useState<{ success: boolean; message: string } | null>(null);

  // 浏览数据
  const [browsing, setBrowsing] = useState(false);
  const [browseData, setBrowseData] = useState<{ items: string[]; details?: any } | null>(null);

  // 向量搜索
  const [searchQuery, setSearchQuery] = useState('');
  const [searching, setSearching] = useState(false);
  const [searchResults, setSearchResults] = useState<any[] | null>(null);

  // 图查询
  const [graphQuery, setGraphQuery] = useState('');
  const [graphQueryLanguage, setGraphQueryLanguage] = useState('cypher');
  const [graphQueryResult, setGraphQueryResult] = useState<{
    columns: string[];
    rows: any[];
    total: number;
  } | null>(null);
  const [executingQuery, setExecutingQuery] = useState(false);

  // Modal
  const [createModalOpen, setCreateModalOpen] = useState(false);
  const [creating, setCreating] = useState(false);
  const [createForm] = Form.useForm();
  const [selectedBackend, setSelectedBackend] = useState<string>('');

  // 删除
  const [deleting, setDeleting] = useState(false);
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);

  // 编辑 Modal
  const [editModalOpen, setEditModalOpen] = useState(false);
  const [updating, setUpdating] = useState(false);
  const [editForm] = Form.useForm();

  // 敏感字段明文切换（连接配置展示区）
  const [revealedSensitive, setRevealedSensitive] = useState<Record<string, boolean>>({});

  const loadKnowledgeBases = useCallback(async () => {
    setLoadingKbs(true);
    try {
      const result = await getKnowledgeBaseList({ category: activeTab, size: 100 });
      const kbList = result || [];
      setKnowledgeBases(kbList);
      // Clear selection if selected KB is no longer in the list
      if (selectedKb && !kbList.find((kb: KnowledgeBase) => kb.id === selectedKb.id)) {
        setSelectedKb(null);
        clearDetailState();
      }
    } catch {
      message.error('加载知识库列表失败');
    } finally {
      setLoadingKbs(false);
    }
  }, [activeTab, selectedKb]);

  useEffect(() => {
    loadKnowledgeBases();
  }, [activeTab]);

  const clearDetailState = () => {
    setTestResult(null);
    setBrowseData(null);
    setSearchResults(null);
    setGraphQueryResult(null);
    setGraphQuery('');
    setSearchQuery('');
    setRevealedSensitive({});
  };

  const handleToggleSelect = (kbId: string, checked: boolean) => {
    setSelectedRowKeys(prev =>
      checked ? [...prev, kbId] : prev.filter(id => id !== kbId)
    );
  };

  const handleSelectAll = (e: CheckboxChangeEvent) => {
    if (e.target.checked) {
      setSelectedRowKeys(filteredKbs.map(kb => kb.id));
    } else {
      setSelectedRowKeys([]);
    }
  };

  const handleSelectKb = async (kb: KnowledgeBase) => {
    setSelectedKb(kb);
    clearDetailState();
    // 列表接口不含 configJson，拉取详情以展示连接配置并支持编辑回显
    try {
      const detail = await getKnowledgeBase(kb.id);
      setSelectedKb(detail);
    } catch {
      // 详情获取失败时保留列表项，配置区显示占位
    }
    // 自动浏览
    try {
      setBrowsing(true);
      const data = await browseKnowledgeBase(kb.id);
      setBrowseData(data);
    } catch {
      setBrowseData(null);
    } finally {
      setBrowsing(false);
    }
  };

  const handleTestConnection = async () => {
    if (!selectedKb) return;
    setTestingConnection(true);
    setTestResult(null);
    try {
      const result = await testKnowledgeBaseConnection(selectedKb.id);
      setTestResult(result);
      message.success(result.success ? '连接成功' : `连接失败: ${result.message}`);
      if (result.success) {
        loadKnowledgeBases();
      }
    } catch {
      setTestResult({ success: false, message: '测试请求失败' });
    } finally {
      setTestingConnection(false);
    }
  };

  const handleCreate = async () => {
    try {
      const values = await createForm.validateFields();
      setCreating(true);
      const config: Record<string, any> = {};
      const backendDef =
        activeTab === 'rag' ? RAG_BACKENDS[values.backend] : GRAPH_BACKENDS[values.backend];
      if (backendDef) {
        backendDef.fields.forEach((f) => {
          if (values[f.name] !== undefined && values[f.name] !== '') {
            config[f.name] = f.type === 'number' ? Number(values[f.name]) : values[f.name];
          }
        });
      }
      await createKnowledgeBase({
        name: values.name,
        description: values.description,
        category: activeTab,
        backend: values.backend,
        configJson: JSON.stringify(config),
      });
      message.success('创建成功');
      setCreateModalOpen(false);
      createForm.resetFields();
      loadKnowledgeBases();
    } catch (err: any) {
      if (err?.errorFields) throw err; // 校验失败时重新抛出，保持 Modal 打开
      message.error('创建失败');
    } finally {
      setCreating(false);
    }
  };

  const handleEdit = async () => {
    if (!selectedKb) return;
    try {
      const values = await editForm.validateFields();
      setUpdating(true);
      const config: Record<string, any> = JSON.parse(selectedKb.configJson || '{}');
      const backendDef =
        selectedKb.category === 'rag'
          ? RAG_BACKENDS[selectedKb.backend]
          : GRAPH_BACKENDS[selectedKb.backend];
      if (backendDef) {
        backendDef.fields.forEach((f) => {
          if (values[f.name] !== undefined && values[f.name] !== '') {
            config[f.name] = f.type === 'number' ? Number(values[f.name]) : values[f.name];
          }
        });
      }
      const updated = await updateKnowledgeBase(selectedKb.id, {
        name: values.name,
        description: values.description,
        configJson: JSON.stringify(config),
      });
      setSelectedKb(updated);
      message.success('更新成功');
      setEditModalOpen(false);
      loadKnowledgeBases();
    } catch (err: any) {
      if (err?.errorFields) throw err; // 校验失败时重新抛出，保持 Modal 打开
      message.error('更新失败');
    } finally {
      setUpdating(false);
    }
  };

  const handleDelete = async () => {
    if (!selectedKb || deleting) return;
    Modal.confirm({
      title: '确认删除',
      content: `确定要删除知识库 "${selectedKb.name}" 吗？`,
      okText: '删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        setDeleting(true);
        try {
          await deleteKnowledgeBase(selectedKb.id);
          message.success('删除成功');
          setSelectedKb(null);
          clearDetailState();
          loadKnowledgeBases();
        } catch {
          message.error('删除失败');
          throw new Error('删除失败'); // 保持 Modal 打开
        } finally {
          setDeleting(false);
        }
      },
    });
  };

  const handleBatchDelete = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedRowKeys.length} 个知识库吗？此操作不可恢复。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await batchDeleteKnowledgeBases(selectedRowKeys as string[]);
          message.success(`成功删除 ${selectedRowKeys.length} 个知识库`);
          setSelectedRowKeys([]);
          setSelectedKb(null);
          clearDetailState();
          loadKnowledgeBases();
        } catch {
          message.error('批量删除失败');
        }
      },
    });
  };

  const handleVectorSearch = async () => {
    if (!selectedKb || !searchQuery.trim()) return;
    setSearching(true);
    setSearchResults(null);
    try {
      const result = await searchVectors(selectedKb.id, searchQuery.trim());
      setSearchResults(result.results);
    } catch {
      message.error('搜索失败');
    } finally {
      setSearching(false);
    }
  };

  const handleGraphQuery = async () => {
    if (!selectedKb || !graphQuery.trim()) return;
    setExecutingQuery(true);
    setGraphQueryResult(null);
    try {
      const result = await executeGraphQuery(selectedKb.id, graphQuery.trim(), graphQueryLanguage);
      setGraphQueryResult(result);
    } catch {
      message.error('查询执行失败');
    } finally {
      setExecutingQuery(false);
    }
  };

  const filteredKbs = knowledgeBases.slice().sort((a, b) =>
    String(a.name || '').localeCompare(String(b.name || '')));

  const getConfigFields = (kb: KnowledgeBase) => {
    const backendDef =
      kb.category === 'rag' ? RAG_BACKENDS[kb.backend] : GRAPH_BACKENDS[kb.backend];
    return backendDef?.fields || [];
  };

  const parseConfigJson = (kb: KnowledgeBase): Record<string, any> => {
    try {
      return JSON.parse(kb.configJson || '{}');
    } catch {
      return {};
    }
  };

  const openEditModal = () => {
    if (!selectedKb) return;
    // selectedKb 已在选中时通过详情接口拉取，含完整 configJson
    const config = parseConfigJson(selectedKb);
    const fields = getConfigFields(selectedKb);
    const initialValues: Record<string, any> = {
      name: selectedKb.name,
      description: selectedKb.description,
    };
    fields.forEach((f) => {
      initialValues[f.name] = config[f.name] ?? '';
    });
    editForm.setFieldsValue(initialValues);
    setEditModalOpen(true);
  };

  const renderConfigDisplay = (kb: KnowledgeBase) => {
    const config = parseConfigJson(kb);
    const fields = getConfigFields(kb);
    return (
      <Table
        dataSource={fields.map((f) => ({
          key: f.name,
          name: f.label,
          value: config[f.name] !== undefined ? String(config[f.name]) : '-',
          sensitive: f.sensitive,
        }))}
        columns={[
          { title: '参数', dataIndex: 'name', key: 'name', width: 160 },
          {
            title: '值',
            dataIndex: 'value',
            key: 'value',
            render: (v: string, record: { key: string; sensitive?: boolean }) =>
              record.sensitive && v !== '-' ? (
                <Space size={4}>
                  <Text type="secondary">
                    {revealedSensitive[record.key] ? v : '******'}
                  </Text>
                  <Button
                    size="small"
                    type="text"
                    icon={
                      revealedSensitive[record.key] ? (
                        <EyeInvisibleOutlined />
                      ) : (
                        <EyeOutlined />
                      )
                    }
                    onClick={() =>
                      setRevealedSensitive((prev) => ({
                        ...prev,
                        [record.key]: !prev[record.key],
                      }))
                    }
                  />
                </Space>
              ) : (
                <Text copyable>{v}</Text>
              ),
          },
        ]}
        pagination={false}
        size="small"
      />
    );
  };

  return (
    <div style={{ marginTop: -12 }}>
      <div style={{ marginBottom: 8 }}>
        <Title level={4}>三方知识库集成</Title>
        <Text type="secondary">
          管理 RAG 向量知识库与图知识库连接，支持在线浏览、搜索与查询
        </Text>
      </div>

      <div style={{ marginBottom: 8 }}>
        <Tabs
          activeKey={activeTab}
          onChange={(key) => {
            setActiveTab(key as 'rag' | 'graph');
            setSelectedKb(null);
            clearDetailState();
          }}
          items={[
            {
              key: 'rag',
              label: (
                <Space>
                  <ThunderboltOutlined />
                  <span>RAG 知识库</span>
                </Space>
              ),
            },
            {
              key: 'graph',
              label: (
                <Space>
                  <ApartmentOutlined />
                  <span>知识图谱库</span>
                </Space>
              ),
            },
          ]}
        />
      </div>

      <Layout style={{ background: 'transparent', minHeight: 'calc(100vh - 200px)' }}>
        <Sider width={300} style={{ background: 'transparent', paddingRight: 16 }}>
          <Card
            title={
              <Space>
                <DatabaseOutlined />
                <span>
                  {activeTab === 'rag' ? 'RAG 知识库列表' : '图库列表'}
                </span>
              </Space>
            }
            size="small"
            loading={loadingKbs}
            extra={
              <Space>
                {selectedRowKeys.length > 0 && (
                  <Button
                    size="small"
                    danger
                    icon={<DeleteOutlined />}
                    onClick={handleBatchDelete}
                  >
                    批量删除 ({selectedRowKeys.length})
                  </Button>
                )}
                <Button
                  type="primary"
                  size="small"
                  icon={<PlusOutlined />}
                  onClick={() => {
                    createForm.resetFields();
                    setSelectedBackend('');
                    setCreateModalOpen(true);
                  }}
                >
                  新建
                </Button>
              </Space>
            }
          >
            {filteredKbs.length > 0 && (
              <div style={{ padding: '4px 12px 8px', borderBottom: '1px solid #f0f0f0' }}>
                <Checkbox
                  indeterminate={selectedRowKeys.length > 0 && selectedRowKeys.length < filteredKbs.length}
                  checked={selectedRowKeys.length === filteredKbs.length && filteredKbs.length > 0}
                  onChange={handleSelectAll}
                >
                  全选
                </Checkbox>
              </div>
            )}
            {filteredKbs.length > 0 ? (
              <List
                dataSource={filteredKbs}
                renderItem={(kb) => (
                  <List.Item
                    style={{
                      cursor: 'pointer',
                      padding: '8px 12px',
                      borderRadius: 4,
                      backgroundColor: selectedKb?.id === kb.id ? '#f5f5f5' : 'transparent',
                      marginBottom: 4,
                    }}
                  >
                    <Checkbox
                      checked={selectedRowKeys.includes(kb.id)}
                      onChange={(e) => handleToggleSelect(kb.id, e.target.checked)}
                      onClick={(e) => e.stopPropagation()}
                      style={{ marginRight: 8 }}
                    />
                    <div style={{ flex: 1, cursor: 'pointer' }} onClick={() => handleSelectKb(kb)}>
                      <List.Item.Meta
                      title={
                        <Space size={4} direction="vertical">
                          <Space>
                            <Text strong>{kb.name}</Text>
                            <Tag
                              color={
                                kb.status === 'connected'
                                  ? 'green'
                                  : kb.status === 'error'
                                    ? 'red'
                                    : 'default'
                              }
                            >
                              {kb.status === 'connected'
                                ? '已连接'
                                : kb.status === 'error'
                                  ? '异常'
                                  : '未连接'}
                            </Tag>
                          </Space>
                          <Text type="secondary" style={{ fontSize: 11 }}>
                            {(activeTab === 'rag' ? RAG_BACKENDS[kb.backend]?.label : GRAPH_BACKENDS[kb.backend]?.label) || kb.backend}
                          </Text>
                        </Space>
                      }
                    />
                    </div>
                  </List.Item>
                )}
              />
            ) : (
              <Empty
                description={`暂无${activeTab === 'rag' ? 'RAG 知识库' : '知识图谱库'}`}
                image={Empty.PRESENTED_IMAGE_SIMPLE}
              />
            )}
          </Card>
        </Sider>

        <Content style={{ paddingLeft: 16 }}>
          {selectedKb ? (
            <>
              {/* 基本信息与配置 */}
              <Card
                title={
                  <Space>
                    <SettingOutlined />
                    <span>连接配置</span>
                    <Tag color="blue">{selectedKb.name}</Tag>
                  </Space>
                }
                size="small"
                extra={
                  <Space>
                    <Button
                      size="small"
                      icon={<LinkOutlined />}
                      loading={testingConnection}
                      onClick={handleTestConnection}
                    >
                      测试连接
                    </Button>
                    <Button
                      size="small"
                      icon={<SettingOutlined />}
                      onClick={openEditModal}
                    >
                      编辑配置
                    </Button>
                    <Button
                      size="small"
                      danger
                      icon={<DeleteOutlined />}
                      loading={deleting}
                      onClick={handleDelete}
                    >
                      删除
                    </Button>
                  </Space>
                }
              >
                <div style={{ marginBottom: 12 }}>
                  <Space>
                    <Text strong>后端类型:</Text>
                    <Tag color="purple">
                      {(activeTab === 'rag' ? RAG_BACKENDS[selectedKb.backend]?.label : GRAPH_BACKENDS[selectedKb.backend]?.label) || selectedKb.backend}
                    </Tag>
                    {selectedKb.description && (
                      <>
                        <Text strong>描述:</Text>
                        <Text>{selectedKb.description}</Text>
                      </>
                    )}
                  </Space>
                </div>
                {testResult && (
                  <div style={{ marginBottom: 12 }}>
                    <Tag color={testResult.success ? 'green' : 'red'}>
                      {testResult.success ? '连接成功' : `连接失败: ${testResult.message}`}
                    </Tag>
                  </div>
                )}
                {renderConfigDisplay(selectedKb)}
              </Card>

              {/* 在线浏览 */}
              <Card
                title={
                  <Space>
                    <EyeOutlined />
                    <span>在线浏览</span>
                  </Space>
                }
                size="small"
                style={{ marginTop: 16 }}
                loading={browsing}
              >
                {browseData?.items && browseData.items.length > 0 ? (
                  <List
                    size="small"
                    dataSource={browseData.items.slice().sort((a, b) => a.localeCompare(b))}
                    renderItem={(item: string) => (
                      <List.Item>
                        <Space>
                          {activeTab === 'rag' ? (
                            <DatabaseOutlined />
                          ) : (
                            <ApartmentOutlined />
                          )}
                          <Text>{item}</Text>
                        </Space>
                      </List.Item>
                    )}
                  />
                ) : (
                  <div style={{ textAlign: 'center', padding: 24 }}>
                    {browsing ? (
                      <Spin tip="正在浏览..." />
                    ) : (
                      <Text type="secondary">
                        {activeTab === 'rag'
                          ? '暂无索引信息，请检查连接配置'
                          : '暂无图信息，请检查连接配置'}
                      </Text>
                    )}
                  </div>
                )}
              </Card>

              {/* RAG: 向量搜索 */}
              {activeTab === 'rag' && (
                <Card
                  title={
                    <Space>
                      <SearchOutlined />
                      <span>向量搜索</span>
                    </Space>
                  }
                  size="small"
                  style={{ marginTop: 16 }}
                >
                  <Space direction="vertical" style={{ width: '100%' }}>
                    <Space.Compact style={{ width: '100%' }}>
                      <Input
                        placeholder="输入搜索文本..."
                        value={searchQuery}
                        onChange={(e) => setSearchQuery(e.target.value)}
                        onPressEnter={handleVectorSearch}
                      />
                      <Button
                        type="primary"
                        icon={<SearchOutlined />}
                        loading={searching}
                        onClick={handleVectorSearch}
                      >
                        搜索
                      </Button>
                    </Space.Compact>
                    {searchResults && (
                      <Table
                        dataSource={searchResults.map((r: any, i: number) => ({
                          ...r,
                          _key: i,
                        }))}
                        columns={
                          searchResults.length > 0
                            ? Object.keys(searchResults[0])
                                .filter((k) => k !== '_key')
                                .map((k) => ({
                                  title: k,
                                  dataIndex: k,
                                  key: k,
                                  ellipsis: true,
                                }))
                            : []
                        }
                        rowKey="_key"
                        size="small"
                        scroll={{ x: 'max-content' }}
                        pagination={{ defaultPageSize: 10 }}
                      />
                    )}
                  </Space>
                </Card>
              )}

              {/* Graph: 查询 */}
              {activeTab === 'graph' && (
                <Card
                  title={
                    <Space>
                      <CodeOutlined />
                      <span>图查询</span>
                    </Space>
                  }
                  size="small"
                  style={{ marginTop: 16 }}
                >
                  <Space direction="vertical" style={{ width: '100%' }}>
                    <Space>
                      <Select
                        value={graphQueryLanguage}
                        onChange={setGraphQueryLanguage}
                        size="small"
                        style={{ width: 120 }}
                        options={[
                          { label: 'Cypher', value: 'cypher' },
                          { label: 'Gremlin', value: 'gremlin' },
                          { label: 'SPARQL', value: 'sparql' },
                        ]}
                      />
                      <Button
                        type="primary"
                        icon={<CodeOutlined />}
                        loading={executingQuery}
                        onClick={handleGraphQuery}
                      >
                        执行
                      </Button>
                    </Space>
                    <TextArea
                      rows={4}
                      placeholder={
                        graphQueryLanguage === 'cypher'
                          ? 'MATCH (n) RETURN n LIMIT 25'
                          : graphQueryLanguage === 'gremlin'
                            ? 'g.V().limit(25)'
                            : 'SELECT * WHERE { ?s ?p ?o } LIMIT 25'
                      }
                      value={graphQuery}
                      onChange={(e) => setGraphQuery(e.target.value)}
                    />
                    {graphQueryResult && (
                      <Table
                        dataSource={graphQueryResult.rows.map((r: any, i: number) => ({
                          ...r,
                          _key: i,
                        }))}
                        columns={graphQueryResult.columns.map((c: string) => ({
                          title: c,
                          dataIndex: c,
                          key: c,
                          ellipsis: true,
                        }))}
                        rowKey="_key"
                        size="small"
                        scroll={{ x: 'max-content' }}
                        pagination={{
                          showTotal: (t) => `共 ${t} 条`,
                          showSizeChanger: true,
                          pageSizeOptions: ['10', '20', '50', '100'],
                          defaultPageSize: 20,
                        }}
                      />
                    )}
                  </Space>
                </Card>
              )}
            </>
          ) : (
            <Card style={{ textAlign: 'center', padding: 80 }}>
              <Empty
                image={
                  <BookOutlined style={{ fontSize: 64, color: '#d9d9d9' }} />
                }
                description={
                  <>
                    <Paragraph>
                      请选择 {activeTab === 'rag' ? 'RAG 知识库' : '知识图谱库'} 以查看详情
                    </Paragraph>
                    <Button
                      type="primary"
                      icon={<PlusOutlined />}
                      onClick={() => {
                        createForm.resetFields();
                        setSelectedBackend('');
                        setCreateModalOpen(true);
                      }}
                    >
                      新建{activeTab === 'rag' ? 'RAG 知识库' : '知识图谱库'}
                    </Button>
                  </>
                }
              />
            </Card>
          )}
        </Content>
      </Layout>

      {/* 创建 Modal */}
      <Modal
        title={`新建${activeTab === 'rag' ? 'RAG 知识库' : '知识图谱库'}`}
        open={createModalOpen}
        onOk={handleCreate}
        onCancel={() => setCreateModalOpen(false)}
        confirmLoading={creating}
        okText="创建"
        cancelText="取消"
        width={560}
      >
        <Form form={createForm} layout="vertical">
          <Form.Item
            name="name"
            label="名称"
            rules={[{ required: true, message: '请输入知识库名称' }]}
          >
            <Input placeholder="输入知识库名称" />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <TextArea rows={2} placeholder="输入描述（可选）" />
          </Form.Item>
          <Form.Item
            name="backend"
            label="后端类型"
            rules={[{ required: true, message: '请选择后端类型' }]}
          >
            <Select
              placeholder="选择后端类型"
              onChange={(value) => setSelectedBackend(value)}
              options={Object.entries(
                activeTab === 'rag' ? RAG_BACKENDS : GRAPH_BACKENDS,
              ).map(([key, def]) => ({
                value: key,
                label: def.label,
              })).sort((a, b) => a.label.localeCompare(b.label))}
            />
          </Form.Item>
          {selectedBackend &&
            (activeTab === 'rag'
              ? RAG_BACKENDS[selectedBackend]
              : GRAPH_BACKENDS[selectedBackend]
            )?.fields.map((field) => (
              <Form.Item
                key={field.name}
                name={field.name}
                label={field.label}
                rules={
                  field.required
                    ? [{ required: true, message: `请输入 ${field.label}` }]
                    : []
                }
              >
                {field.sensitive ? (
                  <Input.Password placeholder={field.label} />
                ) : (
                  <Input
                    placeholder={field.label}
                    type={field.type === 'number' ? 'number' : 'text'}
                  />
                )}
              </Form.Item>
            ))}
        </Form>
      </Modal>

      {/* 编辑 Modal */}
      <Modal
        title="编辑知识库配置"
        open={editModalOpen}
        onOk={handleEdit}
        onCancel={() => setEditModalOpen(false)}
        confirmLoading={updating}
        okText="保存"
        cancelText="取消"
        width={560}
      >
        <Form form={editForm} layout="vertical">
          <Form.Item
            name="name"
            label="名称"
            rules={[{ required: true, message: '请输入知识库名称' }]}
          >
            <Input placeholder="输入知识库名称" />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <TextArea rows={2} placeholder="输入描述（可选）" />
          </Form.Item>
          {selectedKb &&
            getConfigFields(selectedKb).map((field) => (
              <Form.Item
                key={field.name}
                name={field.name}
                label={field.label}
                rules={
                  // 编辑态：敏感字段已脱敏回显为空，留空即“不修改”，故不作为必填
                  field.required && !field.sensitive
                    ? [{ required: true, message: `请输入 ${field.label}` }]
                    : []
                }
              >
                {field.sensitive ? (
                  <Input.Password
                    placeholder={
                      selectedKb.hasCredentials ? '已设置，留空则不修改' : field.label
                    }
                  />
                ) : (
                  <Input
                    placeholder={field.label}
                    type={field.type === 'number' ? 'number' : 'text'}
                  />
                )}
              </Form.Item>
            ))}
        </Form>
      </Modal>
    </div>
  );
};

export default KnowledgeBaseManagement;
