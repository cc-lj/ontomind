-- V97: 本体智能体 / Dots 的 Hermes 单次对话执行超时（系统管理 → 系统配置 可后台调整）
-- 单位秒，默认 3600（60 分钟），分别覆盖：
--   同步 CLI subprocess 超时、流式输出总超时看门狗、进程池事件流读取超时、桥进程 chat 锁等待超时。
-- 运行时代理按 scope 桶读取（watch/modeling → agent.dots.*，其余 → agent.chat.*），60s 缓存 + 硬编码兜底。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.hermes-timeout-seconds', '3600', '本体智能体 Hermes 单次对话/技能执行超时（秒，默认 3600 = 60 分钟）'),
('agent.dots.hermes-timeout-seconds', '3600', 'Dots（主动值守+交互式建模）Hermes 单次对话执行超时（秒，默认 3600 = 60 分钟）')
ON CONFLICT (config_key) DO NOTHING;
