-- V164: 默认组升级为读写 + 存量用户兜底入默认组。
-- 背景：数据角色统一挂组（组→角色授权，用户经组成员关系继承）。此前 default-group 只挂 role-instance-reader
-- （只读），与「存量用户之前都有读写能力」的历史口径不符；且 admin 建用户未选组时不入任何组 → 零授权 →
-- 数据源列表 checkRead / 本体查询被 PDP deny-by-default 拒为「无授权」。
-- 此处：1) 把 default-group 的角色升级为 role-instance-writer（读写）；2) 为「无任何组成员」的存量用户兜底
-- 加入 default-group，与公开注册口径一致。已有组的用户不重复加入，避免破坏显式授权。
-- 1. 默认组升级为读写
UPDATE iam_role_assignment
SET role_id = 'role-instance-writer'
WHERE subject_type = 'GROUP' AND subject_id = 'default-group'
  AND role_id = 'role-instance-reader';

-- 2. 零组存量用户兜底入默认组
INSERT INTO iam_group_member (group_id, user_id)
SELECT 'default-group', u.id
FROM tm_user u
WHERE NOT EXISTS (SELECT 1 FROM iam_group_member m WHERE m.user_id = u.id)
ON CONFLICT DO NOTHING;
