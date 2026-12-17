package com.ontomind.agentschedule.controller;

import com.ontomind.agentschedule.model.AgentScheduleTask;
import com.ontomind.agentschedule.service.AgentScheduleTaskExecutor;
import com.ontomind.agentschedule.service.AgentScheduleTaskService;
import com.ontomind.chat.model.ChatMessage;
import com.ontomind.chat.service.ChatSessionService;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.common.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/v1/agent-schedules")
@RequiredArgsConstructor
@Tag(name = "Agent定时任务管理", description = "本体智能体定时任务（日程）的持久化存储与执行")
public class AgentScheduleTaskController {

    private final AgentScheduleTaskService scheduleTaskService;
    private final AgentScheduleTaskExecutor executor;
    private final ChatSessionService chatSessionService;

    @GetMapping
    @Operation(summary = "列出定时任务", description = "获取指定用户的定时任务（内部直连可显式传 username）")
    public Result<List<Map<String, Object>>> listTasks(
            @RequestParam(required = false) String username) {
        List<AgentScheduleTask> tasks = scheduleTaskService.listTasks(resolveUsername(username));
        List<Map<String, Object>> result = tasks.stream()
                .map(this::toTaskMap)
                .collect(Collectors.toList());
        return Result.success(result);
    }

    @PostMapping
    @Operation(summary = "创建定时任务", description = "创建新的Agent定时任务")
    public Result<Map<String, Object>> createTask(@RequestParam(required = false) String username,
                                                  @RequestBody Map<String, Object> body) {
        AgentScheduleTask task = scheduleTaskService.createTask(resolveUsername(username), body);
        return Result.success(toTaskMap(task));
    }

    @PutMapping("/{id}")
    @Operation(summary = "更新定时任务", description = "更新指定定时任务的配置或状态（仅限当前用户名下）")
    public Result<Map<String, Object>> updateTask(@PathVariable String id,
                                                  @RequestParam(required = false) String username,
                                                  @RequestBody Map<String, Object> body) {
        AgentScheduleTask task = scheduleTaskService.updateTask(resolveUsername(username), id, body);
        return Result.success(toTaskMap(task));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "删除定时任务", description = "删除指定的定时任务（仅限当前用户名下）")
    public Result<Void> deleteTask(@PathVariable String id,
                                   @RequestParam(required = false) String username) {
        scheduleTaskService.deleteTask(resolveUsername(username), id);
        return Result.success();
    }

    @PostMapping("/{id}/run")
    @Operation(summary = "立即执行定时任务", description = "立即触发一次任务执行（结果异步推送至 webhook，仅限当前用户名下）")
    public Result<Void> runTask(@PathVariable String id,
                                @RequestParam(required = false) String username) {
        scheduleTaskService.ensureOwned(resolveUsername(username), id);
        executor.claimAndExecute(id, true);
        return Result.success();
    }

    @PostMapping("/{id}/pause")
    @Operation(summary = "停止定时任务", description = "将定时任务置为已暂停，不再按计划自动执行（仅限当前用户名下）")
    public Result<Map<String, Object>> pauseTask(@PathVariable String id,
                                                 @RequestParam(required = false) String username) {
        return Result.success(toTaskMap(scheduleTaskService.pauseTask(resolveUsername(username), id)));
    }

    @PostMapping("/{id}/resume")
    @Operation(summary = "启动定时任务", description = "将已暂停的定时任务重新激活，并按当前时间重算下次执行时间（仅限当前用户名下）")
    public Result<Map<String, Object>> resumeTask(@PathVariable String id,
                                                  @RequestParam(required = false) String username) {
        return Result.success(toTaskMap(scheduleTaskService.resumeTask(resolveUsername(username), id)));
    }

    @PostMapping("/batch-delete")
    @Operation(summary = "批量删除定时任务", description = "批量删除指定用户的定时任务（按用户名隔离），并级联清理关联输出会话")
    public Result<Void> batchDeleteTasks(@RequestParam(required = false) String username,
                                         @RequestBody Map<String, List<String>> body) {
        List<String> ids = body != null ? body.get("ids") : null;
        scheduleTaskService.deleteTasks(resolveUsername(username), ids);
        return Result.success();
    }

