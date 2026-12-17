-- V95: 放宽决策 task_id 列长度，与 V92 已放宽的 tool_name 对齐到 varchar(255)。
-- 背景：task_id 原与 tool_name 同为 varchar(64)，V92 只放宽了 tool_name 漏掉 task_id；
--       未来若 taskId 变长（复合任务标识 / 长会话 ID）会触发同款「value too long」写库被拒。
ALTER TABLE tm_decision ALTER COLUMN task_id TYPE VARCHAR(255);
