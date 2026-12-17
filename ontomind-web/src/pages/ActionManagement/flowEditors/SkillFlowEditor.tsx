/**
 * SKILL.md 流程图编辑器（技术视角）
 *
 * 将 SKILL.md Markdown 转换为 Mermaid 流程图并渲染。
 * 流程图是只读预览，编辑请在 Markdown 模式下进行。
 *
 * Mermaid 节点形状：
 * - KBQA 调用节点（矩形）
 * - 条件分支节点（菱形）
 * - 输出节点（矩形）
 */
import React from 'react';
import { parseSkillMarkdownToMermaid } from './flowUtils';
import BaseFlowEditor from './BaseFlowEditor';

interface Props {
  markdownContent: string;
  onMarkdownChange?: (markdown: string) => void;
  readOnly?: boolean;
}

const SkillFlowEditor: React.FC<Props> = ({ markdownContent, readOnly = false }) => {
  return (
    <BaseFlowEditor
      markdownContent={markdownContent}
      parseMarkdown={parseSkillMarkdownToMermaid}
      readOnly={readOnly}
      debugLabel="SkillFlowEditor"
      emptyMessages={{
        noMarkdown: '请先在 SOP 业务流程页签中生成 SKILL.md，或在此手动编写',
        noMermaidTitle: '未检测到可渲染的流程图结构',
        noMermaidDesc:
          'SKILL.md 需包含 ## 执行流程（或 ## Procedure）和 ## 验证（或 ## Verification）段落，请切换到 Markdown 模式查看和编辑内容',
      }}
      errorHelpText="请确保 SKILL.md 包含 ## 执行流程 / ## Procedure 段落和 ### 步骤X：... 子标题"
    />
  );
};

export default SkillFlowEditor;
