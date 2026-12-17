-- V137: Notebook AI 对话「面板展示上限(字符)」默认值 8000 → 1000000（上限 10000000）。
-- 根因：V87 以 8000 写入 notebook.chat.display-output-max-chars，且 INSERT ... ON CONFLICT DO NOTHING
-- 重跑不会覆盖存量行；用户反馈 8000 太少，代码默认值（SystemConfigService）、前端提示、persona 兜底均提到 1000000。
-- 只更新仍停留在旧默认值 8000 的行，用户手工改过的值不受影响（同 V117/V131 写法）。
UPDATE tm_system_config
SET config_value = '1000000',
    description = 'Notebook AI 对话执行结果在聊天面板展示的最大字符数（默认 1000000）'
WHERE config_key = 'notebook.chat.display-output-max-chars'
  AND config_value = '8000';
