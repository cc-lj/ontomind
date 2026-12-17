-- OntoMind 智能本体平台 - 备份频率支持自定义多时段
-- V44__add_schedule_times.sql

-- =============================================
-- 新增 schedule_times 列（CUSTOM 频率使用）
-- =============================================
ALTER TABLE tm_backup_config ADD COLUMN IF NOT EXISTS schedule_times VARCHAR(500);

COMMENT ON COLUMN tm_backup_config.schedule_times IS '自定义多时段备份时间（逗号分隔 HH:mm，如：02:00,14:00,22:00）';

-- =============================================
-- 修正默认配置的备份目录为 Docker 持久化路径
-- =============================================
UPDATE tm_backup_config SET target_directory = '/app/backups' WHERE target_directory = './backups';
