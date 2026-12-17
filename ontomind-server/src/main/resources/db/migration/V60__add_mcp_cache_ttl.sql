-- V60: MCP 只读工具结果短 TTL 缓存时长（后台可调）
-- 0 表示禁用缓存；默认 60 秒，避免智能体在同一任务内重复执行相同查询
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('mcp.cache.ttl-seconds', '60', 'MCP 只读工具（sparql_query 等）结果缓存时长（秒），0 表示禁用')
ON CONFLICT (config_key) DO NOTHING;
