-- V113: MCP 只读工具结果缓存 TTL 默认从 60s 上调到 300s（5 分钟）。
-- 只更新仍停留在旧默认值 60 的行，用户手工改过的值不受影响。
-- 配合本体的 ID→模型名 / 模型名→租户解析缓存，减少「走 MCP 比直连多一层解析往返 + 重复查 TDB2」的开销。
UPDATE tm_system_config SET config_value = '300'
WHERE config_key = 'mcp.cache.ttl-seconds' AND config_value = '60';
