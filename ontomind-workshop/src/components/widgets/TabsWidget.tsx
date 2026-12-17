import React, { useState } from 'react';
import { Tabs, Typography } from 'antd';
import type { WorkshopWidget, TabsConfig } from '@workshop/types';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import WidgetRenderer from './WidgetRenderer';

const { Text } = Typography;

interface Props { widget: WorkshopWidget; }

const TabsWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as TabsConfig;
  const { getActivePage } = useWorkshop();
  const [activeKey, setActiveKey] = useState(config.defaultActiveKey || config.tabs[0]?.key);

  const activePage = getActivePage();

  const items = config.tabs.map(tab => {
    const tabWidgets = activePage?.widgets.filter(w => w.sectionId === tab.sectionId) || [];
    return {
      key: tab.key,
      label: <span>{tab.label}</span>,
      children: (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
          {tabWidgets.length > 0 ? tabWidgets.map(w => (
            <WidgetRenderer key={w.id} widget={w} />
          )) : (
            <Text type="secondary" style={{ padding: 16, display: 'block', textAlign: 'center' }}>
              此标签页暂无内容
            </Text>
          )}
        </div>
      ),
    };
  });

  return (
    <Tabs
      activeKey={activeKey} onChange={setActiveKey}
      type={config.type || 'line'} tabPosition={config.tabPosition}
      size="small" items={items}
    />
  );
};

export default TabsWidget;
