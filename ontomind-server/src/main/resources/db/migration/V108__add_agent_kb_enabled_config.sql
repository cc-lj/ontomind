-- V108: 本体智能体系统 KB（ontomind-kb 内置 MCP 知识库技能）开关（系统管理 → 系统配置 可后台调整）
-- 默认 true=加载 KB（自动挂载 ontomind-kb + 注入 KB 规则）；false=不加载（外部 MCP 数据源 schema 上下文仍注入）。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.hermes.kb-enabled', 'true',
 '本体智能体是否加载系统 KB（ontomind-kb 内置知识库技能）；true=加载，false=不加载；默认 true')
ON CONFLICT (config_key) DO NOTHING;
