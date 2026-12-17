/**
 * SOP Markdown → Mermaid 流程图语法 转换
 * Skill Markdown → Mermaid 流程图语法 转换
 */

// ================================================================
// 节点类型常量
// ================================================================

export const NODE_TYPES = {
  WHEN_TRIGGER: 'whenTrigger',
  STEP: 'step',
  CONDITION: 'condition',
  THEN_ACTION: 'thenAction',
  // Skill 技术节点
  KBQA_CALL: 'kbqaCall',
  VARIABLE: 'variable',
  OUTPUT: 'output',
} as const;

// ================================================================
// 颜色方案（用于 Mermaid style 指令）
// ================================================================

const SOP_COLORS = {
  whenTrigger: { fill: '#fff7e6', stroke: '#fa8c16' },
  step: { fill: '#e6f7ff', stroke: '#1890ff' },
  condition: { fill: '#fff0f6', stroke: '#eb2f96' },
  thenAction: { fill: '#f6ffed', stroke: '#52c41a' },
};

const SKILL_COLORS = {
  kbqaCall: { fill: '#f0f5ff', stroke: '#2f54eb' },
  variable: { fill: '#fffbe6', stroke: '#fadb14' },
  condition: { fill: '#fff0f6', stroke: '#eb2f96' },
  output: { fill: '#f9f0ff', stroke: '#722ed1' },
  action: { fill: '#f6ffed', stroke: '#52c41a' },
};

export { SOP_COLORS, SKILL_COLORS };

// ================================================================
// 工具函数
// ================================================================

/** 生成合法的 Mermaid 节点 ID */
function genId(prefix: string, counter: { n: number }): string {
  const id = `${prefix}_${counter.n++}`;
  return id;
}

/** 转义 Mermaid 节点标签中的特殊字符 */
function escapeLabel(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/\\/g, '\\\\')
    .replace(/\n/g, '<br/>');
}

/** 截断过长文本 */
function truncate(text: string, maxLen: number): string {
  if (text.length <= maxLen) return text;
  return text.substring(0, maxLen) + '...';
}

// ================================================================
// 解析辅助：从 Markdown 中提取 ## 段落
// ================================================================

interface Section {
  heading: string;
  body: string;
}

function parseSections(markdown: string): Section[] {
  const sections: Section[] = [];
  // $(?!\n) 确保只在字符串末尾匹配，不会在段落中间的换行处截断 body
  // \s* 允许 "##标题" 和 "## 标题" 两种写法
  const sectionRegex = /^##\s*(.+)$\n([\s\S]*?)(?=^##\s*|$(?!\n))/gm;
  let match;
  while ((match = sectionRegex.exec(markdown)) !== null) {
    sections.push({
      heading: match[1].trim(),
      body: match[2].trim(),
    });
  }
  return sections;
}

/** 解析 Markdown 表格行，返回二维数组（自动跳过表头行和分隔行） */
function parseTableRows(body: string): string[][] {
  const rows: string[][] = [];
  const lines = body.split('\n');
  // 常见表头首列关键词
  const headerKeys = new Set(['#', '序号', '动作', '类型', '版本']);
  for (const line of lines) {
    const trimmed = line.trim();
    if (!trimmed.startsWith('|')) continue;
    // 跳过分隔行：整行只包含 |、-、:、空格（多列分隔符也适用）
    if (/^[\s\|\-:]+$/.test(trimmed) && trimmed.includes('-')) continue;
    const cells = trimmed
      .split('|')
      .map((c) => c.trim())
      .filter(Boolean);
    if (cells.length === 0) continue;
    // 跳过表头行
    if (headerKeys.has(cells[0])) continue;
    rows.push(cells);
  }
  return rows;
}

// ================================================================
// SOP Markdown → Mermaid flowchart
// ================================================================

