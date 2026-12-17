-- V82: 本体智能体 chat 分层记忆的 Redis 数据生命周期（系统管理 → 系统配置 可后台调整）
-- 单位均为「天」，写入 Redis 时按 ex=天数*86400 设置过期时间。
-- redis-history-ttl-days: 会话原始历史保留天数（默认 7）
-- redis-summary-ttl-days: 滚动摘要保留天数（默认 7，与原始历史同生命周期）
-- redis-facts-ttl-days:   萃取事实保留天数（默认 30）
-- redis-profile-ttl-days: 用户画像保留天数（默认 90）
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.memory.redis-history-ttl-days', '7', '本体智能体会话原始历史在 Redis 中的保留天数（默认 7）'),
('agent.chat.memory.redis-summary-ttl-days', '7', '本体智能体滚动摘要在 Redis 中的保留天数（默认 7）'),
('agent.chat.memory.redis-facts-ttl-days', '30', '本体智能体萃取事实在 Redis 中的保留天数（默认 30）'),
('agent.chat.memory.redis-profile-ttl-days', '90', '本体智能体用户画像在 Redis 中的保留天数（默认 90）')
ON CONFLICT (config_key) DO NOTHING;
