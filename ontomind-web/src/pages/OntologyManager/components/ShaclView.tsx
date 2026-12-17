/**
 * ShaclView — SHACL 约束校验（模式级 TBox，按 ontologyId 维度）
 *
 * 在本体模型管理内提供 SHACL 形状的查看/编辑/保存，并对本体模式（TBox）
 * 执行模式级校验，展示违规条目与历史落库看板。
 */
import React, { useState, useEffect, useCallback } from 'react';
import {
  Card, Row, Col, Button, Space, Table, Tag, Alert, Spin,
  Input, message, Popconfirm, Typography, Empty, Segmented,
} from 'antd';
import {
  SafetyOutlined, SaveOutlined, DeleteOutlined, PlayCircleOutlined,
  FileTextOutlined, WarningOutlined, CheckCircleOutlined, ReloadOutlined,
  UnorderedListOutlined, PartitionOutlined,
} from '@ant-design/icons';
import {
  listShaclShapes, createShaclShape, updateShaclShape, deleteShaclShape,
  shaclValidateSchema, listShaclViolations, explainShaclConstraints,
} from '@/api/shacl';
import type { ShaclShape, ShaclValidationResult, ShaclViolation, ShaclConstraintRule } from '@/api/shacl';
import ShaclGraph from './ShaclGraph';

const { Text, Title } = Typography;

/** 形状默认模板（模式级 TBox 示例：要求每个 owl:Class 都有 rdfs:label） */
const DEFAULT_SHACL_TEMPLATE = `@prefix sh:   <http://www.w3.org/ns/shacl#> .
@prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
@prefix owl:  <http://www.w3.org/2002/07/owl#> .
@prefix :     <http://ontomind.org/ontology#> .

# 模式级（TBox）约束示例：要求每个 owl:Class 至少有一个 rdfs:label
# 其它可用约束：sh:minCount / sh:datatype / sh:class / sh:minInclusive / sh:maxInclusive /
#             sh:minLength / sh:maxLength / sh:pattern / sh:in / sh:nodeKind
: a sh:NodeShape ;
    sh:targetClass owl:Class ;
    sh:property [ sh:path rdfs:label ; sh:minCount 1 ] .
`;

interface ShaclViewProps {
  ontologyId: string;
}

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
  { title: '检查时间', dataIndex: 'checkedAt', key: 'checkedAt', width: 180, render: (v: string) => (v ? new Date(v).toLocaleString() : '-') },
];

const ruleColumns = [
  { title: '目标', dataIndex: 'target', key: 'target', width: 220, ellipsis: true, render: (v: string) => (v ? <Text code>{v}</Text> : '-') },
  { title: '属性路径', dataIndex: 'path', key: 'path', width: 160, ellipsis: true, render: (v: string) => (v ? <Text code>{v}</Text> : '-') },
  { title: '规则说明', dataIndex: 'description', key: 'description', ellipsis: true },
];

