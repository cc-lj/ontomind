/**
 * DecisionAudit — 决策审计（决策一等节点 + PROV-O 溯源）
 *
 * 一级菜单页：决策列表（按类型/实例库/关键词/时间过滤）+ 决策详情抽屉（概览 / PROV-O 溯源图 / 相似决策）。
 * 数据来源：Java 后端 /api/v1/decisions（PostgreSQL 元数据 + TDB2 PROV-O 命名图）。
 */
import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Card, Table, Tag, Space, Button, Input, Select, DatePicker, Drawer, Descriptions,
  Typography, Tabs, Empty, Tooltip, message, Badge, Modal, Form, InputNumber, Switch,
  Alert, Divider, Spin, Timeline,
} from 'antd';
import {
  ReloadOutlined, SearchOutlined, AuditOutlined, EyeOutlined,
  NodeIndexOutlined, HistoryOutlined, BranchesOutlined, DeleteOutlined, SettingOutlined,
  ApartmentOutlined,
} from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import dayjs, { Dayjs } from 'dayjs';
import {
  listDecisions, getDecisionDetail, getDecisionProvenance, getSimilarDecisions,
  batchDeleteDecisions, getDecisionTaskFlow, runDecisionArchive,
} from '@/api/decisionAudit';
import type {
  Decision, DecisionDetail, ProvenanceGraph as ProvenanceGraphData, DecisionEntity,
  DecisionTaskFlow,
} from '@/api/decisionAudit';
import { listOntologyKbs } from '@/api/multiModalKnowledge';
import type { KbOption } from '@/api/multiModalKnowledge';
import { getSystemConfigs, updateSystemConfigs } from '@/api/systemConfig';
import { isAdmin } from '@/utils/auth';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import MarkdownTable from '@/components/MarkdownTable';
import ProvenanceGraph from './ProvenanceGraph';

const { Text } = Typography;
const { RangePicker } = DatePicker;

const TYPE_OPTIONS = [
  { label: '全部类型', value: '' },
  { label: 'QUERY · 问答', value: 'QUERY' },
  { label: 'INSERT · 知识新增', value: 'INSERT' },
  { label: 'UPDATE · 知识修正', value: 'UPDATE' },
  { label: 'DELETE · 知识删除', value: 'DELETE' },
  { label: 'ACTION · 动作', value: 'ACTION' },
  { label: 'TOOL · 工具调用', value: 'TOOL' },
];

const TYPE_COLOR: Record<string, string> = {
  QUERY: 'blue', INSERT: 'geekblue', UPDATE: 'green', DELETE: 'red', INFER: 'purple', ACTION: 'orange', TOOL: 'cyan',
};

const TYPE_LABEL: Record<string, string> = {
  QUERY: '问答', INSERT: '知识新增', UPDATE: '知识修正', DELETE: '知识删除', INFER: '推理', ACTION: '动作', TOOL: '工具调用',
};

function parseJson<T = any>(s: string | undefined | null): T | null {
  if (!s) return null;
  try { return JSON.parse(s) as T; } catch { return null; }
}

function prettyJson(s: string | undefined | null): string {
  const obj = parseJson(s);
  if (obj === null) return s || '';
  return JSON.stringify(obj, null, 2);
}

function extractQuestion(d: Decision): string {
  const scenario = parseJson<Record<string, any>>(d.scenario);
  return scenario?.question || scenario?.updateInstruction || scenario?.instruction || scenario?.message || '';
}

function formatDuration(ms: number | undefined | null): string {
  if (ms === undefined || ms === null) return '-';
  if (ms < 1000) return `${ms}ms`;
  return `${(ms / 1000).toFixed(2)}s`;
}

