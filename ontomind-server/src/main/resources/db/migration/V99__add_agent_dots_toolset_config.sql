-- V99: Dots 启用工具集独立配置（与 V98 的 Hermes 工具集解耦，两者可分别调整）
-- agent.dots.enabled-toolsets 供 Dots（主动值守 watch + 交互式建模 modeling）独立控制可选工具集。
-- 默认与 Hermes 一致：terminal,code_execution,x_search；后续可在「系统管理 → 系统配置参数」中单独调整。
-- 可选全集 23 项、核心工具集（web/file/memory/skills/clarify/todo/delegation）始终开启、none 哨兵语义均与 V98 相同。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.dots.enabled-toolsets', 'terminal,code_execution,x_search',
 'Dots（主动值守 watch + 交互式建模 modeling）启用工具集（逗号分隔，勾选=启用；可选全集 23 项，未勾选即禁用；web/file/memory/skills/clarify/todo/delegation 始终开启；none=全部禁用）')
ON CONFLICT (config_key) DO NOTHING;
