import { useEffect, useMemo, useState } from 'react';
import { Table, Button, Modal, Form, Input, Select, Tag, Space, message, Popconfirm, Typography, Card, List, Spin, Layout, Descriptions, Radio, Empty } from 'antd';
import { PlusOutlined, LinkOutlined, EyeOutlined, DeleteOutlined, EditOutlined, DatabaseOutlined, TableOutlined, CloseOutlined, ImportOutlined, FileExcelOutlined, ConsoleSqlOutlined, PlayCircleOutlined, ClearOutlined, CheckCircleOutlined, HistoryOutlined } from '@ant-design/icons';
import client from '@/api/client';
import { discoverTables, queryTableData, batchDeleteDataSources, executeCustomSql, getDataSourcePermissions } from '@/api/datasource';
import type { DataSource, TableInfo, TableData, SqlQueryResult } from '@/types';
import ImportDataModal from './ImportDataModal';
import ImportHistoryModal from './ImportHistoryModal';

const { Title, Text } = Typography;
const { Sider, Content } = Layout;
const { TextArea } = Input;

/** 单元格展示值：null/undefined 显示空，对象序列化，其余转字符串 */
const formatCell = (v: any): string => {
  if (v === null || v === undefined) return '';
  if (typeof v === 'object') return JSON.stringify(v);
  return String(v);
};

/** 各数据库类型的默认端口提示 */
const DEFAULT_PORT_HINT: Record<string, string> = {
  mysql: '3306',
  doris: '9030',
  starrocks: '9030',
  oceanbase: '2881（OBProxy 常见 2883）',
  postgresql: '5432',
  oracle: '1521',
  dameng: '5236',
  clickhouse: '8123',
  hive: '10000',
  gaussdb: '5432（华为云常见 8000）',
  opengauss: '5432',
};

const DB_TYPE_OPTIONS = [
  { value: 'clickhouse', label: 'ClickHouse' },
  { value: 'dameng', label: '达梦 DM' },
  { value: 'doris', label: 'Apache Doris' },
  { value: 'gaussdb', label: 'GaussDB' },
  { value: 'hive', label: 'Hive' },
  { value: 'mysql', label: 'MySQL' },
  { value: 'oceanbase', label: 'OceanBase' },
  { value: 'oracle', label: 'Oracle' },
  { value: 'postgresql', label: 'PostgreSQL' },
  { value: 'starrocks', label: 'StarRocks' },
];

