import React from 'react';
import { Select, Button, Space } from 'antd';
import { HistoryOutlined } from '@ant-design/icons';
import type { DomainVersion } from '@/api/tableRelationship';

interface Props {
  domainId: string;
  versions: DomainVersion[];
  value: string | null;
  onChange: (versionId: string | null) => void;
  onCompare: () => void;
}

const VersionSelector: React.FC<Props> = ({ versions, value, onChange, onCompare }) => {
  return (
    <Space size={4}>
      <Select
        placeholder="版本"
        value={value}
        onChange={onChange}
        style={{ minWidth: 160 }}
        size="small"
        options={versions.slice().sort((a, b) => (b.versionNumber ?? 0) - (a.versionNumber ?? 0)).map(v => ({
          label: `${v.versionLabel} (${v.relationshipsCount} 关系)`,
          value: v.id,
        }))}
        notFoundContent="暂无版本"
      />
      <Button
        size="small"
        icon={<HistoryOutlined />}
        onClick={onCompare}
        disabled={versions.length < 2}
        title="对比版本"
      />
    </Space>
  );
};

export default VersionSelector;
