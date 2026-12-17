-- V115: 新增外部数据源（Doris/MySQL 经 MCP 暴露）明细查询的默认 LIMIT 行数（默认 10000）。
-- 供 agent 提示词注入「明细查询 ORDER BY + LIMIT {n}，总数用 COUNT」规范，防止百万行结果搬进 LLM 上下文。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.data-source-query-limit', '10000',
 '本体智能体查询外部数据源（Doris/MySQL 经 MCP 暴露）明细查询默认 LIMIT 行数'),
('agent.dots.data-source-query-limit', '10000',
 'Dots 查询外部数据源明细查询默认 LIMIT 行数')
ON CONFLICT (config_key) DO NOTHING;
