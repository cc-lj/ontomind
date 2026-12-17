-- V105: 外部 MCP 服务新增 schema 上下文加载策略 schema_load。
-- eager（默认）= agent 预探测域工具并注入子工具/schema 到提示词，省往返但吃上下文；
-- lazy = agent 只保留域工具名，实际用到时由 LLM 按需空对象 discover 子工具/schema，省上下文但多往返。
ALTER TABLE tm_mcp_server ADD COLUMN IF NOT EXISTS schema_load VARCHAR(16) NOT NULL DEFAULT 'eager';

COMMENT ON COLUMN tm_mcp_server.schema_load IS 'schema 上下文加载策略：eager=预注入子工具/schema；lazy=按需 discover';
