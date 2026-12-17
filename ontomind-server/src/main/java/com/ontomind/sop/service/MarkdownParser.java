package com.ontomind.sop.service;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SOP Markdown ↔ AST 双向转换工具
 *
 * 解析 WHEN/THEN 格式的 Markdown 为结构化 AST，
 * 也支持将 AST 序列化回 Markdown。
 */
@Slf4j
public class MarkdownParser {

    // ================================================================
    // AST 数据结构
    // ================================================================

    @Data
    public static class ProcessAst {
        private MetaInfo meta = new MetaInfo();
        private List<WhenClause> triggers = new ArrayList<>();
        private String overview;
        private List<RuleEntry> rules = new ArrayList<>();
        private List<ProcessStep> steps = new ArrayList<>();
        private String timeLimit;
        private List<ChangelogEntry> changelog = new ArrayList<>();

        public ProcessStep findStepByName(String name) {
            return steps.stream()
                    .filter(s -> name.equals(s.getName()) || name.contains(s.getName()))
                    .findFirst().orElse(null);
        }

        public int getMaxStepNumber() {
            return steps.stream()
                    .mapToInt(ProcessStep::getIndex)
                    .max().orElse(0);
        }
    }

    @Data
    public static class MetaInfo {
        private String name;
        private String version;
        private String ontology;
        private String status;
        private String description;
        private Map<String, String> extra = new LinkedHashMap<>();
    }

    @Data
    public static class WhenClause {
        private String text;
        private List<String> subItems = new ArrayList<>();
    }

    @Data
    public static class ProcessStep {
        private int index;
        private String name;
        private String type;  // "action" | "condition"
        private String description;
        private List<ConditionRule> conditions = new ArrayList<>();
        private List<ActionItem> actions = new ArrayList<>();
        private List<String> nextSteps = new ArrayList<>();
    }

    @Data
    public static class ConditionRule {
        private int priority;
        private String condition;
        private String conclusion;
        private String targetStep;
    }

    @Data
    public static class ActionItem {
        private String type;
        private String content;
    }

    @Data
    public static class ChangelogEntry {
        private String version;
        private String date;
        private String author;
        private String content;
    }

    @Data
    public static class RuleEntry {
        private int index;
        private String condition;    // IF 条件
        private String conclusion;   // THEN 结论
        private String reference;    // 参考来源（可选）
    }

    // ================================================================
    // Markdown → AST
    // ================================================================

    public static ProcessAst parse(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return new ProcessAst();
        }
        ProcessAst ast = new ProcessAst();
        String[] lines = markdown.split("\n");

        int i = 0;
        // 跳过 YAML frontmatter 开始 ---
        if (i < lines.length && lines[i].trim().equals("---")) {
            i = parseFrontmatter(ast, lines, i + 1);
        }

        ProcessStep currentStep = null;
        boolean inConditionTable = false;
        boolean inActionTable = false;
        boolean inChangelogTable = false;
        List<String[]> conditionRows = new ArrayList<>();
        List<String[]> actionRows = new ArrayList<>();
        List<String[]> changelogRows = new ArrayList<>();

        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.trim();

            // 跳过 frontmatter 结束 ---
            if (trimmed.equals("---")) {
                i++;
                continue;
            }

            // 标题检测
            if (trimmed.startsWith("# ") && !trimmed.startsWith("## ")) {
                // 主标题，跳过
                i++;
                continue;
            }

            if (trimmed.startsWith("## WHEN") || trimmed.startsWith("## 触发条件")) {
                i = parseWhenClauses(ast, lines, i + 1);
                continue;
            }

            if (trimmed.startsWith("## 规则")) {
                if (currentStep != null) {
                    finalizeStep(currentStep, conditionRows, actionRows);
                    ast.getSteps().add(currentStep);
                    currentStep = null;
                }
                i = parseRules(ast, lines, i + 1);
                continue;
            }

            if (trimmed.startsWith("## 第") && (trimmed.contains("步") || trimmed.contains("步："))) {
                if (currentStep != null) {
                    finalizeStep(currentStep, conditionRows, actionRows);
                    ast.getSteps().add(currentStep);
                }
                currentStep = new ProcessStep();
                currentStep.setIndex(ast.getSteps().size() + 1);
                currentStep.setName(trimmed.replaceAll("^##\\s*", "").replaceAll("：$", ""));
                conditionRows.clear();
                actionRows.clear();
                inConditionTable = false;
                inActionTable = false;
                i++;
                continue;
            }

            if (trimmed.startsWith("## 时限")) {
                if (currentStep != null) {
                    finalizeStep(currentStep, conditionRows, actionRows);
                    ast.getSteps().add(currentStep);
                    currentStep = null;
                }
                StringBuilder timeLimit = new StringBuilder();
                i++;
                while (i < lines.length && !lines[i].trim().startsWith("## ") && !lines[i].trim().startsWith("---")) {
                    String t = lines[i].trim();
                    if (!t.isEmpty()) timeLimit.append(t).append("\n");
                    i++;
                }
                ast.setTimeLimit(timeLimit.toString().trim());
                continue;
            }

