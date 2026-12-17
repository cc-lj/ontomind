import React, { useCallback, useEffect, useState } from 'react';
import {
  Modal, Table, Tag, Space, Button, Input, Form, Empty, Divider, Typography, Spin, Tooltip, Popconfirm, message,
} from 'antd';
import { ProfileOutlined, EditOutlined, DeleteOutlined, ReloadOutlined } from '@ant-design/icons';
import { getToken } from '@/utils/auth';

const { Text } = Typography;

const AGENT_API_BASE = '/ontomind/dots';

/** hermes 路由已启用 JWT 鉴权，fetch 需手动带 Bearer Token */
const hermesHeaders = (extra?: Record<string, string>): Record<string, string> => {
  const token = getToken();
  const headers: Record<string, string> = { ...(extra || {}) };
  if (token) headers['Authorization'] = `Bearer ${token}`;
  return headers;
};

interface PreferenceItem {
  type: string;
  subject: string;
  value: string;
  confidence?: number;
  count?: number;
  sessions?: string[];
  updated_at?: number;
  conflicts?: { value?: string; confidence?: number }[];
}

interface ProfileData {
  username: string;
  preferences: PreferenceItem[];
  top_ontologies: Record<string, number>;
  last_active?: number;
}

/**
 * 共享画像读写逻辑（复用 /hermes/profile 接口）。
 * 画像/长期记忆按 scope 隔离（主动值守 watch / 交互式建模 modeling / 本体智能体空 scope 各一份）。
 * @param scope    记忆隔离命名空间
 * @param loadWhen 为 true 时在挂载/切换时自动加载（弹窗传 open，内嵌面板传 true）
 */
