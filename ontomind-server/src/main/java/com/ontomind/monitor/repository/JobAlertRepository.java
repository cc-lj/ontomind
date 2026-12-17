package com.ontomind.monitor.repository;

import com.ontomind.monitor.model.JobAlert;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 作业类告警数据访问层
 */
@Repository
public interface JobAlertRepository extends JpaRepository<JobAlert, String> {

    /** 按分类 + 源任务 id 查重（同一任务只保留一条，重复出现时刷新 last_seen_at） */
    Optional<JobAlert> findByCategoryAndSourceId(String category, String sourceId);

    /** 最新告警排前面（软删除的不展示） */
    List<JobAlert> findAllByDeletedFalseOrderByOccurredAtDesc();

    /** 手工恢复：把指定告警置为 resolved 并打上手工恢复标记，扫描器不再强制回 active */
    @Modifying
    @Query("UPDATE JobAlert j SET j.status = 'resolved', j.manuallyResolved = true WHERE j.id = :id")
    int manuallyResolveById(@Param("id") String id);

    /** 软删除：标记 deleted=true，扫描器跳过重建、列表/趋势不再展示 */
    @Modifying
    @Query("UPDATE JobAlert j SET j.deleted = true WHERE j.id = :id")
    int softDeleteById(@Param("id") String id);

    /** 清理超过保留期的历史告警（软删除的墓碑行保留，抑制源任务仍在失败时被重新创建） */
    @Modifying
    @Query("DELETE FROM JobAlert j WHERE j.deleted = false AND j.lastSeenAt < :cutoff")
    int deleteByLastSeenAtBefore(LocalDateTime cutoff);

    /** 每日告警数趋势：按首次失败日期分组计数（软删除不计），仅统计 from 之后 */
    @Query(value = "SELECT TO_CHAR(occurred_at, 'YYYY-MM-DD') AS d, COUNT(*) AS c "
            + "FROM tm_job_alert WHERE deleted = false AND occurred_at >= :from "
            + "GROUP BY d ORDER BY d", nativeQuery = true)
    List<Object[]> countByDaySince(@Param("from") LocalDateTime from);
}
