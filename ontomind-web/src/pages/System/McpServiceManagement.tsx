import React, { useState } from 'react';
import { Tabs, Typography } from 'antd';
import { KeyOutlined, AppstoreOutlined, ApiOutlined } from '@ant-design/icons';
import McpApiKeyManagement from './McpApiKeyManagement';
import McpServiceList from './McpServiceList';
import McpServerRegistry from './McpServerRegistry';

const McpServiceManagement: React.FC = () => {
  const [activeTab, setActiveTab] = useState<string>('services');

  return (
    <div style={{ padding: '0 0' }}>
      {/* Header */}
      <div style={{ display: 'flex', alignItems: 'center', marginBottom: 16 }}>
        <div>
          <Typography.Title level={4} style={{ margin: 0 }}>MCP服务</Typography.Title>
          <Typography.Text type="secondary" style={{ fontSize: 13 }}>管理 MCP API Key 与服务连接，为 Agent 提供工具能力</Typography.Text>
        </div>
      </div>

      <Tabs
        activeKey={activeTab}
        onChange={setActiveTab}
        items={[
        {
          key: 'keys',
          label: (
            <span>
              <KeyOutlined />
              <span style={{ marginLeft: 6 }}>MCP API Key</span>
            </span>
          ),
          children: <McpApiKeyManagement />,
        },
        {
          key: 'services',
          label: (
            <span>
              <AppstoreOutlined />
              <span style={{ marginLeft: 6 }}>MCP服务列表</span>
            </span>
          ),
          children: <McpServiceList />,
        },
        {
          key: 'external',
          label: (
            <span>
              <ApiOutlined />
              <span style={{ marginLeft: 6 }}>外部MCP服务</span>
            </span>
          ),
          children: <McpServerRegistry />,
        },
      ]}
      />
    </div>
  );
};

export default McpServiceManagement;
