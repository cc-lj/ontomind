// ===== 应用 =====
export interface WorkshopApp {
  id: string;
  name: string;
  description: string;
  icon: string;
  ontologyModelId: string;
  header?: AppHeader;
  pages: WorkshopPage[];
  overlays: WorkshopOverlay[];
  variables: WorkshopVariable[];
  layers: WorkshopLayer[];
  events: WorkshopEvent[];
  theme: 'light' | 'dark';
  status: 'draft' | 'published';
  publishedSlug?: string;
  permissions?: AppPermissions;
  createdAt: string;
  updatedAt: string;
  createdBy: string;
}

export interface AppHeader {
  visible: boolean;
  title?: string;
  color?: string;
  icon?: string;
  logoUrl?: string;
  orientation: 'horizontal' | 'vertical';
  collapsible: boolean;
  widgets?: string[]; // widget IDs embedded in header
}

export interface AppPermissions {
  viewers: string[];
  editors: string[];
  publicView: boolean;
}

// ===== 页面 =====
export interface WorkshopPage {
  id: string;
  title: string;
  icon?: string;
  layout: LayoutConfig;
  sections: LayoutSection[];
  widgets: WorkshopWidget[];
  order: number;
  visibility?: VisibilityRule;
  style?: PageStyle;
}

export interface PageStyle {
  backgroundColor?: string;
}

// ===== Overlay =====
export type OverlayType = 'drawer' | 'modal';

export interface WorkshopOverlay {
  id: string;
  name: string;
  type: OverlayType;
  title?: string;
  icon?: string;
  position?: 'left' | 'right'; // drawer only
  size?: 'small' | 'medium' | 'large' | number; // px or keyword
  showHeader: boolean;
  closeOnBackdrop: boolean;
  backgroundBehind: boolean;
  variableVisibility?: string; // boolean variable ID
  sections: LayoutSection[];
  widgets: WorkshopWidget[];
  onClose?: WorkshopEvent;
}

// ===== 布局 =====
export type SectionLayoutType = 'row' | 'column' | 'tabs' | 'flow' | 'toolbar' | 'loop';

export interface LayoutSection {
  id: string;
  title?: string;
  type: SectionLayoutType;
  collapsible: boolean;
  defaultCollapsed: boolean;
  style?: SectionStyle;
  visibility?: VisibilityRule;
  order: number;
  // Loop type config
  loopObjectSetVariableId?: string;
  // Toolbar type
  compact?: boolean;
  // Drop zone
  dropZone?: boolean;
  dropAcceptedTypes?: string[];
}

export interface SectionStyle {
  backgroundColor?: string;
  padding?: number;
  borderRadius?: number;
  border?: string;
  headerStyle?: 'block' | 'contained' | 'floating';
}

export interface LayoutConfig {
  cols: number;
  rowHeight: number;
  layouts: Record<string, { x: number; y: number; w: number; h: number }>;
}

// ===== Widget =====
export type WidgetType =
  | 'object-table'
  | 'object-detail'
  | 'metric-card'
  | 'button-group'
  | 'filter-bar'
  | 'chart'
  | 'action-form'
  | 'markdown-text'
  | 'text-input'
  | 'number-input'
  | 'date-picker'
  | 'switch-input'
  | 'enum-selector'
  | 'string-selector'
  | 'image'
  | 'pivot-table'
  | 'tabs'
  | 'map'
  | 'gantt'
  | 'graph'
  | 'iframe';

export interface WorkshopWidget {
  id: string;
  type: WidgetType;
  title: string;
  sectionId: string;
  inputVariables: string[];
  outputVariables: string[];
  config: WidgetConfigUnion;
  events: WorkshopEvent[];
  visibility?: VisibilityRule;
  style?: WidgetStyle;
}

export interface WidgetStyle {
  height?: number | string;
  width?: number | string;
  backgroundColor?: string;
  border?: string;
  borderRadius?: number;
}

// ===== Widget Configs =====

// Object Table
export interface TableColumn {
  propertyId: string;
  label: string;
  width?: number;
  sortable?: boolean;
  filterable?: boolean;
  editable?: boolean;
  // Derived column support
  derivedType?: 'linked-property' | 'aggregation' | 'column-math' | 'function-backed';
  derivedConfig?: DerivedPropertyConfig;
  render?: 'text' | 'number' | 'date' | 'boolean' | 'tag' | 'image' | 'link';
}

