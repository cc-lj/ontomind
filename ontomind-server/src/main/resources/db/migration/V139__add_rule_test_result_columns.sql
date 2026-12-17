-- 业务规则：记录最近一次「仅测试规则(dry-run)」与「测试并写入TDB2」的逐规则结果（NULL=未测试）
ALTER TABLE tm_business_rule ADD COLUMN IF NOT EXISTS dry_run_matched INTEGER;
ALTER TABLE tm_business_rule ADD COLUMN IF NOT EXISTS dry_run_derived INTEGER;
ALTER TABLE tm_business_rule ADD COLUMN IF NOT EXISTS apply_inferred INTEGER;
