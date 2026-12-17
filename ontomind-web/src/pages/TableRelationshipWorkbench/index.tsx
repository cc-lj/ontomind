import React from 'react';
import { useParams } from 'react-router-dom';
import DomainCardList from './DomainCardList';
import DomainWorkspace from './DomainWorkspace';

/**
 * 多表关系发现 — 入口组件
 * 根据 URL 参数路由到卡片列表或领域工作空间
 */
const TableRelationshipWorkbench: React.FC = () => {
  const { domainId } = useParams<{ domainId?: string }>();

  if (domainId) {
    return <DomainWorkspace />;
  }
  return <DomainCardList />;
};

export default TableRelationshipWorkbench;