/** 概览 Tab：决策元数据 + scenario/reasoning/outcome JSON */
const OverviewTab: React.FC<{ detail: DecisionDetail; instances: KbOption[] }> = ({ detail, instances }) => {
  const d = detail.decision;
  const instanceKb = instances.find((x) => x.value === d.instanceId);
  const items = [
    { key: 'type', label: '类型', children: <Tag color={TYPE_COLOR[d.type]}>{d.type}</Tag> },
    { key: 'confidence', label: '置信度', children: d.confidence != null ? `${(d.confidence * 100).toFixed(0)}%` : '-' },
    { key: 'actor', label: '执行者', children: `${d.actorType || '-'} / ${d.actorId || '-'}` },
    { key: 'duration', label: '耗时', children: formatDuration(d.durationMs) },
    {
      key: 'instance',
      label: '实例库',
      children: d.instanceId ? (
        <Tooltip title={d.instanceId}>{instanceKb?.label || d.instanceId}</Tooltip>
      ) : '-',
    },
    { key: 'model', label: '模型', children: d.model || '-' },
    { key: 'provider', label: '供应商', children: d.provider || '-' },
    { key: 'createdAt', label: '记录时间', children: d.createdAt ? dayjs(d.createdAt).format('YYYY-MM-DD HH:mm:ss') : '-' },
  ];
  return (
    <div>
      <Descriptions size="small" column={2} bordered style={{ marginBottom: 16 }}>
        {items.map((it) => (
          <Descriptions.Item key={it.key} label={it.label} span={it.key === 'instance' ? 2 : 1}>
            {it.children}
          </Descriptions.Item>
        ))}
      </Descriptions>
      {d.decisionGraphUri && (
        <div style={{ marginBottom: 16 }}>
          <Text type="secondary" style={{ fontSize: 12 }}>PROV-O 命名图：</Text>
          <Text copyable style={{ fontSize: 12 }} code>{d.decisionGraphUri}</Text>
        </div>
      )}
      <JsonSection title="场景 (scenario)" jsonStr={d.scenario} />
      <JsonSection title="推理 (reasoning)" jsonStr={d.reasoning} />
      <OutcomeSection jsonStr={d.outcome} />
      {detail.entities.length > 0 && (
        <div>
          <Text strong style={{ display: 'block', marginBottom: 8 }}>关联实体 ({detail.entities.length})</Text>
          <EntityTable entities={detail.entities} />
        </div>
      )}
    </div>
  );
};

const JsonSection: React.FC<{ title: string; jsonStr: string }> = ({ title, jsonStr }) => {
  const text = prettyJson(jsonStr);
  if (!text) return null;
  return (
    <div style={{ marginBottom: 12 }}>
      <Text strong style={{ display: 'block', marginBottom: 4 }}>{title}</Text>
      <pre style={{
        background: '#f7f8fa', border: '1px solid #eef0f2', borderRadius: 6,
        padding: '10px 12px', fontSize: 12,
        whiteSpace: 'pre-wrap', wordBreak: 'break-all', margin: 0,
      }}>{text}</pre>
    </div>
  );
};

/**
 * 结果 (outcome) 区块：answer 字段通常是 Markdown（含表格），按 Chat 页面风格渲染；
 * 其余结构化字段（status/sparql/resultCount 等）仍以 JSON 展示。
 */
const OutcomeSection: React.FC<{ jsonStr: string }> = ({ jsonStr }) => {
  const obj = parseJson<Record<string, any>>(jsonStr);
  // 非 JSON 时退回原文展示
  if (obj === null || typeof obj !== 'object') {
    return jsonStr ? <JsonSection title="结果 (outcome)" jsonStr={jsonStr} /> : null;
  }
  const { answer, ...rest } = obj;
  const hasAnswer = typeof answer === 'string' && answer.trim().length > 0;
  const restText = Object.keys(rest).length > 0 ? JSON.stringify(rest, null, 2) : '';

  return (
    <div style={{ marginBottom: 12 }}>
      <Text strong style={{ display: 'block', marginBottom: 4 }}>结果 (outcome)</Text>
      {hasAnswer && (
        <div
          className="markdown-body"
          style={{
            border: '1px solid #eef0f2', borderRadius: 6, padding: '10px 14px',
            fontSize: 14, lineHeight: 1.7, background: '#fff',
            marginBottom: restText ? 8 : 0,
          }}
        >
          <ReactMarkdown
            remarkPlugins={[remarkGfm]}
            components={{ table: (props) => <MarkdownTable {...props} /> }}
          >
            {answer}
          </ReactMarkdown>
        </div>
      )}
      {restText && (
        <pre style={{
          background: '#f7f8fa', border: '1px solid #eef0f2', borderRadius: 6,
          padding: '10px 12px', fontSize: 12,
          whiteSpace: 'pre-wrap', wordBreak: 'break-all', margin: 0,
        }}>{restText}</pre>
      )}
    </div>
  );
};

