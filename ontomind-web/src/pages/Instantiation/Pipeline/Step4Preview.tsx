import React, { useState, useEffect, useCallback, useRef } from 'react';
import {
  Button, Space, message, Spin, Alert, Typography, Card,
  Modal, Result, Tag, Upload,
} from 'antd';
import {
  DownloadOutlined, CopyOutlined,
  EditOutlined, ArrowLeftOutlined, ArrowRightOutlined,
  FileTextOutlined, CodeOutlined, EyeOutlined,
  ReloadOutlined, UploadOutlined,
} from '@ant-design/icons';
import {
  getPipelineTask, getTtlPreview, getTtlInfo, getTtlFullContent,
  saveTtlContent, replaceTtlFile,
} from '@/api/instantiation';
import type { TtlEditMode, TtlInfo, TtlSource } from '@/api/instantiation';
import type { PipelineTask } from '@/types/instantiation';
import AceEditor from 'react-ace';
import { copyToClipboard } from '@/utils/clipboard';
import 'ace-builds/src-noconflict/mode-sparql';
import 'ace-builds/src-noconflict/theme-tomorrow_night';
import 'ace-builds/src-noconflict/ext-language_tools';

const { Text } = Typography;

interface Step4Props {
  taskId: string;
  currentStep: number;
  stepIndex: number;
  onNext: () => void;
  onPrev: () => void;
}

const SOURCE_LABEL: Record<TtlSource, string> = {
  disk_merged: '磁盘合并文件',
  disk_instances: '实例文件 + 本体头',
  db: '平台数据库',
  none: '未就绪',
};

const EDIT_MODE_LABEL: Record<TtlEditMode, string> = {
  full: '在线编辑',
  replace: '下载后上传替换',
  none: '仅预览/下载',
};

const formatBytes = (bytes?: number) => {
  if (!bytes || bytes <= 0) return '-';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
};

const apiError = (e: any, fallback: string) =>
  e?.response?.data?.message || e?.message || fallback;

/** 版本冲突：后端返回 TTL_VERSION_CONFLICT，或 HTTP 409（防全局异常处理改写消息） */
const isVersionConflict = (e: any) => {
  const msg = apiError(e, '');
  return e?.response?.status === 409
    || msg.startsWith('TTL_VERSION_CONFLICT')
    || msg.includes('已被其他操作更新');
};

/** 从预览响应里摘出能力元数据，合并回 ttlInfo（预览响应是更权威的版本/来源） */
const pickTtlMeta = (data: Partial<TtlInfo>): Partial<TtlInfo> => {
  const meta: Partial<TtlInfo> = {
    ready: data.ready,
    source: data.source,
    editMode: data.editMode,
    editable: data.editable,
    totalBytes: data.totalBytes,
    version: data.version,
    stale: data.stale,
    busy: data.busy,
    loadable: data.loadable,
    readyReason: data.readyReason,
    editedAt: data.editedAt,
    inlineEditMaxBytes: data.inlineEditMaxBytes,
    replaceUploadMaxBytes: data.replaceUploadMaxBytes,
  };
  // 预览响应未携带的字段不要覆盖 ttl-info 里的已有值（例如 editedAt）
  Object.keys(meta).forEach((key) => {
    if (meta[key as keyof TtlInfo] === undefined) delete meta[key as keyof TtlInfo];
  });
  return meta;
};