export default function ShaclView({ ontologyId }: ShaclViewProps) {
  const [shape, setShape] = useState<ShaclShape | null>(null);
  const [shapeName, setShapeName] = useState('');
  const [shapeTtl, setShapeTtl] = useState(DEFAULT_SHACL_TEMPLATE);
  const [loading, setLoading] = useState(false);
  const [validating, setValidating] = useState(false);
  const [result, setResult] = useState<ShaclValidationResult | null>(null);
  const [violations, setViolations] = useState<ShaclViolation[]>([]);
  const [rules, setRules] = useState<ShaclConstraintRule[]>([]);
  const [explaining, setExplaining] = useState(false);
  // 约束说明展示方式：规则清单（方案A）| 关系图（方案B）
  const [view, setView] = useState<'rules' | 'graph'>('rules');
  const [graphKey, setGraphKey] = useState(0);

  const loadShape = useCallback(async () => {
    setLoading(true);
    setRules([]);
    try {
      const all = await listShaclShapes(ontologyId);
      const list = Array.isArray(all) ? all : [];
      const matched = list[0];
      if (matched) {
        setShape(matched);
        setShapeName(matched.name || '');
        setShapeTtl(matched.ttlContent || '');
      } else {
        setShape(null);
        setShapeName('');
        setShapeTtl(DEFAULT_SHACL_TEMPLATE);
      }
      setGraphKey((k) => k + 1);
    } catch (e: any) {
      message.error('加载 SHACL 形状失败: ' + (e?.message || e));
    } finally {
      setLoading(false);
    }
  }, [ontologyId]);

  const loadViolations = useCallback(async () => {
    try {
      const list = await listShaclViolations({ ontologyId });
      setViolations(list || []);
    } catch (e: any) {
      message.error('加载违规记录失败: ' + (e?.message || e));
    }
  }, [ontologyId]);

  useEffect(() => {
    setResult(null);
    loadShape();
    loadViolations();
  }, [loadShape, loadViolations]);

  const handleValidate = async () => {
    setValidating(true);
    try {
      const res = await shaclValidateSchema(ontologyId, shapeTtl);
      setResult(res);
      await loadViolations();
    } catch (e: any) {
      message.error('SHACL 模式级校验失败: ' + (e?.message || e));
    } finally {
      setValidating(false);
    }
  };

  const handleSave = async () => {
    if (!shapeTtl || !shapeTtl.trim()) {
      message.warning('形状内容不能为空');
      return;
    }
    setLoading(true);
    try {
      if (shape?.id) {
        await updateShaclShape(shape.id, {
          ontologyId,
          name: shapeName || 'SHACL 形状',
          ttlContent: shapeTtl,
        });
        message.success('形状已更新（版本 +1）');
      } else {
        await createShaclShape({
          ontologyId,
          name: shapeName || 'SHACL 形状',
          ttlContent: shapeTtl,
        });
        message.success('形状已创建');
      }
      await loadShape();
    } catch (e: any) {
      message.error('保存失败: ' + (e?.message || e));
    } finally {
      setLoading(false);
    }
  };

  const handleDelete = async () => {
    if (!shape?.id) return;
    setLoading(true);
    try {
      await deleteShaclShape(shape.id);
      setShape(null);
      setShapeName('');
      setShapeTtl(DEFAULT_SHACL_TEMPLATE);
      setRules([]);
      message.success('形状已删除');
      await loadShape();
    } catch (e: any) {
      message.error('删除失败: ' + (e?.message || e));
    } finally {
      setLoading(false);
    }
  };

  const handleExplain = async () => {
    if (!shapeTtl || !shapeTtl.trim()) {
      message.warning('形状内容不能为空');
      return;
    }
    setExplaining(true);
    try {
      const list = await explainShaclConstraints(shapeTtl);
      setRules(list || []);
    } catch (e: any) {
      message.error('解析规则说明失败: ' + (e?.message || e));
    } finally {
      setExplaining(false);
    }
  };

  return (
    <div style={{ padding: 24 }}>
      <Title level={4} style={{ marginBottom: 16 }}>
        <SafetyOutlined style={{ marginRight: 8 }} />
        SHACL 约束校验
      </Title>

      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 16 }}
        message="模式级（TBox）校验"
        description="校验对象是本体的模式（类/属性/规则三元组，命名图 = ontologyId）。从 Markdown 提取自动派生的形状以业务类为目标（sh:targetClass），用于实例校验；若要校验模式本身，请用 sh:targetClass owl:Class 这类面向模式的目标。"
      />

      <Row gutter={16}>
        {/* 左：形状编辑器 */}
        <Col xs={24} lg={12}>
          <Card
            size="small"
            title={
              <Space>
                <FileTextOutlined />
                形状编辑器
                {shape && <Tag color="blue">v{shape.version || 1}</Tag>}
              </Space>
            }
            extra={
              <Space>
                <Button size="small" icon={<ReloadOutlined />} loading={loading} onClick={loadShape}>刷新</Button>
                <Popconfirm title="确定删除当前形状？" onConfirm={handleDelete} disabled={!shape?.id}>
                  <Button size="small" danger icon={<DeleteOutlined />} disabled={!shape?.id}>删除</Button>
                </Popconfirm>
              </Space>
            }
            style={{ marginBottom: 16 }}
          >
            <Space direction="vertical" style={{ width: '100%' }} size={12}>
              {!shape && (
                <Alert type="info" showIcon message="当前本体暂无 SHACL 形状（未从 Markdown 提取派生，或已删除）。可在下方编写形状后「创建形状」。" />
              )}
              <Input
                addonBefore="名称"
                placeholder="形状名称"
                value={shapeName}
                onChange={(e) => setShapeName(e.target.value)}
              />
              <Input.TextArea
                value={shapeTtl}
                onChange={(e) => setShapeTtl(e.target.value)}
                autoSize={{ minRows: 18, maxRows: 30 }}
                style={{ fontFamily: 'Consolas, Monaco, "Courier New", monospace', fontSize: 12, lineHeight: 1.5 }}
                placeholder="SHACL 形状 TTL"
              />
              <Space wrap>
                <Button type="primary" icon={<SaveOutlined />} loading={loading} onClick={handleSave}>
                  {shape ? '保存形状（版本 +1）' : '创建形状'}
                </Button>
                <Button icon={<PlayCircleOutlined />} loading={validating} onClick={handleValidate}>
                  执行模式级校验
                </Button>
                <Button icon={<UnorderedListOutlined />} loading={explaining} onClick={handleExplain}>
                  解析规则说明
                </Button>
              </Space>
            </Space>
          </Card>
        </Col>

        {/* 右：校验结果 + 违规看板 */}
        <Col xs={24} lg={12}>
          <Card
            size="small"
            title={<Space><SafetyOutlined />校验结果</Space>}
            style={{ marginBottom: 16 }}
          >
            {validating ? (
              <div style={{ textAlign: 'center', padding: 60 }}><Spin tip="正在校验..." /></div>
            ) : !result ? (
              <Empty description="执行模式级校验后查看结果" />
            ) : result.shapeInvalid ? (
              <Alert
                type="warning"
                showIcon
                icon={<WarningOutlined />}
                message="形状 TTL 非法，未执行校验"
                description="当前形状内容无法解析为合法 SHACL。请检查 TTL 语法（前缀、分号、目标类型）后重试。"
                style={{ marginBottom: 12 }}
              />
            ) : result.shapeConfigured === false ? (
              <Alert
                type="info"
                showIcon
                message="未配置形状，未执行校验"
                description="当前本体暂无有效 SHACL 形状（未从 Markdown 提取派生，或已删除）。可在左侧编写形状后「创建形状」。"
                style={{ marginBottom: 12 }}
              />
            ) : result.skipped ? (
              <Alert
                type="warning"
                showIcon
                icon={<WarningOutlined />}
                message="校验已跳过"
                description={result.skippedReason || '数据过大，未执行在线校验'}
                style={{ marginBottom: 12 }}
              />
            ) : (
              <>
                <Alert
                  type={result.conforms ? 'success' : 'error'}
                  showIcon
                  icon={result.conforms ? <CheckCircleOutlined /> : <WarningOutlined />}
                  message={result.conforms ? '校验通过（符合约束）' : '校验未通过（存在违规）'}
                  description={
                    <Space>
                      <Tag color="error">{result.errorCount || 0} 错误</Tag>
                      <Tag color="warning">{result.warningCount || 0} 警告</Tag>
                    </Space>
                  }
                  style={{ marginBottom: 12 }}
                />
                <Table
                  size="small"
                  rowKey={(_, idx) => String(idx)}
                  columns={entryColumns}
                  dataSource={result.entries || []}
                  pagination={false}
                  locale={{ emptyText: '无违规' }}
                />
              </>
            )}
          </Card>

          <Card
            size="small"
            title={<Space><FileTextOutlined />违规看板（历史落库）</Space>}
            extra={<Button size="small" icon={<ReloadOutlined />} onClick={loadViolations}>刷新</Button>}
          >
            <Table
              size="small"
              rowKey={(r: ShaclViolation) => r.id || String(r.checkedAt)}
              columns={violationColumns}
              dataSource={violations}
              pagination={{ pageSize: 8 }}
              locale={{ emptyText: '暂无违规记录' }}
            />
          </Card>
        </Col>
      </Row>

      {/* 约束规则说明：把 TTL 翻译成自然语言规则清单（方案A）或 UML 关系图（方案B） */}
      <Card
        size="small"
        title={<Space><UnorderedListOutlined />约束规则说明</Space>}
        extra={
          <Segmented
            size="small"
            value={view}
            onChange={(v) => setView(v as 'rules' | 'graph')}
            options={[
              { label: '规则清单', value: 'rules', icon: <UnorderedListOutlined /> },
              { label: '关系图', value: 'graph', icon: <PartitionOutlined /> },
            ]}
          />
        }
        style={{ marginTop: 16 }}
      >
        {view === 'rules' ? (
          rules.length === 0 ? (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description="点击「解析规则说明」把形状 TTL 翻译成一条条可读的约束规则"
            />
          ) : (
            <Table
              size="small"
              rowKey={(_, idx) => String(idx)}
              columns={ruleColumns}
              dataSource={rules}
              pagination={{ pageSize: 10 }}
            />
          )
        ) : (
          <ShaclGraph ontologyId={ontologyId} shapesTtl={shapeTtl} refreshKey={graphKey} />
        )}
      </Card>
    </div>
  );
}
