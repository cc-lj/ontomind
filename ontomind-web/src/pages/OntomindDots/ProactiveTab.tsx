import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Row, Col, Button, Empty, Skeleton, Space, message, Table, Tag, Tooltip, Popconfirm } from 'antd';
import {
  ReloadOutlined, CheckCircleOutlined, CloseCircleOutlined,
  ArrowRightOutlined, ThunderboltOutlined, UserOutlined,
  DashboardOutlined, DatabaseOutlined, ApartmentOutlined,
  FileOutlined, TeamOutlined, RobotOutlined, DeleteOutlined,
} from '@ant-design/icons';
import {
  fetchHealth, fetchSystemStats, fetchAlerts, fetchContainerAlerts, fetchContainerAlertCounts,
  fetchSystemResources, formatBytes, resolveAlert, deleteAlert,
  type HealthInfo, type SystemStats, type AlertCard, type ContainerLogAlert, type ContainerAlertCounts, type SystemResources,
} from '@/api/dots';
import AlertHistoryDrawer from './AlertHistoryDrawer';

/** 当前日志告警分类展示元数据（与历史告警抽屉的分类色保持一致） */
const ALERT_CATEGORY_META: Record<string, { label: string; color: string }> = {
  container: { label: '容器日志', color: '#722ed1' },
  pipeline: { label: '实例化流水线', color: '#1677ff' },
  mdp: { label: '多模计算任务', color: '#fa8c16' },
};

/** 长文本单元格：省略 + 悬浮全文（沿用历史告警抽屉的样式）；mono 分支用于多行日志详情，保留换行 */
const LongText: React.FC<{ text?: string; mono?: boolean }> = ({ text, mono }) => {
  if (!text) return <span style={{ color: 'rgba(0,0,0,0.25)' }}>—</span>;
  return (
    <Tooltip title={text} placement="topLeft" overlayStyle={{ maxWidth: 480, whiteSpace: 'pre-wrap' }}>
      <span style={mono ? { fontFamily: 'SFMono-Regular, Consolas, "Liberation Mono", Menlo, monospace', fontSize: 12, whiteSpace: 'pre-wrap', wordBreak: 'break-all' } : undefined}>
        {text}
      </span>
    </Tooltip>
  );
};

