-- V166: 默认租户自愈 —— 补建 id='default' 默认租户 + 历史同名租户改名让位。
-- 背景：
--   1) tm_tenant 缺 id='default' 行时，非管理员访问数据源/本体列表会因「租户→组织」祖先链断裂报
--      「无权限访问该租户数据：无授权」（前端默认 tenantId='default'）。
--   2) 历史库中常有人工创建的「默认租户」（id 为 UUID），与系统种子的 name 撞 unique(name)，
--      导致启动器补建静默失败（duplicate key 被 catch 吞掉），default 行长期缺失。
-- 处理（全程幂等）：
--   1) 历史同名租户（id≠default）改名「默认租户(历史)」让位 —— 只改名，不动 id，不影响其数据源/实例/TDB2 目录引用；
--      若「默认租户(历史)」已被占用，用 id 前缀后缀区分，避免再次撞唯一约束。
--   2) 补建 id='default' 的默认租户，使用规范名「默认租户」。
--   3) 兼容旧版兜底名「默认租户(default)」：default 行已存在但名字是兜底名时恢复规范名。

-- 1) 历史同名租户改名让位（name 唯一，至多一条）
UPDATE tm_tenant
SET name = CASE WHEN EXISTS (SELECT 1 FROM tm_tenant t2 WHERE t2.name = '默认租户(历史)')
                THEN '默认租户(历史-' || LEFT(id, 8) || ')'
                ELSE '默认租户(历史)' END
WHERE name = '默认租户' AND id <> 'default';

-- 2) 补建默认租户（此时不会撞 name）
INSERT INTO tm_tenant (id, name, description, organization_id, created_at, updated_at)
SELECT 'default', '默认租户', '系统默认租户', 'default-org', now(), now()
WHERE NOT EXISTS (SELECT 1 FROM tm_tenant WHERE id = 'default');

-- 3) default 已存在但为旧兜底名 → 恢复规范名（第 1 步已确保无其它同名占用）
UPDATE tm_tenant
SET name = '默认租户'
WHERE id = 'default' AND name = '默认租户(default)';
