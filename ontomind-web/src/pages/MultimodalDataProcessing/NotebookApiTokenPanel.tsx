import React, { useState, useEffect, useCallback } from 'react';
import {
  Table, Button, Input, Space, Modal, Form, Tag, message, Popconfirm, Typography, Alert, Collapse, Steps,
} from 'antd';
import {
  PlusOutlined, ReloadOutlined, CopyOutlined, CodeOutlined, KeyOutlined,
} from '@ant-design/icons';
import {
  getNotebookTokens, createNotebookToken, toggleNotebookToken, deleteNotebookToken, revealNotebookToken,
} from '@/api/notebookApiToken';
import type { NotebookApiToken } from '@/api/notebookApiToken';
import { copyToClipboard } from '@/utils/clipboard';

const { Text, Paragraph, Title } = Typography;

interface EndpointDoc {
  title: string;
  method: 'GET' | 'POST';
  base?: 'agent' | 'v1';
  path: string;
  query?: string;
  description: string;
  headers: string[];
  body?: string;
  response?: string;
}

const NotebookApiTokenPanel: React.FC = () => {
  const [data, setData] = useState<NotebookApiToken[]>([]);
  const [loading, setLoading] = useState(false);
  const [pagination, setPagination] = useState({ current: 1, pageSize: 10, total: 0 });
  const [createModalVisible, setCreateModalVisible] = useState(false);
  const [resultModalVisible, setResultModalVisible] = useState(false);
  const [newTokenData, setNewTokenData] = useState<{ fullToken: string; name: string } | null>(null);
  const [form] = Form.useForm();

  const pageSizeRef = React.useRef(pagination.pageSize);

  const apiBase = `${window.location.origin}/ontomind/agent/notebook`;
  const apiV1Base = `${window.location.origin}/ontomind/api/v1`;

  // 对外接口文档（chat + git）
  const endpointDocs: EndpointDoc[] = [
    {
      title: '登录获取 Token（前置）',
      method: 'POST',
      base: 'v1',
      path: '/auth/login',
      description: '用账号密码换取登录 JWT。换取 Notebook Token 前必须先登录。',
      headers: ['Content-Type: application/json'],
      body: `{
  "username": "你的用户名",
  "password": "你的密码"
}`,
      response: '{"code":200,"data":{"token":"<登录JWT>","username":"...","role":"operator","tenantId":"default"}}',
    },
    {
      title: '创建 Notebook Token',
      method: 'POST',
      base: 'v1',
      path: '/notebook/api-tokens',
      description: '用登录 JWT 换取 Notebook API Token（ontonb_ 前缀，返回一次性完整 Token，仅此一次可见）。',
      headers: ['Authorization: Bearer <登录JWT>', 'Content-Type: application/json'],
      body: `{
  "name": "token 名称（自定义）"
}`,
      response: '{"code":200,"data":{"id":"...","name":"...","keyPrefix":"ontonb_...","fullToken":"<完整 Notebook Token>","enabled":true}}',
    },
    {
      title: 'Notebook Chat（流式，推荐）',
      method: 'POST',
      path: '/chat/stream',
      description: '与 Notebook AI 对话（在用户 notebook 内核真实执行代码、读写文件），返回 NDJSON 流。',
      headers: ['Authorization: Bearer <Token>', 'Content-Type: application/json'],
      body: `{
  "message": "列出所有数据源，并帮我分析销售数据",
  "notebook_id": "可选，notebook 作业 id（决定生成文件的落地目录）",
  "history": [{"role": "user", "content": "..."}, {"role": "assistant", "content": "..."}]
}`,
      response: 'NDJSON 流（application/x-ndjson）',
    },
    {
      title: 'Notebook Chat（非流式）',
      method: 'POST',
      path: '/chat',
      description: '一次性返回完整回答（含工具调用过程事件）。',
      headers: ['Authorization: Bearer <Token>', 'Content-Type: application/json'],
      body: `{
  "message": "帮我跑一段 Python 统计各省销量",
  "notebook_id": "可选",
  "history": "可选"
}`,
      response: '{"reply": "回答内容", "events": [{"type":"message","body":"..."}]}',
    },
    {
      title: '服务状态',
      method: 'GET',
      path: '/status',
      description: '检查 Notebook 对外服务与 JupyterHub 连接是否可用。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"status": "ok", "jupyterhub": "...", "token_configured": true}',
    },
    {
      title: 'Git 连接状态',
      method: 'GET',
      path: '/git/config',
      description: '查看当前账号的 Git 连接配置（是否已绑定仓库/分支）。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"bound": true, "repoUrl": "...", "branch": "main", "projectPath": "..."}',
    },
    {
      title: 'Git 初始化',
      method: 'POST',
      path: '/git/init',
      description: '初始化本地 Git 仓库（git init + remote add + .gitignore）。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"ok": true, "stdout": "...", "stderr": ""}',
    },
    {
      title: 'Git 工作区状态',
      method: 'GET',
      path: '/git/status',
      query: '?path=<子目录，可选>',
      description: '查看工作区变更状态与最近提交日志。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"bound": true, "branch": "main", "status": "...", "log": "..."}',
    },
    {
      title: 'Git 目录树',
      method: 'GET',
      path: '/git/tree',
      query: '?path=<子目录，可选>',
      description: '列出仓库目录树。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"entries": [...]}',
    },
    {
      title: 'Git 拉取',
      method: 'POST',
      path: '/git/pull',
      description: '从远端仓库拉取最新代码。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"ok": true, "stdout": "...", "stderr": "..."}',
    },
    {
      title: 'Git 推送',
      method: 'POST',
      path: '/git/push',
      description: '提交并推送指定文件/目录到远端仓库。',
      headers: ['Authorization: Bearer <Token>', 'Content-Type: application/json'],
      body: `{
  "paths": ["notebook 工程文件夹名，可选，缺省推全部"],
  "message": "提交信息，可选"
}`,
      response: '{"ok": true, "commitHash": "...", "stdout": "已推送 commit ..."}',
    },
  ];

  const fetchData = useCallback(async (page: number, size: number) => {
    setLoading(true);
    try {
      const result = await getNotebookTokens({ page, size });
      setData(result.content);
      setPagination({ current: result.number + 1, pageSize: result.size, total: result.totalElements });
    } catch {
      // 错误已在拦截器中处理
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    fetchData(0, pageSizeRef.current);
  }, [fetchData]);

  const handleTableChange = (pag: any) => {
    fetchData(pag.current - 1, pag.pageSize);
  };

  const handleCreate = () => {
    form.resetFields();
    setCreateModalVisible(true);
  };

  const handleCreateOk = async () => {
    try {
      const values = await form.validateFields();
      const result = await createNotebookToken({ name: values.name });
      message.success('Token 已生成');
      setCreateModalVisible(false);
      setNewTokenData({ fullToken: result.fullToken, name: result.name });
      setResultModalVisible(true);
      fetchData(0, pagination.pageSize);
    } catch {
      // 表单验证失败/网络错误
    }
  };

  const handleToggle = async (record: NotebookApiToken) => {
    try {
      await toggleNotebookToken(record.id);
      message.success(record.enabled ? '已停用' : '已启用');
      fetchData(pagination.current - 1, pagination.pageSize);
    } catch {
      // 错误已在拦截器中处理
    }
  };

  const handleDelete = async (id: string) => {
    try {
      await deleteNotebookToken(id);
      message.success('Token 已删除');
      fetchData(pagination.current - 1, pagination.pageSize);
    } catch {
      // 错误已在拦截器中处理
    }
  };

  const handleCopy = async (record: NotebookApiToken) => {
    try {
      const result = await revealNotebookToken(record.id);
      setNewTokenData({ fullToken: result.fullToken, name: record.name });
      setResultModalVisible(true);
    } catch {
      message.error('获取 Token 失败');
    }
  };

  const copyToken = () => {
    if (newTokenData?.fullToken) {
      copyToClipboard(newTokenData.fullToken).then(() => {
        message.success('已复制到剪贴板');
      });
    }
  };

  const columns = [
    {
      title: '名称', dataIndex: 'name', key: 'name', width: 180,
    },
    {
      title: 'Token 前缀', dataIndex: 'keyPrefix', key: 'keyPrefix', width: 200,
      render: (v: string) => <Text code>{v}</Text>,
    },
    {
      title: '状态', dataIndex: 'enabled', key: 'enabled', width: 80,
      render: (v: boolean) => v
        ? <Tag color="green">启用</Tag>
        : <Tag color="red">停用</Tag>,
    },
    {
      title: '最近使用', dataIndex: 'lastUsedAt', key: 'lastUsedAt', width: 170,
      render: (v: string | null) => v ? new Date(v).toLocaleString() : <Text type="secondary">从未使用</Text>,
    },
    {
      title: '创建时间', dataIndex: 'createdAt', key: 'createdAt', width: 170,
      render: (v: string) => new Date(v).toLocaleString(),
    },
    {
      title: '操作', key: 'action', width: 200,
      render: (_: any, record: NotebookApiToken) => (
        <Space size="small">
          <Button type="link" size="small" onClick={() => handleCopy(record)}>复制</Button>
          <Popconfirm
            title={record.enabled ? '确定停用该 Token？' : '确定启用该 Token？'}
            onConfirm={() => handleToggle(record)}
          >
            <Button type="link" size="small">
              {record.enabled ? '停用' : '启用'}
            </Button>
          </Popconfirm>
          <Popconfirm
            title="确定删除该 Token？删除后使用该 Token 的客户端将立即失效。"
            onConfirm={() => handleDelete(record.id)}
          >
            <Button type="link" size="small" danger>删除</Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  const methodTag = (method: string) => {
    const color = method === 'GET' ? 'green' : 'blue';
    return <Tag color={color} style={{ fontFamily: 'monospace', minWidth: 52, textAlign: 'center' }}>{method}</Tag>;
  };

  const codeBlock = (text: string) => (
    <pre style={{
      background: '#f6f8fa', padding: '10px 12px', borderRadius: 6,
      fontSize: 12, lineHeight: 1.6, margin: '8px 0', overflowX: 'auto',
      whiteSpace: 'pre-wrap', wordBreak: 'break-all',
    }}>{text}</pre>
  );

  return (
    <div style={{ padding: 16, overflow: 'auto', height: '100%' }}>
      <Title level={4} style={{ marginTop: 0 }}>Notebook 对外服务 API</Title>
      <Paragraph type="secondary">
        为外部系统调用 Notebook AI（chat + git）生成账号级 Token。该 Token 独立于本体智能体 Token（ontonb_ 前缀），互不通用。
      </Paragraph>

      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 16 }}
        message="接入说明"
        description={
          <div style={{ fontSize: 13, lineHeight: 1.8 }}>
            <div>服务地址：<Text code copyable>{apiBase}</Text>（Token 换取走 <Text code copyable>{apiV1Base}</Text>）</div>
            <div>认证方式：请求头携带 <Text code>Authorization: Bearer &lt;Token&gt;</Text></div>
            <div>① 先 <Text code>POST /api/v1/auth/login</Text>（账号密码）拿登录 JWT；</div>
            <div>② 再用登录 JWT 调 <Text code>POST /api/v1/notebook/api-tokens</Text> 换 <Text code>ontonb_</Text> Token；</div>
            <div>③ 后续 <Text code>/agent/notebook/*</Text> 接口用 <Text code>ontonb_</Text> Token 鉴权。</div>
            <div>⚠️ <Text code>ontonb_</Text> 与本体智能体的登录 token / <Text code>ontoagent_</Text> 互不通用。</div>
          </div>
        }
      />

      <Title level={5}><CodeOutlined style={{ marginRight: 6 }} />接口列表</Title>
      <Steps
        size="small"
        style={{ marginBottom: 16 }}
        items={[
          {
            title: '第一步：登录',
            description: 'POST /api/v1/auth/login 拿登录 JWT',
          },
          {
            title: '第二步：换取 Token',
            description: '用登录 JWT 调 POST /api/v1/notebook/api-tokens 拿 ontonb_ Token',
          },
          {
            title: '第三步：调用 API',
            description: '请求头 Authorization: Bearer <ontonb_ Token>，调用 chat / git 端点',
          },
        ]}
      />
      <Collapse
        items={endpointDocs.map((ep, i) => ({
          key: String(i),
          label: (
            <Space>
              {methodTag(ep.method)}
              <Text strong>{ep.title}</Text>
              <Text code>{ep.path}</Text>
            </Space>
          ),
          children: (
            <div style={{ fontSize: 13 }}>
              <Paragraph style={{ marginBottom: 8 }}>{ep.description}</Paragraph>

              <div><Text strong>请求 URL：</Text></div>
              {codeBlock(`${ep.base === 'v1' ? apiV1Base : apiBase}${ep.path}${ep.query ?? ''}`)}

              <div><Text strong>Headers：</Text></div>
              {codeBlock(ep.headers.join('\n'))}

              {ep.body && (
                <>
                  <div><Text strong>Body：</Text></div>
                  {codeBlock(ep.body)}
                </>
              )}

              {ep.response && (
                <>
                  <div><Text strong>返回：</Text></div>
                  {codeBlock(ep.response)}
                </>
              )}
            </div>
          ),
        }))}
      />

      <Title level={5} style={{ marginTop: 24 }}><KeyOutlined style={{ marginRight: 6 }} />Token 管理</Title>
      <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'space-between' }}>
        <Space>
          <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>
            生成新 Token
          </Button>
          <Button icon={<ReloadOutlined />} onClick={() => fetchData(0, pagination.pageSize)}>
            刷新
          </Button>
        </Space>
        <Space>
          <Text type="secondary" style={{ fontSize: 12 }}>Token 仅创建时完整显示一次，请妥善保存</Text>
        </Space>
      </div>

      <Table
        rowKey="id"
        columns={columns}
        dataSource={data.slice().sort((a: any, b: any) => String(a.name || '').localeCompare(String(b.name || '')))}
        loading={loading}
        pagination={{
          ...pagination,
          showSizeChanger: true,
          showTotal: (total: number) => `共 ${total} 条`,
        }}
        onChange={handleTableChange}
      />

      {/* 生成 Token 弹窗（输入名称） */}
      <Modal
        title="生成新 Notebook API Token"
        open={createModalVisible}
        onOk={handleCreateOk}
        onCancel={() => setCreateModalVisible(false)}
        okText="生成"
        cancelText="取消"
      >
        <Form form={form} layout="vertical">
          <Form.Item
            name="name"
            label="名称"
            rules={[{ required: true, message: '请输入名称标识' }]}
          >
            <Input placeholder="如 生产环境调用、第三方系统" maxLength={100} />
          </Form.Item>
        </Form>
      </Modal>

      {/* 展示完整 Token（仅一次） */}
      <Modal
        title="Notebook API Token"
        open={resultModalVisible}
        onCancel={() => {
          setResultModalVisible(false);
          setNewTokenData(null);
        }}
        footer={[
          <Button key="done" type="primary" onClick={() => {
            setResultModalVisible(false);
            setNewTokenData(null);
          }}>
            我已保存
          </Button>,
        ]}
      >
        <div style={{ background: '#fff7e6', padding: 16, borderRadius: 8, marginBottom: 16 }}>
          <Text strong style={{ color: '#fa8c16' }}>
            ⚠️ 请立即保存此 Token，关闭弹窗后将无法再次查看！
          </Text>
        </div>
        <Paragraph>
          <Text strong>名称：</Text>
          {newTokenData?.name}
        </Paragraph>
        <Paragraph>
          <Text strong>完整 Token：</Text>
        </Paragraph>
        <Input.TextArea
          value={newTokenData?.fullToken || ''}
          readOnly
          rows={2}
          style={{ fontFamily: 'monospace', marginBottom: 12 }}
        />
        <Button icon={<CopyOutlined />} onClick={copyToken}>
          复制到剪贴板
        </Button>
      </Modal>
    </div>
  );
};

export default NotebookApiTokenPanel;
