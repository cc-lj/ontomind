package com.ontomind.ha.service;

import com.ontomind.ha.model.HaFailoverHistory;
import com.ontomind.ha.repository.HaFailoverHistoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 主备切换写路径（设计 §6.4.1）：手动切换请求 + 切换历史（落 PG 跨主备共享）。
 *
 * <p>触发链路：server 收 POST /api/v1/ha/failover → 写历史 REQUESTED → 写 k8s ConfigMap 信号 →
 * failover 控制器（有 k8s RBAC）poll 到后翻转主备 → 新主启动时 {@link #completeOnStartup()} 补 COMPLETED。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HaFailoverService {

    /** REQUESTED 超过此时长未完成 → 扫为 FAILED（控制器可能挂了） */
    private static final long REQUEST_TIMEOUT_MINUTES = 10;

    private final HaFailoverHistoryRepository historyRepository;
    private final K8sFailoverSignalClient signalClient;
    private final HaRoleReader roleReader;

    /**
     * 提交手动切换请求。返回确认信息（nonce / message / submittedAt）。
     *
     * @throws IllegalStateException 单机 compose 部署、或写信号失败时抛出
     */
    public Map<String, Object> trigger(String triggeredBy) {
        if (!signalClient.isInKubernetes()) {
            throw new IllegalStateException("单机 compose 部署无主备，无需切换；此操作仅 k8s 分布式部署可用");
        }

        String fromRole = roleReader.role();
        String nonce = UUID.randomUUID().toString();

        HaFailoverHistory history = HaFailoverHistory.builder()
                .triggerType(HaFailoverHistory.TRIGGER_MANUAL)
                .triggeredBy(triggeredBy)
                .fromRole(fromRole)
                .status(HaFailoverHistory.STATUS_REQUESTED)
                .requestNonce(nonce)
                .build();
        historyRepository.save(history);

        try {
            signalClient.writeFailoverRequest(nonce, triggeredBy);
        } catch (Exception e) {
            log.error("写切换信号失败，历史标 FAILED", e);
            history.setStatus(HaFailoverHistory.STATUS_FAILED);
            history.setCompletedAt(LocalDateTime.now());
            history.setMessage("信号写入失败: " + e.getMessage());
            historyRepository.save(history);
            throw new IllegalStateException("切换请求提交失败：" + e.getMessage(), e);
        }

        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("nonce", nonce);
        ack.put("message", "切换请求已提交，failover 控制器正在翻转主备");
        ack.put("submittedAt", LocalDateTime.now().toString());
        return ack;
    }

    /**
     * 新主启动时补记「切换完成」：本 pod 是 active 且角色相对最近一次请求已翻转（from_role ≠ 当前 role）
     * 才标记 COMPLETED；否则（本 pod 只是原 active 重启）跳过，避免把未发生的切换误记完成。
     * 更早的 REQUESTED 视为被后续切换覆盖 → FAILED。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void completeOnStartup() {
        if (!roleReader.isActive()) {
            return;  // 备机（scale=0 未运行）或 compose 单机不补记
        }
        try {
            List<HaFailoverHistory> requested =
                    historyRepository.findByStatusOrderByCreatedAtDesc(HaFailoverHistory.STATUS_REQUESTED);
            if (requested.isEmpty()) {
                return;  // 首次部署，无切换请求
            }

            String selfRole = roleReader.role();
            HaFailoverHistory latest = requested.get(0);
            if (selfRole.equals(latest.getFromRole())) {
                return;  // 仍是原 active 角色：切换尚未发生，本 pod 只是重启，不补记
            }

            LocalDateTime now = LocalDateTime.now();
            latest.setStatus(HaFailoverHistory.STATUS_COMPLETED);
            latest.setToRole(selfRole);
            latest.setCompletedAt(now);
            historyRepository.save(latest);

            for (int i = 1; i < requested.size(); i++) {
                HaFailoverHistory old = requested.get(i);
                old.setStatus(HaFailoverHistory.STATUS_FAILED);
                old.setCompletedAt(now);
                old.setMessage("被后续切换覆盖");
                historyRepository.save(old);
            }
            log.info("补记主备切换完成：{} → {}（{}）", latest.getFromRole(), selfRole, latest.getRequestNonce());
        } catch (Exception e) {
            log.warn("补记主备切换完成状态失败: {}", e.getMessage());
        }
    }

    /** 切换历史（最近 N 次，按时间倒序）。返回前先把超时未完成的 REQUESTED 扫成 FAILED。 */
    public List<HaFailoverHistory> history(int limit) {
        sweepStale();
        int n = Math.max(1, Math.min(limit, 100));
        return historyRepository.findAllByOrderByCreatedAtDesc(PageRequest.of(0, n)).getContent();
    }

    /** 把超时仍未完成的 REQUESTED 标 FAILED（控制器异常 / 信号丢失时兜底，避免列表永远悬挂）。 */
    private void sweepStale() {
        List<HaFailoverHistory> stale = historyRepository.findByStatusAndCreatedAtBefore(
                HaFailoverHistory.STATUS_REQUESTED,
                LocalDateTime.now().minusMinutes(REQUEST_TIMEOUT_MINUTES)
        );
        for (HaFailoverHistory h : stale) {
            h.setStatus(HaFailoverHistory.STATUS_FAILED);
            h.setCompletedAt(LocalDateTime.now());
            h.setMessage("切换超时未完成");
            historyRepository.save(h);
        }
    }
}
