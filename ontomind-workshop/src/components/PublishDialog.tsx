/**
 * PublishDialog — 发布流程：选版本 → 预览 → 生成链接
 */
import React, { useState, useEffect } from 'react';
import { Modal, Radio, Button, Space, Typography, Input, message, Alert, Spin, Empty, Tag, Popconfirm } from 'antd';
import { RocketOutlined, CopyOutlined, LinkOutlined } from '@ant-design/icons';
import { workshopAppApi } from '@workshop/api/index';

const { Text, Title } = Typography;

interface VersionInfo {
  id: string; versionNumber: number; changeDescription: string; changedBy: string; createdAt: string;
}

interface Props {
  appId: string;
  appName: string;
  open: boolean;
  onClose: () => void;
  currentConfigJson: string;
}

const copyToClipboard = async (text: string) => {
  try {
    await navigator.clipboard.writeText(text);
    message.success('已复制');
  } catch {
    const textarea = document.createElement('textarea');
    textarea.value = text;
    textarea.style.position = 'fixed';
    textarea.style.opacity = '0';
    document.body.appendChild(textarea);
    textarea.select();
    try {
      document.execCommand('copy');
      message.success('已复制');
    } catch {
      message.error('复制失败，请手动复制');
    }
    document.body.removeChild(textarea);
  }
};

