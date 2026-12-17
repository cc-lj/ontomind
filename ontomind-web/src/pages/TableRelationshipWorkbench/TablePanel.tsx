import React, { useState, useEffect, useCallback, useMemo } from 'react';
import { Button, Space, message, Spin, Modal, Empty, Tooltip, Tag, Checkbox, Select, Divider, Input } from 'antd';
import { PlusOutlined, DatabaseOutlined, TableOutlined, DeleteOutlined, ReloadOutlined, SearchOutlined } from '@ant-design/icons';
import { getDataSourceList, discoverTables } from '@/api/datasource';
import { importTables, removeTable, type DomainTable } from '@/api/tableRelationship';

interface TableEntry {
  id: string;
  dsName: string;
  dsId: string;
  fullName: string; // schema.tableName or tableName
  schemaName?: string;
  tableName: string;
}

interface Props {
  domainId: string;
  tables: DomainTable[];
  onTablesChange: () => void;
  style?: React.CSSProperties;
}

const TablePanel: React.FC<Props> = ({ domainId, tables, onTablesChange, style }) => {
  const [loading, setLoading] = useState(false);
  const [dsNameMap, setDsNameMap] = useState<Map<string, string>>(new Map());
  const [dsModalOpen, setDsModalOpen] = useState(false);

  // Build datasource name cache
  const loadDsNames = useCallback(async () => {
    setLoading(true);
    try {
      const result: any = await getDataSourceList({ page: 0, size: 200 });
      const datasources = Array.isArray(result) ? result : (result?.content || []);
      const map = new Map<string, string>();
      datasources.forEach((ds: any) => map.set(ds.id, ds.name || ds.id));
      setDsNameMap(map);
    } catch {
      // ignore
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => { if (domainId) loadDsNames(); }, [domainId]);

  // Build flat table entries with datasource name
  const tableEntries: TableEntry[] = useMemo(() => {
    const entries = tables.map(t => {
      const dsName = dsNameMap.get(t.datasourceId) || t.datasourceId;
      const fullName = t.schemaName ? `${t.schemaName}.${t.tableName}` : t.tableName;
      return {
        id: t.id,
        dsName,
        dsId: t.datasourceId,
        fullName,
        schemaName: t.schemaName,
        tableName: t.tableName,
      };
    });
    return entries.sort((a, b) => a.fullName.localeCompare(b.fullName));
  }, [tables, dsNameMap]);

  const [collapsedDs, setCollapsedDs] = useState<Set<string>>(new Set());

  const handleRemoveTable = async (tableId: string) => {
    try {
      await removeTable(domainId, tableId);
      message.success('表已移除');
      onTablesChange();
    } catch (e: any) {
      message.error('移除失败: ' + (e?.message || e));
    }
  };

  // 删除整个数据源下的所有表
  const handleRemoveDatasource = (dsId: string, dsName: string, count: number) => {
    Modal.confirm({
      title: `移除数据源「${dsName}」`,
      content: `将移除该数据源下的全部 ${count} 张表，是否继续？`,
      okText: '确认移除',
      okType: 'danger',
      cancelText: '取消',
      onOk: async () => {
        const dsTables = tableEntries.filter(t => t.dsId === dsId);
        let ok = 0, fail = 0;
        for (const t of dsTables) {
          try {
            await removeTable(domainId, t.id);
            ok++;
          } catch { fail++; }
        }
        if (fail === 0) message.success(`已移除「${dsName}」下 ${ok} 张表`);
        else message.warning(`移除完成：成功 ${ok}，失败 ${fail}`);
        onTablesChange();
      },
    });
  };

  // Group tables by datasource
  const dsGroups = useMemo(() => {
    const map = new Map<string, { dsName: string; tables: TableEntry[] }>();
    tableEntries.forEach(t => {
      const g = map.get(t.dsId) || { dsName: t.dsName, tables: [] };
      g.tables.push(t);
      map.set(t.dsId, g);
    });
    return Array.from(map.entries())
      .map(([dsId, info]) => ({ dsId, ...info }))
      .sort((a, b) => a.dsName.localeCompare(b.dsName));
  }, [tableEntries]);

  // Discovery method legend
  const legend = [
    { color: '#52c41a', label: 'FK' },
    { color: '#1890ff', label: 'Column Match' },
    { color: '#faad14', label: 'LLM' },
    { color: '#d9d9d9', label: 'Manual' },
  ];

  return (
    <div style={{ ...style, padding: '8px 0', display: 'flex', flexDirection: 'column' }}>
      <div style={{ padding: '0 12px 8px', borderBottom: '1px solid #f0f0f0', display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexShrink: 0 }}>
        <span style={{ fontWeight: 500, fontSize: 13 }}>领域数据 ({tables.length})</span>
        <Space size={4}>
          <Button type="text" size="small" icon={<ReloadOutlined />} onClick={loadDsNames} />
          <Button
            type="primary"
            size="small"
            icon={<PlusOutlined />}
            onClick={() => setDsModalOpen(true)}
          >
            引入数据源
          </Button>
        </Space>
      </div>

      <div style={{ flex: 1, overflow: 'auto', padding: '4px 12px' }}>
        {loading ? <Spin size="small" /> : tables.length === 0 ? (
          <Empty description="暂无表" image={Empty.PRESENTED_IMAGE_SIMPLE} />
        ) : (
          <>
            {/* Grouped by datasource */}
            {dsGroups.map(group => {
              const isCollapsed = collapsedDs.has(group.dsId);
              return (
                <div key={group.dsId} style={{ marginBottom: 2 }}>
                  {/* Datasource header */}
                  <div style={{
                    display: 'flex', alignItems: 'center', justifyContent: 'space-between',
                    padding: '4px 6px', background: '#f5f5f5', borderRadius: 4,
                    cursor: 'pointer',
                  }}
                    onClick={() => {
                      setCollapsedDs(prev => {
                        const next = new Set(prev);
                        if (next.has(group.dsId)) next.delete(group.dsId);
                        else next.add(group.dsId);
                        return next;
                      });
                    }}
                  >
                    <span style={{ fontSize: 12, display: 'flex', alignItems: 'center', gap: 4 }}>
                      <span style={{
                        display: 'inline-block', transition: 'transform 0.2s',
                        transform: isCollapsed ? 'rotate(-90deg)' : 'rotate(0deg)',
                        fontSize: 10,
                      }}>▼</span>
                      <DatabaseOutlined style={{ color: '#1677ff', fontSize: 11 }} />
                      <span style={{ fontWeight: 500 }}>{group.dsName}</span>
                      <Tag style={{ margin: 0, fontSize: 10, lineHeight: '16px' }}>{group.tables.length} 表</Tag>
                    </span>
                    <Tooltip title={`移除「${group.dsName}」下所有表`}>
                      <Button
                        type="text"
                        size="small"
                        danger
                        icon={<DeleteOutlined style={{ fontSize: 10 }} />}
                        onClick={(e) => { e.stopPropagation(); handleRemoveDatasource(group.dsId, group.dsName, group.tables.length); }}
                      />
                    </Tooltip>
                  </div>
                  {/* Table list (collapsible) */}
                  {!isCollapsed && (
                    <div style={{ paddingLeft: 12 }}>
                      {group.tables.map(t => (
                        <div key={t.id} style={{
                          display: 'flex', alignItems: 'center', justifyContent: 'space-between',
                          padding: '2px 4px', borderBottom: '1px solid #fafafa',
                        }}>
                          <span style={{ fontSize: 12, display: 'flex', alignItems: 'center', gap: 4, overflow: 'hidden' }}>
                            <TableOutlined style={{ color: '#999', fontSize: 10, flexShrink: 0 }} />
                            <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                              {t.fullName}
                            </span>
                          </span>
                          <Tooltip title="从领域移除">
                            <Button
                              type="text"
                              size="small"
                              danger
                              icon={<DeleteOutlined style={{ fontSize: 10 }} />}
                              onClick={(e) => { e.stopPropagation(); handleRemoveTable(t.id); }}
                            />
                          </Tooltip>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              );
            })}
          </>
        )}
      </div>

      {/* Legend */}
      <div style={{ padding: '8px 12px', borderTop: '1px solid #f0f0f0' }}>
        <div style={{ fontSize: 11, color: '#999', marginBottom: 4 }}>发现方法图例</div>
        {legend.map(l => (
          <div key={l.label} style={{ display: 'flex', alignItems: 'center', gap: 4, marginBottom: 2 }}>
            <span style={{ width: 10, height: 10, borderRadius: '50%', background: l.color, display: 'inline-block' }} />
            <span style={{ fontSize: 11 }}>{l.label}</span>
          </div>
        ))}
      </div>

      {/* Import Tables Modal */}
      <DataSourceTableModal
        open={dsModalOpen}
        domainId={domainId}
        existingTables={tables}
        onClose={() => setDsModalOpen(false)}
        onImported={onTablesChange}
      />
    </div>
  );
};

// ------ DataSource Table Modal (Dropdown + Checkbox List) ------

interface TableItem {
  key: string;
  schema: string | undefined;
  tableName: string;
  fullName: string;
}

interface DsSelection {
  tables: Set<string>; // set of table keys
  tableList: TableItem[]; // cached table list
}

const DataSourceTableModal: React.FC<{
  open: boolean;
  domainId: string;
  existingTables: DomainTable[];
  onClose: () => void;
  onImported: () => void;
}> = ({ open, domainId, existingTables, onClose, onImported }) => {
  const [dsList, setDsList] = useState<any[]>([]);
  const [dsOptions, setDsOptions] = useState<{ value: string; label: string }[]>([]);
  const [selectedDsId, setSelectedDsId] = useState<string | undefined>(undefined);
  const [currentTables, setCurrentTables] = useState<TableItem[]>([]);
  const [currentLoading, setCurrentLoading] = useState(false);
  const [importing, setImporting] = useState(false);
  const [loadingDs, setLoadingDs] = useState(false);
  const [tableFilter, setTableFilter] = useState('');

  // 每个数据源的选择状态: dsId -> DsSelection
  const [selectionMap, setSelectionMap] = useState<Map<string, DsSelection>>(new Map());

  // 初始化：加载数据源列表
  useEffect(() => {
    if (!open) return;
    setLoadingDs(true);
    setSelectedDsId(undefined);
    setCurrentTables([]);
    setTableFilter('');
    setSelectionMap(new Map());

    (async () => {
      try {
        const r: any = await getDataSourceList({ page: 0, size: 200 });
        const list = Array.isArray(r) ? r : (r?.content || []);
        setDsList(list);
        setDsOptions(list.map((ds: any) => ({ value: ds.id, label: ds.name || ds.id }))
          .sort((a: any, b: any) => a.label.localeCompare(b.label)));
      } catch { /* ignore */ }
      finally { setLoadingDs(false); }
    })();
  }, [open]);

  // 已导入表的 key 集合（用于灰显）
  const existingKeySet = useMemo(() => {
    const s = new Set<string>();
    existingTables.forEach(t => {
      const schema = t.schemaName || undefined;
      const tName = t.tableName;
      s.add(`${t.datasourceId}/${schema ? schema + '.' : ''}${tName}`);
    });
    return s;
  }, [existingTables]);

  // 切换数据源时，加载表列表
  const handleDsChange = useCallback(async (dsId: string) => {
    setSelectedDsId(dsId);
    setTableFilter('');
    setCurrentLoading(true);
    try {
      const tables: any[] = (await discoverTables(dsId).catch(() => [])) || [];
      const items: TableItem[] = tables.map((t: any) => {
        const schema = t.schema || undefined;
        const tName = t.tableName || t.name;
        return {
          key: `${dsId}/${schema ? schema + '.' : ''}${tName}`,
          schema,
          tableName: tName,
          fullName: schema ? `${schema}.${tName}` : tName,
        };
      }).sort((a, b) => a.fullName.localeCompare(b.fullName));
      setCurrentTables(items);
      // 恢复该数据源之前的选择状态
      setSelectionMap(prev => {
        if (!prev.has(dsId)) {
          const next = new Map(prev);
          next.set(dsId, { tables: new Set(), tableList: items });
          return next;
        }
        // 更新缓存的表列表
        const next = new Map(prev);
        const existing = next.get(dsId)!;
        next.set(dsId, { ...existing, tableList: items });
        return next;
      });
    } catch {
      setCurrentTables([]);
    } finally {
      setCurrentLoading(false);
    }
  }, []);

  // 切换单张表的选中状态
  const handleTableToggle = useCallback((dsId: string, tableKey: string, checked: boolean) => {
    setSelectionMap(prev => {
      const next = new Map(prev);
      const ds = next.get(dsId);
      if (!ds) {
        if (checked) {
          next.set(dsId, { tables: new Set([tableKey]), tableList: currentTables });
        }
        return next;
      }
      const newTables = new Set(ds.tables);
      if (checked) {
        newTables.add(tableKey);
      } else {
        newTables.delete(tableKey);
      }
      next.set(dsId, { ...ds, tables: newTables });
      return next;
    });
  }, [currentTables]);

  // 当前数据源表列表（按搜索词过滤）
  const filteredTables = useMemo(() => {
    const q = tableFilter.trim().toLowerCase();
    if (!q) return currentTables;
    return currentTables.filter(t => t.fullName.toLowerCase().includes(q));
  }, [currentTables, tableFilter]);

  // 全选当前数据源的表（作用于过滤后的列表）
  const handleSelectAllCurrentDs = useCallback((checked: boolean) => {
    if (!selectedDsId) return;
    setSelectionMap(prev => {
      const next = new Map(prev);
      if (checked) {
        const allKeys = filteredTables.filter(t => !existingKeySet.has(t.key)).map(t => t.key);
        next.set(selectedDsId, { tables: new Set(allKeys), tableList: currentTables });
      } else {
        next.set(selectedDsId, { tables: new Set(), tableList: currentTables });
      }
      return next;
    });
  }, [selectedDsId, filteredTables, currentTables, existingKeySet]);

  // 当前过滤后可选表数量（排除已导入的）
  const filteredSelectableCount = useMemo(() => {
    return filteredTables.filter(t => !existingKeySet.has(t.key)).length;
  }, [filteredTables, existingKeySet]);

  // 当前过滤后已选表数量
  const filteredSelectedCount = useMemo(() => {
    if (!selectedDsId) return 0;
    const sel = selectionMap.get(selectedDsId)?.tables;
    if (!sel) return 0;
    return filteredTables.filter(t => !existingKeySet.has(t.key) && sel.has(t.key)).length;
  }, [selectedDsId, selectionMap, filteredTables, existingKeySet]);

  // 所有已选表总数
  const totalSelectedCount = useMemo(() => {
    let count = 0;
    selectionMap.forEach(ds => { count += ds.tables.size; });
    return count;
  }, [selectionMap]);

  // 汇总所有已选数据源
  const selectedDsSummary = useMemo(() => {
    const result: { dsId: string; dsName: string; count: number }[] = [];
    selectionMap.forEach((ds, dsId) => {
      if (ds.tables.size > 0) {
        const dsInfo = dsList.find((d: any) => d.id === dsId);
        result.push({ dsId, dsName: dsInfo?.name || dsId, count: ds.tables.size });
      }
    });
    return result;
  }, [selectionMap, dsList]);

  // 移除已选数据源的所有表
  const handleRemoveDsSelection = useCallback((dsId: string) => {
    setSelectionMap(prev => {
      const next = new Map(prev);
      next.delete(dsId);
      return next;
    });
  }, []);

  const handleImport = async () => {
    if (totalSelectedCount === 0) return;
    setImporting(true);
    try {
      const entries: { datasourceId: string; schemaName?: string; tableName: string }[] = [];
      selectionMap.forEach((ds, dsId) => {
        ds.tables.forEach(tableKey => {
          // tableKey 格式: "dsId/schema.tableName" 或 "dsId/tableName"
          const sepIdx = tableKey.indexOf('/');
          const fullName = tableKey.substring(sepIdx + 1);
          const dotIdx = fullName.indexOf('.');
          if (dotIdx >= 0) {
            entries.push({
              datasourceId: dsId,
              schemaName: fullName.substring(0, dotIdx),
              tableName: fullName.substring(dotIdx + 1),
            });
          } else {
            entries.push({
              datasourceId: dsId,
              schemaName: undefined,
              tableName: fullName,
            });
          }
        });
      });
      await importTables(domainId, entries);
      message.success(`已引入 ${entries.length} 张表`);
      onImported();
      onClose();
    } catch (e: any) {
      message.error('引入失败: ' + (e?.message || e));
    } finally {
      setImporting(false);
    }
  };

  return (
    <Modal
      title="引入数据源"
      open={open}
      onCancel={onClose}
      onOk={handleImport}
      confirmLoading={importing}
      width={650}
      destroyOnClose
      okButtonProps={{ disabled: totalSelectedCount === 0 }}
      okText={`引入 (${totalSelectedCount})`}
    >
      {loadingDs ? (
        <div style={{ textAlign: 'center', padding: 24 }}><Spin /></div>
      ) : dsList.length === 0 ? (
        <div style={{ color: '#999', textAlign: 'center', padding: 24 }}>暂无可选数据源</div>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
          {/* 数据源选择下拉框 */}
          <div>
            <div style={{ marginBottom: 4, fontWeight: 500, fontSize: 13 }}>
              选择数据源 <span style={{ color: '#ff4d4f' }}>*</span>
            </div>
            <Select
              style={{ width: '100%' }}
              placeholder="请选择数据源"
              value={selectedDsId}
              onChange={handleDsChange}
              showSearch
              optionFilterProp="label"
              notFoundContent="暂无可用数据源"
              options={dsOptions}
              allowClear={false}
            />
          </div>

          {/* 当前数据源的表列表 */}
          {selectedDsId && (
            <div style={{
              border: '1px solid #d9d9d9', borderRadius: 6, padding: '8px 12px',
              maxHeight: 280, overflow: 'auto',
            }}>
              {currentLoading ? (
                <div style={{ textAlign: 'center', padding: 16 }}><Spin size="small" /></div>
              ) : currentTables.length === 0 ? (
                <div style={{ color: '#999', textAlign: 'center', padding: 16 }}>该数据源无可用表</div>
              ) : (
                <>
                  {/* 表搜索框 */}
                  <Input
                    size="small"
                    allowClear
                    prefix={<SearchOutlined style={{ color: '#999' }} />}
                    placeholder="搜索表名"
                    value={tableFilter}
                    onChange={e => setTableFilter(e.target.value)}
                    style={{ marginBottom: 6 }}
                  />
                  {/* 当前数据源全选 */}
                  <div style={{
                    padding: '2px 0 6px', borderBottom: '1px solid #f0f0f0', marginBottom: 4,
                    display: 'flex', alignItems: 'center',
                  }}>
                    <Checkbox
                      indeterminate={filteredSelectedCount > 0 && filteredSelectedCount < filteredSelectableCount}
                      checked={filteredSelectedCount === filteredSelectableCount && filteredSelectableCount > 0}
                      onChange={e => handleSelectAllCurrentDs(e.target.checked)}
                    >
                      <span style={{ fontWeight: 500 }}>全选</span>
                    </Checkbox>
                    <span style={{ color: '#999', fontSize: 12, marginLeft: 8 }}>
                      {filteredSelectedCount}/{filteredSelectableCount}
                    </span>
                  </div>
                  {/* 表列表 */}
                  {filteredTables.length === 0 ? (
                    <div style={{ color: '#999', textAlign: 'center', padding: 16 }}>无匹配的表</div>
                  ) : filteredTables.map(t => {
                    const isExisting = existingKeySet.has(t.key);
                    const isSelected = selectionMap.get(selectedDsId)?.tables.has(t.key) ?? false;
                    return (
                      <div
                        key={t.key}
                        style={{
                          display: 'flex', alignItems: 'center',
                          padding: '3px 4px', borderBottom: '1px solid #fafafa',
                          opacity: isExisting ? 0.45 : 1,
                        }}
                      >
                        <Checkbox
                          checked={isSelected}
                          disabled={isExisting}
                          onChange={e => handleTableToggle(selectedDsId, t.key, e.target.checked)}
                        >
                          <span style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
                            <TableOutlined style={{ color: '#999', fontSize: 11 }} />
                            <span>{t.fullName}</span>
                          </span>
                        </Checkbox>
                        {isExisting && (
                          <Tag style={{ marginLeft: 6, fontSize: 10, lineHeight: '16px' }} color="default">已引入</Tag>
                        )}
                      </div>
                    );
                  })}
                </>
              )}
            </div>
          )}

          {/* 已选汇总 */}
          {selectedDsSummary.length > 0 && (
            <>
              <Divider style={{ margin: '4px 0' }} />
              <div>
                <div style={{ fontWeight: 500, fontSize: 13, marginBottom: 6 }}>
                  已选表 ({totalSelectedCount})
                </div>
                {selectedDsSummary.map(summary => (
                  <div
                    key={summary.dsId}
                    style={{
                      display: 'flex', alignItems: 'center', justifyContent: 'space-between',
                      padding: '4px 8px', background: '#f6ffed', borderRadius: 4,
                      marginBottom: 4,
                    }}
                  >
                    <span style={{ fontSize: 12 }}>
                      <DatabaseOutlined style={{ color: '#1677ff', marginRight: 4, fontSize: 11 }} />
                      {summary.dsName}
                      <Tag style={{ marginLeft: 6, fontSize: 10, lineHeight: '16px' }} color="green">
                        {summary.count} 表
                      </Tag>
                    </span>
                    <Button
                      type="text" size="small" danger
                      icon={<DeleteOutlined style={{ fontSize: 10 }} />}
                      onClick={() => handleRemoveDsSelection(summary.dsId)}
                    />
                  </div>
                ))}
              </div>
            </>
          )}
        </div>
      )}
    </Modal>
  );
};

export default TablePanel;