const formatTime = (iso?: string): string => {
  if (!iso) return '—';
  const d = new Date(iso);
  if (isNaN(d.getTime())) return '—';
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

/** 将后端时间字符串（naive 北京时间）转成毫秒时间戳，失败返回 0 */
const toTs = (s?: string): number => {
  if (!s) return 0;
  const t = new Date(s.includes('T') ? s : s.replace(' ', 'T')).getTime();
  return isNaN(t) ? 0 : t;
};

const formatClock = (ms: number): string => {
  if (!ms) return '';
  const d = new Date(ms);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

const formatDuration = (ms: number): string => {
  const s = Math.max(0, Math.floor(ms / 1000));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const sec = s % 60;
  const pad = (n: number) => String(n).padStart(2, '0');
  return h > 0 ? `${pad(h)}:${pad(m)}:${pad(sec)}` : `${pad(m)}:${pad(sec)}`;
};

// ============================== 大屏基础组件 ==============================

const Corners: React.FC = () => (
  <>
    <i className="ds-corner tl" />
    <i className="ds-corner tr" />
    <i className="ds-corner bl" />
    <i className="ds-corner br" />
  </>
);

const Panel: React.FC<{
  title: React.ReactNode;
  extra?: React.ReactNode;
  children: React.ReactNode;
  style?: React.CSSProperties;
  bodyStyle?: React.CSSProperties;
}> = ({ title, extra, children, style, bodyStyle }) => (
  <div className="ds-panel" style={style}>
    <Corners />
    <div className="ds-panel-head">
      <span className="ds-panel-title">{title}</span>
      {extra ? <span className="ds-panel-extra">{extra}</span> : null}
    </div>
    <div className="ds-panel-body" style={bodyStyle}>{children}</div>
  </div>
);

const Kpi: React.FC<{ icon: React.ReactNode; label: string; value: number | string; suffix?: string }> = ({
  icon, label, value, suffix,
}) => (
  <div className="ds-kpi">
    <Corners />
    <div className="ds-kpi-icon">{icon}</div>
    <div className="ds-kpi-main">
      <div className="ds-kpi-value">
        {value}{suffix ? <span className="ds-kpi-suffix">{suffix}</span> : null}
      </div>
      <div className="ds-kpi-label">{label}</div>
    </div>
  </div>
);

const meterColor = (p: number): string => (p > 90 ? '#ff4d4f' : p > 70 ? '#faad14' : '#1677ff');

const Meter: React.FC<{ label: string; percent?: number; detail: string }> = ({ label, percent = 0, detail }) => {
  const c = meterColor(percent);
  return (
    <div className="ds-meter">
      <div className="ds-meter-head">
        <span>{label}</span>
        <span className="ds-meter-num" style={{ color: c }}>{Math.round(percent)}%</span>
      </div>
      <div className="ds-meter-track">
        <div
          className="ds-meter-fill"
          style={{ width: `${Math.min(100, Math.max(0, percent))}%`, background: c }}
        />
      </div>
      <div className="ds-meter-detail">{detail}</div>
    </div>
  );
};

const JobCard: React.FC<{ title: string; stats: { total: number; running: number; failed: number }; link?: string }> = ({
  title, stats, link,
}) => {
  const navigate = useNavigate();
  return (
    <div className="ds-panel" style={{ height: '100%' }}>
      <Corners />
      <div className="ds-panel-head">
        <span className="ds-panel-title">{title}</span>
        {link && (
          <Button type="link" size="small" onClick={() => navigate(link)}>
            查看 <ArrowRightOutlined />
          </Button>
        )}
      </div>
      <div className="ds-job-grid">
        <div className="ds-job-cell"><div className="ds-job-num">{stats.total}</div><div className="ds-job-lbl">总数</div></div>
        <div className="ds-job-cell">
          <div className="ds-job-num" style={{ color: '#1677ff' }}>{stats.running}</div><div className="ds-job-lbl">运行中</div>
        </div>
        <div className="ds-job-cell">
          <div className="ds-job-num" style={{ color: stats.failed > 0 ? '#ff4d4f' : '#52c41a' }}>{stats.failed}</div>
          <div className="ds-job-lbl">失败</div>
        </div>
      </div>
    </div>
  );
};

// ============================== 主组件 ==============================

type Activity = { time: number; text: React.ReactNode; tone: 'patrol' | 'found' | 'resolved' };

/** 数字员工「小智」值守身份条：机器人头像 + 值守统计（已值守 / 已巡检 / 发现异常 / 已消解）。
 *  「已值守」时长在本组件内每秒自刷，避免父组件为刷新一个数字而每秒重渲染整个值守面板（含告警表格）。 */
const Hero: React.FC<{ startTs: number; rounds: number; found: number; resolved: number; onFoundClick?: () => void }> = ({
  startTs, rounds, found, resolved, onFoundClick,
}) => {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const t = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(t);
  }, []);
  const duration = formatDuration(now - startTs);
  return (
  <div className="ds-hero">
    <Corners />
    <div className="ds-hero-left">
      <span className="ds-avatar"><RobotOutlined /></span>
      <div>
        <div className="ds-hero-title">小智 · 数字员工</div>
        <div className="ds-hero-sub">
          <span className="ds-pulse-dot" />
          正在值守中 · 每 5 分钟自动巡检平台
        </div>
      </div>
    </div>
    <div className="ds-hero-stats">
      <div className="ds-hero-stat">
        <div className="ds-hero-num">{duration}</div>
        <div className="ds-hero-lbl">已值守</div>
      </div>
      <div className="ds-hero-stat">
        <div className="ds-hero-num">{rounds}</div>
        <div className="ds-hero-lbl">已巡检（轮）</div>
      </div>
      <div className="ds-hero-stat">
        <a
          className="ds-hero-num ds-hero-num-link"
          style={{ color: found > 0 ? '#ff4d4f' : '#52c41a' }}
          onClick={onFoundClick}
          title="查看日志告警"
        >
          {found}
        </a>
        <div className="ds-hero-lbl">发现异常</div>
      </div>
      <div className="ds-hero-stat">
        <div className="ds-hero-num" style={{ color: '#52c41a' }}>{resolved}</div>
        <div className="ds-hero-lbl">已消解</div>
      </div>
    </div>
  </div>
  );
};

