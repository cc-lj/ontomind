/**
 * Discover 首页 — 本体模型管理总览仪表盘
 * 参考 Palantir OMA 的 Discover View：统计卡片 + 最近修改 + 快捷操作
 */
import React, { useState, useEffect } from 'react';
import { Row, Col, Card, Statistic, Typography, Button, Space } from 'antd';
import {
  ApartmentOutlined,
  LinkOutlined,
  CodeOutlined,
  ThunderboltOutlined,
  PlusOutlined,
  ShareAltOutlined,
  SafetyOutlined,
} from '@ant-design/icons';
import type { BusinessRule, SwrlVocabulary } from '@/types';
import { listShaclViolations } from '@/api/shacl';

const { Title } = Typography;

interface DiscoverViewProps {
  ontologyId: string;
  vocabulary: SwrlVocabulary | null;
  rules: BusinessRule[];
  onNavigate: (key: 'objects' | 'links' | 'graph' | 'logic' | 'shacl') => void;
}

const DiscoverView: React.FC<DiscoverViewProps> = ({
  ontologyId,
  vocabulary,
  rules,
  onNavigate,
}) => {
  const classCount = vocabulary?.classes?.length || 0;
  const linkCount = vocabulary?.objectProperties?.length || 0;
  const logicCount = rules.length;
  // 本体视图（图谱）规模：节点（类）+ 关系（对象属性）
  const graphCount = classCount + linkCount;

  // SHACL 当前违规数（错误 + 警告），用于总览统计卡片
  const [shaclViolationCount, setShaclViolationCount] = useState(0);
  useEffect(() => {
    let cancelled = false;
    listShaclViolations({ ontologyId })
      .then((list) => {
        if (cancelled) return;
        const arr = Array.isArray(list) ? list : [];
        setShaclViolationCount(arr.filter((v) => v.severity === 'error' || v.severity === 'warning').length);
      })
      .catch(() => {
        if (!cancelled) setShaclViolationCount(0);
      });
    return () => { cancelled = true; };
  }, [ontologyId]);

  const statCards = [
    {
      title: '本体视图',
      value: graphCount,
      icon: <ShareAltOutlined />,
      color: '#13c2c2',
      nav: 'graph' as const,
    },
    {
      title: '对象类型',
      value: classCount,
      icon: <ApartmentOutlined />,
      color: '#1677ff',
      nav: 'objects' as const,
    },
    {
      title: '关系类型',
      value: linkCount,
      icon: <LinkOutlined />,
      color: '#52c41a',
      nav: 'links' as const,
    },
    {
      title: '逻辑规则',
      value: logicCount,
      icon: <CodeOutlined />,
      color: '#722ed1',
      nav: 'logic' as const,
    },
    {
      title: 'SHACL 约束校验',
      value: shaclViolationCount,
      icon: <SafetyOutlined />,
      color: shaclViolationCount > 0 ? '#fa541c' : '#13c2c2',
      nav: 'shacl' as const,
    },
    // TODO: 动作管理暂时屏蔽
    // {
    //   title: '动作',
    //   value: 0,
    //   icon: <ThunderboltOutlined />,
    //   color: '#fa8c16',
    //   nav: 'actions' as const,
    // },
  ];

  return (
    <div style={{ padding: 24 }}>
      <Title level={4} style={{ marginBottom: 24 }}>
        本体模型管理总览
      </Title>

      {/* 统计卡片 */}
      <Row gutter={[16, 16]} style={{ marginBottom: 24 }}>
        {statCards.map((card) => (
          <Col xs={24} sm={12} md={6} key={card.title}>
            <Card
              hoverable
              onClick={() => onNavigate(card.nav)}
              style={{ borderTop: `3px solid ${card.color}` }}
            >
              <Statistic
                title={card.title}
                value={card.value}
                prefix={card.icon}
                valueStyle={{ color: card.color }}
              />
            </Card>
          </Col>
        ))}
      </Row>

      {/* 快捷操作 */}
      <Row gutter={[16, 16]}>
        <Col xs={24} md={12}>
          <Card title="快捷操作" size="small">
            <Space direction="vertical" style={{ width: '100%' }}>
              <Button block icon={<ShareAltOutlined />} onClick={() => onNavigate('graph')}>
                浏览本体视图
              </Button>
              <Button block icon={<ApartmentOutlined />} onClick={() => onNavigate('objects')}>
                浏览对象类型
              </Button>
              <Button block icon={<LinkOutlined />} onClick={() => onNavigate('links')}>
                浏览关系类型
              </Button>
              <Button block icon={<CodeOutlined />} onClick={() => onNavigate('logic')}>
                浏览逻辑规则
              </Button>
              <Button block icon={<PlusOutlined />} onClick={() => onNavigate('logic')}>
                新建逻辑规则
              </Button>
              <Button block icon={<SafetyOutlined />} onClick={() => onNavigate('shacl')}>
                SHACL 约束校验
              </Button>
            </Space>
          </Card>
        </Col>
      </Row>
    </div>
  );
};

export default DiscoverView;
