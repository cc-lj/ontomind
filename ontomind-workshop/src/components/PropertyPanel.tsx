import React from 'react';
import { Typography, Empty, Button, Tabs, Input, Select, Switch, Divider, InputNumber, Space, ColorPicker, Result, message } from 'antd';
import { DeleteOutlined, SettingOutlined, ThunderboltOutlined, BgColorsOutlined } from '@ant-design/icons';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import { useOntologyData } from '@workshop/hooks/useOntologyData';
import type { WorkshopWidget, WidgetConfigUnion } from '@workshop/types';
import EventConfigPanel from './EventConfigPanel';

const { Text } = Typography;

// ErrorBoundary 防止属性面板崩溃影响整个编辑器
class PropertyErrorBoundary extends React.Component<{ children: React.ReactNode }, { hasError: boolean; error: string }> {
  constructor(props: { children: React.ReactNode }) { super(props); this.state = { hasError: false, error: '' }; }
  static getDerivedStateFromError(error: Error) { return { hasError: true, error: error.message }; }
  render() { if (this.state.hasError) return <Result status="warning" title="配置面板出错" subTitle={this.state.error} />; return this.props.children; }
}

const PropertyPanel: React.FC = () => {
  const { state, dispatch, getWidget, deleteWidget } = useWorkshop();
  const widget = state.selectedWidgetId ? getWidget(state.selectedWidgetId) : null;

  if (!widget) {
    return (
      <div style={{ padding: 24, display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100%' }}>
        <Empty description="选择一个 Widget 以配置属性" image={Empty.PRESENTED_IMAGE_SIMPLE} />
      </div>
    );
  }

  const handleChangeTitle = (title: string) => {
    dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { title } });
  };

  const handleChangeConfig = (partial: Partial<WidgetConfigUnion>) => {
    dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { config: { ...widget.config, ...partial } as any } });
  };

  // 保存当前配置到 localStorage
  const saveToLocal = () => {
    if (!state.app) return;
    const STORAGE_KEY = 'ontomind_workshop_apps';
    try {
      const stored = localStorage.getItem(STORAGE_KEY);
      let apps = stored ? JSON.parse(stored) : [];
      if (!Array.isArray(apps)) apps = [];
      const idx = apps.findIndex((a: any) => a.id === state.app!.id);
      if (idx >= 0) {
        apps[idx] = { ...apps[idx], pages: state.app.pages, variables: state.app.variables, updatedAt: new Date().toISOString() };
      } else {
        apps.push(state.app);
      }
      localStorage.setItem(STORAGE_KEY, JSON.stringify(apps));
      message.success('配置已保存');
    } catch { message.error('保存失败'); }
  };

  const varOptions = (state.app?.variables || []).map(v => {
    const allWidgets = (state.app?.pages || []).flatMap(p => p.widgets);
    const producers = allWidgets.filter(w => w.outputVariables.includes(v.id) || (w.config as any).outputVariableId === v.id);
    const consumers = allWidgets.filter(w => w.inputVariables.includes(v.id) || (w.config as any).inputVariableId === v.id);
    const hasValue = state.variableValues[v.id] !== undefined && state.variableValues[v.id] !== null;
    const activeLabel = producers.length > 0 ? ` ← ${producers.map(w => w.title).join(',')}` : '';
    const consumerLabel = consumers.length > 0 ? ` → ${consumers.map(w => w.title).join(',')}` : '';
    return {
      label: `${v.name} [${v.type}]${activeLabel}${consumerLabel}${hasValue ? ' ●' : ''}`,
      value: v.id,
    };
  });

  // 快速创建变量：根据 widget 类型推断合适的变量类型，同时写入 widget.outputVariables 和 config 特定字段
  const createQuickVariable = (role: 'input' | 'output') => {
    const typeMap: Record<string, { input: string; output: string; inputConfigKey: string; outputConfigKey: string }> = {
      'object-table':    { input: 'object-set',       output: 'selected-object',    inputConfigKey: 'inputVariableId',  outputConfigKey: 'outputVariableId' },
      'object-detail':   { input: 'selected-object',  output: '',                   inputConfigKey: 'inputVariableId',  outputConfigKey: '' },
      'metric-card':     { input: 'aggregate',        output: '',                   inputConfigKey: 'inputVariableId',  outputConfigKey: '' },
      'chart':           { input: 'object-set',       output: '',                   inputConfigKey: 'inputVariableId',  outputConfigKey: '' },
      'filter-bar':      { input: 'object-set',       output: 'filtered-object-set',inputConfigKey: 'inputVariableId',  outputConfigKey: 'outputVariableId' },
      'button-group':    { input: '',                 output: '',                   inputConfigKey: 'contextVariableId',outputConfigKey: '' },
      'action-form':     { input: '',                 output: '',                   inputConfigKey: 'contextVariableId',outputConfigKey: '' },
      'string-selector': { input: 'object-set',       output: 'selected-object',    inputConfigKey: 'inputVariableId',  outputConfigKey: 'outputVariableId' },
      'text-input':      { input: '',                 output: 'string',             inputConfigKey: '',                 outputConfigKey: 'outputVariableId' },
      'number-input':    { input: '',                 output: 'number',             inputConfigKey: '',                 outputConfigKey: 'outputVariableId' },
      'switch-input':    { input: '',                 output: 'boolean',            inputConfigKey: '',                 outputConfigKey: 'outputVariableId' },
      'date-picker':     { input: '',                 output: 'date',               inputConfigKey: '',                 outputConfigKey: 'outputVariableId' },
      'enum-selector':   { input: '',                 output: 'string',             inputConfigKey: '',                 outputConfigKey: 'outputVariableId' },
      'pivot-table':     { input: 'object-set',       output: '',                   inputConfigKey: 'inputVariableId',  outputConfigKey: '' },
    };
    const mapped = typeMap[widget.type] || { input: 'object-set', output: 'object-set', inputConfigKey: 'inputVariableId', outputConfigKey: 'outputVariableId' };
    const varType = role === 'input' ? mapped.input : mapped.output;
    const configKey = role === 'input' ? mapped.inputConfigKey : mapped.outputConfigKey;
    if (!varType) return;

    const varId = `var_${Date.now()}`;
    // 根据变量类型构建合适的初始 config
    let varConfig: any = {};
    if (varType === 'object-set') {
      varConfig = { objectTypeId: (widget.config as any)._objectTypeId || '', filters: [] };
    } else if (varType === 'filtered-object-set') {
      varConfig = { sourceVariableId: '', filterWidgetId: widget.id, updateOnFilterChange: true };
    } else if (varType === 'aggregate') {
      varConfig = { sourceVariableId: '', function: 'count' };
    } else if (varType === 'selected-object') {
      varConfig = { sourceWidgetId: '', objectTypeId: (widget.config as any)._objectTypeId || '' };
    }
    const newVar: any = { id: varId, name: `${widget.title}_${role}`, type: varType, config: varConfig };
    dispatch({ type: 'ADD_VARIABLE', variable: newVar });

    // 同时写入 widget.outputVariables/inputVariables（通用绑定）和 config 特定字段（如 outputVariableId）
    const targetKey = role === 'input' ? 'inputVariables' : 'outputVariables';
    const current = role === 'input' ? widget.inputVariables : widget.outputVariables;
    const configPatch: any = configKey ? { [configKey]: varId } : {};
    dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: {
      [targetKey]: [...current, varId],
      config: { ...widget.config, ...configPatch },
    } as any });
  };

  return (
    <PropertyErrorBoundary>
    <div style={{ padding: 16, height: '100%', overflow: 'auto' }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
        <Text strong style={{ fontSize: 15 }}>{widget.title}</Text>
        <Button size="small" type="text" danger icon={<DeleteOutlined />} onClick={() => deleteWidget(widget.id)} />
      </div>

      <Tabs size="small" items={[
        {
          key: 'bindings', label: <span><SettingOutlined /> 数据绑定</span>,
          children: (
            <div>
              <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 8 }}>
                <Text strong style={{ fontSize: 12, color: '#999' }}>基本信息</Text>
                <Button size="small" type="primary" onClick={saveToLocal} style={{ fontSize: 11 }}>保存配置</Button>
              </div>
              <div style={{ marginTop: 8 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>Widget 标题</Text>
                <Input size="small" value={widget.title} onChange={e => handleChangeTitle(e.target.value)} style={{ marginTop: 4 }} />
              </div>

              <Divider style={{ margin: '12px 0' }} />
              <Text strong style={{ fontSize: 12, color: '#999' }}>变量绑定</Text>
              <div style={{ marginTop: 8 }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                  <Text type="secondary" style={{ fontSize: 12 }}>输入变量 (消费)</Text>
                  <Button size="small" type="link" style={{ fontSize: 11, padding: 0 }} onClick={() => createQuickVariable('input')}>+ 快速创建</Button>
                </div>
                <Select mode="multiple" size="small" placeholder="选择变量..." value={widget.inputVariables}
                  onChange={vals => dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { inputVariables: vals } })}
                  style={{ width: '100%', marginTop: 4 }} options={varOptions}
                  dropdownRender={menu => varOptions.length === 0
                    ? <div style={{ padding: 8 }}><Text type="secondary" style={{ fontSize: 12 }}>暂无变量，点击"快速创建"</Text></div>
                    : menu} />
                {widget.inputVariables.length > 0 && widget.inputVariables.map(vid => {
                  const v = (state.app?.variables || []).find(x => x.id === vid);
                  const val = state.variableValues[vid];
                  return v ? (
                    <div key={vid} style={{ marginTop: 4, padding: '4px 8px', background: val != null ? '#f6ffed' : '#fffbe6', borderRadius: 4 }}>
                      <Text style={{ fontSize: 11 }}>
                        {val != null ? '✅' : '⏳'} <Text strong>{v.name}</Text>
                        <Text type="secondary"> ({v.type})</Text>
                        {val != null && <Text type="secondary"> — 已收到数据</Text>}
                        {val == null && <Text type="secondary"> — 等待上游 Widget 输出</Text>}
                      </Text>
                    </div>
                  ) : null;
                })}
              </div>
              <div style={{ marginTop: 8 }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                  <Text type="secondary" style={{ fontSize: 12 }}>输出变量 (生产)</Text>
                  <Button size="small" type="link" style={{ fontSize: 11, padding: 0 }} onClick={() => createQuickVariable('output')}>+ 快速创建</Button>
                </div>
                <Select mode="multiple" size="small" placeholder="选择变量..." value={widget.outputVariables}
                  onChange={vals => dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { outputVariables: vals } })}
                  style={{ width: '100%', marginTop: 4 }} options={varOptions}
                  dropdownRender={menu => varOptions.length === 0
                    ? <div style={{ padding: 8 }}><Text type="secondary" style={{ fontSize: 12 }}>暂无变量，点击"快速创建"</Text></div>
                    : menu} />
                {widget.outputVariables.length > 0 && widget.outputVariables.map(vid => {
                  const v = (state.app?.variables || []).find(x => x.id === vid);
                  const val = state.variableValues[vid];
                  return v ? (
                    <div key={vid} style={{ marginTop: 4, padding: '4px 8px', background: val != null ? '#f6ffed' : '#fffbe6', borderRadius: 4 }}>
                      <Text style={{ fontSize: 11 }}>
                        {val != null ? '✅' : '⏳'} <Text strong>{v.name}</Text>
                        <Text type="secondary"> ({v.type})</Text>
                        {val != null ? <Text type="secondary"> — 已输出数据</Text> : <Text type="secondary"> — 尚未输出</Text>}
                      </Text>
                    </div>
                  ) : null;
                })}
              </div>

              <Divider style={{ margin: '12px 0' }} />
              <Text strong style={{ fontSize: 12, color: '#999' }}>配置 ({widget.type})</Text>
              <div style={{ marginTop: 8 }}>
                <WidgetConfigForm widget={widget} onChange={handleChangeConfig} varOptions={varOptions} />
              </div>
            </div>
          ),
        },
        {
          key: 'events', label: <span><ThunderboltOutlined /> 事件</span>,
          children: <EventConfigPanel widgetId={widget.id} />,
        },
        {
          key: 'style', label: <span><BgColorsOutlined /> 样式</span>,
          children: (
            <div>
              <div style={{ display: 'flex', justifyContent: 'flex-end', marginBottom: 8 }}>
                <Button size="small" type="primary" onClick={saveToLocal} style={{ fontSize: 11 }}>保存配置</Button>
              </div>
              <Text strong style={{ fontSize: 12, color: '#999' }}>尺寸</Text>
              <div style={{ marginTop: 8 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>高度 (px 或 auto)</Text>
                <Input size="small" value={widget.style?.height || 'auto'} onChange={e => dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { style: { ...widget.style, height: e.target.value === 'auto' ? undefined : Number(e.target.value) || undefined } } })} style={{ marginTop: 4 }} />
              </div>
              <div style={{ marginTop: 8 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>背景色</Text>
                <ColorPicker size="small" value={widget.style?.backgroundColor || '#fff'} onChange={(_, hex) => dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { style: { ...widget.style, backgroundColor: hex } } })} style={{ marginTop: 4 }} />
              </div>
              <Divider style={{ margin: '12px 0' }} />
              <Text strong style={{ fontSize: 12, color: '#999' }}>条件可见性</Text>
              <div style={{ marginTop: 8 }}>
                <Switch size="small" checked={!!widget.visibility} onChange={v => dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { visibility: v ? { variableId: '', operator: 'eq', value: '' } : undefined } })} style={{ marginTop: 4 }} />
                {widget.visibility && (
                  <Select size="small" placeholder="选择控制变量" value={widget.visibility.variableId || undefined} onChange={v => dispatch({ type: 'UPDATE_WIDGET', widgetId: widget.id, partial: { visibility: { ...widget.visibility!, variableId: v } } })} options={varOptions} style={{ width: '100%', marginTop: 4 }} />
                )}
              </div>
            </div>
          ),
        },
      ]} style={{ fontSize: 12 }} />
    </div>
    </PropertyErrorBoundary>
  );
};

