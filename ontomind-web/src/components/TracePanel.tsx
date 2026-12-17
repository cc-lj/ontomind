import React, { useState, useMemo, useEffect, useRef, useCallback } from 'react';
import { Card, Tag, Collapse, Empty, Space, Badge, Tooltip, Segmented } from 'antd';
import {
  CheckCircleOutlined, CloseCircleOutlined, LoadingOutlined,
  RightOutlined, DownOutlined, ClockCircleOutlined,
  BulbOutlined, ToolOutlined, ThunderboltOutlined,
  RobotOutlined, ApiOutlined, CodeOutlined,
} from '@ant-design/icons';

interface TraceEvent {
  eventId: string;
  eventType: string;
  timestamp: string;
  parentId?: string;
  depth: number;
  name: string;
  status: 'pending' | 'running' | 'success' | 'failed';
  message?: string;
  data?: Record<string, any>;
  inputData?: any;
  outputData?: any;
  durationMs?: number;
  /** 结束时间戳：_end 事件合并进 _start 时保留，总耗时需用它覆盖「结果生成」等末环节时长 */
  endTimestamp?: string;
  collapsible: boolean;
  category: string;
}

interface TracePanelProps {
  events: TraceEvent[];
  defaultCollapsed?: boolean;
  maxHeight?: number;
  /** LLM 思维链内容，展示在 LLM 相关环节的展开详情中 */
  thinkingContent?: string;
}

const CATEGORY_CONFIG: Record<string, { color: string; icon: React.ReactNode; label: string }> = {
  intent: { color: 'purple', icon: <BulbOutlined />, label: '意图识别' },
  plan: { color: 'blue', icon: <CodeOutlined />, label: '任务规划' },
  orchestrate: { color: 'cyan', icon: <ThunderboltOutlined />, label: '初始化' },
  tool: { color: 'orange', icon: <ToolOutlined />, label: '工具调用' },
  skill: { color: 'green', icon: <ApiOutlined />, label: 'Skill调用' },
  mcp: { color: 'magenta', icon: <ApiOutlined />, label: 'MCP调用' },
  llm: { color: 'geekblue', icon: <RobotOutlined />, label: 'LLM调用' },
  output: { color: 'default', icon: <CodeOutlined />, label: '输出' },
  general: { color: 'default', icon: <RightOutlined />, label: '通用' },
};

const STATUS_CONFIG: Record<string, { color: string; icon: React.ReactNode }> = {
  pending: { color: 'default', icon: <ClockCircleOutlined /> },
  running: { color: 'processing', icon: <LoadingOutlined spin /> },
  success: { color: 'success', icon: <CheckCircleOutlined /> },
  failed: { color: 'error', icon: <CloseCircleOutlined /> },
};

