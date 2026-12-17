-- V54: 模型供应商认证方式
-- BEARER: Authorization: Bearer {apiKey}（默认）
-- RAW:    Authorization: {apiKey}（私有化部署模型常用，不带 Bearer 前缀）

ALTER TABLE tm_model_provider ADD COLUMN IF NOT EXISTS auth_scheme VARCHAR(20) DEFAULT 'BEARER';

COMMENT ON COLUMN tm_model_provider.auth_scheme IS '认证方式：BEARER / RAW';