            if (trimmed.startsWith("## 变更记录")) {
                if (currentStep != null) {
                    finalizeStep(currentStep, conditionRows, actionRows);
                    ast.getSteps().add(currentStep);
                    currentStep = null;
                }
                i = parseChangelog(ast, lines, i + 1);
                continue;
            }

            // 非 WHEN/步骤/时限/变更记录 的 ## 标题 → 可能是概述
            if (trimmed.startsWith("## ")) {
                if (currentStep != null) {
                    finalizeStep(currentStep, conditionRows, actionRows);
                    ast.getSteps().add(currentStep);
                    currentStep = null;
                }
                // 收集概述文本
                StringBuilder overview = new StringBuilder();
                if (ast.getOverview() != null) overview.append(ast.getOverview()).append("\n");
                overview.append(trimmed).append("\n");
                i++;
                while (i < lines.length && !lines[i].trim().startsWith("## ") && !lines[i].trim().startsWith("---")) {
                    overview.append(lines[i]).append("\n");
                    i++;
                }
                ast.setOverview(overview.toString().trim());
                continue;
            }

            // 当前在步骤内
            if (currentStep != null) {
                if (trimmed.startsWith("### 判断规则")) {
                    currentStep.setType("condition");
                    inConditionTable = true;
                    inActionTable = false;
                    i++;
                    continue;
                }
                if (trimmed.startsWith("### THEN") || trimmed.startsWith("### 执行动作")) {
                    currentStep.setType("action");
                    inActionTable = true;
                    inConditionTable = false;
                    i++;
                    continue;
                }

                // 表格行解析
                if (trimmed.startsWith("|") && inConditionTable) {
                    // 跳过表头行、分隔行
                    if (!trimmed.contains("---") && !trimmed.startsWith("| #") && !trimmed.startsWith("| 序号") && !trimmed.contains("条件 | 结论")) {
                        conditionRows.add(parseTableRow(trimmed));
                    }
                    i++;
                    continue;
                }
                if (trimmed.startsWith("|") && inActionTable) {
                    if (!trimmed.contains("---") && !trimmed.startsWith("| 动作") && !trimmed.startsWith("| 类型")) {
                        actionRows.add(parseTableRow(trimmed));
                    }
                    i++;
                    continue;
                }

                // 非表格内容：视为步骤描述
                if (!trimmed.isEmpty() && !trimmed.startsWith("###") && !trimmed.startsWith("|")) {
                    appendDescription(currentStep, trimmed);
                }
            }

