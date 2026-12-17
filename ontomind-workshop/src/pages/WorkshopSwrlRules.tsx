/**
 * WorkshopSwrlRules — SWRL 规则管理页面
 * 为当前 Workshop 应用的本体库定义 SWRL 规则（用于后向推理）
 */
import React, { useState, useEffect } from 'react';
import { useParams, useNavigate } from 'react-router-dom';
import { Layout, Typography, Button, Space, message, Card, Input, Modal, Form, Table, Tag, Popconfirm, Empty, Spin, Select, Alert } from 'antd';
import { PlusOutlined, DeleteOutlined, ArrowLeftOutlined, BulbOutlined, PlayCircleOutlined } from '@ant-design/icons';
import { getMockApp } from '@workshop/api/mock';
import type { WorkshopApp } from '@workshop/types';

const { Header, Content } = Layout;
const { Title, Text } = Typography;
const { TextArea } = Input;

interface SwrlRule {
  id: string; name: string; description: string; swrlRule: string; status: string; createdAt: string;
}

/** 将可能含多条 SWRL 规则（每条一行）的文本按行拆分为单条规则 */
function splitSwrlRules(text: string): string[] {
  if (!text) return [];
  const rules = text
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter((l) => l && !l.startsWith('```') && !l.startsWith('#') && /->|→|=>/.test(l));
  return rules.length ? rules : [text.trim()];
}

