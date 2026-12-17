package com.ontomind.decision.scheduler;

import com.ontomind.decision.service.DecisionService;
import com.ontomind.systemconfig.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 决策审计保留策略：默认热存储（PostgreSQL + TDB2）保留 1 个月，超出保留期的决策转存到 MinIO
 * 冷存储后从热存储移除。
 * <p>
 * 每天凌晨 3 点运行一次（与备份清理节奏一致）。配置项（管理员可在「决策审计设置」修改）：
 * <ul>
 *   <li>{@code decision.audit.retention-days}（默认 30）</li>
 *   <li>{@code decision.audit.archive-enabled}（默认 true）</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DecisionArchiveScheduler {

    private static final String KEY_RETENTION_DAYS = "decision.audit.retention-days";
    private static final String KEY_ARCHIVE_ENABLED = "decision.audit.archive-enabled";
    private static final int BATCH_SIZE = 500;

    private final DecisionService decisionService;
    private final SystemConfigService systemConfigService;
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Scheduled(cron = "0 0 3 * * ?")
    public int archiveExpiredDecisions() {
        // 防重叠：若上一轮尚未结束（多实例或调度器被改为并发），跳过本轮避免重复归档
        if (!running.compareAndSet(false, true)) {
            log.info("[Decision归档] 上一轮仍在执行，跳过本次");
            return 0;
        }
        try {
            boolean enabled = systemConfigService.getBoolean(KEY_ARCHIVE_ENABLED, true);
            if (!enabled) {
                log.info("[Decision归档] 已禁用 ({} = false)，跳过", KEY_ARCHIVE_ENABLED);
                return 0;
            }
            int retentionDays = systemConfigService.getInt(KEY_RETENTION_DAYS, 30);
            LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
            int archived = decisionService.archiveExpired(cutoff, BATCH_SIZE);
            log.info("[Decision归档] 完成：归档 {} 条（保留期 {} 天，cutoff={}）", archived, retentionDays, cutoff);
            return archived;
        } catch (Exception e) {
            log.error("[Decision归档] 归档任务异常", e);
            return 0;
        } finally {
            running.set(false);
        }
    }
}
