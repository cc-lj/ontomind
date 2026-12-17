package com.ontomind.agentschedule.repository;

import com.ontomind.agentschedule.model.AgentScheduleTask;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface AgentScheduleTaskRepository extends JpaRepository<AgentScheduleTask, String> {

    List<AgentScheduleTask> findByUsernameOrderByCreatedAtDesc(String username);

    /** 同一用户下是否已存在同名任务（防连点/重复提交创建重复任务） */
    boolean existsByUsernameAndName(String username, String name);

    /** 同一用户下是否已存在同名任务且不是指定 id（更新改名时防撞名） */
    boolean existsByUsernameAndNameAndIdNot(String username, String name, String id);

    /** 服务端调度：查询已到执行时间且仍处于激活状态的任务 */
    List<AgentScheduleTask> findByStatusAndNextRunLessThanEqual(String status, LocalDateTime nextRun);

    /** 恢复卡在 running 的任务：查找运行状态超时（updatedAt 早于 cutoff）的任务 */
    List<AgentScheduleTask> findByStatusAndUpdatedAtBefore(String status, LocalDateTime updatedAt);

    /**
     * 原子认领（调度用）：仅当任务仍为 active 时置为 running。
     * 返回受影响行数（1=认领成功，0=已被其他实例认领或状态已变），跨实例并发安全。
     * 同步刷新 updatedAt（用应用侧 now，与 @LastModifiedDate 口径一致），
     * 避免刚认领的 running 任务被 recoverStaleRunningTasks 误判为陈旧。
     */
    @Modifying
    @Transactional
    @Query("UPDATE AgentScheduleTask t SET t.status = 'running', t.updatedAt = :now "
            + "WHERE t.id = :id AND t.status = 'active'")
    int claimActive(@Param("id") String id, @Param("now") LocalDateTime now);

    /**
     * 原子认领（立即执行用）：除 running 外任意状态（active/paused/completed）均可认领，
     * 供用户对暂停任务手动执行一次；running 中则拒绝，避免重复触发。
     */
    @Modifying
    @Transactional
    @Query("UPDATE AgentScheduleTask t SET t.status = 'running', t.updatedAt = :now "
            + "WHERE t.id = :id AND t.status <> 'running'")
    int claimNonRunning(@Param("id") String id, @Param("now") LocalDateTime now);
}
