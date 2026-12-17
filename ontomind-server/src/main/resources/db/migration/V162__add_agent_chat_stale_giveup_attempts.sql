-- V162: 本体智能体 Hermes 熔断前连续无响应次数（系统管理 → 系统配置 可后台调整）
-- 默认 1（Hermes 原始默认 5）。单次无响应判定约 180s（HERMES_STREAM_STALE_TIMEOUT），
-- 连续该次数无响应即熔断；1 = 约 180s 后熔断，5 = 约 15 分钟。范围 1~10。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.stale-giveup-attempts', '1', '本体智能体 Hermes 熔断前连续无响应次数（默认 1 = 约 180s 后熔断；原 Hermes 默认 5 = 约 15 分钟）')
ON CONFLICT (config_key) DO NOTHING;
