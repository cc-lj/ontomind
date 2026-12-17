import React, { useState, useCallback, useEffect, useRef } from 'react';
import { useParams, useNavigate } from 'react-router-dom';
import {
  Layout, Button, Space, message, Spin, Modal, Upload, Tooltip, Typography,
} from 'antd';
import {
  ArrowLeftOutlined, ApartmentOutlined, ExportOutlined,
  ImportOutlined, ThunderboltOutlined, FileTextOutlined,
  MinusOutlined, PlusOutlined, UnorderedListOutlined,
} from '@ant-design/icons';
import VersionSelector from './VersionSelector';
import TablePanel from './TablePanel';
import RelationshipCanvas from './RelationshipCanvas';
import RelationshipDrawer from './RelationshipDrawer';
import RelationshipTable from './RelationshipTable';
import VersionDiffModal from './VersionDiffModal';
import VersionManagementModal from './VersionManagementModal';
import DiscoverDialog from './DiscoverDialog';
import {
  getDomain, getDomainTables, getDomainRelationships, listVersions,
  getVersionRelationships,
  importYaml, batchDeleteRelationships, batchConfirmRelationships,
  deleteRelationship,
  type DomainTable, type TableRelationship, type DomainVersion,
} from '@/api/tableRelationship';

const { Content } = Layout;
const { Text } = Typography;

