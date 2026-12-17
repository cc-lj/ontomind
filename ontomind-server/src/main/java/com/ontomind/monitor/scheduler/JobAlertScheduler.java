package com.ontomind.monitor.scheduler;

import com.ontomind.monitor.service.JobAlertScanService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 作业类告警定时任务：每 5 分钟扫描一次本体构建 / 实例化流水线的失败任务，
 * 沉淀到 tm_job_alert 表（upsert + 手工恢复/删除 + 过期清理见 {@link JobAlertScanService}）。
 * 页面只查库，不再实时扫描。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JobAlertScheduler {

    private final JobAlertScanService scanService;
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Scheduled(fixedRate = 300_000, initialDelay = 90_000)
    public void scanAndPersist() {
        if (!running.compareAndSet(false, true)) {
            log.info("[作业告警] 上一轮扫描仍在执行，跳过本次");
            return;
        }
        try {
            scanService.scan();
        } catch (Exception e) {
            log.error("[作业告警] 扫描落库异常", e);
        } finally {
            running.set(false);
        }
    }
}
