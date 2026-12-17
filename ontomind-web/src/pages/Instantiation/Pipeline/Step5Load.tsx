import React, { useState, useEffect, useCallback, useRef } from 'react';
import {
  Button, Space, message, Spin, Alert, Typography, Card,
  Progress, Statistic, Row, Col, Result, Radio,
  Input, Descriptions, Tag, Switch,
} from 'antd';
import {
  CloudUploadOutlined, ArrowLeftOutlined, CheckCircleOutlined,
  ThunderboltOutlined, ReloadOutlined, LinkOutlined,
  LoadingOutlined, GlobalOutlined, SearchOutlined,
  CopyOutlined, StopOutlined,
} from '@ant-design/icons';
import { getPipelineTask, loadToJena, getLoadStatus, streamLoadLogs, executeSparqlQuery, cancelPipelineJob, getTtlInfo } from '@/api/instantiation';
import type { TtlInfo } from '@/api/instantiation';
import { normalizePipelineMode } from '@/types/instantiation';
import type { PipelineTask } from '@/types/instantiation';
import { copyToClipboard } from '@/utils/clipboard';

const { Text, Title } = Typography;

interface Step5Props {
  taskId: string;
  onPrev: () => void;
  onComplete: () => void;
  /** 当前激活步骤与自身步骤号：从 Step3 重新生成后回到 Step5 时刷新就绪状态 */
  currentStep?: number;
  stepIndex?: number;
}

type Phase = 'ready' | 'loading' | 'done' | 'error' | 'cancelled';

interface LogEntry {
  timestamp: number;
  level: string;
  message: string;
}

const LOG_LEVEL_COLORS: Record<string, string> = {
  info: '#1890ff',
  warn: '#faad14',
  error: '#ff4d4f',
  success: '#52c41a',
};

// 日志最多缓存条数，超出后丢弃最早日志，避免海量日志渲染 DOM 造成浏览器卡顿
const MAX_LOG_ENTRIES = 500;

const formatTime = (ts: number) => {
  const d = new Date(ts * 1000);
  return d.toLocaleTimeString('zh-CN', { hour12: false });
};

