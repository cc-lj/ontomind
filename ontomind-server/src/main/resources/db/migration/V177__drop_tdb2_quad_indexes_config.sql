-- V177: 移除 tdb2.quad-indexes 配置项
-- 原因：
--   1) 建库侧：Jena TDB2 的 QuadTable 只接受 4 或 6 个 quad 索引，1/2/3/5 个建库即抛
--      "Wrong number of quad table indexes"，表现为「添加租户」500；
--   2) 装载侧：tdb2.tdbloader 的 phased/parallel/light 计划硬编码按 6 个索引回放，
--      4 索引库会在装载完数据后抛 "No such index: POSG"，整次实例生成失败。
-- 因此索引集合固定为 Jena 默认 6 个，不再开放配置；V176 已把存量值纠正为 6，
-- 这里直接删除该配置行，避免管理页再出现一个无意义的选项。
DELETE FROM tm_system_config WHERE config_key = 'tdb2.quad-indexes';
