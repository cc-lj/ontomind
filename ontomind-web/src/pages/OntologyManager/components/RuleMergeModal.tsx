/**
 * RuleMergeModal — 规则合并编辑器
 *
 * 弹窗中展示两条源规则摘要，预填合并后的 SWRL 表达式（两规则 atom 的并集去重），
 * 用户可编辑后确认合并。
 */
import React, { useState, useMemo } from 'react';
import {
  Modal, Input, Card, Space, Tag, Typography, Row, Col, Divider, message,
} from 'antd';
import type { SimilarRulePair } from '@/types';
import { mergeRules } from '@/api/rule';
import { syncRulesToTtl } from '@/api/rule';

const { Text, Title } = Typography;
const { TextArea } = Input;

// ==================== 辅助函数 ====================

/** 将解析后的 atom Map 序列化为 SWRL 表面语法 */
function atomToSwrlString(atom: Record<string, any>): string {
  const type = atom.type as string;
  switch (type) {
    case 'CLASS':
      return `${atom.className || '?'}(?${atom.variable1 || 'x'})`;
    case 'OBJECT_PROPERTY':
      return `${atom.propertyName || '?'}(?${atom.variable1 || 'x'}, ?${atom.variable2 || 'y'})`;
    case 'DATA_PROPERTY': {
      const v2 = atom.variable2 ?? '?';
      const val = atom.variable2Type === 'LITERAL' ? `"${v2}"` : `?${v2}`;
      return `${atom.propertyName || '?'}(?${atom.variable1 || 'x'}, ${val})`;
    }
    case 'BUILTIN': {
      const args = (atom.args || []).map((a: any) =>
        a.type === 'VARIABLE' ? `?${a.value}` : a.value
      ).join(', ');
      return `${atom.builtinName || '?'}(${args})`;
    }
    case 'SAME_AS':
      return `SameAs(?${atom.variable1 || 'x'}, ?${atom.variable2 || 'y'})`;
    case 'DIFFERENT_FROM':
      return `DifferentFrom(?${atom.variable1 || 'x'}, ?${atom.variable2 || 'y'})`;
    default:
      return `${type}(...)`;
  }
}

/** 生成 atom 的去重签名 */
function atomSignature(atom: Record<string, any>): string {
  const type = atom.type as string;
  switch (type) {
    case 'CLASS':
      return `C|${atom.className || ''}`;
    case 'OBJECT_PROPERTY':
      return `OP|${atom.propertyName || ''}`;
    case 'DATA_PROPERTY':
      return `DP|${atom.propertyName || ''}|${atom.variable2 || ''}`;
    case 'BUILTIN':
      return `B|${atom.builtinName || ''}`;
    case 'SAME_AS':
      return 'SA';
    case 'DIFFERENT_FROM':
      return 'DF';
    default:
      return `UNK|${JSON.stringify(atom)}`;
  }
}

/** 合并并去重 atom 列表 */
function mergeAtomLists(
  listA: Record<string, any>[],
  listB: Record<string, any>[],
): Record<string, any>[] {
  const seen = new Set<string>();
  const result: Record<string, any>[] = [];
  for (const atom of [...(listA || []), ...(listB || [])]) {
    const sig = atomSignature(atom);
    if (!seen.has(sig)) {
      seen.add(sig);
      result.push(atom);
    }
  }
  return result;
}

/** 构建合并后的 SWRL 表达式 */
function buildMergedSwrl(pair: SimilarRulePair): string {
  const bodyAtoms = mergeAtomLists(
    pair.rule1ParsedBody || [],
    pair.rule2ParsedBody || [],
  );
  const headAtoms = mergeAtomLists(
    pair.rule1ParsedHead || [],
    pair.rule2ParsedHead || [],
  );

  const bodyStr = bodyAtoms.map(atomToSwrlString).join(' ^ ');
  const headStr = headAtoms.map(atomToSwrlString).join(' ^ ');

  if (!bodyStr && !headStr) return '';
  if (!bodyStr) return `-> ${headStr}`;
  if (!headStr) return `${bodyStr} ->`;
  return `${bodyStr} -> ${headStr}`;
}

// ==================== 组件 Props ====================

interface RuleMergeModalProps {
  open: boolean;
  pair: SimilarRulePair;
  ontologyId: string;
  onCancel: () => void;
  onMerged: () => void;
}

// ==================== 组件 ====================

