-- MCP API Key 管理表
-- 存储 SHA-256 哈希，不存明文
CREATE TABLE tm_mcp_api_key (
    id VARCHAR(36) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    key_hash VARCHAR(128) NOT NULL,
    key_prefix VARCHAR(20) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    last_used_at TIMESTAMP NULL,
    created_by VARCHAR(50) NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE tm_mcp_api_key IS 'MCP API Key 管理';
COMMENT ON COLUMN tm_mcp_api_key.name IS '名称标识（如 Claude Desktop）';
COMMENT ON COLUMN tm_mcp_api_key.key_hash IS 'SHA-256 哈希值';
COMMENT ON COLUMN tm_mcp_api_key.key_prefix IS 'Key 前缀（用于列表展示，不暴露完整 Key）';
COMMENT ON COLUMN tm_mcp_api_key.enabled IS '启用/停用';
COMMENT ON COLUMN tm_mcp_api_key.last_used_at IS '最近一次使用时间';
COMMENT ON COLUMN tm_mcp_api_key.created_by IS '创建人用户名';
