import { useEffect, useState, useRef } from 'react';
import { Card, Button, Table, Modal, Form, Input, Select, Tag, Typography, Space, message, Drawer, Progress, Descriptions, Timeline, Empty, Switch, Tooltip } from 'antd';
import { PlusOutlined, DeleteOutlined, EyeOutlined, StopOutlined, ReloadOutlined, ClockCircleOutlined, EditOutlined, CheckCircleOutlined, CloseCircleOutlined, LoadingOutlined, ThunderboltOutlined } from '@ant-design/icons';
import { getMdpJobs, createMdpJob, updateMdpJob, cancelMdpJob, deleteMdpJob, deleteMdpJobs, getMdpJobDetail, setMdpJobSchedule, removeMdpJobSchedule, triggerMdpJob, getMdpNotebooks, getMdpNotebookFiles } from '@/api/mdp';
import type { ColumnsType } from 'antd/es/table';

const { Title, Text, Paragraph } = Typography;
const { Option } = Select;

interface JobRecord {
  id: string; name: string; notebook_id: string; job_type: string;
  status: string; progress: number; schedule_cron?: string; schedule_enabled?: boolean;
  script_path?: string; parameters_json?: string; error_message?: string; result_json?: string;
  created_at: string; started_at?: string; completed_at?: string;
}

const STATUS_MAP: Record<string, { color: string; text: string }> = {
  pending: { color: 'default', text: '等待中' },
  running: { color: 'processing', text: '运行中' },
  completed: { color: 'success', text: '已完成' },
  failed: { color: 'error', text: '失败' },
  cancelled: { color: 'warning', text: '已取消' },
};

// 解析执行结果：result_json 形如 {"output": "..."}，需提取 output 字段并还原中文/emoji
const parseResultOutput = (resultJson?: string): string => {
  if (!resultJson) return '';
  try {
    const parsed = JSON.parse(resultJson);
    if (parsed && typeof parsed.output === 'string') return parsed.output;
    return resultJson;
  } catch {
    return resultJson;
  }
};

// 把 script_path（MinIO 全 key notebook/{u}/{safe}/{rel...} 或本地相对路径 {u}/{nb_id}/{rel...}）
// 归一化为 notebook 目录内的相对路径（含子目录），避免把 username/safe_name 前缀露出来，
// 与下拉框的 name（子目录相对路径）口径一致。
const scriptDisplayName = (s?: string): string => {
  if (!s) return '';
  const parts = s.split('/');
  if (parts[0] === 'notebook') parts.shift();
  return parts.slice(2).join('/') || s;
};

const CRON_PRESETS: { label: string; value: string; cron: string }[] = [
  { label: '每小时', value: 'hourly', cron: '0 * * * *' },
  { label: '每6小时', value: 'every6h', cron: '0 */6 * * *' },
  { label: '每12小时', value: 'every12h', cron: '0 */12 * * *' },
  { label: '每天（凌晨2点）', value: 'daily', cron: '0 2 * * *' },
  { label: '每周（周一凌晨3点）', value: 'weekly', cron: '0 3 * * 1' },
  { label: '自定义', value: 'custom', cron: '' },
];