// Config form dispatcher
const WidgetConfigForm: React.FC<{ widget: WorkshopWidget; onChange: (p: Partial<any>) => void; varOptions: { label: string; value: string }[] }> = ({ widget, onChange, varOptions }) => {
  const config = widget.config as any;

  const shared = { varOptions, widget, onChange, config };

  switch (widget.type) {
    case 'object-table': return <ObjectTableForm {...shared} />;
    case 'filter-bar': return <FilterBarForm {...shared} />;
    case 'metric-card': return <MetricCardForm {...shared} />;
    case 'button-group': return <ButtonGroupForm {...shared} />;
    case 'chart': return <ChartForm {...shared} />;
    case 'action-form': return <ActionFormForm {...shared} />;
    case 'object-detail': return <ObjectDetailForm {...shared} />;
    case 'markdown-text': return <MarkdownTextForm {...shared} />;
    case 'text-input': return <TextInputForm {...shared} />;
    case 'number-input': return <NumberInputForm {...shared} />;
    case 'date-picker': return <DatePickerForm {...shared} />;
    case 'switch-input': return <SwitchInputForm {...shared} />;
    case 'enum-selector': return <EnumSelectorForm {...shared} />;
    case 'string-selector': return <StringSelectorForm {...shared} />;
    case 'image': return <ImageForm {...shared} />;
    case 'pivot-table': return <PivotTableForm {...shared} />;
    case 'tabs': return <TabsForm {...shared} />;
    case 'map': return <MapForm {...shared} />;
    case 'gantt': return <GanttForm {...shared} />;
    case 'graph': return <GraphForm {...shared} />;
    case 'iframe': return <IFrameForm {...shared} />;
    default: return <Text type="secondary" style={{ fontSize: 12 }}>暂无配置面板</Text>;
  }
};

