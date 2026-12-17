import React, { useState, useEffect, useCallback } from 'react';
import {
  Modal, Table, Tag, Popconfirm, Button, Space, Typography, message, Empty,
} from 'antd';
import { DeleteOutlined, UndoOutlined, ReloadOutlined } from '@ant-design/icons';
import {
  listVersions, deleteVersion, rollbackVersion, type DomainVersion,
} from '@/api/tableRelationship';

const { Text } = Typography;

const TRIGGER_META: Record<string, { label: string; color: string }> = {
  AUTO_DISCOVER: { label: '自动发现', color: 'blue' },
  MANUAL_SAVE: { label: '手动保存', color: 'green' },
  YAML_IMPORT: { label: '导入YAML', color: 'orange' },
  ROLLBACK: { label: '回滚', color: 'purple' },
};

const formatDate = (dateStr?: string) => {
  if (!dateStr) return '-';
  const d = new Date(dateStr);
  const p = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
};

interface Props {
  open: boolean;
  domainId: string;
  onClose: () => void;
  /** 版本列表发生变化（删除/回滚）后通知父组件刷新 */
  onChanged: () => void;
}

const VersionManagementModal: React.FC<Props> = ({ open, domainId, onClose, onChanged }) => {
  const [versions, setVersions] = useState<DomainVersion[]>([]);
  const [loading, setLoading] = useState(false);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const vs = await listVersions(domainId);
      setVersions(vs.slice().sort((a, b) => (b.versionNumber ?? 0) - (a.versionNumber ?? 0)));
    } catch (e: any) {
      message.error('加载版本失败: ' + (e?.message || e));
    } finally {
      setLoading(false);
    }
  }, [domainId]);

  useEffect(() => {
    if (open && domainId) load();
  }, [open, domainId, load]);

  const latestId = versions.length > 0 ? versions[0].id : null;

  const handleDelete = async (v: DomainVersion) => {
    try {
      await deleteVersion(domainId, v.id);
      message.success('版本已删除');
      await load();
      onChanged();
    } catch (e: any) {
      message.error('删除失败: ' + (e?.message || e));
    }
  };

  const handleRollback = async (v: DomainVersion) => {
    try {
      await rollbackVersion(domainId, v.id);
      message.success('已回滚至 ' + v.versionLabel);
      await load();
      onChanged();
    } catch (e: any) {
      message.error('回滚失败: ' + (e?.message || e));
    }
  };

  const columns = [
    {
      title: '版本号',
      dataIndex: 'versionNumber',
      key: 'versionNumber',
      width: 80,
      render: (n: number) => `v${n}`,
    },
    {
      title: '版本标签',
      dataIndex: 'versionLabel',
      key: 'versionLabel',
      render: (label: string, record: DomainVersion) => (
        <Space size={6}>
          <Text>{label}</Text>
          {record.id === latestId && <Tag color="cyan" style={{ margin: 0 }}>最新</Tag>}
        </Space>
      ),
    },
    {
      title: '触发方式',
      dataIndex: 'triggerType',
      key: 'triggerType',
      width: 110,
      render: (t: string) => {
        const meta = TRIGGER_META[t] || { label: t, color: 'default' };
        return <Tag color={meta.color}>{meta.label}</Tag>;
      },
    },
    {
      title: '关系数',
      dataIndex: 'relationshipsCount',
      key: 'relationshipsCount',
      width: 80,
      align: 'center' as const,
    },
    {
      title: '创建时间',
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 160,
      render: formatDate,
    },
    {
      title: '操作',
      key: 'actions',
      width: 160,
      render: (_: any, record: DomainVersion) => (
        <Space size={0}>
          <Popconfirm
            title="回滚到此版本？"
            description="将用该版本快照覆盖当前关系，并生成一个新的回滚版本。"
            okText="回滚"
            cancelText="取消"
            onConfirm={() => handleRollback(record)}
            disabled={record.id === latestId}
          >
            <Button
              type="text"
              size="small"
              icon={<UndoOutlined />}
              disabled={record.id === latestId}
              title={record.id === latestId ? '当前即为最新版本' : '回滚'}
            >
              回滚
            </Button>
          </Popconfirm>
          <Popconfirm
            title="删除此版本？"
            description="仅删除版本快照，不会删除领域内的关系。此操作不可撤销。"
            okText="删除"
            cancelText="取消"
            okButtonProps={{ danger: true }}
            onConfirm={() => handleDelete(record)}
          >
            <Button type="text" size="small" danger icon={<DeleteOutlined />}>
              删除
            </Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  return (
    <Modal
      title="版本管理"
      open={open}
      onCancel={onClose}
      footer={null}
      width={820}
      destroyOnClose
    >
      <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <Text type="secondary" style={{ fontSize: 12 }}>
          共 {versions.length} 个版本快照，可回滚或删除历史版本。
        </Text>
        <Button size="small" icon={<ReloadOutlined />} onClick={load} loading={loading}>
          刷新
        </Button>
      </div>
      <Table
        dataSource={versions}
        columns={columns}
        rowKey="id"
        size="small"
        loading={loading}
        pagination={false}
        locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无版本" /> }}
        scroll={{ y: 420 }}
      />
    </Modal>
  );
};

export default VersionManagementModal;