export default function MdpJobsPage() {
  const [jobs, setJobs] = useState<JobRecord[]>([]);
  const [loading, setLoading] = useState(false);
  const [modalOpen, setModalOpen] = useState(false);
  const [editingJob, setEditingJob] = useState<JobRecord | null>(null);
  const [form] = Form.useForm();
  const [notebooks, setNotebooks] = useState<any[]>([]);
  const [pyFiles, setPyFiles] = useState<{ name: string; path: string }[]>([]);
  const [cronPreset, setCronPreset] = useState('daily');
  const [cronCustom, setCronCustom] = useState('');
  const [selectedJob, setSelectedJob] = useState<JobRecord | null>(null);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
  const [searchKeyword, setSearchKeyword] = useState('');
  const pollingRef = useRef<NodeJS.Timeout | null>(null);

  const loadJobs = async () => {
    setLoading(true);
    try { const res = await getMdpJobs(); setJobs((res.data as any)?.data || []); } catch { message.error('加载失败'); }
    finally { setLoading(false); }
  };
  const loadNotebooks = async () => { try { const res = await getMdpNotebooks(); setNotebooks((res.data as any)?.data || []); } catch {} };
  const getNbName = (id: string) => notebooks.find(n => n.id === id)?.name || id?.slice(0, 8);

  const loadPyFiles = async (notebookId: string) => {
    if (!notebookId) { setPyFiles([]); return; }
    try {
      const res = await getMdpNotebookFiles(notebookId);
      const files = (res.data as any)?.data?.files || [];
      setPyFiles(Array.isArray(files) ? files : []);
    } catch { setPyFiles([]); }
  };

  const getFilteredJobs = () => {
    let list = jobs;
    const kw = searchKeyword.trim().toLowerCase();
    if (kw) {
      list = jobs.filter((j) => {
        const nbName = getNbName(j.notebook_id);
        const statusLabel = STATUS_MAP[j.status]?.text || j.status;
        const fields = [j.name, nbName, statusLabel, j.schedule_cron, j.script_path];
        return fields.some((f) => f && String(f).toLowerCase().includes(kw));
      });
    }
    // 作业类：按创建时间倒序
    return list.slice().sort((a, b) =>
      new Date(b.created_at || 0).getTime() - new Date(a.created_at || 0).getTime());
  };

  useEffect(() => { loadJobs(); loadNotebooks(); const poll = setInterval(loadJobs, 10000); return () => { clearInterval(poll); if (pollingRef.current) clearInterval(pollingRef.current); }; }, []);

  const handleCreate = async () => {
    const values = await form.validateFields();
    try {
      if (editingJob) {
        await updateMdpJob(editingJob.id, {
          name: values.name,
          notebookId: values.notebookId,
          scriptPath: values.scriptPath || undefined,
          scheduleCron: values.scheduleCron || undefined,
        });
        message.success('配置已更新');
      } else {
        await createMdpJob({
          name: values.name,
          notebookId: values.notebookId,
          scriptPath: values.scriptPath || undefined,
          scheduleCron: values.scheduleCron || undefined,
        });
        message.success('任务已创建');
      }
      setModalOpen(false); form.resetFields(); setEditingJob(null); setCronPreset('daily'); setCronCustom(''); loadJobs();
    } catch { message.error(editingJob ? '更新失败' : '创建失败'); }
  };

  const openCreate = () => { form.resetFields(); setEditingJob(null); setCronPreset('daily'); setCronCustom(''); setPyFiles([]); form.setFieldValue('scheduleCron', '0 2 * * *'); setModalOpen(true); };

  const openEdit = (job: JobRecord) => {
    setEditingJob(job);
    // 回填 cron
    const cron = job.schedule_cron || '';
    const matched = CRON_PRESETS.find(p => p.cron === cron);
    if (matched) {
      setCronPreset(matched.value);
      setCronCustom('');
    } else if (cron) {
      setCronPreset('custom');
      setCronCustom(cron);
    } else {
      // 无定时：默认展示 daily，表单值同步
      setCronPreset('daily');
      setCronCustom('');
    }
    form.setFieldsValue({
      name: job.name,
      notebookId: job.notebook_id,
      scriptPath: job.script_path || undefined,
      scheduleCron: cron || '0 2 * * *',
    });
    // 加载 notebook 的 py 文件列表
    if (job.notebook_id) loadPyFiles(job.notebook_id);
    setModalOpen(true);
  };

  const handleCancel = async (id: string) => { try { await cancelMdpJob(id); message.success('已取消'); loadJobs(); } catch {} };
  const handleDelete = async (id: string) => { try { await deleteMdpJob(id); message.success('已删除'); loadJobs(); } catch {} };

  const handleBatchDelete = () => {
    if (selectedRowKeys.length === 0) return;
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedRowKeys.length} 个任务吗？此操作不可撤销。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteMdpJobs(selectedRowKeys as string[]);
          message.success(`已删除 ${selectedRowKeys.length} 个任务`);
          setSelectedRowKeys([]);
          loadJobs();
        } catch { message.error('批量删除失败'); }
      },
    });
  };

  const openDetail = async (job: JobRecord) => {
    try { const res = await getMdpJobDetail(job.id); setSelectedJob((res.data as any)?.data || job); } catch { setSelectedJob(job); }
    setDrawerOpen(true);
    if (pollingRef.current) clearInterval(pollingRef.current);
    pollingRef.current = setInterval(async () => {
      try { const res = await getMdpJobDetail(job.id); setSelectedJob((res.data as any)?.data || job); } catch {}
    }, 5000);
  };
  const closeDetail = () => { if (pollingRef.current) clearInterval(pollingRef.current); setDrawerOpen(false); };

  const columns: ColumnsType<JobRecord> = [
    { title: '任务名', dataIndex: 'name', key: 'name', width: 160, ellipsis: true, render: (n, r) => <a onClick={() => openDetail(r)}>{n}</a> },
    { title: 'Notebook', dataIndex: 'notebook_id', key: 'nb', width: 140, ellipsis: true, render: (id: string) => getNbName(id) },
    { title: '具体作业', dataIndex: 'script_path', key: 'script', width: 140, ellipsis: true, render: (s: string) => {
      if (!s) return <Tag color="default">-</Tag>;
      return <Tag color="blue">{scriptDisplayName(s)}</Tag>;
    }},
    { title: '状态', dataIndex: 'status', key: 'status', width: 100, render: (s: string) => {
      const cfg = STATUS_MAP[s] || { color: 'default', text: s };
      return <Tag color={cfg.color}>{cfg.text}</Tag>;
    }},
    { title: '进度', dataIndex: 'progress', key: 'progress', width: 150, render: (p: number) => <Progress percent={p || 0} size="small" /> },
    { title: '定时', dataIndex: 'schedule_cron', key: 'cron', width: 130, render: (c: string) => c ? <Tag icon={<ClockCircleOutlined />}>{c}</Tag> : <Tag color="default">手动</Tag> },
    { title: '创建时间', dataIndex: 'created_at', key: 'time', width: 170 },
    { title: '操作', key: 'actions', width: 200, render: (_, r) => (
      <Space>
        <Tooltip title="手动触发"><Button type="link" size="small" icon={<ThunderboltOutlined />} onClick={async () => { try { await triggerMdpJob(r.id); message.success('已触发'); loadJobs(); } catch { message.error('触发失败'); } }} /></Tooltip>
        <Tooltip title="详情"><Button type="link" size="small" icon={<EyeOutlined />} onClick={() => openDetail(r)} /></Tooltip>
        <Tooltip title="修改配置"><Button type="link" size="small" icon={<EditOutlined />} onClick={() => openEdit(r)} /></Tooltip>
        {r.status === 'running' && <Button type="link" size="small" danger icon={<StopOutlined />} onClick={() => handleCancel(r.id)} />}
        {r.status !== 'running' && <Button type="link" size="small" danger icon={<DeleteOutlined />} onClick={() => handleDelete(r.id)} />}
      </Space>
    )},
  ];

  const isRunning = selectedJob?.status === 'running';

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 16 }}>
        <Title level={4} style={{ margin: 0 }}>多模计算任务</Title>
        <Space>
          <ReloadOutlined onClick={loadJobs} style={{ fontSize: 18, cursor: 'pointer', marginTop: 8 }} />
          <Input.Search
            placeholder="输入关键词过滤..."
            allowClear
            value={searchKeyword}
            onChange={(e) => setSearchKeyword(e.target.value)}
            onSearch={(v) => setSearchKeyword(v)}
            style={{ width: 240 }}
          />
          {selectedRowKeys.length > 0 && (
            <Button danger icon={<DeleteOutlined />} onClick={handleBatchDelete}>
              批量删除 ({selectedRowKeys.length})
            </Button>
          )}
          <Button type="primary" icon={<PlusOutlined />} onClick={openCreate}>新建任务</Button>
        </Space>
      </div>
      <Card>
        {jobs.length > 0 ? (
          <Table columns={columns} dataSource={getFilteredJobs()} rowKey="id" loading={loading}
            pagination={{ defaultPageSize: 10, showSizeChanger: true, showTotal: (t) => `共 ${t} 条` }} size="small"
            rowSelection={{
              selectedRowKeys,
              onChange: (keys) => setSelectedRowKeys(keys),
            }} />
        ) : (
          <Empty description="暂无计算任务，点击「新建任务」创建定时执行的 Python 脚本作业" />
        )}
      </Card>

      <Modal title={editingJob ? '修改任务配置' : '新建计算任务'} open={modalOpen}
        onOk={handleCreate} onCancel={() => { setModalOpen(false); setEditingJob(null); }}
        okText={editingJob ? '保存' : '创建'}>
        <Form form={form} layout="vertical">
          <Form.Item label="任务名称" name="name" rules={[{ required: true, message: '请输入任务名称' }]}>
            <Input placeholder="如：日销统计" />
          </Form.Item>
          <Form.Item label="Notebook" name="notebookId" rules={[{ required: true, message: '请选择 Notebook' }]}>
            <Select
              placeholder="选择 Notebook"
              options={notebooks.map((n: any) => ({ value: n.id, label: n.name })).sort((a: any, b: any) => String(a.label || '').localeCompare(String(b.label || '')))}
              onChange={(val: string) => {
                form.setFieldValue('scriptPath', undefined);
                loadPyFiles(val);
              }}
            />
          </Form.Item>
          <Form.Item label="具体作业" name="scriptPath" rules={[{ required: true, message: '请选择要执行的文件' }]}>
            <Select
              placeholder={
                form.getFieldValue('notebookId')
                  ? (pyFiles.length === 0 ? '该 Notebook 暂无文件，请先在 JupyterLab 中创建 .py 或 .ipynb' : '选择 Python / Notebook 文件')
                  : '请先选择 Notebook'
              }
              disabled={pyFiles.length === 0}
              options={pyFiles.map((f) => ({ value: f.path, label: f.name })).sort((a: any, b: any) => String(a.label || '').localeCompare(String(b.label || '')))}
              notFoundContent="暂无可用文件，请在 JupyterLab 中打开 Notebook 并创建 .py 或 .ipynb"
            />
          </Form.Item>
          <Form.Item label="Cron 定时" name="scheduleCron">
            <Select
              value={cronPreset}
              onChange={(val: string) => {
                setCronPreset(val);
                const found = CRON_PRESETS.find(p => p.value === val);
                if (found) {
                  if (found.cron) {
                    form.setFieldValue('scheduleCron', found.cron);
                    setCronCustom('');
                  } else {
                    form.setFieldValue('scheduleCron', cronCustom);
                  }
                }
              }}
              style={{ width: '100%' }}
            >
              {CRON_PRESETS.map((p) => (
                <Option key={p.value} value={p.value}>{p.label}</Option>
              ))}
            </Select>
          </Form.Item>
          {cronPreset === 'custom' && (
            <Form.Item label="Cron 表达式（5位：分 时 日 月 周）">
              <Input
                value={cronCustom}
                onChange={(e) => { setCronCustom(e.target.value); form.setFieldValue('scheduleCron', e.target.value); }}
                placeholder="0 2 * * * (每天凌晨2点)"
                style={{ fontFamily: 'monospace' }}
              />
              <div style={{ fontSize: 11, color: '#999', marginTop: 4 }}>
                示例: "0 * * * *" 每小时 | "0 */6 * * *" 每6小时 | "0 2 * * *" 每天凌晨2点 | "0 3 * * 1" 每周一凌晨3点
              </div>
            </Form.Item>
          )}
        </Form>
      </Modal>

      <Drawer title={selectedJob?.name || '任务详情'} open={drawerOpen} onClose={closeDetail} width={640}>
        {selectedJob && (
          <>
            <Descriptions column={2} size="small" bordered style={{ marginBottom: 16 }}>
              <Descriptions.Item label="任务名称">{selectedJob.name}</Descriptions.Item>
              <Descriptions.Item label="状态">
                {isRunning ? <LoadingOutlined spin /> : null} <Tag color={STATUS_MAP[selectedJob.status]?.color}>{STATUS_MAP[selectedJob.status]?.text || selectedJob.status}</Tag>
              </Descriptions.Item>
              <Descriptions.Item label="Notebook">{getNbName(selectedJob.notebook_id)}</Descriptions.Item>
              <Descriptions.Item label="具体作业">
                {selectedJob.script_path
                  ? <Tag color="blue">{scriptDisplayName(selectedJob.script_path)}</Tag>
                  : '-'}
              </Descriptions.Item>
              {selectedJob.schedule_cron && (
                <Descriptions.Item label="定时表达式" span={2}>
                  <Tag icon={<ClockCircleOutlined />}>{selectedJob.schedule_cron}</Tag>
                </Descriptions.Item>
              )}
              {selectedJob.parameters_json && (
                <Descriptions.Item label="执行参数" span={2}>
                  <pre style={{ background: '#f5f5f5', padding: 8, borderRadius: 4, margin: 0, fontSize: 12 }}>{selectedJob.parameters_json}</pre>
                </Descriptions.Item>
              )}
              <Descriptions.Item label="创建时间">{selectedJob.created_at}</Descriptions.Item>
              {selectedJob.started_at && <Descriptions.Item label="开始时间">{selectedJob.started_at}</Descriptions.Item>}
              {selectedJob.completed_at && <Descriptions.Item label="完成时间" span={2}>{selectedJob.completed_at}</Descriptions.Item>}
            </Descriptions>

            {selectedJob.error_message && (
              <Card title={<Space><CloseCircleOutlined style={{ color: '#ff4d4f' }} />错误信息</Space>} size="small" style={{ marginBottom: 16 }}>
                <pre style={{ background: '#fff2f0', padding: 12, borderRadius: 6, border: '1px solid #ffccc7', fontSize: 12, whiteSpace: 'pre-wrap' }}>
                  {selectedJob.error_message}
                </pre>
              </Card>
            )}

            {selectedJob.result_json && (
              <Card title={<Space><CheckCircleOutlined style={{ color: '#52c41a' }} />执行结果</Space>} size="small" style={{ marginBottom: 16 }}>
                <pre style={{ background: '#f6ffed', padding: 12, borderRadius: 6, border: '1px solid #b7eb8f', fontSize: 12, whiteSpace: 'pre-wrap' }}>
                  {parseResultOutput(selectedJob.result_json)}
                </pre>
              </Card>
            )}

            {isRunning && <Text type="secondary"><LoadingOutlined spin /> 任务运行中，每 5 秒自动刷新...</Text>}
          </>
        )}
      </Drawer>
    </div>
  );
}