// Individual config forms
const VarSelect: React.FC<{ label: string; value: string; onChange: (v: string) => void; options: { label: string; value: string }[]; placeholder?: string }> = ({ label, value, onChange, options, placeholder }) => (
  <div>
    <Text type="secondary" style={{ fontSize: 12 }}>{label}</Text>
    <Select size="small" value={value || undefined} onChange={onChange} options={options} placeholder={placeholder || '选择变量...'} style={{ width: '100%', marginTop: 4 }} allowClear />
  </div>
);

function ObjectTableForm({ config, onChange, varOptions }: any) {
  const { objectTypes } = useOntologyData();
  const typeOptions = objectTypes.map((t: any) => ({ label: `${t.label} (${t.count})`, value: t.id }));
  return <Space direction="vertical" size="small" style={{ width: '100%' }}>
    <VarSelect label="输入变量 (ObjectSet)" value={config.inputVariableId} onChange={v => onChange({ inputVariableId: v })} options={varOptions} />
    <VarSelect label="输出变量 (Selected Object)" value={config.outputVariableId} onChange={v => onChange({ outputVariableId: v })} options={varOptions} />
    <div><Text type="secondary" style={{ fontSize: 12 }}>对象类型</Text>
      <Select size="small" value={config._objectTypeId || (objectTypes[0]?.id)} onChange={v => onChange({ _objectTypeId: v })} style={{ width: '100%', marginTop: 4 }} options={typeOptions} placeholder="选择本体对象类型" /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>每页行数</Text><Input size="small" type="number" value={config.pageSize || 20} onChange={e => onChange({ pageSize: Number(e.target.value) })} style={{ marginTop: 4 }} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>行选择</Text><Select size="small" value={config.rowSelection || 'single'} onChange={v => onChange({ rowSelection: v })} style={{ width: '100%', marginTop: 4 }} options={[{ label: '单选', value: 'single' }, { label: '多选', value: 'multiple' }, { label: '无', value: 'none' }]} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>内联编辑</Text><Switch size="small" checked={config.inlineEditable || false} onChange={v => onChange({ inlineEditable: v })} style={{ marginTop: 4 }} /></div>
  </Space>;
}

