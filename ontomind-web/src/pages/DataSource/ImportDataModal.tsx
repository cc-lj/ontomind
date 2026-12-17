import { useState, useEffect, useCallback, useMemo, useRef } from 'react';
import {
  Modal, Steps, Select, Button, Table, Tag, Progress, Space,
  InputNumber, Input, message, Descriptions, Alert, Typography, Checkbox,
  Radio, Spin, Divider, TreeSelect, Switch,
} from 'antd';
import {
  FileExcelOutlined, CheckCircleOutlined, ExclamationCircleOutlined,
  LoadingOutlined, TableOutlined, PlusSquareOutlined, ImportOutlined,
  DatabaseOutlined, FolderOutlined, FileOutlined,
} from '@ant-design/icons';
import client from '@/api/client';
import { listAllCompletedFiles } from '@/api/fileUpload';
import type { FileUploadRecord } from '@/api/fileUpload';
import {
  previewImport, startImport, startBatchImport, getImportJob, cancelImport, listExistingTables,
  listSchemas, previewColumnMapping, listImportJobs,
} from '@/api/dataImport';
import type { ImportJob, ImportPreviewResult, ExistingTableInfo, ColumnMapping } from '@/api/dataImport';
import type { DataSource } from '@/types';

const { Text } = Typography;

interface Props {
  open: boolean;
  datasourceId: string;  // 可为空，为空时需要用户选择
  onClose: () => void;
  onSuccess: () => void;
}

const POSTGRES_TYPES = [
  'TEXT', 'BIGINT', 'INTEGER', 'SMALLINT',
  'DOUBLE PRECISION', 'REAL', 'NUMERIC(38,10)', 'DECIMAL(18,2)',
  'BOOLEAN', 'DATE', 'TIMESTAMP', 'TIMESTAMPTZ',
];

/** 格式化文件大小 */
const formatFileSize = (bytes: number): string => {
  if (!bytes || bytes <= 0) return '未知';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
};

/** 格式化耗时（仅用于已完成的任务） */
const formatDuration = (startedAt?: string, completedAt?: string): string => {
  if (!startedAt || !completedAt) return '-';
  const start = new Date(startedAt).getTime();
  const end = new Date(completedAt).getTime();
  const diffMs = end - start;
  if (diffMs < 0) return '-';
  const seconds = diffMs / 1000;
  if (seconds < 60) return `${seconds.toFixed(1)} 秒`;
  const minutes = Math.floor(seconds / 60);
  const remainSec = Math.round(seconds % 60);
  return remainSec > 0 ? `${minutes} 分 ${remainSec} 秒` : `${minutes} 分`;
};

/** 构建文件树数据（按文件夹分组，用于 TreeSelect）；已加载过的文件在名称后标注 */
const buildFileTreeData = (files: FileUploadRecord[], loadedFileIds?: Set<string>) => {
  if (!files || files.length === 0) return [];

  const folderMap = new Map<string, {
    title: string;
    value: string;
    key: string;
    selectable: boolean;
    children: any[];
  }>();

  files.forEach(f => {
    const folderKey = f.tenantId && f.tenantId !== 'default' ? f.tenantId : '根目录';
    const folderLabel = f.tenantId && f.tenantId !== 'default' ? f.tenantId : '根目录';
    if (!folderMap.has(folderKey)) {
      folderMap.set(folderKey, {
        title: folderLabel,
        value: `__folder_${folderKey}`,
        key: `__folder_${folderKey}`,
        selectable: false,
        children: [],
      });
    }
    const loadedMark = loadedFileIds?.has(f.id) ? '（已加载）' : '';
    folderMap.get(folderKey)!.children.push({
      title: `${f.originalFilename || f.filename} (${formatFileSize(f.fileSize)})${loadedMark}`,
      value: f.id,
      key: f.id,
    });
  });

  // 每个文件夹内的文件按名称排序
  folderMap.forEach(node => {
    node.children.sort((a: any, b: any) => String(a.title || '').localeCompare(String(b.title || '')));
  });

  // 只有一个文件夹（根目录）时，直接平铺文件，避免无意义的嵌套
  if (folderMap.size === 1 && folderMap.has('根目录')) {
    return folderMap.get('根目录')!.children;
  }

  // 多个文件夹时，按文件夹分组显示
  const treeNodes: any[] = [];
  folderMap.forEach(node => treeNodes.push(node));
  // 根目录放第一个，其余按名称排序
  treeNodes.sort((a, b) => {
    if (a.key === '__folder_根目录') return -1;
    if (b.key === '__folder_根目录') return 1;
    return a.title.localeCompare(b.title, 'zh-CN');
  });
  return treeNodes;
};

type ImportMode = 'create' | 'append';

