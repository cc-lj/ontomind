import React, { useState, useEffect } from 'react';
import {
  Card,
  Row,
  Col,
  Statistic,
  Button,
  Table,
  Tag,
  Modal,
  Form,
  Input,
  Select,
  InputNumber,
  Switch,
  Space,
  message,
  Popconfirm,
  Tooltip,
  Divider,
  Upload,
  Radio,
  Tabs,
  Progress,
  Typography,
} from 'antd';
import {
  CloudUploadOutlined,
  CloudDownloadOutlined,
  SettingOutlined,
  ReloadOutlined,
  DeleteOutlined,
  ClockCircleOutlined,
  DatabaseOutlined,
  FileZipOutlined,
  WarningOutlined,
  UndoOutlined,
  FolderOpenOutlined,
  UploadOutlined,
} from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import type { UploadFile } from 'antd/es/upload/interface';
import dayjs from 'dayjs';
import {
  BackupConfig,
  BackupRecord,
  BackupStats,
  BackupConfigRequest,
  RestoreRecord,
  getBackupConfig,
  saveBackupConfig,
  executeBackup,
  cancelBackup,
  getBackupStats,
  getBackupRecords,
  getBackupRecord,
  deleteBackupRecord,
  batchDeleteBackupRecords,
  restoreFromBackup,
  restoreFromUpload,
  getAvailableBackups,
  getRestoreRecords,
  deleteRestoreRecord,
  batchDeleteRestoreRecords,
  downloadBackup,
  streamRestoreProgress,
  streamBackupProgress,
  type RestoreLogEvent,
  type RestoreProgressEvent,
  type RestoreDoneEvent,
} from '@/api/backup';

const { Option } = Select;

