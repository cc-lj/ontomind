package com.ontomind.agentschedule.service.impl;

import com.ontomind.agentschedule.model.AgentScheduleTask;
import com.ontomind.agentschedule.repository.AgentScheduleTaskRepository;
import com.ontomind.agentschedule.service.AgentScheduleTaskService;
import com.ontomind.chat.service.ChatSessionService;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class AgentScheduleTaskServiceImpl implements AgentScheduleTaskService {

    private final AgentScheduleTaskRepository repository;
    private final ChatSessionService chatSessionService;

    @Override
    public List<AgentScheduleTask> listTasks(String username) {
        return repository.findByUsernameOrderByCreatedAtDesc(username);
    }

    @Override
    public AgentScheduleTask getTask(String id) {
        return repository.findById(id)
                .orElseThrow(() -> new NotFoundException("Agent调度任务", id));
    }

    @Override
    public void ensureOwned(String username, String id) {
        getOwnedTask(username, id);
    }

    /** 按 ID 读取任务并校验归属当前用户，越权/不存在统一按未找到处理，防止跨用户操作与存在性泄露 */
    private AgentScheduleTask getOwnedTask(String username, String id) {
        AgentScheduleTask task = repository.findById(id)
                .orElseThrow(() -> new NotFoundException("Agent调度任务", id));
        if (username == null || !username.equals(task.getUsername())) {
            throw new NotFoundException("Agent调度任务", id);
        }
        return task;
    }

    @Override
    public List<AgentScheduleTask> findDueTasks() {
        return repository.findByStatusAndNextRunLessThanEqual("active", LocalDateTime.now());
    }

    @Override
    @Transactional
    public AgentScheduleTask pauseTask(String username, String id) {
        AgentScheduleTask task = getOwnedTask(username, id);
        task.setStatus("paused");
        // 清空下次运行时间：避免「已暂停」任务仍显示过期的 next_run 造成误导
        task.setNextRun(null);
        AgentScheduleTask saved = repository.save(task);
        log.info("Agent调度任务已停止: {} ({})", saved.getName(), id);
        return saved;
    }

    @Override
    @Transactional
    public AgentScheduleTask resumeTask(String username, String id) {
        AgentScheduleTask task = getOwnedTask(username, id);
        task.setStatus("active");
        task.setNextRun(calculateNextRun(task));
        AgentScheduleTask saved = repository.save(task);
        log.info("Agent调度任务已启动: {} ({})", saved.getName(), id);
        return saved;
    }

    @Override
    @Transactional
    public int recoverStaleRunningTasks(LocalDateTime cutoff) {
        List<AgentScheduleTask> stale = repository.findByStatusAndUpdatedAtBefore("running", cutoff);
        if (stale.isEmpty()) {
            return 0;
        }
        for (AgentScheduleTask t : stale) {
            t.setStatus("active");
            t.setNextRun(calculateNextRun(t));
            repository.save(t);
        }
        log.info("恢复卡在运行中的日程任务 {} 个（cutoff={}）", stale.size(), cutoff);
        return stale.size();
    }

    @Override
    @Transactional
    public AgentScheduleTask createTask(String username, Map<String, Object> data) {
        AgentScheduleTask task = new AgentScheduleTask();
        task.setUsername(username);
        applyData(task, data);
        // 防连点/重复提交：同一用户下任务名唯一（DB 唯一约束兜底，这里先给友好报错）
        if (task.getName() != null && !task.getName().isBlank()
                && repository.existsByUsernameAndName(username, task.getName())) {
            throw new BusinessException(409, "同名定时任务「" + task.getName() + "」已存在，请勿重复创建");
        }
        if (task.getRunCount() == null) task.setRunCount(0);
        if (task.getStatus() == null) task.setStatus("active");
        // Calculate next run if not provided
        if (task.getNextRun() == null && task.getExecutionTime() != null) {
            task.setNextRun(calculateNextRun(task));
        }
        AgentScheduleTask saved = repository.save(task);
        log.info("Agent调度任务创建成功: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    @Transactional
    public AgentScheduleTask updateTask(String username, String id, Map<String, Object> data) {
        AgentScheduleTask existing = getOwnedTask(username, id);
        applyData(existing, data);
        // 改名时防撞名：同一用户下不允许与其他任务重名
        if (existing.getName() != null && !existing.getName().isBlank()
                && repository.existsByUsernameAndNameAndIdNot(existing.getUsername(), existing.getName(), id)) {
            throw new BusinessException(409, "同名定时任务「" + existing.getName() + "」已存在，请更换任务名称");
        }
        // Recalculate next run if schedule-related fields changed；
        // 已暂停任务不重算，保持 next_run 为空（重新「启动」时由 resumeTask 统一计算）
        if (!"paused".equals(existing.getStatus())
                && (data.containsKey("executionTime") || data.containsKey("frequency")
                || data.containsKey("hourInterval") || data.containsKey("weeklyDay")
                || data.containsKey("monthlyDay"))) {
            existing.setNextRun(calculateNextRun(existing));
        }
        AgentScheduleTask saved = repository.save(existing);
        log.info("Agent调度任务更新成功: {} ({})", saved.getName(), saved.getId());
        return saved;
    }

    @Override
    @Transactional
    public void deleteTask(String username, String id) {
        AgentScheduleTask existing = getOwnedTask(username, id);
        deleteOutputSession(existing);
        repository.delete(existing);
        log.info("Agent调度任务删除成功: {} ({})", existing.getName(), id);
    }

    @Override
    @Transactional
    public void deleteTasks(String username, List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        // 去重：防止同一 id 重复传入导致 findAllById 返回行数与传入数不一致的误判
        List<String> uniqueIds = ids.stream().distinct().collect(Collectors.toList());
        List<AgentScheduleTask> tasks = repository.findAllById(uniqueIds);
        // 归属校验口径与单删统一：传入 id 必须全部存在且属于当前用户，否则整体按未找到处理，
        // 既防止跨用户删除，也避免「部分成功、部分静默跳过」的歧义（前端据此提示的删除条数才是准确的）。
        if (tasks.size() != uniqueIds.size()) {
            throw new NotFoundException("部分日程任务不存在或已被删除");
        }
        for (AgentScheduleTask t : tasks) {
            if (username == null || !username.equals(t.getUsername())) {
                throw new NotFoundException("Agent调度任务", t.getId());
            }
        }
        for (AgentScheduleTask t : tasks) {
            deleteOutputSession(t);
        }
        repository.deleteAll(tasks);
        log.info("Agent调度任务批量删除成功: {} 个（用户 {}）", tasks.size(), username);
    }

    /** 级联删除任务关联的专有输出会话（会话不存在/已删则忽略，不阻断任务删除） */
    private void deleteOutputSession(AgentScheduleTask task) {
        if (task.getSessionId() == null || task.getSessionId().isBlank()) {
            return;
        }
        try {
            // 用「尽力删除」而非 deleteSession：会话可能已被清理调度器删除（sessionId 悬挂），
            // deleteSession 抛 NotFoundException 会毒化外层删除事务（rollback-only），
            // 即使这里 catch 也无法撤销，导致任务删除被静默回滚、任务继续运行。
            chatSessionService.deleteSessionIfPresent(task.getUsername(), task.getSessionId());
        } catch (Exception e) {
            log.warn("删除日程输出会话失败: task={}, session={}, error={}",
                    task.getId(), task.getSessionId(), e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private void applyData(AgentScheduleTask task, Map<String, Object> data) {
        if (data.containsKey("name")) {
            String name = (String) data.get("name");
            task.setName(name == null ? null : name.trim());
        }
        if (data.containsKey("executionCount")) task.setExecutionCount((String) data.get("executionCount"));
        if (data.containsKey("frequency")) task.setFrequency((String) data.get("frequency"));
        if (data.containsKey("hourInterval")) {
            Object val = data.get("hourInterval");
            task.setHourInterval(val instanceof Number ? ((Number) val).intValue() : null);
        }
        if (data.containsKey("weeklyDay")) {
            Object val = data.get("weeklyDay");
            task.setWeeklyDay(val instanceof Number ? ((Number) val).intValue() : null);
        }
        if (data.containsKey("monthlyDay")) {
            Object val = data.get("monthlyDay");
            task.setMonthlyDay(val instanceof Number ? ((Number) val).intValue() : null);
        }
        if (data.containsKey("executionTime")) task.setExecutionTime((String) data.get("executionTime"));
        if (data.containsKey("command")) task.setCommand((String) data.get("command"));
        if (data.containsKey("model")) task.setModel((String) data.get("model"));
        if (data.containsKey("ontologyNames")) task.setOntologyNames((String) data.get("ontologyNames"));
        if (data.containsKey("webhookUrl")) task.setWebhookUrl((String) data.get("webhookUrl"));
        if (data.containsKey("status")) task.setStatus((String) data.get("status"));
        if (data.containsKey("runCount")) {
            Object val = data.get("runCount");
            task.setRunCount(val instanceof Number ? ((Number) val).intValue() : 0);
        }
        if (data.containsKey("lastRun")) {
            Object val = data.get("lastRun");
            if (val instanceof String) {
                task.setLastRun(LocalDateTime.parse((String) val, DateTimeFormatter.ISO_DATE_TIME));
            }
        }
        if (data.containsKey("nextRun")) {
            Object val = data.get("nextRun");
            if (val instanceof String) {
                task.setNextRun(LocalDateTime.parse((String) val, DateTimeFormatter.ISO_DATE_TIME));
            }
        }
    }

    @Override
    public LocalDateTime calculateNextRun(AgentScheduleTask task) {
        LocalDateTime now = LocalDateTime.now();
        String timeStr = task.getExecutionTime() != null ? task.getExecutionTime() : "09:00";
        String[] parts = timeStr.split(":");
        int hour = Integer.parseInt(parts[0]);
        int minute = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        LocalTime time = LocalTime.of(hour, minute);

        LocalDateTime next = now.with(time);

        String freq = task.getFrequency();
        if (freq == null) {
            if (next.isBefore(now) || next.equals(now)) {
                next = next.plusDays(1);
            }
            return next;
        }

        switch (freq) {
            case "hourly":
                int interval = task.getHourInterval() != null ? task.getHourInterval() : 1;
                next = now.plusHours(interval);
                break;
            case "daily":
                if (next.isBefore(now) || next.equals(now)) {
                    next = next.plusDays(1);
                }
                break;
            case "weekly":
                int targetDay = task.getWeeklyDay() != null ? task.getWeeklyDay() : 1;
                int currentDay = now.getDayOfWeek().getValue() % 7; // Sunday=0..Saturday=6
                int daysUntil = (targetDay - currentDay + 7) % 7;
                if (daysUntil == 0) daysUntil = 7;
                next = now.plusDays(daysUntil).with(time);
                break;
            case "monthly":
                int targetDate = task.getMonthlyDay() != null ? task.getMonthlyDay() : 1;
                next = now.withDayOfMonth(Math.min(targetDate, now.toLocalDate().lengthOfMonth())).with(time);
                if (next.isBefore(now) || next.equals(now)) {
                    next = next.plusMonths(1);
                }
                break;
            default:
                if (next.isBefore(now) || next.equals(now)) {
                    next = next.plusDays(1);
                }
                break;
        }

        return next;
    }
}