function FilterBarForm({ config, onChange, varOptions }: any) {
  return <Space direction="vertical" size="small" style={{ width: '100%' }}>
    <VarSelect label="输入变量 (ObjectSet)" value={config.inputVariableId} onChange={v => onChange({ inputVariableId: v })} options={varOptions} />
    <VarSelect label="输出变量 (FilteredObjectSet)" value={config.outputVariableId} onChange={v => onChange({ outputVariableId: v })} options={varOptions} />
    <div><Text type="secondary" style={{ fontSize: 12 }}>全文搜索</Text><Switch size="small" checked={config.searchEnabled !== false} onChange={v => onChange({ searchEnabled: v })} style={{ marginTop: 4 }} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>允许用户添加筛选</Text><Switch size="small" checked={config.allowUserAddFilter !== false} onChange={v => onChange({ allowUserAddFilter: v })} style={{ marginTop: 4 }} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>允许保存筛选视图</Text><Switch size="small" checked={config.allowUserSaveView || false} onChange={v => onChange({ allowUserSaveView: v })} style={{ marginTop: 4 }} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>筛选值更新变量</Text><Switch size="small" checked={config.updateVariableOnChange || false} onChange={v => onChange({ updateVariableOnChange: v })} style={{ marginTop: 4 }} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>可折叠</Text><Switch size="small" checked={config.collapsible || false} onChange={v => onChange({ collapsible: v })} style={{ marginTop: 4 }} /></div>
  </Space>;
}

