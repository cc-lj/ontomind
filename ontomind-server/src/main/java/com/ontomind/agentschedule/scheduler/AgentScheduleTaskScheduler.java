package com.ontomind.agentschedule.scheduler;

import com.ontomind.agentschedule.model.AgentScheduleTask;
import com.ontomind.agentschedule.service.AgentScheduleTaskExecutor;
import com.ontomind.agentschedule.service.AgentScheduleTaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 日程服务端调度器：每 30 秒扫描一次已到执行时间（next_run <= now）且状态为 active 的任务，
 * 交给 {@link AgentScheduleTaskExecutor} 异步执行并推送结果。
 * 替代原先由前端浏览器 60s 轮询触发的执行方式，使日程在浏览器关闭后仍能运行。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentScheduleTaskScheduler {

    private final AgentScheduleTaskService service;
    private final AgentScheduleTaskExecutor executor;
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Scheduled(fixedRate = 30_000, initialDelay = 15_000)
    public void scanDueTasks() {
        if (!running.compareAndSet(false, true)) {
            log.info("[日程调度] 上一轮扫描仍在执行，跳过本次");
            return;
        }
        try {
            // 恢复卡在 running 的任务（进程重启/异常中断残留）：置回 active 并按当前时间重算下次执行
            int recovered = service.recoverStaleRunningTasks(LocalDateTime.now().minusMinutes(30));
            if (recovered > 0) {
                log.info("[日程调度] 恢复 {} 个卡在运行中的任务", recovered);
            }
            List<AgentScheduleTask> due = service.findDueTasks();
            if (due.isEmpty()) {
                return;
            }
            log.info("[日程调度] 发现 {} 个到期任务", due.size());
            for (AgentScheduleTask task : due) {
                executor.claimAndExecute(task.getId(), false);
            }
        } catch (Exception e) {
            log.error("[日程调度] 扫描到期任务异常", e);
        } finally {
            running.set(false);
        }
    }
}
