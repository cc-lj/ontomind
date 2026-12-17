-- V72: 本体智能体 chat 多轮对话记忆参数（系统管理 → 系统配置 可后台调整）
-- max-turns:       带入上下文的最近对话轮数（user+assistant 各算一轮，默认 4）
-- max-total-chars: 历史消息内容合计字符预算，超预算丢弃最老消息（默认 96000）
-- max-single-chars:单条助手回答超过该长度即截断，防止一条独占预算（默认 64000）
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.memory.max-turns', '4', '本体智能体多轮对话带入上下文的最近轮数（默认 4）'),
('agent.chat.memory.max-total-chars', '96000', '本体智能体多轮对话历史总字符预算（默认 96000）'),
('agent.chat.memory.max-single-chars', '64000', '本体智能体单条回答截断字符上限（默认 64000）')
ON CONFLICT (config_key) DO NOTHING;