function MetricCardForm({ config, onChange, varOptions }: any) {
  return <Space direction="vertical" size="small" style={{ width: '100%' }}>
    <VarSelect label="输入变量" value={config.inputVariableId} onChange={v => onChange({ inputVariableId: v })} options={varOptions} />
    <div><Text type="secondary" style={{ fontSize: 12 }}>聚合函数</Text><Select size="small" value={config.aggregateFunction || 'count'} onChange={v => onChange({ aggregateFunction: v })} style={{ width: '100%', marginTop: 4 }} options={[{ label: 'Count', value: 'count' }, { label: 'Sum', value: 'sum' }, { label: 'Avg', value: 'avg' }, { label: 'Min', value: 'min' }, { label: 'Max', value: 'max' }]} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>格式化</Text><Select size="small" value={config.format || 'number'} onChange={v => onChange({ format: v })} style={{ width: '100%', marginTop: 4 }} options={[{ label: '数字', value: 'number' }, { label: '百分比', value: 'percentage' }, { label: '时长', value: 'duration' }, { label: '小数', value: 'decimal' }]} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>显示趋势图</Text><Switch size="small" checked={config.showSparkline || false} onChange={v => onChange({ showSparkline: v })} style={{ marginTop: 4 }} /></div>
  </Space>;
}

function ButtonGroupForm({ config, onChange, varOptions }: any) {
  return <Space direction="vertical" size="small" style={{ width: '100%' }}>
    <VarSelect label="上下文变量" value={config.contextVariableId} onChange={v => onChange({ contextVariableId: v })} options={varOptions} />
    <VarSelect label="刷新变量" value={config.refreshVariableId} onChange={v => onChange({ refreshVariableId: v })} options={varOptions} />
    <div><Text type="secondary" style={{ fontSize: 12 }}>排列</Text><Select size="small" value={config.layout || 'horizontal'} onChange={v => onChange({ layout: v })} style={{ width: '100%', marginTop: 4 }} options={[{ label: '水平', value: 'horizontal' }, { label: '垂直', value: 'vertical' }]} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>Drop Zone (接受拖入对象)</Text><Switch size="small" checked={config.isDropZone || false} onChange={v => onChange({ isDropZone: v })} style={{ marginTop: 4 }} /></div>
  </Space>;
}