const ImportDataModal: React.FC<Props> = ({ open, datasourceId, onClose, onSuccess }) => {
  const [step, setStep] = useState(0);
  const [files, setFiles] = useState<FileUploadRecord[]>([]);
  const [loadingFiles, setLoadingFiles] = useState(false);
  // 支持一次选择多个文件批量导入到同一张表；selectedFileId 取第一个作为结构预览基准
  const [selectedFileIds, setSelectedFileIds] = useState<string[]>([]);
  // 当前目标数据源下已成功加载过的文件 id（文件列表标注「已加载」，避免重复导入）
  const [loadedFileIds, setLoadedFileIds] = useState<Set<string>>(new Set());
  // 选中文件过多时默认折叠为「+n」，点击后展开显示全部文件名
  const [filesExpanded, setFilesExpanded] = useState(false);
  // 树展开键受控（初始为空=默认全部折叠）；用户点击文件夹展开后，多选点击文件不折叠、不丢位置
  const [expandedKeys, setExpandedKeys] = useState<(string | number)[]>([]);

  // 数据源选择（当外部未传入时）
  const [fileDatasources, setFileDatasources] = useState<DataSource[]>([]);
  const [loadingDs, setLoadingDs] = useState(false);
  const [effectiveDatasourceId, setEffectiveDatasourceId] = useState(datasourceId);

  // 导入模式
  const [importMode, setImportMode] = useState<ImportMode>('create');
  const [customTableName, setCustomTableName] = useState('');
  // Schema 选择（JDBC 新建表时）
  const [schemas, setSchemas] = useState<string[]>([]);
  const [selectedSchema, setSelectedSchema] = useState('public');
  const [existingTables, setExistingTables] = useState<ExistingTableInfo[]>([]);
  const [loadingTables, setLoadingTables] = useState(false);
  const [selectedTargetTable, setSelectedTargetTable] = useState<string | null>(null);

  const [preview, setPreview] = useState<ImportPreviewResult | null>(null);
  const [loadingPreview, setLoadingPreview] = useState(false);
  const [columnMapping, setColumnMapping] = useState<ColumnMapping[] | null>(null);
  const [hasHeader, setHasHeader] = useState(true);
  const [typeOverrides, setTypeOverrides] = useState<Record<string, string>>({});
  const [excludedColumns, setExcludedColumns] = useState<Set<string>>(new Set());
  const [batchSize, setBatchSize] = useState(1000);
  const [importing, setImporting] = useState(false);
  const [currentJobs, setCurrentJobs] = useState<ImportJob[]>([]);
  const pollingRef = useRef<ReturnType<typeof setInterval> | null>(null);
  // 下拉定位到已选文件的延迟定时器（关下拉/卸载时清理，避免残留滚动）
  const scrollTimeoutRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  // 「已加载」标记请求序号：快速切换数据源时丢弃过期响应，避免标记错位
  const loadedFlagsSeqRef = useRef(0);
  // TreeSelect 实例引用：用其 scrollTo({key}) 定位到已选文件（兼容虚拟滚动）
  const treeSelectRef = useRef<React.ElementRef<typeof TreeSelect>>(null);

  // 选中的已有表详情
  const selectedExistingTable = existingTables.find(t =>
    `${t.schema}.${t.tableName}` === selectedTargetTable);

  // 加载文件列表
  const loadFiles = useCallback(async () => {
    setLoadingFiles(true);
    try {
      const list = await listAllCompletedFiles();
      const allowedExtensions = ['.xls', '.xlsx', '.csv', '.txt', '.bin'];
      setFiles(list.filter((f: FileUploadRecord) => {
        const filename = (f.originalFilename || f.filename).toLowerCase();
        const ext = filename.lastIndexOf('.') >= 0 ? filename.substring(filename.lastIndexOf('.')) : '';
        return allowedExtensions.includes(ext);
      }));
    } catch {
      message.error('加载文件列表失败');
    } finally {
      setLoadingFiles(false);
    }
  }, []);

  // 加载当前数据源下已成功加载过的文件 id（用于文件列表标注）
  const loadLoadedFlags = useCallback(async (dsId?: string) => {
    const seq = ++loadedFlagsSeqRef.current;
    if (!dsId) {
      setLoadedFileIds(new Set());
      return;
    }
    try {
      const jobs = await listImportJobs({ datasourceId: dsId });
      if (seq !== loadedFlagsSeqRef.current) return;
      setLoadedFileIds(new Set(
        jobs.filter(j => j.status === 'COMPLETED').map(j => j.fileUploadId),
      ));
    } catch {
      if (seq === loadedFlagsSeqRef.current) setLoadedFileIds(new Set());
    }
  }, []);

  // 加载已有导入表列表（追加模式用）
  const loadExistingTables = useCallback(async () => {
    const dsId = effectiveDatasourceId || datasourceId;
    if (!dsId) return;
    setLoadingTables(true);
    try {
      const tables = await listExistingTables(dsId);
      setExistingTables(tables);
    } catch {
      message.error('加载已有表列表失败');
    } finally {
      setLoadingTables(false);
    }
  }, [effectiveDatasourceId, datasourceId]);

  // 加载可用数据源列表（JDBC 和 file 类型）
  const loadFileDatasources = useCallback(async () => {
    setLoadingDs(true);
    try {
      const res: any = await client.get('/datasources');
      const list: DataSource[] = (res.data || []).filter(
        (ds: DataSource) => ds.type === 'jdbc'
      );
      setFileDatasources(list);
    } catch {
      // 静默处理
    } finally {
      setLoadingDs(false);
    }
  }, [datasourceId]);

  useEffect(() => {
    if (open) {
      setEffectiveDatasourceId(datasourceId);
      loadFiles();
      loadFileDatasources();
      loadLoadedFlags(datasourceId || undefined);
      if (datasourceId) {
        loadExistingTables();
        listSchemas(datasourceId).then(s => { setSchemas(s); if (s.length > 0) setSelectedSchema(s[0]); }).catch(() => {});
      }
      resetState();
    }
  }, [open]); // eslint-disable-line

  const resetState = () => {
    setStep(0);
    setSelectedFileIds([]);
    setFilesExpanded(false);
    setExpandedKeys([]);
    setImportMode('create');
    setCustomTableName('');
    setSelectedSchema('public');
    setSchemas([]);
    setSelectedTargetTable(null);
    setPreview(null);
    setColumnMapping(null);
    setHasHeader(true);
    setTypeOverrides({});
    setExcludedColumns(new Set());
    setBatchSize(1000);
    setImporting(false);
    setCurrentJobs([]);
    if (pollingRef.current) {
      clearInterval(pollingRef.current);
      pollingRef.current = null;
    }
  };

  // Step 0 → 1: 预览 schema（以第一个选中文件为基准）
  const handlePreview = async () => {
    const previewFileId = selectedFileIds[0];
    if (!previewFileId) return;
    if (importMode === 'append' && !selectedTargetTable) {
      message.warning('追加模式请选择目标表');
      return;
    }
    setLoadingPreview(true);
    try {
      const configJson = JSON.stringify({
        typeOverrides,
        excludedColumns: Array.from(excludedColumns),
        hasHeader,
      });
      const result = await previewImport(previewFileId, undefined, configJson);
      setPreview(result);
      // 追加模式：拉取自动列映射（按目标表列名/注释匹配 Excel 表头），供用户确认后再导入
      if (importMode === 'append' && selectedTargetTable) {
        try {
          const mapping = await previewColumnMapping(
            previewFileId, effectiveDatasourceId || datasourceId, selectedTargetTable, configJson,
          );
          setColumnMapping(mapping);
        } catch {
          setColumnMapping(null);
        }
      } else {
        setColumnMapping(null);
      }
      setStep(1);
    } catch {
      message.error('预览文件失败');
    } finally {
      setLoadingPreview(false);
    }
  };

  // Step 1 → 2: 开始导入（单文件走原单任务，多文件走批量任务）
  const handleStartImport = async () => {
    if (selectedFileIds.length === 0) return;
    if (importMode === 'append' && !selectedTargetTable) {
      message.warning('追加模式请选择目标表');
      return;
    }
    setImporting(true);
    try {
      const configJson = JSON.stringify({
        typeOverrides,
        excludedColumns: Array.from(excludedColumns),
        batchSize,
        importMode,
        hasHeader,
        customTableName: importMode === 'create' ? customTableName : undefined,
      });

      // create 模式 + JDBC：用 schema.table 格式；追加模式：用选中的目标表
      const isJdbc = fileDatasources.find(ds => ds.id === (effectiveDatasourceId || datasourceId))?.type === 'jdbc';
      const targetTable = importMode === 'append'
        ? selectedTargetTable
        : (isJdbc && customTableName
          ? `${selectedSchema}.${customTableName}`
          : undefined);
      const sheetName = undefined;
      const totalRows = preview?.totalRows ?? 0;

      let jobs: ImportJob[];
      if (selectedFileIds.length === 1) {
        const job = await startImport({
          fileUploadId: selectedFileIds[0],
          datasourceId: effectiveDatasourceId || datasourceId,
          sheetName,
          configJson,
          targetTable: targetTable ?? undefined,
          totalRows,
        });
        jobs = [job];
      } else {
        jobs = await startBatchImport({
          fileUploadIds: selectedFileIds,
          datasourceId: effectiveDatasourceId || datasourceId,
          sheetName,
          configJson,
          targetTable: targetTable ?? undefined,
          totalRows,
        });
      }
      setCurrentJobs(jobs);
      setStep(2);

      // 轮询进度（按任务 ID 轮询，避免闭包读到旧状态）
      const jobIds = jobs.map(j => j.id);
      const terminal = ['COMPLETED', 'FAILED', 'CANCELLED'];
      pollingRef.current = setInterval(async () => {
        try {
          const updated = await Promise.all(jobIds.map(id => getImportJob(id)));
          setCurrentJobs(updated);
          if (updated.every(j => terminal.includes(j.status))) {
            if (pollingRef.current) {
              clearInterval(pollingRef.current);
              pollingRef.current = null;
            }
            const completed = updated.filter(j => j.status === 'COMPLETED');
            const failed = updated.filter(j => j.status === 'FAILED');
            if (updated.length === 1) {
              if (completed.length === 1) {
                const modeLabel = importMode === 'append' ? '追加' : '导入';
                message.success(`${modeLabel}完成！共 ${completed[0].importedRows} 行数据`);
              } else if (failed.length === 1) {
                message.error(`导入失败: ${failed[0].errorMessage || '未知错误'}`);
              } else {
                message.info('导入已取消');
              }
            } else if (failed.length > 0) {
              message.warning(`批量导入结束：成功 ${completed.length} 个，失败 ${failed.length} 个`);
            } else {
              const totalRows = updated.reduce((s, j) => s + (j.importedRows || 0), 0);
              message.success(`批量导入完成！共导入 ${totalRows} 行数据到 ${updated.length} 个文件`);
            }
            onSuccess();
            setImporting(false);
          }
        } catch { /* 轮询错误静默处理 */ }
      }, 2000);
    } catch {
      message.error('启动导入失败');
      setImporting(false);
    }
  };

  const handleCancelImport = async () => {
    if (currentJobs.length === 0) return;
    try {
      await Promise.all(currentJobs
        .filter(j => j.status === 'PENDING' || j.status === 'PROCESSING')
        .map(j => cancelImport(j.id)));
      if (pollingRef.current) { clearInterval(pollingRef.current); pollingRef.current = null; }
      setImporting(false);
      message.info('已取消导入');
    } catch { message.error('取消失败'); }
  };

  const handleTypeOverride = (columnName: string, type: string) => {
    setTypeOverrides(prev => { const next = { ...prev }; if (type) { next[columnName] = type; } else { delete next[columnName]; } return next; });
  };

  const handleColumnExclude = (columnName: string, excluded: boolean) => {
    setExcludedColumns(prev => { const next = new Set(prev); if (excluded) { next.add(columnName); } else { next.delete(columnName); } return next; });
  };

  useEffect(() => { return () => { if (pollingRef.current) clearInterval(pollingRef.current); if (scrollTimeoutRef.current) clearTimeout(scrollTimeoutRef.current); }; }, []);

  // 第一个选中文件作为结构预览基准
  const selectedFileId = selectedFileIds.length > 0 ? selectedFileIds[0] : null;
  const selectedFile = files.find(f => f.id === selectedFileId);
  const fileTypeLabel = (ft: string) => ft === 'EXCEL' ? 'Excel' : ft === 'CSV' ? 'CSV' : ft === 'TEXT' ? '文本' : (ft || '文件');
  const currentFileTypeLabel = selectedFile ? fileTypeLabel(selectedFile.fileType) : '文件';
  const targetTableLabel = importMode === 'append' && selectedExistingTable
    ? `${selectedExistingTable.schema}.${selectedExistingTable.tableName}`
    : (importMode === 'create' ? '自动生成（fd schema）' : '请选择目标表');

  // 从文件名推导默认表名（多文件时以第一个文件为准）
  const deriveTableName = (filename: string) => {
    const raw = (filename || '').replace(/\.[^.]+$/, '');
    const ascii = raw.replace(/[^a-zA-Z0-9_]/g, '_').replace(/_+/g, '_').replace(/^_|_$/g, '');
    if (ascii.length > 0) return ascii;
    const ts = new Date().toISOString().replace(/[-:T]/g, '').slice(0, 14);
    return 'imported_data_' + ts;
  };

  // ===== Step 2 汇总状态（单文件与批量共用） =====
  const jobsActive = currentJobs.some(j => j.status === 'PENDING' || j.status === 'PROCESSING');
  const jobsAllCompleted = currentJobs.length > 0 && currentJobs.every(j => j.status === 'COMPLETED');
  const jobsAllCancelled = currentJobs.length > 0 && currentJobs.every(j => j.status === 'CANCELLED');
  const jobsCompletedCount = currentJobs.filter(j => j.status === 'COMPLETED').length;
  const jobsTotalRows = currentJobs.reduce((s, j) => s + (j.importedRows || 0), 0);
  const fileNameOf = (job: ImportJob) => {
    const f = files.find(x => x.id === job.fileUploadId);
    return f ? (f.originalFilename || f.filename) : '文件';
  };
  const jobStatusText = (s: string) =>
    s === 'COMPLETED' ? '完成' : s === 'FAILED' ? '失败' : s === 'CANCELLED' ? '已取消'
      : s === 'PROCESSING' ? '导入中' : '等待中';
  const jobStatusColor = (s: string) =>
    s === 'COMPLETED' ? 'green' : s === 'FAILED' ? 'red' : s === 'CANCELLED' ? 'default' : 'processing';

  // 文件树缓存 + 虚拟滚动：避免全量文件列表每次渲染都重建并一次性塞进 DOM
  const fileTreeData = useMemo(() => buildFileTreeData(files, loadedFileIds), [files, loadedFileIds]);

  // 已选文件中曾加载到当前数据源的数量（提示可能重复导入）
  const loadedSelectedCount = useMemo(
    () => selectedFileIds.filter(id => loadedFileIds.has(id)).length,
    [selectedFileIds, loadedFileIds],
  );

  // 所有文件夹节点的 key（selectable=false 即文件夹）
  const allFolderKeys = useMemo(
    () => fileTreeData.filter((n: any) => n.selectable === false).map((n: any) => n.value as string),
    [fileTreeData],
  );

  // 下拉展开时：展开包含已选文件的文件夹，并把下拉列表滚动到第一个已选文件的位置
  const handleDropdownVisibleChange = (open: boolean) => {
    if (!open) {
      if (scrollTimeoutRef.current) { clearTimeout(scrollTimeoutRef.current); scrollTimeoutRef.current = null; }
      return;
    }
    if (selectedFileIds.length === 0) return;
    const next = new Set(expandedKeys);
    let changed = false;
    selectedFileIds.forEach((id) => {
      const f = files.find((x) => x.id === id);
      if (!f) return;
      const folderKey = f.tenantId && f.tenantId !== 'default' ? `__folder_${f.tenantId}` : '__folder_根目录';
      if (allFolderKeys.includes(folderKey) && !next.has(folderKey)) {
        next.add(folderKey);
        changed = true;
      }
    });
    if (changed) setExpandedKeys(Array.from(next));
    // 等下拉渲染 + 文件夹展开完成后再定位（animation 约 200ms）；用 TreeSelect 的 scrollTo({key})
    // 兼容虚拟滚动，无需关闭 virtual
    if (scrollTimeoutRef.current) clearTimeout(scrollTimeoutRef.current);
    scrollTimeoutRef.current = setTimeout(() => {
      treeSelectRef.current?.scrollTo({ key: selectedFileIds[0], align: 'auto' });
      scrollTimeoutRef.current = null;
    }, 300);
  };

  return (
    <Modal
      title="导入数据到数据库"
      open={open}
      onCancel={() => { resetState(); onClose(); }}
      width={950}
      footer={null}
      destroyOnClose
    >
      <Steps
        current={step}
        size="small"
        style={{ marginBottom: 24 }}
        items={[
          { title: '选择文件与目标表' },
          { title: '审核结构' + (importMode === 'append' ? ' & 列映射' : '') },
          { title: '导入进度' },
        ]}
      />

      {/* ===== Step 0: 选择文件与目标表 ===== */}
      {step === 0 && (
        <div>
          <Space direction="vertical" style={{ width: '100%' }} size="middle">
            {/* 数据源选择（当从主页面进入，未指定数据源时） */}
            {!datasourceId && (
              <div>
                <Text strong><DatabaseOutlined /> 选择目标数据源：</Text>
                <Select
                  showSearch
                  style={{ width: '100%', marginTop: 8 }}
                  placeholder="选择目标数据源（JDBC 数据库）"
                  loading={loadingDs}
                  value={effectiveDatasourceId || undefined}
                  onChange={(val) => {
                    setEffectiveDatasourceId(val);
                    loadLoadedFlags(val);
                    if (val) {
                      listExistingTables(val).then(setExistingTables).catch(() => {});
                      listSchemas(val).then(s => { setSchemas(s); if (s.length > 0) setSelectedSchema(s[0]); }).catch(() => {});
                    }
                  }}
                  notFoundContent={loadingDs ? <Spin size="small" /> : (
                    <div style={{ padding: 8 }}>
                      <Text type="secondary">暂无可导入的数据源</Text>
                    </div>
                  )}
                  filterOption={(input, option) =>
                    (option?.label as string)?.toLowerCase().includes(input.toLowerCase())
                  }
                  options={fileDatasources.map(ds => ({
                    label: `${ds.name} (${ds.type.toUpperCase()})`,
                    value: ds.id,
                  })).sort((a, b) => a.label.localeCompare(b.label))}
                />
                {!effectiveDatasourceId && (
                  <Alert
                    type="info"
                    message="选择要导入到的目标数据源，JDBC 数据源将直接在目标数据库建表。"
                    style={{ marginTop: 8 }}
                    showIcon
                  />
                )}
                {effectiveDatasourceId && !datasourceId && <Divider style={{ margin: '8px 0' }} />}
              </div>
            )}

            {/* 选择文件（支持多选，批量导入到同一张表） */}
            <div>
              <Text strong>选择 Excel / CSV / TXT 等文件（可多选）：</Text>
              <TreeSelect
                ref={treeSelectRef}
                showSearch
                multiple
                style={{ width: '100%', marginTop: 8 }}
                placeholder="请选择要导入的文件（可一次选择多个，批量导入到同一张表）"
                loading={loadingFiles}
                value={selectedFileIds}
                onChange={(v) => {
                  const ids = Array.isArray(v) ? (v as string[]) : [];
                  setSelectedFileIds(ids);
                  // 默认表名取第一个选中文件；用户已手动修改时不再覆盖
                  if (ids.length > 0 && !customTableName) {
                    const f = files.find(x => x.id === ids[0]);
                    if (f) setCustomTableName(deriveTableName(f.originalFilename || f.filename));
                  }
                }}
                treeNodeFilterProp="title"
                treeData={fileTreeData}
                treeExpandedKeys={expandedKeys}
                onTreeExpand={(keys) => setExpandedKeys(keys)}
                onSearch={(v) => {
                  // 搜索时展开所有文件夹并记录到 expandedKeys，搜索清除后保持展开，保证能连续点击选择
                  if (String(v || '').length > 0) {
                    setExpandedKeys((prev) => Array.from(new Set([...prev, ...allFolderKeys])));
                  }
                }}
                treeExpandAction="click"
                onDropdownVisibleChange={handleDropdownVisibleChange}
                listHeight={400}
                maxTagCount={filesExpanded ? undefined : 'responsive'}
                maxTagPlaceholder={(omittedValues: any[]) => (
                  <a
                    role="button"
                    tabIndex={0}
                    onMouseDown={(e) => { e.preventDefault(); e.stopPropagation(); }}
                    onClick={(e) => { e.stopPropagation(); setFilesExpanded(true); }}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter' || e.key === ' ') {
                        e.preventDefault();
                        e.stopPropagation();
                        setFilesExpanded(true);
                      }
                    }}
                    style={{ cursor: 'pointer' }}
                  >
                    +{omittedValues.length}
                  </a>
                )}
                popupClassName="data-import-file-select-popup"
              />
              {filesExpanded && selectedFileIds.length > 1 && (
                <div style={{ marginTop: 4, textAlign: 'right' }}>
                  <a
                    role="button"
                    tabIndex={0}
                    onClick={() => setFilesExpanded(false)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter' || e.key === ' ') {
                        e.preventDefault();
                        setFilesExpanded(false);
                      }
                    }}
                    style={{ fontSize: 12, cursor: 'pointer' }}
                  >
                    收起文件名
                  </a>
                </div>
              )}
              {selectedFileIds.length > 1 && (
                <Alert
                  type="info"
                  showIcon
                  style={{ marginTop: 8 }}
                  message={`已选择 ${selectedFileIds.length} 个文件，将批量导入到同一张表（结构以第一个文件「${selectedFile?.originalFilename || selectedFile?.filename || ''}」为准）。`}
                />
              )}
              {loadedSelectedCount > 0 && (
                <Alert
                  type="warning"
                  showIcon
                  style={{ marginTop: 8 }}
                  message={`已选文件中有 ${loadedSelectedCount} 个曾加载到当前数据源（列表中标记为「已加载」），请确认是否需要重复加载。`}
                />
              )}
            </div>

            {selectedFile && (
              <>
                {/* 导入模式选择 */}
                <div>
                  <Text strong>导入模式：</Text>
                  <div style={{ marginTop: 8 }}>
                    <Radio.Group
                      value={importMode}
                      onChange={(e) => setImportMode(e.target.value)}
                      buttonStyle="solid"
                      optionType="button"
                    >
                      <Radio.Button value="create">
                        <PlusSquareOutlined /> 创建新表
                      </Radio.Button>
                      <Radio.Button value="append">
                        <ImportOutlined /> 追加到已有表
                      </Radio.Button>
                    </Radio.Group>
                  </div>
                </div>

                {/* 首行是否为表头 */}
                <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                  <Text strong>首行是表头：</Text>
                  <Switch
                    checked={hasHeader}
                    onChange={setHasHeader}
                    checkedChildren="是"
                    unCheckedChildren="否"
                  />
                  <Text type="secondary">
                    {hasHeader
                      ? '首行作为列名，导入时跳过该行'
                      : '无表头，自动生成列名（Column_1 / column_1 等），首行按数据导入'}
                  </Text>
                </div>

                {/* 根据模式显示不同配置 */}
                {importMode === 'create' ? (
                  <div>
                    {/* Schema 选择（JDBC 数据源） */}
                    {schemas.length > 0 && (
                      <div style={{ marginBottom: 12 }}>
                        <Text strong>Schema：</Text>
                        <Select
                          style={{ width: '100%', marginTop: 4 }}
                          value={selectedSchema}
                          onChange={setSelectedSchema}
                          dropdownRender={(menu) => (
                            <>
                              {menu}
                              <Divider style={{ margin: '8px 0' }} />
                              <div style={{ padding: '0 8px 4px' }}>
                                <Input
                                  size="small"
                                  placeholder="输入新 schema 名"
                                  onKeyDown={(e) => {
                                    if (e.key === 'Enter') {
                                      const val = (e.target as HTMLInputElement).value.trim();
                                      if (val && !schemas.includes(val)) {
                                        setSchemas(prev => [...prev, val]);
                                        setSelectedSchema(val);
                                      }
                                    }
                                  }}
                                />
                              </div>
                            </>
                          )}
                          options={schemas.map(s => ({ value: s, label: s })).sort((a, b) => a.label.localeCompare(b.label))}
                        />
                      </div>
                    )}
                    <Text strong>表名：</Text>
                    <Input
                      style={{ marginTop: 4 }}
                      placeholder="默认取文件名"
                      value={customTableName}
                      onChange={(e) => setCustomTableName(e.target.value)}
                      suffix={<Text type="secondary">可自定义</Text>}
                    />
                    <Alert
                      type="info"
                      message="系统将在目标数据源中创建新表，列类型根据数据自动推断。可在下一步审核调整。"
                      style={{ marginTop: 8 }}
                      showIcon
                    />
                  </div>
                ) : (
                  <div>
                    <Text strong>选择目标表：</Text>
                    <Select
                      showSearch
                      style={{ width: '100%', marginTop: 8 }}
                      placeholder="选择要追加数据的已有表"
                      loading={loadingTables}
                      value={selectedTargetTable}
                      onChange={setSelectedTargetTable}
                      notFoundContent={loadingTables ? <Spin size="small" /> : '暂无可用表，请先导入数据创建表'}
                      options={existingTables.map(t => ({
                        label: `${t.schema}.${t.tableName} (${t.columnCount} 列)`,
                        value: `${t.schema}.${t.tableName}`,
                      })).sort((a, b) => a.label.localeCompare(b.label))}
                    />
                    {selectedExistingTable && (
                      <div style={{ marginTop: 8 }}>
                        <Alert
                          type="warning"
                          message={
                            <span>
                              目标表 <Tag color="orange">{selectedTargetTable}</Tag> 共 {selectedExistingTable.columnCount} 列
                            </span>
                          }
                          description={
                            <div>
                              <Text type="secondary">现有列：{selectedExistingTable.columnNames.join(', ')}</Text>
                              <br />
                              <Text type="secondary">
                                追加模式要求 {currentFileTypeLabel} 列数与目标表列数一致，系统会按目标表列名/注释自动匹配列。
                              </Text>
                            </div>
                          }
                          showIcon
                        />
                      </div>
                    )}
                  </div>
                )}
              </>
            )}

            <div style={{ textAlign: 'right' }}>
              <Button onClick={() => { resetState(); onClose(); }} style={{ marginRight: 8 }}>取消</Button>
              <Button
                type="primary"
                onClick={handlePreview}
                loading={loadingPreview}
                disabled={selectedFileIds.length === 0 || (!effectiveDatasourceId && !datasourceId) || (importMode === 'append' && !selectedTargetTable)}
                icon={<TableOutlined />}
              >
                预览结构
              </Button>
            </div>
          </Space>
        </div>
      )}

      {/* ===== Step 1: 审核结构 ===== */}
      {step === 1 && preview && (
        <div>
          {/* 模式提示 */}
          {importMode === 'append' && selectedExistingTable && (
            <Alert
              message={
                <span>
                  追加模式：{currentFileTypeLabel} 数据将追加到 <Tag color="orange">{selectedTargetTable}</Tag>
                  （{preview.totalColumns} 列 → {selectedExistingTable.columnCount} 列）
                </span>
              }
              description={
                preview.totalColumns !== selectedExistingTable.columnCount
                  ? `列数不匹配：${currentFileTypeLabel} ${preview.totalColumns} 列，目标表 ${selectedExistingTable.columnCount} 列，请调整后重试。`
                  : '列数匹配，系统已按目标表列名/注释自动映射（见下方「目标列」），确认无误后点击「追加数据」。'
              }
              type={preview.totalColumns !== selectedExistingTable.columnCount ? 'error' : 'success'}
              style={{ marginBottom: 16 }}
              showIcon
            />
          )}
          {importMode === 'create' && (
            <Alert
              type="info"
              message={
                `创建新表模式：共 ${preview.totalRows} 行，${preview.totalColumns} 列。请审核列类型。`
                + (selectedFileIds.length > 1
                  ? `（已选择 ${selectedFileIds.length} 个文件，其余文件将按相同结构追加到该表）`
                  : '')
              }
              style={{ marginBottom: 16 }}
              showIcon
            />
          )}

          {/* Schema 审核表格 */}
          <Table
            dataSource={preview.schema.columns
              .map((col, i) => ({
                col,
                mapping: importMode === 'append' ? columnMapping?.[i] : undefined,
              }))
              .filter(item => !excludedColumns.has(item.col.name))
              .map(({ col, mapping }, index) => ({
                key: col.name,
                index: index + 1,
                name: col.name,
                inferredType: col.type,
                overrideType: typeOverrides[col.name] || col.type,
                // 追加模式：显示自动映射到的目标列（按列名/注释匹配，未命中按位置兜底）
                targetCol: importMode === 'append' && selectedExistingTable
                  ? (mapping?.targetColumn || '—')
                  : null,
                matchType: mapping?.matchType,
              }))}
            columns={[
              { title: '#', dataIndex: 'index', width: 40 },
              { title: `${currentFileTypeLabel} 列名`, dataIndex: 'name', key: 'name', ellipsis: true, width: 150 },
              {
                title: '推断类型',
                dataIndex: 'inferredType',
                key: 'inferredType',
                width: 100,
                render: (t: string) => <Tag>{t}</Tag>,
              },
              {
                title: '目标类型',
                dataIndex: 'overrideType',
                key: 'overrideType',
                width: 170,
                render: (_: string, record: any) => (
                  <Select
                    size="small"
                    style={{ width: 140 }}
                    value={typeOverrides[record.name] || record.inferredType}
                    onChange={(val: string) => handleTypeOverride(record.name, val)}
                    options={POSTGRES_TYPES.map(t => ({ value: t, label: t }))}
                  />
                ),
              },
              ...(importMode === 'append' ? [{
                title: '→ 目标列（自动映射）',
                dataIndex: 'targetCol',
                key: 'targetCol',
                width: 200,
                render: (t: string | null, record: any) => {
                  if (!t) return <Tag color="red">未匹配</Tag>;
                  if (record.matchType === 'name') return <Tag color="green">{t}（名称）</Tag>;
                  if (record.matchType === 'comment') return <Tag color="cyan">{t}（注释）</Tag>;
                  return <Tag color="orange">{t}（按位置）</Tag>;
                },
              }] : []),
              {
                title: '操作',
                key: 'action',
                width: 70,
                render: (_: any, record: any) => (
                  <Checkbox
                    checked={excludedColumns.has(record.name)}
                    onChange={(e) => handleColumnExclude(record.name, e.target.checked)}
                  >
                    排除
                  </Checkbox>
                ),
              },
            ]}
            pagination={false}
            size="small"
            scroll={{ y: 280 }}
            style={{ marginBottom: 16 }}
          />

          {/* 样本数据预览 */}
          {preview.sampleData.length > 0 && (
            <div style={{ marginBottom: 16 }}>
              <Text strong>样本数据（前 {Math.min(preview.sampleData.length, 3)} 行）：</Text>
              <Table
                dataSource={preview.sampleData.slice(0, 3).map((row, ri) => {
                  const record: Record<string, string | number> = { _key: ri };
                  preview.schema.columns
                    .filter(col => !excludedColumns.has(col.name))
                    .forEach((col, ci) => { record[col.name] = row[ci] || ''; });
                  return record;
                })}
                columns={preview.schema.columns
                  .filter(col => !excludedColumns.has(col.name))
                  .map(col => ({ title: col.name, dataIndex: col.name, key: col.name, ellipsis: true }))}
                pagination={false}
                size="small"
                scroll={{ x: 'max-content' }}
                rowKey="_key"
              />
            </div>
          )}

          {/* 配置区 */}
          <Descriptions size="small" bordered column={2} style={{ marginBottom: 16 }}>
            <Descriptions.Item label="批量大小">
              <InputNumber min={100} max={10000} step={100} value={batchSize}
                onChange={(v) => setBatchSize(v || 1000)} style={{ width: 120 }} />
            </Descriptions.Item>
            <Descriptions.Item label="目标">
              <Tag color={importMode === 'append' ? 'orange' : 'blue'}>{targetTableLabel}</Tag>
            </Descriptions.Item>
          </Descriptions>

          <div style={{ textAlign: 'right' }}>
            <Button onClick={() => setStep(0)} style={{ marginRight: 8 }}>返回选择</Button>
            <Button
              type="primary"
              icon={importMode === 'append' ? <ImportOutlined /> : <FileExcelOutlined />}
              onClick={handleStartImport}
              loading={importing}
              disabled={importMode === 'append' && preview.totalColumns !== (selectedExistingTable?.columnCount || 0)}
            >
              {importMode === 'append'
                ? (selectedFileIds.length > 1 ? '批量追加数据' : '追加数据')
                : (selectedFileIds.length > 1 ? '开始批量导入' : '开始导入')}
            </Button>
          </div>
        </div>
      )}

      {/* ===== Step 2: 导入进度（单文件 / 批量共用） ===== */}
      {step === 2 && currentJobs.length > 0 && (
        <div>
          <div style={{ textAlign: 'center', marginBottom: 24 }}>
            {jobsActive && <LoadingOutlined style={{ fontSize: 48, color: '#1890ff', marginBottom: 16 }} />}
            {jobsAllCompleted && <CheckCircleOutlined style={{ fontSize: 48, color: '#52c41a', marginBottom: 16 }} />}
            {!jobsActive && !jobsAllCompleted && <ExclamationCircleOutlined style={{ fontSize: 48, color: '#ff4d4f', marginBottom: 16 }} />}
            <div>
              <Text strong style={{ fontSize: 16 }}>
                {jobsActive && (currentJobs.length > 1
                  ? `正在批量导入...（${jobsCompletedCount}/${currentJobs.length} 个文件完成）`
                  : '正在导入数据...')}
                {jobsAllCompleted && (currentJobs.length > 1 ? '批量导入完成！' : '导入完成！')}
                {!jobsActive && !jobsAllCompleted && (jobsAllCancelled ? '导入已取消' : '导入结束（存在失败）')}
              </Text>
            </div>
          </div>

          {currentJobs.length > 1 ? (
            <Table
              dataSource={currentJobs.map(j => ({ key: j.id, job: j }))}
              pagination={false}
              size="small"
              style={{ marginBottom: 16 }}
              columns={[
                { title: '文件', dataIndex: 'file', key: 'file', ellipsis: true, render: (_: any, r: any) => fileNameOf(r.job) },
                { title: '状态', dataIndex: 'status', key: 'status', width: 90, render: (_: any, r: any) => <Tag color={jobStatusColor(r.job.status)}>{jobStatusText(r.job.status)}</Tag> },
                { title: '已导入行数', dataIndex: 'rows', key: 'rows', width: 130, render: (_: any, r: any) => r.job.totalRows > 0 ? `${r.job.importedRows} / ${r.job.totalRows}` : `${r.job.importedRows} 行` },
                { title: '进度', dataIndex: 'progress', key: 'progress', render: (_: any, r: any) => <Progress percent={Math.round(r.job.progressPercent)} size="small" status={r.job.status === 'FAILED' ? 'exception' : undefined} /> },
                { title: '耗时', dataIndex: 'duration', key: 'duration', width: 110, render: (_: any, r: any) => formatDuration(r.job.startedAt, r.job.completedAt) },
              ]}
            />
          ) : (
            <>
              <Progress
                percent={Math.round(currentJobs[0].progressPercent)}
                status={currentJobs[0].status === 'COMPLETED' ? 'success' : currentJobs[0].status === 'FAILED' ? 'exception' : 'active'}
              />
              <Descriptions size="small" bordered column={2} style={{ marginTop: 16 }}>
                <Descriptions.Item label="已导入行数">
                  {currentJobs[0].totalRows > 0 ? `${currentJobs[0].importedRows} / ${currentJobs[0].totalRows}` : `${currentJobs[0].importedRows} 行`}
                </Descriptions.Item>
                <Descriptions.Item label="目标表"><Tag color="blue">{currentJobs[0].physicalTableName}</Tag></Descriptions.Item>
                <Descriptions.Item label="状态">
                  <Tag color={jobStatusColor(currentJobs[0].status)}>{jobStatusText(currentJobs[0].status)}</Tag>
                </Descriptions.Item>
                <Descriptions.Item label="总耗时">
                  {formatDuration(currentJobs[0].startedAt, currentJobs[0].completedAt)}
                </Descriptions.Item>
              </Descriptions>
            </>
          )}

          {currentJobs.length > 1 && !jobsActive && (
            <Descriptions size="small" bordered column={3} style={{ marginBottom: 16 }}>
              <Descriptions.Item label="成功文件">{jobsCompletedCount}</Descriptions.Item>
              <Descriptions.Item label="失败文件">{currentJobs.filter(j => j.status === 'FAILED').length}</Descriptions.Item>
              <Descriptions.Item label="合计导入行数">{jobsTotalRows}</Descriptions.Item>
            </Descriptions>
          )}

          {currentJobs.filter(j => j.status === 'FAILED').map(j => (
            <Alert key={j.id} type="error" message={`${fileNameOf(j)} 导入失败`} description={j.errorMessage || '未知错误'} style={{ marginTop: 8 }} showIcon />
          ))}

          <div style={{ textAlign: 'right', marginTop: 24 }}>
            {/* 导入中：只显示取消按钮 */}
            {jobsActive && (
              <Button danger onClick={handleCancelImport}>取消导入</Button>
            )}
            {/* 全部完成 */}
            {jobsAllCompleted && (
              <Button type="primary" onClick={() => { resetState(); onClose(); }}>完成</Button>
            )}
            {/* 全部取消 */}
            {jobsAllCancelled && (
              <Button type="primary" onClick={() => { resetState(); onClose(); }}>关闭</Button>
            )}
            {/* 部分/全部失败：返回上一步 + 关闭 */}
            {!jobsActive && !jobsAllCompleted && !jobsAllCancelled && (
              <Space>
                <Button
                  onClick={() => {
                    if (pollingRef.current) {
                      clearInterval(pollingRef.current);
                      pollingRef.current = null;
                    }
                    setImporting(false);
                    setStep(1);
                  }}
                >
                  返回上一步
                </Button>
                <Button type="primary" danger onClick={() => { resetState(); onClose(); }}>关闭</Button>
              </Space>
            )}
          </div>
        </div>
      )}
    </Modal>
  );
};

export default ImportDataModal;
