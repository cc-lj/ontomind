import React, { useState, useEffect, useCallback } from 'react';
import {
  Card, Row, Col, Select, Button, Space, Table, Tag, Alert, Spin,
  Input, message, Popconfirm, Typography, Empty, Descriptions,
} from 'antd';
import {
  SafetyOutlined, SaveOutlined, DeleteOutlined, PlayCircleOutlined,
  FileTextOutlined, WarningOutlined, CheckCircleOutlined, ReloadOutlined,
} from '@ant-design/icons';
import AceEditor from 'react-ace';
import 'ace-builds/src-noconflict/mode-sparql';
import 'ace-builds/src-noconflict/theme-tomorrow_night';
import 'ace-builds/src-noconflict/ext-language_tools';
import { listInstances, listTenants } from '@/api/instantiation';
import {
  listShaclShapes, createShaclShape, updateShaclShape, deleteShaclShape,
  shaclValidateInstances, listShaclViolations,
} from '@/api/shacl';
import type {
  ShaclShape, ShaclValidationResult, ShaclViolation, ShaclViolationDto,
} from '@/api/shacl';
import type { OntologyInstance, Tenant } from '@/types/instantiation';
import { displayGraphUri } from '@/utils/format';

const { Text, Title } = Typography;

const DEFAULT_SHAPE_TTL = `@prefix sh:   <http://www.w3.org/ns/shacl#> .
@prefix xsd:  <http://www.w3.org/2001/XMLSchema#> .
@prefix rdf:  <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
@prefix ex:   <http://example.org/> .

# 示例：要求每个实例至少有一个 rdf:type
ex:TypeShape a sh:NodeShape ;
    sh:targetClass rdfs:Resource ;
    sh:property [ sh:path rdf:type ; sh:minCount 1 ] .
`;

