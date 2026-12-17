import React, { useState, useEffect, useRef } from 'react';
import { Descriptions, Typography, Empty } from 'antd';
import type { WorkshopWidget, ObjectDetailConfig } from '@workshop/types';
import { useOntologyData } from '@workshop/hooks/useOntologyData';
import { useWorkshop } from '@workshop/store/WorkshopContext';

const { Text } = Typography;
interface Props { widget: WorkshopWidget; }

const ObjectDetailWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as ObjectDetailConfig;
  const { ontologyInfo, objectTypes, fetchInstances } = useOntologyData();
  const { state } = useWorkshop();

  // 从 WorkshopContext.variableValues 读取联动数据（兼容编辑器和运行时）
  const inputVarId = config.inputVariableId || '';
  const boundObject = inputVarId ? state.variableValues[inputVarId] : undefined;
  const hasBinding = !!inputVarId && boundObject != null;

  const [instance, setInstance] = useState<any>(null);

  // 变量联动：当 ObjectTable 选中行时，SET_VARIABLE_VALUE 更新 variableValues，触发此处
  useEffect(() => {
    if (hasBinding && boundObject) {
      setInstance(boundObject);
    }
  }, [hasBinding, boundObject]);

  // 编辑器模式：仅首次加载一个示例实例
  const hasLoadedRef = useRef(false);
  useEffect(() => {
    if (hasBinding || hasLoadedRef.current || !ontologyInfo) return;
    const typeId = objectTypes[0]?.id;
    if (!typeId) return;
    hasLoadedRef.current = true;
    fetchInstances(typeId).then(r => {
      if (r.data.length > 0) setInstance(r.data[0]);
    });
  }, [hasBinding, ontologyInfo, objectTypes, fetchInstances]);

  if (!ontologyInfo && !hasBinding) {
    return <Empty style={{ padding: 16 }} description="未关联本体库" image={Empty.PRESENTED_IMAGE_SIMPLE} />;
  }

  if (!instance) {
    return (
      <div>
        <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
        <Empty style={{ marginTop: 16 }} description={hasBinding ? '请选择一个对象' : '无实例数据'} image={Empty.PRESENTED_IMAGE_SIMPLE} />
      </div>
    );
  }

  const props = instance.properties || {};

  return (
    <div>
      <div style={{ display: 'flex', alignItems: 'center', marginBottom: 4 }}>
        <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
        {hasBinding && <Text type="secondary" style={{ fontSize: 11, color: '#1677ff', marginLeft: 8 }}>🔗</Text>}
      </div>
      <Descriptions size="small" column={config.layout === 'horizontal' ? 2 : 1} style={{ marginTop: 8 }} bordered>
        {Object.entries(props).slice(0, 10).map(([key, val]) => (
          <Descriptions.Item key={key} label={key}>
            {String(val ?? '—')}
          </Descriptions.Item>
        ))}
      </Descriptions>
    </div>
  );
};
export default ObjectDetailWidget;
