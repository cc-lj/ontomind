import { useState, useCallback, useEffect, useRef } from 'react';
import { Typography, Space, Tag, Spin, Card, Tree, Empty, Tabs, Table, Input, Descriptions, Row, Col, Statistic, Button, Breadcrumb, Popconfirm, Modal, Checkbox, message } from 'antd';
import {
  ReloadOutlined, SearchOutlined, AppstoreOutlined, TableOutlined,
  EyeOutlined, InfoCircleOutlined, DatabaseOutlined,
  FolderOutlined, CloudServerOutlined, FileOutlined,
  DeleteOutlined, HomeOutlined, EditOutlined,
  CheckOutlined, CloseOutlined, ClockCircleOutlined,
  SyncOutlined, ArrowLeftOutlined, ArrowRightOutlined,
} from '@ant-design/icons';
import type { DataNode } from 'antd/es/tree';
import { getMdpNamespaces, getMdpTables, getMdpTableDetail, updateMdpTags, refreshMdpCatalog, searchMdpAssets } from '@/api/mdp';
import { getDataSourceList, discoverTableSummaries, queryTableData, getTableSchema, savePkOverride, deletePkOverride } from '@/api/datasource';

const { Title, Text, Paragraph } = Typography;
const { TextArea } = Input;

// ==================== 单文件实现，避免模块加载问题 ====================

interface ForeignKeyRelation {
  column: string;
  targetTable: string;
  targetColumn: string;
}

type AssetSource = 'mdp' | 'datasource' | 'unstructured';
type AssetType = 'table' | 'file' | 'folder';

interface TreeNodeData extends DataNode {
  _source?: AssetSource;
  _catalogId?: string;
  _schemaId?: string;
  _assetId?: string;
  _assetType?: AssetType;
  _deletable?: boolean;
  _schemaRaw?: any;
  _tableSchema?: string;  // 数据库 schema（PostgreSQL 等需要）
  _schemaName?: string;   // 数据库/命名空间显示名（如数据源名），避免展示 UUID
}

interface DetailData {
  name: string; source: AssetSource; type: AssetType;
  schemaName?: string; catalogName?: string;
  columns: { name: string; type: string; comment: string; tags: string[] }[];
  sampleData: Record<string, any>[];
  statistics: Record<string, any>;
  tags: string[]; classification?: string; domain?: string; owner?: string; description?: string;
  properties: { key: string; value: string }[];
  primaryKey?: string[];
  /** 主键来源：auto=自动识别；override=手工覆盖；override-stale=手工覆盖但源库已变化 */
  pkSource?: string;
  foreignKeys?: ForeignKeyRelation[];
  raw?: any;
}

// 右侧「库/命名空间/文件夹 → 分页列表」视图状态
interface ListView {
  source: 'datasource' | 'mdp' | 'unstructured';
  schemaId: string;
  schemaName: string;
  catalogId: string;
  itemType: 'table' | 'file';
  itemLabel: string;
  folderPath?: string;
  page: number;
  pageSize: number;
  keyword: string;
  total: number;
  items: any[];
  loading: boolean;
}

// 页内钻取导航历史条目（用于后退/前进重放）
type NavEntry =
  | { kind: 'root' }
  | { kind: 'list'; source: AssetSource; catalogId: string; schemaId: string; schemaName: string; folderPath?: string }
  | { kind: 'detail'; source: AssetSource; catalogId: string; schemaId: string; assetId: string; schemaName?: string; tableSchema?: string };

