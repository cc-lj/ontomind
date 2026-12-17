-- V110: Dots（主动值守 watch + 交互式建模 modeling）同步本体智能体的「默认技能」与「系统 KB」两套开关，
-- 独立于本体智能体配置，键换成 agent.dots.*。默认与本体智能体一致：技能全部禁用（all）、KB 开启（true）。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.dots.disabled-skills', 'all',
 'Dots 禁用默认技能（逗号分隔，取消勾选=禁用；all=全部禁用，none=全部启用，默认 all；ontomind-kb 内置知识库技能始终开启）'),
('agent.dots.kb-enabled', 'true',
 'Dots（主动值守+交互式建模）是否加载系统 KB（ontomind-kb 内置 MCP 知识库技能）；默认开启，关闭后不自动挂载 ontomind-kb、不注入 KB 规则')
ON CONFLICT (config_key) DO NOTHING;
