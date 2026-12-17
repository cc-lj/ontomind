-- V101: 并发默认值 10 → 20（与容器内存默认 2G → 5G 配套，单 bridge 实测约 200MB，
-- 20 并发约需 4.2G，容器默认 5G 覆盖）。
-- 只把仍停留在旧默认 10 的存量配置上调；用户已改成自定义值的行不动（WHERE config_value = '10'）。
UPDATE tm_system_config
SET config_value = '20',
    description = '本体智能体 chat 最大同时对话数（进程池 bridge 上限，默认 20，超出排队等待；调大需评估宿主机内存与 LLM 并发）'
WHERE config_key = 'agent.chat.max-concurrent-chats' AND config_value = '10';

UPDATE tm_system_config
SET config_value = '20',
    description = 'Dots（主动值守+交互式建模）最大同时对话数，在共享进程池之上独立限流（默认 20）'
WHERE config_key = 'agent.dots.max-concurrent-chats' AND config_value = '10';
