import React from 'react';
import { Space, Typography } from 'antd';
import { ClockCircleOutlined } from '@ant-design/icons';

const { Text } = Typography;

interface QueueStatusBarProps {
  isProcessing: boolean;
  queueLength: number;
}

const QueueStatusBar: React.FC<QueueStatusBarProps> = ({ isProcessing, queueLength }) => {
  if (!isProcessing) return null;
  return (
    <div style={{ textAlign: 'center', marginTop: 6, padding: '4px 0' }}>
      <Space size={4}>
        <span
          style={{
            display: 'inline-block',
            width: 8,
            height: 8,
            borderRadius: '50%',
            background: '#1677ff',
          }}
        />
        <Text style={{ fontSize: 11, color: '#8c8c8c' }}>正在执行任务...</Text>
        {queueLength > 0 && (
          <>
            <Text style={{ fontSize: 11, color: '#8c8c8c' }}>
              · 队列中 {queueLength} 条消息等待
            </Text>
            <ClockCircleOutlined style={{ fontSize: 11, color: '#8c8c8c' }} />
          </>
        )}
      </Space>
    </div>
  );
};

export default QueueStatusBar;
