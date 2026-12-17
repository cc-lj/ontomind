import type { DataNode } from 'antd/es/tree';

/** 资产数据来源 */
export type AssetSource = 'mdp' | 'datasource' | 'ontology' | 'knowledge-base' | 'model' | 'unstructured';

/** 资产类型 */
export type AssetType = 'table' | 'object_type' | 'link_type' | 'rule' | 'knowledge_base' | 'model' | 'file' | 'folder';

/** 编码后的 Key 解析结果 */
export interface AssetKey {
  source: AssetSource;
  catalogId: string;
  schemaId: string;
  assetId: string;
}

/** 统一资产模型 */
export interface UnifiedAsset {
  key: string;
  name: string;
  type: AssetType;
  source: AssetSource;
  catalogName: string;
  schemaName?: string;
  /** 附加的原始元数据，方便组件按需取用 */
  metadata: Record<string, any>;
}

/** 统计信息 */
export interface AssetStatistics {
  columnCount?: number;
  rowCount?: number;
  tripleCount?: number;
  instanceCount?: number;
  propertyCount?: number;
  objectTypeCount?: number;
  linkTypeCount?: number;
  ruleCount?: number;
  createdAt?: string;
  updatedAt?: string;
}

/** 列 / 属性定义 */
export interface AssetColumn {
  name: string;
  type: string;
  nullable?: boolean;
  comment?: string;
  tags: string[];
}

/** 键值对 */
export interface KeyValuePair {
  key: string;
  value: string;
}

/** 统一资产详情（选中资产后加载） */
export interface UnifiedDetail {
  asset: UnifiedAsset;
  statistics: AssetStatistics;
  tags: string[];
  classification?: string;
  domain?: string;
  owner?: string;
  description?: string;
  columns: AssetColumn[];
  sampleData: Record<string, any>[];
  properties: KeyValuePair[];
  /** 保留原始数据以便组件做定制渲染 */
  raw?: any;
}

/** Schema 级别汇总 */
export interface SchemaSummary {
  name: string;
  source: AssetSource;
  catalogName: string;
  /** 按资产类型分组 */
  groups: SchemaAssetGroup[];
  totalCount: number;
}

export interface SchemaAssetGroup {
  type: AssetType;
  label: string;
  assets: { key: string; name: string; remarks?: string; primaryKey?: string[]; foreignKeys?: Array<{ column: string; targetTable: string; targetColumn: string }> }[];
  count: number;
}

/** 面包屑项 */
export interface BreadcrumbItem {
  label: string;
  key?: string;
  onClick?: () => void;
}

/** antd Tree 节点扩展 */
export interface AssetTreeNode extends DataNode {
  assetKey?: AssetKey;
  assetType?: AssetType;
  /** 子树数量，用于显示统计 */
  count?: number;
  /** 是否可删除 */
  deletable?: boolean;
  /** 原始数据 */
  raw?: any;
}

/** 搜索结果项 */
export interface SearchResult {
  key: string;
  name: string;
  type: AssetType;
  source: AssetSource;
  catalogName: string;
  schemaName?: string;
}
