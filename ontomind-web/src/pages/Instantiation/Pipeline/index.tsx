import React, { useState, useEffect, useCallback } from 'react';
import {
  Card, Steps, Button, Space, Empty, Modal, Input, Typography,
  Select, message, Table, Tag, Tooltip, Radio, Descriptions, Progress,
} from 'antd';
import {
  PlusOutlined, ReloadOutlined, DeleteOutlined,
  ArrowLeftOutlined, NodeIndexOutlined, EditOutlined,
  ClockCircleOutlined, FileTextOutlined,
} from '@ant-design/icons';
import {
  listPipelineTasks, deletePipelineTask, batchDeletePipelineTasks,
  getPipelineTask, initPipeline,
  listTenants, listInstancesByTenant, updatePipelineTask,
} from '@/api/instantiation';
import { getOntologyList } from '@/api/ontology';
import { getDataSourceList } from '@/api/datasource';
import type { Ontology } from '@/types';
import type { DataSource } from '@/types';
import type { PipelineTask, PipelineTaskStatus, PipelineMode, Tenant, OntologyInstance } from '@/types/instantiation';
import { normalizePipelineMode, DB_REQUIRED_MODES } from '@/types/instantiation';
import { displayGraphUri } from '@/utils/format';
import Step1UploadTtl from './Step1UploadTtl';
import Step2ModelMapping from './Step2ModelMapping';
import Step3Generate from './Step3Generate';
import Step4Preview from './Step4Preview';
import Step5Load from './Step5Load';
import ScheduleModal from './ScheduleModal';

const { Title, Text } = Typography;
const { Option } = Select;

const PipelineStatusMap: Record<PipelineTaskStatus, { label: string; color: string }> = {
  init: { label: '已初始化', color: 'default' },
  mapping_generated: { label: '映射已生成', color: 'processing' },
  mapping_confirmed: { label: '映射已确认', color: 'blue' },
  ttl_generated: { label: 'TTL已生成', color: 'cyan' },
  reasoning: { label: '推理中', color: 'processing' },
  loaded: { label: '已加载到Jena', color: 'success' },
  failed: { label: '失败', color: 'error' },
  rolled_back: { label: '已回滚', color: 'warning' },
};

const PIPELINE_STEPS = [
  { title: '选择数据源与表', description: '确认本体模型与数据库表' },
  { title: 'AI映射配置', description: 'LLM自动匹配类与属性' },
  { title: '实例生成', description: '从数据库生成RDF文件' },
  { title: 'TTL预览', description: '预览并编辑生成的TTL' },
  { title: '加载到本体实例', description: '写入TDB2并启动Fuseki' },
];

/** 每种模式的步骤序列（step index） */
const MODE_STEP_SEQUENCE: Record<PipelineMode, number[]> = {
  db_ttl: [0, 1, 2, 3, 4],
  db_only: [0, 1, 2, 3, 4],
  ttl_only: [0, 3, 4],
};

/** 判断某步骤在指定模式下是否跳过 */
const isStepSkipped = (mode: PipelineMode, step: number) => !MODE_STEP_SEQUENCE[mode].includes(step);

/** 模式对应的步骤数（用于进度展示） */
const MODE_ACTIVE_STEP_COUNT: Record<PipelineMode, number> = {
  db_ttl: 5,
  db_only: 5,
  ttl_only: 3,
};

/** 可拖拽调整宽度的表头组件 —— 通过 Table components.header.cell 注入 */
const ResizableTitle: React.FC<any> = (props) => {
  const { onResize, width, children, ...restProps } = props;
  const startXRef = React.useRef(0);
  const startWidthRef = React.useRef(0);
  const thRef = React.useRef<HTMLTableCellElement | null>(null);

  const handleMouseDown = (e: React.MouseEvent) => {
    e.preventDefault();
    e.stopPropagation();
    // 使用实际渲染宽度而非 state 中的 width，避免 state 更新延迟导致的跳变
    const actualWidth = thRef.current?.getBoundingClientRect().width ?? width;
    startXRef.current = e.clientX;
    startWidthRef.current = actualWidth;

    const handleMouseMove = (moveEvent: MouseEvent) => {
      const delta = moveEvent.clientX - startXRef.current;
      onResize(Math.max(60, startWidthRef.current + delta));
    };

    const handleMouseUp = () => {
      document.removeEventListener('mousemove', handleMouseMove);
      document.removeEventListener('mouseup', handleMouseUp);
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
    };

    document.body.style.cursor = 'col-resize';
    document.body.style.userSelect = 'none';
    document.addEventListener('mousemove', handleMouseMove);
    document.addEventListener('mouseup', handleMouseUp);
  };

  return (
    <th
      {...restProps}
      ref={(node: HTMLTableCellElement | null) => {
        // 合并 antd 可能传入的 ref
        thRef.current = node;
        if (typeof restProps.ref === 'function') restProps.ref(node);
        else if (restProps.ref && 'current' in restProps.ref) (restProps.ref as any).current = node;
      }}
      style={{ ...restProps.style, position: 'relative' }}
    >
      <div style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', paddingRight: 8 }}>
        {children}
      </div>
      <span
        onMouseDown={handleMouseDown}
        style={{
          position: 'absolute',
          right: 0,
          top: 0,
          bottom: 0,
          width: 10,
          cursor: 'col-resize',
          zIndex: 1,
        }}
      />
    </th>
  );
};

