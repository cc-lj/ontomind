-- V93: 本体智能体 chat 最大并发对话数（系统管理 → 系统配置 可后台调整）
-- max-concurrent-chats: 进程池最大 bridge 数 = 同时对话数上限（默认 10，超出排队等待）
-- 每个 bridge 是一个持久化 Hermes AIAgent 子进程，调大需评估宿主机内存与 LLM 并发。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.max-concurrent-chats', '10', '本体智能体 chat 最大同时对话数（进程池 bridge 上限，默认 10，超出排队等待；调大需评估宿主机内存与 LLM 并发）')
ON CONFLICT (config_key) DO NOTHING;
