import React from 'react';
import {
  Card, Tag, Space, Typography, Button, Empty, Spin, List, Tooltip,
} from 'antd';
import {
  AlertOutlined, BugOutlined, WarningOutlined, InfoCircleOutlined,
  ThunderboltOutlined, CheckCircleOutlined, ToolOutlined,
} from '@ant-design/icons';
import type { MappingIssue, MappingIssueRef, MappingAnalysisReport } from '@/api/instantiation';

const { Text, Title, Paragraph } = Typography;

interface Step2MappingInsightProps {
  report: MappingAnalysisReport | null;
  loading: boolean;
  onAnalyze: () => void;
  onLocate: (ref: MappingIssueRef) => void;
  onAutoFix: () => void;
  autoFixing?: boolean;
}

const SEVERITY_ORDER: Record<MappingIssue['severity'], number> = {
  error: 0,
  warning: 1,
  info: 2,
};

const SEVERITY_META: Record<MappingIssue['severity'], { color: string; icon: React.ReactNode; label: string }> = {
  error: { color: 'red', icon: <BugOutlined />, label: '错误' },
  warning: { color: 'orange', icon: <WarningOutlined />, label: '警告' },
  info: { color: 'blue', icon: <InfoCircleOutlined />, label: '提示' },
};

/** 映射清理原因 → 展示文案 */
const FILTER_REASON_LABEL: Record<string, string> = {
  'swrl-derived': 'SWRL 推导结果',
  'invented-property': '本体未声明',
  'class-ownership': '类归属修正',
  'class-ownership-ambiguous': '类归属不明确',
  duplicate: '重复映射',
  'no-target-table': '目标表不存在',
  'no-target-column': '目标列不存在',
};

const filterReasonLabel = (reason?: string) => FILTER_REASON_LABEL[reason || ''] || reason || '其他';