const PublishDialog: React.FC<Props> = ({ appId, appName, open, onClose, currentConfigJson }) => {
  const [versions, setVersions] = useState<VersionInfo[]>([]);
  const [loading, setLoading] = useState(false);
  const [selectedVersionId, setSelectedVersionId] = useState<string>('current');
  const [publishing, setPublishing] = useState(false);
  const [publishedSlug, setPublishedSlug] = useState<string>('');
  const [publishedUrls, setPublishedUrls] = useState<any[]>([]);

  useEffect(() => {
    if (!open || !appId) return;
    setLoading(true);
    workshopAppApi.getVersions(appId).then((res: any) => {
      const list = res?.data || [];
      setVersions(Array.isArray(list) ? list : []);
      setSelectedVersionId('current');
      setPublishedSlug('');
      // 加载已发布链接列表
      workshopAppApi.getPublishedUrls(appId).then((res: any) => {
        setPublishedUrls(res?.data || []);
      }).catch(() => {});
    }).catch(() => setVersions([])).finally(() => setLoading(false));
  }, [open, appId]);

  const refreshUrls = () => {
    workshopAppApi.getPublishedUrls(appId).then((res: any) => {
      setPublishedUrls(res?.data || []);
    }).catch(() => {});
  };

  const handlePublish = async () => {
    setPublishing(true);
    try {
      let configJson = currentConfigJson;
      if (selectedVersionId !== 'current') {
        const res = await workshopAppApi.getVersion(appId, selectedVersionId) as any;
        configJson = res?.data?.configSnapshot || currentConfigJson;
      }

      const versionTag = selectedVersionId === 'current'
        ? `v${(versions[0]?.versionNumber || 0) + 1}`
        : `v${versions.find(v => v.id === selectedVersionId)?.versionNumber || 1}`;

      // 确保应用存在于服务器（404 → 先创建再重试）
      const withRetry = async (fn: () => Promise<any>) => {
        try { return await fn(); } catch (e: any) {
          if (e?.response?.status === 404 || e?.status === 404) {
            await workshopAppApi.create({ configJson } as any);
            return await fn();
          }
          throw e;
        }
      };

      await withRetry(() => workshopAppApi.update(appId, { configJson, status: 'PUBLISHED' } as any));
      const publishRes = await withRetry(() => workshopAppApi.publish(appId)) as any;
      let baseSlug = publishRes?.data?.slug || '';
      setPublishedSlug(baseSlug || '');
      if (baseSlug) {
        const fullUrl = `${window.location.origin}/ontomind/workshop/run/${baseSlug}/${versionTag}`;
        setPublishedSlug(fullUrl);
        refreshUrls();
        message.success('发布成功！');
      }
    } catch (e: any) {
      console.warn('[PublishDialog] 发布失败:', e?.message || e);
      message.error('发布失败，请确认应用已同步到服务器');
    }
    setPublishing(false);
  };

  const copyLink = () => {
    copyToClipboard(publishedSlug);
  };

  return (
    <Modal
      title={<Space><RocketOutlined /> 发布应用 — {appName}</Space>}
      open={open}
      onCancel={onClose}
      footer={null}
      width={560}
    >
      <div style={{ marginTop: 16 }}>
        {/* 步骤1: 选择版本 */}
        <Title level={5} style={{ marginBottom: 8 }}>① 选择发布版本</Title>
        {loading ? <Spin /> : (
          <Radio.Group
            value={selectedVersionId}
            onChange={e => setSelectedVersionId(e.target.value)}
            style={{ width: '100%' }}
          >
            <div style={{ marginBottom: 8 }}>
              <Radio value="current" style={{ display: 'block', padding: '8px 12px', background: '#f6ffed', borderRadius: 6, marginBottom: 4 }}>
                <Text strong>当前版本（最新编辑内容）</Text>
                <br /><Text type="secondary" style={{ fontSize: 12 }}>包含所有未保存的更改</Text>
              </Radio>
            </div>
            {versions.map(v => (
              <Radio key={v.id} value={v.id} style={{ display: 'block', padding: '8px 12px', border: '1px solid #f0f0f0', borderRadius: 6, marginBottom: 4 }}>
                <Space>
                  <Text strong>v{v.versionNumber}</Text>
                  <Text type="secondary" style={{ fontSize: 12 }}>
                    {v.createdAt ? new Date(v.createdAt).toLocaleString('zh-CN') : ''}
                  </Text>
                </Space>
                {v.changeDescription && <br />}
                {v.changeDescription && <Text type="secondary" style={{ fontSize: 11 }}>{v.changeDescription}</Text>}
              </Radio>
            ))}
          </Radio.Group>
        )}
        {!loading && versions.length === 0 && (
          <Text type="secondary">暂无历史版本，只能发布当前版本。保存应用后可在版本管理中创建新版本。</Text>
        )}

        {/* 步骤2: 确认发布 */}
        <div style={{ marginTop: 16, display: 'flex', gap: 8 }}>
          <Button type="primary" icon={<RocketOutlined />} onClick={handlePublish} loading={publishing}>
            确认发布
          </Button>
        </div>

        {/* 发布结果 */}
        {publishedSlug && (
          <Alert
            style={{ marginTop: 16 }}
            type="success"
            showIcon
            message="发布成功"
            description={
              <div>
                <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginTop: 4 }}>
                  <Input value={publishedSlug} readOnly style={{ flex: 1 }} />
                  <Button icon={<CopyOutlined />} onClick={copyLink}>复制</Button>
                </div>
                <div style={{ marginTop: 8 }}>
                  <a href={publishedSlug} target="_blank" rel="noopener noreferrer">
                    <LinkOutlined /> 在新窗口打开
                  </a>
                </div>
              </div>
            }
          />
        )}

        {/* 已发布链接管理 */}
        {publishedUrls.length > 0 && (
          <>
            <Typography.Title level={5} style={{ marginTop: 20, marginBottom: 8 }}>📋 已发布链接</Typography.Title>
            <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
              {publishedUrls.map((url: any) => {
                const fullUrl = `${window.location.origin}/ontomind/workshop/run/${url.slug}${url.versionLabel ? '/' + url.versionLabel : ''}`;
                const isActive = url.status === 'ACTIVE';
                return (
                  <div key={url.id} style={{
                    display: 'flex', alignItems: 'center', justifyContent: 'space-between',
                    padding: '6px 10px', background: isActive ? '#f6ffed' : '#fffbe6',
                    border: '1px solid #f0f0f0', borderRadius: 6, gap: 8,
                  }}>
                    <div style={{ flex: 1, minWidth: 0 }}>
                      <Space size={4}>
                        <Typography.Text style={{ fontSize: 12, fontFamily: 'monospace' }} ellipsis>
                          {fullUrl}
                        </Typography.Text>
                        <Tag color={isActive ? 'green' : 'orange'} style={{ fontSize: 10, margin: 0 }}>
                          {isActive ? '在线' : '已下线'}
                        </Tag>
                      </Space>
                    </div>
                    <Space size={4}>
                      <Button size="small"
                        onClick={() => {
                          workshopAppApi.updatePublishedUrlStatus(appId, url.id, isActive ? 'STOPPED' : 'ACTIVE').then(() => refreshUrls());
                        }}
                      >
                        {isActive ? '⏸ 下线' : '▶ 上线'}
                      </Button>
                      <Popconfirm title="确定删除此发布链接？" onConfirm={() => {
                        workshopAppApi.deletePublishedUrl(appId, url.id).then(() => refreshUrls());
                      }}>
                        <Button size="small" danger>删除</Button>
                      </Popconfirm>
                      <Button size="small" onClick={() => copyToClipboard(fullUrl)}>
                        复制
                      </Button>
                    </Space>
                  </div>
                );
              })}
            </div>
          </>
        )}
      </div>
    </Modal>
  );
};

export default PublishDialog;
