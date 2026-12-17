import React, { useState, useEffect, useRef, useCallback } from 'react';
import {
  Modal, Button, Space, Tag, Typography, Select, Input, message, Row, Col, Divider, TreeSelect, Spin,
} from 'antd';
import {
  ThunderboltOutlined, LoadingOutlined, CheckCircleOutlined, CloseCircleOutlined,
  StopOutlined,
} from '@ant-design/icons';
import { getDomainSummaries, streamDiscovery, fetchDefaultDiscoveryPrompt, type DomainSummary } from '@/api/tableRelationship';
import ModelSelector from './ModelSelector';
import { listAllCompletedFiles, downloadFileBlob, type FileUploadRecord } from '@/api/fileUpload';

const { Text } = Typography;

type Phase = 'config' | 'streaming' | 'done';

interface DiscoverResult {
  fkCount: number;
  colCount: number;
  inferredFkCount: number;
  bridgeCount: number;
  llmCount: number;
  totalCount: number;
  versionId: string;
  versionLabel: string;
}

interface Props {
  open: boolean;
  domainId: string | null;
  onClose: () => void;
  onCompleted: () => void;
}

const DiscoverDialog: React.FC<Props> = ({ open, domainId, onClose, onCompleted }) => {
  const [phase, setPhase] = useState<Phase>('config');
  const [selectedDomainId, setSelectedDomainId] = useState<string | null>(null);
  const [providerId, setProviderId] = useState<string | null>(null);
  const [modelId, setModelId] = useState<string | null>(null);
  const [versionLabel, setVersionLabel] = useState('');
  const [contextText, setContextText] = useState('');
  const [systemPrompt, setSystemPrompt] = useState('');
  const [showPromptEditor, setShowPromptEditor] = useState(false);
  const [domains, setDomains] = useState<DomainSummary[]>([]);

  // 文件列表（辅助上下文）state
  const [fileList, setFileList] = useState<FileUploadRecord[]>([]);
  const [fileLoading, setFileLoading] = useState(false);
  const [checkedFileIds, setCheckedFileIds] = useState<string[]>([]);
  const [fileContentCache, setFileContentCache] = useState<Map<string, string>>(new Map());

  // Streaming state
  const [streamOutput, setStreamOutput] = useState('');
  const [result, setResult] = useState<DiscoverResult | null>(null);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const abortRef = useRef<AbortController | null>(null);
  const outputRef = useRef<HTMLDivElement>(null);

  // 从后端拉取默认系统提示词（由后端统一维护，避免前端硬编码与后端漂移）
  const loadDefaultPrompt = useCallback(async () => {
    try {
      const p = await fetchDefaultDiscoveryPrompt();
      setSystemPrompt(p || '');
    } catch {
      setSystemPrompt('');
    }
  }, []);

  // 加载领域列表 & 重置状态
  useEffect(() => {
    if (open) {
      getDomainSummaries('default').then((res: any) => {
        const list = Array.isArray(res) ? res : [];
        setDomains(list);
      }).catch(() => {});
      // 重置状态
      setPhase('config');
      setSelectedDomainId(domainId);
      setSystemPrompt('');
      loadDefaultPrompt();
      setShowPromptEditor(false);
      setVersionLabel('');
      setContextText('');
      setStreamOutput('');
      setResult(null);
      setErrorMsg(null);
      // 重置文件状态
      setFileList([]);
      setCheckedFileIds([]);
      setFileContentCache(new Map());
      // 加载文件列表
      loadFileList();
    }
  }, [open, domainId]);

  // 自动滚动
  useEffect(() => {
    if (outputRef.current) {
      outputRef.current.scrollTop = outputRef.current.scrollHeight;
    }
  }, [streamOutput]);

  // ===== File List (Auxiliary Context) Handlers =====

  const formatFileSize = (bytes: number) => {
    if (bytes === 0) return '0 B';
    const k = 1024;
    const sizes = ['B', 'KB', 'MB', 'GB'];
    const i = Math.floor(Math.log(bytes) / Math.log(k));
    return `${(bytes / Math.pow(k, i)).toFixed(2)} ${sizes[i]}`;
  };

  // Build tree data for TreeSelect, same pattern as 文件转MD → 选择源文件
  const buildFileTreeData = useCallback((files: FileUploadRecord[]) => {
    if (!files || files.length === 0) return [];
    const folderMap = new Map<string, { title: string; value: string; key: string; selectable: boolean; children: any[] }>();
    files.forEach(f => {
      const folderKey = f.tenantId && f.tenantId !== 'default' ? f.tenantId : 'default';
      const folderLabel = f.tenantId && f.tenantId !== 'default' ? f.tenantId : '根目录';
      if (!folderMap.has(folderKey)) {
        folderMap.set(folderKey, {
          title: folderLabel,
          value: `__folder_${folderKey}`,
          key: `__folder_${folderKey}`,
          selectable: false,
          children: [],
        });
      }
      folderMap.get(folderKey)!.children.push({
        title: `${f.originalFilename} (${formatFileSize(f.fileSize)})`,
        value: f.id,
        key: f.id,
      });
    });
    // 只有一个文件夹时，直接平铺文件（和文件转MD一致）
    if (folderMap.size === 1 && folderMap.has('default')) {
      return folderMap.get('default')!.children;
    }
    const rootFiles: any[] = [];
    folderMap.forEach(node => {
      node.children.sort((a: any, b: any) => String(a.title || '').localeCompare(String(b.title || '')));
      rootFiles.push(node);
    });
    rootFiles.sort((a, b) => (a.key === '__folder_default' ? -1 : b.key === '__folder_default' ? 1 : 0));
    return rootFiles;
  }, []);

  const loadFileList = useCallback(async () => {
    setFileLoading(true);
    try {
      const files = await listAllCompletedFiles().catch(() => []);
      setFileList(files);
    } catch { /* ignore */ }
    finally { setFileLoading(false); }
  }, []);

  // 文件树搜索过滤：按文件名（含大小后缀）与文件夹名匹配，跨文件夹递归命中（同 Markdown 提取本体选择文件下拉框）
  const filterFileTreeNode = useCallback((input: string, node: any) => {
    const title = String(node?.title ?? node?.label ?? '');
    return title.toLowerCase().includes(input.toLowerCase());
  }, []);

  // Format file content as LLM reference context
  const formatFileForContext = (filename: string, content: string): string => {
    const lines: string[] = [];
    lines.push(`## 参考文件: ${filename}`);
    const maxLen = 8000;
    const truncated = content.length > maxLen ? content.substring(0, maxLen) + '\n\n... (内容已截断，完整文件请查看原始文档)' : content;
    lines.push('');
    lines.push(truncated);
    return lines.join('\n');
  };

  // Handle TreeSelect onChange — 选择/取消选择文件
  const handleFileSelect = useCallback(async (keys: string[]) => {
    // 过滤掉文件夹节点
    const fileIds = keys.filter(k => !k.startsWith('__folder_'));
    setCheckedFileIds(fileIds);

    const prevCached = new Set(fileContentCache.keys());
    const newKeys = fileIds.filter(k => !prevCached.has(k));
    const removedKeys = Array.from(prevCached).filter(k => !fileIds.includes(k));

    const cache = new Map(fileContentCache);
    for (const k of removedKeys) cache.delete(k);

    for (const fileId of newKeys) {
      const file = fileList.find(f => f.id === fileId);
      if (!file) continue;
      try {
        const blob = await downloadFileBlob(fileId);
        const text = await blob.text();
        cache.set(fileId, text);
      } catch {
        cache.set(fileId, `[无法读取文件内容: ${file?.originalFilename || fileId}]`);
      }
    }
    setFileContentCache(cache);

    const parts: string[] = [];
    for (const [id, content] of cache) {
      const file = fileList.find(f => f.id === id);
      parts.push(formatFileForContext(file?.originalFilename || id, content));
    }
    setContextText(parts.join('\n\n---\n\n'));
  }, [fileList, fileContentCache]);

  const handleStart = useCallback(async () => {
    if (!selectedDomainId) {
      message.warning('请选择业务领域');
      return;
    }
    if (!providerId || !modelId) {
      message.warning('请选择模型');
      return;
    }
    if (!versionLabel.trim()) {
      message.warning('请设置版本');
      return;
    }

    setPhase('streaming');
    setStreamOutput('');
    setErrorMsg(null);
    setResult(null);

    const controller = new AbortController();
    abortRef.current = controller;

    await streamDiscovery(
      {
        domainId: selectedDomainId,
        providerId: providerId || undefined,
        modelId: modelId || undefined,
        versionLabel: versionLabel.trim(),
        contextText: contextText || undefined,
        systemPrompt: systemPrompt || undefined,
      },
      (msg) => {
        setStreamOutput(prev => prev + (prev ? '\n' : '') + msg);
      },
      (res) => {
        setResult(res);
        setPhase('done');
      },
      (err) => {
        setErrorMsg(err);
        setPhase('done');
      },
      controller.signal,
    );
  }, [selectedDomainId, providerId, modelId, versionLabel, contextText, systemPrompt]);

  const handleStop = useCallback(() => {
    abortRef.current?.abort();
    setPhase('done');
    setErrorMsg('用户已停止');
  }, []);

  const handleClose = useCallback(() => {
    // 流式发现进行中不允许直接关闭（点外部/ESC/右上角 X 都不应让对话消失），
    // 只能通过「停止」按钮显式中止任务
    if (phase === 'streaming') return;
    abortRef.current?.abort();
    onClose();
  }, [onClose, phase]);

  const handleSaveAndClose = useCallback(() => {
    onCompleted();
    onClose();
  }, [onCompleted, onClose]);

  // Cleanup on unmount
  useEffect(() => {
    return () => { abortRef.current?.abort(); };
  }, []);

  // Footer buttons
  const footer = (() => {
    switch (phase) {
      case 'config':
        return [
          <Button key="cancel" onClick={handleClose}>取消</Button>,
          <Button key="start" type="primary" icon={<ThunderboltOutlined />}
            onClick={handleStart} disabled={!selectedDomainId || !modelId || !versionLabel.trim()}>
            开始关系发现
          </Button>,
        ];
      case 'streaming':
        return [
          <Button key="stop" danger icon={<StopOutlined />} onClick={handleStop}>停止</Button>,
        ];
      case 'done':
        return [
          <Button key="close" onClick={handleClose}>关闭</Button>,
          errorMsg && (
            <Button key="retry" type="primary" icon={<ThunderboltOutlined />}
              onClick={() => { setPhase('config'); setStreamOutput(''); setErrorMsg(null); setResult(null); }}>
              重新开始
            </Button>
          ),
          result && !errorMsg && (
            <Button key="save" type="primary" onClick={handleSaveAndClose}>
              保存结果
            </Button>
          ),
        ];
    }
  })();

  return (
    <Modal
      title={
        <Space>
          <ThunderboltOutlined />
          <span>多表关系自动发现</span>
          {phase === 'streaming' && <Tag icon={<LoadingOutlined spin />} color="processing">发现中...</Tag>}
          {phase === 'done' && !errorMsg && <Tag icon={<CheckCircleOutlined />} color="success">已完成</Tag>}
          {phase === 'done' && errorMsg && <Tag icon={<CloseCircleOutlined />} color="error">失败</Tag>}
        </Space>
      }
      open={open}
      onCancel={handleClose}
      width={720}
      footer={footer}
      destroyOnClose
      closable={phase !== 'streaming'}
      maskClosable={phase !== 'streaming'}
      keyboard={phase !== 'streaming'}
    >
      {/* ========== Config Section (always visible, disabled during streaming) ========== */}
      <Row gutter={[16, 12]}>
        <Col span={12}>
          <Text strong>业务领域 <span style={{ color: '#ff4d4f' }}>*</span></Text>
          <Select
            style={{ width: '100%', marginTop: 4 }}
            placeholder="选择业务领域"
            value={selectedDomainId || undefined}
            onChange={setSelectedDomainId}
            showSearch
            optionFilterProp="label"
            disabled={phase !== 'config'}
            options={domains.map((d: any) => {
              const dsInfo = d.dsNames?.length > 0 ? `来源: ${d.dsNames.join(', ')}` : '';
              return {
                value: d.id,
                label: `${d.name} — ${d.tableCount ?? 0} 张表${dsInfo ? ` (${dsInfo})` : ''}`,
              };
            }).sort((a: any, b: any) => a.label.localeCompare(b.label))}
          />
        </Col>
        <Col span={12}>
          <Text strong>选择模型 <span style={{ color: '#ff4d4f' }}>*</span></Text>
          <div style={{ marginTop: 4 }}>
            <ModelSelector
              providerId={providerId}
              modelId={modelId}
              onChange={(pid, mid) => { setProviderId(pid); setModelId(mid); }}
              disabled={phase !== 'config'}
            />
          </div>
        </Col>
        <Col span={24}>
          <Text strong>设置版本 <span style={{ color: '#ff4d4f' }}>*</span></Text>
          <Input
            style={{ marginTop: 4 }}
            placeholder="例如: v1.0-初版、业务分析v1"
            value={versionLabel}
            onChange={e => setVersionLabel(e.target.value)}
            disabled={phase !== 'config'}
          />
        </Col>
      </Row>
      <Divider style={{ margin: '16px 0 8px' }} />

      {/* 选择辅助关系发现信息 */}
      <div>
        <Text strong>选择辅助关系发现信息 (可选)</Text>
        <div style={{ marginTop: 4, color: '#888', fontSize: 12 }}>
          选择已上传的非结构化文件（需求文档、代码片段、ER图文件等），其内容将作为LLM语义分析的参考资料，提升多表关系自动发现的精度。
        </div>

        <Spin spinning={fileLoading} size="small">
          {fileList.length > 0 ? (
            <>
              <TreeSelect
                style={{ width: '100%', marginTop: 6 }}
                placeholder="搜索并选择已上传的文件（含所有子文件夹，可多选）"
                value={checkedFileIds.length > 0 ? checkedFileIds : undefined}
                onChange={(value) => handleFileSelect(Array.isArray(value) ? value : (value ? [value] : []))}
                showSearch
                treeNodeFilterProp="title"
                filterTreeNode={filterFileTreeNode}
                notFoundContent={fileLoading ? '加载中...' : '无匹配文件'}
                allowClear
                disabled={phase !== 'config'}
                treeData={buildFileTreeData(fileList)}
                multiple
                treeCheckable
                showCheckedStrategy={TreeSelect.SHOW_CHILD}
                listHeight={400}
                treeDefaultExpandAll
              />
              {checkedFileIds.length > 0 && (
                <div style={{
                  marginTop: 8, padding: '6px 10px', background: '#f6ffed',
                  borderRadius: 4, border: '1px solid #b7eb8f',
                }}>
                  <Text style={{ fontSize: 12, color: '#52c41a' }}>
                    ✓ 已选择 <strong>{checkedFileIds.length}</strong> 个文件作为参考
                    <Text style={{ color: '#888', fontSize: 11, marginLeft: 8 }}>
                      ({contextText.length} 字符)
                    </Text>
                  </Text>
                  {phase === 'config' && (
                    <div style={{ marginTop: 4, display: 'flex', flexWrap: 'wrap', gap: 4 }}>
                      {checkedFileIds.map(id => {
                        const file = fileList.find(f => f.id === id);
                        return (
                          <Tag key={id} closable color="blue" style={{ fontSize: 11, margin: 0 }}
                            onClose={() => {
                              const newChecked = checkedFileIds.filter(k => k !== id);
                              handleFileSelect(newChecked);
                            }}
                          >
                            {file?.originalFilename || id.substring(0, 8)}
                          </Tag>
                        );
                      })}
                    </div>
                  )}
                </div>
              )}
            </>
          ) : !fileLoading ? (
            <div style={{
              marginTop: 6, padding: 20, textAlign: 'center', color: '#999',
              border: '1px dashed #d9d9d9', borderRadius: 6, fontSize: 13,
            }}>
              暂无可选文件，请先在「非结构化数据管理」中上传文件
            </div>
          ) : null}
        </Spin>
      </div>

      <Divider style={{ margin: '12px 0 8px' }} />

      {/* 系统提示词 */}
      <div>
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
          <Text strong>系统提示词</Text>
          <Space size={4}>
            <Button type="link" size="small"
              onClick={() => setShowPromptEditor(!showPromptEditor)}
              disabled={phase !== 'config'}
            >
              {showPromptEditor ? '收起' : '展开编辑'}
            </Button>
            {showPromptEditor && (
              <Button size="small"
                onClick={() => loadDefaultPrompt()}
                disabled={phase !== 'config'}
              >
                恢复默认
              </Button>
            )}
          </Space>
        </div>
        <div style={{ marginTop: 4, color: '#888', fontSize: 12 }}>
          系统提示词用于指导AI大模型如何分析表结构、利用参考资料及输出关联关系。修改后影响LLM语义发现阶段的行为。
        </div>
        {showPromptEditor ? (
          <Input.TextArea
            style={{ marginTop: 4 }}
            rows={8}
            value={systemPrompt}
            onChange={e => setSystemPrompt(e.target.value)}
            disabled={phase !== 'config'}
            placeholder="输入自定义系统提示词"
          />
        ) : (
          <div
            style={{
              marginTop: 4, padding: '8px 12px', background: '#fff',
              border: '1px solid #d9d9d9', borderRadius: 6,
              fontSize: 12, cursor: phase === 'config' ? 'pointer' : 'default',
              whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis',
              color: '#555', maxHeight: 36, lineHeight: '20px',
            }}
            onClick={() => phase === 'config' && setShowPromptEditor(true)}
          >
            {systemPrompt.split('\n')[0] || '点击展开编辑提示词'}
          </div>
        )}
      </div>

      {/* ========== Streaming / Done Output ========== */}
      {(phase === 'streaming' || phase === 'done') && (
        <>
          <Divider style={{ margin: '12px 0' }} />
          <div>
            <div ref={outputRef} style={{
              background: '#1e1e1e', borderRadius: 8, padding: 16, maxHeight: 300,
              overflow: 'auto', fontFamily: 'Consolas, "Courier New", monospace',
              fontSize: 13, color: '#d4d4d4', lineHeight: 1.7, whiteSpace: 'pre-wrap',
            }}>
              {streamOutput || '等待开始...'}
              {phase === 'streaming' && (
                <span style={{
                  display: 'inline-block', width: 8, height: 16, background: '#1677ff',
                  marginLeft: 2, animation: 'blink 1s step-end infinite',
                }} />
              )}
            </div>

            {/* Result Summary */}
            {result && (
              <div style={{
                marginTop: 12, padding: 12, background: '#f6ffed', borderRadius: 8,
                border: '1px solid #b7eb8f',
              }}>
                <Text strong style={{ fontSize: 14 }}>📊 发现结果</Text>
                <Row gutter={16} style={{ marginTop: 8 }}>
                  <Col span={8}>
                    <div style={{ textAlign: 'center', padding: 8, background: '#fff', borderRadius: 6 }}>
                      <div style={{ fontSize: 24, fontWeight: 700, color: '#52c41a' }}>{result.fkCount}</div>
                      <div style={{ fontSize: 12, color: '#888' }}>FK 关系</div>
                    </div>
                  </Col>
                  <Col span={8}>
                    <div style={{ textAlign: 'center', padding: 8, background: '#fff', borderRadius: 6 }}>
                      <div style={{ fontSize: 24, fontWeight: 700, color: '#1890ff' }}>{result.colCount}</div>
                      <div style={{ fontSize: 12, color: '#888' }}>列名匹配</div>
                    </div>
                  </Col>
                  <Col span={8}>
                    <div style={{ textAlign: 'center', padding: 8, background: '#fff', borderRadius: 6 }}>
                      <div style={{ fontSize: 24, fontWeight: 700, color: '#13c2c2' }}>{result.inferredFkCount}</div>
                      <div style={{ fontSize: 12, color: '#888' }}>推断外键</div>
                    </div>
                  </Col>
                  <Col span={8}>
                    <div style={{ textAlign: 'center', padding: 8, background: '#fff', borderRadius: 6 }}>
                      <div style={{ fontSize: 24, fontWeight: 700, color: '#722ed1' }}>{result.bridgeCount}</div>
                      <div style={{ fontSize: 12, color: '#888' }}>桥接表</div>
                    </div>
                  </Col>
                  <Col span={8}>
                    <div style={{ textAlign: 'center', padding: 8, background: '#fff', borderRadius: 6 }}>
                      <div style={{ fontSize: 24, fontWeight: 700, color: '#faad14' }}>{result.llmCount}</div>
                      <div style={{ fontSize: 12, color: '#888' }}>LLM 语义</div>
                    </div>
                  </Col>
                  <Col span={8}>
                    <div style={{ textAlign: 'center', padding: 8, background: '#e6f7ff', borderRadius: 6 }}>
                      <div style={{ fontSize: 24, fontWeight: 700, color: '#1677ff' }}>{result.totalCount}</div>
                      <div style={{ fontSize: 12, color: '#888' }}>总计</div>
                    </div>
                  </Col>
                </Row>
                {result.versionLabel && (
                  <div style={{ marginTop: 8, fontSize: 13, color: '#555' }}>
                    版本: <Tag color="blue">{result.versionLabel}</Tag>
                  </div>
                )}
              </div>
            )}

            {/* Error Message */}
            {errorMsg && (
              <div style={{
                marginTop: 12, padding: 12, background: '#fff2f0', borderRadius: 8,
                border: '1px solid #ffccc7', color: '#ff4d4f',
              }}>
                <Text strong>⚠️ 发现过程异常: </Text>{errorMsg}
              </div>
            )}
          </div>
        </>
      )}

      {/* Blinking cursor animation */}
      <style>{`
        @keyframes blink {
          0%, 100% { opacity: 1; }
          50% { opacity: 0; }
        }
      `}</style>
    </Modal>
  );
};

export default DiscoverDialog;