const BackupManagement: React.FC = () => {
  const [stats, setStats] = useState<BackupStats | null>(null);
  const [records, setRecords] = useState<BackupRecord[]>([]);
  const [restoreRecords, setRestoreRecords] = useState<RestoreRecord[]>([]);
  const [loading, setLoading] = useState(false);
  const [selectedBackupKeys, setSelectedBackupKeys] = useState<React.Key[]>([]);
  const [selectedRestoreKeys, setSelectedRestoreKeys] = useState<React.Key[]>([]);
  const [restoreLoading, setRestoreLoading] = useState(false);
  const [executing, setExecuting] = useState(false);
  const [configModalVisible, setConfigModalVisible] = useState(false);
  const [restoreModalVisible, setRestoreModalVisible] = useState(false);
  const [selectedBackup, setSelectedBackup] = useState<BackupRecord | null>(null);
  const [config, setConfig] = useState<BackupConfig | null>(null);
  const [form] = Form.useForm();
  const [pagination, setPagination] = useState({ current: 1, pageSize: 10, total: 0 });
  const [restorePagination, setRestorePagination] = useState({ current: 1, pageSize: 10, total: 0 });
  const [availableBackups, setAvailableBackups] = useState<BackupRecord[]>([]);
  const [selectedBackupFileId, setSelectedBackupFileId] = useState<string>('');
  const [uploadedFile, setUploadedFile] = useState<File | null>(null);
  const watchedFrequency = Form.useWatch('scheduleFrequency', form);

  // 恢复进度状态
  const [restoreProgressVisible, setRestoreProgressVisible] = useState(false);
  const [restorePercent, setRestorePercent] = useState(0);
  const [restoreLogs, setRestoreLogs] = useState<RestoreLogEvent[]>([]);
  const [restoreRunning, setRestoreRunning] = useState(false);
  const logContainerRef = React.useRef<HTMLDivElement>(null);

  // 备份进度状态
  const [backupProgressVisible, setBackupProgressVisible] = useState(false);
  const [backupPercent, setBackupPercent] = useState(0);
  const [backupLogs, setBackupLogs] = useState<RestoreLogEvent[]>([]);
  const [backupRunning, setBackupRunning] = useState(false);
  const [runningBackupId, setRunningBackupId] = useState<string | null>(null);
  const backupLogRef = React.useRef<HTMLDivElement>(null);

  // 加载统计数据
  const loadStats = async () => {
    try {
      const data = await getBackupStats();
      setStats(data);
    } catch (error) {
      console.error('加载统计失败', error);
    }
  };

  // 加载备份记录
  const loadRecords = async (page = 0, size = 10) => {
    setLoading(true);
    try {
      const data = await getBackupRecords(page, size);
      setRecords(data.content);
      setPagination({
        current: page + 1,
        pageSize: size,
        total: data.totalElements,
      });
    } catch (error) {
      console.error('加载记录失败', error);
    } finally {
      setLoading(false);
    }
  };

  // 加载恢复记录
  const loadRestoreRecords = async (page = 0, size = 10) => {
    setRestoreLoading(true);
    try {
      const data = await getRestoreRecords(page, size);
      setRestoreRecords(data.content);
      setRestorePagination({
        current: page + 1,
        pageSize: size,
        total: data.totalElements,
      });
    } catch (error) {
      console.error('加载恢复记录失败', error);
    } finally {
      setRestoreLoading(false);
    }
  };

  // 加载配置
  const loadConfig = async () => {
    try {
      const data = await getBackupConfig();
      setConfig(data);
      if (data) {
        form.setFieldsValue(data);
      }
    } catch (error) {
      console.error('加载配置失败', error);
    }
  };

  // 加载备份库中的可用备份文件（新版本备份统一存储在 MinIO，与「已有备份」同源，
  // 不再扫描本地磁盘目录，避免只显示残留在磁盘上的旧备份）
  const loadLocalFiles = async () => {
    try {
      const backups = await getAvailableBackups();
      setAvailableBackups(backups.filter((b) => b.status === 'SUCCESS'));
    } catch (error) {
      console.error('加载备份文件列表失败', error);
    }
  };

  useEffect(() => {
    loadStats();
    loadRecords();
    loadRestoreRecords();
    loadConfig();
  }, []);

  // 频率切换时清理不相关的表单字段
  useEffect(() => {
    if (watchedFrequency !== 'CUSTOM') {
      form.setFieldValue('scheduleTimes', undefined);
    }
    if (watchedFrequency === 'CUSTOM') {
      form.setFieldValue('scheduleTime', undefined);
    }
  }, [watchedFrequency, form]);

  // 执行备份（异步 + SSE 进度）
  const [backupAbortController, setBackupAbortController] = useState<AbortController | null>(null);

  const handleExecuteBackup = async () => {
    setExecuting(true);
    try {
      const { backupId } = await executeBackup();
      setRunningBackupId(backupId);
      setBackupProgressVisible(true);
      setBackupRunning(true);
      setBackupPercent(0);
      setBackupLogs([]);

      const controller = streamBackupProgress(
        backupId,
        (log) => {
          setBackupLogs((prev) => [...prev, log]);
          setTimeout(() => {
            if (backupLogRef.current) {
              backupLogRef.current.scrollTop = backupLogRef.current.scrollHeight;
            }
          }, 100);
        },
        (progress) => {
          setBackupPercent(progress.percent);
        },
        (done) => {
          setBackupRunning(false);
          setBackupPercent(done.progress);
          if (done.status === 'success') {
            message.success('备份执行成功！');
          } else if (done.status === 'partial') {
            message.warning('备份部分成功，请检查详情');
          } else if (done.status === 'cancelled') {
            message.warning('备份已取消');
          } else {
            message.error('备份执行失败');
          }
          loadStats();
          loadRecords();
          setExecuting(false);
        },
        (error) => {
          setBackupRunning(false);
          setExecuting(false);
          message.error('备份失败: ' + error);
        },
      );
      setBackupAbortController(controller);
    } catch (error: any) {
      message.error(error.message || '备份执行失败');
      setExecuting(false);
    }
  };

  // 取消后轮询备份记录：后端在组件循环内检查取消标志，状态翻转需要一点时间，
  // 轮询直到状态不再是 RUNNING 再刷新列表，避免列表仍显示「执行中」。
  const pollBackupStatus = (backupId: string, attempt = 0) => {
    if (attempt >= 10) {
      loadRecords();
      loadStats();
      return;
    }
    getBackupRecord(backupId)
      .then((record) => {
        if (record && record.status !== 'RUNNING') {
          loadRecords();
          loadStats();
        } else {
          setTimeout(() => pollBackupStatus(backupId, attempt + 1), 1500);
        }
      })
      .catch(() => {
        setTimeout(() => pollBackupStatus(backupId, attempt + 1), 1500);
      });
  };

  // 保存配置
  const handleSaveConfig = async (values: BackupConfigRequest) => {
    try {
      await saveBackupConfig(values);
      message.success('配置保存成功');
      // 立即更新本地状态，不等 API 刷新
      if (values.scheduledEnabled !== undefined) {
        setStats((prev) => prev ? { ...prev, scheduledEnabled: values.scheduledEnabled } : prev);
      }
      setConfigModalVisible(false);
      loadConfig();
      loadStats();
    } catch (error: any) {
      message.error(error.message || '保存失败');
    }
  };

  // 删除备份
  const handleDeleteBackup = async (id: string) => {
    try {
      await deleteBackupRecord(id);
      message.success('删除成功');
      loadStats();
      loadRecords(pagination.current - 1, pagination.pageSize);
    } catch (error: any) {
      message.error(error.message || '删除失败');
    }
  };

  // 批量删除备份记录
  const handleBatchDeleteBackup = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedBackupKeys.length} 条备份记录吗？此操作不可恢复。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await batchDeleteBackupRecords(selectedBackupKeys as string[]);
          message.success(`成功删除 ${selectedBackupKeys.length} 条备份记录`);
          setSelectedBackupKeys([]);
          loadStats();
          loadRecords(pagination.current - 1, pagination.pageSize);
        } catch (error: any) {
          message.error(error.message || '批量删除失败');
        }
      },
    });
  };

  // 从备份恢复（异步 + SSE 进度）
  const [restoreAbortController, setRestoreAbortController] = useState<AbortController | null>(null);

  const handleRestoreFromRecord = async () => {
    if (!selectedBackup) return;

    try {
      // 触发异步恢复
      const { restoreId } = await restoreFromBackup(selectedBackup.id);
      setRestoreModalVisible(false); // 关闭恢复选择弹窗
      setRestoreProgressVisible(true); // 打开进度弹窗
      setRestoreRunning(true);
      setRestorePercent(0);
      setRestoreLogs([]);

      // 连接 SSE 流
      const controller = streamRestoreProgress(
        restoreId,
        (log) => {
          setRestoreLogs((prev) => [...prev, log]);
          // 自动滚动到底部
          setTimeout(() => {
            if (logContainerRef.current) {
              logContainerRef.current.scrollTop = logContainerRef.current.scrollHeight;
            }
          }, 100);
        },
        (progress) => {
          setRestorePercent(progress.percent);
        },
        (done) => {
          setRestoreRunning(false);
          setRestorePercent(done.progress);
          if (done.status === 'success') {
            message.success('恢复成功！');
          } else if (done.status === 'partial') {
            message.warning('恢复部分成功，请检查详情');
          } else {
            message.error('恢复失败');
          }
          loadRestoreRecords();
        },
        (error) => {
          setRestoreRunning(false);
          message.error('恢复失败: ' + error);
        },
      );
      setRestoreAbortController(controller);
    } catch (error: any) {
      message.error(error.message || '恢复失败');
    }
  };

  // 打开恢复弹窗：先立即展示弹窗，再异步加载本地备份列表，避免网络请求阻塞导致弹窗迟迟不出现
  const handleOpenRestoreModal = () => {
    setSelectedBackup(null);
    setSelectedBackupFileId('');
    setUploadedFile(null);
    setRestoreModalVisible(true);
    loadLocalFiles();
  };

  // 从备份库选择历史备份文件恢复（异步 + SSE 进度）
  const handleRestoreFromLocal = async () => {
    if (!selectedBackupFileId) {
      message.warning('请选择要恢复的备份文件');
      return;
    }

    try {
      const { restoreId } = await restoreFromBackup(selectedBackupFileId);
      setRestoreModalVisible(false);
      setRestoreProgressVisible(true);
      setRestoreRunning(true);
      setRestorePercent(0);
      setRestoreLogs([]);

      const controller = streamRestoreProgress(
        restoreId,
        (log) => {
          setRestoreLogs((prev) => [...prev, log]);
          setTimeout(() => {
            if (logContainerRef.current) {
              logContainerRef.current.scrollTop = logContainerRef.current.scrollHeight;
            }
          }, 100);
        },
        (progress) => {
          setRestorePercent(progress.percent);
        },
        (done) => {
          setRestoreRunning(false);
          setRestorePercent(done.progress);
          if (done.status === 'success') {
            message.success('恢复成功！');
          } else if (done.status === 'partial') {
            message.warning('恢复部分成功，请检查详情');
          } else {
            message.error('恢复失败');
          }
          loadRestoreRecords();
        },
        (error) => {
          setRestoreRunning(false);
          message.error('恢复失败: ' + error);
        },
      );
      setRestoreAbortController(controller);
    } catch (error: any) {
      message.error(error.message || '恢复失败');
    }
  };

  // 向恢复进度弹窗追加一条日志并自动滚动到底部
  const pushRestoreLog = (level: RestoreLogEvent['level'], message: string) => {
    setRestoreLogs((prev) => [...prev, { level, message, timestamp: new Date().toISOString() }]);
    setTimeout(() => {
      if (logContainerRef.current) {
        logContainerRef.current.scrollTop = logContainerRef.current.scrollHeight;
      }
    }, 100);
  };

  // 从上传文件恢复（异步 + SSE 进度）
  // 关键改进：点击「确认恢复」后立即打开进度弹窗，把「上传文件」这一前置阶段也纳入进度展示，
  // 避免大文件上传期间（约 30s）页面毫无反馈，用户误以为没生效而反复点击确认恢复。
  const handleRestoreFromUpload = async () => {
    if (!uploadedFile) {
      message.warning('请选择要上传的备份文件');
      return;
    }
    const fileName = uploadedFile.name;

    // 立即打开进度弹窗
    setRestoreModalVisible(false);
    setRestoreProgressVisible(true);
    setRestoreRunning(true);
    setRestorePercent(0);
    setRestoreLogs([]);

    // 上传阶段用独立的 AbortController，取消按钮可中断上传
    const uploadController = new AbortController();
    setRestoreAbortController(uploadController);

    try {
      // 阶段一：上传文件（进度条 0 → 10%）
      pushRestoreLog('info', `正在上传备份文件：${fileName}`);
      const { restoreId } = await restoreFromUpload(
        uploadedFile,
        (percent) => setRestorePercent(Math.round(percent * 0.1)),
        uploadController.signal,
      );
      pushRestoreLog('info', '文件上传完成，开始恢复数据...');

      // 阶段二：连接 SSE 展示服务端恢复进度（进度条 10 → 100%）
      const controller = streamRestoreProgress(
        restoreId,
        (log) => pushRestoreLog(log.level, log.message),
        (progress) => setRestorePercent(10 + Math.round(progress.percent * 0.9)),
        (done) => {
          setRestoreRunning(false);
          setRestorePercent(done.progress);
          if (done.status === 'success') {
            message.success('恢复成功！');
          } else if (done.status === 'partial') {
            message.warning('恢复部分成功，请检查详情');
          } else {
            message.error('恢复失败');
          }
          loadRestoreRecords();
        },
        (error) => {
          setRestoreRunning(false);
          message.error('恢复失败: ' + error);
        },
      );
      setRestoreAbortController(controller);
    } catch (error: any) {
      // 用户主动取消上传（点击「取消」触发 abort）
      if (error?.code === 'ERR_CANCELED' || error?.name === 'CanceledError' || error?.name === 'AbortError') {
        setRestoreRunning(false);
        return;
      }
      setRestoreRunning(false);
      message.error(error.message || '恢复失败');
    }
  };

  // 删除恢复记录
  const handleDeleteRestoreRecord = async (id: string) => {
    try {
      await deleteRestoreRecord(id);
      message.success('删除成功');
      loadRestoreRecords(restorePagination.current - 1, restorePagination.pageSize);
    } catch (error: any) {
      message.error(error.message || '删除失败');
    }
  };

  // 批量删除恢复记录
  const handleBatchDeleteRestore = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedRestoreKeys.length} 条恢复记录吗？此操作不可恢复。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await batchDeleteRestoreRecords(selectedRestoreKeys as string[]);
          message.success(`成功删除 ${selectedRestoreKeys.length} 条恢复记录`);
          setSelectedRestoreKeys([]);
          loadRestoreRecords(restorePagination.current - 1, restorePagination.pageSize);
        } catch (error: any) {
          message.error(error.message || '批量删除失败');
        }
      },
    });
  };

  // 状态颜色映射
  const statusColorMap: Record<string, string> = {
    SUCCESS: 'success',
    FAILED: 'error',
    RUNNING: 'processing',
    PARTIAL: 'warning',
    CANCELLED: 'default',
  };

  // 状态文本映射
  const statusTextMap: Record<string, string> = {
    SUCCESS: '成功',
    FAILED: '失败',
    RUNNING: '执行中',
    PARTIAL: '部分成功',
    CANCELLED: '已取消',
  };

  // 类型文本映射
  const typeTextMap: Record<string, string> = {
    MANUAL: '手动备份',
    SCHEDULED: '定时备份',
  };

  // 恢复来源文本映射
  const sourceTextMap: Record<string, string> = {
    BACKUP_RECORD: '已有备份',
    UPLOAD_FILE: '上传文件',
    LOCAL_FILE: '本地文件',
  };

  // 存储后端文本映射
  const storageTypeTextMap: Record<string, string> = {
    MINIO: 'MinIO',
    LOCAL: '本地',
  };

  // 格式化文件大小
  const formatFileSize = (bytes: number) => {
    if (!bytes) return '-';
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
    return `${(bytes / 1024 / 1024 / 1024).toFixed(2)} GB`;
  };

  // 格式化时长
  const formatDuration = (ms: number) => {
    if (!ms) return '-';
    if (ms < 1000) return `${ms}ms`;
    if (ms < 60000) return `${(ms / 1000).toFixed(1)}s`;
    return `${(ms / 60000).toFixed(1)}min`;
  };

  // 备份记录列定义
  const columns: ColumnsType<BackupRecord> = [
    {
      title: '备份时间',
      dataIndex: 'startTime',
      key: 'startTime',
      width: 180,
      render: (text) => text ? dayjs(text).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: '类型',
      dataIndex: 'type',
      key: 'type',
      width: 100,
      render: (type) => typeTextMap[type] || type,
    },
    {
      title: '状态',
      dataIndex: 'status',
      key: 'status',
      width: 100,
      render: (status) => (
        <Tag color={statusColorMap[status]}>{statusTextMap[status]}</Tag>
      ),
    },
    {
      title: '文件名',
      dataIndex: 'fileName',
      key: 'fileName',
      ellipsis: true,
    },
    {
      title: '存储后端',
      dataIndex: 'storageType',
      key: 'storageType',
      width: 100,
      render: (type) => (
        <Tag color={type === 'MINIO' ? 'blue' : 'default'}>
          {storageTypeTextMap[type] || '本地'}
        </Tag>
      ),
    },
    {
      title: '文件大小',
      dataIndex: 'fileSize',
      key: 'fileSize',
      width: 100,
      render: formatFileSize,
    },
    {
      title: '备份内容',
      key: 'components',
      width: 200,
      render: (_, record) => (
        <Space size="small">
          <Tooltip title={record.databaseSuccess == null ? '数据库未包含在备份中' : (record.databaseSuccess ? '数据库备份成功' : '数据库备份失败')}>
            <Tag color={record.databaseSuccess == null ? 'default' : (record.databaseSuccess ? 'success' : 'error')}>DB</Tag>
          </Tooltip>
          <Tooltip title={record.redisSuccess == null ? 'Redis未包含在备份中' : (record.redisSuccess ? 'Redis备份成功' : 'Redis备份失败')}>
            <Tag color={record.redisSuccess == null ? 'default' : (record.redisSuccess ? 'success' : 'error')}>Redis</Tag>
          </Tooltip>
          <Tooltip title={record.storageSuccess == null ? '文件存储未包含在备份中' : (record.storageSuccess ? '文件存储备份成功' : '文件存储备份失败')}>
            <Tag color={record.storageSuccess == null ? 'default' : (record.storageSuccess ? 'success' : 'error')}>存储</Tag>
          </Tooltip>
          <Tooltip title={record.tdb2Success == null ? 'TDB2未包含在备份中' : (record.tdb2Success ? 'TDB2备份成功' : 'TDB2备份失败')}>
            <Tag color={record.tdb2Success == null ? 'default' : (record.tdb2Success ? 'success' : 'error')}>TDB2</Tag>
          </Tooltip>
        </Space>
      ),
    },
    {
      title: '错误信息',
      dataIndex: 'errorMessage',
      key: 'errorMessage',
      width: 200,
      ellipsis: true,
      render: (text) => text ? (
        <Tooltip title={text}>
          <span style={{ color: '#ff4d4f' }}>{text}</span>
        </Tooltip>
      ) : '-',
    },
    {
      title: '耗时',
      dataIndex: 'durationMs',
      key: 'durationMs',
      width: 80,
      render: formatDuration,
    },
    {
      title: '操作',
      key: 'actions',
      width: 200,
      render: (_, record) => (
        <Space>
          {record.fileName && (
            <Tooltip title="下载备份文件">
              <Button
                type="link"
                size="small"
                icon={<CloudDownloadOutlined />}
                onClick={() => {
                  downloadBackup(record.id, record.fileName).catch((err) => {
                    message.error('下载失败: ' + (err?.message || '未知错误'));
                  });
                }}
              >
                下载
              </Button>
            </Tooltip>
          )}
          {record.status === 'SUCCESS' && (
            <Tooltip title="从备份恢复数据">
              <Button
                type="link"
                size="small"
                onClick={() => {
                  setSelectedBackup(record);
                  setRestoreModalVisible(true);
                }}
              >
                恢复
              </Button>
            </Tooltip>
          )}
          <Popconfirm
            title="确定删除此备份？"
            onConfirm={() => handleDeleteBackup(record.id)}
          >
            <Button type="link" size="small" danger>
              删除
            </Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  // 恢复记录列定义
  const restoreColumns: ColumnsType<RestoreRecord> = [
    {
      title: '恢复时间',
      dataIndex: 'startTime',
      key: 'startTime',
      width: 180,
      render: (text) => text ? dayjs(text).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: '来源',
      dataIndex: 'source',
      key: 'source',
      width: 100,
      render: (source) => <Tag color="blue">{sourceTextMap[source] || source}</Tag>,
    },
    {
      title: '状态',
      dataIndex: 'status',
      key: 'status',
      width: 100,
      render: (status) => (
        <Tag color={statusColorMap[status]}>{statusTextMap[status]}</Tag>
      ),
    },
    {
      title: '来源文件',
      dataIndex: 'sourceFileName',
      key: 'sourceFileName',
      ellipsis: true,
      render: (text) => text || '-',
    },
    {
      title: '恢复内容',
      key: 'components',
      width: 200,
      render: (_, record) => (
        <Space size="small">
          <Tooltip title="数据库">
            <Tag color={record.databaseSuccess ? 'success' : 'default'}>DB</Tag>
          </Tooltip>
          <Tooltip title="Redis">
            <Tag color={record.redisSuccess ? 'success' : 'default'}>Redis</Tag>
          </Tooltip>
          <Tooltip title="文件存储">
            <Tag color={record.storageSuccess ? 'success' : 'default'}>存储</Tag>
          </Tooltip>
          <Tooltip title="TDB2">
            <Tag color={record.tdb2Success ? 'success' : 'default'}>TDB2</Tag>
          </Tooltip>
        </Space>
      ),
    },
    {
      title: '耗时',
      dataIndex: 'durationMs',
      key: 'durationMs',
      width: 80,
      render: formatDuration,
    },
    {
      title: '错误信息',
      dataIndex: 'errorMessage',
      key: 'errorMessage',
      width: 200,
      ellipsis: true,
      render: (text) => text || '-',
    },
    {
      title: '操作',
      key: 'actions',
      width: 80,
      render: (_, record) => (
        <Popconfirm
          title="确定删除此恢复记录？"
          onConfirm={() => handleDeleteRestoreRecord(record.id)}
        >
          <Button type="link" size="small" danger>
            删除
          </Button>
        </Popconfirm>
      ),
    },
  ];

  return (
    <div style={{ padding: '0 0' }}>
      {/* Header */}
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: 16 }}>
        <div>
          <Typography.Title level={4} style={{ margin: 0 }}>备份恢复管理</Typography.Title>
          <Typography.Text type="secondary" style={{ fontSize: 13 }}>管理系统的备份与恢复操作，保障数据安全</Typography.Text>
        </div>
        <Space size={8}>
          <Typography.Text type="secondary">当前存储后端</Typography.Text>
          <Tag color={stats?.storageType === 'MINIO' ? 'blue' : 'default'}>
            {stats ? (storageTypeTextMap[stats.storageType || ''] || '本地') : '—'}
          </Tag>
        </Space>
      </div>

      {/* 统计卡片 */}
      <Row gutter={16} style={{ marginBottom: 24 }}>
        <Col span={4}>
          <Card>
            <Statistic
              title="总备份次数"
              value={stats?.totalBackups || 0}
              prefix={<DatabaseOutlined />}
            />
          </Card>
        </Col>
        <Col span={4}>
          <Card>
            <Statistic
              title="成功次数"
              value={stats?.successCount || 0}
              valueStyle={{ color: '#3f8600' }}
            />
          </Card>
        </Col>
        <Col span={4}>
          <Card>
            <Statistic
              title="失败次数"
              value={stats?.failedCount || 0}
              valueStyle={{ color: '#cf1322' }}
            />
          </Card>
        </Col>
        <Col span={4}>
          <Card>
            <Statistic
              title="总备份大小"
              value={stats?.totalSizeReadable || '0 B'}
              prefix={<FileZipOutlined />}
            />
          </Card>
        </Col>
        <Col span={4}>
          <Card>
            <Statistic
              title="上次备份"
              value={stats?.lastBackupTime ? dayjs(stats.lastBackupTime).format('MM-DD HH:mm') : '无'}
              suffix={stats?.lastBackupStatus && (
                <Tag color={statusColorMap[stats.lastBackupStatus]} style={{ marginLeft: 8 }}>
                  {statusTextMap[stats.lastBackupStatus]}
                </Tag>
              )}
            />
          </Card>
        </Col>
        <Col span={4}>
          <Card>
            <Statistic
              title="定时备份"
              value={stats?.scheduledEnabled ? '已启用' : '已禁用'}
              prefix={<ClockCircleOutlined />}
              valueStyle={{ color: stats?.scheduledEnabled ? '#1890ff' : '#999' }}
            />
          </Card>
        </Col>
      </Row>

      {/* 操作按钮 */}
      <Card style={{ marginBottom: 24 }}>
        <Space>
          <Button
            type="primary"
            icon={<CloudUploadOutlined />}
            onClick={handleExecuteBackup}
            loading={executing}
          >
            立即备份
          </Button>
          <Button
            icon={<UndoOutlined />}
            onClick={handleOpenRestoreModal}
          >
            恢复数据
          </Button>
          <Button
            icon={<SettingOutlined />}
            onClick={() => setConfigModalVisible(true)}
          >
            备份配置
          </Button>
          <Button
            icon={<ReloadOutlined />}
            onClick={() => {
              loadStats();
              loadRecords(pagination.current - 1, pagination.pageSize);
              loadRestoreRecords(restorePagination.current - 1, restorePagination.pageSize);
            }}
          >
            刷新
          </Button>
        </Space>
      </Card>

      {/* 备份/恢复记录标签页 */}
      <Card>
        <Tabs
          items={[
            {
              key: 'backup',
              label: '备份记录',
              children: (<>
                {selectedBackupKeys.length > 0 && (
                  <div style={{ marginBottom: 12 }}>
                    <Button danger icon={<DeleteOutlined />} onClick={handleBatchDeleteBackup}>
                      批量删除 ({selectedBackupKeys.length})
                    </Button>
                  </div>
                )}
                <Table
                  columns={columns}
                  dataSource={records}
                  rowKey="id"
                  loading={loading}
                  rowSelection={{
                    selectedRowKeys: selectedBackupKeys,
                    onChange: setSelectedBackupKeys,
                  }}
                  pagination={{
                    ...pagination,
                    showSizeChanger: true,
                    showQuickJumper: true,
                    showTotal: (total) => `共 ${total} 条记录`,
                    onChange: (page, pageSize) => loadRecords(page - 1, pageSize),
                  }}
                />
              </>),
            },
            {
              key: 'restore',
              label: '恢复记录',
              children: (<>
                {selectedRestoreKeys.length > 0 && (
                  <div style={{ marginBottom: 12 }}>
                    <Button danger icon={<DeleteOutlined />} onClick={handleBatchDeleteRestore}>
                      批量删除 ({selectedRestoreKeys.length})
                    </Button>
                  </div>
                )}
                <Table
                  columns={restoreColumns}
                  dataSource={restoreRecords}
                  rowKey="id"
                  loading={restoreLoading}
                  rowSelection={{
                    selectedRowKeys: selectedRestoreKeys,
                    onChange: setSelectedRestoreKeys,
                  }}
                  pagination={{
                    ...restorePagination,
                    showSizeChanger: true,
                    showQuickJumper: true,
                    showTotal: (total) => `共 ${total} 条记录`,
                    onChange: (page, pageSize) => loadRestoreRecords(page - 1, pageSize),
                  }}
                />
              </>),
            },
          ]}
        />
      </Card>

      {/* 配置弹窗 */}
      <Modal
        title="备份配置"
        open={configModalVisible}
        onCancel={() => setConfigModalVisible(false)}
        onOk={() => form.submit()}
        width={600}
      >
        <Form form={form} layout="vertical" onFinish={handleSaveConfig}>
          <Row gutter={16}>
            <Col span={24}>
              <Form.Item
                name="scheduledEnabled"
                label="启用定时备份"
                valuePropName="checked"
              >
                <Switch />
              </Form.Item>
            </Col>
          </Row>

          <Row gutter={16}>
            <Col span={12}>
              <Form.Item name="scheduleFrequency" label="备份频率">
                <Select>
                  <Option value="DAILY">每天</Option>
                  <Option value="WEEKLY">每周</Option>
                  <Option value="MONTHLY">每月</Option>
                  <Option value="MANUAL">仅手动</Option>
                  <Option value="CUSTOM">自定义（多时段）</Option>
                </Select>
              </Form.Item>
            </Col>
            <Col span={12}>
              {watchedFrequency === 'CUSTOM' ? (
                <Form.Item
                  name="scheduleTimes"
                  label="备份时间（多时段）"
                  rules={[{ required: true, message: '请输入备份时段' }]}
                >
                  <Input placeholder="例如: 02:00,14:00,22:00" />
                </Form.Item>
              ) : (watchedFrequency === 'MANUAL' || !watchedFrequency) ? null : (
                <Form.Item
                  name="scheduleTime"
                  label="备份时间"
                >
                  <Input placeholder="例如: 02:00" />
                </Form.Item>
              )}
            </Col>
          </Row>

          <Form.Item name="retentionDays" label="保留天数">
            <InputNumber min={1} max={365} style={{ width: '100%' }} />
          </Form.Item>

          <Divider>备份内容</Divider>

          <Row gutter={16}>
            <Col span={12}>
              <Form.Item name="includeDatabase" label="数据库" valuePropName="checked">
                <Switch />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="includeRedis" label="Redis缓存" valuePropName="checked">
                <Switch />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="includeStorage" label="文件存储" valuePropName="checked">
                <Switch />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="includeTdb2" label="TDB2三元组" valuePropName="checked">
                <Switch />
              </Form.Item>
            </Col>
          </Row>
        </Form>
      </Modal>

      {/* 恢复弹窗 */}
      <Modal
        title={
          <span>
            <WarningOutlined style={{ color: '#faad14', marginRight: 8 }} />
            数据恢复
          </span>
        }
        open={restoreModalVisible}
        onCancel={() => setRestoreModalVisible(false)}
        footer={null}
        width={640}
      >
        {selectedBackup ? (
          // 从已有备份记录恢复
          <div>
            <p>确定要从以下备份恢复数据吗？</p>
            <Card size="small" style={{ marginTop: 16 }}>
              <p><strong>备份时间：</strong>{dayjs(selectedBackup.startTime).format('YYYY-MM-DD HH:mm:ss')}</p>
              <p><strong>文件大小：</strong>{formatFileSize(selectedBackup.fileSize)}</p>
              <p><strong>备份内容：</strong></p>
              <Space>
                {selectedBackup.databaseSuccess && <Tag color="success">数据库</Tag>}
                {selectedBackup.redisSuccess && <Tag color="success">Redis</Tag>}
                {selectedBackup.storageSuccess && <Tag color="success">文件存储</Tag>}
                {selectedBackup.tdb2Success && <Tag color="success">TDB2</Tag>}
              </Space>
            </Card>
            <p style={{ color: '#ff4d4f', marginTop: 16 }}>
              <WarningOutlined /> 注意：恢复操作将覆盖当前数据，请谨慎操作！
            </p>
            <div style={{ textAlign: 'right', marginTop: 16 }}>
              <Space>
                <Button onClick={() => setRestoreModalVisible(false)}>取消</Button>
                <Button type="primary" danger onClick={handleRestoreFromRecord}>
                  确认恢复
                </Button>
              </Space>
            </div>
          </div>
        ) : (
          // 选择恢复方式
          <Tabs
            items={[
              {
                key: 'local',
                label: (
                  <span>
                    <FolderOpenOutlined /> 从备份目录
                  </span>
                ),
                children: (
                  <div>
                    <p style={{ color: '#666', marginBottom: 16 }}>
                      从 MinIO 备份库选择历史备份文件进行恢复
                    </p>
                    {availableBackups.length > 0 ? (
                      <Select
                        style={{ width: '100%' }}
                        placeholder="请选择备份文件"
                        value={selectedBackupFileId || undefined}
                        onChange={setSelectedBackupFileId}
                        showSearch
                        optionFilterProp="label"
                      >
                        {availableBackups.map((backup) => (
                          <Option
                            key={backup.id}
                            value={backup.id}
                            label={`${backup.fileName || backup.id} ${dayjs(backup.startTime).format('YYYY-MM-DD HH:mm:ss')}`}
                          >
                            {backup.fileName || backup.id} · {dayjs(backup.startTime).format('YYYY-MM-DD HH:mm:ss')}
                          </Option>
                        ))}
                      </Select>
                    ) : (
                      <p style={{ color: '#999' }}>没有可用的备份文件</p>
                    )}
                    <p style={{ color: '#ff4d4f', marginTop: 16 }}>
                      <WarningOutlined /> 注意：恢复操作将覆盖当前数据，请谨慎操作！
                    </p>
                    <div style={{ textAlign: 'right', marginTop: 16 }}>
                      <Space>
                        <Button onClick={() => setRestoreModalVisible(false)}>取消</Button>
                        <Button
                          type="primary"
                          danger
                          onClick={handleRestoreFromLocal}
                          disabled={!selectedBackupFileId}
                        >
                          确认恢复
                        </Button>
                      </Space>
                    </div>
                  </div>
                ),
              },
              {
                key: 'upload',
                label: (
                  <span>
                    <UploadOutlined /> 上传备份文件
                  </span>
                ),
                children: (
                  <div>
                    <p style={{ color: '#666', marginBottom: 16 }}>
                      上传备份文件（.zip 格式）进行恢复
                    </p>
                    <Upload
                      beforeUpload={(file) => {
                        setUploadedFile(file);
                        return false;
                      }}
                      onRemove={() => setUploadedFile(null)}
                      maxCount={1}
                      accept=".zip"
                    >
                      <Button icon={<UploadOutlined />}>选择备份文件</Button>
                    </Upload>
                    {uploadedFile && (
                      <p style={{ color: '#52c41a', marginTop: 8 }}>
                        已选择：{uploadedFile.name}
                      </p>
                    )}
                    <p style={{ color: '#ff4d4f', marginTop: 16 }}>
                      <WarningOutlined /> 注意：恢复操作将覆盖当前数据，请谨慎操作！
                    </p>
                    <div style={{ textAlign: 'right', marginTop: 16 }}>
                      <Space>
                        <Button onClick={() => setRestoreModalVisible(false)}>取消</Button>
                        <Button
                          type="primary"
                          danger
                          onClick={handleRestoreFromUpload}
                          disabled={!uploadedFile}
                        >
                          确认恢复
                        </Button>
                      </Space>
                    </div>
                  </div>
                ),
              },
            ]}
          />
        )}
      </Modal>

      {/* 恢复进度弹窗 */}
      <Modal
        title="恢复进度"
        open={restoreProgressVisible}
        footer={restoreRunning ? (
          <Button onClick={() => {
            restoreAbortController?.abort();
            setRestoreRunning(false);
          }}>取消</Button>
        ) : (
          <Button onClick={() => {
            setRestoreProgressVisible(false);
            loadRestoreRecords();
          }}>关闭</Button>
        )}
        closable={!restoreRunning}
        maskClosable={false}
        width={600}
      >
        <div style={{ marginBottom: 16 }}>
          <Progress percent={Math.round(restorePercent)} status={restoreRunning ? 'active' : 'success'} format={(p) => `${p}%`} />
        </div>
        <div
          ref={logContainerRef}
          style={{
            background: '#1e1e1e',
            color: '#d4d4d4',
            borderRadius: 8,
            padding: 12,
            height: 300,
            overflowY: 'auto',
            fontFamily: 'Consolas, Monaco, monospace',
            fontSize: 13,
            lineHeight: 1.7,
          }}
        >
          {restoreLogs.length === 0 && restoreRunning && (
            <div style={{ color: '#888' }}>等待服务器响应...</div>
          )}
          {restoreLogs.map((log, i) => (
            <div key={i} style={{
              color: log.level === 'error' ? '#f44747' : log.level === 'warn' ? '#e2b714' : '#4ec9b0',
            }}>
              [{log.timestamp?.substring(11, 19) || '--:--:--'}] {log.message}
            </div>
          ))}
        </div>
      </Modal>

      {/* 备份进度弹窗 */}
      <Modal
        title="备份进度"
        open={backupProgressVisible}
        footer={backupRunning ? (
          <Button onClick={async () => {
            backupAbortController?.abort();
            setBackupRunning(false);
            setExecuting(false);
            if (runningBackupId) {
              try {
                const cancelled = await cancelBackup(runningBackupId);
                if (cancelled) {
                  message.info('已请求取消备份');
                  pollBackupStatus(runningBackupId);
                } else {
                  message.warning('备份任务已结束，无需取消');
                  loadRecords();
                }
              } catch {
                // 取消请求失败不影响前端关闭进度弹窗
                loadRecords();
              }
            }
          }}>取消</Button>
        ) : (
          <Button onClick={() => {
            setBackupProgressVisible(false);
          }}>关闭</Button>
        )}
        closable={!backupRunning}
        maskClosable={false}
        width={600}
      >
        <div style={{ marginBottom: 16 }}>
          <Progress percent={Math.round(backupPercent)} status={backupRunning ? 'active' : 'success'} format={(p) => `${p}%`} />
        </div>
        <div
          ref={backupLogRef}
          style={{
            background: '#1e1e1e',
            color: '#d4d4d4',
            borderRadius: 8,
            padding: 12,
            height: 300,
            overflowY: 'auto',
            fontFamily: 'Consolas, Monaco, monospace',
            fontSize: 13,
            lineHeight: 1.7,
          }}
        >
          {backupLogs.length === 0 && backupRunning && (
            <div style={{ color: '#888' }}>等待服务器响应...</div>
          )}
          {backupLogs.map((log, i) => (
            <div key={i} style={{
              color: log.level === 'error' ? '#f44747' : log.level === 'warn' ? '#e2b714' : '#4ec9b0',
            }}>
              [{log.timestamp?.substring(11, 19) || '--:--:--'}] {log.message}
            </div>
          ))}
        </div>
      </Modal>
    </div>
  );
};

export default BackupManagement;