const DataSourcePage: React.FC = () => {
  // 数据源列表状态
  const [data, setData] = useState<DataSource[]>([]);
  const [loading, setLoading] = useState(false);
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
  const [modalOpen, setModalOpen] = useState(false);
  const [editModalOpen, setEditModalOpen] = useState(false);
  const [editingDataSource, setEditingDataSource] = useState<DataSource | null>(null);
  const [editingHasPassword, setEditingHasPassword] = useState(false);
  const [form] = Form.useForm();
  const [editForm] = Form.useForm();
  const createDbType = Form.useWatch(['config', 'dbType'], form);
  const editDbType = Form.useWatch(['config', 'dbType'], editForm);
  const [testing, setTesting] = useState<string | null>(null);
  const [searchText, setSearchText] = useState('');

  // 结构化数据浏览状态
  const [browseOpen, setBrowseOpen] = useState(false);
  const [browseDataSourceId, setBrowseDataSourceId] = useState<string | null>(null);
  const [browseDataSourceName, setBrowseDataSourceName] = useState('');
  const [browseDataSourceType, setBrowseDataSourceType] = useState<string>('');
  const [tables, setTables] = useState<TableInfo[]>([]);
  const [selectedTable, setSelectedTable] = useState<string | null>(null);
  const [selectedSchema, setSelectedSchema] = useState<string | null>(null);
  const [loadingTables, setLoadingTables] = useState(false);
  const [tableData, setTableData] = useState<TableData | null>(null);
  const [loadingData, setLoadingData] = useState(false);

  // 导入数据 Modal 状态
  const [importModalOpen, setImportModalOpen] = useState(false);

  // 加载记录 Modal 状态（datasourceId 为空表示查看全部数据源）
  const [historyModalOpen, setHistoryModalOpen] = useState(false);
  const [historyDatasourceId, setHistoryDatasourceId] = useState<string | null>(null);
  const [historyDatasourceName, setHistoryDatasourceName] = useState('');

  // SQL 操作窗口状态（按数据源独立：每个库各自保存 SQL 文本与执行结果）
  const [sqlOpen, setSqlOpen] = useState(false);
  const [sqlDsId, setSqlDsId] = useState<string | null>(null);
  const [sqlDsName, setSqlDsName] = useState('');
  const [sqlDsType, setSqlDsType] = useState('');
  const [sqlTexts, setSqlTexts] = useState<Record<string, string>>({});
  const [sqlResults, setSqlResults] = useState<Record<string, SqlQueryResult | null>>({});
  const [sqlErrors, setSqlErrors] = useState<Record<string, string | null>>({});
  const [sqlLoadingId, setSqlLoadingId] = useState<string | null>(null);
  // 结果表格分页（受控，保证手动切换每页条数后跨查询保持生效）
  const [sqlPageSize, setSqlPageSize] = useState(50);
  const [sqlPage, setSqlPage] = useState(1);
  // 当前用户对各数据源的写权限（平台 IAM 控制；只读时收窄为仅 SELECT）
  const [canWriteMap, setCanWriteMap] = useState<Record<string, boolean>>({});
  const [permLoadedMap, setPermLoadedMap] = useState<Record<string, boolean>>({});

  useEffect(() => { loadData(); }, []);

  // 按名称/类型关键字过滤数据源（客户端过滤，数据量小）
  const filteredData = useMemo(() => {
    const sorted = data.slice().sort((a: any, b: any) =>
      String(a.name || '').localeCompare(String(b.name || '')));
    const kw = searchText.trim().toLowerCase();
    if (!kw) return sorted;
    return sorted.filter((d) =>
      String(d.name || '').toLowerCase().includes(kw) ||
      String(d.type || '').toLowerCase().includes(kw));
  }, [data, searchText]);

  const loadData = async () => {
    setLoading(true);
    try {
      const res: any = await client.get('/datasources');
      setData(res.data || []);
    } catch { /* */ }
    setLoading(false);
  };

  // ===== 数据源 CRUD =====

  const handleCreate = async (values: any) => {
    try {
      await client.post('/datasources', { ...values, configJson: JSON.stringify(values.config || {}) });
      message.success('创建成功');
      setModalOpen(false);
      form.resetFields();
      loadData();
    } catch { /* */ }
  };

  const handleEdit = (record: DataSource) => {
    setEditingDataSource(record);
    setEditingHasPassword(!!record.hasPassword);
    try {
      const config = record.configJson ? JSON.parse(record.configJson) : {};
      editForm.setFieldsValue({
        name: record.name,
        type: record.type,
        config: {
          host: config.host || '',
          port: config.port || '',
          database: config.database || '',
          username: config.username || '',
          password: '', // 不回显密码，留空表示不修改
          dbType: config.dbType || 'mysql',
          sid: config.sid || false,
          oceanbaseMode: config.oceanbaseMode || 'mysql',
        },
      });
      setEditModalOpen(true);
    } catch (e) {
      message.error('配置解析失败');
    }
  };

  const handleUpdate = async (values: any) => {
    if (!editingDataSource) return;
    try {
      await client.put(`/datasources/${editingDataSource.id}`, {
        name: values.name,
        configJson: JSON.stringify(values.config || {}),
      });
      message.success('更新成功');
      setEditModalOpen(false);
      editForm.resetFields();
      setEditingDataSource(null);
      loadData();
    } catch { /* */ }
  };

  const handleTest = async (id: string) => {
    setTesting(id);
    try {
      const res: any = await client.post(`/datasources/${id}/test-connection`);
      if (res.data?.connected) {
        message.success(res.data?.message || '连接成功');
        loadData();
      } else {
        message.error(res.data?.message || '连接失败');
        loadData();
      }
    } catch { /* handled by interceptor */ }
    setTesting(null);
  };

  const handleDelete = async (id: string) => {
    try {
      await client.delete(`/datasources/${id}`);
      message.success('删除成功');
      loadData();
    } catch { /* */ }
  };

  const handleBatchDelete = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedRowKeys.length} 个数据源吗？此操作不可恢复。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await batchDeleteDataSources(selectedRowKeys as string[]);
          message.success(`成功删除 ${selectedRowKeys.length} 个数据源`);
          setSelectedRowKeys([]);
          loadData();
        } catch {
          message.error('批量删除失败');
        }
      },
    });
  };

  // ===== 结构化数据浏览 =====

  const handleBrowse = async (record: DataSource) => {
    setBrowseDataSourceId(record.id);
    setBrowseDataSourceName(record.name);
    setBrowseDataSourceType(record.type);
    setBrowseOpen(true);
    setSelectedTable(null);
    setSelectedSchema(null);
    setTableData(null);
    setLoadingTables(true);
    try {
      const tableList = await discoverTables(record.id);
      setTables(tableList || []);
    } catch {
      message.error('加载表列表失败');
    } finally {
      setLoadingTables(false);
    }
  };

  const handleTableSelect = async (table: TableInfo) => {
    setSelectedTable(table.tableName);
    setSelectedSchema(table.schema || null);
    setTableData(null);
    setLoadingData(true);
    try {
      const data = await queryTableData(browseDataSourceId!, table.tableName, table.schema, 0, 1000);
      setTableData(data);
    } catch {
      message.error('加载表数据失败');
    } finally {
      setLoadingData(false);
    }
  };

  const handleCloseBrowse = () => {
    setBrowseOpen(false);
    setBrowseDataSourceId(null);
    setTables([]);
    setSelectedTable(null);
    setSelectedSchema(null);
    setTableData(null);
  };

  const selectedTableInfo = tables.find(t => t.tableName === selectedTable && (t.schema || null) === selectedSchema);

  // 打开加载记录（不传数据源 = 查看全部）
  const openImportHistory = (dsId?: string, dsName?: string) => {
    setHistoryDatasourceId(dsId || null);
    setHistoryDatasourceName(dsName || '');
    setHistoryModalOpen(true);
  };

  // 导入成功后刷新表列表
  const handleImportSuccess = async () => {
    if (browseDataSourceId) {
      setLoadingTables(true);
      try {
        const tableList = await discoverTables(browseDataSourceId);
        setTables(tableList || []);
      } catch {
        // ignore
      } finally {
        setLoadingTables(false);
      }
    }
  };

  // ===== SQL 操作 =====

  // 拉取某数据源的读写权限（按 dsId 缓存）
  const loadPermissions = (dsId: string) => {
    setPermLoadedMap(prev => ({ ...prev, [dsId]: false }));
    getDataSourcePermissions(dsId)
      .then(p => setCanWriteMap(prev => ({ ...prev, [dsId]: !!p.canWrite })))
      .catch(() => {
        // 权限接口异常时 fail-closed：按只读处理，避免越权写入
        setCanWriteMap(prev => ({ ...prev, [dsId]: false }));
      })
      .finally(() => setPermLoadedMap(prev => ({ ...prev, [dsId]: true })));
  };

  // 打开某数据源的独立 SQL 操作弹窗
  const handleOpenSql = (record: DataSource) => {
    setSqlDsId(record.id);
    setSqlDsName(record.name);
    setSqlDsType(record.type);
    setSqlOpen(true);
    loadPermissions(record.id);
  };

  const handleCloseSql = () => {
    setSqlOpen(false);
  };

  // 实际执行 SQL（page/pageSize 可选：SELECT 且二者皆传时走后端分页，否则全量返回）
  const runSqlFor = async (dsId: string, sql: string, page?: number, pageSize?: number) => {
    setSqlLoadingId(dsId);
    setSqlErrors(prev => ({ ...prev, [dsId]: null }));
    try {
      const result = await executeCustomSql(dsId, sql, page, pageSize);
      setSqlResults(prev => ({ ...prev, [dsId]: result }));
    } catch (err: any) {
      setSqlResults(prev => ({ ...prev, [dsId]: null }));
      setSqlErrors(prev => ({ ...prev, [dsId]: err?.message || 'SQL 执行失败' }));
    } finally {
      setSqlLoadingId(null);
    }
  };

  // 执行 SQL（Ctrl/Cmd + Enter）；破坏性 DDL（DROP/TRUNCATE）二次确认
  const runFor = async (dsId: string) => {
    const sql = (sqlTexts[dsId] || '').trim();
    if (!sql) {
      message.warning('请输入要执行的 SQL 语句');
      return;
    }
    if (sqlDsType !== 'jdbc') {
      message.warning('只有 JDBC 数据源支持 SQL 操作');
      return;
    }
    // 去掉前导注释/空白后取首个关键字，用于破坏性 DDL 判定与只读权限收窄
    const stripped = sql.replace(/^\s*(?:--[^\n]*\n|\/\*[\s\S]*?\*\/\s*)*/, '').trim();
    const firstWord = /^([a-z_]+)/i.exec(stripped)?.[1]?.toLowerCase() || '';
    // 平台权限只有读：仅允许 SELECT，其余（DML 写 / DDL）前端直接拦下
    const canWrite = canWriteMap[dsId] ?? true;
    if (!canWrite && firstWord !== 'select') {
      message.warning('当前仅有只读权限，仅支持 SELECT 查询');
      return;
    }
    if (firstWord === 'drop' || firstWord === 'truncate') {
      Modal.confirm({
        title: '确认执行破坏性操作？',
        content: (
          <div>
            <Text type="danger">该语句将删除表或数据，且通常不可恢复：</Text>
            <pre style={{ marginTop: 8, padding: 8, background: '#fff1f0', borderRadius: 4, overflow: 'auto' }}>{sql}</pre>
          </div>
        ),
        okText: '确认执行',
        okButtonProps: { danger: true },
        cancelText: '取消',
        onOk: () => runSqlFor(dsId, sql),
      });
      return;
    }
    // SELECT 走后端分页第 1 页；其余语句全量（后端忽略分页参数）
    setSqlPage(1);
    const isSelect = firstWord === 'select';
    await runSqlFor(dsId, sql, isSelect ? 0 : undefined, isSelect ? sqlPageSize : undefined);
  };

  const clearFor = (dsId: string) => {
    setSqlTexts(prev => ({ ...prev, [dsId]: '' }));
    setSqlResults(prev => ({ ...prev, [dsId]: null }));
    setSqlErrors(prev => ({ ...prev, [dsId]: null }));
  };

  // 当前 SQL 弹窗的派生状态
  const sqlCurrent = {
    sql: sqlDsId ? (sqlTexts[sqlDsId] || '') : '',
    result: sqlDsId ? (sqlResults[sqlDsId] || null) : null,
    error: sqlDsId ? (sqlErrors[sqlDsId] || null) : null,
    loading: sqlDsId != null && sqlLoadingId === sqlDsId,
    isJdbc: sqlDsType === 'jdbc',
    canWrite: sqlDsId ? (canWriteMap[sqlDsId] ?? true) : true,
    permLoaded: sqlDsId ? (permLoadedMap[sqlDsId] ?? false) : false,
  };
  // 分页总数：优先用后端 COUNT；COUNT 失败（total 为空）时按 hasMore 估算，保证仍能翻页
  const sqlTotal = (() => {
    const r = sqlCurrent.result;
    if (!r) return 0;
    if (r.total != null) return r.total;
    const len = r.rows?.length || 0;
    return r.hasMore ? (sqlPage - 1) * sqlPageSize + len + 1 : (sqlPage - 1) * sqlPageSize + len;
  })();

  // ===== 渲染 =====

  const columns = [
    { title: '名称', dataIndex: 'name', key: 'name' },
    { title: '类型', dataIndex: 'type', key: 'type', render: (t: string) => <Tag>{t.toUpperCase()}</Tag> },
    { title: '状态', dataIndex: 'status', key: 'status', render: (s: string) => {
      const map: Record<string, { color: string; text: string }> = {
        connected: { color: 'green', text: '已连接' },
        disconnected: { color: 'default', text: '未连接' },
        error: { color: 'red', text: '连接异常' },
      };
      const info = map[s] || { color: 'default', text: s };
      return <Tag color={info.color}>{info.text}</Tag>;
    }},
    { title: '创建时间', dataIndex: 'createdAt', key: 'createdAt' },
    {
      title: '操作', key: 'action', render: (_: any, record: DataSource) => (
        <Space>
          <Button size="small" icon={<EyeOutlined />} onClick={() => handleBrowse(record)}>浏览数据</Button>
          <Button size="small" icon={<ConsoleSqlOutlined />} onClick={() => handleOpenSql(record)}>SQL 操作</Button>
          <Button size="small" icon={<HistoryOutlined />} onClick={() => openImportHistory(record.id, record.name)}>加载记录</Button>
          <Button size="small" icon={<LinkOutlined />} loading={testing === record.id} onClick={() => handleTest(record.id)}>测试</Button>
          <Button size="small" icon={<EditOutlined />} onClick={() => handleEdit(record)}>编辑</Button>
          <Popconfirm title="确认删除？" onConfirm={() => handleDelete(record.id)}>
            <Button size="small" danger icon={<DeleteOutlined />}>删除</Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 16 }}>
        <Title level={4} style={{ margin: 0 }}>结构化数据管理</Title>
        <Space>
          <Input.Search
            allowClear
            placeholder="搜索数据库名称 / 类型"
            style={{ width: 240 }}
            value={searchText}
            onChange={(e) => setSearchText(e.target.value)}
            onSearch={(v) => setSearchText(v)}
          />
          {selectedRowKeys.length > 0 && (
            <Button danger icon={<DeleteOutlined />} onClick={handleBatchDelete}>
              批量删除 ({selectedRowKeys.length})
            </Button>
          )}
          <Button icon={<ImportOutlined />} onClick={() => setImportModalOpen(true)}>导入数据</Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setModalOpen(true)}>添加数据源</Button>
        </Space>
      </div>
      <Table dataSource={filteredData} columns={columns} rowKey="id" loading={loading}
        rowSelection={{
          selectedRowKeys,
          onChange: setSelectedRowKeys,
        }}
        pagination={{ showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100'], defaultPageSize: 20 }}
      />

      {/* ===== 添加数据源对话框 ===== */}
      <Modal title="添加数据源" open={modalOpen} onCancel={() => setModalOpen(false)} onOk={() => form.submit()} width={600}>
        <Form form={form} layout="vertical" onFinish={handleCreate}>
          <Form.Item name="name" label="名称" rules={[{ required: true }]}>
            <Input placeholder="例如：核心业务数据库" />
          </Form.Item>
          <Form.Item name="type" label="类型" rules={[{ required: true }]}>
            <Select options={[{ value: 'jdbc', label: 'JDBC 数据库' }, { value: 'rest', label: 'REST API' }, { value: 'mq', label: '消息队列' }]} />
          </Form.Item>
          <Form.Item name={['config', 'dbType']} label="数据库类型" initialValue="mysql" rules={[{ required: true }]}>
            <Select options={DB_TYPE_OPTIONS} />
          </Form.Item>
          {createDbType === 'oceanbase' && (
            <Form.Item name={['config', 'oceanbaseMode']} label="OceanBase 兼容模式" initialValue="mysql" preserve={false}>
              <Radio.Group>
                <Radio value="mysql">MySQL 模式</Radio>
                <Radio value="oracle">Oracle 模式</Radio>
              </Radio.Group>
            </Form.Item>
          )}
          <Form.Item name={['config', 'host']} label="主机">
            <Input placeholder="localhost" />
          </Form.Item>
          <Form.Item name={['config', 'port']} label="端口">
            <Input placeholder={DEFAULT_PORT_HINT[createDbType] || '3306'} />
          </Form.Item>
          {createDbType === 'oracle' && (
            <Form.Item name={['config', 'sid']} label="Oracle 连接方式" initialValue={false}>
              <Radio.Group>
                <Radio value={false}>服务名 Service Name（默认，推荐）</Radio>
                <Radio value={true}>SID（Oracle 11g 传统实例常用）</Radio>
              </Radio.Group>
            </Form.Item>
          )}
          <Form.Item name={['config', 'database']} label={
            createDbType === 'oracle' ? '服务名 / SID'
              : createDbType === 'dameng' ? '模式名（可选）'
              : createDbType === 'oceanbase' ? '数据库名 / 默认 Schema（Oracle 模式可留空）'
              : '数据库'
          }>
            <Input placeholder={
              createDbType === 'oracle' ? '服务名或 SID'
                : createDbType === 'dameng' ? '默认登录用户模式，可留空'
                : createDbType === 'oceanbase' ? '数据库名（Oracle 模式可留空，默认当前用户 Schema）'
                : '数据库名'
            } />
          </Form.Item>
          <Form.Item name={['config', 'username']} label="用户名">
            <Input placeholder="root" />
          </Form.Item>
          <Form.Item name={['config', 'password']} label="密码">
            <Input.Password placeholder="请输入密码" />
          </Form.Item>
        </Form>
      </Modal>

      {/* ===== 编辑数据源对话框 ===== */}
      <Modal title="编辑数据源" open={editModalOpen} onCancel={() => { setEditModalOpen(false); editForm.resetFields(); setEditingDataSource(null); setEditingHasPassword(false); }} onOk={() => editForm.submit()} width={600}>
        <Form form={editForm} layout="vertical" onFinish={handleUpdate}>
          <Form.Item name="name" label="名称" rules={[{ required: true }]}>
            <Input placeholder="例如：核心业务数据库" />
          </Form.Item>
          <Form.Item name="type" label="类型">
            <Input disabled />
          </Form.Item>
          <Form.Item name={['config', 'dbType']} label="数据库类型" rules={[{ required: true }]}>
            <Select options={DB_TYPE_OPTIONS} />
          </Form.Item>
          {editDbType === 'oceanbase' && (
            <Form.Item name={['config', 'oceanbaseMode']} label="OceanBase 兼容模式" initialValue="mysql" preserve={false}>
              <Radio.Group>
                <Radio value="mysql">MySQL 模式</Radio>
                <Radio value="oracle">Oracle 模式</Radio>
              </Radio.Group>
            </Form.Item>
          )}
          <Form.Item name={['config', 'host']} label="主机">
            <Input placeholder="localhost" />
          </Form.Item>
          <Form.Item name={['config', 'port']} label="端口">
            <Input placeholder={DEFAULT_PORT_HINT[editDbType] || '3306'} />
          </Form.Item>
          {editDbType === 'oracle' && (
            <Form.Item name={['config', 'sid']} label="Oracle 连接方式" initialValue={false}>
              <Radio.Group>
                <Radio value={false}>服务名 Service Name（默认，推荐）</Radio>
                <Radio value={true}>SID（Oracle 11g 传统实例常用）</Radio>
              </Radio.Group>
            </Form.Item>
          )}
          <Form.Item name={['config', 'database']} label={
            editDbType === 'oracle' ? '服务名 / SID'
              : editDbType === 'dameng' ? '模式名（可选）'
              : editDbType === 'oceanbase' ? '数据库名 / 默认 Schema（Oracle 模式可留空）'
              : '数据库'
          }>
            <Input placeholder={
              editDbType === 'oracle' ? '服务名或 SID'
                : editDbType === 'dameng' ? '默认登录用户模式，可留空'
                : editDbType === 'oceanbase' ? '数据库名（Oracle 模式可留空，默认当前用户 Schema）'
                : '数据库名'
            } />
          </Form.Item>
          <Form.Item name={['config', 'username']} label="用户名">
            <Input placeholder="root" />
          </Form.Item>
          <Form.Item name={['config', 'password']} label="密码">
            <Input.Password placeholder={editingHasPassword ? '已设置，留空则不修改' : '请输入密码'} />
          </Form.Item>
        </Form>
      </Modal>

      {/* ===== 结构化数据浏览（全屏抽屉） ===== */}
      <Modal
        title={
          <Space>
            <DatabaseOutlined />
            <span>结构化数据浏览 - {browseDataSourceName}</span>
          </Space>
        }
        open={browseOpen}
        onCancel={handleCloseBrowse}
        width={1200}
        footer={null}
        destroyOnClose
      >
        <Layout style={{ background: 'transparent', minHeight: 500 }}>
          {/* 左侧：表列表 */}
          <Sider width={280} style={{ background: 'transparent', paddingRight: 16 }}>
            <Card
              title={<Space><TableOutlined /><span>数据表列表</span></Space>}
              size="small"
              extra={
                (browseDataSourceType === 'jdbc') && (
                  <Button
                    type="primary"
                    size="small"
                    icon={<ImportOutlined />}
                    onClick={() => setImportModalOpen(true)}
                  >
                    导入数据
                  </Button>
                )
              }
              bodyStyle={{ maxHeight: 480, overflow: 'auto', padding: '4px 0' }}
            >
              {loadingTables ? (
                <div style={{ textAlign: 'center', padding: 24 }}><Spin tip="加载中..." /></div>
              ) : tables.length === 0 ? (
                <div style={{ textAlign: 'center', padding: 24 }}>
                  <Text type="secondary">未发现数据表</Text>
                </div>
              ) : (
                <List
                  dataSource={tables.slice().sort((a: any, b: any) =>
                    String((a.schema ? `${a.schema}.` : '') + (a.tableName || '')).localeCompare(String((b.schema ? `${b.schema}.` : '') + (b.tableName || ''))))}
                  renderItem={(table) => (
                    <List.Item
                      style={{
                        cursor: 'pointer',
                        padding: '8px 12px',
                        borderRadius: 4,
                        backgroundColor: selectedTable === table.tableName ? '#f5f5f5' : 'transparent',
                      }}
                      onClick={() => handleTableSelect(table)}
                    >
                      <List.Item.Meta
                        avatar={<TableOutlined style={{ color: '#1890ff' }} />}
                        title={
                          <Text strong style={{ fontSize: 13 }}>
                            {table.schema ? `${table.schema}.${table.tableName}` : table.tableName}
                          </Text>
                        }
                        description={table.columns ? `${table.columns.length} 列` : '未知结构'}
                      />
                    </List.Item>
                  )}
                />
              )}
            </Card>
          </Sider>

          {/* 右侧：数据预览 + 表结构 */}
          <Content style={{ paddingLeft: 16 }}>
            {selectedTable ? (
              <>
                {/* 数据预览 */}
                <Card
                  title={
                    <Space>
                      <EyeOutlined />
                      <span>数据预览</span>
                      <Tag color="blue">{browseDataSourceName}</Tag>
                      <Tag color="green">{selectedSchema ? `${selectedSchema}.${selectedTable}` : selectedTable}</Tag>
                    </Space>
                  }
                  size="small"
                  loading={loadingData}
                >
                  {tableData ? (
                    <>
                      <div style={{ marginBottom: 12 }}>
                        <Text type="secondary">共 {tableData.total} 行数据（预览前 {tableData.rows?.length || 0} 行）</Text>
                      </div>
                      <Table
                        dataSource={tableData.rows}
                        columns={(tableData.columns || []).map(col => ({
                          title: col,
                          dataIndex: col,
                          key: col,
                          ellipsis: true,
                        }))}
                        pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100', '200'] }}
                        size="small"
                        scroll={{ x: 'max-content' }}
                        rowKey={(_r: any, idx?: number) => String(idx)}
                      />
                    </>
                  ) : !loadingData ? (
                    <div style={{ textAlign: 'center', padding: 24 }}>
                      <Text type="secondary">暂无数据</Text>
                    </div>
                  ) : null}
                </Card>

                {/* 表结构 */}
                {selectedTableInfo?.columns && (
                  <Card title="表结构" size="small" style={{ marginTop: 16 }}>
                    <Table
                      dataSource={selectedTableInfo.columns.slice().sort((a: any, b: any) =>
                        String(a.name || '').localeCompare(String(b.name || '')))}
                      columns={[
                        { title: '列名', dataIndex: 'name', key: 'name' },
                        { title: '类型', dataIndex: 'type', key: 'type', width: 120 },
                        { title: '注释', dataIndex: 'comment', key: 'comment', ellipsis: true },
                      ]}
                      pagination={{ defaultPageSize: 10, size: 'small', showTotal: (t) => `共 ${t} 条`, showSizeChanger: true, pageSizeOptions: ['10', '20', '50', '100', '200'] }}
                      size="small"
                      rowKey="name"
                    />
                  </Card>
                )}
              </>
            ) : (
              <div style={{ textAlign: 'center', padding: '80px 0' }}>
                <EyeOutlined style={{ fontSize: 48, color: '#d9d9d9', marginBottom: 16 }} />
                <div><Text type="secondary">请从左侧选择数据表以预览数据</Text></div>
              </div>
            )}
          </Content>
        </Layout>
      </Modal>

      {/* ===== SQL 操作弹窗（每个数据源独立） ===== */}
      <Modal
        title={
          <Space>
            <ConsoleSqlOutlined />
            <span>SQL 操作</span>
            {sqlDsName && <Tag color="blue">{sqlDsName}</Tag>}
            {sqlCurrent.permLoaded && !sqlCurrent.canWrite && sqlCurrent.isJdbc && (
              <Tag color="orange">只读权限，仅 SELECT</Tag>
            )}
            {!sqlCurrent.isJdbc && sqlDsName && (
              <Tag color="orange">仅 JDBC 数据源支持</Tag>
            )}
          </Space>
        }
        open={sqlOpen}
        onCancel={handleCloseSql}
        width={1000}
        style={{ top: 40 }}
        footer={
          <Space>
            <Text type="secondary" style={{ fontSize: 12 }}>Ctrl+Enter 执行</Text>
            <Button
              size="small"
              icon={<ClearOutlined />}
              onClick={() => sqlDsId && clearFor(sqlDsId)}
              disabled={!sqlDsId || (!sqlCurrent.sql && !sqlCurrent.result)}
            >
              清空
            </Button>
            <Button
              size="small"
              type="primary"
              icon={<PlayCircleOutlined />}
              loading={sqlCurrent.loading}
              onClick={() => sqlDsId && runFor(sqlDsId)}
              disabled={!sqlCurrent.isJdbc}
            >
              执行
            </Button>
          </Space>
        }
      >
        <TextArea
          value={sqlCurrent.sql}
          onChange={e => sqlDsId && setSqlTexts(prev => ({ ...prev, [sqlDsId]: e.target.value }))}
          onKeyDown={e => {
            if ((e.ctrlKey || e.metaKey) && e.key === 'Enter') {
              e.preventDefault();
              sqlDsId && runFor(sqlDsId);
            }
          }}
          placeholder={sqlCurrent.permLoaded && !sqlCurrent.canWrite
            ? '当前仅有只读权限，仅支持 SELECT 查询，例如：\nSELECT * FROM 表名 LIMIT 100;'
            : '在此粘贴 SQL 语句，支持 DML 增改删查与 DDL 结构变更，例如：\nSELECT * FROM 表名 LIMIT 100;\nINSERT INTO 表名 (列1, 列2) VALUES (值1, 值2);\nUPDATE 表名 SET 列 = 值 WHERE 条件;\nDELETE FROM 表名 WHERE 条件;\nALTER TABLE 表名 ADD COLUMN 新列 类型;\nCREATE TABLE 新表 (...);\nDROP TABLE 表名;'}
          autoSize={{ minRows: 4, maxRows: 12 }}
          style={{ fontFamily: 'monospace', fontSize: 13, marginBottom: 12 }}
          disabled={!sqlCurrent.isJdbc}
        />

        {/* 结果框 */}
        {sqlCurrent.error ? (
          <div style={{ padding: 16, borderRadius: 4, background: '#fff1f0', border: '1px solid #ffccc7' }}>
            <Text type="danger">{sqlCurrent.error}</Text>
          </div>
        ) : sqlCurrent.result && sqlCurrent.result.kind === 'DDL' ? (
          <div style={{ padding: 16, borderRadius: 4, background: '#f6ffed', border: '1px solid #b7eb8f' }}>
            <Space>
              <CheckCircleOutlined style={{ color: '#52c41a' }} />
              <Text strong>执行成功，表结构已变更</Text>
            </Space>
          </div>
        ) : sqlCurrent.result && sqlCurrent.result.affectedRows != null ? (
          <div style={{ padding: 16, borderRadius: 4, background: '#f6ffed', border: '1px solid #b7eb8f' }}>
            <Space>
              <CheckCircleOutlined style={{ color: '#52c41a' }} />
              <Text strong>执行成功，影响 {sqlCurrent.result.affectedRows} 行</Text>
            </Space>
          </div>
        ) : sqlCurrent.result ? (
          <>
            <div style={{ marginBottom: 12 }}>
              <Space>
                <Text strong>{sqlCurrent.result.total != null ? `共 ${sqlCurrent.result.total} 行` : '共 ? 行'}</Text>
                <Text type="secondary" style={{ fontSize: 12 }}>{(sqlCurrent.result.columns || []).length} 列</Text>
              </Space>
            </div>
            {(sqlCurrent.result.rows || []).length ? (
              <Table
                dataSource={sqlCurrent.result.rows}
                loading={sqlCurrent.loading}
                columns={(sqlCurrent.result.columns || []).map((col, idx) => ({
                  title: col,
                  dataIndex: col,
                  key: `${col}_${idx}`,
                  render: (v: any) => formatCell(v),
                  ellipsis: true,
                }))}
                rowKey={(_r: any, idx?: number) => String(idx)}
                pagination={{
                  current: sqlPage,
                  pageSize: sqlPageSize,
                  total: sqlTotal,
                  showSizeChanger: true,
                  showTotal: (t) => sqlCurrent.result?.total != null ? `共 ${t} 行` : '共 ? 行',
                  onChange: (page, size) => {
                    const dsId = sqlDsId;
                    const sql = dsId ? (sqlTexts[dsId] || '').trim() : '';
                    setSqlPage(page);
                    if (size !== sqlPageSize) setSqlPageSize(size);
                    if (dsId && sql) runSqlFor(dsId, sql, page - 1, size);
                  },
                }}
                size="small"
                scroll={{ x: 'max-content' }}
              />
            ) : (
              <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="查询无结果" />
            )}
          </>
        ) : (
          <div style={{ textAlign: 'center', padding: 16 }}>
            <Text type="secondary">执行结果将在此展示</Text>
          </div>
        )}
      </Modal>

      {/* ===== 导入数据 Modal（文件类型数据源） ===== */}
      <ImportDataModal
        open={importModalOpen}
        datasourceId={browseDataSourceId || ''}
        onClose={() => setImportModalOpen(false)}
        onSuccess={handleImportSuccess}
      />

      {/* ===== 数据加载记录（导入历史） ===== */}
      <ImportHistoryModal
        open={historyModalOpen}
        datasourceId={historyDatasourceId || undefined}
        datasourceName={historyDatasourceName}
        onClose={() => setHistoryModalOpen(false)}
      />
    </div>
  );
};

export default DataSourcePage;