export function parseSopMarkdownToMermaid(markdown: string): string {
  if (!markdown?.trim()) return '';

  // 统一换行符
  const normalized = markdown.replace(/\r\n/g, '\n').replace(/\r/g, '\n');

  // 去除 YAML frontmatter
  const body = normalized.replace(/^---\n[\s\S]*?\n---\n?/, '');

  const sections = parseSections(body);
  if (sections.length === 0) return '';

  // 分类段落
  const whenSection = sections.find(
    (s) => /^WHEN|触发条件/.test(s.heading),
  );
  const ruleSection = sections.find(
    (s) => /^规则/.test(s.heading),
  );
  const thenSection = sections.find(
    (s) =>
      /^THEN|执行动作/.test(s.heading) && !/^第/.test(s.heading),
  );
  const stepSections = sections.filter((s) => {
    const h = s.heading;
    return (
      /^第/.test(h) ||
      (!/^WHEN|触发条件/.test(h) &&
        !/^THEN|执行动作/.test(h) &&
        !/^规则/.test(h) &&
        !/^时限/.test(h) &&
        !/^变更记录/.test(h))
    );
  });

  const hasSimpleFormat = !!thenSection && stepSections.length === 0;

  const counter = { n: 0 };
  const lines: string[] = [];
  const styleLines: string[] = [];
  let prevId: string | null = null;
  const whenTriggerIds: string[] = []; // 所有 WHEN 触发节点 ID

  /**
   * 将上游节点连接到目标节点。
   * 优先使用所有 WHEN 触发节点（多对一），用完后清空转为线性连接。
   */
  const connectToPrev = (targetId: string) => {
    if (whenTriggerIds.length > 0) {
      for (const tid of whenTriggerIds) {
        lines.push(`    ${tid} --> ${targetId}`);
      }
      whenTriggerIds.length = 0; // 清空，后续使用线性连接
    } else if (prevId) {
      lines.push(`    ${prevId} --> ${targetId}`);
    }
  };

  // --- WHEN 触发条件（subgraph 包含多个独立触发节点） ---
  if (whenSection) {
    // 解析触发条目：支持编号和无编号两种格式
    let triggerItems: string[] = [];
    const numberedItems = whenSection.body.match(/^\d+[\.\)\、]\s*(.+)/gm);
    if (numberedItems && numberedItems.length > 0) {
      triggerItems = numberedItems.map((i) =>
        i.replace(/^\d+[\.\)\、]\s*/, ''),
      );
    } else {
      triggerItems = whenSection.body
        .split('\n')
        .map((l) => l.trim())
        .filter((l) => l.length > 0 && !l.startsWith('#'));
    }

    if (triggerItems.length > 0) {
      lines.push('    subgraph WHEN["🔔 WHEN 触发条件"]');
      for (const item of triggerItems) {
        const trigId = genId('TRIG', counter);
        whenTriggerIds.push(trigId);
        lines.push(`        ${trigId}["${escapeLabel(item)}"]`);
        styleLines.push(
          `    style ${trigId} fill:${SOP_COLORS.whenTrigger.fill},stroke:${SOP_COLORS.whenTrigger.stroke},stroke-width:2px`,
        );
      }
      lines.push('    end');
    }
  }

  // --- 规则段落（subgraph，每个规则一个条件节点） ---
  if (ruleSection) {
    // 解析 ### 规则N 段落中的 IF/THEN
    const ruleRegex = /###\s*规则(\d+)\s*\n([\s\S]*?)(?=###\s*规则\d+|$)/g;
    const ruleEntries: Array<{ num: number; condition: string; conclusion: string }> = [];
    let ruleMatch;
    while ((ruleMatch = ruleRegex.exec(ruleSection.body)) !== null) {
      const ruleBody = ruleMatch[2];
      const condMatch = ruleBody.match(/-?\s*IF[：:]\s*(.+)/);
      const conclMatch = ruleBody.match(/-?\s*THEN[：:]\s*(.+)/);
      ruleEntries.push({
        num: parseInt(ruleMatch[1], 10),
        condition: condMatch ? condMatch[1].trim() : '',
        conclusion: conclMatch ? conclMatch[1].trim() : '',
      });
    }

    if (ruleEntries.length > 0) {
      lines.push('    subgraph RULES["📋 匹配规则"]');
      for (const rule of ruleEntries) {
        const ruleId = genId('RULE', counter);
        const condLabel = rule.condition ? truncate(rule.condition, 60) : `规则${rule.num}`;
        const conclLabel = rule.conclusion ? truncate(rule.conclusion, 40) : '';
        const fullLabel = conclLabel
          ? `${escapeLabel(condLabel)}<br/>→ ${escapeLabel(conclLabel)}`
          : escapeLabel(condLabel);
        lines.push(`        ${ruleId}{"规则${rule.num}: ${fullLabel}"}`);
        styleLines.push(
          `    style ${ruleId} fill:${SOP_COLORS.condition.fill},stroke:${SOP_COLORS.condition.stroke},stroke-width:2px`,
        );
      }
      lines.push('    end');

      // 将 WHEN 触发节点连接到规则 subgraph（通过第一个规则节点）
      if (whenTriggerIds.length > 0) {
        // 找到规则 subgraph 的第一个节点 ID（已由 genId 生成，取最后一个 whenTrigger 之后的）
        // 简化处理：将 when 触发连接到 rules subgraph 的入口
        const firstRuleIdx = lines.findIndex((l) => l.includes('RULE_0'));
        if (firstRuleIdx >= 0) {
          const ruleIdMatch = lines[firstRuleIdx].match(/(RULE_\d+)/);
          if (ruleIdMatch) {
            for (const tid of whenTriggerIds) {
              lines.push(`    ${tid} --> ${ruleIdMatch[1]}`);
            }
            whenTriggerIds.length = 0;
          }
        }
      }
    }
  }

  // --- 步骤段落 ---
  for (const section of stepSections) {
    const hasConditionTable = /### 判断规则/.test(section.body);
    const hasActionTable =
      /### THEN|### 执行动作/.test(section.body);

    if (hasConditionTable) {
      // 条件节点（菱形）
      const conditionId = genId('COND', counter);
      const label = escapeLabel(section.heading);
      lines.push(`    ${conditionId}{"${label}"}`);
      styleLines.push(`    style ${conditionId} fill:${SOP_COLORS.condition.fill},stroke:${SOP_COLORS.condition.stroke},stroke-width:2px`);

      // 连线：上一步 → 条件
      connectToPrev(conditionId);

      // 解析判断规则表格
      const tableRows = parseTableRows(section.body);
      for (const row of tableRows) {
        if (row.length >= 4) {
          const condition = escapeLabel(row[1] || '');
          const target = escapeLabel(
            row[3]?.replace(/^→\s*/, '') || '',
          );
          // 创建分支目标节点
          const branchTargetId = genId('BR', counter);
          lines.push(`    ${branchTargetId}["${target}"]`);
          lines.push(`    ${conditionId} -->|"${condition}"| ${branchTargetId}`);
        }
      }

      prevId = null; // 条件节点后不再线性连接
    } else if (hasActionTable) {
      // THEN 动作节点
      const actionId = genId('ACT', counter);
      const tableRows = parseTableRows(section.body);

      // 过滤掉表头行
      const actionRows = tableRows.filter(
        (r) =>
          !r[0]?.includes('类型') &&
          !r[0]?.includes('动作') &&
          !r[0]?.includes('---'),
      );

      let label = escapeLabel(section.heading);
      if (actionRows.length > 0) {
        const actions = actionRows
          .map((r) => escapeLabel(`${r[0] || ''}: ${r[1] || ''}`))
          .join('<br/>');
        label += `<br/>${actions}`;
      }

      lines.push(`    ${actionId}["${label}"]`);
      styleLines.push(`    style ${actionId} fill:${SOP_COLORS.thenAction.fill},stroke:${SOP_COLORS.thenAction.stroke},stroke-width:2px`);

      connectToPrev(actionId);
      prevId = actionId;
    } else {
      // 普通步骤节点
      const stepId = genId('STEP', counter);
      const desc = section.body
        .replace(/###[^\n]*\n/g, '')
        .replace(/\|[^\n]*\|/g, '')
        .trim();
      const label = escapeLabel(section.heading);
      const fullLabel = desc
        ? `${label}<br/>${escapeLabel(truncate(desc, 80))}`
        : label;

      lines.push(`    ${stepId}["${fullLabel}"]`);
      styleLines.push(`    style ${stepId} fill:${SOP_COLORS.step.fill},stroke:${SOP_COLORS.step.stroke},stroke-width:2px`);

      connectToPrev(stepId);
      prevId = stepId;
    }
  }

  // --- 简单 THEN 段落（无步骤段落时） ---
  if (hasSimpleFormat && thenSection) {
    const actionItems = thenSection.body.match(/^\d+[\.\)\、]\s*(.+)/gm);
    if (actionItems) {
      for (const item of actionItems) {
        const actionText = escapeLabel(
          item.replace(/^\d+[\.\)\、]\s*/, ''),
        );
        const thenId = genId('THEN', counter);
        lines.push(`    ${thenId}["THEN: ${actionText}"]`);
        styleLines.push(`    style ${thenId} fill:${SOP_COLORS.thenAction.fill},stroke:${SOP_COLORS.thenAction.stroke},stroke-width:2px`);

        connectToPrev(thenId);
        prevId = thenId;
      }
    }
  }

  // 如果没有任何节点，返回空
  if (lines.length === 0) return '';

  return ['flowchart TD', ...lines, ...styleLines].join('\n');
}

