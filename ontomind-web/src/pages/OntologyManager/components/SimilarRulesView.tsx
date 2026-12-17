/**
 * SimilarRulesView — 相似规则查找与比对编排器
 *
 * 状态机：IDLE → SCANNING → RESULTS → COMPARING → MERGING
 *
 * 流程：
 *   1. 用户点击"开始扫描" → 调用 API 查找相似规则对
 *   2. 结果列表展示所有相似度 ≥ 阈值的规则对
 *   3. 点击"查看对比" → 左右分栏比对视图 (RuleCompareView)
 *   4. 点击"合并规则" → 打开合并编辑器 (RuleMergeModal)
 *   5. 合并完成后返回结果列表（自动刷新）
 */
import React, { useState, useCallback } from 'react';
import {
  Button, Select, Typography, Progress, Tag, Space,
  Spin, Empty, Alert, Table, message, Tooltip,
} from 'antd';
import {
  SearchOutlined, ArrowLeftOutlined, EyeOutlined,
  MergeCellsOutlined, ReloadOutlined,
} from '@ant-design/icons';
import type { BusinessRule, SimilarRulePair, SwrlVocabulary, ModelProvider } from '@/types';
import { findSimilarRules, getRulesByOntology } from '@/api/rule';
import { getActiveProviders } from '@/api/model';
import { firstChatModelKey, isEmbeddingModel } from '@/utils/model';
import RuleCompareView from './RuleCompareView';
import RuleMergeModal from './RuleMergeModal';

const { Title, Text, Paragraph } = Typography;

// ==================== 状态枚举 ====================

type ViewState = 'idle' | 'scanning' | 'results' | 'comparing' | 'error';

// ==================== Props ====================

interface SimilarRulesViewProps {
  ontologyId: string;
  rules: BusinessRule[];
  vocabulary: SwrlVocabulary | null;
  onRulesChange: (rules: BusinessRule[]) => void;
  onClose: () => void;
}

// ==================== 组件 ====================

