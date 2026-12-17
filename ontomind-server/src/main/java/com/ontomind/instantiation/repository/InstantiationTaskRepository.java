package com.ontomind.instantiation.repository;

import com.ontomind.instantiation.model.InstantiationTask;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface InstantiationTaskRepository extends JpaRepository<InstantiationTask, String> {

    List<InstantiationTask> findByTenantId(String tenantId);

    List<InstantiationTask> findByTenantIdOrderByCreatedAtDesc(String tenantId);

    // 分页版本（列表查询使用，减少数据传输量）
    Page<InstantiationTask> findByTenantIdOrderByCreatedAtDesc(String tenantId, Pageable pageable);
    Page<InstantiationTask> findAllByOrderByCreatedAtDesc(Pageable pageable);

    // 关键字搜索 + 分页
    Page<InstantiationTask> findByNameContainingIgnoreCaseOrderByCreatedAtDesc(String keyword, Pageable pageable);
    Page<InstantiationTask> findByTenantIdAndNameContainingIgnoreCaseOrderByCreatedAtDesc(String tenantId, String keyword, Pageable pageable);

    List<InstantiationTask> findByOntologyId(String ontologyId);

    List<InstantiationTask> findByTenantIdAndStatus(String tenantId, InstantiationTask.TaskStatus status);

    List<InstantiationTask> findByStatus(InstantiationTask.TaskStatus status);

    List<InstantiationTask> findByOntologyIdAndStatus(String ontologyId, InstantiationTask.TaskStatus status);

    List<InstantiationTask> findByOntologyIdAndStatusOrderByVersionDesc(String ontologyId, InstantiationTask.TaskStatus status);

    long countByOntologyIdAndStatus(String ontologyId, InstantiationTask.TaskStatus status);

    List<InstantiationTask> findByJenaModelName(String jenaModelName);

    List<InstantiationTask> findAllByOrderByCreatedAtDesc();

    /** 查询已启用调度且到期需要执行的任务 */
    List<InstantiationTask> findByScheduleEnabledTrueAndNextScheduledRunAtBefore(LocalDateTime now);

    @Query("SELECT COUNT(DISTINCT t.tenantId) FROM InstantiationTask t")
    long countDistinctTenantIds();

    /**
     * 找出「加载完成但关联实例已失效」的孤儿任务 id（启动自愈清理用，幂等）。
     * 失效包含两种：实例行不存在，或实例存在但归属租户与任务租户不一致（跨租户绑定，
     * 数据实际写进了任务租户的 TDB2，列表却显示绑定别家实例）。
     * result_info 由 Jackson 写入、恒为 JSON 对象，故用 ::jsonb 提取 instanceId 安全。
     */
    @Query(value = "SELECT t.id FROM tm_instantiation_task t " +
            "WHERE t.status = 'COMPLETED' " +
            "AND t.result_info IS NOT NULL AND t.result_info <> '' " +
            "AND (t.result_info::jsonb)->>'instanceId' IS NOT NULL " +
            "AND NOT EXISTS (SELECT 1 FROM tm_ontology_instance i " +
            "WHERE i.id = (t.result_info::jsonb)->>'instanceId' " +
            "AND i.tenant_id = t.tenant_id)",
            nativeQuery = true)
    List<String> findOrphanedTaskIds();

    /**
     * 找出 result_info.instanceId 指向指定实例的任务（含从未加载过、jena_model_name 为空的草稿任务）。
     * 实例删除联动回滚用：只按 jena_model_name 查会漏掉这些任务，留下悬空 instanceId。
     */
    @Query(value = "SELECT t.id FROM tm_instantiation_task t " +
            "WHERE t.result_info IS NOT NULL AND t.result_info <> '' " +
            "AND (t.result_info::jsonb)->>'instanceId' = :instanceId",
            nativeQuery = true)
    List<String> findIdsByResultInfoInstanceId(@Param("instanceId") String instanceId);

    /** 只更新过滤汇总列，避免自动修复等旁路整实体 save 覆盖并发修改。 */
    @Modifying
    @Transactional
    @Query("UPDATE InstantiationTask t SET t.mappingFilterReport = :report WHERE t.id = :id")
    int updateMappingFilterReport(@Param("id") String id, @Param("report") String report);

    /** DB 源 TTL 保存：只更新 TTL 内容与编辑时间，避免整实体 save 覆盖并发修改。 */
    @Modifying
    @Transactional
    @Query("UPDATE InstantiationTask t SET t.ttlBackup = :content, t.ttlEditedAt = :editedAt WHERE t.id = :id")
    int updateTtlBackupAndEditedAt(@Param("id") String id,
                                   @Param("content") String content,
                                   @Param("editedAt") LocalDateTime editedAt);

    /** 磁盘源 TTL 保存：只记录编辑时间。 */
    @Modifying
    @Transactional
    @Query("UPDATE InstantiationTask t SET t.ttlEditedAt = :editedAt WHERE t.id = :id")
    int updateTtlEditedAt(@Param("id") String id, @Param("editedAt") LocalDateTime editedAt);
}
