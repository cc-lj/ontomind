-- V111: 本体智能体 chat 与 Dots（主动值守 + 交互式建模）同步「结果缓存」与「只读工具结果 memoization」两套
-- 配置（含命中窗口时间参数）。chat 键 agent.chat.*，dots 键 agent.dots.*，默认均开启；结果缓存 TTL 300s、工具缓存 TTL 60s。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.result-cache-enabled', 'true',
 '本体智能体结果缓存开关：同「技能+问题」在短 TTL 内复用上次回答，跳过 LLM 推理+工具执行；默认开启'),
('agent.chat.result-cache-ttl-seconds', '300',
 '本体智能体结果缓存命中窗口（秒，默认 300=5 分钟），窗口内同请求直接返回上次回答'),
('agent.chat.result-cache-blocked-skills', '',
 '本体智能体结果缓存屏蔽名单（逗号分隔技能名子串），命中则每次真跑不缓存；默认空=不屏蔽'),
('agent.chat.tool-memoization-enabled', 'true',
 '本体智能体只读工具结果缓存开关（read_file/search_files/Doris execute_query 等），写文件类工具会失效缓存；默认开启'),
('agent.chat.tool-memoization-ttl-seconds', '60',
 '本体智能体只读工具结果缓存命中窗口（秒，默认 60）'),
('agent.dots.result-cache-enabled', 'true',
 'Dots（主动值守+交互式建模）结果缓存开关：同「技能+问题」在短 TTL 内复用上次回答；默认开启'),
('agent.dots.result-cache-ttl-seconds', '300',
 'Dots 结果缓存命中窗口（秒，默认 300=5 分钟）'),
('agent.dots.result-cache-blocked-skills', '',
 'Dots 结果缓存屏蔽名单（逗号分隔技能名子串），命中则每次真跑不缓存；默认空=不屏蔽'),
('agent.dots.tool-memoization-enabled', 'true',
 'Dots 只读工具结果缓存开关（read_file/search_files/Doris execute_query 等）；默认开启'),
('agent.dots.tool-memoization-ttl-seconds', '60',
 'Dots 只读工具结果缓存命中窗口（秒，默认 60）')
ON CONFLICT (config_key) DO NOTHING;
