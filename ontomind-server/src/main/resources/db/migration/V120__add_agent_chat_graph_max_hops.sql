-- V120: 本体智能体查询本体实例库时图谱多跳关联扩展的最大跳数（系统管理 → 系统配置 可后台调整）
-- 默认 5 跳，最大可到 10 跳（后端 validateBounds 钳制 1~10）。运行时代理读
-- /system-configs/agent/chat/memory 的 graphMaxHops 字段，60s 缓存 + 硬编码兜底 5。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.graph-max-hops', '5', '本体智能体查询本体实例库时图谱多跳关联扩展的最大跳数（默认 5，最大 10）')
ON CONFLICT (config_key) DO NOTHING;
