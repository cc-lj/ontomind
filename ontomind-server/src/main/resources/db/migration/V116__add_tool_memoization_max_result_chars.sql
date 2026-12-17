-- V116: 新增只读工具结果缓存单条大小上限（字符数，默认 50000）。
-- 超过上限的只读工具结果不进入进程内缓存，防止 Doris 大明细查询（如 LIMIT 10000 的 SELECT *）
-- 把几 MB 字符串塞进缓存撑爆内存。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.tool-memoization-max-result-chars', '50000',
 '本体智能体只读工具结果缓存单条大小上限（字符数），超过则不缓存'),
('agent.dots.tool-memoization-max-result-chars', '50000',
 'Dots 只读工具结果缓存单条大小上限（字符数），超过则不缓存')
ON CONFLICT (config_key) DO NOTHING;
