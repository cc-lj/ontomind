-- V114: 本体智能体 chat 与 Dots 的「只读工具结果缓存（tool memoization）」TTL 默认从 60s 上调到 300s，
-- 与 result-cache TTL（300s）对齐。只更新仍停留在旧默认值 60 的行，用户手工改过的值不受影响。
-- 第三方数据源（Doris/MySQL 经外部 MCP 暴露的 execute_query/doris_query 等）为批式写入、变化慢，
-- 60s 窗口过窄导致跨轮/跨问题复用同一 SQL 仍重复打 Doris；提到 300s 后相同 SQL 直接命中进程内缓存。
UPDATE tm_system_config SET config_value = '300'
WHERE config_key IN ('agent.chat.tool-memoization-ttl-seconds', 'agent.dots.tool-memoization-ttl-seconds')
  AND config_value = '60';
