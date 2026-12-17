-- V73: API Token 增加 scope 列，支持 notebook chat/git 独立 Token 类型
-- scope: AGENT = 本体智能体对外服务, NOTEBOOK = notebook chat/git 对外服务
-- 存量行自动回填 'AGENT'（本体智能体），不影响既有 ontoagent_ Token

ALTER TABLE tm_agent_api_token ADD COLUMN scope VARCHAR(20) NOT NULL DEFAULT 'AGENT';

CREATE INDEX idx_agent_api_token_scope_key_hash ON tm_agent_api_token(scope, key_hash);

COMMENT ON COLUMN tm_agent_api_token.scope IS 'Token 作用域：AGENT=本体智能体，NOTEBOOK=notebook chat/git';
