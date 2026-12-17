-- 添加加密存储的原始 Key（允许管理员后续复制）
-- key_hash 仍用于校验查找，encrypted_key 用于恢复展示
ALTER TABLE tm_mcp_api_key ADD COLUMN encrypted_key TEXT NULL;

COMMENT ON COLUMN tm_mcp_api_key.encrypted_key IS 'AES-128-CBC 加密的原始 Key（Base64），用于管理员恢复复制';
