import React, { useState, useEffect, useCallback } from 'react';
import { Select, Button, Modal, Input, message, Space, Popconfirm, Empty } from 'antd';
import { PlusOutlined, EditOutlined, DeleteOutlined, SettingOutlined } from '@ant-design/icons';
import { listDomains, createDomain, updateDomain, deleteDomain, type BusinessDomain, type DomainSummary } from '@/api/tableRelationship';

interface Props {
  value: string | null;
  onChange: (domainId: string | null, name?: string) => void;
  onDeleted: () => void;
}

const DomainSelector: React.FC<Props> = ({ value, onChange, onDeleted }) => {
  const [domains, setDomains] = useState<BusinessDomain[]>([]);
  const [loading, setLoading] = useState(false);
  const [modalOpen, setModalOpen] = useState(false);
  const [modalName, setModalName] = useState('');
  const [modalDesc, setModalDesc] = useState('');
  const [editingId, setEditingId] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);

  const loadDomains = useCallback(async () => {
    setLoading(true);
    try {
      const result: any = await listDomains({ page: 0, size: 100 });
      setDomains(result?.content || []);
    } catch {
      // ignore
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => { loadDomains(); }, [loadDomains]);

  const handleCreateOrEdit = async () => {
    if (!modalName.trim()) return;
    setSaving(true);
    try {
      if (editingId) {
        await updateDomain(editingId, { name: modalName, description: modalDesc });
        message.success('领域已更新');
      } else {
        const created = await createDomain('default', { name: modalName, description: modalDesc });
        message.success('领域已创建');
        onChange(created.id, created.name);
      }
      setModalOpen(false);
      loadDomains();
    } catch (e: any) {
      message.error('操作失败: ' + (e?.message || e));
    } finally {
      setSaving(false);
    }
  };

  const handleEdit = (d: BusinessDomain) => {
    setEditingId(d.id);
    setModalName(d.name);
    setModalDesc(d.description || '');
    setModalOpen(true);
  };

  const handleDelete = async (id: string) => {
    try {
      await deleteDomain(id);
      message.success('领域已删除');
      if (value === id) {
        onChange(null);
        onDeleted();
      }
      loadDomains();
    } catch (e: any) {
      message.error('删除失败: ' + (e?.message || e));
    }
  };

  const handleSelect = (domainId: string) => {
    const d = domains.find(d => d.id === domainId);
    onChange(domainId, d?.name);
  };

  return (
    <>
      <Space size={4}>
        <Select
          placeholder="选择业务领域"
          value={value}
          onChange={handleSelect}
          loading={loading}
          style={{ minWidth: 200 }}
          allowClear
          onClear={() => onChange(null)}
          notFoundContent={<Empty description="暂无领域" />}
          dropdownRender={(menu) => (
            <>
              {menu}
              <div style={{ padding: '4px 8px', borderTop: '1px solid #f0f0f0' }}>
                <Button
                  type="link"
                  size="small"
                  icon={<PlusOutlined />}
                  onClick={() => { setEditingId(null); setModalName(''); setModalDesc(''); setModalOpen(true); }}
                >
                  新建领域
                </Button>
              </div>
            </>
          )}
          options={domains.map(d => ({
            label: d.name,
            value: d.id,
          })).sort((a, b) => a.label.localeCompare(b.label))}
        />
        {value && (
          <Button
            type="text"
            size="small"
            icon={<SettingOutlined />}
            onClick={() => {
              const d = domains.find(d => d.id === value);
              if (d) handleEdit(d);
            }}
          />
        )}
      </Space>

      <Modal
        title={editingId ? '编辑业务领域' : '新建业务领域'}
        open={modalOpen}
        onOk={handleCreateOrEdit}
        onCancel={() => setModalOpen(false)}
        confirmLoading={saving}
        destroyOnClose
      >
        <div style={{ marginBottom: 16 }}>
          <label style={{ display: 'block', marginBottom: 4 }}>领域名称 *</label>
          <Input
            value={modalName}
            onChange={e => setModalName(e.target.value)}
            placeholder="例如：电商业务域"
            maxLength={255}
          />
        </div>
        <div>
          <label style={{ display: 'block', marginBottom: 4 }}>描述</label>
          <Input.TextArea
            value={modalDesc}
            onChange={e => setModalDesc(e.target.value)}
            placeholder="描述该领域的业务范围..."
            rows={3}
          />
        </div>
      </Modal>
    </>
  );
};

export default DomainSelector;
