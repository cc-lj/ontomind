-- V98: 本体智能体 Hermes 启用工具集（系统管理 → 系统配置 可后台调整，勾选=启用）
-- 存储值为逗号分隔的「启用」可选工具集名；可选全集 23 项，未勾选即禁用。
-- web/file/memory/skills/clarify/todo/delegation 这 7 个核心工具集始终开启、不在可选全集内。
-- none 哨兵表示空启用集（= 23 项全禁用）。后端据此计算禁用集（全集 − 启用集）下发 agent。
-- 运行时代理按 scope 桶读取（watch/modeling → /agent/dots，其余 → /agent/chat/memory），60s 缓存 + 硬编码兜底。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.hermes.enabled-toolsets', 'terminal,code_execution,x_search',
 '本体智能体 Hermes 启用工具集（逗号分隔，勾选=启用；可选全集 23 项，未勾选即禁用；web/file/memory/skills/clarify/todo/delegation 始终开启；none=全部禁用）')
ON CONFLICT (config_key) DO NOTHING;
