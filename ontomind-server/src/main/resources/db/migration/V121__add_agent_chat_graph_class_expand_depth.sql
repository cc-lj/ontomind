-- V121: 本体智能体确定查询范围时，从种子类沿对象属性关系链展开相关类的 BFS 深度（系统管理 → 系统配置 可后台调整）
-- 默认 5 层，最大可到 10 层（后端 validateBounds 钳制 1~10）。运行时代理读
-- /system-configs/agent/chat/memory 的 graphClassExpandDepth 字段，60s 缓存 + 硬编码兜底 5。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.graph-class-expand-depth', '5', '本体智能体从种子类沿对象属性链展开相关类的 BFS 深度（默认 5，最大 10）')
ON CONFLICT (config_key) DO NOTHING;
