import React, { useRef, useState } from 'react';
import ReactDOM from 'react-dom/client';
import { TreeSelect, Typography } from 'antd';

const { Title, Text } = Typography;

const folderA = Array.from({ length: 200 }, (_, i) => ({
  title: `租户A-文件${String(i + 1).padStart(3, '0')}.xlsx`,
  value: `a${i}`,
  key: `a${i}`,
}));
const folderB = Array.from({ length: 8 }, (_, i) => ({
  title: `租户B-文件${String(i + 1).padStart(2, '0')}.csv`,
  value: `b${i}`,
  key: `b${i}`,
}));
const treeData = [
  { title: '租户A', value: '__folder_A', key: '__folder_A', selectable: false, children: folderA },
  { title: '租户B', value: '__folder_B', key: '__folder_B', selectable: false, children: folderB },
];
const allFolderKeys = ['__folder_A', '__folder_B'];

function DemoSelect() {
  const ref = useRef<React.ElementRef<typeof TreeSelect>>(null);
  // 预选一个深处文件，验证重开下拉能定位到它
  const [value, setValue] = useState<string[]>(['a180']);
  const [expandedKeys, setExpandedKeys] = useState<(string | number)[]>([]);

  const handleDropdownVisibleChange = (open: boolean) => {
    if (!open || value.length === 0) return;
    const next = new Set(expandedKeys);
    allFolderKeys.forEach((k) => next.add(k));
    setExpandedKeys(Array.from(next));
    setTimeout(() => {
      ref.current?.scrollTo({ key: value[0], align: 'auto' });
    }, 300);
  };

  return (
    <TreeSelect
      ref={ref}
      showSearch
      multiple
      style={{ width: 430 }}
      value={value}
      onChange={(v) => setValue(Array.isArray(v) ? (v as string[]) : [])}
      treeNodeFilterProp="title"
      treeData={treeData}
      treeExpandedKeys={expandedKeys}
      onTreeExpand={(keys) => setExpandedKeys(keys)}
      onSearch={(v) => {
        if (String(v || '').length > 0) {
          setExpandedKeys((prev) => Array.from(new Set([...prev, ...allFolderKeys])));
        }
      }}
      treeExpandAction="click"
      onDropdownVisibleChange={handleDropdownVisibleChange}
      listHeight={300}
      popupClassName="demo-popup"
    />
  );
}

function App() {
  return (
    <div style={{ padding: 32, fontFamily: 'Segoe UI, Microsoft YaHei, sans-serif' }}>
      <Title level={4}>导入数据 · 虚拟滚动下定位已选文件 演示</Title>
      <Text type="secondary">预选深处文件 a180，打开下拉应定位到它（虚拟滚动未关闭）。</Text>
      <div style={{ marginTop: 16, width: 430 }}>
        <DemoSelect />
      </div>
    </div>
  );
}

ReactDOM.createRoot(document.getElementById('root')!).render(<App />);