const SimilarRulesView: React.FC<SimilarRulesViewProps> = ({
  ontologyId, rules, vocabulary, onRulesChange, onClose,
}) => {
  // 扫描状态
  const [viewState, setViewState] = useState<ViewState>('idle');
  const [threshold, setThreshold] = useState(0.6);
  const [pairs, setPairs] = useState<SimilarRulePair[]>([]);
  const [errorMsg, setErrorMsg] = useState('');

  // 模型选择
  const [providers, setProviders] = useState<ModelProvider[]>([]);
  const [selectedModelKey, setSelectedModelKey] = useState<string>('');

  // 加载可用模型
  React.useEffect(() => {
    getActiveProviders().then((list) => {
      const active = (list || []).filter((p: any) => p.status?.toUpperCase?.() === 'ACTIVE' || p.status === 'active');
      setProviders(active);
      if (active.length > 0 && !selectedModelKey) {
        const key = firstChatModelKey(active);
        if (key) setSelectedModelKey(key);
      }
    }).catch(() => {});
  }, []);

  // 比对 & 合并状态
  const [comparingPair, setComparingPair] = useState<SimilarRulePair | null>(null);
  const [mergingPair, setMergingPair] = useState<SimilarRulePair | null>(null);

  // SWRL 规则数量（后端 enum 序列化为大写，做不区分大小写比较）
  const swrlCount = rules.filter(
    r => r.type?.toUpperCase() === 'SWRL' && r.swrlRule && r.swrlRule.trim()
  ).length;

  // ==================== 扫描 ====================

  const handleScan = useCallback(async () => {
    if (swrlCount < 2) {
      message.warning('当前本体至少需要 2 条 SWRL 规则才能进行相似度分析');
      return;
    }
    setViewState('scanning');
    setErrorMsg('');
    try {
      const result = await findSimilarRules(ontologyId, threshold, selectedModelKey || undefined);
      setPairs(result || []);
      setViewState('results');
      if ((result || []).length === 0) {
        message.info(`未找到相似度 ≥ ${Math.round(threshold * 100)}% 的规则对，可降低阈值重试`);
      }
    } catch (e: any) {
      const msg = e?.response?.data?.message || e?.message || '扫描失败';
      setErrorMsg(msg);
      setViewState('error');
    }
  }, [ontologyId, threshold, selectedModelKey, swrlCount]);

  // ==================== 合并完成 ====================

  const handleMerged = useCallback(async () => {
    setMergingPair(null);
    setComparingPair(null);
    message.success('规则合并成功');
    // 刷新规则列表
    try {
      const updated = await getRulesByOntology(ontologyId);
      onRulesChange(updated || []);
    } catch {}
    // 重新扫描
    setViewState('scanning');
    try {
      const result = await findSimilarRules(ontologyId, threshold, selectedModelKey || undefined);
      setPairs(result || []);
      setViewState('results');
    } catch {
      setViewState('results'); // 保持旧结果
    }
  }, [ontologyId, threshold, selectedModelKey, onRulesChange]);

  // ==================== 渲染：扫描状态 ====================

  const renderIdle = () => (
    <div style={{ textAlign: 'center', padding: '80px 0' }}>
      <SearchOutlined style={{ fontSize: 48, color: '#d9d9d9', marginBottom: 16 }} />
      <Paragraph type="secondary">
        扫描当前本体下的 {swrlCount} 条 SWRL 规则，基于结构 + LLM 语义综合判断相似度
      </Paragraph>
      <Space direction="vertical" style={{ marginTop: 16 }}>
        <Space>
          <Text>相似度阈值：</Text>
          <Select
            value={threshold}
            onChange={setThreshold}
            style={{ width: 100 }}
            options={[
              { label: '50%', value: 0.5 },
              { label: '60%', value: 0.6 },
              { label: '70%', value: 0.7 },
              { label: '80%', value: 0.8 },
              { label: '90%', value: 0.9 },
            ]}
          />
        </Space>
        <Space>
          <Text>语义模型：</Text>
          <Select
            style={{ width: 260 }}
            placeholder="选择 LLM 模型（默认系统配置）"
            value={selectedModelKey || undefined}
            onChange={setSelectedModelKey}
            allowClear
            showSearch
            optionFilterProp="label"
            options={providers.flatMap((p: any) =>
              (p.models || []).filter((m: any) => !isEmbeddingModel(m)).map((m: any) => ({
                label: `${p.name} / ${m.modelName || m.modelId}`,
                value: `${p.id}::${m.modelId}`,
              }))
            )}
          />
        </Space>
        <Button
          type="primary"
          size="large"
          icon={<SearchOutlined />}
          onClick={handleScan}
          disabled={swrlCount < 2}
        >
          开始扫描
        </Button>
        {swrlCount < 2 && (
          <Text type="secondary" style={{ fontSize: 12 }}>
            至少需要 2 条 SWRL 规则（当前 {swrlCount} 条）
          </Text>
        )}
      </Space>
    </div>
  );

  // ==================== 渲染：扫描中 ====================

  const renderScanning = () => (
    <div style={{ textAlign: 'center', padding: '80px 0' }}>
      <Spin size="large" />
      <Paragraph type="secondary" style={{ marginTop: 16 }}>
        正在分析 {swrlCount} 条 SWRL 规则...
        <Tag color="purple" style={{ marginLeft: 8 }}>含语义分析（LLM）</Tag>
      </Paragraph>
      <Text type="secondary" style={{ fontSize: 12 }}>
        阈值 {Math.round(threshold * 100)}%，结构+语义综合判断中
      </Text>
    </div>
  );

  // ==================== 渲染：结果列表 ====================

  const renderResults = () => {
    const columns = [
      {
        title: '相似度',
        dataIndex: 'similarityScore',
        key: 'score',
        width: 140,
        render: (score: number) => {
          const pct = Math.round(score * 100);
          return (
            <Progress
              percent={pct}
              size="small"
              strokeColor={pct >= 80 ? '#52c41a' : pct >= 60 ? '#faad14' : '#ff4d4f'}
              format={() => `${pct}%`}
              style={{ marginBottom: 0, width: 100 }}
            />
          );
        },
        sorter: (a: SimilarRulePair, b: SimilarRulePair) => a.similarityScore - b.similarityScore,
        defaultSortOrder: 'descend' as const,
      },
      {
        title: '规则 A',
        dataIndex: 'rule1',
        key: 'rule1',
        ellipsis: true,
        render: (r: BusinessRule) => (
          <Tooltip title={r.swrlRule}>
            <Text strong>{r.name || '未命名'}</Text>
            <br />
            <Text style={{ fontSize: 11, color: '#999' }} ellipsis>
              {r.swrlRule?.substring(0, 80) || '-'}
            </Text>
          </Tooltip>
        ),
      },
      {
        title: '规则 B',
        dataIndex: 'rule2',
        key: 'rule2',
        ellipsis: true,
        render: (r: BusinessRule) => (
          <Tooltip title={r.swrlRule}>
            <Text strong>{r.name || '未命名'}</Text>
            <br />
            <Text style={{ fontSize: 11, color: '#999' }} ellipsis>
              {r.swrlRule?.substring(0, 80) || '-'}
            </Text>
          </Tooltip>
        ),
      },
      {
        title: 'Body / Head',
        key: 'breakdown',
        width: 130,
        render: (_: any, pair: SimilarRulePair) => (
          <Space size={4}>
            <Tag color="blue" style={{ fontSize: 10 }}>B:{Math.round(pair.bodySimilarity * 100)}%</Tag>
            <Tag color="green" style={{ fontSize: 10 }}>H:{Math.round(pair.headSimilarity * 100)}%</Tag>
          </Space>
        ),
      },
      {
        title: '语义',
        key: 'semantic',
        width: 80,
        render: (_: any, pair: SimilarRulePair) => {
          if (pair.semanticScore == null) return <Tag style={{ fontSize: 10 }}>—</Tag>;
          const pct = Math.round(pair.semanticScore * 100);
          return (
            <Tooltip title={pair.semanticExplanation}>
              <Tag color={pct >= 80 ? 'green' : pct >= 60 ? 'orange' : 'red'} style={{ fontSize: 10 }}>
                {pct}%
              </Tag>
            </Tooltip>
          );
        },
      },
      {
        title: '操作',
        key: 'action',
        width: 160,
        render: (_: any, pair: SimilarRulePair) => (
          <Space size={4}>
            <Button
              size="small"
              icon={<EyeOutlined />}
              onClick={() => { setComparingPair(pair); setViewState('comparing'); }}
            >
              对比
            </Button>
            <Button
              size="small"
              type="primary"
              icon={<MergeCellsOutlined />}
              onClick={() => setMergingPair(pair)}
            >
              合并
            </Button>
          </Space>
        ),
      },
    ];

    return (
      <div>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 12 }}>
          <Space>
            <Text>
              找到 <Text strong>{pairs.length}</Text> 对相似规则
              <Tag color="purple" style={{ marginLeft: 4 }}>含语义分析</Tag>
            </Text>
            <Select
              size="small"
              value={threshold}
              onChange={(v) => { setThreshold(v); setViewState('idle'); }}
              style={{ width: 80 }}
              options={[
                { label: '50%', value: 0.5 },
                { label: '60%', value: 0.6 },
                { label: '70%', value: 0.7 },
                { label: '80%', value: 0.8 },
                { label: '90%', value: 0.9 },
              ]}
            />
            <Select
              size="small"
              style={{ width: 180 }}
              placeholder="语义模型"
              value={selectedModelKey || undefined}
              onChange={setSelectedModelKey}
              allowClear
              showSearch
              optionFilterProp="label"
              options={providers.flatMap((p: any) =>
                (p.models || []).filter((m: any) => !isEmbeddingModel(m)).map((m: any) => ({
                  label: `${p.name} / ${m.modelName || m.modelId}`,
                  value: `${p.id}::${m.modelId}`,
                }))
              )}
            />
            <Button size="small" icon={<ReloadOutlined />} onClick={handleScan}>
              重新扫描
            </Button>
          </Space>
        </div>
        <Table
          dataSource={pairs}
          columns={columns}
          rowKey={(r) => `${r.rule1.id}_${r.rule2.id}`}
          size="small"
          pagination={{ pageSize: 20, size: 'small', showTotal: (t) => `共 ${t} 对` }}
          scroll={{ y: 'calc(100vh - 340px)' }}
        />
      </div>
    );
  };

  // ==================== 渲染：比对 ====================

  const renderComparing = () => {
    if (!comparingPair) {
      setViewState('results');
      return null;
    }
    return (
      <RuleCompareView
        pair={comparingPair}
        onMerge={() => setMergingPair(comparingPair)}
        onBack={() => setViewState('results')}
      />
    );
  };

  // ==================== 错误 ====================

  const renderError = () => (
    <div style={{ padding: '40px 0' }}>
      <Alert
        type="error"
        message="扫描失败"
        description={errorMsg}
        showIcon
        action={
          <Space>
            <Button size="small" onClick={handleScan}>重试</Button>
            <Button size="small" onClick={() => setViewState('idle')}>修改阈值</Button>
          </Space>
        }
      />
    </div>
  );

  // ==================== 主渲染 ====================

  const renderBody = () => {
    switch (viewState) {
      case 'idle': return renderIdle();
      case 'scanning': return renderScanning();
      case 'results': return renderResults();
      case 'comparing': return renderComparing();
      case 'error': return renderError();
      default: return renderIdle();
    }
  };

  return (
    <div style={{ padding: 24 }}>
      {/* 顶部栏 */}
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
        <Space>
          <Button icon={<ArrowLeftOutlined />} onClick={onClose}>返回规则列表</Button>
          <Title level={4} style={{ margin: 0 }}>相似规则查找</Title>
          <Tag color="geekblue">{swrlCount} 条 SWRL 规则</Tag>
        </Space>
      </div>

      {/* 主体内容 */}
      {renderBody()}

      {/* 合并弹窗 */}
      {mergingPair && (
        <RuleMergeModal
          open={!!mergingPair}
          pair={mergingPair}
          ontologyId={ontologyId}
          onCancel={() => setMergingPair(null)}
          onMerged={handleMerged}
        />
      )}
    </div>
  );
};

export default SimilarRulesView;