const DomainWorkspace: React.FC = () => {
  const { domainId } = useParams<{ domainId: string }>();
  const navigate = useNavigate();

  // Domain state
  const [domainName, setDomainName] = useState<string>('');
  const [domainTables, setDomainTables] = useState<DomainTable[]>([]);
  const [relationships, setRelationships] = useState<TableRelationship[]>([]);
  const [versions, setVersions] = useState<DomainVersion[]>([]);
  const [selectedVersionId, setSelectedVersionId] = useState<string | null>(null);
  // 同步跟踪当前选中版本，供 loadDomainData 等回调在重新加载时保留选择
  const selectedVersionIdRef = useRef<string | null>(null);
  useEffect(() => {
    selectedVersionIdRef.current = selectedVersionId;
  }, [selectedVersionId]);

  // Drawer state
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [selectedRelationship, setSelectedRelationship] = useState<TableRelationship | null>(null);

  // UI state
  const [loading, setLoading] = useState(false);
  const [versionDiffOpen, setVersionDiffOpen] = useState(false);
  const [canvasFullscreen, setCanvasFullscreen] = useState(false);
  const [rightPanelCollapsed, setRightPanelCollapsed] = useState(false);
  const [discoverDialogOpen, setDiscoverDialogOpen] = useState(false);
  const [versionMgrOpen, setVersionMgrOpen] = useState(false);

  // Load domain data on mount / when domainId changes
  const loadDomainData = useCallback(async (id: string) => {
    setLoading(true);
    try {
      const [domain, tables, vers] = await Promise.all([
        getDomain(id).catch(() => null),
        getDomainTables(id),
        listVersions(id),
      ]);
      if (domain) setDomainName(domain.name || '');
      setDomainTables(tables);
      setVersions(vers);

      // 保留当前选中的版本；仅在尚未选择时默认到最新版本
      let versionId = selectedVersionIdRef.current;
      if (!versionId && vers.length > 0) {
        versionId = vers[0].id;
        selectedVersionIdRef.current = versionId;
        setSelectedVersionId(versionId);
      }

      const rels = versionId
        ? await getVersionRelationships(id, versionId).catch(() => getDomainRelationships(id))
        : await getDomainRelationships(id);
      setRelationships(rels);
    } catch (e: any) {
      message.error('加载领域数据失败: ' + (e?.message || e));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (domainId) loadDomainData(domainId);
  }, [domainId, loadDomainData]);

  // Table import / remove handlers
  const handleTablesChange = useCallback(() => {
    if (domainId) loadDomainData(domainId);
  }, [domainId, loadDomainData]);

  // Relationship CRUD handlers
  const handleEdgeClick = useCallback((rel: TableRelationship) => {
    setSelectedRelationship(rel);
    setDrawerOpen(true);
  }, []);

  const handleCreateRelationship = useCallback(() => {
    setSelectedRelationship(null);
    setDrawerOpen(true);
  }, []);

  const handleDrawerClose = useCallback(() => {
    setDrawerOpen(false);
    setSelectedRelationship(null);
  }, []);

  const handleRelationshipSaved = useCallback(() => {
    if (domainId) loadDomainData(domainId);
    setDrawerOpen(false);
    setSelectedRelationship(null);
  }, [domainId, loadDomainData]);

  const handleRelationshipDeleted = useCallback((relationshipId: string) => {
    if (domainId) {
      deleteRelationship(relationshipId, domainId).then(() => {
        message.success('关系已删除');
        loadDomainData(domainId);
      }).catch((e) => message.error('删除失败: ' + (e?.message || e)));
    }
  }, [domainId, loadDomainData]);

  // Build export filename: {domainName}领域多表关系语义_{versionLabel}.ext
  const buildExportFilename = useCallback((ext: string) => {
    const name = domainName || domainId || '未命名';
    const versionLabel = versions.find(v => v.id === selectedVersionId)?.versionLabel || '';
    const versionPart = versionLabel ? `_${versionLabel}` : '';
    return `${name}领域多表关系语义${versionPart}.${ext}`;
  }, [domainName, domainId, versions, selectedVersionId]);

  // Export handlers
  const handleExportYaml = useCallback(() => {
    if (!domainId) return;
    // 原生 <a> 直连后端下载，避免 blob: URL 被浏览器安全扫描拦截（同 TTL 下载）
    const a = document.createElement('a');
    a.href = `/ontomind/api/v1/table-relationships/domains/${domainId}/export/yaml`;
    a.download = buildExportFilename('yaml');
    a.click();
    message.success('YAML 导出成功');
  }, [domainId, buildExportFilename]);

  const handleExportOkf = useCallback(() => {
    if (!domainId) return;
    // 原生 <a> 直连后端下载，避免 blob: URL 被浏览器安全扫描拦截
    const a = document.createElement('a');
    a.href = `/ontomind/api/v1/table-relationships/domains/${domainId}/export/md`;
    a.download = buildExportFilename('md');
    a.click();
    message.success('Markdown 导出成功');
  }, [domainId, buildExportFilename]);

  const handleImportYaml = useCallback((file: File) => {
    if (!domainId) return false;
    importYaml(domainId, file).then((result) => {
      if (result.errors && result.errors.length > 0) {
        Modal.warning({ title: '导入完成（有警告）', content: result.errors.join('\n') });
      } else {
        message.success(`导入成功: ${result.imported} 新增, ${result.updated} 更新`);
      }
      loadDomainData(domainId);
    }).catch((e) => message.error('导入失败: ' + (e?.message || e)));
    return false;
  }, [domainId, loadDomainData]);

  // Batch operations
  const handleBatchConfirm = useCallback(async (ids: string[]) => {
    if (!domainId) return;
    try {
      await batchConfirmRelationships(ids, domainId);
      message.success(`已确认 ${ids.length} 个关系`);
      loadDomainData(domainId);
    } catch (e: any) {
      message.error('批量确认失败: ' + (e?.message || e));
    }
  }, [domainId, loadDomainData]);

  const handleBatchDelete = useCallback(async (ids: string[]) => {
    if (!domainId) return;
    Modal.confirm({
      title: '批量删除关系',
      content: `确定要删除选中的 ${ids.length} 个关系吗？此操作不可撤销。`,
      onOk: async () => {
        try {
          await batchDeleteRelationships(ids, domainId);
          message.success(`已删除 ${ids.length} 个关系`);
          loadDomainData(domainId);
        } catch (e: any) {
          message.error('批量删除失败: ' + (e?.message || e));
        }
      },
    });
  }, [domainId, loadDomainData]);

  // Version rollback
  const handleVersionChange = useCallback(async (versionId: string | null) => {
    selectedVersionIdRef.current = versionId;
    setSelectedVersionId(versionId);
    if (versionId && domainId) {
      const rels = await getVersionRelationships(domainId, versionId)
        .catch(() => getDomainRelationships(domainId));
      setRelationships(rels);
    }
  }, [domainId]);

  // 版本列表变化（删除/回滚）后，清空选中并重新加载，避免选中已删除的版本
  const handleVersionsChanged = useCallback(() => {
    selectedVersionIdRef.current = null;
    setSelectedVersionId(null);
    if (domainId) loadDomainData(domainId);
  }, [domainId, loadDomainData]);

  // 垂直方向的高度全部是 CSS 定值（px / clamp），不做任何 DOM 测量：
  //  - 上半区 clamp(460px, 58vh, 620px)：1080p 视口下约 545px，与原版 @900 视口的等效高度相当；
  //    矮屏收缩到 460px 给底部关系表留位置，高屏上限 620px 不浪费空间；
  //    vh 和 px 一样随 Ctrl+/- 缩放按物理像素等比放大，不会引起区块重排；
  //  - 底部面板不锁高度：当前页几条就完整显示几条（默认每页 10 条，整页高度随每页条数变化），
  //    超出视口的部分由窗口级滚动条滚出；
  //  - 防「页面无限增长」靠固定上半区高度 + 不测量 DOM，关系表高度只由分页条数决定、不随数据总量增长。
  return (
    <Layout style={{
      display: 'flex',
      flexDirection: 'column',
      background: '#fff',
    }}>
      {/* Top Toolbar */}
      <div style={{
        padding: '8px 16px',
        borderBottom: '1px solid #f0f0f0',
        display: 'flex',
        alignItems: 'center',
        gap: 12,
        flexWrap: 'wrap',
        background: '#fafafa',
      }}>
        <Button
          icon={<ArrowLeftOutlined />}
          size="small"
          onClick={() => navigate('/mdp/table-relationships')}
        >
          返回
        </Button>
        <Text strong style={{ fontSize: 14, minWidth: 80 }}>
          <ApartmentOutlined style={{ marginRight: 4 }} />
          {domainName || domainId}
        </Text>
        <VersionSelector
          domainId={domainId!}
          versions={versions}
          value={selectedVersionId}
          onChange={handleVersionChange}
          onCompare={() => setVersionDiffOpen(true)}
        />
        <Button
          size="small"
          icon={<UnorderedListOutlined />}
          onClick={() => setVersionMgrOpen(true)}
        >
          版本管理
        </Button>
        <Button
          type="primary"
          icon={<ThunderboltOutlined />}
          onClick={() => setDiscoverDialogOpen(true)}
          disabled={domainTables.length < 2}
        >
          自动发现
        </Button>
        <Space size={4}>
          <Tooltip title="导出关系语义YAML(兼容OSSIE)">
            <Button icon={<FileTextOutlined />} onClick={handleExportYaml} size="small">
              导出YAML格式
            </Button>
          </Tooltip>
          <Tooltip title="导出Markdown (兼容OKF)">
            <Button icon={<ExportOutlined />} onClick={handleExportOkf} size="small">
              导出Markdown格式
            </Button>
          </Tooltip>
          <Upload
            accept=".yaml,.yml"
            showUploadList={false}
            beforeUpload={handleImportYaml}
          >
            <Tooltip title="导入关系YAML文件">
              <Button icon={<ImportOutlined />} size="small">导入YAML</Button>
            </Tooltip>
          </Upload>
        </Space>
        <div style={{ flex: 1 }} />
        <Space style={{ color: '#999', fontSize: 12 }}>
          <span>表: {domainTables.length}</span>
          <span>关系: {relationships.length}</span>
        </Space>
      </div>

      {/* Main Area */}
      {/* 上半区高度用 CSS clamp 定死（不测量 DOM、不被画布内容撑高）；
          minHeight:0 覆盖 flex 子项默认的 min-height:auto */}
      <Content style={{
        display: 'flex',
        flex: '0 0 auto',
        height: 'clamp(460px, 58vh, 620px)',
        minHeight: 0,
        overflow: 'hidden',
        position: 'relative',
      }}>
        {loading ? (
          <div style={{ flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
            <Spin tip="加载中..." />
          </div>
        ) : (
          <>
            {/* Left Table Panel */}
            <TablePanel
              domainId={domainId!}
              tables={domainTables}
              onTablesChange={handleTablesChange}
              style={{
                width: rightPanelCollapsed ? '100%' : 280,
                minWidth: 200,
                borderRight: '1px solid #f0f0f0',
                overflow: 'auto',
                flexShrink: 0,
                display: rightPanelCollapsed ? 'none' : 'block',
              }}
            />

            {/* Center Canvas */}
            <div style={{ flex: 1, position: 'relative', minWidth: 0, minHeight: 0, overflow: 'hidden' }}>
              <RelationshipCanvas
                tables={domainTables}
                relationships={relationships}
                onEdgeClick={handleEdgeClick}
                fullscreen={canvasFullscreen}
                onToggleFullscreen={() => setCanvasFullscreen(!canvasFullscreen)}
              />
            </div>

            {/* Right Panel Toggle */}
            <Button
              type="text"
              size="small"
              icon={rightPanelCollapsed ? <PlusOutlined /> : <MinusOutlined />}
              onClick={() => setRightPanelCollapsed(!rightPanelCollapsed)}
              style={{ position: 'absolute', right: 0, top: 4, zIndex: 10 }}
            />
          </>
        )}
      </Content>

      {/* Bottom Table: 自然高度（当前页几条就完整显示几条），被视口下边沿遮挡的部分由整页滚动条滚出 */}
      {!loading && (
        <div style={{
          borderTop: '1px solid #f0f0f0',
          flex: '0 0 auto',
        }}>
          <RelationshipTable
            domainId={domainId!}
            relationships={relationships}
            domainTables={domainTables}
            onCreate={handleCreateRelationship}
            onEdit={(rel) => { setSelectedRelationship(rel); setDrawerOpen(true); }}
            onDelete={(relId) => handleRelationshipDeleted(relId)}
            onBatchConfirm={handleBatchConfirm}
            onBatchDelete={handleBatchDelete}
            onRowClick={(rel) => { setSelectedRelationship(rel); setDrawerOpen(true); }}
          />
        </div>
      )}

      {/* Relationship Drawer */}
      <RelationshipDrawer
        open={drawerOpen}
        relationship={selectedRelationship}
        domainId={domainId || ''}
        domainTables={domainTables}
        onClose={handleDrawerClose}
        onSaved={handleRelationshipSaved}
        onDeleted={handleRelationshipDeleted}
      />

      {/* Version Diff Modal */}
      <VersionDiffModal
        open={versionDiffOpen}
        domainId={domainId || ''}
        onClose={() => setVersionDiffOpen(false)}
      />

      {/* Discover Dialog */}
      <DiscoverDialog
        open={discoverDialogOpen}
        domainId={domainId || null}
        onClose={() => setDiscoverDialogOpen(false)}
        onCompleted={() => { if (domainId) loadDomainData(domainId); }}
      />

      {/* Version Management Modal */}
      <VersionManagementModal
        open={versionMgrOpen}
        domainId={domainId || ''}
        onClose={() => setVersionMgrOpen(false)}
        onChanged={handleVersionsChanged}
      />
    </Layout>
  );
};

export default DomainWorkspace;