export interface DerivedPropertyConfig {
  // linked-property: traverse link to related object
  linkTypeId?: string;
  linkedPropertyId?: string;
  // aggregation: aggregate across 1:many link
  aggregateFunction?: 'count' | 'sum' | 'avg' | 'min' | 'max';
  aggregatePropertyId?: string;
  // column-math: combine values from same object
  expression?: string; // e.g. "${delayMinutes} / ${passengerCount}"
  // function-backed: server-side function result
  functionId?: string;
  functionParams?: Record<string, string>;
}

export interface ObjectTableConfig {
  inputVariableId: string;
  outputVariableId?: string; // selected object
  columns: TableColumn[];
  pageSize: number;
  rowSelection: 'single' | 'multiple' | 'none';
  inlineEditable: boolean;
  highlightRows?: ConditionalFormat[];
  actionColumn?: ActionColumnConfig; // row-level actions
  enableColumnResize: boolean;
  enableRowExpand: boolean;
}

export interface ActionColumnConfig {
  position: 'start' | 'end';
  actions: ActionButton[];
  width?: number;
}

// Object Detail
export interface ObjectDetailConfig {
  inputVariableId: string;
  layout: 'vertical' | 'horizontal' | 'tabs';
  properties: (DetailProperty | DerivedPropertyConfig)[];
  showLinkedObjects: boolean;
  linkedObjectTypeIds?: string[];
  enableNavigation: boolean; // click to navigate to linked object
}

export interface DetailProperty {
  propertyId: string;
  label?: string;
  render?: 'text' | 'number' | 'date' | 'boolean' | 'tag' | 'image' | 'link';
}

// Metric Card
export interface MetricCardFormat {
  range: [number, number];
  color: string;
  icon?: string;
  label?: string;
}

export interface MetricCardConfig {
  inputVariableId: string;
  aggregateFunction?: 'count' | 'sum' | 'avg' | 'min' | 'max';
  aggregatePropertyId?: string;
  format: 'number' | 'currency' | 'percentage' | 'duration' | 'decimal';
  decimalPlaces?: number;
  prefix?: string;
  suffix?: string;
  conditionalFormatting?: MetricCardFormat[];
  icon?: string;
  showSparkline?: boolean;
  sparklineDataVariableId?: string;
  trend?: 'up' | 'down' | 'neutral';
}

// Button Group
export interface ButtonGroupConfig {
  contextVariableId?: string;
  refreshVariableId?: string;
  buttons: ActionButton[];
  layout: 'horizontal' | 'vertical';
  size?: 'small' | 'middle' | 'large';
  isDropZone?: boolean; // accept dragged objects as context
}

export interface ActionButton {
  label: string;
  actionId: string;
  icon?: string;
  style: 'primary' | 'default' | 'danger' | 'link';
  confirmationRequired?: boolean;
  confirmationText?: string;
  disabledExpression?: string; // variable-based disable condition
  visibleExpression?: string;
}

// Filter Bar
export interface FilterBarConfig {
  inputVariableId: string;
  outputVariableId: string; // filtered object set variable
  searchEnabled: boolean;
  searchPlaceholder?: string;
  filters: FilterField[];
  allowUserAddFilter: boolean;
  allowUserSaveView: boolean; // save filter view
  collapsible: boolean;
  updateVariableOnChange: boolean; // update bound variable on filter value change
}

export interface FilterField {
  propertyId: string;
  label: string;
  type: 'select' | 'text' | 'date-range' | 'number-range' | 'multi-select' | 'linked-object-exists' | 'enum';
  linkedObjectTypeId?: string;
  options?: { label: string; value: unknown }[];
  defaultValue?: unknown;
  required?: boolean;
}

// Chart
export interface ChartConfig {
  inputVariableId: string;
  chartType: 'bar' | 'bar-stacked' | 'line' | 'line-area' | 'pie' | 'donut' | 'scatter' | 'heatmap' | 'dual-axis';
  xField?: string;
  yField?: string;
  yField2?: string; // dual-axis second Y
  aggregateFunction?: 'count' | 'sum' | 'avg' | 'distinct-count';
  groupField?: string;
  colorField?: string;
  height?: number;
  showLegend: boolean;
  showTooltip: boolean;
  interactive: boolean; // click/drill-down
  timeSeries?: boolean;
  xAxisLabel?: string;
  yAxisLabel?: string;
}

// Action Form
export interface ActionFormConfig {
  actionId: string;
  contextVariableId?: string;
  refreshVariableId?: string;
  displayMode: 'inline' | 'modal';
  submitLabel: string;
  cancelLabel?: string;
  fieldLinkages?: FieldLinkage[]; // dynamic field show/hide based on other field values
  successMessage?: string;
}