const EntityTable: React.FC<{ entities: DecisionEntity[] }> = ({ entities }) => (
  <Table
    size="small"
    rowKey="id"
    pagination={false}
    dataSource={entities}
    columns={[
      { title: '标签', dataIndex: 'label', ellipsis: true },
      { title: '类型', dataIndex: 'entityType', ellipsis: true, render: (v: string) => v || '-' },
      {
        title: 'IRI', dataIndex: 'iri', ellipsis: true,
        render: (v: string) => <Tooltip title={v}><Text copyable style={{ fontSize: 12 }}>{v}</Text></Tooltip>,
      },
    ]}
  />
);

/** 决策详情抽屉 */
const DecisionDetailDrawer: React.FC<{
  decisionId: string | null;
  instances: KbOption[];
  onClose: () => void;
  onOpenDecision: (id: string) => void;
}> = ({ decisionId, instances, onClose, onOpenDecision }) => {
  const [detail, setDetail] = useState<DecisionDetail | null>(null);
  const [prov, setProv] = useState<ProvenanceGraphData | null>(null);
  const [similar, setSimilar] = useState<Decision[]>([]);
  const [detailLoading, setDetailLoading] = useState(false);
  const [provLoading, setProvLoading] = useState(false);
  const [similarLoading, setSimilarLoading] = useState(false);
  const [activeKey, setActiveKey] = useState('overview');

  useEffect(() => {
    if (!decisionId) return;
    setDetail(null); setProv(null); setSimilar([]);
    setActiveKey('overview'); // 切换到新决策（含从相似决策点「查看」）时回到概览，避免停在空白的相似页
    setDetailLoading(true);
    getDecisionDetail(decisionId)
      .then(setDetail)
      .catch((e) => message.error('加载决策详情失败: ' + (e?.message || '未知错误')))
      .finally(() => setDetailLoading(false));
  }, [decisionId]);

  const loadProv = useCallback(() => {
    if (!decisionId || prov) return;
    setProvLoading(true);
    getDecisionProvenance(decisionId)
      .then(setProv)
      .catch(() => setProv({ decisionId, graphUri: '', nodes: [], edges: [] }))
      .finally(() => setProvLoading(false));
  }, [decisionId, prov]);

  const loadSimilar = useCallback(() => {
    if (!decisionId || similar.length > 0) return;
    setSimilarLoading(true);
    getSimilarDecisions(decisionId)
      .then(setSimilar)
      .catch(() => setSimilar([]))
      .finally(() => setSimilarLoading(false));
  }, [decisionId, similar.length]);

  const tabs = [
    {
      key: 'overview',
      label: <span><AuditOutlined /> 决策概览</span>,
      children: detail ? <OverviewTab detail={detail} instances={instances} /> : <Empty description="暂无数据" />,
    },
    {
      key: 'prov',
      label: <span><NodeIndexOutlined /> 溯源图</span>,
      children: <ProvenanceGraph nodes={prov?.nodes || []} edges={prov?.edges || []} loading={provLoading} instances={instances} />,
    },
    {
      key: 'similar',
      label: <span><HistoryOutlined /> 相似决策</span>,
      children: similarLoading ? <Empty description="加载中…" /> : (
        <SimilarList
          decisions={similar}
          instances={instances}
          onOpenDecision={(id) => { onOpenDecision(id); setProv(null); setSimilar([]); }}
        />
      ),
    },
  ];

  return (
    <Drawer
      title={<Space><BranchesOutlined /> 决策详情 {decisionId && <Text type="secondary" style={{ fontSize: 12 }}>{decisionId}</Text>}</Space>}
      width={820}
      open={!!decisionId}
      onClose={onClose}
      destroyOnClose
    >
      <Tabs
        activeKey={activeKey}
        items={tabs}
        onChange={(key) => {
          setActiveKey(key);
          if (key === 'prov') loadProv();
          if (key === 'similar') loadSimilar();
        }}
        tabBarExtraContent={detail ? (
          <Badge color={TYPE_COLOR[detail.decision.type]} text={TYPE_LABEL[detail.decision.type] || detail.decision.type} />
        ) : null}
      />
    </Drawer>
  );
};

