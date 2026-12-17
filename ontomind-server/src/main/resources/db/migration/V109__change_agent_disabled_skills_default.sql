-- V109: 本体智能体默认技能默认值由「空=全部启用」改为「all=全部禁用」
-- （需求变更：系统配置里 Hermes 技能默认全部不打勾，管理员显式勾选启用）。
-- 仅当该键仍为默认空值（管理员未自定义过）时翻转，避免覆盖已配置的禁用名单。
UPDATE tm_system_config
SET config_value = 'all',
    description  = '本体智能体禁用默认技能（逗号分隔，取消勾选=禁用；all=全部禁用，none=全部启用，默认 all；ontomind-kb 内置知识库技能始终开启）'
WHERE config_key = 'agent.hermes.disabled-skills'
  AND (config_value IS NULL OR config_value = '');
