import { useEffect, useState } from 'react';
import { Card, Tree, Table, Drawer, Input, Tag, Typography, Spin, Empty, message, Button, Select, Space, Divider } from 'antd';
import { FolderOutlined, TableOutlined, SearchOutlined, ReloadOutlined, TagOutlined, PlusOutlined, SyncOutlined } from '@ant-design/icons';
import type { DataNode } from 'antd/es/tree';
import { getMdpNamespaces, getMdpTables, getMdpTableDetail, updateMdpTags, refreshMdpCatalog } from '@/api/mdp';

const { Title } = Typography;

interface ColumnInfo {
  name: string; type: string; comment: string; tags: string[];
}

interface TableDetail {
  table_name: string; namespace: string; columns: ColumnInfo[];
  properties: Record<string, any>; sample_data: any[];
}

export default function MdpCatalogPage() {
  const [treeData, setTreeData] = useState<DataNode[]>([]);
  const [loading, setLoading] = useState(false);
  const [selectedTable, setSelectedTable] = useState<TableDetail | null>(null);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [searchText, setSearchText] = useState('');

  // Tag editor state
  const [editTags, setEditTags] = useState<string[]>([]);
  const [editClassification, setEditClassification] = useState<string>('');
  const [editDomain, setEditDomain] = useState<string>('');
  const [editOwner, setEditOwner] = useState<string>('');
  const [editDescription, setEditDescription] = useState<string>('');
  const [tagInput, setTagInput] = useState('');
  const [saving, setSaving] = useState(false);
  const [syncing, setSyncing] = useState(false);

  useEffect(() => { loadNamespaces(); }, []);

  const loadNamespaces = async () => {
    setLoading(true);
    try {
      const res = await getMdpNamespaces();
      const namespaces: any[] = (res.data as any)?.data || [];
      // Group datasources under parent nodes by type
      const groups: Record<string, DataNode[]> = {};
      for (const ns of namespaces) {
        const nsType = ns.type || 'other';
        try {
          const tblRes = await getMdpTables(ns.name);
          const children = (((tblRes.data as any)?.data || []) as any[]).map((t: any) => ({
            title: t.name, key: `${ns.name}/${t.name}`, icon: <TableOutlined />, isLeaf: true,
          })).sort((a: any, b: any) => String(a.title || '').localeCompare(String(b.title || '')));
          const node: DataNode = {
            title: `${ns.display || ns.name} (${children.length})`,
            key: ns.name, icon: <FolderOutlined />,
            children: children.length > 0 ? children : undefined,
          };
          if (!groups[nsType]) groups[nsType] = [];
          groups[nsType].push(node);
        } catch {}
      }
      // Group: datasources → "结构化数据", others → separate
      const typeLabels: Record<string, string> = {
        datasource: '结构化数据', files: '非结构化文件',
        ontologies: '本体模型', knowledge_bases: '知识库',
      };
      // 每个分组内的命名空间按名称字母序
      Object.values(groups).forEach(arr => arr.sort((a, b) => String(a.title || '').localeCompare(String(b.title || ''))));
      const nodes: DataNode[] = [];
      // Datasources grouped under "结构化数据"
      if (groups['datasource']?.length) {
        const total = groups['datasource'].reduce((s, c) => s + (c.children?.length || 0), 0);
        nodes.push({ title: `结构化数据 (${total})`, key: 'group_datasource', icon: <FolderOutlined />, children: groups['datasource'] });
      }
      // Other types: show directly
      for (const [nsType, children] of Object.entries(groups)) {
        if (nsType === 'datasource') continue;
        for (const node of children) nodes.push(node);
      }
      // 顶层节点按名称字母序
      nodes.sort((a, b) => String(a.title || '').localeCompare(String(b.title || '')));
      setTreeData(nodes);
      setTreeData(nodes);
    } catch {
      message.error('加载 Catalog 失败，请确认 Polaris 服务正常');
    } finally { setLoading(false); }
  };

  const handleSync = async () => {
    setSyncing(true);
    try {
      await refreshMdpCatalog();
      message.success('元数据扫描已触发，稍后刷新页面查看最新结果');
    } catch {
      message.error('触发扫描失败');
    } finally {
      setSyncing(false);
    }
  };

  const onTreeSelect = async (_keys: any[], info: any) => {
    const key = info.node.key as string;
    if (key.includes('/')) {
      const [ns, table] = key.split('/');
      try {
        const res = await getMdpTableDetail(ns, table);
        const detail: TableDetail = (res.data as any)?.data;
        setSelectedTable(detail);
        // Populate tag editor from properties
        const props = detail.properties || {};
        setEditTags(props.tags || []);
        setEditClassification(props.classification || '');
        setEditDomain(props.domain || '');
        setEditOwner(props.owner || '');
        setEditDescription(props.description || '');
        setTagInput('');
        setDrawerOpen(true);
      } catch {
        message.error('加载表详情失败');
      }
    }
  };

  const handleSaveTags = async () => {
    if (!selectedTable) return;
    setSaving(true);
    try {
      await updateMdpTags(selectedTable.namespace, selectedTable.table_name, {
        tags: editTags,
        classification: editClassification,
        domain: editDomain,
        owner: editOwner,
        description: editDescription,
      });
      // Update local state so the drawer reflects saved values
      setSelectedTable({
        ...selectedTable,
        properties: {
          ...selectedTable.properties,
          tags: editTags,
          classification: editClassification,
          domain: editDomain,
          owner: editOwner,
          description: editDescription,
        },
      });
      message.success('标签和业务属性已保存');
    } catch {
      message.error('保存失败');
    } finally {
      setSaving(false);
    }
  };

  const columns = selectedTable ? [
    { title: '列名', dataIndex: 'name', key: 'name', width: 200 },
    { title: '类型', dataIndex: 'type', key: 'type', width: 120 },
    { title: '注释', dataIndex: 'comment', key: 'comment' },
    { title: '标签', dataIndex: 'tags', key: 'tags', render: (tags: string[]) =>
      tags?.map(t => <Tag key={t} color="blue">{t}</Tag>)
    },
  ] : [];

  const filteredTree = searchText
    ? filterTree(treeData, searchText.toLowerCase())
    : treeData;

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 16 }}>
        <Space>
          <Title level={4} style={{ margin: 0 }}>元数据管理</Title>
          <Tag color="green">主动发现</Tag>
          <Button icon={<SyncOutlined spin={syncing} />} loading={syncing} onClick={handleSync} size="small">
            手动扫描
          </Button>
          <Tag color="blue">自动标注</Tag>
          <Tag color="purple">30min 扫描</Tag>
        </Space>
        <div style={{ display: 'flex', gap: 8 }}>
          <Input
            prefix={<SearchOutlined />}
            placeholder="搜索资产..."
            value={searchText}
            onChange={e => setSearchText(e.target.value)}
            style={{ width: 240 }}
            allowClear
          />
          <ReloadOutlined onClick={loadNamespaces} style={{ fontSize: 18, cursor: 'pointer', marginTop: 8 }} />
        </div>
      </div>
      <Card>
        <Spin spinning={loading}>
          {filteredTree.length > 0 ? (
            <Tree treeData={filteredTree} onSelect={onTreeSelect} showIcon defaultExpandAll />
          ) : (
            <Empty description={loading ? '加载中...' : '暂无数据资产，请先接入数据源'} />
          )}
        </Spin>
      </Card>

      <Drawer
        title={selectedTable?.table_name || '表详情'}
        open={drawerOpen}
        onClose={() => setDrawerOpen(false)}
        width={720}
      >
        {selectedTable && (
          <>
            {/* Table-level tags */}
            {selectedTable.properties && (selectedTable.properties.tags?.length > 0 || selectedTable.properties.classification) && (
              <div style={{ marginBottom: 12 }}>
                {selectedTable.properties.classification && <Tag color="red">{selectedTable.properties.classification}</Tag>}
                {selectedTable.properties.domain && <Tag color="green">{selectedTable.properties.domain}</Tag>}
                {(selectedTable.properties.tags || []).map((t: string, i: number) => <Tag key={i} color="blue">{t}</Tag>)}
                {selectedTable.properties.owner && <span style={{ color: '#888', marginLeft: 8 }}>👤 {selectedTable.properties.owner}</span>}
              </div>
            )}
            {selectedTable.properties?.description && (
              <p style={{ color: '#666', marginBottom: 12 }}>📝 {selectedTable.properties.description}</p>
            )}
            <Table columns={columns} dataSource={selectedTable.columns.map((c, i) => ({ ...c, key: i }))}
              pagination={false} size="small" />
            {selectedTable.sample_data?.length > 0 && (
              <>
                <Title level={5} style={{ marginTop: 16 }}>采样数据</Title>
                <Table dataSource={selectedTable.sample_data.slice(0, 10).map((r: any, i: number) => ({ ...r, _key: i }))}
                  columns={selectedTable.columns.map(c => ({ title: c.name, dataIndex: c.name, key: c.name }))}
                  rowKey="_key" size="small" scroll={{ x: true }} pagination={false} />
              </>
            )}

            <Divider />
            <Title level={5}>资产标签</Title>
            <Space direction="vertical" style={{ width: '100%' }} size="middle">
              <div>
                <Typography.Text strong>标签</Typography.Text>
                <div style={{ marginTop: 4 }}>
                  {editTags.map((tag, idx) => (
                    <Tag key={idx} closable color="blue"
                      onClose={() => setEditTags(editTags.filter((_, i) => i !== idx))}>
                      {tag}
                    </Tag>
                  ))}
                </div>
                <Space style={{ marginTop: 8 }}>
                  <Input
                    size="small"
                    placeholder="输入新标签"
                    value={tagInput}
                    onChange={e => setTagInput(e.target.value)}
                    onPressEnter={() => {
                      const v = tagInput.trim();
                      if (v && !editTags.includes(v)) {
                        setEditTags([...editTags, v]);
                        setTagInput('');
                      }
                    }}
                    style={{ width: 160 }}
                  />
                  <Button size="small" type="dashed" icon={<PlusOutlined />}
                    onClick={() => {
                      const v = tagInput.trim();
                      if (v && !editTags.includes(v)) {
                        setEditTags([...editTags, v]);
                        setTagInput('');
                      }
                    }}>
                    添加标签
                  </Button>
                </Space>
              </div>

              <div>
                <Typography.Text strong>分类级别</Typography.Text>
                <Select
                  value={editClassification || undefined}
                  onChange={v => setEditClassification(v)}
                  placeholder="选择分类级别"
                  allowClear
                  style={{ width: '100%', marginTop: 4 }}
                  options={[
                    { value: 'public', label: '公开 (public)' },
                    { value: 'internal', label: '内部 (internal)' },
                    { value: 'confidential', label: '保密 (confidential)' },
                    { value: 'restricted', label: '受限 (restricted)' },
                  ]}
                />
              </div>

              <div>
                <Typography.Text strong>所属领域</Typography.Text>
                <Input
                  value={editDomain}
                  onChange={e => setEditDomain(e.target.value)}
                  placeholder="例如：金融、医疗、制造"
                  style={{ marginTop: 4 }}
                />
              </div>

              <div>
                <Typography.Text strong>负责人</Typography.Text>
                <Input
                  value={editOwner}
                  onChange={e => setEditOwner(e.target.value)}
                  placeholder="资产负责人"
                  style={{ marginTop: 4 }}
                />
              </div>

              <div>
                <Typography.Text strong>描述</Typography.Text>
                <Input.TextArea
                  value={editDescription}
                  onChange={e => setEditDescription(e.target.value)}
                  placeholder="资产描述信息"
                  rows={3}
                  style={{ marginTop: 4 }}
                />
              </div>

              <Button type="primary" loading={saving} onClick={handleSaveTags}>
                保存
              </Button>
            </Space>
          </>
        )}
      </Drawer>
    </div>
  );
}

function filterTree(nodes: DataNode[], keyword: string): DataNode[] {
  return nodes.reduce<DataNode[]>((acc, node) => {
    const title = String(node.title || node.key).toLowerCase();
    if (title.includes(keyword)) {
      acc.push(node);
    } else if (node.children) {
      const filtered = filterTree(node.children, keyword);
      if (filtered.length > 0) acc.push({ ...node, children: filtered });
    }
    return acc;
  }, []);
}