function useProfile(scope?: string, loadWhen: boolean = true) {
  const scopeQuery = scope ? `?scope=${encodeURIComponent(scope)}` : '';
  const [profileData, setProfileData] = useState<ProfileData | null>(null);
  const [loading, setLoading] = useState(false);
  const [editPref, setEditPref] = useState<PreferenceItem | null>(null);
  const [editPrefValue, setEditPrefValue] = useState('');

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const res = await fetch(`${AGENT_API_BASE}/hermes/profile${scopeQuery}`, { headers: hermesHeaders() });
      const data = await res.json();
      if (!res.ok) throw new Error(data?.detail || '加载画像失败');
      setProfileData(data);
    } catch (e: any) {
      message.error(e?.message || '加载画像失败');
    } finally {
      setLoading(false);
    }
  }, [scopeQuery]);

  useEffect(() => {
    if (loadWhen) load();
  }, [loadWhen, load]);

  const handleDeletePreference = async (subject: string) => {
    try {
      const res = await fetch(`${AGENT_API_BASE}/hermes/profile/preferences/${encodeURIComponent(subject)}${scopeQuery}`, {
        method: 'DELETE',
        headers: hermesHeaders(),
      });
      const data = await res.json();
      if (!res.ok) throw new Error(data?.detail || '删除失败');
      message.success('已删除该条画像');
      setProfileData(prev => prev ? { ...prev, preferences: (prev.preferences || []).filter(p => p.subject !== subject) } : prev);
    } catch (e: any) {
      message.error(e?.message || '删除失败');
    }
  };

  const handleClearProfile = async () => {
    try {
      const res = await fetch(`${AGENT_API_BASE}/hermes/profile${scopeQuery}`, { method: 'DELETE', headers: hermesHeaders() });
      const data = await res.json();
      if (!res.ok) throw new Error(data?.detail || '清空失败');
      message.success('画像已清空');
      setProfileData(prev => prev ? { ...prev, preferences: [], top_ontologies: {} } : prev);
    } catch (e: any) {
      message.error(e?.message || '清空失败');
    }
  };

  const handleSavePreference = async () => {
    if (!editPref) return;
    const v = (editPrefValue ?? '').trim();
    if (!v) {
      message.warning('画像内容不能为空');
      return;
    }
    try {
      const res = await fetch(`${AGENT_API_BASE}/hermes/profile/preferences/${encodeURIComponent(editPref.subject)}${scopeQuery}`, {
        method: 'PUT',
        headers: hermesHeaders({ 'Content-Type': 'application/json' }),
        body: JSON.stringify({ type: editPref.type, value: v }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(data?.detail || '保存失败');
      message.success('画像已更新');
      setEditPref(null);
      setProfileData(prev => prev ? {
        ...prev,
        preferences: (prev.preferences || []).map(p =>
          p.type === editPref.type && p.subject === editPref.subject ? { ...p, value: v, conflicts: undefined } : p),
      } : prev);
    } catch (e: any) {
      message.error(e?.message || '保存失败');
    }
  };

  const hasContent = !!(profileData?.preferences?.length || Object.keys(profileData?.top_ontologies || {}).length);

  return {
    profileData, loading, load, editPref, setEditPref, editPrefValue, setEditPrefValue,
    handleDeletePreference, handleClearProfile, handleSavePreference, hasContent,
  };
}

/** 画像类型 → 标签色（与本体智能体画像一致：偏好/用户事实/目标） */
const TYPE_TAG: Record<string, React.ReactNode> = {
  preference: <Tag color="blue">偏好</Tag>,
  user_fact: <Tag color="green">用户事实</Tag>,
  goal: <Tag color="purple">目标</Tag>,
};

/** 画像表格主体（弹窗与内嵌面板共用，保证风格一致） */
const ProfileTableBody: React.FC<{
  profileData: ProfileData;
  onEdit: (r: PreferenceItem) => void;
  onDelete: (subject: string) => void;
}> = ({ profileData, onEdit, onDelete }) => (
  <>
    <Table
      size="small"
      rowKey={(r: PreferenceItem) => `${r.type}:${r.subject}`}
      dataSource={profileData.preferences || []}
      pagination={false}
      scroll={{ x: 640 }}
      locale={{ emptyText: '暂无画像偏好（多轮对话中会自动萃取累积）' }}
      columns={[
        { title: '主题', dataIndex: 'subject', ellipsis: true },
        {
          title: '画像内容', dataIndex: 'value', width: 260,
          render: (v: any) => v ? (
            <Tooltip title={String(v)}>
              <span style={{ display: 'inline-block', maxWidth: '100%', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{String(v)}</span>
            </Tooltip>
          ) : <Text type="secondary">-</Text>,
        },
        { title: '类型', dataIndex: 'type', width: 80, render: (t: string) => TYPE_TAG[t] || <Tag>事实</Tag> },
        { title: '置信度', dataIndex: 'confidence', width: 84, render: (c: any) => c == null ? '-' : `${(Number(c) * 100).toFixed(0)}%` },
        { title: '出现', dataIndex: 'count', width: 56 },
        {
          title: '冲突', dataIndex: 'conflicts', width: 56,
          render: (cs: any) => {
            const list = Array.isArray(cs) ? cs.filter(Boolean) : [];
            if (!list.length) return <Text type="secondary">无</Text>;
            const tip = list.map((c: any) => `被覆盖「${c.value}」（置信度 ${c.confidence != null ? `${(Number(c.confidence) * 100).toFixed(0)}%` : '-'}）`).join('；');
            return (
              <Tooltip title={`同一主题后来萃取出不同值：${tip}`}>
                <Tag color="orange">{list.length} 条</Tag>
              </Tooltip>
            );
          },
        },
        {
          title: '操作', width: 104,
          render: (_: any, r: PreferenceItem) => (
            <Space size={0}>
              <Tooltip title="修改画像内容">
                <Button type="text" size="small" icon={<EditOutlined />} onClick={() => onEdit(r)} />
              </Tooltip>
              <Popconfirm title="删除此条画像？" onConfirm={() => onDelete(r.subject)} okText="删除" cancelText="取消">
                <Button type="text" size="small" danger icon={<DeleteOutlined />} />
              </Popconfirm>
            </Space>
          ),
        },
      ]}
    />
    {Object.keys(profileData.top_ontologies || {}).length > 0 && <Divider style={{ margin: '12px 0' }} />}
    {Object.keys(profileData.top_ontologies || {}).length > 0 && (
      <Space wrap>
        <Text type="secondary">常用本体：</Text>
        {Object.entries(profileData.top_ontologies || {}).sort((a: any, b: any) => b[1] - a[1]).map(([oid, cnt]: any) => (
          <Tag key={oid} color="geekblue">{oid}（{cnt}次）</Tag>
        ))}
      </Space>
    )}
  </>
);

/** 修改画像内容弹窗（共用） */
const EditPreferenceModal: React.FC<{
  editPref: PreferenceItem | null;
  value: string;
  onChange: (v: string) => void;
  onCancel: () => void;
  onOk: () => void;
}> = ({ editPref, value, onChange, onCancel, onOk }) => (
  <Modal
    title="修改画像内容"
    open={!!editPref}
    onCancel={onCancel}
    onOk={onOk}
    okText="保存"
    cancelText="取消"
    width={520}
  >
    <Form layout="vertical" style={{ marginTop: 8 }}>
      <Form.Item label="主题">
        <Input value={editPref?.subject ?? ''} disabled />
      </Form.Item>
      <Form.Item label="画像内容">
        <Input.TextArea rows={3} value={value} onChange={(e) => onChange(e.target.value)} placeholder="输入画像内容" />
      </Form.Item>
    </Form>
  </Modal>
);

/**
 * 内嵌画像面板（交互式本体建模页：放在「与 Dots 小智 对话」同一行，紧挨着，风格与本体智能体画像一致）。
 */
export const ProfilePanel: React.FC<{ scope?: string }> = ({ scope }) => {
  const p = useProfile(scope, true);
  return (
    <div style={{ flex: '1 1 460px', minWidth: 340, display: 'flex', flexDirection: 'column', border: '1px solid #f0f0f0', borderRadius: 8, overflow: 'hidden', background: '#fff' }}>
      <div style={{ padding: '10px 14px', borderBottom: '1px solid #f0f0f0', display: 'flex', alignItems: 'center', justifyContent: 'space-between', fontWeight: 600 }}>
        <Space size={4}><ProfileOutlined />我的画像</Space>
        <Space size={0}>
          <Tooltip title="重新加载">
            <Button type="text" size="small" icon={<ReloadOutlined />} onClick={p.load} />
          </Tooltip>
          <Popconfirm title="清空全部画像？此操作不可恢复" onConfirm={p.handleClearProfile} okText="清空" cancelText="取消">
            <Button type="text" size="small" danger disabled={!p.hasContent}>清空</Button>
          </Popconfirm>
        </Space>
      </div>
      <div style={{ flex: 1, overflow: 'auto', padding: 8, minHeight: 200 }}>
        <Spin spinning={p.loading}>
          {!p.profileData ? (
            <Empty description="暂无画像" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ margin: '24px 0' }} />
          ) : (
            <ProfileTableBody
              profileData={p.profileData}
              onEdit={(r) => { p.setEditPref(r); p.setEditPrefValue(r.value ?? ''); }}
              onDelete={p.handleDeletePreference}
            />
          )}
        </Spin>
      </div>
      <EditPreferenceModal
        editPref={p.editPref}
        value={p.editPrefValue}
        onChange={p.setEditPrefValue}
        onCancel={() => p.setEditPref(null)}
        onOk={p.handleSavePreference}
      />
    </div>
  );
};

/**
 * 用户画像管理弹窗（复用本体智能体的 /hermes/profile 接口）。
 * 画像/长期记忆按 scope 隔离（主动值守 watch / 交互式建模 modeling / 本体智能体空 scope 各一份），
 * 后端每轮对话自动萃取 preference/user_fact/goal 聚合，这里提供查看/编辑/删除/清空。
 */
const ProfileModal: React.FC<{ open: boolean; onClose: () => void; scope?: string }> = ({ open, onClose, scope }) => {
  const p = useProfile(scope, open);
  return (
    <>
      <Modal
        title={<Space><ProfileOutlined />我的画像</Space>}
        open={open}
        onCancel={onClose}
        footer={[
          <Popconfirm key="clear" title="清空全部画像？此操作不可恢复" onConfirm={p.handleClearProfile} okText="清空" cancelText="取消">
            <Button danger disabled={!p.hasContent}>清空画像</Button>
          </Popconfirm>,
          <Button key="close" type="primary" onClick={onClose}>关闭</Button>,
        ]}
        width={880}
      >
        <Spin spinning={p.loading}>
          {!p.profileData ? (
            <Empty description="暂无画像" image={Empty.PRESENTED_IMAGE_SIMPLE} style={{ margin: '24px 0' }} />
          ) : (
            <ProfileTableBody
              profileData={p.profileData}
              onEdit={(r) => { p.setEditPref(r); p.setEditPrefValue(r.value ?? ''); }}
              onDelete={p.handleDeletePreference}
            />
          )}
        </Spin>
      </Modal>

      <EditPreferenceModal
        editPref={p.editPref}
        value={p.editPrefValue}
        onChange={p.setEditPrefValue}
        onCancel={() => p.setEditPref(null)}
        onOk={p.handleSavePreference}
      />
    </>
  );
};

export default ProfileModal;
