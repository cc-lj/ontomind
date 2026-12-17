-- 实例化任务：同一类的数据属性跨多张表时，指定主表↔扩展表的关联键列（JSON）
ALTER TABLE tm_instantiation_task ADD COLUMN IF NOT EXISTS table_join_keys TEXT;
