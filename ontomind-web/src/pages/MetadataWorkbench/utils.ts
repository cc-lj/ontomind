import type { AssetKey, AssetSource, AssetTreeNode, BreadcrumbItem } from './types';

/** 编码：source|catalogId|schemaId|assetId */
export function encodeAssetKey(source: AssetSource, catalogId: string, schemaId: string, assetId: string): string {
  return [source, catalogId, schemaId, assetId].join('|');
}

/** 解码 */
export function decodeAssetKey(key: string): AssetKey | null {
  const parts = key.split('|');
  if (parts.length < 4) return null;
  const [source, catalogId, schemaId, ...rest] = parts;
  const assetId = rest.join('|'); // assetId 内部可能包含 |
  if (!isValidSource(source)) return null;
  return { source, catalogId, schemaId, assetId };
}

/** 解析 schema 节点 key: "schema|source|catalogId|schemaId" */
export function decodeSchemaKey(key: string): { source: AssetSource; catalogId: string; schemaId: string } | null {
  const parts = key.split('|');
  if (parts.length < 4 || parts[0] !== 'schema') return null;
  const [, source, catalogId, ...rest] = parts;
  const schemaId = rest.join('|');
  if (!isValidSource(source)) return null;
  return { source, catalogId, schemaId };
}

/** 判断 key 是否为 Schema 节点 */
export function isSchemaKey(key: string): boolean {
  return key.startsWith('schema|');
}

/** 判断 key 是否为 Catalog 节点 */
export function isCatalogKey(key: string): boolean {
  return key.startsWith('catalog:');
}

function isValidSource(s: string): s is AssetSource {
  return ['mdp', 'datasource', 'ontology', 'knowledge-base', 'model', 'unstructured'].includes(s);
}

/**
 * 递归过滤树节点：关键字匹配 title 或 key
 * 如果子节点有匹配，父节点保留
 */
export function filterTree(nodes: AssetTreeNode[], keyword: string): AssetTreeNode[] {
  const kw = keyword.toLowerCase();
  return nodes.reduce<AssetTreeNode[]>((acc, node) => {
    const title = String(node.title || node.key).toLowerCase();
    if (title.includes(kw)) {
      acc.push(node);
    } else if (node.children) {
      const filtered = filterTree(node.children as AssetTreeNode[], kw);
      if (filtered.length > 0) {
        acc.push({ ...node, children: filtered });
      }
    }
    return acc;
  }, []);
}

/** 拼接显示名称：带子项计数 */
export function formatNodeTitle(name: string, count?: number): string {
  if (count !== undefined && count > 0) {
    return `${name} (${count})`;
  }
  return name;
}

/** 从 asset key 构建面包屑 */
export function buildBreadcrumb(
  assetKey: AssetKey | null,
  schemaInfo?: { source: AssetSource; catalogId: string; schemaId: string; schemaName?: string },
): BreadcrumbItem[] {
  const items: BreadcrumbItem[] = [];
  if (!assetKey && !schemaInfo) return items;

  const catalogName = assetKey?.catalogId === 'structured' ? '结构化数据'
    : assetKey?.catalogId === 'ontology' ? '本体模型'
    : assetKey?.catalogId === 'knowledge' ? '知识库'
    : assetKey?.catalogId === 'models' ? '模型管理'
    : schemaInfo?.catalogId || '';

  if (catalogName) {
    items.push({ label: catalogName });
  }
  if (schemaInfo?.schemaName || assetKey?.schemaId) {
    items.push({ label: schemaInfo?.schemaName || assetKey!.schemaId });
  }
  if (assetKey) {
    items.push({ label: assetKey.assetId });
  }
  return items;
}
