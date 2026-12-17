-- V127: TDB2 压缩运行中磁盘看门狗安全下限（系统管理 → 系统配置 可后台调整）
-- 压缩期间可用空间跌破此值即强杀子进程中止，防止峰值叠加并发写入把盘写满到 100%（默认 5 GiB）
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('tdb2.compact.midflight-free-space-floor-gib', '5', 'TDB2 压缩运行中磁盘安全下限（GiB，默认 5）：可用空间跌破此值强杀子进程中止压缩，防止把盘写满')
ON CONFLICT (config_key) DO NOTHING;
