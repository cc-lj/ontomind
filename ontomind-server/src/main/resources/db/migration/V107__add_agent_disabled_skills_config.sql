-- V107: 本体智能体禁用默认技能（系统管理 → 系统配置 可后台调整，勾选=启用、取消勾选=禁用）
-- 存储值为逗号分隔的「禁用」默认技能名；默认空=全部启用。
-- 与 Hermes config.yaml 的 skills.disabled 对齐：agent 每次对话前把该值写入 skills.disabled，
-- Hermes 技能发现据此过滤（按 SKILL.md frontmatter 的 name 匹配）。可选全集是动态的（随 Hermes
-- 安装的官方技能变化），后端不维护全集，只透传管理员勾掉的技能名；ontomind-kb（内置 MCP 知识库
-- 技能）与 MCP 工具、用户自建技能不在可选全集内，始终开启、不可禁用。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.hermes.disabled-skills', '',
 '本体智能体禁用默认技能（逗号分隔，取消勾选=禁用；默认空=全部启用；ontomind-kb 内置知识库技能始终开启）')
ON CONFLICT (config_key) DO NOTHING;
