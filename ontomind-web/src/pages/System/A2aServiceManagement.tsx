import React, { useState, useEffect, useCallback } from 'react';
import { copyToClipboard } from '@/utils/clipboard';
import { displayGraphUri } from '@/utils/format';
import {
  Typography, Tabs, Card, Form, Input, InputNumber, Switch, Button,
  Select, Tag, Space, Divider, message, Spin, Empty, Popconfirm, Modal,
  Table, Badge, Tooltip, Row, Col,
} from 'antd';
import {
  LinkOutlined, ApiOutlined, PlusOutlined, DeleteOutlined,
  CopyOutlined, ReloadOutlined, EditOutlined, SendOutlined,
  CheckCircleOutlined, CloseCircleOutlined, ExportOutlined,
  SearchOutlined, SettingOutlined, KeyOutlined, SafetyOutlined,
  ThunderboltOutlined, NodeIndexOutlined, GlobalOutlined,
} from '@ant-design/icons';
import {
  getA2AConfig, updateA2AConfig, getAgentCard, checkA2AHealth,
  getA2ATasks, discoverRemoteAgent, testA2AEndpoint, getInstanceBases,
  type A2AConfig, type A2AClientConfig, type A2AServerConfig,
  type A2ATask, type RemoteAgentCard, type InstanceBase,
} from '@/api/a2a';
import { getDataSourceList } from '@/api/datasource';
import { getAvailableMcpServers } from '@/api/mcpServer';

const { Text, Title } = Typography;

// ── 常量 ──

const EMPTY_CLIENT: A2AClientConfig = {
  id: '',
  name: '',
  enabled: true,
  discovery: { mode: 'wellknown', cardUrl: '' },
  auth: { type: 'bearer', bearerToken: '' },
  capabilities: { allowedSkills: [], verifyCardSignature: false },
  policy: { streaming: true, timeoutMs: 30000, retry: 3, contextSharing: 'session' },
};

/** Ensure the loaded config has complete default structure */
function sanitizeConfig(raw: unknown): A2AConfig {
  const obj = (raw || {}) as Record<string, unknown>;
  const a2a = (obj.a2a || {}) as Record<string, unknown>;
  return {
    a2a: {
      enabled: (a2a.enabled as boolean) ?? false,
      protocol_version: (a2a.protocol_version as string) || '1.0.0',
      server: {
        rpc_path: ((a2a.server as any)?.rpc_path as string) || '/a2a',
        card_path: ((a2a.server as any)?.card_path as string) || '/.well-known/agent-card.json',
        protocol_version: ((a2a.server as any)?.protocol_version as string) || '1.0.0',
        signCard: ((a2a.server as any)?.signCard as boolean) ?? false,
        agent: {
          name: ((a2a.server as any)?.agent?.name as string) || 'OntoMind 本体智能体',
          version: ((a2a.server as any)?.agent?.version as string) || '1.0.0',
          description: ((a2a.server as any)?.agent?.description as string) || '提供本体知识查询、构建、推理验证能力，支持多智能体协同访问',
          url: ((a2a.server as any)?.agent?.url as string) || window.location.origin,
          documentationUrl: ((a2a.server as any)?.agent?.documentationUrl as string) || '',
          provider: {
            organization: ((a2a.server as any)?.agent?.provider?.organization as string) || 'OntoMind',
            url: ((a2a.server as any)?.agent?.provider?.url as string) || window.location.origin,
            contactEmail: ((a2a.server as any)?.agent?.provider?.contactEmail as string) || '',
          },
          capabilities: {
            streaming: ((a2a.server as any)?.agent?.capabilities?.streaming as boolean) ?? true,
            pushNotifications: ((a2a.server as any)?.agent?.capabilities?.pushNotifications as boolean) ?? false,
            extendedAgentCard: ((a2a.server as any)?.agent?.capabilities?.extendedAgentCard as boolean) ?? false,
          },
          defaultInputModes: ((a2a.server as any)?.agent?.defaultInputModes as string[]) || ['text'],
          defaultOutputModes: ((a2a.server as any)?.agent?.defaultOutputModes as string[]) || ['text'],
        },
        security: {
          auth_method: (((a2a.server as any)?.security?.auth_method as string) || 'bearer') as any,
          bearer: (a2a.server as any)?.security?.bearer || {},
          apiKey: (a2a.server as any)?.security?.apiKey || {},
          oauth2: (a2a.server as any)?.security?.oauth2 || {},
          allowed_callers: ((a2a.server as any)?.security?.allowed_callers as string[]) || [],
        },
        publishedSkills: ((a2a.server as any)?.publishedSkills as string[]) || [],
        publishedInstanceBases: ((a2a.server as any)?.publishedInstanceBases as string[]) || [],
        publishedDatasources: ((a2a.server as any)?.publishedDatasources as string[]) || [],
        publishedMcpServers: ((a2a.server as any)?.publishedMcpServers as string[]) || [],
      },
      clients: ((a2a.clients as any[]) || []).map((c: any) => ({
        ...EMPTY_CLIENT,
        ...c,
        discovery: { mode: 'wellknown', cardUrl: '', ...(c.discovery || {}) },
        auth: { type: 'bearer', ...(c.auth || {}) },
        capabilities: { allowedSkills: [], verifyCardSignature: false, ...(c.capabilities || {}) },
        policy: { streaming: true, timeoutMs: 30000, retry: 3, contextSharing: 'session', ...(c.policy || {}) },
      })),
      policy: {
        maxConcurrency: ((a2a.policy as any)?.maxConcurrency as number) || 5,
        heartbeatSec: ((a2a.policy as any)?.heartbeatSec as number) || 30,
        taskTTL: ((a2a.policy as any)?.taskTTL as number) || 86400,
      },
    },
  };
}

const AUTH_TYPE_OPTIONS = [
  { value: 'bearer', label: 'Bearer Token' },
  { value: 'apiKey', label: 'API Key' },
  { value: 'oauth2', label: 'OAuth 2.0' },
];

const DISCOVERY_MODE_OPTIONS = [
  { value: 'wellknown', label: 'Well-Known URI 自动发现' },
  { value: 'registry', label: '注册中心查询' },
  { value: 'paste', label: '粘贴 Agent Card JSON' },
];

const CONTEXT_SHARING_OPTIONS = [
  { value: 'none', label: '无 — 每次独立调用' },
  { value: 'session', label: '会话级 — 同 context 共享' },
  { value: 'full', label: '完全共享 — 跨 context 传递' },
];

// ── 主组件 ──

