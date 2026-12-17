-- V88: Notebook AI 对话运行时参数（系统管理 → 系统配置 可后台调整）
-- 原 persona 硬编码：代码执行失败后最多重新生成 1 次、内核缓存空闲 300 秒清理。
-- 现提为后台配置并适当调大，减少代码一次失败就放弃、内核频繁 kill/recreate：
--   notebook.chat.max-code-retries:  代码执行失败后最多重新生成的次数（默认 2）。
--   notebook.chat.kernel-cache-ttl:  内核缓存空闲存活秒数，超时自动清理（默认 600）。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('notebook.chat.max-code-retries', '2', 'Notebook AI 对话代码执行失败后最多重新生成的次数（默认 2）'),
('notebook.chat.kernel-cache-ttl', '600', 'Notebook AI 对话内核缓存空闲存活秒数，超时自动清理（默认 600）')
ON CONFLICT (config_key) DO NOTHING;
