-- V130: 模型配置表添加「思考强度」控制
-- 按模型粒度控制 reasoning_effort（OpenAI 兼容参数），DeepSeek 支持 low/high/max，OpenAI o 系列支持 low/medium/high。
-- 值为 NULL 表示不指定（跟随模型默认，DeepSeek 默认为 high），仅当显式设置时才在请求体下发 reasoning_effort。

ALTER TABLE tm_model_config
    ADD COLUMN IF NOT EXISTS reasoning_effort VARCHAR(20);

COMMENT ON COLUMN tm_model_config.reasoning_effort IS '思考强度(reasoning_effort)，可选 low/medium/high/max；NULL=跟随模型默认';
