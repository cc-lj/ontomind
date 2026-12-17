-- V79: 本体智能体 chat 记忆轮次默认值 4 → 5
-- 代码默认（SystemConfigService.DEFAULT_AGENT_CHAT_MAX_TURNS）已改为 5，
-- 但 V72 种子化的旧默认值 '4' 已落在库里，存储值优先于代码默认。
-- 仅更新仍是旧默认 '4' 的行，避免覆盖用户手动改过的其它值。
UPDATE tm_system_config
SET config_value = '5',
    description = '本体智能体多轮对话带入上下文的最近轮数（默认 5）'
WHERE config_key = 'agent.chat.memory.max-turns'
  AND config_value = '4';
