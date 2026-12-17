import React, { useState, useMemo } from 'react';
import { Table, Tag, Progress, Space, Button, Select, InputNumber, Row, Col, Tooltip } from 'antd';
import {
  EditOutlined, DeleteOutlined, CheckOutlined,
  FilterOutlined, EyeOutlined, PlusOutlined,
} from '@ant-design/icons';
import type { DomainTable, TableRelationship } from '@/api/tableRelationship';

interface Props {
  domainId: string;
  relationships: TableRelationship[];
  domainTables: DomainTable[];
  onCreate: () => void;
  onEdit: (rel: TableRelationship) => void;
  onDelete: (id: string) => void;
  onBatchConfirm: (ids: string[]) => void;
  onBatchDelete: (ids: string[]) => void;
  onRowClick: (rel: TableRelationship) => void;
}

/**
 * 底部关系表不限制表体高度：当前页有几条就完整展示几条（默认每页 10 条，可切 20/50/100）。
 *  - 不传 scroll.y -> 表体不出现内部滚动条、分页栏紧跟最后一行，整页高度随当前页行数变化；
 *  - 也不测量表格 DOM，避免「高度 -> 内容 -> 高度」正反馈导致页面持续增长；
 *  - 「关系」列两行都做省略号截断，行高保持一行标题 + 一行联接条件的稳定高度，
 *    翻页时表格不会因为表名/联接条件长短不同而跳高跳矮；
 *  - sticky 只把 thead 拆到独立容器里吸附视口顶部，不限制表体高度。
 * 超出视口的行由窗口级滚动条滚出，滚到底可看到最后一行的分页栏。
 */

const METHOD_COLORS: Record<string, string> = {
  FOREIGN_KEY: 'green',
  COLUMN_MATCH: 'blue',
  LLM_SEMANTIC: 'gold',
  MANUAL: 'default',
};

const JOIN_TYPE_LABELS: Record<string, string> = {
  INNER_JOIN: 'INNER',
  LEFT_JOIN: 'LEFT',
  RIGHT_JOIN: 'RIGHT',
  FULL_OUTER_JOIN: 'FULL',
};

