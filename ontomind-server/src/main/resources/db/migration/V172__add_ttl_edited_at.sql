-- Step4 TTL 编辑审计：记录人工编辑/替换时间，供预览页展示与排查「保存是否生效」。
ALTER TABLE tm_instantiation_task ADD COLUMN IF NOT EXISTS ttl_edited_at TIMESTAMP;
