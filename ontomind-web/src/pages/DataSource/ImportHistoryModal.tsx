import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Modal, Table, Tag, Space, Button, Input, Select, Typography, Alert, Empty, Tooltip,
  Popconfirm, message,
} from 'antd';
import {
  HistoryOutlined, ReloadOutlined, FileExcelOutlined, WarningOutlined, DeleteOutlined,
} from '@ant-design/icons';
import dayjs from 'dayjs';
import client from '@/api/client';
import { listAllCompletedFiles } from '@/api/fileUpload';
import type { FileUploadRecord } from '@/api/fileUpload';
import { listImportJobs, deleteImportRecord } from '@/api/dataImport';
import type { ImportJob } from '@/api/dataImport';
import { getRole } from '@/utils/auth';
import type { DataSource } from '@/types';

const { Text } = Typography;

interface Props {
  open: boolean;
  /** 指定后只显示该数据源的加载记录；为空时显示全部数据源，并提供筛选 */
  datasourceId?: string;
  datasourceName?: string;
  onClose: () => void;
}

const ACTIVE_STATUS = ['PENDING', 'PROCESSING'];

const STATUS_META: Record<string, { label: string; color: string }> = {
  PENDING: { label: '等待中', color: 'default' },
  PROCESSING: { label: '进行中', color: 'processing' },
  COMPLETED: { label: '成功', color: 'green' },
  FAILED: { label: '失败', color: 'red' },
  CANCELLED: { label: '已取消', color: 'default' },
};

/** 从任务 configJson 推断本次加载方式（创建新表 / 追加到已有表） */
const resolveMode = (configJson?: string): 'create' | 'append' => {
  try {
    const config = JSON.parse(configJson || '{}');
    return String(config.importMode || 'create').toLowerCase() === 'append' ? 'append' : 'create';
  } catch {
    return 'create';
  }
};

const formatTime = (value?: string): string => {
  if (!value) return '-';
  const d = dayjs(value);
  return d.isValid() ? d.format('YYYY-MM-DD HH:mm:ss') : String(value);
};

/** 耗时（秒级）；进行中的任务按当前时间计算 */
const formatDuration = (job: ImportJob): string => {
  const start = job.startedAt || job.createdAt;
  if (!start) return '-';
  const startMs = dayjs(start).valueOf();
  if (!Number.isFinite(startMs)) return '-';
  const endMs = job.completedAt
    ? dayjs(job.completedAt).valueOf()
    : (ACTIVE_STATUS.includes(job.status) ? Date.now() : NaN);
  if (!Number.isFinite(endMs) || endMs < startMs) return '-';
  const seconds = (endMs - startMs) / 1000;
  if (seconds < 60) return `${seconds.toFixed(1)} 秒`;
  const minutes = Math.floor(seconds / 60);
  const remain = Math.round(seconds % 60);
  return remain > 0 ? `${minutes} 分 ${remain} 秒` : `${minutes} 分`;
};

const shortId = (id?: string) => (id ? id.slice(0, 8) : '');

/**
 * 数据加载记录：展示每个文件导入到哪张表、何时导入、是否成功。
 * 用于回看之前加载过哪些文件，避免重复加载。
 */
