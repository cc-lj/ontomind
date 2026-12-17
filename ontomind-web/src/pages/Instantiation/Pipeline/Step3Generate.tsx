import React, { useState, useEffect, useCallback, useRef } from 'react';
import {
  Button, Space, message, Spin, Alert, Typography, Card,
  Progress, Statistic, Row, Col, Result, Tag, Select, Switch, Table, Segmented, Radio,
} from 'antd';
import {
  ThunderboltOutlined, ArrowLeftOutlined, ArrowRightOutlined,
  CheckCircleOutlined, CloseCircleOutlined, ReloadOutlined,
  LoadingOutlined, FileTextOutlined, StopOutlined,
} from '@ant-design/icons';
import { getPipelineTask, triggerGenerate, getGenerateStatus, streamGenerateLogs, getRmlReport, downloadRmlReport, cancelPipelineJob } from '@/api/instantiation';
import { normalizePipelineMode } from '@/types/instantiation';
import type { PipelineTask, RmlReport } from '@/types/instantiation';

const { Text, Title } = Typography;

interface Step3Props {
  taskId: string;
  onNext: () => void;
  onPrev: () => void;
  onComplete: () => void;
}

interface LogEntry {
  timestamp: number;
  level: string;
  message: string;
}

type Phase = 'ready' | 'generating' | 'done' | 'error' | 'cancelled';

const LOG_LEVEL_COLORS: Record<string, string> = {
  info: '#1890ff',
  warn: '#faad14',
  error: '#ff4d4f',
  success: '#52c41a',
};

// 日志最多缓存条数，超出后丢弃最早日志，避免海量日志渲染 DOM 造成浏览器卡顿
const MAX_LOG_ENTRIES = 500;

