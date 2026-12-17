-- V26: 为流水线任务添加定时调度支持
ALTER TABLE tm_instantiation_task
  ADD COLUMN IF NOT EXISTS schedule_enabled BOOLEAN DEFAULT FALSE,
  ADD COLUMN IF NOT EXISTS schedule_cron VARCHAR(100) NULL,
  ADD COLUMN IF NOT EXISTS last_scheduled_run_at TIMESTAMP NULL,
  ADD COLUMN IF NOT EXISTS next_scheduled_run_at TIMESTAMP NULL;
