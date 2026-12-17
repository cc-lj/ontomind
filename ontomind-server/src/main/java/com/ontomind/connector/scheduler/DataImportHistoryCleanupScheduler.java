package com.ontomind.connector.scheduler;

import com.ontomind.connector.service.DataImportService;
import com.ontomind.systemconfig.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 数据加载记录自动清理：每天凌晨 3:50 删除创建时间早于保留期的已结束记录。
 *
 * <p>只清理 {@code tm_data_import_job} 历史行，<b>不会删除已导入的物理表</b>；
 * 保留天数由系统配置 {@code data.import.history-retention-days}（默认 30）控制。
 * 进行中（PENDING/PROCESSING）的任务不会被清理。</p>
 *
 * <p>注意：记录被清理后，该文件不再参与「同一文件重复导入同一张表」的校验。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DataImportHistoryCleanupScheduler {

    private final DataImportService dataImportService;
    private final SystemConfigService systemConfigService;
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Scheduled(cron = "0 50 3 * * ?")
    public void cleanupExpiredHistory() {
        if (!running.compareAndSet(false, true)) {
            log.info("[加载记录清理] 上一轮仍在执行，跳过本次");
            return;
        }
        try {
            int retentionDays = systemConfigService.getInt(
                    SystemConfigService.KEY_DATA_IMPORT_HISTORY_RETENTION_DAYS,
                    SystemConfigService.DEFAULT_DATA_IMPORT_HISTORY_RETENTION_DAYS);
            if (retentionDays < 1) {
                log.warn("[加载记录清理] 保留天数配置非法（{}），跳过本次清理", retentionDays);
                return;
            }
            LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
            int deleted = dataImportService.cleanupHistory(cutoff);
            log.info("[加载记录清理] 完成：删除 {} 条加载记录（保留期 {} 天，cutoff={}）",
                    deleted, retentionDays, cutoff);
        } catch (Exception e) {
            log.error("[加载记录清理] 清理任务异常", e);
        } finally {
            running.set(false);
        }
    }
}