export interface FieldLinkage {
  sourceField: string;
  condition: 'eq' | 'neq' | 'in';
  value: unknown;
  targetFields: string[]; // shown when condition met
}

// Markdown/Text
export interface MarkdownTextConfig {
  content: string;
  enableVariableInterpolation: boolean;
}

// ---- NEW WIDGETS (P0-P2) ----

// Text Input
export interface TextInputConfig {
  outputVariableId: string;
  placeholder?: string;
  defaultValue?: string;
  maxLength?: number;
  multiline: boolean;
  rows?: number;
  label?: string;
}

// Number Input
export interface NumberInputConfig {
  outputVariableId: string;
  placeholder?: string;
  defaultValue?: number;
  min?: number;
  max?: number;
  step?: number;
  label?: string;
  suffix?: string;
}

// Date Picker
export interface DatePickerConfig {
  outputVariableId: string;
  pickerType: 'date' | 'week' | 'month' | 'quarter' | 'year' | 'range';
  placeholder?: string;
  defaultValue?: string;
  label?: string;
  format?: string;
}

// Switch Input
export interface SwitchInputConfig {
  outputVariableId: string;
  label?: string;
  defaultValue?: boolean;
  checkedLabel?: string;
  uncheckedLabel?: string;
}

// Enum Selector
export interface EnumSelectorConfig {
  outputVariableId: string;
  propertyId?: string; // bind to ontology enum property
  options: { label: string; value: unknown; color?: string }[];
  placeholder?: string;
  defaultValue?: unknown;
  label?: string;
  allowClear: boolean;
  multiple: boolean;
  searchable: boolean;
}

// String Selector
export interface StringSelectorConfig {
  inputVariableId: string; // object set to build options from
  outputVariableId: string; // selected object variable
  displayPropertyId: string;
  valuePropertyId?: string;
  placeholder?: string;
  defaultValue?: unknown;
  label?: string;
  allowClear: boolean;
  searchable: boolean;
  filterProperty?: string;
}

// Image Widget
export interface ImageConfig {
  sourceType: 'url' | 'property' | 'upload';
  url?: string;
  propertyVariableId?: string; // variable containing image URL
  propertyId?: string;
  alt?: string;
  fit: 'contain' | 'cover' | 'fill' | 'none';
  width?: number;
  height?: number;
  clickAction?: 'preview' | 'navigate' | 'none';
  navigateUrl?: string;
}

// Pivot Table
export interface PivotTableConfig {
  inputVariableId: string;
  rows: { propertyId: string; label: string }[];
  columns: { propertyId: string; label: string }[];
  values: { propertyId: string; label: string; aggregateFunction: 'count' | 'sum' | 'avg' | 'min' | 'max' }[];
  showRowTotals: boolean;
  showColumnTotals: boolean;
  height?: number;
}

// Tabs Widget
export interface TabsConfig {
  tabs: { key: string; label: string; icon?: string; sectionId: string }[];
  tabPosition: 'top' | 'left' | 'right' | 'bottom';
  defaultActiveKey?: string;
  type?: 'line' | 'card' | 'editable-card';
}

// Map
export interface MapConfig {
  inputVariableId: string; // object set with geo properties
  latitudePropertyId: string;
  longitudePropertyId: string;
  labelPropertyId?: string;
  colorPropertyId?: string;
  sizePropertyId?: string;
  mapType: 'point' | 'heatmap' | 'cluster' | 'route' | 'polygon';
  polygonGeoJsonVariableId?: string;
  height?: number;
  defaultZoom?: number;
  defaultCenter?: [number, number];
  enableClustering: boolean;
  enablePopups: boolean;
  outputVariableId?: string; // selected object from map click
}

// Gantt
export interface GanttConfig {
  inputVariableId: string;
  startPropertyId: string;
  endPropertyId: string;
  labelPropertyId: string;
  groupPropertyId?: string;
  colorPropertyId?: string;
  dependencyLinkTypeId?: string;
  height?: number;
  viewMode: 'day' | 'week' | 'month' | 'quarter' | 'year';
}

// Graph/Network
export interface GraphConfig {
  inputVariableId: string; // object set for nodes
  linkTypeIds: string[]; // link types for edges
  nodeLabelPropertyId: string;
  nodeColorPropertyId?: string;
  nodeSizePropertyId?: string;
  edgeLabelPropertyId?: string;
  layout: 'force' | 'circular' | 'hierarchical' | 'grid';
  height?: number;
  enablePhysics: boolean;
  enableZoom: boolean;
  outputVariableId?: string; // selected node
}

