package com.ontomind.monitor.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.buildtask.model.BuildTask;
import com.ontomind.buildtask.repository.BuildTaskRepository;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.monitor.model.JobAlert;
import com.ontomind.monitor.repository.JobAlertRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 作业类告警落库：扫描本体构建 / 实例化流水线的失败任务，upsert 到 tm_job_alert。
 * 作为独立 bean 承载 {@code @Transactional}，保证 {@code @Modifying} 批量 UPDATE/DELETE 在事务内执行。
 * <p>
 * 与容器告警不同，作业失败不会「自动恢复」（一个失败任务会一直保持 FAILED，重跑会生成新任务），
 * 因此本表只做 upsert + 手工恢复/删除 + 过期清理，不做 stale 消解。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JobAlertScanService {

    /** 作业告警保留期（天），与容器告警默认保留期一致 */
    private static final int RETENTION_DAYS = 30;

    private static final String SUGGEST_BUILD = "请到「构建任务」页面查看失败原因，修正数据源或映射后重新发起构建。";
    private static final String SUGGEST_PIPELINE = "请到「实例化流水线」页面查看执行日志，修正映射或数据后重新执行。";

    private final JobAlertRepository jobRepository;
    private final BuildTaskRepository buildTaskRepository;
    private final InstantiationTaskRepository instantiationTaskRepository;
    private final ObjectMapper objectMapper;

    @Transactional
    public void scan() {
        LocalDateTime now = LocalDateTime.now();
        int created = 0;
        int refreshed = 0;
        int skipped = 0;

        for (BuildTask t : buildTaskRepository.findByStatus(BuildTask.TaskStatus.FAILED)) {
            switch (upsert(buildAlert(t), now)) {
                case CREATED -> created++;
                case REFRESHED -> refreshed++;
                default -> skipped++;
            }
        }
        for (InstantiationTask t : instantiationTaskRepository.findByStatus(InstantiationTask.TaskStatus.FAILED)) {
            switch (upsert(buildAlert(t), now)) {
                case CREATED -> created++;
                case REFRESHED -> refreshed++;
                default -> skipped++;
            }
        }
        for (InstantiationTask t : instantiationTaskRepository.findByStatus(InstantiationTask.TaskStatus.ROLLED_BACK)) {
            switch (upsert(buildAlert(t), now)) {
                case CREATED -> created++;
                case REFRESHED -> refreshed++;
                default -> skipped++;
            }
        }

        // 过期清理：非软删除的历史告警按保留期清理（软删除墓碑行保留，抑制源任务仍在失败时被重建）
        int cleaned = jobRepository.deleteByLastSeenAtBefore(now.minusDays(RETENTION_DAYS));

        log.info("[作业告警] 扫描完成：新增 {} 条，刷新 {} 条，跳过（软删除）{} 条，清理过期 {} 条（保留 {} 天）",
                created, refreshed, skipped, cleaned, RETENTION_DAYS);
    }

    private enum UpsertResult { CREATED, REFRESHED, SKIPPED }

    private UpsertResult upsert(JobAlert alert, LocalDateTime now) {
        Optional<JobAlert> existing = jobRepository.findByCategoryAndSourceId(alert.getCategory(), alert.getSourceId());
        if (existing.isPresent()) {
            JobAlert e = existing.get();
            // 软删除的告警不再复活：唯一索引仍占用该键，扫描器跳过重建
            if (e.isDeleted()) {
                return UpsertResult.SKIPPED;
            }
            e.setLastSeenAt(now);
            e.setName(alert.getName());
            e.setDescription(alert.getDescription());
            e.setLogDetail(alert.getLogDetail());
            e.setLink(alert.getLink());
            // 手工恢复的告警不强制回 active（用户已确认，不再重复告警）
            if (!e.isManuallyResolved()) {
                e.setStatus("active");
            }
            jobRepository.save(e);
            return UpsertResult.REFRESHED;
        }
        jobRepository.save(alert);
        return UpsertResult.CREATED;
    }

    private JobAlert buildAlert(InstantiationTask t) {
        LocalDateTime occurredAt = t.getUpdatedAt() != null ? t.getUpdatedAt()
                : (t.getCompletedAt() != null ? t.getCompletedAt() : t.getCreatedAt());
        return JobAlert.builder()
                .category("pipeline")
                .name(t.getName() != null && !t.getName().isBlank() ? t.getName() : t.getId())
                .description("实例化流水线任务执行失败")
                .logDetail(extractPipelineError(t))
                .suggestion(SUGGEST_PIPELINE)
                .status("active")
                .sourceId(t.getId())
                .link("/instantiation/pipeline")
                .occurredAt(occurredAt)
                .lastSeenAt(LocalDateTime.now())
                .build();
    }

    private JobAlert buildAlert(BuildTask t) {
        LocalDateTime occurredAt = t.getCompletedAt() != null ? t.getCompletedAt()
                : (t.getStartedAt() != null ? t.getStartedAt() : t.getCreatedAt());
        return JobAlert.builder()
                .category("build")
                .name(t.getName())
                .description("本体构建任务执行失败")
                .logDetail(extractBuildError(t))
                .suggestion(SUGGEST_BUILD)
                .status("active")
                .sourceId(t.getId())
                .link("/ontology")
                .occurredAt(occurredAt)
                .lastSeenAt(LocalDateTime.now())
                .build();
    }

    /** 从流水线执行日志中取最近一条带 errorMessage 的记录，作为日志详情 */
    private String extractPipelineError(InstantiationTask t) {
        if (t.getExecutionLogs() == null || t.getExecutionLogs().isBlank()) {
            return null;
        }
        try {
            List<Map<String, Object>> logs = objectMapper.readValue(
                    t.getExecutionLogs(), new TypeReference<List<Map<String, Object>>>() {});
            for (int i = logs.size() - 1; i >= 0; i--) {
                Object err = logs.get(i).get("errorMessage");
                if (err != null && !err.toString().isBlank()) {
                    return err.toString();
                }
            }
        } catch (Exception ignored) {
            // 解析失败则返回 null，前端兜底展示「流水线任务执行失败」
        }
        return null;
    }

    /** 从构建任务 progressJson 中取 message 字段，作为日志详情 */
    private String extractBuildError(BuildTask t) {
        if (t.getProgressJson() == null || t.getProgressJson().isBlank()) {
            return null;
        }
        try {
            Map<String, Object> p = objectMapper.readValue(
                    t.getProgressJson(), new TypeReference<Map<String, Object>>() {});
            Object msg = p.get("message");
            if (msg != null && !msg.toString().isBlank()) {
                return msg.toString();
            }
        } catch (Exception ignored) {
            // 解析失败则返回 null，前端兜底展示「构建任务执行失败」
        }
        return null;
    }
}
