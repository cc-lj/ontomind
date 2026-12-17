-- V123: 定时任务按 (username, name) 去重 + 唯一约束
-- 根因：前端连点「保存」无防抖、后端创建无幂等，导致同一用户下出现多条同名任务，
--       每天 09:00 一起触发，刷出重复执行记录（见审计日志「查询深圳天气」x N）。
-- 修法：先清理存量重复（保留每组最早一条，级联删除重复任务的输出会话），再加固唯一约束兜底。

-- 1) 删除重复任务各自的输出会话消息
DELETE FROM tm_chat_message
WHERE session_id IN (
    SELECT t.session_id
    FROM tm_agent_schedule_task t
    JOIN (
        SELECT id,
               ROW_NUMBER() OVER (PARTITION BY username, name ORDER BY created_at ASC, id ASC) AS rn
        FROM tm_agent_schedule_task
    ) d ON d.id = t.id
    WHERE d.rn > 1
      AND t.session_id IS NOT NULL
);

-- 2) 删除重复任务的输出会话
DELETE FROM tm_chat_session
WHERE id IN (
    SELECT t.session_id
    FROM tm_agent_schedule_task t
    JOIN (
        SELECT id,
               ROW_NUMBER() OVER (PARTITION BY username, name ORDER BY created_at ASC, id ASC) AS rn
        FROM tm_agent_schedule_task
    ) d ON d.id = t.id
    WHERE d.rn > 1
      AND t.session_id IS NOT NULL
);

-- 3) 删除重复任务行（每组保留最早一条）
DELETE FROM tm_agent_schedule_task
WHERE id IN (
    SELECT id
    FROM (
        SELECT id,
               ROW_NUMBER() OVER (PARTITION BY username, name ORDER BY created_at ASC, id ASC) AS rn
        FROM tm_agent_schedule_task
    ) d
    WHERE d.rn > 1
);

-- 4) 唯一约束兜底（应用层 exists 检查拦不住的并发重复提交由 DB 兜住）
CREATE UNIQUE INDEX IF NOT EXISTS uk_agent_schedule_task_user_name
    ON tm_agent_schedule_task (username, name);