const InstantiationPipelinePage: React.FC = () => {
  const [mode, setMode] = useState<'list' | 'wizard'>('list');
  const [taskId, setTaskId] = useState<string | null>(null);
  const [taskName, setTaskName] = useState<string>('');
  const [wizardMode, setWizardMode] = useState<PipelineMode>('db_ttl');
  const [currentStep, setCurrentStep] = useState(0);
  const [mountedSteps, setMountedSteps] = useState<Set<number>>(new Set([0]));
  const [wizardEntryKey, setWizardEntryKey] = useState(0); // 每次进入向导递增，强制步骤组件重新挂载

  const [tasks, setTasks] = useState<PipelineTask[]>([]);
  const [loading, setLoading] = useState(false);
  const [searchKeyword, setSearchKeyword] = useState('');
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
  const [creating, setCreating] = useState(false);
  const [createModalOpen, setCreateModalOpen] = useState(false);

  const [taskDesc, setTaskDesc] = useState('');
  const [taskMode, setTaskMode] = useState<PipelineMode>('db_ttl');
  const [taskOntologyId, setTaskOntologyId] = useState<string | undefined>();
  const [taskDatasourceIds, setTaskDatasourceIds] = useState<string[]>([]);

  const [ontologies, setOntologies] = useState<Ontology[]>([]);
  const [datasources, setDatasources] = useState<DataSource[]>([]);
  const [tenants, setTenants] = useState<Tenant[]>([]);
  const [instances, setInstances] = useState<OntologyInstance[]>([]);
  const [taskTenantId, setTaskTenantId] = useState<string>('');
  const [taskInstanceId, setTaskInstanceId] = useState<string>('');
  const [columnWidths, setColumnWidths] = useState<Record<string, number>>({});

  const handleResize = (key: string) => (width: number) => {
    setColumnWidths((prev) => ({ ...prev, [key]: Math.max(60, width) }));
  };

  const getColWidth = (key: string, defaultWidth: number) => columnWidths[key] ?? defaultWidth;

  // 定时调度弹窗
  const [scheduleModalOpen, setScheduleModalOpen] = useState(false);
  const [scheduleTask, setScheduleTask] = useState<PipelineTask | null>(null);

  // 执行日志弹窗
  const [logModalOpen, setLogModalOpen] = useState(false);
  const [logModalTask, setLogModalTask] = useState<PipelineTask | null>(null);

  // 修改配置弹窗
  const [modifyModalOpen, setModifyModalOpen] = useState(false);
  const [modifyTaskId, setModifyTaskId] = useState<string | null>(null);
  const [modifySubmitting, setModifySubmitting] = useState(false);
  const [modifyName, setModifyName] = useState('');
  const [modifyDesc, setModifyDesc] = useState('');
  const [modifyMode, setModifyMode] = useState<PipelineMode>('db_ttl');
  const [modifyOntologyId, setModifyOntologyId] = useState<string | undefined>();
  const [modifyDatasourceIds, setModifyDatasourceIds] = useState<string[]>([]);
  const [modifyTenantId, setModifyTenantId] = useState<string>('');
  const [modifyInstanceId, setModifyInstanceId] = useState<string>('');
  const [modifyInstances, setModifyInstances] = useState<OntologyInstance[]>([]);

  // 获取某模式下的下一个/上一个有效步骤
  const getNextStep = (current: number, m?: PipelineMode) => {
    const seq = MODE_STEP_SEQUENCE[m || wizardMode];
    const idx = seq.indexOf(current);
    return idx >= 0 && idx < seq.length - 1 ? seq[idx + 1] : null;
  };
  const getPrevStep = (current: number, m?: PipelineMode) => {
    const seq = MODE_STEP_SEQUENCE[m || wizardMode];
    const idx = seq.indexOf(current);
    return idx > 0 ? seq[idx - 1] : null;
  };

  const goToStep = (step: number) => {
    if (!mountedSteps.has(step)) {
      setMountedSteps(prev => new Set([...prev, step]));
    }
    setCurrentStep(step);
  };

  /** 向后导航（模式感知） */
  const handleNextFrom = (current: number) => {
    const next = getNextStep(current);
    if (next !== null) goToStep(next);
  };

  /** 向前导航（模式感知） */
  const handlePrevFrom = (current: number) => {
    const prev = getPrevStep(current);
    if (prev !== null) goToStep(prev);
  };

  const [pagination, setPagination] = useState({ current: 1, pageSize: 10, total: 0 });

  const fetchTasks = useCallback(async (page?: number, size?: number, keyword?: string) => {
    const p = page ?? pagination.current;
    const s = size ?? pagination.pageSize;
    const kw = keyword !== undefined ? keyword : searchKeyword;
    setLoading(true);
    try {
      const result = await listPipelineTasks({
        page: p - 1, size: s,
        keyword: kw?.trim() || undefined,
      });
      setTasks(result.content);
      setPagination(prev => ({ ...prev, current: p, pageSize: s, total: result.totalElements }));
    } catch (e) {
      console.error('获取流水线任务列表失败', e);
    }
    setLoading(false);
  }, [pagination.current, pagination.pageSize, searchKeyword]);

  // 静默轮询推理进度（不显示 loading 状态，保持当前页与搜索关键字）：
  // 有推理进行中时 5s 快速轮询，空闲时回落到 30s，避免进度条 30s 才跳一格显得「卡住」。
  useEffect(() => {
    const hasActiveReasoning = tasks.some(t =>
      (t.reasoningProgress != null && t.reasoningProgress.percentage < 100) ||
      ['ttl_generated', 'reasoning'].includes(t.status),
    );
    const intervalMs = hasActiveReasoning ? 5_000 : 30_000;
    const interval = setInterval(async () => {
      try {
        const result = await listPipelineTasks({
          page: pagination.current - 1,
          size: pagination.pageSize,
          keyword: searchKeyword?.trim() || undefined,
        });
        setTasks(result.content);
        setPagination(prev => ({ ...prev, total: result.totalElements }));
      } catch { /* silent */ }
    }, intervalMs);
    return () => clearInterval(interval);
  }, [pagination.current, pagination.pageSize, searchKeyword, tasks]);

  // 搜索关键字变化时重新查询（从第一页开始）
  const searchMountedRef = React.useRef(false);
  useEffect(() => {
    // 跳过首次挂载（由 fetchTasks 在 mount 时处理）
    if (!searchMountedRef.current) {
      searchMountedRef.current = true;
      return;
    }
    const timer = setTimeout(() => {
      fetchTasks(1, pagination.pageSize, searchKeyword);
    }, 300);
    return () => clearTimeout(timer);
  }, [searchKeyword]); // eslint-disable-line react-hooks/exhaustive-deps

  const fetchOptions = useCallback(async () => {
    try {
      const [ontoRes, dsRes, tenantRes] = await Promise.all([
        getOntologyList(),
        getDataSourceList({ page: 0, size: 200 }),
        listTenants(),
      ]);
      setOntologies(ontoRes);
      setDatasources(dsRes.content || dsRes);
      setTenants(tenantRes || []);
    } catch { /* handled */ }
  }, []);

  useEffect(() => {
    fetchTasks();
    fetchOptions();
  }, [fetchTasks, fetchOptions]);

  const handleStartWizard = async (task: PipelineTask) => {
    const normMode = normalizePipelineMode(task.mode);
    setWizardMode(normMode);
    const stepMap: Record<string, number> = {
      init: 0,
      mapping_generated: 1,
      mapping_confirmed: 2,
      ttl_generated: 3,
      reasoning: 4,
      loaded: 4,
    };
    setTaskId(task.id);
    setTaskName(task.name);
    const targetStep = stepMap[task.status] || 0;
    // 挂载该模式下截至当前步骤的所有有效步骤
    const seq = MODE_STEP_SEQUENCE[normMode];
    const targetIdx = seq.indexOf(targetStep);
    const allSteps = new Set<number>();
    for (let i = 0; i <= (targetIdx >= 0 ? targetIdx : seq.length - 1); i++) {
      allSteps.add(seq[i]);
    }
    setMountedSteps(allSteps);
    setCurrentStep(targetStep);
    setWizardEntryKey(k => k + 1); // 强制步骤组件重新挂载，刷新数据
    setMode('wizard');
  };

  const handleCreateTask = async () => {
    const name = taskName.trim();
    if (!name) { message.warning('请输入流水线名称'); return; }
    if (!taskTenantId) { message.warning('请选择租户'); return; }
    if (!taskInstanceId) { message.warning('请选择目标本体实例'); return; }
    if (taskMode !== 'db_only' && !taskOntologyId) { message.warning('请选择本体模型'); return; }
    if (taskMode === 'db_only') {
      const instOntologyId = instances.find(i => i.id === taskInstanceId)?.ontologyId;
      if (!instOntologyId) { message.warning('所选本体实例未关联本体模型，请选择其他实例或先关联本体'); return; }
    }

    if (DB_REQUIRED_MODES.includes(taskMode) && taskDatasourceIds.length === 0) {
      message.warning('数据库模式下请选择数据源');
      return;
    }

    setCreating(true);
    try {
      const result = await initPipeline({
        name,
        description: taskDesc.trim(),
        mode: taskMode,
        ontologyId: taskMode !== 'db_only' ? taskOntologyId : (instances.find(i => i.id === taskInstanceId)?.ontologyId || undefined),
        datasourceId: DB_REQUIRED_MODES.includes(taskMode) ? taskDatasourceIds[0] : undefined,
        datasourceIds: DB_REQUIRED_MODES.includes(taskMode) ? taskDatasourceIds : undefined,
        tenantId: taskTenantId,
        instanceId: taskInstanceId,
      });
      const newTaskId = result.taskId || result.id;
      setTaskId(newTaskId);
      setWizardMode(taskMode);
      setMode('wizard');
      setMountedSteps(new Set([0]));
      setCurrentStep(0);
      setCreateModalOpen(false);
      message.success('流水线任务创建成功');
    } catch { /* handled */ }
    setCreating(false);
  };

  const handleDeleteTask = async (id: string) => {
    Modal.confirm({
      title: '确认删除',
      content: '删除后将移除该流水线任务的配置信息，已加载到知识库的数据不受影响。确认删除吗？',
      okText: '确认删除',
      cancelText: '取消',
      okButtonProps: { danger: true },
      onOk: async () => {
        try {
          await deletePipelineTask(id);
          message.success('已删除');
          fetchTasks();
        } catch { /* handled */ }
      },
    });
  };

  const handleBatchDelete = () => {
    if (selectedRowKeys.length === 0) {
      message.warning('请先勾选要删除的流水线作业');
      return;
    }
    Modal.confirm({
      title: '确认批量删除',
      content: `已选择 ${selectedRowKeys.length} 个流水线作业，删除后将移除配置信息，已加载到知识库的数据不受影响。确认删除吗？`,
      okText: '确认删除',
      cancelText: '取消',
      okButtonProps: { danger: true },
      onOk: async () => {
        try {
          const result = await batchDeletePipelineTasks(selectedRowKeys as string[]);
          if (result.failed > 0) {
            message.warning(`删除完成：成功 ${result.deleted} 个，失败 ${result.failed} 个`);
          } else {
            message.success(`已成功删除 ${result.deleted} 个作业`);
          }
          setSelectedRowKeys([]);
          fetchTasks();
        } catch { /* handled */ }
      },
    });
  };

  const handleBackToList = () => {
    setMode('list');
    // 不重置 taskId / wizardMode / currentStep / mountedSteps，
    // 保留 wizard 内步骤组件的状态（日志、LLM 输出等），
    // 以便用户再次进入同一作业时看到之前的内容。
    fetchTasks();
  };

  const openCreateModal = async () => {
    setTaskName('');
    setTaskDesc('');
    setTaskMode('db_ttl');
    setTaskOntologyId(undefined);
    setTaskDatasourceIds([]);
    setTaskTenantId('');
    setTaskInstanceId('');
    setInstances([]);
    await fetchOptions();
    // 不再默认绑定 default 租户/实例：打开弹窗时租户与实例均为空，由用户主动选择真实租户，
    // 选择租户后经 handleTenantChange 加载该租户下的实例，避免新建任务自动落到 default 兜底。
    setCreateModalOpen(true);
  };

  // 租户变化时加载该租户下的本体实例列表
  const handleTenantChange = async (tenantId: string) => {
    setTaskTenantId(tenantId);
    setTaskInstanceId('');
    try {
      const data = await listInstancesByTenant(tenantId);
      setInstances(data || []);
      if (data && data.length > 0) {
        setTaskInstanceId(data[0].id);
      }
    } catch {
      setInstances([]);
    }
  };

  // 打开修改配置弹窗
  const openModifyModal = async (task: PipelineTask) => {
    setModifyTaskId(task.id);
    setModifyName(task.name || '');
    setModifyDesc(task.description || '');
    setModifyMode(normalizePipelineMode(task.mode));
    setModifyOntologyId(task.ontologyId);
    setModifyDatasourceIds(task.datasourceIds?.length ? task.datasourceIds : (task.datasourceId ? [task.datasourceId] : []));
    const resolvedTenantId = task.tenantId || 'default';
    setModifyTenantId(resolvedTenantId);
    // 不再兜底硬编码 'default'：instanceId 为真实的实例 id（后端会校验其归属租户）
    setModifyInstanceId(task.instanceId || '');
    setModifyInstances([]);
    // 加载该租户下的实例列表
    try {
      const data = await listInstancesByTenant(resolvedTenantId);
      setModifyInstances(data || []);
    } catch { /* ignore */ }
    setModifyModalOpen(true);
  };

  // 提交修改配置
  const handleModifySubmit = async () => {
    const name = modifyName.trim();
    if (!name) { message.warning('请输入流水线名称'); return; }
    if (!modifyInstanceId) { message.warning('请选择目标本体实例'); return; }
    if (modifyMode !== 'db_only' && !modifyOntologyId) { message.warning('请选择本体模型'); return; }

    if (DB_REQUIRED_MODES.includes(modifyMode) && modifyDatasourceIds.length === 0) {
      message.warning('数据库模式下请选择数据源');
      return;
    }

    setModifySubmitting(true);
    try {
      await updatePipelineTask(modifyTaskId!, {
        name,
        description: modifyDesc.trim(),
        mode: modifyMode,
        ontologyId: modifyMode !== 'db_only' ? modifyOntologyId : (modifyInstances.find(i => i.id === modifyInstanceId)?.ontologyId || undefined),
        datasourceId: DB_REQUIRED_MODES.includes(modifyMode) ? modifyDatasourceIds[0] : undefined,
        datasourceIds: DB_REQUIRED_MODES.includes(modifyMode) ? modifyDatasourceIds : undefined,
        tenantId: modifyTenantId,
        instanceId: modifyInstanceId,
      });
      message.success('配置修改成功');
      setModifyModalOpen(false);
      fetchTasks();
    } catch { /* handled */ }
    setModifySubmitting(false);
  };

  // 修改弹窗中租户变化时加载实例列表
  const handleModifyTenantChange = async (tenantId: string) => {
    setModifyTenantId(tenantId);
    setModifyInstanceId('');
    try {
      const data = await listInstancesByTenant(tenantId);
      setModifyInstances(data || []);
      if (data && data.length > 0) {
        setModifyInstanceId(data[0].id);
      }
    } catch {
      setModifyInstances([]);
    }
  };

  const renderStatus = (status: PipelineTaskStatus) => {
    const info = PipelineStatusMap[status];
    if (!info) return <Tag>{status}</Tag>;
    return <Tag color={info.color}>{info.label}</Tag>;
  };

  const columns = [
    {
      title: '流水线名称',
      dataIndex: 'name',
      key: 'name',
      width: getColWidth('name', 180),
      onHeaderCell: () => ({
        width: getColWidth('name', 180),
        onResize: handleResize('name'),
      }),
      render: (text: string, record: PipelineTask) => (
        <Tooltip title={text} placement="topLeft">
          <a onClick={() => handleStartWizard(record)} style={{ display: 'block', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{text}</a>
        </Tooltip>
      ),
    },
    {
      title: '租户 / 本体实例',
      dataIndex: 'tenantId',
      key: 'tenantId',
      width: getColWidth('tenantId', 160),
      onHeaderCell: () => ({
        width: getColWidth('tenantId', 160),
        onResize: handleResize('tenantId'),
      }),
      render: (tenantId: string, record: PipelineTask) => {
        const tenantName = record.tenantName || tenants.find(t => t.id === tenantId)?.name || tenantId;
        const instanceId = record.instanceId;
        // 实例名由后端解析返回（record.instanceName）；不再前端硬编码「默认实例」，
        // 避免把 default 实例名张冠李戴到非 default 租户的任务上。
        const instanceName = record.instanceName;
        const truncatedInstance = instanceName || (instanceId && instanceId.length > 12 ? instanceId.substring(0, 8) + '...' : instanceId);
        return (
          <Space size={4} style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
            <Tag color="blue">{tenantName}</Tag>
            {instanceId && (
              <Tooltip title={instanceName || instanceId}>
                <Tag color="purple">{truncatedInstance}</Tag>
              </Tooltip>
            )}
          </Space>
        );
      },
    },
    {
      title: '模式',
      dataIndex: 'mode',
      key: 'mode',
      width: getColWidth('mode', 100),
      onHeaderCell: () => ({
        width: getColWidth('mode', 100),
        onResize: handleResize('mode'),
      }),
      render: (mode: PipelineMode) => {
        const m = normalizePipelineMode(mode);
        const colors: Record<PipelineMode, string> = { db_ttl: 'blue', db_only: 'geekblue', ttl_only: 'green' };
        const labels: Record<PipelineMode, string> = { db_ttl: '数据库+TTL', db_only: '数据库', ttl_only: '仅TTL' };
        return <Tag color={colors[m]}>{labels[m]}</Tag>;
      },
    },
    {
      title: '状态',
      dataIndex: 'status',
      key: 'status',
      width: getColWidth('status', 120),
      onHeaderCell: () => ({
        width: getColWidth('status', 120),
        onResize: handleResize('status'),
      }),
      render: (status: PipelineTaskStatus) => renderStatus(status),
    },
    {
      title: '推理进度',
      dataIndex: 'reasoningProgress',
      key: 'reasoningProgress',
      width: getColWidth('reasoningProgress', 140),
      onHeaderCell: () => ({
        width: getColWidth('reasoningProgress', 140),
        onResize: handleResize('reasoningProgress'),
      }),
      render: (rp: PipelineTask['reasoningProgress'], record: PipelineTask) => {
        // 如果已有推理进度数据，直接展示（不受status字段滞后影响）
        if (rp) {
          const { percentage, phase } = rp;
          if (percentage >= 100) {
            return <Tag color="success">已完成</Tag>;
          }
          return (
            <Tooltip title={phase}>
              <Progress
                percent={percentage}
                size="small"
                status={percentage < 100 ? 'active' : 'success'}
                style={{ marginBottom: 0, minWidth: 120 }}
              />
            </Tooltip>
          );
        }
        // 推理被「设计内跳过」（如模型过大）：已终止，不是等待中
        if (record.reasoningSkipped) {
          return (
            <Tooltip title={record.reasoningSkipReason || '推理已跳过'}>
              <Tag color="default">已跳过</Tag>
            </Tooltip>
          );
        }
        // 无推理进度数据时，根据状态判断是否显示等待中
        if (['ttl_generated', 'reasoning'].includes(record.status)) {
          return <Text type="secondary">等待中</Text>;
        }
        // loaded 为终态：数据已加载且推理已完成或跳过。无进度记录说明推理被跳过
        // （如服务重启后跳过标记丢失），兜底显示「已跳过」而非误导性的「等待中」。
        if (record.status === 'loaded') {
          return <Tag color="default">已跳过</Tag>;
        }
        return <Text type="secondary">-</Text>;
      },
    },
    {
      title: '数据源',
      dataIndex: 'datasourceId',
      key: 'datasourceId',
      width: getColWidth('datasourceId', 160),
      onHeaderCell: () => ({
        width: getColWidth('datasourceId', 160),
        onResize: handleResize('datasourceId'),
      }),
      render: (_id: string, record: PipelineTask) => {
        const m = normalizePipelineMode(record.mode);
        const dsIds = record.datasourceIds?.length ? record.datasourceIds : (record.datasourceId ? [record.datasourceId] : []);
        const dsList = dsIds.map(id => datasources.find(d => d.id === id)).filter(Boolean) as DataSource[];
        const onto = ontologies.find(o => o.id === record.ontologyId);
        const ontoLabel = onto ? `${onto.name}（${onto.versionName || onto.version}）` : '';
        const parts: string[] = [];
        if (m === 'db_ttl') {
          if (ontoLabel) parts.push(ontoLabel);
          dsList.forEach(ds => parts.push(ds.name));
        } else if (m === 'db_only') {
          dsList.forEach(ds => parts.push(ds.name));
        } else {
          if (ontoLabel) parts.push(ontoLabel);
        }
        const displayText = parts.length > 0 ? parts.join(' / ') : '-';
        return (
          <Tooltip title={displayText} placement="topLeft">
            <div style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{displayText}</div>
          </Tooltip>
        );
      },
    },
    {
      title: '描述',
      dataIndex: 'description',
      key: 'description',
      width: getColWidth('description', 120),
      onHeaderCell: () => ({
        width: getColWidth('description', 120),
        onResize: handleResize('description'),
      }),
      render: (text: string) => (
        <Tooltip title={text || '-'} placement="topLeft">
          <div style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{text || '-'}</div>
        </Tooltip>
      ),
    },
    {
      title: '创建时间',
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: getColWidth('createdAt', 160),
      onHeaderCell: () => ({
        width: getColWidth('createdAt', 160),
        onResize: handleResize('createdAt'),
      }),
      render: (text: string) => text ? (
        <Tooltip title={new Date(text).toLocaleString('zh-CN')} placement="topLeft">
          <div style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
            {new Date(text).toLocaleString('zh-CN')}
          </div>
        </Tooltip>
      ) : '-',
    },
    {
      title: '开始执行时间',
      dataIndex: 'startedAt',
      key: 'startedAt',
      width: getColWidth('startedAt', 160),
      onHeaderCell: () => ({
        width: getColWidth('startedAt', 160),
        onResize: handleResize('startedAt'),
      }),
      // 生成触发（定时调度 / 手动 Step3 / 一键执行）或手动 Step5 加载时记录
      render: (text: string) => text ? (
        <Tooltip title={new Date(text).toLocaleString('zh-CN')} placement="topLeft">
          <div style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
            {new Date(text).toLocaleString('zh-CN')}
          </div>
        </Tooltip>
      ) : '-',
    },
    {
      title: '最后执行时间',
      dataIndex: 'completedAt',
      key: 'completedAt',
      width: getColWidth('completedAt', 160),
      onHeaderCell: () => ({
        width: getColWidth('completedAt', 160),
        onResize: handleResize('completedAt'),
      }),
      // 取以下时间中较新的一个，避免「某一路径没写」被误判成没更新：
      // 1) completedAt：最终完成（含后台推理物化）
      // 2) lastScheduledRunAt：装载完成（推理还在后台时只有它更新）
      // 3) 最新一条执行日志的 finishedAt：执行失败时水位不推进，但这次执行确实发生过
      render: (text: string, record: PipelineTask) => {
        // 取所有执行日志里最新的 finishedAt（不依赖数组落库顺序）
        const logFinishedAts = (record.executionLogs || []).map(l => l.finishedAt).filter(Boolean);
        const candidates = [text, record.lastScheduledRunAt, ...logFinishedAts].filter(Boolean) as string[];
        const value = candidates.length > 0
          ? candidates.reduce((a, b) => (new Date(a).getTime() >= new Date(b).getTime() ? a : b))
          : null;
        return value ? (
          <Tooltip title={new Date(value).toLocaleString('zh-CN')} placement="topLeft">
            <div style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
              {new Date(value).toLocaleString('zh-CN')}
            </div>
          </Tooltip>
        ) : '-';
      },
    },
    {
      title: '日志',
      key: 'logs',
      width: getColWidth('logs', 70),
      onHeaderCell: () => ({
        width: getColWidth('logs', 70),
        onResize: handleResize('logs'),
      }),
      render: (_: any, record: PipelineTask) => {
        const logCount = record.executionLogs?.length || 0;
        return (
          <Tooltip title={logCount > 0 ? `共 ${logCount} 条执行记录` : '暂无执行记录'}>
            <Button type="link" size="small"
              icon={<FileTextOutlined style={{ color: logCount > 0 ? '#1890ff' : '#ccc' }} />}
              onClick={() => { setLogModalTask(record); setLogModalOpen(true); }}
              disabled={logCount === 0} />
          </Tooltip>
        );
      },
    },
    {
      title: '操作',
      key: 'action',
      width: getColWidth('action', 140),
      onHeaderCell: () => ({
        width: getColWidth('action', 150),
        onResize: handleResize('action'),
      }),
      render: (_: any, record: PipelineTask) => (
        <Space size={0}>
          <Tooltip title="继续执行">
            <Button type="link" size="small" icon={<NodeIndexOutlined />}
              onClick={() => handleStartWizard(record)} />
          </Tooltip>
          <Tooltip title="修改配置">
            <Button type="link" size="small" icon={<EditOutlined />}
              onClick={() => openModifyModal(record)} />
          </Tooltip>
          <Tooltip title={record.scheduleEnabled ? `定时调度 (${record.scheduleCron})` : '定时调度'}>
            <Button type="link" size="small"
              icon={<ClockCircleOutlined style={{ color: record.scheduleEnabled ? '#1890ff' : undefined }} />}
              onClick={() => { setScheduleTask(record); setScheduleModalOpen(true); }} />
          </Tooltip>
          <Tooltip title="删除">
            <Button type="link" size="small" danger icon={<DeleteOutlined />}
              onClick={() => handleDeleteTask(record.id)} />
          </Tooltip>
        </Space>
      ),
    },
  ];

  const renderListView = () => (
    <>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
        <Title level={4} style={{ margin: 0 }}>实例化流水线作业管理</Title>
        <Space>
          <Button danger icon={<DeleteOutlined />} onClick={handleBatchDelete}>
            批量删除{selectedRowKeys.length > 0 ? ` (${selectedRowKeys.length})` : ''}
          </Button>
          <Input.Search
            placeholder="输入关键词过滤..."
            allowClear
            value={searchKeyword}
            onChange={(e) => setSearchKeyword(e.target.value)}
            onSearch={(v) => setSearchKeyword(v)}
            style={{ width: 240 }}
          />
          <Button type="primary" icon={<PlusOutlined />} onClick={openCreateModal}>
            新建流水线
          </Button>
          <Button icon={<ReloadOutlined />} onClick={() => fetchTasks()}>
            刷新
          </Button>
        </Space>
      </div>

      <Card styles={{ body: { padding: 0 } }}>
        <Table
          rowKey="id"
          columns={columns}
          components={{ header: { cell: ResizableTitle } }}
          dataSource={tasks}
          loading={loading}
          rowSelection={{
            selectedRowKeys,
            onChange: (keys) => setSelectedRowKeys(keys),
          }}
          pagination={{
            current: pagination.current,
            pageSize: pagination.pageSize,
            total: pagination.total,
            showSizeChanger: true,
            showTotal: (t: number) => `共 ${t} 条`,
            onChange: (page, size) => fetchTasks(page, size),
          }}
          scroll={{ x: 'max-content' }}
          locale={{ emptyText: (
            <Empty description="暂无流水线任务">
              <Button type="primary" icon={<PlusOutlined />} onClick={openCreateModal}>
                创建第一个流水线
              </Button>
            </Empty>
          )}}
        />
      </Card>

      <Modal
        title="新建实例化流水线作业"
        open={createModalOpen}
        onOk={handleCreateTask}
        onCancel={() => setCreateModalOpen(false)}
        okText="创建并进入配置"
        confirmLoading={creating}
        width={560}
        destroyOnClose
      >
        <Space direction="vertical" style={{ width: '100%' }} size="middle">
          <div>
            <Text strong>流水线名称 *</Text>
            <Input
              placeholder="请输入流水线名称"
              value={taskName}
              onChange={(e) => setTaskName(e.target.value)}
              style={{ marginTop: 4 }}
              maxLength={50}
              showCount
            />
          </div>
          <div>
            <Text strong>工作模式 *</Text>
            <div style={{ marginTop: 4 }}>
              <Radio.Group
                value={taskMode}
                onChange={(e) => setTaskMode(e.target.value)}
                style={{ width: '100%', display: 'flex', flexDirection: 'column', gap: 8 }}
              >
                <Radio.Button value="db_ttl" style={{ width: '100%', textAlign: 'center', borderRadius: 6, marginInlineEnd: 0 }}>数据库+TTL模式（从数据表+TTL文件合成新TTL文件加载到本体实例库）</Radio.Button>
                <Radio.Button value="db_only" style={{ width: '100%', textAlign: 'center', borderRadius: 6, marginInlineEnd: 0 }}>仅数据库模式（从数据表生成ttl文件加载到本体实例库）</Radio.Button>
                <Radio.Button value="ttl_only" style={{ width: '100%', textAlign: 'center', borderRadius: 6, marginInlineEnd: 0 }}>仅TTL模式（TTL文件直接加载到本体实例库）</Radio.Button>
              </Radio.Group>
            </div>
          </div>
          <div>
            <Text strong>租户 *</Text>
            <Select
              placeholder="请选择租户"
              value={taskTenantId}
              onChange={handleTenantChange}
              style={{ width: '100%', marginTop: 4 }}
              showSearch
              optionFilterProp="children"
            >
              {tenants.map((t) => (
                <Option key={t.id} value={t.id}>{t.name}</Option>
              ))}
            </Select>
          </div>
          <div>
            <Text strong>目标本体实例 *</Text>
            <Select
              placeholder={instances.length === 0 ? '请先选择租户' : '选择要加载到的本体实例'}
              value={taskInstanceId || undefined}
              onChange={setTaskInstanceId}
              style={{ width: '100%', marginTop: 4 }}
              showSearch
              optionFilterProp="children"
              disabled={instances.length === 0}
              notFoundContent="该租户下无本体实例，请先创建"
            >
              {instances.map((inst) => {
                // 「换图不删图」清空/覆盖会给 graph_uri 追加 __v<时间戳> 指纹，展示前剥掉（displayGraphUri）
                const graphUriSuffix = displayGraphUri(inst.graphUri).split('/').pop() || '';
                return (
                  <Option key={inst.id} value={inst.id}>
                    {inst.name}{graphUriSuffix && graphUriSuffix !== inst.name ? ` (${graphUriSuffix})` : ''}
                  </Option>
                );
              })}
            </Select>
            <Text type="secondary" style={{ fontSize: 11, marginTop: 2, display: 'block' }}>
              同一租户可创建多个本体实例，同一实例可被多次流水线作业增量追加
            </Text>
          </div>
          {DB_REQUIRED_MODES.includes(taskMode) && (
            <div>
              <Text strong>数据源 (数据库) *</Text>
              <Select
                mode="multiple"
                placeholder="请选择数据源（可多选）"
                value={taskDatasourceIds}
                onChange={setTaskDatasourceIds}
                style={{ width: '100%', marginTop: 4 }}
                showSearch
                optionFilterProp="children"
              >
                {datasources.map((ds) => (
                  <Option key={ds.id} value={ds.id}>
                    {ds.name} ({ds.type})
                  </Option>
                ))}
              </Select>
            </div>
          )}
          {taskMode !== 'db_only' && (
            <div>
              <Text strong>本体模型 (TTL) *</Text>
              <Select
                placeholder="请选择本体模型"
                value={taskOntologyId}
                onChange={setTaskOntologyId}
                style={{ width: '100%', marginTop: 4 }}
                showSearch
                optionFilterProp="children"
              >
                {ontologies.map((o) => (
                  <Option key={o.id} value={o.id}>
                    {o.name}{o.versionName ? ` (${o.versionName})` : ''}
                  </Option>
                ))}
              </Select>
            </div>
          )}
          <div>
            <Text strong>描述</Text>
            <Input.TextArea
              placeholder="可选，描述本次流水线的目的"
              value={taskDesc}
              onChange={(e) => setTaskDesc(e.target.value)}
              rows={3}
              style={{ marginTop: 4 }}
              maxLength={200}
              showCount
            />
          </div>
        </Space>
      </Modal>

      <Modal
        title="修改流水线配置"
        open={modifyModalOpen}
        onOk={handleModifySubmit}
        onCancel={() => setModifyModalOpen(false)}
        okText="保存修改"
        confirmLoading={modifySubmitting}
        width={560}
        destroyOnClose
      >
        <Space direction="vertical" style={{ width: '100%' }} size="middle">
          <div>
            <Text strong>流水线名称 *</Text>
            <Input
              placeholder="请输入流水线名称"
              value={modifyName}
              onChange={(e) => setModifyName(e.target.value)}
              style={{ marginTop: 4 }}
              maxLength={50}
              showCount
            />
          </div>
          <div>
            <Text strong>工作模式 *</Text>
            <div style={{ marginTop: 4 }}>
              <Radio.Group
                value={modifyMode}
                onChange={(e) => setModifyMode(e.target.value)}
                style={{ width: '100%', display: 'flex', flexDirection: 'column', gap: 8 }}
              >
                <Radio.Button value="db_ttl" style={{ width: '100%', textAlign: 'center', borderRadius: 6, marginInlineEnd: 0 }}>数据库+TTL模式（从数据表+TTL文件合成新TTL文件加载到本体实例库）</Radio.Button>
                <Radio.Button value="db_only" style={{ width: '100%', textAlign: 'center', borderRadius: 6, marginInlineEnd: 0 }}>仅数据库模式（从数据表生成ttl文件加载到本体实例库）</Radio.Button>
                <Radio.Button value="ttl_only" style={{ width: '100%', textAlign: 'center', borderRadius: 6, marginInlineEnd: 0 }}>仅TTL模式（TTL文件直接加载到本体实例库）</Radio.Button>
              </Radio.Group>
            </div>
          </div>
          <div>
            <Text strong>租户 *</Text>
            <Select
              placeholder="请选择租户"
              value={modifyTenantId}
              onChange={handleModifyTenantChange}
              style={{ width: '100%', marginTop: 4 }}
              showSearch
              optionFilterProp="children"
            >
              {tenants.map((t) => (
                <Option key={t.id} value={t.id}>{t.name}</Option>
              ))}
            </Select>
          </div>
          <div>
            <Text strong>目标本体实例 *</Text>
            <Select
              placeholder={modifyInstances.length === 0 ? '请先选择租户' : '选择要加载到的本体实例'}
              value={modifyInstanceId || undefined}
              onChange={setModifyInstanceId}
              style={{ width: '100%', marginTop: 4 }}
              showSearch
              optionFilterProp="children"
              disabled={modifyInstances.length === 0}
              notFoundContent="该租户下无本体实例，请先创建"
            >
              {modifyInstances.map((inst) => {
                // 「换图不删图」清空/覆盖会给 graph_uri 追加 __v<时间戳> 指纹，展示前剥掉（displayGraphUri）
                const graphUriSuffix = displayGraphUri(inst.graphUri).split('/').pop() || '';
                return (
                  <Option key={inst.id} value={inst.id}>
                    {inst.name}{graphUriSuffix && graphUriSuffix !== inst.name ? ` (${graphUriSuffix})` : ''}
                  </Option>
                );
              })}
            </Select>
            <Text type="secondary" style={{ fontSize: 11, marginTop: 2, display: 'block' }}>
              同一租户可创建多个本体实例，同一实例可被多次流水线作业增量追加
            </Text>
          </div>
          {DB_REQUIRED_MODES.includes(modifyMode) && (
            <div>
              <Text strong>数据源 (数据库) *</Text>
              <Select
                mode="multiple"
                placeholder="请选择数据源（可多选）"
                value={modifyDatasourceIds}
                onChange={setModifyDatasourceIds}
                style={{ width: '100%', marginTop: 4 }}
                showSearch
                optionFilterProp="children"
              >
                {datasources.map((ds) => (
                  <Option key={ds.id} value={ds.id}>
                    {ds.name} ({ds.type})
                  </Option>
                ))}
              </Select>
            </div>
          )}
          {modifyMode !== 'db_only' && (
            <div>
              <Text strong>本体模型 (TTL) *</Text>
              <Select
                placeholder="请选择本体模型"
                value={modifyOntologyId}
                onChange={setModifyOntologyId}
                style={{ width: '100%', marginTop: 4 }}
                showSearch
                optionFilterProp="children"
              >
                {ontologies.map((o) => (
                  <Option key={o.id} value={o.id}>
                    {o.name}{o.versionName ? ` (${o.versionName})` : ''}
                  </Option>
                ))}
              </Select>
            </div>
          )}
          <div>
            <Text strong>描述</Text>
            <Input.TextArea
              placeholder="可选，描述本次流水线的目的"
              value={modifyDesc}
              onChange={(e) => setModifyDesc(e.target.value)}
              rows={3}
              style={{ marginTop: 4 }}
              maxLength={200}
              showCount
            />
          </div>
        </Space>
      </Modal>

      <ScheduleModal
        visible={scheduleModalOpen}
        task={scheduleTask}
        onClose={() => setScheduleModalOpen(false)}
      />

      <Modal
        title={
          <Space>
            <FileTextOutlined />
            <span>执行日志 — {logModalTask?.name}</span>
          </Space>
        }
        open={logModalOpen}
        onCancel={() => setLogModalOpen(false)}
        footer={null}
        width={720}
      >
        {logModalTask?.executionLogs && logModalTask.executionLogs.length > 0 ? (
          <div style={{ maxHeight: 480, overflow: 'auto' }}>
            {[...logModalTask.executionLogs].reverse().map((log, idx) => (
              <div
                key={log.id}
                style={{
                  padding: '12px',
                  marginBottom: 8,
                  borderRadius: 6,
                  background: log.status === 'SUCCESS' ? '#f6ffed' : '#fff2f0',
                  border: `1px solid ${log.status === 'SUCCESS' ? '#b7eb8f' : '#ffccc7'}`,
                }}
              >
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6 }}>
                  <Space size={8}>
                    <Tag color={log.status === 'SUCCESS' ? 'success' : 'error'}>
                      {log.status === 'SUCCESS' ? '成功' : '失败'}
                    </Tag>
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      #{(logModalTask.executionLogs?.length ?? 0) - idx}
                    </Text>
                  </Space>
                  <Text type="secondary" style={{ fontSize: 12 }}>
                    {new Date(log.startedAt).toLocaleString('zh-CN')}
                  </Text>
                </div>
                <Descriptions size="small" column={2} style={{ fontSize: 12 }}>
                  <Descriptions.Item label="开始时间">
                    {new Date(log.startedAt).toLocaleString('zh-CN')}
                  </Descriptions.Item>
                  <Descriptions.Item label="结束时间">
                    {new Date(log.finishedAt).toLocaleString('zh-CN')}
                  </Descriptions.Item>
                  {log.triplesCount > 0 && (
                    <Descriptions.Item label="三元组数">
                      {log.triplesCount.toLocaleString()}
                    </Descriptions.Item>
                  )}
                  {log.jobId && (
                    <Descriptions.Item label="作业ID">
                      <Text code style={{ fontSize: 11 }}>{log.jobId.substring(0, 8)}...</Text>
                    </Descriptions.Item>
                  )}
                </Descriptions>
                {log.errorMessage && (
                  <div style={{ marginTop: 8, padding: '8px 12px', background: '#fff', borderRadius: 4, border: '1px solid #ffccc7' }}>
                    <Text type="danger" style={{ fontSize: 12, whiteSpace: 'pre-wrap' }}>{log.errorMessage}</Text>
                  </div>
                )}
              </div>
            ))}
          </div>
        ) : (
          <Empty description="暂无执行记录" />
        )}
      </Modal>
    </>
  );

  const renderWizardView = () => {
    if (!taskId) return <div />;

    const stepsWithDisabled = PIPELINE_STEPS.map((s, i) => ({
      ...s,
      disabled: isStepSkipped(wizardMode, i),
    }));

    return (
      <div>
        <div style={{ display: 'flex', alignItems: 'center', marginBottom: 16 }}>
          <Button icon={<ArrowLeftOutlined />} onClick={handleBackToList} style={{ marginRight: 16 }}>
            返回列表
          </Button>
          <Title level={4} style={{ margin: 0 }}>实例化流水线作业管理{taskName ? ` - ${taskName}` : ''}</Title>
          {wizardMode && (
            <Tag style={{ marginLeft: 12 }}>
              {wizardMode === 'db_ttl' ? '数据库+TTL模式' : wizardMode === 'db_only' ? '数据库模式' : '仅TTL模式'}
            </Tag>
          )}
        </div>
        <Steps
          current={currentStep}
          onChange={(step) => { if (!isStepSkipped(wizardMode, step)) goToStep(step); }}
          items={stepsWithDisabled}
          style={{ marginBottom: 24 }}
        />
        <Card>
          <div style={{ display: currentStep === 0 ? 'block' : 'none' }}>
            {mountedSteps.has(0) && (
              <Step1UploadTtl
                key={`step1-${wizardEntryKey}`}
                taskId={taskId}
                onStepComplete={() => handleNextFrom(0)}
                onBack={handleBackToList}
              />
            )}
          </div>
          <div style={{ display: currentStep === 1 ? 'block' : 'none' }}>
            {mountedSteps.has(1) && (
              <Step2ModelMapping
                key={`step2-${wizardEntryKey}`}
                taskId={taskId}
                onNext={() => handleNextFrom(1)}
                onPrev={() => handlePrevFrom(1)}
              />
            )}
          </div>
          <div style={{ display: currentStep === 2 ? 'block' : 'none' }}>
            {mountedSteps.has(2) && (
              <Step3Generate
                key={`step3-${wizardEntryKey}`}
                taskId={taskId}
                onNext={() => handleNextFrom(2)}
                onPrev={() => handlePrevFrom(2)}
                onComplete={handleBackToList}
              />
            )}
          </div>
          <div style={{ display: currentStep === 3 ? 'block' : 'none' }}>
            {mountedSteps.has(3) && (
              <Step4Preview
                key={`step4-${wizardEntryKey}`}
                taskId={taskId}
                currentStep={currentStep}
                stepIndex={3}
                onNext={() => handleNextFrom(3)}
                onPrev={() => handlePrevFrom(3)}
              />
            )}
          </div>
          <div style={{ display: currentStep === 4 ? 'block' : 'none' }}>
            {mountedSteps.has(4) && (
              <Step5Load
                key={`step5-${wizardEntryKey}`}
                taskId={taskId}
                currentStep={currentStep}
                stepIndex={4}
                onPrev={() => handlePrevFrom(4)}
                onComplete={handleBackToList}
              />
            )}
          </div>
        </Card>
      </div>
    );
  };

  return (
    <div>
      <div style={{ display: mode === 'list' ? 'block' : 'none' }}>
        {renderListView()}
      </div>
      <div style={{ display: mode === 'wizard' ? 'block' : 'none' }}>
        {renderWizardView()}
      </div>
    </div>
  );
};

export default InstantiationPipelinePage;
