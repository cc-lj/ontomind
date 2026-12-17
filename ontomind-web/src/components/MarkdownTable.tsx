import { memo } from 'react';
import type { ReactNode } from 'react';
import { Button } from 'antd';
import { DownloadOutlined } from '@ant-design/icons';
import { exportTableToExcel } from '@/utils/exportTableToExcel';
import { uploadFile } from '@/api/fileUpload';
import { getUsername } from '@/utils/auth';

// 与后端 hermes._safe_profile_username 保持一致：去掉路径分隔符/空白，
// 使「非结构化数据管理」的 tenantId 与 MinIO 对象键前缀完全对齐。
const safeChatUsername = (username: string | null): string =>
  username ? username.replace(/[\s:\/\\\.]/g, '_') : 'anonymous';

// 最多展示的数据行数（不含表头）。MAX_ROWS 条数据 + 1 行表头。
const MAX_ROWS = 10;
const MAX_COLS = 5;

/** 递归提取 hast 节点的纯文本（自动剥离粗体/斜体/链接/行内代码等 Markdown 标记） */
function extractText(node: any): string {
  if (!node) return '';
  if (node.type === 'text' || typeof node.value === 'string') return node.value ?? '';
  if (Array.isArray(node.children)) {
    return node.children.map(extractText).join('');
  }
  return '';
}

/** 从 hast table 节点提取完整二维网格（含表头） */
function extractTable(node: any): string[][] {
  const rows: string[][] = [];
  const sections = node?.children || [];
  for (const section of sections) {
    // thead / tbody
    const trs = (section?.children || []).filter((c: any) => c?.tagName === 'tr');
    for (const tr of trs) {
      const cells = (tr?.children || []).filter(
        (c: any) => c?.tagName === 'th' || c?.tagName === 'td',
      );
      rows.push(cells.map(extractText));
    }
  }
  return rows;
}

interface MarkdownTableProps {
  node?: any;
  children?: ReactNode;
  sessionId?: string;
  [key: string]: any;
}

/**
 * ReactMarkdown 的 table 自定义渲染器。
 * 表格数据超过 MAX_ROWS 条或列超过 MAX_COLS 时，页面仅展示表头 + 前 MAX_ROWS 条数据
 * （即 MAX_ROWS 条数据 + 1 行表头），完整内容可下载为 Excel。
 */
const MarkdownTable = memo(function MarkdownTable({ node, children, sessionId, ...props }: MarkdownTableProps) {
  const data = extractTable(node);
  const totalRows = data.length;
  const totalCols = data[0]?.length ?? 0;
  // 数据条数（不含表头）
  const dataRowCount = Math.max(totalRows - 1, 0);
  // 超过上限以「数据行数」为准，避免把表头计入导致 TOP10 只显示 9 行
  const oversized = dataRowCount > MAX_ROWS || totalCols > MAX_COLS;

  if (!oversized) {
    return <table {...props}>{children}</table>;
  }

  // 截断：表头 + 前 MAX_ROWS 条数据 × 前 MAX_COLS 列
  const truncated = data.slice(0, MAX_ROWS + 1).map((row) => row.slice(0, MAX_COLS));
  const [header, ...body] = truncated;

  const handleDownload = async () => {
    const filename = `表格_${Date.now()}.xlsx`;
    const blob = await exportTableToExcel(data, filename);
    // 同步登记到「非结构化数据管理」，使其出现在该用户该会话的 agent-chat 目录下
    if (sessionId) {
      try {
        const formData = new FormData();
        formData.append('file', blob, filename);
        formData.append('tenantId', `/agent-chat/${safeChatUsername(getUsername())}/${sessionId}`);
        await uploadFile(formData);
      } catch (e) {
        console.warn('登记表格到非结构化数据管理失败:', e);
      }
    }
  };

  return (
    <div>
      <table {...props}>
        <thead>
          <tr>
            {(header || []).map((cell, i) => (
              <th key={i}>{cell}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {body.map((row, i) => (
            <tr key={i}>
              {row.map((cell, j) => (
                <td key={j}>{cell}</td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
      <div style={{ marginTop: 8 }}>
        <Button
          type="link"
          size="small"
          icon={<DownloadOutlined />}
          onClick={handleDownload}
          style={{ padding: 0, height: 'auto' }}
        >
          下载完整 Excel（共 {dataRowCount} 条数据 × {totalCols} 列）
        </Button>
      </div>
    </div>
  );
});

export default MarkdownTable;
