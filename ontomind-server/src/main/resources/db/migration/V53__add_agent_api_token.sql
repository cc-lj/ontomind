-- V53: 本体智能体对外服务 API Token 表
-- 每个账号自管理，存储 SHA-256 哈希（校验）+ AES 加密副本（复制展示），不存明文

CREATE TABLE tm_agent_api_token (
    id            VARCHAR(36)  NOT NULL,
    name          VARCHAR(100) NOT NULL,
    key_hash      VARCHAR(128) NOT NULL,
    key_prefix    VARCHAR(20)  NOT NULL,
    encrypted_key TEXT         NULL,
    enabled       BOOLEAN      NOT NULL DEFAULT TRUE,
    last_used_at  TIMESTAMP    NULL,
    username      VARCHAR(50)  NOT NULL,
    created_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_agent_api_token PRIMARY KEY (id)
);

CREATE INDEX idx_agent_api_token_username ON tm_agent_api_token(username);
CREATE INDEX idx_agent_api_token_key_hash ON tm_agent_api_token(key_hash);

COMMENT ON TABLE tm_agent_api_token IS '本体智能体对外服务 API Token 管理';
COMMENT ON COLUMN tm_agent_api_token.name IS '名称标识';
COMMENT ON COLUMN tm_agent_api_token.key_hash IS 'SHA-256 哈希值（用于校验查找）';
COMMENT ON COLUMN tm_agent_api_token.key_prefix IS 'Token 前缀（列表展示，不暴露完整 Token）';
COMMENT ON COLUMN tm_agent_api_token.encrypted_key IS 'AES-128-CBC 加密的原始 Token（Base64），用于本人复制';
COMMENT ON COLUMN tm_agent_api_token.enabled IS '启用/停用';
COMMENT ON COLUMN tm_agent_api_token.last_used_at IS '最近一次使用时间';
COMMENT ON COLUMN tm_agent_api_token.username IS '所属账号用户名';