const ProactiveTab: React.FC<{ focusSignal?: { id: string; ts: number } }> = ({ focusSignal }) => {
  const navigate = useNavigate();

  const [health, setHealth] = useState<HealthInfo | null>(null);
  const [stats, setStats] = useState<SystemStats | null>(null);
  const [alerts, setAlerts] = useState<AlertCard[]>([]);
  const [containerAlerts, setContainerAlerts] = useState<ContainerLogAlert[]>([]);
  const [containerAlertCounts, setContainerAlertCounts] = useState<ContainerAlertCounts>({ activeCount: 0, resolvedCount: 0 });
  const [resources, setResources] = useState<SystemResources | null>(null);
  const [loading, setLoading] = useState(true);
  const [lastScan, setLastScan] = useState<string>('');
  // 「小智」值守：页面打开即上岗，每轮巡检计数 +1（「已值守」时长由 Hero 组件内部每秒自刷，避免整页每秒重渲染）
  const dutyStart = useRef(Date.now());
  const [rounds, setRounds] = useState(0);
  // 「查看历史」抽屉开关
  const [historyOpen, setHistoryOpen] = useState(false);
  // 日志告警「x 项异常」角标：点击筛选出异常项，快速定位出问题的项
  const [onlyActive, setOnlyActive] = useState(false);
  // 「发现异常」数字链接：点击滚动到「日志告警」面板
  const logAlertsRef = useRef<HTMLDivElement>(null);
  const scrollToLogAlerts = useCallback(() => {
    logAlertsRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  }, []);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [h, s, a, c, r, cnt] = await Promise.allSettled([
        fetchHealth(),
        fetchSystemStats(),
        fetchAlerts(),
        fetchContainerAlerts(),
        fetchSystemResources(),
        fetchContainerAlertCounts(),
      ]);
      if (h.status === 'fulfilled') setHealth(h.value);
      if (s.status === 'fulfilled') setStats(s.value);
      if (a.status === 'fulfilled') setAlerts(a.value);
      if (c.status === 'fulfilled') setContainerAlerts(c.value);
      if (r.status === 'fulfilled') setResources(r.value);
      if (cnt.status === 'fulfilled') setContainerAlertCounts(cnt.value);
      setLastScan(new Date().toISOString());
      setRounds(r => r + 1);
    } catch {
      message.error('加载主动值守数据失败');
    } finally {
      setLoading(false);
    }
  }, []);

  // 当前日志告警的「操作」：与历史日志告警一致，容器告警支持手工恢复 / 删除
  const onResolveAlert = useCallback(async (category: string, id: string) => {
    try {
      await resolveAlert(category, id);
      message.success('已标记为手工恢复');
      loadAll();
    } catch {
      // 错误已由拦截器提示
    }
  }, [loadAll]);

  const onDeleteAlert = useCallback(async (category: string, id: string) => {
    try {
      await deleteAlert(category, id);
      message.success('已删除该告警');
      loadAll();
    } catch {
      // 错误已由拦截器提示
    }
  }, [loadAll]);

  useEffect(() => {
    loadAll();
    const timer = setInterval(loadAll, 60000);
    return () => clearInterval(timer);
  }, [loadAll]);

  // 「查看详情」：Dots chat 触发后滚动到对应告警并闪烁高亮
  useEffect(() => {
    if (!focusSignal?.id) return;
    const el = document.querySelector(`[data-alert-id="${focusSignal.id}"]`) as HTMLElement | null;
    if (!el) return;
    el.scrollIntoView({ behavior: 'smooth', block: 'center' });
    el.style.transition = 'background 0.4s ease';
    el.style.background = 'rgba(22,119,255,0.12)';
    const t = setTimeout(() => {
      el.style.background = '';
    }, 1600);
    return () => clearTimeout(t);
  }, [focusSignal]);

  const up = health?.status === 'UP';
  const failedTasks = alerts.length;
  // 告警数用 /container-alerts/count 的准确计数（列表已按最近 200 条截断，resolved 会漏数）；
  // 计数接口失败回退到列表逐条统计（active 全量，resolved 最多 200，误差可接受）。
  const activeContainerLines = containerAlertCounts.activeCount || containerAlerts.reduce(
    (n, c) => n + c.lines.filter((l) => l.status !== 'resolved').length, 0);
  const resolvedContainerLines = containerAlertCounts.resolvedCount || containerAlerts.reduce(
    (n, c) => n + c.lines.filter((l) => l.status === 'resolved').length, 0);
  const foundCount = failedTasks + activeContainerLines;
  const activeCount = failedTasks + activeContainerLines;

  // 「小智」最近动作：巡检 + 发现告警 + 消解告警，按时间倒序
  const activities = useMemo<Activity[]>(() => {
    const list: Activity[] = [];
    if (lastScan) {
      list.push({ time: toTs(lastScan), text: <>完成第 {rounds} 轮全平台巡检</>, tone: 'patrol' });
    }
    for (const c of containerAlerts) {
      for (const l of c.lines) {
        if (l.status === 'resolved') {
          list.push({ time: toTs(l.time), text: <>已恢复 <b>{c.container}</b> 容器告警</>, tone: 'resolved' });
        } else {
          list.push({
            time: toTs(l.time),
            text: <>发现 <b>{c.container}</b> {l.level === 'error' ? '错误' : '警告'}</>,
            tone: 'found',
          });
        }
      }
    }
    for (const a of alerts) {
      list.push({ time: toTs(a.time), text: <>发现 <b>{a.sourceLabel}</b> 异常：{a.title}</>, tone: 'found' });
    }
    return list.sort((x, y) => y.time - x.time);
  }, [lastScan, rounds, containerAlerts, alerts]);

  /** 当前日志告警：把容器日志行与作业类告警拍平成统一表格行（分类/名称/说明/日志详情/消除建议/状态/时间/操作） */
  type LogAlertRow = {
    id: string;
    category: 'container' | 'pipeline' | 'mdp';
    name: string;
    description?: string;
    logDetail?: string;
    suggestion?: string;
    status: 'active' | 'resolved';
    time?: string;
    link?: string;
  };

  const logAlertRows = useMemo<LogAlertRow[]>(() => {
    const rows: LogAlertRow[] = [];
    containerAlerts.forEach((c) => {
      c.lines.forEach((l, i) => {
        const resolved = l.status === 'resolved';
        rows.push({
          id: l.id || `container_${c.container}_${i}`,
          category: 'container',
          name: c.container,
          description: l.aiTitle || l.aiSummary || (resolved ? '容器告警已恢复' : (l.level === 'error' ? '容器日志错误' : '容器日志警告')),
          logDetail: l.message,
          suggestion: l.aiSuggestion || l.reason,
          status: resolved ? 'resolved' : 'active',
          time: l.time,
        });
      });
    });
    alerts.forEach((a) => {
      rows.push({
        id: a.id,
        category: a.source,
        name: a.title,
        description: a.detail,
        status: 'active',
        time: a.time,
        link: a.link,
      });
    });
    // 异常项优先展示在顶部，已恢复的排在其后；同一状态下按最新时间倒序
    return rows.sort((x, y) => {
      const statusDiff = (x.status === 'active' ? 0 : 1) - (y.status === 'active' ? 0 : 1);
      if (statusDiff !== 0) return statusDiff;
      return toTs(y.time) - toTs(x.time);
    });
  }, [containerAlerts, alerts]);

  // 「x 项异常」筛选：只看异常项（作业类告警恒为 active，容器告警按 status 过滤）；无异常时回退全量
  const visibleRows = onlyActive && activeCount > 0
    ? logAlertRows.filter((r) => r.status === 'active')
    : logAlertRows;

  return (
    <>
      {/* 数字员工「小智」值守身份 + 值守统计 */}
      <Hero
        startTs={dutyStart.current}
        rounds={rounds}
        found={foundCount}
        resolved={resolvedContainerLines}
        onFoundClick={scrollToLogAlerts}
      />

      {/* 小智最近动作（主动巡检 / 发现 / 消解） */}
      <div className="ds-activity">
        <span className="ds-activity-label">小智最近动作</span>
        {activities.length === 0 ? (
          <span className="ds-status-sub">尚未产生值守记录</span>
        ) : (
          activities.slice(0, 6).map((a, i) => (
            <span key={i} className={`ds-activity-item ds-activity-${a.tone}`}>
              <span className="ds-activity-dot" />
              <span>{a.text}</span>
              {a.time ? <span className="ds-activity-time">{formatClock(a.time)}</span> : null}
            </span>
          ))
        )}
      </div>

      {/* 状态横幅 */}
      <div className="ds-status">
        <span
          className="ds-status-dot"
          style={{
            background: health ? (up ? '#52c41a' : '#ff4d4f') : 'rgba(0,0,0,0.25)',
          }}
        />
        <span className="ds-status-text">
          {health ? (up ? 'OntoMind 运行正常' : 'OntoMind 存在异常') : 'OntoMind 状态未知'}
        </span>
        {health?.version && (
          <span className="ds-badge" style={{ background: 'rgba(22,119,255,0.08)', color: '#1677ff', borderColor: 'rgba(22,119,255,0.25)' }}>
            版本 {health.version}
          </span>
        )}
        <span className="ds-status-sub">最近巡检：{formatTime(lastScan || health?.timestamp)}</span>
        {!up && health && (
          <span className="ds-badge" style={{ background: 'rgba(255,77,79,0.08)', color: '#ff4d4f', borderColor: 'rgba(255,77,79,0.25)' }}>
            {health.message || '服务异常'}
          </span>
        )}
        <Button size="small" icon={<ReloadOutlined />} onClick={loadAll} loading={loading} style={{ marginLeft: 'auto' }}>
          刷新
        </Button>
      </div>

      {loading && !stats ? (
        <Skeleton active paragraph={{ rows: 6 }} />
      ) : (
        <>
          {/* 平台统计 KPI */}
          <Row gutter={[12, 12]}>
            <Col xs={12} sm={8} md={4}><Kpi icon={<UserOutlined />} label="用户 / 在线" value={stats?.users ?? 0} suffix={`/ ${stats?.onlineUsers ?? 0}`} /></Col>
            <Col xs={12} sm={8} md={4}><Kpi icon={<DatabaseOutlined />} label="数据源" value={stats?.dataSources ?? 0} /></Col>
            <Col xs={12} sm={8} md={4}><Kpi icon={<ApartmentOutlined />} label="本体模型" value={stats?.ontologies ?? 0} /></Col>
            <Col xs={12} sm={8} md={4}><Kpi icon={<TeamOutlined />} label="租户 / 实例" value={stats?.tenants ?? 0} suffix={`/ ${stats?.instances ?? 0}`} /></Col>
            <Col xs={12} sm={8} md={4}><Kpi icon={<FileOutlined />} label="文件" value={stats?.files ?? 0} /></Col>
            <Col xs={12} sm={8} md={4}><Kpi icon={<ThunderboltOutlined />} label="技能" value={stats?.skills ?? 0} /></Col>
          </Row>

          {/* 系统资源监控 */}
          {resources && (resources.cpu || resources.memory || resources.disk || resources.network) && (
            <Panel
              title={<><DashboardOutlined /> 系统资源监控</>}
              extra={<span className="ds-status-sub">CPU / 内存 / 磁盘 / 网络 IO</span>}
            >
              <Row gutter={[16, 8]}>
                <Col xs={24} sm={12} lg={6}>
                  <Meter
                    label="CPU 使用率"
                    percent={resources.cpu?.usagePercent}
                    detail={`负载 1/5/15 分钟：${resources.cpu?.load1 ?? '—'} / ${resources.cpu?.load5 ?? '—'} / ${resources.cpu?.load15 ?? '—'}`}
                  />
                </Col>
                <Col xs={24} sm={12} lg={6}>
                  <Meter
                    label="内存"
                    percent={resources.memory?.usagePercent}
                    detail={`已用 ${formatBytes(resources.memory?.usedBytes)} / ${formatBytes(resources.memory?.totalBytes)}`}
                  />
                </Col>
                <Col xs={24} sm={12} lg={6}>
                  <div style={{ fontSize: 13, color: 'rgba(0,0,0,0.65)', marginBottom: 6 }}>磁盘</div>
                  {(!resources.disk || resources.disk.length === 0) ? (
                    <span className="ds-status-sub">暂无磁盘数据</span>
                  ) : (
                    resources.disk.map((d, i) => (
                      <Meter
                        key={i}
                        label={d.mount || d.filesystem || ''}
                        percent={d.usagePercent}
                        detail={`${formatBytes(d.usedBytes)} / ${formatBytes(d.totalBytes)}`}
                      />
                    ))
                  )}
                </Col>
                <Col xs={24} sm={12} lg={6}>
                  <div style={{ fontSize: 13, color: 'rgba(0,0,0,0.65)', marginBottom: 6 }}>网络 IO</div>
                  <div className="ds-job-grid" style={{ gridTemplateColumns: 'repeat(2,1fr)' }}>
                    <div className="ds-job-cell">
                      <div className="ds-job-num" style={{ fontSize: 18, color: '#1677ff' }}>{formatBytes(resources.network?.rxRate)}</div>
                      <div className="ds-job-lbl">接收速率</div>
                    </div>
                    <div className="ds-job-cell">
                      <div className="ds-job-num" style={{ fontSize: 18, color: '#1677ff' }}>{formatBytes(resources.network?.txRate)}</div>
                      <div className="ds-job-lbl">发送速率</div>
                    </div>
                  </div>
                  <div className="ds-status-sub" style={{ marginTop: 8 }}>
                    累计接收 {formatBytes(resources.network?.rxBytes)} · 发送 {formatBytes(resources.network?.txBytes)}
                  </div>
                </Col>
              </Row>
            </Panel>
          )}

          {/* 作业统计 */}
          <Row gutter={[12, 12]}>
            <Col xs={24} md={12}>
              <JobCard title="实例化流水线" stats={stats?.pipelines ?? { total: 0, running: 0, failed: 0 }} link="/instantiation/pipeline" />
            </Col>
            <Col xs={24} md={12}>
              <JobCard title="多模计算任务" stats={stats?.mdpJobs ?? { total: 0, running: 0, failed: 0 }} link="/mdp/jobs" />
            </Col>
          </Row>

          {/* 日志告警 + 待办 */}
          <Row gutter={[12, 12]}>
            <Col xs={24} lg={24}>
              <div ref={logAlertsRef}>
              <Panel
                title="日志告警"
                extra={
                  <Space size={8}>
                    {activeCount === 0
                      ? <span className="ds-badge" style={{ background: 'rgba(82,196,26,0.12)', color: '#52c41a', borderColor: 'rgba(82,196,26,0.3)' }}><CheckCircleOutlined /> 无异常</span>
                      : (
                        <span
                          className="ds-badge"
                          role="button"
                          tabIndex={0}
                          onClick={() => setOnlyActive(v => !v)}
                          onKeyDown={(e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); setOnlyActive(v => !v); } }}
                          title={onlyActive ? '已筛选异常项，点击显示全部告警' : '点击筛选异常项，快速定位问题'}
                          style={{ background: 'rgba(255,77,79,0.12)', color: '#ff4d4f', borderColor: onlyActive ? '#ff4d4f' : 'rgba(255,77,79,0.25)', cursor: 'pointer', userSelect: 'none' }}
                        >
                          <CloseCircleOutlined /> {activeCount} 项异常{onlyActive ? ' · 已筛选' : ''}
                        </span>
                      )}
                    {onlyActive && activeCount > 0 && (
                      <Button size="small" type="link" onClick={() => setOnlyActive(false)}>显示全部</Button>
                    )}
                    <Button size="small" onClick={() => setHistoryOpen(true)}>查看历史</Button>
                  </Space>
                }
              >
                {/* 当前日志告警：与「历史日志告警」一致的表格展示（分类/名称/说明/日志详情/消除建议/状态/时间/操作） */}
                <Table<LogAlertRow>
                  rowKey={(r) => r.id}
                  size="small"
                  dataSource={visibleRows}
                  scroll={{ x: 1280, y: 320 }}
                  pagination={false}
                  locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无日志告警" /> }}
                  onRow={(r) => (r.id ? ({ 'data-alert-id': r.id } as any) : {})}
                  columns={[
                    {
                      title: '告警分类', dataIndex: 'category', width: 120,
                      render: (c: LogAlertRow['category']) => {
                        const meta = ALERT_CATEGORY_META[c] || { label: c, color: '#8c8c8c' };
                        return <Tag style={{ background: `${meta.color}1a`, color: meta.color, borderColor: `${meta.color}66` }}>{meta.label}</Tag>;
                      },
                    },
                    {
                      title: '告警名称', dataIndex: 'name', width: 180,
                      render: (v: string) => <LongText text={v} />,
                    },
                    {
                      title: '告警说明', dataIndex: 'description', width: 200,
                      render: (v: string) => <LongText text={v} />,
                    },
                    {
                      title: '日志详情', dataIndex: 'logDetail', width: 260,
                      render: (v: string) => <LongText text={v} mono />,
                    },
                    {
                      title: '消除建议', dataIndex: 'suggestion', width: 200,
                      render: (v: string) => <LongText text={v} />,
                    },
                    {
                      title: '状态', dataIndex: 'status', width: 90,
                      render: (s: LogAlertRow['status']) => s === 'resolved'
                        ? <Tag color="green">已恢复</Tag>
                        : <Tag color="red">异常</Tag>,
                    },
                    {
                      title: '时间', dataIndex: 'time', width: 140,
                      render: (v: string) => <span style={{ fontSize: 12, color: 'rgba(0,0,0,0.45)' }}>{formatTime(v)}</span>,
                    },
                    {
                      title: '操作', key: 'action', width: 150, fixed: 'right',
                      render: (_: any, row: LogAlertRow) => {
                        // 容器告警：与历史日志告警一致，提供手工恢复 / 删除（id 为落库记录 id）
                        if (row.category === 'container') {
                          return (
                            <Space size={4}>
                              {row.status === 'active' && (
                                <Button type="link" size="small" icon={<CheckCircleOutlined />} onClick={() => onResolveAlert('container', row.id)}>
                                  手工恢复
                                </Button>
                              )}
                              <Popconfirm title="确定删除该告警？" description="删除后该告警不再展示，也不会被重新扫描生成。" onConfirm={() => onDeleteAlert('container', row.id)}>
                                <Button type="link" size="small" danger icon={<DeleteOutlined />}>删除</Button>
                              </Popconfirm>
                            </Space>
                          );
                        }
                        // 作业类告警：跳转到对应页面处理
                        return row.link ? (
                          <Button type="link" size="small" onClick={() => navigate(row.link!)}>
                            去处理 <ArrowRightOutlined />
                          </Button>
                        ) : <span style={{ color: 'rgba(0,0,0,0.25)' }}>—</span>;
                      },
                    },
                  ]}
                />
              </Panel>
              </div>
            </Col>
          </Row>

          <div className="ds-footer">
            主动值守：系统资源监控与容器日志告警由后端 monitor 接口提供（容器日志每 5 分钟扫描落库）；系统统计与健康度为平台级共享。
          </div>
        </>
      )}

      <AlertHistoryDrawer open={historyOpen} onClose={() => setHistoryOpen(false)} />
    </>
  );
};

export default ProactiveTab;
