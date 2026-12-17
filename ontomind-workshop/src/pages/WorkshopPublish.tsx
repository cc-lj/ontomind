/**
 * WorkshopPublish — 发布管理页面
 * 选版本 → 确认发布 → 生成链接 → 管理已发布链接
 */
import React, { useState, useEffect } from 'react';
import { useParams, useNavigate } from 'react-router-dom';
import {
  Layout, Typography, Button, Space, Radio, message, Alert, Spin, Empty,
  Tag, Popconfirm, Input, Card, Divider, List,
} from 'antd';
import { RocketOutlined, CopyOutlined, LinkOutlined, ArrowLeftOutlined } from '@ant-design/icons';
import { workshopAppApi } from '@workshop/api/index';
import { getMockApp } from '@workshop/api/mock';
import type { WorkshopApp } from '@workshop/types';

const { Header, Content } = Layout;
const { Title, Text } = Typography;

interface VersionInfo {
  id: string; versionNumber: number; changeDescription: string; createdAt: string;
}

const copyToClipboard = async (text: string) => {
  try {
    await navigator.clipboard.writeText(text);
    message.success('已复制');
  } catch {
    // Fallback for non-HTTPS / older browsers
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

const WorkshopPublish: React.FC = () => {
  const { appId } = useParams<{ appId: string }>();
  const navigate = useNavigate();
  const [app, setApp] = useState<WorkshopApp | null>(null);
  const [versions, setVersions] = useState<VersionInfo[]>([]);
  const [loading, setLoading] = useState(true);
  const [selectedVersion, setSelectedVersion] = useState<string>('current');
  const [publishing, setPublishing] = useState(false);
  const [publishedSlug, setPublishedSlug] = useState('');
  const [publishedUrls, setPublishedUrls] = useState<any[]>([]);

  useEffect(() => {
    if (!appId) return;
    const data = getMockApp(appId);
    if (data) setApp(data);
    Promise.all([
      workshopAppApi.getVersions(appId).then((r: any) => setVersions(r?.data || [])).catch(() => {}),
      workshopAppApi.getPublishedUrls(appId).then((r: any) => setPublishedUrls(r?.data || [])).catch(() => {}),
    ]).finally(() => setLoading(false));
  }, [appId]);

  const refreshUrls = () => {
    if (!appId) return;
    workshopAppApi.getPublishedUrls(appId).then((r: any) => setPublishedUrls(r?.data || [])).catch(() => {});
  };

  const handlePublish = async () => {
    if (!appId) return;
    setPublishing(true);
    try {
      const versionLabel = selectedVersion === 'current'
        ? `v${(versions[0]?.versionNumber || 0) + 1}`
        : `v${versions.find(v => v.id === selectedVersion)?.versionNumber || 1}`;

      // 确保应用存在于服务器（404 → 先创建再重试）
      const withRetry = async (fn: () => Promise<any>) => {
        try { return await fn(); } catch (e: any) {
          if (e?.response?.status === 404 || e?.status === 404) {
            const appJson = app ? JSON.stringify(app) : '{}';
            await workshopAppApi.create({ ...app, configJson: appJson } as any);
            return await fn();
          }
          throw e;
        }
      };

      const res = await withRetry(() => workshopAppApi.publish(appId)) as any;
      const slug = res?.data?.slug || '';
      if (slug) {
        setPublishedSlug(`${window.location.origin}/ontomind/workshop/run/${slug}/${versionLabel}`);
        refreshUrls();
        message.success('发布成功！');
      }
    } catch (e: any) {
      console.warn('[WorkshopPublish] 发布失败:', e?.message || e);
      message.error('发布失败，请确认应用已同步到服务器');
    }
    setPublishing(false);
  };

  const stopUrl = (urlId: string, currentStatus: string) => {
    if (!appId) return;
    workshopAppApi.updatePublishedUrlStatus(appId, urlId, currentStatus === 'ACTIVE' ? 'STOPPED' : 'ACTIVE')
      .then(refreshUrls);
  };

  const deleteUrl = (urlId: string) => {
    if (!appId) return;
    workshopAppApi.deletePublishedUrl(appId, urlId).then(refreshUrls);
  };

  if (loading) return <div style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', height: '100vh' }}><Spin size="large" /></div>;

  return (
    <Layout style={{ minHeight: '100vh', background: '#f0f2f5' }}>
      <Header style={{ background: '#0a2540', padding: '0 24px', display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
        <Space>
          <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => navigate(`/workshop/app/${appId}`)} style={{ color: '#fff' }}>
            返回编辑
          </Button>
          <Title level={4} style={{ color: '#fff', margin: 0 }}>发布管理 — {app?.name || ''}</Title>
        </Space>
      </Header>

      <Content style={{ padding: 24, maxWidth: 900, margin: '0 auto', width: '100%' }}>
        {/* 新建发布 */}
        <Card title="🚀 新建发布" style={{ marginBottom: 24 }}>
          <Text strong>选择发布版本</Text>
          <div style={{ margin: '12px 0' }}>
            <Radio.Group value={selectedVersion} onChange={e => setSelectedVersion(e.target.value)}>
              <Radio value="current" style={{ display: 'block', padding: '8px 12px', background: '#f6ffed', borderRadius: 6, marginBottom: 8 }}>
                <Text strong>当前版本（最新）</Text>
              </Radio>
              {versions.map(v => (
                <Radio key={v.id} value={v.id} style={{ display: 'block', padding: '8px 12px', border: '1px solid #f0f0f0', borderRadius: 6, marginBottom: 4 }}>
                  <Space>
                    <Text strong>v{v.versionNumber}</Text>
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      {v.createdAt ? new Date(v.createdAt).toLocaleString('zh-CN') : ''}
                    </Text>
                  </Space>
                  {v.changeDescription && <br />}
                  {v.changeDescription && <Text type="secondary">{v.changeDescription}</Text>}
                </Radio>
              ))}
            </Radio.Group>
          </div>
          {versions.length === 0 && <Text type="secondary">暂无历史版本，只能发布当前版本</Text>}

          <Button type="primary" size="large" icon={<RocketOutlined />} onClick={handlePublish} loading={publishing} style={{ marginTop: 16 }}>
            确认发布
          </Button>

          {publishedSlug && (
            <Alert style={{ marginTop: 16 }} type="success" showIcon message="发布成功" description={
              <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
                <Input value={publishedSlug} readOnly style={{ flex: 1 }} />
                <Button icon={<CopyOutlined />} onClick={() => copyToClipboard(publishedSlug)}>复制</Button>
                <a href={publishedSlug} target="_blank" rel="noopener" style={{ whiteSpace: 'nowrap' }}><LinkOutlined /> 打开</a>
              </div>
            } />
          )}
        </Card>

        {/* 已发布链接 */}
        <Card title={`📋 已发布链接 (${publishedUrls.length})`}>
          {publishedUrls.length === 0 ? (
            <Empty description="暂无发布记录" image={Empty.PRESENTED_IMAGE_SIMPLE} />
          ) : (
            <List dataSource={publishedUrls} renderItem={(url: any) => {
              const fullUrl = `${window.location.origin}/ontomind/workshop/run/${url.slug}${url.versionLabel ? '/' + url.versionLabel : ''}`;
              const isActive = url.status === 'ACTIVE';
              return (
                <List.Item actions={[
                  <Button size="small" onClick={() => stopUrl(url.id, url.status)}>
                    {isActive ? '⏸ 下线' : '▶ 上线'}
                  </Button>,
                  <Popconfirm title="确定删除？" onConfirm={() => deleteUrl(url.id)}>
                    <Button size="small" danger>删除</Button>
                  </Popconfirm>,
                  <Button size="small" onClick={() => copyToClipboard(fullUrl)}>复制</Button>,
                ]}>
                  <List.Item.Meta
                    title={<Space>
                      <Text code style={{ fontSize: 12 }}>{fullUrl}</Text>
                      <Tag color={isActive ? 'green' : 'orange'}>{isActive ? '在线' : '已下线'}</Tag>
                    </Space>}
                    description={url.createdAt ? new Date(url.createdAt).toLocaleString('zh-CN') : ''}
                  />
                </List.Item>
              );
            }} />
          )}
        </Card>
      </Content>
    </Layout>
  );
};

export default WorkshopPublish;
