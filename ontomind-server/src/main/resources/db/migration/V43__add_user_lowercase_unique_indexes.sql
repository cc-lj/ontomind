-- OntoMind 安全加固：用户名/邮箱大小写唯一索引
-- V43__add_user_lowercase_unique_indexes.sql
--
-- 背景：tm_user.username 有 UNIQUE 约束，但 PostgreSQL VARCHAR UNIQUE 是大小写敏感的。
-- "admin" 和 "Admin" 被视为不同值，恶意用户可创建大小写变体绕过唯一性。
-- 应用层已加固（LOWER() 查询），数据库层索引作为最后防线。
--
-- 注意：如果表中已有大小写冲突数据（如 admin + Admin），需在部署前先清理，
--       否则 CREATE UNIQUE INDEX 会失败。
--       清理 SQL: DELETE FROM tm_user WHERE id = '<恶意用户ID>';

-- 检查是否存在冲突数据（仅记录，不阻塞迁移）
DO $$
DECLARE
    conflict_count INTEGER;
BEGIN
    SELECT COUNT(*) INTO conflict_count
    FROM (
        SELECT LOWER(username)
        FROM tm_user
        GROUP BY LOWER(username)
        HAVING COUNT(*) > 1
    ) sub;
    IF conflict_count > 0 THEN
        RAISE WARNING '发现 % 组大小写冲突的用户名，索引创建前需清理', conflict_count;
    END IF;
END $$;

-- 用户名大小写不敏感唯一索引
CREATE UNIQUE INDEX IF NOT EXISTS idx_username_lower ON tm_user (LOWER(username));

-- 邮箱大小写不敏感唯一索引（忽略 NULL 值）
CREATE UNIQUE INDEX IF NOT EXISTS idx_email_lower ON tm_user (LOWER(email)) WHERE email IS NOT NULL;
