import { useEffect, useState, useCallback } from 'react';
import { useNavigate } from 'react-router-dom';
import { Button, Tag, Typography, Space, message, Form, Modal, Table, Select, Drawer } from 'antd';
import { Input } from 'antd';
import { PlusOutlined, DeleteOutlined, ReloadOutlined, ThunderboltOutlined, EditOutlined, LinkOutlined, EyeOutlined, EyeInvisibleOutlined, ApiOutlined } from '@ant-design/icons';
import { getMdpNotebooks, createMdpNotebook, deleteMdpNotebook, deleteMdpNotebooks, updateMdpNotebookModel, updateMdpNotebook } from '@/api/mdp';
import { getActiveProviders } from '@/api/model';
import { isEmbeddingModel } from '@/utils/model';
import { getGitConfig, saveGitConfig, listGitProjects, listGitBranches, getGitToken } from '@/api/git';
import { getToken } from '@/utils/auth';
import NotebookWizard from './NotebookWizard';
import NotebookApiTokenPanel from './NotebookApiTokenPanel';

const { Title, Text } = Typography;

function modelKey(provider: any, m: any) {
  // 第 5 字段为 ignoreSslErrors（1/0），随模型选择一路传到 notebook 容器启动脚本
  return `${provider.id}::${provider.apiUrl}::${provider.apiKey}::${m.modelId}::${provider.ignoreSslErrors ? '1' : '0'}`;
}

function modelLabel(provider: any, m: any) {
  return `${m.name || m.modelId} · ${provider.name}`;
}

