-- V29: 为流水线任务添加时间过滤配置支持
ALTER TABLE tm_instantiation_task
  ADD COLUMN IF NOT EXISTS time_filter_config TEXT NULL;