function ChartForm({ config, onChange, varOptions }: any) {
  return <Space direction="vertical" size="small" style={{ width: '100%' }}>
    <VarSelect label="输入变量" value={config.inputVariableId} onChange={v => onChange({ inputVariableId: v })} options={varOptions} />
    <div><Text type="secondary" style={{ fontSize: 12 }}>图表类型</Text><Select size="small" value={config.chartType || 'bar'} onChange={v => onChange({ chartType: v })} style={{ width: '100%', marginTop: 4 }} options={[{ label: '柱状图', value: 'bar' }, { label: '堆叠柱状图', value: 'bar-stacked' }, { label: '折线图', value: 'line' }, { label: '面积图', value: 'line-area' }, { label: '饼图', value: 'pie' }, { label: '环形图', value: 'donut' }, { label: '散点图', value: 'scatter' }, { label: '热力图', value: 'heatmap' }, { label: '双轴图', value: 'dual-axis' }]} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>高度</Text><Input size="small" type="number" value={config.height || 300} onChange={e => onChange({ height: Number(e.target.value) })} style={{ marginTop: 4 }} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>显示图例</Text><Switch size="small" checked={config.showLegend !== false} onChange={v => onChange({ showLegend: v })} style={{ marginTop: 4 }} /></div>
  </Space>;
}

function ActionFormForm({ config, onChange, varOptions }: any) {
  return <Space direction="vertical" size="small" style={{ width: '100%' }}>
    <div><Text type="secondary" style={{ fontSize: 12 }}>Action ID</Text><Input size="small" value={config.actionId || ''} onChange={e => onChange({ actionId: e.target.value })} placeholder="如: sop_reduce_urgency" style={{ marginTop: 4 }} /></div>
    <VarSelect label="上下文变量" value={config.contextVariableId} onChange={v => onChange({ contextVariableId: v })} options={varOptions} />
    <VarSelect label="刷新变量" value={config.refreshVariableId} onChange={v => onChange({ refreshVariableId: v })} options={varOptions} />
    <div><Text type="secondary" style={{ fontSize: 12 }}>显示模式</Text><Select size="small" value={config.displayMode || 'modal'} onChange={v => onChange({ displayMode: v })} style={{ width: '100%', marginTop: 4 }} options={[{ label: '弹窗', value: 'modal' }, { label: '内联', value: 'inline' }]} /></div>
  </Space>;
}

function ObjectDetailForm({ config, onChange, varOptions }: any) {
  return <Space direction="vertical" size="small" style={{ width: '100%' }}>
    <VarSelect label="输入变量 (Selected Object)" value={config.inputVariableId} onChange={v => onChange({ inputVariableId: v })} options={varOptions} />
    <div><Text type="secondary" style={{ fontSize: 12 }}>布局</Text><Select size="small" value={config.layout || 'vertical'} onChange={v => onChange({ layout: v })} style={{ width: '100%', marginTop: 4 }} options={[{ label: '垂直', value: 'vertical' }, { label: '水平', value: 'horizontal' }, { label: '标签页', value: 'tabs' }]} /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>显示关联对象</Text><Switch size="small" checked={config.showLinkedObjects || false} onChange={v => onChange({ showLinkedObjects: v })} style={{ marginTop: 4 }} /></div>
  </Space>;
}

function MarkdownTextForm({ config, onChange }: any) {
  return <Space direction="vertical" size="small" style={{ width: '100%' }}>
    <div><Text type="secondary" style={{ fontSize: 12 }}>内容 (Markdown)</Text><Input.TextArea size="small" value={config.content || ''} onChange={e => onChange({ content: e.target.value })} rows={4} style={{ marginTop: 4 }} placeholder="支持 {{variable.name}} 变量插值" /></div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>变量插值</Text><Switch size="small" checked={config.enableVariableInterpolation || false} onChange={v => onChange({ enableVariableInterpolation: v })} style={{ marginTop: 4 }} /></div>
  </Space>;
}

