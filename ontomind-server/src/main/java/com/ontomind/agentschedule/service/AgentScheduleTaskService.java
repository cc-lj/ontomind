package com.ontomind.agentschedule.service;

import com.ontomind.agentschedule.model.AgentScheduleTask;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public interface AgentScheduleTaskService {

    List<AgentScheduleTask> listTasks(String username);

    AgentScheduleTask getTask(String id);

    AgentScheduleTask createTask(String username, Map<String, Object> data);

    AgentScheduleTask updateTask(String username, String id, Map<String, Object> data);

    void deleteTask(String username, String id);

    /** 批量删除指定用户名下的任务（按用户名隔离），并级联清理关联的输出会话 */
    void deleteTasks(String username, List<String> ids);

    /** 停止任务：置为 paused，不再按计划自动执行 */
    AgentScheduleTask pauseTask(String username, String id);

    /** 启动任务：置为 active 并按当前时间重算下次执行时间 */
    AgentScheduleTask resumeTask(String username, String id);

    /** 校验任务归属当前用户（越权/不存在统一按未找到处理），供「立即执行」等执行器外操作做归属校验 */
    void ensureOwned(String username, String id);

    /** 服务端调度：查询已到执行时间且处于激活状态的任务 */
    List<AgentScheduleTask> findDueTasks();

    /** 恢复卡在 running 状态超时的任务为 active 并重算下次执行时间，返回恢复数量 */
    int recoverStaleRunningTasks(LocalDateTime cutoff);

    /** 计算任务的下一次执行时间（供服务端调度与执行后回填） */
    LocalDateTime calculateNextRun(AgentScheduleTask task);
}
