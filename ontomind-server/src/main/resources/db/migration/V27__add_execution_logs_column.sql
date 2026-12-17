-- V27: 为流水线任务添加执行日志支持
ALTER TABLE tm_instantiation_task
  ADD COLUMN IF NOT EXISTS execution_logs TEXT NULL;
