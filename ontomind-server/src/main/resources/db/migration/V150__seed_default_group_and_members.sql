-- V150: 层级化默认配置 —— 默认组 + 存量用户入组 + 组级默认授权（升级兜底）
-- 目的：升级到层级模型（组织→组→角色授权）后，存量用户仍具备访问权限。
-- 存量用户本身已有按用户角色的组织级授权（V143 种子），此处再补「默认组 + 组级只读授权」作为统一兜底，
-- 保证任何存量用户至少能读默认组织，同时不影响 admin/operator 更高等级的既有授权（授权取并集）。

-- 1. 默认组（挂默认组织下；幂等）
INSERT INTO iam_group (id, name, description, organization_id)
VALUES ('default-group', '默认组', '系统默认组（存量用户归属，保证升级后仍有访问权限）', 'default-org')
ON CONFLICT DO NOTHING;

-- 2. 存量用户加入默认组（幂等）
INSERT INTO iam_group_member (group_id, user_id)
SELECT 'default-group', u.id FROM tm_user u
ON CONFLICT DO NOTHING;

-- 3. 默认组授只读角色（作用域=默认组织）—— 组级兜底授权，保证升级后存量用户至少可读
INSERT INTO iam_role_assignment (id, subject_type, subject_id, role_id, scope_type, scope_id, effect)
VALUES ('seed-default-group-reader', 'GROUP', 'default-group', 'role-instance-reader', 'ORGANIZATION', 'default-org', 'ALLOW')
ON CONFLICT DO NOTHING;
