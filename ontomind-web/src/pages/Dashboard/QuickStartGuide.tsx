import { useNavigate } from 'react-router-dom';
import { Card, Button, Tag, Typography, Alert } from 'antd';
import {
  DatabaseOutlined,
  ApartmentOutlined,
  ThunderboltOutlined,
  BulbOutlined,
  ArrowRightOutlined,
  PlusOutlined,
  CloudUploadOutlined,
  RobotOutlined,
  ImportOutlined,
  RocketOutlined,
  SearchOutlined,
  FileSearchOutlined,
  PartitionOutlined,
  RightOutlined,
  FolderOutlined,
  CodeOutlined,
  LinkOutlined,
  ToolOutlined,
} from '@ant-design/icons';

const { Text, Title } = Typography;

interface StepAction {
  label: string;
  icon: React.ReactNode;
  path: string;
  primary?: boolean;
}

interface StepConfig {
  number: number;
  title: string;
  subtitle: string;
  icon: React.ReactNode;
  color: string;
  gradient: string;
  description: string;
  highlight: string;
  actions: StepAction[];
  optional?: boolean;
}

const steps: StepConfig[] = [
  {
    number: 1,
    title: '数据集成',
    subtitle: '第一步',
    icon: <DatabaseOutlined />,
    color: '#1677ff',
    gradient: 'linear-gradient(135deg, #1677ff 0%, #4096ff 100%)',
    description: '连接数据源、上传文档，将数据统一接入平台',
    highlight: '接入数据，夯实基础',
    actions: [
      { label: '添加数据源', icon: <PlusOutlined />, path: '/datasource', primary: true },
      { label: '上传文件', icon: <CloudUploadOutlined />, path: '/unstructured-data' },
    ],
  },
  {
    number: 2,
    title: '多模数据处理',
    subtitle: '第二步',
    icon: <FolderOutlined />,
    color: '#389e0d',
    gradient: 'linear-gradient(135deg, #389e0d 0%, #52c41a 100%)',
    description: '元数据统一管理、智能分析、批量计算',
    highlight: '多模数据，统一处理',
    actions: [
      { label: '元数据管理', icon: <FolderOutlined />, path: '/mdp/catalog', primary: true },
      { label: 'Notebook AI', icon: <CodeOutlined />, path: '/mdp/notebook' },
    ],
  },
  {
    number: 3,
    title: '本体自动提取',
    subtitle: '第三步',
    icon: <ApartmentOutlined />,
    color: '#722ed1',
    gradient: 'linear-gradient(135deg, #722ed1 0%, #9254de 100%)',
    description: 'AI智能分析文档，自动提取本体模型结构',
    highlight: '智能提取，构建模型',
    actions: [
      { label: 'AI 智能提取', icon: <RobotOutlined />, path: '/unstructured-data', primary: true },
      { label: '生成TTL文件', icon: <ImportOutlined />, path: '/ontology' },
    ],
  },
  {
    number: 4,
    title: '本体实例化',
    subtitle: '第四步',
    icon: <ThunderboltOutlined />,
    color: '#13c2c2',
    gradient: 'linear-gradient(135deg, #13c2c2 0%, #36cfc9 100%)',
    description: '数据映射到本体结构，生成知识图谱实例数据',
    highlight: '映射实例，形成图谱',
    actions: [
      { label: '新建实例化', icon: <RocketOutlined />, path: '/instantiation/pipeline', primary: true },
      { label: '本体知识浏览', icon: <SearchOutlined />, path: '/instantiation/data-browser' },
    ],
  },
  {
    number: 5,
    title: '本体智能应用',
    subtitle: '第五步',
    icon: <BulbOutlined />,
    color: '#fa8c16',
    gradient: 'linear-gradient(135deg, #fa8c16 0%, #ffc069 100%)',
    description: '智能体对话、MCP工具暴露、A2A多智能体协同',
    highlight: '智能应用，见效赋能',
    actions: [
      { label: '智能体', icon: <BulbOutlined />, path: '/ontology-agent' },
      { label: 'MCP服务', icon: <ToolOutlined />, path: '/system/mcp-services' },
      { label: 'A2A服务', icon: <LinkOutlined />, path: '/system/a2a-service' },
    ],
  },
];

