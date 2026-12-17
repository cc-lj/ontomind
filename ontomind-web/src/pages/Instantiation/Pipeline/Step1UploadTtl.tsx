import React, { useState, useEffect, useCallback, useRef } from 'react';
import {
  Table, Button, Empty, Spin, Alert, Typography, message, Space,
  Card, Tag, Modal, Input, Collapse, Radio, InputNumber, Select, Switch,
} from 'antd';
import {
  ArrowRightOutlined, CodeOutlined,
  ExportOutlined, CopyOutlined,
  UploadOutlined, ReloadOutlined,
} from '@ant-design/icons';
import { listDataSourceTablesPaged, listDataSourceTableKeys, getPipelineTask, updatePipelineTask, fetchOntologyTtlForPipeline, uploadPipelineTtl, mergePipelineTtl, getTtlInfo } from '@/api/instantiation';
import type { TtlInputStatus } from '@/api/instantiation';
import { getTableSchema } from '@/api/datasource';
import { getOntology, getTtlContent } from '@/api/ontology';
import type { Ontology } from '@/types';
import { normalizePipelineMode, DB_REQUIRED_MODES } from '@/types/instantiation';
import { copyToClipboard } from '@/utils/clipboard';
import type {
  PipelineTask, PipelineTableInfo, PipelineColumnInfo, PipelineMode,
  ExtractMode, IncrementalMode, TimeRangeMode, TimeFilterConfig, PerTableExtractRule,
} from '@/types/instantiation';

const { Text, Paragraph } = Typography;
const { Option } = Select;

/** 把后端轻量表摘要映射为 PipelineTableInfo（不含列，列在展开时懒加载） */
function toTableInfo(t: any): PipelineTableInfo {
  const primaryKey: string[] = Array.isArray(t.primaryKey) ? t.primaryKey : [];
  return {
    name: t.tableName || t.name,
    tableKey: t.tableKey || t.tableName || t.name,
    datasourceId: t.datasourceId || '',
    datasourceName: t.datasourceName || '',
    dbType: t.dbType || '',
    schema: t.schema || '',
    columnCount: typeof t.columnCount === 'number' ? t.columnCount : undefined,
    primaryKey,
    columns: [],
    foreignKeys: (t.foreignKeys || []).map((fk: any) => ({
      constrainedColumn: fk.column || fk.constrainedColumn || fk.constrained_column || '',
      referencedTable: fk.targetTable || fk.referencedTable || fk.referenced_table || '',
      referencedColumn: fk.targetColumn || fk.referencedColumn || fk.referenced_column || '',
    })),
  };
}

/** 把单表结构（getTableSchema 返回）映射为 PipelineColumnInfo 列表 */
function toColumns(schema: any): PipelineColumnInfo[] {
  const pkSet: Set<string> = new Set(Array.isArray(schema?.primaryKey) ? schema.primaryKey : []);
  return (schema?.columns || []).map((c: any) => ({
    name: c.name,
    type: c.type || '',
    nullable: c.nullable !== false,
    primaryKey: pkSet.has(c.name),
    comment: c.comment || '',
  }));
}

interface Step1Props {
  taskId: string;
  onStepComplete: () => void;
  onBack: () => void;
}

