-- 凭据列加密存储改造：将模型 API Key、本体 API 服务 auth_token 两列加宽为 TEXT，
-- 以容纳 AES-256-GCM 密文（IV + 密文 + 认证标签经 Base64 编码后带 enc:v1: 前缀）。
-- 数据源 config_json / 知识库 config_json / 外部 MCP headers_json 本身已是 TEXT，无需改列。

ALTER TABLE tm_model_provider ALTER COLUMN api_key TYPE TEXT;
ALTER TABLE tm_api_service_config ALTER COLUMN auth_token TYPE TEXT;
