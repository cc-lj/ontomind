import { Descriptions, Spin, Empty } from 'antd';
import type { KeyValuePair } from '../types';

interface AssetPropertiesProps {
  properties: KeyValuePair[];
  loading: boolean;
}

export default function AssetProperties({ properties, loading }: AssetPropertiesProps) {
  if (loading) return <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>;
  if (!properties || properties.length === 0) return <Empty description="暂无属性信息" />;

  return (
    <Descriptions bordered size="small" column={1}>
      {properties.map((p, i) => (
        <Descriptions.Item key={i} label={p.key}>
          {p.value || <span style={{ color: '#ccc' }}>—</span>}
        </Descriptions.Item>
      ))}
    </Descriptions>
  );
}
