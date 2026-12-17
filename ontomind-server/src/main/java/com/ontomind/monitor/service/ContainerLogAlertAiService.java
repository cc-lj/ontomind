package com.ontomind.monitor.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.modelconfig.model.ModelConfig;
import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.service.ModelConfigService;
import com.ontomind.monitor.model.ContainerLogAlert;
import com.ontomind.monitor.repository.ContainerLogAlertRepository;
import com.ontomind.sop.service.AgentLLMService;
import com.ontomind.systemconfig.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 容器日志告警 AI 分析：对扫描落库后尚未分析（ai_analyzed_at 为空）的 ERROR 告警，调用 agent 的 LLM，
 * 把原始日志行转成结构化「告警格式」（标题 / 摘要 / 建议）并回写。
 * <p>
 * LLM 调用耗时较长，因此本服务的分析逻辑放在事务外，逐条调 LLM 收集结果后，
 * 用 {@link TransactionTemplate} 开一个短事务批量回写，避免长时间占用数据库连接。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ContainerLogAlertAiService {

    /** 每轮最多分析多少条，防止单轮 LLM 调用过多、耗时过长 */
    private static final int MAX_ANALYZE_PER_ROUND = 10;
    /** 原始日志纳入 prompt 的最大字符数，防超大内容撑爆请求体（聚合后为多行，预算相应放大） */
    private static final int MESSAGE_MAX_CHARS = 3000;
    /** 原始日志纳入 prompt 的最大行数，先按行截断再按字符截断，防超大堆栈撑爆请求体 */
    private static final int MESSAGE_MAX_LINES = 30;

    private static final String PROMPT_TEMPLATE = "你是 OntoMind 平台智能运维助手。下面这些日志行是同一功能失效"
            + "产生的连续错误日志，请把它们整合为一条告警，只输出一个 JSON 对象，不要输出任何其它内容：\n"
            + "{\"title\":\"一句话告警标题\",\"summary\":\"告警描述与影响\",\"suggestion\":\"处理建议\"}\n"
            + "容器: %s\n镜像: %s\n日志内容（多行）: %s";

    private final ContainerLogAlertRepository repository;
    private final AgentLLMService agentLLMService;
    private final ModelConfigService modelConfigService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final SystemConfigService systemConfigService;

    /** 分析一轮尚未处理的 error 告警（由调度器在扫描落库后异步触发）。 */
    public void analyzeNewAlerts() {
        // 全局开关：关闭后不再主动调用大模型生成 AI 分析（省 token），只保留原始日志告警
        if (!systemConfigService.getBoolean(
                SystemConfigService.KEY_CONTAINER_ALERT_AI_ANALYSIS_ENABLED,
                SystemConfigService.DEFAULT_CONTAINER_ALERT_AI_ANALYSIS_ENABLED)) {
            return;
        }
        List<ContainerLogAlert> pending =
                repository.findByDeletedFalseAndAiAnalyzedAtIsNullAndLevelOrderByLastSeenAtDesc("error");
        if (pending == null || pending.isEmpty()) {
            return;
        }

        List<ContainerLogAlert> analyzed = new ArrayList<>();
        int limit = Math.min(MAX_ANALYZE_PER_ROUND, pending.size());
        for (int i = 0; i < limit; i++) {
            ContainerLogAlert alert = pending.get(i);
            try {
                Map<String, Object> parsed = analyzeOne(alert);
                if (parsed == null) {
                    continue;
                }
                alert.setAiTitle(str(parsed.get("title")));
                alert.setAiSummary(str(parsed.get("summary")));
                alert.setAiSuggestion(str(parsed.get("suggestion")));
                analyzed.add(alert);
            } catch (Exception e) {
                log.warn("[容器日志告警] AI 分析失败（容器 {}，下一轮重试）: {}", alert.getContainer(), e.getMessage());
            }
        }

        if (!analyzed.isEmpty()) {
            LocalDateTime at = LocalDateTime.now();
            transactionTemplate.executeWithoutResult(status ->
                    analyzed.forEach(a -> repository.applyAiAnalysis(
                            a.getId(), a.getAiTitle(), a.getAiSummary(), a.getAiSuggestion(), at)));
        }
        log.info("[容器日志告警] AI 分析：待分析 {} 条，本轮完成 {} 条", pending.size(), analyzed.size());
    }

    private Map<String, Object> analyzeOne(ContainerLogAlert alert) {
        String prompt = String.format(PROMPT_TEMPLATE,
                alert.getContainer(),
                truncate(alert.getImage(), 200),
                truncateLines(alert.getMessage(), MESSAGE_MAX_LINES, MESSAGE_MAX_CHARS));
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("query", prompt);
        String model = resolveModel();
        if (model != null) {
            request.put("model", model);
        }
        String answer = agentLLMService.callAgentChat(request);
        return extractJsonObject(answer);
    }

    /** 取默认激活 provider 的首个「非 embedding」模型，格式 providerId::modelId；取不到返回 null 让 agent 用默认模型。
     *  <p>必须排除 embedding 模型：其 apiUrl 指向 /v4/embeddings，若被当对话模型走 chat 会拼出
     *  /v4/embeddings/chat/completions 而 404，且 embedding 模型本就无法用于文本生成。 */
    private String resolveModel() {
        for (ModelProvider p : modelConfigService.findActiveProviders()) {
            if (p.getModels() == null) {
                continue;
            }
            for (ModelConfig m : p.getModels()) {
                if (!isEmbeddingModel(m)) {
                    return p.getId() + "::" + m.getModelId();
                }
            }
        }
        return null;
    }

    /** 判断模型是否为 embedding 能力：capabilities 含 embed，或名称/ID 含 embed 关键词（与 agent 侧识别口径一致）。 */
    private boolean isEmbeddingModel(ModelConfig m) {
        if (m == null) {
            return true;
        }
        if (m.getCapabilities() != null && m.getCapabilities().toLowerCase().contains("embed")) {
            return true;
        }
        String name = m.getName() == null ? "" : m.getName().toLowerCase();
        String modelId = m.getModelId() == null ? "" : m.getModelId().toLowerCase();
        return name.contains("embed") || modelId.contains("embed");
    }

    /** 从 LLM 输出中提取第一个 JSON 对象（容忍 ```json 围栏与前后缀文本）。 */
    private Map<String, Object> extractJsonObject(String text) {
        if (text == null) {
            return null;
        }
        String s = text.trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) {
            log.warn("[容器日志告警] AI 输出中未找到 JSON 对象: {}", truncate(text, 200));
            return null;
        }
        try {
            return objectMapper.readValue(s.substring(start, end + 1), new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("[容器日志告警] AI 输出 JSON 解析失败: {}", e.getMessage());
            return null;
        }
    }

    private static String str(Object o) {
        return o == null ? null : o.toString().trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** 多行日志截断：先按行数截断，再按字符数截断，保留头部关键错误行（聚合告警的 message 可能含大段堆栈）。 */
    private static String truncateLines(String s, int maxLines, int maxChars) {
        if (s == null) {
            return "";
        }
        String[] lines = s.split("\n", -1);
        String joined;
        if (lines.length > maxLines) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < maxLines; i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(lines[i]);
            }
            sb.append("\n…（共 ").append(lines.length).append(" 行，已截断）");
            joined = sb.toString();
        } else {
            joined = s;
        }
        return truncate(joined, maxChars);
    }
}
