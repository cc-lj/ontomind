import React, { useState, useEffect, useMemo, useRef } from 'react';
import { Select } from 'antd';
import { getActiveProviders } from '@/api/model';
import { isEmbeddingModel } from '@/utils/model';

function modelValue(provider: any, m: any) {
  return `${provider.id}::${m.modelId}`;
}

function modelLabel(provider: any, m: any) {
  return `${m.name || m.modelId} · ${provider.name}`;
}

interface Props {
  providerId: string | null;
  modelId: string | null;
  onChange: (providerId: string | null, modelId: string | null) => void;
  disabled?: boolean;
}

const ModelSelector: React.FC<Props> = ({ providerId, modelId, onChange, disabled }) => {
  const [providers, setProviders] = useState<any[]>([]);
  const defaultAppliedRef = useRef(false);

  useEffect(() => {
    getActiveProviders().then(setProviders).catch(() => {});
  }, []);

  const modelOptions = useMemo(() =>
    providers.flatMap(p =>
      (p.models || []).filter((m: any) => !isEmbeddingModel(m)).map((m: any) => ({
        value: modelValue(p, m),
        label: modelLabel(p, m),
      }))
    ).sort((a, b) => a.label.localeCompare(b.label)), [providers]);

  const selectedValue = (providerId && modelId) ? `${providerId}::${modelId}` : undefined;

  // 默认选择第一个模型
  useEffect(() => {
    if (!defaultAppliedRef.current && modelOptions.length > 0 && !providerId && !modelId) {
      defaultAppliedRef.current = true;
      const first = modelOptions[0].value;
      const [pid, mid] = first.split('::');
      onChange(pid, mid);
    }
  }, [modelOptions, providerId, modelId, onChange]);

  const handleChange = (val: string | undefined) => {
    if (!val) {
      onChange(null, null);
      return;
    }
    const [pid, mid] = val.split('::');
    onChange(pid, mid);
  };

  return (
    <Select
      placeholder="选择模型"
      value={selectedValue}
      onChange={handleChange}
      style={{ minWidth: 200 }}
      size="small"
      showSearch
      optionFilterProp="label"
      options={modelOptions}
      disabled={disabled}
    />
  );
};

export default ModelSelector;
