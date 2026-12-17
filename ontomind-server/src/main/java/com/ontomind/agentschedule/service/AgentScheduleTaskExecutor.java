package com.ontomind.agentschedule.service;

import com.ontomind.agentschedule.model.AgentScheduleTask;
import com.ontomind.agentschedule.repository.AgentScheduleTaskRepository;
import com.ontomind.chat.model.ChatSession;
import com.ontomind.chat.service.ChatSessionService;
import com.ontomind.iam.SessionTokenService;
import com.ontomind.modelconfig.model.ModelConfig;
import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.service.ModelConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * 日程任务服务端执行引擎。
 *
 * 负责：调用本体智能体非流式接口执行任务 → 回写执行结果/下次执行时间 → 结果主动推送到 webhook。
 * 独立于前端浏览器，浏览器关闭后日程仍按 next_run 由 {@link com.ontomind.agentschedule.scheduler.AgentScheduleTaskScheduler}
 * 触发执行，从而支撑「对外接口管理日程 + 结果推送外部调用方」。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentScheduleTaskExecutor {

    private final AgentScheduleTaskRepository repository;
    private final AgentScheduleTaskService service;
    private final ChatSessionService chatSessionService;
    private final ModelConfigService modelConfigService;
    private final SessionTokenService sessionTokenService;

    @Value("${agent.base-url:http://ontomind-agent:8000}")
    private String agentBaseUrl;

    /** 执行线程池：多个到期任务可并行执行，不阻塞调度扫描 */
    private final ExecutorService executor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "agent-schedule-exec");
        t.setDaemon(true);
        return t;
    });

    /** 智能体执行耗时可能较长（分钟级），读超时放宽到 5 分钟 */
    private final RestTemplate agentRestTemplate = buildRestTemplate(300_000);
    /** webhook 推送短超时（10s 连接 / 30s 读） */
    private final RestTemplate webhookRestTemplate = buildRestTemplate(30_000);

    /** 防重入：同一任务并发触发只执行一次 */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    private static RestTemplate buildRestTemplate(int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(readTimeoutMs);
        return new RestTemplate(factory);
    }

    /**
     * 认领并提交执行。
     *
     * @param force true 时允许触发非 active 状态的任务（立即执行），false 仅执行 active（调度）
     */
    public void claimAndExecute(String taskId, boolean force) {
        // 先读原状态：立即执行(force)需据此决定执行完是否重新激活（暂停任务执行完应保持暂停）
        AgentScheduleTask task = repository.findById(taskId).orElse(null);
        if (task == null) {
            return;
        }
        String priorStatus = task.getStatus();

        // 内存级快速去重：本实例内并发触发只认领一次（真正的跨实例互斥由 DB 原子认领保证）
        if (!inFlight.add(taskId)) {
            return;
        }
        int claimed;
        try {
            claimed = force
                    ? repository.claimNonRunning(taskId, LocalDateTime.now())
                    : repository.claimActive(taskId, LocalDateTime.now());
        } catch (Exception e) {
            inFlight.remove(taskId);
            log.error("[日程执行] 认领失败: task={}", taskId, e);
            return;
        }
        if (claimed == 0) {
            // 已被其他实例/调度认领，或状态不允许（例如调度扫描与暂停操作并发）
            inFlight.remove(taskId);
            return;
        }
        final String prior = priorStatus;
        executor.submit(() -> {
            try {
                run(taskId, prior);
            } finally {
                inFlight.remove(taskId);
            }
        });
    }

    private void run(String taskId, String priorStatus) {
        AgentScheduleTask task = repository.findById(taskId).orElse(null);
        if (task == null) {
            return;
        }
        log.info("[日程执行] 开始执行: {} ({})", task.getName(), taskId);

        // 历史任务可能未配置执行模型：执行前回退默认激活供应商的首个非 embedding 模型并回写，
        // 使后续执行（含「立即执行」）不再因缺失模型失败，也避免每轮都重新解析。
        if (task.getModel() == null || task.getModel().isBlank()) {
            String defaultModel = resolveDefaultModel();
            if (defaultModel != null) {
                task.setModel(defaultModel);
                log.info("[日程执行] 任务未配置执行模型，已回退默认模型: task={}, model={}", taskId, defaultModel);
            }
        }

        String reply = null;
        String error = null;
        boolean ok = false;
        try {
            reply = callAgent(task);
            ok = true;
        } catch (Exception e) {
            error = e.getMessage();
            log.error("[日程执行] 执行失败: task={}, error={}", taskId, error, e);
        }

        // 关键：执行期间用户可能已「停止」任务（状态被并发改成 paused、nextRun 清空）。
        // 不能再用执行前读到的旧实体整表 save（JPA merge 会用旧 status/nextRun 覆盖并发变更，
        // 导致「已暂停」任务被重新激活）。重新读取最新状态后只回写执行结果字段，尊重并发状态。
        AgentScheduleTask latest = repository.findById(taskId).orElse(null);
        if (latest == null) {
            return;
        }
        // 历史任务首次执行时执行前解析出的默认模型，回填到最新实体（执行前未单独落库）
        if ((latest.getModel() == null || latest.getModel().isBlank())
                && task.getModel() != null && !task.getModel().isBlank()) {
            latest.setModel(task.getModel());
        }

        LocalDateTime now = LocalDateTime.now();
        int newRunCount = (latest.getRunCount() == null ? 0 : latest.getRunCount()) + 1;
        latest.setLastRun(now);
        latest.setRunCount(newRunCount);
        latest.setLastResult(ok ? reply : ("ERROR: " + (error == null ? "unknown" : error)));
        // 保持暂停的两种情况：① 立即执行一个暂停任务（priorStatus=paused）② 执行期间被用户暂停（latest.status=paused）
        boolean keepPaused = "paused".equals(priorStatus) || "paused".equals(latest.getStatus());
        if ("single".equals(latest.getExecutionCount())) {
            latest.setStatus("completed");
            latest.setNextRun(null);
        } else if (keepPaused) {
            // 保持暂停，不重新激活，也不留过期的下次运行时间
            latest.setStatus("paused");
            latest.setNextRun(null);
        } else {
            latest.setStatus("active");
            latest.setNextRun(service.calculateNextRun(latest));
        }
        repository.save(latest);
        log.info("[日程执行] 执行完成: task={}, ok={}, runCount={}", taskId, ok, newRunCount);

        // 执行结果追加到专有输出会话（chat 窗口），失败不影响任务本身状态
        appendOutput(latest, ok, reply, error, newRunCount);

        if (latest.getWebhookUrl() != null && !latest.getWebhookUrl().isBlank()) {
            pushWebhook(latest, ok, reply, error, now);
        }
    }

    private String callAgent(AgentScheduleTask task) {
        if (task.getModel() == null || task.getModel().isBlank()) {
            throw new RuntimeException("任务未配置执行模型且平台无可用默认模型，请编辑日程指定模型");
        }
        String message = buildCommandMessage(task);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message);
        body.put("model", task.getModel());
        if (task.getOntologyNames() != null && !task.getOntologyNames().isBlank()) {
            List<String> names = Arrays.stream(task.getOntologyNames().split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
            if (!names.isEmpty()) {
                body.put("ontology_names", names);
            }
        }

        // 自主任务无终端用户：签发服务主体会话 token（svc:internal-service → role-org-admin），
        // 随头下发给 agent，供其 terminal/execute_code 直连 REST 时按服务主体读数据（而非匿名 403）。
        HttpHeaders headers = new HttpHeaders();
        headers.add("X-Ontomind-Session-Token", sessionTokenService.mint("svc:internal-service"));
        ResponseEntity<Map> resp = agentRestTemplate.postForEntity(
                agentBaseUrl + "/agent/hermes/chat", new HttpEntity<>(body, headers), Map.class);
        if (resp.getStatusCode().is2xxSuccessful() && resp.getBody() != null) {
            Object reply = resp.getBody().get("reply");
            return reply != null ? reply.toString() : "";
        }
        throw new RuntimeException("Agent returned " + resp.getStatusCode());
    }

    /** 取默认激活 provider 的首个「非 embedding」模型，格式 providerId::modelId；取不到返回 null。
     *  <p>必须排除 embedding 模型：其 apiUrl 指向 /v4/embeddings，若被当对话模型走 chat 会拼出
     *  /v4/embeddings/chat/completions 而 404，且 embedding 模型本就无法用于文本生成。 */
    private String resolveDefaultModel() {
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

    /** 判断模型是否为 embedding 能力：capabilities 含 embed，或名称/ID 含 embed 关键词（与模型管理/agent 侧识别口径一致）。 */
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

    /** 组装发给本体智能体的执行指令文本（执行与输出会话共用同一份） */
    private String buildCommandMessage(AgentScheduleTask task) {
        String command = task.getCommand();
        return (command != null && !command.isBlank())
                ? "【定时任务执行】" + task.getName() + "\n\n" + command
                : "【定时任务执行】" + task.getName() + "\n\n请执行该定时任务。";
    }

    /** 确保任务已关联专有输出会话；无则懒创建并回写 session_id。返回会话 ID。 */
    private String ensureScheduleSession(AgentScheduleTask task) {
        if (task.getSessionId() != null && !task.getSessionId().isBlank()) {
            return task.getSessionId();
        }
        try {
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("scheduleTaskId", task.getId());
            config.put("scheduleName", task.getName());
            ChatSession session = chatSessionService.createSession(
                    task.getUsername(), ChatSession.ChatType.hermes_schedule, task.getName(), toJson(config));
            task.setSessionId(session.getId());
            repository.save(task);
            log.info("[日程执行] 创建输出会话: task={}, session={}", task.getId(), session.getId());
            return session.getId();
        } catch (Exception e) {
            log.warn("[日程执行] 创建输出会话失败: task={}, error={}", task.getId(), e.getMessage());
            return null;
        }
    }

    /** 把本轮「执行指令 + 执行结果」追加到专有输出会话（按 clientId 幂等，重试不重复） */
    private void appendOutput(AgentScheduleTask task, boolean ok, String reply, String error, int runCount) {
        String sessionId = ensureScheduleSession(task);
        if (sessionId == null) {
            return;
        }
        try {
            String clientId = "schedule-" + task.getId() + "-" + runCount;
            Map<String, Object> userMsg = new LinkedHashMap<>();
            userMsg.put("role", "user");
            userMsg.put("content", buildCommandMessage(task));
            userMsg.put("metadata", Map.of("clientId", clientId + "-user"));

            Map<String, Object> assistantMsg = new LinkedHashMap<>();
            assistantMsg.put("role", "assistant");
            assistantMsg.put("content", ok ? (reply != null ? reply : "")
                    : ("ERROR: " + (error == null ? "unknown" : error)));
            assistantMsg.put("metadata", Map.of("clientId", clientId + "-assistant"));

            chatSessionService.appendMessages(task.getUsername(), sessionId,
                    List.of(userMsg, assistantMsg));
        } catch (Exception e) {
            log.warn("[日程执行] 追加输出会话失败: task={}, session={}, error={}",
                    task.getId(), sessionId, e.getMessage());
        }
    }

    private String toJson(Map<String, Object> map) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(map);
        } catch (Exception e) {
            return null;
        }
    }

    private void pushWebhook(AgentScheduleTask task, boolean ok, String reply, String error, LocalDateTime now) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("taskId", task.getId());
        payload.put("taskName", task.getName());
        payload.put("status", ok ? "success" : "failed");
        payload.put("executedAt", now.toString());
        payload.put("runCount", task.getRunCount());
        if (ok) {
            payload.put("reply", reply);
        } else {
            payload.put("error", error);
        }

        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                webhookRestTemplate.postForEntity(task.getWebhookUrl(), payload, String.class);
                log.info("[日程推送] webhook 推送成功: task={}, url={}", task.getId(), task.getWebhookUrl());
                return;
            } catch (Exception e) {
                log.warn("[日程推送] webhook 推送失败(第{}次): task={}, error={}", attempt, task.getId(), e.getMessage());
                if (attempt < 3) {
                    try {
                        Thread.sleep(attempt * 2000L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }
}
