-- V94: Dots（主动值守 watch + 交互式建模 modeling）独立配置参数（系统管理 → 系统配置 可后台调整）
-- 命名空间 agent.dots.*，默认值与本体智能体 agent.chat.* 完全一致，使 Dots 并发/记忆/画像可独立调节。
--   max-concurrent-chats: Dots 专用并发上限（在共享 Hermes 进程池之上再限一层，默认 10）
--   memory.*:            与 agent.chat.memory.* 逐项对齐的记忆规模 / 开关 / 各类 TTL / embedding 模型。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.dots.max-concurrent-chats', '10', 'Dots（主动值守+交互式建模）最大同时对话数，在共享进程池之上独立限流（默认 10）'),
('agent.dots.memory.max-turns', '5', 'Dots 多轮对话带入上下文的最近轮数（默认 5）'),
('agent.dots.memory.max-total-chars', '96000', 'Dots 多轮对话历史总字符预算（默认 96000）'),
('agent.dots.memory.max-single-chars', '64000', 'Dots 单条回答截断字符上限（默认 64000）'),
('agent.dots.memory.summary-enabled', 'true', 'Dots 滚动摘要开关（默认开）'),
('agent.dots.memory.summary-max-chars', '2000', 'Dots 滚动摘要文本上限（默认 2000）'),
('agent.dots.memory.facts-enabled', 'true', 'Dots 对话事实萃取开关（默认开）'),
('agent.dots.memory.profile-enabled', 'true', 'Dots 用户行为画像开关（默认开）'),
('agent.dots.memory.redis-history-ttl-days', '7', 'Dots 会话原始历史 Redis 保留天数（默认 7）'),
('agent.dots.memory.redis-summary-ttl-days', '7', 'Dots 滚动摘要 Redis 保留天数（默认 7）'),
('agent.dots.memory.redis-facts-ttl-days', '30', 'Dots 萃取事实 Redis 保留天数（默认 30）'),
('agent.dots.memory.redis-profile-ttl-days', '90', 'Dots 用户画像 Redis 保留天数（默认 90）'),
('agent.dots.memory.episodic-enabled', 'true', 'Dots 长期记忆（跨会话）开关（默认开）'),
('agent.dots.memory.episodic-top-k', '5', 'Dots 长期记忆向量检索召回条数（默认 5）'),
('agent.dots.memory.embedding-model', '', 'Dots 长期记忆 embedding 模型名（留空自动识别）'),
('agent.dots.memory.redis-episodic-ttl-days', '90', 'Dots 跨会话片段 Redis 保留天数（默认 90）')
ON CONFLICT (config_key) DO NOTHING;
