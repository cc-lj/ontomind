-- V75: TDB2 流式写入每批提交的三元组数（系统管理 → 系统配置 可后台调整）
-- 覆盖写旧图的分批删除与流式加载的分批提交共用一个批大小（默认 1000000）
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('tdb2.write.batch-size', '1000000', 'TDB2 流式写入每批提交的三元组数（默认 1000000，调小可降低单事务内存峰值）')
ON CONFLICT (config_key) DO NOTHING;
