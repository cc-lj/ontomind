package com.ontomind.instantiation.service;

import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 流水线定时调度服务
 * 每分钟检查到期任务，异步触发"生成 + 加载"完整流程
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PipelineSchedulerService {

    private final InstantiationTaskRepository taskRepository;
    private final InstantiationService instantiationService;
    private final PipelineExecutionLogService executionLogService;

    @Value("${fuseki.url:http://localhost:3030}")
    private String fusekiBaseUrl;

    /** 正在执行中的任务ID集合，避免并发重复执行 */
    private final ConcurrentHashMap<String, Boolean> runningTasks = new ConcurrentHashMap<>();

    /**
     * 立即执行指定任务的完整流水线（生成 + 加载），与定时调度使用相同的执行逻辑。
     * 在后台线程中异步执行，不阻塞 HTTP 请求。
     *
     * @return true 表示已触发执行，false 表示该任务正在执行中
     */
    public boolean triggerRunNow(String taskId) {
        if (runningTasks.containsKey(taskId)) {
            log.warn("[立即执行] 任务 {} 正在执行中，跳过重复触发", taskId);
            return false;
        }
        InstantiationTask task = taskRepository.findById(taskId).orElse(null);
        if (task == null) {
            log.error("[立即执行] 任务不存在: {}", taskId);
            throw new com.ontomind.common.exception.NotFoundException("流水线任务不存在: " + taskId);
        }
        runningTasks.put(taskId, true);
        new Thread(() -> executeScheduledTask(task), "runnow-" + taskId.substring(0, 8)).start();
        log.info("[立即执行] 已触发任务: {} ({})", taskId, task.getName());
        return true;
    }

    @Scheduled(cron = "0 * * * * ?")
    public void executeScheduledPipelineTasks() {
        LocalDateTime now = LocalDateTime.now();
        List<InstantiationTask> dueTasks;
        try {
            dueTasks = taskRepository.findByScheduleEnabledTrueAndNextScheduledRunAtBefore(now);
        } catch (Exception e) {
            log.error("查询到期调度任务失败: {}", e.getMessage());
            return;
        }

        if (dueTasks.isEmpty()) {
            return;
        }

        log.info("发现 {} 个到期调度任务，开始执行", dueTasks.size());
        for (InstantiationTask task : dueTasks) {
            if (runningTasks.containsKey(task.getId())) {
                log.info("任务 {} ({}) 正在执行中，跳过本次调度", task.getId(), task.getName());
                continue;
            }
            runningTasks.put(task.getId(), true);
            new Thread(() -> executeScheduledTask(task), "sched-" + task.getId().substring(0, 8)).start();
        }
    }

    private void executeScheduledTask(InstantiationTask task) {
        LocalDateTime startedAt = LocalDateTime.now();
        String logId = UUID.randomUUID().toString();
        String status = "FAILED";
        String errorMessage = null;
        long triplesCount = 0;
        String jobId = null;

        try {
            log.info("====== 开始执行定时调度任务: {} ({}) ======", task.getId(), task.getName());

            // Step 1: 触发生成
            log.info("[定时调度] 步骤1: 触发生成 - taskId={}", task.getId());
            Map<String, Object> generateResult;
            try {
                generateResult = instantiationService.triggerPipelineGenerate(
                        Map.of("taskId", task.getId(), "skipMerge", true));
            } catch (Exception e) {
                log.error("[定时调度] 触发生成失败: taskId={}, error={}", task.getId(), e.getMessage());
                errorMessage = "触发生成失败: " + e.getMessage();
                // 失败不推进 lastScheduledRunAt：该字段同时是增量抽取的 since 水位，
                // 推进会把「失败窗口」内新增的数据永久跳过；下次执行时间仍照常计算。
                updateScheduleTimes(task, false);
                return;
            }

            jobId = (String) generateResult.get("jobId");
            if (jobId == null) {
                log.error("[定时调度] 未获取到jobId: taskId={}", task.getId());
                errorMessage = "未获取到 Agent 返回的 jobId";
                updateScheduleTimes(task, false);
                return;
            }

            // Step 2: 轮询等待生成完成，获取增量/跳过状态
            log.info("[定时调度] 步骤2: 等待生成完成 - jobId={}", jobId);
            Map<String, Object> genStatus = waitForGenerateComplete(jobId, task.getId());

            if (genStatus == null) {
                log.error("[定时调度] 生成失败或超时，跳过加载步骤: taskId={}", task.getId());
                errorMessage = "实例生成失败或超时(30min)";
                updateScheduleTimes(task, false);
                return;
            }

            // 检查是否跳过（增量模式无数据变更）
            Boolean skipped = (Boolean) genStatus.get("skipped");
            if (Boolean.TRUE.equals(skipped)) {
                log.info("[定时调度] 增量检测无数据变更，跳过加载: taskId={}", task.getId());
                status = "SUCCESS";
                triplesCount = 0;
                updateScheduleTimes(task, true);
                return; // 执行日志与 runningTasks 清理统一由 finally 处理，避免重复记录
            }

            // Step 3: 加载到Jena。增量模式下强制使用追加模式避免覆盖已有实例
            boolean incremental = Boolean.TRUE.equals(genStatus.get("incremental"));
            boolean overwrite = task.getLoadMode() == InstantiationTask.LoadMode.OVERWRITE;
            if (incremental && overwrite) {
                log.info("[定时调度] 增量模式，强制切换为追加加载以保留现有实例: taskId={}", task.getId());
                overwrite = false;
            }
            log.info("[定时调度] 步骤3: 加载到Jena - taskId={}, overwrite={}, incremental={}",
                    task.getId(), overwrite, incremental);
            try {
                Map<String, Object> loadResult = instantiationService.loadToJena(Map.of(
                        "taskId", task.getId(),
                        "overwrite", overwrite,
                        "fusekiBaseUrl", fusekiBaseUrl
                ));
                // loadToJena 是异步的，立即返回 {jobId, status:"processing"}；直接读 status
                // 会把「仍在后台加载」误判成「加载失败，未知错误」。必须轮询其 jobId 拿到真实终态。
                String loadJobId = (String) loadResult.get("jobId");
                if (loadJobId == null) {
                    errorMessage = "未获取到加载 jobId";
                    log.error("[定时调度] 未获取到加载 jobId: taskId={}", task.getId());
                } else {
                    Map<String, Object> loadStatus = waitForLoadComplete(loadJobId, task.getId());
                    if (loadStatus == null) {
                        errorMessage = "实例加载失败或超时(60min)";
                        log.error("[定时调度] 加载失败或超时: taskId={}", task.getId());
                    } else if ("success".equals(loadStatus.get("status"))) {
                        Object tc = loadStatus.get("triplesCount");
                        triplesCount = tc instanceof Number ? ((Number) tc).longValue() : 0L;
                        status = "SUCCESS";
                        log.info("[定时调度] 加载完成: taskId={}, triples={}",
                                task.getId(), triplesCount);
                    } else {
                        errorMessage = (String) loadStatus.getOrDefault("error", "加载失败，未知错误");
                        log.error("[定时调度] 加载失败: taskId={}, error={}",
                                task.getId(), errorMessage);
                    }
                }
            } catch (Exception e) {
                errorMessage = "加载异常: " + e.getMessage();
                log.error("[定时调度] 加载异常: taskId={}, error={}", task.getId(), e.getMessage());
            }

            // Step 4: 更新调度时间（加载失败时不推进 lastScheduledRunAt，避免增量水位跳过失败窗口）
            updateScheduleTimes(task, "SUCCESS".equals(status));

            log.info("====== 定时调度任务完成: {} ({}) ======", task.getId(), task.getName());
        } catch (Exception e) {
            errorMessage = "执行异常: " + e.getMessage();
            log.error("[定时调度] 执行异常: taskId={}, error={}", task.getId(), e.getMessage());
            updateScheduleTimes(task, false);
        } finally {
            executionLogService.append(task.getId(), logId, startedAt, LocalDateTime.now(),
                    status, jobId, triplesCount, errorMessage);
            runningTasks.remove(task.getId());
        }
    }

    /**
     * 轮询等待生成任务完成，最长等待30分钟。
     * 返回包含 status/incremental/skipped 字段的 Map，失败或超时返回 null。
     */
    private Map<String, Object> waitForGenerateComplete(String jobId, String taskId) {
        long maxWaitMs = 30 * 60 * 1000L;
        long pollIntervalMs = 5000L;
        long startTime = System.currentTimeMillis();

        while (System.currentTimeMillis() - startTime < maxWaitMs) {
            try {
                Thread.sleep(pollIntervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }

            try {
                Map<String, Object> status = instantiationService.getPipelineGenerateStatus(jobId);
                String s = (String) status.get("status");
                if ("success".equals(s) || "skipped".equals(s)) {
                    log.info("[定时调度] 生成完成: jobId={}, status={}, incremental={}, skipped={}",
                            jobId, s, status.get("incremental"), status.get("skipped"));
                    return status;
                }
                if ("failed".equals(s) || "error".equals(s)) {
                    log.error("[定时调度] 生成失败: jobId={}, message={}", jobId, status.get("message"));
                    return null;
                }
                // 仍在处理中，继续轮询
                Object progress = status.get("progress");
                log.debug("[定时调度] 生成进行中: jobId={}, progress={}", jobId, progress);
            } catch (Exception e) {
                log.warn("[定时调度] 查询生成状态失败: jobId={}, error={}", jobId, e.getMessage());
            }
        }

        log.error("[定时调度] 生成超时(30min): jobId={}", jobId);
        return null;
    }

    /**
     * 轮询等待加载任务完成（loadToJena 异步，立即返回 jobId）。
     * 返回包含 status/triplesCount 字段的 Map，失败或超时返回 null。
     */
    private Map<String, Object> waitForLoadComplete(String jobId, String taskId) {
        long maxWaitMs = 60 * 60 * 1000L;
        long pollIntervalMs = 5000L;
        long startTime = System.currentTimeMillis();

        while (System.currentTimeMillis() - startTime < maxWaitMs) {
            try {
                Thread.sleep(pollIntervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }

            try {
                Map<String, Object> status = instantiationService.getPipelineGenerateStatus(jobId);
                String s = (String) status.get("status");
                if ("success".equals(s) || "failed".equals(s) || "skipped".equals(s)) {
                    log.info("[定时调度] 加载完成: jobId={}, status={}", jobId, s);
                    return status;
                }
            } catch (Exception e) {
                log.warn("[定时调度] 查询加载状态失败: jobId={}, error={}", jobId, e.getMessage());
            }
        }

        log.error("[定时调度] 加载超时(60min): jobId={}", jobId);
        return null;
    }

    /**
     * 计算并更新下次执行时间。即使本次执行失败，也计算下一次时间，不阻塞后续调度。
     *
     * @param advanceLastRun 是否推进 lastScheduledRunAt。该字段同时是增量抽取的 since 水位，
     *                       失败时不推进，否则「失败窗口」内新增的数据会被下次增量永久跳过。
     */
    private void updateScheduleTimes(InstantiationTask task, boolean advanceLastRun) {
        try {
            InstantiationTask fresh = taskRepository.findById(task.getId()).orElse(null);
            if (fresh == null) return;

            if (advanceLastRun) {
                fresh.setLastScheduledRunAt(LocalDateTime.now());
            } else {
                log.warn("[定时调度] 本次执行未成功，lastScheduledRunAt 保持 {} 供下次增量回补",
                        fresh.getLastScheduledRunAt());
            }

            if (fresh.getScheduleCron() != null && !fresh.getScheduleCron().isBlank()) {
                try {
                    CronExpression cron = CronExpression.parse(fresh.getScheduleCron());
                    LocalDateTime next = cron.next(LocalDateTime.now());
                    fresh.setNextScheduledRunAt(next);
                    log.info("[定时调度] 下一次执行时间: taskId={}, next={}", task.getId(), next);
                } catch (IllegalArgumentException e) {
                    log.warn("[定时调度] cron表达式无效, 禁用调度: taskId={}, cron={}",
                            task.getId(), fresh.getScheduleCron());
                    fresh.setScheduleEnabled(false);
                    fresh.setNextScheduledRunAt(null);
                }
            }

            taskRepository.save(fresh);
        } catch (Exception e) {
            log.error("[定时调度] 更新调度时间失败: taskId={}, error={}", task.getId(), e.getMessage());
        }
    }
}