const Step2MappingInsight: React.FC<Step2MappingInsightProps> = ({ report, loading, onAnalyze, onLocate, onAutoFix, autoFixing }) => {
  const sorted = report?.issues
    ? [...report.issues].sort((a, b) => SEVERITY_ORDER[a.severity] - SEVERITY_ORDER[b.severity])
    : [];
  // 是否存在可自动修复的对象属性 join 配对问题（值域不匹配 / 多对多 N:N）
  const hasFixable = !!report?.issues.some((i) =>
    i.code === 'JOIN_VALUE_DOMAIN_ZERO' || i.code === 'JOIN_VALUE_DOMAIN_LOW' || i.code === 'JOIN_NN_UNSAFE' || i.code === 'JOIN_COLUMN_COUNT_MISMATCH');

  // 生成/自动修复阶段的清理汇总（不在 issues 里，单独展示）
  const filterSummary = report?.filterSummary;
  const filterRemoved = filterSummary?.counts?.removed ?? filterSummary?.removed?.length ?? 0;
  const filterCorrected = filterSummary?.counts?.corrected ?? filterSummary?.corrected?.length ?? 0;
  const hasFilter = filterRemoved + filterCorrected > 0;
  const filterItems = [...(filterSummary?.removed || []), ...(filterSummary?.corrected || [])];

  return (
    <Card
      title={
        <Space>
          <AlertOutlined />
          <span>映射洞察分析报告</span>
        </Space>
      }
      size="small"
      style={{ marginBottom: 16 }}
      extra={
        <Space>
          <Button
            size="small"
            type="primary"
            icon={<ToolOutlined />}
            loading={autoFixing}
            disabled={!report || !hasFixable}
            onClick={onAutoFix}
          >
            自动修复 join 配对
          </Button>
          <Button
            size="small"
            type="primary"
            ghost
            icon={<ThunderboltOutlined />}
            loading={loading}
            onClick={onAnalyze}
          >
            {report ? '重新分析' : '分析映射'}
          </Button>
        </Space>
      }
    >
      {loading ? (
        <div style={{ textAlign: 'center', padding: 32 }}>
          <Spin tip="正在分析映射…">
            <div style={{ height: 40 }} />
          </Spin>
        </div>
      ) : !report ? (
        <Empty
          image={Empty.PRESENTED_IMAGE_SIMPLE}
          description="点击「分析映射」对当前映射做体检，定位类IRI缺失、多对多(N:N)笛卡尔积等异常"
        />
      ) : sorted.length === 0 && !hasFilter ? (
        <div style={{ textAlign: 'center', padding: 24 }}>
          <CheckCircleOutlined style={{ fontSize: 40, color: '#52c41a' }} />
          <Paragraph type="secondary" style={{ marginTop: 12, marginBottom: 0 }}>
            未发现明显异常，映射结构完整。
          </Paragraph>
        </div>
      ) : (
        <>
          {/* 汇总 */}
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 12, marginBottom: 16 }}>
            <Tag color={report.summary.errorCount > 0 ? 'red' : 'green'} icon={<BugOutlined />}>
              错误 {report.summary.errorCount}
            </Tag>
            <Tag color={report.summary.warningCount > 0 ? 'orange' : 'default'} icon={<WarningOutlined />}>
              警告 {report.summary.warningCount}
            </Tag>
            <Tag color="blue" icon={<InfoCircleOutlined />}>
              提示 {report.summary.infoCount}
            </Tag>
            <Tag>数据属性 {report.summary.dataPropertyCount}</Tag>
            <Tag>对象属性 {report.summary.objectPropertyCount}</Tag>
          </div>

          {hasFilter && (
            <div style={{ marginBottom: 16, padding: '8px 12px', background: '#fafafa', borderRadius: 6 }}>
              <Space wrap style={{ marginBottom: 6 }}>
                <Text strong>AI 映射清理汇总</Text>
                <Tag color="purple">剔除 {filterRemoved} 条</Tag>
                <Tag color="geekblue">修正 {filterCorrected} 条</Tag>
                {Object.entries(filterSummary?.byReason || {}).map(([reason, cnt]) => (
                  <Tag key={reason}>{filterReasonLabel(reason)} {cnt}</Tag>
                ))}
              </Space>
              {filterItems.length > 0 && (
                <div style={{ maxHeight: 160, overflow: 'auto' }}>
                  <List
                    size="small"
                    dataSource={filterItems.slice(0, 40)}
                    locale={{ emptyText: null }}
                    renderItem={(item) => (
                      <List.Item style={{ padding: '2px 0', border: 'none' }}>
                        <Text type="secondary" style={{ fontSize: 12 }}>
                          [{filterReasonLabel(item.reason)}] {item.className || '-'} ·{' '}
                          {item.propertyLabel || item.propertyIri || '-'} · {item.tableName || '-'}
                          {item.column ? `.${item.column}` : ''}
                          {(item.from || item.to) ? `（${item.from || '-'} → ${item.to || '-'}）` : ''}
                          {item.detail ? ` — ${item.detail}` : ''}
                        </Text>
                      </List.Item>
                    )}
                  />
                  {filterItems.length > 40 && (
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      仅展示前 40 条，共 {filterItems.length} 条
                    </Text>
                  )}
                </div>
              )}
            </div>
          )}

          {sorted.length > 0 && (
          <List
            dataSource={sorted}
            locale={{ emptyText: <Empty description="无异常" /> }}
            renderItem={(issue) => {
              const meta = SEVERITY_META[issue.severity];
              return (
                <List.Item style={{ padding: '8px 0' }}>
                  <div style={{ width: '100%', borderLeft: `3px solid ${meta.color}`, paddingLeft: 12 }}>
                    <Space align="start" style={{ width: '100%' }}>
                      <Tag color={meta.color} icon={meta.icon}>{meta.label}</Tag>
                      <Title level={5} style={{ margin: 0 }}>{issue.title}</Title>
                    </Space>
                    <Paragraph type="secondary" style={{ margin: '6px 0 4px' }}>
                      {issue.detail}
                    </Paragraph>
                    {issue.suggestion && (
                      <Paragraph style={{ margin: '0 0 4px' }}>
                        <Text strong>建议：</Text>
                        <Text>{issue.suggestion}</Text>
                      </Paragraph>
                    )}
                    {issue.items.length > 0 && (
                      <div style={{ marginTop: 6 }}>
                        <Text type="secondary" style={{ fontSize: 12 }}>
                          涉及 {issue.items.length} 处（点击标签定位）：
                        </Text>
                        <div style={{ marginTop: 4, display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                          {issue.items.map((it, idx) => {
                            const ref = issue.refs?.[idx];
                            // 后端对无定位目标的问题会在 refs 中保留 null 占位，需判空
                            const hasRef = !!(ref && ref.table);
                            return (
                              <Tooltip key={idx} title={hasRef ? (ref!.table === 'data_join_key' ? '点击定位到跨表关联键卡片' : '点击定位到该行') : it}>
                                <Tag
                                  key={idx}
                                  color={hasRef ? meta.color : undefined}
                                  onClick={hasRef ? () => onLocate(ref!) : undefined}
                                  style={{
                                    maxWidth: 320,
                                    overflow: 'hidden',
                                    textOverflow: 'ellipsis',
                                    whiteSpace: 'nowrap',
                                    cursor: hasRef ? 'pointer' : 'default',
                                  }}
                                >
                                  {it}
                                </Tag>
                              </Tooltip>
                            );
                          })}
                        </div>
                      </div>
                    )}
                  </div>
                </List.Item>
              );
            }}
          />
          )}
        </>
      )}
    </Card>
  );
};

export default Step2MappingInsight;
