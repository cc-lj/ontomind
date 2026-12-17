import React, { useMemo } from 'react';
import { Typography } from 'antd';
import type { WorkshopWidget, MarkdownTextConfig } from '@workshop/types';
import { useWidgetBindings } from './RuntimeWidgetContext';

const { Text, Paragraph } = Typography;

interface Props { widget: WorkshopWidget; }

const MarkdownTextWidget: React.FC<Props> = ({ widget }) => {
  const config = widget.config as MarkdownTextConfig;

  // 获取绑定的变量值用于插值
  const bindings = useWidgetBindings(widget.inputVariables);

  const displayContent = useMemo(() => {
    let content = config.content || `### ${widget.title}\n\n在此处编写 Markdown 内容，支持变量插值 \`{{variable.name}}\`。`;

    // 变量插值：替换 {{varName}} 为变量值
    if (config.enableVariableInterpolation && Object.keys(bindings).length > 0) {
      content = content.replace(/\{\{(\w+)\}\}/g, (_, varId) => {
        const val = bindings[varId];
        if (val == null) return `{{${varId}}}`;
        if (typeof val === 'object') return JSON.stringify(val);
        return String(val);
      });
    }

    return content;
  }, [config.content, config.enableVariableInterpolation, bindings, widget.title]);

  return (
    <div>
      <Text strong style={{ fontSize: 14 }}>{widget.title}</Text>
      <div style={{
        marginTop: 8, padding: '12px 16px',
        background: '#fafafa', borderRadius: 8,
        border: '1px solid #f0f0f0',
      }}>
        <Paragraph style={{ marginBottom: 0, whiteSpace: 'pre-wrap', fontSize: 13 }}>
          {displayContent}
        </Paragraph>
      </div>
    </div>
  );
};
export default MarkdownTextWidget;