const A2aServiceManagement: React.FC = () => {
  const [activeTab, setActiveTab] = useState<string>('server');

  return (
    <div style={{ padding: '0 0' }}>
      <div style={{ display: 'flex', alignItems: 'center', marginBottom: 16 }}>
        <div>
          <Title level={4} style={{ margin: 0 }}>A2A 服务</Title>
          <Text type="secondary" style={{ fontSize: 13 }}>
            管理 Agent-to-Agent 协议连接，实现多智能体平台协同访问
          </Text>
        </div>
      </div>

      <Tabs
        activeKey={activeTab}
        onChange={setActiveTab}
        items={[
          {
            key: 'server',
            label: (
              <span>
                <NodeIndexOutlined />
                <span style={{ marginLeft: 6 }}>服务端暴露</span>
              </span>
            ),
            children: <ServerExposeTab />,
          },
          {
            key: 'clients',
            label: (
              <span>
                <ApiOutlined />
                <span style={{ marginLeft: 6 }}>客户端接入</span>
              </span>
            ),
            children: <ClientAccessTab />,
          },
        ]}
      />
    </div>
  );
};

// ══════════════════════════════════════════════════════════
// Tab 1: 服务端暴露
// ══════════════════════════════════════════════════════════

const ServerExposeTab: React.FC = () => {
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [config, setConfig] = useState<A2AConfig | null>(null);
  const [healthStatus, setHealthStatus] = useState<string>('checking');
  const [cardPreview, setCardPreview] = useState<Record<string, unknown> | null>(null);
  const [selectedSkills, setSelectedSkills] = useState<string[]>([]);
  const [instanceBases, setInstanceBases] = useState<InstanceBase[]>([]);
  const [selectedInstanceBases, setSelectedInstanceBases] = useState<string[]>([]);
  // 虚拟库：数据库（数据源名称）+ 外部 MCP 服务名称
  const [datasourceOptions, setDatasourceOptions] = useState<{ id: string; name: string }[]>([]);
  const [mcpOptions, setMcpOptions] = useState<{ id: string; name: string }[]>([]);
  const [selectedDatasources, setSelectedDatasources] = useState<string[]>([]);
  const [selectedMcpServers, setSelectedMcpServers] = useState<string[]>([]);
  const [testResult, setTestResult] = useState<string>('');
  const [cardTestResult, setCardTestResult] = useState<string>('');
  const [skillSearchText, setSkillSearchText] = useState<string>('');
  const [instanceBaseSearchText, setInstanceBaseSearchText] = useState<string>('');

  const loadConfig = useCallback(async () => {
    try {
      const cfg = await getA2AConfig();
      const sanitized = sanitizeConfig(cfg);
      setConfig(sanitized);
      // 已保存的发布列表直接恢复；空列表留待 fetchCard 自动补全
      setSelectedSkills(sanitized.a2a.server.publishedSkills || []);
      setSelectedInstanceBases(sanitized.a2a.server.publishedInstanceBases || []);
      setSelectedDatasources(sanitized.a2a.server.publishedDatasources || []);
      setSelectedMcpServers(sanitized.a2a.server.publishedMcpServers || []);
    } catch {
      message.error('加载配置失败');
    }
    setLoading(false);
  }, []);

  useEffect(() => { loadConfig(); }, [loadConfig]);

  useEffect(() => {
    let timer: ReturnType<typeof setInterval>;
    if (config?.a2a?.enabled) {
      setHealthStatus('checking');
      checkA2AHealth().then(h => setHealthStatus(h.status)).catch(() => setHealthStatus('DOWN'));
      timer = setInterval(() => {
        checkA2AHealth().then(h => setHealthStatus(h.status)).catch(() => setHealthStatus('DOWN'));
      }, 30000);
    } else {
      setHealthStatus('DISABLED');
    }
    return () => clearInterval(timer);
  }, [config?.a2a?.enabled]);

  // Skills + 实例化库清单自动刷新（每60秒拉取最新 Agent Card）
  useEffect(() => {
    let timer: ReturnType<typeof setInterval>;
    if (config?.a2a?.enabled) {
      const fetchCard = async () => {
        try {
          const card = await getAgentCard(true);
          setCardPreview(card);
          setSelectedSkills(prev => {
            if (prev.length > 0) return prev;
            const ids = ((card as any)?.skills || []).map((s: any) => s.id);
            return ids.filter((id: string) => id === 'hermes-agent' || id.startsWith('mcp-'));
          });
          // 同时从 card 中提取实例化库
          const ibs = ((card as any)?.instanceBases || []) as InstanceBase[];
          if (ibs.length > 0) {
            setInstanceBases(ibs);
            setSelectedInstanceBases(prev => {
              if (prev.length > 0) return prev;
              return ibs.map((ib: InstanceBase) => ib.id);
            });
          }
        } catch {}
      };
      fetchCard();
      // 首次可能因为配置未写入而 503，3 秒后重试
      const retryTimer = setTimeout(fetchCard, 3000);
      timer = setInterval(fetchCard, 60000);
      return () => { clearTimeout(retryTimer); clearInterval(timer); };
    }
    return () => clearInterval(timer);
  }, [config?.a2a?.enabled]);

  // 虚拟库选项：数据库（数据源）+ 外部 MCP 服务（启用中）
  useEffect(() => {
    getDataSourceList({ page: 0, size: 1000 })
      .then((res: any) => {
        const list = Array.isArray(res) ? res : (res?.content || []);
        setDatasourceOptions(list.map((d: any) => ({ id: d.id, name: d.name || d.id })));
      })
      .catch(() => {});
    getAvailableMcpServers()
      .then((list) => setMcpOptions((list || []).map((s: any) => ({ id: s.id, name: s.name }))))
      .catch(() => {});
  }, []);

  const handleSave = async () => {
    if (!config) return;
    setSaving(true);
    try {
      // 保存前将当前勾选的 selectedSkills 同步到 publishedSkills，
      // 确保用户通过表格勾选的技能不会因点击"保存配置"而丢失。
      const configToSave = {
        ...config,
        a2a: {
          ...config.a2a,
          server: {
            ...config.a2a.server,
            publishedSkills: selectedSkills,
            publishedInstanceBases: selectedInstanceBases,
            publishedDatasources: selectedDatasources,
            publishedMcpServers: selectedMcpServers,
          },
        },
      };
      await updateA2AConfig(configToSave);
      setConfig(configToSave);
      message.success('配置已保存');
      // 刷新 Agent Card 预览
      try { setCardPreview(await getAgentCard(true)); } catch { /* ok */ }
    } catch {
      message.error('保存失败');
    }
    setSaving(false);
  };

  // 加载实例化库列表
  const fetchInstanceBases = useCallback(async () => {
    try {
      const res = await getInstanceBases();
      setInstanceBases(res.instanceBases || []);
      setSelectedInstanceBases(prev => {
        if (prev.length > 0) return prev;
        return res.publishedInstanceBases || [];
      });
    } catch { /* 非关键，忽略 */ }
  }, []);

  // 刷新全部 Skill + 实例化库列表
  const handleRefreshCard = async () => {
    try {
      const card = await getAgentCard(true);
      setCardPreview(card);
      await fetchInstanceBases();
      message.success(`已刷新: ${(card as any)?.skills?.length || 0} 个 Skills, ${instanceBases.length} 个实例库`);
    } catch (e: any) {
      message.error(`刷新失败: ${e.message}`);
    }
  };

  // 单独保存实例化库选择
  const saveInstanceBaseSelection = async () => {
    if (!config) return;
    try {
      const configToSave = {
        ...config,
        a2a: {
          ...config.a2a,
          server: {
            ...config.a2a.server,
            publishedInstanceBases: selectedInstanceBases,
          },
        },
      };
      await updateA2AConfig(configToSave);
      setConfig(configToSave);
      message.success('实例化库选择已保存');
    } catch {
      message.error('保存实例化库选择失败');
    }
  };

  // 测试对外 Agent Card（非预览，只返回已发布的 Skill）
  const handleTestCard = async () => {
    try {
      setCardTestResult('检测中...');
      const card = await getAgentCard(false);
      const skillCount = (card as any)?.skills?.length || 0;
      setCardTestResult(`✓ Agent Card 正常: ${skillCount} 个已发布 Skill\n${JSON.stringify(card, null, 2).slice(0, 3000)}`);
    } catch (e: any) {
      setCardTestResult(`✗ 检测失败: ${e.message}`);
    }
  };

  const handleTestEndpoint = async () => {
    try {
      setTestResult('测试中...');
      const result = await testA2AEndpoint('ping');

      setTestResult(`✓ 端点正常: ${JSON.stringify(result).slice(0, 500)}`);
    } catch (e: any) {
      setTestResult(`✗ 端点异常: ${e.message}`);
    }
  };

  if (loading) {
    return <div style={{ textAlign: 'center', padding: 60 }}><Spin tip="加载配置..." /></div>;
  }

  const server = config?.a2a?.server;
  const agent = server?.agent;
  const security = server?.security;

  return (
    <div style={{ maxWidth: 900 }}>
      {/* 启用开关 + 状态 */}
      <Card size="small" style={{ marginBottom: 16 }}>
        <Row align="middle" justify="space-between">
          <Col>
            <Space>
              <Switch
                checked={config?.a2a?.enabled ?? false}
                loading={saving}
                onChange={async v => {
                  if (!config) return;
                  setHealthStatus(v ? 'checking' : 'DISABLED');
                  const next = { ...config, a2a: { ...config.a2a, enabled: v } };
                  setConfig(next);
                  setSaving(true);
                  try { await updateA2AConfig(next); message.success(v ? 'A2A 服务已启用' : 'A2A 服务已停用'); }
                  catch { message.error('切换失败'); setConfig(config); setHealthStatus(config.a2a.enabled ? 'UP' : 'DISABLED'); }
                  setSaving(false);
                }}
              />
              <Text strong>启用 A2A 服务端点</Text>
            </Space>
          </Col>
          <Col>
            <Space>
              <Text type="secondary">状态:</Text>
              <Badge
                status={healthStatus === 'UP' ? 'success' : healthStatus === 'checking' ? 'processing' : healthStatus === 'DISABLED' ? 'default' : 'error'}
                text={healthStatus === 'UP' ? '运行中' : healthStatus === 'checking' ? '检测中' : healthStatus === 'DISABLED' ? '已停用' : '异常'}
              />
              <Text type="secondary" style={{ fontSize: 12 }}>
                端点: {config?.a2a?.server?.agent?.url || window.location.origin}{server?.rpc_path}
              </Text>
            </Space>
          </Col>
        </Row>
      </Card>

      {/* 身份配置 */}
      <Card size="small" title={<><SettingOutlined /> 身份配置</>} style={{ marginBottom: 16 }}>
        <Row gutter={[16, 12]}>
          <Col span={12}>
            <Text strong style={{ fontSize: 12 }}>名称 *</Text>
            <Input value={agent?.name} onChange={e => setConfig(prev => prev ? {
              ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, name: e.target.value } } },
            } : prev)} />
          </Col>
          <Col span={12}>
            <Text strong style={{ fontSize: 12 }}>版本 *</Text>
            <Input value={agent?.version} onChange={e => setConfig(prev => prev ? {
              ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, version: e.target.value } } },
            } : prev)} />
          </Col>
          <Col span={24}>
            <Text strong style={{ fontSize: 12 }}>描述 *</Text>
            <Input.TextArea rows={2} value={agent?.description} onChange={e => setConfig(prev => prev ? {
              ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, description: e.target.value } } },
            } : prev)} />
          </Col>
          <Col span={12}>
            <Text strong style={{ fontSize: 12 }}>服务 URL *</Text>
            <Input value={agent?.url} onChange={e => setConfig(prev => prev ? {
              ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, url: e.target.value } } },
            } : prev)} />
          </Col>
          <Col span={12}>
            <Text strong style={{ fontSize: 12 }}>文档链接</Text>
            <Input value={agent?.documentationUrl} onChange={e => setConfig(prev => prev ? {
              ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, documentationUrl: e.target.value } } },
            } : prev)} placeholder="可选" />
          </Col>
        </Row>

        <Divider style={{ margin: '12px 0' }} />
        <Text strong style={{ fontSize: 12 }}>提供方信息 (可选)</Text>
        <Row gutter={[16, 12]} style={{ marginTop: 4 }}>
          <Col span={8}>
            <Input placeholder="组织名称" value={agent?.provider?.organization}
              onChange={e => setConfig(prev => prev ? {
                ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, provider: { ...prev.a2a.server.agent.provider, organization: e.target.value } } } },
              } : prev)} />
          </Col>
          <Col span={8}>
            <Input placeholder="主页 URL" value={agent?.provider?.url}
              onChange={e => setConfig(prev => prev ? {
                ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, provider: { ...prev.a2a.server.agent.provider, url: e.target.value } } } },
              } : prev)} />
          </Col>
          <Col span={8}>
            <Input placeholder="联系邮箱" value={agent?.provider?.contactEmail}
              onChange={e => setConfig(prev => prev ? {
                ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, provider: { ...prev.a2a.server.agent.provider, contactEmail: e.target.value } } } },
              } : prev)} />
          </Col>
        </Row>
      </Card>

      {/* 端点配置 — A2A 复用 Agent 服务端口，无需配置 host/port */}
      <Card size="small" title={<><GlobalOutlined /> 端点路径</>} style={{ marginBottom: 16 }}>
        <Row gutter={[16, 12]}>
          <Col span={12}>
            <Text strong style={{ fontSize: 12 }}>JSON-RPC 路径</Text>
            <Input value={server?.rpc_path} onChange={e => setConfig(prev => prev ? {
              ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, rpc_path: e.target.value } },
            } : prev)} />
          </Col>
          <Col span={12}>
            <Text strong style={{ fontSize: 12 }}>Agent Card 路径</Text>
            <Input value={server?.card_path} onChange={e => setConfig(prev => prev ? {
              ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, card_path: e.target.value } },
            } : prev)} />
          </Col>
        </Row>
      </Card>

      {/* 能力声明 */}
      <Card size="small" title={<><ThunderboltOutlined /> 能力声明</>} style={{ marginBottom: 16 }}>
        <Space direction="vertical" style={{ width: '100%' }}>
          <Space size="large">
            <Space>
              <Switch checked={agent?.capabilities?.streaming ?? true}
                onChange={v => setConfig(prev => prev ? {
                  ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, capabilities: { ...prev.a2a.server.agent.capabilities, streaming: v } } } },
                } : prev)} />
              <Text>流式推送 (streaming)</Text>
            </Space>
            <Space>
              <Switch checked={agent?.capabilities?.pushNotifications ?? false}
                onChange={v => setConfig(prev => prev ? {
                  ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, capabilities: { ...prev.a2a.server.agent.capabilities, pushNotifications: v } } } },
                } : prev)} />
              <Text>异步推送 (pushNotifications)</Text>
            </Space>
            <Space>
              <Switch checked={agent?.capabilities?.extendedAgentCard ?? false}
                onChange={v => setConfig(prev => prev ? {
                  ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, agent: { ...prev.a2a.server.agent, capabilities: { ...prev.a2a.server.agent.capabilities, extendedAgentCard: v } } } },
                } : prev)} />
              <Text>扩展 Card (私有技能隔离)</Text>
            </Space>
          </Space>
          <Space>
            <Switch checked={server?.signCard ?? false}
              onChange={v => setConfig(prev => prev ? {
                ...prev, a2a: { ...prev.a2a, server: { ...prev.a2a.server, signCard: v } },
              } : prev)} />
            <Text>JWS 签名 (跨组织接入建议开启)</Text>
          </Space>
        </Space>
      </Card>

      {/* Skills 可编辑清单 */}
      <Card size="small" style={{ marginBottom: 16 }}
        title={
          <Space>
            <span>Skills 清单</span>
            {cardPreview && (
              <Tag color="blue">{(cardPreview as any)?.skills?.length || 0} 个可用</Tag>
            )}
            <Tag color="green">{selectedSkills.length} 个已发布</Tag>
          </Space>
        }
        extra={
          <Button size="small" onClick={handleRefreshCard} icon={<ReloadOutlined />}>刷新</Button>
        }>
        {cardPreview ? (() => {
          const allSkills: any[] = (cardPreview as any)?.skills || [];
          const searchLower = skillSearchText.trim().toLowerCase();
          const filteredSkills = searchLower
            ? allSkills.filter((s: any) =>
                s.id?.toLowerCase().includes(searchLower) ||
                (s.name || '').toLowerCase().includes(searchLower) ||
                (s.description || '').toLowerCase().includes(searchLower)
              )
            : allSkills;
          const filteredIds = new Set<string>(filteredSkills.map((s: any) => s.id));

          return (
          <>
            <Space style={{ marginBottom: 8 }}>
              <Button size="small" onClick={() => setSelectedSkills(allSkills.map((s: any) => s.id))}>全选</Button>
              <Button size="small" onClick={() => setSelectedSkills([])}>取消全选</Button>
              <Button size="small" onClick={async () => {
                const next = { ...config!, a2a: { ...config!.a2a, server: { ...config!.a2a.server, publishedSkills: selectedSkills } } };
                setConfig(next);
                setSaving(true);
                try { await updateA2AConfig(next); message.success(`已发布 ${selectedSkills.length} 个 Skills`); }
                catch { message.error('保存失败'); }
                setSaving(false);
              }} type="primary" icon={<CheckCircleOutlined />} loading={saving}>保存选择</Button>
            </Space>
            <Input
              style={{ marginBottom: 8 }}
              placeholder="搜索 Skill (ID / 名称 / 描述)..."
              prefix={<SearchOutlined />}
              allowClear
              value={skillSearchText}
              onChange={e => setSkillSearchText(e.target.value)}
            />
            <Table
              size="small"
              dataSource={filteredSkills.slice().sort((a: any, b: any) => String(a.name || '').localeCompare(String(b.name || '')))}
              rowKey="id"
              pagination={false}
              scroll={{ y: 350 }}
              locale={{ emptyText: skillSearchText ? '无匹配的 Skill' : '暂无数据' }}
              rowSelection={{
                selectedRowKeys: selectedSkills.filter(id => filteredIds.has(id)),
                onChange: (keys) => {
                  // 保留不在当前搜索视图中的已选 skill，与当前视图中新勾选的合并
                  const hiddenSelected = selectedSkills.filter(id => !filteredIds.has(id));
                  setSelectedSkills([...hiddenSelected, ...(keys as string[])]);
                },
              }}
              columns={[
                { title: 'Skill名称', dataIndex: 'name', width: 180, ellipsis: true },
                { title: '描述', dataIndex: 'description', ellipsis: true },
                {
                  title: '标签', dataIndex: 'tags', width: 160,
                  render: (tags: string[]) => tags?.slice(0, 2).map(t => <Tag key={t} style={{ fontSize: 11 }}>{t}</Tag>),
                },
              ]}
            />
          </>
          );
        })() : (
          <Empty description="点击刷新获取 Skills 清单" image={Empty.PRESENTED_IMAGE_SIMPLE} />
        )}
      </Card>

      {/* 本体实例化库清单 */}
      <Card size="small" style={{ marginBottom: 16 }}
        title={
          <Space>
            <span>本体实例库</span>
            {instanceBases.length > 0 && (
              <Tag color="blue">共 {instanceBases.length} 个</Tag>
            )}
            <Tag color="green">已选 {selectedInstanceBases.length} 个</Tag>
          </Space>
        }
        extra={
          <Button size="small" onClick={handleRefreshCard} icon={<ReloadOutlined />}>刷新</Button>
        }>
        {instanceBases.length > 0 ? (() => {
          const allBases = instanceBases;
          const searchLower = instanceBaseSearchText.trim().toLowerCase();
          const filteredBases = searchLower
            ? allBases.filter((b: InstanceBase) =>
                b.id?.toLowerCase().includes(searchLower) ||
                (b.name || '').toLowerCase().includes(searchLower) ||
                (b.description || '').toLowerCase().includes(searchLower) ||
                (b.tenantName || '').toLowerCase().includes(searchLower)
              )
            : allBases;
          const filteredIds = new Set<string>(filteredBases.map((b: InstanceBase) => b.id));

          return (
          <>
            <div style={{ marginBottom: 12 }}>
              <Space>
                <Button size="small" onClick={() => setSelectedInstanceBases(allBases.map(b => b.id))}>全选</Button>
                <Button size="small" onClick={() => setSelectedInstanceBases([])}>取消全选</Button>
                <Button size="small" type="primary" onClick={saveInstanceBaseSelection}>保存选择</Button>
              </Space>
            </div>
            <Input
              style={{ marginBottom: 8 }}
              placeholder="搜索本体实例库 (名称 / 描述 / 租户)..."
              prefix={<SearchOutlined />}
              allowClear
              value={instanceBaseSearchText}
              onChange={e => setInstanceBaseSearchText(e.target.value)}
            />
            <Table
              size="small"
              dataSource={filteredBases.slice().sort((a: any, b: any) => String(a.name || '').localeCompare(String(b.name || '')))}
              rowKey="id"
              pagination={false}
              scroll={{ y: 200 }}
              locale={{ emptyText: instanceBaseSearchText ? '无匹配的本体实例库' : '暂无已加载的本体实例库' }}
              rowSelection={{
                selectedRowKeys: selectedInstanceBases.filter(id => filteredIds.has(id)),
                onChange: (keys) => {
                  // 保留不在当前搜索视图中的已选实例库，与当前视图中新勾选的合并
                  const hiddenSelected = selectedInstanceBases.filter(id => !filteredIds.has(id));
                  setSelectedInstanceBases([...hiddenSelected, ...(keys as string[])]);
                },
              }}
              columns={[
                { title: '本体库名称', dataIndex: 'name', key: 'name', width: 180, ellipsis: true },
                {
                  title: '所属租户', dataIndex: 'tenantName', key: 'tenantName', width: 120,
                  render: (v: string) => <Tag color="blue">{v || '-'}</Tag>,
                },
                { title: '描述', dataIndex: 'description', key: 'description', ellipsis: true },
                {
                  title: '命名图URI', dataIndex: 'graphUri', key: 'graphUri', ellipsis: true, width: 200,
                  render: (v: string) => <Tag color="geekblue" style={{ fontSize: 11 }}>{displayGraphUri(v)}</Tag>,
                },
              ]}
            />
          </>
          );
        })() : (
          <Empty description="暂无已加载的实例化库" image={Empty.PRESENTED_IMAGE_SIMPLE} />
        )}
      </Card>

      {/* 虚拟库：数据库 + 外部 MCP（勾选才进入 A2A 上下文；不选=不限制/挂载全部） */}
      <Card size="small" style={{ marginBottom: 16 }}
        title={
          <Space>
            <span>虚拟库</span>
            <Tag color="geekblue">数据库 {selectedDatasources.length} 个</Tag>
            <Tag color="purple">外部 MCP {selectedMcpServers.length} 个</Tag>
          </Space>
        }>
        <Space direction="vertical" style={{ width: '100%' }} size={8}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Text type="secondary" style={{ fontSize: 12, width: 150, flexShrink: 0 }}>数据库（数据源名称）</Text>
            <Select
              mode="multiple"
              showSearch
              optionFilterProp="label"
              allowClear
              placeholder="选择要发布的数据库；不选=不限制"
              style={{ flex: 1, minWidth: 320 }}
              value={selectedDatasources}
              onChange={(v) => setSelectedDatasources(v as string[])}
              options={datasourceOptions.slice().sort((a, b) => String(a.name || '').localeCompare(String(b.name || ''))).map(d => ({ value: d.name, label: d.name }))}
            />
          </div>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <Text type="secondary" style={{ fontSize: 12, width: 150, flexShrink: 0 }}>外部 MCP（服务名称）</Text>
            <Select
              mode="multiple"
              showSearch
              optionFilterProp="label"
              allowClear
              placeholder="选择要发布的外部 MCP；不选=挂载全部"
              style={{ flex: 1, minWidth: 320 }}
              value={selectedMcpServers}
              onChange={(v) => setSelectedMcpServers(v as string[])}
              options={mcpOptions.slice().sort((a, b) => String(a.name || '').localeCompare(String(b.name || ''))).map(s => ({ value: s.name, label: s.name }))}
            />
          </div>
        </Space>
      </Card>

      {/* 对外发布预览 — 动态展示已选 Skill + 已选实例库的 Agent Card JSON */}
      {cardPreview && selectedSkills.length > 0 && (
        <Card size="small" style={{ marginBottom: 16 }}
          title={<Space>对外发布预览 <Tag color="green">{selectedSkills.length} 个 Skill</Tag></Space>}
          extra={<Button size="small" icon={<CopyOutlined />} onClick={async () => {
            const preview = {
              ...(cardPreview as any),
              skills: ((cardPreview as any)?.skills || []).filter((s: any) => selectedSkills.includes(s.id)),
              instanceBases: ((cardPreview as any)?.instanceBases || []).filter((ib: any) => selectedInstanceBases.includes(ib.id)),
            };
            const jsonStr = JSON.stringify(preview, null, 2);
            copyToClipboard(jsonStr).then(
              () => message.success('已复制'),
              () => message.error('复制失败，请手动复制'),
            );
          }}>复制 JSON</Button>}>
          <pre style={{
            fontSize: 11, background: '#1e1e1e', color: '#d4d4d4',
            padding: 12, borderRadius: 6, overflow: 'auto', maxHeight: 300, margin: 0,
          }}>
{JSON.stringify({
  ...cardPreview,
  skills: ((cardPreview as any)?.skills || []).filter((s: any) => selectedSkills.includes(s.id)),
  instanceBases: ((cardPreview as any)?.instanceBases || []).filter((ib: any) => selectedInstanceBases.includes(ib.id)),
}, null, 2)}</pre>
        </Card>
      )}

      {/* 连接测试 */}
      <Card size="small" title="连接测试" style={{ marginBottom: 16 }}>
        <Space>
          <Button type="primary" ghost icon={<CheckCircleOutlined />} onClick={handleTestCard}>
            测试 Card 端点
          </Button>
          <Button icon={<SendOutlined />} onClick={handleTestEndpoint}>
            测试 Task 端点
          </Button>
        </Space>
        {cardTestResult && (
          <div style={{
            marginTop: 12, padding: '8px 12px', background: '#1e1e1e', color: '#d4d4d4',
            borderRadius: 4, fontFamily: 'monospace', fontSize: 11,
            maxHeight: 300, overflow: 'auto', whiteSpace: 'pre-wrap',
          }}>
            {cardTestResult}
          </div>
        )}
        {testResult && (
          <div style={{
            marginTop: 12, padding: '8px 12px', background: '#f6f8fa',
            borderRadius: 4, fontFamily: 'monospace', fontSize: 12,
          }}>
            {testResult}
          </div>
        )}
      </Card>

      <Space>
        <Button type="primary" icon={<CheckCircleOutlined />} loading={saving} onClick={handleSave}>
          保存配置
        </Button>
        <Button onClick={loadConfig}>重置</Button>
      </Space>
    </div>
  );
};