// 底部流程节点配置
const flowNodes = [
  { key: 'data', label: '原始数据', desc: '结构化数据、非结构化数据', icon: <DatabaseOutlined />, color: '#1677ff' },
  { key: 'process', label: '智能处理', desc: 'AI提取、映射生成', icon: <RobotOutlined />, color: '#722ed1' },
  { key: 'ontology', label: '本体知识图谱', desc: '对象类、属性、关系、业务规则', icon: <PartitionOutlined />, color: '#13c2c2' },
  { key: 'value', label: '业务价值', desc: '主动值守、交互式建模、智能体、MCP、A2A', icon: <BulbOutlined />, color: '#fa8c16' },
];

const QuickStartGuide: React.FC = () => {
  const navigate = useNavigate();

  return (
    <>
      <Title level={4} style={{ marginBottom: 16 }}>
        快速入门
      </Title>

      <Card
        className="quick-start-guide-card"
        styles={{
          body: { padding: 0 },
        }}
      >
        {/* Header */}
        <div className="quick-start-header">
          <div className="header-content">
            <Title level={4} style={{ margin: 0, color: '#fff' }}>
              三步配置，一步应用
            </Title>
            <Text style={{ color: 'rgba(255,255,255,0.85)', fontSize: 14 }}>
              快速发挥平台价值，从数据集成到智能应用
            </Text>
          </div>
          <div className="header-flow">
            <span className="flow-item">数据集成</span>
            <RightOutlined className="flow-arrow" />
            <span className="flow-item">多模数据处理</span>
            <RightOutlined className="flow-arrow" />
            <span className="flow-item">本体自动提取</span>
            <RightOutlined className="flow-arrow" />
            <span className="flow-item">本体实例化</span>
            <RightOutlined className="flow-arrow" />
            <span className="flow-item highlight">智能应用</span>
          </div>
        </div>

        {/* Steps - 横向排列 */}
        <div
          style={{
            display: 'flex',
            flexDirection: 'row',
            flexWrap: 'wrap',
            padding: '24px 16px',
            gap: 12,
            background: '#fafafa',
          }}
        >
          {steps.map((step, idx) => (
            <div
              key={step.number}
              style={{
                display: 'flex',
                flexDirection: 'row',
                alignItems: 'center',
                flex: 1,
                minWidth: 0,
              }}
            >
              <div
                className="step-card"
                style={{
                  '--step-color': step.color,
                  '--step-gradient': step.gradient,
                  flex: 1,
                  minWidth: 0,
                  display: 'flex',
                  flexDirection: 'column',
                  alignItems: 'center',
                  textAlign: 'center',
                  background: '#fff',
                  borderRadius: 12,
                  padding: 20,
                  position: 'relative',
                  border: step.optional ? '1.5px dashed #b7eb8f' : '1px solid #e8e8e8',
                  minHeight: 200,
                } as React.CSSProperties}
              >
                {step.optional && (
                  <Tag
                    color="green"
                    style={{ position: 'absolute', top: 8, right: 8, margin: 0, fontSize: 11, lineHeight: '18px' }}
                  >
                    可选
                  </Tag>
                )}
                <div className="step-content" style={{ width: '100%', overflow: 'hidden' }}>
                  {/* 标题一行显示：第一步：数据集成 */}
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'center',
                      gap: 6,
                      fontSize: 15,
                      fontWeight: 600,
                      marginBottom: 8,
                    }}
                  >
                    <span style={{ color: step.color, whiteSpace: 'nowrap' }}>{step.subtitle}：</span>
                    <span>{step.icon}</span>
                    <span>{step.title}</span>
                  </div>
                  <div
                    className="step-highlight"
                    style={{ color: step.color, marginBottom: 8, wordBreak: 'break-word', overflowWrap: 'break-word' }}
                  >
                    {step.highlight}
                  </div>
                  <div className="step-description" style={{ wordBreak: 'break-word', overflowWrap: 'break-word' }}>{step.description}</div>
                </div>
                <div
                  className="step-actions"
                  style={{
                    display: 'flex',
                    flexWrap: 'wrap',
                    justifyContent: 'center',
                    gap: 8,
                    marginTop: 12,
                    width: '100%',
                    overflow: 'hidden',
                  }}
                >
                  {step.actions.map((action) => (
                    <Button
                      key={action.label}
                      type={action.primary ? 'primary' : 'default'}
                      size="small"
                      icon={action.icon}
                      onClick={() => navigate(action.path)}
                      style={
                        action.primary
                          ? { background: step.color, borderColor: step.color }
                          : {}
                      }
                    >
                      {action.label}
                    </Button>
                  ))}
                </div>
              </div>
              {idx < steps.length - 1 && (
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                    width: 40,
                    fontSize: 18,
                    color: '#d9d9d9',
                    flexShrink: 0,
                  }}
                >
                  <ArrowRightOutlined style={{ color: step.color }} />
                </div>
              )}
            </div>
          ))}
        </div>

        {/* Ontomind Dots - 全宽能力卡片 */}
        <div
          style={{
            margin: '0 16px 16px',
            background: '#fff',
            borderRadius: 12,
            border: '1px solid #e8e8e8',
            padding: '20px',
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 14 }}>
            <RobotOutlined style={{ fontSize: 18, color: '#1677ff' }} />
            <span style={{ fontSize: 15, fontWeight: 600 }}>Ontomind Dots · 平台内置 AI 助手「小智」</span>
          </div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 16, alignItems: 'flex-start' }}>
            <div style={{ flex: 1, minWidth: 240 }}>
              <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 6 }}>主动值守</div>
              <div style={{ fontSize: 13, color: '#595959', lineHeight: 1.6 }}>
                7×24 巡检容器日志 / 实例化流水线 / 多模计算任务告警并经 LLM 归类，实时采集 CPU / 内存 / 磁盘 /
                网络 IO 资源，每 5 分钟主动推送健康建议；发现异常时基于内置源码主动根因分析，给出可检索定位关键词。
              </div>
            </div>
            <div style={{ flex: 1, minWidth: 240 }}>
              <div style={{ fontSize: 14, fontWeight: 600, marginBottom: 6 }}>交互式本体建模</div>
              <div style={{ fontSize: 13, color: '#595959', lineHeight: 1.6 }}>
                通过自然语言对话交互式生成、调整本体模型（MD），与本体智能体进程级隔离、互不影响。
              </div>
            </div>
            <div style={{ display: 'flex', alignItems: 'center' }}>
              <Button
                type="primary"
                icon={<RobotOutlined />}
                onClick={() => navigate('/ontomind-dots')}
              >
                进入 Ontomind Dots
              </Button>
            </div>
          </div>
        </div>

        {/* Bottom Flow Diagram - 卡片样式横向排列 */}
        <div className="quick-start-flow-diagram">
          <div className="flow-title">
            <FileSearchOutlined /> 从数据到本体的价值转化流程
          </div>
          <div
            style={{
              display: 'flex',
              flexDirection: 'row',
              alignItems: 'center',
              justifyContent: 'center',
              flexWrap: 'wrap',
              gap: 0,
            }}
          >
            {flowNodes.map((node, idx) => (
              <div
                key={node.key}
                style={{
                  display: 'flex',
                  flexDirection: 'row',
                  alignItems: 'center',
                  flex: 1,
                  minWidth: 0,
                }}
              >
                <div
                  className="flow-node-card"
                  style={{
                    flex: 1,
                    minWidth: 0,
                    display: 'flex',
                    flexDirection: 'column',
                    alignItems: 'center',
                    textAlign: 'center',
                    background: '#fff',
                    borderRadius: 12,
                    padding: '16px 12px',
                    border: `1px solid ${node.color}33`,
                    boxShadow: '0 2px 8px rgba(0,0,0,0.06)',
                    transition: 'all 0.3s ease',
                    overflow: 'hidden',
                    wordBreak: 'break-word',
                    overflowWrap: 'break-word',
                  }}
                >
                  <div
                    style={{
                      width: 40,
                      height: 40,
                      borderRadius: 10,
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'center',
                      fontSize: 20,
                      color: '#fff',
                      marginBottom: 8,
                      background: `linear-gradient(135deg, ${node.color} 0%, ${node.color}cc 100%)`,
                      flexShrink: 0,
                    }}
                  >
                    {node.icon}
                  </div>
                  <div style={{ fontSize: 14, fontWeight: 600, color: '#1f1f1f', marginBottom: 4, wordBreak: 'break-word', overflowWrap: 'break-word' }}>
                    {node.label}
                  </div>
                  <div style={{ fontSize: 12, color: '#8c8c8c', wordBreak: 'break-word', overflowWrap: 'break-word' }}>{node.desc}</div>
                </div>
                {idx < flowNodes.length - 1 && (
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'center',
                      width: 40,
                      flexShrink: 0,
                    }}
                  >
                    <ArrowRightOutlined style={{ color: '#d9d9d9', fontSize: 16 }} />
                  </div>
                )}
              </div>
            ))}
          </div>
        </div>
        {/* 关键说明 */}
        <div style={{ padding: '20px 24px', borderTop: '1px solid #f0f0f0', background: '#fff' }}>
          <Title level={5} style={{ marginBottom: 12 }}>
            关键说明
          </Title>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
            <Alert
              type="info"
              showIcon
              message="Ontomind Dots 说明"
              description={
                <>
                  平台内置 AI 助手「小智」（侧边栏 Ontomind Dots）内置平台最新代码，提供两种工作模式：
                  <br />
                  · 主动值守：7×24 自动巡检容器日志、实例化流水线、多模计算任务三类告警并经 LLM 归类，
                  实时采集 CPU / 内存 / 磁盘 / 网络 IO 资源，每 5 分钟主动推送健康建议（可按用户开关）；
                  发现异常时「小智」基于内置源码主动根因分析——结合容器名与日志中的类名 / 异常关键词，
                  指出问题所属服务模块，并给出可直接在源码中检索的定位关键词（类名、方法名、异常类型、日志片段），
                  帮助快速定位到具体代码位置；
                  <br />
                  · 交互式本体建模：通过自然语言对话交互式生成、调整本体模型（MD），
                  与本体智能体进程级隔离、互不影响。
                </>
              }
            />
            <Alert
              type="warning"
              showIcon
              message="Embedding 模型配置提醒"
              description={
                <>
                  使用跨会话长期记忆、向量检索等能力前，请先在「系统管理 → 系统配置参数」中配置
                  Embedding 模型名（agent.chat.memory.embedding-model，复用模型供应商的 OpenAI 兼容
                  /embeddings 接口）。留空时系统会自动识别「模型管理」中带 embedding 能力标签、或名称含
                  embed/embedding 的模型；建议显式配置以保证检索效果稳定。
                </>
              }
            />
            <Alert
              type="info"
              showIcon
              message="本体应用服务三个功能暂缓开放"
              description={
                <>
                  因使用较少暂时关闭：本体API应用、本体知识问答、多模知识服务。如有项目需要打开，
                  请在开源社区提 Issue 申请。
                </>
              }
            />
          </div>
        </div>
      </Card>
    </>
  );
};

export default QuickStartGuide;
