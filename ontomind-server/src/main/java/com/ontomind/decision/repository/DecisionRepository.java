package com.ontomind.decision.repository;

import com.ontomind.decision.model.Decision;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface DecisionRepository extends JpaRepository<Decision, String>, JpaSpecificationExecutor<Decision> {

    /** 相似决策检索：同类型 + 同实例库，按时间倒序取前 10 */
    List<Decision> findTop10ByTypeAndInstanceIdAndIdNotOrderByCreatedAtDesc(
            String type, String instanceId, String id);

    /** 未绑定实例库的相似决策候选：同类型、排除自身、按时间倒序取最近一批（内容匹配的候选池） */
    List<Decision> findTop500ByTypeAndIdNotOrderByCreatedAtDesc(String type, String id);

    /** 某实例库下的全部决策（按 instanceId，迁移/清理用） */
    List<Decision> findByInstanceId(String instanceId);

    /** 归档用：查询创建时间早于指定时间的决策（按时间升序取最早一批） */
    List<Decision> findByCreatedAtBefore(LocalDateTime createdAt, Pageable pageable);

    /** 某任务的完整步骤决策，按执行顺序（created_at 升序）还原 */
    List<Decision> findByTaskIdOrderByCreatedAtAsc(String taskId);

    /**
     * 批量统计各 taskId 下的步骤决策数（tool_name 非空）。
     * 返回列顺序：taskId, stepCount。
     */
    @Query(value = "SELECT d.task_id, COUNT(*) FROM tm_decision d " +
            "WHERE d.task_id IN :taskIds AND d.tool_name IS NOT NULL " +
            "GROUP BY d.task_id", nativeQuery = true)
    List<Object[]> countStepsByTaskIds(@Param("taskIds") List<String> taskIds);

    /**
     * 任务流程汇总：以根决策（tool_name 为空）为锚，聚合同名 task 的步骤数 / 起止时间。
     * 返回列顺序：taskId, rootId, type, instanceId, actorId, scenario, startedAt, endedAt, stepCount, model, provider。
     * step_count 仅统计步骤决策（tool_name 非空），不含根决策。
     */
    @Query(value = "SELECT r.task_id, r.id, r.type, r.instance_id, r.actor_id, r.scenario, " +
            "MIN(d.created_at) AS started_at, MAX(d.created_at) AS ended_at, " +
            "SUM(CASE WHEN d.tool_name IS NOT NULL THEN 1 ELSE 0 END) AS step_count, " +
            "r.model, r.provider " +
            "FROM tm_decision r " +
            "JOIN tm_decision d ON d.task_id = r.task_id " +
            "WHERE r.tool_name IS NULL " +
            "AND (:instanceId IS NULL OR r.instance_id = :instanceId) " +
            "AND (:actorId IS NULL OR r.actor_id = :actorId) " +
            "GROUP BY r.task_id, r.id, r.type, r.instance_id, r.actor_id, r.scenario, r.model, r.provider " +
            "ORDER BY MIN(d.created_at) DESC",
            nativeQuery = true)
    List<Object[]> listTaskSummaries(@Param("instanceId") String instanceId,
                                     @Param("actorId") String actorId);
}