const RelationshipTable: React.FC<Props> = ({
  relationships, domainTables, onCreate, onEdit, onDelete,
  onBatchConfirm, onBatchDelete, onRowClick,
}) => {
  const [selectedRowKeys, setSelectedRowKeys] = useState<string[]>([]);
  const [filterMethod, setFilterMethod] = useState<string | null>(null);
  const [minConfidence, setMinConfidence] = useState<number | null>(null);
  // 默认每页 10 条；表体不设高度上限，每页几条就完整显示几条
  const [pageSize, setPageSize] = useState(10);
  const [currentPage, setCurrentPage] = useState(1);

  // Build table name lookup
  const tableNameMap = useMemo(() => {
    const map = new Map<string, string>();
    domainTables.forEach(t => map.set(t.id, t.tableName));
    return map;
  }, [domainTables]);

  // Filtered data
  const filteredData = useMemo(() => {
    let data = relationships;
    if (filterMethod) {
      data = data.filter(r => r.discoveryMethod === filterMethod);
    }
    if (minConfidence != null) {
      data = data.filter(r => r.confidence >= minConfidence);
    }
    // 按源表名、目标表名字母序排序，保证结果表展示稳定有序
    const srcName = (r: TableRelationship) => tableNameMap.get(r.sourceTableId) || r.sourceTableId;
    const tgtName = (r: TableRelationship) => tableNameMap.get(r.targetTableId) || r.targetTableId;
    return data.slice().sort((a, b) => {
      const c = srcName(a).localeCompare(srcName(b));
      return c !== 0 ? c : tgtName(a).localeCompare(tgtName(b));
    });
  }, [relationships, filterMethod, minConfidence, tableNameMap]);

  // Parse columns from JSON string
  const parseColumns = (jsonStr: string): string => {
    try {
      return JSON.parse(jsonStr).join(', ');
    } catch {
      return jsonStr || '';
    }
  };

  const columns = [
    {
      title: '关系',
      dataIndex: 'joinCondition',
      key: 'label',
      width: 250,
      render: (_: any, r: TableRelationship) => {
        // 两行都强制单行省略：长表名/长联接条件换行会让行高忽高忽低，翻页时整页跳高跳矮
        const label = r.semanticLabel
          || (tableNameMap.get(r.sourceTableId) || '?') + ' → ' + (tableNameMap.get(r.targetTableId) || '?');
        return (
          <div>
            <div
              title={label}
              style={{ fontWeight: 500, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}
            >
              {label}
            </div>
            <div
              title={r.joinCondition}
              style={{ fontSize: 11, color: '#999', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}
            >
              {r.joinCondition}
            </div>
          </div>
        );
      },
    },
    {
      title: '源表',
      dataIndex: 'sourceTableId',
      key: 'source',
      width: 120,
      render: (id: string) => tableNameMap.get(id) || id,
    },
    {
      title: '目标表',
      dataIndex: 'targetTableId',
      key: 'target',
      width: 120,
      render: (id: string) => tableNameMap.get(id) || id,
    },
    {
      title: '类型',
      dataIndex: 'relationshipType',
      key: 'relType',
      width: 90,
      render: (v: string) => {
        const labels: Record<string, string> = {
          ONE_TO_ONE: '1:1', ONE_TO_MANY: '1:N', MANY_TO_ONE: 'N:1', MANY_TO_MANY: 'M:N',
        };
        return <Tag>{labels[v] || v}</Tag>;
      },
    },
    {
      title: '联接',
      dataIndex: 'joinType',
      key: 'joinType',
      width: 70,
      render: (v: string) => <Tag>{JOIN_TYPE_LABELS[v] || v}</Tag>,
    },
    {
      title: '方法',
      dataIndex: 'discoveryMethod',
      key: 'method',
      width: 110,
      render: (v: string) => <Tag color={METHOD_COLORS[v] || 'default'}>{v}</Tag>,
    },
    {
      title: '置信度',
      dataIndex: 'confidence',
      key: 'confidence',
      width: 130,
      render: (v: number) => (
        <Progress
          percent={Math.round(v * 100)}
          size="small"
          strokeColor={v >= 0.8 ? '#52c41a' : v >= 0.6 ? '#faad14' : '#ff4d4f'}
          format={(p) => `${p}%`}
        />
      ),
    },
    {
      title: '操作',
      key: 'actions',
      width: 100,
      render: (_: any, r: TableRelationship) => (
        <Space size="small">
          <Tooltip title="查看/编辑">
            <Button type="text" size="small" icon={<EyeOutlined />} onClick={() => onRowClick(r)} />
          </Tooltip>
          <Tooltip title="编辑">
            <Button type="text" size="small" icon={<EditOutlined />} onClick={() => onEdit(r)} />
          </Tooltip>
          <Tooltip title="删除">
            <Button type="text" size="small" danger icon={<DeleteOutlined />} onClick={() => onDelete(r.id)} />
          </Tooltip>
        </Space>
      ),
    },
  ];

  return (
    // 自然高度：筛选栏 + 表头 + 表体窗口 + 分页，不设固定 height / overflow，
    // 避免面板内部再出现第二条滚动条；超出视口的部分交给整页滚动条。
    <div style={{ padding: 8 }}>
      {/* Filter Bar */}
      <Row gutter={[8, 8]} style={{ marginBottom: 8, flexShrink: 0 }} align="middle">
        <Col>
          <Tooltip title={domainTables.length < 2 ? '至少需要 2 张表才能新增关系' : '新增一条多表关系'}>
            <Button type="primary" size="small" icon={<PlusOutlined />} onClick={onCreate} disabled={domainTables.length < 2}>
              新增关系
            </Button>
          </Tooltip>
        </Col>
        <Col>
          <Select
            placeholder="发现方法"
            value={filterMethod}
            onChange={setFilterMethod}
            allowClear
            size="small"
            style={{ width: 130 }}
            options={[
              { label: 'FOREIGN_KEY', value: 'FOREIGN_KEY' },
              { label: 'COLUMN_MATCH', value: 'COLUMN_MATCH' },
              { label: 'LLM_SEMANTIC', value: 'LLM_SEMANTIC' },
              { label: 'MANUAL', value: 'MANUAL' },
            ]}
          />
        </Col>
        <Col>
          <InputNumber
            placeholder="最低置信度"
            value={minConfidence}
            onChange={v => setMinConfidence(v)}
            min={0}
            max={1}
            step={0.1}
            size="small"
            style={{ width: 100 }}
          />
        </Col>
        <Col flex="auto" />
        {selectedRowKeys.length > 0 && (
          <Col>
            <Space size={4}>
              <Button size="small" icon={<CheckOutlined />} onClick={() => { onBatchConfirm(selectedRowKeys); setSelectedRowKeys([]); }}>
                确认 ({selectedRowKeys.length})
              </Button>
              <Button size="small" danger onClick={() => { onBatchDelete(selectedRowKeys); setSelectedRowKeys([]); }}>
                删除 ({selectedRowKeys.length})
              </Button>
            </Space>
          </Col>
        )}
      </Row>

      <Table
        dataSource={filteredData}
        columns={columns}
        rowKey="id"
        size="small"
        pagination={{
          pageSize,
          current: currentPage,
          size: 'small',
          showSizeChanger: true,
          showTotal: (t) => `共 ${t} 个关系`,
          onChange: (page, size) => {
            setCurrentPage(page);
            setPageSize(size);
          },
        }}
        // 表头吸附在视口顶部：滚动到表格下半部分时列名仍可见。
        // 不传 scroll.y，所以表体不会被限高，只是把 thead 拆到独立容器里做 position:sticky。
        // 需要外层 Content 不是滚动容器（MainLayout 已对该路由放开 overflow），否则不生效。
        sticky={{ offsetHeader: 0 }}
        // 只设横向滚动；不设 y：表体不限高，当前页几条就完整显示几条，分页栏紧跟最后一行
        scroll={{ x: 1000 }}
        rowSelection={{
          selectedRowKeys,
          onChange: keys => setSelectedRowKeys(keys as string[]),
        }}
        onRow={(record) => ({
          style: { cursor: 'pointer' },
          onDoubleClick: () => onRowClick(record),
        })}
        locale={{ emptyText: '暂无关系，请引入数据源后点击"自动发现"' }}
      />
    </div>
  );
};

export default RelationshipTable;
