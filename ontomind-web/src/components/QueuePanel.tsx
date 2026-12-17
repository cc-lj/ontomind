import React, { useState } from 'react';
import { Button, Typography } from 'antd';
import { CloseOutlined, ClockCircleOutlined, UpOutlined, DownOutlined } from '@ant-design/icons';
import type { QueuedTask } from '@/hooks/useChatQueue';

const { Text } = Typography;

const COLLAPSE_THRESHOLD = 3; // 超过此数量默认折叠

interface QueuePanelProps {
  queue: QueuedTask[];
  onRemove: (taskId: string) => void;
}

const QueuePanel: React.FC<QueuePanelProps> = ({ queue, onRemove }) => {
  const [collapsed, setCollapsed] = useState(queue.length > COLLAPSE_THRESHOLD);

  if (queue.length === 0) return null;

  const canCollapse = queue.length > COLLAPSE_THRESHOLD;

  return (
    <div
      style={{
        marginBottom: 8,
        padding: '8px 12px',
        background: '#fafafa',
        borderRadius: 8,
        border: '1px solid #f0f0f0',
      }}
    >
      {/* 头部：可点击折叠/展开 */}
      <div
        style={{
          display: 'flex',
          alignItems: 'center',
          gap: 6,
          marginBottom: collapsed ? 0 : 6,
          cursor: canCollapse ? 'pointer' : 'default',
          userSelect: 'none',
        }}
        onClick={() => canCollapse && setCollapsed(!collapsed)}
      >
        <ClockCircleOutlined style={{ fontSize: 12, color: '#8c8c8c' }} />
        <Text style={{ fontSize: 12, color: '#8c8c8c' }}>
          排队中 ({queue.length})
        </Text>
        {canCollapse && (
          <Text style={{ fontSize: 11, color: '#bfbfbf', marginLeft: 2 }}>
            {collapsed ? `展开 ▾` : `收起 ▴`}
          </Text>
        )}
      </div>

      {/* 任务列表 */}
      {!collapsed && queue.map((task, index) => (
        <div
          key={task.id}
          style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            padding: '4px 8px',
            background: '#fff',
            borderRadius: 6,
            marginBottom: index < queue.length - 1 ? 4 : 0,
            border: '1px solid #f0f0f0',
          }}
        >
          <div style={{ flex: 1, minWidth: 0, display: 'flex', alignItems: 'center', gap: 6 }}>
            <Text
              type="secondary"
              style={{ fontSize: 11, flexShrink: 0, fontWeight: 500 }}
            >
              #{index + 1}
            </Text>
            <Text
              ellipsis
              style={{ fontSize: 12, color: '#595959' }}
            >
              {task.content}
            </Text>
          </div>
          <Button
            type="text"
            size="small"
            icon={<CloseOutlined style={{ fontSize: 10 }} />}
            onClick={(e) => { e.stopPropagation(); onRemove(task.id); }}
            style={{
              color: '#bfbfbf',
              flexShrink: 0,
              marginLeft: 8,
              minWidth: 20,
              height: 20,
              padding: 0,
            }}
          />
        </div>
      ))}
    </div>
  );
};

export default QueuePanel;
