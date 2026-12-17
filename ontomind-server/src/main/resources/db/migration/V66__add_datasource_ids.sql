-- V66: 本体实例化支持多数据源
-- tm_instantiation_task 增加 datasource_ids 字段（JSON 数组字符串），
-- 保留 datasource_id 作为首个数据源以兼容旧前端/旧任务。

ALTER TABLE tm_instantiation_task ADD COLUMN IF NOT EXISTS datasource_ids TEXT;
