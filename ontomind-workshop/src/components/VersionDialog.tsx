import React, { useState, useEffect } from 'react';
import { Modal, Button, List, Typography, Input, Space, Popconfirm, Tag, Empty, message } from 'antd';
import { HistoryOutlined, RollbackOutlined, DeleteOutlined, PlusOutlined } from '@ant-design/icons';
import { workshopAppApi } from '@workshop/api/index';

const { Text } = Typography;

interface VersionInfo {
  id: string; versionNumber: number; changeDescription: string; changedBy: string; createdAt: string;
}

interface Props {
  appId: string;
  configJson: string;
  onRestored: (configJson: string) => void;
  onChange?: () => void;  // 版本变更后通知外部刷新
}

const VersionDialog: React.FC<Props & { open: boolean; onClose: () => void }> = ({ appId, configJson, onRestored, onChange, open, onClose }) => {
  const [versions, setVersions] = useState<VersionInfo[]>([]);
  const [loading, setLoading] = useState(false);
  const [saveDesc, setSaveDesc] = useState('');
  const [saveNew, setSaveNew] = useState(true);

  const loadVersions = async () => {
    setLoading(true);
    try {
      const res = await workshopAppApi.getVersions(appId) as any;
      setVersions(res?.data || []);
    } catch { setVersions([]); }
    setLoading(false);
  };

  useEffect(() => { if (open) loadVersions(); }, [open, appId]);

  const handleSave = async () => {
    try {
      await workshopAppApi.saveVersion(appId, configJson, saveDesc || '手动保存', saveNew);
      message.success(saveNew ? '新版本已保存' : '当前版本已更新');
      setSaveDesc('');
      loadVersions();
      onChange?.();
    } catch (e: any) {
      // 404 说明应用未同步到服务器，尝试先创建应用再保存版本
      if (e?.response?.status === 404 || e?.status === 404) {
        try {
          const appData = JSON.parse(configJson);
          await import('@workshop/api/index').then(({ workshopAppApi: api }) =>
            api.create({ ...appData, configJson } as any)
          );
          message.info('应用已同步到服务器，正在保存版本...');
          await workshopAppApi.saveVersion(appId, configJson, saveDesc || '手动保存', saveNew);
          message.success(saveNew ? '新版本已保存' : '当前版本已更新');
          setSaveDesc('');
          loadVersions();
          onChange?.();
          return;
        } catch (e2: any) {
          console.warn('[VersionDialog] 同步应用失败:', e2?.message || e2);
        }
      }
      message.error('保存失败：应用未同步到服务器，请先在编辑器中保存应用后再试');
    }
  };

  const handleRestore = async (versionId: string) => {
    try {
      const res = await workshopAppApi.restoreVersion(appId, versionId) as any;
      if (res?.data?.configJson) {
        onRestored(res.data.configJson);
        message.success('版本已恢复');
        onClose();
      }
    } catch (e: any) {
      console.warn('[VersionDialog] 恢复版本失败:', e?.message || e);
      message.error('恢复失败，请检查网络连接');
    }
  };

  const handleDelete = async (versionId: string) => {
    try {
      await workshopAppApi.deleteVersion(appId, versionId);
      message.success('版本已删除');
      loadVersions();
    } catch (e: any) {
      console.warn('[VersionDialog] 删除版本失败:', e?.message || e);
      message.error('删除失败，请检查网络连接');
    }
  };

  return (
    <Modal title={<><HistoryOutlined /> 版本历史</>} open={open} onCancel={onClose} footer={null} width={560}>
      {/* 保存新版本 */}
      <div style={{ marginBottom: 16, padding: 12, background: '#f6ffed', borderRadius: 8 }}>
        <Text strong style={{ fontSize: 13 }}>保存当前为{saveNew ? '新版本' : '覆盖最新版本'}</Text>
        <div style={{ display: 'flex', gap: 8, marginTop: 8 }}>
          <Input size="small" placeholder="变更说明（可选）" value={saveDesc}
            onChange={e => setSaveDesc(e.target.value)} style={{ flex: 1 }} />
          <Button size="small" onClick={() => setSaveNew(!saveNew)}>{saveNew ? '覆盖模式' : '新建模式'}</Button>
          <Button size="small" type="primary" icon={<PlusOutlined />} onClick={handleSave}>保存</Button>
        </div>
      </div>

      {/* 版本列表 */}
      {loading ? <Text type="secondary">加载中...</Text> : versions.length === 0 ? (
        <Empty description="暂无版本快照" image={Empty.PRESENTED_IMAGE_SIMPLE} />
      ) : (
        <List size="small" dataSource={versions} renderItem={v => (
          <List.Item actions={[
            <Button key="r" size="small" type="link" icon={<RollbackOutlined />}
              onClick={() => handleRestore(v.id)}>恢复</Button>,
            <Popconfirm key="d" title="确认删除？" onConfirm={() => handleDelete(v.id)}>
              <Button size="small" type="link" danger icon={<DeleteOutlined />} />
            </Popconfirm>
          ]}>
            <List.Item.Meta
              title={<Space>
                <Tag color="blue">v{v.versionNumber}</Tag>
                <Text strong style={{ fontSize: 13 }}>{v.changeDescription || '无说明'}</Text>
              </Space>}
              description={<Text type="secondary" style={{ fontSize: 11 }}>{v.changedBy || '—'} · {v.createdAt ? new Date(v.createdAt).toLocaleString('zh-CN') : ''}</Text>}
            />
          </List.Item>
        )} />
      )}
    </Modal>
  );
};

export default VersionDialog;
