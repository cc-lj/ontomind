import React, { useState } from 'react';
import { Tag, Button, Space, Typography, Drawer, Select, Input, InputNumber, Empty } from 'antd';
import { PlusOutlined, NodeIndexOutlined, EditOutlined, DeleteOutlined, SettingOutlined } from '@ant-design/icons';
import { useWorkshop } from '@workshop/store/WorkshopContext';
import type { VariableType } from '@workshop/types';

const { Text } = Typography;

const TYPE_OPTIONS: { value: VariableType; label: string; color: string }[] = [
  { value: 'object-set',           label: 'ObjectSet（对象集）',      color: 'blue' },
  { value: 'filtered-object-set',  label: 'FilteredSet（筛选集）',    color: 'cyan' },
  { value: 'aggregate',            label: 'Aggregate（聚合）',        color: 'green' },
  { value: 'object-property',      label: 'ObjectProperty（属性）',   color: 'orange' },
  { value: 'selected-object',      label: 'SelectedObject（选中项）', color: 'geekblue' },
  { value: 'derived-property',     label: 'DerivedProperty（衍生）',  color: 'magenta' },
  { value: 'function',             label: 'Function（函数）',         color: 'purple' },
  { value: 'string',               label: 'String（字符串）',         color: 'default' },
  { value: 'number',               label: 'Number（数值）',           color: 'default' },
  { value: 'boolean',              label: 'Boolean（开关）',          color: 'default' },
  { value: 'date',                 label: 'Date（日期）',             color: 'default' },
];

