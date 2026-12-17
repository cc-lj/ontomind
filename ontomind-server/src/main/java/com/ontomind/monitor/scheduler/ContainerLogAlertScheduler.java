package com.ontomind.monitor.scheduler;

import com.ontomind.monitor.service.ContainerLogAlertAiService;
import com.ontomind.monitor.service.ContainerLogAlertService;
import com.ontomind.monitor.service.ContainerLogScanService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 容器日志告警定时任务：每 5 分钟扫描一次 docker 容器日志，把 ERROR 关键行沉淀到
 * tm_container_log_alert 表（去重 + 告警消解 + 过期清理见 {@link ContainerLogAlertService}）。
 * 页面只查库，不再实时扫描，避免每次轮询都跑 docker logs 的低效。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "monitor.container-log.enabled", havingValue = "true", matchIfMissing = true)
public class ContainerLogAlertScheduler {

    private final ContainerLogScanService scanService;
    private final ContainerLogAlertService alertService;
    private final ContainerLogAlertAiService aiService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean aiRunning = new AtomicBoolean(false);
    /** AI 分析独立单线程执行器，不阻塞 5 分钟扫描主流程 */
    private final ExecutorService aiExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "container-alert-ai");
        t.setDaemon(true);
        return t;
    });

    @Scheduled(fixedRate = 300_000, initialDelay = 60_000)
    public void scanAndPersist() {
        if (!running.compareAndSet(false, true)) {
            log.info("[容器日志告警] 上一轮扫描仍在执行，跳过本次");
            return;
        }
        try {
            ContainerLogScanService.ScanResult scanned = scanService.scan();
            if (scanned == null) {
                // docker 不可用，跳过落库与消解，避免把读不到日志误判成告警已消除
                log.warn("[容器日志告警] 扫描失败，跳过本轮落库与消解");
                return;
            }
            alertService.processScan(scanned);
            triggerAiAnalysis();
        } catch (Exception e) {
            log.error("[容器日志告警] 扫描落库异常", e);
        } finally {
            running.set(false);
        }
    }

    /** 扫描落库后异步触发 AI 分析（独立线程，防重入），结果异步回写，不阻塞调度主流程。 */
    private void triggerAiAnalysis() {
        if (!aiRunning.compareAndSet(false, true)) {
            return;
        }
        aiExecutor.submit(() -> {
            try {
                aiService.analyzeNewAlerts();
            } catch (Exception e) {
                log.error("[容器日志告警] AI 分析异常", e);
            } finally {
                aiRunning.set(false);
            }
        });
    }
}
