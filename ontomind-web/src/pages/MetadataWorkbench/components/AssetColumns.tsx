import { useState } from 'react';
import { Table, Tag, Input, Button, Space, Spin, Empty, Popover } from 'antd';
import { PlusOutlined } from '@ant-design/icons';
import type { AssetColumn } from '../types';

interface AssetColumnsProps {
  columns: AssetColumn[];
  loading: boolean;
}

/** 内联标签编辑器 */
function TagCell({ tags, onChange }: { tags: string[]; onChange: (tags: string[]) => void }) {
  const [input, setInput] = useState('');

  const addTag = () => {
    const v = input.trim();
    if (v && !tags.includes(v)) {
      onChange([...tags, v]);
      setInput('');
    }
  };

  return (
    <div>
      {tags.map((t, i) => (
        <Tag
          key={i}
          closable
          color="blue"
          style={{ marginBottom: 4 }}
          onClose={() => onChange(tags.filter((_, idx) => idx !== i))}
        >
          {t}
        </Tag>
      ))}
      <Space style={{ marginTop: 4 }}>
        <Input
          size="small"
          placeholder="新标签"
          value={input}
          onChange={e => setInput(e.target.value)}
          onPressEnter={addTag}
          style={{ width: 100 }}
        />
        <Button size="small" type="dashed" icon={<PlusOutlined />} onClick={addTag}>
          添加
        </Button>
      </Space>
    </div>
  );
}

export default function AssetColumns({ columns, loading }: AssetColumnsProps) {
  if (loading) return <div style={{ textAlign: 'center', padding: 40 }}><Spin /></div>;
  if (!columns || columns.length === 0) return <Empty description="暂无列信息" />;

  const tableColumns = [
    { title: '列名', dataIndex: 'name', key: 'name', width: 200, ellipsis: true as const },
    { title: '类型', dataIndex: 'type', key: 'type', width: 120 },
    { title: '注释', dataIndex: 'comment', key: 'comment', ellipsis: true as const },
    {
      title: '标签',
      dataIndex: 'tags',
      key: 'tags',
      width: 300,
      render: (_tags: string[], record: AssetColumn, index: number) => (
        <TagCell
          tags={record.tags || []}
          onChange={(newTags) => {
            // eslint-disable-next-line no-param-reassign
            record.tags = newTags;
          }}
        />
      ),
    },
  ];

  return (
    <Table
      columns={tableColumns}
      dataSource={columns.map((c, i) => ({ ...c, key: i }))}
      size="small"
      pagination={false}
      scroll={{ x: 800 }}
    />
  );
}