// ---- New widget forms ----
function TextInputForm({ config, onChange, varOptions }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><VarSelect label="输出变量" value={config.outputVariableId} onChange={v => onChange({ outputVariableId: v })} options={varOptions} /><div><Text type="secondary" style={{ fontSize: 12 }}>占位文本</Text><Input size="small" value={config.placeholder || ''} onChange={e => onChange({ placeholder: e.target.value })} style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>多行输入</Text><Switch size="small" checked={config.multiline || false} onChange={v => onChange({ multiline: v })} style={{ marginTop: 4 }} /></div></Space>; }
function NumberInputForm({ config, onChange, varOptions }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><VarSelect label="输出变量" value={config.outputVariableId} onChange={v => onChange({ outputVariableId: v })} options={varOptions} /><div><Text type="secondary" style={{ fontSize: 12 }}>最小值</Text><Input size="small" type="number" value={config.min} onChange={e => onChange({ min: Number(e.target.value) })} style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>最大值</Text><Input size="small" type="number" value={config.max} onChange={e => onChange({ max: Number(e.target.value) })} style={{ marginTop: 4 }} /></div></Space>; }
function DatePickerForm({ config, onChange, varOptions }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><VarSelect label="输出变量" value={config.outputVariableId} onChange={v => onChange({ outputVariableId: v })} options={varOptions} /><div><Text type="secondary" style={{ fontSize: 12 }}>选择器类型</Text><Select size="small" value={config.pickerType || 'date'} onChange={v => onChange({ pickerType: v })} style={{ width: '100%', marginTop: 4 }} options={[{ label: '日期', value: 'date' }, { label: '周', value: 'week' }, { label: '月', value: 'month' }, { label: '日期范围', value: 'range' }]} /></div></Space>; }
function SwitchInputForm({ config, onChange, varOptions }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><VarSelect label="输出变量" value={config.outputVariableId} onChange={v => onChange({ outputVariableId: v })} options={varOptions} /><div><Text type="secondary" style={{ fontSize: 12 }}>开启文本</Text><Input size="small" value={config.checkedLabel || ''} onChange={e => onChange({ checkedLabel: e.target.value })} style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>关闭文本</Text><Input size="small" value={config.uncheckedLabel || ''} onChange={e => onChange({ uncheckedLabel: e.target.value })} style={{ marginTop: 4 }} /></div></Space>; }
function EnumSelectorForm({ config, onChange, varOptions }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><VarSelect label="输出变量" value={config.outputVariableId} onChange={v => onChange({ outputVariableId: v })} options={varOptions} /><div><Text type="secondary" style={{ fontSize: 12 }}>多选</Text><Switch size="small" checked={config.multiple || false} onChange={v => onChange({ multiple: v })} style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>可搜索</Text><Switch size="small" checked={config.searchable || false} onChange={v => onChange({ searchable: v })} style={{ marginTop: 4 }} /></div></Space>; }
function StringSelectorForm({ config, onChange, varOptions }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><VarSelect label="输入变量 (ObjectSet)" value={config.inputVariableId} onChange={v => onChange({ inputVariableId: v })} options={varOptions} /><VarSelect label="输出变量 (Selected Object)" value={config.outputVariableId} onChange={v => onChange({ outputVariableId: v })} options={varOptions} /><div><Text type="secondary" style={{ fontSize: 12 }}>显示属性</Text><Input size="small" value={config.displayPropertyId || ''} onChange={e => onChange({ displayPropertyId: e.target.value })} placeholder="如: flightNo" style={{ marginTop: 4 }} /></div></Space>; }
function ImageForm({ config, onChange }: any) {
  const fileInputRef = React.useRef<HTMLInputElement>(null);
  return <Space direction="vertical" size="small" style={{ width: '100%' }}>
    <div><Text type="secondary" style={{ fontSize: 12 }}>图片来源</Text>
      <Space size={4} style={{ width: '100%', marginTop: 4 }}>
        <Input size="small" value={config.url || ''} onChange={e => onChange({ url: e.target.value })} placeholder="https://...或点击右侧上传" style={{ flex: 1 }} />
        <Button size="small" onClick={() => fileInputRef.current?.click()}>📁</Button>
        <input ref={fileInputRef} type="file" accept="image/*" style={{ display: 'none' }}
          onChange={e => {
            const file = e.target.files?.[0];
            if (!file) return;
            const reader = new FileReader();
            reader.onload = () => onChange({ url: reader.result as string });
            reader.readAsDataURL(file);
          }} />
      </Space>
      {config.url && config.url.startsWith('data:') && <Text type="secondary" style={{ fontSize: 10 }}>已上传本地图片</Text>}
    </div>
    <div><Text type="secondary" style={{ fontSize: 12 }}>填充方式</Text>
      <Select size="small" value={config.fit || 'cover'} onChange={v => onChange({ fit: v })} style={{ width: '100%', marginTop: 4 }}
        options={[{ label: 'Cover', value: 'cover' }, { label: 'Contain', value: 'contain' }, { label: 'Fill', value: 'fill' }]} />
    </div>
  </Space>;
}
function PivotTableForm({ config, onChange, varOptions }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><VarSelect label="输入变量 (ObjectSet)" value={config.inputVariableId} onChange={v => onChange({ inputVariableId: v })} options={varOptions} /><div><Text type="secondary" style={{ fontSize: 12 }}>显示行总计</Text><Switch size="small" checked={config.showRowTotals !== false} onChange={v => onChange({ showRowTotals: v })} style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>显示列总计</Text><Switch size="small" checked={config.showColumnTotals !== false} onChange={v => onChange({ showColumnTotals: v })} style={{ marginTop: 4 }} /></div></Space>; }
function TabsForm({ config }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><div><Text type="secondary" style={{ fontSize: 12 }}>标签位置</Text><Select size="small" value={config.tabPosition || 'top'} style={{ width: '100%', marginTop: 4 }} options={[{ label: '顶部', value: 'top' }, { label: '左侧', value: 'left' }, { label: '右侧', value: 'right' }, { label: '底部', value: 'bottom' }]} /></div></Space>; }
function MapForm({ config, onChange, varOptions }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><VarSelect label="输入变量 (ObjectSet)" value={config.inputVariableId} onChange={v => onChange({ inputVariableId: v })} options={varOptions} /><div><Text type="secondary" style={{ fontSize: 12 }}>纬度属性</Text><Input size="small" value={config.latitudePropertyId || ''} onChange={e => onChange({ latitudePropertyId: e.target.value })} placeholder="如: lat" style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>经度属性</Text><Input size="small" value={config.longitudePropertyId || ''} onChange={e => onChange({ longitudePropertyId: e.target.value })} placeholder="如: lng" style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>地图类型</Text><Select size="small" value={config.mapType || 'point'} onChange={v => onChange({ mapType: v })} style={{ width: '100%', marginTop: 4 }} options={[{ label: '点', value: 'point' }, { label: '热力图', value: 'heatmap' }, { label: '聚合', value: 'cluster' }]} /></div></Space>; }
function GanttForm({ config, onChange, varOptions }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><VarSelect label="输入变量 (ObjectSet)" value={config.inputVariableId} onChange={v => onChange({ inputVariableId: v })} options={varOptions} /><div><Text type="secondary" style={{ fontSize: 12 }}>开始时间属性</Text><Input size="small" value={config.startPropertyId || ''} onChange={e => onChange({ startPropertyId: e.target.value })} placeholder="如: startTime" style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>结束时间属性</Text><Input size="small" value={config.endPropertyId || ''} onChange={e => onChange({ endPropertyId: e.target.value })} placeholder="如: endTime" style={{ marginTop: 4 }} /></div></Space>; }
function GraphForm({ config, onChange, varOptions }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><VarSelect label="输入变量 (ObjectSet)" value={config.inputVariableId} onChange={v => onChange({ inputVariableId: v })} options={varOptions} /><div><Text type="secondary" style={{ fontSize: 12 }}>节点标签属性</Text><Input size="small" value={config.nodeLabelPropertyId || ''} onChange={e => onChange({ nodeLabelPropertyId: e.target.value })} placeholder="如: name" style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>布局</Text><Select size="small" value={config.layout || 'force'} onChange={v => onChange({ layout: v })} style={{ width: '100%', marginTop: 4 }} options={[{ label: 'Force', value: 'force' }, { label: 'Circular', value: 'circular' }, { label: 'Hierarchical', value: 'hierarchical' }]} /></div></Space>; }
function IFrameForm({ config, onChange }: any) { return <Space direction="vertical" size="small" style={{ width: '100%' }}><div><Text type="secondary" style={{ fontSize: 12 }}>URL</Text><Input size="small" value={config.url || ''} onChange={e => onChange({ url: e.target.value })} placeholder="https://..." style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>高度</Text><Input size="small" type="number" value={config.height || 400} onChange={e => onChange({ height: Number(e.target.value) })} style={{ marginTop: 4 }} /></div><div><Text type="secondary" style={{ fontSize: 12 }}>允许全屏</Text><Switch size="small" checked={config.allowFullscreen || false} onChange={v => onChange({ allowFullscreen: v })} style={{ marginTop: 4 }} /></div></Space>; }

export default PropertyPanel;