// ══════════════════════════════════════════════════════════
// Tab 2: 客户端接入
// ══════════════════════════════════════════════════════════

const ClientAccessTab: React.FC = () => {
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [config, setConfig] = useState<A2AConfig | null>(null);
  const [selectedId, setSelectedId] = useState<string>('');
  const [discovering, setDiscovering] = useState(false);
  const [remoteCard, setRemoteCard] = useState<RemoteAgentCard | null>(null);
  const [tasks, setTasks] = useState<A2ATask[]>([]);

  const loadConfig = useCallback(async () => {
    try {
      const cfg = await getA2AConfig();
      setConfig(sanitizeConfig(cfg));
      const clients = cfg?.a2a?.clients || [];
      if (clients.length > 0 && !selectedId) {
        setSelectedId(clients[0].id);
      }
    } catch {
      message.error('加载配置失败');
    }
    setLoading(false);
  }, []);

  useEffect(() => { loadConfig(); }, [loadConfig]);

  // 轮询活跃 Tasks
  useEffect(() => {
    const timer = setInterval(async () => {
      try {
        const result = await getA2ATasks();
        setTasks(result.tasks || []);
      } catch { /* silent */ }
    }, 15000);
    return () => clearInterval(timer);
  }, []);

  const clients = config?.a2a?.clients || [];
  const selected = clients.find(c => c.id === selectedId) || null;

  // Helper: ensure a2a.clients always defaults to []
  const ensureClients = (a2a: any) => ({
    ...a2a,
    server: a2a?.server || {},
    clients: a2a?.clients || [],
    policy: a2a?.policy || {},
  });

  const updateClient = (id: string, updater: (c: A2AClientConfig) => A2AClientConfig) => {
    setConfig(prev => {
      if (!prev) return prev;
      const a2a = ensureClients(prev.a2a);
      return {
        ...prev,
        a2a: {
          ...a2a,
          clients: a2a.clients.map((c: A2AClientConfig) => c.id === id ? updater(c) : c),
        },
      };
    });
  };

  const handleAddClient = () => {
    if (!config) { message.warning('配置加载中，请稍候'); return; }
    const newClient: A2AClientConfig = {
      ...EMPTY_CLIENT,
      id: `client-${Date.now()}`,
      name: '新接入方',
    };
    setConfig(prev => {
      if (!prev) return prev;
      const a2a = ensureClients(prev.a2a);
      return {
        ...prev,
        a2a: { ...a2a, clients: [...a2a.clients, newClient] },
      };
    });
    setSelectedId(newClient.id);
    message.success('已添加新接入方');
  };

  const handleDeleteClient = (id: string) => {
    setConfig(prev => {
      if (!prev) return prev;
      const a2a = ensureClients(prev.a2a);
      return {
        ...prev,
        a2a: { ...a2a, clients: a2a.clients.filter((c: A2AClientConfig) => c.id !== id) },
      };
    });
    if (selectedId === id) {
      const remaining = (config?.a2a?.clients || []).filter(c => c.id !== id);
      setSelectedId(remaining[0]?.id || '');
    }
    message.success('已删除接入方');
  };

  const handleDiscover = async () => {
    if (!selected) return;
    setDiscovering(true);
    try {
      const params: any = { mode: selected.discovery.mode };
      if (selected.discovery.mode === 'paste') {
        params.cardJson = selected.discovery.cardJson;
      } else {
        params.cardUrl = selected.discovery.cardUrl;
        if (!params.cardUrl) {
          message.warning('请输入 Agent Card URL');
          setDiscovering(false);
          return;
        }
      }
      const card = await discoverRemoteAgent(params);
      setRemoteCard(card);
      message.success(`发现成功: ${card.name}，${card.skills.length} 个 Skills`);
    } catch (e: any) {
      message.error(`发现失败: ${e.response?.data?.detail || e.message}`);
    }
    setDiscovering(false);
  };

  const handleSave = async () => {
    if (!config) return;
    setSaving(true);
    try {
      await updateA2AConfig(config);
      message.success('配置已保存');
    } catch {
      message.error('保存失败');
    }
    setSaving(false);
  };

  const handleExport = (client: A2AClientConfig) => {
    const json = {
      version: '1.0',
      peers: [{
        id: client.id,
        name: client.name,
        enabled: client.enabled,
        discovery: client.discovery,
        auth: { ...client.auth, bearerToken: client.auth.bearerToken ? '***' : '', apiKey: client.auth.apiKey ? '***' : '' },
        capabilities: client.capabilities,
        policy: client.policy,
      }],
    };
    // 用 data: URL 替代 blob:，避免浏览器安全扫描拦截
    const dataUrl = 'data:application/json;charset=utf-8,' + encodeURIComponent(JSON.stringify(json, null, 2));
    const a = document.createElement('a');
    a.href = dataUrl;
    a.download = `a2a-${client.id}.json`;
    a.click();
    message.success('配置已导出');
  };

  if (loading) {
    return <div style={{ textAlign: 'center', padding: 60 }}><Spin tip="加载配置..." /></div>;
  }

  return (
    <div style={{ display: 'flex', gap: 16, minHeight: 500 }}>
      {/* 左侧: 接入方列表 */}
      <div style={{ width: 240, flexShrink: 0 }}>
        <Card size="small" title="接入方列表" styles={{ body: { padding: 8 } }}
          extra={<Button type="primary" size="small" icon={<PlusOutlined />} onClick={handleAddClient} disabled={!config}>接入</Button>}>
          {clients.length === 0 ? (
            <Empty description="暂无接入方" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ padding: '20px 0' }}>
              <Button type="primary" size="small" icon={<PlusOutlined />} onClick={handleAddClient}>
                接入新平台
              </Button>
            </Empty>
          ) : (
            clients.slice().sort((a: any, b: any) => String(a.name || '').localeCompare(String(b.name || ''))).map(c => (
              <Card
                key={c.id}
                size="small"
                hoverable
                onClick={() => setSelectedId(c.id)}
                style={{
                  marginBottom: 8,
                  cursor: 'pointer',
                  border: c.id === selectedId ? '2px solid #1677ff' : '1px solid #f0f0f0',
                }}
                extra={
                  <Popconfirm
                    title="确定删除此接入方？"
                    onConfirm={(e) => { e?.stopPropagation(); handleDeleteClient(c.id); }}
                    onCancel={(e) => { e?.stopPropagation(); }}
                    okText="删除" cancelText="取消"
                  >
                    <Button type="text" size="small" danger icon={<DeleteOutlined />}
                      onClick={(e) => e.stopPropagation()} />
                  </Popconfirm>
                }
              >
                <Space direction="vertical" size={2} style={{ width: '100%' }}>
                  <Space>
                    <Badge status={c.enabled ? 'success' : 'default'} />
                    <Text strong style={{ fontSize: 13 }} ellipsis>{c.name}</Text>
                  </Space>
                  <Text type="secondary" style={{ fontSize: 11 }}>
                    {c.enabled ? '在线' : '离线'} · {AUTH_TYPE_OPTIONS.find(o => o.value === c.auth.type)?.label}
                    {c.capabilities.verifyCardSignature ? ' · ☑ JWS' : ''}
                  </Text>
                  <Text type="secondary" style={{ fontSize: 11 }}>
                    Skills: {c.capabilities.allowedSkills.length} 个已授权
                  </Text>
                </Space>
              </Card>
            ))
          )}
        </Card>

        {/* 活跃任务面板 */}
        {tasks.length > 0 && (
          <Card size="small" title="运行中任务" style={{ marginTop: 12 }} styles={{ body: { padding: 8, maxHeight: 200, overflow: 'auto' } }}>
            {tasks.map(t => (
              <div key={t.id} style={{ marginBottom: 6, fontSize: 12 }}>
                <Space>
                  <Badge status={t.status === 'working' ? 'processing' : t.status === 'completed' ? 'success' : 'error'} />
                  <Text style={{ fontSize: 11 }} ellipsis>{t.id.slice(0, 12)}...</Text>
                </Space>
              </div>
            ))}
          </Card>
        )}
      </div>

      {/* 右侧: 六步配置 */}
      <div style={{ flex: 1 }}>
        {!selected ? (
          <Empty description="选择左侧接入方或新建" style={{ padding: 60 }} />
        ) : (
          <>
            {/* 步骤指示器 */}
            <div style={{ marginBottom: 16, display: 'flex', gap: 4 }}>
              {['发现', '认证', '授权', '策略', '验证'].map((step, i) => (
                <Tag key={i} color="blue" style={{ fontSize: 12 }}>{i + 1}. {step}</Tag>
              ))}
            </div>

            {/* ① 发现方式 */}
            <Card size="small" title="① 发现方式" style={{ marginBottom: 12 }}>
              <Select
                value={selected.discovery.mode}
                onChange={v => updateClient(selected.id, c => ({
                  ...c, discovery: { ...c.discovery, mode: v },
                }))}
                options={DISCOVERY_MODE_OPTIONS}
                style={{ width: '100%', marginBottom: 12 }}
              />
              {selected.discovery.mode === 'wellknown' && (
                <Input
                  placeholder="对方 base URL（自动拼接 /.well-known/agent-card.json）"
                  value={selected.discovery.cardUrl}
                  onChange={e => updateClient(selected.id, c => ({
                    ...c, discovery: { ...c.discovery, cardUrl: e.target.value },
                  }))}
                  addonAfter={
                    <Button type="link" size="small" onClick={handleDiscover} loading={discovering} style={{ padding: 0 }}>
                      解析
                    </Button>
                  }
                />
              )}
              {selected.discovery.mode === 'registry' && (
                <Input placeholder="Registry URL + 搜索关键词"
                  value={selected.discovery.registryUrl}
                  onChange={e => updateClient(selected.id, c => ({
                    ...c, discovery: { ...c.discovery, registryUrl: e.target.value },
                  }))} />
              )}
              {selected.discovery.mode === 'paste' && (
                <Input.TextArea rows={4} placeholder="粘贴完整的 Agent Card JSON"
                  value={JSON.stringify(selected.discovery.cardJson || {}, null, 2)}
                  onChange={e => {
                    try {
                      updateClient(selected.id, c => ({
                        ...c, discovery: { ...c.discovery, cardJson: JSON.parse(e.target.value) },
                      }));
                    } catch { /* invalid json */ }
                  }} />
              )}
              {remoteCard && (
                <div style={{ marginTop: 8, padding: '8px 12px', background: '#f6ffed', borderRadius: 4 }}>
                  <Text strong>{remoteCard.name}</Text>
                  <Text type="secondary"> v{remoteCard.version}</Text>
                  <br />
                  <Text style={{ fontSize: 12 }}>{remoteCard.description}</Text>
                </div>
              )}
            </Card>

            {/* ② 连接与认证 */}
            <Card size="small" title={<><KeyOutlined /> ② 连接与认证 <Text type="danger" style={{ fontSize: 11 }}>(凭据不入 Card)</Text></>} style={{ marginBottom: 12 }}>
              <Row gutter={[16, 12]}>
                <Col span={8}>
                  <Text strong style={{ fontSize: 12 }}>认证方式</Text>
                  <Select value={selected.auth.type}
                    onChange={v => updateClient(selected.id, c => ({
                      ...c, auth: { ...c.auth, type: v },
                    }))}
                    options={AUTH_TYPE_OPTIONS} style={{ width: '100%' }} />
                </Col>
                {selected.auth.type === 'bearer' && (
                  <Col span={16}>
                    <Text strong style={{ fontSize: 12 }}>Bearer Token</Text>
                    <Input.Password value={selected.auth.bearerToken}
                      onChange={e => updateClient(selected.id, c => ({
                        ...c, auth: { ...c.auth, bearerToken: e.target.value },
                      }))}
                      placeholder="支持 ${ENV_VAR} 引用环境变量" />
                  </Col>
                )}
                {selected.auth.type === 'apiKey' && (
                  <Col span={16}>
                    <Text strong style={{ fontSize: 12 }}>API Key</Text>
                    <Input.Password value={selected.auth.apiKey}
                      onChange={e => updateClient(selected.id, c => ({
                        ...c, auth: { ...c.auth, apiKey: e.target.value },
                      }))}
                      placeholder="支持 ${ENV_VAR} 引用环境变量" />
                  </Col>
                )}
                {selected.auth.type === 'oauth2' && (
                  <>
                    <Col span={8}><Text strong style={{ fontSize: 12 }}>Token URL</Text>
                      <Input value={selected.auth.tokenUrl}
                        onChange={e => updateClient(selected.id, c => ({ ...c, auth: { ...c.auth, tokenUrl: e.target.value } }))} /></Col>
                    <Col span={8}><Text strong style={{ fontSize: 12 }}>Client ID</Text>
                      <Input value={selected.auth.clientId}
                        onChange={e => updateClient(selected.id, c => ({ ...c, auth: { ...c.auth, clientId: e.target.value } }))} /></Col>
                    <Col span={8}><Text strong style={{ fontSize: 12 }}>Client Secret</Text>
                      <Input.Password value={selected.auth.clientSecret}
                        onChange={e => updateClient(selected.id, c => ({ ...c, auth: { ...c.auth, clientSecret: e.target.value } }))} /></Col>
                    <Col span={16}><Text strong style={{ fontSize: 12 }}>Scope</Text>
                      <Input value={selected.auth.scope}
                        onChange={e => updateClient(selected.id, c => ({ ...c, auth: { ...c.auth, scope: e.target.value } }))} /></Col>
                  </>
                )}
              </Row>
            </Card>

            {/* ③ 能力确认 */}
            <Card size="small" title={<><SafetyOutlined /> ③ 能力确认 (最小权限)</>} style={{ marginBottom: 12 }}>
              <Space direction="vertical" style={{ width: '100%' }}>
                <Space>
                  <Switch checked={selected.capabilities.verifyCardSignature}
                    onChange={v => updateClient(selected.id, c => ({
                      ...c, capabilities: { ...c.capabilities, verifyCardSignature: v },
                    }))} />
                  <Text>校验签名 Agent Card (JWS) — 跨组织接入建议开启</Text>
                </Space>

                <Divider style={{ margin: '8px 0' }} />
                <Text strong style={{ fontSize: 12 }}>允许调用的 Skills</Text>
                <Text type="secondary" style={{ fontSize: 11 }}>
                  从解析出的 Skills 中勾选授权项，默认不勾选写操作
                </Text>

                {remoteCard ? (
                  <Select
                    mode="multiple"
                    style={{ width: '100%' }}
                    value={selected.capabilities.allowedSkills}
                    onChange={v => updateClient(selected.id, c => ({
                      ...c, capabilities: { ...c.capabilities, allowedSkills: v },
                    }))}
                    options={remoteCard.skills.map(s => ({
                      value: s.id,
                      label: s.id,
                      disabled: false,
                    })).sort((a, b) => String(a.label || '').localeCompare(String(b.label || '')))}
                    placeholder="勾选允许调用的技能"
                  />
                ) : (
                  <Select
                    mode="tags"
                    style={{ width: '100%' }}
                    value={selected.capabilities.allowedSkills}
                    onChange={v => updateClient(selected.id, c => ({
                      ...c, capabilities: { ...c.capabilities, allowedSkills: v },
                    }))}
                    placeholder="手动输入 skill ID（先点击步骤①的解析按钮获取远程 Skills）"
                  />
                )}
                <Space>
                  <Button size="small" onClick={() => updateClient(selected.id, c => ({
                    ...c, capabilities: { ...c.capabilities, allowedSkills: remoteCard?.skills.map(s => s.id) || [] },
                  }))}>全选</Button>
                  <Button size="small" onClick={() => updateClient(selected.id, c => ({
                    ...c, capabilities: { ...c.capabilities, allowedSkills: [] },
                  }))}>反选</Button>
                </Space>
              </Space>
            </Card>

            {/* ④ 调用策略 */}
            <Card size="small" title="④ 调用策略" style={{ marginBottom: 12 }}>
              <Row gutter={[16, 12]}>
                <Col span={8}>
                  <Text strong style={{ fontSize: 12 }}>流式推送</Text>
                  <br />
                  <Switch checked={selected.policy.streaming}
                    onChange={v => updateClient(selected.id, c => ({
                      ...c, policy: { ...c.policy, streaming: v },
                    }))} />
                </Col>
                <Col span={8}>
                  <Text strong style={{ fontSize: 12 }}>超时 (ms)</Text>
                  <InputNumber value={selected.policy.timeoutMs}
                    onChange={v => updateClient(selected.id, c => ({
                      ...c, policy: { ...c.policy, timeoutMs: v ?? 30000 },
                    }))} style={{ width: '100%' }} />
                </Col>
                <Col span={8}>
                  <Text strong style={{ fontSize: 12 }}>重试次数</Text>
                  <InputNumber value={selected.policy.retry}
                    onChange={v => updateClient(selected.id, c => ({
                      ...c, policy: { ...c.policy, retry: v ?? 3 },
                    }))} style={{ width: '100%' }} min={0} max={10} />
                </Col>
                <Col span={24}>
                  <Text strong style={{ fontSize: 12 }}>上下文共享</Text>
                  <Select value={selected.policy.contextSharing}
                    onChange={v => updateClient(selected.id, c => ({
                      ...c, policy: { ...c.policy, contextSharing: v },
                    }))}
                    options={CONTEXT_SHARING_OPTIONS} style={{ width: '100%' }} />
                </Col>
              </Row>
            </Card>

            {/* ⑤ 验证与保存 */}
            <Card size="small" title="⑤ 验证与保存" style={{ marginBottom: 12 }}>
              <Space>
                <Button icon={<SendOutlined />} onClick={handleDiscover} loading={discovering}>
                  测试连接
                </Button>
                <Button type="primary" icon={<CheckCircleOutlined />} onClick={handleSave} loading={saving}>
                  保存此接入方
                </Button>
                <Button danger icon={<DeleteOutlined />} onClick={() => handleDeleteClient(selected.id)}>
                  删除
                </Button>
                <Button icon={<ExportOutlined />} onClick={() => handleExport(selected)}>
                  导出配置
                </Button>
              </Space>
            </Card>
          </>
        )}
      </div>
    </div>
  );
};

export default A2aServiceManagement;