const SimilarList: React.FC<{ decisions: Decision[]; instances: KbOption[]; onOpenDecision: (id: string) => void }> = ({ decisions, instances, onOpenDecision }) => {
  if (decisions.length === 0) return <Empty description="暂无相似决策" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
  return (
    <Table
      size="small"
      rowKey="id"
      pagination={false}
      dataSource={decisions}
      scroll={{ x: 820 }}
      columns={[
        { title: '类型', dataIndex: 'type', width: 52, render: (v: string) => <Tag color={TYPE_COLOR[v]}>{TYPE_LABEL[v] || v}</Tag> },
        { title: '场景/问题', dataIndex: 'scenario', width: 320, ellipsis: true, render: (_: string, r: Decision) => extractQuestion(r) || '-' },
        { title: '置信度', dataIndex: 'confidence', width: 76, render: (v: number) => v != null ? `${(v * 100).toFixed(0)}%` : '-' },
        {
          title: '实例库', dataIndex: 'instanceId', width: 195, ellipsis: true,
          render: (v: string) => {
            const k = instances.find((x) => x.value === v);
            const label = k?.label || v || '-';
            return <Text ellipsis={{ tooltip: label }}>{label}</Text>;
          },
        },
        { title: '模型', dataIndex: 'model', width: 140, ellipsis: true, render: (_: string, r: Decision) => (r.provider ? `${r.model || '-'} · ${r.provider}` : (r.model || '-')) },
        { title: '执行者', dataIndex: 'actorId', width: 110, ellipsis: true, render: (v: string) => (v ? <Text ellipsis={{ tooltip: v }}>{v}</Text> : '-') },
        { title: '耗时', dataIndex: 'durationMs', width: 80, render: (v: number) => formatDuration(v) },
        { title: '记录时间', dataIndex: 'createdAt', width: 160, render: (v: string) => v ? dayjs(v).format('YYYY-MM-DD HH:mm:ss') : '-' },
        {
          title: '操作', key: 'action', width: 80,
          render: (_, r: Decision) => <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => onOpenDecision(r.id)}>查看</Button>,
        },
      ]}
    />
  );
};

/** 决策审计设置（管理员）：保留期 + 自动归档开关，读写后端 system-configs */
const DecisionAuditSettings: React.FC<{ open: boolean; onClose: () => void }> = ({ open, onClose }) => {
  const [form] = Form.useForm();
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [archiving, setArchiving] = useState(false);

  const loadSettings = useCallback(async () => {
    setLoading(true);
    try {
      const list = await getSystemConfigs();
      const map: Record<string, string> = {};
      list.forEach((c) => { map[c.configKey] = c.configValue; });
      const retentionRaw = map['decision.audit.retention-days'];
      form.setFieldsValue({
        retentionDays: retentionRaw == null || retentionRaw === '' ? 30 : Number(retentionRaw),
        archiveEnabled: map['decision.audit.archive-enabled'] == null ? true : map['decision.audit.archive-enabled'] === 'true',
      });
    } catch { /* 拦截器已提示 */ }
    setLoading(false);
  }, [form]);

  useEffect(() => { if (open) loadSettings(); }, [open, loadSettings]);

  const handleSave = async () => {
    try {
      const values = await form.validateFields();
      setSaving(true);
      await updateSystemConfigs({
        'decision.audit.retention-days': String(values.retentionDays),
        'decision.audit.archive-enabled': String(values.archiveEnabled),
      });
      message.success('已保存，下次归档任务生效');
      onClose();
    } catch { /* 校验失败或拦截器已提示 */ }
    setSaving(false);
  };

  const handleRunArchive = async () => {
    setArchiving(true);
    try {
      const count = await runDecisionArchive();
      message.success(count > 0 ? `归档完成，本轮归档 ${count} 条决策` : '归档完成，系统中暂无决策可归档');
    } catch { /* 拦截器已提示 */ }
    setArchiving(false);
  };

  return (
    <Modal
      title="决策审计设置"
      open={open}
      onCancel={onClose}
      onOk={handleSave}
      okText="保存"
      confirmLoading={saving}
      width={560}
      footer={[
        <Tooltip key="archive-tip" title="无视保留期，将当前全部决策（含最新）立即转存到 MinIO 冷存储，并从热存储移除">
          <Button key="archive" type="default" loading={archiving} onClick={handleRunArchive} style={{ marginRight: 'auto' }}>
            立即归档
          </Button>
        </Tooltip>,
        <Button key="cancel" onClick={onClose}>
          取消
        </Button>,
        <Button key="ok" type="primary" loading={saving} onClick={handleSave}>
          保存
        </Button>,
      ]}
    >
      {loading ? (
        <div style={{ textAlign: 'center', padding: 24 }}>加载中…</div>
      ) : (
        <>
          <Form form={form} layout="vertical">
            <Form.Item
              name="retentionDays"
              label="热存储保留天数"
              extra="自动归档（定时任务）会把超过保留期的决策转存到 MinIO 冷存储；「立即归档」则无视保留期、转存当前全部决策"
              rules={[{ required: true, message: '请输入保留天数' }]}
            >
              <InputNumber min={1} max={3650} style={{ width: 200 }} />
            </Form.Item>
            <Form.Item
              name="archiveEnabled"
              label="自动归档"
              valuePropName="checked"
              extra="关闭后定时任务不再转存过期决策"
            >
              <Switch />
            </Form.Item>
          </Form>

          <Divider style={{ margin: '16px 0' }} />
          <Alert
            type="info"
            message="转存位置"
            description={(
              <div>
                <div>归档对象写入 MinIO 对象存储（复用非结构化数据的存储桶）：</div>
                <ul style={{ margin: '8px 0 0', paddingLeft: 20 }}>
                  <li>桶名：<Text code>ontomind-files</Text>（后端 file.storage.minio.bucket 配置，默认值）</li>
                  <li>对象键：<Text code>{'decision-archive/{年}/{月}/{决策ID}.json'}</Text></li>
                  <li>每个 JSON 含：决策元数据 + 关联实体 + 链接 + PROV-O 溯源图（TTL）</li>
                </ul>
              </div>
            )}
          />
          <Alert
            type="info"
            style={{ marginTop: 12 }}
            message="如何查看已归档数据"
            description={(
              <div>
                <div>归档为冷存储，不进前端决策列表。查看方式：</div>
                <ul style={{ margin: '8px 0 0', paddingLeft: 20 }}>
                  <li>在「非结构化数据管理」页面的 <Text code>决策归档</Text> 目录中直接浏览并下载单个 JSON，无需登录 MinIO 控制台</li>
                </ul>
              </div>
            )}
          />
        </>
      )}
    </Modal>
  );
};