export default function ShaclConstraintCheck() {
  const [instances, setInstances] = useState<OntologyInstance[]>([]);
  const [tenants, setTenants] = useState<Tenant[]>([]);
  const [shapes, setShapes] = useState<ShaclShape[]>([]);

  const [selectedGraphUri, setSelectedGraphUri] = useState<string>();

  // 形状编辑态
  const [currentShapeId, setCurrentShapeId] = useState<string>();
  const [derivedPreview, setDerivedPreview] = useState(false);
  const [shapeName, setShapeName] = useState<string>('');
  const [shapeTtl, setShapeTtl] = useState<string>(DEFAULT_SHAPE_TTL);
  const [shapeVersion, setShapeVersion] = useState<number>(1);

  // 校验结果
  const [validationResult, setValidationResult] = useState<ShaclValidationResult | null>(null);
  const [violations, setViolations] = useState<ShaclViolation[]>([]);

  const [loadingShapes, setLoadingShapes] = useState(false);
  const [validating, setValidating] = useState(false);

  // ============ 数据加载 ============
  const loadBase = useCallback(async () => {
    try {
      const [inst, tenantList] = await Promise.all([listInstances(), listTenants()]);
      setInstances(Array.isArray(inst) ? inst : []);
      setTenants(Array.isArray(tenantList) ? tenantList : []);
    } catch (e: any) {
      message.error('加载基础数据失败: ' + (e?.message || e));
    }
  }, []);

  const loadShapes = useCallback(async () => {
    setLoadingShapes(true);
    try {
      const list = await listShaclShapes();
      setShapes(list || []);
    } catch (e: any) {
      message.error('加载形状失败: ' + (e?.message || e));
    } finally {
      setLoadingShapes(false);
    }
  }, []);

  const loadViolations = useCallback(async (graphUri?: string) => {
    // 只展示当前选中实例库的历史告警；未选择时不展示任何告警
    if (!graphUri) {
      setViolations([]);
      return;
    }
    try {
      const list = await listShaclViolations({ graphUri });
      setViolations(list || []);
    } catch (e: any) {
      message.error('加载违规记录失败: ' + (e?.message || e));
    }
  }, []);

  useEffect(() => {
    loadBase();
    loadShapes();
  }, [loadBase, loadShapes]);

  // 选中实例库变化 → 重新加载该实例库的历史告警
  useEffect(() => {
    loadViolations(selectedGraphUri);
  }, [selectedGraphUri, loadViolations]);

  // ============ 本体实例切换 → 加载对应形状 ============
  useEffect(() => {
    if (!selectedGraphUri) {
      setCurrentShapeId(undefined);
      setDerivedPreview(false);
      setShapeName('');
      setShapeVersion(1);
      setShapeTtl(DEFAULT_SHAPE_TTL);
      return;
    }
    const inst = instances.find((i) => i.graphUri === selectedGraphUri);
    // 1) 实例专属形状（graphUri 维度）
    const matched = shapes.find((s) => s.graphUri === selectedGraphUri);
    if (matched) {
      setCurrentShapeId(matched.id);
      setDerivedPreview(false);
      setShapeName(matched.name || '');
      setShapeTtl(matched.ttlContent || '');
      setShapeVersion(matched.version || 1);
      return;
    }
    // 2) 回退：本体派生形状（ontologyId 维度）——只读预览，保存时另存为实例专属形状
    const derived = inst?.ontologyId
      ? shapes.find((s) => s.ontologyId === inst.ontologyId)
      : undefined;
    if (derived) {
      setCurrentShapeId(undefined);
      setDerivedPreview(true);
      setShapeName(derived.name || '');
      setShapeTtl(derived.ttlContent || '');
      setShapeVersion(derived.version || 1);
      return;
    }
    // 3) 无任何形状 → 模板
    setCurrentShapeId(undefined);
    setDerivedPreview(false);
    // 无已保存形状时，用实例名称作为默认形状名，避免「名称」栏为空
    setShapeName(inst?.name || '');
    setShapeVersion(1);
    setShapeTtl(DEFAULT_SHAPE_TTL);
  }, [selectedGraphUri, shapes, instances]);

  // ============ 形状保存 / 删除 ============
  const handleSaveShape = async () => {
    if (!selectedGraphUri) {
      message.warning('请先选择本体实例');
      return;
    }
    if (!shapeTtl || !shapeTtl.trim()) {
      message.warning('形状内容不能为空');
      return;
    }
    setLoadingShapes(true);
    try {
      if (currentShapeId) {
        await updateShaclShape(currentShapeId, {
          graphUri: selectedGraphUri,
          name: shapeName || '未命名形状',
          ttlContent: shapeTtl,
        });
        message.success('形状已更新（版本 +1）');
      } else {
        const created = await createShaclShape({
          graphUri: selectedGraphUri,
          name: shapeName || '未命名形状',
          ttlContent: shapeTtl,
        });
        setCurrentShapeId(created?.id);
        setShapeVersion(created?.version || 1);
        setDerivedPreview(false);
        message.success('形状已创建');
      }
      await loadShapes();
    } catch (e: any) {
      message.error('保存失败: ' + (e?.message || e));
    } finally {
      setLoadingShapes(false);
    }
  };

  const handleDeleteShape = async () => {
    if (!currentShapeId) return;
    setLoadingShapes(true);
    try {
      await deleteShaclShape(currentShapeId);
      setCurrentShapeId(undefined);
      setDerivedPreview(false);
      setShapeName('');
      setShapeVersion(1);
      setShapeTtl(DEFAULT_SHAPE_TTL);
      message.success('形状已删除');
      await loadShapes();
    } catch (e: any) {
      message.error('删除失败: ' + (e?.message || e));
    } finally {
      setLoadingShapes(false);
    }
  };

  // ============ 校验 ============
  const handleValidateInstances = async () => {
    if (!selectedGraphUri) { message.warning('请选择本体实例'); return; }
    // 无 graphUri 专属形状时回退到所属本体的派生形状（Markdown 提取闭环自动生成）
    const inst = instances.find((i) => i.graphUri === selectedGraphUri);
    setValidating(true);
    try {
      const res = await shaclValidateInstances(selectedGraphUri, inst?.ontologyId);
      setValidationResult(res);
      await loadViolations(selectedGraphUri);
    } catch (e: any) {
      message.error('实例级校验失败: ' + (e?.message || e));
    } finally {
      setValidating(false);
    }
  };

  // ============ 表格列 ============
  const severityTag = (sev?: string) =>
    sev === 'error' ? <Tag color="error" icon={<WarningOutlined />}>错误</Tag> : <Tag color="warning">警告</Tag>;

  const entryColumns = [
    { title: '级别', dataIndex: 'severity', key: 'severity', width: 90, render: severityTag },
    { title: '焦点节点', dataIndex: 'focusNode', key: 'focusNode', ellipsis: true, render: (v: string) => <Text code>{v || '-'}</Text> },
    { title: '路径', dataIndex: 'resultPath', key: 'resultPath', ellipsis: true, render: (v: string) => <Text code>{v || '-'}</Text> },
    { title: '消息', dataIndex: 'message', key: 'message', ellipsis: true },
    { title: '值', dataIndex: 'value', key: 'value', ellipsis: true, render: (v: string) => (v ? <Text code>{v}</Text> : '-') },
  ];

  const violationColumns = [
    { title: '级别', dataIndex: 'severity', key: 'severity', width: 90, render: severityTag },
    { title: '焦点节点', dataIndex: 'focusNode', key: 'focusNode', ellipsis: true, render: (v: string) => <Text code>{v || '-'}</Text> },
    { title: '路径', dataIndex: 'resultPath', key: 'resultPath', ellipsis: true, render: (v: string) => <Text code>{v || '-'}</Text> },
    { title: '消息', dataIndex: 'message', key: 'message', ellipsis: true },
    { title: '数据图', dataIndex: 'graphUri', key: 'graphUri', ellipsis: true, render: (v: string) => <span>{displayGraphUri(v) || '-'}</span> },
    { title: '检查时间', dataIndex: 'checkedAt', key: 'checkedAt', width: 180, render: (v: string) => (v ? new Date(v).toLocaleString() : '-') },
  ];

  const currentEntries: ShaclViolationDto[] = validationResult?.entries || [];

  return (
    <div style={{ padding: 24 }}>
      <Title level={4} style={{ marginBottom: 20 }}>
        <SafetyOutlined style={{ marginRight: 8 }} />
        SHACL 约束校验
      </Title>

      {/* 顶栏：校验触发 */}
      <Card size="small" style={{ marginBottom: 16 }}>
        <Row gutter={[16, 12]} align="middle">
          <Col flex="auto">
            <Space wrap>
              <Select
                style={{ width: 260 }}
                placeholder="选择本体实例（形状 + 数据图）"
                value={selectedGraphUri}
                onChange={setSelectedGraphUri}
                options={instances.map((i) => {
                  const tenantName = tenants.find((t) => t.id === i.tenantId)?.name;
                  return { value: i.graphUri, label: tenantName ? `${i.name} [${tenantName}]` : i.name };
                })}
                showSearch
                optionFilterProp="label"
                allowClear
              />
              <Button type="primary" icon={<PlayCircleOutlined />} loading={validating} onClick={handleValidateInstances}>
                实例级校验
              </Button>
            </Space>
          </Col>
        </Row>
      </Card>

      <Row gutter={16}>
        {/* 左：形状编辑器 */}
        <Col xs={24} lg={12}>
          <Card
            size="small"
            title={
              <Space>
                <FileTextOutlined />
                形状编辑器
                {currentShapeId && <Tag color="blue">v{shapeVersion}</Tag>}
              </Space>
            }
            extra={
              <Space>
                <Button icon={<ReloadOutlined />} loading={loadingShapes} onClick={loadShapes}>刷新</Button>
                <Popconfirm title="确定删除当前形状？" onConfirm={handleDeleteShape} disabled={!currentShapeId}>
                  <Button danger icon={<DeleteOutlined />} disabled={!currentShapeId}>删除</Button>
                </Popconfirm>
              </Space>
            }
            style={{ marginBottom: 16 }}
          >
            <Space direction="vertical" style={{ width: '100%' }} size={12}>
              {derivedPreview && (
                <Alert
                  type="info"
                  showIcon
                  message="当前显示的是本体自动派生的形状（按 ontologyId 关联，非本实例专属）。修改后可点击「创建形状」另存为本实例专属形状；原派生形状不会被改动。"
                />
              )}
              <Input
                addonBefore="名称"
                placeholder="形状名称"
                value={shapeName}
                onChange={(e) => setShapeName(e.target.value)}
              />
              <div style={{ border: '1px solid #d9d9d9', borderRadius: 8, overflow: 'hidden' }}>
                <AceEditor
                  mode="sparql"
                  theme="tomorrow_night"
                  value={shapeTtl}
                  onChange={setShapeTtl}
                  name="shacl-shape-editor"
                  editorProps={{ $blockScrolling: true }}
                  setOptions={{
                    fontSize: 13, showPrintMargin: false, showGutter: true,
                    highlightActiveLine: true, tabSize: 2, useSoftTabs: true,
                  }}
                  style={{ width: '100%', minHeight: 420 }}
                />
              </div>
              <Button type="primary" icon={<SaveOutlined />} loading={loadingShapes} onClick={handleSaveShape} block>
                {currentShapeId ? '保存形状（版本 +1）' : '创建形状'}
              </Button>
            </Space>
          </Card>
        </Col>

        {/* 右：校验结果 */}
        <Col xs={24} lg={12}>
          <Card
            size="small"
            title={
              <Space>
                <SafetyOutlined />
                校验结果
              </Space>
            }
            style={{ marginBottom: 16 }}
          >
            {validating ? (
              <div style={{ textAlign: 'center', padding: 60 }}><Spin tip="正在校验..." /></div>
            ) : !validationResult ? (
              <Empty description="选择本体实例后执行校验" />
            ) : validationResult.shapeInvalid ? (
              <Alert
                type="warning"
                showIcon
                icon={<WarningOutlined />}
                message="形状 TTL 非法，未执行校验"
                description="当前形状内容无法解析为合法 SHACL。请检查 TTL 语法（前缀、分号、目标类型）后重试。"
                style={{ marginBottom: 12 }}
              />
            ) : validationResult.shapeConfigured === false ? (
              <Alert
                type="info"
                showIcon
                message="未配置形状，未执行校验"
                description="该本体实例暂无有效 SHACL 形状（无实例专属形状，也未从所属本体派生）。可在左侧编写形状后「创建形状」。"
                style={{ marginBottom: 12 }}
              />
            ) : validationResult.skipped ? (
              <Alert
                type="warning"
                showIcon
                icon={<WarningOutlined />}
                message="校验已跳过"
                description={validationResult.skippedReason || '实例库过大，未执行在线 SHACL 校验（数据仍可浏览与查询）'}
                style={{ marginBottom: 12 }}
              />
            ) : (
              <>
                <Alert
                  type={validationResult.conforms ? 'success' : 'error'}
                  showIcon
                  icon={validationResult.conforms ? <CheckCircleOutlined /> : <WarningOutlined />}
                  message={validationResult.conforms ? '校验通过（符合约束）' : '校验未通过（存在违规）'}
                  description={
                    <Space>
                      <Tag color="error">{validationResult.errorCount || 0} 错误</Tag>
                      <Tag color="warning">{validationResult.warningCount || 0} 警告</Tag>
                    </Space>
                  }
                  style={{ marginBottom: 12 }}
                />
                <Table
                  size="small"
                  rowKey={(_, idx) => String(idx)}
                  columns={entryColumns}
                  dataSource={currentEntries}
                  pagination={false}
                  locale={{ emptyText: '无违规' }}
                />
              </>
            )}
          </Card>

          <Card
            size="small"
            title={
              <Space>
                <FileTextOutlined />
                违规看板（历史落库）
              </Space>
            }
            extra={<Button size="small" icon={<ReloadOutlined />} onClick={() => loadViolations(selectedGraphUri)}>刷新</Button>}
          >
            <Table
              size="small"
              rowKey={(r: ShaclViolation) => r.id || String(r.checkedAt)}
              columns={violationColumns}
              dataSource={violations}
              pagination={{ pageSize: 8 }}
              locale={{ emptyText: selectedGraphUri ? '暂无违规记录' : '选择本体实例后查看该实例库的历史告警' }}
            />
          </Card>
        </Col>
      </Row>
    </div>
  );
}
