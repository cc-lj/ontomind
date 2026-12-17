import { useState } from 'react';
import { Table, Select, Space, Typography, Spin, Empty } from 'antd';

const { Text } = Typography;

const ROW_OPTIONS = [
  { value: 10, label: '10 行' },
  { value: 50, label: '50 行' },
  { value: 100, label: '100 行' },
  { value: 500, label: '500 行' },
  { value: 1000, label: '1000 行' },
];

interface AssetDataPreviewProps {
  sampleData: Record<string, any>[];
  loading: boolean;
}

export default function AssetDataPreview({ sampleData, loading }: AssetDataPreviewProps) {
  const [rowCount, setRowCount] = useState(100);

  if (loading) return <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>;
  if (!sampleData || sampleData.length === 0) return <Empty description="暂无数据预览" />;

  const sliced = sampleData.slice(0, rowCount);
  const allKeys = new Set<string>();
  sliced.forEach(row => Object.keys(row).forEach(k => allKeys.add(k)));
  const dynamicColumns = Array.from(allKeys).map(k => ({
    title: k,
    dataIndex: k,
    key: k,
    ellipsis: true as const,
    width: 150,
  }));

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 12 }}>
        <Space>
          <Text strong>数据预览</Text>
          <Text type="secondary">（共 {sampleData.length} 行，显示前 {sliced.length} 行）</Text>
        </Space>
        <Select
          value={rowCount}
          onChange={setRowCount}
          options={ROW_OPTIONS}
          size="small"
          style={{ width: 100 }}
        />
      </div>
      <Table
        columns={dynamicColumns}
        dataSource={sliced.map((row, i) => ({ ...row, _key: i }))}
        rowKey="_key"
        size="small"
        scroll={{ x: 'max-content' }}
        pagination={false}
      />
    </div>
  );
}