const Step5Load: React.FC<Step5Props> = ({ taskId, onPrev, onComplete, currentStep, stepIndex }) => {
  const [task, setTask] = useState<PipelineTask | null>(null);
  const [fetchLoading, setFetchLoading] = useState(false);
  const [phase, setPhase] = useState<Phase>('ready');
  // TTL 就绪状态：未生成实例 TTL 或生成进行中时禁止加载（后端同样有硬闸门）
  const [ttlInfo, setTtlInfo] = useState<TtlInfo | null>(null);

  // 配置
  const [overwrite, setOverwrite] = useState(false);
  const [fusekiBaseUrl, setFusekiBaseUrl] = useState('http://localhost:3030');
  const [shaclEnabled, setShaclEnabled] = useState(false);
  const [shaclMode, setShaclMode] = useState<'sync' | 'async'>('sync');

  // 异步任务
  const [jobId, setJobId] = useState<string | null>(null);
  const [loadProgress, setLoadProgress] = useState(0);
  const [loadMessage, setLoadMessage] = useState('');
  const [triplesCount, setTriplesCount] = useState(0);
  const [tdbPath, setTdbPath] = useState('');
  const [fusekiEndpoint, setFusekiEndpoint] = useState('');
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const pollRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const stopRef = useRef(false); // 用户已请求停止：让进行中的轮询短路
  const execTokenRef = useRef(0); // 执行代次：停止/重跑时自增，避免旧的 handleLoad 完成后覆盖新一轮状态

  // 日志（限制缓存条数，避免海量日志导致浏览器卡顿）
  const [logs, setLogs] = useState<LogEntry[]>([]);
  const [showLogs, setShowLogs] = useState(false);
  const [totalLogCount, setTotalLogCount] = useState(0);
  const logContainerRef = useRef<HTMLDivElement>(null);
  const logStreamRef = useRef<{ close: () => void } | null>(null);
  const pendingLogsRef = useRef<LogEntry[]>([]);
  const logFlushTimerRef = useRef<number | null>(null);
  const showLogsRef = useRef(false);

  // 日志清空/定时器清理
  const clearLogFlush = () => {
    if (logFlushTimerRef.current !== null) {
      clearTimeout(logFlushTimerRef.current);
      logFlushTimerRef.current = null;
    }
  };

  // 批量入队日志：100ms 合并刷新一次，且最多保留 MAX_LOG_ENTRIES 条，
  // 避免海量日志逐条 setState / 渲染 DOM 造成浏览器卡顿
  const enqueueLog = useCallback((log: LogEntry) => {
    // 关闭日志展示时直接丢弃，前端不累计任何日志，避免海量日志导致浏览器卡死
    if (!showLogsRef.current) return;
    pendingLogsRef.current.push(log);
    if (logFlushTimerRef.current === null) {
      logFlushTimerRef.current = window.setTimeout(() => {
        logFlushTimerRef.current = null;
        const batch = pendingLogsRef.current;
        pendingLogsRef.current = [];
        if (batch.length === 0) return;
        setTotalLogCount((c) => c + batch.length);
        setLogs((prev) => {
          const next = prev.concat(batch);
          return next.length > MAX_LOG_ENTRIES
            ? next.slice(next.length - MAX_LOG_ENTRIES)
            : next;
        });
      }, 100);
    }
  }, []);

  // 保持 showLogsRef 与 showLogs 同步，供 enqueueLog 在回调中读取最新值
  useEffect(() => {
    showLogsRef.current = showLogs;
  }, [showLogs]);

  // SPARQL 测试查询
  const [testQuery, setTestQuery] = useState('SELECT * WHERE { ?s ?p ?o } LIMIT 10');
  const [queryResult, setQueryResult] = useState<any>(null);
  const [querying, setQuerying] = useState(false);

  const fetchTask = useCallback(async () => {
    setFetchLoading(true);
    try {
      const taskData = await getPipelineTask(taskId);
      setTask(taskData);
      if (taskData.fusekiEndpoint) {
        setFusekiEndpoint(taskData.fusekiEndpoint);
        setPhase('done');
      }
    } catch {
      message.error('获取任务数据失败');
    }
    setFetchLoading(false);
  }, [taskId]);

  const fetchTtlInfo = useCallback(async () => {
    try {
      const info = await getTtlInfo(taskId);
      setTtlInfo(info);
    } catch {
      // 状态探测失败不阻断页面，后端加载闸门会给出明确错误
      setTtlInfo(null);
    }
  }, [taskId]);

  // taskId 变更时重置执行状态（进入不同任务时清空旧日志和进度）
  useEffect(() => {
    stopRef.current = false;
    setTtlInfo(null);
    setLogs([]);
    setShowLogs(false);
    setTotalLogCount(0);
    pendingLogsRef.current = [];
    clearLogFlush();
    setPhase('ready');
    setLoadProgress(0);
    setLoadMessage('');
    setErrorMsg(null);
    setJobId(null);
    setTriplesCount(0);
    setTdbPath('');
    setFusekiEndpoint('');
    setQueryResult(null);
    if (pollRef.current) clearInterval(pollRef.current);
    if (logStreamRef.current) {
      logStreamRef.current.close();
      logStreamRef.current = null;
    }
  }, [taskId]);

  // 重新进入 Step5（如从 Step3 生成后返回）时刷新就绪状态。
  // 不在这里调 fetchTask：它会按 fusekiEndpoint 把 phase 改回 done，覆盖用户当前的失败/取消视图。
  useEffect(() => {
    if (currentStep !== undefined && stepIndex !== undefined && currentStep === stepIndex) {
      fetchTtlInfo();
    }
  }, [currentStep]);

  useEffect(() => {
    fetchTask();
    fetchTtlInfo();
    return () => {
      if (pollRef.current) clearInterval(pollRef.current);
      if (logStreamRef.current) {
        logStreamRef.current.close();
        logStreamRef.current = null;
      }
      clearLogFlush();
    };
  }, [fetchTask, fetchTtlInfo]);

  const startPolling = (id: string) => {
    if (pollRef.current) clearInterval(pollRef.current);
    pollRef.current = setInterval(async () => {
      try {
        const status = await getLoadStatus(id);
        if (status.progress !== undefined && status.progress >= 0) setLoadProgress(status.progress);
        if (status.message) setLoadMessage(status.message);

        if (status.status === 'success') {
          if (pollRef.current) clearInterval(pollRef.current);
          setTriplesCount(status.triplesCount || status.triples_count || 0);
          setTdbPath(status.tdbPath || status.tdb_path || '');
          setFusekiEndpoint(status.fusekiEndpoint || status.fuseki_endpoint || '');
          setPhase('done');
          message.success('Jena加载完成');
        } else if (status.status === 'cancelled') {
          if (pollRef.current) clearInterval(pollRef.current);
          setPhase('cancelled');
          message.warning('任务已取消');
        } else if (status.status === 'failed') {
          if (pollRef.current) clearInterval(pollRef.current);
          setPhase('error');
          setErrorMsg(status.error || '加载失败');
          // 失败时自动打开执行日志：错误汇总/失败明细都在日志末尾，不能因为切到错误页就看不到
          setShowLogs(true);
          message.error('加载失败');
        }
      } catch { /* ignore polling errors */ }
    }, 2000);
  };

  const startLogStream = (id: string) => {
    // 关闭上一个日志流（如果存在），为新的jobId创建全新流
    if (logStreamRef.current) {
      logStreamRef.current.close();
      logStreamRef.current = null;
    }
    const { close } = streamLoadLogs(id, {
      onLog: enqueueLog,
      onDone: () => {
        // 不在此处关闭流，让后端异步推理日志继续推送
      },
      onError: () => {
        // error handled by polling
      },
    });
    logStreamRef.current = { close };
  };

  // 根据"在线展示日志"开关控制日志流生命周期：
  // 关闭时断开 SSE 连接，后端停止向前台推送日志；打开时（重）建连接，
  // 后端仅从当前末尾推送新日志，不回放历史
  useEffect(() => {
    if (jobId && showLogs) {
      clearLogFlush();
      pendingLogsRef.current = [];
      startLogStream(jobId);
    } else {
      clearLogFlush();
      pendingLogsRef.current = [];
      if (logStreamRef.current) {
        logStreamRef.current.close();
        logStreamRef.current = null;
      }
    }
    return () => {
      clearLogFlush();
      pendingLogsRef.current = [];
      if (logStreamRef.current) {
        logStreamRef.current.close();
        logStreamRef.current = null;
      }
    };
  }, [jobId, showLogs]);

  // 日志自动滚动
  useEffect(() => {
    if (logContainerRef.current) {
      logContainerRef.current.scrollTop = logContainerRef.current.scrollHeight;
    }
  }, [logs, showLogs]);

  // 日志输出区域（加载中/完成/失败/取消四个阶段复用，保证加载失败时日志不消失）
  const renderLogOutput = (emptyText = '暂无执行日志', maxHeight = 320) => (
    <div
      ref={logContainerRef}
      style={{
        background: '#1e1e1e',
        borderRadius: 6,
        padding: '12px 16px',
        maxHeight,
        overflowY: 'auto',
        fontFamily: "'Cascadia Code', 'Fira Code', 'Consolas', 'Menlo', monospace",
        fontSize: 13,
        lineHeight: '22px',
      }}
    >
      {logs.length > 0 ? (
        logs.map((entry, idx) => (
          <div key={idx} style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
            <span style={{ color: '#666', marginRight: 8 }}>
              {formatTime(entry.timestamp)}
            </span>
            <span
              style={{
                color: LOG_LEVEL_COLORS[entry.level] || '#999',
                marginRight: 8,
                fontWeight: entry.level === 'error' ? 'bold' : 'normal',
              }}
            >
              [{entry.level.toUpperCase()}]
            </span>
            <span style={{ color: '#ccc' }}>{entry.message}</span>
          </div>
        ))
      ) : (
        <Text type="secondary" style={{ color: '#888' }}>{emptyText}</Text>
      )}
    </div>
  );

  const handleLoad = async () => {
    if (ttlInfo && !(ttlInfo.loadable ?? ttlInfo.ready)) {
      message.warning(ttlInfo.readyReason || '尚未生成实例 TTL，请先完成 Step3 实例生成');
      return;
    }
    if (ttlInfo?.busy) {
      message.warning('实例生成进行中，请等待完成后再加载');
      return;
    }
    const token = ++execTokenRef.current;
    stopRef.current = false;
    setPhase('loading');
    setLoadProgress(0);
    setLoadMessage('');
    setErrorMsg(null);
    setLogs([]);
    setTotalLogCount(0);
    pendingLogsRef.current = [];
    clearLogFlush();
    try {
      const result = await loadToJena({
        taskId,
        overwrite,
        fusekiBaseUrl,
        shaclEnabled,
        shaclMode,
        recordExecutionLog: true,
      });
      if (execTokenRef.current !== token) {
        // 请求期间用户已停止或重新加载
        if (stopRef.current) {
          if (result.jobId) {
            setJobId(result.jobId);
            cancelPipelineJob(result.jobId).catch(() => {});
          }
          setPhase('cancelled');
        }
        return;
      }
      if (result.status === 'success') {
        // 同步返回成功（兼容旧逻辑）
        setPhase('done');
        setTriplesCount(result.triplesCount || 0);
        setFusekiEndpoint(result.fusekiEndpoint || '');
        message.success('已成功加载到Jena TDB2');
      } else if (result.status === 'failed') {
        setPhase('error');
        setErrorMsg(result.error || '加载失败');
        setShowLogs(true);
        message.error(result.error || '加载失败');
      } else if (result.jobId) {
        setJobId(result.jobId);
        startPolling(result.jobId);
      } else {
        setPhase('error');
        setErrorMsg('未知错误');
        setShowLogs(true);
        message.error('加载失败');
      }
    } catch {
      if (execTokenRef.current !== token) return;
      setPhase('error');
      setErrorMsg('加载请求失败');
      setShowLogs(true);
      message.error('加载失败');
    }
  };

  const handleTestQuery = async () => {
    setQuerying(true);
    try {
      const result = await executeSparqlQuery(taskId, testQuery);
      setQueryResult(result);
    } catch {
      message.error('SPARQL查询失败');
    }
    setQuerying(false);
  };

  const handleRetry = () => {
    execTokenRef.current++;
    stopRef.current = false;
    setPhase('ready');
    setLoadProgress(0);
    setLoadMessage('');
    setErrorMsg(null);
    setJobId(null);
    setLogs([]);
    setTotalLogCount(0);
    pendingLogsRef.current = [];
    clearLogFlush();
    if (pollRef.current) clearInterval(pollRef.current);
    if (logStreamRef.current) {
      logStreamRef.current.close();
      logStreamRef.current = null;
    }
    setQueryResult(null);
    // 失败/取消期间 TTL 可能已被重新生成或编辑，回到 ready 前刷新就绪状态
    fetchTtlInfo();
  };

  const handleStop = async () => {
    execTokenRef.current++;
    stopRef.current = true;
    if (pollRef.current) clearInterval(pollRef.current);
    if (logStreamRef.current) {
      logStreamRef.current.close();
      logStreamRef.current = null;
    }
    setPhase('cancelled');
    message.warning('已停止执行');
    if (jobId) {
      try { await cancelPipelineJob(jobId); } catch { /* 忽略取消接口错误 */ }
    }
  };

  const handleCopyEndpoint = () => {
    copyToClipboard(fusekiEndpoint);
    message.success('端点地址已复制');
  };

  return (
    <Spin spinning={fetchLoading}>
      <Alert
        message={
          task
            ? `第五步：加载到Jena TDB2 — ${task.tenantName || task.tenantId} / ${task.instanceName || task.instanceId || '未命名实例'}`
            : '第五步：加载到Jena TDB2并启动Fuseki'
        }
        description={(() => {
          const m = normalizePipelineMode(task?.mode);
          const inst = task?.instanceName || task?.instanceId || '未命名实例';
          if (phase === 'ready') {
            if (m === 'db_only') {
              return `根据AI映射配置，直接从数据库读取数据并加载到本体实例"${inst}"，通过Fuseki提供SPARQL查询服务。`;
            }
            return `将生成的TTL文件加载到Jena TDB2本体实例"${inst}"，并通过Fuseki提供SPARQL查询服务。`;
          }
          if (phase === 'loading') return '正在将数据加载到Jena TDB2，请稍候...';
          if (phase === 'done') return '加载成功！可通过Fuseki SPARQL端点查询知识图谱数据。';
          if (phase === 'cancelled') return '加载已停止，当前作业已被取消。';
          return '加载失败，请检查错误信息。';
        })()}
        type={phase === 'error' ? 'error' : phase === 'cancelled' ? 'warning' : 'info'}
        showIcon
        style={{ marginBottom: 16 }}
      />

      {/* 就绪状态 */}
      {phase === 'ready' && (
        <>
          {ttlInfo && !ttlInfo.ready && !ttlInfo.loadable && (
            <Alert
              type="warning"
              showIcon
              style={{ marginBottom: 16 }}
              message="尚未生成实例 TTL"
              description={ttlInfo.readyReason || '请先完成 Step3 实例生成，再执行加载。'}
              action={<Button size="small" onClick={onPrev}>返回上一步</Button>}
            />
          )}
          {ttlInfo && !ttlInfo.ready && ttlInfo.loadable && (
            <Alert
              type="info"
              showIcon
              style={{ marginBottom: 16 }}
              message="将从 TDB2 反导后重新加载"
              description="未找到磁盘 TTL 工件（历史加载或一键执行任务），加载时会先从命名图反导合成 TTL。"
            />
          )}
          {ttlInfo?.busy && (
            <Alert
              type="info"
              showIcon
              style={{ marginBottom: 16 }}
              message="实例生成进行中"
              description="生成完成前不能加载，避免把上次生成结果写入实例库。"
            />
          )}
          {ttlInfo?.stale && ttlInfo.ready && (
            <Alert
              type="warning"
              showIcon
              style={{ marginBottom: 16 }}
              message="映射已变更，当前 TTL 是上次生成结果"
              description="如需加载最新映射，请先返回 Step3 重新生成实例。"
            />
          )}
          <Card title="加载配置" size="small" style={{ marginBottom: 16 }}>
            <Row gutter={24}>
              <Col span={12}>
                <Text strong>加载模式</Text>
                <div style={{ marginTop: 4 }}>
                  <Radio.Group
                    value={overwrite}
                    onChange={e => setOverwrite(e.target.value)}
                    optionType="button"
                    buttonStyle="solid"
                  >
                    <Radio.Button value={false}>增量添加</Radio.Button>
                    <Radio.Button value={true}>覆盖已有数据</Radio.Button>
                  </Radio.Group>
                </div>
                <Text type="secondary" style={{ fontSize: 12, display: 'block', marginTop: 8 }}>
                  {overwrite
                    ? '覆盖模式将清除该本体实例的已有数据，重新写入。'
                    : '增量模式在现有数据基础上追加新三元组，同一本体实例可被多次流水线作业增量追加。'}
                </Text>
                {overwrite && (
                  <Alert
                    message="全量覆盖警示"
                    description="全量覆盖会先清空该本体实例中之前实例化的全部数据，再重新加载新数据。此操作不可撤销，请确认是否继续。"
                    type="warning"
                    showIcon
                    style={{ marginTop: 12 }}
                  />
                )}
              </Col>
              <Col span={12}>
                <Text strong>Fuseki 基础URL</Text>
                <Input
                  value={fusekiBaseUrl}
                  onChange={e => setFusekiBaseUrl(e.target.value)}
                  placeholder="http://fuseki:3030"
                  style={{ marginTop: 4 }}
                  prefix={<GlobalOutlined />}
                />
                <Text type="secondary" style={{ fontSize: 12, marginTop: 4 }}>
                  Fuseki SPARQL服务地址，通常为 http://hostname:3030
                </Text>
              </Col>
            </Row>
            <Row gutter={24} style={{ marginTop: 16 }}>
              <Col span={12}>
                <Text strong>SHACL 校验</Text>
                <div style={{ marginTop: 4 }}>
                  <Switch checked={shaclEnabled} onChange={setShaclEnabled} />
                  <Text style={{ marginLeft: 8 }}>{shaclEnabled ? '开启' : '关闭'}</Text>
                </div>
                <Text type="secondary" style={{ fontSize: 12, display: 'block', marginTop: 8 }}>
                  默认关闭；SHACL 实例级约束校验失败不阻断加载，仅标记告警。
                </Text>
              </Col>
              {shaclEnabled && (
                <Col span={12}>
                  <Text strong>校验模式</Text>
                  <div style={{ marginTop: 4 }}>
                    <Radio.Group
                      value={shaclMode}
                      onChange={e => setShaclMode(e.target.value)}
                      optionType="button"
                      buttonStyle="solid"
                    >
                      <Radio.Button value="sync">同步</Radio.Button>
                      <Radio.Button value="async">异步</Radio.Button>
                    </Radio.Group>
                  </div>
                  <Text type="secondary" style={{ fontSize: 12, display: 'block', marginTop: 8 }}>
                    同步：加载完成前完成校验；异步：校验跑后台线程，不阻塞加载完成。
                  </Text>
                </Col>
              )}
            </Row>
          </Card>

          <Card style={{ textAlign: 'center', padding: '30px 0' }}>
            <CloudUploadOutlined style={{ fontSize: 64, color: '#722ed1', marginBottom: 16 }} />
            <div style={{ marginBottom: 16 }}>
              <Title level={4}>准备加载数据到Jena TDB2</Title>
              <Text type="secondary">
                {normalizePipelineMode(task?.mode) === 'db_only'
                  ? '根据数据库映射配置直接生成三元组并加载到TDB2存储引擎，'
                  : '使用tdbloader命令将TTL文件加载到TDB2存储引擎，'}
                <br />
                并在Fuseki中创建对应的SPARQL查询数据集
              </Text>
            </div>
            <Row gutter={16} style={{ maxWidth: 800, margin: '0 auto 16px' }}>
              <Col span={6}><Statistic title="存储引擎" value="Jena TDB2" /></Col>
              <Col span={6}><Statistic title="规则推理" value="OxiRS" /></Col>
              <Col span={6}><Statistic title="查询服务" value="Fuseki 4.9" /></Col>
              <Col span={6}><Statistic title="SPARQL版本" value="1.1" /></Col>
            </Row>
            {task && (
              <div style={{ marginBottom: 16 }}>
                <Space size={8}>
                  <Tag color="blue">{task.tenantName || task.tenantId}</Tag>
                  <span style={{ color: '#999' }}>→</span>
                  <Tag color="purple">{task.instanceName || task.instanceId || '未命名实例'}</Tag>
                  {task.instanceGraphUri && (
                    <Tag color="geekblue" style={{ fontSize: 11 }}>{task.instanceGraphUri}</Tag>
                  )}
                </Space>
              </div>
            )}
            <div style={{ maxWidth: 600, margin: '0 auto 16px', textAlign: 'left' }}>
              <Text strong>在线展示日志：</Text>
              <Switch size="small" checked={showLogs} onChange={setShowLogs} style={{ marginLeft: 8 }} />
              <div style={{ marginTop: 8 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>
                  默认关闭；开启后将在执行过程中实时展示系统日志（日志量大时可能影响页面性能）。
                </Text>
              </div>
            </div>
            <Button
              type="primary"
              size="large"
              icon={<ThunderboltOutlined />}
              onClick={handleLoad}
              disabled={!!ttlInfo && (!(ttlInfo.loadable ?? ttlInfo.ready) || ttlInfo.busy)}
              title={ttlInfo && !(ttlInfo.loadable ?? ttlInfo.ready) ? (ttlInfo.readyReason || '尚未生成实例 TTL') : undefined}
            >
              开始加载
            </Button>
          </Card>
        </>
      )}

      {/* 加载中 */}
      {phase === 'loading' && (
        <Card>
          <div style={{ textAlign: 'center', padding: '20px 0 10px' }}>
            <LoadingOutlined style={{ fontSize: 48, color: '#722ed1', marginBottom: 16 }} />
            <Title level={4}>正在加载到Jena TDB2...</Title>
            <Progress percent={Math.round(Math.max(0, loadProgress))} status="active"
              style={{ maxWidth: 400, margin: '0 auto 16px' }} />
            <Text type="secondary">
              {loadMessage || `正在将数据写入本体实例"${task?.instanceName || task?.instanceId || '未命名实例'}"...`}
            </Text>
            <div style={{ marginTop: 24 }}>
              <Button danger icon={<StopOutlined />} onClick={handleStop}>
                停止
              </Button>
              <div style={{ marginTop: 8 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>
                  停止后当前作业将被取消，已写入的数据可能部分保留。
                </Text>
              </div>
            </div>
          </div>

          {/* 滚动日志输出区域 — 默认隐藏，打开"在线展示日志"开关后显示 */}
          <div style={{ marginTop: 16 }}>
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                marginBottom: 8,
              }}
            >
              <Text strong style={{ color: '#333' }}>执行日志</Text>
              <Space size={8}>
                <Text type="secondary" style={{ fontSize: 12 }}>
                  {totalLogCount > 0 ? `${totalLogCount.toLocaleString()} 条` : '等待中...'}
                </Text>
                <Text type="secondary" style={{ fontSize: 12 }}>在线展示日志</Text>
                <Switch size="small" checked={showLogs} onChange={setShowLogs} />
              </Space>
            </div>
            {showLogs && renderLogOutput(jobId ? '正在连接日志流，等待执行日志...' : '没有可查询的执行日志（作业未启动）')}
          </div>
        </Card>
      )}

      {/* 完成 */}
      {phase === 'done' && (
        <>
          <Result
            status="success"
            title="加载完成"
            subTitle="TTL数据已成功加载到Jena TDB2，Fuseki SPARQL查询端点已就绪"
            extra={
              <Button icon={<ReloadOutlined />} onClick={handleRetry}>
                重新加载
              </Button>
            }
          >
            <Descriptions bordered column={2} size="small" style={{ maxWidth: 600, margin: '0 auto 16px' }}>
              {task && (
                <Descriptions.Item label="目标本体实例" span={2}>
                  <Space size={8}>
                    <Tag color="blue">{task.tenantName || task.tenantId}</Tag>
                    <span>/</span>
                    <Tag color="purple">{task.instanceName || task.instanceId || '未命名实例'}</Tag>
                    {task.instanceGraphUri && (
                      <Tag color="geekblue" style={{ fontSize: 11 }}>{task.instanceGraphUri}</Tag>
                    )}
                  </Space>
                </Descriptions.Item>
              )}
              {triplesCount > 0 && (
                <Descriptions.Item label="加载三元组数">
                  <Tag color="blue">{triplesCount.toLocaleString()} 条</Tag>
                </Descriptions.Item>
              )}
              {tdbPath && (
                <Descriptions.Item label="TDB存储路径">
                  <Text code style={{ fontSize: 11 }}>{tdbPath}</Text>
                </Descriptions.Item>
              )}
              {fusekiEndpoint && (
                <Descriptions.Item label="SPARQL端点" span={2}>
                  <Space>
                    <a href={fusekiEndpoint} target="_blank" rel="noopener noreferrer">
                      <LinkOutlined /> {fusekiEndpoint}
                    </a>
                    <Button size="small" icon={<CopyOutlined />} onClick={handleCopyEndpoint}>复制</Button>
                  </Space>
                </Descriptions.Item>
              )}
            </Descriptions>
          </Result>

          {/* SPARQL 测试查询 */}
          <Card
            title={<Space><SearchOutlined /><span>SPARQL 测试查询</span></Space>}
            size="small"
            style={{ marginTop: 16 }}
          >
            <Input.TextArea
              value={testQuery}
              onChange={e => setTestQuery(e.target.value)}
              rows={4}
              style={{ fontFamily: 'Consolas, Monaco, monospace', fontSize: 12, marginBottom: 8 }}
            />
            <Button
              type="primary"
              icon={<SearchOutlined />}
              onClick={handleTestQuery}
              loading={querying}
            >
              执行查询
            </Button>

            {queryResult && (
              <div style={{ marginTop: 16 }}>
                <Text strong>查询结果:</Text>
                <pre style={{
                  background: '#1e1e1e', color: '#d4d4d4',
                  padding: 12, borderRadius: 6, marginTop: 8,
                  fontSize: 11, maxHeight: 300, overflow: 'auto',
                  fontFamily: 'Consolas, Monaco, monospace',
                }}>
                  {JSON.stringify(queryResult, null, 2)}
                </pre>
              </div>
            )}
          </Card>

          {/* 加载完成后继续显示执行日志（默认隐藏，可打开开关查看） */}
          <Card
            title={
              <Space>
                <span>执行日志</span>
                {totalLogCount > 0 && <Tag>{totalLogCount.toLocaleString()} 条</Tag>}
              </Space>
            }
            extra={
              <Space size={8}>
                <Text type="secondary" style={{ fontSize: 12 }}>在线展示日志</Text>
                <Switch size="small" checked={showLogs} onChange={setShowLogs} />
              </Space>
            }
            size="small"
            style={{ marginTop: 16 }}
          >
            {showLogs && renderLogOutput('等待推理日志...', 400)}
          </Card>
        </>
      )}

      {/* 已取消 — 保留执行日志，可重新加载 */}
      {phase === 'cancelled' && (
        <>
          <Result
            status="warning"
            title="执行已停止"
            subTitle="当前作业已被取消，已写入的数据可能部分保留。可返回上一步或重新加载。"
            extra={
              <Space>
                <Button type="primary" icon={<ReloadOutlined />} onClick={handleRetry}>
                  重新加载
                </Button>
                <Button onClick={onPrev}>返回上一步</Button>
              </Space>
            }
          />
          <Card
            title={
              <Space>
                <span>执行日志</span>
                {totalLogCount > 0 && <Tag>{totalLogCount.toLocaleString()} 条</Tag>}
              </Space>
            }
            extra={
              <Space size={8}>
                <Text type="secondary" style={{ fontSize: 12 }}>在线展示日志</Text>
                <Switch size="small" checked={showLogs} onChange={setShowLogs} />
              </Space>
            }
            size="small"
            style={{ marginTop: 16 }}
          >
            {showLogs && renderLogOutput(jobId ? '正在连接日志流，等待执行日志...' : '没有可查询的执行日志（作业未启动）')}
          </Card>
        </>
      )}

      {/* 错误 — 保留执行日志，便于定位问题（错误汇总往往就在日志末尾） */}
      {phase === 'error' && (
        <>
          <Result
            status="error"
            title="加载失败"
            subTitle={errorMsg || '加载过程中发生未知错误'}
            extra={
              <Space>
                <Button type="primary" icon={<ReloadOutlined />} onClick={handleLoad}>
                  重试
                </Button>
                <Button onClick={onPrev}>返回上一步</Button>
              </Space>
            }
          />
          <Card
            title={
              <Space>
                <span>执行日志</span>
                {totalLogCount > 0 && <Tag>{totalLogCount.toLocaleString()} 条</Tag>}
              </Space>
            }
            extra={
              <Space size={8}>
                <Text type="secondary" style={{ fontSize: 12 }}>在线展示日志</Text>
                <Switch size="small" checked={showLogs} onChange={setShowLogs} />
              </Space>
            }
            size="small"
            style={{ marginTop: 16 }}
          >
            {showLogs && renderLogOutput(jobId ? '正在连接日志流，等待执行日志...' : '没有可查询的执行日志（作业未启动）')}
          </Card>
        </>
      )}

      <div style={{ marginTop: 24, display: 'flex', justifyContent: 'space-between' }}>
        <Button icon={<ArrowLeftOutlined />} onClick={onPrev} disabled={phase === 'loading'}>
          上一步
        </Button>
        {phase === 'done' && (
          <Button type="primary" icon={<CheckCircleOutlined />} onClick={onComplete}>
            完成，返回列表
          </Button>
        )}
      </div>
    </Spin>
  );
};

export default Step5Load;