const Step3Generate: React.FC<Step3Props> = ({ taskId, onNext, onPrev, onComplete }) => {
  const [task, setTask] = useState<PipelineTask | null>(null);
  const [loading, setLoading] = useState(false);
  const [phase, setPhase] = useState<Phase>('ready');

  // 异步任务状态
  const [jobId, setJobId] = useState<string | null>(null);
  const [progress, setProgress] = useState(0);
  const [processedRows, setProcessedRows] = useState(0);
  const [totalRows, setTotalRows] = useState(0);
  const [error, setError] = useState<string | null>(null);
  const pollRef = useRef<ReturnType<typeof setInterval> | null>(null);
  const stopRef = useRef(false); // 用户已请求停止：让进行中的轮询/一键执行短路
  const execTokenRef = useRef(0); // 执行代次：停止/重跑时自增，让旧的一键执行轮询短路，避免覆盖新一轮状态

  // RML 映射报告（结构化摘要 + 原始 RML TTL + Markdown 渲染）
  const [rmlReport, setRmlReport] = useState<RmlReport | null>(null);
  const [rmlContent, setRmlContent] = useState<string>('');
  const [rmlMarkdown, setRmlMarkdown] = useState<string>('');
  const [rmlViewFormat, setRmlViewFormat] = useState<'ttl' | 'md'>('ttl');

  // 实例生成引擎（默认 auto：按本体类数自动选 SDM-RDFizer / RMLMapper）
  const [engine, setEngine] = useState<'auto' | 'sdm_rdfizer' | 'rmlmapper'>('auto');

  // 执行日志（限制缓存条数，避免海量日志导致浏览器卡顿）
  const [logs, setLogs] = useState<LogEntry[]>([]);
  const [showLogs, setShowLogs] = useState(false);
  const [totalLogCount, setTotalLogCount] = useState(0);
  const logContainerRef = useRef<HTMLDivElement>(null);
  const sseCloseRef = useRef<(() => void) | null>(null);
  const pendingLogsRef = useRef<LogEntry[]>([]);
  const logFlushTimerRef = useRef<number | null>(null);
  const showLogsRef = useRef(false);

  // 一步到位模式：合并 Step5 的加载配置（默认一步到位，生成后自动加载）
  const [execMode, setExecMode] = useState<'stepwise' | 'oneShot'>('oneShot');
  const [overwrite, setOverwrite] = useState(false); // false=增量添加 true=覆盖已有数据
  const [shaclEnabled, setShaclEnabled] = useState(false);
  const [shaclMode, setShaclMode] = useState<'sync' | 'async'>('sync');

  // 一步到位：加载完成后回显的三元组数（直接执行器在生成阶段一并完成加载）
  const [loadTriplesCount, setLoadTriplesCount] = useState(0);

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

  const fetchTask = useCallback(async () => {
    setLoading(true);
    try {
      const taskData = await getPipelineTask(taskId);
      setTask(taskData);
      if (taskData.status === 'ttl_generated' || taskData.status === 'loaded') {
        setPhase('done');
      }
    } catch {
      message.error('获取任务数据失败');
    }
    setLoading(false);
  }, [taskId]);

  // 刷新后从持久化文件读取 RML 映射报告（生成中则轮询状态覆盖）
  const fetchRmlReport = useCallback(async () => {
    try {
      const rep = await getRmlReport(taskId);
      if (rep?.hasReport) {
        if (rep.rmlReport) setRmlReport(rep.rmlReport);
        if (rep.rmlContent !== undefined) setRmlContent(rep.rmlContent);
        if (rep.rmlMarkdown !== undefined) setRmlMarkdown(rep.rmlMarkdown);
      }
    } catch {
      // 报告尚未生成或读取失败，忽略
    }
  }, [taskId]);

  // taskId 变更时重置执行状态（进入不同任务时清空旧日志和进度）
  useEffect(() => {
    stopRef.current = false;
    setLogs([]);
    setShowLogs(false);
    setTotalLogCount(0);
    pendingLogsRef.current = [];
    clearLogFlush();
    setPhase('ready');
    setProgress(0);
    setProcessedRows(0);
    setTotalRows(0);
    setError(null);
    setJobId(null);
    setRmlReport(null);
    setRmlContent('');
    setRmlMarkdown('');
    setRmlViewFormat('ttl');
    setLoadTriplesCount(0);
    if (pollRef.current) clearInterval(pollRef.current);
    if (sseCloseRef.current) sseCloseRef.current();
  }, [taskId]);

  useEffect(() => {
    fetchTask();
    fetchRmlReport();
    return () => {
      if (pollRef.current) clearInterval(pollRef.current);
      if (sseCloseRef.current) sseCloseRef.current();
      clearLogFlush();
    };
  }, [fetchTask, fetchRmlReport]);

  // 日志容器自动滚动到底部
  useEffect(() => {
    if (logContainerRef.current) {
      logContainerRef.current.scrollTop = logContainerRef.current.scrollHeight;
    }
  }, [logs, showLogs]);

  const startPolling = (id: string) => {
    if (pollRef.current) clearInterval(pollRef.current);
    pollRef.current = setInterval(async () => {
      try {
        const status = await getGenerateStatus(id);
        if (status.progress !== undefined) setProgress(status.progress);
        if (status.processedRows !== undefined) setProcessedRows(status.processedRows);
        if (status.totalRows !== undefined) setTotalRows(status.totalRows);
        if (status.rmlReport) setRmlReport(status.rmlReport);
        if (status.rmlContent !== undefined) setRmlContent(status.rmlContent);
        if (status.rmlMarkdown !== undefined) setRmlMarkdown(status.rmlMarkdown);

        if (status.status === 'success') {
          if (pollRef.current) clearInterval(pollRef.current);
          setPhase('done');
          message.success('实例生成完成');
        } else if (status.status === 'cancelled') {
          if (pollRef.current) clearInterval(pollRef.current);
          setPhase('cancelled');
          message.warning('任务已取消');
        } else if (status.status === 'failed') {
          if (pollRef.current) clearInterval(pollRef.current);
          setPhase('error');
          setError(status.error || '实例生成失败');
          message.error('实例生成失败');
        } else if (status.status === 'error') {
          // Agent不可达等错误 — 不要卡在loading状态
          if (pollRef.current) clearInterval(pollRef.current);
          setPhase('error');
          setError(status.error || 'Agent服务不可达');
          message.error('Agent服务连接失败');
        }
      } catch {
        // polling error, continue
      }
    }, 2000);
  };

  const startLogStream = (id: string) => {
    if (sseCloseRef.current) sseCloseRef.current();
    const { close } = streamGenerateLogs(id, {
      onLog: enqueueLog,
      onDone: (result) => {
        if (result.status === 'failed') {
          setPhase('error');
          setError(result.error || '实例生成失败');
        }
      },
      onError: () => {
        // SSE连接失败，轮询会继续更新状态
      },
    });
    sseCloseRef.current = close;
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
      if (sseCloseRef.current) {
        sseCloseRef.current();
        sseCloseRef.current = null;
      }
    }
    return () => {
      clearLogFlush();
      pendingLogsRef.current = [];
      if (sseCloseRef.current) {
        sseCloseRef.current();
        sseCloseRef.current = null;
      }
    };
  }, [jobId, showLogs]);

  const handleGenerate = async () => {
    const token = ++execTokenRef.current;
    stopRef.current = false;
    setPhase('generating');
    setProgress(0);
    setError(null);
    setLogs([]);
    setTotalLogCount(0);
    setRmlReport(null);
    setRmlContent('');
    setRmlMarkdown('');
    setRmlViewFormat('ttl');
    pendingLogsRef.current = [];
    clearLogFlush();
    try {
      const result = await triggerGenerate({ taskId, engine });
      if (execTokenRef.current !== token) {
        // 触发期间用户已停止或重新执行
        if (stopRef.current) {
          setJobId(result.jobId);
          cancelPipelineJob(result.jobId).catch(() => {});
          setPhase('cancelled');
        }
        return;
      }
      setJobId(result.jobId);
      startPolling(result.jobId);
    } catch (err: any) {
      if (execTokenRef.current !== token) return;
      setPhase('error');
      const errMsg = err?.response?.data?.message || err?.message || '触发生成失败';
      setError(errMsg);
      message.error(errMsg);
    }
  };

  const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

  /** 轮询生成状态直到终态，返回终态 status（success/skipped/failed/error/cancelled）。 */
  const pollGenerateToTerminal = async (id: string, token: number): Promise<any> => {
    // eslint-disable-next-line no-constant-condition
    while (true) {
      // 停止或新一轮执行已启动：立即退出，不再触碰状态
      if (stopRef.current || execTokenRef.current !== token) return { status: 'cancelled' };
      let status: any;
      try { status = await getGenerateStatus(id); } catch { status = null; }
      if (status) {
        if (status.progress !== undefined) setProgress(status.progress);
        if (status.processedRows !== undefined) setProcessedRows(status.processedRows);
        if (status.totalRows !== undefined) setTotalRows(status.totalRows);
        if (status.rmlReport) setRmlReport(status.rmlReport);
        if (status.rmlContent !== undefined) setRmlContent(status.rmlContent);
        if (status.rmlMarkdown !== undefined) setRmlMarkdown(status.rmlMarkdown);
        if (status.triplesCount !== undefined) setLoadTriplesCount(status.triplesCount);
        if (['success', 'skipped', 'failed', 'error', 'cancelled'].includes(status.status)) return status;
      }
      await sleep(2000);
    }
  };

  /** 一步到位：生成 + 直接加载（后端直接执行器：DB 行 → 三元组直接入 TDB2，无 RML 引擎）。 */
  const handleGenerateAndLoad = async () => {
    const token = ++execTokenRef.current;
    stopRef.current = false;
    setPhase('generating');
    setProgress(0);
    setError(null);
    setLoadTriplesCount(0);
    setLogs([]);
    setTotalLogCount(0);
    setRmlReport(null);
    setRmlContent('');
    setRmlMarkdown('');
    setRmlViewFormat('ttl');
    pendingLogsRef.current = [];
    clearLogFlush();
    try {
      const result = await triggerGenerate({ taskId, engine, skipMerge: true, directLoad: true, overwrite, shaclEnabled, shaclMode });
      if (execTokenRef.current !== token) {
        // 触发期间用户已停止或重新执行
        if (stopRef.current) {
          setJobId(result.jobId);
          cancelPipelineJob(result.jobId).catch(() => {});
          setPhase('cancelled');
        }
        return;
      }
      setJobId(result.jobId);
      const genStatus = await pollGenerateToTerminal(result.jobId, token);

      if (execTokenRef.current !== token) {
        return;
      }
      if (stopRef.current || genStatus.status === 'cancelled') {
        setPhase('cancelled');
        return;
      }
      if (genStatus.status === 'skipped') {
        setPhase('done');
        message.success('增量检测无数据变更，已跳过加载');
        return;
      }
      if (genStatus.status === 'failed' || genStatus.status === 'error') {
        setPhase('error');
        setError(genStatus.error || '实例生成失败');
        message.error(genStatus.error || '实例生成失败');
        return;
      }

      // success：生成 + 直接加载（DB 行→三元组直接入 TDB2）+ 推理提交均完成
      setLoadTriplesCount(genStatus.triplesCount || 0);
      setPhase('done');
      message.success('已一键完成生成与加载');
    } catch (err: any) {
      if (execTokenRef.current !== token) return;
      setPhase('error');
      const errMsg = err?.response?.data?.message || err?.message || '一键执行失败';
      setError(errMsg);
      message.error(errMsg);
    }
  };

  const handleRetry = () => {
    execTokenRef.current++;
    stopRef.current = false;
    setPhase('ready');
    setError(null);
    setLogs([]);
    setTotalLogCount(0);
    setLoadTriplesCount(0);
    pendingLogsRef.current = [];
    clearLogFlush();
    if (pollRef.current) clearInterval(pollRef.current);
    if (sseCloseRef.current) sseCloseRef.current();
  };

  const handleStop = async () => {
    execTokenRef.current++;
    stopRef.current = true;
    if (pollRef.current) clearInterval(pollRef.current);
    if (sseCloseRef.current) { sseCloseRef.current(); sseCloseRef.current = null; }
    setPhase('cancelled');
    message.warning('已停止执行');
    if (jobId) {
      try { await cancelPipelineJob(jobId); } catch { /* 忽略取消接口错误 */ }
    }
  };

  const formatTime = (ts: number) => {
    const d = new Date(ts * 1000);
    return d.toLocaleTimeString('zh-CN', { hour12: false });
  };

  // 日志输出区域（生成中/完成/失败三个阶段复用，保证报错时日志不消失）
  const renderLogOutput = (emptyText = '暂无执行日志') => (
    <div
      ref={logContainerRef}
      style={{
        background: '#1e1e1e',
        borderRadius: 6,
        padding: '12px 16px',
        maxHeight: 320,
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

  // RML 对象属性落点方法的颜色标签
  const RML_METHOD_COLORS: Record<string, string> = {
    '模板直连': 'green',
    'join': 'orange',
    '复合join': 'geekblue',
    '同表模板': 'cyan',
    '同表join': 'cyan',
    '模板兜底': 'purple',
    '跳过': 'red',
  };

  const engineLabel = (e?: string) =>
    e === 'sdm_rdfizer' ? 'SDM-RDFizer' : e === 'rmlmapper' ? 'RMLMapper' : (e || '—');

  const renderRmlReport = () => {
    if (!rmlReport) return null;
    return (
      <Card
        title="RML 映射报告"
        style={{ marginTop: 16, marginBottom: 24 }}
        extra={
          <Space size={8}>
            <Button type="link" size="small" onClick={() => downloadRmlReport(taskId, 'ttl')}>
              下载 TTL
            </Button>
            <Button type="link" size="small" onClick={() => downloadRmlReport(taskId, 'md')}>
              下载 Markdown
            </Button>
          </Space>
        }
      >
        <Row gutter={16} style={{ marginBottom: 16 }}>
          <Col span={4}><Statistic title="生成引擎" value={engineLabel(rmlReport.engine)} /></Col>
          <Col span={4}><Statistic title="本体类数" value={rmlReport.classCount ?? 0} /></Col>
          <Col span={4}><Statistic title="数据属性" value={rmlReport.dataPropertyCount ?? 0} /></Col>
          <Col span={4}><Statistic title="对象属性" value={rmlReport.objectPropertyCount ?? 0} /></Col>
          <Col span={4}>
            <Statistic
              title="跳过关系"
              value={rmlReport.skippedCount ?? 0}
              valueStyle={{ color: (rmlReport.skippedCount ?? 0) > 0 ? '#faad14' : undefined }}
            />
          </Col>
        </Row>

        <Text strong style={{ display: 'block', marginBottom: 8 }}>类 → 表映射</Text>
        <Table
          size="small"
          rowKey={(r) => r.class}
          pagination={false}
          dataSource={rmlReport.classes || []}
          columns={[
            { title: '本体类', dataIndex: 'class' },
            { title: '数据表', dataIndex: 'table' },
          ]}
          style={{ marginBottom: 16 }}
        />

        <Text strong style={{ display: 'block', marginBottom: 8 }}>对象属性 join 明细</Text>
        <Table
          size="small"
          rowKey={(r) => JSON.stringify(r)}
          pagination={false}
          dataSource={rmlReport.objectProperties || []}
          columns={[
            { title: '关系', render: (_, r) => `${r.src} → ${r.tgt}` },
            { title: '落点方法', dataIndex: 'method', render: (m: string) => <Tag color={RML_METHOD_COLORS[m] || 'default'}>{m}</Tag> },
            { title: 'join 列', render: (_, r) => `${r.srcCol || '—'} = ${r.tgtCol || '—'}` },
            { title: '说明', dataIndex: 'note', ellipsis: true },
          ]}
        />

        <div style={{ marginTop: 16 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
            <Text strong>映射内容</Text>
            <Segmented
              size="small"
              value={rmlViewFormat}
              onChange={(v) => setRmlViewFormat(v as 'ttl' | 'md')}
              options={[
                { label: 'TTL', value: 'ttl' },
                { label: 'Markdown', value: 'md' },
              ]}
            />
          </div>
          <pre
            style={{
              background: '#1e1e1e', color: '#ccc', borderRadius: 6, padding: 12,
              maxHeight: 400, overflow: 'auto', fontSize: 12, lineHeight: '20px',
              margin: 0,
            }}
          >
            {rmlViewFormat === 'ttl' ? rmlContent : rmlMarkdown}
          </pre>
        </div>
      </Card>
    );
  };

  // TTL-only 模式：跳过实例生成，直接下一步
  const taskMode = normalizePipelineMode(task?.mode);
  if (taskMode === 'ttl_only') {
    return (
      <Spin spinning={loading}>
        <Alert
          message="仅TTL模式 — 跳过实例生成"
          description="当前流水线使用仅TTL模式，无需从数据库生成实例。原始TTL文件已就绪。"
          type="info" showIcon style={{ marginBottom: 16 }}
        />
        <div style={{ marginTop: 24, display: 'flex', justifyContent: 'space-between' }}>
          <Button icon={<ArrowLeftOutlined />} onClick={onPrev}>上一步</Button>
          <Button type="primary" icon={<ArrowRightOutlined />} onClick={onNext}>下一步：TTL预览</Button>
        </div>
      </Spin>
    );
  }

  return (
    <Spin spinning={loading}>
      <Alert
        message={execMode === 'oneShot' ? '第三步：一键生成并加载' : '第三步：实例生成与TTL合并'}
        description={
          phase === 'ready'
            ? (execMode === 'oneShot'
                ? '根据确认的映射配置，从数据库读取数据生成RDF并自动加载到Jena TDB2。点击下方按钮一次完成生成+加载+推理。'
                : '根据确认的映射配置，从数据库读取数据并生成RDF文件，与原始TTL本体合并。点击下方按钮启动生成任务。')
            : phase === 'generating'
            ? '实例生成任务正在后台执行，可查看进度和执行日志。处理过程中请勿关闭页面。'
            : phase === 'done'
            ? (execMode === 'oneShot'
                ? '生成与加载已完成，可返回列表或重新执行。'
                : '实例生成完成。可点击下一步预览和编辑生成的TTL文件。')
            : phase === 'cancelled'
            ? '执行已停止，当前作业已被取消。'
            : '实例生成失败，请检查错误信息并重试。'
        }
        type={phase === 'error' ? 'error' : phase === 'cancelled' ? 'warning' : 'info'}
        showIcon
        style={{ marginBottom: 16 }}
      />

      {/* 就绪状态 */}
      {phase === 'ready' && (
        <Card style={{ textAlign: 'center', padding: '40px 0' }}>
          <FileTextOutlined style={{ fontSize: 64, color: '#1890ff', marginBottom: 16 }} />
          <div style={{ marginBottom: 16 }}>
            <Title level={4}>{execMode === 'oneShot' ? '一键生成并加载' : '准备生成RDF文件'}</Title>
            <Text type="secondary">
              {execMode === 'oneShot'
                ? '生成 RDF 后自动加载到 Jena TDB2 并启动推理，一次完成 Step3~Step5。'
                : '系统将从数据库读取数据，根据映射配置逐行生成RDF文件，并与原始TTL本体文件合并为完整的Turtle文件'}
            </Text>
          </div>

          <div style={{ maxWidth: 600, margin: '0 auto 16px', textAlign: 'left' }}>
            <Text strong>执行方式：</Text>
            <Radio.Group
              value={execMode}
              onChange={e => setExecMode(e.target.value as 'stepwise' | 'oneShot')}
              optionType="button"
              buttonStyle="solid"
              style={{ marginLeft: 8 }}
            >
              <Radio.Button value="stepwise">分步</Radio.Button>
              <Radio.Button value="oneShot">一步到位（默认）</Radio.Button>
            </Radio.Group>
            <div style={{ marginTop: 8 }}>
              <Text type="secondary" style={{ fontSize: 12 }}>
                分步：生成 → TTL预览 → 加载，可在预览步人工核对编辑；一步到位：生成后自动加载，无需中间操作。
              </Text>
            </div>
          </div>

          <Row gutter={16} style={{ maxWidth: 600, margin: '0 auto 16px' }}>
            <Col span={12}>
              <Statistic title="处理模式" value="键集分页" />
            </Col>
            <Col span={12}>
              <Statistic title="批量提交" value="5000 个体/批" />
            </Col>
          </Row>

          {execMode !== 'oneShot' && (
            <div style={{ maxWidth: 600, margin: '0 auto 24px', textAlign: 'left' }}>
              <Text strong>实例生成引擎：</Text>
              <Select
                value={engine}
                onChange={(v) => setEngine(v)}
                style={{ width: 280, marginLeft: 8 }}
                options={[
                  { value: 'auto', label: '自动（推荐）' },
                  { value: 'sdm_rdfizer', label: 'SDM-RDFizer' },
                  { value: 'rmlmapper', label: 'RMLMapper' },
                ]}
              />
              <div style={{ marginTop: 8 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>
                  自动：按本体类数自动选——类多（约 50 类以上）用 RMLMapper（SDM-RDFizer 的 RML 解析会指数爆炸卡死），类少用 SDM-RDFizer（索引+并行 join，大表更快）。手工指定则强制使用所选引擎。
                </Text>
              </div>
            </div>
          )}

          {execMode === 'oneShot' && (
            <>
              <div style={{ maxWidth: 600, margin: '0 auto 24px', textAlign: 'left' }}>
                <Text strong>加载模式：</Text>
                <Radio.Group
                  value={overwrite}
                  onChange={e => setOverwrite(e.target.value)}
                  optionType="button"
                  buttonStyle="solid"
                  style={{ marginLeft: 8 }}
                >
                  <Radio.Button value={false}>增量添加</Radio.Button>
                  <Radio.Button value={true}>覆盖已有数据</Radio.Button>
                </Radio.Group>
                {overwrite && (
                  <Alert
                    message="全量覆盖警示"
                    description="覆盖模式会先清空该本体实例已有数据再重新写入，不可撤销。"
                    type="warning"
                    showIcon
                    style={{ marginTop: 8 }}
                  />
                )}
                <div style={{ marginTop: 8 }}>
                  <Text type="secondary" style={{ fontSize: 12 }}>
                    增量模式在现有数据基础上追加；同一实例可被多次流水线作业增量追加。增量调度时自动强制追加。
                  </Text>
                </div>
              </div>
              <div style={{ maxWidth: 600, margin: '0 auto 24px', textAlign: 'left' }}>
                <Text strong>SHACL 校验：</Text>
                <Switch checked={shaclEnabled} onChange={setShaclEnabled} style={{ marginLeft: 8 }} />
                {shaclEnabled && (
                  <Radio.Group
                    value={shaclMode}
                    onChange={e => setShaclMode(e.target.value)}
                    optionType="button"
                    buttonStyle="solid"
                    style={{ marginLeft: 16 }}
                  >
                    <Radio.Button value="sync">同步</Radio.Button>
                    <Radio.Button value="async">异步</Radio.Button>
                  </Radio.Group>
                )}
                <div style={{ marginTop: 8 }}>
                  <Text type="secondary" style={{ fontSize: 12 }}>
                    默认关闭；SHACL 实例级约束校验失败不阻断加载，仅标记告警。
                  </Text>
                </div>
              </div>
            </>
          )}

          <div style={{ maxWidth: 600, margin: '0 auto 24px', textAlign: 'left' }}>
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
            onClick={execMode === 'oneShot' ? handleGenerateAndLoad : handleGenerate}
          >
            {execMode === 'oneShot' ? '一键生成并加载' : '开始生成实例'}
          </Button>
        </Card>
      )}

      {/* 生成中 */}
      {phase === 'generating' && (
        <Card>
          <div style={{ textAlign: 'center', padding: '20px 0 0' }}>
            <LoadingOutlined style={{ fontSize: 48, color: '#1890ff', marginBottom: 16 }} />
            <Title level={4}>正在生成实例...</Title>
            <Progress
              percent={Math.round(progress)}
              status="active"
              style={{ maxWidth: 400, margin: '0 auto 16px' }}
            />
            <Row gutter={16} style={{ maxWidth: 500, margin: '0 auto' }}>
              {processedRows > 0 && (
                <Col span={12}>
                  <Statistic title="已处理行数" value={processedRows} suffix="行" />
                </Col>
              )}
              {totalRows > 0 && (
                <Col span={12}>
                  <Statistic title="预计总行数" value={totalRows} suffix="行" />
                </Col>
              )}
            </Row>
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
          <div style={{ marginTop: 20 }}>
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                marginBottom: 8,
              }}
            >
              <Text strong style={{ color: '#ddd' }}>执行日志</Text>
              <Space size={8}>
                <Text type="secondary" style={{ fontSize: 12 }}>
                  {totalLogCount > 0 ? `${totalLogCount.toLocaleString()} 条` : '等待中...'}
                </Text>
                <Text type="secondary" style={{ fontSize: 12 }}>在线展示日志</Text>
                <Switch size="small" checked={showLogs} onChange={setShowLogs} />
              </Space>
            </div>
            {showLogs && renderLogOutput('正在连接日志流，等待执行日志...')}
          </div>
        </Card>
      )}

      {/* 完成 */}
      {phase === 'done' && (
        <>
          <Result
            status="success"
            title={execMode === 'oneShot' ? '生成与加载完成' : '实例生成完成'}
            subTitle={execMode === 'oneShot'
              ? (loadTriplesCount > 0
                  ? `已加载 ${loadTriplesCount.toLocaleString()} 条三元组到 Jena TDB2，Fuseki SPARQL 端点已就绪。`
                  : '已一键完成生成与加载，可返回列表或重新执行。')
              : 'RDF文件已成功生成并与本体TTL合并，点击下一步预览完整TTL文件。'}
            extra={
              <Button icon={<ReloadOutlined />} onClick={handleRetry}>
                {execMode === 'oneShot' ? '重新执行' : '重新生成'}
              </Button>
            }
          />
          {/* 完成后也显示日志（默认隐藏，可打开开关查看） */}
          {totalLogCount > 0 && (
            <Card style={{ marginTop: -20, marginBottom: 24 }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
                <Text strong style={{ color: '#ddd' }}>执行日志</Text>
                <Space size={8}>
                  <Text type="secondary" style={{ fontSize: 12 }}>
                    {totalLogCount.toLocaleString()} 条
                  </Text>
                  <Text type="secondary" style={{ fontSize: 12 }}>在线展示日志</Text>
                  <Switch size="small" checked={showLogs} onChange={setShowLogs} />
                </Space>
              </div>
              {showLogs && renderLogOutput()}
            </Card>
          )}
        </>
      )}

      {/* 错误 — 保留执行日志，便于定位问题 */}
      {phase === 'error' && (
        <>
          <Result
            status="error"
            title="实例生成失败"
            subTitle={error || '生成过程中发生未知错误'}
            extra={
              <Button type="primary" icon={<ReloadOutlined />} onClick={handleRetry}>
                重试
              </Button>
            }
          />
          <Card style={{ marginTop: -20, marginBottom: 24 }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
              <Text strong style={{ color: '#ddd' }}>执行日志</Text>
              <Space size={8}>
                <Text type="secondary" style={{ fontSize: 12 }}>
                  {totalLogCount > 0 ? `${totalLogCount.toLocaleString()} 条` : '无日志'}
                </Text>
                <Text type="secondary" style={{ fontSize: 12 }}>在线展示日志</Text>
                <Switch size="small" checked={showLogs} onChange={setShowLogs} />
              </Space>
            </div>
            {showLogs && renderLogOutput()}
          </Card>
        </>
      )}

      {/* 已取消 — 保留执行日志，可重新执行 */}
      {phase === 'cancelled' && (
        <>
          <Result
            status="warning"
            title="执行已停止"
            subTitle="当前作业已被取消，已写入的数据可能部分保留。可返回上一步或重新执行。"
            extra={
              <Button type="primary" icon={<ReloadOutlined />} onClick={handleRetry}>
                {execMode === 'oneShot' ? '重新执行' : '重新生成'}
              </Button>
            }
          />
          <Card style={{ marginTop: -20, marginBottom: 24 }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
              <Text strong style={{ color: '#ddd' }}>执行日志</Text>
              <Space size={8}>
                <Text type="secondary" style={{ fontSize: 12 }}>
                  {totalLogCount > 0 ? `${totalLogCount.toLocaleString()} 条` : '无日志'}
                </Text>
                <Text type="secondary" style={{ fontSize: 12 }}>在线展示日志</Text>
                <Switch size="small" checked={showLogs} onChange={setShowLogs} />
              </Space>
            </div>
            {showLogs && renderLogOutput()}
          </Card>
        </>
      )}

      {renderRmlReport()}

      <div style={{ marginTop: 24, display: 'flex', justifyContent: 'space-between' }}>
        <Button
          icon={<ArrowLeftOutlined />}
          onClick={onPrev}
          disabled={phase === 'generating'}
        >
          上一步
        </Button>
        {execMode === 'oneShot' ? (
          <Button
            type="primary"
            icon={<CheckCircleOutlined />}
            onClick={onComplete}
            disabled={phase !== 'done'}
          >
            完成，返回列表
          </Button>
        ) : (
          <Button
            type="primary"
            icon={<ArrowRightOutlined />}
            onClick={onNext}
            disabled={phase !== 'done'}
          >
            下一步：TTL预览
          </Button>
        )}
      </div>
    </Spin>
  );
};

export default Step3Generate;