// IFrame
export interface IFrameConfig {
  url: string;
  sandbox?: string;
  height?: number;
  allowFullscreen: boolean;
  enableMessaging: boolean;
}

export type WidgetConfigUnion =
  | ObjectTableConfig
  | ObjectDetailConfig
  | MetricCardConfig
  | ButtonGroupConfig
  | FilterBarConfig
  | ChartConfig
  | ActionFormConfig
  | MarkdownTextConfig
  | TextInputConfig
  | NumberInputConfig
  | DatePickerConfig
  | SwitchInputConfig
  | EnumSelectorConfig
  | StringSelectorConfig
  | ImageConfig
  | PivotTableConfig
  | TabsConfig
  | MapConfig
  | GanttConfig
  | GraphConfig
  | IFrameConfig;

// ===== 变量 =====
export type VariableType =
  | 'object-set'
  | 'filtered-object-set'
  | 'aggregate'
  | 'object-property'
  | 'selected-object'
  | 'function'
  | 'derived-property'
  | 'string'
  | 'number'
  | 'boolean'
  | 'date';

export interface WorkshopVariable {
  id: string;
  name: string;
  type: VariableType;
  config: VariableConfigUnion;
  promoted?: boolean; // persist in URL for state saving
  defaultValue?: unknown;
}

export interface ObjectSetVariableConfig {
  objectTypeId: string;
  filters: FilterCondition[];
  sortBy?: string;
  sortOrder?: 'asc' | 'desc';
  limit?: number;
  // Object set operations
  intersectWith?: string[]; // intersect with other object set variable IDs
  unionWith?: string[];
}

export interface FilteredObjectSetVariableConfig {
  sourceVariableId: string;
  filterWidgetId: string;
  // Automatically updates when filter changes
  updateOnFilterChange: boolean;
}

export interface FilterCondition {
  propertyId: string;
  operator: 'eq' | 'neq' | 'gt' | 'lt' | 'gte' | 'lte' | 'contains' | 'in';
  value: unknown;
}

export interface AggregateVariableConfig {
  sourceVariableId: string;
  function: 'count' | 'sum' | 'avg' | 'min' | 'max' | 'distinct-count';
  propertyId?: string;
  groupBy?: string;
}

export interface ObjectPropertyVariableConfig {
  sourceVariableId: string;
  propertyId: string;
}

export interface SelectedObjectVariableConfig {
  sourceWidgetId: string; // widget that produces the selection
  objectTypeId: string;
}

export interface DerivedPropertyVariableConfig {
  sourceVariableId: string;
  derivedType: 'linked-property' | 'aggregation' | 'column-math' | 'function-backed';
  linkTypeId?: string;
  linkedPropertyId?: string;
  aggregateFunction?: 'count' | 'sum' | 'avg' | 'min' | 'max';
  aggregatePropertyId?: string;
  expression?: string;
  functionId?: string;
  functionParams?: Record<string, string>;
}

export interface FunctionVariableConfig {
  functionName: string;
  functionType: 'typescript' | 'python';
  inputVariableIds: string[];
  outputType: 'object-set' | 'aggregate' | 'string' | 'number' | 'boolean';
}

export interface StringVariableConfig {
  defaultValue?: string;
}

export interface NumberVariableConfig {
  defaultValue?: number;
  min?: number;
  max?: number;
}

export interface BooleanVariableConfig {
  defaultValue?: boolean;
}

export interface DateVariableConfig {
  defaultValue?: string;
}

export type VariableConfigUnion =
  | ObjectSetVariableConfig
  | FilteredObjectSetVariableConfig
  | AggregateVariableConfig
  | ObjectPropertyVariableConfig
  | SelectedObjectVariableConfig
  | DerivedPropertyVariableConfig
  | FunctionVariableConfig
  | StringVariableConfig
  | NumberVariableConfig
  | BooleanVariableConfig
  | DateVariableConfig;

// ===== Event =====
export interface WorkshopEvent {
  id: string;
  trigger: EventTrigger;
  effects: EventEffect[];
  condition?: EventCondition; // execute only when condition met
  order?: number; // execution order
}

export interface EventTrigger {
  type: TriggerType;
  sourceId?: string;
  config?: Record<string, unknown>;
}