// ================================================================
// Skill Markdown → Mermaid flowchart
// ================================================================

/** SKILL.md 中步骤段落的候选标题（LLM 可能输出中英文不同变体） */
const SKILL_PROCEDURE_HEADINGS = [
  '## Procedure',
  '## 执行流程',
  '## 步骤',
  '## 执行步骤',
  '## 流程',
];

/** SKILL.md 中验证段落的候选标题 */
const SKILL_VERIFICATION_HEADINGS = [
  '## Verification',
  '## 验证',
  '## 验证结果',
];

/**
 * 在 markdown 中查找第一个匹配的候选标题，返回其位置。
 * 返回 -1 表示未找到。
 */
function findSectionStart(markdown: string, candidates: string[]): number {
  let earliest = -1;
  for (const candidate of candidates) {
    const idx = markdown.indexOf(candidate);
    if (idx !== -1 && (earliest === -1 || idx < earliest)) {
      earliest = idx;
    }
  }
  return earliest;
}

export function parseSkillMarkdownToMermaid(markdown: string): string {
  if (!markdown?.trim()) return '';

  // 统一换行符
  const normalized = markdown.replace(/\r\n/g, '\n').replace(/\r/g, '\n');

  // 去除 YAML frontmatter
  const body = normalized.replace(/^---\n[\s\S]*?\n---\n?/, '');

  const counter = { n: 0 };
  const lines: string[] = [];
  const styleLines: string[] = [];
  let prevId: string | null = null;

  // 找到步骤段落（支持中英文多种标题变体）
  const procStart = findSectionStart(body, SKILL_PROCEDURE_HEADINGS);
  if (procStart === -1) return '';

  const procContent = body.substring(procStart);

  // 解析步骤（支持 ### 步骤X：... 和 ### X. ... 两种格式）
  const stepRegex = /###\s*(?:步骤\s*)?(\d+)[：:\.、]\s*(.+)/g;
  let stepMatch;
  const steps: Array<{ num: number; desc: string }> = [];

  while ((stepMatch = stepRegex.exec(procContent)) !== null) {
    steps.push({
      num: parseInt(stepMatch[1], 10),
      desc: stepMatch[2].trim(),
    });
  }

  // 按步骤编号排序（防止 LLM 输出顺序错乱）
  steps.sort((a, b) => a.num - b.num);

  for (const step of steps) {
    const stepDesc = escapeLabel(step.desc);
    const stepId = genId('KBQA', counter);
    lines.push(`    ${stepId}["🔍 步骤${step.num}：${stepDesc}"]`);
    styleLines.push(`    style ${stepId} fill:${SKILL_COLORS.kbqaCall.fill},stroke:${SKILL_COLORS.kbqaCall.stroke},stroke-width:2px`);

    if (prevId) {
      lines.push(`    ${prevId} --> ${stepId}`);
    }
    prevId = stepId;
  }

  // 解析验证段落（支持中英文标题变体）
  const verificationStart = findSectionStart(body, SKILL_VERIFICATION_HEADINGS);
  if (verificationStart > procStart && prevId) {
    const verifContent = body.substring(verificationStart);
    const verifItems = verifContent.match(/[-*]\s+(.+)/g) || [];
    const verifText = verifItems
      .slice(0, 5)
      .map((v) => escapeLabel(v.replace(/^[-*]\s+/, '')))
      .join('<br/>');

    const outputId = genId('OUT', counter);
    const label = verifText
      ? `✅ 验证结果<br/>${verifText}`
      : '✅ 验证结果';
    lines.push(`    ${outputId}["${label}"]`);
    styleLines.push(`    style ${outputId} fill:${SKILL_COLORS.output.fill},stroke:${SKILL_COLORS.output.stroke},stroke-width:2px`);
    lines.push(`    ${prevId} --> ${outputId}`);
  }

  if (lines.length === 0) return '';

  return ['flowchart TD', ...lines, ...styleLines].join('\n');
}
