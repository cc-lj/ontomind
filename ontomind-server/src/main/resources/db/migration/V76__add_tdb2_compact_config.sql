-- V76: TDB2 定时压缩整理（compact）开关与执行时间（系统管理 → 系统配置 可后台调整）
-- compact 本质离线（需独占存储），默认关闭 + 默认凌晨 3 点低峰执行，压缩期间 TDB2 请求短暂排队
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('tdb2.compact.enabled', 'false', 'TDB2 定时压缩整理开关（开启后按 schedule-time 每天自动压缩回收死三元组，压缩期间 TDB2 请求短暂排队）'),
('tdb2.compact.schedule-time', '03:00', 'TDB2 定时压缩整理执行时间（HH:mm 24小时制，默认凌晨 3 点）')
ON CONFLICT (config_key) DO NOTHING;
