import { useState, useCallback, useRef } from 'react';
import { Input, List, Card, Tag, Typography, Spin } from 'antd';
import { SearchOutlined } from '@ant-design/icons';
import { searchMdpAssets } from '@/api/mdp';
import type { SearchResult } from '../types';

const { Text } = Typography;

const TYPE_LABELS: Record<string, string> = {
  table: '表',
  object_type: '类',
  link_type: '链接',
  rule: '规则',
  knowledge_base: '知识库',
};

interface SearchBarProps {
  onSelect: (key: string) => void;
  onTreeSearch: (keyword: string) => void;
}

export default function SearchBar({ onSelect, onTreeSearch }: SearchBarProps) {
  const [value, setValue] = useState('');
  const [results, setResults] = useState<SearchResult[]>([]);
  const [searching, setSearching] = useState(false);
  const [showDropdown, setShowDropdown] = useState(false);
  const timerRef = useRef<ReturnType<typeof setTimeout>>();

  const handleChange = useCallback((e: React.ChangeEvent<HTMLInputElement>) => {
    const v = e.target.value;
    setValue(v);

    // 客户端树过滤
    onTreeSearch(v);

    // 后端全文搜索（debounce 300ms）
    if (timerRef.current) clearTimeout(timerRef.current);
    if (!v.trim() || v.trim().length < 2) {
      setResults([]);
      setShowDropdown(false);
      return;
    }

    setSearching(true);
    timerRef.current = setTimeout(async () => {
      try {
        const res = await searchMdpAssets(v.trim());
        const data = (res.data as any)?.data || (res.data as any)?.results || [];
        const items: SearchResult[] = (Array.isArray(data) ? data : []).map((item: any) => ({
          key: item.key || `mdp|${item.namespace || ''}|${item.name || item.table_name || ''}`,
          name: item.name || item.table_name || item.display || '',
          type: item.type || 'table',
          source: item.source || 'mdp',
          catalogName: item.catalog || '',
          schemaName: item.namespace || item.schema || '',
        }));
        setResults(items.slice(0, 20));
        setShowDropdown(items.length > 0);
      } catch {
        setResults([]);
        setShowDropdown(false);
      } finally {
        setSearching(false);
      }
    }, 300);
  }, [onTreeSearch]);

  const handleSelect = useCallback((item: SearchResult) => {
    setShowDropdown(false);
    setValue(item.name);
    onSelect(item.key);
  }, [onSelect]);

  const handleFocus = useCallback(() => {
    if (results.length > 0) setShowDropdown(true);
  }, [results]);

  return (
    <div style={{ position: 'relative', marginBottom: 12 }}>
      <Input
        prefix={<SearchOutlined />}
        placeholder="搜索资产..."
        value={value}
        onChange={handleChange}
        onFocus={handleFocus}
        onBlur={() => setTimeout(() => setShowDropdown(false), 200)}
        allowClear
      />
      {showDropdown && (
        <Card
          size="small"
          style={{
            position: 'absolute', top: 36, left: 0, right: 0, zIndex: 1050,
            maxHeight: 320, overflow: 'auto', boxShadow: '0 2px 8px rgba(0,0,0,0.15)',
          }}
          styles={{ body: { padding: 0 } }}
        >
          {searching ? (
            <div style={{ textAlign: 'center', padding: 16 }}><Spin size="small" /></div>
          ) : (
            <List
              size="small"
              dataSource={results}
              renderItem={(item) => (
                <List.Item
                  style={{ cursor: 'pointer', padding: '8px 12px' }}
                  onMouseDown={() => handleSelect(item)}
                >
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, width: '100%' }}>
                    <Text strong>{item.name}</Text>
                    {item.type && (
                      <Tag style={{ marginLeft: 'auto', fontSize: 11 }}>
                        {TYPE_LABELS[item.type] || item.type}
                      </Tag>
                    )}
                    {item.catalogName && (
                      <Text type="secondary" style={{ fontSize: 11 }}>{item.catalogName}</Text>
                    )}
                  </div>
                </List.Item>
              )}
            />
          )}
        </Card>
      )}
    </div>
  );
}
