-- 用户表添加最后活跃时间字段，用于在线/离线状态判定
ALTER TABLE tm_user ADD COLUMN IF NOT EXISTS last_active_at TIMESTAMP;
CREATE INDEX IF NOT EXISTS idx_user_last_active_at ON tm_user(last_active_at);
