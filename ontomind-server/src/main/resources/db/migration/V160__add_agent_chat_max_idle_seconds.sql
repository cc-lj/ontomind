-- V160: 本体智能体 Hermes 进程池 bridge 空闲回收秒数（系统管理 → 系统配置 可后台调整）
-- 默认 600（10 分钟）。bridge 空闲超过该值后由 agent 后台周期任务回收，释放持久化
-- AIAgent 子进程；卡死/熔断（如「Provider has been unresponsive」）的 bridge 也因此
-- 更快被重建，避免后续会话复用熔断状态。范围 30~86400（后端 validateBounds 钳制）。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('agent.chat.max-idle-seconds', '600', '本体智能体 Hermes bridge 空闲回收秒数（默认 600 = 10 分钟；空闲超时后由后台周期回收，释放子进程并重建卡死/熔断的 bridge）')
ON CONFLICT (config_key) DO NOTHING;
