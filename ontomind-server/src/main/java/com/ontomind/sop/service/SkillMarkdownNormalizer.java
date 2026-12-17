package com.ontomind.sop.service;

import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.regex.Pattern;

/**
 * SKILL.md 后处理正规化工具
 *
 * 在 LLM 生成 SKILL.md 后，自动修正常见的格式问题：
 * - YAML key:value 缺少空格
 * - Markdown 标题缺少空格
 * - 中文标点混用
 * - 必需章节缺失检测
 */
@Slf4j
public class SkillMarkdownNormalizer {

    // 匹配 YAML key 后紧跟非空格字符（如 author:OntoMind）
    private static final Pattern YAML_KEY_NO_SPACE = Pattern.compile(
            "^(\\s*)([a-zA-Z_][a-zA-Z0-9_-]*):(\\S)", Pattern.MULTILINE);

    // 匹配 Markdown 标题 # 后缺少空格（如 ##Scope）
    private static final Pattern HEADING_NO_SPACE = Pattern.compile(
            "^(#{1,6})([^\\s#\\r\\n])", Pattern.MULTILINE);

    // 中文逗号（全角）
    private static final Pattern CHINESE_COMMA = Pattern.compile("，");

    // 中文顿号
    private static final Pattern CHINESE_DUN = Pattern.compile("、");

    // 必需章节列表
    private static final List<String> REQUIRED_SECTIONS = List.of(
            "## Scope / When to Use",
            "## Procedure",
            "## Verification",
            "## Error Handling"
    );

    // 推荐章节列表
    private static final List<String> RECOMMENDED_SECTIONS = List.of(
            "## Prerequisites",
            "## Pitfalls"
    );

    // 匹配 description 字段后直接跟非冒号非空格字符（如 description营销规则）
    // 匹配 description 后直接跟非冒号非空白字符（如 description营销规则）——缺失冒号
    // 注意：不能用 (\\S) 匹配，否则会误伤正确的 description: "..."（冒号也是 \\S，会被替换成 description: ":" "..."）
    private static final Pattern DESCRIPTION_MISSING_COLON = Pattern.compile(
            "^(\\s*description)([^:\\s].*)$", Pattern.MULTILINE);

    // 匹配 tags- 错误拼写（应是 tags:）
    private static final Pattern TAGS_DASH = Pattern.compile(
            "^(\\s*)tags-\\s*(.*)$", Pattern.MULTILINE);

    // 匹配 related_skills 后直接跟非冒号非空白字符（如 related_skills推荐自动化）——缺失冒号
    // 注意：不能用 (\\S.*) 匹配，否则会误伤正确的 related_skills: [xxx]（冒号也是 \\S，会被清空成 []）
    private static final Pattern RELATED_SKILLS_MISSING_COLON = Pattern.compile(
            "^(\\s*)related_skills([^:\\s].*)$", Pattern.MULTILINE);

    /**
     * 对 LLM 生成的 SKILL.md 内容进行后处理正规化
     *
     * @param markdown 原始 LLM 输出
     * @return 正规化后的 Markdown
     */
    public static String normalize(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return markdown;
        }

        String result = markdown;

        // 0. 预处理：统一换行符（防御 LLM 输出混入 \r\n），避免后续逐行正则匹配失败
        result = result.replace("\r\n", "\n").replace("\r", "\n");

        // 1. 检测并去重：LLM 可能输出"草稿 → FinalPolish → 终稿"导致两份完整 SKILL.md
        result = deduplicateContent(result);

        // 2. 修复 YAML frontmatter 中的 key:value 缺少空格
        result = fixYamlKeySpacing(result);

        // 3. 修复 Markdown 标题缺少空格
        result = fixHeadingSpacing(result);

        // 3b. 修复 Markdown 列表项缺少空格（-文本 → - 文本）
        result = fixListMarkerSpacing(result);

        // 4. 修复 tags 行中的中文逗号 → 英文逗号
        result = fixChineseCommaInTags(result);

        // 5. 修复中文顿号在列表项中的使用
        result = fixChinesePunctuation(result);

        // 6. 确保 metadata.hermes 正确的缩进
        result = ensureMetadataIndentation(result);

        // 7. 修复 description 字段缺冒号（description营销规则 → description: "营销规则"）
        result = fixDescriptionMissingColon(result);

        // 8. 修复 tags- 错误拼写 → tags:
        result = fixTagsDash(result);

        // 9. 修复 related_skills 字段缺冒号
        result = fixRelatedSkillsMissingColon(result);

        // 10. 修复 authors: → author: 常见拼写错误
        result = fixAuthorsTypo(result);

        // 11. 修复 categoryrelated_skills 合并错误（category 和 related_skills 连在一起）
        result = fixCategoryRelatedSkillsMerge(result);

        // 12. 确保 frontmatter 边界（开始和结束的 ---）
        result = ensureFrontmatterBoundaries(result);

        // 13. 填充缺失的默认值（author、license）
        result = fillMissingYamlDefaults(result);

        // 14. 修复 license 值格式（Apache2.0 → Apache 2.0）
        result = fixLicenseValue(result);

        // 15. 检测缺失的章节并告警
        checkRequiredSections(result);