/** 步骤决策的输入参数（scenario.input） */
function stepInput(step: Decision): string {
  const s = parseJson<Record<string, any>>(step.scenario);
  const v = s?.input;
  if (v == null || v === '') return '';
  return typeof v === 'string' ? v : JSON.stringify(v);
}

/** 步骤决策的输出（outcome.output） */
function stepOutput(step: Decision): string {
  const o = parseJson<Record<string, any>>(step.outcome);
  const v = o?.output;
  if (v == null || v === '') return '';
  return typeof v === 'string' ? v : JSON.stringify(v);
}

/** 步骤决策的来源 MCP 服务名（scenario.server） */
function stepServer(step: Decision): string {
  const s = parseJson<Record<string, any>>(step.scenario);
  return typeof s?.server === 'string' ? s.server : '';
}

/** 任务流程详情抽屉：根决策 + 按执行顺序排列的步骤（时间线） */
const TaskFlowDrawer: React.FC<{
  taskId: string | null;
  onClose: () => void;
  onOpenDecision: (id: string) => void;
}> = ({ taskId, onClose, onOpenDecision }) => {
  const [flow, setFlow] = useState<DecisionTaskFlow | null>(null);
  const [loading, setLoading] = useState(false);

  useEffect(() => {
    if (!taskId) return;
    setFlow(null);
    setLoading(true);
    getDecisionTaskFlow(taskId)
      .then(setFlow)
      .catch((e) => message.error('加载任务流程失败: ' + (e?.message || '未知错误')))
      .finally(() => setLoading(false));
  }, [taskId]);

  const root = flow?.root || null;
  const steps = flow?.steps || [];
  const rootAnswer = root ? (parseJson<Record<string, any>>(root.outcome)?.answer || '') : '';

  return (
    <Drawer
      title={<Space><ApartmentOutlined /> 任务流程 {taskId && <Text type="secondary" style={{ fontSize: 12 }}>{taskId}</Text>}</Space>}
      width={860}
      open={!!taskId}
      onClose={onClose}
      destroyOnClose
    >
      {loading ? (
        <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>
      ) : (
        <>
          {root && (
            <Card
              size="small"
              title={<Space><BranchesOutlined /> 根决策 <Tag color={TYPE_COLOR[root.type]}>{TYPE_LABEL[root.type] || root.type}</Tag></Space>}
              style={{ marginBottom: 16 }}
              extra={(
                <Button type="link" size="small" onClick={() => onOpenDecision(root.id)}>查看详情</Button>
              )}
            >
              <Descriptions size="small" column={2} bordered>
                <Descriptions.Item label="问题" span={2}>{extractQuestion(root) || '-'}</Descriptions.Item>
                <Descriptions.Item label="执行者">{root.actorId || '-'}</Descriptions.Item>
                <Descriptions.Item label="耗时">{formatDuration(root.durationMs)}</Descriptions.Item>
                <Descriptions.Item label="模型">{root.model || '-'}</Descriptions.Item>
                <Descriptions.Item label="供应商">{root.provider || '-'}</Descriptions.Item>
                {rootAnswer && <Descriptions.Item label="回答" span={2}>{rootAnswer}</Descriptions.Item>}
              </Descriptions>
            </Card>
          )}

          <Text strong style={{ display: 'block', marginBottom: 12 }}>执行流程（{steps.length} 步）</Text>
          {steps.length === 0 ? (
            <Empty description="本次运行无工具调用" image={Empty.PRESENTED_IMAGE_SIMPLE} />
          ) : (
            <Timeline
              items={steps.map((step, i) => {
                const server = stepServer(step);
                const input = stepInput(step);
                const output = stepOutput(step);
                return {
                  color: 'blue',
                  children: (
                    <div style={{ marginBottom: 4 }}>
                      <Space wrap>
                        <Text strong>{i + 1}.</Text>
                        <Tag color="cyan">{step.toolName || '-'}</Tag>
                        {server && <Tag>{server}</Tag>}
                        {step.model && <Tag color="geekblue">{step.model}</Tag>}
                        {step.provider && <Tag color="purple">{step.provider}</Tag>}
                        <Text type="secondary" style={{ fontSize: 12 }}>{formatDuration(step.durationMs)}</Text>
                        <Text type="secondary" style={{ fontSize: 12 }}>{step.createdAt ? dayjs(step.createdAt).format('HH:mm:ss') : ''}</Text>
                        <Button type="link" size="small" onClick={() => onOpenDecision(step.id)}>详情</Button>
                      </Space>
                      {input && (
                        <div style={{ fontSize: 12, color: '#555', marginTop: 4 }}>
                          <div style={{ marginBottom: 2 }}>输入：</div>
                          <pre style={{
                            background: '#f7f8fa', border: '1px solid #eef0f2', borderRadius: 6,
                            padding: '8px 10px', fontSize: 12,
                            whiteSpace: 'pre-wrap', wordBreak: 'break-all', margin: 0,
                          }}>{input}</pre>
                        </div>
                      )}
                      {output && (
                        <div style={{ fontSize: 12, color: '#555', marginTop: 4 }}>
                          <div style={{ marginBottom: 2 }}>输出：</div>
                          <pre style={{
                            background: '#f7f8fa', border: '1px solid #eef0f2', borderRadius: 6,
                            padding: '8px 10px', fontSize: 12,
                            whiteSpace: 'pre-wrap', wordBreak: 'break-all', margin: 0,
                          }}>{output}</pre>
                        </div>
                      )}
                    </div>
                  ),
                };
              })}
            />
          )}
        </>
      )}
    </Drawer>
  );
};

