/**
 * RuleCompareView — 两条规则的左右结构比对
 *
 * 将两条 SWRL 规则的 atom 逐项并排展示，颜色编码：
 *   - 绿色 = 共同 atom
 *   - 红色 = 仅此规则有
 *   - 灰色 = 占位（对方规则 atom 更多时补齐空行）
 */
import React from 'react';
import { Typography, Tag, Progress, Space, Button, Card, Divider, Alert } from 'antd';
import {
  MergeCellsOutlined, ArrowLeftOutlined,
} from '@ant-design/icons';
import type { SimilarRulePair } from '@/types';

const { Title, Text } = Typography;

// ==================== 常量 ====================

const ATOM_TYPE_COLOR: Record<string, string> = {
  CLASS: 'blue',
  OBJECT_PROPERTY: 'green',
  DATA_PROPERTY: 'orange',
  BUILTIN: 'purple',
  SAME_AS: 'cyan',
  DIFFERENT_FROM: 'red',
};

// ==================== 辅助函数 ====================

/** 将解析后的 atom Map 序列化为 SWRL 表面语法字符串 */
function atomToDisplayString(atom: Record<string, any>): string {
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

/** 获取 atom 的规范化签名（用于匹配） */
function atomToSignature(atom: Record<string, any>): string {
  const type = atom.type as string;
  switch (type) {
    case 'CLASS':
      return `C|${atom.className || '?'}`;
    case 'OBJECT_PROPERTY':
      return `OP|${atom.propertyName || '?'}`;
    case 'DATA_PROPERTY':
      return `DP|${atom.propertyName || '?'}`;
    case 'BUILTIN':
      return `B|${atom.builtinName || '?'}`;
    case 'SAME_AS':
      return 'SA';
    case 'DIFFERENT_FROM':
      return 'DF';
    default:
      return `UNK|${type}`;
  }
}

// ==================== 组件 Props ====================

interface RuleCompareViewProps {
  pair: SimilarRulePair;
  onMerge: () => void;
  onBack: () => void;
}

// ==================== 组件 ====================

const RuleCompareView: React.FC<RuleCompareViewProps> = ({ pair, onMerge, onBack }) => {
  const {
    rule1, rule2,
    similarityScore, headSimilarity, bodySimilarity,
    rule1ParsedBody, rule1ParsedHead,
    rule2ParsedBody, rule2ParsedHead,
    commonAtoms,
  } = pair;

  // 构建 common atom 签名集合用于快速查找
  const commonSigSet = new Set(commonAtoms || []);

  /**
   * 判断某个 atom 是否属于 "共同" 集合。
   * 由于 commonAtoms 中的签名是规范化后的，而前端 atom 是原始解析的，
   * 这里用宽松匹配：atom type + 主要字段 的子串匹配。
   */
  const isCommonAtom = (atom: Record<string, any>): boolean => {
    const sig = atomToSignature(atom);
    // 检查是否有 common 签名以该 sig 为前缀（因为规范化签名更详细）
    for (const cs of commonSigSet) {
      if (cs.startsWith(sig)) return true;
    }
    return false;
  };

  /** 渲染单列 atom 列表 */
  const renderAtomList = (
    atoms: Record<string, any>[],
    side: 'left' | 'right',
    otherAtoms: Record<string, any>[],
  ) => {
    const maxLen = Math.max(atoms.length, otherAtoms.length);
    const rows: React.ReactNode[] = [];

    for (let i = 0; i < maxLen; i++) {
      const atom = atoms[i];
      const otherAtom = otherAtoms[i];
      // 判断对齐状态
      const isCommon = atom ? isCommonAtom(atom) : false;
      const isEmpty = !atom;

      const bgColor = isEmpty ? '#fafafa' : isCommon ? '#f6ffed' : '#fff2f0';
      const borderColor = isEmpty ? '#d9d9d9' : isCommon ? '#b7eb8f' : '#ffa39e';

      rows.push(
        <div
          key={`${side}-${i}`}
          style={{
            padding: '6px 10px',
            marginBottom: 4,
            background: bgColor,
            borderLeft: `3px solid ${borderColor}`,
            borderRadius: 4,
            minHeight: 36,
            display: 'flex',
            alignItems: 'center',
            gap: 8,
            opacity: isEmpty ? 0.4 : 1,
          }}
        >
          {atom ? (
            <>
              <Tag color={ATOM_TYPE_COLOR[atom.type] || 'default'} style={{ fontSize: 11, flexShrink: 0 }}>
                {atom.type?.replace(/_/g, ' ')}
              </Tag>
              <Text
                style={{
                  fontFamily: 'monospace',
                  fontSize: 12,
                  wordBreak: 'break-all',
                  color: isCommon ? '#389e0d' : '#cf1322',
                }}
              >
                {atomToDisplayString(atom)}
              </Text>
            </>
          ) : (
            <Text type="secondary" style={{ fontSize: 12, fontStyle: 'italic' }}>—</Text>
          )}
        </div>
      );
    }

    return rows;
  };

  // 统计信息
  const bodyOnly1 = rule1ParsedBody?.filter(a => !isCommonAtom(a)).length || 0;
  const bodyOnly2 = rule2ParsedBody?.filter(a => !isCommonAtom(a)).length || 0;
  const headOnly1 = rule1ParsedHead?.filter(a => !isCommonAtom(a)).length || 0;
  const headOnly2 = rule2ParsedHead?.filter(a => !isCommonAtom(a)).length || 0;

  const scorePercent = Math.round(similarityScore * 100);

  return (
    <div style={{ padding: 16 }}>
      {/* 顶部：操作栏 */}
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
        <Button icon={<ArrowLeftOutlined />} onClick={onBack}>返回列表</Button>
        <Title level={4} style={{ margin: 0 }}>规则对比</Title>
        <Button type="primary" icon={<MergeCellsOutlined />} onClick={onMerge}>合并规则</Button>
      </div>

      {/* 相似度摘要 */}
      <Card size="small" style={{ marginBottom: 16 }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 24, flexWrap: 'wrap' }}>
          <div style={{ flex: '1 1 200px', minWidth: 200 }}>
            <Text type="secondary" style={{ fontSize: 12 }}>综合相似度</Text>
            <Progress
              percent={scorePercent}
              size="small"
              strokeColor={scorePercent >= 80 ? '#52c41a' : scorePercent >= 60 ? '#faad14' : '#ff4d4f'}
              style={{ marginBottom: 0 }}
            />
          </div>
          <div style={{ textAlign: 'center' }}>
            <Text type="secondary" style={{ fontSize: 12, display: 'block' }}>Head (结论) 相似度</Text>
            <Text strong style={{ fontSize: 18, color: '#1677ff' }}>{Math.round(headSimilarity * 100)}%</Text>
          </div>
          <div style={{ textAlign: 'center' }}>
            <Text type="secondary" style={{ fontSize: 12, display: 'block' }}>Body (条件) 相似度</Text>
            <Text strong style={{ fontSize: 18, color: '#1677ff' }}>{Math.round(bodySimilarity * 100)}%</Text>
          </div>
          {pair.semanticScore != null && (
            <div style={{ textAlign: 'center' }}>
              <Text type="secondary" style={{ fontSize: 12, display: 'block' }}>语义相似度 (LLM)</Text>
              <Text strong style={{ fontSize: 18, color: '#722ed1' }}>{Math.round(pair.semanticScore * 100)}%</Text>
            </div>
          )}
          <div style={{ textAlign: 'center' }}>
            <Text type="secondary" style={{ fontSize: 12, display: 'block' }}>差异统计</Text>
            <Space size={4}>
              <Text style={{ fontSize: 13, color: '#cf1322' }}>A独有: {bodyOnly1 + headOnly1}</Text>
              <Divider type="vertical" />
              <Text style={{ fontSize: 13, color: '#cf1322' }}>B独有: {bodyOnly2 + headOnly2}</Text>
            </Space>
          </div>
        </div>
        {/* 语义解释 */}
        {pair.semanticExplanation && (
          <Alert
            type="info"
            message="语义分析"
            description={pair.semanticExplanation}
            style={{ marginTop: 12 }}
            showIcon
          />
        )}
      </Card>

      {/* 左右分栏对比 */}
      <div style={{ display: 'flex', gap: 16 }}>
        {/* 左侧：规则 A */}
        <div style={{ flex: 1, minWidth: 0 }}>
          <Card
            size="small"
            title={
              <Space>
                <Tag color="blue">规则 A</Tag>
                <Text strong ellipsis style={{ maxWidth: 200 }}>{rule1.name}</Text>
              </Space>
            }
            extra={<Text type="secondary" style={{ fontSize: 11 }}>{rule1.type?.toUpperCase()}</Text>}
            style={{ height: '100%' }}
          >
            {/* SWRL 原文 */}
            <div style={{ marginBottom: 12 }}>
              <Text type="secondary" style={{ fontSize: 11, display: 'block', marginBottom: 4 }}>SWRL 表达式</Text>
              <div style={{
                background: '#f5f5f5', padding: 8, borderRadius: 4,
                fontFamily: 'monospace', fontSize: 11, wordBreak: 'break-all',
                maxHeight: 80, overflow: 'auto',
              }}>
                {rule1.swrlRule || '(空)'}
              </div>
            </div>

            {/* Body Atoms */}
            <div style={{ marginBottom: 12 }}>
              <Text type="secondary" style={{ fontSize: 11, display: 'block', marginBottom: 6 }}>
                IF (Body) — {rule1ParsedBody?.length || 0} atoms
              </Text>
              {renderAtomList(rule1ParsedBody || [], 'left', rule2ParsedBody || [])}
            </div>

            {/* Head Atoms */}
            <div>
              <Text type="secondary" style={{ fontSize: 11, display: 'block', marginBottom: 6 }}>
                THEN (Head) — {rule1ParsedHead?.length || 0} atoms
              </Text>
              {renderAtomList(rule1ParsedHead || [], 'left', rule2ParsedHead || [])}
            </div>
          </Card>
        </div>

        {/* 中间分隔 */}
        <div style={{ display: 'flex', alignItems: 'center' }}>
          <div style={{
            width: 2, height: 60, background: '#d9d9d9', borderRadius: 1,
          }} />
        </div>

        {/* 右侧：规则 B */}
        <div style={{ flex: 1, minWidth: 0 }}>
          <Card
            size="small"
            title={
              <Space>
                <Tag color="orange">规则 B</Tag>
                <Text strong ellipsis style={{ maxWidth: 200 }}>{rule2.name}</Text>
              </Space>
            }
            extra={<Text type="secondary" style={{ fontSize: 11 }}>{rule2.type?.toUpperCase()}</Text>}
            style={{ height: '100%' }}
          >
            {/* SWRL 原文 */}
            <div style={{ marginBottom: 12 }}>
              <Text type="secondary" style={{ fontSize: 11, display: 'block', marginBottom: 4 }}>SWRL 表达式</Text>
              <div style={{
                background: '#f5f5f5', padding: 8, borderRadius: 4,
                fontFamily: 'monospace', fontSize: 11, wordBreak: 'break-all',
                maxHeight: 80, overflow: 'auto',
              }}>
                {rule2.swrlRule || '(空)'}
              </div>
            </div>

            {/* Body Atoms */}
            <div style={{ marginBottom: 12 }}>
              <Text type="secondary" style={{ fontSize: 11, display: 'block', marginBottom: 6 }}>
                IF (Body) — {rule2ParsedBody?.length || 0} atoms
              </Text>
              {renderAtomList(rule2ParsedBody || [], 'right', rule1ParsedBody || [])}
            </div>

            {/* Head Atoms */}
            <div>
              <Text type="secondary" style={{ fontSize: 11, display: 'block', marginBottom: 6 }}>
                THEN (Head) — {rule2ParsedHead?.length || 0} atoms
              </Text>
              {renderAtomList(rule2ParsedHead || [], 'right', rule1ParsedHead || [])}
            </div>
          </Card>
        </div>
      </div>
    </div>
  );
};

export default RuleCompareView;
