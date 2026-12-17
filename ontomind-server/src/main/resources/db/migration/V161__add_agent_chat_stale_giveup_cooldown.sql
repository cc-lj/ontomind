-- V161: 本体智能体 Hermes 熔断（stale-giveup）后的冷却重试秒数（系统管理 → 系统配置 可后台调整）
-- 默认 60（1 分钟）。供应商连续无响应触发熔断后，回收 bridge 并冷却该秒数；
-- 冷却期内新对话先提示等待，冷却结束后自动走全新进程真实重试。
-- 范围 5~3600（后端 validateBounds 钳制）。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.stale-giveup-cooldown-seconds', '60', '本体智能体 Hermes 熔断后冷却重试秒数（默认 60 = 1 分钟；熔断回收 bridge 后冷却该时长，冷却结束后新对话才真实重试）')
ON CONFLICT (config_key) DO NOTHING;
