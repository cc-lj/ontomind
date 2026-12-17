import React, { useCallback, useEffect, useState } from 'react';
import { Drawer, Table, Tag, Button, Popconfirm, Select, Space, Tooltip, Empty, message } from 'antd';
import { DeleteOutlined, CheckCircleOutlined, HistoryOutlined } from '@ant-design/icons';
import { Line } from '@ant-design/charts';
import type { ColumnsType } from 'antd/es/table';
import {
  fetchAlertHistory, fetchAlertTrend, deleteAlert, resolveAlert,
  type AlertHistoryItem, type AlertTrendPoint,
} from '@/api/dots';

/** 告警分类展示元数据（配色沿用 ProactiveTab 的作业来源色 + 容器紫色） */
const CATEGORY_META: Record<AlertHistoryItem['category'], { label: string; color: string }> = {
  container: { label: '容器日志', color: '#722ed1' },
  build: { label: '构建任务', color: '#fa8c16' },
  pipeline: { label: '实例化流水线', color: '#1677ff' },
};

const formatTime = (iso?: string): string => {
  if (!iso) return '—';
  const d = new Date(iso);
  if (isNaN(d.getTime())) return iso;
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

/** 长文本单元格：省略 + 悬浮全文；mono 分支用于多行日志详情，保留换行 */
const LongText: React.FC<{ text?: string; mono?: boolean }> = ({ text, mono }) => {
  if (!text) return <span style={{ color: 'rgba(0,0,0,0.25)' }}>—</span>;
  return (
    <Tooltip title={text} placement="topLeft" overlayStyle={{ maxWidth: 480, whiteSpace: 'pre-wrap' }}>
      <span style={mono ? { fontFamily: 'SFMono-Regular, Consolas, "Liberation Mono", Menlo, monospace', fontSize: 12, whiteSpace: 'pre-wrap', wordBreak: 'break-all' } : undefined}>
        {text}
      </span>
    </Tooltip>
  );
};

const AlertHistoryDrawer: React.FC<{ open: boolean; onClose: () => void }> = ({ open, onClose }) => {
  const [trend, setTrend] = useState<AlertTrendPoint[]>([]);
  const [items, setItems] = useState<AlertHistoryItem[]>([]);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(false);
  const [page, setPage] = useState(0);
  const [size, setSize] = useState(20);
  const [status, setStatus] = useState<string | undefined>();
  const [category, setCategory] = useState<string | undefined>();

  const loadTrend = useCallback(async () => {
    setTrend(await fetchAlertTrend(30));
  }, []);

  const loadHistory = useCallback(async () => {
    setLoading(true);
    try {
      const res = await fetchAlertHistory({ page, size, status, category });
      setItems(res.content || []);
      setTotal(res.totalElements || 0);
    } finally {
      setLoading(false);
    }
  }, [page, size, status, category]);

  useEffect(() => {
    if (open) {
      loadTrend();
      loadHistory();
    }
  }, [open, loadTrend, loadHistory]);

  const onResolve = async (row: AlertHistoryItem) => {
    try {
      await resolveAlert(row.category, row.id);
      message.success('已标记为手工恢复');
      loadHistory();
      loadTrend();
    } catch {
      // 错误已由拦截器提示
    }
  };

  const onDelete = async (row: AlertHistoryItem) => {
    try {
      await deleteAlert(row.category, row.id);
      message.success('已删除该告警');
      loadHistory();
      loadTrend();
    } catch {
      // 错误已由拦截器提示
    }
  };

  const columns: ColumnsType<AlertHistoryItem> = [
    {
      title: '告警分类',
      dataIndex: 'category',
      width: 120,
      render: (c: AlertHistoryItem['category']) => {
        const meta = CATEGORY_META[c] || { label: c, color: '#8c8c8c' };
        return (
          <Tag style={{ background: `${meta.color}1a`, color: meta.color, borderColor: `${meta.color}66` }}>
            {meta.label}
          </Tag>
        );
      },
    },
    {
      title: '告警名称',
      dataIndex: 'name',
      width: 180,
      render: (v: string) => <LongText text={v} />,
    },
    {
      title: '告警说明',
      dataIndex: 'description',
      width: 200,
      render: (v: string) => <LongText text={v} />,
    },
    {
      title: '日志详情',
      dataIndex: 'logDetail',
      width: 260,
      render: (v: string) => <LongText text={v} mono />,
    },
    {
      title: '消除建议',
      dataIndex: 'suggestion',
      width: 220,
      render: (v: string) => <LongText text={v} />,
    },
    {
      title: '时间',
      dataIndex: 'occurredAt',
      width: 140,
      render: (v: string) => <span style={{ fontSize: 12, color: 'rgba(0,0,0,0.45)' }}>{formatTime(v)}</span>,
    },
    {
      title: '操作',
      key: 'action',
      width: 150,
      fixed: 'right',
      render: (_, row) => (
        <Space size={4}>
          {row.status === 'active' && (
            <Button type="link" size="small" icon={<CheckCircleOutlined />} onClick={() => onResolve(row)}>
              手工恢复
            </Button>
          )}
          <Popconfirm title="确定删除该告警？" description="删除后该告警不再展示，也不会被重新扫描生成。" onConfirm={() => onDelete(row)}>
            <Button type="link" size="small" danger icon={<DeleteOutlined />}>
              删除
            </Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  const lineConfig: any = {
    data: trend,
    xField: 'date',
    yField: 'count',
    height: 200,
    autoFit: true,
    style: { lineWidth: 2, stroke: '#2a78d6', lineCap: 'round', lineJoin: 'round' },
    area: { style: { fill: 'rgba(42,120,214,0.10)' } },
    axis: {
      x: { title: false, labelAutoHide: true, tick: false },
      y: { title: false, tickCount: 5 },
    },
    tooltip: {
      title: { field: 'date' },
      items: [{ channel: 'y', name: '告警数', valueFormatter: (v: any) => `${v} 条` }],
    },
  };

  return (
    <Drawer
      title={<><HistoryOutlined /> 历史日志告警</>}
      width={1380}
      open={open}
      onClose={onClose}
      destroyOnClose
    >
      <div style={{ marginBottom: 8, fontWeight: 600, fontSize: 13 }}>近 30 天每日告警数量</div>
      <div style={{ background: '#fcfcfb', borderRadius: 8, border: '1px solid rgba(11,11,11,0.08)', padding: 8 }}>
        <Line {...lineConfig} />
      </div>

      <Space style={{ margin: '16px 0 12px' }} wrap>
        <Select
          allowClear
          placeholder="告警分类"
          style={{ width: 150 }}
          value={category}
          onChange={(v) => { setCategory(v); setPage(0); }}
          options={Object.entries(CATEGORY_META).map(([value, m]) => ({ value, label: m.label }))}
        />
        <Select
          allowClear
          placeholder="告警状态"
          style={{ width: 130 }}
          value={status}
          onChange={(v) => { setStatus(v); setPage(0); }}
          options={[
            { value: 'active', label: '异常' },
            { value: 'resolved', label: '已恢复' },
          ]}
        />
      </Space>

      <Table<AlertHistoryItem>
        rowKey="id"
        size="small"
        loading={loading}
        columns={columns}
        dataSource={items}
        scroll={{ x: 1280 }}
        locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无历史告警" /> }}
        pagination={{
          current: page + 1,
          pageSize: size,
          total,
          showSizeChanger: true,
          showTotal: (t) => `共 ${t} 条告警`,
          onChange: (p, ps) => {
            setPage(p - 1);
            setSize(ps);
          },
        }}
      />
    </Drawer>
  );
};

export default AlertHistoryDrawer;
