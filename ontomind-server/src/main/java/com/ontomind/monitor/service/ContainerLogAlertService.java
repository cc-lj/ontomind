package com.ontomind.monitor.service;

import com.ontomind.monitor.model.ContainerLogAlert;
import com.ontomind.monitor.repository.ContainerLogAlertRepository;
import com.ontomind.systemconfig.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 容器日志告警落库：把扫描结果 upsert 到 tm_container_log_alert，并执行「告警消解」与「过期清理」。
 * 作为独立 bean 承载 {@code @Transactional}，保证 {@code @Modifying} 批量 UPDATE/DELETE 在事务内执行。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ContainerLogAlertService {

    /** 告警消解阈值：active 告警超过该时长未再出现即视为已消除（默认 10 分钟 = 2 轮扫描） */
    private static final int RESOLVE_AFTER_MINUTES = 10;

    private final ContainerLogAlertRepository repository;
    private final SystemConfigService systemConfigService;

    @Transactional
    public void processScan(ContainerLogScanService.ScanResult scanResult) {
        LocalDateTime now = LocalDateTime.now();
        int created = 0;
        int refreshed = 0;
        for (ContainerLogAlert alert : scanResult.getAlerts()) {
            Optional<ContainerLogAlert> existing =
                    repository.findByContainerAndMessageHash(alert.getContainer(), alert.getMessageHash());
            if (existing.isPresent()) {
                ContainerLogAlert e = existing.get();
                // 软删除的告警不再复活：唯一索引仍占用该键，扫描器跳过重建
                if (e.isDeleted()) {
                    continue;
                }
                e.setLastSeenAt(now);
                e.setImage(alert.getImage());
                e.setLevel(alert.getLevel());
                e.setReason(alert.getReason());
                // 之前已消解的告警若再次出现，重新激活；但手工恢复的不强制回 active
                if (!e.isManuallyResolved()) {
                    e.setStatus("active");
                }
                repository.save(e);
                refreshed++;
            } else {
                repository.save(alert);
                created++;
            }
        }

        // 告警消解：连续多轮未再出现的 active 告警置为 resolved（错误已消除）
        int resolved = repository.resolveStaleActive(now.minusMinutes(RESOLVE_AFTER_MINUTES));

        // 恢复消解：容器本窗口已恢复正常（有 INFO/WARNING 且无 error），立即把其 active 告警置为 resolved
        int recovered = 0;
        if (!scanResult.getRecoveredContainers().isEmpty()) {
            recovered = repository.resolveActiveByContainers(scanResult.getRecoveredContainers());
        }

        // 过期清理：保留期由系统配置控制（默认 30 天，最多 1 个月）
        int retentionDays = systemConfigService.getInt(
                SystemConfigService.KEY_CONTAINER_ALERT_RETENTION_DAYS,
                SystemConfigService.DEFAULT_CONTAINER_ALERT_RETENTION_DAYS);
        int cleaned = repository.deleteByLastSeenAtBefore(now.minusDays(retentionDays));

        // 清理历史遗留的非 error 告警（warning/info 已不再监控），确保「只围绕 error」彻底生效
        int purged = repository.deleteNonError();

        // 清理非平台自有容器的历史告警（k8s_* / doris-* 等外部容器不纳入监控，存量记录一并移除）
        int externalPurged = repository.deleteNonOntomind();

        log.info("[容器日志告警] 扫描完成：新增 {} 条，刷新 {} 条，消解 {} 条，恢复消解 {} 条，清理过期 {} 条，清理非 error {} 条，清理外部容器 {} 条（保留 {} 天）",
                created, refreshed, resolved, recovered, cleaned, purged, externalPurged, retentionDays);
    }
}
