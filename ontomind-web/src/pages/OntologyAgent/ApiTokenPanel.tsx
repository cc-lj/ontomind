import React, { useState, useEffect, useCallback } from 'react';
import {
  Table, Button, Input, Space, Modal, Form, Tag, message, Popconfirm, Typography, Alert, Collapse, Steps,
} from 'antd';
import {
  PlusOutlined, ReloadOutlined, CopyOutlined, CodeOutlined, KeyOutlined,
} from '@ant-design/icons';
import {
  getAgentTokens, createAgentToken, toggleAgentToken, deleteAgentToken, revealAgentToken,
} from '@/api/agentApiToken';
import type { AgentApiToken } from '@/api/agentApiToken';
import { copyToClipboard } from '@/utils/clipboard';

const { Text, Paragraph, Title } = Typography;

interface EndpointDoc {
  title: string;
  method: 'GET' | 'POST' | 'PUT' | 'DELETE';
  base?: 'agent' | 'v1';
  path: string;
  query?: string;
  description: string;
  headers: string[];
  body?: string;
  response?: string;
}

const ApiTokenPanel: React.FC = () => {
  const [data, setData] = useState<AgentApiToken[]>([]);
  const [loading, setLoading] = useState(false);
  const [pagination, setPagination] = useState({ current: 1, pageSize: 10, total: 0 });
  const [createModalVisible, setCreateModalVisible] = useState(false);
  const [resultModalVisible, setResultModalVisible] = useState(false);
  const [newTokenData, setNewTokenData] = useState<{ fullToken: string; name: string } | null>(null);
  const [form] = Form.useForm();

  const pageSizeRef = React.useRef(pagination.pageSize);

  const apiBase = `${window.location.origin}/ontomind/agent/hermes`;
  const apiV1Base = `${window.location.origin}/ontomind/api/v1`;

  // 对外接口文档（header 与 body 结构）
  const endpointDocs: EndpointDoc[] = [
    {
      title: '登录获取 Token（前置）',
      method: 'POST',
      base: 'v1',
      path: '/auth/login',
      description: '用账号密码换取登录 JWT。会话管理、列表类接口必须用登录 JWT（不是 ontoagent_ 对外 Token）。',
      headers: ['Content-Type: application/json'],
      body: `{
  "username": "你的用户名",
  "password": "你的密码"
}`,
      response: '{"code":200,"data":{"token":"<登录JWT>","username":"...","role":"operator","tenantId":"default"}}',
    },
    {
      title: '创建会话',
      method: 'POST',
      base: 'v1',
      path: '/chat-sessions',
      description: '创建本体智能体会话（chatType 固定 hermes）。',
      headers: ['Authorization: Bearer <登录JWT>', 'Content-Type: application/json'],
      body: `{
  "chatType": "hermes",
  "title": "会话名称",
  "configJson": "{\\"hermesSessionId\\": null, \\"ontologyId\\": \\"UUID1,UUID2\\"}"
}`,
      response: '{"code":200,"data":{"id":"<session_id>","title":"...","chatType":"hermes","createdAt":"...","updatedAt":"..."}}',
    },
    {
      title: '会话列表',
      method: 'GET',
      base: 'v1',
      path: '/chat-sessions',
      query: '?chatType=hermes',
      description: '获取当前用户该类型的历史会话列表。',
      headers: ['Authorization: Bearer <登录JWT>'],
      response: '{"code":200,"data":[{"id":"...","title":"...","createdAt":"..."}]}',
    },
    {
      title: '更新会话',
      method: 'PUT',
      base: 'v1',
      path: '/chat-sessions/{session_id}',
      description: '更新会话标题或配置。',
      headers: ['Authorization: Bearer <登录JWT>', 'Content-Type: application/json'],
      body: `{
  "title": "新标题",
  "configJson": "可选"
}`,
      response: '{"code":200,"data":{...}}',
    },
    {
      title: '删除会话',
      method: 'DELETE',
      base: 'v1',
      path: '/chat-sessions/{session_id}',
      description: '删除会话及其消息。',
      headers: ['Authorization: Bearer <登录JWT>'],
      response: '{"code":200,"message":"操作成功"}',
    },
    {
      title: '历史消息',
      method: 'GET',
      base: 'v1',
      path: '/chat-sessions/{session_id}/messages',
      query: '?limit=50',
      description: '获取会话历史消息（可选 limit 只取最近 N 条，升序）。对话时把创建会话返回的 id 作为 session_id 传入，每轮问答结束后后端会自动写入用户消息与回答。',
      headers: ['Authorization: Bearer <登录JWT>'],
      response: '{"code":200,"data":[{"id":"...","sessionId":"...","role":"user","content":"...","createdAt":"..."}]}',
    },
    {
      title: '模型列表（免鉴权）',
      method: 'GET',
      base: 'v1',
      path: '/model-providers',
      description: '获取可用 LLM 供应商与模型，models[].modelId 即问数接口 model 参数的取值。',
      headers: ['（无需鉴权）'],
      response: '{"code":200,"data":[{"id":"...","name":"...","models":[{"modelId":"deepseek-chat"}]}]}',
    },
    {
      title: '本体实例列表（免鉴权）',
      method: 'GET',
      base: 'v1',
      path: '/instantiation/pipeline/tasks',
      query: '?size=10000',
      description: '获取已加载的本体实例，取 status=loaded 的 instanceName / tenantName 作为 ontology_names 的可选值。',
      headers: ['（无需鉴权）'],
      response: '{"code":200,"data":{"content":[{"instanceName":"...","tenantName":"...","instanceId":"...","status":"loaded"}]}}',
    },
    {
      title: '数据库列表（datasource_names 可选值）',
      method: 'GET',
      base: 'v1',
      path: '/datasources',
      query: '?page=0&size=1000',
      description: '获取平台已注册的数据源，name 即 datasource_names 的可选值（configJson 内含 dbType，密码已脱敏）。',
      headers: ['Authorization: Bearer <登录JWT>'],
      response: '{"code":200,"data":[{"id":"...","name":"...","type":"jdbc","configJson":"{\\"dbType\\":\\"doris\\"}"}]}',
    },
    {
      title: '外部 MCP 列表（mcp_server_names 可选值）',
      method: 'GET',
      base: 'v1',
      path: '/mcp/servers/available',
      description: '获取启用中且当前用户有权限的外部 MCP 服务，name 即 mcp_server_names 的可选值（不含 url/headersJson 密钥）。',
      headers: ['Authorization: Bearer <登录JWT>'],
      response: '{"code":200,"data":[{"id":"...","name":"...","type":"http","schemaLoad":"eager"}]}',
    },
    {
      title: '智能体对话（流式，推荐）',
      method: 'POST',
      path: '/chat/stream',
      description: '与本体智能体对话，返回 NDJSON 流（含思维链、回答内容、状态事件）。',
      headers: ['Authorization: Bearer <Token>', 'Content-Type: application/json'],
      body: `{
  "message": "帮我查询某本体实例的实体数量",
  "model": "模型ID（必填，须与模型管理中配置一致，如 deepseek-chat）",
  "ontology_names": ["可选，本体实例名（如「xxx本体库」或「某租户 / xxx本体库」）"],
  "datasource_names": ["可选，勾选的数据库（数据源名称，见「数据库列表」）；空数组=不查库"],
  "mcp_server_names": ["可选，勾选的外部 MCP 服务名称（见「外部 MCP 列表」）；空数组=不挂载外部 MCP"],
  "session_id": "可选，多轮会话标识（不传则新建会话）；传创建会话返回的 id 时，历史消息可通过历史消息接口读取",
  "skills": ["可选，技能名或版本化标识，如 \"data-item-validation\" 或 \"data-item-validation_v1_0_0\""]
}`,
      response: 'NDJSON 流（application/x-ndjson）',
    },
    {
      title: '智能体对话（非流式）',
      method: 'POST',
      path: '/chat',
      description: '一次性返回完整回答，适合无需实时渲染的场景。',
      headers: ['Authorization: Bearer <Token>', 'Content-Type: application/json'],
      body: `{
  "message": "你的问题或指令",
  "model": "模型ID（必填，须与模型管理中配置一致，如 deepseek-chat）",
  "ontology_names": ["可选，本体实例名（如「xxx本体库」或「某租户 / xxx本体库」）"],
  "datasource_names": ["可选，勾选的数据库（数据源名称，见「数据库列表」）；空数组=不查库"],
  "mcp_server_names": ["可选，勾选的外部 MCP 服务名称（见「外部 MCP 列表」）；空数组=不挂载外部 MCP"],
  "session_id": "可选；传创建会话返回的 id 时，历史消息可通过历史消息接口读取",
  "skills": ["可选，技能名或版本化标识"]
}`,
      response: '{"reply": "回答内容", "session_id": "会话标识"}',
    },
    {
      title: '服务状态',
      method: 'GET',
      path: '/status',
      query: '?token=<Token>',
      description: '检查本体智能体服务是否可用（模型已配置 + Hermes CLI 可用）。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"available": true, ...}',
    },
    {
      title: '技能列表',
      method: 'GET',
      path: '/skills',
      query: '?token=<Token>',
      description: '获取可用技能列表（内置技能 + Hermes 技能）。',
      headers: ['Authorization: Bearer <Token>'],
      response: '[{"name": "...", "category": "...", "source": "...", ...}]',
    },
    {
      title: '文件列表',
      method: 'GET',
      path: '/files',
      query: '?session_id=<会话标识>&token=<Token>',
      description: '列出智能体生成的文件（session_id 可选）。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"files": [...]}',
    },
    {
      title: '文件下载',
      method: 'GET',
      path: '/files/download',
      query: '?path=<文件路径>&token=<Token>',
      description: '下载智能体生成的文件（path 为 /files 返回的文件路径）。',
      headers: ['Authorization: Bearer <Token>'],
      response: '文件二进制流',
    },
    {
      title: '取消任务',
      method: 'POST',
      path: '/cancel/{task_id}',
      description: '取消正在运行的任务（task_id 来自对话流的 task 事件）。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"ok": true, "message": "任务已取消", "task_id": "..."}',
    },
    {
      title: '日程列表',
      method: 'GET',
      path: '/schedules',
      query: '?token=<Token>',
      description: '列出当前用户的日程（定时任务），含执行状态、下次运行时间、最近执行结果等。',
      headers: ['Authorization: Bearer <Token>'],
      response: '[{"id": "...", "name": "...", "status": "active", "nextRun": "...", "lastResult": "...", ...}]',
    },
    {
      title: '创建日程',
      method: 'POST',
      path: '/schedules',
      description: '创建日程（定时任务），支持单次 / 多次执行，可配置执行模型、关联本体与结果推送地址。',
      headers: ['Authorization: Bearer <Token>', 'Content-Type: application/json'],
      body: `{
  "name": "每日数据同步",
  "executionCount": "multiple",
  "frequency": "daily",
  "executionTime": "09:00",
  "command": "每天早上同步产品数据并更新本体",
  "model": "deepseek-chat",
  "ontologyNames": "可选，关联本体实例名或实例 ID（逗号分隔）",
  "webhookUrl": "可选，结果推送地址（POST）"
}`,
      response: '{"id": "...", "name": "...", "status": "active", ...}',
    },
    {
      title: '更新日程',
      method: 'PUT',
      path: '/schedules/{schedule_id}',
      description: '更新指定日程的配置或状态（如暂停 / 恢复）。',
      headers: ['Authorization: Bearer <Token>', 'Content-Type: application/json'],
      body: `{
  "status": "active",
  "command": "更新后的任务描述",
  "ontologyNames": "可选，关联本体实例名或实例 ID（逗号分隔）",
  "webhookUrl": "可选"
}`,
      response: '{"id": "...", ...}',
    },
    {
      title: '删除日程',
      method: 'DELETE',
      path: '/schedules/{schedule_id}',
      description: '删除指定日程。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"code": 200, "message": "操作成功"}',
    },
    {
      title: '立即执行日程',
      method: 'POST',
      path: '/schedules/{schedule_id}/run',
      description: '立即触发一次日程执行（异步），执行完成后把结果 POST 到该日程配置的 webhookUrl。',
      headers: ['Authorization: Bearer <Token>'],
      response: '{"code": 200, "message": "操作成功"}',
    },
    {
      title: '批量删除日程',
      method: 'POST',
      path: '/schedules/batch-delete',
      description: '批量删除当前用户的日程（按用户名隔离），同时级联清理每个日程关联的专有输出会话。',
      headers: ['Authorization: Bearer <Token>', 'Content-Type: application/json'],
      body: `{
  "ids": ["日程ID1", "日程ID2"]
}`,
      response: '{"ok": true, "deleted": 2}',
    },
    {
      title: '查看日程输出',
      method: 'GET',
      path: '/schedules/{schedule_id}/messages',
      description: '获取指定日程专有输出窗口的执行对话（每次执行 = 一条「执行指令」user 消息 + 一条「执行结果」assistant 消息，按时间升序）。',
      headers: ['Authorization: Bearer <Token>'],
      response: '[{"id": "...", "role": "user", "content": "执行指令", "createdAt": "..."}, {"id": "...", "role": "assistant", "content": "执行结果", "createdAt": "..."}]',
    },
  ];

  const fetchData = useCallback(async (page: number, size: number) => {
    setLoading(true);
    try {
      const result = await getAgentTokens({ page, size });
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
      const result = await createAgentToken({ name: values.name });
      message.success('Token 已生成');
      setCreateModalVisible(false);
      setNewTokenData({ fullToken: result.fullToken, name: result.name });
      setResultModalVisible(true);
      fetchData(0, pagination.pageSize);
    } catch {
      // 表单验证失败/网络错误
    }
  };

  const handleToggle = async (record: AgentApiToken) => {
    try {
      await toggleAgentToken(record.id);
      message.success(record.enabled ? '已停用' : '已启用');
      fetchData(pagination.current - 1, pagination.pageSize);
    } catch {
      // 错误已在拦截器中处理
    }
  };

  const handleDelete = async (id: string) => {
    try {
      await deleteAgentToken(id);
      message.success('Token 已删除');
      fetchData(pagination.current - 1, pagination.pageSize);
    } catch {
      // 错误已在拦截器中处理
    }
  };

  const handleCopy = async (record: AgentApiToken) => {
    try {
      const result = await revealAgentToken(record.id);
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
      render: (_: any, record: AgentApiToken) => (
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
    const color = method === 'GET' ? 'green' : method === 'POST' ? 'blue' : 'red';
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
      <Title level={4} style={{ marginTop: 0 }}>对外服务 API</Title>
      <Paragraph type="secondary">
        为外部系统调用本体智能体接口生成账号级 Token。每个账号的 Token 唯一，调用时需携带自己的 Token。
      </Paragraph>

      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 16 }}
        message="接入说明"
        description={
          <div style={{ fontSize: 13, lineHeight: 1.8 }}>
            <div>智能体接口地址：<Text code copyable>{apiBase}</Text></div>
            <div>会话 / 列表接口地址：<Text code copyable>{apiV1Base}</Text></div>
            <div>认证说明（两类凭据，勿混用）：</div>
            <div style={{ marginLeft: 12 }}>
              ① 会话管理、列表接口：先 <Text code>POST /api/v1/auth/login</Text> 登录，再携带 <Text code>Authorization: Bearer &lt;登录JWT&gt;</Text>
            </div>
            <div style={{ marginLeft: 12 }}>
              ② 智能体问数接口：可用登录 JWT，也可用本页「Token 管理」生成的 <Text code>ontoagent_</Text> 对外 Token
            </div>
            <div style={{ marginLeft: 12 }}>
              ③ 查询参数：<Text code>?token=&lt;Token&gt;</Text>（仅智能体接口支持，适合浏览器直接访问 / 下载）
            </div>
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
            description: 'POST /api/v1/auth/login 获取登录 JWT',
          },
          {
            title: '第二步：会话 / 列表',
            description: '用登录 JWT 调 /api/v1/chat-sessions、model-providers 等',
          },
          {
            title: '第三步：问数',
            description: '用登录 JWT 或 ontoagent_ Token 调 /agent/hermes/chat/stream',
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
        title="生成新 API Token"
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
        title="API Token"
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

export default ApiTokenPanel;
