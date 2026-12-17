package com.ontomind.chat.scheduler;

import com.ontomind.chat.model.ChatSession;
import com.ontomind.chat.service.ChatSessionService;
import com.ontomind.systemconfig.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 聊天会话历史自动清理：每天凌晨 3:30 删除 updatedAt 早于保留期的会话及其消息。
 * 覆盖全部 chat 类型（主动值守 ontomind_dots_watch / 交互式本体建模 ontomind_dots /
 * 本体智能体 hermes 等），保留天数由系统配置 {@code chat.session.retention-days}（默认 30）控制。
 *
 * 另含日程任务输出历史的消息级清理（每天凌晨 3:40）：仅删除超期消息、保留会话与日程本身，
 * 保留天数由系统配置 {@code agent.schedule.output-retention-days}（默认 30）控制。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatSessionCleanupScheduler {

    private final ChatSessionService chatSessionService;
    private final SystemConfigService systemConfigService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean messageCleanupRunning = new AtomicBoolean(false);

    @Scheduled(cron = "0 30 3 * * ?")
    public void cleanupExpiredSessions() {
        if (!running.compareAndSet(false, true)) {
            log.info("[聊天会话清理] 上一轮仍在执行，跳过本次");
            return;
        }
        try {
            int retentionDays = systemConfigService.getInt(
                    SystemConfigService.KEY_CHAT_SESSION_RETENTION_DAYS,
                    SystemConfigService.DEFAULT_CHAT_SESSION_RETENTION_DAYS);
            LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
            int deleted = chatSessionService.cleanupExpiredSessions(cutoff);
            log.info("[聊天会话清理] 完成：删除 {} 个会话（保留期 {} 天，cutoff={}）", deleted, retentionDays, cutoff);
        } catch (Exception e) {
            log.error("[聊天会话清理] 清理任务异常", e);
        } finally {
            running.set(false);
        }
    }

    /** 日程任务输出历史清理：逐条删除超过保留期的 hermes_schedule 会话消息，保留会话与日程本身 */
    @Scheduled(cron = "0 40 3 * * ?")
    public void cleanupScheduleOutputHistory() {
        if (!messageCleanupRunning.compareAndSet(false, true)) {
            log.info("[日程输出历史清理] 上一轮仍在执行，跳过本次");
            return;
        }
        try {
            int retentionDays = systemConfigService.getInt(
                    SystemConfigService.KEY_AGENT_SCHEDULE_OUTPUT_RETENTION_DAYS,
                    SystemConfigService.DEFAULT_AGENT_SCHEDULE_OUTPUT_RETENTION_DAYS);
            LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
            int deleted = chatSessionService.cleanupExpiredMessages(ChatSession.ChatType.hermes_schedule, cutoff);
            log.info("[日程输出历史清理] 完成：删除 {} 条消息（保留期 {} 天，cutoff={}）", deleted, retentionDays, cutoff);
        } catch (Exception e) {
            log.error("[日程输出历史清理] 清理任务异常", e);
        } finally {
            messageCleanupRunning.set(false);
        }
    }
}