            i++;
        }

        // 处理最后一个步骤
        if (currentStep != null) {
            finalizeStep(currentStep, conditionRows, actionRows);
            ast.getSteps().add(currentStep);
        }

        return ast;
    }

    private static int parseFrontmatter(ProcessAst ast, String[] lines, int start) {
        StringBuilder yaml = new StringBuilder();
        int i = start;
        while (i < lines.length && !lines[i].trim().equals("---")) {
            yaml.append(lines[i]).append("\n");
            i++;
        }
        // 简易 YAML 解析（不依赖 SnakeYAML，直接用 regex）
        String yamlStr = yaml.toString();
        ast.getMeta().setName(extractYamlField(yamlStr, "name"));
        ast.getMeta().setVersion(extractYamlField(yamlStr, "version"));
        ast.getMeta().setOntology(extractYamlField(yamlStr, "ontology"));
        ast.getMeta().setStatus(extractYamlField(yamlStr, "status"));
        ast.getMeta().setDescription(extractYamlField(yamlStr, "description"));
        return i + 1; // 跳过 ---
    }

    private static String extractYamlField(String yaml, String key) {
        Pattern p = Pattern.compile("^" + key + "\\s*:\\s*(.+)$", Pattern.MULTILINE);
        Matcher m = p.matcher(yaml);
        return m.find() ? m.group(1).trim() : null;
    }

    private static int parseWhenClauses(ProcessAst ast, String[] lines, int start) {
        int i = start;
        WhenClause currentClause = null;
        while (i < lines.length) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("## ") || trimmed.startsWith("---")) break;
            if (trimmed.isEmpty()) { i++; continue; }

            // 新的编号条件：1、xxx / 2. xxx / 3) xxx
            Pattern numPattern = Pattern.compile("^(\\d+)[\\.\\)、]\\s*(.+)");
            Matcher m = numPattern.matcher(trimmed);
            if (m.find()) {
                if (currentClause != null) {
                    ast.getTriggers().add(currentClause);
                }
                currentClause = new WhenClause();
                currentClause.setText(m.group(2));
            } else if (currentClause != null && (trimmed.startsWith("-") || trimmed.startsWith("（"))) {
                // 编号条目下的子项
                currentClause.getSubItems().add(trimmed.replaceAll("^[-\\s]+", ""));
            } else {
                // 无编号的纯文本行：每行作为一个独立的触发条件
                if (currentClause != null) {
                    ast.getTriggers().add(currentClause);
                }
                currentClause = new WhenClause();
                currentClause.setText(trimmed);
            }
            i++;
        }
        if (currentClause != null) {
            ast.getTriggers().add(currentClause);
        }
        return i;
    }

    private static int parseChangelog(ProcessAst ast, String[] lines, int start) {
        int i = start;
        while (i < lines.length) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("## ") || trimmed.startsWith("---")) break;
            if (trimmed.startsWith("|") && !trimmed.contains("---")) {
                String[] cells = parseTableRow(trimmed);
                if (cells.length >= 4 && !trimmed.startsWith("| 版本")) {
                    ChangelogEntry entry = new ChangelogEntry();
                    entry.setVersion(cells.length > 0 ? cells[0] : "");
                    entry.setDate(cells.length > 1 ? cells[1] : "");
                    entry.setAuthor(cells.length > 2 ? cells[2] : "");
                    entry.setContent(cells.length > 3 ? cells[3] : "");
                    ast.getChangelog().add(entry);
                }
            }
            i++;
        }
        return i;
    }

    private static int parseRules(ProcessAst ast, String[] lines, int start) {
        int i = start;
        RuleEntry currentRule = null;
        while (i < lines.length) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("## ") || trimmed.startsWith("---")) break;
            if (trimmed.isEmpty()) { i++; continue; }

            // ### 规则N
            Pattern rulePattern = Pattern.compile("^###\\s*规则(\\d+)");
            Matcher rm = rulePattern.matcher(trimmed);
            if (rm.find()) {
                if (currentRule != null) {
                    ast.getRules().add(currentRule);
                }
                currentRule = new RuleEntry();
                currentRule.setIndex(Integer.parseInt(rm.group(1)));
                i++;
                continue;
            }

            // - IF：条件
            // - THEN：结论
            if (currentRule != null) {
                if (trimmed.startsWith("- IF") || trimmed.startsWith("- IF：") || trimmed.startsWith("- IF:")) {
                    String cond = trimmed.replaceFirst("^-\\s*IF[：:]*\\s*", "");
                    currentRule.setCondition(cond);
                } else if (trimmed.startsWith("- THEN") || trimmed.startsWith("- THEN：") || trimmed.startsWith("- THEN:")) {
                    String concl = trimmed.replaceFirst("^-\\s*THEN[：:]*\\s*", "");
                    currentRule.setConclusion(concl);
                } else if (trimmed.startsWith("- 参考来源") || trimmed.startsWith("- 参考：") || trimmed.startsWith("- 参考:")) {
                    String ref = trimmed.replaceFirst("^-\\s*参考[来源：:]*\\s*", "");
                    currentRule.setReference(ref);
                } else if (trimmed.startsWith("- ")) {
                    // 其他列表项追加到结论（如约束要求、备注等）
                    String extra = trimmed.replaceFirst("^-\\s*", "");
                    if (currentRule.getConclusion() != null) {
                        currentRule.setConclusion(currentRule.getConclusion() + "；" + extra);
                    } else {
                        currentRule.setConclusion(extra);
                    }
                }
            }
            i++;
        }
        if (currentRule != null) {
            ast.getRules().add(currentRule);
        }
        return i;
    }

    private static void appendDescription(ProcessStep step, String text) {
        if (step.getDescription() == null || step.getDescription().isEmpty()) {
            step.setDescription(text);
        } else {
            step.setDescription(step.getDescription() + "\n" + text);
        }
    }

    private static void finalizeStep(ProcessStep step, List<String[]> conditionRows, List<String[]> actionRows) {
        for (String[] row : conditionRows) {
            ConditionRule rule = new ConditionRule();
            if (row.length > 0) {
                try { rule.setPriority(Integer.parseInt(row[0].trim())); } catch (NumberFormatException ignored) {}
            }
            if (row.length > 1) rule.setCondition(row[1].trim());
            if (row.length > 2) rule.setConclusion(row[2].trim());
            if (row.length > 3) {
                String target = row[3].trim().replaceAll("^→\\s*", "");
                rule.setTargetStep(target);
            }
            step.getConditions().add(rule);
        }
        for (String[] row : actionRows) {
            ActionItem item = new ActionItem();
            if (row.length > 0) item.setType(row[0].trim());
            if (row.length > 1) item.setContent(row[1].trim());
            step.getActions().add(item);
        }
        if (!step.getConditions().isEmpty()) step.setType("condition");
        if (!step.getActions().isEmpty() && step.getType() == null) step.setType("action");
        if (step.getType() == null) step.setType("action");
    }

    private static String[] parseTableRow(String line) {
        return Arrays.stream(line.split("\\|"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
    }

    // ================================================================
    // AST → Markdown
    // ================================================================

    public static String serialize(ProcessAst ast) {
        StringBuilder sb = new StringBuilder();

        // YAML frontmatter
        sb.append("---\n");
        if (ast.getMeta().getName() != null) sb.append("name: ").append(ast.getMeta().getName()).append("\n");
        if (ast.getMeta().getVersion() != null) sb.append("version: ").append(ast.getMeta().getVersion()).append("\n");
        if (ast.getMeta().getOntology() != null) sb.append("ontology: ").append(ast.getMeta().getOntology()).append("\n");
        if (ast.getMeta().getStatus() != null) sb.append("status: ").append(ast.getMeta().getStatus()).append("\n");
        if (ast.getMeta().getDescription() != null) sb.append("description: ").append(ast.getMeta().getDescription()).append("\n");
        sb.append("---\n\n");

        // 标题
        sb.append("# ").append(ast.getMeta().getName() != null ? ast.getMeta().getName() : "业务流程").append("\n\n");

        // 概述
        if (ast.getOverview() != null && !ast.getOverview().isBlank()) {
            sb.append(ast.getOverview()).append("\n\n");
        }

        // WHEN 触发条件
        if (!ast.getTriggers().isEmpty()) {
            sb.append("## WHEN 触发条件\n\n");
            int idx = 1;
            for (WhenClause clause : ast.getTriggers()) {
                sb.append(idx).append("、").append(clause.getText()).append("\n");
                for (String sub : clause.getSubItems()) {
                    sb.append("   （").append(sub).append("）\n");
                }
                idx++;
            }
            sb.append("\n");
        }

        // 规则
        if (!ast.getRules().isEmpty()) {
            sb.append("## 规则\n\n");
            for (RuleEntry rule : ast.getRules()) {
                sb.append("### 规则").append(rule.getIndex()).append("\n");
                if (rule.getCondition() != null) {
                    sb.append("- IF：").append(rule.getCondition()).append("\n");
                }
                if (rule.getConclusion() != null) {
                    sb.append("- THEN：").append(rule.getConclusion()).append("\n");
                }
                if (rule.getReference() != null) {
                    sb.append("- 参考来源：").append(rule.getReference()).append("\n");
                }
                sb.append("\n");
            }
        }

        // 步骤
        for (ProcessStep step : ast.getSteps()) {
            sb.append("## ").append(step.getName()).append("\n\n");

            if (step.getDescription() != null && !step.getDescription().isBlank()) {
                sb.append(step.getDescription()).append("\n\n");
            }

            if (!step.getConditions().isEmpty()) {
                sb.append("### 判断规则\n\n");
                sb.append("| # | 条件 | 结论 | 下一步 |\n");
                sb.append("|---|------|:----:|--------|\n");
                for (ConditionRule rule : step.getConditions()) {
                    sb.append("| ").append(rule.getPriority())
                            .append(" | ").append(nullToEmpty(rule.getCondition()))
                            .append(" | ").append(nullToEmpty(rule.getConclusion()))
                            .append(" | → ").append(nullToEmpty(rule.getTargetStep()))
                            .append(" |\n");
                }
                sb.append("\n");
            }

            if (!step.getActions().isEmpty()) {
                sb.append("### THEN 执行动作\n\n");
                sb.append("| 动作 | 内容 |\n");
                sb.append("|------|------|\n");
                for (ActionItem item : step.getActions()) {
                    sb.append("| ").append(nullToEmpty(item.getType()))
                            .append(" | ").append(nullToEmpty(item.getContent()))
                            .append(" |\n");
                }
                sb.append("\n");
            }
        }

        // 时限
        if (ast.getTimeLimit() != null && !ast.getTimeLimit().isBlank()) {
            sb.append("## 时限\n\n").append(ast.getTimeLimit()).append("\n\n");
        }

        // 变更记录
        if (!ast.getChangelog().isEmpty()) {
            sb.append("---\n\n## 变更记录\n\n");
            sb.append("| 版本 | 日期 | 变更人 | 变更内容 |\n");
            sb.append("|------|------|--------|----------|\n");
            for (ChangelogEntry entry : ast.getChangelog()) {
                sb.append("| ").append(nullToEmpty(entry.getVersion()))
                        .append(" | ").append(nullToEmpty(entry.getDate()))
                        .append(" | ").append(nullToEmpty(entry.getAuthor()))
                        .append(" | ").append(nullToEmpty(entry.getContent()))
                        .append(" |\n");
            }
            sb.append("\n");
        }

        return sb.toString();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
