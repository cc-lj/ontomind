-- V89: 本体智能体定时任务（日程）支持服务端执行与结果主动推送
-- 现状：日程执行由前端浏览器 60s 轮询触发（浏览器关闭即失效），无法对外提供可靠接口或推送结果。
-- 本次新增：
--   model          服务端执行时使用的模型 key（格式 providerId::modelId）
--   ontology_names 服务端执行时绑定的本体实例 ID/名称（逗号分隔）
--   webhook_url    结果回调地址（执行成功后主动 POST 推送结果）
--   last_result    最近一次执行结果（成功为回复文本，失败为 "ERROR: ..."）

ALTER TABLE tm_agent_schedule_task ADD COLUMN IF NOT EXISTS model          VARCHAR(255);
ALTER TABLE tm_agent_schedule_task ADD COLUMN IF NOT EXISTS ontology_names TEXT;
ALTER TABLE tm_agent_schedule_task ADD COLUMN IF NOT EXISTS webhook_url    TEXT;
ALTER TABLE tm_agent_schedule_task ADD COLUMN IF NOT EXISTS last_result    TEXT;

CREATE INDEX IF NOT EXISTS idx_agent_schedule_task_due ON tm_agent_schedule_task(status, next_run);
