-- V83: 本体智能体 chat 长期记忆（episodic）+ embedding 配置（系统管理 → 系统配置 可后台调整）
-- episodic = 跨会话原始片段，向量检索召回后注入 prompt（不全量注入）。
--   episodic-enabled:        开关（默认 true）
--   episodic-top-k:          每轮召回的片段条数（默认 5，范围 1~50）
--   embedding-model:         embedding 模型名，复用模型供应商 OpenAI 兼容 /embeddings；留空则自动识别模型管理中带 embedding 能力标签或名称含 embed/embedding 的活跃模型
--   redis-episodic-ttl-days: 跨会话片段在 Redis 中的保留天数（默认 90）
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.memory.episodic-enabled', 'true', '本体智能体长期记忆（跨会话片段向量检索）开关（默认开启）'),
('agent.chat.memory.episodic-top-k', '5', '本体智能体长期记忆每轮向量检索召回的片段条数（默认 5，范围 1~50）'),
('agent.chat.memory.embedding-model', '', '本体智能体长期记忆的 embedding 模型名（复用模型供应商 OpenAI 兼容 /embeddings；留空则自动识别模型管理中带 embedding 能力标签或名称含 embed 的活跃模型）'),
('agent.chat.memory.redis-episodic-ttl-days', '90', '本体智能体跨会话片段在 Redis 中的保留天数（默认 90）')
ON CONFLICT (config_key) DO NOTHING;
