-- V146: 角色动作落库可配 —— 自定义角色可授动作；内置角色权限种子（P1 补齐）

ALTER TABLE iam_role ADD COLUMN IF NOT EXISTS permissions VARCHAR(200);

UPDATE iam_role SET permissions = 'READ,WRITE,DELETE,ADMIN' WHERE id IN ('role-org-admin', 'role-tenant-admin');
UPDATE iam_role SET permissions = 'READ,WRITE' WHERE id = 'role-instance-writer';
UPDATE iam_role SET permissions = 'READ' WHERE id = 'role-instance-reader';