const ImportHistoryModal: React.FC<Props> = ({ open, datasourceId, datasourceName, onClose }) => {
  const fixedDataSource = !!datasourceId;

  const [jobs, setJobs] = useState<ImportJob[]>([]);
  const [fileNames, setFileNames] = useState<Record<string, string>>({});
  const [datasources, setDatasources] = useState<DataSource[]>([]);
  const [loading, setLoading] = useState(false);
  const [keyword, setKeyword] = useState('');
  const [statusFilter, setStatusFilter] = useState<string>('all');
  // 未指定数据源时，用户可自行筛选数据源
  const [selectedDs, setSelectedDs] = useState<string>('all');
  // 正在删除的记录 id（控制按钮 loading）
  const [deletingId, setDeletingId] = useState<string | null>(null);
  const loadSeqRef = useRef(0);

  // 平台角色：VIEWER 只读，不能删除历史记录（后端同样校验 ADMIN/OPERATOR）
  const canDeleteRecord = (() => {
    const role = (getRole() || '').toLowerCase();
    return role === 'admin' || role === 'operator';
  })();

  const dsNameMap = useMemo(() => {
    const map: Record<string, string> = {};
    datasources.forEach((ds) => { map[ds.id] = ds.name; });
    return map;
  }, [datasources]);

  const loadJobs = useCallback(async (silent = false) => {
    if (!open) return;
    const seq = ++loadSeqRef.current;
    // 轮询刷新时保持表格不闪加载态
    if (!silent) setLoading(true);
    try {
      const effectiveDsId = datasourceId || (selectedDs !== 'all' ? selectedDs : undefined);
      const [jobList, fileList] = await Promise.all([
        listImportJobs({ datasourceId: effectiveDsId }),
        // 文件列表较大，轮询时只刷新任务状态，不重复拉全量文件
        silent ? Promise.resolve(null) : listAllCompletedFiles().catch(() => [] as FileUploadRecord[]),
      ]);
      // 快速切换筛选时丢弃过期响应
      if (seq !== loadSeqRef.current) return;
      setJobs(jobList || []);
      if (fileList) {
        setFileNames((prev) => {
          const next = { ...prev };
          fileList.forEach((f) => {
            next[f.id] = f.originalFilename || f.filename || f.id;
          });
          return next;
        });
      }
    } catch {
      if (seq === loadSeqRef.current) setJobs([]);
    } finally {
      if (seq === loadSeqRef.current) setLoading(false);
    }
  }, [open, datasourceId, selectedDs]);

  // 打开时加载记录；未固定数据源时同时加载数据源名称用于筛选/展示
  useEffect(() => {
    if (!open) return;
    setSelectedDs('all');
    setKeyword('');
    setStatusFilter('all');
    loadJobs();
    if (!fixedDataSource) {
      client.get('/datasources')
        .then((res: any) => setDatasources(res.data || []))
        .catch(() => setDatasources([]));
    }
  }, [open]); // eslint-disable-line react-hooks/exhaustive-deps

  // 切换数据源筛选后重新拉取
  useEffect(() => {
    if (open && !fixedDataSource) loadJobs();
  }, [selectedDs]); // eslint-disable-line react-hooks/exhaustive-deps

  // 存在进行中的任务时轮询刷新，让记录状态自动更新
  useEffect(() => {
    if (!open) return;
    if (!jobs.some((j) => ACTIVE_STATUS.includes(j.status))) return;
    const timer = setInterval(() => loadJobs(true), 3000);
    return () => clearInterval(timer);
  }, [open, jobs, loadJobs]);

  const handleDeleteRecord = async (job: ImportJob) => {
    setDeletingId(job.id);
    try {
      await deleteImportRecord(job.id);
      // 本地移除，避免整表刷新；随后静默重拉一次，丢弃删除前已在途的旧列表响应
      setJobs((prev) => prev.filter((j) => j.id !== job.id));
      loadJobs(true);
      message.success('已删除加载记录（已导入的数据表不受影响）');
    } catch (err: any) {
      message.error(err?.message || '删除加载记录失败');
    } finally {
      setDeletingId(null);
    }
  };

  const fileNameOf = (job: ImportJob): string =>
    fileNames[job.fileUploadId] || `文件已删除（${shortId(job.fileUploadId)}）`;

  const dsNameOf = (job: ImportJob): string => {
    if (datasourceId) return datasourceName || dsNameMap[job.datasourceId] || job.datasourceId;
    return dsNameMap[job.datasourceId] || job.datasourceId;
  };

  const filteredJobs = useMemo(() => {
    const kw = keyword.trim().toLowerCase();
    return jobs.filter((job) => {
      if (statusFilter !== 'all' && job.status !== statusFilter) return false;
      if (!kw) return true;
      return [
        fileNameOf(job),
        job.physicalTableName,
        dsNameOf(job),
        job.sheetName,
      ].some((v) => String(v || '').toLowerCase().includes(kw));
    });
  }, [jobs, keyword, statusFilter, fileNames, dsNameMap, datasourceId, datasourceName]); // eslint-disable-line react-hooks/exhaustive-deps

  const completedCount = jobs.filter((j) => j.status === 'COMPLETED').length;
  const failedCount = jobs.filter((j) => j.status === 'FAILED').length;
  const activeCount = jobs.filter((j) => ACTIVE_STATUS.includes(j.status)).length;

  const columns = [
    {
      title: '文件',
      key: 'file',
      ellipsis: true,
      render: (_: any, job: ImportJob) => (
        <Space size={4}>
          <FileExcelOutlined style={{ color: '#52c41a' }} />
          <Tooltip title={fileNameOf(job)}>
            <span>{fileNameOf(job)}</span>
          </Tooltip>
        </Space>
      ),
    },
    {
      title: '目标表',
      dataIndex: 'physicalTableName',
      key: 'physicalTableName',
      ellipsis: true,
      render: (name: string) => <Tag color="blue">{name}</Tag>,
    },
    ...(!fixedDataSource ? [{
      title: '数据源',
      key: 'datasource',
      width: 160,
      ellipsis: true,
      render: (_: any, job: ImportJob) => dsNameOf(job),
    }] : []),
    {
      title: '方式',
      key: 'mode',
      width: 100,
      render: (_: any, job: ImportJob) => (
        resolveMode(job.configJson) === 'append'
          ? <Tag color="orange">追加</Tag>
          : <Tag color="blue">创建新表</Tag>
      ),
    },
    {
      title: '状态',
      dataIndex: 'status',
      key: 'status',
      width: 100,
      render: (status: string) => {
        const meta = STATUS_META[status] || { label: status, color: 'default' };
        return <Tag color={meta.color}>{meta.label}</Tag>;
      },
    },
    {
      title: '导入行数',
      key: 'rows',
      width: 130,
      render: (_: any, job: ImportJob) => (
        job.totalRows > 0
          ? `${job.importedRows} / ${job.totalRows}`
          : `${job.importedRows} 行`
      ),
    },
    {
      title: '加载时间',
      key: 'createdAt',
      width: 170,
      render: (_: any, job: ImportJob) => formatTime(job.createdAt),
    },
    {
      title: '耗时',
      key: 'duration',
      width: 100,
      render: (_: any, job: ImportJob) => formatDuration(job),
    },
    {
      title: '备注',
      key: 'remark',
      width: 70,
      render: (_: any, job: ImportJob) => (
        job.status === 'FAILED' && job.errorMessage
          ? (
            <Tooltip title={job.errorMessage}>
              <WarningOutlined style={{ color: '#ff4d4f', cursor: 'help' }} />
            </Tooltip>
          )
          : '-'
      ),
    },
    {
      title: '操作',
      key: 'action',
      width: 80,
      render: (_: any, job: ImportJob) => {
        if (ACTIVE_STATUS.includes(job.status)) {
          return (
            <Tooltip title="进行中的任务请先取消，再删除记录">
              <span style={{ color: 'rgba(0,0,0,.25)' }}>—</span>
            </Tooltip>
          );
        }
        if (!canDeleteRecord) {
          return (
            <Tooltip title="只读用户不能删除加载记录">
              <span style={{ color: 'rgba(0,0,0,.25)' }}>—</span>
            </Tooltip>
          );
        }
        return (
          <Popconfirm
            title="删除这条加载记录？"
            description="仅删除记录，不会删除已导入的数据表；删除后不再据此记录提示重复加载。"
            okText="删除"
            cancelText="取消"
            okButtonProps={{ danger: true }}
            onConfirm={() => handleDeleteRecord(job)}
          >
            <Button
              type="link"
              size="small"
              danger
              icon={<DeleteOutlined />}
              loading={deletingId === job.id}
            >
              删除
            </Button>
          </Popconfirm>
        );
      },
    },
  ];

  return (
    <Modal
      title={
        <Space>
          <HistoryOutlined />
          <span>数据加载记录</span>
          {datasourceId && <Tag color="blue">{datasourceName || datasourceId}</Tag>}
        </Space>
      }
      open={open}
      onCancel={onClose}
      footer={null}
      width={1120}
      destroyOnClose
    >
      <Space style={{ width: '100%', marginBottom: 12 }} wrap>
        <Input.Search
          allowClear
          placeholder="搜索文件名 / 目标表"
          style={{ width: 260 }}
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
          onSearch={setKeyword}
        />
        <Select
          style={{ width: 130 }}
          value={statusFilter}
          onChange={setStatusFilter}
          options={[
            { value: 'all', label: '全部状态' },
            { value: 'COMPLETED', label: '成功' },
            { value: 'PROCESSING', label: '进行中' },
            { value: 'PENDING', label: '等待中' },
            { value: 'FAILED', label: '失败' },
            { value: 'CANCELLED', label: '已取消' },
          ]}
        />
        {!fixedDataSource && (
          <Select
            showSearch
            style={{ width: 200 }}
            value={selectedDs}
            onChange={setSelectedDs}
            optionFilterProp="label"
            options={[
              { value: 'all', label: '全部数据源' },
              ...datasources
                .slice()
                .sort((a, b) => String(a.name || '').localeCompare(String(b.name || '')))
                .map((ds) => ({ value: ds.id, label: ds.name || ds.id })),
            ]}
          />
        )}
        <Button icon={<ReloadOutlined />} loading={loading} onClick={() => loadJobs()}>刷新</Button>
        <Text type="secondary" style={{ fontSize: 12 }}>
          共 {jobs.length} 条{completedCount > 0 ? ` · 成功 ${completedCount}` : ''}
          {failedCount > 0 ? ` · 失败 ${failedCount}` : ''}
          {activeCount > 0 ? ` · 进行中 ${activeCount}` : ''}
        </Text>
        <Text type="secondary" style={{ fontSize: 12 }}>· 记录会定期自动清理（默认保留 30 天）</Text>
      </Space>

      {failedCount > 0 && statusFilter === 'all' && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 12 }}
          message="存在加载失败的文件，可查看「备注」列的错误信息，确认后重新加载。"
        />
      )}

      <Table
        dataSource={filteredJobs}
        columns={columns as any}
        rowKey="id"
        size="small"
        loading={loading}
        locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无加载记录" /> }}
        pagination={{
          defaultPageSize: 20,
          showSizeChanger: true,
          pageSizeOptions: ['10', '20', '50', '100'],
          showTotal: (total) => `共 ${total} 条`,
        }}
        scroll={{ x: 'max-content', y: 460 }}
      />
    </Modal>
  );
};

export default ImportHistoryModal;