    @GetMapping("/{id}/messages")
    @Operation(summary = "获取任务输出会话消息", description = "获取定时任务专有输出窗口的执行对话（执行指令 + 执行结果），按时间升序")
    public Result<List<Map<String, Object>>> getTaskMessages(@PathVariable String id,
                                                             @RequestParam(required = false) String username) {
        AgentScheduleTask task = scheduleTaskService.getTask(id);
        // 归属校验：内部直连信任传入 username，真实登录用户强制用其自身身份，防止跨用户读取他人日程输出
        String caller = resolveUsername(username);
        if (caller == null || !caller.equals(task.getUsername())) {
            throw new NotFoundException("Agent调度任务", id);
        }
        String sessionId = task.getSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return Result.success(new ArrayList<>());
        }
        try {
            List<ChatMessage> messages = chatSessionService.getMessages(task.getUsername(), sessionId);
            List<Map<String, Object>> result = messages.stream()
                    .map(this::toMessageMap)
                    .collect(Collectors.toList());
            return Result.success(result);
        } catch (NotFoundException e) {
            // 输出会话可能已被过期清理删除（sessionId 悬挂），视为暂无输出
            log.warn("日程输出会话不存在或已清理: task={}, session={}", id, sessionId);
            return Result.success(new ArrayList<>());
        }
    }

    @DeleteMapping("/{id}/messages")
    @Operation(summary = "清空任务输出历史", description = "删除定时任务专有输出会话的全部消息（保留会话本身，后续执行仍可追加）")
    public Result<Void> clearTaskMessages(@PathVariable String id,
                                          @RequestParam(required = false) String username) {
        AgentScheduleTask task = scheduleTaskService.getTask(id);
        ensureOwned(task, username);
        String sessionId = task.getSessionId();
        if (sessionId != null && !sessionId.isBlank()) {
            chatSessionService.clearMessages(task.getUsername(), sessionId);
        }
        return Result.success();
    }

    @DeleteMapping("/{id}/messages/{messageId}")
    @Operation(summary = "删除单条任务输出消息", description = "删除定时任务输出窗口中的单条执行记录")
    public Result<Void> deleteTaskMessage(@PathVariable String id,
                                          @PathVariable String messageId,
                                          @RequestParam(required = false) String username) {
        AgentScheduleTask task = scheduleTaskService.getTask(id);
        ensureOwned(task, username);
        String sessionId = task.getSessionId();
        if (sessionId != null && !sessionId.isBlank()) {
            chatSessionService.deleteMessage(task.getUsername(), sessionId, messageId);
        }
        return Result.success();
    }

    @PostMapping("/{id}/messages/batch-delete")
    @Operation(summary = "批量删除任务输出消息", description = "删除定时任务输出窗口中选中的多条执行记录")
    public Result<Void> batchDeleteTaskMessages(@PathVariable String id,
                                                @RequestParam(required = false) String username,
                                                @RequestBody Map<String, List<String>> body) {
        AgentScheduleTask task = scheduleTaskService.getTask(id);
        ensureOwned(task, username);
        String sessionId = task.getSessionId();
        if (sessionId != null && !sessionId.isBlank()) {
            List<String> ids = body != null ? body.get("ids") : null;
            chatSessionService.deleteMessages(task.getUsername(), sessionId, ids);
        }
        return Result.success();
    }

    /** 归属校验：内部直连信任传入 username，真实登录用户强制用其自身身份，防止跨用户删除他人日程输出 */
    private void ensureOwned(AgentScheduleTask task, String username) {
        String caller = resolveUsername(username);
        if (caller == null || !caller.equals(task.getUsername())) {
            throw new NotFoundException("Agent调度任务", task.getId());
        }
    }

    /**
     * 解析有效 username：
     * - 内部直连（InternalServiceAuthFilter 注入 OPERATOR，principal 为 "internal-service"）→ 信任传入的 username；
     * - 真实登录用户（带 JWT）→ 强制使用其自身用户名，防止越权操作他人日程。
     */
    private String resolveUsername(String passedUsername) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && "internal-service".equals(auth.getName())) {
            return passedUsername == null ? "anonymous" : passedUsername;
        }
        return auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getPrincipal())
                ? auth.getName()
                : "anonymous";
    }

    private Map<String, Object> toTaskMap(AgentScheduleTask t) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", t.getId());
        map.put("username", t.getUsername());
        map.put("name", t.getName());
        map.put("executionCount", t.getExecutionCount());
        map.put("frequency", t.getFrequency());
        map.put("hourInterval", t.getHourInterval());
        map.put("weeklyDay", t.getWeeklyDay());
        map.put("monthlyDay", t.getMonthlyDay());
        map.put("executionTime", t.getExecutionTime());
        map.put("command", t.getCommand());
        map.put("model", t.getModel());
        map.put("ontologyNames", t.getOntologyNames());
        map.put("webhookUrl", t.getWebhookUrl());
        map.put("lastResult", t.getLastResult());
        map.put("sessionId", t.getSessionId());
        map.put("status", t.getStatus());
        map.put("runCount", t.getRunCount());
        map.put("nextRun", t.getNextRun() != null ? t.getNextRun().toString() : null);
        map.put("lastRun", t.getLastRun() != null ? t.getLastRun().toString() : null);
        map.put("createdAt", t.getCreatedAt() != null ? t.getCreatedAt().toString() : null);
        map.put("updatedAt", t.getUpdatedAt() != null ? t.getUpdatedAt().toString() : null);
        return map;
    }

    private Map<String, Object> toMessageMap(ChatMessage m) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", m.getId());
        map.put("role", m.getRole());
        map.put("content", m.getContent());
        map.put("createdAt", m.getCreatedAt() != null ? m.getCreatedAt().toString() : null);
        return map;
    }
}
