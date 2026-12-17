-- V87: Notebook AI 对话输出截断参数（系统管理 → 系统配置 可后台调整）
-- 原 persona 硬编码：执行结果回灌 8000 字符、工具结果回灌 16000 字符、面板展示 3000 字符。
-- 现提为后台配置并适当调大，避免 %osql/%%sparql 结果被过早截断、AI 拿不到完整结果集。
--   exec-output-max-chars:    execute_user_code 执行结果回灌给模型的最大字符数（默认 20000）。
--   tool-output-max-chars:    工具结果（含代码）回灌给模型的最大字符数，须 ≥ 执行结果上限（默认 40000）。
--   display-output-max-chars: 执行结果在聊天面板展示的最大字符数（默认 8000）。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('notebook.chat.exec-output-max-chars', '20000', 'Notebook AI 对话 execute_user_code 执行结果回灌给模型的最大字符数（默认 20000）'),
('notebook.chat.tool-output-max-chars', '40000', 'Notebook AI 对话工具结果（含代码）回灌给模型的最大字符数，须≥执行结果上限（默认 40000）'),
('notebook.chat.display-output-max-chars', '8000', 'Notebook AI 对话执行结果在聊天面板展示的最大字符数（默认 8000）')
ON CONFLICT (config_key) DO NOTHING;