export type TriggerType =
  | 'on-click'
  | 'on-change'
  | 'on-load'
  | 'on-timer'
  | 'on-layer-toggle'
  | 'on-app-open'
  | 'on-app-close'
  | 'on-row-select'
  | 'on-overlay-open'
  | 'on-overlay-close'
  | 'on-data-stale'
  | 'on-drop';

export type EventEffect =
  | { type: 'set-variable'; variableId: string; value: unknown; expression?: string }
  | { type: 'execute-action'; actionId: string; contextMapping: Record<string, string> }
  | { type: 'navigate'; target: 'page' | 'overlay' | 'url'; value: string }
  | { type: 'open-overlay'; overlayId: string }
  | { type: 'close-overlay'; overlayId: string }
  | { type: 'toggle-layer'; layerId: string }
  | { type: 'switch-theme'; theme: 'light' | 'dark' }
  | { type: 'switch-layout'; layoutId: string }
  | { type: 'refresh-variable'; variableId: string }
  | { type: 'refresh-all' }
  | { type: 'open-app'; appSlug: string }
  | { type: 'close-app' }
  | { type: 'send-to-aip'; agentId: string; promptTemplate: string }
  | { type: 'show-notification'; message: string; notificationType: 'success' | 'error' | 'warning' | 'info' }
  | { type: 'copy-to-clipboard'; variableId: string }
  | { type: 'execute-swrl'; ruleIds: string[] };

export interface EventCondition {
  variableId: string;
  operator: 'eq' | 'neq' | 'gt' | 'lt' | 'contains' | 'empty' | 'not-empty';
  value?: unknown;
}

// ===== Layer =====
export interface WorkshopLayer {
  id: string;
  name: string;
  description?: string;
  color: string;
  enabled: boolean;
  sourceType: 'production' | 'scenario' | 'simulation';
  // Scenario-specific
  scenarioId?: string;
  baseLayerId?: string;
  // Data staleness
  stalenessThreshold?: number; // seconds
  autoRefresh?: boolean;
  autoRefreshInterval?: number; // seconds
  lastRefreshedAt?: string;
}

// ===== Data Staleness =====
export interface DataStalenessConfig {
  enabled: boolean;
  threshold: number; // seconds before data considered stale
  autoRefresh: boolean;
  refreshInterval: number;
  showIndicator: boolean; // show staleness badge in UI
  onStale?: WorkshopEvent;
}

// ===== 条件 =====
export interface VisibilityRule {
  variableId: string;
  operator: 'eq' | 'neq' | 'gt' | 'lt' | 'contains' | 'empty' | 'not-empty' | 'in';
  value: unknown;
}

export interface ConditionalFormat {
  propertyId: string;
  operator: 'eq' | 'neq' | 'gt' | 'lt' | 'contains' | 'in' | 'between' | 'empty';
  value: unknown;
  value2?: unknown; // for 'between'
  style: {
    color?: string;
    backgroundColor?: string;
    fontWeight?: string;
    borderLeft?: string;
    icon?: string;
  };
}

// ===== Widget 默认配置 =====
export const WIDGET_DEFAULTS: Record<WidgetType, Partial<WidgetConfigUnion>> = {
  'object-table': { pageSize: 20, rowSelection: 'single', inlineEditable: false, enableColumnResize: true, enableRowExpand: false },
  'object-detail': { layout: 'vertical', properties: [], showLinkedObjects: false, enableNavigation: true },
  'metric-card': { format: 'number', showSparkline: false },
  'button-group': { buttons: [], layout: 'horizontal', isDropZone: false },
  'filter-bar': { searchEnabled: true, allowUserAddFilter: true, allowUserSaveView: false, collapsible: false, filters: [], updateVariableOnChange: false },
  'chart': { chartType: 'bar', height: 300, showLegend: true, showTooltip: true, interactive: true },
  'action-form': { displayMode: 'modal', submitLabel: '提交', cancelLabel: '取消' },
  'markdown-text': { content: '', enableVariableInterpolation: false },
  'text-input': { outputVariableId: '', multiline: false, rows: 1 },
  'number-input': { outputVariableId: '', step: 1 },
  'date-picker': { outputVariableId: '', pickerType: 'date' },
  'switch-input': { outputVariableId: '' },
  'enum-selector': { outputVariableId: '', options: [], allowClear: true, multiple: false, searchable: false },
  'string-selector': { inputVariableId: '', outputVariableId: '', displayPropertyId: '', allowClear: true, searchable: false },
  'image': { sourceType: 'url', fit: 'cover', clickAction: 'none' },
  'pivot-table': { inputVariableId: '', rows: [], columns: [], values: [], showRowTotals: true, showColumnTotals: true },
  'tabs': { tabs: [], tabPosition: 'top' },
  'map': { inputVariableId: '', latitudePropertyId: '', longitudePropertyId: '', mapType: 'point', height: 400, defaultZoom: 10, enableClustering: true, enablePopups: true },
  'gantt': { inputVariableId: '', startPropertyId: '', endPropertyId: '', labelPropertyId: '', height: 400, viewMode: 'week' },
  'graph': { inputVariableId: '', linkTypeIds: [], nodeLabelPropertyId: '', layout: 'force', height: 400, enablePhysics: true, enableZoom: true },
  'iframe': { url: '', height: 400, allowFullscreen: false, enableMessaging: false },
};