const RuleMergeModal: React.FC<RuleMergeModalProps> = ({
  open, pair, ontologyId, onCancel, onMerged,
}) => {
  const { rule1, rule2, similarityScore } = pair;

  // 预填值
  const defaultName = `${rule1.name} + ${rule2.name} (合并)`;
  const defaultSwrl = useMemo(() => buildMergedSwrl(pair), [pair]);
  const defaultDesc = `由 "${rule1.name}" 和 "${rule2.name}" 合并而来（相似度 ${Math.round(similarityScore * 100)}%）`;

  const [mergedName, setMergedName] = useState(defaultName);
  const [mergedSwrl, setMergedSwrl] = useState(defaultSwrl);
  const [mergedDesc, setMergedDesc] = useState(defaultDesc);
  const [merging, setMerging] = useState(false);

  // 重置表单当 modal 打开新 pair 时
  React.useEffect(() => {
    setMergedName(defaultName);
    setMergedSwrl(defaultSwrl);
    setMergedDesc(defaultDesc);
  }, [pair, defaultName, defaultSwrl, defaultDesc]);

  const handleMerge = async () => {
    if (!mergedSwrl.trim()) {
      message.warning('请填写合并后的 SWRL 表达式');
      return;
    }
    setMerging(true);
    try {
      await mergeRules({
        ruleId1: rule1.id,
        ruleId2: rule2.id,
        mergedRule: {
          ontologyId,
          name: mergedName || defaultName,
          description: mergedDesc,
          type: 'swrl',
          priority: 'medium',
          conditionJson: rule1.conditionJson || '{}',
          actionJson: rule1.actionJson || '{}',
          swrlRule: mergedSwrl.trim(),
          source: '合并',
          confidence: Math.max(rule1.confidence || 1, rule2.confidence || 1),
        },
      });
      // 同步 TTL
      try { await syncRulesToTtl(ontologyId); } catch {}
      message.success('规则合并成功，原规则已归档为"已弃用"');
      onMerged();
    } catch (e: any) {
      // axios 拦截器已显示错误
      if (!e?.response) {
        message.error(e?.message || '合并失败');
      }
    } finally {
      setMerging(false);
    }
  };

  const scorePercent = Math.round(similarityScore * 100);

  return (
    <Modal
      title={
        <Space>
          <Tag color="purple">合并规则</Tag>
          <Text>相似度 {scorePercent}%</Text>
        </Space>
      }
      open={open}
      onCancel={onCancel}
      onOk={handleMerge}
      confirmLoading={merging}
      okText="确认合并"
      cancelText="取消"
      width={800}
      destroyOnClose
    >
      {/* 源规则摘要 */}
      <Row gutter={16} style={{ marginBottom: 16 }}>
        <Col span={12}>
          <Card size="small" title={<Text strong style={{ fontSize: 13 }}>规则 A: {rule1.name}</Text>}
            style={{ background: '#fafafa' }}>
            <div style={{
              fontFamily: 'monospace', fontSize: 11, wordBreak: 'break-all',
              maxHeight: 100, overflow: 'auto', whiteSpace: 'pre-wrap',
            }}>
              {rule1.swrlRule || '(空)'}
            </div>
            <div style={{ marginTop: 6 }}>
              <Tag color={rule1.type?.toUpperCase() === 'SWRL' ? 'geekblue' : 'default'} style={{ fontSize: 10 }}>
                {rule1.type?.toUpperCase()}
              </Tag>
              <Tag color={rule1.status === 'active' ? 'green' : 'default'} style={{ fontSize: 10 }}>
                {rule1.status?.toUpperCase()}
              </Tag>
            </div>
          </Card>
        </Col>
        <Col span={12}>
          <Card size="small" title={<Text strong style={{ fontSize: 13 }}>规则 B: {rule2.name}</Text>}
            style={{ background: '#fafafa' }}>
            <div style={{
              fontFamily: 'monospace', fontSize: 11, wordBreak: 'break-all',
              maxHeight: 100, overflow: 'auto', whiteSpace: 'pre-wrap',
            }}>
              {rule2.swrlRule || '(空)'}
            </div>
            <div style={{ marginTop: 6 }}>
              <Tag color={rule2.type?.toUpperCase() === 'SWRL' ? 'geekblue' : 'default'} style={{ fontSize: 10 }}>
                {rule2.type?.toUpperCase()}
              </Tag>
              <Tag color={rule2.status === 'active' ? 'green' : 'default'} style={{ fontSize: 10 }}>
                {rule2.status?.toUpperCase()}
              </Tag>
            </div>
          </Card>
        </Col>
      </Row>

      <Divider style={{ margin: '12px 0' }} />

      {/* 合并后规则名称 */}
      <div style={{ marginBottom: 12 }}>
        <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 4 }}>合并后规则名称</Text>
        <Input
          value={mergedName}
          onChange={(e) => setMergedName(e.target.value)}
          placeholder="合并后的规则名称"
          style={{ fontWeight: 500 }}
        />
      </div>

      {/* 合并后 SWRL 表达式 */}
      <div style={{ marginBottom: 12 }}>
        <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 4 }}>
          合并后 SWRL 表达式（两规则 atom 并集去重，可手动编辑）
        </Text>
        <TextArea
          rows={6}
          value={mergedSwrl}
          onChange={(e) => setMergedSwrl(e.target.value)}
          placeholder="SWRL 表达式..."
          style={{ fontFamily: 'monospace', fontSize: 13 }}
        />
      </div>

      {/* 合并后描述 */}
      <div>
        <Text type="secondary" style={{ fontSize: 12, display: 'block', marginBottom: 4 }}>合并说明</Text>
        <TextArea
          rows={2}
          value={mergedDesc}
          onChange={(e) => setMergedDesc(e.target.value)}
          placeholder="合并说明..."
        />
      </div>
    </Modal>
  );
};

export default RuleMergeModal;