const VariableBar: React.FC = () => {
  const { state, dispatch } = useWorkshop();
  const variables = state.app?.variables || [];
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [editingId, setEditingId] = useState<string | null>(null);

  const handleAdd = () => {
    const newVar = {
      id: `var_${Date.now()}`,
      name: `variable_${variables.length + 1}`,
      type: 'object-set' as const,
      config: { objectTypeId: '', filters: [] },
    };
    dispatch({ type: 'ADD_VARIABLE', variable: newVar });
    setEditingId(newVar.id);
  };

  const handleDelete = (id: string) => {
    dispatch({ type: 'DELETE_VARIABLE', variableId: id });
    if (editingId === id) setEditingId(null);
  };

  // 统计生产者/消费者
  const allWidgets = (state.app?.pages || []).flatMap(p => p.widgets);

  return (
    <>
      {/* 底部变量栏 */}
      <div style={{ display: 'flex', alignItems: 'center', gap: 8, width: '100%', overflow: 'auto' }}>
        <NodeIndexOutlined style={{ color: '#1677ff' }} />
        <Text strong style={{ fontSize: 12, color: '#666', whiteSpace: 'nowrap' }}>
          变量 ({variables.length})
        </Text>
        {variables.slice(0, 8).map(v => (
          <Tag key={v.id} color={TYPE_OPTIONS.find(t => t.value === v.type)?.color || 'default'}
            style={{ cursor: 'pointer', margin: 0, fontSize: 11 }}
            onClick={() => { setDrawerOpen(true); setEditingId(v.id); }}
          >
            {v.name}
          </Tag>
        ))}
        {variables.length > 8 && <Text type="secondary" style={{ fontSize: 11 }}>+{variables.length - 8} 更多</Text>}
        {variables.length === 0 && (
          <Text type="secondary" style={{ fontSize: 12 }}>暂无变量，点击右侧按钮创建</Text>
        )}
        <Space size={4} style={{ marginLeft: 'auto' }}>
          <Button size="small" type="dashed" icon={<SettingOutlined />} onClick={() => setDrawerOpen(true)} style={{ fontSize: 11 }}>
            管理
          </Button>
          <Button size="small" type="dashed" icon={<PlusOutlined />} onClick={handleAdd} style={{ fontSize: 11 }}>
            添加
          </Button>
        </Space>
      </div>

      {/* 变量管理抽屉 */}
      <Drawer title="变量管理" open={drawerOpen} onClose={() => { setDrawerOpen(false); setEditingId(null); }}
        width={640} placement="bottom" height="70vh" extra={
          <Button size="small" type="primary" icon={<PlusOutlined />} onClick={handleAdd}>添加变量</Button>
        }
      >
        {variables.length === 0 ? (
          <Empty description="暂无变量" image={Empty.PRESENTED_IMAGE_SIMPLE}>
            <Button type="primary" icon={<PlusOutlined />} onClick={handleAdd}>创建第一个变量</Button>
          </Empty>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            {variables.map(v => {
              const producers = allWidgets.filter(w => w.outputVariables.includes(v.id));
              const consumers = allWidgets.filter(w => w.inputVariables.includes(v.id));
              const isEditing = editingId === v.id;

              return (
                <div key={v.id} style={{
                  padding: 12, background: isEditing ? '#f6ffed' : '#fff',
                  border: isEditing ? '1px solid #52c41a' : '1px solid #f0f0f0',
                  borderRadius: 8, transition: 'all 0.2s',
                }}>
                  {isEditing ? (
                    /* 编辑模式 */
                    <Space direction="vertical" size="small" style={{ width: '100%' }}>
                      <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
                        <Text strong style={{ fontSize: 13, minWidth: 60 }}>名称</Text>
                        <Input size="small" value={v.name}
                          onChange={e => dispatch({ type: 'UPDATE_VARIABLE', variableId: v.id, partial: { name: e.target.value } })}
                          style={{ flex: 1 }} />
                        <Button size="small" onClick={() => setEditingId(null)}>完成</Button>
                      </div>
                      <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
                        <Text strong style={{ fontSize: 13, minWidth: 60 }}>类型</Text>
                        <Select size="small" value={v.type}
                          onChange={type => dispatch({ type: 'UPDATE_VARIABLE', variableId: v.id, partial: { type, config: {} } })}
                          style={{ width: 220 }}
                          options={TYPE_OPTIONS.map(t => ({ label: t.label, value: t.value }))} />
                      </div>
                      {/* 根据类型显示配置 */}
                      <VariableConfigEditor variable={v} dispatch={dispatch} />
                    </Space>
                  ) : (
                    /* 显示模式 */
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                      <Space size={8}>
                        <Tag color={TYPE_OPTIONS.find(t => t.value === v.type)?.color}>{v.type}</Tag>
                        <Text strong style={{ fontSize: 14 }}>{v.name}</Text>
                        <Text type="secondary" style={{ fontSize: 11 }}>
                          {consumers.length > 0 ? `${consumers.length} 消费者` : '未使用'}
                        </Text>
                      </Space>
                      <Space size={4}>
                        <Button size="small" type="text" icon={<EditOutlined />} onClick={() => setEditingId(v.id)} />
                        <Button size="small" type="text" danger icon={<DeleteOutlined />}
                          onClick={() => { if (confirm('确定删除此变量？关联Widget绑定将失效')) handleDelete(v.id); }} />
                      </Space>
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </Drawer>
    </>
  );
};

/** 根据变量类型渲染配置编辑器 */
const VariableConfigEditor: React.FC<{ variable: any; dispatch: any }> = ({ variable, dispatch }) => {
  const updateConfig = (partial: any) => {
    dispatch({ type: 'UPDATE_VARIABLE', variableId: variable.id, partial: { config: { ...variable.config, ...partial } } });
  };

  switch (variable.type) {
    case 'object-set':
      return (
        <Space direction="vertical" size="small" style={{ width: '100%' }}>
          <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
            <Text style={{ fontSize: 12, minWidth: 60 }}>对象类型 URI</Text>
            <Input size="small" value={variable.config?.objectTypeId || ''}
              onChange={e => updateConfig({ objectTypeId: e.target.value })}
              placeholder="如 http://...#Student" style={{ flex: 1 }} />
          </div>
          <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
            <Text style={{ fontSize: 12, minWidth: 60 }}>排序属性</Text>
            <Input size="small" value={variable.config?.sortBy || ''}
              onChange={e => updateConfig({ sortBy: e.target.value })}
              placeholder="可选" style={{ width: 200 }} />
          </div>
          <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
            <Text style={{ fontSize: 12, minWidth: 60 }}>最大条数</Text>
            <InputNumber size="small" value={variable.config?.limit}
              onChange={v => updateConfig({ limit: v })}
              placeholder="不限" style={{ width: 120 }} min={1} max={1000} />
          </div>
        </Space>
      );
    case 'aggregate':
      return (
        <Space direction="vertical" size="small" style={{ width: '100%' }}>
          <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
            <Text style={{ fontSize: 12, minWidth: 60 }}>源变量 ID</Text>
            <Input size="small" value={variable.config?.sourceVariableId || ''}
              onChange={e => updateConfig({ sourceVariableId: e.target.value })} style={{ width: 220 }} />
          </div>
          <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
            <Text style={{ fontSize: 12, minWidth: 60 }}>聚合函数</Text>
            <Select size="small" value={variable.config?.function || 'count'}
              onChange={v => updateConfig({ function: v })} style={{ width: 150 }}
              options={['count','sum','avg','min','max','distinct-count'].map(f => ({ label: f, value: f }))} />
          </div>
        </Space>
      );
    case 'string':
      return (
        <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
          <Text style={{ fontSize: 12, minWidth: 60 }}>默认值</Text>
          <Input size="small" value={variable.defaultValue || ''}
            onChange={e => dispatch({ type: 'UPDATE_VARIABLE', variableId: variable.id, partial: { defaultValue: e.target.value } })}
            style={{ width: 200 }} />
        </div>
      );
    case 'number':
      return (
        <Space size="small">
          <Text style={{ fontSize: 12 }}>默认值</Text>
          <InputNumber size="small" value={variable.defaultValue}
            onChange={v => dispatch({ type: 'UPDATE_VARIABLE', variableId: variable.id, partial: { defaultValue: v } })}
            style={{ width: 120 }} />
        </Space>
      );
    case 'boolean':
      return (
        <Space size="small">
          <Text style={{ fontSize: 12 }}>默认值</Text>
          <Select size="small" value={variable.defaultValue}
            onChange={v => dispatch({ type: 'UPDATE_VARIABLE', variableId: variable.id, partial: { defaultValue: v } })}
            style={{ width: 100 }}
            options={[{ label:'true', value:true }, { label:'false', value:false }]} />
        </Space>
      );
    default:
      return <Text type="secondary" style={{ fontSize: 12 }}>此类型暂无额外配置</Text>;
  }
};

export default VariableBar;
