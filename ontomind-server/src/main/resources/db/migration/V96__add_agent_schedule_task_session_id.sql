-- V96: 本体智能体定时任务（日程）关联专有输出会话
-- 每个定时任务对应一个 tm_chat_session（chat_type = hermes_schedule），
-- 每次执行把「执行指令 + 执行结果」以消息形式追加到该会话，前端在专有 chat 窗口查看。
-- session_id 为空表示尚未执行过（无输出会话），首次执行时由执行器懒创建。

ALTER TABLE tm_agent_schedule_task ADD COLUMN IF NOT EXISTS session_id VARCHAR(36);

CREATE INDEX IF NOT EXISTS idx_agent_schedule_task_session ON tm_agent_schedule_task(session_id);
