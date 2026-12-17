-- V86: Notebook AI 对话 %%osql / %osql 返回行数参数（系统管理 → 系统配置 可后台调整）
-- 原实现硬编码默认 100 行，现将默认值提到 1000 行并纳入后台配置：
--   notebook.osql.default-limit: %%osql/%osql 未显式指定 -l 时的默认返回行数上限（默认 1000）。
--   notebook.osql.max-limit:     %%osql/%osql 返回行数硬上限，显式 -l 也受此钳制，防内核 OOM（默认 100000）。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('notebook.osql.default-limit', '1000', 'Notebook AI 对话 %%osql/%osql 未指定 -l 时的默认返回行数上限（默认 1000）'),
('notebook.osql.max-limit', '100000', 'Notebook AI 对话 %%osql/%osql 返回行数硬上限，显式 -l 也受此钳制（默认 100000）')
ON CONFLICT (config_key) DO NOTHING;