const WorkshopSwrlRules: React.FC = () => {
  const { appId } = useParams<{ appId: string }>();
  const navigate = useNavigate();
  const [app, setApp] = useState<WorkshopApp | null>(null);
  const [rules, setRules] = useState<SwrlRule[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalOpen, setModalOpen] = useState(false);
  const [form] = Form.useForm();
  const [saving, setSaving] = useState(false);
  const [generating, setGenerating] = useState(false);
  const [providers, setProviders] = useState<any[]>([]);
  const [selectedModel, setSelectedModel] = useState('');
  const [testing, setTesting] = useState(false);
  const [testResult, setTestResult] = useState<any>(null);
  const [testModalOpen, setTestModalOpen] = useState(false);
  const [vocabulary, setVocabulary] = useState<{ classes: any[]; properties: any[] }>({ classes: [], properties: [] });

  useEffect(() => {
    const oid = app?.ontologyModelId;
    if (!oid) return;
    let cancelled = false;
    (async () => {
      try {
        const { executeSparqlQuery } = await import('@/api/ontology');
        const classSparql = `PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#> SELECT DISTINCT ?class ?label WHERE { ?s a ?class . FILTER(!isBlank(?s)) OPTIONAL { ?class rdfs:label ?label } } LIMIT 9999`;
        const cr = await executeSparqlQuery(oid, classSparql);
        if (cancelled) return;
        const classes = (cr?.bindings || []).map((b: any) => ({ iri: b.class || '', label: b.label || (b.class || '').split('#').pop() || '', shortName: (b.class || '').split('#').pop() || '' }));
        const propSparql = `PREFIX owl: <http://www.w3.org/2002/07/owl#> SELECT DISTINCT ?prop ?label WHERE { { ?prop a owl:DatatypeProperty } UNION { ?s ?prop ?o . FILTER(isLiteral(?o)) } OPTIONAL { ?prop rdfs:label ?label } } LIMIT 9999`;
        const pr = await executeSparqlQuery(oid, propSparql);
        if (cancelled) return;
        const properties = (pr?.bindings || []).map((b: any) => ({ iri: b.prop || '', label: b.label || (b.prop || '').split('#').pop() || '', shortName: (b.prop || '').split('#').pop() || '' }));
        setVocabulary({ classes, properties });
      } catch (e) { console.warn('[SWRL] Schema 加载失败:', e); }
    })();
    return () => { cancelled = true; };
  }, [app?.ontologyModelId]);

  useEffect(() => {
    import('@/api/model').then(({ getActiveProviders }) => {
      getActiveProviders().then((list: any[]) => setProviders(list || [])).catch(() => {});
    });
  }, []);

  const handleGenerate = async () => {
    const desc = form.getFieldValue('description');
    if (!desc || !desc.trim()) { message.warning('请先填写规则描述'); return; }
    setGenerating(true);
    try {
      const { generateSwrl } = await import('@/api/rule');
      // 解析模型选择：providerId::modelId
      let providerId = ''; let modelId = '';
      if (selectedModel && selectedModel.includes('::')) {
        [providerId, modelId] = selectedModel.split('::');
      }
      const result = await generateSwrl(desc.trim(), vocabulary, providerId, modelId) as any;
      const swrl = result?.swrl || result?.data?.swrl || '';
      if (swrl) {
        form.setFieldsValue({ swrlRule: swrl });
        message.success('SWRL 规则已生成，请检查并保存');
      } else {
        message.warning('未能生成 SWRL，请手动输入');
      }
    } catch { message.error('AI 生成失败'); }
    setGenerating(false);
  };

  const ontologyId = app?.ontologyModelId || '';

  useEffect(() => {
    if (!appId) { setLoading(false); return; }
    const data = getMockApp(appId);
    if (data) {
      setApp(data);
      if (data.ontologyModelId) loadRules(data.ontologyModelId);
      else setLoading(false);
    } else {
      setLoading(false);
    }
  }, [appId]);

  const loadRules = async (oid: string) => {
    if (!oid) { setRules([]); setLoading(false); return; }
    setLoading(true);
    try {
      const { getRulesByOntology } = await import('@/api/rule');
      console.log('[SWRL] 加载规则, ontologyId:', oid);
      const data: any = await getRulesByOntology(oid);
      console.log('[SWRL] 规则返回:', data);
      const list = Array.isArray(data) ? data : data?.content || [];
      setRules(list.filter((r: any) => r.type === 'swrl'));
    } catch (e: any) {
      console.error('[SWRL] 加载规则失败:', e?.message);
      setRules([]);
    }
    setLoading(false);
  };

  const handleCreate = async () => {
    const values = await form.validateFields();
    setSaving(true);
    try {
      const { createRule } = await import('@/api/rule');
      // 支持 if-else 语义被拆成多条规则：逐条入库（名称加序号后缀避免重名）
      const rules = splitSwrlRules(values.swrlRule || '');
      for (let i = 0; i < rules.length; i++) {
        await createRule({
          name: rules.length > 1 && i > 0 ? `${values.name} (${i + 1})` : values.name,
          description: values.description || '',
          ontologyId,
          type: 'swrl',
          priority: 'medium',
          conditionJson: '{}',
          actionJson: '{}',
          swrlRule: rules[i],
        });
      }
      message.success(rules.length > 1 ? `已创建 ${rules.length} 条 SWRL 规则` : 'SWRL 规则创建成功');
      setModalOpen(false);
      form.resetFields();
      loadRules(ontologyId);
    } catch { message.error('创建失败'); }
    setSaving(false);
  };

  const handleTest = async (rule: SwrlRule) => {
    if (!rule.swrlRule) { message.warning('该规则没有 SWRL 表达式'); return; }
    setTesting(true);
    try {
      const { testAdHocSwrl } = await import('@/api/rule');
      const ontologyId = app?.ontologyModelId || '';
      const res = await testAdHocSwrl(rule.swrlRule, ontologyId) as any;
      setTestResult(res);
      setTestModalOpen(true);
    } catch (e: any) { message.error(e?.message || '测试失败'); }
    setTesting(false);
  };

  const handleDelete = async (id: string) => {
    try {
      const { deleteRule } = await import('@/api/rule');
      await deleteRule(id);
      message.success('已删除');
      loadRules(ontologyId);
    } catch { message.error('删除失败'); }
  };

  return (
    <Layout style={{ minHeight: '100vh', background: '#f0f2f5' }}>
      <Header style={{ background: '#0a2540', padding: '0 24px', display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
        <Space>
          <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => navigate(`/workshop/app/${appId}`)} style={{ color: '#fff' }}>返回编辑</Button>
          <Title level={4} style={{ color: '#fff', margin: 0 }}>SWRL 规则 — {app?.name || ''}</Title>
        </Space>
        <Button type="primary" icon={<PlusOutlined />} onClick={() => { form.resetFields(); setModalOpen(true); }}>新建规则</Button>
      </Header>
      <Content style={{ padding: 24, maxWidth: 900, margin: '0 auto', width: '100%' }}>
        <Card title={`📐 SWRL 规则列表 (${rules.length})`}>
          <Text type="secondary" style={{ display: 'block', marginBottom: 16 }}>
            定义自定义 SWRL 规则用于 Workshop 事件中的后向推理（BC Reasoning）。<br />
            规则不会在实例化时自动执行，仅在 Workshop 事件触发时才执行。<br />
            语法参考：<Text code>Person(?p) ^ hasAge(?p, ?age) ^ swrlb:greaterThan(?age, 18) -&gt; Adult(?p)</Text>
          </Text>
          {loading ? <Spin /> : rules.length === 0 ? (
            <Empty description="暂无 SWRL 规则，点击右上角新建" image={Empty.PRESENTED_IMAGE_SIMPLE} />
          ) : (
            <Table dataSource={rules} rowKey="id" size="small" pagination={false}
              columns={[
                { title: '规则名称', dataIndex: 'name', key: 'name', width: 160, render: (t: string, r: any) => <Space><Text strong>{t}</Text><Tag>{r.status}</Tag></Space> },
                { title: '规则描述', dataIndex: 'description', key: 'desc', width: 180, ellipsis: true, render: (t: string) => t ? <Text type="secondary">{t}</Text> : <Text type="secondary" style={{ color: '#ccc' }}>—</Text> },
                { title: 'SWRL 表达式', dataIndex: 'swrlRule', key: 'swrl', ellipsis: true, render: (t: string) => t ? <Text code style={{ fontSize: 11 }}>{t}</Text> : <Text type="secondary" style={{ color: '#ccc' }}>—</Text> },
                { title: '涉及类', dataIndex: 'involvedClasses', key: 'classes', width: 120, ellipsis: true, render: (t: string) => t ? <Text style={{ fontSize: 11 }}>{t}</Text> : <Text type="secondary" style={{ color: '#ccc' }}>—</Text> },
                { title: '数据属性', dataIndex: 'involvedDataProperties', key: 'props', width: 120, ellipsis: true, render: (t: string) => t ? <Text style={{ fontSize: 11 }}>{t}</Text> : <Text type="secondary" style={{ color: '#ccc' }}>—</Text> },
                { title: '操作', key: 'actions', width: 100, render: (_: any, r: any) => (
                  <Space size={4}>
                    <Button size="small" icon={<PlayCircleOutlined />} loading={testing} onClick={() => handleTest(r)}>测试</Button>
                    <Popconfirm title="确定删除？" onConfirm={() => handleDelete(r.id)}>
                      <Button size="small" danger icon={<DeleteOutlined />} />
                    </Popconfirm>
                  </Space>
                )},
              ]}
            />
          )}
        </Card>
      </Content>

      <Modal title="新建 SWRL 规则" open={modalOpen} onOk={handleCreate} onCancel={() => setModalOpen(false)} confirmLoading={saving} okText="保存" width={700}>
        <Form form={form} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item name="name" label="规则名称" rules={[{ required: true }]}>
            <Input placeholder="如：异常检验指标告警规则" />
          </Form.Item>
          <Form.Item name="description" label="业务描述（自然语言，用于 AI 生成）">
            <TextArea rows={2} placeholder="用自然语言描述规则，如：如果检验指标超过正常范围上限2倍，则标记为危急值" />
          </Form.Item>
          <Space style={{ marginBottom: 12 }} wrap>
            {vocabulary.classes.length === 0 && <Text type="secondary" style={{ fontSize: 11 }}>⏳ 正在加载本体 Schema...</Text>}
            {providers.length > 0 && (
              <Select size="small" placeholder="模型" style={{ width: 160 }}
                value={selectedModel || undefined} onChange={setSelectedModel} allowClear
                options={providers.flatMap((p: any) => (p.models || []).map((m: any) => ({
                  label: `${p.name} / ${m.name}`, value: `${p.id}::${m.id}`,
                })))} />
            )}
            <Button icon={<BulbOutlined />} onClick={handleGenerate} loading={generating} size="small">
              AI 生成 SWRL
            </Button>
            {vocabulary.classes.length > 0 && (
              <Text type="secondary" style={{ fontSize: 11 }}>
                已加载 {vocabulary.classes.length} 类, {vocabulary.properties.length} 属性
              </Text>
            )}
          </Space>
          <Form.Item name="swrlRule" label="SWRL 规则文本" rules={[{ required: true, message: '请输入 SWRL 规则' }]}>
            <TextArea rows={5} placeholder={`ClassName(?x) ^ hasProperty(?x, ?val) ^ swrlb:greaterThan(?val, 100) -> AlertInstance(?x)`}
              style={{ fontFamily: 'monospace' }} />
          </Form.Item>
        </Form>
      </Modal>

      {/* SWRL 测试结果弹窗 */}
      <Modal title="🧪 SWRL 测试结果" open={testModalOpen} onCancel={() => setTestModalOpen(false)} footer={null} width={600}>
        {testResult ? (
          <div style={{ marginTop: 12 }}>
            <Table size="small" pagination={false} dataSource={[
              { key: 'valid', label: '语法校验', value: testResult.valid ? '✅ 通过' : '❌ 失败', color: testResult.valid ? '#52c41a' : '#ff4d4f' },
              { key: 'bindings', label: '推断结果数', value: testResult.bindings?.length ?? testResult.resultCount ?? 'N/A', color: '#333' },
            ]} columns={[
              { title: '项目', dataIndex: 'label', key: 'label', width: 120 },
              { title: '结果', dataIndex: 'value', key: 'value', render: (v: string, r: any) => <Text style={{ color: r.color }}>{v}</Text> },
            ]} rowKey="key" />
            {testResult.bindings && testResult.bindings.length > 0 && (
              <div style={{ marginTop: 12 }}>
                <Text strong style={{ fontSize: 13 }}>推断结果（前10条）:</Text>
                <Table size="small" pagination={false} style={{ marginTop: 8 }}
                  dataSource={testResult.bindings.slice(0, 10)}
                  columns={Object.keys(testResult.bindings[0] || {}).map(k => ({ title: k, dataIndex: k, key: k, ellipsis: true }))}
                  rowKey={(_, i) => String(i)}
                />
              </div>
            )}
            {testResult.error && <Alert type="error" message={testResult.error} style={{ marginTop: 12 }} />}
          </div>
        ) : <Spin />}
      </Modal>
    </Layout>
  );
};

export default WorkshopSwrlRules;
