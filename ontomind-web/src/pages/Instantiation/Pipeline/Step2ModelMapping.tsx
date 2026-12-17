import React, { useState, useEffect, useCallback, useRef, useMemo } from 'react';
import {
  Table, Button, Space, Tag, message, Empty, Spin,
  Alert, Typography, Select, Input, Card, Modal,
  InputNumber, Segmented, Popconfirm, Switch, Radio, AutoComplete, Checkbox,
} from 'antd';
import {
  RobotOutlined, SaveOutlined, ThunderboltOutlined,
  ArrowLeftOutlined, ArrowRightOutlined,
  EditOutlined, CheckCircleOutlined, ReloadOutlined,
  CloseCircleOutlined, DeleteOutlined, PlusOutlined,
  DownloadOutlined, UploadOutlined, ClearOutlined,
} from '@ant-design/icons';
import {
  getPipelineTask,
  saveMappingConfirm,
  getDefaultSystemPrompt,
  createPipelineMappingSSE,
  exportMappingExcel,
  importMappingExcel,
  analyzeMapping,
  autoFixMapping,
  saveTableJoinKeys,
  listDataSourceTablesPaged,
} from '@/api/instantiation';
import { getTableSchema } from '@/api/datasource';
import type { MappingAnalysisReport, MappingIssue, MappingIssueRef } from '@/api/instantiation';
import { getObjectTypes } from '@/api/ontology';
import { getActiveProviders } from '@/api/model';
import { firstChatModelKey, isEmbeddingModel } from '@/utils/model';
import type { ModelProvider } from '@/types';
import { normalizePipelineMode } from '@/types/instantiation';
import type {
  PipelineTask, DataPropertyMapping, ObjectPropertyMappingItem, TableJoinKey,
} from '@/types/instantiation';
import Step2DataMappingFlowView from './Step2DataMappingFlowView';
import Step2ObjMappingGraphView from './Step2ObjMappingGraphView';
import Step2MappingInsight from './Step2MappingInsight';

const { Text, Title } = Typography;
const { TextArea } = Input;

/** 只把 true / "true" / "1" / "yes" 视为多值。Excel 往返会把 false 存成字符串 "false"。 */
function asMultiValued(v: unknown): boolean {
  if (typeof v === 'boolean') return v;
  if (typeof v === 'number') return v === 1;
  if (typeof v === 'string') {
    const s = v.trim().toLowerCase();
    return s === 'true' || s === '1' || s === 'yes';
  }
  return false;
}

/** 复合键列名数组 → 逗号拼接字符串（空数组返回空串），供对象属性复合键编辑框显示。 */
function colsToStr(cols?: string[]): string {
  return (cols && cols.length > 0) ? cols.join(', ') : '';
}

/** 逗号/中英文逗号/分号/顿号拼接的列名字符串 → 非空列名数组，供对象属性复合键编辑框解析。 */
function strToCols(s: string): string[] {
  if (!s || !s.trim()) return [];
  return s.split(/[,，;；、]+/).map(x => x.trim()).filter(Boolean);
}

/** 对象属性「源表关联列」的有效列：优先复合列，否则单列（含旧 matchedColumn 兼容） */
function srcColsOf(m: ObjectPropertyMappingItem): string[] {
  const c = m.sourceMatchedColumns || [];
  if (c.length > 0) return c;
  const s = m.sourceMatchedColumn || m.matchedColumn;
  return s ? [s] : [];
}

/** 对象属性「目标表关联列」的有效列：优先复合列，否则单列 */
function tgtColsOf(m: ObjectPropertyMappingItem): string[] {
  const c = m.targetMatchedColumns || [];
  if (c.length > 0) return c;
  const s = m.targetMatchedColumn;
  return s ? [s] : [];
}

interface Step2Props {
  taskId: string;
  onNext: () => void;
  onPrev: () => void;
}

/** 新增跨表关联键弹窗里的一行扩展表配置 */
interface JoinKeyDraftExtension {
  tableName: string;
  joinKeyColumn: string;
}

/** 新增跨表关联键弹窗草稿：主表 + 主表键列 + 多个扩展表/键列 */
interface JoinKeyDraft {
  className: string;
  mainTable: string;
  mainKeyColumn: string;
  extensions: JoinKeyDraftExtension[];
}

/** 表列下拉选项（label 仅列名，便于标签与搜索；类型/主键/注释用于下拉项展示） */
interface TableColumnOption {
  value: string;
  label: string;
  type?: string;
  comment?: string;
  primaryKey?: boolean;
}

const emptyJoinKeyDraft = (): JoinKeyDraft => ({
  className: '',
  mainTable: '',
  mainKeyColumn: '',
  extensions: [{ tableName: '', joinKeyColumn: '' }],
});

/** 列下拉项：列名 + 类型 + 主键标记 + 注释 */
const renderColumnOption = (option: any) => {
  const data = option?.data || option || {};
  return (
    <Space size={6}>
      <span>{data.label ?? data.value}</span>
      {data.type ? <Text type="secondary" style={{ fontSize: 12 }}>{data.type}</Text> : null}
      {data.primaryKey ? <Tag color="gold" style={{ marginInlineEnd: 0, fontSize: 11 }}>主键</Tag> : null}
      {data.comment ? (
        <Text type="secondary" style={{ fontSize: 12, maxWidth: 260 }} ellipsis={{ tooltip: data.comment }}>
          {data.comment}
        </Text>
      ) : null}
    </Space>
  );
};

const ALL_DATA_TYPES = [
  // 字符串族 (8)
  'xsd:string', 'xsd:normalizedString', 'xsd:token',
  'rdf:langString', 'rdf:PlainLiteral', 'rdf:XMLLiteral', 'rdfs:Literal',
  'rdf:List',
  'xsd:language',
  // 数值族 (19)
  'xsd:decimal', 'xsd:integer', 'xsd:int', 'xsd:long', 'xsd:short', 'xsd:byte',
  'xsd:nonNegativeInteger', 'xsd:positiveInteger', 'xsd:nonPositiveInteger', 'xsd:negativeInteger',
  'xsd:unsignedInt', 'xsd:unsignedLong', 'xsd:unsignedShort', 'xsd:unsignedByte',
  'xsd:float', 'xsd:double', 'owl:real', 'owl:rational', 'xsd:anyAtomicType',
  // 日期时间族 (13)
  'xsd:dateTime', 'xsd:dateTimeStamp', 'xsd:date', 'xsd:time',
  'xsd:gYear', 'xsd:gYearMonth', 'xsd:gMonth', 'xsd:gMonthDay', 'xsd:gDay',
  'xsd:duration', 'xsd:yearMonthDuration', 'xsd:dayTimeDuration', 'xsd:boolean',
  // 二进制/URI/XML杂项 (8)
  'xsd:hexBinary', 'xsd:base64Binary', 'xsd:anyURI',
  'xsd:Name', 'xsd:NCName', 'xsd:NMTOKEN', 'xsd:NMTOKENS', 'xsd:QName',
];

// 报告问题级别的排序与高亮底色
const SEVERITY_RANK: Record<string, number> = { error: 0, warning: 1, info: 2 };
const SEVERITY_BG: Record<string, string> = {
  error: '#fff1f0',
  warning: '#fff7e6',
  info: '#e6f4ff',
};
const FLASH_BG = '#ffe58f';