const TraceEventItem = React.memo<{ event: TraceEvent; childrenByParentId: Map<string, TraceEvent[]>; defaultCollapsed?: boolean; thinkingContent?: string }>(({ event, childrenByParentId, defaultCollapsed = true, thinkingContent }) => {
  const [expanded, setExpanded] = useState(!defaultCollapsed);

  // 直接读预构建索引，避免每个节点 filter 全量事件（O(n²)→O(1)）
  const children = childrenByParentId.get(event.eventId) || [];

  const categoryConfig = CATEGORY_CONFIG[event.category] || CATEGORY_CONFIG.general;
  const statusConfig = STATUS_CONFIG[event.status] || STATUS_CONFIG.pending;

  return (
    <div style={{ marginLeft: event.depth * 16 }}>
      <div
        style={{
          display: 'flex',
          alignItems: 'center',
          gap: 8,
          padding: '8px 12px',
          background: event.status === 'failed' ? '#fff2f0' : '#fafafa',
          borderRadius: 6,
          marginBottom: 4,
          cursor: event.collapsible ? 'pointer' : 'default',
        }}
        onClick={() => event.collapsible && setExpanded(!expanded)}
      >
        {/* 展开/折叠图标 */}
        {event.collapsible && (
          <span style={{ width: 16 }}>
            {expanded ? <DownOutlined /> : <RightOutlined />}
          </span>
        )}

        {/* 类别图标 */}
        <Tag color={categoryConfig.color} icon={categoryConfig.icon} style={{ margin: 0 }}>
          {categoryConfig.label}
        </Tag>

        {/* 事件名称 */}
        <span style={{ fontWeight: 500 }}>{event.name}</span>

        {/* 状态 */}
        <Tag color={statusConfig.color} icon={statusConfig.icon} style={{ margin: 0 }}>
          {event.status === 'running' ? '执行中' : event.status === 'success' ? '成功' : event.status === 'failed' ? '失败' : '等待'}
        </Tag>

        {/* 耗时 */}
        {event.durationMs !== undefined && (
          <span style={{ fontSize: 12, color: '#999' }}>
            {event.durationMs}ms
          </span>
        )}

        {/* 消息 */}
        {event.message && (
          <span style={{ fontSize: 12, color: '#666', flex: 1 }}>
            {event.message.slice(0, 100)}{event.message.length > 100 ? '...' : ''}
          </span>
        )}
      </div>

      {/* 展开内容 */}
      {expanded && (
        <div style={{ marginLeft: 24, marginTop: 4, marginBottom: 8 }}>
          {/* LLM 推理环节：展示思维链内容 */}
          {thinkingContent && event.eventType?.includes('llm_invoke') && (
            <div style={{
              marginBottom: 8,
              padding: '8px 10px',
              background: 'rgba(114, 46, 209, 0.06)',
              borderRadius: 6,
              borderLeft: '3px solid #722ed1',
              fontSize: 12,
              color: '#555',
              maxHeight: 160,
              overflow: 'auto',
            }}>
              <div style={{ fontWeight: 500, marginBottom: 4, color: '#722ed1', fontSize: 11 }}>
                🧠 模型推理详情
              </div>
              <div style={{ whiteSpace: 'pre-wrap', lineHeight: 1.7 }}>
                {thinkingContent}
              </div>
            </div>
          )}

          {/* 输入数据 */}
          {event.inputData && (
            <div style={{
              marginBottom: 8,
              padding: '8px 10px',
              background: '#f6ffed',
              borderRadius: 4,
              fontSize: 12,
              color: '#555',
              lineHeight: 1.8,
              borderLeft: '3px solid #52c41a',
            }}>
              <div style={{ fontWeight: 500, marginBottom: 2, fontSize: 11, color: '#52c41a' }}>
                📥 输入内容
              </div>
              {typeof event.inputData === 'string' ? (
                <div style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>{event.inputData}</div>
              ) : (
                <pre style={{ margin: 0, whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
                  {JSON.stringify(event.inputData, null, 2)}
                </pre>
              )}
            </div>
          )}

          {/* 输出数据 */}
          {event.outputData && (
            <div style={{
              marginBottom: 8,
              padding: '8px 10px',
              background: '#fff7e6',
              borderRadius: 4,
              fontSize: 12,
              color: '#555',
              lineHeight: 1.8,
              borderLeft: '3px solid #fa8c16',
            }}>
              <div style={{ fontWeight: 500, marginBottom: 2, fontSize: 11, color: '#fa8c16' }}>
                📤 输出内容
              </div>
              {typeof event.outputData === 'string' ? (
                <div style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>{event.outputData}</div>
              ) : (
                <pre style={{ margin: 0, whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
                  {JSON.stringify(event.outputData, null, 2)}
                </pre>
              )}
            </div>
          )}

          {/* 详细数据 */}
          {event.data && Object.keys(event.data).length > 0 && (
            <div style={{ marginBottom: 8 }}>
              {event.data.context && (
                <div style={{
                  padding: '8px 10px',
                  background: '#fafafa',
                  borderRadius: 4,
                  fontSize: 12,
                  color: '#555',
                  lineHeight: 1.8,
                  borderLeft: '3px solid #d9d9d9',
                }}>
                  <div style={{ fontWeight: 500, marginBottom: 2, fontSize: 11, color: '#999' }}>
                    📋 调用上下文
                  </div>
                  <div style={{ whiteSpace: 'pre-wrap' }}>{event.data.context}</div>
                </div>
              )}
              {Object.keys(event.data).filter(k => k !== 'context').length > 0 && (
                <div style={{ padding: 8, background: '#f5f5f5', borderRadius: 4, fontSize: 12 }}>
                  <pre style={{ margin: 0, whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>
                    {JSON.stringify(
                      Object.fromEntries(Object.entries(event.data).filter(([k]) => k !== 'context')),
                      null, 2
                    )}
                  </pre>
                </div>
              )}
            </div>
          )}

          {/* 无详情时的兜底摘要 */}
          {!thinkingContent && (!event.data || Object.keys(event.data).length === 0) && children.length === 0 && (
            <div style={{
              padding: '8px 10px',
              background: '#fafafa',
              borderRadius: 4,
              fontSize: 12,
              color: '#666',
              lineHeight: 1.8,
            }}>
              <div><strong>状态：</strong>{event.status === 'success' ? '✅ 成功' : event.status === 'failed' ? '❌ 失败' : '⏳ 执行中'}</div>
              {event.message && <div><strong>详情：</strong>{event.message}</div>}
              {event.durationMs !== undefined && <div><strong>耗时：</strong>{event.durationMs >= 1000 ? (event.durationMs / 1000).toFixed(1) + 's' : event.durationMs + 'ms'}</div>}
              {event.timestamp && <div><strong>时间：</strong>{new Date(event.timestamp).toLocaleTimeString('zh-CN')}</div>}
            </div>
          )}

          {/* 子事件 */}
          {children.length > 0 && (
            <div style={{ marginTop: 8 }}>
              {children.map(child => (
                <TraceEventItem key={child.eventId} event={child} childrenByParentId={childrenByParentId} defaultCollapsed={defaultCollapsed} thinkingContent={thinkingContent} />
              ))}
            </div>
          )}
        </div>
      )}
    </div>
  );
});

export const TracePanel = React.memo<TracePanelProps>(({
  events,
  defaultCollapsed = true,
  maxHeight = 400,
  thinkingContent,
}) => {
  const [filter, setFilter] = useState<string>('all');
  const [panelHeight, setPanelHeight] = useState(maxHeight);
  const [isDragging, setIsDragging] = useState(false);
  const bodyRef = useRef<HTMLDivElement>(null);
  const dragStartY = useRef(0);
  const dragStartHeight = useRef(0);

  // 当新事件到来时自动滚动到底部
  useEffect(() => {
    if (bodyRef.current) {
      bodyRef.current.scrollTop = bodyRef.current.scrollHeight;
    }
  }, [events.length]);

  // 拖拽调节高度
  const handleDragStart = useCallback((e: React.MouseEvent) => {
    e.preventDefault();
    setIsDragging(true);
    dragStartY.current = e.clientY;
    dragStartHeight.current = panelHeight;
  }, [panelHeight]);

  useEffect(() => {
    if (!isDragging) return;

    const handleMouseMove = (e: MouseEvent) => {
      const delta = e.clientY - dragStartY.current;
      const newHeight = Math.max(150, Math.min(800, dragStartHeight.current + delta));
      setPanelHeight(newHeight);
    };

    const handleMouseUp = () => {
      setIsDragging(false);
    };

    document.addEventListener('mousemove', handleMouseMove);
    document.addEventListener('mouseup', handleMouseUp);
    // 防止拖拽时选中文字
    document.body.style.userSelect = 'none';
    document.body.style.cursor = 'ns-resize';

    return () => {
      document.removeEventListener('mousemove', handleMouseMove);
      document.removeEventListener('mouseup', handleMouseUp);
      document.body.style.userSelect = '';
      document.body.style.cursor = '';
    };
  }, [isDragging]);

  // 过滤事件
  const filteredEvents = useMemo(() => {
    if (filter === 'all') return events;
    return events.filter(e => e.category === filter);
  }, [events, filter]);

  // 预构建 parentId → children 索引，供每个节点 O(1) 取子事件
  const childrenByParentId = useMemo(() => {
    const map = new Map<string, TraceEvent[]>();
    for (const e of filteredEvents) {
      if (e.parentId) {
        const arr = map.get(e.parentId);
        if (arr) arr.push(e);
        else map.set(e.parentId, [e]);
      }
    }
    return map;
  }, [filteredEvents]);

  // 获取顶层事件（没有parent或parent不在列表中）
  const idSet = useMemo(() => new Set(filteredEvents.map(e => e.eventId)), [filteredEvents]);
  const rootEvents = useMemo(() =>
    filteredEvents.filter(e => !e.parentId || !idSet.has(e.parentId)),
    [filteredEvents, idSet]
  );

  // 统计各类别数量
  const categoryCounts = useMemo(() => {
    const counts: Record<string, number> = {};
    events.forEach(e => {
      counts[e.category] = (counts[e.category] || 0) + 1;
    });
    return counts;
  }, [events]);

  // 计算总耗时：末环节结束时间 - 首环节开始时间。
  // _end 事件会合并进 _start（仅保留 start 的 timestamp），若只看 timestamp 会漏掉
  // 最后一个环节（如「结果生成」）从开始到结束的时长，故优先取 endTimestamp。
  const totalDuration = useMemo(() => {
    if (events.length < 2) return 0;
    let earliest = Infinity;
    let latest = 0;
    for (const e of events) {
      const t = new Date(e.timestamp).getTime();
      if (t < earliest) earliest = t;
      const te = e.endTimestamp ? new Date(e.endTimestamp).getTime() : t;
      if (te > latest) latest = te;
    }
    return latest - earliest;
  }, [events]);

  if (events.length === 0) {
    return null;
  }

  const contentHeight = panelHeight - 60;

  return (
    <Card
      size="small"
      title={
        <Space>
          <span>执行轨迹</span>
          <Badge count={events.length} style={{ backgroundColor: '#722ed1' }} />
          {totalDuration > 0 && (
            <span style={{ fontSize: 12, color: '#999', fontWeight: 400 }}>
              总耗时 {totalDuration >= 1000 ? (totalDuration / 1000).toFixed(1) + 's' : totalDuration + 'ms'}
            </span>
          )}
        </Space>
      }
      extra={
        <Space>
          <Segmented
            size="small"
            value={filter}
            onChange={(value) => setFilter(value as string)}
            options={[
              { value: 'all', label: '全部' },
              ...Object.entries(categoryCounts).map(([cat, count]) => ({
                value: cat,
                label: `${CATEGORY_CONFIG[cat]?.label || cat} (${count})`,
              })),
            ]}
          />
        </Space>
      }
      styles={{ body: { padding: '8px 12px 4px 12px' } }}
    >
      <div
        ref={bodyRef}
        style={{
          maxHeight: contentHeight,
          overflow: 'auto',
          paddingBottom: 4,
        }}
      >
        {rootEvents.length > 0 ? (
          rootEvents.map(event => (
            <TraceEventItem key={event.eventId} event={event} childrenByParentId={childrenByParentId} defaultCollapsed={defaultCollapsed} thinkingContent={thinkingContent} />
          ))
        ) : (
          <Empty description="无匹配的事件" image={Empty.PRESENTED_IMAGE_SIMPLE} />
        )}
      </div>

      {/* 拖拽调节手柄 */}
      <div
        onMouseDown={handleDragStart}
        style={{
          height: 8,
          cursor: 'ns-resize',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'center',
          borderRadius: '0 0 6px 6px',
          marginTop: 2,
          background: isDragging ? 'rgba(114, 46, 209, 0.08)' : 'transparent',
          transition: isDragging ? 'none' : 'background 0.2s',
        }}
        onMouseEnter={(e) => {
          if (!isDragging) {
            (e.currentTarget as HTMLElement).style.background = 'rgba(114, 46, 209, 0.06)';
          }
        }}
        onMouseLeave={(e) => {
          if (!isDragging) {
            (e.currentTarget as HTMLElement).style.background = 'transparent';
          }
        }}
        title="拖动调节高度"
      >
        <div style={{
          width: 36,
          height: 4,
          borderRadius: 2,
          background: isDragging ? '#722ed1' : '#d9d9d9',
          transition: isDragging ? 'none' : 'background 0.2s',
        }} />
      </div>
    </Card>
  );
});

export default TracePanel;
