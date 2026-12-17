package com.ontomind.ontology.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 启动后在后台线程回填历史版本 TTL 到 MinIO（{@code 本体模型/<模型名>/<版本>.ttl}）。
 *
 * <p>独立线程执行，避免 MinIO 慢/不可用拖慢应用启动；回填幂等（同名对象覆盖），
 * 可通过 {@code ontology.ttl.minio-archive.backfill-on-startup=false} 关闭。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OntologyTtlArchiveBackfillRunner {

    private final OntologyTtlArchiveService ttlArchiveService;

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!ttlArchiveService.isEnabled() || !ttlArchiveService.isBackfillOnStartup()) {
            return;
        }
        Thread thread = new Thread(() -> {
            try {
                ttlArchiveService.backfill();
            } catch (Exception e) {
                log.warn("[TTL归档] 历史版本回填异常（不影响启动）", e);
            }
        }, "ontology-ttl-archive-backfill");
        thread.setDaemon(true);
        thread.start();
    }
}
