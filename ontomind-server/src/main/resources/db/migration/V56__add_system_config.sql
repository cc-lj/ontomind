-- 系统配置表（后台可编辑的 key-value 参数）
CREATE TABLE tm_system_config (
    config_key   VARCHAR(100) PRIMARY KEY,
    config_value TEXT,
    description  TEXT,
    updated_at   TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- MCP 工具查询参数默认值（可后台调整）
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('mcp.sparql.default-limit', '5000', 'sparql_query 默认返回行数（智能体未传 limit 时）'),
('mcp.sparql.max-limit', '100000', 'sparql_query 单次返回行数硬上限'),
('mcp.sparql.cell-truncate', '1000', 'sparql_query 单元格值截断长度（字符）'),
('mcp.individuals.max-limit', '1000', 'get_individuals 单次返回数量硬上限'),
('mcp.entity-profile.max-entities', '500', 'entity_full_profile 递归展开关联实体总量上限');
