-- V141: TDB2 批量装载（tdb2.tdbloader）总超时 + 输出停滞阈值（系统管理 → 系统配置 可后台调整）
-- 根因：157M 三元组量级 Data+Index 两阶段全程可超 6h，Index 阶段尾部建 BTree 索引越建越慢；
--       旧默认 360 分钟会在大库装载未完成前被误杀（进程强杀、装载白跑）。总超时上调到 720 分钟（12 小时），
--       并新增「输出停滞阈值」：心跳只判断子进程活着，无法区分「慢但仍在推进」与「真卡死」，
--       超过该时长无 stdout 输出即判卡死强杀（区别于总超时）。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('tdb2.bulk-load.timeout-minutes', '720', 'TDB2 批量装载（tdb2.tdbloader）单次总超时分钟数（默认 720 = 12 小时；超大库 Index 阶段尾部极慢，6h 不够会被误杀）'),
('tdb2.bulk-load.stall-timeout-minutes', '60', 'TDB2 批量装载输出停滞阈值分钟数：超过该时长无任何 stdout 输出即判卡死强杀（默认 60，区别于总超时）')
ON CONFLICT (config_key) DO NOTHING;