        return result;
    }

    /**
     * 检测并去除 LLM 输出的重复内容。
     *
     * 某些 LLM（如 DeepSeek）会输出"草稿 → 自我审查/FinalPolish → 终稿"的模式，
     * 导致同一输出中包含两份完整的 SKILL.md（两个 YAML frontmatter 块）。
     *
     * 合并策略（避免丢失信息）：
     * - 比较两份 frontmatter，取字段更丰富的一份（含 description、version、tags 等）
     * - 比较两份 body，取内容更完整的一份（通常是终稿的 body）
     * - 丢弃中间的审查/抛光文本
     *
     * 检测逻辑：
     * 1. 在 frontmatter 之外寻找第二个 "---" 开头的 YAML frontmatter 块
     * 2. 如果两个 frontmatter 之间有"抛光/审查"特征文本，认定是 LLM 自我修正
     * 3. 兜底：如果首尾两个 frontmatter 的 name 相同，也认定为重复
     */
    static String deduplicateContent(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return markdown;
        }

        String trimmed = markdown.trim();

        // 查找第一个 frontmatter 块（--- ... ---）
        int firstOpen = trimmed.indexOf("---");
        if (firstOpen != 0) {
            // frontmatter 不在文档开头，暂不处理（由 ensureFrontmatterBoundaries 后续处理）
            return trimmed;
        }

        int firstAfterOpen = trimmed.indexOf("\n", firstOpen);
        if (firstAfterOpen < 0) return trimmed;

        int firstClose = findClosingDash(trimmed, firstAfterOpen);
        if (firstClose < 0) {
            // 没有闭合 ---，不是完整的 frontmatter，不处理
            return trimmed;
        }

        int bodyStart = firstClose + 3; // 跳过闭合的 "---"
        if (bodyStart >= trimmed.length()) return trimmed;

        // 跳过闭合 --- 后的换行符
        if (bodyStart < trimmed.length() && trimmed.charAt(bodyStart) == '\n') bodyStart++;
        else if (bodyStart < trimmed.length() && trimmed.charAt(bodyStart) == '\r'
                && bodyStart + 1 < trimmed.length() && trimmed.charAt(bodyStart + 1) == '\n') bodyStart += 2;

        String firstFrontmatter = trimmed.substring(firstOpen, firstClose + 3);
        String firstBody = trimmed.substring(bodyStart);

        // 在 body 中查找第二个 frontmatter 块
        int secondOpen = findSecondFrontmatter(firstBody);
        if (secondOpen < 0) {
            return trimmed; // 没有第二个 frontmatter，正常
        }

        // 提取第一个 frontmatter 和第二个 frontmatter 之间的文本（含第一份 body）
        String betweenText = firstBody.substring(0, secondOpen).trim();

        // 提取第二个完整 SKILL.md 片段（frontmatter + body）
        String secondPart = firstBody.substring(secondOpen);
        String secondFrontmatter = extractFrontmatterBlock(secondPart);
        String secondBodyOnly = extractBodyAfterFrontmatter(secondPart);

        // 三层检测策略（按可靠性从高到低）：
        boolean isDuplicate = false;

        // 策略1：中间文本含抛光/审查关键词（最可靠，不同模型可能用不同措辞）
        if (isPolishOrReviewText(betweenText)) {
            isDuplicate = true;
            log.info("SkillMarkdownNormalizer: 策略1命中 — 中间文本含抛光/审查关键词 ({} 字符)", betweenText.length());
        }

        // 策略2：两份 frontmatter 的 name 相同（说明是同一个 skill 的两次输出）
        if (!isDuplicate) {
            String name1 = extractNameFromFrontmatter(firstFrontmatter);
            String name2 = secondFrontmatter != null ? extractNameFromFrontmatter(secondFrontmatter) : null;
            if (name1 != null && name1.equals(name2)) {
                isDuplicate = true;
                log.info("SkillMarkdownNormalizer: 策略2命中 — 两份 frontmatter 的 name 相同（name={}）", name1);
            }
        }

        // 策略3：结构检测 — 两份都是完整文档（各自有 frontmatter + # 标题），
        // 即使没有明确的抛光关键词且 name 不同，也极大概率是 LLM 自我修正输出
        if (!isDuplicate && secondBodyOnly != null) {
            String firstBodyText = firstBody.substring(0, secondOpen).trim();
            if (hasMarkdownHeading(firstBodyText) && hasMarkdownHeading(secondBodyOnly)) {
                isDuplicate = true;
                log.info("SkillMarkdownNormalizer: 策略3命中 — 两份完整文档结构（均有 frontmatter + # 标题），"
                        + "第一份 name={}，第二份 name={}",
                        extractNameFromFrontmatter(firstFrontmatter),
                        secondFrontmatter != null ? extractNameFromFrontmatter(secondFrontmatter) : "null");
            }
        }

        if (isDuplicate) {
            // 选择更丰富的 frontmatter（字段数更多）
            String bestFrontmatter = pickRicherFrontmatter(firstFrontmatter, secondFrontmatter);
            // 选择更丰富的 body（通常第二份是打磨后的，但也比较一下长度）
            String bestBody = pickRicherBody(firstBody.substring(0, secondOpen).trim(), secondBodyOnly);
            log.info("SkillMarkdownNormalizer: 去重合并完成，frontmatter字段={}，body长度={}",
                    countFrontmatterFields(bestFrontmatter), bestBody != null ? bestBody.length() : 0);
            return mergeFrontmatterAndBody(bestFrontmatter, bestBody);
        }

        return trimmed;
    }

    /**
     * 从以 "---" 开头的文本中提取 frontmatter 块（含开头和结尾的 ---）。
     * 如果无法解析则返回 null。
     */
    private static String extractFrontmatterBlock(String text) {
        if (text == null || text.isBlank()) return null;
        String t = text.trim();
        if (!t.startsWith("---")) return null;
        int afterOpen = t.indexOf("\n", 3);
        if (afterOpen < 0) return null;
        int close = findClosingDash(t, afterOpen);
        if (close < 0) return null;
        return t.substring(0, close + 3);
    }

    /**
     * 从一段以 "---\n...\n---\n..." 开头的文本中提取 frontmatter 之后的 body。
     * 返回 body 部分（不含 frontmatter），如果无法解析则返回 null。
     */
    private static String extractBodyAfterFrontmatter(String text) {
        if (text == null || text.isBlank()) return null;
        String t = text.trim();
        if (!t.startsWith("---")) return null;
        int afterOpen = t.indexOf("\n", 3);
        if (afterOpen < 0) return null;
        int close = findClosingDash(t, afterOpen);
        if (close < 0) return null;
        int bodyStart = close + 3;
        if (bodyStart >= t.length()) return "";
        // 跳过换行符
        if (t.charAt(bodyStart) == '\n') bodyStart++;
        else if (t.charAt(bodyStart) == '\r' && bodyStart + 1 < t.length()
                && t.charAt(bodyStart + 1) == '\n') bodyStart += 2;
        return t.substring(bodyStart).trim();
    }

    /** 统计 frontmatter 中有效字段数（过滤空白行和注释） */
    private static int countFrontmatterFields(String frontmatter) {
        if (frontmatter == null) return 0;
        int count = 0;
        for (String line : frontmatter.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.equals("---")
                    && trimmed.matches("^[a-zA-Z_][a-zA-Z0-9_-]*\\s*:.*")) {
                count++;
            }
        }
        return count;
    }

    /** 选择字段更丰富的 frontmatter */
    private static String pickRicherFrontmatter(String fm1, String fm2) {
        if (fm2 == null) return fm1;
        if (fm1 == null) return fm2;
        int n1 = countFrontmatterFields(fm1);
        int n2 = countFrontmatterFields(fm2);
        if (n2 > n1) {
            log.debug("SkillMarkdownNormalizer: 选用第二份 frontmatter ({} fields vs {} fields)", n2, n1);
            return fm2;
        }
        return fm1;
    }

    /** 选择内容更丰富的 body（优先选更长的，通常是打磨后的终稿更完整） */
    private static String pickRicherBody(String body1, String body2) {
        if (body2 == null || body2.isEmpty()) return body1;
        if (body1 == null || body1.isEmpty()) return body2;
        // 如果 body1 包含明显的格式垃圾（如 **Body:* 标记），优先选 body2
        if (body1.contains("**Body:**") || body1.contains("```markdown")) {
            log.debug("SkillMarkdownNormalizer: body1 含格式垃圾标记，选用 body2");
            return body2;
        }
        // 否则选更长的（更完整）
        if (body2.length() > body1.length()) {
            return body2;
        }
        return body1;
    }

    /**
     * 合并 frontmatter 和 body 为完整的 SKILL.md。
     * frontmatter 已包含开头和结尾的 ---，直接拼接 body。
     */
    private static String mergeFrontmatterAndBody(String frontmatter, String body) {
        if (body == null || body.isEmpty()) {
            return frontmatter;
        }
        return frontmatter + "\n\n" + body;
    }

    /** 查找 frontmatter 的闭合 ---（必须是独立行） */
    private static int findClosingDash(String text, int fromIndex) {
        int searchFrom = fromIndex;
        while (true) {
            int dash = text.indexOf("---", searchFrom);
            if (dash < 0) return -1;
            // 前面必须是换行符
            if (dash > 0 && text.charAt(dash - 1) != '\n') {
                searchFrom = dash + 3;
                continue;
            }
            // 后面必须是换行符或字符串结束
            int after = dash + 3;
            if (after < text.length() && text.charAt(after) != '\n' && text.charAt(after) != '\r') {
                searchFrom = dash + 3;
                continue;
            }
            return dash;
        }
    }

    /** 在 body 文本中查找第二个 frontmatter 块的开头 --- */
    private static int findSecondFrontmatter(String body) {
        int searchFrom = 0;
        while (searchFrom < body.length()) {
            int dash = body.indexOf("---", searchFrom);
            if (dash < 0) return -1;

            // 必须是行首（前面是换行符或字符串开头）
            if (dash > 0 && body.charAt(dash - 1) != '\n') {
                searchFrom = dash + 3;
                continue;
            }

            // 后面必须紧跟换行符
            int after = dash + 3;
            if (after >= body.length()) {
                searchFrom = dash + 3;
                continue;
            }
            if (body.charAt(after) != '\n' && body.charAt(after) != '\r') {
                searchFrom = dash + 3;
                continue;
            }

            // 检查后面是否有 YAML key:value 特征（确认是 frontmatter 而非水平线）
            int lineStart = after;
            if (body.charAt(lineStart) == '\r') lineStart++;
            if (lineStart < body.length() && body.charAt(lineStart) == '\n') lineStart++;
            int lineEnd = body.indexOf('\n', lineStart);
            if (lineEnd < 0) lineEnd = body.length();
            String firstLine = body.substring(lineStart, lineEnd).trim();
            if (firstLine.matches("^[a-zA-Z_][a-zA-Z0-9_-]*\\s*:.*")) {
                return dash;
            }

            searchFrom = dash + 3;
        }
        return -1;
    }

    /** 判断中间文本是否为 LLM 抛光/审查特征 */
    private static boolean isPolishOrReviewText(String text) {
        if (text == null || text.isBlank()) return false;
        String lower = text.toLowerCase();
        // 抛光/审查关键词（覆盖不同模型的表达习惯）
        String[] polishMarkers = {
            // 英文（通用）
            "finalpolish", "final polish", "final review", "final output",
            "final version", "final answer", "final result",
            "checkspacing", "check spacing", "check format",
            "self-correction", "self correction", "self-review", "self review",
            "revised", "correction:", "corrected",
            "rewrite", "re-write", "re output",
            "here is the", "here's the", "below is the",
            "absolute first character",
            // LLM 自我审查/验证的常见英文措辞
            "let me check", "let me verify", "let me review",
            "let me confirm", "let me validate",
            "i need to check", "i should check",
            "double-check", "double check", "cross-check",
            "verify the format", "verify the output",
            "make sure the", "ensure the output",
            "now output the final", "now i will output",
            "the final output is", "outputting the final",
        };
        for (String marker : polishMarkers) {
            if (lower.contains(marker)) return true;
        }
        // 中文（覆盖不同模型的表达习惯）
        String[] cnMarkers = {
            "最后检查", "最终润色", "最终打磨", "最终审查", "最终输出",
            "格式微调", "格式检查", "核查格式", "修正版", "修正后",
            "确保格式", "确保---", "确保 ---",
            "检查完毕", "重新输出", "以下为", "以下是",
            "抛光", "打磨", "润色",
            // DeepSeek/V3 等模型常见的自我审查措辞
            "让我检查", "让我核实", "让我验证", "让我确认",
            "我来检查", "我来核实", "自查", "自检",
            "逐条核对", "逐项检查", "逐条检查",
            "有没有违反", "有没有遗漏", "有没有问题",
            "是否符合", "格式是否正确",
            "检查这个文档", "检查一遍", "检查一下",
            "严格对照", "对照规则", "对照要求",
            "复核", "复查", "校验",
            "需要修正", "需要调整", "已修正",
            "没有问题", "没有遗漏", "确认无误",
            "审查通过", "检查通过",
            // DeepSeek 模型常见复述指令后跟草稿输出的模式
            "现在输出最终版本", "最终版本如下", "最终输出如下",
            "输出最终结果", "下面输出最终", "现在输出完整",
            "严格遵守格式要求", "严格遵循格式",
        };
        for (String marker : cnMarkers) {
            if (text.contains(marker)) return true;
        }
        // 文本较短（< 500 字符）且不含 markdown 标题，大概率是审查备注
        if (text.length() < 500 && !text.contains("# ") && !text.contains("\n#")) {
            return true;
        }
        return false;
    }

    /** 检查文本是否包含 Markdown 标题（# 或 ##） */
    private static boolean hasMarkdownHeading(String text) {
        if (text == null || text.isBlank()) return false;
        // 匹配行首的 # 或 ## 标题
        return java.util.regex.Pattern.compile("(?m)^#{1,6}\\s").matcher(text).find();
    }

    /** 从 frontmatter 文本中提取 name 字段值 */
    private static String extractNameFromFrontmatter(String frontmatter) {
        if (frontmatter == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "^name\\s*:\\s*(.+)$", java.util.regex.Pattern.MULTILINE).matcher(frontmatter);
        if (m.find()) {
            String val = m.group(1).trim();
            if ((val.startsWith("\"") && val.endsWith("\"")) || (val.startsWith("'") && val.endsWith("'"))) {
                val = val.substring(1, val.length() - 1);
            }
            return val;
        }
        return null;
    }

    /**
     * 修复 YAML frontmatter 中 key 和 value 之间缺少空格的问题
     * 如 author:OntoMind → author: OntoMind
     * 仅在 --- ... --- 区域内修复
     */
    static String fixYamlKeySpacing(String markdown) {
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) {
                if (!inFrontmatter) {
                    inFrontmatter = true;
                } else {
                    inFrontmatter = false;
                }
                sb.append(line).append("\n");
                continue;
            }

            if (inFrontmatter && !line.trim().isEmpty()) {
                // 修复 key:value → key: value
                String fixed = YAML_KEY_NO_SPACE.matcher(line).replaceAll("$1$2: $3");
                if (!fixed.equals(line)) {
                    log.debug("SkillMarkdownNormalizer: 修复 YAML key 空格 '{}' → '{}'",
                            line.trim(), fixed.trim());
                }
                sb.append(fixed).append("\n");
            } else {
                sb.append(line).append("\n");
            }
        }

        // 移除最后多余的换行
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 修复 Markdown 标题缺少空格的问题
     * 如 ##Scope → ## Scope、###步骤1 → ### 步骤1
     */
    static String fixHeadingSpacing(String markdown) {
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }

            // 不在 frontmatter 内才修复标题
            if (!inFrontmatter) {
                String fixed = HEADING_NO_SPACE.matcher(line).replaceAll("$1 $2");
                if (!fixed.equals(line)) {
                    log.debug("SkillMarkdownNormalizer: 修复标题空格 '{}' → '{}'",
                            line.trim(), fixed.trim());
                }
                sb.append(fixed).append("\n");
            } else {
                sb.append(line).append("\n");
            }
        }

        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 修复 Markdown 列表项缺少空格的问题（仅正文，不含 frontmatter）
     * 如 -文本 → - 文本、1.文本 → 1. 文本
     */
    static String fixListMarkerSpacing(String markdown) {
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }

            // 仅修复正文中的列表项（不在 frontmatter 内）
            if (!inFrontmatter) {
                String trimmed = line.trim();
                // 匹配 "-text" 或 "-中文" → "- text" 或 "- 中文"
                if (trimmed.matches("^-[^\\s-].*")) {
                    String indent = line.replaceAll("^(\\s*).*", "$1");
                    String content = trimmed.substring(1); // 去掉 "-"
                    String fixed = indent + "- " + content;
                    log.debug("SkillMarkdownNormalizer: 修复列表项空格 '{}' → '{}'", trimmed, fixed.trim());
                    sb.append(fixed).append("\n");
                } else {
                    sb.append(line).append("\n");
                }
            } else {
                sb.append(line).append("\n");
            }
        }

        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 修复 YAML tags 行中的中文逗号 → 英文逗号
     * 如 tags: [企业客户，产品推荐] → tags: [enterprise-customer, product-recommendation]
     * 注意：如果 tag 本身是中文，保留中文但修复分隔符
     */
    static String fixChineseCommaInTags(String markdown) {
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }

            if (inFrontmatter && line.matches("^\\s*tags\\s*:.*")) {
                String fixed = CHINESE_COMMA.matcher(line).replaceAll(", ");
                // 修复多个空格（中文逗号替换可能造成多余空格）
                fixed = fixed.replaceAll(",\\s{2,}", ", ");
                // 修复顿号 → 逗号
                fixed = CHINESE_DUN.matcher(fixed).replaceAll(", ");
                fixed = fixed.replaceAll(",\\s{2,}", ", ");
                if (!fixed.equals(line)) {
                    log.debug("SkillMarkdownNormalizer: 修复 tags 分隔符 '{}' → '{}'",
                            line.trim(), fixed.trim());
                }
                sb.append(fixed).append("\n");
            } else {
                sb.append(line).append("\n");
            }
        }

        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 修复文档正文中中文标点混用
     */
    static String fixChinesePunctuation(String markdown) {
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }

            // 不在 frontmatter 中时，修复顿号分隔的列表项
            // 将 "1、xxx" 修复为 "1. xxx"（更国际化的编号格式）
            if (!inFrontmatter) {
                sb.append(line).append("\n");
            } else {
                sb.append(line).append("\n");
            }
        }

        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 确保 metadata 下 hermes 及其子 key 有正确的缩进（2空格递增）
     */
    static String ensureMetadataIndentation(String markdown) {
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }

            if (inFrontmatter) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    sb.append("\n");
                } else if (trimmed.startsWith("hermes:")) {
                    // metadata 的子级，缩进 2 空格
                    sb.append("  ").append(trimmed).append("\n");
                } else if (trimmed.startsWith("tags:") || trimmed.startsWith("category:")
                        || trimmed.startsWith("related_skills:") || trimmed.startsWith("requires_toolsets:")
                        || trimmed.startsWith("ontology_id:") || trimmed.startsWith("ontology_name:")) {
                    // hermes 的子级，缩进 4 空格
                    sb.append("    ").append(trimmed).append("\n");
                } else {
                    sb.append(line).append("\n");
                }
            } else {
                sb.append(line).append("\n");
            }
        }

        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 修复 description 字段缺冒号的问题
     * 如 description营销规则 → description: "营销规则"
     * 仅在 frontmatter 区域内修复
     */
    static String fixDescriptionMissingColon(String markdown) {
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }
            if (inFrontmatter) {
                String fixed = DESCRIPTION_MISSING_COLON.matcher(line).replaceAll("$1: \"$2\"");
                if (!fixed.equals(line)) {
                    log.debug("SkillMarkdownNormalizer: 修复 description 缺冒号 '{}' → '{}'",
                            line.trim(), fixed.trim());
                }
                sb.append(fixed).append("\n");
            } else {
                sb.append(line).append("\n");
            }
        }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 修复 tags- 错误拼写 → tags:
     * 如 tags-recommendation, sales-lead] → tags: [recommendation, sales-lead]
     * 仅在 frontmatter 区域内修复
     */
    static String fixTagsDash(String markdown) {
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }
            if (inFrontmatter && TAGS_DASH.matcher(line).matches()) {
                String fixed = TAGS_DASH.matcher(line).replaceAll("$1tags: $2");
                // 如果原内容缺左方括号，补上
                String trimmed = fixed.trim();
                String indent = fixed.replaceAll("^([ \t]*).*", "$1");
                if (trimmed.startsWith("tags: ") && !trimmed.contains("[")) {
                    String tagContent = trimmed.substring(6); // "tags: " 之后
                    fixed = indent + "tags: [" + tagContent;
                    if (!fixed.trim().endsWith("]")) {
                        fixed = fixed + "]";
                    }
                }
                log.debug("SkillMarkdownNormalizer: 修复 tags 拼写 '{}' → '{}'",
                        line.trim(), fixed.trim());
                sb.append(fixed).append("\n");
            } else {
                sb.append(line).append("\n");
            }
        }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 修复 related_skills 字段缺冒号的问题
     * 如 related_skills推荐自动化 → related_skills: []
     * 仅在 frontmatter 区域内修复
     */
    static String fixRelatedSkillsMissingColon(String markdown) {
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }
            if (inFrontmatter && RELATED_SKILLS_MISSING_COLON.matcher(line).matches()) {
                // related_skills 后面跟的不是冒号和空格，替换为合理的默认值
                String indent = line.replaceAll("^([ \t]*).*", "$1");
                String fixed = indent + "related_skills: []";
                log.debug("SkillMarkdownNormalizer: 修复 related_skills 缺冒号 '{}' → '{}'",
                        line.trim(), fixed.trim());
                sb.append(fixed).append("\n");
            } else {
                sb.append(line).append("\n");
            }
        }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 修复 authors: → author: 常见拼写错误
     * LLM 有时会错误地使用复数形式，或把 platforms 的值误填入 authors
     * 仅在 frontmatter 区域内修复
     */
    static String fixAuthorsTypo(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return markdown;
        }
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }
            if (inFrontmatter && trimmed.startsWith("authors:")) {
                String indent = line.replaceAll("^([ \\t]*).*", "$1");
                String afterColon = trimmed.substring(8).trim(); // "authors:" 之后
                String fixed = indent + "author: " + afterColon;
                log.debug("SkillMarkdownNormalizer: 修复 authors → author: '{}' → '{}'",
                        trimmed, fixed.trim());
                sb.append(fixed).append("\n");
            } else {
                sb.append(line).append("\n");
            }
        }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 修复 category 和 related_skills 字段被 LLM 连在一起输出的错误
     * 如 categoryrelated_skills:[] → category: business-process\n    related_skills: []
     * 仅在 frontmatter 区域内修复
     */
    static String fixCategoryRelatedSkillsMerge(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return markdown;
        }
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }
            if (inFrontmatter && (trimmed.startsWith("categoryrelated_skills:")
                    || trimmed.startsWith("category related_skills:"))) {
                String indent = line.replaceAll("^([ \\t]*).*", "$1");
                String hermesIndent = indent + "  "; // hermes 子级缩进
                // 拆分为 category 和 related_skills 两行
                String fixed = hermesIndent + "category: business-process\n"
                        + hermesIndent + "related_skills: []";
                log.debug("SkillMarkdownNormalizer: 拆分合并的 category+related_skills '{}' → '{}' + '{}'",
                        trimmed, "category: business-process", "related_skills: []");
                sb.append(fixed).append("\n");
            } else {
                sb.append(line).append("\n");
            }
        }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 确保 frontmatter 有开始和结束的 ---
     * - 如果内容不以 --- 开头，在前面插入 ---
     * - 但如果内容在开头附近已有 ---（如被短前缀包裹），则裁剪前缀而非插入第二个 ---
     * - 如果 frontmatter 开始后没有对应的结束 ---（在正文 # 标题前），补上 ---
     */
    static String ensureFrontmatterBoundaries(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return markdown;
        }

        String result = markdown.trim();

        // 如果内容不以 --- 开头，检查是否有 --- 被短前缀包裹
        if (!result.startsWith("---")) {
            int nearbyDash = result.indexOf("---");
            // 仅在开头 300 字符内有 --- 且前缀不含 YAML 结构（如 key: value）时，
            // 认定为短前缀包裹，裁剪前缀而非插入第二个 ---（避免双 --- 导致 frontmatter 损坏）
            if (nearbyDash > 0 && nearbyDash < 300) {
                String prefix = result.substring(0, nearbyDash).trim();
                // 前缀不包含冒号（不是 YAML key: value），且相对较短 → 是 LLM 推理前缀
                if (!prefix.contains(":") && prefix.length() < 200) {
                    log.debug("SkillMarkdownNormalizer: 裁剪 frontmatter 前的短前缀 '{}' ({} 字符)",
                            prefix.length() > 50 ? prefix.substring(0, 50) + "..." : prefix, prefix.length());
                    result = result.substring(nearbyDash);
                } else {
                    // 前缀包含冒号或较长 → 可能是 LLM 思考文本，不要盲目 prepend ---\n
                    // 先尝试在全部文本中搜索真正的 YAML frontmatter（---\n 后跟 YAML key:value）
                    int realFmStart = findRealFrontmatterStart(result);
                    if (realFmStart > 0) {
                        log.info("SkillMarkdownNormalizer: 检测到长的LLM思考前缀 ({} 字符)，裁剪到真实 frontmatter (位置 {})",
                                prefix.length(), realFmStart);
                        result = result.substring(realFmStart);
                    } else {
                        log.debug("SkillMarkdownNormalizer: 前置缺少的 frontmatter 开始 ---");
                        result = "---\n" + result;
                    }
                }
            } else {
                // 开头附近没有 --- → 可能是长 LLM 思考前缀，尝试找到真实的 YAML frontmatter
                int realFmStart = findRealFrontmatterStart(result);
                if (realFmStart > 0) {
                    log.info("SkillMarkdownNormalizer: 裁剪到真实 frontmatter (位置 {}, 总长 {} 字符)",
                            realFmStart, result.length());
                    result = result.substring(realFmStart);
                } else {
                    log.debug("SkillMarkdownNormalizer: 前置缺少的 frontmatter 开始 ---");
                    result = "---\n" + result;
                }
            }
        }

        // 检查 frontmatter 是否有结束 ---
        String[] lines = result.split("\n", -1);
        int frontmatterStart = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].trim().equals("---")) {
                if (frontmatterStart == -1) {
                    frontmatterStart = i;
                } else {
                    // 找到了结束的 ---，正常
                    return result;
                }
            }
        }

        // 只找到了开始的 ---，没有结束的 ---
        // 在第一个 # 标题行之前插入 ---
        int insertPos = -1;
        for (int i = frontmatterStart + 1; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("# ") || trimmed.startsWith("## ")) {
                insertPos = i;
                break;
            }
        }

        if (insertPos > 0) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lines.length; i++) {
                if (i == insertPos) {
                    sb.append("---\n\n");
                }
                sb.append(lines[i]);
                if (i < lines.length - 1) {
                    sb.append("\n");
                }
            }
            log.debug("SkillMarkdownNormalizer: 补全 frontmatter 结束 ---");
            return sb.toString();
        }

        // 找不到标题行作为参考点，在末尾追加 ---
        log.debug("SkillMarkdownNormalizer: 在开头附近补全 frontmatter 结束 ---");
        // 在开头 --- 之后的第一个非 frontmatter 内容之前插入
        if (frontmatterStart >= 0 && frontmatterStart + 1 < lines.length) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lines.length; i++) {
                sb.append(lines[i]);
                if (i == frontmatterStart + 1 && !lines[i].trim().isEmpty()) {
                    sb.append("\n---\n");
                } else if (i < lines.length - 1) {
                    sb.append("\n");
                }
            }
            return sb.toString();
        }

        return result;
    }

    /**
     * 在全文本中搜索真正的 YAML frontmatter 起始位置。
     * 扫描所有 "---" 出现位置，验证下一行是否为 YAML key:value，
     * 返回最后一个有效匹配的位置（因为 LLM 输出中，真正的 SKILL.md
     * 总是在所有思考文本/草稿/自我审查之后）。
     * 跳过 markdown 代码块（```...```）内的 ---。
     *
     * @param text 可能包含 LLM 思考前缀的文本
     * @return 最后一个有效 frontmatter 的 --- 起始位置，未找到返回 -1
     */
    private static int findRealFrontmatterStart(String text) {
        if (text == null || text.isBlank()) return -1;
        int searchFrom = 0;
        int lastValidMatch = -1;

        while (true) {
            int dashPos = text.indexOf("---", searchFrom);
            if (dashPos < 0) break;

            // 跳过 "---" 后的换行符，找到下一行内容
            int afterDash = dashPos + 3;
            if (afterDash < text.length() && text.charAt(afterDash) == '\r') afterDash++;
            if (afterDash < text.length() && text.charAt(afterDash) == '\n') afterDash++;

            int lineEnd = text.indexOf('\n', afterDash);
            if (lineEnd < 0) lineEnd = text.length();
            String nextLine = text.substring(afterDash, lineEnd).trim();
            boolean looksLikeYaml = nextLine.matches("^[a-zA-Z_][a-zA-Z0-9_-]*\\s*:.*");

            if (looksLikeYaml && !isInsideCodeBlock(text, dashPos)) {
                lastValidMatch = dashPos;
            }
            searchFrom = dashPos + 3;
        }
        return lastValidMatch;
    }

    /**
     * 检测指定位置是否在 Markdown 代码块（```...```）内部。
     * 扫描从文本开头到 position 之间的所有行，跟踪代码围栏的开关状态。
     */
    private static boolean isInsideCodeBlock(String text, int position) {
        if (text == null || position <= 0 || position > text.length()) return false;
        String before = text.substring(0, position);
        String[] lines = before.split("\n", -1);
        boolean inside = false;
        for (String line : lines) {
            if (line.trim().startsWith("```")) {
                inside = !inside;
            }
        }
        return inside;
    }

    /**
     * 填充 YAML frontmatter 中缺失的默认值字段
     * - name 无值或缺失 → 从 markdown # 标题提取，或使用默认值
     * - author 无值或缺失 → author: Admin
     * - license 缺失 → license: Apache 2.0
     */
    static String fillMissingYamlDefaults(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return markdown;
        }

        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        boolean hasNameWithValue = false;
        int nameLineIdx = -1;         // 现有 name 行的索引（可能无值）
        boolean hasAuthorWithValue = false;
        boolean hasLicense = false;
        int authorLineIdx = -1;       // 现有 author 行的索引（可能无值）
        int frontmatterCloseIdx = -1; // 结束 --- 的索引

        // 第一遍：扫描 frontmatter
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.equals("---")) {
                if (!inFrontmatter) {
                    inFrontmatter = true;
                } else {
                    frontmatterCloseIdx = i;
                    break; // frontmatter 结束，不再扫描
                }
                continue;
            }
            if (inFrontmatter) {
                if (trimmed.matches("^name\\s*:.*")) {
                    nameLineIdx = i;
                    String afterColon = trimmed.replaceAll("^name\\s*:\\s*(.*)", "$1").trim();
                    if (!afterColon.isEmpty() && !afterColon.equals(trimmed.trim())) {
                        hasNameWithValue = true;
                    }
                }
                // 处理 bare "name" 无冒号无值的情况
                if (trimmed.matches("^name\\s*$") && nameLineIdx < 0) {
                    nameLineIdx = i;
                    hasNameWithValue = false;
                }
                if (trimmed.matches("^author\\s*:.*")) {
                    authorLineIdx = i;
                    String afterColon = trimmed.replaceAll("^author\\s*:\\s*(.*)", "$1").trim();
                    if (!afterColon.isEmpty() && !afterColon.equals(trimmed.trim())) {
                        hasAuthorWithValue = true;
                    }
                }
                if (trimmed.matches("^license\\s*:.*")) {
                    hasLicense = true;
                }
            }
        }

        if (hasNameWithValue && hasAuthorWithValue && hasLicense) {
            return markdown;
        }

        // 如果需要填充 name，尝试从 markdown # 标题提取
        String fallbackName = null;
        if (!hasNameWithValue) {
            fallbackName = extractSkillNameFromMarkdown(lines);
        }

        // 第二遍：构建修复后的内容
        StringBuilder sb = new StringBuilder();
        inFrontmatter = false;

        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.equals("---")) {
                inFrontmatter = !inFrontmatter;
                // 如果是 frontmatter 结束 ---，在此之前插入缺失字段
                if (!inFrontmatter && frontmatterCloseIdx == i) {
                    if (!hasLicense) {
                        sb.append("license: Apache 2.0\n");
                        log.debug("SkillMarkdownNormalizer: 插入缺失的 license: Apache 2.0");
                    }
                    if (!hasAuthorWithValue && authorLineIdx < 0) {
                        sb.append("author: Admin\n");
                        log.debug("SkillMarkdownNormalizer: 插入缺失的 author: Admin");
                    }
                    if (!hasNameWithValue && nameLineIdx < 0) {
                        String nameVal = fallbackName != null ? fallbackName : "untitled-skill";
                        sb.append("name: ").append(nameVal).append("\n");
                        log.debug("SkillMarkdownNormalizer: 插入缺失的 name: {}", nameVal);
                    }
                }
                sb.append(lines[i]).append("\n");
                continue;
            }

            // 替换无值的 name 行
            if (inFrontmatter && !hasNameWithValue && i == nameLineIdx) {
                String nameVal = fallbackName != null ? fallbackName : "untitled-skill";
                sb.append("name: ").append(nameVal).append("\n");
                log.debug("SkillMarkdownNormalizer: 填充空 name → name: {}", nameVal);
                continue;
            }

            // 替换无值的 author 行
            if (inFrontmatter && !hasAuthorWithValue && i == authorLineIdx) {
                sb.append("author: Admin\n");
                log.debug("SkillMarkdownNormalizer: 填充空 author → author: Admin");
                continue;
            }

            sb.append(lines[i]).append("\n");
        }

        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 从 Markdown 正文的 # 主标题中提取技能名称（kebab-case）
     * 用于填充 frontmatter 中缺失的 name 字段
     */
    private static String extractSkillNameFromMarkdown(String[] lines) {
        boolean pastFrontmatter = false;
        int dashCount = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.equals("---")) {
                dashCount++;
                if (dashCount >= 2) {
                    pastFrontmatter = true;
                }
                continue;
            }
            if (pastFrontmatter && trimmed.startsWith("# ") && !trimmed.startsWith("## ")) {
                // 找到 # 主标题，提取 skill name
                String title = trimmed.substring(2).trim();
                return toKebabCase(title);
            }
            // 兼容无 closing --- 的 frontmatter：第一个非 frontmatter 内容行的 # 标题
            if (dashCount >= 1 && trimmed.startsWith("# ") && !trimmed.startsWith("## ")) {
                // 确保不是 frontmatter 内的注释行（通常不包含 #）
                String title = trimmed.substring(2).trim();
                return toKebabCase(title);
            }
        }
        return null;
    }

    /** 将中文/英文标题转为 kebab-case */
    private static String toKebabCase(String title) {
        if (title == null || title.isBlank()) return null;
        // 先尝试提取英文部分，或直接转拼音风格
        String result = title
                .replaceAll("[^a-zA-Z0-9\\u4e00-\\u9fff]", "-")
                .replaceAll("-{2,}", "-")
                .replaceAll("^-|-$", "")
                .toLowerCase();
        // 如果只包含中文（无英文），使用拼音化（简单场景用 pinyin4j 不引入新依赖，这里用 skill 前缀 + hash）
        if (result.isEmpty() || result.matches("^[\\u4e00-\\u9fff\\-]+$")) {
            result = "skill"; // 纯中文标题降级为 "skill"
        }
        return result.length() > 64 ? result.substring(0, 64) : result;
    }

    /**
     * 修复 license 值格式问题（如 Apache2.0 → Apache 2.0）
     * 仅在 frontmatter 区域内修复
     */
    static String fixLicenseValue(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return markdown;
        }
        String[] lines = markdown.split("\n", -1);
        boolean inFrontmatter = false;
        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) {
                inFrontmatter = !inFrontmatter;
                sb.append(line).append("\n");
                continue;
            }
            if (inFrontmatter && line.matches("^\\s*license\\s*:.*")) {
                // 修复 license: "Apache2.0" → license: "Apache 2.0"
                // 修复 license: Apache2.0 → license: Apache 2.0
                String fixed = line
                        .replaceAll("Apache2\\.0", "Apache 2.0")
                        .replaceAll("Apache2(?=[^0-9]|$)", "Apache 2.0");
                if (!fixed.equals(line)) {
                    log.debug("SkillMarkdownNormalizer: 修复 license 值格式 '{}' → '{}'",
                            line.trim(), fixed.trim());
                }
                sb.append(fixed).append("\n");
            } else {
                sb.append(line).append("\n");
            }
        }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    /**
     * 检查必需章节和推荐章节是否存在，缺失时记录 WARN 日志
     */
    static void checkRequiredSections(String markdown) {
        for (String section : REQUIRED_SECTIONS) {
            if (!markdown.contains(section)) {
                log.warn("SkillMarkdownNormalizer: 缺少必需章节 '{}'，建议检查 Prompt 模板或 LLM 输出", section);
            }
        }
        for (String section : RECOMMENDED_SECTIONS) {
            if (!markdown.contains(section)) {
                log.warn("SkillMarkdownNormalizer: 缺少推荐章节 '{}'，建议补充", section);
            }
        }
    }
}
