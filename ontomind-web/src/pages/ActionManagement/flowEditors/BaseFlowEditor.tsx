/**
 * 流程图编辑器（共享基础组件）
 *
 * 将 Markdown 解析为 Mermaid 流程图并渲染。
 * 流程图是只读预览，编辑请在 Markdown 模式下进行。
 *
 * SopFlowEditor 和 SkillFlowEditor 共用此组件，仅解析器和空状态文案不同。
 */
import React, { useEffect, useRef, useState, useCallback, useMemo } from 'react';
import mermaid from 'mermaid';
import { Button, Space, Typography, Tooltip, Empty } from 'antd';
import { ReloadOutlined, ZoomInOutlined, ZoomOutOutlined, ExpandOutlined } from '@ant-design/icons';

const { Text } = Typography;

// ================================================================
// Mermaid 初始化（全局单次）
// ================================================================

let mermaidInitialized = false;

function initMermaid() {
  if (mermaidInitialized) return;
  mermaid.initialize({
    startOnLoad: false,
    theme: 'base',
    securityLevel: 'loose',
    flowchart: {
      useMaxWidth: false,
      htmlLabels: true,
      curve: 'basis',
    },
    themeVariables: {
      fontSize: '14px',
    },
  });
  mermaidInitialized = true;
}

// ================================================================
// 组件
// ================================================================

export interface BaseFlowEditorProps {
  /** Markdown 原始内容 */
  markdownContent: string;
  /** Markdown → Mermaid 解析函数 */
  parseMarkdown: (markdown: string) => string;
  /** Markdown 变更回调（可选） */
  onMarkdownChange?: (markdown: string) => void;
  /** 是否只读 */
  readOnly?: boolean;
  /** 调试日志标签，用于区分不同实例 */
  debugLabel?: string;
  /** 空状态文案 */
  emptyMessages?: {
    /** 无 Markdown 内容时的提示 */
    noMarkdown?: string;
    /** 有 Markdown 但解析不出 Mermaid 时的提示 */
    noMermaidTitle?: string;
    noMermaidDesc?: string;
  };
  /** 渲染失败时的帮助文案 */
  errorHelpText?: string;
}

const BaseFlowEditor: React.FC<BaseFlowEditorProps> = ({
  markdownContent,
  parseMarkdown,
  onMarkdownChange,
  readOnly = false,
  debugLabel = 'FlowEditor',
  emptyMessages = {},
  errorHelpText,
}) => {
  // 确保 Mermaid 已初始化
  initMermaid();

  const containerRef = useRef<HTMLDivElement>(null);
  const [error, setError] = useState<string | null>(null);
  const [zoom, setZoom] = useState(1);
  const renderIdRef = useRef(0);

  // 预计算 Mermaid 代码
  const mermaidCode = useMemo(
    () => parseMarkdown(markdownContent),
    [markdownContent, parseMarkdown],
  );
  const hasMarkdown = !!markdownContent?.trim();
  const hasMermaidCode = !!mermaidCode;

  const renderChart = useCallback(async () => {
    const container = containerRef.current;
    if (!container) return;

    console.log(`[${debugLabel}] 生成的 Mermaid 代码:`, mermaidCode || '(空)');

    if (!mermaidCode) {
      container.innerHTML = '';
      setError(null);
      return;
    }

    const currentRenderId = ++renderIdRef.current;
    const elementId = `mermaid-${debugLabel.toLowerCase().replace(/\s+/g, '-')}-${currentRenderId}`;

    try {
      const { svg } = await mermaid.render(elementId, mermaidCode);
      if (currentRenderId !== renderIdRef.current) return;
      container.innerHTML = svg;
      console.log(`[${debugLabel}] Mermaid 渲染成功, SVG 长度:`, svg?.length || 0);
      setError(null);
    } catch (e: any) {
      if (currentRenderId !== renderIdRef.current) return;
      const errMsg = e?.message || String(e);
      console.error(`[${debugLabel}] Mermaid 渲染失败:`, errMsg, '\nMermaid 代码:\n', mermaidCode);
      setError(errMsg);
    }
  }, [mermaidCode, debugLabel]);

  useEffect(() => {
    renderChart();
  }, [renderChart]);

  const handleZoomIn = () => setZoom((z) => Math.min(z + 0.2, 3));
  const handleZoomOut = () => setZoom((z) => Math.max(z - 0.2, 0.3));
  const handleZoomReset = () => setZoom(1);

  // 空状态文案默认值
  const {
    noMarkdown = '请先编写或生成 Markdown 内容',
    noMermaidTitle = '未检测到可渲染的流程图结构',
    noMermaidDesc = 'Markdown 中需包含支持的段落格式，请切换到 Markdown 模式查看和编辑内容',
  } = emptyMessages;

  return (
    <div style={{ height: '100%', display: 'flex', flexDirection: 'column' }}>
      {/* 工具栏 */}
      <div
        style={{
          padding: '8px 0',
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
        }}
      >
        <Space size="small">
          <Tooltip title="放大">
            <Button size="small" icon={<ZoomInOutlined />} onClick={handleZoomIn} />
          </Tooltip>
          <Tooltip title="缩小">
            <Button size="small" icon={<ZoomOutOutlined />} onClick={handleZoomOut} />
          </Tooltip>
          <Tooltip title="重置缩放">
            <Button size="small" icon={<ExpandOutlined />} onClick={handleZoomReset} />
          </Tooltip>
          <Text type="secondary" style={{ fontSize: 12, marginLeft: 8 }}>
            {Math.round(zoom * 100)}%
          </Text>
        </Space>
        <Tooltip title="重新解析 Markdown 刷新流程图">
          <Button size="small" icon={<ReloadOutlined />} onClick={renderChart}>
            刷新
          </Button>
        </Tooltip>
      </div>

      {/* 画布区域 */}
      <div
        style={{
          flex: 1,
          border: '1px solid #f0f0f0',
          borderRadius: 8,
          overflow: 'auto',
          background: '#fff',
          display: 'flex',
          justifyContent: 'center',
          alignItems: error ? 'center' : 'flex-start',
          padding: 16,
        }}
      >
        {error ? (
          <div style={{ textAlign: 'center', maxWidth: 500 }}>
            <Text type="danger" style={{ display: 'block', marginBottom: 8, fontSize: 14 }}>
              ⚠️ 流程图渲染失败
            </Text>
            <Text
              type="secondary"
              style={{
                fontSize: 12,
                fontFamily: 'monospace',
                whiteSpace: 'pre-wrap',
                wordBreak: 'break-all',
                display: 'block',
                padding: 12,
                background: '#fff2f0',
                borderRadius: 6,
                border: '1px solid #ffccc7',
              }}
            >
              {error}
            </Text>
            {errorHelpText && (
              <Text type="secondary" style={{ display: 'block', marginTop: 12, fontSize: 12 }}>
                {errorHelpText}
              </Text>
            )}
          </div>
        ) : !hasMarkdown ? (
          <Text type="secondary" style={{ fontSize: 13 }}>
            {noMarkdown}
          </Text>
        ) : !hasMermaidCode ? (
          <Empty
            description={
              <span>
                {noMermaidTitle}<br />
                <Text type="secondary" style={{ fontSize: 12 }}>
                  {noMermaidDesc}
                </Text>
              </span>
            }
            image={Empty.PRESENTED_IMAGE_SIMPLE}
          />
        ) : (
          <div
            ref={containerRef}
            style={{
              transform: `scale(${zoom})`,
              transformOrigin: 'top center',
              transition: 'transform 0.15s ease',
            }}
          />
        )}
      </div>
    </div>
  );
};

export default BaseFlowEditor;
