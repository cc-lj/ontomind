-- V140: TDB2 批量装载（tdb2.tdbloader）开关（系统管理 → 系统配置 可后台调整）
-- 根因：超大 merged.ttl（数 GB / 数千万~上亿三元组）走逐条 Graph.add + 每批 commit 的流式写入，
--       TDB2 增量索引合并随库变大越写越慢（每百万从 2 分钟退化到 15 分钟），十几小时量级；
--       改走 tdb2.tdbloader 离线批量装载（排序 + 自底向上建索引）可压到分钟级。
-- 默认开启：档1（分步 merged.ttl）与档3（直接执行器）装载统一走 tdbloader，不按大小分叉；装载期间仅短暂暂停目标租户。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('tdb2.bulk-load.enabled', 'true', 'TDB2 批量装载（tdb2.tdbloader）开关：开启后档1/档3 装载统一走离线批量装载而非逐条流式写入（更快，装载期间仅短暂暂停目标租户）')
ON CONFLICT (config_key) DO NOTHING;
