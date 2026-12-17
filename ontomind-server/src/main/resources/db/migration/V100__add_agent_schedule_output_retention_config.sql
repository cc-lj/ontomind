-- V100: 日程任务输出历史保留天数（本体智能体日程任务输出窗口的历史消息自动清理保留期）
-- 由 ChatSessionCleanupScheduler.cleanupScheduleOutputHistory 每天凌晨 3:40 逐条清理超期消息，
-- 只删 hermes_schedule 会话中 createdAt 早于保留期的消息，保留会话与日程本身（后续执行仍可追加）。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.schedule.output-retention-days', '30', '日程任务输出历史（hermes_schedule 会话消息）自动清理保留天数（默认 30）')
ON CONFLICT (config_key) DO NOTHING;