// ===== Widget 元信息 =====
export interface WidgetMeta {
  type: WidgetType;
  label: string;
  icon: string;
  description: string;
  category: 'data' | 'action' | 'display' | 'input' | 'navigation' | 'advanced';
}

export const WIDGET_META: WidgetMeta[] = [
  // Data
  { type: 'object-table', label: '对象表格', icon: 'TableOutlined', description: '展示对象实例列表，支持排序/筛选/行选择/内联编辑', category: 'data' },
  { type: 'object-detail', label: '对象详情', icon: 'ProfileOutlined', description: '展示单个对象的属性详情，支持关联对象遍历', category: 'data' },
  { type: 'pivot-table', label: '透视表', icon: 'PieChartOutlined', description: 'GroupBy + 多维聚合透视分析', category: 'data' },
  // Display
  { type: 'metric-card', label: '指标卡片', icon: 'DashboardOutlined', description: 'KPI 数值卡片，支持条件着色和趋势图', category: 'display' },
  { type: 'chart', label: '图表', icon: 'BarChartOutlined', description: '柱/折/饼/散点/热力/双轴图', category: 'display' },
  { type: 'markdown-text', label: '文本展示', icon: 'FileTextOutlined', description: 'Markdown 富文本，支持变量插值', category: 'display' },
  { type: 'image', label: '图片', icon: 'PictureOutlined', description: '展示图片/附件/媒体引用', category: 'display' },
  // Input
  { type: 'filter-bar', label: '筛选栏', icon: 'FilterOutlined', description: '多条件筛选，联动对象表格，支持保存筛选视图', category: 'input' },
  { type: 'text-input', label: '文本输入', icon: 'EditOutlined', description: '单行/多行文本输入，输出字符串变量', category: 'input' },
  { type: 'number-input', label: '数值输入', icon: 'NumberOutlined', description: '数值输入，支持范围和步长', category: 'input' },
  { type: 'date-picker', label: '日期选择', icon: 'CalendarOutlined', description: '日期/周/月/季度/年/范围选择器', category: 'input' },
  { type: 'switch-input', label: '开关', icon: 'ToggleOutlined', description: '布尔开关，输出 boolean 变量', category: 'input' },
  { type: 'enum-selector', label: '枚举选择器', icon: 'OrderedListOutlined', description: '从固定选项中选择，支持单选/多选/搜索', category: 'input' },
  { type: 'string-selector', label: '对象选择器', icon: 'AimOutlined', description: '从 ObjectSet 中选择单个对象', category: 'input' },
  // Action
  { type: 'button-group', label: '按钮组', icon: 'SwapOutlined', description: '操作按钮组，触发 Action/导航/事件', category: 'action' },
  { type: 'action-form', label: '操作表单', icon: 'FormOutlined', description: '基于 Action 参数自动生成表单，支持字段联动', category: 'action' },
  // Navigation
  { type: 'tabs', label: '标签页', icon: 'SwitcherOutlined', description: '标签页切换，组织多视图内容', category: 'navigation' },
  // Advanced
  { type: 'map', label: '地图', icon: 'EnvironmentOutlined', description: '地理空间可视化：点/热力/聚合/路径/多边形', category: 'advanced' },
  { type: 'gantt', label: '甘特图', icon: 'FieldTimeOutlined', description: '时间线甘特图，展示任务排期和依赖', category: 'advanced' },
  { type: 'graph', label: '关系图', icon: 'NodeIndexOutlined', description: '对象关系图，基于 Link Types 可视化', category: 'advanced' },
  { type: 'iframe', label: '内嵌页面', icon: 'GlobalOutlined', description: '嵌入外部 URL 页面/应用', category: 'advanced' },
];
