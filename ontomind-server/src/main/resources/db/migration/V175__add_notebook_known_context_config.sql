-- V175: Notebook AI 对话会话级「已获取结构」缓存配置
-- 背景：目录工具结果不会写入聊天历史，跨轮追问时模型看不到之前查到的 schema/关系，
-- 会重复调用 catalog_get_table_schema / catalog_get_table_relationships。
-- 这里把成功获取过的完整结构压缩缓存，下一轮注入系统提示。
-- 系统管理 → 系统配置 → Notebook AI 对话 可后台调整（60s TTL 内生效）。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('notebook.chat.known-context-enabled', 'true', 'Notebook AI 是否启用会话级「已获取结构」缓存：把成功获取的 schema/关系压缩注入系统提示，跨轮复用（默认 true）'),
('notebook.chat.known-context-ttl-seconds', '1800', 'Notebook AI 已获取结构的缓存存活秒数，过期自动剔除（默认 1800 = 30 分钟）'),
('notebook.chat.known-context-max-tables', '25', 'Notebook AI 会话最多缓存多少张表的结构，超出按最近使用淘汰（默认 25）'),
('notebook.chat.known-context-max-domains', '8', 'Notebook AI 会话最多缓存多少个领域关系，超出按最近使用淘汰（默认 8）'),
('notebook.chat.known-context-max-chars', '8000', 'Notebook AI 注入系统提示的已获取结构块最大字符数，超出整条跳过、绝不截断（默认 8000）')
ON CONFLICT (config_key) DO NOTHING;
