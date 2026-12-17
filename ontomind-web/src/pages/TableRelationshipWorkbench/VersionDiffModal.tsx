import React, { useState } from 'react';
import { Modal, Select, Table, Tag, Space, Typography, message, Spin } from 'antd';
import { diffVersions, listVersions, type DomainVersion, type VersionDiffResult } from '@/api/tableRelationship';

const { Text } = Typography;

interface Props {
  open: boolean;
  domainId: string;
  onClose: () => void;
}

const VersionDiffModal: React.FC<Props> = ({ open, domainId, onClose }) => {
  const [versions, setVersions] = useState<DomainVersion[]>([]);
  const [versionA, setVersionA] = useState<string | null>(null);
  const [versionB, setVersionB] = useState<string | null>(null);
  const [diffResult, setDiffResult] = useState<VersionDiffResult | null>(null);
  const [loading, setLoading] = useState(false);

  React.useEffect(() => {
    if (open && domainId) {
      listVersions(domainId).then(vs => setVersions(vs.slice().sort((a, b) => (b.versionNumber ?? 0) - (a.versionNumber ?? 0)))).catch(() => {});
    }
  }, [open, domainId]);

  const handleCompare = async () => {
    if (!versionA || !versionB) return;
    setLoading(true);
    try {
      const result = await diffVersions(domainId, versionA, versionB);
      setDiffResult(result);
    } catch (e: any) {
      message.error('对比失败: ' + (e?.message || e));
    } finally {
      setLoading(false);
    }
  };

  const addedCols = [
    { title: '关系名', dataIndex: 'semanticLabel', key: 'label', render: (_: any, r: any) => r.semanticLabel || r.joinCondition || '-' },
    { title: '联接', dataIndex: 'joinCondition', key: 'cond' },
    { title: '方法', dataIndex: 'discoveryMethod', key: 'method', render: (v: string) => <Tag>{v}</Tag> },
    { title: '置信度', dataIndex: 'confidence', key: 'conf', render: (v: number) => v?.toFixed(2) },
  ];

  return (
    <Modal
      title="版本对比"
      open={open}
      onCancel={onClose}
      width={900}
      footer={null}
      destroyOnClose
    >
      <Space style={{ marginBottom: 16 }}>
        <Select
          placeholder="版本 A"
          value={versionA}
          onChange={setVersionA}
          style={{ minWidth: 180 }}
          options={versions.map(v => ({ label: v.versionLabel, value: v.id }))}
        />
        <Text>vs</Text>
        <Select
          placeholder="版本 B"
          value={versionB}
          onChange={setVersionB}
          style={{ minWidth: 180 }}
          options={versions.map(v => ({ label: v.versionLabel, value: v.id }))}
        />
        <button onClick={handleCompare} disabled={!versionA || !versionB} style={{ padding: '4px 15px' }}>
          对比
        </button>
      </Space>

      {loading && <Spin />}

      {diffResult && (
        <>
          {diffResult.diff.added.length > 0 && (
            <div style={{ marginBottom: 12 }}>
              <Text type="success" strong>新增 ({diffResult.diff.added.length})</Text>
              <Table dataSource={diffResult.diff.added.slice().sort((a: any, b: any) => String(a.semanticLabel || '').localeCompare(String(b.semanticLabel || '')))} columns={addedCols} rowKey="id" size="small" pagination={false} />
            </div>
          )}
          {diffResult.diff.removed.length > 0 && (
            <div style={{ marginBottom: 12 }}>
              <Text type="danger" strong>删除 ({diffResult.diff.removed.length})</Text>
              <Table dataSource={diffResult.diff.removed.slice().sort((a: any, b: any) => String(a.semanticLabel || '').localeCompare(String(b.semanticLabel || '')))} columns={addedCols} rowKey="id" size="small" pagination={false} />
            </div>
          )}
          {diffResult.diff.modified.length > 0 && (
            <div>
              <Text type="warning" strong>修改 ({diffResult.diff.modified.length})</Text>
              {diffResult.diff.modified.map((m, i) => (
                <div key={i} style={{ marginBottom: 8, padding: 8, background: '#fffbe6', borderRadius: 4 }}>
                  <Text>{m.before.joinCondition} → {m.after.joinCondition}</Text>
                </div>
              ))}
            </div>
          )}
          {diffResult.diff.added.length === 0 && diffResult.diff.removed.length === 0 && diffResult.diff.modified.length === 0 && (
            <Text type="secondary">两个版本无差异</Text>
          )}
        </>
      )}
    </Modal>
  );
};

export default VersionDiffModal;
