package com.ontomind.monitor.repository;

import com.ontomind.monitor.model.ContainerLogAlert;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 容器日志告警数据访问层
 */
@Repository
public interface ContainerLogAlertRepository extends JpaRepository<ContainerLogAlert, String> {

    /** 按容器 + 内容哈希查重（同一条日志行只保留一条，重复出现时刷新 last_seen_at） */
    Optional<ContainerLogAlert> findByContainerAndMessageHash(String container, String messageHash);

    /** 最新告警排前面（软删除的不展示） */
    List<ContainerLogAlert> findAllByDeletedFalseOrderByLastSeenAtDesc();

    /** 指定状态的最新告警（配合 Pageable 限制条数，用于列表接口截断，避免 30 天保留期内告警全量拉取撑爆前端） */
    List<ContainerLogAlert> findByDeletedFalseAndStatusOrderByLastSeenAtDesc(String status, Pageable pageable);

    /** 指定状态的告警总数（软删除不计），用于列表截断后前端仍能展示准确的 active/resolved 统计数 */
    long countByDeletedFalseAndStatus(String status);

    /** 尚未 AI 分析的 error 告警，按最近出现时间倒序（供 AI 分析服务分批消费；软删除的不分析） */
    List<ContainerLogAlert> findByDeletedFalseAndAiAnalyzedAtIsNullAndLevelOrderByLastSeenAtDesc(String level);

    /** 仅回写 AI 分析结果（不触碰 status/last_seen_at 等扫描字段，避免与扫描线程竞争） */
    @Modifying
    @Query("UPDATE ContainerLogAlert c SET c.aiTitle = :title, c.aiSummary = :summary, "
            + "c.aiSuggestion = :suggestion, c.aiAnalyzedAt = :at WHERE c.id = :id")
    int applyAiAnalysis(@Param("id") String id, @Param("title") String title,
                        @Param("summary") String summary, @Param("suggestion") String suggestion,
                        @Param("at") LocalDateTime at);

    /** 清理超过保留期的告警（最后出现时间早于 cutoff） */
    @Modifying
    @Query("DELETE FROM ContainerLogAlert c WHERE c.lastSeenAt < :cutoff")
    int deleteByLastSeenAtBefore(LocalDateTime cutoff);

    /** 消解：把连续多轮未再出现的 active 告警置为 resolved（手工恢复 / 软删除的行不触碰） */
    @Modifying
    @Query("UPDATE ContainerLogAlert c SET c.status = 'resolved' WHERE c.status = 'active' "
            + "AND c.manuallyResolved = false AND c.deleted = false AND c.lastSeenAt < :cutoff")
    int resolveStaleActive(LocalDateTime cutoff);

    /** 恢复消解：把指定容器集合的 active 告警置为 resolved（容器本窗口已恢复正常运行；手工恢复 / 软删除的行不触碰） */
    @Modifying
    @Query("UPDATE ContainerLogAlert c SET c.status = 'resolved' WHERE c.status = 'active' "
            + "AND c.manuallyResolved = false AND c.deleted = false AND c.container IN :containers")
    int resolveActiveByContainers(@Param("containers") Collection<String> containers);

    /** 手工恢复：把指定告警置为 resolved 并打上手工恢复标记，扫描器不再强制回 active */
    @Modifying
    @Query("UPDATE ContainerLogAlert c SET c.status = 'resolved', c.manuallyResolved = true WHERE c.id = :id")
    int manuallyResolveById(@Param("id") String id);

    /** 软删除：标记 deleted=true，扫描器跳过重建、列表/趋势不再展示 */
    @Modifying
    @Query("UPDATE ContainerLogAlert c SET c.deleted = true WHERE c.id = :id")
    int softDeleteById(@Param("id") String id);

    /** 每日告警数趋势：按首次出现日期分组计数（软删除不计），仅统计 from 之后 */
    @Query(value = "SELECT TO_CHAR(first_seen_at, 'YYYY-MM-DD') AS d, COUNT(*) AS c "
            + "FROM tm_container_log_alert WHERE deleted = false AND first_seen_at >= :from "
            + "GROUP BY d ORDER BY d", nativeQuery = true)
    List<Object[]> countByDaySince(@Param("from") LocalDateTime from);

    /** 清理历史遗留的非 error 告警（warning 已不再监控，彻底围绕 error） */
    @Modifying
    @Query("DELETE FROM ContainerLogAlert c WHERE c.level <> 'error'")
    int deleteNonError();

    /** 清理非平台自有容器（非 ontomind- 前缀，如 k8s_* / doris-* 等外部容器）的历史告警，彻底不纳入监控 */
    @Modifying
    @Query("DELETE FROM ContainerLogAlert c WHERE LOWER(c.container) NOT LIKE 'ontomind-%'")
    int deleteNonOntomind();
}