const DecisionAudit: React.FC = () => {
  const [data, setData] = useState<Decision[]>([]);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(false);
  const [page, setPage] = useState(0);
  const [size, setSize] = useState(20);

  const [type, setType] = useState<string>('');
  const [instanceId, setInstanceId] = useState<string>('');
  const [keyword, setKeyword] = useState<string>('');
  const [range, setRange] = useState<[Dayjs | null, Dayjs | null] | null>(null);

  const [instances, setInstances] = useState<KbOption[]>([]);
  const [detailId, setDetailId] = useState<string | null>(null);
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [flowTaskId, setFlowTaskId] = useState<string | null>(null);
  const admin = isAdmin();

  useEffect(() => {
    listOntologyKbs().then(setInstances).catch(() => setInstances([]));
  }, []);

  const instanceOptions = useMemo(() => instances.map((k) => ({ label: k.label, value: k.value })).sort((a, b) => a.label.localeCompare(b.label)), [instances]);

  const load = useCallback(async (p = page, s = size) => {
    setLoading(true);
    try {
      const params: Record<string, any> = { page: p, size: s, sortBy: 'createdAt', sortDir: 'desc' };
      if (type) params.type = type;
      if (instanceId) params.instanceId = instanceId;
      if (keyword) params.keyword = keyword;
      if (range?.[0]) params.from = range[0].format('YYYY-MM-DDTHH:mm:ss');
      if (range?.[1]) params.to = range[1].format('YYYY-MM-DDTHH:mm:ss');
      const res = await listDecisions(params);
      setData(res.content || []);
      setTotal(res.totalElements || 0);
    } catch (e: any) {
      message.error('加载决策列表失败: ' + (e?.message || '未知错误'));
    } finally {
      setLoading(false);
    }
  }, [page, size, type, instanceId, keyword, range]);

  useEffect(() => {
    load();
  }, [load]);

  /** 删除后刷新：若当前页因删除越界（本页删空且非首页），回退到合法页再加载 */
  const reloadAfterDelete = (deletedCount: number) => {
    const newTotal = Math.max(0, total - deletedCount);
    const lastPage = Math.max(0, Math.ceil(newTotal / size) - 1);
    const nextPage = Math.min(page, lastPage);
    if (nextPage !== page) setPage(nextPage);
    load(nextPage, size);
  };

  const handleBatchDelete = () => {
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedRowKeys.length} 条决策吗？此操作不可恢复。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          const deleted = await batchDeleteDecisions(selectedRowKeys as string[]);
          message.success(`成功删除 ${deleted} 条决策`);
          setSelectedRowKeys([]);
          setDetailId(null);
          reloadAfterDelete(deleted);
        } catch { message.error('批量删除失败'); }
      },
    });
  };

  const handleDeleteOne = (r: Decision) => {
    Modal.confirm({
      title: '确认删除该条决策',
      content: '此操作不可恢复，确定删除吗？',
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await batchDeleteDecisions([r.id]);
          message.success('已删除');
          if (detailId === r.id) setDetailId(null);
          reloadAfterDelete(1);
        } catch { message.error('删除失败'); }
      },
    });
  };

  const columns: ColumnsType<Decision> = [
    {
      title: '场景 / 问题', key: 'scenario', width: 320, ellipsis: true,
      render: (_, r) => {
        const q = extractQuestion(r);
        return q ? (
          <Tooltip title={q}><span>{q}</span></Tooltip>
        ) : <Text type="secondary">-</Text>;
      },
    },
    {
      title: '类型', dataIndex: 'type', width: 63,
      render: (v: string) => <Tag color={TYPE_COLOR[v]}>{TYPE_LABEL[v] || v}</Tag>,
    },
    {
      title: '步数', dataIndex: 'stepCount', width: 72,
      render: (v: number) => <Badge count={v ?? 0} showZero color="#1677ff" />,
    },
    {
      title: '置信度', dataIndex: 'confidence', width: 76,
      render: (v: number) => v != null ? `${(v * 100).toFixed(0)}%` : '-',
    },
    {
      title: '实例库', dataIndex: 'instanceId', width: 234, ellipsis: true,
      render: (v: string) => {
        const k = instances.find((x) => x.value === v);
        const label = k?.label || v || '-';
        return <Text ellipsis={{ tooltip: label }}>{label}</Text>;
      },
    },
    {
      title: '模型 / 供应商', dataIndex: 'model', width: 200, ellipsis: true,
      render: (_: string, r: Decision) => {
        if (!r.model && !r.provider) return '-';
        const tip = r.provider ? `${r.model || '-'} · ${r.provider}` : (r.model || '-');
        return (
          <Tooltip title={tip}>
            <Space size={4}>
              <span>{r.model || '-'}</span>
              {r.provider && <Tag style={{ marginInlineEnd: 0 }}>{r.provider}</Tag>}
            </Space>
          </Tooltip>
        );
      },
    },
    {
      title: '执行者', dataIndex: 'actorId', width: 120, ellipsis: true,
      render: (v: string) => (v ? <Text ellipsis={{ tooltip: v }}>{v}</Text> : '-'),
    },
    { title: '耗时', dataIndex: 'durationMs', width: 80, render: (v: number) => formatDuration(v) },
    {
      title: '记录时间', dataIndex: 'createdAt', width: 170,
      render: (v: string) => v ? dayjs(v).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: '操作', key: 'action', width: 240, fixed: 'right',
      render: (_, r) => (
        <Space size={0}>
          <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => setDetailId(r.id)}>详情</Button>
          {r.taskId && (
            <Button type="link" size="small" icon={<ApartmentOutlined />} onClick={() => setFlowTaskId(r.taskId)}>查看流程</Button>
          )}
          {admin && (
            <Button type="link" size="small" danger icon={<DeleteOutlined />} onClick={() => handleDeleteOne(r)}>删除</Button>
          )}
        </Space>
      ),
    },
  ];

  return (
    <div>
      {/* 标题 */}
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16, flexWrap: 'wrap', gap: 8 }}>
        <Space>
          <BranchesOutlined style={{ fontSize: 18, color: '#1677ff' }} />
          <Text strong style={{ fontSize: 16 }}>决策审计</Text>
          <Text type="secondary" style={{ fontSize: 12 }}>决策一等节点 · PROV-O 溯源（混合存储：PostgreSQL 元数据 + TDB2 命名图）</Text>
        </Space>
        <Space>
          {admin && (
            <Button icon={<SettingOutlined />} onClick={() => setSettingsOpen(true)}>设置</Button>
          )}
          {admin && selectedRowKeys.length > 0 && (
            <Button danger icon={<DeleteOutlined />} onClick={handleBatchDelete}>批量删除 ({selectedRowKeys.length})</Button>
          )}
          <Button icon={<ReloadOutlined />} onClick={() => load()} loading={loading}>刷新</Button>
        </Space>
      </div>

      <>
        {/* 过滤器 */}
        <Card size="small" style={{ marginBottom: 16 }}>
            <Space wrap>
              <Select
                allowClear
                placeholder="类型"
                style={{ width: 180 }}
                value={type || undefined}
                options={TYPE_OPTIONS.filter((o) => o.value !== '')}
                onChange={(v) => { setType(v || ''); setPage(0); }}
              />
              <Select
                allowClear
                showSearch
                optionFilterProp="label"
                placeholder="实例库"
                style={{ width: 260 }}
                value={instanceId || undefined}
                options={instanceOptions}
                onChange={(v) => { setInstanceId(v || ''); setPage(0); }}
              />
              <Input
                allowClear
                prefix={<SearchOutlined />}
                placeholder="关键词（场景/推理/结果）"
                style={{ width: 220 }}
                value={keyword}
                onChange={(e) => setKeyword(e.target.value)}
                onPressEnter={() => { setPage(0); load(0, size); }}
              />
              <RangePicker
                showTime
                value={range}
                onChange={(v) => { setRange(v as any); setPage(0); }}
              />
              <Button type="primary" icon={<SearchOutlined />} onClick={() => { setPage(0); load(0, size); }}>查询</Button>
            </Space>
          </Card>

          {/* 列表 */}
          <Table
            rowKey="id"
            loading={loading}
            columns={columns}
            dataSource={data}
            rowSelection={admin ? {
              selectedRowKeys,
              onChange: setSelectedRowKeys,
            } : undefined}
            scroll={{ x: 1200 }}
            pagination={{
              current: page + 1,
              pageSize: size,
              total,
              showSizeChanger: true,
              showTotal: (t) => `共 ${t} 条决策`,
              onChange: (p, s) => { setPage(p - 1); setSize(s); load(p - 1, s); },
            }}
          />
      </>

      <DecisionDetailDrawer
        decisionId={detailId}
        instances={instances}
        onClose={() => setDetailId(null)}
        onOpenDecision={(id) => setDetailId(id)}
      />

      <TaskFlowDrawer
        taskId={flowTaskId}
        onClose={() => setFlowTaskId(null)}
        onOpenDecision={(id) => setDetailId(id)}
      />

      {admin && (
        <DecisionAuditSettings open={settingsOpen} onClose={() => setSettingsOpen(false)} />
      )}
    </div>
  );
};

export default DecisionAudit;
