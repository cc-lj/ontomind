import { useState } from 'react';
import { Card, Typography, Space, Tag } from 'antd';
import {
  RobotOutlined,
  PlusOutlined,
  MessageOutlined,
  ArrowRightOutlined,
  CodeOutlined,
  DownOutlined,
  UpOutlined,
} from '@ant-design/icons';

const { Text, Paragraph } = Typography;

const steps = [
  { number: 1, label: '选择模型', icon: <RobotOutlined />, color: '#1677ff' },
  { number: 2, label: '新建 Notebook', icon: <PlusOutlined />, color: '#722ed1' },
  { number: 3, label: '选择AI 辅助开发-chat tag: @ontomind', icon: <MessageOutlined />, color: '#13c2c2' },
];

const personaCapabilities = [
  {
    name: '@OntoMind',
    label: 'OntoMind',
    recommended: true,
    description:
      '全能力 AI 助手 — 数据发现、编程、SQL 查询、SPARQL 知识图谱、数据分析、可视化，一站式搞定。自动查询平台数据目录 Schema，智能判断用户意图。',
    tags: ['数据发现', '编程', 'SQL', 'SPARQL', '数据分析', '可视化', '知识图谱'],
  },
  {
    name: '@Jupyternaut',
    label: 'Jupyternaut',
    description: 'Jupyter AI 内置通用编程助手，擅长 Python 代码生成、调试、Notebook 操作。⚠️ 无法访问平台数据目录，如需查询平台数据源/表/本体请使用 @OntoMind。',
    tags: ['Python', '编程', '调试'],
  },
];

const NotebookWizard: React.FC = () => {
  const [expanded, setExpanded] = useState(false);

  return (
    <Card
      size="small"
      styles={{ body: { padding: '12px 20px' } }}
      style={{ marginBottom: 16 }}
    >
      {/* 顶部：标题靠左 + 流程步骤居中 */}
      <div
        style={{
          display: 'flex',
          alignItems: 'center',
          position: 'relative',
          minHeight: 32,
        }}
      >
        {/* 标题：靠左显示 */}
        <Space size={6} style={{ flexShrink: 0 }}>
          <CodeOutlined style={{ color: '#1677ff', fontSize: 16 }} />
          <Text strong style={{ fontSize: 14 }}>使用向导</Text>
        </Space>

        {/* 步骤：绝对定位居中显示 */}
        <div
          style={{
            position: 'absolute',
            left: '50%',
            transform: 'translateX(-50%)',
          }}
        >
          <Space size={4} style={{ whiteSpace: 'nowrap', flexWrap: 'nowrap' }}>
            {steps.map((step, idx) => (
              <Space key={step.number} size={4}>
                <Tag
                  color={step.color}
                  style={{
                    margin: 0,
                    borderRadius: 10,
                    padding: '0 10px',
                    lineHeight: '22px',
                    fontSize: 12,
                    cursor: step.number === 3 ? 'pointer' : 'default',
                    transition: 'all 0.2s',
                    ...(step.number === 3 && expanded ? { boxShadow: `0 0 0 2px ${step.color}40` } : {}),
                  }}
                  onClick={step.number === 3 ? () => setExpanded(!expanded) : undefined}
                >
                  {step.icon} {step.number}. {step.label}
                  {step.number === 3 && (
                    <span style={{ marginLeft: 4, fontSize: 10 }}>
                      {expanded ? <UpOutlined /> : <DownOutlined />}
                    </span>
                  )}
                </Tag>
                {idx < steps.length - 1 && (
                  <ArrowRightOutlined style={{ color: '#bbb', fontSize: 12 }} />
                )}
              </Space>
            ))}
          </Space>
        </div>
      </div>

      {/* 展开详情：@ 能力说明 */}
      <div
        style={{
          maxHeight: expanded ? 400 : 0,
          opacity: expanded ? 1 : 0,
          overflow: 'hidden',
          transition: 'max-height 0.35s ease, opacity 0.25s ease, margin-top 0.3s ease',
          marginTop: expanded ? 16 : 0,
        }}
      >
        <div
          style={{
            borderTop: '1px solid #f0f0f0',
            paddingTop: 12,
          }}
        >
          <Paragraph type="secondary" style={{ marginBottom: 12, fontSize: 13 }}>
            在 JupyterLab Chat 面板中输入 <Text code>@</Text> 即可选择以下 AI 助手：
          </Paragraph>
          <div style={{ display: 'flex', gap: 12, flexWrap: 'wrap' }}>
            {personaCapabilities.map((p) => (
              <div
                key={p.name}
                style={{
                  flex: '1 1 220px',
                  minWidth: 200,
                  maxWidth: 320,
                  background: p.recommended ? '#f6ffed' : '#fafafa',
                  border: p.recommended ? '1px solid #b7eb8f' : '1px solid #f0f0f0',
                  borderRadius: 8,
                  padding: '10px 12px',
                }}
              >
                <div style={{ marginBottom: 6, display: 'flex', alignItems: 'center', gap: 6 }}>
                  <Text code strong style={{ fontSize: 13 }}>
                    {p.name}
                  </Text>
                  {p.recommended && (
                    <Tag color="red" style={{ margin: 0, fontSize: 10, lineHeight: '16px' }}>
                      推荐
                    </Tag>
                  )}
                </div>
                <Paragraph
                  type="secondary"
                  style={{ marginBottom: 8, fontSize: 12, lineHeight: '18px' }}
                  ellipsis={{ rows: 2 }}
                >
                  {p.description}
                </Paragraph>
                <Space size={4} wrap>
                  {p.tags.map((t) => (
                    <Tag
                      key={t}
                      style={{
                        margin: 0,
                        fontSize: 11,
                        lineHeight: '18px',
                        padding: '0 6px',
                        borderRadius: 4,
                      }}
                    >
                      {t}
                    </Tag>
                  ))}
                </Space>
              </div>
            ))}
          </div>
        </div>
      </div>
    </Card>
  );
};

export default NotebookWizard;