const Step4Preview: React.FC<Step4Props> = ({ taskId, currentStep, stepIndex, onNext, onPrev }) => {
  const [task, setTask] = useState<PipelineTask | null>(null);
  const [loading, setLoading] = useState(false);
  const [ttlContent, setTtlContent] = useState('');
  const [ttlLoading, setTtlLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [replacing, setReplacing] = useState(false);
  const [editorLoading, setEditorLoading] = useState(false);
  // 仅作为打开编辑器时的初始全文；编辑过程由 Ace 内部文档承载，
  // 不做受控回写，避免每次按键复制整份大字符串造成卡顿
  const [editedContent, setEditedContent] = useState('');
  const aceRef = useRef<any>(null);
  const [editModalOpen, setEditModalOpen] = useState(false);
  const [fileId, setFileId] = useState<string | null>(null);
  const [ttlInfo, setTtlInfo] = useState<TtlInfo | null>(null);
  const [infoLoading, setInfoLoading] = useState(false);

  // 分页预览
  const [offset, setOffset] = useState(0);
  const [totalLines, setTotalLines] = useState(0);
  const PAGE_SIZE = 2000;
  // 预览请求序号：快速翻页/重复触发时只采纳最新响应，避免旧页覆盖新页
  const previewReqRef = useRef(0);

  const fetchTask = useCallback(async () => {
    setLoading(true);
    try {
      const taskData = await getPipelineTask(taskId);
      setTask(taskData);
      setFileId(taskData.id);
    } catch {
      message.error('获取任务数据失败');
    }
    setLoading(false);
  }, [taskId]);

  const refreshTtlInfo = useCallback(async () => {
    if (!fileId) return null;
    setInfoLoading(true);
    try {
      const info = await getTtlInfo(fileId);
      setTtlInfo(info);
      return info;
    } catch (e) {
      message.error(apiError(e, '获取 TTL 状态失败'));
      return null;
    } finally {
      setInfoLoading(false);
    }
  }, [fileId]);

  const fetchTtlPreview = useCallback(async (pageOffset?: number) => {
    if (!fileId) return;
    const reqId = ++previewReqRef.current;
    const off = pageOffset ?? offset;
    setTtlLoading(true);
    try {
      const data = await getTtlPreview(fileId, off, PAGE_SIZE);
      if (reqId !== previewReqRef.current) return; // 已被更新的请求取代
      setTtlContent(data.content || '');
      setTotalLines(data.totalLines || 0);
      setTtlInfo(prev => (prev ? ({ ...prev, ...pickTtlMeta(data) } as TtlInfo) : data));
    } catch (e: any) {
      if (reqId !== previewReqRef.current) return;
      // 未就绪/生成中由状态卡片展示，这里不重复弹错
      const msg = apiError(e, '获取TTL预览失败');
      if (!msg.startsWith('TTL_NOT_READY') && !msg.startsWith('TTL_BUSY')) {
        message.error(msg);
      }
    } finally {
      if (reqId === previewReqRef.current) setTtlLoading(false);
    }
  }, [fileId, offset]);

  useEffect(() => {
    fetchTask();
  }, [fetchTask]);

  useEffect(() => {
    if (fileId) refreshTtlInfo();
  }, [fileId, refreshTtlInfo]);

  // 就绪后拉预览；未就绪不请求，避免把后端的就绪错误当异常弹窗
  useEffect(() => {
    if (fileId && ttlInfo?.ready) fetchTtlPreview();
  }, [fileId, offset, ttlInfo?.ready, fetchTtlPreview]);

  // 内容变短后回夹 offset，避免停留在越界空页
  useEffect(() => {
    if (totalLines > 0 && offset >= totalLines && offset > 0) {
      setOffset(Math.max(0, Math.floor((totalLines - 1) / PAGE_SIZE) * PAGE_SIZE));
    }
  }, [totalLines, offset]);

  // 当 Step4 变为活跃步骤时（从 Step3 导航回来），刷新状态与 TTL 内容
  useEffect(() => {
    if (currentStep === stepIndex && fileId) {
      refreshTtlInfo().then(info => {
        if (info?.ready) fetchTtlPreview();
      });
    }
  }, [currentStep]);

  const handleDownload = () => {
    if (!fileId) return;
    const a = document.createElement('a');
    a.href = `/ontomind/api/v1/instantiation/pipeline/preview/${fileId}/download`;
    a.download = `${task?.name || 'output'}.ttl`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    message.success('TTL文件下载中');
  };

  const handleCopy = () => {
    copyToClipboard(ttlContent);
    message.success('TTL内容已复制到剪贴板');
  };

  const handleOpenEditor = async () => {
    if (!fileId || ttlInfo?.editMode !== 'full') return;
    setEditorLoading(true);
    try {
      // 拉全文而不是只编辑当前分页，避免保存时把整份 TTL 覆盖成 2000 行
      const full = await getTtlFullContent(fileId);
      setEditedContent(full.content || '');
      // 首次物化后 version/size/editMode 以全文响应为准，避免保存时拿旧版本必然冲突
      setTtlInfo(prev => (prev ? ({
        ...prev,
        ...pickTtlMeta(full),
        version: full.version,
      } as TtlInfo) : full));
      setEditModalOpen(true);
    } catch (e: any) {
      message.error(apiError(e, '加载 TTL 全文失败'));
      refreshTtlInfo();
    } finally {
      setEditorLoading(false);
    }
  };

  const handleSaveEdit = async () => {
    if (!fileId) return;
    // 非受控编辑器：保存时从 Ace 文档取最新内容（取不到再回退初始值）
    const content: string = aceRef.current?.editor?.getValue?.() ?? editedContent;
    setSaving(true);
    try {
      await saveTtlContent(fileId, content, ttlInfo?.version);
      setEditModalOpen(false);
      message.success('TTL内容已保存');
      await refreshTtlInfo();
      await fetchTtlPreview();
    } catch (e: any) {
      if (isVersionConflict(e)) {
        message.warning('TTL 已被更新，请重新打开编辑器后再修改');
        // 关闭旧编辑器，避免用户拿着过期全文再次覆盖
        setEditModalOpen(false);
        await refreshTtlInfo();
        await fetchTtlPreview();
      } else {
        message.error(apiError(e, '保存失败'));
      }
    }
    setSaving(false);
  };

  const performReplaceUpload = async (file: File) => {
    setReplacing(true);
    try {
      await replaceTtlFile(fileId!, file, ttlInfo?.version);
      message.success('TTL 文件已替换');
      setOffset(0);
      await refreshTtlInfo();
      await fetchTtlPreview(0);
    } catch (e: any) {
      if (isVersionConflict(e)) {
        message.warning('TTL 已被更新，请刷新后重新上传');
        await refreshTtlInfo();
      } else {
        message.error(apiError(e, '上传替换失败'));
      }
    } finally {
      setReplacing(false);
    }
  };

  const handleReplaceUpload = (file: File) => {
    if (!fileId || replacing) return;
    if (!file.name.toLowerCase().endsWith('.ttl')) {
      message.warning('请上传 .ttl 格式的 Turtle 文件');
      return;
    }
    const max = ttlInfo?.replaceUploadMaxBytes;
    if (max && file.size > max) {
      message.error(`文件超过上传上限 ${formatBytes(max)}，请调参后重新生成或线下处理`);
      return;
    }
    // 整体替换不可撤销（服务端会留一份 .bak），先确认再上传
    Modal.confirm({
      title: '确认替换 TTL 文件？',
      content: `将用「${file.name}」整体替换当前 TTL（${formatBytes(ttlInfo?.totalBytes)}），替换前自动保留一份 .bak。`,
      okText: '确认替换',
      cancelText: '取消',
      onOk: () => performReplaceUpload(file),
    });
  };

  const canGoPrev = offset >= PAGE_SIZE;
  const canGoNext = offset + PAGE_SIZE < totalLines;
  const notReady = !loading && !!ttlInfo && !ttlInfo.ready;
  const busy = !!ttlInfo?.busy;
  const editMode: TtlEditMode = ttlInfo?.editMode || 'none';

  const editHint = editMode === 'full'
    ? `在线编辑（上限 ${formatBytes(ttlInfo?.inlineEditMaxBytes || 0)}）`
    : editMode === 'replace'
      ? `文件较大，请下载编辑后上传替换（上限 ${formatBytes(ttlInfo?.replaceUploadMaxBytes || 0)}）`
      : '文件过大或尚未就绪，仅支持预览/下载';

  const renderNotReady = () => (
    <Result
      status="warning"
      title="尚未生成实例 TTL"
      subTitle={busy
        ? '实例生成进行中，完成后即可预览和编辑。'
        : (ttlInfo?.readyReason || '请先完成 Step3 实例生成，再预览或编辑 TTL。')}
      extra={
        <Button type="primary" onClick={onPrev}>
          去完成实例生成
        </Button>
      }
    />
  );

  return (
    <Spin spinning={loading || infoLoading}>
      <Alert
        message="第四步：TTL预览与编辑"
        description="查看生成的完整Turtle文件内容。编辑会写回实例加载实际读取的同一份文件。"
        type="info" showIcon style={{ marginBottom: 16 }}
      />

      {notReady ? renderNotReady() : (
        <>
          {ttlInfo?.stale && (
            <Alert
              type="warning"
              showIcon
              style={{ marginBottom: 12 }}
              message="映射已变更，当前 TTL 是上次生成结果"
              description="建议返回 Step3 重新生成实例，避免加载与最新映射不一致的数据。"
            />
          )}
          {busy && (
            <Alert
              type="info"
              showIcon
              style={{ marginBottom: 12 }}
              message="实例生成进行中"
              description="生成完成前禁止编辑/替换 TTL，避免手工修改被生成结果覆盖。"
            />
          )}

          {/* 工具栏 */}
          <Card size="small" style={{ marginBottom: 16 }}>
            <Space wrap>
              <Button icon={<EyeOutlined />} disabled={!canGoPrev}
                onClick={() => setOffset(Math.max(0, offset - PAGE_SIZE))}>
                上一页
              </Button>
              <Button icon={<EyeOutlined />} disabled={!canGoNext}
                onClick={() => setOffset(offset + PAGE_SIZE)}>
                下一页
              </Button>
              <Text type="secondary" style={{ fontSize: 12 }}>
                {offset + 1} - {Math.min(offset + PAGE_SIZE, totalLines)} / 共 {totalLines} 行
              </Text>
              <Tag color={ttlInfo?.source === 'disk_merged' ? 'purple' : 'blue'}>
                {SOURCE_LABEL[ttlInfo?.source || 'none']}
              </Tag>
              <Tag>{EDIT_MODE_LABEL[editMode]}</Tag>
              <Text type="secondary" style={{ fontSize: 12 }}>{formatBytes(ttlInfo?.totalBytes)}</Text>
              {ttlInfo?.editedAt && (
                <Text type="secondary" style={{ fontSize: 12 }}>
                  最后编辑：{new Date(ttlInfo.editedAt).toLocaleString('zh-CN')}
                </Text>
              )}
            </Space>
            <Space wrap style={{ marginLeft: 16 }}>
              <Button
                icon={<EditOutlined />}
                onClick={handleOpenEditor}
                loading={editorLoading}
                disabled={editMode !== 'full' || busy}
                title={busy ? '实例生成进行中，暂不能编辑' : editHint}
              >
                编辑TTL
              </Button>
              {editMode === 'replace' && (
                <Upload
                  accept=".ttl"
                  showUploadList={false}
                  beforeUpload={(file) => {
                    handleReplaceUpload(file as File);
                    return false;
                  }}
                >
                  <Button icon={<UploadOutlined />} loading={replacing} disabled={busy} title={editHint}>
                    上传替换
                  </Button>
                </Upload>
              )}
              <Button icon={<CopyOutlined />} onClick={handleCopy}>
                {totalLines > PAGE_SIZE ? '复制本页' : '复制'}
              </Button>
              <Button icon={<DownloadOutlined />} onClick={handleDownload}>下载TTL文件</Button>
              <Button icon={<ReloadOutlined />} onClick={onPrev}>重新生成</Button>
            </Space>
            {editMode !== 'full' && (
              <div style={{ marginTop: 8 }}>
                <Text type="secondary" style={{ fontSize: 12 }}>{editHint}</Text>
              </div>
            )}
          </Card>

          {/* TTL 内容展示 */}
          <Card
            title={<Space><CodeOutlined /><span>TTL 文件内容</span></Space>}
            size="small"
          >
            {ttlLoading ? (
              <div style={{ textAlign: 'center', padding: 60 }}><Spin size="large" /></div>
            ) : (
              <pre style={{
                background: '#1e1e1e', color: '#d4d4d4',
                padding: 20, borderRadius: 8,
                fontSize: 12, lineHeight: 1.7,
                maxHeight: '55vh', overflow: 'auto',
                fontFamily: 'Consolas, Monaco, "Courier New", monospace',
                whiteSpace: 'pre-wrap', wordBreak: 'break-word',
                margin: 0,
                border: '1px solid #303030',
              }}>
                {ttlContent || '暂无TTL内容'}
              </pre>
            )}
          </Card>

          <div style={{ marginTop: 24, display: 'flex', justifyContent: 'space-between' }}>
            <Button icon={<ArrowLeftOutlined />} onClick={onPrev}>上一步</Button>
            <Button
              type="primary"
              icon={<ArrowRightOutlined />}
              onClick={onNext}
              disabled={!ttlInfo?.ready || busy}
              title={!ttlInfo?.ready ? (ttlInfo?.readyReason || '尚未生成实例 TTL') : undefined}
            >
              下一步：加载到Jena
            </Button>
          </div>
        </>
      )}

      {/* TTL 编辑弹窗（全文） */}
      <Modal
        title={<Space><FileTextOutlined /><span>编辑 TTL 全文</span>
          {ttlInfo?.version && <Text type="secondary" style={{ fontSize: 12 }}>版本 {ttlInfo.version}</Text>}
        </Space>}
        open={editModalOpen}
        onCancel={() => setEditModalOpen(false)}
        onOk={handleSaveEdit}
        okText="保存"
        confirmLoading={saving}
        width="85%"
        destroyOnClose={false}
      >
        {editedContent.length > 500_000 && (
          <Alert
            type="info"
            showIcon
            style={{ marginBottom: 8 }}
            message="大文件编辑可能较慢"
            description="如只需局部修改，建议关闭编辑器改用「下载→编辑→上传替换」。"
          />
        )}
        <AceEditor
          ref={aceRef}
          mode="sparql"
          theme="tomorrow_night"
          value={editedContent}
          // 必须受控同步：react-ace 在 componentDidUpdate 里发现 editor 内容与 value 不一致会
          // setValue 回写。列表页 5s/30s 轮询会触发父组件重渲染，若 onChange 不更新 state，
          // 用户编辑到一半就会被重置回打开时的旧内容，保存后仍是旧 TTL。
          onChange={(value) => setEditedContent(value)}
          name="ttl-editor"
          editorProps={{ $blockScrolling: true }}
          setOptions={{
            fontSize: 13,
            showPrintMargin: false,
            showGutter: true,
            highlightActiveLine: true,
            tabSize: 2,
            useSoftTabs: true,
          }}
          style={{
            width: '100%',
            minHeight: '60vh',
            borderRadius: 4,
          }}
        />
      </Modal>
    </Spin>
  );
};

export default Step4Preview;