// --- List Mode ---
function NotebookList() {
  const navigate = useNavigate();
  const [notebooks, setNotebooks] = useState<any[]>([]);
  const [loading, setLoading] = useState(false);
  const [modalOpen, setModalOpen] = useState(false);
  const [form] = Form.useForm();
  const [submitting, setSubmitting] = useState(false);
  const [providers, setProviders] = useState<any[]>([]);
  const [systemModel, setSystemModel] = useState(localStorage.getItem('ontomind_selected_model') || '');
  const [notebookModels, setNotebookModels] = useState<Record<string, string>>({});
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([]);
  const [searchKeyword, setSearchKeyword] = useState('');
  const [renameModal, setRenameModal] = useState<{ id: string; name: string } | null>(null);
  // Git 连接配置
  const [gitConfig, setGitConfig] = useState<any>(null);
  const [gitModalOpen, setGitModalOpen] = useState(false);
  const [gitForm] = Form.useForm();
  const [gitProjects, setGitProjects] = useState<any[]>([]);
  const [gitBranches, setGitBranches] = useState<any[]>([]);
  const [gitLoadingProjects, setGitLoadingProjects] = useState(false);
  const [gitLoadingBranches, setGitLoadingBranches] = useState(false);
  const [gitSaving, setGitSaving] = useState(false);
  // 点击眼睛显示完整 token（按需向后端取解密后的明文，不在打开时预取）
  const [fullToken, setFullToken] = useState('');
  const [tokenShown, setTokenShown] = useState(false);
  // 对外服务 API 面板
  const [apiPanelOpen, setApiPanelOpen] = useState(false);

  // 模型下拉选项（所有活跃 provider 下的模型，按列表顺序，第一个即为系统默认）
  const modelOptions = providers.flatMap(p =>
    (p.models || []).filter((m: any) => !isEmbeddingModel(m)).map((m: any) => ({ value: modelKey(p, m), label: modelLabel(p, m) }))
  ).sort((a, b) => a.label.localeCompare(b.label));

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const res = await getMdpNotebooks();
      const nbs = (res.data as any)?.data || [];
      setNotebooks(nbs);
      // 从 localStorage 恢复每个 notebook 的模型
      const models: Record<string, string> = {};
      nbs.forEach((nb: any) => {
        const saved = localStorage.getItem(`ontomind_model_${nb.id}`);
        if (saved) models[nb.id] = saved;
      });
      setNotebookModels(models);
    } catch { message.error('加载失败'); }
    finally { setLoading(false); }
  }, []);

  const loadGit = useCallback(async () => {
    try {
      const cfg = await getGitConfig();
      setGitConfig(cfg ?? null);
    } catch { /* 未配置或接口异常忽略 */ }
  }, []);

  useEffect(() => {
    load();
    loadGit();
    getActiveProviders().then(setProviders).catch(() => {});
  }, [load, loadGit]);

  // 系统默认模型 = 下拉框第一个模型（用户未手动选择时自动使用）
  useEffect(() => {
    if (!systemModel && modelOptions.length > 0) {
      const firstModel = modelOptions[0].value;
      setSystemModel(firstModel);
      localStorage.setItem('ontomind_selected_model', firstModel);
    }
  }, [systemModel, modelOptions]);

  const handleSystemModelChange = (key: string) => {
    setSystemModel(key);
    localStorage.setItem('ontomind_selected_model', key);
    if (key) {
      message.info('系统默认模型已切换，下次打开 Notebook 时生效（会重启当前运行环境）');
    }
  };

  const handleNotebookModelChange = async (nbId: string, key: string) => {
    setNotebookModels(prev => ({ ...prev, [nbId]: key }));
    localStorage.setItem(`ontomind_model_${nbId}`, key);
    if (key) {
      const parts = key.split('::');
      try { await updateMdpNotebookModel(nbId, parts[0], parts[3]); } catch {}
      message.info('模型已切换，下次打开 JupyterLab 时生效（会重启当前运行环境）');
    }
  };

  const getModelDisplay = (nbId: string) => {
    const key = notebookModels[nbId] || systemModel;
    if (!key) return <Tag>未选择</Tag>;
    const label = modelOptions.find(o => o.value === key)?.label || key.split('::')[3] || key;
    return <Tag color={notebookModels[nbId] ? 'blue' : 'default'}>{label}</Tag>;
  };

  const handleOpenNotebook = (nbId: string) => {
    const token = getToken();
    if (!token) { message.error('请先登录'); return; }
    const m = notebookModels[nbId] || systemModel;
    const params = new URLSearchParams({ ontomind_token: token });
    if (m) params.set('model', m);
    params.set('notebook_id', nbId);
    // 每个 notebook 使用独立工作区，避免不同作业间窗口互相干扰
    params.set('workspace', `nb_${nbId}`);
    window.open(`/jupyter/hub/login?${params.toString()}`, `jupyterlab-nb-${nbId}`);
  };

  const handleCreate = async () => {
    const values = await form.validateFields();
    setSubmitting(true);
    try {
      const res = await createMdpNotebook({ name: values.name, description: values.description || '' });
      const nbId = (res.data as any)?.data?.id;
      message.success('Notebook 已创建，正在打开 JupyterLab...');
      setModalOpen(false); form.resetFields();
      load();
      const token = getToken();
      if (token) {
        const params = new URLSearchParams({ ontomind_token: token });
        if (systemModel) params.set('model', systemModel);
        if (nbId) {
          params.set('notebook_id', nbId);
          params.set('workspace', `nb_${nbId}`);
        }
        window.open(`/jupyter/hub/login?${params.toString()}`, `jupyterlab-nb-${nbId || Date.now()}`);
      }
    } catch { message.error('创建失败'); }
    finally { setSubmitting(false); }
  };

  const handleDelete = async (id: string) => {
    try { await deleteMdpNotebook(id); message.success('已删除'); localStorage.removeItem(`ontomind_model_${id}`); load(); } catch { message.error('删除失败'); }
  };

  const handleRename = async () => {
    if (!renameModal?.name.trim()) return;
    try {
      await updateMdpNotebook(renameModal.id, { name: renameModal.name.trim() });
      message.success('已重命名');
      setRenameModal(null);
      load();
    } catch { message.error('重命名失败'); }
  };

  // ---- Git 连接配置 ----
  const openGitModal = async () => {
    gitForm.resetFields();
    setGitProjects([]);
    setGitBranches([]);
    setFullToken('');
    setTokenShown(false);
    if (gitConfig) {
      gitForm.setFieldsValue({
        gitlabBaseUrl: gitConfig.gitlabBaseUrl,
        projectId: gitConfig.projectId ? String(gitConfig.projectId) : undefined,
        projectPath: gitConfig.projectPath,
        repoUrl: gitConfig.repoUrl,
        branch: gitConfig.branch,
      });
      // 项目下拉的选项只有点「读取项目」后才加载；重新打开时用已保存 projectPath
      // 造一个占位项，避免项目 Select 把 value 显示成裸的 projectId（如 "1"）。
      // 补 http_url_to_repo/default_branch，保证用户清空后重选不会把 repoUrl 抹空。
      if (gitConfig.projectId) {
        setGitProjects([{
          id: gitConfig.projectId,
          path_with_namespace: gitConfig.projectPath || `项目 ${gitConfig.projectId}`,
          name: gitConfig.projectPath || `项目 ${gitConfig.projectId}`,
          http_url_to_repo: gitConfig.repoUrl || '',
          default_branch: gitConfig.branch || 'main',
        }]);
      }
    }
    setGitModalOpen(true);
  };

  // 点击眼睛：显示/隐藏完整 token（明文按需从后端获取，不在打开时预取）
  const handleToggleToken = async () => {
    if (tokenShown) {
      setTokenShown(false);
      return;
    }
    // 用户已手动输入 token 则直接显示，无需向后端取
    const current = gitForm.getFieldValue('token');
    if (current) {
      setTokenShown(true);
      return;
    }
    let t = fullToken;
    if (!t) {
      try {
        const res = await getGitToken();
        t = res?.token || '';
        if (!t) { message.warning('未保存 Token'); return; }
        setFullToken(t);
      } catch { message.error('读取 Token 失败'); return; }
    }
    gitForm.setFieldsValue({ token: t });
    setTokenShown(true);
  };

  const handleReadProjects = async () => {
    const base = gitForm.getFieldValue('gitlabBaseUrl');
    const token = gitForm.getFieldValue('token');
    if (!base) { message.warning('请先填写 GitLab 地址'); return; }
    if (!token && !gitConfig?.tokenMasked) { message.warning('请先填写 Token'); return; }
    setGitLoadingProjects(true);
    try {
      const projects = await listGitProjects(base, token);
      setGitProjects(projects || []);
      message.success(`读取到 ${(projects || []).length} 个项目`);
    } catch (e: any) { message.error(e?.message || '读取项目失败'); }
    finally { setGitLoadingProjects(false); }
  };

  const handleReadBranches = async () => {
    const base = gitForm.getFieldValue('gitlabBaseUrl');
    const token = gitForm.getFieldValue('token');
    const projectId = gitForm.getFieldValue('projectId');
    if (!base || !projectId) { message.warning('请先填写 GitLab 地址并选择项目'); return; }
    if (!token && !gitConfig?.tokenMasked) { message.warning('请先填写 Token'); return; }
    setGitLoadingBranches(true);
    try {
      const branches = await listGitBranches(base, token, String(projectId));
      setGitBranches(branches || []);
      message.success(`读取到 ${(branches || []).length} 个分支`);
    } catch (e: any) { message.error(e?.message || '读取分支失败'); }
    finally { setGitLoadingBranches(false); }
  };

  const handleGitProjectChange = async (projectId: string) => {
    gitForm.setFieldsValue({ projectId });
    const proj = (gitProjects || []).find((p) => String(p.id) === String(projectId));
    if (!proj) return;
    gitForm.setFieldsValue({
      repoUrl: proj.http_url_to_repo || '',
      projectPath: proj.path_with_namespace || '',
    });
    setGitBranches([]);
    const base = gitForm.getFieldValue('gitlabBaseUrl');
    const token = gitForm.getFieldValue('token');
    if (base && (token || gitConfig?.tokenMasked)) {
      setGitLoadingBranches(true);
      try {
        const branches = await listGitBranches(base, token, String(projectId));
        setGitBranches(branches || []);
        const def = proj.default_branch || (branches?.[0]?.name) || 'main';
        gitForm.setFieldsValue({ branch: def });
      } catch { /* 忽略自动读分支失败，用户可手动点读取分支 */ }
      finally { setGitLoadingBranches(false); }
    }
  };

  const handleSaveGit = async () => {
    const v = gitForm.getFieldsValue();
    setGitSaving(true);
    try {
      await saveGitConfig({
        gitlabBaseUrl: v.gitlabBaseUrl || undefined,
        projectId: v.projectId ? String(v.projectId) : undefined,
        projectPath: v.projectPath || undefined,
        repoUrl: v.repoUrl || undefined,
        branch: v.branch || undefined,
        token: v.token || undefined,
      });
      message.success('Git 连接已保存');
      setGitModalOpen(false);
      await loadGit();
    } catch (e: any) { message.error(e?.message || '保存失败'); }
    finally { setGitSaving(false); }
  };

  const handleBatchDelete = () => {
    if (selectedRowKeys.length === 0) return;
    Modal.confirm({
      title: '确认批量删除',
      content: `确定要删除选中的 ${selectedRowKeys.length} 个 Notebook 吗？此操作不可撤销。`,
      okText: '确认删除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteMdpNotebooks(selectedRowKeys as string[]);
          message.success(`已删除 ${selectedRowKeys.length} 个 Notebook`);
          // Clear model cache for deleted notebooks
          (selectedRowKeys as string[]).forEach(id => localStorage.removeItem(`ontomind_model_${id}`));
          setSelectedRowKeys([]);
          load();
        } catch { message.error('批量删除失败'); }
      },
    });
  };

  const getFilteredNotebooks = () => {
    let list = notebooks;
    const kw = searchKeyword.trim().toLowerCase();
    if (kw) {
      list = notebooks.filter((nb) => {
        const fields = [nb.name, nb.description];
        return fields.some((f) => f && String(f).toLowerCase().includes(kw));
      });
    }
    // 作业类：按创建时间倒序
    return list.slice().sort((a: any, b: any) =>
      new Date(b.created_at || 0).getTime() - new Date(a.created_at || 0).getTime());
  };

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', marginBottom: 16 }}>
        <Title level={4} style={{ margin: 0 }}>Notebook AI</Title>
        <Space>
          <Input.Search
            placeholder="输入关键词过滤..."
            allowClear
            value={searchKeyword}
            onChange={(e) => setSearchKeyword(e.target.value)}
            onSearch={(v) => setSearchKeyword(v)}
            style={{ width: 240 }}
          />
          <ReloadOutlined onClick={load} style={{ fontSize: 18, cursor: 'pointer', marginTop: 8 }} />
          <Text type="secondary">系统默认：</Text>
          <Select id="notebook-model-select" style={{ width: 240 }} placeholder="系统默认模型"
            value={systemModel || undefined} onChange={handleSystemModelChange}
            showSearch optionFilterProp="label" options={modelOptions} allowClear />
          {selectedRowKeys.length > 0 && (
            <Button danger icon={<DeleteOutlined />} onClick={handleBatchDelete}>
              批量删除 ({selectedRowKeys.length})
            </Button>
          )}
          <Button icon={<LinkOutlined />} onClick={openGitModal}>
            {gitConfig?.repoUrl ? `Git: ${gitConfig.branch || 'main'}` : 'Git 连接'}
          </Button>
          <Button icon={<ApiOutlined />} onClick={() => setApiPanelOpen(true)}>
            对外服务 API
          </Button>
          <Button id="notebook-create-btn" type="primary" icon={<PlusOutlined />}
            onClick={() => { form.resetFields(); setModalOpen(true); }}>新建 Notebook</Button>
        </Space>
      </div>
      <NotebookWizard />
      <div id="notebook-list-table">
        {notebooks.length > 0 ? (
          <Table dataSource={getFilteredNotebooks()} rowKey="id" loading={loading}
            pagination={{ defaultPageSize: 10, showSizeChanger: true, showTotal: (t) => `共 ${t} 条` }}
            rowSelection={{
              selectedRowKeys,
              onChange: (keys) => setSelectedRowKeys(keys),
            }}
            columns={[
              { title: '作业名', dataIndex: 'name', key: 'name', width: 150,
                render: (n: string, r: any) => <a onClick={() => handleOpenNotebook(r.id)}>{n}</a> },
              { title: 'AI 模型', dataIndex: 'id', key: 'model', width: 240,
                render: (id: string) => (
                  <Select size="small" style={{ width: 220 }} placeholder="未选择"
                    value={notebookModels[id] || systemModel || undefined}
                    onChange={(v) => handleNotebookModelChange(id, v)}
                    showSearch optionFilterProp="label" options={modelOptions} allowClear />
                ) },
              { title: '描述', dataIndex: 'description', key: 'desc', width: 180, ellipsis: true },
              { title: '创建时间', dataIndex: 'created_at', key: 'time', width: 160 },
              { title: '操作', key: 'actions', width: 160, render: (_: any, r: any) => (
                <Space>
                  <Button size="small" type="link" icon={<ThunderboltOutlined />} onClick={() => handleOpenNotebook(r.id)}>打开</Button>
                  <Button size="small" type="link" icon={<EditOutlined />} onClick={() => setRenameModal({ id: r.id, name: r.name })} />
                  <Button size="small" type="link" danger icon={<DeleteOutlined />} onClick={() => handleDelete(r.id)} />
                </Space>
              )},
            ]} />
        ) : <div style={{ textAlign: 'center', padding: 40, color: '#999' }}>暂无 Notebook，点击上方按钮创建</div>}
      </div>

      <Modal title="重命名" open={!!renameModal} onOk={handleRename}
        onCancel={() => setRenameModal(null)} okText="保存">
        <Input value={renameModal?.name || ''} onChange={e => setRenameModal(prev => prev ? { ...prev, name: e.target.value } : null)} />
      </Modal>

      <Modal title="新建 Notebook" open={modalOpen} onOk={handleCreate} onCancel={() => setModalOpen(false)} confirmLoading={submitting}>
        <Form form={form} layout="vertical">
          <Form.Item label="名称" name="name" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如：销售数据分析" />
          </Form.Item>
          <Form.Item label="描述" name="description">
            <Input.TextArea rows={3} placeholder="可选描述" />
          </Form.Item>
        </Form>
      </Modal>

      <Modal title="Git 连接配置" open={gitModalOpen} onOk={handleSaveGit}
        onCancel={() => setGitModalOpen(false)} confirmLoading={gitSaving} okText="保存" width={560}>
        <Form form={gitForm} layout="vertical">
          <Form.Item label="GitLab 地址" name="gitlabBaseUrl">
            <Input placeholder="https://gitlab.example.com（可选）" />
          </Form.Item>
          <Form.Item label="Access Token" name="token" extra="读取项目/分支时需要；留空则沿用已保存 Token，点击右侧眼睛显示完整 Token">
            <Input
              type={tokenShown ? 'text' : 'password'}
              placeholder={gitConfig?.tokenMasked ? `已保存：${gitConfig.tokenMasked}（留空沿用）` : 'PRIVATE-TOKEN'}
              suffix={
                <span
                  onClick={handleToggleToken}
                  style={{ cursor: 'pointer', color: tokenShown ? '#1677ff' : undefined, display: 'inline-flex', alignItems: 'center' }}
                >
                  {tokenShown ? <EyeInvisibleOutlined /> : <EyeOutlined />}
                </span>
              }
            />
          </Form.Item>
          <div style={{ marginBottom: 12 }}>
            <Button onClick={handleReadProjects} loading={gitLoadingProjects} style={{ marginRight: 8 }}>读取项目</Button>
            <Button onClick={handleReadBranches} loading={gitLoadingBranches}>读取分支</Button>
          </div>
          <Form.Item label="项目" name="projectId">
            <Select
              placeholder="先点击「读取项目」（可选）"
              onChange={handleGitProjectChange}
              options={(gitProjects || []).map((p: any) => ({ value: String(p.id), label: p.path_with_namespace || p.name })).sort((a: any, b: any) => String(a.label || '').localeCompare(String(b.label || '')))}
              showSearch optionFilterProp="label"
              allowClear
            />
          </Form.Item>
          <Form.Item label="仓库 URL" name="repoUrl">
            <Input placeholder="选择项目后自动填充（可选）" />
          </Form.Item>
          <Form.Item label="分支" name="branch">
            <Select placeholder="选择分支（可选）" options={(gitBranches || []).map((b: any) => ({ value: b.name, label: b.name })).sort((a: any, b: any) => String(a.label || '').localeCompare(String(b.label || '')))} showSearch optionFilterProp="label" allowClear />
          </Form.Item>
          <Form.Item name="projectPath" hidden><Input /></Form.Item>
        </Form>
      </Modal>

      <Drawer
        title="Notebook 对外服务 API"
        open={apiPanelOpen}
        onClose={() => setApiPanelOpen(false)}
        width={720}
        destroyOnClose
      >
        <NotebookApiTokenPanel />
      </Drawer>
    </div>
  );
}

export default function MdpNotebookPage() {
  return <NotebookList />;
}
