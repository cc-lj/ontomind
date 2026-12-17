-- V165: IAM 存量兜底自愈 —— 幂等重放核心不变式，修复「存量非管理员用户访问数据源/本体报无授权」。
-- 根因：/datasources 列表 checkRead 走 deny-by-default；存量用户依赖 default-group（读写 @ default-org）
--       经「租户→组织」祖先链获得对 tenant:default 的 READ。此前 V149/V150/V164 分步建立该不变式，
--       但任一一环断裂（租户无组织归属 / default-group 授权缺失或仍是只读 / 用户零组成员）都会导致
--       PDP 判定「无授权」。本迁移幂等重放全部环节，覆盖恢复/部分迁移缺失/建用户后未入组等场景。

-- 1. 所有无组织归属租户归入默认组织（覆盖恢复抹掉 organization_id、V149 之后新建的租户）
UPDATE tm_tenant SET organization_id = 'default-org' WHERE organization_id IS NULL;

-- 2. 默认组存在（幂等；不指定冲突列，PK 与 (organization_id,name) 唯一冲突都兜住）
INSERT INTO iam_group (id, name, description, organization_id)
VALUES ('default-group', '默认组', '系统默认组（读写，兜底存量用户）', 'default-org')
ON CONFLICT DO NOTHING;

-- 3. 默认组只读授权统一为读写：先删只读、再兜底插入读写（幂等，对「读写已存在」也安全）
DELETE FROM iam_role_assignment
WHERE subject_type = 'GROUP' AND subject_id = 'default-group'
  AND role_id = 'role-instance-reader';

INSERT INTO iam_role_assignment (id, subject_type, subject_id, role_id, scope_type, scope_id, effect)
VALUES ('seed-default-group-writer', 'GROUP', 'default-group', 'role-instance-writer', 'ORGANIZATION', 'default-org', 'ALLOW')
ON CONFLICT DO NOTHING;

-- 4. 内置角色权限兜底（覆盖恢复抹掉 permissions / 误写成不含 READ 的值；BUILTIN fallback 只兜空值不兜错值）
UPDATE iam_role SET permissions = 'READ,WRITE' WHERE id = 'role-instance-writer';

-- 5. 零组成员存量用户兜底入默认组（幂等，与 V164 同口径）
INSERT INTO iam_group_member (group_id, user_id)
SELECT 'default-group', u.id
FROM tm_user u
WHERE NOT EXISTS (SELECT 1 FROM iam_group_member m WHERE m.user_id = u.id)
ON CONFLICT DO NOTHING;
