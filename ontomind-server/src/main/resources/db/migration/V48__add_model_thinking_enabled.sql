-- V48: 模型配置表添加深度思考开关
-- 支持按模型粒度控制是否启用 reasoning/thinking 模式

ALTER TABLE tm_model_config
    ADD COLUMN IF NOT EXISTS thinking_enabled BOOLEAN DEFAULT TRUE;

COMMENT ON COLUMN tm_model_config.thinking_enabled IS '是否启用深度思考模式(reasoning)，默认开启。关闭后节省token用于实际输出';
