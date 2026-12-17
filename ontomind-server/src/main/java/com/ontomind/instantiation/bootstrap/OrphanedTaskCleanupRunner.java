package com.ontomind.instantiation.bootstrap;

import com.ontomind.instantiation.service.InstantiationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/**
 * 启动自愈：清理「加载完成但关联实例已失效」的孤儿流水线任务。
 * <p>失效包含两种：实例已被删除，或实例仍存在但归属租户与任务租户不一致（跨租户绑定，
 * 数据实际写进了任务租户的 TDB2，列表却显示绑定别家实例）。这些任务会残留
 * status=COMPLETED + resultInfo.instanceId 指向无效实例，导致聊天/数据浏览下拉出现
 * 「未命名实例」或误导性绑定。本 Runner 在每次启动时幂等扫描并回滚此类任务（置 ROLLED_BACK），
 * 同时作为删除实例时联动回滚之外的第二道兜底。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrphanedTaskCleanupRunner implements CommandLineRunner {

    private final InstantiationService instantiationService;

    @Override
    public void run(String... args) {
        try {
            int cleaned = instantiationService.cleanupOrphanedLoadedTasks();
            if (cleaned > 0) {
                log.info("[孤儿任务清理] 启动时回滚 {} 个实例已删除或跨租户绑定的加载任务", cleaned);
            }
        } catch (Exception e) {
            // 清理失败不阻断启动：下次启动重试（幂等）
            log.warn("[孤儿任务清理] 启动清理失败，将在下次启动重试: {}", e.getMessage());
        }
    }
}
