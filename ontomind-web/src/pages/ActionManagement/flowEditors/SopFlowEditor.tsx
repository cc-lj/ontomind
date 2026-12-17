/**
 * SOP 流程图编辑器（业务视角）
 *
 * 将 SOP Markdown 转换为 Mermaid 流程图并渲染。
 * 流程图是只读预览，编辑请在 Markdown 源码模式下进行。
 *
 * Mermaid 节点形状：
 * - WHEN 触发节点（stadium 形状）
 * - 步骤节点（矩形）
 * - 条件节点（菱形）+ 带标签连线
 * - THEN 动作节点（矩形）
 */
import React from 'react';
import { parseSopMarkdownToMermaid } from './flowUtils';
import BaseFlowEditor from './BaseFlowEditor';

interface Props {
  markdownContent: string;
  onMarkdownChange: (markdown: string) => void;
  readOnly?: boolean;
}

const SopFlowEditor: React.FC<Props> = ({ markdownContent, readOnly = false }) => {
  return (
    <BaseFlowEditor
      markdownContent={markdownContent}
      parseMarkdown={parseSopMarkdownToMermaid}
      readOnly={readOnly}
      debugLabel="SopFlowEditor"
      emptyMessages={{
        noMarkdown: '请在 Markdown 编辑器中编写 SOP 内容，或使用 AI 生成',
        noMermaidTitle: '未检测到可渲染的流程图结构',
        noMermaidDesc:
          'Markdown 中需包含 ## WHEN 触发条件、## 第X步：... 等二级标题段落，请切换到 Markdown 模式查看和编辑内容',
      }}
      errorHelpText="请检查 Markdown 格式是否正确。支持的结构：## WHEN 触发条件 / ## 第X步：... / ### 判断规则（表格）/ ### THEN 执行动作（表格）"
    />
  );
};

export default SopFlowEditor;
