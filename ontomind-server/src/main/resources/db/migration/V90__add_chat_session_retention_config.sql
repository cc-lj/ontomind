-- V90: 聊天会话历史自动清理保留天数（主动值守 / 交互式本体建模 / 本体智能体等所有 chat 类型共用）
-- 由 ChatSessionCleanupScheduler 每天凌晨 3:30 扫描删除 updated_at 早于保留期的会话及其消息。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('chat.session.retention-days', '30', '聊天会话历史（含主动值守/交互式本体建模/本体智能体）自动清理保留天数（默认 30）')
ON CONFLICT (config_key) DO NOTHING;