const Step2ModelMapping: React.FC<Step2Props> = ({ taskId, onNext, onPrev }) => {
  const [task, setTask] = useState<PipelineTask | null>(null);
  const [loading, setLoading] = useState(false);
  const [mapping, setMapping] = useState(false);
  const [saving, setSaving] = useState(false);

  // AI 模型选择
  const [providers, setProviders] = useState<ModelProvider[]>([]);
  const [selectedModelKey, setSelectedModelKey] = useState('');
  const [systemPrompt, setSystemPrompt] = useState('');

  // 映射结果
  const [dataMappings, setDataMappings] = useState<DataPropertyMapping[]>([]);
  const [objMappings, setObjMappings] = useState<ObjectPropertyMappingItem[]>([]);
  const [joinKeys, setJoinKeys] = useState<TableJoinKey[]>([]);
  const joinKeysRef = useRef<TableJoinKey[]>([]);
  // 用户显式删除的（类, 扩展表）条目，防止自动补齐 effect 把已删条目重新加回来
  const removedJoinKeysRef = useRef<Set<string>>(new Set());
  const [joinKeySaving, setJoinKeySaving] = useState(false);
  // 新增关联键弹窗
  const [joinKeyModalOpen, setJoinKeyModalOpen] = useState(false);
  const [joinKeyDraft, setJoinKeyDraft] = useState<JoinKeyDraft>(emptyJoinKeyDraft);
  // 弹窗内表列下拉：表名 → 列选项（按需从数据源 schema 加载，缓存于 ref 供渲染与去重）
  const [tableColumns, setTableColumns] = useState<Record<string, TableColumnOption[]>>({});
  const [tableColumnsLoading, setTableColumnsLoading] = useState<Record<string, boolean>>({});
  const tableColumnsRef = useRef<Record<string, TableColumnOption[]>>({});
  const tableColumnsLoadingRef = useRef<Set<string>>(new Set());
  // 表名(tableKey) → 数据源元信息，解析一次后复用
  const tableMetaRef = useRef<Record<string, { datasourceId?: string; schema?: string; tableName?: string } | null>>({});
  const [mappingGenerated, setMappingGenerated] = useState(false);

  // 映射洞察分析报告
  const [insightReport, setInsightReport] = useState<MappingAnalysisReport | null>(null);
  const [insightLoading, setInsightLoading] = useState(false);
  const [autoFixing, setAutoFixing] = useState(false);

  // 点击报告条目后要高亮定位的行（table + _key），短暂高亮后自动清除
  const [flashKey, setFlashKey] = useState<{ table: 'data' | 'object'; key: string } | null>(null);
  // 点击报告条目后要滚动定位的「跨表关联键」卡片，短暂高亮后自动清除
  const [flashCard, setFlashCard] = useState<'data_join_key' | null>(null);

  // 两个映射表的分页（受控）：点击报告条目时跳转到目标行所在页
  const [dataPage, setDataPage] = useState({ current: 1, pageSize: 15 });
  const [objPage, setObjPage] = useState({ current: 1, pageSize: 15 });

  // 两个映射表的在线搜索关键字（各自独立）
  const [dataSearch, setDataSearch] = useState('');
  const [objSearch, setObjSearch] = useState('');

  // 编辑弹窗
  const [editingDataRow, setEditingDataRow] = useState<DataPropertyMapping | null>(null);
  const [editingObjRow, setEditingObjRow] = useState<ObjectPropertyMappingItem | null>(null);

  // 视图模式切换
  const [dataViewMode, setDataViewMode] = useState<'table' | 'visual'>('table');
  const [objViewMode, setObjViewMode] = useState<'table' | 'visual'>('table');

  // 批量选择
  const [selectedDataRowKeys, setSelectedDataRowKeys] = useState<React.Key[]>([]);
  const [selectedObjRowKeys, setSelectedObjRowKeys] = useState<React.Key[]>([]);

  // LLM流式输出
  const [streamOutput, setStreamOutput] = useState('');
  const [streaming, setStreaming] = useState(false);
  const [streamDone, setStreamDone] = useState(false);
  const sseRef = useRef<{ close: () => void } | null>(null);
  const streamBoxRef = useRef<HTMLDivElement>(null);

  // 编辑弹窗：记录原始行 _key，用于定位要更新的行（同一 propertyIri 可能映射到不同列，className+propertyIri 不是唯一键；
  // 分页模式下 Table render 的 index 是页内索引而非全局索引，不能用它定位 dataMappings 中的行）
  const editingDataOrigRef = useRef<string | null>(null);
  const editingObjOrigRef = useRef<string | null>(null);

  // 导入文件选择 input ref
  const fileInputRef = useRef<HTMLInputElement>(null);
  // 导入时严格校验：缺 SWRL 规则 body 依赖的 (类,属性) 直接拒绝导入
  const [strictRuleBodyCheck, setStrictRuleBodyCheck] = useState(false);

  // 定位滚动目标：两个映射表格的容器（点击报告条目后滚动到对应表）
  const dataTableRef = useRef<HTMLDivElement>(null);
  const objTableRef = useRef<HTMLDivElement>(null);
  // 定位滚动目标：「跨表关联键」卡片的容器
  const dataJoinKeyCardRef = useRef<HTMLDivElement>(null);

  // 稳定行 key 生成器，避免删除后 index 变化导致 rowSelection 状态错乱
  const keyCounterRef = useRef(0);
  const genKey = () => `rk_${++keyCounterRef.current}`;
  const withKeys = <T extends object>(items: T[]): (T & { _key: string })[] =>
    items.map(item => {
      const row: any = { _key: genKey(), ...item };
      if (Object.prototype.hasOwnProperty.call(item, 'isMultiValued')) {
        row.isMultiValued = asMultiValued((item as any).isMultiValued);
      }
      return row;
    });

  const fetchData = useCallback(async () => {
    setLoading(true);
    try {
      const taskData = await getPipelineTask(taskId);
      setTask(taskData);

      if (taskData.dataPropMapping) {
        setDataMappings(withKeys(JSON.parse(taskData.dataPropMapping)));
        setMappingGenerated(true);
      }
      if (taskData.objPropMapping) {
        setObjMappings(withKeys(JSON.parse(taskData.objPropMapping)));
        setMappingGenerated(true);
      }
      if (taskData.tableJoinKeys) {
        try {
          const jk = JSON.parse(taskData.tableJoinKeys);
          if (Array.isArray(jk)) {
            removedJoinKeysRef.current.clear(); // 重新加载（含导入 Excel 后刷新）清除「已删除」标记
            setJoinKeys(jk);
          }
        } catch { /* 忽略非法的关联键 JSON */ }
      }
      const providerList = await getActiveProviders();
      setProviders(providerList || []);
      if (providerList?.length > 0) {
        const key = firstChatModelKey(providerList);
        if (key) setSelectedModelKey(key);
      }

      try {
        const promptInfo = await getDefaultSystemPrompt(taskId);
        if (promptInfo?.defaultSystemPrompt) {
          setSystemPrompt(promptInfo.defaultSystemPrompt);
        }
      } catch { /* use default */ }
    } catch {
      message.error('获取任务数据失败');
    }
    setLoading(false);
  }, [taskId]);

  useEffect(() => {
    fetchData();
  }, [fetchData]);

  // 自动滚动到流式输出底部（只滚动流式输出容器自身，避免 scrollIntoView 连带整页滚动，导致用户无法上翻查看上方内容）
  useEffect(() => {
    const el = streamBoxRef.current;
    if (el) {
      el.scrollTop = el.scrollHeight;
    }
  }, [streamOutput]);

  // taskId 变更时重置流式输出状态（进入不同任务时清空旧输出）
  useEffect(() => {
    setStreamOutput('');
    setStreaming(false);
    setStreamDone(false);
    sseRef.current?.close();
  }, [taskId]);

  // 组件卸载时关闭 SSE 连接
  useEffect(() => {
    return () => {
      sseRef.current?.close();
    };
  }, []);

  const handleGenerateMapping = () => {
    if (!selectedModelKey) {
      message.warning('请先选择AI映射模型');
      return;
    }
    const [providerId, modelId] = selectedModelKey.split('::');
    setMapping(true);
    // 立即给出反馈，避免 SSE 首个事件到达前输出框空白、看起来像没响应
    setStreamOutput('已发起 AI 映射，正在准备本体与表结构...');
    setStreamDone(false);
    setStreaming(true);

    const conn = createPipelineMappingSSE(taskId, {
      providerId,
      modelId,
      systemPrompt,
    }, {
      onEvent: (event: string, data: any) => {
        if (event === 'chunk') {
          setStreamOutput(prev => prev + (data?.content || ''));
        } else if (event === 'status') {
          const msg = data?.message || '';
          setStreamOutput(prev => prev + (prev ? '\n' : '') + `▶ ${msg}`);
          if (data?.provider) {
            setStreamOutput(prev => prev + ` (${data.provider} / ${data.model})`);
          }
        } else if (event === 'system_prompt') {
          // 提示词事件，仅用于调试，不在界面上展示
        } else if (event === 'result') {
          const m = data?.mapping;
          if (m) {
            const dp = withKeys<any>(m.dataPropertyMappings || []);
            const op = withKeys<any>(m.objectPropertyMappings || []);
            const jk = Array.isArray(m.tableJoinKeys) ? m.tableJoinKeys : [];
            setDataMappings(dp);
            setObjMappings(op);
            removedJoinKeysRef.current.clear(); // 重新生成后清除「已删除」标记，让自动补齐重新生效
            setJoinKeys(jk);
            setMappingGenerated(true);
            setStreamOutput(prev => prev + `\n\n✓ 映射完成：${dp.length} 条数据属性，${op.length} 条对象属性`);
            if ((data.autoFilledCount ?? 0) > 0) {
              setStreamOutput(prev => prev + `\n✓ 自动补齐 ${data.autoFilledCount} 条规则依赖属性`);
            }
            showRuleBodyCoverageWarning(data.ruleBodyCoverage);
            // 自动保存（去掉 _key 再保存，避免污染后端数据）
            const clean = (list: any[]) => list.map(({ _key, ...rest }: any) => rest);
            saveMappingConfirm(taskId, {
              dataPropertyMappings: clean(dp),
              objectPropertyMappings: clean(op),
              tableJoinKeys: jk,
            }).then(() => {
              setStreamOutput(prev => prev + '\n✓ 映射已自动保存');
            }).catch(() => {
              setStreamOutput(prev => prev + '\n⚠ 自动保存失败，请手动保存');
            });
          }
        } else if (event === 'done') {
          setStreamDone(true);
          setStreaming(false);
          setMapping(false);
          message.success('AI 映射生成完成');
        } else if (event === 'error') {
          setStreamOutput(prev => prev + `\n✗ 错误: ${data?.message || '未知错误'}`);
        }
      },
      onError: (err: any) => {
        setStreaming(false);
        setMapping(false);
        setStreamOutput(prev => prev + `\n✗ 连接错误: ${err?.message || '未知'}`);
        message.error('AI 映射过程中出错');
      },
      onComplete: () => {
        setStreaming(false);
        setMapping(false);
      },
    });

    sseRef.current = conn;
  };

  const handleSaveAndNext = async () => {
    setSaving(true);
    try {
      await saveMappingConfirm(taskId, {
        dataPropertyMappings: clean(dataMappings),
        objectPropertyMappings: clean(objMappings),
        tableJoinKeys: cleanJoinKeys(),
      });
      message.success('映射已确认');
      onNext();
    } catch {
      message.error('保存映射失败');
    }
    setSaving(false);
  };

  // 抽取公共保存函数，各处复用（自动去掉 _key 避免污染后端数据）
  const clean = (list: any[]) => list.map(({ _key, ...rest }: any) => rest);
  const doSave = useCallback(async (dp: DataPropertyMapping[], op: ObjectPropertyMappingItem[]) => {
    try {
      await saveMappingConfirm(taskId, {
        dataPropertyMappings: clean(dp),
        objectPropertyMappings: clean(op),
        tableJoinKeys: cleanJoinKeys(),
      });
    } catch {
      message.error('保存映射失败');
    }
  }, [taskId]);

  // 触发一次映射洞察分析（手动按钮 / 生成后立即刷新用）
  const runInsight = useCallback(async (dp?: DataPropertyMapping[], op?: ObjectPropertyMappingItem[]) => {
    const dpList = dp ?? dataMappings;
    const opList = op ?? objMappings;
    if (dpList.length === 0 && opList.length === 0) return;
    setInsightLoading(true);
    try {
      const report = await analyzeMapping(taskId, {
        dataPropertyMappings: clean(dpList),
        objectPropertyMappings: clean(opList),
        tableJoinKeys: cleanJoinKeys(),
      });
      setInsightReport(report);
    } catch {
      // 分析失败不阻断映射流程
    } finally {
      setInsightLoading(false);
    }
  }, [taskId, dataMappings, objMappings]);

  // 自动修复对象属性 join 字段配对（值域不匹配 → 目标表值域最重合的列），修复后保存成功才回写并刷新报告
  const handleAutoFix = useCallback(async () => {
    if (autoFixing) return;
    setAutoFixing(true);
    try {
      const res = await autoFixMapping(taskId, {
        dataPropertyMappings: clean(dataMappings),
        objectPropertyMappings: clean(objMappings),
      });
      const fixedOp = withKeys<any>(res.objectPropertyMappings || []);
      // 后端未返回数据属性列表时保持原值，避免版本错配时清空映射
      const fixedDp = res.dataPropertyMappings ? withKeys<any>(res.dataPropertyMappings) : dataMappings;
      const n = res.fixedCount ?? res.fixes?.length ?? 0;
      const dpN = res.dataFixedCount ?? 0;
      if (n === 0 && dpN === 0) {
        message.info('未发现可自动修复项，请人工修正');
        return;
      }
      // 直接保存（可感知失败，不吞异常）：保存成功才回写前端状态
      await saveMappingConfirm(taskId, {
        dataPropertyMappings: clean(fixedDp),
        objectPropertyMappings: clean(fixedOp),
        tableJoinKeys: cleanJoinKeys(),
      });
      setDataMappings(fixedDp);
      setObjMappings(fixedOp);
      message.success(`已自动修复 ${n} 处 join 配对、${dpN} 条数据属性映射`);
      // 修复后立即用新映射刷新洞察报告
      runInsight(fixedDp, fixedOp);
    } catch {
      message.error('自动修复保存失败，映射未变更');
    } finally {
      setAutoFixing(false);
    }
  }, [autoFixing, taskId, dataMappings, objMappings, runInsight]);

  // 映射变化后自动（防抖）刷新洞察报告：加载历史映射、AI 生成、数据/对象属性手动编辑后都会实时更新。
  // 注意：跨表关联键不在此列，改键列不触发，只在「保存关联键」成功后手动刷新（saveJoinKeys 里 runInsight），避免边敲边发请求。
  useEffect(() => {
    if (!mappingGenerated) {
      setInsightReport(null);
      return;
    }
    if (dataMappings.length === 0 && objMappings.length === 0) {
      setInsightReport(null);
      return;
    }
    const timer = setTimeout(() => {
      setInsightLoading(true);
      analyzeMapping(taskId, {
        dataPropertyMappings: clean(dataMappings),
        objectPropertyMappings: clean(objMappings),
        tableJoinKeys: cleanJoinKeys(),
      }).then(setInsightReport).catch(() => {}).finally(() => setInsightLoading(false));
    }, 400);
    return () => clearTimeout(timer);
  }, [dataMappings, objMappings, mappingGenerated, taskId]);

  const handleUpdateDataMapping = async (key: string, updates: Partial<DataPropertyMapping>) => {
    const updated = dataMappings.map((m) => (m as any)._key === key ? { ...m, ...updates } : m);
    setDataMappings(updated);
    await doSave(updated, objMappings);
  };

  const handleUpdateObjMapping = async (key: string, updates: Partial<ObjectPropertyMappingItem>) => {
    const updated = objMappings.map((m) => (m as any)._key === key ? { ...m, ...updates } : m);
    setObjMappings(updated);
    await doSave(dataMappings, updated);
  };

  const handleDeleteDataMapping = async (key: string) => {
    const updated = dataMappings.filter(m => (m as any)._key !== key);
    setDataMappings(updated);
    await doSave(updated, objMappings);
    message.success('已删除');
  };

  const handleDeleteObjMapping = async (key: string) => {
    const updated = objMappings.filter(m => (m as any)._key !== key);
    setObjMappings(updated);
    await doSave(dataMappings, updated);
    message.success('已删除');
  };

  // 清除对象属性的关联键（源/目标关联列），保留整条映射记录本身
  const handleClearObjJoinKey = async (key: string) => {
    const updated = objMappings.map((m) => (m as any)._key === key ? {
      ...m,
      sourceMatchedColumn: '',
      matchedColumn: '',
      targetMatchedColumn: '',
      sourceMatchedColumns: [],
      targetMatchedColumns: [],
    } : m);
    setObjMappings(updated);
    await doSave(dataMappings, updated);
    message.success('已清除关联键');
  };

  const handleBatchDeleteData = () => {
    const keys = new Set(selectedDataRowKeys);
    const count = keys.size;
    const updated = dataMappings.filter(m => !keys.has((m as any)._key));
    setDataMappings(updated);
    setSelectedDataRowKeys([]);
    doSave(updated, objMappings);
    message.success(`已删除 ${count} 条数据属性映射`);
  };

  const handleBatchDeleteObj = () => {
    const keys = new Set(selectedObjRowKeys);
    const count = keys.size;
    const updated = objMappings.filter(m => !keys.has((m as any)._key));
    setObjMappings(updated);
    setSelectedObjRowKeys([]);
    doSave(dataMappings, updated);
    message.success(`已删除 ${count} 条对象属性映射`);
  };

  const handleAddDataMapping = () => {
    editingDataOrigRef.current = null; // 标记为新增
    const newRow = {
      _key: genKey(),
      className: '',
      classIri: '',
      propertyIri: '',
      propertyLabel: '',
      tableName: '',
      column: '',
      columnType: '',
      columnComment: '',
      dataType: 'xsd:string',
      transformRule: '直接映射',
      confidence: 5,
      reason: '手动新增',
    };
    setEditingDataRow(newRow);
  };

  const handleAddObjMapping = () => {
    editingObjOrigRef.current = null; // 标记为新增
    const newRow = {
      _key: genKey(),
      className: '',
      classIri: '',
      sourceTableName: '',
      sourceMatchedColumn: '',
      objectPropertyIri: '',
      objectPropertyLabel: '',
      targetClassIri: '',
      targetClassLabel: '',
      targetTableName: '',
      targetMatchedColumn: '',
      sourceMatchedColumns: [],
      targetMatchedColumns: [],
      matchedColumn: '',
      confidence: 5,
      reason: '手动新增',
    };
    setEditingObjRow(newRow);
  };

  // 导出映射为 Excel（先保存当前映射，保证导出的内容与界面一致，含未保存的跨表关联键）
  const handleExportMapping = async () => {
    try {
      message.loading('正在保存并导出映射...', 0);
      await saveMappingConfirm(taskId, {
        dataPropertyMappings: clean(dataMappings),
        objectPropertyMappings: clean(objMappings),
        tableJoinKeys: cleanJoinKeys(),
      });
      await exportMappingExcel(taskId);
      message.destroy();
      message.success('映射已导出为 Excel 文件');
    } catch (err: any) {
      message.destroy();
      message.error(`导出失败: ${err?.message || '未知错误'}`);
    }
  };

  // 规则 body 覆盖校验结果提示（导入/生成共用）
  const showRuleBodyCoverageWarning = (coverage?: {
    checked?: boolean;
    missingCount?: number;
    items?: Array<{ classKey: string; className: string; missing: Record<string, string> }>;
  }) => {
    if (!coverage?.checked || !coverage.missingCount) return;
    Modal.warning({
      title: `仍有 ${coverage.missingCount} 个规则依赖属性未覆盖`,
      width: 640,
      content: (
        <div>
          <p style={{ marginTop: 8 }}>
            以下 (类, 数据属性) 是 SWRL 规则 body 实际读取、但当前映射没有覆盖的，
            相关规则在实例图上会 0 命中。请补齐后重跑：
          </p>
          <ul style={{ margin: '8px 0 0', paddingLeft: 20, maxHeight: 280, overflow: 'auto' }}>
            {(coverage.items || []).slice(0, 30).map((it, i) => (
              <li key={`${it.classKey}_${i}`} style={{ marginBottom: 4 }}>
                <b>{it.className}</b>：{Array.from(new Set(Object.keys(it.missing || {}).map(k => k.split('@')[0]))).join(', ')}
              </li>
            ))}
          </ul>
        </div>
      ),
    });
  };

  // 导入映射从 Excel
  const handleImportMapping = async (event: React.ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    if (!file) return;
    try {
      message.loading('正在导入映射...', 0);
      const result = await importMappingExcel(taskId, file, strictRuleBodyCheck);
      message.destroy();
      const autoFilled = result.autoFilledCount ?? 0;
      const joinKeyAutoFilled = result.joinKeyAutoFilledCount ?? 0;
      message.success(
        `导入成功：${result.dataPropertyCount} 条数据属性，${result.objectPropertyCount} 条对象属性`
          + `，${result.joinKeyCount ?? 0} 条跨表关联键`
          + (autoFilled > 0 ? `（自动补齐 ${autoFilled} 条规则依赖属性）` : '')
          + (joinKeyAutoFilled > 0 ? `（自动补齐 ${joinKeyAutoFilled} 条关联键）` : ''),
      );
      // 导入即校验：规则 body 依赖的 (类, 属性) 仍有缺失时，点名提示（相关规则会 0 命中）
      showRuleBodyCoverageWarning(result.ruleBodyCoverage);
      // 重新加载任务数据以获取最新的映射
      await fetchData();
    } catch (err: any) {
      message.destroy();
      message.error(`导入失败: ${err?.message || '未知错误'}`);
    } finally {
      // 重置 input 以允许重新选择同一文件
      if (fileInputRef.current) {
        fileInputRef.current.value = '';
      }
    }
  };

  const getConfidenceTag = (conf: number) => {
    if (conf >= 8) return <Tag color="green">高 ({conf})</Tag>;
    if (conf >= 5) return <Tag color="gold">中 ({conf})</Tag>;
    if (conf > 0) return <Tag color="red">低 ({conf})</Tag>;
    return <Tag color="default">无 (0)</Tag>;
  };

  // 从 dataMappings 派生 classTableMap（className → tableName），仅当 dataMappings 变化时重新计算
  const classTableMap = useMemo(() => {
    const m: Record<string, string> = {};
    dataMappings.forEach(d => {
      if (d.className && d.tableName && !m[d.className]) {
        m[d.className] = d.tableName;
      }
    });
    return m;
  }, [dataMappings]);

  // 每个类的全部表（去重，保持数据属性出现顺序，先不做主表重排）
  const tablesByClass = useMemo(() => {
    const m: Record<string, string[]> = {};
    dataMappings.forEach(d => {
      if (!d.className || !d.tableName) return;
      const arr = m[d.className] || (m[d.className] = []);
      if (!arr.includes(d.tableName)) arr.push(d.tableName);
    });
    return m;
  }, [dataMappings]);

  // 每个类的主表：优先取用户在「跨表关联键」里显式指定的 mainTable（须真实出现在该类表集合里，
  // 避免 LLM 裸表名与后端全局 tableKey 的差异导致错配），否则回退到数据属性里第一张表
  const mainTableByClass = useMemo(() => {
    const m: Record<string, string> = {};
    joinKeys.forEach(jk => {
      const mt = (jk.mainTable || '').trim();
      if (!jk.className || !mt || m[jk.className]) return;
      const tables = tablesByClass[jk.className] || [];
      if (tables.includes(mt)) m[jk.className] = mt;
    });
    Object.entries(classTableMap).forEach(([cls, tbl]) => {
      if (!m[cls]) m[cls] = tbl;
    });
    return m;
  }, [joinKeys, tablesByClass, classTableMap]);

  // 派生「同一类跨多张表」的（主表, 扩展表）清单：主表 = mainTableByClass，扩展表 = 其余表
  const multiTablePairs = useMemo(() => {
    const pairs: { className: string; mainTable: string; extensionTable: string }[] = [];
    Object.entries(tablesByClass).forEach(([className, tables]) => {
      if (tables.length > 1) {
        const mainTable = mainTableByClass[className] || tables[0];
        for (const t of tables) {
          if (t !== mainTable) pairs.push({ className, mainTable, extensionTable: t });
        }
      }
    });
    return pairs;
  }, [tablesByClass, mainTableByClass]);

  // 保持 ref 与 state 同步，供保存回调读取最新值（避免 useCallback 闭包陈旧）
  useEffect(() => {
    joinKeysRef.current = joinKeys;
  }, [joinKeys]);

  // 自动补齐缺失的跨表关联键条目（只增不减，保留用户已填的键列；跳过用户显式删除的条目）
  useEffect(() => {
    setJoinKeys(prev => {
      let changed = false;
      const next = [...prev];
      for (const p of multiTablePairs) {
        const key = `${p.className}\u0000${p.extensionTable}`;
        if (removedJoinKeysRef.current.has(key)) continue;
        if (!next.some(jk => jk.className === p.className && jk.tableName === p.extensionTable)) {
          next.push({ className: p.className, tableName: p.extensionTable, joinKeyColumn: '', mainKeyColumn: '', mainTable: p.mainTable });
          changed = true;
        }
      }
      return changed ? next : prev;
    });
  }, [multiTablePairs]);

  // 按类分组：每个类一个组（主表可下拉切换、主表键列填一次，扩展表逐个列出），支持三/四/…张表 + 用户手动新增的条目。
  // 主表 = 用户显式指定的 mainTable（mainTableByClass），否则回退到数据属性里第一张表。
  const joinKeyGroups = useMemo(() => {
    const map = new Map<string, { className: string; mainTable: string; mainKeyColumn: string; extensions: { tableName: string; joinKeyColumn: string }[] }>();
    // 先遍历 joinKeys，收集已保存的键列与显式主表
    for (const jk of joinKeys) {
      if (!jk.className) continue;
      let g = map.get(jk.className);
      if (!g) {
        g = { className: jk.className, mainTable: mainTableByClass[jk.className] || '', mainKeyColumn: '', extensions: [] };
        map.set(jk.className, g);
      }
      if ((jk.mainKeyColumn || '').trim() && !g.mainKeyColumn) {
        g.mainKeyColumn = (jk.mainKeyColumn || '').trim();
      }
      if ((jk.tableName || '').trim() && !g.extensions.some(x => x.tableName === jk.tableName)) {
        g.extensions.push({ tableName: jk.tableName, joinKeyColumn: (jk.joinKeyColumn || '').trim() });
      }
    }
    // 补齐没有 joinKeys 条目但跨多张表的类（保证 UI 完整显示，主表可改）
    Object.entries(tablesByClass).forEach(([cls, tables]) => {
      if (tables.length < 2) return;
      if (!map.has(cls)) {
        map.set(cls, { className: cls, mainTable: mainTableByClass[cls] || tables[0], mainKeyColumn: '', extensions: [] });
      }
      const g = map.get(cls)!;
      for (const t of tables) {
        if (t === g.mainTable) continue;
        // 用户显式删除/改名的条目不再自动补回展示
        if (removedJoinKeysRef.current.has(`${cls}\u0000${t}`)) continue;
        if (!g.extensions.some(x => x.tableName === t)) {
          g.extensions.push({ tableName: t, joinKeyColumn: '' });
        }
      }
    });
    return Array.from(map.values());
  }, [joinKeys, mainTableByClass, tablesByClass]);

  // 更新某张扩展表的键列（按 className+tableName 定位）
  const updateJoinKey = (className: string, tableName: string, value: string) => {
    setJoinKeys(prev => {
      const idx = prev.findIndex(jk => jk.className === className && jk.tableName === tableName);
      if (idx >= 0) {
        const next = [...prev];
        next[idx] = { ...next[idx], joinKeyColumn: value };
        return next;
      }
      // 分组视图里的占位行首次录入键列时，继承该类已有的主表键列
      const mainKey = (prev.find(jk => jk.className === className && (jk.mainKeyColumn || '').trim())?.mainKeyColumn || '').trim();
      return [...prev, { className, tableName, joinKeyColumn: value, mainKeyColumn: mainKey, mainTable: mainTableByClass[className] || '' }];
    });
  };

  // 修改某张扩展表的表名：原地改名并清空键列（列随表变化需重选），目标表已有条目时合并为一条
  const updateExtensionTable = (className: string, oldTable: string, newTable: string) => {
    if (!newTable || newTable === oldTable) return;
    setJoinKeys(prev => {
      const filtered = prev.filter(jk => !(jk.className === className && jk.tableName === newTable && jk.tableName !== oldTable));
      if (filtered.some(jk => jk.className === className && jk.tableName === oldTable)) {
        return filtered.map(jk => (jk.className === className && jk.tableName === oldTable)
          ? { ...jk, tableName: newTable, joinKeyColumn: '' }
          : jk);
      }
      // 该表只有分组视图的占位行（joinKeys 里还没有条目）时直接新增
      const mainKey = (filtered.find(jk => jk.className === className && (jk.mainKeyColumn || '').trim())?.mainKeyColumn || '').trim();
      return [...filtered, {
        className,
        tableName: newTable,
        joinKeyColumn: '',
        mainKeyColumn: mainKey,
        mainTable: mainTableByClass[className] || '',
      }];
    });
    // 旧表改为「已删除」，避免分组视图按类表集合把它自动补回
    if (oldTable) removedJoinKeysRef.current.add(`${className}\u0000${oldTable}`);
    removedJoinKeysRef.current.delete(`${className}\u0000${newTable}`); // 重新启用已删条目
    void loadTableColumns(newTable);
  };

  // 更新某类的主表键列（该类的所有扩展表条目统一写入，保证一致）
  const updateMainKey = (className: string, value: string) => {
    setJoinKeys(prev => {
      const has = prev.some(jk => jk.className === className);
      if (!has) {
        return [...prev, { className, tableName: '', joinKeyColumn: '', mainKeyColumn: value, mainTable: mainTableByClass[className] || '' }];
      }
      return prev.map(jk => jk.className === className ? { ...jk, mainKeyColumn: value } : jk);
    });
  };

  // 修改某类的主表（用户可纠正 AI 判错的主表）：旧主表降级为扩展表、新主表升为主表，
  // 并把两侧的键列角色对调（旧主表键列 → 新扩展表 joinKeyColumn；新主表原 joinKeyColumn → 主表键列）。
  const setMainTable = (className: string, newMain: string) => {
    const oldMain = mainTableByClass[className];
    if (!oldMain || oldMain === newMain) return;
    setJoinKeys(prev => {
      const newMainEntry = prev.find(jk => jk.className === className && jk.tableName === newMain);
      const newMainKey = (newMainEntry?.joinKeyColumn || '').trim();
      const oldMainKey = (prev.find(jk => jk.className === className && (jk.mainKeyColumn || '').trim())?.mainKeyColumn || '').trim();
      // 1) 移除新主表原扩展条目；2) 其余该类的条目迁移 mainTable/mainKeyColumn；3) 补旧主表扩展条目
      let next = prev
        .filter(jk => !(jk.className === className && jk.tableName === newMain))
        .map(jk => jk.className === className ? { ...jk, mainTable: newMain, mainKeyColumn: newMainKey } : jk);
      if (!next.some(jk => jk.className === className && jk.tableName === oldMain)) {
        next = [...next, { className, tableName: oldMain, joinKeyColumn: oldMainKey, mainKeyColumn: newMainKey, mainTable: newMain }];
      }
      return next;
    });
  };

  // 保存用：只保留填了至少一个键列或显式主表的条目（读 ref，避免 useCallback 闭包陈旧）
  const cleanJoinKeys = () => joinKeysRef.current
    .filter(jk => (jk.joinKeyColumn || '').trim() !== '' || (jk.mainKeyColumn || '').trim() !== '' || (jk.mainTable || '').trim() !== '')
    .map(jk => ({
      className: jk.className,
      tableName: (jk.tableName || '').trim(),
      joinKeyColumn: (jk.joinKeyColumn || '').trim(),
      mainKeyColumn: (jk.mainKeyColumn || '').trim(),
      mainTable: (jk.mainTable || '').trim(),
    }));

  // 保存跨表关联键（单独持久化，不覆盖数据/对象属性映射）；成功后手动刷新洞察报告（让 MULTI_TABLE_JOIN_KEY_MISSING 及时消解）
  const saveJoinKeys = async (list?: TableJoinKey[]) => {
    setJoinKeySaving(true);
    try {
      const toSave = (list ?? joinKeysRef.current)
        .filter(jk => (jk.joinKeyColumn || '').trim() !== '' || (jk.mainKeyColumn || '').trim() !== '' || (jk.mainTable || '').trim() !== '')
        .map(jk => ({
          className: jk.className,
          tableName: (jk.tableName || '').trim(),
          joinKeyColumn: (jk.joinKeyColumn || '').trim(),
          mainKeyColumn: (jk.mainKeyColumn || '').trim(),
          mainTable: (jk.mainTable || '').trim(),
        }));
      await saveTableJoinKeys(taskId, toSave);
      message.success('跨表关联键已保存');
      runInsight(); // 保存后刷新洞察（cleanJoinKeys 读 ref，已是最新）
    } catch {
      message.error('保存跨表关联键失败');
    } finally {
      setJoinKeySaving(false);
    }
  };

  // 删除某张扩展表的关联键（标记为已删除，避免自动补齐把它加回来）
  const deleteJoinKey = async (className: string, tableName: string) => {
    const key = `${className}\u0000${tableName}`;
    removedJoinKeysRef.current.add(key);
    const next = joinKeysRef.current.filter(jk => !(jk.className === className && jk.tableName === tableName));
    setJoinKeys(next);
    joinKeysRef.current = next; // 立即同步 ref，保证下方保存读到最新列表
    await saveJoinKeys(next);
  };

  // 新增弹窗可选的类名/表名（来自已有数据属性映射）
  const joinKeyClassOptions = useMemo(() => {
    const set = new Set<string>();
    dataMappings.forEach(d => { if (d.className) set.add(d.className); });
    return Array.from(set).sort();
  }, [dataMappings]);
  const joinKeyTableOptions = useMemo(() => {
    const set = new Set<string>();
    dataMappings.forEach(d => { if (d.tableName) set.add(d.tableName); });
    Object.values(classTableMap).forEach(t => { if (t) set.add(t); });
    return Array.from(set).sort();
  }, [dataMappings, classTableMap]);

  // ===== 新增跨表关联键弹窗：表/列下拉数据 =====
  // 当前任务的数据源 ID（按 tableKey 解析列 schema 需要）
  const joinKeyDatasourceIds = useMemo(() => {
    const ids = (task?.datasourceIds && task.datasourceIds.length > 0)
      ? task.datasourceIds
      : (task?.datasourceId ? [task.datasourceId] : []);
    return ids.filter(Boolean);
  }, [task]);

  // 数据属性映射里已知的列：schema 拉取前即时兜底 / 拉取失败兜底
  const mappedColumnsByTable = useMemo(() => {
    const m: Record<string, TableColumnOption[]> = {};
    dataMappings.forEach(d => {
      if (!d.tableName || !d.column) return;
      const arr = m[d.tableName] || (m[d.tableName] = []);
      if (!arr.some(x => x.value === d.column)) {
        arr.push({ value: d.column, label: d.column, type: d.columnType });
      }
    });
    return m;
  }, [dataMappings]);

  /** 按 tableKey 解析数据源元信息（datasourceId/schema/真实表名），结果缓存 */
  const resolveTableMeta = useCallback(async (tableKey: string) => {
    if (tableMetaRef.current[tableKey] !== undefined) return tableMetaRef.current[tableKey];
    let meta: { datasourceId?: string; schema?: string; tableName?: string } | null = null;
    if (joinKeyDatasourceIds.length > 0) {
      // tableKey 可能带 `${datasourceId}__` 前缀，搜索时剥掉
      let keyword = tableKey;
      for (const id of joinKeyDatasourceIds) {
        if (keyword.startsWith(`${id}__`)) { keyword = keyword.slice(id.length + 2); break; }
      }
      try {
        const res = await listDataSourceTablesPaged(joinKeyDatasourceIds, { keyword, page: 0, size: 100 });
        const tables: any[] = res?.tables || [];
        const qnOf = (t: any) => (t?.schema ? `${t.schema}.${t.tableName}` : t?.tableName);
        const hit = tables.find(t => t.tableKey === tableKey)
          || tables.find(t => qnOf(t) === tableKey)
          || tables.find(t => qnOf(t) === keyword)
          || tables.find(t => t.tableName === tableKey)
          || tables.find(t => t.tableName === keyword);
        if (hit) {
          meta = { datasourceId: hit.datasourceId, schema: hit.schema, tableName: hit.tableName };
        }
      } catch {
        // 表元信息解析失败时退回映射已知列
      }
    }
    tableMetaRef.current[tableKey] = meta;
    return meta;
  }, [joinKeyDatasourceIds]);

  /** 加载某张表的列选项（真实 schema 优先，映射已知列兜底） */
  const loadTableColumns = useCallback(async (tableKey: string) => {
    const key = (tableKey || '').trim();
    if (!key) return;
    if (tableColumnsRef.current[key] || tableColumnsLoadingRef.current.has(key)) return;
    tableColumnsLoadingRef.current.add(key);
    setTableColumnsLoading(prev => ({ ...prev, [key]: true }));
    let options: TableColumnOption[] = [];
    try {
      const meta = await resolveTableMeta(key);
      if (meta?.datasourceId && meta.tableName) {
        const schema = await getTableSchema(meta.datasourceId, meta.tableName, meta.schema);
        const pkSet = new Set<string>(Array.isArray(schema?.primaryKey) ? schema.primaryKey : []);
        options = (schema?.columns || []).map((c: any) => ({
          value: c.name,
          label: c.name,
          type: c.type,
          comment: c.comment,
          primaryKey: pkSet.has(c.name),
        }));
      }
    } catch {
      // schema 拉取失败（数据源不可达等）时用映射已知列兜底
    }
    const known = mappedColumnsByTable[key] || [];
    for (const opt of known) {
      if (!options.some(o => o.value === opt.value)) options.push(opt);
    }
    tableColumnsRef.current[key] = options;
    setTableColumns(prev => ({ ...prev, [key]: options }));
    tableColumnsLoadingRef.current.delete(key);
    setTableColumnsLoading(prev => {
      const next = { ...prev };
      delete next[key];
      return next;
    });
  }, [resolveTableMeta, mappedColumnsByTable]);

  /** 表下拉：本类的表排最前，其余表仍可选（兼容手工配置非映射表） */
  const tableOptionsForClass = useCallback((className: string, exclude?: string) => {
    const classTables = (tablesByClass[className] || []).filter(Boolean);
    const ordered = [...classTables, ...joinKeyTableOptions.filter(t => !classTables.includes(t))];
    return ordered.filter(t => t && t !== exclude).map(t => ({ value: t, label: t }));
  }, [tablesByClass, joinKeyTableOptions]);
  const joinKeyTableSelectOptions = useMemo(
    () => tableOptionsForClass(joinKeyDraft.className),
    [tableOptionsForClass, joinKeyDraft.className],
  );

  /** 列下拉值为数组（支持复合键多选），落库仍是逗号分隔字符串 */
  const columnSelectValue = (v: string): string[] => strToCols(v);
  const onColumnSelectChange = (vals: string[], update: (v: string) => void) => {
    update(colsToStr(vals.map(x => x.trim()).filter(Boolean)));
  };

  const updateDraftExtension = (index: number, patch: Partial<JoinKeyDraftExtension>) => {
    setJoinKeyDraft(prev => ({
      ...prev,
      extensions: prev.extensions.map((ext, i) => i === index ? { ...ext, ...patch } : ext),
    }));
  };

  const addDraftExtension = () => {
    setJoinKeyDraft(prev => ({ ...prev, extensions: [...prev.extensions, { tableName: '', joinKeyColumn: '' }] }));
  };

  const removeDraftExtension = (index: number) => {
    setJoinKeyDraft(prev => ({
      ...prev,
      extensions: prev.extensions.length > 1
        ? prev.extensions.filter((_, i) => i !== index)
        : [{ tableName: '', joinKeyColumn: '' }],
    }));
  };

  /** 选择类名：带出该类已配置的主表/主键列，并预加载主表列 */
  const handleDraftClassChange = (value: string) => {
    const cls = (value || '').trim();
    // 输入过程中的半成品类名不重置已选的主表/扩展表，避免边搜索边丢配置
    if (cls && !joinKeyClassOptions.includes(cls)) {
      setJoinKeyDraft(prev => ({ ...prev, className: value }));
      return;
    }
    setJoinKeyDraft(prev => {
      if (prev.className === cls) return { ...prev, className: value };
      const group = joinKeyGroups.find(g => g.className === cls);
      return {
        className: value,
        mainTable: group?.mainTable || mainTableByClass[cls] || '',
        mainKeyColumn: group?.mainKeyColumn || '',
        extensions: [{ tableName: '', joinKeyColumn: '' }],
      };
    });
    const group = joinKeyGroups.find(g => g.className === cls);
    const mainTable = group?.mainTable || mainTableByClass[cls] || '';
    if (mainTable) void loadTableColumns(mainTable);
  };

  // 新增关联键弹窗
  const openAddJoinKey = () => {
    setJoinKeyDraft(emptyJoinKeyDraft());
    setJoinKeyModalOpen(true);
  };

  const confirmAddJoinKey = async () => {
    const cls = (joinKeyDraft.className || '').trim();
    const mainTable = (joinKeyDraft.mainTable || '').trim();
    const mainKey = colsToStr(strToCols(joinKeyDraft.mainKeyColumn));
    const extensions = joinKeyDraft.extensions
      .map(ext => ({
        tableName: (ext.tableName || '').trim(),
        joinKeyColumn: colsToStr(strToCols(ext.joinKeyColumn)),
      }))
      .filter(ext => ext.tableName);
    if (!cls) {
      message.warning('请选择类名');
      return;
    }
    if (extensions.some(ext => ext.tableName === mainTable)) {
      message.warning('扩展表不能与主表相同');
      return;
    }
    if (new Set(extensions.map(ext => ext.tableName)).size !== extensions.length) {
      message.warning('扩展表不能重复');
      return;
    }
    if (extensions.some(ext => !ext.joinKeyColumn)) {
      message.warning('请为每张扩展表选择与主表键对齐的键列');
      return;
    }
    if (extensions.length > 0 && !mainTable) {
      message.warning('配置扩展表前请先选择主表');
      return;
    }
    if (!mainTable && !mainKey) {
      message.warning('请配置主表或至少一张扩展表');
      return;
    }

    const prev = joinKeysRef.current;
    const oldMain = mainTableByClass[cls];
    const effectiveMain = mainTable || oldMain || '';
    // 弹窗内指定的扩展表条目先移除，后面按弹窗内容重建（其余扩展表保持不动）
    let next = prev.filter(jk => !(jk.className === cls && extensions.some(ext => ext.tableName === jk.tableName)));
    // 主表变更：新主表由扩展表升为主表；旧主表降级为扩展表，沿用原主键列作为对齐列
    if (mainTable && oldMain && oldMain !== mainTable) {
      const prevMainKey = (prev.find(jk => jk.className === cls && (jk.mainKeyColumn || '').trim())?.mainKeyColumn || '').trim();
      next = next.filter(jk => !(jk.className === cls && jk.tableName === mainTable));
      if (!extensions.some(ext => ext.tableName === oldMain)
        && !next.some(jk => jk.className === cls && jk.tableName === oldMain)) {
        next.push({ className: cls, tableName: oldMain, joinKeyColumn: prevMainKey || mainKey, mainKeyColumn: mainKey, mainTable });
        removedJoinKeysRef.current.delete(`${cls}\u0000${oldMain}`);
      }
    } else if (mainTable) {
      // 已选主表不应再作为扩展表残留
      next = next.filter(jk => !(jk.className === cls && jk.tableName === mainTable));
    }
    // 该类既有条目的主表/主键列统一刷新
    next = next.map(jk => (jk.className === cls
      ? { ...jk, mainTable: effectiveMain, mainKeyColumn: mainKey }
      : jk));
    // 写入弹窗内配置的扩展表
    for (const ext of extensions) {
      next.push({
        className: cls,
        tableName: ext.tableName,
        joinKeyColumn: ext.joinKeyColumn,
        mainKeyColumn: mainKey,
        mainTable: effectiveMain,
      });
      removedJoinKeysRef.current.delete(`${cls}\u0000${ext.tableName}`); // 重新启用已删条目
    }
    // 只配置了主表（没有扩展表）时保留一条类级配置
    if (!next.some(jk => jk.className === cls)) {
      next.push({ className: cls, tableName: '', joinKeyColumn: '', mainKeyColumn: mainKey, mainTable: effectiveMain });
    }
    setJoinKeys(next);
    joinKeysRef.current = next;
    setJoinKeyModalOpen(false);
    await saveJoinKeys(next);
  };

  // 数据属性映射的在线搜索过滤（大小写不敏感，命中任一文本字段即保留）
  const dataFiltered = useMemo(() => {
    const kw = dataSearch.trim().toLowerCase();
    if (!kw) return dataMappings;
    return dataMappings.filter((row) => {
      const fields: (string | undefined)[] = [
        row.className, row.classIri, row.propertyIri, row.propertyLabel,
        row.column, row.columnType, row.columnComment, row.dataType,
        row.transformRule, row.reason, row.tableName,
      ];
      return fields.some(v => typeof v === 'string' && v.toLowerCase().includes(kw));
    });
  }, [dataMappings, dataSearch]);

  // 对象属性映射的在线搜索过滤（大小写不敏感，命中任一文本字段即保留）
  const objFiltered = useMemo(() => {
    const kw = objSearch.trim().toLowerCase();
    if (!kw) return objMappings;
    return objMappings.filter((row) => {
      const fields: (string | undefined)[] = [
        row.className, row.classIri, row.sourceTableName, row.sourceMatchedColumn,
        row.objectPropertyIri, row.objectPropertyLabel, row.targetClassIri,
        row.targetClassLabel, row.targetTableName, row.targetMatchedColumn,
        row.matchedColumn, row.reason,
        (row.sourceMatchedColumns || []).join(','),
        (row.targetMatchedColumns || []).join(','),
      ];
      return fields.some(v => typeof v === 'string' && v.toLowerCase().includes(kw));
    });
  }, [objMappings, objSearch]);

  // 从洞察报告反推每个映射行（_key）的最高问题级别，用于表格行底色高亮
  const dataIssueSeverity = useMemo(() => {
    const m: Record<string, MappingIssue['severity']> = {};
    if (!insightReport) return m;
    for (const issue of insightReport.issues) {
      for (const ref of issue.refs || []) {
        // 后端对「属性未映射」类问题没有定位目标，refs 中会保留 null 占位；跳过
        if (!ref || ref.table !== 'data') continue;
        if (ref.index == null) continue;
        const row = dataMappings[ref.index];
        if (!row) continue;
        const key = (row as any)._key as string;
        const cur = m[key];
        if (!cur || SEVERITY_RANK[issue.severity] < SEVERITY_RANK[cur]) m[key] = issue.severity;
      }
    }
    return m;
  }, [insightReport, dataMappings]);

  const objIssueSeverity = useMemo(() => {
    const m: Record<string, MappingIssue['severity']> = {};
    if (!insightReport) return m;
    for (const issue of insightReport.issues) {
      for (const ref of issue.refs || []) {
        if (!ref || ref.table !== 'object') continue;
        if (ref.index == null) continue;
        const row = objMappings[ref.index];
        if (!row) continue;
        const key = (row as any)._key as string;
        const cur = m[key];
        if (!cur || SEVERITY_RANK[issue.severity] < SEVERITY_RANK[cur]) m[key] = issue.severity;
      }
    }
    return m;
  }, [insightReport, objMappings]);

  // 点击报告条目：切到 table 视图、跳转到目标行所在页并高亮对应行；
  // 跨表关联键类问题则滚动到对应「跨表关联键」卡片并短暂高亮
  const handleLocate = useCallback((ref: MappingIssueRef) => {
    if (!ref || !ref.table) return;
    if (ref.table === 'data_join_key') {
      setFlashCard(ref.table);
      return;
    }
    if (ref.table === 'data') {
      setDataViewMode('table');
      setDataSearch(''); // 清除搜索，保证按全量列表定位的行号一致
      const row = dataMappings[ref.index ?? -1];
      if (row) {
        setDataPage(prev => ({ ...prev, current: Math.floor((ref.index ?? 0) / prev.pageSize) + 1 }));
        setFlashKey({ table: 'data', key: (row as any)._key });
      }
    } else {
      setObjViewMode('table');
      setObjSearch(''); // 清除搜索，保证按全量列表定位的行号一致
      const row = objMappings[ref.index ?? -1];
      if (row) {
        setObjPage(prev => ({ ...prev, current: Math.floor((ref.index ?? 0) / prev.pageSize) + 1 }));
        setFlashKey({ table: 'object', key: (row as any)._key });
      }
    }
  }, [dataMappings, objMappings]);

  // 点击定位后：待表格切到 table 视图后滚动到对应容器
  useEffect(() => {
    if (!flashKey) return;
    const el = flashKey.table === 'data' ? dataTableRef.current : objTableRef.current;
    if (!el) return;
    el.scrollIntoView({ behavior: 'smooth', block: 'center' });
  }, [flashKey, dataViewMode, objViewMode]);

  // 短暂高亮后自动清除
  useEffect(() => {
    if (!flashKey) return;
    const t = setTimeout(() => setFlashKey(null), 2500);
    return () => clearTimeout(t);
  }, [flashKey]);

  // 点击定位到「跨表关联键」卡片后：滚动到对应卡片并短暂高亮（高亮样式由卡片容器按 flashCard 渲染）
  useEffect(() => {
    if (!flashCard) return;
    const el = dataJoinKeyCardRef.current;
    if (!el) return;
    el.scrollIntoView({ behavior: 'smooth', block: 'center' });
    const t = setTimeout(() => setFlashCard(null), 2500);
    return () => clearTimeout(t);
  }, [flashCard]);

  // 删除/减少行或搜索过滤后，若当前页超出总页数则回夹到最后一页（受控分页需自行处理越界）
  useEffect(() => {
    const maxPage = Math.max(1, Math.ceil(dataFiltered.length / dataPage.pageSize));
    if (dataPage.current > maxPage) setDataPage(prev => ({ ...prev, current: maxPage }));
  }, [dataFiltered.length, dataPage.pageSize, dataPage.current]);

  useEffect(() => {
    const maxPage = Math.max(1, Math.ceil(objFiltered.length / objPage.pageSize));
    if (objPage.current > maxPage) setObjPage(prev => ({ ...prev, current: maxPage }));
  }, [objFiltered.length, objPage.pageSize, objPage.current]);

  const dataColumns = [
    { title: '类名', dataIndex: 'className', key: 'className', width: 140, render: (v: string) => <Text strong>{v}</Text> },
    { title: '数据属性IRI', dataIndex: 'propertyIri', key: 'propertyIri', width: 100, ellipsis: true,
      render: (v: string) => <Text code style={{ fontSize: 11 }}>{v?.split('#').pop() || v}</Text> },
    { title: '数据类型', dataIndex: 'dataType', key: 'dataType', width: 110 },
    { title: '属性标签', dataIndex: 'propertyLabel', key: 'propertyLabel', width: 120 },
    { title: '匹配表', dataIndex: 'tableName', key: 'matchTable', width: 140,
      render: (v: string) => v ? <Text>{v}</Text> : <Text type="secondary">—</Text> },
    { title: '匹配列', dataIndex: 'column', key: 'column', width: 140,
      render: (v: string, record: DataPropertyMapping) => v || <Text type="secondary">无匹配</Text> },
    { title: '列类型', dataIndex: 'columnType', key: 'columnType', width: 80 },
    {
      title: '多值',
      dataIndex: 'isMultiValued',
      width: 120,
      render: (_: any, record: DataPropertyMapping) => {
        if (!asMultiValued(record.isMultiValued)) return <Tag color="default">单值</Tag>;
        const sepLabel = record.valueSeparator === 'json_array' ? 'JSON数组'
          : record.valueSeparator === 'semicolon' ? '分号分隔'
          : record.valueSeparator === 'comma' ? '逗号分隔'
          : record.valueSeparator === 'pipe' ? '竖线分隔'
          : record.valueSeparator === 'custom' ? `自定义: ${record.customSeparator || ''}`
          : '多值';
        return <Tag color={record.collectionType === 'rdf_list' ? 'purple' : 'blue'}>{sepLabel}</Tag>;
      },
    },
    { title: '转换规则', dataIndex: 'transformRule', key: 'transformRule', width: 100 },
    { title: '置信度', dataIndex: 'confidence', key: 'confidence', width: 90, render: (v: number) => getConfidenceTag(v) },
    {
      title: '操作', key: 'action', width: 100,
      render: (_: any, record: DataPropertyMapping) => (
        <Space size={0}>
          <Button type="link" size="small" icon={<EditOutlined />}
            onClick={() => {
              editingDataOrigRef.current = (record as any)._key;
              setEditingDataRow({ ...record });
            }} />
          <Popconfirm
            title="确定删除该数据属性映射？"
            onConfirm={() => handleDeleteDataMapping((record as any)._key)}
            okText="确定" cancelText="取消"
          >
            <Button type="link" size="small" danger icon={<DeleteOutlined />} />
          </Popconfirm>
        </Space>
      ),
    },
  ];

  const objColumns = [
    { title: '源类', dataIndex: 'className', key: 'className', width: 100, render: (v: string) => <Text strong>{v}</Text> },
    { title: '源类匹配表', dataIndex: 'sourceTableName', key: 'sourceTableName', width: 110,
      render: (v: string) => v ? <Text>{v}</Text> : <Text type="secondary">—</Text> },
    { title: '源表关联列', dataIndex: 'sourceMatchedColumn', key: 'sourceMatchedColumn', width: 130,
      render: (_: any, record: ObjectPropertyMappingItem) => {
        const cols = srcColsOf(record);
        return cols.length > 0 ? <Text code style={{ fontSize: 11 }}>{cols.join(', ')}</Text> : <Text type="secondary">无匹配</Text>;
      } },
    { title: '对象属性IRI', dataIndex: 'objectPropertyIri', key: 'objectPropertyIri', width: 80, ellipsis: true,
      render: (v: string) => <Text code style={{ fontSize: 11 }}>{v?.split('#').pop() || v}</Text> },
    { title: '对象属性标签', dataIndex: 'objectPropertyLabel', key: 'objectPropertyLabel', width: 100 },
    { title: '目标类', dataIndex: 'targetClassLabel', key: 'targetClassLabel', width: 100 },
    { title: '目标类匹配表', dataIndex: 'targetTableName', key: 'targetTableName', width: 110,
      render: (v: string) => v ? <Text>{v}</Text> : <Text type="secondary">—</Text> },
    { title: '目标表关联列', dataIndex: 'targetMatchedColumn', key: 'targetMatchedColumn', width: 130,
      render: (_: any, record: ObjectPropertyMappingItem) => {
        const cols = tgtColsOf(record);
        return cols.length > 0 ? <Text code style={{ fontSize: 11 }}>{cols.join(', ')}</Text> : <Text type="secondary">—</Text>;
      } },
    { title: '置信度', dataIndex: 'confidence', key: 'confidence', width: 80, render: (v: number) => getConfidenceTag(v) },
    {
      title: '操作', key: 'action', width: 130,
      render: (_: any, record: ObjectPropertyMappingItem) => (
        <Space size={0}>
          <Button type="link" size="small" icon={<EditOutlined />}
            onClick={() => {
              editingObjOrigRef.current = (record as any)._key;
              setEditingObjRow({ ...record });
            }} />
          <Popconfirm
            title="确定清除该对象属性的关联键（源/目标关联列）？映射记录本身保留。"
            onConfirm={() => handleClearObjJoinKey((record as any)._key)}
            okText="确定" cancelText="取消"
          >
            <Button type="link" size="small" icon={<ClearOutlined />} title="清除关联键" />
          </Popconfirm>
          <Popconfirm
            title="确定删除该对象属性映射？"
            onConfirm={() => handleDeleteObjMapping((record as any)._key)}
            okText="确定" cancelText="取消"
          >
            <Button type="link" size="small" danger icon={<DeleteOutlined />} />
          </Popconfirm>
        </Space>
      ),
    },
  ];

  if (normalizePipelineMode(task?.mode) === 'ttl_only') {
    return (
      <Spin spinning={loading}>
        <Alert
          message="仅TTL模式 — 跳过AI映射配置"
          description="当前流水线使用仅TTL模式，无需进行AI映射配置。原始TTL文件直接用于后续加载。"
          type="info" showIcon style={{ marginBottom: 16 }}
        />
        <div style={{ marginTop: 24, display: 'flex', justifyContent: 'space-between' }}>
          <Button icon={<ArrowLeftOutlined />} onClick={onPrev}>上一步</Button>
          <Button type="primary" icon={<ArrowRightOutlined />} onClick={onNext}>下一步</Button>
        </div>
      </Spin>
    );
  }

  return (
    <Spin spinning={loading}>
      <Alert
        message="第二步：AI映射配置"
        description="选择AI模型并编辑系统提示词，AI将自动匹配本体类属性与数据库表列。生成后可手动编辑修正。"
        type="info" showIcon style={{ marginBottom: 16 }}
      />

      {/* 模型选择 & 提示词编辑 */}
      <Card title="映射配置" size="small" style={{ marginBottom: 16 }}>
        {/* AI模型选择 */}
        <div style={{ marginBottom: 16 }}>
          <Text strong>选择AI映射模型</Text>
          <Select
            style={{ width: '100%', marginTop: 4 }}
            placeholder="选择用于映射的AI模型"
            value={selectedModelKey || undefined}
            onChange={setSelectedModelKey}
            disabled={mapping}
            showSearch
            optionFilterProp="label"
            options={providers.flatMap(p =>
              (p.models || []).filter(m => !isEmbeddingModel(m)).map(m => ({
                value: `${p.id}::${m.modelId}`,
                label: `${m.name || m.modelId} · ${p.name}`,
              })),
            )}
          />
        </div>

        {/* 系统提示词 */}
        <div style={{ marginBottom: 16 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
            <Text strong>系统提示词 (System Prompt)</Text>
            <Button size="small" icon={<ReloadOutlined />}
              onClick={async () => {
                try {
                  const p = await getDefaultSystemPrompt(taskId);
                  if (p?.defaultSystemPrompt) setSystemPrompt(p.defaultSystemPrompt);
                } catch { /* ignore */ }
              }}>
              重置默认
            </Button>
          </div>
          <TextArea
            value={systemPrompt}
            onChange={e => setSystemPrompt(e.target.value)}
            rows={16}
            disabled={mapping}
            style={{ fontFamily: 'Consolas, Monaco, "Courier New", monospace', fontSize: 12 }}
          />
          <Text type="secondary" style={{ fontSize: 11, marginTop: 4, display: 'block' }}>
            占位符说明：{'  '}
            <Text code style={{ fontSize: 10 }}>{'{ontology_definition}'}</Text> = 本体定义 · {'  '}
            <Text code style={{ fontSize: 10 }}>{'{schema_definition}'}</Text> = 数据库表结构 · {'  '}
            <Text code style={{ fontSize: 10 }}>{'{user_class_table_mapping}'}</Text> = 类-表映射 · {'  '}
            <Text code style={{ fontSize: 10 }}>{'{base_uri}'}</Text> = 基础URI
          </Text>
        </div>

        {/* 执行按钮 */}
        <div style={{ marginBottom: streaming ? 12 : 0, display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
          <Button
            type="primary"
            size="large"
            icon={<ThunderboltOutlined />}
            onClick={handleGenerateMapping}
            loading={mapping && !streaming}
            disabled={!selectedModelKey || streaming}
          >
            {streaming ? 'AI映射中...' : mapping ? '准备中...' : '开始AI映射'}
          </Button>
          {streaming && (
            <Button
              danger
              icon={<CloseCircleOutlined />}
              onClick={() => {
                sseRef.current?.close();
                setStreaming(false);
                setMapping(false);
              }}
            >
              停止
            </Button>
          )}
          {mappingGenerated && !streaming && (
            <Button
              icon={<ReloadOutlined />}
              onClick={handleGenerateMapping}
              disabled={!selectedModelKey}
            >
              重新生成
            </Button>
          )}
          {mappingGenerated && !streaming && (
            <Button
              icon={<DownloadOutlined />}
              onClick={handleExportMapping}
            >
              导出映射
            </Button>
          )}
          {!streaming && (
            <>
              <Checkbox
                checked={strictRuleBodyCheck}
                onChange={(e) => setStrictRuleBodyCheck(e.target.checked)}
                title="勾选后，导入映射若缺少 SWRL 规则 body 依赖的 (类,数据属性)，将直接拒绝导入"
              >
                严格校验
              </Checkbox>
              <Button
                icon={<UploadOutlined />}
                onClick={() => fileInputRef.current?.click()}
              >
                导入映射
              </Button>
              <input
                ref={fileInputRef}
                type="file"
                accept=".xlsx,.xls"
                style={{ display: 'none' }}
                onChange={handleImportMapping}
              />
            </>
          )}
        </div>

        {/* 流式输出区域 */}
        {(streamOutput || streaming) && (
          <div
            ref={streamBoxRef}
            style={{
              border: '1px solid #d9d9d9',
              borderRadius: 6,
              padding: 12,
              background: '#1a1a2e',
              color: '#e0e0e0',
              fontFamily: 'Consolas, Monaco, "Courier New", monospace',
              fontSize: 13,
              lineHeight: 1.6,
              maxHeight: 400,
              overflowY: 'auto',
              whiteSpace: 'pre-wrap',
              wordBreak: 'break-all',
            }}
          >
            {streamOutput}
            {streaming && <span style={{ color: '#888' }}>▌</span>}
          </div>
        )}
      </Card>

      {/* 映射结果 */}
      {mappingGenerated && (
        <>
          {/* 数据属性映射 */}
          <Card
            title={`数据属性映射 (${dataSearch.trim() ? `${dataFiltered.length}/${dataMappings.length}` : dataMappings.length})`}
            size="small"
            style={{ marginBottom: 16 }}
            extra={
              <Space>
                <Input.Search
                  allowClear
                  size="small"
                  placeholder="搜索数据属性映射"
                  value={dataSearch}
                  onChange={(e) => {
                    setDataSearch(e.target.value);
                    setDataPage(prev => ({ ...prev, current: 1 }));
                  }}
                  style={{ width: 220 }}
                />
                {selectedDataRowKeys.length > 0 && (
                  <Popconfirm
                    title={`确定删除选中的 ${selectedDataRowKeys.length} 条数据属性映射？`}
                    onConfirm={handleBatchDeleteData}
                    okText="确定" cancelText="取消"
                  >
                    <Button size="small" danger icon={<DeleteOutlined />}>
                      删除选中 ({selectedDataRowKeys.length})
                    </Button>
                  </Popconfirm>
                )}
                <Button size="small" icon={<PlusOutlined />} onClick={handleAddDataMapping}>新增</Button>
                <Segmented
                  size="small"
                  value={dataViewMode}
                  onChange={(val) => setDataViewMode(val as 'table' | 'visual')}
                  options={[
                    { label: '表格', value: 'table' },
                    { label: '可视化', value: 'visual' },
                  ]}
                />
              </Space>
            }
          >
            {dataViewMode === 'table' ? (
              <div ref={dataTableRef}>
                <Table
                  columns={dataColumns}
                  dataSource={dataFiltered}
                  rowKey="_key"
                  rowSelection={{
                    selectedRowKeys: selectedDataRowKeys,
                    onChange: (keys) => setSelectedDataRowKeys(keys),
                  }}
                  pagination={{
                    current: dataPage.current,
                    pageSize: dataPage.pageSize,
                    showSizeChanger: true,
                    showTotal: t => `共 ${t} 条`,
                    onChange: (current, pageSize) => setDataPage({ current, pageSize }),
                  }}
                  size="small"
                  scroll={{ x: 1450 }}
                  locale={{ emptyText: <Empty description="暂无数据属性映射" /> }}
                  onRow={(record) => {
                    const key = (record as any)._key as string;
                    const isFlash = flashKey?.table === 'data' && flashKey.key === key;
                    const sev = dataIssueSeverity[key];
                    const bg = isFlash ? FLASH_BG : (sev ? SEVERITY_BG[sev] : undefined);
                    return bg ? { style: { background: bg } } : {};
                  }}
                />
              </div>
            ) : (
              <Step2DataMappingFlowView
                dataMappings={dataFiltered}
                classTableMap={mainTableByClass}
              />
            )}
          </Card>

          {/* 数据属性：跨表关联键（同一类数据属性跨多张表时） */}
          <div ref={dataJoinKeyCardRef} style={flashCard === 'data_join_key' ? { outline: '2px solid #faad14', outlineOffset: 4, borderRadius: 8 } : undefined}>
            <Card
              title={`数据属性：跨表关联键 (${joinKeyGroups.length} 个类跨多张表)`}
              size="small"
              style={{ marginBottom: 16 }}
              extra={
                <Space>
                  <Button
                    size="small"
                    type="primary"
                    icon={<SaveOutlined />}
                    loading={joinKeySaving}
                    onClick={() => saveJoinKeys()}
                  >
                    保存关联键
                  </Button>
                  <Button size="small" icon={<PlusOutlined />} onClick={openAddJoinKey}>新增</Button>
                </Space>
              }
            >
              <Alert
                type="warning"
                showIcon
                style={{ marginBottom: 12 }}
                message="同一类的数据属性来自多张表时，若这些表没有共同主键，实例化会按行序错误合并。请为每张扩展表指定与主表键对齐的列，填完后点击「保存关联键」。"
              />
              {joinKeyGroups.length === 0 ? (
                <Empty description="暂无跨表关联键，可点右上角「新增」手工添加" image={Empty.PRESENTED_IMAGE_SIMPLE} />
              ) : joinKeyGroups.map(g => (
                <div key={g.className} style={{ marginBottom: 16, padding: 12, border: '1px solid #f0f0f0', borderRadius: 6 }}>
                  <Space direction="vertical" size="small" style={{ width: '100%' }}>
                    <Space wrap>
                      <Text strong>类：{g.className}</Text>
                      <Text type="secondary">主表</Text>
                      <Select
                        size="small"
                        showSearch
                        optionFilterProp="label"
                        style={{ width: 220 }}
                        value={g.mainTable || undefined}
                        placeholder="选择主表（可搜索）"
                        onChange={(v: string) => {
                          setMainTable(g.className, v);
                          void loadTableColumns(v);
                        }}
                        options={tableOptionsForClass(g.className)}
                      />
                      <Text type="secondary">主表键列</Text>
                      <Select
                        size="small"
                        showSearch
                        optionFilterProp="label"
                        mode="tags"
                        tokenSeparators={[',', '，']}
                        style={{ width: 220 }}
                        value={strToCols(g.mainKeyColumn)}
                        placeholder="留空用主表主键"
                        disabled={!g.mainTable}
                        options={tableColumns[g.mainTable] || []}
                        loading={!!tableColumnsLoading[g.mainTable]}
                        optionRender={renderColumnOption}
                        onOpenChange={(open) => { if (open) void loadTableColumns(g.mainTable); }}
                        onChange={(vals: string[]) => updateMainKey(g.className, colsToStr(vals))}
                        notFoundContent={<Text type="secondary" style={{ fontSize: 12 }}>未找到列，可直接输入列名后回车</Text>}
                      />
                    </Space>
                    {g.extensions.map(ext => (
                      <Space wrap key={ext.tableName}>
                        <Text type="secondary">扩展表</Text>
                        <Select
                          size="small"
                          showSearch
                          optionFilterProp="label"
                          style={{ width: 220 }}
                          value={ext.tableName || undefined}
                          placeholder="选择扩展表（可搜索）"
                          options={tableOptionsForClass(g.className, g.mainTable)}
                          onChange={(v: string) => updateExtensionTable(g.className, ext.tableName, v)}
                        />
                        <Text>键列</Text>
                        <Select
                          size="small"
                          showSearch
                          optionFilterProp="label"
                          mode="tags"
                          tokenSeparators={[',', '，']}
                          style={{ width: 220 }}
                          value={strToCols(ext.joinKeyColumn)}
                          placeholder="与主表键对齐的列"
                          disabled={!ext.tableName}
                          options={tableColumns[ext.tableName] || []}
                          loading={!!tableColumnsLoading[ext.tableName]}
                          optionRender={renderColumnOption}
                          onOpenChange={(open) => { if (open) void loadTableColumns(ext.tableName); }}
                          onChange={(vals: string[]) => updateJoinKey(g.className, ext.tableName, colsToStr(vals))}
                          notFoundContent={<Text type="secondary" style={{ fontSize: 12 }}>未找到列，可直接输入列名后回车</Text>}
                        />
                        <Popconfirm
                          title="确定删除该扩展表的关联键？"
                          onConfirm={() => deleteJoinKey(g.className, ext.tableName)}
                          okText="确定" cancelText="取消"
                        >
                          <Button size="small" type="text" danger icon={<DeleteOutlined />} />
                        </Popconfirm>
                      </Space>
                    ))}
                  </Space>
                </div>
              ))}
            </Card>
          </div>

          {/* 对象属性映射 */}
          <Card
            title={`对象属性映射 (${objSearch.trim() ? `${objFiltered.length}/${objMappings.length}` : objMappings.length})`}
            size="small"
            style={{ marginBottom: 16 }}
            extra={
              <Space>
                <Input.Search
                  allowClear
                  size="small"
                  placeholder="搜索对象属性映射"
                  value={objSearch}
                  onChange={(e) => {
                    setObjSearch(e.target.value);
                    setObjPage(prev => ({ ...prev, current: 1 }));
                  }}
                  style={{ width: 220 }}
                />
                {selectedObjRowKeys.length > 0 && (
                  <Popconfirm
                    title={`确定删除选中的 ${selectedObjRowKeys.length} 条对象属性映射？`}
                    onConfirm={handleBatchDeleteObj}
                    okText="确定" cancelText="取消"
                  >
                    <Button size="small" danger icon={<DeleteOutlined />}>
                      删除选中 ({selectedObjRowKeys.length})
                    </Button>
                  </Popconfirm>
                )}
                <Button size="small" icon={<PlusOutlined />} onClick={handleAddObjMapping}>新增</Button>
                <Segmented
                  size="small"
                  value={objViewMode}
                  onChange={(val) => setObjViewMode(val as 'table' | 'visual')}
                  options={[
                    { label: '表格', value: 'table' },
                    { label: '可视化', value: 'visual' },
                  ]}
                />
              </Space>
            }
          >
            {objViewMode === 'table' ? (
              <div ref={objTableRef}>
                <Table
                  columns={objColumns}
                  dataSource={objFiltered}
                  rowKey="_key"
                  rowSelection={{
                    selectedRowKeys: selectedObjRowKeys,
                    onChange: (keys) => setSelectedObjRowKeys(keys),
                  }}
                  pagination={{
                    current: objPage.current,
                    pageSize: objPage.pageSize,
                    showSizeChanger: true,
                    showTotal: t => `共 ${t} 条`,
                    onChange: (current, pageSize) => setObjPage({ current, pageSize }),
                  }}
                  size="small"
                  scroll={{ x: 1200 }}
                  locale={{ emptyText: <Empty description="暂无对象属性映射" /> }}
                  onRow={(record) => {
                    const key = (record as any)._key as string;
                    const isFlash = flashKey?.table === 'object' && flashKey.key === key;
                    const sev = objIssueSeverity[key];
                    const bg = isFlash ? FLASH_BG : (sev ? SEVERITY_BG[sev] : undefined);
                    return bg ? { style: { background: bg } } : {};
                  }}
                />
              </div>
            ) : (
              <Step2ObjMappingGraphView objMappings={objFiltered} />
            )}
          </Card>

        </>
      )}

      {/* 映射洞察分析报告（底部修复指引） */}
      {mappingGenerated && (
        <Step2MappingInsight
          report={insightReport}
          loading={insightLoading}
          onAnalyze={() => runInsight()}
          onLocate={handleLocate}
          onAutoFix={handleAutoFix}
          autoFixing={autoFixing}
        />
      )}

      <div style={{ marginTop: 24, display: 'flex', justifyContent: 'space-between' }}>
        <Button icon={<ArrowLeftOutlined />} onClick={onPrev}>上一步</Button>
        <Button
          type="primary"
          onClick={handleSaveAndNext}
          loading={saving}
          icon={<ArrowRightOutlined />}
          disabled={!mappingGenerated}
        >
          确认映射并下一步
        </Button>
      </div>

      {/* 编辑数据属性映射弹窗 */}
      <Modal
        title={editingDataRow && editingDataOrigRef.current ? '编辑数据属性映射' : '新增数据属性映射'}
        open={!!editingDataRow}
        onCancel={() => setEditingDataRow(null)}
        onOk={async () => {
          if (!editingDataRow) return;
          const origKey = editingDataOrigRef.current;
          if (origKey === null) {
            // 新增：直接追加
            const updated = [...dataMappings, editingDataRow];
            setDataMappings(updated);
            setEditingDataRow(null);
            await doSave(updated, objMappings);
            message.success('已新增');
          } else {
            // 编辑：使用 _key 定位原始行（避免 propertyIri+className 非唯一时误更新其他行）
            const updated = dataMappings.map((m) => (m as any)._key === origKey ? { ...m, ...editingDataRow } : m);
            setDataMappings(updated);
            setEditingDataRow(null);
            await doSave(updated, objMappings);
            message.success('已保存');
          }
        }}
        width={560}
      >
        {editingDataRow && (
          <Space direction="vertical" style={{ width: '100%' }}>
            <div>
              <Text strong>类名</Text>
              <Input value={editingDataRow.className}
                onChange={e => setEditingDataRow({ ...editingDataRow, className: e.target.value })} />
            </div>
            <div>
              <Text strong>数据属性IRI</Text>
              <Input value={editingDataRow.propertyIri}
                onChange={e => setEditingDataRow({ ...editingDataRow, propertyIri: e.target.value })} />
            </div>
            <div>
              <Text strong>属性标签</Text>
              <Input value={editingDataRow.propertyLabel}
                onChange={e => setEditingDataRow({ ...editingDataRow, propertyLabel: e.target.value })} />
            </div>
            <div>
              <Text strong>匹配表</Text>
              <Input value={editingDataRow.tableName || ''}
                onChange={e => setEditingDataRow({ ...editingDataRow, tableName: e.target.value })} />
            </div>
            <div>
              <Text strong>匹配列名</Text>
              <Input value={editingDataRow.column}
                onChange={e => setEditingDataRow({ ...editingDataRow, column: e.target.value })} />
            </div>
            <div>
              <Text strong>列类型</Text>
              <Input value={editingDataRow.columnType}
                onChange={e => setEditingDataRow({ ...editingDataRow, columnType: e.target.value })} />
            </div>
            <div>
              <Text strong>数据类型</Text>
              <Select value={editingDataRow.dataType} style={{ width: '100%' }}
                onChange={v => setEditingDataRow({ ...editingDataRow, dataType: v })}>
                {ALL_DATA_TYPES.map(t => (
                  <Select.Option key={t} value={t}>{t}</Select.Option>
                ))}
              </Select>
            </div>
            <div>
              <Text strong>转换规则</Text>
              <Input value={editingDataRow.transformRule}
                onChange={e => setEditingDataRow({ ...editingDataRow, transformRule: e.target.value })} />
            </div>
            <div>
              <Text strong>多值属性</Text>
              <Switch checked={asMultiValued(editingDataRow.isMultiValued)}
                onChange={v => setEditingDataRow({ ...editingDataRow, isMultiValued: v })} />
            </div>
            {asMultiValued(editingDataRow.isMultiValued) && (
              <>
                <div>
                  <Text strong>分隔方式</Text>
                  <Select value={editingDataRow.valueSeparator || 'comma'} style={{ width: '100%' }}
                    onChange={v => setEditingDataRow({ ...editingDataRow, valueSeparator: v })}>
                    <Select.Option value="comma">逗号</Select.Option>
                    <Select.Option value="semicolon">分号</Select.Option>
                    <Select.Option value="pipe">竖线</Select.Option>
                    <Select.Option value="json_array">JSON数组</Select.Option>
                    <Select.Option value="custom">自定义</Select.Option>
                  </Select>
                </div>
                {editingDataRow.valueSeparator === 'custom' && (
                  <div>
                    <Text strong>自定义分隔符</Text>
                    <Input value={editingDataRow.customSeparator || ''}
                      onChange={e => setEditingDataRow({ ...editingDataRow, customSeparator: e.target.value })} />
                  </div>
                )}
                <div>
                  <Text strong>RDF 表达方式</Text>
                  <Radio.Group value={editingDataRow.collectionType || 'multi'}
                    onChange={e => setEditingDataRow({ ...editingDataRow, collectionType: e.target.value })}>
                    <Radio.Button value="multi">多条三元组 (无序)</Radio.Button>
                    <Radio.Button value="rdf_list">rdf:List 链表 (有序)</Radio.Button>
                  </Radio.Group>
                </div>
              </>
            )}
            <div>
              <Text strong>置信度 (0-10)</Text>
              <InputNumber min={0} max={10} value={editingDataRow.confidence} style={{ width: '100%' }}
                onChange={v => setEditingDataRow({ ...editingDataRow, confidence: v || 0 })} />
            </div>
            <div>
              <Text strong>理由</Text>
              <Input.TextArea rows={2} value={editingDataRow.reason}
                onChange={e => setEditingDataRow({ ...editingDataRow, reason: e.target.value })} />
            </div>
          </Space>
        )}
      </Modal>

      {/* 编辑对象属性映射弹窗 */}
      <Modal
        title={editingObjRow && editingObjOrigRef.current ? '编辑对象属性映射' : '新增对象属性映射'}
        open={!!editingObjRow}
        onCancel={() => setEditingObjRow(null)}
        onOk={async () => {
          if (!editingObjRow) return;
          const origKey = editingObjOrigRef.current;
          if (origKey === null) {
            // 新增：直接追加
            const updated = [...objMappings, editingObjRow];
            setObjMappings(updated);
            setEditingObjRow(null);
            await doSave(dataMappings, updated);
            message.success('已新增');
          } else {
            // 编辑：使用 _key 定位原始行（避免 objectPropertyIri+className 非唯一时误更新其他行）
            const updated = objMappings.map((m) => (m as any)._key === origKey ? { ...m, ...editingObjRow } : m);
            setObjMappings(updated);
            setEditingObjRow(null);
            await doSave(dataMappings, updated);
            message.success('已保存');
          }
        }}
        width={600}
      >
        {editingObjRow && (
          <Space direction="vertical" style={{ width: '100%' }}>
            {/* 第1列：源类 */}
            <div>
              <Text strong>源类</Text>
              <Input value={editingObjRow.className}
                onChange={e => setEditingObjRow({ ...editingObjRow, className: e.target.value })} />
            </div>
            {/* 第2列：源类匹配表 */}
            <div>
              <Text strong>源类匹配表</Text>
              <Input value={editingObjRow.sourceTableName || ''}
                onChange={e => setEditingObjRow({ ...editingObjRow, sourceTableName: e.target.value })} />
            </div>
            {/* 源表关联列（单列或复合，逗号分隔） */}
            <div>
              <Text strong>源表关联列</Text>
              <Text type="secondary" style={{ fontSize: 11, display: 'block', marginBottom: 4 }}>
                单列填一列；目标表是复合主键时填复合外键列（逗号分隔，如 meter_no, day_no）。
              </Text>
              <Input value={colsToStr(srcColsOf(editingObjRow))}
                placeholder="如 company_id 或 meter_no, day_no"
                onChange={e => {
                  const cols = strToCols(e.target.value);
                  setEditingObjRow({
                    ...editingObjRow,
                    sourceMatchedColumns: cols,
                    sourceMatchedColumn: cols.length > 0 ? cols[0] : '',
                    matchedColumn: cols.length > 0 ? cols[0] : '',
                  });
                }} />
            </div>
            {/* 第4列：对象属性IRI */}
            <div>
              <Text strong>对象属性IRI</Text>
              <Input value={editingObjRow.objectPropertyIri}
                onChange={e => setEditingObjRow({ ...editingObjRow, objectPropertyIri: e.target.value })} />
            </div>
            {/* 第5列：对象属性标签 */}
            <div>
              <Text strong>对象属性标签</Text>
              <Input value={editingObjRow.objectPropertyLabel}
                onChange={e => setEditingObjRow({ ...editingObjRow, objectPropertyLabel: e.target.value })} />
            </div>
            {/* 第6列：目标类 */}
            <div>
              <Text strong>目标类标签</Text>
              <Input value={editingObjRow.targetClassLabel}
                onChange={e => setEditingObjRow({ ...editingObjRow, targetClassLabel: e.target.value })} />
            </div>
            <div>
              <Text strong>目标类IRI</Text>
              <Input value={editingObjRow.targetClassIri}
                onChange={e => setEditingObjRow({ ...editingObjRow, targetClassIri: e.target.value })} />
            </div>
            {/* 第7列：目标类匹配表 */}
            <div>
              <Text strong>目标类匹配表</Text>
              <Input value={editingObjRow.targetTableName || ''}
                onChange={e => setEditingObjRow({ ...editingObjRow, targetTableName: e.target.value })} />
            </div>
            {/* 目标表关联列（单列或复合，逗号分隔） */}
            <div>
              <Text strong>目标表关联列</Text>
              <Text type="secondary" style={{ fontSize: 11, display: 'block', marginBottom: 4 }}>
                单列填一列；目标表是复合主键时填完整联合主键（逗号分隔，与源顺序一致）。
              </Text>
              <Input value={colsToStr(tgtColsOf(editingObjRow))}
                placeholder="如 id 或 meter_no, day_no"
                onChange={e => {
                  const cols = strToCols(e.target.value);
                  setEditingObjRow({
                    ...editingObjRow,
                    targetMatchedColumns: cols,
                    targetMatchedColumn: cols.length > 0 ? cols[0] : '',
                  });
                }} />
            </div>
            {/* 置信度 */}
            <div>
              <Text strong>置信度 (0-10)</Text>
              <InputNumber min={0} max={10} value={editingObjRow.confidence} style={{ width: '100%' }}
                onChange={v => setEditingObjRow({ ...editingObjRow, confidence: v || 0 })} />
            </div>
            {/* 理由 */}
            <div>
              <Text strong>理由</Text>
              <Input.TextArea rows={2} value={editingObjRow.reason}
                onChange={e => setEditingObjRow({ ...editingObjRow, reason: e.target.value })} />
            </div>
          </Space>
        )}
      </Modal>

      {/* 新增跨表关联键弹窗 */}
      <Modal
        title="新增数据属性：跨表关联键"
        open={joinKeyModalOpen}
        onCancel={() => setJoinKeyModalOpen(false)}
        onOk={confirmAddJoinKey}
        okText="保存"
        cancelText="取消"
        width={820}
        destroyOnClose
      >
        <Space direction="vertical" size="middle" style={{ width: '100%' }}>
          <div>
            <Text strong>类名</Text>
            <AutoComplete
              style={{ width: '100%' }}
              value={joinKeyDraft.className}
              options={joinKeyClassOptions.map(c => ({ value: c }))}
              placeholder="选择或输入类名，如 业扩工单"
              filterOption={(input, option) =>
                String(option?.value ?? '').toLowerCase().includes(input.toLowerCase())}
              onChange={handleDraftClassChange}
            />
          </div>

          <div>
            <Text strong>主表与主表键列</Text>
            <div style={{ display: 'flex', gap: 8, marginTop: 6 }}>
              <Select
                showSearch
                optionFilterProp="label"
                style={{ flex: 1 }}
                value={joinKeyDraft.mainTable || undefined}
                placeholder="选择主表（可搜索）"
                options={joinKeyTableSelectOptions}
                onChange={(v: string) => {
                  setJoinKeyDraft(prev => ({ ...prev, mainTable: v }));
                  void loadTableColumns(v);
                }}
              />
              <Select
                showSearch
                optionFilterProp="label"
                mode="tags"
                tokenSeparators={[',', '，']}
                style={{ flex: 1 }}
                value={columnSelectValue(joinKeyDraft.mainKeyColumn)}
                placeholder="选择主表键列（留空用主表主键）"
                options={tableColumns[joinKeyDraft.mainTable] || []}
                loading={!!tableColumnsLoading[joinKeyDraft.mainTable]}
                optionRender={renderColumnOption}
                disabled={!joinKeyDraft.mainTable}
                onChange={(vals: string[]) => onColumnSelectChange(vals, v => setJoinKeyDraft(prev => ({ ...prev, mainKeyColumn: v })))}
                notFoundContent={<Text type="secondary" style={{ fontSize: 12 }}>未找到列，可直接输入列名后回车</Text>}
              />
            </div>
            <Text type="secondary" style={{ fontSize: 12 }}>复合键可多选；留空表示使用主表主键列。</Text>
          </div>

          <div>
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
              <Text strong>扩展表与扩展表键列</Text>
              <Button size="small" icon={<PlusOutlined />} onClick={addDraftExtension}>添加扩展表</Button>
            </div>
            <Text type="secondary" style={{ fontSize: 12 }}>
              扩展表键列 = 扩展表中与主表键对齐的列；复合键可多选，顺序需与主表键列一致。
            </Text>
            {joinKeyDraft.extensions.map((ext, idx) => (
              <div key={idx} style={{ display: 'flex', gap: 8, marginTop: 8 }}>
                <Select
                  showSearch
                  optionFilterProp="label"
                  style={{ flex: 1 }}
                  value={ext.tableName || undefined}
                  placeholder={`选择扩展表 ${idx + 1}（可搜索）`}
                  options={joinKeyTableSelectOptions.filter(o => o.value !== joinKeyDraft.mainTable)}
                  onChange={(v: string) => {
                    updateDraftExtension(idx, { tableName: v, joinKeyColumn: '' });
                    void loadTableColumns(v);
                  }}
                />
                <Select
                  showSearch
                  optionFilterProp="label"
                  mode="tags"
                  tokenSeparators={[',', '，']}
                  style={{ flex: 1 }}
                  value={columnSelectValue(ext.joinKeyColumn)}
                  placeholder="选择与主表键对齐的列"
                  options={tableColumns[ext.tableName] || []}
                  loading={!!tableColumnsLoading[ext.tableName]}
                  optionRender={renderColumnOption}
                  disabled={!ext.tableName}
                  onChange={(vals: string[]) => onColumnSelectChange(vals, v => updateDraftExtension(idx, { joinKeyColumn: v }))}
                  notFoundContent={<Text type="secondary" style={{ fontSize: 12 }}>未找到列，可直接输入列名后回车</Text>}
                />
                <Button
                  type="text"
                  danger
                  icon={<DeleteOutlined />}
                  onClick={() => removeDraftExtension(idx)}
                  disabled={joinKeyDraft.extensions.length <= 1}
                />
              </div>
            ))}
          </div>
        </Space>
      </Modal>
    </Spin>
  );
};

export default Step2ModelMapping;
