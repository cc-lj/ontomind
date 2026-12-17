import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  Button, Card, Descriptions, Modal, Space, Table, Tag, Typography,
} from 'antd';
import { ReloadOutlined, SwapOutlined } from '@ant-design/icons';
import { getHaStatus, triggerHaFailover, getHaFailoverHistory } from '@/api/ha';
import type { HaStatus, HaFailoverHistory } from '@/api/ha';

const { Text } = Typography;

const ROLE_LABEL: Record<string, { text: string; color: string }> = {
  primary: { text: '主（primary）', color: 'blue' },
  standby: { text: '备（standby）', color: 'default' },
  unknown: { text: '未知', color: 'default' },
};

const STATUS_META: Record<HaFailoverHistory['status'], { text: string; color: string }> = {
  REQUESTED: { text: '进行中', color: 'orange' },
  COMPLETED: { text: '成功', color: 'green' },
  FAILED: { text: '失败', color: 'red' },
};

const formatTime = (v?: string | null) => (v ? new Date(v).toLocaleString() : <Text type="secondary">—</Text>);

/** 主备管理页（系统管理 → 主备管理，设计 §6.4.1 / D10） */
const HaManagement: React.FC = () => {
  const [status, setStatus] = useState<HaStatus | null>(null);
  const [history, setHistory] = useState<HaFailoverHistory[]>([]);
  const [loading, setLoading] = useState(false);
  const [switching, setSwitching] = useState(false);
  const [offline, setOffline] = useState(false);   // 切主期间请求会短暂失败，标记离线并静默重试
  const timerRef = useRef<number>();

  const refresh = useCallback(async (silent: boolean) => {
    if (silent) {
      setLoading(false);
    } else {
      setLoading(true);
    }
    try {
      const [s, h] = await Promise.all([
        getHaStatus(silent),
        getHaFailoverHistory(20, silent),
      ]);
      setStatus(s);
      setHistory(h);
      setOffline(false);
    } catch {
      // 切主窗口内旧主被 scale=0，请求会失败；标记离线等下一轮自愈
      setOffline(true);
    } finally {
      if (!silent) {
        setLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    refresh(false);
    timerRef.current = window.setInterval(() => refresh(true), 10000);
    return () => {
      if (timerRef.current) {
        window.clearInterval(timerRef.current);
      }
    };
  }, [refresh]);

  const handleSwitch = () => {
    Modal.confirm({
      title: '确认切换主备？',
      icon: <SwapOutlined />,
      content: '切换期间写入会中断数秒：旧主将停止服务，新主接管后页面自动恢复。请确认当前无关键任务在执行。',
      okText: '切换为主备',
      cancelText: '取消',
      okButtonProps: { danger: true },
      onOk: async () => {
        setSwitching(true);
        try {
          const ack = await triggerHaFailover();
          Modal.success({
            title: '切换请求已提交',
            content: ack.message,
          });
          refresh(false);
        } catch {
          // 错误已在拦截器处理（如单机 compose 无主备会返回明确提示）
        } finally {
          setSwitching(false);
        }
      },
    });
  };

  const columns = [
    {
      title: '时间',
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 170,
      render: (v: string) => new Date(v).toLocaleString(),
    },
    {
      title: '触发人',
      dataIndex: 'triggeredBy',
      key: 'triggeredBy',
      width: 120,
      render: (v: string | null) => v || <Text type="secondary">—</Text>,
    },
    {
      title: '切换方向',
      key: 'roles',
      width: 160,
      render: (_: unknown, r: HaFailoverHistory) => {
        const from = ROLE_LABEL[r.fromRole || 'unknown']?.text || r.fromRole || '—';
        const to = ROLE_LABEL[r.toRole || 'unknown']?.text || r.toRole || '—';
        return (
          <Text>
            {from} → {r.toRole ? to : <Text type="secondary">待定</Text>}
          </Text>
        );
      },
    },
    {
      title: '结果',
      dataIndex: 'status',
      key: 'status',
      width: 90,
      render: (v: HaFailoverHistory['status']) => <Tag color={STATUS_META[v].color}>{STATUS_META[v].text}</Tag>,
    },
    {
      title: '耗时',
      dataIndex: 'durationSeconds',
      key: 'durationSeconds',
      width: 90,
      render: (v: number | null | undefined) => (v == null ? <Text type="secondary">—</Text> : `${v}s`),
    },
    {
      title: '说明',
      dataIndex: 'message',
      key: 'message',
      ellipsis: true,
      render: (v: string | null) => v || <Text type="secondary">—</Text>,
    },
  ];

  const tdb2LockEntries = Object.entries(status?.tdb2Lock || {});

  return (
    <div>
      <div style={{ marginBottom: 16, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <Space>
          <Button
            danger
            type="primary"
            icon={<SwapOutlined />}
            loading={switching}
            onClick={handleSwitch}
          >
            切换为主备
          </Button>
          <Button icon={<ReloadOutlined />} onClick={() => refresh(false)}>
            刷新
          </Button>
        </Space>
        {offline && (
          <Text type="warning">切主进行中，正在等待新主接管…</Text>
        )}
      </div>

      <Card title="当前节点状态" style={{ marginBottom: 16 }} loading={loading && !status}>
        <Descriptions column={2} size="small">
          <Descriptions.Item label="当前角色">
            {status ? <Tag color={ROLE_LABEL[status.role]?.color}>{ROLE_LABEL[status.role]?.text || status.role}</Tag> : '—'}
          </Descriptions.Item>
          <Descriptions.Item label="是否主节点">
            {status ? (status.active === 'true' ? <Tag color="green">是</Tag> : <Tag>否</Tag>) : '—'}
          </Descriptions.Item>
          <Descriptions.Item label="就绪">
            {status ? (status.ready ? <Tag color="green">就绪</Tag> : <Tag color="orange">未就绪</Tag>) : '—'}
          </Descriptions.Item>
          <Descriptions.Item label="心跳时间">
            {status ? formatTime(status.timestamp) : '—'}
          </Descriptions.Item>
          <Descriptions.Item label="TDB2 锁" span={2}>
            {tdb2LockEntries.length === 0
              ? <Text type="secondary">无锁文件</Text>
              : tdb2LockEntries.map(([k, v]) => (
                <Tag key={k} color={v === 'held' ? 'green' : 'orange'} style={{ marginBottom: 4 }}>
                  {k}: {v === 'held' ? '持有' : '残留(stale)'}
                </Tag>
              ))}
          </Descriptions.Item>
        </Descriptions>
      </Card>

      <Card title="切换历史">
        <Table
          rowKey="id"
          columns={columns}
          dataSource={history}
          loading={loading}
          pagination={false}
          size="small"
        />
      </Card>
    </div>
  );
};

export default HaManagement;
