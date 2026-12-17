package com.ontomind.instantiation.bootstrap;

import com.ontomind.instantiation.service.InstantiationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/**
 * 启动自愈：收尾「服务重启时仍在执行」的流水线异步作业（Step3 生成 / Step5 加载）。
 *
 * <p>作业状态原本只存在内存（{@code step5JobStatus}），进程重启后内存态丢失，
 * {@code /pipeline/load/status}、{@code /pipeline/generate/status} 会一直返回 processing，
 * 前端永久转圈、定时调度器也要空等超时。现在作业启动时登记到 {@code tm_pipeline_async_job}，
 * 本 Runner 在启动时把仍为非终态的记录统一置 failed 并写明原因，同时把仍停在 LOADING 的任务置 FAILED。</p>
 *
 * <p>幂等：可重复启动；清理失败不阻断启动，下次启动重试。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrphanedPipelineJobCleanupRunner implements CommandLineRunner {

    private final InstantiationService instantiationService;

    @Override
    public void run(String... args) {
        try {
            int cleaned = instantiationService.cleanupOrphanedAsyncJobs();
            if (cleaned > 0) {
                log.warn("[孤儿作业清理] 启动时收尾 {} 个随服务重启中断的流水线作业", cleaned);
            }
        } catch (Exception e) {
            // 清理失败不阻断启动：下次启动重试（幂等）
            log.warn("[孤儿作业清理] 启动收尾失败，将在下次启动重试: {}", e.getMessage());
        }
    }
}
