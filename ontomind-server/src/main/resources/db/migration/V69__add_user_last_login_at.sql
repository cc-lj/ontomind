-- 用户表添加最近登录时间字段，用于用户管理列表展示
ALTER TABLE tm_user ADD COLUMN IF NOT EXISTS last_login_at TIMESTAMP;
