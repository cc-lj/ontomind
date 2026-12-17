-- V159: 数据角色统一挂组 —— 迁移存量「用户直挂」组织级授权到组，再清除直挂授权
-- 背景：数据角色改为只挂在组上（组→角色授权，用户经组成员关系继承），不再支持「用户直挂数据角色」。
--   存量环境仍存在 V143 迁移回填的 subject_type=USER + scope_type=ORGANIZATION 直挂授权
--   （回填作用域均 default-org），与「只挂组」口径不一致：列表不展示直挂、PDP 却仍放行。
--   本迁移把直挂授权「平移」到角色组：为每个被直挂的角色建一个迁组专用组（内置角色用固定友好 ID，
--   复用 default-group 承载只读；自定义角色用 mig-<md5> 派生），把用户按角色归入对应组，
--   最后删除直挂授权。迁移后权限不丢，且口径统一为「组→角色」。
-- 说明：存量直挂授权均来自 V143 回填（作用域 default-org）。如存在非 default-org 的直挂授权，
--   本迁移会将其作用域收敛到 default-org 组（与 V143 回填口径一致）。

-- 1. 迁组专用组（幂等）
INSERT INTO iam_group (id, name, description, organization_id)
SELECT
    CASE t.role_id
        WHEN 'role-instance-reader' THEN 'default-group'
        WHEN 'role-instance-writer' THEN 'default-writer-group'
        WHEN 'role-org-admin'       THEN 'default-admin-group'
        WHEN 'role-tenant-admin'    THEN 'default-tenant-admin-group'
        ELSE 'mig-' || md5(t.role_id)
    END,
    CASE t.role_id
        WHEN 'role-instance-reader' THEN '默认组'
        WHEN 'role-instance-writer' THEN '默认读写组'
        WHEN 'role-org-admin'       THEN '默认管理组'
        WHEN 'role-tenant-admin'    THEN '默认租户管理组'
        ELSE LEFT(COALESCE(r.name, t.role_id), 92) || '-' || LEFT(md5(t.role_id), 7)
    END,
    '数据角色迁组专用组（由直挂授权迁移而来）',
    'default-org'
FROM (SELECT DISTINCT role_id FROM iam_role_assignment WHERE subject_type = 'USER' AND scope_type = 'ORGANIZATION') t
LEFT JOIN iam_role r ON r.id = t.role_id
ON CONFLICT DO NOTHING;

-- 2. 给迁组专用组补「组→角色」授权（作用域 default-org）
INSERT INTO iam_role_assignment (id, subject_type, subject_id, role_id, scope_type, scope_id, effect)
SELECT
    md5('mig-group:' || g.id || ':' || t.role_id),
    'GROUP',
    g.id,
    t.role_id,
    'ORGANIZATION',
    'default-org',
    'ALLOW'
FROM (SELECT DISTINCT role_id FROM iam_role_assignment WHERE subject_type = 'USER' AND scope_type = 'ORGANIZATION') t
JOIN iam_group g ON g.id = CASE t.role_id
        WHEN 'role-instance-reader' THEN 'default-group'
        WHEN 'role-instance-writer' THEN 'default-writer-group'
        WHEN 'role-org-admin'       THEN 'default-admin-group'
        WHEN 'role-tenant-admin'    THEN 'default-tenant-admin-group'
        ELSE 'mig-' || md5(t.role_id)
    END
ON CONFLICT DO NOTHING;

-- 3. 把直挂用户按角色归入对应迁组（幂等；已在 default-group 的老成员保持不变）
INSERT INTO iam_group_member (group_id, user_id)
SELECT
    CASE a.role_id
        WHEN 'role-instance-reader' THEN 'default-group'
        WHEN 'role-instance-writer' THEN 'default-writer-group'
        WHEN 'role-org-admin'       THEN 'default-admin-group'
        WHEN 'role-tenant-admin'    THEN 'default-tenant-admin-group'
        ELSE 'mig-' || md5(a.role_id)
    END,
    a.subject_id
FROM iam_role_assignment a
WHERE a.subject_type = 'USER' AND a.scope_type = 'ORGANIZATION'
ON CONFLICT DO NOTHING;

-- 4. 清除直挂授权（权限已由组继承）
DELETE FROM iam_role_assignment
WHERE subject_type = 'USER' AND scope_type = 'ORGANIZATION';