function encKey(s: AssetSource, cat: string, sch: string, id: string) { return `${s}|${cat}|${sch}|${id}`; }
function decKey(k: string) { const p = k.split('|'); if (p.length < 4) return null; const [s, c, sch, ...r] = p; return { source: s as AssetSource, catalogId: c, schemaId: sch, assetId: r.join('|') }; }
function isSchemaKey(k: string) { return k.startsWith('schema|'); }
function isCatalogKey(k: string) { return k.startsWith('catalog:'); }
function formatFileSize(bytes?: number): string {
  if (!bytes || bytes === 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const i = Math.floor(Math.log(bytes) / Math.log(1024));
  return `${(bytes / Math.pow(1024, i)).toFixed(i > 0 ? 1 : 0)} ${units[i]}`;
}

// 递归统计节点总数（用于目录标题计数）
function countTreeNodes(nodes: TreeNodeData[]): number {
  return nodes.reduce((s, n) => s + 1 + (n.children ? countTreeNodes(n.children as TreeNodeData[]) : 0), 0);
}

export default function MetadataWorkbenchPage() {
  const [treeData, setTreeData] = useState<TreeNodeData[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadingSections, setLoadingSections] = useState<string[]>(['结构化数据']);
  const [selectedKey, setSelectedKey] = useState<string | null>(null);
  const [detail, setDetail] = useState<DetailData | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [searchVal, setSearchVal] = useState('');
  const [searchResults, setSearchResults] = useState<any[]>([]);
  const [showSearch, setShowSearch] = useState(false);
  const [searching, setSearching] = useState(false);
  const [editingDesc, setEditingDesc] = useState(false);
  const [editDescVal, setEditDescVal] = useState('');
  const [savingDesc, setSavingDesc] = useState(false);
  const [editingPk, setEditingPk] = useState(false);
  const [pkEditCols, setPkEditCols] = useState<string[]>([]);
  const [pkSaving, setPkSaving] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [activeTab, setActiveTab] = useState('overview');
  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewLoaded, setPreviewLoaded] = useState(false);
  const [list, setList] = useState<ListView | null>(null);
  const [expandedKeys, setExpandedKeys] = useState<React.Key[]>(['catalog:structured', 'catalog:unstructured']);
  const listRef = useRef<ListView | null>(null);
  // 页内钻取导航历史（后退/前进）
  const historyRef = useRef<NavEntry[]>([{ kind: 'root' }]);
  const historyIndexRef = useRef(0);
  const skipRecordRef = useRef(false);
  const [navButtons, setNavButtons] = useState<{ back: boolean; forward: boolean }>({ back: false, forward: false });
  const listSearchTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const searchTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  // 树加载完成前点击的搜索表结果，先挂起，待树就绪后再物化到树
  const pendingMaterializeRef = useRef<any>(null);

  useEffect(() => { listRef.current = list; }, [list]);


  // ---- 加速：并行加载 + 增量渲染 ----
  const treeMapRef = useRef<Map<string, TreeNodeData[]>>(new Map());
  // 记录最近一次选中的 key，用于丢弃快速连点导致的陈旧异步回填
  const selectedKeyRef = useRef<string | null>(null);

  const loadTree = useCallback(async () => {
    setLoading(true);
    treeMapRef.current.clear();

    // 工具：将某个目录的数据写入并立即刷新树
    const emitCatalog = (catalogKey: string, title: string, icon: React.ReactNode, children: TreeNodeData[], sectionLabel: string) => {
      if (children.length === 0) {
        setLoadingSections(prev => prev.filter(s => s !== sectionLabel));
        return;
      }
      const childCount = countTreeNodes(children);
      const catalog: TreeNodeData = {
        title: `${title} (${childCount})`,
        key: catalogKey, icon, children, selectable: false,
      };
      treeMapRef.current.set(catalogKey, [catalog]);
      const order = ['catalog:structured', 'catalog:unstructured'];
      const merged = order.flatMap(k => treeMapRef.current.get(k) || []);
      setTreeData(merged);
      setLoadingSections(prev => prev.filter(s => s !== sectionLabel));
    };

    // 三个数据源完全并行启动
    const loaders = [

      // === 结构化数据（只列数据库/命名空间，表列表点选后在右侧按需加载） ===
      (async () => {
        const children: TreeNodeData[] = [];
        // 数据源和 MDP 命名空间并行请求
        const [dsResult, mdpResult] = await Promise.allSettled([
          getDataSourceList({ size: 200 }).catch(() => null),
          getMdpNamespaces().catch(() => null),
        ]);

        // 解析 MDP 命名空间列表
        const nsRes: any = mdpResult.status === 'fulfilled' ? mdpResult.value : null;
        const rawNss = nsRes?.data?.data || nsRes?.data || [];
        const allNss: any[] = Array.isArray(rawNss) ? rawNss : [];

        // 数据源：树里只放「库」节点，表列表点选后到右侧加载，避免整库表物化成树节点拖慢渲染
        const dsList: any = dsResult.status === 'fulfilled' ? dsResult.value : null;
        const sources: any[] = dsList?.data?.content || dsList?.content || (Array.isArray(dsList) ? dsList : Array.isArray(dsList?.data) ? dsList.data : []);
        for (const ds of sources) {
          children.push({
            title: ds.name, key: `schema|datasource|structured|${ds.id}`,
            icon: <FolderOutlined />, isLeaf: false, selectable: true, children: [],
            _source: 'datasource' as AssetSource, _catalogId: 'structured', _schemaId: ds.id, _schemaName: ds.name,
            _schemaRaw: { dsId: ds.id, dsName: ds.name },
          } as TreeNodeData);
        }

        // MDP 非 datasource 命名空间（如本体等，排除已展示类型）
        const EXCLUDED_TYPES = new Set(['files', 'ontologies', 'knowledge_bases']);
        const nss = allNss.filter((ns: any) => !ns.type || !EXCLUDED_TYPES.has(ns.type))
          .filter((ns: any) => !String(ns.name || '').startsWith('datasource_'));
        for (const ns of nss) {
          children.push({
            title: ns.display || ns.name, key: `schema|mdp|structured|${ns.name}`,
            icon: <FolderOutlined />, isLeaf: false, selectable: true, children: [],
            _source: 'mdp' as AssetSource, _catalogId: 'structured', _schemaId: ns.name, _schemaName: ns.display || ns.name,
            _schemaRaw: { ns: ns.name },
          } as TreeNodeData);
        }

        if (children.length > 0) {
          children.sort((a, b) => String(a.title).localeCompare(String(b.title)));
          emitCatalog('catalog:structured', '结构化数据', <DatabaseOutlined />, children, '结构化数据');
        }
      })(),

      // === 非结构化文件（只列文件夹，文件点选后在右侧按需加载） ===
      (async () => {
        const children: TreeNodeData[] = [];
        try {
          const mod = await import('@/api/fileUpload').catch(() => null);
          if (!mod) return;
          const folderArr: any[] = await mod.listFolders().catch(() => []);
          if (!Array.isArray(folderArr) || folderArr.length === 0) return;

          // 构建原始数据查询表：path → folder
          const folderByPath = new Map<string, any>();
          for (const f of folderArr) {
            folderByPath.set(f.path || '', f);
          }

          // 构建文件夹节点（只列文件夹，不物化文件）
          const nodeById = new Map<string, TreeNodeData>();
          for (const f of folderArr) {
            nodeById.set(f.id, {
              title: f.name, key: `schema|unstructured|unstructured|${f.id}`,
              icon: <FolderOutlined />, selectable: true,
              _source: 'unstructured' as AssetSource, _catalogId: 'unstructured', _schemaId: f.id,
              _schemaName: f.name, _schemaRaw: { folderId: f.id, folderPath: f.path || '' },
              children: [],
            });
          }

          // 文件夹父子关系：用原始数据的 parentPath → path 匹配
          const rootNodes: TreeNodeData[] = [];
          for (const f of folderArr) {
            const node = nodeById.get(f.id)!;
            const parent = folderByPath.get(f.parentPath || '');
            if (parent && nodeById.has(parent.id) && parent.id !== f.id) {
              const pNode = nodeById.get(parent.id)!;
              if (!pNode.children) pNode.children = [];
              pNode.children.push(node);
            } else {
              rootNodes.push(node);
            }
          }

          // 无子文件夹的节点标记为叶子，便于树渲染
          for (const node of nodeById.values()) {
            if (node.children && node.children.length === 0) {
              node.children = undefined;
              node.isLeaf = true;
            }
          }
          rootNodes.sort((a, b) => String(a.title).localeCompare(String(b.title)));
          children.push(...rootNodes);
        } catch { /* 静默跳过 */ }
        if (children.length > 0) emitCatalog('catalog:unstructured', '非结构化文件', <FolderOutlined />, children, '非结构化文件');
      })(),
    ];

    // 等所有 loader 完成后再关 loading（但树已增量显示了）
    await Promise.allSettled(loaders);
    setLoading(false);
  }, []);

  useEffect(() => { loadTree(); }, [loadTree]);

  // ---- 手动触发 Polaris 元数据扫描 ----
  const handleSync = useCallback(async () => {
    setSyncing(true);
    try {
      await refreshMdpCatalog();
      message.success('元数据扫描已触发，稍后刷新页面查看最新结果');
    } catch {
      message.error('触发扫描失败');
    } finally {
      setSyncing(false);
    }
  }, []);

  // ---- 分页加载库/命名空间/文件夹下的表（文件）列表 ----
  const fetchList = useCallback(async (lv: ListView, page: number, keyword: string, pageSize: number) => {
    setList(prev => (prev && prev.schemaId === lv.schemaId) ? { ...prev, page, keyword, pageSize, loading: true } : prev);
    try {
      if (lv.source === 'datasource') {
        const res = await discoverTableSummaries(lv.schemaId, { page, size: pageSize, keyword: keyword || undefined }).catch(() => null);
        const content = (res?.content || []) as any[];
        const total = res?.totalElements ?? content.length;
        const items = content.map((t: any) => ({
          key: encKey('datasource', lv.catalogId, lv.schemaId, t.tableName || t.name),
          name: t.schema ? `${t.schema}.${t.tableName || t.name}` : (t.tableName || t.name),
          remarks: t.remarks || '',
          primaryKey: t.primaryKey || [],
          foreignKeys: t.foreignKeys || [],
          schemaName: lv.schemaName,
          tableSchema: t.schema as string | undefined,
        }));
        setList(prev => (prev && prev.schemaId === lv.schemaId) ? { ...prev, items, total, loading: false } : prev);
      } else if (lv.source === 'mdp') {
        const tRes: any = await getMdpTables(lv.schemaId).catch(() => ({ data: { data: [] } }));
        const all = (tRes?.data?.data || []) as any[];
        const kw = keyword.trim().toLowerCase();
        const filtered = kw ? all.filter((t: any) => String(t.name || '').toLowerCase().includes(kw)) : all;
        const start = page * pageSize;
        const items = filtered.slice(start, start + pageSize).map((t: any) => ({
          key: encKey('mdp', lv.catalogId, lv.schemaId, t.name),
          name: t.name, remarks: '', primaryKey: [], foreignKeys: [], schemaName: lv.schemaName, tableSchema: undefined,
        }));
        setList(prev => (prev && prev.schemaId === lv.schemaId) ? { ...prev, items, total: filtered.length, loading: false } : prev);
      } else {
        const folderPath = lv.folderPath || lv.schemaId;
        const mod = await import('@/api/fileUpload').catch(() => null);
        const all = (mod ? await mod.listFileUploads(folderPath).catch(() => [] as any[]) : []) as any[];
        const kw = keyword.trim().toLowerCase();
        const filtered = kw ? all.filter((f: any) => String(f.originalFilename || f.filename || f.id).toLowerCase().includes(kw)) : all;
        const start = page * pageSize;
        const items = filtered.slice(start, start + pageSize).map((f: any) => ({
          key: encKey('unstructured', lv.catalogId, lv.schemaId, f.id),
          name: f.originalFilename || f.filename || f.id, remarks: '', primaryKey: [], foreignKeys: [], schemaName: lv.schemaName, tableSchema: undefined,
        }));
        setList(prev => (prev && prev.schemaId === lv.schemaId) ? { ...prev, items, total: filtered.length, loading: false } : prev);
      }
    } catch {
      setList(prev => (prev && prev.schemaId === lv.schemaId) ? { ...prev, loading: false } : prev);
    }
  }, []);

  // ---- 列表关键字过滤（防抖 300ms，回到第一页重新加载） ----
  const onListKeywordChange = useCallback((val: string) => {
    setList(prev => (prev ? { ...prev, keyword: val } : prev));
    if (listSearchTimer.current) clearTimeout(listSearchTimer.current);
    listSearchTimer.current = setTimeout(() => {
      const lv = listRef.current;
      if (lv) fetchList(lv, 0, val, lv.pageSize);
    }, 300);
  }, [fetchList]);

  // ---- 页内钻取历史记录 ----
  const updateNavButtons = useCallback(() => {
    const idx = historyIndexRef.current;
    setNavButtons({ back: idx > 0, forward: idx < historyRef.current.length - 1 });
  }, []);

  const recordNav = useCallback((entry: NavEntry) => {
    if (skipRecordRef.current) return; // 后退/前进重放时不重复入栈
    const h = historyRef.current;
    const idx = historyIndexRef.current;
    const next = h.slice(0, idx + 1);
    next.push(entry);
    historyRef.current = next;
    historyIndexRef.current = next.length - 1;
    updateNavButtons();
  }, [updateNavButtons]);

  // ---- 选中处理 ----
  const handleSelect = useCallback(async (_keys: any[], info: any) => {
    const node = info.node as TreeNodeData;
    if (!node || node.selectable === false) return;
    const key = node.key as string;
    setSelectedKey(key);
    selectedKeyRef.current = key;
    setActiveTab('overview');
    setPreviewLoaded(false);
    setPreviewLoading(false);

    if (isSchemaKey(key)) {
      // 库/命名空间/文件夹：表（文件）列表点选后按需分页加载，不物化进树
      const source = node._source || 'datasource';
      const schemaId = node._schemaId || '';
      const schemaName = node._schemaName || schemaId;
      const catalogId = node._catalogId || 'structured';
      if (!schemaId) { setDetailLoading(false); setDetail(null); return; }
      recordNav({ kind: 'list', source, catalogId, schemaId, schemaName, folderPath: (node._schemaRaw as any)?.folderPath });

      const itemType = source === 'unstructured' ? 'file' : 'table';
      const itemLabel = source === 'unstructured' ? '文件' : '表';
      const lv: ListView = {
        source, schemaId, schemaName, catalogId, itemType, itemLabel,
        folderPath: (node._schemaRaw as any)?.folderPath,
        page: 0, pageSize: 100, keyword: '', total: 0, items: [], loading: true,
      };
      setList(lv);
      setDetail(null);
      setDetailLoading(false);
      fetchList(lv, 0, '', 100);
      return;
    }

    if (isCatalogKey(key)) return;

    // 叶子节点：加载详情
    const dk = decKey(key);
    if (!dk) return;
    recordNav({ kind: 'detail', source: dk.source, catalogId: dk.catalogId, schemaId: dk.schemaId, assetId: dk.assetId, schemaName: node._schemaName || dk.schemaId, tableSchema: node._tableSchema });
    setList(null);
    setDetailLoading(true);
    setDetail(null);
    try {
      let d: DetailData = { name: dk.assetId, source: dk.source, type: 'table', columns: [], sampleData: [], statistics: {}, tags: [], properties: [], schemaName: node._schemaName || dk.schemaId, catalogName: dk.catalogId === 'structured' ? '结构化数据' : '非结构化文件' };

      if (dk.source === 'mdp') {
        const res: any = await getMdpTableDetail(dk.schemaId, dk.assetId);
        const raw = res?.data?.data || {};
        const props = raw.properties || {};
        d.columns = (raw.columns || []).map((c: any) => ({ name: c.name, type: c.type, comment: c.comment || '', tags: c.tags || [] }));
        d.sampleData = (raw.sample_data || []).slice(0, 100);
        d.statistics = { columnCount: d.columns.length, rowCount: raw.row_count || d.sampleData.length };
        d.tags = props.tags || [];
        d.classification = props.classification || '';
        d.domain = props.domain || '';
        d.owner = props.owner || '';
        d.description = props.description || '';
        d.primaryKey = raw.primary_key || [];
        d.foreignKeys = raw.foreign_keys || [];
        d.properties = Object.entries(props).filter(([_, v]) => typeof v !== 'object' || v === null).map(([k, v]) => ({ key: k, value: String(v ?? '') }));
        d.raw = raw;
      } else if (dk.source === 'datasource') {
        try {
          const tableSchema = node._tableSchema || undefined;
          // 首次仅拉取元数据（表结构/列信息），不抽样数据；
          // 数据预览改为用户点击「数据预览」Tab 时再按需 queryTableData 抽样，
          // 避免进入表详情即触达远端大表拖慢交互。
          const schema = await getTableSchema(dk.schemaId, dk.assetId, tableSchema).catch(() => null);
          d.columns = (schema?.columns || []).map((c: any) => ({
            name: c.name, type: c.type || '', comment: c.comment || '', tags: c.tags || [],
          }));
          // 记录抽样所需的上下文，供「数据预览」Tab 按需加载
          (d as any)._tableSchema = tableSchema;
          (d as any)._dsId = dk.schemaId;
          (d as any)._assetId = dk.assetId;
          // 行数：不在详情阶段 COUNT(*)，数据预览按需抽样。
          d.statistics = { columnCount: d.columns.length };
          d.description = schema?.remarks || '';
          d.primaryKey = schema?.primaryKey || [];
          d.pkSource = (schema as any)?.pkSource || 'auto';
          d.foreignKeys = schema?.foreignKeys || [];

          // 补充 datasource 技术属性（schema名、主键等）
          if (schema) {
            const techProps: { key: string; value: string }[] = [];
            if (schema.schema) techProps.push({ key: 'schema', value: schema.schema });
            if (schema.primaryKey?.length > 0) techProps.push({ key: 'primaryKey', value: schema.primaryKey.join(', ') });
            if (schema.virtualTableId) techProps.push({ key: 'virtualTableId', value: schema.virtualTableId });
            d.properties.push(...techProps);
          }
        } catch (_) { /* ok */ }

        // 异步补充 MDP 业务元数据（标签、分级、领域、负责人），不阻塞主流程；
        // propertiesOnly=true 只取 Polaris 业务属性，跳过 server 兜底列信息与预览，避免慢请求
        const mdpNs = `datasource_${dk.schemaId}`;
        const assetId = dk.assetId;
        getMdpTableDetail(mdpNs, assetId, true).then((mdpRes) => {
          const mdpData = mdpRes?.data?.data;
          if (!mdpData) return;
          const mdpProps = mdpData.properties || {};
          const businessKeys = new Set(['tags', 'classification', 'domain', 'owner', 'description']);
          setDetail((prev) => {
            if (!prev || prev.name !== assetId) return prev;
            return {
              ...prev,
              tags: mdpProps.tags || [],
              classification: mdpProps.classification || '',
              domain: mdpProps.domain || '',
              owner: mdpProps.owner || '',
              // 仅当核心数据源没有描述时，才用 MDP 的描述
              description: prev.description || mdpProps.description || '',
              properties: [
                ...prev.properties,
                ...Object.entries(mdpProps)
                  .filter(([k, v]) => !businessKeys.has(k) && (typeof v !== 'object' || v === null))
                  .map(([k, v]) => ({ key: k, value: String(v ?? '') })),
              ],
            };
          });
        }).catch(() => {});
      } else if (dk.source === 'unstructured') {
        d.type = 'file';
        d.catalogName = '非结构化文件';
        d.properties = [
          { key: '文件ID', value: dk.assetId },
          { key: '所属文件夹', value: dk.schemaId },
        ];
        // 按 ID 拉取文件完整记录，替换 UUID 展示为真实文件名/文件夹路径
        try {
          const mod = await import('@/api/fileUpload').catch(() => null);
          if (mod) {
            let fileRecord: any = null;
            try { fileRecord = await mod.getFileUpload(dk.assetId); } catch { fileRecord = null; }
            // 兜底：单条接口不可用时跨文件夹全量查找（覆盖子文件夹文件）
            if (!fileRecord) {
              const allFiles = await mod.listAllCompletedFiles().catch(() => [] as any[]);
              fileRecord = (allFiles || []).find((uf: any) => uf.id === dk.assetId) || null;
            }
            if (fileRecord) {
              const fileName = fileRecord.originalFilename || fileRecord.filename || fileRecord.id;
              const folderPath = fileRecord.tenantId || dk.schemaId;
              // 所属文件夹优先展示文件夹名（末段），兜底展示完整路径
              let folderDisplay = folderPath;
              try {
                const folders = await mod.listFolders().catch(() => [] as any[]);
                const folder = (folders || []).find((f: any) => f.path === folderPath);
                if (folder?.name) folderDisplay = folder.name;
              } catch { /* keep path */ }
              d.name = fileName;
              d.schemaName = folderDisplay;
              d.raw = fileRecord;
              d.properties = [
                { key: '文件ID', value: fileRecord.id },
                { key: '所属文件夹', value: folderPath },
                { key: '文件名', value: fileName },
                { key: '大小', value: fileRecord.fileSize != null ? formatFileSize(fileRecord.fileSize) : '-' },
                { key: '类型', value: fileRecord.fileType || '-' },
                { key: '创建时间', value: fileRecord.createdAt || '-' },
              ];
              if (fileRecord.storageType) d.properties.push({ key: '存储方式', value: fileRecord.storageType });
            }
          }
        } catch (_) { /* ok */ }
      }
      // 仅当期间没有选中其它资产时才回填，避免快速连点 A→B 时 A 的旧结果覆盖 B
      if (selectedKeyRef.current === key) setDetail(d);
    } catch {
      if (selectedKeyRef.current === key) message.error('加载详情失败');
    } finally {
      if (selectedKeyRef.current === key) setDetailLoading(false);
    }
  }, [fetchList, recordNav]);

  // ---- 数据预览按需抽样：点击「数据预览」Tab 时才 queryTableData，避免进入详情即查远端大表 ----
  const loadSampleData = useCallback(async () => {
    if (!detail || detail.source !== 'datasource' || previewLoaded || previewLoading) return;
    const dsId = (detail as any)._dsId as string | undefined;
    const assetId = (detail as any)._assetId as string | undefined;
    if (!dsId || !assetId) return;
    const tableSchema = (detail as any)._tableSchema as string | undefined;
    const keyAtStart = selectedKeyRef.current;
    setPreviewLoading(true);
    try {
      // count=false 跳过 COUNT(*) 全表扫描，仅抽样 100 行
      const td = await queryTableData(dsId, assetId, tableSchema, 0, 100, false).catch(() => null);
      const rows = (td?.rows || []).slice(0, 100);
      // 仅当期间未切换到其它资产时才回填，避免 A 的抽样覆盖 B、或 previewLoaded 错乱
      if (selectedKeyRef.current !== keyAtStart) return;
      setDetail(prev => (prev && (prev as any)._assetId === assetId)
        ? { ...prev, sampleData: rows } : prev);
      setPreviewLoaded(true);
    } catch { /* ignore */ }
    finally {
      if (selectedKeyRef.current === keyAtStart) setPreviewLoading(false);
    }
  }, [detail, previewLoaded, previewLoading]);

  const handleTabChange = useCallback((key: string) => {
    setActiveTab(key);
    if (key === 'preview') loadSampleData();
  }, [loadSampleData]);

  // ---- 回根目录（作为一条历史记录，前进可返回） ----
  const navigateRoot = useCallback(() => {
    recordNav({ kind: 'root' });
    selectedKeyRef.current = null;
    setDetail(null);
    setDetailLoading(false);
    setList(null);
    setSelectedKey(null);
    setActiveTab('overview');
    setPreviewLoading(false);
    setPreviewLoaded(false);
  }, [recordNav]);

  // ---- 后退/前进：按历史条目重放钻取视图 ----
  const replayEntry = useCallback((entry: NavEntry) => {
    if (entry.kind === 'root') {
      selectedKeyRef.current = null;
      setDetail(null);
      setDetailLoading(false);
      setList(null);
      setSelectedKey(null);
      setActiveTab('overview');
      setPreviewLoading(false);
      setPreviewLoaded(false);
      return;
    }
    if (entry.kind === 'list') {
      handleSelect([], { node: {
        key: `schema|${entry.source}|${entry.catalogId}|${entry.schemaId}`,
        selectable: true,
        _source: entry.source, _catalogId: entry.catalogId, _schemaId: entry.schemaId,
        _schemaName: entry.schemaName,
        _schemaRaw: entry.folderPath != null ? { folderPath: entry.folderPath } : undefined,
      } as unknown as TreeNodeData });
      return;
    }
    handleSelect([], { node: {
      key: encKey(entry.source, entry.catalogId, entry.schemaId, entry.assetId),
      selectable: true,
      _schemaName: entry.schemaName,
      _tableSchema: entry.tableSchema,
    } as unknown as TreeNodeData });
  }, [handleSelect]);

  const goBack = useCallback(() => {
    const idx = historyIndexRef.current;
    if (idx <= 0) return;
    historyIndexRef.current = idx - 1;
    updateNavButtons();
    skipRecordRef.current = true;
    try { replayEntry(historyRef.current[idx - 1]); }
    finally { skipRecordRef.current = false; }
  }, [updateNavButtons, replayEntry]);

  const goForward = useCallback(() => {
    const idx = historyIndexRef.current;
    if (idx >= historyRef.current.length - 1) return;
    historyIndexRef.current = idx + 1;
    updateNavButtons();
    skipRecordRef.current = true;
    try { replayEntry(historyRef.current[idx + 1]); }
    finally { skipRecordRef.current = false; }
  }, [updateNavButtons, replayEntry]);

  // ---- 搜索：后端跨资产全文搜索（Iceberg/Polaris 目录，非前端树遍历） ----
  const handleSearch = useCallback((val: string) => {
    setSearchVal(val);
    if (searchTimer.current) clearTimeout(searchTimer.current);
    if (!val || val.trim().length < 2) { setSearchResults([]); setShowSearch(false); setSearching(false); return; }
    setSearching(true);
    setShowSearch(true);
    searchTimer.current = setTimeout(async () => {
      try {
        const res: any = await searchMdpAssets(val.trim());
        const data = res?.data?.data || res?.data || [];
        const arr = Array.isArray(data) ? data : [];
        const results = arr.map((item: any) => {
          const type = item.type; // 'namespace' | 'table' | 'folder' | 'file'
          const ns = item.namespace || '';
          const name = item.name || '';
          const display = item.display || name; // datasource_* 命名空间后端已解析显示名
          const isDs = String(ns).startsWith('datasource_');
          const dsId = isDs ? String(ns).slice('datasource_'.length) : String(ns);
          if (type === 'folder') {
            // 非结构化文件夹 → 选中对应树节点，右侧展示文件列表
            const folderId = item.id || name;
            return {
              title: name,
              key: `schema|unstructured|unstructured|${folderId}`,
              _source: 'unstructured' as AssetSource,
              _catalogId: 'unstructured',
              _schemaId: folderId,
              _schemaName: name,
              _schemaRaw: { folderId, folderPath: item.path || '' },
              type: '文件夹',
            };
          }
          if (type === 'file') {
            // 非结构化文件 → 打开文件详情（按文件 ID 拉取完整记录）
            const fid = item.id || name;
            const folder = item.folder || 'default';
            return {
              title: name,
              key: encKey('unstructured', 'unstructured', folder, fid),
              _source: 'unstructured' as AssetSource,
              _catalogId: 'unstructured',
              _schemaId: folder,
              _schemaName: folder,
              _schemaRaw: undefined,
              type: '文件',
            };
          }
          if (type === 'namespace') {
            // 命名空间（库）结果 → 选中对应树节点，右侧展示表列表
            return {
              title: display,
              key: `schema|${isDs ? 'datasource' : 'mdp'}|structured|${isDs ? dsId : ns}`,
              _source: isDs ? 'datasource' : 'mdp',
              _catalogId: 'structured',
              _schemaId: isDs ? dsId : ns,
              _schemaName: display,
              _schemaRaw: isDs ? { dsId, dsName: display } : { ns },
              type: '库',
            };
          }
          // 表结果 → datasource_* 命名空间走 JDBC 详情（Java server，含列/主外键），其余走 Iceberg 目录详情
          if (isDs) {
            return {
              title: name,
              key: encKey('datasource', 'structured', dsId, name),
              _source: 'datasource' as AssetSource,
              _catalogId: 'structured',
              _schemaId: dsId,
              _schemaName: display,
              _schemaRaw: { dsId, dsName: display },
              _tableSchema: item.schema,
              type: '表',
            };
          }
          return {
            title: name,
            key: encKey('mdp', 'structured', ns, name),
            _source: 'mdp' as AssetSource,
            _catalogId: 'structured',
            _schemaId: ns,
            _schemaName: display,
            _schemaRaw: undefined,
            type: '表',
          };
        });
        setSearchResults(results.slice(0, 20));
      } catch {
        setSearchResults([]);
      } finally {
        setSearching(false);
      }
    }, 300);
  }, []);

  // ---- 将搜索命中的表挂到树对应库节点下并展开选中，使树内可直接选中搜索的表 ----
  const materializeAndSelectTable = useCallback((item: any) => {
    const parentKey = `schema|${item._source}|${item._catalogId}|${item._schemaId}`;
    const nodeKey = item.key as string;

    const tableNode: TreeNodeData = {
      key: nodeKey,
      title: item.title,
      icon: <TableOutlined />,
      isLeaf: true,
      selectable: true,
      _source: item._source,
      _catalogId: item._catalogId,
      _schemaId: item._schemaId,
      _schemaName: item._schemaName,
      _schemaRaw: item._schemaRaw,
      _tableSchema: item._tableSchema,
    } as unknown as TreeNodeData;

    // 挂到父库/命名空间节点下（已存在则不重复挂）
    setTreeData(prev => prev.map(catalog => {
      const children = (catalog.children || []) as TreeNodeData[];
      if (!children.some(c => c.key === parentKey)) return catalog;
      return {
        ...catalog,
        children: children.map(schemaNode => {
          if (schemaNode.key !== parentKey) return schemaNode;
          const existing = (schemaNode.children || []) as TreeNodeData[];
          if (existing.some(c => c.key === nodeKey)) return schemaNode;
          return {
            ...schemaNode,
            isLeaf: false,
            children: [...existing, tableNode].sort((a, b) => String(a.title).localeCompare(String(b.title))),
          };
        }),
      };
    }));

    // 展开目录与父库节点，并选中该表
    setExpandedKeys(prev => {
      const s = new Set<React.Key>(prev);
      s.add(`catalog:${item._catalogId}`);
      s.add(parentKey);
      return Array.from(s);
    });
    setSelectedKey(nodeKey);
  }, []);

  // 树加载完成后应用挂起的搜索表物化（解决「搜索早于树加载完成点击」的竞态）
  useEffect(() => {
    if (!loading && pendingMaterializeRef.current) {
      const item = pendingMaterializeRef.current;
      pendingMaterializeRef.current = null;
      materializeAndSelectTable(item);
    }
  }, [loading, materializeAndSelectTable]);

  // ---- 编辑描述 ----
  const handleSaveDesc = useCallback(async () => {
    if (!detail) return;
    // 非结构化文件不支持编辑
    if (detail.source === 'unstructured') return;
    setSavingDesc(true);
    try {
      // 确定 MDP namespace：数据源需加 datasource_ 前缀
      const ns = detail.source === 'datasource'
        ? `datasource_${detail.schemaName}`
        : detail.schemaName!;
      await updateMdpTags(ns, detail.name, {
        tags: detail.tags, classification: detail.classification || '', domain: detail.domain || '',
        owner: detail.owner || '', description: editDescVal,
      });
      setDetail({ ...detail, description: editDescVal });
      setEditingDesc(false);
      message.success('描述已更新');
    } catch { message.error('保存失败'); }
    finally { setSavingDesc(false); }
  }, [detail, editDescVal]);

  // ---- 编辑主键（手工覆盖）----
  const openPkEditor = useCallback(() => {
    if (!detail) return;
    setPkEditCols(detail.primaryKey || []);
    setEditingPk(true);
  }, [detail]);

  const handleSavePk = useCallback(async () => {
    if (!detail) return;
    const dsId = (detail as any)._dsId;
    const assetId = (detail as any)._assetId;
    const tableSchema = (detail as any)._tableSchema;
    if (!dsId || !assetId) { message.error('缺少数据源或表信息'); return; }
    setPkSaving(true);
    try {
      if (pkEditCols.length === 0) {
        await deletePkOverride(dsId, assetId, tableSchema);
        message.success('已清除手工主键，恢复自动识别');
      } else {
        await savePkOverride(dsId, assetId, pkEditCols, tableSchema);
        message.success('主键已保存');
      }
      setEditingPk(false);
      // 重新拉取表结构，回显覆盖后的主键与来源标记
      const schema = await getTableSchema(dsId, assetId, tableSchema).catch(() => null);
      if (schema) {
        setDetail(prev => prev ? { ...prev, primaryKey: schema.primaryKey || [], pkSource: (schema as any)?.pkSource || 'auto' } : prev);
      }
    } catch (e: any) {
      message.error(e?.message || '保存主键失败');
    } finally {
      setPkSaving(false);
    }
  }, [detail, pkEditCols]);

  // ---- 删除 ----
  const handleDelete = useCallback(async () => {
    if (!detail) return;
    try {
      if (detail.source === 'unstructured') {
        const { deleteFileUpload } = await import('@/api/fileUpload');
        // 文件记录 ID 存于 raw（或属性「文件ID」）；detail.name 现在展示的是真实文件名
        const fileId = (detail.raw as any)?.id
          || detail.properties.find((p: any) => p.key === '文件ID')?.value
          || detail.name;
        await deleteFileUpload(fileId);
      } else {
        message.info('请在对应管理页面操作');
        return;
      }
      message.success('已删除');
      setDetail(null);
      setSelectedKey(null);
      loadTree();
    } catch { message.error('删除失败'); }
  }, [detail, loadTree]);

  // ---- 渲染库/命名空间/文件夹下的分页列表 ----
  const renderListView = () => {
    if (!list) return null;
    const isFile = list.itemType === 'file';
    return (
      <div>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 12 }}>
          <Space>
            <Text strong style={{ fontSize: 16 }}>{list.schemaName}</Text>
            <Tag color="blue">{list.itemLabel}</Tag>
          </Space>
          <Space>
            <Input prefix={<SearchOutlined />} placeholder={`搜索${list.itemLabel}...`} allowClear
              value={list.keyword} onChange={e => onListKeywordChange(e.target.value)} style={{ width: 240 }} />
            <Button size="small" icon={<ReloadOutlined />} onClick={loadTree}>刷新</Button>
          </Space>
        </div>

        <Row gutter={16} style={{ marginBottom: 16 }}>
          <Col span={6}><Card size="small"><Statistic title={`${list.itemLabel}总数`} value={list.total} /></Card></Col>
        </Row>

        <Card size="small" title={`${list.itemLabel}列表`} style={{ marginBottom: 12 }}>
          <Table
            dataSource={list.items.map((item: any, i: number) => ({ ...item, _k: i }))}
            rowKey="_k"
            size="small"
            loading={list.loading}
            pagination={{
              current: list.page + 1,
              pageSize: list.pageSize,
              total: list.total,
              showSizeChanger: true,
              showTotal: (t) => `共 ${t} 项`,
              onChange: (page, pageSize) => fetchList(list, page - 1, list.keyword, pageSize),
            }}
            columns={[
              {
                title: '名称', dataIndex: 'name', key: 'name', width: 260, ellipsis: true,
                render: (name: string, record: any) => (
                  <a onClick={() => {
                    setSelectedKey(record.key);
                    setActiveTab('overview');
                    handleSelect([], { node: { key: record.key, selectable: true, _schemaName: record.schemaName, _tableSchema: record.tableSchema } });
                  }}>{name}</a>
                ),
              },
              ...(isFile ? [] : [
                {
                  title: '描述', dataIndex: 'remarks', key: 'remarks', ellipsis: true, width: 200,
                  render: (v: string) => v ? <Text style={{ fontSize: 13 }}>{v}</Text> : <Text type="secondary" style={{ fontSize: 12 }}>—</Text>,
                },
                {
                  title: '主键', dataIndex: 'primaryKey', key: 'primaryKey', width: 150,
                  render: (pk: string[]) => pk && pk.length > 0
                    ? <Space size={4}>{pk.map((k, i) => <Tag key={i} color="blue" style={{ fontSize: 11 }}>{k}</Tag>)}</Space>
                    : <Text type="secondary" style={{ fontSize: 12 }}>—</Text>,
                },
                {
                  title: '外键', dataIndex: 'foreignKeys', key: 'foreignKeys', width: 250,
                  render: (fks: any[]) => fks && fks.length > 0
                    ? <Space size={4} wrap>{fks.map((fk, i) => <Tag key={i} color="green" style={{ fontSize: 11 }}>{fk.column} → {fk.targetTable}.{fk.targetColumn}</Tag>)}</Space>
                    : <Text type="secondary" style={{ fontSize: 12 }}>—</Text>,
                },
              ]),
            ]}
          />
        </Card>
      </div>
    );
  };

  // ---- 面包屑 ----
  const breadcrumbItems: { title: React.ReactNode }[] = [];
  if (detail) {
    breadcrumbItems.push({ title: <a onClick={navigateRoot} style={{ cursor: 'pointer' }}><HomeOutlined /> 资产目录</a> });
    if (detail.catalogName) breadcrumbItems.push({ title: detail.catalogName });
    if (detail.schemaName) breadcrumbItems.push({ title: <a onClick={goBack} style={{ cursor: 'pointer' }}>{detail.schemaName}</a> });
    breadcrumbItems.push({ title: detail.name });
  }

  // ---- 渲染详情 Tab ----
  const renderDetailTabs = () => {
    if (!detail) return <Empty description="请从左侧资产树选择一项资产查看详情" />;

    // ---- 文件类型特殊展示 ----
    if (detail.type === 'file') {
      return (
        <div>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', marginBottom: 16 }}>
            <div>
              <Breadcrumb style={{ marginBottom: 4 }} items={[{ title: <a onClick={navigateRoot} style={{ cursor: 'pointer' }}><HomeOutlined /> 资产目录</a> }, { title: '非结构化文件' }, { title: detail.schemaName ? <a onClick={goBack} style={{ cursor: 'pointer' }}>{detail.schemaName}</a> : '' }, { title: detail.name }]} />
              <Space>
                <Text strong style={{ fontSize: 16 }}>{detail.name}</Text>
                <Tag color="green">文件</Tag>
                {detail.schemaName && <Text type="secondary">@ {detail.schemaName}</Text>}
              </Space>
            </div>
            <Space>
              <Button size="small" icon={<ReloadOutlined />} onClick={loadTree}>刷新</Button>
              <Popconfirm title="确认删除该文件？" onConfirm={handleDelete} okText="删除" cancelText="取消" okButtonProps={{ danger: true }}>
                <Button size="small" danger icon={<DeleteOutlined />}>删除</Button>
              </Popconfirm>
            </Space>
          </div>

          {/* 文件基本信息卡片 */}
          <Row gutter={16} style={{ marginBottom: 16 }}>
            <Col span={8}>
              <Card size="small">
                <Statistic title="文件大小" value={detail.properties.find(p => p.key === '大小')?.value || '-'} prefix={<FileOutlined />} />
              </Card>
            </Col>
            <Col span={8}>
              <Card size="small">
                <Statistic title="存储方式" value={detail.properties.find(p => p.key === '存储方式')?.value || '-'} prefix={<CloudServerOutlined />} />
              </Card>
            </Col>
            <Col span={8}>
              <Card size="small">
                <Statistic title="创建时间" value={detail.properties.find(p => p.key === '创建时间')?.value || '-'} />
              </Card>
            </Col>
          </Row>

          {/* 文件属性 */}
          {detail.properties.length > 0 && (
            <Card size="small" title="文件属性">
              <Descriptions bordered size="small" column={1}>
                {detail.properties.map((p, i) => (
                  <Descriptions.Item key={i} label={p.key}>{p.value || '—'}</Descriptions.Item>
                ))}
              </Descriptions>
            </Card>
          )}

          <div style={{ marginTop: 16, padding: 12, background: '#fafafa', borderRadius: 6, textAlign: 'center' }}>
            <Text type="secondary">
              文件内容预览请在 <a href="/ontomind/unstructured-data" target="_blank">非结构化数据管理</a> 中查看
            </Text>
          </div>
        </div>
      );
    }

    const typeLabel = detail.type === 'table' ? '表' : '资产';
    const tabs = [
      {
        key: 'overview', label: <span><AppstoreOutlined /> 概览</span>,
        children: (
          <div>
            <Row gutter={16} style={{ marginBottom: 16 }}>
              {detail.statistics.columnCount !== undefined && <Col span={6}><Card size="small"><Statistic title="列数" value={detail.statistics.columnCount} prefix={<TableOutlined />} /></Card></Col>}
              {detail.statistics.rowCount !== undefined && <Col span={6}><Card size="small"><Statistic title="数据行数" value={detail.statistics.rowCount} prefix={<TableOutlined />} /></Card></Col>}
            </Row>
            <Card size="small" title="描述" style={{ marginBottom: 16 }}
              extra={detail.source !== 'unstructured' && !editingDesc ? <Button size="small" type="text" icon={<EditOutlined />} onClick={() => { setEditDescVal(detail.description || ''); setEditingDesc(true); }}>编辑</Button> : null}
            >
              {editingDesc ? (
                <div><TextArea value={editDescVal} onChange={e => setEditDescVal(e.target.value)} rows={3} style={{ marginBottom: 8 }} />
                  <Space><Button size="small" type="primary" icon={<CheckOutlined />} loading={savingDesc} onClick={handleSaveDesc}>保存</Button><Button size="small" icon={<CloseOutlined />} onClick={() => setEditingDesc(false)}>取消</Button></Space>
                </div>
              ) : <Paragraph style={{ marginBottom: 0 }}>{detail.description || <Text type="secondary">暂无描述</Text>}</Paragraph>}
            </Card>
            <Card size="small" title="主键与外键" style={{ marginBottom: 16 }}
              extra={detail.source === 'datasource' ? <Button size="small" type="text" icon={<EditOutlined />} onClick={openPkEditor}>编辑主键</Button> : null}
            >
              {(detail.pkSource === 'override' || detail.pkSource === 'override-stale') && (
                <div style={{ marginBottom: 8 }}>
                  {detail.pkSource === 'override-stale'
                    ? <Tag color="orange">⚠ 手工主键，源库已变化</Tag>
                    : <Tag color="geekblue">手工主键</Tag>}
                </div>
              )}
              {(detail.primaryKey && detail.primaryKey.length > 0) || (detail.foreignKeys && detail.foreignKeys.length > 0) ? (
                <Descriptions size="small" column={1} bordered>
                  <Descriptions.Item label="主键">
                    {detail.primaryKey && detail.primaryKey.length > 0
                      ? <Space size={4}>{detail.primaryKey.map((k, i) => <Tag key={i} color="blue">{k}</Tag>)}</Space>
                      : <Text type="secondary">—</Text>}
                  </Descriptions.Item>
                  <Descriptions.Item label="外键">
                    {detail.foreignKeys && detail.foreignKeys.length > 0
                      ? <Space size={4} wrap>{detail.foreignKeys.map((fk, i) => <Tag key={i} color="green">{fk.column} → {fk.targetTable}.{fk.targetColumn}</Tag>)}</Space>
                      : <Text type="secondary">—</Text>}
                  </Descriptions.Item>
                </Descriptions>
              ) : <Empty description="暂无主外键信息" image={Empty.PRESENTED_IMAGE_SIMPLE} />}
            </Card>
            {detail.properties.length > 0 && (
              <Card size="small" title="基础属性">
                <Descriptions size="small" column={2} bordered>
                  {detail.properties.slice(0, 12).map((p, i) => <Descriptions.Item key={i} label={p.key}>{p.value}</Descriptions.Item>)}
                </Descriptions>
              </Card>
            )}
          </div>
        ),
      },
      {
        key: 'columns', label: <span><TableOutlined /> 列信息</span>,
        children: detail.columns.length > 0 ? (
          <Table columns={[
            { title: '列名', dataIndex: 'name', key: 'name', width: 200, ellipsis: true },
            { title: '类型', dataIndex: 'type', key: 'type', width: 120 },
            { title: '注释', dataIndex: 'comment', key: 'comment', ellipsis: true },
          ]} dataSource={detail.columns.map((c, i) => ({ ...c, key: i }))} size="small" pagination={false} scroll={{ x: 600 }} />
        ) : <Empty description="暂无列信息" />,
      },
      {
        key: 'preview', label: <span><EyeOutlined /> 数据预览</span>,
        children: previewLoading ? (
          <div style={{ textAlign: 'center', padding: 40 }}><Spin tip="正在抽样数据..."><div style={{ minHeight: 40 }} /></Spin></div>
        ) : detail.sampleData.length > 0 ? (
          <Table columns={Object.keys(detail.sampleData[0] || {}).map(k => ({ title: k, dataIndex: k, key: k, ellipsis: true, width: 150 }))}
            dataSource={detail.sampleData.map((r, i) => ({ ...r, _k: i }))} rowKey="_k" size="small" scroll={{ x: 'max-content' }} pagination={false} />
        ) : <Empty description="暂无数据预览" />,
      },
      {
        key: 'properties', label: <span><InfoCircleOutlined /> 详情属性</span>,
        children: (() => {
          const technicalProps = detail.properties.filter(p => !['tags', 'classification', 'domain', 'owner', 'description'].includes(p.key));
          return technicalProps.length > 0 ? (
            <Descriptions bordered size="small" column={1}>
              {technicalProps.map((p, i) => <Descriptions.Item key={i} label={p.key}>{p.value || '—'}</Descriptions.Item>)}
            </Descriptions>
          ) : <Empty description="暂无额外属性" />;
        })(),
      },
    ];

    return (
      <div>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', marginBottom: 8 }}>
          <div>
            {breadcrumbItems.length > 0 && <Breadcrumb style={{ marginBottom: 4 }} items={breadcrumbItems} />}
            <Space>
              <Text strong style={{ fontSize: 16 }}>{detail.name}</Text>
              <Tag color="blue">{typeLabel}</Tag>
              {detail.schemaName && <Text type="secondary">@ {detail.schemaName}</Text>}
            </Space>
          </div>
          <Space>
            <Button size="small" icon={<ReloadOutlined />} onClick={loadTree}>刷新</Button>
          </Space>
        </div>
        <Tabs activeKey={activeTab} onChange={handleTabChange} type="card" size="small" items={tabs} />
        <Modal
          title={`编辑主键：${detail.name}`}
          open={editingPk}
          onCancel={() => setEditingPk(false)}
          onOk={handleSavePk}
          okText="保存"
          cancelText="取消"
          confirmLoading={pkSaving}
          width={480}
        >
          <div style={{ marginBottom: 8 }}>
            <Text type="secondary">勾选一列或多列作为主键（多列即复合主键）；不勾选任何列并保存 = 清除手工覆盖，恢复自动识别。</Text>
          </div>
          <Checkbox.Group
            value={pkEditCols}
            onChange={(vals: any[]) => setPkEditCols(vals)}
            style={{ display: 'flex', flexDirection: 'column', gap: 4, maxHeight: 320, overflow: 'auto' }}
          >
            {detail.columns.map(c => (
              <Checkbox key={c.name} value={c.name}>{c.name}</Checkbox>
            ))}
          </Checkbox.Group>
        </Modal>
      </div>
    );
  };

  // ---- 主渲染 ----
  return (
    <div style={{ display: 'flex', flexDirection: 'column', height: 'calc(100vh - 88px)', marginTop: -12 }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8, flexShrink: 0 }}>
        <Space>
          <Title level={4} style={{ margin: 0 }}>统一元数据工作台</Title>
          <Tag color="blue">多源聚合</Tag>
          <Tag color="green">主动发现</Tag>
          <Button icon={<SyncOutlined spin={syncing} />} loading={syncing} onClick={handleSync} size="small">
            手动扫描
          </Button>
          <Space.Compact>
            <Button size="small" style={{ width: 96 }} icon={<ArrowLeftOutlined />} disabled={!navButtons.back} onClick={goBack} title="后退" />
            <Button size="small" style={{ width: 96 }} icon={<ArrowRightOutlined />} disabled={!navButtons.forward} onClick={goForward} title="前进" />
          </Space.Compact>
        </Space>
      </div>

      <div style={{ display: 'flex', flex: 1, gap: 16, minHeight: 0 }}>
        {/* 左侧树 */}
        <div style={{ width: 320, flexShrink: 0, display: 'flex', flexDirection: 'column', minHeight: 0 }}>
          <Card size="small" title="资产目录" styles={{ body: { padding: 12, overflow: 'hidden', display: 'flex', flexDirection: 'column', height: 'calc(100vh - 180px)' } }}>
            {/* 搜索框 + 结果（固定在顶部，不随滚动） */}
            <div style={{ flexShrink: 0 }}>
              <Input prefix={<SearchOutlined />} placeholder="搜索资产..." value={searchVal}
                onChange={e => handleSearch(e.target.value)} allowClear style={{ marginBottom: 12 }}
                onBlur={() => setTimeout(() => setShowSearch(false), 200)}
                onFocus={() => { if (searchVal.trim().length >= 2) setShowSearch(true); }}
              />
              {showSearch && searchVal.trim().length >= 2 && (
                <Card size="small" style={{ marginBottom: 12, maxHeight: 200, overflow: 'auto', boxShadow: '0 2px 8px rgba(0,0,0,0.1)' }} styles={{ body: { padding: 0 } }}>
                  {searching ? (
                    <div style={{ textAlign: 'center', padding: 16 }}><Spin size="small" /></div>
                  ) : searchResults.length === 0 ? (
                    <div style={{ textAlign: 'center', padding: 16, color: '#999' }}>无匹配结果</div>
                  ) : searchResults.map((item: any, i: number) => (
                    <div key={i} style={{ padding: '6px 12px', cursor: 'pointer', borderBottom: '1px solid #f0f0f0' }}
                      onMouseDown={(e) => {
                        e.preventDefault();
                        const k = item.key;
                        setShowSearch(false);
                        // 表结果：挂到树对应库节点下并展开选中，使树内可直接选中搜索的表
                        if (item.type === '表') {
                          if (loading) {
                            // 树尚未加载完成：先挂起，待树就绪后再物化（见上方 useEffect）
                            pendingMaterializeRef.current = item;
                          } else {
                            materializeAndSelectTable(item);
                          }
                        } else {
                          setSelectedKey(k);
                        }
                        handleSelect([], { node: { key: k, selectable: true, _source: item._source, _catalogId: item._catalogId, _schemaId: item._schemaId, _tableSchema: item._tableSchema, _schemaName: item._schemaName, _schemaRaw: item._schemaRaw } as unknown as TreeNodeData });
                        // 滚动树到选中节点
                        requestAnimationFrame(() => {
                          requestAnimationFrame(() => {
                            const el = document.querySelector('.ant-tree-node-selected');
                            if (el) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
                          });
                        });
                      }}>
                      <Text>{item.title}</Text>
                      {item._schemaName && item._schemaName !== item.title && (
                        <Text type="secondary" style={{ marginLeft: 8, fontSize: 11 }}>{item._schemaName}</Text>
                      )}
                      <Tag style={{ marginLeft: 8, fontSize: 11 }}>{item.type || 'table'}</Tag>
                    </div>
                  ))}
                </Card>
              )}
            </div>
            {/* 可滚动的树区域 */}
            <div style={{ flex: 1, overflow: 'auto', minHeight: 0 }}>
              {loading && treeData.length === 0 ? (
                <div style={{ textAlign: 'center', padding: 24 }}>
                  <Spin />
                  <div style={{ marginTop: 12 }}>
                    {loadingSections.map(s => <Tag key={s} color="processing" style={{ marginBottom: 4 }}>{s} 加载中...</Tag>)}
                  </div>
                </div>
              ) : loading && treeData.length > 0 ? null :
                treeData.length === 0 ? <Empty description="暂无资产" image={Empty.PRESENTED_IMAGE_SIMPLE} /> :
                  <Tree treeData={treeData} selectedKeys={selectedKey ? [selectedKey] : []} onSelect={handleSelect} showIcon expandedKeys={expandedKeys} onExpand={(keys) => setExpandedKeys(keys)} style={{ background: 'transparent' }} />
              }
            </div>
          </Card>
        </div>

        {/* 右侧详情 */}
        <div style={{ flex: 1, overflow: 'auto' }}>
          {list ? renderListView() : detailLoading ? <div style={{ textAlign: 'center', padding: 80 }}><Spin tip="加载中..."><div style={{ minHeight: 40 }} /></Spin></div> : renderDetailTabs()}
        </div>
      </div>
    </div>
  );
}
