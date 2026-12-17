-- V106: 本体智能体 / Dots 反思执行最大迭代轮数（系统管理 → 系统配置 可后台调整）
-- 原代码硬编码 MAX_AGENT_ITERATIONS=30，现下沉为后台配置，两个命名空间独立可调：
--   agent.chat.max-iterations: 本体智能体 Hermes「思考→调工具→观察」循环最大轮数（默认 30）
--   agent.dots.max-iterations: Dots（主动值守 watch + 交互式建模 modeling）同语义（默认 30）
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.max-iterations', '30', '本体智能体反思执行（思考→调工具→观察）循环的最大迭代轮数（默认 30）'),
('agent.dots.max-iterations', '30', 'Dots（主动值守+交互式建模）反思执行（思考→调工具→观察）循环的最大迭代轮数（默认 30）')
ON CONFLICT (config_key) DO NOTHING;
