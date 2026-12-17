import React from 'react';
import { Typography } from 'antd';
import type { WorkshopWidget, IFrameConfig } from '@workshop/types';

const { Text } = Typography;

interface Props { widget: WorkshopWidget; }

const IFrameWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as IFrameConfig;

  if (!config.url) {
    return (
      <div style={{ padding: 16, background: '#fafafa', borderRadius: 8, border: '1px solid #f0f0f0', textAlign: 'center' }}>
        <Text type="secondary">请配置嵌入 URL</Text>
      </div>
    );
  }

  return (
    <div>
      <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
      <div style={{ marginTop: 4 }}>
        <iframe
          src={config.url}
          sandbox={config.sandbox}
          allowFullScreen={config.allowFullscreen}
          style={{
            width: '100%', height: config.height || 400,
            border: '1px solid #f0f0f0', borderRadius: 8,
          }}
          title={widget.title}
        />
      </div>
    </div>
  );
};

export default IFrameWidget;