const Step1UploadTtl: React.FC<Step1Props> = ({ taskId, onStepComplete }) => {
  const [task, setTask] = useState<PipelineTask | null>(null);
  const [ontology, setOntology] = useState<Ontology | null>(null);
  const [tables, setTables] = useState<PipelineTableInfo[]>([]);
  const [selectedTables, setSelectedTables] = useState<string[]>([]);
  const [total, setTotal] = useState(0);
  const [pagination, setPagination] = useState({ current: 1, pageSize: 20 });
  const [keyword, setKeyword] = useState('');
  const [selectAll, setSelectAll] = useState(false);
  const [columnsCache, setColumnsCache] = useState<Record<string, PipelineColumnInfo[]>>({});
  const [columnsLoading, setColumnsLoading] = useState<Record<string, boolean>>({});
  const dsIdsRef = useRef<string[]>([]);
  const [loading, setLoading] = useState(false);
  const [tableLoading, setTableLoading] = useState(false);
  const [saving, setSaving] = useState(false);

  // TTL 预览
  const [ttlModalVisible, setTtlModalVisible] = useState(false);
  const [ttlContent, setTtlContent] = useState('');
  const [ttlLoading, setTtlLoading] = useState(false);

  // TTL 文件上传（仅 ttl_only 模式）
  const [uploadedFileName, setUploadedFileName] = useState<string | null>(null);
  const [uploading, setUploading] = useState(false);
  // 实例输入来源（后端 ttl-info 返回，与合并校验同一判定）
  const [ttlInput, setTtlInput] = useState<TtlInputStatus | null>(null);

  // 数据抽取规则（数据库模式）
  const [extractMode, setExtractMode] = useState<ExtractMode>('full');
  const [incrementalMode, setIncrementalMode] = useState<IncrementalMode>('timeRange');
  const [timeRangeMode, setTimeRangeMode] = useState<TimeRangeMode>('sinceLastRun');
  const [timeRangeValue, setTimeRangeValue] = useState(24);
  const [timeRangeUnit, setTimeRangeUnit] = useState('h');
  const [timeColumnPatterns, setTimeColumnPatterns] = useState(
    '(?i).*(updated_at|update_time|modified_at|modify_time|last_modified|gmt_modified|gmt_updated)$'
  );
  const [customSql, setCustomSql] = useState(
    'SELECT * FROM your_table WHERE your_time_column > \'{{.Since}}\''
  );

  // 单表覆盖规则
  const [tableOverrides, setTableOverrides] = useState<Record<string, PerTableExtractRule>>({});
  const [editingTable, setEditingTable] = useState<string | null>(null);

  const TIME_COLUMN_LIKE_TYPES = new Set(['date', 'datetime', 'timestamp', 'timestamptz', 'time']);

  /** 从表的列 schema 中按类型+命名模式自动检测时间列，返回排序后的列名列表 */
  const detectTimeColumns = (columns: PipelineColumnInfo[]): string[] => {
    const dateCols = columns.filter(c => TIME_COLUMN_LIKE_TYPES.has(c.type.toLowerCase()));
    const patterns = [/updated?_at$|updated?_time$|modified_at$|modify_time$/i, /gmt_modified$|gmt_updated$/i, /created?_at$|created?_time$/i, /gmt_create$/i, /.*time$/i, /.*date$/i];
    const scored = dateCols.map(c => {
      let score = 0;
      patterns.forEach((p, i) => { if (p.test(c.name)) score = Math.max(score, patterns.length - i); });
      return { name: c.name, score };
    });
    scored.sort((a, b) => b.score - a.score);
    return scored.map(s => s.name);
  };

  /** 根据表名和检测到的时间列生成可执行的 SQL 模板 */
  const generateCustomSqlForTable = (tableName: string, timeCols: string[]): string => {
    const col = timeCols.length > 0 ? timeCols[0] : 'your_time_column';
    return `SELECT * FROM ${tableName} WHERE ${col} > '{{.Since}}'`;
  };

  const loadTables = useCallback(async (page: number, pageSize: number, kw: string) => {
    const ids = dsIdsRef.current;
    if (ids.length === 0) {
      setTables([]);
      setTotal(0);
      return;
    }
    setTableLoading(true);
    try {
      const res = await listDataSourceTablesPaged(ids, {
        keyword: kw?.trim() || undefined,
        page: page - 1,
        size: pageSize,
      });
      setTables((res?.tables || []).map(toTableInfo));
      setTotal(res?.total || 0);
    } catch {
      message.error('加载表列表失败');
    }
    setTableLoading(false);
  }, []);

  /** 重新读取 Step1 输入来源状态：刷新页面/上传后都以服务端为准，不只依赖本页内存里的文件名 */
  const refreshTtlInput = useCallback(async () => {
    try {
      const info = await getTtlInfo(taskId);
      setTtlInput(info?.ttlInput || null);
    } catch {
      // 读取失败不阻塞页面，点击下一步时由合并接口给出最终判定
      setTtlInput(null);
    }
  }, [taskId]);

  const fetchData = useCallback(async () => {
    setLoading(true);
    try {
      const taskData = await getPipelineTask(taskId);
      setTask(taskData);

      if (normalizePipelineMode(taskData.mode) === 'ttl_only') {
        refreshTtlInput();
      }

      if (taskData.ontologyId) {
        const ontoDetail = await getOntology(taskData.ontologyId);
        setOntology(ontoDetail);
      }

      // 加载时间过滤配置
      if (taskData.timeFilterConfig) {
        const tfc: TimeFilterConfig = typeof taskData.timeFilterConfig === 'string'
          ? JSON.parse(taskData.timeFilterConfig)
          : taskData.timeFilterConfig;
        setExtractMode(tfc.extractMode || 'full');
        if (tfc.extractMode === 'incremental') {
          setIncrementalMode(tfc.incrementalMode || 'timeRange');
          setTimeRangeMode(tfc.timeRange?.mode || 'sinceLastRun');
          const val = tfc.timeRange?.value || '24h';
          const match = val.match(/^(\d+)(h|m|d)$/);
          if (match) {
            setTimeRangeValue(parseInt(match[1], 10));
            setTimeRangeUnit(match[2]);
          }
          if (tfc.columnDetection?.patterns?.length) {
            setTimeColumnPatterns(tfc.columnDetection.patterns.join(';'));
          }
          if (tfc.customSql) {
            setCustomSql(tfc.customSql);
          }
        }
        setTableOverrides((tfc.tableOverrides || {}) as Record<string, PerTableExtractRule>);
      }

      const dsIds: string[] = taskData.datasourceIds?.length
        ? taskData.datasourceIds
        : (taskData.datasourceId ? [taskData.datasourceId] : []);
      dsIdsRef.current = dsIds;

      if (dsIds.length > 0) {
        // 选中状态：任务已保存显式列表则沿用；否则默认全选
        if (taskData.selectedTables && taskData.selectedTables.length > 0) {
          setSelectedTables(taskData.selectedTables);
          setSelectAll(false);
        } else {
          setSelectedTables([]);
          setSelectAll(true);
        }
        await loadTables(1, pagination.pageSize, keyword);
      }
    } catch {
      message.error('获取任务数据失败');
    }
    setLoading(false);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [taskId, loadTables]);

  useEffect(() => {
    fetchData();
  }, [fetchData]);

  /** 懒加载单表列结构（展开行时触发），结果缓存到 columnsCache */
  const loadColumns = async (record: PipelineTableInfo) => {
    const key = record.tableKey || record.name;
    if (columnsCache[key] || columnsLoading[key]) return;
    setColumnsLoading(prev => ({ ...prev, [key]: true }));
    try {
      const schema = await getTableSchema(record.datasourceId || '', record.name, record.schema);
      setColumnsCache(prev => ({ ...prev, [key]: toColumns(schema) }));
    } catch {
      setColumnsCache(prev => ({ ...prev, [key]: [] }));
    } finally {
      setColumnsLoading(prev => ({ ...prev, [key]: false }));
    }
  };

  const handleSelectAll = () => {
    setSelectAll(true);
    setSelectedTables([]);
  };

  const handleDeselectAll = () => {
    setSelectAll(false);
    setSelectedTables([]);
  };

  /** 从「全选」状态取消勾选单行时：拉全量 keys 转显式列表（排除该行） */
  const handleDeselectAllExcept = async (excludeKey: string) => {
    try {
      const keys = await listDataSourceTableKeys(dsIdsRef.current);
      setSelectAll(false);
      setSelectedTables(keys.filter(k => k !== excludeKey));
    } catch {
      message.error('获取全部表键失败');
    }
  };

  /** 手动刷新最新配置（从后端重新拉取任务和本体信息） */
  const handleRefreshConfig = async () => {
    await fetchData();
    message.success('配置已刷新');
  };

  const handleTtlFileUpload = async (file: File) => {
    if (!file.name.endsWith('.ttl')) {
      message.warning('请选择 .ttl 格式的文件');
      return;
    }
    // Step4 有手工修改时，上传并合并会以新文件为准，先确认避免静默覆盖
    if (ttlInput?.ttlEdited) {
      const confirmed = await new Promise<boolean>((resolve) => {
        Modal.confirm({
          title: '上传将覆盖 Step4 的修改',
          content: '当前 TTL 在 Step4 有手工修改，上传新文件并合并后会以新文件为准。是否继续？',
          okText: '继续上传',
          cancelText: '取消',
          onOk: () => resolve(true),
          onCancel: () => resolve(false),
        });
      });
      if (!confirmed) return;
    }
    setUploading(true);
    let uploaded = false;
    try {
      const content = await file.text();
      // ttl_only 模式：用户上传的 TTL 保存为 uploaded.ttl，与本体 TTL (original.ttl) 区分
      await uploadPipelineTtl(taskId, content, 'uploaded.ttl');
      uploaded = true;
      setUploadedFileName(file.name);
      // 上传即与关联的本体模型合并，避免出现“已上传但未合并”的中间态
      // （不点“下一步”直接去预览/执行时也能读到合并结果）
      if (task?.ontologyId) {
        await fetchOntologyTtlForPipeline(taskId, task.ontologyId);
        await mergePipelineTtl(taskId);
        message.success(`TTL 文件 "${file.name}" 已上传并合并`);
      } else {
        message.success(`TTL 文件 "${file.name}" 已上传`);
      }
    } catch (e: any) {
      // 拦截器已展示后端具体原因；本地读取失败才需要兜底提示。
      // 上传成功但自动合并失败时保留 uploaded_ttl，刷新状态后用户可点“下一步”重试。
      if (!e?.response) message.error('TTL 文件上传失败');
    } finally {
      if (uploaded) await refreshTtlInput();
      setUploading(false);
    }
  };

  const handlePreviewTtl = async () => {
    if (!task?.ontologyId) return;
    setTtlContent('');
    setTtlModalVisible(true);
    setTtlLoading(true);
    try {
      const content = await getTtlContent(task.ontologyId);
      setTtlContent(content || '暂无 TTL 内容');
    } catch {
      setTtlContent('加载 TTL 内容失败');
    } finally {
      setTtlLoading(false);
    }
  };

  const handleExportTtl = () => {
    if (!ontology?.id) return;
    // 直接走浏览器原生下载，与非结构化数据管理页面文件下载保持一致
    const a = document.createElement('a');
    a.href = `/ontomind/api/v1/ontologies/${ontology.id}/export`;
    a.download = `${ontology.name || 'ontology'}.ttl`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    message.success('TTL 文件开始下载');
  };

  const handleNext = async () => {
    const m0 = normalizePipelineMode(task?.mode);
    // 仅 TTL 模式的数据源就是关联的本体模型 TTL，正常情况下不会走到这里；
    // 只有任务确实没有关联任何 TTL 时才提前提示。
    if (m0 === 'ttl_only' && ttlInput && !ttlInput.ready && !uploadedFileName) {
      message.warning(ttlInput.reason || '任务尚未关联 TTL，请重新选择本体模型或上传 TTL');
      return;
    }
    setSaving(true);
    try {
      const m = normalizePipelineMode(task?.mode);
      if (DB_REQUIRED_MODES.includes(m)) {
        const timeFilterConfig: TimeFilterConfig = {
          extractMode,
          incrementalMode,
          timeRange: {
            mode: timeRangeMode,
            value: `${timeRangeValue}${timeRangeUnit}`,
          },
          columnDetection: {
            mode: 'regex',
            patterns: timeColumnPatterns.split(';').map(s => s.trim()).filter(Boolean),
            fallbackColumns: ['updated_at', 'update_time', 'modified_at', 'modify_time'],
          },
          customSql,
          tableFilter: { includeAll: true, specificTables: [] },
          tableOverrides: Object.keys(tableOverrides).length > 0 ? tableOverrides : undefined,
        };
        await updatePipelineTask(taskId, { selectedTables, timeFilterConfig });
        // db_ttl / db_only 模式需要上传本体TTL到Agent，供后续IRI修正和实例生成使用
        if ((m === 'db_ttl' || m === 'db_only') && task?.ontologyId) {
          await fetchOntologyTtlForPipeline(taskId, task.ontologyId);
        }
      } else if (m === 'ttl_only') {
        // ttl_only 模式：获取本体 TTL
        if (task?.ontologyId) {
          await fetchOntologyTtlForPipeline(taskId, task.ontologyId);
        }
        // 合并TTL：同时存在两个文件时去重合并，只有单个文件时复制到 merged.ttl
        // merged.ttl 是后续步骤（预览/加载）优先读取的规范文件
        if (uploadedFileName || task?.ontologyId) {
          await mergePipelineTtl(taskId);
        }
      }
      message.success('配置已保存');
      onStepComplete();
    } catch {
      // 全局响应拦截器已展示后端给出的具体原因（如 TTL 语法错误、任务正忙），不再重复弹「保存失败」
    }
    setSaving(false);
  };

  const tableColumns = [
    {
      title: '表名',
      dataIndex: 'name',
      key: 'name',
      render: (name: string, record: PipelineTableInfo) => (
        <Text strong>{record.schema ? `${record.schema}.${name}` : name}</Text>
      ),
    },
    {
      title: '数据源',
      key: 'datasourceName',
      width: 160,
      render: (_: any, record: PipelineTableInfo) => (
        record.datasourceName ? (
          <Tag color="geekblue">{record.datasourceName}</Tag>
        ) : '-'
      ),
    },
    {
      title: '列数',
      key: 'columnCount',
      width: 80,
      render: (_: any, record: PipelineTableInfo) => record.columnCount ?? '-',
    },
    {
      title: '主键',
      key: 'primaryKey',
      width: 140,
      render: (_: any, record: PipelineTableInfo) =>
        record.primaryKey?.length
          ? record.primaryKey.map(name => <Tag key={name} color="blue">{name}</Tag>)
          : '-',
    },
    {
      title: '外键',
      key: 'foreignKeys',
      width: 180,
      render: (_: any, record: PipelineTableInfo) => {
        if (!record.foreignKeys?.length) return '-';
        return record.foreignKeys.map((fk, i) => (
          <Tag key={i} color="orange">{fk.constrainedColumn} → {fk.referencedTable}.{fk.referencedColumn}</Tag>
        ));
      },
    },
  ];

  const expandedRowRender = (record: PipelineTableInfo) => {
    const key = record.tableKey || record.name;
    const override = tableOverrides[key];
    const hasOverride = !!override;
    const cols = columnsCache[key] || [];
    const loadingCols = !!columnsLoading[key];
    const timeCols = detectTimeColumns(cols);

    const handleOverrideToggle = (enable: boolean) => {
      if (enable) {
        const detectedSql = generateCustomSqlForTable(record.name, timeCols);
        setTableOverrides(prev => ({
          ...prev,
          [key]: {
            extractMode,
            incrementalMode,
            timeRange: { mode: timeRangeMode, value: `${timeRangeValue}${timeRangeUnit}` },
            customSql: detectedSql,
          },
        }));
        setEditingTable(key);
      } else {
        setTableOverrides(prev => {
          const next = { ...prev };
          delete next[key];
          return next;
        });
      }
    };

    const updateOverride = (field: string, value: any) => {
      setTableOverrides(prev => ({
        ...prev,
        [key]: { ...prev[key], [field]: value },
      }));
    };

    const overrideExtractMode = override?.extractMode || extractMode;
    const overrideIncrementalMode = override?.incrementalMode || incrementalMode;
    const overrideCustomSql = override?.customSql || customSql;

    return (
      <Space direction="vertical" size={12} style={{ width: '100%' }}>
        <Table
          dataSource={cols}
          loading={loadingCols}
          rowKey="name"
          pagination={false}
          size="small"
          columns={[
            { title: '列名', dataIndex: 'name', key: 'name', width: 180 },
            { title: '类型', dataIndex: 'type', key: 'type', width: 120 },
            {
              title: '主键', dataIndex: 'primaryKey', key: 'primaryKey', width: 70,
              render: (v: boolean) => v ? <Tag color="blue">PK</Tag> : '',
            },
            {
              title: '可空', dataIndex: 'nullable', key: 'nullable', width: 70,
              render: (v: boolean) => v ? '是' : '否',
            },
            { title: '注释', dataIndex: 'comment', key: 'comment', ellipsis: true },
          ]}
        />

        <div style={{ padding: '8px 12px', background: '#fafafa', borderRadius: 6, border: '1px solid #f0f0f0' }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: hasOverride ? 8 : 0 }}>
            <Space>
              <Text strong style={{ fontSize: 12 }}>数据抽取规则</Text>
              {hasOverride ? (
                <Tag color="orange" style={{ fontSize: 10 }}>已覆盖</Tag>
              ) : (
                <Tag color="default" style={{ fontSize: 10 }}>使用全局默认</Tag>
              )}
            </Space>
            <Switch
              size="small"
              checked={hasOverride}
              onChange={handleOverrideToggle}
              checkedChildren="覆盖"
              unCheckedChildren="默认"
            />
          </div>

          {hasOverride && (
            <Space direction="vertical" size={8} style={{ width: '100%', marginTop: 8 }}>
              <div>
                <div style={{ marginBottom: 4, fontWeight: 500, fontSize: 12 }}>抽取模式：</div>
                <Radio.Group
                  value={overrideExtractMode}
                  onChange={(e) => updateOverride('extractMode', e.target.value)}
                  size="small"
                >
                  <Radio value="full">
                    <Text style={{ fontSize: 12 }}>全量抽取</Text>
                  </Radio>
                  <Radio value="incremental">
                    <Text style={{ fontSize: 12 }}>增量抽取</Text>
                  </Radio>
                </Radio.Group>
              </div>

              {overrideExtractMode === 'incremental' && (
                <>
                  <div>
                    <div style={{ marginBottom: 4, fontWeight: 500, fontSize: 12 }}>增量方式：</div>
                    <Radio.Group
                      value={overrideIncrementalMode}
                      onChange={(e) => updateOverride('incrementalMode', e.target.value)}
                      size="small"
                    >
                      <Radio value="timeRange">
                        <Text style={{ fontSize: 12 }}>按时间列过滤</Text>
                      </Radio>
                      <Radio value="customSql">
                        <Text style={{ fontSize: 12 }}>自定义SQL</Text>
                      </Radio>
                    </Radio.Group>
                  </div>

                  {overrideIncrementalMode === 'timeRange' && (
                    <div style={{ fontSize: 11, color: '#52c41a', background: '#f6ffed', padding: '4px 8px', borderRadius: 4 }}>
                      检测到时间列: {timeCols.length > 0 ? timeCols.slice(0, 5).join(', ') : '无 — 将回退到全局正则匹配'}
                    </div>
                  )}

                  {overrideIncrementalMode === 'customSql' && (
                    <div>
                      <div style={{ marginBottom: 4, fontWeight: 500, fontSize: 12 }}>
                        自定义SQL：
                        <Tag color="orange" style={{ marginLeft: 6, fontSize: 10 }}>{'{{.Since}}'}</Tag>
                      </div>
                      <Input.TextArea
                        value={overrideCustomSql}
                        onChange={(e) => updateOverride('customSql', e.target.value)}
                        rows={3}
                        style={{ fontFamily: 'monospace', fontSize: 11 }}
                      />
                      {timeCols.length > 0 && (
                        <div style={{ marginTop: 4 }}>
                          <Text type="secondary" style={{ fontSize: 11 }}>自动填充示例: </Text>
                          <Text code style={{ fontSize: 11 }}>
                            {generateCustomSqlForTable(record.name, timeCols)}
                          </Text>
                          <Button
                            type="link"
                            size="small"
                            style={{ fontSize: 11, padding: 0 }}
                            onClick={() => updateOverride('customSql', generateCustomSqlForTable(record.name, timeCols))}
                          >
                            点击使用
                          </Button>
                        </div>
                      )}
                    </div>
                  )}
                </>
              )}

              <Button
                type="link"
                size="small"
                danger
                onClick={() => handleOverrideToggle(false)}
                style={{ padding: 0, fontSize: 11 }}
              >
                重置为全局默认
              </Button>
            </Space>
          )}
        </div>
      </Space>
    );
  };

  const hasTtlPath = !!ontology?.ttlPath;
  // TTL 物理文件名是 <ontologyId>.ttl（UUID），展示层用本体名称代替，避免显示 UUID
  const ttlFileName = ontology?.name
    ? `${ontology.name}.ttl`
    : (ontology?.ttlPath
        ? ontology.ttlPath.replace(/\\/g, '/').split('/').pop()
        : '');

  return (
    <Spin spinning={loading}>
      <Alert
        message={
          task
            ? `第一步：确认本体与数据源 — ${task.tenantName || task.tenantId || '默认租户'} / ${task.instanceName || task.instanceId || '未命名实例'}`
            : '第一步：确认本体与数据源'
        }
        description={(() => {
          const m = normalizePipelineMode(task?.mode);
          const inst = `${task?.instanceName || task?.instanceId || '未命名实例'}`;
          const tenant = `${task?.tenantName || task?.tenantId || '默认租户'}`;
          if (m === 'db_ttl') {
            return `当前为数据库+TTL模式。目标本体实例：${inst}（租户：${tenant}）。确认本体模型和数据库表后，点击"下一步"进入AI映射配置。`;
          }
          if (m === 'db_only') {
            return `当前为数据库模式。目标本体实例：${inst}（租户：${tenant}）。确认本体模型和数据库表后，点击"下一步"进入AI映射配置，随后直接加载到Jena。`;
          }
          return `当前为仅TTL模式。目标本体实例：${inst}（租户：${tenant}）。将直接使用作业关联的本体模型 TTL；若模型不含实例个体，加载后实例数为 0，可上传补充 TTL 追加实例数据。`;
        })()}
        type="info"
        showIcon
        style={{ marginBottom: 16 }}
      />

      {/* 本体信息 */}
      <Card
        title={normalizePipelineMode(task?.mode) === 'db_only' ? '本体模型' : '本体模型 (TTL)'}
        size="small"
        style={{ marginBottom: 16 }}
        extra={
          <Space>
            <Button size="small" icon={<ReloadOutlined />} onClick={handleRefreshConfig}>刷新配置</Button>
            {normalizePipelineMode(task?.mode) !== 'db_only' && (
              <>
              {task?.mode === 'ttl_only' && (
                <>
                  <input
                    type="file"
                    accept=".ttl"
                    style={{ display: 'none' }}
                    id="ttl-file-upload"
                    onChange={(e) => {
                      const file = e.target.files?.[0];
                      if (file) handleTtlFileUpload(file);
                      e.target.value = '';
                    }}
                  />
                  <Button
                    size="small"
                    icon={<UploadOutlined />}
                    loading={uploading}
                    onClick={() => document.getElementById('ttl-file-upload')?.click()}
                  >
                    {uploadedFileName
                      ? `已上传: ${uploadedFileName}`
                      : (ttlInput?.hasUploadedInstanceTtl ? '重新上传TTL' : '上传补充TTL（可选）')}
                  </Button>
                </>
              )}
              {hasTtlPath && (
                <>
                  <Button size="small" icon={<CodeOutlined />} onClick={handlePreviewTtl}>预览模型TTL</Button>
                  <Button size="small" icon={<ExportOutlined />} onClick={handleExportTtl}>导出模型TTL</Button>
                </>
              )}
              </>
            )}
          </Space>
        }
      >
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <div>
            <div>
              <Text strong style={{ fontSize: 14 }}>
                {ontology?.name || '加载中...'}
                {ontology?.versionName ? (
                  <Text type="secondary" style={{ fontSize: 12, marginLeft: 6 }}>
                    ({ontology.versionName})
                  </Text>
                ) : null}
              </Text>
            </div>
            {normalizePipelineMode(task?.mode) === 'db_only' ? (
              ontology?.description ? (
                <Paragraph type="secondary" style={{ margin: '8px 0 0', fontSize: 12 }} ellipsis={{ rows: 2 }}>
                  {ontology.description}
                </Paragraph>
              ) : null
            ) : (
              <>
                {hasTtlPath ? (
                  <Text code style={{ fontSize: 12 }}>TTL: {ttlFileName}</Text>
                ) : (
                  <Text type="warning" style={{ fontSize: 12 }}>
                    暂未生成 TTL 文件
                  </Text>
                )}
                {ontology?.description && (
                  <Paragraph type="secondary" style={{ margin: '8px 0 0', fontSize: 12 }} ellipsis={{ rows: 2 }}>
                    {ontology.description}
                  </Paragraph>
                )}
              </>
            )}
          </div>
        </div>

        {ttlInput && normalizePipelineMode(task?.mode) === 'ttl_only' && (
          <Alert
            style={{ marginTop: 12 }}
            type={
              ttlInput.hasInstanceData
                ? 'success'
                : (!ttlInput.ready
                    ? 'error'
                    : (ttlInput.source === 'ontology' && !ttlInput.hasOntologyModel ? 'info' : 'warning'))
            }
            showIcon
            message={(() => {
              if (ttlInput.source === 'uploaded') {
                return ttlInput.hasInstanceData ? '已上传补充 TTL' : '上传的 TTL 不含实例个体';
              }
              if (ttlInput.source === 'saved') return '已检测到已保存/修改过的 TTL';
              if (ttlInput.source === 'ontology') return '将直接使用作业关联的本体模型 TTL';
              return '任务尚未关联 TTL';
            })()}
            description={(() => {
              if (ttlInput.source === 'uploaded') {
                return ttlInput.hasInstanceData
                  ? '点击"下一步"将与本体模型合并后进入 TTL 预览。'
                  : (ttlInput.reason || '加载后实例数为 0。');
              }
              if (ttlInput.source === 'saved') {
                if (ttlInput.ttlEdited) {
                  return ttlInput.hasInstanceData
                    ? '将使用 Step4 修改后的 TTL；上传新文件会覆盖这些修改。'
                    : '将使用 Step4 修改后的 TTL（不含实例个体，加载后实例数为 0）；上传新文件会覆盖这些修改。';
                }
                return ttlInput.hasInstanceData
                  ? '可直接点击"下一步"，无需重新上传。'
                  : '将沿用已保存的 TTL（不含实例个体），加载后实例数为 0。';
              }
              if (ttlInput.source === 'ontology') {
                return ttlInput.hasInstanceData
                  ? '该 TTL 内嵌实例个体，点击"下一步"进入 TTL 预览。'
                  : (ttlInput.reason || '该 TTL 只包含类/属性，加载后实例数为 0。');
              }
              return ttlInput.reason || '请重新选择本体模型，或上传 TTL。';
            })()}
          />
        )}

      </Card>

      {/* 数据抽取规则（数据库模式）——置顶常驻，翻页时保持可见 */}
      {DB_REQUIRED_MODES.includes(normalizePipelineMode(task?.mode)) && (
        <Collapse
          size="small"
          style={{ marginBottom: 16, position: 'sticky', top: 0, zIndex: 10, background: '#fff' }}
          items={[{
            key: 'extractRule',
            label: <span style={{ fontSize: 13 }}>数据抽取规则</span>,
            children: (
              <Space direction="vertical" size={12} style={{ width: '100%' }}>
                <div>
                  <div style={{ marginBottom: 4, fontWeight: 500 }}>抽取模式：</div>
                  <Radio.Group
                    value={extractMode}
                    onChange={(e) => setExtractMode(e.target.value)}
                    size="small"
                  >
                    <Radio value="full">
                      全量抽取
                      <Tag color="default" style={{ marginLeft: 4, fontSize: 10 }}>每次拉取全部数据</Tag>
                    </Radio>
                    <Radio value="incremental">
                      增量抽取
                      <Tag color="blue" style={{ marginLeft: 4, fontSize: 10 }}>仅拉取变更数据</Tag>
                    </Radio>
                  </Radio.Group>
                </div>

                {extractMode === 'incremental' && (
                  <>
                    <div>
                      <div style={{ marginBottom: 4, fontWeight: 500 }}>增量方式：</div>
                      <Radio.Group
                        value={incrementalMode}
                        onChange={(e) => setIncrementalMode(e.target.value)}
                        size="small"
                      >
                        <Radio value="timeRange">按时间列过滤</Radio>
                        <Radio value="customSql">自定义SQL</Radio>
                      </Radio.Group>
                      <div style={{ fontSize: 11, color: '#999', marginTop: 4 }}>
                        {incrementalMode === 'timeRange'
                          ? '自动识别表中的时间列并生成SQL过滤条件'
                          : '适用于表中无时间列的场景，直接编写真实SQL（{{.Since}} 会被替换为时间值）'}
                      </div>
                    </div>

                    {incrementalMode === 'timeRange' && (
                      <>
                        <div>
                          <div style={{ marginBottom: 4, fontWeight: 500 }}>时间范围模式：</div>
                          <Radio.Group value={timeRangeMode} onChange={(e) => setTimeRangeMode(e.target.value)} size="small">
                            <Radio value="sinceLastRun">自上次执行以来</Radio>
                            <Radio value="relative">相对时间窗口</Radio>
                          </Radio.Group>
                        </div>

                        {timeRangeMode === 'relative' && (
                          <div>
                            <div style={{ marginBottom: 4, fontWeight: 500 }}>时间窗口：</div>
                            <Space>
                              <InputNumber
                                min={1} max={365}
                                value={timeRangeValue}
                                onChange={(v) => setTimeRangeValue(v || 24)}
                                style={{ width: 80 }}
                                size="small"
                              />
                              <Select value={timeRangeUnit} onChange={setTimeRangeUnit} style={{ width: 80 }} size="small">
                                <Option value="m">分钟</Option>
                                <Option value="h">小时</Option>
                                <Option value="d">天</Option>
                              </Select>
                            </Space>
                            <div style={{ fontSize: 11, color: '#999', marginTop: 4 }}>
                              每次执行只抽取最近 {timeRangeValue}
                              {timeRangeUnit === 'h' ? '小时' : timeRangeUnit === 'd' ? '天' : '分钟'} 内更新的数据
                            </div>
                          </div>
                        )}

                        <div>
                          <div style={{ marginBottom: 4, fontWeight: 500 }}>
                            时间列正则匹配：
                            <Tag color="blue" style={{ marginLeft: 8, fontSize: 10 }}>高级</Tag>
                          </div>
                          <Input.TextArea
                            value={timeColumnPatterns}
                            onChange={(e) => setTimeColumnPatterns(e.target.value)}
                            placeholder="每行一个正则，分号分隔"
                            rows={2}
                            style={{ fontFamily: 'monospace', fontSize: 12 }}
                          />
                          <div style={{ fontSize: 11, color: '#999', marginTop: 4 }}>
                            根据正则匹配表中列名；未匹配时回退使用 updated_at 等常见列名
                          </div>
                        </div>
                      </>
                    )}

                    {incrementalMode === 'customSql' && (
                      <div>
                        <div style={{ marginBottom: 4, fontWeight: 500 }}>
                          自定义SQL模板：
                          <Tag color="orange" style={{ marginLeft: 8, fontSize: 10 }}>需包含WHERE过滤</Tag>
                        </div>
                        <Input.TextArea
                          value={customSql}
                          onChange={(e) => setCustomSql(e.target.value)}
                          placeholder={`SELECT * FROM your_table\nWHERE your_time_column > '{{.Since}}'`}
                          rows={4}
                          style={{ fontFamily: 'monospace', fontSize: 12 }}
                        />
                        <div style={{ fontSize: 11, color: '#999', marginTop: 4 }}>
                          <code>{'{{.Since}}'}</code> 会被替换为时间起点的实际值（如 <code>2026-05-08T02:00:00</code>）。
                          直接写入真实表名和列名即可，系统将原样执行（仅允许SELECT语句）
                        </div>
                      </div>
                    )}
                  </>
                )}
              </Space>
            ),
          }]}
        />
      )}

      {/* 数据库表选择（数据库模式 / 数据库+TTL模式） */}
      {DB_REQUIRED_MODES.includes(normalizePipelineMode(task?.mode)) && (
        <>
          <div style={{ marginBottom: 8, display: 'flex', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
            <Text strong style={{ fontSize: 14 }}>数据库表选择</Text>
            <Text type="secondary" style={{ fontSize: 12 }}>
              共 {total} 张表，已选择 {selectAll ? total : selectedTables.length} 张
            </Text>
            <Button type="link" size="small" onClick={handleSelectAll}>全选</Button>
            <Button type="link" size="small" onClick={handleDeselectAll}>取消全选</Button>
            <Input.Search
              placeholder="搜索表名 / Schema"
              allowClear
              value={keyword}
              onChange={(e) => setKeyword(e.target.value)}
              onSearch={(kw) => {
                setPagination(p => ({ ...p, current: 1 }));
                loadTables(1, pagination.pageSize, kw);
              }}
              style={{ width: 260, marginLeft: 'auto' }}
            />
          </div>

          <Table
            columns={tableColumns}
            dataSource={tables}
            rowKey={(r) => r.tableKey || r.name}
            loading={tableLoading}
            size="middle"
            rowSelection={{
              selectedRowKeys: selectAll
                ? tables.map(t => t.tableKey || t.name)
                : selectedTables.filter(k => tables.some(t => (t.tableKey || t.name) === k)),
              onSelectAll: (selected) => {
                if (selected) handleSelectAll();
                else handleDeselectAll();
              },
              onSelect: (record, selected) => {
                const key = record.tableKey || record.name;
                if (selectAll) {
                  handleDeselectAllExcept(key);
                } else {
                  setSelectedTables(prev =>
                    selected ? [...prev, key] : prev.filter(k => k !== key)
                  );
                }
              },
            }}
            pagination={{
              current: pagination.current,
              pageSize: pagination.pageSize,
              total,
              showSizeChanger: true,
              pageSizeOptions: [10, 20, 50, 100],
              showTotal: (t) => `共 ${t} 张表`,
              showQuickJumper: true,
            }}
            onChange={(pg) => {
              const page = pg.current || 1;
              const size = pg.pageSize || pagination.pageSize;
              setPagination({ current: page, pageSize: size });
              loadTables(page, size, keyword);
            }}
            expandable={{
              expandedRowRender,
              rowExpandable: () => true,
              onExpand: (expanded, record) => {
                if (expanded) loadColumns(record);
              },
            }}
            locale={{ emptyText: <Empty description="未发现数据表" /> }}
          />
        </>
      )}

      <div style={{ marginTop: 24, textAlign: 'right' }}>
        <Button
          type="primary"
          onClick={handleNext}
          loading={saving}
          icon={<ArrowRightOutlined />}
        >
          {DB_REQUIRED_MODES.includes(normalizePipelineMode(task?.mode))
            ? '下一步：AI映射配置'
            : '下一步：TTL预览'}
        </Button>
      </div>

      {/* TTL 预览 Modal */}
      <Modal
        open={ttlModalVisible}
        title={`TTL 内容 - ${ttlFileName}`}
        width="80%"
        onCancel={() => { setTtlModalVisible(false); setTtlContent(''); }}
        footer={[
          <Button key="close" onClick={() => { setTtlModalVisible(false); setTtlContent(''); }}>关闭</Button>,
          <Button key="copy" icon={<CopyOutlined />} onClick={() => {
            copyToClipboard(ttlContent);
            message.success('TTL 内容已复制到剪贴板');
          }}>复制</Button>,
        ]}
      >
        {ttlLoading ? (
          <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>
        ) : (
          <pre style={{
            background: '#1e1e1e', color: '#d4d4d4', padding: 16, borderRadius: 8,
            fontSize: 12, lineHeight: 1.6, maxHeight: '60vh', overflow: 'auto',
            fontFamily: 'Consolas, Monaco, "Courier New", monospace',
            whiteSpace: 'pre-wrap', wordBreak: 'break-word',
          }}>
            {ttlContent}
          </pre>
        )}
      </Modal>
    </Spin>
  );
};

export default Step1UploadTtl;
